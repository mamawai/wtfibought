package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.handover.Start;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 闹钟：同名同时刻不动、同名换时刻替换、取消；到点交给执行器；关口全部取消，关口后定的丢掉；开口按来源重定
 */
class AlarmsTest {

    private final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<Alarms.Source> sources = mock(ObjectProvider.class);
    private final List<String> rang = new CopyOnWriteArrayList<>();
    private final Alarms alarms = new Alarms(pool, Runnable::run, sources);

    {
        pool.setRemoveOnCancelPolicy(true);
        when(sources.orderedStream()).thenReturn(Stream.empty());
        alarms.open(Start.COLD);
    }

    @AfterEach
    void stop() {
        pool.shutdownNow();
    }

    /** 等条件成立，最多 2 秒 */
    private static void await(java.util.function.BooleanSupplier ok) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > deadline) throw new AssertionError("等不到");
            Thread.sleep(10);
        }
    }

    @Test
    void 到点响_过点的立刻响() throws InterruptedException {
        long now = System.currentTimeMillis();
        alarms.set("a", now + 50, () -> rang.add("a"));
        alarms.set("b", now - 1_000, () -> rang.add("b"));

        await(() -> rang.size() == 2);
        assertThat(rang).containsExactly("b", "a");
    }

    @Test
    void 同名同时刻不动_换时刻替换_取消就不响() throws InterruptedException {
        long now = System.currentTimeMillis();
        alarms.set("a", now + 60_000, () -> rang.add("old"));
        alarms.set("a", now + 60_000, () -> rang.add("same"));
        assertThat(pool.getQueue()).hasSize(1);

        alarms.set("a", now + 30, () -> rang.add("new"));
        assertThat(pool.getQueue()).hasSize(1);
        await(() -> rang.size() == 1);
        assertThat(rang).containsExactly("new");

        alarms.set("c", now + 30, () -> rang.add("c"));
        alarms.cancel("c");
        Thread.sleep(150);
        assertThat(rang).containsExactly("new");
    }

    @Test
    void 关口全部取消_关口后定的丢掉_开口按来源重定() {
        long now = System.currentTimeMillis();
        alarms.set("a", now + 60_000, () -> rang.add("a"));
        alarms.close();
        assertThat(pool.getQueue()).isEmpty();
        alarms.set("b", now + 60_000, () -> rang.add("b"));
        assertThat(pool.getQueue()).isEmpty();
        assertThat(alarms.isOpen()).isFalse();

        Alarms.Source source = mock(Alarms.Source.class);
        when(sources.orderedStream()).thenReturn(Stream.of(source));
        alarms.open(Start.HANDOVER);
        verify(source).rearm();
        assertThat(alarms.isOpen()).isTrue();
    }
}
