-- 经验提醒表：整理记忆时写，一条一行。
-- 经验账本三张表、ai_trader.learned_restriction_hold、ai_trader_shadow.ledger_ref 没有代码读写；
-- ai_trader_decision.brief 没有代码写，老 REVIEW 行还读；这几样下一次发布删除
CREATE TABLE IF NOT EXISTS ai_trader_reminder (
    id                BIGSERIAL PRIMARY KEY,
    trader_id         BIGINT NOT NULL,
    round_no          INT NOT NULL,
    kind              VARCHAR(8) NOT NULL,
    regime            VARCHAR(8),
    title             TEXT,
    text              TEXT NOT NULL,
    latest_case       TEXT,
    spans_json        TEXT,
    status            VARCHAR(8) NOT NULL DEFAULT 'ACTIVE',
    created_review_id BIGINT,
    updated_review_id BIGINT,
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_atr_trader_round ON ai_trader_reminder (trader_id, round_no, status);
COMMENT ON TABLE ai_trader_reminder IS 'AI Trader 的经验提醒：整理记忆时写，一条一行；trader 每轮先判断各币的行情，只看对应行情的行情经验，毛病每轮都看。渲染全文写回 ai_trader.memory 给对话看';
COMMENT ON COLUMN ai_trader_reminder.kind IS 'MARKET=行情经验（真做过的单子来的） / UNTAKEN=没做的单子（影子单来的，分量低） / MISTAKE=自己的毛病';
COMMENT ON COLUMN ai_trader_reminder.regime IS '只有 MARKET、UNTAKEN：哪种行情下用，DOWN下跌/UP上涨/RANGE震荡';
COMMENT ON COLUMN ai_trader_reminder.title IS '只有 MISTAKE：这类毛病叫什么';
COMMENT ON COLUMN ai_trader_reminder.text IS 'MARKET、UNTAKEN 是经验那句话；MISTAKE 是一句通俗易懂的提醒';
COMMENT ON COLUMN ai_trader_reminder.latest_case IS '只有 MISTAKE：最近一次犯的经过（日期、币、方向、发生了什么，只写事实）';
COMMENT ON COLUMN ai_trader_reminder.spans_json IS '只有 MISTAKE：哪几天出现、哪几天正常，代码按整理记忆时的判定记，按先后 [{state:SEEN|CLEAR,from:yyyy-MM-dd,to:yyyy-MM-dd}]，日期是那次整理记忆窗口右端的新加坡日期（右端在整理的时刻之前 24 小时）';
COMMENT ON COLUMN ai_trader_reminder.status IS 'ACTIVE在用 / EXPIRED毛病最后一次出现之后超过7天没再出现，不给trader看、主人页留着，又出现就回到ACTIVE / DELETED删了（整理记忆时删的或主人删的），哪里都不再出现';
COMMENT ON COLUMN ai_trader_reminder.created_review_id IS '建它的那次整理记忆（ai_trader_decision的REVIEW行id）';
COMMENT ON COLUMN ai_trader_reminder.updated_review_id IS '最近一次改动它的那次整理记忆；主人删的、没整理的那天过期的不记';

-- ai_trader.memory 存经验提醒的渲染全文，从空开始。
-- 迁移跑完到旧实例退出这段时间，旧版本还可能把旧账本文字写回这一列；新版本每天 08:00 给每个交易员对一遍全文，到时会盖掉
UPDATE ai_trader SET memory = NULL;
COMMENT ON COLUMN ai_trader.memory IS '经验提醒的渲染全文：整理记忆之后、主人删一条之后由代码从ai_trader_reminder渲染覆盖写，每天08:00没整理的交易员也对一遍、不一样就重写；对话读它，公开页直接读ai_trader_reminder，trader不读（它每轮拿的是按行情挑过的那部分）；开新局清空';
COMMENT ON COLUMN ai_trader.review_enabled IS '记忆开关：开着每天08:00整理一次记忆(REVIEW决策行)，也就是经验提醒，唤醒时按trader写下的看法给它看；关掉就不再整理，也不给trader看';
COMMENT ON COLUMN ai_trader.learned_restriction_hold IS '不再使用，下一次发布删除';
COMMENT ON COLUMN ai_trader.wake_window IS '唤醒时段（新加坡时间，HH:mm-HH:mm，5分钟粒度，两端含，可跨午夜），NULL=全天。例行唤醒、盯盘命中、持仓事件、波动警报、权益回落警报时段外都不叫；手动唤醒不受限；08:00的整理记忆不看时段。时段外静默不唤醒不写SKIPPED行';
COMMENT ON COLUMN ai_trader_decision.kind IS 'TRADE=例行K线唤醒 ALERT=波动哨兵警报唤醒（wake_time=触发时刻非边界） MANUAL=主人手动唤醒（对话轨wake_trader，回路同例行） EVENT=持仓事件唤醒（sim止损/强平/限价成交当场叫醒，止盈不叫） WATCH=模型自己布的盯盘条件命中（ai_trader_watch） DRAWDOWN=权益回落警报唤醒（权益从参照点回落到主人设的比例，提前跑一轮整盘的） REVIEW=整理记忆（每天一篇，整理经验提醒，reasoning=本期改动和整理后的全文，无equity） DEBRIEF=单笔复盘（只有老行，position_id=对应仓位） PRESET=预案命中后代码执行动作（没跑模型，reasoning=条件与执行结果，无equity）';
COMMENT ON COLUMN ai_trader_decision.memory_after IS '仅REVIEW行：这次整理记忆之后的经验提醒全文快照（没有任何提醒时是空串）；ai_trader.memory是滚动覆盖的生效版本,历史版本只在这里';
COMMENT ON COLUMN ai_trader_decision.brief IS '仅老REVIEW行：那一篇的简报；不再写，下一次发布删除';
COMMENT ON COLUMN ai_trader_decision.trace_json IS '唤醒过程轨迹JSON（提示词/每次模型调用的正文与工具调用/回执预览/收尾），形状见WakeTrace.toJson；唤醒行、REVIEW行和老DEBRIEF行才有，NULL=老行或begin之前就失败';
COMMENT ON COLUMN ai_trader_decision.position_id IS '仅老DEBRIEF行：那篇单笔复盘对应的sim仓位id';
COMMENT ON COLUMN ai_trader_plan.review_id IS '这笔单子在哪一次整理记忆时看过（ai_trader_decision的REVIEW行id）；NULL=还没看过';
COMMENT ON COLUMN ai_trader.custom_prompt IS '主人的交易指令：目标/边界/偏好，没写到的模型自己定（平台模板只讲事实），≤4000字符，原样注入系统提示词不翻译，整理记忆时拿它当目标与边界；新建时前端预填平台默认指令（prompts trader.label.defaultInstructions），空=模型自定';
COMMENT ON COLUMN ai_trader.owner_note IS '主人留言：trader动作面板写入，随提示词注入，每注入一次owner_note_rounds减1，减到0连同本列一起清空（注入与递减在TraderPromptAssembler同一处）。与memory的分工：memory是整理记忆沉淀的长期笔记，本列是主人阶段性交代的一句话';
COMMENT ON COLUMN ai_trader_decision.symbol IS '这一轮只处理的那个币（单币轮：盯盘命中/波动警报/限价成交/止损或强平叫醒的）；看整盘的一轮、整理记忆行、预案行为NULL。各币"自上次唤醒以来"的走势窗口按它算：从最近一条管着这个币的成功唤醒行起';
COMMENT ON COLUMN ai_trader_plan.status IS 'LIVE=仓位/挂单存活 CLOSED=已了结归档。归档不删：论点→结局的配对数据是整理记忆的原料（结局按position_id join sim已平仓位，历史无id行按symbol/side/时间就近兜底）';
COMMENT ON COLUMN ai_trader_plan.stale IS '主人标记忽略:true=本笔不进论点战绩统计与整理记忆的素材(配对表/了结统计行);权益/排行榜照常。仅CLOSED可标,可随时取消';
COMMENT ON COLUMN ai_trader_plan.entry_ctx_json IS '最近一次开仓或加仓的上下文快照JSON：orderType/leverage/placedAt/hourBj/stopPct/atr1h/stopAtr/eventMin/eventTitle/funding（EntryContext）；整理记忆时按维度对照用，取不到的字段缺席';
COMMENT ON COLUMN ai_trader_shadow.ledger_ref IS '老影子单填的经验账本编号；不再写，下一次发布删除';
COMMENT ON COLUMN ai_trader_shadow.review_id IS '在哪一次整理记忆时看过（ai_trader_decision的REVIEW行id）；NULL=还没看过';
COMMENT ON TABLE ai_trader_experience IS '已停用（经验账本），不再读写，下一次发布删除';
COMMENT ON TABLE ai_trader_experience_group IS '已停用（经验账本的大类），不再读写，下一次发布删除';
COMMENT ON TABLE ai_trader_experience_trade IS '已停用（经验账本名下的单子），不再读写，下一次发布删除';
