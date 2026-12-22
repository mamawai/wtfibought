package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * 这个测试类整个按这门语言跑：建对象、{@code @BeforeEach}、每条用例、{@code @AfterEach}。
 * <p>
 * <b>测入口的类不许加</b>（唤醒、整理记忆、对话、教练这些）：入口该自己按用户定语言，加了它，漏定也是绿的。
 * 那种类里要拿文案来对，用 {@link Langs#zh} 单独包那一句。
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ExtendWith(InLang.Scope.class)
public @interface InLang {

    AgentLang value();

    class Scope implements InvocationInterceptor {

        @Override
        public <T> T interceptTestClassConstructor(Invocation<T> invocation, ReflectiveInvocationContext<Constructor<T>> constructor,
                                                   ExtensionContext context) throws Throwable {
            return scoped(invocation, context);
        }

        @Override
        public void interceptBeforeEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
                                              ExtensionContext context) throws Throwable {
            scoped(invocation, context);
        }

        @Override
        public void interceptTestMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
                                        ExtensionContext context) throws Throwable {
            scoped(invocation, context);
        }

        @Override
        public void interceptTestTemplateMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
                                                ExtensionContext context) throws Throwable {
            scoped(invocation, context);
        }

        @Override
        public void interceptAfterEachMethod(Invocation<Void> invocation, ReflectiveInvocationContext<Method> method,
                                             ExtensionContext context) throws Throwable {
            scoped(invocation, context);
        }

        private static <T> T scoped(Invocation<T> invocation, ExtensionContext context) throws Throwable {
            return LangScope.call(context.getRequiredTestClass().getAnnotation(InLang.class).value(), invocation::proceed);
        }
    }
}
