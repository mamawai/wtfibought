package com.mawai.wiibagent.agy;

import tools.jackson.databind.JsonNode;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * agy 往 stdout 吐的事件（--output-format stream-json，一行一个 JSON）里用得上的几种。
 * 外层的 event 是 init / step_update / result；step_update 里的 step_type 是 user_input / agent_response / tool。
 */
sealed interface AgyEvent {

    /**
     * 模型回复那一步的一次更新。文字是一小段一小段来的；只调工具不说话的回复 delta 是空串。
     *
     * @param usage 非 null 表示这一次模型调用结束了，是这一次的用量
     */
    record Reply(String delta, AgySession.Usage usage) implements AgyEvent {
    }

    /**
     * 工具那一步：先来一次还在做的，做完再来一次。经 MCP 的工具名字是 mcp_ 开头，agy 自带的（联网搜索）不是。
     *
     * @param arguments 参数的 JSON 文本
     */
    record Tool(int step, String name, String arguments, boolean done) implements AgyEvent {
    }

    /** 一段答完。status 是 SUCCESS 才算成；response 是这一段最后那条回复的全文；error 没有就是 null */
    record Result(String status, String response, String error) implements AgyEvent {
    }

    /** 一行 stdout 对应的事件；用不上的（init、user_input）返回 null */
    static AgyEvent parse(String line) {
        JsonNode node = MAPPER.readTree(line);
        return switch (node.path("event").asString()) {
            case "step_update" -> step(node.path("step_update"));
            case "result" -> {
                JsonNode result = node.path("result");
                JsonNode error = result.get("error");
                yield new Result(result.path("status").asString(), result.path("response").asString(),
                        error == null ? null : error.asString());
            }
            default -> null;
        };
    }

    private static AgyEvent step(JsonNode step) {
        return switch (step.path("step_type").asString()) {
            case "agent_response" -> {
                JsonNode usage = step.get("usage");
                yield new Reply(step.path("text_delta").asString(), usage == null ? null
                        : new AgySession.Usage(usage.path("input_tokens").asLong(), usage.path("output_tokens").asLong(),
                        usage.path("cache_read_tokens").asLong()));
            }
            case "tool" -> new Tool(step.path("step_index").asInt(), step.path("tool_name").asString(),
                    MAPPER.writeValueAsString(step.path("tool_info").get("parameters")),
                    "DONE".equals(step.path("state").asString()));
            default -> null;
        };
    }
}
