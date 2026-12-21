package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.wakeup.TraderPeer;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.handover.Start;
import com.mawai.wiibquant.market.domain.KlineClosedEvent;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 整理记忆的调度：只有日线边界那一根 5m 起到点的整理记忆；整理记忆位一次只让一篇跑，抢不到就等。
 * 交接时占着的整理记忆位和排着队的那几篇带给新实例。
 */
class ReviewSchedulerTest {

    // 2026-07-27 17:00:00 UTC 整点前 1ms —— Binance closeTime 口径
    private static final long H1_CLOSE = 1785171599999L;
    // 2026-07-27 00:00:00 UTC（日线边界，新加坡时间 08:00）
    private static final long DAY_BOUNDARY = 1785110400000L;

    /** 查交易员用了 in 条件，拼条件时就要查 TableInfo；不预热的话本类单独跑会炸 */
    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
    }

    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final ReviewRunner reviewRunner = mock(ReviewRunner.class);
    private final ReviewScheduler scheduler = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);

    {
        // 进程启动时由编排开口
        scheduler.open(Start.COLD);
    }

    private AiTrader running() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setStatus(AiTrader.STATUS_RUNNING);
        return t;
    }

    /** 库里有这一个交易员 */
    private void inDb(AiTrader t) {
        when(traderMapper.selectList(any())).thenReturn(List.of(t));
        when(traderMapper.selectById(7L)).thenReturn(t);
    }

    /** 一根刚收盘的 5m：墙钟钉在收盘那一刻 */
    private KlineClosedEvent fresh(String symbol, long closeTime) {
        scheduler.nowMs = () -> closeTime + 1;
        return new KlineClosedEvent(this, symbol, "5m", closeTime);
    }

    /** 日线边界那一根起到点的整理记忆，时刻就是边界，每个币各发一次事件也只起一篇；别的 5m 收盘什么都不做 */
    @Test
    void onlyTheDailyBoundaryRunsTheReview() {
        AiTrader t = running();
        inDb(t);

        scheduler.onKlineClosed(fresh("BTCUSDT", H1_CLOSE));
        verify(traderMapper, after(300).never()).selectList(any());

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY + 86_400_000L - 1));
        scheduler.onKlineClosed(fresh("ETHUSDT", DAY_BOUNDARY + 86_400_000L - 1));
        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY + 86_400_000L);
        verify(reviewRunner, after(300).times(1)).review(any(), anyLong());
        assertThat(scheduler.isBusy(7L)).isFalse();
    }

    /** 记忆开关关着的：不整理记忆，只看毛病过期 */
    @Test
    void reviewDisabledOnlyChecksExpiry() {
        AiTrader off = running();
        off.setReviewEnabled(false);
        inDb(off);

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1));

        verify(reviewRunner, timeout(2_000)).expireOnly(off, DAY_BOUNDARY);
        verify(reviewRunner, never()).review(any(), anyLong());
    }

    /** 已爆仓的照常整理记忆：爆仓前后那几笔也要在整理记忆时看 */
    @Test
    void liquidatedTraderIsStillReviewed() {
        AiTrader t = running();
        t.setStatus(AiTrader.STATUS_LIQUIDATED);
        inDb(t);

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1));

        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY);
    }

    /** 查交易员那一下出错不许抛回事件发布方：同一根 K 线上别的监听还要收这个事件 */
    @Test
    void failureWhileListingTradersStaysInsideTheListener() {
        when(traderMapper.selectList(any())).thenThrow(new IllegalStateException("库挂了"));

        assertThatCode(() -> scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1))).doesNotThrowAnyException();
    }

    /** 拿到整理记忆位之后重新读库：这时已经暂停了就不整理，只看毛病过期 */
    @Test
    void traderPausedMeanwhileOnlyChecksExpiry() {
        AiTrader listed = running();
        AiTrader paused = running();
        paused.setStatus(AiTrader.STATUS_PAUSED);
        when(traderMapper.selectList(any())).thenReturn(List.of(listed));
        when(traderMapper.selectById(7L)).thenReturn(paused);

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1));

        verify(reviewRunner, timeout(2_000)).expireOnly(paused, DAY_BOUNDARY);
        verify(reviewRunner, never()).review(any(), anyLong());
        assertThat(scheduler.isBusy(7L)).isFalse();
    }

    /** 起新整理记忆的口关着（服务关停中）：整理记忆位抢不到，面板预检也报忙，和点下去的结果对得上；不留下占着的位 */
    @Test
    void closedIntakeRefusesTheSlotAndReportsBusy() {
        scheduler.close();

        assertThat(scheduler.tryOccupy(7L)).isFalse();
        assertThat(scheduler.isBusy(7L)).isTrue();
        assertThat(scheduler.count()).isZero();
    }

    /** 整理记忆位被占着（立即整理记忆在跑）：到点的整理记忆等着，位子一放就跑 */
    @Test
    void reviewWaitsForTheSlot() {
        AiTrader t = running();
        inDb(t);
        assertThat(scheduler.tryOccupy(7L)).isTrue();

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1));

        verify(reviewRunner, after(300).never()).review(any(), anyLong());
        scheduler.release(7L);
        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY);
    }

    /** 整理记忆抛了异常也要放位，不然这个交易员从此不再整理记忆 */
    @Test
    void slotIsReleasedWhenTheReviewThrows() {
        AiTrader t = running();
        inDb(t);
        doThrow(new IllegalStateException("库挂了")).when(reviewRunner).review(any(), anyLong());

        scheduler.onKlineClosed(fresh("BTCUSDT", DAY_BOUNDARY - 1));

        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY);
        verify(reviewRunner, after(300).times(1)).review(any(), anyLong());
        assertThat(scheduler.isBusy(7L)).isFalse();
    }

    /** A8：交接时有整理记忆在跑：新实例替旧实例占着这个位，立即整理记忆回忙；旧实例整理完通知放手，新实例跟着放 */
    @Test
    void reviewSlotHeldAcrossHandover() {
        TraderPeer toNew = mock(TraderPeer.class);
        ReviewScheduler old = new ReviewScheduler(traderMapper, reviewRunner, toNew);
        old.open(Start.COLD);
        ReviewScheduler neu = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);
        assertThat(old.tryOccupy(7L)).isTrue();

        old.close();
        neu.accept(old.export());
        neu.open(Start.HANDOVER);

        assertThat(old.heldHereCount()).isEqualTo(1);
        assertThat(neu.tryOccupy(7L)).isFalse();
        assertThat(neu.count()).isZero();

        old.release(7L);
        verify(toNew, timeout(2_000)).released(7L, TraderPeer.Held.REVIEW);
        assertThat(old.heldHereCount()).isZero();
        neu.releasedByOld(7L);
        assertThat(neu.tryOccupy(7L)).isTrue();
    }

    /** 旧实例：7 号的整理记忆位被占着，日线边界的到点整理记忆排在后面等；等它排上了再返回 */
    private ReviewScheduler oldWithUnifiedReviewQueued(AiTrader t) throws InterruptedException {
        inDb(t);
        ReviewScheduler old = new ReviewScheduler(traderMapper, reviewRunner, mock(TraderPeer.class));
        old.open(Start.COLD);
        assertThat(old.tryOccupy(7L)).isTrue();
        old.nowMs = () -> DAY_BOUNDARY;
        old.onKlineClosed(new KlineClosedEvent(this, "BTCUSDT", "5m", DAY_BOUNDARY - 1));
        long deadline = System.currentTimeMillis() + 2_000;
        while (!old.export().path("queued").has("7") && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
        return old;
    }

    /** 交接时到点的整理记忆正排着队：旧实例放位后轮到它也不跑，带给新实例，新实例等旧实例放了位再跑这一篇 */
    @Test
    void queuedUnifiedReviewMovesToTheNewInstance() throws InterruptedException {
        AiTrader t = running();
        ReviewScheduler old = oldWithUnifiedReviewQueued(t);
        ReviewScheduler neu = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);

        old.close();
        neu.accept(old.export());
        neu.open(Start.HANDOVER);
        old.release(7L);

        verify(reviewRunner, after(300).never()).review(any(), anyLong());
        neu.releasedByOld(7L);
        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY);
        verify(reviewRunner, after(300).times(1)).review(any(), anyLong());
    }

    /** 让位后又恢复在任：口关着时轮到没跑的那篇到点整理记忆，开口后补上，只跑一遍 */
    @Test
    void queuedUnifiedReviewRunsAfterResume() throws InterruptedException {
        AiTrader t = running();
        ReviewScheduler old = oldWithUnifiedReviewQueued(t);

        old.close();
        old.release(7L);
        verify(reviewRunner, after(300).never()).review(any(), anyLong());
        old.open(Start.HANDOVER);

        verify(reviewRunner, timeout(2_000)).review(t, DAY_BOUNDARY);
        verify(reviewRunner, after(300).times(1)).review(any(), anyLong());
    }

    /** 旧实例在交接单导出之后、新实例收下之前放掉了 7 号：按旧实例此刻导出的名单核对，7 号跟着放，还占着的 8 号照旧 */
    @Test
    void slotReleasedBeforeAcceptIsCaughtUpByPeerList() {
        ReviewScheduler old = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);
        old.open(Start.COLD);
        ReviewScheduler neu = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);
        assertThat(old.tryOccupy(7L)).isTrue();
        assertThat(old.tryOccupy(8L)).isTrue();
        old.close();
        var note = old.export();
        old.release(7L);

        neu.accept(note);
        neu.open(Start.HANDOVER);
        assertThat(neu.tryOccupy(7L)).isFalse();

        neu.releaseNotHeldByOld(old.export());

        assertThat(neu.tryOccupy(7L)).isTrue();
        assertThat(neu.tryOccupy(8L)).isFalse();
    }

    /** 旧实例没了：替它占着的整理记忆位全部放掉 */
    @Test
    void deadOldReleasesAllHeldReviewSlots() {
        ReviewScheduler neu = new ReviewScheduler(traderMapper, reviewRunner, TraderPeer.NONE);
        neu.accept(MAPPER.readTree("{\"held\":[7,8],\"lastBoundary\":1}"));
        neu.open(Start.HANDOVER);

        neu.releaseAllHeldByOld();

        assertThat(neu.tryOccupy(7L)).isTrue();
        assertThat(neu.tryOccupy(8L)).isTrue();
    }

    /** 停机后重放的旧事件、不是 5m 的事件：不处理 */
    @Test
    void staleOrNonFiveMinuteEventsAreIgnored() {
        inDb(running());
        scheduler.nowMs = () -> DAY_BOUNDARY + ReviewScheduler.STALE_EVENT_MS + 1;

        scheduler.onKlineClosed(new KlineClosedEvent(this, "BTCUSDT", "5m", DAY_BOUNDARY - 1));
        scheduler.onKlineClosed(new KlineClosedEvent(this, "BTCUSDT", "1h", DAY_BOUNDARY - 1));

        verify(traderMapper, after(300).never()).selectList(any());
    }
}
