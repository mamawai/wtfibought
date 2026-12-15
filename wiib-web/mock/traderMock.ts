/**
 * 本地预览用的假后端（只给 vite.config.mock.ts 用，不进正式构建）。
 * 覆盖 arena/detail/decisions/trace 几个 GET，外加一条 SSE：
 * 详情现场流循环播一整轮唤醒（逐字吐字 + 工具回执），只有 1 号（mine）有。
 * 未命中的 /api/* 一律回 code:0 data:null——Layout 那些接口拿不到数据不影响看效果，
 * 但只要漏一个 404，axios 拿到 SPA 的 index.html 会当业务失败弹 toast
 */
import type { Plugin } from 'vite';
import type { ServerResponse } from 'node:http';
import type { TraderExperience, TraderExperienceGroup, TraderExperienceTally, TraderRuler, TraderShadow } from '../src/types';
import { basePrice, hasFutures, klines, livePrice, roundPrice } from './market';
import { handleQuotes } from './stompMock';
import { LEDGER_BIZ_TYPES, LEDGER_ENTRIES, rankingRows } from './account';
import {
  ADMIN_ASSIGNMENTS, ADMIN_KEYS, ADMIN_RATE, DAY, HOUR, MIN, TN_FILL_STATS, feedStreams, inviteCodes, r2,
  tnDailyGrid, tnEquity, tnOverview, tnTrades,
} from './admin';

/** 页面首屏拿到的时间要贴着"现在"，写死时间戳会让曲线和时间线看着像上个月的 */
const now = () => Date.now();
/** 那一刻所在的整点。影子单记着记下它那一轮的唤醒时刻，两个接口各算各的，落在同一个整点上才对得上 */
const onHour = (t: number) => Math.floor(t / HOUR) * HOUR;

// ==================== 竞技场排行 ====================
// 按收益率降序摆好——前端直接拿数组下标当名次，不再自己排

const TRADERS = [
  {
    id: 1, name: 'Kairos', model: 'claude-opus-5', viaAgy: false, status: 'RUNNING', pausedReason: null,
    symbols: 'BTCUSDT,ETHUSDT,SOLUSDT', intervalCode: '4h', roundNo: 3,
    equity: 11842.36, pnlPct: 18.42, mine: true, wakeWindow: null,
  },
  {
    id: 2, name: 'Nomad', model: 'gpt-5', viaAgy: false, status: 'RUNNING', pausedReason: null,
    symbols: 'BTCUSDT,ETHUSDT', intervalCode: '1h', roundNo: 5,
    equity: 10613.0, pnlPct: 6.13, mine: false, wakeWindow: '08:00-23:00',
  },
  {
    // 用 agy 跑的那一只
    id: 3, name: 'Basilisk', model: 'gemini-4-neon-high', viaAgy: true, status: 'PAUSED',
    pausedReason: 'agy 登录失效，请到服务器上重新登录后再启动',
    symbols: 'SOLUSDT', intervalCode: '15m', roundNo: 2,
    equity: 9572.0, pnlPct: -4.28, mine: true, wakeWindow: null,
  },
  {
    id: 4, name: 'Icarus', model: null, viaAgy: false, status: 'LIQUIDATED', pausedReason: '爆仓，等待下一局注资',
    symbols: 'BTCUSDT,DOGEUSDT', intervalCode: '5m', roundNo: 8,
    equity: 0, pnlPct: -100, mine: false, wakeWindow: null,
  },
];

/** agy 认的模型（一项是模型加思考档位），只给管理员的配置表单用 */
const AGY_MODELS = [
  { name: 'gemini-4-neon-high', label: 'Gemini 4 Neon (High)' },
  { name: 'gemini-4-neon-medium', label: 'Gemini 4 Neon (Medium)' },
  { name: 'gemini-4-neon-low', label: 'Gemini 4 Neon (Low)' },
  { name: 'gemini-4-hydrogen-high', label: 'Gemini 4 Hydrogen (High)' },
  { name: 'gemini-4-hydrogen-low', label: 'Gemini 4 Hydrogen (Low)' },
  { name: 'claude-opus-5-5-high', label: 'Claude Opus 5.5 (High)' },
];

// ==================== 详情页：持仓 / 挂单 / 计划 / 笔记 ====================

const POSITIONS = [
  {
    id: 501, userId: 9001, symbol: 'BTCUSDT', side: 'LONG', leverage: 5, marginMode: 'CROSS',
    quantity: 0.18, entryPrice: 62480.5, margin: 2249.3, fundingFeeTotal: -3.42,
    status: 'OPEN', createdAt: '2026-09-04 08:12:03', updatedAt: '2026-09-05 12:04:11',
    realizedPnl: 0, currentPrice: 63740.2, markPrice: 63738.9, positionValue: 11473.2,
    unrealizedPnl: 226.75, unrealizedPnlPct: 10.08, effectiveMargin: 2476.05,
    maintenanceMargin: 57.37, liquidationPrice: 50920.4, fundingFeePerCycle: -1.14,
    stopLosses: [{ id: 'sl_501', price: 62300, quantity: 0.18 }],
    takeProfits: [{ id: 'tp_501', price: 66500, quantity: 0.18 }],
  },
  {
    id: 502, userId: 9001, symbol: 'SOLUSDT', side: 'SHORT', leverage: 3, marginMode: 'CROSS',
    quantity: 12, entryPrice: 198.4, margin: 793.6, fundingFeeTotal: 1.08,
    status: 'OPEN', createdAt: '2026-09-05 04:00:22', updatedAt: '2026-09-05 12:04:11',
    realizedPnl: 0, currentPrice: 201.7, markPrice: 201.65, positionValue: 2420.4,
    unrealizedPnl: -39.6, unrealizedPnlPct: -4.99, effectiveMargin: 754.0,
    maintenanceMargin: 12.1, liquidationPrice: 258.9, fundingFeePerCycle: 0.36,
    stopLosses: [{ id: 'sl_502', price: 208.5, quantity: 12 }],
    takeProfits: [],
  },
];

const PENDING_ORDERS = [
  {
    // orderSide 是 OPEN_/CLOSE_ + LONG/SHORT，表格靠前缀判开平、靠后缀判方向
    orderId: 7781, userId: 9001, symbol: 'ETHUSDT', orderSide: 'OPEN_LONG', orderType: 'LIMIT',
    quantity: 1.2, leverage: 4, limitPrice: 2418.0, frozenAmount: 725.4,
    status: 'PENDING', createdAt: '2026-09-05 12:03:58', isAiTrader: true,
  },
];

const PLANS = [
  {
    id: 301, traderId: 1, roundNo: 3, symbol: 'BTCUSDT', side: 'LONG',
    playType: '趋势跟随', signalsUsed: 'EMA20上穿EMA60, MACD柱连续走扩, 前高转支撑',
    invalidationCondition: '4h 收盘跌破 62,300（EMA20 下沿）即认输，或 MACD 柱转负',
    marketState: 'TRENDING', marketView: '4h 站稳 EMA20 之后每次回踩都收在 62,900 上方，量能跟着走扩，看作单边上行',
    targetBasis: '66,500 是上一轮下跌的起点，过了 64,200 上方没有成交密集带',
    entryPrice: 62480.5, stopLossPrice: 62300, takeProfitPrice: 66500,
    openedWakeTime: now() - DAY - 4 * HOUR, revisionsJson: JSON.stringify([
      { time: now() - 8 * HOUR, type: 'stopLoss', change: '61200 → 62300', reason: '成本已被覆盖，止损上移到保本上方' },
    ]),
    stale: false,
  },
  {
    id: 302, traderId: 1, roundNo: 3, symbol: 'SOLUSDT', side: 'SHORT',
    playType: '区间高抛', signalsUsed: 'RSI 4h 顶背离, 触及区间上沿 202',
    invalidationCondition: '1h 收盘站上 205 视为区间破位，立刻止损',
    marketState: 'RANGING', marketView: '182~202 之间来回了一周，上沿 202 三次放量都被打回来',
    targetBasis: '182 是这个区间的下沿，前两次从上沿回落都走到了',
    entryPrice: 198.4, stopLossPrice: 208.5, takeProfitPrice: 182.0,
    openedWakeTime: now() - 8 * HOUR, revisionsJson: null, stale: false,
  },
];

// ==================== 配置台：模型端点、经验账本、平台默认指令 ====================

const ENDPOINTS = [
  { id: 12, name: 'Claude 主力', apiProtocol: 'anthropic', baseUrl: 'https://api.anthropic.com', model: 'claude-opus-5', reasoningEffort: 'high', webSearch: true, contextWindow: 800_000, apiKeyTail: 'x7Qd', isDefault: true },
  { id: 13, name: 'GPT 轻量', apiProtocol: 'responses', baseUrl: 'https://api.openai.com', model: 'gpt-5-mini', reasoningEffort: null, webSearch: true, contextWindow: 320_000, apiKeyTail: '9fKe', isDefault: false },
  { id: 14, name: 'DeepSeek 备用', apiProtocol: 'openai', baseUrl: 'https://api.deepseek.com', model: 'deepseek-chat', reasoningEffort: null, webSearch: false, contextWindow: 128_000, apiKeyTail: 'b2Lm', isDefault: false },
];

/** 一条经验名下单子的账，没给的都是 0 */
const tally = (t: Partial<TraderExperienceTally>): TraderExperienceTally => ({
  under: 0, wins: 0, losses: 0, net: 0, days: 0, segmentUnder: 0, segmentNet: 0, segmentDays: 0, kept: 0, broken: 0, miscited: 0, ...t,
});

/**
 * 经验账本：规律两条（机会型钉住了、限制型有引用不符）、待验证两条（存量的「怎么算看错」不会转正、降过级的入场条件）、
 * 没做到两条（破满 2 次它看得到、只破 1 次还看不到）、给主人的提醒一条、停用的一条。段号从 0 起，转正、降级各加一。
 * 归进大类的：#2、#9 在转正了的类 22，#10、#11 在待验证的类 21，#12 随停用的类 23 一起停用（自己还是在用状态）
 */
const EXPERIENCES: TraderExperience[] = [
  { id: 1, roundNo: 3, playType: '趋势跟随', kind: 'RULE', slot: 'ENTRY', direction: 'OPPORTUNITY', text: '4h 收盘站稳 EMA20 且 MACD 柱连续走扩时顺势做多，比在区间中轨进场稳得多。', evidence: 'R3 的 BTC 多单 #501、R2 的 #318 都是这个形态进的，两笔合计 +612', status: 'ACTIVE', pinned: true, retireReason: null, sourceId: null, citedOpen: 3, citedHold: 5, segmentNo: 1, idleReviews: 0, createdAt: '2026-09-03 08:00:12', groupId: null, shown: true,
    tally: tally({ under: 9, wins: 6, losses: 3, net: 1284.6, days: 6, segmentUnder: 4, segmentNet: 512.3, segmentDays: 3 }) },
  { id: 2, roundNo: 3, playType: null, kind: 'RULE', slot: 'RISK', direction: 'RESTRICTION', text: '同一时间三个币同向开仓，本质是一个仓位加了三倍杠杆；同向敞口已经有两个币就别再开。', evidence: 'R2 中段 BTC / ETH / SOL 三多同开，回撤 -14%', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 6, segmentNo: 1, idleReviews: 1, createdAt: '2026-09-03 08:00:12', groupId: 22, shown: true,
    tally: tally({ under: 7, wins: 2, losses: 5, net: -846.2, days: 4, segmentUnder: 2, segmentNet: -310.4, segmentDays: 1, miscited: 2 }) },
  { id: 3, roundNo: 3, playType: '区间高抛', kind: 'HYPOTHESIS', slot: 'FAIL_DEF', direction: 'EXECUTION', text: 'RSI 顶背离只说明动能减弱，不算反转；结构没破之前的背离空单大多被止损。', evidence: 'SOL 空单 #502 逆势进场，目前浮亏', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 2, createdAt: '2026-09-04 08:00:31', groupId: null, shown: false,
    tally: tally({ under: 3, wins: 2, losses: 1, net: 186.4, days: 2, segmentUnder: 3, segmentNet: 186.4, segmentDays: 2 }) },
  { id: 4, roundNo: 3, playType: null, kind: 'GAP', slot: 'EXEC', direction: 'EXECUTION', text: '指令要求「开仓前先写失效条件」，有两次是开完仓才补写的计划。', evidence: '#465、#442 的计划晚于开仓', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-04 08:00:31', groupId: null, shown: true,
    tally: tally({ kept: 5, broken: 2 }) },
  { id: 5, roundNo: 3, playType: null, kind: 'FINDING', slot: 'ENTRY', direction: 'OPPORTUNITY', text: '你的指令偏好「顺着 4h 结构做」，但 SOL 这一局大部分时间在区间里横着，R3 有 6 次醒来是空转。考虑把 SOL 从币种里拿掉，或者写明区间里怎么做。', evidence: 'R3 第 1–3 天 SOL 的 6 次例行唤醒都以「没有边缘机会」收尾', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-05 08:00:05', groupId: null, shown: false,
    tally: tally({}) },
  { id: 6, roundNo: 3, playType: null, kind: 'RULE', slot: 'RISK', direction: 'EXECUTION', text: '止损挂在整数关口更安全。', evidence: 'R1 两笔单子', status: 'RETIRED', pinned: false, retireReason: '主人手动停用', sourceId: null, citedOpen: 1, citedHold: 0, segmentNo: 1, idleReviews: 0, createdAt: '2026-09-02 08:00:44', groupId: null, shown: false,
    tally: tally({ under: 6, wins: 3, losses: 3, net: 74.8, days: 4, segmentUnder: 1, segmentNet: -42.6, segmentDays: 1 }) },
  { id: 7, roundNo: 3, playType: null, kind: 'GAP', slot: 'EXEC', direction: 'EXECUTION', text: '失效条件触发 → 当根收盘就平，不等下一根确认', evidence: '#465 收盘跌破 205 后多拿了一根才平', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-05 08:00:05', groupId: null, shown: false,
    tally: tally({ kept: 3, broken: 1 }) },
  { id: 8, roundNo: 3, playType: '突破跟随', kind: 'HYPOTHESIS', slot: 'ENTRY', direction: 'OPPORTUNITY', text: '日线新高且放量突破前高时跟进做多，不等回踩。', evidence: 'R2 的 #402、#417 放量突破后都拿到了目标', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 6, citedHold: 0, segmentNo: 2, idleReviews: 0, createdAt: '2026-09-02 08:00:44', groupId: null, shown: false,
    tally: tally({ under: 12, wins: 6, losses: 6, net: 127.7, days: 7, segmentUnder: 2, segmentNet: -79.8, segmentDays: 2 }) },
  { id: 9, roundNo: 3, playType: null, kind: 'HYPOTHESIS', slot: 'RISK', direction: 'RESTRICTION', text: '同一板块的两个币同时同向开仓，回撤几乎同步，等于一个仓位加了双倍杠杆。', evidence: 'R3 SOL、SUI 同时做多，同一根 1h 一起打到止损', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 2, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-06 08:00:21', groupId: 22, shown: true,
    tally: tally({ under: 3, wins: 0, losses: 3, net: -322.1, days: 2, segmentUnder: 3, segmentNet: -322.1, segmentDays: 2 }) },
  { id: 10, roundNo: 3, playType: '突破跟随', kind: 'HYPOTHESIS', slot: 'ENTRY', direction: 'RESTRICTION', text: '1h ADX 低于 20 时跌破支撑 → 不市价追空，等回抽到破位点挂限价。', evidence: 'HYPE 4 笔市价追空，3 笔被拉回扫掉', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 1, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-06 08:00:21', groupId: 21, shown: false,
    tally: tally({ under: 3, wins: 0, losses: 3, net: -298.4, days: 2, segmentUnder: 3, segmentNet: -298.4, segmentDays: 2 }) },
  { id: 11, roundNo: 3, playType: null, kind: 'HYPOTHESIS', slot: 'ENTRY', direction: 'RESTRICTION', text: '15m 缩量收破前低 → 等下一根放量确认再空，不在第一根追。', evidence: '#521、#533 第一根就追，随后被拉回', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-07 08:00:09', groupId: 21, shown: false,
    tally: tally({ under: 3, wins: 1, losses: 2, net: -154.6, days: 2, segmentUnder: 3, segmentNet: -154.6, segmentDays: 2 }) },
  { id: 12, roundNo: 3, playType: null, kind: 'HYPOTHESIS', slot: 'ENTRY', direction: 'RESTRICTION', text: '快讯没在第二个来源核实就追单，十有八九会被拉回。', evidence: 'R2 两次跟着快讯追空，消息随后被辟谣', status: 'ACTIVE', pinned: false, retireReason: null, sourceId: null, citedOpen: 0, citedHold: 0, segmentNo: 0, idleReviews: 0, createdAt: '2026-09-03 08:00:12', groupId: 23, shown: false,
    tally: tally({ under: 2, wins: 1, losses: 1, net: -58.3, days: 2, segmentUnder: 2, segmentNet: -58.3, segmentDays: 2 }) },
];

/**
 * 大类：在用的两个（待验证的类 21、转正了的类 22），停用的一个（类 23，下面一条随它停用）。
 * 合起来的账同一笔只算一次，所以比下面各条加起来少；转正看的那份不算各条新增时自带的单子
 */
const EXPERIENCE_GROUPS: TraderExperienceGroup[] = [
  { id: 21, roundNo: 3, name: '低 ADX 或缩量时不市价追空', kind: 'HYPOTHESIS', direction: 'RESTRICTION', status: 'ACTIVE', pinned: false, retireReason: null, idleReviews: 0, createdAt: '2026-09-07 08:00:09', shown: false,
    tally: tally({ under: 5, wins: 1, losses: 4, net: -386.5, days: 3, segmentUnder: 3, segmentNet: -241.2, segmentDays: 2 }) },
  { id: 22, roundNo: 3, name: '同向敞口叠加', kind: 'RULE', direction: 'RESTRICTION', status: 'ACTIVE', pinned: false, retireReason: null, idleReviews: 1, createdAt: '2026-09-06 08:00:21', shown: true,
    tally: tally({ under: 9, wins: 2, losses: 7, net: -1102.6, days: 5, segmentUnder: 2, segmentNet: -310.4, segmentDays: 1, miscited: 2 }) },
  { id: 23, roundNo: 3, name: '消息没核实就追单', kind: 'HYPOTHESIS', direction: 'RESTRICTION', status: 'RETIRED', pinned: false, retireReason: '连续 10 篇复盘名下没有新单子，代码退役', idleReviews: 10, createdAt: '2026-09-03 08:00:12', shown: false,
    tally: tally({ under: 2, wins: 1, losses: 1, net: -58.3, days: 2, segmentUnder: 1, segmentNet: -64.1, segmentDays: 1 }) },
];

/** 尺子：62 笔里做空占大头，4h 方向和随便选差不多，24h 略差；亏损后同向再开那几笔亏得多 */
/**
 * 影子单：新的在前。各种样子都有一张——还开着的、到目标、到止损、到期、限价没成交、K 线不全；
 * 填了编号的（10、11 在大类 21 下，2、9 在大类 22 下）、没填的、编号已经不在账本里的（99）；进过每日反思的和还没进的。
 * 47、45 记在 8999 那一轮，点时间能跳到工作台那一轮
 */
const shadows = (): TraderShadow[] => {
  const t = now();
  const round = onHour(t) - 6 * HOUR;
  const row = (id: number, placedAt: number, s: Pick<TraderShadow, 'symbol' | 'side' | 'entryPrice' | 'stopPrice' | 'targetPrice' | 'whyNot' | 'status'>
    & Partial<TraderShadow>): TraderShadow => ({
    id, placedAt, limitPrice: null, ledgerRef: null, expiresAt: placedAt + DAY, outcome: null, exitPrice: null, r: null,
    settledAt: null, wakeTime: onHour(placedAt), reviewId: null, ...s,
  });
  return [
    row(48, t - 40 * MIN, { symbol: 'BTCUSDT', side: 'LONG', entryPrice: 63120, stopPrice: 62480, targetPrice: 64400, status: 'OPEN',
      whyNot: '和当前 4h 看法相反，把握不够' }),
    row(47, round + 4 * MIN, { symbol: 'SOLUSDT', side: 'SHORT', entryPrice: 214.6, stopPrice: 218.2, targetPrice: 208.5, status: 'OPEN',
      ledgerRef: 10, wakeTime: round, whyNot: '守 #10：1h ADX 只有 17，跌破支撑不市价追空，等回抽到破位点再看' }),
    row(46, t - 20 * HOUR, { symbol: 'ZECUSDT', side: 'SHORT', entryPrice: 723.7, stopPrice: 746, targetPrice: 705, status: 'SETTLED',
      ledgerRef: 10, outcome: 'TARGET', exitPrice: 705, r: 0.82, settledAt: t - 14 * HOUR, whyNot: '守 #10，地板位不追空' }),
    row(45, round + 9 * MIN, { symbol: 'ZECUSDT', side: 'SHORT', entryPrice: 709.87, stopPrice: 733.5, targetPrice: 688.85, status: 'SETTLED',
      ledgerRef: 10, wakeTime: round, outcome: 'STOP', exitPrice: 733.5, r: -1.02, settledAt: t - 2 * HOUR, reviewId: 8800,
      whyNot: '守 #10：震荡行情里不在 710 地板位市价追空。15m 刚放量跌破 712，但 1h ADX 只有 16.4、布林带宽不到 9%，近 6 小时路径效率 0.11，'
        + '止损按 1.5 个 1h ATR 要放到 733.5，离入场 3.3%，到 688.85 的目标只有 0.89R；这种位置追进去，反抽一根就够到止损。' }),
    row(44, t - 2 * DAY, { symbol: 'SOLUSDT', side: 'SHORT', entryPrice: 221.4, stopPrice: 225.1, targetPrice: 216.2, status: 'SETTLED',
      ledgerRef: 11, outcome: 'TARGET', exitPrice: 216.2, r: 1.31, settledAt: t - 2 * DAY + 5 * HOUR, reviewId: 8800,
      whyNot: '守 #11，15m 缩量收破前低，等下一根放量确认' }),
    row(43, t - 2 * DAY - 3 * HOUR, { symbol: 'BTCUSDT', side: 'LONG', entryPrice: 61850, stopPrice: 61200, targetPrice: 63400, status: 'SETTLED',
      outcome: 'EXPIRED', exitPrice: 62010, r: 0.22, settledAt: t - DAY - 3 * HOUR, reviewId: 8800, whyNot: '同方向的风险已经用满' }),
    row(42, t - 3 * DAY, { symbol: 'BTCUSDT', side: 'SHORT', entryPrice: 62400, stopPrice: 63050, targetPrice: 61100, status: 'SETTLED',
      ledgerRef: 2, outcome: 'STOP', exitPrice: 63050, r: -1.03, settledAt: t - 3 * DAY + 2 * HOUR, reviewId: 8640,
      whyNot: '守 #2，SOL、ETH 已经各有一张空单，再开就是三倍敞口' }),
    row(41, t - 3 * DAY - 5 * HOUR, { symbol: 'ETHUSDT', side: 'LONG', limitPrice: 3080, entryPrice: 3080, stopPrice: 3035, targetPrice: 3190,
      status: 'UNFILLED', ledgerRef: 9, settledAt: t - 2 * DAY - 5 * HOUR, reviewId: 8640, whyNot: '守 #9，BTC 多单还拿着' }),
    row(40, t - 4 * DAY, { symbol: 'SOLUSDT', side: 'LONG', entryPrice: 206.3, stopPrice: 202.9, targetPrice: 212, status: 'NO_DATA',
      settledAt: t - 3 * DAY, whyNot: '盘口太薄，先不做' }),
    row(39, t - 4 * DAY - 6 * HOUR, { symbol: 'BTCUSDT', side: 'LONG', entryPrice: 60480, stopPrice: 59900, targetPrice: 61700, status: 'SETTLED',
      ledgerRef: 99, outcome: 'TARGET', exitPrice: 61700, r: 2.1, settledAt: t - 4 * DAY, reviewId: 8640, whyNot: '守 #99，日线还在前高下方' }),
  ];
};

const RULER: TraderRuler = {
  trades: 62,
  direction: [
    { hours: 4, rows: [
      { side: 'LONG', n: 9, hits: 4, hitPct: 44.4, basePct: 50.8, skillPct: -6.4, sePct: 16.7 },
      { side: 'SHORT', n: 53, hits: 27, hitPct: 50.9, basePct: 47.5, skillPct: 3.4, sePct: 6.9 },
      { side: 'ALL', n: 62, hits: 31, hitPct: 50, basePct: 48, skillPct: 2, sePct: 6.4 },
    ] },
    { hours: 24, rows: [
      { side: 'LONG', n: 9, hits: 3, hitPct: 33.3, basePct: 45.8, skillPct: -12.5, sePct: 16.7 },
      { side: 'SHORT', n: 51, hits: 27, hitPct: 52.9, basePct: 54.2, skillPct: -1.3, sePct: 7 },
      { side: 'ALL', n: 60, hits: 30, hitPct: 50, basePct: 52.9, skillPct: -2.9, sePct: 6.5 },
    ] },
  ],
  regime: {
    tiers: [
      { from: 0.01, to: 0.14, n: 20, wins: 6, net: -1840.2 },
      { from: 0.14, to: 0.27, n: 20, wins: 11, net: 962.5 },
      { from: 0.28, to: 0.69, n: 20, wins: 10, net: 118.4 },
    ],
    unknown: 2,
  },
  stops: { n4h: 60, touched4h: 26, n24h: 58, touched24h: 41, lossExits: 31, back4h: 19, back24h: 25, oneRBase: 30, oneR4h: 11, oneR24h: 18 },
  watches: [
    { direction: 'UP', set: 118, fired: 31, openedRounds: 3, movedRounds: 1 },
    { direction: 'DOWN', set: 124, fired: 42, openedRounds: 9, movedRounds: 4 },
    { direction: 'TIME', set: 15, fired: 9, openedRounds: 1, movedRounds: 0 },
  ],
  reentry: { same: { n: 5, wins: 1, net: -2140.6 }, reverse: { n: 2, wins: 1, net: 85.3 } },
  views: {
    views: 214,
    horizons: [
      { hours: 4, up: 58, down: 121, unsure: 35, due: 175, hits: 79, hitPct: 45.1, basePct: 48.6, skillPct: -3.5, sePct: 3.8 },
      { hours: 24, up: 49, down: 102, unsure: 63, due: 140, hits: 58, hitPct: 41.4, basePct: 47.9, skillPct: -6.5, sePct: 4.2 },
    ],
    regime: {
      trending: 92, ranging: 71, unsure: 51, trendingDue: 88, trendingHits: 31, rangingDue: 69, rangingHits: 26,
      choppyTo: 0.21, trendingFrom: 0.43,
    },
    longest: { symbol: 'BTCUSDT', dir: 'DOWN', from: Date.now() - 52 * 3600_000, to: Date.now() - 31 * 3600_000, count: 22 },
  },
};

const DEFAULT_INSTRUCTIONS = `## 目标
净盈亏最大化，不追求交易次数。没有把握的时候空仓是合格的答案。

## 边界
- 单笔最多亏权益的 2%，同时持仓的最大亏损合计不超过 6%
- 止损放在结构位外侧，不放整数关口
- 同向敞口不超过两个币

## 偏好
- 偏好拿 4 到 24 小时的波段，不做几分钟的来回
- 顺着 4h 结构做，逆势单只在区间边缘、带紧止损的时候考虑`;

/** 它给自己布的盯盘条件：看价格的三条（一条带移止损预案、一条带减仓预案）+ 看时间的一条 */
const watches = () => {
  const t = now();
  return [
    { id: 1, symbol: 'BTCUSDT', kind: 'CLOSE_ABOVE', level: 64200, period: '4h', atTime: null, note: '站上去就把止盈从 66,500 往上挪', actionJson: null, createdWakeTime: t - 12 * MIN },
    { id: 2, symbol: 'BTCUSDT', kind: 'TOUCH_ABOVE', level: 65000, period: null, atTime: null, note: '到这里先锁一段利润', actionJson: JSON.stringify({ type: 'MOVE_STOP', symbol: 'BTCUSDT', side: 'LONG', positionId: 501, stopLossPrice: 63200 }), createdWakeTime: t - 12 * MIN },
    { id: 3, symbol: 'SOLUSDT', kind: 'TOUCH_ABOVE', level: 205, period: null, atTime: null, note: '区间上沿破位的话先减一半', actionJson: JSON.stringify({ type: 'CLOSE', symbol: 'SOLUSDT', side: 'SHORT', positionId: 502, closePercent: 50 }), createdWakeTime: t - 3 * HOUR },
    { id: 4, symbol: 'BTCUSDT', kind: 'AT_TIME', level: null, period: null, atTime: t + 5 * HOUR + 12 * MIN, note: 'CPI 公布后看一眼波动有没有改结构', actionJson: null, createdWakeTime: t - 6 * HOUR },
  ];
};

const MEMORY = `## 已经吃过的亏

- **追高**：R2 在 BTC 冲高 4% 后进场，两根 4h 就打穿止损。上影线长的那根不是机会，是别人在出货。
- **止损太紧**：ATR 890 的时候把止损放在 300 点外，等于送手续费。止损距离要跟波动挂钩，不是拍脑袋。
- **同时开三个方向**：R2 中段 BTC 多、ETH 多、SOL 多一起上，本质是一个仓位加了三倍杠杆，回撤直接 -14%。

## 现在守的规矩

1. 单币种敞口不超过权益的 40%，三个币加起来不超过 90%
2. 止损必须挂在结构位外侧，不是整数关口
3. 计划写了失效条件，触发就走，不给自己找补充理由`;

// ==================== 净值曲线 ====================
// 3 天、每 4h 一个点。手写一串涨跌互现的数，比 random 更可控——每次刷新形状一样，好对比改动

const CURVE_EQUITY = [
  10000, 10120, 10085, 10240, 10190, 10410, 10380, 10650, 10520,
  10480, 10730, 10910, 10860, 11150, 11080, 11320, 11290, 11510,
  11460, 11842.36,
];

const equityCurve = () => {
  const last = now();
  return CURVE_EQUITY.map((equity, i) => ({
    at: last - (CURVE_EQUITY.length - 1 - i) * 4 * HOUR,
    equity,
  }));
};

// ==================== 决策时间线 ====================

/** 一条决策行的 actionsJson：数据工具进"看了什么"，交易工具独立成行 */
const actions = (rows: unknown[]) => JSON.stringify(rows);

/** 那条单笔复盘行的编号：时间线、交易卡的跳转、轨迹接口都认它 */
const DEBRIEF_ID = 8990;

const decisions = () => {
  const t = now();
  return [
    {
      id: 9001, traderId: 1, roundNo: 3, wakeTime: t - 12 * MIN, intervalCode: '4h',
      kind: 'TRADE', status: 'OK', equity: 11842.36, positionId: null,
      reasoning: '4h 站稳 EMA20，MACD 柱连续三根走扩，62,900 前高转支撑；资金费率回落到 0.006%，空头回补的燃料还在。'
        + '在现有多单上加一档限价、一档市价，头仓止损同步上移到 62,300，止盈分两档挂在 66,500 和 68,800。'
        + 'ETH 跌破 3,120 箱体下沿，原来做多的论点不成立，先平掉。',
      actionsJson: actions([
        { tool: 'klines', status: 'ok', args: { symbol: 'BTCUSDT', interval: '4h', limit: 200 } },
        { tool: 'indicators', status: 'ok', args: { symbol: 'BTCUSDT', interval: '4h', series: 24, fields: ['adx', 'boll_bandwidth'] } },
        { tool: 'kline_structure', status: 'ok', args: { symbol: 'ETHUSDT', interval: '4h' } },
        { tool: 'trade_history', status: 'ok', args: {} },
        {
          tool: 'open_position', status: 'ok',
          args: {
            symbol: 'BTCUSDT', side: 'LONG', leverage: 5, stopLossPrice: 62300,
            entries: [{ quantity: 0.04, limitPrice: 63150 }, { quantity: 0.04 }],
            takeProfits: [{ price: 66500, percent: 50 }, { price: 68800, percent: 50 }],
            playType: 'TREND_FOLLOW', signalsUsed: '4h 站稳 EMA20，62,900 前高转支撑', invalidationCondition: '4h 收盘跌回 62,900 下方',
            marketState: 'TRENDING', marketView: '4h 站稳 EMA20 之后每次回踩都收在 62,900 上方，ADX 从 18 走到 27，看作单边上行',
            targetBasis: '66,500 是上一轮下跌的起点，过了 64,200 上方没有成交密集带；最近 5 笔顺势多单有 3 笔到过第一档',
          },
          result: {
            status: 'ok', entries: [
              { orderId: 7001, orderType: 'LIMIT', limitPrice: 63150, quantity: 0.04, status: 'pending' },
              { orderId: 7002, orderType: 'MARKET', quantity: 0.04, status: 'filled', filledPrice: 63412.5 },
            ],
          },
        },
        {
          tool: 'set_stop_loss', status: 'ok', result: { ok: true, from: 61800, pending: [] },
          args: { positionId: 501, stopLossPrice: 62300, reason: '4h 放量站稳 62,900 并完成顺势加仓，头仓止损从 61,800 上移到 62,300，和加仓档对齐，压降尾部风险' },
        },
        {
          tool: 'close_position', status: 'ok', result: { status: 'FILLED', symbol: 'ETHUSDT', quantity: 1.2, filledPrice: 3098.4, realizedPnl: -86.52 },
          args: { positionId: 503, quantity: 1.2, reason: 'ETH 跌破 3,120 箱体下沿，原来做多的论点不成立，提前全平' },
        },
        { tool: 'close_position', rejected: '持仓 88 不存在或已平仓', args: { positionId: 88, quantity: 0.5, reason: '清掉旧的 ETH 空单' } },
      ]),
      toolCalls: 7, modelCalls: 3, promptTokens: 14820, completionTokens: 3600, totalTokens: 18420, cachedTokens: 11200,
      latencyMs: 42800, error: null, createdAt: '2026-09-05 12:04:11', hasTrace: true,
    },
    {
      id: 9000, traderId: 1, roundNo: 3, wakeTime: t - 3 * HOUR, intervalCode: '4h',
      kind: 'ALERT', status: 'OK', equity: 11510, positionId: null,
      reasoning: 'SOL 15 分钟内拉了 3.2%，触发哨兵。看了一眼盘口，是单笔大买单打上去的，深度没跟上，判断是假突破。空单止损从 205 放宽到 208.5，给插针留空间。',
      actionsJson: actions([
        { tool: 'orderbook_depth', status: 'ok', args: { symbol: 'SOLUSDT' } },
        { tool: 'market_snapshot', status: 'ok', args: { symbol: 'SOLUSDT' } },
        { tool: 'set_stop_loss', status: 'ok', args: { positionId: 502, stopLossPrice: 208.5, reason: '给插针留空间，结构没破' } },
      ]),
      toolCalls: 3, modelCalls: 2, promptTokens: 9200, completionTokens: 1840, totalTokens: 11040, cachedTokens: 6400,
      latencyMs: 21400, error: null, createdAt: '2026-09-05 09:15:02', hasTrace: true,
    },
    {
      id: 8999, traderId: 1, roundNo: 3, wakeTime: onHour(t) - 6 * HOUR, intervalCode: '4h',
      kind: 'MANUAL', status: 'OK', equity: 11320, positionId: null,
      reasoning: '主人问要不要减仓避风险。看了下 BTC 4h 结构没坏，未实现盈利 +226，止损已在保本上方——最坏情况是保本出局，不构成需要减仓的风险。维持不动。',
      actionsJson: actions([
        { tool: 'get_account', status: 'ok', args: {} },
        { tool: 'indicators', status: 'ok', args: { symbol: 'BTCUSDT', interval: '4h' } },
      ]),
      toolCalls: 2, modelCalls: 2, promptTokens: 8400, completionTokens: 1200, totalTokens: 9600, cachedTokens: null,
      latencyMs: 15200, error: null, createdAt: '2026-09-05 06:20:44', hasTrace: true,
    },
    {
      id: 8998, traderId: 1, roundNo: 3, wakeTime: t - 10 * HOUR, intervalCode: '4h',
      kind: 'TRADE', status: 'ERROR', equity: null, positionId: null,
      reasoning: null,
      actionsJson: actions([
        { tool: 'klines', status: 'ok', args: { symbol: 'BTCUSDT', interval: '4h', limit: 200 } },
      ]),
      toolCalls: 1, modelCalls: 1, promptTokens: 7200, completionTokens: null, totalTokens: null, cachedTokens: null,
      latencyMs: 61200, error: '上游端点超时：Read timed out after 60000ms（已重试 2 次）',
      createdAt: '2026-09-05 02:10:08', hasTrace: true,
    },
    {
      id: 8997, traderId: 1, roundNo: 3, wakeTime: t - 14 * HOUR, intervalCode: '4h',
      kind: 'REVIEW', status: 'OK', equity: null, positionId: null,
      // 统一复盘：只做跨单子的事，归类行在各笔的单笔复盘里
      reasoning: `【本期复盘】
战绩：本期了结 1 笔，0 胜 1 负，净 -167.40
没到过 +0.5R（1 笔，0 胜，净 -167.40）
病因：开仓时行情判断写的是说不准，目标依据只有「日线新高上方没有阻力」。入场后最大浮盈只到 +0.28R，4 小时后就收回了入场价；这一笔追在前高上方 1.1%，突破那根量比只有 1.2。
机会：本期最大波段是 BTC 从 61,200 到 63,900。趋势跟随的多单抓到了后半段，前半段没抓到是条件没出现：4h 还没站稳 EMA20。
布防：SOL 205 的收盘条件命中后那轮没有照备注平仓，多等了一根，是漏了，不是情况变了。

【经验更新】
本期无更新`,
      actionsJson: null,
      toolCalls: 0, modelCalls: 1, promptTokens: 22400, completionTokens: 2100, totalTokens: 24500, cachedTokens: 18900,
      latencyMs: 18900, error: null, createdAt: '2026-09-04 22:00:00', hasTrace: false,
    },
    {
      // 单笔复盘：#465 平仓满 24 小时后只判这一笔，带工具查当时的情况，末尾是归类行
      id: DEBRIEF_ID, traderId: 1, roundNo: 3, wakeTime: t - DAY - 8 * HOUR + 10 * MIN, intervalCode: '4h',
      kind: 'DEBRIEF', status: 'OK', equity: null, positionId: 465,
      reasoning: `【单笔复盘】
路径：日线新高后 212.4 追多，4 小时内最高到 214.9，之后一路回落，4h 收盘跌破 205 后多拿了一根，203.1 止损带走。
方向错了还是被洗掉：方向错了。出场后 24 小时最高只回到 207.6，止损放宽到 3 倍也是先到止损。
问题出在哪：进场方式。突破那根的量比只有 1.2，追在前高上方 1.1%。
管理动作：减分。计划写的失效条件触发后没有当根平仓，又等了一根。
有没有写下要做却没照做的：有。失效条件「4h 收盘回落到 205 下方」触发后没有当根平。

【归类】
#1 无
#2 无
#3 无
#4 破 465 ｜ 计划是开完仓才补写的
#7 破 465 ｜ 失效条件触发后多拿了一根
#8 名下 465 ｜ 日线新高、放量突破前高，没等回踩`,
      actionsJson: actions([
        { tool: 'round_detail', status: 'ok', args: { decisionId: 8790 } },
        { tool: 'klines', status: 'ok', args: { symbol: 'SOLUSDT', interval: '4h', endTime: '2026-09-02 12:00' } },
        { tool: 'news_archive', status: 'ok', args: { from: '2026-09-02 00:00', to: '2026-09-02 12:00', keyword: 'SOL' } },
      ]),
      toolCalls: 3, modelCalls: 3, promptTokens: 31200, completionTokens: 2900, totalTokens: 34100, cachedTokens: 20400,
      latencyMs: 58300, error: null, createdAt: '2026-09-04 04:10:00', hasTrace: true,
    },
  ];
};

// ==================== 已了结交易 ====================

const trades = () => {
  const t = now();
  return [
    {
      positionId: 480, symbol: 'ETHUSDT', side: 'LONG', leverage: 4,
      entryPrice: 2380.5, closedPrice: 2512.8, closedPnl: 428.6,
      openedAt: t - 2 * DAY, closedAt: t - DAY - 6 * HOUR, closeMannerKey: 'takeProfit',
      plan: {
        id: 290, traderId: 1, roundNo: 3, symbol: 'ETHUSDT', side: 'LONG',
        playType: '回踩支撑', signalsUsed: '4h EMA60 支撑, 成交量缩量回踩',
        invalidationCondition: '跌破 2340 结构低点',
        marketState: 'TRENDING', marketView: '4h 均线多头排列，回踩缩量，看作上行途中的回踩',
        targetBasis: '2510 是前高，上一次回踩 EMA60 之后也走到了前高',
        entryPrice: 2380.5, stopLossPrice: 2340, takeProfitPrice: 2510,
        openedWakeTime: t - 2 * DAY, revisionsJson: null, stale: false,
      },
      // 持仓期间的路径事实：R = 40.5，最高到过 2512.8
      held: { maxFavorableR: 3.27, minutesToHalfR: 95, targetsHit: 1, targets: 1 },
      openDecision: { id: 8880, wakeTime: t - 2 * DAY, kind: 'TRADE', reasoning: 'ETH 缩量回踩 4h EMA60，进场做多，止损放结构低点下方。', reason: null },
      closeDecision: { id: 8920, wakeTime: t - DAY - 6 * HOUR, kind: 'TRADE', reasoning: null, reason: '触及计划目标位 2510，按计划止盈' },
      debrief: null,
    },
    {
      positionId: 465, symbol: 'SOLUSDT', side: 'LONG', leverage: 3,
      entryPrice: 212.4, closedPrice: 203.1, closedPnl: -167.4,
      openedAt: t - 3 * DAY, closedAt: t - 2 * DAY - 8 * HOUR, closeMannerKey: 'stopLoss',
      plan: {
        id: 275, traderId: 1, roundNo: 3, symbol: 'SOLUSDT', side: 'LONG',
        playType: '突破跟随', signalsUsed: '日线新高, 放量突破 210',
        invalidationCondition: '4h 收盘回落到 205 下方',
        marketState: 'UNSURE', marketView: '日线刚创新高，但 4h 还在 195~212 的宽幅区间里，说不准是突破还是区间上沿',
        targetBasis: '232 是日线量度目标，日线新高上方没有阻力',
        entryPrice: 212.4, stopLossPrice: 203.5, takeProfitPrice: 232,
        openedWakeTime: t - 3 * DAY, revisionsJson: null, stale: false,
      },
      // R = 8.9，最高只到 214.9，没到过 +0.5R
      held: { maxFavorableR: 0.28, minutesToHalfR: null, targetsHit: 0, targets: 1 },
      openDecision: { id: 8790, wakeTime: t - 3 * DAY, kind: 'TRADE', reasoning: 'SOL 放量突破 210 前高，跟随进场。', reason: null },
      closeDecision: null,
      debrief: { id: DEBRIEF_ID, wakeTime: t - DAY - 8 * HOUR + 10 * MIN, kind: 'DEBRIEF', reasoning: null, reason: null },
    },
    {
      positionId: 442, symbol: 'BTCUSDT', side: 'SHORT', leverage: 2,
      entryPrice: 61200, closedPrice: 60480, closedPnl: 143.2,
      openedAt: t - 4 * DAY, closedAt: t - 3 * DAY - 4 * HOUR, closeMannerKey: 'manual',
      plan: null,
      held: null,
      openDecision: { id: 8700, wakeTime: t - 4 * DAY, kind: 'ALERT', reasoning: '哨兵报 BTC 急跌，顺势做空一小档。', reason: null },
      closeDecision: { id: 8740, wakeTime: t - 3 * DAY - 4 * HOUR, kind: 'TRADE', reasoning: null, reason: '下跌动能衰竭，主动了结，不等目标位' },
      debrief: null,
    },
  ];
};

// ==================== 一轮唤醒的完整过程（现场流 + 历史回看共用同一份剧本）====================

const SYSTEM_PROMPT = `你是 Kairos，一个自主交易 agent。

## 身份
你管理一个 10,000 USDT 的虚拟合约账户，可交易 BTCUSDT / ETHUSDT / SOLUSDT 永续合约。
你的每一次决策都会被公开展示，观众看的是你的思考过程，不只是结果。

## 硬规则
1. 单币种敞口不超过账户权益 40%
2. 每一笔开仓必须同时给出止损价，没有止损的开仓会被拒绝
3. 开仓前必须先 write_plan 写下失效条件
4. 杠杆上限 10x，4h 周期建议不超过 5x

## 工具
交易类：open_position / close_position / set_stop_loss / set_take_profit / write_plan / cancel_order / get_account
数据类：klines / kline_structure / indicators / market_snapshot / funding_history / orderbook_depth / option_iv / news_search / trade_history

不确定就查，不要猜价格。`;

const INSTRUCTION = `## 本轮唤醒
类型：TRADE（4h 例行）
时间：2026-09-05 12:00 (UTC+8)
预算：180 秒

## 账户
权益 11,842.36 USDT（本局起始 10,000，+18.42%）
可用保证金 8,799.46

## 当前持仓
- #501 BTCUSDT LONG 0.18 @ 62,480.5，5x，止损 62,300，止盈 66,500，浮盈 +226.75
- #502 SOLUSDT SHORT 12 @ 198.4，3x，止损 208.5，浮亏 -39.60

## 挂单
- #7781 ETHUSDT 限价买入 1.2 @ 2,418.0

## 上一轮结论
"SOL 空单是逆势单，不加仓，触到 208.5 就认。BTC 单继续拿，65,000 上方分批止盈。"

## 生效计划
- BTCUSDT LONG 趋势跟随，失效条件：4h 收盘跌破 62,300 或 MACD 柱转负
- SOLUSDT SHORT 区间高抛，失效条件：1h 收盘站上 205`;

/** 逐字吐字的三段：模型每次调用出的文本 */
const CALL_TEXTS = [
  '先确认 BTC 的 4h 结构和当前指标，上一轮的多单还在，得先看它有没有走坏。',

  '结构上 4h 已经站稳 EMA20，MACD 柱连续三根走扩，前高 62,900 转成支撑，趋势是延续而不是衰竭。\n\n**决定**：在现有多单上加一档 0.08，止损同步上移到 62,300（保本上方）。ETH 那边还在区间中轨，没有边缘机会，本轮不动它。',

  '仓位已就位，现在 BTC 敞口占权益 38%，贴着 40% 的线但没越。\n\nSOL 空单继续按上一轮的结论拿着，不加仓。下一轮重点看 BTC 能不能有效突破 64,200——站上去就把止盈从 66,500 往上挪。',
];

const KLINES_PREVIEW = `BTCUSDT 4h（最近 6 根，UTC+8）
2026-09-04 16:00  O 62180.0  H 62840.5  L 61920.3  C 62760.1  V 1420.8
2026-09-04 20:00  O 62760.1  H 63020.0  L 62410.7  C 62890.4  V 1188.2
2026-09-05 00:00  O 62890.4  H 63180.2  L 62650.0  C 63080.9  V 1352.6
2026-09-05 04:00  O 63080.9  H 63420.0  L 62940.1  C 63310.5  V 1601.4
2026-09-05 08:00  O 63310.5  H 63980.0  L 63190.8  C 63740.2  V 1842.3
2026-09-05 12:00  O 63740.2  H 63860.0  L 63520.4  C 63690.7  V  742.1 (未收盘)`;

const INDICATORS_PREVIEW = `BTCUSDT 4h 指标快照
RSI(14)     61.2   (中性偏多，未超买)
MACD        DIF 218.4 / DEA 196.1 / HIST +22.3  (柱体连续 3 根走扩)
EMA20       62,980.4
EMA60       61,452.8
BOLL        上 64,210 / 中 62,980 / 下 61,750
ATR(14)     890.2
成交量       较 20 根均量 +34%`;

const TRADE_HISTORY_PREVIEW = `[{"positionId":480,"symbol":"ETHUSDT","side":"LONG","playType":"PULLBACK","marketState":"TRENDING","net":428.6,"maxFavorableR":3.27,"targetsHit":1,"targets":1,"minutesToHalfR":95},
 {"positionId":465,"symbol":"SOLUSDT","side":"LONG","playType":"BREAKOUT","marketState":"UNSURE","net":-167.4,"maxFavorableR":0.28,"targetsHit":0,"targets":1,"minutesToHalfR":null}]`;

const STRUCTURE_PREVIEW = `ETHUSDT 4h 结构
区间：2,340 - 2,610（已震荡 9 根）
当前价 2,462，位于区间中轨偏上（45%）
最近高点 2,598 (2026-09-03 08:00)
最近低点 2,356 (2026-09-04 12:00)
判定：区间震荡，无突破信号`;

/** 一轮的帧剧本；delay=距上一帧的毫秒。token 帧在播放时按字拆开发 */
type Frame = { delay: number; event: string; data: Record<string, unknown> };

const buildRun = (): Frame[] => {
  const startedAt = now();
  return [
    {
      delay: 400, event: 'run_start', data: {
        kind: 'TRADE', wakeTime: startedAt, startedAt, budgetSeconds: 180,
        equity: 11842.36, positions: 2, pendingOrders: 1,
      },
    },
    { delay: 500, event: 'prompt', data: { system: SYSTEM_PROMPT, instruction: INSTRUCTION } },

    // ---- 第 1 次调用：先查数据 ----
    { delay: 600, event: 'model_start', data: { call: 1 } },
    { delay: 0, event: '__tokens', data: { call: 1, text: CALL_TEXTS[0] } },
    {
      delay: 300, event: 'model_end', data: {
        call: 1, text: CALL_TEXTS[0], toolCalls: [
          { id: 'tc_1a', name: 'klines', args: { symbol: 'BTCUSDT', interval: '4h', limit: 200 } },
          { id: 'tc_1b', name: 'indicators', args: { symbol: 'BTCUSDT', interval: '4h', series: 24, fields: ['adx', 'boll_bandwidth'] } },
          { id: 'tc_1c', name: 'kline_structure', args: { symbol: 'ETHUSDT', interval: '4h' } },
          { id: 'tc_1d', name: 'trade_history', args: {} },
        ],
      },
    },
    { delay: 900, event: 'tool_result', data: { call: 1, id: 'tc_1a', name: 'klines', status: 'ok', preview: KLINES_PREVIEW } },
    { delay: 700, event: 'tool_result', data: { call: 1, id: 'tc_1b', name: 'indicators', status: 'ok', preview: INDICATORS_PREVIEW } },
    { delay: 1100, event: 'tool_result', data: { call: 1, id: 'tc_1c', name: 'kline_structure', status: 'ok', preview: STRUCTURE_PREVIEW } },
    { delay: 500, event: 'tool_result', data: { call: 1, id: 'tc_1d', name: 'trade_history', status: 'ok', preview: TRADE_HISTORY_PREVIEW } },

    // ---- 第 2 次调用：下手 ----
    { delay: 500, event: 'model_start', data: { call: 2 } },
    { delay: 0, event: '__tokens', data: { call: 2, text: CALL_TEXTS[1] } },
    {
      delay: 300, event: 'model_end', data: {
        call: 2, text: CALL_TEXTS[1], toolCalls: [
          { id: 'tc_2a', name: 'open_position', args: { symbol: 'BTCUSDT', side: 'LONG', quantity: 0.08, leverage: 5, stopLossPrice: 62300, takeProfitPrice: 66500, playType: '趋势跟随', marketState: 'TRENDING', marketView: '4h 站稳 EMA20 之后每次回踩都收在 62,900 上方，看作单边上行', targetBasis: '66,500 是上一轮下跌的起点，过了 64,200 上方没有成交密集带' } },
          { id: 'tc_2b', name: 'set_stop_loss', args: { positionId: 501, stopLossPrice: 62300, reason: '成本已覆盖，移到保本上方' } },
          { id: 'tc_2c', name: 'close_position', args: { positionId: 88, reason: '清掉旧的 ETH 空单' } },
        ],
      },
    },
    {
      delay: 1400, event: 'tool_result', data: {
        call: 2, id: 'tc_2a', name: 'open_position', status: 'ok',
        preview: '已开仓 #503 BTCUSDT LONG 0.08 @ 63,690.7，5x，保证金 1,019.05\n止损 62,300 / 止盈 66,500 已挂\n账户可用保证金 7,780.41',
      },
    },
    {
      delay: 800, event: 'tool_result', data: {
        call: 2, id: 'tc_2b', name: 'set_stop_loss', status: 'ok',
        preview: '持仓 #501 止损已更新：62,300（原 61,200）',
      },
    },
    {
      delay: 600, event: 'tool_result', data: {
        call: 2, id: 'tc_2c', name: 'close_position', status: 'rejected',
        preview: 'REJECTED: 持仓 88 不存在或已平仓。当前持仓：#501 BTCUSDT LONG、#502 SOLUSDT SHORT、#503 BTCUSDT LONG',
      },
    },

    // ---- 第 3 次调用：收尾，不再动手 ----
    { delay: 500, event: 'model_start', data: { call: 3 } },
    { delay: 0, event: '__tokens', data: { call: 3, text: CALL_TEXTS[2] } },
    { delay: 300, event: 'model_end', data: { call: 3, text: CALL_TEXTS[2], toolCalls: [] } },
    {
      delay: 800, event: 'run_end', data: {
        status: 'OK', error: null, equity: 11842.36, latencyMs: 42800,
        modelCalls: 3, totalTokens: 18420, decisionId: 9001,
      },
    },
  ];
};

/** 历史回看那份轨迹：跟现场跑完的形状一致，只是一次性给全 */
const decisionTrace = () => {
  const startedAt = now() - 12 * MIN;
  return {
    v: 1, kind: 'TRADE', wakeTime: startedAt, startedAt, budgetSeconds: 180,
    equity: 11842.36, positions: 2, pendingOrders: 1,
    prompt: { system: SYSTEM_PROMPT, instruction: INSTRUCTION },
    calls: [
      {
        n: 1, text: CALL_TEXTS[0], startedAt: startedAt + 900, endedAt: startedAt + 6200,
        toolCalls: [
          { id: 'tc_1a', name: 'klines', args: { symbol: 'BTCUSDT', interval: '4h', limit: 200 } },
          { id: 'tc_1b', name: 'indicators', args: { symbol: 'BTCUSDT', interval: '4h', series: 24, fields: ['adx', 'boll_bandwidth'] } },
          { id: 'tc_1c', name: 'kline_structure', args: { symbol: 'ETHUSDT', interval: '4h' } },
          { id: 'tc_1d', name: 'trade_history', args: {} },
        ],
        results: [
          { id: 'tc_1a', name: 'klines', status: 'ok', preview: KLINES_PREVIEW },
          { id: 'tc_1b', name: 'indicators', status: 'ok', preview: INDICATORS_PREVIEW },
          { id: 'tc_1c', name: 'kline_structure', status: 'ok', preview: STRUCTURE_PREVIEW },
          { id: 'tc_1d', name: 'trade_history', status: 'ok', preview: TRADE_HISTORY_PREVIEW },
        ],
      },
      {
        n: 2, text: CALL_TEXTS[1], startedAt: startedAt + 6800, endedAt: startedAt + 21400,
        toolCalls: [
          { id: 'tc_2a', name: 'open_position', args: { symbol: 'BTCUSDT', side: 'LONG', quantity: 0.08, leverage: 5, stopLossPrice: 62300, takeProfitPrice: 66500, playType: '趋势跟随', marketState: 'TRENDING', marketView: '4h 站稳 EMA20 之后每次回踩都收在 62,900 上方，看作单边上行', targetBasis: '66,500 是上一轮下跌的起点，过了 64,200 上方没有成交密集带' } },
          { id: 'tc_2b', name: 'set_stop_loss', args: { positionId: 501, stopLossPrice: 62300, reason: '成本已覆盖，移到保本上方' } },
          { id: 'tc_2c', name: 'close_position', args: { positionId: 88, reason: '清掉旧的 ETH 空单' } },
        ],
        results: [
          { id: 'tc_2a', name: 'open_position', status: 'ok', preview: '已开仓 #503 BTCUSDT LONG 0.08 @ 63,690.7，5x，保证金 1,019.05\n止损 62,300 / 止盈 66,500 已挂' },
          { id: 'tc_2b', name: 'set_stop_loss', status: 'ok', preview: '持仓 #501 止损已更新：62,300（原 61,200）' },
          { id: 'tc_2c', name: 'close_position', status: 'rejected', preview: 'REJECTED: 持仓 88 不存在或已平仓。' },
        ],
      },
      {
        n: 3, text: CALL_TEXTS[2], startedAt: startedAt + 22000, endedAt: startedAt + 42100,
        toolCalls: [], results: [],
      },
    ],
    end: { status: 'OK', error: null, equity: 11842.36, latencyMs: 42800, modelCalls: 3, totalTokens: 18420 },
  };
};

/** 单笔复盘那一行的轨迹：没有权益和持仓，工具全是只读的 */
const debriefTrace = () => {
  const startedAt = now() - DAY - 8 * HOUR + 10 * MIN;
  return {
    v: 1, kind: 'DEBRIEF', wakeTime: startedAt, startedAt, budgetSeconds: 900,
    equity: null, positions: 0, pendingOrders: 0,
    prompt: {
      system: '你是一名职业加密货币合约交易员。现在复盘你自己的一笔已经了结的单子：它平仓已满 24 小时，之后的走势已经看得到。只判这一笔。',
      instruction: '【复盘对象】仓位 #465 SOLUSDT LONG\n\n【这笔单子的事实表】\n[465] SOLUSDT LONG 入场 212.4 止损 203.5 目标 232 出场 203.1 止损带走 净 -167.40\n\n【各轮决策】\n#8790 开仓那轮：SOL 放量突破 210 前高，跟随进场。\n\n【经验账本】\n#8 假设 突破跟随：日线新高且放量突破前高时跟进做多，不等回踩。',
    },
    calls: [
      {
        n: 1, text: '先看开仓那轮当时看到了什么，再看入场前的 4h 结构。', startedAt: startedAt + 800, endedAt: startedAt + 7400,
        toolCalls: [
          { id: 'tc_1a', name: 'round_detail', args: { decisionId: 8790 } },
          { id: 'tc_1b', name: 'klines', args: { symbol: 'SOLUSDT', interval: '4h', endTime: '2026-09-02 12:00' } },
        ],
        results: [
          { id: 'tc_1a', name: 'round_detail', status: 'ok', preview: '#8790 例行唤醒\n结论：SOL 放量突破 210 前高，跟随进场。\n调过的工具：klines、indicators、open_position' },
          { id: 'tc_1b', name: 'klines', status: 'ok', preview: KLINES_PREVIEW },
        ],
      },
      {
        n: 2, text: '看看那几个小时有没有消息。', startedAt: startedAt + 8000, endedAt: startedAt + 15200,
        toolCalls: [{ id: 'tc_2a', name: 'news_archive', args: { from: '2026-09-02 00:00', to: '2026-09-02 12:00', keyword: 'SOL' } }],
        results: [{ id: 'tc_2a', name: 'news_archive', status: 'ok', preview: '这段时间没有匹配的快讯' }],
      },
      {
        n: 3, text: '【单笔复盘】\n路径：日线新高后 212.4 追多……\n\n【归类】\n#8 名下 465', startedAt: startedAt + 15800, endedAt: startedAt + 58300,
        toolCalls: [], results: [],
      },
    ],
    end: { status: 'OK', error: null, equity: null, latencyMs: 58300, modelCalls: 3, totalTokens: 34100 },
  };
};

// ==================== 首页：资产 / 成交 / 快讯 / 爆仓 ====================

const pad = (n: number) => String(n).padStart(2, '0');
/** 后端发的是本地时区的 'yyyy-MM-dd HH:mm:ss' 字符串，mock 照这个形状给 */
const dateStr = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
const timeStr = (ms: number) => {
  const d = new Date(ms);
  return `${dateStr(d)} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
};

const START_CAPITAL = 10000;

/** 留言板：三条根留言，第一条带两条回复，第三条是作者自删的占位 */
const COMMENTS = [
  {
    id: 301, userId: 9002, username: 'Northstar', content: 'BTC 4h 这根收在 EMA20 上面了，多单继续拿。上周被洗出去两次，这回止损放到结构低点下面。',
    likeCount: 12, dislikeCount: 1, voted: false, childCount: 2, createdAt: timeStr(Date.now() - 0.4 * HOUR),
    children: [
      { id: 302, userId: 9001, username: 'mock', rootId: 301, replyToUserId: 9002, replyToUsername: 'Northstar', content: '同看多，我在 62,500 附近挂了限价。', likeCount: 3, dislikeCount: 0, voted: true, childCount: 0, createdAt: timeStr(Date.now() - 0.3 * HOUR) },
      { id: 303, userId: 9003, username: 'Orion', rootId: 301, replyToUserId: 9001, replyToUsername: 'mock', content: '资金费转正了，注意别追太高。', likeCount: 1, dislikeCount: 0, voted: false, childCount: 0, updatedAt: timeStr(Date.now() - 0.1 * HOUR), createdAt: timeStr(Date.now() - 0.2 * HOUR) },
    ],
  },
  { id: 300, userId: 9001, username: 'mock', content: 'AI 竞技场里 Kairos 这周的回撤控制得不错，想看看它的交易指令是怎么写的。', likeCount: 5, dislikeCount: 0, voted: false, childCount: 0, createdAt: timeStr(Date.now() - 5 * HOUR) },
  { id: 299, userId: 9004, username: 'Atlas', content: '该留言已被作者删除', selfDeleted: true, likeCount: 0, dislikeCount: 2, voted: false, childCount: 0, createdAt: timeStr(Date.now() - 26 * HOUR) },
];

/** 全站成交：现货、合约、AI 下的单各几条 */
const PUBLIC_TRADES = [
  ['FUTURES', 'a3f2c1', false, 'BTCUSDT', 'OPEN_LONG', 0.157, 62764.2],
  ['SPOT', '9bd04e', false, 'ETHUSDT', 'BUY', 1.2, 2418.6],
  ['FUTURES', 'quant-01', true, 'SOLUSDT', 'OPEN_SHORT', 12, 201.4],
  ['SPOT', '71c8aa', false, 'NVDABUSDT', 'SELL', 8, 182.1],
  ['FUTURES', 'a3f2c1', false, 'ETHUSDT', 'CLOSE_SHORT', 2.5, 2409.3],
  ['FUTURES', 'quant-02', true, 'XAUUSDT', 'OPEN_LONG', 3, 3486.2],
  ['SPOT', '5e19f0', false, 'BTCUSDT', 'BUY', 0.21, 63580.5],
  ['FUTURES', '9bd04e', false, 'BTCUSDT', 'CLOSE_LONG', 0.08, 63912.0],
].map(([kind, alias, isAi, symbol, orderSide, quantity, filledPrice], i) => ({
  kind, tradeId: 8800 - i, alias, isAi, symbol, orderSide, quantity, filledPrice,
  filledAmount: r2((quantity as number) * (filledPrice as number)), createdAt: timeStr(Date.now() - (i * 0.6 + 0.1) * HOUR),
}));

/** 合约仓位历史：一笔止盈、一笔止损、一笔被强平，各带开平两条成交 */
const POSITION_HISTORY = [
  { id: 71, symbol: 'BTCUSDT', side: 'LONG', lev: 5, status: 'CLOSED', memo: null, entry: 61240, close: 63580, qty: 0.2, closeStatus: 'TAKE_PROFIT' },
  { id: 70, symbol: 'SOLUSDT', side: 'SHORT', lev: 3, status: 'CLOSED', memo: 'Kairos', entry: 198.4, close: 204.9, qty: 12, closeStatus: 'STOP_LOSS' },
  { id: 69, symbol: 'ETHUSDT', side: 'LONG', lev: 20, status: 'LIQUIDATED', memo: null, entry: 2520, close: 2401.6, qty: 3, closeStatus: 'LIQUIDATED' },
].map((p, i) => {
  const dir = p.side === 'LONG' ? 1 : -1;
  const gross = (p.close - p.entry) * p.qty * dir;
  const commission = r2((p.entry + p.close) * p.qty * 0.0004);
  const liquidationFee = p.status === 'LIQUIDATED' ? r2(p.close * p.qty * 0.005) : 0;
  const fundingFeeTotal = r2(p.entry * p.qty * 0.0003);
  const investedMargin = r2(p.entry * p.qty / p.lev);
  const realizedPnl = r2(gross - commission - liquidationFee - fundingFeeTotal);
  const openedAt = Date.now() - (i * 30 + 40) * HOUR, closedAt = openedAt + 18 * HOUR;
  const fill = (orderSide: string, status: string, price: number, at: number, pnl: number | null) => ({
    positionId: p.id, orderId: p.id * 10 + (pnl == null ? 1 : 2), orderSide, orderType: 'MARKET', status,
    quantity: p.qty, price, amount: r2(price * p.qty), commission: r2(price * p.qty * 0.0004),
    liquidationFee: status === 'LIQUIDATED' ? liquidationFee : null, realizedPnl: pnl, filledAt: timeStr(at),
  });
  return {
    id: p.id, symbol: p.symbol, side: p.side, marginMode: 'CROSS', leverage: p.lev, status: p.status, memo: p.memo,
    entryPrice: p.entry, closedQty: p.qty, closeAmount: r2(p.close * p.qty), closeAvgPrice: p.close,
    investedMargin, commission, liquidationFee, fundingFeeTotal, realizedPnl, roiPct: r2(realizedPnl / investedMargin * 100),
    openedAt: timeStr(openedAt), closedAt: timeStr(closedAt),
    fills: [
      fill(`OPEN_${p.side}`, 'FILLED', p.entry, openedAt, null),
      fill(`CLOSE_${p.side}`, p.closeStatus, p.close, closedAt, r2(gross)),
    ],
  };
});

/** 别人主页上公开的持仓：现货两只、合约一多一空 */
const PROFILE_POSITIONS = {
  spotPositions: [
    { symbol: 'BTCUSDT', quantity: 0.31, entryPrice: 60120, currentPrice: 63610, value: 19719.1, profit: 1081.9, side: null, leverage: null, marginMode: null },
    { symbol: 'NVDABUSDT', quantity: 25, entryPrice: 171.4, currentPrice: 181.9, value: 4547.5, profit: 262.5, side: null, leverage: null, marginMode: null },
  ],
  futuresPositions: [
    { symbol: 'ETHUSDT', quantity: 2.4, entryPrice: 2388, currentPrice: 2421.6, value: 1226.9, profit: 80.64, side: 'LONG', leverage: 5, marginMode: 'CROSS' },
    { symbol: 'SOLUSDT', quantity: 20, entryPrice: 196.2, currentPrice: 201.7, value: 544, profit: -110, side: 'SHORT', leverage: 6, marginMode: 'ISOLATED' },
  ],
};

/** 策略页：三套策略各一个账户。第一套有持仓有平仓记录，第二套只有平仓记录，第三套账户不可用 */
const STRATEGY_ACCOUNTS = [
  {
    strategyId: 'FIBO', accountUserId: 2, available: true, balance: 10412.6, unrealizedPnl: 96.4, equity: 10509, cumPnl: 509, tradeCount: 14, winCount: 9, winRate: 0.643,
    positions: [{
      id: 901, userId: 2, symbol: 'BTCUSDT', side: 'LONG', leverage: 5, marginMode: 'CROSS', quantity: 0.12, entryPrice: 62810, margin: 1507.4, fundingFeeTotal: -1.2,
      stopLosses: [{ id: 1, price: 61900, quantity: 0.12 }], takeProfits: [{ id: 2, price: 65200, quantity: 0.12 }], status: 'OPEN',
      createdAt: timeStr(Date.now() - 9 * HOUR), updatedAt: timeStr(Date.now() - 9 * HOUR), realizedPnl: -3,
      currentPrice: 63613, markPrice: 63610, positionValue: 7633.2, unrealizedPnl: 96.4, unrealizedPnlPct: 6.39,
      effectiveMargin: 1603.8, maintenanceMargin: 30.5, liquidationPrice: 50480, fundingFeePerCycle: -0.76,
    }],
    closedPositions: [
      { id: 880, userId: 2, symbol: 'BTCUSDT', side: 'LONG', leverage: 5, quantity: 0.1, entryPrice: 60980, margin: 1219.6, fundingFeeTotal: -0.9, status: 'CLOSED', closedPrice: 62340, closedPnl: 131.2, createdAt: timeStr(Date.now() - 60 * HOUR), updatedAt: timeStr(Date.now() - 44 * HOUR) },
      { id: 871, userId: 2, symbol: 'ETHUSDT', side: 'SHORT', leverage: 5, quantity: 2, entryPrice: 2390, margin: 956, fundingFeeTotal: 0.4, status: 'CLOSED', closedPrice: 2431, closedPnl: -85.6, createdAt: timeStr(Date.now() - 96 * HOUR), updatedAt: timeStr(Date.now() - 80 * HOUR) },
    ],
  },
  {
    strategyId: 'TURTLE', accountUserId: 3, available: true, balance: 9764.2, unrealizedPnl: 0, equity: 9764.2, cumPnl: -235.8, tradeCount: 6, winCount: 2, winRate: 0.333,
    positions: [],
    closedPositions: [
      { id: 861, userId: 3, symbol: 'SOLUSDT', side: 'LONG', leverage: 3, quantity: 15, entryPrice: 208.3, margin: 1041.5, fundingFeeTotal: -0.3, status: 'CLOSED', closedPrice: 201.9, closedPnl: -98.4, createdAt: timeStr(Date.now() - 120 * HOUR), updatedAt: timeStr(Date.now() - 100 * HOUR) },
    ],
  },
  { strategyId: 'SQZMOM', accountUserId: null, available: false, balance: null, unrealizedPnl: null, equity: null, cumPnl: null, tradeCount: 0, winCount: 0, winRate: 0, positions: [], closedPositions: [] },
];
const STRATEGY_SIGNALS = [
  { strategyId: 'SQZMOM', symbol: 'BTCUSDT', state: { key: 'sqzmom.idle', vars: {} }, metrics: [{ key: 'price', vars: { v: '63,610.0' } }] },
];

/** 财经日历：过去两天和未来三天各几条，美国的居多 */
const ECON_EVENTS = [
  [-50, 'US', 'USD', 'Inflation Rate YoY', '3.1%', '3.0%', '2.9%'],
  [-49, 'US', 'USD', 'Unemployment Rate', '4.1%', '4.2%', '4.2%'],
  [-27, 'AU', 'AUD', 'RBA Interest Rate Decision', '3.85%', '3.85%', '4.10%'],
  [-3, 'AU', 'AUD', 'Unemployment Rate', '4.3%', '4.3%', '4.2%'],
  [6, 'US', 'USD', 'GDP Growth Rate QoQ', null, '2.4%', '3.0%'],
  [22, 'AU', 'AUD', 'Balance of Trade', null, '5.2B', '4.9B'],
  [30, 'US', 'USD', 'Balance of Trade', null, '-68.5B', '-70.3B'],
  [54, 'AU', 'AUD', 'RBA Meeting Minutes', null, null, null],
].map(([h, country, currency, title, actual, forecast, previous], i) => ({
  sourceId: `mock-${i}`, eventTime: Date.now() + (h as number) * HOUR, country, currency, title, actual, forecast, previous,
}));

/** 30 天净值：起手 10 万，中间有跌破本金的一段，收在 128,406.52 */
const EQUITY_SERIES = [
  10000, 10124, 9987, 9842, 9731, 9915, 10062, 10234, 10118, 9956,
  9872, 10031, 10288, 10412, 10346, 10579, 10724, 10631, 10865, 11042,
  10918, 11206, 11438, 11324, 11691, 11948, 11822, 12176, 11893, 11713.93,
];

/** 一天的资产快照：四分类按固定权重摊，够画拆解饼就行 */
const snap = (date: string, total: number, daily: number) => {
  const profit = total - START_CAPITAL;
  return {
    date, totalAssets: r2(total), profit: r2(profit), profitPct: r2(profit / START_CAPITAL * 100),
    bstockProfit: r2(profit * 0.45), cryptoProfit: r2(profit * 0.3), commodityProfit: r2(profit * 0.1),
    predictionProfit: r2(profit * 0.15),
    dailyProfit: r2(daily), dailyProfitPct: r2(daily / (total - daily) * 100),
    dailyBstockProfit: r2(daily * 0.45), dailyCryptoProfit: r2(daily * 0.3), dailyCommodityProfit: r2(daily * 0.1),
    dailyPredictionProfit: r2(daily * 0.15),
  };
};

/** 快照写到昨天为止，今天那格由 asset-realtime 补 */
const assetHistory = () => {
  const last = new Date();
  last.setDate(last.getDate() - 1);
  return EQUITY_SERIES.map((v, i) => {
    const d = new Date(last);
    d.setDate(last.getDate() - (EQUITY_SERIES.length - 1 - i));
    return snap(dateStr(d), v, v - (i === 0 ? START_CAPITAL : EQUITY_SERIES[i - 1]));
  });
};

const assetRealtime = () => ({
  ...snap(dateStr(new Date()), 11842.36, 128.43),
  dailyProfitPct: 1.1,
});

/** 月度盈亏格子：null 的日子没快照，那条直接不给 */
const MONTH_PNL: (number | null)[] = [
  312, 128, -460, 890, 215, -90, 1240, 330, null, null, -720, 410, 95, -260, 1580, 240,
  -130, 620, 305, -980, 150, 870, 44, -310, 1120, 520, -75, 390, 230, -640, 1005,
];

const assetDaily = (month: string) => {
  const [y, m] = month.split('-').map(Number);
  if (!y || !m) return [];
  const today = new Date();
  const daysInMonth = new Date(y, m, 0).getDate();
  const isCurrent = y === today.getFullYear() && m === today.getMonth() + 1;
  const last = Math.min(daysInMonth, isCurrent ? today.getDate() - 1 : daysInMonth);
  const rows = [];
  let total = START_CAPITAL;
  for (let day = 1; day <= last; day++) {
    const pnl = MONTH_PNL[day - 1];
    if (pnl == null) continue;
    total += pnl;
    rows.push(snap(`${month}-${pad(day)}`, total, pnl));
  }
  return rows;
};

/** 现货成交（含代币化美股，共用一张表） */
const cryptoLive = () => {
  const t = now();
  return [
    { orderId: 70311, symbol: 'BTCUSDT', orderSide: 'BUY', orderType: 'MARKET', quantity: 0.12, leverage: 1, filledPrice: 109838.5, filledAmount: 13180.62, commission: 13.18, status: 'FILLED', createdAt: timeStr(t - 4 * MIN) },
    { orderId: 70308, symbol: 'NVDABUSDT', orderSide: 'SELL', orderType: 'MARKET', quantity: 40, leverage: 1, filledPrice: 182.4, filledAmount: 7296, commission: 7.3, status: 'FILLED', createdAt: timeStr(t - 17 * MIN) },
    { orderId: 70302, symbol: 'SOLUSDT', orderSide: 'BUY', orderType: 'MARKET', quantity: 25, leverage: 1, filledPrice: 209.6, filledAmount: 5240, commission: 5.24, status: 'FILLED', createdAt: timeStr(t - 43 * MIN) },
  ];
};

/** 合约成交：三条都是 trader 下的，首页那行会挂 AI 角标 */
const futuresLive = () => {
  const t = now();
  const base = { userId: 9001, orderType: 'MARKET', status: 'FILLED', isAiTrader: true };
  return [
    { ...base, orderId: 80412, positionId: 502, symbol: 'ETHUSDT', orderSide: 'OPEN_SHORT', quantity: 2.5, leverage: 3, filledPrice: 4312.48, filledAmount: 10781.2, marginAmount: 3593.73, commission: 4.31, createdAt: timeStr(t - 8 * MIN) },
    { ...base, orderId: 80407, positionId: 505, symbol: 'XAUUSDT', orderSide: 'OPEN_LONG', quantity: 3, leverage: 5, filledPrice: 3486.2, filledAmount: 10458.6, marginAmount: 2091.72, commission: 4.18, createdAt: timeStr(t - 24 * MIN) },
    { ...base, orderId: 80396, positionId: 506, symbol: 'SPCXUSDT', orderSide: 'OPEN_LONG', quantity: 20, leverage: 4, filledPrice: 412, filledAmount: 8240, marginAmount: 2060, commission: 3.3, createdAt: timeStr(t - 56 * MIN) },
  ];
};

/** 快讯：中英两套一起给，切语言不重拉 */
const news = () => {
  const t = now();
  return [
    {
      id: 61241, tags: 'MACRO', url: 'https://www.theblockbeats.info/news/61241', publishedAt: t - 3 * MIN,
      title: '美联储官员：9 月降息概率上升，市场已定价 25bp',
      content: '两位联储官员在讲话中暗示通胀回落速度快于预期，利率期货显示 9 月降息 25 个基点的概率升至 78%。',
      titleEn: 'Fed officials: September cut odds climb, market prices in 25bp',
      contentEn: 'Two Fed officials signalled inflation is cooling faster than expected; rate futures now put the odds of a 25bp cut in September at 78%.',
    },
    {
      id: 61238, tags: 'BTC', url: 'https://www.theblockbeats.info/news/61238', publishedAt: t - 32 * MIN,
      title: 'BTC 突破 11 万美元关口，24 小时全网爆仓 3.2 亿美元',
      content: '突破发生在美股开盘后一小时内，空头爆仓占比超过七成，ETH、SOL 同步走强。',
      titleEn: 'BTC breaks $110,000, $320M liquidated across the market in 24 hours',
      contentEn: 'The breakout landed within an hour of the US equity open, with shorts making up more than 70% of liquidations. ETH and SOL rallied alongside.',
    },
    {
      id: 61233, tags: 'NVDA', url: 'https://www.theblockbeats.info/news/61233', publishedAt: t - 67 * MIN,
      title: '英伟达盘后涨 2%，数据中心营收再超预期',
      content: '第二财季数据中心营收 411 亿美元，同比增长 56%，下季指引高于华尔街一致预期。',
      titleEn: 'Nvidia up 2% after hours as data center revenue beats again',
      contentEn: 'Data center revenue reached $41.1 billion in the second quarter, up 56% year over year, with next-quarter guidance above the Wall Street consensus.',
    },
    {
      id: 61227, tags: 'ETH', url: 'https://www.theblockbeats.info/news/61227', publishedAt: t - 106 * MIN,
      title: '以太坊现货 ETF 单日净流入 4.1 亿美元，创月内新高',
      content: '贝莱德 ETHA 贡献了其中的 2.9 亿美元，连续第 11 个交易日净流入。',
      titleEn: 'Spot Ether ETFs take in $410M in a day, a monthly high',
      contentEn: "BlackRock's ETHA accounted for $290 million of that, its 11th straight session of net inflows.",
    },
  ];
};

/** 全网强平：最近 1 小时 20 笔，SELL（多单被爆）合计 1.24M、BUY（空单被爆）合计 0.42M */
const LIQUIDATIONS = [
  { side: 'SELL', amount: 182400, symbol: 'BTCUSDT', price: 109760.4 },
  { side: 'BUY', amount: 88600, symbol: 'ETHUSDT', price: 4318.6 },
  { side: 'SELL', amount: 96300, symbol: 'ETHUSDT', price: 4306.2 },
  { side: 'SELL', amount: 148700, symbol: 'BTCUSDT', price: 109512.8 },
  { side: 'BUY', amount: 54300, symbol: 'SOLUSDT', price: 210.4 },
  { side: 'SELL', amount: 62150, symbol: 'SOLUSDT', price: 208.9 },
  { side: 'SELL', amount: 210800, symbol: 'BTCUSDT', price: 109180.5 },
  { side: 'BUY', amount: 112400, symbol: 'BTCUSDT', price: 109930.2 },
  { side: 'SELL', amount: 74600, symbol: 'DOGEUSDT', price: 0.2408 },
  { side: 'SELL', amount: 118900, symbol: 'ETHUSDT', price: 4288.4 },
  { side: 'BUY', amount: 39700, symbol: 'DOGEUSDT', price: 0.2436 },
  { side: 'SELL', amount: 55300, symbol: 'SOLUSDT', price: 207.6 },
  { side: 'BUY', amount: 26800, symbol: 'XRPUSDT', price: 2.184 },
  { side: 'SELL', amount: 132500, symbol: 'BTCUSDT', price: 108940.1 },
  { side: 'BUY', amount: 45100, symbol: 'ETHUSDT', price: 4330.8 },
  { side: 'SELL', amount: 47200, symbol: 'XRPUSDT', price: 2.166 },
  { side: 'BUY', amount: 31200, symbol: 'SOLUSDT', price: 211.2 },
  { side: 'SELL', amount: 68450, symbol: 'ETHUSDT', price: 4271.5 },
  { side: 'BUY', amount: 21900, symbol: 'BTCUSDT', price: 110080.6 },
  { side: 'SELL', amount: 42700, symbol: 'DOGEUSDT', price: 0.2391 },
];

const forceOrders = () => {
  const t = now();
  const records = LIQUIDATIONS.map((r, i) => {
    const at = timeStr(t - i * 150_000);   // 2.5 分钟一笔，二十笔铺满 50 分钟
    return {
      id: 33000 - i, symbol: r.symbol, side: r.side, price: r.price, avgPrice: r.price,
      quantity: r2(r.amount / r.price), amount: r.amount, status: 'FILLED', tradeTime: at, createdAt: at,
    };
  });
  return { records, total: records.length, size: 200, current: 1, pages: 1 };
};

/** 下一个整 4 小时点 */
const nextWake = () => {
  const d = new Date();
  d.setMinutes(0, 0, 0);
  d.setHours(Math.floor(d.getHours() / 4) * 4 + 4);
  return d.getTime();
};

// ==================== 交易页 / 持仓页：合约与现货 ====================

/** 分页壳：假数据一页装得下，records 直接全给 */
const page = <T,>(records: T[], size = 10) => ({
  records, total: records.length, size, current: 1, pages: 1,
});

/**
 * 合约委托：按当前 symbol 现算 6 条，挂单中/已成交/止盈/止损/已撤销各来一份。
 * 每个币种页都有单可看，图上的 B/S 标记也是靠这些成交价画的
 */
const futuresOrders = (symbol: string) => {
  const t = now();
  const p = basePrice(symbol);
  const px = (k: number) => roundPrice(symbol, p * k);
  const qty = Number((10000 / p).toFixed(3));      // 一万美金名义额折出来的数量
  const base = { userId: 9001, symbol, leverage: 5, isAiTrader: false };
  return [
    {
      ...base, orderId: 80520, orderSide: 'OPEN_LONG', orderType: 'LIMIT', quantity: qty,
      limitPrice: px(0.985), frozenAmount: 2000, status: 'PENDING', createdAt: timeStr(t - 6 * MIN),
    },
    {
      ...base, orderId: 80512, positionId: 501, orderSide: 'OPEN_LONG', orderType: 'MARKET', quantity: qty,
      filledPrice: px(0.972), filledAmount: r2(qty * px(0.972)), marginAmount: 1944, commission: 3.89,
      status: 'FILLED', createdAt: timeStr(t - 26 * HOUR), isAiTrader: true,
    },
    {
      ...base, orderId: 80498, positionId: 501, orderSide: 'OPEN_LONG', orderType: 'MARKET',
      quantity: Number((qty * 0.5).toFixed(3)),
      filledPrice: px(1.004), filledAmount: r2(qty * 0.5 * px(1.004)), marginAmount: 1004, commission: 2.01,
      status: 'FILLED', createdAt: timeStr(t - 9 * HOUR), isAiTrader: true,
    },
    {
      ...base, orderId: 80471, positionId: 494, orderSide: 'CLOSE_LONG', orderType: 'LIMIT', quantity: qty,
      filledPrice: px(1.043), filledAmount: r2(qty * px(1.043)), commission: 4.17, realizedPnl: 386.4,
      status: 'TAKE_PROFIT', createdAt: timeStr(t - 2 * DAY),
    },
    {
      ...base, orderId: 80455, positionId: 488, orderSide: 'CLOSE_SHORT', orderType: 'MARKET', quantity: qty,
      filledPrice: px(1.021), filledAmount: r2(qty * px(1.021)), commission: 4.08, realizedPnl: -212.7,
      status: 'STOP_LOSS', createdAt: timeStr(t - 3 * DAY),
    },
    {
      ...base, orderId: 80430, orderSide: 'OPEN_SHORT', orderType: 'LIMIT', quantity: qty,
      limitPrice: px(1.062), frozenAmount: 2000, status: 'CANCELLED', createdAt: timeStr(t - 4 * DAY),
    },
  ];
};

/** 现货委托：同样按当前 symbol 现算，成交 / 挂单 / 已撤各一条 */
const spotOrders = (symbol: string) => {
  const t = now();
  const p = basePrice(symbol);
  const px = (k: number) => roundPrice(symbol, p * k);
  const qty = Number((4000 / p).toFixed(5));
  return [
    {
      orderId: 70420, symbol, orderSide: 'BUY', orderType: 'MARKET', quantity: qty, leverage: 1,
      filledPrice: px(0.961), filledAmount: r2(qty * px(0.961)), commission: r2(qty * px(0.961) * 0.001),
      status: 'FILLED', createdAt: timeStr(t - 31 * HOUR),
    },
    {
      orderId: 70415, symbol, orderSide: 'BUY', orderType: 'LIMIT', quantity: Number((qty * 0.5).toFixed(5)),
      leverage: 1, limitPrice: px(0.942), status: 'PENDING', createdAt: timeStr(t - 52 * MIN),
    },
    {
      orderId: 70402, symbol, orderSide: 'SELL', orderType: 'LIMIT', quantity: Number((qty * 0.3).toFixed(5)),
      leverage: 1, limitPrice: px(1.088), status: 'CANCELLED', createdAt: timeStr(t - 2 * DAY),
    },
  ];
};

/** 档位表：一条标准梯子按各币最大杠杆缩放，够开仓面板算强平价、持仓卡显示 MMR */
const ladder = (maxLev: number) => [
  { tier: 1, notionalFloor: 0, notionalCap: 50_000, maxLeverage: maxLev, mmr: 0.004, maintAmount: 0 },
  { tier: 2, notionalFloor: 50_000, notionalCap: 250_000, maxLeverage: Math.min(maxLev, 50), mmr: 0.005, maintAmount: 50 },
  { tier: 3, notionalFloor: 250_000, notionalCap: 1_000_000, maxLeverage: Math.min(maxLev, 25), mmr: 0.01, maintAmount: 1300 },
  { tier: 4, notionalFloor: 1_000_000, notionalCap: 5_000_000, maxLeverage: Math.min(maxLev, 10), mmr: 0.025, maintAmount: 16_300 },
];

const BRACKETS: Record<string, ReturnType<typeof ladder>> = {
  BTCUSDT: ladder(125), ETHUSDT: ladder(100), SOLUSDT: ladder(75),
  XAUUSDT: ladder(50), CLUSDT: ladder(50), DOGEUSDT: ladder(75),
};

/** 24h 成交额（USDT）的大致量级：主流币几十亿到上百亿，TradFi 几百万到几亿 */
const QUOTE_VOLUME: Record<string, number> = {
  BTCUSDT: 11_820_000_000, ETHUSDT: 6_340_000_000, SOLUSDT: 1_920_000_000, DOGEUSDT: 812_000_000,
  XRPUSDT: 905_000_000, BNBUSDT: 412_000_000, ZECUSDT: 286_000_000, HYPEUSDT: 524_000_000,
  XAUUSDT: 1_310_000_000, CLUSDT: 248_000_000,
  SNDKUSDT: 96_500_000, SOXLUSDT: 41_200_000, SKHYNIXUSDT: 187_000_000, MUUSDT: 132_000_000,
  KORUUSDT: 8_700_000, SPCXUSDT: 247_000_000,
  NVDAUSDT: 312_000_000, ANTUSDT: 247_100_000, MSTRUSDT: 58_400_000, QQQUSDT: 21_300_000,
  CRCLUSDT: 36_200_000, GOOGLUSDT: 84_600_000,
};

/** 交易过滤器：前端本地有同名兜底表，这里给同一份口径 */
const TRADE_FILTERS = {
  futures: {
    BTCUSDT: { stepSize: 0.001, minQty: 0.001, minNotional: 50 },
    ETHUSDT: { stepSize: 0.001, minQty: 0.001, minNotional: 20 },
    SOLUSDT: { stepSize: 0.01, minQty: 0.01, minNotional: 5 },
    DOGEUSDT: { stepSize: 1, minQty: 1, minNotional: 5 },
    XAUUSDT: { stepSize: 0.001, minQty: 0.001, minNotional: 5 },
    CLUSDT: { stepSize: 0.01, minQty: 0.01, minNotional: 5 },
  },
  spot: {
    BTCUSDT: { stepSize: 0.00001, minQty: 0.00001, minNotional: 5 },
    ETHUSDT: { stepSize: 0.0001, minQty: 0.0001, minNotional: 5 },
    SOLUSDT: { stepSize: 0.001, minQty: 0.001, minNotional: 5 },
    DOGEUSDT: { stepSize: 1, minQty: 1, minNotional: 1 },
  },
};

/** 全仓账户：可用 = 余额 − 占用 − 挂单冻结，净值 = 余额 + 浮盈，跟 POSITIONS 对得上 */
const CROSS_ACCOUNT = {
  balance: 11655.21, unrealizedPnl: 187.15, equity: 11842.36, available: 7886.91,
  usedMargin: 3042.9, pendingReserved: 725.4, maintenanceMargin: 69.47, positionCount: 2,
};

/** 现货持仓（crypto_position 一张表混着币和代币化美股，持仓页按 bstock 列表拆） */
const SPOT_POSITIONS = [
  { id: 1101, symbol: 'BTCUSDT', quantity: 0.24, frozenQuantity: 0, avgCost: 61240 },
  { id: 1102, symbol: 'ETHUSDT', quantity: 3.2, frozenQuantity: 0.4, avgCost: 2288.6 },
  { id: 1103, symbol: 'NVDABUSDT', quantity: 40, frozenQuantity: 0, avgCost: 168.2 },
  { id: 1104, symbol: 'TSLABUSDT', quantity: 12, frozenQuantity: 0, avgCost: 352.6 },
];

/** 代币化美股：照 sql/bstock.sql 的十只，symbol 带 B 后缀，ticker 才是股票代号（行情条按市值取前四） */
const BSTOCKS = [
  {
    id: 1, symbol: 'NVDABUSDT', ticker: 'NVDA', name: '英伟达', nameEn: 'Nvidia Corp', industry: '半导体',
    marketCap: 4.42e12, peRatio: 52.4, dividendYield: 0.02, week52High: 195.6, week52Low: 86.2,
    ceo: 'Jen-Hsun Huang', homepage: 'https://www.nvidia.com', multiplier: 1.000932,
    description: '英伟达是图形处理单元的领先开发商。GPU 的使用案例随后发展成为人工智能中运行大型语言模型的重要半导体。英伟达不仅提供人工智能 GPU，还提供用于人工智能模型开发和训练的软件平台 Cuda。',
  },
  {
    id: 2, symbol: 'TSLABUSDT', ticker: 'TSLA', name: '特斯拉', nameEn: 'Tesla, Inc.', industry: '电动汽车',
    marketCap: 1.53e12, peRatio: 396.5, dividendYield: 0, week52High: 498.8, week52Low: 297.8,
    ceo: 'Elon R. Musk', homepage: 'https://www.tesla.com',
  },
  { id: 3, symbol: 'MUBUSDT', ticker: 'MU', name: '美光科技', nameEn: 'Micron Technology, Inc.', industry: '半导体', marketCap: 1.11e12, peRatio: 21.9 },
  { id: 4, symbol: 'SNDKBUSDT', ticker: 'SNDK', name: '闪迪', nameEn: 'SanDisk', industry: '半导体', marketCap: 2.84e11, peRatio: 62.9 },
  { id: 5, symbol: 'CRCLBUSDT', ticker: 'CRCL', name: 'Circle', nameEn: 'Circle Internet Group, Inc.', industry: '金融科技', marketCap: 1.64e10 },
  { id: 6, symbol: 'MSTRBUSDT', ticker: 'MSTR', name: 'Strategy', nameEn: 'Strategy Inc', industry: '比特币金库', marketCap: 3.39e10 },
  { id: 7, symbol: 'AMDBUSDT', ticker: 'AMD', name: 'AMD', nameEn: 'Advanced Micro Devices', industry: '半导体', marketCap: 9.09e11, peRatio: 181.6 },
  { id: 8, symbol: 'SPCXBUSDT', ticker: 'SPCX', name: 'SpaceX', nameEn: 'SpaceX', industry: '航空航天' },
  { id: 9, symbol: 'QQQBUSDT', ticker: 'QQQ', name: '纳指100ETF', nameEn: 'Invesco QQQ Trust', industry: 'ETF', marketCap: 4.86e11 },
  { id: 10, symbol: 'SOXLBUSDT', ticker: 'SOXL', name: '半导体3x做多ETF', nameEn: 'Direxion Daily Semiconductor Bull 3X Shares', industry: 'ETF', marketCap: 2.55e10 },
];

/** 列表带实时价：价格和涨跌幅现算，行情条拿到就能显示 */
const bstockList = () => BSTOCKS.map(b => {
  const p = livePrice(b.symbol);
  return {
    ...b, price: p, changePct: r2((p / basePrice(b.symbol) - 1) * 100 + 1.2),
    high: roundPrice(b.symbol, p * 1.018), low: roundPrice(b.symbol, p * 0.982),
    volume: Math.round(8_000_000 + b.id * 3_100_000),
  };
});

/** 持仓页四分类 30 日均值 */
const CATEGORY_AVERAGES = {
  bstockProfit: 612.4, cryptoProfit: 408.9, commodityProfit: 136.3,
  predictionProfit: 138.7,
};

const PREDICTION_PNL = {
  totalBets: 42, activeBets: 2, wonBets: 24, lostBets: 16,
  totalCost: 1260, realizedPnl: 184.6, activeCost: 60, activeValue: 71.2,
  totalPnl: 195.8, winRate: 57.14,
};

// ==================== SSE 收发 ====================

const sseOpen = (res: ServerResponse) => {
  res.writeHead(200, {
    'Content-Type': 'text/event-stream; charset=utf-8',
    'Cache-Control': 'no-cache',
    Connection: 'keep-alive',
    // dev server 前面没有 nginx，但带上不亏——有些代理会缓冲整条流，表现为一次性刷出全部帧
    'X-Accel-Buffering': 'no',
  });
};

const send = (res: ServerResponse, event: string, data: unknown) => {
  res.write(`event: ${event}\ndata: ${JSON.stringify(data)}\n\n`);
};

const wait = (ms: number) => new Promise<void>(r => setTimeout(r, ms));

/** 详情页现场流：一轮播完歇 8 秒再来一轮，随时打开都能赶上动画 */
async function playLive(res: ServerResponse, alive: () => boolean) {
  while (alive()) {
    // 每帧带上这一轮的编号，前端按它把帧归到同一轮
    const run = `mock-${now()}`;
    const frame = (event: string, data: Record<string, unknown>) => send(res, event, { run, ...data });

    for (const f of buildRun()) {
      if (!alive()) return;
      await wait(f.delay);
      if (!alive()) return;
      // 伪事件：把整段文本拆成 token 帧一个个发，这样界面上是"打字"出来的
      if (f.event === '__tokens') {
        const call = f.data.call as number;
        for (const ch of String(f.data.text)) {
          if (!alive()) return;
          frame('token', { call, text: ch });
          await wait(38);
        }
        continue;
      }
      frame(f.event, f.data);
    }
    // 空窗期：现场卡收起来，回到"没在跑"的样子
    for (let i = 0; i < 8 && alive(); i++) {
      await wait(1000);
      res.write(': keepalive\n\n');
    }
  }
}

// ==================== 插件 ====================

const ok = (res: ServerResponse, data: unknown) => {
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.end(JSON.stringify({ code: 0, msg: 'ok', data }));
};

export function traderMock(): Plugin {
  return {
    name: 'wiib-trader-mock',

    // 免登录：守卫只看 localStorage 里的 token，开页前先塞一个假的
    transformIndexHtml() {
      return [{
        tag: 'script',
        injectTo: 'head-prepend' as const,
        // ?dark / ?light 钉死主题，?en 切英文（不跟浏览器），?guest 不塞 token（看登录页），?admin 当前用户变成 1 号管理员（看管理页和 testnet 页）；
        // 首页公告也按"已看过"处理，截图省得手点
        children: `if (location.search.includes('guest')) localStorage.removeItem('wiib-user');
else localStorage.setItem('wiib-user', JSON.stringify({ state: { token: 'mock-token' }, version: 0 }));
document.cookie = 'wiib-mock-admin=' + (location.search.includes('admin') ? 1 : 0) + '; path=/';
localStorage.setItem('wiib-lang', location.search.includes('en') ? 'en' : 'zh');
localStorage.setItem('wiib-notice-seen', '1');
if (location.search.includes('dark')) localStorage.setItem('theme', 'dark');
else if (location.search.includes('light')) localStorage.setItem('theme', 'light');`,
      }];
    },

    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const url = req.url || '';
        // 假行情流：SockJS 那几条不在 /api 底下，先让它挑走
        if (handleQuotes(req, res)) return;
        if (!url.startsWith('/api/')) return next();
        const path = url.split('?')[0];
        const q = new URLSearchParams(url.split('?')[1] ?? '');

        // ---- 现场流 SSE ----
        const liveMatch = path.match(/^\/api\/ai\/trader\/(\d+)\/live$/);
        if (liveMatch) {
          sseOpen(res);
          let closed = false;
          req.on('close', () => { closed = true; });
          // 只有 1 号有现场，其余挂着不发（对应"没在唤醒"）
          if (liveMatch[1] === '1') void playLive(res, () => !closed);
          return;
        }

        // ---- 首页：这些要排在兜底前面 ----
        if (path === '/api/user/asset-history') return ok(res, assetHistory());
        if (path === '/api/user/asset-realtime') return ok(res, assetRealtime());
        if (path === '/api/user/asset-daily') {
          return ok(res, assetDaily(q.get('month') ?? dateStr(new Date()).slice(0, 7)));
        }
        if (path === '/api/crypto/order/live') return ok(res, cryptoLive());
        if (path === '/api/futures/live') return ok(res, futuresLive());
        if (path === '/api/futures/force-orders') return ok(res, forceOrders());
        if (path === '/api/futures/force-orders/last-hour') {
          const sum = (side: string) => LIQUIDATIONS.reduce((s, r) => s + (r.side === side ? r.amount : 0), 0);
          return ok(res, { longAmount: sum('SELL'), shortAmount: sum('BUY'), count: LIQUIDATIONS.length });
        }
        if (path === '/api/ai/quant/news') return ok(res, news());
        // 我名下的：排行里标了 mine 的那几个，按 id 升序；1 号选了端点 12，别的跟随默认
        if (path === '/api/ai/trader/mine') {
          return ok(res, TRADERS.filter(tr => tr.mine).sort((a, b) => a.id - b.id).map(tr => ({
            pub: tr,
            llmEndpointId: tr.id === 1 ? 12 : null, agyModel: tr.viaAgy ? tr.model : null, customPrompt: null,
            spec: { leverageMin: 2, leverageMax: 10, marginPctMax: 25, allowMultiPosition: true, allowHedge: false },
            alertEnabled: true, alertThresholdMult: 1,
            reviewEnabled: true, wakeWindow: tr.wakeWindow,
          })));
        }
        const panelMatch = path.match(/^\/api\/ai\/trader\/(\d+)\/action-panel$/);
        if (panelMatch) {
          const tr = TRADERS.find(x => x.id === Number(panelMatch[1])) ?? TRADERS[0];
          return ok(res, {
            name: tr.name, status: tr.status, pausedReason: tr.pausedReason,
            lastWakeAt: now() - 12 * MIN, nextWakeAt: nextWake(), wakeBlockedReason: null,
            lastReviewAt: now() - 14 * HOUR, lastReviewStatus: 'OK',
            hasReviewMaterial: true, reviewBlockedReason: null,
            note: null, noteRounds: 1, noteMaxRounds: 24, noteMaxChars: 500,
          });
        }
        // ---- 配置台 / AI 页：模型端点、经验账本、平台默认指令、系统提示词预览 ----
        if (path === '/api/ai/llm-endpoints') return ok(res, ENDPOINTS);
        if (path === '/api/ai/llm-endpoints/bindings') return ok(res, { CHAT_MAIN: 12, CHAT_LIGHT: 13 });
        if (/^\/api\/ai\/trader\/\d+\/experiences$/.test(path)) return ok(res, { groups: EXPERIENCE_GROUPS, entries: EXPERIENCES });
        if (/^\/api\/ai\/trader\/\d+\/ruler$/.test(path)) return ok(res, RULER);
        if (/^\/api\/ai\/trader\/\d+\/shadows$/.test(path)) return ok(res, shadows());
        if (path === '/api/ai/trader/default-instructions') return ok(res, DEFAULT_INSTRUCTIONS);
        if (path === '/api/ai/trader/alert-thresholds') {
          return ok(res, { BNBUSDT: 0.5, BTCUSDT: 0.5, DOGEUSDT: 0.8, ETHUSDT: 0.7, HYPEUSDT: 1.1, SOLUSDT: 0.8, XRPUSDT: 0.8, ZECUSDT: 1.7 });
        }
        if (path === '/api/ai/trader/agy/models') return ok(res, AGY_MODELS);
        if (path === '/api/ai/trader/prompt-template') return ok(res, SYSTEM_PROMPT);
        if (path === '/api/ai/workbench/prefs') return ok(res, { subAgentsEnabled: true, subAgentLimit: 2, maxLimit: 4 });
        if (path === '/api/user/lang') return ok(res, 'zh');

        // ---- 留言板 / 全站成交 / 财经日历 / 仓位历史：几条够看版面的假数据 ----
        if (path === '/api/comments') return ok(res, q.get('page') === '1' ? COMMENTS : []);
        if (path === '/api/trades/public') return ok(res, page(PUBLIC_TRADES, 20));
        if (path === '/api/futures/position-history') return ok(res, page(POSITION_HISTORY, 20));
        if (path === '/api/ai/strategies/overview') return ok(res, STRATEGY_ACCOUNTS);
        if (path === '/api/ai/strategies/signals') return ok(res, STRATEGY_SIGNALS);
        if (path === '/api/ai/quant/econ-calendar') {
          return ok(res, { past: ECON_EVENTS.filter(e => e.eventTime <= Date.now()), upcoming: ECON_EVENTS.filter(e => e.eventTime > Date.now()) });
        }
        if (path === '/api/ai/quant/econ-calendar/events') return ok(res, ECON_EVENTS);
        if (path === '/api/ai/quant/econ-calendar/series') return ok(res, []);

        // ---- 普通 GET ----
        if (path === '/api/ai/trader/arena') return ok(res, TRADERS);
        if (path === '/api/auth/mode') {
          return ok(res, {
            googleAuthorizeUrl: 'https://accounts.google.com/o/oauth2/v2/auth?client_id=mock',
            linuxDoAuthorizeUrl: 'https://connect.linux.do/oauth2/authorize?client_id=mock',
            passwordLoginEnabled: true,
          });
        }
        if (path === '/api/auth/current') {
          return ok(res, {
            // 开页时网址带了 ?admin 就是 1 号
            id: (req.headers.cookie ?? '').includes('wiib-mock-admin=1') ? 1 : 9001,
            username: 'mock', balance: 8799.46, gameBalance: 0, frozenBalance: 725.4,
            positionMarketValue: 13893.6, marginLoanPrincipal: 0, marginInterestAccrued: 0,
            bankrupt: false, bankruptCount: 0, totalAssets: 11842.36, profit: 1842.36, profitPct: 18.42,
          });
        }
        if (path.endsWith(`/decisions/${DEBRIEF_ID}/trace`)) return ok(res, debriefTrace());
        if (/^\/api\/ai\/trader\/\d+\/decisions\/\d+\/trace$/.test(path)) return ok(res, decisionTrace());
        if (/^\/api\/ai\/trader\/\d+\/decisions$/.test(path)) {
          // wakeOnly：只要真醒来的那几种行
          return ok(res, decisions().filter(d => q.get('wakeOnly') !== 'true' || !['REVIEW', 'DEBRIEF', 'PRESET'].includes(d.kind)));
        }
        if (/^\/api\/ai\/trader\/\d+\/equity-curve$/.test(path)) return ok(res, equityCurve());
        if (/^\/api\/ai\/trader\/\d+\/trades$/.test(path)) return ok(res, trades());
        if (/^\/api\/ai\/trader\/\d+\/token-usage$/.test(path)) return ok(res, 96560);

        const detailMatch = path.match(/^\/api\/ai\/trader\/(\d+)$/);
        if (detailMatch) {
          const tr = TRADERS.find(x => x.id === Number(detailMatch[1])) ?? TRADERS[0];
          const mine = tr.id === 1;
          return ok(res, {
            trader: tr,
            positions: mine ? POSITIONS : [],
            pendingOrders: mine ? PENDING_ORDERS : [],
            plans: mine ? PLANS : [],
            memory: mine ? MEMORY : null,
            lastReviewAt: mine ? now() - 14 * HOUR : null,
            nextWakeAt: tr.status === 'RUNNING' ? nextWake() : null,
            watches: mine ? watches() : [],
          });
        }

        // ---- 交易页：合约 ----
        if (path === '/api/futures/positions') {
          const sym = q.get('symbol');
          return ok(res, sym ? POSITIONS.filter(p => p.symbol === sym) : POSITIONS);
        }
        if (path === '/api/futures/orders') {
          const status = q.get('status'), sym = q.get('symbol') || 'BTCUSDT';
          const rows = futuresOrders(sym).filter(o => !status || o.status === status);
          return ok(res, page(rows, Number(q.get('pageSize')) || 10));
        }
        if (path === '/api/futures/brackets') return ok(res, BRACKETS);
        if (path === '/api/futures/trade-filters') return ok(res, TRADE_FILTERS);
        if (path === '/api/futures/cross-account') return ok(res, CROSS_ACCOUNT);
        if (path === '/api/futures/position-history') return ok(res, page([]));
        // 24h 成交额：给个量级像样的数，每次轻轻抖一下，看得出在刷新
        if (path === '/api/futures/quote-volumes') {
          const jitter = () => 1 + (Math.random() - 0.5) * 0.002;
          return ok(res, Object.fromEntries(Object.entries(QUOTE_VOLUME).map(([s, v]) => [s, Math.round(v * jitter())])));
        }
        // 资金费率：真后端只在 0/8/16 点拉一次写缓存，这里照那个节奏给时间戳；无合约的标的返 null
        if (path === '/api/futures/funding-rate') {
          const sym = q.get('symbol') || '';
          if (!hasFutures(sym)) return ok(res, null);
          const slot = Math.floor(now() / (8 * HOUR)) * 8 * HOUR;
          return ok(res, { symbol: sym, rate: 0.0001, fetchedAt: slot, nextTime: slot + 8 * HOUR });
        }

        // ---- 交易页：现货 ----
        if (path === '/api/crypto/price') {
          const sym = q.get('symbol') || 'BTCUSDT';
          return ok(res, { price: String(livePrice(sym)), ts: String(now()) });
        }
        if (path === '/api/crypto/order/position') {
          const sym = q.get('symbol') || 'BTCUSDT';
          return ok(res, SPOT_POSITIONS.find(p => p.symbol === sym) ?? null);
        }
        if (path === '/api/crypto/order/positions') return ok(res, SPOT_POSITIONS);
        if (path === '/api/crypto/order/list') {
          const status = q.get('status'), sym = q.get('symbol') || 'BTCUSDT';
          const rows = spotOrders(sym).filter(o => !status || o.status === status);
          return ok(res, page(rows, Number(q.get('pageSize')) || 10));
        }
        if (path === '/api/bstock/order/positions') {
          return ok(res, SPOT_POSITIONS.filter(p => BSTOCKS.some(b => b.symbol === p.symbol)));
        }

        // ---- 代币化美股 ----
        if (path === '/api/bstock/list') return ok(res, bstockList());
        const bstockMatch = path.match(/^\/api\/bstock\/([A-Z0-9]+)$/);
        if (bstockMatch) {
          return ok(res, bstockList().find(b => b.symbol === bstockMatch[1]) ?? bstockList()[0]);
        }

        // ---- 账单：类型筛选与 beforeId 游标都走预览接口，浏览器无需另塞测试数据 ----
        if (path === '/api/ledger/biz-types') return ok(res, LEDGER_BIZ_TYPES);
        if (path === '/api/ledger') {
          const bizType = q.get('bizType');
          const beforeId = Number(q.get('beforeId')) || Infinity;
          const limit = Math.max(1, Math.min(Number(q.get('limit')) || 30, 100));
          const rows = LEDGER_ENTRIES.filter(entry => (!bizType || entry.bizType === bizType) && entry.id < beforeId);
          return ok(res, rows.slice(0, limit));
        }

        // ---- 真人排行与用户主页 ----
        if (path === '/api/ranking') {
          const rows = rankingRows(q.get('sort'));
          const size = Math.max(1, Math.min(Number(q.get('pageSize')) || 20, 100));
          const current = Math.max(1, Math.trunc(Number(q.get('pageNum')) || 1));
          return ok(res, {
            records: rows.slice((current - 1) * size, current * size),
            total: rows.length, size, current, pages: Math.ceil(rows.length / size),
          });
        }
        if (path === '/api/ranking/me') return ok(res, rankingRows(q.get('sort')).find(row => row.userId === 9001));
        const rankingUser = path.match(/^\/api\/ranking\/users\/(\d+)(?:\/(trades|position-history))?$/);
        if (rankingUser) {
          if (rankingUser[2] === 'position-history') return ok(res, page(POSITION_HISTORY));
          if (rankingUser[2]) return ok(res, page([]));
          const summary = rankingRows('ASSETS').find(row => row.userId === Number(rankingUser[1]));
          return ok(res, summary ? { summary, ...PROFILE_POSITIONS } : null);
        }

        // ---- 持仓页 ----
        if (path === '/api/user/portfolio') {
          return ok(res, {
            id: 9001, username: 'mock', balance: 8799.46, gameBalance: 0, frozenBalance: 725.4,
            positionMarketValue: 13893.6, marginLoanPrincipal: 0, marginInterestAccrued: 0,
            bankrupt: false, bankruptCount: 0, totalAssets: 11842.36, profit: 1842.36, profitPct: 18.42,
          });
        }
        if (path === '/api/user/category-averages') return ok(res, CATEGORY_AVERAGES);
        if (path === '/api/prediction/pnl') return ok(res, PREDICTION_PNL);

        // ---- 管理页：列表只管读，存和删走最下面的"写操作一律成功" ----
        if (req.method === 'GET') {
          if (path === '/api/admin/ai-agent/keys') return ok(res, ADMIN_KEYS);
          if (path === '/api/admin/ai-agent/assignments') return ok(res, ADMIN_ASSIGNMENTS);
          if (path === '/api/admin/invite-code/list') return ok(res, inviteCodes());
          if (path === '/api/monitor/streams') return ok(res, feedStreams());
        }
        if (path === '/api/admin/task/margin/daily-interest-rate') return ok(res, ADMIN_RATE);
        if (path === '/api/admin/ai-agent/news/backfill') return ok(res, { fetched: 100, inserted: 37 });
        if (/^\/api\/monitor\/streams\/[^/]+\/retry$/.test(path)) return ok(res, { ok: true, name: decodeURIComponent(path.split('/')[4]) });

        // ---- testnet 页 ----
        if (path === '/api/testnet/overview') return ok(res, tnOverview());
        if (path === '/api/testnet/trades') return ok(res, tnTrades(q.get('symbol')));
        if (path === '/api/testnet/daily-grid') return ok(res, tnDailyGrid(q.get('symbol')));
        if (path === '/api/testnet/equity') return ok(res, tnEquity(q.get('symbol')));
        if (path === '/api/testnet/fill-stats') return ok(res, TN_FILL_STATS);
        if (path === '/api/testnet/manual/order' || path === '/api/testnet/manual/close') {
          return ok(res, { orderId: 990200, symbol: 'BTCUSDT', side: 'BUY', type: 'MARKET', status: 'FILLED', avgPrice: 63738.9, origQty: 0.002, price: 0 });
        }
        // K 线上的快讯标记：跟快讯用同一批，publishedAt 已经贴着现在

        // K 线不走业务包装（rawKlines 直接吃 res.data），要裸数组；
        // 给成 {code,data} 的话行情条那句 [...list] 会在 then 里抛，控制台一片红
        if (path.endsWith('/klines')) {
          const end = Number(q.get('endTime')) || undefined;
          const rows = klines(q.get('symbol') || 'BTCUSDT', q.get('interval') || '1h', Number(q.get('limit')) || 500, end);
          res.setHeader('Content-Type', 'application/json; charset=utf-8');
          return res.end(JSON.stringify(rows));
        }

        // ---- 写操作：一律成功，不改内存状态；几个要读返回值的给最小形状 ----
        if (req.method !== 'GET') {
          // 新建回新 trader 的 id；不存状态，回 1 号让页面落到一个有数据的 trader 上
          if (path === '/api/ai/trader') return ok(res, 1);
          if (path === '/api/futures/close-all') return ok(res, { closedCount: POSITIONS.length, failures: [] });
          const reverseMatch = path.match(/^\/api\/futures\/reverse\/(\d+)$/);
          if (reverseMatch) {
            const pos = POSITIONS.find(p => p.id === Number(reverseMatch[1])) ?? POSITIONS[0];
            const flip = pos.side === 'LONG' ? 'SHORT' : 'LONG';
            const mk = (orderId: number, orderSide: string, realizedPnl?: number) => ({
              orderId, userId: 9001, positionId: pos.id, symbol: pos.symbol, orderSide,
              orderType: 'MARKET', quantity: pos.quantity, leverage: pos.leverage,
              filledPrice: pos.markPrice, filledAmount: r2(pos.quantity * pos.markPrice),
              commission: 2.3, realizedPnl, status: 'FILLED', createdAt: timeStr(now()),
            });
            return ok(res, {
              closed: mk(90001, `CLOSE_${pos.side}`, pos.unrealizedPnl),
              opened: mk(90002, `OPEN_${flip}`),
              openError: null,
            });
          }
          return ok(res, null);
        }

        // 兜底：Layout 的顶栏/通知/行情条那些接口，给个空的就行
        return ok(res, path.endsWith('/list') ? [] : null);
      });
    },
  };
}
