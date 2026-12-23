package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.math.BigDecimal;

/**
 * 观察包（{@link WakeObservation}）的文案：事件、账户、近 24 小时的开平仓、上一轮结论、承诺，和各币摘要、行情快照、轨迹。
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

    // 账户块下面那一块：近 24 小时自己开的仓、平的仓，一件一行，按币分开、各自按时间排；一件都没有就不出（WakeObservation.ownTrades）
    @Text(zh = "【近 24 小时你自己的开平仓】（代码按仓位记录逐件列出，按币分开、按时间排；净盈亏已计入手续费与资金费；影子单不在这里）",
          en = """
            [Your own opens and closes, last 24h] (listed by code from the position records, by symbol and in time order; net PnL \
            is after fees and funding; shadow orders are not here)""")
    String ownTradesHeader();

    @Text(zh = "- {{symbol}} {{time}} 开 {{side}} @{{entry}}{{later}}{{plan}}{{holding}}",
          en = "- {{symbol}} {{time}} opened {{side}} @{{entry}}{{later}}{{plan}}{{holding}}")
    String ownTradesOpened(String symbol, String time, String side, String entry, String later, String plan, String holding);

    /** 开仓之后又成交过的才有：几档、现在的均价 */
    @Text(zh = "，后来又成交 {{n}} 档，均价 {{average}}",
          en = ", {{n}} more filled later, average entry {{average}}")
    String ownTradesLater(int n, String average);

    /** 加过仓、计划里又没有开仓那一笔的才有：前面写的是均价 */
    @Text(zh = "（这是加仓后的均价，首笔成交价没记下）",
          en = " (this is the average entry after adding; the first fill's price was not recorded)")
    String ownTradesFirstUnknown();

    /** 配上了计划才有：计划里的止损、论点和失效条件（加过仓的是加仓时写的） */
    @Text(zh = "，计划止损 {{stop}}；计划里写的：{{playType}} / 失效条件：{{invalidation}}",
          en = ", plan stop {{stop}}; written in the plan: {{playType}} / invalidation: {{invalidation}}")
    String ownTradesPlan(String stop, String playType, String invalidation);

    @Text(zh = "；现在还持有",
          en = "; still held")
    String ownTradesHolding();

    @Text(zh = "- {{symbol}} {{time}} {{side}} {{manner}} @{{price}}，净盈亏 {{pnl}} USDT",
          en = "- {{symbol}} {{time}} {{side}} {{manner}} @{{price}}, net PnL {{pnl}} USDT")
    String ownTradesClosed(String symbol, String time, String side, String manner, String price, String pnl);

    /** 账户概况：别的币只给数字，不给结论 */
    @Text(zh = "【账户概况】（实时数据，只给数字；别的币的判断不在这一轮）",
          en = "[Account overview] (live data, numbers only; judgements about the other symbols are not part of this round)")
    String singleAccountHeader();

    @Text(zh = "权益 {{equity}} USDT，可用保证金 {{available}} USDT；全部持仓的止损同时被打掉，合计亏权益 {{lossAtStops}}%",
          en = """
            Equity {{equity}} USDT, available margin {{available}} USDT; if every current stop fires at once, the total loss is \
            {{lossAtStops}}% of equity""")
    String singleAccountLine(BigDecimal equity, String available, BigDecimal lossAtStops);

    @Text(zh = "- {{symbol}} {{side}} 持仓 {{quantity}} @{{entry}}，{{leverage}} 倍，浮动盈亏 {{pnl}} USDT，止损被打掉亏权益 {{lossAtStop}}%",
          en = """
            - {{symbol}} {{side}} position {{quantity}} @{{entry}}, {{leverage}}x, unrealized PnL {{pnl}} USDT, loss at stop \
            {{lossAtStop}}% of equity""")
    String singleOtherPosition(String symbol, String side, String quantity, String entry, int leverage, String pnl,
            BigDecimal lossAtStop);

    @Text(zh = "- {{symbol}} {{side}} 限价 {{limit}} × {{quantity}} 挂单，成交后止损被打掉亏权益 {{lossAtStop}}%",
          en = "- {{symbol}} {{side}} limit order {{limit}} x {{quantity}}, loss at stop once filled {{lossAtStop}}% of equity")
    String singleOtherOrder(String symbol, String side, String limit, String quantity, BigDecimal lossAtStop);

    @Text(zh = "- 别的币没有持仓和挂单",
          en = "- no positions or open orders on the other symbols")
    String singleOtherNone();

    /** 大盘参考：这个币本身是 BTCUSDT 时不给 */
    @Text(zh = "大盘参考：BTCUSDT 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}（按已收盘的 5m K线算）",
          en = "Market benchmark: BTCUSDT mark price {{price}}, change over 1h / 4h / 24h {{changes}} (from closed 5m candles)")
    String singleBenchmark(String price, String changes);

    /** 这个币自己的行情一行 */
    @Text(zh = """
            {{symbol}} 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}（按已收盘的 5m K线算），资金费率 {{funding}}（原始小数、\
            按每期计，0.0001＝0.01%）""",
          en = """
            {{symbol}} mark price {{price}}, change over 1h / 4h / 24h {{changes}} (from closed 5m candles), funding rate \
            {{funding}} (raw decimal per settlement, 0.0001 = 0.01%)""")
    String singleQuote(String symbol, String price, String changes, String funding);

    /** 这个币最近一次写下的结论段的抬头 */
    @Text(zh = """
            【上一轮结论】{{symbol}} 最近一次写下的看法、判断、动作与等待条件，段头是写下它的时刻；看法里写了 4h 方向的，\
            段下面跟着代码算的看法对账""",
          en = """
            [Last round's conclusion] the view, judgement, action and waiting condition you most recently wrote for {{symbol}}; \
            the header shows when it was written; when its view gave a 4h direction, a code-computed view check follows the \
            section""")
    String singleLastConclusionHeader(String symbol);

    @Text(zh = "—",
          en = "-")
    String noData();

    /** 不可交易、只作参照的那一行的标注 */
    @Text(zh = "（大盘参考，不可交易）",
          en = " (market benchmark, not tradable)")
    String referenceTag();

    @Text(zh = "- {{symbol}}{{tag}} 标记价 {{price}}，1h / 4h / 24h 涨跌 {{changes}}，资金费率 {{funding}}",
          en = "- {{symbol}}{{tag}} mark price {{price}}, change over 1h / 4h / 24h {{changes}}, funding rate {{funding}}")
    String snapshotRow(String symbol, String tag, String price, String changes, String funding);

    /** 美股参考：CrossAssetService 缓存里的纳指期货、标普期货、VIX */
    @Text(zh = "美股参考（Yahoo，可能晚 15 分钟；期货接近 24 小时交易；括号里是报价时刻，新加坡时间）：",
          en = """
            US equities reference (Yahoo, up to 15 minutes late; the futures trade nearly 24h; the bracket is the quote time, \
            Singapore time):""")
    String equitiesHeader();

    @Text(zh = "- {{name}} {{price}}，较昨收 {{change}}%（{{time}}）",
          en = "- {{name}} {{price}}, {{change}}% vs previous close ({{time}})")
    String equityRow(String name, String price, String change, String time);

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

    /** 承诺块（第一段）：持仓 / 挂单 / 在盯的条件 / 各币最近一次的等待行逐条列出，只列事实 */
    @Text(zh = "【你的承诺】（代码按持仓、挂单、盯盘条件、各币最近一次写的等待行逐条列出，只列事实）",
          en = """
            [Your commitments] (listed by code from your positions, open orders, watch conditions and the waiting line you most \
            recently wrote for each symbol; facts only)""")
    String commitHeader();

    @Text(zh = "- {{symbol}} {{side}} 持仓，失效条件「{{invalidation}}」{{bar}}",
          en = "- {{symbol}} {{side}} position, invalidation \"{{invalidation}}\"{{bar}}")
    String commitPosition(String symbol, String side, String invalidation, String bar);

    @Text(zh = "；刚收盘这根 {{interval}}：开 {{open}} 高 {{high}} 低 {{low}} 收 {{close}}",
          en = "; the {{interval}} candle that just closed: open {{open}}, high {{high}}, low {{low}}, close {{close}}")
    String commitBar(String interval, String open, String high, String low, String close);

    @Text(zh = "- {{symbol}} {{side}} 限价 {{limit}} 挂单，已挂 {{pendingFor}}，失效条件「{{invalidation}}」{{distance}}",
          en = "- {{symbol}} {{side}} limit order at {{limit}}, pending for {{pendingFor}}, invalidation \"{{invalidation}}\"{{distance}}")
    String commitOrder(String symbol, String side, String limit, String pendingFor, String invalidation, String distance);

    @Text(zh = "- {{symbol}} {{condition}}{{forTag}}（备注：{{note}}）：未命中{{distance}}",
          en = "- {{symbol}} {{condition}}{{forTag}} (note: {{note}}): not hit{{distance}}")
    String commitWatchPrice(String symbol, String condition, String forTag, String note, String distance);

    @Text(zh = "- {{symbol}} 到 {{at}}{{forTag}}（备注：{{note}}）：还有 {{minutes}} 分钟",
          en = "- {{symbol}} at {{at}}{{forTag}} (note: {{note}}): {{minutes}} minutes to go")
    String commitWatchTime(String symbol, String at, String forTag, String note, long minutes);

    @Text(zh = "；现价 {{mark}}，在 {{level}} 上方 {{pct}}%",
          en = "; mark {{mark}}, {{pct}}% above {{level}}")
    String commitAbove(String mark, String level, String pct);

    @Text(zh = "；现价 {{mark}}，在 {{level}} 下方 {{pct}}%",
          en = "; mark {{mark}}, {{pct}}% below {{level}}")
    String commitBelow(String mark, String level, String pct);

    @Text(zh = "- {{symbol}} 你最近一次为它写的等待「{{wait}}」",
          en = "- {{symbol}} the waiting line you most recently wrote for it: \"{{wait}}\"")
    String commitWait(String symbol, String wait);

    @Text(zh = "（这个币没有布盯盘条件）",
          en = " (this symbol has no watch condition set)")
    String commitWaitUnarmed();

    /** 事件块：唤醒开头对账（TraderPlanStore.reconcile）发现的事按发生顺序成文；没事件整块缺席 */
    @Text(zh = "【自上次唤醒以来】",
          en = "[Since your last wake-up]")
    String eventsHeader();

    @Text(zh = """
            - {{symbol}} {{side}} 已{{manner}} @{{price}}，净盈亏 {{pnl}} USDT（已计入手续费与资金费；当时计划：{{playType}} / \
            失效条件：{{invalidation}}）""",
          en = """
            - {{symbol}} {{side}} closed: {{manner}} @{{price}}, net PnL {{pnl}} USDT (after fees and funding; plan at the time: \
            {{playType}} / invalidation: {{invalidation}})""")
    String eventClosed(String symbol, String side, String manner, String price, String pnl, String playType, String invalidation);

    @Text(zh = "- {{symbol}} {{side}} 限价单已成交，计划生效",
          en = "- {{symbol}} {{side}} limit order filled, plan is now live")
    String eventFilled(String symbol, String side);

    @Text(zh = "- {{symbol}} {{side}} 已无仓位和未成交入场单，计划归档",
          en = "- {{symbol}} {{side}} no position or pending entry remains; plan archived")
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
    @Text(zh = "- 盯盘条件在 {{time}} 命中（本轮才告诉你）：{{detail}}；你的备注：{{note}}",
          en = "- Watch condition hit at {{time}} (you are hearing it now): {{detail}}; your note: {{note}}")
    String eventWatchFired(String time, String detail, String note);

    @Text(zh = """
            【当前账户】（不是指令；权益/持仓/挂单/计划已给出，其中权益、持仓、挂单是实时数据，计划是最近一次开仓、\
            补立或加仓时写下的，不随行情更新；交易或异步成交后可用 get_account 确认变化；盯盘条件在下面的承诺块里）""",
          en = """
            [Account] (not instructions; equity / positions / open orders / plans are provided - equity, positions and open orders \
            are live data, while plans were written at the latest open, write_plan filing or add and are not updated as the market \
            moves; use get_account to confirm trades or asynchronous fills; your watch conditions are in the commitments block \
            below)""")
    String accountHeader();

    /** 账户块下面的一行：权益轨迹。24h / 72h 前取那一刻或更早最近的一轮唤醒记下的权益，带那一轮的时刻；本局那么久以前还没有唤醒写占位 */
    @Text(zh = "权益轨迹：现在 {{now}} USDT；24h 前 {{h24}}；72h 前 {{h72}}；本局最高 {{peak}}（{{peakTime}}）",
          en = "Equity track: now {{now}} USDT; 24h ago {{h24}}; 72h ago {{h72}}; high this game {{peak}} ({{peakTime}})")
    String equityTrack(String now, String h24, String h72, String peak, String peakTime);

    @Text(zh = "{{equity}}（{{time}} 那次唤醒）",
          en = "{{equity}} (the wake-up at {{time}})")
    String equityTrackAt(String equity, String time);

    @Text(zh = """
            【上一轮结论】每个币最近一次写下的看法、判断、动作与等待条件；没变化的币沿用旧段，段头是写下它的时刻；看法里写了 4h \
            方向的币，段下面跟着代码算的看法对账""",
          en = """
            [Last round's conclusion] The view, judgement, action and waiting condition you most recently wrote for each symbol; a \
            symbol with no change keeps its old section, and each header shows when it was written; under the section of a symbol \
            whose view gave a 4h direction comes a code-computed view check""")
    String lastConclusionHeader();

    /** 总评和委托人留言的对账行前面那一行：只有看整盘的那一轮写这两样 */
    @Text(zh = "上一次看整盘的一轮（{{time}}，当时权益{{equity}}）写下的：",
          en = "Written by the last whole-board round ({{time}}, equity then {{equity}}):")
    String lastBookIntro(String time, BigDecimal equity);

    /** 一个币最近一次的结论段的段头；往回翻都没写过的币单起一行点名 */
    @Text(zh = "[{{symbol}}]（{{time}} 写下）",
          en = "[{{symbol}}] (written {{time}})")
    String lastSegment(String symbol, String time);

    @Text(zh = "[{{symbol}}] 还没有结论段",
          en = "[{{symbol}}] no section yet")
    String lastSegmentNone(String symbol);

    @Text(zh = "【上一轮结论】本局还没有上一轮结论（首轮，或之前几轮都没写出结论块），每个可交易币都还没有结论段",
          en = """
            [Last round's conclusion] none yet this game (first wake-up, or no conclusion block was written in the previous \
            rounds); no tradable symbol has a section yet""")
    String lastConclusionNone();

    @Text(zh = "【最近唤醒轨迹】（最新在前）",
          en = "[Recent wake-ups] (newest first)")
    String trajectoryHeader();

    /** 轨迹里只处理一个币的那一轮，标出是哪个币 */
    @Text(zh = "只处理 {{symbol}}",
          en = "{{symbol}} only")
    String trajectorySingle(String symbol);

    @Text(zh = "工具：{{tools}}",
          en = "tools: {{tools}}")
    String trajectoryTools(String tools);

    /** 整盘轮开场白里的一句：有的币正被只处理它的那一轮处理着 */
    @Text(zh = """
            此刻另有一轮正在只处理 {{symbols}}（各自被一件事叫醒）。这些币你照样能动；两边动到同一个币时，\
            后动的会先收到最新状态的说明，再重新提交。""",
          en = """
            Right now another round is handling {{symbols}} only (each woken by an event). You can still act on those symbols; \
            when both sides touch the same symbol, the later one is shown the latest state first and submits again.""")
    String busyElsewhere(String symbols);
}
