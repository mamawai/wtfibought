package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.agy.AgyRunner;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 整理记忆回路贯通：真 assembler + 真事实表 + 真经验提醒 + 真解析器，只 mock 库与模型——
 * 组装出的事实和现在的记忆真进了提示词，模型写的判定和新增真落了库（毛病的时间段由代码延长、该过期的过期），
 * 这一批单子盖上了这篇的编号，全文真写回 memory。
 */
class ReviewLoopTest {

    /** 2026-07-28 00:00 UTC */
    private static final long DAY_BOUNDARY = 1785196800000L;
    private static final long FROM = DAY_BOUNDARY - 86_400_000L;

    @BeforeAll
    static void initTableInfoCache() {
        for (Class<?> c : List.of(AiTrader.class, AiTraderDecision.class, AiTraderPlan.class, AiTraderReminder.class,
                AiTraderView.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), c);
        }
    }

    private final PromptCatalog prompts = new PromptCatalog();
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final TraderModelFactory modelFactory = mock(TraderModelFactory.class);
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final AiTraderReminderMapper reminderMapper = mock(AiTraderReminderMapper.class);
    private final UserLangResolver langResolver = mock(UserLangResolver.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    /** 这一局的影子单；不设就是一张都没有 */
    private final TraderShadowStore shadowStore = mock(TraderShadowStore.class);
    private final TraderReminders reminders = new TraderReminders(reminderMapper, traderMapper, prompts);
    private final TraderWatchStore watchStore = mock(TraderWatchStore.class);
    /** 这一局没写过看法：看法对账块是空的 */
    private final TraderViews views = new TraderViews(mock(AiTraderViewMapper.class), mock(AiTraderDecisionMapper.class),
            new DecisionText(prompts), historyStore, watchStore, prompts);

    private final ReviewRunner runner = new ReviewRunner(
            new ReviewMaterialAssembler(decisionMapper, planMapper, simTradeClient, prompts,
                    new CaseFileBuilder(historyStore), new CaseFileRenderer(prompts), watchStore, new DecisionText(prompts),
                    new WatchRounds(decisionMapper), views, shadowStore, reminders),
            decisionMapper, prompts, langResolver, new ReviewOutputParser(prompts), reminders, planStore, shadowStore,
            new DebriefToolkit(decisionMapper, planMapper, simTradeClient, new CaseFileBuilder(historyStore),
                    new CaseFileRenderer(prompts)),
            new LocalizedToolCallbacks(prompts),
            new ReviewSession(modelFactory, prompts, new BoundedRuns(), mock(AgyRunner.class)),
            new TransactionTemplate(mock(PlatformTransactionManager.class)));

    {
        when(langResolver.of(anyLong())).thenReturn(AgentLang.ZH);
        when(decisionMapper.insert(any(AiTraderDecision.class))).thenAnswer(inv -> {
            ((AiTraderDecision) inv.getArgument(0)).setId(900L);
            return 1;
        });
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

    private static KlineBar bar(long openTime, String o, String h, String l, String c) {
        return new KlineBar(openTime, openTime + 299_999L, new BigDecimal(o), new BigDecimal(h),
                new BigDecimal(l), new BigDecimal(c), BigDecimal.ZERO);
    }

    private static AiTraderReminder mistake(long id, String title, String text, String latestCase, String spansJson) {
        AiTraderReminder r = new AiTraderReminder();
        r.setId(id);
        r.setTraderId(7L);
        r.setRoundNo(1);
        r.setKind(AiTraderReminder.KIND_MISTAKE);
        r.setTitle(title);
        r.setText(text);
        r.setLatestCase(latestCase);
        r.setSpansJson(spansJson);
        r.setStatus(AiTraderReminder.STATUS_ACTIVE);
        return r;
    }

    @Test
    void fullLoopAssemblesFactsCallsModelAppliesUpdatesAndRendersMemory() {
        long openMs = FROM + 3_600_000L;
        long closeMs = FROM + 3_600_000L + 55 * 60_000L;
        FuturesPositionDTO pos = new FuturesPositionDTO();
        pos.setId(42L);
        pos.setSymbol("BTCUSDT");
        pos.setSide("LONG");
        pos.setStatus("CLOSED");
        pos.setEntryPrice(new BigDecimal("100000"));
        pos.setClosedPrice(new BigDecimal("98900"));
        pos.setClosedPnl(new BigDecimal("-11"));
        pos.setFundingFeeTotal(BigDecimal.ZERO);
        pos.setQuantity(new BigDecimal("0.01"));
        pos.setStopLosses(List.of(new FuturesStopLoss("s1", new BigDecimal("99000"), new BigDecimal("0.01"))));
        pos.setCreatedAt(Instant.ofEpochMilli(openMs).atZone(ZoneId.systemDefault()).toLocalDateTime());
        pos.setUpdatedAt(Instant.ofEpochMilli(closeMs).atZone(ZoneId.systemDefault()).toLocalDateTime());
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));

        AiTraderPlan plan = new AiTraderPlan();
        plan.setSymbol("BTCUSDT");
        plan.setSide("LONG");
        plan.setPlayType("BREAKOUT");
        plan.setSignalsUsed("突破前高100200");
        plan.setInvalidationCondition("1h收盘跌回99500下方");
        plan.setStopLossPrice(new BigDecimal("99000"));
        plan.setTakeProfitsJson("[{\"price\":102000,\"percent\":100}]");
        plan.setEntryCtxJson("{\"adx1h\":31.2,\"bollBw1h\":2.8,\"atr1h\":320,\"stopAtr\":3.1,\"stopPct\":1.0,\"hourBj\":9,\"orderType\":\"MARKET\",\"leverage\":20}");
        plan.setStatus(AiTraderPlan.STATUS_CLOSED);
        plan.setOpenedWakeTime(openMs);
        plan.setClosedWakeTime(closeMs + 300_000L);
        plan.setPositionId(42L);
        plan.setId(77L);
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        // 5m 路径：第二根冲到 100900（目标距离的 45%），第三根收回入场价下方，之后被打到 98900
        List<KlineBar> bars = new ArrayList<>();
        bars.add(bar(openMs, "100000", "100300", "99900", "100100"));
        bars.add(bar(openMs + 300_000L, "100100", "100900", "100000", "100800"));
        bars.add(bar(openMs + 600_000L, "100800", "100850", "99700", "99800"));
        bars.add(bar(openMs + 900_000L, "99800", "99900", "98850", "98900"));
        bars.add(bar(closeMs + 1_800_000L, "98900", "99400", "98800", "99300"));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars);

        // 现在的记忆：两条在用的毛病；#4 最后一次出现在 07-19，这一篇（记在 07-28）没碰到，到期该过期了
        AiTraderReminder late = mistake(3L, "追晚了", "要提前埋伏", "07-25 ETHUSDT 做空，跌完才追",
                "[{\"state\":\"SEEN\",\"from\":\"2026-07-25\",\"to\":\"2026-07-25\"}]");
        AiTraderReminder tight = mistake(4L, "止损太窄", "止损放在正常波动之外", null,
                "[{\"state\":\"SEEN\",\"from\":\"2026-07-18\",\"to\":\"2026-07-19\"}]");
        List<AiTraderReminder> inserted = new ArrayList<>();
        when(reminderMapper.insert(any(AiTraderReminder.class))).thenAnswer(inv -> {
            AiTraderReminder r = inv.getArgument(0);
            r.setId(5L);
            inserted.add(r);
            return 1;
        });
        // 组素材、落改动各读一次改之前的；写全文时读到的是落完的样子：#3 延长了、换了经过，#4 过期，多了新增的那条
        AiTraderReminder lateAfter = mistake(3L, "追晚了", "要提前埋伏", "07-27 BTCUSDT 做多，突破前高之后市价追进去，第 4 根就止损",
                "[{\"state\":\"SEEN\",\"from\":\"2026-07-25\",\"to\":\"2026-07-28\"}]");
        AiTraderReminder tightAfter = mistake(4L, "止损太窄", "止损放在正常波动之外", null,
                "[{\"state\":\"SEEN\",\"from\":\"2026-07-18\",\"to\":\"2026-07-19\"}]");
        tightAfter.setStatus(AiTraderReminder.STATUS_EXPIRED);
        when(reminderMapper.selectList(any())).thenReturn(List.of(late, tight), List.of(late, tight))
                .thenAnswer(inv -> Stream.concat(Stream.of(lateAfter, tightAfter), inserted.stream()).toList());

        ChatModel model = mock(ChatModel.class);
        // 会话带工具，options 得是能挂工具的那种
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("""
                        这一笔是突破前高之后市价追进去的，第 4 根就止损了。
                        【记忆更新】
                        #3 还有 ｜ 07-27 BTCUSDT 做多，突破前高之后市价追进去，第 4 根就止损
                        #4 没碰到
                        新增 行情经验 ｜ 震荡 ｜ 震荡行情里：冲到区间上沿先别追，等回落再看比较顺。不是震荡行情时要注意，单边里冲过上沿可能就一路走了。""")))));
        when(modelFactory.modelFor(any())).thenReturn(model);

        // 平仓满 24 小时，进第二天 08:00 那篇：窗口右端（整理记忆的时刻减 24 小时）盖住了平仓
        runner.review(trader(), DAY_BOUNDARY + 86_400_000L);

        // 提示词里是代码算的事实原文和现在的记忆，每笔前面带仓位编号
        ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(prompt.capture());
        String all = prompt.getValue().getInstructions().stream().map(Message::getText).reduce("", String::concat);
        assertThat(all).contains("- [42] BTCUSDT LONG");                                       // 单子
        assertThat(all).contains("最大浮盈 100900").contains("+0.90R")                            // 路径
                .contains("最大逆向 98850（-1.15R）");
        assertThat(all).contains("  出场之后：4 小时内的 K 线还不全；24 小时内的 K 线还不全。");   // 出场之后：平仓后只有一根
        assertThat(all).contains("入场上下文：1h ATR 320 ｜ 止损 3.1 个 ATR");                  // 入场上下文
        assertThat(all).contains("计划：BREAKOUT ｜ 论点 突破前高100200").contains("失效 1h收盘跌回99500下方");       // 计划
        assertThat(all).contains("【本期行情】").contains("- BTCUSDT 100000 → 99300");             // 行情
        assertThat(all).contains("#3 追晚了 ｜ 要提前埋伏 ｜ 07-25 出现 ｜ 最近一次：07-25 ETHUSDT 做空，跌完才追")
                .contains("#4 止损太窄 ｜ 止损放在正常波动之外 ｜ 07-18 到 07-19 出现 ｜ 最近一次：—");

        // 新增的行情经验落库，记上这次整理
        assertThat(inserted).singleElement().satisfies(r -> {
            assertThat(r.getKind()).isEqualTo(AiTraderReminder.KIND_MARKET);
            assertThat(r.getRegime()).isEqualTo("RANGE");
            assertThat(r.getCreatedReviewId()).isEqualTo(900L);
        });
        // #3 这一期还有：出现那段延到窗口右端（07-28 08:00）那一天，最近一次换成这次的；
        // #4 没碰到不动，但最后一次出现在 7 天以前，过期
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderReminder>> changed = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(reminderMapper, times(2)).update(isNull(), changed.capture());
        assertThat(changed.getAllValues().get(0).getParamNameValuePairs()).containsValues(lateAfter.getSpansJson(),
                lateAfter.getLatestCase(), 900L);
        assertThat(changed.getAllValues().get(1).getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_EXPIRED, 900L);
        verify(planStore).markReviewed(List.of(77L), 900L);

        // 全文写回 ai_trader.memory：过期的 #4 不在里面
        String memory = """
                【经验提醒】从真做过的单子里整理出来的记忆。trader 每轮先判断各币是什么行情，只看对应那种行情的行情经验；自己的毛病每轮都看。

                行情经验

                震荡行情：
                - 震荡行情里：冲到区间上沿先别追，等回落再看比较顺。不是震荡行情时要注意，单边里冲过上沿可能就一路走了。

                自己的毛病
                - 追晚了：要提前埋伏
                  - 07-25 到 07-28 出现。
                  - 最近一次：07-27 BTCUSDT 做多，突破前高之后市价追进去，第 4 根就止损""";
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper).update(isNull(), up.capture());
        assertThat(up.getValue().getParamNameValuePairs()).containsValue(memory);

        // REVIEW 行公开正文：本期改动一条一行，再是全文；memory_after 是全文
        ArgumentCaptor<AiTraderDecision> dec = ArgumentCaptor.forClass(AiTraderDecision.class);
        verify(decisionMapper).insert(dec.capture());
        assertThat(dec.getValue().getStatus()).isEqualTo(AiTraderDecision.STATUS_OK);
        assertThat(dec.getValue().getReasoning()).isEqualTo("""
                【本期改动】
                - #3 追晚了：这一期还有
                - 新增行情经验（震荡行情）：震荡行情里：冲到区间上沿先别追，等回落再看比较顺。不是震荡行情时要注意，单边里冲过上沿可能就一路走了。
                - #4 止损太窄：最后一次出现在 07-19，之后超过 7 天没再出现，不再提醒

                """ + memory);
        assertThat(dec.getValue().getMemoryAfter()).isEqualTo(memory);
    }
}
