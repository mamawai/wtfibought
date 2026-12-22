package com.mawai.wiibagent.llm;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 上游异常归类后的那一句话（{@link LlmErrorMessages}），和模型调用到上限时的占位与提示。
 * 归类的那几句既推给用户上屏，也会喂回模型、随会话上下文落库。
 * 硬约束：任何一条都不许回显上游原文——原文里常带完整请求 URL（?api_key=…）与自定义 header。
 */
public interface LlmWords {

    LlmWords LLM = Texts.of(LlmWords.class);

    /** 认不出病因时不替用户判：两个调用方的 catch 罩的范围比 LLM 大得多，数据库挂了也走这条路 */
    @Text(zh = "处理失败，请稍后重试",
          en = "Something went wrong, please try again later")
    String errorFallback();

    @Text(zh = "API key 无效或无权限，请到配置里检查",
          en = "The API key is invalid or lacks permission - check it in the settings")
    String errorUnauthorized();

    @Text(zh = "你的 API 额度已用尽或触发限流，请稍后再试",
          en = "Your API quota is used up or you have hit a rate limit, please try again later")
    String errorQuota();

    @Text(zh = "端点不支持联网搜索，请到模型配置里关掉「联网搜索」",
          en = "This endpoint does not support web search - turn off \"Web search\" in the model settings")
    String errorSearchUnsupported();

    @Text(zh = "端点不支持该模型，请重新选择模型",
          en = "This endpoint does not support that model, pick another one")
    String errorModelNotFound();

    @Text(zh = "端点无响应，请检查 Base URL 是否正确",
          en = "The endpoint is not responding - check that the Base URL is correct")
    String errorUnreachable();

    /** 上游回了 3xx，没跟过去 */
    @Text(zh = "端点把请求跳转到了别的地址，请把 Base URL 改成跳转后的地址",
          en = "The endpoint redirected the request elsewhere - set the Base URL to the address it redirects to")
    String errorRedirected();

    /** 断流、连接挂死、上游 5xx 这类瞬时失败 */
    @Text(zh = "模型服务中途断开或临时出错，请稍后重试",
          en = "The model service dropped the connection or hit a temporary error - please try again shortly")
    String errorTransient();

    /** type 是最深层 cause 的类名，语言无关；归类不到的形态靠它被发现 */
    @Text(zh = "处理失败（{{type}}），请稍后重试",
          en = "Something went wrong ({{type}}), please try again later")
    String errorUnknown(String type);

    /**
     * 保险丝跳过的 tool_call 补的占位回执（ModelCallLimiter）：说清"没执行"，不是伪造的成功结果——
     * 模型和整理记忆都要看得懂，且会随会话上下文落库
     */
    @Text(zh = "未执行：本轮模型调用已达上限，工具被跳过。",
          en = "Not executed: the model-call limit for this run was reached and the tool was skipped.")
    String callLimitNotExecuted();

    /** 最后一次能执行工具时贴在回执末尾（chat 叶子 / trader 唤醒共用，不提某一家的收尾格式） */
    @Text(zh = "（系统提示：本轮工具调用预算已用完，下一条回复请直接给出最终答复，不要再调用工具。）",
          en = "(System notice: this round's tool-call budget is used up - give your final answer in the next reply and call no more tools.)")
    String callLimitLastCall();
}
