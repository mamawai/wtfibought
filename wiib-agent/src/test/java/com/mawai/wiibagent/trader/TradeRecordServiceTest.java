package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.learning.RunningDebriefs;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TradeRecordServiceTest {

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
    }

    private static final long OPEN_MS = 1785110400000L;   // 2026-07-27 00:00 UTC
    private static final long CLOSE_MS = OPEN_MS + 7_200_000L;

    private final SimTradeClient sim = mock(SimTradeClient.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final RunningDebriefs running = mock(RunningDebriefs.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final TradeRecordService service =
            new TradeRecordService(sim, planMapper, decisionMapper, running, new CaseFileBuilder(historyStore));

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(2);
        t.setSimUserId(99L);
        return t;
    }

    private static LocalDateTime at(long ms) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), ZoneId.systemDefault());
    }

    /** 一笔 LONG 已平：入场 100 → 出场 closed，默认主动平仓，创建/更新时刻分别是开/平 */
    private static FuturesPositionDTO closedLong(long id, String closed) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(id);
        p.setSymbol("BTCUSDT");
        p.setSide("LONG");
        p.setLeverage(5);
        p.setEntryPrice(new BigDecimal("100"));
        p.setClosedPrice(new BigDecimal(closed));
        p.setClosedPnl(new BigDecimal(closed).subtract(new BigDecimal("100")));
        p.setStatus("CLOSED");
        p.setClosedBy("FILLED");
        p.setCreatedAt(at(OPEN_MS));
        p.setUpdatedAt(at(CLOSE_MS));
        return p;
    }

    private static AiTraderPlan plan(long openedWakeTime) {
        AiTraderPlan pl = new AiTraderPlan();
        pl.setId(11L);
        pl.setSymbol("BTCUSDT");
        pl.setSide("LONG");
        pl.setPlayType("BREAKOUT");
        pl.setSignalsUsed("4h 突破前高");
        pl.setInvalidationCondition("跌回 95");
        pl.setOpenedWakeTime(openedWakeTime);
        return pl;
    }

    /** 开成了 BTCUSDT 多单的一轮动作 */
    private static final String OPENED_BTC_LONG =
            "[{\"tool\":\"open_position\",\"args\":{\"symbol\":\"BTCUSDT\",\"side\":\"LONG\"},\"status\":\"ok\"}]";

    private static AiTraderDecision decision(long id, long wakeTime, String reasoning, String actionsJson) {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(id);
        d.setWakeTime(wakeTime);
        d.setKind(AiTraderDecision.KIND_TRADE);
        d.setReasoning(reasoning);
        d.setActionsJson(actionsJson);
        return d;
    }

    /** 止损带走：配上计划与开仓决策，不挂平仓决策（依据是计划里的原始止损）；带持仓期间的路径事实 */
    @Test
    void pairsPlanAndOpenDecisionAndSkipsCloseDecisionWhenStoppedOut() {
        FuturesPositionDTO pos = closedLong(1L, "94");
        pos.setClosedBy("STOP_LOSS");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        AiTraderPlan plan = plan(OPEN_MS);
        plan.setStopLossPrice(new BigDecimal("95"));
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        // R = 5：下一根最高 104 是 +0.8R，第 5 分钟到 +0.5R；没设止盈
        when(historyStore.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                new KlineBar(OPEN_MS, OPEN_MS + 299_999L, new BigDecimal("100"), new BigDecimal("101"), new BigDecimal("99"),
                        new BigDecimal("101"), BigDecimal.ONE),
                new KlineBar(OPEN_MS + 300_000L, OPEN_MS + 599_999L, new BigDecimal("101"), new BigDecimal("104"),
                        new BigDecimal("100"), new BigDecimal("103"), BigDecimal.ONE),
                new KlineBar(CLOSE_MS, CLOSE_MS + 299_999L, new BigDecimal("96"), new BigDecimal("96"), new BigDecimal("94"),
                        new BigDecimal("94"), BigDecimal.ONE)));
        // 第一次 selectList 是开仓决策查询，第二次是平仓决策查询
        when(decisionMapper.selectList(any())).thenReturn(
                List.of(decision(100L, OPEN_MS, "突破做多", OPENED_BTC_LONG)),
                List.of());

        List<TradeRecordService.TradeRecord> out = service.closedTrades(trader());

        assertThat(out).hasSize(1);
        TradeRecordService.TradeRecord r = out.get(0);
        assertThat(r.positionId()).isEqualTo(1L);
        // 下发的是语言无关的码，文案在前端词表里
        assertThat(r.closeMannerKey()).isEqualTo("stopLoss");
        assertThat(r.plan().getSignalsUsed()).isEqualTo("4h 突破前高");
        assertThat(r.openDecision().id()).isEqualTo(100L);
        assertThat(r.openDecision().reasoning()).isEqualTo("突破做多");
        assertThat(r.closeDecision()).isNull();
        assertThat(r.openedAt()).isEqualTo(OPEN_MS);
        assertThat(r.closedAt()).isEqualTo(CLOSE_MS);
        assertThat(r.held()).isEqualTo(new CaseFileBuilder.Held(new BigDecimal("0.80"), 5L, null, 0));
    }

    /** 主动平仓：从 actionsJson 里按 positionId 找到平仓那一轮，带 reason；多轮减仓取最后一轮 */
    @Test
    void activeCloseFindsDecisionByPositionIdKeepingLatest() {
        FuturesPositionDTO pos = closedLong(7L, "108");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of(plan(OPEN_MS)));
        String first = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":0.5,\"reason\":\"先减半\"},\"status\":\"ok\"}]";
        String last = "[{\"tool\":\"klines\"},{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":0.5,\"reason\":\"失效条件触发\"},\"status\":\"pending\"}]";
        String other = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":8,\"quantity\":1,\"reason\":\"别的仓\"},\"status\":\"ok\"}]";
        when(decisionMapper.selectList(any())).thenReturn(
                List.of(decision(100L, OPEN_MS, "突破做多", "[]")),
                List.of(decision(101L, OPEN_MS + 900_000L, "减半", first),
                        decision(102L, OPEN_MS + 1_800_000L, "别的", other),
                        decision(103L, OPEN_MS + 3_600_000L, "走人", last)));

        TradeRecordService.TradeRecord r = service.closedTrades(trader()).get(0);

        assertThat(r.closeMannerKey()).isEqualTo("manual");
        assertThat(r.closeDecision().id()).isEqualTo(103L);
        assertThat(r.closeDecision().reason()).isEqualTo("失效条件触发");
        assertThat(r.closeDecision().reasoning()).isEqualTo("走人");
    }

    /** 同一 wake_time 撞上两行：开了仓的那条才是开仓决策 */
    @Test
    void sameBoundaryPrefersDecisionThatOpened() {
        FuturesPositionDTO pos = closedLong(1L, "108");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of(plan(OPEN_MS)));
        AiTraderDecision manual = decision(101L, OPEN_MS, "主人叫醒，突破做多", OPENED_BTC_LONG);
        manual.setKind(AiTraderDecision.KIND_MANUAL);
        when(decisionMapper.selectList(any())).thenReturn(
                List.of(decision(100L, OPEN_MS, "例行 HOLD", "[{\"tool\":\"klines\"}]"), manual),
                List.of());

        TradeRecordService.TradeRecord r = service.closedTrades(trader()).get(0);

        assertThat(r.openDecision().id()).isEqualTo(101L);
        assertThat(r.openDecision().kind()).isEqualTo(AiTraderDecision.KIND_MANUAL);
    }

    @Test
    void reverseOpeningDecisionIsRecognizedAndPartialCloseStillLinks() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(closedLong(7L, "108")));
        when(planMapper.selectList(any())).thenReturn(List.of(plan(OPEN_MS)));
        String opened = """
                [{"tool":"reverse_position","status":"ok","result":{
                  "close":{"tool":"close_position","status":"ok","args":{"positionId":6}},
                  "open":{"tool":"open_position","status":"ok","args":{"symbol":"BTCUSDT","side":"LONG"}}
                }}]
                """;
        String partial = """
                [{"tool":"reverse_position","status":"partial","result":{
                  "close":{"tool":"close_position","status":"ok","args":{"positionId":7,"reason":"反弹失效"}},
                  "open":{"tool":"open_position","status":"error"}
                }}]
                """;
        String unknown = """
                [{"tool":"reverse_position","status":"unknown","result":{
                  "close":{"tool":"close_position","status":"unknown","args":{"positionId":7,"reason":"不能顶掉已确认成交"}},
                  "open":{"tool":"open_position","status":"not_attempted"}
                }}]
                """;
        when(decisionMapper.selectList(any())).thenReturn(
                List.of(decision(100L, OPEN_MS, "反手做多", opened), decision(101L, OPEN_MS, "HOLD", "[]")),
                List.of(decision(102L, CLOSE_MS, "反手做空但只平掉", partial), decision(103L, CLOSE_MS, "未知", unknown)));
        var trade = service.closedTrades(trader()).getFirst();
        assertThat(trade.openDecision().id()).isEqualTo(100L);
        assertThat(trade.closeDecision().id()).isEqualTo(102L);
        assertThat(trade.closeDecision().reason()).isEqualTo("反弹失效");
    }

    /** 续立计划的开仓时刻是对账那一轮：那一轮只处理 ETH、没开这个币，不挂开仓决策 */
    @Test
    void carriedPlanDoesNotLinkTheReconcilingRoundAsOpening() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(closedLong(1L, "108")));
        when(planMapper.selectList(any())).thenReturn(List.of(plan(OPEN_MS)));
        AiTraderDecision ethRound = decision(100L, OPEN_MS, "只处理 ETH",
                "[{\"tool\":\"open_position\",\"args\":{\"symbol\":\"ETHUSDT\",\"side\":\"LONG\"},\"status\":\"ok\"}]");
        ethRound.setSymbol("ETHUSDT");
        when(decisionMapper.selectList(any())).thenReturn(List.of(ethRound), List.of());

        assertThat(service.closedTrades(trader()).getFirst().openDecision()).isNull();
    }

    /** 下单结果未知（重发也没问到）的开仓照样立了计划，后来对账认领了成交：那一轮就是开仓决策 */
    @Test
    void unknownOutcomeOpenStillLinksAsTheOpenDecision() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(closedLong(1L, "108")));
        when(planMapper.selectList(any())).thenReturn(List.of(plan(OPEN_MS)));
        when(decisionMapper.selectList(any())).thenReturn(List.of(decision(100L, OPEN_MS, "突破做多",
                "[{\"tool\":\"open_position\",\"args\":{\"symbol\":\"BTCUSDT\",\"side\":\"LONG\"},\"status\":\"unknown\","
                        + "\"result\":{\"status\":\"unknown\",\"entries\":[{\"status\":\"unknown\"}]}}]")), List.of());

        assertThat(service.closedTrades(trader()).getFirst().openDecision().id()).isEqualTo(100L);
    }

    /** 两轮同时在跑、各平一部分：按动作做成的时刻取最后一次，不按哪一轮开始得晚 */
    @Test
    void overlappingRoundsKeepTheCloseDoneLast() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(closedLong(7L, "108")));
        when(planMapper.selectList(any())).thenReturn(List.of());
        // 先开始的那轮后平；后开始的那轮先平了一半
        String finalClose = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"reason\":\"平完\"},\"status\":\"ok\",\"at\":"
                + CLOSE_MS + "}]";
        String halfClose = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"reason\":\"先减半\"},\"status\":\"ok\",\"at\":"
                + (CLOSE_MS - 600_000L) + "}]";
        when(decisionMapper.selectList(any())).thenReturn(List.of(
                decision(101L, OPEN_MS + 900_000L, "单币轮", finalClose),
                decision(102L, OPEN_MS + 1_800_000L, "整盘轮", halfClose)));

        TradeRecordService.TradeRecord r = service.closedTrades(trader()).getFirst();

        assertThat(r.closeDecision().id()).isEqualTo(101L);
        assertThat(r.closeDecision().reason()).isEqualTo("平完");
    }

    /** 预案把仓位平完：了结方式是主动平仓，平仓决策挂那一行预案执行 */
    @Test
    @SuppressWarnings("unchecked")
    void presetCloseCountsAsTheCloseDecision() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(closedLong(7L, "108")));
        when(planMapper.selectList(any())).thenReturn(List.of());
        AiTraderDecision earlier = decision(101L, OPEN_MS + 900_000L, "先减半",
                "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"reason\":\"先减半\"},\"status\":\"ok\"}]");
        AiTraderDecision preset = decision(105L, CLOSE_MS, "到 108 全平：已执行",
                "[{\"tool\":\"preset\",\"args\":{\"type\":\"CLOSE\",\"positionId\":7,\"closePercent\":100},\"status\":\"ok\",\"result\":\"平了\",\"at\":"
                        + CLOSE_MS + "}]");
        preset.setKind(AiTraderDecision.KIND_PRESET);
        when(decisionMapper.selectList(any())).thenReturn(List.of(earlier, preset));

        TradeRecordService.TradeRecord r = service.closedTrades(trader()).getFirst();

        assertThat(r.closeMannerKey()).isEqualTo("manual");
        assertThat(r.closeDecision().id()).isEqualTo(105L);
        assertThat(r.closeDecision().kind()).isEqualTo(AiTraderDecision.KIND_PRESET);
        assertThat(r.closeDecision().reason()).isNull();
        // 库里粗筛就得把预案行带上：类型有 PRESET，正文按 close_position 或预案的平仓类型找
        ArgumentCaptor<LambdaQueryWrapper<AiTraderDecision>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(decisionMapper, atLeastOnce()).selectList(q.capture());
        LambdaQueryWrapper<AiTraderDecision> closes = q.getAllValues().stream()
                .filter(w -> w.getSqlSegment().contains("LIKE")).findFirst().orElseThrow();
        assertThat(closes.getParamNameValuePairs().values())
                .contains(AiTraderDecision.KIND_PRESET, "%close_position%", "%\"type\":\"CLOSE\"%");
    }

    /** 被拒/出错/没执行的 close_position 不算数：仓位早平了之后再对它下的失败动作不能顶掉真正的平仓决策 */
    @Test
    void rejectedErrorOrNotAttemptedCloseActionsIgnored() {
        FuturesPositionDTO pos = closedLong(7L, "108");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of());
        String real = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":1,\"reason\":\"失效条件触发\"},\"status\":\"ok\"}]";
        String rejected = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":1,\"reason\":\"再平一次\"},\"rejected\":\"仓位不存在\"}]";
        String error = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":1,\"reason\":\"又来\"},\"status\":\"error\",\"error\":\"sim 500\"}]";
        String notAttempted = "[{\"tool\":\"close_position\",\"args\":{\"positionId\":7,\"quantity\":1,\"reason\":\"预算用完还在要\"},\"status\":\"not_attempted\"}]";
        when(decisionMapper.selectList(any())).thenReturn(List.of(
                decision(101L, OPEN_MS + 900_000L, "走人", real),
                decision(102L, OPEN_MS + 1_800_000L, "幻觉", rejected),
                decision(103L, OPEN_MS + 3_600_000L, "又幻觉", error),
                decision(104L, OPEN_MS + 5_400_000L, "没执行", notAttempted)));

        TradeRecordService.TradeRecord r = service.closedTrades(trader()).get(0);

        assertThat(r.closeDecision().id()).isEqualTo(101L);
        assertThat(r.closeDecision().reason()).isEqualTo("失效条件触发");
    }

    /** 配对走 pairAll 精确趟：position_id 绑定说了算，时间就近想交叉错配也不行 */
    @Test
    void positionIdJoinBeatsTimeProximity() {
        FuturesPositionDTO pos1 = closedLong(1L, "108");
        FuturesPositionDTO pos2 = closedLong(2L, "94");
        pos2.setCreatedAt(at(OPEN_MS + 600_000L));
        pos2.setUpdatedAt(at(CLOSE_MS + 600_000L));
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos1, pos2));
        // planX 绑 pos2 但开仓时刻贴着 pos1（反之亦然）：贪心时间就近会交叉错配
        AiTraderPlan planX = plan(OPEN_MS);
        planX.setId(11L);
        planX.setSignalsUsed("论点X");
        planX.setPositionId(2L);
        AiTraderPlan planY = plan(OPEN_MS + 600_000L);
        planY.setId(12L);
        planY.setSignalsUsed("论点Y");
        planY.setPositionId(1L);
        when(planMapper.selectList(any())).thenReturn(List.of(planX, planY));

        List<TradeRecordService.TradeRecord> out = service.closedTrades(trader());

        assertThat(out).hasSize(2);
        assertThat(out.get(0).positionId()).isEqualTo(1L);
        assertThat(out.get(0).plan().getSignalsUsed()).isEqualTo("论点Y");
        assertThat(out.get(1).plan().getSignalsUsed()).isEqualTo("论点X");
    }

    /** 无计划记录：plan/openDecision 为 null，记录本身仍在；开仓决策不查库 */
    @Test
    void noPlanStillListsTradeWithoutOpenDecision() {
        FuturesPositionDTO pos = closedLong(3L, "108");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of());
        when(decisionMapper.selectList(any())).thenReturn(List.of());

        List<TradeRecordService.TradeRecord> out = service.closedTrades(trader());

        assertThat(out).hasSize(1);
        assertThat(out.get(0).plan()).isNull();
        assertThat(out.get(0).openDecision()).isNull();
        assertThat(out.get(0).closeDecision()).isNull();
        assertThat(out.get(0).debrief()).isNull();
        // 无计划 → 开仓决策不查；只剩平仓决策和单笔复盘那两次
        verify(decisionMapper, times(2)).selectList(any());
    }

    /** 这笔有成功的单笔复盘：卡上挂它的决策编号和时刻，点了跳到时间线那一行 */
    @Test
    void debriefRowIsLinkedByPositionId() {
        FuturesPositionDTO pos = closedLong(3L, "108");
        pos.setClosedBy("STOP_LOSS");
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of());
        AiTraderDecision debrief = decision(500L, CLOSE_MS + 86_700_000L, null, null);
        debrief.setKind(AiTraderDecision.KIND_DEBRIEF);
        debrief.setStatus(AiTraderDecision.STATUS_OK);
        debrief.setPositionId(3L);
        // 第一次 selectList 是平仓决策查询，第二次是单笔复盘查询
        when(decisionMapper.selectList(any())).thenReturn(List.of(), List.of(debrief));

        TradeRecordService.DecisionRef ref = service.closedTrades(trader()).getFirst().debrief();

        assertThat(ref.id()).isEqualTo(500L);
        assertThat(ref.wakeTime()).isEqualTo(CLOSE_MS + 86_700_000L);
        assertThat(ref.kind()).isEqualTo(AiTraderDecision.KIND_DEBRIEF);
    }

    /** 计划行；positionId 为 null 就是没绑仓位，只能按时间就近配 */
    private static AiTraderPlan boundPlan(long id, Long positionId) {
        AiTraderPlan pl = plan(OPEN_MS);
        pl.setId(id);
        pl.setPositionId(positionId);
        return pl;
    }

    /** 一行单笔复盘：成功的，或带失败原因的 */
    private static AiTraderDecision debriefRow(long id, long positionId, String error) {
        AiTraderDecision d = decision(id, CLOSE_MS + 3_600_000L, null, null);
        d.setKind(AiTraderDecision.KIND_DEBRIEF);
        d.setStatus(error == null ? AiTraderDecision.STATUS_OK : AiTraderDecision.STATUS_ERROR);
        d.setError(error);
        d.setPositionId(positionId);
        return d;
    }

    /**
     * 卡片上立即复盘的几种状态：计划正好绑着、没复盘成功过的能点；失败过的照样能点，带上最近一次失败的原因；
     * 失败后又复盘成功的挂上复盘、不能点、不带失败原因；正在复盘的那一笔不能点、标成复盘中；
     * 忽略了的、按时间就近配上计划的、刚平仓平仓那根 K 线还没收进来的不能点
     */
    @Test
    void debriefStatesOnTheTradeCard() {
        FuturesPositionDTO justClosed = closedLong(9L, "108");
        justClosed.setUpdatedAt(at(System.currentTimeMillis() - 60_000L));
        List<FuturesPositionDTO> closed = List.of(closedLong(3L, "108"), closedLong(4L, "108"), closedLong(5L, "108"),
                closedLong(6L, "108"), closedLong(7L, "108"), closedLong(8L, "108"), justClosed);
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT)).thenReturn(closed);
        AiTraderPlan stale = boundPlan(25L, 7L);
        stale.setStale(true);
        when(planMapper.selectList(any())).thenReturn(List.of(boundPlan(21L, 3L), boundPlan(22L, 4L), boundPlan(23L, 5L),
                boundPlan(24L, null), stale, boundPlan(26L, 8L), boundPlan(27L, 9L)));
        // 开仓决策、平仓决策、单笔复盘三次查询
        when(decisionMapper.selectList(any())).thenReturn(List.of(), List.of(), List.of(debriefRow(600L, 4L, "单笔复盘超时"),
                debriefRow(601L, 8L, "单笔复盘超时"), debriefRow(602L, 8L, null)));
        when(running.positionOf(7L)).thenReturn(5L);

        Map<Long, TradeRecordService.TradeRecord> byPos = service.closedTrades(trader()).stream()
                .collect(Collectors.toMap(TradeRecordService.TradeRecord::positionId, r -> r));

        assertThat(byPos.get(3L).debriefable()).isTrue();
        assertThat(byPos.get(3L).debriefError()).isNull();
        assertThat(byPos.get(4L).debriefable()).isTrue();
        assertThat(byPos.get(4L).debriefError()).isEqualTo("单笔复盘超时");
        assertThat(byPos.get(5L).debriefing()).isTrue();
        assertThat(byPos.get(5L).debriefable()).isFalse();
        assertThat(byPos.get(6L).plan()).isNotNull();
        assertThat(byPos.get(6L).debriefable()).isFalse();
        assertThat(byPos.get(7L).debriefable()).isFalse();
        assertThat(byPos.get(8L).debrief().id()).isEqualTo(602L);
        assertThat(byPos.get(8L).debriefable()).isFalse();
        assertThat(byPos.get(8L).debriefError()).isNull();
        assertThat(byPos.get(9L).plan().getId()).isEqualTo(27L);
        assertThat(byPos.get(9L).debriefable()).isFalse();
    }

    /**
     * 这笔归哪篇统一复盘：进过的挂上那一篇；做完单笔复盘还没进的给预计的那一篇；
     * 主人标了不算数的不进统一复盘，两样都没有
     */
    @Test
    void reviewRefOrDueBoundaryOnTheTrade() {
        when(sim.getClosedPositions(99L, TradeRecordService.LIMIT))
                .thenReturn(List.of(closedLong(3L, "108"), closedLong(4L, "108"), closedLong(5L, "108")));
        AiTraderPlan reviewed = boundPlan(21L, 3L);
        reviewed.setReviewId(900L);
        AiTraderPlan stale = boundPlan(23L, 5L);
        stale.setStale(true);
        when(planMapper.selectList(any())).thenReturn(List.of(reviewed, boundPlan(22L, 4L), stale));
        AiTraderDecision review = decision(900L, CLOSE_MS + 172_800_000L, null, null);
        review.setKind(AiTraderDecision.KIND_REVIEW);
        // 开仓决策、平仓决策、单笔复盘、统一复盘四次查询
        when(decisionMapper.selectList(any())).thenReturn(List.of(), List.of(),
                List.of(debriefRow(600L, 3L, null), debriefRow(601L, 4L, null), debriefRow(602L, 5L, null)),
                List.of(review));

        Map<Long, TradeRecordService.TradeRecord> byPos = service.closedTrades(trader()).stream()
                .collect(Collectors.toMap(TradeRecordService.TradeRecord::positionId, r -> r));

        assertThat(byPos.get(3L).review().id()).isEqualTo(900L);
        assertThat(byPos.get(3L).review().wakeTime()).isEqualTo(CLOSE_MS + 172_800_000L);
        assertThat(byPos.get(3L).reviewDueAt()).isNull();
        assertThat(byPos.get(4L).review()).isNull();
        assertThat(byPos.get(4L).reviewDueAt()).isNotNull();
        assertThat(byPos.get(5L).review()).isNull();
        assertThat(byPos.get(5L).reviewDueAt()).isNull();
    }

    /** sim 无已平仓位：不查计划不查决策 */
    @Test
    void emptyWhenNothingClosed() {
        when(sim.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of());

        assertThat(service.closedTrades(trader())).isEmpty();

        verify(planMapper, never()).selectList(any());
        verify(decisionMapper, never()).selectList(any());
    }
}
