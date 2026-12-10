package com.mawai.wiibcommon.dto;

import java.math.BigDecimal;

/**
 * 合约单档风险限额。
 *
 * @param tier          档位编号（1 起）
 * @param notionalFloor 仓位名义价值下界（闭）
 * @param notionalCap   仓位名义价值上界（开）
 * @param maxLeverage   该档允许的最大杠杆
 * @param mmr           维持保证金率
 * @param maintAmount   维持保证金速算数（用于跨档平滑补偿）
 */
public record FuturesBracket(
        int tier,
        BigDecimal notionalFloor,
        BigDecimal notionalCap,
        int maxLeverage,
        BigDecimal mmr,
        BigDecimal maintAmount
) {}
