package com.mawai.wiibagent.trader.wakeup;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.StopOrders;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibquant.market.service.CrossAssetService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 开场白里的观察包。{@link #assemble}：上次醒来后的事件 + 账户状态（持仓带自上次完成决策以来的波动）+ 近 24 小时自己的开平仓
 * + 上一轮结论（每个币最近一次写下的那段，没变化的币沿用旧段）+ 承诺块（持仓与挂单的失效条件、布的每条盯盘条件离现价多远 / 还有多久、
 * 各币最近一段里的等待行，只列事实）。单币轮只出那个币的。
 * 整盘轮另有 {@link #trajectory}（最近轨迹）、{@link #symbolsSummary}（各币自上次唤醒以来的开高低收）
 * 和 {@link #snapshot}（各币标记价与涨跌、美股参考）；单币轮另有 {@link #coinFacts}（这个币的走势和现价）
 * 和 {@link #accountOverview}（账户概况，别的币只给数字）。
 * 只读不写，取数和成文都在这里。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WakeObservation {

    /** 最近唤醒轨迹列几轮 */
    private static final int RECENT_DECISIONS = 5;
    /** 最近的唤醒行取这么多：轨迹从里面列，"上次唤醒"也从里面找 */
    private static final int RECENT_LOOKBACK = 30;
    /** 往回找结论一次取几行：上一次整盘轮写的结论块只看这几行；一个币最近写的那段按这么多行一次往回翻 */
    private static final int CONCLUSION_CANDIDATES = 5;
    /** 自己的开平仓列近多久的 */
    private static final long OWN_TRADES_MS = 24 * 3_600_000L;

    private final AiTraderDecisionMapper decisionMapper;
    /** stale 教材过滤的共用入口（与时间线/chat 同一套识别逻辑） */
    private final DecisionText decisionText;
    private final PromptCatalog prompts;
    /** 持仓与各币自上次完成决策以来的波动 */
    private final PositionPath positionPath;
    /** 美股期货与 VIX，进行情快照 */
    private final CrossAssetService crossAssets;
    /** 各币的标记价和资金费率 */
    private final BinanceRestClient binanceRestClient;

    /** 大盘参考：不在可交易币里也给一行 */
    static final String BENCHMARK = "BTCUSDT";
    /** 进开场白的美股参考：Yahoo 代码 → 词表里的名字 */
    private static final Map<String, String> EQUITY_NAMES = Map.of("NQ=F", "nq", "ES=F", "es", "^VIX", "vix");

    /**
     * 回注给下一轮看的一轮唤醒：决策行里只留提示词用得到的几列。
     * 被委托人标记忽略的交易，动作名在这里已经剔掉，行头的时刻/状态/权益原样——那是唤醒事实，不是教材。
     * symbol 是只处理一个币的轮处理的那个币，看整盘的一轮为 null。
     */
    record RecentWake(long wakeTime, String status, BigDecimal equity, String error, List<String> tools, String symbol) {
    }

    /** 上一次看整盘、写了结论块的那一轮：时刻、当时权益、正文（委托人标了不算数的段已经剔掉） */
    record BookConclusion(long wakeTime, BigDecimal equity, String reasoning) {
    }

    /** 第一段的观察包成文，和各币上次被看到的时刻（{@link #lastSeen}，各币摘要按它开窗） */
    record Pack(String text, Map<String, Long> lastSeen) {
    }

    /** 一个币最近一次写下的结论段：哪一轮写的、用哪门语言写的（等待行的标记按它认）、段身 */
    record Segment(long wakeTime, AgentLang lang, String body) {
    }

    /**
     * 最近 {@value #RECENT_LOOKBACK} 条交易行（例行/警报/手动/持仓事件/盯盘命中），最新在前。
     * 轨迹只列前 {@value #RECENT_DECISIONS} 条；"上次唤醒"取第一条不是跳过的，前面几条都跳过时要往后翻。
     * 整理记忆行不进来：它不是一轮唤醒。
     * 委托人标了不算数的那笔，动作名要剔，plans 是本局全部计划。
     */
    List<RecentWake> recentWakes(AiTrader trader, long wakeTime, List<AiTraderPlan> plans) {
        List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getWakeTime, AiTraderDecision::getStatus, AiTraderDecision::getEquity,
                        AiTraderDecision::getError, AiTraderDecision::getSymbol, AiTraderDecision::getActionsJson)
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .lt(AiTraderDecision::getWakeTime, wakeTime)
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT " + RECENT_LOOKBACK));
        List<RecentWake> out = new ArrayList<>(rows.size());
        for (AiTraderDecision d : rows) {
            out.add(new RecentWake(d.getWakeTime(), d.getStatus(), d.getEquity(), d.getError(),
                    decisionText.staleFilteredToolNames(d, plans), d.getSymbol()));
        }
        return out;
    }

    /**
     * 观察包：事件 + 账户 + 近 24 小时自己的开平仓 + 上一轮结论 + 承诺。排在头部事实之后、第一段的问题之前。
     * 单币轮只列那个币的持仓、挂单、计划、盯盘条件和它上一次写的结论；权益和合计风险照给。
     *
     * @param scope        这一轮管哪些币
     * @param ownTrades    账户块下面近 24 小时自己的开平仓（{@link #ownTrades}），没有就是空串
     * @param live         对完账还活着的计划
     * @param planEvents   这一轮该报的事件行（{@link UnreportedEvents#due}）拼起来，进"自上次唤醒以来"
     * @param book         上一次看整盘、写了结论块的那一轮（{@link #lastBookConclusion}）；单币轮或者还没有，为 null
     * @param segments     这一轮管的币各自最近一次写下的结论段（{@link #latestSegments}）
     * @param viewFacts    这一轮管的币各自的看法对账（TraderViews.facts），跟在那个币的结论段下面；没写过看法的币没有
     * @param firedQuietly 命中了还没哪轮告诉过它的盯盘条件，进"自上次唤醒以来"补报
     * @param armed        这一轮管的币还在盯的盯盘条件，进承诺块
     * @param marks        各币标记价，承诺块算"离价位多远"用；没有的币不带距离
     */
    Pack assemble(AiTrader trader, WakeScope scope, BigDecimal equity, List<FuturesPositionDTO> positions,
                  List<FuturesOrderResponse> pendingOrders, String ownTrades,
                  List<AiTraderPlan> live, String planEvents,
                  BookConclusion book, Map<String, Segment> segments, Map<String, String> viewFacts, long wakeTime,
                  AgentLang lang, List<AiTraderWatch> firedQuietly, List<AiTraderWatch> armed,
                  Map<String, BigDecimal> marks) {
        // 整盘轮全列（不在可交易币里的旧仓也列），单币轮只列那个币的
        Predicate<String> shown = scope.single() ? scope.symbol()::equals : s -> true;
        List<FuturesPositionDTO> shownPositions = positions.stream().filter(p -> shown.test(p.getSymbol())).toList();
        List<FuturesOrderResponse> shownOrders = pendingOrders.stream().filter(o -> shown.test(o.getSymbol())).toList();
        StringBuilder sb = new StringBuilder();
        sb.append(events(planEvents, firedQuietly, lang));
        // 这一轮管的币（整盘轮连大盘参考）和有持仓的币，各自上次被看到的时刻
        Set<String> watched = new LinkedHashSet<>(scope.single() ? List.of(scope.symbol()) : board(scope.tradable()));
        shownPositions.forEach(p -> watched.add(p.getSymbol()));
        Map<String, Long> lastSeen = lastSeen(trader, wakeTime, watched);
        Map<Long, CaseFileBuilder.MarketWindow> paths = new HashMap<>();
        for (FuturesPositionDTO p : shownPositions) {
            CaseFileBuilder.MarketWindow w = positionPath.build(p, lastSeen.get(p.getSymbol()), wakeTime);
            if (w != null) {
                paths.put(p.getId(), w);
            }
        }
        sb.append('\n').append(prompts.get(lang, "trader.wake.accountHeader")).append('\n')
                .append(WakeAccountState.accountStateJson(prompts, lang, shown, equity, positions, pendingOrders, live,
                        wakeTime, paths)).append('\n')
                .append(equityTrack(trader, equity, wakeTime, lang))
                .append(ownTrades);
        sb.append('\n').append(scope.single()
                ? coinConclusion(scope.symbol(), segments.get(scope.symbol()), viewFacts, lang)
                : lastConclusion(book, segments, viewFacts, scope.symbols(), lang));
        String commitments = commitments(trader, shownPositions, shownOrders, live,
                armed, segments, marks, wakeTime, lang);
        sb.append(commitments);
        return new Pack(sb.toString(), lastSeen);
    }

    /**
     * 账户块下面那一行权益轨迹：现在、24h 前、72h 前、本局最高和它的时刻。
     * 过去的权益取本局各次唤醒记在决策行上的；24h / 72h 前取那一刻或更早最近的一次，本局那时还没开始写占位；最高连现在一起比
     */
    String equityTrack(AiTrader trader, BigDecimal equity, long wakeTime, AgentLang lang) {
        List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getWakeTime, AiTraderDecision::getEquity)
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .isNotNull(AiTraderDecision::getEquity)
                .lt(AiTraderDecision::getWakeTime, wakeTime)
                .orderByAsc(AiTraderDecision::getWakeTime));
        BigDecimal peak = equity;
        long peakAt = wakeTime;
        for (AiTraderDecision d : rows) {
            if (d.getEquity().compareTo(peak) > 0) {
                peak = d.getEquity();
                peakAt = d.getWakeTime();
            }
        }
        return prompts.get(lang, "trader.wake.equityTrack", Map.of(
                "now", usdt(equity),
                "h24", equityAt(rows, wakeTime - 24 * 3_600_000L, lang),
                "h72", equityAt(rows, wakeTime - 72 * 3_600_000L, lang),
                "peak", usdt(peak),
                "peakTime", SGT.shortFormat(peakAt))) + "\n";
    }

    /** 那一刻或更早最近的一次唤醒记下的权益，带它的时刻；没有写占位。rows 按时刻升序 */
    private String equityAt(List<AiTraderDecision> rows, long at, AgentLang lang) {
        AiTraderDecision hit = null;
        for (AiTraderDecision d : rows) {
            if (d.getWakeTime() > at) {
                break;
            }
            hit = d;
        }
        return hit == null ? prompts.get(lang, "trader.wake.noData") : prompts.get(lang, "trader.wake.equityTrackAt", Map.of(
                "equity", usdt(hit.getEquity()), "time", SGT.shortFormat(hit.getWakeTime())));
    }

    private static String usdt(BigDecimal v) {
        return Decimals.plain(v.setScale(2, RoundingMode.HALF_UP));
    }

    /** 开平仓块里的一件事：哪个币、什么时刻、那一行 */
    private record OwnTrade(String symbol, long at, String line) {
    }

    /**
     * 账户块下面那一块：近 24 小时自己开的仓、平的仓，一件一行，按币分开、各自按时间排；那期间开的、现在还拿着的注明还持有。
     * 平仓带 sim 给的净盈亏（已扣手续费和资金费）。一件都没有返回空串。单币轮只列那个币的
     *
     * @param closed 本局已平仓位，委托人标了不算数的已经剔掉
     * @param open   现在的持仓
     * @param plans  本局全部计划：开仓那一行的止损、论点、失效条件从配上的那份取
     */
    String ownTrades(WakeScope scope, List<FuturesPositionDTO> closed, List<FuturesPositionDTO> open, List<AiTraderPlan> plans,
                     long wakeTime, AgentLang lang) {
        long from = wakeTime - OWN_TRADES_MS;
        Predicate<FuturesPositionDTO> shown = p -> !scope.single() || scope.symbol().equals(p.getSymbol());
        List<FuturesPositionDTO> shownClosed = closed.stream().filter(shown).toList();
        List<FuturesPositionDTO> shownOpen = open.stream().filter(shown).toList();
        Map<FuturesPositionDTO, AiTraderPlan> planOf = TradePairing.pairAll(
                Stream.concat(shownClosed.stream(), shownOpen.stream()).toList(), plans);
        List<OwnTrade> trades = new ArrayList<>();
        for (FuturesPositionDTO p : shownClosed) {
            if (DbTime.msOf(p.getCreatedAt()) >= from) {
                trades.add(opened(p, planOf.get(p), false, lang));
            }
            long closedAt = DbTime.msOf(p.getUpdatedAt());
            if (closedAt >= from) {
                trades.add(new OwnTrade(p.getSymbol(), closedAt, prompts.get(lang, "trader.wake.ownTrades.closed", Map.of(
                        "symbol", p.getSymbol(), "time", SGT.shortFormat(closedAt), "side", p.getSide(),
                        "manner", TradePairing.closeManner(prompts, p, lang),
                        "price", Decimals.plain(p.getClosedPrice()), "pnl", money(p.getClosedPnl())))));
            }
        }
        for (FuturesPositionDTO p : shownOpen) {
            if (DbTime.msOf(p.getCreatedAt()) >= from) {
                trades.add(opened(p, planOf.get(p), true, lang));
            }
        }
        if (trades.isEmpty()) {
            return "";
        }
        // 排序是稳的：同一时刻先开后平
        trades.sort(Comparator.comparing(OwnTrade::symbol).thenComparingLong(OwnTrade::at));
        return "\n" + prompts.get(lang, "trader.wake.ownTrades.header") + "\n"
                + trades.stream().map(OwnTrade::line).collect(Collectors.joining("\n")) + "\n";
    }

    /** 开仓那一行：时刻、方向、开仓均价；配上了计划的带计划里的止损、论点、失效条件（加过仓的是加仓时写的；计划落库失败的仓没有） */
    private OwnTrade opened(FuturesPositionDTO p, AiTraderPlan plan, boolean holding, AgentLang lang) {
        long at = DbTime.msOf(p.getCreatedAt());
        return new OwnTrade(p.getSymbol(), at, prompts.get(lang, "trader.wake.ownTrades.opened", Map.of(
                "symbol", p.getSymbol(), "time", SGT.shortFormat(at), "side", p.getSide(),
                "entry", Decimals.plain(p.getEntryPrice()),
                "plan", plan == null ? "" : prompts.get(lang, "trader.wake.ownTrades.plan", Map.of(
                        "stop", Decimals.plain(plan.getStopLossPrice()), "playType", plan.getPlayType(),
                        "invalidation", plan.getInvalidationCondition())),
                "holding", holding ? prompts.get(lang, "trader.wake.ownTrades.holding") : "")));
    }

    /** 可交易币按币码排好；大盘参考不在里面的排在最前 */
    static List<String> board(Collection<String> tradable) {
        List<String> out = new ArrayList<>();
        if (!tradable.contains(BENCHMARK)) {
            out.add(BENCHMARK);
        }
        out.addAll(tradable.stream().sorted().toList());
        return out;
    }

    /** 各币的 premiumIndex 回包（标记价 + 资金费率），一币拉一次；单币拉取失败就没有它，不挡唤醒 */
    Map<String, JsonNode> quotes(Collection<String> symbols) {
        Map<String, JsonNode> out = new HashMap<>();
        for (String sym : symbols) {
            try {
                JsonNode p = MAPPER.readTree(binanceRestClient.getPremiumIndex(sym));
                if (p.path("markPrice").asDecimal(null) != null) {
                    out.put(sym, p);
                }
            } catch (Exception e) {
                log.debug("[Trader] 行情快照拉取失败 {} msg={}", sym, e.getMessage());
            }
        }
        return out;
    }

    /** 不可交易的那一行后面的标注；可交易的币不带 */
    private String referenceTag(String symbol, Collection<String> tradable, AgentLang lang) {
        return tradable.contains(symbol) ? "" : prompts.get(lang, "trader.wake.referenceTag");
    }

    /**
     * 行情快照：各币标记价、1h / 4h / 24h 涨跌、资金费率，大盘参考不可交易也带一行；
     * 后面跟美股参考（纳指期货、标普期货、VIX 的现价与相对昨收的涨跌，取不到整块不带）。
     *
     * @param quotes 各币的 premiumIndex 回包，没拉到的币没有它那行
     */
    String snapshot(Map<String, JsonNode> quotes, Collection<String> tradable, long now, AgentLang lang) {
        StringBuilder sb = new StringBuilder();
        for (String symbol : board(tradable)) {
            JsonNode q = quotes.get(symbol);
            if (q == null) {
                continue;
            }
            sb.append(prompts.get(lang, "trader.wake.snapshotRow", Map.of(
                    "symbol", symbol,
                    "price", Decimals.plain(q.path("markPrice").asDecimal(null)),
                    "changes", changesText(symbol, now, lang),
                    "funding", q.path("lastFundingRate").asString(null),
                    "tag", referenceTag(symbol, tradable, lang)))).append('\n');
        }
        List<CrossAssetService.Quote> equities = crossAssets.snapshot().stream()
                .filter(e -> EQUITY_NAMES.containsKey(e.symbol())).toList();
        if (!equities.isEmpty()) {
            sb.append(prompts.get(lang, "trader.wake.equitiesHeader")).append('\n');
            for (CrossAssetService.Quote e : equities) {
                sb.append(prompts.get(lang, "trader.wake.equityRow", Map.of(
                        "name", prompts.get(lang, "trader.wake.equity." + EQUITY_NAMES.get(e.symbol())),
                        "price", Decimals.plain(e.price()),
                        "change", signed(e.changePct1d()),
                        "time", SGT.format(e.timeMs())))).append('\n');
            }
        }
        return sb.toString();
    }

    private static String signed(BigDecimal v) {
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }

    /**
     * 各币摘要：这几个币各自从上次被看到起的开高低收（代码按已收盘 5m 算）；一个币都算不出返回空串
     *
     * @param rows     列哪几个币，按这个顺序
     * @param tradable 可交易币，不在里面的那一行标成大盘参考
     * @param lastSeen 各币上次被看到的时刻（{@link #lastSeen}），每个币的窗口从它自己的那个时刻起
     */
    String symbolsSummary(AiTrader trader, List<String> rows, Collection<String> tradable, Map<String, Long> lastSeen,
                          long wakeTime, AgentLang lang) {
        long intervalMs = WakeIntervals.MS.get(trader.getIntervalCode());
        StringBuilder sb = new StringBuilder();
        for (String symbol : rows) {
            CaseFileBuilder.MarketWindow w = positionPath.symbol(symbol, lastSeen.get(symbol), wakeTime, intervalMs);
            if (w == null) {
                continue;
            }
            sb.append(prompts.get(lang, "trader.wake.symbolsRow", Map.ofEntries(
                    Map.entry("tag", referenceTag(symbol, tradable, lang)),
                    Map.entry("symbol", symbol),
                    Map.entry("from", SGT.shortFormat(w.from())),
                    Map.entry("to", SGT.shortFormat(w.to())),
                    Map.entry("open", Decimals.plain(w.open())),
                    Map.entry("high", Decimals.plain(w.high())),
                    Map.entry("highAt", SGT.shortFormat(w.highAt())),
                    Map.entry("low", Decimals.plain(w.low())),
                    Map.entry("lowAt", SGT.shortFormat(w.lowAt())),
                    Map.entry("close", Decimals.plain(w.close())),
                    Map.entry("changePct", w.changePct().toPlainString())))).append('\n');
        }
        return sb.isEmpty() ? "" : "\n" + prompts.get(lang, "trader.wake.symbolsHeader") + "\n" + sb;
    }

    /** 单币轮：这个币从上次被看到起的开高低收，和它现在的标记价、涨跌、资金费率；都没有返回空串 */
    String coinFacts(AiTrader trader, String symbol, Map<String, Long> lastSeen, long wakeTime, Map<String, JsonNode> quotes,
                     long now, AgentLang lang) {
        StringBuilder sb = new StringBuilder(symbolsSummary(trader, List.of(symbol), Set.of(symbol), lastSeen, wakeTime, lang));
        JsonNode q = quotes.get(symbol);
        if (q != null) {
            sb.append(sb.isEmpty() ? "\n" : "").append(quoteLine(symbol, q, now, lang)).append('\n');
        }
        return sb.toString();
    }

    /** 单币轮交易决策段重拉的行情：这个币一行，这个币不是大盘参考时另附大盘参考一行；没拉到的那一行不带 */
    String coinQuotes(String symbol, Map<String, JsonNode> quotes, long now, AgentLang lang) {
        StringBuilder sb = new StringBuilder();
        if (quotes.containsKey(symbol)) {
            sb.append(quoteLine(symbol, quotes.get(symbol), now, lang)).append('\n');
        }
        if (!BENCHMARK.equals(symbol) && quotes.containsKey(BENCHMARK)) {
            sb.append(benchmarkLine(quotes.get(BENCHMARK), now, lang)).append('\n');
        }
        return sb.toString();
    }

    private String quoteLine(String symbol, JsonNode q, long now, AgentLang lang) {
        return prompts.get(lang, "trader.wake.single.quote", Map.of(
                "symbol", symbol,
                "price", Decimals.plain(q.path("markPrice").asDecimal(null)),
                "changes", changesText(symbol, now, lang),
                "funding", q.path("lastFundingRate").asString("")));
    }

    private String benchmarkLine(JsonNode q, long now, AgentLang lang) {
        return prompts.get(lang, "trader.wake.single.benchmark", Map.of(
                "price", Decimals.plain(q.path("markPrice").asDecimal(null)),
                "changes", changesText(BENCHMARK, now, lang)));
    }

    /**
     * 单币轮的账户概况：权益、可用保证金、合计止损风险，别的币的持仓和开仓挂单各一行（只给数字），
     * 最后一行大盘参考——这个币本身就是大盘参考时不给
     */
    String accountOverview(String symbol, BigDecimal equity, BigDecimal available, List<FuturesPositionDTO> positions,
                           List<FuturesOrderResponse> pendingOrders, Map<String, JsonNode> quotes, long now, AgentLang lang) {
        StringBuilder sb = new StringBuilder("\n").append(prompts.get(lang, "trader.wake.single.accountHeader")).append('\n');
        sb.append(prompts.get(lang, "trader.wake.single.accountLine", Map.of(
                "equity", equity.setScale(2, RoundingMode.HALF_UP),
                "available", available == null ? "?" : available.setScale(2, RoundingMode.HALF_UP),
                "lossAtStops", StopOrders.pctOfEquity(positions.stream().map(StopOrders::lossAtStops)
                        .reduce(BigDecimal.ZERO, BigDecimal::add), equity)))).append('\n');
        boolean others = false;
        for (FuturesPositionDTO p : positions) {
            if (symbol.equals(p.getSymbol())) {
                continue;
            }
            others = true;
            sb.append(prompts.get(lang, "trader.wake.single.otherPosition", Map.of(
                    "symbol", p.getSymbol(), "side", p.getSide(),
                    "quantity", Decimals.plain(p.getQuantity()), "entry", Decimals.plain(p.getEntryPrice()),
                    "leverage", p.getLeverage(), "pnl", money(p.getUnrealizedPnl()),
                    "lossAtStop", StopOrders.pctOfEquity(StopOrders.lossAtStops(p), equity)))).append('\n');
        }
        for (FuturesOrderResponse o : pendingOrders) {
            if (symbol.equals(o.getSymbol()) || o.getOrderSide() == null || !o.getOrderSide().startsWith("OPEN_")) {
                continue;
            }
            others = true;
            sb.append(prompts.get(lang, "trader.wake.single.otherOrder", Map.of(
                    "symbol", o.getSymbol(), "side", o.getOrderSide().substring("OPEN_".length()),
                    "limit", Decimals.plain(o.getLimitPrice()), "quantity", Decimals.plain(o.getQuantity()),
                    "lossAtStop", StopOrders.pctOfEquity(StopOrders.lossAtStops(o), equity)))).append('\n');
        }
        if (!others) {
            sb.append(prompts.get(lang, "trader.wake.single.otherNone")).append('\n');
        }
        if (!BENCHMARK.equals(symbol) && quotes.containsKey(BENCHMARK)) {
            sb.append(benchmarkLine(quotes.get(BENCHMARK), now, lang)).append('\n');
        }
        return sb.toString();
    }

    /** 整盘轮开场白里的一句：此刻另有单币轮在处理哪几个币。单币轮、或者没有别的轮在跑，返回空串 */
    String busyElsewhere(WakeScope scope, Set<String> symbols, AgentLang lang) {
        return scope.single() || symbols.isEmpty() ? ""
                : "\n" + prompts.get(lang, "trader.wake.busyElsewhere",
                        Map.of("symbols", String.join(", ", symbols.stream().sorted().toList()))) + "\n";
    }

    /** 一个币最近 1h / 4h / 24h 的涨跌写成一格一格，缺 K 线的那格写占位 */
    private String changesText(String symbol, long now, AgentLang lang) {
        return positionPath.changes(symbol, now).stream()
                .map(c -> c == null ? prompts.get(lang, "trader.wake.noData") : signed(c) + "%")
                .collect(Collectors.joining(" / "));
    }

    /**
     * 这几个币各自上次被看到的时刻：本局最近一条成功的、管着它的唤醒行（整理记忆行不算）——看整盘的一轮，或只处理它的那一轮。
     * 只处理别的币的那几轮不算：那几轮没看它。一条都没有的币不在结果里
     */
    Map<String, Long> lastSeen(AiTrader trader, long wakeTime, Collection<String> symbols) {
        Map<String, Long> out = new HashMap<>();
        for (String symbol : symbols) {
            List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                    .eq(AiTraderDecision::getTraderId, trader.getId())
                    .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                    .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                    .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                    .and(w -> w.isNull(AiTraderDecision::getSymbol).or().eq(AiTraderDecision::getSymbol, symbol))
                    .lt(AiTraderDecision::getWakeTime, wakeTime)
                    .orderByDesc(AiTraderDecision::getWakeTime)
                    .last("LIMIT 1"));
            if (!rows.isEmpty()) {
                out.put(symbol, rows.getFirst().getWakeTime());
            }
        }
        return out;
    }

    /** 自上次唤醒以来：命中了但没叫醒它的盯盘条件，再是对账事件行。都没有返回空串 */
    private String events(String planEvents, List<AiTraderWatch> firedQuietly, AgentLang lang) {
        if (planEvents.isEmpty() && firedQuietly.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n").append(prompts.get(lang, "trader.wake.eventsHeader")).append('\n');
        for (AiTraderWatch w : firedQuietly) {
            sb.append(prompts.get(lang, "trader.wake.eventWatchFired", Map.of(
                    "time", SGT.format(w.getFiredAt()),
                    "detail", WatchText.detail(w, w.getFiredPrice(), prompts, lang) + WatchText.falsifyTag(w, prompts, lang),
                    "note", WatchText.note(w, prompts, lang)))).append('\n');
        }
        return sb.append(planEvents).toString();
    }

    /**
     * 对账事件逐条成文，一条一行（了结说结局、成交说成交、挂单没了说没了），同一计划内先结局后成交；每行带着它归哪个币
     */
    List<UnreportedEvents.Line> planEvents(List<TraderPlanStore.Event> events, AgentLang lang) {
        List<UnreportedEvents.Line> out = new ArrayList<>();
        for (TraderPlanStore.Event e : events) {
            AiTraderPlan p = e.plan();
            out.add(new UnreportedEvents.Line(p.getSymbol(), switch (e) {
                case TraderPlanStore.Closed c -> closedEvent(p, c.position(), lang);
                case TraderPlanStore.Filled f -> prompts.get(lang, "trader.wake.eventFilled",
                        Map.of("symbol", p.getSymbol(), "side", p.getSide()));
                case TraderPlanStore.EntryFilled f -> entryEvent(p, f.entry(), f.counts(), true, lang);
                case TraderPlanStore.EntryCancelled c -> entryEvent(p, c.entry(), c.counts(), false, lang);
                case TraderPlanStore.Cancelled c -> prompts.get(lang, "trader.wake.eventCancelled",
                        Map.of("symbol", p.getSymbol(), "side", p.getSide()));
            } + '\n'));
        }
        return out;
    }

    /** 分档计划里一档成交或被撤的一句：哪一档、成交价或撤单原因，这份计划共几档、成交几档、还挂几档 */
    private String entryEvent(AiTraderPlan plan, PlanEntry entry,
                              TraderPlanStore.EntryCounts counts, boolean filled, AgentLang lang) {
        BigDecimal price = entry.getLimitPrice() == null ? entry.getFilledPrice() : entry.getLimitPrice();
        return prompts.get(lang, filled ? "trader.wake.eventEntryFilled" : "trader.wake.eventEntryCancelled",
                Map.of("symbol", plan.getSymbol(), "side", plan.getSide(),
                        "price", Decimals.plain(price),
                        "qty", Decimals.plain(entry.getQuantity()),
                        "detail", filled ? Decimals.plain(entry.getFilledPrice()) : String.valueOf(entry.getReason()),
                        "total", counts.total(), "filled", counts.filled(), "pending", counts.pending()));
    }

    /** 一条平仓事件：了结方式/成交价/盈亏 + 当时的论点与失效条件 */
    private String closedEvent(AiTraderPlan p, FuturesPositionDTO pos, AgentLang lang) {
        return prompts.get(lang, "trader.wake.eventClosed", Map.of(
                "symbol", p.getSymbol(), "side", p.getSide(),
                "manner", TradePairing.closeManner(prompts, pos, lang),
                "price", String.valueOf(pos.getClosedPrice()),
                "pnl", money(pos.getClosedPnl()),
                "playType", String.valueOf(p.getPlayType()),
                "invalidation", p.getInvalidationCondition()));
    }

    /** sim 的 closedPnl 可以为空，Map.of 不收 null */
    private static String money(BigDecimal v) {
        return v == null ? "?" : v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 上一次看整盘、写了结论块的那一轮：本局最近几条成功的整盘轮里，第一条写了结论块的；正文已剔掉委托人标了不算数的段。没有给 null。
     * 总评和委托人留言的对账行只有整盘轮写，单币轮只写自己那个币的段，不在这里找
     *
     * @param plans 本局全部计划，剔不算数的段用
     */
    BookConclusion lastBookConclusion(AiTrader trader, long wakeTime, List<AiTraderPlan> plans) {
        List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, trader.getId())
                .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                .isNull(AiTraderDecision::getSymbol)
                .lt(AiTraderDecision::getWakeTime, wakeTime)
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT " + CONCLUSION_CANDIDATES));
        for (AiTraderDecision d : rows) {
            String reasoning = decisionText.staleFiltered(d, plans);
            if (decisionText.conclusionBlock(reasoning) != null) {
                return new BookConclusion(d.getWakeTime(), d.getEquity(), reasoning);
            }
        }
        return null;
    }

    /**
     * 这几个币各自最近一次写下的结论段，按币码排好。本局没写过的币不在结果里
     *
     * @param plans 本局全部计划，剔委托人标了不算数的段用
     */
    Map<String, Segment> latestSegments(AiTrader trader, long wakeTime, Collection<String> symbols, List<AiTraderPlan> plans) {
        Map<String, Segment> out = new LinkedHashMap<>();
        for (String symbol : symbols.stream().sorted().toList()) {
            Segment segment = latestSegment(trader, wakeTime, symbol, plans);
            if (segment != null) {
                out.put(symbol, segment);
            }
        }
        return out;
    }

    /**
     * 一个币最近一次写下的结论段：正文里结论标记后面带它段头的行按写完的先后往回翻，一次翻几行，取最先切得出这个币那段的。
     * 只写了「无变化」的、段头没独占一行的、那段被委托人标了不算数的行切不出段，接着往前翻；翻完都没有给 null。
     * 只认结论标记后面的段头：每一轮第一段的看法块里每个币也有一行同样的段头，排在结论标记前面，光看段头几乎每一轮都中
     */
    private Segment latestSegment(AiTrader trader, long wakeTime, String symbol, List<AiTraderPlan> plans) {
        AgentLang[] langs = AgentLang.values();
        for (int offset = 0; ; offset += CONCLUSION_CANDIDATES) {
            List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                    .eq(AiTraderDecision::getTraderId, trader.getId())
                    .eq(AiTraderDecision::getRoundNo, trader.getRoundNo())
                    .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                    .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                    .lt(AiTraderDecision::getWakeTime, wakeTime)
                    // 决策行按写入时的语言落库，两门语言的结论标记都认
                    .and(w -> {
                        for (int i = 0; i < langs.length; i++) {
                            (i == 0 ? w : w.or()).like(AiTraderDecision::getReasoning,
                                    prompts.get(langs[i], "trader.mark.conclusion") + "%[" + symbol + "]");
                        }
                    })
                    // 决策行在一轮结束时落库：两轮都写了这个币的，后写完的那段算数
                    .orderByDesc(AiTraderDecision::getId)
                    .last("LIMIT " + CONCLUSION_CANDIDATES + " OFFSET " + offset));
            for (AiTraderDecision d : rows) {
                Segment segment = segmentOf(d, symbol, plans);
                if (segment != null) {
                    return segment;
                }
            }
            if (rows.size() < CONCLUSION_CANDIDATES) {
                return null;
            }
        }
    }

    /** 这一行决策的结论块里这个币的那一段；没写结论块、没有这个币的段、或者那段被委托人标了不算数，给 null */
    private Segment segmentOf(AiTraderDecision d, String symbol, List<AiTraderPlan> plans) {
        String reasoning = decisionText.staleFiltered(d, plans);
        if (reasoning == null || reasoning.isBlank()) {
            return null;
        }
        DecisionText.Conclusion c = decisionText.locateConclusion(reasoning, AgentLang.ZH);
        if (c == null) {
            return null;
        }
        for (DecisionText.ConclusionSegment s : decisionText.splitSegments(c.body(reasoning))) {
            if (symbol.equals(s.symbol())) {
                return new Segment(d.getWakeTime(), c.lang(), s.body().strip());
            }
        }
        return null;
    }

    /** 单币轮的上一轮结论：只有这个币最近一次写下的那一段，下面跟它的看法对账；本局没写过就点名 */
    private String coinConclusion(String symbol, Segment segment, Map<String, String> viewFacts, AgentLang lang) {
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.wake.single.lastConclusionHeader",
                Map.of("symbol", symbol))).append('\n');
        if (segment == null) {
            sb.append(prompts.get(lang, "trader.wake.lastSegmentNone", Map.of("symbol", symbol))).append('\n');
        } else {
            sb.append(prompts.get(lang, "trader.wake.lastSegment", Map.of(
                            "symbol", symbol, "time", SGT.shortFormat(segment.wakeTime()))))
                    .append('\n').append(segment.body()).append('\n');
        }
        return sb.append(viewFacts.getOrDefault(symbol, "")).toString();
    }

    /**
     * 上一轮结论：上一次看整盘那一轮的引子（总评、委托人留言的对账行），带它的时刻和当时权益；再是每个币最近一次写下的那段，段头带写下它的时刻，
     * 下面跟它的看法对账。引子只有整盘轮写。本轮没写的币沿用旧段，所以各段的时刻可以不同；翻不到段的币点名；引子和段都没有就说没有
     *
     * @param book 上一次看整盘、写了结论块的那一轮，没有为 null
     */
    private String lastConclusion(BookConclusion book, Map<String, Segment> segments, Map<String, String> viewFacts,
                                  Collection<String> symbols, AgentLang lang) {
        if (book == null && segments.isEmpty()) {
            return prompts.get(lang, "trader.wake.lastConclusionNone") + "\n";
        }
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.wake.lastConclusionHeader")).append('\n');
        if (book != null) {
            DecisionText.Conclusion c = decisionText.locateConclusion(book.reasoning(), lang);
            String intro = DecisionText.intro(c.body(book.reasoning()));
            if (!intro.isEmpty()) {
                sb.append(prompts.get(lang, "trader.wake.lastBookIntro", Map.of(
                        "time", SGT.shortFormat(book.wakeTime()),
                        "equity", book.equity().setScale(0, RoundingMode.HALF_UP)))).append('\n')
                        .append(intro).append('\n');
            }
        }
        segments.forEach((symbol, s) -> sb.append(prompts.get(lang, "trader.wake.lastSegment", Map.of(
                "symbol", symbol, "time", SGT.shortFormat(s.wakeTime()))))
                .append('\n').append(s.body()).append('\n').append(viewFacts.getOrDefault(symbol, "")));
        symbols.stream().sorted().filter(s -> !segments.containsKey(s)).forEach(s ->
                sb.append(prompts.get(lang, "trader.wake.lastSegmentNone", Map.of("symbol", s))).append('\n')
                        .append(viewFacts.getOrDefault(s, "")));
        return sb.toString();
    }

    // ==================== 承诺块 ====================

    /**
     * 承诺块：持仓与挂单各一行（失效条件 + 刚收盘那根心跳周期的开高低收）、在盯的每条条件一行（离现价多远 / 还有多久，带预案的跟上命中后平台会做什么）、
     * 每个币最近一段结论里的等待行一行（那个币一条条件都没布就说一句）。只列事实，判断留给模型。一条都没有返回空串
     */
    private String commitments(AiTrader trader, List<FuturesPositionDTO> positions,
                               List<FuturesOrderResponse> pendingOrders, List<AiTraderPlan> live, List<AiTraderWatch> armed,
                               Map<String, Segment> segments, Map<String, BigDecimal> marks, long wakeTime, AgentLang lang) {
        long intervalMs = WakeIntervals.MS.get(trader.getIntervalCode());
        Map<String, AiTraderPlan> planByKey = new HashMap<>();
        live.forEach(p -> planByKey.put(TraderPlanStore.key(p.getSymbol(), p.getSide()), p));
        Map<String, String> lastBars = new HashMap<>();
        List<String> lines = new ArrayList<>();
        for (FuturesPositionDTO p : positions) {
            AiTraderPlan plan = planByKey.get(TraderPlanStore.key(p.getSymbol(), p.getSide()));
            lines.add(prompts.get(lang, "trader.wake.commitPosition", Map.of(
                    "symbol", p.getSymbol(), "side", p.getSide(),
                    "invalidation", invalidation(plan),
                    "bar", lastBars.computeIfAbsent(p.getSymbol(), s -> lastBar(s, trader.getIntervalCode(), intervalMs, wakeTime, lang)))));
        }
        for (FuturesOrderResponse o : pendingOrders) {
            String side = o.getOrderSide();
            // 开仓挂单才是承诺（带计划的入场条件）；平仓挂单只在账户块里
            if (side == null || !side.startsWith("OPEN_")) {
                continue;
            }
            AiTraderPlan plan = planByKey.get(TraderPlanStore.key(o.getSymbol(), side.substring("OPEN_".length())));
            lines.add(prompts.get(lang, "trader.wake.commitOrder", Map.of(
                    "symbol", o.getSymbol(), "side", side,
                    "limit", Decimals.plain(o.getLimitPrice()),
                    "pendingFor", WakeAccountState.humanizeHeld(prompts, lang, wakeTime - DbTime.msOf(o.getCreatedAt())),
                    "invalidation", invalidation(plan),
                    "distance", distance(o.getLimitPrice(), marks.get(o.getSymbol()), lang))));
        }
        for (AiTraderWatch w : armed) {
            String tags = WatchText.forTag(w, prompts, lang) + WatchText.falsifyTag(w, prompts, lang);
            if (AiTraderWatch.AT_TIME.equals(w.getKind())) {
                lines.add(prompts.get(lang, "trader.wake.commitWatchTime", Map.of(
                        "symbol", w.getSymbol(), "at", SGT.format(w.getAtTime()), "note", w.getNote(),
                        "forTag", tags,
                        "minutes", Math.max(0, (w.getAtTime() - wakeTime + 59_999) / 60_000)))
                        + WatchText.action(w, prompts, lang));
            } else {
                lines.add(prompts.get(lang, "trader.wake.commitWatchPrice", Map.of(
                        "symbol", w.getSymbol(), "condition", WatchText.armed(w, prompts, lang), "note", w.getNote(),
                        "forTag", tags,
                        "distance", distance(w.getLevel(), marks.get(w.getSymbol()), lang)))
                        + WatchText.action(w, prompts, lang));
            }
        }
        // 一个币有没有布条件，看的是为它布的
        Set<String> armedSymbols = armed.stream().map(AiTraderWatch::getForSymbol).collect(Collectors.toSet());
        waitLines(segments).forEach((symbol, wait) ->
                lines.add(prompts.get(lang, "trader.wake.commitWait", Map.of("symbol", symbol, "wait", wait))
                        + (armedSymbols.contains(symbol) ? "" : prompts.get(lang, "trader.wake.commitWaitUnarmed"))));
        if (lines.isEmpty()) {
            return "";
        }
        return "\n" + prompts.get(lang, "trader.wake.commitHeader") + "\n" + String.join("\n", lines) + "\n";
    }

    private static String invalidation(AiTraderPlan plan) {
        return plan == null || plan.getInvalidationCondition() == null ? "?" : plan.getInvalidationCondition();
    }

    /** 刚收盘那根心跳周期的开高低收，接在持仓行后面；本地没有那段 5m 就不带 */
    private String lastBar(String symbol, String interval, long intervalMs, long wakeTime, AgentLang lang) {
        CaseFileBuilder.MarketWindow w = positionPath.lastClosedBar(symbol, wakeTime, intervalMs);
        return w == null ? "" : prompts.get(lang, "trader.wake.commitBar", Map.of(
                "interval", interval,
                "open", Decimals.plain(w.open()), "high", Decimals.plain(w.high()),
                "low", Decimals.plain(w.low()), "close", Decimals.plain(w.close())));
    }

    /** "现价 X，在价位上方 / 下方 Y%"，接在挂单行、价格类条件行后面；没有现价就不带 */
    private String distance(BigDecimal level, BigDecimal mark, AgentLang lang) {
        if (level == null || mark == null || level.signum() <= 0) {
            return "";
        }
        BigDecimal pct = mark.subtract(level).multiply(BigDecimal.valueOf(100)).divide(level, 2, RoundingMode.HALF_UP);
        return prompts.get(lang, pct.signum() < 0 ? "trader.wake.commitBelow" : "trader.wake.commitAbove", Map.of(
                "mark", Decimals.plain(mark), "level", Decimals.plain(level), "pct", pct.abs().toPlainString()));
    }

    /**
     * 每个币最近一段结论里的"等待"行（写了"无"的不算）：按那段自己那门语言的标记认。
     * 一行等待都没写返回空表；顺序照币码
     */
    private Map<String, String> waitLines(Map<String, Segment> segments) {
        Map<String, String> out = new LinkedHashMap<>();
        segments.forEach((symbol, s) -> {
            // 长的排前面：等待条件 / Waiting for 要先于 等待 / Waiting 认
            Matcher m = Pattern.compile("(?m)^\\s*(?:" + Pattern.quote(prompts.get(s.lang(), "trader.mark.waitLong"))
                    + "|" + Pattern.quote(prompts.get(s.lang(), "trader.mark.wait")) + ")\\s*[:：]\\s*(.+?)\\s*$").matcher(s.body());
            if (m.find() && !m.group(1).replaceAll("[。.\\s]+$", "")
                    .equalsIgnoreCase(prompts.get(s.lang(), "trader.mark.waitNone"))) {
                out.put(symbol, m.group(1));
            }
        });
        return out;
    }

    /**
     * 整盘轮的【最近唤醒轨迹】，一行一轮：时刻 [状态] 只处理哪个币（单币轮才有） 权益，OK 行列工具名，非 OK 行列原因；
     * SKIPPED 行没权益、OK 行多半没 error。本局还没有唤醒返回空串
     */
    String trajectory(List<RecentWake> recent, AgentLang lang) {
        if (recent.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder("\n").append(prompts.get(lang, "trader.wake.trajectoryHeader")).append('\n');
        for (RecentWake w : recent.subList(0, Math.min(RECENT_DECISIONS, recent.size()))) {
            sb.append("- ").append(SGT.shortFormat(w.wakeTime()))
                    .append(" [").append(w.status()).append(']');
            if (w.symbol() != null) {
                sb.append(' ').append(prompts.get(lang, "trader.wake.trajectorySingle", Map.of("symbol", w.symbol())));
            }
            if (w.equity() != null) {
                sb.append(' ').append(prompts.get(lang, "trader.label.equity",
                        Map.of("value", w.equity().setScale(0, RoundingMode.HALF_UP))));
            }
            if (w.error() != null && !w.error().isBlank()) {
                sb.append(' ').append(w.error());
            }
            if (!w.tools().isEmpty()) {
                sb.append(' ').append(prompts.get(lang, "trader.wake.trajectoryTools", Map.of("tools", countNames(w.tools()))));
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** klines, kline_structure×2 这种写法 */
    private static String countNames(List<String> names) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        names.forEach(n -> counts.merge(n, 1, Integer::sum));
        return counts.entrySet().stream()
                .map(e -> e.getValue() == 1 ? e.getKey() : e.getKey() + "×" + e.getValue())
                .collect(Collectors.joining(", "));
    }
}
