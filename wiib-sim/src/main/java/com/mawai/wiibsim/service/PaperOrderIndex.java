package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.entity.FuturesPaperOrder;
import com.mawai.wiibsim.util.AfterCommit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 纸面单的价格索引：Redis 有序集合，每个币分开，成员是纸面单 id。
 * 限价按方向两个 key（分数 = 挂单价）；止损、止盈按方向各一个 key（分数 = 触发价）。
 * <p>
 * 和真单的限价索引一个规矩，库是事实：挂在事务提交后；捞只查不摘；改库落定之后再摘。
 * 掉出索引的由开口、每小时的重定（{@link PaperOrderService#rearm}）补回来
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PaperOrderIndex {

    private final CacheService cacheService;

    /** 挂着的限价 */
    public void addLimit(FuturesPaperOrder o) {
        String key = limitKey(o.getSymbol(), o.isLong());
        String id = o.getId().toString();
        double score = o.getLimitPrice().doubleValue();
        AfterCommit.run(() -> bestEffort(id, () -> cacheService.zAdd(key, id, score)));
    }

    /** 拿着的止损、止盈 */
    public void addStops(FuturesPaperOrder o) {
        String slKey = stopKey(o.getSymbol(), o.isLong());
        String tpKey = targetKey(o.getSymbol(), o.isLong());
        String id = o.getId().toString();
        double sl = o.getStopPrice().doubleValue();
        double tp = o.getTargetPrice().doubleValue();
        AfterCommit.run(() -> bestEffort(id, () -> {
            cacheService.zAdd(slKey, id, sl);
            cacheService.zAdd(tpKey, id, tp);
        }));
    }

    /** 挂索引出错只记一笔：库里已经落定，掉的由重定补回 */
    private static void bestEffort(String id, Runnable add) {
        try {
            add.run();
        } catch (Exception e) {
            log.warn("[Paper] 挂索引失败，等重定补回 id={} msg={}", id, e.toString());
        }
    }

    public void removeLimit(FuturesPaperOrder o) {
        cacheService.zRemove(limitKey(o.getSymbol(), o.isLong()), o.getId().toString());
    }

    public void removeStops(FuturesPaperOrder o) {
        String id = o.getId().toString();
        cacheService.zRemove(stopKey(o.getSymbol(), o.isLong()), id);
        cacheService.zRemove(targetKey(o.getSymbol(), o.isLong()), id);
    }

    public void removeAll(FuturesPaperOrder o) {
        removeLimit(o);
        removeStops(o);
    }

    /**
     * 这段行情可能碰到的纸面单 id：限价要严格穿过（买单挂单价高于最低价、卖单低于最高价），
     * 止损止盈摸到就算。只是候选，碰没碰、哪一格碰的由调用方对着库里的行再判
     */
    public Set<Long> candidates(String symbol, List<PriceTick> ticks) {
        BigDecimal[] range = PriceTick.lowHigh(ticks);
        double low = range[0].doubleValue();
        double high = range[1].doubleValue();
        Set<Long> ids = new LinkedHashSet<>();
        collect(limitKey(symbol, true), Math.nextUp(low), Double.MAX_VALUE, ids);
        collect(limitKey(symbol, false), 0, Math.nextDown(high), ids);
        // 多头止损、空头止盈在下面：价摸到或低于就算；空头止损、多头止盈在上面
        collect(stopKey(symbol, true), low, Double.MAX_VALUE, ids);
        collect(targetKey(symbol, false), low, Double.MAX_VALUE, ids);
        collect(stopKey(symbol, false), 0, high, ids);
        collect(targetKey(symbol, true), 0, high, ids);
        return ids;
    }

    private void collect(String key, double min, double max, Set<Long> ids) {
        Set<ZSetOperations.TypedTuple<String>> found = cacheService.zRangeByScoreWithScores(key, min, max);
        if (found == null) return;
        for (var t : found) ids.add(Long.parseLong(t.getValue()));
    }

    private static String limitKey(String symbol, boolean isLong) {
        return (isLong ? "paper:limit:long:" : "paper:limit:short:") + symbol;
    }

    private static String stopKey(String symbol, boolean isLong) {
        return (isLong ? "paper:sl:long:" : "paper:sl:short:") + symbol;
    }

    private static String targetKey(String symbol, boolean isLong) {
        return (isLong ? "paper:tp:long:" : "paper:tp:short:") + symbol;
    }
}
