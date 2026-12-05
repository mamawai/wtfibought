package com.mawai.wiibagent.i18n;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class CompactNumbersTest {

    private static String shorten(String value) {
        return CompactNumbers.shorten(new BigDecimal(value)).toPlainString();
    }

    /** 最多 8 位有效数字，整数部分不动，尾随零去掉；多出来的位截掉、不进位 */
    @Test
    void 小数写短_整数部分不动() {
        // 尾随零
        assertThat(shorten("471782.05600000")).isEqualTo("471782.05");
        assertThat(shorten("33.60000000")).isEqualTo("33.6");
        assertThat(shorten("51650.00000000")).isEqualTo("51650");
        // 指标算出来的 8 位小数
        assertThat(shorten("829.16571429")).isEqualTo("829.16571");
        assertThat(shorten("-22.59799500")).isEqualTo("-22.597995");
        // 整数部分已经够 8 位：只留整数，不动整数位
        assertThat(shorten("399034886.53669626")).isEqualTo("399034886");
        assertThat(shorten("96258276.61")).isEqualTo("96258276");
        // 本来就不超的原样
        assertThat(shorten("104679.55")).isEqualTo("104679.55");
        assertThat(shorten("0.8522")).isEqualTo("0.8522");
        // 不到 1 的数留 8 位有效数字，不是 8 位小数
        assertThat(shorten("0.00002034")).isEqualTo("0.00002034");
        assertThat(shorten("0.000012345678912")).isEqualTo("0.000012345678");
        assertThat(shorten("0.00000000")).isEqualTo("0");
        // 不进位：持仓量写出来不会比真实的多
        assertThat(shorten("1.66666667")).isEqualTo("1.6666666");
        assertThat(shorten("9999999.99")).isEqualTo("9999999.9");
        assertThat(shorten("-1.66666667")).isEqualTo("-1.6666666");
    }

    /** 只动 JSON 里的小数：整数、字符串里的数、嵌套的数组都照规矩来，键的顺序不变；行里占位的 null 还在原位 */
    @Test
    void 回执里只动小数() {
        String reply = "{\"available\":true,\"positionId\":2635,\"durationMs\":171000000,\"rate\":\"0.00002034\","
                + "\"price\":853.53008962,\"rows\":[[\"2026-12-05 10:00\",44679.50,null,0.00000012],{\"usd\":399034886.53669626}]}";

        assertThat(CompactNumbers.in(reply)).isEqualTo(
                "{\"available\":true,\"positionId\":2635,\"durationMs\":171000000,\"rate\":\"0.00002034\","
                        + "\"price\":853.53008,\"rows\":[[\"2026-12-05 10:00\",44679.5,null,0.00000012],{\"usd\":399034886}]}");
    }

    /** 纯文本的回执不是对象也不是数组：原样 */
    @Test
    void 纯文本回执原样() {
        String receipt = "REJECTED: 限价偏离现价 6.20000000%";

        assertThat(CompactNumbers.in(receipt)).isSameAs(receipt);
    }
}
