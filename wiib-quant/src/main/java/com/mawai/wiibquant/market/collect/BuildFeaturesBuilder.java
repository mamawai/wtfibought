package com.mawai.wiibquant.market.collect;

import com.mawai.wiibcommon.enums.KlineInterval;
import com.mawai.wiibquant.external.deribit.DeribitClient;
import com.mawai.wiibquant.market.domain.FeatureSnapshot;
import com.mawai.wiibquant.market.service.DeribitOptionBook;
import com.mawai.wiibquant.market.indicator.CryptoIndicatorCalculator;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 特征工程：从原始市场数据构建 FeatureSnapshot（多周期指标、价格变化、期权 IV、恐贪指数），
 * 衍生品与微结构那部分不打分，原样读数由 {@link MarketReadings} 给。
 */
@Slf4j
public final class BuildFeaturesBuilder {

    /** 爆仓流超过这么久没来消息，爆仓额的 0 就可能是没收到 */
    private static final long FORCE_ORDER_STALE_MS = Duration.ofMinutes(3).toMillis();

    private final Supplier<KlineInterval> decisionIntervalSupplier;
    /** 墙钟注入点：末根走没走完要测得了 */
    LongSupplier nowMs = System::currentTimeMillis;

    public BuildFeaturesBuilder(KlineInterval decisionInterval) {
        this(() -> decisionInterval);
    }

    public BuildFeaturesBuilder(Supplier<KlineInterval> decisionIntervalSupplier) {
        this.decisionIntervalSupplier = decisionIntervalSupplier;
    }

    /**
     * 各窗口的涨跌幅：{窗口, 用哪个周期的 K 线, 往回数几根}。
     * 起点是"最后一根已收盘的"再往回数这么多根的收盘价，终点是现价；周期取细的，起点比窗口早出来的不到一根。
     */
    private static final String[][] PRICE_CHANGE_SOURCES = {
            {"5m", "1m", "5"}, {"15m", "1m", "15"}, {"30m", "1m", "30"},
            {"1h", "1m", "60"}, {"4h", "5m", "48"}, {"24h", "15m", "96"},
    };

    /**
     * 特征构建入口；rawData 缺键按空值兜底，缺什么打什么质量标记。
     * 回包三样：feature_snapshot、price_change_map、readings（{@link MarketReadings}）。
     */
    @SuppressWarnings("unchecked")
    public Map<String, Object> buildFeatures(String symbol, Map<String, Object> rawData) {
        long startMs = System.currentTimeMillis();
        var klineMap = (Map<String, Map<String, String>>) rawData.getOrDefault("kline_map", Map.of());
        var tickerMap = (Map<String, String>) rawData.getOrDefault("ticker_map", Map.of());
        var fundingRateMap = (Map<String, String>) rawData.getOrDefault("funding_rate_map", Map.of());
        var premiumKlineMap = (Map<String, String>) rawData.getOrDefault("premium_kline_map", Map.of());
        var oiHistMap = (Map<String, String>) rawData.getOrDefault("oi_hist_map", Map.of());
        var longShortRatioMap = (Map<String, String>) rawData.getOrDefault("long_short_ratio_map", Map.of());
        var topTraderPositionMap = (Map<String, String>) rawData.getOrDefault("top_trader_position_map", Map.of());
        var forceOrdersMap = (Map<String, String>) rawData.getOrDefault("force_orders_map", Map.of());
        String fearGreedData = (String) rawData.getOrDefault("fear_greed_data", "{}");
        String dvolData = (String) rawData.getOrDefault("dvol_data", null);
        String bookSummaryData = (String) rawData.getOrDefault("option_book_summary", null);

        Map<String, String> rawKlines = klineMap.getOrDefault(symbol, Map.of());
        log.info("[Q2.0] build_features开始 symbol={} K线周期={}", symbol, rawKlines.keySet());

        // 1. 技术指标计算（多周期）
        Map<String, Map<String, Object>> indicatorsByTf = new HashMap<>();
        Map<String, List<BigDecimal[]>> klinesByInterval = new HashMap<>();

        long nowMs = this.nowMs.getAsLong();
        for (var entry : rawKlines.entrySet()) {
            String interval = entry.getKey();
            List<BigDecimal[]> klines = CryptoIndicatorCalculator.parseKlines(entry.getValue());
            if (klines.size() < 30) continue;
            // 指标只按已收盘的算；整串留着在走的末根，现价要用它
            indicatorsByTf.put(interval, CryptoIndicatorCalculator.calcAll(closedRows(klines, nowMs)));
            klinesByInterval.put(interval, klines);
        }
        log.info("[Q2.1] 指标计算完成 有效周期={}", indicatorsByTf.keySet());

        // 2. 价格变化
        Map<String, BigDecimal> priceChanges = new LinkedHashMap<>();
        for (String[] src : PRICE_CHANGE_SOURCES) {
            List<BigDecimal[]> klines = klinesByInterval.get(src[1]);
            if (klines == null) continue;
            List<BigDecimal[]> closed = closedRows(klines, nowMs);
            int bars = Integer.parseInt(src[2]);
            if (closed.size() <= bars) continue;
            BigDecimal change = CryptoIndicatorCalculator.pctChange(
                    closed.get(closed.size() - 1 - bars)[2], klines.getLast()[2]);
            if (change != null) priceChanges.put(src[0], change);
        }

        // 3. 最新价格
        BigDecimal lastPrice = extractLastPrice(tickerMap.get(symbol), klinesByInterval.get("1m"));

        // 4. 衍生品与微结构的原始读数
        ObjectNode readings = MarketReadings.build(symbol, rawData, nowMs);

        // 5. 恐惧贪婪指数
        Integer fearGreedIndex = calcFearGreed(fearGreedData);

        // 6. 决策周期的 ATR
        BigDecimal atr = extractAtr(indicatorsByTf, decisionIntervalSupplier.get().getCode());

        // 7. 期权 IV 特征（Deribit）
        double[] dvol = parseDvol(dvolData, nowMs);
        OptionIv iv = parseOptionIv(bookSummaryData, lastPrice, Instant.now());
        if (dvol[0] > 0 || iv.atmIv() > 0) {
            log.info("[Q2.3.iv] dvol={} dvol24hAgo={} atmIv={} skew25d={} termSlope={}",
                    String.format("%.1f", dvol[0]), String.format("%.1f", dvol[1]), String.format("%.1f", iv.atmIv()),
                    String.format("%.2f", iv.skew25d()), String.format("%.2f", iv.termSlope()));
        }

        // 8. 数据质量标记
        List<String> qualityFlags = new ArrayList<>();
        if (indicatorsByTf.isEmpty()) qualityFlags.add("NO_INDICATORS");
        if (lastPrice == null) qualityFlags.add("NO_PRICE");
        addMissingTimeframeFlags(qualityFlags, rawKlines, indicatorsByTf);
        if (!fundingRateMap.containsKey(symbol)) qualityFlags.add("NO_FUNDING");
        if (!premiumKlineMap.containsKey(symbol)) qualityFlags.add("NO_PREMIUM_INDEX");
        if (!longShortRatioMap.containsKey(symbol)) qualityFlags.add("NO_LONG_SHORT_RATIO");
        if (!topTraderPositionMap.containsKey(symbol)) qualityFlags.add("NO_TOP_TRADER");
        if (fearGreedIndex == null) qualityFlags.add("NO_FEAR_GREED");
        if (!oiHistMap.containsKey(symbol)) qualityFlags.add("NO_OI_HISTORY");
        // 只在平台在采这个币的爆仓时判；从没收到过消息（时刻是 0）也算
        String forceOrders = forceOrdersMap.get(symbol);
        if (forceOrders != null && nowMs - MAPPER.readTree(forceOrders).path("streamLastMessageMs").asLong()
                > FORCE_ORDER_STALE_MS) {
            qualityFlags.add("STALE_FORCE_ORDER");
        }
        // Deribit 上本来就没有期权的币不算缺
        if (DeribitClient.supports(DeribitClient.coinOf(symbol)) && dvol[0] <= 0 && iv.atmIv() <= 0) {
            qualityFlags.add("NO_OPTION_IV");
        }
        if (atr == null) qualityFlags.add("NO_ATR");
        if (qualityFlags.stream().anyMatch(flag -> flag.startsWith("MISSING_TF_"))) {
            qualityFlags.add("PARTIAL_KLINE_DATA");
        }

        FeatureSnapshot snapshot = new FeatureSnapshot(symbol, LocalDateTime.now(), lastPrice,
                indicatorsByTf, priceChanges,
                fearGreedIndex, atr,
                dvol[0], dvol[1], iv.atmIv(), iv.skew25d(), iv.termSlope(), qualityFlags);
        log.info("[Q2.4] build_features完成 price={} qualityFlags={} 耗时{}ms",
                lastPrice, qualityFlags, System.currentTimeMillis() - startMs);

        return Map.of("feature_snapshot", snapshot, "price_change_map", priceChanges, "readings", readings);
    }

    private BigDecimal extractLastPrice(String tickerJson, List<BigDecimal[]> klines1m) {
        if (tickerJson != null) {
            try {
                ObjectNode t = MAPPER.readValue(tickerJson, ObjectNode.class);
                String p = t.path("lastPrice").asString(null);
                if (p == null || p.isBlank()) {
                    p = t.path("price").asString(null);
                }
                if (p != null) return new BigDecimal(p);
            } catch (Exception ignored) {}
        }
        // fallback: 最新1m close
        return klines1m != null ? klines1m.getLast()[2] : null;
    }

    /** 去掉末尾还在走的那根（[6] 是 closeTime）；null 原样回 */
    private static List<BigDecimal[]> closedRows(List<BigDecimal[]> klines, long nowMs) {
        return klines != null && !klines.isEmpty() && klines.getLast()[6].longValue() >= nowMs
                ? klines.subList(0, klines.size() - 1) : klines;
    }

    private BigDecimal extractAtr(Map<String, Map<String, Object>> indicators, String tf) {
        Map<String, Object> ind = indicators.get(tf);
        if (ind == null) return null;
        Object v = ind.get("atr14");
        if (v instanceof BigDecimal bd) return bd;
        if (v instanceof Number n) return BigDecimal.valueOf(n.doubleValue());
        return null;
    }

    private void addMissingTimeframeFlags(List<String> qualityFlags,
                                          Map<String, String> rawKlines,
                                          Map<String, Map<String, Object>> indicatorsByTf) {
        // 周期表必须与 CollectDataNode 的采集列表一致：没去采的周期缺席不是故障，不该打质量标记
        for (String timeframe : List.of("1m", "5m", "15m", "1h", "4h", "1d")) {
            if (!rawKlines.containsKey(timeframe)) {
                qualityFlags.add("MISSING_TF_" + timeframe.toUpperCase());
                continue;
            }
            if (!indicatorsByTf.containsKey(timeframe)) {
                qualityFlags.add("INSUFFICIENT_BARS_" + timeframe.toUpperCase());
            }
        }
    }

    /**
     * 恐惧贪婪指数解析。返回当前值(0-100)，没取到或解析失败返回 null。
     */
    static Integer calcFearGreed(String fearGreedJson) {
        if (fearGreedJson == null || fearGreedJson.isBlank() || "{}".equals(fearGreedJson)) return null;
        try {
            JsonNode data = MAPPER.readValue(fearGreedJson, ObjectNode.class).path("data");
            if (data.isEmpty() || !data.get(0).has("value")) return null;
            return data.get(0).path("value").asInt();
        } catch (Exception e) {
            log.warn("[Q2] 恐惧贪婪指数解析失败: {}", e.getMessage());
            return null;
        }
    }

    /**
     * 解析 Deribit DVOL 小时线。
     * 响应: {"result":{"data":[[ts,open,high,low,close], ...]}}，旧在前。
     *
     * @return [最新一根的 close, 24 小时前所在那一根的 open]，没有的那项是 0
     */
    static double[] parseDvol(String dvolJson, long nowMs) {
        double[] dvol = {0, 0};
        if (dvolJson == null || dvolJson.isBlank()) return dvol;
        try {
            JsonNode data = MAPPER.readValue(dvolJson, ObjectNode.class).get("result").path("data");
            if (data.isEmpty()) return dvol;
            dvol[0] = data.get(data.size() - 1).path(4).asDouble(0);
            long dayAgo = nowMs - Duration.ofHours(24).toMillis();
            for (JsonNode candle : data) {
                // 开盘时刻不晚于 24 小时前的最后一根，就是 24 小时前所在的那根
                if (candle.path(0).asLong() <= dayAgo) dvol[1] = candle.path(1).asDouble(0);
            }
            return dvol;
        } catch (Exception e) {
            log.warn("[Q2.iv] DVOL解析失败: {}", e.getMessage());
            return dvol;
        }
    }

    /**
     * 近月的期权 IV 读数。
     *
     * @param atmIv     近月 ATM IV，没有可用的到期日是 0
     * @param skew25d   近月虚值 call 减虚值 put 的 IV，档位不够是 null
     * @param termSlope 次近月 ATM IV 减近月 ATM IV，没有次近月是 null
     */
    record OptionIv(double atmIv, Double skew25d, Double termSlope) {
        static final OptionIv EMPTY = new OptionIv(0, null, null);
    }

    /**
     * 从 Deribit book_summary_by_currency 计算 ATM IV、25d skew、term structure slope。
     * 响应: {"result":[{instrument_name:"BTC-28MAR25-90000-C", mark_iv:55.2, underlying_price:84000, ...}]}
     * <p>
     * 策略：
     * - 按到期日分组，找最近到期日（>1天）
     * - ATM: strike 最接近 underlying_price 的 call 的 mark_iv
     * - 25d skew 近似: OTM 5-8% call IV - OTM 5-8% put IV（正=call贵=看涨偏好）
     * - term slope: 次近到期 ATM IV - 最近到期 ATM IV（正=远期IV更高=contango）
     *
     * @param now 当前时刻，距交割不足一天的到期日按它剔掉
     */
    static OptionIv parseOptionIv(String bookSummaryJson, BigDecimal lastPrice, Instant now) {
        if (bookSummaryJson == null || bookSummaryJson.isBlank() || lastPrice == null) return OptionIv.EMPTY;
        try {
            double spot = lastPrice.doubleValue();
            if (spot <= 0) return OptionIv.EMPTY;

            // 解析和各到期日的读数统一走 DeribitOptionBook(日期格式坑见其注释)；
            // 一天内交割的不要：临近交割 IV 不稳，每天 08:00 UTC 换到下一个到期日时读数还会突跳。
            // 取近月/次近月
            List<DeribitOptionBook.ExpiryIv> expiries = DeribitOptionBook.parse(bookSummaryJson)
                    .expiryIvs(spot, now.plus(Duration.ofDays(1)));
            if (expiries.isEmpty()) return OptionIv.EMPTY;

            double atmIv = expiries.getFirst().atmIv();
            Double termSlope = expiries.size() >= 2 ? expiries.get(1).atmIv() - atmIv : null;
            return new OptionIv(atmIv, expiries.getFirst().otmSkew(), termSlope);
        } catch (Exception e) {
            log.warn("[Q2.iv] 期权IV解析失败: {}", e.getMessage());
            return OptionIv.EMPTY;
        }
    }
}
