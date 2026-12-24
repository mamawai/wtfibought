package com.mawai.wiibfeed.book;

import com.mawai.wiibcommon.broadcast.MarketBroadcaster;
import com.mawai.wiibcommon.market.DepthStreamCache;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/** 全部币的盘口：depth20 那条连接卡着不推的时候不往外发、也不存；每分钟的存档只存还在推的币 */
class OrderBooksTest {

    /** depth20 的一帧，每侧两档（算得出最小价位才出盘口） */
    private static final String RAW = "{\"b\":[[\"100.0\",\"1\"],[\"99.9\",\"2\"]],\"a\":[[\"100.1\",\"1\"],[\"100.2\",\"2\"]]}";

    @Test
    void 连接超过两秒没来帧_都不发_别的币来了帧就照发() {
        MarketBroadcaster broadcaster = mock(MarketBroadcaster.class);
        DepthStreamCache cache = mock(DepthStreamCache.class);
        OrderBooks books = new OrderBooks(broadcaster, cache);

        long btcAt = System.currentTimeMillis() - OrderBooks.STALE_MS - 1_000;
        books.onTop("BTCUSDT", RAW, btcAt);
        books.publish();
        verify(broadcaster, never()).broadcastDepth(any(), any());
        verify(cache, never()).onLaddersUpdate(any(), any(), anyLong());

        long ethAt = System.currentTimeMillis();
        books.onTop("ETHUSDT", RAW, ethAt);
        books.publish();
        verify(broadcaster).broadcastDepth(eq("BTCUSDT"), any());
        // 广播的那一份同时存给 agent 读，时刻记各自最近一帧的：BTC 那份带着 3 秒前的时刻，agent 读到就当超龄
        verify(cache).onLaddersUpdate(eq("BTCUSDT"), contains("\"ladders\":[{\"step\":\"0.1\""), eq(btcAt));
        verify(cache).onLaddersUpdate(eq("ETHUSDT"), any(), eq(ethAt));
    }

    /** 每分钟的存档：还在推的币存一帧，带它自己最近一帧的时刻；停着没推的、depth20 还没来过的都不存 */
    @Test
    void 存档只存盘口还在推的币() {
        DepthStreamCache cache = mock(DepthStreamCache.class);
        OrderBooks books = new OrderBooks(mock(MarketBroadcaster.class), cache);
        long ethAt = System.currentTimeMillis();
        books.onTop("ETHUSDT", RAW, ethAt);
        books.onTop("BTCUSDT", RAW, ethAt - OrderBooks.STALE_MS - 1_000);
        books.onDiff("SOLUSDT", 0, 10, RAW);

        books.archive();

        verify(cache).archiveLadders(eq("ETHUSDT"), contains("\"ladders\":[{\"step\":\"0.1\""), eq(ethAt));
        verify(cache, never()).archiveLadders(eq("BTCUSDT"), any(), anyLong());
        verify(cache, never()).archiveLadders(eq("SOLUSDT"), any(), anyLong());
    }
}
