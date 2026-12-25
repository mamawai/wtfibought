package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibcommon.dto.FuturesOpenRequest;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibcommon.market.OrderFlowAggregator;
import com.mawai.wiibagent.agy.AgyRunner;
import com.mawai.wiibagent.agy.RealAgy;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibagent.toolkit.CrossAssetToolkit;
import com.mawai.wiibagent.toolkit.DerivativesToolkit;
import com.mawai.wiibagent.toolkit.EconCalendarToolkit;
import com.mawai.wiibagent.toolkit.FundFlowToolkit;
import com.mawai.wiibagent.toolkit.IndicatorToolkit;
import com.mawai.wiibagent.toolkit.MarketToolkit;
import com.mawai.wiibagent.toolkit.NewsToolkit;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibcommon.dto.FuturesBracket;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderWatchMapper;
import com.mawai.wiibagent.trader.ChangeLog;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.learning.DebriefToolkit;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.trader.trade.AccountGate;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibagent.trader.trade.PriceReach;
import com.mawai.wiibagent.trader.trade.PriceReachToolkit;
import com.mawai.wiibagent.trader.trade.TradeTools;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderRiskConfig;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibquant.mapper.EconCalendarMapper;
import com.mawai.wiibquant.market.service.CrossAssetService;
import com.mawai.wiibquant.market.service.FundFlowService;
import com.mawai.wiibquant.market.service.KlineFetcher;
import com.mawai.wiibquant.market.service.MarketDataService;
import com.mawai.wiibquant.market.service.NewsCache;
import com.mawai.wiibquant.market.service.NewsFlashLocalizer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mawai.wiibagent.agy.AgyWords.AGY;
import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.llm.LlmWords.LLM;
import static org.assertj.core.api.Assertions.assertThat;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;

/**
 * 唤醒挂的那批工具的双语契约。工具描述与提示词一样是模型逐字读的输入：混一句中文，
 * 英文 trader 就会跟着串语言。
 * <p>
 * 断言直接打在 {@link WakeSession#wakeTools} 上——那是建叶子时真正挂上去的那批，
 * 测试里另抄一份工具清单就等于漏掉后来新加的工具。
 */
@InLang(AgentLang.ZH)
class TraderToolI18nTest {

    private final BinanceRestClient binance = mock(BinanceRestClient.class);
    private final DebriefToolkit debriefToolkit = new DebriefToolkit(mock(AiTraderDecisionMapper.class),
            mock(TraderPlanStore.class), mock(SimTradeClient.class),
            new CaseFileBuilder(mock(KlineHistoryStore.class)), new CaseFileRenderer());
    private final ChangeLog changeLog = new ChangeLog(mock(SimTradeClient.class), mock(TraderPlanStore.class), mock(TraderViews.class));
    private final AiTrader trader = new AiTrader();

    private final WakeSession runner = new WakeSession(
            new IndicatorToolkit(new KlineFetcher(binance, 60_000)),
            new MarketToolkit(mock(MarketDataService.class), mock(OrderFlowAggregator.class)),
            new DerivativesToolkit(mock(MarketDataService.class)),
            new NewsToolkit(mock(NewsCache.class), mock(NewsFlashLocalizer.class)),
            new CrossAssetToolkit(mock(CrossAssetService.class)),
            new EconCalendarToolkit(mock(EconCalendarMapper.class)), new FundFlowToolkit(mock(FundFlowService.class)),
            new PriceReachToolkit(mock(PriceReach.class), mock(EntryContext.class)),
            debriefToolkit, changeLog, new LocalizedToolCallbacks(), new BoundedRuns(), mock(AgyRunner.class));

    /** 只做反射扫描的壳：工具方法一个都不会被调起来，依赖给 null 即可 */
    private final TradeTools tradeTools = new TradeTools(
            mock(SimTradeClient.class), 1L, Set.of("BTCUSDT"), Set.of("BTCUSDT"),
            sym -> BigDecimal.ONE,
            new TraderPlanStore(mock(AiTraderPlanMapper.class),
                    new TransactionTemplate(mock(PlatformTransactionManager.class)), mock(SimTradeClient.class)),
            new TraderWatchStore(mock(AiTraderWatchMapper.class), mock(ApplicationEventPublisher.class)),
            new TradeTools.WakeCtx(1L, 1, "1h", 0L, Long.MAX_VALUE, null, null), new MessageCatalog(),
            mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), mock(TraderShadowStore.class));

    private Map<String, String> descriptions() {
        return runner.wakeTools(trader, tradeTools, null).stream().collect(Collectors.toMap(
                cb -> cb.getToolDefinition().name(), cb -> cb.getToolDefinition().description()));
    }

    /** 框架按注解自动推导出来的那批工具名（toolsFromObject 走的就是它） */
    private Set<String> annotatedNames() {
        return Arrays.stream(ToolCallbacks.from(tradeTools, tradeTools.shadowTool(),
                        new IndicatorToolkit(new KlineFetcher(binance, 60_000)),
                        new MarketToolkit(mock(MarketDataService.class), mock(OrderFlowAggregator.class)),
                        new DerivativesToolkit(mock(MarketDataService.class)),
                        new CrossAssetToolkit(mock(CrossAssetService.class)),
                        new EconCalendarToolkit(mock(EconCalendarMapper.class)),
                        new FundFlowToolkit(mock(FundFlowService.class)),
                        new PriceReachToolkit(mock(PriceReach.class), mock(EntryContext.class)),
                        new NewsToolkit(mock(NewsCache.class), mock(NewsFlashLocalizer.class)),
                        debriefToolkit.tradeHistoryFor(trader), changeLog.toolFor(trader)))
                .map(cb -> cb.getToolDefinition().name())
                .collect(Collectors.toSet());
    }

    @Test
    void 英文trader拿到的工具描述全文无中文() {
        Map<String, String> en = en(this::descriptions);
        assertThat(en).isNotEmpty();
        en.forEach((name, description) -> {
            PromptI18nAssertions.assertNoCjk("英文工具名 " + name, name);
            PromptI18nAssertions.assertNoCjk("英文工具描述 " + name, description);
        });
    }

    /**
     * agy 收工具定义有总量上限：全部工具加起来超了，它会丢掉最大的那个，模型就看不到这个工具。
     * 量的是发给 agy 的那份工具列表。两个数都是实测收得下的量：59600 字符（英文），60500 字节（中文）；
     * 按字符算还是按字节算没测出来，所以两个都卡。
     */
    @Test
    void 全部工具的定义加起来在agy收得下的量以内() throws Exception {
        for (AgentLang lang : AgentLang.values()) {
            String toolList = LangScope.call(lang, () -> {
                ArrayNode tools = MAPPER.createArrayNode();
                for (ToolCallback cb : runner.wakeTools(trader, tradeTools, null)) {
                    tools.addObject().put("name", cb.getToolDefinition().name())
                            .put("description", cb.getToolDefinition().description())
                            .set("inputSchema", MAPPER.readTree(cb.getToolDefinition().inputSchema()));
                }
                return MAPPER.writeValueAsString(tools);
            });
            assertThat(toolList.length()).as("%s 字符数", lang.code()).isLessThanOrEqualTo(59_600);
            assertThat(toolList.getBytes(StandardCharsets.UTF_8).length).as("%s 字节数", lang.code()).isLessThanOrEqualTo(60_500);
        }
    }

    /** 工具表由 LocalizedToolCallbacks 出之后，挂上去的工具一个不能多一个不能少 */
    @Test
    void 工具集与注解自动推导那份逐个对得上() {
        assertThat(descriptions().keySet()).isEqualTo(annotatedNames());
    }

    /** 查自己过去的单子挂 trade_history、过去的变动挂 change_log；整理记忆用的 round_detail 不挂 */
    @Test
    void 唤醒挂历史单子和变动记录不挂轮次详情() {
        assertThat(descriptions().keySet()).contains("trade_history", "change_log").doesNotContain("round_detail");
    }

    /** 换描述不能把自动推导的 inputSchema 弄丢：参数没了模型就调不动工具 */
    @Test
    void 参数与schema照旧由注解推导() {
        ToolCallback open = runner.wakeTools(trader, tradeTools, null).stream()
                .filter(cb -> "open_position".equals(cb.getToolDefinition().name()))
                .findFirst().orElseThrow();
        assertThat(open.getToolDefinition().inputSchema())
                .contains("symbol").contains("stopLossPrice").contains("invalidationCondition");
        var schema = MAPPER.readTree(open.getToolDefinition().inputSchema());
        // 行情判断、看法和破例必填，目标依据只在设了止盈时要，交给护栏查
        assertThat(schema.path("required").toString()).contains("\"marketState\"", "\"marketView\"", "\"offPlan\"").doesNotContain("targetBasis");
        assertThat(schema.path("properties").path("entries").path("items").path("required").toString()).isEqualTo("[\"quantity\"]");
        assertThat(schema.path("properties").has("quantity")).isFalse();
        assertThat(schema.path("properties").has("orderType")).isFalse();
        var cancel = runner.wakeTools(trader, tradeTools, null).stream()
                .filter(cb -> "cancel_order".equals(cb.getToolDefinition().name())).findFirst().orElseThrow();
        assertThat(MAPPER.readTree(cancel.getToolDefinition().inputSchema()).path("required").toString())
                .isEqualTo("[\"orderIds\",\"reason\"]");
        assertThat(MAPPER.readTree(cancel.getToolDefinition().inputSchema()).path("properties").path("orderIds").path("type").asString()).isEqualTo("array");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"quantity\":0.01}]", "[{\"quantity\":0.01,\"limitPrice\":98000}]",
            "[{\"quantity\":0.01},{\"quantity\":0.02,\"limitPrice\":98000}]", "[]"})
    void wakeToolCallbackBindsEntryArrays(String entries) {
        var sim = mock(SimTradeClient.class);
        when(sim.getBrackets(any())).thenReturn(Map.of("BTCUSDT", List.of(
                new FuturesBracket(1, BigDecimal.ZERO, new BigDecimal("1000000000"), 150, BigDecimal.ZERO, BigDecimal.ZERO))));
        when(sim.openPosition(anyLong(), any())).thenAnswer(call -> {
            FuturesOpenRequest req = call.getArgument(1);
            var r = new FuturesOrderResponse(); r.setOrderId(1L);
            r.setStatus(req.getLimitPrice() == null ? "FILLED" : "PENDING"); r.setUpdatedAt(LocalDateTime.now());
            return r;
        });
        when(sim.getEquity(anyLong())).thenReturn(new BigDecimal("10000"));
        TradeTools bound = new TradeTools(sim, 1L, Set.of("BTCUSDT"), Set.of("BTCUSDT"),
                _ -> new BigDecimal("100000"), mock(TraderPlanStore.class), mock(TraderWatchStore.class),
                new TradeTools.WakeCtx(1L, 1, "1h", 0L, Long.MAX_VALUE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                new MessageCatalog(), mock(EntryContext.class), () -> true, _ -> null, new AccountGate(),
                mock(TraderShadowStore.class));
        ToolCallback cb = runner.wakeTools(trader, bound, null).stream()
                .filter(t -> "open_position".equals(t.getToolDefinition().name())).findFirst().orElseThrow();
        String result = cb.call("{\"symbol\":\"BTCUSDT\",\"side\":\"LONG\",\"entries\":" + entries
                + ",\"leverage\":10,\"stopLossPrice\":95000,\"playType\":\"PULLBACK\",\"signalsUsed\":\"support\",\"invalidationCondition\":\"support breaks\""
                + ",\"marketState\":\"RANGING\",\"marketView\":\"back and forth in a range\",\"offPlan\":\"none\"}");
        if (entries.equals("[]")) assertThat(result).contains("REJECTED");
        else assertThat(MAPPER.readTree(result).path("status").asString()).isEqualTo("ok");
    }

    /**
     * 真跑验收（默认跳过，只在服务器上跑，跑法见 AgyRunnerRealRunTest）：唤醒真正挂的那批工具的定义，加上真的系统提示词，
     * 真的 agy 收得下，模型看得到的工具一个不少。两门语言的定义长短差得多，各跑一遍
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
    void realAgySeesEveryWakeToolZh(@TempDir Path workspaces) throws Exception {
        realAgySeesEveryWakeTool(AgentLang.ZH, workspaces);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
    void realAgySeesEveryWakeToolEn(@TempDir Path workspaces) throws Exception {
        realAgySeesEveryWakeTool(AgentLang.EN, workspaces);
    }

    private void realAgySeesEveryWakeTool(AgentLang lang, Path workspaces) throws Exception {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        t.setAgyModel("gemini-4-hydrogen-low");
        LangScope.call(lang, () -> {
            String system = new TraderPromptAssembler(mock(AiTraderMapper.class)).assemble(t);
            List<ToolCallback> tools = runner.wakeTools(t, tradeTools, null);
            try (RealAgy agy = new RealAgy(workspaces)) {
                AgyRunner.Round round = agy.runner().open(new AgyRunner.Job(t.getUserId(), "t7/board", t.getAgyModel(), system, false, tools,
                        new ModelCallLimiter(TraderWakeupRunner.MAX_MODEL_CALLS, LLM.callLimitNotExecuted(), LLM.callLimitLastCall()),
                        AGY.builtinResult()), mock(AgyRunner.Trace.class), List::of);
                List<String> replies;
                AgyRunner.Tally tally;
                try {
                    replies = round.run("real wake tools", "This is a connectivity check, not a real wake-up: call no tool. "
                                    + "List every tool you can use whose name starts with mcp_wiib_, one name per line, nothing else.",
                            (reply, exhausted) -> Optional.empty(), System.currentTimeMillis() + 240_000, Duration.ofSeconds(30));
                } finally {
                    tally = round.close(Duration.ofSeconds(30));
                }
                LoggerFactory.getLogger(TraderToolI18nTest.class).info("[AgyRealRun] {} 唤醒工具 {} 个，系统提示词 {} 字，回复={} prompt={}",
                        lang.code(), tools.size(), system.length(), replies, tally.usage().promptTokens());
                assertThat(replies).singleElement().asString().contains(
                        tools.stream().map(cb -> "mcp_wiib_" + cb.getToolDefinition().name()).toList());
                assertThat(tally.usage().promptTokens()).isPositive();
            }
            return null;
        });
    }
}
