export interface User {
  id: number;
  username: string;
  avatar?: string;
  balance: number;
  /** 游戏钱包：预测市场专用，和交易 balance 分离 */
  gameBalance: number;
  frozenBalance: number;
  positionMarketValue: number;
  marginLoanPrincipal: number;
  marginInterestAccrued: number;
  bankrupt: boolean;
  bankruptCount: number;
  bankruptResetDate?: string;
  totalAssets: number;
  profit: number;
  profitPct: number;
}

// MyBatis-Plus分页结果
export interface PageResult<T> {
  records: T[];
  total: number;
  size: number;
  current: number;
  pages: number;
}

/**
 * 榜单排序维度。没有「收益率」这一档——初始资金全站是同一个常数，
 * 收益率跟总资产是同一个序，加进来就是同一张榜换个名字。
 */
export type RankingSort = 'ASSETS' | 'TRADING_PROFIT';

export interface RankingItem {
  rank: number;
  userId: number;
  username: string;
  avatar?: string;
  totalAssets: number;
  profitPct: number;
  /** 交易盈利 = 合约 + 现货 + 预测的净盈亏 */
  tradingProfit: number;
  /** 余额钱包（含冻结）与游戏钱包只是总资产的现金部分，相加 ≠ totalAssets */
  balanceWallet: number;
  gameWallet: number;
}

// ========== 加密货币行情类型 ==========
export interface CryptoPrice {
  price: string;
  ts: string;
}

// ========== 加密货币交易类型 ==========
export interface CryptoOrderRequest {
  symbol: string;
  quantity: number;
  orderType: 'MARKET' | 'LIMIT';
  limitPrice?: number;
  leverageMultiple?: number;
}

export interface CryptoPosition {
  id: number;
  symbol: string;
  quantity: number;
  frozenQuantity: number;
  avgCost: number;
}

// bStock 代币化美股：静态信息(bstock 表) + 实时行情
export interface BStock {
  id: number;
  symbol: string;        // NVDABUSDT
  ticker: string;        // NVDA
  name: string;          // 英伟达
  nameEn?: string;
  industry?: string;
  description?: string;
  ceo?: string;
  homepage?: string;
  marketCap?: number;
  peRatio?: number;
  dividendYield?: number;
  multiplier?: number;
  week52High?: number;
  week52Low?: number;
  // 实时
  price?: number;
  changePct?: number;
  high?: number;
  low?: number;
  volume?: number;
}

export interface CryptoOrder {
  orderId: number;
  symbol: string;
  orderSide: string;
  orderType: string;
  quantity: number;
  leverage: number;
  limitPrice?: number;
  filledPrice?: number;
  filledAmount?: number;
  commission?: number;
  triggerPrice?: number;
  triggeredAt?: string;
  status: string;
  createdAt: string;
}

// ========== 永续合约类型 ==========
/** 保证金模式：CROSS=全仓（整个账户净值兜底），ISOLATED=逐仓（只赔本仓保证金） */
export type FuturesMarginMode = 'CROSS' | 'ISOLATED';

export interface FuturesSLItem { price: number; quantity: number }
export interface FuturesTPItem { price: number; quantity: number }
export interface FuturesSLEntry { id: string; price: number; quantity: number }
export interface FuturesTPEntry { id: string; price: number; quantity: number }

export interface FuturesOpenRequest {
  symbol: string;
  side: 'LONG' | 'SHORT';
  quantity: number;
  leverage: number;
  marginMode: FuturesMarginMode;
  orderType: 'MARKET' | 'LIMIT';
  limitPrice?: number;
  stopLosses?: FuturesSLItem[];
  takeProfits?: FuturesTPItem[];
}

export interface FuturesCloseRequest {
  positionId: number;
  quantity: number;
  orderType: 'MARKET' | 'LIMIT';
  limitPrice?: number;
}

// 交易过滤器：数量步长/最小数量/最小名义额（对齐Binance exchangeInfo，后端注册表下发）
export interface TradeFilter {
  stepSize: number;
  minQty: number;
  minNotional: number;
}

export interface TradeFilterMap {
  futures: Record<string, TradeFilter>;
  spot: Record<string, TradeFilter>;
}

export interface FuturesAddMarginRequest {
  positionId: number;
  amount: number;
}

export interface FuturesReduceMarginRequest {
  positionId: number;
  amount: number;
}

export interface FuturesBracket {
  tier: number;
  notionalFloor: number;
  notionalCap: number;
  maxLeverage: number;
  mmr: number;
  maintAmount: number;
}

/** 资金费率（GET /futures/funding-rate）：后端只读 feed 从 markPrice 推送写的当期费率，没有合约行情的标的返回 null。rate 是小数，0.0001=0.01% */
export interface FundingRateView {
  symbol: string;
  rate: number;
  /** feed 写入时刻 */
  fetchedAt: number;
  /** 下次结算时刻（各合约间隔不同） */
  nextTime: number;
}

// 币种级调杠杆（对齐Binance）：多空共用杠杆，一次调整作用于该币全部仓位
export interface FuturesAdjustLeverageRequest {
  symbol: string;
  leverage: number;
}

/** 全仓账户概览（GET /futures/cross-account） */
export interface FuturesCrossAccount {
  balance: number;
  unrealizedPnl: number;
  equity: number;
  available: number;
  usedMargin: number;
  pendingReserved: number;
  maintenanceMargin: number;
  positionCount: number;
}

/** 划转预检（GET /wallet/transfer/preview）：restricted=可转额度被全仓占用压低（含未成交的全仓挂单） */
export interface WalletTransferPreviewPosition {
  positionId: number;
  symbol: string;
  side: string;
  estLiqPrice: number;
}
export interface WalletTransferPreview {
  restricted: boolean;
  allowed: boolean;
  maxTransferable?: number;
  equityAfter?: number;
  maintenanceMargin?: number;
  positions?: WalletTransferPreviewPosition[];
}

export interface FuturesStopLossRequest {
  positionId: number;
  stopLosses: FuturesSLItem[];
}

export interface FuturesTakeProfitRequest {
  positionId: number;
  takeProfits: FuturesTPItem[];
}

// ==================== 合约仓位历史 ====================

/** 仓位历史里的一笔成交。分批平仓靠它才看得见「0.4@110 / 0.6@120」的过程 */
export interface PositionFill {
  positionId: number;
  orderId: number;
  /** OPEN_LONG/OPEN_SHORT 开或加仓，CLOSE_LONG/CLOSE_SHORT 平仓 */
  orderSide: string;
  orderType: 'MARKET' | 'LIMIT';
  /** FILLED 手动成交，STOP_LOSS/TAKE_PROFIT 止损止盈打到，LIQUIDATED 被强平 */
  status: 'FILLED' | 'STOP_LOSS' | 'TAKE_PROFIT' | 'LIQUIDATED';
  quantity: number;
  price: number;
  amount: number;
  commission: number;
  /** 强平清算费，强平单才有，其余为 null */
  liquidationFee: number | null;
  /** 平仓单才有，开/加仓单为 null */
  realizedPnl: number | null;
  filledAt: string;
}

/**
 * 一笔合约仓位的完整生命周期（开→平）。
 * 跟 FuturesOrder 的区别是粒度：那个是一笔笔委托，这个把同仓位的开/加/分批平合成一条生意。
 */
export interface PositionHistoryItem {
  id: number;
  symbol: string;
  side: 'LONG' | 'SHORT';
  marginMode: FuturesMarginMode;
  leverage: number;
  /** CLOSED 正常平掉（含止盈止损打到） LIQUIDATED 被强平 */
  status: 'CLOSED' | 'LIQUIDATED';
  /** AI 策略标签，手动开的仓为 null */
  memo: string | null;
  /** 开仓均价（多次加仓已按量加权） */
  entryPrice: number;
  /** 已平仓量 = 全部平仓单数量之和 */
  closedQty: number;
  closeAmount: number;
  /** 平仓均价；一单没平过的仓位为 null（破产清零那批），显示"—" */
  closeAvgPrice: number | null;
  /** 累计投入保证金，回报率的分母 */
  investedMargin: number;
  commission: number;
  /** 强平清算费，没被强平过为 0 */
  liquidationFee: number;
  fundingFeeTotal: number;
  /** 已实现盈亏（净额）：已扣手续费、强平清算费与资金费，口径同排行榜「交易盈利」 */
  realizedPnl: number;
  /** 投资回报率(%)；分母为 0 时 null */
  roiPct: number | null;
  openedAt: string;
  closedAt: string;
  fills: PositionFill[];
}

export interface FuturesPosition {
  id: number;
  userId: number;
  symbol: string;
  side: 'LONG' | 'SHORT';
  leverage: number;
  marginMode: FuturesMarginMode;
  quantity: number;
  entryPrice: number;
  margin: number;
  fundingFeeTotal: number;
  stopLosses?: FuturesSLEntry[];
  takeProfits?: FuturesTPEntry[];
  status: string;
  closedPrice?: number;
  closedPnl?: number;
  createdAt: string;
  updatedAt: string;
  /** 持仓期已实现盈亏：开/加仓手续费+已平部分净盈亏（不含资金费） */
  realizedPnl?: number;
  currentPrice: number;
  markPrice: number;
  positionValue: number;
  unrealizedPnl: number;
  unrealizedPnlPct: number;
  effectiveMargin: number;
  maintenanceMargin: number;
  liquidationPrice: number;
  fundingFeePerCycle: number;
}

export interface FuturesOrder {
  orderId: number;
  userId: number;
  positionId?: number;
  symbol: string;
  orderSide: string;
  orderType: string;
  quantity: number;
  leverage: number;
  limitPrice?: number;
  frozenAmount?: number;
  filledPrice?: number;
  filledAmount?: number;
  marginAmount?: number;
  commission?: number;
  realizedPnl?: number;
  status: string;
  createdAt: string;
  updatedAt?: string;
  groupId?: string;
  cancelReason?: string;
  stopLosses?: FuturesSLEntry[];
  takeProfits?: FuturesTPEntry[];
  isAiTrader?: boolean;
}

/** 反手结果：closed=平掉那笔（带已实现盈亏），opened=反向开的那笔；反向开仓失败时 opened 为 null、openError 带原因（此时已空仓） */
export interface FuturesReverseResult {
  closed: FuturesOrder;
  opened: FuturesOrder | null;
  openError: string | null;
}

// ========== BTC 5min 涨跌预测 ==========

export interface PredictionRound {
  id?: number;
  windowStart: number;
  startPrice?: string;
  endPrice?: string;
  outcome?: string;
  status: string;
  remainingSeconds: number;
  serverTimeMs?: number;
  officialNowTimeMs?: number;
  officialStartTimeMs?: number;
  officialEndTimeMs?: number;
}

export interface PredictionBet {
  id: number;
  roundId: number;
  windowStart?: number;
  side: string;
  contracts: number;
  cost: number;
  avgPrice: number;
  payout?: number;
  currentValue?: number;
  status: string;
  createdAt: string;
}

export interface PredictionPnl {
  totalBets: number;
  activeBets: number;
  wonBets: number;
  lostBets: number;
  totalCost: number;
  realizedPnl: number;
  activeCost: number;
  activeValue: number;
  totalPnl: number;
  winRate: number;
}

export interface PredictionBuyRequest {
  side: 'UP' | 'DOWN';
  amount: number;
}

export interface PredictionBetLive {
  username: string;
  avatar?: string;
  side?: string;
  outcome?: string;
  price?: number;
  size?: number;
  amount?: number;
  source?: string;
  ts: number;
}

// ========== 资产快照类型（四分类：bStock/crypto/大宗商品/预测） ==========
export interface AssetSnapshot {
  date: string;
  totalAssets: number;
  profit: number;
  profitPct: number;
  bstockProfit: number;
  cryptoProfit: number;
  commodityProfit: number;
  predictionProfit: number;
  dailyProfit: number;
  dailyProfitPct: number;
  dailyBstockProfit: number;
  dailyCryptoProfit: number;
  dailyCommodityProfit: number;
  dailyPredictionProfit: number;
}

export interface CategoryAverages {
  bstockProfit: number;
  cryptoProfit: number;
  commodityProfit: number;
  predictionProfit: number;
}

// ========== AI Agent 类型 ==========
export interface BehaviorAnalysisReport {
  overview: {
    totalAssets: number;
    totalProfitPct: number;
    distribution: { category: string; value: number }[];
    trend: { date: string; totalAssets: number }[];
  };
  tradeBehavior: {
    crypto: { positionCount: number; totalBuyAmount: number; totalSellAmount: number; leverageUsage: string };
    bstock: { positionCount: number; totalBuyAmount: number; totalSellAmount: number };
    futures: {
      realizedPnl: number; orderCount: number; direction: string; avgLeverage: number;
      stopLossRate: number; liquidationCount: number;
      byCategory?: {
        crypto: { realizedPnl: number; orderCount: number };
        commodity: { realizedPnl: number; orderCount: number };
        tradfi: { realizedPnl: number; orderCount: number };
      };
    };
    prediction: { frequency: number; netProfit: number; winRate: number; directionPreference: string };
  };
  riskProfile: {
    riskLevel: string;
    bankruptCount: number;
    maxDrawdown: string;
    bankruptAt: string;
  };
  suggestions: string[];
}

/** Admin 平台 LLM 配置的入参：新增/修改/拉模型/测连通共用 */
export interface AiKeyConfig {
  id?: number;
  configName: string;
  /** 改已有配置时传空=不换（baseUrl 换了主机要重填） */
  apiKey: string;
  baseUrl: string;
  model?: string;
  /** 思考档位，任意上游认的值（none/low/medium/high/xhigh…）；空=不传走模型默认 */
  reasoningEffort?: string;
  /** 上游协议 openai=/v1/chat/completions，responses=/v1/responses；空=openai */
  apiProtocol?: string;
}

/** Admin 平台 LLM 配置的列表项：key 只有尾 4 位 */
export interface AiKeyView {
  id: number;
  configName: string;
  apiKeyTail: string;
  baseUrl: string;
  model?: string;
  reasoningEffort?: string;
  apiProtocol?: string;
}

/** 邀请码（Admin 管理） */
export interface InviteCode {
  id: number;
  code: string;
  maxUses: number;
  usedCount: number;
  enabled: boolean;
  createdAt: string;
}

// 功能位→LLM配置的指针：更换LLM只改configId，模型名归属AiKeyConfig
export interface AiModelAssignment {
  id?: number;
  functionName: string;
  /** 可空位（快讯翻译备用）null=不用 */
  configId: number | null;
}

/** Admin 手动补拉快讯结果 */
export interface NewsBackfillResult {
  /** 实际拉到最近多少条（翻到头会少于要的） */
  fetched: number;
  /** 其中新存条数，其余是库里已有的 */
  inserted: number;
}


export interface ForceOrder {
  id: number;
  symbol: string;
  side: string;
  price: number;
  avgPrice: number;
  quantity: number;
  amount: number;
  status: string;
  tradeTime: string;
  createdAt: string;
}

/** 一段时间内的强平额：longAmount 是多头被强平的，shortAmount 是空头被强平的，count 是总笔数 */
export interface ForceOrderTotals {
  longAmount: number;
  shortAmount: number;
  count: number;
}

// feed WS 流健康（Admin 面板：状态展示 + 手动重试）
export interface FeedStreamHealth {
  name: string;
  status: 'CONNECTED' | 'CONNECTING' | 'RECONNECTING' | 'DISCONNECTED' | 'IDLE';
  lastMessageAt: number;   // epoch millis，前端本地算"距上次数据 Xs"
  reconnectAttempt: number;
}

/** 全部流的健康快照：推送和拉取都是它，version 越大越新 */
export interface FeedStreamHealthSnapshot {
  version: number;
  streams: FeedStreamHealth[];
}

// ========== P7 研判工作台 ==========
/** 后台子运行的种类：DELEGATE=主 agent 现写任务书派出去的 worker；DEEP_ANALYSIS=深研判固定流水线 */
export type ChildRunKind = 'DELEGATE' | 'DEEP_ANALYSIS';

/** 后台子运行的状态（与后端 ChildRun.Status 同名同值） */
export type ChildRunStatus = 'RUNNING' | 'DONE' | 'FAILED' | 'CANCELLED';

/** status 里一个子运行内部的一步：tool 是它调的工具，phase 是它报的阶段文案（另一种的字段后端给 null，这里不列） */
export type ChildRunStepView =
  | { kind: 'tool'; id: string; name: string; args: Record<string, unknown> | null; active: boolean }
  | { kind: 'phase'; text: string; active: boolean };

/** status 里一个子运行的快照（后端 ChildRun.View）：时刻是服务端时钟 */
export interface ChildRunView {
  runId: string;
  kind: ChildRunKind;
  label: string;
  brief: string | null;
  startedAt: number;
  endedAt: number | null;
  status: ChildRunStatus;
  error: string | null;
  steps: ChildRunStepView[];
}

/** 模型要调的一个工具：args 是它给的参数（不是合法 JSON 时后端不带） */
export interface ToolCall {
  id: string;
  name: string;
  args?: Record<string, unknown>;
}

/** 工作台 SSE 事件（与 ChatWorkbenchController 协议一一对应） */
export type WorkbenchEvent =
  | { type: 'session'; sessionId: string }
  | { type: 'token'; text: string; agent: string; role: 'answer' }
  | { type: 'progress'; text: string }
  // 模型这一批要调的工具（连名带参）：带 runId 的是某个子运行里的，不带的是主 agent 自己的
  | { type: 'tool_calls'; runId?: string; calls: ToolCall[] }
  // 后台子运行（深研判、派出去的子 agent）：开跑 / 阶段进度 / 结束。brief 是任务书（delegate 才有）。
  // 没轮在跑时推不出来，前端本地空闲时轮询 status 的 children/pending 补
  | { type: 'child_start'; runId: string; kind: ChildRunKind; label: string; brief?: string }
  | { type: 'child_progress'; runId: string; text: string }
  | { type: 'child_done'; runId: string; status: Exclude<ChildRunStatus, 'RUNNING'>; error?: string }
  // requestId：这张卡的唯一标识，点同意/拒绝时原样回传，服务端据此确认"点的是哪张卡"
  | { type: 'hitl_request'; sessionId: string; symbol: string; reason: string; requestId: string; resumeMessage: string }
  // 模型请求给用户弹一张待填的表单卡；执行权在用户点击，模型只能开卡不能动手。
  // prefill 是模型草拟的初值（留言正文与轮次、点了名的 trader），可能整个缺席
  | { type: 'form_request'; form: TraderFormKind; prefill?: Record<string, unknown> }
  // 查询工具定不到 trader：后端原地等用户在卡上选，最多 seconds 秒；选了经 pickTrader 回执，requestId 原样回传
  | { type: 'trader_pick'; requestId: string; seconds: number; traders: TraderPickCandidate[] }
  // 行为分析报告：整份结构化数据只走这条通道给前端渲染成卡片，模型手里是裁剪版
  //（少了 overview.trend 那 30 天逐日快照——对模型是噪音，对卡片是那条资产曲线）
  | { type: 'behavior_report'; report: BehaviorAnalysisReport }
  // 主 agent 的服务端搜索过程：searching=开搜（query 可能还没有）、searched=搜完（sources 是命中站点）、
  // cited=正文引用了某来源（只并入后端攒的来源随 done 回来，过程轨不画）、failed=web_search 没搜成
  | { type: 'search'; phase: 'searching' | 'searched' | 'cited' | 'failed'; query?: string | null; sources: SearchSource[] }
  // 主 agent 每次调完模型的上下文用量（底栏计量条）
  | ({ type: 'context' } & ContextUsage)
  // meta 是本轮读数。
  // cancelled=用户中断，answer 是"半截 + （已中断）"的定稿，前端要整段用它覆盖屏上那半截
  // pending=子运行报告到了这轮没答：本地空闲时发起 /wake 补答
  // sources=这一轮搜到/引用的来源（按 url 去重），答案底部展示；没搜过为空数组
  | { type: 'done'; sessionId: string; answer: string; cancelled?: boolean; pending?: boolean; meta?: TurnMeta; sources?: SearchSource[] }
  | { type: 'error'; message: string };

/**
 * 功能按钮直发的一轮带的意图（与后端 ChatIntent 同名同值）。
 * 带它的一轮后端在收尾指令里钉死本轮必须调的工具——按钮已经说明了要什么。
 */
export type ChatIntent = 'BEHAVIOR';

/** trader 动作面板的三张卡 */
export type TraderFormKind = 'note' | 'wake' | 'review';

/** 选 trader 卡上的一行：pnlPct 是本局收益率（%） */
export interface TraderPickCandidate {
  id: number;
  name: string;
  status: TraderPublicView['status'];
  pnlPct: number;
}

/** 一个 trader 的动作面板状态，一次取齐：三张卡显示什么、按钮点不点得动，全看它 */
export interface TraderActionPanel {
  name: string;
  status: string;
  pausedReason: string | null;
  /** 上次唤醒的真实时刻（决策行落库时间，不是 K 线边界） */
  lastWakeAt: number | null;
  nextWakeAt: number | null;
  /** null=可唤醒，否则是不能唤醒的原话，直接显示给用户 */
  wakeBlockedReason: string | null;
  /** 今天（新加坡时间）本局醒了几次：叫醒原因 → 次数，多的在前；跳过的不算 */
  todayWakes: Record<string, number>;
  lastReviewAt: number | null;
  lastReviewStatus: string | null;
  hasReviewMaterial: boolean;
  reviewBlockedReason: string | null;
  /** 当前待读留言正文，null=没有 */
  note: string | null;
  noteRounds: number;
  noteMaxRounds: number;
  noteMaxChars: number;
}

/** 动作执行结果：ok 只表示这次请求被正常处理，message 一律要显示 */
export interface TraderActionResult {
  ok: boolean;
  message: string;
}

// ========== 策略账户监控 ==========
/** 已平仓历史（静态字段快照，无实时价字段） */
export type StrategyClosedPosition = Pick<FuturesPosition,
  'id' | 'userId' | 'symbol' | 'side' | 'leverage' | 'quantity' | 'entryPrice'
  | 'margin' | 'fundingFeeTotal' | 'status' | 'closedPrice' | 'closedPnl'
  | 'createdAt' | 'updatedAt'> & { memo?: string };

export interface StrategyAccountView {
  strategyId: string;
  accountUserId: number | null;
  /** false=sim 未启动或账户异常，整栏渲染空态 */
  available: boolean;
  balance: number | null;
  unrealizedPnl: number | null;
  equity: number | null;
  cumPnl: number | null;
  tradeCount: number;
  winCount: number;
  winRate: number;
  positions: FuturesPosition[];
  closedPositions: StrategyClosedPosition[];
}

/** 会话运行状态（/ai/workbench/sessions/{id}/status）：running=有轮在跑；pending=欠着唤醒；children=这个会话派过的后台子运行，按派发先后 */
export interface WorkbenchSessionStatus {
  running: boolean;
  pending: boolean;
  children: ChildRunView[];
}

/** 工作台用户偏好（/ai/workbench/prefs）：后台子 agent 开关与同时在跑上限；maxLimit 是能调到的最大值 */
export interface WorkbenchPrefs {
  subAgentsEnabled: boolean;
  subAgentLimit: number;
  maxLimit: number;
}

/** 工作台历史会话摘要（/ai/workbench/sessions） */
export interface WorkbenchSessionSummary {
  sessionId: string;
  title: string;
  messageCount: number;
  lastAt: number;
}

/**
 * 一轮的读数：用的哪个端点、烧了多少 token、花了多久。
 * <p>
 * 每一项都可能取不到值 —— 那是"上游端点没报 usage / 这一轮的账不可信"，<b>不是 0</b>，展示层必须区分。
 * 两条来路的空值形状还不一样：SSE 帧不输出 null，字段直接<b>缺席</b>；
 * 历史接口走 Jackson，会老老实实输出 null。所以一律按 `!= null` 判，别判 0、也别只判 undefined。
 */
/** 联网搜索命中/引用的一个来源 */
export interface SearchSource {
  url: string;
  title?: string | null;
}

/** 对话的上下文用量：tokens 是下一次调模型大约要带的量，window 是对话主模型端点配的窗口，estimated=上游没报、按字数估的 */
export interface ContextUsage {
  tokens: number;
  window: number;
  estimated: boolean;
}

export interface TurnMeta {
  /** 端点名 · 模型名 */
  modelLabel?: string | null;
  modelCalls?: number | null;
  promptTokens?: number | null;
  completionTokens?: number | null;
  totalTokens?: number | null;
  /** promptTokens 里命中提示缓存的那部分；没命中或上游没报就没有 */
  cachedTokens?: number | null;
  latencyMs?: number | null;
  /** 这一轮结束时的上下文用量；中断的轮与老数据没有 */
  context?: ContextUsage | null;
}

/** 工作台历史消息（/ai/workbench/sessions/{id}/messages） */
export interface WorkbenchChatMessage {
  id: number;
  role: 'user' | 'assistant' | string;
  content: string;
  createdAt: number;
  /** 只有 assistant 行有；user 行与加列之前的老数据是 null */
  meta?: TurnMeta | null;
  /** 这一轮联网搜索的来源；没搜过或老数据是 null */
  sources?: SearchSource[] | null;
  /** 这一轮的过程事件（阶段/工具调用/搜索/子运行），和 SSE 帧同形；user 行与老数据是 null */
  steps?: WorkbenchEvent[] | null;
  /**
   * 后端自己写进历史的特殊行的码（服务端 ChatRowKind），普通行为 null：
   * deferred=补答行（不给重新生成）、hitlResume=批准后自动补发的续跑指令（还原成过程轨）。
   * 这两种行的正文是词表文案、跟着语言变，所以判定归后端，前端只认码。
   */
  kind?: 'deferred' | 'hitlResume' | null;
}

/** 我的对话端点配置（BYOK）。key 只回尾 4 位，明文不出服务端 */
/**
 * 用户 BYOK 端点（AI 页「模型配置」维护的一条）：协议+URL+key+模型(+思考档位)。
 * 全站唯一的 BYOK 总配置；对话/交易员/复盘教练从中选。key 只回尾 4 位。
 */
export interface LlmEndpointView {
  id: number;
  name: string;
  apiProtocol: string;
  baseUrl: string;
  model: string;
  /** 任意上游认的档位值（none/low/medium/high/xhigh…），null=不传给上游走模型默认 */
  reasoningEffort: string | null;
  /** 服务端联网搜索（responses / anthropic / gemini 协议端点可开）：对话的主 agent 与调研子 agent 用它；交易员还要自己那个联网搜索开关也开着 */
  webSearch: boolean;
  /** 上下文窗口（token）：对话主模型用到它的 90% 时，下一轮开始前整理上下文 */
  contextWindow: number;
  apiKeyTail: string;
  /** 默认端点：没按用途绑定的地方都用它 */
  isDefault: boolean;
}

/** 新增/更新/检测/探测共用；更新时 apiKey 传空=沿用已存的 */
export interface LlmEndpointSaveRequest {
  name: string;
  apiProtocol: string;
  baseUrl: string;
  model: string;
  reasoningEffort: string;
  apiKey: string;
  webSearch: boolean;
  /** 上下文窗口（token），128000~1000000 */
  contextWindow: number;
}

/** 用途 → 端点 id；缺的用途 = 跟随默认端点。trader 的端点记在各自的 TraderOwnerView.llmEndpointId 上 */
export type LlmPurpose = 'CHAT_MAIN' | 'CHAT_LIGHT';
export type LlmBindings = Partial<Record<LlmPurpose, number>>;


/** 词表 key + 占位值，文字在 strategy.json 的 strategies.signals 下；vars.context 选词条变体，vars.count 选单复数 */
export interface SignalText {
  key: string;
  vars: Record<string, string | number>;
}

/** 策略×币种实时信号状态快照（/ai/strategies/signals）：一句话状态 + 有序指标 */
export interface StrategySignalState {
  strategyId: string;
  symbol: string;
  state: SignalText;
  metrics: SignalText[];
}

// ========== AI Trader 竞技场 ==========

/** trader 公开视图（竞技场任何登录用户可见） */
export interface TraderPublicView {
  id: number;
  name: string;
  /** 它当前用的端点的模型名（现解析）；主人把端点删光了为 null。用 agy 跑的是 agy 的模型名 */
  model: string | null;
  /** 这只是用 agy + MCP 跑的：页面上标出来 */
  viaAgy: boolean;
  status: 'PAUSED' | 'RUNNING' | 'LIQUIDATED';
  pausedReason: string | null;
  symbols: string;
  intervalCode: string;
  roundNo: number;
  equity: number;
  pnlPct: number;
  mine: boolean;
  /** 唤醒时段 "HH:mm-HH:mm"（新加坡时间，两端含，可跨午夜），null=全天；进公开视图是让观众看得懂"半天没决策" */
  wakeWindow: string | null;
}

/** 主人视图：公开视图 + 配置回显（key 只回尾4位） */
export interface TraderOwnerView {
  pub: TraderPublicView;
  /** 这个 trader 选的端点 id，null=跟随默认端点 */
  llmEndpointId: number | null;
  /** 用 agy 跑时的模型名，null=走端点 */
  agyModel: string | null;
  customPrompt: string | null;
  spec: TraderSpec;
  /** 波动哨兵警报开关 */
  alertEnabled: boolean;
  /** 警报灵敏度系数 >=1 只能调高：生效阈值 = 每币基准 x 系数 */
  alertThresholdMult: number;
  /** 权益回落警报的比例%，null=没启用 */
  equityDropPct: number | null;
  /** 复盘开关：管单笔复盘（DEBRIEF 行）和统一复盘（REVIEW 行）两种 */
  reviewEnabled: boolean;
  /** 经验账本里限制型规律能否作为观望理由；false=只供参考 */
  learnedRestrictionHold: boolean;
  /** 联网搜索开关：开了且所用端点也开了联网搜索，它醒来才有 web_search、才多问一句要不要搜；用 agy 跑的只看这个开关 */
  webSearchEnabled: boolean;
  /** 唤醒时段 "HH:mm-HH:mm"，null=全天 */
  wakeWindow: string | null;
}

/** agy 认的一个模型：name 是存下来的那个名字（自带思考档位），label 是给人看的 */
export interface AgyModel {
  name: string;
  label: string;
}

/**
 * 影子单：trader 认真考虑过但没真做的单子，不占资金。
 * 在模拟盘里按真单的规则跑：盘口成交，碰到止损、目标按盘口平，记下满 24 小时按盘口市价平，手续费、资金费照收
 */
export interface TraderShadow {
  id: number;
  symbol: string;
  side: 'LONG' | 'SHORT';
  /** 它填的数量；早期的老影子单为 null，没有钱 */
  quantity: number | null;
  /** 限价入场价；null=按现价入场 */
  limitPrice: number | null;
  /** 入场价：成交了是实际成交价，限价还没成交是限价 */
  entryPrice: number;
  stopPrice: number;
  targetPrice: number;
  /** 它写的为什么不真做 */
  whyNot: string;
  /** 它填的和经验账本哪一条有关，没填为 null */
  ledgerRef: number | null;
  /** 记下的时刻 ms */
  placedAt: number;
  /** 到期时刻 ms */
  expiresAt: number;
  /** OPEN=还没出结果，SETTLED=出了结果，UNFILLED=到期时限价一直没成交，NO_DATA=K 线拉不齐、算不出 */
  status: 'OPEN' | 'SETTLED' | 'UNFILLED' | 'NO_DATA';
  /** TARGET=到目标，STOP=到止损，EXPIRED=满 24 小时按盘口市价平；没出结果为 null */
  outcome: 'TARGET' | 'STOP' | 'EXPIRED' | null;
  exitPrice: number | null;
  /** 要是做了的净盈亏 USDT（价差扣掉手续费和资金费）；老影子单没数量为 null */
  pnl: number | null;
  /** 结果几 R：净盈亏除以 数量 × 入场价到止损的距离 */
  r: number | null;
  /** 出结果的时刻 ms */
  settledAt: number | null;
  /** 记下它的那一轮的唤醒时刻 ms，和那一轮决策行的 wakeTime 是同一个值 */
  wakeTime: number;
  /** 进了哪一篇每日反思；null=还没进 */
  reviewId: number | null;
}

/** 经验账本一条。复盘把单子归到它名下，代码按单子记账、自动转正降级退役；RETIRED 的留在退役名单不注入 */
export interface TraderExperience {
  id: number;
  roundNo: number;
  /** 单子类型代码；null=通用 */
  playType: string | null;
  kind: 'GAP' | 'HYPOTHESIS' | 'RULE' | 'FINDING';
  slot: 'ENTRY' | 'FAIL_DEF' | 'FAIL_HANDLE' | 'PROFIT_HANDLE' | 'RISK' | 'EXEC';
  direction: 'OPPORTUNITY' | 'RESTRICTION' | 'EXECUTION';
  text: string;
  evidence: string | null;
  status: 'ACTIVE' | 'RETIRED';
  /** 主人钉住：代码不降级不退役，复盘也删不掉 */
  pinned: boolean;
  retireReason: string | null;
  /** 来源条目的编号；没有为 null */
  sourceId: number | null;
  /** trader 结论里引用过它的次数：开仓轮 / 观望轮 */
  citedOpen: number;
  citedHold: number;
  /** 第几段，从 0 起：每转正或降级一次加一 */
  segmentNo: number;
  /** 连着几篇复盘名下没有新单子 */
  idleReviews: number;
  createdAt: string;
  /** 所属大类的编号；null=没归类（停用的条目不挂在大类下） */
  groupId: number | null;
  /**
   * trader 现在看不看得到：没归类的是现役的规律，或破满 2 次的现役执行缺口（按开仓那一轮数，同一轮开的几笔算一次）；
   * 归进大类的看大类
   */
  shown: boolean;
  tally: TraderExperienceTally;
}

/** 主人页的经验账本：本局全部大类和条目 */
export interface TraderLedger {
  groups: TraderExperienceGroup[];
  entries: TraderExperience[];
}

/**
 * 经验账本的一个大类：同一类问题的几条经验归在一起，统一复盘建类、归入、改名、移出。
 * 归进来的条目不再单独转正、降级、停用，都按大类合起来的账判；大类停用时下面的条目随它一起停用（条目自己的状态不动）。
 * 下面的条目都走了就删掉，主人钉住的留着
 */
export interface TraderExperienceGroup {
  id: number;
  roundNo: number;
  name: string;
  kind: 'GAP' | 'HYPOTHESIS' | 'RULE';
  direction: TraderExperience['direction'];
  status: 'ACTIVE' | 'RETIRED';
  /** 主人钉住：代码不降级不停用，复盘也删不掉 */
  pinned: boolean;
  retireReason: string | null;
  idleReviews: number;
  createdAt: string;
  /** trader 现在看不看得到：现役的规律类，或合起来破满 2 次的执行缺口类 */
  shown: boolean;
  /**
   * under 系列是下面在用的条目名下的单子合起来（同一笔只算一次）；
   * segment 系列是转正、降级看的那份：当前段的，不算各条新增时自带的单子
   */
  tally: TraderExperienceTally;
}

/**
 * 一条经验名下单子的账，代码按单子记。
 * 名下：机会型、执行型是照它做的单子；限制型是没听它、还是做了的单子
 */
export interface TraderExperienceTally {
  /** 累计：几笔、赚几笔、亏几笔、合计净盈亏（USDT）、覆盖几个不同的日子 */
  under: number;
  wins: number;
  losses: number;
  net: number;
  days: number;
  /** 当前这一段：转正和降级只看这段 */
  segmentUnder: number;
  segmentNet: number;
  segmentDays: number;
  /** 执行缺口：守几次、破几次，按开仓那一轮数 */
  kept: number;
  broken: number;
  /** 引用了它、但单子不属于它说的情况的次数 */
  miscited: number;
}

/**
 * 尺子（仅主人）：代码按本局配上计划的已平仓位量的几样，trader 看不到。
 * 入场价是首批最早成交那一档的成交价，1R 是它到首批原始止损的距离
 */
export interface TraderRuler {
  /** 样本笔数 */
  trades: number;
  /** 开仓后 4h、24h 的方向，各一段 */
  direction: TraderRulerHorizon[];
  regime: { tiers: TraderRulerTier[]; unknown: number };
  stops: TraderRulerStops;
  /** 盯盘按方向：UP、DOWN、TIME 各一行 */
  watches: TraderRulerWatch[];
  /** 亏损了结后 60 分钟内同一个币再开：同方向的、反手的 */
  reentry: { same: TraderRulerBucket; reverse: TraderRulerBucket };
  /** 本局的看法对完的账：每个例行轮每个币算一次，没重写的算沿用 */
  views: TraderViewSummary;
}

/**
 * 看法对账：写下时刻所在那根 5m 的收盘是基准，开盘晚它整 4h / 24h 的那根 5m 收盘高算涨、低算跌；
 * 看涨对的是涨、看跌对的是跌，不确定不算对错。longest 是 4h 看法同一个方向连着写得最久的一段，一条都没有为 null
 */
export interface TraderViewSummary {
  views: number;
  horizons: TraderViewHorizon[];
  regime: TraderViewRegime;
  longest: { symbol: string; dir: 'UP' | 'DOWN' | 'UNSURE'; from: number; to: number; count: number } | null;
}

/** 一个时长上的预判：看涨、看跌、不确定各几次；看涨看跌里到期的 due 次、对的 hits 次；能力的算法同尺子，due 是 0 时为 null */
export interface TraderViewHorizon {
  hours: number;
  up: number;
  down: number;
  unsure: number;
  due: number;
  hits: number;
  hitPct: number | null;
  basePct: number | null;
  skillPct: number | null;
  sePct: number | null;
}

/**
 * 行情类型：单边、震荡、说不准各写了几次；算得出路径效率的看法在这批里三等分（事后口径），
 * 写单边的落在最单边那一份的、写震荡的落在最来回那一份的各几次
 */
export interface TraderViewRegime {
  trending: number;
  ranging: number;
  unsure: number;
  trendingDue: number;
  trendingHits: number;
  rangingDue: number;
  rangingHits: number;
  choppyTo: number | null;
  trendingFrom: number | null;
}

/** 一个时长上的方向：只数已经满这个时长的单子 */
export interface TraderRulerHorizon {
  hours: number;
  rows: TraderRulerDirection[];
}

/**
 * 一行方向。basePct：做多那行是这批时刻里后来价更高的比例，做空那行是更低的比例，合计那行是同样多空比例随便选的期望；
 * skillPct = hitPct − basePct（百分点）；sePct = √(0.25/n)。n 是 0 时这几项为 null（做多、做空那两行的 basePct 照给）
 */
export interface TraderRulerDirection {
  side: 'LONG' | 'SHORT' | 'ALL';
  n: number;
  hits: number;
  hitPct: number | null;
  basePct: number | null;
  skillPct: number | null;
  sePct: number | null;
}

/** 行情一档：开仓那根前后各 12 小时的路径效率从 from 到 to；空档 from / to 为 null */
export interface TraderRulerTier {
  from: number | null;
  to: number | null;
  n: number;
  wins: number;
  net: number;
}

/**
 * 止损：n 是算得出的笔数（有原始止损、K 线齐），touched 是其中逆向走出过 1R 的。
 * 亏损离场之后：lossExits 是平仓满 24 小时的亏损单，back 是回到过入场价有利一侧的，oneRBase 是其中有原始止损的，oneR 是再走出过 1R 的
 */
export interface TraderRulerStops {
  n4h: number;
  touched4h: number;
  n24h: number;
  touched24h: number;
  lossExits: number;
  back4h: number;
  back24h: number;
  oneRBase: number;
  oneR4h: number;
  oneR24h: number;
}

/** 一个方向的盯盘：布了几条、命中几次，命中后告诉它的那几轮里开仓的、动了仓位的各几轮 */
export interface TraderRulerWatch {
  direction: 'UP' | 'DOWN' | 'TIME';
  set: number;
  fired: number;
  openedRounds: number;
  movedRounds: number;
}

export interface TraderRulerBucket {
  n: number;
  wins: number;
  net: number;
}

/**
 * 仓位规格：主人设的硬参数，模型只能遵守不能评价。
 * 杠杆区间是"允许集合"而非上限——配 50~100 时模型选 20 也会被护栏拒；保证金占比只有上限。
 */
export interface TraderSpec {
  /** 杠杆区间，1~125；实际可用还受交易所按名义价值分档限制 */
  leverageMin: number;
  leverageMax: number;
  /** 单笔保证金占权益%上限，0.1~50，没有下限；只约束开新仓，加仓量由模型自己斟酌 */
  marginPctMax: number;
  /** 允许同时持有多个仓位；关=全账户至多一仓（挂单也占坑） */
  allowMultiPosition: boolean;
  /** 允许同币多空双开；仅在 allowMultiPosition 开启时有意义 */
  allowHedge: boolean;
}

/** 计划修订记录（revisionsJson 解析后）：修改必须留痕带理由 */
export interface PlanRevision {
  time: number;
  type: string;
  change: string;
  reason: string;
}

export interface TraderPlanEntry {
  orderId?: number;
  limitPrice?: number;
  quantity: number;
  stop: number;
  targets?: { price: number; percent: number }[];
  placedAt: number;
  add: boolean;
  status: 'PENDING' | 'FILLED' | 'CANCELLED' | 'UNKNOWN';
  filledPrice?: number;
  fee?: number;
  closedAt?: number;
  reason?: string;
}

/** 开仓时它对行情的判断 */
export type MarketState = 'TRENDING' | 'RANGING' | 'UNSURE';

/** 交易计划：最近开仓或加仓的快照、逐档原始安排和修订历史。 */
export interface AiTraderPlanView {
  id: number;
  traderId: number;
  roundNo: number;
  symbol: string;
  side: 'LONG' | 'SHORT';
  playType: string | null;
  signalsUsed: string | null;
  invalidationCondition: string;
  /** 开仓时它对行情的判断：单边 / 震荡 / 说不准；老计划没写为 null */
  marketState: MarketState | null;
  /** 开仓时它写的行情看法；老计划没写为 null */
  marketView: string | null;
  /** 开仓时它写的目标凭什么到得了；没设止盈、老计划为 null */
  targetBasis: string | null;
  entryPrice: number | null;
  stopLossPrice: number | null;
  /** 最近开仓或加仓的止盈分档 [{price,percent}]；没设止盈为 null */
  takeProfitsJson: string | null;
  entriesJson: string | null;
  openedWakeTime: number;
  /** [{time,type,change,reason}] */
  revisionsJson: string | null;
  /** 主人标记忽略：true=AI 统计与复盘不再参考；公开战绩照常 */
  stale: boolean | null;
}

/** 交易记录里引用的那一行决策：id 对应时间线卡；reason 只有平仓有（close_position 的一句话理由，预案平的没有）；预案平的 kind 是 PRESET */
export interface TradeDecisionRef {
  id: number;
  wakeTime: number;
  kind: 'TRADE' | 'ALERT' | 'MANUAL' | 'EVENT' | 'WATCH' | 'DRAWDOWN' | 'DEBRIEF' | 'PRESET' | 'REVIEW';
  reasoning: string | null;
  reason: string | null;
}

/**
 * 一笔持仓期间的路径事实，和交易员用 trade_history 查到的是同一份：最大浮盈几 R、几分钟到 +0.5R、
 * 到过首批下单时设的几档止盈、首批共设了几档（加仓时改的不算）。没有计划止损或一直没浮盈的没有最大浮盈，首批没设止盈的没有到过几档，没到过 +0.5R 的没有用时
 */
export interface TradeHeldView {
  maxFavorableR: number | null;
  minutesToHalfR: number | null;
  targetsHit: number | null;
  targets: number;
}

/** 已了结交易（当前局）：sim 已平仓位 + 配对的计划 + 开/平仓决策——竞技场"论点→结局"卡的一行 */
export interface TradeRecordView {
  positionId: number;
  symbol: string;
  side: 'LONG' | 'SHORT';
  leverage: number | null;
  entryPrice: number;
  closedPrice: number | null;
  closedPnl: number | null;
  openedAt: number;
  closedAt: number;
  /**
   * 了结方式的语言无关码：takeProfit / stopLoss / manual / liquidated / UNKNOWN
   * （与复盘素材同一套推断）。文案查 ai:trade.closeManner.*，配色也认这个码
   */
  closeMannerKey: string;
  plan: AiTraderPlanView | null;
  /** 持仓期间的路径事实；没配上计划的为 null */
  held: TradeHeldView | null;
  openDecision: TradeDecisionRef | null;
  /** 只有主动平仓才有：止损/止盈带走的依据就是计划里的原始止损/目标 */
  closeDecision: TradeDecisionRef | null;
  /** 这笔的单笔复盘（时间线上的 DEBRIEF 行，只带 id 和时刻）；复盘成功后才有，wakeTime 减 closedAt 是平仓后多久做的 */
  debrief: TradeDecisionRef | null;
  /** 能点"立即复盘"：计划正好绑着这个仓位、没忽略、没复盘成功过、没在复盘、平仓那根 K 线已经收进来 */
  debriefable: boolean;
  /** 正在复盘的就是这一笔（自动的或手动点的） */
  debriefing: boolean;
  /** 还没复盘成功、最近一次失败的原因；没失败过为 null */
  debriefError: string | null;
  /** 这笔进了的那篇统一复盘（时间线上的 REVIEW 行，只带 id 和时刻）；还没进为 null */
  review: TradeDecisionRef | null;
  /** 单笔复盘做完了、还没进统一复盘的，预计进哪一篇（那篇的时刻）；别的情况为 null */
  reviewDueAt: number | null;
}

/** trader 详情：公开视图 + 实时持仓/挂单 + 本局生效中的交易计划 + 经验账本 */
export interface TraderDetailView {
  trader: TraderPublicView;
  positions: FuturesPosition[];
  pendingOrders: FuturesOrder[];
  plans: AiTraderPlanView[];
  /** 经验账本渲染文本：统一复盘落账后由代码渲染；trader 每次唤醒都读 */
  memory: string | null;
  /** 最近一次复盘写 memory 的 wakeTime(ms)，没有=null */
  lastReviewAt: number | null;
  /** 下次例行唤醒时刻(ms)；不在运行中为 null */
  nextWakeAt: number | null;
  /** 本局还在盯的条件 */
  watches: TraderWatch[];
}

/** 它给自己布的一条盯盘条件（ai_trader_watch 原样），命中就叫醒它；带 actionJson 的是预案，命中时平台先把动作做掉 */
export interface TraderWatch {
  id: number;
  /** 盯的是哪个币的价格 */
  symbol: string;
  /** 为哪个可交易币布的：命中时叫醒只处理这个币的那一轮；多数时候和 symbol 是同一个 */
  forSymbol: string;
  kind: 'TOUCH_ABOVE' | 'TOUCH_BELOW' | 'CLOSE_ABOVE' | 'CLOSE_BELOW' | 'AT_TIME';
  /** 价位；AT_TIME 为 null */
  level: number | null;
  /** CLOSE_* 的周期 5m/15m/1h/4h/1d；别的为 null */
  period: string | null;
  /** AT_TIME 的时刻 ms；别的为 null */
  atTime: number | null;
  /** 它给下一轮自己的备注：这条命中意味着什么 */
  note: string;
  /**
   * 预案动作 {type,positionId,orderId,stopLossPrice,closePercent,symbol,side}，没带动作为 null。
   * type: MOVE_STOP 移止损 / CLOSE 平掉仓位的百分之几 / CANCEL_ORDER 撤挂单；symbol、side 是动作指的那个仓位或挂单的
   */
  actionJson: string | null;
  /** 布下它的那轮唤醒时刻 ms */
  createdWakeTime: number;
}

/** 每次唤醒一条决策（竞技场时间线） */
export interface AiTraderDecisionView {
  id: number;
  traderId: number;
  roundNo: number;
  wakeTime: number;
  intervalCode: string;
  /**
   * TRADE=例行K线唤醒 ALERT=波动哨兵警报唤醒 MANUAL=主人手动唤醒（对话轨 wake_trader）
   * EVENT=持仓事件唤醒（止损/强平/限价成交当场叫醒，止盈不叫） WATCH=它自己布的盯盘条件命中
   * DRAWDOWN=权益回落警报唤醒（权益从最高点回落到主人设的比例，提前看一次整盘）
   * REVIEW=每日反思（每天一篇，reasoning=全文，brief=它自己写的一小段简报，无equity）
   * DEBRIEF=单笔复盘（一笔单子平仓满 24 小时后自动复盘，主人也可以在交易卡上提前点，reasoning=复盘全文，无equity）
   * PRESET=预案命中后平台代它执行的动作（没跑模型，reasoning=条件与执行结果，无equity）
   */
  kind: 'TRADE' | 'ALERT' | 'MANUAL' | 'EVENT' | 'WATCH' | 'DRAWDOWN' | 'REVIEW' | 'DEBRIEF' | 'PRESET';
  /** 这一轮只处理的那个币；看整盘的一轮、复盘行、预案行为 null */
  symbol: string | null;
  /** 仅 DEBRIEF 行：这篇单笔复盘对应的仓位编号 */
  positionId: number | null;
  status: 'OK' | 'ERROR' | 'SKIPPED';
  equity: number | null;
  reasoning: string | null;
  /** 仅 REVIEW 行：每日反思的简报，一小段白话；老的复盘行和没写出来的为 null */
  brief: string | null;
  /** [{tool,args,status,result/rejected/error}...]；status=unknown 表示重发也没问到结果，可能已成交 */
  actionsJson: string | null;
  toolCalls: number;
  /** 本轮模型调用次数：ReAct 是循环，一次唤醒会调很多次 */
  modelCalls: number | null;
  /** token 合计；null=上游端点没返回 usage（BYOK 网关各不相同），不是 0，展示成「—」 */
  promptTokens: number | null;
  completionTokens: number | null;
  totalTokens: number | null;
  /** promptTokens 里命中提示缓存的那部分；null=没命中或上游没报 */
  cachedTokens: number | null;
  latencyMs: number | null;
  error: string | null;
  createdAt: string;
  /** 这轮有没有落库的过程轨迹（trace_json 非空）；老决策行没有，不出"过程"按钮 */
  hasTrace: boolean;
}

export interface TraderEquityPoint {
  /** 这一行落库的时刻(ms)，权益就是那一刻取的 */
  at: number;
  equity: number;
}

// ---- 唤醒过程：实时流（/ai/trader/{id}/live、/ai/trader/live）与落库轨迹（trace_json）----

/** 会走实时流的唤醒类型（复盘不进这条通道） */
export type WakeKind = 'TRADE' | 'ALERT' | 'MANUAL' | 'EVENT' | 'WATCH' | 'DRAWDOWN';
/** 工具回执状态：成功、拒绝、失败、未知、部分完成。 */
export type WakeToolStatus = 'ok' | 'rejected' | 'error' | 'unknown' | 'partial' | 'not_attempted' | 'unavailable';

/** 模型发起的一次工具调用；args 是解析后的对象，解析不了就是原字符串 */
export interface WakeToolCall {
  id: string;
  name: string;
  args: Record<string, unknown> | string;
}

/** 一条工具回执；web_search 保留全文，其余 preview 最多 2000 字 */
export interface WakeToolResult {
  id: string;
  name: string;
  status: WakeToolStatus;
  preview: string;
}

/** 一次模型调用：文本 + 它发起的工具调用 + 对应回执；startedAt/endedAt 只有落库轨迹带，实时归约的没有 */
export interface WakeCall {
  n: number;
  text: string;
  toolCalls: WakeToolCall[];
  results: WakeToolResult[];
  startedAt?: number;
  endedAt?: number;
}

/** 第 n 段开场白（第 2 段起，第 1 段在 prompt 里）：从第 call 次模型调用开始 */
export interface WakeStage {
  n: number;
  call: number;
  instruction: string;
}

/** 收尾：totalTokens null=上游没回 usage */
export interface WakeEnd {
  status: 'OK' | 'ERROR';
  error: string | null;
  equity: number | null;
  latencyMs: number;
  modelCalls: number;
  totalTokens: number | null;
}

/**
 * 一次唤醒的完整过程。实时流按帧归约出来的和 trace 接口原样返回的是同一形状；
 * 两条路都只有主人拿得到，end 跑完才有
 */
export interface WakeTrace {
  v: number;
  /** 落库轨迹里还有两种复盘的（DEBRIEF、REVIEW）：它们不是唤醒，没有权益、持仓、挂单 */
  kind: WakeKind | 'DEBRIEF' | 'REVIEW';
  /** 这一轮只处理的那个币；看整盘的那一轮、老的轨迹没有 */
  symbol?: string | null;
  wakeTime: number;
  startedAt: number;
  budgetSeconds: number;
  equity: number | null;
  positions: number;
  pendingOrders: number;
  prompt?: { system: string; instruction: string };
  /** 分过段的轮才有 */
  stages?: WakeStage[];
  calls: WakeCall[];
  end?: WakeEnd;
}

/**
 * 现场流 SSE 事件（与后端 TraderLiveHub 帧协议一一对应）。
 * 一个 trader 可以有几轮同时在跑，每帧的 run 是它属于哪一轮
 */
export type TraderLiveEvent = { run: string } & TraderLiveFrame;

export type TraderLiveFrame =
  // symbol：这一轮只处理的那个币；看整盘的那一轮为 null
  | { type: 'run_start'; kind: WakeKind; symbol: string | null; wakeTime: number; budgetSeconds: number; equity: number; positions: number; pendingOrders: number; startedAt: number }
  | { type: 'prompt'; system: string; instruction: string }
  // 下一段开场白进了历史，排在第 call 次调用之前
  | { type: 'stage'; n: number; call: number; instruction: string }
  | { type: 'model_start'; call: number }
  | { type: 'token'; call: number; text: string }
  // text 是这次调用的整段文本
  | { type: 'model_end'; call: number; text: string; toolCalls: WakeToolCall[] }
  | { type: 'tool_result'; call: number; id: string; name: string; status: WakeToolStatus; preview: string }
  // 决策行已落库后发
  | { type: 'run_end'; status: 'OK' | 'ERROR'; error: string | null; equity: number; latencyMs: number; modelCalls: number; totalTokens: number | null; decisionId: number };

/** 创建/改配置入参 */
export interface TraderUpsertRequest {
  name: string;
  symbols: string;
  intervalCode: string;
  customPrompt: string | null;
  /** 端点库里的一条（AI 页模型配置维护），null=跟随用户默认端点 */
  llmEndpointId: number | null;
  /** 用 agy 跑时的模型名，null=走端点。只有管理员设得上，同时只给一只 trader */
  agyModel: string | null;
  spec: TraderSpec;
  alertEnabled: boolean;
  alertThresholdMult: number;
  /** 权益回落警报的比例%，null=不启用 */
  equityDropPct: number | null;
  reviewEnabled: boolean;
  learnedRestrictionHold: boolean;
  /** 联网搜索开关；所选端点没开联网搜索的，后端存 false（用 agy 跑的不看端点） */
  webSearchEnabled: boolean;
  /** 唤醒时段 "HH:mm-HH:mm"（新加坡时间），null=全天 */
  wakeWindow: string | null;
}

/** 重要快讯（BlockBeats 缓存透传，plain 为脱 HTML 纯文本） */
// ========== 留言板与通知 ==========

/** 留言板评论。只有两层：rootId 为空是根评论，非空是该根评论下的子评论。 */
export interface CommentItem {
  id: number;
  userId: number;
  username: string;
  avatar?: string;
  rootId?: number;
  replyToUserId?: number;
  /** 子评论展示"回复 @xxx"用 */
  replyToUsername?: string;
  content: string;
  likeCount: number;
  dislikeCount: number;
  /** 已对本条表过态（赞踩共用一次机会），true 时两个按钮都置灰。未登录恒 false */
  voted: boolean;
  /** 根评论专用：子评论总数。列表接口只带前 2 条预览，靠它判断要不要出"查看全部" */
  childCount: number;
  children?: CommentItem[];
  /** 非空即编辑过，显示"已编辑"。自删不写此字段，占位符不会被标成已编辑 */
  updatedAt?: string;
  /** 作者自删的占位符：正文已被覆盖，不能再编辑，但照常可赞可回复 */
  selfDeleted?: boolean;
  createdAt: string;
}

/** 通知条目。前端按 type+commentId 分组合并展示，后端每次事件只管插一行。 */
/** 评论类通知的 type */
export type CommentNotifType = 1 | 2;
/** 交易类通知的 type：3逐仓强平 4止损 5止盈 6全仓爆仓 */
export type TradeNotifType = 3 | 4 | 5 | 6;

export interface NotificationItem {
  id: number;
  /** 1赞 2回复 3逐仓强平 4止损 5止盈 6全仓爆仓 */
  type: CommentNotifType | TradeNotifType;
  isRead: boolean;
  createdAt: string;

  // ---- 评论类专属（交易类为 null）----
  /** 点击跳转目标：赞=自己被赞那条，回复=对方那条回复 */
  commentId: number | null;
  actorId: number | null;
  actorName: string | null;

  // ---- 交易类专属（评论类为 null）----
  /** 全仓爆仓跨多币种，为 null */
  symbol: string | null;
  side: 'LONG' | 'SHORT' | null;
  /** 平掉的数量；type=6 时是"爆掉的仓位数" */
  quantity: number | null;
  /** 触发价；全仓爆仓为 null */
  price: number | null;
  /** 已实现盈亏；type=6 时是净结算额 */
  pnl: number | null;
}

// ==================== 资金账单 ====================

/** 账本钱包维度。前五个对应 user 表的资金列；POSITION_MARGIN 记的是仓位保证金 */
export type LedgerWallet =
  | 'BALANCE' | 'FROZEN' | 'GAME' | 'LOAN_PRINCIPAL' | 'LOAN_INTEREST' | 'POSITION_MARGIN';

export interface LedgerEntry {
  id: number;
  userId: number;
  wallet: LedgerWallet;
  /** 枚举名，筛选参数传的就是它 */
  bizType: string;
  /** 中文说法，后端平铺下来的，前端不再维护一份映射 */
  bizTypeLabel: string;
  /** 变动额，有符号，正入负出 */
  delta: number;
  /** 该钱包变动后余额 */
  balanceAfter: number;
  /** delta 中含的手续费；仅费与本金同条 SQL 时才有 */
  fee: number | null;
  refType: string | null;
  refId: number | null;
  symbol: string | null;
  remark: string | null;
  createdAt: string;
}

/** 筛选下拉选项，取自后端枚举，避免前端硬编码一份中文映射 */
export interface LedgerBizTypeOption {
  name: string;
  label: string;
  group: string;
}

// ==================== 排行榜用户详情 ====================

/** 详情页的一条持仓。现货与合约共用一个形状，合约专属字段在现货行上为 null */
export interface ProfilePosition {
  symbol: string;
  quantity: number;
  /** 现货=持仓均价，合约=开仓均价 */
  entryPrice: number;
  /** 现货=现价，合约=标记价；取不到价时为 null */
  currentPrice: number | null;
  /** 现货=市值，合约=保证金+未实现盈亏；缺价时为 null */
  value: number | null;
  /** 现货=浮动盈亏，合约=未实现盈亏；缺价时为 null */
  profit: number | null;
  side: 'LONG' | 'SHORT' | null;
  leverage: number | null;
  marginMode: 'CROSS' | 'ISOLATED' | null;
}

export interface UserProfile {
  /** 榜单行原样复用，口径与排行榜完全一致 */
  summary: RankingItem;
  spotPositions: ProfilePosition[];
  futuresPositions: ProfilePosition[];
}

// ==================== 全站成交记录（匿名） ====================

export interface PublicTrade {
  /** SPOT=现货/bStock（共用现货引擎），FUTURES=永续合约 */
  kind: 'SPOT' | 'FUTURES';
  tradeId: number;
  /** 稳定假名，如 "a3f2c1"。同一用户恒定，但反推不回是谁 */
  alias: string;
  /** 策略账户（quant-*）下的单，是机器人不是人 */
  isAi: boolean;
  symbol: string;
  /** 现货 BUY/SELL；合约 OPEN_LONG/OPEN_SHORT/CLOSE_LONG/CLOSE_SHORT */
  orderSide: string;
  quantity: number;
  filledPrice: number;
  filledAmount: number;
  createdAt: string;
}

// ==================== 可视化回测页 ====================

export interface BacktestTaskStatus {
  taskId: string;
  state: 'QUEUED' | 'RUNNING' | 'DONE' | 'FAILED';
  strategyId: string;
  symbol: string;
  barsDone: number;
  totalBars: number;
  warmupBars: number;
  error: string | null;
  /** 排队第几位；非 QUEUED 恒 0 */
  queuePos: number;
}

/** 手动复盘数据源：本地 5m K 线覆盖范围（随机盲测在此区间抽起点） */
export interface ReplayCoverage {
  symbol: string;
  earliestMs: number;
  latestMs: number;
}

/** 本地历史 K 线区间拉取：rows = [openTime, open, high, low, close, volume] */
export interface HistoryKlinesPayload {
  total: number;
  rows: number[][];
}

/**
 * 复盘 AI 教练请求（对应后端 ReplayCoachRequest）。时间一律是格式化好的标签：
 * 盲测局只给 "D2 14:30" 相对标签，真实日期不能经这条通道泄露给模型。
 */
export interface ReplayCoachRequest {
  mode: 'HINT' | 'REVIEW';
  /** 用哪条 BYOK 端点（复盘配置台从端点库下拉选），缺省=用户默认端点 */
  endpointId?: number;
  symbol: string;
  intervalMin: number;
  blind: boolean;
  /** 复盘段首根的时间标签（更早的 K 线是开局上下文） */
  startAt?: string;
  bars: { t: string; o: number; h: number; l: number; c: number; v: number }[];
  /** 当前权益（HINT）：浮盈亏占权益多少才说得清仓位风险 */
  equity?: number;
  /** leverage=有效杠杆（加仓换档会成小数） */
  positions?: { side: 'LONG' | 'SHORT'; qty: number; entryPrice: number; leverage: number; unrealizedPnl: number }[];
  trades?: {
    side: 'LONG' | 'SHORT'; qty: number; leverage: number; entryPrice: number; exitPrice: number; pnl: number;
    openAt: string; closeAt: string; reason: string; partial: boolean;
  }[];
  stats?: {
    totalTrades: number; wins: number; losses: number; netProfit: number; returnPct: number;
    maxDrawdownPct: number; totalFees: number; initialBalance: number; finalEquity: number;
  };
}

/** 复盘 AI 教练 SSE 事件（工作台协议的子集） */
export type ReplayCoachEvent =
  | { type: 'token'; text: string }
  | { type: 'done'; answer: string }
  | { type: 'error'; message: string };

/** 工作记录事件：seq=任务内游标（=事件表下标），type 见后端 BacktestListener 常量 */
export interface BacktestEvent {
  seq: number;
  barTimeMs: number;
  type: string;
  data: Record<string, unknown>;
}

export interface BacktestEventsPage {
  events: BacktestEvent[];
  nextAfter: number;
  state: string;
}

/** K线分段：rows = [openTime, open, high, low, close, volume]（含预热段） */
export interface BacktestKlinesPage {
  total: number;
  offset: number;
  rows: number[][];
}

export interface BacktestSummary {
  totalTrades: number;
  wins: number;
  losses: number;
  winRate: number;
  profitFactor: number;
  netProfit: number;
  totalFees: number;
  sharpeRatio: number;
  maxDrawdownPct: number;
  avgHoldBars: number;
  avgR: number;
  returnPct: number;
  finalEquity: number;
}

export interface BacktestTrade {
  /** 对应 klines 下标（含预热段偏移），图表 marker 直接定位 */
  openBarIndex: number;
  closeBarIndex: number;
  openTime: number;
  closeTime: number;
  side: 'LONG' | 'SHORT';
  entryPrice: number;
  exitPrice: number;
  quantity: number;
  leverage: number;
  pnl: number;
  fee: number;
  rMultiple: number | null;
  exitReason: string;
  maxFavorableR: number | null;
  maxAdverseR: number | null;
}

export interface BacktestResultPayload {
  taskId: string;
  strategyId: string;
  symbol: string;
  warmupBars: number;
  summary: BacktestSummary;
  trades: BacktestTrade[];
  /** 降采样权益曲线：[closeTimeMs, equity] */
  equity: [number, number][];
}

// ========== 提示词生成（agent，/api/ai/prompt-gen） ==========

/** 一张题卡：一个推荐项 + 几个其他选项，用户也能自己填；required=必问题，没有跳过 */
export interface PromptGenQuestion {
  key: string;
  question: string;
  recommended: string;
  reason: string;
  options: string[];
  required: boolean;
}

/**
 * 对话里的一条：agent / user 只有 text，question 带题和回答（还没答是 null），version 只有版本号；
 * tool 是 agent 读了一次数据，text 是工具名、args 是参数
 */
export interface PromptGenItem {
  type: 'agent' | 'user' | 'question' | 'version' | 'tool';
  text: string | null;
  question: PromptGenQuestion | null;
  answer: string | null;
  no: number | null;
  args: Record<string, unknown> | null;
}

/** 一版指令：body 是正文，notes 是这版改了什么 + 做不到的写法；finalVersion=agent 认为写完了 */
export interface PromptGenVersion {
  no: number;
  body: string;
  notes: string;
  finalVersion: boolean;
}

/** 当前对话（从历史推出来）+ 最近 3 版；没开过对话时 active=false，只有 versions */
export interface PromptGenView {
  active: boolean;
  endpointId: number | null;
  /** 这段对话为哪个 trader 写；没有 trader、或那个 trader 已经删了都是 null */
  traderId: number | null;
  traderName: string | null;
  outputLang: string | null;
  items: PromptGenItem[];
  /** 还在等回答的那道题 */
  question: PromptGenQuestion | null;
  /** 当前对话里最后写出的那版 */
  currentNo: number | null;
  done: boolean;
  /** 有一轮还没跑完：这时对话停在用户这一句 */
  running: boolean;
  /** 上一轮失败的原因；没有是 null */
  failure: string | null;
  /** 新的在前 */
  versions: PromptGenVersion[];
}

/** 生成器 SSE 事件；题卡不走事件，一轮结束页面重新拉 session 拿到 */
export type PromptGenEvent =
  | { type: 'status'; stage: 'thinking' | 'reading' | 'writing' }
  | { type: 'text'; text: string }
  | { type: 'tool_calls'; calls: { name: string; args?: Record<string, unknown> }[] }
  | { type: 'draft'; text: string }
  | ({ type: 'version' } & PromptGenVersion)
  | { type: 'done' }
  | { type: 'error'; message: string };

