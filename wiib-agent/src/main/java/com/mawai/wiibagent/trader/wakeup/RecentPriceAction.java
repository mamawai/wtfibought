package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static com.mawai.wiibagent.trader.wakeup.MovesWords.MOVES;
import static com.mawai.wiibagent.trader.wakeup.WakeWords.WAKE;

/**
 * 开场白里的【近期走势】：每个币三行数字，代码按本地已收盘的 5m K 线算，窗口都以唤醒时刻之前最后一根已收盘的 5m 为终点；
 * 那一根还没入库（各币的收盘事件前后脚到）就退到它前一根，位置那一行写的收盘时刻跟着是那一根的。
 * 走势：近 6h / 24h / 72h 的净涨跌、高低幅、路径效率（三段都按 1h 一根算）；急拉急砸：近 24h 单根 5m 实体达到这个币波动警报基准阈值的根数，
 * 其中后面 6 根都已收盘的根数，这些里随后 6 根内回吐一半以上的根数和没回吐到一半的根数；位置：最后一根已收盘 5m 的收盘价（带收盘时刻）
 * 在近 12h / 24h / 72h 高低区间里的百分位，1h、4h 的 ATR14 和各自占这个收盘价多少，最近 1h / 3h 涨跌是几倍 1h ATR。
 * 只做计算和成文；那一段 5m 中间缺一根、没取到 ATR、分母是 0 的格写占位，整块取数失败就不出现，不挡唤醒
 */
@Slf4j
@Component
@RequiredArgsConstructor
class RecentPriceAction {

    private static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    private static final long HOUR_MS = 3_600_000L;
    /** 最长那段，72h */
    private static final long LOOKBACK_MS = 72 * HOUR_MS;
    /** 走势的三段各多长 */
    private static final List<Long> SPANS = List.of(6 * HOUR_MS, 24 * HOUR_MS, 72 * HOUR_MS);
    /** 急拉急砸看近多久，每根之后看几根 */
    private static final long SPIKE_MS = 24 * HOUR_MS;
    private static final int SPIKE_FOLLOW = 6;
    /** ATR 写 4 位有效数字 */
    private static final MathContext ATR_DIGITS = new MathContext(4, RoundingMode.HALF_UP);

    private final KlineHistoryStore historyStore;
    /** 1h、4h 的 ATR14 从这里取，和 indicators 工具、开仓回执同一个算法 */
    private final EntryContext entryContext;
    /** 急拉急砸那一行用这个币波动警报现在的基准阈值 */
    private final VolatilitySentinel volatilitySentinel;

    /**
     * 整盘轮的块：和行情快照同样那几个币，不可交易的大盘参考那几行带同样的标注
     *
     * @param wakeTime 唤醒时刻，窗口截到它之前最后一根已收盘的 5m
     * @param now      取 ATR 的此刻
     */
    String board(Collection<String> tradable, long wakeTime, long now) {
        return block(WakeObservation.board(tradable),
                symbol -> tradable.contains(symbol) ? "" : WAKE.referenceTag(), wakeTime, now);
    }

    /** 单币轮的块：这个币，它不是大盘参考时再加一份大盘参考 */
    String single(String symbol, long wakeTime, long now) {
        List<String> symbols = WakeObservation.BENCHMARK.equals(symbol) ? List.of(symbol)
                : List.of(symbol, WakeObservation.BENCHMARK);
        return block(symbols, s -> s.equals(symbol) ? "" : MOVES.benchmarkTag(), wakeTime, now);
    }

    /** 这几个币的块，按给的顺序列，tag 是币码后面的标注；取数失败返回空串 */
    private String block(List<String> symbols, Function<String, String> tag, long wakeTime, long now) {
        try {
            StringBuilder sb = new StringBuilder("\n").append(MOVES.header()).append('\n');
            for (String symbol : symbols) {
                sb.append(rows(symbol, tag.apply(symbol), wakeTime, now));
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("[RecentPriceAction] 近期走势取数失败，本轮不带 symbols={} msg={}", symbols, e.toString());
            return "";
        }
    }

    /** 一个币的三行：走势、急拉急砸（没有波动警报基准阈值的币没有这一行）、位置 */
    private String rows(String symbol, String tag, long wakeTime, long now) {
        long closed = WakeIntervals.align(wakeTime, BAR_MS);
        // 多取前面一根：窗口退一根时最长那段还是齐的
        List<KlineBar> bars = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, closed - LOOKBACK_MS - BAR_MS, closed);
        // 刚收盘那根还没入库、它前一根在：窗口退到前一根为止
        long toBar = !bars.isEmpty() && bars.getLast().openTime() == closed - 2 * BAR_MS ? closed - BAR_MS : closed;
        String none = WAKE.noData();
        List<String> spans = new ArrayList<>();
        for (long span : SPANS) {
            List<KlineBar> w = window(bars, toBar, span);
            spans.add(MOVES.span(span / HOUR_MS,
                    w == null ? none : pct(w.getLast().close().subtract(w.getFirst().open()), w.getFirst().open(), true, none),
                    w == null ? none : pct(high(w).subtract(low(w)), low(w), false, none),
                    w == null ? none : efficiency(w, none)));
        }
        StringBuilder sb = new StringBuilder(MOVES.trend(symbol, tag, String.join(MOVES.spanSep(), spans))).append('\n');
        BigDecimal threshold = volatilitySentinel.baseThreshold(symbol);
        if (threshold != null) {
            List<KlineBar> day = window(bars, toBar, SPIKE_MS);
            int[] spikes = day == null ? null : spikes(day, threshold);
            sb.append(spikes == null
                    ? MOVES.spikes(threshold.toPlainString(), none, none, none, none)
                    : MOVES.spikes(threshold.toPlainString(), String.valueOf(spikes[0]), String.valueOf(spikes[1]),
                            String.valueOf(spikes[2]), String.valueOf(spikes[1] - spikes[2]))).append('\n');
        }
        Map<Long, BigDecimal> closes = new HashMap<>();
        bars.forEach(b -> closes.put(b.openTime(), b.close()));
        BigDecimal price = closes.get(toBar - BAR_MS);
        BigDecimal atr = entryContext.atr14(symbol, "1h", now);
        BigDecimal atr4h = entryContext.atr14(symbol, "4h", now);
        return sb.append(position(bars, closes, price, atr, atr4h, toBar, none)).append('\n').toString();
    }

    /**
     * 位置一行：最后一根已收盘 5m 的收盘价和收盘时刻，这个价在三段区间里的百分位（带那段的最低、最高价）、1h 和 4h 的 ATR14 各自占这个价多少、
     * 最近 1h / 3h 涨跌是几倍 1h ATR 和对应的百分比
     */
    private String position(List<KlineBar> bars, Map<Long, BigDecimal> closes, BigDecimal price, BigDecimal atr,
                            BigDecimal atr4h, long toBar, String none) {
        BigDecimal ref1h = closes.get(toBar - HOUR_MS - BAR_MS);
        BigDecimal ref3h = closes.get(toBar - 3 * HOUR_MS - BAR_MS);
        // 最后一根已收盘 5m 在窗口终点收盘
        return MOVES.position(price == null ? none : Decimals.plain(price), SGT.shortFormat(toBar),
                percentile(price, window(bars, toBar, 12 * HOUR_MS), none), percentile(price, window(bars, toBar, 24 * HOUR_MS), none),
                percentile(price, window(bars, toBar, 72 * HOUR_MS), none),
                atrText(atr, none), atrShare(atr, price, none), atrText(atr4h, none), atrShare(atr4h, price, none),
                changeInAtr(price, ref1h, atr, none), changeInAtr(price, ref3h, atr, none),
                changePct(price, ref1h, none), changePct(price, ref3h, none));
    }

    private static String atrText(BigDecimal atr, String none) {
        return atr == null ? none : atr.round(ATR_DIGITS).stripTrailingZeros().toPlainString();
    }

    /** ATR 占收盘价的百分之几；缺一样写占位 */
    private static String atrShare(BigDecimal atr, BigDecimal price, String none) {
        return atr == null || price == null ? none : pct(atr, price, false, none);
    }

    /** 从 ref 到现价的涨跌是几倍 ATR；缺一样写占位 */
    private static String changeInAtr(BigDecimal price, BigDecimal ref, BigDecimal atr, String none) {
        return price == null || ref == null || atr == null ? none
                : signed(price.subtract(ref).divide(atr, 1, RoundingMode.HALF_UP));
    }

    /** 从 ref 到现价的涨跌百分比；缺一样写占位 */
    private static String changePct(BigDecimal price, BigDecimal ref, String none) {
        return price == null || ref == null ? none : pct(price.subtract(ref), ref, true, none);
    }

    /** [toBar − ms, toBar) 里的 5m；本地缺一根就算不出，给 null */
    private static List<KlineBar> window(List<KlineBar> bars, long toBar, long ms) {
        List<KlineBar> w = bars.stream().filter(b -> b.openTime() >= toBar - ms && b.openTime() < toBar).toList();
        return w.size() == ms / BAR_MS ? w : null;
    }

    /**
     * 路径效率：|末根收盘 − 首根开盘| ÷ 逐根 |收 − 开| 之和。一根是 1h，由 5m 合成，按整点对齐，
     * 窗口头尾不满一根的照算；每根都没动的算不出，写占位
     */
    private static String efficiency(List<KlineBar> w, String none) {
        BigDecimal path = BigDecimal.ZERO;
        long candle = Long.MIN_VALUE;
        BigDecimal open = null;
        BigDecimal close = null;
        for (KlineBar b : w) {
            long at = WakeIntervals.align(b.openTime(), HOUR_MS);
            if (at != candle) {
                if (open != null) {
                    path = path.add(close.subtract(open).abs());
                }
                candle = at;
                open = b.open();
            }
            close = b.close();
        }
        path = path.add(close.subtract(open).abs());
        return path.signum() == 0 ? none
                : w.getLast().close().subtract(w.getFirst().open()).abs().divide(path, 2, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 近 24h 单根 5m 实体（|收 − 开| ÷ 开）达到阈值的根数；其中后面 6 根都已收盘的根数，和这些里随后 6 根内回吐一半以上的根数（没回吐到一半的是两者之差）。
     * 回吐一半：阳线后面有一根最低价到了实体中点或更低，阴线有一根最高价到了实体中点或更高。day 是一根不缺的近 24h
     */
    private static int[] spikes(List<KlineBar> day, BigDecimal thresholdPct) {
        int big = 0;
        int settled = 0;
        int back = 0;
        for (int i = 0; i < day.size(); i++) {
            KlineBar b = day.get(i);
            BigDecimal body = b.close().subtract(b.open()).abs();
            if (body.multiply(BigDecimal.valueOf(100)).compareTo(thresholdPct.multiply(b.open())) < 0) {
                continue;
            }
            big++;
            // 后面 6 根还没收齐的只算进根数
            if (i + SPIKE_FOLLOW >= day.size()) {
                continue;
            }
            settled++;
            boolean up = b.close().compareTo(b.open()) > 0;
            BigDecimal mid = b.open().add(b.close()).divide(BigDecimal.TWO);
            for (int j = i + 1; j <= i + SPIKE_FOLLOW; j++) {
                if (up ? day.get(j).low().compareTo(mid) <= 0 : day.get(j).high().compareTo(mid) >= 0) {
                    back++;
                    break;
                }
            }
        }
        return new int[]{big, settled, back};
    }

    /** 收盘价在这段高低区间里的百分位，0 是最低价、100 是最高价，取整，带上这两个价；那段 5m 不齐（w 为 null）、最高等于最低都算不出，写占位 */
    private static String percentile(BigDecimal price, List<KlineBar> w, String none) {
        if (w == null) {
            return none;
        }
        BigDecimal low = low(w);
        BigDecimal high = high(w);
        BigDecimal span = high.subtract(low);
        return span.signum() == 0 ? none : MOVES.place(price.subtract(low).multiply(BigDecimal.valueOf(100))
                .divide(span, 0, RoundingMode.HALF_UP).toPlainString(), Decimals.plain(low), Decimals.plain(high));
    }

    private static BigDecimal high(List<KlineBar> w) {
        return w.stream().map(KlineBar::high).max(Comparator.naturalOrder()).orElseThrow();
    }

    private static BigDecimal low(List<KlineBar> w) {
        return w.stream().map(KlineBar::low).min(Comparator.naturalOrder()).orElseThrow();
    }

    /** part 是 whole 的百分之几，两位小数带 %，sign 时正数带 +；whole 是 0 算不出，写占位 */
    private static String pct(BigDecimal part, BigDecimal whole, boolean sign, String none) {
        if (whole.signum() == 0) {
            return none;
        }
        BigDecimal v = part.multiply(BigDecimal.valueOf(100)).divide(whole, 2, RoundingMode.HALF_UP);
        return (sign ? signed(v) : v.toPlainString()) + "%";
    }

    private static String signed(BigDecimal v) {
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }
}
