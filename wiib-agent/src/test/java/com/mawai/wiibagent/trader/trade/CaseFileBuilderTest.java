package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

/**
 * 事实表的路径指标：多空两向、到 +0.5R/+1R 用时、第一次收回入场价、出场之后两个方向各走了多远、回没回到过入场价、到没到过第一档止盈；
 * 没 K 线时全空。
 */
class CaseFileBuilderTest {

    /** 整点对齐的起点 */
    private static final long T0 = 1791540000000L;
    private static final long M5 = 300_000L;

    private final KlineHistoryStore store = mock(KlineHistoryStore.class);
    private final CaseFileBuilder builder = new CaseFileBuilder(store);

    @Test
    void longTradePathMetrics() {
        List<KlineBar> bars = new ArrayList<>();
        double[][] in = {
                {100, 101, 99.5, 100.5},
                {100.5, 103, 100, 102.5},
                {102.5, 105.6, 102, 104},
                {104, 104.5, 101, 101.5},
                {101.5, 102, 100.2, 100.3},
                {100.3, 100.8, 98.5, 99},
                {99, 99.5, 98, 98.5},
                {98.5, 99, 97.8, 98.2},
                {98.2, 98.6, 97.5, 98},
                {98, 98.5, 96, 96.5},
                {96.5, 97, 95.5, 96},
                {96, 96.5, 95.2, 95}};
        for (int i = 0; i < in.length; i++) {
            bars.add(bar(T0 + i * M5, in[i]));
        }
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);

        FuturesPositionDTO pos = position("LONG", "100", "95", T0, T0 + 57 * 60_000L);
        AiTraderPlan plan = plan("95", "110", "{\"regime\":\"RANGE\"}");

        CaseFileBuilder.TradeCase c = builder.build(pos, plan);

        assertThat(c.entryCtx().path("regime").asString()).isEqualTo("RANGE");
        CaseFileBuilder.Path p = c.path();
        assertThat(p.mfePrice()).isEqualByComparingTo("105.6");
        assertThat(p.mfeAt()).isEqualTo(T0 + 2 * M5);
        // R = 100 − 95 = 5：最大浮盈 5.6 是 1.12R，最大逆向 4.8 是 0.96R
        assertThat(p.mfeR()).isEqualByComparingTo("1.12");
        assertThat(p.maePrice()).isEqualByComparingTo("95.2");
        assertThat(p.maeR()).isEqualByComparingTo("0.96");
        assertThat(p.minToHalfR()).isEqualTo(5);
        assertThat(p.minTo1R()).isEqualTo(10);
        assertThat(p.firstBackAt()).isEqualTo(T0 + 5 * M5);
        assertThat(p.hourly()).hasSize(1);
        assertThat(p.hourly().getFirst().high()).isEqualByComparingTo("105.6");
        assertThat(p.hourly().getFirst().close()).isEqualByComparingTo("95");
    }

    @Test
    void shortTradeMirrorsDirections() {
        List<KlineBar> bars = new ArrayList<>();
        double[][] in = {
                {100, 100.5, 99, 99.5},
                {99.5, 100, 97, 97.5},
                {97.5, 98, 94, 95},
                {95, 99, 94.5, 98.5},
                {98.5, 103, 98, 101},
                {101, 104.9, 100.5, 104.8}};
        for (int i = 0; i < in.length; i++) {
            bars.add(bar(T0 + i * M5, in[i]));
        }
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);

        FuturesPositionDTO pos = position("SHORT", "100", "104.8", T0, T0 + 27 * 60_000L);
        CaseFileBuilder.Path p = builder.build(pos, plan("105", "90", null)).path();

        assertThat(p.mfePrice()).isEqualByComparingTo("94");
        assertThat(p.mfeR()).isEqualByComparingTo("1.20");
        assertThat(p.maePrice()).isEqualByComparingTo("104.9");
        assertThat(p.maeR()).isEqualByComparingTo("0.98");
        assertThat(p.minToHalfR()).isEqualTo(5);
        assertThat(p.minTo1R()).isEqualTo(10);
        assertThat(p.firstBackAt()).isEqualTo(T0 + 4 * M5);
    }

    /**
     * 止损之后很快走回去：多单入场 100、止损 98、目标 104，平仓那根 T0+10m 在 97.9 止损带走。
     * 之后第 3 根最低 97.5（逆向 0.4，是出场价的 0.41%），第 20 根最高 100.2（顺向 2.3，2.35%，碰到了入场价 100），
     * 第 100 根（4 小时以后）最高 104.3（6.4，6.54%，到过目标 104）
     */
    @Test
    void afterAStopThatWasSweptPriceWentBackTheTradesWay() {
        long closeBar = T0 + 2 * M5;
        List<KlineBar> bars = new ArrayList<>(List.of(
                bar(T0, new double[]{100, 100.4, 99.6, 99.8}),
                bar(closeBar, new double[]{98.6, 98.7, 97.8, 98.5})));
        bars.addAll(afterBars(closeBar, CaseFileBuilder.AFTER_BARS, new double[]{98.5, 98.6, 98.4, 98.5}, Map.of(
                3, new double[]{98.5, 98.6, 97.5, 98},
                20, new double[]{99, 100.2, 98.9, 100},
                100, new double[]{103, 104.3, 102.8, 104})));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "97.9", T0, closeBar + 2 * 60_000L),
                plan("98", "104", null)).path();

        assertThat(p.after4h()).isEqualTo(new CaseFileBuilder.After(new BigDecimal("0.41"), new BigDecimal("2.35"), true, false));
        assertThat(p.after24h()).isEqualTo(new CaseFileBuilder.After(new BigDecimal("0.41"), new BigDecimal("6.54"), true, true));
    }

    /**
     * 止损之后接着走：空单入场 100、止损 102、目标 96，平仓那根 T0+10m 在 102.1 止损带走。
     * 之后第 5 根最低 101.9（顺向 0.2，0.20%），第 10 根最高 105.98（逆向 3.88，3.80%），第 200 根最高 108.43（6.33，6.20%）；
     * 一直没回到入场价 100，也没到过目标 96
     */
    @Test
    void afterAStopThatHeldPriceKeptGoingAgainstTheTrade() {
        long closeBar = T0 + 2 * M5;
        List<KlineBar> bars = new ArrayList<>(List.of(
                bar(T0, new double[]{100, 100.6, 99.8, 100.4}),
                bar(closeBar, new double[]{101.5, 102.3, 101.4, 102.2})));
        bars.addAll(afterBars(closeBar, CaseFileBuilder.AFTER_BARS, new double[]{102.5, 102.6, 102.4, 102.5}, Map.of(
                5, new double[]{102.2, 102.3, 101.9, 102.2},
                10, new double[]{103, 105.98, 102.9, 105.5},
                200, new double[]{107, 108.43, 106.9, 108})));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);

        CaseFileBuilder.Path p = builder.build(position("SHORT", "100", "102.1", T0, closeBar + 2 * 60_000L),
                plan("102", "96", null)).path();

        assertThat(p.after4h()).isEqualTo(new CaseFileBuilder.After(new BigDecimal("3.80"), new BigDecimal("0.20"), false, false));
        assertThat(p.after24h()).isEqualTo(new CaseFileBuilder.After(new BigDecimal("6.20"), new BigDecimal("0.20"), false, false));
    }

    /**
     * 出场之后的 K 线不齐：4 小时那 48 根齐了照算，24 小时那段缺根为 null。多单在入场价上方 101 出场，不看回没回到过入场价；
     * 没设止盈不看第一档；之后最低 101.2 一直没跌破出场价，逆向记 0，最高 102 是 0.99%
     */
    @Test
    void afterExitWindowWithMissingBarsIsNull() {
        long closeBar = T0 + 2 * M5;
        List<KlineBar> bars = new ArrayList<>(List.of(bar(closeBar, new double[]{100.8, 101.1, 100.7, 101})));
        bars.addAll(afterBars(closeBar, CaseFileBuilder.AFTER_SHORT_BARS, new double[]{101.5, 102, 101.2, 101.6}, Map.of()));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "101", T0, closeBar + 60_000L), plan("98", null, null)).path();

        assertThat(p.after4h()).isEqualTo(new CaseFileBuilder.After(new BigDecimal("0.00"), new BigDecimal("0.99"), null, null));
        assertThat(p.after24h()).isNull();
    }

    /** 平仓那一根之后的 n 根 5m 都是 base；overrides 按第几根（平仓那一根之后第 1 根是 1）换掉 */
    private static List<KlineBar> afterBars(long closeBar, int n, double[] base, Map<Integer, double[]> overrides) {
        List<KlineBar> out = new ArrayList<>();
        for (int k = 1; k <= n; k++) {
            out.add(bar(closeBar + k * M5, overrides.getOrDefault(k, base)));
        }
        return out;
    }

    /**
     * 限价多单在一根 5m 中途成交：那一根先在 899.38、回落到 874 成交、收 876.82。成交前的高点不算浮盈：
     * 路径行的最大浮盈在成交那一根只认收盘价，下一根的 887.38 才算；逆向照旧认整根
     */
    @Test
    void favourableSideOfTheFillBarCountsOnlyItsClose() {
        long filledAt = T0 + 4 * 60_000L;
        AiTraderPlan plan = ladder(entry("874", "28", "831", "938", "FILLED", filledAt, "9.79"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{899.37, 899.38, 870.19, 876.82}),
                bar(T0 + M5, new double[]{876.86, 887.38, 869.51, 875.63}),
                bar(T0 + 2 * M5, new double[]{875.63, 876, 849, 850})));

        CaseFileBuilder.TradeCase c = builder.build(position("LONG", "874", "850.22", filledAt, T0 + 12 * 60_000L), plan);

        // R = 874 − 831 = 43：浮盈 13.38 是 0.31R，逆向 25 是 0.58R
        assertThat(c.path().mfePrice()).isEqualByComparingTo("887.38");
        assertThat(c.path().mfeAt()).isEqualTo(T0 + M5);
        assertThat(c.path().mfeR()).isEqualByComparingTo("0.31");
        assertThat(c.path().minToHalfR()).isNull();
        assertThat(c.path().maePrice()).isEqualByComparingTo("849");
        assertThat(c.path().maeR()).isEqualByComparingTo("0.58");
    }

    /**
     * 成交那一根的收盘价就是最大浮盈：时刻记这根收盘（不早于成交），到 +0.5R 的用时从成交数到这根收盘。
     * 平仓那一根只认开盘价和出场价，最高价分不清在平仓前还是后；收回入场价也看出场价，不看那一根的收盘
     */
    @Test
    void fillBarAndCloseBarCountOnlyWhatWasSeenWhileHolding() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{101, 101.5, 99.8, 101.2}),
                bar(T0 + M5, new double[]{101.1, 104, 99.5, 99.6})));

        // 多单 100 入场、止损 98（R=2）：T0+4 分成交，T0+8 分在 100.4 平仓
        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "100.4", T0 + 4 * 60_000L, T0 + 8 * 60_000L),
                plan("98", "110", null)).path();

        // 成交那根收 101.2（+0.6R），平仓那根开 101.1、出场 100.4，最高 104 不算
        assertThat(p.mfePrice()).isEqualByComparingTo("101.2");
        assertThat(p.mfeAt()).isEqualTo(T0 + M5);
        assertThat(p.minToHalfR()).isEqualTo(1);
        assertThat(p.minTo1R()).isNull();
        // 平仓那根收在 99.6，但出场价 100.4 还在入场价上方：没有收回入场价
        assertThat(p.firstBackAt()).isNull();
    }

    /** 开仓和平仓在同一根 5m 里：浮盈只认出场价，这一根后来收到多高都不算 */
    @Test
    void tradeOpenedAndClosedInOneBarCountsOnlyItsExitPrice() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101.8, 99.7, 101.5})));

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "100.3", T0 + 60_000L, T0 + 3 * 60_000L),
                plan("98", "110", null)).path();

        assertThat(p.mfePrice()).isEqualByComparingTo("100.3");
        assertThat(p.mfeAt()).isEqualTo(T0 + 3 * 60_000L);
    }

    /** 成交之后一直在入场价的不利一侧：没有浮盈，最大浮盈三项都空 */
    @Test
    void tradeThatNeverWentInFavourHasNoMaxFavourable() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 100.5, 99, 100.6}),
                bar(T0 + M5, new double[]{100.6, 101.5, 100.2, 101})));

        CaseFileBuilder.Path p = builder.build(position("SHORT", "100", "101", T0 + 60_000L, T0 + 6 * 60_000L), plan("102", "96", null)).path();

        assertThat(p.mfePrice()).isNull();
        assertThat(p.mfeAt()).isNull();
        assertThat(p.mfeR()).isNull();
        assertThat(p.maePrice()).isEqualByComparingTo("101.5");
    }

    /** 持仓期间到过几档止盈按最大浮盈价对计划的止盈档数：两档到了一档；没设止盈没有这一项；一直没浮盈的是 0 档 */
    @Test
    void targetsHitWhileHeldCountsRungsTheBestPriceReached() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + M5, new double[]{100.5, 104, 100, 103}),
                bar(T0 + 2 * M5, new double[]{103, 103.5, 98, 98.5})));
        AiTraderPlan ladder = plan("98", null, null);
        ladder.setTakeProfitsJson("[{\"price\":102,\"percent\":50},{\"price\":106,\"percent\":50}]");
        FuturesPositionDTO pos = position("LONG", "100", "98.5", T0, T0 + 12 * 60_000L);

        assertThat(builder.build(pos, ladder).path().targetsHit()).isEqualTo(1);
        assertThat(builder.build(pos, plan("98", null, null)).path().targetsHit()).isNull();
        assertThat(builder.build(position("SHORT", "100", "101", T0 + 60_000L, T0 + 6 * 60_000L), plan("102", "96", null))
                .path().targetsHit()).isZero();
    }

    /**
     * 加仓时换过止损、改过止盈的单子按首批下单时的算：1R 是入场价 100 到首批止损 98，最大浮盈 104 是 +2R，加仓换成的 99 不算；
     * 首批那一档止盈 102 到过，加仓改成的 106 / 110 不算
     */
    @Test
    void heldCountsTheInitialBatchStopAndTargetsWhenAnAddMovedThem() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + M5, new double[]{100.5, 104, 100, 103}),
                bar(T0 + 2 * M5, new double[]{103, 103.5, 98, 98.5})));
        FuturesPositionDTO pos = position("LONG", "100", "98.5", T0, T0 + 12 * 60_000L);
        PlanEntry add = entry("103", "1", "99", null, "FILLED", T0 + M5, "0.04"); add.setAdd(true);
        AiTraderPlan plan = ladder(entry("100", "1", "98", "102", "FILLED", T0, "0.04"), add);
        plan.setStopLossPrice(new BigDecimal("99"));
        plan.setTakeProfitsJson("[{\"price\":106,\"percent\":50},{\"price\":110,\"percent\":50}]");

        CaseFileBuilder.Held held = builder.held(List.of(pos), Map.of(pos, plan)).get(1L);

        assertThat(held.maxFavorableR()).isEqualByComparingTo("2.00");
        assertThat(held.targetsHit()).isEqualTo(1);
        assertThat(held.targets()).isEqualTo(1);
    }

    /** 持仓期间那几项按一批取：开仓那根到平仓那根缺一根的照算不存；一根不缺的存下，再要不再拉 K 线 */
    @Test
    void heldIsCachedOnceEveryBarOfTheTradeIsIn() {
        FuturesPositionDTO pos = position("LONG", "100", "98.5", T0, T0 + 12 * 60_000L);
        Map<FuturesPositionDTO, AiTraderPlan> planByPos = Map.of(pos, plan("98", "102", null));
        // 中间那根还没补上
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + 2 * M5, new double[]{103, 103.5, 98, 98.5})));

        assertThat(builder.held(List.of(pos), planByPos).get(1L).maxFavorableR()).isEqualByComparingTo("1.50");
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + M5, new double[]{100.5, 104, 100, 103}),
                bar(T0 + 2 * M5, new double[]{103, 103.5, 98, 98.5})));
        CaseFileBuilder.Held held = builder.held(List.of(pos), planByPos).get(1L);
        builder.held(List.of(pos), planByPos);

        // R = 2：最大浮盈 104 是 +2R，最大逆向 98 是 1R，第 5 分钟到 +0.5R，到过 1/1 档
        assertThat(held).isEqualTo(new CaseFileBuilder.Held(new BigDecimal("2.00"), new BigDecimal("1.00"), 5L, 1, 1));
        verify(store, times(2)).load(eq("BTCUSDT"), eq("5m"), eq(T0), eq(T0 + 3 * M5));
    }

    /**
     * 进场离场两头那几项按一批取：要用的几段缺一根的照算不存，出场后不齐的标出来；一根不缺的存下，再要不再拉 K 线。
     * 没有逐档记录，成交价按入场价 101，开仓前 12 根最低 100、ATR 2：0.5 倍。出场后那段和事实表出场之后那一行同一个边界：
     * 平仓那一根（第 0 根）不算，开盘在平仓那根之后整 4 小时的第 48 根算进 4 小时、到过止盈 104，整 24 小时的第 288 根不算，齐了是 287 根。
     * 取数从开仓前 12 小时起，到平仓那根之后整 24 小时那根为止（含）
     */
    @Test
    void timingIsCachedOnceEveryBarItNeedsIsIn() {
        FuturesPositionDTO pos = position("LONG", "101", "99", T0, T0 + 12 * 60_000L);
        Map<FuturesPositionDTO, AiTraderPlan> planByPos = Map.of(pos, plan("98", "104", "{\"atr1h\":2}"));
        long closeBar = T0 + 2 * M5;
        List<KlineBar> bars = new ArrayList<>();
        for (int k = 144; k >= 1; k--) {
            bars.add(bar(T0 - k * M5, new double[]{100.5, 101, k == 3 ? 100 : 100.5, 100.5}));
        }
        for (int k = -2; k <= 288; k++) {
            bars.add(bar(closeBar + k * M5, new double[]{100, k == 48 ? 104.5 : 101, 99, 100}));
        }
        // 出场后最后两根还没到
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars.subList(0, bars.size() - 2));
        CaseFileBuilder.Timing partial = builder.timing(List.of(pos), planByPos).get(1L);
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(bars);
        CaseFileBuilder.Timing timing = builder.timing(List.of(pos), planByPos).get(1L);
        builder.timing(List.of(pos), planByPos);

        assertThat(partial.entryAtr()).isEqualByComparingTo("0.5");
        assertThat(partial.afterComplete()).isFalse();
        assertThat(timing.entryAtr()).isEqualByComparingTo("0.5");
        assertThat(timing.targetIn4h()).isTrue();
        assertThat(timing.targetIn24h()).isTrue();
        assertThat(timing.afterComplete()).isTrue();
        verify(store, times(2)).load(eq("BTCUSDT"), eq("5m"), eq(T0 - 144 * M5), eq(closeBar + 289 * M5));
    }

    /**
     * 开仓两头的方向、行情、止损和出场后的走势。多单入场 100、原始止损 98（1R = 2），开仓那根收 100：
     * 4h 后那根收 99（更低），24h 后那根收 101（更高）；开仓前后各 12 小时的整点收盘先一路涨到 111、开仓之后在 98.9～100 之间，
     * 首尾都是 100，路径效率 0；开仓后 4h 内最低没碰到 98，第 60 根最低 97.9 碰到了；出场后 4h 内最高没越过入场价，
     * 第 100 根最高 100.5 越过了，第 200 根最高 102.1 走出了 1R
     */
    @Test
    void timingMeasuresDirectionRegimeStopAndAfterExit() {
        long hour = 3_600_000L;
        FuturesPositionDTO pos = position("LONG", "100", "98", T0, T0 + 6 * 60_000L);
        long closeBar = T0 + M5;
        Map<Long, KlineBar> byOpen = new HashMap<>();
        for (long at = T0 - 144 * M5; at <= closeBar + 288 * M5; at += M5) {
            byOpen.put(at, bar(at, new double[]{100, 100, 98.5, 100}));
        }
        for (int h = -12; h <= 12; h++) {
            double close = h <= 0 ? 100 + (12 - Math.abs(h)) % 12 : 100 - (12 - h) * 0.1;
            byOpen.put(T0 + h * hour, bar(T0 + h * hour, new double[]{close, close, close, close}));
        }
        byOpen.put(T0, bar(T0, new double[]{100, 100, 99.5, 100}));
        byOpen.put(T0 + 4 * hour, bar(T0 + 4 * hour, new double[]{99, 99, 99, 99}));
        byOpen.put(T0 + 24 * hour, bar(T0 + 24 * hour, new double[]{101, 101, 101, 101}));
        byOpen.put(T0 + 60 * M5, bar(T0 + 60 * M5, new double[]{100, 100, 97.9, 100}));
        byOpen.put(closeBar + 100 * M5, bar(closeBar + 100 * M5, new double[]{100, 100.5, 99, 100}));
        byOpen.put(closeBar + 200 * M5, bar(closeBar + 200 * M5, new double[]{100, 102.1, 99, 100}));
        when(store.load(anyString(), anyString(), anyLong(), anyLong()))
                .thenReturn(byOpen.values().stream().sorted(Comparator.comparingLong(KlineBar::openTime)).toList());

        CaseFileBuilder.Timing t = builder.timing(List.of(pos), Map.of(pos, plan("98", null, null))).get(1L);

        assertThat(t.move4h()).isEqualTo(-1);
        assertThat(t.move24h()).isEqualTo(1);
        assertThat(t.efficiency()).isEqualByComparingTo("0");
        assertThat(t.stopIn4h()).isFalse();
        assertThat(t.stopIn24h()).isTrue();
        assertThat(t.backIn4h()).isFalse();
        assertThat(t.backIn24h()).isTrue();
        assertThat(t.oneRIn4h()).isFalse();
        assertThat(t.oneRIn24h()).isTrue();
    }

    /**
     * 进场位置除的是首开那份 1h ATR：上下文里有首开那份就用它，加仓覆盖后的 atr1h（4）不用；
     * 没有首开那份的老计划，有一档加仓（撤了的也算）就算不出，atr1h 是最后一次加仓时抓的
     */
    @Test
    void entryAtrDividesByTheFirstOpenAtr() {
        FuturesPositionDTO withOpenAtr = position("LONG", "101", "99", T0, T0 + 12 * 60_000L);
        FuturesPositionDTO oldWithAdd = position("LONG", "101", "99", T0, T0 + 12 * 60_000L);
        oldWithAdd.setId(2L);
        PlanEntry add = entry("100", "1", "98", null, "CANCELLED", T0 + M5, "0"); add.setAdd(true);
        AiTraderPlan covered = ladder(entry("101", "1", "98", "104", "FILLED", T0, "0.04"), add);
        covered.setEntryCtxJson("{\"atr1h\":4,\"openAtr1h\":2}");
        AiTraderPlan old = ladder(entry("101", "1", "98", "104", "FILLED", T0, "0.04"), add);
        old.setEntryCtxJson("{\"atr1h\":2}");
        List<KlineBar> before = new ArrayList<>();
        for (int k = 1; k <= 12; k++) {
            before.add(bar(T0 - k * M5, new double[]{100.5, 101, k == 3 ? 100 : 100.5, 100.5}));
        }
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(before);

        Map<Long, CaseFileBuilder.Timing> timing = builder.timing(List.of(withOpenAtr, oldWithAdd),
                Map.of(withOpenAtr, covered, oldWithAdd, old));

        assertThat(timing.get(1L).entryAtr()).isEqualByComparingTo("0.5");
        assertThat(timing.get(2L).entryAtr()).isNull();
    }

    @Test
    void noBarsGivesEmptyPath() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of());

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "95", T0, T0 + M5), null).path();

        assertThat(p.mfePrice()).isNull();
        assertThat(p.mfeR()).isNull();
        assertThat(p.minToHalfR()).isNull();
        assertThat(p.hourly()).isEmpty();
        assertThat(p.after4h()).isNull();
        assertThat(p.after24h()).isNull();
    }

    /** 撤掉的限价单，价格正好碰到限价位、没穿过：不算成交，数这段时间里到过几档止盈 */
    @Test
    void cancelledLimitJustTouchedIsNotFilledAndCountsTargetsPriceReached() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 103, 99, 102}),
                bar(T0 + M5, new double[]{102, 104.5, 101, 104})));

        CaseFileBuilder.CancelledLimit c = builder.cancelledLimit(cancelledLong(), T0);

        // 最低正好是限价 99，没穿过；最高 104.5 到过第一档
        assertThat(c.crossedAt()).isNull();
        assertThat(c.end()).isEqualTo(CaseFileBuilder.CancelledEnd.NOT_CROSSED);
        assertThat(c.reachedTargets()).isEqualTo(1);
    }

    /** 价格先到了目标、之后才穿过限价位、接着打掉止损：成交之前到的目标不算 */
    @Test
    void cancelledLimitIgnoresTargetsReachedBeforePriceCameBack() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 108.5, 99.5, 108}),
                bar(T0 + M5, new double[]{108, 108, 98.5, 99}),
                bar(T0 + 2 * M5, new double[]{99, 99.5, 95.5, 96})));

        CaseFileBuilder.CancelledLimit c = builder.cancelledLimit(cancelledLong(), T0);

        assertThat(c.crossedAt()).isEqualTo(T0 + M5);
        assertThat(c.end()).isEqualTo(CaseFileBuilder.CancelledEnd.STOPPED);
        assertThat(c.reachedTargets()).isZero();
    }

    /** 穿过限价位之后两档止盈都到了，仓位已经平完，再往后跌破止损不算 */
    @Test
    void cancelledLimitStopsWalkingOnceAllRungsClosedThePosition() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 100.5, 98.8, 99.5}),
                bar(T0 + M5, new double[]{99.5, 104.5, 99.2, 104}),
                bar(T0 + 2 * M5, new double[]{104, 108.2, 103, 108}),
                bar(T0 + 3 * M5, new double[]{108, 108, 95, 95.5})));

        CaseFileBuilder.CancelledLimit c = builder.cancelledLimit(cancelledLong(), T0);

        assertThat(c.crossedAt()).isEqualTo(T0);
        assertThat(c.end()).isEqualTo(CaseFileBuilder.CancelledEnd.TARGETS_DONE);
        assertThat(c.reachedTargets()).isEqualTo(2);
    }

    /** 撤掉的限价多单：限价 99、止损 96、止盈 104 / 108 各一半 */
    private static AiTraderPlan cancelledLong() {
        AiTraderPlan plan = plan("96", null, null);
        plan.setSymbol("BTCUSDT");
        plan.setSide("LONG");
        plan.setEntryPrice(new BigDecimal("99"));
        plan.setClosedWakeTime(T0);
        plan.setTakeProfitsJson("[{\"price\":104,\"percent\":50},{\"price\":108,\"percent\":50}]");
        return plan;
    }

    @Test
    void marketWindowTakesExtremesWithTimes() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99, 100.5}),
                bar(T0 + M5, new double[]{100.5, 108, 100, 107}),
                bar(T0 + 2 * M5, new double[]{107, 107.5, 98, 99})));

        CaseFileBuilder.MarketWindow w = builder.market("BTCUSDT", T0, T0 + 3 * M5);

        assertThat(w.from()).isEqualTo(T0);
        assertThat(w.to()).isEqualTo(T0 + 3 * M5);
        assertThat(w.changePct()).isEqualByComparingTo("-1.00");
        assertThat(w.open()).isEqualByComparingTo("100");
        assertThat(w.high()).isEqualByComparingTo("108");
        assertThat(w.highAt()).isEqualTo(T0 + M5);
        assertThat(w.low()).isEqualByComparingTo("98");
        assertThat(w.lowAt()).isEqualTo(T0 + 2 * M5);
        assertThat(w.close()).isEqualByComparingTo("99");
        assertThat(w.lowToHighPct()).isEqualByComparingTo("10.20");
    }

    /** 开场白用的窗口：末根还没到的照给，to 是实际末根的收盘；首末根之间缺了根的不给 */
    @Test
    void unbrokenWindowRefusesAGapInTheMiddle() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99, 100.5}),
                bar(T0 + M5, new double[]{100.5, 108, 100, 107})));
        assertThat(builder.unbroken("BTCUSDT", T0, T0 + 3 * M5).to()).isEqualTo(T0 + 2 * M5);

        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99, 100.5}),
                bar(T0 + 2 * M5, new double[]{107, 107.5, 98, 99})));
        assertThat(builder.unbroken("BTCUSDT", T0, T0 + 3 * M5)).isNull();
    }

    /** 涨跌拿最近一根收盘的 5m 比若干时长之前那一根；边界落在根中间向下对齐，本地缺那根的一格为 null */
    @Test
    void changesCompareLastClosedBarWithEarlierOnes() {
        long hour = 12 * M5;
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 - hour - M5, new double[]{99, 101, 98, 100}),
                bar(T0 - M5, new double[]{108, 111, 107, 110})));

        assertThat(builder.changes("BTCUSDT", T0 + 120_000L, hour, 4 * hour))
                .containsExactly(new BigDecimal("10.00"), null);
    }

    private static PlanEntry entry(String limit, String quantity, String stop, String target, String status, long time, String fee) {
        PlanEntry entry = new PlanEntry();
        entry.setLimitPrice(limit == null ? null : new BigDecimal(limit)); entry.setQuantity(new BigDecimal(quantity));
        entry.setStop(new BigDecimal(stop)); entry.setTargets(target == null ? List.of() : List.of(new TargetRung(new BigDecimal(target), new BigDecimal("100"))));
        entry.setPlacedAt(T0); entry.setStatus(status); entry.setClosedAt(time);
        if ("FILLED".equals(status)) {
            entry.setFilledPrice(new BigDecimal(limit == null ? "100" : limit)); entry.setFee(new BigDecimal(fee));
        }
        return entry;
    }

    private static AiTraderPlan ladder(PlanEntry... entries) {
        AiTraderPlan plan = plan(entries[0].getStop().toPlainString(), null, "{\"orderType\":\"LADDER\"}");
        PlanEntry.save(plan, List.of(entries)); return plan;
    }

    private static KlineBar bar(long openTime, double[] ohlc) {
        return new KlineBar(openTime, openTime + M5 - 1, BigDecimal.valueOf(ohlc[0]), BigDecimal.valueOf(ohlc[1]),
                BigDecimal.valueOf(ohlc[2]), BigDecimal.valueOf(ohlc[3]), BigDecimal.TEN);
    }

    private static FuturesPositionDTO position(String side, String entry, String exit, long openMs, long closeMs) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(1L);
        p.setSymbol("BTCUSDT");
        p.setSide(side);
        p.setStatus("CLOSED");
        p.setEntryPrice(new BigDecimal(entry));
        p.setClosedPrice(new BigDecimal(exit));
        p.setClosedPnl(new BigDecimal("-50"));
        p.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(openMs), ZoneId.systemDefault()));
        p.setUpdatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(closeMs), ZoneId.systemDefault()));
        FuturesStopLoss sl = new FuturesStopLoss();
        sl.setPrice(new BigDecimal(exit));
        p.setStopLosses(List.of(sl));
        return p;
    }

    private static AiTraderPlan plan(String stop, String target, String ctx) {
        AiTraderPlan plan = new AiTraderPlan();
        plan.setPlayType("PULLBACK");
        plan.setStopLossPrice(new BigDecimal(stop));
        // 一档 100% 的止盈；target 传 null 就是没设止盈
        plan.setTakeProfitsJson(target == null ? null : "[{\"price\":" + target + ",\"percent\":100}]");
        plan.setEntryCtxJson(ctx);
        return plan;
    }
}
