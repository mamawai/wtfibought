package com.mawai.wiibagent.chat.store;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;

import static com.mawai.wiibagent.chat.ChatWords.CHAT;
import static com.mawai.wiibagent.chat.gate.HitlWords.HITL;
import static com.mawai.wiibagent.i18n.Langs.zh;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * 特殊行的认领。要钉的是"<b>换了语言还认得出</b>"——这两行的正文跟着用户语言变，
 * 只认中文那一份的话，英文用户身上就会现出两个症状：补答行冒出重新生成按钮、
 * 历史里多出一句自己从没说过的话。
 */
class ChatRowKindTest {

    @Test
    void 两门语言的补答行都认得出() {
        for (AgentLang lang : AgentLang.values()) {
            assertThat(ChatRowKind.of("assistant", LangScope.call(lang, CHAT::deferredPrefix) + "问题」】\n\n答案"))
                    .as("%s 的补答行", lang.code())
                    .isEqualTo(ChatRowKind.DEFERRED);
        }
    }

    /** 唤醒轮的补充回答同理：对应提问不在会话末尾，与补答行同一个码 */
    @Test
    void 两门语言的唤醒补充行都认得出() {
        for (AgentLang lang : AgentLang.values()) {
            String header = LangScope.call(lang, CHAT::wakeHeader);
            assertThat(ChatRowKind.of("assistant", header + "\n\n补充的答案"))
                    .as("%s 的唤醒补充行", lang.code())
                    .isEqualTo(ChatRowKind.DEFERRED);
        }
    }

    @Test
    void 两门语言的续跑指令都认得出() {
        for (AgentLang lang : AgentLang.values()) {
            assertThat(ChatRowKind.of("user", LangScope.call(lang, HITL::resumeMessage)))
                    .as("%s 的续跑指令", lang.code())
                    .isEqualTo(ChatRowKind.HITL_RESUME);
        }
    }

    @Test
    void 普通问答不认领() {
        assertThat(ChatRowKind.of("user", "BTC 怎么样")).isNull();
        assertThat(ChatRowKind.of("assistant", "BTC 现在……")).isNull();
        assertThat(ChatRowKind.of("assistant", null)).isNull();
    }

    @Test
    void 两种码按角色分流不互串() {
        // 用户自己把补答标头当问题打进来，那也只是一句提问，不是补答行
        assertThat(ChatRowKind.of("user", zh(CHAT::deferredPrefix) + "问题」】")).isNull();
        // 反过来，模型答案里复述了那句续跑指令也不算续跑指令
        assertThat(ChatRowKind.of("assistant", zh(HITL::resumeMessage))).isNull();
    }
}
