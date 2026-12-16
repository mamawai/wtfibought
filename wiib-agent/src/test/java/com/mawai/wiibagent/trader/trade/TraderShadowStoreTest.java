package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibcommon.dto.PaperOrderImport;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 影子单：写得全不全怎么查；结果从 sim 的纸面单同步回来、算 R 和钱；老单怎么就地转成纸面单、补资金费；
 * 老单按 5m K 线怎么走（只剩转换用）
 */
class TraderShadowStoreTest {

    private static final PromptCatalog PROMPTS = new PromptCatalog();
    private static final long BAR = 300_000L;
    /** 记下的时刻：很久以前某根 5m 开盘后 30 秒，早就到期了 */
    private static final long PLACED = 1785171600000L + 30_000L;
    /** 记下之后的第一根 5m */
    private static final long FIRST = 1785171600000L + BAR;
    private static final long EXPIRES = PLACED + TraderShadowStore.LIFE_MS;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderShadow.class);
    }

    private final AiTraderShadowMapper mapper = mock(AiTraderShadowMapper.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final SimTradeClient sim = mock(SimTradeClient.class);
    private final BinanceRestClient rest = mock(BinanceRestClient.class);
    private final TraderShadowStore store = new TraderShadowStore(mapper, historyStore, sim, rest);

    /** 一张早就到期的影子单 */
    private static AiTraderShadow shadow(String side, String limit, String entry, String stop, String target) {
        AiTraderShadow s = new AiTraderShadow();
        s.setId(12L);
        s.setSymbol("ZECUSDT");
        s.setSide(side);
        s.setLimitPrice(limit == null ? null : new BigDecimal(limit));
        s.setEntryPrice(new BigDecimal(entry));
        s.setStopPrice(new BigDecimal(stop));
        s.setTargetPrice(new BigDecimal(target));
        s.setPlacedAt(PLACED);
        s.setExpiresAt(EXPIRES);
        s.setStatus(AiTraderShadow.STATUS_OPEN);
        return s;
    }

    /** 同一张单子，改成刚刚才记下的：离到期还有 24 小时 */
    private static AiTraderShadow justPlaced(AiTraderShadow s) {
        s.setPlacedAt(System.currentTimeMillis());
        s.setExpiresAt(s.getPlacedAt() + TraderShadowStore.LIFE_MS);
        return s;
    }

    /** 第 n 根（从记下之后的第一根数起） */
    private static KlineBar bar(int n, String high, String low, String close) {
        long open = FIRST + n * BAR;
        return new KlineBar(open, open + BAR - 1, new BigDecimal(close), new BigDecimal(high), new BigDecimal(low),
                new BigDecimal(close), BigDecimal.ONE);
    }

    /** 前面几根照给，后面补到收盘不晚于到期时刻的最后一根（第 286 根），补的那些高低收都是 price */
    private static List<KlineBar> fullDay(String price, KlineBar... head) {
        List<KlineBar> out = new ArrayList<>(List.of(head));
        for (int n = head.length; n <= 286; n++) {
            out.add(bar(n, price, price, price));
        }
        return out;
    }

    private static TraderShadowStore.Spec spec(String side, String qty, String limit, String stop, String target, String whyNot) {
        return new TraderShadowStore.Spec("ZECUSDT", side, qty == null ? null : new BigDecimal(qty),
                limit == null ? null : new BigDecimal(limit), stop == null ? null : new BigDecimal(stop),
                target == null ? null : new BigDecimal(target), whyNot, null);
    }

    private static TraderShadowStore.Spec spec(String side, String limit, String stop, String target, String whyNot) {
        return spec(side, "1", limit, stop, target, whyNot);
    }

    /**
     * 写得全不全：方向、止损、目标、为什么不做；数量同真单（正数、步长、最小名义额）；限价不能当场成交；
     * 止损和目标各在该在的一侧；止损离入场价不小于来回手续费的 2 倍
     */
    @Test
    void validateChecksTheOrderIsComplete() {
        BigDecimal mark = new BigDecimal("700");
        // ZEC 步长 0.001、最小名义额 5 USDT
        assertThat(TraderShadowStore.validate(spec("SHORT", null, null, "720", "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("正数");
        assertThat(TraderShadowStore.validate(spec("SHORT", "0.0015", null, "720", "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("0.001");
        assertThat(TraderShadowStore.validate(spec("SHORT", "0.001", null, "720", "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("0.7 USDT");
        assertThat(TraderShadowStore.validate(spec("SHORT", null, "720", "680", "守规矩不追空"), mark, PROMPTS, AgentLang.ZH)).isNull();
        assertThat(TraderShadowStore.validate(spec("SHORT", "710", "730", "690", "等反抽"), mark, PROMPTS, AgentLang.ZH)).isNull();
        // 现价 100010 进的多单止损 100000：来回手续费 100010×0.0004 + 100000×0.0004 = 80.004，2 倍 160.008，给的只有 10
        assertThat(TraderShadowStore.validate(spec("LONG", null, "100000", "102000", "x"), new BigDecimal("100010"), PROMPTS, AgentLang.ZH))
                .isEqualTo("止损离入场参照价 100010 只有 10：影子单的止损离入场价不能小于来回手续费的 2 倍，这一张至少要 160.1");
        // 限价入场按 maker：100000×0.0002 + 99880×0.0004 = 59.952，2 倍 119.904，给的 120 够了
        assertThat(TraderShadowStore.validate(spec("LONG", "100000", "99880", "102000", "x"), new BigDecimal("100500"), PROMPTS, AgentLang.ZH)).isNull();
        assertThat(TraderShadowStore.validate(spec("BUY", null, "720", "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("LONG");
        assertThat(TraderShadowStore.validate(spec("SHORT", null, null, "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("止损");
        // 空单目标填 0 也在入场价下方，照样要拒
        assertThat(TraderShadowStore.validate(spec("SHORT", null, "720", "0", "x"), mark, PROMPTS, AgentLang.ZH)).contains("targetPrice");
        assertThat(TraderShadowStore.validate(spec("SHORT", null, "720", "680", " "), mark, PROMPTS, AgentLang.ZH)).contains("whyNot");
        // 空单限价不高于现价：记下去当场就成交
        assertThat(TraderShadowStore.validate(spec("SHORT", "699", "720", "680", "x"), mark, PROMPTS, AgentLang.ZH)).contains("699");
        // 止损、目标按入场参照价看：限价 710 的空单，止损 705 在错的一侧，目标 715 也在错的一侧
        assertThat(TraderShadowStore.validate(spec("SHORT", "710", "705", "690", "x"), mark, PROMPTS, AgentLang.ZH)).contains("710");
        assertThat(TraderShadowStore.validate(spec("SHORT", "710", "730", "715", "x"), mark, PROMPTS, AgentLang.ZH)).contains("SHORT");
    }

    /**
     * 按现价入场的空单：709.87 进、止损 733.5、目标 688.85。最低到 688.97 没碰到目标，之后碰到止损。
     * 结果 −1R 再扣两头手续费 = −1.02R；出结果的时刻是碰到止损那根的收盘
     */
    @Test
    void stopReachedFirst() {
        AiTraderShadow s = shadow("SHORT", null, "709.87", "733.5", "688.85");

        assertThat(TraderShadowStore.walk(s, List.of(bar(0, "715", "700", "705"), bar(1, "706", "688.97", "695"),
                bar(2, "734", "694", "733"))).done()).isTrue();

        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_SETTLED);
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_STOP);
        assertThat(s.getExitPrice()).isEqualByComparingTo("733.5");
        assertThat(s.getR()).isEqualByComparingTo("-1.02");
        assertThat(s.getSettledAt()).isEqualTo(FIRST + 3 * BAR);
    }

    /** 同一根里止损和目标都碰到，算止损 */
    @Test
    void sameBarReachingBothCountsAsStop() {
        AiTraderShadow s = shadow("LONG", null, "100", "98", "104");

        TraderShadowStore.walk(s, List.of(bar(0, "105", "97", "101")));

        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_STOP);
    }

    /** 多单先到目标：100 进、止损 98、目标 104，+2R 扣两头手续费 = +1.96R */
    @Test
    void targetReachedFirst() {
        AiTraderShadow s = shadow("LONG", null, "100", "98", "104");

        TraderShadowStore.walk(s, List.of(bar(0, "101", "99", "100.5"), bar(1, "104.2", "100", "104")));

        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_TARGET);
        assertThat(s.getExitPrice()).isEqualByComparingTo("104");
        assertThat(s.getR()).isEqualByComparingTo("1.96");
        assertThat(s.getSettledAt()).isEqualTo(FIRST + 2 * BAR);
    }

    /**
     * 限价多单 100：第一根最低正好 100 不算成交；第二根穿过限价成交，这一根里到过目标也不算；之后没再碰到止损和目标。
     * 没到期不出结果；到期后按最后一根的收盘 101 出：+0.5R 扣手续费（入场按 maker）= +0.47R。最后一根还没入库就是 K 线不全
     */
    @Test
    void limitFillsOnlyWhenCrossedAndExpiresAtTheLastClose() {
        List<KlineBar> bars = fullDay("101", bar(0, "102", "100", "101"), bar(1, "104.5", "99.5", "100.4"), bar(2, "101.5", "100.2", "101"));

        AiTraderShadow fresh = justPlaced(shadow("LONG", "100", "100", "98", "104"));
        assertThat(TraderShadowStore.walk(fresh, bars).done()).isFalse();
        assertThat(fresh.getStatus()).isEqualTo(AiTraderShadow.STATUS_OPEN);

        AiTraderShadow s = shadow("LONG", "100", "100", "98", "104");
        TraderShadowStore.Walked walked = TraderShadowStore.walk(s, bars);
        assertThat(walked.done()).isTrue();
        assertThat(walked.filledAt()).isEqualTo(FIRST + BAR);
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_EXPIRED);
        assertThat(s.getExitPrice()).isEqualByComparingTo("101");
        assertThat(s.getR()).isEqualByComparingTo("0.47");
        assertThat(s.getSettledAt()).isEqualTo(EXPIRES);

        AiTraderShadow tail = shadow("LONG", "100", "100", "98", "104");
        TraderShadowStore.walk(tail, bars.subList(0, bars.size() - 1));
        assertThat(tail.getStatus()).isEqualTo(AiTraderShadow.STATUS_NO_DATA);
    }

    /** 限价一直没成交：到期记没成交，不给结果 */
    @Test
    void limitNeverFilledIsUnfilledAtExpiry() {
        AiTraderShadow s = shadow("LONG", "100", "100", "98", "104");

        TraderShadowStore.walk(s, fullDay("102", bar(0, "103", "100.5", "102")));

        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_UNFILLED);
        assertThat(s.getR()).isNull();
        assertThat(s.getSettledAt()).isEqualTo(EXPIRES);
    }

    /**
     * 只走从第一根起连着的那一段：缺了第 1 根，第 2 根到了目标也不算。没到期先等；到期了还不全记算不出，没有 R。
     * 按现价进的一根 K 线都没有，也是算不出，不是限价没成交
     */
    @Test
    void missingCandleStopsTheWalkAndExpiresAsNoData() {
        List<KlineBar> gapped = List.of(bar(0, "101", "99", "100.5"), bar(2, "104.2", "100", "104"));

        AiTraderShadow fresh = shadow("LONG", null, "100", "98", "104");
        fresh.setExpiresAt(System.currentTimeMillis() + 3_600_000L);
        TraderShadowStore.Walked walked = TraderShadowStore.walk(fresh, gapped);
        assertThat(walked.done()).isFalse();
        // 连着走到第 0 根的收盘为止；按现价进的成交时刻是记下时刻
        assertThat(walked.until()).isEqualTo(FIRST + BAR);
        assertThat(walked.filledAt()).isEqualTo(PLACED);
        assertThat(fresh.getStatus()).isEqualTo(AiTraderShadow.STATUS_OPEN);

        AiTraderShadow s = shadow("LONG", null, "100", "98", "104");
        assertThat(TraderShadowStore.walk(s, gapped).done()).isTrue();
        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_NO_DATA);
        assertThat(s.getOutcome()).isNull();
        assertThat(s.getR()).isNull();
        assertThat(s.getSettledAt()).isEqualTo(EXPIRES);

        AiTraderShadow none = shadow("LONG", null, "100", "98", "104");
        TraderShadowStore.walk(none, List.of());
        assertThat(none.getStatus()).isEqualTo(AiTraderShadow.STATUS_NO_DATA);
    }

    /** sim 回的纸面单 */
    private static PaperOrderView paper(long id, String status, String qty, String entry, String exit,
                                        String entryFee, String exitFee, String funding, boolean settled) {
        return new PaperOrderView(id, "shadow-12", "ZECUSDT", "LONG", new BigDecimal(qty), null, new BigDecimal("98"),
                new BigDecimal("104"), status, "CLOSED".equals(status) ? "TARGET" : null, PLACED, EXPIRES,
                entry == null ? null : new BigDecimal(entry), entryFee == null ? null : new BigDecimal(entryFee), PLACED,
                exit == null ? null : new BigDecimal(exit), exitFee == null ? null : new BigDecimal(exitFee),
                exit == null ? null : FIRST + 7 * BAR, new BigDecimal(funding), settled);
    }

    /**
     * 新单同步：没结束（或结束了资金费还在等）只换上实际入场价；结束而且收完了，抄结果、算 R 和钱。
     * 多 2 个，100.05 进、103.9 出，手续费 0.08004 + 0.08312、资金费 0.04：净 7.49684，1R = 2.05 × 2 = 4.1 → 1.83R
     */
    @Test
    void syncCopiesTheResultOnlyOnceSettled() {
        AiTraderShadow s = shadow("LONG", null, "100", "98", "104");
        s.setQuantity(new BigDecimal("2"));
        s.setPaperOrderId(55L);
        when(mapper.selectList(any())).thenReturn(List.of(s));
        when(sim.queryPaperOrders(any())).thenReturn(List.of(paper(55L, "CLOSED", "2", "100.05", "103.9",
                "0.08004", "0.08312", "0.04", false)));

        store.list(7L, 2);
        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_OPEN);
        assertThat(s.getEntryPrice()).isEqualByComparingTo("100.05");

        when(sim.queryPaperOrders(any())).thenReturn(List.of(paper(55L, "CLOSED", "2", "100.05", "103.9",
                "0.08004", "0.08312", "0.04", true)));
        store.list(7L, 2);
        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_SETTLED);
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_TARGET);
        assertThat(s.getExitPrice()).isEqualByComparingTo("103.9");
        assertThat(s.getFunding()).isEqualByComparingTo("0.04");
        assertThat(s.getPnl()).isEqualByComparingTo("7.49684");
        assertThat(s.getR()).isEqualByComparingTo("1.83");
        assertThat(s.getSettledAt()).isEqualTo(FIRST + 7 * BAR);
    }

    /**
     * 还开着的老单就地转成纸面单：按 5m 走到连着的最后一根（限价 100 在第 1 根穿过成交），
     * 从那根之后导进 sim（成交时刻、入场价带上，键 legacy-shadow-行号），带条件接上；sim 那边还没结束，照旧开着
     */
    @Test
    void openLegacyShadowIsConvertedToAPaperOrder() {
        AiTraderShadow s = justPlaced(shadow("LONG", "100", "100", "98", "104"));
        long first = s.getPlacedAt() - Math.floorMod(s.getPlacedAt(), BAR) + BAR;
        when(mapper.selectOne(any())).thenReturn(s);
        when(mapper.selectById(12L)).thenReturn(s);
        when(historyStore.load(eq("ZECUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(List.of(
                new KlineBar(first, first + BAR - 1, new BigDecimal("101"), new BigDecimal("102"), new BigDecimal("100.5"),
                        new BigDecimal("101"), BigDecimal.ONE),
                new KlineBar(first + BAR, first + 2 * BAR - 1, new BigDecimal("101"), new BigDecimal("101"), new BigDecimal("99.5"),
                        new BigDecimal("100"), BigDecimal.ONE)));
        when(sim.importPaperOrder(any())).thenReturn(paper(66L, "OPEN", "0.008", "100", null, "0.00016", null, "0", false));
        when(mapper.attachPaper(12L, 66L)).thenReturn(1);
        when(sim.queryPaperOrders(any())).thenReturn(List.of(paper(66L, "OPEN", "0.008", "100", null, "0.00016", null, "0", false)));

        assertThat(store.openOne(7L, 2, "ZECUSDT", "LONG")).isSameAs(s);

        ArgumentCaptor<PaperOrderImport> req = ArgumentCaptor.forClass(PaperOrderImport.class);
        verify(sim).importPaperOrder(req.capture());
        assertThat(req.getValue().clientKey()).isEqualTo("legacy-shadow-12");
        assertThat(req.getValue().status()).isEqualTo("OPEN");
        assertThat(req.getValue().filledAtMs()).isEqualTo(first + BAR);
        assertThat(req.getValue().fromMs()).isEqualTo(first + 2 * BAR);
        assertThat(s.getPaperOrderId()).isEqualTo(66L);
        assertThat(s.getQuantity()).isNull();
    }

    /**
     * 已经结束的老单补资金费：按现价 709.87 进的空单，第 3 根碰到止损 733.5；中间那一期费率 0.5%、标记价 710，空头收 3.55。
     * 每单位：价差 −23.63，手续费 0.283948 + 0.2934，资金费 −3.55 → 净 −20.657348，−0.87R（原来 −1.02R）
     */
    @Test
    void settledLegacyShadowGetsItsFundingBackfilled() {
        AiTraderShadow s = shadow("SHORT", null, "709.87", "733.5", "688.85");
        s.setStatus(AiTraderShadow.STATUS_SETTLED);
        s.setOutcome(AiTraderShadow.OUTCOME_STOP);
        s.setExitPrice(new BigDecimal("733.5"));
        s.setR(new BigDecimal("-1.02"));
        s.setSettledAt(FIRST + 3 * BAR);
        when(mapper.selectList(any())).thenReturn(List.of(s));
        when(rest.fundingRecords(eq("ZECUSDT"), eq(PLACED), anyLong())).thenReturn(List.of(
                new BinanceRestClient.FundingRecord(FIRST + BAR + 3, new BigDecimal("0.005"), new BigDecimal("710")),
                new BinanceRestClient.FundingRecord(FIRST + 5 * BAR + 3, new BigDecimal("0.005"), new BigDecimal("710"))));

        store.list(7L, 2);

        assertThat(s.getFunding()).isEqualByComparingTo("-3.55");
        assertThat(s.getR()).isEqualByComparingTo("-0.87");
        verify(mapper).updateById(s);
        verifyNoInteractions(sim);
    }

    /** 建单结果不明的：按键去 sim 问，查不到、而且已经过了一会儿，当没建成删掉 */
    @Test
    void unknownCreateIsDroppedWhenSimNeverHadIt() {
        AiTraderShadow s = shadow("LONG", null, "100", "98", "104");
        s.setQuantity(new BigDecimal("2"));
        when(mapper.selectList(any())).thenReturn(List.of(s));
        when(sim.queryPaperOrders(any())).thenReturn(List.of());

        assertThat(store.list(7L, 2)).isEmpty();
        verify(mapper).deleteById(12L);
    }

    /** 进过每日反思的：只取这一局出了结果、记了篇号的；记篇号按编号写，一张都没有时不发更新 */
    @Test
    @SuppressWarnings("unchecked")
    void reviewedOrdersAreTheSettledOnesStampedWithTheirReview() {
        store.reviewed(7L, 2);
        ArgumentCaptor<LambdaQueryWrapper<AiTraderShadow>> q = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(mapper).selectList(q.capture());
        assertThat(q.getValue().getSqlSegment()).contains("review_id IS NOT NULL");
        assertThat(q.getValue().getParamNameValuePairs().values()).contains(7L, 2, AiTraderShadow.STATUS_SETTLED);

        store.markReviewed(List.of(), 900L);
        verify(mapper, never()).update(any(), any());

        store.markReviewed(List.of(12L, 13L), 900L);
        ArgumentCaptor<LambdaUpdateWrapper<AiTraderShadow>> up = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(mapper).update(isNull(), up.capture());
        assertThat(up.getValue().getSqlSet()).contains("review_id");
        assertThat(up.getValue().getSqlSegment()).contains("id IN");
        assertThat(up.getValue().getParamNameValuePairs().values()).contains(12L, 13L, 900L);
    }
}
