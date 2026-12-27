package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.learning.TraderReminders;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.market.service.CrossAssetService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.learning.TraderReminders.Regime.DOWN;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.RANGE;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.UP;
import static com.mawai.wiibagent.trader.MarkWords.MARK;
import static com.mawai.wiibagent.trader.wakeup.WakeFlowWords.FLOW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 一轮的走法：每种轮都是先写看法、后给经验、再许开仓；看法对上行情才给那种行情的经验，记忆开关关着就不给；
 * 预算用完的那一段只许收尾
 */
@InLang(AgentLang.ZH)
class WakeFlowsTest {

    private static final long BOUNDARY = 1785171600000L;

    private final TraderReminders reminders = mock(TraderReminders.class);
    private final BinanceRestClient binance = mock(BinanceRestClient.class);
    private final WakeFlows flows = new WakeFlows(
            new WakeObservation(mock(AiTraderDecisionMapper.class), new DecisionText(), mock(PositionPath.class),
                    mock(CrossAssetService.class), binance),
            new TriggerText(mock(TraderViews.class)),
            new RecentPriceAction(mock(KlineHistoryStore.class), mock(EntryContext.class), mock(VolatilitySentinel.class)),
            new DecisionText(), reminders);

    {
        flows.nowMs = () -> BOUNDARY + 1_000L;
    }

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setRoundNo(1);
        t.setSymbols("BTCUSDT,ETHUSDT,SOLUSDT,XRPUSDT,DOGEUSDT,ZECUSDT");
        t.setIntervalCode("1h");
        t.setReviewEnabled(true);
        return t;
    }

    /** symbol 为 null 是整盘轮；单币轮是被 BTCUSDT 的波动警报叫醒的 */
    private WakeFlows.Flow flow(AiTrader t, String symbol, boolean webSearch) {
        List<WakeTrigger> triggers = symbol == null ? List.of()
                : List.of(new AlertTrigger(symbol, new BigDecimal("5.2"), new BigDecimal("100000"), AlertTrigger.UP, BOUNDARY));
        return flows.choose(new WakeFlows.Brief(t, WakeScope.of(t, symbol), BOUNDARY, triggers, List.of(),
                new WakeObservation.Pack("", Map.of()), null, "", Map.of(), "", "",
                new BeforeActing.Said(Map.of(), List.of(), List.of(), List.of(), List.of())), webSearch);
    }

    /** 模型答完一段：先知会，再要下一段 */
    private static String answer(WakeFlows.Flow flow, String reply) {
        flow.replied(new AssistantMessage(reply));
        return flow.next(false, () -> "{}").map(m -> m.getText()).orElse(null);
    }

    /** 整盘轮、联网的整盘轮、单币轮（开着联网也没有要不要搜那一段）：交易决策段之前都不许开仓，到了才许；那一段答完就结束 */
    @Test
    void openingIsAllowedOnlyInTheDecisionPartOfEveryFlow() {
        WakeFlows.Flow book = flow(trader(), null, false);
        assertThat(book.openingAllowed()).isFalse();
        assertThat(answer(book, "看法块")).startsWith("交易决策段。");
        assertThat(book.openingAllowed()).isTrue();
        assertThat(answer(book, "[本轮结论]")).isNull();

        WakeFlows.Flow search = flow(trader(), null, true);
        assertThat(answer(search, "看法块")).isEqualTo(FLOW.searchQuestion());
        assertThat(search.openingAllowed()).isFalse();
        assertThat(answer(search, "不用搜")).startsWith("交易决策段。");
        assertThat(search.openingAllowed()).isTrue();

        WakeFlows.Flow single = flow(trader(), "BTCUSDT", true);
        assertThat(single.openingAllowed()).isFalse();
        assertThat(answer(single, "看法块")).startsWith("交易决策段。");
        assertThat(single.openingAllowed()).isTrue();
    }

    /**
     * 看法块对上行情：单边看跌是下跌、单边看涨是上涨、震荡是震荡；说不准、单边但 4h 不确定的对不上；没写的币点名。
     * 经验提醒只在交易决策段给，第一段一个字没有；再往后是动手前对照和它的问题，紧挨着这一段的问题
     */
    @Test
    void experienceFollowsTheViewsAndComesOnlyInTheDecisionPart() {
        when(reminders.forWake(any(), any())).thenReturn("【经验提醒】一条提醒");
        AiTrader t = trader();
        WakeFlows.Flow flow = flow(t, null, false);

        assertThat(flow.opening()).doesNotContain("【经验提醒】");
        verify(reminders, never()).forWake(any(), any());
        String decision = answer(flow, """
                看完了。
                [本轮看法]
                [BTCUSDT]
                看法：4h 看跌，24h 看跌，行情 单边
                [ETHUSDT]
                看法：4h 不确定，24h 看涨，行情 震荡
                [SOLUSDT]
                看法：4h 看涨，24h 不确定，行情 单边
                [XRPUSDT]
                看法：4h 不确定，24h 看跌，行情 单边
                [DOGEUSDT]
                看法：4h 看跌，24h 看跌，行情 说不准
                """);

        verify(reminders).forWake(t, Map.of("BTCUSDT", DOWN, "ETHUSDT", RANGE, "SOLUSDT", UP));
        assertThat(decision).contains("没从你前面的[本轮看法]块里读到这些币的看法：ZECUSDT。这些币这一轮不给行情经验。\n【经验提醒】一条提醒\n");
        assertThat(decision.indexOf("【经验提醒】")).isGreaterThan(decision.indexOf("{}"))
                .isLessThan(decision.indexOf("【动手前对照】"));
        assertThat(decision).contains("- 你这一轮写的是震荡，没读到区间的上下沿\n" + FLOW.contrastQuestion() + "\n" + FLOW.routineScope());
    }

    /**
     * 记忆开关关着、又没有可对照的：不去挑经验提醒，交易决策段只有刷新的账户、行情和问题。
     * 定下的看法照样记着，带进交易决策段那一刻和当时的标记价
     */
    @Test
    void noExperienceWhenTheMemorySwitchIsOff() {
        when(binance.getPremiumIndex("BTCUSDT")).thenReturn("{\"markPrice\":\"45200.3\"}");
        AiTrader t = trader();
        t.setReviewEnabled(false);
        WakeFlows.Flow flow = flow(t, "BTCUSDT", false);

        String decision = answer(flow, "[本轮看法]\n[BTCUSDT]\n看法：4h 看跌，24h 看跌，行情 单边");

        verify(reminders, never()).forWake(any(), any());
        assertThat(decision).doesNotContain("经验").doesNotContain("没从你前面").doesNotContain("动手前对照");
        assertThat(flow.decided()).isEqualTo(new TraderViews.Decided(
                Map.of("BTCUSDT", new DecisionText.View("DOWN", "DOWN", "TRENDING", null, null, null)), BOUNDARY + 1_000L,
                Map.of("BTCUSDT", new BigDecimal("45200.3"))));
    }

    /**
     * 预算用完：第一段就用完的直接收尾，联网轮注明没做独立搜索判断，开仓一直不放开；交易决策段里在工具边用完的再给收尾那一段，
     * 收尾那一段答完就结束
     */
    @Test
    void anExhaustedBudgetOnlyGetsTheClosingPart() {
        String exhausted = FLOW.exhausted(MARK.conclusion());

        WakeFlows.Flow search = flow(trader(), null, true);
        search.replied(new AssistantMessage("查到一半"));
        assertThat(search.next(true, () -> "{}").orElseThrow().getText())
                .isEqualTo(FLOW.searchSkipped() + "\n" + exhausted);
        assertThat(search.openingAllowed()).isFalse();
        assertThat(search.decided()).isNull();
        assertThat(answer(search, "[本轮结论]")).isNull();

        WakeFlows.Flow single = flow(trader(), "BTCUSDT", false);
        answer(single, "看法块");
        single.replied(AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "get_account", "{}"))).build());
        assertThat(single.next(true, () -> "{}").orElseThrow().getText())
                .isEqualTo(FLOW.singleExhausted(MARK.conclusion(), "BTCUSDT", MARK.unchanged()));
        assertThat(answer(single, "[本轮结论]")).isNull();
    }
}
