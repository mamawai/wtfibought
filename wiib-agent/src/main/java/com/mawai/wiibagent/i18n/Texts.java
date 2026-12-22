package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 让 {@code XxxWords} 接口能用：调哪个方法就取它头上那条 {@link Text}，按 {@link LangScope#current()} 选语言，把参数填进占位符。
 * 接口里放一个常量，用的地方静态导入它：
 * <pre>{@code
 * public interface PresetWords {
 *     PresetWords PRESET = Texts.of(PresetWords.class);
 *
 *     @Text(zh = "{{symbol}} 止损移到 {{to}}", en = "{{symbol}} stop moved to {{to}}")
 *     String movedStop(String symbol, String to);
 * }
 *
 * PRESET.movedStop("BTCUSDT", "98000")
 * }</pre>
 */
public final class Texts {

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\w+)}}");

    /** 一个方法：它的文案，和按先后排的参数名 */
    private record Line(Text text, List<String> params) {
        String fill(Object[] args) {
            return PLACEHOLDER.matcher(pick(text, LangScope.current())).replaceAll(placeholder ->
                    Matcher.quoteReplacement(args[params.indexOf(placeholder.group(1))].toString()));
        }
    }

    private Texts() {
    }

    /** 占位符和参数名对不上，在这里就抛：留着 {{xxx}} 发给模型是纯事故 */
    public static <T> T of(Class<T> words) {
        Map<Method, Line> lines = new HashMap<>();
        for (Method method : words.getDeclaredMethods()) {
            Line line = new Line(method.getAnnotation(Text.class),
                    Arrays.stream(method.getParameters()).map(Parameter::getName).toList());
            for (AgentLang lang : AgentLang.values()) {
                Set<String> placeholders = PLACEHOLDER.matcher(pick(line.text(), lang)).results()
                        .map(placeholder -> placeholder.group(1)).collect(Collectors.toSet());
                if (!placeholders.equals(Set.copyOf(line.params()))) {
                    throw new IllegalStateException(words.getSimpleName() + "." + method.getName() + " 的 " + lang.code()
                            + " 文案，占位符 " + placeholders + " 和参数 " + line.params() + " 对不上");
                }
            }
            lines.put(method, line);
        }
        return words.cast(Proxy.newProxyInstance(words.getClassLoader(), new Class<?>[]{words},
                (_, method, args) -> lines.get(method).fill(args)));
    }

    static String pick(Text text, AgentLang lang) {
        return switch (lang) {
            case ZH -> text.zh();
            case EN -> text.en();
        };
    }
}
