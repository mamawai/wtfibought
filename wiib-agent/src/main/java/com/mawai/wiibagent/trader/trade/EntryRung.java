package com.mawai.wiibagent.trader.trade;

import org.springframework.ai.tool.annotation.ToolParam;

import java.math.BigDecimal;

/** open_position 的一档入场：数量加限价，不带限价就是市价档 */
public record EntryRung(
        @ToolParam(description = "Quantity in coins") BigDecimal quantity,
        @ToolParam(description = "Limit price; omit for market entry", required = false) BigDecimal limitPrice) {

    /** 下单当场成交的档：市价档，或做多限价不低于现价、做空限价不高于现价的限价档 */
    public boolean fillsAtOnce(BigDecimal mark, boolean isLong) {
        return limitPrice == null || (isLong ? limitPrice.compareTo(mark) >= 0 : limitPrice.compareTo(mark) <= 0);
    }

    /** 入场参照价：当场成交的档按现价，挂着等的限价档按限价 */
    public BigDecimal price(BigDecimal mark, boolean isLong) {
        return fillsAtOnce(mark, isLong) ? mark : limitPrice;
    }

    public String orderType() {
        return limitPrice == null ? "MARKET" : "LIMIT";
    }
}
