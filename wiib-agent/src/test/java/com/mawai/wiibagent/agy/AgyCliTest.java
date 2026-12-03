package com.mawai.wiibagent.agy;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AgyCliTest {

    /** 本进程的环境变量里有库密码、内部令牌，不往 agy 那边传 */
    @Test
    void 起agy时只带这几项环境变量() {
        assertThat(new AgyCli("agy", 8082).agy(List.of("models")).environment().keySet())
                .contains("AGY_CLI_DISABLE_AUTO_UPDATE")
                .isSubsetOf("PATH", "HOME", "AGY_CLI_DISABLE_AUTO_UPDATE");
    }

    /** 喂的是服务器上 `agy models` 真吐出来的样子：开头一句提示，后面一行一个，模型名和显示名之间是制表符 */
    @Test
    void 模型清单一行一个_制表符前是模型名后是显示名() {
        String output = """
                Fetching available models...
                gemini-4-neon-high\tGemini 4 Neon (High)
                gemini-pro-orchestrator\tOrchestrator (Carbon)
                claude-opus-5-5-high\tClaude Opus 5.5 (High)
                """;

        assertThat(AgyCli.parseModels(output)).containsExactly(
                new AgyCli.Model("gemini-4-neon-high", "Gemini 4 Neon (High)"),
                new AgyCli.Model("gemini-pro-orchestrator", "Orchestrator (Carbon)"),
                new AgyCli.Model("claude-opus-5-5-high", "Claude Opus 5.5 (High)"));
    }
}
