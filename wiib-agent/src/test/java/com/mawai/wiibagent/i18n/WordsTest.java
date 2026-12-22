package com.mawai.wiibagent.i18n;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 主代码里的全部文案过一遍：{@code XxxWords} 接口里的，和工具方法头上的说明。直接扫编译出来的类，不另抄清单。
 * 少写一门语言编译就不过，这里不查。
 */
class WordsTest {

    private static final List<Class<?>> MAIN_CLASSES = mainClasses();

    /** 占位符和参数对不上，要等第一次用到那个接口才抛；这里提前把每个接口都装一遍 */
    @Test
    void 每个文案接口的占位符都对得上参数() {
        List<Class<?>> words = MAIN_CLASSES.stream().filter(c -> c.isInterface() && c.getSimpleName().endsWith("Words")).toList();
        assertThat(words).as("一个文案接口都没扫到").isNotEmpty();
        for (Class<?> type : words) {
            assertThatCode(() -> Texts.of(type)).as(type.getSimpleName()).doesNotThrowAnyException();
        }
    }

    /** 没写说明的工具一建就抛，整轮都起不来。探测端点用的空工具自己带着英文说明，不走这一套 */
    @Test
    void 每只工具都写了说明() {
        List<Method> tools = methods().stream().filter(m -> m.isAnnotationPresent(Tool.class))
                .filter(m -> !"noop".equals(m.getAnnotation(Tool.class).name())).toList();
        assertThat(tools).as("一只工具都没扫到").isNotEmpty();
        assertThat(tools).allMatch(m -> m.isAnnotationPresent(Text.class));
    }

    /** 英文用户的提示词里混进一段中文，模型多半跟着用中文回答 */
    @Test
    void 英文文案里没有中文() {
        for (Method method : methods()) {
            Text text = method.getAnnotation(Text.class);
            if (text != null) {
                PromptI18nAssertions.assertNoCjk(method.getDeclaringClass().getSimpleName() + "." + method.getName(), text.en());
            }
        }
    }

    private static List<Method> methods() {
        return MAIN_CLASSES.stream().flatMap(c -> Arrays.stream(c.getDeclaredMethods())).toList();
    }

    private static List<Class<?>> mainClasses() {
        String root = Texts.class.getProtectionDomain().getCodeSource().getLocation().toString();
        try {
            List<Class<?>> classes = new ArrayList<>();
            for (Resource file : new PathMatchingResourcePatternResolver().getResources(root + "com/mawai/wiibagent/**/*.class")) {
                String path = file.getURL().toString().substring(root.length());
                classes.add(Class.forName(path.substring(0, path.length() - ".class".length()).replace('/', '.'),
                        false, WordsTest.class.getClassLoader()));
            }
            return classes;
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
