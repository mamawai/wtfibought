package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.enums.AgentLang;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDate;
import java.time.LocalDateTime;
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
 * 行情经验的新增、改写、删除，写入满 7 天过期；trader 每轮只看它判断出的那几种行情的行情经验，毛病每轮都看；全文不分行情全列。
 * 库是 mock 的：每次落改动前按那一刻库里的样子给行，断言看写进库的值
 */
@InLang(AgentLang.ZH)
class TraderRemindersTest {

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderReminder.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
    }

    private final AiTraderReminderMapper mapper = mock(AiTraderReminderMapper.class);
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final TraderReminders reminders = new TraderReminders(mapper, traderMapper);

    /** 一条在用的行情经验，新加坡时间 12-04 中午写入的（记在 12-03 那一天） */
    private static AiTraderReminder market(long id, String regime, String text) {
        AiTraderReminder r = new AiTraderReminder();
        r.setId(id);
        r.setKind(AiTraderReminder.KIND_MARKET);
        r.setRegime(regime);
        r.setText(text);
        r.setStatus(AiTraderReminder.STATUS_ACTIVE);
        r.setCreatedAt(DbTime.localOf(LocalDateTime.parse("2026-12-04T12:00:00").atZone(SGT.ZONE).toInstant().toEpochMilli()));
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
        return reminders.apply(7L, 1, 900L, LocalDate.parse(day), List.of(ops));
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
     * 还有：最后一段是出现、又是接着的日子就延到这一天，带了经过就换上；中间隔了没判的日子，新开一段出现；
     * 没有：新开一段正常；没碰到：不写库；正常之后又还有：新开一段出现，没带经过的不动经过
     */
    @Test
    void verdictsExtendOrOpenSpans() {
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]"));
        assertThat(apply("2026-12-04", judge(3L, PRESENT, "12-04 ZECUSDT 做空，跌完才追"))).containsExactly("- #3 追晚了：这一期还有");

        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]"));
        assertThat(apply("2026-12-05", judge(3L, PRESENT, null))).containsExactly("- #3 追晚了：这一期还有");

        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_04 + "]"));
        assertThat(apply("2026-12-05", judge(3L, ABSENT, null))).containsExactly("- #3 追晚了：这一期没有");

        String cleared = "[" + SEEN_01_04 + ",{\"state\":\"CLEAR\",\"from\":\"2026-12-05\",\"to\":\"2026-12-06\"}]";
        stored(mistake(3L, AiTraderReminder.STATUS_ACTIVE, cleared));
        assertThat(apply("2026-12-08", judge(3L, NO_TRADE, null))).isEmpty();
        assertThat(apply("2026-12-08", judge(3L, PRESENT, null))).containsExactly("- #3 追晚了：这一期还有");

        List<LambdaUpdateWrapper<AiTraderReminder>> up = updates(4);
        assertThat(up.get(0).getParamNameValuePairs()).containsValues("[" + SEEN_01_04 + "]", "12-04 ZECUSDT 做空，跌完才追", 900L);
        assertThat(up.get(1).getParamNameValuePairs()).containsValue(
                "[" + SEEN_01_03 + ",{\"state\":\"SEEN\",\"from\":\"2026-12-05\",\"to\":\"2026-12-05\"}]");
        assertThat(up.get(2).getParamNameValuePairs()).containsValue(
                "[" + SEEN_01_04 + ",{\"state\":\"CLEAR\",\"from\":\"2026-12-05\",\"to\":\"2026-12-05\"}]");
        assertThat(up.get(3).getParamNameValuePairs()).containsValue(
                cleared.substring(0, cleared.length() - 1) + ",{\"state\":\"SEEN\",\"from\":\"2026-12-08\",\"to\":\"2026-12-08\"}]");
        assertThat(up.get(3).getSqlSet()).doesNotContain("latest_case");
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
        reminders.expire(t, LocalDate.parse("2026-12-10"));
        verify(mapper, never()).update(isNull(), any());
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> written = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper).update(isNull(), written.capture());

        // 那一列已经是现在的全文：不写
        t.setMemory(written.getValue().getParamNameValuePairs().values().stream()
                .filter(String.class::isInstance).map(String.class::cast).findFirst().orElseThrow());
        reminders.expire(t, LocalDate.parse("2026-12-10"));
        verify(traderMapper).update(isNull(), any());

        // 过期：标出来，全文里没有它了，重写
        when(mapper.selectList(any())).thenReturn(List.of(active),
                List.of(mistake(3L, AiTraderReminder.STATUS_EXPIRED, "[" + SEEN_01_03 + "]")));
        reminders.expire(t, LocalDate.parse("2026-12-11"));
        LambdaUpdateWrapper<AiTraderReminder> expired = updates(1).getFirst();
        assertThat(expired.getParamNameValuePairs()).containsValue(AiTraderReminder.STATUS_EXPIRED);
        assertThat(expired.getSqlSet()).doesNotContain("updated_review_id");
        verify(traderMapper, times(2)).update(isNull(), any());
    }

    /**
     * 新增行情经验和毛病（毛病从这一天出现记起），改写、删除行情经验；
     * 改写、删除对的是毛病或者本局没有的编号，判定对的是行情经验，都丢掉
     */
    @Test
    void addRewriteDeleteAndDropWhatDoesNotFit() {
        AiTraderReminder old = market(1L, "DOWN", "下跌行情里：旧的一条。");
        AiTraderReminder gone = market(2L, "RANGE", "震荡行情里：要删的一条。");
        AiTraderReminder m = mistake(3L, AiTraderReminder.STATUS_ACTIVE, "[" + SEEN_01_03 + "]");
        when(mapper.selectList(any())).thenReturn(List.of(old, gone, m));

        List<String> changes = apply("2026-12-04",
                new TraderReminders.Add(UP, "上涨行情里：12-03 ETHUSDT 多，等回踩才接，后来到了目标。"),
                new TraderReminders.AddMistake("止损太窄", "止损放在正常波动之外", "12-03 BTCUSDT 做多，刚进去就被扫掉"),
                new TraderReminders.Rewrite(1L, DOWN, "下跌行情里：改写后的一条。"),
                new TraderReminders.Delete(2L),
                new TraderReminders.Rewrite(3L, DOWN, "毛病不许改写"),
                new TraderReminders.Delete(99L),
                judge(1L, PRESENT, null));

        assertThat(changes).containsExactly(
                "- 新增行情经验（上涨行情）：上涨行情里：12-03 ETHUSDT 多，等回踩才接，后来到了目标。",
                "- 新增毛病：止损太窄：止损放在正常波动之外",
                "- 改写 #1（下跌行情）：下跌行情里：改写后的一条。",
                "- 删除 #2：震荡行情里：要删的一条。");
        ArgumentCaptor<AiTraderReminder> inserted = ArgumentCaptor.forClass(AiTraderReminder.class);
        verify(mapper, times(2)).insert(inserted.capture());
        AiTraderReminder experience = inserted.getAllValues().get(0);
        assertThat(experience.getKind()).isEqualTo(AiTraderReminder.KIND_MARKET);
        assertThat(experience.getRegime()).isEqualTo("UP");
        assertThat(experience.getCreatedReviewId()).isEqualTo(900L);
        AiTraderReminder added = inserted.getAllValues().get(1);
        assertThat(added.getKind()).isEqualTo(AiTraderReminder.KIND_MISTAKE);
        assertThat(added.getRegime()).isNull();
        assertThat(added.getLatestCase()).isEqualTo("12-03 BTCUSDT 做多，刚进去就被扫掉");
        assertThat(added.getSpansJson()).isEqualTo("[{\"state\":\"SEEN\",\"from\":\"2026-12-04\",\"to\":\"2026-12-04\"}]");
        // 改写、删除各写一次库，都记上这次整理
        List<LambdaUpdateWrapper<AiTraderReminder>> up = updates(2);
        assertThat(up.get(0).getParamNameValuePairs()).containsValues("DOWN", "下跌行情里：改写后的一条。", 900L);
        assertThat(up.get(1).getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_DELETED, 900L);
    }

    /** 行情经验写入满 7 天过期：12-03 那一天写入的，到 12-09 还在，12-10 过期 */
    @Test
    void marketExperienceExpiresSevenDaysAfterItWasWritten() {
        when(mapper.selectList(any())).thenReturn(List.of(market(1L, "DOWN", "下跌行情里：旧的一条。")));
        assertThat(apply("2026-12-09")).isEmpty();
        assertThat(apply("2026-12-10")).containsExactly("- #1 写入满 7 天，不再提醒：下跌行情里：旧的一条。");

        assertThat(updates(1).getFirst().getParamNameValuePairs()).containsValues(AiTraderReminder.STATUS_EXPIRED, 900L);
    }

    /** 一局的记忆：三种行情的经验各一条，一条在用的毛病，一条过期的毛病 */
    private void stubMemory() {
        when(mapper.selectList(any())).thenReturn(List.of(
                market(1L, "DOWN", "下跌行情里：12-02 ZECUSDT 空，等反抽到前面跌破的位置才空，后来到了目标。"),
                market(2L, "UP", "上涨行情里：12-02 BTCUSDT 多，回踩不破才接，移损后被打掉又涨了一段。"),
                market(3L, "RANGE", "震荡行情里：12-03 ETHUSDT 多，冲到区间上沿追进去，随后回落止损。"),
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
     * 没判出行情的币不在映射里，不给。一条都给不出来返回 null
     */
    @Test
    void forWakeGivesMistakesAndOnlyTheJudgedRegimes() {
        stubMemory();
        Map<String, TraderReminders.Regime> regimes = new LinkedHashMap<>();
        regimes.put("BTCUSDT", DOWN);
        regimes.put("ETHUSDT", RANGE);
        regimes.put("ZECUSDT", DOWN);

        assertThat(reminders.forWake(trader(), regimes)).isEqualTo("""
                【经验提醒】这些是从你真做过的单子里整理出来的记忆，只是参考。先看盘，自己判断现在是什么行情，再看哪条用得上。

                行情经验

                按你在本轮看法块里写的 4h 方向和行情类型，BTCUSDT、ZECUSDT 归为下跌行情，下面是你在下跌行情里的经历，只是发生过的事；看法变了就不适用。
                - 下跌行情里：12-02 ZECUSDT 空，等反抽到前面跌破的位置才空，后来到了目标。

                按你在本轮看法块里写的 4h 方向和行情类型，ETHUSDT 归为震荡行情，下面是你在震荡行情里的经历，只是发生过的事；看法变了就不适用。
                - 震荡行情里：12-03 ETHUSDT 多，冲到区间上沿追进去，随后回落止损。

                自己的毛病
                - 追晚了：要提前埋伏
                  - 12-01 到 12-03 出现；12-04 正常。
                  - 最近一次：12-03 BTCUSDT 做空，跌了一大段才追""");

        when(mapper.selectList(any())).thenReturn(List.of(
                market(1L, "DOWN", "下跌行情里：……"),
                mistake(6L, AiTraderReminder.STATUS_EXPIRED, "[{\"state\":\"SEEN\",\"from\":\"2026-11-01\",\"to\":\"2026-11-02\"}]")));
        assertThat(reminders.forWake(trader(), Map.of("ETHUSDT", UP))).isNull();
    }

    /** 全文：在用的全列、不分行情挑，按下跌、上涨、震荡排；写回 ai_trader.memory */
    @Test
    void writeMemoryListsEveryActiveEntry() {
        stubMemory();

        String all = """
                【经验提醒】从真做过的单子里整理出来的记忆。trader 每轮先判断各币是什么行情，只看对应那种行情的行情经验；自己的毛病每轮都看。

                行情经验

                下跌行情：
                - 下跌行情里：12-02 ZECUSDT 空，等反抽到前面跌破的位置才空，后来到了目标。

                上涨行情：
                - 上涨行情里：12-02 BTCUSDT 多，回踩不破才接，移损后被打掉又涨了一段。

                震荡行情：
                - 震荡行情里：12-03 ETHUSDT 多，冲到区间上沿追进去，随后回落止损。

                自己的毛病
                - 追晚了：要提前埋伏
                  - 12-01 到 12-03 出现；12-04 正常。
                  - 最近一次：12-03 BTCUSDT 做空，跌了一大段才追""";
        assertThat(reminders.writeMemory(trader())).isEqualTo(all);
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> up = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper).update(isNull(), up.capture());
        assertThat(up.getValue().getSqlSet()).contains("memory");
        assertThat(up.getValue().getParamNameValuePairs()).containsValue(all);
    }
}
