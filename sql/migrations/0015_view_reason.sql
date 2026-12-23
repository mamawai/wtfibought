-- 看法表加一列：它写下的改看法的原因，可空，老看法没记
ALTER TABLE ai_trader_view ADD COLUMN IF NOT EXISTS reason TEXT;
COMMENT ON COLUMN ai_trader_view.reason IS '看法行下面那句原因，它自己写的：和上一次写的比改了什么、为什么；没写为NULL，老看法也为NULL';
COMMENT ON TABLE ai_trader_view IS 'AI Trader 写下的看法：决策行落库后，从结论块各币段的看法行解析出来，一个币一行，段里漏写的、跑到一半失败没有结论块的，取看法块里写的；没写或认不出的项为NULL，一项都认不出的段不记；老决策行没有看法行';
-- 逐档记录里多存了下单时写的论点、4h 方向、行情判断、破例和被加仓换掉的失效条件，表结构不变
COMMENT ON COLUMN ai_trader_plan.entries_json IS '逐档原始安排与成交撤单事实，add=false是首批入场；下单时写的论点（playType/signalsUsed）、4h方向（dir4h）、行情判断和破例（offPlan）也在每档里，老计划没有；计划的失效条件被后来的加仓换掉时，原来那条抄进前面几批的档里（invalidationCondition）';
