package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibagent.trader.trade.PriceReach;
import com.mawai.wiibcommon.enums.AgentLang;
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

/**
 * 开场白里的【近期走势】：每个币四行数字，代码按本地已收盘的 5m K 线算，窗口都以唤醒时刻之前最后一根已收盘的 5m 为终点。
 * 走势：近 6h / 24h / 72h 的净涨跌、高低幅、路径效率；急拉急砸：近 24h 单根 5m 实体达到这个币波动警报基准阈值的根数，
 * 其中后面 6 根都已收盘的根数，和这些里随后 6 根内回吐一半以上的根数；位置：最后一根已收盘 5m 的收盘价（带收盘时刻）
 * 在近 12h / 24h / 72h 高低区间里的百分位，1h ATR14 和它占这个收盘价多少，最近 1h / 3h 涨跌是几倍 ATR；
 * 够得着：近 7 天从任一根 5m 收盘起，4h、24h 内向上、向下走出 0.5～3 倍 1h ATR 的比例（ATR 按最后那根收盘价折成百分比）。
 * 只做计算和成文；那一段 5m 缺一根、没取到 ATR、分母是 0 的格写占位，整块取数失败就不出现，不挡唤醒
 */
@Slf4j
@Component
@RequiredArgsConstructor
class RecentPriceAction {

    private static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    private static final long HOUR_MS = 3_600_000L;
    /** 一次取多长的 5m：最长那段，够得着那一行的 7 天 */
    private static final long LOOKBACK_MS = PriceReach.RECENT_DAYS * 24 * HOUR_MS;
    /** 够得着那一行看几倍 1h ATR */
    private static final List<BigDecimal> REACH_ATRS = List.of(
            new BigDecimal("0.5"), BigDecimal.ONE, new BigDecimal("1.5"), BigDecimal.TWO, new BigDecimal("3"));
    /** 走势的三段，路径效率各按多长一根算：6h 按 5m、24h 按 15m、72h 按 1h */
    private static final List<Span> SPANS = List.of(
            new Span(6 * HOUR_MS, BAR_MS), new Span(24 * HOUR_MS, 15 * 60_000L), new Span(72 * HOUR_MS, HOUR_MS));
    /** 位置看的三段区间 */
    private static final List<Long> RANGES = List.of(12 * HOUR_MS, 24 * HOUR_MS, 72 * HOUR_MS);
    /** 急拉急砸看近多久，每根之后看几根 */
    private static final long SPIKE_MS = 24 * HOUR_MS;
    private static final int SPIKE_FOLLOW = 6;
    /** 最近这几段的涨跌折成几倍 ATR */
    private static final List<Long> CHANGES = List.of(HOUR_MS, 3 * HOUR_MS);
    /** ATR 写 4 位有效数字 */
    private static final MathContext ATR_DIGITS = new MathContext(4, RoundingMode.HALF_UP);

    private final KlineHistoryStore historyStore;
    /** 1h ATR14 从这里取，和 indicators 工具、开仓时记的同一个算法 */
    private final EntryContext entryContext;
    private final PromptCatalog prompts;
    /** 急拉急砸那一行用这个币波动警报现在的基准阈值 */
    private final VolatilitySentinel volatilitySentinel;

    /** 走势的一段：多长，路径效率按多长一根算 */
    private record Span(long ms, long candleMs) {
    }

    /**
     * 整盘轮的块：和行情快照同样那几个币，不可交易的大盘参考那几行带同样的标注
     *
     * @param wakeTime 唤醒时刻，窗口截到它之前最后一根已收盘的 5m
     * @param now      取 1h ATR 的此刻
     */
    String board(Collection<String> tradable, long wakeTime, long now, AgentLang lang) {
        return block(WakeObservation.board(tradable),
                symbol -> tradable.contains(symbol) ? "" : prompts.get(lang, "trader.wake.referenceTag"), wakeTime, now, lang);
    }

    /** 单币轮的块：这个币，它不是大盘参考时再加一份大盘参考 */
    String single(String symbol, long wakeTime, long now, AgentLang lang) {
        List<String> symbols = WakeObservation.BENCHMARK.equals(symbol) ? List.of(symbol)
                : List.of(symbol, WakeObservation.BENCHMARK);
        return block(symbols, s -> s.equals(symbol) ? "" : prompts.get(lang, "trader.wake.moves.benchmarkTag"),
                wakeTime, now, lang);
    }

    /** 这几个币的块，按给的顺序列，tag 是币码后面的标注；取数失败返回空串 */
    private String block(List<String> symbols, Function<String, String> tag, long wakeTime, long now, AgentLang lang) {
        try {
            StringBuilder sb = new StringBuilder("\n").append(prompts.get(lang, "trader.wake.moves.header")).append('\n');
            for (String symbol : symbols) {
                sb.append(rows(symbol, tag.apply(symbol), wakeTime, now, lang));
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("[RecentPriceAction] 近期走势取数失败，本轮不带 symbols={} msg={}", symbols, e.toString());
            return "";
        }
    }

    /** 一个币的四行：走势、急拉急砸（没有波动警报基准阈值的币没有这一行）、位置、够得着 */
    private String rows(String symbol, String tag, long wakeTime, long now, AgentLang lang) {
        long toBar = WakeIntervals.align(wakeTime, BAR_MS);
        List<KlineBar> bars = historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, toBar - LOOKBACK_MS, toBar);
        String none = prompts.get(lang, "trader.wake.noData");
        List<String> spans = new ArrayList<>();
        for (Span span : SPANS) {
            List<KlineBar> w = window(bars, toBar, span.ms());
            spans.add(prompts.get(lang, "trader.wake.moves.span", Map.of(
                    "hours", span.ms() / HOUR_MS,
                    "net", w == null ? none : pct(w.getLast().close().subtract(w.getFirst().open()), w.getFirst().open(), true, none),
                    "range", w == null ? none : pct(high(w).subtract(low(w)), low(w), false, none),
                    "efficiency", w == null ? none : efficiency(w, span.candleMs(), none))));
        }
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.wake.moves.trend", Map.of(
                "symbol", symbol, "tag", tag, "spans", String.join(prompts.get(lang, "trader.wake.moves.spanSep"), spans))))
                .append('\n');
        BigDecimal threshold = volatilitySentinel.baseThreshold(symbol);
        if (threshold != null) {
            List<KlineBar> day = window(bars, toBar, SPIKE_MS);
            int[] spikes = day == null ? null : spikes(day, threshold);
            sb.append(prompts.get(lang, "trader.wake.moves.spikes", Map.of(
                    "threshold", threshold.toPlainString(),
                    "n", spikes == null ? none : spikes[0],
                    "settled", spikes == null ? none : spikes[1],
                    "back", spikes == null ? none : spikes[2]))).append('\n');
        }
        Map<Long, BigDecimal> closes = new HashMap<>();
        bars.forEach(b -> closes.put(b.openTime(), b.close()));
        BigDecimal price = closes.get(toBar - BAR_MS);
        BigDecimal atr = entryContext.atr14(symbol, "1h", now);
        return sb.append(position(bars, closes, price, atr, toBar, none, lang)).append('\n')
                .append(reach(bars, price, atr, none, lang)).append('\n').toString();
    }

    /**
     * 位置一行：最后一根已收盘 5m 的收盘价和收盘时刻，这个价在三段区间里的百分位、1h ATR14 和它占这个价多少、
     * 最近 1h / 3h 涨跌是几倍 ATR 和对应的百分比
     */
    private String position(List<KlineBar> bars, Map<Long, BigDecimal> closes, BigDecimal price, BigDecimal atr,
                            long toBar, String none, AgentLang lang) {
        Map<String, Object> vars = new HashMap<>();
        vars.put("price", price == null ? none : WatchText.num(price));
        // 最后一根已收盘 5m 在窗口终点收盘
        vars.put("time", BeijingTime.shortFormat(toBar));
        for (long range : RANGES) {
            List<KlineBar> w = window(bars, toBar, range);
            vars.put("p" + range / HOUR_MS, w == null ? none : percentile(price, w, none));
        }
        vars.put("atr", atr == null ? none : atr.round(ATR_DIGITS).stripTrailingZeros().toPlainString());
        vars.put("atrPct", atr == null || price == null ? none : pct(atr, price, false, none));
        for (long lookback : CHANGES) {
            BigDecimal ref = closes.get(toBar - lookback - BAR_MS);
            BigDecimal change = price == null || ref == null ? null : price.subtract(ref);
            vars.put("c" + lookback / HOUR_MS, change == null ? none : pct(change, ref, true, none));
            vars.put("m" + lookback / HOUR_MS, change == null || atr == null ? none
                    : signed(change.divide(atr, 1, RoundingMode.HALF_UP)));
        }
        return prompts.get(lang, "trader.wake.moves.position", vars);
    }

    /**
     * 够得着一行：几倍 1h ATR 按最后一根收盘价折成百分比，近 7 天从任一根 5m 收盘起 4h、24h 内向上、向下走出这么远的比例；
     * 没有收盘价或 ATR、收盘价是 0、或者 K 线不够一个起点，比例写占位
     */
    private String reach(List<KlineBar> bars, BigDecimal price, BigDecimal atr, String none, AgentLang lang) {
        String sep = " / ";
        Map<String, Object> vars = new HashMap<>();
        vars.put("atrs", String.join(sep, REACH_ATRS.stream().map(BigDecimal::toPlainString).toList()));
        if (price == null || atr == null || price.signum() == 0) {
            List.of("pcts", "up4", "down4", "up24", "down24").forEach(k -> vars.put(k, none));
            return prompts.get(lang, "trader.wake.moves.reach", vars);
        }
        List<BigDecimal> fractions = REACH_ATRS.stream().map(k -> atr.multiply(k).divide(price, 8, RoundingMode.HALF_UP)).toList();
        vars.put("pcts", String.join(sep, fractions.stream()
                .map(f -> share(f.movePointRight(2).setScale(2, RoundingMode.HALF_UP), none)).toList()));
        for (int hours : List.of(4, 24)) {
            List<PriceReach.Reach> r = PriceReach.reach(bars, hours, fractions);
            vars.put("up" + hours, String.join(sep, r.stream().map(x -> share(x.upPct(), none)).toList()));
            vars.put("down" + hours, String.join(sep, r.stream().map(x -> share(x.downPct(), none)).toList()));
        }
        return prompts.get(lang, "trader.wake.moves.reach", vars);
    }

    /** 百分数带 %；null（没有起点）写占位 */
    private static String share(BigDecimal pct, String none) {
        return pct == null ? none : pct.toPlainString() + "%";
    }

    /** [toBar − ms, toBar) 里的 5m；本地缺一根就算不出，给 null */
    private static List<KlineBar> window(List<KlineBar> bars, long toBar, long ms) {
        List<KlineBar> w = bars.stream().filter(b -> b.openTime() >= toBar - ms).toList();
        return w.size() == ms / BAR_MS ? w : null;
    }

    /**
     * 路径效率：|末根收盘 − 首根开盘| ÷ 逐根 |收 − 开| 之和。一根按 candleMs 由 5m 合成，按整点对齐，
     * 窗口头尾不满一根的照算；每根都没动的算不出，写占位
     */
    private static String efficiency(List<KlineBar> w, long candleMs, String none) {
        BigDecimal path = BigDecimal.ZERO;
        long candle = Long.MIN_VALUE;
        BigDecimal open = null;
        BigDecimal close = null;
        for (KlineBar b : w) {
            long at = WakeIntervals.align(b.openTime(), candleMs);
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
     * 近 24h 单根 5m 实体（|收 − 开| ÷ 开）达到阈值的根数；其中后面 6 根都已收盘的根数，和这些里随后 6 根内回吐一半以上的根数。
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

    /** 收盘价在这段高低区间里的百分位，0 是最低价、100 是最高价，取整；最高等于最低算不出，写占位 */
    private static String percentile(BigDecimal price, List<KlineBar> w, String none) {
        BigDecimal low = low(w);
        BigDecimal span = high(w).subtract(low);
        return span.signum() == 0 ? none
                : price.subtract(low).multiply(BigDecimal.valueOf(100)).divide(span, 0, RoundingMode.HALF_UP).toPlainString() + "%";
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
