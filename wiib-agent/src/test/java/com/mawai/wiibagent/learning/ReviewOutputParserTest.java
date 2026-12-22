package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.DOWN;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.RANGE;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.UP;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.ABSENT;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.NO_TRADE;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.PRESENT;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 【记忆更新】的解析：每种行一条；只认最后一个段标记之后的行、只认当前语言那一套固定词；
 * 「｜」「|」都算分隔、行首的列表符号剥掉；字段里自己带了分隔符的接回去；经过前面写了「最近一次」的剥掉；
 * 认不出的行丢掉；没有段标记返回 null。
 */
@InLang(AgentLang.ZH)
class ReviewOutputParserTest {

    private final ReviewOutputParser parser = new ReviewOutputParser();

    @Test
    void zhRowsBecomeOps() {
        ReviewOutputParser.Parsed parsed = parser.parse("""
                先写了几句。
                【记忆更新】
                新增 行情经验 ｜ 下跌 ｜ 草稿里的，不算
                【记忆更新】
                - 新增 行情经验 ｜ 下跌 ｜ 下跌行情里：反抽到跌破的位置再空比较顺。不是下跌行情时别这么空。
                新增 没做的单子 ｜ 震荡 ｜ 想做没做、后来到了目标：12-02 ETHUSDT 做多 ｜ 区间下沿
                新增 毛病 ｜ 追晚了 ｜ 要提前埋伏 ｜ 最近一次：12-03 BTCUSDT 做空，跌了一大段才追
                改写 #12 ｜ 上涨 ｜ 上涨行情里：回踩不破再多比较顺。
                删除 #13
                #3 还有 ｜ 12-03 BTCUSDT 做空，跌完才追
                #4 没有
                #5 没碰到
                随便写的一句话
                本期无更新""");

        assertThat(parsed.noUpdates()).isTrue();
        assertThat(parsed.ops()).containsExactly(
                new TraderReminders.Add(AiTraderReminder.KIND_MARKET, DOWN, "下跌行情里：反抽到跌破的位置再空比较顺。不是下跌行情时别这么空。"),
                new TraderReminders.Add(AiTraderReminder.KIND_UNTAKEN, RANGE, "想做没做、后来到了目标：12-02 ETHUSDT 做多 ｜ 区间下沿"),
                new TraderReminders.AddMistake("追晚了", "要提前埋伏", "12-03 BTCUSDT 做空，跌了一大段才追"),
                new TraderReminders.Rewrite(12L, UP, "上涨行情里：回踩不破再多比较顺。"),
                new TraderReminders.Delete(13L),
                new TraderReminders.Judge(3L, PRESENT, "12-03 BTCUSDT 做空，跌完才追"),
                new TraderReminders.Judge(4L, ABSENT, null),
                new TraderReminders.Judge(5L, NO_TRADE, null));
    }

    /** 判定词、「本期无更新」后面带了句号，判定词后面用冒号接着写经过：照认 */
    @Test
    void trailingFullStopAndColonAfterTheVerdictAreAccepted() {
        ReviewOutputParser.Parsed parsed = parser.parse("""
                【记忆更新】
                #3 还有：12-03 BTCUSDT 做空，跌完才追
                #4 没有。
                本期无更新。""");

        assertThat(parsed.noUpdates()).isTrue();
        assertThat(parsed.ops()).containsExactly(
                new TraderReminders.Judge(3L, PRESENT, "12-03 BTCUSDT 做空，跌完才追"),
                new TraderReminders.Judge(4L, ABSENT, null));
    }

    /** 英文那一套固定词，用「|」分隔；中文的词在英文输出里不认 */
    @Test
    void enRowsUseTheEnglishWordsOnly() {
        ReviewOutputParser.Parsed parsed = en(() -> parser.parse("""
                [MEMORY UPDATES]
                ADD MARKET | DOWN | In a falling market, shorting the bounce went smoothly.
                ADD MISTAKE | Chased late | get in before the move | Latest: 12-03 BTCUSDT SHORT, chased after the drop
                DELETE #13
                #3 PRESENT
                新增 行情经验 ｜ 下跌 ｜ 中文词不认"""));

        assertThat(parsed.noUpdates()).isFalse();
        assertThat(parsed.ops()).containsExactly(
                new TraderReminders.Add(AiTraderReminder.KIND_MARKET, DOWN, "In a falling market, shorting the bounce went smoothly."),
                new TraderReminders.AddMistake("Chased late", "get in before the move", "12-03 BTCUSDT SHORT, chased after the drop"),
                new TraderReminders.Delete(13L),
                new TraderReminders.Judge(3L, PRESENT, null));
        assertThat(en(() -> parser.parse("【记忆更新】\n本期无更新"))).isNull();
    }
}
