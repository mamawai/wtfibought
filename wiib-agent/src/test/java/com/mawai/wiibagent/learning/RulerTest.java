package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler.Settled;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 尺子：方向扣掉随便选的期望、行情三等分、止损和亏损离场之后只数算得出的、盯盘按方向数做成了什么的轮、亏损后再开分同向和反手
 */
class RulerTest {

    private static final long T0 = 1791540000000L;
    private static final long MIN = 60_000L;

    private final PromptCatalog prompts = new PromptCatalog();
    private final PlayStatsAssembler playStats = mock(PlayStatsAssembler.class);
    private final TraderWatchStore watchStore = mock(TraderWatchStore.class);
    private final WatchRounds watchRounds = mock(WatchRounds.class);
    private final Ruler ruler = new Ruler(playStats, watchStore, mock(TraderPlanStore.class), watchRounds, prompts,
            mock(TraderViews.class));

    /**
     * 4h 到期的 4 笔：做空 3 笔（后来低、高、一样），做多 1 笔（后来高），另 1 笔没到期不算。
     * 这批时刻后来更高 2 次、更低 1 次：做多那行基准 50%，做空那行 25%，合计期望 (3×1 + 1×2) ÷ 16 = 31.25%
     */
    @Test
    void directionSubtractsTheRandomExpectationOfTheSameMix() {
        List<Settled> trades = List.of(
                settled("SHORT", "10", move(-1)), settled("SHORT", "-10", move(1)), settled("SHORT", "-10", move(0)),
                settled("LONG", "10", move(1)), settled("LONG", "10", move(null)));

        Ruler.Horizon h = Ruler.horizon(4, trades, CaseFileBuilder.Timing::move4h);

        assertThat(h.rows()).containsExactly(
                new Ruler.DirectionRow("LONG", 1, 1, new BigDecimal("100.0"), new BigDecimal("50.0"),
                        new BigDecimal("50.0"), new BigDecimal("50.0")),
                new Ruler.DirectionRow("SHORT", 3, 1, new BigDecimal("33.3"), new BigDecimal("25.0"),
                        new BigDecimal("8.3"), new BigDecimal("28.9")),
                new Ruler.DirectionRow("ALL", 4, 2, new BigDecimal("50.0"), new BigDecimal("31.3"),
                        new BigDecimal("18.8"), new BigDecimal("25.0")));
    }

    /** 7 笔算得出的按路径效率排好切成 3、2、2 笔，1 笔算不出另报 */
    @Test
    void regimeSplitsTheKnownTradesIntoThirds() {
        List<Settled> trades = List.of(
                settled("SHORT", "5", efficiency("0.30")), settled("SHORT", "-3", efficiency("0.05")),
                settled("LONG", "-1", efficiency("0.12")), settled("LONG", "2", efficiency("0.40")),
                settled("SHORT", "4", efficiency("0.20")), settled("SHORT", "-6", efficiency("0.10")),
                settled("LONG", "7", efficiency("0.55")), settled("LONG", "9", efficiency(null)));

        Ruler.Regime r = Ruler.regime(trades);

        assertThat(r.tiers()).containsExactly(
                new Ruler.Tier(new BigDecimal("0.05"), new BigDecimal("0.12"), 3, 0, new BigDecimal("-10.00")),
                new Ruler.Tier(new BigDecimal("0.20"), new BigDecimal("0.30"), 2, 2, new BigDecimal("9.00")),
                new Ruler.Tier(new BigDecimal("0.40"), new BigDecimal("0.55"), 2, 2, new BigDecimal("9.00")));
        assertThat(r.unknown()).isEqualTo(1);
    }

    /** 止损只数有原始止损、K 线齐的；亏损离场之后只数亏损、出场后 K 线齐的，1R 只数有原始止损的 */
    @Test
    void stopsCountOnlyWhatCanBeWorkedOut() {
        List<Settled> trades = List.of(
                settled("LONG", "-5", stops(true, true, true, false, true, false, true)),
                settled("LONG", "-5", stops(false, true, true, true, true, null, null)),
                // 赚钱的单子不进亏损离场之后
                settled("SHORT", "8", stops(false, false, true, true, true, true, true)),
                // 出场后 K 线不齐的亏损单不进
                settled("SHORT", "-2", stops(null, null, false, true, true, true, true)));

        assertThat(Ruler.stops(trades)).isEqualTo(new Ruler.Stops(3, 1, 3, 2, 2, 1, 2, 1, 0, 1));
    }

    /**
     * 亏损了结后 60 分钟内同币再开：同方向的算同向，只有反方向的算反手；别的币、过了 60 分钟的不算
     */
    @Test
    void reentrySeparatesSameSideFromReversals() {
        Settled loss = trade("BTCUSDT", "SHORT", "-50", T0, T0 + 60 * MIN);
        Settled sameSide = trade("BTCUSDT", "SHORT", "100", T0 + 90 * MIN, T0 + 100 * MIN);
        Settled reversal = trade("BTCUSDT", "LONG", "-30", T0 + 110 * MIN, T0 + 130 * MIN);
        Settled otherCoin = trade("ETHUSDT", "SHORT", "20", T0 + 80 * MIN, T0 + 85 * MIN);
        Settled tooLate = trade("BTCUSDT", "SHORT", "40", T0 + 240 * MIN, T0 + 250 * MIN);

        Ruler.Reentry r = Ruler.reentry(List.of(loss.pos(), sameSide.pos(), reversal.pos(), otherCoin.pos(), tooLate.pos()));

        assertThat(r.same()).isEqualTo(new Ruler.Bucket(1, 1, new BigDecimal("100.00")));
        assertThat(r.reverse()).isEqualTo(new Ruler.Bucket(1, 0, new BigDecimal("-30.00")));
    }

    /**
     * 盯盘按方向：向上命中那条告诉它的那一轮开了仓，向下命中那条是中途告诉的、之后只移了止损，到时刻那条没命中。
     * 同一轮两条命中只数一次
     */
    @Test
    void watchesCountTheRoundsThatActedOnAHit() {
        AiTrader t = trader();
        AiTraderWatch up = watch(1L, AiTraderWatch.TOUCH_ABOVE, AiTraderWatch.STATUS_FIRED, T0);
        AiTraderWatch upAgain = watch(2L, AiTraderWatch.CLOSE_ABOVE, AiTraderWatch.STATUS_FIRED, T0);
        AiTraderWatch down = watch(3L, AiTraderWatch.TOUCH_BELOW, AiTraderWatch.STATUS_FIRED, T0 + 30 * MIN);
        AiTraderWatch time = watch(4L, AiTraderWatch.AT_TIME, AiTraderWatch.STATUS_REPLACED, null);
        when(watchStore.inRound(7L, 1)).thenReturn(List.of(up, upAgain, down, time));
        AiTraderDecision opened = round(100L, T0, """
                [{"tool":"open_position","status":"ok","args":{"symbol":"BTCUSDT","side":"LONG"}}]""");
        AiTraderDecision movedLater = round(101L, T0 + 20 * MIN, """
                [{"tool":"close_position","status":"ok","at":%d,"args":{"symbol":"BTCUSDT"}},
                 {"tool":"set_stop_loss","status":"ok","at":%d,"args":{"symbol":"BTCUSDT"}}]"""
                .formatted(T0 + 25 * MIN, T0 + 35 * MIN));
        when(watchRounds.toldAll(t, List.of(up, upAgain, down))).thenReturn(Map.of(
                1L, new WatchRounds.Told(opened, false), 2L, new WatchRounds.Told(opened, false),
                3L, new WatchRounds.Told(movedLater, true)));
        when(playStats.settled(eq(t), anyInt())).thenReturn(List.of());

        assertThat(ruler.measure(t).watches()).containsExactly(
                new Ruler.WatchRow("UP", 2, 2, 1, 0),
                new Ruler.WatchRow("DOWN", 1, 1, 0, 1),
                new Ruler.WatchRow("TIME", 1, 0, 0, 0));
    }

    /** 复盘素材里的尺子块：本局一笔都没有给空串；有单子按块头、方向、行情、止损、亏损离场之后、盯盘、亏损后再开成文 */
    @Test
    void blockIsEmptyWithoutTradesAndRendersEveryLineOtherwise() {
        AiTrader t = trader();
        when(playStats.settled(eq(t), anyInt())).thenReturn(List.of());
        assertThat(ruler.block(t, AgentLang.ZH)).isEmpty();

        when(playStats.settled(eq(t), anyInt())).thenReturn(List.of(settled("SHORT", "10", move(-1))));
        String block = ruler.block(t, AgentLang.ZH);

        assertThat(block).startsWith("【尺子】").contains(
                "  做空 1 笔，方向对 1 笔（100.0%）",
                "  做多：还没有满这个时长的单子",
                "行情分档", "止损：", "亏损离场之后", "盯盘", "亏损了结后 60 分钟内同一个币再开：同方向 0 笔");
    }

    // ==================== 造数 ====================

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        return t;
    }

    private static AiTraderWatch watch(long id, String kind, String status, Long wokeAt) {
        AiTraderWatch w = new AiTraderWatch();
        w.setId(id);
        w.setKind(kind);
        w.setStatus(status);
        w.setSymbol("BTCUSDT");
        w.setForSymbol("BTCUSDT");
        w.setWokeAt(wokeAt);
        return w;
    }

    private static AiTraderDecision round(long id, long wakeTime, String actions) {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(id);
        d.setWakeTime(wakeTime);
        d.setSymbol("BTCUSDT");
        d.setActionsJson(actions);
        return d;
    }

    /** 只关心方向的 Timing */
    private static CaseFileBuilder.Timing move(Integer move4h) {
        return new CaseFileBuilder.Timing(null, false, false, false, move4h, null, null, null, null, false, false, null, null);
    }

    private static CaseFileBuilder.Timing efficiency(String e) {
        return new CaseFileBuilder.Timing(null, false, false, false, null, null, e == null ? null : new BigDecimal(e),
                null, null, false, false, null, null);
    }

    private static CaseFileBuilder.Timing stops(Boolean s4, Boolean s24, boolean afterComplete, boolean b4, boolean b24,
                                                Boolean r4, Boolean r24) {
        return new CaseFileBuilder.Timing(null, false, false, afterComplete, null, null, null, s4, s24, b4, b24, r4, r24);
    }

    private static Settled settled(String side, String net, CaseFileBuilder.Timing timing) {
        FuturesPositionDTO p = position("BTCUSDT", side, net, T0, T0 + MIN);
        return new Settled(p, new AiTraderPlan(), null, timing);
    }

    private static Settled trade(String symbol, String side, String net, long openMs, long closeMs) {
        return new Settled(position(symbol, side, net, openMs, closeMs), new AiTraderPlan(), null, move(null));
    }

    private static FuturesPositionDTO position(String symbol, String side, String net, long openMs, long closeMs) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setSymbol(symbol);
        p.setSide(side);
        p.setClosedPnl(new BigDecimal(net));
        p.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(openMs), ZoneId.systemDefault()));
        p.setUpdatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(closeMs), ZoneId.systemDefault()));
        return p;
    }
}
