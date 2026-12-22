package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.ModelCallLimiter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;

import static com.mawai.wiibagent.i18n.Langs.zh;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/** agy 调工具的入口：只认本机来的本轮令牌，各轮只看得到自己的工具，agy 实际会发的那几种请求各怎么答 */
class AgyMcpControllerTest {

    private static final ModelCallLimiter BUDGET = new ModelCallLimiter(16, "NOT-EXECUTED", "LAST-CALL");

    private static final AgyRun.Listener QUIET = new AgyRun.Listener() {
        @Override
        public List<String> beforeModelCall(int number) {
            return List.of();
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
    };

    static final class EchoTool {

        @Tool(name = "echo", description = "Echo back the text.")
        public String echo(String text) {
            return "echo: " + text;
        }
    }

    static final class OtherTool {

        @Tool(name = "other", description = "Another tool.")
        public String other() {
            return "other";
        }
    }

    private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";

    private final AgyRuns runs = new AgyRuns();
    private final AgyMcpController controller = new AgyMcpController(runs);

    private AgyRun open(Object tool) {
        return zh(() -> runs.open(List.of(ToolCallbacks.from(tool)), BUDGET, QUIET));
    }

    /** authorization 为 null 就不带这个头 */
    private ResponseEntity<String> post(String remoteAddr, String authorization, String body) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", AgyMcpController.PATH);
        request.setRemoteAddr(remoteAddr);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return controller.handle(MAPPER.readTree(body), request);
    }

    /** 本机来的、带这一轮令牌的请求，取回包的 JSON */
    private JsonNode rpc(AgyRun run, String body) {
        ResponseEntity<String> response = post("127.0.0.1", "Bearer " + run.token(), body);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return MAPPER.readTree(response.getBody());
    }

    @Test
    void 只认本机来的带本轮令牌的请求() {
        AgyRun run = open(new EchoTool());

        assertThat(post("127.0.0.1", "Bearer " + run.token(), PING).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(post("0:0:0:0:0:0:0:1", "Bearer " + run.token(), PING).getStatusCode()).isEqualTo(HttpStatus.OK);
        // 经网关进来的：对端是网关容器的地址
        assertThat(post("172.18.0.5", "Bearer " + run.token(), PING).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("127.0.0.1", "Bearer nope", PING).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("127.0.0.1", null, PING).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void 这一轮收尾之后令牌作废() {
        AgyRun run = open(new EchoTool());

        runs.close(run, Duration.ZERO);

        assertThat(post("127.0.0.1", "Bearer " + run.token(), PING).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void 各轮只看得到自己的工具() {
        AgyRun echo = open(new EchoTool());
        AgyRun other = open(new OtherTool());
        String list = "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{}}";

        JsonNode echoTools = rpc(echo, list).path("result").path("tools");
        assertThat(echoTools).hasSize(1);
        assertThat(echoTools.get(0).path("name").asString()).isEqualTo("echo");
        assertThat(echoTools.get(0).path("description").asString()).isEqualTo("Echo back the text.");
        assertThat(echoTools.get(0).path("inputSchema").path("properties").has("text")).isTrue();

        JsonNode otherTools = rpc(other, list).path("result").path("tools");
        assertThat(otherTools).hasSize(1);
        assertThat(otherTools.get(0).path("name").asString()).isEqualTo("other");
    }

    @Test
    void toolsCall把参数交给工具回执包成文本() {
        AgyRun run = open(new EchoTool());
        run.beforeModelCall();

        // agy 实际发的样子：params 里带着它自己的 _meta
        JsonNode reply = rpc(run, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{"
                + "\"_meta\":{\"antigravity.google/conversation_id\":\"c1\",\"progressToken\":\"p:2\"},"
                + "\"name\":\"echo\",\"arguments\":{\"text\":\"hello-42\"}}}");

        assertThat(reply.path("id").asInt()).isEqualTo(4);
        JsonNode result = reply.path("result");
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(result.path("content").get(0).path("type").asString()).isEqualTo("text");
        assertThat(result.path("content").get(0).path("text").asString()).contains("echo: hello-42");
        assertThat(run.calls()).hasSize(1);
    }

    @Test
    void initialize答客户端要的协议版本() {
        AgyRun run = open(new EchoTool());

        JsonNode result = rpc(run, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\",\"params\":{"
                + "\"clientInfo\":{\"name\":\"antigravity-client\",\"version\":\"v1.0.0\"},\"protocolVersion\":\"2025-11-25\","
                + "\"capabilities\":{\"roots\":{\"listChanged\":true}}}}").path("result");

        assertThat(result.path("protocolVersion").asString()).isEqualTo("2025-11-25");
        assertThat(result.path("capabilities").has("tools")).isTrue();
        assertThat(result.path("serverInfo").path("name").asString()).isEqualTo("wiib");
    }

    /** agy 先试的 server/discover：答没有这个方法，它退回 initialize */
    @Test
    void 不认识的方法答没有这个方法() {
        AgyRun run = open(new EchoTool());

        JsonNode reply = rpc(run, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\",\"params\":{}}");

        assertThat(reply.path("error").path("code").asInt()).isEqualTo(-32601);
        assertThat(reply.has("result")).isFalse();
    }

    @Test
    void 通知只收下不回内容() {
        AgyRun run = open(new EchoTool());

        ResponseEntity<String> response = post("127.0.0.1", "Bearer " + run.token(),
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\",\"params\":{}}");

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(response.getBody()).isNull();
    }

    @Test
    void 开流的GET答405() {
        assertThat(controller.noStream().getStatusCode()).isEqualTo(HttpStatus.METHOD_NOT_ALLOWED);
    }
}
