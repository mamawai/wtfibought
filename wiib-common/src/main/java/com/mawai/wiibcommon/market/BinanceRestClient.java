package com.mawai.wiibcommon.market;
import com.mawai.wiibcommon.config.BaseRestClientConfig;
import com.mawai.wiibcommon.config.BinanceProperties;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

@Slf4j
@Component
public class BinanceRestClient extends BaseRestClientConfig {

    private static final int LONG_SHORT_RATIO_5M_LIMIT = 288; // 5m * 288 = 24h，用于LSR滚动百分位
    private final RestClient restClient;
    private final BinanceProperties props;

    /** 冷却时长：Binance 的 418 最短 2 分钟，冷却期设短了等于没熔断 */
    public static final long COOLDOWN_MS = 120_000L;

    /** 墙钟注入点：熔断的冷却判断要可测 */
    LongSupplier nowMs = System::currentTimeMillis;

    /**
     * 熔断截止时刻（0=未熔断），多线程共享。写入用 accumulateAndGet 取 max 只往后推——
     * 多个线程可能同时撞 429，先算出来的小值别把后算出来的大值盖掉、把冷却期缩短。
     */
    private final AtomicLong blockedUntil = new AtomicLong();

    /** 合约站的已用权重读数，每个合约站回包更新 */
    private final BinanceWeightMeter weight = new BinanceWeightMeter();

    public BinanceRestClient(BinanceProperties props) {
        this.props = props;
        this.restClient = createRestClient(5000, 10000).mutate()
                .requestInterceptor(weightInterceptor(weight, hostOf(props.getFuturesRestBaseUrl())))
                .build();
    }

    /** 每个回包（含 429 的）都经过这里：打到合约站的，把已用权重头读进读数；现货站是另一套计数，跳过 */
    static ClientHttpRequestInterceptor weightInterceptor(BinanceWeightMeter meter, String futuresHost) {
        return (request, body, execution) -> {
            ClientHttpResponse response = execution.execute(request, body);
            if (futuresHost != null && futuresHost.equals(request.getURI().getHost())) {
                meter.record(response.getHeaders().getFirst(BinanceWeightMeter.HEADER));
            }
            return response;
        };
    }

    /** 没配合约站地址就 null */
    private static String hostOf(String baseUrl) {
        return baseUrl == null || baseUrl.isBlank() ? null : URI.create(baseUrl).getHost();
    }

    public BinanceWeightMeter weight() {
        return weight;
    }

    /**
     * 裸网络调用，也是测试的接缝（Binance 请求经 getGuarded 进来，第三方 API 直接调）。
     * 这里必须走 {@code uri(URI)}：
     * String 重载会过 RestClient 的 UriBuilderFactory 再编码一遍，
     * 把已经 encode 过的 %5B 变成 %255B，Binance 收到字面量直接 400。
     */
    protected String get(String uri) {
        return restClient.get().uri(URI.create(uri)).retrieve().body(String.class);
    }

    /**
     * Binance 取数的唯一出口。撞到 429/418 就熔断一段时间：
     * 继续按原速打只会把"慢点"催成"封 IP"，而封的是整个进程的出口 IP——
     * 策略执行轨和对话轨共用同一个客户端，一起瘫。
     * 失败/熔断期一律返回 null，下游（CollectDataNode.safeGet / MarketDataService.rawCached）已按 null 降级。
     */
    private String getGuarded(URI uri) {
        String url = uri.toString();
        long now = nowMs.getAsLong();
        long until = blockedUntil.get();
        if (now < until) {
            // 补漏按 symbol 循环调用，冷却期内 warn 会刷屏；熔断触发那一刻已经 error 记过一次了
            log.debug("Binance 限流冷却中，跳过请求（剩余 {}ms）: {}", until - now, url);
            return null;
        }
        try {
            return get(url);
        } catch (HttpClientErrorException e) {
            int code = e.getStatusCode().value();
            if (code == 429 || code == 418) {
                // 冷却取 Retry-After 和 COOLDOWN_MS 的大者
                long wait = Math.max(COOLDOWN_MS, retryAfterMs(e));
                // now 是入口处读的，这里必须现读：请求本身可能耗了 10s，用旧时间戳会把冷却期截短
                blockedUntil.accumulateAndGet(nowMs.getAsLong() + wait, Math::max);
                log.error("Binance 限流 {}，熔断 {}ms —— 继续打会升级成 IP ban 并连累策略轨", code, wait);
            } else {
                log.warn("Binance 请求失败 {}: {}", code, url);
            }
            return null;
        } catch (Exception e) {
            log.warn("Binance 请求异常: {}", url, e);
            return null;
        }
    }

    /** 429/418 回包头里的 Retry-After（秒）转毫秒；没有或不是整数按 0 */
    private static long retryAfterMs(HttpClientErrorException e) {
        String v = e.getResponseHeaders().getFirst("Retry-After");
        if (v == null) return 0;
        try {
            return Long.parseLong(v) * 1000;
        } catch (NumberFormatException ex) {
            return 0;
        }
    }

    /** 熔断冷却中 */
    public boolean blocked() {
        return nowMs.getAsLong() < blockedUntil.get();
    }

    /**
     * 拉取K线数据，直接返回Binance原始JSON字符串
     * @param symbol   交易对，如 BTCUSDT
     * @param interval K线间隔，如 1m, 5m, 1h
     * @param limit    数量，最大1000
     * @param endTime  截止时间戳(ms)，null则取最新
     */
    private String getKlines(String symbol, String interval, int limit, Long endTime) {
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString(props.getRestBaseUrl() + "/api/v3/klines")
                .queryParam("symbol", symbol)
                .queryParam("interval", interval)
                .queryParam("limit", Math.min(limit, 1000));
        if (endTime != null) {
            builder.queryParam("endTime", endTime);
        }
        URI uri = builder.build().toUri();
        log.info("Binance REST klines: {}", uri);
        return getGuarded(uri);
    }

    public String getKlinesLight(String symbol, String interval, int limit, Long endTime) {
        return getSlimKlines(getKlines(symbol, interval, limit, endTime));
    }

    public String getFuturesKlinesLight(String symbol, String interval, int limit, Long endTime) {
        return getSlimKlines(getFuturesKlines(symbol, interval, limit, endTime));
    }

    /** 拉失败（null）回 null */
    private String getSlimKlines(String raw) {
        if (raw == null) return null;
        ArrayNode root = MAPPER.readValue(raw, ArrayNode.class);
        ArrayNode result = MAPPER.createArrayNode();
        for (JsonNode kline : root) {
            ArrayNode slim = result.addArray();
            // 保留 0-9（时间/OHLC/量/收盘时间/额/笔数/主动买入量）：前端按 Binance 原始下标取
            // k[5]=量、k[7]=额、k[9]=主动买入量（VP 分买卖），只裁 10-11（主动买入额/保留位）
            for (int j = 0; j <= 9; j++) slim.add(kline.get(j));
        }
        return MAPPER.writeValueAsString(result);
    }

    /** 现货 1m K 线，空窗 [fromMs, toMs] 补漏用 */
    public List<KlineBar> spotBars1m(String symbol, long fromMs, long toMs) {
        return bars1m(props.getRestBaseUrl(), "/api/v3/klines", symbol, fromMs, toMs);
    }

    /** 合约最新价 1m K 线 */
    public List<KlineBar> futuresBars1m(String symbol, long fromMs, long toMs) {
        return bars1m(props.getFuturesRestBaseUrl(), "/fapi/v1/klines", symbol, fromMs, toMs);
    }

    /** 标记价 1m K 线 */
    public List<KlineBar> markBars1m(String symbol, long fromMs, long toMs) {
        return bars1m(props.getFuturesRestBaseUrl(), "/fapi/v1/markPriceKlines", symbol, fromMs, toMs);
    }

    /**
     * 按时间段拉 1m K 线。startTime 往下取整到整分（那一分钟整根算进来，宁多不漏）。
     * 一次要的根数由调用方限在一页以内：撮合的空窗在 1h 内（MatchPriceConsumer），纸面单补到期自己分页（PaperOrderService）。请求失败/空回包 → 空列表。
     */
    private List<KlineBar> bars1m(String baseUrl, String path, String symbol, long fromMs, long toMs) {
        if (baseUrl == null || baseUrl.isBlank()) return List.of();
        long startTime = fromMs / 60_000L * 60_000L;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + path)
                .queryParam("symbol", symbol)
                .queryParam("interval", "1m")
                .queryParam("startTime", startTime)
                .queryParam("endTime", toMs)
                .queryParam("limit", (toMs - startTime) / 60_000L + 1)
                .build().toUri();
        log.info("Binance REST 补漏K线: {}", uri);
        return KlineHistoryStore.parseRawFuturesKlines(getGuarded(uri));
    }

    /** 合约 exchangeInfo（全量，含各 symbol 的 LOT_SIZE/MIN_NOTIONAL 过滤器）；失败返回 null。 */
    public String getFuturesExchangeInfo() {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder.fromUriString(baseUrl + "/fapi/v1/exchangeInfo").build().toUri();
        log.info("Binance REST futures exchangeInfo");
        return getGuarded(uri);
    }

    /** 现货 exchangeInfo（按 symbols 过滤，含 LOT_SIZE/NOTIONAL 过滤器）；失败返回 null。 */
    public String getSpotExchangeInfo(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return null;
        String arr = symbols.stream().map(s -> "\"" + s + "\"").collect(Collectors.joining(",", "[", "]"));
        URI uri = UriComponentsBuilder
                .fromUriString(props.getRestBaseUrl() + "/api/v3/exchangeInfo")
                .queryParam("symbols", arr)
                .encode()
                .build().toUri();
        log.info("Binance REST spot exchangeInfo: {} symbols", symbols.size());
        return getGuarded(uri);
    }

    /** premiumIndex 单次响应同时含 markPrice/indexPrice/lastFundingRate，mark 价与资金费率调用方共用。 */
    public String getPremiumIndex(String symbol) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/premiumIndex")
                .queryParam("symbol", symbol)
                .build().toUri();
        return getGuarded(uri);
    }

    /**
     * 获取24h行情（涨跌幅/成交量/最高最低）
     */
    public String get24hTicker(String symbol) {
        URI uri = UriComponentsBuilder
                .fromUriString(props.getRestBaseUrl() + "/api/v3/ticker/24hr")
                .queryParam("symbol", symbol)
                .build().toUri();
        log.info("Binance REST 24hTicker: {}", uri);
        return getGuarded(uri);
    }

    /**
     * 批量 24h 行情：/api/v3/ticker/24hr?symbols=["A","B"]，一次拉多只（bStock 列表页用）。
     * 失败返回 null，调用方降级为逐只 Redis 现价。
     */
    public String get24hTickers(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return null;
        String arr = symbols.stream().map(s -> "\"" + s + "\"").collect(Collectors.joining(",", "[", "]"));
        URI uri = UriComponentsBuilder
                .fromUriString(props.getRestBaseUrl() + "/api/v3/ticker/24hr")
                .queryParam("symbols", arr)
                .encode()
                .build().toUri();
        log.info("Binance REST 24hTickers: {} symbols", symbols.size());
        return getGuarded(uri);
    }


    public String getOrderbook(String symbol, int limit) {
        URI uri = UriComponentsBuilder
                .fromUriString(props.getRestBaseUrl() + "/api/v3/depth")
                .queryParam("symbol", symbol)
                .queryParam("limit", Math.min(limit, 400))
                .build().toUri();
        return getGuarded(uri);
    }

    /**
     * 拉取OI历史数据（/futures/data/openInterestHist）。
     * 用于计算OI变化率。
     *
     * @param symbol 交易对，如 BTCUSDT
     * @param period 周期: "5m","15m","30m","1h" 等
     * @param limit  条数，默认30，最大500
     * @return JSON数组字符串，每条含 sumOpenInterest, timestamp
     */
    public String getOpenInterestHist(String symbol, String period, int limit) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/futures/data/openInterestHist")
                .queryParam("symbol", symbol)
                .queryParam("period", period)
                .queryParam("limit", limit)
                .build().toUri();
        return getGuarded(uri);
    }

    /** 全市场账户多空比，5m × 288 = 24h，LSR 滚动百分位用 */
    public String getLongShortRatio(String symbol) {
        return getLongShortRatio(symbol, "5m", LONG_SHORT_RATIO_5M_LIMIT);
    }

    public String getLongShortRatio(String symbol, String period, int limit) {
        return callFuturesApi("/futures/data/globalLongShortAccountRatio", "longShortRatio",
                b -> b.queryParam("symbol", symbol).queryParam("period", period).queryParam("limit", limit));
    }

    // ==================== 新增数据源 ====================

    private static final String FEAR_GREED_URL = "https://api.alternative.me/fng/";

    public String getTopTraderPositionRatio(String symbol, String period, int limit) {
        return callFuturesApi("/futures/data/topLongShortPositionRatio", "topTraderPosition",
                b -> b.queryParam("symbol", symbol).queryParam("period", period).queryParam("limit", limit));
    }

    public String getTakerLongShortRatio(String symbol, String period, int limit) {
        return callFuturesApi("/futures/data/takerlongshortRatio", "takerLongShortRatio",
                b -> b.queryParam("symbol", symbol).queryParam("period", period).queryParam("limit", limit));
    }

    /**
     * 恐惧贪婪指数打的是 alternative.me，不是 Binance，所以刻意绕开熔断器：
     * 它是个免费公共 API，被它限流一次就冻结全部 Binance 行情 2 分钟（连策略自动交易轨一起），
     * 拿不相干供应商的配额去停自家主链路，比这个任务要防的故障还糟。
     * 失败仍归一成 null（CollectDataNode 按 null 降级），只是不写 blockedUntil。
     */
    public String getFearGreedIndex(int limit) {
        URI uri = UriComponentsBuilder
                .fromUriString(FEAR_GREED_URL)
                .queryParam("limit", limit)
                .queryParam("format", "json")
                .build().toUri();
        try {
            log.info("FearGreed API: {}", uri);
            return get(uri.toString());
        } catch (Exception e) {
            log.warn("获取恐惧贪婪指数失败: {}", e.getMessage());
            return null;
        }
    }

    private String callFuturesApi(String endpoint, String logLabel,
                                   java.util.function.Consumer<UriComponentsBuilder> paramConfigurer) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        UriComponentsBuilder builder = UriComponentsBuilder.fromUriString(baseUrl + endpoint);
        paramConfigurer.accept(builder);
        URI uri = builder.build().toUri();
        log.info("Binance REST {}: {}", logLabel, uri);
        return getGuarded(uri);
    }

    // ==================== 合约专用 API ====================

    public String getFuturesKlines(String symbol, String interval, int limit, Long endTime) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        UriComponentsBuilder builder = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/klines")
                .queryParam("symbol", symbol)
                .queryParam("interval", interval)
                .queryParam("limit", Math.min(limit, 1500));
        if (endTime != null) {
            builder.queryParam("endTime", endTime);
        }
        URI uri = builder.build().toUri();
        log.info("Binance futures klines: {}", uri);
        return getGuarded(uri);
    }

    public String getFutures24hTicker(String symbol) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/ticker/24hr")
                .queryParam("symbol", symbol)
                .build().toUri();
        log.info("Binance futures 24hTicker: {}", uri);
        return getGuarded(uri);
    }

    public String getFuturesOrderbook(String symbol, int limit) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/depth")
                .queryParam("symbol", symbol)
                .queryParam("limit", Math.min(limit, 1000))
                .build().toUri();
        return getGuarded(uri);
    }

    public String getFundingRateHistory(String symbol, int limit) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/fundingRate")
                .queryParam("symbol", symbol)
                .queryParam("limit", Math.min(limit, 100))
                .build().toUri();
        log.info("Binance REST fundingRateHistory: {}", uri);
        return getGuarded(uri);
    }

    /** 一条资金费结算记录：结算时刻（比整点多几毫秒）、这一期的费率、结算时的标记价 */
    public record FundingRecord(long fundingTime, BigDecimal rate, BigDecimal markPrice) {
    }

    /**
     * [fromMs, toMs] 里的资金费结算记录，按时刻排好，最多 1000 条。请求失败、熔断中、回包解析不了返回 null，
     * 没有记录返回空列表
     */
    public List<FundingRecord> fundingRecords(String symbol, long fromMs, long toMs) {
        String baseUrl = props.getFuturesRestBaseUrl();
        if (baseUrl == null || baseUrl.isBlank()) return null;
        URI uri = UriComponentsBuilder
                .fromUriString(baseUrl + "/fapi/v1/fundingRate")
                .queryParam("symbol", symbol)
                .queryParam("startTime", fromMs)
                .queryParam("endTime", toMs)
                .queryParam("limit", 1000)
                .build().toUri();
        log.info("Binance REST fundingRecords: {}", uri);
        String json = getGuarded(uri);
        if (json == null) return null;
        try {
            List<FundingRecord> out = new ArrayList<>();
            for (JsonNode r : MAPPER.readValue(json, ArrayNode.class)) {
                BigDecimal rate = r.path("fundingRate").asDecimal(null);
                BigDecimal mark = r.path("markPrice").asDecimal(null);
                if (rate == null || mark == null) continue;
                out.add(new FundingRecord(r.path("fundingTime").asLong(0L), rate, mark));
            }
            out.sort(Comparator.comparingLong(FundingRecord::fundingTime));
            return out;
        } catch (Exception e) {
            log.warn("解析资金费结算记录失败 symbol={}: {}", symbol, e.toString());
            return null;
        }
    }

}
