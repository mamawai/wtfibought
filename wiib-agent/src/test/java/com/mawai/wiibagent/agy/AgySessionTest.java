package com.mawai.wiibagent.agy;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/** 分段跑的会话：假进程喂的是 agy 真吐过的那几种行 */
class AgySessionTest {

    private static final String USER_INPUT = "{\"event\":\"step_update\",\"step_update\":{\"step_index\":0,\"state\":\"DONE\",\"step_type\":\"user_input\"}}";

    private static String text(String delta) {
        return "{\"event\":\"step_update\",\"step_update\":{\"step_index\":1,\"state\":\"ACTIVE\",\"step_type\":\"agent_response\","
                + "\"text_delta\":\"" + delta + "\"}}";
    }

    /** 一次模型调用结束：只带用量 */
    private static String callDone(long input, long output, long cached) {
        return "{\"event\":\"step_update\",\"step_update\":{\"step_index\":1,\"state\":\"DONE\",\"step_type\":\"agent_response\","
                + "\"usage\":{\"input_tokens\":" + input + ",\"output_tokens\":" + output + ",\"cache_read_tokens\":" + cached + "}}}";
    }

    private static String tool(int step, String state, String name, String parameters) {
        return "{\"event\":\"step_update\",\"step_update\":{\"step_index\":" + step + ",\"state\":\"" + state + "\",\"step_type\":\"tool\","
                + "\"tool_name\":\"" + name + "\",\"tool_info\":{\"name\":\"" + name + "\",\"parameters\":" + parameters + "}}}";
    }

    private static String success(String response) {
        return "{\"event\":\"result\",\"result\":{\"status\":\"SUCCESS\",\"response\":\"" + response + "\",\"num_turns\":1}}";
    }

    private static final String INTERRUPTED = "{\"event\":\"result\",\"result\":{\"status\":\"ERROR\",\"response\":\"\","
            + "\"error\":\"interrupted\",\"finished_reason\":\"interrupted\"}}";

    /** 假进程：每收到一行 stdin，放出预先排好的下一段输出；关 stdin 或被杀，输出就断 */
    static final class FakeProcess implements AgyProcess {

        private static final String EOF = "<eof>";

        final List<String> written = new CopyOnWriteArrayList<>();
        final Deque<List<String>> turns = new ArrayDeque<>();
        private final BlockingQueue<String> stdout = new LinkedBlockingQueue<>();
        String stderr = "";
        int exitCode;
        /** 它不读输入就退了：往 stdin 写会报管道断了 */
        boolean exitedBeforeReading;
        volatile boolean inputClosed;
        volatile boolean killed;

        FakeProcess turn(String... lines) {
            turns.add(List.of(lines));
            return this;
        }

        @Override
        public void writeLine(String line) throws IOException {
            written.add(line);
            stdout.addAll(turns.remove());
            if (exitedBeforeReading) {
                throw new IOException("Broken pipe");
            }
        }

        @Override
        public String readLine() {
            try {
                String line = stdout.poll(5, TimeUnit.SECONDS);
                assertThat(line).as("假进程没有下一行输出").isNotNull();
                return EOF.equals(line) ? null : line;
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void closeInput() {
            inputClosed = true;
            stdout.add(EOF);
        }

        @Override
        public int waitFor() {
            return exitCode;
        }

        @Override
        public String stderr() {
            return stderr;
        }

        /** 真的 agy 被杀时先吐一个 interrupted 的 result 再断 */
        @Override
        public void kill() {
            if (!killed && !inputClosed) {
                stdout.add(INTERRUPTED);
                stdout.add(EOF);
            }
            killed = true;
        }
    }

    static final class Recorder implements AgySession.Listener {

        final StringBuilder text = new StringBuilder();
        final List<AgySession.Usage> usages = new ArrayList<>();
        final List<String> builtin = new ArrayList<>();
        /** 收到过第一段文字 */
        final CountDownLatch sawText = new CountDownLatch(1);

        @Override
        public void text(String delta) {
            text.append(delta);
            sawText.countDown();
        }

        @Override
        public void modelCallDone(AgySession.Usage usage) {
            usages.add(usage);
        }

        @Override
        public void builtinToolCalled(String callId, String name, String arguments) {
            builtin.add("called " + callId + " " + name + " " + arguments);
        }

        @Override
        public void builtinToolDone(String callId, String name) {
            builtin.add("done " + callId + " " + name);
        }
    }

    /** 主人是管理员，1 号 */
    private static AgyLaunch launchFor(long userId) {
        return new AgyLaunch(userId, Path.of("ws"), "gemini-4-neon-high", "SYSTEM", List.of(), null);
    }

    private static final AgyLaunch LAUNCH = launchFor(1L);

    private final FakeProcess process = new FakeProcess();
    private final Recorder recorder = new Recorder();
    /** 起过几次进程 */
    private final AtomicInteger started = new AtomicInteger();
    /** 起进程那一步换成给假进程；AgyCli 的构造参数用不上 */
    private final AgySession session = new AgySession(new AgyCli("agy", 0) {
        @Override
        AgyProcess start(AgyLaunch launch) {
            started.incrementAndGet();
            return process;
        }
    });

    private static String contentOf(String stdinLine) {
        JsonNode line = MAPPER.readTree(stdinLine);
        assertThat(line.path("event").asString()).isEqualTo("user");
        return line.path("message").path("content").asString();
    }

    @Test
    void 不是为主人起的直接拒_进程不起() {
        assertThatThrownBy(() -> session.run(launchFor(2L), "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>()))
                .isInstanceOf(IllegalStateException.class);

        assertThat(started).hasValue(0);
    }

    @Test
    void 一段答完递下一段_没有下一段就关输入收工() throws Exception {
        process.turn(USER_INPUT, text("first "), text("reply"), callDone(100, 5, 0), success("first reply"))
                .turn(USER_INPUT, callDone(20, 3, 100), text("second reply"), callDone(30, 4, 110), success("second reply"));
        List<String> asked = new ArrayList<>();

        List<String> replies = session.run(LAUNCH, "开场白\n第二行", reply -> {
            asked.add(reply);
            return asked.size() == 1 ? Optional.of("第二段") : Optional.empty();
        }, recorder, new CompletableFuture<>());

        assertThat(replies).containsExactly("first reply", "second reply");
        assertThat(asked).containsExactly("first reply", "second reply");
        // 发过去的每段话都是一行 JSON，换行在 JSON 里转义掉了
        assertThat(process.written).hasSize(2).allSatisfy(line -> assertThat(line).doesNotContain("\n"));
        assertThat(contentOf(process.written.get(0))).isEqualTo("开场白\n第二行");
        assertThat(contentOf(process.written.get(1))).isEqualTo("第二段");
        assertThat(recorder.text.toString()).isEqualTo("first replysecond reply");
        assertThat(recorder.usages).containsExactly(new AgySession.Usage(100, 5, 0),
                new AgySession.Usage(20, 3, 100), new AgySession.Usage(30, 4, 110));
        assertThat(process.inputClosed).isTrue();
    }

    @Test
    void 经MCP的工具步略过_自带的联网搜索报给现场() throws Exception {
        process.turn(USER_INPUT,
                tool(2, "ACTIVE", "mcp_wiib_klines", "{\"symbol\":\"BTCUSDT\"}"),
                tool(2, "DONE", "mcp_wiib_klines", "{\"symbol\":\"BTCUSDT\"}"),
                tool(3, "ACTIVE", "search_web", "{\"query\":\"btc etf\"}"),
                tool(3, "DONE", "search_web", "{\"query\":\"btc etf\"}"),
                success("done"));

        session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>());

        assertThat(recorder.builtin).containsExactly("called agy-step-3 search_web {\"query\":\"btc etf\"}",
                "done agy-step-3 search_web");
    }

    @Test
    void 状态不是成功就算没跑成_进程杀掉() {
        process.stderr = "Authentication required. Please visit the URL to log in:";
        process.turn("{\"event\":\"result\",\"result\":{\"status\":\"ERROR\",\"response\":\"\","
                + "\"error\":\"authentication failed or timed out\"}}");

        AgyFailure failure = catchThrowableOfType(AgyFailure.class,
                () -> session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>()));

        assertThat(failure.getStatus()).isEqualTo("ERROR");
        assertThat(failure.getError()).isEqualTo("authentication failed or timed out");
        assertThat(failure.getStderr()).startsWith("Authentication required");
        assertThat(process.killed).isTrue();
    }

    /** 没登录时它给出原因就退，不读输入：很长的一段话写到一半管道就断了 */
    @Test
    void 话没写进去它就退了_它给的原因照样读得出来() {
        process.exitedBeforeReading = true;
        process.turn("{\"event\":\"result\",\"result\":{\"status\":\"ERROR\",\"response\":\"\","
                + "\"error\":\"authentication failed or timed out\"}}");

        AgyFailure failure = catchThrowableOfType(AgyFailure.class,
                () -> session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>()));

        assertThat(failure.getError()).isEqualTo("authentication failed or timed out");
    }

    /** 工具没放行：状态是成功、退出码是 0，只是正文是空的 */
    @Test
    void 成功但正文是空的也算没跑成() {
        process.stderr = "jetski: no output produced — a tool required the \"mcp\" permission";
        process.turn(USER_INPUT, success(""));

        AgyFailure failure = catchThrowableOfType(AgyFailure.class,
                () -> session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>()));

        assertThat(failure.getStatus()).isEqualTo("SUCCESS");
        assertThat(failure.getStderr()).contains("no output produced");
    }

    @Test
    void 没等到result输出就断了_带上退出码() {
        process.exitCode = 1;
        process.turn(USER_INPUT, FakeProcess.EOF);

        AgyFailure failure = catchThrowableOfType(AgyFailure.class,
                () -> session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, new CompletableFuture<>()));

        assertThat(failure.getStatus()).isNull();
        assertThat(failure.getExitCode()).isEqualTo(1);
    }

    @Test
    void 叫停时杀进程_卡在读输出上的会话醒过来() {
        // 这一段只吐了半截，没有 result：会话卡在读下一行上
        process.turn(USER_INPUT, text("thinking"));
        CompletableFuture<Void> stop = new CompletableFuture<>();
        Thread.ofVirtual().start(() -> {
            // 等会话把那半截读完再叫停
            try {
                recorder.sawText.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            stop.complete(null);
        });

        AgyFailure failure = catchThrowableOfType(AgyFailure.class,
                () -> session.run(LAUNCH, "开场白", _ -> Optional.empty(), recorder, stop));

        assertThat(failure.getError()).isEqualTo("interrupted");
        assertThat(process.killed).isTrue();
    }
}
