package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 【近期走势】块（{@link RecentPriceAction}）：每个币三行，只给数字；整盘轮接在快照后面，单币轮接在这个币的行情后面。 */
public interface MovesWords {

    MovesWords MOVES = Texts.of(MovesWords.class);

    @Text(zh = """
            【近期走势】（代码按已收盘的 5m K线算，只给数字，各段都截到位置那一行写的那根 5m 收盘。路径效率＝这一段的净涨跌÷逐根涨跌绝对值之和，\
            1 是一路朝一个方向，越接近 0 越是来回走，6h / 24h / 72h 都按 1h 一根算（由 5m 合成，按整点对齐，头尾不满一小时的照算）；\
            位置是最后一根已收盘 5m 的收盘价在这段高低区间里的百分位，0% 是这段区间的最低价、100% 是最高价，括号里就是这两个价；\
            1h ATR14、4h ATR14 和 indicators 工具 1h、4h 的 atr14 是同一个数，最近 1h / 3h 涨跌的倍数按 1h ATR14 算；\
            开仓回执里的 ATR 按心跳周期算，心跳不是 4h 的另给止损距离是几倍 4h ATR14）""",
          en = """
            [Recent price action] (computed by code from closed 5m candles; numbers only; every stretch ends at the close of the \
            5m candle named in the location row. Path efficiency = the stretch's net change ÷ the sum of each candle's absolute \
            change: 1 means it went one way all along, and the closer to 0 the more it went back and forth; a candle is 1h for all \
            of 6h / 24h / 72h (built from 5m candles, aligned to the hour, with a partial hour at either end counted as it is). \
            Location is where the last closed 5m candle's close sits in the stretch's high-low range: 0% is the stretch's lowest \
            price and 100% its highest, both given in brackets. The 1h ATR14 and 4h ATR14 are the same numbers as the 1h and 4h \
            atr14 of the indicators tool, and the last 1h / 3h change is in multiples of the 1h ATR14; the ATR in an open receipt \
            is on your heartbeat interval, and when the heartbeat is not 4h the receipt also gives the stop distance in 4h ATR14)""")
    String header();

    /** 单币轮另附的那份大盘参考的标注（整盘轮里不可交易的那一行用 {@link WakeWords#referenceTag}） */
    @Text(zh = "（大盘参考）",
          en = " (market benchmark)")
    String benchmarkTag();

    @Text(zh = "- {{symbol}}{{tag}} 走势：{{spans}}",
          en = "- {{symbol}}{{tag}} moves: {{spans}}")
    String trend(String symbol, String tag, String spans);

    @Text(zh = "{{hours}}h 净涨跌 {{net}}、高低幅 {{range}}、路径效率 {{efficiency}}",
          en = "{{hours}}h net {{net}}, range {{range}}, path efficiency {{efficiency}}")
    String span(long hours, String net, String range, String efficiency);

    @Text(zh = " ｜ ",
          en = " | ")
    String spanSep();

    /** 没有波动警报基准阈值的币不出这一行 */
    @Text(zh = """
            \s 急拉急砸：近 24h 单根 5m 实体达到 {{threshold}}% 的 {{n}} 根；其中已过 30 分钟的 {{settled}} 根里，随后 30 \
            分钟内回吐一半以上的 {{back}} 根、没回吐到一半的 {{kept}} 根""",
          en = """
            \s spikes: over the last 24h, {{n}} single 5m candles with a body of at least {{threshold}}%; of the {{settled}} of \
            them with 30 minutes already past, {{back}} gave back at least half within the next 30 minutes and {{kept}} did not""")
    String spikes(String threshold, String n, String settled, String back, String kept);

    @Text(zh = """
            \s 位置：最后一根已收盘 5m 的收盘价 {{price}}（新加坡时间 {{time}} 收盘）在近 12h / 24h / 72h 高低区间的 {{p12}} / \
            {{p24}} / {{p72}}；1h ATR14 {{atr}}（这个收盘价的 {{atrPct}}），4h ATR14 {{atr4h}}（这个收盘价的 {{atr4hPct}}）；\
            最近 1h / 3h 涨跌 {{m1}} / {{m3}} 倍 1h ATR（{{c1}} / {{c3}}）""",
          en = """
            \s location: the last closed 5m candle's close {{price}} (closed {{time}} Singapore time) sits at {{p12}} / {{p24}} / \
            {{p72}} of its 12h / 24h / 72h high-low range; 1h ATR14 {{atr}} ({{atrPct}} of that close), 4h ATR14 {{atr4h}} \
            ({{atr4hPct}} of that close); last 1h / 3h change = {{m1}} / {{m3}} times the 1h ATR14 ({{c1}} / {{c3}})""")
    String position(String price, String time, String p12, String p24, String p72, String atr, String atrPct, String atr4h,
            String atr4hPct, String m1, String m3, String c1, String c3);

    /** 位置那一行里的一段：百分位，和这一段的最低、最高价 */
    @Text(zh = "{{pct}}%（{{low}}-{{high}}）",
          en = "{{pct}}% ({{low}}-{{high}})")
    String place(String pct, String low, String high);
}
