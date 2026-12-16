-- old-code-safe: 唯一索引只加在 ai_trader_shadow 开着的行上，老代码本来就保证同币同向只开一张，不会撞
-- 纸面单（影子单在 sim 里的那一半：按真单规则成交，不碰账户）、资金费按期结算，影子单加数量和钱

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
COMMENT ON COLUMN futures_paper_order.client_key IS '调用方给的幂等键：shadow-{影子单行号}，老影子单导入是 legacy-shadow-{行号}';
COMMENT ON COLUMN futures_paper_order.status IS 'PENDING限价挂着/OPEN已成交/CLOSED已平/UNFILLED到期没成交/NO_DATA恢复时K线一直拉不齐';
COMMENT ON COLUMN futures_paper_order.outcome IS 'CLOSED时：STOP止损/TARGET目标/EXPIRED满24小时按盘口市价平';
COMMENT ON COLUMN futures_paper_order.created_at_ms IS '记下的时刻ms；老影子单导入是它原来的记下时刻';
COMMENT ON COLUMN futures_paper_order.expire_at_ms IS '到期时刻ms：记下满24小时';
COMMENT ON COLUMN futures_paper_order.entry_maker IS '入场按挂单费率收：限价挂着被穿过成交的是，现价入场、挂上就吃到的不是';
COMMENT ON COLUMN futures_paper_order.filled_at_ms IS '成交时刻ms：触发它的那一格行情的时刻';
COMMENT ON COLUMN futures_paper_order.closed_at_ms IS '结束时刻ms：触发止损止盈的那一格行情的时刻，到期和没成交是到期时刻';
COMMENT ON COLUMN futures_paper_order.funding_total IS '资金费累计，付为正、收为负，8位小数';
COMMENT ON COLUMN futures_paper_order.attempts IS '恢复时拉1m K线没拉齐的次数';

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

ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS quantity NUMERIC(30,8);
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS paper_order_id BIGINT;
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS entry_fee NUMERIC(30,8);
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS exit_fee NUMERIC(30,8);
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS funding NUMERIC(30,8);
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS pnl NUMERIC(20,8);
COMMENT ON COLUMN ai_trader_shadow.quantity IS '它填的数量；老影子单为NULL（没有钱）';
COMMENT ON COLUMN ai_trader_shadow.paper_order_id IS 'sim 里对应的纸面单（futures_paper_order.id）；NULL=老影子单还没转，或建单结果还没确认';
COMMENT ON COLUMN ai_trader_shadow.entry_price IS '入场价：成交了是实际成交价；限价还没成交是限价；老影子单是限价或记下那一刻的标记价';
COMMENT ON COLUMN ai_trader_shadow.entry_fee IS '入场手续费；老影子单是每单位';
COMMENT ON COLUMN ai_trader_shadow.exit_fee IS '出场手续费；老影子单是每单位';
COMMENT ON COLUMN ai_trader_shadow.funding IS '资金费，付为正、收为负；老影子单是每单位；NULL=还没算';
COMMENT ON COLUMN ai_trader_shadow.pnl IS '要是做了的净盈亏USDT（价差−手续费−资金费）；老影子单没数量为NULL';
COMMENT ON COLUMN ai_trader_shadow.exit_price IS '出场价：止损止盈按盘口成交的价、到期按盘口市价平的价；老影子单是止损价、目标价或到期前最后一根5m的收盘价';
COMMENT ON COLUMN ai_trader_shadow.r IS '结果几R：（出场−入场）×方向×数量−手续费−资金费，除以 数量×|入场−止损|';
CREATE UNIQUE INDEX IF NOT EXISTS uq_ats_open_side ON ai_trader_shadow (trader_id, round_no, symbol, side) WHERE status = 'OPEN';
