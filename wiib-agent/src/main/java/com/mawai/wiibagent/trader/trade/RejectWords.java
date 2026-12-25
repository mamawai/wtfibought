package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.util.Set;

/** 写工具自己的拒因（护栏之外的那些），用途和 {@link GuardWords} 一样。 */
public interface RejectWords {

    RejectWords REJECT = Texts.of(RejectWords.class);

    @Text(zh = "这档下单结果未知，可能已经成交。先调用 get_account 核对持仓和挂单，切勿直接重复下单",
          en = """
            the outcome of this entry order is unknown and it may already have filled. Call get_account first to check positions \
            and pending orders; do not simply place it again""")
    String orderUnknown();

    @Text(zh = "{{reason}}；本次已挂上的 {{n}} 档已全部撤回，没有留下任何订单",
          en = "{{reason}}; the {{n}} entries already pending from this call were all withdrawn, no order is left")
    String entriesWithdrawn(String reason, int n);

    @Text(zh = "symbol不是委托人选的可交易币，可交易: {{whitelist}}，你给了{{given}}。重试时必须完整给出全部参数，不能只给改动项",
          en = """
            symbol is not one of the tradable symbols your owner chose; tradable: {{whitelist}}, you gave {{given}}. On a retry \
            you must pass every parameter again, not only the ones you changed""")
    String symbolNotWhitelisted(Set<String> whitelist, String given);

    @Text(zh = "positionId不存在，请先 get_account 查当前持仓",
          en = "no such positionId - call get_account for your current positions")
    String positionIdNotFound();

    @Text(zh = "orderId不在当前挂单里，请先 get_account 查当前挂单",
          en = "no such orderId among your pending orders - call get_account for the current ones")
    String orderIdNotFound();

    @Text(zh = "撤单的 reason 必填（平台规则）",
          en = "reason is required for cancelling an order (platform rule)")
    String cancelReasonRequired();

    @Text(zh = "orderIds 至少要给一张挂单的 id",
          en = "orderIds needs at least one pending order id")
    String orderIdsRequired();

    @Text(zh = "必须给reason：说明为什么现在改止损（会进公开修订历史；平台规则）",
          en = "reason is required: say why you are changing the stop now (it goes into the public revision history; platform rule)")
    String stopReasonRequired();

    @Text(zh = "必须给reason：说明为什么现在改止盈（会进公开修订历史；平台规则）",
          en = "reason is required: say why you are changing the take-profit now (it goes into the public revision history; platform rule)")
    String targetReasonRequired();

    @Text(zh = """
            这个仓位和同方向还挂着的入场单上已经有 {{hanging}} 个止盈价位，本次的新价位会并进去，一个仓位最多 {{limit}} \
            个（同价算一个；平台规则）。少带几档、改用已有的价位，或者这次不带 takeProfits，之后用 set_take_profit 统一改""",
          en = """
            this position and its same-side pending entries already carry {{hanging}} take-profit prices; the new prices in this \
            order are merged in, and a position holds at most {{limit}} (equal prices count once; platform rule). Bring fewer \
            rungs, reuse existing prices, or leave takeProfits out and re-ladder everything with set_take_profit later""")
    String targetRungsOnAdd(int hanging, int limit);

    @Text(zh = "止损价站错边：当前现价{{mark}}，{{rule}}，你给的{{given}}会立刻触发＝变相市价平仓",
          en = """
            the stop is on the wrong side: the mark price is {{mark}}, {{rule}}, and the {{given}} you gave would trigger \
            instantly - a market exit in disguise""")
    String stopWrongSide(String mark, String rule, String given);

    @Text(zh = "LONG止损必须低于现价",
          en = "a LONG stop must be below the mark price")
    String stopRuleLong();

    @Text(zh = "SHORT止损必须高于现价",
          en = "a SHORT stop must be above the mark price")
    String stopRuleShort();

    @Text(zh = "预案的 MOVE_STOP 只能把止损收紧（平台规则；多单上移/空单下移，当前止损{{current}}）",
          en = "a standing order's MOVE_STOP can only tighten the stop (platform rule; LONG up, SHORT down; current stop {{current}})")
    String stopOnlyTighter(String current);

    @Text(zh = "止盈价站错边：当前现价{{mark}}，{{rule}}，你给的{{given}}会立刻触发＝变相市价平仓",
          en = """
            the take-profit is on the wrong side: the mark price is {{mark}}, {{rule}}, and the {{given}} you gave would trigger \
            instantly - a market exit in disguise""")
    String targetWrongSide(String mark, String rule, String given);

    @Text(zh = "LONG每档止盈必须高于现价",
          en = "every LONG take-profit rung must be above the mark price")
    String targetRuleLong();

    @Text(zh = "SHORT每档止盈必须低于现价",
          en = "every SHORT take-profit rung must be below the mark price")
    String targetRuleShort();

    @Text(zh = "该持仓已有计划，计划写下后不能改（平台规则）；加仓时写的新论点会覆盖旧的，平仓后重开会立新计划",
          en = """
            this position already has a plan, and a plan cannot be changed once written (platform rule); adding to the position \
            overwrites it with the thesis written for the add, and closing and reopening files a new plan""")
    String planAlreadyExists();

    @Text(zh = "本轮已超时（预算耗尽），不再执行任何交易动作（平台规则），本次调用未发出",
          en = "this round is out of time (budget exhausted); no further trading action runs (platform rule) and this call was not sent")
    String expired();

    @Text(zh = "这一轮还没进交易决策段，不能开仓、加仓或反手（平台规则）；先写完本轮看法块，到交易决策段再决定。本次调用未发出。",
          en = """
            This round has not reached the trading-decision part yet, so opening, adding and reversing are unavailable (platform \
            rule). Finish this round's views block first and decide in the trading-decision part. This call was not sent.""")
    String openingStage();

    @Text(zh = "这一轮只处理 {{symbol}}，{{given}} 不归这一轮管（平台规则），本次调用未发出。别的币由它自己的那一轮和例行轮处理",
          en = """
            This round handles {{symbol}} only; {{given}} is outside it (platform rule) and this call was not sent. Other symbols \
            are handled by their own rounds and the routine round""")
    String otherSymbol(String symbol, String given);

    /** 影子单：同一个币同一个方向只留一张 */
    @Text(zh = """
            {{symbol}} {{side}} 已有一张影子单开着（{{placed}} 记的，入场 {{entry}}，止损 {{stop}}，目标 {{target}}），\
            出结果或到期（{{expires}}）之前不能再记（平台规则）""",
          en = """
            {{symbol}} {{side}} already has a shadow order open (recorded {{placed}}, entry {{entry}}, stop {{stop}}, target \
            {{target}}); no new one can be recorded until it has a result or expires ({{expires}}) (platform rule)""")
    String shadowAlreadyOpen(String symbol, String side, String placed, String entry, String stop, String target, String expires);

    /** 模拟盘没回建单结果：行留着，之后同步时确认 */
    @Text(zh = "这张影子单可能已经记下了（模拟盘没回结果），之后会自动确认；别再记同一张",
          en = """
            This shadow order may already be recorded (the simulator did not answer); it will be confirmed automatically. Do not \
            record the same one again""")
    String shadowUnknown();

    /** 几轮同时在跑：动手前发现这个币在它上次查看之后变了，这次不执行，先把变化告诉它（TradeTools.changedSince） */
    @Text(zh = """
            这次 {{tool}} 没有执行。{{symbol}} 在你上次查看之后变了{{by}}。你上次看到的：{{before}}。现在：{{now}}。仍要做，\
            就按最新状态重新提交。""",
          en = """
            This {{tool}} was not executed. {{symbol}} has changed since you last looked{{by}}. What you last saw: {{before}}. \
            Now: {{now}}. If you still want it, submit again against the latest state.""")
    String changed(String tool, String symbol, String by, String before, String now);

    @Text(zh = """
            这次 {{tool}} 没有执行。别的币的仓位在你上次查看之后变了{{by}}。你上次看到的：{{before}}。现在：{{now}}。仍要做，\
            就按最新状态重新提交。""",
          en = """
            This {{tool}} was not executed. Positions on other symbols have changed since you last looked{{by}}. What you last \
            saw: {{before}}. Now: {{now}}. If you still want it, submit again against the latest state.""")
    String othersChanged(String tool, String by, String before, String now);

    /** 是另一轮动的就跟上这半句，一笔一句 */
    @Text(zh = "：{{changes}}",
          en = ": {{changes}}")
    String changedBy(String changes);

    @Text(zh = "；",
          en = "; ")
    String changeSep();

    @Text(zh = "{{round}}在 {{time}} 做了 {{action}}",
          en = "{{round}} did {{action}} at {{time}}")
    String changedLine(String round, String time, String action);

    @Text(zh = "看整盘的那一轮",
          en = "the whole-board round")
    String roundBook();

    @Text(zh = "只处理 {{symbol}} 的那一轮",
          en = "the round handling {{symbol}}")
    String roundSingle(String symbol);

    @Text(zh = """
            UNKNOWN: 下单结果未知，sim 未在重试内确认，这笔单可能已经成交。请先调用 get_account 核对持仓/挂单，切勿直接重复下单。\
            原因: {{cause}}""",
          en = """
            UNKNOWN: the order outcome is unknown - sim did not confirm within the retries, so it may well have filled. Call \
            get_account to reconcile your positions and pending orders before doing anything; do not simply place it again. \
            Cause: {{cause}}""")
    String unknown(String cause);

    @Text(zh = "旧仓已被强平，未发起反向开仓。",
          en = "The old position was liquidated. The opposite opening order was not sent.")
    String reverseLiquidated();
}
