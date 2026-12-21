package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.wakeup.TraderPeer;
import com.mawai.wiibagent.trader.wakeup.WakeIntervals;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.handover.Carried;
import com.mawai.wiibcommon.handover.InFlight;
import com.mawai.wiibcommon.handover.Intake;
import com.mawai.wiibcommon.handover.Start;
import com.mawai.wiibquant.market.domain.KlineClosedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 整理记忆的调度：5m K 线收盘当时钟，日线边界（新加坡时间 08:00）那一根给每个交易员起一次到点的整理记忆。
 * 整理的是开着记忆开关、运行中或已爆仓的交易员，不看唤醒时段；暂停的、关着记忆开关的不整理，到点只看毛病过期，素材留到恢复以后。
 * <p>
 * 整理记忆位：每个交易员一个，08:00 的整理记忆和立即整理记忆共用，一次只跑一篇。它和唤醒位是两回事，整理记忆不挡唤醒。
 * 08:00 的整理记忆抢不到就等占着的那一篇跑完；立即整理记忆抢不到当场回绝。
 * 重置和删除要同时拿到唤醒位和这里的整理记忆位。
 * <p>
 * 进活的口是"起新整理记忆"：关着时 {@link #tryOccupy} 一律抢不到（立即整理记忆也从这里占位），
 * 到点的整理记忆等到位子也不跑。占着的整理记忆位是一份手上的活（reviews）。
 * 交接时带走的是"review-slots"：旧实例让位时占着的整理记忆位、处理到哪根、排着队还没轮到的到点整理记忆。
 * 新实例接手时替旧实例把这些位占上，旧实例放掉一个就通知新实例，新实例跟着放；排着队的那几篇由新实例接着排
 */
@Slf4j
@Component
@Order(50)
@RequiredArgsConstructor
public class ReviewScheduler implements Intake, InFlight, Carried {

    /** 收盘超过这么久（一根 5m）的 K 线事件算旧事件，不扫 */
    static final long STALE_EVENT_MS = 300_000L;
    /** 哪些状态的交易员要整理记忆：运行中的和已爆仓的，暂停的不在内 */
    private static final List<String> REVIEWED_STATUSES = List.of(AiTrader.STATUS_RUNNING, AiTrader.STATUS_LIQUIDATED);

    private final AiTraderMapper traderMapper;
    private final ReviewRunner reviewRunner;
    private final TraderPeer peer;

    /** 整理记忆位，每个交易员一把 */
    private final Map<Long, Semaphore> slots = new ConcurrentHashMap<>();
    /** 最近处理过的 5m 边界：每个币的收盘各发一次事件，一根只处理一次 */
    private final AtomicLong lastBoundary = new AtomicLong(-1);
    /** 起新整理记忆的口 */
    private volatile boolean open;
    /** 旧实例：关口时占着的整理记忆位，放掉时通知对端 */
    private final Set<Long> heldAtClose = ConcurrentHashMap.newKeySet();
    /** 新实例：替旧实例占着的整理记忆位 */
    private final Set<Long> heldForOld = ConcurrentHashMap.newKeySet();
    /**
     * 排着队等整理记忆位的到点整理记忆：交易员 → 这一篇的边界。轮到时口开着就摘掉、开跑；口关着就不跑、留在这里，
     * 开口时（恢复在任，或者带给了接手的实例）重新排。开关口和"轮到时看口"都锁它
     */
    private final Map<Long, Long> queuedUnified = new ConcurrentHashMap<>();

    /** 墙钟注入点 */
    LongSupplier nowMs = System::currentTimeMillis;

    /** 开口：不再替对端记占着的位；口关着时没跑成的到点整理记忆重新排上 */
    @Override
    public void open(Start how) {
        synchronized (queuedUnified) {
            open = true;
        }
        heldAtClose.clear();
        Map.copyOf(queuedUnified).forEach((id, boundary) ->
                Thread.startVirtualThread(() -> runQueuedUnified(id, boundary)));
    }

    /** 关口：此刻自己占着的整理记忆位记下来，放掉时通知对端 */
    @Override
    public void close() {
        synchronized (queuedUnified) {
            open = false;
        }
        slots.forEach((id, s) -> {
            if (s.availablePermits() == 0 && !heldForOld.contains(id)) {
                heldAtClose.add(id);
                // 记上的同时被放掉了（release 那边没摘到）：摘掉
                if (s.availablePermits() > 0) {
                    heldAtClose.remove(id);
                }
            }
        });
    }

    @Override
    public String name() {
        return "reviews";
    }

    /** 自己占着的整理记忆位数（替旧实例占着的不算） */
    @Override
    public int count() {
        return (int) slots.entrySet().stream()
                .filter(e -> e.getValue().availablePermits() == 0 && !heldForOld.contains(e.getKey())).count();
    }

    @Override
    public String key() {
        return "review-slots";
    }

    /** 还占着的整理记忆位、处理到哪根、排着队没跑成的到点整理记忆 */
    @Override
    public JsonNode export() {
        ObjectNode out = MAPPER.createObjectNode();
        heldAtClose.forEach(out.putArray("held")::add);
        out.put("lastBoundary", lastBoundary.get());
        ObjectNode queued = out.putObject("queued");
        queuedUnified.forEach((id, boundary) -> queued.put(String.valueOf(id), boundary));
        return out;
    }

    /** 替旧实例把它占着的整理记忆位占上；处理到哪根取大的；它排着队的到点整理记忆记下来，开口时接着排 */
    @Override
    public void accept(JsonNode state) {
        lastBoundary.accumulateAndGet(state.path("lastBoundary").asLong(-1), Math::max);
        state.path("held").forEach(n -> {
            long id = n.asLong();
            if (slot(id).tryAcquire()) {
                heldForOld.add(id);
            }
        });
        state.path("queued").properties().forEach(e -> queuedUnified.put(Long.parseLong(e.getKey()), e.getValue().asLong()));
        log.info("[ReviewSched] 收下交接单：替旧实例占着整理记忆位 {}，排着队的到点整理记忆 {}", heldForOld, queuedUnified.keySet());
    }

    /** 新实例：旧实例放掉了这个整理记忆位，替它占着的跟着放 */
    public void releasedByOld(long traderId) {
        if (heldForOld.remove(traderId)) {
            slot(traderId).release();
        }
    }

    /** 新实例：旧实例没了（探活失败），替它占着的全部放掉 */
    public void releaseAllHeldByOld() {
        List.copyOf(heldForOld).forEach(this::releasedByOld);
    }

    /**
     * 新实例：按旧实例此刻导出的这一格核对，替它占着、它已经不占了的放掉。
     * 补的是放手通知在接手之前就到了（那时还没替它占，被忽略）或者丢了
     */
    public void releaseNotHeldByOld(JsonNode cell) {
        Set<Long> stillHeld = new HashSet<>();
        cell.path("held").forEach(n -> stillHeld.add(n.asLong()));
        List.copyOf(heldForOld).stream().filter(id -> !stillHeld.contains(id)).forEach(this::releasedByOld);
    }

    /** 旧实例：关口时占着、还没放掉的整理记忆位数 */
    public int heldHereCount() {
        return heldAtClose.size();
    }

    @EventListener
    public void onKlineClosed(KlineClosedEvent event) {
        if (!"5m".equalsIgnoreCase(event.interval())) {
            return;
        }
        long boundary = event.closeTime() + 1;
        // 停机后重放的积压不处理
        if (nowMs.getAsLong() - boundary > STALE_EVENT_MS) {
            return;
        }
        long prev = lastBoundary.get();
        if (prev >= boundary || !lastBoundary.compareAndSet(prev, boundary)) {
            return;
        }
        // 只有日线边界那一根起整理记忆
        if (boundary % WakeIntervals.MS.get("1d") != 0) {
            return;
        }
        // 这里出错不许抛回事件发布方：同一根 K 线上别的监听（发例行唤醒的、哨兵）还要收这个事件
        try {
            // 每个交易员都过一遍：不整理记忆的（暂停的、关着记忆开关的）也要看毛病过期
            for (AiTrader t : traderMapper.selectList(new LambdaQueryWrapper<AiTrader>().select(AiTrader::getId))) {
                long traderId = t.getId();
                Thread.startVirtualThread(() -> unifiedReview(traderId, boundary));
            }
        } catch (Exception e) {
            log.error("[ReviewSched] 整理记忆调度失败 boundary={} msg={}", boundary, e.toString());
        }
    }

    /** 日线边界的到点整理记忆（不整理的只看毛病过期）：记进排队名单，等整理记忆位 */
    private void unifiedReview(long traderId, long boundary) {
        queuedUnified.put(traderId, boundary);
        runQueuedUnified(traderId, boundary);
    }

    /** 排队名单里的一篇到点整理记忆：整理记忆位被占着就等它放出来，轮到时从名单里摘掉再跑；同一篇有两个线程在等，只有摘到的那个跑 */
    private void runQueuedUnified(long traderId, long boundary) {
        slot(traderId).acquireUninterruptibly();
        try {
            // 等位子的时候起新整理记忆的口关上了，就不跑，留在排队名单里
            synchronized (queuedUnified) {
                if (!open || !queuedUnified.remove(traderId, boundary)) {
                    return;
                }
            }
            // 拿到整理记忆位之后重新读一遍：等位子这段时间它可能被暂停、关了记忆开关，或者已经删了
            AiTrader trader = traderMapper.selectById(traderId);
            if (trader == null) {
                return;
            }
            if (REVIEWED_STATUSES.contains(trader.getStatus()) && !Boolean.FALSE.equals(trader.getReviewEnabled())) {
                reviewRunner.review(trader, boundary);
            } else {
                reviewRunner.expireOnly(trader, boundary);
            }
        } catch (Exception e) {
            // review() 自己兜住模型调用的失败并留 ERROR 行；这里兜的是它之前那几步库查询
            log.warn("[ReviewSched] 到点整理记忆异常逃逸 traderId={} msg={}", traderId, e.toString());
        } finally {
            release(traderId);
        }
    }

    private Semaphore slot(long traderId) {
        return slots.computeIfAbsent(traderId, _ -> new Semaphore(1));
    }

    /** 这个交易员现在起不了整理记忆：正在整理记忆，或者起新整理记忆的口关着。只查不占 */
    public boolean isBusy(long traderId) {
        return !open || slot(traderId).availablePermits() == 0;
    }

    /** 抢整理记忆位（立即整理记忆、重置、删除）；口关着一律抢不到。抢到必须在 finally 里 {@link #release} */
    public boolean tryOccupy(long traderId) {
        if (!slot(traderId).tryAcquire()) {
            return false;
        }
        // 占上了再看口：关口那边先关口再数占着的，两边总有一边看得到对方
        if (!open) {
            release(traderId);
            return false;
        }
        return true;
    }

    /** 放掉整理记忆位；关口时就占着的（旧实例收尾中），通知对端 */
    public void release(long traderId) {
        slot(traderId).release();
        if (heldAtClose.remove(traderId)) {
            Thread.startVirtualThread(() -> peer.released(traderId, TraderPeer.Held.REVIEW));
        }
    }
}
