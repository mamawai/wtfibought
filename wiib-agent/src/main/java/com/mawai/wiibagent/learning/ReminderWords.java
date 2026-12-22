package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 经验提醒（{@link TraderReminders}）渲染出来的字：trader 每轮看到的两块、写进 ai_trader.memory 的全文、
 * 整理记忆 REVIEW 行公开正文里的本期改动。
 */
public interface ReminderWords {

    ReminderWords REMINDER = Texts.of(ReminderWords.class);

    // trader 每轮看到的（forWake）：先给真做过的单子来的，再给影子单来的
    @Text(zh = "【经验提醒】这些是从你真做过的单子里整理出来的记忆，只是参考。先看盘，自己判断现在是什么行情，再看哪条用得上。",
          en = """
            [EXPERIENCE REMINDERS] These are memories gathered from trades you actually took. They are only a reference: read the \
            market first and judge for yourself what kind of market it is, then see which of these apply.""")
    String wakeTakenHeader();

    @Text(zh = """
            【没做的单子】这些是你当时想做、但没真做的单子（影子单）整理的。它们从来没有真成交过，结果是模拟盘算出来的，\
            只是你自己的猜测，分量比上面真做过的经验低。同样先看盘判断是什么行情，再看哪条用得上。""",
          en = """
            [TRADES NOT TAKEN] Gathered from trades you wanted to take but did not (shadow orders). They were never actually \
            traded: the results were worked out by the simulator and are only your own guesses, so they carry less weight than the \
            experience above from trades you actually took. Here too, read the market and judge what kind it is first, then see \
            which apply.""")
    String wakeUntakenHeader();

    /** 行情经验按行情分组：symbols 是代码按它这一轮看法块里的 4h 方向和行情类型归成这种行情的币 */
    @Text(zh = "按你在本轮看法块里写的 4h 方向和行情类型，{{symbols}} 归为{{regime}}，下面这些只在{{regime}}里用；看法变了就不适用。",
          en = """
            From the 4h direction and market type you wrote in this round's views block, code files {{symbols}} under a \
            {{regime}}; the entries below only apply in a {{regime}}. If the view changes, they no longer apply.""")
    String wakeRegimeIntro(String symbols, String regime);

    // 写进 ai_trader.memory 的全文（renderAll）：不分行情全列，给对话看，时间线上整理记忆的那一行里也有一份
    @Text(zh = "【经验提醒】从真做过的单子里整理出来的记忆。trader 每轮先判断各币是什么行情，只看对应那种行情的行情经验；自己的毛病每轮都看。",
          en = """
            [EXPERIENCE REMINDERS] Memories gathered from trades actually taken. Each round the trader first judges what kind of \
            market each symbol is in and only sees the market experience for that kind; its own mistakes it sees every round.""")
    String allTakenHeader();

    @Text(zh = "【没做的单子】从影子单整理的：没有真成交过，结果是模拟盘算的，分量比真做过的低；trader 同样只看对应行情的那部分。",
          en = """
            [TRADES NOT TAKEN] Gathered from shadow orders: never actually traded, results worked out by the simulator, so they \
            carry less weight than trades actually taken; the trader likewise only sees the part for the market it judged.""")
    String allUntakenHeader();

    @Text(zh = "{{regime}}：",
          en = "In a {{regime}}:")
    String allRegimeTitle(String regime);

    @Text(zh = "行情经验",
          en = "Market experience")
    String marketTitle();

    @Text(zh = "自己的毛病",
          en = "Own mistakes")
    String mistakeTitle();

    @Text(zh = "下跌行情",
          en = "falling market")
    String regimeDown();

    @Text(zh = "上涨行情",
          en = "rising market")
    String regimeUp();

    @Text(zh = "震荡行情",
          en = "ranging market")
    String regimeRange();

    @Text(zh = "- {{text}}",
          en = "- {{text}}")
    String entry(String text);

    /** 毛病三行：名字和提醒；哪几天出现、哪几天正常（代码记的）；最近一次的经过。后两行写成下一级的条目，时间线按 Markdown 画时才各占一行 */
    @Text(zh = "- {{title}}：{{text}}",
          en = "- {{title}}: {{text}}")
    String mistake(String title, String text);

    @Text(zh = "  - {{spans}}。",
          en = "  - {{spans}}.")
    String spans(String spans);

    @Text(zh = "  - 最近一次：{{latest}}",
          en = "  - Latest: {{latest}}")
    String latestCase(String latest);

    @Text(zh = "{{from}} 到 {{to}} 出现",
          en = "showed up {{from}} to {{to}}")
    String spanSeen(String from, String to);

    @Text(zh = "{{day}} 出现",
          en = "showed up {{day}}")
    String spanSeenDay(String day);

    @Text(zh = "{{from}} 到 {{to}} 正常",
          en = "fine {{from}} to {{to}}")
    String spanClear(String from, String to);

    @Text(zh = "{{day}} 正常",
          en = "fine {{day}}")
    String spanClearDay(String day);

    @Text(zh = "；",
          en = "; ")
    String spanSep();

    @Text(zh = "、",
          en = ", ")
    String symbolSep();

    // 整理记忆 REVIEW 行公开正文的前半：这一篇改了什么，一条一行；后半是整理完的全文
    @Text(zh = "【本期改动】",
          en = "[CHANGES THIS PERIOD]")
    String changeHeader();

    @Text(zh = "本期没有改动。",
          en = "Nothing changed this period.")
    String changeNone();

    @Text(zh = "- 新增行情经验（{{regime}}）：{{text}}",
          en = "- Added market experience ({{regime}}): {{text}}")
    String changeAddMarket(String regime, String text);

    @Text(zh = "- 新增没做的单子（{{regime}}）：{{text}}",
          en = "- Added a trade not taken ({{regime}}): {{text}}")
    String changeAddUntaken(String regime, String text);

    @Text(zh = "- 新增毛病：{{title}}：{{text}}",
          en = "- Added a mistake: {{title}}: {{text}}")
    String changeAddMistake(String title, String text);

    @Text(zh = "- 改写 #{{id}}（{{regime}}）：{{text}}",
          en = "- Rewrote #{{id}} ({{regime}}): {{text}}")
    String changeRewrite(long id, String regime, String text);

    @Text(zh = "- 删除 #{{id}}：{{text}}",
          en = "- Deleted #{{id}}: {{text}}")
    String changeDelete(long id, String text);

    @Text(zh = "- #{{id}} {{title}}：这一期还有",
          en = "- #{{id}} {{title}}: still there this period")
    String changeSeen(long id, String title);

    @Text(zh = "- #{{id}} {{title}}：这一期没有",
          en = "- #{{id}} {{title}}: not there this period")
    String changeClear(long id, String title);

    @Text(zh = "- #{{id}} {{title}}：过期之后这一期又出现，重新提醒",
          en = "- #{{id}} {{title}}: showed up again after it had expired, reminding again")
    String changeRevived(long id, String title);

    @Text(zh = "- #{{id}} {{title}}：最后一次出现在 {{day}}，之后超过 {{days}} 天没再出现，不再提醒",
          en = "- #{{id}} {{title}}: last showed up {{day}}, not seen for more than {{days}} days since, no longer reminded")
    String changeExpired(long id, String title, String day, int days);

    /** 一条都没有时，REVIEW 行正文的后半 */
    @Text(zh = "现在没有任何经验提醒。",
          en = "There are no experience reminders right now.")
    String none();
}
