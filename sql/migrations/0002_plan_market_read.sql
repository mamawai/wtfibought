-- 计划表加开仓时 trader 写下的行情判断、行情看法、目标依据，都可空：老计划没写
ALTER TABLE ai_trader_plan ADD COLUMN IF NOT EXISTS market_state VARCHAR(8);
ALTER TABLE ai_trader_plan ADD COLUMN IF NOT EXISTS market_view TEXT;
ALTER TABLE ai_trader_plan ADD COLUMN IF NOT EXISTS target_basis TEXT;
COMMENT ON COLUMN ai_trader_plan.market_state IS '开仓时trader对行情的判断：TRENDING单边/RANGING震荡/UNSURE说不准；老计划没写为NULL';
COMMENT ON COLUMN ai_trader_plan.market_view IS '开仓时trader对当前行情的看法，自由写；老计划没写为NULL';
COMMENT ON COLUMN ai_trader_plan.target_basis IS '开仓时trader写的目标凭什么到得了；没设止盈、老计划为NULL；加仓时跟着止盈档一起换';
