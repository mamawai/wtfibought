package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.TradeGuard;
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

import static com.mawai.wiibagent.learning.CaseWords.CASE;
import static com.mawai.wiibagent.learning.ReviewWords.REVIEW;
import static com.mawai.wiibagent.trader.TradeWords.TRADE;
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

        for (AgentLang lang : AgentLang.values()) LangScope.run(lang, () -> {
            String user = String.join("", runner.userParts(trader, material(), boundary - 2 * 86_400_000L,
                    boundary - 86_400_000L, boundary));
            String output = modelFactory.modelFor(trader)
                    .call(new Prompt(List.of(new SystemMessage(REVIEW.system()), new UserMessage(user))))
                    .getResult().getOutput().getText();
            log.info("[ReviewRealRun] {} 输出：\n{}", lang.code(), output);

            ReviewOutputParser.Parsed parsed = parser.parse(output);
            assertThat(parsed).as("%s 有【记忆更新】", lang.code()).isNotNull();
            assertThat(parsed.noUpdates() || !parsed.ops().isEmpty()).as("%s 记忆更新能解析", lang.code()).isTrue();
            // 还在提醒的 #1 判且只判一次
            assertThat(parsed.ops()).as("%s 毛病 #1 判一次", lang.code())
                    .filteredOn(op -> op instanceof TraderReminders.Judge j && j.id() == 1L).hasSize(1);
        });
    }

    /** 手造素材：两笔 PULLBACK 一赢一亏，按平仓先后排（带出场之后那一行）+ 行情 + 现在的记忆里一条还在提醒的毛病 */
    private ReviewMaterialAssembler.ReviewMaterial material() {
        String none = CASE.none();
        boolean zh = LangScope.current() == AgentLang.ZH;
        String won = CASE.trade(2238, "BTCUSDT", "LONG", "10-09 09:00", "10-09 11:30", CASE.hours(2),
                        "100000", "99000", "102000", "101400", TRADE.closedManual(), "+280", "-2") + "\n"
                + CASE.path("101900", "11:05", "+1.90R", "99650", "-0.35R", "20", "55", none) + "\n"
                + caseRenderer.afterLine(false,
                        new CaseFileBuilder.After(new BigDecimal("0.35"), new BigDecimal("1.68"), null, true),
                        new CaseFileBuilder.After(new BigDecimal("0.35"), new BigDecimal("2.37"), null, true)) + "\n"
                + CASE.hourly("100600 101300 101400") + "\n"
                + CASE.plan("PULLBACK", "1h EMA20 回踩企稳 + 量比 1.6", "1h 收盘跌破 99000",
                        CASE.readAtEntry(TradeGuard.marketName("TRENDING"),
                                zh ? "1h 高点低点都在抬高，回踩 EMA20 没破" : "1h highs and lows both rising, the pullback held above EMA20"),
                        zh ? "前高 102000" : "prior high at 102000", none) + "\n"
                + CASE.ctx("420", "2.4", "1.0", none, "", "9", "0.0001", "MARKET", "10", "") + "\n";
        String lost = CASE.trade(2241, "BTCUSDT", "LONG", "10-09 16:00", "10-09 17:40", CASE.minutes(100),
                        "101000", "100000", "103000", "99950", TRADE.closedStopLoss(), "-400", "-1") + "\n"
                + CASE.path("101600", "16:20", "+0.60R", "99950", "-1.05R", "15", none, "16:45") + "\n"
                + caseRenderer.afterLine(true,
                        new CaseFileBuilder.After(new BigDecimal("0.45"), new BigDecimal("0.95"), false, false),
                        new CaseFileBuilder.After(new BigDecimal("1.30"), new BigDecimal("0.95"), false, false)) + "\n"
                + CASE.hourly("100800 99950") + "\n"
                + CASE.plan("PULLBACK", "1h EMA20 回踩 + 量比 1.1", "1h 收盘跌破 100000",
                        CASE.readAtEntry(TradeGuard.marketName("UNSURE"),
                                zh ? "1h 冲高回落以后横着走，方向说不清" : "1h going sideways after a spike and pullback, direction unclear"),
                        zh ? "前高 103000" : "prior high at 103000", none) + "\n"
                + CASE.ctx("380", "2.6", "1.0", "45", "CPI", "16", "0.0003", "MARKET", "10", "") + "\n";
        // 按平仓先后排：赚的那笔先平
        String cases = REVIEW.casesHeader(CASE.guide()) + "\n" + won + lost;
        String shadows = REVIEW.shadowHeader() + "\n" + REVIEW.shadowNone() + "\n";
        String market = REVIEW.marketHeader() + "\n"
                + REVIEW.marketRow("BTCUSDT", "99800", "100300", "99500", "10-09 03:00", "103800", "10-09 14:00",
                        new BigDecimal("4.32")) + "\n";
        String memory = REVIEW.remindersHeader() + "\n"
                + REVIEW.remindersMistakes() + "\n"
                + REVIEW.remindersMistake(1, zh ? "追晚了" : "Chased late",
                        zh ? "要提前埋伏" : "get in before the move, not after it",
                        zh ? "10-05 到 10-07 出现" : "showed up 10-05 to 10-07",
                        zh ? "10-07 BTCUSDT 做多，涨了一大段才市价追进去，回落就被止损" : "10-07 BTCUSDT long, chased at market after a long run up, stopped on the pullback") + "\n";
        return new ReviewMaterialAssembler.ReviewMaterial(cases, shadows, "", market, "", memory, List.of(), List.of());
    }
}
