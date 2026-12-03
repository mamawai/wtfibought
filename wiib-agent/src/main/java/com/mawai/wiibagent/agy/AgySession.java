package com.mawai.wiibagent.agy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 让 agy 一段一段跑完一个会话：发一段话，等它这一段答完，问要不要下一段，没有就收工。
 * 一段里调哪些工具、调几次模型都是 agy 自己的事，这里只在段与段之间递话。
 * 唤醒、单笔复盘、统一复盘共用；每次都是新起的进程、全新的会话。
 */
@Component
public class AgySession {

    /** 经 MCP 的工具在 agy 那头的名字前缀。它们的调用和结果由 MCP 入口那边报，这里略过 */
    private static final String MCP_TOOL_PREFIX = "mcp_";

    private static final String SUCCESS = "SUCCESS";

    /** 一段答完问一次：reply 是这一段的正文，返回下一段的话；空就结束 */
    @FunctionalInterface
    public interface Stages {
        Optional<String> next(String reply);
    }

    /** 一次模型调用的用量。inputTokens 不含命中缓存的那部分，outputTokens 含思考 */
    public record Usage(long inputTokens, long outputTokens, long cacheReadTokens) {
    }

    /** agy 这头吐出来的过程，用得上哪个接哪个 */
    public interface Listener {

        /** 模型回复的一小段文字 */
        default void text(String delta) {
        }

        /** 一次模型调用结束，这一次的用量 */
        default void modelCallDone(Usage usage) {
        }

        /** agy 自带的工具（联网搜索）被调了，arguments 是参数的 JSON 文本 */
        default void builtinToolCalled(String callId, String name, String arguments) {
        }

        /** 自带的工具做完了。结果正文 agy 不往外给 */
        default void builtinToolDone(String callId, String name) {
        }
    }

    /** 起进程的。单测里换掉它，就不用真的起 agy */
    @FunctionalInterface
    interface Launcher {
        AgyProcess start(AgyLaunch launch) throws IOException;
    }

    /** 真跑时是 {@link AgyCli}；单测里换成喂录好输出的假进程 */
    private final Launcher launcher;

    @Autowired
    public AgySession(AgyCli cli) {
        this(cli::start);
    }

    /** 单测用：换一个起进程的 */
    AgySession(Launcher launcher) {
        this.launcher = launcher;
    }

    /**
     * 跑完返回各段的正文，一段一条。任何一段没成（状态不是成功、正文是空的、输出断了）抛 {@link AgyFailure}。
     * 返回或抛出时进程一定已经不在了。不是为主人起的直接抛，进程不起。
     *
     * @param opening 第一段的话
     * @param stop    完成它就杀进程（到点、服务关停）
     */
    public List<String> run(AgyLaunch launch, String opening, Stages stages, Listener listener,
                            CompletableFuture<Void> stop) throws Exception {
        // 起 agy 的路只有这一条，闸放在这里：不是主人的，谁来调都起不了
        if (!AgyOwner.is(launch.userId())) {
            throw new IllegalStateException("agy 只给主人的 trader 用，userId=" + launch.userId());
        }
        AgyProcess process = launcher.start(launch);
        // 这条线程卡在读输出上，打断叫不醒它；杀掉进程输出就断，才往下走
        stop.thenRun(process::kill);
        try {
            List<String> replies = new ArrayList<>();
            String instruction = opening;
            while (instruction != null) {
                try {
                    process.writeLine(MAPPER.writeValueAsString(MAPPER.createObjectNode().put("event", "user")
                            .set("message", MAPPER.createObjectNode().put("content", instruction))));
                } catch (IOException _) {
                    // 它没把这段话读完就退了（没登录、模型名不认）：原因在它的输出里，接着往下读
                }
                AgyEvent.Result result = awaitResult(process, listener);
                // 工具没放行时状态照样是成功，只是正文是空的
                if (!SUCCESS.equals(result.status()) || result.response().isBlank()) {
                    throw new AgyFailure(result.status(), result.error(), null, process.stderr());
                }
                replies.add(result.response());
                instruction = stages.next(result.response()).orElse(null);
            }
            process.closeInput();
            process.waitFor();
            return replies;
        } finally {
            process.kill();
        }
    }

    /** 读到这一段的 result 为止，沿途的文字、用量、自带工具报给 listener */
    private static AgyEvent.Result awaitResult(AgyProcess process, Listener listener) throws Exception {
        String line;
        while ((line = process.readLine()) != null) {
            switch (AgyEvent.parse(line)) {
                case AgyEvent.Reply reply -> {
                    if (!reply.delta().isEmpty()) {
                        listener.text(reply.delta());
                    }
                    if (reply.usage() != null) {
                        listener.modelCallDone(reply.usage());
                    }
                }
                case AgyEvent.Tool tool -> {
                    if (!tool.name().startsWith(MCP_TOOL_PREFIX)) {
                        String callId = "agy-step-" + tool.step();
                        if (tool.done()) {
                            listener.builtinToolDone(callId, tool.name());
                        } else {
                            listener.builtinToolCalled(callId, tool.name(), tool.arguments());
                        }
                    }
                }
                case AgyEvent.Result result -> {
                    return result;
                }
                case null -> {
                }
            }
        }
        throw new AgyFailure(null, null, process.waitFor(), process.stderr());
    }
}
