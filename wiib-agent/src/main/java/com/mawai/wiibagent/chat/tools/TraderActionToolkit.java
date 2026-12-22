package com.mawai.wiibagent.chat.tools;

import com.mawai.wiibagent.chat.gate.WorkbenchRunRegistry;
import com.mawai.wiibagent.i18n.Text;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.node.ObjectNode;

import static com.mawai.wiibagent.chat.tools.FormWords.FORM;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 对 trader 动手的三个入口，挂在主 agent 上（与 {@link DeepAnalysisToolkit} 并列）。
 * <p>
 * <b>它们只开表单，不执行</b>：每个工具都只往 SSE 推一张待填的卡，用户在卡上按下按钮才真动手，
 * 执行走 REST 打到 TraderActionService。所以模型没有能力唤醒、整理记忆或落库留言——
 * 这正是这层存在的意义，误触最多是多弹一张卡。
 * 带了 trader（名字）也只是让卡上先高亮那个，对哪个 trader 动手仍由用户在卡上选。
 * <p>
 * 与 {@link TraderQueryToolkit} 并列挂在主 agent 上：查归那边、动手归这边。
 * <p>
 * 会话号从执行工具时交进来的 ToolContext 里取（{@link ToolRunContext#sessionId}）：
 * ChatTurnRunner 把它传给 ReactLoop，循环执行工具时放进 ToolContext。
 * <p>
 * userId 建叶子时烤死，理由见 {@link TraderQueryToolkit}。
 */
@Slf4j
public class TraderActionToolkit {

    /** 三个工具共用的 trader 参数说明 */
    private static final String TRADER_PARAM = "Name of the user's trader this is meant for, as listed by trader_list. "
            + "The form highlights it; the user still picks the trader it runs on";

    private final WorkbenchRunRegistry runRegistry;
    private final long userId;

    public TraderActionToolkit(WorkbenchRunRegistry runRegistry, long userId) {
        this.runRegistry = runRegistry;
        this.userId = userId;
    }

    @Tool(name = "wake_trader")
    @Text(zh = """
            为用户打开「立即唤醒交易员」表单。重要：这不会唤醒交易员——只是弹一张卡片，
            上面有它上次/下次唤醒时间和一个由用户自己按的按钮。
            唤醒真实且昂贵（烧用户的模型额度，可能真开仓/平仓）——正因如此触发权在用户不在你。
            绝不能说交易员已被唤醒；要说表单已打开、等用户确认。
            可传 trader（名字）：卡片上先高亮那个交易员，对哪个交易员动手仍由用户在卡片上选。""",
          en = """
            Open the "wake trader now" form for the user. IMPORTANT: this does NOT wake the trader.
            It only shows a card with when it last woke, when it wakes next, and a button the user presses themselves.
            Waking is EXPENSIVE AND REAL (burns their model budget, MAY OPEN OR CLOSE POSITIONS) - that is exactly
            why the trigger belongs to the user, not to you.
            Never say the trader has been woken; say the form is open and waiting for them to confirm.
            Takes an optional trader (a name): the card highlights that trader, and the user still picks which trader it acts on.""")
    public String wakeTrader(@ToolParam(required = false, description = TRADER_PARAM) String trader,
                             ToolContext context) {
        return openForm(ToolRunContext.sessionId(context), "wake", named(MAPPER.createObjectNode(), trader), FORM.wake());
    }

    @Tool(name = "review_trader_now")
    @Text(zh = """
            为用户打开「立即整理记忆」表单（随时整理一次记忆）。重要：这不会整理记忆——只是弹一张卡片，
            上面有上次整理记忆的时间、有没有新素材和一个由用户自己按的按钮。执行一次最多调 8 次模型。
            绝不能说记忆已经整理完，更不能假装知道这次整理写了什么；要说表单已打开。
            可传 trader（名字）：卡片上先高亮那个交易员，对哪个交易员动手仍由用户在卡片上选。""",
          en = """
            Open the "Update memory now" form for the user (a memory update, run on demand). IMPORTANT: this does NOT
            update the memory. It only shows a card with the last memory update time, whether there is new material, and a button
            the user presses themselves. Running it makes up to 8 model calls.
            Never say the memory has been updated or claim to know what this update wrote; say the form is open.
            Takes an optional trader (a name): the card highlights that trader, and the user still picks which trader it acts on.""")
    public String reviewTraderNow(@ToolParam(required = false, description = TRADER_PARAM) String trader,
                                  ToolContext context) {
        return openForm(ToolRunContext.sessionId(context), "review", named(MAPPER.createObjectNode(), trader), FORM.review());
    }

    @Tool(name = "leave_note_to_trader")
    @Text(zh = """
            打开「给交易员留言」表单，把你按用户原话起草的留言预填进去。
            重要：这不会保存留言——用户要审你的草稿、设定它随几轮唤醒生效，然后自己按保存。
            留言是随后 N 轮唤醒注入后即抹掉的临时话；长期规则该写进交易员配置页的交易指令，不在这。
            绝不能说留言已保存；要说表单已打开、草稿在里面。
            可传 trader（名字）：卡片上先高亮那个交易员，留给哪个交易员仍由用户在卡片上选。""",
          en = """
            Open the "leave a note" form, pre-filled with the note you drafted from the user's own words.
            IMPORTANT: this does NOT save the note - the user reviews your draft, sets how many wake-ups it
            should last, and presses save themselves.
            A note is a passing remark carried by the next N wake-ups then erased; standing rules belong in the
            trader's trading instructions on its config page, not here.
            Never say the note has been saved; say the form is open with your draft in it.
            Takes an optional trader (a name): the card highlights that trader, and the user still picks which trader gets the note.""")
    public String leaveNoteToTrader(
            @ToolParam(description =
                    "The note drafted in the user's own words, <=500 chars, e.g. 'CPI print tonight, keep size light'")
            String note,
            @ToolParam(required = false, description =
                    "How many upcoming wake-ups should carry this note, 1-24. Omit for 1 (a one-off remark).")
            Integer rounds,
            @ToolParam(required = false, description = TRADER_PARAM) String trader,
            ToolContext context) {
        ObjectNode prefill = MAPPER.createObjectNode().put("note", note);
        if (rounds != null) {
            prefill.put("rounds", rounds);
        }
        return openForm(ToolRunContext.sessionId(context), "note", named(prefill, trader), FORM.note());
    }

    /** 点了名就放进预填，卡上先高亮那个 */
    private static ObjectNode named(ObjectNode prefill, String trader) {
        if (trader != null && !trader.isBlank()) {
            prefill.put("trader", trader.trim());
        }
        return prefill;
    }

    /**
     * 推一张待填的卡。推不出去要如实回报——断连后没有 SSE 通道，
     * 这时候答"表单已打开"就是一句用户永远兑现不了的话，而它还会落进对话历史。
     */
    private String openForm(String sessionId, String formType, ObjectNode prefill, String label) {
        boolean sent = sessionId != null && runRegistry.publishForm(sessionId, formType, prefill);
        log.info("[TraderAction] 打开{}表单 userId={} session={} sent={}", formType, userId, sessionId, sent);
        return sent ? outcome(true, FORM.opened(label)) : outcome(false, FORM.failed(label));
    }

    private static String outcome(boolean ok, String message) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("ok", ok).put("message", message));

    }
}
