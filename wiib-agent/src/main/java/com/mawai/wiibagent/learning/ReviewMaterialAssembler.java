package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.wakeup.WatchText;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mawai.wiibagent.learning.CaseFileRenderer.nullSafe;
import static com.mawai.wiibagent.learning.CaseFileRenderer.price;
import static com.mawai.wiibagent.learning.CaseWords.CASE;
import static com.mawai.wiibagent.learning.ReviewOpWords.OP;
import static com.mawai.wiibagent.learning.ReviewWords.REVIEW;
import static com.mawai.wiibagent.trader.trade.PlanWords.PLAN;

/**
 * 整理记忆的素材组装（纯代码）：这一批单子（按平仓先后，每笔事实表）、这一期的影子单、看法对账、本期行情、盯盘布防、现在的记忆。
 * 事实裁定归代码、模型只解读；按类别数胜负的统计不给。
 * <p>
 * 这一批单子：绑了仓位、已归档、委托人没标不算数、还没在整理记忆时看过的计划行，它的仓位在 sim 已平仓位里、平仓不晚于窗口右端、也不早于右端之前 7 天。
 * 行情、盯盘布防、撤掉的限价档、看法对账看窗口 (fromMs, toMs]，窗口由 {@link ReviewRunner} 定，右端在 24 小时之前（事实表要看到出场后 24 小时）。
 * 窗口里持有过、但不在这一批的仓位（还拿着的、窗口之后才平的）在单子块末尾各列一行，不给盈亏。
 * <p>
 * 段标签全在 {@link ReviewWords}；路径指标在 {@link CaseFileBuilder}，
 * 每笔事实表的文本在 {@link CaseFileRenderer}，记忆在 {@link TraderReminders}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewMaterialAssembler {

    /** 已平仓位拉取上限 */
    static final int CLOSED_FETCH_LIMIT = 200;
    /** 一次整理记忆最多收几笔、几张影子单，取最早的；收不下的留给下一次 */
    static final int MAX_BATCH = 20;
    /** 平仓、出结果比窗口右端早这么久以上的单子和影子单不再收：暂停或关着开关攒下的老单子不拿来整理 */
    static final long MAX_AGE_MS = 7 * 86_400_000L;
    /** 行情块最多回看多久（本局第一次整理记忆 fromMs=0） */
    static final long MARKET_LOOKBACK_MS = 48 * 3_600_000L;
    /** 盯盘命中那轮的该币结论段最多带多少字 */
    static final int MAX_SECTION = 240;

    private final AiTraderDecisionMapper decisionMapper;
    private final TraderPlanStore planStore;
    private final SimTradeClient simTradeClient;
    private final CaseFileBuilder caseFiles;
    private final CaseFileRenderer caseRenderer;
    private final TraderWatchStore watchStore;
    private final DecisionText decisionText;
    /** 盯盘命中后告诉它的是哪一轮、那一轮做了什么 */
    private final WatchRounds watchRounds;
    /** 看法对账块：这次整理的窗口里写下的看法 */
    private final TraderViews traderViews;
    /** 影子单块：这一期出了结果、还没在整理记忆时看过的 */
    private final TraderShadowStore shadowStore;
    /** 现在的记忆 */
    private final TraderReminders reminders;

    /**
     * 六块素材文本，加落库要用的：这一批单子的计划行 id 和这一期影子单的 id（落库后盖上这次整理的编号）
     */
    public record ReviewMaterial(String casesBlock, String shadowBlock, String viewBlock, String marketBlock,
                                 String watchBlock, String remindersBlock, List<Long> planIds, List<Long> shadowIds) {
    }

    /** 上一期成功的整理记忆行；无 → null（本局第一次，素材窗口从本局开始算） */
    public AiTraderDecision lastReview(long traderId, int roundNo) {
        return decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, traderId)
                .eq(AiTraderDecision::getRoundNo, roundNo)
                .eq(AiTraderDecision::getKind, AiTraderDecision.KIND_REVIEW)
                .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT 1"));
    }

    /**
     * 有这一批单子（和 {@link #assemble} 收单子同一个口径），或者有出了结果（有 R）、还没在整理记忆时看过的影子单，才有素材。
     * 限价没成交的、K 线不全算不出的影子单不单独算素材
     */
    public boolean hasNewMaterial(AiTrader trader, long toMs) {
        if (shadowStore.list(trader.getId(), trader.getRoundNo()).stream()
                .anyMatch(s -> AiTraderShadow.STATUS_SETTLED.equals(s.getStatus()) && unreviewedBy(s, toMs))) {
            return true;
        }
        Map<Long, AiTraderPlan> planByPosition = unreviewed(plans(trader));
        return !planByPosition.isEmpty()
                && simTradeClient.getClosedPositions(trader.getSimUserId(), CLOSED_FETCH_LIMIT).stream()
                .anyMatch(p -> planByPosition.containsKey(p.getId()) && closedBy(p, toMs));
    }

    /** 平仓不晚于 toMs（窗口右端以后才平的，等下一篇），也不早于它之前 {@link #MAX_AGE_MS} */
    private static boolean closedBy(FuturesPositionDTO p, long toMs) {
        long closedAt = DbTime.msOf(p.getUpdatedAt());
        return closedAt <= toMs && closedAt >= toMs - MAX_AGE_MS;
    }

    public ReviewMaterial assemble(AiTrader trader, long fromMs, long toMs) {
        // 先取还拿着的，再取已平的：两次之间平掉的仓位两边都有，按已平的算
        List<FuturesPositionDTO> held = simTradeClient.getAllPositions(trader.getSimUserId());
        List<FuturesPositionDTO> fetched = simTradeClient.getClosedPositions(trader.getSimUserId(), CLOSED_FETCH_LIMIT);
        List<AiTraderPlan> plans = plans(trader);
        Map<Long, AiTraderPlan> planByPosition = unreviewed(plans);
        // 这一批单子，按平仓先后，最多 MAX_BATCH 笔
        List<CaseFileBuilder.TradeCase> cases = fetched.stream()
                .filter(p -> planByPosition.containsKey(p.getId()) && closedBy(p, toMs))
                .sorted(Comparator.comparing(FuturesPositionDTO::getUpdatedAt))
                .limit(MAX_BATCH)
                .map(p -> caseFiles.build(p, planByPosition.get(p.getId()))).toList();
        Set<Long> inBatch = cases.stream().map(c -> c.pos().getId()).collect(Collectors.toSet());
        List<AiTraderShadow> due = shadowsDue(trader, toMs);
        return new ReviewMaterial(
                casesBlock(cases, cancelledLimits(trader, plans, fetched, fromMs, toMs),
                        heldOutside(plans, fetched, held, inBatch, fromMs, toMs)),
                shadowBlock(trader, due, inBatch, fetched, held),
                traderViews.reviewBlock(trader, fromMs, toMs),
                marketBlock(trader, fromMs, toMs),
                watchBlock(trader, plans, fromMs, toMs),
                remindersBlock(reminders.list(trader.getId(), trader.getRoundNo())),
                cases.stream().map(c -> c.plan().getId()).toList(),
                due.stream().map(AiTraderShadow::getId).toList());
    }

    private List<AiTraderPlan> plans(AiTrader trader) {
        return planStore.listAll(trader.getId(), trader.getRoundNo());
    }

    /** 还能进整理记忆的计划行：绑了仓位、已归档、委托人没标不算数、还没在整理记忆时看过。键是仓位编号 */
    private static Map<Long, AiTraderPlan> unreviewed(List<AiTraderPlan> plans) {
        Map<Long, AiTraderPlan> out = new LinkedHashMap<>();
        for (AiTraderPlan p : plans) {
            if (AiTraderPlan.STATUS_CLOSED.equals(p.getStatus()) && p.getPositionId() != null
                    && p.getReviewId() == null && !Boolean.TRUE.equals(p.getStale())) {
                out.putIfAbsent(p.getPositionId(), p);
            }
        }
        return out;
    }

    // ==================== 现在的记忆 ====================

    /**
     * 现在的记忆：行情经验、没做的单子（各带编号和行情），还在提醒的毛病（名字、提醒、哪几天出现哪几天正常、最近一次），
     * 再是过期的毛病（又犯了可以判还有）。行情词用记忆更新里的那一套
     */
    private String remindersBlock(List<AiTraderReminder> entries) {
        StringBuilder sb = new StringBuilder(REVIEW.remindersHeader()).append('\n');
        if (entries.isEmpty()) {
            return sb.append(REVIEW.remindersNone()).append('\n').toString();
        }
        appendMarket(sb, entries, AiTraderReminder.KIND_MARKET, REVIEW.remindersMarket());
        appendMarket(sb, entries, AiTraderReminder.KIND_UNTAKEN, REVIEW.remindersUntaken());
        appendMistakes(sb, entries, AiTraderReminder.STATUS_ACTIVE, REVIEW.remindersMistakes());
        appendMistakes(sb, entries, AiTraderReminder.STATUS_EXPIRED, REVIEW.remindersExpired());
        return sb.toString();
    }

    /** kind 是 MARKET（行情经验）或 UNTAKEN（没做的单子） */
    private void appendMarket(StringBuilder sb, List<AiTraderReminder> entries, String kind, String header) {
        List<AiTraderReminder> list = entries.stream().filter(r -> kind.equals(r.getKind())).toList();
        if (list.isEmpty()) {
            return;
        }
        sb.append(header).append('\n');
        for (AiTraderReminder r : list) {
            String regime = switch (TraderReminders.Regime.valueOf(r.getRegime())) {
                case DOWN -> OP.regimeDown();
                case UP -> OP.regimeUp();
                case RANGE -> OP.regimeRange();
            };
            sb.append(REVIEW.remindersEntry(r.getId(), regime, r.getText())).append('\n');
        }
    }

    private void appendMistakes(StringBuilder sb, List<AiTraderReminder> entries, String status, String header) {
        List<AiTraderReminder> list = entries.stream().filter(r -> AiTraderReminder.KIND_MISTAKE.equals(r.getKind())
                && status.equals(r.getStatus())).toList();
        if (list.isEmpty()) {
            return;
        }
        sb.append(header).append('\n');
        for (AiTraderReminder r : list) {
            sb.append(REVIEW.remindersMistake(r.getId(), r.getTitle(), r.getText(),
                    reminders.spansText(TraderReminders.spans(r)), r.getLatestCase() == null ? CASE.none() : r.getLatestCase()))
                    .append('\n');
        }
    }

    // ==================== 影子单 ====================

    /**
     * 这一期的影子单：结果出在窗口右端之前、还没在整理记忆时看过的，按出结果的先后，最多 {@value #MAX_BATCH} 张；开着的能出结果就先算掉。
     * 限价没成交的、K 线不全算不出的也在里面
     */
    private List<AiTraderShadow> shadowsDue(AiTrader trader, long toMs) {
        return shadowStore.list(trader.getId(), trader.getRoundNo()).stream()
                .filter(s -> unreviewedBy(s, toMs))
                .sorted(Comparator.comparing(AiTraderShadow::getSettledAt))
                .limit(MAX_BATCH).toList();
    }

    /** 不再开着、结果出在 toMs 之前（不早于它之前 {@link #MAX_AGE_MS}）、还没在整理记忆时看过 */
    private static boolean unreviewedBy(AiTraderShadow s, long toMs) {
        return !AiTraderShadow.STATUS_OPEN.equals(s.getStatus()) && s.getReviewId() == null
                && s.getSettledAt() <= toMs && s.getSettledAt() >= toMs - MAX_AGE_MS;
    }

    /**
     * 影子单块：这一期每张一段——单子、它写的为什么不真做、结果；记下它的那一轮对这个币的结论；它开着的那段时间同币同向的真单
     */
    private String shadowBlock(AiTrader trader, List<AiTraderShadow> due, Set<Long> inBatch,
                               List<FuturesPositionDTO> closed, List<FuturesPositionDTO> held) {
        StringBuilder sb = new StringBuilder(REVIEW.shadowHeader()).append('\n');
        if (due.isEmpty()) {
            return sb.append(REVIEW.shadowNone()).append('\n').toString();
        }
        // 几个单币轮可以同一毫秒醒：按唤醒时刻配，再按币配（单币轮只给自己那个币记，整盘轮 symbol 为空）
        List<AiTraderDecision> rounds = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getWakeTime, AiTraderDecision::getSymbol,
                        AiTraderDecision::getReasoning)
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .in(AiTraderDecision::getWakeTime, due.stream().map(AiTraderShadow::getWakeTime).collect(Collectors.toSet())));
        String none = CASE.none();
        String sep = REVIEW.listSep();
        Set<Long> closedIds = closed.stream().map(FuturesPositionDTO::getId).collect(Collectors.toSet());
        for (AiTraderShadow s : due) {
            sb.append(REVIEW.shadowRow(s.getId(), SGT.shortFormat(s.getPlacedAt()), s.getSymbol(), s.getSide(),
                    price(s.getQuantity()), price(s.getEntryPrice()),
                    s.getLimitPrice() == null ? REVIEW.shadowEntryMarket() : REVIEW.shadowEntryLimit(), price(s.getStopPrice()),
                    price(s.getTargetPrice()), s.getWhyNot(), shadowResult(s))).append('\n');
            AiTraderDecision round = rounds.stream().filter(d -> d.getWakeTime().equals(s.getWakeTime())
                    && (d.getSymbol() == null || d.getSymbol().equals(s.getSymbol()))).findFirst().orElse(null);
            sb.append(round == null ? REVIEW.shadowRoundUnknown()
                    : REVIEW.shadowRound(round.getId(), symbolSection(round.getReasoning(), s.getSymbol(), none))).append('\n');
            // 它开着的那段时间在场的同币同向真单：已平的、还拿着的都算
            List<String> alongside = new ArrayList<>();
            for (FuturesPositionDTO p : closed) {
                if (sameWay(p, s) && DbTime.msOf(p.getCreatedAt()) <= s.getSettledAt()
                        && DbTime.msOf(p.getUpdatedAt()) >= s.getPlacedAt()) {
                    alongside.add(alongsideText(p, inBatch.contains(p.getId())
                            ? REVIEW.shadowAlongsideBatch() : REVIEW.shadowAlongsideClosed()));
                }
            }
            for (FuturesPositionDTO p : held) {
                if (!closedIds.contains(p.getId()) && sameWay(p, s) && DbTime.msOf(p.getCreatedAt()) <= s.getSettledAt()) {
                    alongside.add(alongsideText(p, REVIEW.shadowAlongsideHeld()));
                }
            }
            sb.append(alongside.isEmpty() ? REVIEW.shadowAlongsideNone()
                    : REVIEW.shadowAlongside(String.join(sep, alongside))).append('\n');
        }
        return sb.toString();
    }

    /** 结果那半句：到目标、到止损带出结果的时刻，到期带它记下时定的时长和收盘价；限价没成交的、K 线不全算不出的没有 R */
    private String shadowResult(AiTraderShadow s) {
        long hours = (s.getExpiresAt() - s.getPlacedAt()) / 3_600_000L;
        if (AiTraderShadow.STATUS_UNFILLED.equals(s.getStatus())) {
            return REVIEW.shadowResultUnfilled(hours);
        }
        if (AiTraderShadow.STATUS_NO_DATA.equals(s.getStatus())) {
            return REVIEW.shadowResultNoData();
        }
        String at = SGT.shortFormat(s.getSettledAt());
        String r = money(s.getR());
        String pnl = money(s.getPnl());
        return switch (s.getOutcome()) {
            case AiTraderShadow.OUTCOME_TARGET -> REVIEW.shadowResultTarget(at, r, pnl);
            case AiTraderShadow.OUTCOME_STOP -> REVIEW.shadowResultStop(at, r, pnl);
            case AiTraderShadow.OUTCOME_EXPIRED -> REVIEW.shadowResultExpired(hours, price(s.getExitPrice()), r, pnl);
            default -> throw new IllegalStateException("影子单没见过的结局：" + s.getOutcome());
        };
    }

    /** 金额、R：两位小数，带正负号 */
    private static String money(BigDecimal v) {
        return CaseFileRenderer.signed(v.setScale(2, RoundingMode.HALF_UP));
    }

    private static boolean sameWay(FuturesPositionDTO p, AiTraderShadow s) {
        return s.getSymbol().equals(p.getSymbol()) && s.getSide().equals(p.getSide());
    }

    /** state 是这笔在不在这一批、平没平的那半句 */
    private String alongsideText(FuturesPositionDTO p, String state) {
        return REVIEW.shadowAlongsideTrade(p.getId(), SGT.shortFormat(DbTime.msOf(p.getCreatedAt())), state);
    }

    // ==================== 这一批单子 ====================

    /**
     * 这一批单子按平仓先后列出，每笔是事实表；末尾是窗口里没成交就撤掉的限价档、窗口里持有过但不在这一批的仓位
     */
    private String casesBlock(List<CaseFileBuilder.TradeCase> cases, List<CaseFileBuilder.CancelledLimit> cancelled,
                              List<HeldOutside> held) {
        StringBuilder sb = new StringBuilder(REVIEW.casesHeader(CASE.guide())).append('\n');
        if (cases.isEmpty()) {
            sb.append(REVIEW.casesNone()).append('\n');
        }
        for (CaseFileBuilder.TradeCase c : cases) {
            sb.append(caseRenderer.render(c));
        }
        if (!cancelled.isEmpty()) {
            sb.append(REVIEW.cancelledHeader()).append('\n');
            for (CaseFileBuilder.CancelledLimit c : cancelled) {
                AiTraderPlan plan = c.plan();
                sb.append(REVIEW.cancelledRow(plan.getSymbol(), plan.getSide(), price(c.limit()), price(c.stop()),
                        caseRenderer.targets(c.targets()), SGT.shortFormat(c.cancelledAt()),
                        c.entry() == null ? PLAN.cancelledUnknown() : nullSafe(c.entry().getReason()),
                        cancelledAfter(c))).append('\n');
            }
        }
        sb.append(REVIEW.heldHeader()).append('\n');
        if (held.isEmpty()) {
            sb.append(REVIEW.heldNone()).append('\n');
        }
        for (HeldOutside h : held) {
            sb.append(REVIEW.heldRow(h.pos().getId(), h.pos().getSymbol(), h.pos().getSide(),
                    h.plan().getPlayType() == null ? CASE.untyped() : h.plan().getPlayType(),
                    SGT.shortFormat(DbTime.msOf(h.pos().getCreatedAt())), entryPrice(h.plan(), h.pos()),
                    h.closedInWindow() ? REVIEW.heldClosed() : REVIEW.heldOpen()))
                    .append('\n');
        }
        return sb.toString();
    }

    /** 窗口里持有过、不在这一批的一个仓位；closedInWindow 是窗口结束前它已经平了 */
    private record HeldOutside(FuturesPositionDTO pos, AiTraderPlan plan, boolean closedInWindow) {
    }

    /**
     * 窗口里持有过、不在这一批的仓位：开仓不晚于窗口右端，并且窗口结束时还拿着、或者平仓晚于窗口左端。
     * 窗口左端和行情块一样最多回看 {@link #MARKET_LOOKBACK_MS}。
     * 只认本局计划行绑着的，委托人标了不算数的不列；按开仓先后排
     *
     * @param closed sim 的已平仓位
     * @param open   sim 现在还拿着的仓位，比 closed 先取；两次之间平掉的两边都有，按已平的算
     */
    private static List<HeldOutside> heldOutside(List<AiTraderPlan> plans, List<FuturesPositionDTO> closed,
                                                 List<FuturesPositionDTO> open, Set<Long> inBatch, long fromMs, long toMs) {
        Map<Long, AiTraderPlan> planByPosition = new HashMap<>();
        for (AiTraderPlan p : plans) {
            if (p.getPositionId() != null && !Boolean.TRUE.equals(p.getStale())) {
                planByPosition.putIfAbsent(p.getPositionId(), p);
            }
        }
        long since = Math.max(fromMs, toMs - MARKET_LOOKBACK_MS);
        Set<Long> closedIds = new HashSet<>();
        List<HeldOutside> out = new ArrayList<>();
        for (FuturesPositionDTO p : closed) {
            closedIds.add(p.getId());
            long closeMs = DbTime.msOf(p.getUpdatedAt());
            if (!inBatch.contains(p.getId()) && planByPosition.containsKey(p.getId())
                    && DbTime.msOf(p.getCreatedAt()) <= toMs && closeMs > since) {
                out.add(new HeldOutside(p, planByPosition.get(p.getId()), closeMs <= toMs));
            }
        }
        for (FuturesPositionDTO p : open) {
            if (!closedIds.contains(p.getId()) && planByPosition.containsKey(p.getId())
                    && DbTime.msOf(p.getCreatedAt()) <= toMs) {
                out.add(new HeldOutside(p, planByPosition.get(p.getId()), false));
            }
        }
        out.sort(Comparator.comparing(h -> h.pos().getCreatedAt()));
        return out;
    }

    /** 这一行的价：首批里最早成交那一档的成交价；首批没有成交档的（续立、补立的计划，没有逐档记录的旧计划）给仓位均价 */
    private String entryPrice(AiTraderPlan plan, FuturesPositionDTO pos) {
        return PlanEntry.read(plan).stream()
                .filter(e -> !e.isAdd() && "FILLED".equals(e.getStatus()))
                .min(Comparator.comparing(PlanEntry::getClosedAt))
                .map(e -> REVIEW.heldFirstFill(price(e.getFilledPrice())))
                .orElseGet(() -> REVIEW.heldAverage(price(pos.getEntryPrice())));
    }

    /**
     * 窗口里没成交就撤掉的限价档：有逐档记录的看撤单时刻；没有的旧计划是没绑过仓位就归档的那种，看归档时刻。
     * 委托人标了不算数的计划不列
     */
    private List<CaseFileBuilder.CancelledLimit> cancelledLimits(AiTrader trader, List<AiTraderPlan> plans,
                                                                 List<FuturesPositionDTO> fetched, long fromMs, long toMs) {
        // 没有仓位编号的旧计划也可能成交过：按时间就近配上了已平仓位的不算撤单
        Map<FuturesPositionDTO, AiTraderPlan> paired = TradePairing.pairAll(fetched, plans);
        List<CaseFileBuilder.CancelledLimit> cancelled = new ArrayList<>();
        for (AiTraderPlan plan : plans) {
            if (Boolean.TRUE.equals(plan.getStale())) {
                continue;
            }
            List<PlanEntry> entries = PlanEntry.read(plan);
            if (!entries.isEmpty()) {
                entries.stream().filter(e -> "CANCELLED".equals(e.getStatus()) && e.getLimitPrice() != null
                                && e.getClosedAt() > fromMs && e.getClosedAt() <= toMs)
                        .map(e -> caseFiles.cancelledLimit(plan, e)).filter(Objects::nonNull).forEach(cancelled::add);
            } else if (AiTraderPlan.STATUS_CLOSED.equals(plan.getStatus()) && plan.getPositionId() == null
                    && !paired.containsValue(plan) && plan.getClosedWakeTime() > fromMs && plan.getClosedWakeTime() <= toMs) {
                CaseFileBuilder.CancelledLimit item = caseFiles.cancelledLimit(plan, lastSeenPending(trader, plan));
                if (item != null) {
                    cancelled.add(item);
                }
            }
        }
        return cancelled;
    }

    /** 撤掉的限价档之后怎么走的那半句：没穿过限价位的只说到过几档；穿过的带上那一根的时刻和走到哪了结 */
    private String cancelledAfter(CaseFileBuilder.CancelledLimit c) {
        String targets = caseRenderer.targetsAfter(c.targets(), c.reachedTargets());
        if (c.end() == CaseFileBuilder.CancelledEnd.NOT_CROSSED) {
            return REVIEW.cancelledNotCrossed(targets);
        }
        String end = switch (c.end()) {
            case STOPPED -> REVIEW.cancelledStopped();
            case TARGETS_DONE -> REVIEW.cancelledTargetsDone();
            default -> REVIEW.cancelledUndecided();
        };
        return REVIEW.cancelledCrossed(SGT.shortFormat(c.crossedAt()), end, targets);
    }

    /**
     * 撤掉的限价单最后一次被看到还挂着的时刻：归档它的那轮之前最近的一次唤醒，撤单就发生在那之后；
     * 中间没有别的唤醒就是挂出它的那轮
     */
    private long lastSeenPending(AiTrader t, AiTraderPlan plan) {
        AiTraderDecision before = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getWakeTime)
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .lt(AiTraderDecision::getWakeTime, plan.getClosedWakeTime())
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT 1"));
        return before == null ? plan.getOpenedWakeTime() : Math.max(before.getWakeTime(), plan.getOpenedWakeTime());
    }

    // ==================== 本期行情 ====================

    private String marketBlock(AiTrader t, long fromMs, long toMs) {
        long from = Math.max(fromMs, toMs - MARKET_LOOKBACK_MS);
        StringBuilder sb = new StringBuilder(REVIEW.marketHeader()).append('\n');
        for (String symbol : t.getSymbols().split(",")) {
            symbol = symbol.trim();
            if (symbol.isEmpty()) {
                continue;
            }
            CaseFileBuilder.MarketWindow w = caseFiles.market(symbol, from, toMs);
            if (w == null) {
                sb.append(REVIEW.marketNoBars(symbol)).append('\n');
                continue;
            }
            sb.append(REVIEW.marketRow(symbol, price(w.open()), price(w.close()), price(w.low()), SGT.shortFormat(w.lowAt()),
                    price(w.high()), SGT.shortFormat(w.highAt()), w.lowToHighPct())).append('\n');
        }
        return sb.toString();
    }

    // ==================== 盯盘布防 ====================

    /**
     * 期间布的盯盘条件、命中，以及得知命中那轮对该币的交易动作与该币结论
     *
     * @param plans 本局全部计划，认动作动的是哪个币用
     */
    private String watchBlock(AiTrader t, List<AiTraderPlan> plans, long fromMs, long toMs) {
        List<AiTraderWatch> rows = watchStore.inWindow(t.getId(), t.getRoundNo(), fromMs, toMs);
        List<AiTraderWatch> created = rows.stream()
                .filter(w -> w.getCreatedWakeTime() > fromMs && w.getCreatedWakeTime() <= toMs).toList();
        List<AiTraderWatch> fired = rows.stream()
                .filter(w -> w.getFiredAt() != null && w.getFiredAt() > fromMs && w.getFiredAt() <= toMs)
                .sorted(Comparator.comparingLong(AiTraderWatch::getFiredAt)).toList();
        // 期间为哪些币布过条件，按条件归属的币算，不按盯的是哪个币的价格
        Set<String> createdSymbols = new LinkedHashSet<>();
        created.forEach(w -> createdSymbols.add(w.getForSymbol()));
        StringBuilder sb = new StringBuilder(REVIEW.watchHeader()).append('\n');
        sb.append(REVIEW.watchSummary(created.size(), createdSymbols.isEmpty() ? CASE.none() : String.join(", ", createdSymbols),
                fired.size(), watchStore.armed(t.getId(), t.getRoundNo()).size())).append('\n');
        WatchRounds.Coins coins = WatchRounds.Coins.of(plans);
        for (AiTraderWatch w : fired) {
            sb.append(REVIEW.watchHit(SGT.shortFormat(w.getFiredAt()),
                    WatchText.detail(w, w.getFiredPrice()) + WatchText.falsifyTag(w), WatchText.note(w),
                    followUp(t, w, coins))).append('\n');
        }
        return sb.toString();
    }

    /**
     * 得知命中的那轮：时刻、唤醒类型、那轮对该币的交易动作（带做成的时刻）、条件归属那个币的结论段（带那一轮写完的时刻）。
     * 开场白里告诉它的，woke_at 就是那一轮的 wake_time；进行中插话告诉它的，woke_at 是插进去那一刻，找那时在跑的那一轮，换一句写法
     */
    private String followUp(AiTrader t, AiTraderWatch w, WatchRounds.Coins coins) {
        WatchRounds.Told told = watchRounds.told(t, w);
        if (told == null) {
            return REVIEW.watchUnreported();
        }
        AiTraderDecision d = told.round();
        boolean midRound = told.midRound();
        String none = CASE.none();
        // 那一轮开始的时刻：开场白里告诉的就是 woke_at
        String roundStart = SGT.shortFormat(midRound && d != null ? d.getWakeTime() : w.getWokeAt());
        String kind = d == null ? none : d.getKind();
        String actions = d == null ? none : tradeActions(d, w.getForSymbol(), midRound ? w.getWokeAt() : null, coins);
        // 结论是那一轮最后写的，落库时刻就是写完的时刻
        String written = d == null ? "" : REVIEW.watchWritten(SGT.shortFormat(DbTime.msOf(d.getCreatedAt())));
        String section = d == null ? none : symbolSection(d.getReasoning(), w.getForSymbol(), none);
        return midRound
                ? REVIEW.watchFollowUpMid(roundStart, kind, SGT.shortFormat(w.getWokeAt()), actions, written, section)
                : REVIEW.watchFollowUp(roundStart, kind, actions, written, section);
    }

    /**
     * 那轮对这个币的交易动作：工具名列表，前面是这条动作记下的时刻（老行没记就不写）；
     * 被护栏拒的、sim 报错的、结果未知的各带标，没标的才是做成了。认不出动的是哪个币的照列
     *
     * @param since 插话告诉它的时刻：只列这之后做的；老行的动作没记时刻，照列。开场白里告诉的给 null
     */
    private String tradeActions(AiTraderDecision d, String symbol, Long since, WatchRounds.Coins coins) {
        List<String> out = new ArrayList<>();
        for (WatchRounds.Leg leg : WatchRounds.legs(d, symbol, since, coins)) {
            JsonNode a = leg.node();
            String tool = a.path("tool").asString();
            String at = leg.at() == null ? "" : SGT.shortFormat(leg.at()) + " ";
            out.add(at + switch (TradeActions.status(a)) {
                case TradeActions.REJECTED -> REVIEW.watchRejected(tool);
                case TradeActions.ERROR -> REVIEW.watchFailed(tool);
                case TradeActions.NOT_ATTEMPTED -> REVIEW.watchNotAttempted(tool);
                case TradeActions.LIQUIDATED -> REVIEW.watchLiquidated(tool);
                case TradeActions.UNKNOWN -> REVIEW.watchUnknown(tool);
                default -> tool;
            });
        }
        return out.isEmpty() ? REVIEW.watchNoAction() : String.join(", ", out);
    }

    /** 那轮结论里该币的段，压成一行 */
    private String symbolSection(String reasoning, String symbol, String none) {
        String section = decisionText.symbolSection(reasoning, symbol);
        if (section == null) {
            return none;
        }
        return section.length() > MAX_SECTION ? section.substring(0, MAX_SECTION) + "…" : section;
    }
}
