-- trader 记下的影子单：认真考虑过但没真做的单子，一张一行；不占资金、不发到模拟盘，结果由代码按 5m K 线算
CREATE TABLE IF NOT EXISTS ai_trader_shadow (
    id           BIGSERIAL PRIMARY KEY,
    trader_id    BIGINT NOT NULL,
    round_no     INT NOT NULL,
    wake_time    BIGINT NOT NULL,
    symbol       VARCHAR(20) NOT NULL,
    side         VARCHAR(8) NOT NULL,
    limit_price  NUMERIC(20,8),
    entry_price  NUMERIC(20,8) NOT NULL,
    stop_price   NUMERIC(20,8) NOT NULL,
    target_price NUMERIC(20,8) NOT NULL,
    why_not      TEXT NOT NULL,
    ledger_ref   BIGINT,
    placed_at    BIGINT NOT NULL,
    expires_at   BIGINT NOT NULL,
    status       VARCHAR(8) NOT NULL DEFAULT 'OPEN',
    outcome      VARCHAR(8),
    exit_price   NUMERIC(20,8),
    r            NUMERIC(10,2),
    settled_at   BIGINT,
    created_at   TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ats_trader_round ON ai_trader_shadow (trader_id, round_no, symbol, side, status);
COMMENT ON TABLE ai_trader_shadow IS 'AI Trader 的影子单：它认真考虑过但没真做的单子，一张一行；不占资金、不发到模拟盘，结果由代码按5m K线算（先看止损再看目标，到期按收盘价）';
COMMENT ON COLUMN ai_trader_shadow.wake_time IS '记下它的那一轮的唤醒时刻ms，和那一轮决策行的wake_time是同一个值';
COMMENT ON COLUMN ai_trader_shadow.side IS '方向：LONG/SHORT';
COMMENT ON COLUMN ai_trader_shadow.limit_price IS '限价入场价；没填为NULL，按记下那一刻的标记价入场';
COMMENT ON COLUMN ai_trader_shadow.entry_price IS '入场参照价：限价，或记下那一刻的标记价；R按它到止损的距离算';
COMMENT ON COLUMN ai_trader_shadow.why_not IS '它写的为什么不真做';
COMMENT ON COLUMN ai_trader_shadow.ledger_ref IS '它填的和经验账本哪一条有关（ai_trader_experience.id）；没填为NULL';
COMMENT ON COLUMN ai_trader_shadow.placed_at IS '记下的时刻ms';
COMMENT ON COLUMN ai_trader_shadow.expires_at IS '到期时刻ms：记下满24小时';
COMMENT ON COLUMN ai_trader_shadow.status IS '状态：OPEN还没出结果/SETTLED出了结果/UNFILLED到期时限价一直没成交/NO_DATA到期时5m K线还不全、算不出；后两种没有R，不计入任何合计';
COMMENT ON COLUMN ai_trader_shadow.outcome IS '结局：TARGET到目标/STOP到止损/EXPIRED到期按收盘价出；没出结果为NULL';
COMMENT ON COLUMN ai_trader_shadow.exit_price IS '出场价：止损价、目标价或到期前最后一根5m的收盘价';
COMMENT ON COLUMN ai_trader_shadow.r IS '结果几R：出入场价差扣掉手续费，除以入场参照价到止损的距离';
COMMENT ON COLUMN ai_trader_shadow.settled_at IS '出结果的时刻ms：碰到止损或目标那根5m的收盘，或到期时刻';
