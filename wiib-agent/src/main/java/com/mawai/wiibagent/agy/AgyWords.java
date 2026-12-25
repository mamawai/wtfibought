package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** trader 由 agy（谷歌官方命令行）带着我们的工具跑时才用到的那几句。 */
public interface AgyWords {

    AgyWords AGY = Texts.of(AgyWords.class);

    /** 拼进系统提示词（唤醒紧跟平台模板，整理记忆接在末尾）：工具在 agy 里叫什么。只讲事实 */
    @Text(zh = """
            运行环境补充（工具名以这里为准）：
            - 上面列的工具，在你这里名字前面都多一个 mcp_wiib_（比如 klines 是 mcp_wiib_klines）。是同一批工具，参数和回执不变。
            - manage_task、list_resources、read_resource 是运行环境自带的，和账户、行情无关。""",
          en = """
            Runtime notes (tool names here take precedence):
            - Every tool listed above carries the prefix mcp_wiib_ in this runtime (klines is mcp_wiib_klines). They are the same tools; arguments and receipts are unchanged.
            - manage_task, list_resources and read_resource come with the runtime and have nothing to do with the account or the market.""")
    String toolNote();

    /** 唤醒时接在上面那段后面：联网搜索是哪一个。整理记忆没有联网，不带这句 */
    @Text(zh = """
            - 联网搜索在这里是自带的 search_web，开启联网时才有；上面和各段消息里说的 web_search 指的就是它。它直接返回搜到的内容，\
            和 web_search 一样，搜索本身不占模型调用预算。""",
          en = """
            - Web search here is the built-in search_web, present only when web search is enabled; wherever the text above or a \
            part's message says web_search, it means this one. It returns what it found directly and, like web_search, the search \
            itself does not count against the model-call budget.""")
    String searchNote();

    /** 整理记忆的素材一条消息装不下、分几条先后发时，前面几条的末尾各接这一句；最后一条不带 */
    @Text(zh = "（素材共 {{total}} 部分，这是第 {{no}} 部分，后面还有。先不要分析、不要调工具，只回复「收到」，等最后一部分发完再开始。）",
          en = """
            (The material comes in {{total}} parts; this is part {{no}} and more follows. Do not analyse it or call any tool yet: \
            reply only 'Received' and wait until the last part has arrived.)""")
    String moreToCome(int total, int no);

    /** agy 自带的工具做完时记进过程的那一句（现场和轨迹里看到的）：它的结果只给模型，平台拿不到 */
    @Text(zh = "（agy 自带的工具，结果只交给了模型，这里没有留存）",
          en = "(Built-in agy tool: its result went to the model only and is not kept here)")
    String builtinResult();

    // 落库文案：写进决策行的 error 和 trader 的暂停原因，公开展示，按 trader 委托人的语言
    @Text(zh = "agy 登录失效，请到服务器上重新登录后再启动",
          en = "The agy login has expired - sign in again on the server, then start it again")
    String errorLogin();

    @Text(zh = "agy 不认这只 trader 配的模型了，请到配置里重选后再启动",
          en = "agy no longer knows the model this trader is set to - pick another one in the config, then start it again")
    String errorModel();

    /** {{reason}} 是 agy 自己给的一句短原因 */
    @Text(zh = "agy 这一轮没跑成（{{reason}}）",
          en = "agy could not finish this round ({{reason}})")
    String errorFailed(String reason);
}
