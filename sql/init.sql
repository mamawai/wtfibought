-- What If I Bought 数据库初始化脚本 (PostgreSQL)
-- websocket 连接失败请使用台湾或日本节点

-- ============================================
-- 0. 创建数据库（手动执行）
-- ============================================
-- CREATE DATABASE wiib ENCODING 'UTF8';

-- ============================================
-- 1. 用户表
-- ============================================
CREATE TABLE IF NOT EXISTS "user" (
    id BIGSERIAL PRIMARY KEY,
    linux_do_id VARCHAR(64) UNIQUE,
    google_id VARCHAR(255) UNIQUE,
    username VARCHAR(64) NOT NULL UNIQUE,
    avatar TEXT,
    password_hash VARCHAR(60),
    invite_code_id BIGINT,
    balance DECIMAL(18,2) NOT NULL DEFAULT 10000.00,
    frozen_balance DECIMAL(18,2) NOT NULL DEFAULT 0,
    game_balance DECIMAL(18,2) NOT NULL DEFAULT 0,
    margin_loan_principal DECIMAL(18,2) NOT NULL DEFAULT 0,
    margin_interest_accrued DECIMAL(18,2) NOT NULL DEFAULT 0,
    margin_interest_last_date DATE,
    is_bankrupt BOOLEAN NOT NULL DEFAULT FALSE,
    bankrupt_count INT NOT NULL DEFAULT 0,
    bankrupt_at TIMESTAMP,
    bankrupt_reset_date DATE,
    lang VARCHAR(8),
    muted_until TIMESTAMP,
    profile_public BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE "user" IS '用户表';
COMMENT ON COLUMN "user".id IS '主键';
COMMENT ON COLUMN "user".linux_do_id IS 'LinuxDo用户ID，OAuth登录标识（不是LinuxDo登录的用户为空）';
COMMENT ON COLUMN "user".google_id IS 'Google账号的sub，OAuth登录标识（不是Google登录的用户为空）';
COMMENT ON COLUMN "user".username IS '用户名（全局唯一，密码登录按此查人）';
COMMENT ON COLUMN "user".avatar IS '头像URL（Google头像地址可能几百上千字符，所以不限长）';
COMMENT ON COLUMN "user".password_hash IS 'BCrypt密码哈希（定长60，OAuth用户为空）';
COMMENT ON COLUMN "user".invite_code_id IS '注册用的邀请码ID（可追溯，OAuth用户为空）';
COMMENT ON COLUMN "user".balance IS '余额钱包（交易：现货/B股/合约/杠杆，全仓保证金池）';
COMMENT ON COLUMN "user".frozen_balance IS '冻结余额（限价买单冻结，属余额钱包）';
COMMENT ON COLUMN "user".game_balance IS '游戏钱包（预测市场用，与全仓风险隔离）';
COMMENT ON COLUMN "user".margin_loan_principal IS '杠杆借款本金';
COMMENT ON COLUMN "user".margin_interest_accrued IS '杠杆应计利息（未支付）';
COMMENT ON COLUMN "user".margin_interest_last_date IS '杠杆计息上次日期（用于补记）';
COMMENT ON COLUMN "user".is_bankrupt IS '是否破产（爆仓后禁用交易）';
COMMENT ON COLUMN "user".bankrupt_count IS '破产次数';
COMMENT ON COLUMN "user".bankrupt_at IS '爆仓时间';
COMMENT ON COLUMN "user".bankrupt_reset_date IS '恢复日期（当天09:00恢复）';
COMMENT ON COLUMN "user".lang IS 'agent提示词语言 zh/en（AgentLang.code），NULL=跟随中文。建号时取当时的界面语言，之后只在配置页改；界面语言在前端localStorage(wiib-lang)，两边互不影响';
COMMENT ON COLUMN "user".muted_until IS '禁言到期时间，NULL或已过期=未禁言；永久禁言存2099年。到期自动解禁，无需定时任务。重置账户不清此列，否则被禁言者可靠重置逃避处罚';
COMMENT ON COLUMN "user".profile_public IS '是否允许别人查看自己的持仓与交易历史。关掉只挡详情页，仍照常上排行榜（榜上只有总资产/收益率）';
COMMENT ON COLUMN "user".created_at IS '创建时间';
COMMENT ON COLUMN "user".updated_at IS '更新时间';

CREATE INDEX IF NOT EXISTS idx_user_bankrupt ON "user"(is_bankrupt, bankrupt_reset_date);

-- ============================================
-- 2. 邀请码表（邀请码注册模式：有码才能注册本地账号）
-- ============================================
CREATE TABLE IF NOT EXISTS invite_code (
    id BIGSERIAL PRIMARY KEY,
    code VARCHAR(32) NOT NULL UNIQUE,
    max_uses INT NOT NULL DEFAULT 1,
    used_count INT NOT NULL DEFAULT 0,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE invite_code IS '邀请码表';
COMMENT ON COLUMN invite_code.code IS '邀请码（唯一）';
COMMENT ON COLUMN invite_code.max_uses IS '最大可用次数';
COMMENT ON COLUMN invite_code.used_count IS '已用次数（注册时原子+1，防并发超用）';
COMMENT ON COLUMN invite_code.enabled IS '是否可用（作废置 FALSE）';

-- ============================================
-- 6. 加密货币持仓表
-- ============================================
CREATE TABLE IF NOT EXISTS crypto_position (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    symbol VARCHAR(20) NOT NULL,
    quantity DECIMAL(18,8) NOT NULL DEFAULT 0,
    frozen_quantity DECIMAL(18,8) NOT NULL DEFAULT 0,
    avg_cost DECIMAL(20,8) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_crypto_user_symbol UNIQUE (user_id, symbol)
);

COMMENT ON TABLE crypto_position IS '加密货币持仓表';
COMMENT ON COLUMN crypto_position.user_id IS '用户ID';
COMMENT ON COLUMN crypto_position.symbol IS '交易对（如BTCUSDT）';
COMMENT ON COLUMN crypto_position.quantity IS '可用数量';
COMMENT ON COLUMN crypto_position.frozen_quantity IS '冻结数量（限价卖单冻结）';
COMMENT ON COLUMN crypto_position.avg_cost IS '持仓成本（加权平均）';

-- ============================================
-- 7. 加密货币订单表
-- ============================================
CREATE TABLE IF NOT EXISTS crypto_order (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    symbol VARCHAR(20) NOT NULL,
    order_side VARCHAR(10) NOT NULL,
    order_type VARCHAR(10) NOT NULL,
    quantity DECIMAL(18,8) NOT NULL,
    leverage INT NOT NULL DEFAULT 1,
    limit_price DECIMAL(20,8),
    frozen_amount DECIMAL(18,2),
    filled_price DECIMAL(20,8),
    filled_amount DECIMAL(18,2),
    commission DECIMAL(18,2) DEFAULT 0,
    trigger_price DECIMAL(20,8),
    triggered_at TIMESTAMP,
    status VARCHAR(20) NOT NULL,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE crypto_order IS '加密货币订单表';
COMMENT ON COLUMN crypto_order.user_id IS '用户ID';
COMMENT ON COLUMN crypto_order.symbol IS '交易对（如BTCUSDT）';
COMMENT ON COLUMN crypto_order.order_side IS 'BUY/SELL';
COMMENT ON COLUMN crypto_order.order_type IS 'MARKET/LIMIT';
COMMENT ON COLUMN crypto_order.quantity IS '委托数量（支持小数）';
COMMENT ON COLUMN crypto_order.leverage IS '杠杆倍数（1-10）';
COMMENT ON COLUMN crypto_order.limit_price IS '限价';
COMMENT ON COLUMN crypto_order.frozen_amount IS '冻结金额（限价买单）';
COMMENT ON COLUMN crypto_order.filled_price IS '成交价格';
COMMENT ON COLUMN crypto_order.filled_amount IS '成交金额';
COMMENT ON COLUMN crypto_order.commission IS '手续费';
COMMENT ON COLUMN crypto_order.trigger_price IS '触发价格';
COMMENT ON COLUMN crypto_order.triggered_at IS '触发时间';
COMMENT ON COLUMN crypto_order.status IS 'PENDING/TRIGGERED/FILLED/CANCELLED；早期还有少量 EXPIRED';

CREATE INDEX IF NOT EXISTS idx_crypto_order_user ON crypto_order(user_id);
CREATE INDEX IF NOT EXISTS idx_crypto_order_status ON crypto_order(status, order_type);
CREATE INDEX IF NOT EXISTS idx_crypto_order_symbol ON crypto_order(symbol, status);

-- ============================================
-- 9. 永续合约仓位表
-- ============================================
CREATE TABLE IF NOT EXISTS futures_position (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    symbol VARCHAR(20) NOT NULL,
    side VARCHAR(5) NOT NULL,
    margin_mode VARCHAR(8) NOT NULL DEFAULT 'ISOLATED',
    leverage INT NOT NULL,
    quantity DECIMAL(18,8) NOT NULL,
    entry_price DECIMAL(20,8) NOT NULL,
    margin DECIMAL(18,2) NOT NULL,
    funding_fee_total DECIMAL(18,2) NOT NULL DEFAULT 0,
    stop_losses JSONB,
    take_profits JSONB,
    status VARCHAR(12) NOT NULL DEFAULT 'OPEN',
    closed_price DECIMAL(20,8),
    closed_pnl DECIMAL(18,2),
    memo VARCHAR(32),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE futures_position IS '永续合约仓位表';
COMMENT ON COLUMN futures_position.user_id IS '用户ID';
COMMENT ON COLUMN futures_position.symbol IS '交易对（如BTCUSDT）';
COMMENT ON COLUMN futures_position.side IS '方向：LONG/SHORT';
COMMENT ON COLUMN futures_position.margin_mode IS '保证金模式：ISOLATED逐仓(margin=划扣的仓位保证金) CROSS全仓(margin=占用的起始保证金,钱仍在余额钱包)';
COMMENT ON COLUMN futures_position.leverage IS '杠杆倍数';
COMMENT ON COLUMN futures_position.quantity IS '数量';
COMMENT ON COLUMN futures_position.entry_price IS '开仓价';
COMMENT ON COLUMN futures_position.margin IS '保证金：逐仓=实划金额 全仓=起始保证金占用额';
COMMENT ON COLUMN futures_position.funding_fee_total IS '累计资金费率';
COMMENT ON COLUMN futures_position.stop_losses IS '止损列表(JSONB)';
COMMENT ON COLUMN futures_position.take_profits IS '止盈列表(JSONB)';
COMMENT ON COLUMN futures_position.status IS '状态：OPEN/CLOSED/LIQUIDATED';
COMMENT ON COLUMN futures_position.closed_price IS '平仓价';
COMMENT ON COLUMN futures_position.closed_pnl IS '平仓盈亏';
COMMENT ON COLUMN futures_position.memo IS 'AI策略标签：TREND/MEAN_REVERSION/BREAKOUT';

CREATE INDEX IF NOT EXISTS idx_fp_user_status ON futures_position(user_id, status);
CREATE INDEX IF NOT EXISTS idx_fp_symbol_status ON futures_position(symbol, status);
-- 对齐Binance双向持仓：同用户同币同向最多一张OPEN仓位（多空各一张），开仓合并的并发兜底
CREATE UNIQUE INDEX IF NOT EXISTS uq_fp_user_symbol_side_open ON futures_position(user_id, symbol, side) WHERE status = 'OPEN';

-- ============================================
-- 10. 永续合约订单表
-- ============================================
CREATE TABLE IF NOT EXISTS futures_order (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    position_id BIGINT,
    symbol VARCHAR(20) NOT NULL,
    order_side VARCHAR(15) NOT NULL,
    order_type VARCHAR(10) NOT NULL DEFAULT 'MARKET',
    margin_mode VARCHAR(8) NOT NULL DEFAULT 'ISOLATED',
    quantity DECIMAL(18,8) NOT NULL,
    leverage INT NOT NULL,
    limit_price DECIMAL(20,8),
    frozen_amount DECIMAL(18,2),
    filled_price DECIMAL(20,8),
    filled_amount DECIMAL(18,2),
    margin_amount DECIMAL(18,2),
    commission DECIMAL(18,2) DEFAULT 0,
    liquidation_fee DECIMAL(18,2),
    realized_pnl DECIMAL(18,2),
    stop_losses JSONB,
    take_profits JSONB,
    status VARCHAR(20) NOT NULL,
    group_id VARCHAR(36),
    cancel_reason VARCHAR(32),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE futures_order IS '永续合约订单表';
COMMENT ON COLUMN futures_order.group_id IS '入场订单组标识';
COMMENT ON COLUMN futures_order.cancel_reason IS '撤单原因码';
COMMENT ON COLUMN futures_order.user_id IS '用户ID';
COMMENT ON COLUMN futures_order.position_id IS '关联仓位ID';
COMMENT ON COLUMN futures_order.symbol IS '交易对';
COMMENT ON COLUMN futures_order.order_side IS '订单方向：OPEN_LONG/OPEN_SHORT/CLOSE_LONG/CLOSE_SHORT/INCREASE_LONG/INCREASE_SHORT';
COMMENT ON COLUMN futures_order.order_type IS '订单类型：MARKET/LIMIT';
COMMENT ON COLUMN futures_order.margin_mode IS '保证金模式：ISOLATED逐仓(限价单物理冻结) CROSS全仓(不冻结,计入挂单占用)';
COMMENT ON COLUMN futures_order.quantity IS '委托数量';
COMMENT ON COLUMN futures_order.leverage IS '杠杆倍数';
COMMENT ON COLUMN futures_order.limit_price IS '限价';
COMMENT ON COLUMN futures_order.frozen_amount IS '冻结金额（限价开仓冻结保证金+手续费）';
COMMENT ON COLUMN futures_order.filled_price IS '成交价格';
COMMENT ON COLUMN futures_order.filled_amount IS '成交金额';
COMMENT ON COLUMN futures_order.margin_amount IS '保证金金额';
COMMENT ON COLUMN futures_order.commission IS '手续费';
COMMENT ON COLUMN futures_order.liquidation_fee IS '强平清算费=费率×成交额，从剩余保证金里扣、扣到0为止；只有强平单有，老强平单为NULL';
COMMENT ON COLUMN futures_order.realized_pnl IS '已实现盈亏';
COMMENT ON COLUMN futures_order.stop_losses IS '止损列表(JSONB)';
COMMENT ON COLUMN futures_order.take_profits IS '止盈列表(JSONB)';
COMMENT ON COLUMN futures_order.status IS '状态：PENDING/TRIGGERED/FILLED/CANCELLED/LIQUIDATED/STOP_LOSS/TAKE_PROFIT；早期还有少量 EXPIRED';

CREATE INDEX IF NOT EXISTS idx_fo_user ON futures_order(user_id);
CREATE INDEX IF NOT EXISTS idx_fo_position ON futures_order(position_id);
CREATE INDEX IF NOT EXISTS idx_fo_symbol_status ON futures_order(symbol, status);

-- ============================================
-- 10.1 纸面单（按真单规则成交、不碰账户；AI Trader 影子单在 sim 里的那一半）
-- ============================================
CREATE TABLE IF NOT EXISTS futures_paper_order (
    id            BIGSERIAL PRIMARY KEY,
    client_key    VARCHAR(64) NOT NULL UNIQUE,
    symbol        VARCHAR(20) NOT NULL,
    side          VARCHAR(5) NOT NULL,
    quantity      NUMERIC(30,8) NOT NULL,
    limit_price   NUMERIC(20,8),
    stop_price    NUMERIC(20,8) NOT NULL,
    target_price  NUMERIC(20,8) NOT NULL,
    status        VARCHAR(10) NOT NULL,
    outcome       VARCHAR(8),
    created_at_ms BIGINT NOT NULL,
    expire_at_ms  BIGINT NOT NULL,
    entry_price   NUMERIC(20,8),
    entry_fee     NUMERIC(30,8),
    entry_maker   BOOLEAN,
    filled_at_ms  BIGINT,
    exit_price    NUMERIC(20,8),
    exit_fee      NUMERIC(30,8),
    closed_at_ms  BIGINT,
    funding_total NUMERIC(30,8) NOT NULL DEFAULT 0,
    attempts      INT NOT NULL DEFAULT 0,
    created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_fpo_status_symbol ON futures_paper_order (status, symbol);
COMMENT ON TABLE futures_paper_order IS '纸面单：按真单的规则成交（市价按盘口、限价挂着严格穿过、止损止盈摸到按盘口），收手续费和资金费，但不碰任何账户；AI Trader 的影子单在 sim 里的那一半，sim 不认识 trader';
COMMENT ON COLUMN futures_paper_order.client_key IS '调用方给的幂等键：shadow-{影子单行号}';
COMMENT ON COLUMN futures_paper_order.status IS 'PENDING限价挂着/OPEN已成交/CLOSED已平/UNFILLED到期没成交/NO_DATA恢复时K线一直拉不齐';
COMMENT ON COLUMN futures_paper_order.outcome IS 'CLOSED时：STOP止损/TARGET目标/EXPIRED到期按盘口市价平';
COMMENT ON COLUMN futures_paper_order.created_at_ms IS '记下的时刻ms';
COMMENT ON COLUMN futures_paper_order.expire_at_ms IS '到期时刻ms：记下的时刻加建单时定的时长（不给是24小时）';
COMMENT ON COLUMN futures_paper_order.entry_maker IS '入场按挂单费率收：限价挂着被穿过成交的是，现价入场、挂上就吃到的不是';
COMMENT ON COLUMN futures_paper_order.filled_at_ms IS '成交时刻ms：触发它的那一格行情的时刻';
COMMENT ON COLUMN futures_paper_order.closed_at_ms IS '结束时刻ms：触发止损止盈的那一格行情的时刻，到期和没成交是到期时刻';
COMMENT ON COLUMN futures_paper_order.funding_total IS '资金费累计，付为正、收为负，8位小数';
COMMENT ON COLUMN futures_paper_order.attempts IS '恢复时拉1m K线没拉齐的次数';

-- ============================================
-- 10.2 资金费按期结算：每期一行，到点快照谁拿着，费率出来按快照收
-- ============================================
CREATE TABLE IF NOT EXISTS futures_funding_period (
    id           BIGSERIAL PRIMARY KEY,
    symbol       VARCHAR(20) NOT NULL,
    funding_time BIGINT NOT NULL,
    status       VARCHAR(16) NOT NULL,
    rate         NUMERIC(20,10),
    mark_price   NUMERIC(20,8),
    attempts     INT NOT NULL DEFAULT 0,
    created_at   TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at   TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_ffp_symbol_time UNIQUE (symbol, funding_time)
);
CREATE INDEX IF NOT EXISTS idx_ffp_status ON futures_funding_period (status, funding_time);
COMMENT ON TABLE futures_funding_period IS '资金费的一期：每个币每个结算时刻一行，按 feed 写的下次结算时刻每分钟对表记下；到点快照谁拿着，币安公布费率后按快照收';
COMMENT ON COLUMN futures_funding_period.funding_time IS '结算时刻ms（feed 给的下次结算时刻）';
COMMENT ON COLUMN futures_funding_period.status IS 'SCHEDULED已定/SNAPSHOT已快照等费率/CHARGED收完/SKIPPED_DOWNTIME过点超过1分钟才处理（停机）不收/CANCELLED币安改了结算间隔这一期没了/NO_RECORD币安没有这一期的记录';
COMMENT ON COLUMN futures_funding_period.rate IS '这一期的实际费率（币安结算记录）';
COMMENT ON COLUMN futures_funding_period.mark_price IS '结算时的标记价（币安结算记录）';
COMMENT ON COLUMN futures_funding_period.attempts IS '取费率记录的次数';

CREATE TABLE IF NOT EXISTS futures_funding_holding (
    id          BIGSERIAL PRIMARY KEY,
    period_id   BIGINT NOT NULL,
    holder_type VARCHAR(8) NOT NULL,
    holder_id   BIGINT NOT NULL,
    user_id     BIGINT,
    side        VARCHAR(5) NOT NULL,
    quantity    NUMERIC(30,8) NOT NULL,
    status      VARCHAR(8) NOT NULL DEFAULT 'PENDING',
    amount      NUMERIC(30,8),
    created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_ffh_period_holder UNIQUE (period_id, holder_type, holder_id)
);
CREATE INDEX IF NOT EXISTS idx_ffh_holder ON futures_funding_holding (holder_type, holder_id, status);
CREATE INDEX IF NOT EXISTS idx_ffh_user ON futures_funding_holding (user_id);
COMMENT ON TABLE futures_funding_holding IS '资金费快照：结算那一刻谁拿着、拿多少，一个持有者一行；按这一行收，收过就改 CHARGED，不重收';
COMMENT ON COLUMN futures_funding_holding.holder_type IS 'POSITION真单仓位/PAPER纸面单';
COMMENT ON COLUMN futures_funding_holding.user_id IS '真单仓位的用户；纸面单为NULL';
COMMENT ON COLUMN futures_funding_holding.quantity IS '结算那一刻的数量';
COMMENT ON COLUMN futures_funding_holding.status IS 'PENDING还没收/CHARGED收过了';
COMMENT ON COLUMN futures_funding_holding.amount IS '实际扣到（正）或收到（负）的数；已平仓位余额不够时只扣到零';

-- ============================================
-- 12. BTC 5min 涨跌预测回合表
-- ============================================
CREATE TABLE IF NOT EXISTS prediction_round (
    id BIGSERIAL PRIMARY KEY,
    window_start BIGINT NOT NULL UNIQUE,
    start_price NUMERIC(20, 8),
    end_price NUMERIC(20, 8),
    outcome VARCHAR(10),
    status VARCHAR(20) DEFAULT 'OPEN',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE prediction_round IS 'BTC 5min涨跌预测回合';
COMMENT ON COLUMN prediction_round.window_start IS '窗口起始时间戳(秒)';
COMMENT ON COLUMN prediction_round.start_price IS '起始BTC价格(Chainlink，Polymarket 官方 openPrice)';
COMMENT ON COLUMN prediction_round.end_price IS '结束BTC价格(窗口末 60 秒 Chainlink TWAP，Polymarket 官方 closePrice)';
COMMENT ON COLUMN prediction_round.outcome IS '结果：UP/DOWN/VOID（相等判 UP 与 Polymarket 一致；VOID=取不到收盘价作废，注单退本金；DRAW 只在旧规则历史行里有）';
COMMENT ON COLUMN prediction_round.status IS '状态：OPEN/LOCKED/SETTLED';

-- ============================================
-- 13. BTC 5min 涨跌预测下注表
-- ============================================
CREATE TABLE IF NOT EXISTS prediction_bet (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    round_id BIGINT NOT NULL,
    side VARCHAR(10) NOT NULL,
    contracts NUMERIC(20, 4) NOT NULL,
    cost NUMERIC(20, 4) NOT NULL,
    buy_fee NUMERIC(20, 4) NOT NULL DEFAULT 0,
    avg_price NUMERIC(10, 4) NOT NULL,
    payout NUMERIC(20, 4),
    window_start BIGINT NOT NULL,
    status VARCHAR(20) DEFAULT 'ACTIVE',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE prediction_bet IS 'BTC 5min涨跌预测下注';
COMMENT ON COLUMN prediction_bet.user_id IS '用户ID';
COMMENT ON COLUMN prediction_bet.round_id IS '回合ID';
COMMENT ON COLUMN prediction_bet.side IS '方向：UP/DOWN';
COMMENT ON COLUMN prediction_bet.contracts IS '合约数量';
COMMENT ON COLUMN prediction_bet.cost IS '购买成本';
COMMENT ON COLUMN prediction_bet.buy_fee IS '买入手续费，cost 之外另扣；部分卖出时按份数拆到卖出那行';
COMMENT ON COLUMN prediction_bet.avg_price IS '平均买入价';
COMMENT ON COLUMN prediction_bet.payout IS '结算赔付';
COMMENT ON COLUMN prediction_bet.window_start IS '窗口起始时间戳(秒)';
COMMENT ON COLUMN prediction_bet.status IS '状态：ACTIVE/WON/LOST/DRAW/SOLD/CANCELLED';

CREATE INDEX IF NOT EXISTS idx_pred_bet_round ON prediction_bet(round_id, status);
CREATE INDEX IF NOT EXISTS idx_pred_bet_user ON prediction_bet(user_id, created_at DESC);

-- ============================================
-- 14. 用户资产每日快照
-- ============================================
CREATE TABLE IF NOT EXISTS user_asset_snapshot (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    snapshot_date DATE NOT NULL,
    total_assets DECIMAL(18,2) NOT NULL,
    profit DECIMAL(18,2) NOT NULL,
    profit_pct DECIMAL(10,4) NOT NULL,
    -- 四分类盈亏：bStock / crypto(现货+合约) / 大宗商品(金油) / 预测
    bstock_profit DECIMAL(18,2) NOT NULL DEFAULT 0,
    crypto_profit DECIMAL(18,2) NOT NULL DEFAULT 0,
    commodity_profit DECIMAL(18,2) NOT NULL DEFAULT 0,
    prediction_profit DECIMAL(18,2) NOT NULL DEFAULT 0,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_snapshot_user_date UNIQUE (user_id, snapshot_date)
);

COMMENT ON TABLE user_asset_snapshot IS '用户资产每日快照';

-- ============================================
-- 15. 爆仓记录（Binance WS @forceOrder 推送）
-- ============================================
CREATE TABLE IF NOT EXISTS force_order (
    id              BIGSERIAL       PRIMARY KEY,
    symbol          VARCHAR(20)     NOT NULL,
    side            VARCHAR(10)     NOT NULL,
    price           DECIMAL(20,8)   NOT NULL,
    avg_price       DECIMAL(20,8)   NOT NULL,
    quantity        DECIMAL(18,8)   NOT NULL,
    amount          DECIMAL(18,2)   NOT NULL,
    status          VARCHAR(20)     NOT NULL DEFAULT 'FILLED',
    trade_time      TIMESTAMP       NOT NULL,
    created_at      TIMESTAMP       DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE force_order IS 'Binance合约强平记录';
COMMENT ON COLUMN force_order.side IS 'SELL=多头被强平, BUY=空头被强平';
COMMENT ON COLUMN force_order.price IS '强平委托价';
COMMENT ON COLUMN force_order.avg_price IS '成交均价';
COMMENT ON COLUMN force_order.amount IS '爆仓金额(avg_price * quantity)';

CREATE INDEX IF NOT EXISTS idx_fo_symbol_time ON force_order(symbol, trade_time DESC);
-- 首页"最新一条强平"卡片直取首行，代价与表大小无关
CREATE INDEX IF NOT EXISTS idx_fo_time ON force_order(trade_time DESC);

-- ============================================
-- 16. 策略运行时信号记录（实盘信号复盘）
-- ============================================
CREATE TABLE IF NOT EXISTS strategy_signal (
    id                BIGSERIAL       PRIMARY KEY,
    strategy_id       VARCHAR(32)     NOT NULL,
    symbol            VARCHAR(20)     NOT NULL,
    side              VARCHAR(8)      NOT NULL,
    mode              VARCHAR(8)      NOT NULL DEFAULT 'LIVE',
    entry_ref_price   DECIMAL(20,8)   NOT NULL,
    stop_loss         DECIMAL(20,8)   NOT NULL,
    take_profit       DECIMAL(20,8),
    score             DECIMAL(10,4),
    reason            TEXT,
    leg_tags          TEXT,
    bar_close_time    BIGINT          NOT NULL,
    created_at        TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_strategy_signal UNIQUE (strategy_id, symbol, bar_close_time)
);
COMMENT ON TABLE strategy_signal IS '策略实盘信号记录';
COMMENT ON COLUMN strategy_signal.mode IS 'LIVE；保留字段用于兼容与审计';
COMMENT ON COLUMN strategy_signal.entry_ref_price IS '信号参考价(确认bar收盘)';
COMMENT ON COLUMN strategy_signal.leg_tags IS 'live确认腿判定，如liq_cascade=PASS';
COMMENT ON COLUMN strategy_signal.take_profit IS '固定止盈价；TURTLE类通道出场策略无固定TP，为NULL';

CREATE INDEX IF NOT EXISTS idx_strategy_signal_symbol_time ON strategy_signal(symbol, bar_close_time DESC);

-- ============================================
-- 17. AI 运行时配置表（API Key 管理，支持多条）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_runtime_config (
    id BIGSERIAL PRIMARY KEY,
    config_name VARCHAR(32) NOT NULL,
    api_key VARCHAR(512) NOT NULL,
    base_url VARCHAR(512) NOT NULL,
    model VARCHAR(128),
    reasoning_effort VARCHAR(16),
    api_protocol VARCHAR(16) NOT NULL DEFAULT 'openai',
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE ai_runtime_config IS 'LLM配置（一条=一个具体LLM：key+baseUrl+model+思考档位，支持多条）';
COMMENT ON COLUMN ai_runtime_config.config_name IS '配置名称，如 OpenAI、DeepSeek';
COMMENT ON COLUMN ai_runtime_config.api_key IS 'API Key';
COMMENT ON COLUMN ai_runtime_config.base_url IS 'OpenAI Compatible Base URL（不含/v1后缀，quant/sim 均自拼 /v1/chat/completions）';
COMMENT ON COLUMN ai_runtime_config.model IS '该LLM的模型名（功能位切到此配置即用此模型）';
COMMENT ON COLUMN ai_runtime_config.reasoning_effort IS '思考档位，任意上游认的值（none/low/medium/high/xhigh…），NULL=不传走模型默认；同模型要深浅两档就建两条配置分给不同功能位';
COMMENT ON COLUMN ai_runtime_config.api_protocol IS '上游协议：openai=/v1/chat/completions，responses=/v1/responses，anthropic=/v1/messages，gemini=/v1beta/models/{model}:streamGenerateContent';
COMMENT ON COLUMN ai_runtime_config.enabled IS '是否启用';

-- ============================================
-- 18. 功能位分配表（功能位→LLM配置的指针，更换LLM=改config_id）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_model_assignment (
    id BIGSERIAL PRIMARY KEY,
    function_name VARCHAR(32) NOT NULL,
    config_id BIGINT NOT NULL,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_ai_ma_function UNIQUE (function_name)
);

COMMENT ON TABLE ai_model_assignment IS '功能位→LLM配置指针（模型名归属ai_runtime_config）';
COMMENT ON COLUMN ai_model_assignment.function_name IS '功能名称，白名单见AiFunctions，现只有news-translation（快讯后台批量译英文）及其可空备用位news-translation-fallback（主位出错才调）；面向用户的功能位已全量BYOK，behavior等残行是孤儿不影响使用';
COMMENT ON COLUMN ai_model_assignment.config_id IS '关联ai_runtime_config.id';

-- ============================================
-- 19. 回测/评估用 5m 基础 K 线落库（research，可复现）
-- ============================================
CREATE TABLE IF NOT EXISTS kline_history (
    id            BIGSERIAL PRIMARY KEY,
    symbol        VARCHAR(32)   NOT NULL,
    interval_code VARCHAR(8)    NOT NULL,
    open_time     BIGINT        NOT NULL,
    close_time    BIGINT        NOT NULL,
    open          NUMERIC(20,8) NOT NULL,
    high          NUMERIC(20,8) NOT NULL,
    low           NUMERIC(20,8) NOT NULL,
    close         NUMERIC(20,8) NOT NULL,
    volume        NUMERIC(30,8) NOT NULL,
    created_at    TIMESTAMP     NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_kline_symbol_interval_opentime UNIQUE (symbol, interval_code, open_time)
);
CREATE INDEX IF NOT EXISTS idx_kline_symbol_time ON kline_history (symbol, interval_code, open_time);

-- ============================================
-- 20. 深研判（工作台对话触发，Bull∥Bear→Judge 产物）
-- ============================================
CREATE TABLE IF NOT EXISTS quant_deep_analysis (
    id              BIGSERIAL PRIMARY KEY,
    symbol          VARCHAR(20) NOT NULL,
    close_time      BIGINT NOT NULL,
    trigger_source  VARCHAR(20),
    narrative       TEXT,
    scenarios_json  JSONB,
    no_direction    BOOLEAN DEFAULT FALSE,
    invalidation    TEXT,
    bull_argument   TEXT,
    bear_argument   TEXT,
    judge_reasoning TEXT,
    news_context    TEXT,
    created_at      TIMESTAMP NOT NULL DEFAULT NOW()
);
CREATE INDEX IF NOT EXISTS idx_quant_deep_analysis_query ON quant_deep_analysis (symbol, close_time DESC);
COMMENT ON TABLE quant_deep_analysis IS '深研判:研判叙事+情景分布+失效条件+无方向态;定时轨下线后唯一入口=工作台对话(HITL确认后跑)';

-- ============================================
-- 21. 叙事对账（Judge三情景概率到期对答案，判定界对账时现算）
-- ============================================
CREATE TABLE IF NOT EXISTS quant_narrative_verification (
    id                  BIGSERIAL PRIMARY KEY,
    analysis_id         BIGINT NOT NULL,
    symbol              VARCHAR(20) NOT NULL,
    close_time          BIGINT NOT NULL,
    horizon             VARCHAR(4) NOT NULL,
    bull_pct            INT,
    range_pct           INT,
    bear_pct            INT,
    no_direction        BOOLEAN,
    range_cut_bps       INT,
    realized_return_bps INT,
    actual_scenario     VARCHAR(8),
    predicted_scenario  VARCHAR(8),
    scenario_hit        BOOLEAN,
    brier               DOUBLE PRECISION,
    status              VARCHAR(16) NOT NULL,
    verified_at         TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_quant_narrative_verification UNIQUE (analysis_id)
);
CREATE INDEX IF NOT EXISTS idx_quant_narrative_verification_query ON quant_narrative_verification (symbol, close_time DESC);
COMMENT ON TABLE quant_narrative_verification IS '叙事对账:Judge三情景概率12h到期后对真实走势打分(Brier,均匀基线2/3)——研判有战绩才知道准不准';
COMMENT ON COLUMN quant_narrative_verification.range_cut_bps IS '实际情景判定界=研判时点前90天|H12收益|下三分位(基率≈1/3均分);对账时从K线现算,只用closeTime前数据保PIT';
COMMENT ON COLUMN quant_narrative_verification.status IS 'VERIFIED=已对账/SKIPPED=不可对账(缺档界或情景损坏或K线缺口超宽限)';

-- ============================================
-- 22. 工作台对话历史（展示用；续聊上下文走 workbench_chat_context）
-- ============================================
CREATE TABLE IF NOT EXISTS workbench_chat_message (
    id          BIGSERIAL PRIMARY KEY,
    session_id  VARCHAR(80) NOT NULL,
    user_id     BIGINT NOT NULL,
    role        VARCHAR(10) NOT NULL,
    content     TEXT NOT NULL,
    -- 下面 7 列只有 assistant 行有值：这一轮用的端点、烧的 token、花的时间，随答案一起落库
    -- 200 是按上界算的：端点名上限 32 + 分隔符 3 + user_llm_endpoint.model 的 128。
    -- 装不下不是丢一列而是丢一整条答案——插入抛异常被 ChatHistoryService 的 catch 吞掉
    model_label VARCHAR(200),
    model_calls INT,
    prompt_tokens BIGINT,
    completion_tokens BIGINT,
    total_tokens BIGINT,
    cached_tokens BIGINT,
    latency_ms  INT,
    -- 这一轮联网搜索的来源 [{url,title}]，只有搜过的 assistant 行有值
    sources     JSONB,
    -- 这一轮的过程事件（阶段/工具调用/搜索/子运行），和推给前端的 SSE 帧同形，只有 assistant 行有值
    steps       JSONB,
    -- 这一轮结束时的上下文用量（对话框底栏计量条），只有正常作答的 assistant 行有值
    context_tokens    BIGINT,
    context_window    INT,
    context_estimated BOOLEAN,
    created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_wb_chat_session ON workbench_chat_message (session_id, id);
CREATE INDEX IF NOT EXISTS idx_wb_chat_user ON workbench_chat_message (user_id, id DESC);
COMMENT ON TABLE workbench_chat_message IS '工作台对话历史(展示用):user/assistant按会话落库,session_id与workbench_chat_context同值';
COMMENT ON COLUMN workbench_chat_message.model_label IS '这一轮用的对话主模型:端点名 · 模型名(与LlmEndpointSelect展示口径一致)';
COMMENT ON COLUMN workbench_chat_message.total_tokens IS '本轮主agent与整理上下文的模型调用token合计(后台子运行另记账,不在内);NULL=上游端点没返回usage或本轮被中断账不可信,不是0';
COMMENT ON COLUMN workbench_chat_message.cached_tokens IS 'prompt_tokens里命中提示缓存的那部分;NULL=没命中或上游端点没报';
COMMENT ON COLUMN workbench_chat_message.latency_ms IS '本轮墙钟耗时:准入与建叶子之后开跑起算;比[TurnMetrics]日志多一帧session与user行落库';
COMMENT ON COLUMN workbench_chat_message.sources IS '这一轮联网搜索搜到/引用的来源 [{url,title}],按url去重;答案底部展示;没搜过或老数据为NULL';
COMMENT ON COLUMN workbench_chat_message.steps IS '这一轮的过程事件数组[{type,...}](阶段/工具调用/搜索/子运行),与SSE帧同形;重开历史时前端据它重建过程轨;老数据与user行为NULL';
COMMENT ON COLUMN workbench_chat_message.context_tokens IS '这一轮结束时的上下文用量(token):最后一次模型调用的输入+输出,上游没报就按字数估;给对话框底栏计量条用;中断的轮与老数据为NULL';
COMMENT ON COLUMN workbench_chat_message.context_window IS '这一轮时对话主模型端点配的上下文窗口(token)';
COMMENT ON COLUMN workbench_chat_message.context_estimated IS 'TRUE=上游没报用量,context_tokens是按字数估的(界面显示约数)';

-- ============================================
-- 23. 工作台会话模型侧上下文（续聊主链；一会话一行整体替换）
-- ============================================
-- 续聊只消费最新一份：每轮对话结束用主 agent 循环的终态整体覆盖
CREATE TABLE IF NOT EXISTS workbench_chat_context (
    session_id  VARCHAR(80) PRIMARY KEY,
    user_id     BIGINT NOT NULL,
    state       BYTEA NOT NULL,
    updated_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE workbench_chat_context IS '工作台会话模型侧上下文:完整消息历史(含工具配对/整理摘要/子运行报告),每轮结束整体替换;删会话随展示表一并清';
COMMENT ON COLUMN workbench_chat_context.state IS '裸JSON {"messages":[...]}(Jackson,ChatContextCodec写),保Spring AI Message多态与tool_call配对往返无损;老行是Java对象流包JSON,读时兼容,下一轮整体覆盖后自然换成新格式';

-- ============================================
-- 24. 快讯存档（首页快讯卡 + 事件研究数据积累）
-- ============================================
-- 采集轨独立于 NewsCache 懒加载：定时经缓存拉 BlockBeats（共享额度窗），新条目先存中文，轻模型随后补译英文回填。
-- BlockBeats 免费额度一次性不回血，采集节奏见 application.yml 的 news.collect
CREATE TABLE IF NOT EXISTS news_event (
    id               BIGSERIAL PRIMARY KEY,
    source_id        BIGINT NOT NULL UNIQUE,
    title            TEXT NOT NULL,
    content          TEXT,
    title_en         TEXT,
    content_en       TEXT,
    url              TEXT,
    published_at     BIGINT NOT NULL,
    translated_model VARCHAR(128),
    created_at       TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_news_event_published ON news_event (published_at DESC);
COMMENT ON TABLE news_event IS '快讯存档:BlockBeats重要快讯+轻模型英文译文;首页快讯卡数据源,未来做事件研究';
COMMENT ON COLUMN news_event.source_id IS 'BlockBeats快讯id,增量去重键';
COMMENT ON COLUMN news_event.published_at IS '发稿时刻epoch毫秒(BlockBeats create_time按新加坡时间解析)';
COMMENT ON COLUMN news_event.translated_model IS '译文用的模型名,追责用;NULL=待译(中文已存,采集轨每轮补译)';
COMMENT ON COLUMN news_event.title_en IS '标题英文译文;NULL=待译或没译成(模型没给/正文超长/老行):模型侧回落中文原文,英文界面不展示这条——不许拿原文冒充译文';
COMMENT ON COLUMN news_event.content_en IS '正文英文译文;NULL 同 title_en。正文超过译文输入上限(NewsTranslator.CONTENT_CLIP)的那条不留译文:半截译文比原文更糟';

-- ============================================
-- 25. 财经日历（TradingView 日历接口只收 High 级，唤醒开场白注入 + BTC K线标记 + 日历页历史）
-- ============================================
-- 采集轨 EconCalendarCollector 每 4h 同步 [now-3d, now+7d]，按 TradingView 事件 id upsert（改期改时刻、公布填实际值、
-- 前值修正落同一行），窗口内不在回包里的行删掉（改期出窗/取消）；公布时刻等待闸 EconCalendarGate 窄窗口轮询补 actual。
-- 启动后一次性回填 2022-01-01 起的历史（库里最早一条没到起点才补），日历页按周翻、按指标标题查历次公布。
-- EconCalendarAssembler 注入"刚公布 / 过去3天已公布 / 今天剩余即将公布"
CREATE TABLE IF NOT EXISTS econ_calendar_event (
    id         BIGSERIAL    PRIMARY KEY,
    source_id  VARCHAR(32)  NOT NULL,
    event_time BIGINT       NOT NULL,
    country    VARCHAR(8)   NOT NULL,
    currency   VARCHAR(8)   NOT NULL,
    title      VARCHAR(200) NOT NULL,
    actual     VARCHAR(32),
    forecast   VARCHAR(32),
    previous   VARCHAR(32),
    created_at TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_econ_calendar_source ON econ_calendar_event (source_id);
CREATE INDEX IF NOT EXISTS idx_econ_calendar_time ON econ_calendar_event (event_time);
COMMENT ON TABLE econ_calendar_event IS '财经日历:TradingView日历接口只收High级,按事件id upsert,2022-01-01起回填历史;唤醒注入过去3天+当天剩余,BTC K线挂日历标记,日历页按周翻与按指标查';
COMMENT ON COLUMN econ_calendar_event.source_id IS 'TradingView事件id,幂等键';
COMMENT ON COLUMN econ_calendar_event.event_time IS '公布/开始时刻epoch毫秒(接口的UTC ISO时间换算)';
COMMENT ON COLUMN econ_calendar_event.country IS 'ISO国家码(US/EU/GB/DE…),前端配国旗';
COMMENT ON COLUMN econ_calendar_event.currency IS '事件影响的货币代码(德国CPI国家DE货币EUR)';
COMMENT ON COLUMN econ_calendar_event.actual IS '实际值显示文本(0.2%/206K/1.443M,数字+K/M/B+%拼成);NULL=未公布或无数值(讲话/会议类)';
COMMENT ON COLUMN econ_calendar_event.forecast IS '共识预测值显示文本;NULL=无数值(讲话/会议类)';
COMMENT ON COLUMN econ_calendar_event.previous IS '前值显示文本,接口给的已是修正后的值';

-- ============================================
-- 26. 留言板评论（全站唯一，无附着实体）
-- ============================================
CREATE TABLE IF NOT EXISTS comment (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    root_id BIGINT,
    reply_to_user_id BIGINT,
    content VARCHAR(500) NOT NULL,
    like_count INT NOT NULL DEFAULT 0,
    dislike_count INT NOT NULL DEFAULT 0,
    status SMALLINT NOT NULL DEFAULT 1,
    self_deleted BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP
);

COMMENT ON TABLE comment IS '留言板评论（全站唯一，无附着实体）';
COMMENT ON COLUMN comment.root_id IS 'NULL=根评论；非NULL=所属根评论ID。只有两层：回复子评论时root_id仍指向根';
COMMENT ON COLUMN comment.reply_to_user_id IS '子评论回复的目标用户，用于展示"回复 @xxx"';
COMMENT ON COLUMN comment.like_count IS '赞数。只存计数，投票去重靠Redis Set，不落记录表';
COMMENT ON COLUMN comment.status IS '1=正常 0=已删（软删；根评论被删时级联软删其子评论）';
-- updated_at/self_deleted 都不参与过滤，下面两个部分索引与所有读查询的 status=1 与它们无关
COMMENT ON COLUMN comment.updated_at IS 'NULL=从未编辑过；非空=最后一次编辑时刻，前端据此显示"已编辑"。自删刻意不写此列';
COMMENT ON COLUMN comment.self_deleted IS '用户自删：内容已被占位文案覆盖（原文不可恢复）。仍算正常评论，照常可赞可回复，只是不能再编辑';

CREATE INDEX IF NOT EXISTS idx_comment_child ON comment(root_id, created_at DESC) WHERE status = 1;
CREATE INDEX IF NOT EXISTS idx_comment_root ON comment(created_at DESC) WHERE root_id IS NULL AND status = 1;

-- ============================================
-- 27. 通知（评论赞/回复 + 交易事件）
-- ============================================
CREATE TABLE IF NOT EXISTS notification (
    id BIGSERIAL PRIMARY KEY,
    user_id BIGINT NOT NULL,
    type SMALLINT NOT NULL,
    -- 评论类才有：交易通知是系统触发的，没有 actor，也不指向任何评论
    actor_id BIGINT,
    comment_id BIGINT,
    -- 交易类才有
    symbol VARCHAR(20),
    side VARCHAR(8),
    quantity NUMERIC(28,10),
    price NUMERIC(28,10),
    pnl NUMERIC(28,10),
    is_read BOOLEAN NOT NULL DEFAULT FALSE,
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE notification IS '通知：评论赞/回复 + 交易事件（强平/止损/止盈/全仓爆仓）';
COMMENT ON COLUMN notification.user_id IS '接收者';
COMMENT ON COLUMN notification.type IS '1=赞 2=回复 3=逐仓强平 4=止损触发 5=止盈触发 6=全仓爆仓';
COMMENT ON COLUMN notification.actor_id IS '触发者（谁赞的/谁回复的）；交易类为空';
COMMENT ON COLUMN notification.comment_id IS '点击后要定位的评论：赞=自己被赞的那条，回复=对方那条回复；交易类为空';
COMMENT ON COLUMN notification.symbol IS '交易对；全仓爆仓跨多个币种，为空';
COMMENT ON COLUMN notification.side IS 'LONG/SHORT；全仓爆仓为空';
COMMENT ON COLUMN notification.quantity IS '平掉的数量；type=6 时复用为"爆掉的仓位数"';
COMMENT ON COLUMN notification.price IS '触发价；全仓爆仓为空';
COMMENT ON COLUMN notification.pnl IS '已实现盈亏；type=6 时是全部仓位的净结算额';

CREATE INDEX IF NOT EXISTS idx_notif_unread ON notification(user_id, is_read, created_at DESC);

-- ============================================
-- 28. 用户资金流水账本
-- ============================================
CREATE TABLE IF NOT EXISTS user_ledger (
    id            BIGSERIAL PRIMARY KEY,
    user_id       BIGINT NOT NULL,
    wallet        VARCHAR(32) NOT NULL,
    biz_type      VARCHAR(32) NOT NULL,
    delta         DECIMAL(18,2) NOT NULL,
    balance_after DECIMAL(18,2) NOT NULL,
    fee           DECIMAL(18,2),
    ref_type      VARCHAR(16),
    ref_id        BIGINT,
    symbol        VARCHAR(32),
    remark        VARCHAR(128),
    created_at    TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

COMMENT ON TABLE user_ledger IS '用户资金流水账本';
COMMENT ON COLUMN user_ledger.wallet IS '钱包：BALANCE/FROZEN/GAME/LOAN_PRINCIPAL/LOAN_INTEREST/POSITION_MARGIN';
COMMENT ON COLUMN user_ledger.biz_type IS '业务类型，见 LedgerBizType 枚举';
COMMENT ON COLUMN user_ledger.delta IS '变动额，有符号，正入负出';
COMMENT ON COLUMN user_ledger.balance_after IS '该钱包变动后余额，取自同条 UPDATE 的 RETURNING，不重查';
COMMENT ON COLUMN user_ledger.fee IS 'delta 中含的手续费；仅费与本金同条 SQL 时用（现货买卖、划转）。纯注释字段，不参与求和校验';
COMMENT ON COLUMN user_ledger.ref_id IS '关联单号，账单可点进对应订单';

-- 账单分页：按用户倒序翻页
CREATE INDEX IF NOT EXISTS idx_ledger_user_time ON user_ledger(user_id, id DESC);
-- 按类型筛选
CREATE INDEX IF NOT EXISTS idx_ledger_user_biz ON user_ledger(user_id, biz_type, id DESC);

-- ============================================
-- 29. AI Trader（用户BYOK自主交易代理，公开竞技场）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader (
    id              BIGSERIAL PRIMARY KEY,
    user_id         BIGINT NOT NULL,
    name            VARCHAR(32) NOT NULL,
    status          VARCHAR(16) NOT NULL DEFAULT 'PAUSED',
    paused_reason   TEXT,
    symbols         VARCHAR(255) NOT NULL,
    interval_code   VARCHAR(8) NOT NULL DEFAULT '1h',
    custom_prompt   TEXT,
    memory          TEXT,
    owner_note      TEXT,
    owner_note_rounds INT NOT NULL DEFAULT 0,
    unreported_events TEXT,
    sim_user_id     BIGINT,
    round_no        INT NOT NULL DEFAULT 1,
    consecutive_failures INT NOT NULL DEFAULT 0,
    leverage_min    INT NOT NULL DEFAULT 3,
    leverage_max    INT NOT NULL DEFAULT 20,
    margin_pct_max  NUMERIC(5,2) NOT NULL DEFAULT 20,
    allow_multi_position BOOLEAN NOT NULL DEFAULT TRUE,
    allow_hedge     BOOLEAN NOT NULL DEFAULT FALSE,
    review_enabled  BOOLEAN NOT NULL DEFAULT TRUE,
    learned_restriction_hold BOOLEAN NOT NULL DEFAULT FALSE,
    alert_enabled   BOOLEAN NOT NULL DEFAULT TRUE,
    alert_threshold_mult NUMERIC(4,2) NOT NULL DEFAULT 1.0,
    equity_drop_pct NUMERIC(4,1),
    equity_peak     NUMERIC(20,8),
    equity_peak_at  BIGINT,
    web_search_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    wake_window     VARCHAR(11),
    llm_endpoint_id BIGINT,
    agy_model       VARCHAR(64),
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_ai_trader_user ON ai_trader(user_id);
COMMENT ON TABLE ai_trader IS 'AI Trader：用户BYOK自主交易代理（每用户最多3个，各自独立sim子账户，公开竞技场）';
COMMENT ON COLUMN ai_trader.status IS 'PAUSED/RUNNING/LIQUIDATED';
COMMENT ON COLUMN ai_trader.symbols IS '交易币种白名单子集，逗号分隔（须在agent的binance.symbols+crypto-futures-symbols范围内）';
COMMENT ON COLUMN ai_trader.interval_code IS '心跳周期 1h/4h：每根该级别K线收盘例行唤醒一次定期复查；两次心跳之间由盯盘条件命中、持仓事件（止损/强平/限价成交，止盈不叫）、波动警报叫醒。5m、15m已下线（存量迁1h）';
COMMENT ON COLUMN ai_trader.custom_prompt IS '委托人的交易指令：目标/边界/偏好，没写到的模型自己定（平台模板只讲事实），≤4000字符，原样注入系统提示词不翻译，整理记忆时拿它当目标与边界；新建时前端预填平台默认指令（prompts trader.label.defaultInstructions），空=模型自定';
COMMENT ON COLUMN ai_trader.review_enabled IS '记忆开关：开着每天08:00整理一次记忆(REVIEW决策行)，也就是经验提醒，唤醒时按trader写下的看法给它看；关掉就不再整理，也不给trader看';
COMMENT ON COLUMN ai_trader.learned_restriction_hold IS '不再使用，下一次发布删除';
COMMENT ON COLUMN ai_trader.alert_enabled IS '波动哨兵警报开关：5分钟振幅超过 币基准阈值×灵敏度系数 且持有该币仓位/挂单时临时唤醒；一段行情（振幅穿上基准线到回落）只叫一次';
COMMENT ON COLUMN ai_trader.alert_threshold_mult IS '警报灵敏度系数≥1.0只能调高：生效阈值=每币基准(BTC0.6/BNB0.6/ETH0.7/SOL0.9/DOGE0.9/XRP0.9/HYPE1.2/ZEC1.6%)×本系数，校准方法见VolatilitySentinel';
COMMENT ON COLUMN ai_trader.equity_drop_pct IS '权益回落警报的比例%（1~90），NULL=不启用：每根5m收盘查一次权益，从参照点(equity_peak)回落到这个比例就叫醒一轮整盘的（DRAWDOWN决策行），参照点从那一刻的权益重新记；平台只叫醒，不平仓不限制开仓。休眠时段里不报，参照点也不重新记';
COMMENT ON COLUMN ai_trader.equity_peak IS '权益回落警报的参照点：上次报警之后权益到过的最高点，没报过警就是启用以来的最高点；没启用、还没查过为NULL，关掉警报和重置开新局时清空';
COMMENT ON COLUMN ai_trader.equity_peak_at IS '权益到参照点(equity_peak)的时刻ms';
COMMENT ON COLUMN ai_trader.web_search_enabled IS '委托人开关：联网搜索。开了且所用端点也开了联网搜索(user_llm_endpoint.web_search)，唤醒时才挂web_search工具、例行轮和波动警报轮才多问一句要不要搜；保存时所用端点没开搜索的存FALSE。用agy跑的不看端点，只看这个开关';
COMMENT ON COLUMN ai_trader.wake_window IS '唤醒时段（新加坡时间，HH:mm-HH:mm，5分钟粒度，两端含，可跨午夜），NULL=全天。例行唤醒、盯盘命中、持仓事件、波动警报、权益回落警报时段外都不叫；手动唤醒不受限；08:00的整理记忆不看时段。时段外静默不唤醒不写SKIPPED行';
COMMENT ON COLUMN ai_trader.llm_endpoint_id IS '这个trader用的端点(user_llm_endpoint.id)，NULL=跟随用户默认端点；端点删除时清空。用agy跑的（agy_model非空）不用它，清掉agy_model就回到它';
COMMENT ON COLUMN ai_trader.agy_model IS '用agy（谷歌Antigravity的官方命令行）跑时的模型名：agy models列出来的那种，名字里带档位，如gemini-4-neon-high；NULL=照旧走端点。只有管理员（1号用户）的trader设得上，同时只给一只';
COMMENT ON COLUMN ai_trader.memory IS '经验提醒的渲染全文：整理记忆之后、委托人删一条之后由代码从ai_trader_reminder渲染覆盖写，每天08:00没整理的交易员也对一遍、不一样就重写；对话读它，公开页直接读ai_trader_reminder，trader不读（它每轮拿的是按行情挑过的那部分）；开新局清空';
COMMENT ON COLUMN ai_trader.owner_note IS '委托人留言：trader动作面板写入，随提示词注入，每注入一次owner_note_rounds减1，减到0连同本列一起清空（注入与递减在TraderPromptAssembler同一处）。与memory的分工：memory是整理记忆沉淀的长期笔记，本列是委托人阶段性交代的一句话';
COMMENT ON COLUMN ai_trader.owner_note_rounds IS '留言剩余注入轮次，0=无待读留言。1即"念一次就清"，上限24（1h档≈1天）。递减走条件SQL(正文匹配作前置+原子递减)：唤醒读的是调度时刻的快照，以正文匹配保证只递减自己注入的那条';
COMMENT ON COLUMN ai_trader.unreported_events IS '对账出来、还没成功告诉过模型的事件行，JSON数组[{symbol,text}]（symbol=归哪个币，不归某一个币的为null）：管那个币的那一轮在开场白里报，那一轮成功了才清';
COMMENT ON COLUMN ai_trader.sim_user_id IS '当前局sim子账户userId，每局独立，重置开新账户';
COMMENT ON COLUMN ai_trader.round_no IS '局数：爆仓/手动重置+1开新局，历史留档';
COMMENT ON COLUMN ai_trader.leverage_min IS '杠杆区间下界：模型必须从[min,max]里选，越界护栏拒（不截断——悄悄改值会让模型的止损计算失真）';
COMMENT ON COLUMN ai_trader.leverage_max IS '杠杆区间上界，1~125；实际可用还受sim按名义价值分档限制，超档由sim拒并回传拒因';
COMMENT ON COLUMN ai_trader.margin_pct_max IS '单笔保证金占权益%上限，0.1~50，没有下限；只约束开新仓，加仓量由模型自己斟酌';
COMMENT ON COLUMN ai_trader.allow_multi_position IS '允许同时持有多个仓位；false=全账户至多一仓（挂单一并计数，否则挂几单就能绕过）';
COMMENT ON COLUMN ai_trader.allow_hedge IS '允许同币多空双开；仅在allow_multi_position=true时有意义（双开天然占两个仓位）';

-- ============================================
-- 30. AI Trader 决策记录（每次唤醒一行）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_decision (
    id              BIGSERIAL PRIMARY KEY,
    trader_id       BIGINT NOT NULL,
    round_no        INT NOT NULL,
    wake_time       BIGINT NOT NULL,
    interval_code   VARCHAR(8) NOT NULL,
    kind            VARCHAR(8) NOT NULL DEFAULT 'TRADE',
    symbol          VARCHAR(20),
    status          VARCHAR(16) NOT NULL,
    equity          NUMERIC(20,8),
    reasoning       TEXT,
    actions_json    TEXT,
    tool_calls      INT NOT NULL DEFAULT 0,
    model_calls     INT,
    prompt_tokens   BIGINT,
    completion_tokens BIGINT,
    total_tokens    BIGINT,
    cached_tokens   BIGINT,
    latency_ms      INT,
    error           TEXT,
    memory_after    TEXT,
    brief           TEXT,
    trace_json      TEXT,
    position_id     BIGINT,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_atd_trader_time ON ai_trader_decision(trader_id, wake_time DESC);
-- 最新权益、净值曲线、整理记忆的权益和取轮按落库时刻（一轮结束）取
CREATE INDEX IF NOT EXISTS idx_atd_trader_round_created ON ai_trader_decision(trader_id, round_no, created_at DESC);
COMMENT ON TABLE ai_trader_decision IS 'AI Trader每次唤醒一行：推理全文+动作(含play_type论点标签)+权益快照——竞技场决策时间线与净值曲线数据源';
COMMENT ON COLUMN ai_trader_decision.status IS 'OK/ERROR/SKIPPED（信号迟到，离下一根太近没跑）';
COMMENT ON COLUMN ai_trader_decision.kind IS 'TRADE=例行K线唤醒 ALERT=波动哨兵警报唤醒（wake_time=触发时刻非边界） MANUAL=委托人手动唤醒（对话轨wake_trader，回路同例行） EVENT=持仓事件唤醒（sim止损/强平/限价成交当场叫醒，止盈不叫） WATCH=模型自己布的盯盘条件命中（ai_trader_watch） DRAWDOWN=权益回落警报唤醒（权益从参照点回落到委托人设的比例，提前跑一轮整盘的） REVIEW=整理记忆（每天一篇，整理经验提醒，reasoning=本期改动和整理后的全文，无equity） PRESET=预案命中后代码执行动作（没跑模型，reasoning=条件与执行结果，无equity）';
COMMENT ON COLUMN ai_trader_decision.symbol IS '这一轮只处理的那个币（单币轮：盯盘命中/波动警报/限价成交/止损或强平叫醒的）；看整盘的一轮、整理记忆行、预案行为NULL。各币"自上次唤醒以来"的走势窗口按它算：从最近一条管着这个币的成功唤醒行起';
COMMENT ON COLUMN ai_trader_decision.memory_after IS '仅REVIEW行：这次整理记忆之后的经验提醒全文快照（没有任何提醒时是空串）；ai_trader.memory是滚动覆盖的生效版本,历史版本只在这里';
COMMENT ON COLUMN ai_trader_decision.brief IS '仅老REVIEW行：那一篇的简报；不再写，下一次发布删除';
COMMENT ON COLUMN ai_trader_decision.equity IS '本轮动作落地后的账户权益USDT';
COMMENT ON COLUMN ai_trader_decision.model_calls IS '本轮模型调用次数：ReAct是循环，一次唤醒会调很多次（上限见ModelCallLimiter）';
COMMENT ON COLUMN ai_trader_decision.total_tokens IS '本轮全部模型调用的token合计；NULL=上游端点没返回usage（BYOK网关各不相同），不是0';
COMMENT ON COLUMN ai_trader_decision.cached_tokens IS 'prompt_tokens里命中提示缓存的那部分；NULL=没命中或上游端点没报';
COMMENT ON COLUMN ai_trader_decision.trace_json IS '唤醒过程轨迹JSON（提示词/每次模型调用的正文与工具调用/回执预览/收尾），形状见WakeTrace.toJson；唤醒行和REVIEW行才有，NULL=老行或begin之前就失败';
COMMENT ON COLUMN ai_trader_decision.position_id IS '不再读写，下一次发布删除';

-- ============================================
-- 31. AI Trader 持仓交易计划
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_plan (
    id              BIGSERIAL PRIMARY KEY,
    trader_id       BIGINT NOT NULL,
    round_no        INT NOT NULL,
    symbol          VARCHAR(20) NOT NULL,
    side            VARCHAR(8) NOT NULL,
    play_type       VARCHAR(20),
    signals_used    TEXT,
    invalidation_condition TEXT NOT NULL,
    market_state    VARCHAR(8),
    market_view     TEXT,
    target_basis    TEXT,
    entry_price     NUMERIC(20,8),
    stop_loss_price NUMERIC(20,8),
    take_profits_json TEXT,
    opened_wake_time BIGINT NOT NULL,
    revisions_json  TEXT,
    status          VARCHAR(8) NOT NULL DEFAULT 'LIVE',
    closed_wake_time BIGINT,
    stale           BOOLEAN NOT NULL DEFAULT FALSE,
    position_id     BIGINT,
    entry_ctx_json  TEXT,
    order_group    VARCHAR(36),
    entries_json   TEXT,
    review_id       BIGINT,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 同键同一时刻至多一份存活计划；归档行不占键——同轮重开/跨轮重开都能再立新计划
CREATE UNIQUE INDEX IF NOT EXISTS uq_atp_live ON ai_trader_plan (trader_id, round_no, symbol, side)
    WHERE status = 'LIVE';
COMMENT ON COLUMN ai_trader_plan.take_profits_json IS '最近一次开仓或加仓的止盈分档快照JSON [{price,percent}]；没设为NULL，现挂止盈以sim为准';
COMMENT ON TABLE ai_trader_plan IS 'AI Trader持仓交易计划：开仓立的论点/失效条件/止损止盈快照，每次唤醒原样回注提示词（nof1式plan reinjection）——退出纪律的记忆载体。键(symbol,side)：sim同向开仓自动并入，任意时刻至多一仓，加仓=新论点覆盖';
COMMENT ON COLUMN ai_trader_plan.invalidation_condition IS '失效条件：什么市场状况证明论点错了（市场条件而非盈亏数字），触发才允许主动平仓';
COMMENT ON COLUMN ai_trader_plan.market_state IS '开仓时trader对行情的判断：TRENDING单边/RANGING震荡/UNSURE说不准；老计划没写为NULL';
COMMENT ON COLUMN ai_trader_plan.market_view IS '开仓时trader对当前行情的看法，自由写；老计划没写为NULL';
COMMENT ON COLUMN ai_trader_plan.target_basis IS '开仓时trader写的目标凭什么到得了；没设止盈、老计划为NULL；加仓时跟着止盈档一起换';
COMMENT ON COLUMN ai_trader_plan.stop_loss_price IS '最近一次开仓或加仓的止损快照；现挂止损以sim为准';
COMMENT ON COLUMN ai_trader_plan.opened_wake_time IS '开仓所在唤醒边界(ms)，回注时计算已持有时长';
COMMENT ON COLUMN ai_trader_plan.revisions_json IS '修订历史追加式JSON [{time,type,change,reason}]：加仓覆盖/移动止盈/移动止损/补立/预案执行——修改必须留痕带理由，价格字段是最近一次开仓或加仓的快照';
COMMENT ON COLUMN ai_trader_plan.status IS 'LIVE=仓位/挂单存活 CLOSED=已了结归档。归档不删：论点→结局的配对数据是整理记忆的原料（结局按position_id join sim已平仓位，历史无id行按symbol/side/时间就近兜底）';
COMMENT ON COLUMN ai_trader_plan.closed_wake_time IS '归档时刻(ms)：唤醒开头对账发现仓位已了结的边界/重置时刻，与opened_wake_time围出计划生命期';
COMMENT ON COLUMN ai_trader_plan.stale IS '委托人标记忽略:true=本笔不进论点战绩统计与整理记忆的素材(配对表/了结统计行);权益/排行榜照常。仅CLOSED可标,可随时取消';
COMMENT ON COLUMN ai_trader_plan.position_id IS 'sim仓位id:市价开仓/加仓从下单响应落盘,限价单成交后唤醒开头对账补绑;一行计划对应一个仓位生命期,同论点下一笔另起一行;计划↔仓位配对的精确键,NULL(历史行/未成交挂单)走bestMatch时间就近兜底';
COMMENT ON COLUMN ai_trader_plan.entry_ctx_json IS '最近一次开仓或加仓的上下文快照JSON：orderType/leverage/placedAt/hourBj/stopPct/atr1h/stopAtr/eventMin/eventTitle/funding（EntryContext）；整理记忆时按维度对照用，取不到的字段缺席';
COMMENT ON COLUMN ai_trader_plan.order_group IS '入场订单组标识';
COMMENT ON COLUMN ai_trader_plan.entries_json IS '逐档原始安排与成交撤单事实，add=false是首批入场；下单时写的论点（playType/signalsUsed）、4h方向（dir4h）、行情判断和破例（offPlan）也在每档里，老计划没有；计划的失效条件被后来的加仓换掉时，原来那条抄进前面几批的档里（invalidationCondition）';
COMMENT ON COLUMN ai_trader_plan.review_id IS '这笔单子在哪一次整理记忆时看过（ai_trader_decision的REVIEW行id）；NULL=还没看过';

CREATE TABLE IF NOT EXISTS ai_trader_watch (
    id              BIGSERIAL PRIMARY KEY,
    trader_id       BIGINT NOT NULL,
    round_no        INT NOT NULL,
    symbol          VARCHAR(20) NOT NULL,
    for_symbol      VARCHAR(20) NOT NULL,
    kind            VARCHAR(16) NOT NULL,
    level           NUMERIC(20,8),
    period          VARCHAR(8),
    at_time         BIGINT,
    note            TEXT,
    status          VARCHAR(8) NOT NULL DEFAULT 'ARMED',
    fired_at        BIGINT,
    fired_price     NUMERIC(20,8),
    woke_at         BIGINT,
    action_json     TEXT,
    action_result   TEXT,
    action_ok       BOOLEAN,
    falsifies       BOOLEAN,
    created_wake_time BIGINT NOT NULL,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
-- 哨兵按币扫还在盯的条件
CREATE INDEX IF NOT EXISTS idx_atw_armed ON ai_trader_watch (symbol) WHERE status = 'ARMED';
COMMENT ON TABLE ai_trader_watch IS 'AI Trader 盯盘条件：模型用 set_watch 给自己布的"到了叫我"，按(for_symbol, symbol)一组整组替换；带动作的是预案，命中时代码先执行动作。哨兵盯 ARMED 的，命中标 FIRED 并唤醒；替换掉或重置作废的标 REPLACED，不删';
COMMENT ON COLUMN ai_trader_watch.symbol IS '盯的是哪个币的价格（平台在采的币都行）';
COMMENT ON COLUMN ai_trader_watch.for_symbol IS '为哪个可交易币布的：命中时叫醒只处理这个币的那一轮；多数时候和symbol是同一个';
COMMENT ON COLUMN ai_trader_watch.kind IS 'TOUCH_ABOVE/TOUCH_BELOW=标记价触及level；CLOSE_ABOVE/CLOSE_BELOW=period周期收盘站上/跌破level；AT_TIME=到at_time时刻';
COMMENT ON COLUMN ai_trader_watch.note IS '模型给下一轮自己的备注：这条命中意味着什么，命中唤醒的开场白原样念给它';
COMMENT ON COLUMN ai_trader_watch.status IS 'ARMED=在盯 FIRED=命中过（fired_at/fired_price记命中时刻与价） REPLACED=被整组替换或重置作废';
COMMENT ON COLUMN ai_trader_watch.woke_at IS '模型得知这次命中的时刻ms：当作触发叫醒它、或开场白里补报的，是那一轮的唤醒时刻；一轮进行中插话告诉它的，是插进去那一刻；为空=命中了但还没哪轮告诉过它，下一轮开场白补报';
COMMENT ON COLUMN ai_trader_watch.action_json IS '预案动作JSON，没带动作为NULL：type=MOVE_STOP(positionId,stopLossPrice)/CLOSE(positionId,closePercent)/CANCEL_ORDER(orderId)，另带布下时那个仓位或挂单的symbol、side。命中时代码当场执行，只会减风险';
COMMENT ON COLUMN ai_trader_watch.action_result IS '预案执行结果一句话（跟委托人语言）；没带动作或还没命中为NULL';
COMMENT ON COLUMN ai_trader_watch.action_ok IS '预案做成了没有；没带动作或还没命中为NULL。移止损和撤单做成了不叫醒，平仓做成了或动作没做成都叫醒';
COMMENT ON COLUMN ai_trader_watch.falsifies IS '模型布它时标了这条是for_symbol那个币看法的证伪线；命中时叫醒的单币轮问的是复核看法那一版；没标为NULL';

-- ============================================
-- 31.0 AI Trader 写下的看法（每轮结论里每个币的看法行，对账读的时候按 5m 收盘价算）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_view (
    id          BIGSERIAL PRIMARY KEY,
    trader_id   BIGINT NOT NULL,
    round_no    INT NOT NULL,
    decision_id BIGINT NOT NULL,
    symbol      VARCHAR(20) NOT NULL,
    written_at  BIGINT NOT NULL,
    decided_at  BIGINT,
    decided_price NUMERIC(20,8),
    dir4h       VARCHAR(8),
    dir24h      VARCHAR(8),
    regime      VARCHAR(8),
    reason      TEXT,
    created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_atv_trader_round_symbol ON ai_trader_view (trader_id, round_no, symbol, written_at);
COMMENT ON TABLE ai_trader_view IS 'AI Trader 写下的看法：决策行落库后，从结论块各币段的看法行解析出来，一个币一行，段里漏写的、跑到一半失败没有结论块的，取看法块里写的；没写或认不出的项为NULL，一项都认不出的段不记；老决策行没有看法行';
COMMENT ON COLUMN ai_trader_view.decision_id IS '写下它的那一轮决策行（ai_trader_decision.id）';
COMMENT ON COLUMN ai_trader_view.written_at IS '写下的时刻ms：那一轮决策行落库那一刻；对账以这一刻所在那根5m的收盘价为基准';
COMMENT ON COLUMN ai_trader_view.decided_at IS '进交易决策段那一刻ms，写完看法、还没开仓的时候；没走到那一段、看法块里没写这个币、收尾时4h方向又改了的为NULL，老看法也为NULL；为NULL的先后按written_at算';
COMMENT ON COLUMN ai_trader_view.decided_price IS '那一刻的标记价；decided_at为NULL、或当时没取到价的为NULL';
COMMENT ON COLUMN ai_trader_view.dir4h IS '4h方向：UP看涨/DOWN看跌/UNSURE不确定，没写为NULL';
COMMENT ON COLUMN ai_trader_view.dir24h IS '24h方向：UP看涨/DOWN看跌/UNSURE不确定，没写为NULL';
COMMENT ON COLUMN ai_trader_view.regime IS '行情类型：TRENDING单边/RANGING震荡/UNSURE说不准，没写为NULL';
COMMENT ON COLUMN ai_trader_view.reason IS '看法行下面那句原因，它自己写的：和上一次写的比改了什么、为什么；没写为NULL，老看法也为NULL';

-- trader 记下的影子单：认真考虑过但没真做的单子，一张一行；成交、结果在 sim 的纸面单里按真单规则跑，结束了抄回来
CREATE TABLE IF NOT EXISTS ai_trader_shadow (
    id             BIGSERIAL PRIMARY KEY,
    trader_id      BIGINT NOT NULL,
    round_no       INT NOT NULL,
    wake_time      BIGINT NOT NULL,
    symbol         VARCHAR(20) NOT NULL,
    side           VARCHAR(8) NOT NULL,
    quantity       NUMERIC(30,8) NOT NULL,
    limit_price    NUMERIC(20,8),
    entry_price    NUMERIC(20,8) NOT NULL,
    stop_price     NUMERIC(20,8) NOT NULL,
    target_price   NUMERIC(20,8) NOT NULL,
    why_not        TEXT NOT NULL,
    ledger_ref     BIGINT,
    review_id      BIGINT,
    paper_order_id BIGINT,
    placed_at      BIGINT NOT NULL,
    expires_at     BIGINT NOT NULL,
    status         VARCHAR(8) NOT NULL DEFAULT 'OPEN',
    outcome        VARCHAR(8),
    exit_price     NUMERIC(20,8),
    entry_fee      NUMERIC(30,8),
    exit_fee       NUMERIC(30,8),
    funding        NUMERIC(30,8),
    pnl            NUMERIC(20,8),
    r              NUMERIC(10,2),
    settled_at     BIGINT,
    created_at     TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ats_trader_round ON ai_trader_shadow (trader_id, round_no, symbol, side, status);
CREATE UNIQUE INDEX IF NOT EXISTS uq_ats_open_side ON ai_trader_shadow (trader_id, round_no, symbol, side) WHERE status = 'OPEN';
COMMENT ON TABLE ai_trader_shadow IS 'AI Trader 的影子单：它认真考虑过但没真做的单子，一张一行；不占资金，成交和结果在 sim 的纸面单（futures_paper_order）里按真单规则跑，结束了抄回来';
COMMENT ON COLUMN ai_trader_shadow.wake_time IS '记下它的那一轮的唤醒时刻ms，和那一轮决策行的wake_time是同一个值';
COMMENT ON COLUMN ai_trader_shadow.side IS '方向：LONG/SHORT';
COMMENT ON COLUMN ai_trader_shadow.quantity IS '它填的数量';
COMMENT ON COLUMN ai_trader_shadow.limit_price IS '限价入场价；没填为NULL，按现价入场';
COMMENT ON COLUMN ai_trader_shadow.entry_price IS '入场价：成交了是实际成交价；限价还没成交是限价';
COMMENT ON COLUMN ai_trader_shadow.why_not IS '它写的为什么不真做';
COMMENT ON COLUMN ai_trader_shadow.ledger_ref IS '老影子单填的经验账本编号；不再写，下一次发布删除';
COMMENT ON COLUMN ai_trader_shadow.review_id IS '在哪一次整理记忆时看过（ai_trader_decision的REVIEW行id）；NULL=还没看过';
COMMENT ON COLUMN ai_trader_shadow.paper_order_id IS 'sim 里对应的纸面单（futures_paper_order.id）；NULL=建单结果还没确认';
COMMENT ON COLUMN ai_trader_shadow.placed_at IS '记下的时刻ms';
COMMENT ON COLUMN ai_trader_shadow.expires_at IS '到期时刻ms：记下的时刻加它记的时候定的时长（1到168小时，不给是24小时），以sim为准';
COMMENT ON COLUMN ai_trader_shadow.status IS '状态：OPEN还没出结果/SETTLED出了结果/UNFILLED到期时限价一直没成交/NO_DATA K线拉不齐、算不出；后两种没有R，不计入任何合计';
COMMENT ON COLUMN ai_trader_shadow.outcome IS '结局：TARGET到目标/STOP到止损/EXPIRED到期按盘口市价平；没出结果为NULL';
COMMENT ON COLUMN ai_trader_shadow.exit_price IS '出场价：止损止盈按盘口成交的价、到期按盘口市价平的价';
COMMENT ON COLUMN ai_trader_shadow.entry_fee IS '入场手续费';
COMMENT ON COLUMN ai_trader_shadow.exit_fee IS '出场手续费';
COMMENT ON COLUMN ai_trader_shadow.funding IS '资金费，付为正、收为负';
COMMENT ON COLUMN ai_trader_shadow.pnl IS '要是做了的净盈亏USDT（价差−手续费−资金费）；没有R的（还没出结果、限价没成交、算不出）为NULL';
COMMENT ON COLUMN ai_trader_shadow.r IS '结果几R：（出场−入场）×方向×数量−手续费−资金费，除以 数量×|入场−止损|';
COMMENT ON COLUMN ai_trader_shadow.settled_at IS '出结果的时刻ms：触发止损止盈的那一刻，或到期时刻';

-- ============================================
-- 31.1 AI Trader 经验提醒（整理记忆时写，一条一行）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_reminder (
    id                BIGSERIAL PRIMARY KEY,
    trader_id         BIGINT NOT NULL,
    round_no          INT NOT NULL,
    kind              VARCHAR(8) NOT NULL,
    regime            VARCHAR(8),
    title             TEXT,
    text              TEXT NOT NULL,
    latest_case       TEXT,
    spans_json        TEXT,
    status            VARCHAR(8) NOT NULL DEFAULT 'ACTIVE',
    created_review_id BIGINT,
    updated_review_id BIGINT,
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_atr_trader_round ON ai_trader_reminder (trader_id, round_no, status);
COMMENT ON TABLE ai_trader_reminder IS 'AI Trader 的经验提醒：整理记忆时写，一条一行；trader 每轮先判断各币的行情，只看对应行情的行情经验，毛病每轮都看。渲染全文写回 ai_trader.memory 给对话看';
COMMENT ON COLUMN ai_trader_reminder.kind IS 'MARKET=行情经验（真做过的单子来的） / UNTAKEN=没做的单子（影子单来的，分量低） / MISTAKE=自己的毛病';
COMMENT ON COLUMN ai_trader_reminder.regime IS '只有 MARKET、UNTAKEN：哪种行情下用，DOWN下跌/UP上涨/RANGE震荡';
COMMENT ON COLUMN ai_trader_reminder.title IS '只有 MISTAKE：这类毛病叫什么';
COMMENT ON COLUMN ai_trader_reminder.text IS 'MARKET、UNTAKEN 是经验那句话；MISTAKE 是一句通俗易懂的提醒';
COMMENT ON COLUMN ai_trader_reminder.latest_case IS '只有 MISTAKE：最近一次犯的经过（日期、币、方向、发生了什么，只写事实）';
COMMENT ON COLUMN ai_trader_reminder.spans_json IS '只有 MISTAKE：哪几天出现、哪几天正常，代码按整理记忆时的判定记，按先后 [{state:SEEN|CLEAR,from:yyyy-MM-dd,to:yyyy-MM-dd}]，日期是那次整理记忆窗口右端的新加坡日期（右端在整理的时刻之前 24 小时）';
COMMENT ON COLUMN ai_trader_reminder.status IS 'ACTIVE在用 / EXPIRED毛病最后一次出现之后超过7天没再出现，不给trader看、委托人页留着，又出现就回到ACTIVE / DELETED删了（整理记忆时删的或委托人删的），哪里都不再出现';
COMMENT ON COLUMN ai_trader_reminder.created_review_id IS '建它的那次整理记忆（ai_trader_decision的REVIEW行id）';
COMMENT ON COLUMN ai_trader_reminder.updated_review_id IS '最近一次改动它的那次整理记忆；委托人删的、没整理的那天过期的不记';

-- ============================================
-- 31.2 AI Trader 经验账本（已停用，不再读写，下一次发布删除）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_experience (
    id              BIGSERIAL PRIMARY KEY,
    trader_id       BIGINT NOT NULL,
    round_no        INT NOT NULL,
    play_type       VARCHAR(20),
    kind            VARCHAR(12) NOT NULL,
    slot            VARCHAR(16) NOT NULL,
    direction       VARCHAR(12) NOT NULL,
    text            VARCHAR(255) NOT NULL,
    evidence        VARCHAR(255),
    cited_open      INT NOT NULL DEFAULT 0,
    cited_hold      INT NOT NULL DEFAULT 0,
    status          VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
    segment_no      INT NOT NULL DEFAULT 0,
    segment_review_id BIGINT,
    idle_reviews    INT NOT NULL DEFAULT 0,
    pinned          BOOLEAN NOT NULL DEFAULT FALSE,
    source_id       BIGINT,
    created_review_id BIGINT,
    retired_review_id BIGINT,
    retire_reason   VARCHAR(255),
    group_id        BIGINT,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ate_trader_round_status ON ai_trader_experience (trader_id, round_no, status);
CREATE INDEX IF NOT EXISTS idx_ate_group ON ai_trader_experience (group_id);
COMMENT ON TABLE ai_trader_experience IS '已停用（经验账本），不再读写，下一次发布删除';
COMMENT ON COLUMN ai_trader_experience.play_type IS '所属单子类型（TradeGuard.PLAY_TYPES），NULL=通用';
COMMENT ON COLUMN ai_trader_experience.kind IS 'GAP=执行缺口（自己写下要做、或委托人指令里写了数字的硬线，碰到时没做到） HYPOTHESIS=假设 RULE=规律（名下单子的账够了由代码转正） FINDING=发现（指令本身在花钱，只给委托人看不注入）';
COMMENT ON COLUMN ai_trader_experience.slot IS '格子：ENTRY入场条件/RISK风险限制/EXEC执行缺口，新增只收这三种，转正只看前两种；FAIL_DEF失败判定/FAIL_HANDLE失败处理/PROFIT_HANDLE盈利处理只在旧数据里';
COMMENT ON COLUMN ai_trader_experience.direction IS 'OPPORTUNITY机会型(某条件下该做)/RESTRICTION限制型(某条件下不做)/EXECUTION执行型(怎么做)；限制型能否作观望理由看ai_trader.learned_restriction_hold';
COMMENT ON COLUMN ai_trader_experience.status IS 'ACTIVE现役（注入trader） RETIRED退役（不注入，复盘可见退役名单，委托人可复活）';
COMMENT ON COLUMN ai_trader_experience.segment_no IS '当前段，从0起：转正、降级各加一，转正降级只看当前段的名下单子';
COMMENT ON COLUMN ai_trader_experience.segment_review_id IS '当前段从这篇复盘之后算起（ai_trader_decision的REVIEW行id）：转正、降级时记下；NULL=从头算。按影子单判自动退回时只数这之后进反思的';
COMMENT ON COLUMN ai_trader_experience.idle_reviews IS '连续几篇复盘没有新单子记进名下/守/破，满10篇代码退役；本期没有已了结单子的复盘不数；钉住的、已转正的限制型不加一，有新单子照样清零';
COMMENT ON COLUMN ai_trader_experience.pinned IS '委托人钉住：不自动降级、不自动退役，复盘删不掉';
COMMENT ON COLUMN ai_trader_experience.source_id IS '来源条目id：复盘新增时写的「来源 #编号」；开新局带入时是上一局的条目';
COMMENT ON COLUMN ai_trader_experience.cited_open IS 'trader结论里作为开仓依据引用本条的次数（结论块里的#编号，开仓轮计这里）';
COMMENT ON COLUMN ai_trader_experience.cited_hold IS 'trader结论里在观望轮引用本条的次数';
COMMENT ON COLUMN ai_trader_experience.group_id IS '所属大类（ai_trader_experience_group.id），NULL=没归类；归进大类后转正、降级、闲置退役看大类；停用的条目不挂在大类下';

-- ============================================
-- 31.2.1 经验账本的大类（已停用，不再读写，下一次发布删除）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_experience_group (
    id                BIGSERIAL PRIMARY KEY,
    trader_id         BIGINT NOT NULL,
    round_no          INT NOT NULL,
    name              VARCHAR(255) NOT NULL,
    kind              VARCHAR(12) NOT NULL,
    promoted          BOOLEAN NOT NULL DEFAULT FALSE,
    direction         VARCHAR(12) NOT NULL,
    status            VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
    segment_review_id BIGINT,
    idle_reviews      INT NOT NULL DEFAULT 0,
    pinned            BOOLEAN NOT NULL DEFAULT FALSE,
    created_review_id BIGINT,
    retired_review_id BIGINT,
    retire_reason     VARCHAR(255),
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ateg_trader_round_status ON ai_trader_experience_group (trader_id, round_no, status);
COMMENT ON TABLE ai_trader_experience_group IS '已停用（经验账本的大类），不再读写，下一次发布删除';
COMMENT ON COLUMN ai_trader_experience_group.name IS '类名：这一类问题的共同点，复盘写，可改名';
COMMENT ON COLUMN ai_trader_experience_group.kind IS 'HYPOTHESIS假设/RULE规律（合起来的账够了由代码转正，或归进了已转正的条目）/GAP执行缺口类（只放执行缺口，不转正）';
COMMENT ON COLUMN ai_trader_experience_group.promoted IS '自己按合起来的账转正过；只因为归进了规律才算规律的是false，那几条规律都走了就退回假设';
COMMENT ON COLUMN ai_trader_experience_group.direction IS '方向，和下面的条目一致：OPPORTUNITY机会型/RESTRICTION限制型/EXECUTION执行型';
COMMENT ON COLUMN ai_trader_experience_group.status IS 'ACTIVE现役 RETIRED退役：退役时下面的条目随它一起不再生效（条目自己的状态不动），恢复时一起回来；下面的条目都走了就删掉，委托人钉住的留着';
COMMENT ON COLUMN ai_trader_experience_group.segment_review_id IS '当前段从哪篇复盘之后算起（转正、降级、归进已转正的条目时另起一段）；NULL=从头算。转正降级只看当前段的单子，各条目新增时自带的单子不算';
COMMENT ON COLUMN ai_trader_experience_group.idle_reviews IS '连续几篇复盘下面的条目都没有新单子，满10篇大类退役；钉住的、已转正的限制型不加一';
COMMENT ON COLUMN ai_trader_experience_group.pinned IS '委托人钉住：不自动降级、不自动退役，复盘删不掉，下面的条目都走了也留着；下面有钉住的条目也算钉住';

-- ============================================
-- 31.2.2 经验名下的单子（已停用，不再读写，下一次发布删除）
-- ============================================
CREATE TABLE IF NOT EXISTS ai_trader_experience_trade (
    id              BIGSERIAL PRIMARY KEY,
    experience_id   BIGINT NOT NULL,
    position_id     BIGINT NOT NULL,
    review_id       BIGINT NOT NULL,
    mark            VARCHAR(12) NOT NULL,
    net             NUMERIC(18,2) NOT NULL,
    closed_day      DATE NOT NULL,
    open_round_from BIGINT,
    open_round_to   BIGINT,
    segment_no      INT NOT NULL,
    created_at      TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE UNIQUE INDEX IF NOT EXISTS uq_atet_exp_pos ON ai_trader_experience_trade (experience_id, position_id);
COMMENT ON TABLE ai_trader_experience_trade IS '已停用（经验账本名下的单子），不再读写，下一次发布删除';
COMMENT ON COLUMN ai_trader_experience_trade.mark IS 'UNDER名下（假设/规律：机会型、执行型=碰到它说的情况并照做，限制型=碰到它说的情况还是做了） KEPT守 BROKEN破（执行缺口） MISCITED引用不符（开仓引用了它但情况对不上，只记次数不记钱）';
COMMENT ON COLUMN ai_trader_experience_trade.net IS '这笔的净盈亏USDT：复盘案例行那个数（sim closed_pnl，扣了手续费和资金费，与战绩块同口径）';
COMMENT ON COLUMN ai_trader_experience_trade.closed_day IS '平仓的新加坡日期，转正要求至少3个不同日子';
COMMENT ON COLUMN ai_trader_experience_trade.open_round_from IS '开这笔仓的那一轮实际开跑的时刻(ms)；执行缺口的守、破按开仓那一轮数，同一轮或同时在跑的几轮开的几笔算一次；认不出是哪一轮开的、老行为空，各算一次';
COMMENT ON COLUMN ai_trader_experience_trade.open_round_to IS '开这笔仓的那一轮跑完的时刻(ms)，和open_round_from一起是那一轮的时段';
COMMENT ON COLUMN ai_trader_experience_trade.segment_no IS '记下时条目所在的段：转正、降级各起一段，转正降级只看当前段';

-- ============================================
-- 32. 用户 BYOK 端点库
-- ============================================
-- 全站 BYOK 总配置：一人多条端点（协议+URL+key+模型+思考档位），对话/交易员/复盘教练只做选择；
-- 用途绑定表按 purpose 指到某条端点，没绑的用途落到 is_default 那条（一人恰一条默认，只配一条时它就是全局配置）。
CREATE TABLE IF NOT EXISTS user_llm_endpoint (
    id               BIGSERIAL     PRIMARY KEY,
    user_id          BIGINT        NOT NULL,
    name             VARCHAR(32)   NOT NULL,
    api_protocol     VARCHAR(16)   NOT NULL DEFAULT 'openai',
    base_url         VARCHAR(255)  NOT NULL,
    model            VARCHAR(128)  NOT NULL,
    reasoning_effort VARCHAR(16),
    web_search       BOOLEAN       NOT NULL DEFAULT FALSE,
    context_window   INT           NOT NULL DEFAULT 256000,
    api_key_enc      VARCHAR(1024) NOT NULL,
    is_default       BOOLEAN       NOT NULL DEFAULT FALSE,
    created_at       TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at       TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_user_llm_endpoint_user ON user_llm_endpoint(user_id);
-- 一人恰一条默认：并发新增/设默认时另一方直接失败
CREATE UNIQUE INDEX IF NOT EXISTS uq_user_llm_endpoint_default ON user_llm_endpoint(user_id) WHERE is_default;
COMMENT ON TABLE  user_llm_endpoint IS '用户 BYOK 端点库：一条=协议+URL+key+模型(+思考档位)，一人多条；对话/交易员/复盘教练从中选';
COMMENT ON COLUMN user_llm_endpoint.reasoning_effort IS '思考档位，任意上游认的值（none/low/medium/high/xhigh…），NULL=不传走模型默认；模型支不支持查不到，由用户自选';
COMMENT ON COLUMN user_llm_endpoint.web_search IS '服务端联网搜索：请求里声明该协议的服务端搜索工具才搜(opt-in)，勾了的保存前会探测、上游不支持不让存；responses/anthropic/gemini协议可勾(openai归一false)；对话主agent、researcher worker用；trader还要委托人开ai_trader.web_search_enabled才用';
COMMENT ON COLUMN user_llm_endpoint.context_window IS '上下文窗口(token)：对话主模型的上下文用量达到它的90%时，下一轮开始前整理上下文；128000~1000000，默认256000，用户按模型实际窗口填';
COMMENT ON COLUMN user_llm_endpoint.api_key_enc IS 'AES-256-GCM 密文，密钥来自 WIIB_TRADER_KEY_SECRET';
COMMENT ON COLUMN user_llm_endpoint.is_default IS '默认端点：没按用途绑定的地方都用它；一人恰一条（首条自动、删默认时最早的顶上）';

-- ============================================
-- 33. 用户 BYOK 用途绑定
-- ============================================
CREATE TABLE IF NOT EXISTS user_llm_binding (
    id          BIGSERIAL   PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    purpose     VARCHAR(16) NOT NULL,
    endpoint_id BIGINT      NOT NULL,
    UNIQUE (user_id, purpose)
);
COMMENT ON TABLE  user_llm_binding IS '用途→端点绑定：CHAT_MAIN 对话主模型 / CHAT_LIGHT 对话轻模型；无行=跟随默认端点。端点删除时其绑定连带删';

-- ============================================
-- 34. Hyperliquid 大户持仓（纯展示 + 落库，不进 trader；方案见 docs/hyperliquid-whale.md）
-- ============================================
-- WhalePoolTask 每日：排行榜出新候选实体 → subAccounts 展开成交易账户 → 按链上净值/持仓数/角色认证 → upsert whale_address；
-- WhalePositionTask 每 10 分钟：metaAndAssetCtxs 拿标记价与全市场持仓量 → 轮询池内地址 clearinghouseState →
-- 每币聚合写 whale_snapshot（前端读它），(address, coin) 的 szi/entryPx 变了才写 whale_position（研究用）

-- Hyperliquid 大户地址池：交易账户为单位，主地址与子账户各一行；只存过了门 1 的账户
CREATE TABLE IF NOT EXISTS whale_address (
    address              VARCHAR(42)  PRIMARY KEY,
    parent_address       VARCHAR(42),                 -- 子账户的主地址；主地址为 NULL
    role                 VARCHAR(16),                 -- user / subAccount / vault；主地址查一次，子账户直接写 subAccount
    in_pool              BOOLEAN      NOT NULL DEFAULT FALSE,
    account_value        NUMERIC(20,2),
    position_count       INT,
    tracked_max_position NUMERIC(20,2),               -- 盯盘币里最大一笔仓位名义；门 1 的仓位口径与入池排序看它
    reject_reason        VARCHAR(32),                 -- 最近一次不合格的原因（SMALL / TOO_MANY_POSITIONS / VAULT / OVER_CAP）；NULL=合格
    first_seen_at        BIGINT       NOT NULL,
    qualified_at         BIGINT,                      -- 最近一次合格的时刻
    updated_at           TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_whale_address_pool ON whale_address (in_pool, account_value DESC);
COMMENT ON TABLE whale_address IS 'Hyperliquid大户地址池:交易账户为单位(主地址与子账户各一行),每日重新认证,合格进池不合格出池但保留行;只存过了门1(持仓≤10,且净值≥100万或盯盘币仓位≥10万)的账户';
COMMENT ON COLUMN whale_address.role IS '主地址查userRole存一次以后不再查;子账户天然subAccount不查;vault不合格';
COMMENT ON COLUMN whale_address.in_pool IS '是否在轮询池:合格账户按"有盯盘币大仓位优先→净值降序"取前cap个';
COMMENT ON COLUMN whale_address.tracked_max_position IS '盯盘币里最大一笔仓位名义(美元);它≥min-position-value的净值不够也过门1,入池排序也看它';
COMMENT ON COLUMN whale_address.reject_reason IS '最近一次不合格原因:SMALL净值不够且没有大仓位/TOO_MANY_POSITIONS持仓超10/VAULT/OVER_CAP超池上限;NULL=合格';

-- 每币每轮一行的聚合快照：前端读它，回测也读它
CREATE TABLE IF NOT EXISTS whale_snapshot (
    id                 BIGSERIAL     PRIMARY KEY,
    observed_at        BIGINT        NOT NULL,
    coin               VARCHAR(16)   NOT NULL,
    price              NUMERIC(20,8) NOT NULL,   -- Hyperliquid 标记价
    hl_open_interest   NUMERIC(20,2) NOT NULL,   -- 全市场持仓量名义，覆盖率分母
    pool_size          INT           NOT NULL,   -- 本轮成功查到的地址数
    long_count         INT           NOT NULL,
    long_notional      NUMERIC(20,2) NOT NULL,
    long_wavg_entry    NUMERIC(20,8),
    long_median_entry  NUMERIC(20,8),
    long_top1_share    NUMERIC(6,4),
    long_upnl          NUMERIC(20,2),
    short_count        INT           NOT NULL,
    short_notional     NUMERIC(20,2) NOT NULL,
    short_wavg_entry   NUMERIC(20,8),
    short_median_entry NUMERIC(20,8),
    short_top1_share   NUMERIC(6,4),
    short_upnl         NUMERIC(20,2),
    entry_buckets_json TEXT          NOT NULL,   -- 按开仓价分桶的多空名义
    liq_buckets_json   TEXT          NOT NULL,   -- 按强平价分桶的多空名义
    UNIQUE (observed_at, coin)
);
CREATE INDEX IF NOT EXISTS idx_whale_snapshot_coin_time ON whale_snapshot (coin, observed_at DESC);
COMMENT ON TABLE whale_snapshot IS '大户持仓每币每轮聚合快照(10分钟一轮,对齐整10分钟):多空地址数/名义/加权均价/中位数/前一名占比/浮盈亏+开仓价与强平价分桶;只算盯盘币且单笔名义≥min-position-value的仓位';
COMMENT ON COLUMN whale_snapshot.price IS 'Hyperliquid标记价markPx:强平按它算,强平桶与快照价同口径';
COMMENT ON COLUMN whale_snapshot.hl_open_interest IS '全市场持仓量名义=openInterest×markPx;覆盖率=long_notional/它、short_notional/它(永续OI=全部多头=全部空头)';
COMMENT ON COLUMN whale_snapshot.entry_buckets_json IS '{"width":桶宽,"buckets":[[下界,多头名义,空头名义],...]},桶宽=标记价×0.25%,只存非空桶;桶宽跟当轮价走,跨轮不对齐';
COMMENT ON COLUMN whale_snapshot.liq_buckets_json IS '同entry_buckets_json,按liquidationPx分桶,桶宽=标记价×0.5%;liquidationPx为空的仓位不进这里';

-- 单地址仓位变化流水：只在 szi/entryPx 变化时写，szi=0 表示已平
CREATE TABLE IF NOT EXISTS whale_position (
    id             BIGSERIAL     PRIMARY KEY,
    observed_at    BIGINT        NOT NULL,
    address        VARCHAR(42)   NOT NULL,
    coin           VARCHAR(16)   NOT NULL,
    szi            NUMERIC(24,8) NOT NULL,
    entry_px       NUMERIC(20,8),
    position_value NUMERIC(20,2),
    leverage       INT,
    liquidation_px NUMERIC(20,8),
    unrealized_pnl NUMERIC(20,2)
);
CREATE INDEX IF NOT EXISTS idx_whale_position_addr ON whale_position (address, coin, observed_at DESC);
COMMENT ON TABLE whale_position IS '池内地址在盯盘币上的仓位变化流水:(address,coin)的szi/entryPx变了才写一行,上轮有本轮没有写szi=0;不论大小全记,研究用;首轮轮询每键取最近一行当基线';
COMMENT ON COLUMN whale_position.szi IS '币数量,正多负空,0=已平';

-- ============================================
-- 38. 研判工作台用户偏好（一人一行，没行按默认）
-- ============================================
CREATE TABLE IF NOT EXISTS user_workbench_pref (
    user_id            BIGINT    PRIMARY KEY,
    sub_agents_enabled BOOLEAN   NOT NULL DEFAULT TRUE,
    sub_agent_limit    SMALLINT  NOT NULL DEFAULT 3,
    created_at         TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at         TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE  user_workbench_pref IS '研判工作台用户偏好：后台子 agent（delegate）开关与同一用户同时在跑的子运行上限';
COMMENT ON COLUMN user_workbench_pref.sub_agents_enabled IS '允许主 agent 派后台子 agent；深研判不受它管（用户点头过的）';
COMMENT ON COLUMN user_workbench_pref.sub_agent_limit IS '同时在跑的子运行数上限，1..agent.workbench.sub-agent-hard-limit';

-- ============================================
-- 39. 交易指令生成器（一人一个对话 + 最近 3 版）
-- ============================================
CREATE TABLE IF NOT EXISTS prompt_gen_session (
    user_id     BIGINT      PRIMARY KEY,
    endpoint_id BIGINT      NOT NULL,
    trader_id   BIGINT,
    output_lang VARCHAR(8)  NOT NULL,
    state       BYTEA       NOT NULL,
    updated_at  TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);
COMMENT ON TABLE  prompt_gen_session IS '交易指令生成器的当前对话：一人一行，开新对话整行覆盖';
COMMENT ON COLUMN prompt_gen_session.trader_id IS '这段对话为哪个 trader 写，开新对话时定，回退版本不改；空=没有 trader，按平台默认规格';
COMMENT ON COLUMN prompt_gen_session.output_lang IS '指令正文语言 zh/en；对话本身跟 agent 语言';
COMMENT ON COLUMN prompt_gen_session.state IS '序列化后的完整消息历史（ChatContextCodec），续聊与页面恢复都从它推';

CREATE TABLE IF NOT EXISTS prompt_gen_version (
    id          BIGSERIAL   PRIMARY KEY,
    user_id     BIGINT      NOT NULL,
    version_no  INT         NOT NULL,
    body        TEXT        NOT NULL,
    notes       TEXT        NOT NULL,
    is_final    BOOLEAN     NOT NULL,
    output_lang VARCHAR(8)  NOT NULL,
    state       BYTEA       NOT NULL,
    created_at  TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (user_id, version_no)
);
COMMENT ON TABLE  prompt_gen_version IS '交易指令生成器写出的版本：每个用户只留最近 3 版，跨对话也算';
COMMENT ON COLUMN prompt_gen_version.version_no IS '每个用户自己往上数，开新对话不从 1 重来';
COMMENT ON COLUMN prompt_gen_version.is_final IS 'agent 认为没什么可问了，这是最终版';
COMMENT ON COLUMN prompt_gen_version.output_lang IS '写这版时的正文语言，回退时连同对话一起恢复';
COMMENT ON COLUMN prompt_gen_version.state IS '交稿那一刻的对话快照，回退到这版就用它替换当前对话';

-- ============================================
-- 40. 数据库迁移记录（部署脚本按它只跑没跑过的 sql/migrations；新库建完表，到这里为止的迁移都算跑过）
-- ============================================
CREATE TABLE IF NOT EXISTS schema_migration (
    version    VARCHAR(64) PRIMARY KEY,
    applied_at TIMESTAMP   NOT NULL DEFAULT now()
);
COMMENT ON TABLE  schema_migration IS '跑过的数据库迁移，一个文件一行';
COMMENT ON COLUMN schema_migration.version IS '迁移文件名去掉 .sql，如 0001_schema_migration';
INSERT INTO schema_migration (version) VALUES
    ('0001_schema_migration')
ON CONFLICT DO NOTHING;
