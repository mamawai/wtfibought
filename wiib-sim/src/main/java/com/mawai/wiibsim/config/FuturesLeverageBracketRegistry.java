package com.mawai.wiibsim.config;

import com.mawai.wiibcommon.dto.FuturesBracket;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Binance USDⓈ-M 永续合约风险限额表（杠杆/MMR/维持保证金速算数）。
 * <p>
 * 数据来源：Binance 官方"合约杠杆与保证金"页面，规则更新时间 2025-08-19。
 * <p>
 * 档位选择：按"仓位 USDT 名义价值"匹配半开区间 [floor, cap)。
 * 强平公式：MM = notional × MMR − maintAmount。
 * <p>
 * 已配置：BTCUSDT、ETHUSDT、DOGEUSDT、SOLUSDT、XRPUSDT、BNBUSDT、ZECUSDT、HYPEUSDT、XAUUSDT、CLUSDT，
 * 及 TradFi 股票/ETF 永续：SNDKUSDT、SOXLUSDT、SKHYNIXUSDT、MUUSDT、KORUUSDT、SPCXUSDT、
 * NVDAUSDT、ANTUSDT、MSTRUSDT、CRCLUSDT、QQQUSDT、GOOGLUSDT。
 * 表里没有的 USDT 永续统一用一档默认；其余 symbol 开仓抛 FUTURES_SYMBOL_NOT_CONFIGURED。
 */
@Component
public class FuturesLeverageBracketRegistry {

    private static final List<FuturesBracket> BTC_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("300000"),       150, bd("0.0040"), bd("0")),
            new FuturesBracket(2,  bd("300000"),       bd("800000"),       100, bd("0.0050"), bd("300")),
            new FuturesBracket(3,  bd("800000"),       bd("3000000"),      75,  bd("0.0065"), bd("1500")),
            new FuturesBracket(4,  bd("3000000"),      bd("12000000"),     50,  bd("0.0100"), bd("12000")),
            new FuturesBracket(5,  bd("12000000"),     bd("70000000"),     25,  bd("0.0200"), bd("132000")),
            new FuturesBracket(6,  bd("70000000"),     bd("100000000"),    20,  bd("0.0250"), bd("482000")),
            new FuturesBracket(7,  bd("100000000"),    bd("230000000"),    10,  bd("0.0500"), bd("2982000")),
            new FuturesBracket(8,  bd("230000000"),    bd("480000000"),    5,   bd("0.1000"), bd("14482000")),
            new FuturesBracket(9,  bd("480000000"),    bd("600000000"),    4,   bd("0.1250"), bd("26482000")),
            new FuturesBracket(10, bd("600000000"),    bd("800000000"),    3,   bd("0.1500"), bd("41482000")),
            new FuturesBracket(11, bd("800000000"),    bd("1200000000"),   2,   bd("0.2500"), bd("121482000")),
            new FuturesBracket(12, bd("1200000000"),   bd("1800000000"),   1,   bd("0.5000"), bd("421482000"))
    );

    private static final List<FuturesBracket> ETH_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("300000"),       150, bd("0.0040"), bd("0")),
            new FuturesBracket(2,  bd("300000"),       bd("800000"),       100, bd("0.0050"), bd("300")),
            new FuturesBracket(3,  bd("800000"),       bd("3000000"),      75,  bd("0.0065"), bd("1500")),
            new FuturesBracket(4,  bd("3000000"),      bd("12000000"),     50,  bd("0.0100"), bd("12000")),
            new FuturesBracket(5,  bd("12000000"),     bd("50000000"),     25,  bd("0.0200"), bd("132000")),
            new FuturesBracket(6,  bd("50000000"),     bd("65000000"),     20,  bd("0.0250"), bd("382000")),
            new FuturesBracket(7,  bd("65000000"),     bd("150000000"),    10,  bd("0.0500"), bd("2007000")),
            new FuturesBracket(8,  bd("150000000"),    bd("320000000"),    5,   bd("0.1000"), bd("9507000")),
            new FuturesBracket(9,  bd("320000000"),    bd("400000000"),    4,   bd("0.1250"), bd("17507000")),
            new FuturesBracket(10, bd("400000000"),    bd("530000000"),    3,   bd("0.1500"), bd("27507000")),
            new FuturesBracket(11, bd("530000000"),    bd("800000000"),    2,   bd("0.2500"), bd("80507000")),
            new FuturesBracket(12, bd("800000000"),    bd("1200000000"),   1,   bd("0.5000"), bd("280507000"))
    );

    // DOGE: meme 币高波动，10 档，档位 1 上限 80K USDT、MMR 起点 0.65%（比 BTC/ETH 高）。
    private static final List<FuturesBracket> DOGE_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("80000"),        75, bd("0.0065"),  bd("0")),
            new FuturesBracket(2,  bd("80000"),        bd("150000"),       50, bd("0.0100"),  bd("280")),
            new FuturesBracket(3,  bd("150000"),       bd("750000"),       40, bd("0.0125"),  bd("655")),
            new FuturesBracket(4,  bd("750000"),       bd("2000000"),      25, bd("0.0200"),  bd("6280")),
            new FuturesBracket(5,  bd("2000000"),      bd("4000000"),      20, bd("0.0250"),  bd("16280")),
            new FuturesBracket(6,  bd("4000000"),      bd("20000000"),     10, bd("0.0500"),  bd("116280")),
            new FuturesBracket(7,  bd("20000000"),     bd("40000000"),     5,  bd("0.1000"),  bd("1116280")),
            new FuturesBracket(8,  bd("40000000"),     bd("50000000"),     4,  bd("0.1250"),  bd("2116280")),
            new FuturesBracket(9,  bd("50000000"),     bd("100000000"),    2,  bd("0.2500"),  bd("8366280")),
            new FuturesBracket(10, bd("100000000"),    bd("200000000"),    1,  bd("0.5000"),  bd("33366280"))
    );

    // SOL: 主流山寨，10 档，档位 1 上限 50K USDT、MMR 起点 0.50%、最大 100x。
    // 数据来源：Binance 公共 brackets 接口（主网口径，updateTime 2025-06-23）。
    private static final List<FuturesBracket> SOL_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        100, bd("0.0050"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("400000"),       75,  bd("0.0065"),  bd("75")),
            new FuturesBracket(3,  bd("400000"),       bd("1000000"),      50,  bd("0.0100"),  bd("1475")),
            new FuturesBracket(4,  bd("1000000"),      bd("4000000"),      25,  bd("0.0200"),  bd("11475")),
            new FuturesBracket(5,  bd("4000000"),      bd("8000000"),      20,  bd("0.0250"),  bd("31475")),
            new FuturesBracket(6,  bd("8000000"),      bd("40000000"),     10,  bd("0.0500"),  bd("231475")),
            new FuturesBracket(7,  bd("40000000"),     bd("80000000"),     5,   bd("0.1000"),  bd("2231475")),
            new FuturesBracket(8,  bd("80000000"),     bd("100000000"),    4,   bd("0.1250"),  bd("4231475")),
            new FuturesBracket(9,  bd("100000000"),    bd("200000000"),    2,   bd("0.2500"),  bd("16731475")),
            new FuturesBracket(10, bd("200000000"),    bd("400000000"),    1,   bd("0.5000"),  bd("66731475"))
    );

    // XRP: 11 档，档位 1 上限 40K USDT、MMR 起点 0.50%、最大 100x。
    // 数据来源：Binance 公共 brackets 接口（主网口径，updateTime 2025-07-17）。
    private static final List<FuturesBracket> XRP_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("40000"),        100, bd("0.0050"),  bd("0")),
            new FuturesBracket(2,  bd("40000"),        bd("80000"),        75,  bd("0.0060"),  bd("40")),
            new FuturesBracket(3,  bd("80000"),        bd("150000"),       50,  bd("0.0100"),  bd("360")),
            new FuturesBracket(4,  bd("150000"),       bd("400000"),       40,  bd("0.0125"),  bd("735")),
            new FuturesBracket(5,  bd("400000"),       bd("1000000"),      25,  bd("0.0200"),  bd("3735")),
            new FuturesBracket(6,  bd("1000000"),      bd("2000000"),      20,  bd("0.0250"),  bd("8735")),
            new FuturesBracket(7,  bd("2000000"),      bd("10000000"),     10,  bd("0.0500"),  bd("58735")),
            new FuturesBracket(8,  bd("10000000"),     bd("20000000"),     5,   bd("0.1000"),  bd("558735")),
            new FuturesBracket(9,  bd("20000000"),     bd("25000000"),     4,   bd("0.1250"),  bd("1058735")),
            new FuturesBracket(10, bd("25000000"),     bd("50000000"),     2,   bd("0.2500"),  bd("4183735")),
            new FuturesBracket(11, bd("50000000"),     bd("100000000"),    1,   bd("0.5000"),  bd("16683735"))
    );

    // BNB: 平台币，10 档，档位1 上限仅 10K USDT（各币中最小）、MMR 起点 0.50%、最大 75x。
    // 数据来源：Binance 主网 /fapi/v1/leverageBracket（实拉 2026-07-23，cum 速算数逐档验算自洽）。
    private static final List<FuturesBracket> BNB_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("10000"),        75, bd("0.0050"),  bd("0")),
            new FuturesBracket(2,  bd("10000"),        bd("200000"),       50, bd("0.0060"),  bd("10")),
            new FuturesBracket(3,  bd("200000"),       bd("400000"),       40, bd("0.0100"),  bd("810")),
            new FuturesBracket(4,  bd("400000"),       bd("1500000"),      25, bd("0.0200"),  bd("4810")),
            new FuturesBracket(5,  bd("1500000"),      bd("3000000"),      20, bd("0.0250"),  bd("12310")),
            new FuturesBracket(6,  bd("3000000"),      bd("15000000"),     10, bd("0.0500"),  bd("87310")),
            new FuturesBracket(7,  bd("15000000"),     bd("30000000"),     5,  bd("0.1000"),  bd("837310")),
            new FuturesBracket(8,  bd("30000000"),     bd("37500000"),     4,  bd("0.1250"),  bd("1587310")),
            new FuturesBracket(9,  bd("37500000"),     bd("75000000"),     2,  bd("0.2500"),  bd("6274810")),
            new FuturesBracket(10, bd("75000000"),     bd("150000000"),    1,  bd("0.5000"),  bd("25024810"))
    );

    // 大宗商品（TradFi 永续：黄金 XAU / 原油 CL）：二者档位完全一致（与 SOL 同结构），10 档，档位1 上限 50K、MMR 0.50%、最大 100x。
    // 数据来源：Binance 主网 /fapi/v1/leverageBracket（XAUUSDT & CLUSDT，实拉核对一致；2026-12-07 复拉未变）。
    private static final List<FuturesBracket> COMMODITY_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        100, bd("0.0050"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("400000"),       75,  bd("0.0065"),  bd("75")),
            new FuturesBracket(3,  bd("400000"),       bd("1000000"),      50,  bd("0.0100"),  bd("1475")),
            new FuturesBracket(4,  bd("1000000"),      bd("4000000"),      25,  bd("0.0200"),  bd("11475")),
            new FuturesBracket(5,  bd("4000000"),      bd("8000000"),      20,  bd("0.0250"),  bd("31475")),
            new FuturesBracket(6,  bd("8000000"),      bd("40000000"),     10,  bd("0.0500"),  bd("231475")),
            new FuturesBracket(7,  bd("40000000"),     bd("80000000"),     5,   bd("0.1000"),  bd("2231475")),
            new FuturesBracket(8,  bd("80000000"),     bd("100000000"),    4,   bd("0.1250"),  bd("4231475")),
            new FuturesBracket(9,  bd("100000000"),    bd("200000000"),    2,   bd("0.2500"),  bd("16731475")),
            new FuturesBracket(10, bd("200000000"),    bd("400000000"),    1,   bd("0.5000"),  bd("66731475"))
    );

    // TradFi 美股/存储芯片股永续（半导体3X SOXL / SK海力士 / 美光 MU）：三者档位完全一致，
    // 11 档，档位1 上限 50K、MMR 起点 1%（股票波动大起点比主流币高）、最大 50x。
    // 数据来源：Binance 主网 /fapi/v1/leverageBracket（实拉 2026-07-23，2026-12-07 复拉未变；cum 速算数逐档验算自洽，下同）。
    private static final List<FuturesBracket> US_STOCK_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        50, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("200000"),       40, bd("0.0125"),  bd("125")),
            new FuturesBracket(3,  bd("200000"),       bd("500000"),       25, bd("0.0200"),  bd("1625")),
            new FuturesBracket(4,  bd("500000"),       bd("1000000"),      20, bd("0.0250"),  bd("4125")),
            new FuturesBracket(5,  bd("1000000"),      bd("2000000"),      15, bd("0.0333"),  bd("12425")),
            new FuturesBracket(6,  bd("2000000"),      bd("5000000"),      10, bd("0.0500"),  bd("45825")),
            new FuturesBracket(7,  bd("5000000"),      bd("8000000"),      5,  bd("0.1000"),  bd("295825")),
            new FuturesBracket(8,  bd("8000000"),      bd("20000000"),     4,  bd("0.1250"),  bd("495825")),
            new FuturesBracket(9,  bd("20000000"),     bd("50000000"),     3,  bd("0.1667"),  bd("1329825")),
            new FuturesBracket(10, bd("50000000"),     bd("100000000"),    2,  bd("0.2500"),  bd("5494825")),
            new FuturesBracket(11, bd("100000000"),    bd("200000000"),    1,  bd("0.5000"),  bd("30494825"))
    );

    // KORU（三倍做多韩国ETF）：杠杆ETF自带3倍波动，9 档，MMR 起点即 2%、最大仅 25x（2026-12-07 复拉未变）。
    private static final List<FuturesBracket> KORU_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("250000"),       25, bd("0.0200"),  bd("0")),
            new FuturesBracket(2,  bd("250000"),       bd("1000000"),      20, bd("0.0250"),  bd("1250")),
            new FuturesBracket(3,  bd("1000000"),      bd("2000000"),      15, bd("0.0333"),  bd("9550")),
            new FuturesBracket(4,  bd("2000000"),      bd("5000000"),      10, bd("0.0500"),  bd("42950")),
            new FuturesBracket(5,  bd("5000000"),      bd("8000000"),      5,  bd("0.1000"),  bd("292950")),
            new FuturesBracket(6,  bd("8000000"),      bd("15000000"),     4,  bd("0.1250"),  bd("492950")),
            new FuturesBracket(7,  bd("15000000"),     bd("25000000"),     3,  bd("0.1667"),  bd("1118450")),
            new FuturesBracket(8,  bd("25000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("3200950")),
            new FuturesBracket(9,  bd("50000000"),     bd("200000000"),    1,  bd("0.5000"),  bd("15700950"))
    );

    // SNDK（闪迪）与 SPCX（SpaceX pre-IPO 永续）：两者档位完全一致，11 档，档位1 上限 50K、MMR 起点 0.65%、
    // 最大 75x（TradFi 组里最宽松）。2026-12-07 复拉：SPCX 未变，SNDK 从上面那张美股表换到这张。
    private static final List<FuturesBracket> SNDK_SPCX_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        75, bd("0.0065"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("250000"),       50, bd("0.0100"),  bd("175")),
            new FuturesBracket(3,  bd("250000"),       bd("500000"),       25, bd("0.0200"),  bd("2675")),
            new FuturesBracket(4,  bd("500000"),       bd("1500000"),      20, bd("0.0250"),  bd("5175")),
            new FuturesBracket(5,  bd("1500000"),      bd("5000000"),      15, bd("0.0333"),  bd("17625")),
            new FuturesBracket(6,  bd("5000000"),      bd("10000000"),     10, bd("0.0500"),  bd("101125")),
            new FuturesBracket(7,  bd("10000000"),     bd("25000000"),     5,  bd("0.1000"),  bd("601125")),
            new FuturesBracket(8,  bd("25000000"),     bd("50000000"),     4,  bd("0.1250"),  bd("1226125")),
            new FuturesBracket(9,  bd("50000000"),     bd("100000000"),    3,  bd("0.1667"),  bd("3311125")),
            new FuturesBracket(10, bd("100000000"),    bd("200000000"),    2,  bd("0.2500"),  bd("11641125")),
            new FuturesBracket(11, bd("200000000"),    bd("400000000"),    1,  bd("0.5000"),  bd("61641125"))
    );

    // NVDA（英伟达）：10 档，档位1 上限 50K、MMR 起点 1%、最大 50x，第 2 档就降到 25x。
    // 数据来源：Binance 主网 /fapi/v1/leverageBracket（实拉 2026-12-07，cum 逐档验算自洽，下同）。
    private static final List<FuturesBracket> NVDA_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        50, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("250000"),       25, bd("0.0200"),  bd("500")),
            new FuturesBracket(3,  bd("250000"),       bd("1000000"),      20, bd("0.0250"),  bd("1750")),
            new FuturesBracket(4,  bd("1000000"),      bd("2000000"),      15, bd("0.0333"),  bd("10050")),
            new FuturesBracket(5,  bd("2000000"),      bd("5000000"),      10, bd("0.0500"),  bd("43450")),
            new FuturesBracket(6,  bd("5000000"),      bd("8000000"),      5,  bd("0.1000"),  bd("293450")),
            new FuturesBracket(7,  bd("8000000"),      bd("15000000"),     4,  bd("0.1250"),  bd("493450")),
            new FuturesBracket(8,  bd("15000000"),     bd("25000000"),     3,  bd("0.1667"),  bd("1118950")),
            new FuturesBracket(9,  bd("25000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("3201450")),
            new FuturesBracket(10, bd("50000000"),     bd("200000000"),    1,  bd("0.5000"),  bd("15701450"))
    );

    // ANT（Anthropic pre-IPO 永续）：8 档，档位1 上限 100K、MMR 起点 2.5%、最大仅 20x（TradFi 组里最保守）。
    private static final List<FuturesBracket> ANT_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("100000"),       20, bd("0.0250"),  bd("0")),
            new FuturesBracket(2,  bd("100000"),       bd("500000"),       15, bd("0.0333"),  bd("830")),
            new FuturesBracket(3,  bd("500000"),       bd("2000000"),      10, bd("0.0500"),  bd("9180")),
            new FuturesBracket(4,  bd("2000000"),      bd("5000000"),      5,  bd("0.1000"),  bd("109180")),
            new FuturesBracket(5,  bd("5000000"),      bd("10000000"),     4,  bd("0.1250"),  bd("234180")),
            new FuturesBracket(6,  bd("10000000"),     bd("25000000"),     3,  bd("0.1667"),  bd("651180")),
            new FuturesBracket(7,  bd("25000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("2733680")),
            new FuturesBracket(8,  bd("50000000"),     bd("100000000"),    1,  bd("0.5000"),  bd("15233680"))
    );

    // MSTR（Strategy）与 CRCL（Circle）：两者档位完全一致，10 档，档位1 上限 50K、MMR 起点 1%、最大 50x。
    private static final List<FuturesBracket> MSTR_CRCL_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        50, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("150000"),       25, bd("0.0200"),  bd("500")),
            new FuturesBracket(3,  bd("150000"),       bd("300000"),       20, bd("0.0250"),  bd("1250")),
            new FuturesBracket(4,  bd("300000"),       bd("750000"),       15, bd("0.0333"),  bd("3740")),
            new FuturesBracket(5,  bd("750000"),       bd("3000000"),      10, bd("0.0500"),  bd("16265")),
            new FuturesBracket(6,  bd("3000000"),      bd("10000000"),     5,  bd("0.1000"),  bd("166265")),
            new FuturesBracket(7,  bd("10000000"),     bd("15000000"),     4,  bd("0.1250"),  bd("416265")),
            new FuturesBracket(8,  bd("15000000"),     bd("25000000"),     3,  bd("0.1667"),  bd("1041765")),
            new FuturesBracket(9,  bd("25000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("3124265")),
            new FuturesBracket(10, bd("50000000"),     bd("100000000"),    1,  bd("0.5000"),  bd("15624265"))
    );

    // QQQ（纳指 100 ETF）：9 档，档位1 上限 150K、MMR 起点 2%、最大 25x。
    private static final List<FuturesBracket> QQQ_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("150000"),       25, bd("0.0200"),  bd("0")),
            new FuturesBracket(2,  bd("150000"),       bd("300000"),       20, bd("0.0250"),  bd("750")),
            new FuturesBracket(3,  bd("300000"),       bd("750000"),       15, bd("0.0333"),  bd("3240")),
            new FuturesBracket(4,  bd("750000"),       bd("3000000"),      10, bd("0.0500"),  bd("15765")),
            new FuturesBracket(5,  bd("3000000"),      bd("10000000"),     5,  bd("0.1000"),  bd("165765")),
            new FuturesBracket(6,  bd("10000000"),     bd("15000000"),     4,  bd("0.1250"),  bd("415765")),
            new FuturesBracket(7,  bd("15000000"),     bd("25000000"),     3,  bd("0.1667"),  bd("1041265")),
            new FuturesBracket(8,  bd("25000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("3123765")),
            new FuturesBracket(9,  bd("50000000"),     bd("100000000"),    1,  bd("0.5000"),  bd("15623765"))
    );

    // GOOGL（谷歌）：10 档，档位1 上限 50K、MMR 起点 1%、最大 50x。
    private static final List<FuturesBracket> GOOGL_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("50000"),        50, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("50000"),        bd("200000"),       25, bd("0.0200"),  bd("500")),
            new FuturesBracket(3,  bd("200000"),       bd("400000"),       20, bd("0.0250"),  bd("1500")),
            new FuturesBracket(4,  bd("400000"),       bd("1000000"),      15, bd("0.0333"),  bd("4820")),
            new FuturesBracket(5,  bd("1000000"),      bd("5000000"),      10, bd("0.0500"),  bd("21520")),
            new FuturesBracket(6,  bd("5000000"),      bd("15000000"),     5,  bd("0.1000"),  bd("271520")),
            new FuturesBracket(7,  bd("15000000"),     bd("20000000"),     4,  bd("0.1250"),  bd("646520")),
            new FuturesBracket(8,  bd("20000000"),     bd("30000000"),     3,  bd("0.1667"),  bd("1480520")),
            new FuturesBracket(9,  bd("30000000"),     bd("50000000"),     2,  bd("0.2500"),  bd("3979520")),
            new FuturesBracket(10, bd("50000000"),     bd("100000000"),    1,  bd("0.5000"),  bd("16479520"))
    );

    // ZEC：9 档，档位1 上限仅 20K、MMR 起点 1%、最大 75x。
    // 数据来源：Binance 主站 bapi friendly/brackets（实拉 2026-09-14，updateTime 2025-11-30，cum 逐档验算自洽）。
    private static final List<FuturesBracket> ZEC_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("20000"),        75, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("20000"),        bd("200000"),       50, bd("0.0150"),  bd("100")),
            new FuturesBracket(3,  bd("200000"),       bd("1000000"),      25, bd("0.0200"),  bd("1100")),
            new FuturesBracket(4,  bd("1000000"),      bd("2000000"),      20, bd("0.0250"),  bd("6100")),
            new FuturesBracket(5,  bd("2000000"),      bd("5000000"),      10, bd("0.0500"),  bd("56100")),
            new FuturesBracket(6,  bd("5000000"),      bd("7500000"),      5,  bd("0.1000"),  bd("306100")),
            new FuturesBracket(7,  bd("7500000"),      bd("10000000"),     4,  bd("0.1250"),  bd("493600")),
            new FuturesBracket(8,  bd("10000000"),     bd("20000000"),     2,  bd("0.2500"),  bd("1743600")),
            new FuturesBracket(9,  bd("20000000"),     bd("40000000"),     1,  bd("0.5000"),  bd("6743600"))
    );

    // HYPE：前 7 档与 ZEC 完全一致，只有最后两档封顶更低（1x 档 15M 就到头）。
    // 数据来源同上（updateTime 2025-09-09）。
    private static final List<FuturesBracket> HYPE_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("20000"),        75, bd("0.0100"),  bd("0")),
            new FuturesBracket(2,  bd("20000"),        bd("200000"),       50, bd("0.0150"),  bd("100")),
            new FuturesBracket(3,  bd("200000"),       bd("1000000"),      25, bd("0.0200"),  bd("1100")),
            new FuturesBracket(4,  bd("1000000"),      bd("2000000"),      20, bd("0.0250"),  bd("6100")),
            new FuturesBracket(5,  bd("2000000"),      bd("5000000"),      10, bd("0.0500"),  bd("56100")),
            new FuturesBracket(6,  bd("5000000"),      bd("7500000"),      5,  bd("0.1000"),  bd("306100")),
            new FuturesBracket(7,  bd("7500000"),      bd("10000000"),     4,  bd("0.1250"),  bd("493600")),
            new FuturesBracket(8,  bd("10000000"),     bd("12500000"),     2,  bd("0.2500"),  bd("1743600")),
            new FuturesBracket(9,  bd("12500000"),     bd("15000000"),     1,  bd("0.5000"),  bd("4868600"))
    );

    // Map.of 上限 10 对，超出后用 ofEntries
    private static final Map<String, List<FuturesBracket>> BRACKETS = Map.ofEntries(
            Map.entry("BTCUSDT",     BTC_BRACKETS),
            Map.entry("ETHUSDT",     ETH_BRACKETS),
            Map.entry("DOGEUSDT",    DOGE_BRACKETS),
            Map.entry("SOLUSDT",     SOL_BRACKETS),
            Map.entry("XRPUSDT",     XRP_BRACKETS),
            Map.entry("BNBUSDT",     BNB_BRACKETS),
            Map.entry("ZECUSDT",     ZEC_BRACKETS),
            Map.entry("HYPEUSDT",    HYPE_BRACKETS),
            Map.entry("XAUUSDT",     COMMODITY_BRACKETS),
            Map.entry("CLUSDT",      COMMODITY_BRACKETS),
            Map.entry("SNDKUSDT",    SNDK_SPCX_BRACKETS),
            Map.entry("SOXLUSDT",    US_STOCK_BRACKETS),
            Map.entry("SKHYNIXUSDT", US_STOCK_BRACKETS),
            Map.entry("MUUSDT",      US_STOCK_BRACKETS),
            Map.entry("KORUUSDT",    KORU_BRACKETS),
            Map.entry("SPCXUSDT",    SNDK_SPCX_BRACKETS),
            Map.entry("NVDAUSDT",    NVDA_BRACKETS),
            Map.entry("ANTUSDT",     ANT_BRACKETS),
            Map.entry("MSTRUSDT",    MSTR_CRCL_BRACKETS),
            Map.entry("CRCLUSDT",    MSTR_CRCL_BRACKETS),
            Map.entry("QQQUSDT",     QQQ_BRACKETS),
            Map.entry("GOOGLUSDT",   GOOGL_BRACKETS)
    );

    // 表外 USDT 永续的默认档：一档到底，最高 10x、MMR 2.5%、速算数 0
    private static final List<FuturesBracket> DEFAULT_BRACKETS = List.of(
            new FuturesBracket(1,  bd("0"),            bd("1000000000"),   10, bd("0.0250"),  bd("0"))
    );

    /**
     * 按仓位名义价值定档位。
     * 已知 symbol：返回命中档；notional 超出最高档时保守返回最高档（避免空指针，模拟盘
     * 不限制超大仓）。
     * 未知 symbol：返回 null（仅供内部判存在性使用，调用方请优先
     * 使用 calcMaintenanceMargin / getEffectiveMaxLeverage 等带异常的 API）。
     */
    public FuturesBracket findBracket(String symbol, BigDecimal notional) {
        List<FuturesBracket> list = getBrackets(symbol);
        if (list == null) return null;
        for (FuturesBracket b : list) {
            if (notional.compareTo(b.notionalFloor()) >= 0 && notional.compareTo(b.notionalCap()) < 0) {
                return b;
            }
        }
        return list.getLast();
    }

    /** symbol 的完整档位：档位表里的照表，表外的 USDT 永续给默认档，都不是返回 null。 */
    public List<FuturesBracket> getBrackets(String symbol) {
        if (symbol == null) return null;
        List<FuturesBracket> list = BRACKETS.get(symbol);
        if (list != null) return list;
        return isUsdtPerpetual(symbol) ? DEFAULT_BRACKETS : null;
    }

    /** USDT 永续：USDT 结尾、不带下划线（带下划线的是交割合约） */
    public static boolean isUsdtPerpetual(String symbol) {
        return symbol != null && symbol.endsWith("USDT") && symbol.indexOf('_') < 0;
    }

    /** 档位表里的 symbol（不含走默认档的），供前端预估强平价/MMR 时直接复用，避免前后端两份硬编码。 */
    public Map<String, List<FuturesBracket>> getAllBrackets() {
        return BRACKETS;
    }

    /** 实际生效最大杠杆：按 notional 取档；未配置 symbol 抛 FUTURES_SYMBOL_NOT_CONFIGURED。 */
    public int getEffectiveMaxLeverage(String symbol, BigDecimal notional) {
        FuturesBracket b = findBracket(symbol, notional);
        if (b == null) throw new BizException(ErrorCode.FUTURES_SYMBOL_NOT_CONFIGURED);
        return b.maxLeverage();
    }

    /**
     * 维持保证金计算：MM = notional × MMR − maintAmount（按 notional 取档）。
     * 未配置 symbol 抛 FUTURES_SYMBOL_NOT_CONFIGURED。
     */
    public BigDecimal calcMaintenanceMargin(String symbol, BigDecimal notional) {
        FuturesBracket b = findBracket(symbol, notional);
        if (b == null) throw new BizException(ErrorCode.FUTURES_SYMBOL_NOT_CONFIGURED);
        return notional.multiply(b.mmr()).subtract(b.maintAmount());
    }

    private static BigDecimal bd(String v) {
        return new BigDecimal(v);
    }
}
