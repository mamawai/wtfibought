package com.mawai.wiibagent.toolkit;

import java.math.BigDecimal;
import java.math.MathContext;

/** 价、量写成文字 */
public final class Decimals {

    /** 按盘口算出来的成交价、均价、标记价留几位有效数字 */
    private static final MathContext PRICE_DIGITS = new MathContext(7);

    private Decimals() {
    }

    /** 去掉末尾的 0，不用科学计数法；没有值写问号 */
    public static String plain(BigDecimal v) {
        return v == null ? "?" : v.stripTrailingZeros().toPlainString();
    }

    /** 成交价、均价、标记价：小数可能很长，只留 7 位有效数字；没有值写问号 */
    public static String price(BigDecimal v) {
        return v == null ? "?" : plain(v.round(PRICE_DIGITS));
    }
}
