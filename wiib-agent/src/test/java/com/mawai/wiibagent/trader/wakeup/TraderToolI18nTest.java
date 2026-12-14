package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibcommon.config.BinanceProperties;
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
import com.mawai.wiibagent.llm.ModelCallLimiter;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.toolkit.CrossAssetToolkit;
import com.mawai.wiibagent.toolkit.DerivativesToolkit;
import com.mawai.wiibagent.toolkit.EconCalendarToolkit;
import com.mawai.wiibagent.toolkit.FundFlowToolkit;
import com.mawai.wiibagent.toolkit.IndicatorToolkit;
import com.mawai.wiibagent.toolkit.MarketToolkit;
import com.mawai.wiibagent.toolkit.NewsToolkit;
import com.mawai.wiibagent.toolkit.WhaleToolkit;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibcommon.dto.FuturesBracket;
import com.mawai.wiibquant.whale.WhaleQueryService;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderWatchMapper;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.prompt.EconCalendarAssembler;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.learning.DebriefToolkit;
import com.mawai.wiibagent.learning.ExperienceLedger;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.trade.AccountGate;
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

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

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
class TraderToolI18nTest {

    private final PromptCatalog prompts = new PromptCatalog();
    private final BinanceRestClient binance = mock(BinanceRestClient.class);
    private final DebriefToolkit debriefToolkit = new DebriefToolkit(mock(AiTraderDecisionMapper.class),
            mock(AiTraderPlanMapper.class), mock(SimTradeClient.class),
            new CaseFileBuilder(mock(KlineHistoryStore.class)), new CaseFileRenderer(prompts));
    private final AiTrader trader = new AiTrader();

    private final WakeSession runner = new WakeSession(
            new IndicatorToolkit(new KlineFetcher(binance, 60_000)),
            new MarketToolkit(mock(MarketDataService.class), mock(OrderFlowAggregator.class)),
            new DerivativesToolkit(mock(MarketDataService.class)),
            new WhaleToolkit(mock(WhaleQueryService.class)),
            new NewsToolkit(mock(NewsCache.class), mock(NewsFlashLocalizer.class)),
            new CrossAssetToolkit(mock(CrossAssetService.class)),
            new EconCalendarToolkit(mock(EconCalendarMapper.class)), new FundFlowToolkit(mock(FundFlowService.class)),
            new PriceReachToolkit(mock(PriceReach.class), mock(EntryContext.class)),
            debriefToolkit, new LocalizedToolCallbacks(prompts), prompts, new BoundedRuns(), mock(AgyRunner.class));

    /** 只做反射扫描的壳：工具方法一个都不会被调起来，依赖给 null 即可 */
    private final TradeTools tradeTools = new TradeTools(
            mock(SimTradeClient.class), 1L, Set.of("BTCUSDT"), Set.of("BTCUSDT"),
            sym -> BigDecimal.ONE,
            new TraderPlanStore(mock(AiTraderPlanMapper.class), prompts,
                    new TransactionTemplate(mock(PlatformTransactionManager.class)), mock(SimTradeClient.class)),
            new TraderWatchStore(mock(AiTraderWatchMapper.class), mock(ApplicationEventPublisher.class)),
            new TradeTools.WakeCtx(1L, 1, "1h", 0L, Long.MAX_VALUE, null, AgentLang.ZH, null), prompts, new MessageCatalog(),
            mock(EntryContext.class), _ -> true, new AccountGate(), mock(TraderShadowStore.class), Set::of);

    private Map<String, String> descriptions(AgentLang lang) {
        return runner.wakeTools(trader, lang, tradeTools, null).stream().collect(Collectors.toMap(
                cb -> cb.getToolDefinition().name(), cb -> cb.getToolDefinition().description()));
    }

    /** 框架按注解自动推导出来的那批工具名（toolsFromObject 走的就是它） */
    private Set<String> annotatedNames() {
        return Arrays.stream(ToolCallbacks.from(tradeTools,
                        new IndicatorToolkit(new KlineFetcher(binance, 60_000)),
                        new MarketToolkit(mock(MarketDataService.class), mock(OrderFlowAggregator.class)),
                        new DerivativesToolkit(mock(MarketDataService.class)),
                        new WhaleToolkit(mock(WhaleQueryService.class)),
                        new CrossAssetToolkit(mock(CrossAssetService.class)),
                        new EconCalendarToolkit(mock(EconCalendarMapper.class)),
                        new FundFlowToolkit(mock(FundFlowService.class)),
                        new PriceReachToolkit(mock(PriceReach.class), mock(EntryContext.class)),
                        new NewsToolkit(mock(NewsCache.class), mock(NewsFlashLocalizer.class))
                                .boundTo(AgentLang.EN),
                        debriefToolkit.tradeHistoryFor(trader, AgentLang.EN), debriefToolkit.dailyBriefsFor(trader)))
                .map(cb -> cb.getToolDefinition().name())
                .collect(Collectors.toSet());
    }

    @Test
    void 英文trader拿到的工具描述全文无中文() {
        Map<String, String> en = descriptions(AgentLang.EN);
        assertThat(en).isNotEmpty();
        en.forEach((name, description) -> {
            PromptI18nAssertions.assertNoCjk("英文工具名 " + name, name);
            PromptI18nAssertions.assertNoCjk("英文工具描述 " + name, description);
        });
    }

    /** 工具表由 LocalizedToolCallbacks 出之后，挂上去的工具一个不能多一个不能少 */
    @Test
    void 工具集与注解自动推导那份逐个对得上() {
        assertThat(descriptions(AgentLang.ZH).keySet()).isEqualTo(annotatedNames());
    }

    /** 查自己过去的单子挂 trade_history，读每日反思的简报挂 daily_briefs；复盘用的 round_detail 不挂 */
    @Test
    void 唤醒挂历史单子和简报不挂轮次详情() {
        assertThat(descriptions(AgentLang.ZH).keySet()).contains("trade_history", "daily_briefs").doesNotContain("round_detail");
    }

    /** 换描述不能把自动推导的 inputSchema 弄丢：参数没了模型就调不动工具 */
    @Test
    void 参数与schema照旧由注解推导() {
        ToolCallback open = runner.wakeTools(trader, AgentLang.EN, tradeTools, null).stream()
                .filter(cb -> "open_position".equals(cb.getToolDefinition().name()))
                .findFirst().orElseThrow();
        assertThat(open.getToolDefinition().inputSchema())
                .contains("symbol").contains("stopLossPrice").contains("invalidationCondition");
        var schema = MAPPER.readTree(open.getToolDefinition().inputSchema());
        // 行情判断和看法必填，目标依据只在设了止盈时要，交给护栏查
        assertThat(schema.path("required").toString()).contains("\"marketState\"", "\"marketView\"").doesNotContain("targetBasis");
        assertThat(schema.path("properties").path("entries").path("items").path("required").toString()).isEqualTo("[\"quantity\"]");
        assertThat(schema.path("properties").has("quantity")).isFalse();
        assertThat(schema.path("properties").has("orderType")).isFalse();
        var cancel = runner.wakeTools(trader, AgentLang.EN, tradeTools, null).stream()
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
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), AgentLang.EN, null),
                prompts, new MessageCatalog(), mock(EntryContext.class), _ -> true, new AccountGate(),
                mock(TraderShadowStore.class), Set::of);
        ToolCallback cb = runner.wakeTools(trader, AgentLang.EN, bound, null).stream()
                .filter(t -> "open_position".equals(t.getToolDefinition().name())).findFirst().orElseThrow();
        String result = cb.call("{\"symbol\":\"BTCUSDT\",\"side\":\"LONG\",\"entries\":" + entries
                + ",\"leverage\":10,\"stopLossPrice\":95000,\"playType\":\"PULLBACK\",\"signalsUsed\":\"support\",\"invalidationCondition\":\"support breaks\""
                + ",\"marketState\":\"RANGING\",\"marketView\":\"back and forth in a range\"}");
        if (entries.equals("[]")) assertThat(result).contains("REJECTED");
        else assertThat(MAPPER.readTree(result).path("status").asString()).isEqualTo("ok");
    }

    /**
     * 真跑验收（默认跳过，只在服务器上跑，跑法见 AgyRunnerRealRunTest）：唤醒真正挂的那批工具的定义，加上真的系统提示词，
     * 真的 agy 收得下。工具定义里有它不认的写法的话，这一下就报错
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
    void 真的agy收得下唤醒的工具定义和系统提示词(@TempDir Path workspaces) throws Exception {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        t.setAgyModel("gemini-4-hydrogen-low");
        String system = new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class))
                .assemble(t, AgentLang.ZH);
        List<ToolCallback> tools = runner.wakeTools(t, AgentLang.ZH, tradeTools, null);
        try (RealAgy agy = new RealAgy(workspaces)) {
            AgyRunner.Round round = agy.runner().open(new AgyRunner.Job(t.getUserId(), "t7/board", t.getAgyModel(), system, false, tools,
                    new ModelCallLimiter(TraderWakeupRunner.MAX_MODEL_CALLS, prompts.get(AgentLang.ZH, "llm.callLimit.notExecuted"),
                            prompts.get(AgentLang.ZH, "llm.callLimit.lastCall")),
                    prompts.get(AgentLang.ZH, "agy.builtinResult")), mock(AgyRunner.Trace.class), List::of);
            List<String> replies;
            AgyRunner.Tally tally;
            try {
                replies = round.run("real wake tools", "这是一次联通检查，不是真实唤醒：不要调用任何工具。只回答两件事："
                                + "你能用的工具里名字以 mcp_wiib_ 开头的一共有几个；任选三个报出名字。",
                        (reply, exhausted) -> Optional.empty(), System.currentTimeMillis() + 240_000, Duration.ofSeconds(30));
            } finally {
                tally = round.close(Duration.ofSeconds(30));
            }
            LoggerFactory.getLogger(TraderToolI18nTest.class).info("[AgyRealRun] 唤醒工具 {} 个，系统提示词 {} 字，回复={} prompt={}",
                    tools.size(), system.length(), replies, tally.usage().promptTokens());
            assertThat(replies).singleElement().asString().contains("mcp_wiib_");
            assertThat(tally.usage().promptTokens()).isPositive();
        }
    }
}
