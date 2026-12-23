package com.mawai.wiibagent.trader.wakeup;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.handover.Start;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 哨兵探测层的纯逻辑：滚动窗口振幅/方向/过期剔除 + 生效阈值（基准×系数，只能调高）。 */
class VolatilitySentinelTest {

    /** 查名单走 Lambda 条件构造器，要查 TableInfo；不预热的话本类单独跑会炸 */
    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
    }

    /** 报警的口开着：进程启动时由编排开口 */
    private static VolatilitySentinel alerting(VolatilitySentinel sentinel) {
        sentinel.open(Start.COLD);
        return sentinel;
    }

    /** 还没重算过基准阈值的哨兵：基准用兜底那张表 */
    private static VolatilitySentinel sentinel(AiTraderMapper mapper, SimTradeClient sim, ApplicationEventPublisher events) {
        return new VolatilitySentinel(mock(RedisMessageListenerContainer.class), mapper, sim, events, mock(KlineHistoryStore.class));
    }

    /** 报警的口关着（服务关停中）：照常采样攒窗口，只是不报警 */
    @Test
    void 报警的口关着只采样不报警() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        VolatilitySentinel sentinel = sentinel(mapper, mock(SimTradeClient.class), mock(ApplicationEventPublisher.class));
        sentinel.offload = Runnable::run;

        long t0 = 1_700_000_000_000L;
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100"), t0);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("102"), t0 + 2_000);

        verify(mapper, never()).selectList(any());
    }

    @Test
    void windowAmplitudeAndDirection() {
        VolatilitySentinel.PriceWindow w = new VolatilitySentinel.PriceWindow();
        long t0 = 1_786_200_000_000L;
        w.add(t0, new BigDecimal("100000"));
        w.add(t0 + 60_000, new BigDecimal("100600"));
        w.add(t0 + 120_000, new BigDecimal("99800"));

        // (100600-99800)/99800 = 0.8016%
        assertThat(w.amplitudePct()).isEqualByComparingTo("0.8016");
        assertThat(w.direction()).isEqualTo(AlertTrigger.DOWN); // 现价 99800 < 窗口首价 100000
    }

    /** 超过 5 分钟的 tick 剔除出窗：旧尖峰不许一直撑着振幅 */
    @Test
    void ticksOlderThanWindowEvicted() {
        VolatilitySentinel.PriceWindow w = new VolatilitySentinel.PriceWindow();
        long t0 = 1_786_200_000_000L;
        w.add(t0, new BigDecimal("99000"));                                  // 将过期的低点
        w.add(t0 + VolatilitySentinel.WINDOW_MS + 1_000, new BigDecimal("100000"));
        w.add(t0 + VolatilitySentinel.WINDOW_MS + 2_000, new BigDecimal("100100"));

        // 99000 已出窗：振幅只剩 (100100-100000)/100000 = 0.1%
        assertThat(w.amplitudePct()).isEqualByComparingTo("0.1");
    }

    @Test
    void singleTickWindowIsZero() {
        VolatilitySentinel.PriceWindow w = new VolatilitySentinel.PriceWindow();
        w.add(1_786_200_000_000L, new BigDecimal("100000"));

        assertThat(w.amplitudePct()).isEqualByComparingTo("0");
        assertThat(w.direction()).isEqualTo(AlertTrigger.FLAT);
    }

    /**
     * 窗口必须自己线程安全：Redis 监听容器是线程池分发（RedisMessageConfig 4~16 线程）、
     * 所有币又共用一个 PRICE channel，同一 symbol 的两个 tick 会真并发落到同一个窗口上。
     * 裸 ArrayDeque 在并发下：amplitudePct() 迭代撞到被 poll 空的槽抛 CME、
     * add() 驱逐时 peekFirst 被别的线程 poll 走抛 NPE——异常在 onMessage 里被吞成 debug 日志，
     * 表面看不出来，实际窗口已静默损坏 → 警报漏报/误报。
     */
    @Test
    void windowSurvivesConcurrentTicks() throws Exception {
        long t0 = 1_786_200_000_000L;
        int threads = 6;
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        // 多跑几轮提高命中率：并发缺陷是概率事件，一轮没撞上不代表安全
        for (int round = 0; round < 10 && errors.isEmpty(); round++) {
            VolatilitySentinel.PriceWindow w = new VolatilitySentinel.PriceWindow();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            for (int i = 0; i < threads; i++) {
                // 平台线程而非虚拟线程：这里是纯 CPU 循环，要的是 OS 抢占式交错
                Thread th = new Thread(() -> {
                    try {
                        start.await();
                        for (int n = 0; n < 800; n++) {
                            // 10s 一个 tick：窗口稳定在百来个元素，驱逐循环一直在跑，poll 与迭代真对撞
                            w.add(t0 + n * 10_000L, new BigDecimal(100000 + (n % 300)));
                            w.amplitudePct();
                            w.direction();
                        }
                    } catch (Throwable e) {
                        errors.add(e);
                    } finally {
                        done.countDown();
                    }
                });
                th.setDaemon(true);
                th.start();
            }
            start.countDown();
            // 损坏还可能表现成驱逐循环卡死：超时也算失败，不许把整个套件挂住
            assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(errors).isEmpty();
    }

    /** 生效阈值 = 币基准 × 系数；还没重算过用兜底那张表 */
    @Test
    void effectiveThresholdIsBaseTimesMult() {
        VolatilitySentinel sentinel = sentinel(mock(AiTraderMapper.class), mock(SimTradeClient.class),
                mock(ApplicationEventPublisher.class));
        assertThat(sentinel.effectiveThreshold("BTCUSDT", BigDecimal.ONE))
                .isEqualByComparingTo("0.6");
        assertThat(sentinel.effectiveThreshold("BTCUSDT", new BigDecimal("2")))
                .isEqualByComparingTo("1.2");
        assertThat(sentinel.effectiveThreshold("DOGEUSDT", BigDecimal.ONE))
                .isEqualByComparingTo("0.9");
    }

    /**
     * 按刚过完的 14 天重算基准：BTC 每天 25 根振幅 0.75%、其余 0.2%，0.7% 那档每天 25 根不行，0.8% 那档 0 根，取 0.8；
     * ETH 有一天缺一根，算不出用兜底 0.7；没有波动警报的币没有基准
     */
    @Test
    void recalibrateTakesTheLowestLineTheBusiestDaysCrossFewerThan20Times() {
        KlineHistoryStore store = mock(KlineHistoryStore.class);
        VolatilitySentinel sentinel = new VolatilitySentinel(mock(RedisMessageListenerContainer.class),
                mock(AiTraderMapper.class), mock(SimTradeClient.class), mock(ApplicationEventPublisher.class), store);
        long now = 1_786_200_000_000L;
        sentinel.nowMs = () -> now;
        long to = SGT.dayStart(now);
        long from = to - 14 * 86_400_000L;
        List<KlineBar> bars = new ArrayList<>();
        for (long at = from; at < to; at += 300_000L) {
            boolean wide = (at - from) % 86_400_000L < 25 * 300_000L;
            bars.add(new KlineBar(at, at + 299_999L, new BigDecimal("100"), new BigDecimal(wide ? "100.75" : "100.2"),
                    new BigDecimal("100"), new BigDecimal("100"), BigDecimal.TEN));
        }
        when(store.load("BTCUSDT", "5m", from, to)).thenReturn(bars);
        when(store.load("ETHUSDT", "5m", from, to)).thenReturn(bars.subList(1, bars.size()));

        sentinel.recalibrate();

        assertThat(sentinel.baseThreshold("BTCUSDT")).isEqualByComparingTo("0.8");
        assertThat(sentinel.baseThreshold("ETHUSDT")).isEqualByComparingTo("0.7");
        assertThat(sentinel.baseThreshold("AAVEUSDT")).isNull();
    }

    /** 边沿触发：穿上基准线报一次，持续高位不再报，回落到基准线下再穿上来才再报；系数高的要等振幅够到自己的阈值 */
    @Test
    void firesOncePerIncidentAtEachTradersOwnThreshold() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        VolatilitySentinel sentinel = alerting(sentinel(mapper, sim, events));
        sentinel.offload = Runnable::run;
        AiTrader plain = alertTrader(7L, "1.0");   // 阈值 0.6%
        AiTrader picky = alertTrader(8L, "1.5");   // 阈值 0.9%
        when(mapper.selectList(any())).thenReturn(List.of(plain, picky));
        FuturesPositionDTO btc = mock(FuturesPositionDTO.class);
        when(btc.getSymbol()).thenReturn("BTCUSDT");
        when(sim.getAllPositions(any())).thenReturn(List.of(btc)); // 两人都持有 BTC

        long t0 = 1_786_200_000_000L;
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100000"), t0);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100650"), t0 + 1_000); // 0.65%：穿上基准线，plain 报
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100800"), t0 + 2_000); // 0.8%：还在高位，没人新报
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100950"), t0 + 3_000); // 0.95%：够到 picky 的阈值
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("101000"), t0 + 4_000); // 1.0%：都报过了
        verify(events, times(1)).publishEvent(firedFor(7L));
        verify(events, times(1)).publishEvent(firedFor(8L));

        // 窗口滚过 5 分钟，旧 tick 全部出窗，振幅归零：这段行情结束
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("101000"), t0 + VolatilitySentinel.WINDOW_MS + 5_000);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("101700"), t0 + VolatilitySentinel.WINDOW_MS + 6_000); // 0.69%：新一段，plain 再报
        verify(events, times(2)).publishEvent(firedFor(7L));
        verify(events, times(1)).publishEvent(firedFor(8L));
        // 名单只在穿越那一刻查库：两段行情两次
        verify(mapper, times(2)).selectList(any());
    }

    /** 有这个币仓位的才叫：只挂着单、没有仓位的不叫 */
    @Test
    void onlyTradersHoldingAPositionAreAlerted() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        VolatilitySentinel sentinel = alerting(sentinel(mapper, sim, events));
        sentinel.offload = Runnable::run;
        when(mapper.selectList(any())).thenReturn(List.of(alertTrader(7L, "1.0"), alertTrader(8L, "1.0")));
        FuturesPositionDTO btc = mock(FuturesPositionDTO.class);
        when(btc.getSymbol()).thenReturn("BTCUSDT");
        when(sim.getAllPositions(107L)).thenReturn(List.of(btc));                                     // 7 有仓位
        when(sim.getPendingOrders(108L, "BTCUSDT")).thenReturn(List.of(new FuturesOrderResponse()));  // 8 只挂着单

        long t0 = 1_786_200_000_000L;
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100000"), t0);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100650"), t0 + 1_000); // 0.65%：穿上基准线

        verify(events, times(1)).publishEvent(firedFor(7L));
        verify(events, never()).publishEvent(firedFor(8L));
    }

    /** 回落余量：振幅跌到基准线下但还在八成线上，这段行情没完，再穿上基准线不算新一段；跌破八成线才重新武装 */
    @Test
    void incidentEndsOnlyBelowRearmLine() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
        VolatilitySentinel sentinel = alerting(sentinel(mapper, sim, events));
        sentinel.offload = Runnable::run;
        AiTrader plain = alertTrader(7L, "1.0");
        when(mapper.selectList(any())).thenReturn(List.of(plain));
        FuturesPositionDTO btc = mock(FuturesPositionDTO.class);
        when(btc.getSymbol()).thenReturn("BTCUSDT");
        when(sim.getAllPositions(any())).thenReturn(List.of(btc));

        long t0 = 1_786_200_000_000L;
        long w = VolatilitySentinel.WINDOW_MS;
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100000"), t0);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100650"), t0 + 1_000);       // 0.65%：穿上基准线，报
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100130"), t0 + w + 1_000);   // 首 tick 出窗，0.52%：基准线下、八成线（0.48%）上，这段没完
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100800"), t0 + w + 2_000);   // 0.67%：又上基准线，还是同一段，不再报
        verify(events, times(1)).publishEvent(firedFor(7L));
        verify(mapper, times(1)).selectList(any());

        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100800"), t0 + 2 * w + 2_000); // 只剩两根同价 tick，振幅 0：跌破八成线，这段结束
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("101410"), t0 + 2 * w + 3_000); // 0.605%：新一段，再报
        verify(events, times(2)).publishEvent(firedFor(7L));
        verify(mapper, times(2)).selectList(any());
    }

    /** 交接带走进行中这段行情里还没被叫过的人：新实例待命时照常攒窗口，接手后接着这段行情，叫过的不再叫 */
    @Test
    void handoverCarriesWhoIsStillPending() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        ApplicationEventPublisher newEvents = mock(ApplicationEventPublisher.class);
        VolatilitySentinel old = alerting(sentinel(mapper, sim, mock(ApplicationEventPublisher.class)));
        VolatilitySentinel neu = sentinel(mapper, sim, newEvents);
        old.offload = Runnable::run;
        neu.offload = Runnable::run;
        when(mapper.selectList(any())).thenReturn(List.of(alertTrader(7L, "1.0"), alertTrader(8L, "1.5")));
        FuturesPositionDTO btc = mock(FuturesPositionDTO.class);
        when(btc.getSymbol()).thenReturn("BTCUSDT");
        when(sim.getAllPositions(any())).thenReturn(List.of(btc));

        long t0 = 1_786_200_000_000L;
        for (VolatilitySentinel s : List.of(old, neu)) {
            s.onPriceTick("BTCUSDT", new BigDecimal("100000"), t0);
            s.onPriceTick("BTCUSDT", new BigDecimal("100650"), t0 + 1_000); // 0.65%：旧实例上 7 报了
        }
        old.close();
        neu.accept(old.export());
        neu.open(Start.HANDOVER);
        neu.onPriceTick("BTCUSDT", new BigDecimal("100950"), t0 + 3_000);   // 0.95%：够到 8 的阈值

        assertThat(old.export().toString()).isEqualTo("{\"pending\":{\"BTCUSDT\":[8]}}");
        verify(newEvents, times(1)).publishEvent(firedFor(8L));
        verify(newEvents, never()).publishEvent(firedFor(7L));
    }

    /** 过线之后的查库不在喂 tick 的那条线程上跑：那条是全应用共用的 Redis 订阅线程 */
    @Test
    void heavyWorkRunsOffTheTickThread() {
        AiTraderMapper mapper = mock(AiTraderMapper.class);
        VolatilitySentinel sentinel = alerting(sentinel(mapper, mock(SimTradeClient.class), mock(ApplicationEventPublisher.class)));
        List<Thread> queriedOn = new CopyOnWriteArrayList<>();
        when(mapper.selectList(any())).thenAnswer(inv -> {
            queriedOn.add(Thread.currentThread());
            return List.of();
        });

        long t0 = 1_786_200_000_000L;
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100000"), t0);
        sentinel.onPriceTick("BTCUSDT", new BigDecimal("100650"), t0 + 1_000);

        verify(mapper, timeout(2_000)).selectList(any());
        assertThat(queriedOn).doesNotContain(Thread.currentThread());
    }

    /** 广播给这个 trader 的一条波动警报 */
    private static Object firedFor(long traderId) {
        return argThat((Object o) -> o instanceof TriggerFired f && f.traderId() == traderId
                && f.trigger() instanceof AlertTrigger);
    }

    private static AiTrader alertTrader(long id, String mult) {
        AiTrader t = new AiTrader();
        t.setId(id);
        t.setSimUserId(100 + id);
        t.setStatus(AiTrader.STATUS_RUNNING);
        t.setIntervalCode("1h");
        t.setSymbols("BTCUSDT,ETHUSDT");
        t.setAlertEnabled(true);
        t.setAlertThresholdMult(new BigDecimal(mult));
        return t;
    }
}
