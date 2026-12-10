package com.mawai.wiibcommon.enums;

import lombok.Getter;
import lombok.AllArgsConstructor;

@Getter
@AllArgsConstructor
public enum OrderType {

    MARKET("MARKET"),
    LIMIT("LIMIT");

    private final String code;
}
