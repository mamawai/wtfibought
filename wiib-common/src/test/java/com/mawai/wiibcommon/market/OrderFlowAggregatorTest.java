package com.mawai.wiibcommon.market;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OrderFlowAggregatorTest {

    @Test
    @SuppressWarnings("unchecked")
    void computesMetricsFromWindowRecords() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        OrderFlowAggregator agg = new OrderFlowAggregator(redisTemplate);

        long now = System.currentTimeMillis();
        // 1 笔买 100usdt(bm=0) + 1 笔卖 200usdt(bm=1) + 1 笔卖 60000usdt（过大单门槛）
        MapRecord<String, Object, Object> buy = mapRecord("BTCUSDT", now, 100, 1, "0");
        MapRecord<String, Object, Object> sell = mapRecord("BTCUSDT", now, 100, 2, "1");
        MapRecord<String, Object, Object> bigSell = mapRecord("BTCUSDT", now, 100, 600, "1");
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class)))
                .thenReturn(List.of(buy, sell, bigSell));
        // Stream 里留着的最早一条在 10 分钟前，够得到 180 秒的窗口起点
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class), any(Limit.class)))
                .thenReturn(List.of(mapRecord("BTCUSDT", now - 600_000, 100, 1, "0")));

        OrderFlowAggregator.Metrics m = agg.getMetrics("BTCUSDT", 180, OrderFlowAggregator.LARGE_TRADE_USDT);
        assertThat(m).isEqualTo(new OrderFlowAggregator.Metrics(100.0, 60200.0, 0.0, 60000.0, 3, 180));
        // 门槛另给 100 USDT：200 那笔也算大单，100 那笔正好等于门槛不算
        assertThat(agg.getMetrics("BTCUSDT", 180, 100))
                .isEqualTo(new OrderFlowAggregator.Metrics(100.0, 60200.0, 0.0, 60200.0, 3, 180));
    }

    /** 成交密的时候 Stream 留着的最早一条比窗口起点晚：盖住的秒数从那一条算起 */
    @Test
    @SuppressWarnings("unchecked")
    void reportsTheSecondsActuallyCoveredWhenTheStreamIsShorterThanTheWindow() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        OrderFlowAggregator agg = new OrderFlowAggregator(redisTemplate);

        long now = System.currentTimeMillis();
        MapRecord<String, Object, Object> oldest = mapRecord("BTCUSDT", now - 300_000, 100, 1, "0");
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class))).thenReturn(List.of(oldest));
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class), any(Limit.class))).thenReturn(List.of(oldest));

        assertThat(agg.getMetrics("BTCUSDT", 1800, OrderFlowAggregator.LARGE_TRADE_USDT).coveredSeconds()).isBetween(300, 302);
    }

    @Test
    @SuppressWarnings("unchecked")
    void filtersOutRecordsOlderThanWindow() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        OrderFlowAggregator agg = new OrderFlowAggregator(redisTemplate);

        long now = System.currentTimeMillis();
        // 一笔在窗口内、一笔早于 60s 窗口 → 只算窗口内那笔
        MapRecord<String, Object, Object> fresh = mapRecord("BTCUSDT", now, 100, 1, "0");
        MapRecord<String, Object, Object> stale = mapRecord("BTCUSDT", now - 120_000, 100, 5, "1");
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class)))
                .thenReturn(List.of(stale, fresh));
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class), any(Limit.class))).thenReturn(List.of(stale));

        OrderFlowAggregator.Metrics m = agg.getMetrics("BTCUSDT", 60, OrderFlowAggregator.LARGE_TRADE_USDT);
        assertThat(m.tradeCount()).isEqualTo(1);
        assertThat(m.buyUsdt()).isEqualTo(100.0);
        assertThat(m.sellUsdt()).isZero();
    }

    /** 窗口裁剪必须发生在 Redis 服务端：起点是 cutoff 往前 5s，终点开放，否则又变成全量拉取 */
    @Test
    @SuppressWarnings("unchecked")
    void queriesOnlyWindowRangeOnServerSide() {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        StreamOperations<String, Object, Object> streamOps = mock(StreamOperations.class);
        when(redisTemplate.opsForStream()).thenReturn(streamOps);
        when(streamOps.range(eq("market:orderflow:BTCUSDT"), any(Range.class))).thenReturn(List.of());
        OrderFlowAggregator agg = new OrderFlowAggregator(redisTemplate);

        long before = System.currentTimeMillis();
        agg.getMetrics("BTCUSDT", 180, OrderFlowAggregator.LARGE_TRADE_USDT);
        long after = System.currentTimeMillis();

        ArgumentCaptor<Range<String>> captor = ArgumentCaptor.forClass(Range.class);
        verify(streamOps).range(eq("market:orderflow:BTCUSDT"), captor.capture());
        Range<String> range = captor.getValue();

        // 终点必须开放（等价 XRANGE 的 +），封死就取不到最新成交
        assertThat(range.getUpperBound().isBounded()).isFalse();

        // 起点 = (now - 180s - 5s)-0
        String lower = range.getLowerBound().getValue().orElseThrow();
        assertThat(lower).endsWith("-0");
        long lowerMs = Long.parseLong(lower.substring(0, lower.indexOf('-')));
        assertThat(lowerMs).isBetween(before - 185_000, after - 185_000);
    }

    private static MapRecord<String, Object, Object> mapRecord(String symbol, long ts, double p, double q, String bm) {
        Map<Object, Object> m = new LinkedHashMap<>();
        m.put("ts", Long.toString(ts));
        m.put("p", Double.toString(p));
        m.put("q", Double.toString(q));
        m.put("bm", bm);
        return StreamRecords.newRecord().in("market:orderflow:" + symbol).ofMap(m);
    }
}
