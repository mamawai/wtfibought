package com.mawai.wiibagent.toolkit;
import com.mawai.wiibagent.i18n.Text;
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

    @Tool(name = "klines")
    @Text(zh = """
            获取 Binance 合约的原始 OHLCV K 线。返回 192 行 [time, open, high, low, close, volume, takerBuyVolume]，
            从旧到新：time 是这根 K 线的开盘时刻（新加坡时间）；takerBuyVolume 是这根里主动买入的量（币数），volume 减它就是主动卖出的量。
            最后一行是尚未走完的当前 K 线（其 close 即最新价，volume 只是部分量），刚收盘的那根是它前一行。
            末行是否走完按 time 判断：time 加一个周期晚于现在就还在走。只有这个工具带着在走的那根；
            `indicators` 与 `kline_structure` 都只按已收盘的算。
            可选 last（1~192，超出的按边界取）：只要最近这么多行，不传给全部 192 行。
            interval：5m/15m/1h/4h/1d——192 根分别覆盖 16小时 / 2天 / 8天 / 32天 / 192天。
            可选 endTime（新加坡时间 yyyy-MM-dd HH:mm）：窗口改为那一刻之前已经收盘的 192 根，那一刻所在的那根不算，每一行都已走完；
            看过去某一天、某次事件前后用；不传就是截止现在。三个工具传同一个 endTime 还是同一段数据。
            这是唯一给全每一根的工具——`kline_structure` 也带原始 K 线，但只有最近的和各关键点附近的。
            同一 symbol+interval 若同时调 `kline_structure`，那边传 includeBars=false，
            免得它的 focus_bars 与这里的行重复。""",
          en = """
            Get raw OHLCV candlesticks for a crypto perpetual symbol from Binance futures.
            Returns 192 rows [time, open, high, low, close, volume, takerBuyVolume], oldest first: time is
            the candle's open time (UTC+8); takerBuyVolume is the volume bought by takers within the candle
            (in coins), and volume minus it is the volume sold by takers.
            The last row is the current still-forming candle (its close is the live price,
            its volume is only partial) and the bar that just closed is the row before it. Tell
            whether the last row is still forming by its time: time plus one interval later
            than now means it is still running. This is the only tool that includes that forming row;
            `indicators` and `kline_structure` work on closed bars only.
            Optional last (1-192, clamped to that range): only the most recent that many rows; omit for all 192.
            interval: 5m/15m/1h/4h/1d — 192 bars span 16h / 2d / 8d / 32d / 192d respectively.
            Optional endTime ("yyyy-MM-dd HH:mm", UTC+8) makes the window the 192 bars that had closed by that
            moment instead of now; the bar containing that moment is left out and every row is complete — for a
            specific day or the stretch around an event. The three tools called with the same endTime still read
            one shared window.
            This is the only tool that gives you every bar — `kline_structure` carries raw candles
            too, but only the recent ones and those around each key point.
            If you also call `kline_structure` on the same symbol+interval, pass
            includeBars=false there so its focus_bars don't repeat these rows.""")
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
    @Text(zh = """
            获取标的的全套经典技术指标，按指定周期（5m/15m/1h/4h/1d）用与 `klines` 同一段 192 根窗口里已收盘的 K 线计算；
            还在走的那根不算进来，下文说的"末根"一律指刚收盘的那根。传了 endTime 就按那一刻之前已收盘的那段历史窗口算，
            和传同一个 endTime 的 `klines` 是同一段。字段全是数值，下面是默认周期下的字段名：
            time（末根的开盘时刻，新加坡时间）；
            ma7/ma25/ma99 + ema12/ema20/ema26（均线）；
            rsi14；
            macd_dif/dea/hist（12/26/9）；
            boll_upper/mid/lower（20 根、2 倍标准差）+ boll_pb（%B，0~100：>100 收在上轨之上，<0 收在下轨之下，50 在中轨）
            + boll_bandwidth（(上轨−下轨)÷中轨×100）；
            atr14（Wilder RMA 波动率）；
            kdj_k/d/j（9/3/3）；adx + plus_di/minus_di（14）；
            obv/obv_ma20 + volume_ma20/volume_ratio（volume_ratio=末根量÷20 根均量）。
            各指标的周期都能传，不传用上面的默认：maPeriods 均线周期（1~4 个，每个 2~180，默认 [7, 25, 99]）、
            emaPeriods（1~4 个，每个 2~180，默认 [12, 20, 26]）、rsiPeriod（2~100，默认 14）、
            macdPeriods [快线, 慢线, 信号线]（每个 2~90，快线小于慢线，默认 [12, 26, 9]）、bollPeriod（2~180，默认 20）、
            bollStdDev 上下轨离中轨几倍标准差（0.5~5，默认 2）、atrPeriod（2~100，默认 14）、
            kdjPeriods [RSV 根数, K 平滑, D 平滑]（RSV 根数 2~100，两个平滑各 1~20，默认 [9, 3, 3]）、adxPeriod（2~50，默认 14）、
            volumePeriod volume_ma、volume_ratio、obv_ma 的周期（2~180，默认 20）。超出范围会报错并写明范围。
            字段名里的周期跟着实际用的走：maPeriods=[20, 50] 出 ma20/ma50，rsiPeriod=21 出 rsi21，ema、atr、volume_ma、obv_ma 同理；
            其余字段名不变。窗口里已收盘的根数不够某个周期要的（比如上市不久的币），那个字段不出；已收盘的不到 30 根，整份只回一句报错。
            EMA、RSI、MACD、ATR、KDJ、ADX 从窗口第一根起递推，周期越长，和用更长的历史算出的值差得越多。
            传 series（1~48，超出的按边界取）另带一段 series：最近这么多根已收盘 K 线各自的收盘价和指标值，time 一列（那根 K 线的开盘时刻，新加坡时间）、
            close 一列（那根的收盘价）加各指标一列，旧在前；fields 给了就只带这几列，不认识的名字会报错并列出可用的。
            每一根按窗口里截到它为止的那一段算，越早的点用到的 K 线越少（最少 144 根）：截到那一根不够周期要的，那一格是 null；
            递推的那几个和传 endTime 以那一根结尾单查一次的值会有差别。""",
          en = """
            Get the full classic technical indicator set for a crypto perpetual symbol, computed
            on the requested interval (5m/15m/1h/4h/1d) over the closed candles of the same 192-bar
            window `klines` returns. The still-forming candle is left out, so "last bar" below always
            means the bar that just closed. With endTime the window is the bars that had closed by that past
            moment instead (the same window `klines` gives for the same endTime). Every field is a number; these are
            the field names with the default periods:
            time (the last bar's open time, UTC+8);
            ma7/ma25/ma99 + ema12/ema20/ema26 (moving averages);
            rsi14;
            macd_dif/dea/hist (12/26/9);
            boll_upper/mid/lower (20 bars, 2 standard deviations) + boll_pb (%B on a 0-100 scale: >100 closed above
            the upper band, <0 below the lower band, 50 at the middle) + boll_bandwidth ((upper-lower)/mid*100);
            atr14 (Wilder RMA volatility);
            kdj_k/d/j (9/3/3); adx + plus_di/minus_di (14);
            obv/obv_ma20 + volume_ma20/volume_ratio (volume_ratio = last bar volume / 20-bar average).
            Every indicator's periods can be passed, the defaults above otherwise: maPeriods moving-average periods
            (1 to 4, each 2-180, default [7, 25, 99]), emaPeriods (1 to 4, each 2-180, default [12, 20, 26]),
            rsiPeriod (2-100, default 14), macdPeriods [fast, slow, signal] (each 2-90, fast below slow, default [12, 26, 9]),
            bollPeriod (2-180, default 20), bollStdDev how many standard deviations the bands sit from the middle
            (0.5-5, default 2), atrPeriod (2-100, default 14), kdjPeriods [RSV bars, K smoothing, D smoothing] (RSV bars
            2-100, each smoothing 1-20, default [9, 3, 3]), adxPeriod (2-50, default 14), volumePeriod the period of
            volume_ma, volume_ratio and obv_ma (2-180, default 20). A value outside its range returns an error stating the range.
            Field names contain the period actually used: maPeriods=[20, 50] gives ma20/ma50, rsiPeriod=21 gives rsi21,
            and likewise for ema, atr, volume_ma and obv_ma; the other names stay the same. A field whose period needs
            more closed bars than the window holds (a recently listed coin, say) is left out; with fewer than 30 closed
            bars the whole reply is a single error line.
            EMA, RSI, MACD, ATR, KDJ and ADX are recursive from the window's first bar: the longer the period, the more
            they differ from values computed over a longer history.
            With series (1-48, clamped to that range) the reply also carries a series block: the close and the indicator
            values on each of that many most recent closed candles, as a time column (the candle's open time, UTC+8), a close column
            (that candle's close) plus one column per indicator, oldest first. With fields it carries only the
            columns named there; an unknown name returns an error listing the available ones. Each candle is computed on the part of the window up to
            and including it, so earlier points use fewer candles (144 at the least): where that is fewer than a period
            needs, the cell is null, and the recursive ones differ from a single query ending at that candle via endTime.""")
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
    @Text(zh = """
            与 `klines` 同一段 192 根窗口里已收盘 K 线的结构摘要——路径、摆动点、等分的分段量价、按价位分箱的成交量、均线位置与关键价位，都替你算好；
            `klines` 末行那根在走的不算进来。只给中性事实：不下趋势/反转结论，判断是你的事。
            传了 endTime 就是那一刻之前已收盘的那段历史窗口，和传同一个 endTime 的 `klines` 是同一段。
            几个算法参数都能传，不传用默认：swingWindow 摆动点半窗（1~50，默认 6）、lastN 近端根数（1~192，默认 20）、equalSegments 等分几段（1~12，默认 3）、
            focusRadius focus_bars 里关键点左右各几根（0~10，默认 3）、topVolumeBars 列几根放量最大的（1~30，默认 8）、
            maPeriods 均线周期（1~4 个，每个 2~180，默认 [20, 60]）、atrPeriod ATR 周期（2~100，默认 14）、
            volBinCount 量价分布分几箱（1~96，默认 24）、volBinTop 给量最大的几箱（1 到 volBinCount，默认 8）、
            recentSwingLevels 最近几个摆动高低点（1~20，默认 5）；超出的按边界取。
            用数字前先读这几条：
            - atr14 是 Wilder RMA——与 `indicators` 工具报的完全同值；换了 atrPeriod，字段名跟着变（atr20、avg_tr_20）。avg_tr_* 是 True Range 的
              简单算术平均：记忆更短、更贴当前波动，但它不是 ATR，两者绝不能混用。
            - swings 是 ±swingWindow 根内的局部极值。最后 swingWindow 根永远不可能入选
              （右侧尚未确认），刚发生的转折不在里面。
            - segments_swing（相邻摆动点之间逐段的量价）占整份输出四成多，要传 includeSwingSegments=true 才带。它按摆动点切段，
              相邻段共享边界那一根，各段成交量相加会大于 volume.total，不要求和。
            - 分段（segments_equal、segments_swing）里 i0、i1 是起止 idx，含 i0、不含 i1；volume_vs_window 是这一段每根的均量 ÷ 整个窗口每根的均量，
              和 `indicators` 的 volume_ratio（末根量 ÷ 近 20 根均量）不是一个东西。
            - levels.vol_bins 把窗口的最高最低价之间等分成 volBinCount 箱，数每箱的成交量。每根 K 线的量整根记在它（最高价＋最低价）÷2 落进的那一箱，
              没有摊到它走过的各个价位：振幅大的 K 线实际在哪些价位成交了多少，这里看不出来，箱的边界是粗的，周期越长越粗。
            - 所有 idx 都指向与 `klines` 同一 symbol+interval 的同一行序（`klines` 没传 last 时），只是在走的那一行这里没有。
              这里的时刻（各 *_time、swings 的 time、focus_bars 的 t）都是那根 K 线的开盘时刻，和 `klines` 每行的 time 同一种写法。
              两次调用之间若有一根收盘，窗口整体后移一行，这时按时刻对行，别按 idx。
            给到你的是算好的路径加 focus_bars——最近 N 根与各关键点附近的原始 K 线，传 includeBars=false 就不带；
            要每一根原始 K 线请用 `klines`。""",
          en = """
            Structural summary of the closed candles in the same 192-bar window that `klines`
            returns — path, swing points, price and volume over equal segments, volume binned by price,
            where the close sits against moving averages, and key levels, computed for you. The
            still-forming last row of `klines` is left out. Neutral facts only: no trend or
            reversal calls, that judgement is yours. With endTime the window is the bars that had closed by that
            past moment instead (the same window `klines` gives for the same endTime).
            The calculation parameters can all be passed, defaults otherwise: swingWindow swing half-window (1-50, default 6),
            lastN recent bars (1-192, default 20), equalSegments how many equal segments (1-12, default 3), focusRadius bars on
            each side of a key point in focus_bars (0-10, default 3), topVolumeBars how many highest-volume bars to list
            (1-30, default 8), maPeriods moving-average periods (1 to 4, each 2-180, default [20, 60]), atrPeriod ATR period
            (2-100, default 14), volBinCount how many bins the volume profile has (1-96, default 24), volBinTop how many of
            the heaviest bins to return (1 to volBinCount, default 8), recentSwingLevels how many recent swing highs and lows
            (1-20, default 5); values outside a range are clamped to it.
            Read these before using the numbers:
            - atr14 is Wilder RMA — the exact same value the `indicators` tool reports; with another atrPeriod the field
              names follow it (atr20, avg_tr_20). avg_tr_* is a
              plain arithmetic mean of True Range: shorter memory, tracks current volatility, and is
              not ATR; never mix the two.
            - swings are local extremes over ±swingWindow bars. The last swingWindow bars can never
              qualify (their right side isn't confirmed yet), so a turn that just happened is missing.
            - segments_swing (price and volume leg by leg between swing points) is a little under half of the whole
              output and is returned only with includeSwingSegments=true. It cuts at swing points and adjacent segments share their
              boundary bar, so their volumes add up to more than volume.total. Do not sum them.
            - in the segments (segments_equal, segments_swing), i0 / i1 are the start and end idx, i0 included and i1
              not; volume_vs_window is that segment's average volume per bar divided by the whole window's average per
              bar; it is not the volume_ratio of `indicators` (the last bar's volume divided by the average of the last
              20 bars).
            - levels.vol_bins splits the range between the window's high and low into volBinCount equal bins and sums
              the volume in each. A candle's whole volume goes into the one bin that holds its (high + low) / 2; it is
              not spread over the prices the candle travelled. For a wide-range candle this does not show how much
              traded at which price, and the bin edges are coarse, the more so the longer the interval.
            - every idx refers to the same row order as `klines` on this symbol+interval (when `klines` was
              called without last); the forming row is simply absent here. The times here (each *_time, a
              swing's time, a focus bar's t) are the candle's open time, written the same way as the time of
              a `klines` row. If a bar closed between the two calls the window has slid by one row — match
              rows by time then, not by idx.
            What you get is the computed path plus focus_bars — the last N candles and the ones
            around each key point, left out with includeBars=false; `klines` is the tool that hands you every raw bar instead.""")
    public String klineStructure(
            @ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
            @ToolParam(description = "Interval: 5m/15m/1h/4h/1d") String interval,
            @ToolParam(required = false, description = """
                    Swing half-window in bars (1-50, default 6). Smaller = more and finer turns;
                    larger = only the major ones.""")
            Integer swingWindow,
            @ToolParam(required = false, description = """
                    Recent-window size (1-192, default 20): drives the volume/volatility ratios and how many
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
