package com.mawai.wiibsim.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * 每个合约币的成交流处理到哪一刻了：纸面单满 24 小时、资金费到点快照，都要先等"那一刻之前发生的成交都处理完"再动手。
 * 只由读成交 Stream 的那条路更新（{@link TradeStreamConsumer}），补漏和巡检不动它；只增不减
 */
@Slf4j
@Component
public class TradeWatermark {

    private static final long MAX_WAIT_MS = 10_000L;
    private static final long POLL_MS = 50L;

    /** 处理完的那批里最晚一格的时刻 */
    private final Map<String, Long> processed = new ConcurrentHashMap<>();
    /** 一次读之前的时刻，那次读这个币没读到东西、它也不在处理中：那一刻之前到的都处理完了 */
    private final Map<String, Long> drained = new ConcurrentHashMap<>();
    /** 有成交 Stream 的币；没有的（交易员的币）只靠巡检，不用等 */
    private final Set<String> streamed = ConcurrentHashMap.newKeySet();

    void streams(Collection<String> symbols) {
        streamed.clear();
        streamed.addAll(symbols);
    }

    void processed(String symbol, long at) {
        processed.merge(symbol, at, Math::max);
    }

    void drained(String symbol, long at) {
        drained.merge(symbol, at, Math::max);
    }

    /** 这个币在 t 之前到的成交都处理完了 */
    public boolean caughtUp(String symbol, long t) {
        if (!streamed.contains(symbol)) return true;
        return processed.getOrDefault(symbol, 0L) >= t || drained.getOrDefault(symbol, 0L) >= t;
    }

    /**
     * 等这个币 t 之前到的成交处理完，最多等 10 秒，等不到也照常往下。
     * 等的时候 open 变成 false（关口了）就放弃，返回 false
     */
    public boolean awaitCaughtUp(String symbol, long t, BooleanSupplier open) {
        long deadline = System.currentTimeMillis() + MAX_WAIT_MS;
        while (!caughtUp(symbol, t)) {
            if (!open.getAsBoolean()) return false;
            if (System.currentTimeMillis() >= deadline) {
                log.warn("[TradeWatermark] 等成交流追上 {} 超时，照常往下 symbol={}", t, symbol);
                return true;
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return open.getAsBoolean();
    }
}
