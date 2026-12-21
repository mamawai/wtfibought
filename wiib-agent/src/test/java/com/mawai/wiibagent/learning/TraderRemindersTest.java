package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.enums.AgentLang;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.learning.TraderReminders.Regime.DOWN;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.RANGE;
import static com.mawai.wiibagent.learning.TraderReminders.Regime.UP;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.ABSENT;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.NO_TRADE;
import static com.mawai.wiibagent.learning.TraderReminders.Verdict.PRESENT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 经验提醒：毛病的时间段由代码按三选一的判定记、最后一次出现 7 天以前就过期（没素材那天也看）、过期后又出现回到在用；
 * 行情经验的新增、改写、删除；trader 每轮只看它判断出的那几种行情的行情经验，毛病每轮都看；全文不分行情全列。
 * 库是 mock 的：每次落改动前按那一刻库里的样子给行，断言看写进库的值
 */
class TraderRemindersTest {

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderReminder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
    }

    private final PromptCatalog prompts = new PromptCatalog();
    private final AiTraderReminderMapper mapper = mock(AiTraderReminderMapper.class);
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final TraderReminders reminders = new TraderReminders(mapper, traderMapper, prompts);

    private static AiTraderReminder market(long id, String kind, String regime, String text) {
        AiTraderReminder r = new AiTraderReminder();
        r.setId(id);
        r.setKind(kind);
        r.setRegime(regime);
        r.setText(text);
        r.setStatus(AiTraderReminder.STATUS_ACTIVE);
        return r;
    }

    private static AiTraderReminder mistake(long id, String status, String spansJson) {
        AiTraderReminder r = new AiTraderReminder();
        r.setId(id);
        r.setKind(AiTraderReminder.KIND_MISTAKE);
        r.setTitle("追晚了");
        r.setText("要提前埋伏");
        r.setLatestCase("12-03 BTCUSDT 做空，跌了一大段才追");
        r.setSpansJson(spansJson);
        r.setStatus(status);
        return r;
    }

    /** 库里此刻只有这一条毛病 */
    private void stored(AiTraderReminder r) {
        when(mapper.selectList(any())).thenReturn(List.of(r));
    }

    private static TraderReminders.Judge judge(long id, TraderReminders.Verdict verdict, String latestCase) {
        return new TraderReminders.Judge(id, verdict, latestCase);
    }

    private List<String> apply(String day, TraderReminders.Op... ops) {
        return reminders.apply(7L, 1, 900L, LocalDate.parse(day), List.of(ops), AgentLang.ZH);
    }

    /** 按先后写进库的 n 次 update */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<LambdaUpdateWrapper<AiTraderReminder>> updates(int n) {
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderReminder>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(mapper, times(n)).update(isNull(), up.capture());
        return up.getAllValues();
    }

    private static final String SEEN_01_03 = "{\"state\":\"SEEN\",\"from\":\"2026-12-01\",\"to\":\"2026-12-03\"}";
    private static final String SEEN_01_04 = "{\"state\":\"SEEN\",\"from\":\"2026-12-01\",\"to\":\"2026-12-04\"}";

    /**
     * 还有：最后一段是出现就延到这一天，带了经过就换上；没有：新开一段正常；没碰到：不写库；
     * 正常之后又还有：新开一段出现，没带经过的不动经过
     */
    @Test
    void verdictsExtendOrOpenSpans() {
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]"));
        assertThat(apply("2026-12-04", judge(3L, PRESENT, "12-04 ZECUSDT 做空，跌完才追"))).containsExactly("- #3 追晚了：这一期还有");

        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_04 + "]"));
        assertThat(apply("2026-12-05", judge(3L, ABSENT, null))).containsExactly("- #3 追晚了：这一期没有");

        String cleared = "[" + SEEN_01_04 + ",{\"state\":\"CLEAR\",\"from\":\"2026-12-05\",\"to\":\"2026-12-06\"}]";
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, cleared));
        assertThat(apply("2026-12-08", judge(3L, NO_TRADE, null))).isEmpty();
        assertThat(apply("2026-12-08", judge(3L, PRESENT, null))).containsExactly("- #3 追晚了：这一期还有");

        List<LambdaUpdateWrapper<AiTraderReminder>> up = updates(3);
        assertThat(up.get(0).getParamNameValuePairs()).containsValues("[" + SEEN_01_04 + "]", "12-04 ZECUSDT 做空，跌完才追", 900L);
        assertThat(up.get(1).getParamNameValuePairs()).containsValue(
                "[" + SEEN_01_04 + ",{\"state\":\"CLEAR\",\"from\":\"2026-12-05\",\"to\":\"2026-12-05\"}]");
        assertThat(up.get(2).getParamNameValuePairs()).containsValue(
                cleared.substring(0, cleared.length() - 1) + ",{\"state\":\"SEEN\",\"from\":\"2026-12-08\",\"to\":\"2026-12-08\"}]");
        assertThat(up.get(2).getSqlSet()).doesNotContain("latest_case");
    }

    /** 同一天整理了两次、判得不一样：这一天算出现。先还有后没有的不动；先没有后还有的，把这一天从正常那段里拿出来 */
    @Test
    void sameDayJudgedTwiceCountsAsSeen() {
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_04 + "]"));
        assertThat(apply("2026-12-04", judge(3L, ABSENT, null))).isEmpty();
        verify(mapper, never()).update(isNull(), any());

        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + ","
                + "{\"state\":\"CLEAR\",\"from\":\"2026-12-04\",\"to\":\"2026-12-06\"}]"));
        assertThat(apply("2026-12-06", judge(3L, PRESENT, null))).containsExactly("- #3 追晚了：这一期还有");
        assertThat(updates(1).getFirst().getParamNameValuePairs()).containsValue("[" + SEEN_01_03 + ","
                + "{\"state\":\"CLEAR\",\"from\":\"2026-12-04\",\"to\":\"2026-12-05\"},"
                + "{\"state\":\"SEEN\",\"from\":\"2026-12-06\",\"to\":\"2026-12-06\"}]");
    }

    /** 最后一次出现正好 7 天前的还在用，再过一天过期；过期的判没有不认，判还有回到在用、新开一段出现 */
    @Test
    void mistakeExpiresAfterSevenDaysAndRevivesWhenSeenAgain() {
        String spans = "[" + SEEN_01_03 + ",{\"state\":\"CLEAR\",\"from\":\"2026-12-04\",\"to\":\"2026-12-09\"}]";
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, spans));
        assertThat(apply("2026-12-10")).isEmpty();
        assertThat(apply("2026-12-11")).containsExactly("- #3 追晚了：最后一次出现在 12-03，之后超过 7 天没再出现，不再提醒");

        stored(mistake(3L, AiTraderReminder.STATUS_EXPIRED, spans));
        assertThat(apply("2026-12-12", judge(3L, ABSENT, null))).isEmpty();
        assertThat(apply("2026-12-13", judge(3L, PRESENT, "12-13 BTCUSDT 做多，涨完才追")))
                .containsExactly("- #3 追晚了：过期之后这一期又出现，重新提醒");

        List<LambdaUpdateWrapper<AiTraderReminder>> up = updates(2);
        assertThat(up.get(0).getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_EXPIRED, 900L);
        assertThat(up.get(1).getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_ACTIVE, "12-13 BTCUSDT 做多，涨完才追",
                spans.substring(0, spans.length() - 1) + ",{\"state\":\"SEEN\",\"from\":\"2026-12-13\",\"to\":\"2026-12-13\"}]");
    }

    /** 没素材那天：过期了就标出来（不记哪次整理记忆）；全文和 ai_trader.memory 里那份不一样才重写 */
    @Test
    void expireWithoutAReviewRewritesMemoryOnlyWhenItDiffers() {
        AiTraderReminder active = mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]");
        stored(active);
        AiTrader t = trader();
        // 那一列里是别的字：没有过期的也重写
        t.setMemory("别处写进来的字");
        reminders.expire(t, LocalDate.parse("2026-12-10"), AgentLang.ZH);
        verify(mapper, never()).update(isNull(), any());
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> written = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper).update(isNull(), written.capture());

        // 那一列已经是现在的全文：不写
        t.setMemory(written.getValue().getParamNameValuePairs().values().stream()
                .filter(String.class::isInstance).map(String.class::cast).findFirst().orElseThrow());
        reminders.expire(t, LocalDate.parse("2026-12-10"), AgentLang.ZH);
        verify(traderMapper).update(isNull(), any());

        // 过期：标出来，全文里没有它了，重写
        when(mapper.selectList(any())).thenReturn(List.of(active),
                List.of(mistake(3L, AiTraderReminder.STATUS_EXPIRED, "[" + SEEN_01_03 + "]")));
        reminders.expire(t, LocalDate.parse("2026-12-11"), AgentLang.ZH);
        LambdaUpdateWrapper<AiTraderReminder> expired = updates(1).getFirst();
        assertThat(expired.getParamNameValuePairs()).containsValue(AiTraderReminder.STATUS_EXPIRED);
        assertThat(expired.getSqlSet()).doesNotContain("updated_review_id");
        verify(traderMapper, times(2)).update(isNull(), any());
    }

    /**
     * 新增行情经验、没做的单子和毛病（毛病从这一天出现记起），改写、删除行情经验；
     * 改写、删除对的是毛病或者本局没有的编号，判定对的是行情经验，都丢掉
     */
    @Test
    void addRewriteDeleteAndDropWhatDoesNotFit() {
        AiTraderReminder old = market(1L, AiTraderReminder.KIND_MARKET, "DOWN", "下跌行情里：旧的一条。");
        AiTraderReminder gone = market(2L, AiTraderReminder.KIND_UNTAKEN, "RANGE", "想做没做：要删的一条。");
        AiTraderReminder m = mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]");
        when(mapper.selectList(any())).thenReturn(List.of(old, gone, m));

        List<String> changes = apply("2026-12-04",
                new TraderReminders.Add(AiTraderReminder.KIND_MARKET, UP, "上涨行情里：回踩不破再多比较顺。"),
                new TraderReminders.Add(AiTraderReminder.KIND_UNTAKEN, RANGE, "想做没做、后来到了目标：12-03 ETHUSDT 做多。"),
                new TraderReminders.AddMistake("止损太窄", "止损放在正常波动之外", "12-03 BTCUSDT 做多，刚进去就被扫掉"),
                new TraderReminders.Rewrite(1L, DOWN, "下跌行情里：改写后的一条。"),
                new TraderReminders.Delete(2L),
                new TraderReminders.Rewrite(3L, DOWN, "毛病不许改写"),
                new TraderReminders.Delete(99L),
                judge(1L, PRESENT, null));

        assertThat(changes).containsExactly(
                "- 新增行情经验（上涨行情）：上涨行情里：回踩不破再多比较顺。",
                "- 新增没做的单子（震荡行情）：想做没做、后来到了目标：12-03 ETHUSDT 做多。",
                "- 新增毛病：止损太窄：止损放在正常波动之外",
                "- 改写 #1（下跌行情）：下跌行情里：改写后的一条。",
                "- 删除 #2：想做没做：要删的一条。");
        ArgumentCaptor<AiTraderReminder> inserted = ArgumentCaptor.forClass(AiTraderReminder.class);
        verify(mapper, times(3)).insert(inserted.capture());
        AiTraderReminder untaken = inserted.getAllValues().get(1);
        assertThat(untaken.getKind()).isEqualTo(AiTraderReminder.KIND_UNTAKEN);
        assertThat(untaken.getRegime()).isEqualTo("RANGE");
        assertThat(untaken.getCreatedReviewId()).isEqualTo(900L);
        AiTraderReminder added = inserted.getAllValues().get(2);
        assertThat(added.getKind()).isEqualTo(AiTraderReminder.KIND_MISTAKE);
        assertThat(added.getRegime()).isNull();
        assertThat(added.getLatestCase()).isEqualTo("12-03 BTCUSDT 做多，刚进去就被扫掉");
        assertThat(added.getSpansJson()).isEqualTo("[{\"state\":\"SEEN\",\"from\":\"2026-12-04\",\"to\":\"2026-12-04\"}]");
        // 改写、删除各写一次库，都记上这次整理
        List<LambdaUpdateWrapper<AiTraderReminder>> up = updates(2);
        assertThat(up.get(0).getParamNameValuePairs()).containsValues("DOWN", "下跌行情里：改写后的一条。", 900L);
        assertThat(up.get(1).getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_DELETED, 900L);
    }

    /** 一局的记忆：三种行情的经验各一条，一条没做的单子，一条在用的毛病，一条过期的毛病 */
    private void stubMemory() {
        when(mapper.selectList(any())).thenReturn(List.of(
                market(1L, AiTraderReminder.KIND_MARKET, "DOWN", "下跌行情里：等反抽到前面跌破的位置再空比较顺。不是下跌行情时，别把反抽当成空的机会。"),
                market(2L, AiTraderReminder.KIND_MARKET, "UP", "上涨行情里：回踩不破再多比较顺。不是上涨行情时，回踩可能就是开始跌。"),
                market(3L, AiTraderReminder.KIND_MARKET, "RANGE", "震荡行情里：冲到区间上沿先别追。不是震荡行情时，冲过上沿可能就一路走了。"),
                market(4L, AiTraderReminder.KIND_UNTAKEN, "DOWN", "想做没做、后来到了目标：12-02 ZECUSDT 做空。"),
                mistake(5L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + ","
                        + "{\"state\":\"CLEAR\",\"from\":\"2026-12-04\",\"to\":\"2026-12-04\"}]"),
                mistake(6L, AiTraderReminder.STATUS_EXPIRED, "[{\"state\":\"SEEN\",\"from\":\"2026-11-01\",\"to\":\"2026-11-02\"}]")));
    }

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        return t;
    }

    /**
     * 一轮里：毛病（过期的不算）每轮都给；行情经验只给判断出来的行情，按行情分组、写明它把哪几个币判成这种行情；
     * 没判出行情的币不在映射里，不给。没做的单子另起一块。一条都给不出来返回 null
     */
    @Test
    void forWakeGivesMistakesAndOnlyTheJudgedRegimes() {
        stubMemory();
        Map<String, TraderReminders.Regime> regimes = new LinkedHashMap<>();
        regimes.put("BTCUSDT", DOWN);
        regimes.put("ETHUSDT", RANGE);
        regimes.put("ZECUSDT", DOWN);

        assertThat(reminders.forWake(trader(), regimes, AgentLang.ZH)).isEqualTo("""
                【经验提醒】这些是从你真做过的单子里整理出来的记忆，只是参考。先看盘，自己判断现在是什么行情，再看哪条用得上。

                行情经验

                按你在本轮看法块里写的 4h 方向和行情类型，BTCUSDT、ZECUSDT 归为下跌行情，下面这些只在下跌行情里用；看法变了就不适用。
                - 下跌行情里：等反抽到前面跌破的位置再空比较顺。不是下跌行情时，别把反抽当成空的机会。

                按你在本轮看法块里写的 4h 方向和行情类型，ETHUSDT 归为震荡行情，下面这些只在震荡行情里用；看法变了就不适用。
                - 震荡行情里：冲到区间上沿先别追。不是震荡行情时，冲过上沿可能就一路走了。

                自己的毛病
                - 追晚了：要提前埋伏
                  - 12-01 到 12-03 出现；12-04 正常。
                  - 最近一次：12-03 BTCUSDT 做空，跌了一大段才追

                【没做的单子】这些是你当时想做、但没真做的单子（影子单）整理的。它们从来没有真成交过，结果是模拟盘算出来的，只是你自己的猜测，分量比上面真做过的经验低。同样先看盘判断是什么行情，再看哪条用得上。

                按你在本轮看法块里写的 4h 方向和行情类型，BTCUSDT、ZECUSDT 归为下跌行情，下面这些只在下跌行情里用；看法变了就不适用。
                - 想做没做、后来到了目标：12-02 ZECUSDT 做空。""");

        when(mapper.selectList(any())).thenReturn(List.of(
                market(1L, AiTraderReminder.KIND_MARKET, "DOWN", "下跌行情里：……"),
                mistake(6L, AiTraderReminder.STATUS_EXPIRED, "[{\"state\":\"SEEN\",\"from\":\"2026-11-01\",\"to\":\"2026-11-02\"}]")));
        assertThat(reminders.forWake(trader(), Map.of("ETHUSDT", UP), AgentLang.ZH)).isNull();
    }

    /** 全文：在用的全列、不分行情挑，按下跌、上涨、震荡排；写回 ai_trader.memory */
    @Test
    void writeMemoryListsEveryActiveEntry() {
        stubMemory();

        String all = """
                【经验提醒】从真做过的单子里整理出来的记忆。trader 每轮先判断各币是什么行情，只看对应那种行情的行情经验；自己的毛病每轮都看。

                行情经验

                下跌行情：
                - 下跌行情里：等反抽到前面跌破的位置再空比较顺。不是下跌行情时，别把反抽当成空的机会。

                上涨行情：
                - 上涨行情里：回踩不破再多比较顺。不是上涨行情时，回踩可能就是开始跌。

                震荡行情：
                - 震荡行情里：冲到区间上沿先别追。不是震荡行情时，冲过上沿可能就一路走了。

                自己的毛病
                - 追晚了：要提前埋伏
                  - 12-01 到 12-03 出现；12-04 正常。
                  - 最近一次：12-03 BTCUSDT 做空，跌了一大段才追

                【没做的单子】从影子单整理的：没有真成交过，结果是模拟盘算的，分量比真做过的低；trader 同样只看对应行情的那部分。

                下跌行情：
                - 想做没做、后来到了目标：12-02 ZECUSDT 做空。""";
        assertThat(reminders.writeMemory(trader(), AgentLang.ZH)).isEqualTo(all);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper).update(isNull(), up.capture());
        assertThat(up.getValue().getSqlSet()).contains("memory");
        assertThat(up.getValue().getParamNameValuePairs()).containsValue(all);
    }
}
