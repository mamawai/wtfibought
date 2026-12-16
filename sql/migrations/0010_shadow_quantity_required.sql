-- old-code-safe: 线上在跑的版本记影子单都带数量（不带的直接拒），库里原来没数量的老影子单已经补上
-- 影子单数量改成必填；更新几列的注释
ALTER TABLE ai_trader_shadow ALTER COLUMN quantity SET NOT NULL;

COMMENT ON COLUMN ai_trader_shadow.quantity IS '它填的数量';
COMMENT ON COLUMN ai_trader_shadow.entry_price IS '入场价：成交了是实际成交价；限价还没成交是限价';
COMMENT ON COLUMN ai_trader_shadow.paper_order_id IS 'sim 里对应的纸面单（futures_paper_order.id）；NULL=建单结果还没确认';
COMMENT ON COLUMN ai_trader_shadow.exit_price IS '出场价：止损止盈按盘口成交的价、到期按盘口市价平的价';
COMMENT ON COLUMN ai_trader_shadow.entry_fee IS '入场手续费';
COMMENT ON COLUMN ai_trader_shadow.exit_fee IS '出场手续费';
COMMENT ON COLUMN ai_trader_shadow.funding IS '资金费，付为正、收为负';
COMMENT ON COLUMN ai_trader_shadow.pnl IS '要是做了的净盈亏USDT（价差−手续费−资金费）；没有R的（还没出结果、限价没成交、算不出）为NULL';
COMMENT ON COLUMN futures_paper_order.client_key IS '调用方给的幂等键：shadow-{影子单行号}';
COMMENT ON COLUMN futures_paper_order.created_at_ms IS '记下的时刻ms';
