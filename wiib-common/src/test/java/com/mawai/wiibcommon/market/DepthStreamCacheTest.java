package com.mawai.wiibcommon.market;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;

import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DepthStreamCacheTest {

    @Test
    @SuppressWarnings("unchecked")
    void writesToRedisAndReadsBackWithReceivedTime() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        DepthStreamCache cache = new DepthStreamCache(redisTemplate);

        long now = System.currentTimeMillis();
        cache.onDepthUpdate("BTCUSDT", "{\"bids\":[[1,2]]}", now);
        // 写入：key 带前缀、value 为 "receivedAt|json"、带 TTL
        verify(valueOps).set(eq("market:depth:BTCUSDT"), eq(now + "|{\"bids\":[[1,2]]}"), any(Duration.class));

        // 读回：收到的时刻和 json 拆开
        when(valueOps.get("market:depth:BTCUSDT")).thenReturn(now + "|{\"bids\":[[1,2]]}");
        assertThat(cache.snapshot("BTCUSDT")).isEqualTo(new DepthStreamCache.Snapshot(now, "{\"bids\":[[1,2]]}"));

        // 无数据 → null
        when(valueOps.get("market:depth:ETHUSDT")).thenReturn(null);
        assertThat(cache.snapshot("ETHUSDT")).isNull();
    }

    /** 归并盘口的存档：一帧一个 member、按时刻排，写的时候裁掉 65 分钟以前的；读的时候取离要的那一刻最近的，范围内没有就是 null */
    @Test
    @SuppressWarnings("unchecked")
    void 归并盘口每分钟的存档_写时裁旧_读时取最近一帧() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ZSetOperations<String, String> zsetOps = mock(ZSetOperations.class);
        when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        DepthStreamCache cache = new DepthStreamCache(redisTemplate);
        String key = "market:depth-ladders-history:BTCUSDT";
        long at = 1_794_285_000_000L;

        cache.archiveLadders("BTCUSDT", "{\"bid\":1}", at);
        verify(zsetOps).add(key, at + "|{\"bid\":1}", at);
        verify(zsetOps).removeRangeByScore(key, Double.NEGATIVE_INFINITY, at - 65 * 60_000);
        verify(redisTemplate).expire(key, Duration.ofMinutes(65));

        // 要 at 那一刻的、前后 90 秒：范围里有早 50 秒和晚 20 秒的两帧，取晚 20 秒的
        Set<String> near = new LinkedHashSet<>(List.of((at - 50_000) + "|{\"bid\":1}", (at + 20_000) + "|{\"bid\":2}"));
        when(zsetOps.rangeByScore(key, at - 90_000, at + 90_000)).thenReturn(near);
        assertThat(cache.getArchivedLadders("BTCUSDT", at, 90_000))
                .isEqualTo(new DepthStreamCache.Snapshot(at + 20_000, "{\"bid\":2}"));

        when(zsetOps.rangeByScore(key, at - 90_000, at + 90_000)).thenReturn(Set.of());
        assertThat(cache.getArchivedLadders("BTCUSDT", at, 90_000)).isNull();
    }

    /** 存档读写时 Redis 出错都不往外抛：写的那一帧缺着，读的当作那一刻没存 */
    @Test
    void 归并盘口的存档_Redis出错时写不抛_读回空() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        when(redisTemplate.opsForZSet()).thenThrow(new IllegalStateException("redis down"));
        DepthStreamCache cache = new DepthStreamCache(redisTemplate);

        assertThatCode(() -> cache.archiveLadders("BTCUSDT", "{\"bid\":1}", 1_794_285_000_000L)).doesNotThrowAnyException();
        assertThat(cache.getArchivedLadders("BTCUSDT", 1_794_285_000_000L, 90_000)).isNull();
    }
}
