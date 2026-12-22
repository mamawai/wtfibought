package com.mawai.wiibagent.chat.tools;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 对 trader 动手的三个工具的回执：只弹表单，执行权在用户手指上。 */
public interface FormWords {

    FormWords FORM = Texts.of(FormWords.class);

    @Text(zh = "手动唤醒",
          en = "wake-up")
    String wake();

    @Text(zh = "立即整理记忆",
          en = "update-memory-now")
    String review();

    @Text(zh = "留言",
          en = "note")
    String note();

    @Text(zh = "{{label}}表单已在对话里打开，等用户填好按下按钮才会执行",
          en = "The {{label}} form is now open in the conversation; nothing runs until the user fills it in and presses the button")
    String opened(String label);

    @Text(zh = "{{label}}表单没能打开（这一轮没有可推送的通道）。请让用户点对话面板顶部的 trader 图标自己打开",
          en = """
            The {{label}} form could not be opened (there is no channel to push it on this turn). Ask the user to open it \
            themselves via the trader icon at the top of the chat panel""")
    String failed(String label);
}
