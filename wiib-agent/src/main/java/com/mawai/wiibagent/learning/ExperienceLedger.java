package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderExperienceGroupMapper;
import com.mawai.wiibagent.mapper.AiTraderExperienceMapper;
import com.mawai.wiibagent.mapper.AiTraderExperienceTradeMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.TradeGuard;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderExperience;
import com.mawai.wiibcommon.entity.AiTraderExperienceGroup;
import com.mawai.wiibcommon.entity.AiTraderExperienceTrade;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_BROKEN;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_KEPT;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_MISCITED;
import static com.mawai.wiibcommon.entity.AiTraderExperienceTrade.MARK_UNDER;

/**
 * 经验账本：复盘模型把本期单子按仓位编号归到经验名下，钱、笔数、天数由代码按仓位记（ai_trader_experience_trade）；
 * 转正、降级、闲置退役由代码在复盘落账后按账判。渲染成紧凑文本写回 ai_trader.memory 给 trader 每轮注入。
 * <p>
 * 单子的对错看净盈亏，主人标了不算数的单子在所有账里都不算。「站在它这边」：限制型是名下合计小于 0，其余大于 0。
 * 新增只收入场条件、风险限制、执行缺口三个格子。
 * 转正：入场条件、风险限制的假设，当前段名下满 {@value #PROMOTE_TRADES} 笔、来自至少 {@value #PROMOTE_DAYS} 个平仓日、合计站在它这边。
 * 降级：规律转正后名下满 {@value #DEMOTE_TRADES} 笔、合计反过来，钉住的不降。转正、降级各起一段，判断只看当前段；
 * 只在本篇有新单子记进它名下时判，本篇新建的不判转正。
 * 退役：连续 {@value #IDLE_RETIRE} 篇复盘名下没有新单子，钉住的、已转正的限制型不退；本期一笔已了结单子都没有的复盘不数。
 * <p>
 * 大类：同一类问题的条目归在一起（条目的 groupId；停用的条目不挂在大类下）。新增的条目不归类，统一复盘建类、归入、改名、移出、删除。
 * 大类把下面条目名下的单子合起来算，同一笔只算一次；归进大类的条目不再单独转正、降级、闲置退役，都按大类判，
 * 判转正、降级时不算各条目新增时自带的单子。归进了已转正的条目，大类直接算规律；这样来的规律，下面的规律都走了就退回假设。
 * 大类降级时下面的规律一起降回假设。大类自己钉住、或下面有钉住的条目，都算钉住。
 * 大类退役时下面的条目随它一起不再生效（条目自己的状态不动）；下面的条目都走了就删掉，主人钉住的留着。
 * 没归类的条目照上面单条的规矩。
 * 写库按列，状态字段逐列 set。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ExperienceLedger {

    static final int MAX_FINDINGS = 5;
    static final int PROMOTE_TRADES = 5;
    static final int PROMOTE_DAYS = 3;
    static final int DEMOTE_TRADES = 5;
    static final int IDLE_RETIRE = 10;
    /** 执行缺口破满几次才给 trader 看；次数按开仓那一轮数（见 {@link #gapRounds}） */
    static final int GAP_SHOWN_BROKEN = 2;
    /** 新增收的三种格子 */
    static final Set<String> ADD_SLOTS = Set.of(
            AiTraderExperience.SLOT_ENTRY, AiTraderExperience.SLOT_RISK, AiTraderExperience.SLOT_EXEC);
    /** 能转正的格子 */
    static final Set<String> PROMOTE_SLOTS = Set.of(AiTraderExperience.SLOT_ENTRY, AiTraderExperience.SLOT_RISK);
    /** 退役名单给复盘看的条数 */
    static final int RETIRED_SHOWN = 10;
    /** 退役名单给复盘看的大类个数 */
    static final int RETIRED_GROUPS_SHOWN = 5;

    private final AiTraderExperienceMapper expMapper;
    private final AiTraderExperienceTradeMapper tradeMapper;
    private final AiTraderExperienceGroupMapper groupMapper;
    private final AiTraderMapper traderMapper;
    /** 只为查主人标了不算数的单子 */
    private final TraderPlanStore planStore;
    /** 影子单：行后面"拦下几张"、末尾按方向的合计、按影子单判退回，数的都是进过每日反思的 */
    private final TraderShadowStore shadows;
    private final PromptCatalog prompts;

    /**
     * 本期一笔单子，按仓位编号作键：净盈亏（案例行那个数）、平仓的新加坡日期、开这笔仓的那一轮实际跑的时段（ms）。
     * 认不出是哪一轮开的，时段两头都为空
     */
    public record PeriodTrade(BigDecimal net, LocalDate closedDay, Long openRoundFrom, Long openRoundTo) {
    }

    /** 一笔单子归到经验名下的哪个标记（AiTraderExperienceTrade.MARK_*） */
    public record Mark(String mark, long positionId) {
    }

    /** 复盘提议的一个操作 */
    public sealed interface Op permits Classify, Add, Finding, Delete, NewGroup, MoveToGroup, RenameGroup, Ungroup, DeleteGroup {
    }

    /** 现役条目本期的归类；marks 为空＝写了「无」 */
    public record Classify(long id, List<Mark> marks) implements Op {
    }

    /** 新增；marks 是新增行末尾列的本期单子，sourceId 是「来源 #编号」 */
    public record Add(String playType, String slot, String direction, String text, String evidence,
                      List<Mark> marks, Long sourceId) implements Op {
    }

    /** 发现：给主人看的，不注入 */
    public record Finding(String text, String evidence) implements Op {
    }

    /** 删除提议：只对没钉住的假设和执行缺口生效 */
    public record Delete(long id, String reason) implements Op {
    }

    /** 建类：类名和归进去的条目；条目原来在别的大类里的改绑过来 */
    public record NewGroup(String name, List<Long> members) implements Op {
    }

    /** 归入：把条目归进或换到已有的大类 */
    public record MoveToGroup(long groupId, List<Long> members) implements Op {
    }

    /** 给大类改名 */
    public record RenameGroup(long groupId, String name) implements Op {
    }

    /** 移出：条目退回没归类 */
    public record Ungroup(List<Long> members) implements Op {
    }

    /** 删除大类：只对没转正、没钉住的大类生效，连同下面的条目一起退役 */
    public record DeleteGroup(long groupId, String reason) implements Op {
    }

    /** 一篇复盘的操作生效了几条、丢了几条 */
    public record Applied(int applied, int dropped) {
    }

    /**
     * 一条经验名下单子的账。under 系列只算「名下」：笔数、赚几笔、亏几笔、合计、覆盖几个平仓日；
     * segment 系列是当前段的；kept / broken 是守、破的次数，按开仓那一轮数；keptTrades / keptNet / keptDays、
     * brokenTrades / brokenNet / brokenDays 是守的、破的单子各几笔、合计多少、覆盖几个平仓日，按单子数；miscited 是引用不符的笔数。
     * 大类的账同一个形状：under 系列是下面条目名下的单子合起来（同一笔只算一次），segment 系列是转正、降级看的那份，
     * 守、破的单子也是同一笔只算一次，在哪一条下面破了就算破
     */
    public record Tally(int under, int wins, int losses, BigDecimal net, int days,
                        int segmentUnder, BigDecimal segmentNet, int segmentDays,
                        int kept, int broken, int keptTrades, BigDecimal keptNet, int keptDays,
                        int brokenTrades, BigDecimal brokenNet, int brokenDays,
                        int miscited) {
    }

    /** RETURNED：转正的限制型按它拦下的影子单退回假设 */
    public enum ChangeKind { PROMOTED, DEMOTED, RETIRED, RETURNED }

    /**
     * 复盘落账后代码结账的一条结果：ref 是条目的 #编号或大类的类编号，text 是条目正文或类名；tally 是判它那一刻的账，
     * blocked 是判退回时这一段拦下的影子单，别的几种为 null
     */
    public record Change(ChangeKind kind, String ref, String text, Tally tally, Blocked blocked) {
    }

    /** 一条规矩（或一个大类）拦下的影子单：几张、要是都做了合计几 R、来自几个不同的日子（记下那天的新加坡日期） */
    public record Blocked(int n, BigDecimal r, int days) {
        static Blocked of(List<AiTraderShadow> list) {
            return new Blocked(list.size(), list.stream().map(AiTraderShadow::getR).reduce(BigDecimal.ZERO, BigDecimal::add),
                    (int) list.stream().map(s -> Instant.ofEpochMilli(s.getPlacedAt()).atZone(SGT.ZONE).toLocalDate())
                            .distinct().count());
        }
    }

    /** 现役的条目（含发现）和大类，一次读出来的：条目挂的大类都在 groups 里，退役大类下面的条目不算现役 */
    public record Live(List<AiTraderExperience> entries, List<AiTraderExperienceGroup> groups) {
        /** 不算发现的那些 */
        public List<AiTraderExperience> lessons() {
            return entries.stream().filter(e -> !AiTraderExperience.KIND_FINDING.equals(e.getKind())).toList();
        }
    }

    // ==================== 查 ====================

    /** 现役的条目和大类：先读大类，再读挂在没归类或现役大类下的条目 */
    public Live live(long traderId, int roundNo) {
        List<AiTraderExperienceGroup> groups = groupMapper.selectList(new LambdaQueryWrapper<AiTraderExperienceGroup>()
                .eq(AiTraderExperienceGroup::getTraderId, traderId)
                .eq(AiTraderExperienceGroup::getRoundNo, roundNo)
                .eq(AiTraderExperienceGroup::getStatus, AiTraderExperience.STATUS_ACTIVE)
                .orderByAsc(AiTraderExperienceGroup::getId));
        Set<Long> ids = groups.stream().map(AiTraderExperienceGroup::getId).collect(Collectors.toSet());
        List<AiTraderExperience> entries = expMapper.selectList(new LambdaQueryWrapper<AiTraderExperience>()
                        .eq(AiTraderExperience::getTraderId, traderId)
                        .eq(AiTraderExperience::getRoundNo, roundNo)
                        .eq(AiTraderExperience::getStatus, AiTraderExperience.STATUS_ACTIVE)
                        .orderByAsc(AiTraderExperience::getId)).stream()
                .filter(e -> e.getGroupId() == null || ids.contains(e.getGroupId()))
                .collect(Collectors.toCollection(ArrayList::new));
        return new Live(entries, groups);
    }

    /** 本局全部条目（现役、发现、退役），给主人页与开新局带入 */
    public List<AiTraderExperience> all(long traderId, int roundNo) {
        return expMapper.selectList(new LambdaQueryWrapper<AiTraderExperience>()
                .eq(AiTraderExperience::getTraderId, traderId)
                .eq(AiTraderExperience::getRoundNo, roundNo)
                .orderByAsc(AiTraderExperience::getId));
    }

    /** 本局全部大类（现役、退役） */
    public List<AiTraderExperienceGroup> allGroups(long traderId, int roundNo) {
        return groupMapper.selectList(new LambdaQueryWrapper<AiTraderExperienceGroup>()
                .eq(AiTraderExperienceGroup::getTraderId, traderId)
                .eq(AiTraderExperienceGroup::getRoundNo, roundNo)
                .orderByAsc(AiTraderExperienceGroup::getId));
    }

    public List<AiTraderExperience> retired(long traderId, int roundNo) {
        return expMapper.selectList(new LambdaQueryWrapper<AiTraderExperience>()
                .eq(AiTraderExperience::getTraderId, traderId)
                .eq(AiTraderExperience::getRoundNo, roundNo)
                .eq(AiTraderExperience::getStatus, AiTraderExperience.STATUS_RETIRED)
                .orderByDesc(AiTraderExperience::getId)
                .last("LIMIT " + RETIRED_SHOWN));
    }

    /** 最近退役的几个大类 */
    public List<AiTraderExperienceGroup> retiredGroups(long traderId, int roundNo) {
        return groupMapper.selectList(new LambdaQueryWrapper<AiTraderExperienceGroup>()
                .eq(AiTraderExperienceGroup::getTraderId, traderId)
                .eq(AiTraderExperienceGroup::getRoundNo, roundNo)
                .eq(AiTraderExperienceGroup::getStatus, AiTraderExperience.STATUS_RETIRED)
                .orderByDesc(AiTraderExperienceGroup::getId)
                .last("LIMIT " + RETIRED_GROUPS_SHOWN));
    }

    /** 挂在这几个大类下面的条目：现役大类的是在用的，退役大类的是随它失效的 */
    public List<AiTraderExperience> members(Collection<Long> groupIds) {
        return groupIds.isEmpty() ? List.of() : expMapper.selectList(new LambdaQueryWrapper<AiTraderExperience>()
                .in(AiTraderExperience::getGroupId, groupIds)
                .orderByAsc(AiTraderExperience::getId));
    }

    public AiTraderExperience owned(long traderId, long id) {
        AiTraderExperience e = expMapper.selectById(id);
        return e != null && Objects.equals(e.getTraderId(), traderId) ? e : null;
    }

    public AiTraderExperienceGroup ownedGroup(long traderId, long id) {
        AiTraderExperienceGroup g = groupMapper.selectById(id);
        return g != null && Objects.equals(g.getTraderId(), traderId) ? g : null;
    }

    /** 这些条目各自名下单子的账，每条都有；主人标了不算数的单子不算 */
    public Map<Long, Tally> tallies(List<AiTraderExperience> entries) {
        return entries.isEmpty() ? Map.of() : tallies(entries, rows(entries));
    }

    /** 同上，名下单子行已经查好 */
    private Map<Long, Tally> tallies(List<AiTraderExperience> entries, List<AiTraderExperienceTrade> rows) {
        Set<Long> stale = planStore.stalePositionIds(entries.getFirst().getTraderId());
        Map<Long, List<AiTraderExperienceTrade>> byEntry = rows.stream()
                .filter(r -> !stale.contains(r.getPositionId()))
                .collect(Collectors.groupingBy(AiTraderExperienceTrade::getExperienceId));
        Map<Long, Tally> out = new HashMap<>();
        for (AiTraderExperience e : entries) {
            out.put(e.getId(), tally(e.getSegmentNo(), byEntry.getOrDefault(e.getId(), List.of())));
        }
        return out;
    }

    /** 一条的账：名下行算笔数、赚亏、合计、平仓日，当前段的另算一份；守、破按开仓那一轮数，守的、破的单子另数笔数、合计和平仓日；引用不符数笔数 */
    static Tally tally(int segment, List<AiTraderExperienceTrade> rows) {
        List<AiTraderExperienceTrade> under = rows.stream().filter(r -> MARK_UNDER.equals(r.getMark())).toList();
        List<AiTraderExperienceTrade> current = under.stream().filter(r -> r.getSegmentNo() == segment).toList();
        List<Boolean> rounds = gapRounds(rows);
        int broken = (int) rounds.stream().filter(b -> b).count();
        List<AiTraderExperienceTrade> keptRows = marked(rows, MARK_KEPT);
        List<AiTraderExperienceTrade> brokenRows = marked(rows, MARK_BROKEN);
        return new Tally(under.size(),
                (int) under.stream().filter(r -> r.getNet().signum() > 0).count(),
                (int) under.stream().filter(r -> r.getNet().signum() < 0).count(),
                sum(under), days(under),
                current.size(), sum(current), days(current),
                rounds.size() - broken, broken,
                keptRows.size(), sum(keptRows), days(keptRows), brokenRows.size(), sum(brokenRows), days(brokenRows),
                count(rows, MARK_MISCITED));
    }

    /**
     * 这些大类的账（键是大类编号），每个都有：从 entries 里挑出挂在大类下面的条目，名下单子合起来算。
     * 主人标了不算数的单子不算
     */
    public Map<Long, Tally> groupTallies(List<AiTraderExperienceGroup> groups, List<AiTraderExperience> entries) {
        List<AiTraderExperience> members = entries.stream().filter(e -> e.getGroupId() != null).toList();
        return groupTallies(groups, members, members.isEmpty() ? List.of() : rows(members));
    }

    /**
     * 同上，名下单子行已经查好。合起来的那份（under 系列）全算、同一笔只算一次；
     * 转正那份（segment 系列）只算能转正的格子、去掉各条新增时自带的单子、只算大类当前段的
     */
    private Map<Long, Tally> groupTallies(List<AiTraderExperienceGroup> groups, List<AiTraderExperience> entries,
                                          List<AiTraderExperienceTrade> rows) {
        if (groups.isEmpty()) {
            return Map.of();
        }
        Set<Long> stale = planStore.stalePositionIds(groups.getFirst().getTraderId());
        Map<Long, List<AiTraderExperienceTrade>> byEntry = rows.stream()
                .filter(r -> !stale.contains(r.getPositionId()))
                .collect(Collectors.groupingBy(AiTraderExperienceTrade::getExperienceId));
        Map<Long, List<AiTraderExperience>> byGroup = byGroup(entries);
        Map<Long, Tally> out = new HashMap<>();
        for (AiTraderExperienceGroup g : groups) {
            List<AiTraderExperienceTrade> all = new ArrayList<>();
            List<AiTraderExperienceTrade> countable = new ArrayList<>();
            for (AiTraderExperience m : byGroup.getOrDefault(g.getId(), List.of())) {
                for (AiTraderExperienceTrade r : byEntry.getOrDefault(m.getId(), List.of())) {
                    all.add(r);
                    // 新增时自带的单子是拿来立这一条的，不算进转正
                    boolean born = Objects.equals(r.getReviewId(), m.getCreatedReviewId());
                    boolean inSegment = g.getSegmentReviewId() == null || r.getReviewId() > g.getSegmentReviewId();
                    if (PROMOTE_SLOTS.contains(m.getSlot()) && !born && inSegment) {
                        countable.add(r);
                    }
                }
            }
            out.put(g.getId(), groupTally(all, countable));
        }
        return out;
    }

    /** 大类的一份账：all 是下面条目名下的全部行，countable 是能算进转正的那几行；都按仓位去重 */
    static Tally groupTally(List<AiTraderExperienceTrade> all, List<AiTraderExperienceTrade> countable) {
        List<AiTraderExperienceTrade> under = distinct(all, MARK_UNDER);
        List<AiTraderExperienceTrade> current = distinct(countable, MARK_UNDER);
        List<AiTraderExperienceTrade> gap = distinctGap(all);
        List<Boolean> rounds = gapRounds(gap);
        int broken = (int) rounds.stream().filter(b -> b).count();
        List<AiTraderExperienceTrade> keptRows = marked(gap, MARK_KEPT);
        List<AiTraderExperienceTrade> brokenRows = marked(gap, MARK_BROKEN);
        return new Tally(under.size(),
                (int) under.stream().filter(r -> r.getNet().signum() > 0).count(),
                (int) under.stream().filter(r -> r.getNet().signum() < 0).count(),
                sum(under), days(under),
                current.size(), sum(current), days(current),
                rounds.size() - broken, broken,
                keptRows.size(), sum(keptRows), days(keptRows), brokenRows.size(), sum(brokenRows), days(brokenRows),
                distinct(all, MARK_MISCITED).size());
    }

    /** 这种标记的行，同一笔只留一行 */
    private static List<AiTraderExperienceTrade> distinct(List<AiTraderExperienceTrade> rows, String mark) {
        Map<Long, AiTraderExperienceTrade> byPosition = new LinkedHashMap<>();
        rows.stream().filter(r -> mark.equals(r.getMark())).forEach(r -> byPosition.putIfAbsent(r.getPositionId(), r));
        return new ArrayList<>(byPosition.values());
    }

    /** 守、破的行，同一笔只留一行：在哪一条下面破了就算破 */
    private static List<AiTraderExperienceTrade> distinctGap(List<AiTraderExperienceTrade> rows) {
        Map<Long, AiTraderExperienceTrade> byPosition = new LinkedHashMap<>();
        for (AiTraderExperienceTrade r : rows) {
            if (MARK_BROKEN.equals(r.getMark())
                    || MARK_KEPT.equals(r.getMark()) && !byPosition.containsKey(r.getPositionId())) {
                byPosition.put(r.getPositionId(), r);
            }
        }
        return new ArrayList<>(byPosition.values());
    }

    /**
     * 守、破的单子按开仓那一轮分开，每一轮给出算不算破：同一轮开的几笔算一次，其中有一笔破就算破。
     * 几个币各跑各的轮时，同时在跑的（时段有交集或首尾相接）算同一轮；认不出是哪一轮开的单子各算一次。
     * 持仓途中才破的也按开仓那一轮并
     */
    private static List<Boolean> gapRounds(List<AiTraderExperienceTrade> rows) {
        List<AiTraderExperienceTrade> marked = rows.stream()
                .filter(r -> MARK_KEPT.equals(r.getMark()) || MARK_BROKEN.equals(r.getMark())).toList();
        List<Boolean> rounds = new ArrayList<>();
        marked.stream().filter(r -> r.getOpenRoundFrom() == null).forEach(r -> rounds.add(MARK_BROKEN.equals(r.getMark())));
        // 其余按开跑的先后排：开跑时上一组还没跑完的，并进上一组
        long groupTo = Long.MIN_VALUE;
        for (AiTraderExperienceTrade r : marked.stream().filter(x -> x.getOpenRoundFrom() != null)
                .sorted(Comparator.comparingLong(AiTraderExperienceTrade::getOpenRoundFrom)).toList()) {
            boolean broken = MARK_BROKEN.equals(r.getMark());
            if (r.getOpenRoundFrom() <= groupTo) {
                rounds.set(rounds.size() - 1, rounds.getLast() || broken);
            } else {
                rounds.add(broken);
            }
            groupTo = Math.max(groupTo, r.getOpenRoundTo());
        }
        return rounds;
    }

    /** trader 看得到的条目（没归类的）：规律，和破满 {@value #GAP_SHOWN_BROKEN} 次的执行缺口 */
    public static boolean shown(AiTraderExperience e, Tally t) {
        return AiTraderExperience.KIND_RULE.equals(e.getKind())
                || AiTraderExperience.KIND_GAP.equals(e.getKind()) && t.broken() >= GAP_SHOWN_BROKEN;
    }

    /** trader 看得到的大类：转正的，和合起来破满 {@value #GAP_SHOWN_BROKEN} 次的执行缺口类 */
    public static boolean shown(AiTraderExperienceGroup g, Tally t) {
        return AiTraderExperience.KIND_RULE.equals(g.getKind())
                || AiTraderExperience.KIND_GAP.equals(g.getKind()) && t.broken() >= GAP_SHOWN_BROKEN;
    }

    /** 大类的类编号（词表里的前缀加编号） */
    public static String groupRef(PromptCatalog prompts, long groupId, AgentLang lang) {
        return prompts.get(lang, "reviewer.op.groupRef") + groupId;
    }

    // ==================== 复盘落账 ====================

    /**
     * 逐行独立生效；不合法的行丢弃记日志，不中断。reviewId 是这篇统一复盘的决策行编号。
     * 同一条经验一篇只认第一行归类。
     * trades：本期单子，归类和新增里的仓位编号只认这些
     */
    public Applied apply(long traderId, int roundNo, Long reviewId, List<Op> ops, AgentLang lang,
                         Map<Long, PeriodTrade> trades) {
        // 只为数现役的发现有几条：发现有上限
        List<AiTraderExperience> actives = live(traderId, roundNo).entries();
        Set<Long> judged = new HashSet<>();
        int applied = 0;
        int dropped = 0;
        for (Op op : ops) {
            boolean ok = switch (op) {
                case Classify c -> judged.add(c.id()) && classify(traderId, roundNo, reviewId, c, trades);
                case Add a -> add(traderId, roundNo, reviewId, a, lang, trades);
                case Finding f -> finding(traderId, roundNo, reviewId, f, actives, lang);
                case Delete d -> delete(traderId, roundNo, reviewId, d);
                case NewGroup n -> newGroup(traderId, roundNo, reviewId, n, lang);
                case MoveToGroup m -> moveToGroup(traderId, roundNo, reviewId, m);
                case RenameGroup r -> renameGroup(traderId, roundNo, r, lang);
                case Ungroup u -> ungroup(traderId, roundNo, reviewId, u);
                case DeleteGroup d -> deleteGroup(traderId, roundNo, reviewId, d);
            };
            if (ok) {
                applied++;
            } else {
                dropped++;
                log.info("[Ledger] 丢弃操作 traderId={} op={}", traderId, op);
            }
        }
        return new Applied(applied, dropped);
    }

    /** 现役条目的归类：标记对得上种类、编号都在本期，才逐笔记下 */
    private boolean classify(long traderId, int roundNo, Long reviewId, Classify c, Map<Long, PeriodTrade> trades) {
        AiTraderExperience e = owned(traderId, c.id());
        if (!lesson(e, roundNo) || !fits(classifyMarks(e), c.marks(), trades)) {
            return false;
        }
        record(e, reviewId, c.marks(), trades);
        return true;
    }

    /** 这条经验的归类行能用哪几个标记：执行缺口是守、破，假设和规律是名下、引用不符 */
    private static Set<String> classifyMarks(AiTraderExperience e) {
        return AiTraderExperience.KIND_GAP.equals(e.getKind())
                ? Set.of(MARK_KEPT, MARK_BROKEN) : Set.of(MARK_UNDER, MARK_MISCITED);
    }

    /**
     * 各笔单笔复盘的归类行合成每条经验一行，交给 {@link #apply}。
     * 先逐笔筛：条目得是现役的假设、规律或执行缺口，标记对得上条目种类，仓位编号只能是这一笔自己的，
     * 同一笔对同一条目只认第一行；不合的行丢掉。再按 actives 的顺序把各笔的标记并到一起，一笔都没有的条目不出行
     *
     * @param byPosition 仓位编号 → 这一笔单笔复盘写的归类行
     */
    public static List<Classify> mergeDebriefs(Map<Long, List<Classify>> byPosition, List<AiTraderExperience> actives) {
        Map<Long, List<Mark>> merged = new LinkedHashMap<>();
        for (AiTraderExperience e : actives) {
            if (!AiTraderExperience.KIND_FINDING.equals(e.getKind())) {
                merged.put(e.getId(), new ArrayList<>());
            }
        }
        Map<Long, AiTraderExperience> byId = actives.stream().collect(Collectors.toMap(AiTraderExperience::getId, e -> e));
        byPosition.forEach((positionId, lines) -> {
            Set<Long> seen = new HashSet<>();
            for (Classify c : lines) {
                List<Mark> marks = merged.get(c.id());
                if (marks == null || !seen.add(c.id())) {
                    continue;
                }
                Set<String> allowed = classifyMarks(byId.get(c.id()));
                if (c.marks().stream().allMatch(m -> m.positionId() == positionId && allowed.contains(m.mark()))) {
                    marks.addAll(c.marks());
                }
            }
        });
        return merged.entrySet().stream().filter(e -> !e.getValue().isEmpty())
                .map(e -> new Classify(e.getKey(), List.copyOf(e.getValue()))).toList();
    }

    /** 标记都是认的那几个，编号都在本期单子里 */
    private static boolean fits(Set<String> allowed, List<Mark> marks, Map<Long, PeriodTrade> trades) {
        return marks.stream().allMatch(m -> allowed.contains(m.mark()) && trades.containsKey(m.positionId()));
    }

    /** 逐笔记下，挂在这篇复盘上，段号取条目当前的段；这条经验名下已经有的那笔不再记 */
    private void record(AiTraderExperience e, Long reviewId, List<Mark> marks, Map<Long, PeriodTrade> trades) {
        for (Mark m : marks) {
            PeriodTrade t = trades.get(m.positionId());
            AiTraderExperienceTrade row = new AiTraderExperienceTrade();
            row.setExperienceId(e.getId());
            row.setPositionId(m.positionId());
            row.setReviewId(reviewId);
            row.setMark(m.mark());
            row.setNet(t.net());
            row.setClosedDay(t.closedDay());
            row.setOpenRoundFrom(t.openRoundFrom());
            row.setOpenRoundTo(t.openRoundTo());
            row.setSegmentNo(e.getSegmentNo());
            tradeMapper.insertIgnore(row);
        }
    }

    /** 新增行合法：格子是收的那三个，正文与证据非空，单子类型是认识的 */
    private static boolean valid(Add a) {
        return ADD_SLOTS.contains(a.slot()) && !blank(a.text()) && !blank(a.evidence())
                && (blank(a.playType()) || TradeGuard.PLAY_TYPES.contains(a.playType().trim().toUpperCase(Locale.ROOT)));
    }

    /** 新增一条，连同它末尾列的本期单子（执行缺口带守、破，假设带名下）；条数没有上限，不归类。来源是本局的条目才记 */
    private boolean add(long traderId, int roundNo, Long reviewId, Add a, AgentLang lang, Map<Long, PeriodTrade> trades) {
        boolean gap = AiTraderExperience.SLOT_EXEC.equals(a.slot());
        if (!valid(a) || !fits(gap ? Set.of(MARK_KEPT, MARK_BROKEN) : Set.of(MARK_UNDER), a.marks(), trades)) {
            return false;
        }
        AiTraderExperience e = entry(traderId, roundNo, reviewId, a, lang);
        AiTraderExperience source = a.sourceId() == null ? null : owned(traderId, a.sourceId());
        if (source != null && Objects.equals(source.getRoundNo(), roundNo)) {
            e.setSourceId(source.getId());
        }
        expMapper.insert(e);
        record(e, reviewId, a.marks(), trades);
        return true;
    }

    private boolean finding(long traderId, int roundNo, Long reviewId, Finding f, List<AiTraderExperience> actives, AgentLang lang) {
        if (blank(f.text()) || blank(f.evidence())
                || actives.stream().filter(e -> AiTraderExperience.KIND_FINDING.equals(e.getKind())).count() >= MAX_FINDINGS) {
            return false;
        }
        AiTraderExperience e = blank(traderId, roundNo, reviewId);
        e.setKind(AiTraderExperience.KIND_FINDING);
        e.setSlot(AiTraderExperience.SLOT_RISK);
        e.setDirection(AiTraderExperience.DIR_EXECUTION);
        e.setText(cut(f.text(), textMax(lang)));
        e.setEvidence(cut(f.evidence(), evidenceMax(lang)));
        expMapper.insert(e);
        actives.add(e);
        return true;
    }

    /** 删除：只对没钉住的现役假设和执行缺口生效，效果是退役并记理由 */
    private boolean delete(long traderId, int roundNo, Long reviewId, Delete d) {
        AiTraderExperience e = owned(traderId, d.id());
        if (!lesson(e, roundNo) || blank(d.reason())
                || !(AiTraderExperience.KIND_HYPOTHESIS.equals(e.getKind()) || AiTraderExperience.KIND_GAP.equals(e.getKind()))
                || Boolean.TRUE.equals(e.getPinned())) {
            return false;
        }
        retire(e, reviewId, d.reason());
        return true;
    }

    /** 建类：列的条目都合格、能放进同一类才建；归进了已转正的条目，大类直接算规律，当场另起一段 */
    private boolean newGroup(long traderId, int roundNo, Long reviewId, NewGroup n, AgentLang lang) {
        List<AiTraderExperience> members = lessons(traderId, roundNo, n.members());
        if (blank(n.name()) || members == null) {
            return false;
        }
        AiTraderExperience first = members.getFirst();
        boolean gap = AiTraderExperience.KIND_GAP.equals(first.getKind());
        if (!members.stream().allMatch(e -> fitsGroup(e, gap, first.getDirection()))) {
            return false;
        }
        boolean rule = !gap && members.stream().anyMatch(e -> AiTraderExperience.KIND_RULE.equals(e.getKind()));
        AiTraderExperienceGroup g = new AiTraderExperienceGroup();
        g.setTraderId(traderId);
        g.setRoundNo(roundNo);
        g.setName(cut(n.name(), textMax(lang)));
        g.setKind(gap ? AiTraderExperience.KIND_GAP : rule ? AiTraderExperience.KIND_RULE : AiTraderExperience.KIND_HYPOTHESIS);
        g.setPromoted(false);
        g.setDirection(first.getDirection());
        g.setStatus(AiTraderExperience.STATUS_ACTIVE);
        g.setSegmentReviewId(rule ? reviewId : null);
        g.setIdleReviews(0);
        g.setPinned(false);
        g.setCreatedReviewId(reviewId);
        groupMapper.insert(g);
        bind(members, g.getId(), reviewId);
        return true;
    }

    /** 归入：大类得是本局现役的，列的条目都合格、和大类同一类；归进了已转正的条目，假设大类直接算规律、另起一段 */
    private boolean moveToGroup(long traderId, int roundNo, Long reviewId, MoveToGroup m) {
        AiTraderExperienceGroup g = ownedGroup(traderId, m.groupId());
        List<AiTraderExperience> members = lessons(traderId, roundNo, m.members());
        if (!liveGroup(g, roundNo) || members == null || !members.stream()
                .allMatch(e -> fitsGroup(e, AiTraderExperience.KIND_GAP.equals(g.getKind()), g.getDirection()))) {
            return false;
        }
        bind(members, g.getId(), reviewId);
        if (AiTraderExperience.KIND_HYPOTHESIS.equals(g.getKind())
                && members.stream().anyMatch(e -> AiTraderExperience.KIND_RULE.equals(e.getKind()))) {
            move(g, AiTraderExperience.KIND_RULE, false, reviewId);
        }
        return true;
    }

    private boolean renameGroup(long traderId, int roundNo, RenameGroup r, AgentLang lang) {
        AiTraderExperienceGroup g = ownedGroup(traderId, r.groupId());
        if (!liveGroup(g, roundNo) || blank(r.name())) {
            return false;
        }
        g.setName(cut(r.name(), textMax(lang)));
        groupMapper.update(null, updGroup(g.getId()).set(AiTraderExperienceGroup::getName, g.getName()));
        return true;
    }

    /** 移出：列的条目都得在大类里；退回没归类后闲置从头数 */
    private boolean ungroup(long traderId, int roundNo, Long reviewId, Ungroup u) {
        List<AiTraderExperience> members = lessons(traderId, roundNo, u.members());
        if (members == null || members.stream().anyMatch(e -> e.getGroupId() == null)) {
            return false;
        }
        Set<Long> old = members.stream().map(AiTraderExperience::getGroupId).collect(Collectors.toSet());
        for (AiTraderExperience e : members) {
            e.setGroupId(null);
            e.setIdleReviews(0);
            expMapper.update(null, upd(e.getId())
                    .set(AiTraderExperience::getGroupId, null)
                    .set(AiTraderExperience::getIdleReviews, 0));
        }
        afterLeave(old, reviewId);
        return true;
    }

    /** 删除大类：没转正、没钉住的现役大类退役，下面的条目随它一起不再生效 */
    private boolean deleteGroup(long traderId, int roundNo, Long reviewId, DeleteGroup d) {
        AiTraderExperienceGroup g = ownedGroup(traderId, d.groupId());
        if (!liveGroup(g, roundNo) || blank(d.reason()) || AiTraderExperience.KIND_RULE.equals(g.getKind())
                || pinned(g, members(List.of(g.getId())))) {
            return false;
        }
        retire(g, reviewId, d.reason());
        return true;
    }

    /** 归类操作列的条目：都得是本局现役的假设、规律或执行缺口，一条不对整行不认；一条都没列也不认（都返回 null） */
    private List<AiTraderExperience> lessons(long traderId, int roundNo, List<Long> ids) {
        if (ids.isEmpty()) {
            return null;
        }
        List<AiTraderExperience> out = new ArrayList<>();
        for (Long id : new LinkedHashSet<>(ids)) {
            AiTraderExperience e = owned(traderId, id);
            if (!lesson(e, roundNo)) {
                return null;
            }
            out.add(e);
        }
        return out;
    }

    /** 本局现役、不是发现，挂在大类下面的那个大类也得现役 */
    private boolean lesson(AiTraderExperience e, int roundNo) {
        return e != null && Objects.equals(e.getRoundNo(), roundNo)
                && AiTraderExperience.STATUS_ACTIVE.equals(e.getStatus())
                && !AiTraderExperience.KIND_FINDING.equals(e.getKind())
                && (e.getGroupId() == null || liveGroup(groupMapper.selectById(e.getGroupId()), roundNo));
    }

    private static boolean liveGroup(AiTraderExperienceGroup g, int roundNo) {
        return g != null && Objects.equals(g.getRoundNo(), roundNo) && AiTraderExperience.STATUS_ACTIVE.equals(g.getStatus());
    }

    /** 能不能放进这一类：执行缺口只和执行缺口放一起，方向一致 */
    private static boolean fitsGroup(AiTraderExperience e, boolean gap, String direction) {
        return AiTraderExperience.KIND_GAP.equals(e.getKind()) == gap && Objects.equals(e.getDirection(), direction);
    }

    /** 条目挂到这个大类下；它们原来所在的大类跟着看一遍（见 afterLeave） */
    private void bind(List<AiTraderExperience> members, long groupId, Long reviewId) {
        Set<Long> old = new HashSet<>();
        for (AiTraderExperience e : members) {
            if (e.getGroupId() != null && e.getGroupId() != groupId) {
                old.add(e.getGroupId());
            }
            e.setGroupId(groupId);
            expMapper.update(null, upd(e.getId()).set(AiTraderExperience::getGroupId, groupId));
        }
        afterLeave(old, reviewId);
    }

    /**
     * 有条目离开这几个现役大类之后：下面一条都不剩就删掉，主人钉住的留着；
     * 只因为归进了规律才算规律的，剩下的条目里没有规律了就退回假设、另起一段（算钉住的不退）
     */
    private void afterLeave(Collection<Long> groupIds, Long reviewId) {
        for (Long id : groupIds) {
            AiTraderExperienceGroup g = groupMapper.selectById(id);
            if (!AiTraderExperience.STATUS_ACTIVE.equals(g.getStatus())) {
                continue;
            }
            List<AiTraderExperience> left = members(List.of(id));
            if (left.isEmpty()) {
                if (!Boolean.TRUE.equals(g.getPinned())) {
                    groupMapper.deleteById(id);
                }
            } else if (AiTraderExperience.KIND_RULE.equals(g.getKind()) && !Boolean.TRUE.equals(g.getPromoted())
                    && left.stream().noneMatch(e -> AiTraderExperience.KIND_RULE.equals(e.getKind())) && !pinned(g, left)) {
                move(g, AiTraderExperience.KIND_HYPOTHESIS, false, reviewId);
            }
        }
    }

    /** 大类算不算钉住：它自己钉住了，或下面有钉住的条目 */
    private static boolean pinned(AiTraderExperienceGroup g, List<AiTraderExperience> members) {
        return Boolean.TRUE.equals(g.getPinned()) || members.stream().anyMatch(e -> Boolean.TRUE.equals(e.getPinned()));
    }

    // ==================== 复盘结账 ====================

    /**
     * 复盘落账后代码结账。本篇新记的单子是挂在这篇复盘上的行，引用不符不算。
     * 没归类的条目：转正、降级只判本篇有新单子记进名下的，本篇新建的不判转正；
     * 闲置：本篇有新单子记进名下、守、破的清零；没有的加一，满 {@value #IDLE_RETIRE} 篇退役，
     * 钉住的、本篇新建的、已转正的限制型不加一。
     * 归进大类的条目自己不判，看大类：下面任何一条本篇有新单子，就算大类有新单子，规矩同上，转正、降级看大类转正那份账；
     * 大类自己钉住或下面有钉住的条目，就不降级、不加闲置；大类降级时下面的规律一起降回假设。
     * 发现不管。hasClosed：本期有没有已了结的单子，一笔都没有就什么都不动
     */
    public List<Change> settle(long traderId, int roundNo, long reviewId, boolean hasClosed, AgentLang lang) {
        Live live = live(traderId, roundNo);
        List<AiTraderExperience> entries = live.lessons();
        if (!hasClosed || entries.isEmpty()) {
            return List.of();
        }
        List<AiTraderExperienceTrade> rows = rows(entries);
        Map<Long, Tally> tallies = tallies(entries, rows);
        Set<Long> under = recordedBy(rows, reviewId, Set.of(MARK_UNDER));
        Set<Long> recorded = recordedBy(rows, reviewId, Set.of(MARK_UNDER, MARK_KEPT, MARK_BROKEN));
        List<Change> changes = new ArrayList<>();
        for (AiTraderExperience e : entries) {
            if (e.getGroupId() != null) {
                continue;
            }
            Tally t = tallies.get(e.getId());
            boolean created = Objects.equals(e.getCreatedReviewId(), reviewId);
            if (under.contains(e.getId())) {
                if (!created && promotes(e, t)) {
                    move(e, AiTraderExperience.KIND_RULE, reviewId);
                    changes.add(new Change(ChangeKind.PROMOTED, "#" + e.getId(), e.getText(), t, null));
                } else if (demotes(e, t)) {
                    move(e, AiTraderExperience.KIND_HYPOTHESIS, reviewId);
                    changes.add(new Change(ChangeKind.DEMOTED, "#" + e.getId(), e.getText(), t, null));
                }
            }
            // 已转正的限制型没有新单子＝被守住了
            boolean keptRestriction = AiTraderExperience.KIND_RULE.equals(e.getKind())
                    && AiTraderExperience.DIR_RESTRICTION.equals(e.getDirection());
            int idle;
            if (recorded.contains(e.getId())) {
                idle = 0;
            } else if (Boolean.TRUE.equals(e.getPinned()) || created || keptRestriction) {
                continue;
            } else {
                idle = e.getIdleReviews() + 1;
            }
            if (idle >= IDLE_RETIRE) {
                retire(e, reviewId, prompts.get(lang, "reviewer.retire.idle", Map.of("n", IDLE_RETIRE)));
                changes.add(new Change(ChangeKind.RETIRED, "#" + e.getId(), e.getText(), t, null));
            } else if (idle != e.getIdleReviews()) {
                e.setIdleReviews(idle);
                expMapper.update(null, upd(e.getId()).set(AiTraderExperience::getIdleReviews, idle));
            }
        }
        Map<Long, List<AiTraderExperience>> byGroup = byGroup(entries);
        Map<Long, Tally> groupTallies = groupTallies(live.groups(), entries, rows);
        for (AiTraderExperienceGroup g : live.groups()) {
            List<AiTraderExperience> members = byGroup.getOrDefault(g.getId(), List.of());
            Tally t = groupTallies.get(g.getId());
            boolean created = Objects.equals(g.getCreatedReviewId(), reviewId);
            boolean pinned = pinned(g, members);
            String ref = groupRef(prompts, g.getId(), lang);
            if (members.stream().anyMatch(m -> under.contains(m.getId()))) {
                if (!created && promotes(g, t)) {
                    move(g, AiTraderExperience.KIND_RULE, true, reviewId);
                    changes.add(new Change(ChangeKind.PROMOTED, ref, g.getName(), t, null));
                } else if (!pinned && demotes(g, t)) {
                    demote(g, members, reviewId);
                    changes.add(new Change(ChangeKind.DEMOTED, ref, g.getName(), t, null));
                }
            }
            boolean keptRestriction = AiTraderExperience.KIND_RULE.equals(g.getKind())
                    && AiTraderExperience.DIR_RESTRICTION.equals(g.getDirection());
            int idle;
            if (members.stream().anyMatch(m -> recorded.contains(m.getId()))) {
                idle = 0;
            } else if (pinned || created || keptRestriction) {
                continue;
            } else {
                idle = g.getIdleReviews() + 1;
            }
            if (idle >= IDLE_RETIRE) {
                retire(g, reviewId, prompts.get(lang, "reviewer.retire.idle", Map.of("n", IDLE_RETIRE)));
                changes.add(new Change(ChangeKind.RETIRED, ref, g.getName(), t, null));
            } else if (idle != g.getIdleReviews()) {
                g.setIdleReviews(idle);
                groupMapper.update(null, updGroup(g.getId()).set(AiTraderExperienceGroup::getIdleReviews, idle));
            }
        }
        return changes;
    }

    /** 这篇复盘新记了这几种标记的条目 */
    private static Set<Long> recordedBy(List<AiTraderExperienceTrade> rows, long reviewId, Set<String> marks) {
        return rows.stream()
                .filter(r -> Objects.equals(r.getReviewId(), reviewId) && marks.contains(r.getMark()))
                .map(AiTraderExperienceTrade::getExperienceId)
                .collect(Collectors.toSet());
    }

    /** 入场条件、风险限制的假设，当前段名下够笔数、够平仓日，合计站在它这边 */
    private static boolean promotes(AiTraderExperience e, Tally t) {
        return AiTraderExperience.KIND_HYPOTHESIS.equals(e.getKind()) && PROMOTE_SLOTS.contains(e.getSlot())
                && t.segmentUnder() >= PROMOTE_TRADES && t.segmentDays() >= PROMOTE_DAYS
                && favours(e.getDirection(), t.segmentNet());
    }

    /** 假设大类，转正那份账够笔数、够平仓日，合计站在它这边；执行缺口类不转正 */
    private static boolean promotes(AiTraderExperienceGroup g, Tally t) {
        return AiTraderExperience.KIND_HYPOTHESIS.equals(g.getKind())
                && t.segmentUnder() >= PROMOTE_TRADES && t.segmentDays() >= PROMOTE_DAYS
                && favours(g.getDirection(), t.segmentNet());
    }

    /** 规律转正后名下满笔数、合计反过来；钉住的不降 */
    private static boolean demotes(AiTraderExperience e, Tally t) {
        return AiTraderExperience.KIND_RULE.equals(e.getKind()) && !Boolean.TRUE.equals(e.getPinned())
                && t.segmentUnder() >= DEMOTE_TRADES && favours(e.getDirection(), t.segmentNet().negate());
    }

    /** 规律大类转正后那份账满笔数、合计反过来（钉住的由调用方挡） */
    private static boolean demotes(AiTraderExperienceGroup g, Tally t) {
        return AiTraderExperience.KIND_RULE.equals(g.getKind())
                && t.segmentUnder() >= DEMOTE_TRADES && favours(g.getDirection(), t.segmentNet().negate());
    }

    /** 合计站在它这边：限制型是小于 0，其余大于 0；等于 0 哪边都不算 */
    static boolean favours(String direction, BigDecimal net) {
        return AiTraderExperience.DIR_RESTRICTION.equals(direction) ? net.signum() < 0 : net.signum() > 0;
    }

    /** 转正或降级：换种类，从这篇复盘之后另起一段 */
    private void move(AiTraderExperience e, String kind, long reviewId) {
        e.setKind(kind);
        e.setSegmentNo(e.getSegmentNo() + 1);
        e.setSegmentReviewId(reviewId);
        expMapper.update(null, upd(e.getId())
                .set(AiTraderExperience::getKind, kind)
                .set(AiTraderExperience::getSegmentNo, e.getSegmentNo())
                .set(AiTraderExperience::getSegmentReviewId, reviewId));
    }

    /** 大类降回假设，下面的规律一起降 */
    private void demote(AiTraderExperienceGroup g, List<AiTraderExperience> members, long reviewId) {
        move(g, AiTraderExperience.KIND_HYPOTHESIS, false, reviewId);
        members.stream().filter(m -> AiTraderExperience.KIND_RULE.equals(m.getKind()))
                .forEach(m -> move(m, AiTraderExperience.KIND_HYPOTHESIS, reviewId));
    }

    /**
     * 按影子单判退回，每日反思把这一期的影子单记上编号之后调：转正的限制型（没归类的条目，或大类，大类数下面各条合起来的），
     * 这一段拦下的影子单满 {@value #DEMOTE_TRADES} 张、来自至少 {@value #PROMOTE_DAYS} 个不同的日子、要是都做了合计是赚的，
     * 而且这一段违反它的真单合计不是亏的（一笔违反的都没有也算），就退回假设。钉住的不退。这一期一笔真单都没有也照判
     */
    public List<Change> settleShadows(long traderId, int roundNo, long reviewId, AgentLang lang) {
        Live live = live(traderId, roundNo);
        List<AiTraderExperience> entries = live.lessons();
        Map<Long, List<AiTraderShadow>> byRef = byRef(shadows.reviewed(traderId, roundNo));
        if (entries.isEmpty() || byRef.isEmpty()) {
            return List.of();
        }
        List<AiTraderExperienceTrade> rows = rows(entries);
        Map<Long, Tally> tallies = tallies(entries, rows);
        List<Change> changes = new ArrayList<>();
        for (AiTraderExperience e : entries) {
            if (e.getGroupId() != null || !restrictionRule(e.getKind(), e.getDirection()) || Boolean.TRUE.equals(e.getPinned())) {
                continue;
            }
            Blocked b = Blocked.of(since(byRef.getOrDefault(e.getId(), List.of()), e.getSegmentReviewId()));
            Tally t = tallies.get(e.getId());
            if (returns(b, t)) {
                move(e, AiTraderExperience.KIND_HYPOTHESIS, reviewId);
                changes.add(new Change(ChangeKind.RETURNED, "#" + e.getId(), e.getText(), t, b));
            }
        }
        Map<Long, List<AiTraderExperience>> byGroup = byGroup(entries);
        Map<Long, Tally> groupTallies = groupTallies(live.groups(), entries, rows);
        for (AiTraderExperienceGroup g : live.groups()) {
            List<AiTraderExperience> members = byGroup.getOrDefault(g.getId(), List.of());
            if (!restrictionRule(g.getKind(), g.getDirection()) || pinned(g, members)) {
                continue;
            }
            Blocked b = Blocked.of(since(of(members, byRef), g.getSegmentReviewId()));
            Tally t = groupTallies.get(g.getId());
            if (returns(b, t)) {
                demote(g, members, reviewId);
                changes.add(new Change(ChangeKind.RETURNED, groupRef(prompts, g.getId(), lang), g.getName(), t, b));
            }
        }
        return changes;
    }

    private static boolean restrictionRule(String kind, String direction) {
        return AiTraderExperience.KIND_RULE.equals(kind) && AiTraderExperience.DIR_RESTRICTION.equals(direction);
    }

    /** 拦下的够张数、够日子、合计是赚的，这一段违反它的真单合计不是亏的 */
    private static boolean returns(Blocked b, Tally t) {
        return b.n() >= DEMOTE_TRADES && b.days() >= PROMOTE_DAYS && b.r().signum() > 0 && t.segmentNet().signum() >= 0;
    }

    /** 影子单按它填的条目编号分开；没填的不在里面 */
    private static Map<Long, List<AiTraderShadow>> byRef(List<AiTraderShadow> reviewed) {
        return reviewed.stream().filter(s -> s.getLedgerRef() != null)
                .collect(Collectors.groupingBy(AiTraderShadow::getLedgerRef));
    }

    /** 这几条名下的影子单合在一起 */
    private static List<AiTraderShadow> of(List<AiTraderExperience> members, Map<Long, List<AiTraderShadow>> byRef) {
        return members.stream().flatMap(m -> byRef.getOrDefault(m.getId(), List.of()).stream()).toList();
    }

    /** 这一段的：在 segmentReviewId 那篇之后进反思的；没记过分段就是全部 */
    private static List<AiTraderShadow> since(List<AiTraderShadow> list, Long segmentReviewId) {
        return segmentReviewId == null ? list : list.stream().filter(s -> s.getReviewId() > segmentReviewId).toList();
    }

    /** 大类换种类，从这篇复盘之后另起一段（没有复盘就从头算）；promoted：是不是自己按账转正的 */
    private void move(AiTraderExperienceGroup g, String kind, boolean promoted, Long reviewId) {
        g.setKind(kind);
        g.setPromoted(promoted);
        g.setSegmentReviewId(reviewId);
        groupMapper.update(null, updGroup(g.getId())
                .set(AiTraderExperienceGroup::getKind, kind)
                .set(AiTraderExperienceGroup::getPromoted, promoted)
                .set(AiTraderExperienceGroup::getSegmentReviewId, reviewId));
    }

    /** 停用：记理由，从大类里拿出来，原来的大类跟着看一遍（见 afterLeave） */
    private void retire(AiTraderExperience e, Long reviewId, String reason) {
        Long group = e.getGroupId();
        e.setStatus(AiTraderExperience.STATUS_RETIRED);
        e.setRetiredReviewId(reviewId);
        e.setRetireReason(cut(reason, 255));
        e.setGroupId(null);
        expMapper.update(null, upd(e.getId())
                .set(AiTraderExperience::getStatus, AiTraderExperience.STATUS_RETIRED)
                .set(AiTraderExperience::getRetiredReviewId, reviewId)
                .set(AiTraderExperience::getRetireReason, e.getRetireReason())
                .set(AiTraderExperience::getGroupId, null));
        if (group != null) {
            afterLeave(Set.of(group), reviewId);
        }
    }

    private void retire(AiTraderExperienceGroup g, Long reviewId, String reason) {
        g.setStatus(AiTraderExperience.STATUS_RETIRED);
        g.setRetiredReviewId(reviewId);
        g.setRetireReason(cut(reason, 255));
        groupMapper.update(null, updGroup(g.getId())
                .set(AiTraderExperienceGroup::getStatus, AiTraderExperience.STATUS_RETIRED)
                .set(AiTraderExperienceGroup::getRetiredReviewId, reviewId)
                .set(AiTraderExperienceGroup::getRetireReason, g.getRetireReason()));
    }

    // ==================== 注入 trader ====================

    /**
     * 现役里 trader 看得到的渲染成紧凑文本：标题行，看得到的大类（大类一行，下面列全部条目），
     * 再是没归类、看得到的条目按单子类型分组；一条都没有返回 null
     */
    public String render(long traderId, int roundNo, AgentLang lang) {
        Live live = live(traderId, roundNo);
        List<AiTraderExperience> entries = live.lessons();
        List<AiTraderShadow> reviewed = shadows.reviewed(traderId, roundNo);
        Map<Long, List<AiTraderShadow>> byRef = byRef(reviewed);
        // 一条经验都没有时只剩末尾影子单那一行
        List<AiTraderExperienceTrade> rows = entries.isEmpty() ? List.of() : rows(entries);
        Map<Long, Tally> tallies = entries.isEmpty() ? Map.of() : tallies(entries, rows);
        Map<Long, Tally> groupTallies = groupTallies(live.groups(), entries, rows);
        Map<Long, List<AiTraderExperience>> byGroup = byGroup(entries);
        List<AiTraderExperienceGroup> groups = live.groups().stream()
                .filter(g -> byGroup.containsKey(g.getId()) && shown(g, groupTallies.get(g.getId()))).toList();
        List<AiTraderExperience> singles = entries.stream()
                .filter(e -> e.getGroupId() == null && shown(e, tallies.get(e.getId()))).toList();
        if (groups.isEmpty() && singles.isEmpty() && reviewed.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.label.ledgerTitle")).append('\n');
        for (AiTraderExperienceGroup g : groups) {
            List<AiTraderExperience> members = byGroup.get(g.getId());
            sb.append(row(groupRef(prompts, g.getId(), lang), g.getKind(), g.getDirection(), g.getName(),
                    groupTallies.get(g.getId()), lang)).append(blocked(of(members, byRef), g.getDirection(), lang)).append('\n');
            for (AiTraderExperience m : members) {
                sb.append(memberRow(m, g, tallies.get(m.getId()), lang))
                        .append(blocked(byRef.getOrDefault(m.getId(), List.of()), m.getDirection(), lang)).append('\n');
            }
        }
        Map<String, List<AiTraderExperience>> byPlay = new LinkedHashMap<>();
        for (AiTraderExperience e : singles) {
            byPlay.computeIfAbsent(Objects.toString(e.getPlayType(), ""), k -> new ArrayList<>()).add(e);
        }
        for (Map.Entry<String, List<AiTraderExperience>> g : byPlay.entrySet()) {
            sb.append(prompts.get(lang, "trader.label.ledgerGroup", Map.of("play",
                    g.getKey().isEmpty() ? prompts.get(lang, "trader.label.ledgerGeneral") : g.getKey()))).append('\n');
            for (AiTraderExperience e : g.getValue()) {
                sb.append(row("#" + e.getId(), e.getKind(), e.getDirection(), e.getText(), tallies.get(e.getId()), lang))
                        .append(blocked(byRef.getOrDefault(e.getId(), List.of()), e.getDirection(), lang)).append('\n');
            }
        }
        if (!reviewed.isEmpty()) {
            Blocked longs = Blocked.of(reviewed.stream().filter(s -> "LONG".equals(s.getSide())).toList());
            Blocked shorts = Blocked.of(reviewed.stream().filter(s -> !"LONG".equals(s.getSide())).toList());
            sb.append(prompts.get(lang, "trader.label.ledgerShadowTail", Map.of("longN", longs.n(), "longR", money(longs.r()),
                    "shortN", shorts.n(), "shortR", money(shorts.r())))).append('\n');
        }
        return sb.toString();
    }

    /** 行后面的半句：这一条（或这个大类）拦下的影子单几张、要是都做了合计几 R；一张都没有不带 */
    private String blocked(List<AiTraderShadow> list, String direction, AgentLang lang) {
        if (list.isEmpty()) {
            return "";
        }
        Blocked b = Blocked.of(list);
        // 限制型说"拦下"；机会型、执行型只说记影子单时填了它
        return prompts.get(lang, AiTraderExperience.DIR_RESTRICTION.equals(direction)
                ? "trader.label.ledgerBlocked" : "trader.label.ledgerShadowCited", Map.of("n", b.n(), "r", money(b.r())));
    }

    /** trader 现在看得到的条目编号：没归类、看得到的条目，和看得到的大类下面的全部条目；和 {@link #render} 列出来的是同一批 */
    public Set<Long> shownIds(long traderId, int roundNo) {
        Live live = live(traderId, roundNo);
        List<AiTraderExperience> entries = live.lessons();
        if (entries.isEmpty()) {
            return Set.of();
        }
        List<AiTraderExperienceTrade> rows = rows(entries);
        Map<Long, Tally> tallies = tallies(entries, rows);
        Map<Long, Tally> groupTallies = groupTallies(live.groups(), entries, rows);
        Set<Long> shownGroups = live.groups().stream().filter(g -> shown(g, groupTallies.get(g.getId())))
                .map(AiTraderExperienceGroup::getId).collect(Collectors.toSet());
        return entries.stream()
                .filter(e -> e.getGroupId() == null ? shown(e, tallies.get(e.getId())) : shownGroups.contains(e.getGroupId()))
                .map(AiTraderExperience::getId).collect(Collectors.toSet());
    }

    /**
     * 一行（没归类的条目或大类）：规律按方向写照做或违反，引用不符大于 0 才带；执行缺口写碰到几次、做到几次（按开仓那一轮数），
     * 和守的、破的单子各几笔、合计多少（按单子数）。数字都是累计
     */
    private String row(String ref, String kind, String direction, String text, Tally t, AgentLang lang) {
        String kindName = prompts.get(lang, "trader.label.ledgerKind." + kind.toLowerCase(Locale.ROOT));
        if (AiTraderExperience.KIND_GAP.equals(kind)) {
            Map<String, Object> vars = gapVars(t);
            vars.putAll(Map.of("ref", ref, "kind", kindName, "text", text));
            return prompts.get(lang, "trader.label.ledgerRowGap", vars);
        }
        String key = AiTraderExperience.DIR_RESTRICTION.equals(direction)
                ? "trader.label.ledgerRowViolated" : "trader.label.ledgerRowFollowed";
        return prompts.get(lang, key, Map.of(
                "ref", ref,
                "kind", kindName,
                "dir", "·" + prompts.get(lang, "trader.label.ledgerDir." + direction.toLowerCase(Locale.ROOT)),
                "text", text,
                "n", t.under(),
                "wins", t.wins(),
                "losses", t.losses(),
                "net", money(t.net()),
                "miscited", t.miscited() > 0
                        ? prompts.get(lang, "trader.label.ledgerMiscited", Map.of("m", t.miscited())) : ""));
    }

    /** 大类下面的一条：缩进，按大类的方向写照做或违反几笔、合计；执行缺口类写碰到几次、做到几次，和守的、破的单子各几笔、合计 */
    private String memberRow(AiTraderExperience m, AiTraderExperienceGroup g, Tally t, AgentLang lang) {
        if (AiTraderExperience.KIND_GAP.equals(g.getKind())) {
            Map<String, Object> vars = gapVars(t);
            vars.putAll(Map.of("id", m.getId(), "text", m.getText()));
            return prompts.get(lang, "trader.label.ledgerMemberGap", vars);
        }
        String key = AiTraderExperience.DIR_RESTRICTION.equals(g.getDirection())
                ? "trader.label.ledgerMemberViolated" : "trader.label.ledgerMemberFollowed";
        return prompts.get(lang, key, Map.of(
                "id", m.getId(),
                "play", m.getPlayType() == null ? prompts.get(lang, "trader.label.ledgerGeneral") : m.getPlayType(),
                "text", m.getText(), "n", t.under(), "net", money(t.net())));
    }

    /** 执行缺口那一行的数：碰到、做到几次，守的、破的单子各几笔、合计 */
    private static Map<String, Object> gapVars(Tally t) {
        return new HashMap<>(Map.of("met", t.kept() + t.broken(), "kept", t.kept(),
                "keptTrades", t.keptTrades(), "keptNet", money(t.keptNet()),
                "brokenTrades", t.brokenTrades(), "brokenNet", money(t.brokenNet())));
    }

    /** 渲染现役账本并按列写回 ai_trader.memory（trader 一条都看不到就写 null）；返回渲染文本 */
    public String writeMemory(AiTrader trader, AgentLang lang) {
        String rendered = render(trader.getId(), trader.getRoundNo(), lang);
        traderMapper.update(null, new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, trader.getId())
                .set(AiTrader::getMemory, rendered)
                .set(AiTrader::getUpdatedAt, LocalDateTime.now()));
        return rendered;
    }

    /** 这段 memory 是不是账本渲染出来的（两门语言的标题都认） */
    public boolean isRendered(String memory) {
        if (memory == null) {
            return false;
        }
        for (AgentLang l : AgentLang.values()) {
            if (memory.startsWith(prompts.get(l, "trader.label.ledgerTitle"))) {
                return true;
            }
        }
        return false;
    }

    /** trader 结论里引用了哪些编号：开仓轮计 citedOpen，否则计 citedHold；退役大类下面的条目不计 */
    public void recordCitations(long traderId, int roundNo, Collection<Long> ids, boolean open) {
        for (Long id : ids) {
            AiTraderExperience e = owned(traderId, id);
            if (!lesson(e, roundNo)) {
                continue;
            }
            bump(e.getId(), open ? "cited_open" : "cited_hold");
        }
    }

    // ==================== 开新局 / 清理 ====================

    /**
     * 开新局带入：本局全部大类和条目复制到新局，种类、段号、钉住、状态、退役原因、引用计数、建它的复盘照搬（新增时自带的单子靠它认），
     * 条目的来源指回旧行、挂到复制出来的大类上，闲置清零；名下的单子行一并复制到新条目上，主人标了不算数的不带。返回带入条数
     */
    public int carryOver(long traderId, int fromRound, int toRound) {
        List<AiTraderExperience> entries = all(traderId, fromRound);
        if (entries.isEmpty()) {
            return 0;
        }
        Map<Long, Long> groupIds = new HashMap<>();
        for (AiTraderExperienceGroup g : allGroups(traderId, fromRound)) {
            AiTraderExperienceGroup c = new AiTraderExperienceGroup();
            c.setTraderId(traderId);
            c.setRoundNo(toRound);
            c.setName(g.getName());
            c.setKind(g.getKind());
            c.setPromoted(g.getPromoted());
            c.setDirection(g.getDirection());
            c.setStatus(g.getStatus());
            c.setSegmentReviewId(g.getSegmentReviewId());
            c.setIdleReviews(0);
            c.setPinned(g.getPinned());
            c.setCreatedReviewId(g.getCreatedReviewId());
            c.setRetireReason(g.getRetireReason());
            groupMapper.insert(c);
            groupIds.put(g.getId(), c.getId());
        }
        Set<Long> stale = planStore.stalePositionIds(traderId);
        Map<Long, List<AiTraderExperienceTrade>> rows = rows(entries).stream()
                .filter(r -> !stale.contains(r.getPositionId()))
                .collect(Collectors.groupingBy(AiTraderExperienceTrade::getExperienceId));
        for (AiTraderExperience e : entries) {
            AiTraderExperience c = blank(traderId, toRound, e.getCreatedReviewId());
            c.setPlayType(e.getPlayType());
            c.setKind(e.getKind());
            c.setSlot(e.getSlot());
            c.setDirection(e.getDirection());
            c.setText(e.getText());
            c.setEvidence(e.getEvidence());
            c.setCitedOpen(e.getCitedOpen());
            c.setCitedHold(e.getCitedHold());
            c.setPinned(e.getPinned());
            c.setStatus(e.getStatus());
            c.setRetireReason(e.getRetireReason());
            c.setSegmentNo(e.getSegmentNo());
            c.setSourceId(e.getId());
            c.setGroupId(e.getGroupId() == null ? null : groupIds.get(e.getGroupId()));
            expMapper.insert(c);
            for (AiTraderExperienceTrade r : rows.getOrDefault(e.getId(), List.of())) {
                r.setExperienceId(c.getId());
                tradeMapper.insertIgnore(r);
            }
        }
        return entries.size();
    }

    /** 该局号及以前的大类、条目连同名下单子一起删 */
    public void purgeRounds(long traderId, int roundNoInclusive) {
        purge(new LambdaQueryWrapper<AiTraderExperience>()
                .eq(AiTraderExperience::getTraderId, traderId)
                .le(AiTraderExperience::getRoundNo, roundNoInclusive));
        groupMapper.delete(new LambdaQueryWrapper<AiTraderExperienceGroup>()
                .eq(AiTraderExperienceGroup::getTraderId, traderId)
                .le(AiTraderExperienceGroup::getRoundNo, roundNoInclusive));
    }

    /** 删 trader：全部大类、条目与名下单子 */
    public void purgeAll(long traderId) {
        purge(new LambdaQueryWrapper<AiTraderExperience>().eq(AiTraderExperience::getTraderId, traderId));
        groupMapper.delete(new LambdaQueryWrapper<AiTraderExperienceGroup>().eq(AiTraderExperienceGroup::getTraderId, traderId));
    }

    private void purge(LambdaQueryWrapper<AiTraderExperience> which) {
        List<Long> ids = expMapper.selectList(which).stream().map(AiTraderExperience::getId).toList();
        if (ids.isEmpty()) {
            return;
        }
        tradeMapper.delete(new LambdaQueryWrapper<AiTraderExperienceTrade>()
                .in(AiTraderExperienceTrade::getExperienceId, ids));
        expMapper.deleteByIds(ids);
    }

    // ==================== 主人操作 ====================

    public boolean pin(long traderId, long id, boolean pinned) {
        AiTraderExperience e = owned(traderId, id);
        if (e == null) {
            return false;
        }
        expMapper.update(null, upd(id).set(AiTraderExperience::getPinned, pinned));
        return true;
    }

    /** 主人退役一条（从大类里拿出来，原来的大类跟着看一遍） */
    public boolean retireByOwner(long traderId, long id, String reason) {
        AiTraderExperience e = owned(traderId, id);
        if (e == null || !AiTraderExperience.STATUS_ACTIVE.equals(e.getStatus())) {
            return false;
        }
        retire(e, null, reason);
        return true;
    }

    /** 恢复一条退役的：停用的条目不挂在大类下，回来就是没归类 */
    public boolean revive(long traderId, long id) {
        AiTraderExperience e = owned(traderId, id);
        if (e == null || !AiTraderExperience.STATUS_RETIRED.equals(e.getStatus())) {
            return false;
        }
        expMapper.update(null, upd(id)
                .set(AiTraderExperience::getStatus, AiTraderExperience.STATUS_ACTIVE)
                .set(AiTraderExperience::getRetiredReviewId, null)
                .set(AiTraderExperience::getRetireReason, null)
                .set(AiTraderExperience::getIdleReviews, 0));
        return true;
    }

    /** 物理删除一条和它名下的单子；它所在的大类跟着看一遍（见 afterLeave） */
    public boolean delete(long traderId, long id) {
        AiTraderExperience e = owned(traderId, id);
        if (e == null) {
            return false;
        }
        tradeMapper.delete(new LambdaQueryWrapper<AiTraderExperienceTrade>()
                .eq(AiTraderExperienceTrade::getExperienceId, id));
        expMapper.deleteById(id);
        if (e.getGroupId() != null) {
            afterLeave(Set.of(e.getGroupId()), null);
        }
        return true;
    }

    public boolean pinGroup(long traderId, long groupId, boolean pinned) {
        AiTraderExperienceGroup g = ownedGroup(traderId, groupId);
        if (g == null) {
            return false;
        }
        groupMapper.update(null, updGroup(groupId).set(AiTraderExperienceGroup::getPinned, pinned));
        return true;
    }

    /** 主人退役一个大类：下面的条目随它一起不再生效 */
    public boolean retireGroupByOwner(long traderId, long groupId, String reason) {
        AiTraderExperienceGroup g = ownedGroup(traderId, groupId);
        if (g == null || !AiTraderExperience.STATUS_ACTIVE.equals(g.getStatus())) {
            return false;
        }
        retire(g, null, reason);
        return true;
    }

    /** 恢复一个退役的大类，随它失效的条目跟着回来；下面一条都没有的不恢复 */
    public boolean reviveGroup(long traderId, long groupId) {
        AiTraderExperienceGroup g = ownedGroup(traderId, groupId);
        if (g == null || !AiTraderExperience.STATUS_RETIRED.equals(g.getStatus()) || members(List.of(groupId)).isEmpty()) {
            return false;
        }
        groupMapper.update(null, updGroup(groupId)
                .set(AiTraderExperienceGroup::getStatus, AiTraderExperience.STATUS_ACTIVE)
                .set(AiTraderExperienceGroup::getRetiredReviewId, null)
                .set(AiTraderExperienceGroup::getRetireReason, null)
                .set(AiTraderExperienceGroup::getIdleReviews, 0));
        return true;
    }

    /**
     * 删除大类只拆类：现役大类下面的条目退回没归类、闲置从头数；退役大类下面随它失效的条目退役，理由照大类的。
     * 条目和名下单子都不删
     */
    public boolean deleteGroup(long traderId, long groupId) {
        AiTraderExperienceGroup g = ownedGroup(traderId, groupId);
        if (g == null) {
            return false;
        }
        boolean live = AiTraderExperience.STATUS_ACTIVE.equals(g.getStatus());
        for (AiTraderExperience e : members(List.of(groupId))) {
            LambdaUpdateWrapper<AiTraderExperience> u = upd(e.getId()).set(AiTraderExperience::getGroupId, null);
            if (live) {
                u.set(AiTraderExperience::getIdleReviews, 0);
            } else {
                u.set(AiTraderExperience::getStatus, AiTraderExperience.STATUS_RETIRED)
                        .set(AiTraderExperience::getRetiredReviewId, g.getRetiredReviewId())
                        .set(AiTraderExperience::getRetireReason, g.getRetireReason());
            }
            expMapper.update(null, u);
        }
        groupMapper.deleteById(groupId);
        return true;
    }

    // ==================== 小工具 ====================

    /** 这些条目名下的全部单子行 */
    private List<AiTraderExperienceTrade> rows(Collection<AiTraderExperience> entries) {
        return tradeMapper.selectList(new LambdaQueryWrapper<AiTraderExperienceTrade>()
                .in(AiTraderExperienceTrade::getExperienceId, entries.stream().map(AiTraderExperience::getId).toList()));
    }

    /** 挂在大类下面的条目按大类分开，顺序照条目编号 */
    private static Map<Long, List<AiTraderExperience>> byGroup(List<AiTraderExperience> entries) {
        Map<Long, List<AiTraderExperience>> out = new LinkedHashMap<>();
        entries.stream().filter(e -> e.getGroupId() != null)
                .forEach(e -> out.computeIfAbsent(e.getGroupId(), k -> new ArrayList<>()).add(e));
        return out;
    }

    private static BigDecimal sum(List<AiTraderExperienceTrade> rows) {
        return rows.stream().map(AiTraderExperienceTrade::getNet).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static int days(List<AiTraderExperienceTrade> rows) {
        return (int) rows.stream().map(AiTraderExperienceTrade::getClosedDay).distinct().count();
    }

    private static int count(List<AiTraderExperienceTrade> rows, String mark) {
        return (int) rows.stream().filter(r -> mark.equals(r.getMark())).count();
    }

    /** 这种标记的行 */
    private static List<AiTraderExperienceTrade> marked(List<AiTraderExperienceTrade> rows, String mark) {
        return rows.stream().filter(r -> mark.equals(r.getMark())).toList();
    }

    /** 格子在词表里的键（reviewer.op.slot.*） */
    static String slotKey(String slot) {
        return switch (slot) {
            case AiTraderExperience.SLOT_ENTRY -> "entry";
            case AiTraderExperience.SLOT_FAIL_DEF -> "failDef";
            case AiTraderExperience.SLOT_FAIL_HANDLE -> "failHandle";
            case AiTraderExperience.SLOT_PROFIT_HANDLE -> "profitHandle";
            case AiTraderExperience.SLOT_RISK -> "risk";
            default -> "exec";
        };
    }

    /** 金额：两位小数，带正负号 */
    static String money(BigDecimal v) {
        return CaseFileRenderer.signed(v.setScale(2, RoundingMode.HALF_UP));
    }

    /** 由新增行造一条：类型大写、格子是执行缺口就是 GAP 否则假设、正文证据按语言截 */
    private static AiTraderExperience entry(long traderId, int roundNo, Long reviewId, Add a, AgentLang lang) {
        AiTraderExperience e = blank(traderId, roundNo, reviewId);
        e.setPlayType(blank(a.playType()) ? null : a.playType().trim().toUpperCase(Locale.ROOT));
        e.setKind(AiTraderExperience.SLOT_EXEC.equals(a.slot()) ? AiTraderExperience.KIND_GAP : AiTraderExperience.KIND_HYPOTHESIS);
        e.setSlot(a.slot());
        e.setDirection(a.direction());
        e.setText(cut(a.text(), textMax(lang)));
        e.setEvidence(cut(a.evidence(), evidenceMax(lang)));
        return e;
    }

    private static AiTraderExperience blank(long traderId, int roundNo, Long reviewId) {
        AiTraderExperience e = new AiTraderExperience();
        e.setTraderId(traderId);
        e.setRoundNo(roundNo);
        e.setCitedOpen(0);
        e.setCitedHold(0);
        e.setStatus(AiTraderExperience.STATUS_ACTIVE);
        e.setSegmentNo(0);
        e.setIdleReviews(0);
        e.setPinned(false);
        e.setCreatedReviewId(reviewId);
        return e;
    }

    /** 按 id 改列的起手：带上 updated_at */
    private static LambdaUpdateWrapper<AiTraderExperience> upd(long id) {
        return new LambdaUpdateWrapper<AiTraderExperience>()
                .eq(AiTraderExperience::getId, id)
                .set(AiTraderExperience::getUpdatedAt, LocalDateTime.now());
    }

    /** 大类按 id 改列的起手：带上 updated_at */
    private static LambdaUpdateWrapper<AiTraderExperienceGroup> updGroup(long id) {
        return new LambdaUpdateWrapper<AiTraderExperienceGroup>()
                .eq(AiTraderExperienceGroup::getId, id)
                .set(AiTraderExperienceGroup::getUpdatedAt, LocalDateTime.now());
    }

    /** 计数列原子加一 */
    private void bump(long id, String column) {
        expMapper.update(null, upd(id).setSql(column + " = " + column + " + 1"));
    }

    static int textMax(AgentLang lang) {
        return lang == AgentLang.EN ? 160 : 80;
    }

    static int evidenceMax(AgentLang lang) {
        return lang == AgentLang.EN ? 120 : 60;
    }

    private static String cut(String s, int max) {
        String t = s.strip();
        return t.length() <= max ? t : t.substring(0, max);
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
