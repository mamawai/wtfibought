package com.mawai.wiibcommon.market;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Map;

/**
 * Binance 交易过滤器默认值（LOT_SIZE 步长 + 最小名义额），实拉 exchangeInfo 快照 2026-07-23；外加合约强平清算费率。
 * <p>
 * 兜底用途：sim 的 TradeFilterRegistry 启动时拉官方 exchangeInfo 覆盖这份（拉不到用这份）；
 * quant 的 PositionSizer 下单定量直接用这份做步长对齐（回测/实盘同一口径）。
 * <p>
 * 官方口径：minQty 与 stepSize 当前全部相等，分开存忠实于数据源；
 * 合约下单（非 reduce-only）必须 名义额 ≥ minNotional，平仓/止盈损豁免。
 */
public final class TradeFilterDefaults {

    private TradeFilterDefaults() {}

    /** 单市场过滤器：数量步长 / 最小数量 / 最小名义额(USDT) */
    public record Filter(BigDecimal stepSize, BigDecimal minQty, BigDecimal minNotional) {}

    public static final Map<String, Filter> FUTURES = Map.ofEntries(
            Map.entry("BTCUSDT",     f("0.001", "50")),
            Map.entry("ETHUSDT",     f("0.001", "20")),
            Map.entry("DOGEUSDT",    f("1",     "5")),
            Map.entry("SOLUSDT",     f("0.01",  "5")),
            Map.entry("XRPUSDT",     f("0.1",   "5")),
            Map.entry("BNBUSDT",     f("0.01",  "5")),
            // ZEC / HYPE 实拉 2026-09-14（HYPE 主站无现货，只有这一份）
            Map.entry("ZECUSDT",     f("0.001", "5")),
            Map.entry("HYPEUSDT",    f("0.01",  "5")),
            Map.entry("XAUUSDT",     f("0.001", "5")),
            Map.entry("CLUSDT",      f("0.01",  "5")),
            // TradFi 股票/ETF 永续：六标的官方口径一致（step 0.01 / minNotional 5，实拉 2026-07-23）
            Map.entry("SNDKUSDT",    f("0.01",  "5")),
            Map.entry("SOXLUSDT",    f("0.01",  "5")),
            Map.entry("SKHYNIXUSDT", f("0.01",  "5")),
            Map.entry("MUUSDT",      f("0.01",  "5")),
            Map.entry("KORUUSDT",    f("0.01",  "5")),
            Map.entry("SPCXUSDT",    f("0.01",  "5")),
            // 第二批六标的口径同上（实拉 2026-12-07）
            Map.entry("NVDAUSDT",    f("0.01",  "5")),
            Map.entry("ANTUSDT",     f("0.01",  "5")),
            Map.entry("MSTRUSDT",    f("0.01",  "5")),
            Map.entry("QQQUSDT",     f("0.01",  "5")),
            Map.entry("CRCLUSDT",    f("0.01",  "5")),
            Map.entry("GOOGLUSDT",   f("0.01",  "5")));

    public static final Map<String, Filter> SPOT = Map.ofEntries(
            Map.entry("BTCUSDT",   f("0.00001", "5")),
            Map.entry("ETHUSDT",   f("0.0001",  "5")),
            Map.entry("DOGEUSDT",  f("1",       "1")),
            Map.entry("SOLUSDT",   f("0.001",   "5")),
            Map.entry("XRPUSDT",   f("0.1",     "5")),
            Map.entry("BNBUSDT",   f("0.001",   "5")),
            Map.entry("ZECUSDT",   f("0.001",   "5")),
            // bStock 代币化美股（纯现货，走同一套现货下单），实拉 2026-10-03
            Map.entry("NVDABUSDT", f("0.001",   "5")),
            Map.entry("TSLABUSDT", f("0.001",   "5")),
            Map.entry("MUBUSDT",   f("0.001",   "5")),
            Map.entry("SNDKBUSDT", f("0.0001",  "5")),
            Map.entry("CRCLBUSDT", f("0.01",    "5")),
            Map.entry("MSTRBUSDT", f("0.001",   "5")),
            Map.entry("AMDBUSDT",  f("0.001",   "5")),
            Map.entry("SPCXBUSDT", f("0.001",   "5")),
            Map.entry("QQQBUSDT",  f("0.001",   "5")),
            Map.entry("SOXLBUSDT", f("0.001",   "5")));

    /** 合约强平清算费率（exchangeInfo 的 liquidationFee，费 = 费率 × 成交额），主网实拉 2026-11-06 */
    public static final Map<String, BigDecimal> LIQUIDATION_FEE = Map.ofEntries(
            Map.entry("BTCUSDT",     new BigDecimal("0.0125")),
            Map.entry("ETHUSDT",     new BigDecimal("0.0125")),
            Map.entry("XRPUSDT",     new BigDecimal("0.0125")),
            Map.entry("BNBUSDT",     new BigDecimal("0.0125")),
            Map.entry("DOGEUSDT",    new BigDecimal("0.015")),
            Map.entry("SOLUSDT",     new BigDecimal("0.015")),
            Map.entry("ZECUSDT",     new BigDecimal("0.015")),
            Map.entry("HYPEUSDT",    new BigDecimal("0.02")),
            Map.entry("XAUUSDT",     new BigDecimal("0.015")),
            Map.entry("CLUSDT",      new BigDecimal("0.015")),
            Map.entry("SNDKUSDT",    new BigDecimal("0.015")),
            Map.entry("SOXLUSDT",    new BigDecimal("0.015")),
            Map.entry("SKHYNIXUSDT", new BigDecimal("0.015")),
            Map.entry("MUUSDT",      new BigDecimal("0.015")),
            Map.entry("KORUUSDT",    new BigDecimal("0.015")),
            Map.entry("SPCXUSDT",    new BigDecimal("0.015")),
            // 第二批六标的实拉 2026-12-07
            Map.entry("NVDAUSDT",    new BigDecimal("0.015")),
            Map.entry("ANTUSDT",     new BigDecimal("0.015")),
            Map.entry("MSTRUSDT",    new BigDecimal("0.015")),
            Map.entry("QQQUSDT",     new BigDecimal("0.015")),
            Map.entry("CRCLUSDT",    new BigDecimal("0.015")),
            Map.entry("GOOGLUSDT",   new BigDecimal("0.015")));

    /** 快照里没有的币按 1.5% */
    public static final BigDecimal DEFAULT_LIQUIDATION_FEE = new BigDecimal("0.015");

    /** 未配置 symbol 返回 null，调用方按"不校验"处理 */
    public static Filter futures(String symbol) {
        return FUTURES.get(symbol);
    }

    /** 数量向下对齐步长（quant 定量出口用）；step 无效原样返回 */
    public static BigDecimal floorToStep(BigDecimal qty, BigDecimal step) {
        if (qty == null || step == null || step.signum() <= 0) return qty;
        return qty.divide(step, 0, RoundingMode.DOWN).multiply(step);
    }

    private static Filter f(String step, String minNotional) {
        BigDecimal s = new BigDecimal(step);
        return new Filter(s, s, new BigDecimal(minNotional));
    }
}
