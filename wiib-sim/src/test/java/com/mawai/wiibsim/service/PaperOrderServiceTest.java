package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.PaperOrderImport;
import com.mawai.wiibcommon.dto.PaperOrderQuery;
import com.mawai.wiibcommon.dto.PaperOrderRequest;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.entity.FuturesFundingPeriod;
import com.mawai.wiibcommon.entity.FuturesPaperOrder;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.TradeFilterDefaults;
import com.mawai.wiibsim.config.TradeFilterRegistry;
import com.mawai.wiibsim.config.TradingConfig;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibsim.mapper.FuturesFundingPeriodMapper;
import com.mawai.wiibsim.mapper.FuturesPaperOrderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * 纸面单：现价按盘口成交、按实际成交价复核止损；限价严格穿过按挂单价成交；止损止盈摸到按盘口吃，同格止损在前；
 * 只认到期之前的行情；满 24 小时准时平或归档；晚太久按 1m K 线补；拿着那段的资金费都有定论才算结果定了；导入老单先补完再落库
 */
class PaperOrderServiceTest {

    private static final String SYMBOL = "BTCUSDT";
    private static final long NOW = 1_797_000_000_000L;
    private static final long DAY = 24 * 3_600_000L;
    private static final long MIN = 60_000L;

    private final FuturesPaperOrderMapper mapper = mock(FuturesPaperOrderMapper.class);
    private final FuturesFundingPeriodMapper periodMapper = mock(FuturesFundingPeriodMapper.class);
    private final PaperOrderIndex index = mock(PaperOrderIndex.class);
    private final Alarms alarms = mock(Alarms.class);
    private final BookFillPricer fillPricer = mock(BookFillPricer.class);
    private final FuturesPrices prices = mock(FuturesPrices.class);
    private final TradeFilterRegistry filters = mock(TradeFilterRegistry.class);
    private final BinanceRestClient rest = mock(BinanceRestClient.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private PaperOrderService service;

    /** 查离结算近不近那句用了 .between()，裸 mock 下要先补期表的表信息 */
    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), FuturesFundingPeriod.class);
    }

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(alarms.isOpen()).thenReturn(true);
        when(filters.allFutures()).thenReturn(Map.of(SYMBOL, TradeFilterDefaults.futures(SYMBOL)));
        doAnswer(inv -> {
            inv.<FuturesPaperOrder>getArgument(0).setId(7L);
            return 1;
        }).when(mapper).insert(any(FuturesPaperOrder.class));
        service = new PaperOrderService(mapper, periodMapper, index, alarms, fillPricer,
                prices, filters, new TradingConfig(), rest, new TradeWatermark(), mock(TraderSymbolService.class),
                redis, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        service.nowMs = () -> NOW;
    }

    private static BigDecimal d(String v) {
        return new BigDecimal(v);
    }

    private static PaperOrderRequest request(String side, String limit, String stop, String target) {
        return new PaperOrderRequest("shadow-1", SYMBOL, side, d("1"), limit == null ? null : d(limit), d(stop), d(target));
    }

    private static FuturesPaperOrder order(String status, String side, String limit, String stop, String target) {
        FuturesPaperOrder o = new FuturesPaperOrder();
        o.setId(7L);
        o.setClientKey("shadow-1");
        o.setSymbol(SYMBOL);
        o.setSide(side);
        o.setQuantity(d("1"));
        o.setLimitPrice(limit == null ? null : d(limit));
        o.setStopPrice(d(stop));
        o.setTargetPrice(d(target));
        o.setStatus(status);
        o.setCreatedAtMs(1_000L);
        o.setExpireAtMs(1_000L + DAY);
        o.setFundingTotal(BigDecimal.ZERO);
        o.setAttempts(0);
        return o;
    }

    private static boolean is(BigDecimal actual, String expected) {
        return actual != null && actual.compareTo(new BigDecimal(expected)) == 0;
    }

    /** from 起每分钟一根，价格都是 flat，overrides 按第几根给最高价、最低价 */
    private static List<KlineBar> bars(long from, int n, String flat, Map<Integer, String[]> overrides) {
        List<KlineBar> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String[] hl = overrides.getOrDefault(i, new String[]{flat, flat});
            long t = from + i * MIN;
            out.add(new KlineBar(t, t + MIN - 1, d(flat), d(hl[0]), d(hl[1]), d(flat), BigDecimal.ONE));
        }
        return out;
    }

    // ==================== 建单 ====================

    @Test
    void 现价入场按盘口成交_吃单费_挂止损止盈_定到期闹钟() {
        when(prices.fresh(SYMBOL)).thenReturn(d("100"));
        when(fillPricer.futures(SYMBOL, true, d("1"), d("100"))).thenReturn(d("100.05"));

        PaperOrderView v = service.create(request("LONG", null, "98", "104"));

        assertThat(v.status()).isEqualTo(FuturesPaperOrder.OPEN);
        assertThat(v.entryPrice()).isEqualByComparingTo("100.05");
        assertThat(v.entryFee()).isEqualByComparingTo("0.04002");
        assertThat(v.filledAtMs()).isEqualTo(NOW);
        assertThat(v.expireAtMs()).isEqualTo(NOW + DAY);
        verify(index).addStops(any());
        verify(alarms).set(eq("paper:7"), eq(NOW + DAY), any());
    }

    /** 标记价 100 时止损 99.82 刚好够远，盘口吃到 99.90 后就不够了：不留单，回成交价 */
    @Test
    void 按实际成交价止损不够远_不留单() {
        when(prices.fresh(SYMBOL)).thenReturn(d("100"));
        when(fillPricer.futures(SYMBOL, true, d("1"), d("100"))).thenReturn(d("99.90"));

        PaperOrderView v = service.create(request("LONG", null, "99.82", "104"));

        assertThat(v.status()).isEqualTo(PaperOrderView.REJECTED);
        assertThat(v.entryPrice()).isEqualByComparingTo("99.90");
        verify(mapper, never()).insert(any(FuturesPaperOrder.class));
    }

    @Test
    void 限价吃不到_挂着() {
        when(prices.fresh(SYMBOL)).thenReturn(d("100"));

        PaperOrderView v = service.create(request("LONG", "95", "93", "100"));

        assertThat(v.status()).isEqualTo(FuturesPaperOrder.PENDING);
        assertThat(v.entryPrice()).isNull();
        verify(index).addLimit(any());
        verify(alarms).set(eq("paper:7"), eq(NOW + DAY), any());
    }

    @Test
    void 幂等键已有_原样返回不重建() {
        when(mapper.selectOne(any())).thenReturn(order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100"));

        PaperOrderView v = service.create(request("LONG", "95", "93", "100"));

        assertThat(v.id()).isEqualTo(7L);
        verify(mapper, never()).insert(any(FuturesPaperOrder.class));
        verifyNoInteractions(fillPricer);
    }

    // ==================== 触发 ====================

    @Test
    void 限价要严格穿过才成交_按挂单价_挂单费() {
        FuturesPaperOrder o = order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100");
        when(index.candidates(eq(SYMBOL), any())).thenReturn(java.util.Set.of(7L));
        when(mapper.selectById(7L)).thenReturn(o);
        when(mapper.casFill(anyLong(), any(), any(), anyBoolean(), anyLong())).thenReturn(1);
        List<PriceTick> ticks = List.of(new PriceTick(d("95"), d("95"), d("95"), 2_000L),
                new PriceTick(d("94.9"), d("94.9"), d("94.9"), 3_000L));

        List<TradeHit> hits = service.hits(SYMBOL, ticks);

        assertThat(hits).singleElement().satisfies(h -> assertThat(h.tick()).isEqualTo(1));
        hits.getFirst().run().run();
        verify(mapper).casFill(eq(7L), argThat(p -> is(p, "95")), argThat(f -> is(f, "0.019")), eq(true), eq(3_000L));
        verify(index).removeLimit(o);
        verify(index).addStops(o);
    }

    @Test
    void 同一格止损目标都碰到算止损_按盘口吃() {
        FuturesPaperOrder o = order(FuturesPaperOrder.OPEN, "LONG", null, "98", "104");
        o.setFilledAtMs(1_000L);
        when(index.candidates(eq(SYMBOL), any())).thenReturn(java.util.Set.of(7L));
        when(mapper.selectById(7L)).thenReturn(o);
        when(fillPricer.futures(SYMBOL, false, d("1"), d("98"), 2_000L)).thenReturn(d("97.9"));
        when(mapper.casClose(anyLong(), anyString(), any(), any(), anyLong())).thenReturn(1);

        List<TradeHit> hits = service.hits(SYMBOL, List.of(new PriceTick(d("100"), d("97"), d("105"), 2_000L)));

        assertThat(hits).singleElement().satisfies(h -> assertThat(h.stopLoss()).isTrue());
        hits.getFirst().run().run();
        verify(mapper).casClose(eq(7L), eq(FuturesPaperOrder.OUTCOME_STOP), argThat(p -> is(p, "97.9")),
                argThat(f -> is(f, "0.03916")), eq(2_000L));
        verify(alarms).cancel("paper:7");
    }

    @Test
    void 到期之后的行情不算() {
        FuturesPaperOrder o = order(FuturesPaperOrder.OPEN, "LONG", null, "98", "104");
        o.setFilledAtMs(1_000L);
        when(index.candidates(eq(SYMBOL), any())).thenReturn(java.util.Set.of(7L));
        when(mapper.selectById(7L)).thenReturn(o);

        assertThat(service.hits(SYMBOL, List.of(new PriceTick(d("105"), d("105"), d("105"), o.getExpireAtMs())))).isEmpty();
    }

    // ==================== 满 24 小时 ====================

    @Test
    void 准点到期_拿着的按盘口市价平_记到期时刻() {
        FuturesPaperOrder o = order(FuturesPaperOrder.OPEN, "LONG", null, "98", "104");
        o.setFilledAtMs(1_000L);
        long t = o.getExpireAtMs();
        service.nowMs = () -> t + 100;
        when(mapper.selectById(7L)).thenReturn(o);
        when(prices.latest(SYMBOL)).thenReturn(d("101"));
        when(fillPricer.futures(SYMBOL, false, d("1"), d("101"))).thenReturn(d("100.9"));
        when(mapper.casClose(anyLong(), anyString(), any(), any(), anyLong())).thenReturn(1);

        service.expire(7L);

        verify(mapper).casClose(eq(7L), eq(FuturesPaperOrder.OUTCOME_EXPIRED), argThat(p -> is(p, "100.9")), any(), eq(t));
        verify(index).removeStops(o);
    }

    @Test
    void 准点到期_挂着的归档没成交() {
        FuturesPaperOrder o = order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100");
        long t = o.getExpireAtMs();
        service.nowMs = () -> t + 100;
        when(mapper.selectById(7L)).thenReturn(o);
        when(mapper.casUnfilled(7L, t)).thenReturn(1);

        service.expire(7L);

        verify(mapper).casUnfilled(7L, t);
        verify(index).removeLimit(o);
    }

    /** 要归档时它刚被到期前的成交穿过（改没成交没改成）：重读出来已经拿着，接着按盘口市价平 */
    @Test
    void 准点到期_挂着的刚被穿过_接着按拿着的平() {
        FuturesPaperOrder pending = order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100");
        FuturesPaperOrder filled = order(FuturesPaperOrder.OPEN, "LONG", "95", "93", "100");
        filled.setFilledAtMs(pending.getExpireAtMs() - 1);
        long t = pending.getExpireAtMs();
        service.nowMs = () -> t + 100;
        when(mapper.selectById(7L)).thenReturn(pending, pending, filled);
        when(prices.latest(SYMBOL)).thenReturn(d("96"));
        when(fillPricer.futures(SYMBOL, false, d("1"), d("96"))).thenReturn(d("95.9"));
        when(mapper.casClose(anyLong(), anyString(), any(), any(), anyLong())).thenReturn(1);

        service.expire(7L);

        verify(mapper).casClose(eq(7L), eq(FuturesPaperOrder.OUTCOME_EXPIRED), argThat(p -> is(p, "95.9")), any(), eq(t));
        verify(index, never()).removeLimit(any());
    }

    /** sim 停了一会儿，过点 5 分钟才处理：按 1m K 线补，挂着的先被穿过成交，后面碰到止损 */
    @Test
    void 过点太久_按K线补_挂着的先成交再碰止损() {
        FuturesPaperOrder o = order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100");
        long t = o.getExpireAtMs();
        service.nowMs = () -> t + 5 * MIN;
        when(mapper.selectById(7L)).thenReturn(o);
        long first = 0L;
        int n = (int) ((t - 1) / MIN + 1);
        when(rest.futuresBars1m(eq(SYMBOL), anyLong(), anyLong()))
                .thenReturn(bars(first, n, "96", Map.of(10, new String[]{"96", "94.5"}, 20, new String[]{"96", "92"})));
        when(mapper.casFill(anyLong(), any(), any(), anyBoolean(), anyLong())).thenReturn(1);
        when(mapper.casClose(anyLong(), anyString(), any(), any(), anyLong())).thenReturn(1);

        service.expire(7L);

        verify(mapper).casFill(eq(7L), argThat(p -> is(p, "95")), any(), eq(true), eq(10 * MIN));
        verify(mapper).casClose(eq(7L), eq(FuturesPaperOrder.OUTCOME_STOP), argThat(p -> is(p, "93")), any(), eq(20 * MIN));
    }

    @Test
    void 过点太久_K线拉不齐_过一分钟再来() {
        FuturesPaperOrder o = order(FuturesPaperOrder.OPEN, "LONG", null, "98", "104");
        o.setFilledAtMs(1_000L);
        long t = o.getExpireAtMs();
        service.nowMs = () -> t + 5 * MIN;
        when(mapper.selectById(7L)).thenReturn(o);
        when(rest.futuresBars1m(eq(SYMBOL), anyLong(), anyLong())).thenReturn(List.of());
        when(mapper.incAttempts(7L)).thenReturn(1);

        service.expire(7L);

        verify(alarms).set(eq("paper:7"), eq(t + 6 * MIN), any());
        verify(mapper, never()).casClose(anyLong(), anyString(), any(), any(), anyLong());
    }

    /** 补的时候成交流抢先把它成交了（记成交没改成）：不往下记，5 秒后按库里的现状再来 */
    @Test
    void 过点太久_落库被成交流抢先_过一会儿再来() {
        FuturesPaperOrder o = order(FuturesPaperOrder.PENDING, "LONG", "95", "93", "100");
        long t = o.getExpireAtMs();
        service.nowMs = () -> t + 5 * MIN;
        when(mapper.selectById(7L)).thenReturn(o);
        int n = (int) ((t - 1) / MIN + 1);
        when(rest.futuresBars1m(eq(SYMBOL), anyLong(), anyLong()))
                .thenReturn(bars(0L, n, "96", Map.of(10, new String[]{"96", "94.5"})));

        service.expire(7L);

        verify(mapper, never()).casClose(anyLong(), anyString(), any(), any(), anyLong());
        verify(alarms).set(eq("paper:7"), eq(t + 5 * MIN + 5_000L), any());
    }

    // ==================== 走 K 线 ====================

    /** 空单挂 105：第 1 根穿过成交，同一根也摸到了目标 100，那一根不看目标；后面没碰到，到期按最后一根收盘平 */
    @Test
    void 走K线_成交那根不看目标_走到到期按最后一根收盘平() {
        FuturesPaperOrder o = order(FuturesPaperOrder.PENDING, "SHORT", "105", "108", "100");
        o.setCreatedAtMs(0L);
        o.setExpireAtMs(3 * MIN);
        List<KlineBar> bars = bars(0L, 3, "103", Map.of(0, new String[]{"104", "103"}, 1, new String[]{"106", "99"}));

        service.walk(o, bars, 0L, 3 * MIN);

        assertThat(o.getStatus()).isEqualTo(FuturesPaperOrder.CLOSED);
        assertThat(o.getOutcome()).isEqualTo(FuturesPaperOrder.OUTCOME_EXPIRED);
        assertThat(o.getEntryPrice()).isEqualByComparingTo("105");
        assertThat(o.getExitPrice()).isEqualByComparingTo("103");
        assertThat(o.getClosedAtMs()).isEqualTo(3 * MIN);
    }

    /** 到期在第 1 根中间：这一根跌破止损 98 的行情可能在到期之后，不拿它判，按它的开盘价平 */
    @Test
    void 走K线_横跨到期那根不判_按它开盘价平() {
        FuturesPaperOrder o = order(FuturesPaperOrder.OPEN, "LONG", null, "98", "104");
        o.setCreatedAtMs(0L);
        o.setFilledAtMs(0L);
        o.setExpireAtMs(MIN + 30_000L);
        List<KlineBar> bars = List.of(
                new KlineBar(0L, MIN - 1, d("100"), d("101"), d("99"), d("100.5"), BigDecimal.ONE),
                new KlineBar(MIN, 2 * MIN - 1, d("100.4"), d("101"), d("97"), d("97.5"), BigDecimal.ONE));

        service.walk(o, bars, 0L, o.getExpireAtMs());

        assertThat(o.getOutcome()).isEqualTo(FuturesPaperOrder.OUTCOME_EXPIRED);
        assertThat(o.getExitPrice()).isEqualByComparingTo("100.4");
    }

    // ==================== 查询 ====================

    /** 结束了还不算定：拿着的那段里这个币还有没定论的期（库里只捞没定论的），资金费还会变；平仓那一刻的期不算拿着 */
    @Test
    void 查询_拿着那段里还有没定论的期_结果不算定() {
        FuturesPaperOrder o = order(FuturesPaperOrder.CLOSED, "LONG", null, "98", "104");
        o.setFilledAtMs(1_000L);
        o.setClosedAtMs(1_000L + 3_600_000L);
        when(mapper.selectByIds(List.of(7L))).thenReturn(List.of(o));
        FuturesFundingPeriod p = new FuturesFundingPeriod();
        p.setSymbol(SYMBOL);
        p.setFundingTime(o.getClosedAtMs() - 1);
        when(periodMapper.selectList(any())).thenReturn(List.of(p));
        PaperOrderQuery q = new PaperOrderQuery(List.of(7L), null);

        assertThat(service.query(q)).singleElement().satisfies(v -> assertThat(v.settled()).isFalse());
        p.setFundingTime(o.getClosedAtMs());
        assertThat(service.query(q)).singleElement().satisfies(v -> assertThat(v.settled()).isTrue());
    }

    // ==================== 导入老影子单 ====================

    @Test
    void 导入_K线不齐整个失败_不落库() {
        long created = NOW - 2 * 3_600_000L;
        when(rest.futuresBars1m(eq(SYMBOL), anyLong(), anyLong()))
                .thenReturn(bars(created - created % MIN, 3, "100", Map.of()));

        assertThatThrownBy(() -> service.importLegacy(new PaperOrderImport("legacy-shadow-1", SYMBOL, "LONG", null,
                d("98"), d("104"), created, created + DAY, FuturesPaperOrder.OPEN, d("100"), created, created)))
                .isInstanceOf(BizException.class);
        verify(mapper, never()).insert(any(FuturesPaperOrder.class));
    }

    /**
     * 名义数量按最小名义额：BTC 价 100、步长 0.001、最小 50 USDT → 0.5。
     * 成交以来的资金费按结算记录补：成交前那一期不算，成交后那一期 100 × 0.5 × 0.0004 = 0.02（多头付）
     */
    @Test
    void 导入_补完还活着的挂索引定闹钟_名义数量_补成交以来的资金费() {
        long created = NOW - 2 * 3_600_000L;
        long from = created - created % MIN;
        int n = (int) ((NOW - 1 - from) / MIN + 1);
        when(rest.futuresBars1m(eq(SYMBOL), anyLong(), anyLong())).thenReturn(bars(from, n, "100", Map.of()));
        long settled = from + 60 * MIN;
        when(rest.fundingRecords(eq(SYMBOL), anyLong(), anyLong())).thenReturn(List.of(
                new BinanceRestClient.FundingRecord(from - 60 * MIN + 3, d("0.0004"), d("100")),
                new BinanceRestClient.FundingRecord(settled + 3, d("0.0004"), d("100"))));

        PaperOrderView v = service.importLegacy(new PaperOrderImport("legacy-shadow-1", SYMBOL, "LONG", null,
                d("98"), d("104"), created, created + DAY, FuturesPaperOrder.OPEN, d("100"), created, created));

        assertThat(v.status()).isEqualTo(FuturesPaperOrder.OPEN);
        assertThat(v.quantity()).isEqualByComparingTo("0.5");
        assertThat(v.fundingTotal()).isEqualByComparingTo("0.02");
        verify(index).addStops(any());
        verify(alarms).set(eq("paper:7"), eq(created + DAY), any());

        // 同样一张，赶上离结算不到 2 分钟：不导，等下次
        when(mapper.selectOne(any())).thenReturn(null);
        when(periodMapper.selectCount(any())).thenReturn(1L);
        assertThatThrownBy(() -> service.importLegacy(new PaperOrderImport("legacy-shadow-2", SYMBOL, "LONG", null,
                d("98"), d("104"), created, created + DAY, FuturesPaperOrder.OPEN, d("100"), created, created)))
                .isInstanceOfSatisfying(BizException.class, e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.PAPER_IMPORT_NEAR_FUNDING));
        verify(mapper).insert(any(FuturesPaperOrder.class));
    }
}
