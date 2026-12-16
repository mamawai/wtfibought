package com.mawai.wiibcommon.dto;

import java.math.BigDecimal;

/**
 * 建一张纸面单。clientKey 是幂等键：已经有这张就原样返回它。limitPrice 为空是按现价入场
 */
public record PaperOrderRequest(String clientKey, String symbol, String side, BigDecimal quantity,
                                BigDecimal limitPrice, BigDecimal stopPrice, BigDecimal targetPrice) {
}
