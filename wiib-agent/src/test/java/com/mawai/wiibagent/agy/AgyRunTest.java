package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import com.mawai.wiibagent.llm.ReactLoop;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.mawai.wiibagent.i18n.Langs.en;
import static org.assertj.core.api.Assertions.assertThat;

/** agy 跑的一轮：调用 id 和轨迹对得上、预算的两种回执、收尾等在途的调用、插话用开轮时的语言 */
class AgyRunTest {

    /** 上限 3 次：第 2 次的回执贴提示，第 3 次起不执行 */
    private static final ModelCallLimiter BUDGET = new ModelCallLimiter(3, "NOT-EXECUTED", "LAST-CALL");

    static final class Tools {

        /** echo 执行时读到的调用 id */
        final List<String> callIds = new CopyOnWriteArrayList<>();
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Tool(name = "echo", description = "Echo back the text.")
        public String echo(String text) {
            callIds.add(ReactLoop.TOOL_CALL_ID.get());
            return "echo: " + text;
        }

        /** 卡住，等测试放行 */
        @Tool(name = "hold", description = "Block until released.")
        public String hold() throws InterruptedException {
            entered.countDown();
            release.await();
            return "held";
        }
    }

    static final class Recorder implements AgyRun.Listener {

        final List<String> events = new CopyOnWriteArrayList<>();

        /** 插的话就是当前语言 */
        @Override
        public List<String> beforeModelCall(int number) {
            return List.of(LangScope.current().code());
        }

        @Override
        public void toolCalled(String callId, String name, String arguments) {
            events.add("called " + callId + " " + name);
        }

        @Override
        public void toolResult(String callId, String name, String result) {
            events.add("result " + callId);
        }

        @Override
        public void toolSkipped(String callId, String name, String result) {
            events.add("skipped " + callId);
        }
    }

    private final Tools tools = new Tools();
    private final Recorder recorder = new Recorder();
    private final AgyRun run = en(() -> new AgyRun("tok", List.of(ToolCallbacks.from(tools)), BUDGET, recorder));

    @Test
    void 工具执行时读到的调用id和轨迹里记的是同一个() {
        run.beforeModelCall();

        assertThat(run.call("echo", "{\"text\":\"hi\"}")).hasValueSatisfying(result -> assertThat(result).contains("echo: hi"));

        ObjectNode row = run.calls().getFirst();
        assertThat(row.path("tool").asString()).isEqualTo("echo");
        assertThat(row.path("args").path("text").asString()).isEqualTo("hi");
        assertThat(tools.callIds).containsExactly(row.path("callId").asString());
        assertThat(recorder.events).containsExactly("called agy-1 echo", "result agy-1");
    }

    @Test
    void 只剩最后一次时回执末尾贴提示() {
        run.beforeModelCall();
        assertThat(run.call("echo", "{\"text\":\"a\"}").orElseThrow()).doesNotContain("LAST-CALL");

        run.beforeModelCall();
        assertThat(run.call("echo", "{\"text\":\"b\"}").orElseThrow()).contains("echo: b").endsWith("\n\nLAST-CALL");
    }

    @Test
    void 到上限后工具不执行只回占位() {
        run.beforeModelCall();
        run.beforeModelCall();
        run.beforeModelCall();

        assertThat(run.call("echo", "{\"text\":\"hi\"}")).contains("NOT-EXECUTED");

        assertThat(tools.callIds).isEmpty();
        // 没执行的也记进轨迹
        assertThat(run.calls()).hasSize(1);
        assertThat(recorder.events).containsExactly("called agy-1 echo", "skipped agy-1");
    }

    @Test
    void 工具名不认时回执里列出可用的() {
        run.beforeModelCall();

        assertThat(run.call("nope", "{}").orElseThrow()).contains("unknown tool \"nope\"").contains("echo", "hold");
    }

    /** 测试线程上没定语言，和 agy 的钩子打进来的 HTTP 线程一样 */
    @Test
    void 钩子打进来的线程上没有语言_插话照样用开轮时那门() {
        assertThat(run.beforeModelCall()).containsExactly("en");
    }

    @Test
    void 收尾之后的调用不执行_在途的照样做完() throws Exception {
        run.beforeModelCall();
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CompletableFuture<Optional<String>> inFlight = CompletableFuture.supplyAsync(() -> run.call("hold", "{}"), executor);
            assertThat(tools.entered.await(5, TimeUnit.SECONDS)).isTrue();

            // 在途的还卡着，等不到就先回来
            run.close(Duration.ofMillis(100));
            assertThat(run.call("echo", "{\"text\":\"late\"}")).isEmpty();
            assertThat(tools.callIds).isEmpty();

            tools.release.countDown();
            assertThat(inFlight.get(5, TimeUnit.SECONDS)).hasValueSatisfying(result -> assertThat(result).contains("held"));
        }
    }
}
