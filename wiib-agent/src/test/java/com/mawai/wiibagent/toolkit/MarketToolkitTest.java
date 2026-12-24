package com.mawai.wiibagent.toolkit;
import com.mawai.wiibagent.trader.wakeup.WakeTrace;
import com.mawai.wiibcommon.market.DepthStreamCache;
import com.mawai.wiibcommon.market.OrderFlowAggregator;
import com.mawai.wiibquant.market.service.MarketAssembly;
import com.mawai.wiibquant.market.service.MarketDataService;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MarketToolkitTest {

    private final MarketDataService dataService = mock(MarketDataService.class);
    private final OrderFlowAggregator orderFlow = mock(OrderFlowAggregator.class);
    private final MarketToolkit toolkit = new MarketToolkit(dataService, orderFlow);

    /** 共用造件见 TestAssemblies（record 无法可靠 mock，统一真实构造）。 */
    private MarketAssembly assemblyWithSnapshot() {
        return TestAssemblies.available();
    }

    /** 原始读数原样并进输出，带取数时刻和快照的质量标记；没点名要逐笔成交就没有那一段，也不去读成交；打分字段、regime 标签、恐贪标签都不出现 */
    @Test
    void marketSnapshotOutputsRawReadings() {
        when(dataService.assemble("BTCUSDT")).thenReturn(assemblyWithSnapshot());

        String json = toolkit.marketSnapshot("BTCUSDT", null, null);

        assertThat(json).contains("65000").contains("\"asOf\":\"").contains("\"fearGreed\":72")
                .contains("price_change")
                .contains("\"accountLongShort\":{\"ratio\":1.13}")
                .contains("\"liquidations\":{\"last30m\":{\"longUsd\":562,\"shortUsd\":99,\"count\":4}}")
                .contains("\"qualityFlags\":[\"NO_TOP_TRADER\"]")
                .doesNotContain("\"trades\"")
                .doesNotContain("(Greed)").doesNotContain("lsrExtreme").doesNotContain("liquidationPressure")
                .doesNotContain("regime");
        verifyNoInteractions(orderFlow);
    }

    /** 恐贪指数没取到：字段不出，不拿 0 冒充 */
    @Test
    void marketSnapshotLeavesOutWhatItCouldNotGet() {
        when(dataService.assemble("BTCUSDT")).thenReturn(TestAssemblies.withoutFearGreed());

        JsonNode out = MAPPER.readTree(toolkit.marketSnapshot("BTCUSDT", null, null));

        assertThat(out.has("fearGreed")).isFalse();
    }

    /**
     * 传了窗口和门槛：逐笔成交当场现算、带自己的时刻，越界的夹住（5 秒夹到 30 秒）；
     * 成交 Stream 一分钟没来新成交，这次的质量标记里加 STALE_AGG_TRADE，接在快照自带的后面
     */
    @Test
    void marketSnapshotWorksOutTradesOnlyWhenAsked() {
        when(dataService.assemble("BTCUSDT")).thenReturn(assemblyWithSnapshot());
        when(orderFlow.hasData("BTCUSDT")).thenReturn(true);
        when(orderFlow.getMetrics("BTCUSDT", 30, 200_000))
                .thenReturn(new OrderFlowAggregator.Metrics(5_000_000, 4_000_000, 1_200_000, 0, 321, 30));
        when(orderFlow.getLastUpdateMs("BTCUSDT")).thenReturn(System.currentTimeMillis() - 60_000);

        JsonNode out = MAPPER.readTree(toolkit.marketSnapshot("BTCUSDT", 5, 200_000L));

        JsonNode trades = out.get("trades");
        assertThat(trades.get("windowSeconds").asInt()).isEqualTo(30);
        assertThat(trades.get("largeThresholdUsd").asLong()).isEqualTo(200_000);
        assertThat(trades.get("largeBuyUsd").asLong()).isEqualTo(1_200_000);
        assertThat(trades.has("asOf")).isTrue();
        assertThat(out.get("qualityFlags").toString()).isEqualTo("[\"NO_TOP_TRADER\",\"STALE_AGG_TRADE\"]");
    }

    /** 只传门槛：窗口用 180 秒；这段时间成交不够，没有 trades 这一段，质量标记里是 NO_AGG_TRADE */
    @Test
    void marketSnapshotFlagsMissingTradesWhenAsked() {
        when(dataService.assemble("BTCUSDT")).thenReturn(assemblyWithSnapshot());
        when(orderFlow.hasData("BTCUSDT")).thenReturn(true);
        when(orderFlow.getMetrics("BTCUSDT", 180, 200_000))
                .thenReturn(new OrderFlowAggregator.Metrics(100, 0, 0, 0, 3, 180));

        JsonNode out = MAPPER.readTree(toolkit.marketSnapshot("BTCUSDT", null, 200_000L));

        assertThat(out.has("trades")).isFalse();
        assertThat(out.get("qualityFlags").toString()).isEqualTo("[\"NO_TOP_TRADER\",\"NO_AGG_TRADE\"]");
    }

    /** 一个到期日四档（现价 65000）：平值 call 和 put、虚值 6% 多的 call 和 put 各一档 */
    private static String expiryRows(String expiry, double atmIv, double otmCallIv, double otmPutIv) {
        return String.join(",",
                "{\"instrument_name\":\"BTC-" + expiry + "-65000-C\",\"mark_iv\":" + atmIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-65000-P\",\"mark_iv\":" + atmIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-69000-C\",\"mark_iv\":" + otmCallIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-61000-P\",\"mark_iv\":" + otmPutIv + ",\"underlying_price\":65000}");
    }

    /**
     * DVOL 给现在的和 24 小时前的；到期日一行行给：交割时刻（新加坡时间）、还剩几天、平值 IV、虚值价差，一天内交割的不出。
     * 虚值 call 和 put 一样贵的价差是 0，照给
     */
    @Test
    void optionIvListsEachExpiry() {
        String book = "{\"result\":[" + String.join(",", expiryRows("22SEP26", 40, 41, 42),
                expiryRows("23SEP26", 48.04, 50, 60.126), expiryRows("30SEP26", 55, 54, 54)) + "]}";
        // 09-21 20:00 UTC：22 日 08:00 交割只剩 12 小时，不出；23 日还剩 1.5 天，30 日还剩 8.5 天
        when(dataService.assemble("BTCUSDT")).thenReturn(TestAssemblies.options("BTCUSDT", new BigDecimal("65000"),
                52.0, book, Instant.parse("2026-09-21T20:00:00Z")));

        JsonNode out = MAPPER.readTree(toolkit.optionIv("BTCUSDT"));

        assertThat(out.get("asOf").asString()).isEqualTo("2026-09-22 04:00");
        assertThat(out.get("dvolIndex").asDouble()).isEqualTo(52.0);
        assertThat(out.get("dvolIndex24hAgo").asDouble()).isEqualTo(50.4);
        assertThat(out.get("expiries")).hasSize(2);
        assertThat(out.get("expiries").get(0).toString()).isEqualTo(
                "{\"expiry\":\"2026-09-23 16:00\",\"daysToExpiry\":1.5,\"atmIv\":48.0,\"otmSkew\":-10.13}");
        assertThat(out.get("expiries").get(1).toString()).isEqualTo(
                "{\"expiry\":\"2026-09-30 16:00\",\"daysToExpiry\":8.5,\"atmIv\":55.0,\"otmSkew\":0.00}");
    }

    /** 快照没取到现价：认不出哪档是平值，expiries 这个字段不出，DVOL 照给，不整个报失败 */
    @Test
    void optionIvWithoutLastPriceStillGivesDvol() {
        String book = "{\"result\":[" + expiryRows("30SEP26", 55, 54, 58) + "]}";
        when(dataService.assemble("BTCUSDT")).thenReturn(TestAssemblies.options("BTCUSDT", null, 52.0, book, Instant.now()));

        JsonNode out = MAPPER.readTree(toolkit.optionIv("BTCUSDT"));

        assertThat(out.get("dvolIndex").asDouble()).isEqualTo(52.0);
        assertThat(out.has("expiries")).isFalse();
    }

    /**
     * SOL/XRP 只有期权簿没有 DVOL：不许出 dvolIndex:0 让模型当成读数。这个到期日只有平值两档、没有虚值 5%~8% 的档，
     * 合约数不够不出读数：取到了簿子但没有可用的到期日，expiries 是空数组
     */
    @Test
    void optionIvWithoutDvolOmitsIt() {
        String book = "{\"result\":[{\"instrument_name\":\"SOL_USDC-30SEP26-118-C\",\"mark_iv\":74,\"underlying_price\":118},"
                + "{\"instrument_name\":\"SOL_USDC-30SEP26-118-P\",\"mark_iv\":75,\"underlying_price\":118}]}";
        when(dataService.assemble("SOLUSDT")).thenReturn(TestAssemblies.options("SOLUSDT", new BigDecimal("118"), 0, book,
                Instant.parse("2026-09-21T20:00:00Z")));

        String json = toolkit.optionIv("SOLUSDT");

        assertThat(json).doesNotContain("dvolIndex").contains("\"expiries\":[]");
    }

    /** Deribit 上没有期权的币，和有期权但这次什么都没取到，都报不可用，原因分开写 */
    @Test
    void optionIvTellsNoOptionsFromNotFetched() {
        when(dataService.assemble("DOGEUSDT")).thenReturn(TestAssemblies.options("DOGEUSDT", new BigDecimal("0.2"), 0, null, Instant.now()));
        when(dataService.assemble("BTCUSDT")).thenReturn(TestAssemblies.options("BTCUSDT", new BigDecimal("65000"), 0, null, Instant.now()));

        assertThat(toolkit.optionIv("DOGEUSDT")).isEqualTo("{\"available\":false,\"reason\":\"no options on Deribit for DOGEUSDT\"}");
        assertThat(toolkit.optionIv("BTCUSDT")).isEqualTo(
                "{\"available\":false,\"reason\":\"option data was not fetched this time for BTCUSDT\"}");
    }

    @Test
    void unavailableAssemblyDegradesGracefully() {
        when(dataService.assemble("BTCUSDT")).thenReturn(MarketAssembly.unavailable("BTCUSDT", Map.of()));

        assertThat(toolkit.marketSnapshot("BTCUSDT", null, null)).contains("\"available\":false");
        assertThat(toolkit.optionIv("BTCUSDT")).contains("\"available\":false");
    }

    /** 取数失败必须给模型一个结构完整的 available:false，而不是半截 JSON 或异常字符串 */
    @Test
    void 资金费取数失败返回不可用JSON() {
        when(dataService.fundingHistory("BTCUSDT")).thenReturn(null);

        String json = toolkit.fundingHistory("BTCUSDT");

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"funding data unavailable\"}");
    }

    /** 熔断期两边都只剩过期缓存时工具仍要能正常作答——这是本次改动要救的那条路，也是几个契约字段的锁 */
    @Test
    void 历史与资金费上下文都在时输出完整() {
        // 2025-09-04 16:00 / 2025-09-05 00:00 / 2025-09-04 23:46 新加坡时间
        when(dataService.fundingHistory("BTCUSDT"))
                .thenReturn("[{\"fundingTime\":1756972800000,\"fundingRate\":\"0.0001\"}]");
        when(dataService.premiumIndex("BTCUSDT"))
                .thenReturn("{\"nextFundingTime\":1757001600000,\"lastFundingRate\":\"0.0002\",\"markPrice\":\"100\","
                        + "\"time\":1757000760000}");

        String json = toolkit.fundingHistory("BTCUSDT");

        // 字段的名字和取值都钉住：数据源刚被换掉，换错了模型是看不出来的；时刻给的是新加坡时间，标记价带它自己的时刻
        assertThat(json).contains("\"available\":true")
                .contains("\"time\":\"2025-09-04 16:00\"")
                .contains("\"nextFundingTime\":\"2025-09-05 00:00\"")
                .contains("\"lastFundingRate\":\"0.0002\"")
                .contains("\"markPrice\":\"100\"")
                .contains("\"markPriceTime\":\"2025-09-04 23:46\"");
    }

    /** 资金费上下文取不到时也要给结构完整的不可用，而不是让 NPE 冒成一句 Java 异常喂给模型 */
    @Test
    void 资金费上下文取不到时返回不可用JSON() {
        when(dataService.fundingHistory("BTCUSDT")).thenReturn("[]");
        when(dataService.premiumIndex("BTCUSDT")).thenReturn(null);

        String json = toolkit.fundingHistory("BTCUSDT");

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"funding data unavailable\"}");
    }

    /** feed 的盘口超过 2 秒没更新时同理：挂限价单的 agent 必须明确知道没数据 */
    @Test
    void 盘口取数失败返回不可用JSON() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(null);

        String json = toolkit.orderbookDepth("BTCUSDT", null);

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"orderbook unavailable\"}");
    }

    /** 现在这一帧收到的时刻：2026-11-10 12:30:00（新加坡时间） */
    private static final long NOW_AT = 1794285000000L;

    /**
     * feed 归并好的 BTC 盘口：最小价位 0.1，四个价格单位；20 档以外从 2026-11-10 12:00（新加坡时间）开始攒，
     * 最近一帧 12:30 收到
     */
    private static final DepthStreamCache.Snapshot BTC_LADDERS = new DepthStreamCache.Snapshot(NOW_AT, """
            {"since":1794283200000,"bid":91234.5,"ask":91234.6,"ladders":[
             {"step":"0.1","b":[[91234.5,1.2],[91234.4,0.5]],"a":[[91234.6,0.8],[91234.7,2]]},
             {"step":"1","b":[[91234,1.7]],"a":[[91235,2.8]]},
             {"step":"10","b":[[91230,6.1],[91220,9]],"a":[[91240,7.3]]},
             {"step":"100","b":[[91200,30.5],[91100,41]],"a":[[91300,28.2],[91400,55]]}]}""");

    /**
     * 三帧并排，早的在前：前两帧是存档里离 60、15 分钟前最近的那份，时刻写它实际的（11:30:20、12:14:59）；
     * 每一帧带自己的买一卖一，按它自己的最优价往外排。没点名价格单位：9 万多的币三帧都按 100 归并。
     * 11:30 那帧的时候 20 档以外还没开始攒，没有 farLevelsSince
     */
    @Test
    void 盘口三帧并排_各带自己的时刻和买一卖一() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(BTC_LADDERS);
        when(dataService.orderbookAt("BTCUSDT", NOW_AT - 60 * 60_000)).thenReturn(new DepthStreamCache.Snapshot(1794281420000L, """
                {"since":0,"bid":90480.1,"ask":90480.2,"ladders":[{"step":"100","b":[[90400,12.5]],"a":[[90500,20]]}]}"""));
        when(dataService.orderbookAt("BTCUSDT", NOW_AT - 15 * 60_000)).thenReturn(new DepthStreamCache.Snapshot(1794284099000L, """
                {"since":1794283200000,"bid":91010,"ask":91010.1,"ladders":[{"step":"100","b":[[91000,3.3]],"a":[[91100,44.4]]}]}"""));

        assertThat(toolkit.orderbookDepth("BTCUSDT", null)).isEqualTo(
                "{\"available\":true,\"step\":100,\"steps\":[0.1,1,10,100],\"frames\":["
                        + "{\"minutesAgo\":60,\"at\":\"2026-11-10 11:30:20\",\"bestBid\":90480.1,\"bestAsk\":90480.2,"
                        + "\"bids\":[[90400,12.5]],\"asks\":[[90500,20]]},"
                        + "{\"minutesAgo\":15,\"at\":\"2026-11-10 12:14:59\",\"bestBid\":91010,\"bestAsk\":91010.1,"
                        + "\"bids\":[[91000,3.3]],\"asks\":[[91100,44.4]],\"farLevelsSince\":\"2026-11-10 12:00\"},"
                        + "{\"minutesAgo\":0,\"at\":\"2026-11-10 12:30:00\",\"bestBid\":91234.5,\"bestAsk\":91234.6,"
                        + "\"bids\":[[91200,30.5],[91100,41]],\"asks\":[[91300,28.2],[91400,55]],"
                        + "\"farLevelsSince\":\"2026-11-10 12:00\"}]}");
    }

    /** 存档里那一刻附近没有帧，或者存的那份里没有这次用的价格单位：那一帧只标没有，现在这一帧照给 */
    @Test
    void 盘口存档里没有的帧标明没有() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(BTC_LADDERS);
        // 15 分钟前那份的最小价位当时猜成了 0.2，里面没有 100 这个单位；60 分钟前的没存
        when(dataService.orderbookAt("BTCUSDT", NOW_AT - 15 * 60_000))
                .thenReturn(ladders("91010", "91010.2", "0.2", "2", "20", "200"));

        JsonNode frames = MAPPER.readTree(toolkit.orderbookDepth("BTCUSDT", null)).get("frames");

        assertThat(frames.get(0).toString()).isEqualTo("{\"minutesAgo\":60,\"available\":false}");
        assertThat(frames.get(1).toString()).isEqualTo("{\"minutesAgo\":15,\"available\":false}");
        assertThat(frames.get(2).get("at").asString()).isEqualTo("2026-11-10 12:30:00");
    }

    /** 点名价格单位就给那一份；不在可选范围里的报出有哪些 */
    @Test
    void 盘口可以点名价格单位() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(BTC_LADDERS);

        JsonNode out = MAPPER.readTree(toolkit.orderbookDepth("BTCUSDT", new BigDecimal("10.0")));
        assertThat(out.get("step").asInt()).isEqualTo(10);
        assertThat(out.get("frames").get(2).get("bids").toString()).isEqualTo("[[91230,6.1],[91220,9]]");

        assertThat(toolkit.orderbookDepth("BTCUSDT", new BigDecimal("50"))).isEqualTo(
                "{\"available\":false,\"reason\":\"step 50 not available for BTCUSDT, available: [0.1, 1, 10, 100]\"}");
    }

    /** 默认单位跟着价格走：不到 1 块的币是 0.001；价格涨过最大单位管得到的，用最大那个；最小价位都比它粗的，用最小那个 */
    @Test
    void 盘口默认单位跟着价格走() {
        when(dataService.orderbook("XRPUSDT")).thenReturn(ladders("0.5123", "0.5124", "0.0001", "0.001", "0.01", "0.1"));
        when(dataService.orderbook("BTCUSDT")).thenReturn(ladders("104679.5", "104679.6", "0.1", "1", "10", "100"));
        when(dataService.orderbook("COARSEUSDT")).thenReturn(ladders("0.52", "0.53", "0.01", "0.1", "1", "10"));

        assertThat(MAPPER.readTree(toolkit.orderbookDepth("XRPUSDT", null)).get("step").decimalValue())
                .isEqualByComparingTo("0.001");
        assertThat(MAPPER.readTree(toolkit.orderbookDepth("BTCUSDT", null)).get("step").asInt()).isEqualTo(100);
        assertThat(MAPPER.readTree(toolkit.orderbookDepth("COARSEUSDT", null)).get("step").decimalValue())
                .isEqualByComparingTo("0.01");
    }

    /**
     * 决策记录只留工具回执的前 2000 字，超了事后没法核对：按 BTC 的量级（十万上下的价、每格上千个币带三位小数），
     * 三帧每边都排满 10 行也得在这以内
     */
    @Test
    void 盘口三帧排满也不超过决策记录留的长度() {
        ObjectNode book = MAPPER.createObjectNode().put("since", 1794283200000L)
                .put("bid", new BigDecimal("104679.5")).put("ask", new BigDecimal("104679.6"));
        ArrayNode ladders = book.putArray("ladders");
        for (String step : new String[]{"0.1", "1", "10", "100"}) {
            ObjectNode ladder = ladders.addObject().put("step", step);
            ArrayNode bids = ladder.putArray("b");
            ArrayNode asks = ladder.putArray("a");
            for (int i = 0; i < 10; i++) {
                bids.addArray().add(104600 - 100 * i).add(new BigDecimal("1234.567"));
                asks.addArray().add(104700 + 100 * i).add(new BigDecimal("1234.567"));
            }
        }
        DepthStreamCache.Snapshot full = new DepthStreamCache.Snapshot(NOW_AT, MAPPER.writeValueAsString(book));
        when(dataService.orderbook("BTCUSDT")).thenReturn(full);
        when(dataService.orderbookAt(eq("BTCUSDT"), anyLong())).thenReturn(full);

        String json = toolkit.orderbookDepth("BTCUSDT", null);

        assertThat(MAPPER.readTree(json).get("frames").get(0).get("asks")).hasSize(10);
        assertThat(json.length()).isLessThanOrEqualTo(WakeTrace.PREVIEW_CHARS);
    }

    /** 只用来看选哪个单位的盘口：每个单位买卖各一行，since 是 0 */
    private static DepthStreamCache.Snapshot ladders(String bestBid, String bestAsk, String... steps) {
        ObjectNode book = MAPPER.createObjectNode().put("since", 0)
                .put("bid", new BigDecimal(bestBid)).put("ask", new BigDecimal(bestAsk));
        ArrayNode ladders = book.putArray("ladders");
        for (String step : steps) {
            ObjectNode ladder = ladders.addObject().put("step", step);
            ladder.putArray("b").addArray().add(new BigDecimal(bestBid)).add(1);
            ladder.putArray("a").addArray().add(new BigDecimal(bestAsk)).add(1);
        }
        return new DepthStreamCache.Snapshot(NOW_AT, MAPPER.writeValueAsString(book));
    }
}
