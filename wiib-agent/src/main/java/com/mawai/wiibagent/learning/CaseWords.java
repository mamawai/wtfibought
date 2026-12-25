package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 一笔单子的事实表（{@link CaseFileRenderer}）的行模板。 */
public interface CaseWords {

    CaseWords CASE = Texts.of(CaseWords.class);

    @Text(zh = "{{n}}分钟",
          en = "{{n}}min")
    String minutes(long n);

    @Text(zh = "{{n}}小时",
          en = "{{n}}h")
    String hours(long n);

    @Text(zh = "{{n}}天",
          en = "{{n}}d")
    String days(long n);

    /** 事实表的读法：目标、入场安排、路径行、出场之后那一行各是什么意思 */
    @Text(zh = """
            目标写成「价位(平掉仓位的百分之几)」，分批止盈的有几档，没设止盈的写「—」。分档入场的单子多一行「入场安排」：每档的价位 × \
            数量，后面是成交或撤单的时刻与理由。交易行里的止损是首批下单时带的（加仓时换的不算）。路径行以仓位最终均价为参照，\
            它的 R＝最终均价到这个止损的距离。成交那一根、\
            平仓那一根 5m 里分不清先后：路径行的顺向在这两根只认确定在持仓期间出现过的价（成交那一根是收盘价，\
            平仓那一根是开盘价和出场价，开平在同一根的只有出场价），逆向认整根。路径行下面一行，止损带走的单子叫「止损之后」，\
            别的叫「出场之后」，从平仓那一根 5m 的下一根算起，4 小时、24 小时各一段：「不利方向最远」\
            是这段里价格逆着这一单的方向（做多往下、做空往上）离出场价最远到过多远，写成出场价的百分之几；「原方向最远」\
            是顺着这一单的方向，算法一样；一直没越过出场价的那一边是 0。出场价在入场价不利一侧的单子，\
            写这段里价格回没回到过入场价（交易行里的入场价，碰到就算）；设了止盈的，\
            写这段里到没到过第一档止盈（交易行目标里离入场价最近的那一档，碰到就算）。哪一段的 K 线还不全，那一段只写还不全。\
            计划行里的行情判断（单边、震荡、说不准）、看法和目标依据是自己写的，老单子没写的写「没写」：没加过仓的单子，\
            这一行都是开仓时写的；加过仓的单子，论点标签、论点、失效、看法和目标依据是最近一次加仓时写的（被换掉的论点标签和失效在修订里），\
            行情判断给两个，开仓时写的和最近一次加仓时写的。\
            有「破例」行的，是开仓、加仓那一刻自己写的：这一批和先前写的哪里对不上、为什么还做；破例是允许的，本身不算犯错""",
          en = """
            A target is written as price(percent of the position it closes), several rungs for a laddered take-profit, "—" when \
            no take-profit was set. A trade entered in rungs has an extra "Entry arrangement" row: each rung's price × quantity, \
            followed by when it filled or was cancelled and why. The stop in the trade row is the one the first batch was placed \
            with (a stop changed by a later add does not count). The path row is measured from the position's final average entry, \
            and its R = the distance from that average to that stop. Inside the 5m candle of the fill and the 5m candle of the \
            close, what happened first cannot be told: the favourable side of the path row counts only prices that were certainly \
            seen while the position was open (the close of the fill candle; the open and the exit price in the closing candle; \
            only the exit price when both fall in the same candle), the adverse side counts the whole candle. The row under the \
            path row is called After the stop for a trade taken by its stop and After the exit otherwise; it starts from the 5m \
            candle after the closing one and has a 4h and a 24h stretch: "against" is the farthest price got from the exit price \
            against the trade's direction (down for a long, up for a short) in that stretch, as a percent of the exit price; "in \
            its direction" is worked out the same way in the trade's direction; a side that never got past the exit price is 0. \
            For a trade whose exit price is on the losing side of its entry, the row says whether price came back to the entry \
            price in that stretch (the entry in the trade row; touching counts); for a trade with a take-profit, whether price \
            reached the first take-profit (the rung of the trade row's target nearest the entry; touching counts). A stretch whose \
            candles are not all in yet only says so. In the plan row, the market state (trending, ranging, unsure), the view and \
            the target basis are what you wrote yourself; older trades that never wrote them say not written. For a trade never \
            added to, the whole row was written at entry; for one that was added to, the thesis tag, the thesis, the \
            invalidation, the view and the target basis are from the latest add (the thesis tag and invalidation it replaced are \
            in the revisions), and the market state is given twice, as written at entry and as written at the latest add. \
            An Off plan row is what you wrote at the moment of opening or adding: where that batch did not match what you had \
            written before, and why you still took it; going off plan is allowed and is not a mistake in itself""")
    String guide();

    @Text(zh = "未标类型",
          en = "untyped")
    String untyped();

    @Text(zh = """
            - [{{id}}] {{symbol}} {{side}} {{opened}} → {{closed}}（持有 {{held}}）｜ 入场 {{entry}} 止损 {{stop}} 目标 {{target}} \
            出场 {{exit}}，{{manner}} ｜ 净 {{pnl}}，资金费 {{funding}}""",
          en = """
            - [{{id}}] {{symbol}} {{side}} {{opened}} → {{closed}} (held {{held}}) | entry {{entry}} stop {{stop}} target \
            {{target}} exit {{exit}}, {{manner}} | net {{pnl}}, funding {{funding}}""")
    String trade(long id, String symbol, String side, String opened, String closed, String held, String entry, String stop,
            String target, String exit, String manner, String pnl, String funding);

    @Text(zh = """
            \s 价格路径（以最终均价为参照）：最大浮盈 {{mfe}}（{{mfeAt}}，{{mfeR}}）｜ 最大逆向 {{mae}}（{{maeR}}）｜ 到 +0.5R / \
            +1R 用时 {{tHalf}} / {{t1}} 分 ｜ 首次收回入场价 {{firstBack}}""",
          en = """
            \s Price path (relative to final average entry): max favourable {{mfe}} ({{mfeAt}}, {{mfeR}}) | max adverse {{mae}} \
            ({{maeR}}) | minutes to +0.5R / +1R {{tHalf}} / {{t1}} | first close back through entry {{firstBack}}""")
    String path(String mfe, String mfeAt, String mfeR, String mae, String maeR, String tHalf, String t1, String firstBack);

    // 出场之后那一行（CaseFileRenderer.afterLine）：止损带走的用 afterStop，别的用 afterExit；after4h、after24h 各是一段，那段 K 线不齐换成 afterGap。
    // 百分数离出场价算；回没回到过入场价只在出场价落在入场价不利一侧时有，到没到过第一档止盈只在设了止盈时有
    @Text(zh = "  止损之后：{{h4}}；{{h24}}。",
          en = "  After the stop: {{h4}}; {{h24}}.")
    String afterStop(String h4, String h24);

    @Text(zh = "  出场之后：{{h4}}；{{h24}}。",
          en = "  After the exit: {{h4}}; {{h24}}.")
    String afterExit(String h4, String h24);

    @Text(zh = "4 小时内朝不利方向最远走了 {{adverse}}%，朝原方向最远走了 {{favourable}}%{{marks}}",
          en = "within 4h price went at most {{adverse}}% against the trade's direction and at most {{favourable}}% in its direction{{marks}}")
    String after4h(String adverse, String favourable, String marks);

    @Text(zh = "24 小时内不利方向最远 {{adverse}}%，原方向最远 {{favourable}}%{{marks}}",
          en = "within 24h at most {{adverse}}% against, {{favourable}}% in its direction{{marks}}")
    String after24h(String adverse, String favourable, String marks);

    @Text(zh = "{{hours}} 小时内的 K 线还不全",
          en = "the candles within {{hours}}h are not all in yet")
    String afterGap(int hours);

    @Text(zh = "，回到过入场价",
          en = ", came back to the entry price")
    String afterBack();

    @Text(zh = "，没回到过入场价",
          en = ", did not come back to the entry price")
    String afterNotBack();

    @Text(zh = "，到过第一档止盈",
          en = ", reached the first take-profit")
    String afterTarget();

    @Text(zh = "，没到过第一档止盈",
          en = ", did not reach the first take-profit")
    String afterNotTarget();

    @Text(zh = "到过原目标 {{hit}}/{{total}} 档",
          en = "reached {{hit}}/{{total}} of the original targets")
    String targetsAfter(int hit, int total);

    @Text(zh = "没设止盈",
          en = "no take-profit was set")
    String noTarget();

    @Text(zh = "  1h 收盘：{{closes}}",
          en = "  1h closes: {{closes}}")
    String hourly(String closes);

    /** play 是论点标签；read 是行情判断和看法（下面两句之一）；没设止盈的目标依据写"没设止盈"，老计划没写的写"没写" */
    @Text(zh = """
            \s 计划：{{play}} ｜ 论点 {{signals}} ｜ 失效 {{invalidation}} ｜ {{read}} ｜ 目标依据 {{basis}} ｜ 修订 {{revisions}}""",
          en = """
            \s Plan: {{play}} | thesis {{signals}} | invalidation {{invalidation}} | {{read}} | target basis {{basis}} | revisions \
            {{revisions}}""")
    String plan(String play, String signals, String invalidation, String read, String basis, String revisions);

    /** 没加过仓的单子：行情判断和看法都是开仓时写的 */
    @Text(zh = "开仓时判断行情 {{state}}，看法 {{view}}",
          en = "market state at entry {{state}}, view {{view}}")
    String readAtEntry(String state, String view);

    /** 加过仓的单子：开仓时的行情判断在首批那一档上留着；计划上的行情判断和看法是最近一次加仓时写的 */
    @Text(zh = "开仓时判断行情 {{state}}；最近一次加仓时判断行情 {{addState}}，看法 {{view}}",
          en = "market state at entry {{state}}; at the latest add, market state {{addState}}, view {{view}}")
    String readAfterAdd(String state, String addState, String view);

    @Text(zh = "  破例：{{said}}",
          en = "  Off plan: {{said}}")
    String departures(String said);

    /** kind 是下面开仓、加仓两种，unfilled 有成交的是空的 */
    @Text(zh = "{{time}} {{kind}}时写的「{{text}}」{{unfilled}}",
          en = "{{time}}, {{kind}}: \"{{text}}\"{{unfilled}}")
    String departure(String time, String kind, String text, String unfilled);

    @Text(zh = "开仓",
          en = "opening")
    String departureOpen();

    @Text(zh = "加仓",
          en = "adding")
    String departureAdd();

    @Text(zh = "（这一批没成交）",
          en = " (nothing in this batch filled)")
    String departureUnfilled();

    @Text(zh = "  入场安排：{{entries}} ｜ 计划合计 {{planned}}，实际成交 {{filled}}",
          en = "  Entry arrangement: {{entries}} | planned total {{planned}}, actually filled {{filled}}")
    String entries(String entries, String planned, String filled);

    @Text(zh = "  计划：（无计划记录）",
          en = "  Plan: (no plan record)")
    String noPlan();

    @Text(zh = "{{type}} {{change}}（{{reason}}）",
          en = "{{type}} {{change}} ({{reason}})")
    String revision(String type, String change, String reason);

    @Text(zh = "；",
          en = "; ")
    String revisionSep();

    @Text(zh = """
            \s 入场上下文：1h ATR {{atr}} ｜ 止损 {{stopAtr}} 个 ATR（{{stopPct}}%）｜ 距最近的美国 High 事件 {{eventMin}} 分 \
            {{eventTitle}} ｜ 新加坡时间 {{hour}} 时 ｜ 资金费 {{funding}} ｜ {{orderType}} {{leverage}}x{{pending}}""",
          en = """
            \s Entry context: 1h ATR {{atr}} | stop {{stopAtr}} ATR ({{stopPct}}%) | nearest US High event {{eventMin}} min \
            {{eventTitle}} | Singapore hour {{hour}} | funding {{funding}} | {{orderType}} {{leverage}}x{{pending}}""")
    String ctx(String atr, String stopAtr, String stopPct, String eventMin, String eventTitle, String hour, String funding,
            String orderType, String leverage, String pending);

    @Text(zh = "（挂了 {{held}} 才成交）",
          en = " (pending {{held}} before filling)")
    String pending(String held);

    @Text(zh = "{{price}} × {{qty}}{{add}}：{{state}}",
          en = "{{price}} × {{qty}}{{add}}: {{state}}")
    String entryRow(String price, String qty, String add, String state);

    @Text(zh = "成交 {{price}}（{{time}}）",
          en = "filled at {{price}} ({{time}})")
    String entryFilled(String price, String time);

    @Text(zh = "撤单（{{time}}，{{reason}}）",
          en = "cancelled ({{time}}, {{reason}})")
    String entryCancelled(String time, String reason);

    @Text(zh = "结果未知",
          en = "outcome unknown")
    String entryUnknown();

    @Text(zh = "还挂着",
          en = "pending")
    String entryPending();

    @Text(zh = "市价",
          en = "market")
    String entryMarket();

    @Text(zh = "（加仓）",
          en = " (add)")
    String entryAdd();

    @Text(zh = "—",
          en = "—")
    String none();
}
