package com.mawai.wiibagent.agy;

import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * agy 每次调模型前打过来的钩子入口（PreInvocation）。对应 ReactLoop 每次调模型前做的两件事：计数、取插进来的话。
 * 钩子在 agy 那头是同步的，这里回得慢它就卡着不调模型。
 * 和 MCP 入口一样只收本机来的、带本轮令牌的请求。
 */
@RestController
@RequiredArgsConstructor
public class AgyHookController {

    static final String PATH = "/agy/hook";

    private final AgyRuns runs;

    /** 回包是 agy 钩子的输出格式：没话要插就是空对象，有就每条一个 userMessage */
    @PostMapping(PATH)
    public ResponseEntity<String> beforeModelCall(HttpServletRequest request) {
        AgyRun run = runs.caller(request);
        if (run == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        ObjectNode reply = MAPPER.createObjectNode();
        List<String> interjections = run.beforeModelCall();
        if (!interjections.isEmpty()) {
            ArrayNode steps = reply.putArray("injectSteps");
            interjections.forEach(text -> steps.addObject().put("userMessage", text));
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(MAPPER.writeValueAsString(reply));
    }
}
