package com.mawai.wiibagent.learning;

import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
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
 * 事实表的路径指标：多空两向、到 +0.5R/+1R 用时、第一次收回入场价、出场后最有利价与是否到过目标；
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
        bars.add(bar(T0 + 13 * M5, new double[]{95, 98, 94.8, 97}));
        bars.add(bar(T0 + 36 * M5, new double[]{97, 111, 96, 110.5}));
        bars.add(bar(T0 + 120 * M5, new double[]{110, 112, 109, 111}));
        // 出场根是 T0+55m，这根收盘正好是出场后 24h
        bars.add(bar(T0 + 298 * M5, new double[]{111, 111.5, 110, 111}));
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
        assertThat(p.bestAfter4h()).isEqualByComparingTo("111");
        assertThat(p.bestAfter()).isEqualByComparingTo("112");
        assertThat(p.targetsAfter()).isEqualTo(1);
        assertThat(p.afterMs()).isEqualTo(24 * 3_600_000L);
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
        bars.add(bar(T0 + 30 * M5, new double[]{104, 105, 89, 90.5}));
        // 出场根是 T0+25m，这根刚好覆盖到出场后 4h；24h 覆盖不到
        bars.add(bar(T0 + 53 * M5, new double[]{90.5, 91, 90, 90.5}));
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
        assertThat(p.bestAfter4h()).isEqualByComparingTo("89");
        // 只看得到出场后 4 小时：这一段里最低 89，到过目标 90
        assertThat(p.bestAfter()).isEqualByComparingTo("89");
        assertThat(p.targetsAfter()).isEqualTo(1);
        assertThat(p.afterMs()).isEqualTo(48 * M5);
    }

    /** 平仓那根是 T0+5m，出场后只有 T0+10m 一根，覆盖 5 分钟：4 小时那格空，看得到的这一段照算最有利价和到过几档 */
    @Test
    void afterExitCoverageUnderFourHoursKeepsWhatItCovers() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + 2 * M5, new double[]{100.5, 103, 100, 102.5})));

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "100.5", T0, T0 + 6 * 60_000L), plan("95", "110", null)).path();

        // 持仓期间只有成交那一根：浮盈只认它的收盘 100.5，不认最高 101；时刻记这根收盘
        assertThat(p.mfePrice()).isEqualByComparingTo("100.5");
        assertThat(p.mfeAt()).isEqualTo(T0 + M5);
        assertThat(p.bestAfter4h()).isNull();
        assertThat(p.bestAfter()).isEqualByComparingTo("103");
        assertThat(p.targetsAfter()).isZero();
        assertThat(p.afterMs()).isEqualTo(M5);
    }

    /** 出场那根之后一根都没有：出场后几项全空，覆盖 0 */
    @Test
    void noBarAfterExitLeavesAfterMetricsEmpty() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + M5, new double[]{100.5, 103, 100, 102.5})));

        CaseFileBuilder.Path p = builder.build(position("LONG", "100", "102.5", T0, T0 + 6 * 60_000L), plan("95", "110", null)).path();

        // 平仓那一根最高 103 分不清在平仓前还是后，只认出场价 102.5
        assertThat(p.mfePrice()).isEqualByComparingTo("102.5");
        assertThat(p.afterMs()).isZero();
        assertThat(p.bestAfter4h()).isNull();
        assertThat(p.bestAfter()).isNull();
        assertThat(p.targetsAfter()).isNull();
    }

    /**
     * 限价多单在一根 5m 中途成交：那一根先在 899.38、回落到 874 成交、收 876.82。成交前的高点不算浮盈：
     * 路径行的最大浮盈和重放行的最大顺向在成交那一根只认收盘价，下一根的 887.38 才算；逆向照旧认整根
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
        assertThat(c.replay().favR()).isEqualByComparingTo("0.31");
        assertThat(c.replay().advR()).isEqualByComparingTo("-0.58");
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

    /** 加仓时改过止盈的单子按首批下单时设的止盈档数：首批那一档 102 到过，加仓改成的 106 / 110 不算 */
    @Test
    void targetsHitCountsTheInitialBatchTargetsWhenAnAddMovedThem() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99.5, 100.5}),
                bar(T0 + M5, new double[]{100.5, 104, 100, 103}),
                bar(T0 + 2 * M5, new double[]{103, 103.5, 98, 98.5})));
        FuturesPositionDTO pos = position("LONG", "100", "98.5", T0, T0 + 12 * 60_000L);
        PlanEntry add = entry("103", "1", "98", null, "FILLED", T0 + M5, "0.04"); add.setAdd(true);
        AiTraderPlan plan = ladder(entry("100", "1", "98", "102", "FILLED", T0, "0.04"), add);
        plan.setStopLossPrice(new BigDecimal("98"));
        plan.setTakeProfitsJson("[{\"price\":106,\"percent\":50},{\"price\":110,\"percent\":50}]");

        CaseFileBuilder.Held held = builder.held(List.of(pos), Map.of(pos, plan)).get(1L);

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

        // R = 2：最大浮盈 104 是 +2R，第 5 分钟到 +0.5R，到过 1/1 档
        assertThat(held).isEqualTo(new CaseFileBuilder.Held(new BigDecimal("2.00"), 5L, 1, 1));
        verify(store, times(2)).load(eq("BTCUSDT"), eq("5m"), eq(T0), eq(T0 + 3 * M5));
    }

    /**
     * 进场离场两头那几项按一批取：要用的几段缺一根的照算不存，出场后不齐的标出来；一根不缺的存下，再要不再拉 K 线。
     * 没有逐档记录，成交价按入场价 101，开仓前 12 根最低 100、ATR 2：0.5 倍。出场后那段和路径行同一个边界：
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
        assertThat(p.targetsAfter()).isNull();
        assertThat(p.afterMs()).isZero();
    }

    /**
     * 重放：多单入场 100、止损 98（R=2）、目标 106。开仓那根不算；止损原样在最低 97.6 那根被打；
     * 下一根既到 106.5 又到 96.5：1.5 倍止损（97）同根两头都碰到按止损算，2 倍（96）和 3 倍（94）没碰到算到目标。
     */
    @Test
    void replayWalksEachStopWidthFromTheBarAfterEntry() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 110, 90, 100}),
                bar(T0 + M5, new double[]{100, 103, 99.5, 102}),
                bar(T0 + 2 * M5, new double[]{102, 102.5, 97.6, 98.5}),
                bar(T0 + 3 * M5, new double[]{98.5, 106.5, 96.5, 105}),
                bar(T0 + 287 * M5, new double[]{105, 105.5, 104, 104.5})));
        FuturesPositionDTO pos = position("LONG", "100", "98", T0 + 60_000L, T0 + 12 * 60_000L);
        pos.setOpenedQuantity(new BigDecimal("10"));

        CaseFileBuilder.Replay r = builder.build(pos, plan("98", "106", null)).replay();

        // 净 -50 ÷（10 × 2）
        assertThat(r.actualR()).isEqualByComparingTo("-2.5");
        assertThat(r.favR()).isEqualByComparingTo("3.25");
        assertThat(r.advR()).isEqualByComparingTo("-1.75");
        assertThat(r.holdR()).isEqualByComparingTo("2.25");
        assertThat(r.spanMs()).isEqualTo(24 * 3_600_000L);
        assertThat(r.widths()).extracting(CaseFileBuilder.WidthOutcome::outcome).containsExactly(
                CaseFileBuilder.Outcome.STOP, CaseFileBuilder.Outcome.STOP,
                CaseFileBuilder.Outcome.TARGET, CaseFileBuilder.Outcome.TARGET);
        // 等风险折算后的净收益。
        assertThat(r.widths().get(2).r()).isEqualByComparingTo("1.48");
        assertThat(r.widths().get(3).r()).isEqualByComparingTo("0.99");
        assertThat(r.untouched().r()).isEqualByComparingTo("-1.04");
    }

    /**
     * 分批止盈和没设止盈的重放，K 线同上：多单入场 100、止损 98（R=2）。
     * 两档 102(50%) / 106(50%)：第一根到 103 先了结一半（+0.5×2）；止损原样时下一根 97.6 打掉剩下一半（−0.5×2），合计 0R；
     * 1.5 倍（97）在同根两头都碰的那根被止损，(1 − 0.5×3)÷3 = −0.17；2 倍、3 倍第二档也到了，(1 + 0.5×6)÷4 = 1、÷6 = 0.67。
     * 没设止盈：止损原样和 1.5 倍被打，2 倍、3 倍没碰到止损就是未决。
     */
    @Test
    void replaySettlesLadderRungByRungAndNeverReachesTargetWithoutOne() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 110, 90, 100}),
                bar(T0 + M5, new double[]{100, 103, 99.5, 102}),
                bar(T0 + 2 * M5, new double[]{102, 102.5, 97.6, 98.5}),
                bar(T0 + 3 * M5, new double[]{98.5, 106.5, 96.5, 105}),
                bar(T0 + 287 * M5, new double[]{105, 105.5, 104, 104.5})));
        FuturesPositionDTO pos = position("LONG", "100", "98", T0 + 60_000L, T0 + 12 * 60_000L);
        AiTraderPlan ladder = plan("98", null, null);
        ladder.setTakeProfitsJson("[{\"price\":106,\"percent\":50},{\"price\":102,\"percent\":50}]");

        List<CaseFileBuilder.WidthOutcome> laddered = builder.replay(pos, ladder).widths();
        List<CaseFileBuilder.WidthOutcome> noTarget = builder.replay(pos, plan("98", null, null)).widths();

        assertThat(laddered).allMatch(w -> w.outcome() == CaseFileBuilder.Outcome.TARGET);
        assertThat(laddered).extracting(w -> w.r().toPlainString()).containsExactly("-0.04", "-0.19", "0.98", "0.65");
        assertThat(noTarget).extracting(CaseFileBuilder.WidthOutcome::outcome).containsExactly(
                CaseFileBuilder.Outcome.STOP, CaseFileBuilder.Outcome.STOP,
                CaseFileBuilder.Outcome.OPEN, CaseFileBuilder.Outcome.OPEN);
    }

    @ParameterizedTest
    @CsvSource({"LIMIT,-1.03", "MARKET,-1.04", "MISSING,-1.04"})
    void replayChargesEntryAndStopFees(String orderType, String expected) {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{100, 101, 97, 98})));
        String ctx = "MISSING".equals(orderType) ? null : "{\"orderType\":\"" + orderType + "\"}";

        var replay = builder.replay(position("LONG", "100", "98", T0, T0 + M5), plan("98", null, ctx));

        assertThat(replay.untouched().r()).isEqualByComparingTo(expected);
    }

    @Test
    void actualReplayReturnExcludesFunding() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{100, 101, 97, 98})));
        FuturesPositionDTO pos = position("LONG", "100", "98", T0, T0 + M5);
        pos.setOpenedQuantity(BigDecimal.TEN);
        pos.setFundingFeeTotal(BigDecimal.TEN);

        assertThat(builder.replay(pos, plan("98", null, null)).actualR()).isEqualByComparingTo("-2.00");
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

    /** K 线没覆盖到开仓后 24 小时：拿满 24 小时的位置留空，两头都没碰到的记未决，覆盖了多久照实记 */
    @Test
    void replayLeavesHoldBlankAndWidthsOpenWhenBarsRunOut() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 100.5, 99.8, 100}),
                bar(T0 + M5, new double[]{100, 101, 99, 100.5})));

        CaseFileBuilder.Replay r = builder.replay(position("SHORT", "100", "100.5", T0, T0 + 6 * 60_000L), plan("102", "95", null));

        assertThat(r.actualR()).isNull();
        assertThat(r.favR()).isEqualByComparingTo("0.5");
        assertThat(r.advR()).isEqualByComparingTo("-0.5");
        assertThat(r.holdR()).isNull();
        // 开仓那根之后只有 T0+5m 一根
        assertThat(r.spanMs()).isEqualTo(M5);
        assertThat(r.widths()).allMatch(w -> w.outcome() == CaseFileBuilder.Outcome.OPEN && w.r() == null);
    }

    /**
     * 拿线上真 K 线对一遍 beta 那 16 笔（计划附录 B）：每行是 币 方向 开仓日 时:分（新加坡）入场 原止损 原目标 止损原样的结局 止损两倍的结局。
     * K 线到 11-10 09:25 为止，之后没数据的记未决。
     * 手工核对时是从开仓走 72 小时，这里把平仓时刻取成开仓后 48 小时，重放走的还是这一段。
     */
    @Test
    void replayMatchesHandCheckedTradesOnRealBars() throws Exception {
        Map<String, List<KlineBar>> bySymbol = new HashMap<>();
        for (String line : Files.readAllLines(Path.of(getClass().getResource("/replay/bars-5m-2026-11-07.csv").toURI()))) {
            String[] f = line.split(",");
            long open = Long.parseLong(f[1]);
            bySymbol.computeIfAbsent(f[0], k -> new ArrayList<>()).add(new KlineBar(open, open + M5 - 1,
                    new BigDecimal(f[2]), new BigDecimal(f[3]), new BigDecimal(f[4]), new BigDecimal(f[5]), BigDecimal.ZERO));
        }
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenAnswer(inv -> {
            long from = inv.getArgument(2);
            long to = inv.getArgument(3);
            return bySymbol.get(inv.<String>getArgument(0)).stream()
                    .filter(b -> b.openTime() >= from && b.openTime() < to).toList();
        });
        String[] trades = {
                "ZECUSDT LONG 7 16:25 1319.9 1292.8 1387.8 STOP STOP",
                "HYPEUSDT LONG 7 21:46 78.003 77.12 79.55 STOP STOP",
                "ZECUSDT SHORT 8 00:12 1266.5 1289.0 1212.5 STOP TARGET",
                "HYPEUSDT SHORT 8 01:24 77.45 77.89 76.24 STOP TARGET",
                "ETHUSDT SHORT 8 06:18 2232.6 2240.8 2205.2 STOP TARGET",
                "HYPEUSDT SHORT 8 06:45 77.38 77.88 76.24 STOP TARGET",
                "HYPEUSDT SHORT 8 09:02 77.708 78.22 76.24 TARGET TARGET",
                "ZECUSDT SHORT 8 19:15 1271.0 1283.5 1235.3 STOP TARGET",
                "HYPEUSDT SHORT 8 21:14 77.84 78.22 76.24 TARGET TARGET",
                "ZECUSDT LONG 9 02:10 1248.5 1235.5 1278.0 STOP STOP",
                "ETHUSDT LONG 9 07:35 2145.4 2124.5 2205.1 STOP STOP",
                "HYPEUSDT LONG 9 07:35 75.14 74.44 76.68 STOP STOP",
                "HYPEUSDT SHORT 9 16:41 73.40 74.06 71.50 STOP STOP",
                "ZECUSDT SHORT 9 16:56 1231.5 1252.5 1177.0 TARGET TARGET",
                "ETHUSDT SHORT 9 19:17 2118.0 2140.3 2050.3 STOP OPEN",
                "HYPEUSDT SHORT 9 19:17 73.68 74.52 71.50 STOP STOP"};
        for (String trade : trades) {
            String[] f = trade.split(" ");
            String[] hm = f[3].split(":");
            long openMs = ZonedDateTime.of(2026, 11, Integer.parseInt(f[2]), Integer.parseInt(hm[0]), Integer.parseInt(hm[1]),
                    0, 0, ZoneId.of("Asia/Singapore")).toInstant().toEpochMilli();
            FuturesPositionDTO pos = position(f[1], f[4], f[4], openMs, openMs + 48 * 3_600_000L);
            pos.setSymbol(f[0]);

            CaseFileBuilder.Replay r = builder.replay(pos, plan(f[5], f[6], null));

            assertThat(r.widths().get(0).outcome()).as("%s 止损原样", trade).isEqualTo(CaseFileBuilder.Outcome.valueOf(f[7]));
            assertThat(r.widths().get(2).outcome()).as("%s 止损两倍", trade).isEqualTo(CaseFileBuilder.Outcome.valueOf(f[8]));
        }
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

    @Test
    void partialActualFillUsesWholeInitialBudgetAndReplayCanFillAllThree() {
        PlanEntry first = entry("102", "3", "108", null, "FILLED", T0 + M5, "0.1");
        first.setFilledPrice(new BigDecimal("101.9"));
        AiTraderPlan plan = ladder(first, entry("104", "4", "108", null, "CANCELLED", T0 + M5, "0"),
                entry("106", "3", "108", null, "CANCELLED", T0 + M5, "0"));
        FuturesPositionDTO pos = position("SHORT", "101.9", "108", T0 + M5, T0 + 3 * M5);
        pos.setOpenedQuantity(new BigDecimal("3")); pos.setClosedPnl(new BigDecimal("-21.5296")); pos.setFundingFeeTotal(new BigDecimal("3"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{102, 103, 101, 102}), bar(T0 + 2 * M5, new double[]{104, 107, 103, 106}),
                bar(T0 + 3 * M5, new double[]{108, 109, 107, 108}), bar(T0 + 4 * M5, new double[]{110, 111, 109, 110}),
                bar(T0 + 5 * M5, new double[]{112, 113, 111, 112}), bar(T0 + 6 * M5, new double[]{116, 117, 115, 116})));
        var replay = builder.replay(pos, plan);
        assertThat(replay.actualR()).isEqualByComparingTo("-0.46");
        assertThat(replay.untouched().r()).isEqualByComparingTo("-1.02");
        assertThat(replay.widths().get(2).r()).isEqualByComparingTo("-1.01");
        assertThat(replay.widths()).allMatch(w -> w.outcome() == CaseFileBuilder.Outcome.STOP);
    }

    @Test
    void remainingLimitsLapseAfterFirstEntryFullyTakesProfit() {
        AiTraderPlan plan = ladder(entry("102", "3", "110", "100", "FILLED", T0 + M5, "0.0612"),
                entry("106", "7", "110", "100", "CANCELLED", T0 + M5, "0"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{102, 103, 101, 102}), bar(T0 + 2 * M5, new double[]{102, 103, 100, 100}),
                bar(T0 + 3 * M5, new double[]{106, 111, 105, 110})));
        var replay = builder.replay(position("SHORT", "102", "100", T0 + M5, T0 + 2 * M5), plan);
        assertThat(replay.untouched().outcome()).isEqualTo(CaseFileBuilder.Outcome.TARGET);
        assertThat(replay.untouched().r()).isEqualByComparingTo("0.11");
    }

    @Test
    void cancelledEntryCanFillAndFinishBeforeActualFirstFillWithoutChangingActualPath() {
        AiTraderPlan plan = ladder(entry("102", "3", "110", "100", "CANCELLED", T0 + M5, "0"),
                entry("106", "7", "110", "100", "FILLED", T0 + 3 * M5, "0.1484"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{103, 111, 99, 102}), bar(T0 + M5, new double[]{102, 103, 99.5, 102}),
                bar(T0 + 2 * M5, new double[]{102, 103, 100, 100}), bar(T0 + 3 * M5, new double[]{106, 107, 105, 106})));
        var result = builder.build(position("SHORT", "106", "106", T0 + 3 * M5, T0 + 4 * M5), plan);
        assertThat(result.replay().untouched().r()).isEqualByComparingTo("0.11");
        // 路径只从实际成交那一根（收在 106）算起，之前几根的低点不算
        assertThat(result.path().mfePrice()).isEqualByComparingTo("106");
        verify(store).load(eq("BTCUSDT"), eq("5m"), eq(T0), anyLong());
    }

    @Test
    void actualMarketEntryStartsAtNextBar() {
        long filledAt = T0 + 3 * 60_000L;
        AiTraderPlan plan = ladder(entry(null, "1", "98", "104", "FILLED", filledAt, "0.04"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{99, 100.5, 97.5, 100.2}),
                bar(T0 + M5, new double[]{100.2, 102, 99.5, 101.8}),
                bar(T0 + 2 * M5, new double[]{101.8, 104.5, 101.5, 104.2})));
        var replay = builder.replay(position("LONG", "100", "104", filledAt, T0 + 2 * M5), plan);
        assertThat(replay.untouched().outcome()).isEqualTo(CaseFileBuilder.Outcome.TARGET);
        assertThat(replay.untouched().r()).isEqualByComparingTo("1.96");
        assertThat(replay.advR()).isEqualByComparingTo("-0.25");
        // 成交在 T0 那根，重放从 T0+5m 那根算起，K 线到 T0+15m
        assertThat(replay.spanMs()).isEqualTo(2 * M5);
    }

    @Test
    void sameBarEntryStopAndTargetUsesStopAndNewFillsCannotTakeProfit() {
        AiTraderPlan plan = ladder(entry("100", "1", "98", "104", "FILLED", T0 + M5, "0.2"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{100, 105, 97, 100}), bar(T0 + 2 * M5, new double[]{100, 103, 95, 99})));
        var replay = builder.replay(position("LONG", "100", "98", T0 + M5, T0 + 2 * M5), plan);
        assertThat(replay.untouched().outcome()).isEqualTo(CaseFileBuilder.Outcome.STOP);
        assertThat(replay.untouched().r()).isEqualByComparingTo("-1.12");
        assertThat(replay.widths().get(2).outcome()).isEqualTo(CaseFileBuilder.Outcome.STOP);
        assertThat(replay.widths().get(2).r()).isEqualByComparingTo("-1.06");
        assertThat(replay.widths().get(3).outcome()).isEqualTo(CaseFileBuilder.Outcome.OPEN);
    }

    @Test
    void smallEntryTargetUsesQuantityStepsAndLastRungRemainder() {
        PlanEntry entry = entry("100", "0.003", "98", null, "FILLED", T0, "0");
        entry.setTargets(List.of(new TargetRung(new BigDecimal("102"), new BigDecimal("50")),
                new TargetRung(new BigDecimal("106"), new BigDecimal("50"))));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99, 100}), bar(T0 + M5, new double[]{100, 103, 99, 101}),
                bar(T0 + 2 * M5, new double[]{101, 101, 97, 98})));
        var replay = builder.replay(position("LONG", "100", "98", T0, T0 + 2 * M5), ladder(entry));
        assertThat(replay.untouched().outcome()).isEqualTo(CaseFileBuilder.Outcome.TARGET);
        assertThat(replay.untouched().r()).isEqualByComparingTo("-0.35");
    }

    @Test
    void addedEntriesStayInActualAndAreCountedButNotReplayed() {
        PlanEntry add = entry("105", "2", "99", null, "FILLED", T0 + M5, "0.084"); add.setAdd(true);
        AiTraderPlan plan = ladder(entry("100", "1", "98", "104", "FILLED", T0, "0.04"), add);
        plan.setStopLossPrice(new BigDecimal("99"));
        FuturesPositionDTO pos = position("LONG", "103.33", "104", T0, T0 + 2 * M5);
        pos.setClosedPnl(new BigDecimal("4")); pos.setFundingFeeTotal(BigDecimal.ONE);
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 101, 99, 100}), bar(T0 + M5, new double[]{100, 105, 99, 104})));
        var replay = builder.replay(pos, plan);
        assertThat(replay.actualR()).isEqualByComparingTo("2.50");
        assertThat(replay.untouched().r()).isEqualByComparingTo("1.96");
        assertThat(replay.withAdds()).isTrue();
        assertThat(CaseFileBuilder.summarize(List.of(replay)).withAdds()).isEqualTo(1);
    }

    @Test
    void plansWithOnlyAddsStillUseLegacyReplay() {
        AiTraderPlan plan = plan("98", null, null);
        FuturesPositionDTO pos = position("LONG", "100", "98", T0, T0 + M5); pos.setOpenedQuantity(BigDecimal.TEN);
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(bar(T0 + M5, new double[]{100, 101, 97, 98})));
        var before = builder.replay(pos, plan);
        PlanEntry add = entry("101", "1", "97", null, "FILLED", T0, "0.04"); add.setAdd(true);
        PlanEntry.save(plan, List.of(add));
        var after = builder.replay(pos, plan);
        assertThat(after.actualR()).isEqualByComparingTo(before.actualR());
        assertThat(after.widths()).isEqualTo(before.widths());
    }

    @Test
    void unknownInitialEntryExcludesTheReplay() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(bar(T0 + M5, new double[]{100, 101, 97, 98})));
        assertThat(builder.replay(position("LONG", "100", "98", T0, T0 + M5),
                ladder(entry("100", "1", "98", null, "UNKNOWN", T0, "0")))).isNull();
    }

    @Test
    void limitCanHypotheticallyFillBeforeItsRecordedFillTime() {
        PlanEntry entry = entry("100", "1", "98", null, "FILLED", T0 + 3 * M5, "0.5");
        entry.setFilledPrice(new BigDecimal("100.2"));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, new double[]{100, 101, 99, 100}), bar(T0 + 2 * M5, new double[]{100, 101, 97, 98})));
        assertThat(builder.replay(position("LONG", "100.2", "98", T0 + 3 * M5, T0 + 4 * M5), ladder(entry))
                .untouched().r()).isEqualByComparingTo("-1.03");
    }

    /** 价格正好碰到限价不算成交，要穿过去：只碰到限价 100 的档一直没成交，重放里首档没成交就没有重放 */
    @ParameterizedTest
    @CsvSource({"LONG,98,104", "SHORT,102,96"})
    void limitJustTouchedDoesNotFill(String side, String stop, String target) {
        boolean isLong = "LONG".equals(side);
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0 + M5, isLong ? new double[]{100.5, 101, 100, 100.5} : new double[]{99.5, 100, 99, 99.5}),
                bar(T0 + 2 * M5, isLong ? new double[]{100.5, 104.5, 100.2, 104} : new double[]{99.5, 99.8, 95.5, 96})));
        assertThat(builder.replay(position(side, "100", "100", T0, T0 + 2 * M5),
                ladder(entry("100", "1", stop, target, "CANCELLED", T0 + 2 * M5, "0")))).isNull();
    }

    /** 刚平仓：市价首档成交那根之后还没有 K 线，重放里首档还没成交，没有重放 */
    @Test
    void justClosedMarketEntryHasNoReplayYet() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, new double[]{100, 100.5, 97.5, 98})));
        assertThat(builder.replay(position("LONG", "100", "98", T0 + 60_000L, T0 + 4 * 60_000L),
                ladder(entry(null, "1", "98", "104", "FILLED", T0 + 60_000L, "0.04")))).isNull();
    }

    /**
     * 重放走到平仓后 24 小时为止：拿了 83 小时的单子，平仓那根之后第 287 根打到止损还算，第 288 根不取。
     * 没有逐档记录的旧计划和有逐档记录的各走一遍
     */
    @ParameterizedTest
    @CsvSource({"false,287,STOP", "false,288,OPEN", "true,287,STOP", "true,288,OPEN"})
    void replayWalksUntilTwentyFourHoursAfterClose(boolean ladder, int offset, CaseFileBuilder.Outcome expected) {
        long closeBar = T0 + 1000 * M5;
        List<KlineBar> bars = List.of(
                bar(T0 + M5, new double[]{100, 101, 99, 100}),
                bar(closeBar + offset * M5, new double[]{100, 101, 97, 98}));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenAnswer(call -> bars.stream()
                .filter(b -> b.openTime() >= call.<Long>getArgument(2) && b.openTime() < call.<Long>getArgument(3)).toList());
        var replay = builder.replay(position("LONG", "100", "98", T0, closeBar + 60_000L),
                ladder ? ladder(entry(null, "1", "98", null, "FILLED", T0, "0.04")) : plan("98", null, null));
        assertThat(replay.untouched().outcome()).isEqualTo(expected);
    }

    /** 市价开仓、同一根 5m 里就平掉：K 线只取到那根开盘后 24 小时，拿满 24 小时的位置照样算得出来 */
    @Test
    void marketTradeClosedInItsEntryBarStillHasTheHoldPosition() {
        long day = 288 * M5;
        List<KlineBar> bars = new ArrayList<>();
        for (long t = T0; t < T0 + day + 12 * M5; t += M5) {
            // 第 24 小时最后一根收在 101，别的都收在 100
            bars.add(bar(t, new double[]{100, 100.5, 99.5, t == T0 + day - M5 ? 101 : 100}));
        }
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenAnswer(call -> bars.stream()
                .filter(b -> b.openTime() >= call.<Long>getArgument(2) && b.openTime() < call.<Long>getArgument(3)).toList());

        var replay = builder.replay(position("LONG", "100", "99.9", T0 + 60_000L, T0 + 180_000L),
                ladder(entry(null, "1", "98", null, "FILLED", T0 + 60_000L, "0.04")));

        assertThat(replay.holdR()).isEqualByComparingTo("0.50");
        assertThat(replay.spanMs()).isEqualTo(24 * 3_600_000L);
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
