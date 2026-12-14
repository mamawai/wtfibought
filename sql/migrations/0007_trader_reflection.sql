-- 每日反思：影子单记上进了哪一篇、反思行加简报、没归类的条目记上当前这一段从哪篇之后算起
ALTER TABLE ai_trader_shadow ADD COLUMN IF NOT EXISTS review_id BIGINT;
COMMENT ON COLUMN ai_trader_shadow.review_id IS '进了哪一篇每日反思（ai_trader_decision的REVIEW行id）；NULL=还没进。进过的才算进账本里"拦下几张"的数';
ALTER TABLE ai_trader_decision ADD COLUMN IF NOT EXISTS brief TEXT;
COMMENT ON COLUMN ai_trader_decision.brief IS '仅REVIEW行：这篇每日反思的简报，模型写的一小段白话；trader用daily_briefs工具读得到。没写为NULL';
ALTER TABLE ai_trader_experience ADD COLUMN IF NOT EXISTS segment_review_id BIGINT;
COMMENT ON COLUMN ai_trader_experience.segment_review_id IS '当前段从这篇复盘之后算起（ai_trader_decision的REVIEW行id）：转正、降级时记下；NULL=从头算。按影子单判自动退回时只数这之后进反思的';
