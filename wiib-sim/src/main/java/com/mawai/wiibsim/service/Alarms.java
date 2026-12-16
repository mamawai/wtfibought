package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.handover.Intake;
import com.mawai.wiibcommon.handover.Start;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * 闹钟：到某个精确时刻做一件事。纸面单满 24 小时、资金费结算时刻都靠它。
 * 和 {@code @Scheduled} 任务排在同一个按时刻排序的堆里（{@code scheduledTaskPool}），
 * 到点只把活交给后台执行器（一件活一个虚拟线程，交接时等它清零），调度线程上不跑活。
 * <p>
 * 闹钟只在内存里，库才是准的：开口时各来源（{@link Source}）按库全部重定一遍，过点的立刻响；关口时全部取消，
 * 关口之后再定的一律丢掉（接手的实例会按库重定）。响了做的事都要带条件、可重入：重响、没取消掉只会空转。
 * 关口排在成交流（20）前面：关的时候先停闹钟再停成交流，开的时候成交流先开、闹钟后重建
 */
@Slf4j
@Component
@Order(15)
public class Alarms implements Intake {

    /** 开口时、每小时对账时，按库把自己的闹钟全部重定一遍 */
    public interface Source {
        void rearm();
    }

    private record Entry(long atMs, ScheduledFuture<?> future) {
    }

    private final ScheduledExecutorService pool;
    private final Executor executor;
    private final ObjectProvider<Source> sources;
    private final Map<String, Entry> entries = new HashMap<>();
    /**
     * 还开着口：等待中的活看到关口了就放弃，交给接手的实例
     */
    @Getter
    private volatile boolean open;

    public Alarms(@Qualifier("scheduledTaskPool") ScheduledExecutorService pool, Executor executor,
                  ObjectProvider<Source> sources) {
        this.pool = pool;
        this.executor = executor;
        this.sources = sources;
    }

    /** 定一个闹钟：同名同时刻不动，同名不同时刻换掉旧的；过点的立刻响。关口时丢掉 */
    public synchronized void set(String name, long atMs, Runnable work) {
        if (!open) return;
        Entry old = entries.get(name);
        if (old != null) {
            if (old.atMs() == atMs) return;
            old.future().cancel(false);
        }
        long delay = Math.max(0L, atMs - System.currentTimeMillis());
        ScheduledFuture<?> future = pool.schedule(() -> ring(name, atMs, work), delay, TimeUnit.MILLISECONDS);
        entries.put(name, new Entry(atMs, future));
    }

    public synchronized void cancel(String name) {
        Entry old = entries.remove(name);
        if (old != null) old.future().cancel(false);
    }

    @Override
    public void open(Start how) {
        open = true;
        rearmAll();
    }

    /** 各来源按库重定一遍；一个来源出错不影响别的 */
    public void rearmAll() {
        sources.orderedStream().forEach(s -> {
            try {
                s.rearm();
            } catch (Exception e) {
                log.error("[Alarms] 重定闹钟失败 source={}", s.getClass().getSimpleName(), e);
            }
        });
    }

    @Override
    public synchronized void close() {
        open = false;
        entries.values().forEach(e -> e.future().cancel(false));
        entries.clear();
    }

    /** 调度线程上：摘掉自己，把活交出去 */
    private void ring(String name, long atMs, Runnable work) {
        synchronized (this) {
            Entry e = entries.get(name);
            if (e != null && e.atMs() == atMs) entries.remove(name);
            if (!open) return;
        }
        executor.execute(() -> {
            try {
                work.run();
            } catch (Exception ex) {
                log.error("[Alarms] 闹钟的活失败 name={}", name, ex);
            }
        });
    }
}
