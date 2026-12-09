package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.toolkit.EconCalendarToolkit;
import com.mawai.wiibagent.toolkit.IndicatorToolkit;
import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibcommon.constant.QuantConstants;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibquant.mapper.EconCalendarMapper;
import com.mawai.wiibquant.market.indicator.CryptoIndicatorCalculator;
import com.mawai.wiibquant.market.service.KlineFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 开仓那一刻的上下文快照，写进计划的 entry_ctx_json，复盘按维度对照用。加仓覆盖时整份重新抓、整份覆盖。
 * 字段：orderType / leverage / placedAt（下单时刻 ms）/ hourBj / stopPct 必有；atr1h / stopAtr / adx1h / bollBw1h / eventMin / eventTitle / funding
 * 取不到就缺席（指标固定按 1h，各档 trader 的复盘才能横向比），这些都是最近这一次下单时的。
 * openAtr1h 是首开那一次的 1h ATR：首开时就是 atr1h，加仓覆盖时从旧上下文原样带过来，旧的没有就缺席。
 * 任何外部数据失败只记 warn，不挡下单。开仓回执里按心跳周期算的 ATR（{@link #atr14}）、止损止盈够不够得着（{@link #reach}）也从这里取。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EntryContext {

    /** 找最近一条美国 High 事件的前后范围 */
    static final long EVENT_LOOKAROUND_MS = 12 * 3_600_000L;
    /** 算指标用的根数，与工具层同一窗口 */
    private static final int INDICATOR_BARS = 192;
    /** 首开那一次的 1h ATR 的字段名 */
    public static final String OPEN_ATR = "openAtr1h";

    private final KlineFetcher klineFetcher;
    private final EconCalendarMapper calendarMapper;
    private final BinanceRestClient binanceRestClient;
    private final PriceReach priceReach;

    /**
     * @param covered  这次是加仓覆盖，不是首开
     * @param previous 覆盖前这份计划的入场上下文，没有为 null；首开不看它
     */
    public String capture(String symbol, String orderType, BigDecimal entryRef, BigDecimal stopPrice,
                          int leverage, long nowMs, boolean covered, String previous) {
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("orderType", orderType);
        out.put("leverage", leverage);
        out.put("placedAt", nowMs);
        out.put("hourBj", Instant.ofEpochMilli(nowMs).atZone(BeijingTime.ZONE).getHour());
        BigDecimal stopDist = entryRef.subtract(stopPrice).abs();
        out.put("stopPct", stopDist.multiply(BigDecimal.valueOf(100)).divide(entryRef, 3, RoundingMode.HALF_UP));
        Map<String, Object> hourly = indicators(sym, "1h", nowMs);
        if (hourly.get("atr14") instanceof BigDecimal atr && atr.signum() > 0) {
            out.put("atr1h", atr);
            out.put("stopAtr", stopDist.divide(atr, 2, RoundingMode.HALF_UP));
        }
        // 首开那份 1h ATR：首开就是这次的，加仓覆盖从旧上下文原样带过来，旧的没有就不写
        JsonNode openAtr = covered ? (previous == null ? null : MAPPER.readTree(previous).get(OPEN_ATR)) : out.get("atr1h");
        if (openAtr != null) {
            out.set(OPEN_ATR, openAtr);
        }
        if (hourly.get("adx") instanceof BigDecimal adx) {
            out.put("adx1h", adx);
        }
        if (hourly.get("boll_bandwidth") instanceof BigDecimal bandwidth) {
            out.put("bollBw1h", bandwidth);
        }
        try {
            calendarMapper.selectWindow(nowMs - EVENT_LOOKAROUND_MS, nowMs + EVENT_LOOKAROUND_MS).stream()
                    .filter(r -> EconCalendarToolkit.COUNTRY.equals(r.getCountry()))
                    .min(Comparator.comparingLong(r -> Math.abs(r.getEventTime() - nowMs)))
                    .ifPresent(r -> {
                        out.put("eventMin", (r.getEventTime() - nowMs) / 60_000);
                        out.put("eventTitle", r.getTitle());
                    });
        } catch (Exception e) {
            log.warn("[EntryContext] 日历取不到 msg={}", e.getMessage());
        }
        try {
            String funding = MAPPER.readTree(binanceRestClient.getPremiumIndex(sym)).path("lastFundingRate").asString(null);
            if (funding != null) {
                out.put("funding", funding);
            }
        } catch (Exception e) {
            log.warn("[EntryContext] 资金费取不到 {} msg={}", sym, e.getMessage());
        }
        return MAPPER.writeValueAsString(out);
    }

    /**
     * 开仓回执用：最近 {@value PriceReach#RECENT_DAYS} 天本地 5m 上，从任意一根收盘起 4h、24h 内向上、向下走出各个距离的次数，
     * 按 fractions 的顺序（距离是相对起点收盘的比例）；取不到 K 线给 null，不挡回执
     */
    public PriceReach.Spans reach(String symbol, List<BigDecimal> fractions, long nowMs) {
        try {
            List<KlineBar> bars = priceReach.recentBars(QuantConstants.normalizeSymbolLenient(symbol), PriceReach.RECENT_DAYS, nowMs);
            return bars.isEmpty() ? null
                    : new PriceReach.Spans(PriceReach.reach(bars, 4, fractions), PriceReach.reach(bars, 24, fractions));
        } catch (Exception e) {
            log.warn("[EntryContext] 够得着算不出 {} msg={}", symbol, e.getMessage());
            return null;
        }
    }

    /** 这个周期上刚收盘那根的 ATR14，与 indicators 工具同一窗口同一算法；取不到给 null */
    public BigDecimal atr14(String symbol, String interval, long nowMs) {
        return indicators(QuantConstants.normalizeSymbolLenient(symbol), interval, nowMs).get("atr14") instanceof BigDecimal atr
                && atr.signum() > 0 ? atr : null;
    }

    /** 这个周期上按已收盘 K 线算的全套指标；取不到给空表 */
    private Map<String, Object> indicators(String sym, String interval, long nowMs) {
        try {
            List<KlineBar> bars = KlineBar.closed(klineFetcher.fetch(sym, interval, INDICATOR_BARS), nowMs);
            if (!bars.isEmpty()) {
                return CryptoIndicatorCalculator.calcAll(IndicatorToolkit.toCalcRows(bars));
            }
        } catch (Exception e) {
            log.warn("[EntryContext] {} 指标取不到 {} msg={}", interval, sym, e.getMessage());
        }
        return Map.of();
    }
}
