package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.TradeRecordService;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TradeTools;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.wakeup.WatchText;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderExperience;
import com.mawai.wiibcommon.entity.AiTraderExperienceGroup;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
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

import static com.mawai.wiibagent.learning.CaseFileRenderer.nullSafe;
import static com.mawai.wiibagent.learning.CaseFileRenderer.price;
import static com.mawai.wiibagent.learning.CaseFileRenderer.signed;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 统一复盘的素材组装（纯代码）：战绩表、本局论点战绩、尺子（{@link Ruler}）、本批单子（按平仓先后，每笔事实表加它的单笔复盘正文；分组由复盘模型自己定）、
 * 本期行情、盯盘布防、经验账本。事实裁定归代码、模型只解读。
 * <p>
 * 本批单子：有成功的单笔复盘、还没进过统一复盘、主人没忽略、平仓不晚于窗口右端的单子。
 * 行情、盯盘布防、撤掉的限价档、战绩表的权益看窗口 (fromMs, toMs]，窗口由 {@link ReviewRunner} 定，右端在 24 小时之前。
 * 提前做了单笔复盘的单子，等到窗口盖住它平仓的那一篇才收。
 * 窗口里持有过、但不在本批的仓位（还拿着的、窗口之后才平的、平了还没做完单笔复盘的）在本批单子块末尾各列一行，不给盈亏。
 * 各笔单笔复盘的归类行随素材交出去，和这篇给"单笔复盘时还没有的条目"补的归类一起，合并成每条经验一行落账。
 * <p>
 * 段标签全在 {@link PromptCatalog} 的 {@code reviewer.label.*}；路径指标在 {@link CaseFileBuilder}，
 * 每笔事实表的文本在 {@link CaseFileRenderer}，账本在 {@link ExperienceLedger}。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewMaterialAssembler {

    /** 初始资金，与 TraderService.INITIAL_BALANCE 同一口径 */
    private static final BigDecimal INITIAL_BALANCE = new BigDecimal("10000");
    /** 已平仓位拉取上限 */
    static final int CLOSED_FETCH_LIMIT = 200;
    /** 一篇统一复盘最多收几笔，取平仓最早的；收不下的留给下一篇 */
    static final int MAX_BATCH = 20;
    /** 行情块最多回看多久（本局首篇复盘 fromMs=0） */
    static final long MARKET_LOOKBACK_MS = 48 * 3_600_000L;
    /** 盯盘命中那轮的该币结论段最多带多少字 */
    static final int MAX_SECTION = 240;

    private final AiTraderDecisionMapper decisionMapper;
    private final AiTraderPlanMapper planMapper;
    private final SimTradeClient simTradeClient;
    private final PromptCatalog prompts;
    private final CaseFileBuilder caseFiles;
    private final CaseFileRenderer caseRenderer;
    private final ExperienceLedger ledger;
    private final PlayStatsAssembler playStats;
    private final TraderWatchStore watchStore;
    private final DecisionText decisionText;
    private final ExperienceOpParser parser;
    /** 只为认每笔单子是哪一轮开的 */
    private final TradeRecordService tradeRecords;
    /** 盯盘命中后告诉它的是哪一轮、那一轮做了什么 */
    private final WatchRounds watchRounds;
    /** 尺子块 */
    private final Ruler ruler;
    /** 看法对账块：复盘窗口里写下的看法 */
    private final TraderViews traderViews;
    /** 影子单块：这一期出了结果、还没进过反思的 */
    private final TraderShadowStore shadowStore;

    /**
     * 九块素材文本，加落账要用的：本批单子（仓位编号 → 净盈亏和平仓日，新增行里的仓位编号只认这些）、
     * 各笔单笔复盘写的归类行（仓位编号 → 行）、各笔做单笔复盘时还没有的条目（仓位编号 → 条目编号，由这篇补归类）、
     * 现役条目、本批单子的计划行 id 和这一期影子单的 id（落账后盖上这篇复盘的编号）。
     * shadowGrid 是四格表那一行，这一期没有影子单为空串：给模型看的在影子单块里，这里另拿一份接在复盘正文后面
     */
    public record ReviewMaterial(String statsBlock, String playStatsBlock, String rulerBlock, String viewBlock, String casesBlock,
                                 String shadowBlock, String marketBlock, String watchBlock, String ledgerBlock,
                                 Map<Long, ExperienceLedger.PeriodTrade> trades,
                                 Map<Long, List<ExperienceLedger.Classify>> debriefLines,
                                 Map<Long, Set<Long>> gaps, List<AiTraderExperience> active, List<Long> planIds,
                                 String shadowGrid, List<Long> shadowIds) {

        /** 这篇补的编号归类行里收得下的：（条目，单子）在 gaps 里列着；按单子分开，一个标记一行 */
        public Map<Long, List<ExperienceLedger.Classify>> gapLines(List<ExperienceLedger.Op> reviewOps) {
            Map<Long, List<ExperienceLedger.Classify>> out = new LinkedHashMap<>();
            for (ExperienceLedger.Op op : reviewOps) {
                if (op instanceof ExperienceLedger.Classify c) {
                    for (ExperienceLedger.Mark m : c.marks()) {
                        if (gaps.getOrDefault(m.positionId(), Set.of()).contains(c.id())) {
                            out.computeIfAbsent(m.positionId(), k -> new ArrayList<>()).add(new ExperienceLedger.Classify(c.id(), List.of(m)));
                        }
                    }
                }
            }
            return out;
        }

        /** 落账的归类：各笔单笔复盘写的，加上这篇补的（{@link #gapLines}），合成每条经验一行 */
        public List<ExperienceLedger.Classify> classifies(Map<Long, List<ExperienceLedger.Classify>> gapLines) {
            Map<Long, List<ExperienceLedger.Classify>> byPosition = new LinkedHashMap<>();
            debriefLines.forEach((id, rows) -> byPosition.put(id, new ArrayList<>(rows)));
            gapLines.forEach((id, rows) -> byPosition.get(id).addAll(rows));
            return ExperienceLedger.mergeDebriefs(byPosition, active);
        }
    }

    /** 上一期成功的复盘行；无 → null（本局首篇，素材窗口从本局开始算） */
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
     * 窗口内有过开仓动作（被拒的尝试也算），或者有做完单笔复盘、还没进过统一复盘、平仓不晚于窗口右端的单子，
     * 或者有出了结果（有 R）、还没进过反思的影子单，才有素材。限价没成交的、K 线不全算不出的影子单不单独算素材。
     * 单子要在 sim 的已平仓位里还找得到才算，和 {@link #assemble} 收单子是同一个口径
     */
    public boolean hasNewMaterial(AiTrader trader, long fromMs, long toMs) {
        if (shadowStore.list(trader.getId(), trader.getRoundNo()).stream()
                .anyMatch(s -> AiTraderShadow.STATUS_SETTLED.equals(s.getStatus()) && unreviewedBy(s, toMs))) {
            return true;
        }
        Long opens = decisionMapper.selectCount(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .gt(AiTraderDecision::getWakeTime, fromMs)
                .le(AiTraderDecision::getWakeTime, toMs)
                .like(AiTraderDecision::getActionsJson, "open_position"));
        if (opens != null && opens > 0) {
            return true;
        }
        Map<Long, AiTraderDecision> debriefs = debriefs(trader, unreviewed(plans(trader)).keySet());
        return !debriefs.isEmpty()
                && simTradeClient.getClosedPositions(trader.getSimUserId(), CLOSED_FETCH_LIMIT).stream()
                .anyMatch(p -> debriefs.containsKey(p.getId()) && closedBy(p, toMs));
    }

    /** 平仓不晚于 toMs：窗口右端以后才平的，等下一篇 */
    private static boolean closedBy(FuturesPositionDTO p, long toMs) {
        return TradePairing.msOf(p.getUpdatedAt()) <= toMs;
    }

    public ReviewMaterial assemble(AiTrader trader, long fromMs, long toMs, AgentLang lang) {
        // 先取还拿着的，再取已平的：两次之间平掉的仓位两边都有，按已平的算
        List<FuturesPositionDTO> held = simTradeClient.getAllPositions(trader.getSimUserId());
        List<FuturesPositionDTO> fetched = simTradeClient.getClosedPositions(trader.getSimUserId(), CLOSED_FETCH_LIMIT);
        List<AiTraderPlan> plans = plans(trader);
        Map<Long, AiTraderPlan> planByPosition = unreviewed(plans);
        Map<Long, AiTraderDecision> debriefs = debriefs(trader, planByPosition.keySet());
        // 本批单子，按平仓先后，最多 MAX_BATCH 笔
        List<CaseFileBuilder.TradeCase> cases = fetched.stream()
                .filter(p -> debriefs.containsKey(p.getId()) && closedBy(p, toMs))
                .sorted(Comparator.comparing(FuturesPositionDTO::getUpdatedAt))
                .limit(MAX_BATCH)
                .map(p -> caseFiles.build(p, planByPosition.get(p.getId()))).toList();
        ExperienceLedger.Live live = ledger.live(trader.getId(), trader.getRoundNo());
        List<AiTraderExperience> active = live.entries();
        Map<Long, List<ExperienceLedger.Classify>> lines = new LinkedHashMap<>();
        Map<Long, Set<Long>> gaps = new LinkedHashMap<>();
        for (CaseFileBuilder.TradeCase c : cases) {
            // 没有净盈亏的记不了账，它的归类不并进去，也不用补
            if (c.net() != null) {
                AiTraderDecision d = debriefs.get(c.pos().getId());
                lines.put(c.pos().getId(), parser.debriefClassifies(d.getReasoning()));
                Set<Long> added = addedAfter(active, d.getWakeTime());
                if (!added.isEmpty()) {
                    gaps.put(c.pos().getId(), added);
                }
            }
        }
        String stats = playStats.assembleWithReplay(trader, lang);
        Set<Long> inBatch = cases.stream().map(c -> c.pos().getId()).collect(Collectors.toSet());
        List<AiTraderShadow> due = shadowsDue(trader, toMs);
        String grid = due.isEmpty() ? "" : shadowGrid(due, cases, lang);
        return new ReviewMaterial(
                statsBlock(trader, fromMs, toMs, cases, lang),
                stats == null ? "" : stats,
                ruler.block(trader, lang),
                traderViews.reviewBlock(trader, fromMs, toMs, lang),
                casesBlock(cases, debriefs, gaps, cancelledLimits(trader, plans, fetched, fromMs, toMs),
                        heldOutside(plans, fetched, held, inBatch, fromMs, toMs), lang),
                shadowBlock(trader, due, grid, inBatch, fetched, held, lang),
                marketBlock(trader, fromMs, toMs, lang),
                watchBlock(trader, plans, fromMs, toMs, lang),
                ledgerBlock(trader, live, ExperienceLedger.mergeDebriefs(lines, active), cases, lang),
                periodTrades(trader, cases),
                lines, gaps, active,
                cases.stream().map(c -> c.plan().getId()).toList(),
                grid, due.stream().map(AiTraderShadow::getId).toList());
    }

    // ==================== 影子单 ====================

    /**
     * 这一期的影子单：结果出在窗口右端之前、还没进过反思的，按出结果的先后，最多 {@value #MAX_BATCH} 张；开着的能出结果就先算掉。
     * 限价没成交的、K 线不全算不出的也在里面
     */
    private List<AiTraderShadow> shadowsDue(AiTrader trader, long toMs) {
        return shadowStore.list(trader.getId(), trader.getRoundNo()).stream()
                .filter(s -> unreviewedBy(s, toMs))
                .sorted(Comparator.comparing(AiTraderShadow::getSettledAt))
                .limit(MAX_BATCH).toList();
    }

    /** 不再开着、结果出在 toMs 之前、还没进过反思 */
    private static boolean unreviewedBy(AiTraderShadow s, long toMs) {
        return !AiTraderShadow.STATUS_OPEN.equals(s.getStatus()) && s.getReviewId() == null && s.getSettledAt() <= toMs;
    }

    /**
     * 四格表一行：做了的是本批单子，按净盈亏；没做的是这一期出了结果的影子单，按 R，另给要是做了的净盈亏。
     * 没有 R 的（限价没成交、算不出）不算；没填数量的老影子单没有钱，钱里不算它们，单独说一句几张
     */
    private String shadowGrid(List<AiTraderShadow> due, List<CaseFileBuilder.TradeCase> cases, AgentLang lang) {
        List<BigDecimal> nets = cases.stream().map(CaseFileBuilder.TradeCase::net).filter(Objects::nonNull).toList();
        List<AiTraderShadow> settled = due.stream().filter(s -> s.getR() != null).toList();
        List<AiTraderShadow> miss = settled.stream().filter(s -> s.getR().signum() > 0).toList();
        List<AiTraderShadow> dodge = settled.stream().filter(s -> s.getR().signum() <= 0).toList();
        long noMoney = settled.stream().filter(s -> s.getPnl() == null).count();
        return prompts.get(lang, "reviewer.label.shadowGrid", Map.ofEntries(
                Map.entry("winN", nets.stream().filter(n -> n.signum() > 0).count()),
                Map.entry("winNet", ExperienceLedger.money(sum(nets.stream().filter(n -> n.signum() > 0).toList()))),
                Map.entry("lossN", nets.stream().filter(n -> n.signum() <= 0).count()),
                Map.entry("lossNet", ExperienceLedger.money(sum(nets.stream().filter(n -> n.signum() <= 0).toList()))),
                Map.entry("missN", miss.size()),
                Map.entry("missR", sumR(miss)),
                Map.entry("missNet", sumPnl(miss)),
                Map.entry("dodgeN", dodge.size()),
                Map.entry("dodgeR", sumR(dodge)),
                Map.entry("dodgeNet", sumPnl(dodge)),
                Map.entry("noMoney", noMoney == 0 ? ""
                        : prompts.get(lang, "reviewer.label.shadowGridNoMoney", Map.of("n", noMoney)))));
    }

    /** 这几张要是做了的净盈亏合计；没填数量的老影子单没有钱，不算 */
    private static String sumPnl(List<AiTraderShadow> list) {
        return ExperienceLedger.money(sum(list.stream().map(AiTraderShadow::getPnl).filter(Objects::nonNull).toList()));
    }

    private static BigDecimal sum(List<BigDecimal> values) {
        return values.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /**
     * 影子单块：这一期每张一段（单子、它写的为什么不真做、填的账本编号、结果；记下它的那一轮对这个币的结论；
     * 它开着的那段时间同币同向的真单），后面是四格表、按账本编号和按方向的合计（这一期，和本局累计含这一期）
     */
    private String shadowBlock(AiTrader trader, List<AiTraderShadow> due, String grid, Set<Long> inBatch,
                               List<FuturesPositionDTO> closed, List<FuturesPositionDTO> held, AgentLang lang) {
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.shadowHeader")).append('\n');
        if (due.isEmpty()) {
            return sb.append(prompts.get(lang, "reviewer.label.shadowNone")).append('\n').toString();
        }
        // 几个单币轮可以同一毫秒醒：按唤醒时刻配，再按币配（单币轮只给自己那个币记，整盘轮 symbol 为空）
        List<AiTraderDecision> rounds = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getWakeTime, AiTraderDecision::getSymbol,
                        AiTraderDecision::getReasoning)
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .in(AiTraderDecision::getWakeTime, due.stream().map(AiTraderShadow::getWakeTime).collect(Collectors.toSet())));
        String none = prompts.get(lang, "reviewer.label.none");
        String sep = prompts.get(lang, "reviewer.label.listSep");
        Set<Long> closedIds = closed.stream().map(FuturesPositionDTO::getId).collect(Collectors.toSet());
        for (AiTraderShadow s : due) {
            sb.append(prompts.get(lang, "reviewer.label.shadowRow", Map.ofEntries(
                    Map.entry("id", s.getId()), Map.entry("placed", SGT.shortFormat(s.getPlacedAt())),
                    Map.entry("symbol", s.getSymbol()), Map.entry("side", s.getSide()),
                    Map.entry("qty", s.getQuantity() == null ? prompts.get(lang, "reviewer.label.shadowQtyNone")
                            : prompts.get(lang, "reviewer.label.shadowQty", Map.of("qty", price(s.getQuantity())))),
                    Map.entry("entry", price(s.getEntryPrice())),
                    Map.entry("entryKind", prompts.get(lang, s.getLimitPrice() == null
                            ? "reviewer.label.shadowEntryMarket" : "reviewer.label.shadowEntryLimit")),
                    Map.entry("stop", price(s.getStopPrice())), Map.entry("target", price(s.getTargetPrice())),
                    Map.entry("whyNot", s.getWhyNot()),
                    Map.entry("ref", s.getLedgerRef() == null ? ""
                            : prompts.get(lang, "reviewer.label.shadowRef", Map.of("id", s.getLedgerRef()))),
                    Map.entry("result", shadowResult(s, lang))))).append('\n');
            AiTraderDecision round = rounds.stream().filter(d -> d.getWakeTime().equals(s.getWakeTime())
                    && (d.getSymbol() == null || d.getSymbol().equals(s.getSymbol()))).findFirst().orElse(null);
            sb.append(round == null ? prompts.get(lang, "reviewer.label.shadowRoundUnknown")
                    : prompts.get(lang, "reviewer.label.shadowRound", Map.of("decisionId", round.getId(),
                    "section", symbolSection(round.getReasoning(), s.getSymbol(), none)))).append('\n');
            // 它开着的那段时间在场的同币同向真单：已平的、还拿着的都算
            List<String> alongside = new ArrayList<>();
            for (FuturesPositionDTO p : closed) {
                if (sameWay(p, s) && TradePairing.msOf(p.getCreatedAt()) <= s.getSettledAt()
                        && TradePairing.msOf(p.getUpdatedAt()) >= s.getPlacedAt()) {
                    alongside.add(alongsideText(p, inBatch.contains(p.getId()) ? "shadowAlongsideBatch" : "shadowAlongsideClosed", lang));
                }
            }
            for (FuturesPositionDTO p : held) {
                if (!closedIds.contains(p.getId()) && sameWay(p, s) && TradePairing.msOf(p.getCreatedAt()) <= s.getSettledAt()) {
                    alongside.add(alongsideText(p, "shadowAlongsideHeld", lang));
                }
            }
            sb.append(alongside.isEmpty() ? prompts.get(lang, "reviewer.label.shadowAlongsideNone")
                    : prompts.get(lang, "reviewer.label.shadowAlongside", Map.of("trades", String.join(sep, alongside)))).append('\n');
        }
        sb.append(prompts.get(lang, "reviewer.label.shadowGridHeader")).append('\n').append(grid).append('\n');
        // 本局累计：进过反思的，加上这一期的
        List<AiTraderShadow> settledDue = due.stream().filter(s -> s.getR() != null).toList();
        List<AiTraderShadow> all = new ArrayList<>(shadowStore.reviewed(trader.getId(), trader.getRoundNo()));
        all.addAll(settledDue);
        Map<Long, List<AiTraderShadow>> dueByRef = settledDue.stream().filter(s -> s.getLedgerRef() != null)
                .collect(Collectors.groupingBy(AiTraderShadow::getLedgerRef, LinkedHashMap::new, Collectors.toList()));
        if (!dueByRef.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.shadowByRefHeader")).append('\n');
            dueByRef.forEach((ref, list) -> {
                List<AiTraderShadow> allOfRef = all.stream().filter(s -> ref.equals(s.getLedgerRef())).toList();
                sb.append(prompts.get(lang, "reviewer.label.shadowByRef", Map.of("id", ref,
                        "n", list.size(), "r", sumR(list), "allN", allOfRef.size(), "allR", sumR(allOfRef)))).append('\n');
            });
        }
        sb.append(prompts.get(lang, "reviewer.label.shadowBySide", Map.of(
                "longN", ofSide(settledDue, true).size(), "longR", sumR(ofSide(settledDue, true)),
                "longAllN", ofSide(all, true).size(), "longAllR", sumR(ofSide(all, true)),
                "shortN", ofSide(settledDue, false).size(), "shortR", sumR(ofSide(settledDue, false)),
                "shortAllN", ofSide(all, false).size(), "shortAllR", sumR(ofSide(all, false))))).append('\n');
        return sb.toString();
    }

    /** 结果那半句：到目标、到止损带出结果的时刻，到期带收盘价；限价没成交的、K 线不全算不出的没有 R */
    private String shadowResult(AiTraderShadow s, AgentLang lang) {
        if (AiTraderShadow.STATUS_UNFILLED.equals(s.getStatus())) {
            return prompts.get(lang, "reviewer.label.shadowResultUnfilled");
        }
        if (AiTraderShadow.STATUS_NO_DATA.equals(s.getStatus())) {
            return prompts.get(lang, "reviewer.label.shadowResultNoData");
        }
        String money = s.getPnl() == null ? ""
                : prompts.get(lang, "reviewer.label.shadowMoney", Map.of("pnl", ExperienceLedger.money(s.getPnl())));
        return prompts.get(lang, "reviewer.label.shadowResult." + s.getOutcome().toLowerCase(Locale.ROOT), Map.of(
                "at", SGT.shortFormat(s.getSettledAt()), "exit", price(s.getExitPrice()), "r", ExperienceLedger.money(s.getR()),
                "money", money));
    }

    private static boolean sameWay(FuturesPositionDTO p, AiTraderShadow s) {
        return s.getSymbol().equals(p.getSymbol()) && s.getSide().equals(p.getSide());
    }

    private String alongsideText(FuturesPositionDTO p, String stateKey, AgentLang lang) {
        return prompts.get(lang, "reviewer.label.shadowAlongsideTrade", Map.of("id", p.getId(),
                "opened", SGT.shortFormat(TradePairing.msOf(p.getCreatedAt())), "state", prompts.get(lang, "reviewer.label." + stateKey)));
    }

    private static List<AiTraderShadow> ofSide(List<AiTraderShadow> list, boolean isLong) {
        return list.stream().filter(s -> "LONG".equals(s.getSide()) == isLong).toList();
    }

    private static String sumR(List<AiTraderShadow> list) {
        return ExperienceLedger.money(sum(list.stream().map(AiTraderShadow::getR).toList()));
    }

    /** 单笔复盘开跑之后才新增的现役条目（发现不算），那篇复盘没见过它们 */
    private static Set<Long> addedAfter(List<AiTraderExperience> active, long debriefAt) {
        return active.stream()
                .filter(e -> !AiTraderExperience.KIND_FINDING.equals(e.getKind()) && TradePairing.msOf(e.getCreatedAt()) > debriefAt)
                .map(AiTraderExperience::getId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private List<AiTraderPlan> plans(AiTrader trader) {
        return planMapper.selectList(new LambdaQueryWrapper<AiTraderPlan>()
                .eq(AiTraderPlan::getTraderId, trader.getId())
                .eq(AiTraderPlan::getRoundNo, trader.getRoundNo()));
    }

    /** 还能进统一复盘的计划行：绑了仓位、已归档、主人没标不算数、还没进过统一复盘。键是仓位编号 */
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

    /** 这些仓位各自成功的单笔复盘（有几篇取最新的），键是仓位编号；没复盘成功过的不在里面 */
    private Map<Long, AiTraderDecision> debriefs(AiTrader trader, Collection<Long> positionIds) {
        Map<Long, AiTraderDecision> out = new HashMap<>();
        if (positionIds.isEmpty()) {
            return out;
        }
        for (AiTraderDecision d : decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getPositionId, AiTraderDecision::getWakeTime,
                        AiTraderDecision::getReasoning)
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .eq(AiTraderDecision::getKind, AiTraderDecision.KIND_DEBRIEF)
                .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                .in(AiTraderDecision::getPositionId, positionIds)
                .orderByAsc(AiTraderDecision::getId))) {
            out.put(d.getPositionId(), d);
        }
        return out;
    }

    /**
     * 本批单子按仓位编号：净盈亏取事实表那个数，平仓日是新加坡日期，再带上开这笔仓的那一轮实际跑的时段。
     * 开仓那一轮由 {@link TradeRecordService#openDecisions} 认，续立、补立的计划认不出是哪一轮开的，时段为空。
     * 没有净盈亏的记不了账，不收
     */
    private Map<Long, ExperienceLedger.PeriodTrade> periodTrades(AiTrader trader, List<CaseFileBuilder.TradeCase> cases) {
        Map<Long, AiTraderDecision> openByPlan = tradeRecords.openDecisions(trader,
                cases.stream().map(CaseFileBuilder.TradeCase::plan).toList());
        Map<Long, ExperienceLedger.PeriodTrade> out = new HashMap<>();
        for (CaseFileBuilder.TradeCase c : cases) {
            if (c.net() != null) {
                AiTraderDecision open = openByPlan.get(c.plan().getId());
                DebriefMaterialAssembler.Span round = open == null ? null : DebriefMaterialAssembler.Span.of(open);
                out.put(c.pos().getId(), new ExperienceLedger.PeriodTrade(c.net(),
                        Instant.ofEpochMilli(TradePairing.msOf(c.pos().getUpdatedAt())).atZone(SGT.ZONE).toLocalDate(),
                        round == null ? null : round.from(), round == null ? null : round.to()));
            }
        }
        return out;
    }

    // ==================== 战绩表 ====================

    /** 权益和回撤看窗口，笔数胜负合计数的是本批单子 */
    private String statsBlock(AiTrader t, long fromMs, long toMs, List<CaseFileBuilder.TradeCase> cases, AgentLang lang) {
        // 权益是每行落库前取的，按落库时刻排。起始权益 = 窗口起点前最后落库的那条；开局首次复盘无前值 → 初始资金
        AiTraderDecision prior = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .isNotNull(AiTraderDecision::getEquity)
                .le(AiTraderDecision::getCreatedAt, TradePairing.localOf(fromMs))
                .orderByDesc(AiTraderDecision::getCreatedAt)
                .last("LIMIT 1"));
        BigDecimal start = prior != null ? prior.getEquity() : INITIAL_BALANCE;
        List<AiTraderDecision> series = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getCreatedAt, AiTraderDecision::getEquity)
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .isNotNull(AiTraderDecision::getEquity)
                .gt(AiTraderDecision::getCreatedAt, TradePairing.localOf(fromMs))
                .le(AiTraderDecision::getCreatedAt, TradePairing.localOf(toMs))
                .orderByAsc(AiTraderDecision::getCreatedAt));
        BigDecimal end = series.isEmpty() ? start : series.getLast().getEquity();

        BigDecimal returnPct = start.signum() > 0
                ? end.subtract(start).multiply(BigDecimal.valueOf(100)).divide(start, 2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;
        BigDecimal maxDd = getMaxDd(start, series);
        long wins = cases.stream().filter(CaseFileBuilder.TradeCase::win).count();
        BigDecimal pnlSum = cases.stream().map(CaseFileBuilder.TradeCase::net)
                .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);

        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.statsHeader")).append('\n');
        sb.append(prompts.get(lang, "reviewer.label.statsEquity", Map.of(
                "start", start.setScale(2, RoundingMode.HALF_UP),
                "end", end.setScale(2, RoundingMode.HALF_UP),
                "pct", signed(returnPct)))).append('\n');
        sb.append(prompts.get(lang, "reviewer.label.statsDrawdown", Map.of("dd", maxDd))).append('\n');
        if (cases.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.noClosed")).append('\n');
        } else {
            sb.append(prompts.get(lang, "reviewer.label.statsClosed", Map.of(
                    "n", cases.size(), "wins", wins, "losses", cases.size() - wins,
                    "winRate", wins * 100 / cases.size(),
                    "pnl", signed(pnlSum.setScale(2, RoundingMode.HALF_UP))))).append('\n');
        }
        return sb.toString();
    }

    private static @NonNull BigDecimal getMaxDd(BigDecimal start, List<AiTraderDecision> series) {
        BigDecimal peak = start;
        BigDecimal maxDd = BigDecimal.ZERO;
        for (AiTraderDecision d : series) {
            BigDecimal e = d.getEquity();
            if (e.compareTo(peak) > 0) {
                peak = e;
            } else if (peak.signum() > 0) {
                BigDecimal dd = peak.subtract(e).multiply(BigDecimal.valueOf(100))
                        .divide(peak, 2, RoundingMode.HALF_UP);
                if (dd.compareTo(maxDd) > 0) {
                    maxDd = dd;
                }
            }
        }
        return maxDd;
    }

    // ==================== 本批单子 ====================

    /**
     * 本批单子按平仓先后列出，代码不分组（分组由复盘模型自己定）；每笔是事实表加它的单笔复盘正文（标着平仓后多久做的），
     * 复盘之后才新增的条目列在正文下面；末尾是本批重放汇总、窗口里没成交就撤掉的限价档、窗口里持有过但不在本批的仓位
     */
    private String casesBlock(List<CaseFileBuilder.TradeCase> cases, Map<Long, AiTraderDecision> debriefs,
                              Map<Long, Set<Long>> gaps, List<CaseFileBuilder.CancelledLimit> cancelled,
                              List<HeldOutside> held, AgentLang lang) {
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.casesHeader",
                Map.of("guide", caseRenderer.guide(lang)))).append('\n');
        if (cases.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.casesNone")).append('\n');
        }
        for (CaseFileBuilder.TradeCase c : cases) {
            AiTraderDecision d = debriefs.get(c.pos().getId());
            sb.append(caseRenderer.render(c, lang));
            sb.append(prompts.get(lang, "reviewer.label.caseDebrief", Map.of("after", CaseFileRenderer.humanize(prompts,
                    d.getWakeTime() - TradePairing.msOf(c.pos().getUpdatedAt()), lang)))).append('\n');
            parser.debriefBody(d.getReasoning()).lines().forEach(line -> sb.append("    ").append(line).append('\n'));
            Set<Long> gap = gaps.get(c.pos().getId());
            if (gap != null) {
                sb.append(prompts.get(lang, "reviewer.label.caseGap", Map.of("ids", gap.stream().map(id -> "#" + id)
                        .collect(Collectors.joining(prompts.get(lang, "reviewer.label.listSep")))))).append('\n');
            }
        }
        List<CaseFileBuilder.Replay> replays = cases.stream()
                .map(CaseFileBuilder.TradeCase::replay).filter(Objects::nonNull).toList();
        if (!replays.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.caseReplaySummary")).append('\n')
                    .append(playStats.replayLines(replays, lang));
        }
        if (!cancelled.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.cancelledHeader")).append('\n');
            for (CaseFileBuilder.CancelledLimit c : cancelled) {
                AiTraderPlan plan = c.plan();
                sb.append(prompts.get(lang, "reviewer.label.cancelledRow", Map.of(
                        "symbol", plan.getSymbol(), "side", plan.getSide(),
                        "limit", price(c.limit()),
                        "stop", price(c.stop()),
                        "target", caseRenderer.targets(c.targets(), lang),
                        "closed", SGT.shortFormat(c.cancelledAt()),
                        "reason", c.entry() == null ? prompts.get(lang, "trader.cancelReason.unknown") : nullSafe(c.entry().getReason()),
                        "after", cancelledAfter(c, lang)))).append('\n');
            }
        }
        sb.append(prompts.get(lang, "reviewer.label.heldHeader")).append('\n');
        if (held.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.heldNone")).append('\n');
        }
        for (HeldOutside h : held) {
            sb.append(prompts.get(lang, "reviewer.label.heldRow", Map.of(
                    "id", h.pos().getId(),
                    "symbol", h.pos().getSymbol(), "side", h.pos().getSide(),
                    "play", h.plan().getPlayType() == null ? prompts.get(lang, "reviewer.label.caseGeneral") : h.plan().getPlayType(),
                    "opened", SGT.shortFormat(TradePairing.msOf(h.pos().getCreatedAt())),
                    "entry", entryPrice(h.plan(), h.pos(), lang),
                    "state", prompts.get(lang, h.closedInWindow() ? "reviewer.label.heldClosed" : "reviewer.label.heldOpen"))))
                    .append('\n');
        }
        return sb.toString();
    }

    /** 窗口里持有过、不在本批的一个仓位；closedInWindow 是窗口结束前它已经平了 */
    private record HeldOutside(FuturesPositionDTO pos, AiTraderPlan plan, boolean closedInWindow) {
    }

    /**
     * 窗口里持有过、不在本批的仓位：开仓不晚于窗口右端，并且窗口结束时还拿着、或者平仓晚于窗口左端。
     * 窗口左端和行情块一样最多回看 {@link #MARKET_LOOKBACK_MS}。
     * 只认本局计划行绑着的，主人标了不算数的不列；按开仓先后排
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
            long closeMs = TradePairing.msOf(p.getUpdatedAt());
            if (!inBatch.contains(p.getId()) && planByPosition.containsKey(p.getId())
                    && TradePairing.msOf(p.getCreatedAt()) <= toMs && closeMs > since) {
                out.add(new HeldOutside(p, planByPosition.get(p.getId()), closeMs <= toMs));
            }
        }
        for (FuturesPositionDTO p : open) {
            if (!closedIds.contains(p.getId()) && planByPosition.containsKey(p.getId())
                    && TradePairing.msOf(p.getCreatedAt()) <= toMs) {
                out.add(new HeldOutside(p, planByPosition.get(p.getId()), false));
            }
        }
        out.sort(Comparator.comparing(h -> h.pos().getCreatedAt()));
        return out;
    }

    /** 这一行的价：首批里最早成交那一档的成交价；首批没有成交档的（续立、补立的计划，没有逐档记录的旧计划）给仓位均价 */
    private String entryPrice(AiTraderPlan plan, FuturesPositionDTO pos, AgentLang lang) {
        return PlanEntry.read(plan).stream()
                .filter(e -> !e.isAdd() && "FILLED".equals(e.getStatus()))
                .min(Comparator.comparing(PlanEntry::getClosedAt))
                .map(e -> prompts.get(lang, "reviewer.label.heldFirstFill", Map.of("price", price(e.getFilledPrice()))))
                .orElseGet(() -> prompts.get(lang, "reviewer.label.heldAverage", Map.of("price", price(pos.getEntryPrice()))));
    }

    /**
     * 窗口里没成交就撤掉的限价档：有逐档记录的看撤单时刻；没有的旧计划是没绑过仓位就归档的那种，看归档时刻。
     * 主人标了不算数的计划不列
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
    private String cancelledAfter(CaseFileBuilder.CancelledLimit c, AgentLang lang) {
        String targets = caseRenderer.targetsAfter(c.targets(), c.reachedTargets(), lang);
        if (c.end() == CaseFileBuilder.CancelledEnd.NOT_CROSSED) {
            return prompts.get(lang, "reviewer.label.cancelledNotCrossed", Map.of("targetsAfter", targets));
        }
        return prompts.get(lang, "reviewer.label.cancelledCrossed", Map.of(
                "at", SGT.shortFormat(c.crossedAt()),
                "end", prompts.get(lang, switch (c.end()) {
                    case STOPPED -> "reviewer.label.cancelledStopped";
                    case TARGETS_DONE -> "reviewer.label.cancelledTargetsDone";
                    default -> "reviewer.label.cancelledUndecided";
                }),
                "targetsAfter", targets));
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

    private String marketBlock(AiTrader t, long fromMs, long toMs, AgentLang lang) {
        long from = Math.max(fromMs, toMs - MARKET_LOOKBACK_MS);
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.marketHeader")).append('\n');
        for (String symbol : t.getSymbols().split(",")) {
            symbol = symbol.trim();
            if (symbol.isEmpty()) {
                continue;
            }
            CaseFileBuilder.MarketWindow w = caseFiles.market(symbol, from, toMs);
            if (w == null) {
                sb.append(prompts.get(lang, "reviewer.label.marketNoBars", Map.of("symbol", symbol))).append('\n');
                continue;
            }
            sb.append(prompts.get(lang, "reviewer.label.marketRow", Map.of(
                    "symbol", symbol,
                    "open", price(w.open()), "close", price(w.close()),
                    "low", price(w.low()), "lowAt", SGT.shortFormat(w.lowAt()),
                    "high", price(w.high()), "highAt", SGT.shortFormat(w.highAt()),
                    "range", w.lowToHighPct()))).append('\n');
        }
        return sb.toString();
    }

    // ==================== 盯盘布防 ====================

    /**
     * 期间布的盯盘条件、命中，以及得知命中那轮对该币的交易动作与该币结论；整期没布过条件的币点名
     *
     * @param plans 本局全部计划，认动作动的是哪个币用
     */
    private String watchBlock(AiTrader t, List<AiTraderPlan> plans, long fromMs, long toMs, AgentLang lang) {
        List<AiTraderWatch> rows = watchStore.inWindow(t.getId(), t.getRoundNo(), fromMs, toMs);
        List<AiTraderWatch> created = rows.stream()
                .filter(w -> w.getCreatedWakeTime() > fromMs && w.getCreatedWakeTime() <= toMs).toList();
        List<AiTraderWatch> fired = rows.stream()
                .filter(w -> w.getFiredAt() != null && w.getFiredAt() > fromMs && w.getFiredAt() <= toMs)
                .sorted(Comparator.comparingLong(AiTraderWatch::getFiredAt)).toList();
        List<AiTraderWatch> armed = watchStore.armed(t.getId(), t.getRoundNo());
        // 期间为哪些币布过条件，按条件归属的币算，不按盯的是哪个币的价格；窗口前布下、现在还在盯的也算有条件
        Set<String> createdSymbols = new LinkedHashSet<>();
        created.forEach(w -> createdSymbols.add(w.getForSymbol()));
        Set<String> covered = new LinkedHashSet<>(createdSymbols);
        armed.forEach(w -> covered.add(w.getForSymbol()));
        List<String> idle = Arrays.stream(t.getSymbols().split(",")).map(String::trim)
                .filter(s -> !s.isEmpty() && !covered.contains(s)).toList();
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.watchHeader")).append('\n');
        sb.append(prompts.get(lang, "reviewer.label.watchSummary", Map.of(
                "n", created.size(),
                "symbols", createdSymbols.isEmpty() ? prompts.get(lang, "reviewer.label.none") : String.join(", ", createdSymbols),
                "hits", fired.size(),
                "armed", armed.size(),
                "idle", idle.isEmpty() ? ""
                        : prompts.get(lang, "reviewer.label.watchIdle", Map.of("symbols", String.join(", ", idle)))))).append('\n');
        WatchRounds.Coins coins = WatchRounds.Coins.of(plans);
        for (AiTraderWatch w : fired) {
            sb.append(prompts.get(lang, "reviewer.label.watchHit", Map.of(
                    "firedAt", SGT.shortFormat(w.getFiredAt()),
                    "detail", WatchText.detail(w, w.getFiredPrice(), prompts, lang) + WatchText.falsifyTag(w, prompts, lang),
                    "note", WatchText.note(w, prompts, lang),
                    "followUp", followUp(t, w, coins, lang)))).append('\n');
        }
        return sb.toString();
    }

    /**
     * 得知命中的那轮：时刻、唤醒类型、那轮对该币的交易动作（带做成的时刻）、条件归属那个币的结论段（带那一轮写完的时刻）。
     * 开场白里告诉它的，woke_at 就是那一轮的 wake_time；进行中插话告诉它的，woke_at 是插进去那一刻，找那时在跑的那一轮，换一句写法
     */
    private String followUp(AiTrader t, AiTraderWatch w, WatchRounds.Coins coins, AgentLang lang) {
        WatchRounds.Told told = watchRounds.told(t, w);
        if (told == null) {
            return prompts.get(lang, "reviewer.label.watchUnreported");
        }
        AiTraderDecision d = told.round();
        boolean midRound = told.midRound();
        String none = prompts.get(lang, "reviewer.label.none");
        // 那一轮开始的时刻：开场白里告诉的就是 woke_at
        long roundStart = midRound && d != null ? d.getWakeTime() : w.getWokeAt();
        return prompts.get(lang, midRound ? "reviewer.label.watchFollowUpMid" : "reviewer.label.watchFollowUp", Map.of(
                "wokeAt", SGT.shortFormat(roundStart),
                "toldAt", SGT.shortFormat(w.getWokeAt()),
                "kind", d == null ? none : d.getKind(),
                "actions", d == null ? none : tradeActions(d, w.getForSymbol(), midRound ? w.getWokeAt() : null, coins, lang),
                // 结论是那一轮最后写的，落库时刻就是写完的时刻
                "written", d == null ? "" : prompts.get(lang, "reviewer.label.watchWritten",
                        Map.of("time", SGT.shortFormat(TradePairing.msOf(d.getCreatedAt())))),
                "section", d == null ? none : symbolSection(d.getReasoning(), w.getForSymbol(), none)));
    }

    /**
     * 那轮对这个币的交易动作：工具名列表，前面是这条动作记下的时刻（老行没记就不写）；
     * 被护栏拒的、sim 报错的、结果未知的各带标，没标的才是做成了。认不出动的是哪个币的照列
     *
     * @param since 插话告诉它的时刻：只列这之后做的；老行的动作没记时刻，照列。开场白里告诉的给 null
     */
    private String tradeActions(AiTraderDecision d, String symbol, Long since, WatchRounds.Coins coins, AgentLang lang) {
        List<String> out = new ArrayList<>();
        for (WatchRounds.Leg leg : WatchRounds.legs(d, symbol, since, coins)) {
            JsonNode a = leg.node();
            String tool = a.path("tool").asString();
            String status = a.path("status").asString("");
            String key = a.has("rejected") ? "watchRejected"
                    : TradeActions.ERROR.equals(status) ? "watchFailed"
                    : TradeActions.NOT_ATTEMPTED.equals(status) ? "watchNotAttempted"
                    : TradeActions.LIQUIDATED.equals(status) ? "watchLiquidated"
                    : TradeActions.UNKNOWN.equals(status) ? "watchUnknown" : null;
            String at = leg.at() == null ? "" : SGT.shortFormat(leg.at()) + " ";
            out.add(at + (key == null ? tool : prompts.get(lang, "reviewer.label." + key, Map.of("tool", tool))));
        }
        return out.isEmpty() ? prompts.get(lang, "reviewer.label.watchNoAction") : String.join(", ", out);
    }

    /** 那轮结论里该币的段，压成一行 */
    private String symbolSection(String reasoning, String symbol, String none) {
        String section = decisionText.symbolSection(reasoning, symbol);
        if (section == null) {
            return none;
        }
        return section.length() > MAX_SECTION ? section.substring(0, MAX_SECTION) + "…" : section;
    }

    // ==================== 经验账本 ====================

    /**
     * 账本块：大类一行（合起来的账和转正算的账）下面缩进列它的条目，再是没归类的条目；每条下面是本批归到它那里的单子。
     * 主人钉住、下面空了的大类也列出来（可以再归进去）。末尾是已记录的发现、退役名单（条目和大类，大类下面列着随它失效的条目）
     */
    private String ledgerBlock(AiTrader t, ExperienceLedger.Live live, List<ExperienceLedger.Classify> classifies,
                               List<CaseFileBuilder.TradeCase> cases, AgentLang lang) {
        List<AiTraderExperience> entries = live.lessons();
        List<AiTraderExperienceGroup> groups = live.groups();
        Map<Long, List<AiTraderExperience>> members = new LinkedHashMap<>();
        entries.stream().filter(e -> e.getGroupId() != null)
                .forEach(e -> members.computeIfAbsent(e.getGroupId(), k -> new ArrayList<>()).add(e));
        List<AiTraderExperience> singles = entries.stream().filter(e -> e.getGroupId() == null).toList();
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.ledgerHeader",
                Map.of("n", entries.size(), "g", members.size(), "u", singles.size()))).append('\n');
        if (entries.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.ledgerEmpty")).append('\n');
        }
        Map<Long, List<ExperienceLedger.Mark>> sorted = classifies.stream()
                .collect(Collectors.toMap(ExperienceLedger.Classify::id, ExperienceLedger.Classify::marks));
        Map<Long, CaseFileBuilder.TradeCase> caseByPosition = cases.stream()
                .collect(Collectors.toMap(c -> c.pos().getId(), c -> c));
        Map<Long, ExperienceLedger.Tally> tallies = ledger.tallies(entries);
        Map<Long, ExperienceLedger.Tally> groupTallies = ledger.groupTallies(groups, entries);
        for (AiTraderExperienceGroup g : groups) {
            List<AiTraderExperience> list = members.getOrDefault(g.getId(), List.of());
            sb.append(prompts.get(lang, "reviewer.label.ledgerGroupRow", Map.of(
                    "ref", ExperienceLedger.groupRef(prompts, g.getId(), lang),
                    "kind", prompts.get(lang, "trader.label.ledgerKind." + g.getKind().toLowerCase(Locale.ROOT)),
                    "dir", prompts.get(lang, "reviewer.op.dir." + g.getDirection().toLowerCase(Locale.ROOT)),
                    "name", g.getName(),
                    "tally", groupTallyText(g, groupTallies.get(g.getId()), lang)))).append('\n');
            for (AiTraderExperience e : list) {
                sb.append("  ").append(entryRow(e, memberTallyText(e, tallies.get(e.getId()), lang), lang)).append('\n');
                List<ExperienceLedger.Mark> marks = sorted.get(e.getId());
                if (marks != null) {
                    sb.append("  ").append(sortedLine(marks, caseByPosition, lang)).append('\n');
                }
            }
        }
        if (!groups.isEmpty() && !singles.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.ledgerUngrouped")).append('\n');
        }
        for (AiTraderExperience e : singles) {
            sb.append(entryRow(e, tallyText(e, tallies.get(e.getId()), lang), lang)).append('\n');
            List<ExperienceLedger.Mark> marks = sorted.get(e.getId());
            if (marks != null) {
                sb.append(sortedLine(marks, caseByPosition, lang)).append('\n');
            }
        }
        List<AiTraderExperience> findings = live.entries().stream()
                .filter(e -> AiTraderExperience.KIND_FINDING.equals(e.getKind())).toList();
        if (!findings.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.findingsHeader")).append('\n');
            for (AiTraderExperience f : findings) {
                sb.append(prompts.get(lang, "reviewer.label.findingRow", Map.of(
                        "id", f.getId(), "text", f.getText(), "evidence", nullSafe(f.getEvidence())))).append('\n');
            }
        }
        List<AiTraderExperience> retired = ledger.retired(t.getId(), t.getRoundNo());
        List<AiTraderExperienceGroup> retiredGroups = ledger.retiredGroups(t.getId(), t.getRoundNo());
        if (!retired.isEmpty() || !retiredGroups.isEmpty()) {
            sb.append(prompts.get(lang, "reviewer.label.retiredHeader")).append('\n');
            for (AiTraderExperience r : retired) {
                sb.append(prompts.get(lang, "reviewer.label.retiredRow", Map.of(
                        "id", r.getId(), "text", r.getText(), "reason", nullSafe(r.getRetireReason())))).append('\n');
            }
            // 随大类失效的条目自己还是现役状态，列在大类下面
            Map<Long, List<AiTraderExperience>> gone = ledger.members(retiredGroups.stream().map(AiTraderExperienceGroup::getId).toList())
                    .stream().collect(Collectors.groupingBy(AiTraderExperience::getGroupId, LinkedHashMap::new, Collectors.toList()));
            for (AiTraderExperienceGroup g : retiredGroups) {
                sb.append(prompts.get(lang, "reviewer.label.retiredGroupRow", Map.of(
                        "ref", ExperienceLedger.groupRef(prompts, g.getId(), lang), "name", g.getName(),
                        "reason", nullSafe(g.getRetireReason())))).append('\n');
                for (AiTraderExperience e : gone.getOrDefault(g.getId(), List.of())) {
                    sb.append(prompts.get(lang, "reviewer.label.retiredMemberRow", Map.of(
                            "id", e.getId(), "text", e.getText()))).append('\n');
                }
            }
        }
        return sb.toString();
    }

    /** 一条经验的行：编号、种类、格子、方向、单子类型、正文、账、证据 */
    private String entryRow(AiTraderExperience e, String tally, AgentLang lang) {
        return prompts.get(lang, "reviewer.label.ledgerRow", Map.of(
                "id", e.getId(),
                "kind", prompts.get(lang, "trader.label.ledgerKind." + e.getKind().toLowerCase(Locale.ROOT)),
                "slot", prompts.get(lang, "reviewer.op.slot." + ExperienceLedger.slotKey(e.getSlot())),
                "dir", prompts.get(lang, "reviewer.op.dir." + e.getDirection().toLowerCase(Locale.ROOT)),
                "play", e.getPlayType() == null ? prompts.get(lang, "reviewer.op.general") : e.getPlayType(),
                "text", e.getText(),
                "tally", tally,
                "evidence", nullSafe(e.getEvidence())));
    }

    /** 条目行下面那一行：本批单笔复盘归到它这里的单子，按标记分开（名下、引用不符、守、破） */
    private String sortedLine(List<ExperienceLedger.Mark> marks, Map<Long, CaseFileBuilder.TradeCase> caseByPosition,
                              AgentLang lang) {
        String sep = prompts.get(lang, "reviewer.label.listSep");
        Map<String, List<String>> byMark = new LinkedHashMap<>();
        for (ExperienceLedger.Mark m : marks) {
            CaseFileBuilder.TradeCase c = caseByPosition.get(m.positionId());
            byMark.computeIfAbsent(m.mark(), k -> new ArrayList<>()).add(prompts.get(lang, "reviewer.label.ledgerTrade", Map.of(
                    "id", c.pos().getId(),
                    "symbol", c.pos().getSymbol(), "side", c.pos().getSide(),
                    "play", c.playType() == null ? prompts.get(lang, "reviewer.label.caseGeneral") : c.playType(),
                    "opened", SGT.shortFormat(TradePairing.msOf(c.pos().getCreatedAt())),
                    "net", signed(c.net()))));
        }
        return prompts.get(lang, "reviewer.label.ledgerSorted", Map.of("marks", byMark.entrySet().stream()
                .map(e -> prompts.get(lang, "reviewer.op." + e.getKey().toLowerCase(Locale.ROOT)) + " " + String.join(sep, e.getValue()))
                .collect(Collectors.joining(prompts.get(lang, "reviewer.label.ledgerSortedSep")))));
    }

    /** 账本行里代码记的账：执行缺口是守几次破几次加守的、破的单子各几笔合计多少；其余是名下累计和当前段，引用不符大于 0 才带 */
    private String tallyText(AiTraderExperience e, ExperienceLedger.Tally t, AgentLang lang) {
        if (AiTraderExperience.KIND_GAP.equals(e.getKind())) {
            return gapTallyText(t, lang);
        }
        return prompts.get(lang, "reviewer.label.ledgerTally", Map.of(
                "n", t.under(),
                "wins", t.wins(),
                "losses", t.losses(),
                "net", ExperienceLedger.money(t.net()),
                "days", t.days(),
                "segN", t.segmentUnder(),
                "segNet", ExperienceLedger.money(t.segmentNet()),
                "segDays", t.segmentDays(),
                "miscited", t.miscited() > 0
                        ? prompts.get(lang, "reviewer.label.ledgerTallyMiscited", Map.of("m", t.miscited())) : ""));
    }

    /** 大类下面一条的账：执行缺口同没归类的；其余只给名下累计（转正、降级看大类，没有自己的段） */
    private String memberTallyText(AiTraderExperience e, ExperienceLedger.Tally t, AgentLang lang) {
        if (AiTraderExperience.KIND_GAP.equals(e.getKind())) {
            return gapTallyText(t, lang);
        }
        return prompts.get(lang, "reviewer.label.ledgerMemberTally", Map.of(
                "n", t.under(),
                "wins", t.wins(),
                "losses", t.losses(),
                "net", ExperienceLedger.money(t.net()),
                "days", t.days(),
                "miscited", t.miscited() > 0
                        ? prompts.get(lang, "reviewer.label.ledgerTallyMiscited", Map.of("m", t.miscited())) : ""));
    }

    /** 大类的账：执行缺口类是合起来的守、破（同一笔只算一次）；其余是合起来的名下累计，加上转正算的那份 */
    private String groupTallyText(AiTraderExperienceGroup g, ExperienceLedger.Tally t, AgentLang lang) {
        if (AiTraderExperience.KIND_GAP.equals(g.getKind())) {
            return gapTallyText(t, lang);
        }
        return prompts.get(lang, "reviewer.label.ledgerGroupTally", Map.of(
                "n", t.under(),
                "wins", t.wins(),
                "losses", t.losses(),
                "net", ExperienceLedger.money(t.net()),
                "days", t.days(),
                "segN", t.segmentUnder(),
                "segNet", ExperienceLedger.money(t.segmentNet()),
                "segDays", t.segmentDays(),
                "miscited", t.miscited() > 0
                        ? prompts.get(lang, "reviewer.label.ledgerTallyMiscited", Map.of("m", t.miscited())) : ""));
    }

    /** 执行缺口的账：守、破各几次（按开仓那一轮数），守的、破的单子各几笔、合计多少（按单子数） */
    private String gapTallyText(ExperienceLedger.Tally t, AgentLang lang) {
        return prompts.get(lang, "reviewer.label.ledgerTallyGap", Map.of(
                "kept", t.kept(), "broken", t.broken(),
                "keptTrades", t.keptTrades(), "keptNet", ExperienceLedger.money(t.keptNet()), "keptDays", t.keptDays(),
                "brokenTrades", t.brokenTrades(), "brokenNet", ExperienceLedger.money(t.brokenNet()), "brokenDays", t.brokenDays()));
    }
}
