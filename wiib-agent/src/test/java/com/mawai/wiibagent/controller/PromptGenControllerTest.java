package com.mawai.wiibagent.controller;

import com.mawai.wiibagent.chat.ChatTestEndpoints;
import com.mawai.wiibagent.promptgen.PromptGenService;
import com.mawai.wiibcommon.enums.AgentLang;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.mawai.wiibagent.i18n.Langs.speaks;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class PromptGenControllerTest {

    /** 生成器那边只兜 Exception，穿出来的 Error 由 controller 说句兜底的话、关掉通道，不然前端挂到超时 */
    @Test
    void 一轮抛Error时照样收口() {
        PromptGenService service = mock(PromptGenService.class);
        doThrow(new StackOverflowError()).when(service).start(any(), anyLong(), any(), anyLong(), any(), any());
        PromptGenController controller = new PromptGenController(service, ChatTestEndpoints.openGate(1), speaks(AgentLang.ZH, 1L));

        try (MockedConstruction<SseEmitter> emitters = mockConstruction(SseEmitter.class)) {
            controller.start(1L, new PromptGenController.StartRequest(3L, null, "zh"), mock(HttpServletResponse.class));

            verify(emitters.constructed().getFirst(), timeout(5_000)).complete();
        }
    }
}
