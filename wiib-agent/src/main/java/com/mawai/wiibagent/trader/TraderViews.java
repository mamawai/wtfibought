package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.trader.wakeup.WatchText;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * trader 写下的看法：存取和对账（纯代码）。决策行落库后，结论块各币段的看法行各记一行（{@link #record}）。
 * 对账在读的时候算，每个例行轮每个币算一个点（{@link #points}）：那一轮结束时这个币在用的看法，这一轮没重写就沿用之前最近写的那条。
 * 按 5m 收盘价对，口径同尺子：那一刻所在那根 5m 的收盘是基准，开盘晚它整 4h / 24h 的那根 5m 收盘比基准高算涨、低算跌、
 * 一样算没动；看涨对的是涨、看跌对的是跌，不确定不算对错。行情类型按那一根前后各 12 小时的 1h 路径效率，在同一批点里三等分（事后口径）。
 * 三处读：唤醒时【上一轮结论】每个币段下面的对账事实（{@link #facts}）、主人页（{@link #summary}）、统一复盘素材（{@link #reviewBlock}）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraderViews {

    private static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    private static final long HOUR_MS = 3_600_000L;
    /** 唤醒回注数近多久写的预判 */
    static final long RECENT_MS = 72 * HOUR_MS;
    /** 行情类型看写下那根前后各多久 */
    private static final long REGIME_HALF_MS = 12 * HOUR_MS;
    private static final List<Integer> HOURS = List.of(4, 24);
    private static final List<String> DIRS = List.of(AiTraderView.UP, AiTraderView.DOWN, AiTraderView.UNSURE);
    /** 一轮最长跑这么久：按结束时刻找例行轮时，唤醒时刻往前多取这一段 */
    private static final long ROUND_MAX_MS = 15 * 60_000L;

    private final AiTraderViewMapper mapper;
    /** 只为数例行轮：每个例行轮算一个点 */
    private final AiTraderDecisionMapper decisionMapper;
    private final DecisionText decisionText;
    private final KlineHistoryStore historyStore;
    private final TraderWatchStore watchStore;
    private final PromptCatalog prompts;

    /** 一条看法对完账：4h、24h 后那根 5m 收盘比基准高 1、低 −1、一样 0，还没到或缺 K 线为 null；efficiency 是写下那根前后各 12 小时的 1h 路径效率 */
    record Checked(AiTraderView view, Integer move4h, Integer move24h, BigDecimal efficiency) {
        Integer move(int hours) {
            return hours == 4 ? move4h : move24h;
        }

        String dir(int hours) {
            return hours == 4 ? view.getDir4h() : view.getDir24h();
        }

        /** 这条预判到期了：看涨、看跌才有对错，那根 K 线也到了 */
        boolean due(int hours) {
            return (AiTraderView.UP.equals(dir(hours)) || AiTraderView.DOWN.equals(dir(hours))) && move(hours) != null;
        }

        boolean hit(int hours) {
            return due(hours) && (AiTraderView.UP.equals(dir(hours)) ? move(hours) > 0 : move(hours) < 0);
        }
    }

    /** 主人页的看法对账：views 是这段时间的点数（每个例行轮每个币一个）；horizons 是 4h、24h 两段；longest 是 4h 看法同一个方向连着最久的一段，没有为 null */
    public record Summary(int views, List<Horizon> horizons, Regime regime, Streak longest) {
    }

    /**
     * 一个时长上的方向预判：看涨、看跌、不确定各几个点；看涨看跌里已到期的 due 次、对的 hits 次。
     * basePct 是同样多空比例随便选的期望，skillPct = hitPct − basePct（百分点），sePct = √(0.25/due)；due 是 0 时这几项为 null
     */
    public record Horizon(int hours, int up, int down, int unsure, int due, int hits, BigDecimal hitPct, BigDecimal basePct,
                          BigDecimal skillPct, BigDecimal sePct) {
    }

    /**
     * 行情类型：单边、震荡、说不准各写了几次。算得出路径效率的看法按它在这批里三等分（从最来回到最单边），
     * 写单边的算得出的 trendingDue 次里落在最单边那一份的 trendingHits 次，写震荡的同理落在最震荡那一份；
     * choppyTo 是最震荡那一份路径效率的上限，trendingFrom 是最单边那一份的下限，那一份是空的为 null
     */
    public record Regime(int trending, int ranging, int unsure, int trendingDue, int trendingHits, int rangingDue,
                         int rangingHits, BigDecimal choppyTo, BigDecimal trendingFrom) {
    }

    /** 一个币上 4h 看法连着同一个方向的一段：从第一个到最后一个的时刻、几个 */
    public record Streak(String symbol, String dir, long from, long to, int count) {
    }

    // ==================== 记 ====================

    /** 决策行落库后：结论块里每个币段的看法行各记一行，写下时刻是 writtenAt；没写结论块、段里没有看法行的不记 */
    public void record(AiTrader trader, AiTraderDecision d, long writtenAt) {
        String block = decisionText.conclusionBlock(d.getReasoning());
        if (block == null) {
            return;
        }
        for (DecisionText.ConclusionSegment s : decisionText.splitSegments(block)) {
            DecisionText.View v = decisionText.view(s.body());
            if (v == null) {
                continue;
            }
            AiTraderView row = new AiTraderView();
            row.setTraderId(trader.getId());
            row.setRoundNo(trader.getRoundNo());
            row.setDecisionId(d.getId());
            row.setSymbol(s.symbol());
            row.setWrittenAt(writtenAt);
            row.setDir4h(v.dir4h());
            row.setDir24h(v.dir24h());
            row.setRegime(v.regime());
            mapper.insert(row);
        }
    }

    /** 保留窗口外的过期轮次整局清除 */
    public void purgeRounds(long traderId, int maxRoundNo) {
        mapper.delete(new LambdaQueryWrapper<AiTraderView>()
                .eq(AiTraderView::getTraderId, traderId)
                .le(AiTraderView::getRoundNo, maxRoundNo));
    }

    /** 删 trader：不分轮次全清 */
    public void purgeAll(long traderId) {
        mapper.delete(new LambdaQueryWrapper<AiTraderView>().eq(AiTraderView::getTraderId, traderId));
    }

    /** 本局 (from, to] 写下的看法，按写下先后；symbol 为 null 是全部币 */
    private List<AiTraderView> list(AiTrader t, String symbol, long from, long to) {
        return mapper.selectList(new LambdaQueryWrapper<AiTraderView>()
                .eq(AiTraderView::getTraderId, t.getId())
                .eq(AiTraderView::getRoundNo, t.getRoundNo())
                .eq(symbol != null, AiTraderView::getSymbol, symbol)
                .gt(AiTraderView::getWrittenAt, from)
                .le(AiTraderView::getWrittenAt, to)
                .orderByAsc(AiTraderView::getWrittenAt)
                .orderByAsc(AiTraderView::getId));
    }

    /** 本局唤醒时刻在 (from, to] 的例行轮，按先后；只取编号、唤醒时刻和耗时 */
    private List<AiTraderDecision> routineRounds(AiTrader t, long from, long to) {
        return decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getWakeTime, AiTraderDecision::getLatencyMs)
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .eq(AiTraderDecision::getKind, AiTraderDecision.KIND_TRADE)
                .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                .gt(AiTraderDecision::getWakeTime, from)
                .le(AiTraderDecision::getWakeTime, to)
                .orderByAsc(AiTraderDecision::getWakeTime));
    }

    /** 本局 (from, to] 里的点，全部币或一个币；见 {@link #points(List, List, long, long)} */
    private List<AiTraderView> points(AiTrader t, String symbol, long from, long to) {
        // 窗口最前面的点可能沿用更早写的看法，写下的行从头取；这一轮自己写的那条落在结束之后一点，往后多取一段
        return points(list(t, symbol, 0, to + ROUND_MAX_MS), routineRounds(t, from - ROUND_MAX_MS, to), from, to);
    }

    /**
     * 每个例行轮每个币算一个点：那一轮结束时这个币在用的看法。这一轮自己重写了就是它写的那条，点的时刻是写下时刻；
     * 没重写沿用结束前最近写的那条，点的时刻是这一轮结束那一刻。时刻落在 (from, to] 的才算，还没写过看法的币没有点。
     * 返回的行只在读的时候用，不落库；按币分开，各自按先后
     *
     * @param written 写下的看法，按写下先后
     * @param rounds  例行轮，按先后
     */
    static List<AiTraderView> points(List<AiTraderView> written, List<AiTraderDecision> rounds, long from, long to) {
        List<AiTraderView> out = new ArrayList<>();
        for (List<AiTraderView> rows : bySymbol(written, Function.identity()).values()) {
            Map<Long, AiTraderView> own = new HashMap<>();
            rows.forEach(r -> own.put(r.getDecisionId(), r));
            int next = 0;
            AiTraderView inForce = null;
            for (AiTraderDecision d : rounds) {
                long end = d.getWakeTime() + (d.getLatencyMs() == null ? 0 : d.getLatencyMs());
                while (next < rows.size() && rows.get(next).getWrittenAt() <= end) {
                    inForce = rows.get(next++);
                }
                AiTraderView mine = own.get(d.getId());
                AiTraderView source = mine != null ? mine : inForce;
                long at = mine != null ? mine.getWrittenAt() : end;
                if (source == null || at <= from || at > to) {
                    continue;
                }
                AiTraderView point = new AiTraderView();
                point.setTraderId(source.getTraderId());
                point.setRoundNo(source.getRoundNo());
                point.setDecisionId(d.getId());
                point.setSymbol(source.getSymbol());
                point.setWrittenAt(at);
                point.setDir4h(source.getDir4h());
                point.setDir24h(source.getDir24h());
                point.setRegime(source.getRegime());
                out.add(point);
            }
        }
        return out;
    }

    // ==================== 对账 ====================

    /** 这几个点要用的 5m，按币各取一次：最早那个前 12 小时到最晚那个后 24 小时 */
    private Map<String, Map<Long, KlineBar>> bars(List<AiTraderView> views) {
        Map<String, Map<Long, KlineBar>> out = new HashMap<>();
        for (List<AiTraderView> vs : bySymbol(views, Function.identity()).values()) {
            out.put(vs.getFirst().getSymbol(), load(vs.getFirst().getSymbol(),
                    bar(vs.getFirst().getWrittenAt()) - REGIME_HALF_MS, bar(vs.getLast().getWrittenAt()) + 24 * HOUR_MS + BAR_MS));
        }
        return out;
    }

    private Map<Long, KlineBar> load(String symbol, long from, long to) {
        Map<Long, KlineBar> out = new HashMap<>();
        historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, from, to).forEach(b -> out.put(b.openTime(), b));
        return out;
    }

    private static Checked check(AiTraderView v, Map<Long, KlineBar> bars) {
        long at = bar(v.getWrittenAt());
        return new Checked(v, CaseFileBuilder.move(bars, at, 4 * HOUR_MS), CaseFileBuilder.move(bars, at, 24 * HOUR_MS),
                CaseFileBuilder.efficiency(bars, at));
    }

    /** 这一刻所在那根 5m 的开盘时刻 */
    private static long bar(long ms) {
        return ms - Math.floorMod(ms, BAR_MS);
    }

    /** 按币分开，各自保持先后 */
    private static <T> Map<String, List<T>> bySymbol(List<T> items, Function<T, AiTraderView> view) {
        Map<String, List<T>> out = new LinkedHashMap<>();
        items.forEach(i -> out.computeIfAbsent(view.apply(i).getSymbol(), k -> new ArrayList<>()).add(i));
        return out;
    }

    /** 一个币 4h 看法连着写同一个方向的各段，按先后；没写 4h 方向的看法不算，也不打断 */
    private static <T> List<List<T>> runs(List<T> sameSymbol, Function<T, AiTraderView> view) {
        List<List<T>> out = new ArrayList<>();
        for (T item : sameSymbol) {
            String dir = view.apply(item).getDir4h();
            if (dir == null) {
                continue;
            }
            if (out.isEmpty() || !dir.equals(view.apply(out.getLast().getFirst()).getDir4h())) {
                out.add(new ArrayList<>());
            }
            out.getLast().add(item);
        }
        return out;
    }

    private static <T> Streak streak(List<T> run, Function<T, AiTraderView> view) {
        AiTraderView first = view.apply(run.getFirst());
        return new Streak(first.getSymbol(), first.getDir4h(), first.getWrittenAt(), view.apply(run.getLast()).getWrittenAt(),
                run.size());
    }

    // ==================== 主人页 ====================

    /** 本局 (from, to] 的点对完账 */
    public Summary summary(AiTrader t, long from, long to) {
        List<AiTraderView> views = points(t, null, from, to);
        Map<String, Map<Long, KlineBar>> bars = bars(views);
        List<Checked> checked = views.stream().map(v -> check(v, bars.get(v.getSymbol()))).toList();
        Streak longest = null;
        for (List<AiTraderView> sameSymbol : bySymbol(views, Function.identity()).values()) {
            for (List<AiTraderView> run : runs(sameSymbol, Function.identity())) {
                Streak s = streak(run, Function.identity());
                if (longest == null || s.to() - s.from() > longest.to() - longest.from()) {
                    longest = s;
                }
            }
        }
        return new Summary(views.size(), HOURS.stream().map(h -> horizon(h, checked)).toList(), regime(checked), longest);
    }

    /** 一个时长上的方向预判；能力的算法和尺子同一套：同样多空比例随便选的期望 = 看跌占比 × 后来价更低的比例 + 看涨占比 × 后来价更高的比例 */
    static Horizon horizon(int hours, List<Checked> checked) {
        int[] written = new int[DIRS.size()];
        checked.stream().map(c -> c.dir(hours)).filter(Objects::nonNull).forEach(dir -> written[DIRS.indexOf(dir)]++);
        List<Checked> due = checked.stream().filter(c -> c.due(hours)).toList();
        int n = due.size();
        if (n == 0) {
            return new Horizon(hours, written[0], written[1], written[2], 0, 0, null, null, null, null);
        }
        long ups = due.stream().filter(c -> c.move(hours) > 0).count();
        long downs = due.stream().filter(c -> c.move(hours) < 0).count();
        long upCalls = due.stream().filter(c -> AiTraderView.UP.equals(c.dir(hours))).count();
        long hits = due.stream().filter(c -> c.hit(hours)).count();
        double hitRate = (double) hits / n;
        double base = ((n - upCalls) * (double) downs + upCalls * (double) ups) / ((double) n * n);
        return new Horizon(hours, written[0], written[1], written[2], n, (int) hits, pct(hitRate), pct(base),
                pct(hitRate - base), pct(Math.sqrt(0.25 / n)));
    }

    /** 行情类型：算得出路径效率的看法按它排好，三等分的界和尺子同一套（第 i 份到 ⌈i·n/3⌉ 为止） */
    static Regime regime(List<Checked> checked) {
        List<Checked> known = checked.stream().filter(c -> c.efficiency() != null)
                .sorted(Comparator.comparing(Checked::efficiency)).toList();
        int n = known.size();
        List<Checked> choppy = known.subList(0, (int) Math.ceil(n / 3.0));
        List<Checked> trending = known.subList((int) Math.ceil(2 * n / 3.0), n);
        return new Regime(
                count(checked, AiTraderView.TRENDING), count(checked, AiTraderView.RANGING), count(checked, AiTraderView.UNSURE),
                count(known, AiTraderView.TRENDING), count(trending, AiTraderView.TRENDING),
                count(known, AiTraderView.RANGING), count(choppy, AiTraderView.RANGING),
                choppy.isEmpty() ? null : choppy.getLast().efficiency(), trending.isEmpty() ? null : trending.getFirst().efficiency());
    }

    private static int count(List<Checked> checked, String regime) {
        return (int) checked.stream().filter(c -> regime.equals(c.view().getRegime())).count();
    }

    /** 比例写成百分数，一位小数 */
    private static BigDecimal pct(double ratio) {
        return BigDecimal.valueOf(ratio * 100).setScale(1, RoundingMode.HALF_UP);
    }

    // ==================== 唤醒回注 ====================

    /**
     * 唤醒时【上一轮结论】每个币段下面跟的看法对账，只列事实，按币给；本局还没写过看法的币没有。
     * 现在的 4h 看法从什么时候起没变过（按写下的行认）、这期间过了几个例行轮、这段时间价格涨跌多少（第一次写下那根的收盘到唤醒前最后一根已收盘 5m 的收盘）；
     * 近 72h 的例行轮里两种预判看涨、看跌、不确定各几次（没写过的方向也列，写 0 次）、到期几次、对了几次，不确定的是到期的里面之后涨、跌各几次；
     * 这个 4h 看法开始以来这个币了结的单子；这段时间命中过的证伪线
     *
     * @param closed 本局已平仓位，主人标了不算数的已经剔掉；这一轮没取到为 null，就不带了结的单子那一行
     */
    public Map<String, String> facts(AiTrader t, Collection<String> symbols, long wakeTime, List<FuturesPositionDTO> closed,
                                     AgentLang lang) {
        Map<String, String> out = new LinkedHashMap<>();
        List<AiTraderWatch> fired = watchStore.firedFalsifiers(t.getId(), t.getRoundNo());
        // 本局到这一轮之前的例行轮，各币共用
        List<AiTraderDecision> rounds = null;
        long toBar = bar(wakeTime);
        for (String symbol : symbols) {
            List<AiTraderView> views = list(t, symbol, 0, wakeTime - 1);
            if (views.isEmpty()) {
                continue;
            }
            if (rounds == null) {
                rounds = routineRounds(t, 0, wakeTime - 1);
            }
            List<List<AiTraderView>> runs = runs(views, Function.identity());
            Streak current = runs.isEmpty() ? null : streak(runs.getLast(), Function.identity());
            List<AiTraderView> recent = points(views, rounds, wakeTime - RECENT_MS - 1, wakeTime - 1);
            long from = Math.min(current == null ? toBar : bar(current.from()),
                    recent.isEmpty() ? toBar : bar(recent.getFirst().getWrittenAt()));
            Map<Long, KlineBar> bars = load(symbol, from, toBar);
            List<Checked> checked = recent.stream().map(v -> check(v, bars)).toList();
            StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.wake.view.header")).append('\n');
            if (current != null) {
                sb.append(prompts.get(lang, "trader.wake.view.current", Map.of(
                        "dir", dirWord(current.dir(), lang), "since", SGT.shortFormat(current.from()),
                        "n", points(views, rounds, current.from() - 1, wakeTime - 1).size(),
                        "change", change(bars, bar(current.from()), toBar - BAR_MS, lang)))).append('\n');
            }
            sb.append(prompts.get(lang, "trader.wake.view.recent", Map.of(
                    "h4", recentRow(checked, 4, lang), "h24", recentRow(checked, 24, lang)))).append('\n');
            if (current != null) {
                if (closed != null) {
                    List<FuturesPositionDTO> since = closed.stream().filter(p -> symbol.equals(p.getSymbol())
                            && TradePairing.msOf(p.getUpdatedAt()) >= current.from()).toList();
                    sb.append(prompts.get(lang, "trader.wake.view.trades", Map.of(
                            "n", since.size(),
                            "wins", since.stream().filter(p -> p.getClosedPnl().signum() > 0).count(),
                            "net", signed(since.stream().map(FuturesPositionDTO::getClosedPnl).reduce(BigDecimal.ZERO, BigDecimal::add)
                                    .setScale(2, RoundingMode.HALF_UP))))).append('\n');
                }
                List<String> hits = fired.stream().filter(w -> symbol.equals(w.getForSymbol()) && w.getFiredAt() >= current.from())
                        .map(w -> prompts.get(lang, "trader.wake.view.falsifiedRow", Map.of(
                                "time", SGT.shortFormat(w.getFiredAt()),
                                "detail", WatchText.detail(w, w.getFiredPrice(), prompts, lang)))).toList();
                if (!hits.isEmpty()) {
                    sb.append(prompts.get(lang, "trader.wake.view.falsified", Map.of(
                            "rows", String.join(prompts.get(lang, "trader.wake.view.falsifiedSep"), hits)))).append('\n');
                }
            }
            out.put(symbol, sb.toString());
        }
        return out;
    }

    /**
     * 近 72h 的例行轮里一种预判，三个方向都列，一次没写的方向写 0 次：看涨、看跌各几次、到期几次、对了几次；
     * 不确定几次、到期几次、到期的里面之后涨、跌各几次。一个点都没有写"没写"
     */
    private String recentRow(List<Checked> recent, int hours, AgentLang lang) {
        if (recent.stream().allMatch(c -> c.dir(hours) == null)) {
            return prompts.get(lang, "trader.wake.view.none");
        }
        List<String> rows = new ArrayList<>();
        for (String dir : DIRS) {
            List<Checked> mine = recent.stream().filter(c -> dir.equals(c.dir(hours))).toList();
            String word = dirWord(dir, lang);
            if (mine.isEmpty()) {
                rows.add(prompts.get(lang, "trader.wake.view.zeroRow", Map.of("dir", word)));
            } else if (AiTraderView.UNSURE.equals(dir)) {
                // 不确定没有对错，到期只看那根 K 线到没到
                List<Checked> due = mine.stream().filter(c -> c.move(hours) != null).toList();
                rows.add(prompts.get(lang, "trader.wake.view.unsureRow", Map.of("dir", word, "n", mine.size(), "due", due.size(),
                        "up", due.stream().filter(c -> c.move(hours) > 0).count(),
                        "down", due.stream().filter(c -> c.move(hours) < 0).count())));
            } else {
                rows.add(prompts.get(lang, "trader.wake.view.dirRow", Map.of("dir", word, "n", mine.size(),
                        "due", mine.stream().filter(c -> c.due(hours)).count(), "hits", mine.stream().filter(c -> c.hit(hours)).count())));
            }
        }
        return String.join(prompts.get(lang, "trader.wake.view.sep"), rows);
    }

    /** from 那根到 to 那根的收盘涨跌百分比，带正负号；缺一根写占位 */
    private String change(Map<Long, KlineBar> bars, long from, long to, AgentLang lang) {
        KlineBar a = bars.get(from);
        KlineBar b = bars.get(to);
        if (a == null || b == null) {
            return prompts.get(lang, "trader.wake.noData");
        }
        return signed(b.close().subtract(a.close()).multiply(BigDecimal.valueOf(100)).divide(a.close(), 2, RoundingMode.HALF_UP)) + "%";
    }

    /** 方向的叫法，和看法行里写的同一个词 */
    private String dirWord(String dir, AgentLang lang) {
        return prompts.get(lang, "trader.mark.viewDir." + dir.toLowerCase(Locale.ROOT));
    }

    private static String signed(BigDecimal v) {
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }

    // ==================== 统一复盘 ====================

    /**
     * 统一复盘素材里的看法对账块：复盘窗口 (from, to] 里的点——4h、24h 预判各几次、到期几次、对了几次和能力，
     * 行情类型的三等分对账，各币 4h 看法连着同一个方向的各段。窗口里一个点都没有、或取数失败返回空串，不挡复盘
     */
    public String reviewBlock(AiTrader t, long from, long to, AgentLang lang) {
        try {
            List<AiTraderView> views = points(t, null, from, to);
            if (views.isEmpty()) {
                return "";
            }
            Map<String, Map<Long, KlineBar>> bars = bars(views);
            List<Checked> checked = views.stream().map(v -> check(v, bars.get(v.getSymbol()))).toList();
            StringBuilder sb = new StringBuilder(prompts.get(lang, "reviewer.label.viewHeader", Map.of("n", views.size())))
                    .append('\n');
            for (int hours : HOURS) {
                sb.append(horizonLine(horizon(hours, checked), lang)).append('\n');
            }
            sb.append(regimeLine(regime(checked), lang)).append('\n');
            sb.append(prompts.get(lang, "reviewer.label.viewRuns")).append('\n');
            for (List<Checked> sameSymbol : bySymbol(checked, Checked::view).values()) {
                for (List<Checked> run : runs(sameSymbol, Checked::view)) {
                    Streak s = streak(run, Checked::view);
                    sb.append(prompts.get(lang, "reviewer.label.viewRun", Map.ofEntries(
                            Map.entry("symbol", s.symbol()), Map.entry("from", SGT.shortFormat(s.from())),
                            Map.entry("to", SGT.shortFormat(s.to())), Map.entry("dir", dirWord(s.dir(), lang)),
                            Map.entry("n", s.count()),
                            Map.entry("due4", run.stream().filter(c -> c.due(4)).count()),
                            Map.entry("hits4", run.stream().filter(c -> c.hit(4)).count()),
                            Map.entry("due24", run.stream().filter(c -> c.due(24)).count()),
                            Map.entry("hits24", run.stream().filter(c -> c.hit(24)).count()),
                            Map.entry("change", change(bars.get(s.symbol()), bar(s.from()), bar(s.to()), lang))))).append('\n');
                }
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("[TraderViews] 看法对账没算成，本篇复盘不带 traderId={} msg={}", t.getId(), e.toString());
            return "";
        }
    }

    private String horizonLine(Horizon h, AgentLang lang) {
        Map<String, Object> vars = new HashMap<>(Map.of("h", h.hours(), "up", h.up(), "down", h.down(), "unsure", h.unsure()));
        if (h.due() == 0) {
            return prompts.get(lang, "reviewer.label.viewHorizonNone", vars);
        }
        vars.putAll(Map.of("due", h.due(), "hits", h.hits(), "hitPct", h.hitPct(), "basePct", h.basePct(),
                "skill", signed(h.skillPct()), "se", h.sePct()));
        return prompts.get(lang, "reviewer.label.viewHorizon", vars);
    }

    private String regimeLine(Regime r, AgentLang lang) {
        String none = prompts.get(lang, "trader.wake.noData");
        return prompts.get(lang, "reviewer.label.viewRegime", Map.of(
                "trending", r.trending(), "ranging", r.ranging(), "unsure", r.unsure(),
                "tDue", r.trendingDue(), "tHits", r.trendingHits(), "rDue", r.rangingDue(), "rHits", r.rangingHits(),
                "choppyTo", Objects.toString(r.choppyTo(), none), "trendingFrom", Objects.toString(r.trendingFrom(), none)));
    }
}
