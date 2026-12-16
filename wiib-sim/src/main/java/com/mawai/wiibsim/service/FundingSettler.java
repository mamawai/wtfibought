package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.entity.FuturesFundingHolding;
import com.mawai.wiibcommon.entity.FuturesFundingPeriod;
import com.mawai.wiibcommon.entity.FuturesPaperOrder;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.BinanceRestClient.FundingRecord;
import com.mawai.wiibsim.mapper.FuturesFundingHoldingMapper;
import com.mawai.wiibsim.mapper.FuturesFundingPeriodMapper;
import com.mawai.wiibsim.mapper.FuturesPaperOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

import static com.mawai.wiibsim.service.PriceTick.toEpochMs;

/**
 * 资金费：按期结算，真单和纸面单一起。
 * <ul>
 * <li>对表（每分钟，{@link #reconcile}）：feed 写的每个币的下次结算时刻记成一期（库里），定这一期的闹钟；
 * 币安改了结算间隔的作废。</li>
 * <li>到点（闹钟，{@link #onTime}）：等结算之前的成交处理完，快照那一刻谁拿着、拿多少（真单仓位、已成交的纸面单），存库；
 * 过点超过 1 分钟才处理的（停机）这一期不收。</li>
 * <li>收：等币安公布这一期的结算记录，按记录里的费率和结算时标记价、快照里的数量收；真单走仓位的扣法，纸面单只记数。
 * 每条快照先认领再收，收过的不重收。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FundingSettler implements Alarms.Source {

    /** 过点这么久以上才处理就算停机，这一期不收；结算记录的时刻离结算时刻这么近以内算同一期 */
    static final long DOWNTIME_MS = 60_000L;
    static final long MATCH_MS = 60_000L;
    /** 结算后多久第一次去取记录 */
    static final long FIRST_FETCH_DELAY_MS = 5_000L;
    /** 取记录之间隔开，同一时刻很多币一起到点也不一窝蜂打币安 */
    private static final long REQUEST_GAP_MS = 300L;
    /** 记录还没出来的退避，之后一律一分钟 */
    private static final long[] BACKOFF_MS = {5_000L, 10_000L, 20_000L, 30_000L};
    private static final long MAX_BACKOFF_MS = 60_000L;
    /** 仓位锁没拿到等这么久再收 */
    private static final long LOCK_RETRY_MS = 5_000L;
    /** 旧版本记"上次看到的下次结算时刻"的键，上线后接过来就删 */
    static final String OLD_SEEN_PREFIX = "futures:funding:next:";

    private final FuturesFundingPeriodMapper periodMapper;
    private final FuturesFundingHoldingMapper holdingMapper;
    private final FuturesPositionMapper positionMapper;
    private final FuturesPaperOrderMapper paperMapper;
    private final FuturesSettlementService settlementService;
    private final CacheService cacheService;
    private final TraderSymbolService traderSymbolService;
    private final Alarms alarms;
    private final TradeWatermark watermark;
    private final BinanceRestClient restClient;
    private final StringRedisTemplate redis;
    private final TransactionTemplate tx;

    private final ReentrantLock fetching = new ReentrantLock();
    private volatile boolean migrated;

    /** 墙钟注入点 */
    LongSupplier nowMs = System::currentTimeMillis;

    // ==================== 对表 ====================

    /**
     * 每分钟：feed 写的下次结算时刻记成一期、定闹钟（同一期同一时刻不动）。这个币别的还没到点的期：
     * 时刻在下次结算之后的、或者在它之前却离现在还超过 1 分钟的，是币安改了间隔，作废
     */
    public void reconcile() {
        if (!alarms.isOpen()) return;
        if (!migrated) {
            migrateOldSeen();
            migrated = true;
        }
        long now = nowMs.getAsLong();
        for (String symbol : traderSymbolService.allFuturesSymbols()) {
            try {
                CacheService.FundingRate f = cacheService.getFundingRate(symbol);
                if (f == null || f.nextTime() <= 0) continue;
                long next = f.nextTime();
                periodMapper.upsertScheduled(symbol, next);
                for (FuturesFundingPeriod p : scheduled(symbol)) {
                    long t = p.getFundingTime();
                    if (t == next || (t < next && t - now <= MATCH_MS)) {
                        arm(p);
                    } else if (periodMapper.casStatus(p.getId(), FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.CANCELLED) > 0) {
                        alarms.cancel(alarmName(p));
                        log.info("[Funding] 结算间隔变了，作废 {} {}（下次结算 {}）", symbol, t, next);
                    }
                }
            } catch (Exception e) {
                log.warn("[Funding] 对表失败 symbol={}: {}", symbol, e.toString());
            }
        }
    }

    /**
     * 接旧版本的账：旧代码记着"上次看到的下次结算时刻"，它比 feed 现在给的早，说明那一期旧代码还没收，记成一期按到点规则处理。
     * 然后删掉这些键：回滚到旧版本时它们不在，旧代码只会重新记，不会把新版本收过的再收一遍
     */
    private void migrateOldSeen() {
        for (String symbol : traderSymbolService.allFuturesSymbols()) {
            String key = OLD_SEEN_PREFIX + symbol;
            try {
                String v = redis.opsForValue().get(key);
                if (v == null) continue;
                long seen = Long.parseLong(v);
                CacheService.FundingRate f = cacheService.getFundingRate(symbol);
                if (f != null && seen < f.nextTime()) {
                    periodMapper.upsertScheduled(symbol, seen);
                    log.info("[Funding] 接旧版本没收完的一期 {} {}", symbol, seen);
                }
                redis.delete(key);
            } catch (Exception e) {
                log.warn("[Funding] 接旧版本的结算时刻失败 symbol={}: {}", symbol, e.toString());
            }
        }
    }

    /** 开口、每小时：按库把没收完的期重定闹钟；已快照在等费率的立刻接着收 */
    @Override
    public void rearm() {
        List<FuturesFundingPeriod> open = periodMapper.selectList(new LambdaQueryWrapper<FuturesFundingPeriod>()
                .in(FuturesFundingPeriod::getStatus, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SNAPSHOT));
        open.forEach(this::arm);
    }

    private void arm(FuturesFundingPeriod p) {
        long id = p.getId();
        long at = FuturesFundingPeriod.SNAPSHOT.equals(p.getStatus()) ? nowMs.getAsLong() : p.getFundingTime();
        alarms.set(alarmName(p), at, () -> onTime(id));
    }

    private List<FuturesFundingPeriod> scheduled(String symbol) {
        return periodMapper.selectList(new LambdaQueryWrapper<FuturesFundingPeriod>()
                .eq(FuturesFundingPeriod::getSymbol, symbol)
                .eq(FuturesFundingPeriod::getStatus, FuturesFundingPeriod.SCHEDULED));
    }

    static String alarmName(FuturesFundingPeriod p) {
        return "funding:" + p.getSymbol() + ":" + p.getFundingTime();
    }

    // ==================== 到点、快照、收 ====================

    void onTime(long id) {
        FuturesFundingPeriod p = periodMapper.selectById(id);
        if (p == null) return;
        long now = nowMs.getAsLong();
        long t = p.getFundingTime();
        if (FuturesFundingPeriod.SCHEDULED.equals(p.getStatus())) {
            if (now < t) {
                arm(p);
                return;
            }
            if (now - t > DOWNTIME_MS) {
                if (periodMapper.casStatus(id, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SKIPPED_DOWNTIME) > 0) {
                    log.warn("[Funding] 过点 {}ms 才处理（停机），这一期不收 {} {}", now - t, p.getSymbol(), t);
                }
                return;
            }
            // 先等结算之前的成交处理完
            if (!watermark.awaitCaughtUp(p.getSymbol(), t, alarms::isOpen)) return;
            if (snapshot(p)) {
                alarms.set(alarmName(p), Math.max(now, t + FIRST_FETCH_DELAY_MS), () -> onTime(id));
            }
            return;
        }
        if (FuturesFundingPeriod.SNAPSHOT.equals(p.getStatus())) charge(p);
    }

    /**
     * 快照结算那一刻谁拿着：真单 = 这个币还开着、开仓早于结算时刻的仓位（此刻数量）；
     * 纸面单 = 成交早于结算时刻、到期晚于结算时刻、那时还没结束的。和期改成"已快照"在同一个事务里，别的路径抢先了就什么都不做。
     * 没人拿着直接记收完。返回要不要接着去收
     */
    private boolean snapshot(FuturesFundingPeriod p) {
        long t = p.getFundingTime();
        Boolean held = tx.execute(_ -> {
            if (periodMapper.casStatus(p.getId(), FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SNAPSHOT) == 0) {
                return false;
            }
            List<FuturesFundingHolding> rows = new ArrayList<>();
            for (FuturesPosition pos : positionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                    .eq(FuturesPosition::getSymbol, p.getSymbol())
                    .eq(FuturesPosition::getStatus, "OPEN"))) {
                if (toEpochMs(pos.getCreatedAt()) >= t) continue;
                rows.add(holding(p, FuturesFundingHolding.POSITION, pos.getId(), pos.getUserId(), pos.getSide(), pos.getQuantity()));
            }
            for (FuturesPaperOrder o : paperMapper.selectList(new LambdaQueryWrapper<FuturesPaperOrder>()
                    .eq(FuturesPaperOrder::getSymbol, p.getSymbol())
                    .lt(FuturesPaperOrder::getFilledAtMs, t)
                    .gt(FuturesPaperOrder::getExpireAtMs, t)
                    .and(w -> w.eq(FuturesPaperOrder::getStatus, FuturesPaperOrder.OPEN)
                            .or(c -> c.eq(FuturesPaperOrder::getStatus, FuturesPaperOrder.CLOSED)
                                    .gt(FuturesPaperOrder::getClosedAtMs, t))))) {
                rows.add(holding(p, FuturesFundingHolding.PAPER, o.getId(), null, o.getSide(), o.getQuantity()));
            }
            rows.forEach(holdingMapper::insert);
            if (rows.isEmpty()) {
                periodMapper.casStatus(p.getId(), FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.CHARGED);
            }
            return !rows.isEmpty();
        });
        if (Boolean.TRUE.equals(held)) log.info("[Funding] 快照 {} {}", p.getSymbol(), t);
        return Boolean.TRUE.equals(held);
    }

    private static FuturesFundingHolding holding(FuturesFundingPeriod p, String type, Long holderId, Long userId,
                                                 String side, BigDecimal qty) {
        FuturesFundingHolding h = new FuturesFundingHolding();
        h.setPeriodId(p.getId());
        h.setHolderType(type);
        h.setHolderId(holderId);
        h.setUserId(userId);
        h.setSide(side);
        h.setQuantity(qty);
        h.setStatus(FuturesFundingHolding.PENDING);
        return h;
    }

    /**
     * 按快照收：费率和结算时标记价取这一期的币安结算记录（存进期里，下次不用再取）。
     * 记录没出来按退避再来；已经有更晚的记录却没有这一期，这一期记"没有记录"、不收。
     * 每条快照单独收，没收成的（仓位锁没拿到、出错）几秒后再来
     */
    private void charge(FuturesFundingPeriod p) {
        long id = p.getId();
        long t = p.getFundingTime();
        FundingRecord rec;
        if (p.getRate() != null && p.getMarkPrice() != null) {
            rec = new FundingRecord(t, p.getRate(), p.getMarkPrice());
        } else {
            if (restClient.blocked()) {
                retry(p, MAX_BACKOFF_MS);
                return;
            }
            List<FundingRecord> records = fetch(p.getSymbol(), t);
            if (!alarms.isOpen()) return;
            if (records == null) {
                retry(p, backoff(p));
                return;
            }
            rec = records.stream().filter(r -> Math.abs(r.fundingTime() - t) < MATCH_MS).findFirst().orElse(null);
            if (rec == null) {
                if (records.stream().anyMatch(r -> r.fundingTime() >= t + MATCH_MS)) {
                    if (periodMapper.casStatus(id, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.NO_RECORD) > 0) {
                        log.warn("[Funding] 币安没有这一期的结算记录，不收 {} {}", p.getSymbol(), t);
                    }
                    return;
                }
                retry(p, backoff(p));
                return;
            }
            periodMapper.setRecord(id, rec.rate(), rec.markPrice());
        }
        boolean done = true;
        for (FuturesFundingHolding h : holdingMapper.selectList(new LambdaQueryWrapper<FuturesFundingHolding>()
                .eq(FuturesFundingHolding::getPeriodId, id)
                .eq(FuturesFundingHolding::getStatus, FuturesFundingHolding.PENDING))) {
            try {
                if (FuturesFundingHolding.POSITION.equals(h.getHolderType())) {
                    done &= settlementService.chargeHolding(h, rec.rate(), rec.markPrice());
                } else {
                    chargePaper(h, rec);
                }
            } catch (Exception e) {
                log.error("[Funding] 收资金费失败 holding={} {} {}", h.getId(), p.getSymbol(), t, e);
                done = false;
            }
        }
        if (!done) {
            alarms.set(alarmName(p), nowMs.getAsLong() + LOCK_RETRY_MS, () -> onTime(id));
            return;
        }
        if (periodMapper.casStatus(id, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.CHARGED) > 0) {
            log.info("[Funding] 收完 {} {} 费率={} 标记价={}", p.getSymbol(), t, rec.rate(), rec.markPrice());
        }
    }

    /** 纸面单：只记数，8 位小数，费率为正多付空收 */
    private void chargePaper(FuturesFundingHolding h, FundingRecord rec) {
        tx.executeWithoutResult(_ -> {
            if (holdingMapper.casCharged(h.getId()) == 0) return;
            BigDecimal amount = rec.markPrice().multiply(h.getQuantity()).multiply(rec.rate()).setScale(8, RoundingMode.HALF_UP);
            if (!"LONG".equals(h.getSide())) amount = amount.negate();
            paperMapper.addFunding(h.getHolderId(), amount);
            holdingMapper.setAmount(h.getId(), amount);
        });
    }

    /** 取这一期前后的结算记录。同一时刻只有一个在取、取完隔一会儿；关口了就不取（返回 null 也不会再定闹钟） */
    private List<FundingRecord> fetch(String symbol, long t) {
        try {
            while (!fetching.tryLock(100, TimeUnit.MILLISECONDS)) {
                if (!alarms.isOpen()) return null;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            List<FundingRecord> records = restClient.fundingRecords(symbol, t - MATCH_MS, nowMs.getAsLong());
            Thread.sleep(REQUEST_GAP_MS);
            return records;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            fetching.unlock();
        }
    }

    private void retry(FuturesFundingPeriod p, long delayMs) {
        periodMapper.incAttempts(p.getId());
        long id = p.getId();
        alarms.set(alarmName(p), nowMs.getAsLong() + delayMs, () -> onTime(id));
    }

    private static long backoff(FuturesFundingPeriod p) {
        int n = p.getAttempts() == null ? 0 : p.getAttempts();
        return n < BACKOFF_MS.length ? BACKOFF_MS[n] : MAX_BACKOFF_MS;
    }
}
