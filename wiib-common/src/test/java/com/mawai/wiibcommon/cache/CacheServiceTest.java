package com.mawai.wiibcommon.cache;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.Arrays;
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

    /** 换库前 fastjson2 写进 Redis 的串（字段按字母序），换库后还得读得回来 */
    @Test
    @SuppressWarnings("unchecked")
    void fastjson2老串仍能读回() {
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        CacheService cache = withRedis(valueOps);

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
}
