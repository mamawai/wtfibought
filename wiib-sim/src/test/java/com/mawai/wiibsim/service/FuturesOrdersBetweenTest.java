package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.entity.FuturesOrder;
import com.mawai.wiibsim.config.FuturesLeverageBracketRegistry;
import com.mawai.wiibsim.config.TradingConfig;
import com.mawai.wiibsim.mapper.FuturesOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.TreeMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** 按时间段取订单：只按创建时刻取的话，之前挂的、这一段里才成交或撤掉的就漏了 */
class FuturesOrdersBetweenTest {

    private static final Long UID = 9L;

    @BeforeAll
    static void initTableInfoCache() {
        // getOrdersBetween 用 LambdaQueryWrapper，脱离 Spring 得手动建 lambda 缓存
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), FuturesOrder.class);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 更新时刻不早于起点_创建时刻早于终点_按id升序() {
        FuturesOrderMapper orderMapper = mock(FuturesOrderMapper.class);
        FuturesQueryService service = new FuturesQueryService(mock(FuturesPositionMapper.class), orderMapper,
                new TradingConfig(), mock(FuturesPositionIndexService.class), mock(FuturesLeverageBracketRegistry.class),
                mock(CrossMarginService.class), new FuturesPrices(mock(CacheService.class)));
        LocalDateTime from = LocalDateTime.of(2026, 12, 22, 13, 0);
        LocalDateTime to = LocalDateTime.of(2026, 12, 22, 21, 0);

        service.getOrdersBetween(UID, PriceTick.toEpochMs(from), PriceTick.toEpochMs(to));

        ArgumentCaptor<LambdaQueryWrapper<FuturesOrder>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(orderMapper).selectList(q.capture());
        assertThat(q.getValue().getTargetSql())
                .isEqualTo("(user_id = ? AND updated_at >= ? AND created_at < ?) ORDER BY id ASC");
        // 参数名是 MPGENVAL1、2、3，按名字排就是占位符的先后
        assertThat(new TreeMap<>(q.getValue().getParamNameValuePairs()).values()).containsExactly(UID, from, to);
    }
}
