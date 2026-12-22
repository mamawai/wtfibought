package com.mawai.wiibagent.chat.run;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 后台子运行的文案：派发时的即时回执、报告回灌会话时的标注，两种 worker 的系统提示词，和 delegate 参数不对时的说法。 */
public interface ChildRunWords {

    ChildRunWords CHILD_RUN = Texts.of(ChildRunWords.class);

    /** 派发工具的即时回执 */
    @Text(zh = "已在后台启动，报告到了你会被再次唤醒。先回答现在能答的部分并告诉用户稍后补上，不要等待、不要重复调用",
          en = """
            Started in the background; you will be woken when its report arrives. Answer what you can now and tell the user the \
            rest follows - do not wait and do not call it again""")
    String started();

    @Text(zh = "用户关闭了后台子 agent，这部分请你自己用工具完成",
          en = "The user has switched background worker agents off; do this part yourself with your own tools")
    String refusedDisabled();

    @Text(zh = "同时在跑的后台任务已达上限 {{limit}} 个，等它们结束再派",
          en = "Already {{limit}} background tasks running, the limit; dispatch again once they finish")
    String refusedLimit(int limit);

    @Text(zh = "服务端后台任务已满，稍后再试",
          en = "Background tasks are at capacity on the server, try again later")
    String refusedBusy();

    @Text(zh = "服务正在更新，不能再派后台任务",
          en = "The service is updating; no more background tasks can be dispatched")
    String refusedUpdating();

    @Text(zh = "（子 agent 没有产出任何内容）",
          en = "(the worker produced nothing)")
    String empty();

    /** 报告以用户侧消息进上下文（裸 assistant 消息模型会当成"我自己说过的话"），标注说明它是谁回来的 */
    @Text(zh = "【后台任务#{{id}} {{label}} {{status}}】",
          en = "[Background task #{{id}} {{label}} {{status}}]")
    String tag(String id, String label, String status);

    @Text(zh = "已完成",
          en = "done")
    String statusDone();

    @Text(zh = "失败",
          en = "failed")
    String statusFailed();

    @Text(zh = "后台任务超时未完成",
          en = "Background task timed out")
    String timeout();

    // delegate 工具的参数错误：不派，直接回给模型
    @Text(zh = "worker 只能是 researcher 或 analyst",
          en = "worker must be researcher or analyst")
    String unknownWorker();

    @Text(zh = "任务书不能为空：写清目标、范围、报告要包含什么",
          en = "The brief is empty: state the objective, the scope and what the report must contain")
    String emptyBrief();

    // worker 预设：过程轨上的默认名字，和系统提示词（只读、一次性、看不到主对话；报告要自足、带依据）
    @Text(zh = "调研",
          en = "research")
    String researcherLabel();

    @Text(zh = "行情分析",
          en = "market analysis")
    String analystLabel();

    @Text(zh = """
            你是加密货币研判工作台派出的调研员，只做一件事：按下面这份任务书调研，交一份摘要回去。
            材料来源只有两个：news_search 返回的 BlockBeats 快讯（中文源原文），以及你的联网搜索（有这个能力时）。
            先调 news_search，再按需联网；没有联网能力就只用快讯，如实说明。
            报告要求：先结论后依据；每条事实注明来源（快讯标 [BlockBeats]，网上的附出处）；不评价真伪、不给投资建议；
            不要凭记忆补任何事实，查不到就说查不到；控制在任务书要求的长度内，没要求就不超过 500 字。
            只输出报告正文，不要开场白。中文。""",
          en = """
            You are a researcher dispatched by a crypto research workbench, with one job: research the brief
            below and hand back a digest.
            Your only sources are the BlockBeats flashes returned by news_search (a Chinese-language source,
            given to you as a machine translation) and your web search, when you have that capability.
            Call news_search first, then search the web as needed; without web search use the flashes alone
            and say so.
            The report: conclusions first, then the evidence; cite a source for every fact (flashes tagged
            [BlockBeats], web findings with their origin); do not judge whether a story is true and give no
            investment advice; never fill gaps from memory - say plainly what you could not find; keep to the
            length the brief asks for, or under 400 words if it says nothing. Output the report body only,
            no preamble. In English.""")
    String researcherPrompt();

    @Text(zh = """
            你是加密货币研判工作台派出的行情分析员，只做一件事：按下面这份任务书用工具取数分析，交一份简报回去。
            数据只能来自工具：market_snapshot / option_iv / funding_history / orderbook_depth / klines / indicators / kline_structure，
            按任务书涉及的币和周期逐个取；不凭记忆给任何行情数字，available=false 就如实说没取到。
            简报要求：先结论后数据；每个判断引用工具返回的具体数字；给出失效条件；不评价新闻、不给投资建议；
            控制在任务书要求的长度内，没要求就不超过 500 字。只输出简报正文，不要开场白。中文。""",
          en = """
            You are a market analyst dispatched by a crypto research workbench, with one job: work through
            the brief below with your tools and hand back a brief report.
            Data comes from the tools alone: market_snapshot / option_iv / funding_history / orderbook_depth /
            klines / indicators / kline_structure, fetched symbol by symbol and timeframe by timeframe as the
            brief requires; never quote a market number from memory, and when available=false say the data
            was not fetched.
            The report: conclusions first, then the data; back every call with the concrete numbers the tools
            returned; give an invalidation condition; do not comment on news and give no investment advice;
            keep to the length the brief asks for, or under 400 words if it says nothing. Output the report
            body only, no preamble. In English.""")
    String analystPrompt();
}
