package com.mawai.wiibagent.chat.tools;

import com.mawai.wiibagent.chat.ChatAgentFactory;
import com.mawai.wiibagent.chat.run.ChildRun;
import com.mawai.wiibagent.chat.run.ChildRunRegistry;
import com.mawai.wiibagent.chat.run.WorkerKind;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.llm.ReactLoop;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Function;

import static com.mawai.wiibagent.chat.run.ChildRunWords.CHILD_RUN;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 派后台子 agent 的工具：主 agent 现写任务书、选一个 worker 预设，子 agent 在自己的上下文里跑，
 * 报告经 {@link ChildRunRegistry} 回灌会话。tool-as-agent 与 orchestrator-workers 共用一套子运行时，
 * 区别只在任务书是代码写死（深研判）还是模型现写（这里）。
 * <p>
 * 开关与上限归 {@link ChildRunRegistry#spawn}；这里只管把 worker 建出来、跑完取报告。
 * worker 每批工具调用带着 runId 推给前端（tool_calls），用户点开那条子运行能看到它在做什么。
 */
@Slf4j
public class DelegateToolkit {

    /** 过程轨上的名字别太长 */
    private static final int MAX_LABEL_CHARS = 40;

    private final ChildRunRegistry childRuns;
    /** 按预设现建一个 worker（独享账本），建法在 {@link ChatAgentFactory} */
    private final Function<WorkerKind, ChatAgentFactory.Worker> workers;
    private final long userId;

    public DelegateToolkit(ChildRunRegistry childRuns, Function<WorkerKind, ChatAgentFactory.Worker> workers,
                           long userId) {
        this.childRuns = childRuns;
        this.workers = workers;
        this.userId = userId;
    }

    @Tool(name = "delegate")
    @Text(zh = """
            把一件自足的子任务交给后台 worker agent 去做，立即返回。
            worker 二选一："researcher"（读快讯，端点允许时再联网，交回带出处的调研摘要）
            或 "analyst"（按币取实时行情与指标，交回结构化的行情简报）。
            brief 是整份任务书，一条消息写完：目标、范围（币/时间段/来源）、报告要包含什么、大致多长。
            worker 看不到这段对话里的任何内容。
            立即返回 {runId, status: "running"}：继续回答你现在能答的，不要等待、不要轮询；
            worker 的报告到了你会被唤醒。可同时派多个，上限由用户设置；
            被拒会返回 {error}，这部分就用你自己的工具完成。""",
          en = """
            Hand a self-contained sub-task to a background worker agent and return at once.
            worker: "researcher" (reads the news flashes and, when the endpoint allows, the web; returns a sourced
            digest) or "analyst" (pulls live market data and indicators for symbols; returns a structured brief).
            brief: the whole task in one message - objective, scope (symbols / time range / sources), what the
            report must contain and roughly how long it may be. The worker sees nothing of this conversation.
            Returns {runId, status: "running"} immediately: keep answering what you can, do not wait or poll;
            you will be woken with the worker's report. Several may run at once up to the user's limit;
            a refusal comes back as {error} - then do that part yourself with your own tools.""")
    public String delegate(@ToolParam(description = "researcher | analyst") String worker,
                           @ToolParam(description = "The complete, self-contained task brief for the worker") String brief,
                           @ToolParam(required = false, description = "Short label for the process rail, e.g. 'ETF flows this week'") String label,
                           ToolContext context) {
        WorkerKind kind = WorkerKind.parse(worker);
        if (kind == null) {
            return error(CHILD_RUN.unknownWorker());
        }
        if (brief == null || brief.isBlank()) {
            return error(CHILD_RUN.emptyBrief());
        }
        String shown = label == null || label.isBlank() ? kind.label() : label.strip();
        if (shown.length() > MAX_LABEL_CHARS) {
            shown = shown.substring(0, MAX_LABEL_CHARS) + "…";
        }
        ChildRunRegistry.Spawn spawn = childRuns.spawn(
                new ChildRunRegistry.Spec(ToolRunContext.sessionId(context), userId, ChildRun.Kind.DELEGATE, shown, brief.strip()),
                run -> runWorker(kind, run));
        if (!spawn.started()) {
            return error(spawn.refusal());
        }
        log.info("[Delegate] 派 {} session={} run=#{} label={}", kind, spawn.run().sessionId(), spawn.run().id(), shown);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("runId", spawn.run().id());
        out.put("status", "running");
        out.put("message", CHILD_RUN.started());
        return MAPPER.writeValueAsString(out);
    }

    /** 子运行主体：任务书当唯一的用户消息喂给 worker，最后一条有正文的助手消息就是报告 */
    private String runWorker(WorkerKind kind, ChildRun run) {
        ChatAgentFactory.Worker worker = workers.apply(kind);
        ReactLoop.Listener listener = new ReactLoop.Listener() {
            @Override
            public void message(Message message) {
                // worker 要调工具了：带着 runId 推出去，前端挂进这条子运行的内部。
                // 取消/超时之后模型还可能回一帧带 tool_call 的回复，屏上那条已经结束了，不推
                if (!run.cancelled() && message instanceof AssistantMessage reply && reply.hasToolCalls()) {
                    childRuns.toolCalls(run, reply.getToolCalls());
                }
            }
        };
        ReactLoop.Result result = worker.loop().run(List.of(new UserMessage(run.brief())), run.sessionId(),
                run.cancel(), listener);
        log.info("[Delegate] #{} {} 跑完 modelCalls={} usage={}", run.id(), kind, result.modelCalls(),
                worker.usage().snapshot());
        List<Message> messages = result.messages();
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof AssistantMessage assistant
                    && assistant.getText() != null && !assistant.getText().isBlank()) {
                return assistant.getText();
            }
        }
        return CHILD_RUN.empty();
    }

    private static String error(String message) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("error", message));
    }
}
