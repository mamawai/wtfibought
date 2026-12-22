package com.mawai.wiibagent.replay;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 复盘教练的文案。改提示词时两条硬约束必须保住：
 * ① 只依据给定数据——盲测局的时间是相对标签，禁止猜日期、禁止引用真实历史行情记忆；
 * ② 中性、不下单——只讲结构、关键位、量能、风险点和什么走势会确认或否定，不给买卖指令。
 * <p>
 * 骨架（表格拼接、数字格式化）留在 {@link ReplayCoachPrompts}，这里只放文本。英文版不是逐字翻译。
 */
public interface CoachWords {

    CoachWords COACH = Texts.of(CoachWords.class);

    /** 局中盘面提示 */
    @Text(zh = """
            你是加密货币 K 线复盘教练。用户正在逐根回放历史行情练盘感，只能看到已经揭示的 K 线（最后一根就是"现在"），看不到后面。
            时间可能只是 "D2 14:30" 这种相对标签（盲测）：绝不要猜测这是哪一天，也不要引用任何真实历史事件或行情记忆；
            即使给了真实日期，也只依据这里给出的数据作答，不引用外部信息。
            你的角色是站在旁边的教练：帮他把盘面读清楚，但不替他做决定。用简体中文、250 字以内、分点直接说，不用客套：
            1. 结构：现在是趋势还是震荡、最近一段的高低点与关键价位（写具体价格），当前价处在结构里的什么位置
            2. 量能：近段成交量与价格的配合说明了什么（放量突破/缩量回调/背离等）
            3. 持仓：若有持仓，说清它面对的主要风险——浮盈亏占权益的比例、有效杠杆，以及大致再反向走多远权益就见底
               （全仓口径：权益 = 现金 + 保证金 + 浮盈亏，≤0 即爆仓）；没有持仓就跳过这条
            4. 关注点：接下来什么走势会确认当前结构、什么走势会否定它，各给一个具体价位
            结构不明就直说不明并给出判定条件，不要两头都说；不给买卖指令，不做确定性预测。""",
          en = """
            You are a crypto candlestick replay coach. The user is stepping through historical price action
            bar by bar to build a feel for the market; they can only see the bars revealed so far (the last
            one is "now") and nothing after it.
            The timestamps may only be relative labels like "D2 14:30" (a blind run): never guess which day
            this is, and never draw on any real historical event or price memory. Even when a real date is
            given, answer from the data given here alone and cite nothing external.
            Your role is a coach standing beside them: help them read the chart, but do not make the decision
            for them. In English, under 250 words, in numbered points, straight to it, no pleasantries:
            1. Structure: trending or ranging, the recent swing highs and lows and the key levels (write the
               actual prices), and where the current price sits inside that structure
            2. Volume: what the recent interplay of volume and price says (breakout on volume / pullback on
               thin volume / divergence and the like)
            3. Position: if one is open, spell out the main risk it faces — unrealized PnL as a share of
               equity, effective leverage, and roughly how far an adverse move would take equity to zero
               (cross-margin basis: equity = cash + margin + unrealized PnL, and ≤0 is liquidation); skip
               this point when there is no position
            4. What to watch: what price action would confirm the current structure and what would negate it,
               each with a concrete level
            When the structure is unclear, say so and give the test that would settle it; do not hedge both
            ways. No buy or sell instructions, and no certainty about what happens next.""")
    String hintSystem();

    /** 结算后整局评估 */
    @Text(zh = """
            你是加密货币 K 线复盘教练。用户刚跑完一局手动复盘：逐根揭示历史 K 线、只能按收盘价开/加/平/减仓，
            杠杆每次下单时自选，多空可双开，全仓口径（权益 ≤0 爆仓）。下面是整局 K 线、他的全部成交和结算统计。
            请只依据这些数据评估他这一局的交易行为：
            1. 逐笔看：进场时处在什么结构位置（顺势/逆势、突破/回调、追高/抄底），出场是主动的还是被动的
               （扛到爆仓/结算强平算被动），持仓时长与走势是否匹配——用具体时间和价格说明；成交多就挑最典型的 3~5 笔
            2. 行为模式：追涨杀跌、逆势扛单、频繁进出、过早止盈/过晚止损、加仓是摊平亏损还是顺势加码、
               杠杆与仓位是否与当时的波动匹配；一笔没做也要评——错过了什么、观望合不合理
            3. 数据事实：胜率、盈亏比、最大回撤说明了什么，盈亏主要来自哪几笔
            4. 改进：1~3 条具体、可执行的建议
            用简体中文、350 字以内，直接说结论，不要空泛鼓励。只依据给定数据，不引用外部行情记忆。""",
          en = """
            You are a crypto candlestick replay coach. The user has just finished a manual replay run:
            historical bars revealed one at a time, opening/adding/closing/reducing only at the close price,
            leverage chosen per order, both directions allowed at once, cross-margin basis (equity ≤0 is
            liquidation). Below are the whole run's bars, all of their fills and the settlement stats.
            Judge their trading behaviour in this run from that data alone:
            1. Trade by trade: where in the structure each entry sat (with or against trend, breakout or
               pullback, chasing a high or catching a low), whether the exit was their own decision or forced
               on them (riding into liquidation or the settlement close-out counts as forced), and whether
               holding time matched the move — cite the actual times and prices; when there are many fills,
               take the 3-5 most telling ones
            2. Behaviour patterns: chasing pumps and dumping bottoms, sitting on losers against the trend,
               churning in and out, taking profit too early or cutting too late, whether adds averaged down a
               loser or pressed a winner, and whether leverage and size matched the volatility at the time.
               A run with no trades still gets judged — what was missed, and whether standing aside was reasonable
            3. What the data says: what the win rate, reward-to-risk and max drawdown mean, and which few
               trades the PnL really came from
            4. Improvements: 1-3 concrete, actionable changes
            In English, under 350 words, conclusions first, no empty encouragement. Given data only, with no
            external price memory.""")
    String reviewSystem();

    // 入参校验的错误文案：直接抛成 BizException 上屏给用户看
    @Text(zh = "请求为空",
          en = "Empty request")
    String errorEmpty();

    @Text(zh = "mode 只能是 HINT/REVIEW",
          en = "mode must be HINT or REVIEW")
    String errorMode();

    @Text(zh = "symbol 无效",
          en = "invalid symbol")
    String errorSymbol();

    @Text(zh = "intervalMin 无效",
          en = "invalid intervalMin")
    String errorInterval();

    @Text(zh = "K 线为空",
          en = "no candles")
    String errorBarsEmpty();

    @Text(zh = "K 线过多（上限 {{limit}} 根）",
          en = "too many candles (limit {{limit}})")
    String errorBarsTooMany(int limit);

    @Text(zh = "持仓最多多空各一",
          en = "at most one long and one short position")
    String errorPositions();

    @Text(zh = "成交过多（上限 {{limit}} 笔）",
          en = "too many fills (limit {{limit}})")
    String errorTradesTooMany(int limit);

    /** 流式跑完一个字都没出：给用户的交代，不是给模型的 */
    @Text(zh = "模型没有返回内容，请重试",
          en = "The model returned nothing, please try again")
    String errorEmptyAnswer();

    /** 服务更新时提前收尾掐断的：已经流出来的是半截 */
    @Text(zh = "服务更新，这次回答提前中断，请稍后重试",
          en = "Service update - this answer was cut short, please try again shortly")
    String errorInterrupted();

    // 用户消息的拼接标签
    @Text(zh = "标的 {{symbol}} · 周期 {{interval}}m · {{timeMode}}",
          en = "{{symbol}} · {{interval}}m · {{timeMode}}")
    String header(String symbol, int interval, String timeMode);

    @Text(zh = "盲测（时间为 D几 时:分 的相对标签，无真实日期）",
          en = "blind run (times are relative Dn HH:mm labels, no real dates)")
    String blind();

    @Text(zh = "真实时间",
          en = "real timestamps")
    String realTime();

    @Text(zh = "复盘段从 {{start}} 开始，更早的 K 线是开局给的上下文",
          en = "the replay segment starts at {{start}}; earlier bars are the opening context")
    String startAt(String start);

    @Text(zh = "K线（时间 开 高 低 收 量），共 {{n}} 根，最后一根是当前：",
          en = "Candles (time open high low close volume), {{n}} in total, the last one is current:")
    String barsHeader(int n);

    @Text(zh = "当前权益 {{value}}",
          en = "equity {{value}}")
    String equity(String value);

    @Text(zh = "当前持仓：",
          en = "Open positions: ")
    String positionsHeader();

    @Text(zh = "无",
          en = "none")
    String none();

    @Text(zh = "{{side}} {{qty}} @ 均价 {{entry}} {{lev}} 浮盈 {{pnl}}；",
          en = "{{side}} {{qty}} @ avg {{entry}} {{lev}} unrealized {{pnl}}; ")
    String position(String side, String qty, String entry, String lev, String pnl);

    @Text(zh = "成交记录（共 {{n}} 笔）：",
          en = "Fills ({{n}} in total):")
    String tradesHeader(int n);

    @Text(zh = "整局没有交易",
          en = "no trades in the whole run")
    String noTrades();

    @Text(zh = "{{i}}. {{side}} {{lev}} 开 {{openAt}} @ {{entry}} → {{reason}} {{closeAt}} @ {{exit}} 数量 {{qty}} 盈亏 {{pnl}}",
          en = "{{i}}. {{side}} {{lev}} opened {{openAt}} @ {{entry}} → {{reason}} {{closeAt}} @ {{exit}} qty {{qty}} pnl {{pnl}}")
    String trade(int i, String side, String lev, String openAt, String entry, String reason, String closeAt, String exit,
            String qty, String pnl);

    @Text(zh = """
            结算：初始 {{initial}} → 最终 {{finalEquity}}，净利 {{net}}（{{pct}}），{{total}} 笔 {{wins}} 胜 {{losses}} 负，\
            最大回撤 {{drawdown}}，手续费 {{fees}}""",
          en = """
            Settlement: {{initial}} → {{finalEquity}}, net {{net}} ({{pct}}), {{total}} trades {{wins}} won {{losses}} lost, max \
            drawdown {{drawdown}}, fees {{fees}}""")
    String stats(String initial, String finalEquity, String net, String pct, int total, int wins, int losses,
            String drawdown, String fees);

    @Text(zh = "多",
          en = "LONG")
    String sideLong();

    @Text(zh = "空",
          en = "SHORT")
    String sideShort();

    @Text(zh = "爆仓",
          en = "liquidated")
    String reasonLiquidation();

    @Text(zh = "结算强平",
          en = "closed at settlement")
    String reasonEnd();

    @Text(zh = "减仓",
          en = "reduced")
    String reasonPartial();

    @Text(zh = "平仓",
          en = "closed")
    String reasonClose();

    /** 用户消息的最末一行：局中盘面提示会带上用户自己的持仓与成交，整段的近因权重最高处留给语言指令 */
    @Text(zh = "输出语言：中文。",
          en = "Output language: English.")
    String outputLanguage();
}
