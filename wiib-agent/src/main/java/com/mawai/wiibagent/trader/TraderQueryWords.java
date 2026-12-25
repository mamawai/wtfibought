package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** trader 只读工具返回的 JSON 里的说明字段，喂给对话模型看（见 {@link TraderChatService}）。 */
public interface TraderQueryWords {

    TraderQueryWords TRADER_QUERY = Texts.of(TraderQueryWords.class);

    @Text(zh = "全天",
          en = "all day")
    String wakeWindowAllDay();

    @Text(zh = "{{window}}（新加坡时间，时段外不例行唤醒也不警报）",
          en = "{{window}} (Singapore time; outside the window there are no scheduled wake-ups and no alerts)")
    String wakeWindowNote(String window);

    @Text(zh = "{{min}}~{{max}}倍",
          en = "{{min}}~{{max}}x")
    String leverage(int min, int max);

    @Text(zh = "经验提醒全文：每天整理记忆时写下的；trader 每轮先判断各币是什么行情，只看对应那种行情的行情经验，自己的毛病每轮都看",
          en = """
            Full experience reminders, written in the daily memory update; each round the trader first judges what kind of market \
            each symbol is in and only sees the market experience for that kind, while its own mistakes it sees every round""")
    String memoryNote();

    @Text(zh = """
            TRADE=K线收盘唤醒 ALERT=波动警报唤醒 MANUAL=委托人手动唤醒 EVENT=持仓事件唤醒（止损/强平/限价成交） \
            WATCH=它自己布的盯盘条件命中 DRAWDOWN=权益回落警报唤醒（权益从上次回落警报以来的最高点回落到委托人设的比例） \
            REVIEW=整理记忆（每天一篇，reasoning是这一篇改了哪些经验提醒和整理后的全文） \
            PRESET=它布的预案命中后平台代它执行的动作（移止损/平仓/撤单，没跑模型，reasoning是条件与执行结果）""",
          en = """
            TRADE=candle-close wake-up ALERT=volatility-alert wake-up MANUAL=owner's manual wake-up EVENT=position-event wake-up \
            (stop / liquidation / limit fill) WATCH=one of its own watch conditions hit DRAWDOWN=equity-drawdown-alert wake-up \
            (equity fell from its high since the last drawdown alert by the percentage the owner set) REVIEW=memory update (one a \
            day; reasoning is which experience reminders it changed and the full text after it) PRESET=an action the platform \
            carried out for it when one of its standing orders fired (stop moved / position closed / order cancelled; no model \
            run, reasoning is the condition and the outcome)""")
    String kindNote();

    @Text(zh = """
            invalidationCondition 是开仓时立的失效条件；marketState 是开仓时它对行情的判断（TRENDING 单边 / RANGING 震荡 / UNSURE \
            说不准），marketView 是它写的行情看法，targetBasis 是它写的这些目标价的依据，老计划没有这三项；targets \
            是开仓时设的止盈分档（price 价位、percent 平掉仓位的百分之几），空数组=没设止盈；revisions 是止损止盈、\
            预案执行的修订留痕""",
          en = """
            invalidationCondition is the invalidation condition set when the position was opened; marketState is its judgement of \
            the market at entry (TRENDING = trending, moving one way / RANGING = ranging, going back and forth / UNSURE = unsure, \
            cannot tell), marketView the view of the market it wrote, targetBasis what it wrote the targets are based on - older \
            plans have none of the three; targets \
            are the take-profit rungs set at entry (price, and percent of the position that rung closes), an empty array means no \
            take-profit was set; revisions is the audit trail of stop-loss/take-profit moves and standing orders carried out""")
    String planNote();

    @Text(zh = """
            closeManner 是了结方式：stopLoss=止损带走 takeProfit=到目标位 manual=它自己平的（调工具平的，或它布的预案平的，看 \
            closedByPreset） liquidated=强平 UNKNOWN=判不出；marketState / marketView / targetBasis 是开仓时它写的行情判断、\
            行情看法和目标依据，老单子没有；count/wins/totalClosedPnl 只统计本次返回的这几笔""",
          en = """
            closeManner is how the position ended: stopLoss=stopped out takeProfit=hit the target manual=it closed it itself (with \
            a tool, or by one of its standing orders; see closedByPreset) liquidated=force-liquidated UNKNOWN=could not tell; \
            marketState / marketView / targetBasis are the market judgement, market view and target basis it wrote at entry, \
            absent on older trades; count/wins/totalClosedPnl cover only the trades returned here""")
    String tradeNote();

    @Text(zh = "kind 只能是 TRADE / ALERT / MANUAL / EVENT / WATCH / DRAWDOWN / REVIEW，收到的是 {{kind}}；不传 kind 就是全部",
          en = "kind must be one of TRADE / ALERT / MANUAL / EVENT / WATCH / DRAWDOWN / REVIEW, got {{kind}}; omit kind for all of them")
    String unknownKind(String kind);

    @Text(zh = "这位用户还没有创建 AI Trader，可以去「我的 Trader」页创建一个",
          en = "This user has not created an AI Trader yet; one can be created on the \"My Trader\" page")
    String noTrader();

    @Text(zh = "pnlPct 是本局收益率（%，相对本局初始资金）；intervalCode 是心跳周期，即多久醒一次",
          en = """
            pnlPct is the return of the current game (%, against the game's starting balance); intervalCode is the heartbeat - how \
            often it wakes""")
    String listNote();

    @Text(zh = "名下没有叫「{{name}}」的交易员（按名字找，不分大小写）；名下的交易员都在 traders 里",
          en = "The user has no trader named \"{{name}}\" (names match case-insensitively); their traders are listed in traders")
    String unknownName(String name);

    @Text(zh = "用户没在选择卡上选交易员，这一轮已结束",
          en = "The user did not pick a trader on the picker card; this turn has ended")
    String notPicked();

    @Text(zh = "这里只能查交易员「{{name}}」",
          en = "Only the trader \"{{name}}\" can be looked up here")
    String onlyThis(String name);
}
