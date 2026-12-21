package com.mawai.wiibagent.toolkit;
import com.mawai.wiibquant.market.service.KlineFetcher;

import com.mawai.wiibcommon.constant.QuantConstants;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibquant.market.indicator.CryptoIndicatorCalculator;
import com.mawai.wiibquant.market.indicator.KlineStructureCalculator;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * K线与技术指标工具（AI Trader 数据面核心）：原始 OHLCV 是 AI 的眼睛，指标由
 * {@link CryptoIndicatorCalculator} 全套现算，整段路径与关键位由
 * {@link KlineStructureCalculator} 出。三个工具的分工：
 * <ul>
 *   <li>{@code klines} —— 原始 K 线加每根的主动买入量，含还在走的末根（它的 close 就是最新价），让它自己看形态</li>
 *   <li>{@code indicators} —— 刚收盘那根的点状态（RSI/MACD/BOLL/ATR…，周期可以自己传），要的话另带最近至多 48 根各自的收盘价和指标值</li>
 *   <li>{@code kline_structure} —— 整段的路径：摆动点、分段量价、量能密集带</li>
 * </ul>
 * 后两个只按已收盘的 K 线算：唤醒时在走的那根才开了几秒，量比这类数掺进它全是噪声。
 * 三个工具带 endTime 时只用那一刻之前已经收盘的 K 线（见 {@link KlineFetcher}），那一刻所在的那根不算。
 * 三个工具共用 {@link #KLINE_BARS} 同一个窗口，一次网络喂三家（见 {@link KlineFetcher}）。
 * 窗口统一是硬要求，不只是省事：klines 与 kline_structure 的 idx 得能互相索引；
 * 而 ATR 走 Wilder RMA、记忆很长，同一个符号喂不同根数会算出不同的值——
 * 窗口一致，indicators 与 kline_structure 的 atr14 才逐位相同。
 * interval 由 AI 自选——心跳 1h 的 trader 可以主动查 15m/4h 做多周期确认；根数不给它选。
 * <p>
 * 这里只出中性的原始事实与公开标准指标，不替 trader 做任何形态/结构判读——
 * 用户的交易思路是从提示词灌进来的（缠论、道氏、量价各家都有），
 * 代码每多算一层结论就等于替它选了一派，把别派的人挡在门外。
 */
@Component
@RequiredArgsConstructor
public class IndicatorToolkit {

    private static final Set<String> INTERVALS = Set.of("5m", "15m", "1h", "4h", "1d");
    /**
     * 原始K线固定 192 根，不让模型自己报数。两个原因：
     * 一是模型面对"max=N"的描述只会顶格要，报多少全凭当轮心情；
     * 二是根数进缓存键，各报各的就等于各存各的——10 个 trader 同一时刻醒来全部 miss，
     * 而且键都不一样，连"只放一个去拉、其余等它"都并不到一块。
     * 192 覆盖 5m=16h / 15m=2d / 1h=8d / 4h=32d / 1d=192d，够装下市面上大多数体系要看的窗口；
     * 且落在 Binance klines 权重 2 那档（100~499），再往上到 500 跳 5，不划算。
     */
    private static final int KLINE_BARS = 192;
    /** swing 半窗上限：window*2+1 得装得下，192 根理论到 95；卡 50 是不让模型把窗口开到没有 swing 可出 */
    private static final int MAX_SWING_WINDOW = 50;
    /** kline_structure 其余几个参数的上限：都夹在 192 根装得下、回包不至于失控的范围里；均线个数、均线周期、ATR 周期 indicators 也用 */
    private static final int MAX_SEGMENTS = 12;
    private static final int MAX_FOCUS_RADIUS = 10;
    private static final int MAX_TOP_VOLUME = 30;
    private static final int MAX_MA_PERIODS = 4;
    private static final int MAX_MA_PERIOD = 180;
    private static final int MAX_ATR_PERIOD = 100;
    private static final int MAX_VOL_BINS = 96;
    private static final int MAX_SWING_LEVELS = 20;
    /** indicators 另外几个周期的上限：取满窗口（至少 191 根已收盘）都算得出来的值 */
    private static final int MAX_RSI_PERIOD = 100;
    /** MACD 要 慢线+信号线 根 */
    private static final int MAX_MACD_PERIOD = 90;
    private static final int MAX_KDJ_BARS = 100;
    private static final int MAX_KDJ_SMOOTHING = 20;
    /** ADX 要 两倍周期+1 根 */
    private static final int MAX_ADX_PERIOD = 50;
    /** indicators 的序列最多给几根 */
    static final int MAX_SERIES = 48;
    /** indicators 的序列里收盘价那一列的名字 */
    private static final String SERIES_CLOSE = "close";
    /** 三个工具共用的截止时间参数说明 */
    private static final String END_TIME_DESC = """
            Optional window end, "yyyy-MM-dd HH:mm" in UTC+8 (Singapore time): the 192 bars then end with the
            last bar that had closed by that moment; the bar containing that moment is left out. Use it for a past
            stretch (a specific day, around an event). Omit for the latest bars ending now.""";

    private final KlineFetcher klineFetcher;
    /** 墙钟注入点：末根走没走完要测得了 */
    LongSupplier nowMs = System::currentTimeMillis;

    // 本类工具的描述都在词表 tool.<工具名>（见 LocalizedToolCallbacks）
    @Tool(name = "klines")
    public String klines(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                         @ToolParam(description = "Interval: 5m/15m/1h/4h/1d") String interval,
                         @ToolParam(required = false, description = END_TIME_DESC) String endTime,
                         @ToolParam(required = false, description = "Only the most recent this many rows (1-192). Omit for all 192.")
                         Integer last) {
        String err = validateInterval(interval);
        if (err != null) {
            return error(err);
        }
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        // 取数还是整段 192 根（和另外两个工具共用缓存），last 只管给出去几行
        List<KlineBar> bars = klineFetcher.fetch(sym, interval, KLINE_BARS, endTimeMs(endTime));
        if (bars.isEmpty()) {
            return error("kline data unavailable");
        }
        return toCompactRows(last == null ? bars
                : bars.subList(Math.max(0, bars.size() - Math.clamp(last, 1, KLINE_BARS)), bars.size()));
    }

    @Tool(name = "indicators")
    public String indicators(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                             @ToolParam(description = "Interval: 5m/15m/1h/4h/1d") String interval,
                             @ToolParam(required = false, description = END_TIME_DESC) String endTime,
                             @ToolParam(required = false, description = """
                                     Number of most recent closed bars (1-48) to also return the close and each numeric
                                     indicator's value on, oldest first. Omit for the last closed bar only.""")
                             Integer series,
                             @ToolParam(required = false, description = """
                                     Column names the series keeps: close and the indicator fields; all of them when omitted.
                                     An unknown name returns an error listing the available ones.""")
                             List<String> fields,
                             @ToolParam(required = false, description = "Simple moving average periods, 1 to 4 of them, each 2-180 (default [7, 25, 99]); fields ma<period>")
                             List<Integer> maPeriods,
                             @ToolParam(required = false, description = "Exponential moving average periods, 1 to 4 of them, each 2-180 (default [12, 20, 26]); fields ema<period>")
                             List<Integer> emaPeriods,
                             @ToolParam(required = false, description = "RSI period, Wilder RMA (2-100, default 14); field rsi<period>")
                             Integer rsiPeriod,
                             @ToolParam(required = false, description = "MACD [fast, slow, signal], each 2-90 with fast below slow (default [12, 26, 9])")
                             List<Integer> macdPeriods,
                             @ToolParam(required = false, description = "Bollinger band period (2-180, default 20)")
                             Integer bollPeriod,
                             @ToolParam(required = false, description = "How many standard deviations the Bollinger bands sit from the middle (0.5-5, default 2)")
                             Double bollStdDev,
                             @ToolParam(required = false, description = "ATR period, Wilder RMA (2-100, default 14); field atr<period>")
                             Integer atrPeriod,
                             @ToolParam(required = false, description = "KDJ [RSV bars, K smoothing, D smoothing]: RSV bars 2-100, each smoothing 1-20 (default [9, 3, 3])")
                             List<Integer> kdjPeriods,
                             @ToolParam(required = false, description = "ADX and plus_di/minus_di period (2-50, default 14)")
                             Integer adxPeriod,
                             @ToolParam(required = false, description = "Averaging period of volume_ma, volume_ratio and obv_ma (2-180, default 20); fields volume_ma<period>, obv_ma<period>")
                             Integer volumePeriod) {
        String err = validateInterval(interval);
        if (err != null) {
            return error(err);
        }
        CryptoIndicatorCalculator.Periods periods;
        try {
            periods = periods(maPeriods, emaPeriods, rsiPeriod, macdPeriods, bollPeriod, bollStdDev, atrPeriod,
                    kdjPeriods, adxPeriod, volumePeriod);
        } catch (IllegalArgumentException e) {
            return error(e.getMessage());
        }
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        List<KlineBar> bars = KlineBar.closed(klineFetcher.fetch(sym, interval, KLINE_BARS, endTimeMs(endTime)), nowMs.getAsLong());
        if (bars.isEmpty()) {
            return error("kline data unavailable");
        }
        List<BigDecimal[]> rows = toCalcRows(bars);
        Map<String, Object> last = CryptoIndicatorCalculator.calcAll(rows, periods);
        // 已收盘的不到 30 根，连末根都算不出：整份只回这一句
        if (last.containsKey("error")) {
            return error("fewer than 30 closed bars, indicators cannot be computed");
        }
        // 末根是哪一根：它的开盘时刻，和序列、klines 的 time 同一种写法
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("time", SGT.format(bars.getLast().openTime()));
        out.putAll(last);
        if (series == null) {
            return MAPPER.writeValueAsString(out);
        }
        List<Map<String, BigDecimal>> points = CryptoIndicatorCalculator.calcSeries(rows, Math.clamp(series, 1, MAX_SERIES), periods);
        // 序列里能要的列：收盘价，加各指标。time 点不点都带
        List<String> columns = new ArrayList<>(List.of(SERIES_CLOSE));
        columns.addAll(points.getLast().keySet());
        List<String> unknown = fields == null ? List.of()
                : fields.stream().filter(f -> !"time".equals(f) && !columns.contains(f)).toList();
        if (!unknown.isEmpty()) {
            return error("unknown series fields " + unknown + ", available: " + columns);
        }
        out.put("series", seriesColumns(bars.subList(bars.size() - points.size(), bars.size()), points, fields));
        return MAPPER.writeValueAsString(out);
    }

    /**
     * 序列成列：time 一列（那根 K 线的开盘时刻，新加坡时间）、close 一列（那根的收盘价）加各指标一列，旧在前；
     * fields 给了就只留这几个（time 总在）。某一根算不出的字段（根数不够 99 时的 ma99）那一格是 null，各列照样对齐
     *
     * @param bars 序列里的那几根 K 线，和 points 一一对应
     */
    private static ObjectNode seriesColumns(List<KlineBar> bars, List<Map<String, BigDecimal>> points, List<String> fields) {
        ObjectNode out = MAPPER.createObjectNode();
        ArrayNode time = out.putArray("time");
        bars.forEach(b -> time.add(SGT.format(b.openTime())));
        if (kept(fields, SERIES_CLOSE)) {
            ArrayNode close = out.putArray(SERIES_CLOSE);
            bars.forEach(b -> close.add(plain(b.close())));
        }
        for (String field : points.getLast().keySet()) {
            if (kept(fields, field)) {
                ArrayNode column = out.putArray(field);
                points.forEach(p -> column.add(p.get(field)));
            }
        }
        return out;
    }

    /** 序列里这一列留不留：没点名就全留 */
    private static boolean kept(List<String> fields, String column) {
        return fields == null || fields.isEmpty() || fields.contains(column);
    }

    /** 模型传的指标周期，没传的用默认；越界抛出，原因里写着范围 */
    private static CryptoIndicatorCalculator.Periods periods(List<Integer> ma, List<Integer> ema, Integer rsi,
                                                            List<Integer> macd, Integer boll, Double bollStdDev,
                                                            Integer atr, List<Integer> kdj, Integer adx, Integer volume) {
        CryptoIndicatorCalculator.Periods d = CryptoIndicatorCalculator.Periods.defaults();
        return new CryptoIndicatorCalculator.Periods(
                periodList("maPeriods", ma, d.ma()),
                periodList("emaPeriods", ema, d.ema()),
                period("rsiPeriod", rsi, d.rsi(), MAX_RSI_PERIOD),
                orDefault("macdPeriods", macd, d.macd(),
                        v -> v.size() == 3 && within(v, 2, MAX_MACD_PERIOD) && v.get(0) < v.get(1),
                        "[fast, slow, signal], each 2-" + MAX_MACD_PERIOD + " with fast below slow"),
                period("bollPeriod", boll, d.boll(), MAX_MA_PERIOD),
                orDefault("bollStdDev", bollStdDev, d.bollStdDev(), v -> v >= 0.5 && v <= 5, "0.5-5"),
                period("atrPeriod", atr, d.atr(), MAX_ATR_PERIOD),
                orDefault("kdjPeriods", kdj, d.kdj(),
                        v -> v.size() == 3 && within(v.subList(0, 1), 2, MAX_KDJ_BARS) && within(v.subList(1, 3), 1, MAX_KDJ_SMOOTHING),
                        "[RSV bars, K smoothing, D smoothing], RSV bars 2-" + MAX_KDJ_BARS + " and each smoothing 1-" + MAX_KDJ_SMOOTHING),
                period("adxPeriod", adx, d.adx(), MAX_ADX_PERIOD),
                period("volumePeriod", volume, d.volume(), MAX_MA_PERIOD));
    }

    /** 单个周期：2 到 max */
    private static int period(String name, Integer value, int dflt, int max) {
        return orDefault(name, value, dflt, v -> v >= 2 && v <= max, "2-" + max);
    }

    /** 均线周期表：1 到 4 个，每个 2~180 */
    private static List<Integer> periodList(String name, List<Integer> values, List<Integer> dflt) {
        return orDefault(name, values, dflt, v -> v.size() <= MAX_MA_PERIODS && within(v, 2, MAX_MA_PERIOD),
                "1-" + MAX_MA_PERIODS + " periods, each 2-" + MAX_MA_PERIOD);
    }

    /** 没传（或空表）用默认；传了不合要求不替它改值，抛出说明 rule */
    private static <T> T orDefault(String name, T value, T dflt, Predicate<T> ok, String rule) {
        if (value == null || value instanceof List<?> list && list.isEmpty()) {
            return dflt;
        }
        if (!ok.test(value)) {
            throw new IllegalArgumentException(name + " must be " + rule + ", got " + value);
        }
        return value;
    }

    private static boolean within(List<Integer> values, int min, int max) {
        return values.stream().allMatch(v -> v >= min && v <= max);
    }

    @Tool(name = "kline_structure")
    public String klineStructure(
            @ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
            @ToolParam(description = "Interval: 5m/15m/1h/4h/1d") String interval,
            @ToolParam(required = false, description = """
                    Swing half-window in bars (default 6). Smaller = more and finer turns;
                    larger = only the major ones.""")
            Integer swingWindow,
            @ToolParam(required = false, description = """
                    Recent-window size (default 20): drives the volume/volatility ratios and how many
                    candles focus_bars.last carries.""")
            Integer lastN,
            @ToolParam(required = false, description = """
                    Include focus_bars — raw candles for the last N plus those around the high /
                    low / max-volume bar (default true). Pass false if you already called klines.""")
            Boolean includeBars,
            @ToolParam(required = false, description = """
                    Include segments_swing — per-leg price and volume between consecutive swing points
                    (default false). It is the largest block of the output, a little under half.""")
            Boolean includeSwingSegments,
            @ToolParam(required = false, description = END_TIME_DESC) String endTime,
            @ToolParam(required = false, description = "How many equal parts segments_equal cuts the window into (1-12, default 3)")
            Integer equalSegments,
            @ToolParam(required = false, description = "Bars on each side of the high / low / max-volume bar in focus_bars (0-10, default 3)")
            Integer focusRadius,
            @ToolParam(required = false, description = "How many of the highest-volume bars volume.top_bars lists (1-30, default 8)")
            Integer topVolumeBars,
            @ToolParam(required = false, description = "Simple moving average periods for ma_context, 1 to 4 of them, each 2-180 (default [20, 60])")
            List<Integer> maPeriods,
            @ToolParam(required = false, description = "ATR period for volatility, Wilder RMA (2-100, default 14; 14 matches indicators' atr14)")
            Integer atrPeriod,
            @ToolParam(required = false, description = "How many price bins the volume profile splits the window's range into (1-96, default 24)")
            Integer volBinCount,
            @ToolParam(required = false, description = "How many of the heaviest bins levels.vol_bins returns (1 up to volBinCount, default 8)")
            Integer volBinTop,
            @ToolParam(required = false, description = "How many recent swing highs and lows levels lists (1-20, default 5)")
            Integer recentSwingLevels) {
        String err = validateInterval(interval);
        if (err != null) {
            return error(err);
        }
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        KlineStructureCalculator.Params d = KlineStructureCalculator.Params.defaults();
        // 模型漏传就用默认；传了也要夹取——它有权选流派，没权把窗口开到比数据还长
        int bins = volBinCount == null ? d.volBinCount() : Math.clamp(volBinCount, 1, MAX_VOL_BINS);
        KlineStructureCalculator.Params p = new KlineStructureCalculator.Params(
                swingWindow == null ? d.swingWindow() : Math.clamp(swingWindow, 1, MAX_SWING_WINDOW),
                equalSegments == null ? d.equalSegments() : Math.clamp(equalSegments, 1, MAX_SEGMENTS),
                lastN == null ? d.lastN() : Math.clamp(lastN, 1, KLINE_BARS),
                focusRadius == null ? d.focusRadius() : Math.clamp(focusRadius, 0, MAX_FOCUS_RADIUS),
                topVolumeBars == null ? d.topVolumeBars() : Math.clamp(topVolumeBars, 1, MAX_TOP_VOLUME),
                maPeriods == null || maPeriods.isEmpty() ? d.maPeriods() : maPeriods.stream().limit(MAX_MA_PERIODS)
                        .map(v -> Math.clamp(v, 2, MAX_MA_PERIOD)).distinct().toList(),
                atrPeriod == null ? d.atrPeriod() : Math.clamp(atrPeriod, 2, MAX_ATR_PERIOD),
                bins,
                volBinTop == null ? Math.min(d.volBinTop(), bins) : Math.clamp(volBinTop, 1, bins),
                recentSwingLevels == null ? d.recentSwingLevels() : Math.clamp(recentSwingLevels, 1, MAX_SWING_LEVELS));
        boolean withBars = includeBars == null || includeBars;
        // 与 klines 同一个 KLINE_BARS 窗口：两边 idx 才对得上，
        // 模型看到"最大量在 idx=128"能直接回 klines 那份数据里翻第 128 行
        List<KlineBar> bars = KlineBar.closed(klineFetcher.fetch(sym, interval, KLINE_BARS, endTimeMs(endTime)), nowMs.getAsLong());
        if (bars.isEmpty()) {
            return error("kline data unavailable");
        }
        Map<String, Object> out = KlineStructureCalculator.compute(bars, p);
        if (!withBars) {
            out.remove("focus_bars");
        }
        // 按摆动点切的逐段量价占整份输出四成多，要了才带
        if (!Boolean.TRUE.equals(includeSwingSegments)) {
            out.remove("segments_swing");
        }
        // 默认不写 null：字段缺席本身就是"算不出"，warnings 里另有说明，省下的是实打实的 token
        return MAPPER.writeValueAsString(out);
    }

    /** → calcAll 的契约行 [high, low, close, volume]。 */
    public static List<BigDecimal[]> toCalcRows(List<KlineBar> bars) {
        List<BigDecimal[]> rows = new ArrayList<>(bars.size());
        for (KlineBar b : bars) {
            rows.add(new BigDecimal[]{b.high(), b.low(), b.close(), b.volume()});
        }
        return rows;
    }

    /** → 紧凑行 [time,open,high,low,close,volume,takerBuyVolume]：time 是开盘时刻（新加坡时间），数值不带引号省 token。 */
    static String toCompactRows(List<KlineBar> bars) {
        ArrayNode out = MAPPER.createArrayNode();
        for (KlineBar b : bars) {
            ArrayNode row = out.addArray();
            row.add(SGT.format(b.openTime()));
            for (BigDecimal v : List.of(b.open(), b.high(), b.low(), b.close(), b.volume())) {
                row.add(plain(v));
            }
            // 没有主动买入量的 K 线（库里回填的、聚合出来的）这一格是 null
            row.add(b.takerBuyVolume() == null ? null : plain(b.takerBuyVolume()));
        }
        return MAPPER.writeValueAsString(out);
    }

    /** 砍掉尾随零。stripTrailingZeros 会产生 1E+2 科学计数法，过一遍 toPlainString 恢复普通标度 */
    private static BigDecimal plain(BigDecimal v) {
        return new BigDecimal(v.stripTrailingZeros().toPlainString());
    }

    /** 模型传的截止时间 → 毫秒；没传就是截止现在。格式不对抛出，由 FailureAsResult 原样报给模型 */
    private static Long endTimeMs(String endTime) {
        return endTime == null || endTime.isBlank() ? null : SGT.parse(endTime);
    }

    /** 返回 null=合法；否则给模型看的错误说明。 */
    static String validateInterval(String interval) {
        return interval != null && INTERVALS.contains(interval) ? null
                : "invalid interval, allowed: 5m/15m/1h/4h/1d";
    }

    private static String error(String reason) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("available", false);
        o.put("reason", reason);
        return MAPPER.writeValueAsString(o);
    }
}
