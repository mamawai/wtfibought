package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** agy 带着工具跑一轮：过程怎么记、预算和插话的规矩、收尾 */
class AgyRunnerTest {

    static final class Tools {

        volatile boolean slowDone;

        @Tool(name = "klines", description = "K lines.")
        public String klines(String symbol) {
            return symbol;
        }

        @Tool(name = "slow", description = "Takes a while.")
        public String slow() throws InterruptedException {
            Thread.sleep(600);
            slowDone = true;
            return "done";
        }
    }

    /** 记到现场的事，一件一行 */
    static final class Recorded implements AgyRunner.Trace {

        final List<String> events = new CopyOnWriteArrayList<>();

        @Override
        public void callStart() {
            events.add("callStart");
        }

        @Override
        public void stage(String instruction) {
            events.add("stage " + instruction);
        }

        @Override
        public void token(String text) {
            events.add("token " + text);
        }

        @Override
        public void callEnd(String text, List<AssistantMessage.ToolCall> toolCalls) {
            events.add("callEnd " + text + " " + toolCalls.stream().map(AssistantMessage.ToolCall::name).toList());
        }

        @Override
        public void toolResult(String id, String name, String result) {
            events.add("result " + name + " " + result);
        }

        @Override
        public void toolSkipped(String id, String name, String result) {
            events.add("skipped " + name);
        }
    }

    private static final Duration WAIT = Duration.ofSeconds(5);

    private final FakeAgy agy = new FakeAgy();
    private final AgyRunner runner = agy.runner(new BoundedRuns());
    private final Tools tools = new Tools();
    private final Recorded trace = new Recorded();

    /** 主人（1 号）的一轮 */
    private AgyRunner.Job job(int limit, boolean webSearch) {
        return new AgyRunner.Job(1L, "t7/board", "gemini-4-neon-high", "SYSTEM", webSearch,
                List.of(ToolCallbacks.from(tools)), new ModelCallLimiter(limit, "NOT-EXECUTED", "LAST-CALL"), "BUILTIN-RESULT");
    }

    private static long in(Duration budget) {
        return System.currentTimeMillis() + budget.toMillis();
    }

    @Test
    void 过程按现场那一套记_账里有调过的工具和用量() throws Exception {
        agy.turn(t -> t.model("先看K线").tool("klines", "{\"symbol\":\"BTCUSDT\"}").reply("结论"));
        AgyRunner.Round round = runner.open(job(16, false), trace, List::of);

        List<String> replies = round.run("t", "开场白", (reply, exhausted) -> Optional.empty(), in(WAIT), WAIT);
        AgyRunner.Tally tally = round.close(WAIT);

        assertThat(replies).containsExactly("结论");
        assertThat(agy.stdin()).containsExactly("开场白");
        assertThat(agy.launch().builtinTools()).isEmpty();
        assertThat(agy.launch().workspace().toString().replace('\\', '/')).isEqualTo("agy-ws/t7/board");
        // 同一次调用的回复来两回：文字出完一回，冒出工具调用再一回
        assertThat(trace.events).containsExactly("callStart", "token 先看K线", "callEnd 先看K线 []", "callEnd 先看K线 [klines]",
                "result klines \"BTCUSDT\"", "callStart", "token 结论", "callEnd 结论 []");
        assertThat(tally.toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.path("tool").asString()).isEqualTo("klines");
            assertThat(call.path("args").path("symbol").asString()).isEqualTo("BTCUSDT");
        });
        assertThat(tally.modelCalls()).isEqualTo(2);
        // agy 报的 input 不含命中缓存的部分，记账时加回去
        assertThat(tally.usage().promptTokens()).isEqualTo(2 * (FakeAgy.INPUT_TOKENS + FakeAgy.CACHE_READ_TOKENS));
        assertThat(tally.usage().completionTokens()).isEqualTo(2 * FakeAgy.OUTPUT_TOKENS);
        assertThat(tally.usage().cachedTokens()).isEqualTo(2 * FakeAgy.CACHE_READ_TOKENS);
        assertThat(tally.usage().totalTokens()).isEqualTo(2 * (FakeAgy.INPUT_TOKENS + FakeAgy.CACHE_READ_TOKENS + FakeAgy.OUTPUT_TOKENS));
    }

    /** 统一复盘那种：一段话进、一段正文出，不发令牌、不接 MCP、不挂钩子，用量照记 */
    @Test
    void 不带工具问一次_不接MCP不挂钩子_用量照记() throws Exception {
        agy.turn(t -> t.reply("整篇复盘"));
        AgyRunner.Meter usage = new AgyRunner.Meter();

        String answer = runner.ask(1L, "t7/review", "gemini-4-neon-high", "SYSTEM", "素材", usage, "t", in(WAIT));

        assertThat(answer).isEqualTo("整篇复盘");
        assertThat(agy.stdin()).containsExactly("素材");
        assertThat(agy.launch().run()).isNull();
        assertThat(agy.launch().builtinTools()).isEmpty();
        assertThat(agy.launch().systemPrompt()).isEqualTo("SYSTEM");
        assertThat(usage.calls()).isEqualTo(1);
        assertThat(usage.promptTokens()).isEqualTo(FakeAgy.INPUT_TOKENS + FakeAgy.CACHE_READ_TOKENS);
    }

    /** 一块块装进一条条消息：按字节算，这一条装不下下一块就另起一条，哪一块都不拆开 */
    @Test
    void 整块装进消息_装不下另起一条_不拆任何一块() {
        // 「中」占 3 个字节：按字数这四块才 7 个字，按字节是 13，上限 10 得分两条
        List<String> parts = List.of("ab", "中中", "中", "cd");

        assertThat(AgyRunner.messages(parts, 10)).containsExactly("ab中中", "中cd");
        assertThat(AgyRunner.messages(parts, 13)).containsExactly("ab中中中cd");
    }

    @Test
    void 自带的搜索只在许了联网时给_调了记进轨迹_结果用那句说明顶上() throws Exception {
        agy.turn(t -> t.model("").search("btc etf").reply("搜完了"));
        AgyRunner.Round round = runner.open(job(16, true), trace, List::of);

        round.run("t", "开场白", (reply, exhausted) -> Optional.empty(), in(WAIT), WAIT);
        AgyRunner.Tally tally = round.close(WAIT);

        assertThat(agy.launch().builtinTools()).containsExactly("search_web");
        assertThat(trace.events).containsSubsequence("callEnd  [search_web]", "result search_web BUILTIN-RESULT");
        assertThat(tally.toolCalls()).singleElement().satisfies(call -> {
            assertThat(call.path("tool").asString()).isEqualTo("search_web");
            assertThat(call.path("args").path("query").asString()).isEqualTo("btc etf");
        });
    }

    @Test
    void 一段答完问下一段_带上预算用没用完_下一段的话记成分界() throws Exception {
        agy.turn(t -> t.model("").tool("klines", "{\"symbol\":\"BTCUSDT\"}").reply("一"))
                .turn(t -> t.reply("二"));
        List<String> asked = new ArrayList<>();
        AgyRunner.Round round = runner.open(job(4, false), trace, List::of);

        List<String> replies = round.run("t", "开场白", (reply, exhausted) -> {
            asked.add(reply + " " + exhausted);
            return asked.size() == 1 ? Optional.of("第二段") : Optional.empty();
        }, in(WAIT), WAIT);
        round.close(WAIT);

        assertThat(replies).containsExactly("一", "二");
        // 上限 4：第一段用了 2 次还有余量；第二段答完是第 3 次，只剩最后一次了
        assertThat(asked).containsExactly("一 false", "二 true");
        assertThat(agy.stdin()).containsExactly("开场白", "第二段");
        assertThat(trace.events).containsSubsequence("callEnd 一 []", "stage 第二段", "callStart", "token 二");
    }

    @Test
    void 每次调模型前取一次插话_只剩最后一次调用时不取() throws Exception {
        agy.turn(t -> t.model("").tool("klines", "{\"symbol\":\"A\"}").model("").tool("klines", "{\"symbol\":\"B\"}").reply("完"));
        AtomicInteger asked = new AtomicInteger();
        AgyRunner.Round round = runner.open(job(3, false), trace,
                () -> asked.incrementAndGet() == 2 ? List.of("插一句") : List.of());

        round.run("t", "开场白", (reply, exhausted) -> Optional.empty(), in(WAIT), WAIT);
        round.close(WAIT);

        // 一共调了 3 次模型：第 3 次已经是最后一次，没去取
        assertThat(asked).hasValue(2);
        assertThat(agy.injected()).containsExactly("插一句");
        assertThat(trace.events).containsSubsequence("result klines \"A\"", "stage 插一句", "callStart");
    }

    /** 读 stdout 的线程慢了半拍：第 2 次调用的钩子打进来时，第 1 次的结束帧还没读到 */
    @Test
    void 下一次的钩子比上一次的结束帧先到_结束帧还是记在上一次上() throws Exception {
        Runnable hook = () -> agy.launch().run().beforeModelCall();
        agy.turn(t -> t.then(hook).then(hook).modelWithoutHook("").modelWithoutHook("二").result("二"));
        AgyRunner.Round round = runner.open(job(16, false), trace, List::of);

        round.run("t", "开场白", (reply, exhausted) -> Optional.empty(), in(WAIT), WAIT);
        round.close(WAIT);

        assertThat(trace.events).containsExactly("callStart", "callEnd  []", "callStart", "token 二", "callEnd 二 []");
    }

    @Test
    void 钩子没打进来_调用数数不上_这一轮作废() {
        agy.turn(t -> t.modelWithoutHook("答").reply("完"));
        AgyRunner.Round round = runner.open(job(16, false), trace, List::of);

        assertThatThrownBy(() -> round.run("t", "开场白", (reply, exhausted) -> Optional.empty(), in(WAIT), WAIT))
                .hasRootCauseInstanceOf(IllegalStateException.class).rootCause().hasMessageContaining("钩子");
        round.close(WAIT);
    }

    @Test
    void 到点杀进程_收尾等在途的工具做完再交账() throws Exception {
        agy.turn(t -> t.model("").toolInBackground("slow", "{}").hang());
        AgyRunner.Round round = runner.open(job(16, false), trace, List::of);

        assertThatThrownBy(() -> round.run("t", "开场白", (reply, exhausted) -> Optional.empty(),
                in(Duration.ofMillis(200)), WAIT)).isInstanceOf(TimeoutException.class);
        assertThat(tools.slowDone).isFalse();
        AgyRunner.Tally tally = round.close(WAIT);

        assertThat(tools.slowDone).isTrue();
        assertThat(tally.toolCalls()).singleElement().satisfies(call -> assertThat(call.path("tool").asString()).isEqualTo("slow"));
        assertThat(trace.events).contains("result slow \"done\"");
    }
}
