package com.mawai.wiibquant.market.collect;

import com.mawai.wiibcommon.market.OrderFlowAggregator;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 原始读数：各数据源的最新值原样给出、对照点按时刻取对了；没取到的那段不出现，爆仓没记录是 0 */
class MarketReadingsTest {

    /** 2026-11-10 12:00:00 新加坡时间 */
    private static final long NOW = 1794283200000L;
    private static final long M5 = 300_000L;
    private static final long HOUR = 3_600_000L;

    /** K 线那一层采集时总在，这里一个周期都没取到 */
    private static final Map<String, Map<String, String>> NO_KLINES = Map.of("ETHUSDT", Map.of());

    private static Map<String, Object> raw(String key, String json) {
        return Map.of("kline_map", NO_KLINES, key, Map.of("ETHUSDT", json));
    }

    /** 一串 5m 点：第 i 个（0 最早）在 NOW 往前 (count-1-i) 个 5 分钟，字段由 fields 给；给 null 的那个点缺着 */
    private static String points(int count, IntFunction<String> fields) {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < count; i++) {
            String point = fields.apply(i);
            if (point != null) {
                json.append(json.length() == 1 ? "" : ",").append('{').append(point)
                        .append(",\"timestamp\":").append(NOW - (count - 1 - i) * M5).append('}');
            }
        }
        return json.append(']').toString();
    }

    /** 一根 K 线形状的行：开盘时刻、开高低收、成交量、收盘时刻、主动买量 */
    private static String bar(long open, String high, String low, String close, String volume, String takerBuy) {
        return "[%d,\"0\",\"%s\",\"%s\",\"%s\",\"%s\",%d,\"0\",0,\"%s\",\"0\",\"0\"]"
                .formatted(open, high, low, close, volume, open + M5 - 1, takerBuy);
    }

    /** 49 个点正好盖住 4 小时：1 小时前、4 小时前各取那一刻的点，最低最高在整串里找 */
    @Test
    void accountLongShortGivesLatestEarlierPointsAndRange() {
        String json = points(49, i -> "\"longShortRatio\":\"" + (i == 20 ? "0.80" : i == 30 ? "1.90" : "%.2f".formatted(1 + i / 100.0))
                + "\",\"longAccount\":\"0.6\",\"shortAccount\":\"0.4\"");

        ObjectNode r = MarketReadings.build("ETHUSDT", raw("long_short_ratio_map", json), NOW);

        assertThat(r.path("accountLongShort").toString()).isEqualTo("{\"ratio\":1.48,\"longAccount\":0.6,\"shortAccount\":0.4,"
                + "\"time\":\"11-10 12:00\",\"ratio1hAgo\":1.36,\"ratio4hAgo\":1.00,\"low24h\":0.80,\"high24h\":1.90}");
    }

    /**
     * 对照点按时间戳找、不按倒数第几个数：中间缺了一个点，1 小时前照样是 11:00 那个；
     * 4 小时前和它旁边的点都缺着（最近的差 10 分钟），就没有 4 小时前这一项。币数去掉补位的尾零，美元值留到整数
     */
    @Test
    void openInterestPicksEarlierPointsByTimestamp() {
        String json = points(49, i -> i < 2 || i == 40 ? null
                : "\"sumOpenInterest\":\"" + (i == 48 ? "2012.12500000" : (1964 + i) + ".00000000")
                + "\",\"sumOpenInterestValue\":\"" + (1964 + i) * 2000 + ".49999999\"");

        ObjectNode r = MarketReadings.build("ETHUSDT", raw("oi_hist_map", json), NOW);

        assertThat(r.path("openInterest").toString()).isEqualTo("{\"coins\":2012.125,\"usd\":4024000,"
                + "\"time\":\"11-10 12:00\",\"coins1hAgo\":2000,\"usd1hAgo\":4000000}");
    }

    /** 这一串只有 10 分钟长：够不到 1 小时前，就只有最新值和这一串里的最低最高 */
    @Test
    void topTraderWithoutEarlierPointsGivesOnlyLatestAndRange() {
        String json = points(3, i -> "\"longShortRatio\":\"" + new String[]{"0.98", "1.05", "1.13"}[i] + "\"");

        ObjectNode r = MarketReadings.build("ETHUSDT", raw("top_trader_position_map", json), NOW);

        assertThat(r.path("topTraderPositionLongShort").toString()).isEqualTo(
                "{\"ratio\":1.13,\"time\":\"11-10 12:00\",\"low24h\":0.98,\"high24h\":1.13}");
    }

    /** 14 根 5m K 线、末根 12:00 开盘还在走：给它前面 12 根，每根 [开盘时刻, 主动买量, 成交量减主动买量] */
    @Test
    void takerVolumeGivesTheLastTwelveClosedBars() {
        StringBuilder klines = new StringBuilder("[");
        for (int j = 0; j < 14; j++) {
            klines.append(j == 0 ? "" : ",").append(bar(NOW - (13 - j) * M5, "1", "1", "1", (100 + j) + ".5", (40 + j) + ".25"));
        }
        Map<String, Object> raw = Map.of("kline_map", Map.of("ETHUSDT", Map.of("5m", klines.append(']').toString())));

        JsonNode rows = MarketReadings.build("ETHUSDT", raw, NOW + 30_000).path("takerVolume5m");

        assertThat(rows).hasSize(12);
        assertThat(rows.get(0).toString()).isEqualTo("[\"11:00\",41.25,60.25]");
        assertThat(rows.get(11).toString()).isEqualTo("[\"11:55\",52.25,60.25]");
    }

    /**
     * 溢价指数按基点给：现在的值是在走那根的收盘；1 小时前是 11:00 收盘那根的收盘；
     * 4 小时前那一刻之前最后收盘的一根离它 25 分钟，没有这一项；最低最高取各根收盘值里的
     */
    @Test
    void premiumIndexGivesNowEarlierClosesAndRangeInBps() {
        String klines = "[" + String.join(",",
                bar(NOW - 4 * HOUR - 6 * M5, "0.0015", "0.0008", "0.0009", "0", "0"),
                bar(NOW - HOUR - M5, "0.0001", "-0.0012", "-0.0003", "0", "0"),
                bar(NOW - M5, "0", "-0.0004", "-0.0002", "0", "0"),
                bar(NOW, "0.0005", "-0.0005", "-0.00042931", "0", "0")) + "]";

        ObjectNode r = MarketReadings.build("ETHUSDT", raw("premium_kline_map", klines), NOW + 30_000);

        assertThat(r.path("premiumIndex").toString()).isEqualTo(
                "{\"bps\":-4.29,\"bps1hAgo\":-3.00,\"low24h\":-4.29,\"high24h\":9.00}");
    }

    /** 各窗口的汇总原样给，强平流最近收到消息的时刻成文；从没收到过（0）就没有这一项 */
    @Test
    void liquidationsCarryWindowsAndStreamTime() {
        String windows = "{\"last5m\":{\"longUsd\":0,\"shortUsd\":500,\"count\":1},\"last24h\":{\"longUsd\":3000,\"shortUsd\":500,\"count\":3}}";

        ObjectNode r = MarketReadings.build("ETHUSDT", raw("force_orders_map",
                "{\"streamLastMessageMs\":" + (NOW - 60_000) + ",\"windows\":" + windows + "}"), NOW);
        assertThat(r.path("liquidations").toString()).isEqualTo("{\"last5m\":{\"longUsd\":0,\"shortUsd\":500,\"count\":1},"
                + "\"last24h\":{\"longUsd\":3000,\"shortUsd\":500,\"count\":3},\"streamLastMessage\":\"11-10 11:59\"}");

        ObjectNode never = MarketReadings.build("ETHUSDT", raw("force_orders_map",
                "{\"streamLastMessageMs\":0,\"windows\":" + windows + "}"), NOW);
        assertThat(never.path("liquidations").has("streamLastMessage")).isFalse();
    }

    /** 什么都没取到：一段都不出现 */
    @Test
    void missingSourcesAreAbsent() {
        assertThat(MarketReadings.build("ETHUSDT", Map.of("kline_map", NO_KLINES), NOW).isEmpty()).isTrue();
    }

    /** 一个数据源的回包不是预期的形状：只丢它那一段，别的段照出 */
    @Test
    void malformedSourceDropsOnlyItsOwnSection() {
        Map<String, Object> raw = Map.of(
                "kline_map", NO_KLINES,
                "oi_hist_map", Map.of("ETHUSDT", "<html>502 Bad Gateway</html>"),
                "funding_rate_map", Map.of("ETHUSDT", "{\"markPrice\":\"2001.50\",\"indexPrice\":\"2002.10\","
                        + "\"lastFundingRate\":\"0.00004567\",\"nextFundingTime\":" + (NOW + 4 * HOUR) + "}"));

        ObjectNode r = MarketReadings.build("ETHUSDT", raw, NOW);

        assertThat(r.toString()).isEqualTo("{\"funding\":{\"rate\":0.00004567,\"nextFundingTime\":\"11-10 16:00\","
                + "\"markPrice\":2001.50,\"indexPrice\":2002.10}}");
    }

    /** 回包写明实际盖住的窗口和门槛；不到 10 笔整段不出，标记是 NO_AGG_TRADE；有这一段但 30 秒没来新成交是 STALE_AGG_TRADE */
    @Test
    void tradesGiveRawAmountsAndTheirOwnQualityFlag() {
        OrderFlowAggregator flow = mock(OrderFlowAggregator.class);
        when(flow.hasData("ETHUSDT")).thenReturn(true);
        // 留着的成交只盖住了 150 秒：回包写的是实际盖住的
        when(flow.getMetrics("ETHUSDT", 180, 50_000)).thenReturn(new OrderFlowAggregator.Metrics(120000.4, 80000.6, 60000, 0, 42, 150));

        ObjectNode trades = MarketReadings.trades("ETHUSDT", flow, 180, 50_000);

        assertThat(trades.toString()).isEqualTo("{\"windowSeconds\":150,\"takerBuyUsd\":120000,"
                + "\"takerSellUsd\":80001,\"largeBuyUsd\":60000,\"largeSellUsd\":0,\"largeThresholdUsd\":50000,\"count\":42}");
        when(flow.getLastUpdateMs("ETHUSDT")).thenReturn(NOW - 30_000);
        assertThat(MarketReadings.tradesFlag("ETHUSDT", flow, trades, NOW)).isNull();
        when(flow.getLastUpdateMs("ETHUSDT")).thenReturn(NOW - 30_001);
        assertThat(MarketReadings.tradesFlag("ETHUSDT", flow, trades, NOW)).isEqualTo("STALE_AGG_TRADE");

        when(flow.getMetrics("ETHUSDT", 180, 50_000)).thenReturn(new OrderFlowAggregator.Metrics(100, 0, 0, 0, 9, 180));
        ObjectNode tooFew = MarketReadings.trades("ETHUSDT", flow, 180, 50_000);
        assertThat(tooFew).isNull();
        assertThat(MarketReadings.tradesFlag("ETHUSDT", flow, tooFew, NOW)).isEqualTo("NO_AGG_TRADE");
    }
}
