package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.BoundedRuns;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 单测里顶替 agy 进程：按脚本做 agy 会做的事——每次调模型前打钩子、吐回复、经 MCP 调工具、一段答完给 result。
 * 钩子和工具调用直接打到这一轮的登记上（真的 agy 是经 HTTP 打进来的）；stdout 的行和真的 agy 吐的是同一种。
 * 脚本一段一份：我们每往 stdin 写一段话，它就照下一份脚本做。
 */
public final class FakeAgy {

    private static final String EOF = "<eof>";

    /** 每次模型调用报的用量，固定这几个数 */
    public static final long INPUT_TOKENS = 100;
    public static final long OUTPUT_TOKENS = 10;
    public static final long CACHE_READ_TOKENS = 1000;

    private final Deque<Consumer<Turn>> turns = new ArrayDeque<>();
    /** 排好的事：String 是 stdout 的一行，Runnable 是这时要做的动作 */
    private final BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
    private final List<String> stdin = new CopyOnWriteArrayList<>();
    private final List<String> injected = new CopyOnWriteArrayList<>();
    private final List<String> toolResults = new CopyOnWriteArrayList<>();
    private volatile AgyLaunch launch;
    private volatile String stderr = "";
    private volatile boolean inputClosed;
    private volatile boolean killed;
    /** stdout 里的步号，一路往上数 */
    private int steps;

    /** 下一段话来了它做什么 */
    public FakeAgy turn(Consumer<Turn> script) {
        turns.add(script);
        return this;
    }

    public FakeAgy stderr(String stderr) {
        this.stderr = stderr;
        return this;
    }

    /** 起的是这个假进程的 AgyRunner；AgyCli 的构造参数用不上 */
    public AgyRunner runner(BoundedRuns bounded) {
        return new AgyRunner(new AgyRuns(), new AgySession(new AgyCli("agy", 0) {
            @Override
            AgyProcess start(AgyLaunch launch) {
                FakeAgy.this.launch = launch;
                return new Process();
            }
        }), bounded, "agy-ws");
    }

    /** 发给它的每一段话 */
    public List<String> stdin() {
        return stdin;
    }

    /** 钩子塞给它的插话 */
    public List<String> injected() {
        return injected;
    }

    /** 它拿到的工具回执，按做完的先后 */
    public List<String> toolResults() {
        return toolResults;
    }

    /** 起它时带的东西 */
    public AgyLaunch launch() {
        return launch;
    }

    /** 一段里 agy 做的事：往下写就是往下发生 */
    public final class Turn {

        private final List<Object> ops = new ArrayList<>();

        /** 调一次模型：先打钩子（不接工具的一轮没挂钩子，不打），再吐这次回复的文字（空串就是只调工具不说话），结束时报用量 */
        public Turn model(String text) {
            ops.add((Runnable) () -> {
                if (launch.run() != null) {
                    injected.addAll(launch.run().beforeModelCall());
                }
            });
            return modelWithoutHook(text);
        }

        /** 不打钩子就开始答：钩子没装上时的样子 */
        public Turn modelWithoutHook(String text) {
            int index = ++steps;
            if (!text.isEmpty()) {
                ops.add(stepLine(step(index, "agent_response", "ACTIVE").put("text_delta", text)));
            }
            ObjectNode done = step(index, "agent_response", "DONE");
            done.putObject("usage").put("input_tokens", INPUT_TOKENS).put("output_tokens", OUTPUT_TOKENS)
                    .put("cache_read_tokens", CACHE_READ_TOKENS);
            ops.add(stepLine(done));
            return this;
        }

        /** 经 MCP 调我们的一个工具，等它做完 */
        public Turn tool(String name, String arguments) {
            int index = ++steps;
            ops.add(stepLine(toolStep(index, "mcp_wiib_" + name, arguments, "ACTIVE")));
            ops.add((Runnable) () -> toolResults.add(launch.run().call(name, arguments).orElse(null)));
            ops.add(stepLine(toolStep(index, "mcp_wiib_" + name, arguments, "DONE")));
            return this;
        }

        /** 经 MCP 调一个工具但不等它：另起线程去做，agy 这头接着往下走 */
        public Turn toolInBackground(String name, String arguments) {
            ops.add((Runnable) () -> Thread.startVirtualThread(
                    () -> toolResults.add(launch.run().call(name, arguments).orElse(null))));
            return this;
        }

        /** 调它自带的联网搜索 */
        public Turn search(String query) {
            int index = ++steps;
            String arguments = MAPPER.writeValueAsString(MAPPER.createObjectNode().put("query", query));
            ops.add(stepLine(toolStep(index, "search_web", arguments, "ACTIVE")));
            ops.add(stepLine(toolStep(index, "search_web", arguments, "DONE")));
            return this;
        }

        /** 到这一步时顺手做点别的（比如往这一轮里塞一条触发） */
        public Turn then(Runnable action) {
            ops.add(action);
            return this;
        }

        /** 这一段答完：再调一次模型给出纯文本，随后是 result */
        public void reply(String text) {
            model(text).result(text);
        }

        /** 只给这一段的 result，正文是 text */
        public void result(String text) {
            ops.add(resultLine("SUCCESS", text, null));
        }

        /** 这一段以失败收场，error 是 agy 给的原因 */
        public void fail(String error) {
            ops.add(resultLine("ERROR", "", error));
        }

        /** 不再出声，直到被杀 */
        public void hang() {
        }
    }

    /** step_update 里层的那个对象 */
    private static ObjectNode step(int index, String type, String state) {
        return MAPPER.createObjectNode().put("step_index", index).put("state", state).put("step_type", type);
    }

    private static ObjectNode toolStep(int index, String name, String arguments, String state) {
        ObjectNode step = step(index, "tool", state).put("tool_name", name);
        step.putObject("tool_info").put("name", name).set("parameters", MAPPER.readTree(arguments));
        return step;
    }

    private static String stepLine(ObjectNode step) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("event", "step_update").set("step_update", step));
    }

    private static String resultLine(String status, String response, String error) {
        ObjectNode result = MAPPER.createObjectNode().put("status", status).put("response", response);
        if (error != null) {
            result.put("error", error);
        }
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("event", "result").set("result", result));
    }

    private final class Process implements AgyProcess {

        @Override
        public void writeLine(String line) {
            stdin.add(MAPPER.readTree(line).path("message").path("content").asString());
            Turn turn = new Turn();
            turns.remove().accept(turn);
            queue.addAll(turn.ops);
        }

        @Override
        public String readLine() {
            while (true) {
                Object next;
                try {
                    next = queue.poll(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                if (next == null) {
                    throw new IllegalStateException("假 agy 的脚本走完了，会话还在等输出");
                }
                if (next instanceof Runnable action) {
                    action.run();
                } else {
                    return EOF.equals(next) ? null : (String) next;
                }
            }
        }

        @Override
        public void closeInput() {
            inputClosed = true;
            queue.add(EOF);
        }

        @Override
        public int waitFor() {
            return 0;
        }

        @Override
        public String stderr() {
            return stderr;
        }

        /** 真的 agy 被杀时先吐一个 interrupted 的 result 再断 */
        @Override
        public void kill() {
            if (!killed && !inputClosed) {
                queue.add(resultLine("ERROR", "", "interrupted"));
                queue.add(EOF);
            }
            killed = true;
        }
    }
}
