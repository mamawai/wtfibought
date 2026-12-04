package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.BoundedRuns;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 让 agy 带着我们给的工具跑完一轮（唤醒、单笔复盘共用）：登记这一轮、起进程、分段递话、限时、收尾。
 * 对应 ReactLoop 那条路上会话做的事，只是循环在 agy 里：这里把它那头报过来的过程记到现场，
 * 把预算和插话的规矩接到它每次调模型前的钩子上。
 * <p>
 * 用法：{@link #open} 开一轮 → {@link Round#run} 跑 → 不管成败都 {@link Round#close} 收尾拿账。
 */
@Component
public class AgyRunner {

    /** custom agent 的名字，也是工作目录里那个 agent 文件的名字 */
    private static final String AGENT = "wiib-trader";
    /** agy 自带的联网搜索 */
    private static final String SEARCH_TOOL = "search_web";
    /** 一条消息最多装多少字节。agy 把单条消息里超过约 19 万字节的部分从尾部截掉，这里留了余量 */
    public static final int MESSAGE_BYTES = 160_000;

    private final AgyRuns runs;
    private final AgySession session;
    private final BoundedRuns bounded;
    /** 各轮工作目录的根。它的上级目录里不能有 AGENTS.md / GEMINI.md：agy 会把那些当规则读进去 */
    private final Path root;

    public AgyRunner(AgyRuns runs, AgySession session, BoundedRuns bounded,
                     @Value("${WIIB_AGY_WORKSPACE:/tmp/wiib-agy}") String root) {
        this.runs = runs;
        this.session = session;
        this.bounded = bounded;
        this.root = Path.of(root);
    }

    /**
     * 一轮要的东西。
     *
     * @param userId        这一轮是哪个用户的 trader：不是主人的起不来
     * @param workspace     工作目录，相对根目录（如 t7/board）。同一个目录同一时刻只能有一轮在用
     * @param model         agy 的模型名，自带思考档位
     * @param webSearch     许不许用 agy 自带的联网搜索
     * @param tools         经 MCP 给它的工具
     * @param builtinResult agy 自带的工具做完时记进过程的那句话：它的结果只给模型，我们拿不到
     */
    public record Job(long userId, String workspace, String model, String systemPrompt, boolean webSearch,
                      List<ToolCallback> tools, AgyRun.Budget budget, String builtinResult) {
    }

    /** 一段答完问一次：返回下一段的话，空就结束 */
    @FunctionalInterface
    public interface Stages {

        /**
         * @param reply           这一段的正文
         * @param budgetExhausted 模型调用只剩最后一次或已到上限：下一段只能收尾，再要工具只会拿到未执行占位
         */
        Optional<String> next(String reply, boolean budgetExhausted);
    }

    /** 过程往哪记。和 ReactLoop 那条路记进现场的是同一组事 */
    public interface Trace {

        /** 一次模型调用开始 */
        void callStart();

        /** 下一段的话、中途插进来的话追加进了对话 */
        void stage(String instruction);

        /** 模型回复的一小段文字 */
        void token(String text);

        /** 这次调用的回复到目前为止的全文，和新冒出来的工具调用。同一次调用会来几回：文字出完一回，每多一个工具调用再一回 */
        void callEnd(String text, List<AssistantMessage.ToolCall> toolCalls);

        void toolResult(String id, String name, String result);

        /** 预算到上限，这次没执行 */
        void toolSkipped(String id, String name, String result);
    }

    /**
     * 一轮的账，成败都有：超时作废的那一轮，调过的工具和烧掉的 token 也是真的。
     *
     * @param toolCalls 调过的工具，一次一行：工具名、调用 id、参数
     * @param usage     各次模型调用的用量合计
     */
    public record Tally(List<ObjectNode> toolCalls, int modelCalls, Meter usage) {
    }

    /**
     * 一轮里各次模型调用的用量，一次一次加起来。和 BYOK 那条路同一个口径：promptTokens 含命中缓存的那部分；
     * 没报和报了 0 都不算数，agy 一次用量都没报的那几项是 null
     */
    public static final class Meter {

        private int calls;
        private Long promptTokens;
        private Long completionTokens;
        private Long cachedTokens;

        /** 一次模型调用结束，这一次的用量 */
        synchronized void add(AgySession.Usage usage) {
            calls++;
            // agy 的 input 不含命中缓存的那部分，加回去才是我们说的 promptTokens
            promptTokens = plus(promptTokens, usage.inputTokens() + usage.cacheReadTokens());
            completionTokens = plus(completionTokens, usage.outputTokens());
            cachedTokens = plus(cachedTokens, usage.cacheReadTokens());
        }

        /** 报过用量的模型调用次数 */
        public synchronized int calls() {
            return calls;
        }

        public synchronized Long promptTokens() {
            return promptTokens;
        }

        public synchronized Long completionTokens() {
            return completionTokens;
        }

        public synchronized Long totalTokens() {
            return promptTokens == null && completionTokens == null ? null
                    : (promptTokens == null ? 0 : promptTokens) + (completionTokens == null ? 0 : completionTokens);
        }

        public synchronized Long cachedTokens() {
            return cachedTokens;
        }

        private static Long plus(Long sum, long add) {
            if (add <= 0) {
                return sum;
            }
            return sum == null ? add : sum + add;
        }
    }

    /**
     * 开一轮：发令牌、登记工具。之后必须 {@link Round#close}。
     *
     * @param inbox 每次调模型前问一次：这段时间要插进对话的话
     */
    public Round open(Job job, Trace trace, Supplier<List<String>> inbox) {
        return new Round(job, trace, inbox);
    }

    /**
     * 不带工具问一次（统一复盘）：系统提示词加一段话进去，一段正文出来。不接 MCP、不挂钩子，自带的工具一个都不给。
     * 到点抛 TimeoutException，服务关停抛 {@link BoundedRuns.CutException}，agy 没跑成抛包着 {@link AgyFailure} 的异常；叫停之后不等线程停下。
     *
     * @param usage 用量记到它上面，成败都记：调用方自己建、自己读
     * @param label 这一次是谁（如 review traderId=7），当线程名
     */
    public String ask(long userId, String workspace, String model, String systemPrompt, String question, Meter usage,
                      String label, long deadline) throws Exception {
        AgyLaunch launch = new AgyLaunch(userId, root.resolve(workspace), AGENT, model, systemPrompt, List.of(), null);
        AgySession.Listener listener = new AgySession.Listener() {
            @Override
            public void modelCallDone(AgySession.Usage done) {
                usage.add(done);
            }
        };
        return bounded.run(label, stop -> session.run(launch, question, reply -> Optional.empty(), listener, stop),
                deadline, Duration.ZERO).getLast();
    }

    /**
     * 把一块块内容按顺序装进一条条消息：这一条装不下下一块就另起一条，哪一块都不拆开。
     * 各条接起来就是原来的全文
     *
     * @param maxBytes 一条最多多少字节（UTF-8）
     */
    public static List<String> messages(List<String> parts, int maxBytes) {
        List<String> messages = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int size = 0;
        for (String part : parts) {
            int bytes = part.getBytes(StandardCharsets.UTF_8).length;
            if (size > 0 && size + bytes > maxBytes) {
                messages.add(current.toString());
                current.setLength(0);
                size = 0;
            }
            current.append(part);
            size += bytes;
        }
        messages.add(current.toString());
        return messages;
    }

    /** 在跑的一轮。agy 那头打过来的事（HTTP 线程）和它 stdout 吐的过程（会话线程）都汇到这里，记进现场 */
    public final class Round implements AgyRun.Listener, AgySession.Listener {

        private final Job job;
        private final Trace trace;
        private final Supplier<List<String>> inbox;
        private final AgyRun run;
        /** 正在进行的这次模型调用已经出的字 */
        private final StringBuilder text = new StringBuilder();
        /** 各次模型调用的用量；它数的是已经答完的次数 */
        private final Meter usage = new Meter();
        /** 现场里已经开到第几次模型调用 */
        private int opened;

        private Round(Job job, Trace trace, Supplier<List<String>> inbox) {
            this.job = job;
            this.trace = trace;
            this.inbox = inbox;
            this.run = runs.open(job.tools(), job.budget(), this);
        }

        /**
         * 跑到底，返回各段的正文。到点抛 TimeoutException，服务关停抛它的子类 {@link BoundedRuns.CutException}，
         * agy 没跑成抛包着 {@link AgyFailure} 的异常。返回或抛出时进程已经不在了，但经 MCP 进来的工具调用可能还在做，收尾要等 {@link #close}
         *
         * @param label    这一轮是谁（如 wake traderId=7），当线程名
         * @param opening  第一段的话
         * @param deadline 截止的墙钟时刻
         */
        public List<String> run(String label, String opening, Stages stages, long deadline, Duration stopWait) throws Exception {
            AgyLaunch launch = new AgyLaunch(job.userId(), root.resolve(job.workspace()), AGENT, job.model(), job.systemPrompt(),
                    job.webSearch() ? List.of(SEARCH_TOOL) : List.of(), run);
            return bounded.run(label, stop -> session.run(launch, opening, reply -> {
                Optional<String> next = stages.next(reply, run.modelCalls() >= job.budget().limit() - 1);
                next.ifPresent(trace::stage);
                return next;
            }, this, stop), deadline, stopWait);
        }

        public int modelCalls() {
            return run.modelCalls();
        }

        /** 收尾：令牌作废，等在途的工具调用做完（最多等 wait），交出这一轮的账。在这之后读交易工具自己记的动作才是全的 */
        public Tally close(Duration wait) {
            // 这个方法不拿自己的锁：在途的工具做完要进 toolResult 记一笔
            runs.close(run, wait);
            return new Tally(run.calls(), run.modelCalls(), usage);
        }

        // ---------- agy 那头打过来的（HTTP 线程） ----------

        /**
         * 下一次调用已经是最后一次、它要的工具不会执行了：这时到来的事它处理不了，不取，留给这一轮结束后另起一轮。
         * 上一次调用的输出还没读完（读 stdout 的线程慢了半拍）就先不在现场里开这一次，等读到这一次的输出再开：
         * 现在开，上一次剩下的文字和结束帧会记到这一次头上
         */
        @Override
        public List<String> beforeModelCall(int number) {
            List<String> arrived = number >= job.budget().limit() ? List.of() : inbox.get();
            synchronized (this) {
                arrived.forEach(trace::stage);
                if (usage.calls() == number - 1) {
                    open(number);
                }
            }
            return arrived;
        }

        @Override
        public synchronized void toolCalled(String callId, String name, String arguments) {
            trace.callEnd(text.toString(), List.of(new AssistantMessage.ToolCall(callId, "function", name, arguments)));
        }

        @Override
        public synchronized void toolResult(String callId, String name, String result) {
            trace.toolResult(callId, name, result);
        }

        @Override
        public synchronized void toolSkipped(String callId, String name, String result) {
            trace.toolSkipped(callId, name, result);
        }

        // ---------- agy 的 stdout（会话线程） ----------

        @Override
        public synchronized void text(String delta) {
            requireCounted();
            open(usage.calls() + 1);
            text.append(delta);
            trace.token(delta);
        }

        @Override
        public synchronized void modelCallDone(AgySession.Usage done) {
            requireCounted();
            open(usage.calls() + 1);
            usage.add(done);
            trace.callEnd(text.toString(), List.of());
        }

        @Override
        public synchronized void builtinToolCalled(String callId, String name, String arguments) {
            run.recordBuiltin(callId, name, arguments);
            trace.callEnd(text.toString(), List.of(new AssistantMessage.ToolCall(callId, "function", name, arguments)));
        }

        @Override
        public synchronized void builtinToolDone(String callId, String name) {
            trace.toolResult(callId, name, job.builtinResult());
        }

        /** 现场里开到第 number 次模型调用，已经开了就不动 */
        private void open(int number) {
            if (opened < number) {
                opened = number;
                text.setLength(0);
                trace.callStart();
            }
        }

        /**
         * 模型在答第几次，钩子就该已经报过第几次。对不上就是钩子没打进来（没装 curl、配置没被读到）：
         * 那样调用数数不上、预算管不住，这一轮直接作废
         */
        private void requireCounted() {
            if (usage.calls() >= run.modelCalls()) {
                throw new IllegalStateException("agy 的钩子没打进来，模型调用数不上：已答完 " + usage.calls()
                        + " 次，钩子只报了 " + run.modelCalls() + " 次");
            }
        }
    }
}
