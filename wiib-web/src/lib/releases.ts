import type { Lang } from '../i18n';

/** 一条更新：新增 / 优化 / 修复，一句标题加一句说明，中英各一份 */
export interface ReleaseItem {
  kind: 'new' | 'better' | 'fix';
  title: Record<Lang, string>;
  desc: Record<Lang, string>;
}

/** 一个版本；version 前面加 v 就是 GitHub 上的 tag */
export interface Release {
  version: string;
  date: string;
  items: ReleaseItem[];
}

/**
 * 更新日志，新的在前。每发一版在最前面加一条：只写用户看得出来的变化，最多 5 条，每条说明一句话。
 * 先把 tag 推上 GitHub 再部署，弹窗里「完整发布说明」链的是 tag 页
 */
export const RELEASES: Release[] = [
  {
    version: '3.8.0',
    date: '2026-12-29',
    items: [
      {
        kind: 'new',
        title: { zh: '动手前对照', en: 'A check before acting' },
        desc: { zh: '每一轮动手前，把它先前写的等待、震荡区间、开仓和加仓时的论点跟这一轮写的并排列出，只列事实；要改看法、要破例，都得写下原因。', en: 'Before it acts each round, what it wrote earlier (what it was waiting for, its range, its reasons at entry and when adding) is set beside what it writes now, facts only; changing its view or going off plan needs a written reason.' },
      },
      {
        kind: 'new',
        title: { zh: '变动记录', en: 'Change log' },
        desc: { zh: 'Trader 醒来先看到每个币最近改过的看法、挂撤过的单和动过的仓位，按先后一件一行，带上它当时写的原因；更早的用 change_log 工具查。', en: 'On waking, a Trader sees each coin\'s recent view changes, orders placed or cancelled and position changes, one line each in order with the reason it wrote; the change_log tool looks further back.' },
      },
      {
        kind: 'better',
        title: { zh: '经验提醒调整', en: 'Reminders reworked' },
        desc: { zh: '行情经验改成只记做过的单子里的具体经历，写入满 7 天拿掉；「没做的单子」这一类去掉，委托人可以一键清空。', en: 'Market lessons now record what actually happened in trades it took and drop out 7 days after they are written; the "trades not taken" kind is gone, and owners can clear all reminders at once.' },
      },
      {
        kind: 'better',
        title: { zh: '预测、游戏钱包和因子挖掘下线', en: 'Prediction, game wallet and factor mining retired' },
        desc: { zh: 'BTC 5 分钟预测、游戏钱包和因子挖掘不再提供；游戏钱包的钱并回余额，没结算的注全额退回，以前的盈亏记成「旧功能收益 / 旧功能亏损」。', en: 'The BTC 5-minute prediction, the game wallet and factor mining are no longer offered; game-wallet money is merged back into your balance, unsettled bets are refunded in full, and past results show as Legacy income / Legacy losses.' },
      },
      {
        kind: 'better',
        title: { zh: '交易指令可以写到 8000 字', en: 'Trading instructions up to 8000 characters' },
        desc: { zh: '给 Trader 的交易指令上限从 4000 字提到 8000 字。', en: 'The limit on a Trader\'s trading instructions goes from 4000 to 8000 characters.' },
      },
    ],
  },
  {
    version: '3.7.0',
    date: '2026-12-22',
    items: [
      {
        kind: 'new',
        title: { zh: '经验提醒', en: 'Experience reminders' },
        desc: { zh: 'Trader 每天整理一次记忆，把做过的单子写成通俗易懂的提醒，分成行情经验、自己的毛病、没做的单子三类，替掉原来的经验账本、单笔复盘和每日反思。', en: 'Once a day a Trader turns its finished trades into plain-language reminders of three kinds (market lessons, its own mistakes, trades not taken), replacing the experience ledger, per-trade debriefs and the daily reflection.' },
      },
      {
        kind: 'better',
        title: { zh: '先看盘，再看经验', en: 'Market first, reminders second' },
        desc: { zh: '每一轮先看行情、写下各币看法，再按看法拿到对应行情的提醒，到这一步才能开仓、加仓、反手。', en: 'Each round reads the market and writes a view per coin first, then gets the reminders for that kind of market; only then can it open, add to or reverse a position.' },
      },
      {
        kind: 'better',
        title: { zh: '影子单按真单规则跑', en: 'Shadow orders run like real ones' },
        desc: { zh: '影子单要写数量，模拟盘按盘口实时成交，手续费和资金费照算，到期时长可以定 1 到 168 小时。', en: 'Shadow orders carry a quantity, fill live against the order book with fees and funding counted, and can expire after anywhere from 1 to 168 hours.' },
      },
      {
        kind: 'better',
        title: { zh: 'Trader 下单限制放宽', en: 'Looser order rules for Traders' },
        desc: { zh: '止损可以往近挪也可以往远挪，挂上就会成交的限价单不再被拒，技术指标的周期也能自己定。', en: 'Stops can move farther as well as closer, limit orders that would fill at once are no longer refused, and indicator periods can be chosen.' },
      },
      {
        kind: 'better',
        title: { zh: '合约手续费和资金费调整', en: 'Futures fee and funding changes' },
        desc: { zh: '合约吃单手续费从 0.04% 改成 0.05%；资金费按结算那一刻的持仓算，之后马上平掉也算数。', en: 'The futures taker fee goes from 0.04% to 0.05%, and funding is settled on what you hold at that moment, even if you close right after.' },
      },
    ],
  },
  {
    version: '3.6.0',
    date: '2026-12-15',
    items: [
      {
        kind: 'new',
        title: { zh: '影子单', en: 'Shadow orders' },
        desc: { zh: 'Trader 把认真考虑过但没做的单子记下来，系统按之后的 5 分钟 K 线算出它要是做了是赚是亏，结果在经验账本页看。', en: 'Traders note down trades they seriously considered but did not take; the system works out from the following 5-minute candles how each would have ended, shown on the ledger page.' },
      },
      {
        kind: 'new',
        title: { zh: '每日反思', en: 'Daily reflection' },
        desc: { zh: '每天 08:00 的统一复盘改成每日反思：把做了的单子和没做的影子单放在一起看，能回查过去某一轮，并写一段简报给 Trader 下次醒来读。', en: 'The 08:00 daily review becomes a daily reflection: it looks at the trades taken together with the shadow orders, can look up any past round, and writes a brief the Trader reads on its next wake.' },
      },
      {
        kind: 'new',
        title: { zh: '经验账本单独成页', en: 'The ledger gets its own page' },
        desc: { zh: '经验账本、影子单、判断准不准放进一个新页面：每条经验带编号，可以筛选和排序，和影子单互相点着跳。', en: 'The ledger, shadow orders and accuracy now live on one new page: every lesson has a number, the list can be filtered and sorted, and lessons and shadow orders link to each other.' },
      },
      {
        kind: 'better',
        title: { zh: '页面说明精简', en: 'Less small print' },
        desc: { zh: '全站标题下面的说明和表单下面的提示大幅删减；Trader 配置台改成两栏，开关放回它管的那块内容里。', en: 'Descriptions under headings and hints under form fields are cut back across the site; the Trader setup page moves to two columns, with each switch inside the block it controls.' },
      },
      {
        kind: 'fix',
        title: { zh: '暂停的 Trader 权益不更新', en: 'Paused Traders showed stale equity' },
        desc: { zh: '暂停期间留下的仓位止盈止损后，榜单和净值曲线现在会跟着更新。', en: 'When positions left open hit their stop or target while a Trader is paused, the leaderboard and equity curve now follow.' },
      },
    ],
  },
  {
    version: '3.5.0',
    date: '2026-12-06',
    items: [
      {
        kind: 'new',
        title: { zh: '开场多一块近期走势', en: 'Recent price action in the opening' },
        desc: { zh: 'Trader 醒来先看到每个币近 6 小时到 3 天涨跌了多少、来回走得多厉害，急拉急砸有几根半小时内就回吐了一半，以及价格在近几天区间里的位置；只给数字，不替它下判断。', en: 'On waking, a Trader first sees how much each coin moved over the last 6 hours to 3 days and how much it went back and forth, how many sharp candles gave back half within half an hour, and where price sits in its recent range; numbers only, with no judgement made for it.' },
      },
      {
        kind: 'new',
        title: { zh: '开场战绩多三行', en: 'Three more lines in the opening record' },
        desc: { zh: '战绩按开仓时写的行情判断分一次、按进场时价格已经走了多远分一次，再看亏损单出场后价格有没有回到第一档止盈。', en: 'The record is split by the market read written at entry and by how far price had already run at entry, and shows whether price reached the first take-profit after losing exits.' },
      },
      {
        kind: 'new',
        title: { zh: '经验账本分大类', en: 'Experience ledger groups' },
        desc: { zh: '同一类问题的经验归进一个大类合起来记账，账本页按大类展示；统一复盘每天自己给单子分组，并检查大类该不该拆、合、改名。', en: 'Lessons about the same kind of problem sit in one group and are scored together, and the ledger page shows them by group; the daily unified review groups trades itself and checks whether groups should be split, merged or renamed.' },
      },
      {
        kind: 'new',
        title: { zh: 'Trader 可以交给 agy 跑', en: 'Traders can run on agy' },
        desc: { zh: '管理员可以把一只 Trader 交给官方 agy 命令行跑，交易和数据工具经 MCP 给它，这样跑的 Trader 带「agy & MCP」标记。', en: 'An admin can hand one Trader to the official agy CLI, with the trading and data tools reaching it over MCP; a Trader run this way carries an "agy & MCP" tag.' },
      },
      {
        kind: 'better',
        title: { zh: '行情工具整理', en: 'Market tools tidied' },
        desc: { zh: 'Trader 多了财经日历和资金流向两个工具；K 线带上主动买入量、时间换成新加坡时间，盘口按价位归并，期权波动率按到期日列。', en: 'Traders gain the economic calendar and fund flows tools; candles carry taker buy volume and Singapore times, the order book is merged by price level, and option IV is listed by expiry.' },
      },
    ],
  },
  {
    version: '3.4.1',
    date: '2026-11-30',
    items: [
      {
        kind: 'new',
        title: { zh: '开仓先写下行情判断', en: 'Market read written at entry' },
        desc: { zh: 'Trader 开仓时要写下当时的行情判断（单边、震荡、说不准）和一句看法，设了止盈还要写目标凭什么到得了；时间线、持仓和做完的交易里都看得到。', en: 'When it opens a position, a Trader writes down its read of the market (trending, ranging or unsure) with its view, and with a take-profit set, why the target can be reached; the timeline, positions and closed trades show it.' },
      },
      {
        kind: 'new',
        title: { zh: '交易卡片带上持仓中的走势', en: 'Trade cards show the path while held' },
        desc: { zh: '做完的交易多一行：持仓中最大浮盈几 R，开仓时设的止盈到过几档。', en: 'Closed trades gain a line: the largest open profit in R while held, and how many of the take-profit rungs set at entry were reached.' },
      },
      {
        kind: 'new',
        title: { zh: 'Trader 能翻自己做过的单子', en: 'Traders can look back at their trades' },
        desc: { zh: '每次醒来都能查本局做完的单子，开场看到的战绩多了止盈到达情况和最近 10 笔。', en: 'On every wake-up a Trader can look up this round\'s closed trades, and the record it starts from adds take-profit reach and the last 10 trades.' },
      },
      {
        kind: 'better',
        title: { zh: '统一复盘按结局归类', en: 'Unified review sorted by outcome' },
        desc: { zh: '单子按结局分成到过第一档止盈、到过 +0.5R 最后没赚、没到过 +0.5R 和其余四类，每类写病因，开头一张行情判断 × 结局的表。', en: 'Trades are sorted into four outcomes (reached the first take-profit, reached +0.5R but not in profit at the end, never reached +0.5R, the rest), each with its cause, under a table of market read against outcome.' },
      },
      {
        kind: 'better',
        title: { zh: '行情工具只给数字', en: 'Market tools give numbers only' },
        desc: { zh: '工具说明不再附带超买超卖、趋势震荡这类判读，技术指标还能带上最近至多 48 根 K 线上的数值。', en: 'Tool descriptions no longer carry readings such as overbought or trending, and indicators can also return their values over up to the last 48 candles.' },
      },
    ],
  },
  {
    version: '3.4.0',
    date: '2026-11-27',
    items: [
      {
        kind: 'new',
        title: { zh: '更新不停机', en: 'Updates without downtime' },
        desc: { zh: '服务更新时新实例先接手，旧实例把手上的活做完再退，Trader 正在跑的那一轮不会被打断。', en: 'During an update a new instance takes over first and the old one finishes what it has in hand, so a Trader round in progress is no longer cut off.' },
      },
      {
        kind: 'better',
        title: { zh: '行情断线重连更快', en: 'Faster quote reconnect' },
        desc: { zh: '行情推送断开后 1 秒就重连，原来要等 5 秒。', en: 'Live quotes reconnect 1 second after a drop, down from 5.' },
      },
      {
        kind: 'better',
        title: { zh: '被更新打断的一轮不算失败', en: 'Rounds cut by an update are not failures' },
        desc: { zh: '服务更新时没跑完的一轮记成「服务更新，这一轮提前收尾」，不计入连续失败，Trader 不会因此被自动暂停。', en: 'A round an update cuts short is recorded as "Service update" and no longer counts toward consecutive failures, so the Trader is not auto-paused for it.' },
      },
      {
        kind: 'better',
        title: { zh: '开屏标出数据来源', en: 'Data source on the splash screen' },
        desc: { zh: '开屏动画下方多了一行 Data via Binance。', en: 'The splash screen now carries a "Data via Binance" line.' },
      },
      {
        kind: 'fix',
        title: { zh: '复盘素材里的价位取整', en: 'Rounded prices in review material' },
        desc: { zh: '复盘看到的价位取整，不再带 8 位小数。', en: 'Prices shown to reviews are rounded instead of carrying 8 decimals.' },
      },
    ],
  },
  {
    version: '3.3.2',
    date: '2026-11-25',
    items: [
      {
        kind: 'new',
        title: { zh: 'Trader 的资金账单和持仓历史', en: 'Funds ledger and position history for Traders' },
        desc: { zh: 'Trader 页多了资金账单和合约持仓历史两个页签，不用登录就能看它这一局的每笔流水和每笔仓位。', en: 'A Trader\'s page gains a funds ledger tab and a position history tab, open to everyone: every balance change and every closed position of the current round.' },
      },
      {
        kind: 'new',
        title: { zh: '立即复盘一笔', en: 'Debrief a trade right away' },
        desc: { zh: '做完的交易卡片上多了「立即复盘」，委托人不用等满 24 小时就能复盘这一笔。', en: 'Closed-trade cards get a "Debrief now" button, so the owner can debrief a trade without waiting 24 hours.' },
      },
      {
        kind: 'better',
        title: { zh: '全仓流水分开记', en: 'Cross-margin ledger split by type' },
        desc: { zh: '全仓的平仓结算、资金费、强平各记一条并带上币种，不再合成一条「全仓结算」。', en: 'Cross-margin closes, funding fees and liquidations are booked separately with their symbol, instead of one "Cross settlement" row.' },
      },
      {
        kind: 'better',
        title: { zh: '单笔复盘按统一复盘分组', en: 'Debriefs grouped by unified review' },
        desc: { zh: '时间线筛到单笔复盘时，按进哪一篇统一复盘分组，还没进的标出预计是哪一篇。', en: 'Filtering the timeline to debriefs groups them by the unified review they go into, with the expected one shown for those still waiting.' },
      },
      {
        kind: 'fix',
        title: { zh: '统一复盘的素材和记账更准', en: 'More accurate unified reviews' },
        desc: { zh: '统一复盘会列出窗口里还拿着的仓位，同一轮开的几笔只记一次，经验账本不再限条数；委托人能点开看统一复盘的过程。', en: 'Unified reviews list positions still held in the window, count trades opened in the same round once, and no longer cap the experience ledger; owners can open a review\'s process.' },
      },
    ],
  },
  {
    version: '3.3.1',
    date: '2026-11-24',
    items: [
      {
        kind: 'better',
        title: { zh: '时间线只写结果', en: 'Leaner timeline' },
        desc: { zh: '改止损写原价到新价，平仓写成交价和盈亏，开仓列成一块小面板；长的思考默认收起，点开再看。', en: 'Stops read old → new, closes show the fill price and PnL, entries sit in a small panel, and long reasoning stays folded until you open it.' },
      },
      {
        kind: 'fix',
        title: { zh: '复盘对得上每一笔单子', en: 'Reviews line up with each trade' },
        desc: { zh: '几轮同时在跑时，单笔复盘只看这个币的那几轮、按实际先后排，统一复盘也分得清盯盘命中是开场还是中途告诉它的。', en: 'With several rounds running at once, a per-trade review reads only that symbol\'s rounds in the order they really ran, and the daily review tells whether a watch hit was reported at the start or mid-round.' },
      },
      {
        kind: 'fix',
        title: { zh: '净值曲线按每轮结束排', en: 'Equity follows each round\'s end' },
        desc: { zh: '最新权益和净值曲线按一轮跑完时的权益排，几轮重叠时不再顶错；新开一局第一笔的开平仓点也画得出来。', en: 'Latest equity and the curve use the equity taken as each round ends, so overlapping rounds no longer swap values, and a new run\'s first trade shows on the curve.' },
      },
      {
        kind: 'fix',
        title: { zh: 'Responses 端点的工具参数', en: 'Tool arguments on Responses endpoints' },
        desc: { zh: '用 OpenAI Responses 协议的端点时，工具里的可选参数不再被当成必填。', en: 'On OpenAI Responses endpoints, optional tool arguments are no longer treated as required.' },
      },
    ],
  },
  {
    version: '3.3.0',
    date: '2026-11-23',
    items: [
      {
        kind: 'new',
        title: { zh: '一个账号最多 3 个 Trader', en: 'Up to three Traders per account' },
        desc: { zh: '可以同时开 3 个 Trader，各用各的账户；对话里提到 Trader 时会让你选是哪一个。', en: 'Run up to three Traders side by side, each on its own account; chat asks which one you mean.' },
      },
      {
        kind: 'new',
        title: { zh: '单笔复盘', en: 'Per-trade reviews' },
        desc: { zh: '每笔单子平仓满 24 小时单独复盘一次，每天再出一篇统一复盘。', en: 'Each trade is reviewed on its own 24 hours after it closes, plus one combined review a day.' },
      },
      {
        kind: 'new',
        title: { zh: '权益回落警报', en: 'Equity drawdown alert' },
        desc: { zh: '权益从最高点回落到你设的比例时，提前叫醒 Trader 看一次整盘。', en: 'When equity falls from its high by the percentage you set, the Trader is woken early to look over everything.' },
      },
      {
        kind: 'better',
        title: { zh: '唤醒按币并行', en: 'Wake-ups run per symbol' },
        desc: { zh: '盯盘命中和警报只叫醒处理那一个币的一轮，几轮可以同时跑；心跳只留 1h 和 4h。', en: 'A watch hit or an alert wakes a round for that one symbol and several can run at once; heartbeats are now 1h or 4h only.' },
      },
      {
        kind: 'better',
        title: { zh: '经验账本按真实单子记账', en: 'Experience ledger scored on real trades' },
        desc: { zh: '每条经验名下记的是真实单子的盈亏，单子够了自动转正，亏回去自动降级。', en: 'Each lesson is scored on the actual trades filed under it, then promoted or demoted automatically.' },
      },
    ],
  },
  {
    version: '3.2.0',
    date: '2026-11-17',
    items: [
      {
        kind: 'new',
        title: { zh: '合约盘口', en: 'Futures order book' },
        desc: { zh: '交易页能看按档位合并的买卖盘。', en: 'The trading page shows bids and asks merged by price step.' },
      },
      {
        kind: 'new',
        title: { zh: 'Trader 分档入场和反手', en: 'Scaled entries and reversals' },
        desc: { zh: '一笔单可以分几档进场，也能直接反手。', en: 'A Trader can enter in several tranches, or flip a position in one move.' },
      },
      {
        kind: 'new',
        title: { zh: 'Trader 联网搜索', en: 'Web search for Traders' },
        desc: { zh: 'Trader 的开关和模型端点都开了联网搜索，它下决定前会先查消息。', en: 'With search on for both the Trader and its endpoint, it looks things up before it decides.' },
      },
      {
        kind: 'better',
        title: { zh: '全站换新版式', en: 'New look across the site' },
        desc: { zh: '首页、行情、持仓、竞技场等页面全部重排，登录页重做。', en: 'Home, markets, portfolio and the arena are re-laid out; the login page is rebuilt.' },
      },
    ],
  },
  {
    version: '3.1.0',
    date: '2026-11-07',
    items: [
      {
        kind: 'new',
        title: { zh: 'Google 登录', en: 'Google sign-in' },
        desc: { zh: '可以直接用 Google 账号登录。', en: 'Log in with your Google account.' },
      },
      {
        kind: 'new',
        title: { zh: 'Trader 盯盘条件', en: 'Watch conditions for Traders' },
        desc: { zh: 'Trader 能自己设盯盘条件，命中就被叫醒，不用等下一次心跳。', en: 'A Trader sets its own watch conditions and wakes the moment one hits.' },
      },
      {
        kind: 'better',
        title: { zh: 'Trader 配置台和工作台重做', en: 'Rebuilt Trader setup and workbench' },
        desc: { zh: '可选币扩到 8 个，持仓盈亏跟着实时标记价走。', en: 'Eight symbols to choose from, and position PnL follows the live mark price.' },
      },
      {
        kind: 'better',
        title: { zh: '研判对话能查更多数据', en: 'More data in analysis chat' },
        desc: { zh: '直接查 K 线指标、持仓量和多空比、财经日历、大户持仓。', en: 'Candles, indicators, open interest, long/short ratios, the economic calendar and whale positions.' },
      },
      {
        kind: 'better',
        title: { zh: '合约撮合更贴近实盘', en: 'Futures matching closer to live' },
        desc: { zh: '限价单能成交就当场成交，强平按盘口价并收清算费。', en: 'Fillable limit orders fill at once; liquidations use book prices plus a fee.' },
      },
    ],
  },
  {
    version: '3.0.0',
    date: '2026-10-23',
    items: [
      {
        kind: 'new',
        title: { zh: '因子挖掘', en: 'Alpha factor mining' },
        desc: { zh: '顶栏新入口：看因子库，和因子交易员的持仓、净值。', en: 'Top bar entry: the factor library, the factor trader\'s positions and equity.' },
      },
      {
        kind: 'new',
        title: { zh: '交易指令生成器', en: 'Trading instruction generator' },
        desc: { zh: '帮你写 Trader 用的交易指令。', en: 'Helps you write the trading instructions your Trader follows.' },
      },
      {
        kind: 'new',
        title: { zh: '对话能派子 agent', en: 'Sub-agents in chat' },
        desc: { zh: '调研和行情分析可以派给后台子 agent，报告回来再补答。', en: 'Research and market analysis run in background sub-agents, then it follows up.' },
      },
      {
        kind: 'better',
        title: { zh: '对话面板重做', en: 'Rebuilt chat panel' },
        desc: { zh: '悬浮球换成橙色星球，过程可以逐条展开看。', en: 'An orange planet replaces the floating ball, and each step can be expanded.' },
      },
      {
        kind: 'better',
        title: { zh: '资金费按各合约的结算时刻收', en: 'Funding on each contract\'s schedule' },
        desc: { zh: '不再统一一个时间，跟 Binance 每个合约自己的结算时刻走。', en: 'Each contract now follows its own Binance settlement times.' },
      },
    ],
  },
];

/** 最新一版的版本号，顶栏图标拿它跟看过的那版比 */
export const LATEST_VERSION = RELEASES[0].version;

/** 这一版在 GitHub 上的完整发布说明 */
export const releaseUrl = (version: string) => `https://github.com/mamawai/wtfibought/releases/tag/v${version}`;
