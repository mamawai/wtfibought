package com.mawai.wiibagent.agy;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * agy 调工具的入口（MCP，Streamable HTTP）。只实现用得上的几个方法：initialize、ping、tools/list、tools/call，
 * 回普通 JSON，不开服务端推送的流。工具是这一轮自己的那一批，按令牌找到 {@link AgyRun}。
 * <p>
 * 不走站内登录，也不走 /internal 的进程间令牌：只收本机来的、带本轮令牌的请求，见 {@link AgyRuns#caller}。
 */
@RestController
@RequiredArgsConstructor
public class AgyMcpController {

    static final String PATH = "/agy/mcp";

    /** JSON-RPC 的"没有这个方法" */
    private static final int METHOD_NOT_FOUND = -32601;

    private final AgyRuns runs;

    @PostMapping(PATH)
    public ResponseEntity<String> handle(@RequestBody JsonNode body, HttpServletRequest request) {
        AgyRun run = runs.caller(request);
        if (run == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        JsonNode id = body.get("id");
        if (id == null) {
            // 不带 id 的是通知（比如 notifications/initialized、notifications/cancelled），收下就行
            return ResponseEntity.accepted().build();
        }
        JsonNode params = body.path("params");
        String method = body.path("method").asString();
        ObjectNode reply = MAPPER.createObjectNode().put("jsonrpc", "2.0");
        reply.set("id", id);
        switch (method) {
            case "initialize" -> reply.set("result", initialized(params));
            case "ping" -> reply.set("result", MAPPER.createObjectNode());
            case "tools/list" -> reply.set("result", toolList(run));
            case "tools/call" -> {
                JsonNode arguments = params.get("arguments");
                Optional<String> result = run.call(params.path("name").asString(),
                        arguments == null ? "{}" : MAPPER.writeValueAsString(arguments));
                if (result.isEmpty()) {
                    // 找到这一轮之后它刚好收尾了
                    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
                }
                reply.set("result", toolResult(result.get()));
            }
            // agy 会先试一个新版协议的 server/discover，答"没有这个方法"它就退回 initialize
            default -> reply.set("error", MAPPER.createObjectNode()
                    .put("code", METHOD_NOT_FOUND).put("message", "Method not found: " + method));
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(MAPPER.writeValueAsString(reply));
    }

    /** agy 连上后会发一个 GET 想开服务端推送的流：没有这种流，答 405 它就不再要了 */
    @GetMapping(PATH)
    public ResponseEntity<Void> noStream() {
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED).build();
    }

    /** 客户端要哪个协议版本就答哪个：用到的这几个方法各版本一样 */
    private static ObjectNode initialized(JsonNode params) {
        ObjectNode capabilities = MAPPER.createObjectNode();
        capabilities.set("tools", MAPPER.createObjectNode());
        ObjectNode result = MAPPER.createObjectNode().put("protocolVersion", params.path("protocolVersion").asString());
        result.set("capabilities", capabilities);
        result.set("serverInfo", MAPPER.createObjectNode().put("name", "wiib").put("version", "1"));
        return result;
    }

    private static ObjectNode toolList(AgyRun run) {
        ArrayNode tools = MAPPER.createArrayNode();
        for (ToolDefinition definition : run.toolDefinitions()) {
            tools.addObject().put("name", definition.name()).put("description", definition.description())
                    .set("inputSchema", MAPPER.readTree(definition.inputSchema()));
        }
        ObjectNode result = MAPPER.createObjectNode();
        result.set("tools", tools);
        return result;
    }

    private static ObjectNode toolResult(String text) {
        ObjectNode result = MAPPER.createObjectNode();
        result.putArray("content").addObject().put("type", "text").put("text", text);
        return result.put("isError", false);
    }
}
