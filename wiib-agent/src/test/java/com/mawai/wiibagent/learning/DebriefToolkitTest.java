package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.TradePairing;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 查历史的两个工具：轮次详情先给总览（回执只带开头）、按调用序号再给全文，别人的轮和复盘行不给；
 * 历史单子不给编号是清单（带开仓时的行情判断和持仓期间的路径），给编号是那一笔的事实表和单笔复盘。
 */
class DebriefToolkitTest {

    private static final long T0 = 1785110400000L;
    private static final long H = 3_600_000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
    }

    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final DebriefToolkit toolkit = new DebriefToolkit(decisionMapper, planMapper, simTradeClient,
            new CaseFileBuilder(historyStore), new CaseFileRenderer(new PromptCatalog()));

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
        single.setCreatedAt(TradePairing.localOf(T0 + 630_000L));
        when(decisionMapper.selectOne(any())).thenReturn(single);

        assertThat(toolkit.roundDetail(trader(), 901L, null, null)).contains("\"onlySymbol\":\"SOLUSDT\"")
                .contains("\"ranFrom\":\"" + SGT.format(T0 + 30_000L) + "\"")
                .contains("\"ranTo\":\"" + SGT.format(T0 + 630_000L) + "\"");
        // 这几列查询里得点名要
        ArgumentCaptor<LambdaQueryWrapper<AiTraderDecision>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(decisionMapper).selectOne(q.capture());
        assertThat(q.getValue().getSqlSelect()).contains("created_at").contains("latency_ms").contains("symbol");
    }

    /** 没存过程的行只有正文和动作；别的交易员的轮、复盘行不给 */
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

    /**
     * 简报：只取这一局成功、写了简报的每日反思，新的在前；每篇带写的时刻和它看到哪个时刻为止（早 24 小时）。
     * 篇数不给是 3，给多了按 14。那批单子里有现在被主人标了不算数的，那篇不给，篇数照样按要的取
     */
    @Test
    @SuppressWarnings("unchecked")
    void dailyBriefsGivesTheLatestBriefsWithWhatEachCovers() {
        AiTraderDecision review = new AiTraderDecision();
        review.setWakeTime(T0);
        review.setBrief("这两天只开了一笔 BTC 多单，市价追进去被止损打掉。");
        when(decisionMapper.selectList(any())).thenReturn(List.of(review));
        DebriefToolkit.DailyBriefsTool tool = toolkit.dailyBriefsFor(trader());

        assertThat(tool.dailyBriefs(null)).isEqualTo("[{\"reviewedAt\":\"" + SGT.format(T0) + "\",\"coversUpTo\":\""
                + SGT.format(T0 - 24 * H) + "\",\"brief\":\"这两天只开了一笔 BTC 多单，市价追进去被止损打掉。\"}]");
        AiTraderPlan stale = new AiTraderPlan();
        stale.setReviewId(880L);
        when(planMapper.selectList(any())).thenReturn(List.of(stale));
        tool.dailyBriefs(99);

        ArgumentCaptor<LambdaQueryWrapper<AiTraderDecision>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(decisionMapper, times(2)).selectList(q.capture());
        LambdaQueryWrapper<AiTraderDecision> first = q.getAllValues().getFirst();
        assertThat(first.getSqlSegment()).contains("brief IS NOT NULL").doesNotContain("NOT IN")
                .contains("ORDER BY wake_time DESC").endsWith("LIMIT 3");
        assertThat(first.getParamNameValuePairs().values())
                .contains(7L, 1, AiTraderDecision.KIND_REVIEW, AiTraderDecision.STATUS_OK);
        LambdaQueryWrapper<AiTraderDecision> last = q.getAllValues().getLast();
        assertThat(last.getSqlSegment()).contains("id NOT IN").endsWith("LIMIT 14");
        assertThat(last.getParamNameValuePairs().values()).contains(880L);
        ArgumentCaptor<LambdaQueryWrapper<AiTraderPlan>> plans = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(planMapper, times(2)).selectList(plans.capture());
        assertThat(plans.getValue().getSqlSegment()).contains("stale =").contains("review_id IS NOT NULL");
        assertThat(plans.getValue().getParamNameValuePairs().values()).contains(7L, 1, true);
    }

    @Test
    void tradeHistoryListsClosedTradesThenOneFactSheetWithItsDebrief() {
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
        when(planMapper.selectList(any())).thenReturn(List.of(plan, stale));
        // R = 2000：成交那根只认收盘 100600，下一根最高 101200 是 +0.6R（第 5 分钟），没到 103000；平仓那根开 99500
        when(historyStore.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar(T0, "100000", "100800", "99800", "100600"),
                bar(T0 + 300_000L, "100600", "101200", "100400", "101000"),
                bar(T0 + H, "99500", "99600", "98900", "99000")));

        String list = toolkit.tradeHistory(trader(), AgentLang.ZH, null);

        // 主人标了不算数的那笔不列；带开仓时写的行情判断和持仓期间的路径，行情看法的全文清单里不带
        assertThat(list).contains("\"positionId\":42").contains("\"playType\":\"BREAKOUT\"")
                .contains("\"marketState\":\"RANGING\"").doesNotContain("99000~101500 来回")
                .contains("\"maxFavorableR\":0.60").contains("\"targetsHit\":0").contains("\"targets\":1")
                .contains("\"minutesToHalfR\":5")
                .contains("\"closeManner\":\"stopLoss\"").doesNotContain("ETHUSDT");

        AiTraderDecision debrief = new AiTraderDecision();
        debrief.setReasoning("【单笔复盘】\n路径：……");
        when(decisionMapper.selectOne(any())).thenReturn(debrief);

        String one = toolkit.tradeHistory(trader(), AgentLang.ZH, 42L);

        // 点名一笔：事实表里有开仓时写的行情看法全文
        assertThat(one).contains("\"factSheet\":\"- [42] BTCUSDT LONG ").contains("99000~101500 来回")
                .contains("\"debrief\":\"【单笔复盘】");
        assertThat(toolkit.tradeHistory(trader(), AgentLang.ZH, 43L)).contains("\"available\":false");
    }

    private static KlineBar bar(long openTime, String o, String h, String l, String c) {
        return new KlineBar(openTime, openTime + 299_999L, new BigDecimal(o), new BigDecimal(h), new BigDecimal(l),
                new BigDecimal(c), BigDecimal.ONE);
    }
}
