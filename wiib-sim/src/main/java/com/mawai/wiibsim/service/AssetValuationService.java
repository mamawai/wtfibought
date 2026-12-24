package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.entity.User;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.List;

/**
 * 资产估值统一口径，资产页/每日快照/排行榜/破产判定四处共用。
 */
@Service
@RequiredArgsConstructor
public class AssetValuationService {

    private final CacheService cacheService;
    private final FuturesPositionMapper futuresPositionMapper;

    /**
     * 合约账户权益：余额 + 冻结 + 各持仓估值（{@link #futuresPositionValue}）。
     * AI Trader 的出局判定、时间线上的权益和下单护栏都用这个数，agent 那边不再自己算。
     */
    public BigDecimal futuresEquity(User user) {
        BigDecimal equity = user.getBalance()
                .add(user.getFrozenBalance());
        List<FuturesPosition> open = futuresPositionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                .eq(FuturesPosition::getUserId, user.getId())
                .eq(FuturesPosition::getStatus, "OPEN"));
        for (FuturesPosition fp : open) {
            equity = equity.add(futuresPositionValue(fp, resolveFuturesPrice(fp.getSymbol())));
        }
        return equity;
    }

    /** mark 价优先，现货价兜底；都缺返回 null，由估值函数按"保留保证金跳过浮盈亏"处理。 */
    public BigDecimal resolveFuturesPrice(String symbol) {
        BigDecimal mark = cacheService.getMarkPrice(symbol);
        return mark != null ? mark : cacheService.getCryptoPrice(symbol);
    }

    /**
     * 合约仓位估值。逐仓 = 保证金 + 浮盈亏（保证金已从余额划走，住在仓位里）；
     * 全仓 = 仅浮盈亏（占用制，保证金从没离开余额钱包，再加就重复计钱）。
     * 行情短缺(price=null)时浮盈亏按0。
     */
    public static BigDecimal futuresPositionValue(FuturesPosition fp, BigDecimal markPrice) {
        if (fp.isCross()) {
            return futuresUnrealizedPnl(fp, markPrice);
        }
        if (markPrice == null) {
            return fp.getMargin();
        }
        return fp.getMargin().add(futuresUnrealizedPnl(fp, markPrice));
    }

    /** 未实现盈亏；行情短缺时按 0 计。 */
    public static BigDecimal futuresUnrealizedPnl(FuturesPosition fp, BigDecimal markPrice) {
        if (markPrice == null) {
            return BigDecimal.ZERO;
        }
        return "LONG".equals(fp.getSide())
                ? markPrice.subtract(fp.getEntryPrice()).multiply(fp.getQuantity())
                : fp.getEntryPrice().subtract(markPrice).multiply(fp.getQuantity());
    }

}
