package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.cache.CacheService;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 前端查资金费率：只读 feed 写的当期费率和下次结算时刻，不打 Binance */
class FundingRateServiceTest {

    private final CacheService cache = mock(CacheService.class);
    private final FundingRateService service = new FundingRateService(cache);

    @Test
    void 前端查询读feed写的费率和下次结算时刻() {
        when(cache.getFundingRate("AUSDT")).thenReturn(new CacheService.FundingRate(new BigDecimal("0.0001"), 4_000L, 3_000L));

        assertThat(service.query("AUSDT")).isEqualTo(
                new FundingRateService.FundingRateView("AUSDT", new BigDecimal("0.0001"), 3_000L, 4_000L));
        assertThat(service.query("NOPE")).isNull();
        assertThat(service.query(null)).isNull();
    }
}
