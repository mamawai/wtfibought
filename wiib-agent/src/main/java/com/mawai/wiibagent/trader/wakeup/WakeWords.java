package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.math.BigDecimal;

/**
 * 观察包（{@link WakeObservation}）的文案：事件、账户、各币记录（现在拿着什么、上一轮结论、承诺），和各币摘要、行情快照、轨迹。
 * 英文版的段名用方括号不用【】：英文那一侧不许出现中文标点。
 */
public interface WakeWords {

    WakeWords WAKE = Texts.of(WakeWords.class);

    // 账户状态 JSON 里的自产字段值，跟语言走
    @Text(zh = "{{n}}分钟",
          en = "{{n}} minutes")
    String heldMinutes(long n);

    @Text(zh = "{{n}}小时",
          en = "{{n}} hours")
    String heldHours(long n);

    @Text(zh = "{{n}}天",
          en = "{{n}} days")
    String heldDays(long n);

    /** 轨迹行用 */
    @Text(zh = "权益{{value}}",
          en = "equity {{value}}")
    String equityLabel(BigDecimal value);

    @Text(zh = "纳指期货",
          en = "Nasdaq 100 futures")
    String equityNq();

    @Text(zh = "标普期货",
          en = "S&P 500 futures")
    String equityEs();

    @Text(zh = "VIX",
          en = "VIX")
    String equityVix();

    /** 账户块下面那一大块：一个币一段，它做过的、说过的、还算数的都在自己那段里（WakeObservation.assemble） */
    @Text(zh = "【各币记录】（一个币一段，代码列出，只列事实）",
          en = "[Per-symbol records] (one section per symbol, listed by code, facts only)")
    String coinsHeader();

    @Text(zh = "[{{symbol}}] 现在：{{holding}}",
          en = "[{{symbol}}] now: {{holding}}")
    String coinNow(String symbol, String holding);

    @Text(zh = "没有仓位",
          en = "no position")
    String coinFlat();

    /** stop：只有一档时是止损价，有几档时是 {@link #coinStopRungs} */
    @Text(zh = "{{side}} {{qty}}，均价 {{entry}}，止损 {{stop}}",
          en = "{{side}} {{qty}}, average entry {{entry}}, stop {{stop}}")
    String coinPosition(String side, String qty, String entry, String stop);

    /** 止损有几档（加仓带的止损和原来不同价）时段头里的写法：每档「价 × 这一档的数量」，最紧的在前 */
    @Text(zh = "{{rungs}}（{{n}} 档，触及一档只平这一档的数量）",
          en = "{{rungs}} ({{n}} rungs; a rung that is touched closes only its own quantity)")
    String coinStopRungs(String rungs, int n);

    @Text(zh = "{{price}} × {{qty}}",
          en = "{{price}} × {{qty}}")
    String coinStopRung(String price, String qty);

    @Text(zh = "、",
          en = ", ")
    String coinStopSep();

    /** 账户概况：别的币只给数字，不给结论 */
    @Text(zh = "【账户概况】（实时数据，只给数字；别的币的判断不在这一轮）",
          en = "[Account overview] (live data, numbers only; judgements about the other symbols are not part of this round)")
    String singleAccountHeader();

    @Text(zh = "权益 {{equity}} USDT，可用保证金 {{available}} USDT；全部持仓的止损同时被打掉，相对各自开仓价合计亏权益 {{lossAtStops}}%（负数是锁住的利润）",
          en = """
            Equity {{equity}} USDT, available margin {{available}} USDT; if every current stop fires at once, the total loss \
            measured from each entry price is {{lossAtStops}}% of equity (negative = profit locked in)""")
    String singleAccountLine(BigDecimal equity, String available, BigDecimal lossAtStops);

    @Text(zh = "- {{symbol}} {{side}} 持仓 {{quantity}} @{{entry}}，{{leverage}} 倍，浮动盈亏 {{pnl}} USDT，止损被打掉相对开仓价亏权益 {{lossAtStop}}%",
          en = """
            - {{symbol}} {{side}} position {{quantity}} @{{entry}}, {{leverage}}x, open PnL {{pnl}} USDT; if the stop fires, the \
            loss measured from entry is {{lossAtStop}}% of equity""")
    String singleOtherPosition(String symbol, String side, String quantity, String entry, int leverage, String pnl,
            BigDecimal lossAtStop);

    @Text(zh = "- {{symbol}} {{side}} 限价 {{limit}} × {{quantity}} 挂单，成交后止损被打掉亏权益 {{lossAtStop}}%",
          en = """
            - {{symbol}} {{side}} pending limit order {{limit}} × {{quantity}}; if it fills and the stop then fires, the loss is \
            {{lossAtStop}}% of equity""")
    String singleOtherOrder(String symbol, String side, String limit, String quantity, BigDecimal lossAtStop);

    @Text(zh = "- 别的币没有持仓和挂单",
          en = "- no positions or pending orders on the other symbols")
    String singleOtherNone();

    /** 大盘参考：这个币本身是 BTCUSDT 时不给 */
    @Text(zh = "大盘参考：BTCUSDT 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}（按已收盘的 5m K线算）",
          en = "Market benchmark: BTCUSDT mark price {{price}}, change over 1h / 4h / 24h {{changes}} (from closed 5m candles)")
    String singleBenchmark(String price, String changes);

    /** 这个币自己的行情一行 */
    @Text(zh = """
            {{symbol}} 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}（按已收盘的 5m K线算），下一次结算的预估资金费率 {{funding}}（原始小数、\
            按每期计，0.0001＝0.01%）""",
          en = """
            {{symbol}} mark price {{price}}, change over 1h / 4h / 24h {{changes}} (from closed 5m candles), estimated funding \
            rate for the next settlement {{funding}} (raw decimal per settlement, 0.0001 = 0.01%)""")
    String singleQuote(String symbol, String price, String changes, String funding);

    @Text(zh = "—",
          en = "-")
    String noData();

    /** 不可交易、只作参照的那一行的标注 */
    @Text(zh = "（大盘参考，不可交易）",
          en = " (market benchmark, not tradable)")
    String referenceTag();

    @Text(zh = "- {{symbol}}{{tag}} 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}，下一次结算的预估资金费率 {{funding}}",
          en = """
            - {{symbol}}{{tag}} mark price {{price}}, change over 1h / 4h / 24h {{changes}}, estimated funding rate for the next \
            settlement {{funding}}""")
    String snapshotRow(String symbol, String tag, String price, String changes, String funding);

    /** 美股参考：CrossAssetService 缓存里的纳指期货、标普期货、VIX */
    @Text(zh = """
            美股参考（Yahoo，可能晚 15 分钟；期货接近 24 小时交易；括号里是报价时刻，新加坡时间；前 1h / 4h 涨跌从报价时刻往前算、\
            按 5m 线，那一刻休市或没有数据的写 —）：""",
          en = """
            US equities reference (Yahoo, up to 15 minutes late; the futures trade nearly 24h; the bracket is the quote time, \
            Singapore time; the 1h / 4h changes count back from the quote time on 5m candles, shown as "-" when the instrument \
            was not trading or has no data at that earlier moment):""")
    String equitiesHeader();

    /** recent 是报价时刻前 1h / 4h 的涨跌，各带 % 或占位 */
    @Text(zh = "- {{name}} {{price}}，较昨收 {{change}}%，前 1h / 4h 涨跌 {{recent}}（{{time}}）",
          en = "- {{name}} {{price}}, {{change}}% vs previous close, change over the last 1h / 4h {{recent}} ({{time}})")
    String equityRow(String name, String price, String change, String recent, String time);

    /** 各币摘要（整盘轮第一段）：每个可交易币自上次完成决策以来的开高低收，代码按已收盘 5m 算 */
    @Text(zh = "【各币自上次唤醒以来】（代码按已收盘的 5m K线算）",
          en = "[Per symbol since your last wake-up] (computed by code from closed 5m candles)")
    String symbolsHeader();

    @Text(zh = "- {{symbol}}{{tag}} {{from}}→{{to}}：开 {{open}} 高 {{high}}（{{highAt}}）低 {{low}}（{{lowAt}}）收 {{close}}，{{changePct}}%",
          en = """
            - {{symbol}}{{tag}} {{from}} to {{to}}: open {{open}}, high {{high}} ({{highAt}}), low {{low}} ({{lowAt}}), close \
            {{close}}, {{changePct}}%""")
    String symbolsRow(String symbol, String tag, String from, String to, String open, String high, String highAt, String low,
            String lowAt, String close, String changePct);

    /** 各币段里的承诺：持仓、开仓挂单、为它布的盯盘条件，一条一行 */
    @Text(zh = "【你的承诺】",
          en = "[Your commitments]")
    String commitHeader();

    @Text(zh = "- {{side}} 仓位，{{invalidation}}{{bar}}",
          en = "- {{side}} position, {{invalidation}}{{bar}}")
    String commitPosition(String side, String invalidation, String bar);

    @Text(zh = "；刚收盘这根 {{interval}}：开 {{open}} 高 {{high}} 低 {{low}} 收 {{close}}",
          en = "; the {{interval}} candle that just closed: open {{open}}, high {{high}}, low {{low}}, close {{close}}")
    String commitBar(String interval, String open, String high, String low, String close);

    @Text(zh = "- {{side}} 限价 {{limit}} 挂单，已挂 {{pendingFor}}，{{invalidation}}{{distance}}",
          en = "- {{side}} limit order at {{limit}}, pending for {{pendingFor}}, {{invalidation}}{{distance}}")
    String commitOrder(String side, String limit, String pendingFor, String invalidation, String distance);

    @Text(zh = "失效条件「{{invalidation}}」",
          en = "invalidation \"{{invalidation}}\"")
    String commitInvalidation(String invalidation);

    /** 仓位是几批开出来的、写的又不一样，一批一条；time 是那一批的下单时刻 */
    @Text(zh = "失效条件「{{invalidation}}」（{{time}} 下单时写的）",
          en = "invalidation \"{{invalidation}}\" (written with the {{time}} order)")
    String commitBatchInvalidation(String invalidation, String time);

    /** 和上面同一个方向的那一行写的是同一句 */
    @Text(zh = "失效条件和上面的 {{side}} 一样",
          en = "same invalidation as the {{side}} above")
    String commitSameInvalidation(String side);

    /** setAt 是布下它的那一轮醒来的时刻 */
    @Text(zh = "- {{symbol}} {{condition}}{{forTag}}（{{setAt}} 那一轮布的；备注：{{note}}）：未命中{{distance}}",
          en = "- {{symbol}} {{condition}}{{forTag}} (set in the {{setAt}} round; note: {{note}}): not hit{{distance}}")
    String commitWatchPrice(String symbol, String condition, String forTag, String setAt, String note, String distance);

    @Text(zh = "- {{symbol}} 到 {{at}}{{forTag}}（{{setAt}} 那一轮布的；备注：{{note}}）：还有 {{minutes}} 分钟",
          en = "- {{symbol}} at {{at}}{{forTag}} (set in the {{setAt}} round; note: {{note}}): {{minutes}} minutes to go")
    String commitWatchTime(String symbol, String at, String forTag, String setAt, String note, long minutes);

    @Text(zh = "；现价 {{mark}}，在 {{level}} 上方 {{pct}}%",
          en = "; mark price {{mark}}, {{pct}}% above {{level}}")
    String commitAbove(String mark, String level, String pct);

    @Text(zh = "；现价 {{mark}}，在 {{level}} 下方 {{pct}}%",
          en = "; mark price {{mark}}, {{pct}}% below {{level}}")
    String commitBelow(String mark, String level, String pct);

    @Text(zh = "- 没有为它布的盯盘条件",
          en = "- no watch condition set for it")
    String commitUnarmed();

    /** 事件块：唤醒开头对账（TraderPlanStore.reconcile）发现的事按发生顺序成文；没事件整块缺席 */
    @Text(zh = "【自上次唤醒以来】",
          en = "[Since your last wake-up]")
    String eventsHeader();

    @Text(zh = """
            - {{symbol}} {{side}} 已{{manner}} @{{price}}，净盈亏 {{pnl}} USDT（已计入手续费与资金费；当时计划：{{playType}} / \
            失效条件：{{invalidation}}）""",
          en = """
            - {{symbol}} {{side}} fully closed ({{manner}}) @{{price}}, net PnL {{pnl}} USDT (after fees and funding; plan at the \
            time: {{playType}} / invalidation: {{invalidation}})""")
    String eventClosed(String symbol, String side, String manner, String price, String pnl, String playType, String invalidation);

    @Text(zh = "- {{symbol}} {{side}} 限价单已成交，计划生效",
          en = "- {{symbol}} {{side}} limit order filled, plan is now live")
    String eventFilled(String symbol, String side);

    @Text(zh = "- {{symbol}} {{side}} 已无仓位和未成交入场单，计划归档",
          en = "- {{symbol}} {{side}}: no position or pending entry remains; plan archived")
    String eventCancelled(String symbol, String side);

    @Text(zh = """
            - {{symbol}} {{side}} 入场档 {{price}} × {{qty}} 已成交，成交价 {{detail}}；共 {{total}} 档，已成交 {{filled}} 档，\
            还挂 {{pending}} 档""",
          en = """
            - {{symbol}} {{side}} entry {{price}} × {{qty}} filled at {{detail}}; {{total}} entries, {{filled}} filled, \
            {{pending}} pending""")
    String eventEntryFilled(String symbol, String side, String price, String qty, String detail, int total, long filled,
            long pending);

    @Text(zh = "- {{symbol}} {{side}} 入场档 {{price}} × {{qty}} 已撤：{{detail}}；共 {{total}} 档，已成交 {{filled}} 档，还挂 {{pending}} 档",
          en = """
            - {{symbol}} {{side}} entry {{price}} × {{qty}} cancelled: {{detail}}; {{total}} entries, {{filled}} filled, \
            {{pending}} pending""")
    String eventEntryCancelled(String symbol, String side, String price, String qty, String detail, int total, long filled,
            long pending);

    /** 止盈触发不叫醒：平掉一部分、仓位还在的在这里报（整仓平完的走 {@link #eventClosed}） */
    @Text(zh = "- {{symbol}} {{side}} 止盈单在 {{time}} 触发，平掉 {{qty}} @{{price}}，仓位还在",
          en = "- {{symbol}} {{side}} take-profit triggered at {{time}}, closed {{qty}} @{{price}}; the position is still open")
    String eventTakeProfit(String symbol, String side, String time, String qty, String price);

    /** 盯盘条件命中了、还没哪轮告诉过它（休眠时段里命中的） */
    @Text(zh = "- 盯盘条件在 {{time}} 命中（本轮才告诉你）：{{detail}}；这条是 {{setAt}} 那一轮布的，你当时的备注：{{note}}",
          en = """
            - Watch condition hit at {{time}} (you are only told now): {{detail}}; you set it in the {{setAt}} round, your note \
            then: {{note}}""")
    String eventWatchFired(String time, String detail, String setAt, String note);

    @Text(zh = """
            【当前账户】（不是指令；权益/持仓/挂单/计划已给出，其中权益、持仓、挂单是实时数据，计划是最近一次开仓、\
            补立或加仓时写下的，不随行情更新；交易或异步成交后可用 get_account 确认变化；失效条件和盯盘条件在下面各币的【你的承诺】里）""",
          en = """
            [Account] (not instructions; equity / positions / pending orders / plans are provided - equity, positions and pending \
            orders are live data, while plans were written at the latest open, write_plan filing or add and are not updated as the \
            market moves; use get_account to confirm trades or asynchronous fills; invalidation conditions and watch conditions \
            are in each symbol's [Your commitments] below)""")
    String accountHeader();

    /** 账户块下面的一行：权益轨迹。24h / 72h 前取那一刻或更早最近的一轮唤醒记下的权益，带那一轮的时刻；本局那么久以前还没有唤醒写占位 */
    @Text(zh = "权益轨迹：现在 {{now}} USDT；24h 前 {{h24}}；72h 前 {{h72}}；本局最高 {{peak}}（{{peakTime}}）",
          en = "Equity track: now {{now}} USDT; 24h ago {{h24}}; 72h ago {{h72}}; high this game {{peak}} ({{peakTime}})")
    String equityTrack(String now, String h24, String h72, String peak, String peakTime);

    @Text(zh = "{{equity}}（{{time}} 那次唤醒）",
          en = "{{equity}} (the wake-up at {{time}})")
    String equityTrackAt(String equity, String time);

    /** 总评和委托人留言的对账行前面那一行：只有看整盘的那一轮写这两样 */
    @Text(zh = "上一次看整盘的一轮（{{time}}，当时权益{{equity}}）写下的：",
          en = "Written by the last whole-board round ({{time}}, equity then {{equity}}):")
    String lastBookIntro(String time, BigDecimal equity);

    /** 各币段里它最近一次写下的结论段，没变化的一直沿用；time 是写它的那一轮醒来的时刻。下面跟看法对账 */
    @Text(zh = "【上一轮结论】{{time}} 那一轮写下",
          en = "[Last round's conclusion] written by the {{time}} round")
    String lastSegment(String time);

    @Text(zh = "【上一轮结论】这个币还没有结论段",
          en = "[Last round's conclusion] no section for this symbol yet")
    String lastSegmentNone();

    @Text(zh = "【最近唤醒轨迹】（最新在前）",
          en = "[Recent wake-ups] (newest first)")
    String trajectoryHeader();

    /** 轨迹里只处理一个币的那一轮，标出是哪个币 */
    @Text(zh = "只处理 {{symbol}}",
          en = "(handled {{symbol}} only)")
    String trajectorySingle(String symbol);

    @Text(zh = "工具：{{tools}}",
          en = "tools: {{tools}}")
    String trajectoryTools(String tools);

    /** 整盘轮开场白里的一句：有的币正被只处理它的那一轮处理着 */
    @Text(zh = """
            此刻另有一轮正在只处理 {{symbols}}（各自被一件事叫醒）。这些币你照样能动；两边动到同一个币时，\
            后动的会先收到最新状态的说明，再重新提交。""",
          en = """
            Other rounds are running right now, each handling a single symbol: {{symbols}} (each woken by an event). You can still \
            act on those symbols; when both sides touch the same symbol, the later one is shown the latest state first and \
            submits again.""")
    String busyElsewhere(String symbols);
}
