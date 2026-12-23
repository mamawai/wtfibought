-- 看法表加两列：进交易决策段那一刻的时刻和标记价，都可空，老看法没记
ALTER TABLE ai_trader_view ADD COLUMN IF NOT EXISTS decided_at BIGINT;
ALTER TABLE ai_trader_view ADD COLUMN IF NOT EXISTS decided_price NUMERIC(20,8);
COMMENT ON COLUMN ai_trader_view.decided_at IS '进交易决策段那一刻ms，写完看法、还没开仓的时候；没走到那一段、看法块里没写这个币、收尾时4h方向又改了的为NULL，老看法也为NULL；为NULL的先后按written_at算';
COMMENT ON COLUMN ai_trader_view.decided_price IS '那一刻的标记价；decided_at为NULL、或当时没取到价的为NULL';
