package com.mawai.wiibquant.market.collect;

import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibquant.external.deribit.DeribitClient;
import com.mawai.wiibcommon.market.ForceOrderService;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.node.ObjectNode;

import java.math.RoundingMode;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 市场数据采集：虚拟线程并行采集K线(6周期)、ticker、funding、溢价指数K线、OI、多空比、强平、期权面(DVOL/盘面)、FGI。
 */
@Slf4j
public class CollectDataNode {

    private static final long COLLECT_TIMEOUT_SECONDS = 10L;
    /** 爆仓额汇总的几个窗口：回包里的名字和各自的分钟数 */
    private static final String[] LIQUIDATION_WINDOWS = {"last5m", "last30m", "last4h", "last24h"};
    private static final int[] LIQUIDATION_MINUTES = {5, 30, 240, 1440};

    private final BinanceRestClient binanceRestClient;
    private final ForceOrderService forceOrderService;
    private final DeribitClient deribitClient;
    /** 爆仓流入库的币（配置币池）；池外的币库里没有爆仓记录，不当成 0 给出去 */
    private final Set<String> liquidationSymbols;

    public CollectDataNode(BinanceRestClient binanceRestClient, ForceOrderService forceOrderService,
                           DeribitClient deribitClient, Set<String> liquidationSymbols) {
        this.binanceRestClient = binanceRestClient;
        this.forceOrderService = forceOrderService;
        this.deribitClient = deribitClient;
        this.liquidationSymbols = liquidationSymbols;
    }

    /** 采集入口；preFetchedFearGreed 非空则跳过 FGI 拉取（调度器可能已预取）。 */
    public Map<String, Object> collect(String symbol, String preFetchedFearGreed) {
        long startMs = System.currentTimeMillis();
        log.info("[Q1.0] collect_data开始 symbol={}", symbol);

        Map<String, Map<String, String>> klineMap = new HashMap<>();
        Map<String, String> tickerMap = new HashMap<>();
        Map<String, String> fundingRateMap = new HashMap<>();
        Map<String, String> premiumKlineMap = new HashMap<>();
        Map<String, String> openInterestHistMap = new HashMap<>();
        Map<String, String> longShortRatioMap = new HashMap<>();
        Map<String, String> forceOrdersMap = new HashMap<>();
        Map<String, String> topTraderPositionMap = new HashMap<>();

        // FGI：全市场通用，调度器可能已预取
        boolean skipFearGreed = preFetchedFearGreed != null
                && !preFetchedFearGreed.isBlank() && !"{}".equals(preFetchedFearGreed);
        String fearGreedData = skipFearGreed ? preFetchedFearGreed : "{}";
        String dvolData = null;
        String bookSummaryData = null;
        // 根数 = 下游真正读多少 + 递归指标收敛要多少。
        // 收敛实测(2000根作基准)：ADX14 到 60 根收敛到 0.3%，ATR14 要 100 根，120 对三个短周期都够且有余量；
        // price_change 最远回看 1m 60 根、5m 48 根、15m 96 根，主动买卖量读 5m 最近 12 根；
        // 1h、4h、1d 的指标没有下游读取，price_change 也不用它们。
        // 谁都不能低于 30——BuildFeaturesBuilder 那里 <30 根整条周期直接跳过，还会连带打质量标记。
        String[] intervals = {"1m", "5m", "15m", "1h", "4h", "1d"};
        int[] limits = {120, 120, 120, 48, 40, 40};

        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(COLLECT_TIMEOUT_SECONDS);
        // 不能用 try-with-resources：ExecutorService.close() 会等待任务结束，可能抵消整轮 deadline。
        //noinspection resource
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        try {

            // 并行采集全部数据（合约API）
            @SuppressWarnings("unchecked")
            Future<String>[] klineFutures = new Future[intervals.length];
            for (int i = 0; i < intervals.length; i++) {
                int idx = i;
                klineFutures[i] = executor.submit(
                        () -> binanceRestClient.getFuturesKlines(symbol, intervals[idx], limits[idx], null));
            }
            var tickerF = executor.submit(() -> binanceRestClient.getFutures24hTicker(symbol));
            var fundingF = executor.submit(() -> binanceRestClient.getPremiumIndex(symbol));
            // 以下几条都是 5m 一个点：溢价指数和两个多空比取 288 个盖住 24 小时，持仓量取 49 个正好够到 4 小时前
            var premiumKlineF = executor.submit(() -> binanceRestClient.getPremiumIndexKlines(symbol, "5m", 288));
            var oiHistF = executor.submit(() -> binanceRestClient.getOpenInterestHist(symbol, "5m", 49));
            var lsrF = executor.submit(() -> binanceRestClient.getLongShortRatio(symbol));
            Future<String> forceOrdersF = liquidationSymbols.contains(symbol)
                    ? executor.submit(() -> buildForceOrdersJson(symbol)) : null;
            var topTraderF = executor.submit(() -> binanceRestClient.getTopTraderPositionRatio(symbol, "5m", 288));
            var fearGreedF = skipFearGreed ? null
                    : executor.submit(() -> binanceRestClient.getFearGreedIndex(2));
            String coin = DeribitClient.coinOf(symbol);

            // Deribit 期权 IV 数据（并行采集，失败不影响主流程；BTC/ETH 有 DVOL+期权簿，SOL/XRP 只有期权簿，其余币跳过）
            boolean deribitOk = deribitClient != null && DeribitClient.supports(coin);
            Future<String> dvolF = deribitOk && DeribitClient.hasDvol(coin)
                    ? executor.submit(() -> deribitClient.getDvolIndex(coin, 3600)) : null;
            Future<String> bookSummaryF = deribitOk
                    ? executor.submit(() -> deribitClient.getBookSummaryByCurrency(coin)) : null;

            // 收集K线
            Map<String, String> klines = new HashMap<>();
            for (int i = 0; i < intervals.length; i++) {
                String data = safeGet(klineFutures[i], "K线" + intervals[i], deadlineNanos);
                if (data != null) klines.put(intervals[i], data);
            }
            klineMap.put(symbol, klines);

            // 收集其他数据
            tickerMap.put(symbol, safeGet(tickerF, "ticker", deadlineNanos));
            putIfNotNull(fundingRateMap, symbol, safeGet(fundingF, "funding", deadlineNanos));
            putIfNotNull(premiumKlineMap, symbol, safeGet(premiumKlineF, "premiumIndexKlines", deadlineNanos));
            putIfNotNull(openInterestHistMap, symbol, safeGet(oiHistF, "openInterestHist", deadlineNanos));
            putIfNotNull(longShortRatioMap, symbol, safeGet(lsrF, "longShortRatio", deadlineNanos));
            putIfNotNull(forceOrdersMap, symbol, forceOrdersF != null ? safeGet(forceOrdersF, "forceOrders", deadlineNanos) : null);
            putIfNotNull(topTraderPositionMap, symbol, safeGet(topTraderF, "topTraderPosition", deadlineNanos));

            // 恐惧贪婪
            if (!skipFearGreed) {
                String rawFearGreed = safeGet(fearGreedF, "fearGreed", deadlineNanos);
                if (rawFearGreed != null && !rawFearGreed.isBlank()) {
                    fearGreedData = rawFearGreed;
                }
            }

            // Deribit IV
            dvolData = dvolF != null ? safeGet(dvolF, "dvol", deadlineNanos) : null;
            bookSummaryData = bookSummaryF != null ? safeGet(bookSummaryF, "bookSummary", deadlineNanos) : null;
        } catch (Exception e) {
            log.warn("[Q1] collect_data采集异常: {}", e.getMessage());
        } finally {
            executor.shutdownNow();
        }

        // 判断数据可用性
        Map<String, String> kline = klineMap.get(symbol);
        String ticker = tickerMap.get(symbol);
        boolean klineOk = kline != null && kline.values().stream().anyMatch(v -> v != null && !v.isBlank());
        boolean dataAvailable = klineOk && ticker != null && !ticker.isBlank();
        log.info("[Q1.1] collect_data完成 symbol={} futuresKlines={} dataAvailable={} ticker={} funding={} premiumKlines={} oiHist={} lsr={} forceOrders={} topTrader={} fearGreed={}chars 耗时{}ms",
                symbol, kline != null ? kline.size() : 0,
                dataAvailable,
                ticker != null,
                fundingRateMap.containsKey(symbol), premiumKlineMap.containsKey(symbol),
                openInterestHistMap.containsKey(symbol), longShortRatioMap.containsKey(symbol),
                forceOrdersMap.containsKey(symbol), topTraderPositionMap.containsKey(symbol),
                fearGreedData.length(),
                System.currentTimeMillis() - startMs);

        Map<String, Object> result = new HashMap<>();
        result.put("kline_map", klineMap);
        result.put("ticker_map", tickerMap);
        result.put("funding_rate_map", fundingRateMap);
        result.put("premium_kline_map", premiumKlineMap);
        result.put("oi_hist_map", openInterestHistMap);
        result.put("long_short_ratio_map", longShortRatioMap);
        result.put("force_orders_map", forceOrdersMap);
        result.put("top_trader_position_map", topTraderPositionMap);
        result.put("fear_greed_data", fearGreedData);
        result.put("data_available", dataAvailable);
        if (dvolData != null) result.put("dvol_data", dvolData);
        if (bookSummaryData != null) result.put("option_book_summary", bookSummaryData);
        return result;
    }

    private String safeGet(Future<String> f, String label, long deadlineNanos) {
        long remainingNanos = deadlineNanos - System.nanoTime();
        if (remainingNanos <= 0 && !f.isDone()) {
            f.cancel(true);
            log.warn("[Q1] {}采集超时，已取消", label);
            return null;
        }
        try {
            return f.get(Math.max(remainingNanos, 0), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            f.cancel(true);
            log.warn("[Q1] {}采集超时，已取消", label);
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            f.cancel(true);
            log.warn("[Q1] {}采集被中断，已取消", label);
            return null;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.warn("[Q1] {}采集失败: {}", label, cause.toString());
            return null;
        } catch (CancellationException e) {
            log.warn("[Q1] {}采集已取消", label);
            return null;
        }
    }

    private void putIfNotNull(Map<String, String> map, String key, String value) {
        if (value != null) map.put(key, value);
    }

    /**
     * MarketReadings 读的格式：{streamLastMessageMs, windows:{last5m:{longUsd, shortUsd, count}, ...}}。
     * 各窗口在库里汇总，没有记录是 0；streamLastMessageMs 是 feed 最近一次收到强平流消息的时刻，从没收到过是 0
     */
    private String buildForceOrdersJson(String symbol) {
        ObjectNode out = MAPPER.createObjectNode().put("streamLastMessageMs", forceOrderService.streamLastMessageMs());
        ObjectNode windows = out.putObject("windows");
        for (int i = 0; i < LIQUIDATION_WINDOWS.length; i++) {
            ForceOrderService.RecentTotals totals = forceOrderService.recentTotals(symbol, LIQUIDATION_MINUTES[i]);
            windows.putObject(LIQUIDATION_WINDOWS[i])
                    .put("longUsd", totals.longAmount().setScale(0, RoundingMode.HALF_UP))
                    .put("shortUsd", totals.shortAmount().setScale(0, RoundingMode.HALF_UP))
                    .put("count", totals.count());
        }
        return MAPPER.writeValueAsString(out);
    }
}
