package com.mawai.wiibsim.service;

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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 资金费按期结算：每分钟按 feed 的下次结算时刻对表记期、定闹钟，改了间隔的作废；到点快照谁拿着，过点超过 1 分钟算停机不收；
 * 按币安这一期的记录（费率、结算时标记价）和快照数量收，真单走仓位的扣法、纸面单只记数；记录没出来退避再来；上线接旧版本没收的那一期
 */
class FundingSettlerTest {

    private static final String SYMBOL = "BTCUSDT";
    private static final long H = 3_600_000L;
    private static final long T = Instant.parse("2026-12-16T08:00:00Z").toEpochMilli();

    private final FuturesFundingPeriodMapper periodMapper = mock(FuturesFundingPeriodMapper.class);
    private final FuturesFundingHoldingMapper holdingMapper = mock(FuturesFundingHoldingMapper.class);
    private final FuturesPositionMapper positionMapper = mock(FuturesPositionMapper.class);
    private final FuturesPaperOrderMapper paperMapper = mock(FuturesPaperOrderMapper.class);
    private final FuturesSettlementService settlement = mock(FuturesSettlementService.class);
    private final CacheService cache = mock(CacheService.class);
    private final TraderSymbolService traderSymbols = mock(TraderSymbolService.class);
    private final Alarms alarms = mock(Alarms.class);
    private final BinanceRestClient rest = mock(BinanceRestClient.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final List<FuturesFundingHolding> inserted = new ArrayList<>();
    private FundingSettler settler;

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
        when(alarms.isOpen()).thenReturn(true);
        when(traderSymbols.allFuturesSymbols()).thenReturn(Set.of(SYMBOL));
        when(cache.getFundingRate(SYMBOL)).thenReturn(new CacheService.FundingRate(new BigDecimal("0.0001"), T, T - H));
        doAnswer(inv -> {
            inserted.add(inv.getArgument(0));
            return 1;
        }).when(holdingMapper).insert(any(FuturesFundingHolding.class));
        settler = new FundingSettler(periodMapper, holdingMapper, positionMapper, paperMapper, settlement, cache,
                traderSymbols, alarms, new TradeWatermark(), rest, redis, new TransactionTemplate(mock(PlatformTransactionManager.class)));
    }

    private static FuturesFundingPeriod period(long id, long time, String status) {
        FuturesFundingPeriod p = new FuturesFundingPeriod();
        p.setId(id);
        p.setSymbol(SYMBOL);
        p.setFundingTime(time);
        p.setStatus(status);
        p.setAttempts(0);
        return p;
    }

    private static FuturesFundingHolding holding(long id, String type, long holderId, String side, String qty) {
        FuturesFundingHolding h = new FuturesFundingHolding();
        h.setId(id);
        h.setPeriodId(1L);
        h.setHolderType(type);
        h.setHolderId(holderId);
        h.setSide(side);
        h.setQuantity(new BigDecimal(qty));
        h.setStatus(FuturesFundingHolding.PENDING);
        return h;
    }

    private static FuturesPosition position(long id, long createdAt) {
        FuturesPosition p = new FuturesPosition();
        p.setId(id);
        p.setUserId(9L);
        p.setSymbol(SYMBOL);
        p.setSide("LONG");
        p.setQuantity(new BigDecimal("2"));
        p.setStatus("OPEN");
        p.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(createdAt), ZoneId.systemDefault()));
        return p;
    }

    // ==================== 对表 ====================

    @Test
    void 对表_下次结算时刻记成一期_定闹钟() {
        settler.nowMs = () -> T - H;
        when(periodMapper.selectList(any())).thenReturn(List.of(period(1L, T, FuturesFundingPeriod.SCHEDULED)));

        settler.reconcile();

        verify(periodMapper).upsertScheduled(SYMBOL, T);
        verify(alarms).set(eq("funding:BTCUSDT:" + T), eq(T), any());
    }

    /** 下次结算从 16:00 提前到 12:00（改成 4 小时一结）：16:00 那期作废；刚过点的那期照常响 */
    @Test
    void 对表_改了间隔的作废_刚过点的照常响() {
        settler.nowMs = () -> T + 10_000;
        long next = T + 4 * H;
        when(cache.getFundingRate(SYMBOL)).thenReturn(new CacheService.FundingRate(new BigDecimal("0.0001"), next, T));
        when(periodMapper.selectList(any())).thenReturn(List.of(period(1L, T, FuturesFundingPeriod.SCHEDULED),
                period(2L, T + 8 * H, FuturesFundingPeriod.SCHEDULED), period(3L, next, FuturesFundingPeriod.SCHEDULED)));
        when(periodMapper.casStatus(2L, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.CANCELLED)).thenReturn(1);

        settler.reconcile();

        verify(alarms).set(eq("funding:BTCUSDT:" + T), eq(T), any());
        verify(alarms).set(eq("funding:BTCUSDT:" + next), eq(next), any());
        verify(alarms).cancel("funding:BTCUSDT:" + (T + 8 * H));
    }

    /** 旧版本记着 seen=00:00，feed 已经给 08:00：旧代码还没收 00:00 那期，接过来；然后删键 */
    @Test
    void 上线接旧版本没收的那一期_删旧键() {
        settler.nowMs = () -> T - H;
        when(values.get(FundingSettler.OLD_SEEN_PREFIX + SYMBOL)).thenReturn(String.valueOf(T - 8 * H));

        settler.reconcile();
        settler.reconcile();

        verify(periodMapper).upsertScheduled(SYMBOL, T - 8 * H);
        verify(redis, times(1)).delete(FundingSettler.OLD_SEEN_PREFIX + SYMBOL);
    }

    // ==================== 到点 ====================

    @Test
    void 到点_过点超过一分钟算停机_不收() {
        settler.nowMs = () -> T + 2 * 60_000;
        when(periodMapper.selectById(1L)).thenReturn(period(1L, T, FuturesFundingPeriod.SCHEDULED));

        settler.onTime(1L);

        verify(periodMapper).casStatus(1L, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SKIPPED_DOWNTIME);
        verifyNoInteractions(positionMapper, paperMapper, holdingMapper);
    }

    /** 结算那一刻：结算前开的真单、结算前成交的纸面单进快照，结算后开的不进；5 秒后去取记录 */
    @Test
    void 到点_快照结算前开的仓和成交的纸面单_过几秒去取记录() {
        settler.nowMs = () -> T + 10;
        when(periodMapper.selectById(1L)).thenReturn(period(1L, T, FuturesFundingPeriod.SCHEDULED));
        when(periodMapper.casStatus(1L, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SNAPSHOT)).thenReturn(1);
        when(positionMapper.selectList(any())).thenReturn(List.of(position(11L, T - H), position(12L, T + 5)));
        FuturesPaperOrder paper = new FuturesPaperOrder();
        paper.setId(21L);
        paper.setSide("SHORT");
        paper.setQuantity(new BigDecimal("0.5"));
        when(paperMapper.selectList(any())).thenReturn(List.of(paper));

        settler.onTime(1L);

        assertThat(inserted).extracting(FuturesFundingHolding::getHolderType, FuturesFundingHolding::getHolderId)
                .containsExactly(tuple(FuturesFundingHolding.POSITION, 11L), tuple(FuturesFundingHolding.PAPER, 21L));
        assertThat(inserted.getFirst().getQuantity()).isEqualByComparingTo("2");
        verify(alarms).set(eq("funding:BTCUSDT:" + T), eq(T + 5_000), any());
    }

    private static org.assertj.core.groups.Tuple tuple(Object... values) {
        return org.assertj.core.groups.Tuple.tuple(values);
    }

    // ==================== 收 ====================

    @Test
    void 收_按记录的费率和结算时标记价_真单走仓位扣法_纸面单只记数() {
        settler.nowMs = () -> T + 6_000;
        when(periodMapper.selectById(1L)).thenReturn(period(1L, T, FuturesFundingPeriod.SNAPSHOT));
        when(rest.fundingRecords(eq(SYMBOL), anyLong(), anyLong()))
                .thenReturn(List.of(new FundingRecord(T + 3, new BigDecimal("0.0001"), new BigDecimal("50000"))));
        FuturesFundingHolding real = holding(31L, FuturesFundingHolding.POSITION, 11L, "LONG", "2");
        FuturesFundingHolding paper = holding(32L, FuturesFundingHolding.PAPER, 21L, "SHORT", "0.5");
        when(holdingMapper.selectList(any())).thenReturn(List.of(real, paper));
        when(settlement.chargeHolding(eq(real), any(), any())).thenReturn(true);
        when(holdingMapper.casCharged(32L)).thenReturn(1);
        when(periodMapper.casStatus(1L, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.CHARGED)).thenReturn(1);

        settler.onTime(1L);

        verify(periodMapper).setRecord(eq(1L), argThat(r -> r.compareTo(new BigDecimal("0.0001")) == 0),
                argThat(m -> m.compareTo(new BigDecimal("50000")) == 0));
        verify(settlement).chargeHolding(eq(real), argThat(r -> r.compareTo(new BigDecimal("0.0001")) == 0),
                argThat(m -> m.compareTo(new BigDecimal("50000")) == 0));
        // 空头收：50000 × 0.5 × 0.0001 = 2.5
        verify(paperMapper).addFunding(eq(21L), argThat(a -> a.compareTo(new BigDecimal("-2.5")) == 0));
        verify(periodMapper).casStatus(1L, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.CHARGED);
    }

    @Test
    void 收_记录还没出来_退避再来() {
        settler.nowMs = () -> T + 6_000;
        when(periodMapper.selectById(1L)).thenReturn(period(1L, T, FuturesFundingPeriod.SNAPSHOT));
        when(rest.fundingRecords(eq(SYMBOL), anyLong(), anyLong())).thenReturn(List.of());

        settler.onTime(1L);

        verify(periodMapper).incAttempts(1L);
        verify(alarms).set(eq("funding:BTCUSDT:" + T), eq(T + 6_000 + 5_000), any());
        verifyNoInteractions(settlement);
    }

    @Test
    void 收_有更晚的记录却没这一期_不收() {
        settler.nowMs = () -> T + 9 * H;
        when(periodMapper.selectById(1L)).thenReturn(period(1L, T, FuturesFundingPeriod.SNAPSHOT));
        when(rest.fundingRecords(eq(SYMBOL), anyLong(), anyLong()))
                .thenReturn(List.of(new FundingRecord(T + 8 * H, new BigDecimal("0.0001"), new BigDecimal("50000"))));

        settler.onTime(1L);

        verify(periodMapper).casStatus(1L, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.NO_RECORD);
        verifyNoInteractions(settlement);
    }

    @Test
    void 收_仓位锁没拿到_过几秒再收_这一期不算收完() {
        settler.nowMs = () -> T + 6_000;
        FuturesFundingPeriod p = period(1L, T, FuturesFundingPeriod.SNAPSHOT);
        p.setRate(new BigDecimal("0.0001"));
        p.setMarkPrice(new BigDecimal("50000"));
        when(periodMapper.selectById(1L)).thenReturn(p);
        FuturesFundingHolding real = holding(31L, FuturesFundingHolding.POSITION, 11L, "LONG", "2");
        when(holdingMapper.selectList(any())).thenReturn(List.of(real));
        when(settlement.chargeHolding(eq(real), any(), any())).thenReturn(false);

        settler.onTime(1L);

        verify(alarms).set(eq("funding:BTCUSDT:" + T), eq(T + 6_000 + 5_000), any());
        verify(periodMapper, never()).casStatus(1L, FuturesFundingPeriod.SNAPSHOT, FuturesFundingPeriod.CHARGED);
        verifyNoInteractions(rest);
    }
}
