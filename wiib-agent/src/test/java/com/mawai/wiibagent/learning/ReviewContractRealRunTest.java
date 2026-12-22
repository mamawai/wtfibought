package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 整理记忆输出契约的真跑验收：手造素材（两笔单子、行情、现在的记忆里一条还在提醒的毛病）交给真模型，
 * 看它写的【记忆更新】能否被 {@link ReviewOutputParser} 认出、那条毛病有没有判一次。两门语言各跑一次。
 * 写得好不好不在这里看。
 * <p>
 * 会烧真 token（2 次调用），默认跳过。跑法（项目根）：
 * <pre>
 * WIIB_REAL_RUN=1 mvn test -pl wiib-agent -am -DskipTests=false \
 *   -Dtest=ReviewContractRealRunTest -Dsurefire.failIfNoSpecifiedTests=false
 * </pre>
 */
@SpringBootTest(properties = {
        "strategy.runtime.enabled=false",
        "strategy.execution.enabled=false",
        "agent.analysis.enabled=false"
})
@EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
class ReviewContractRealRunTest {

    private static final Logger log = LoggerFactory.getLogger(ReviewContractRealRunTest.class);

    /** 挑 1 号：真跑要烧的那份 BYOK 配在它名下 */
    private static final long ADMIN_USER_ID = 1L;

    @Autowired
    private TraderModelFactory modelFactory;
    @Autowired
    private ReviewRunner runner;
    @Autowired
    private ReviewOutputParser parser;
    @Autowired
    private PromptCatalog prompts;
    /** 出场之后那一行用真素材的写法 */
    @Autowired
    private CaseFileRenderer caseRenderer;

    @Test
    void 整理记忆契约两门语言真模型各服从一轮() {
        AiTrader trader = new AiTrader();
        trader.setId(999_999L);
        trader.setUserId(ADMIN_USER_ID);
        trader.setRoundNo(1);
        trader.setSymbols("BTCUSDT");
        trader.setIntervalCode("1h");
        trader.setCustomPrompt("只做趋势突破与回踩，不抄底不摸顶；单笔风险不超过权益 2%。");
        long boundary = System.currentTimeMillis() / 86_400_000L * 86_400_000L;

        for (AgentLang lang : AgentLang.values()) {
            String user = String.join("", runner.userParts(trader, material(lang), boundary - 2 * 86_400_000L,
                    boundary - 86_400_000L, boundary, lang));
            String output = modelFactory.modelFor(trader)
                    .call(new Prompt(List.of(new SystemMessage(prompts.get(lang, "reviewer.system")), new UserMessage(user))))
                    .getResult().getOutput().getText();
            log.info("[ReviewRealRun] {} 输出：\n{}", lang.code(), output);

            ReviewOutputParser.Parsed parsed = parser.parse(output, lang);
            assertThat(parsed).as("%s 有【记忆更新】", lang.code()).isNotNull();
            assertThat(parsed.noUpdates() || !parsed.ops().isEmpty()).as("%s 记忆更新能解析", lang.code()).isTrue();
            // 还在提醒的 #1 判且只判一次
            assertThat(parsed.ops()).as("%s 毛病 #1 判一次", lang.code())
                    .filteredOn(op -> op instanceof TraderReminders.Judge j && j.id() == 1L).hasSize(1);
        }
    }

    /** 手造素材：两笔 PULLBACK 一赢一亏，按平仓先后排（带出场之后那一行）+ 行情 + 现在的记忆里一条还在提醒的毛病 */
    private ReviewMaterialAssembler.ReviewMaterial material(AgentLang lang) {
        String none = prompts.get(lang, "reviewer.label.none");
        boolean zh = lang == AgentLang.ZH;
        String won = prompts.get(lang, "reviewer.label.caseTrade", Map.ofEntries(Map.entry("id", 2238),
                        Map.entry("symbol", "BTCUSDT"), Map.entry("side", "LONG"), Map.entry("opened", "10-09 09:00"), Map.entry("closed", "10-09 11:30"),
                        Map.entry("held", prompts.get(lang, "reviewer.label.duration.hours", Map.of("n", 2))),
                        Map.entry("entry", "100000"), Map.entry("stop", "99000"), Map.entry("target", "102000"), Map.entry("exit", "101400"),
                        Map.entry("manner", prompts.get(lang, "reviewer.label.closeManner.manual")), Map.entry("pnl", "+280"), Map.entry("funding", "-2"))) + "\n"
                + prompts.get(lang, "reviewer.label.casePath", Map.ofEntries(
                        Map.entry("mfe", "101900"), Map.entry("mfeAt", "11:05"), Map.entry("mfeR", "+1.90R"), Map.entry("mae", "99650"), Map.entry("maeR", "-0.35R"),
                        Map.entry("tHalf", "20"), Map.entry("t1", "55"), Map.entry("firstBack", none))) + "\n"
                + caseRenderer.afterLine(false,
                        new CaseFileBuilder.After(new BigDecimal("0.35"), new BigDecimal("1.68"), null, true),
                        new CaseFileBuilder.After(new BigDecimal("0.35"), new BigDecimal("2.37"), null, true), lang) + "\n"
                + prompts.get(lang, "reviewer.label.caseHourly", Map.of("closes", "100600 101300 101400")) + "\n"
                + prompts.get(lang, "reviewer.label.casePlan", Map.of("play", "PULLBACK", "signals", "1h EMA20 回踩企稳 + 量比 1.6",
                        "invalidation", "1h 收盘跌破 99000", "state", caseRenderer.marketState("TRENDING", lang),
                        "view", zh ? "1h 高点低点都在抬高，回踩 EMA20 没破" : "1h highs and lows both rising, the pullback held above EMA20",
                        "basis", zh ? "前高 102000" : "prior high at 102000", "revisions", none)) + "\n"
                + prompts.get(lang, "reviewer.label.caseCtx", Map.ofEntries(
                        Map.entry("atr", "420"), Map.entry("stopAtr", "2.4"), Map.entry("stopPct", "1.0"),
                        Map.entry("eventMin", none), Map.entry("eventTitle", ""), Map.entry("hour", "9"), Map.entry("funding", "0.0001"),
                        Map.entry("orderType", "MARKET"), Map.entry("leverage", "10"), Map.entry("pending", ""))) + "\n";
        String lost = prompts.get(lang, "reviewer.label.caseTrade", Map.ofEntries(Map.entry("id", 2241),
                        Map.entry("symbol", "BTCUSDT"), Map.entry("side", "LONG"), Map.entry("opened", "10-09 16:00"), Map.entry("closed", "10-09 17:40"),
                        Map.entry("held", prompts.get(lang, "reviewer.label.duration.minutes", Map.of("n", 100))),
                        Map.entry("entry", "101000"), Map.entry("stop", "100000"), Map.entry("target", "103000"), Map.entry("exit", "99950"),
                        Map.entry("manner", prompts.get(lang, "reviewer.label.closeManner.stopLoss")), Map.entry("pnl", "-400"), Map.entry("funding", "-1"))) + "\n"
                + prompts.get(lang, "reviewer.label.casePath", Map.ofEntries(
                        Map.entry("mfe", "101600"), Map.entry("mfeAt", "16:20"), Map.entry("mfeR", "+0.60R"), Map.entry("mae", "99950"), Map.entry("maeR", "-1.05R"),
                        Map.entry("tHalf", "15"), Map.entry("t1", none), Map.entry("firstBack", "16:45"))) + "\n"
                + caseRenderer.afterLine(true,
                        new CaseFileBuilder.After(new BigDecimal("0.45"), new BigDecimal("0.95"), false, false),
                        new CaseFileBuilder.After(new BigDecimal("1.30"), new BigDecimal("0.95"), false, false), lang) + "\n"
                + prompts.get(lang, "reviewer.label.caseHourly", Map.of("closes", "100800 99950")) + "\n"
                + prompts.get(lang, "reviewer.label.casePlan", Map.of("play", "PULLBACK", "signals", "1h EMA20 回踩 + 量比 1.1",
                        "invalidation", "1h 收盘跌破 100000", "state", caseRenderer.marketState("UNSURE", lang),
                        "view", zh ? "1h 冲高回落以后横着走，方向说不清" : "1h going sideways after a spike and pullback, direction unclear",
                        "basis", zh ? "前高 103000" : "prior high at 103000", "revisions", none)) + "\n"
                + prompts.get(lang, "reviewer.label.caseCtx", Map.ofEntries(
                        Map.entry("atr", "380"), Map.entry("stopAtr", "2.6"), Map.entry("stopPct", "1.0"),
                        Map.entry("eventMin", "45"), Map.entry("eventTitle", "CPI"), Map.entry("hour", "16"), Map.entry("funding", "0.0003"),
                        Map.entry("orderType", "MARKET"), Map.entry("leverage", "10"), Map.entry("pending", ""))) + "\n";
        // 按平仓先后排：赚的那笔先平
        String cases = prompts.get(lang, "reviewer.label.casesHeader", Map.of("guide", caseRenderer.guide(lang))) + "\n" + won + lost;
        String shadows = prompts.get(lang, "reviewer.label.shadowHeader") + "\n" + prompts.get(lang, "reviewer.label.shadowNone") + "\n";
        String market = prompts.get(lang, "reviewer.label.marketHeader") + "\n"
                + prompts.get(lang, "reviewer.label.marketRow", Map.of("symbol", "BTCUSDT", "open", "99800", "close", "100300",
                        "low", "99500", "lowAt", "10-09 03:00", "high", "103800", "highAt", "10-09 14:00", "range", "4.32")) + "\n";
        String memory = prompts.get(lang, "reviewer.label.remindersHeader") + "\n"
                + prompts.get(lang, "reviewer.label.remindersMistakes") + "\n"
                + prompts.get(lang, "reviewer.label.remindersMistake", Map.of("id", 1,
                "title", zh ? "追晚了" : "Chased late",
                "text", zh ? "要提前埋伏" : "get in before the move, not after it",
                "spans", zh ? "10-05 到 10-07 出现" : "showed up 10-05 to 10-07",
                "case", zh ? "10-07 BTCUSDT 做多，涨了一大段才市价追进去，回落就被止损" : "10-07 BTCUSDT long, chased at market after a long run up, stopped on the pullback")) + "\n";
        return new ReviewMaterialAssembler.ReviewMaterial(cases, shadows, "", market, "", memory, List.of(), List.of());
    }
}
