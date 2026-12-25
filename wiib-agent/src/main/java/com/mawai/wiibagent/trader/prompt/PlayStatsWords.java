package com.mawai.wiibagent.trader.prompt;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 论点战绩统计块（{@link PlayStatsAssembler} 代码算好，给指令生成器；trader 的开场白不带）：数字只许引用禁止自算。 */
public interface PlayStatsWords {

    PlayStatsWords PLAY_STATS = Texts.of(PlayStatsWords.class);

    @Text(zh = "————— 本局论点战绩（代码统计，最近{{n}}笔已了结，盈亏已计入手续费与资金费；只许引用，禁止自行计算）—————",
          en = """
            ————— This game's thesis record (code-computed, last {{n}} settled trades, PnL net of fees and funding; quote only, \
            never recompute) —————""")
    String header(int n);

    @Text(zh = "{{play}}：{{n}}笔 {{wins}}胜{{losses}}负 盈亏合计{{pnl}} USDT",
          en = "{{play}}: {{n}} trades, {{wins}}W {{losses}}L, total PnL {{pnl}} USDT")
    String row(String play, int n, long wins, long losses, String pnl);

    @Text(zh = "{{play}}：{{n}}笔（样本不足，不作参考）",
          en = "{{play}}: {{n}} trades (insufficient sample, disregard)")
    String rowSmall(String play, int n);

    /** 同一批了结按入场方式再分一次桶；入场上下文里没记方式的只报笔数 */
    @Text(zh = "按入场方式：{{rows}}{{unknown}}",
          en = "By entry type: {{rows}}{{unknown}}")
    String entryLine(String rows, String unknown);

    /** 同一批了结再按币分一次桶 */
    @Text(zh = "按币：{{rows}}",
          en = "By symbol: {{rows}}")
    String symbolLine(String rows);

    /** 入场方式、币、行情判断、方向、进场位置、最近几笔这几行里的一个桶 */
    @Text(zh = "{{name}} {{n}}笔 {{wins}}胜{{losses}}负 合计{{pnl}} USDT",
          en = "{{name}} {{n}} trades, {{wins}}W {{losses}}L, total {{pnl}} USDT")
    String bucketRow(String name, int n, long wins, long losses, String pnl);

    @Text(zh = "{{name}} {{n}}笔（样本不足）",
          en = "{{name}} {{n}} trades (insufficient sample)")
    String bucketRowSmall(String name, int n);

    @Text(zh = " ｜ ",
          en = " | ")
    String entrySep();

    @Text(zh = "；另 {{n}} 笔未记录入场方式",
          en = "; entry type not recorded for {{n}} more")
    String entryUnknown(int n);

    /** 同一批了结再按开仓时写的行情判断分一次桶（单边、震荡、说不准，老计划没写的单列一桶） */
    @Text(zh = "按开仓时的行情判断：{{rows}}",
          en = "By market state at entry: {{rows}}")
    String marketLine(String rows);

    /** 同一批了结再按方向分一次桶（做多、做空，没做过的那边不列） */
    @Text(zh = "按方向：{{rows}}",
          en = "By side: {{rows}}")
    String sideLine(String rows);

    @Text(zh = "做多",
          en = "long")
    String sideLong();

    @Text(zh = "做空",
          en = "short")
    String sideShort();

    /** 方向对账：开仓所在那根 5m 收盘是基准，开仓后整 4h / 24h 那根 5m 收盘朝这一单方向走了的笔数 / 已经到期的笔数，没做过的那边不列 */
    @Text(zh = """
            方向对账（开仓所在那根 5m 的收盘价是基准，开仓后整 4h、24h 那根 5m 收盘朝这一单方向走了的笔数 / 已经到期的笔数，\
            一样的不算走了）：{{rows}}""",
          en = """
            Direction check (the close of the 5m candle the entry falls in is the base; trades whose 5m close exactly 4h and 24h \
            after entry was beyond the base in the trade's direction / trades that have reached that point; unchanged does not \
            count as moved): {{rows}}""")
    String directionLine(String rows);

    @Text(zh = "{{side}} 4h {{w4}}/{{n4}}、24h {{w24}}/{{n24}}",
          en = "{{side}} 4h {{w4}}/{{n4}}, 24h {{w24}}/{{n24}}")
    String directionRow(String side, long w4, long n4, long w24, long n24);

    /** 同一批了结再按进场位置分一次桶（不到 1 倍、1～1.5 倍、1.5 倍以上）；没有首开时的 1h ATR、缺 K 线算不出的只报笔数，一笔都算不出就没有这一行 */
    @Text(zh = "按进场位置（开仓前 12 根 5m 里逆着这一单方向的极值，到首批成交价的距离是首开时 1h ATR 的几倍）：{{rows}}{{unknown}}",
          en = """
            By entry location (from the extreme against the trade's direction over the 12 5m candles before entry to the initial \
            batch's fill price, in multiples of the 1h ATR when the position was first opened): {{rows}}{{unknown}}""")
    String entryAtrLine(String rows, String unknown);

    @Text(zh = "；另 {{n}} 笔算不出",
          en = "; cannot be worked out for {{n}} more")
    String entryAtrUnknown(int n);

    @Text(zh = "不到 1 倍",
          en = "under 1x")
    String entryAtrNear();

    @Text(zh = "1～1.5 倍",
          en = "1x to 1.5x")
    String entryAtrMid();

    @Text(zh = "1.5 倍以上",
          en = "1.5x and over")
    String entryAtrFar();

    /** 首批下单时设了止盈的单子里持仓期间到过第一档的几笔，没到的里面途中到过 +0.5R 的几笔；一笔都没设止盈就没有这一行 */
    @Text(zh = """
            止盈到达（止盈档按首批下单时设的，加仓时改的不算）：设了止盈 {{n}} 笔，持仓期间到过第一档 {{hit}} 笔；没到的 \
            {{missed}} 笔里，途中到过 +0.5R 的 {{half}} 笔""",
          en = """
            Take-profit reached (rungs as set by the first batch; rungs changed by a later add do not count): {{n}} trades set \
            one, {{hit}} reached the first rung while held; of the {{missed}} that did not, {{half}} had reached +0.5R along the \
            way""")
    String targetLine(int n, long hit, long missed, long half);

    /** 平仓满 24 小时、首批设了止盈的亏损单，出场后（平仓那一根的下一根 5m 起）价格到没到过第一档止盈；出场后 K 线不齐的不计入笔数、只另报笔数；这样的单子一笔都没有就没有这一行 */
    @Text(zh = """
            亏损离场之后（平仓满 24 小时、首批设了止盈的亏损单 {{n}} 笔）：出场后 4 小时内价格到过第一档止盈 {{in4h}} 笔，24 \
            小时内到过 {{in24h}} 笔{{unknown}}""",
          en = """
            After losing exits ({{n}} losing trades closed at least 24h ago whose first batch set a take-profit): price reached \
            the first take-profit rung within 4h of the exit in {{in4h}}, within 24h in {{in24h}}{{unknown}}""")
    String lossExitLine(int n, long in4h, long in24h, String unknown);

    @Text(zh = "；另 {{n}} 笔出场后 K 线不齐、算不出",
          en = "; cannot be worked out for {{n}} more whose candles after the exit are incomplete")
    String lossExitUnknown(int n);

    /** 最近 10 笔单独一行，做多做空分开，只给胜负与合计；一边不够样本线的只给笔数 */
    @Text(zh = "最近 {{n}} 笔：{{rows}}",
          en = "Last {{n}} trades: {{rows}}")
    String recentLine(int n, String rows);

    @Text(zh = "分档",
          en = "ladder")
    String entryLadder();

    @Text(zh = "限价",
          en = "limit")
    String entryLimit();

    @Text(zh = "市价",
          en = "market")
    String entryMarket();

    @Text(zh = "（统计仅覆盖上表所列的最近了结记录，不区分期间的配置调整；样本少时看不出方法好坏，禁止把小样本当规律。）",
          en = """
            (Covers only the recent settled trades listed above, regardless of config changes in between; with few samples you \
            cannot tell a good method from a bad one - never treat a small sample as a pattern.)""")
    String footer();
}
