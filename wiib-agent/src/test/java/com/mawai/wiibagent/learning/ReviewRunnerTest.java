package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.agy.AgyLaunch;
import com.mawai.wiibagent.agy.AgyRunner;
import com.mawai.wiibagent.agy.FakeAgy;
import com.mawai.wiibagent.agy.RealAgy;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.llm.SseChatModel;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderExperience;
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
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_UNDER;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ReviewRunner 回路：解析落账 / 代码结账 / 账本渲染写回 memory / 只写「本期无更新」算成功 / 一行解析不出账本不动 /
 * 无素材跳过 / 失败只留 ERROR 行不计连败 / 结账结果追加在正文末尾 / 提示词和输出落 trace_json。
 */
class ReviewRunnerTest {

    private static final long BOUNDARY = 1785110400000L + 86_400_000L;
    /** 本期一笔单子：仓位 42 */
    private static final Map<Long, ExperienceLedger.PeriodTrade> TRADES = Map.of(
            42L, new ExperienceLedger.PeriodTrade(new BigDecimal("-300.00"), LocalDate.of(2026, 7, 27), null, null));

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
    }

    private final PromptCatalog prompts = new PromptCatalog();
    private final ReviewMaterialAssembler assembler = mock(ReviewMaterialAssembler.class);
    private final TraderModelFactory modelFactory = mock(TraderModelFactory.class);
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final ExperienceLedger ledger = mock(ExperienceLedger.class);
    private final UserLangResolver langResolver = mock(UserLangResolver.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    private final TraderShadowStore shadowStore = mock(TraderShadowStore.class);

    /** 顶替 agy 进程：配了 agy 的 trader 那几条用例给它排脚本 */
    private final FakeAgy agy = new FakeAgy();
    private final ReviewRunner runner = runnerOn(agy.runner(new BoundedRuns()));

    /** 同一套依赖建一个 runner，只有 agy 是谁不一样：假的，或者真跑时真的 */
    private ReviewRunner runnerOn(AgyRunner agyRunner) {
        return new ReviewRunner(assembler, decisionMapper, prompts, langResolver, ledger,
                new ExperienceOpParser(prompts), planStore, shadowStore,
                new DebriefToolkit(decisionMapper, mock(AiTraderPlanMapper.class), mock(SimTradeClient.class),
                        new CaseFileBuilder(mock(KlineHistoryStore.class)), new CaseFileRenderer(prompts)),
                new LocalizedToolCallbacks(prompts), new ReviewSession(modelFactory, prompts, new BoundedRuns(), agyRunner));
    }

    /** 单笔复盘写的归类：42 号在 #1 名下 */
    private static final List<ExperienceLedger.Classify> CLASSIFIES = List.of(
            new ExperienceLedger.Classify(1L, List.of(new ExperienceLedger.Mark(MARK_UNDER, 42L))));
    /** 现役条目：#1 规律；#9 假设，比 42 号的单笔复盘新 */
    private static final List<AiTraderExperience> ACTIVE = List.of(
            active(1L, AiTraderExperience.KIND_RULE), active(9L, AiTraderExperience.KIND_HYPOTHESIS));

    {
        when(langResolver.of(anyLong())).thenReturn(AgentLang.ZH);
        // insert 回填 id：名下单子要挂在这篇复盘上
        when(decisionMapper.insert(any(AiTraderDecision.class))).thenAnswer(inv -> {
            ((AiTraderDecision) inv.getArgument(0)).setId(900L);
            return 1;
        });
        when(ledger.apply(anyLong(), anyInt(), any(), any(), any(), any()))
                .thenReturn(new ExperienceLedger.Applied(2, 0));
        when(ledger.writeMemory(any(), any())).thenReturn("【经验账本】\n#1 规律·执行型 ｜ 止损不小于 1 个 1h ATR");
    }

    private AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        t.setMemory("【经验账本】\n#1 规律·执行型 ｜ 止损不小于 1 个 1h ATR");
        return t;
    }

    private void stubMaterial() {
        stubMaterial(TRADES, Map.of());
    }

    private void stubMaterial(Map<Long, ExperienceLedger.PeriodTrade> trades) {
        stubMaterial(trades, Map.of());
    }

    /** trades：本批单子；有单子时带上单笔复盘写的归类和计划行 id，没有时都是空的。gaps：要这篇补归类的（单子 → 条目） */
    private void stubMaterial(Map<Long, ExperienceLedger.PeriodTrade> trades, Map<Long, Set<Long>> gaps) {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong(), anyLong())).thenReturn(true);
        when(assembler.assemble(any(), anyLong(), anyLong(), any())).thenReturn(
                new ReviewMaterialAssembler.ReviewMaterial(
                        "【战绩表】起始权益 10000.00 → 期末权益 9800.00，期间收益率 -2.00%\n",
                        "————— 本局论点战绩 —————\nPULLBACK：6笔 4胜2负 盈亏合计+7946 USDT\n",
                        "【尺子】（代码按本局配上计划的已平仓位 6 笔量的）\n",
                        "【看法对账】（代码按复盘窗口里写下的看法 3 条对的账）\n",
                        casesBlock,
                        "【影子单】\n[S7] 12-11 16:05 记 ｜ ZECUSDT SHORT …\n",
                        "【本期行情】\n- BTCUSDT 81144 → 86579，低到高 8.1%\n",
                        watchBlock,
                        "【经验账本】（现役 1 条）\n#1 规律 风险限制 执行型 PULLBACK ｜ 止损不小于 1 个 1h ATR ｜ 名下 5 笔 ｜ 证据 x\n",
                        trades, trades.isEmpty() ? Map.of() : Map.of(42L, CLASSIFIES), gaps, ACTIVE,
                        trades.isEmpty() ? List.of() : List.of(101L),
                        grid, shadowIds));
    }

    /** 这一期有影子单时的四格表那一行 */
    private static final String GRID = "做了赚的 0 笔 ｜ 做了亏的 1 笔 ｜ 没做、要是做了是赚的 0 张 ｜ 没做、要是做了是亏的 1 张，合计 -1.02R";
    /** 素材里这一期的影子单：默认没有；要有的用例在 stubMaterial 之前设 */
    private String grid = "";
    private List<Long> shadowIds = List.of();
    /** 素材里最长的两块：默认很短；要测分段的用例在 stubMaterial 之前换成长的 */
    private String casesBlock = "【本批单子】\nPULLBACK（2 笔，1 胜，净 -300）\n- [42] BTCUSDT LONG …\n";
    private String watchBlock = "【盯盘布防】\n- 期间布防 0 条（—）；命中 0 条；复盘时仍在盯 0 条\n";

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

    /** 输出里那行编号归类是模型多写的：不认，#9 也不是素材里合并出来的那条 */
    private static final String OUTPUT = """
            【本期复盘】
            战绩：起始权益 10000.00 → 期末权益 9800.00，期间收益率 -2.00%
            分组：回踩 1h EMA20 进场 ｜ 42
            分析：赢的那笔是限价等回踩，亏的那笔是市价追
            错过：本期没有留下记录的错过
            【简报】
            这两天只开了一笔 BTC 多单，市价追进去被止损打掉。
            【经验更新】
            #9 名下 42 ｜ 止损放在 1.2 个 ATR
            新增 PULLBACK 入场条件 机会型 ｜ 回踩 1h EMA20 不破 → 挂限价多 ｜ ETH 09:32、SOL 23:33""";

    private static String allText(Prompt p) {
        return p.getInstructions().stream().map(Message::getText).reduce("", String::concat);
    }

    /**
     * 预计进哪一篇统一复盘：平仓满 24 小时后的第一个日线边界；单笔复盘做得更晚就从它那一刻往后找；
     * 找到的边界已经过了，就是现在之后的第一个
     */
    @Test
    void dueBoundaryIsTheFirstDailyBoundaryAfterLagDebriefAndNow() {
        long day = 86_400_000L;
        long close = 10 * day + 3_600_000L;

        assertThat(ReviewRunner.dueBoundary(close, close + 600_000L, close + 600_000L)).isEqualTo(12 * day);
        assertThat(ReviewRunner.dueBoundary(close, 12 * day + 1, 12 * day + 1)).isEqualTo(13 * day);
        assertThat(ReviewRunner.dueBoundary(close, close + 600_000L, 14 * day + 1)).isEqualTo(15 * day);
    }

    @Test
    void successfulReviewAppliesOpsSettlesAndWritesMemory() {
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
        // 正文 + 更新表整篇存进 REVIEW 行，公开上时间线
        assertThat(d.getReasoning()).contains("分析：").contains("新增 PULLBACK");
        // 简报另存一列：【简报】到【经验更新】之间那一段
        assertThat(d.getBrief()).isEqualTo("这两天只开了一笔 BTC 多单，市价追进去被止损打掉。");
        assertThat(d.getEquity()).isNull();
        assertThat(d.getError()).isNull();
        assertThat(d.getModelCalls()).isEqualTo(1);
        assertThat(d.getPromptTokens()).isEqualTo(1000L);
        // 过程轨迹落在这一行：系统提示、用户消息、模型输出
        JsonNode trace = MAPPER.readTree(d.getTraceJson());
        assertThat(trace.path("kind").asString()).isEqualTo(AiTraderDecision.KIND_REVIEW);
        assertThat(trace.path("prompt").path("system").asString()).isEqualTo(prompts.get(AgentLang.ZH, "reviewer.system"));
        assertThat(trace.path("prompt").path("instruction").asString()).contains("【本批单子】").contains("【盯盘布防】");
        assertThat(trace.path("calls").size()).isEqualTo(1);
        assertThat(trace.path("calls").get(0).path("text").asString()).isEqualTo(OUTPUT);
        assertThat(trace.path("end").path("status").asString()).isEqualTo(AiTraderDecision.STATUS_OK);

        // 落账的是：单笔复盘合并出来的归类在前，本篇的新增在后；输出里那行 #9 归类不认
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExperienceLedger.Op>> ops = ArgumentCaptor.forClass((Class) List.class);
        verify(ledger).apply(eq(7L), eq(1), eq(900L), ops.capture(), eq(AgentLang.ZH), eq(TRADES));
        assertThat(ops.getValue()).hasSize(2);
        assertThat(ops.getValue().getFirst()).isEqualTo(CLASSIFIES.getFirst());
        assertThat(ops.getValue().getLast()).isInstanceOf(ExperienceLedger.Add.class);
        // 落账后给本批单子盖上这篇复盘的编号，再按这篇复盘结账
        verify(planStore).markReviewed(List.of(101L), 900L);
        verify(ledger).settle(7L, 1, 900L, true, AgentLang.ZH);

        // 账本自己把渲染文本写回 ai_trader.memory；复盘行的快照按列写 memory_after
        assertThat(d.getMemoryAfter()).startsWith("【经验账本】");
        verify(ledger).writeMemory(any(), eq(AgentLang.ZH));
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderDecision>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(decisionMapper).update(isNull(), up.capture());
        assertThat(up.getValue().getSqlSet()).contains("memory_after");
        assertThat(up.getValue().getParamNameValuePairs()).containsValue("【经验账本】\n#1 规律·执行型 ｜ 止损不小于 1 个 1h ATR");
        verify(decisionMapper, never()).updateById(any(AiTraderDecision.class));
        verify(model, times(1)).call(any(Prompt.class));
    }

    /**
     * 某笔做单笔复盘之后账本才新增的条目：这篇给它补的编号归类行认，和单笔复盘写的一起合成每条一行落账；
     * 名单外的编号归类行照旧不认。只写了补归类行也算认出了东西，不记 ERROR
     */
    @Test
    void sortingRowsForEntriesNewerThanTheDebriefAreKept() {
        stubMaterial(TRADES, Map.of(42L, Set.of(9L)));
        ChatModel model = modelReturning("""
                【本期复盘】
                战绩：起始权益 10000.00 → 期末权益 9800.00，期间收益率 -2.00%
                【经验更新】
                #9 名下 42 ｜ 回踩没破 EMA20 才进
                #1 引用不符 42 ｜ 不在补归类的名单里""");
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ExperienceLedger.Op>> ops = ArgumentCaptor.forClass((Class) List.class);
        verify(ledger).apply(eq(7L), eq(1), eq(900L), ops.capture(), eq(AgentLang.ZH), eq(TRADES));
        assertThat(ops.getValue()).containsExactly(CLASSIFIES.getFirst(),
                new ExperienceLedger.Classify(9L, List.of(new ExperienceLedger.Mark(MARK_UNDER, 42L))));
    }

    /** 这一期有影子单：落账后给它们记上这篇的编号；四格表和转正、降级、退役、按影子单退回追加在复盘正文末尾，一行一条 */
    @Test
    void settledChangesAreListedAtTheEndOfTheReviewText() {
        grid = GRID;
        shadowIds = List.of(7L);
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        ExperienceLedger.Tally tally = new ExperienceLedger.Tally(6, 4, 2, new BigDecimal("40.00"), 4,
                5, new BigDecimal("31.00"), 3, 0, 0, 0, BigDecimal.ZERO, 0, 0, BigDecimal.ZERO, 0, 0);
        when(ledger.settle(anyLong(), anyInt(), anyLong(), anyBoolean(), any())).thenReturn(List.of(
                new ExperienceLedger.Change(ExperienceLedger.ChangeKind.PROMOTED, "#5", "破位后挂限价等反抽", tally, null),
                new ExperienceLedger.Change(ExperienceLedger.ChangeKind.RETIRED, "类6", "量比大于 2 才追", tally, null)));
        // 按影子单退回的排在后面
        when(ledger.settleShadows(anyLong(), anyInt(), anyLong(), any())).thenReturn(List.of(
                new ExperienceLedger.Change(ExperienceLedger.ChangeKind.RETURNED, "#8", "震荡里不追空", tally,
                        new ExperienceLedger.Blocked(6, new BigDecimal("3.20"), 4))));

        runner.review(trader(), BOUNDARY);

        // 这一期的影子单记上了这篇的编号
        verify(shadowStore).markReviewed(List.of(7L), 900L);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderDecision>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        // 先是账本快照那次，追加段排在最后
        verify(decisionMapper, times(2)).update(isNull(), up.capture());
        assertThat(up.getAllValues().getFirst().getSqlSet()).contains("memory_after");
        assertThat(up.getAllValues().getLast().getSqlSet()).contains("reasoning");
        assertThat(up.getAllValues().getLast().getParamNameValuePairs().values()).anySatisfy(v -> assertThat(v.toString())
                .contains("分析：")
                .endsWith("【四格表】代码算的：\n" + GRID + """


                        【代码记账】下面这些是代码按名下单子的账做的：
                        - #5 转为规律（当前段名下 5 笔，3 个平仓日，合计 +31.00）：破位后挂限价等反抽
                        - 类6 退役（连续 10 篇复盘名下没有新单子）：量比大于 2 才追
                        - #8 退回假设（转正以来拦下影子单 6 张，来自 4 个日子，要是都做了合计 +3.20R）：震荡里不追空"""));
    }

    @Test
    void promptCarriesInstructionsMaterialLedgerAndContract() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        AiTrader t = trader();
        t.setCustomPrompt("只做突破，不抄底。");

        runner.review(t, BOUNDARY);

        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        String all = allText(prompt.getValue());
        // 身份：跨单子，不逐笔重做
        assertThat(all).contains("写给明天").contains("你不再逐笔分析").contains("自己给本批单子分组").contains("不要逐笔重做");
        // 分组由模型自己定：按开仓前看得到的共同点分、不按事后赚亏分，附一段写法示意
        assertThat(all).contains("不按事后赚亏分").contains("分组：顺着 4h 方向，在 1h 回踩均线时挂限价进场 ｜ 1201、1207");
        // 事实纪律：数字只许引用、不复述指令、不继承旧教训；归类只补单笔复盘之后才新增的条目；新增只收三个格子
        assertThat(all).contains("只许原样复述")
                .contains("主人指令里的规定不能当假设写进账本").contains("上期的教训不许重抄")
                .contains("除此之外不写编号归类行，写了也不算数")
                .contains("由你决定要不要立成执行缺口")
                .contains("新增的格子只有入场条件、风险限制、执行缺口三种").contains("已经转正的限制型不算在内")
                .contains("但要等之后的复盘又有新单子记进它名下才会转正");
        assertThat(prompts.get(AgentLang.EN, "reviewer.system"))
                .contains("Write no other #<id> sorting rows")
                .contains("it is only promoted once a later review puts new trades under it")
                .contains("not by whether they won or lost afterwards");
        // 输出契约：编号归类行只有补归类那一种
        assertThat(all).contains("【本期复盘】").contains("【经验更新】")
                .contains("分组：<一句话写清这几笔开仓前共同的情形或做法> ｜ <仓位编号，顿号隔开>").contains("分析：…")
                .contains("新增 <单子类型代码或 通用>").contains("#<编号> <名下|守|破> <仓位编号>");
        // 窗口行、五块素材、主人指令在场，指令排在素材前
        assertThat(all).contains("复盘窗口").contains("现在是 ");
        assertThat(all).contains("【战绩表】").contains("本局论点战绩").contains("【看法对账】").contains("【本批单子】")
                .contains("【本期行情】").contains("#1 规律 风险限制");
        assertThat(all).contains("【主人的交易指令】").contains("只做突破，不抄底。");
        assertThat(all.indexOf("只做突破，不抄底。")).isLessThan(all.indexOf("【战绩表】"));
        assertThat(all.stripTrailing()).endsWith("输出语言：中文。");
    }

    /** 行情、布防的窗口整体晚 24 小时：右端是复盘时刻往前 24 小时，左端接上一篇的右端；本局首篇从头 */
    @Test
    void windowEndsADayBeforeTheReviewAndStartsWhereTheLastOneEnded() {
        stubMaterial();
        ChatModel model = modelReturning(OUTPUT);
        when(modelFactory.modelFor(any())).thenReturn(model);
        long day = 86_400_000L;

        runner.review(trader(), BOUNDARY);
        verify(assembler).assemble(any(), eq(0L), eq(BOUNDARY - day), eq(AgentLang.ZH));

        AiTraderDecision last = new AiTraderDecision();
        last.setWakeTime(BOUNDARY);
        when(assembler.lastReview(7L, 1)).thenReturn(last);
        runner.review(trader(), BOUNDARY + day);
        verify(assembler).hasNewMaterial(any(), eq(BOUNDARY - day), eq(BOUNDARY));
        verify(assembler).assemble(any(), eq(BOUNDARY - day), eq(BOUNDARY), eq(AgentLang.ZH));
    }

    /**
     * 本批一笔单子都没有（只有开仓动作），只写了「本期无更新」：算成功（素材窗口往前推），正文照存，
     * 落账那步没有操作、没有单子要盖编号；结账时告诉账本本批没有单子，照常渲染记忆
     */
    @Test
    void noUpdatesLineIsAnOkReviewWithNoOps() {
        stubMaterial(Map.of());
        ChatModel model = modelReturning("【本期复盘】\n战绩：……\n下次改什么 / 可复制条件：无\n【经验更新】\n本期无更新");
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(dec.getValue().getError()).isNull();
        assertThat(dec.getValue().getReasoning()).contains("可复制条件：无").endsWith("本期无更新");
        verify(ledger).apply(eq(7L), eq(1), eq(900L), eq(List.of()), eq(AgentLang.ZH), eq(Map.of()));
        verify(planStore).markReviewed(List.of(), 900L);
        verify(ledger).settle(7L, 1, 900L, false, AgentLang.ZH);
        verify(ledger).writeMemory(any(), eq(AgentLang.ZH));
        assertThat(dec.getValue().getMemoryAfter()).startsWith("【经验账本】");
    }

    /**
     * 一行都认不出、也没写「本期无更新」：记成 ERROR（素材窗口不往前推），正文照存，账本不动，
     * 本批单子不盖编号、下次还在。只写了编号归类行也是这样：那种行不认
     */
    @Test
    void noParsableOpsWritesErrorRowWithBodyAndLeavesLedgerAlone() {
        stubMaterial();
        ChatModel model = modelReturning("【本期复盘】\n战绩：……\n【经验更新】\n写了一段散文，没有一行是表里的\n#1 名下 42");
        when(modelFactory.modelFor(any())).thenReturn(model);

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getReasoning()).contains("散文");
        assertThat(dec.getValue().getError()).contains("账本未更新");
        assertThat(dec.getValue().getMemoryAfter()).isNull();
        verify(ledger, never()).apply(anyLong(), anyInt(), any(), any(), any(), any());
        verify(planStore, never()).markReviewed(any(), anyLong());
        verify(ledger, never()).settle(anyLong(), anyInt(), anyLong(), anyBoolean(), any());
        verify(ledger, never()).writeMemory(any(), any());
    }

    @Test
    void noMaterialSkipsWithoutModelCallOrRow() {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong(), anyLong())).thenReturn(false);

        runner.review(trader(), BOUNDARY);

        verify(modelFactory, never()).modelFor(any());
        verify(decisionMapper, never()).insert(any(AiTraderDecision.class));
    }

    @Test
    void failureWritesErrorRowWithoutMemoryOrFailureCount() {
        stubMaterial();
        when(modelFactory.modelFor(any())).thenThrow(new SseChatModel.UpstreamRejected(401, "上游401"));

        runner.review(trader(), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        // 公开行只存归类文案，上游原文不落库
        assertThat(dec.getValue().getError()).contains("API key").doesNotContain("上游401");
        verify(ledger, never()).writeMemory(any(), any());
        verify(ledger, never()).apply(anyLong(), anyInt(), any(), any(), any(), any());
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
            return new ChatResponse(List.of(new Generation(new AssistantMessage("迟到的复盘"))));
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
        assertThat(trace.path("prompt").path("instruction").asString()).contains("【本批单子】");
        assertThat(trace.path("calls").size()).isZero();
        verify(ledger, never()).writeMemory(any(), any());
    }

    // ==================== 配了 agy 的 trader：这一次调用由 agy 跑 ====================

    private AiTrader agyTrader(String model) {
        AiTrader t = trader();
        t.setAgyModel(model);
        return t;
    }

    /** 不建 BYOK 模型；系统提示词后面接一句工具名的交代，经 MCP 只给 round_detail 一个工具，agy 自带的工具一个不给；产出照旧解析落账，行上有用量和轨迹 */
    @Test
    void agy跑的每日反思_只带查过去某一轮的工具_产出照旧解析落账() {
        stubMaterial();
        agy.turn(t -> t.reply(OUTPUT));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        verify(modelFactory, never()).modelFor(any());
        AgyLaunch launch = agy.launch();
        String system = prompts.get(AgentLang.ZH, "reviewer.system") + "\n\n" + prompts.get(AgentLang.ZH, "agy.toolNote");
        assertThat(launch.model()).isEqualTo("gemini-4-neon-high");
        assertThat(launch.workspace().toString().replace('\\', '/')).endsWith("t7/review");
        assertThat(launch.systemPrompt()).isEqualTo(system);
        assertThat(launch.run().toolDefinitions()).extracting(ToolDefinition::name).containsExactly("round_detail");
        assertThat(launch.builtinTools()).isEmpty();
        assertThat(agy.stdin()).singleElement().asString().contains("【本批单子】").contains("【影子单】").contains("【经验账本】");
        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        AiTraderDecision d = dec.getValue();
        assertThat(d.getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(d.getReasoning()).contains("分析：").contains("新增 PULLBACK");
        assertThat(d.getModelCalls()).isEqualTo(1);
        assertThat(d.getPromptTokens()).isEqualTo(FakeAgy.INPUT_TOKENS + FakeAgy.CACHE_READ_TOKENS);
        JsonNode trace = MAPPER.readTree(d.getTraceJson());
        assertThat(trace.path("prompt").path("system").asString()).isEqualTo(system);
        assertThat(trace.path("calls").size()).isEqualTo(1);
        assertThat(trace.path("calls").get(0).path("text").asString()).isEqualTo(OUTPUT);
        verify(ledger).apply(eq(7L), eq(1), eq(900L), any(), eq(AgentLang.ZH), eq(TRADES));
        verify(planStore).markReviewed(List.of(101L), 900L);
        verify(ledger).writeMemory(any(), eq(AgentLang.ZH));
    }

    /**
     * 素材一条消息装不下（一条上限 16 万字节）：只在整块之间分，分两条先后发；
     * 前一条末尾交代后面还有，它答一句"收到"再发下一条，最后一条发完才开始写
     */
    @Test
    void agy跑的每日反思_素材太长按整块分几条发() {
        // 两块各 9 万字节上下，合起来一条装不下
        casesBlock = "【本批单子】\n" + "单".repeat(30_000) + "\n";
        watchBlock = "【盯盘布防】\n" + "盯".repeat(30_000) + "\n";
        stubMaterial();
        agy.turn(t -> t.reply("收到"));
        agy.turn(t -> t.reply(OUTPUT));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        String more = "\n" + prompts.get(AgentLang.ZH, "agy.moreToCome", Map.of("no", 1, "total", 2));
        assertThat(agy.stdin()).hasSize(2);
        assertThat(agy.stdin().get(0)).contains("【战绩表】").contains(casesBlock)
                .endsWith("【本期行情】\n- BTCUSDT 81144 → 86579，低到高 8.1%\n\n" + more);
        assertThat(agy.stdin().get(1)).startsWith(watchBlock).contains("【经验账本】").endsWith("输出语言：中文。");
        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(dec.getValue().getReasoning()).contains("分析：").contains("新增 PULLBACK");
    }

    /** agy 没跑成：ERROR 行写它那边的原因，账本不动，本批单子下次还在 */
    @Test
    void agy没跑成_ERROR行带它给的原因_账本不动() {
        stubMaterial();
        agy.stderr("Authentication required. Please visit the URL to log in:").turn(t -> t.fail("authentication failed or timed out"));

        runner.review(agyTrader("gemini-4-neon-high"), BOUNDARY);

        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_ERROR);
        assertThat(dec.getValue().getError()).isEqualTo(prompts.get(AgentLang.ZH, "agy.error.login"));
        verify(ledger, never()).apply(anyLong(), anyInt(), any(), any(), any(), any());
        verify(planStore, never()).markReviewed(any(), anyLong());
    }

    /**
     * 真跑验收（默认跳过，只在服务器上跑，跑法见 AgyRunnerRealRunTest）：真的 agy 带着统一复盘的系统提示词，喂一份手写的小素材，
     * 不带工具写一篇。产出按两段格式写、【经验更新】认得出来。写得好不好不在这里看
     */
    @Test
    @EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
    void 真的agy写一篇统一复盘(@TempDir Path workspaces) throws Exception {
        when(assembler.lastReview(7L, 1)).thenReturn(null);
        when(assembler.hasNewMaterial(any(), anyLong(), anyLong())).thenReturn(true);
        when(assembler.assemble(any(), anyLong(), anyLong(), any())).thenReturn(new ReviewMaterialAssembler.ReviewMaterial(
                "【战绩表】起始权益 10000.00 → 期末权益 9979.20，期间收益率 -0.21%\n",
                "————— 本局论点战绩 —————\nPULLBACK：2笔 0胜2负 盈亏合计-20.8 USDT\n",
                "",
                "",
                """
                        【本批单子】
                        PULLBACK（2 笔，0 胜，净 -20.8）
                        - [42] BTCUSDT LONG 10x：12-01 13:10 限价 100000 成交，止损 99000（最近摆动低点 99050 下方一点），14:00 止损触发，净 -10.4。
                          重放：止损放宽 0.5 倍（98500）会活下来，24 小时后在 101200。单笔复盘：被洗掉，问题在止损贴着摆动低点。归类：#75 名下
                        - [43] BTCUSDT LONG 10x：12-02 09:20 限价 101500 成交，止损 100600（最近摆动低点 100640 下方一点），10:05 止损触发，净 -10.4。
                          重放：止损放宽 0.5 倍（100150）会活下来，24 小时后在 102900。单笔复盘：被洗掉，问题在止损贴着摆动低点。归类：#75 名下
                        """,
                "【影子单】\n这一期没有影子单\n",
                "【本期行情】\n- BTCUSDT 99800 → 102900，低到高 4.3%\n",
                "【盯盘布防】\n- 期间布防 0 条（—）；命中 0 条；复盘时仍在盯 0 条\n",
                "【经验账本】（现役 1 条）\n#75 规律 入场条件 机会型 PULLBACK ｜ 1h 上行趋势里回踩 20 均线 → 挂限价多 ｜ 名下 6 笔 ｜ 证据 x\n",
                Map.of(42L, new ExperienceLedger.PeriodTrade(new BigDecimal("-10.40"), LocalDate.of(2026, 12, 1), null, null),
                        43L, new ExperienceLedger.PeriodTrade(new BigDecimal("-10.40"), LocalDate.of(2026, 12, 2), null, null)),
                Map.of(), Map.of(), List.of(active(75L, AiTraderExperience.KIND_RULE)), List.of(101L, 102L), "", List.of()));
        try (RealAgy real = new RealAgy(workspaces)) {
            runnerOn(real.runner()).review(agyTrader("gemini-4-hydrogen-low"), BOUNDARY);

            ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
            verify(decisionMapper).insert(dec.capture());
            AiTraderDecision d = dec.getValue();
            LoggerFactory.getLogger(ReviewRunnerTest.class).info(
                    "[AgyRealRun] 统一复盘 status={} error={} 模型调用={} prompt={} completion={}\n{}",
                    d.getStatus(), d.getError(), d.getModelCalls(), d.getPromptTokens(), d.getCompletionTokens(), d.getReasoning());
            assertThat(d.getError()).isNull();
            assertThat(d.getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
            assertThat(d.getReasoning()).contains("【本期复盘】", "【经验更新】");
            assertThat(d.getModelCalls()).isPositive();
        }
    }

    private static AiTraderExperience active(long id, String kind) {
        AiTraderExperience e = new AiTraderExperience();
        e.setId(id);
        e.setKind(kind);
        return e;
    }
}
