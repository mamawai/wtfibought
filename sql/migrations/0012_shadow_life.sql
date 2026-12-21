-- 影子单的到期时长由 trader 记的时候定（1 到 168 小时，不给是 24 小时）；只更新几列的注释
COMMENT ON COLUMN futures_paper_order.outcome IS 'CLOSED时：STOP止损/TARGET目标/EXPIRED到期按盘口市价平';
COMMENT ON COLUMN futures_paper_order.expire_at_ms IS '到期时刻ms：记下的时刻加建单时定的时长（不给是24小时）';
COMMENT ON COLUMN ai_trader_shadow.expires_at IS '到期时刻ms：记下的时刻加它记的时候定的时长（1到168小时，不给是24小时），以sim为准';
COMMENT ON COLUMN ai_trader_shadow.outcome IS '结局：TARGET到目标/STOP到止损/EXPIRED到期按盘口市价平；没出结果为NULL';
