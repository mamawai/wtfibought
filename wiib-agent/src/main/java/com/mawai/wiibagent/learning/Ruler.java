package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler.Settled;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 尺子（纯代码）：拿本局配上计划的已平仓位量几样东西——开仓后 4h、24h 方向对没对、比同样多空比例随便选好多少，
 * 行情分档下的赚亏，止损和亏损离场之后的走势，盯盘按方向，亏损了结后 60 分钟内再开。只给主人页，不给 trader。
 * 另带本局写下的看法对账（{@link TraderViews#summary(AiTrader, long, long)}）。
 * 取数和战绩块同一个入口（{@link PlayStatsAssembler#settled(AiTrader, int)}），每笔的路径事实在 {@link CaseFileBuilder.Timing}
 */
@Component
@RequiredArgsConstructor
public class Ruler {

    /** 亏损了结后多久之内再开同一个币算"再开" */
    static final long REENTRY_MS = 60 * 60_000L;
    static final String LONG = "LONG";
    static final String SHORT = "SHORT";
    static final String ALL = "ALL";
    /** 盯盘条件的三个方向 */
    static final String UP = "UP";
    static final String DOWN = "DOWN";
    static final String TIME = "TIME";
    /** 算"动了仓位"的交易动作 */
    private static final Set<String> MOVE_TOOLS = Set.of("close_position", "set_stop_loss", "set_take_profit", "cancel_order");

    private final PlayStatsAssembler playStats;
    private final TraderWatchStore watchStore;
    private final TraderPlanStore planStore;
    private final WatchRounds watchRounds;
    /** 带上本局写下的看法对账 */
    private final TraderViews traderViews;

    /**
     * 一把尺子量出来的全部。trades 是样本笔数；direction 是 4h、24h 两段；views 是本局写下的看法对账
     */
    public record Report(int trades, List<Horizon> direction, Regime regime, Stops stops, List<WatchRow> watches,
                         Reentry reentry, TraderViews.Summary views) {
    }

    /** 一个时长上的方向：做多、做空、合计各一行。只数这个时长已经到了的单子 */
    public record Horizon(int hours, List<DirectionRow> rows) {
    }

    /**
     * 一行方向。side 是 LONG / SHORT / ALL；hits 是顺向的笔数（做多后来价更高、做空后来价更低）。
     * basePct：做多那行是这批时刻里后来价更高的比例，做空那行是更低的比例，合计那行是同样多空比例随便选的期望；
     * skillPct = hitPct − basePct（百分点），sePct = √(0.25/n)。n 是 0 的那几项为 null
     */
    public record DirectionRow(String side, int n, int hits, BigDecimal hitPct, BigDecimal basePct, BigDecimal skillPct,
                               BigDecimal sePct) {
    }

    /** 行情三档（按路径效率在这批单子里三等分，从最震荡到最单边），unknown 是缺 K 线算不出的笔数 */
    public record Regime(List<Tier> tiers, int unknown) {
    }

    /** 一档：路径效率从 from 到 to，几笔、赚钱的几笔、合计净盈亏；空档 from / to 为 null */
    public record Tier(BigDecimal from, BigDecimal to, int n, int wins, BigDecimal net) {
    }

    /**
     * 止损和亏损离场之后。n4h / n24h 是算得出的笔数（有原始止损、那段 K 线齐），touched 是其中逆向走出过 1R 的；
     * lossExits 是平仓满 24 小时、出场后 K 线齐的亏损单，back 是其中价格回到过入场价有利一侧的，
     * oneRBase 是其中有原始止损的笔数，oneR 是再走出过 1R 的
     */
    public record Stops(int n4h, int touched4h, int n24h, int touched24h,
                        int lossExits, int back4h, int back24h, int oneRBase, int oneR4h, int oneR24h) {
    }

    /** 一个方向的盯盘：布了几条、命中几次，命中后告诉它的那几轮里开仓的几轮、动了仓位的几轮 */
    public record WatchRow(String direction, int set, int fired, int openedRounds, int movedRounds) {
    }

    /** 亏损了结后 60 分钟内同币再开：同向的、反手的 */
    public record Reentry(Bucket same, Bucket reverse) {
    }

    public record Bucket(int n, int wins, BigDecimal net) {
    }

    /** 主人页：量这个 trader 本局的单子，连同本局写下的看法对账 */
    public Report measure(AiTrader t) {
        List<Settled> trades = playStats.settled(t, PlayStatsAssembler.FETCH_LIMIT);
        return new Report(trades.size(),
                List.of(horizon(4, trades, CaseFileBuilder.Timing::move4h), horizon(24, trades, CaseFileBuilder.Timing::move24h)),
                regime(trades), stops(trades), watches(t), reentry(trades.stream().map(Settled::pos).toList()),
                traderViews.summary(t, 0, System.currentTimeMillis()));
    }

    // ==================== 方向 ====================

    static Horizon horizon(int hours, List<Settled> trades, Function<CaseFileBuilder.Timing, Integer> moveOf) {
        List<Settled> due = trades.stream().filter(s -> moveOf.apply(s.timing()) != null).toList();
        int n = due.size();
        long up = due.stream().filter(s -> moveOf.apply(s.timing()) > 0).count();
        long down = due.stream().filter(s -> moveOf.apply(s.timing()) < 0).count();
        List<DirectionRow> rows = new ArrayList<>();
        long longs = 0;
        long hitsAll = 0;
        for (String side : List.of(LONG, SHORT)) {
            List<Settled> mine = due.stream().filter(s -> side.equals(s.pos().getSide())).toList();
            long hits = mine.stream().filter(s -> right(side, moveOf.apply(s.timing()))).count();
            if (LONG.equals(side)) {
                longs = mine.size();
            }
            hitsAll += hits;
            rows.add(row(side, mine.size(), hits, n == 0 ? null : (double) (LONG.equals(side) ? up : down) / n));
        }
        // 同样多空比例随便选：做空的占比 × 后来价更低的比例 + 做多的占比 × 后来价更高的比例
        rows.add(row(ALL, n, hitsAll, n == 0 ? null : ((n - longs) * (double) down + longs * (double) up) / ((double) n * n)));
        return new Horizon(hours, rows);
    }

    /** 顺向：做多后来价更高、做空后来价更低；一样算错 */
    private static boolean right(String side, int move) {
        return LONG.equals(side) ? move > 0 : move < 0;
    }

    private static DirectionRow row(String side, long n, long hits, Double base) {
        if (n == 0) {
            return new DirectionRow(side, 0, 0, null, base == null ? null : pct(base), null, null);
        }
        double hitRate = (double) hits / n;
        return new DirectionRow(side, (int) n, (int) hits, pct(hitRate), pct(base), pct(hitRate - base),
                pct(Math.sqrt(0.25 / n)));
    }

    /** 比例写成百分数，一位小数 */
    private static BigDecimal pct(double ratio) {
        return BigDecimal.valueOf(ratio * 100).setScale(1, RoundingMode.HALF_UP);
    }

    // ==================== 行情三档 ====================

    static Regime regime(List<Settled> trades) {
        List<Settled> known = trades.stream().filter(s -> s.timing().efficiency() != null)
                .sorted(Comparator.comparing(s -> s.timing().efficiency())).toList();
        int n = known.size();
        List<Tier> tiers = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= 3; i++) {
            int end = (int) Math.ceil(i * n / 3.0);
            List<Settled> tier = known.subList(start, end);
            tiers.add(new Tier(tier.isEmpty() ? null : tier.getFirst().timing().efficiency(),
                    tier.isEmpty() ? null : tier.getLast().timing().efficiency(),
                    tier.size(), wins(tier), net(tier.stream().map(s -> s.pos().getClosedPnl()).toList())));
            start = end;
        }
        return new Regime(tiers, trades.size() - n);
    }

    // ==================== 止损 ====================

    static Stops stops(List<Settled> trades) {
        List<CaseFileBuilder.Timing> lossExits = trades.stream()
                .filter(s -> s.pos().getClosedPnl().signum() < 0 && s.timing().afterComplete())
                .map(Settled::timing).toList();
        return new Stops(
                count(trades, s -> s.timing().stopIn4h() != null), count(trades, s -> Boolean.TRUE.equals(s.timing().stopIn4h())),
                count(trades, s -> s.timing().stopIn24h() != null), count(trades, s -> Boolean.TRUE.equals(s.timing().stopIn24h())),
                lossExits.size(),
                (int) lossExits.stream().filter(CaseFileBuilder.Timing::backIn4h).count(),
                (int) lossExits.stream().filter(CaseFileBuilder.Timing::backIn24h).count(),
                (int) lossExits.stream().filter(t -> t.oneRIn4h() != null).count(),
                (int) lossExits.stream().filter(t -> Boolean.TRUE.equals(t.oneRIn4h())).count(),
                (int) lossExits.stream().filter(t -> Boolean.TRUE.equals(t.oneRIn24h())).count());
    }

    private static int count(List<Settled> trades, Predicate<Settled> test) {
        return (int) trades.stream().filter(test).count();
    }

    // ==================== 盯盘 ====================

    /** 本局布的全部盯盘条件按方向数；命中后告诉它的那一轮对这个币做成了什么，同一轮只数一次 */
    private List<WatchRow> watches(AiTrader t) {
        List<AiTraderWatch> all = watchStore.inRound(t.getId(), t.getRoundNo());
        WatchRounds.Coins coins = WatchRounds.Coins.of(planStore.listAll(t.getId(), t.getRoundNo()));
        Map<String, int[]> counts = new LinkedHashMap<>();
        Map<String, Set<Long>> opened = new LinkedHashMap<>();
        Map<String, Set<Long>> moved = new LinkedHashMap<>();
        for (String dir : List.of(UP, DOWN, TIME)) {
            counts.put(dir, new int[2]);
            opened.put(dir, new HashSet<>());
            moved.put(dir, new HashSet<>());
        }
        Map<Long, WatchRounds.Told> toldBy = watchRounds.toldAll(t,
                all.stream().filter(w -> AiTraderWatch.STATUS_FIRED.equals(w.getStatus())).toList());
        for (AiTraderWatch w : all) {
            String dir = direction(w.getKind());
            counts.get(dir)[0]++;
            if (!AiTraderWatch.STATUS_FIRED.equals(w.getStatus())) {
                continue;
            }
            counts.get(dir)[1]++;
            WatchRounds.Told told = toldBy.get(w.getId());
            if (told == null || told.round() == null) {
                continue;
            }
            for (WatchRounds.Leg leg : WatchRounds.legs(told.round(), w.getForSymbol(),
                    told.midRound() ? w.getWokeAt() : null, coins)) {
                if (TradeActions.opened(leg.node())) {
                    opened.get(dir).add(told.round().getId());
                }
                if (MOVE_TOOLS.contains(leg.node().path("tool").asString()) && done(leg.node())) {
                    moved.get(dir).add(told.round().getId());
                }
            }
        }
        return counts.entrySet().stream().map(e -> new WatchRow(e.getKey(), e.getValue()[0], e.getValue()[1],
                opened.get(e.getKey()).size(), moved.get(e.getKey()).size())).toList();
    }

    /** 条件的方向：向上的触及和收盘、向下的触及和收盘、到时刻 */
    static String direction(String kind) {
        return switch (kind) {
            case AiTraderWatch.TOUCH_ABOVE, AiTraderWatch.CLOSE_ABOVE -> UP;
            case AiTraderWatch.TOUCH_BELOW, AiTraderWatch.CLOSE_BELOW -> DOWN;
            default -> TIME;
        };
    }

    /** 这条动作做成了（全部或一部分）：没被拒、没出错、不是没执行或结果未知；老行没有状态的按做成读 */
    private static boolean done(JsonNode action) {
        String status = action.path("status").asString(null);
        return !action.has("rejected")
                && (status == null || TradeActions.OK.equals(status) || TradeActions.PARTIAL.equals(status));
    }

    // ==================== 亏损后再开 ====================

    /**
     * 亏损了结后 60 分钟内同一个币再开的单子：开仓前 60 分钟之内、同一个币上有一笔亏损了结的，同方向的算同向，
     * 只有反方向的算反手。positions 是同一批已平仓位（都有净盈亏），顺序不限
     */
    private static Reentry reentry(List<FuturesPositionDTO> positions) {
        List<FuturesPositionDTO> same = new ArrayList<>();
        List<FuturesPositionDTO> reverse = new ArrayList<>();
        for (FuturesPositionDTO b : positions) {
            long open = TradePairing.msOf(b.getCreatedAt());
            List<FuturesPositionDTO> losses = positions.stream().filter(a -> a != b && a.getSymbol().equals(b.getSymbol())
                    && a.getClosedPnl().signum() < 0
                    && TradePairing.msOf(a.getUpdatedAt()) <= open
                    && open - TradePairing.msOf(a.getUpdatedAt()) <= REENTRY_MS).toList();
            if (losses.stream().anyMatch(a -> a.getSide().equals(b.getSide()))) {
                same.add(b);
            } else if (!losses.isEmpty()) {
                reverse.add(b);
            }
        }
        return new Reentry(bucket(same), bucket(reverse));
    }

    private static Bucket bucket(List<FuturesPositionDTO> positions) {
        return new Bucket(positions.size(), (int) positions.stream().filter(p -> p.getClosedPnl().signum() > 0).count(),
                net(positions.stream().map(FuturesPositionDTO::getClosedPnl).toList()));
    }

    private static int wins(List<Settled> trades) {
        return (int) trades.stream().filter(s -> s.pos().getClosedPnl().signum() > 0).count();
    }

    private static BigDecimal net(List<BigDecimal> pnls) {
        return pnls.stream().reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP);
    }
}
