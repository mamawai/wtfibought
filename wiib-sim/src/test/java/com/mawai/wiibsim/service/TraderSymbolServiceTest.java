package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.config.BinanceProperties;
import com.mawai.wiibsim.mapper.FuturesPaperOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Set;

import static com.mawai.wiibcommon.market.MarketStreamChannels.TRADER_SYMBOLS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 交易员集合 = 非 feed 币的 OPEN 仓位所在的币 ∪ 还在跑的纸面单所在的币；集合没变不写 Redis。
 */
class TraderSymbolServiceTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final SetOperations<String, String> set = mock(SetOperations.class);
    private final FuturesPositionMapper positionMapper = mock(FuturesPositionMapper.class);
    private final FuturesPaperOrderMapper paperMapper = mock(FuturesPaperOrderMapper.class);

    @Test
    void 集合是非feed币的仓位和纸面单_变了才写() {
        when(redis.opsForSet()).thenReturn(set);
        BinanceProperties props = new BinanceProperties();
        props.setSymbols(List.of("BTCUSDT"));
        props.setCryptoFuturesSymbols(List.of("HYPEUSDT"));
        TraderSymbolService service = new TraderSymbolService(redis, positionMapper, paperMapper, props);
        when(positionMapper.openSymbols()).thenReturn(List.of("BTCUSDT", "HYPEUSDT", "PEPEUSDT"));
        when(paperMapper.liveSymbols()).thenReturn(List.of("SEIUSDT", "BTCUSDT"));
        when(set.members(TRADER_SYMBOLS)).thenReturn(Set.of("DOGSUSDT"));

        service.refresh();

        // feed 的 BTC、HYPE 不进，多的加、少的删
        verify(set).add(TRADER_SYMBOLS, "PEPEUSDT", "SEIUSDT");
        verify(set).remove(TRADER_SYMBOLS, "DOGSUSDT");

        // 没变：只读不写
        when(set.members(TRADER_SYMBOLS)).thenReturn(Set.of("PEPEUSDT", "SEIUSDT"));
        service.refresh();
        verify(set, times(2)).members(TRADER_SYMBOLS);
        verifyNoMoreInteractions(set);
    }
}
