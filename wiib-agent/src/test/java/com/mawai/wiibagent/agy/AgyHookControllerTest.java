package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.ModelCallLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;

import static com.mawai.wiibagent.i18n.Langs.zh;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/** 每次调模型前的钩子入口：计数，把要插的话按 agy 钩子的输出格式带回去 */
class AgyHookControllerTest {

    /** 记下第几次调模型；第 2 次时有两句话要插 */
    static final class Interjecting implements AgyRun.Listener {

        final List<Integer> numbers = new ArrayList<>();

        @Override
        public List<String> beforeModelCall(int number) {
            numbers.add(number);
            return number == 2 ? List.of("ETHUSDT 触发了警报", "到点的例行") : List.of();
        }

        @Override
        public void toolCalled(String callId, String name, String arguments) {
        }

        @Override
        public void toolResult(String callId, String name, String result) {
        }

        @Override
        public void toolSkipped(String callId, String name, String result) {
        }
    }

    private final AgyRuns runs = new AgyRuns();
    private final AgyHookController controller = new AgyHookController(runs);
    private final Interjecting listener = new Interjecting();
    private final AgyRun run = zh(() -> runs.open(List.of(), new ModelCallLimiter(16, "NOT-EXECUTED", "LAST-CALL"), listener));

    private ResponseEntity<String> post(String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AgyHookController.PATH);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return controller.beforeModelCall(request);
    }

    @Test
    void 每打一次计一次模型调用_没话要插回空对象() {
        JsonNode reply = MAPPER.readTree(post("Bearer " + run.token()).getBody());

        assertThat(reply.isEmpty()).isTrue();
        assertThat(run.modelCalls()).isEqualTo(1);
        assertThat(listener.numbers).containsExactly(1);
    }

    @Test
    void 要插的话每条一个userMessage() {
        post("Bearer " + run.token());

        JsonNode steps = MAPPER.readTree(post("Bearer " + run.token()).getBody()).path("injectSteps");

        assertThat(steps).hasSize(2);
        assertThat(steps.get(0).path("userMessage").asString()).isEqualTo("ETHUSDT 触发了警报");
        assertThat(steps.get(1).path("userMessage").asString()).isEqualTo("到点的例行");
        assertThat(listener.numbers).containsExactly(1, 2);
    }

    @Test
    void 不带本轮令牌的不认也不计数() {
        assertThat(post(null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("Bearer nope").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(run.modelCalls()).isZero();
    }
}
