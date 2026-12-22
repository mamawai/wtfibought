package com.mawai.wiibagent.i18n;

import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.i18n.Langs.zh;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 取文案的几条规矩：按当前语言、没定语言就抛、占位符按参数名填；真文案过一遍在 {@link WordsTest} */
class TextsTest {

    interface DemoWords {
        DemoWords DEMO = Texts.of(DemoWords.class);

        @Text(zh = "{{symbol}} 平了 {{qty}}", en = "closed {{qty}} of {{symbol}}")
        String closed(String symbol, BigDecimal qty);

        @Text(zh = "无", en = "none")
        String none();
    }

    @Test
    void 按当前语言取_占位符按参数名填() {
        assertThat(zh(() -> DemoWords.DEMO.closed("BTCUSDT", new BigDecimal("0.5")))).isEqualTo("BTCUSDT 平了 0.5");
        assertThat(en(() -> DemoWords.DEMO.closed("BTCUSDT", new BigDecimal("0.5")))).isEqualTo("closed 0.5 of BTCUSDT");
    }

    /** 委托人自己写的字、模型写的理由都会当参数填进来 */
    @Test
    void 参数里的特殊字符原样进文案() {
        assertThat(zh(() -> DemoWords.DEMO.closed("$1 \\ {{qty}}", BigDecimal.ONE))).isEqualTo("$1 \\ {{qty}} 平了 1");
    }

    @Test
    void 没定语言就取_当场抛() {
        assertThatThrownBy(DemoWords.DEMO::none).isInstanceOf(IllegalStateException.class).hasMessageContaining("没定语言");
    }

    interface BrokenWords {
        @Text(zh = "{{symbol}} 平了", en = "{{coin}} closed")
        String closed(String symbol);
    }

    @Test
    void 占位符和参数对不上_装配时就抛() {
        assertThatThrownBy(() -> Texts.of(BrokenWords.class)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("BrokenWords.closed").hasMessageContaining("en").hasMessageContaining("coin");
    }

    /** 新线程上没有语言：THREADS 建的线程、carry 包过的活才带过去 */
    @Test
    void 换线程要自己把语言带过去() {
        try (ExecutorService plain = Executors.newVirtualThreadPerTaskExecutor();
             ExecutorService carrying = Executors.newThreadPerTaskExecutor(LangScope.THREADS)) {
            LangScope.run(AgentLang.EN, () -> {
                assertThatThrownBy(CompletableFuture.supplyAsync(DemoWords.DEMO::none, plain)::join)
                        .hasRootCauseInstanceOf(IllegalStateException.class);
                assertThat(CompletableFuture.supplyAsync(DemoWords.DEMO::none, carrying).join()).isEqualTo("none");
            });
        }
    }
}
