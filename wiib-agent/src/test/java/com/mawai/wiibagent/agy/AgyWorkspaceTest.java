package com.mawai.wiibagent.agy;

import com.mawai.wiibagent.llm.ModelCallLimiter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import tools.jackson.databind.JsonNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/** 工作目录的三个文件：agy 认的格式，逐字段对 */
class AgyWorkspaceTest {

    private static final String BASE_URL = "http://127.0.0.1:8082";

    static final class TwoTools {

        @Tool(name = "klines", description = "K lines.")
        public String klines(String symbol) {
            return symbol;
        }

        @Tool(name = "open_position", description = "Open.")
        public String openPosition(String symbol) {
            return symbol;
        }
    }

    @TempDir
    Path workspace;

    private final AgyRun run = new AgyRuns().open(List.of(ToolCallbacks.from(new TwoTools())),
            new ModelCallLimiter(16, "NOT-EXECUTED", "LAST-CALL"), null);

    private AgyLaunch launch(List<String> builtinTools, AgyRun run) {
        return new AgyLaunch(1L, workspace, "gemini-4-neon-high", "第一行\n第二行", builtinTools, run);
    }

    private JsonNode json(String file) throws Exception {
        return MAPPER.readTree(Files.readString(workspace.resolve(".agents").resolve(file)));
    }

    @Test
    void agent文件正文是系统提示词_tools是许用的自带工具() throws Exception {
        AgyWorkspace.write(launch(List.of("search_web"), run), BASE_URL);

        assertThat(Files.readString(workspace.resolve(".agents/agents/wiib-trader.md"))).isEqualTo("""
                ---
                name: wiib-trader
                description: wiib-trader
                tools:
                  - search_web
                ---
                第一行
                第二行
                """);
    }

    @Test
    void 不许用自带工具时tools是空表() throws Exception {
        AgyWorkspace.write(launch(List.of(), run), BASE_URL);

        assertThat(Files.readString(workspace.resolve(".agents/agents/wiib-trader.md"))).startsWith("""
                ---
                name: wiib-trader
                description: wiib-trader
                tools: []
                ---
                """);
    }

    @Test
    void mcp配置指向本机入口_带本轮令牌_工具都是eager() throws Exception {
        AgyWorkspace.write(launch(List.of(), run), BASE_URL);

        JsonNode server = json("mcp_config.json").path("mcpServers").path("wiib");
        assertThat(server.path("serverUrl").asString()).isEqualTo("http://127.0.0.1:8082/agy/mcp");
        assertThat(server.path("headers").path("Authorization").asString()).isEqualTo("Bearer " + run.token());
        assertThat(server.path("tools")).hasSize(2);
        assertThat(server.path("tools").path("klines").path("eager").asBoolean()).isTrue();
        assertThat(server.path("tools").path("open_position").path("eager").asBoolean()).isTrue();
    }

    @Test
    void 钩子是每次调模型前用curl打本机入口_带本轮令牌() throws Exception {
        AgyWorkspace.write(launch(List.of(), run), BASE_URL);

        JsonNode handlers = json("hooks.json").path("wiib").path("PreInvocation");
        assertThat(handlers).hasSize(1);
        assertThat(handlers.get(0).path("type").asString()).isEqualTo("command");
        assertThat(handlers.get(0).path("command").asString()).isEqualTo("curl -s -m 120 -X POST"
                + " -H 'Content-Type: application/json' -H 'Authorization: Bearer " + run.token() + "'"
                + " --data-binary @- http://127.0.0.1:8082/agy/hook");
        assertThat(handlers.get(0).path("timeout").asInt()).isEqualTo(125);
    }

    /** 统一复盘和单笔复盘共用一个目录：不带工具的这一轮要把上一轮留下的 MCP 和钩子配置盖成空的 */
    @Test
    void 不接工具的一轮把上一轮留下的配置盖成空的() throws Exception {
        AgyWorkspace.write(launch(List.of(), run), BASE_URL);

        AgyWorkspace.write(launch(List.of(), null), BASE_URL);

        assertThat(json("mcp_config.json").path("mcpServers").isEmpty()).isTrue();
        assertThat(json("hooks.json").isEmpty()).isTrue();
    }
}
