package com.mawai.wiibcommon.enums;

import lombok.Getter;
import lombok.AllArgsConstructor;

/**
 * 订单状态
 */
@Getter
@AllArgsConstructor
public enum OrderStatus {

    PENDING("PENDING"),
    TRIGGERED("TRIGGERED"),
    FILLED("FILLED"),
    CANCELLED("CANCELLED");

    private final String code;
}
