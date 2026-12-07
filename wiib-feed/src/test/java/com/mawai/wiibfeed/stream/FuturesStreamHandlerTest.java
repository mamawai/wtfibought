package com.mawai.wiibfeed.stream;

import com.mawai.wiibcommon.broadcast.MarketBroadcaster;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.config.BinanceProperties;
import com.mawai.wiibfeed.WsConnection;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 名单内合约币的行情：miniTicker 帧把最新价连 24h 成交额（q）一起落缓存，标记价帧不带成交额。
 */
class FuturesStreamHandlerTest {

    private final CacheService cacheService = mock(CacheService.class);
    private final FuturesStreamHandler handler = handler();

    private FuturesStreamHandler handler() {
        FuturesStreamHandler h = new FuturesStreamHandler(new BinanceProperties(), mock(StringRedisTemplate.class),
                cacheService, mock(MarketBroadcaster.class), mock(MatchPricePublisher.class), new FundingRateWriter(cacheService));
        h.bind(mock(WsConnection.class));
        return h;
    }

    @Test
    void 最新价帧连24h成交额一起写_标记价帧不写成交额() {
        handler.handle("{\"stream\":\"btcusdt@miniTicker\",\"data\":{\"e\":\"24hrMiniTicker\",\"E\":1700000000500,"
                + "\"s\":\"BTCUSDT\",\"c\":\"63720.10\",\"o\":\"62000.00\",\"h\":\"64000.00\",\"l\":\"61500.00\","
                + "\"v\":\"185000.123\",\"q\":\"11823456789.45\"}}");
        handler.handle("{\"stream\":\"btcusdt@markPrice@1s\",\"data\":{\"e\":\"markPriceUpdate\",\"E\":1700000001000,"
                + "\"s\":\"BTCUSDT\",\"p\":\"63718.00\",\"i\":\"63715.00\",\"P\":\"63719.00\",\"r\":\"0.00010000\",\"T\":1700004800000}}");

        verify(cacheService).setFuturesPrice("BTCUSDT", "63720.10");
        verify(cacheService).setFuturesQuoteVolume("BTCUSDT", "11823456789.45");
        verify(cacheService, times(1)).setFuturesQuoteVolume(anyString(), anyString());
    }
}
