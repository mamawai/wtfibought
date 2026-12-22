package com.mawai.wiibagent.news;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 快讯翻译的提示词。两件事别混为一谈：译文固定是英文，两门语言的写法里都写死；
 * 提示词本身用哪门语言，是 {@link NewsTranslator} 里定的。
 */
public interface NewsWords {

    NewsWords NEWS = Texts.of(NewsWords.class);

    /** 一次轻模型调用译一批。{{flashes}} 是这批快讯，一条一行 */
    @Text(zh = """
            你负责把中文金融快讯译成英文。对下面每条快讯，把标题与正文译成自然的英文。
            原文写什么译什么：不概括、不补充、不评论，数字/代码/专有名词照抄。
            某条译不出就整个字段不给，不要把中文原样填回去——调用方分得清"字段空着"与"译文"，
            却分不清"中文冒充英文"与"本来就没译"。

            只输出 JSON 数组，不要任何其他文字，格式：
            [{"id":快讯id,"title_en":"...","content_en":"..."},{"id":快讯id,"title_en":"...","content_en":"..."}]

            快讯列表：
            {{flashes}}""",
          en = """
            You translate Chinese-language financial news flashes into English.
            For every flash below, render the title and the body into natural English. Translate what is
            written: do not summarise, do not add, do not comment on it. Keep numbers, tickers and proper
            names as they are. If you cannot translate one, leave that field out entirely rather than
            echoing the Chinese back — the caller can tell an empty field apart from a translation, but it
            cannot tell Chinese-passed-off-as-English apart from a flash that was never translated.

            Output a JSON array and nothing else, in exactly this shape:
            [{"id":<flash id>,"title_en":"...","content_en":"..."},{"id":<flash id>,"title_en":"...","content_en":"..."}]

            Flashes:
            {{flashes}}""")
    String translate(String flashes);

    /**
     * {{flashes}} 里的一条一行。这里的小标签必须跟提示词同语言——英文提示词里插中文段名，
     * 产出语言就是从这种地方开始飘的
     */
    @Text(zh = "id={{id}} 标题：{{title}} 正文：{{content}}",
          en = "id={{id}} TITLE: {{title}} BODY: {{content}}")
    String flashLine(long id, String title, String content);
}
