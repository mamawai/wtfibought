package com.mawai.wiibagent.agy;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** stdout 的一行 → 事件。用的都是服务器上 agy 1.5.23 真吐出来的行（会话号截短了） */
class AgyEventTest {

    @Test
    void 回复的文字一小段一小段来_结束那次带这一次调用的用量() {
        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"93cb\",\"step_index\":1,"
                + "\"state\":\"ACTIVE\",\"step_type\":\"agent_response\",\"text_delta\":\"pong\"}}"))
                .isEqualTo(new AgyEvent.Reply("pong", null));

        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"93cb\",\"step_index\":1,"
                + "\"state\":\"DONE\",\"step_type\":\"agent_response\",\"text_delta\":\"\\n\",\"duration_seconds\":2.003077207,"
                + "\"usage\":{\"input_tokens\":10543,\"output_tokens\":2,\"thinking_tokens\":0,\"cache_read_tokens\":0,\"total_tokens\":10545}}}"))
                .isEqualTo(new AgyEvent.Reply("\n", new AgySession.Usage(10543, 2, 0)));
    }

    @Test
    void 只调工具不说话的回复没有文字只有用量() {
        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"550d\",\"step_index\":1,"
                + "\"state\":\"DONE\",\"step_type\":\"agent_response\",\"duration_seconds\":2.5869334630000003,"
                + "\"usage\":{\"input_tokens\":2275,\"output_tokens\":39,\"thinking_tokens\":23,\"cache_read_tokens\":9216,\"total_tokens\":2314}}}"))
                .isEqualTo(new AgyEvent.Reply("", new AgySession.Usage(2275, 39, 9216)));
    }

    @Test
    void 工具步先来一次在做的再来一次做完的() {
        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"550d\",\"step_index\":2,"
                + "\"state\":\"ACTIVE\",\"step_type\":\"tool\",\"tool_name\":\"mcp_wiib_lab_echo\","
                + "\"tool_info\":{\"name\":\"mcp_wiib_lab_echo\",\"parameters\":{\"text\":\"hello-42\"}}}}"))
                .isEqualTo(new AgyEvent.Tool(2, "mcp_wiib_lab_echo", "{\"text\":\"hello-42\"}", false));

        // 自带的联网搜索做完时不给结果正文
        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"5b83\",\"step_index\":2,"
                + "\"state\":\"DONE\",\"step_type\":\"tool\",\"tool_name\":\"search_web\",\"duration_seconds\":3.48487875,"
                + "\"tool_info\":{\"name\":\"search_web\",\"parameters\":{\"query\":\"what is Bitcoin halving\"}}}}"))
                .isEqualTo(new AgyEvent.Tool(2, "search_web", "{\"query\":\"what is Bitcoin halving\"}", true));
    }

    @Test
    void 一段答完的result() {
        assertThat(AgyEvent.parse("{\"event\":\"result\",\"result\":{\"conversation_id\":\"93cb\",\"status\":\"SUCCESS\","
                + "\"response\":\"pong\\n\",\"duration_seconds\":2.065894136,\"num_turns\":1,"
                + "\"usage\":{\"input_tokens\":10543,\"output_tokens\":2,\"thinking_tokens\":0,\"cache_read_tokens\":0,\"total_tokens\":10545}}}"))
                .isEqualTo(new AgyEvent.Result("SUCCESS", "pong\n", null));

        // 被杀掉时最后吐的那一个
        assertThat(AgyEvent.parse("{\"event\":\"result\",\"result\":{\"conversation_id\":\"ca72\",\"status\":\"ERROR\","
                + "\"response\":\"\",\"error\":\"interrupted\",\"duration_seconds\":2.95831379,\"num_turns\":1,"
                + "\"usage\":{\"input_tokens\":11237,\"output_tokens\":97,\"thinking_tokens\":54,\"cache_read_tokens\":0,\"total_tokens\":11334},"
                + "\"finished_reason\":\"interrupted\"}}"))
                .isEqualTo(new AgyEvent.Result("ERROR", "", "interrupted"));
    }

    @Test
    void 用不上的行返回null() {
        assertThat(AgyEvent.parse("{\"event\":\"init\",\"conversation_id\":\"93cb\",\"init\":{\"model\":\"gemini-4-hydrogen-low\","
                + "\"cwd\":\"/work/t0\",\"tools\":[\"call_mcp_tool\",\"search_web\"],\"permission_mode\":\"request-review\"}}")).isNull();
        // 钩子插进去的话在 stdout 里也是这种
        assertThat(AgyEvent.parse("{\"event\":\"step_update\",\"step_update\":{\"conversation_id\":\"93cb\",\"step_index\":0,"
                + "\"state\":\"DONE\",\"step_type\":\"user_input\"}}")).isNull();
    }
}
