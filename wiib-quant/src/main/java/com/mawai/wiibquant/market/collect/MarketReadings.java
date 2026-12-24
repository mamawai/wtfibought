package com.mawai.wiibquant.market.collect;

import com.mawai.wiibcommon.market.OrderFlowAggregator;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 衍生品与微结构的原始读数：每个数据源的最新值原样给，再带上之前是多少（1 小时前、4 小时前、24 小时里的最低最高），不打分。
 * 哪个数据源这次没取到、或者回包算不出来，它那一段就不出现；爆仓那段只有平台在采的币才有，在采而没有记录是 0。
 * 逐笔成交那段不在 {@link #build} 里，调用方要的时候用 {@link #trades} 现算。时刻都按新加坡时间成文。
 */
@Slf4j
public final class MarketReadings {

    private static final ZoneId ZONE = ZoneId.of("Asia/Singapore");
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZONE);
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm").withZone(ZONE);
    private static final long HOUR_MS = 3_600_000L;
    /** 持仓量、两个多空比、溢价指数 K 线都是 5 分钟一个点 */
    private static final long POINT_MS = 300_000L;
    /** 对照点给几小时前的 */
    private static final int[] AGO_HOURS = {1, 4};
    /** 主动买卖量给最近多少根走完的 5m K 线（一小时） */
    private static final int TAKER_ROWS = 12;
    private static final BigDecimal BPS = BigDecimal.valueOf(10_000);
    /** 逐笔成交只传了大单门槛时看最近多少秒 */
    public static final int TRADES_WINDOW_SECONDS = 180;
    /** 逐笔成交少于这么多笔当没有 */
    private static final int MIN_TRADES = 10;
    /** 成交 Stream 超过这么久没来新成交算断流 */
    private static final long TRADES_STALE_MS = 30_000L;

    private MarketReadings() {
    }

    /** @param rawData {@link CollectDataNode#collect} 的回包 */
    public static ObjectNode build(String symbol, Map<String, Object> rawData, long nowMs) {
        ObjectNode out = MAPPER.createObjectNode();
        section(out, "accountLongShort", symbol, () -> accountLongShort(out, raw(rawData, "long_short_ratio_map", symbol)));
        section(out, "openInterest", symbol, () -> openInterest(out, raw(rawData, "oi_hist_map", symbol)));
        section(out, "topTraderPositionLongShort", symbol, () -> topTrader(out, raw(rawData, "top_trader_position_map", symbol)));
        section(out, "takerVolume5m", symbol, () -> takerVolume(out, klines5m(rawData, symbol), nowMs));
        section(out, "funding", symbol, () -> funding(out, raw(rawData, "funding_rate_map", symbol)));
        section(out, "premiumIndex", symbol, () -> premiumIndex(out, raw(rawData, "premium_kline_map", symbol), nowMs));
        section(out, "liquidations", symbol, () -> liquidations(out, raw(rawData, "force_orders_map", symbol)));
        return out;
    }

    /** 各段各算各的：哪个数据源的回包不是预期的形状，只丢它那一段，别的段照出 */
    private static void section(ObjectNode out, String field, String symbol, Runnable build) {
        try {
            build.run();
        } catch (RuntimeException e) {
            out.remove(field);
            log.warn("[MarketReadings] {} 的 {} 算不出来: {}", symbol, field, e.toString());
        }
    }

    @SuppressWarnings("unchecked")
    private static ArrayNode raw(Map<String, Object> rawData, String key, String symbol) {
        String json = ((Map<String, String>) rawData.getOrDefault(key, Map.of())).get(symbol);
        if (json == null) {
            return null;
        }
        JsonNode node = MAPPER.readTree(json);
        // 资金费和爆仓汇总是单个对象，包成一个元素的数组，取法统一
        return node.isArray() ? (ArrayNode) node : MAPPER.createArrayNode().add(node);
    }

    @SuppressWarnings("unchecked")
    private static ArrayNode klines5m(Map<String, Object> rawData, String symbol) {
        var klineMap = (Map<String, Map<String, String>>) rawData.getOrDefault("kline_map", Map.of());
        String json = klineMap.getOrDefault(symbol, Map.of()).get("5m");
        return json == null ? null : (ArrayNode) MAPPER.readTree(json);
    }

    /** 账户多空比：最新一个点的比值与多空账户占比，加 1 小时前、4 小时前的比值和 24 小时里的最低最高 */
    private static void accountLongShort(ObjectNode out, ArrayNode points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        JsonNode last = points.get(points.size() - 1);
        ObjectNode lsr = out.putObject("accountLongShort")
                .put("ratio", last.path("longShortRatio").asDecimal(null))
                .put("longAccount", last.path("longAccount").asDecimal(null))
                .put("shortAccount", last.path("shortAccount").asDecimal(null))
                .put("time", time(last));
        ratioHistory(lsr, points);
    }

    /** 持仓量：最新一个点的币数和美元值，加 1 小时前、4 小时前的 */
    private static void openInterest(ObjectNode out, ArrayNode points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        JsonNode last = points.get(points.size() - 1);
        ObjectNode oi = out.putObject("openInterest")
                .put("coins", coins(last))
                .put("usd", usd(last))
                .put("time", time(last));
        for (int hours : AGO_HOURS) {
            JsonNode ago = pointBefore(points, hours);
            if (ago != null) {
                oi.put("coins" + hours + "hAgo", coins(ago)).put("usd" + hours + "hAgo", usd(ago));
            }
        }
    }

    /** 币数去掉补位的尾零 */
    private static BigDecimal coins(JsonNode point) {
        BigDecimal v = point.path("sumOpenInterest").asDecimal(null).stripTrailingZeros();
        // 整千整万去完尾零会变成科学计数
        return v.scale() < 0 ? v.setScale(0) : v;
    }

    /** 美元值只留到整数 */
    private static BigDecimal usd(JsonNode point) {
        return point.path("sumOpenInterestValue").asDecimal(null).setScale(0, RoundingMode.HALF_UP);
    }

    /** 大户持仓多空比：最新一个点，加 1 小时前、4 小时前的比值和 24 小时里的最低最高 */
    private static void topTrader(ObjectNode out, ArrayNode points) {
        if (points == null || points.isEmpty()) {
            return;
        }
        JsonNode last = points.get(points.size() - 1);
        ObjectNode lsr = out.putObject("topTraderPositionLongShort")
                .put("ratio", last.path("longShortRatio").asDecimal(null))
                .put("time", time(last));
        ratioHistory(lsr, points);
    }

    /** 多空比的对照：1 小时前、4 小时前的比值，和这一串点（24 小时）里比值的最低最高 */
    private static void ratioHistory(ObjectNode lsr, ArrayNode points) {
        for (int hours : AGO_HOURS) {
            JsonNode ago = pointBefore(points, hours);
            if (ago != null) {
                lsr.put("ratio" + hours + "hAgo", ago.path("longShortRatio").asDecimal(null));
            }
        }
        BigDecimal low = null;
        BigDecimal high = null;
        for (JsonNode p : points) {
            BigDecimal ratio = p.path("longShortRatio").asDecimal(null);
            low = low == null ? ratio : low.min(ratio);
            high = high == null ? ratio : high.max(ratio);
        }
        lsr.put("low24h", low).put("high24h", high);
    }

    /** 比最新那个点早 hours 小时的点：按时间戳找最近的，离那一刻超过一个点距（5 分钟）就是没有 */
    private static JsonNode pointBefore(ArrayNode points, int hours) {
        long target = points.get(points.size() - 1).path("timestamp").asLong() - hours * HOUR_MS;
        JsonNode nearest = points.get(0);
        for (JsonNode p : points) {
            if (Math.abs(p.path("timestamp").asLong() - target) < Math.abs(nearest.path("timestamp").asLong() - target)) {
                nearest = p;
            }
        }
        return Math.abs(nearest.path("timestamp").asLong() - target) > POINT_MS ? null : nearest;
    }

    /**
     * 主动买卖量：最近 12 根走完的 5m K 线，每根一行 [开盘时刻, 主动买量, 主动卖量]（币数），旧在前。
     * 卖量是成交量减主动买量；末尾还在走的那根不给
     */
    private static void takerVolume(ObjectNode out, ArrayNode klines, long nowMs) {
        if (klines == null) {
            return;
        }
        // [0] 开盘时刻 [5] 成交量 [6] 收盘时刻 [9] 主动买量
        int end = klines.size();
        if (end > 0 && klines.get(end - 1).get(6).asLong() >= nowMs) {
            end--;
        }
        if (end == 0) {
            return;
        }
        ArrayNode rows = out.putArray("takerVolume5m");
        for (int i = Math.max(0, end - TAKER_ROWS); i < end; i++) {
            JsonNode k = klines.get(i);
            BigDecimal buy = k.get(9).asDecimal();
            rows.addArray().add(CLOCK.format(Instant.ofEpochMilli(k.get(0).asLong())))
                    .add(buy).add(k.get(5).asDecimal().subtract(buy));
        }
    }

    /** 资金费：下一次结算的预估费率（结算前会变）、下次结算时刻、标记价、指数价 */
    private static void funding(ObjectNode out, ArrayNode premium) {
        if (premium == null) {
            return;
        }
        JsonNode p = premium.get(0);
        out.putObject("funding")
                .put("rate", p.path("lastFundingRate").asDecimal(null))
                .put("nextFundingTime", TIME.format(Instant.ofEpochMilli(p.path("nextFundingTime").asLong())))
                .put("markPrice", p.path("markPrice").asDecimal(null))
                .put("indexPrice", p.path("indexPrice").asDecimal(null));
    }

    /**
     * 溢价指数（合约相对指数价的溢价，基点）：现在的值、1 小时前、4 小时前，和这一串 K 线（24 小时）各根收盘值里的最低最高。
     * 现在的值是末根（还在走）的收盘；N 小时前取那一刻之前最后一根收盘的 K 线的收盘，它离那一刻超过一根（5 分钟）就是没有
     */
    private static void premiumIndex(ObjectNode out, ArrayNode klines, long nowMs) {
        if (klines == null || klines.isEmpty()) {
            return;
        }
        // [4] 收盘 [6] 收盘时刻
        ObjectNode premium = out.putObject("premiumIndex").put("bps", bps(klines.get(klines.size() - 1).get(4).asDecimal()));
        for (int hours : AGO_HOURS) {
            long target = nowMs - hours * HOUR_MS;
            JsonNode closed = null;
            for (JsonNode k : klines) {
                if (k.get(6).asLong() <= target) {
                    closed = k;
                }
            }
            if (closed != null && target - closed.get(6).asLong() <= POINT_MS) {
                premium.put("bps" + hours + "hAgo", bps(closed.get(4).asDecimal()));
            }
        }
        // 最低最高按各根的收盘值取：根内的最高最低是瞬时尖刺，量级比平常水平大几倍
        BigDecimal low = klines.get(0).get(4).asDecimal();
        BigDecimal high = low;
        for (JsonNode k : klines) {
            low = low.min(k.get(4).asDecimal());
            high = high.max(k.get(4).asDecimal());
        }
        premium.put("low24h", bps(low)).put("high24h", bps(high));
    }

    /** 小数溢价率转基点：-0.0004 → -4.00 */
    private static BigDecimal bps(BigDecimal rate) {
        return rate.multiply(BPS).setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 爆仓：最近 5 分钟、30 分钟、4 小时、24 小时各自的多头爆仓额、空头爆仓额（USDT）和笔数（{@link CollectDataNode} 在库里汇总好的），
     * 外加 feed 最近一次收到强平流消息的时刻，从没收到过就没有这一项。
     * 平台没在采这个币的爆仓（collected 为 null）就不出这一段；在采、这段时间没有记录是 0
     */
    private static void liquidations(ObjectNode out, ArrayNode collected) {
        if (collected == null) {
            return;
        }
        JsonNode totals = collected.get(0);
        ObjectNode liq = out.putObject("liquidations");
        liq.setAll((ObjectNode) totals.get("windows"));
        long streamMs = totals.get("streamLastMessageMs").asLong();
        if (streamMs > 0) {
            liq.put("streamLastMessage", TIME.format(Instant.ofEpochMilli(streamMs)));
        }
    }

    /**
     * 逐笔成交：最近 windowSeconds 秒主动买入额、主动卖出额（USDT），其中单笔超过 largeUsd 的各多少；
     * 回包里的 windowSeconds 是实际盖住的秒数，成交密、留着的成交够不到窗口起点时比要的短。
     * 平台没在采这个币的逐笔成交、或这段时间不到 {@value #MIN_TRADES} 笔，给 null
     */
    public static ObjectNode trades(String symbol, OrderFlowAggregator orderFlow, int windowSeconds, double largeUsd) {
        if (!orderFlow.hasData(symbol)) {
            return null;
        }
        OrderFlowAggregator.Metrics m = orderFlow.getMetrics(symbol, windowSeconds, largeUsd);
        if (m == null || m.tradeCount() < MIN_TRADES) {
            return null;
        }
        return MAPPER.createObjectNode()
                .put("windowSeconds", m.coveredSeconds())
                .put("takerBuyUsd", Math.round(m.buyUsdt()))
                .put("takerSellUsd", Math.round(m.sellUsdt()))
                .put("largeBuyUsd", Math.round(m.largeBuyUsdt()))
                .put("largeSellUsd", Math.round(m.largeSellUsdt()))
                .put("largeThresholdUsd", (long) largeUsd)
                .put("count", m.tradeCount());
    }

    /**
     * {@link #trades} 这次算出来的结果对应的质量标记：没有这一段是 NO_AGG_TRADE；
     * 有，但成交 Stream 超过 30 秒没来新成交（断流或卡顿）是 STALE_AGG_TRADE；都不是给 null
     */
    public static String tradesFlag(String symbol, OrderFlowAggregator orderFlow, ObjectNode trades, long nowMs) {
        if (trades == null) {
            return "NO_AGG_TRADE";
        }
        long lastTrade = orderFlow.getLastUpdateMs(symbol);
        // 0 是这次没读到时间，不算
        return lastTrade > 0 && nowMs - lastTrade > TRADES_STALE_MS ? "STALE_AGG_TRADE" : null;
    }

    private static String time(JsonNode point) {
        return TIME.format(Instant.ofEpochMilli(point.path("timestamp").asLong()));
    }
}
