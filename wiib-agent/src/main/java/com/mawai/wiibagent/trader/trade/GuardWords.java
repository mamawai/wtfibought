package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

/**
 * 风险护栏的拒因。两处用途：回给模型让它改正，以及落进 actions_json 在竞技场时间线上公开。
 * 所以跟 trader 委托人的语言走——英文 trader 的公开时间线上不该出现中文拒因。
 */
public interface GuardWords {

    GuardWords GUARD = Texts.of(GuardWords.class);

    @Text(zh = "symbol不是委托人选的可交易币，可交易: {{whitelist}}",
          en = "symbol is not one of the tradable symbols your owner chose; tradable: {{whitelist}}")
    String symbolNotWhitelisted(Set<String> whitelist);

    @Text(zh = "side必须是LONG或SHORT",
          en = "side must be LONG or SHORT")
    String sideInvalid();

    @Text(zh = "entries必须有1到{{max}}档，省略limitPrice的市价档最多一档（平台规则）",
          en = "entries must contain 1 to {{max}} rungs, with at most one market rung omitting limitPrice (platform rule)")
    String entryRungsInvalid(int max);

    @Text(zh = "同向仓位、挂单和本次入场的合计名义额{{notional}}超出{{leverage}}倍杠杆允许范围，名义额上限为{{cap}}（不含）",
          en = """
            the same-side position, same-side pending orders and this batch's entries total {{notional}} notional, above what the \
            notional brackets allow at {{leverage}}x leverage; the notional cap is {{cap}} (exclusive)""")
    String bracketExceeded(String notional, int leverage, String cap);

    @Text(zh = "数量必须为正数",
          en = "quantity must be positive")
    String quantityPositive();

    /** 交易所过滤器（TradeFilterDefaults）：sim 拒了只回通用文案，护栏先拒并把数字说清 */
    @Text(zh = "{{symbol}} 的数量必须是 {{step}} 的整数倍且不低于 {{min}}，你给了 {{given}}",
          en = "{{symbol}} quantity must be a multiple of {{step}} and at least {{min}}; you gave {{given}}")
    String qtyStep(String symbol, String step, String min, String given);

    @Text(zh = "{{symbol}} 这单名义价值 {{notional}} USDT，低于交易所最小 {{min}} USDT",
          en = "{{symbol}} notional {{notional}} USDT is below the exchange minimum of {{min}} USDT")
    String minNotional(String symbol, String notional, String min);

    @Text(zh = "杠杆必须在{{min}}~{{max}}倍之间（委托人设定，不可协商），你给了{{given}}",
          en = "leverage must land within {{min}}~{{max}}x (set by your owner, not negotiable); you gave {{given}}")
    String leverageRange(int min, int max, String given);

    @Text(zh = "playType必须是: {{types}}（平台规则）",
          en = "playType must be one of: {{types}} (platform rule)")
    String playTypeInvalid(Set<String> types);

    @Text(zh = "必须给invalidationCondition失效条件：这个论点错了的条件（平台规则）",
          en = "invalidationCondition is required: the condition under which this thesis is wrong (platform rule)")
    String invalidationRequired();

    /** 开仓时写下的行情判断：只查写没写 */
    @Text(zh = "marketState必须是: {{states}}（TRENDING 单边、RANGING 震荡、UNSURE 说不准；平台规则）",
          en = """
            marketState must be one of: {{states}} (TRENDING = trending, moving one way; RANGING = ranging, going back and forth; \
            UNSURE = unsure, cannot tell; platform rule)""")
    String marketStateInvalid(List<String> states);

    @Text(zh = "必须给marketView：你对现在行情的看法（平台规则）",
          en = "marketView is required: your view of the market right now (platform rule)")
    String marketViewRequired();

    @Text(zh = "设了止盈就必须给targetBasis：这些目标价的依据（平台规则）",
          en = "with take-profits set, targetBasis is required: what the targets are based on (platform rule)")
    String targetBasisRequired();

    /** 只查写没写，不看写的什么 */
    @Text(zh = "必须给offPlan：这笔和你上次写的等待、这一轮写的看法哪里对不上、为什么还做，都对得上就只写一个「无」字（平台规则）",
          en = """
            offPlan is required: where this trade does not match the waiting line you last wrote or the view you wrote this \
            round and why you still take it, or just the word none when everything matches (platform rule)""")
    String offPlanRequired();

    @Text(zh = "限价偏离现价{{pct}}%，超过5%上限（平台规则；现价{{mark}}）",
          en = "the limit price is {{pct}}% away from the mark price, over the 5% cap (platform rule; mark price {{mark}})")
    String limitTooFar(BigDecimal pct, String mark);

    // set_watch 的拒因
    @Text(zh = "这个币平台没在采，布不了盯盘条件。可以布的: {{symbols}}",
          en = "the platform does not track this symbol, so no watch condition can be set on it. Watchable: {{symbols}}")
    String watchSymbolInvalid(Set<String> symbols);

    @Text(zh = """
            盯盘条件要挂在一个可交易币名下（平台规则），命中时叫醒的是处理那个币的那一轮：{{given}} 不是可交易币。用 forSymbol \
            写明这组条件是为哪个币布的，可选: {{whitelist}}""",
          en = """
            watch conditions must belong to a tradable symbol (platform rule), because a hit wakes the round that handles that \
            symbol: {{given}} is not tradable. Use forSymbol to say which symbol these conditions are set for, one of: \
            {{whitelist}}""")
    String watchForInvalid(String given, Set<String> whitelist);

    @Text(zh = "{{side}}的盯盘条件一个币只能布一条（平台规则），你给了 {{given}} 条",
          en = "at most one {{side}} watch condition per symbol (platform rule), you gave {{given}}")
    String watchOnePerSide(String side, long given);

    // 条件分三路，拒因里念的是哪一路
    @Text(zh = "向上（TOUCH_ABOVE / CLOSE_ABOVE）",
          en = "upward (TOUCH_ABOVE / CLOSE_ABOVE)")
    String watchSideUp();

    @Text(zh = "向下（TOUCH_BELOW / CLOSE_BELOW）",
          en = "downward (TOUCH_BELOW / CLOSE_BELOW)")
    String watchSideDown();

    @Text(zh = "到时刻（AT_TIME）",
          en = "AT_TIME")
    String watchSideTime();

    @Text(zh = "kind 必须是: {{kinds}}",
          en = "kind must be one of: {{kinds}}")
    String watchKindInvalid(List<String> kinds);

    @Text(zh = "{{kind}} 必须给 level 价位（正数）",
          en = "{{kind}} needs a positive level")
    String watchLevelRequired(String kind);

    @Text(zh = "CLOSE_ABOVE / CLOSE_BELOW 必须给 period，可选: {{periods}}",
          en = "CLOSE_ABOVE / CLOSE_BELOW need a period, one of: {{periods}}")
    String watchPeriodInvalid(List<String> periods);

    @Text(zh = "AT_TIME 的 at 要写成新加坡时间 yyyy-MM-dd HH:mm，你给了 {{given}}；现在是 {{now}}",
          en = "AT_TIME needs at as Singapore time yyyy-MM-dd HH:mm, you gave {{given}}; it is now {{now}}")
    String watchTimeInvalid(String given, String now);

    @Text(zh = "AT_TIME 的时刻 {{given}} 已过去，现在是 {{now}}",
          en = "the AT_TIME moment {{given}} has already passed; it is now {{now}}")
    String watchTimePast(String given, String now);

    @Text(zh = "watches 必填：传该币从现在起要盯的全部条件；要清掉就传空数组 []",
          en = "watches is required: pass the symbol's whole set of conditions from now on; to clear it pass an empty array []")
    String watchListRequired();

    @Text(zh = "{{kind}} {{level}} 已被现价 {{mark}} 越过，布下去会立刻触发；要盯的是还没到的价位（平台规则）",
          en = """
            the mark price {{mark}} has already passed {{kind}} {{level}}, so it would fire at once - watch a level that has not \
            been reached yet (platform rule)""")
    String watchAlreadyMet(String kind, String level, String mark);

    @Text(zh = "{{kind}} 这条没写 note：给下一轮自己的一句话，这条命中意味着什么（平台规则）",
          en = "the {{kind}} condition has no note: one sentence to your next self about what it means when it fires (platform rule)")
    String watchNoteRequired(String kind);

    @Text(zh = "{{kind}} 这条的 note 有 {{given}} 字，超过上限 {{max}} 字（平台规则）",
          en = "the {{kind}} condition's note is {{given}} characters long, over the limit of {{max}} (platform rule)")
    String watchNoteTooLong(String kind, int given, int max);

    @Text(zh = """
            action 不合规：type 只能是 MOVE_STOP（要 positionId 和正的 stopLossPrice）、CLOSE（要 positionId 和 closePercent，大于 \
            0、不超过 100）、CANCEL_ORDER（要 orderId）""",
          en = """
            invalid action: type must be MOVE_STOP (needs positionId and a positive stopLossPrice), CLOSE (needs positionId and \
            closePercent, above 0 and at most 100) or CANCEL_ORDER (needs orderId)""")
    String watchActionInvalid();

    @Text(zh = "{{symbol}}已有{{lev}}倍仓位/挂单，同币杠杆必须一致（交易所规则），本次也得用{{lev}}倍",
          en = """
            {{symbol}} already has a position/pending order at {{lev}}x; leverage must match across one symbol (exchange rule), so \
            use {{lev}}x here too""")
    String symbolLeverageMismatch(String symbol, int lev);

    @Text(zh = "委托人设定只允许同时持有一个仓位，当前已占用：{{occupied}}。要换标的先平掉现有仓位",
          en = "your owner allows only one position at a time and the slot is taken: {{occupied}}. Close it before switching symbols")
    String singlePositionOnly(String occupied);

    @Text(zh = "、",
          en = ", ")
    String occupiedSep();

    @Text(zh = "{{symbol}}已有反向仓位，委托人未开启多空双开——同一个币不能同时做多做空",
          en = """
            {{symbol}} already has an opposite position and your owner has not enabled hedging - one symbol cannot be long and \
            short at once""")
    String hedgeNotAllowed(String symbol);

    @Text(zh = """
            本次与同向挂单的合计保证金{{margin}}占权益{{pct}}%，超过委托人设定的上限{{max}}%。扣掉同向挂单已占的部分，\
            按本次加权均价和{{lev}}倍杠杆，本次各档合计数量最多 {{qtyMax}}""",
          en = """
            this batch plus same-side pending orders take {{margin}} of margin, {{pct}}% of equity, above your owner's {{max}}% \
            cap. After subtracting the margin that same-side pending orders already take, at this batch's weighted entry price \
            and {{lev}}x leverage, the total quantity of this batch's rungs can be at most {{qtyMax}}""")
    String marginOverMax(BigDecimal margin, String pct, String max, int lev, String qtyMax);

    @Text(zh = "必须设置止损价（平台规则）",
          en = "a stop-loss price is required (platform rule)")
    String stopLossRequired();

    @Text(zh = "止损价必须为正数，你给了{{given}}（多半是重试时漏传了stopLossPrice）：入场参考{{entry}}，{{hint}}",
          en = """
            the stop-loss price must be positive; you gave {{given}} (most likely stopLossPrice was dropped on a retry). Entry \
            reference {{entry}}, {{hint}}""")
    String stopLossPositive(String given, String entry, String hint);

    @Text(zh = "LONG止损须落在0与入场价之间",
          en = "a LONG stop must sit between 0 and the entry price")
    String stopLossHintLong();

    @Text(zh = "SHORT止损须高于入场价",
          en = "a SHORT stop must sit above the entry price")
    String stopLossHintShort();

    @Text(zh = "止损价方向错误：{{rule}}（入场参考{{entry}}）",
          en = "the stop-loss is on the wrong side: {{rule}} (entry reference {{entry}})")
    String stopLossDirection(String rule, String entry);

    @Text(zh = "LONG止损须低于入场价",
          en = "a LONG stop must be below the entry price")
    String stopLossRuleLong();

    @Text(zh = "SHORT止损须高于入场价",
          en = "a SHORT stop must be above the entry price")
    String stopLossRuleShort();

    @Text(zh = """
            takeProfits 不合规：最多 {{max}} 档（平台规则），每档要有正的 price 和 percent（这一档平掉仓位的百分之几），各档 \
            percent 合计不超过 100。不设止盈就不传 takeProfits""",
          en = """
            invalid takeProfits: at most {{max}} rungs (platform rule), each with a positive price and a positive percent (the \
            share of the position that rung closes), percents summing to at most 100. To set no take-profit, leave takeProfits out""")
    String targetRungsInvalid(int max);

    @Text(zh = "第 {{n}} 档止盈按占比折成数量不足 {{symbol}} 的一个数量步长（仓位数量 {{quantity}}）：调大这一档的占比，或并到别的档",
          en = """
            take-profit rung {{n}} works out to less than one quantity step of {{symbol}} (position quantity {{quantity}}): raise \
            that rung's percent or merge it into another rung""")
    String targetRungTooSmall(int n, String symbol, String quantity);

    @Text(zh = "止盈价方向错误：{{rule}}",
          en = "the take-profit is on the wrong side: {{rule}}")
    String takeProfitDirection(String rule);

    @Text(zh = "LONG每档止盈须高于入场价",
          en = "every LONG take-profit rung must be above the entry price")
    String takeProfitRuleLong();

    @Text(zh = "SHORT每档止盈须低于入场价",
          en = "every SHORT take-profit rung must be below the entry price")
    String takeProfitRuleShort();

    // open_shadow 的拒因
    @Text(zh = "影子单必须有 targetPrice 目标价（平台规则）",
          en = "a shadow order needs a targetPrice (platform rule)")
    String shadowTargetRequired();

    @Text(zh = "影子单要写 whyNot：一句话说为什么不真做（平台规则）",
          en = "a shadow order needs whyNot: one sentence on why you are not taking it for real (platform rule)")
    String shadowWhyNotRequired();

    @Text(zh = "止损离入场参照价 {{entry}} 只有 {{distance}}：影子单的止损离入场价不能小于来回手续费的 2 倍（平台规则），这一张至少要 {{min}}",
          en = """
            the stop is only {{distance}} from the entry reference {{entry}}: a shadow order's stop must be at least twice the \
            round-trip fees away from the entry (platform rule), which for this one is {{min}}""")
    String shadowStopTooClose(String entry, String distance, String min);

    @Text(zh = "lifeHours 要在 {{min}} 到 {{max}} 小时之间，你给了 {{given}}（平台规则）",
          en = "lifeHours must be from {{min}} to {{max}} hours; you gave {{given}} (platform rule)")
    String shadowLifeRange(int min, int max, int given);
}
