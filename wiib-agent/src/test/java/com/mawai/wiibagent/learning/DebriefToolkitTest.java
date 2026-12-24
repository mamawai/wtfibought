package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.wakeup.WakeTrace;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 查历史的两个工具：轮次详情先给总览（回执只带开头）、按调用序号再给全文，别人的轮和整理记忆行不给；
 * 历史单子不给编号是清单（带开仓时的行情判断和持仓期间的路径），给编号是那一笔的事实表。
 */
@InLang(AgentLang.ZH)
class DebriefToolkitTest {

    private static final long T0 = 1785110400000L;
    private static final long H = 3_600_000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
    }

    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final DebriefToolkit toolkit = new DebriefToolkit(decisionMapper, planStore, simTradeClient,
            new CaseFileBuilder(historyStore), new CaseFileRenderer());

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        return t;
    }

    private static AiTraderDecision round(String kind, String traceJson) {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(901L);
        d.setTraderId(7L);
        d.setRoundNo(1);
        d.setWakeTime(T0);
        d.setKind(kind);
        d.setStatus(AiTraderDecision.STATUS_OK);
        d.setReasoning("这一轮的正文");
        d.setTraceJson(traceJson);
        return d;
    }

    /** 两段、两次模型调用的轨迹：第一次调 klines（回执 500 字），第二次是第二段的开头，给结论 */
    private static String trace() {
        WakeTrace trace = new WakeTrace(7L, AiTraderDecision.KIND_TRADE, null, T0, 900, BigDecimal.TEN, 0, 0);
        trace.prompt("系统提示词", "开场白：账户与持仓");
        trace.callStart();
        trace.callEnd("先看结构", List.of(new AssistantMessage.ToolCall("c1", "function", "klines", "{\"symbol\":\"BTCUSDT\"}")));
        trace.toolResult("c1", "klines", "{\"rows\":\"" + "x".repeat(500) + "\"}");
        trace.stage("第二段的开场白");
        trace.callStart();
        trace.callEnd("结论：开多", List.of());
        trace.end(AiTraderDecision.STATUS_OK, null, BigDecimal.TEN, 10, 2, 100L);
        return trace.toJson();
    }

    /** 总览每次调用都列，带写了多少字，不带字本身，回执只带开头；写的字和回执全文按调用序号查；开场白单独要 */
    @Test
    void roundDetailGivesToolsOverviewThenOneCallOrTheOpening() {
        when(decisionMapper.selectOne(any())).thenReturn(round(AiTraderDecision.KIND_TRADE, trace()));
        DebriefToolkit.RoundDetailTool tools = toolkit.roundDetailFor(trader());

        String overview = tools.roundDetail(901L, null, null);

        assertThat(overview).contains("\"decisionId\":901").contains("{\"call\":1,\"textChars\":4,").contains("\"name\":\"klines\"")
                .contains("{\"call\":2,\"textChars\":5,\"tools\":[]}")
                .doesNotContain("先看结构").doesNotContain("开场白").doesNotContain("x".repeat(400));

        assertThat(tools.roundDetail(901L, 1, null)).contains("\"call\":1").contains("先看结构").contains("x".repeat(500));
        assertThat(tools.roundDetail(901L, 9, null)).contains("\"available\":false");

        assertThat(tools.roundDetail(901L, null, true)).contains("\"opening\":\"开场白：账户与持仓\"")
                .contains("\"stageOpenings\":[{\"call\":2,\"text\":\"第二段的开场白\"}]")
                .doesNotContain("系统提示词").doesNotContain("klines");
        // 整盘轮不带 onlySymbol；没记耗时不带实际起止
        assertThat(overview).doesNotContain("onlySymbol").doesNotContain("ranFrom");
    }

    /** 只处理一个币的轮带 onlySymbol；记了耗时的带实际跑的时段，从落库时刻往前推 */
    @Test
    @SuppressWarnings("unchecked")
    void roundDetailCarriesScopeAndRealRunningTime() {
        AiTraderDecision single = round(AiTraderDecision.KIND_ALERT, trace());
        single.setSymbol("SOLUSDT");
        single.setLatencyMs(600_000);
        single.setCreatedAt(DbTime.localOf(T0 + 630_000L));
        when(decisionMapper.selectOne(any())).thenReturn(single);

        assertThat(toolkit.roundDetail(trader(), 901L, null, null)).contains("\"onlySymbol\":\"SOLUSDT\"")
                .contains("\"ranFrom\":\"" + SGT.format(T0 + 30_000L) + "\"")
                .contains("\"ranTo\":\"" + SGT.format(T0 + 630_000L) + "\"");
        // 这几列查询里得点名要
        ArgumentCaptor<LambdaQueryWrapper<AiTraderDecision>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(decisionMapper).selectOne(q.capture());
        assertThat(q.getValue().getSqlSelect()).contains("created_at").contains("latency_ms").contains("symbol");
    }

    /** 没存过程的行只有正文和动作；别的交易员的轮、整理记忆行不给 */
    @Test
    void roundDetailFallsBackToTextAndRefusesForeignOrReviewRows() {
        AiTraderDecision plain = round(AiTraderDecision.KIND_TRADE, null);
        plain.setActionsJson("[{\"tool\":\"open_position\",\"args\":{\"symbol\":\"BTCUSDT\"},\"rejected\":\"止损太窄\"}]");
        when(decisionMapper.selectOne(any())).thenReturn(plain);
        assertThat(toolkit.roundDetail(trader(), 901L, null, null)).contains("\"reasoning\":\"这一轮的正文\"")
                .contains("\"tool\":\"open_position\"").contains("\"status\":\"rejected\"");

        AiTraderDecision foreign = round(AiTraderDecision.KIND_TRADE, trace());
        foreign.setTraderId(8L);
        when(decisionMapper.selectOne(any())).thenReturn(foreign);
        assertThat(toolkit.roundDetail(trader(), 901L, null, null)).contains("\"available\":false");

        when(decisionMapper.selectOne(any())).thenReturn(round(AiTraderDecision.KIND_REVIEW, null));
        assertThat(toolkit.roundDetail(trader(), 901L, null, null)).contains("\"available\":false");
    }

    @Test
    void tradeHistoryListsClosedTradesThenOneFactSheet() {
        FuturesPositionDTO pos = new FuturesPositionDTO();
        pos.setId(42L);
        pos.setSymbol("BTCUSDT");
        pos.setSide("LONG");
        pos.setStatus("CLOSED");
        pos.setClosedBy("STOP_LOSS");
        pos.setEntryPrice(new BigDecimal("100000"));
        pos.setClosedPrice(new BigDecimal("99000"));
        pos.setClosedPnl(new BigDecimal("-50"));
        pos.setCreatedAt(Instant.ofEpochMilli(T0).atZone(ZoneId.systemDefault()).toLocalDateTime());
        pos.setUpdatedAt(Instant.ofEpochMilli(T0 + H).atZone(ZoneId.systemDefault()).toLocalDateTime());
        FuturesPositionDTO ignored = new FuturesPositionDTO();
        ignored.setId(43L);
        ignored.setSymbol("ETHUSDT");
        ignored.setSide("LONG");
        ignored.setCreatedAt(pos.getCreatedAt());
        ignored.setUpdatedAt(pos.getUpdatedAt());
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos, ignored));
        AiTraderPlan plan = new AiTraderPlan();
        plan.setPositionId(42L);
        plan.setPlayType("BREAKOUT");
        plan.setMarketState("RANGING");
        plan.setMarketView("99000~101500 来回");
        plan.setStopLossPrice(new BigDecimal("98000"));
        plan.setTakeProfitsJson("[{\"price\":103000,\"percent\":100}]");
        AiTraderPlan stale = new AiTraderPlan();
        stale.setPositionId(43L);
        stale.setStale(true);
        when(planStore.listAll(7L, 1)).thenReturn(List.of(plan, stale));
        // R = 2000：成交那根只认收盘 100600，下一根最高 101200 是 +0.6R，没到 103000；平仓那根开 99500，最低 98900 是逆向 0.55R
        when(historyStore.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, "100000", "100800", "99800", "100600"),
                bar(T0 + 300_000L, "100600", "101200", "100400", "101000"),
                bar(T0 + H, "99500", "99600", "98900", "99000")));

        String list = toolkit.tradeHistory(trader(), null);

        // 委托人标了不算数的那笔不列；带开仓时写的行情判断和持仓期间的路径，行情看法的全文清单里不带
        assertThat(list).contains("\"positionId\":42").contains("\"playType\":\"BREAKOUT\"")
                .contains("\"marketState\":\"RANGING\"").doesNotContain("99000~101500 来回")
                .contains("\"maxFavorableR\":0.60").contains("\"maxAdverseR\":0.55").contains("\"targetsHit\":0").contains("\"targets\":1")
                .doesNotContain("minutesToHalfR")
                .contains("\"closeManner\":\"stopLoss\"").doesNotContain("ETHUSDT");

        String one = toolkit.tradeHistory(trader(), 42L);

        // 点名一笔：事实表里有开仓时写的行情看法全文，路径行和止损之后那一行留着
        assertThat(one).contains("\"factSheet\":\"- [42] BTCUSDT LONG ").contains("99000~101500 来回")
                .contains("价格路径").contains("止损之后");
        assertThat(toolkit.tradeHistory(trader(), 43L)).contains("\"available\":false");
    }

    /**
     * 加过仓的单子：计划上的单子类型、行情判断、看法已经换成加仓时写的。清单里开仓时的两项取首批那一档的，另带最近一次加仓时写的；
     * 事实表的计划行两个行情判断都给，看法注明是加仓时的
     */
    @Test
    void tradeAddedToKeepsWhatWasWrittenAtEntryApartFromTheLatestAdd() {
        FuturesPositionDTO pos = new FuturesPositionDTO();
        pos.setId(42L);
        pos.setSymbol("BTCUSDT");
        pos.setSide("LONG");
        pos.setStatus("CLOSED");
        pos.setEntryPrice(new BigDecimal("100000"));
        pos.setClosedPrice(new BigDecimal("101000"));
        pos.setClosedPnl(new BigDecimal("50"));
        pos.setCreatedAt(Instant.ofEpochMilli(T0).atZone(ZoneId.systemDefault()).toLocalDateTime());
        pos.setUpdatedAt(Instant.ofEpochMilli(T0 + H).atZone(ZoneId.systemDefault()).toLocalDateTime());
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));
        AiTraderPlan plan = new AiTraderPlan();
        plan.setPositionId(42L);
        plan.setPlayType("BREAKOUT");
        plan.setMarketState("RANGING");
        plan.setMarketView("加仓时：区间上沿放量");
        plan.setStopLossPrice(new BigDecimal("99000"));
        PlanEntry first = entry(false, "PULLBACK", "TRENDING");
        PlanEntry add = entry(true, "BREAKOUT", "RANGING");
        PlanEntry.save(plan, List.of(first, add));
        when(planStore.listAll(7L, 1)).thenReturn(List.of(plan));
        when(historyStore.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of());

        assertThat(toolkit.tradeHistory(trader(), null)).contains("\"playType\":\"PULLBACK\"").contains("\"marketState\":\"TRENDING\"")
                .contains("\"lastAddPlayType\":\"BREAKOUT\"").contains("\"lastAddMarketState\":\"RANGING\"");
        assertThat(toolkit.tradeHistory(trader(), 42L))
                .contains("开仓时判断行情 单边；最近一次加仓时判断行情 震荡，看法 加仓时：区间上沿放量");
    }

    /** 一档成交了的入场：是不是加仓带来的、下单时写的单子类型和行情判断 */
    private static PlanEntry entry(boolean add, String playType, String marketState) {
        PlanEntry e = new PlanEntry();
        e.setAdd(add);
        e.setPlayType(playType);
        e.setMarketState(marketState);
        e.setQuantity(new BigDecimal("0.01"));
        e.setStop(new BigDecimal("99000"));
        e.setStatus("FILLED");
        e.setFilledPrice(new BigDecimal("100000"));
        e.setClosedAt(T0);
        return e;
    }

    private static KlineBar bar(long openTime, String o, String h, String l, String c) {
        return new KlineBar(openTime, openTime + 299_999L, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l),
                new BigDecimal(c), BigDecimal.ONE);
    }
}
