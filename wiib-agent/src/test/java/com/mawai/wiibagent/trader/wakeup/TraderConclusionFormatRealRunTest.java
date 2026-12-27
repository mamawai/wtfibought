package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.trader.MarkWords.MARK;
import static com.mawai.wiibagent.trader.wakeup.WakeWords.WAKE;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两段格式的真跑验收：第一段末尾的看法块、交易决策段末尾的结论块（总评 + 按币分段）交给真模型，
 * 看它服从不服从。两门语言各跑一次。
 * <p>
 * 不跑完整唤醒回路（那需要 sim 子账户与真 trader 行）：用真实的系统提示词组装 + 真实的两段开场白 +
 * 手造账户状态，每段一次调用无工具。验收对象两个：第一段的看法块每个可交易币读得出一行看法；
 * 结论块按 [SYMBOL] 分段。开场白里没有上一轮结论（首轮），所以每个可交易币都该有一段；
 * 之后的轮次只写有变化的币，那要看线上的时间线。
 * <p>
 * 会烧真 token（4 次调用），默认跳过。跑法（项目根）：
 * <pre>
 * WIIB_REAL_RUN=1 mvn test -pl wiib-agent -am -DskipTests=false \
 *   -Dtest=TraderConclusionFormatRealRunTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 */
@SpringBootTest(properties = {
        "strategy.runtime.enabled=false",
        "strategy.execution.enabled=false",
        "agent.analysis.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
class TraderConclusionFormatRealRunTest {

    private static final Logger log = LoggerFactory.getLogger(TraderConclusionFormatRealRunTest.class);

    /** 挑 1 号：真跑要烧的那份 BYOK 配在它名下 */
    private static final long ADMIN_USER_ID = 1L;
    private static final List<String> SYMBOLS = List.of("BTCUSDT", "ETHUSDT");

    @Autowired
    private TraderModelFactory modelFactory;
    @Autowired
    private TraderPromptAssembler promptAssembler;
    @Autowired
    private WakeFlows flows;

    @Test
    void 两段格式两门语言真模型各服从一轮() {
        AiTrader trader = trader();
        long boundary = System.currentTimeMillis() / 3_600_000L * 3_600_000L;
        DecisionText decisionText = new DecisionText();
        for (AgentLang lang : AgentLang.values()) LangScope.run(lang, () -> {
            String system = promptAssembler.assemble(trader);
            // 账户走开场白的观察包（system 里没有账户 JSON），这里手拼账户段一样的形状
            String account = accountState(boundary);
            String observation = "\n" + WAKE.accountHeader() + "\n" + account + "\n";
            Map<String, JsonNode> quotes = Map.of(
                    "BTCUSDT", MAPPER.readTree("{\"markPrice\":\"100000\",\"lastFundingRate\":\"0.0001\"}"),
                    "ETHUSDT", MAPPER.readTree("{\"markPrice\":\"3000\",\"lastFundingRate\":\"0.0001\"}"));
            WakeFlows.Flow flow = flows.choose(new WakeFlows.Brief(trader, WakeScope.book(trader), boundary, List.of(),
                    List.of(), new WakeObservation.Pack(observation, Map.of()), null, "", quotes, "", "",
                    new BeforeActing.Said(Map.of(), List.of(), List.of(), List.of(), List.of())), false);
            // 无工具的调用：真实提示词会让模型先调工具求证，这里明说工具不可用、直接收束——
            // 验收对象只是格式的服从，不是 ReAct 回路本身
            String noTools = lang == AgentLang.ZH
                    ? "\n（本轮工具不可用：直接基于上文给的事实收束，照常按要求的格式写。）"
                    : "\n(Tools are unavailable this round - converge from the facts given above and write in the required format as usual.)";
            String partOne = flow.opening() + noTools;
            ChatModel model = modelFactory.modelFor(trader);
            String views = model.call(new Prompt(List.of(new SystemMessage(system), new UserMessage(partOne))))
                    .getResult().getOutput().getText();
            log.info("[FormatRealRun] {} 第一段：\n{}", lang.code(), views);
            assertThat(decisionText.roundViews(views)).as("%s 看法块每个可交易币一行看法", lang.code())
                    .containsOnlyKeys(SYMBOLS);

            flow.replied(new AssistantMessage(views));
            String partTwo = flow.next(false, () -> account).orElseThrow().getText() + noTools;
            String output = model.call(new Prompt(List.of(new SystemMessage(system), new UserMessage(partOne),
                            new AssistantMessage(views), new UserMessage(partTwo))))
                    .getResult().getOutput().getText();
            log.info("[FormatRealRun] {} 交易决策段：\n{}", lang.code(), output);

            String mark = MARK.conclusion();
            assertThat(output).as("%s 结论块标记", lang.code()).contains(mark);
            List<DecisionText.ConclusionSegment> segments =
                    new DecisionText().splitSegments(output.substring(output.lastIndexOf(mark) + mark.length()));
            assertThat(segments.stream().map(DecisionText.ConclusionSegment::symbol))
                    .as("%s 首轮每个可交易币各一段", lang.code())
                    .containsExactlyInAnyOrderElementsOf(SYMBOLS);
        });
    }

    /** 不落库的假 trader：只为组装提示词与解析端点（BYOK 走 userId=1 的默认端点） */
    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(999_999L);
        t.setUserId(ADMIN_USER_ID);
        t.setRoundNo(1);
        t.setSymbols(String.join(",", SYMBOLS));
        t.setIntervalCode("1h");
        t.setReviewEnabled(true);
        return t;
    }

    /** 手造账户状态：一笔带计划的 BTC 多仓 + 空仓的 ETH——逼出"持仓段 + 观望段"两种分段 */
    private String accountState(long boundary) {
        FuturesPositionDTO pos = new FuturesPositionDTO();
        pos.setId(42L);
        pos.setSymbol("BTCUSDT");
        pos.setSide("LONG");
        pos.setQuantity(new BigDecimal("0.01"));
        pos.setEntryPrice(new BigDecimal("99000"));
        pos.setMarkPrice(new BigDecimal("100000"));
        pos.setUnrealizedPnl(new BigDecimal("10"));
        pos.setCreatedAt(LocalDateTime.now().minusHours(3));

        AiTraderPlan plan = new AiTraderPlan();
        plan.setSymbol("BTCUSDT");
        plan.setSide("LONG");
        plan.setPlayType("BREAKOUT");
        plan.setSignalsUsed("1h 放量突破前高 98800");
        plan.setInvalidationCondition("1h 收盘跌回 98500 下方");
        plan.setEntryPrice(new BigDecimal("99000"));
        plan.setStopLossPrice(new BigDecimal("97800"));
        plan.setOpenedWakeTime(boundary - 3 * 3_600_000L);

        return WakeAccountState.accountStateJson(s -> true, new BigDecimal("10000"),
                List.of(pos), List.of(), List.of(plan), boundary, Map.of());
    }
}
