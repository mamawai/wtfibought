package com.mawai.wiibagent.agy;

import java.nio.file.Path;
import java.util.List;

/**
 * 起一个 agy 进程要的东西。
 *
 * @param userId       为哪个用户起的：不是主人就起不来（{@link AgyOwner}）
 * @param workspace   工作目录：agy 在这里启动，配置从它下面的 .agents/ 读。同一个目录同一时刻只能有一轮在用
 * @param agent        custom agent 的名字
 * @param model        模型名，`agy models` 列出来的那种（自带档位）
 * @param systemPrompt 系统提示词，写成 custom agent 的正文
 * @param builtinTools 许它用的 agy 自带工具（如 search_web），空表就一个都不给
 * @param run          这一轮的登记：有它就接上 MCP 工具和钩子；null 就什么都不接（统一复盘那种不带工具的）
 */
public record AgyLaunch(long userId, Path workspace, String agent, String model, String systemPrompt,
                        List<String> builtinTools, AgyRun run) {
}
