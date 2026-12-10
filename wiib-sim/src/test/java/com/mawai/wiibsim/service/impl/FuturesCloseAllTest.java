package com.mawai.wiibsim.service.impl;

import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibsim.config.FuturesLeverageBracketRegistry;
import com.mawai.wiibsim.config.TradeFilterRegistry;
import com.mawai.wiibsim.config.TradingConfig;
import com.mawai.wiibsim.ledger.LedgerTx;
import com.mawai.wiibsim.mapper.FuturesOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import com.mawai.wiibsim.mapper.UserMapper;
import com.mawai.wiibsim.service.ClosedPositionCleanup;
import com.mawai.wiibsim.service.CrossMarginService;
import com.mawai.wiibsim.service.FuturesPositionIndexService;
import com.mawai.wiibsim.service.FuturesPrices;
import com.mawai.wiibsim.service.FuturesRiskService;
import com.mawai.wiibsim.service.FuturesTradingService;
import com.mawai.wiibsim.service.LimitOrderIndex;
import com.mawai.wiibsim.service.NoBookFillPricer;
import com.mawai.wiibsim.service.UserService;
import com.mawai.wiibsim.util.FairLockRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 一键全平 = 逐个仓位走单仓平仓，平不掉的把原因带回前端。
 * <p>
 * 用 spy 把 closePosition 挡掉：单仓平仓有专门的测试类，这里只钉全平自己的收场。
 */
class FuturesCloseAllTest {

    private static final Long UID = 9L;

    private static final MessageCatalog MESSAGES = new MessageCatalog();

    private FuturesPositionMapper positionMapper;
    private FuturesTradingServiceImpl service;

    @BeforeEach
    void setUp() {
        positionMapper = mock(FuturesPositionMapper.class);
        CacheService cacheService = mock(CacheService.class);
        service = spy(new FuturesTradingServiceImpl(
                mock(UserService.class), mock(UserMapper.class), positionMapper, mock(FuturesOrderMapper.class),
                new TradingConfig(), mock(FairLockRegistry.class), cacheService,
                mock(FuturesPositionIndexService.class), mock(FuturesLeverageBracketRegistry.class),
                mock(CrossMarginService.class), new TradeFilterRegistry(mock(BinanceRestClient.class)),
                MESSAGES, new LedgerTx(new TransactionTemplate(mock(PlatformTransactionManager.class))),
                mock(FuturesRiskService.class), NoBookFillPricer.create(), new FuturesPrices(cacheService),
                new LimitOrderIndex(cacheService), mock(ClosedPositionCleanup.class)));
    }

    private static FuturesPosition position(long id, String symbol) {
        FuturesPosition p = new FuturesPosition();
        p.setId(id);
        p.setSymbol(symbol);
        return p;
    }

    /** 单仓失败不阻断其余；带回前端的原因必须是成文的话，不是词表 key——这条路绕开了全局处理器 */
    @Test
    void 单仓失败_其余照平_原因是成文的话() {
        when(positionMapper.selectList(any())).thenReturn(List.of(position(1L, "BTCUSDT"), position(2L, "ETHUSDT")));
        doThrow(new BizException(ErrorCode.ORDER_PROCESSING))
                .doReturn(new FuturesOrderResponse())
                .when(service).closePosition(eq(UID), any());

        FuturesTradingService.CloseAllResult result = service.closeAllPositions(UID);

        assertThat(result.closedCount()).isEqualTo(1);
        assertThat(result.failures()).containsExactly(
                "BTCUSDT#1: " + MESSAGES.get(AgentLang.ZH, ErrorCode.ORDER_PROCESSING.getMsgKey()));
    }
}
