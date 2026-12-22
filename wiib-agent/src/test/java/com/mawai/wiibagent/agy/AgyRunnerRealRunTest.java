package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真跑验收：真的 agy 进程 + 真的 MCP 和钩子入口，跑带工具的几段。验的是这一路接得上、数得对：
 * 工具经 MCP 真被调到、钩子每次调模型前都打进来（和回复数对得上，联网搜索也不例外）、分段和插话递得进去、
 * 用量记得下来、到了调用上限工具不再执行。模型答得好不好不在这里看。
 * <p>
 * 会用到服务器上那份 agy 登录和它的额度（三四个很短的会话），默认跳过，而且只在服务器上跑，本机不跑。
 * 服务器上没有 Maven：把编译好的类和依赖传过去，用 JUnit 的 ConsoleLauncher 起，环境变量带 WIIB_REAL_RUN=1。
 */
@EnabledIfEnvironmentVariable(named = "WIIB_REAL_RUN", matches = "1")
@InLang(AgentLang.EN)
class AgyRunnerRealRunTest {

    private static final Logger log = LoggerFactory.getLogger(AgyRunnerRealRunTest.class);

    /** 真跑用最便宜的那一档 */
    private static final String MODEL = "gemini-4-hydrogen-low";
    private static final String SYSTEM = "You are a test assistant inside an automated integration check. "
            + "Follow each message exactly and keep every answer to one short sentence.";
    private static final Duration BUDGET = Duration.ofMinutes(4);
    private static final Duration WAIT = Duration.ofSeconds(30);
    /** 钩子故意慢这么久才回 */
    private static final Duration SLOW_HOOK = Duration.ofSeconds(25);

    static final class LabTools {

        final List<String> notes = new CopyOnWriteArrayList<>();

        @Tool(name = "lab_quote", description = "Returns the latest price of a symbol.")
        public String quote(String symbol) {
            return "{\"symbol\":\"" + symbol + "\",\"price\":101234.5}";
        }

        @Tool(name = "lab_note", description = "Writes a note down. Returns OK.")
        public String note(String text) {
            notes.add(text);
            return "OK";
        }
    }

    @TempDir
    static Path workspaces;

    private static RealAgy agy;

    @BeforeAll
    static void start() throws Exception {
        agy = new RealAgy(workspaces);
    }

    @AfterAll
    static void stop() throws Exception {
        agy.close();
    }

    private final LabTools tools = new LabTools();
    private final AgyRunnerTest.Recorded trace = new AgyRunnerTest.Recorded();

    private AgyRunner.Job job(String workspace, int limit, boolean webSearch) {
        return new AgyRunner.Job(1L, workspace, MODEL, SYSTEM, webSearch, List.of(ToolCallbacks.from(tools)),
                new ModelCallLimiter(limit, "NOT EXECUTED: the model-call limit for this run was reached.",
                        "(System notice: the tool budget is used up - give your final answer now and call no more tools.)"),
                "(built-in tool: the result went to the model only)");
    }

    private static long deadline() {
        return System.currentTimeMillis() + BUDGET.toMillis();
    }

    private static void pause(Duration time) {
        try {
            Thread.sleep(time);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 文字出完的那一回 callEnd 不带工具：一次模型调用恰好一回 */
    private long repliesDone() {
        return trace.events.stream().filter(e -> e.startsWith("callEnd ") && e.endsWith(" []")).count();
    }

    @Test
    void agy_models真的列得出来() throws Exception {
        List<AgyCli.Model> models = agy.cli().models();

        log.info("[AgyRealRun] models={}", models);
        assertThat(models).extracting(AgyCli.Model::name).contains(MODEL);
    }

    @Test
    void 带工具跑三段_中途插一句_联网搜一次() throws Exception {
        AtomicInteger asked = new AtomicInteger();
        AgyRunner.Round round = agy.runner().open(job("real/stages", 16, true), trace, () -> {
            if (asked.incrementAndGet() != 2) {
                return List.of();
            }
            // 真的那一路里，取插话要排账户闸、查账户，慢的时候几十秒：照着慢一次，agy 得等着这句话
            pause(SLOW_HOOK);
            return List.of("Additional instruction: from now on end every answer with the tag [ACK].");
        });
        List<String> stages = List.of(
                "Use search_web to look up in which year the next Bitcoin halving is expected, then answer in one short sentence.",
                "Reply with exactly: done");
        AtomicInteger next = new AtomicInteger();
        AgyRunner.Tally tally;
        List<String> replies;
        try {
            replies = round.run("real stages", "Call lab_quote for BTCUSDT, then call lab_note with the price you got. "
                            + "Then answer with the price.",
                    (reply, exhausted) -> next.get() < stages.size() ? Optional.of(stages.get(next.getAndIncrement())) : Optional.empty(),
                    deadline(), WAIT);
        } finally {
            tally = round.close(WAIT);
            log.info("[AgyRealRun] 三段 events={}", trace.events);
            log.info("[AgyRealRun] 三段 工具={} 模型调用={} prompt={} completion={} cached={} notes={}", tally.toolCalls(),
                    tally.modelCalls(), tally.usage().promptTokens(), tally.usage().completionTokens(),
                    tally.usage().cachedTokens(), tools.notes);
        }

        log.info("[AgyRealRun] 三段 replies={}", replies);
        assertThat(replies).hasSize(3).allSatisfy(reply -> assertThat(reply).isNotBlank());
        // 工具经 MCP 真被调到，参数递得进来
        assertThat(tools.notes).isNotEmpty().allSatisfy(note -> assertThat(note).contains("101234"));
        assertThat(tally.toolCalls()).extracting(call -> call.path("tool").asString()).contains("lab_quote", "lab_note");
        // 钩子报的次数和模型答完的次数对得上：联网搜索、插进去的话都不多数也不少数
        assertThat(repliesDone()).isEqualTo(tally.modelCalls());
        assertThat(trace.events).contains("stage Additional instruction: from now on end every answer with the tag [ACK].");
        assertThat(tally.usage().promptTokens()).isPositive();
        assertThat(tally.usage().completionTokens()).isPositive();
        log.info("[AgyRealRun] 三段 搜了没有={} 插的话照做了没有={}",
                tally.toolCalls().stream().anyMatch(call -> "search_web".equals(call.path("tool").asString())),
                replies.stream().filter(reply -> reply.contains("[ACK]")).count());
    }

    @Test
    void 到了调用上限_工具不再执行_它还是给得出答复() throws Exception {
        AgyRunner.Round round = agy.runner().open(job("real/limit", 3, false), trace, List::of);
        AgyRunner.Tally tally;
        List<String> replies;
        try {
            replies = round.run("real limit", "Call lab_quote for these symbols strictly one at a time - one call per turn, "
                            + "wait for each result before the next: A1USDT, A2USDT, A3USDT, A4USDT, A5USDT. Then list the prices you got.",
                    (reply, exhausted) -> Optional.empty(), deadline(), WAIT);
        } finally {
            tally = round.close(WAIT);
            log.info("[AgyRealRun] 上限 events={}", trace.events);
            log.info("[AgyRealRun] 上限 工具={} 模型调用={}", tally.toolCalls(), tally.modelCalls());
        }

        log.info("[AgyRealRun] 上限 replies={}", replies);
        assertThat(replies).singleElement().asString().isNotBlank();
        // 上限 3：第 3 次调模型起，要的工具一个都不执行
        int third = indexOfNth("callStart", 3);
        if (third >= 0) {
            assertThat(trace.events.subList(third, trace.events.size())).noneMatch(e -> e.startsWith("result lab_quote"));
        }
        assertThat(repliesDone()).isEqualTo(tally.modelCalls());
    }

    /** 第 n 个这种事件在第几个位置，没有那么多个返回 -1 */
    private int indexOfNth(String event, int n) {
        int seen = 0;
        for (int i = 0; i < trace.events.size(); i++) {
            if (trace.events.get(i).equals(event) && ++seen == n) {
                return i;
            }
        }
        return -1;
    }
}
