package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.agy.AgyLaunch;
import com.mawai.wiibagent.agy.AgyRunner;
import com.mawai.wiibagent.agy.FakeAgy;
import com.mawai.wiibagent.agy.RealAgy;
import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.llm.SseChatModel;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.enums.AgentLang;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static com.mawai.wiibagent.agy.AgyWords.AGY;
import static com.mawai.wiibagent.i18n.Langs.speaks;
import static com.mawai.wiibagent.i18n.Langs.zh;
import static com.mawai.wiibagent.learning.ReviewWords.REVIEW;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReviewRunner 回路：解析【记忆更新】交给经验提醒落库（带这一批单子的交易日）/ 盖编号 / 全文写回 memory，
 * REVIEW 行公开正文是本期改动加全文 / 只写「本期无更新」算成功 / 一行解析不出记忆不动 /
 * 无素材跳过 / 失败只留 ERROR 行不计连败 / 提示词和输出落 trace_json。
 */
class ReviewRunnerTest {

    /** 2026-07-28 00:00 UTC，新加坡时间 07-28 08:00 */
    private static final long BOUNDARY = 1785110400000L + 86_400_000L;
    /** 窗口右端是 07-27 08:00（新加坡时间）：这一篇记在 07-27 */
    private static final LocalDate REVIEW_DAY = LocalDate.of(2026, 7, 27);

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
    }

    private final ReviewMaterialAssembler assembler = mock(ReviewMaterialAssembler.class);
    private final TraderModelFactory modelFactory = mock(TraderModelFactory.class);
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final TraderReminders reminders = mock(TraderReminders.class);
    private final UserLangResolver langResolver = speaks(AgentLang.ZH, 1L);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    private final TraderShadowStore shadowStore = mock(TraderShadowStore.class);

    /** 顶替 agy 进程：配了 agy 的 trader 那几条用例给它排脚本 */
    private final FakeAgy agy = new FakeAgy();
    private final ReviewRunner runner = runnerOn(agy.runner(new BoundedRuns()));

    /** 同一套依赖建一个 runner，只有 agy 是谁不一样：假的，或者真跑时真的 */
    private ReviewRunner runnerOn(AgyRunner agyRunner) {
        return new ReviewRunner(assembler, decisionMapper, langResolver, new ReviewOutputParser(), reminders,
                planStore, shadowStore,
                new DebriefToolkit(decisionMapper, planStore, mock(SimTradeClient.class),
                        new CaseFileBuilder(mock(KlineHistoryStore.class)), new CaseFileRenderer()),
                new LocalizedToolCallbacks(), new ReviewSession(modelFactory, new BoundedRuns(), agyRunner),
                new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }

    /** 整理完的全文 */
    private static final String RENDERED = "【经验提醒】从真做过的单子里整理出来的记忆。\n\n自己的毛病\n- 追晚了：要提前埋伏";

    {
        // insert 回填 id：改动要记上这次整理
        when(decisionMapper.insert(any(AiTraderDecision.class))).thenAnswer(inv -> {
            ((AiTraderDecision) inv.getArgument(0)).setId(900L);
            return 1;
        });
        when(reminders.apply(anyLong(), anyInt(), anyLong(), any(), any()))
                .thenReturn(List.of("- #3 追晚了：这一期还有"));
        when(reminders.writeMemory(any())).thenReturn(RENDERED);
    }

    private AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        return t;
    }

    /** 素材里最长的两块：默认很短；要测分段的用例在 stubMaterial 之前换成长的 */
    private String casesBlock = "【这一批单子】\n- [42] BTCUSDT SHORT …\n";
    private String watchBlock = "【盯盘布防】\n- 期间布防 0 条（—）；命中 0 条；整理记忆时仍在盯 0 条\n";

    private void stubMaterial() {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong())).thenReturn(true);
        when(assembler.assemble(any(), anyLong(), anyLong())).thenReturn(new ReviewMaterialAssembler.ReviewMaterial(
                casesBlock,
                "【影子单】\n[S7] 12-11 16:05 记 ｜ ZECUSDT SHORT …\n",
                "【看法对账】（代码按这次整理的窗口里的例行轮对的账）\n",
                "【本期行情】\n- BTCUSDT 81144 → 86579，低到高 8.1%\n",
                watchBlock,
                "【现在的记忆】（每条前面 # 后面是编号，记忆更新里用）\n自己的毛病（还在提醒的，每条都要判一次）：\n#3 追晚了 ｜ 要提前埋伏 ｜ 07-25 出现 ｜ 最近一次：—\n",
                List.of(101L), List.of(7L)));
    }

    private ChatModel modelReturning(String... texts) {
        ChatModel model = mock(ChatModel.class);
        // 会话带工具，options 得是能挂工具的那种
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        var stub = when(model.call(any(Prompt.class)));
        for (String text : texts) {
            stub = stub.thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage(text))),
                    ChatResponseMetadata.builder().usage(new DefaultUsage(1000, 400)).build()));
        }
        return model;
    }

    /** 记忆更新前面模型自己写的几句不落库；后面一行判定、一行新增 */
    private static final String OUTPUT = """
            先看了这一批：两笔都是跌了一大段之后才追空。
            【记忆更新】
            #3 还有 ｜ 07-27 BTCUSDT 做空，跌了一大段才追进去，反抽就被止损
            新增 行情经验 ｜ 下跌 ｜ 下跌行情里：等反抽到前面跌破的位置再空比较顺。不是下跌行情时，别把反抽当成空的机会。""";
    private static final List<TraderReminders.Op> OPS = List.of(
            new TraderReminders.Judge(3L, TraderReminders.Verdict.PRESENT, "07-27 BTCUSDT 做空，跌了一大段才追进去，反抽就被止损"),
            new TraderReminders.Add(AiTraderReminder.KIND_MARKET, TraderReminders.Regime.DOWN,
                    "下跌行情里：等反抽到前面跌破的位置再空比较顺。不是下跌行情时，别把反抽当成空的机会。"));

    private static String allText(Prompt p) {
        return p.getInstructions().stream().map(Message::getText).reduce("", String::concat);
    }

    /**
     * 认出来的改动按顺序交给经验提醒落库，日子是这一篇的新加坡日期；这一批单子和影子单盖上这篇的编号；
     * 全文写回 memory；REVIEW 行公开正文换成本期改动加全文，memory_after 存全文
     */
    @Test
    void successfulReviewAppliesOpsStampsAndWritesMemory() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        AiTraderDecision d = dec.getValue();
        assertThat(d.getKind()).isEqualTo(AiTraderDecision.KIND_REVIEW);
        assertThat(d.getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(d.getWakeTime()).isEqualTo(BOUNDARY);
        assertThat(d.getIntervalCode()).isEqualTo("1d");
        assertThat(d.getEquity()).isNull();
        assertThat(d.getError()).isNull();
        assertThat(d.getModelCalls()).isEqualTo(1);
        assertThat(d.getPromptTokens()).isEqualTo(1000L);
        // 过程轨迹落在这一行：系统提示、用户消息、模型原文
        JsonNode trace = MAPPER.readTree(d.getTraceJson());
        assertThat(trace.path("kind").asString()).isEqualTo(AiTraderDecision.KIND_REVIEW);
        assertThat(trace.path("prompt").path("system").asString()).isEqualTo(zh(REVIEW::system));
        assertThat(trace.path("prompt").path("instruction").asString()).contains("【这一批单子】").contains("【现在的记忆】");
        assertThat(trace.path("calls").get(0).path("text").asString()).isEqualTo(OUTPUT);
        assertThat(trace.path("end").path("status").asString()).isEqualTo(AiTraderDecision.STATUS_OK);

        verify(reminders).apply(7L, 1, 900L, REVIEW_DAY, OPS);
        verify(planStore).markReviewed(List.of(101L), 900L);
        verify(shadowStore).markReviewed(List.of(7L), 900L);
        verify(reminders).writeMemory(any());
        assertThat(d.getReasoning()).isEqualTo("【本期改动】\n- #3 追晚了：这一期还有\n\n" + RENDERED);
        assertThat(d.getMemoryAfter()).isEqualTo(RENDERED);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderDecision>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(decisionMapper).update(isNull(), up.capture());
        assertThat(up.getValue().getSqlSet()).contains("reasoning").contains("memory_after");
        verify(decisionMapper, never()).updateById(any(AiTraderDecision.class));
        verify(model, times(1)).call(any(Prompt.class));
    }

    @Test
    void promptCarriesInstructionsMaterialMemoryAndContract() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        AiTrader t = trader();
        t.setCustomPrompt("只做突破，不抄底。");

        runner.review(t, BOUNDARY);

        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        String all = allText(prompt.getValue());
        // 只做一件事：维护经验提醒；写法约束；输出契约
        assertThat(all).contains("只做一件事：整理你自己的记忆").contains("通俗易懂").contains("不挂战绩")
                .contains("【记忆更新】").contains("新增 毛病 ｜").contains("#〈编号〉 没碰到").contains("本期无更新");
        // 窗口行、委托人指令在素材前，素材六块都在，现在的记忆排在最后，输出语言收尾
        assertThat(all).contains("这次整理的窗口").contains("现在是 ");
        assertThat(all).contains("【委托人的交易指令】").contains("只做突破，不抄底。");
        assertThat(all.indexOf("只做突破，不抄底。")).isLessThan(all.indexOf("【这一批单子】"));
        assertThat(all).contains("【影子单】").contains("【看法对账】").contains("【本期行情】").contains("【盯盘布防】");
        assertThat(all.indexOf("【盯盘布防】")).isLessThan(all.indexOf("【现在的记忆】"));
        assertThat(all.stripTrailing()).endsWith("输出语言：中文。");
        // 按类别数胜负的统计不给
        assertThat(all).doesNotContain("【战绩表】").doesNotContain("论点战绩").doesNotContain("【尺子】");
    }

    /** 行情、布防的窗口整体晚 24 小时：右端是整理记忆的时刻往前 24 小时，左端接上一篇的右端；本局首篇从头 */
    @Test
    void windowEndsADayBeforeTheReviewAndStartsWhereTheLastOneEnded() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT, OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        long day = 86_400_000L;

        runner.review(trader(), BOUNDARY);
        verify(assembler).assemble(any(), eq(0L), eq(BOUNDARY - day));

        AiTraderDecision last = new AiTraderDecision();
        last.setWakeTime(BOUNDARY);
        when(assembler.lastReview(7L, 1)).thenReturn(last);
        runner.review(trader(), BOUNDARY + day);
        verify(assembler).hasNewMaterial(any(), eq(BOUNDARY));
        verify(assembler).assemble(any(), eq(BOUNDARY - day), eq(BOUNDARY));
    }

    /** 只写了「本期无更新」：算成功，照样盖编号、写全文；没有改动、也一条提醒都没有时，memory_after 存空串 */
    @Test
    void noUpdatesLineIsAnOkReviewWithNoOps() {
        stubMaterial();
        when(reminders.apply(anyLong(), anyInt(), anyLong(), any(), any())).thenReturn(List.of());
        when(reminders.writeMemory(any())).thenReturn(null);
        ChatModel model = modelReturning("这一批没看出新东西。\n【记忆更新】\n本期无更新");
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        verify(reminders).apply(7L, 1, 900L, REVIEW_DAY, List.of());
        verify(planStore).markReviewed(List.of(101L), 900L);
        assertThat(dec.getValue().getReasoning()).isEqualTo("【本期改动】\n本期没有改动。\n\n现在没有任何经验提醒。");
        assertThat(dec.getValue().getMemoryAfter()).isEmpty();
    }

    /** 一行都认不出、也没写「本期无更新」：记成 ERROR，模型原文照存，记忆不动，这一批不盖编号、下次还在 */
    @Test
    void noParsableOpsWritesErrorRowAndLeavesMemoryAlone() {
        stubMaterial();
        ChatModel model = modelReturning("【记忆更新】\n写了一段散文，没有一行是格式里的");
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getReasoning()).contains("散文");
        assertThat(dec.getValue().getError()).isEqualTo(zh(REVIEW::errorNoOps));
        assertThat(dec.getValue().getMemoryAfter()).isNull();
        verify(reminders, never()).apply(anyLong(), anyInt(), anyLong(), any(), any());
        verify(planStore, never()).markReviewed(any(), anyLong());
        verify(shadowStore, never()).markReviewed(any(), anyLong());
        verify(reminders, never()).writeMemory(any());
    }

    /** 没素材：不调模型、不落行，只看这一天有没有毛病过期 */
    @Test
    void noMaterialSkipsWithoutModelCallOrRowButStillExpires() {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong())).thenReturn(false);
        AiTrader t = trader();

        runner.review(t, BOUNDARY);

        verify(modelFactory, never()).modelFor(any());
        verify(decisionMapper, never()).insert(any(AiTraderDecision.class));
        verify(reminders).expire(t, REVIEW_DAY);
    }

    /** 暂停的、关着记忆开关的：只看过期，全文可能要重写，用委托人那门语言 */
    @Test
    void expireOnlyRunsInTheOwnersLanguage() {
        AiTrader t = trader();
        AtomicReference<AgentLang> lang = new AtomicReference<>();
        doAnswer(_ -> lang.getAndSet(LangScope.current())).when(reminders).expire(t, REVIEW_DAY);

        runner.expireOnly(t, BOUNDARY);

        assertThat(lang).hasValue(AgentLang.ZH);
    }

    /** 手动点的那一刻不在 08:00 上，记的也是窗口右端那一刻的新加坡日期；右端正好是 0 点算前一天 */
    @Test
    void dayIsTheSingaporeDateOfTheWindowEnd() {
        long hour = 3_600_000L;
        // 07-28 15:00 点的：窗口右端 07-27 15:00
        assertThat(ReviewRunner.day(BOUNDARY + 7 * hour)).isEqualTo(REVIEW_DAY);
        // 07-29 00:00 点的：窗口右端 07-28 00:00
        assertThat(ReviewRunner.day(BOUNDARY + 16 * hour)).isEqualTo(REVIEW_DAY);
        assertThat(ReviewRunner.day(BOUNDARY + 16 * hour + 1)).isEqualTo(REVIEW_DAY.plusDays(1));
    }

    /** 落改动时库出错：这一批不盖编号、全文不写，补一行 ERROR */
    @Test
    void failureWhileApplyingLeavesAnErrorRowAndNoStamp() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        when(reminders.apply(anyLong(), anyInt(), anyLong(), any(), any())).thenThrow(new IllegalStateException("库出错"));

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper, times(2)).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        verify(planStore, never()).markReviewed(any(), anyLong());
        verify(reminders, never()).writeMemory(any());
    }

    @Test
    void failureWritesErrorRowWithoutTouchingMemory() {
        stubMaterial();
        when(modelFactory.modelFor(any())).thenThrow(new SseChatModel.UpstreamRejected(401, "上游401"));

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        // 公开行只存归类文案，上游原文不落库
        assertThat(dec.getValue().getError()).contains("API key").doesNotContain("上游401");
        verify(reminders, never()).writeMemory(any());
        verify(reminders, never()).apply(anyLong(), anyInt(), anyLong(), any(), any());
    }

    @Test
    void emptyOutputWritesErrorRow() {
        stubMaterial();
        ChatModel empty = modelReturning("");
        when(modelFactory.modelFor(any())).thenReturn(empty);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getError()).contains("输出为空");
    }

    @Test
    void timeoutWritesErrorRow() {
        stubMaterial();
        ChatModel slow = mock(ChatModel.class);
        when(slow.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        when(slow.call(any(Prompt.class))).thenAnswer(inv -> {
            Thread.sleep(3_000);
            return new ChatResponse(List.of(new Generation(new AssistantMessage("迟到的整理记忆"))));
        });
        when(modelFactory.modelFor(any())).thenReturn(slow);
        runner.timeoutSeconds = 1;

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getError()).contains("超时");
        // 超时的那行也留着当时的提示词，没有输出
        JsonNode trace = MAPPER.readTree(dec.getValue().getTraceJson());
        assertThat(trace.path("prompt").path("instruction").asString()).contains("【这一批单子】");
        assertThat(trace.path("calls").size()).isZero();
        verify(reminders, never()).writeMemory(any());
    }

    // ==================== 配了 agy 的 trader：这一次调用由 agy 跑 ====================

    private AiTrader agyTrader(String model) {
        AiTrader t = trader();
        t.setAgyModel(model);
        return t;
    }

    /** 不建 BYOK 模型；系统提示词后面接一句工具名的交代，经 MCP 只给 round_detail 一个工具，agy 自带的工具一个不给；产出照旧解析落库，行上有用量和轨迹 */
    @Test
    void agy跑的整理记忆_只带查过去某一轮的工具_产出照旧解析落库() {
        stubMaterial();
        agy.turn(t -> t.reply(OUTPUT));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        verify(modelFactory, never()).modelFor(any());
        AgyLaunch launch = agy.launch();
        String system = zh(() -> REVIEW.system() + "\n\n" + AGY.toolNote());
        assertThat(launch.model()).isEqualTo("gemini-4-neon-high");
        assertThat(launch.workspace().toString().replace('\\', '/')).endsWith("t7/review");
        assertThat(launch.systemPrompt()).isEqualTo(system);
        assertThat(launch.run().toolDefinitions()).extracting(ToolDefinition::name).containsExactly("round_detail");
        assertThat(launch.builtinTools()).isEmpty();
        assertThat(agy.stdin()).singleElement().asString().contains("【这一批单子】").contains("【影子单】").contains("【现在的记忆】");
        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        AiTraderDecision d = dec.getValue();
        assertThat(d.getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(d.getModelCalls()).isEqualTo(1);
        assertThat(d.getPromptTokens()).isEqualTo(FakeAgy.INPUT_TOKENS + FakeAgy.CACHE_READ_TOKENS);
        JsonNode trace = MAPPER.readTree(d.getTraceJson());
        assertThat(trace.path("prompt").path("system").asString()).isEqualTo(system);
        assertThat(trace.path("calls").get(0).path("text").asString()).isEqualTo(OUTPUT);
        verify(reminders).apply(7L, 1, 900L, REVIEW_DAY, OPS);
        verify(planStore).markReviewed(List.of(101L), 900L);
        verify(reminders).writeMemory(any());
    }

    /**
     * 素材一条消息装不下（一条上限 16 万字节）：只在整块之间分，分两条先后发；
     * 前一条末尾交代后面还有，它答一句"收到"再发下一条，最后一条发完才开始写
     */
    @Test
    void agy跑的整理记忆_素材太长按整块分几条发() {
        // 两块各 9 万字节上下，合起来一条装不下
        casesBlock = "【这一批单子】\n" + "单".repeat(30_000) + "\n";
        watchBlock = "【盯盘布防】\n" + "盯".repeat(30_000) + "\n";
        stubMaterial();
        agy.turn(t -> t.reply("收到"));
        agy.turn(t -> t.reply(OUTPUT));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        String more = "\n" + zh(() -> AGY.moreToCome(2, 1));
        assertThat(agy.stdin()).hasSize(2);
        assertThat(agy.stdin().get(0)).contains("【委托人的交易指令】").contains(casesBlock)
                .endsWith("【本期行情】\n- BTCUSDT 81144 → 86579，低到高 8.1%\n\n" + more);
        assertThat(agy.stdin().get(1)).startsWith(watchBlock).contains("【现在的记忆】").endsWith("输出语言：中文。");
        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        verify(reminders).apply(7L, 1, 900L, REVIEW_DAY, OPS);
    }

    /** agy 没跑成：ERROR 行写它那边的原因，记忆不动，这一批下次还在 */
    @Test
    void agy没跑成_ERROR行带它给的原因_记忆不动() {
        stubMaterial();
        agy.stderr("Authentication required. Please visit the URL to log in:").turn(t -> t.fail("authentication failed or timed out"));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getError()).isEqualTo(zh(AGY::errorLogin));
        verify(reminders, never()).apply(anyLong(), anyInt(), anyLong(), any(), any());
        verify(planStore, never()).markReviewed(any(), anyLong());
    }

    /**
     * 真跑验收（默认跳过，只在服务器上跑，跑法见 AgyRunnerRealRunTest）：真的 agy 带着整理记忆的系统提示词，喂一份手写的小素材，
     * 写一篇。【记忆更新】认得出来、落了改动。写得好不好不在这里看
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
    void 真的agy写一篇整理记忆(@TempDir Path workspaces) throws Exception {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong())).thenReturn(true);
        when(assembler.assemble(any(), anyLong(), anyLong())).thenReturn(new ReviewMaterialAssembler.ReviewMaterial(
                """
                        【这一批单子】
                        - [42] BTCUSDT LONG 12-01 13:10 → 12-01 14:00（持有 50分钟）｜ 入场 100000 止损 99000 目标 103000 出场 99000，止损带走 ｜ 净 -10.4，资金费 0
                          计划：PULLBACK ｜ 论点 1h 上行回踩 20 均线 ｜ 失效 跌破 99000 ｜ 开仓时判断行情 单边，看法 回踩就接 ｜ 目标依据 前高 ｜ 修订 —
                        - [43] BTCUSDT LONG 12-02 09:20 → 12-02 10:05（持有 45分钟）｜ 入场 101500 止损 100600 目标 103500 出场 100600，止损带走 ｜ 净 -10.4，资金费 0
                          计划：PULLBACK ｜ 论点 1h 上行回踩 20 均线 ｜ 失效 跌破 100600 ｜ 开仓时判断行情 单边，看法 回踩就接 ｜ 目标依据 前高 ｜ 修订 —
                        """,
                "【影子单】\n这一期没有影子单\n",
                "",
                "【本期行情】\n- BTCUSDT 99800 → 102900，低到高 4.3%\n",
                "【盯盘布防】\n- 期间布防 0 条（—）；命中 0 条；整理记忆时仍在盯 0 条\n",
                "【现在的记忆】（每条前面 # 后面是编号，记忆更新里用）\n（还没有任何记忆，这一期只能新增）\n",
                List.of(101L, 102L), List.of()));
        try (RealAgy real = new RealAgy(workspaces)) {
            runnerOn(real.runner()).review(agyTrader("gemini-4-hydrogen-low"), BOUNDARY);

            ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
            verify(decisionMapper).insert(dec.capture());
            AiTraderDecision d = dec.getValue();
            LoggerFactory.getLogger(ReviewRunnerTest.class).info(
                    "[AgyRealRun] 整理记忆 status={} error={} 模型调用={} prompt={} completion={}\n{}",
                    d.getStatus(), d.getError(), d.getModelCalls(), d.getPromptTokens(), d.getCompletionTokens(), d.getTraceJson());
            assertThat(d.getError()).isNull();
            assertThat(d.getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
            assertThat(d.getModelCalls()).isPositive();
        }
    }
}
