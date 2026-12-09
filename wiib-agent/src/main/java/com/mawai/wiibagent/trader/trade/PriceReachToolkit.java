package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibcommon.constant.QuantConstants;
import com.mawai.wiibcommon.market.KlineBar;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.function.LongSupplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * price_reach 工具（trader 唤醒挂）：本地已收盘的 5m 上，最近几天从任意一根收盘起，几小时内价格向上、向下各走出某个距离的比例。
 * 距离按百分比或 1h ATR14 的倍数给，二选一；参数都有默认值和上下限
 */
@Component
@RequiredArgsConstructor
public class PriceReachToolkit {

    static final int DEFAULT_HOURS = 4;
    static final int MAX_HOURS = 72;
    static final int DEFAULT_DAYS = PriceReach.RECENT_DAYS;
    static final int MAX_DAYS = 30;
    static final double MIN_PCT = 0.05;
    static final double MAX_PCT = 50;
    static final double DEFAULT_ATR_MULTIPLE = 1;
    static final double MIN_ATR_MULTIPLE = 0.1;
    static final double MAX_ATR_MULTIPLE = 20;

    private final PriceReach priceReach;
    /** ATR 倍数那种按 1h ATR14 换成距离，和 indicators 工具 1h 的 atr14 同一个数 */
    private final EntryContext entryContext;

    /** 墙钟注入点 */
    LongSupplier nowMs = System::currentTimeMillis;

    // 描述在词表 tool.price_reach（见 LocalizedToolCallbacks）
    @Tool(name = "price_reach")
    public String priceReach(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                             @ToolParam(required = false, description = "Distance as a percent of each starting close (0.05-50). Pass this or atrMultiple, not both")
                             Double distancePct,
                             @ToolParam(required = false, description = "Distance as a multiple of the latest 1h ATR14 (0.1-20, default 1 when neither is passed)")
                             Double atrMultiple,
                             @ToolParam(required = false, description = "How many hours after each start to look (1-72, default 4)")
                             Integer hours,
                             @ToolParam(required = false, description = "How many recent days of 5m candles to use (1-30, default 7)")
                             Integer lookbackDays) {
        if (distancePct != null && atrMultiple != null) {
            return error("pass only one of distancePct and atrMultiple");
        }
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        int h = hours == null ? DEFAULT_HOURS : Math.clamp(hours, 1, MAX_HOURS);
        int days = lookbackDays == null ? DEFAULT_DAYS : Math.clamp(lookbackDays, 1, MAX_DAYS);
        long now = nowMs.getAsLong();
        List<KlineBar> bars = priceReach.recentBars(sym, days, now);
        if (bars.isEmpty()) {
            return error("no local 5m candles for " + sym);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", sym);
        out.put("from", BeijingTime.format(bars.getFirst().openTime()));
        out.put("to", BeijingTime.format(bars.getLast().openTime() + PriceReach.BAR_MS));
        out.put("lookbackDays", days);
        out.put("hours", h);
        BigDecimal fraction;
        if (distancePct != null) {
            fraction = BigDecimal.valueOf(Math.clamp(distancePct, MIN_PCT, MAX_PCT)).movePointLeft(2);
        } else {
            double k = atrMultiple == null ? DEFAULT_ATR_MULTIPLE : Math.clamp(atrMultiple, MIN_ATR_MULTIPLE, MAX_ATR_MULTIPLE);
            BigDecimal atr = entryContext.atr14(sym, "1h", now);
            if (atr == null) {
                return error("1h ATR unavailable for " + sym);
            }
            BigDecimal lastClose = bars.getLast().close();
            // 按最近一根收盘价折成比例，各起点都用这个比例
            fraction = atr.multiply(BigDecimal.valueOf(k)).divide(lastClose, 8, RoundingMode.HALF_UP);
            out.put("atrMultiple", k);
            out.put("atr1h", atr);
            out.put("lastClose", lastClose);
        }
        out.put("distancePct", fraction.movePointRight(2).setScale(3, RoundingMode.HALF_UP));
        PriceReach.Reach r = PriceReach.reach(bars, h, List.of(fraction)).getFirst();
        out.put("starts", r.starts());
        out.put("upPct", r.upPct());
        out.put("downPct", r.downPct());
        return MAPPER.writeValueAsString(out);
    }

    private static String error(String reason) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("available", false);
        o.put("reason", reason);
        return MAPPER.writeValueAsString(o);
    }
}
