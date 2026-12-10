package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.mawai.wiibcommon.entity.CryptoPosition;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.config.BinanceProperties;
import com.mawai.wiibsim.mapper.CryptoPositionMapper;
import com.mawai.wiibcommon.cache.CacheService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class CryptoPositionService extends ServiceImpl<CryptoPositionMapper, CryptoPosition> {

    private final CacheService cacheService;
    private final BinanceProperties binanceProperties;

    public CryptoPosition findByUserAndSymbol(Long userId, String symbol) {
        return baseMapper.selectOne(new LambdaQueryWrapper<CryptoPosition>()
                .eq(CryptoPosition::getUserId, userId)
                .eq(CryptoPosition::getSymbol, symbol));
    }

    public List<CryptoPosition> getUserPositions(Long userId) {
        return baseMapper.selectList(new LambdaQueryWrapper<CryptoPosition>()
                .eq(CryptoPosition::getUserId, userId)
                .and(w -> w.gt(CryptoPosition::getQuantity, 0)
                        .or()
                        .gt(CryptoPosition::getFrozenQuantity, 0)));
    }

    public void addPosition(Long userId, String symbol, BigDecimal quantity, BigDecimal price) {
        baseMapper.upsertPosition(userId, symbol, quantity, price);
        log.info("用户{}增加crypto持仓 {} 数量{} 价格{}", userId, symbol, quantity, price);
    }

    public void reducePosition(Long userId, String symbol, BigDecimal quantity) {
        int affected = baseMapper.atomicReduceQuantity(userId, symbol, quantity);
        if (affected == 0) {
            throw new BizException(ErrorCode.POSITION_NOT_ENOUGH);
        }
        baseMapper.deleteEmptyPosition(userId, symbol);
    }

    public void freezePosition(Long userId, String symbol, BigDecimal quantity) {
        int affected = baseMapper.atomicFreezePosition(userId, symbol, quantity);
        if (affected == 0) {
            throw new BizException(ErrorCode.POSITION_NOT_ENOUGH);
        }
    }

    public void unfreezePosition(Long userId, String symbol, BigDecimal quantity) {
        int affected = baseMapper.atomicUnfreezePosition(userId, symbol, quantity);
        if (affected == 0) {
            log.warn("解冻crypto持仓失败 用户{} {} 数量{}", userId, symbol, quantity);
        }
    }

    public void deductFrozenPosition(Long userId, String symbol, BigDecimal quantity) {
        int affected = baseMapper.atomicDeductFrozenPosition(userId, symbol, quantity);
        if (affected == 0) {
            throw new BizException(ErrorCode.FROZEN_POSITION_NOT_ENOUGH);
        }
        baseMapper.deleteEmptyPosition(userId, symbol);
    }

    /** 单用户crypto持仓市值（自动从Redis取各币种实时价） */
    public BigDecimal calculateCryptoMarketValue(Long userId) {
        List<CryptoPosition> positions = getUserPositions(userId);
        if (positions.isEmpty()) return BigDecimal.ZERO;
        Map<String, BigDecimal> priceMap = fetchCryptoPriceMap();
        BigDecimal total = BigDecimal.ZERO;
        for (CryptoPosition cp : positions) {
            BigDecimal price = priceMap.get(cp.getSymbol());
            if (price != null) {
                total = total.add(price.multiply(cp.getTotalQuantity()));
            }
        }
        return total.setScale(2, RoundingMode.HALF_UP);
    }

    /** 批量取所有crypto币种实时价格 {symbol -> price}，供排行榜等批量场景 */
    public Map<String, BigDecimal> fetchCryptoPriceMap() {
        // 配置符号 ∪ 实际持仓符号：bStock 等不在配置列表里的持仓也要取到价，否则估值/快照漏算
        java.util.LinkedHashSet<String> symbols = new java.util.LinkedHashSet<>();
        List<String> configured = binanceProperties.getSymbols();
        if (configured != null) symbols.addAll(configured);
        symbols.addAll(baseMapper.listDistinctSymbols());
        if (symbols.isEmpty()) return Collections.emptyMap();
        return cacheService.getCryptoPrices(List.copyOf(symbols));
    }
}
