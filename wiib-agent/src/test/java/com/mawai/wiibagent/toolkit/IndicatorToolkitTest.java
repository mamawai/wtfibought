package com.mawai.wiibagent.toolkit;
import com.mawai.wiibquant.market.service.KlineFetcher;

import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.market.indicator.CryptoIndicatorCalculator;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IndicatorToolkitTest {

    /** 主动买入量固定 400 */
    private static KlineBar bar(long t, String o, String h, String l, String c, String v) {
        return new KlineBar(t, t + 299_999L, new BigDecimal(o), new BigDecimal(h),
                new BigDecimal(l), new BigDecimal(c), new BigDecimal(v), new BigDecimal("400.0"));
    }

    @Test
    void toCalcRowsKeepsCalcAllContract() {
        List<BigDecimal[]> rows = IndicatorToolkit.toCalcRows(
                List.of(bar(1720000000000L, "100", "110", "95", "105", "1000")));

        assertThat(rows).hasSize(1);
        // calcAll 契约：每行 [high, low, close, volume]
        assertThat(rows.get(0)[0]).isEqualByComparingTo("110");
        assertThat(rows.get(0)[1]).isEqualByComparingTo("95");
        assertThat(rows.get(0)[2]).isEqualByComparingTo("105");
        assertThat(rows.get(0)[3]).isEqualByComparingTo("1000");
    }

    @Test
    void intervalValidation() {
        assertThat(IndicatorToolkit.validateInterval("1h")).isNull();
        assertThat(IndicatorToolkit.validateInterval("15m")).isNull();
        assertThat(IndicatorToolkit.validateInterval("3m")).contains("interval");
        assertThat(IndicatorToolkit.validateInterval(null)).contains("interval");
    }

    @Test
    void compactKlineRowsKeepOhlcvOrder() {
        String out = IndicatorToolkit.toCompactRows(
                List.of(bar(1720000000000L, "100.0", "110", "95", "105", "1000")));

        // [time,open,high,low,close,volume,takerBuyVolume]：time 是开盘时刻的新加坡时间，数值的尾随零砍掉
        assertThat(out).isEqualTo("[[\"2024-07-03 17:46\",100,110,95,105,1000,400]]");
    }

    /** 没有主动买入量的 K 线：那一格是 null，位置不变 */
    @Test
    void compactKlineRowWithoutTakerBuyVolumeWritesNull() {
        KlineBar noTaker = new KlineBar(1720000000000L, 1720000299999L, new BigDecimal("100"), new BigDecimal("110"),
                new BigDecimal("95"), new BigDecimal("105"), new BigDecimal("1000"));

        assertThat(IndicatorToolkit.toCompactRows(List.of(noTaker)))
                .isEqualTo("[[\"2024-07-03 17:46\",100,110,95,105,1000,null]]");
    }

    /** 2025-09-04 23:33 新加坡 = 15:33:00 UTC = 1_756_999_980_000 */
    @Test
    void 传截止时间_按新加坡时间换成毫秒交给取数层_不传就是截止现在() {
        KlineFetcher fetcher = mock(KlineFetcher.class);
        when(fetcher.fetch("BTCUSDT", "1h", 192, 1_756_999_980_000L))
                .thenReturn(List.of(bar(1_756_996_800_000L, "100", "110", "95", "105", "1000")));
        IndicatorToolkit toolkit = new IndicatorToolkit(fetcher);

        assertThat(toolkit.klines("BTCUSDT", "1h", "2025-09-04 23:33", null)).contains("2025-09-04 22:40");
        assertThat(toolkit.klines("BTCUSDT", "1h", null, null)).contains("unavailable");
        verify(fetcher).fetch("BTCUSDT", "1h", 192, null);
    }

    // ==================== kline_structure 工具层 ====================

    /**
     * 合成 Binance 原始格式 K 线（前 10 个字段，到主动买入量为止）。
     * 用正弦造起伏，好让 swing 检测真有拐点可找——一条直线测不出摆动点。
     */
    private static String syntheticKlines(int n) {
        ArrayNode arr = MAPPER.createArrayNode();
        for (int i = 0; i < n; i++) {
            long t = 1_700_000_000_000L + i * 300_000L;
            double base = 100 + Math.sin(i / 5.0) * 10;
            ArrayNode k = arr.addArray();
            k.add(t);
            k.add(String.valueOf(base));
            k.add(String.valueOf(base + 2));
            k.add(String.valueOf(base - 2));
            k.add(String.valueOf(base + 1));
            k.add(String.valueOf(10 + i));
            k.add(t + 299_999L);
            k.add("0");                       // 成交额
            k.add(0);                         // 笔数
            k.add(String.valueOf(4 + i));     // 主动买入量
        }
        return MAPPER.writeValueAsString(arr);
    }

    /**
     * 上游最多能给 availableBars 根，且按 limit 截断——与真实 Binance 一致。
     * 不看 limit 的桩会让"两个工具取了不同窗口"这类问题在测试里隐身。
     */
    private static IndicatorToolkit toolkitWith(int availableBars) {
        BinanceRestClient client = mock(BinanceRestClient.class);
        when(client.getFuturesKlines(anyString(), anyString(), anyInt(), isNull()))
                .thenAnswer(inv -> syntheticKlines(Math.min(inv.getArgument(2), availableBars)));
        return new IndicatorToolkit(new KlineFetcher(client, 60_000));
    }

    /** 上游给不出数据（熔断 / 网络失败）。 */
    private static IndicatorToolkit toolkitUnavailable() {
        BinanceRestClient client = mock(BinanceRestClient.class);
        when(client.getFuturesKlines(anyString(), anyString(), anyInt(), isNull())).thenReturn(null);
        return new IndicatorToolkit(new KlineFetcher(client, 60_000));
    }

    private static ToolCallback callback(IndicatorToolkit toolkit, String name) {
        return Arrays.stream(MethodToolCallbackProvider.builder().toolObjects(toolkit)
                        .build().getToolCallbacks())
                .filter(c -> name.equals(c.getToolDefinition().name()))
                .findFirst().orElseThrow();
    }

    /** indicators 只传序列那两个参数，周期都用默认 */
    private static String indicators(IndicatorToolkit toolkit, String interval, Integer series, List<String> fields) {
        return toolkit.indicators("BTCUSDT", interval, null, series, fields, null, null, null, null, null, null, null,
                null, null, null);
    }

    /** kline_structure 只传前几个参数，算法参数都用默认 */
    private static String structure(IndicatorToolkit toolkit, String interval, Integer swingWindow, Integer lastN,
                                    Boolean includeBars, Boolean includeSwingSegments) {
        return toolkit.klineStructure("BTCUSDT", interval, swingWindow, lastN, includeBars, includeSwingSegments, null,
                null, null, null, null, null, null, null, null);
    }

    @Test
    void klineStructureExposesOnlySymbolAndIntervalAsRequired() {
        // 调优参数必须是可选的：标成必填会逼模型每轮都猜一个值，
        // 而它们是流派选择，没意见时就该走默认
        JsonNode schema = MAPPER.readTree(
                callback(toolkitWith(80), "kline_structure")
                        .getToolDefinition().inputSchema());

        assertThat(schema.get("required")).extracting(JsonNode::asString).containsExactlyInAnyOrder("symbol", "interval");
        assertThat(schema.get("properties").propertyNames())
                .contains("symbol", "interval", "swingWindow", "lastN", "includeBars", "includeSwingSegments",
                        "equalSegments", "focusRadius", "topVolumeBars", "maPeriods", "atrPeriod", "volBinCount",
                        "volBinTop", "recentSwingLevels");
    }

    /** 默认输出带近端和关键点附近的原始 K 线，不带按摆动点切的逐段量价；后者传 includeSwingSegments=true 才有；均线位置不带判读标签 */
    @Test
    void klineStructureReturnsNeutralBlocks() {
        String out = structure(toolkitWith(80), "5m", null, null, null, null);
        JsonNode o = MAPPER.readTree(out);

        assertThat(o.get("errors")).isEmpty();
        assertThat(o.propertyNames()).contains("meta", "range", "bar_stats", "swings",
                "segments_equal", "volume", "volatility", "ma_context",
                "levels", "focus_bars").doesNotContain("segments_swing");
        assertThat(o.get("swings")).isNotEmpty();
        assertThat(o.get("ma_context").has("stacked")).isFalse();
        // 中性事实层的底线：不许出现判读词
        assertThat(out).doesNotContain("bullish", "bearish", "reversal", "breakout");

        JsonNode withLegs = MAPPER.readTree(structure(toolkitWith(80), "5m", null, null, null, true));
        assertThat(withLegs.get("segments_swing")).isNotEmpty();
    }

    /** 算法参数传了就用，越界夹住：分段 99 夹到 12，均线 999 夹到 180，ATR 周期 20 的字段名跟着变，量价分布只给 3 箱 */
    @Test
    void klineStructurePassesAndClampsTheAlgorithmParameters() {
        JsonNode o = MAPPER.readTree(toolkitWith(192).klineStructure("BTCUSDT", "1h", null, null, false, null, null,
                99, 0, 2, List.of(10, 999), 20, 30, 3, 2));

        assertThat(o.get("segments_equal")).hasSize(12);
        assertThat(o.get("ma_context").propertyNames()).contains("ma10", "ma180");
        assertThat(o.get("volatility").propertyNames()).contains("atr20", "avg_tr_20").doesNotContain("atr14");
        assertThat(o.get("volume").get("top_bars")).hasSize(2);
        assertThat(o.get("levels").get("vol_bin_count").asInt()).isEqualTo(30);
        assertThat(o.get("levels").get("vol_bins")).hasSize(3);
        assertThat(o.get("levels").get("recent_swing_highs").size()).isLessThanOrEqualTo(2);
    }

    @Test
    void klineStructureAtrMatchesIndicatorsTool() {
        // 两个工具的 atr14 必须逐位相同：ATR 走 Wilder RMA、记忆很长，
        // 样本窗口不同就会算出不同的值，模型两边看到对不上的数字无从判断该信谁。
        // 桩按 limit 截断，这条才验得到两边取的是同一个窗口
        IndicatorToolkit toolkit = toolkitWith(300);

        BigDecimal fromStructure = MAPPER.readTree(structure(toolkit, "1h", null, null, false, null))
                .get("volatility").path("atr14").asDecimal(null);
        BigDecimal fromIndicators = MAPPER.readTree(indicators(toolkit, "1h", null, null))
                .path("atr14").asDecimal(null);

        assertThat(fromStructure).isEqualByComparingTo(fromIndicators);
    }

    // ==================== 在走的末根 ====================

    /** syntheticKlines(192) 末根的 openTime / closeTime */
    private static final long LAST_OPEN = 1_700_000_000_000L + 191 * 300_000L;
    private static final long LAST_CLOSE = LAST_OPEN + 299_999L;

    /** 前 bars 根算的指标，前面是末根的开盘时刻 */
    private static String expectedIndicators(int bars) {
        List<KlineBar> all = KlineHistoryStore.parseRawFuturesKlines(syntheticKlines(192));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("time", SGT.format(all.get(bars - 1).openTime()));
        out.putAll(CryptoIndicatorCalculator.calcAll(IndicatorToolkit.toCalcRows(all.subList(0, bars))));
        return MAPPER.writeValueAsString(out);
    }

    @Test
    void indicatorsSkipTheFormingBar() {
        // 唤醒时末根才开了几秒：量比这类数掺进它全是噪声，指标按已收盘的 191 根算，time 是第 191 根
        IndicatorToolkit toolkit = toolkitWith(192);
        toolkit.nowMs = () -> LAST_OPEN + 1_000L;

        assertThat(indicators(toolkit, "5m", null, null)).isEqualTo(expectedIndicators(191));
    }

    @Test
    void indicatorsKeepTheLastBarOnceClosed() {
        // 刚过边界、币安还没切出新一根时，末根已收盘，不能再剔
        IndicatorToolkit toolkit = toolkitWith(192);
        toolkit.nowMs = () -> LAST_CLOSE + 1L;

        assertThat(indicators(toolkit, "5m", null, null)).isEqualTo(expectedIndicators(192));
    }

    // ==================== indicators 的序列 ====================

    /**
     * 带 series：time 一列、close 一列加各指标一列，旧在前，末一格就是单点那份（close 是刚收盘那根的收盘价）；
     * 不出判读标签；其余部分和不带时一样；根数夹到 1~48
     */
    @Test
    void indicatorsSeriesEndsWithTheSinglePointValues() {
        IndicatorToolkit toolkit = toolkitWith(192);
        JsonNode point = MAPPER.readTree(indicators(toolkit, "1h", null, null));
        ObjectNode out = (ObjectNode) MAPPER.readTree(indicators(toolkit, "1h", 999, null));
        JsonNode series = out.remove("series");

        assertThat(out).isEqualTo(point);
        assertThat(point.propertyNames()).doesNotContain("rsi14_trend", "ma_alignment", "macd_cross", "macd_hist_trend",
                "obv_trend", "close_trend");
        assertThat(series.get("time")).hasSize(IndicatorToolkit.MAX_SERIES);
        assertThat(series.propertyNames()).contains("time", "close", "rsi14", "adx", "atr14", "boll_bandwidth");
        assertThat(series.get("adx").get(IndicatorToolkit.MAX_SERIES - 1).decimalValue())
                .isEqualByComparingTo(point.get("adx").decimalValue());
        // 合成的 192 根都已收盘：序列末一格的 close 就是 klines 末行的收盘价
        assertThat(series.get("close").get(IndicatorToolkit.MAX_SERIES - 1).decimalValue())
                .isEqualByComparingTo(MAPPER.readTree(toolkit.klines("BTCUSDT", "1h", null, null)).get(191).get(4).decimalValue());
        assertThat(MAPPER.readTree(indicators(toolkit, "1h", 0, null)).get("series").get("time")).hasSize(1);
    }

    /** fields 只留点名的几列，close 也能点；截到那一根不够 99 根的没有 ma99，那一格是 null，各列照样对齐 */
    @Test
    void indicatorsSeriesKeepsNamedFieldsAndAlignsMissingValues() {
        JsonNode series = MAPPER.readTree(indicators(toolkitWith(121), "1h", 48, List.of("ma99", "rsi14", "close")))
                .get("series");

        assertThat(series.propertyNames()).containsExactly("time", "close", "ma99", "rsi14");
        assertThat(series.get("close")).hasSize(48);
        assertThat(series.get("ma99")).hasSize(48);
        assertThat(series.get("ma99").get(24).isNull()).isTrue();
        assertThat(series.get("ma99").get(25).isNull()).isFalse();
    }

    /** fields 里有序列里没有的名字：报错，列出认不出的和可用的 */
    @Test
    void indicatorsSeriesRejectsUnknownFields() {
        JsonNode out = MAPPER.readTree(indicators(toolkitWith(192), "1h", 12, List.of("adx", "bandwidth")));

        assertThat(out.path("available").asBoolean(true)).isFalse();
        assertThat(out.path("reason").asString("")).contains("[bandwidth]").contains("close").contains("boll_bandwidth");
    }

    /** fields 里点了 time：不报错，它本来就总在 */
    @Test
    void indicatorsSeriesAcceptsTimeInFields() {
        JsonNode out = MAPPER.readTree(indicators(toolkitWith(192), "1h", 12, List.of("time", "close", "rsi14")));

        assertThat(out.get("series").propertyNames()).containsExactly("time", "close", "rsi14");
    }

    // ==================== indicators 的周期 ====================

    /** 不传周期：字段和名字里的周期还是默认那组 */
    @Test
    void indicatorsDefaultPeriodsKeepTheFieldNames() {
        JsonNode o = MAPPER.readTree(indicators(toolkitWith(192), "1h", null, null));

        assertThat(o.propertyNames()).containsExactly("time", "ma7", "ma25", "ma99", "ema12", "ema20", "ema26", "rsi14",
                "macd_dif", "macd_dea", "macd_hist", "boll_upper", "boll_mid", "boll_lower", "boll_pb", "boll_bandwidth",
                "atr14", "kdj_k", "kdj_d", "kdj_j", "adx", "plus_di", "minus_di", "obv", "obv_ma20", "volume_ma20",
                "volume_ratio");
    }

    /**
     * 传了周期就按它算，名字里带周期的字段跟着变；
     * 序列最早一点截到第 145 根，截到那一根不够 180 根的点没有 ma180，那一格是 null
     */
    @Test
    void indicatorsUseThePassedPeriods() {
        IndicatorToolkit toolkit = toolkitWith(192);
        ObjectNode o = (ObjectNode) MAPPER.readTree(toolkit.indicators("BTCUSDT", "1h", null, 48, null, List.of(30, 180),
                List.of(50), 21, List.of(5, 35, 5), 30, 2.5, 20, List.of(14, 3, 3), 20, 30));
        JsonNode series = o.remove("series");

        assertThat(o.propertyNames()).contains("ma30", "ma180", "ema50", "rsi21", "macd_hist", "boll_upper", "atr20",
                        "kdj_k", "adx", "obv_ma30", "volume_ma30", "volume_ratio")
                .doesNotContain("ma7", "ma25", "ma99", "ema12", "rsi14", "atr14", "obv_ma20", "volume_ma20");
        // 布林中轨就是同周期的 MA；ATR 和 kline_structure 同周期同值
        assertThat(o.get("boll_mid").decimalValue()).isEqualByComparingTo(o.get("ma30").decimalValue());
        assertThat(o.get("atr20").decimalValue()).isEqualByComparingTo(MAPPER.readTree(toolkit.klineStructure("BTCUSDT",
                "1h", null, null, false, null, null, null, null, null, null, 20, null, null, null))
                .get("volatility").get("atr20").decimalValue());
        // 2.5 倍标准差的上轨离中轨是 2 倍时的 1.25 倍
        JsonNode twoSigma = MAPPER.readTree(toolkit.indicators("BTCUSDT", "1h", null, null, null, null, null, null, null,
                30, null, null, null, null, null));
        BigDecimal band = o.get("boll_upper").decimalValue().subtract(o.get("boll_mid").decimalValue());
        BigDecimal band2 = twoSigma.get("boll_upper").decimalValue().subtract(twoSigma.get("boll_mid").decimalValue());
        assertThat(band.divide(band2, 6, RoundingMode.HALF_UP)).isEqualByComparingTo("1.25");
        // MACD、KDJ、ADX 的字段名不带周期：换了周期，值和默认周期算的不一样
        for (String field : List.of("macd_hist", "kdj_k", "adx")) {
            assertThat(o.get(field).decimalValue()).as(field).isNotEqualByComparingTo(twoSigma.get(field).decimalValue());
        }

        assertThat(series.propertyNames()).contains("ma180", "rsi21", "atr20").doesNotContain("rsi14");
        assertThat(series.get("ma180").get(34).isNull()).isTrue();
        assertThat(series.get("ma180").get(35).isNull()).isFalse();
    }

    /** 周期越界不替它改：报错，原因里写着范围 */
    @Test
    void indicatorsRejectOutOfRangePeriods() {
        JsonNode out = MAPPER.readTree(toolkitWith(192).indicators("BTCUSDT", "1h", null, null, null, List.of(7, 200),
                null, null, null, null, null, null, null, null, null));

        assertThat(out.path("available").asBoolean(true)).isFalse();
        assertThat(out.path("reason").asString("")).isEqualTo("maPeriods must be 1-4 periods, each 2-180, got [7, 200]");
    }

    @Test
    void klineStructureSkipsTheFormingBarButKlinesKeepsIt() {
        // 结构摘要同样只看已收盘的；klines 照旧给全 192 行（末行 close 就是最新价），idx 仍一一对应
        IndicatorToolkit toolkit = toolkitWith(192);
        toolkit.nowMs = () -> LAST_OPEN + 1_000L;

        JsonNode structure = MAPPER.readTree(structure(toolkit, "5m", null, null, false, null));
        assertThat(structure.get("meta").path("bar_count").asInt(0)).isEqualTo(191);
        assertThat(structure.get("meta").path("end_time").asString()).isEqualTo(SGT.format(LAST_OPEN - 300_000L));
        assertThat(MAPPER.readTree(toolkit.klines("BTCUSDT", "5m", null, null))).hasSize(192);
    }

    /** last 只给最近几行，末行还是最新那根；每行末尾是主动买入量 */
    @Test
    void klinesLastKeepsOnlyTheMostRecentRows() {
        IndicatorToolkit toolkit = toolkitWith(192);
        JsonNode all = MAPPER.readTree(toolkit.klines("BTCUSDT", "5m", null, null));

        JsonNode tail = MAPPER.readTree(toolkit.klines("BTCUSDT", "5m", null, 3));

        assertThat(tail).hasSize(3);
        assertThat(tail.get(2)).isEqualTo(all.get(191));
        assertThat(tail.get(2).get(0).asString()).isEqualTo(SGT.format(LAST_OPEN));
        // 合成数据里第 i 根的主动买入量是 4 + i
        assertThat(tail.get(2).get(6).decimalValue()).isEqualByComparingTo("195");
    }

    @Test
    void klineStructureDropsFocusBarsOnRequest() {
        String out = structure(toolkitWith(80), "5m", null, null, false, null);

        assertThat(MAPPER.readTree(out).has("focus_bars")).isFalse();
    }

    @Test
    void klineStructureClampsAbsurdSwingWindow() {
        // 窗口开到比数据还长时 swings 会空，但不许炸——夹取后照常出其余字段
        String out = structure(toolkitWith(80), "5m", 9999, -5, null, null);
        JsonNode o = MAPPER.readTree(out);

        assertThat(o.get("errors")).isEmpty();
        assertThat(o.get("meta").path("swing_window").asInt(0)).isEqualTo(50);
    }

    @Test
    void klineStructureDegradesWhenDataUnavailable() {
        // 熔断/网络失败时 getFuturesKlines 给 null，工具要报不可用而不是抛异常
        String out = structure(toolkitUnavailable(), "5m", null, null, null, null);

        assertThat(MAPPER.readTree(out).path("available").asBoolean(false)).isFalse();
    }

    @Test
    void klineStructureRejectsBadInterval() {
        String out = structure(toolkitWith(80), "1m", null, null, null, null);

        assertThat(MAPPER.readTree(out).path("reason").asString(null)).contains("interval");
    }
}
