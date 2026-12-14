package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 影子单：写得全不全怎么查，结果怎么按 5m K 线算，同一个币同一个方向开着的那张怎么找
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
    private final TraderShadowStore store = new TraderShadowStore(mapper, historyStore);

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

    private static TraderShadowStore.Spec spec(String side, String limit, String stop, String target, String whyNot) {
        return new TraderShadowStore.Spec("ZECUSDT", side, limit == null ? null : new BigDecimal(limit),
                stop == null ? null : new BigDecimal(stop), target == null ? null : new BigDecimal(target), whyNot, null);
    }

    /** 写得全不全：方向、止损、目标、为什么不做；限价不能当场成交；止损和目标各在该在的一侧 */
    @Test
    void validateChecksTheOrderIsComplete() {
        BigDecimal mark = new BigDecimal("700");
        assertThat(TraderShadowStore.validate(spec("SHORT", null, "720", "680", "守规矩不追空"), mark, PROMPTS, AgentLang.ZH)).isNull();
        assertThat(TraderShadowStore.validate(spec("SHORT", "710", "730", "690", "等反抽"), mark, PROMPTS, AgentLang.ZH)).isNull();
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
                bar(2, "734", "694", "733")))).isTrue();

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
     * 没到期不出结果；到期后按最后一根的收盘 101 出：+0.5R 扣手续费（入场按 maker）= +0.47R
     */
    @Test
    void limitFillsOnlyWhenCrossedAndExpiresAtTheLastClose() {
        List<KlineBar> bars = List.of(bar(0, "102", "100", "101"), bar(1, "104.5", "99.5", "100.4"), bar(2, "101.5", "100.2", "101"));

        AiTraderShadow fresh = justPlaced(shadow("LONG", "100", "100", "98", "104"));
        assertThat(TraderShadowStore.walk(fresh, bars)).isFalse();
        assertThat(fresh.getStatus()).isEqualTo(AiTraderShadow.STATUS_OPEN);

        AiTraderShadow s = shadow("LONG", "100", "100", "98", "104");
        assertThat(TraderShadowStore.walk(s, bars)).isTrue();
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_EXPIRED);
        assertThat(s.getExitPrice()).isEqualByComparingTo("101");
        assertThat(s.getR()).isEqualByComparingTo("0.47");
        assertThat(s.getSettledAt()).isEqualTo(EXPIRES);
    }

    /** 限价一直没成交：到期记没成交，不给结果 */
    @Test
    void limitNeverFilledIsUnfilledAtExpiry() {
        AiTraderShadow s = shadow("LONG", "100", "100", "98", "104");

        TraderShadowStore.walk(s, List.of(bar(0, "103", "100.5", "102")));

        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_UNFILLED);
        assertThat(s.getR()).isNull();
        assertThat(s.getSettledAt()).isEqualTo(EXPIRES);
    }

    /** 找同一个币同一个方向开着的那张：先结算，还没出结果的原样返回；出了结果的落库，返回没有 */
    @Test
    void openOneSettlesBeforeAnswering() {
        AiTraderShadow fresh = justPlaced(shadow("SHORT", null, "709.87", "733.5", "688.85"));
        when(mapper.selectOne(any())).thenReturn(fresh);
        when(historyStore.load(eq("ZECUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(List.of(bar(0, "715", "700", "705")));

        assertThat(store.openOne(7L, 2, "ZECUSDT", "SHORT")).isSameAs(fresh);
        verify(mapper, never()).updateById(any(AiTraderShadow.class));

        AiTraderShadow s = shadow("SHORT", null, "709.87", "733.5", "688.85");
        when(mapper.selectOne(any())).thenReturn(s);
        // 从记下那根的下一根起，到收盘不晚于到期时刻的最后一根
        when(historyStore.load("ZECUSDT", "5m", FIRST, EXPIRES - BAR + 1))
                .thenReturn(List.of(bar(0, "715", "700", "705"), bar(1, "734", "704", "733")));

        assertThat(store.openOne(7L, 2, "ZECUSDT", "SHORT")).isNull();
        verify(mapper).updateById(s);
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_STOP);
    }
}
