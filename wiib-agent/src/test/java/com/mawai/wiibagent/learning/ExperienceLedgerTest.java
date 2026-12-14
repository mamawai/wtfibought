package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderExperienceGroupMapper;
import com.mawai.wiibagent.mapper.AiTraderExperienceMapper;
import com.mawai.wiibagent.mapper.AiTraderExperienceTradeMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderExperience;
import com.mawai.wiibcommon.entity.AiTraderExperienceGroup;
import com.mawai.wiibcommon.entity.AiTraderExperienceTrade;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.mawai.wiibcommon.entity.AiTraderExperience.DIR_EXECUTION;
import static com.mawai.wiibcommon.entity.AiTraderExperience.DIR_OPPORTUNITY;
import static com.mawai.wiibcommon.entity.AiTraderExperience.DIR_RESTRICTION;
import static com.mawai.wiibcommon.entity.AiTraderExperience.KIND_FINDING;
import static com.mawai.wiibcommon.entity.AiTraderExperience.KIND_GAP;
import static com.mawai.wiibcommon.entity.AiTraderExperience.KIND_HYPOTHESIS;
import static com.mawai.wiibcommon.entity.AiTraderExperience.KIND_RULE;
import static com.mawai.wiibcommon.entity.AiTraderExperience.STATUS_ACTIVE;
import static com.mawai.wiibcommon.entity.AiTraderExperience.STATUS_RETIRED;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_BROKEN;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_KEPT;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_MISCITED;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_UNDER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 账本的记账规则：归类逐笔记、标记对种类、编号只认本期；转正、降级看当前段的账、只判本篇有新单子记进名下的，
 * 闲置满 10 篇退役、本期没有已了结单子的复盘不数；新增带单子与来源、上限丢弃、删除只对假设和执行缺口；
 * 渲染、带新局与引用计数。写库按列。名下单子行默认是之前那篇复盘（90）记的，这篇复盘是 100
 */
class ExperienceLedgerTest {

    @BeforeAll
    static void initTableInfoCache() {
        for (Class<?> c : List.of(AiTraderExperience.class, AiTraderExperienceTrade.class, AiTraderExperienceGroup.class,
                AiTrader.class)) {
            TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), c);
        }
    }

    /** 某一轮开跑的时刻 */
    private static final long ROUND = 1795442400000L;
    private static final long MIN = 60_000L;

    /** 本期两笔：42 赚，开它的那一轮跑了 14 分钟；43 亏，认不出是哪一轮开的 */
    private static final Map<Long, ExperienceLedger.PeriodTrade> TRADES = Map.of(
            42L, new ExperienceLedger.PeriodTrade(new BigDecimal("12.50"), LocalDate.of(2026, 11, 10), ROUND, ROUND + 14 * MIN),
            43L, new ExperienceLedger.PeriodTrade(new BigDecimal("-3.00"), LocalDate.of(2026, 11, 11), null, null));

    private final AiTraderExperienceMapper expMapper = mock(AiTraderExperienceMapper.class);
    private final AiTraderExperienceTradeMapper tradeMapper = mock(AiTraderExperienceTradeMapper.class);
    private final AiTraderExperienceGroupMapper groupMapper = mock(AiTraderExperienceGroupMapper.class);
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    /** 进过每日反思的影子单；不设就是一张都没有 */
    private final TraderShadowStore shadowStore = mock(TraderShadowStore.class);
    private final ExperienceLedger ledger = new ExperienceLedger(expMapper, tradeMapper, groupMapper, traderMapper, planStore,
            shadowStore, new PromptCatalog());

    // ==================== 归类 ====================

    /** 归类逐笔记下：挂在这篇复盘上，净盈亏、平仓日和开仓那一轮取本期单子，段号取条目当前的段；引用不符也记一行 */
    @Test
    void classifyRecordsEachTrade() {
        AiTraderExperience rule = exp(5L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT");
        rule.setSegmentNo(2);
        when(expMapper.selectById(5L)).thenReturn(rule);
        when(expMapper.selectById(6L)).thenReturn(exp(6L, KIND_HYPOTHESIS, DIR_RESTRICTION, null));

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.Classify(5L, List.of(mark(MARK_UNDER, 42L), mark(MARK_MISCITED, 43L))),
                new ExperienceLedger.Classify(6L, List.of(mark(MARK_MISCITED, 42L)))), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(2);
        ArgumentCaptor<AiTraderExperienceTrade> rows = ArgumentCaptor.forClass(AiTraderExperienceTrade.class);
        verify(tradeMapper, times(3)).insertIgnore(rows.capture());
        AiTraderExperienceTrade first = rows.getAllValues().getFirst();
        assertThat(first.getExperienceId()).isEqualTo(5L);
        assertThat(first.getPositionId()).isEqualTo(42L);
        assertThat(first.getReviewId()).isEqualTo(100L);
        assertThat(first.getMark()).isEqualTo(MARK_UNDER);
        assertThat(first.getNet()).isEqualByComparingTo("12.50");
        assertThat(first.getClosedDay()).isEqualTo(LocalDate.of(2026, 11, 10));
        assertThat(first.getOpenRoundFrom()).isEqualTo(ROUND);
        assertThat(first.getOpenRoundTo()).isEqualTo(ROUND + 14 * MIN);
        assertThat(first.getSegmentNo()).isEqualTo(2);
        assertThat(rows.getAllValues()).extracting(AiTraderExperienceTrade::getMark)
                .containsExactly(MARK_UNDER, MARK_MISCITED, MARK_MISCITED);
    }

    /** 整行丢弃：标记用错种类、有一笔不在本期、发现、同一条的第二行；丢的那几行一笔都不记 */
    @Test
    void classifyDropsTheWholeLineWhenAnyPartIsWrong() {
        when(expMapper.selectById(5L)).thenReturn(exp(5L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT"));
        when(expMapper.selectById(6L)).thenReturn(exp(6L, KIND_GAP, DIR_EXECUTION, null));
        when(expMapper.selectById(8L)).thenReturn(exp(8L, KIND_FINDING, DIR_EXECUTION, null));
        when(expMapper.selectById(9L)).thenReturn(exp(9L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null));

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                // 假设用了守
                new ExperienceLedger.Classify(5L, List.of(mark(MARK_UNDER, 42L), mark(MARK_KEPT, 43L))),
                // 同一条的第二行：头一行丢了也不再认
                new ExperienceLedger.Classify(5L, List.of(mark(MARK_UNDER, 42L))),
                // 执行缺口用了名下
                new ExperienceLedger.Classify(6L, List.of(mark(MARK_UNDER, 42L))),
                // 发现不归类
                new ExperienceLedger.Classify(8L, List.of(mark(MARK_UNDER, 42L))),
                // 99 不在本期
                new ExperienceLedger.Classify(9L, List.of(mark(MARK_UNDER, 42L), mark(MARK_UNDER, 99L)))), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isZero();
        assertThat(r.dropped()).isEqualTo(5);
        verify(tradeMapper, never()).insertIgnore(any());
    }

    /** 「无」：条目对就算生效，一笔都不记 */
    @Test
    void noneIsAppliedWithoutRecordingAnything() {
        when(expMapper.selectById(5L)).thenReturn(exp(5L, KIND_RULE, DIR_EXECUTION, null));

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.Classify(5L, List.of())), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(1);
        verify(tradeMapper, never()).insertIgnore(any());
    }

    // ==================== 新增 / 发现 / 删除 ====================

    /** 新增只看合不合法，条数没有上限：同一单子类型已有 3 条、限制型已有 2 条，照样加得进去 */
    @Test
    void addValidatesButHasNoCap() {
        List<AiTraderExperience> actives = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            actives.add(exp(10L + i, KIND_HYPOTHESIS, DIR_EXECUTION, "PULLBACK"));
        }
        actives.add(exp(20L, KIND_HYPOTHESIS, DIR_RESTRICTION, "BREAKOUT"));
        actives.add(exp(21L, KIND_RULE, DIR_RESTRICTION, null));
        when(expMapper.selectList(any())).thenReturn(actives);

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                // 同类已有 3 条
                add("PULLBACK", AiTraderExperience.SLOT_ENTRY, DIR_EXECUTION, "x", "e"),
                // 限制型已有 2 条
                add("BREAKOUT", AiTraderExperience.SLOT_RISK, DIR_RESTRICTION, "x", "e"),
                // playType 不合法
                add("MOON", AiTraderExperience.SLOT_ENTRY, DIR_OPPORTUNITY, "x", "e"),
                // 没证据
                add("BREAKOUT", AiTraderExperience.SLOT_ENTRY, DIR_OPPORTUNITY, "x", " "),
                // 持仓途中怎么处理的格子不收
                add("BREAKOUT", AiTraderExperience.SLOT_FAIL_DEF, DIR_EXECUTION, "2 根 1h 收不出新高即判失败", "ETH 09:32"),
                add(null, AiTraderExperience.SLOT_PROFIT_HANDLE, DIR_EXECUTION, "浮盈 1R 后止损挪到成本", "SOL 23:33"),
                // 合法：执行缺口格子 → GAP，正文截到 80 字
                add("BREAKOUT", AiTraderExperience.SLOT_EXEC, DIR_EXECUTION, "止".repeat(100), "SOL 10-05 0.58% < 1.0%"),
                // 合法：普通假设
                add("breakout", AiTraderExperience.SLOT_ENTRY, DIR_OPPORTUNITY, "回踩前高不破再挂多", "ETH 09:32")),
                AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(4);
        assertThat(r.dropped()).isEqualTo(4);
        ArgumentCaptor<AiTraderExperience> cap = ArgumentCaptor.forClass(AiTraderExperience.class);
        verify(expMapper, times(4)).insert(cap.capture());
        assertThat(cap.getAllValues()).extracting(AiTraderExperience::getPlayType, AiTraderExperience::getDirection)
                .startsWith(tuple("PULLBACK", DIR_EXECUTION), tuple("BREAKOUT", DIR_RESTRICTION));
        AiTraderExperience gap = cap.getAllValues().get(2);
        assertThat(gap.getKind()).isEqualTo(KIND_GAP);
        assertThat(gap.getText()).hasSize(80);
        assertThat(gap.getCreatedReviewId()).isEqualTo(100L);
        assertThat(gap.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(gap.getSegmentNo()).isZero();
        assertThat(gap.getIdleReviews()).isZero();
        AiTraderExperience hyp = cap.getAllValues().get(3);
        assertThat(hyp.getKind()).isEqualTo(KIND_HYPOTHESIS);
        assertThat(hyp.getPlayType()).isEqualTo("BREAKOUT");
    }

    /** 新增带它末尾列的本期单子（假设带名下、执行缺口带守破）；来源是本局条目才记；标记用错、有一笔不在本期的整条不加 */
    @Test
    void addRecordsItsTradesAndOnlyASourceFromThisRound() {
        when(expMapper.selectList(any())).thenReturn(new ArrayList<>());
        when(expMapper.selectById(3L)).thenReturn(exp(3L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT"));
        AiTraderExperience lastRound = exp(4L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        lastRound.setRoundNo(0);
        when(expMapper.selectById(4L)).thenReturn(lastRound);
        long[] ids = {20L};
        when(expMapper.insert(any(AiTraderExperience.class))).thenAnswer(inv -> {
            ((AiTraderExperience) inv.getArgument(0)).setId(ids[0]++);
            return 1;
        });

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.Add("BREAKOUT", AiTraderExperience.SLOT_ENTRY, DIR_RESTRICTION,
                        "跌破颈线后不市价追", "HYPE 4 笔 -783", List.of(mark(MARK_UNDER, 42L)), 3L),
                new ExperienceLedger.Add(null, AiTraderExperience.SLOT_EXEC, DIR_EXECUTION,
                        "开仓设止损时 → 不小于 0.75 个 1h ATR", "43 只有 0.62", List.of(mark(MARK_BROKEN, 43L)), 4L),
                // 假设带了守
                new ExperienceLedger.Add("PULLBACK", AiTraderExperience.SLOT_ENTRY, DIR_OPPORTUNITY,
                        "x", "e", List.of(mark(MARK_KEPT, 42L)), null),
                // 99 不在本期
                new ExperienceLedger.Add("PULLBACK", AiTraderExperience.SLOT_ENTRY, DIR_OPPORTUNITY,
                        "x", "e", List.of(mark(MARK_UNDER, 99L)), null)), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(2);
        ArgumentCaptor<AiTraderExperience> added = ArgumentCaptor.forClass(AiTraderExperience.class);
        verify(expMapper, times(2)).insert(added.capture());
        assertThat(added.getAllValues().get(0).getSourceId()).isEqualTo(3L);
        assertThat(added.getAllValues().get(1).getKind()).isEqualTo(KIND_GAP);
        // 来源是上一局的条目，不记
        assertThat(added.getAllValues().get(1).getSourceId()).isNull();
        ArgumentCaptor<AiTraderExperienceTrade> rows = ArgumentCaptor.forClass(AiTraderExperienceTrade.class);
        verify(tradeMapper, times(2)).insertIgnore(rows.capture());
        assertThat(rows.getAllValues())
                .extracting(AiTraderExperienceTrade::getExperienceId, AiTraderExperienceTrade::getMark,
                        AiTraderExperienceTrade::getSegmentNo, AiTraderExperienceTrade::getReviewId)
                .containsExactly(tuple(20L, MARK_UNDER, 0, 100L), tuple(21L, MARK_BROKEN, 0, 100L));
    }

    /** 发现：正文与证据按语言上限截断 */
    @Test
    void findingIsCutToLanguageLimits() {
        when(expMapper.selectList(any())).thenReturn(new ArrayList<>());

        ledger.apply(7L, 1, 100L, List.of(new ExperienceLedger.Finding("长".repeat(300), "证".repeat(300))), AgentLang.ZH, TRADES);

        ArgumentCaptor<AiTraderExperience> cap = ArgumentCaptor.forClass(AiTraderExperience.class);
        verify(expMapper).insert(cap.capture());
        assertThat(cap.getValue().getKind()).isEqualTo(KIND_FINDING);
        assertThat(cap.getValue().getText()).hasSize(80);
        assertThat(cap.getValue().getEvidence()).hasSize(60);
    }

    /** 删除：没钉住的现役假设、执行缺口退役并记理由；规律、钉住的不动 */
    @Test
    void deleteRetiresUnpinnedHypothesesAndGaps() {
        AiTraderExperience hyp = exp(15L, KIND_HYPOTHESIS, DIR_EXECUTION, null);
        AiTraderExperience gap = exp(16L, KIND_GAP, DIR_EXECUTION, null);
        AiTraderExperience rule = exp(17L, KIND_RULE, DIR_EXECUTION, null);
        AiTraderExperience pinned = exp(18L, KIND_HYPOTHESIS, DIR_EXECUTION, null);
        pinned.setPinned(true);
        for (AiTraderExperience e : List.of(hyp, gap, rule, pinned)) {
            when(expMapper.selectById(e.getId())).thenReturn(e);
        }
        when(expMapper.selectList(any())).thenReturn(new ArrayList<>(List.of(hyp, gap, rule, pinned)));

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.Delete(15L, "与主人指令第五节重复"),
                new ExperienceLedger.Delete(16L, "指令里那条硬线已经删了"),
                new ExperienceLedger.Delete(17L, "不想要了"),
                new ExperienceLedger.Delete(18L, "重复")), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(2);
        assertThat(hyp.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(hyp.getRetireReason()).isEqualTo("与主人指令第五节重复");
        assertThat(hyp.getRetiredReviewId()).isEqualTo(100L);
        assertThat(gap.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(rule.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(pinned.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(updateSets()).anyMatch(s -> s.contains("status=") && s.contains("retire_reason="));
    }

    // ==================== 大类：建类 / 归入 / 改名 / 移出 / 删除类 ====================

    /**
     * 建类：列的条目都合格就建（重复的只算一次），挂在这篇复盘上；原来在别的大类里的改绑过来，那个大类空了就删掉；
     * 列的条目里有已转正的，大类直接算规律、从这篇另起一段，但不算自己按账转正的
     */
    @Test
    void newGroupFilesEntriesAndDeletesTheGroupItEmptied() {
        AiTraderExperienceGroup old = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperience moved = member(1L, 30L, DIR_RESTRICTION);
        AiTraderExperience loose = exp(2L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        when(expMapper.selectById(1L)).thenReturn(moved);
        when(expMapper.selectById(2L)).thenReturn(loose);
        when(groupMapper.selectById(30L)).thenReturn(old);
        when(groupMapper.insert(any(AiTraderExperienceGroup.class))).thenAnswer(inv -> {
            ((AiTraderExperienceGroup) inv.getArgument(0)).setId(40L);
            return 1;
        });

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.NewGroup("低 ADX 时不市价追空", List.of(1L, 2L, 1L))), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(1);
        ArgumentCaptor<AiTraderExperienceGroup> cap = ArgumentCaptor.forClass(AiTraderExperienceGroup.class);
        verify(groupMapper).insert(cap.capture());
        AiTraderExperienceGroup g = cap.getValue();
        assertThat(g).extracting(AiTraderExperienceGroup::getName, AiTraderExperienceGroup::getKind,
                        AiTraderExperienceGroup::getPromoted, AiTraderExperienceGroup::getDirection,
                        AiTraderExperienceGroup::getSegmentReviewId, AiTraderExperienceGroup::getCreatedReviewId,
                        AiTraderExperienceGroup::getStatus)
                .containsExactly("低 ADX 时不市价追空", KIND_RULE, false, DIR_RESTRICTION, 100L, 100L, STATUS_ACTIVE);
        assertThat(List.of(moved, loose)).allMatch(e -> e.getGroupId() == 40L);
        assertThat(updateSets()).filteredOn(s -> s.contains("group_id=")).hasSize(2);
        // 30 号里一条都不剩了
        verify(groupMapper).deleteById(30L);
    }

    /**
     * 建类、归入整行不认：方向不一样、执行缺口和假设混放、列了发现、条目挂在退役大类下面、一条都没列、没写类名；
     * 归入的大类已退役、是上一局的、和条目不是同一类
     */
    @Test
    void groupLinesAreDroppedWhenAnyEntryDoesNotFit() {
        AiTraderExperience restriction = exp(1L, KIND_HYPOTHESIS, DIR_RESTRICTION, null);
        AiTraderExperience opportunity = exp(2L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null);
        AiTraderExperience gap = exp(3L, KIND_GAP, DIR_RESTRICTION, null);
        AiTraderExperience finding = exp(4L, KIND_FINDING, DIR_RESTRICTION, null);
        AiTraderExperience orphan = member(5L, 31L, DIR_RESTRICTION);
        AiTraderExperienceGroup retired = group(31L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        retired.setStatus(STATUS_RETIRED);
        AiTraderExperienceGroup gaps = group(32L, KIND_GAP, DIR_RESTRICTION);
        AiTraderExperienceGroup lastRound = group(33L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        lastRound.setRoundNo(0);
        for (AiTraderExperience e : List.of(restriction, opportunity, gap, finding, orphan)) {
            when(expMapper.selectById(e.getId())).thenReturn(e);
        }
        for (AiTraderExperienceGroup g : List.of(retired, gaps, lastRound)) {
            when(groupMapper.selectById(g.getId())).thenReturn(g);
        }

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.NewGroup("x", List.of(1L, 2L)),
                new ExperienceLedger.NewGroup("x", List.of(1L, 3L)),
                new ExperienceLedger.NewGroup("x", List.of(1L, 4L)),
                new ExperienceLedger.NewGroup("x", List.of(1L, 5L)),
                new ExperienceLedger.NewGroup("x", List.of()),
                new ExperienceLedger.NewGroup(" ", List.of(1L)),
                new ExperienceLedger.MoveToGroup(31L, List.of(1L)),
                new ExperienceLedger.MoveToGroup(33L, List.of(1L)),
                new ExperienceLedger.MoveToGroup(32L, List.of(1L))), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isZero();
        assertThat(r.dropped()).isEqualTo(9);
        verify(groupMapper, never()).insert(any(AiTraderExperienceGroup.class));
        assertThat(updateSets()).isEmpty();
    }

    /** 归入：条目换到已有的大类；归进了已转正的条目，假设大类直接算规律，从这篇另起一段 */
    @Test
    void moveToGroupRebindsAndARuleMakesTheGroupARule() {
        AiTraderExperienceGroup g = group(30L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        AiTraderExperience rule = exp(1L, KIND_RULE, DIR_OPPORTUNITY, "PULLBACK");
        when(expMapper.selectById(1L)).thenReturn(rule);
        when(groupMapper.selectById(30L)).thenReturn(g);

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.MoveToGroup(30L, List.of(1L))), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(1);
        assertThat(rule.getGroupId()).isEqualTo(30L);
        assertThat(g.getKind()).isEqualTo(KIND_RULE);
        assertThat(g.getSegmentReviewId()).isEqualTo(100L);
        assertThat(groupUpdateSets()).anyMatch(s -> s.contains("kind=") && s.contains("segment_review_id="));
    }

    /**
     * 改名换类名，没写名字的不认；移出让条目退回没归类、闲置从头数，本来就没归类的不认，原来的大类空了就删掉；
     * 删除类只对没转正、没钉住的现役大类生效；删掉大类里最后一条条目，那条从大类里拿出来，大类也删掉
     */
    @Test
    void renameUngroupAndDeleteLeaveNoEmptyGroups() {
        AiTraderExperienceGroup renamed = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperienceGroup emptied = group(31L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperienceGroup rule = group(32L, KIND_RULE, DIR_RESTRICTION);
        AiTraderExperienceGroup pinned = group(33L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        pinned.setPinned(true);
        AiTraderExperienceGroup lastOne = group(34L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperience out = member(1L, 31L, DIR_RESTRICTION);
        out.setIdleReviews(6);
        AiTraderExperience last = member(2L, 34L, DIR_RESTRICTION);
        AiTraderExperience loose = exp(3L, KIND_HYPOTHESIS, DIR_RESTRICTION, null);
        for (AiTraderExperience e : List.of(out, last, loose)) {
            when(expMapper.selectById(e.getId())).thenReturn(e);
        }
        for (AiTraderExperienceGroup g : List.of(renamed, emptied, rule, pinned, lastOne)) {
            when(groupMapper.selectById(g.getId())).thenReturn(g);
        }

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.RenameGroup(30L, "低 ADX 或缩量时不市价追空"),
                new ExperienceLedger.RenameGroup(30L, " "),
                new ExperienceLedger.Ungroup(List.of(1L)),
                new ExperienceLedger.Ungroup(List.of(3L)),
                new ExperienceLedger.DeleteGroup(32L, "规律删不了"),
                new ExperienceLedger.DeleteGroup(33L, "钉住的删不了"),
                new ExperienceLedger.DeleteGroup(30L, "和类35 重复"),
                new ExperienceLedger.Delete(2L, "条件写错了")), AgentLang.ZH, TRADES);

        assertThat(r.applied()).isEqualTo(4);
        assertThat(renamed.getName()).isEqualTo("低 ADX 或缩量时不市价追空");
        assertThat(out.getGroupId()).isNull();
        assertThat(out.getIdleReviews()).isZero();
        verify(groupMapper).deleteById(31L);
        assertThat(List.of(rule, pinned)).allMatch(g -> STATUS_ACTIVE.equals(g.getStatus()));
        assertThat(renamed.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(renamed.getRetireReason()).isEqualTo("和类35 重复");
        assertThat(last.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(last.getGroupId()).isNull();
        verify(groupMapper).deleteById(34L);
    }

    /** 下面的条目都走了：主人钉住的大类留着，别的删掉 */
    @Test
    void emptiedGroupIsDeletedUnlessTheOwnerPinnedIt() {
        AiTraderExperienceGroup pinned = group(31L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        pinned.setPinned(true);
        AiTraderExperienceGroup plain = group(32L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        when(expMapper.selectById(1L)).thenReturn(member(1L, 31L, DIR_RESTRICTION));
        when(expMapper.selectById(2L)).thenReturn(member(2L, 32L, DIR_RESTRICTION));
        when(groupMapper.selectById(31L)).thenReturn(pinned);
        when(groupMapper.selectById(32L)).thenReturn(plain);

        ledger.apply(7L, 1, 100L, List.of(new ExperienceLedger.Ungroup(List.of(1L, 2L))), AgentLang.ZH, TRADES);

        verify(groupMapper).deleteById(32L);
        verify(groupMapper, never()).deleteById(31L);
    }

    /** 下面有主人钉住的条目，大类也算钉住：复盘删不掉 */
    @Test
    void groupHoldingAPinnedEntryCannotBeDeletedByTheReview() {
        AiTraderExperienceGroup g = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperience pinned = member(1L, 30L, DIR_RESTRICTION);
        pinned.setPinned(true);
        when(groupMapper.selectById(30L)).thenReturn(g);
        when(expMapper.selectList(any())).thenReturn(List.of(pinned));

        ExperienceLedger.Applied r = ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.DeleteGroup(30L, "重复")), AgentLang.ZH, TRADES);

        assertThat(r.dropped()).isEqualTo(1);
        assertThat(g.getStatus()).isEqualTo(STATUS_ACTIVE);
    }

    /**
     * 只因为归进了规律才算规律的大类，那条规律移出去、剩下的没有规律了，就退回假设、从这篇另起一段；
     * 自己按账转正过的大类不退
     */
    @Test
    void groupThatOnlyBorrowedARuleFallsBackWhenTheRuleLeaves() {
        AiTraderExperienceGroup borrowed = group(30L, KIND_RULE, DIR_RESTRICTION);
        AiTraderExperienceGroup earned = group(31L, KIND_RULE, DIR_RESTRICTION);
        earned.setPromoted(true);
        AiTraderExperience rule1 = exp(1L, KIND_RULE, DIR_RESTRICTION, null);
        rule1.setGroupId(30L);
        AiTraderExperience rule3 = exp(3L, KIND_RULE, DIR_RESTRICTION, null);
        rule3.setGroupId(31L);
        when(expMapper.selectById(1L)).thenReturn(rule1);
        when(expMapper.selectById(3L)).thenReturn(rule3);
        when(groupMapper.selectById(30L)).thenReturn(borrowed);
        when(groupMapper.selectById(31L)).thenReturn(earned);
        // 先是开头读现役，再依次是两个大类剩下的条目
        when(expMapper.selectList(any())).thenReturn(List.of(),
                List.of(member(2L, 30L, DIR_RESTRICTION)), List.of(member(4L, 31L, DIR_RESTRICTION)));

        ledger.apply(7L, 1, 100L, List.of(
                new ExperienceLedger.Ungroup(List.of(1L)),
                new ExperienceLedger.Ungroup(List.of(3L))), AgentLang.ZH, TRADES);

        assertThat(borrowed.getKind()).isEqualTo(KIND_HYPOTHESIS);
        assertThat(borrowed.getSegmentReviewId()).isEqualTo(100L);
        assertThat(earned.getKind()).isEqualTo(KIND_RULE);
        assertThat(rule1.getKind()).isEqualTo(KIND_RULE);
    }

    // ==================== 结账 ====================

    /**
     * 转正：入场条件、风险限制的假设，当前段名下满 5 笔、来自 3 个平仓日、合计站在它这边（机会型看正数、限制型看负数）；
     * 只差天数的、合计正好是 0 的、单子都在旧段的、持仓途中怎么处理那几个格子的不转。转正后另起一段。
     * 这几条本篇都有新单子记进名下
     */
    @Test
    void hypothesisPromotesOnFiveTradesThreeDaysAndNetOnItsSide() {
        AiTraderExperience opportunity = exp(1L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        opportunity.setSlot(AiTraderExperience.SLOT_ENTRY);
        AiTraderExperience restriction = exp(2L, KIND_HYPOTHESIS, DIR_RESTRICTION, "BREAKOUT");
        AiTraderExperience twoDays = exp(3L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "PULLBACK");
        AiTraderExperience flat = exp(4L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "PULLBACK");
        AiTraderExperience oldSegment = exp(5L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null);
        oldSegment.setSegmentNo(1);
        AiTraderExperience handling = exp(6L, KIND_HYPOTHESIS, DIR_EXECUTION, null);
        handling.setSlot(AiTraderExperience.SLOT_PROFIT_HANDLE);
        when(expMapper.selectList(any())).thenReturn(List.of(opportunity, restriction, twoDays, flat, oldSegment, handling));
        int[] threeDays = {10, 11, 12, 12, 12};
        List<AiTraderExperienceTrade> rows = new ArrayList<>();
        rows.addAll(lastNow(underRows(1L, 0, threeDays, "30.00", "-10.00", "5.00", "5.00", "1.00")));
        rows.addAll(lastNow(underRows(2L, 0, threeDays, "-30.00", "10.00", "-5.00", "-5.00", "-1.00")));
        rows.addAll(lastNow(underRows(3L, 0, new int[]{10, 10, 11, 11, 11}, "30.00", "10.00", "5.00", "5.00", "1.00")));
        rows.addAll(lastNow(underRows(4L, 0, threeDays, "10.00", "-10.00", "5.00", "-5.00", "0.00")));
        rows.addAll(underRows(5L, 0, threeDays, "30.00", "10.00", "5.00", "5.00", "1.00"));
        rows.addAll(lastNow(underRows(5L, 1, new int[]{13}, "1.00")));
        rows.addAll(lastNow(underRows(6L, 0, threeDays, "30.00", "10.00", "5.00", "5.00", "1.00")));
        when(tradeMapper.selectList(any())).thenReturn(rows);

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.PROMOTED, "#1"), tuple(ExperienceLedger.ChangeKind.PROMOTED, "#2"));
        assertThat(changes.getFirst().tally().segmentUnder()).isEqualTo(5);
        assertThat(opportunity.getKind()).isEqualTo(KIND_RULE);
        assertThat(opportunity.getSegmentNo()).isEqualTo(1);
        assertThat(restriction.getKind()).isEqualTo(KIND_RULE);
        assertThat(List.of(twoDays, flat, oldSegment, handling)).allMatch(e -> KIND_HYPOTHESIS.equals(e.getKind()));
        assertThat(updateSets()).anyMatch(s -> s.contains("kind=") && s.contains("segment_no="));
    }

    /** 降级：规律转正后这一段名下满 5 笔、合计反过来；钉住的、不满 5 笔的、合计还站在它这边的不降。这几条本篇都有新单子记进名下 */
    @Test
    void ruleDemotesWhenItsSegmentTurnsAgainstIt() {
        AiTraderExperience falling = exp(1L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT");
        AiTraderExperience pinned = exp(2L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT");
        pinned.setPinned(true);
        AiTraderExperience few = exp(3L, KIND_RULE, DIR_RESTRICTION, null);
        AiTraderExperience holding = exp(4L, KIND_RULE, DIR_RESTRICTION, null);
        for (AiTraderExperience e : List.of(falling, pinned, few, holding)) {
            e.setSegmentNo(1);
        }
        when(expMapper.selectList(any())).thenReturn(List.of(falling, pinned, few, holding));
        int[] days = {10, 11, 12, 13, 14};
        List<AiTraderExperienceTrade> rows = new ArrayList<>();
        // 转正前那一段赚得多，不算进这一段
        rows.addAll(underRows(1L, 0, days, "100.00", "100.00", "100.00", "100.00", "100.00"));
        rows.addAll(lastNow(underRows(1L, 1, days, "-10.00", "5.00", "-10.00", "5.00", "-1.00")));
        rows.addAll(lastNow(underRows(2L, 1, days, "-10.00", "5.00", "-10.00", "5.00", "-1.00")));
        rows.addAll(lastNow(underRows(3L, 1, new int[]{10, 11, 12, 13}, "10.00", "5.00", "10.00", "5.00")));
        rows.addAll(lastNow(underRows(4L, 1, days, "-10.00", "5.00", "-10.00", "5.00", "-1.00")));
        when(tradeMapper.selectList(any())).thenReturn(rows);

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.DEMOTED, "#1"));
        assertThat(falling.getKind()).isEqualTo(KIND_HYPOTHESIS);
        assertThat(falling.getSegmentNo()).isEqualTo(2);
        assertThat(List.of(pinned, few, holding)).allMatch(e -> KIND_RULE.equals(e.getKind()));
    }

    /**
     * 按影子单退回：转正的限制型，这一段拦下的影子单满 5 张、来自 3 个不同的日子、要是都做了合计是赚的，退回假设，从这篇之后另起一段。
     * 这一段违反它的真单合计是亏的、钉住的、够数的影子单都是上一段的，都不退
     */
    @Test
    void restrictionRuleGoesBackWhenTheShadowOrdersItHeldBackWouldHaveWon() {
        AiTraderExperience returned = exp(1L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        AiTraderExperience tradesAgree = exp(2L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        AiTraderExperience pinned = exp(3L, KIND_RULE, DIR_RESTRICTION, null);
        pinned.setPinned(true);
        AiTraderExperience earlierSegment = exp(4L, KIND_RULE, DIR_RESTRICTION, null);
        earlierSegment.setSegmentReviewId(90L);
        when(expMapper.selectList(any())).thenReturn(List.of(returned, tradesAgree, pinned, earlierSegment));
        // #2 这一段违反它的两笔真单是亏的：真单的证据优先
        when(tradeMapper.selectList(any())).thenReturn(underRows(2L, 0, new int[]{10, 11}, "-30.00", "-5.00"));
        List<AiTraderShadow> shadows = new ArrayList<>();
        for (long ref = 1; ref <= 4; ref++) {
            // 每条 5 张，三个日子，合计 +3.20R；都是 80 号那篇记上的
            int[] days = {10, 10, 11, 12, 12};
            String[] rs = {"-1.02", "1.40", "0.90", "-0.18", "2.10"};
            for (int i = 0; i < rs.length; i++) {
                shadows.add(shadow(ref, "SHORT", rs[i], days[i], 80L));
            }
        }
        when(shadowStore.reviewed(7L, 1)).thenReturn(shadows);

        List<ExperienceLedger.Change> changes = ledger.settleShadows(7L, 1, 100L, AgentLang.ZH);

        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.RETURNED, "#1"));
        assertThat(changes.getFirst().blocked()).isEqualTo(new ExperienceLedger.Blocked(5, new BigDecimal("3.20"), 3));
        assertThat(returned.getKind()).isEqualTo(KIND_HYPOTHESIS);
        assertThat(returned.getSegmentReviewId()).isEqualTo(100L);
        assertThat(List.of(tradesAgree, pinned, earlierSegment)).allMatch(e -> KIND_RULE.equals(e.getKind()));
    }

    /** 一张进过每日反思、出了结果的影子单：填的条目编号（没填为 null）、方向、几 R、记下那天、进的哪一篇 */
    private static AiTraderShadow shadow(Long ref, String side, String r, int day, long reviewId) {
        AiTraderShadow s = new AiTraderShadow();
        s.setLedgerRef(ref);
        s.setSide(side);
        s.setR(new BigDecimal(r));
        s.setPlacedAt(ROUND + day * 86_400_000L);
        s.setReviewId(reviewId);
        return s;
    }

    /**
     * 转正、降级只判本篇有新单子记进名下的：数字够了但这篇没有新单子的不转也不降，只有引用不符的也不算；
     * 本篇新建的不转，哪怕新增行带的单子已经够数
     */
    @Test
    void promotionAndDemotionNeedANewTradeUnderItAndNotTheReviewThatAddedIt() {
        AiTraderExperience quiet = exp(1L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        AiTraderExperience miscited = exp(2L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        AiTraderExperience fresh = exp(3L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "PULLBACK");
        fresh.setCreatedReviewId(100L);
        AiTraderExperience losing = exp(4L, KIND_RULE, DIR_OPPORTUNITY, "PULLBACK");
        when(expMapper.selectList(any())).thenReturn(List.of(quiet, miscited, fresh, losing));
        int[] threeDays = {10, 11, 12, 12, 12};
        List<AiTraderExperienceTrade> rows = new ArrayList<>();
        rows.addAll(underRows(1L, 0, threeDays, "30.00", "10.00", "5.00", "5.00", "1.00"));
        rows.addAll(underRows(2L, 0, threeDays, "30.00", "10.00", "5.00", "5.00", "1.00"));
        rows.add(now(row(2L, 299L, MARK_MISCITED, "-50.00", 13, 0)));
        // 新增行带的五笔，都是这篇复盘记的
        rows.addAll(underRows(3L, 0, threeDays, "30.00", "10.00", "5.00", "5.00", "1.00").stream()
                .map(ExperienceLedgerTest::now).toList());
        rows.addAll(underRows(4L, 0, threeDays, "-30.00", "-10.00", "-5.00", "-5.00", "-1.00"));
        when(tradeMapper.selectList(any())).thenReturn(rows);

        assertThat(ledger.settle(7L, 1, 100L, true, AgentLang.ZH)).isEmpty();
        assertThat(List.of(quiet, miscited, fresh)).allMatch(e -> KIND_HYPOTHESIS.equals(e.getKind()));
        assertThat(losing.getKind()).isEqualTo(KIND_RULE);
    }

    /**
     * 闲置：本篇有新单子记进名下、守、破的清零（钉住的也清）；以前记的、本篇只有引用不符的不算，加一；
     * 满 10 篇退役并写固定理由；钉住的、本篇新建的、已转正的限制型不加一（限制型没有新单子＝被守住了）；限制型的假设照常数
     */
    @Test
    void idleReviewsResetCountUpAndRetireAtTen() {
        AiTraderExperience busy = exp(1L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        busy.setIdleReviews(4);
        AiTraderExperience quiet = exp(2L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        quiet.setIdleReviews(3);
        AiTraderExperience miscited = exp(3L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null);
        miscited.setIdleReviews(2);
        AiTraderExperience dormant = exp(4L, KIND_GAP, DIR_EXECUTION, null);
        dormant.setIdleReviews(9);
        AiTraderExperience kept = exp(5L, KIND_GAP, DIR_EXECUTION, null);
        kept.setIdleReviews(6);
        AiTraderExperience pinned = exp(6L, KIND_RULE, DIR_OPPORTUNITY, null);
        pinned.setPinned(true);
        pinned.setIdleReviews(9);
        AiTraderExperience pinnedBusy = exp(7L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null);
        pinnedBusy.setPinned(true);
        pinnedBusy.setIdleReviews(5);
        AiTraderExperience fresh = exp(8L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, null);
        fresh.setCreatedReviewId(100L);
        AiTraderExperience guard = exp(9L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        guard.setIdleReviews(9);
        AiTraderExperience guardBroken = exp(10L, KIND_RULE, DIR_RESTRICTION, "PULLBACK");
        guardBroken.setIdleReviews(5);
        AiTraderExperience restrictionHyp = exp(11L, KIND_HYPOTHESIS, DIR_RESTRICTION, null);
        restrictionHyp.setIdleReviews(9);
        when(expMapper.selectList(any())).thenReturn(List.of(busy, quiet, miscited, dormant, kept, pinned, pinnedBusy,
                fresh, guard, guardBroken, restrictionHyp));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                now(row(1L, 41L, MARK_UNDER, "10.00", 10, 0)),
                row(2L, 42L, MARK_UNDER, "10.00", 9, 0),
                now(row(3L, 43L, MARK_MISCITED, "10.00", 10, 0)),
                now(row(5L, 45L, MARK_KEPT, "10.00", 10, 0)),
                now(row(7L, 47L, MARK_UNDER, "10.00", 10, 0)),
                now(row(10L, 48L, MARK_UNDER, "-10.00", 10, 0))));

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(busy.getIdleReviews()).isZero();
        assertThat(quiet.getIdleReviews()).isEqualTo(4);
        assertThat(miscited.getIdleReviews()).isEqualTo(3);
        assertThat(dormant.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(dormant.getRetireReason()).isEqualTo("连续 10 篇复盘名下没有新单子，代码退役");
        assertThat(dormant.getRetiredReviewId()).isEqualTo(100L);
        assertThat(kept.getIdleReviews()).isZero();
        assertThat(pinned.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(pinned.getIdleReviews()).isEqualTo(9);
        assertThat(pinnedBusy.getIdleReviews()).isZero();
        assertThat(fresh.getIdleReviews()).isZero();
        assertThat(guard.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(guard.getIdleReviews()).isEqualTo(9);
        assertThat(guardBroken.getIdleReviews()).isZero();
        assertThat(restrictionHyp.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.RETIRED, "#4"), tuple(ExperienceLedger.ChangeKind.RETIRED, "#11"));
        // 按列写：清零四条、加一两条、退役两条
        assertThat(updateSets()).hasSize(8);
    }

    /** 本期一笔已了结的单子都没有：闲置不加也不清零，什么都不判，名下单子都不用查 */
    @Test
    void reviewWithoutClosedTradesLeavesTheLedgerAlone() {
        AiTraderExperience e = exp(1L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        e.setIdleReviews(9);
        when(expMapper.selectList(any())).thenReturn(List.of(e));

        assertThat(ledger.settle(7L, 1, 100L, false, AgentLang.ZH)).isEmpty();

        assertThat(e.getIdleReviews()).isEqualTo(9);
        assertThat(e.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(updateSets()).isEmpty();
        verify(tradeMapper, never()).selectList(any());
    }

    /**
     * 大类结账：下面任何一条本篇有新单子，就按大类转正那份账判——够 5 笔、3 个平仓日、合计站在它这边，各条新增时自带的不算；
     * 转正后从这篇另起一段，结账结果写类编号和类名。归进大类的条目自己不判转正、不数闲置
     */
    @Test
    void groupPromotesOnItsCountableTallyWhileItsEntriesSkipTheirOwn() {
        AiTraderExperienceGroup g = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperience a = member(1L, 30L, DIR_RESTRICTION);
        a.setCreatedReviewId(80L);
        a.setIdleReviews(9);
        AiTraderExperience b = member(2L, 30L, DIR_RESTRICTION);
        b.setIdleReviews(9);
        when(groupMapper.selectList(any())).thenReturn(List.of(g));
        when(expMapper.selectList(any())).thenReturn(List.of(a, b));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                // a 新增时自带的那笔不算
                at(row(1L, 41L, MARK_UNDER, "-50.00", 9, 0), 80L),
                row(1L, 42L, MARK_UNDER, "-10.00", 10, 0),
                row(2L, 43L, MARK_UNDER, "-10.00", 11, 0),
                row(2L, 44L, MARK_UNDER, "5.00", 12, 0),
                row(1L, 45L, MARK_UNDER, "-10.00", 12, 0),
                now(row(2L, 46L, MARK_UNDER, "-1.00", 12, 0))));

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref, ExperienceLedger.Change::text)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.PROMOTED, "类30", "g30"));
        assertThat(changes.getFirst().tally().segmentUnder()).isEqualTo(5);
        assertThat(changes.getFirst().tally().under()).isEqualTo(6);
        assertThat(g.getKind()).isEqualTo(KIND_RULE);
        assertThat(g.getPromoted()).isTrue();
        assertThat(g.getSegmentReviewId()).isEqualTo(100L);
        assertThat(List.of(a, b)).allMatch(e -> KIND_HYPOTHESIS.equals(e.getKind()) && e.getIdleReviews() == 9);
        assertThat(updateSets()).isEmpty();
    }

    /**
     * 大类的闲置：下面有一条本篇有新单子就清零；都没有就加一，满 10 篇大类退役；
     * 钉住的（大类自己钉住或下面有钉住的条目）、本篇建的、已转正的限制型不加一
     */
    @Test
    void groupIdleResetsCountsUpAndRetiresAtTen() {
        AiTraderExperienceGroup busy = group(30L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        busy.setIdleReviews(4);
        AiTraderExperienceGroup dormant = group(31L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        dormant.setIdleReviews(9);
        AiTraderExperienceGroup pinned = group(32L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        pinned.setPinned(true);
        pinned.setIdleReviews(9);
        AiTraderExperienceGroup fresh = group(33L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        fresh.setCreatedReviewId(100L);
        AiTraderExperienceGroup guard = group(34L, KIND_RULE, DIR_RESTRICTION);
        guard.setIdleReviews(9);
        AiTraderExperienceGroup holdsPinned = group(35L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        holdsPinned.setIdleReviews(9);
        AiTraderExperience pinnedMember = member(6L, 35L, DIR_OPPORTUNITY);
        pinnedMember.setPinned(true);
        when(groupMapper.selectList(any())).thenReturn(List.of(busy, dormant, pinned, fresh, guard, holdsPinned));
        when(expMapper.selectList(any())).thenReturn(List.of(member(1L, 30L, DIR_OPPORTUNITY), member(2L, 31L, DIR_OPPORTUNITY),
                member(3L, 32L, DIR_OPPORTUNITY), member(4L, 33L, DIR_OPPORTUNITY), member(5L, 34L, DIR_RESTRICTION),
                pinnedMember));
        when(tradeMapper.selectList(any())).thenReturn(List.of(now(row(1L, 41L, MARK_UNDER, "10.00", 10, 0))));

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(busy.getIdleReviews()).isZero();
        assertThat(dormant.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(dormant.getRetireReason()).isEqualTo("连续 10 篇复盘名下没有新单子，代码退役");
        assertThat(pinned.getIdleReviews()).isEqualTo(9);
        assertThat(fresh.getIdleReviews()).isZero();
        assertThat(guard.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(holdsPinned.getStatus()).isEqualTo(STATUS_ACTIVE);
        assertThat(holdsPinned.getIdleReviews()).isEqualTo(9);
        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.RETIRED, "类31"));
    }

    /**
     * 大类降级：合起来那份当前段满 5 笔、合计反过来就降回假设、另起一段，下面原本是规律的条目一起降回假设，
     * 之后复盘再把它归一次也带不回规律；下面有钉住的条目就不降
     */
    @Test
    void groupDemotionTakesItsRulesDownUnlessAnEntryIsPinned() {
        AiTraderExperienceGroup g = group(30L, KIND_RULE, DIR_OPPORTUNITY);
        g.setPromoted(true);
        g.setSegmentReviewId(90L);
        AiTraderExperienceGroup guarded = group(31L, KIND_RULE, DIR_OPPORTUNITY);
        guarded.setPromoted(true);
        guarded.setSegmentReviewId(90L);
        AiTraderExperience rule = member(1L, 30L, DIR_OPPORTUNITY);
        rule.setKind(KIND_RULE);
        AiTraderExperience hyp = member(2L, 30L, DIR_OPPORTUNITY);
        AiTraderExperience pinned = member(3L, 31L, DIR_OPPORTUNITY);
        pinned.setPinned(true);
        AiTraderExperience other = member(4L, 31L, DIR_OPPORTUNITY);
        when(groupMapper.selectList(any())).thenReturn(List.of(g, guarded));
        when(expMapper.selectList(any())).thenReturn(List.of(rule, hyp, pinned, other));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                at(row(1L, 51L, MARK_UNDER, "-10.00", 10, 0), 95L), at(row(1L, 52L, MARK_UNDER, "-10.00", 11, 0), 95L),
                at(row(2L, 53L, MARK_UNDER, "-10.00", 12, 0), 95L), at(row(2L, 54L, MARK_UNDER, "-10.00", 12, 0), 95L),
                now(row(2L, 55L, MARK_UNDER, "-10.00", 12, 0)),
                at(row(3L, 61L, MARK_UNDER, "-10.00", 10, 0), 95L), at(row(3L, 62L, MARK_UNDER, "-10.00", 11, 0), 95L),
                at(row(4L, 63L, MARK_UNDER, "-10.00", 12, 0), 95L), at(row(4L, 64L, MARK_UNDER, "-10.00", 12, 0), 95L),
                now(row(4L, 65L, MARK_UNDER, "-10.00", 12, 0))));

        List<ExperienceLedger.Change> changes = ledger.settle(7L, 1, 100L, true, AgentLang.ZH);

        assertThat(changes).extracting(ExperienceLedger.Change::kind, ExperienceLedger.Change::ref)
                .containsExactly(tuple(ExperienceLedger.ChangeKind.DEMOTED, "类30"));
        assertThat(g).extracting(AiTraderExperienceGroup::getKind, AiTraderExperienceGroup::getPromoted,
                AiTraderExperienceGroup::getSegmentReviewId).containsExactly(KIND_HYPOTHESIS, false, 100L);
        assertThat(rule.getKind()).isEqualTo(KIND_HYPOTHESIS);
        assertThat(rule.getSegmentNo()).isEqualTo(1);
        assertThat(hyp.getSegmentNo()).isZero();
        assertThat(guarded.getKind()).isEqualTo(KIND_RULE);

        // 复盘下一篇写「归入 类30 ｜ #1」（#1 本来就在里面）
        when(expMapper.selectById(1L)).thenReturn(rule);
        when(groupMapper.selectById(30L)).thenReturn(g);
        ledger.apply(7L, 1, 101L, List.of(new ExperienceLedger.MoveToGroup(30L, List.of(1L))), AgentLang.ZH, TRADES);

        assertThat(g.getKind()).isEqualTo(KIND_HYPOTHESIS);
    }

    // ==================== 账 ====================

    /**
     * 一条的账：名下算笔数、赚亏（正好 0 两边都不算）、合计、平仓日，当前段另算一份；引用不符数笔数；
     * 守、破没记开仓轮的老行各算一次，守的、破的单子另数笔数、合计和平仓日
     */
    @Test
    void tallyCountsUnderMoneyDaysSegmentAndOtherMarks() {
        ExperienceLedger.Tally t = ExperienceLedger.tally(1, List.of(
                row(1L, 41L, MARK_UNDER, "10.00", 10, 0),
                row(1L, 42L, MARK_UNDER, "-4.00", 10, 1),
                row(1L, 43L, MARK_UNDER, "0.00", 11, 1),
                row(1L, 44L, MARK_MISCITED, "7.00", 11, 1),
                row(1L, 45L, MARK_KEPT, "1.00", 12, 0),
                row(1L, 46L, MARK_BROKEN, "-1.00", 12, 0),
                row(1L, 47L, MARK_BROKEN, "-2.00", 11, 0)));

        assertThat(t).isEqualTo(new ExperienceLedger.Tally(3, 1, 1, new BigDecimal("6.00"), 2,
                2, new BigDecimal("-4.00"), 2, 1, 2, 1, new BigDecimal("1.00"), 1, 2, new BigDecimal("-3.00"), 2, 1));
    }

    /** 执行缺口大类的守、破单子同一笔只算一次：挂在两条下面、在其中一条下面破了的算破的那笔，平仓日也按去重后的单子数 */
    @Test
    void groupGapTallyCountsEachTradeOnceAndBrokenWins() {
        ExperienceLedger.Tally t = ExperienceLedger.groupTally(List.of(
                row(1L, 41L, MARK_KEPT, "5.00", 10, 0),
                row(1L, 42L, MARK_BROKEN, "-10.00", 9, 0),
                row(2L, 41L, MARK_BROKEN, "5.00", 10, 0),
                row(2L, 43L, MARK_KEPT, "-2.00", 11, 0)), List.of());

        assertThat(t.keptTrades()).isEqualTo(1);
        assertThat(t.keptNet()).isEqualByComparingTo("-2.00");
        assertThat(t.keptDays()).isEqualTo(1);
        assertThat(t.brokenTrades()).isEqualTo(2);
        assertThat(t.brokenNet()).isEqualByComparingTo("-5.00");
        assertThat(t.brokenDays()).isEqualTo(2);
    }

    /**
     * 守、破按开仓那一轮数，不按单子数。同一轮开的两笔都破算破一次；几个币各跑各的轮、时段有交集的算同一轮，
     * 哪怕开跑时刻跨在两根 5m 上；一轮里一笔破一笔守，这一轮算破；前一轮跑完之后才开跑的是另一轮；
     * 认不出是哪一轮开的各算一次
     */
    @Test
    void gapTallyCountsOpeningRoundsNotTrades() {
        ExperienceLedger.Tally t = ExperienceLedger.tally(0, List.of(
                // 同一轮开的两笔，都破
                opened(row(1L, 41L, MARK_BROKEN, "-1.00", 10, 0), ROUND, ROUND + 14 * MIN),
                opened(row(1L, 42L, MARK_BROKEN, "-2.00", 10, 0), ROUND, ROUND + 14 * MIN),
                // 一小时后：两个币各跑各的轮，22:59:58 和 23:00:03 开跑，同时在跑，一笔破一笔守
                opened(row(1L, 43L, MARK_BROKEN, "-1.00", 11, 0), ROUND + 60 * MIN - 2_000, ROUND + 65 * MIN),
                opened(row(1L, 44L, MARK_KEPT, "1.00", 11, 0), ROUND + 60 * MIN + 3_000, ROUND + 66 * MIN),
                // 上面那两轮跑完之后才开跑的一轮，守
                opened(row(1L, 45L, MARK_KEPT, "1.00", 12, 0), ROUND + 67 * MIN, ROUND + 70 * MIN),
                // 认不出是哪一轮开的两笔，各算一次
                row(1L, 46L, MARK_BROKEN, "-1.00", 12, 0),
                row(1L, 47L, MARK_KEPT, "1.00", 12, 0)));

        assertThat(t.broken()).isEqualTo(3);
        assertThat(t.kept()).isEqualTo(2);
    }

    /** 主人标了不算数的单子在账里不算 */
    @Test
    void talliesSkipTradesTheOwnerMarkedStale() {
        AiTraderExperience e = exp(1L, KIND_RULE, DIR_OPPORTUNITY, null);
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(1L, 41L, MARK_UNDER, "10.00", 10, 0), row(1L, 42L, MARK_UNDER, "-4.00", 11, 0)));
        when(planStore.stalePositionIds(7L)).thenReturn(Set.of(42L));

        ExperienceLedger.Tally t = ledger.tallies(List.of(e)).get(1L);

        assertThat(t.under()).isEqualTo(1);
        assertThat(t.net()).isEqualByComparingTo("10");
    }

    /**
     * 大类的账：下面现役条目名下的单子合起来，同一笔挂在两条下面只算一次；转正那份只算能转正的格子、
     * 去掉各条新增时自带的（记它的复盘就是建这条的那篇）、只算大类当前段的（这一段从复盘 95 之后算）；不在大类里的、主人标了不算数的不算
     */
    @Test
    void groupTallyAddsUpItsEntriesCountingEachTradeOnce() {
        AiTraderExperienceGroup g = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        g.setSegmentReviewId(95L);
        AiTraderExperience a = member(1L, 30L, DIR_RESTRICTION);
        a.setCreatedReviewId(96L);
        AiTraderExperience b = member(2L, 30L, DIR_RESTRICTION);
        AiTraderExperience legacy = member(3L, 30L, DIR_RESTRICTION);
        legacy.setSlot(AiTraderExperience.SLOT_FAIL_DEF);
        AiTraderExperience outside = exp(4L, KIND_HYPOTHESIS, DIR_RESTRICTION, null);
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                at(row(1L, 41L, MARK_UNDER, "-10.00", 10, 0), 96L),
                at(row(1L, 42L, MARK_UNDER, "-20.00", 11, 0), 97L),
                at(row(2L, 42L, MARK_UNDER, "-20.00", 11, 0), 98L),
                at(row(2L, 43L, MARK_UNDER, "5.00", 12, 0), 90L),
                at(row(3L, 44L, MARK_UNDER, "-7.00", 12, 0), 99L),
                at(row(2L, 45L, MARK_UNDER, "-3.00", 13, 0), 99L),
                at(row(4L, 46L, MARK_UNDER, "-9.00", 13, 0), 99L)));
        when(planStore.stalePositionIds(7L)).thenReturn(Set.of(45L));

        ExperienceLedger.Tally t = ledger.groupTallies(List.of(g), List.of(a, b, legacy, outside)).get(30L);

        // 合起来是 41、42、43、44 四笔
        assertThat(t.under()).isEqualTo(4);
        assertThat(t.losses()).isEqualTo(3);
        assertThat(t.net()).isEqualByComparingTo("-32.00");
        assertThat(t.days()).isEqualTo(3);
        // 转正那份只剩 42
        assertThat(t.segmentUnder()).isEqualTo(1);
        assertThat(t.segmentNet()).isEqualByComparingTo("-20.00");
        assertThat(t.segmentDays()).isEqualTo(1);
    }

    /** 金额：两位小数（四舍五入），零和正数带 + */
    @Test
    void moneyHasTwoDecimalsAndASign() {
        assertThat(ExperienceLedger.money(new BigDecimal("19.745"))).isEqualTo("+19.75");
        assertThat(ExperienceLedger.money(new BigDecimal("-4"))).isEqualTo("-4.00");
        assertThat(ExperienceLedger.money(BigDecimal.ZERO)).isEqualTo("+0.00");
    }

    // ==================== 渲染 ====================

    /**
     * 规律按方向写照做或违反，引用不符大于 0 才带；执行缺口破满 2 次才出现，写碰到几次、做到几次，和守的、破的单子各几笔、合计；
     * 假设、发现、只破过 1 次的执行缺口不出现；数字都是累计（跨段）
     */
    @Test
    void renderShowsRulesAndGapsBrokenTwiceWithCumulativeTallies() {
        AiTraderExperience follow = exp(1L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT");
        follow.setText("破位后挂限价等反抽");
        follow.setSegmentNo(1);
        AiTraderExperience restrict = exp(2L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        restrict.setText("破位后不市价追");
        AiTraderExperience gap = exp(3L, KIND_GAP, DIR_EXECUTION, null);
        gap.setText("止损不小于 0.75 个 1h ATR");
        AiTraderExperience gapOnce = exp(4L, KIND_GAP, DIR_EXECUTION, null);
        AiTraderExperience hyp = exp(5L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        AiTraderExperience finding = exp(6L, KIND_FINDING, DIR_EXECUTION, null);
        when(expMapper.selectList(any())).thenReturn(List.of(follow, restrict, gap, gapOnce, hyp, finding));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(1L, 11L, MARK_UNDER, "30.00", 10, 0), row(1L, 12L, MARK_UNDER, "-10.25", 11, 1),
                row(2L, 21L, MARK_UNDER, "-20.00", 10, 0), row(2L, 22L, MARK_MISCITED, "5.00", 11, 0),
                row(3L, 31L, MARK_KEPT, "1.00", 10, 0), row(3L, 32L, MARK_BROKEN, "-1.00", 11, 0),
                row(3L, 33L, MARK_BROKEN, "-2.00", 12, 0),
                row(4L, 41L, MARK_BROKEN, "-1.00", 10, 0),
                row(5L, 51L, MARK_UNDER, "9.00", 10, 0)));

        String text = ledger.render(7L, 1, AgentLang.ZH);

        assertThat(ledger.isRendered(text)).isTrue();
        assertThat(text).isEqualTo("""
                【经验账本】
                〔BREAKOUT〕
                #1 规律·机会型 ｜ 破位后挂限价等反抽 ｜ 照做 2 笔，赚 1 亏 1，合计 +19.75 USDT
                #2 规律·限制型 ｜ 破位后不市价追 ｜ 违反 1 笔，赚 0 亏 1，合计 -20.00 USDT ｜ 另有 1 次引用时情况不符
                〔通用〕
                #3 执行缺口 ｜ 止损不小于 0.75 个 1h ATR ｜ 碰到 3 次，做到 1 次；守的单子 1 笔合计 +1.00 USDT，破的单子 2 笔合计 -3.00 USDT
                """);
        assertThat(ledger.isRendered("【已验证纪律】\n1. 旧记忆")).isFalse();
    }

    /**
     * 进过每日反思的影子单：填了哪一条的编号，那一行后面多半句，几张、要是都做了合计几 R——限制型说"拦下"，别的只说填了它；
     * 末尾一行是全部影子单按方向的合计，没填编号的也算进去
     */
    @Test
    void renderAddsTheShadowOrdersFiledUnderAnEntryAndTheTotalsByDirection() {
        AiTraderExperience follow = exp(1L, KIND_RULE, DIR_OPPORTUNITY, "BREAKOUT");
        follow.setText("破位后挂限价等反抽");
        AiTraderExperience restrict = exp(2L, KIND_RULE, DIR_RESTRICTION, "BREAKOUT");
        restrict.setText("破位后不市价追");
        when(expMapper.selectList(any())).thenReturn(List.of(follow, restrict));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(1L, 11L, MARK_UNDER, "30.00", 10, 0), row(2L, 21L, MARK_UNDER, "-20.00", 10, 0)));
        when(shadowStore.reviewed(7L, 1)).thenReturn(List.of(
                shadow(2L, "SHORT", "-1.02", 10, 80L), shadow(2L, "SHORT", "0.50", 11, 81L),
                shadow(1L, "LONG", "0.80", 11, 81L), shadow(null, "LONG", "1.30", 11, 81L)));

        assertThat(ledger.render(7L, 1, AgentLang.ZH)).isEqualTo("""
                【经验账本】
                〔BREAKOUT〕
                #1 规律·机会型 ｜ 破位后挂限价等反抽 ｜ 照做 1 笔，赚 1 亏 0，合计 +30.00 USDT；记影子单时填了它的 1 张，要是都做了合计 +0.80R
                #2 规律·限制型 ｜ 破位后不市价追 ｜ 违反 1 笔，赚 0 亏 1，合计 -20.00 USDT；拦下 2 张影子单，要是都做了合计 -0.52R
                没做的单子（影子单，本局累计）：做多 2 张，要是都做了合计 +2.10R；做空 2 张，合计 -0.52R
                """);
    }

    /** 一条都看不到（只有假设、破了 1 次的执行缺口、同一轮开的两笔都破的执行缺口、发现）：整段为 null */
    @Test
    void renderIsNullWhenNothingIsShown() {
        when(expMapper.selectList(any())).thenReturn(List.of(
                exp(1L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT"),
                exp(2L, KIND_GAP, DIR_EXECUTION, null),
                exp(3L, KIND_FINDING, DIR_EXECUTION, null),
                exp(4L, KIND_GAP, DIR_EXECUTION, null)));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(2L, 21L, MARK_BROKEN, "-1.00", 10, 0),
                opened(row(4L, 41L, MARK_BROKEN, "-1.00", 10, 0), ROUND, ROUND + 14 * MIN),
                opened(row(4L, 42L, MARK_BROKEN, "-2.00", 10, 0), ROUND, ROUND + 14 * MIN)));

        assertThat(ledger.render(7L, 1, AgentLang.EN)).isNull();
    }

    /**
     * 转正的大类一行（类编号、合起来的账，同一笔只算一次）下面缩进列它的全部条目（各自的账，没写类型的写通用）；
     * 没转正的大类和它的条目都不出现；没归类的照旧按单子类型分组，排在大类后面
     */
    @Test
    void renderShowsRuleGroupsWithEveryEntryBeforeTheSingles() {
        AiTraderExperienceGroup shownGroup = group(30L, KIND_RULE, DIR_RESTRICTION);
        shownGroup.setName("低 ADX 时不市价追空");
        AiTraderExperienceGroup hidden = group(31L, KIND_HYPOTHESIS, DIR_OPPORTUNITY);
        AiTraderExperience a = member(1L, 30L, DIR_RESTRICTION);
        a.setText("1h ADX 低于 20 → 不市价追空");
        AiTraderExperience b = member(2L, 30L, DIR_RESTRICTION);
        b.setPlayType(null);
        b.setText("15m 缩量收破支撑 → 等下一根放量再空");
        AiTraderExperience c = member(3L, 31L, DIR_OPPORTUNITY);
        AiTraderExperience single = exp(4L, KIND_RULE, DIR_OPPORTUNITY, "PULLBACK");
        single.setText("回踩不破再挂多");
        when(groupMapper.selectList(any())).thenReturn(List.of(shownGroup, hidden));
        when(expMapper.selectList(any())).thenReturn(List.of(a, b, c, single));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(1L, 11L, MARK_UNDER, "-30.00", 10, 0), row(2L, 11L, MARK_UNDER, "-30.00", 10, 0),
                row(2L, 12L, MARK_UNDER, "-5.50", 11, 0), row(3L, 13L, MARK_UNDER, "6.00", 11, 0),
                row(4L, 14L, MARK_UNDER, "8.00", 11, 0)));

        assertThat(ledger.render(7L, 1, AgentLang.ZH)).isEqualTo("""
                【经验账本】
                类30 规律·限制型 ｜ 低 ADX 时不市价追空 ｜ 违反 2 笔，赚 0 亏 2，合计 -35.50 USDT
                  #1 BREAKOUT ｜ 1h ADX 低于 20 → 不市价追空 ｜ 违反 1 笔，合计 -30.00 USDT
                  #2 通用 ｜ 15m 缩量收破支撑 → 等下一根放量再空 ｜ 违反 2 笔，合计 -35.50 USDT
                〔PULLBACK〕
                #4 规律·机会型 ｜ 回踩不破再挂多 ｜ 照做 1 笔，赚 1 亏 0，合计 +8.00 USDT
                """);
    }

    /** writeMemory：渲染文本按列写 ai_trader.memory；账本空了而 memory 是旧渲染文本时写 null 清空 */
    @Test
    void writeMemoryWritesRenderedTextByColumn() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        t.setMemory("【经验账本】\n〔PULLBACK〕\n#1 规律·限制型 ｜ 旧的 ｜ 违反 4 笔");
        when(expMapper.selectList(any())).thenReturn(List.of(exp(1L, KIND_RULE, DIR_RESTRICTION, "PULLBACK")), List.of());

        String first = ledger.writeMemory(t, AgentLang.ZH);
        String second = ledger.writeMemory(t, AgentLang.ZH);

        assertThat(first).startsWith("【经验账本】\n〔PULLBACK〕\n#1 规律·限制型 ｜ t1 ｜ 违反 0 笔，赚 0 亏 0，合计 +0.00 USDT");
        assertThat(second).isNull();
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTrader>> cap = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(traderMapper, times(2)).update(isNull(), cap.capture());
        assertThat(cap.getAllValues().get(0).getSqlSet()).contains("memory");
        assertThat(cap.getAllValues().get(0).getParamNameValuePairs()).containsValue(first);
        assertThat(cap.getAllValues().get(1).getParamNameValuePairs().containsValue(null)).isTrue();
    }

    // ==================== 开新局 / 清理 / 主人操作 ====================

    /**
     * 开新局带入：大类和条目都复制到新局，种类、段号、钉住、状态、退役原因、引用计数、建它的复盘照搬（新增时自带的单子靠它认），
     * 条目的来源指回旧行、挂到复制出来的大类上，闲置清零；名下单子行复制到新条目上，主人标了不算数的不带
     */
    @Test
    void carryOverCopiesGroupsAndEntriesWithTheirTradesExceptStaleOnes() {
        AiTraderExperienceGroup group = group(30L, KIND_RULE, DIR_EXECUTION);
        group.setSegmentReviewId(85L);
        group.setIdleReviews(4);
        group.setCreatedReviewId(70L);
        group.setPromoted(true);
        when(groupMapper.selectList(any())).thenReturn(List.of(group));
        when(groupMapper.insert(any(AiTraderExperienceGroup.class))).thenAnswer(inv -> {
            ((AiTraderExperienceGroup) inv.getArgument(0)).setId(60L);
            return 1;
        });
        AiTraderExperience rule = exp(5L, KIND_RULE, DIR_EXECUTION, "PULLBACK");
        rule.setSegmentNo(1);
        rule.setIdleReviews(6);
        rule.setPinned(true);
        rule.setCitedOpen(3);
        rule.setCitedHold(1);
        rule.setCreatedReviewId(80L);
        rule.setGroupId(30L);
        AiTraderExperience gone = exp(6L, KIND_HYPOTHESIS, DIR_OPPORTUNITY, "BREAKOUT");
        gone.setStatus(STATUS_RETIRED);
        gone.setRetireReason("连续 10 篇复盘名下没有新单子，代码退役");
        when(expMapper.selectList(any())).thenReturn(List.of(rule, gone));
        when(tradeMapper.selectList(any())).thenReturn(List.of(
                row(5L, 42L, MARK_UNDER, "12.50", 10, 1), row(5L, 43L, MARK_UNDER, "-3.00", 11, 1)));
        when(planStore.stalePositionIds(7L)).thenReturn(Set.of(43L));
        long[] ids = {50L};
        when(expMapper.insert(any(AiTraderExperience.class))).thenAnswer(inv -> {
            ((AiTraderExperience) inv.getArgument(0)).setId(ids[0]++);
            return 1;
        });

        assertThat(ledger.carryOver(7L, 1, 2)).isEqualTo(2);

        ArgumentCaptor<AiTraderExperience> copy = ArgumentCaptor.forClass(AiTraderExperience.class);
        verify(expMapper, times(2)).insert(copy.capture());
        AiTraderExperience c = copy.getAllValues().get(0);
        assertThat(c.getRoundNo()).isEqualTo(2);
        assertThat(c.getKind()).isEqualTo(KIND_RULE);
        assertThat(c.getText()).isEqualTo(rule.getText());
        assertThat(c.getSegmentNo()).isEqualTo(1);
        assertThat(c.getIdleReviews()).isZero();
        assertThat(c.getPinned()).isTrue();
        assertThat(c.getCitedOpen()).isEqualTo(3);
        assertThat(c.getSourceId()).isEqualTo(5L);
        assertThat(c.getCreatedReviewId()).isEqualTo(80L);
        assertThat(c.getGroupId()).isEqualTo(60L);
        AiTraderExperience r = copy.getAllValues().get(1);
        assertThat(r.getStatus()).isEqualTo(STATUS_RETIRED);
        assertThat(r.getRetireReason()).isEqualTo("连续 10 篇复盘名下没有新单子，代码退役");
        assertThat(r.getSourceId()).isEqualTo(6L);
        assertThat(r.getGroupId()).isNull();
        ArgumentCaptor<AiTraderExperienceGroup> g = ArgumentCaptor.forClass(AiTraderExperienceGroup.class);
        verify(groupMapper).insert(g.capture());
        assertThat(g.getValue()).extracting(AiTraderExperienceGroup::getRoundNo, AiTraderExperienceGroup::getKind,
                        AiTraderExperienceGroup::getPromoted, AiTraderExperienceGroup::getSegmentReviewId,
                        AiTraderExperienceGroup::getIdleReviews, AiTraderExperienceGroup::getCreatedReviewId,
                        AiTraderExperienceGroup::getName)
                .containsExactly(2, KIND_RULE, true, 85L, 0, 70L, "g30");
        ArgumentCaptor<AiTraderExperienceTrade> rows = ArgumentCaptor.forClass(AiTraderExperienceTrade.class);
        verify(tradeMapper).insertIgnore(rows.capture());
        assertThat(rows.getValue().getExperienceId()).isEqualTo(50L);
        assertThat(rows.getValue().getPositionId()).isEqualTo(42L);
        assertThat(rows.getValue().getSegmentNo()).isEqualTo(1);
    }

    /** 清旧局：大类、条目与条目名下的单子一起删；没有条目就不发删条目和单子的 delete */
    @Test
    void purgeDeletesGroupsAndEntriesWithTheirTrades() {
        when(expMapper.selectList(any())).thenReturn(List.of(
                exp(5L, KIND_RULE, DIR_EXECUTION, "PULLBACK"),
                exp(6L, KIND_FINDING, DIR_EXECUTION, null)));

        ledger.purgeRounds(7L, 2);

        verify(tradeMapper).delete(any());
        verify(expMapper).deleteByIds(List.of(5L, 6L));
        verify(groupMapper).delete(any());

        when(expMapper.selectList(any())).thenReturn(List.of());
        ledger.purgeAll(8L);
        verify(expMapper, never()).deleteByIds(List.of());
        verify(groupMapper, times(2)).delete(any());
    }

    /** 主人复活：回到现役，闲置清零 */
    @Test
    void reviveResetsIdleReviews() {
        AiTraderExperience e = exp(5L, KIND_HYPOTHESIS, DIR_EXECUTION, null);
        e.setStatus(STATUS_RETIRED);
        when(expMapper.selectById(5L)).thenReturn(e);

        assertThat(ledger.revive(7L, 5L)).isTrue();
        assertThat(updateSets()).anyMatch(s -> s.contains("status=") && s.contains("idle_reviews="));
    }

    /** 主人停用一条：从大类里拿出来，大类还剩条目就留着；退役大类下面一条都不剩的不能恢复 */
    @Test
    void retiringAnEntryTakesItOutOfItsGroup() {
        AiTraderExperience e = member(5L, 31L, DIR_RESTRICTION);
        AiTraderExperienceGroup g = group(31L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperienceGroup gone = group(32L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        gone.setStatus(STATUS_RETIRED);
        when(expMapper.selectById(5L)).thenReturn(e);
        when(groupMapper.selectById(31L)).thenReturn(g);
        when(groupMapper.selectById(32L)).thenReturn(gone);
        // 31 号还剩 #6
        when(expMapper.selectList(any())).thenReturn(List.of(member(6L, 31L, DIR_RESTRICTION)));

        assertThat(ledger.retireByOwner(7L, 5L, "主人手动停用")).isTrue();

        assertThat(e.getGroupId()).isNull();
        assertThat(updateSets()).anyMatch(s -> s.contains("status=") && s.contains("group_id="));
        verify(groupMapper, never()).deleteById(any(Long.class));

        when(expMapper.selectList(any())).thenReturn(List.of());
        assertThat(ledger.reviveGroup(7L, 32L)).isFalse();
    }

    /**
     * 主人删大类只拆类：现役大类下面的条目退回没归类、闲置从头数；退役大类下面随它失效的条目退役，理由照大类的。
     * 条目和名下单子都不删
     */
    @Test
    void ownerDeletingAGroupOnlyTakesItApart() {
        AiTraderExperienceGroup live = group(30L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        AiTraderExperienceGroup gone = group(31L, KIND_HYPOTHESIS, DIR_RESTRICTION);
        gone.setStatus(STATUS_RETIRED);
        gone.setRetireReason("和类30 重复");
        when(groupMapper.selectById(30L)).thenReturn(live);
        when(groupMapper.selectById(31L)).thenReturn(gone);
        when(expMapper.selectList(any())).thenReturn(List.of(member(1L, 30L, DIR_RESTRICTION)),
                List.of(member(2L, 31L, DIR_RESTRICTION)));

        assertThat(ledger.deleteGroup(7L, 30L)).isTrue();
        assertThat(ledger.deleteGroup(7L, 31L)).isTrue();

        List<String> sets = updateSets();
        assertThat(sets.get(0)).contains("group_id=").contains("idle_reviews=").doesNotContain("status=");
        assertThat(sets.get(1)).contains("group_id=").contains("status=").contains("retire_reason=");
        verify(groupMapper).deleteById(30L);
        verify(groupMapper).deleteById(31L);
        verify(expMapper, never()).deleteById(any(Long.class));
        verify(tradeMapper, never()).delete(any());
    }

    @Test
    void citationsCountOpenAndHoldSeparately() {
        AiTraderExperience e = exp(5L, KIND_RULE, DIR_EXECUTION, null);
        when(expMapper.selectById(5L)).thenReturn(e);
        when(expMapper.selectById(9L)).thenReturn(null);

        ledger.recordCitations(7L, 1, List.of(5L, 9L), true);
        ledger.recordCitations(7L, 1, List.of(5L), false);

        List<String> sets = updateSets();
        assertThat(sets).hasSize(2);
        assertThat(sets.get(0)).contains("cited_open = cited_open + 1");
        assertThat(sets.get(1)).contains("cited_hold = cited_hold + 1");
    }

    /** 到目前为止发给 expMapper 的按列更新，每条取 set 子句 */
    private List<String> updateSets() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderExperience>> cap = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(expMapper, atLeast(0)).update(isNull(), cap.capture());
        return cap.getAllValues().stream().map(LambdaUpdateWrapper::getSqlSet).toList();
    }

    /** 到目前为止发给 groupMapper 的按列更新，每条取 set 子句 */
    private List<String> groupUpdateSets() {
        @SuppressWarnings({"unchecked", "rawtypes"})
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderExperienceGroup>> cap = ArgumentCaptor.forClass((Class) LambdaUpdateWrapper.class);
        verify(groupMapper, atLeast(0)).update(isNull(), cap.capture());
        return cap.getAllValues().stream().map(LambdaUpdateWrapper::getSqlSet).toList();
    }

    /** 一个现役大类，类名 g + 编号，没自己按账转正过 */
    private static AiTraderExperienceGroup group(long id, String kind, String direction) {
        AiTraderExperienceGroup g = new AiTraderExperienceGroup();
        g.setId(id);
        g.setTraderId(7L);
        g.setRoundNo(1);
        g.setName("g" + id);
        g.setKind(kind);
        g.setPromoted(false);
        g.setDirection(direction);
        g.setStatus(STATUS_ACTIVE);
        g.setIdleReviews(0);
        g.setPinned(false);
        return g;
    }

    /** 挂在大类下面的一条假设 */
    private static AiTraderExperience member(long id, long groupId, String direction) {
        AiTraderExperience e = exp(id, KIND_HYPOTHESIS, direction, "BREAKOUT");
        e.setGroupId(groupId);
        return e;
    }

    /** 改成某篇复盘记的 */
    private static AiTraderExperienceTrade at(AiTraderExperienceTrade r, long reviewId) {
        r.setReviewId(reviewId);
        return r;
    }

    private static ExperienceLedger.Mark mark(String mark, long positionId) {
        return new ExperienceLedger.Mark(mark, positionId);
    }

    private static ExperienceLedger.Add add(String playType, String slot, String direction, String text, String evidence) {
        return new ExperienceLedger.Add(playType, slot, direction, text, evidence, List.of(), null);
    }

    /** 一行名下单子，是之前那篇复盘（90）记的 */
    private static AiTraderExperienceTrade row(long experienceId, long positionId, String mark, String net, int day, int segment) {
        AiTraderExperienceTrade r = new AiTraderExperienceTrade();
        r.setExperienceId(experienceId);
        r.setPositionId(positionId);
        r.setReviewId(90L);
        r.setMark(mark);
        r.setNet(new BigDecimal(net));
        r.setClosedDay(LocalDate.of(2026, 11, day));
        r.setSegmentNo(segment);
        return r;
    }

    /** 记上开这笔仓的那一轮实际跑的时段 */
    private static AiTraderExperienceTrade opened(AiTraderExperienceTrade r, long from, long to) {
        r.setOpenRoundFrom(from);
        r.setOpenRoundTo(to);
        return r;
    }

    /** 改成这篇复盘（100）记的 */
    private static AiTraderExperienceTrade now(AiTraderExperienceTrade r) {
        r.setReviewId(100L);
        return r;
    }

    /** 最后一笔是这篇复盘记的 */
    private static List<AiTraderExperienceTrade> lastNow(List<AiTraderExperienceTrade> rows) {
        now(rows.getLast());
        return rows;
    }

    /** 一条经验名下的几笔：第 i 笔在 11 月 days[i] 号平仓、净盈亏 nets[i]，仓位编号按条目编出来 */
    private static List<AiTraderExperienceTrade> underRows(long experienceId, int segment, int[] days, String... nets) {
        List<AiTraderExperienceTrade> out = new ArrayList<>();
        for (int i = 0; i < nets.length; i++) {
            out.add(row(experienceId, experienceId * 100 + segment * 10 + i, MARK_UNDER, nets[i], days[i], segment));
        }
        return out;
    }

    private static AiTraderExperience exp(long id, String kind, String direction, String playType) {
        AiTraderExperience e = new AiTraderExperience();
        e.setId(id);
        e.setTraderId(7L);
        e.setRoundNo(1);
        e.setPlayType(playType);
        e.setKind(kind);
        e.setSlot(AiTraderExperience.SLOT_RISK);
        e.setDirection(direction);
        e.setText("t" + id);
        e.setEvidence("e");
        e.setCitedOpen(0);
        e.setCitedHold(0);
        e.setStatus(STATUS_ACTIVE);
        e.setSegmentNo(0);
        e.setIdleReviews(0);
        e.setPinned(false);
        return e;
    }
}
