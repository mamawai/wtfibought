package com.mawai.wiibcommon.dto;

import java.math.BigDecimal;

/**
 * 一张纸面单的现状。settled：已经结束，而且没有还在等费率的资金费，结果不会再变。
 * 建单时按实际成交价复核止损没过的不留单：status 是 {@link #REJECTED}、id 为空，entryPrice 是那个成交价
 */
public record PaperOrderView(Long id, String clientKey, String symbol, String side, BigDecimal quantity,
                             BigDecimal limitPrice, BigDecimal stopPrice, BigDecimal targetPrice,
                             String status, String outcome, long createdAtMs, long expireAtMs,
                             BigDecimal entryPrice, BigDecimal entryFee, Long filledAtMs,
                             BigDecimal exitPrice, BigDecimal exitFee, Long closedAtMs,
                             BigDecimal fundingTotal, boolean settled) {

    public static final String REJECTED = "REJECTED";
}
