package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibquant.mapper.EconCalendarMapper;
import com.mawai.wiibquant.market.service.KlineFetcher;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 开仓上下文快照：三路外部数据各自取不到只缺那个字段，基础字段永远在，不抛异常；日历只认美国的事件。
 */
class EntryContextTest {

    private static final long NOW = 1791542760000L;

    private final KlineFetcher klineFetcher = mock(KlineFetcher.class);
    private final EconCalendarMapper calendarMapper = mock(EconCalendarMapper.class);
    private final BinanceRestClient binance = mock(BinanceRestClient.class);
    private final EntryContext ctx = new EntryContext(klineFetcher, calendarMapper, binance, mock(PriceReach.class));

    private static EconCalendarMapper.Row event(String country, long eventTime, String title) {
        EconCalendarMapper.Row row = new EconCalendarMapper.Row();
        row.setCountry(country);
        row.setEventTime(eventTime);
        row.setTitle(title);
        return row;
    }

    @Test
    void capturesEveryDimensionWhenDataIsThere() {
        when(klineFetcher.fetch(eq("ETHUSDT"), eq("1h"), anyInt())).thenReturn(bars(40));
        // 最近的那条是德国的，不算；只认美国
        when(calendarMapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of(
                event("US", NOW + 5 * 3_600_000L, "FOMC"),
                event("US", NOW + 30 * 60_000L, "CPI"),
                event("DE", NOW + 10 * 60_000L, "Balance of Trade")));
        when(binance.getPremiumIndex("ETHUSDT")).thenReturn("{\"lastFundingRate\":\"0.00010000\"}");

        JsonNode json = MAPPER.readTree(ctx.capture("ETHUSDT", "LIMIT",
                new BigDecimal("2504"), new BigDecimal("2530"), 20, NOW, false, null));

        assertThat(json.path("orderType").asString()).isEqualTo("LIMIT");
        assertThat(json.path("leverage").asInt()).isEqualTo(20);
        assertThat(json.path("placedAt").asLong()).isEqualTo(NOW);
        assertThat(json.path("hourBj").asInt())
                .isEqualTo(Instant.ofEpochMilli(NOW).atZone(BeijingTime.ZONE).getHour());
        assertThat(json.path("stopPct").asDecimal()).isEqualByComparingTo("1.038");
        assertThat(json.path("atr1h").asDecimal()).isPositive();
        // 首开：首开那份 1h ATR 就是这次的
        assertThat(json.get("openAtr1h")).isEqualTo(json.get("atr1h"));
        assertThat(json.path("stopAtr").asDecimal()).isPositive();
        assertThat(json.path("adx1h").isNumber()).isTrue();
        assertThat(json.path("bollBw1h").asDecimal()).isPositive();
        assertThat(json.path("eventMin").asLong()).isEqualTo(30);
        assertThat(json.path("eventTitle").asString()).isEqualTo("CPI");
        assertThat(json.path("funding").asString()).isEqualTo("0.00010000");
    }

    @Test
    void externalFailuresOnlyDropTheirOwnFields() {
        when(klineFetcher.fetch(anyString(), anyString(), anyInt())).thenReturn(List.of());
        when(calendarMapper.selectWindow(anyLong(), anyLong())).thenThrow(new IllegalStateException("db"));
        when(binance.getPremiumIndex(anyString())).thenThrow(new IllegalStateException("451"));

        JsonNode json = MAPPER.readTree(ctx.capture("BTCUSDT", "MARKET",
                new BigDecimal("82106.7"), new BigDecimal("83693"), 80, NOW, false, null));

        assertThat(json.path("orderType").asString()).isEqualTo("MARKET");
        assertThat(json.path("leverage").asInt()).isEqualTo(80);
        assertThat(json.path("stopPct").asDecimal()).isEqualByComparingTo("1.932");
        assertThat(json.has("adx1h")).isFalse();
        assertThat(json.has("atr1h")).isFalse();
        assertThat(json.has("openAtr1h")).isFalse();
        assertThat(json.has("stopAtr")).isFalse();
        assertThat(json.has("eventMin")).isFalse();
        assertThat(json.has("funding")).isFalse();
    }

    /** 加仓覆盖：首开那份 1h ATR 从旧上下文原样带过来，旧上下文里没有、或者没有旧上下文就不写；atr1h 还是这次抓的 */
    @Test
    void addOnCarriesFirstOpenAtrFromPreviousContext() {
        when(klineFetcher.fetch(eq("ETHUSDT"), eq("1h"), anyInt())).thenReturn(bars(40));

        JsonNode carried = MAPPER.readTree(ctx.capture("ETHUSDT", "MARKET", new BigDecimal("2504"), new BigDecimal("2530"),
                20, NOW, true, "{\"atr1h\":15.5,\"openAtr1h\":12.25}"));
        JsonNode missing = MAPPER.readTree(ctx.capture("ETHUSDT", "MARKET", new BigDecimal("2504"), new BigDecimal("2530"),
                20, NOW, true, "{\"atr1h\":15.5}"));
        JsonNode noPrevious = MAPPER.readTree(ctx.capture("ETHUSDT", "MARKET", new BigDecimal("2504"), new BigDecimal("2530"),
                20, NOW, true, null));

        assertThat(carried.path("openAtr1h").asDecimal()).isEqualByComparingTo("12.25");
        assertThat(carried.path("atr1h").asDecimal()).isPositive().isNotEqualByComparingTo("15.5");
        assertThat(missing.has("openAtr1h")).isFalse();
        assertThat(noPrevious.has("openAtr1h")).isFalse();
    }

    /** n 根 1h 合成 K 线，价位在 2500 附近小幅波动，ATR 算得出且为正 */
    private static List<KlineBar> bars(int n) {
        List<KlineBar> out = new ArrayList<>();
        long t = NOW - n * 3_600_000L;
        for (int i = 0; i < n; i++, t += 3_600_000L) {
            BigDecimal base = new BigDecimal(2500 + (i % 5) * 3);
            out.add(new KlineBar(t, t + 3_600_000L - 1, base, base.add(BigDecimal.TEN),
                    base.subtract(BigDecimal.TEN), base.add(BigDecimal.ONE), BigDecimal.valueOf(100)));
        }
        return out;
    }
}
