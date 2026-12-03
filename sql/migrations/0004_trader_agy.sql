-- trader 加一列：用 agy 跑时的模型名，空＝照旧走端点。顺带把跟它有关的两列的说明补上
ALTER TABLE ai_trader ADD COLUMN IF NOT EXISTS agy_model VARCHAR(64);
COMMENT ON COLUMN ai_trader.agy_model IS '用agy（谷歌Antigravity的官方命令行）跑时的模型名：agy models列出来的那种，名字里带档位，如gemini-4-neon-high；NULL=照旧走端点。只有管理员（1号用户）的trader设得上，同时只给一只';
COMMENT ON COLUMN ai_trader.web_search_enabled IS '主人开关：联网搜索。开了且所用端点也开了联网搜索(user_llm_endpoint.web_search)，唤醒时才挂web_search工具、例行轮和波动警报轮才多问一句要不要搜；保存时所用端点没开搜索的存FALSE。用agy跑的不看端点，只看这个开关';
COMMENT ON COLUMN ai_trader.llm_endpoint_id IS '这个trader用的端点(user_llm_endpoint.id)，NULL=跟随用户默认端点；端点删除时清空。用agy跑的（agy_model非空）不用它，清掉agy_model就回到它';
