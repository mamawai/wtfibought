package com.mawai.wiibagent.chat;

import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.chat.store.ChatContextStore;
import com.mawai.wiibagent.chat.store.ChatHistoryService;
import com.mawai.wiibagent.chat.store.ChatRowKind;
import com.mawai.wiibagent.i18n.LangScope;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

import static com.mawai.wiibagent.chat.ChatWords.CHAT;

/**
 * 重新生成前的上下文回退：把模型侧会话上下文退回"最后一问已在、回答未出"的状态。
 * <p>
 * 与 HTTP 无关——"回不去"只交回 empty，翻成 2206 是 {@link ChatWorkbenchController} 的事。
 * 独立成类是为了能单独立起来测：它要钉的三条（标记只是候选 / 压缩首问那个假位置 / 跨语言认标记）
 * 一条都用不上模型、名额闸与 SSE。
 */
@Component
@RequiredArgsConstructor
public class ChatTurnRewinder {

    private final ChatHistoryService chatHistoryService;
    private final ChatContextStore contextStore;

    /**
     * 回退的产物：要重问的原文、那条等着被顶替的旧答案行、回退前的上下文
     *
     * @param before 回退前的上下文：这一轮最后旧答案还留在页面上（一个字没出就停、报错、产出为空）时原样存回去，
     *               见 {@link ChatTurnStreamer}
     */
    public record Rollback(String question, long answerId, ChatContextStore.State before) {
    }

    /**
     * 回退并交出要重问的原文、那条待顶替的旧答案行和回退前的上下文。
     * <p>
     * 上下文从尾部回删到本轮提问为止（含它）——一轮的尾巴不止"一问一答"，中间还夹着 tool_call 配对、
     * 子运行报告与收尾指令。展示表这里一行不动：旧答案要留到新答案确实落库之后才删，见 {@link ChatTurnStreamer}。
     * <p>
     * <b>光靠轮起始标记定位不住</b>：整理上下文会把上一轮的提问<b>原样</b>留在摘要后面（见 {@link ContextCompactor}），
     * 老会话的压缩还把首条用户消息原样放在队首，那几条同样带着标记。
     * 所以标记只用来找候选，还要拿它与展示表里那条提问核对——对不上就说明本轮提问已被压进摘要，回不去了。
     * <p>
     * 回不去的一律交回 empty，不做半吊子的补偿。几种回不去的原因在 HTTP 上是同一个码，不分型。
     * <p>
     * <b>调用方必须先拿到名额再调</b>：此刻没有别的轮在跑（唤醒轮也占同一个名额），
     * 读到的历史与上下文不会被人从背后改掉，回退也不会被别人的落库覆盖。
     */
    public Optional<Rollback> rewind(String sessionId, long userId) {
        List<ChatHistoryService.ChatMessage> history = chatHistoryService.messages(sessionId);
        if (history.isEmpty() || !"assistant".equals(history.getLast().role())
                || ChatRowKind.DEFERRED.equals(history.getLast().kind())) {
            return Optional.empty();
        }
        ChatHistoryService.ChatMessage answer = history.getLast();
        String question = null;
        for (int i = history.size() - 2; i >= 0; i--) {
            if ("user".equals(history.get(i).role())) {
                question = history.get(i).content();
                break;
            }
        }
        if (question == null) {
            return Optional.empty();
        }
        ChatContextStore.State state = contextStore.load(sessionId);
        List<Message> context = state.messages();
        int cut = cutAt(context, question);
        if (cut < 0) {
            return Optional.empty();
        }
        // 老会话：切在队首且紧跟着 SystemMessage 摘要（只有老压缩会写它），说明命中的是压缩原样放回的首问，
        // 不是本轮提问——同一句常用问法在一个会话里问两遍就会这样，文本对得上但位置是假的，照切会把整段上下文连摘要清空
        if (cut == 0 && context.size() > 1 && context.get(1) instanceof SystemMessage) {
            return Optional.empty();
        }
        // 回删之后上下文变小了，读数作废，下一轮按字数估
        contextStore.save(sessionId, userId,
                new ChatContextStore.State(List.copyOf(context.subList(0, cut)), null, state.prefix()));
        return Optional.of(new Rollback(question, answer.id(), state));
    }

    /**
     * 从尾部找本轮提问那条（带轮起始标记的 user 消息，认法见 {@link ChatTurnStreamer#turnLang}）。
     * 核对用命中那门语言的问题前缀——enriched 是一门语言一次拼成的，不存在跨语言混拼。
     *
     * @return 切点下标；-1=一条带标记的都没有，或命中那条与提问对不上，两种都是回不去
     */
    private int cutAt(List<Message> context, String question) {
        for (int i = context.size() - 1; i >= 0; i--) {
            Optional<AgentLang> lang = ChatTurnStreamer.turnLang(context.get(i));
            if (lang.isPresent()) {
                // 核对的是 enriched 的尾巴（拼法见 ChatTurnStreamer.Turn.run），对不上就是本轮提问已被压进摘要，
                // 命中的是更早留下的那问——照它切会把中间好几轮一起抹掉
                return context.get(i).getText()
                        .endsWith(LangScope.call(lang.get(), CHAT::turnQuestionPrefix) + question) ? i : -1;
            }
        }
        return -1;
    }
}
