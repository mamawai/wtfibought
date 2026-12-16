package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 影子单：写得全不全怎么查；结果从 sim 的纸面单同步回来、算 R 和钱；建单结果不明的怎么收尾；进过每日反思的怎么取、怎么记
 */
class TraderShadowStoreTest {

    private static final PromptCatalog PROMPTS = new PromptCatalog();
    /** 记下的时刻：很久以前，早就到期了 */
    private static final long PLACED = 1785171630000L;
    private static final long EXPIRES = PLACED + TraderShadowStore.LIFE_MS;
    /** 纸面单平掉的时刻 */
    private static final long CLOSED = PLACED + 2 * 3_600_000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderShadow.class);
    }

    private final AiTraderShadowMapper mapper = mock(AiTraderShadowMapper.class);
    private final SimTradeClient sim = mock(SimTradeClient.class);
    private final TraderShadowStore store = new TraderShadowStore(mapper, sim);

    /** 一张早就记下的多单影子单，数量 2，按现价 100 进、止损 98、目标 104 */
    private static AiTraderShadow shadow() {
        AiTraderShadow s = new AiTraderShadow();
        s.setId(12L);
        s.setSymbol("ZECUSDT");
        s.setSide("LONG");
        s.setQuantity(new BigDecimal("2"));
        s.setEntryPrice(new BigDecimal("100"));
        s.setStopPrice(new BigDecimal("98"));
        s.setTargetPrice(new BigDecimal("104"));
        s.setPlacedAt(PLACED);
        s.setExpiresAt(EXPIRES);
        s.setStatus(AiTraderShadow.STATUS_OPEN);
        return s;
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

    /** sim 回的纸面单：多 2 个，100.05 进、103.9 到目标平 */
    private static PaperOrderView paper(boolean settled) {
        return new PaperOrderView(55L, "shadow-12", "ZECUSDT", "LONG", new BigDecimal("2"), null, new BigDecimal("98"),
                new BigDecimal("104"), "CLOSED", "TARGET", PLACED, EXPIRES, new BigDecimal("100.05"), new BigDecimal("0.08004"),
                PLACED, new BigDecimal("103.9"), new BigDecimal("0.08312"), CLOSED, new BigDecimal("0.04"), settled);
    }

    /**
     * 同步：结束了但资金费还在等的，只换上实际入场价；结束而且收完了，抄结果、算 R 和钱。
     * 手续费 0.08004 + 0.08312、资金费 0.04：净 7.49684，1R = 2.05 × 2 = 4.1 → 1.83R
     */
    @Test
    void syncCopiesTheResultOnlyOnceSettled() {
        AiTraderShadow s = shadow();
        s.setPaperOrderId(55L);
        when(mapper.selectList(any())).thenReturn(List.of(s));
        when(sim.queryPaperOrders(any())).thenReturn(List.of(paper(false)));

        store.list(7L, 2);
        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_OPEN);
        assertThat(s.getEntryPrice()).isEqualByComparingTo("100.05");

        when(sim.queryPaperOrders(any())).thenReturn(List.of(paper(true)));
        store.list(7L, 2);
        assertThat(s.getStatus()).isEqualTo(AiTraderShadow.STATUS_SETTLED);
        assertThat(s.getOutcome()).isEqualTo(AiTraderShadow.OUTCOME_TARGET);
        assertThat(s.getExitPrice()).isEqualByComparingTo("103.9");
        assertThat(s.getFunding()).isEqualByComparingTo("0.04");
        assertThat(s.getPnl()).isEqualByComparingTo("7.49684");
        assertThat(s.getR()).isEqualByComparingTo("1.83");
        assertThat(s.getSettledAt()).isEqualTo(CLOSED);
    }

    /** 建单结果不明的：按键去 sim 问，查不到、而且已经过了一会儿，当没建成删掉 */
    @Test
    void unknownCreateIsDroppedWhenSimNeverHadIt() {
        when(mapper.selectList(any())).thenReturn(List.of(shadow()));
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
