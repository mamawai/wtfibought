package com.mawai.wiibagent.i18n;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 一条文案的两门语言，写在两种地方：
 * <ul>
 *   <li>{@code XxxWords} 接口的方法上，调那个方法就拿到这条，见 {@link Texts}；</li>
 *   <li>{@code @Tool} 方法上，当这个工具的说明，见 {@link LocalizedToolCallbacks}。</li>
 * </ul>
 * 占位符写 {@code {{name}}}，和方法的参数按名字一一对应。
 * <p>
 * <b>它与界面文案的分界</b>：这里装的是<b>喂给模型</b>的东西——系统提示词、工具说明，以及
 * AI 自己产出后落库、跟着 trader 委托人语言走的那些话（决策 error/reasoning、paused_reason）。
 * 给用户看的报错与提示走 {@code MessageCatalog}。
 * <p>
 * 文本块里行末的 {@code \} 是接着下一行、不换行；英文在它前面要留一个空格，不然两个词会粘在一起。
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Text {

    String zh();

    String en();
}
