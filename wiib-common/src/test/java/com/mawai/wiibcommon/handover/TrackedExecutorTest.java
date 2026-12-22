package com.mawai.wiibcommon.handover;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** 交进来加一、跑完减一，抛异常也减 */
class TrackedExecutorTest {

    @Test
    void 在跑的件数跟着增减_抛异常也减掉() throws Exception {
        TrackedExecutor executor = new TrackedExecutor("bg");
        CountDownLatch release = new CountDownLatch(1);
        // 故意抛的那个在这里接住：没人接的话 JVM 会打一行 Exception in thread，GitHub 的构建页面把它标成报错
        CompletableFuture<Throwable> thrown = new CompletableFuture<>();
        Thread.UncaughtExceptionHandler before = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((_, e) -> thrown.complete(e));
        try {
            executor.execute(() -> await(release));
            executor.execute(() -> {
                await(release);
                throw new IllegalStateException("这件活出错了");
            });

            assertThat(executor.count()).isEqualTo(2);

            release.countDown();
            assertThat(thrown.get(2, TimeUnit.SECONDS)).hasMessage("这件活出错了");
            long deadline = System.currentTimeMillis() + 2_000;
            while (executor.count() > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            assertThat(executor.count()).isZero();
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
