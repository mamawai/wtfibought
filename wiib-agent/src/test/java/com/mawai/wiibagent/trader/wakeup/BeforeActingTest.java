package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.DecisionText.View;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;

/** 动手前对照：先前写的、这一轮写的和现在的账户摆在一起，一个币一段，没得对照的不列 */
@InLang(AgentLang.ZH)
class BeforeActingTest {

    private static final Set<String> COINS = Set.of("BTCUSDT", "ETHUSDT", "SOLUSDT", "ZECUSDT");

    /** BTC 照着 beta 12-22 23:00 那一轮：两小时前看跌、按突破开的空，这一轮改成不确定，有一档止盈落在它写的区间外面 */
    private final Map<String, View> now = Map.of(
            "BTCUSDT", new View("UNSURE", "DOWN", "RANGING", new BigDecimal("44900"), new BigDecimal("45900"), "没站回去"),
            "ETHUSDT", new View("UP", "UP", "RANGING", new BigDecimal("2.9"), new BigDecimal("3.1"), null),
            "ZECUSDT", new View("DOWN", "DOWN", "TRENDING", null, null, null));
    private final Map<String, BigDecimal> marks = Map.of("BTCUSDT", new BigDecimal("45457.28000000"), "ETHUSDT", new BigDecimal("3000"));
    private final JsonNode account = MAPPER.readTree("""
            {"positions":[
              {"positionId":2905,"symbol":"BTCUSDT","side":"SHORT","quantity":1.50000000,"takeProfits":[{"price":45100},{"price":44520}]},
              {"positionId":2887,"symbol":"SOLUSDT","side":"LONG","quantity":10},
              {"positionId":2902,"symbol":"ZECUSDT","side":"SHORT","quantity":60}],
             "pendingOrders":[{"orderId":4}]}""");

    private static BeforeActing.Said said(AgentLang lang, String waiting) {
        AiTraderPlan plan = new AiTraderPlan();
        plan.setSymbol("BTCUSDT");
        plan.setSide("SHORT");
        // 挂得早的那一档后成交，仓位是另一档开出来的；后来又加过一次。4 号还挂着，5 号是这一轮第一段里撤掉的，账户里已经没有它
        PlanEntry first = rung(2, "21:03:55", "21:03:57", "BREAKOUT", "DOWN", "RANGING");
        first.setSignalsUsed("45,180 lost,\nbids pulled");
        PlanEntry.save(plan, List.of(rung(1, "21:03:50", "22:01:00", "PULLBACK", "DOWN", "RANGING"), first,
                rung(3, "22:05:00", "22:05:01", "TREND_FOLLOW", null, "TRENDING"), rung(4, "22:40:00", null, "RANGE", "UP", "RANGING"),
                rung(5, "22:50:00", null, "NEWS", "UP", "UNSURE")));
        AiTraderPlan old = new AiTraderPlan();
        old.setSymbol("SOLUSDT");
        old.setSide("LONG");
        PlanEntry.save(old, List.of(rung(6, "17:04:58", "17:05:00", null, null, null)));
        // 没记定下那一刻的，按写下的时刻排
        AiTraderView late = view(null, "DOWN");
        late.setWrittenAt(at("21:05:00"));
        return new BeforeActing.Said(Map.of("BTCUSDT", new WakeObservation.Segment(at("22:00:00"), lang, waiting)),
                List.of(view("09:00:00", "UP"), view("13:26:00", "DOWN"), view("16:39:00", "UNSURE"), late, view("22:30:00", "UP")),
                List.of(position(2905, "BTCUSDT", "SHORT", "21:03:57"), position(2887, "SOLUSDT", "LONG", "17:05:00")),
                List.of(plan, old));
    }

    /**
     * 等待分了几行写的压成一行，空行后面的话不算；下单时写的看单子上记的，加仓那一轮没读到 4h 看法；看法从 8 小时前在用的那个写起。
     * SOL 是老计划，单子上没记下单时写的，没得对照；ETH 的区间写成了几千美元一个单位，离现价太远，按没读到；
     * ZEC 的仓位是这一轮进行中才成交的，也没得对照
     */
    @Test
    void 先前写的和现在的摆在一起() {
        String text = BeforeActing.text(COINS, said(AgentLang.ZH, "判断：回吐\n等待：1）跌破 45,000\n2）站上 45,680 就平\n\n以上。"),
                now, marks, account, at("23:02:00"));

        assertThat(text).isEqualTo("""
                【动手前对照】（代码列出，只列事实）
                现在拿着：BTCUSDT SHORT 1.5 / SOLUSDT LONG 10 / ZECUSDT SHORT 60
                [BTCUSDT] 现价 45457.28
                - 你上次写的等待（12-22 22:00 那一轮）：1）跌破 45,000 2）站上 45,680 就平
                - 你这一轮写的震荡区间 44900-45900，现价在 56% 的位置（下沿 0%，上沿 100%）
                - SHORT 仓位是 12-22 21:03 下的单，那时你写的是 4h 看跌、行情 震荡、论点 BREAKOUT「45,180 lost, bids pulled」；\
                最近一次加仓是 12-22 22:05 下的单，那时写的是 4h 没写、行情 单边、论点 TREND_FOLLOW；这一轮写的是 4h 不确定、行情 震荡
                - SHORT 仓位的各档止盈和你写的区间：45100 在里面 / 44520 在外面
                - 还挂着的 SHORT 入场单是 12-22 22:40 下的单，那时你写的是 4h 看涨、行情 震荡、论点 RANGE；这一轮写的是 4h 不确定、行情 震荡
                - 近 8 小时的 4h 看法：看跌→不确定（12-22 16:39）→看跌（12-22 21:05）→看涨（12-22 22:30）→不确定（这一轮）
                [ETHUSDT] 现价 3000
                - 你这一轮写的是震荡，没读到区间的上下沿
                """);
        PromptI18nAssertions.assertNoCjk("英文动手前对照", en(() -> BeforeActing.text(COINS,
                said(AgentLang.EN, "Judgement: fading\nWaiting: below 45,000"), now, marks, account, at("23:02:00"))));
    }

    /** 本局第一轮：什么都没说过、没拿着，写的也不是震荡，整块没有；等待写了「无」的也不列 */
    @Test
    void 没得对照就整块没有() {
        BeforeActing.Said nothing = new BeforeActing.Said(Map.of("ZECUSDT",
                new WakeObservation.Segment(at("22:00:00"), AgentLang.ZH, "判断：观望\n等待：无。")), List.of(), List.of(), List.of());

        assertThat(BeforeActing.text(Set.of("ZECUSDT"), nothing, now, marks, MAPPER.createObjectNode(), at("23:02:00"))).isEmpty();
    }

    /** 12-22 这一天的时刻 */
    private static long at(String time) {
        return LocalDateTime.parse("2026-12-22T" + time).atZone(SGT.ZONE).toInstant().toEpochMilli();
    }

    private static AiTraderView view(String decided, String dir4h) {
        AiTraderView v = new AiTraderView();
        v.setSymbol("BTCUSDT");
        v.setDecidedAt(decided == null ? null : at(decided));
        v.setDir4h(dir4h);
        return v;
    }

    private static FuturesPositionDTO position(long id, String symbol, String side, String opened) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(id);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setCreatedAt(DbTime.localOf(at(opened)));
        return p;
    }

    /** filled 为 null 是还挂着 */
    private static PlanEntry rung(long orderId, String placed, String filled, String playType, String dir4h, String marketState) {
        PlanEntry e = new PlanEntry();
        e.setOrderId(orderId);
        e.setPlacedAt(at(placed));
        e.setClosedAt(filled == null ? null : at(filled));
        e.setStatus(filled == null ? "PENDING" : "FILLED");
        e.setPlayType(playType);
        e.setDir4h(dir4h);
        e.setMarketState(marketState);
        return e;
    }
}
