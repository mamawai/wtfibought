-- 删老的单笔复盘行（ai_trader_decision.kind = 'DEBRIEF'）。过程轨迹是行里的 trace_json，跟着行一起删；别的表不记它们的编号。
-- 迁移跑完到旧实例退出这段时间，线上的旧版本还在自动做单笔复盘：还没进过整理记忆（review_id 为空）的计划，
-- 它按有没有 DEBRIEF 行认这一笔做过没有、失败过几次，删了会自动再做一遍。这些先留着，别的都删。
-- 删掉的那些，旧版本的交易卡和手动复盘入口会当成没做过，要有人去点才会再跑一篇；新版本没有这个入口。
-- 留下的和旧实例收尾时写下的，新版本不显示，下一次发布连同 ai_trader_decision.position_id 一起删
DELETE FROM ai_trader_decision d
WHERE d.kind = 'DEBRIEF'
  AND NOT EXISTS (SELECT 1 FROM ai_trader_plan p
                  WHERE p.trader_id = d.trader_id AND p.round_no = d.round_no
                    AND p.position_id = d.position_id AND p.review_id IS NULL);

COMMENT ON COLUMN ai_trader_decision.kind IS 'TRADE=例行K线唤醒 ALERT=波动哨兵警报唤醒（wake_time=触发时刻非边界） MANUAL=主人手动唤醒（对话轨wake_trader，回路同例行） EVENT=持仓事件唤醒（sim止损/强平/限价成交当场叫醒，止盈不叫） WATCH=模型自己布的盯盘条件命中（ai_trader_watch） DRAWDOWN=权益回落警报唤醒（权益从参照点回落到主人设的比例，提前跑一轮整盘的） REVIEW=整理记忆（每天一篇，整理经验提醒，reasoning=本期改动和整理后的全文，无equity） PRESET=预案命中后代码执行动作（没跑模型，reasoning=条件与执行结果，无equity）';
COMMENT ON COLUMN ai_trader_decision.trace_json IS '唤醒过程轨迹JSON（提示词/每次模型调用的正文与工具调用/回执预览/收尾），形状见WakeTrace.toJson；唤醒行和REVIEW行才有，NULL=老行或begin之前就失败';
COMMENT ON COLUMN ai_trader_decision.position_id IS '不再读写，下一次发布删除';
