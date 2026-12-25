package com.mawai.wiibcommon.market;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Comparator;

/**
 * depth20@100ms WS 快照缓存（合约、现货各一份），sim 按它算成交价。
 * 另有一份 feed 按几个价格单位归并好的合约盘口（每半秒一份），agent 的 orderbook_depth 读它；
 * 这份盘口 feed 每分钟另存一帧，留一个多小时，orderbook_depth 拿 15 分钟前、60 分钟前的跟现在的并排给。
 *
 * <p>存储后端为 Redis：feed 进程写、sim 和 agent 进程读，
 * 天然跨进程——各跑各的实例、共享同一 Redis，无需额外消费者。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DepthStreamCache {

    private static final String KEY_PREFIX = "market:depth:";
    /** 现货单独一份：币名跟合约撞（都叫 BTCUSDT） */
    private static final String SPOT_KEY_PREFIX = "market:spot-depth:";
    /** 归并好的合约盘口 */
    private static final String LADDERS_KEY_PREFIX = "market:depth-ladders:";
    /** 归并好的合约盘口每分钟一帧的存档：zset，score 是那一帧的时刻，member 是「atMs|JSON」 */
    private static final String LADDERS_HISTORY_KEY_PREFIX = "market:depth-ladders-history:";
    // Redis 兜底 TTL（防 symbol 下线后键残留）；真正的新鲜度判定在读侧按收到时刻 + maxAgeMs
    private static final Duration REDIS_TTL = Duration.ofMinutes(5);
    /** 存档留多久：最远要读 60 分钟前的那帧，多留几分钟 */
    private static final Duration LADDERS_HISTORY_KEEP = Duration.ofMinutes(65);

    private final StringRedisTemplate redisTemplate;

    /** 合约 WS depth 回调，存「receivedAt|原始JSON」：receivedAt 是 feed 收到这一帧的时刻，交易所事件时间 E 在 JSON 里 */
    public void onDepthUpdate(String symbol, String rawJson, long receivedAtMs) {
        write(KEY_PREFIX, symbol, rawJson, receivedAtMs);
    }

    /** 现货 WS depth 回调，存「receivedAt|原始JSON」：现货这条推送不带事件时间 */
    public void onSpotDepthUpdate(String symbol, String rawJson, long receivedAtMs) {
        write(SPOT_KEY_PREFIX, symbol, rawJson, receivedAtMs);
    }

    /** feed 归并好的合约盘口，存「atMs|JSON」：atMs 是这个币最近一帧 depth20 收到的时刻 */
    public void onLaddersUpdate(String symbol, String json, long atMs) {
        write(LADDERS_KEY_PREFIX, symbol, json, atMs);
    }

    /**
     * 归并好的合约盘口，带它最近一帧收到的时刻；这个币超过 maxAgeMs 没来新帧（feed 的深度流断着，或这个币停推了）或没有，返回 null
     */
    public Snapshot getFreshLadders(String symbol, long maxAgeMs) {
        Snapshot s = read(LADDERS_KEY_PREFIX, symbol);
        if (s == null || System.currentTimeMillis() - s.atMs() > maxAgeMs) return null;
        return s;
    }

    /**
     * 归并好的合约盘口存一帧进存档，过了保留时长的旧帧顺手裁掉；atMs 是这个币最近一帧 depth20 收到的时刻。
     * 写失败只记日志：这一帧缺着，别的币照存
     */
    public void archiveLadders(String symbol, String json, long atMs) {
        String key = LADDERS_HISTORY_KEY_PREFIX + symbol;
        try {
            redisTemplate.opsForZSet().add(key, atMs + "|" + json, atMs);
            redisTemplate.opsForZSet().removeRangeByScore(key, Double.NEGATIVE_INFINITY, atMs - LADDERS_HISTORY_KEEP.toMillis());
            redisTemplate.expire(key, LADDERS_HISTORY_KEEP);
        } catch (Exception e) {
            log.warn("[DepthStream] 存档写 Redis 失败 key={}: {}", key, e.toString());
        }
    }

    /** 存档里离 targetMs 最近的那一帧，带它自己的时刻；前后 toleranceMs 以内一帧都没存、或 Redis 出错，返回 null */
    public Snapshot getArchivedLadders(String symbol, long targetMs, long toleranceMs) {
        try {
            return redisTemplate.opsForZSet()
                    .rangeByScore(LADDERS_HISTORY_KEY_PREFIX + symbol, targetMs - toleranceMs, targetMs + toleranceMs)
                    .stream().map(DepthStreamCache::parse)
                    .min(Comparator.comparingLong(s -> Math.abs(s.atMs() - targetMs)))
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    /** 写失败降级，不拖垮 WS 线程 */
    private void write(String prefix, String symbol, String rawJson, long atMs) {
        try {
            redisTemplate.opsForValue().set(prefix + symbol, atMs + "|" + rawJson, REDIS_TTL);
        } catch (Exception e) {
            log.warn("[DepthStream] 写 Redis 失败 key={}{}: {}", prefix, symbol, e.toString());
        }
    }

    /** 一份快照：feed 收到它的时刻 + 原始 JSON */
    public record Snapshot(long atMs, String json) {}

    /** 合约快照，不判新鲜；Redis 异常/脏数据/无数据返回 null */
    public Snapshot snapshot(String symbol) {
        return read(KEY_PREFIX, symbol);
    }

    /** 现货快照，不判新鲜；Redis 异常/脏数据/无数据返回 null */
    public Snapshot spotSnapshot(String symbol) {
        return read(SPOT_KEY_PREFIX, symbol);
    }

    private Snapshot read(String prefix, String symbol) {
        try {
            String value = redisTemplate.opsForValue().get(prefix + symbol);
            return value == null ? null : parse(value);
        } catch (Exception e) {
            return null;
        }
    }

    /** 「atMs|JSON」拆回一份快照 */
    private static Snapshot parse(String value) {
        int sep = value.indexOf('|');
        return new Snapshot(Long.parseLong(value.substring(0, sep)), value.substring(sep + 1));
    }
}
