package com.mawai.wiibcommon.cache;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CacheServiceTest {

    @SuppressWarnings("unchecked")
    private static CacheService withRedis(ValueOperations<String, String> valueOps) {
        RedisTemplate<String, Object> redisTemplate = mock(RedisTemplate.class);
        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        return new CacheService(redisTemplate, stringRedisTemplate);
    }

    @Test
    @SuppressWarnings("unchecked")
    void predictionBidAskGoThroughRedis() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        cache.putPredictionQuote(new CacheService.PredictionQuote(1700000000L,
                new BigDecimal("0.54"), new BigDecimal("0.55"), null, new BigDecimal("0.46")));
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("prediction:quote"), json.capture(), any(Duration.class));

        when(valueOps.get("prediction:quote")).thenReturn(json.getValue());
        assertThat(cache.getPredictionAsk(1700000000L, "UP")).isEqualByComparingTo("0.55");
        assertThat(cache.getPredictionBid(1700000000L, "DOWN")).isNull();
        // 快照是上一回合的，这一回合两边都没有报价
        assertThat(cache.getPredictionAsk(1700000300L, "UP")).isNull();
    }

    @Test
    @SuppressWarnings("unchecked")
    void polymarketOpenCloseGoThroughRedis() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        cache.putPolymarketOpenPrice(1700000000L, new BigDecimal("95000"));
        verify(valueOps).set(eq("prediction:openprice:1700000000"), eq("95000"), any(Duration.class));

        when(valueOps.get("prediction:closeprice:1700000000")).thenReturn("95500");
        assertThat(cache.getPolymarketClosePrice(1700000000L)).isEqualByComparingTo("95500");
    }

    @Test
    @SuppressWarnings("unchecked")
    void officialWindowRoundTripsThroughRedisJson() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        cache.putPredictionOfficialWindow(1700000000L, 100L, 200L, 150L, 160L);
        // 捕获真实写入的 JSON，再喂回去回读——验证 record 的序列化/反序列化闭环
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("prediction:window:1700000000"), json.capture(), any(Duration.class));

        when(valueOps.get("prediction:window:1700000000")).thenReturn(json.getValue());
        CacheService.PredictionOfficialWindow w = cache.getPredictionOfficialWindow(1700000000L);
        assertThat(w).isNotNull();
        assertThat(w.windowStart()).isEqualTo(1700000000L);
        assertThat(w.startTimeMs()).isEqualTo(100L);
        assertThat(w.endTimeMs()).isEqualTo(200L);
        assertThat(w.referenceNowMs()).isEqualTo(150L);
        assertThat(w.referenceLocalTimeMs()).isEqualTo(160L);
    }

    /** 换库前 fastjson2 写进 Redis 的串（字段按字母序），换库后还得读得回来 */
    @Test
    @SuppressWarnings("unchecked")
    void fastjson2老串仍能读回() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        when(valueOps.get("prediction:window:1700000000")).thenReturn(
                "{\"endTimeMs\":200,\"referenceLocalTimeMs\":160,\"referenceNowMs\":150,\"startTimeMs\":100,\"windowStart\":1700000000}");
        assertThat(cache.getPredictionOfficialWindow(1700000000L))
                .isEqualTo(new CacheService.PredictionOfficialWindow(1700000000L, 100L, 200L, 150L, 160L));

        when(valueOps.get("market:funding:BTCUSDT"))
                .thenReturn("{\"nextTime\":1700028800000,\"rate\":0.00010000,\"updatedAt\":1700000000000}");
        CacheService.FundingRate rate = cache.getFundingRate("BTCUSDT");
        assertThat(rate.rate()).isEqualTo(new BigDecimal("0.00010000"));
        assertThat(rate.nextTime()).isEqualTo(1700028800000L);
        assertThat(rate.updatedAt()).isEqualTo(1700000000000L);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 资金费率写读保留标度() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        cache.putFundingRate("BTCUSDT", new BigDecimal("-0.00012500"), 1700028800000L, 1700000000000L);
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(eq("market:funding:BTCUSDT"), json.capture(), any(Duration.class));

        when(valueOps.get("market:funding:BTCUSDT")).thenReturn(json.getValue());
        assertThat(cache.getFundingRate("BTCUSDT"))
                .isEqualTo(new CacheService.FundingRate(new BigDecimal("-0.00012500"), 1700028800000L, 1700000000000L));
    }

    @Test
    @SuppressWarnings("unchecked")
    void 合约24h成交额一次取一批_没数和坏值的不放进结果() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

        when(valueOps.multiGet(List.of("market:futures-qv:BTCUSDT", "market:futures-qv:KORUUSDT", "market:futures-qv:XAUUSDT")))
                .thenReturn(Arrays.asList("11823456789.45", null, "oops"));
        assertThat(cache.getFuturesQuoteVolumes(List.of("BTCUSDT", "KORUUSDT", "XAUUSDT")))
                .containsExactly(Map.entry("BTCUSDT", new BigDecimal("11823456789.45")));
    }

    @Test
    @SuppressWarnings("unchecked")
    void btcTwapHistoryGoesThroughZSet() {
        ZSetOperations<String, String> zset = mock(ZSetOperations.class);
        StringRedisTemplate stringRedisTemplate = mock(StringRedisTemplate.class);
        when(stringRedisTemplate.opsForZSet()).thenReturn(zset);
        CacheService cache = new CacheService(mock(RedisTemplate.class), stringRedisTemplate);

        cache.addBtcTwapPoint(1700000000000L, new BigDecimal("95010.25"));
        verify(zset).add("prediction:btctwap:history", "1700000000000:95010.25", 1700000000000.0);
        // 裁掉 6 分钟外的旧点
        verify(zset).removeRangeByScore("prediction:btctwap:history", 0, 1699999640000.0);

        // 页面折线图读 TWAP
        ZSetOperations.TypedTuple<String> tuple =
                new DefaultTypedTuple<>("1700000000000:95010.25", 1700000000000.0);
        when(zset.rangeByScoreWithScores("prediction:btctwap:history", 1699999000000.0, Double.MAX_VALUE))
                .thenReturn(new LinkedHashSet<>(List.of(tuple)));
        List<Map<String, Object>> history = cache.getBtcTwapHistory(1699999000000L);
        assertThat(history).hasSize(1);
        assertThat(history.get(0)).containsEntry("time", 1700000000000L).containsEntry("price", "95010.25");
    }
}
