package com.mawai.wiibagent.llm;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

/**
 * 叶子 agent 的 ReAct 循环：调模型 → 有 tool_call 就执行 → 回执接回历史 → 再调模型，直到模型不再要工具。
 * 一个 agent 一份实例（工具表与各步骤绑死在建造参数上），每次 {@link #run} 从 0 起算模型调用数，
 * "单次运行"这个作用域天然成立，不需要显式清零。
 * <p>
 * 建造参数：{@code client} 调模型的客户端（必填）、{@code limiter} 调用保险丝（必填）、
 * {@code streaming} 走流式还是阻塞（缺省阻塞）、{@code gate} 工具执行前的闸门（可空，如审批卡）、
 * {@code trace} 工具调用轨迹（可空）、
 * {@code serialTools} 不许与同批别的调用并发的工具名（缺省空）、
 * {@code stopWhen} 每批回执入历史后问一次、true 就结束本次运行（缺省从不，如已经向用户提了问）、
 * {@code stages} 分段（可空）：模型纯文本答完一段就问一次，有下一段就追加 user 消息接着跑。
 * <p>
 * 同一条回复里的多个 tool_call 并发执行（虚拟线程），回执仍按 tool_call 顺序配对合成一条；
 * 批内出现 serialTools 里的任一工具，整批退回按原顺序串行。
 * <p>
 * 分段：一次运行拆成几段问，前一段的开场白、工具往返、答复全留在历史里，后一段的模型看得见。
 * 模型给出纯文本（不再要工具）就是这一段答完，问 {@link Stages#next} 有没有下一段：有就追加进历史接着调模型，
 * 没有才结束。预算在工具边用尽（占位回执收束）时同样问：下一段照样追加、只带"已用尽"标记，
 * 让它收尾而不是整轮没结论；所以模型调用数最多比上限多出段数减一。只剩最后一次调用时问到的也标已用尽：
 * 下一段再要工具就只有占位回执，得让它直接收尾。
 * <p>
 * 三条顺序约束，写反了代码照跑什么都不报错：
 * <ul>
 *   <li><b>轨迹在保险丝外层</b>：模型给出 tool_call 就记，被保险丝拦下没执行的那批也记——
 *       整理记忆要看的是"模型想调什么"</li>
 *   <li><b>保险丝在闸门外层</b>：到上限直接补占位回执收尾，不再问闸门。反过来会出现
 *       "闸门弹了审批卡，但模型已经没配额把这件事告诉用户"</li>
 *   <li><b>收尾提示贴本轮回执</b>：倒数第二次调用（最后一次能执行工具）的回执末尾贴预算已尽提示，
 *       闸门合成的回执同样要贴——下一次模型调用直接收尾，不撞上限硬切</li>
 * </ul>
 * 流式聚合按帧拼：空 results 的帧丢掉，文本顺序拼接，toolCalls 按 id 取并集先到先得保序，
 * 消息 metadata 与 media 取<b>末帧</b>的——自研模型把原始内容块（思考块 signature、搜索结果密文）
 * 挂在收尾帧消息的 metadata 上，回传全靠这一条。
 * <p>
 * 中断信号两个检查点：模型答完之后（不再执行工具）、工具回执入历史之后（不再调模型）。
 * 两处都是正常退出循环，把已有历史交出去，不抛异常。
 * <p>
 * 每次调模型前从 {@link Listener#inbox()} 取一次外部到达的消息追加到尾部（子运行报告），只追加不插入。
 * <p>
 * ToolContext 只带会话号（{@link #SESSION_KEY}）：仓库里所有工具就读这一个键。
 */
public final class ReactLoop {

    /** ToolContext 里的会话号键，工具方法体用它读当前会话（见 {@code ToolRunContext}） */
    public static final String SESSION_KEY = "session_id";

    /** 正在执行的这次工具调用的 tool_call id：工具自己记的动作带上它，事后按它和轨迹对上 */
    public static final ScopedValue<String> TOOL_CALL_ID = ScopedValue.newInstance();

    /**
     * 工具执行前的闸门：返回非空就用它顶掉这批工具的真实执行（如审批卡先占位）。
     * 返回的回执要覆盖 reply 里的每一个 tool_call，少一个就是孤儿。
     */
    public interface ToolGate {
        Optional<ToolResponseMessage> intercept(String sessionId, AssistantMessage reply);
    }

    /**
     * 分段供给：模型纯文本答完一段时问一次，返回下一段的 user 消息；空就结束本次运行。
     * budgetExhausted=true 是模型调用只剩最后一次或已到上限：追加的这段只能收尾，再要工具只会拿到未执行占位。
     */
    public interface Stages {
        Optional<UserMessage> next(boolean budgetExhausted);
    }

    /** 过程回调 */
    public interface Listener {
        /** 流式每帧原样给一份，先于聚合；results 为空的帧已过滤，取 {@code getResults().getFirst()} 即可 */
        default void chunk(ChatResponse frame) {
        }

        /** 每条新进历史的消息，含保险丝补的占位回执 */
        default void message(Message message) {
        }

        /** 每次调模型前取一次：这段时间到达的外部消息（子运行报告），追加到历史尾部再调；缺省没有 */
        default List<Message> inbox() {
            return List.of();
        }
    }

    private static final Listener NONE = new Listener() {
    };

    /** 同批工具并发用。工具全程阻塞在上游 IO 上，不能用 commonPool：容器里就一两个线程 */
    private static final ExecutorService TOOL_EXECUTOR = Executors.newVirtualThreadPerTaskExecutor();

    /** @param messages 收束时的完整历史（含入参那几条） @param modelCalls 本次运行模型被调了几次 */
    public record Result(List<Message> messages, int modelCalls) {
    }

    private final LlmClient client;
    /** 按工具名查 callback，就是 client 挂给模型的那份表 */
    private final Map<String, ToolCallback> toolsByName = new LinkedHashMap<>();
    private final boolean streaming;
    private final ModelCallLimiter limiter;
    private final ToolGate gate;
    private final ToolCallTraceHook trace;
    private final Set<String> serialTools;
    private final BooleanSupplier stopWhen;
    private final Stages stages;

    private ReactLoop(Builder builder) {
        this.client = builder.client;
        client.tools().forEach(tool -> toolsByName.put(tool.getToolDefinition().name(), tool));
        this.streaming = builder.streaming;
        this.limiter = builder.limiter;
        this.gate = builder.gate;
        this.trace = builder.trace;
        this.serialTools = builder.serialTools;
        this.stopWhen = builder.stopWhen;
        this.stages = builder.stages;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {

        private LlmClient client;
        private boolean streaming;
        private ModelCallLimiter limiter;
        private ToolGate gate;
        private ToolCallTraceHook trace;
        private Set<String> serialTools = Set.of();
        private BooleanSupplier stopWhen = () -> false;
        private Stages stages;

        /** 调模型的客户端，必填 */
        public Builder client(LlmClient client) {
            this.client = client;
            return this;
        }

        /** true=走流式（答案要逐字推给前端），缺省阻塞 */
        public Builder streaming(boolean streaming) {
            this.streaming = streaming;
            return this;
        }

        /** 模型调用保险丝，必填 */
        public Builder limiter(ModelCallLimiter limiter) {
            this.limiter = limiter;
            return this;
        }

        /** 工具执行前的闸门，可空 */
        public Builder gate(ToolGate gate) {
            this.gate = gate;
            return this;
        }

        /** 工具调用轨迹，可空 */
        public Builder trace(ToolCallTraceHook trace) {
            this.trace = trace;
            return this;
        }

        /** 不许与同批别的调用并发的工具名（改账户状态那类）；批内出现任一个，整批按原顺序串行 */
        public Builder serialTools(Set<String> serialTools) {
            this.serialTools = Set.copyOf(serialTools);
            return this;
        }

        /** 每批工具回执入历史后问一次，true 就结束本次运行、不再调模型（如已经向用户提了问） */
        public Builder stopWhen(BooleanSupplier stopWhen) {
            this.stopWhen = stopWhen;
            return this;
        }

        /** 分段供给，可空：模型纯文本答完一段就问一次，有下一段就追加 user 消息接着跑 */
        public Builder stages(Stages stages) {
            this.stages = stages;
            return this;
        }

        public ReactLoop build() {
            Objects.requireNonNull(client, "client 不能为空：ReactLoop 得有调模型的客户端才转得起来");
            Objects.requireNonNull(limiter, "limiter 不能为空：没有保险丝的 ReAct 循环会一路烧 token");
            return new ReactLoop(this);
        }
    }

    /**
     * 跑一轮到底。sessionId / cancel / listener 都可空（listener 为空用空实现）。
     *
     * @param input  起始历史，原表不动，返回的是新表
     * @param cancel 中断信号，完成即中断；流式路径还会把取消传到模型层掐断在途流
     */
    public Result run(List<Message> input, String sessionId, CompletableFuture<Void> cancel, Listener listener) {
        List<Message> messages = new ArrayList<>(input);
        Listener sink = listener == null ? NONE : listener;
        int calls = 0;
        while (true) {
            // 收件箱只追加在尾部，不往中间插
            for (Message arrived : sink.inbox()) {
                messages.add(arrived);
                sink.message(arrived);
            }
            calls++;
            AssistantMessage reply = streaming
                    ? streamAndAggregate(messages, cancel, sink)
                    : Objects.requireNonNull(client.execute(messages).getResult(), "模型没有返回任何内容").getOutput();
            messages.add(reply);
            sink.message(reply);
            if (!reply.hasToolCalls()) {
                // 纯文本：这一段答完。有下一段就追加接着跑，没有就收工
                if (!nextStage(messages, sink, cancel, calls)) {
                    break;
                }
                continue;
            }
            if (cancelled(cancel)) {
                break;      // 检查点①：模型答完就被叫停，工具不执行了
            }
            if (trace != null) {
                trace.record(reply);    // 轨迹在保险丝外层：被拦下没执行的也要记
            }
            if (calls >= limiter.limit()) {
                ToolResponseMessage placeholder = limiter.placeholders(reply);
                messages.add(placeholder);
                sink.message(placeholder);
                // 预算在工具边用尽：下一段照样进，让它收尾；再要工具还是只有占位
                if (!nextStage(messages, sink, cancel, calls)) {
                    break;
                }
                continue;
            }
            ToolResponseMessage responses = gate == null ? null : gate.intercept(sessionId, reply).orElse(null);
            if (responses == null) {
                responses = executeTools(reply, sessionId);
            }
            if (calls == limiter.limit() - 1) {
                responses = limiter.withLastCallNotice(responses);
            }
            messages.add(responses);
            sink.message(responses);
            if (cancelled(cancel)) {
                break;      // 检查点②：工具回执已入历史，但不再拿它去调模型
            }
            if (stopWhen.getAsBoolean()) {
                break;      // 调用方说收工：回执已入历史，本次运行到此为止
            }
        }
        return new Result(messages, calls);
    }

    private static boolean cancelled(CompletableFuture<Void> cancel) {
        return cancel != null && cancel.isDone();
    }

    /** 问分段要下一段：有就追加进历史、返回 true 让循环接着调模型；没分段、没下一段或已被叫停返回 false */
    private boolean nextStage(List<Message> messages, Listener sink, CompletableFuture<Void> cancel, int calls) {
        if (stages == null || cancelled(cancel)) {
            return false;
        }
        // 只剩最后一次调用也算用尽：下一段再要工具就只有占位回执
        UserMessage next = stages.next(calls >= limiter.limit() - 1).orElse(null);
        if (next == null) {
            return false;
        }
        messages.add(next);
        sink.message(next);
        return true;
    }

    /**
     * 执行一批工具，结果按 tool_call 顺序一一配对合成一条回执。
     * 批内没有串行工具就并发跑；有一个就整批按原顺序串行，不拆成"并行的先跑、串行的排后面"——
     * 账户状态类工具不该和同批任何别的调用交错。
     */
    private ToolResponseMessage executeTools(AssistantMessage reply, String sessionId) {
        ToolContext context = new ToolContext(sessionId == null ? Map.of() : Map.of(SESSION_KEY, sessionId));
        List<AssistantMessage.ToolCall> calls = reply.getToolCalls();
        boolean parallel = calls.size() > 1 && calls.stream().noneMatch(call -> serialTools.contains(call.name()));
        List<String> results = parallel
                ? callInParallel(calls, context)
                : calls.stream().map(call -> callTool(call, context)).toList();
        List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>(calls.size());
        for (int i = 0; i < calls.size(); i++) {
            AssistantMessage.ToolCall call = calls.get(i);
            responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), results.get(i)));
        }
        return ToolResponseMessage.builder().responses(responses).build();
    }

    private String callTool(AssistantMessage.ToolCall toolCall, ToolContext context) {
        return callTool(toolsByName, toolCall.name(), toolCall.id(), toolCall.arguments(), context);
    }

    /**
     * 单个工具调用，执行期间 {@link #TOOL_CALL_ID} 是这次调用的 id；工具名对不上就回执报错并列出可用工具。
     * agy 跑的那一轮，工具调用是经 MCP 一次一次进来的，也从这里走
     */
    public static String callTool(Map<String, ToolCallback> tools, String name, String callId, String arguments,
                                  ToolContext context) {
        ToolCallback callback = tools.get(name);
        return callback == null
                ? "ERROR: unknown tool \"" + name + "\", available tools: " + String.join(", ", tools.keySet())
                : ScopedValue.where(TOOL_CALL_ID, callId).call(() -> callback.call(arguments, context));
    }

    /**
     * 全部提交再按提交顺序收，谁先完成不影响回执顺序。
     * 工具失败正常是回执不是异常（LocalizedToolCallbacks.FailureAsResult），这里收到的异常原样抛出，其余在途调用取消。
     */
    private List<String> callInParallel(List<AssistantMessage.ToolCall> calls, ToolContext context) {
        List<Future<String>> futures = calls.stream()
                .map(call -> TOOL_EXECUTOR.submit(() -> callTool(call, context)))
                .toList();
        List<String> results = new ArrayList<>(futures.size());
        try {
            for (Future<String> future : futures) {
                results.add(future.get());
            }
        } catch (InterruptedException e) {
            futures.forEach(future -> future.cancel(true));
            Thread.currentThread().interrupt();
            throw new IllegalStateException("工具执行被中断", e);
        } catch (ExecutionException e) {
            futures.forEach(future -> future.cancel(true));
            throw e.getCause() instanceof RuntimeException cause ? cause : new IllegalStateException(e.getCause());
        }
        return results;
    }

    /**
     * 在调用线程上逐帧消费并聚合。不用 forEachAsync：那样每帧叠一层栈帧，长回答会 StackOverflowError。
     * 每帧先看 cancel：信号掐上游那一刻队列里可能还排着几帧，点了停止就不再上屏也不进历史。
     * try-with-resources：中途抛出或提前退出时取消订阅，上游连接不留着。
     */
    private AssistantMessage streamAndAggregate(List<Message> messages, CompletableFuture<Void> cancel,
                                                Listener listener) {
        AssistantMessage aggregated = null;
        try (Stream<ChatResponse> frames = client.streamingExecute(messages, cancel).toStream()) {
            Iterator<ChatResponse> iterator = frames.iterator();
            while (!cancelled(cancel) && iterator.hasNext()) {
                ChatResponse frame = iterator.next();
                if (frame.getResults().isEmpty()) {
                    continue;
                }
                listener.chunk(frame);
                aggregated = merge(aggregated, frame.getResults().getFirst().getOutput());
            }
        }
        if (aggregated == null) {
            if (cancelled(cancel)) {
                // 用户刚点停止就把流掐断了，一帧都没来。返空消息，循环在检查点①正常退出
                return AssistantMessage.builder().content("").build();
            }
            throw new IllegalStateException("模型流没有返回任何帧");
        }
        return aggregated;
    }

    /** 文本拼接（帧的 text 可为 null）；metadata 与 media 取当前这条的，末帧的原始内容块靠它回传 */
    private static AssistantMessage merge(AssistantMessage last, AssistantMessage current) {
        if (last == null) {
            return current;
        }
        return AssistantMessage.builder()
                .content(Objects.requireNonNullElse(last.getText(), "") + Objects.requireNonNullElse(current.getText(), ""))
                .properties(current.getMetadata())
                .toolCalls(mergeToolCalls(last.getToolCalls(), current.getToolCalls()))
                .media(current.getMedia())
                .build();
    }

    /** 按 id 取并集，同 id 先到先得；LinkedHashMap 保住到达顺序 */
    private static List<AssistantMessage.ToolCall> mergeToolCalls(List<AssistantMessage.ToolCall> last,
                                                                  List<AssistantMessage.ToolCall> current) {
        if (last.isEmpty()) {
            return current;
        }
        if (current.isEmpty()) {
            return last;
        }
        Map<String, AssistantMessage.ToolCall> merged = new LinkedHashMap<>();
        last.forEach(toolCall -> merged.put(toolCall.id(), toolCall));
        current.forEach(toolCall -> merged.putIfAbsent(toolCall.id(), toolCall));
        return List.copyOf(merged.values());
    }
}
