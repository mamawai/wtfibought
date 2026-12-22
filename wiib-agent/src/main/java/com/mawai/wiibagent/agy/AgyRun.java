package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import com.mawai.wiibagent.llm.ReactLoop;
import com.mawai.wiibagent.llm.ToolCallTraceHook;
import com.mawai.wiibcommon.enums.AgentLang;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * agy 跑的一轮在 wiib-agent 这头的样子。循环在 agy 进程里：它经 MCP 来调工具、经钩子来报"要调模型了"，
 * 两边都按令牌找到这个对象。这里只做三件事：执行它要的工具、数它调了几次模型、记下调过哪些工具。
 * <p>
 * 预算的规矩和 ReactLoop 那条路一样，用的是同一个 {@link ModelCallLimiter}：只剩最后一次时在工具回执末尾贴一句提示，到上限后工具不再执行、回未执行占位。
 * <p>
 * agy 把同一条回复里的几个工具调用按顺序一个一个发过来，不并发，所以这里不排先后。
 */
public final class AgyRun {

    /** agy 那头打过来的事：要调模型了、要调工具了 */
    public interface Listener {

        /** agy 要调第 number 次模型了（从 1 数）。返回这时要插进对话的话，每条作为一条 user 消息；没有就给空表 */
        List<String> beforeModelCall(int number);

        /** agy 要调一个工具，arguments 是参数的 JSON 文本 */
        void toolCalled(String callId, String name, String arguments);

        /** 工具做完了 */
        void toolResult(String callId, String name, String result);

        /** 预算到上限，这次没执行，result 是那句占位 */
        void toolSkipped(String callId, String name, String result);
    }

    /** 和 ReactLoop 没有会话号时给工具的一样：空的 */
    private static final ToolContext NO_CONTEXT = new ToolContext(Map.of());

    private final String token;
    /** 这一轮用哪门语言，开轮时记下：agy 的请求从 HTTP 线程打进来，那上面没有 */
    private final AgentLang lang = LangScope.current();
    private final Map<String, ToolCallback> tools = new LinkedHashMap<>();
    /** 模型调用预算：上限、到上限后回的未执行占位、只剩最后一次时贴的提示 */
    private final ModelCallLimiter limiter;
    private final Listener listener;
    private final ToolCallTraceHook trace = new ToolCallTraceHook();
    /** 模型已经被调了几次，钩子每报一次加一 */
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicInteger callSeq = new AtomicInteger();

    /** 守着下面两个：收尾要等在途的调用做完 */
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition idle = lock.newCondition();
    private int inFlight;
    private boolean closed;

    AgyRun(String token, List<ToolCallback> tools, ModelCallLimiter limiter, Listener listener) {
        this.token = token;
        tools.forEach(tool -> this.tools.put(tool.getToolDefinition().name(), tool));
        this.limiter = limiter;
        this.listener = listener;
    }

    /** 这一轮的令牌，写进 agy 的 MCP 和钩子配置里 */
    public String token() {
        return token;
    }

    /** 给 agy 的工具清单 */
    public List<ToolDefinition> toolDefinitions() {
        return tools.values().stream().map(ToolCallback::getToolDefinition).toList();
    }

    /** agy 要调模型了（钩子每次调模型前打过来）：计数加一，返回这时要插进对话的话 */
    public List<String> beforeModelCall() {
        return LangScope.call(lang, () -> listener.beforeModelCall(modelCalls.incrementAndGet()));
    }

    public int modelCalls() {
        return modelCalls.get();
    }

    /** 调过的工具，一次一行：工具名、调用 id、参数；被预算拦下没执行的也在，agy 自带的工具也在 */
    public List<ObjectNode> calls() {
        return trace.calls();
    }

    /** agy 调了它自带的工具（联网搜索）：不经这里执行，只记一行 */
    public void recordBuiltin(String callId, String name, String arguments) {
        trace.record(name, callId, arguments);
    }

    /**
     * 执行 agy 要的一次工具调用，返回回执。这一轮已经收尾的不执行，返回空。
     * 执行期间 {@link ReactLoop#TOOL_CALL_ID} 是这次调用的 id，工具自己记的动作靠它和 {@link #calls()} 对上。
     *
     * @param arguments 参数的 JSON 文本
     */
    public Optional<String> call(String name, String arguments) {
        if (!enter()) {
            return Optional.empty();
        }
        try {
            return Optional.of(LangScope.call(lang, () -> execute(name, arguments)));
        } finally {
            exit();
        }
    }

    private String execute(String name, String arguments) {
        String callId = "agy-" + callSeq.incrementAndGet();
        trace.record(name, callId, arguments);
        listener.toolCalled(callId, name, arguments);
        int calls = modelCalls.get();
        if (calls >= limiter.limit()) {
            listener.toolSkipped(callId, name, limiter.notExecuted());
            return limiter.notExecuted();
        }
        String result = ReactLoop.callTool(tools, name, callId, arguments, NO_CONTEXT);
        // 哪一个是这次回复的最后一个工具调用这里看不出来，所以这一批的每条回执都贴
        if (calls == limiter.limit() - 1) {
            result = limiter.withLastCallNotice(result);
        }
        listener.toolResult(callId, name, result);
        return result;
    }

    /** 收尾：之后来的调用不再执行；等在途的做完，最多等 wait */
    void close(Duration wait) {
        long left = wait.toNanos();
        lock.lock();
        try {
            closed = true;
            while (inFlight > 0 && left > 0) {
                left = idle.awaitNanos(left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            lock.unlock();
        }
    }

    private boolean enter() {
        lock.lock();
        try {
            if (closed) {
                return false;
            }
            inFlight++;
            return true;
        } finally {
            lock.unlock();
        }
    }

    private void exit() {
        lock.lock();
        try {
            if (--inFlight == 0) {
                idle.signalAll();
            }
        } finally {
            lock.unlock();
        }
    }
}
