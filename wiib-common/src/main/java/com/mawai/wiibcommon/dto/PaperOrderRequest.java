package com.mawai.wiibcommon.dto;

import java.math.BigDecimal;

/**
 * 建一张纸面单。clientKey 是幂等键：已经有这张就原样返回它。limitPrice 为空是按现价入场；
 * lifeHours 是记下之后几小时到期，为空是 {@link #DEFAULT_LIFE_HOURS}
 */
public record PaperOrderRequest(String clientKey, String symbol, String side, BigDecimal quantity,
                                BigDecimal limitPrice, BigDecimal stopPrice, BigDecimal targetPrice, Integer lifeHours) {

    public static final int DEFAULT_LIFE_HOURS = 24;

    /** 到期时长 ms */
    public static long lifeMs(Integer lifeHours) {
        return (lifeHours == null ? DEFAULT_LIFE_HOURS : lifeHours) * 3_600_000L;
    }
}
