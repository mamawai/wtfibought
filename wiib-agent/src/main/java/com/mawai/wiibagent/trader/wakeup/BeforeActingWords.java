package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 【动手前对照】（{@link BeforeActing}）的文案：只列事实，不判对错，也不说该怎么做。 */
public interface BeforeActingWords {

    BeforeActingWords CHECK = Texts.of(BeforeActingWords.class);

    @Text(zh = "【动手前对照】（代码列出，只列事实）",
          en = "[Before you act] (listed by code, facts only)")
    String header();

    /** 全账户的仓位一行：同方向的几笔摆在一起看 */
    @Text(zh = "现在拿着：{{positions}}",
          en = "Held now: {{positions}}")
    String held(String positions);

    /** 一个币的段头 */
    @Text(zh = "[{{symbol}}] 现价 {{mark}}",
          en = "[{{symbol}}] mark price {{mark}}")
    String coin(String symbol, String mark);

    @Text(zh = "- 你上次写的等待（{{time}} 那一轮）：{{text}}",
          en = "- the waiting line you last wrote (the {{time}} round): {{text}}")
    String waiting(String time, String text);

    /** pct 出了区间就是负的，或者超过 100 */
    @Text(zh = "- 你这一轮写的震荡区间 {{low}}-{{high}}，现价在 {{pct}}% 的位置（下沿 0%，上沿 100%）",
          en = """
            - the range you wrote this round: {{low}}-{{high}}; the mark price sits at the {{pct}}% point of it (lower edge 0%, \
            upper edge 100%)""")
    String range(String low, String high, String pct);

    @Text(zh = "- 你这一轮写的是震荡，没读到区间的上下沿",
          en = "- you wrote ranging this round, and no range edges could be read")
    String rangeUnread();

    /** 上次写的是震荡、这一轮不是了：low、high 是上次写的，pct 同 {@link #range} */
    @Text(zh = """
            - 你上次写的是震荡 {{low}}-{{high}}（{{time}} 那一轮），现价在它 {{pct}}% 的位置（下沿 0%，上沿 100%）；\
            这一轮写的是{{regime}}""",
          en = """
            - you last wrote ranging {{low}}-{{high}} (the {{time}} round), and the mark price sits at the {{pct}}% point of it \
            (lower edge 0%, upper edge 100%); this round you wrote {{regime}}""")
    String rangeBefore(String low, String high, String time, String pct, String regime);

    /** what 是下面仓位、入场单两种，then、now 是 {@link #wrote} 的写法，added 没加过仓是空的 */
    @Text(zh = "- {{what}}是 {{time}} 下的单，那时你写的是 {{then}}{{added}}；这一轮写的是 {{now}}",
          en = "- {{what}}: ordered at {{time}}, when you wrote {{then}}{{added}}; this round you wrote {{now}}")
    String ordered(String what, String time, String then, String added, String now);

    @Text(zh = "{{side}} 仓位",
          en = "{{side}} position")
    String position(String side);

    @Text(zh = "还挂着的 {{side}} 入场单",
          en = "{{side}} entry order still pending")
    String resting(String side);

    @Text(zh = "；最近一次加仓是 {{time}} 下的单，那时写的是 {{then}}",
          en = "; the latest add was ordered at {{time}}, when you wrote {{then}}")
    String added(String time, String then);

    @Text(zh = "4h {{dir}}、行情 {{regime}}{{play}}",
          en = "4h {{dir}}, market {{regime}}{{play}}")
    String wrote(String dir, String regime, String play);

    /** 下单时写的论点标签和引用的数据；老计划没有 */
    @Text(zh = "、论点 {{play}}{{thesis}}",
          en = ", thesis {{play}}{{thesis}}")
    String play(String play, String thesis);

    /** 太长的只留前面一截（ChangeLog.brief） */
    @Text(zh = "「{{text}}」",
          en = " \"{{text}}\"")
    String thesis(String text);

    /** what 同 {@link #ordered}：仓位，或还挂着的入场单 */
    @Text(zh = "- {{what}}的各档止盈和你写的区间：{{targets}}",
          en = "- {{what}}, its take-profits against the range you wrote: {{targets}}")
    String targets(String what, String targets);

    @Text(zh = "{{price}} 在里面",
          en = "{{price}} inside")
    String targetInside(String price);

    @Text(zh = "{{price}} 在外面",
          en = "{{price}} outside")
    String targetOutside(String price);

    /** 近 8 小时改过的才有：从 8 小时前在用的那个写起，一步一步写到这一轮 */
    @Text(zh = "- 近 8 小时的 4h 看法：{{steps}}",
          en = "- your 4h view over the last 8h: {{steps}}")
    String flips(String steps);

    /** 那一刻没记标记价的：收尾时又改了 4h 方向的，和没走到交易决策段的轮 */
    @Text(zh = "{{dir}}（{{time}}）",
          en = "{{dir}} ({{time}})")
    String flipAt(String dir, String time);

    /** mark 是那一刻的标记价 */
    @Text(zh = "{{dir}}（{{time}}，{{mark}}）",
          en = "{{dir}} ({{time}}, {{mark}})")
    String flipAtMark(String dir, String time, String mark);

    @Text(zh = "{{dir}}（这一轮）",
          en = "{{dir}} (this round)")
    String flipNow(String dir);

    /** 这一轮改了 4h 看法才有；lines 是 {@link #falsifier} 的写法 */
    @Text(zh = "- 这一轮改了 4h 看法；你标成证伪线、到现在还没命中的条件：{{lines}}",
          en = """
            - you changed your 4h view this round; the conditions you flagged as falsification lines that have not been hit: \
            {{lines}}""")
    String notFalsified(String lines);

    @Text(zh = "{{symbol}} {{condition}}（{{setAt}} 那一轮布的）",
          en = "{{symbol}} {{condition}} (set in the {{setAt}} round)")
    String falsifier(String symbol, String condition, String setAt);
}
