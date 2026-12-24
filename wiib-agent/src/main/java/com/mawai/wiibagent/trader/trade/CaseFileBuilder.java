package com.mawai.wiibagent.trader.trade;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 事实表的数：一笔已了结交易在 5m K 线上走出的路径（最大浮盈、最大逆向各几 R、到 +0.5R / +1R 用时、持仓期间到过几档止盈、
 * 第一次收回入场价）、出场之后 4h / 24h 内两个方向各走了多远，加计划与入场上下文。
 * 纯代码，数字全来自本地 kline_history。
 */
@Component
@RequiredArgsConstructor
public class CaseFileBuilder {

    static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    static final long AFTER_SHORT_MS = 4 * 3_600_000L;
    /** 出场后看多久；一笔单子的 K 线也到这里为止 */
    static final long AFTER_LONG_MS = 24 * 3_600_000L;
    /** 方向指标看开仓后多久 */
    static final long DIRECTION_MS = 24 * 3_600_000L;

    /** 持仓期间路径事实的缓存最多存几笔 */
    static final int HELD_CACHE_SIZE = 20_000;
    /** 进场位置看开仓所在那根之前几根已收盘的 5m */
    static final int ENTRY_LOOKBACK_BARS = 12;
    /** 出场后 4 小时那段一共几根：从平仓那一根的下一根起，到平仓那根开盘之后整 4 小时开盘的那根为止 */
    static final int AFTER_SHORT_BARS = (int) (AFTER_SHORT_MS / BAR_MS);
    /** 出场后 24 小时那段一共几根：从平仓那一根的下一根起，到平仓那根开盘之后整 24 小时之前开盘的最后一根，和事实表出场之后那一行取的一样 */
    static final int AFTER_BARS = (int) (AFTER_LONG_MS / BAR_MS) - 1;
    /** 行情分档看开仓那根前后各多久 */
    static final long REGIME_HALF_MS = 12 * 3_600_000L;
    private static final long HOUR_MS = 3_600_000L;

    private final KlineHistoryStore historyStore;
    /** 已平仓位持仓期间的路径事实，按仓位编号存 */
    private final Cache<Long, Held> heldCache = Caffeine.newBuilder().maximumSize(HELD_CACHE_SIZE).build();
    /** 已平仓位进场、离场两头的事实，按仓位编号存 */
    private final Cache<Long, Timing> timingCache = Caffeine.newBuilder().maximumSize(HELD_CACHE_SIZE).build();

    /** 一笔已了结交易：sim 仓位 + 配对的计划 + 入场上下文 + 路径 */
    public record TradeCase(FuturesPositionDTO pos, AiTraderPlan plan, JsonNode entryCtx, Path path) {
        public String playType() {
            return plan == null ? null : plan.getPlayType();
        }

        public BigDecimal net() {
            return pos.getClosedPnl();
        }

        public boolean win() {
            return net() != null && net().signum() > 0;
        }
    }

    /**
     * 路径指标。浮盈/逆向按方向取 K 线高低；mfeR / maeR 是它们相当于几 R（R = 仓位入场价到首批原始止损的距离，见 {@link CaseFileBuilder#originalStop}），没止损就没有。
     * 成交那一根、平仓那一根里分不清先后，浮盈只认一定在持仓期间出现过的价（见 {@link #seen}）；
     * 一直没到过入场价有利一侧的没有浮盈，mfe 三项为 null。
     * minToHalfR / minTo1R 是开仓后多少分钟第一次走到 +0.5R / +1R；firstBackAt 是入场根之后第一根收盘穿回入场价的时刻，平仓那一根看出场价。
     * targetsHit 是持仓期间按最大浮盈价到过首批下单时设的几档止盈（加仓时改的不算），首批没设止盈为 null，一直没有浮盈的是 0。
     * after4h / after24h 是出场之后 4 小时、24 小时那两段的走势（见 {@link After}），那段的 K 线不齐为 null。
     * 窗口内没有 K 线时全部为 null、hourly 为空。
     */
    public record Path(BigDecimal mfePrice, Long mfeAt, BigDecimal mfeR,
                       BigDecimal maePrice, BigDecimal maeR,
                       Long minToHalfR, Long minTo1R, Long firstBackAt, Integer targetsHit,
                       List<KlineBar> hourly, After after4h, After after24h) {
        static final Path EMPTY = new Path(null, null, null, null, null, null, null, null, null,
                List.of(), null, null);
    }

    /**
     * 出场之后一段时间的走势，从平仓那一根 5m 的下一根起：4 小时那段 {@value #AFTER_SHORT_BARS} 根，
     * 24 小时那段 {@value #AFTER_BARS} 根（和 {@link Timing} 出场后那几项同一个边界）。
     * adversePct / favourablePct：这段里逆着 / 顺着这一单的方向离出场价最远走了出场价的百分之几（做多逆向看最低价、顺向看最高价，
     * 做空反过来），一直没越过出场价的那一边是 0。
     * backToEntry：价格到过入场价（交易行里的入场价，做多最高价不低于它、做空最低价不高于它）；出场价不在入场价不利一侧的为 null。
     * firstTarget：价格到过第一档止盈（计划止盈档里离入场价最近的那一档）；没设止盈为 null
     */
    public record After(BigDecimal adversePct, BigDecimal favourablePct, Boolean backToEntry, Boolean firstTarget) {
    }

    /**
     * 一笔已平仓位持仓期间的路径事实，平仓之后不再变：最大浮盈、最大逆向各几 R、到 +0.5R 用了几分钟、到过首批下单时设的几档止盈、首批共设了几档。
     * 各项缺了的缘由同 {@link Path}。trade_history 清单、交易记录、战绩块都用它
     */
    public record Held(BigDecimal maxFavorableR, BigDecimal maxAdverseR, Long minutesToHalfR, Integer targetsHit, int targets) {
        static Held of(Path p, AiTraderPlan plan) {
            return new Held(p.mfeR(), p.maeR(), p.minToHalfR(), p.targetsHit(), initialTargets(plan).size());
        }
    }

    /**
     * 一笔已平仓位进场、离场两头的事实，开仓、平仓都满 24 小时、K 线齐了之后不再变；战绩块和尺子用。
     * 「入场价」是首批最早成交那一档的成交价（没有逐档记录、或首批一档都没成交的用仓位入场价），
     * 「R」是它到首批原始止损的距离（没有逐档记录的老计划用计划上的止损）。
     * <ul>
     *   <li>entryAtr：开仓所在那根 5m 之前 {@value #ENTRY_LOOKBACK_BARS} 根已收盘 5m 里逆着这一单方向的极值（做多取最低价、做空取最高价），
     *       到入场价的距离，是首开时记下的 1h ATR 的几倍（见 {@link CaseFileBuilder#openAtr}）；入场价在那个极值外侧时是负数。
     *       没有首开那份 ATR、那几根缺一根为 null</li>
     *   <li>targetIn4h / targetIn24h：出场后 4 小时、24 小时内价格到没到过首批第一档止盈，首批没设止盈都是 false；
     *       出场后的几项和事实表出场之后那一行同一个边界：都从平仓那一根的下一根 5m 起，4 小时那段到平仓那根开盘之后整 4 小时开盘的那根为止（含这根），
     *       24 小时那段到整 24 小时之前开盘的最后一根为止。afterComplete：24 小时那段 {@value #AFTER_BARS} 根一根不缺，不齐时出场后那几项不作数</li>
     *   <li>move4h / move24h：开仓所在那根 5m 的收盘价是基准，开盘晚它整 4 / 24 小时的那根 5m 收盘比基准高是 1、低是 −1、一样是 0；
     *       那根还没有为 null</li>
     *   <li>efficiency：开仓那根前后各 12 小时，取每隔 1 小时的收盘价（开仓那根往前往后整小时的那几根 5m），
     *       首尾净位移 ÷ 逐小时变动绝对值之和；缺一根或一路没动为 null</li>
     *   <li>stopIn4h / stopIn24h：开仓那根的下一根 5m 起，到开仓后整 4 / 24 小时那根为止，逆着方向从入场价走出过 1R；
     *       没有原始止损、或那段缺一根为 null</li>
     *   <li>backIn4h / backIn24h：出场后价格回到过入场价有利一侧（做多最高价高过入场价、做空最低价低过入场价）；
     *       oneRIn4h / oneRIn24h：出场后顺着方向从入场价走出过 1R，没有原始止损为 null</li>
     * </ul>
     */
    public record Timing(BigDecimal entryAtr, boolean targetIn4h, boolean targetIn24h, boolean afterComplete,
                         Integer move4h, Integer move24h, BigDecimal efficiency, Boolean stopIn4h, Boolean stopIn24h,
                         boolean backIn4h, boolean backIn24h, Boolean oneRIn4h, Boolean oneRIn24h) {
    }

    /**
     * 撤掉的限价档之后的结局：价格没穿过限价位；穿过了并且止损被打掉；穿过了并且止盈档把仓位平完；
     * 穿过了、走到这段 K 线末尾两头都没了结
     */
    public enum CancelledEnd { NOT_CROSSED, STOPPED, TARGETS_DONE, UNDECIDED }

    /**
     * 没成交就撤掉的限价档，撤单后 24 小时内（没有逐档记录的旧计划，从最后一次见它还挂着的那轮起）怎么走。
     * crossedAt 是价格穿过限价位的那根 5m（正好碰到不算），没穿过为 null。
     * 穿过的：从那一根起按原止损、原止盈档往后走，reachedTargets 是了结之前（没了结就是到这段 K 线末尾）到过几档；
     * 没穿过的：reachedTargets 是这 24 小时里价格到过几档
     */
    public record CancelledLimit(AiTraderPlan plan, PlanEntry entry, BigDecimal limit, BigDecimal stop,
                                 List<TargetRung> targets, long cancelledAt, Long crossedAt, CancelledEnd end, int reachedTargets) {
    }

    /** 一个币在窗口内的 OHLC 与极值时刻；from / to 是实际有 K 线的首根开盘与末根收盘时刻 */
    public record MarketWindow(String symbol, long from, long to, BigDecimal open, BigDecimal high, long highAt,
                               BigDecimal low, long lowAt, BigDecimal close) {
        public BigDecimal lowToHighPct() {
            return high.subtract(low).multiply(BigDecimal.valueOf(100)).divide(low, 2, RoundingMode.HALF_UP);
        }

        /** 首根开盘到末根收盘的涨跌 % */
        public BigDecimal changePct() {
            return close.subtract(open).multiply(BigDecimal.valueOf(100)).divide(open, 2, RoundingMode.HALF_UP);
        }
    }

    public TradeCase build(FuturesPositionDTO pos, AiTraderPlan plan) {
        long openMs = DbTime.msOf(pos.getCreatedAt());
        long openBar = floorBar(openMs);
        long closeBar = floorBar(DbTime.msOf(pos.getUpdatedAt()));
        // 开仓那根到平仓后 24 小时；平仓满 24 小时后这一段不再变
        List<KlineBar> bars = historyStore.load(pos.getSymbol(), KlineHistoryStore.DEFAULT_INTERVAL, openBar, closeBar + AFTER_LONG_MS);
        return new TradeCase(pos, plan, entryCtx(plan), path(pos, plan, bars, openMs, openBar, closeBar));
    }

    /**
     * 一批已平仓位各自持仓期间的路径事实，按仓位编号给。没缓存的按币各取一次 K 线（最早开仓那根到最晚平仓那根），
     * 再按每笔自己的时段切；开仓那根到平仓那根一根不缺的存进缓存，之后不再拉 K 线
     *
     * @param planByPos 这些仓位各自配上的计划
     */
    public Map<Long, Held> held(List<FuturesPositionDTO> positions, Map<FuturesPositionDTO, AiTraderPlan> planByPos) {
        Map<Long, Held> out = new HashMap<>();
        Map<String, List<FuturesPositionDTO>> uncached = new HashMap<>();
        for (FuturesPositionDTO pos : positions) {
            Held cached = heldCache.getIfPresent(pos.getId());
            if (cached != null) {
                out.put(pos.getId(), cached);
            } else {
                uncached.computeIfAbsent(pos.getSymbol(), k -> new ArrayList<>()).add(pos);
            }
        }
        uncached.forEach((symbol, list) -> {
            long from = list.stream().mapToLong(p -> floorBar(DbTime.msOf(p.getCreatedAt()))).min().orElseThrow();
            long to = list.stream().mapToLong(p -> floorBar(DbTime.msOf(p.getUpdatedAt()))).max().orElseThrow() + BAR_MS;
            List<KlineBar> all = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, from, to);
            for (FuturesPositionDTO pos : list) {
                long openMs = DbTime.msOf(pos.getCreatedAt());
                long openBar = floorBar(openMs);
                long closeBar = floorBar(DbTime.msOf(pos.getUpdatedAt()));
                List<KlineBar> bars = all.stream().filter(b -> b.openTime() >= openBar && b.openTime() <= closeBar).toList();
                AiTraderPlan plan = planByPos.get(pos);
                Held held = Held.of(path(pos, plan, bars, openMs, openBar, closeBar), plan);
                if (bars.size() == (closeBar - openBar) / BAR_MS + 1) {
                    heldCache.put(pos.getId(), held);
                }
                out.put(pos.getId(), held);
            }
        });
        return out;
    }

    /**
     * 一批已平仓位各自的 {@link Timing}，按仓位编号给。没缓存的按币各取一次 K 线（最早开仓那根之前 12 小时
     * 到最晚平仓那根之后整 24 小时那根，包住开仓后整 24 小时那根），再按每笔自己的时段切；
     * 要用的几段一根不缺的存进缓存，之后不再拉 K 线
     *
     * @param planByPos 这些仓位各自配上的计划
     */
    public Map<Long, Timing> timing(List<FuturesPositionDTO> positions, Map<FuturesPositionDTO, AiTraderPlan> planByPos) {
        Map<Long, Timing> out = new HashMap<>();
        Map<String, List<FuturesPositionDTO>> uncached = new HashMap<>();
        for (FuturesPositionDTO pos : positions) {
            Timing cached = timingCache.getIfPresent(pos.getId());
            if (cached != null) {
                out.put(pos.getId(), cached);
            } else {
                uncached.computeIfAbsent(pos.getSymbol(), k -> new ArrayList<>()).add(pos);
            }
        }
        uncached.forEach((symbol, list) -> {
            long from = list.stream().mapToLong(p -> floorBar(DbTime.msOf(p.getCreatedAt()))).min().orElseThrow()
                    - REGIME_HALF_MS;
            long to = list.stream().mapToLong(p -> floorBar(DbTime.msOf(p.getUpdatedAt()))).max().orElseThrow()
                    + AFTER_LONG_MS + BAR_MS;
            List<KlineBar> all = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, from, to);
            Map<Long, KlineBar> byOpen = new HashMap<>();
            all.forEach(b -> byOpen.put(b.openTime(), b));
            for (FuturesPositionDTO pos : list) {
                long openBar = floorBar(DbTime.msOf(pos.getCreatedAt()));
                long closeBar = floorBar(DbTime.msOf(pos.getUpdatedAt()));
                List<KlineBar> before = all.stream()
                        .filter(b -> b.openTime() >= openBar - ENTRY_LOOKBACK_BARS * BAR_MS && b.openTime() < openBar).toList();
                List<KlineBar> after = all.stream()
                        .filter(b -> b.openTime() > closeBar && b.openTime() < closeBar + AFTER_LONG_MS).toList();
                Timing timing = timing(pos, planByPos.get(pos), before, after, byOpen, openBar, closeBar);
                // 开仓前 12 小时到开仓后 24 小时那段一根不缺，出场后那段也齐了，才不再变
                long openSide = all.stream()
                        .filter(b -> b.openTime() >= openBar - REGIME_HALF_MS && b.openTime() <= openBar + DIRECTION_MS).count();
                if (timing.afterComplete() && openSide == (REGIME_HALF_MS + DIRECTION_MS) / BAR_MS + 1) {
                    timingCache.put(pos.getId(), timing);
                }
                out.put(pos.getId(), timing);
            }
        });
        return out;
    }

    /**
     * 一笔的 {@link Timing}：before 是开仓那根之前的几根，after 是出场后 24 小时那段里的，byOpen 是这个币取到的全部 5m（按开盘时刻）
     */
    private static Timing timing(FuturesPositionDTO pos, AiTraderPlan plan, List<KlineBar> before, List<KlineBar> after,
                                 Map<Long, KlineBar> byOpen, long openBar, long closeBar) {
        boolean isLong = "LONG".equals(pos.getSide());
        BigDecimal entry = firstFill(plan, pos);
        BigDecimal oneR = dist(entry, originalStop(plan));
        BigDecimal atr = openAtr(plan);
        BigDecimal entryAtr = null;
        if (atr != null && before.size() == ENTRY_LOOKBACK_BARS) {
            BigDecimal distance = isLong
                    ? entry.subtract(before.stream().map(KlineBar::low).min(Comparator.naturalOrder()).orElseThrow())
                    : before.stream().map(KlineBar::high).max(Comparator.naturalOrder()).orElseThrow().subtract(entry);
            entryAtr = distance.divide(atr, 4, RoundingMode.HALF_UP);
        }
        BigDecimal best4h = null;
        BigDecimal best24h = null;
        for (KlineBar b : after) {
            BigDecimal fav = isLong ? b.high() : b.low();
            if (b.openTime() <= closeBar + AFTER_SHORT_MS) {
                best4h = better(best4h, fav, isLong);
            }
            best24h = better(best24h, fav, isLong);
        }
        List<TargetRung> initial = initialTargets(plan);
        return new Timing(entryAtr, best4h != null && reached(initial, best4h, isLong) > 0,
                best24h != null && reached(initial, best24h, isLong) > 0, after.size() == AFTER_BARS,
                move(byOpen, openBar, AFTER_SHORT_MS), move(byOpen, openBar, DIRECTION_MS), efficiency(byOpen, openBar),
                stopTouched(byOpen, openBar, AFTER_SHORT_MS, entry, oneR, isLong),
                stopTouched(byOpen, openBar, DIRECTION_MS, entry, oneR, isLong),
                beyond(best4h, entry, BigDecimal.ZERO, isLong), beyond(best24h, entry, BigDecimal.ZERO, isLong),
                oneR == null ? null : beyond(best4h, entry, oneR, isLong),
                oneR == null ? null : beyond(best24h, entry, oneR, isLong));
    }

    /** 开仓那根之后 ms 那根 5m 的收盘相对开仓那根收盘：高 1、低 −1、一样 0；哪根没有给 null。看法对账（TraderViews）也用它 */
    public static Integer move(Map<Long, KlineBar> byOpen, long openBar, long ms) {
        KlineBar base = byOpen.get(openBar);
        KlineBar later = byOpen.get(openBar + ms);
        return base == null || later == null ? null : later.close().compareTo(base.close());
    }

    /** 开仓那根前后各 12 小时、每隔 1 小时取一个收盘价的路径效率，两位小数；缺一根或一路没动给 null。看法对账（TraderViews）也用它 */
    public static BigDecimal efficiency(Map<Long, KlineBar> byOpen, long openBar) {
        BigDecimal path = BigDecimal.ZERO;
        BigDecimal first = null;
        BigDecimal prev = null;
        for (long at = openBar - REGIME_HALF_MS; at <= openBar + REGIME_HALF_MS; at += HOUR_MS) {
            KlineBar b = byOpen.get(at);
            if (b == null) {
                return null;
            }
            if (prev == null) {
                first = b.close();
            } else {
                path = path.add(b.close().subtract(prev).abs());
            }
            prev = b.close();
        }
        return path.signum() == 0 ? null : prev.subtract(first).abs().divide(path, 2, RoundingMode.HALF_UP);
    }

    /** 开仓那根的下一根起到开仓后整 ms 那根，逆着方向从入场价走出过 1R 没有；没有 1R 或缺一根给 null */
    private static Boolean stopTouched(Map<Long, KlineBar> byOpen, long openBar, long ms, BigDecimal entry, BigDecimal oneR,
                                       boolean isLong) {
        if (oneR == null) {
            return null;
        }
        boolean touched = false;
        for (long at = openBar + BAR_MS; at <= openBar + ms; at += BAR_MS) {
            KlineBar b = byOpen.get(at);
            if (b == null) {
                return null;
            }
            touched |= isLong ? entry.subtract(b.low()).compareTo(oneR) >= 0 : b.high().subtract(entry).compareTo(oneR) >= 0;
        }
        return touched;
    }

    /** 这个最有利价顺着方向离入场价超过 distance 没有（distance 是 0 时要严格越过，不是 0 时到了就算）；没有价算没有 */
    private static boolean beyond(BigDecimal best, BigDecimal entry, BigDecimal distance, boolean isLong) {
        if (best == null) {
            return false;
        }
        BigDecimal moved = isLong ? best.subtract(entry) : entry.subtract(best);
        return distance.signum() == 0 ? moved.signum() > 0 : moved.compareTo(distance) >= 0;
    }

    /** 首批原始止损：首批那一档下单时带的止损；计划上的止损会被加仓换掉，这个不会。没有逐档记录的老计划用计划上的止损 */
    public static BigDecimal originalStop(AiTraderPlan plan) {
        return PlanEntry.read(plan).stream().filter(e -> !e.isAdd()).findFirst().map(PlanEntry::getStop)
                .orElse(plan == null ? null : plan.getStopLossPrice());
    }

    /** 开仓时（首批下单时）写的论点标签，取法见 {@link #opening} */
    public static String openPlayType(AiTraderPlan plan) {
        return opening(plan, PlanEntry::getPlayType, AiTraderPlan::getPlayType);
    }

    /** 开仓时（首批下单时）写的行情判断，取法见 {@link #opening} */
    public static String openMarketState(AiTraderPlan plan) {
        return opening(plan, PlanEntry::getMarketState, AiTraderPlan::getMarketState);
    }

    /**
     * 开仓时写下的一项：加仓会把计划上的换掉，首批那一档自己留着，那一档上记了就用它。
     * 没记的（没有逐档记录、或那一档是老记录）：一档加仓都没有时计划上的就是开仓时的，加过仓的给 null
     */
    private static String opening(AiTraderPlan plan, Function<PlanEntry, String> onEntry, Function<AiTraderPlan, String> onPlan) {
        String written = PlanEntry.read(plan).stream().filter(e -> !e.isAdd()).findFirst().map(onEntry).orElse(null);
        return written != null || added(plan) ? written : onPlan.apply(plan);
    }

    /** 这份计划加过仓没有：有加仓带来的档就算，成没成交计划上的论点、行情判断和看法都已经换成那一次写的 */
    public static boolean added(AiTraderPlan plan) {
        return PlanEntry.read(plan).stream().anyMatch(PlanEntry::isAdd);
    }

    /**
     * 首开时记的 1h ATR：入场上下文里有首开那份就用它；没有的老计划，一档加仓都没有（成没成交都算）时 atr1h 就是首开时的，
     * 有加仓档的 atr1h 是最后一次加仓时抓的，算不出给 null
     */
    private static BigDecimal openAtr(AiTraderPlan plan) {
        JsonNode ctx = entryCtx(plan);
        if (ctx == null) {
            return null;
        }
        if (ctx.has(EntryContext.OPEN_ATR)) {
            return ctx.path(EntryContext.OPEN_ATR).asDecimal(null);
        }
        return PlanEntry.read(plan).stream().anyMatch(PlanEntry::isAdd) ? null : ctx.path("atr1h").asDecimal(null);
    }

    /** 首批最早成交那一档的成交价；没有逐档记录、或首批一档都没成交的用仓位入场价 */
    private static BigDecimal firstFill(AiTraderPlan plan, FuturesPositionDTO pos) {
        return PlanEntry.read(plan).stream()
                .filter(e -> !e.isAdd() && "FILLED".equals(e.getStatus()))
                .min(Comparator.comparing(PlanEntry::getClosedAt))
                .map(PlanEntry::getFilledPrice)
                .orElse(pos.getEntryPrice());
    }

    /** 首批下单时设的止盈档，加仓时改的不算；没有逐档记录的老计划用计划上的止盈档 */
    private static List<TargetRung> initialTargets(AiTraderPlan plan) {
        return PlanEntry.read(plan).stream().filter(e -> !e.isAdd()).findFirst()
                .map(e -> e.getTargets() == null ? List.<TargetRung>of() : e.getTargets())
                .orElseGet(() -> TargetRung.of(plan));
    }

    /** 这个时刻所在那根 5m 的开盘时刻 */
    private static long floorBar(long time) {
        return time - Math.floorMod(time, BAR_MS);
    }

    /**
     * 没成交就撤掉的限价单之后怎么走；那段没 K 线返回 null。
     *
     * @param fromMs 从哪一刻看起：最后一次见它还挂着的那轮。计划是下一轮对账时才归档的，从归档时刻看会漏掉撤单后的头一段
     */
    public CancelledLimit cancelledLimit(AiTraderPlan plan, long fromMs) {
        return cancelledLimit(plan, null, fromMs, plan.getEntryPrice(), plan.getStopLossPrice(), TargetRung.of(plan));
    }

    public CancelledLimit cancelledLimit(AiTraderPlan plan, PlanEntry entry) {
        return cancelledLimit(plan, entry, entry.getClosedAt(), entry.getLimitPrice(),
                entry.getStop(), entry.getTargets() == null ? List.of() : entry.getTargets());
    }

    private CancelledLimit cancelledLimit(AiTraderPlan plan, PlanEntry entry, long fromMs,
                                           BigDecimal limit, BigDecimal stop, List<TargetRung> targets) {
        List<KlineBar> bars = historyStore.load(plan.getSymbol(), KlineHistoryStore.DEFAULT_INTERVAL,
                fromMs, fromMs + AFTER_LONG_MS);
        if (bars.isEmpty()) {
            return null;
        }
        boolean isLong = "LONG".equals(plan.getSide());
        long cancelledAt = entry == null ? plan.getClosedWakeTime() : entry.getClosedAt();
        int cross = 0;
        while (cross < bars.size() && !crosses(bars.get(cross), limit, isLong)) {
            cross++;
        }
        if (cross == bars.size()) {
            BigDecimal best = bars.stream().map(isLong ? KlineBar::high : KlineBar::low)
                    .reduce((a, b) -> better(a, b, isLong)).orElseThrow();
            return new CancelledLimit(plan, entry, limit, stop, targets, cancelledAt, null,
                    CancelledEnd.NOT_CROSSED, reached(targets, best, isLong));
        }
        // 止盈档由近到远，一档一档碰；left 是还没被止盈档平掉的仓位百分比
        List<TargetRung> rungs = targets.stream()
                .sorted(Comparator.comparing(t -> t.price().subtract(limit).abs())).toList();
        int hit = 0;
        BigDecimal left = BigDecimal.valueOf(100);
        boolean stopped = false;
        for (int i = cross; i < bars.size() && left.signum() > 0 && !stopped; i++) {
            KlineBar b = bars.get(i);
            // 每根先看止损；穿过限价位的那一根不数止盈档，那根里先到的是哪头分不清
            stopped = reaches(b, stop, isLong);
            while (!stopped && i > cross && hit < rungs.size() && reaches(b, rungs.get(hit).price(), !isLong)) {
                left = left.subtract(rungs.get(hit).percent());
                hit++;
            }
        }
        CancelledEnd end = stopped ? CancelledEnd.STOPPED
                : left.signum() <= 0 ? CancelledEnd.TARGETS_DONE : CancelledEnd.UNDECIDED;
        return new CancelledLimit(plan, entry, limit, stop, targets, cancelledAt, bars.get(cross).openTime(), end, hit);
    }

    /** 限价单成交要穿过限价：多单要有价低于限价，空单要有价高于，正好等于不算，和模拟盘的限价单一样 */
    private static boolean crosses(KlineBar bar, BigDecimal limit, boolean isLong) {
        return isLong ? bar.low().compareTo(limit) < 0 : bar.high().compareTo(limit) > 0;
    }

    /** 这根的最低价有没有到 price 或更低（down），或者最高价有没有到 price 或更高 */
    private static boolean reaches(KlineBar b, BigDecimal price, boolean down) {
        return down ? b.low().compareTo(price) <= 0 : b.high().compareTo(price) >= 0;
    }

    /** 最有利价到过几档止盈 */
    private static int reached(List<TargetRung> rungs, BigDecimal best, boolean isLong) {
        return (int) rungs.stream()
                .filter(r -> isLong ? best.compareTo(r.price()) >= 0 : best.compareTo(r.price()) <= 0).count();
    }

    /** 计划上的入场上下文 JSON 解析成树；没计划或没存给 null */
    static JsonNode entryCtx(AiTraderPlan plan) {
        return plan == null || plan.getEntryCtxJson() == null ? null : MAPPER.readTree(plan.getEntryCtxJson());
    }

    /** 窗口内该币的 OHLC；没 K 线返回 null。首根和末根之间缺了根的照算 */
    public MarketWindow market(String symbol, long fromMs, long toMs) {
        List<KlineBar> bars = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, fromMs, toMs);
        return bars.isEmpty() ? null : window(symbol, bars);
    }

    /**
     * 窗口内该币的 OHLC，开场白用；没 K 线、首根和末根之间缺了根都返回 null：高低点可能就在缺的那几根里。
     * 头尾没到的不算缺，from / to 写的就是实际的首根和末根
     */
    public MarketWindow unbroken(String symbol, long fromMs, long toMs) {
        List<KlineBar> bars = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, fromMs, toMs);
        boolean whole = !bars.isEmpty()
                && bars.size() == (bars.getLast().openTime() - bars.getFirst().openTime()) / BAR_MS + 1;
        return whole ? window(symbol, bars) : null;
    }

    private static MarketWindow window(String symbol, List<KlineBar> bars) {
        KlineBar hi = bars.stream().max(Comparator.comparing(KlineBar::high)).orElseThrow();
        KlineBar lo = bars.stream().min(Comparator.comparing(KlineBar::low)).orElseThrow();
        return new MarketWindow(symbol, bars.getFirst().openTime(), bars.getLast().openTime() + BAR_MS,
                bars.getFirst().open(), hi.high(), hi.openTime(), lo.low(), lo.openTime(), bars.getLast().close());
    }

    /**
     * 截至 toMs 最近一根收盘的 5m，相对若干时长之前那一刻的涨跌 %，按 lookbacksMs 的顺序；
     * 哪一头的 K 线本地没有，那一格为 null
     */
    public List<BigDecimal> changes(String symbol, long toMs, long... lookbacksMs) {
        long toBar = toMs - Math.floorMod(toMs, BAR_MS);
        long longest = Arrays.stream(lookbacksMs).max().orElse(0);
        Map<Long, BigDecimal> closes = new HashMap<>();
        for (KlineBar b : historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, toBar - longest - BAR_MS, toBar)) {
            closes.put(b.openTime(), b.close());
        }
        BigDecimal last = closes.get(toBar - BAR_MS);
        List<BigDecimal> out = new ArrayList<>();
        for (long lookback : lookbacksMs) {
            BigDecimal ref = closes.get(toBar - lookback - BAR_MS);
            out.add(last == null || ref == null ? null
                    : last.subtract(ref).multiply(BigDecimal.valueOf(100)).divide(ref, 2, RoundingMode.HALF_UP));
        }
        return out;
    }

    private static Path path(FuturesPositionDTO pos, AiTraderPlan plan, List<KlineBar> bars,
                             long openMs, long openBar, long closeBar) {
        if (bars.isEmpty()) {
            return Path.EMPTY;
        }
        boolean isLong = "LONG".equals(pos.getSide());
        BigDecimal entry = pos.getEntryPrice();
        BigDecimal stopDist = dist(entry, originalStop(plan));
        long closeMs = DbTime.msOf(pos.getUpdatedAt());

        List<KlineBar> inTrade = new ArrayList<>();
        List<KlineBar> afterExit = new ArrayList<>();
        // 有利 / 逆向都记成离入场价的差值，价位最后按方向反推
        BigDecimal mfeExc = null;
        Long mfeAt = null;
        BigDecimal maeExc = null;
        Long minToHalfR = null;
        Long minTo1R = null;
        Long firstBackAt = null;
        for (KlineBar b : bars) {
            if (b.openTime() > closeBar) {
                afterExit.add(b);
                continue;
            }
            inTrade.add(b);
            Seen fav = seen(b, pos, isLong, openBar, closeBar, closeMs);
            BigDecimal favExc = isLong ? fav.price().subtract(entry) : entry.subtract(fav.price());
            BigDecimal advExc = isLong ? entry.subtract(b.low()) : b.high().subtract(entry);
            if (mfeExc == null || favExc.compareTo(mfeExc) > 0) {
                mfeExc = favExc;
                mfeAt = fav.at();
            }
            if (maeExc == null || advExc.compareTo(maeExc) > 0) {
                maeExc = advExc;
            }
            if (stopDist != null) {
                long minutes = Math.max(0, (fav.at() - openMs) / 60_000);
                if (minToHalfR == null && favExc.compareTo(stopDist.multiply(new BigDecimal("0.5"))) >= 0) {
                    minToHalfR = minutes;
                }
                if (minTo1R == null && favExc.compareTo(stopDist) >= 0) {
                    minTo1R = minutes;
                }
            }
            // 平仓那一根的收盘在平仓之后，看出场价
            BigDecimal settled = b.openTime() == closeBar ? pos.getClosedPrice() : b.close();
            if (firstBackAt == null && b.openTime() > openBar
                    && (isLong ? settled.compareTo(entry) < 0 : settled.compareTo(entry) > 0)) {
                firstBackAt = b.openTime();
            }
        }
        // 一直没到过入场价的有利一侧：没有浮盈
        if (mfeExc != null && mfeExc.signum() < 0) {
            mfeExc = null;
            mfeAt = null;
        }
        BigDecimal mfe = mfeExc == null ? null : isLong ? entry.add(mfeExc) : entry.subtract(mfeExc);
        BigDecimal mae = maeExc == null ? null : isLong ? entry.subtract(maeExc) : entry.add(maeExc);
        List<TargetRung> initial = initialTargets(plan);
        Integer targetsHit = initial.isEmpty() ? null : mfe == null ? 0 : reached(initial, mfe, isLong);
        // 第一档止盈：计划止盈档里离入场价最近的那一档
        BigDecimal firstTarget = TargetRung.of(plan).stream().map(TargetRung::price)
                .min(Comparator.comparing(p -> p.subtract(entry).abs())).orElse(null);
        return new Path(mfe, mfeAt, frac(mfeExc == null ? null : mfeExc.abs(), stopDist),
                mae, frac(maeExc == null ? null : maeExc.abs(), stopDist),
                minToHalfR, minTo1R, firstBackAt, targetsHit, hourlyBars(inTrade),
                after(afterExit, closeBar, AFTER_SHORT_BARS, pos, firstTarget, isLong),
                after(afterExit, closeBar, AFTER_BARS, pos, firstTarget, isLong));
    }

    /**
     * 出场之后从平仓那一根的下一根起 n 根 5m 的走势，见 {@link After}；这 n 根缺一根给 null
     *
     * @param afterExit   平仓那一根之后的 5m，按开盘先后
     * @param firstTarget 第一档止盈价，没设止盈为 null
     */
    private static After after(List<KlineBar> afterExit, long closeBar, int n, FuturesPositionDTO pos,
                               BigDecimal firstTarget, boolean isLong) {
        List<KlineBar> window = afterExit.stream().filter(b -> b.openTime() <= closeBar + n * BAR_MS).toList();
        if (window.size() < n) {
            return null;
        }
        BigDecimal high = window.stream().map(KlineBar::high).max(Comparator.naturalOrder()).orElseThrow();
        BigDecimal low = window.stream().map(KlineBar::low).min(Comparator.naturalOrder()).orElseThrow();
        BigDecimal exit = pos.getClosedPrice();
        BigDecimal entry = pos.getEntryPrice();
        // 顺着这一单的方向最远到过的价
        BigDecimal best = isLong ? high : low;
        boolean lossExit = isLong ? exit.compareTo(entry) < 0 : exit.compareTo(entry) > 0;
        return new After(pctOfExit(isLong ? exit.subtract(low) : high.subtract(exit), exit),
                pctOfExit(isLong ? high.subtract(exit) : exit.subtract(low), exit),
                lossExit ? reachedPrice(best, entry, isLong) : null,
                firstTarget == null ? null : reachedPrice(best, firstTarget, isLong));
    }

    /** 离出场价的价差是出场价的百分之几，两位小数；没越过出场价（差值是负的）记 0 */
    private static BigDecimal pctOfExit(BigDecimal move, BigDecimal exit) {
        return move.max(BigDecimal.ZERO).multiply(BigDecimal.valueOf(100)).divide(exit, 2, RoundingMode.HALF_UP);
    }

    /** 顺着方向最远到过的价有没有到 price：做多不低于它，做空不高于它 */
    private static boolean reachedPrice(BigDecimal best, BigDecimal price, boolean isLong) {
        return isLong ? best.compareTo(price) >= 0 : best.compareTo(price) <= 0;
    }

    /** 一个价和它出现的时刻 */
    private record Seen(BigDecimal price, long at) {
    }

    /**
     * 持仓期间这一根里一定出现过的最有利价。成交那一根、平仓那一根里分不清先后，只认确定在持仓期间的价：
     * 成交那一根是收盘价（时刻记这根收盘）；平仓那一根是开盘价和出场价里有利的那个；开平在同一根的只有出场价；
     * 其余是整根的极值，时刻记这根开盘
     */
    private static Seen seen(KlineBar b, FuturesPositionDTO pos, boolean isLong, long openBar, long closeBar, long closeMs) {
        boolean first = b.openTime() == openBar;
        boolean last = b.openTime() == closeBar;
        if (last) {
            BigDecimal exit = pos.getClosedPrice();
            boolean exitBetter = first || (isLong ? exit.compareTo(b.open()) >= 0 : exit.compareTo(b.open()) <= 0);
            return exitBetter ? new Seen(exit, closeMs) : new Seen(b.open(), b.openTime());
        }
        if (first) {
            return new Seen(b.close(), b.openTime() + BAR_MS);
        }
        return new Seen(isLong ? b.high() : b.low(), b.openTime());
    }

    private static BigDecimal better(BigDecimal cur, BigDecimal candidate, boolean isLong) {
        if (cur == null) {
            return candidate;
        }
        return isLong ? cur.max(candidate) : cur.min(candidate);
    }

    private static BigDecimal dist(BigDecimal entry, BigDecimal price) {
        if (price == null) {
            return null;
        }
        BigDecimal d = price.subtract(entry).abs();
        return d.signum() == 0 ? null : d;
    }

    private static BigDecimal frac(BigDecimal exc, BigDecimal dist) {
        return exc == null || dist == null ? null : exc.divide(dist, 2, RoundingMode.HALF_UP);
    }

    /** 5m 聚合成 1h：按整点分组，开=组内首根开、高/低=组内极值、收=组内末根收；不足 12 根的组照算 */
    static List<KlineBar> hourlyBars(List<KlineBar> bars) {
        List<KlineBar> out = new ArrayList<>();
        long curHour = -1;
        BigDecimal open = null;
        BigDecimal high = null;
        BigDecimal low = null;
        BigDecimal close = null;
        long closeTime = 0;
        for (KlineBar b : bars) {
            long hour = b.openTime() - Math.floorMod(b.openTime(), 3_600_000L);
            if (hour != curHour) {
                if (curHour >= 0) {
                    out.add(new KlineBar(curHour, closeTime, open, high, low, close, BigDecimal.ZERO));
                }
                curHour = hour;
                open = b.open();
                high = b.high();
                low = b.low();
            } else {
                high = high.max(b.high());
                low = low.min(b.low());
            }
            close = b.close();
            closeTime = b.closeTime();
        }
        if (curHour >= 0) {
            out.add(new KlineBar(curHour, closeTime, open, high, low, close, BigDecimal.ZERO));
        }
        return out;
    }
}
