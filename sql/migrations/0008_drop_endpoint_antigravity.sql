-- 模型端点去掉「Gemini 来源是 Antigravity」这一项：Gemini 不再支持经反代用，这个选项连同它的列一起删
ALTER TABLE user_llm_endpoint DROP COLUMN IF EXISTS antigravity;
