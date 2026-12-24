package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.trader.wakeup.WatchText;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.AiTraderWatch;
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
import java.util.Map;
import java.util.Objects;

import static com.mawai.wiibagent.trader.MarkWords.MARK;
import static com.mawai.wiibagent.trader.ViewWords.VIEW;
import static com.mawai.wiibagent.trader.wakeup.WakeWords.WAKE;

/**
 * trader 写下的看法：存取和对账（纯代码）。决策行落库后，结论块各币段的看法行各记一行，没跑完的轮记看法块里写的（{@link #record}）。
 * 对账在读的时候算，每个例行轮每个币算一个点（{@link #points}）：那一轮结束时这个币在用的看法，这一轮没重写就沿用之前最近写的那条。
 * 按 5m 收盘价对，口径同尺子：那一刻所在那根 5m 的收盘是基准，开盘晚它整 4h / 24h 的那根 5m 收盘比基准高算涨、低算跌、
 * 一样算没动；看涨对的是涨、看跌对的是跌，不确定不算对错。行情类型按那一根前后各 12 小时的 1h 路径效率，在同一批点里三等分（事后口径）。
 * 六处读：唤醒时【上一轮结论】每个币段下面的对账事实（{@link #facts}，只有现在的看法立了多久、价格怎么走了、给它布的证伪线里命中的）、
 * 委托人页（{@link #summary}）、整理记忆的素材（{@link #reviewBlock}）、变动记录和动手前对照（{@link #settled}）、
 * 证伪线命中时问的那一句（{@link #beforeSet}，布线之前定下的看法）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraderViews {

    private static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    private static final long HOUR_MS = 3_600_000L;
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

    /** 委托人页的看法对账：views 是这段时间的点数（每个例行轮每个币一个）；horizons 是 4h、24h 两段；longest 是 4h 看法同一个方向连着最久的一段，没有为 null */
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

    /** 进交易决策段那一刻定下的看法：看法块里读到的各币、那一刻、当时各币的标记价（没取到价的币不在里面） */
    public record Decided(Map<String, DecisionText.View> views, long at, Map<String, BigDecimal> marks) {
    }

    // ==================== 记 ====================

    /**
     * 决策行落库后：结论块里每个币段的看法行各记一行，写下时刻是 writtenAt；段里漏了看法行的，照看法块里写的记。
     * 跑到一半失败的轮没有结论块，看法块里的各币都记：它可能已经按这些看法下过单了。
     * 4h 方向和进交易决策段时定下的一样，那一刻、当时的价也记上。原因以看法块里写的为准；收尾时又改了主意的，取结论段里新写的那句
     *
     * @param decided 没走到交易决策段的轮为 null
     */
    public void record(AiTrader trader, AiTraderDecision d, long writtenAt, Decided decided) {
        // 看法块里写的
        Map<String, DecisionText.View> firsts = decided == null ? Map.of() : decided.views();
        String block = decisionText.conclusionBlock(d.getReasoning());
        // 要记的：收尾时的看法
        Map<String, DecisionText.View> closing = new LinkedHashMap<>(block == null ? firsts : Map.of());
        if (block != null) {
            for (DecisionText.ConclusionSegment s : decisionText.splitSegments(block)) {
                DecisionText.View v = decisionText.view(s.body());
                if (v == null) {
                    v = firsts.get(s.symbol());
                }
                if (v != null) {
                    closing.put(s.symbol(), v);
                }
            }
        }
        closing.forEach((symbol, v) -> {
            AiTraderView row = new AiTraderView();
            row.setTraderId(trader.getId());
            row.setRoundNo(trader.getRoundNo());
            row.setDecisionId(d.getId());
            row.setSymbol(symbol);
            row.setWrittenAt(writtenAt);
            row.setDir4h(v.dir4h());
            row.setDir24h(v.dir24h());
            row.setRegime(v.regime());
            row.setReason(v.reason());
            DecisionText.View first = firsts.get(symbol);
            if (first != null && kept(v.dir4h(), first.dir4h())) {
                row.setDecidedAt(decided.at());
                row.setDecidedPrice(decided.marks().get(symbol));
                boolean unchanged = kept(v.dir24h(), first.dir24h()) && kept(v.regime(), first.regime());
                if (first.reason() != null && (v.reason() == null || unchanged)) {
                    row.setReason(first.reason());
                }
            }
            mapper.insert(row);
        });
    }

    /** 收尾时这一项还是看法块里那样：没再写的也算 */
    private static boolean kept(String closing, String first) {
        return closing == null || closing.equals(first);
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

    /** 本局 to 之前定下的看法，全部币，按定下的先后。落库比定下晚，晚不过一轮，所以多取一轮再筛 */
    public List<AiTraderView> settled(AiTrader t, long to) {
        return list(t, null, 0, to + ROUND_MAX_MS).stream()
                .filter(v -> settledAt(v) < to)
                .sorted(Comparator.comparingLong(TraderViews::settledAt).thenComparing(AiTraderView::getId))
                .toList();
    }

    /** 一条看法的先后按哪一刻算：进交易决策段那一刻，没记的按写下那一刻 */
    public static long settledAt(AiTraderView v) {
        return v.getDecidedAt() == null ? v.getWrittenAt() : v.getDecidedAt();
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
        for (List<AiTraderView> rows : bySymbol(written).values()) {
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
        for (List<AiTraderView> vs : bySymbol(views).values()) {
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
    private static Map<String, List<AiTraderView>> bySymbol(List<AiTraderView> views) {
        Map<String, List<AiTraderView>> out = new LinkedHashMap<>();
        views.forEach(v -> out.computeIfAbsent(v.getSymbol(), k -> new ArrayList<>()).add(v));
        return out;
    }

    /** 一个币 4h 看法连着写同一个方向的各段，按先后；没写 4h 方向的看法不算，也不打断 */
    private static List<List<AiTraderView>> runs(List<AiTraderView> sameSymbol) {
        List<List<AiTraderView>> out = new ArrayList<>();
        for (AiTraderView v : sameSymbol) {
            String dir = v.getDir4h();
            if (dir == null) {
                continue;
            }
            if (out.isEmpty() || !dir.equals(out.getLast().getFirst().getDir4h())) {
                out.add(new ArrayList<>());
            }
            out.getLast().add(v);
        }
        return out;
    }

    private static Streak streak(List<AiTraderView> run) {
        AiTraderView first = run.getFirst();
        return new Streak(first.getSymbol(), first.getDir4h(), first.getWrittenAt(), run.getLast().getWrittenAt(), run.size());
    }

    // ==================== 委托人页 ====================

    /** 本局 (from, to] 的点对完账 */
    public Summary summary(AiTrader t, long from, long to) {
        List<AiTraderView> views = points(t, null, from, to);
        Map<String, Map<Long, KlineBar>> bars = bars(views);
        List<Checked> checked = views.stream().map(v -> check(v, bars.get(v.getSymbol()))).toList();
        Streak longest = null;
        for (List<AiTraderView> sameSymbol : bySymbol(views).values()) {
            for (List<AiTraderView> run : runs(sameSymbol)) {
                Streak s = streak(run);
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
     * 唤醒时【上一轮结论】每个币段下面跟的看法对账，只列事实，按币给；本局还没写过 4h 方向的币没有。
     * 现在的 4h 看法从什么时候起没变过（按写下的行认）、这期间过了几个例行轮、这段时间价格涨跌多少（第一次写下那根的收盘到唤醒前最后一根已收盘 5m 的收盘）；
     * 这个看法开始的那一轮和之后布下、已经命中的证伪线。更早布的线是给先前的看法布的，不算在这个看法头上
     */
    public Map<String, String> facts(AiTrader t, Collection<String> symbols, long wakeTime) {
        Map<String, String> out = new LinkedHashMap<>();
        List<AiTraderWatch> fired = watchStore.firedFalsifiers(t.getId(), t.getRoundNo());
        // 本局到这一轮之前的例行轮，各币共用
        List<AiTraderDecision> rounds = null;
        long toBar = bar(wakeTime);
        for (String symbol : symbols) {
            List<AiTraderView> views = list(t, symbol, 0, wakeTime - 1);
            List<List<AiTraderView>> runs = runs(views);
            if (runs.isEmpty()) {
                continue;
            }
            if (rounds == null) {
                rounds = routineRounds(t, 0, wakeTime - 1);
            }
            Streak current = streak(runs.getLast());
            Map<Long, KlineBar> bars = load(symbol, bar(current.from()), toBar);
            StringBuilder sb = new StringBuilder(VIEW.header()).append('\n');
            sb.append(VIEW.current(dirWord(current.dir()), SGT.shortFormat(current.from()),
                    points(views, rounds, current.from() - 1, wakeTime - 1).size(),
                    change(bars, bar(current.from()), toBar - BAR_MS))).append('\n');
            List<AiTraderWatch> own = fired.stream().filter(w -> symbol.equals(w.getForSymbol())).toList();
            if (!own.isEmpty()) {
                // 这个看法是哪一轮开始的：那一轮醒来的时刻
                long began = decisionMapper.selectById(runs.getLast().getFirst().getDecisionId()).getWakeTime();
                List<String> hits = own.stream().filter(w -> w.getCreatedWakeTime() >= began)
                        .map(w -> VIEW.falsifiedRow(SGT.shortFormat(w.getFiredAt()), WatchText.detail(w, w.getFiredPrice()),
                                SGT.shortFormat(w.getCreatedWakeTime()))).toList();
                if (!hits.isEmpty()) {
                    sb.append(VIEW.falsified(String.join(VIEW.falsifiedSep(), hits))).append('\n');
                }
            }
            out.put(symbol, sb.toString());
        }
        return out;
    }

    /**
     * 布下这条盯盘条件之前，它挂在名下的那个币最近定下的那条写了 4h 方向的看法；本局那之前还没有给 null。
     * 证伪线命中时拿它告诉模型布线时的看法
     */
    public AiTraderView beforeSet(AiTraderWatch w) {
        long setAt = DbTime.msOf(w.getCreatedAt());
        return mapper.selectList(new LambdaQueryWrapper<AiTraderView>()
                        .eq(AiTraderView::getTraderId, w.getTraderId())
                        .eq(AiTraderView::getRoundNo, w.getRoundNo())
                        .eq(AiTraderView::getSymbol, w.getForSymbol())
                        .isNotNull(AiTraderView::getDir4h)
                        // 落库比定下晚，晚不过一轮，多取一轮再筛
                        .le(AiTraderView::getWrittenAt, setAt + ROUND_MAX_MS)).stream()
                .filter(v -> settledAt(v) <= setAt)
                .max(Comparator.comparingLong(TraderViews::settledAt).thenComparing(AiTraderView::getId))
                .orElse(null);
    }

    /** from 那根到 to 那根的收盘涨跌百分比，带正负号；缺一根写占位 */
    private String change(Map<Long, KlineBar> bars, long from, long to) {
        KlineBar a = bars.get(from);
        KlineBar b = bars.get(to);
        if (a == null || b == null) {
            return WAKE.noData();
        }
        return signed(b.close().subtract(a.close()).multiply(BigDecimal.valueOf(100)).divide(a.close(), 2, RoundingMode.HALF_UP)) + "%";
    }

    /** 方向的叫法，和看法行里写的同一个词 */
    public static String dirWord(String dir) {
        return switch (dir) {
            case AiTraderView.UP -> MARK.viewDirUp();
            case AiTraderView.DOWN -> MARK.viewDirDown();
            default -> MARK.viewDirUnsure();
        };
    }

    /** 行情类型的叫法，和看法行里写的同一个词 */
    public static String regimeWord(String regime) {
        return switch (regime) {
            case AiTraderView.TRENDING -> MARK.viewRegimeTrending();
            case AiTraderView.RANGING -> MARK.viewRegimeRanging();
            default -> MARK.viewRegimeUnsure();
        };
    }

    private static String signed(BigDecimal v) {
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }

    // ==================== 整理记忆 ====================

    /**
     * 整理记忆的素材里的看法对账块：这次整理的窗口 (from, to] 里的点，各币 4h 看法连着同一个方向的各段——从什么时候到什么时候、
     * 几个例行轮、这段价格怎么走了。窗口里一个点都没有、或取数失败返回空串，不挡整理记忆
     */
    public String reviewBlock(AiTrader t, long from, long to) {
        try {
            List<AiTraderView> views = points(t, null, from, to);
            if (views.isEmpty()) {
                return "";
            }
            Map<String, Map<Long, KlineBar>> bars = bars(views);
            StringBuilder sb = new StringBuilder(VIEW.reviewHeader(views.size()))
                    .append('\n');
            sb.append(VIEW.reviewRuns()).append('\n');
            for (List<AiTraderView> sameSymbol : bySymbol(views).values()) {
                for (List<AiTraderView> run : runs(sameSymbol)) {
                    Streak s = streak(run);
                    sb.append(VIEW.reviewRun(s.symbol(), SGT.shortFormat(s.from()), SGT.shortFormat(s.to()), dirWord(s.dir()),
                            s.count(), change(bars.get(s.symbol()), bar(s.from()), bar(s.to())))).append('\n');
                }
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("[TraderViews] 看法对账没算成，这次整理记忆不带 traderId={} msg={}", t.getId(), e.toString());
            return "";
        }
    }
}
