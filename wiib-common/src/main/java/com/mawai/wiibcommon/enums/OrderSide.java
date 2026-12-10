package com.mawai.wiibcommon.enums;

import lombok.Getter;
import lombok.AllArgsConstructor;

@Getter
@AllArgsConstructor
public enum OrderSide {

    BUY("BUY"),
    SELL("SELL");

    private final String code;
}
