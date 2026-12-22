package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.llm.WebSearchTool;
import com.mawai.wiibagent.trader.trade.TradeActions;
import org.springframework.ai.chat.messages.AssistantMessage;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 一次唤醒的过程轨迹：纯数据。运行线程写、订阅者连上时读，方法全同步。
 * 每个变更方法返回要外发的帧（事件名 + data），hub 原样扇出；
 * {@link #replay} 按当前状态合成回放帧；{@link #toJson} 是落库形状。
 * 不认识 SSE、Spring 容器。
 */
public final class WakeTrace {

    /** 普通工具回执的预览长度，联网搜索保留全文 */
    public static final int PREVIEW_CHARS = 2000;
    /** 落库形状版本 */
    private static final int VERSION = 1;
    /** 工具"没取到数据"的回执都以它开头：数据工具自己回的，和工具抛异常被接成的结果，是同一个形状 */
    private static final String UNAVAILABLE_HEAD = "{\"available\":false";

    /** 一帧：SSE 事件名 + data */
    public record Frame(String event, ObjectNode data) {
    }

    /** 模型想调的一个工具；args 是解析后的 JSON 对象，解析不了给原字符串 */
    record ToolCall(String id, String name, Object args) {
        ObjectNode json() {
            ObjectNode o = MAPPER.createObjectNode().put("id", id).put("name", name);
            return args instanceof JsonNode node ? o.set("args", node) : o.put("args", (String) args);
        }
    }

    /** 一条工具回执；联网搜索的 preview 是全文，其余是预览 */
    record ToolResult(String id, String name, String status, String preview) {
        ObjectNode json() {
            return MAPPER.createObjectNode().put("id", id).put("name", name)
                    .put("status", status).put("preview", preview);
        }
    }

    /** 第 n 段开场白（第 2 段起；第 1 段在 prompt 里）：从第 call 次模型调用开始 */
    record Stage(int n, String instruction, int call) {
        ObjectNode json() {
            return MAPPER.createObjectNode().put("n", n).put("call", call).put("instruction", instruction);
        }
    }

    /** 第 n 次模型调用：正文 + 想调的工具 + 回执；endedAt 空=进行中 */
    static final class Call {
        final int n;
        final StringBuilder text = new StringBuilder();
        final List<ToolCall> toolCalls = new ArrayList<>();
        final List<ToolResult> results = new ArrayList<>();
        final long startedAt = System.currentTimeMillis();
        Long endedAt;

        Call(int n) {
            this.n = n;
        }

        /** 没正文也没 toolCalls */
        boolean empty() {
            return text.isEmpty() && toolCalls.isEmpty();
        }

        ArrayNode toolCallsJson() {
            ArrayNode arr = MAPPER.createArrayNode();
            toolCalls.forEach(tc -> arr.add(tc.json()));
            return arr;
        }

        ObjectNode json() {
            ArrayNode rs = MAPPER.createArrayNode();
            results.forEach(r -> rs.add(r.json()));
            return MAPPER.createObjectNode()
                    .put("n", n)
                    .put("text", text.toString())
                    .put("startedAt", startedAt)
                    .put("endedAt", endedAt)
                    .set("toolCalls", toolCallsJson())
                    .set("results", rs);
        }
    }

    final long traderId;
    private final String kind;
    /** 这一轮只处理的那个币；整盘轮为 null */
    private final String symbol;
    private final long wakeTime;
    private final long startedAt = System.currentTimeMillis();
    private final long budgetSeconds;
    private final BigDecimal equity;
    private final int positions;
    private final int pendingOrders;
    private String promptSystem;
    private String promptInstruction;
    private final List<Call> calls = new ArrayList<>();
    private final List<Stage> stages = new ArrayList<>();
    /** 收尾块，非空=本轮已结束 */
    private ObjectNode end;

    public WakeTrace(long traderId, String kind, String symbol, long wakeTime, long budgetSeconds,
                     BigDecimal equity, int positions, int pendingOrders) {
        this.traderId = traderId;
        this.kind = kind;
        this.symbol = symbol;
        this.wakeTime = wakeTime;
        this.budgetSeconds = budgetSeconds;
        this.equity = equity;
        this.positions = positions;
        this.pendingOrders = pendingOrders;
    }

    // ========== 变更：每个返回要外发的帧 ==========

    /** 唤醒开始帧；回放的第一帧也是它 */
    public synchronized Frame runStart() {
        return new Frame("run_start", MAPPER.createObjectNode()
                .put("kind", kind)
                .put("symbol", symbol)
                .put("wakeTime", wakeTime)
                .put("budgetSeconds", budgetSeconds)
                .put("equity", equity)
                .put("positions", positions)
                .put("pendingOrders", pendingOrders)
                .put("startedAt", startedAt));
    }

    public synchronized Frame prompt(String system, String instruction) {
        promptSystem = system;
        promptInstruction = instruction;
        return promptFrame();
    }

    /**
     * 第 n 次模型调用开始（1 起）。上一个 call 还没出过字也没结束就复用它，不另起：
     * 占位回执之后紧跟分段，回执和分段各报一次开始，其实是同一次调用
     */
    public synchronized Frame callStart() {
        Call call = pendingCall();
        if (call == null) {
            call = new Call(calls.size() + 1);
            calls.add(call);
        }
        return modelStart(call);
    }

    /** 下一段开场白追加进了历史：记下它从第几次调用开始 */
    public synchronized Frame stage(String instruction) {
        Call pending = pendingCall();
        Stage stage = new Stage(stages.size() + 2, instruction, pending == null ? calls.size() + 1 : pending.n);
        stages.add(stage);
        return stageFrame(stage);
    }

    /** 已开始但还没出字、没结束的末尾 call；没有给 null */
    private Call pendingCall() {
        return !calls.isEmpty() && calls.getLast().empty() && calls.getLast().endedAt == null ? calls.getLast() : null;
    }

    /** 模型文本增量，攒进当前 call */
    public synchronized Frame token(String text) {
        Call call = calls.getLast();
        call.text.append(text);
        return new Frame("token", MAPPER.createObjectNode().put("call", call.n).put("text", text));
    }

    /** 一次模型调用结束：text 整段覆盖攒的增量，toolCalls 记下 */
    public synchronized Frame callEnd(String text, List<AssistantMessage.ToolCall> toolCalls) {
        Call call = calls.getLast();
        call.text.setLength(0);
        if (text != null) {
            call.text.append(text);
        }
        for (AssistantMessage.ToolCall tc : toolCalls) {
            call.toolCalls.add(new ToolCall(tc.id(), tc.name(), parseArgs(tc.arguments())));
        }
        call.endedAt = System.currentTimeMillis();
        return modelEnd(call);
    }

    /**
     * 工具回执：还原原文定状态，联网搜索保留全文。
     * 状态认交易工具写在开头的前缀；工具回"没取到数据"（{@code {"available":false...}}）的单算一种
     */
    public synchronized Frame toolResult(String id, String name, String responseData) {
        String text = plainText(responseData);
        return addResult(id, name, text,
                text.startsWith(UNAVAILABLE_HEAD) ? TradeActions.UNAVAILABLE : TradeActions.replyStatus(text));
    }

    /** 保险丝补的占位回执：这次调用没执行 */
    public synchronized Frame toolSkipped(String id, String name, String responseData) {
        return addResult(id, name, plainText(responseData), TradeActions.NOT_ATTEMPTED);
    }

    /** 回执记到发起这次工具调用的那次模型调用上 */
    private Frame addResult(String id, String name, String text, String status) {
        Call call = callOf(id);
        String preview = !WebSearchTool.NAME.equals(name) && text.length() > PREVIEW_CHARS
                ? text.substring(0, PREVIEW_CHARS) : text;
        ToolResult result = new ToolResult(id, name, status, preview);
        call.results.add(result);
        return toolResultFrame(call, result);
    }

    /**
     * 哪一次模型调用发起的这个工具调用，从后往前找；没记过这个调用就算最后一次的。
     * 多半就是最后一次；agy 自带工具做完的消息会晚到，那时可能已经开了下一次
     */
    private Call callOf(String toolCallId) {
        for (Call call : calls.reversed()) {
            // 有的网关不给调用 id，两边都是 null
            if (call.toolCalls.stream().anyMatch(tc -> Objects.equals(tc.id(), toolCallId))) {
                return call;
            }
        }
        return calls.getLast();
    }

    /**
     * 工具返回纯文本时，回执是一行带引号、换行转义过的 JSON 字符串（Spring 的结果转换器转的），这里还原成原文；
     * 返回 JSON 的回执不动。预算提示贴在换行后面（见 ModelCallLimiter），原样接回去
     */
    private static String plainText(String responseData) {
        if (!responseData.startsWith("\"")) {
            return responseData;
        }
        int cut = responseData.indexOf('\n');
        return cut < 0 ? MAPPER.readValue(responseData, String.class)
                : MAPPER.readValue(responseData.substring(0, cut), String.class) + responseData.substring(cut);
    }

    /**
     * 收尾。末尾没正文也没 toolCalls 的空 call 丢掉（保险丝跳 END 后多起的那一个）；
     * 分段起始的那个留着，分界和它的开场白才有地方挂
     */
    public synchronized Frame end(String status, String error, BigDecimal equity, Integer latencyMs,
                                  Integer modelCalls, Long totalTokens) {
        if (!calls.isEmpty() && calls.getLast().empty()
                && stages.stream().noneMatch(s -> s.call() == calls.getLast().n)) {
            calls.removeLast();
        }
        end = MAPPER.createObjectNode()
                .put("status", status)
                .put("error", error)
                .put("equity", equity)
                .put("latencyMs", latencyMs)
                .put("modelCalls", modelCalls)
                .put("totalTokens", totalTokens);
        return new Frame("run_end", end.deepCopy());
    }

    // ========== 读 ==========

    /**
     * 中途连上的回放：run_start → prompt → 已结束的 call 发 model_end + 它的 tool_result
     * → 进行中的 call 发 model_start + 一帧累计 token。从某次调用开始的分段，帧排在那次调用之前。
     */
    public synchronized List<Frame> replay() {
        List<Frame> frames = new ArrayList<>();
        frames.add(runStart());
        if (promptSystem != null) {
            frames.add(promptFrame());
        }
        for (Call call : calls) {
            for (Stage stage : stages) {
                if (stage.call() == call.n) {
                    frames.add(stageFrame(stage));
                }
            }
            if (call.endedAt != null) {
                frames.add(modelEnd(call));
                for (ToolResult r : call.results) {
                    frames.add(toolResultFrame(call, r));
                }
            } else {
                frames.add(modelStart(call));
                if (!call.text.isEmpty()) {
                    frames.add(new Frame("token", MAPPER.createObjectNode()
                            .put("call", call.n).put("text", call.text.toString())));
                }
            }
        }
        // 分段已记、它那次调用还没开始：帧也发，接下来的 model_start 才认得出是新一段
        for (Stage stage : stages) {
            if (stage.call() > calls.size()) {
                frames.add(stageFrame(stage));
            }
        }
        return frames;
    }

    /** 落库形状（含 prompt，读接口按是不是委托人剥） */
    public synchronized String toJson() {
        ArrayNode callsJson = MAPPER.createArrayNode();
        calls.forEach(c -> callsJson.add(c.json()));
        ObjectNode out = MAPPER.createObjectNode()
                .put("v", VERSION)
                .put("kind", kind)
                .put("symbol", symbol)
                .put("wakeTime", wakeTime)
                .put("startedAt", startedAt)
                .put("budgetSeconds", budgetSeconds)
                .put("equity", equity)
                .put("positions", positions)
                .put("pendingOrders", pendingOrders);
        if (promptSystem != null) {
            out.set("prompt", promptJson());
        }
        if (!stages.isEmpty()) {
            ArrayNode stagesJson = MAPPER.createArrayNode();
            stages.forEach(s -> stagesJson.add(s.json()));
            out.set("stages", stagesJson);
        }
        out.set("calls", callsJson);
        out.set("end", end);
        return MAPPER.writeValueAsString(out);
    }

    // ========== 帧拼装 ==========

    private Frame promptFrame() {
        return new Frame("prompt", promptJson());
    }

    private ObjectNode promptJson() {
        return MAPPER.createObjectNode().put("system", promptSystem).put("instruction", promptInstruction);
    }

    private static Frame stageFrame(Stage stage) {
        return new Frame("stage", stage.json());
    }

    private static Frame modelStart(Call call) {
        return new Frame("model_start", MAPPER.createObjectNode().put("call", call.n));
    }

    private static Frame modelEnd(Call call) {
        return new Frame("model_end", MAPPER.createObjectNode()
                .put("call", call.n)
                .put("text", call.text.toString())
                .set("toolCalls", call.toolCallsJson()));
    }

    private static Frame toolResultFrame(Call call, ToolResult result) {
        return new Frame("tool_result", result.json().put("call", call.n));
    }

    /** 参数不是合法 JSON 就给原字符串 */
    private static Object parseArgs(String arguments) {
        try {
            return MAPPER.readValue(arguments, ObjectNode.class);
        } catch (Exception e) {
            return arguments;
        }
    }
}
