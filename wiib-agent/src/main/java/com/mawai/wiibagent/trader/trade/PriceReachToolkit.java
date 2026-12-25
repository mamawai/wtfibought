package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.SGT;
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
    static final int DEFAULT_DAYS = 7;
    static final int MAX_DAYS = 30;
    static final double MIN_PCT = 0.05;
    static final double MAX_PCT = 50;
    static final double DEFAULT_ATR_MULTIPLE = 1;
    static final double MIN_ATR_MULTIPLE = 0.1;
    static final double MAX_ATR_MULTIPLE = 20;

    private final PriceReach priceReach;
    /** ATR 倍数那种按 1h ATR14 换成距离，和 indicators 工具 1h 的 atr14 同一个数 */
    private final EntryContext entryContext;

    @Tool(name = "price_reach")
    @Text(zh = """
            用平台本地存的已收盘 5m K线，数最近 lookbackDays 天（默认 7，可传 1~30）里从任意一根 5m 收盘起，
            之后 hours 小时（默认 4，可传 1~72）内价格向上、向下走出某个距离的比例。
            距离二选一：distancePct 直接给百分比（0.05~50），或 atrMultiple 给 1h ATR14 的倍数（0.1~20；两个都不传按 1 倍）；天数、小时数和距离超出范围的都按边界取。
            ATR 倍数按最近一根已收盘 5m 的收盘价折成百分比，每个起点按它自己的收盘价算这么远；两个都传会被拒。
            回包：from / to 是用到的 K线起止（新加坡时间），distancePct 是实际用的距离，传 ATR 倍数时另有 atrMultiple、atr1h、lastClose；
            starts 是起点个数（后面那段 K线一根不缺的才算），upPct / downPct 是这些起点里 hours 小时内最高价到过起点收盘 ×（1 + 距离）、
            最低价到过起点收盘 ×（1 − 距离）的比例（%）。本地没存这个币的 K线，或者按 ATR 倍数算时取不到 1h ATR，available=false。""",
          en = """
            Uses the closed 5m candles stored locally by the platform. Over the last lookbackDays days (default 7, 1-30), starting
            from any 5m close, counts the share of starts where price went up, and went down, by a given distance within the
            next `hours` hours (default 4, 1-72).
            Give the distance one of two ways: distancePct as a percent (0.05-50), or atrMultiple as a multiple of the 1h ATR14
            (0.1-20; 1x when neither is passed); lookbackDays, hours and the distance are clamped to their ranges. An ATR
            multiple is turned into a percent with the latest closed 5m close, and each start measures that percent from its
            own close; passing both is rejected.
            Returns: from / to = the span of candles used (Singapore time); distancePct = the distance actually used, plus
            atrMultiple, atr1h and lastClose when an ATR multiple was passed; starts = the number of starts (only those with no
            candle missing after them count); upPct / downPct = the share (%) of starts whose high within `hours` reached
            start close × (1 + distance), and whose low reached start close × (1 - distance). available=false when no 5m
            candles are stored for the symbol, or when an ATR multiple is used and the 1h ATR is not available.""")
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
        long now = System.currentTimeMillis();
        List<KlineBar> bars = priceReach.recentBars(sym, days, now);
        if (bars.isEmpty()) {
            return error("no local 5m candles for " + sym);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", sym);
        out.put("from", SGT.format(bars.getFirst().openTime()));
        out.put("to", SGT.format(bars.getLast().openTime() + PriceReach.BAR_MS));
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
        PriceReach.Reach r = PriceReach.reach(bars, h, fraction);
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
