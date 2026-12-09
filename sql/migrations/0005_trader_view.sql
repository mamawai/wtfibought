-- trader 每轮结论里给每个币写下的看法，一个币一行；对账在读的时候按 5m 收盘价算，不存结果
CREATE TABLE IF NOT EXISTS ai_trader_view (
    id          BIGSERIAL PRIMARY KEY,
    trader_id   BIGINT NOT NULL,
    round_no    INT NOT NULL,
    decision_id BIGINT NOT NULL,
    symbol      VARCHAR(20) NOT NULL,
    written_at  BIGINT NOT NULL,
    dir4h       VARCHAR(8),
    dir24h      VARCHAR(8),
    regime      VARCHAR(8),
    created_at  TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_atv_trader_round_symbol ON ai_trader_view (trader_id, round_no, symbol, written_at);
COMMENT ON TABLE ai_trader_view IS 'AI Trader 写下的看法：决策行落库后，从结论块各币段的看法行解析出来，一个币一行；没写或认不出的项为NULL，一项都认不出的段不记；老决策行没有看法行';
COMMENT ON COLUMN ai_trader_view.decision_id IS '写下它的那一轮决策行（ai_trader_decision.id）';
COMMENT ON COLUMN ai_trader_view.written_at IS '写下的时刻ms：那一轮决策行落库那一刻；对账以这一刻所在那根5m的收盘价为基准';
COMMENT ON COLUMN ai_trader_view.dir4h IS '4h方向：UP看涨/DOWN看跌/UNSURE不确定，没写为NULL';
COMMENT ON COLUMN ai_trader_view.dir24h IS '24h方向：UP看涨/DOWN看跌/UNSURE不确定，没写为NULL';
COMMENT ON COLUMN ai_trader_view.regime IS '行情类型：TRENDING单边/RANGING震荡/UNSURE说不准，没写为NULL';

-- 盯盘条件加一列：这条是不是那个币看法的证伪线
ALTER TABLE ai_trader_watch ADD COLUMN IF NOT EXISTS falsifies BOOLEAN;
COMMENT ON COLUMN ai_trader_watch.falsifies IS '模型布它时标了这条是for_symbol那个币看法的证伪线；命中时叫醒的单币轮问的是复核看法那一版；没标为NULL';
