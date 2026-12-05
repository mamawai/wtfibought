package com.mawai.wiibagent.i18n;

import tools.jackson.core.StreamWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 工具回给模型的 JSON 里，小数写短：最多 {@value #DIGITS} 位有效数字，整数部分不动，尾随零去掉。
 * 交易所和指标算出来的数常带 8 位小数（471782.05600000、829.16571429），多出来的位模型用不上，白占 token。
 * 多出来的位直接截掉、不进位：持仓量、可用额这些数模型会照抄去下单，写出来只能比真实值小，不能大。
 * 整数（编号、笔数、毫秒数）和字符串里的数不碰；不是 JSON 对象或数组的回执（纯文本的交易回执）原样不动。
 */
final class CompactNumbers {

    static final int DIGITS = 8;
    private static final MathContext SIGNIFICANT = new MathContext(DIGITS, RoundingMode.DOWN);
    /** 很小的数也写成普通小数，不写成 1E-7 */
    private static final ObjectWriter PLAIN = MAPPER.writer().with(StreamWriteFeature.WRITE_BIGDECIMAL_AS_PLAIN);

    private CompactNumbers() {
    }

    /** 一条工具回执；JSON 对象或数组就把里面的小数写短，别的原样返回 */
    static String in(String reply) {
        if (reply == null || reply.isEmpty() || (reply.charAt(0) != '{' && reply.charAt(0) != '[')) {
            return reply;
        }
        JsonNode root = MAPPER.readTree(reply);
        shorten(root);
        return PLAIN.writeValueAsString(root);
    }

    private static void shorten(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (String name : List.copyOf(object.propertyNames())) {
                JsonNode child = object.get(name);
                if (child.isBigDecimal()) {
                    object.set(name, DecimalNode.valueOf(shorten(child.decimalValue())));
                } else {
                    shorten(child);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                JsonNode child = array.get(i);
                if (child.isBigDecimal()) {
                    array.set(i, DecimalNode.valueOf(shorten(child.decimalValue())));
                } else {
                    shorten(child);
                }
            }
        }
    }

    /** 整数部分够 8 位就只留整数；不够就小数位留到一共 8 位；不到 1 的数留 8 位有效数字。多出来的位截掉 */
    static BigDecimal shorten(BigDecimal value) {
        if (value.signum() == 0) {
            return BigDecimal.ZERO;
        }
        int integerDigits = value.precision() - value.scale();
        BigDecimal cut = integerDigits <= 0 ? value.round(SIGNIFICANT)
                : value.setScale(Math.max(0, Math.min(value.scale(), DIGITS - integerDigits)), RoundingMode.DOWN);
        BigDecimal stripped = cut.stripTrailingZeros();
        // stripTrailingZeros 会把 100 变成 1E+2，拉回普通写法
        return stripped.scale() < 0 ? stripped.setScale(0) : stripped;
    }
}
