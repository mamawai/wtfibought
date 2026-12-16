package com.mawai.wiibsim.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ConcurrentTaskScheduler;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * 定时任务调度器配置。关停一开始定时器的口就关上，任务一律跳过；
 * 底层线程池到销毁阶段 shutdownNow，没到点的 cron 直接丢，不等。
 * 闹钟（{@link com.mawai.wiibsim.service.Alarms}）也排在这同一个按时刻排序的堆里，取消的立刻移出堆
 */
@Configuration
@EnableScheduling
public class SchedulerConfig {

    @Bean(destroyMethod = "shutdownNow")
    public ScheduledExecutorService scheduledTaskPool() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(1, Thread.ofVirtual().name("scheduled-", 0).factory());
        pool.setRemoveOnCancelPolicy(true);
        return pool;
    }

    @Bean("taskScheduler")
    public TaskScheduler taskScheduler(ScheduledExecutorService scheduledTaskPool) {
        return new ConcurrentTaskScheduler(scheduledTaskPool);
    }
}
