package com.mawai.wiibagent.toolkit;

import java.math.BigDecimal;

/** 价、量写成文字 */
public final class Decimals {

    private Decimals() {
    }

    /** 去掉末尾的 0，不用科学计数法；没有值写问号 */
    public static String plain(BigDecimal v) {
        return v == null ? "?" : v.stripTrailingZeros().toPlainString();
    }
}
