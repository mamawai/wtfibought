package com.mawai.wiibagent.chat.gate;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 贵操作确认的文案，现在只管深度研判。 */
public interface HitlWords {

    HitlWords HITL = Texts.of(HitlWords.class);

    /** 确认卡与回执上的操作名 */
    @Text(zh = "深度研判",
          en = "deep analysis")
    String label();

    /** 卡片上给用户看的代价说明——用户要为"贵在哪"点头，笼统说一句"这很贵"等于没说 */
    @Text(zh = "深度研判需 3 次深模型调用（Bull/Bear 辩论 + Judge 裁决）",
          en = "a deep analysis costs 3 deep-model calls (Bull/Bear debate + Judge verdict)")
    String reason();

    @Text(zh = "用户已拒绝本次{{label}}，请如实告知并用现有数据作答，不要再次请求。",
          en = "The user declined this {{label}}. Say so plainly, answer from the data you already have, and do not ask again.")
    String rejectedReply(String label);

    @Text(zh = "{{label}}是昂贵操作（{{reason}}），已向用户请求确认。请告知用户等待确认卡片，确认后你会被再次调用。",
          en = """
            A {{label}} is an expensive operation ({{reason}}), so the user has been asked to confirm. Tell them to wait for the \
            confirmation card; you will be called again once they approve.""")
    String pendingMessage(String label, String reason);

    @Text(zh = "未执行：本轮存在待确认的贵操作。",
          en = "Not executed: an expensive operation is awaiting confirmation this turn.")
    String notExecuted();

    /** 一批里两个以上贵操作：授权只对一件事，整批都不跑，同批别的调用也回这句 */
    @Text(zh = "未执行：一次回复里只能请求一个{{label}}，请逐个调用。",
          en = "Not executed: only one {{label}} may be requested per reply; request them one at a time.")
    String oneAtATime(String label);

    /** 前端按它认出"这句不是用户打的字"，回放时还原成过程轨行；改了前端要一起改 */
    @Text(zh = "已确认，请继续执行深度研判",
          en = "Approved, go ahead with the deep analysis")
    String resumeMessage();
}
