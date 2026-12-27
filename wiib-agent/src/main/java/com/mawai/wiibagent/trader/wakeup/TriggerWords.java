package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 把它叫醒的事怎么说（{@link TriggerText}）：一条一句，每种事在单币轮里问什么，一轮进行中又来了事怎么插进对话。 */
public interface TriggerWords {

    TriggerWords TRIGGER = Texts.of(TriggerWords.class);

    // 方向码怎么说：AlertTrigger 里存的是 UP/DOWN/FLAT，语言无关
    @Text(zh = "上涨",
          en = "up")
    String directionUp();

    @Text(zh = "下跌",
          en = "down")
    String directionDown();

    @Text(zh = "持平",
          en = "flat")
    String directionFlat();

    @Text(zh = "{{symbol}} {{side}} 止损单已触发，平掉 {{qty}} @{{price}}",
          en = "{{symbol}} {{side}} stop-loss triggered, closed {{qty}} @{{price}}")
    String eventStopLoss(String symbol, String side, String qty, String price);

    @Text(zh = "{{symbol}} {{side}} 已被强平，{{qty}} @{{price}}",
          en = "{{symbol}} {{side}} liquidated, {{qty}} @{{price}}")
    String eventLiquidation(String symbol, String side, String qty, String price);

    @Text(zh = "全仓爆仓，{{qty}} 个仓位已全部强平",
          en = "Cross-margin liquidation: all {{qty}} positions liquidated")
    String eventCrossLiquidation(String qty);

    @Text(zh = "{{symbol}} {{side}} 限价开仓单已成交，{{qty}} @{{price}}，仓位见【当前账户】",
          en = "{{symbol}} {{side}} limit entry order filled, {{qty}} @{{price}}; the position is in [Account]")
    String eventLimitFilled(String symbol, String side, String qty, String price);

    @Text(zh = "{{type}}：{{symbol}} {{side}} {{qty}} @{{price}}",
          en = "{{type}}: {{symbol}} {{side}} {{qty}} @{{price}}")
    String eventOther(String type, String symbol, String side, String qty, String price);

    // 一轮进行中又来了事，作为一条新消息插进对话（TriggerText.interjection）：先是这一句加那件事本身，再按是哪种事接一句
    @Text(zh = "你这一轮进行中，又发生了一件事：",
          en = "While this round was running, something else happened: ")
    String interjectHead();

    @Text(zh = "继续时一并回答：命中之后价格是留在这一侧，还是回去了；你当时备注里写的条件，哪些到了、哪些没到。",
          en = """
            As you continue, answer this too: has price stayed on this side since the hit, or gone back; and of the conditions in \
            your note, which have arrived and which have not?""")
    String interjectWatch();

    @Text(zh = "继续时把它当作背景一起考虑：这个币的仓位和挂单要不要因此调整。",
          en = "As you continue, take it as background: should this symbol's position and pending orders be adjusted because of it?")
    String interjectAlert();

    @Text(zh = "账户已经变了，继续时以最新账户为准，并评估这笔成交和你挂单时的设想是否一致。",
          en = """
            The account has changed; continue from the latest account, and assess whether this fill matches what you had in mind \
            when you placed the order.""")
    String interjectLimitFilled();

    @Text(zh = "账户已经变了，继续时以最新账户为准：先复核那笔的论点和失效条件到没到，再回答这个币接下来怎么办。",
          en = """
            The account has changed; continue from the latest account: first review that trade's thesis and whether its \
            invalidation condition has been met, then answer what comes next for this symbol.""")
    String interjectStopped();

    /** then 同 {@link #questionFalsified} */
    @Text(zh = "继续时先复核这个币的看法：这一下算不算把布它时的看法证伪了{{then}}；再决定看法、仓位和挂单动不动。",
          en = """
            As you continue, first review your view on this symbol: has this hit falsified the view you held when you set \
            it{{then}}; then decide whether the view, the position or the pending orders change.""")
    String interjectFalsified(String then);

    @Text(zh = "账户已经变了，继续时以最新账户为准。",
          en = "The account has changed; continue from the latest account.")
    String interjectCrossLiquidation();

    @Text(zh = "继续时一并回答：你现在持有和挂着的方向，和现在的行情是对得上，还是已经对不上了。",
          en = """
            As you continue, answer this too: do the directions you currently hold and have pending orders in still fit the market \
            now, or no longer fit it?""")
    String interjectEquityDrop();

    @Text(zh = "{{symbol}} 现在的持仓、挂单和为它布的盯盘条件：{{state}}",
          en = "{{symbol}} now - positions, pending orders and the watch conditions set for it: {{state}}")
    String interjectState(String symbol, String state);

    /** 整盘轮进行中例行到点了：不另起一轮 */
    @Text(zh = "你这一轮进行中，新一根 {{interval}} K线已收盘（{{time}}）。这一轮同时就是这根的例行轮：继续时看整盘，每个可交易币都看到，收尾照固定格式。",
          en = """
            While this round was running, a new {{interval}} candle closed ({{time}}). This round is also that candle's routine \
            round: continue over the whole board, look at every tradable symbol, and conclude in the fixed format.""")
    String interjectRoutine(String interval, String time);

    /** 只问事实；做不做在交易决策段问 */
    @Text(zh = """
            上面是你自己布的盯盘条件命中：命中之后价格是留在这一侧，还是回去了？你当时备注里写的条件，哪些到了、哪些没到？\
            要不要先用工具求证、求证到哪一步由你定。""",
          en = """
            Above is a watch condition you set yourself, now hit: has price stayed on this side since the hit, or gone back? Of \
            the conditions in your note, which have arrived and which have not? Whether to check with your tools first, and how \
            far, is your call.""")
    String questionWatch();

    @Text(zh = """
            上面是这个币的波动警报：它的仓位和挂单怎么处理？这波波动和持仓的计划对得上还是对不上，要不要先用工具求证、\
            求证到哪一步由你定。""",
          en = """
            Above is a volatility alert on this symbol: what do you do with its position and pending orders? Does the move fit the \
            position's plan or not? Whether to check with your tools first, and how far, is your call.""")
    String questionAlert();

    @Text(zh = """
            上面是你挂的限价单成交：这笔是怎么成交的，现在的局势和你挂单时的计划一致吗；一致的话是照计划拿着还是调整，\
            不一致的话这笔仓位和还挂着的档怎么处理。这一轮只评估这件事。""",
          en = """
            Above is a limit order of yours being filled: how did it fill, and does the situation now match the plan you had when \
            you placed it; if it does, do you hold it as planned or adjust, and if it does not, what do you do with this position \
            and the entries still pending. This round assesses only that.""")
    String questionLimitFilled();

    /** 止损或强平之后那个仓位不在账户里了 */
    @Text(zh = """
            上面这件事之后，这个币的 {{side}} 仓位已经没了。先复核：这笔开仓时的论点是什么，\
            你写下的失效条件到了没有（结局那一行带着当时的论点和失效条件）；再决定这个币接下来怎么办：观望、撤掉剩下的挂单、\
            同方向重进，还是反手。""",
          en = """
            After the event above this symbol's {{side}} position is gone. First review it: what was the thesis when you opened \
            it, and has the invalidation condition you wrote been met (the outcome line carries the thesis and invalidation \
            condition at the time); then decide what comes next for this symbol: stand aside, cancel the remaining pending \
            orders, re-enter on the same side, or open the opposite side.""")
    String questionStopped(String side);

    /** 止损有几档、只打掉了一档：那个仓位还在账户里 */
    @Text(zh = """
            上面这件事平掉的是 {{qty}}，这个币的 {{side}} 仓位还在，还剩 {{left}}（止损有几档时，触及一档只平这一档的数量；\
            剩下的仓位和还挂着的止损在【当前账户】）。先复核：这笔的论点是什么，你写下的失效条件到了没有\
            （计划在【当前账户】，失效条件在【你的承诺】）；再决定剩下的仓位和挂单怎么处理。""",
          en = """
            The event above closed {{qty}}, and this symbol's {{side}} position is still open with {{left}} left (when a stop has \
            several rungs, a rung that is touched closes only its own quantity; what is left and the stops still resting are in \
            [Account]). First review it: what is the trade's thesis, and has the invalidation condition you wrote been met (the \
            plan is in [Account], the invalidation condition in [Your commitments]); then decide what to do with what is left of \
            the position and with the pending orders.""")
    String questionStopPartial(String qty, String side, String left);

    /** 标了证伪线的盯盘条件命中：问的是复核看法；then 是布它之前定下的看法（下面两句之一） */
    @Text(zh = """
            上面命中的是你标成这个币看法证伪线的那条条件。先复核看法：布它时你的看法是什么{{then}}，这一下算不算把它证伪了；\
            再决定看法改不改、仓位和挂单怎么处理。""",
          en = """
            What hit above is the condition you flagged as the falsification line of your view on this symbol. First review the \
            view: what was your view when you set it{{then}}, and has this hit falsified it; then decide whether the view changes \
            and what to do with the position and pending orders.""")
    String questionFalsified(String then);

    @Text(zh = "（平台记下的：布它之前你最近定下的 4h 看法是「{{dir}}」，{{time}} 定下）",
          en = " (on record: the 4h view you had most recently settled before setting it was \"{{dir}}\", settled {{time}})")
    String falsifiedViewThen(String dir, String time);

    @Text(zh = "（平台记下的：布它之前本局还没定下过 4h 看法）",
          en = " (on record: no 4h view had been settled this game before you set it)")
    String falsifiedNoViewThen();

    // 把它叫醒的事，一条一句：几条一起来的按先后报、各带自己的时刻；事实全代码注入
    @Text(zh = """
            行情波动警报（{{time}}）：{{symbol}} 标记价 5 分钟内振幅 {{amplitude}}%（最高减最低再除以最低），\
            到了这个币的警报线（基准线 × 委托人设的灵敏度系数；基准线按近 14 天 5m K线算，算不出时用平台定的固定值）；方向：\
            {{direction}}（这 5 分钟末价对首价），标记价 {{price}}""",
          en = """
            Volatility alert ({{time}}): {{symbol}} mark price ranged {{amplitude}}% within 5 minutes (high minus low, over low), \
            reaching this symbol's alert line (baseline × the sensitivity factor your owner set; the baseline is worked out from \
            its last 14 days of 5m candles, or is the platform's fixed value when it cannot be worked out); direction: \
            {{direction}} (last price of these 5 minutes against the first), mark price {{price}}""")
    String alertHeader(String time, String symbol, String amplitude, String direction, String price);

    @Text(zh = "你上次唤醒{{lastWake}}，距下一次例行唤醒还有约 {{minutes}} 分钟。",
          en = "You last woke {{lastWake}}, and the next routine wake-up is about {{minutes}} minutes away.")
    String alertLastWake(String lastWake, long minutes);

    /** 单币轮那一行说这个币上次被看到是什么时候：看整盘的一轮，或只处理它的那一轮 */
    @Text(zh = "你上次看 {{symbol}} {{lastWake}}，距下一次例行唤醒还有约 {{minutes}} 分钟。",
          en = "You last looked at {{symbol}} {{lastWake}}, and the next routine wake-up is about {{minutes}} minutes away.")
    String alertLastSeen(String symbol, String lastWake, long minutes);

    @Text(zh = "本局还没有哪一轮看过 {{symbol}}，距下一次例行唤醒还有约 {{minutes}} 分钟。",
          en = "No round has looked at {{symbol}} yet this game, and the next routine wake-up is about {{minutes}} minutes away.")
    String alertFirstSeen(String symbol, long minutes);

    /** 整盘轮、本局还没有过唤醒时的那一句（有过唤醒的用 {@link #alertLastWake}） */
    @Text(zh = "本局还没有过唤醒，距下一次例行唤醒还有约 {{minutes}} 分钟。",
          en = "There has been no wake-up yet this game, and the next routine wake-up is about {{minutes}} minutes away.")
    String alertNoWake(long minutes);

    @Text(zh = "在 {{time}}（约 {{minutes}} 分钟前）",
          en = "at {{time}} (about {{minutes}} minutes ago)")
    String alertWakeAt(String time, long minutes);

    /**
     * 持仓事件：sim 在止损/强平/限价单开出新仓那一刻发来的（止盈不叫醒）。只报事件本身，
     * 净盈亏和当时的计划在【自上次唤醒以来】对账块里，不在这儿重复
     */
    @Text(zh = "持仓事件（{{time}}）：{{detail}}",
          en = "Position event ({{time}}): {{detail}}")
    String eventHeader(String time, String detail);

    /** 盯盘条件命中：模型自己布的，念回条件、命中价、它是哪一轮布的和当时的备注 */
    @Text(zh = "盯盘条件命中（{{time}}）：{{detail}}。这条是 {{setAt}} 那一轮布的，你当时的备注：{{note}}",
          en = "Watch condition hit ({{time}}): {{detail}}. You set it in the {{setAt}} round; your note then: {{note}}")
    String watchHeader(String time, String detail, String setAt, String note);

    /** 权益回落警报：权益从上次回落警报以来的最高点回落到了委托人设的比例。叫醒的是一轮整盘的，走法和例行轮一样 */
    @Text(zh = """
            权益回落警报（{{time}}）：账户权益现在 {{equity}} USDT，上次回落警报以来最高到过 {{peak}} USDT（{{peakTime}}），回落 \
            {{drop}}%，到了委托人设的 {{threshold}}%。""",
          en = """
            Equity drawdown alert ({{time}}): account equity is now {{equity}} USDT; its high since the last drawdown alert was \
            {{peak}} USDT ({{peakTime}}); it is down {{drop}}%, reaching the {{threshold}}% your owner set.""")
    String equityDropHeader(String time, String equity, String peak, String peakTime, String drop, String threshold);

    /** 被它叫醒的整盘轮，第一段的问题前面多问这一句 */
    @Text(zh = "先回答：你现在持有和挂着的方向，和现在的行情是对得上，还是已经对不上了。",
          en = """
            Answer this first: do the directions you currently hold and have pending orders in still fit the market now, or no \
            longer fit it?""")
    String equityDropQuestion();

    /** 被它叫醒的那一轮没跑成：下一次整盘轮在【自上次唤醒以来】里补报 */
    @Text(zh = """
            - 权益回落警报在 {{time}} 触发过，被它叫醒的那一轮没跑成（本轮才告诉你）：账户权益当时 {{equity}} USDT，\
            上次回落警报以来最高到过 {{peak}} USDT（{{peakTime}}），回落 {{drop}}%，到了委托人设的 {{threshold}}%""",
          en = """
            - An equity drawdown alert fired at {{time}}, but the round it woke did not complete (you are only told now): account \
            equity was {{equity}} USDT then; its high since the last drawdown alert was {{peak}} USDT ({{peakTime}}); it was down \
            {{drop}}%, reaching the {{threshold}}% your owner set""")
    String equityDropMissed(String time, String equity, String peak, String peakTime, String drop, String threshold);

    /** 几件事一起把它叫醒时，前面加这一句 */
    @Text(zh = "接连发生了 {{n}} 件事，按先后：",
          en = "{{n}} things happened in a row, in order:")
    String batch(int n);
}
