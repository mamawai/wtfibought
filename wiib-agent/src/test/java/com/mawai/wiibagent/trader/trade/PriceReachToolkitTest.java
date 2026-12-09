package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.market.KlineBar;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 够得着的计数和 price_reach 工具：60 根 5m 收盘都是 100，第 30 根最高 102.5、第 55 根最低 98.9，其余高低 100.2 / 99.9。
 * 4h 窗口 48 根，起点 0～11 共 12 个：第 30 根在每个起点的窗口里，第 55 根只在起点 7～11 的窗口里
 */
class PriceReachToolkitTest {

    private static final long T0 = 1_786_000_000_000L;
    private static final long NOW = T0 + 60 * PriceReach.BAR_MS;

    private final PriceReach priceReach = mock(PriceReach.class);
    private final EntryContext entryContext = mock(EntryContext.class);
    private final PriceReachToolkit toolkit = new PriceReachToolkit(priceReach, entryContext);

    {
        toolkit.nowMs = () -> NOW;
    }

    private static List<KlineBar> bars() {
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            long at = T0 + i * PriceReach.BAR_MS;
            bars.add(new KlineBar(at, at + PriceReach.BAR_MS - 1, new BigDecimal("100"),
                    new BigDecimal(i == 30 ? "102.5" : "100.2"), new BigDecimal(i == 55 ? "98.9" : "99.9"),
                    new BigDecimal("100"), BigDecimal.ONE));
        }
        return bars;
    }

    /** 往上 1%、2% 每个起点都到过；往下 1% 只有 5 个起点到过，2% 没有 */
    @Test
    void countsStartsReachingEachDistanceBothWays() {
        List<PriceReach.Reach> r = PriceReach.reach(bars(), 4, List.of(new BigDecimal("0.01"), new BigDecimal("0.02")));

        assertThat(r).containsExactly(new PriceReach.Reach(12, 12, 5), new PriceReach.Reach(12, 12, 0));
    }

    /** 中间缺一根：后面那段跨过缺口的起点不算，只剩缺口前头两个起点 */
    @Test
    void startsWhoseWindowCrossesAGapDoNotCount() {
        List<KlineBar> gapped = bars();
        gapped.remove(50);

        assertThat(PriceReach.reach(gapped, 4, List.of(new BigDecimal("0.01"))))
                .containsExactly(new PriceReach.Reach(2, 2, 0));
    }

    /** 按百分比给距离：默认看 4h、回看 7 天 */
    @Test
    void distanceInPercent() {
        when(priceReach.recentBars("BTCUSDT", 7, NOW)).thenReturn(bars());

        JsonNode out = MAPPER.readTree(toolkit.priceReach("btcusdt", 1.0, null, null, null));

        assertThat(out.path("hours").asInt()).isEqualTo(4);
        assertThat(out.path("distancePct").asDecimal()).isEqualByComparingTo("1");
        assertThat(out.path("starts").asInt()).isEqualTo(12);
        assertThat(out.path("upPct").asDecimal()).isEqualByComparingTo("100");
        assertThat(out.path("downPct").asDecimal()).isEqualByComparingTo("41.7");
        assertThat(out.has("atr1h")).isFalse();
    }

    /** 按 ATR 倍数给：0.5 倍 1h ATR(2) 按最后收盘 100 折成 1%；回看天数夹到 30 */
    @Test
    void distanceInAtrMultiplesUsesTheLastClose() {
        when(priceReach.recentBars("BTCUSDT", 30, NOW)).thenReturn(bars());
        when(entryContext.atr14(eq("BTCUSDT"), eq("1h"), anyLong())).thenReturn(BigDecimal.TWO);

        JsonNode out = MAPPER.readTree(toolkit.priceReach("BTCUSDT", null, 0.5, 4, 99));

        assertThat(out.path("atrMultiple").asDouble()).isEqualTo(0.5);
        assertThat(out.path("lastClose").asDecimal()).isEqualByComparingTo("100");
        assertThat(out.path("distancePct").asDecimal()).isEqualByComparingTo("1");
        assertThat(out.path("downPct").asDecimal()).isEqualByComparingTo("41.7");
    }

    /** 两种距离都传拒掉；本地没有 K 线回不可用 */
    @Test
    void rejectsBothDistancesAndMissingCandles() {
        assertThat(MAPPER.readTree(toolkit.priceReach("BTCUSDT", 1.0, 1.0, null, null)).path("available").asBoolean())
                .isFalse();
        when(priceReach.recentBars("ETHUSDT", 7, NOW)).thenReturn(List.of());
        assertThat(MAPPER.readTree(toolkit.priceReach("ETHUSDT", 1.0, null, null, null)).path("available").asBoolean())
                .isFalse();
    }
}
