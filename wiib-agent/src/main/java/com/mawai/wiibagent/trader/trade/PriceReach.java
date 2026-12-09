package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;

/**
 * 波动够得着（纯代码，只给数字）：一段本地已收盘的 5m 上，从每一根收盘起，往后几小时内价格向上、向下各走出某个距离的次数。
 * 距离是相对起点收盘价的比例。开场白【近期走势】、开仓回执、price_reach 工具共用
 */
@Component
@RequiredArgsConstructor
public class PriceReach {

    static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    private static final long DAY_MS = 86_400_000L;
    /** 开场白和开仓回执看最近几天 */
    public static final int RECENT_DAYS = 7;

    private final KlineHistoryStore historyStore;

    /** 起点 starts 个里，往上走出这么远的 up 个、往下的 down 个 */
    public record Reach(int starts, int up, int down) {

        /** 往上的比例（%，一位小数）；没有起点为 null */
        public BigDecimal upPct() {
            return pct(up);
        }

        public BigDecimal downPct() {
            return pct(down);
        }

        private BigDecimal pct(int hits) {
            return starts == 0 ? null
                    : BigDecimal.valueOf(hits * 100L).divide(BigDecimal.valueOf(starts), 1, RoundingMode.HALF_UP);
        }
    }

    /** 同一串距离，4h 内和 24h 内各数一份 */
    public record Spans(List<Reach> in4h, List<Reach> in24h) {
    }

    /** 本地最近 days 天的 5m，截到 nowMs 所在那根之前（都已收盘） */
    public List<KlineBar> recentBars(String symbol, int days, long nowMs) {
        long to = nowMs - Math.floorMod(nowMs, BAR_MS);
        return historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, to - days * DAY_MS, to);
    }

    /** 本地最近 days 天的 5m 上算 {@link #reach}；本地没有 K 线时每个距离都是 0 个起点 */
    public List<Reach> recent(String symbol, int days, int hours, List<BigDecimal> fractions, long nowMs) {
        return reach(recentBars(symbol, days, nowMs), hours, fractions);
    }

    /**
     * 从每一根收盘起，往后 hours 小时那些根（下一根起，一根不缺的才算这个起点）的最高价有没有到起点收盘 ×（1 + 距离），
     * 最低价有没有到起点收盘 ×（1 − 距离）；按 fractions 的顺序给。bars 按开盘时刻排好
     */
    public static List<Reach> reach(List<KlineBar> bars, int hours, List<BigDecimal> fractions) {
        int window = (int) (hours * 3_600_000L / BAR_MS);
        int n = bars.size();
        // 7 天 2016 根、24h 窗口 288 根，内层循环要跑几十万次：先换成 double
        double[] highs = new double[n];
        double[] lows = new double[n];
        for (int i = 0; i < n; i++) {
            highs[i] = bars.get(i).high().doubleValue();
            lows[i] = bars.get(i).low().doubleValue();
        }
        int[] up = new int[fractions.size()];
        int[] down = new int[fractions.size()];
        int starts = 0;
        for (int i = 0; i + window < n; i++) {
            // 往后那一段中间缺了 K 线的起点不算
            if (bars.get(i + window).openTime() - bars.get(i).openTime() != window * BAR_MS) {
                continue;
            }
            double close = bars.get(i).close().doubleValue();
            double high = Double.NEGATIVE_INFINITY;
            double low = Double.POSITIVE_INFINITY;
            for (int j = i + 1; j <= i + window; j++) {
                high = Math.max(high, highs[j]);
                low = Math.min(low, lows[j]);
            }
            starts++;
            for (int k = 0; k < fractions.size(); k++) {
                double d = fractions.get(k).doubleValue();
                if (high >= close * (1 + d)) {
                    up[k]++;
                }
                if (low <= close * (1 - d)) {
                    down[k]++;
                }
            }
        }
        List<Reach> out = new ArrayList<>();
        for (int k = 0; k < fractions.size(); k++) {
            out.add(new Reach(starts, up[k], down[k]));
        }
        return out;
    }
}
