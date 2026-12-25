package com.mawai.wiibagent.controller;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.learning.TraderReminders;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.TraderService;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.i18n.Langs.speaks;
import static com.mawai.wiibagent.trader.prompt.TraderPromptWords.TRADER_PROMPT;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 直接出文案的三个接口：用当前用户选的那门 AI 产出语言 */
class TraderControllerTest {

    private static final long USER = 3L;

    private final TraderService traderService = mock(TraderService.class);
    private final TraderReminders reminders = mock(TraderReminders.class);
    /** 这三个接口用不到的依赖给 null */
    private final TraderController controller = new TraderController(traderService, null, null, null,
            new TraderPromptAssembler(mock(AiTraderMapper.class)), null, null, null, speaks(AgentLang.EN, USER),
            new MessageCatalog(), null, reminders, null, null, null, null, null, null);

    @Test
    void 提示词预览用用户的语言() {
        assertThat(controller.promptTemplate(USER, new TraderController.PromptPreviewRequest(null, null, null, null)).getData())
                .contains("fresh session with no memory");
    }

    @Test
    void 默认交易指令用用户的语言() {
        assertThat(controller.defaultInstructions(USER).getData()).isEqualTo(en(TRADER_PROMPT::defaultInstructions));
    }

    /** 重写的全文要落库 */
    @Test
    void 删经验提醒后用用户的语言重写全文() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        when(traderService.owned(USER, 7L)).thenReturn(t);
        when(reminders.delete(7L, 9L)).thenReturn(true);
        AtomicReference<AgentLang> lang = new AtomicReference<>();
        when(reminders.writeMemory(t)).thenAnswer(_ -> {
            lang.set(LangScope.current());
            return null;
        });

        controller.deleteReminder(USER, 7L, 9L);

        assertThat(lang).hasValue(AgentLang.EN);
    }

    /** 清的是这个 trader 现在这一局的，清完全文也要重写 */
    @Test
    void 清空经验提醒清本局的并重写全文() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(3);
        when(traderService.owned(USER, 7L)).thenReturn(t);

        controller.clearReminders(USER, 7L);

        verify(reminders).clear(7L, 3);
        verify(reminders).writeMemory(t);
    }
}
