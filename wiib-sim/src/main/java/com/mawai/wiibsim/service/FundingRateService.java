package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.cache.CacheService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;

/**
 * 资金费率查询：读 feed 写的（当期费率、下次结算时刻），不打 Binance。
 * 收资金费按期结算，在 {@link FundingSettler}
 */
@Service
@RequiredArgsConstructor
public class FundingRateService {

    private final CacheService cacheService;

    /** 前端查询的返回体；rate 是小数（0.0001 = 0.01%/期），fetchedAt 是 feed 写入时刻，nextTime 是下次结算时刻 */
    public record FundingRateView(String symbol, BigDecimal rate, long fetchedAt, long nextTime) {}

    /** 前端查询：只读 feed 写的；没有合约行情的标的（bStock 等）、feed 停了都返回 null */
    public FundingRateView query(String symbol) {
        CacheService.FundingRate f = cacheService.getFundingRate(symbol);
        return f == null ? null : new FundingRateView(symbol, f.rate(), f.updatedAt(), f.nextTime());
    }
}
