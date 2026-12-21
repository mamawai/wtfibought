package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.FuturesTakeProfit;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 整理记忆的素材组装单测：事实表、影子单、行情、盯盘布防、现在的记忆全是代码算的，数字必须对——模型只许复述，代码错一位就是记忆造假。
 * 这一批单子：计划正好绑着、已归档、主人没标不算数、还没在整理记忆时看过、平仓不晚于窗口右端
 */
class ReviewMaterialAssemblerTest {

    /** 窗口起点：某个整日边界；窗口 = (FROM, TO]，一天 */
    private static final long FROM = 1785110400000L;
    private static final long TO = FROM + 86_400_000L;
    private static final long H = 3600_000L;
    private static final long M5 = 300_000L;
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(SGT.ZONE);
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(SGT.ZONE);

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderReminder.class);
    }

    private final PromptCatalog prompts = new PromptCatalog();
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);
    private final TraderWatchStore watchStore = mock(TraderWatchStore.class);
    private final CaseFileBuilder caseFiles = new CaseFileBuilder(historyStore);
    /** 这一局的影子单；不设就是一张都没有 */
    private final TraderShadowStore shadowStore = mock(TraderShadowStore.class);
    /** 现在的记忆；不设就是一条都没有 */
    private final AiTraderReminderMapper reminderMapper = mock(AiTraderReminderMapper.class);

    /** 看法对账块另有 TraderViewsTest，这里不看 */
    private final ReviewMaterialAssembler assembler = new ReviewMaterialAssembler(
            decisionMapper, planMapper, simTradeClient, prompts, caseFiles, new CaseFileRenderer(prompts), watchStore,
            new DecisionText(prompts), new WatchRounds(decisionMapper), mock(TraderViews.class), shadowStore,
            new TraderReminders(reminderMapper, mock(AiTraderMapper.class), prompts));

    private AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        return t;
    }

    private static LocalDateTime at(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    /** 没单独指定仓位编号的单子从这里往后编，和用例里手写的编号岔开 */
    private static long nextPositionId = 9000;

    private static FuturesPositionDTO closedPos(String side, String entry, String closed, String pnl,
                                                long openMs, long closeMs) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(nextPositionId++);
        p.setSymbol("BTCUSDT");
        p.setSide(side);
        p.setStatus("CLOSED");
        // 默认主动平仓
        p.setClosedBy("FILLED");
        p.setEntryPrice(new BigDecimal(entry));
        p.setClosedPrice(new BigDecimal(closed));
        p.setClosedPnl(new BigDecimal(pnl));
        p.setQuantity(new BigDecimal("0.01"));
        p.setCreatedAt(at(openMs));
        p.setUpdatedAt(at(closeMs));
        return p;
    }

    private static AiTraderPlan planOf(String symbol, String playType, long openedWakeTime, boolean stale) {
        AiTraderPlan plan = new AiTraderPlan();
        plan.setSymbol(symbol);
        plan.setSide("LONG");
        plan.setPlayType(playType);
        plan.setSignalsUsed("信号-" + playType);
        plan.setInvalidationCondition("失效-" + playType);
        plan.setStatus(AiTraderPlan.STATUS_CLOSED);
        plan.setOpenedWakeTime(openedWakeTime);
        plan.setClosedWakeTime(openedWakeTime + H);
        plan.setStale(stale);
        return plan;
    }

    /** 绑了仓位、已归档的计划行 */
    private static AiTraderPlan boundPlan(long positionId, String playType, long openedWakeTime) {
        AiTraderPlan plan = planOf("BTCUSDT", playType, openedWakeTime, false);
        plan.setId(100 + positionId);
        plan.setPositionId(positionId);
        return plan;
    }

    /** 绑了仓位、还没归档的计划行（仓位平了，下一轮唤醒才归档） */
    private static AiTraderPlan livePlan(long positionId, String playType, long openedWakeTime) {
        AiTraderPlan plan = boundPlan(positionId, playType, openedWakeTime);
        plan.setStatus(AiTraderPlan.STATUS_LIVE);
        plan.setClosedWakeTime(null);
        return plan;
    }

    /** 5m bar 造数：一根 5m 的 OHLC */
    private static KlineBar bar5m(long openTime, String o, String h, String l, String c) {
        return new KlineBar(openTime, openTime + M5 - 1,
                new BigDecimal(o), new BigDecimal(h), new BigDecimal(l), new BigDecimal(c), BigDecimal.ZERO);
    }

    // ==================== 这一批单子：一笔的事实表 ====================

    @Test
    void ladderMaterialListsEntriesAddsAndCancelledLegsOfFilledPlan() {
        long opened = FROM + H;
        AiTraderPlan plan = planOf("BTCUSDT", "PULLBACK", opened, false);
        plan.setPositionId(1L); plan.setEntryPrice(new BigDecimal("105")); plan.setStopLossPrice(new BigDecimal("100"));
        plan.setTakeProfitsJson("[{\"price\":110,\"percent\":100}]");
        List<PlanEntry> entries = new ArrayList<>();
        String[] prices = {"100", "98", "97", "105", "103"}, quantities = {"3", "4", "3", "2", "1"};
        for (int i = 0; i < 5; i++) {
            var entry = new PlanEntry();
            entry.setLimitPrice(new BigDecimal(prices[i])); entry.setQuantity(new BigDecimal(quantities[i]));
            entry.setStop(new BigDecimal(i >= 3 ? "100" : "96"));
            entry.setTargets(List.of(new TargetRung(new BigDecimal(i >= 3 ? "110" : "104"), new BigDecimal("100"))));
            entry.setPlacedAt(opened); entry.setClosedAt(opened + i * M5); entry.setAdd(i >= 3);
            entry.setStatus(i == 0 || i == 3 ? "FILLED" : "CANCELLED");
            if ("FILLED".equals(entry.getStatus())) { entry.setFilledPrice(entry.getLimitPrice()); entry.setFee(new BigDecimal("0.06")); }
            else entry.setReason("cancel-reason-" + i);
            entries.add(entry);
        }
        PlanEntry.save(plan, entries);
        FuturesPositionDTO position = closedPos("LONG", "102", "104", "8", opened, opened + H); position.setId(1L);
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(position));
        when(historyStore.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                bar5m(opened, "100", "101", "99", "100"), bar5m(opened + 4 * M5, "100", "106", "97", "105")));
        String zh = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();
        assertThat(zh).contains("入场安排", "100 × 3", "98 × 4", "97 × 3", "105 × 2（加仓）",
                "计划合计 13，实际成交 5", "cancel-reason-1", "cancel-reason-2",
                "限价 98 止损 96 目标 104(100%)", "限价 97 止损 96 目标 104(100%)", "限价 103 止损 100 目标 110(100%)",
                // 98 那档第二根才穿过限价位，最低 97 没到止损 96，后面没 K线了；103 那档第一根就穿过，同一根最低 99 打掉止损 100
                "穿过限价位，从那一根起走到这段 K线末尾还没了结（止损没碰到），到过原目标 0/1 档",
                "穿过限价位，从那一根起走到止损被打掉为止，到过原目标 0/1 档");
        String en = assembler.assemble(trader(), FROM, TO, AgentLang.EN).casesBlock();
        assertThat(en).contains("Entry arrangement", "planned total 13, actually filled 5", "cancel-reason-2",
                "limit 103 stop 100 target 110(100%)",
                "from that candle on it ran until the stop was hit; reached 0/1 of the original targets");
        PlanEntry.save(plan, List.of(entries.getFirst()));
        // 只有一档且已成交：不出入场安排那一行（块头的说明里也有这四个字，认行首）
        assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock()).doesNotContain("  入场安排：");
    }

    /**
     * 一笔多单的完整事实表：交易行、路径指标、止损之后、1h 收盘、计划（含修订）、入场上下文。
     * 路径数字全从 5m 算：浮盈/逆向以最终均价到计划止损的距离为 R。出场之后的 K 线没齐，两段都写还不全；
     * 入场上下文里存着的 1h ADX、1h 布林带宽不出
     */
    @Test
    void caseRendersTradePathAfterStopPlanAndEntryContext() {
        long openMs = FROM + H;
        long closeMs = FROM + 6 * H;
        FuturesPositionDTO pos = closedPos("LONG", "100000", "95000", "-50", openMs, closeMs);
        pos.setId(42L);
        pos.setOpenedQuantity(new BigDecimal("0.01"));
        pos.setStopLosses(List.of(new FuturesStopLoss("s1", new BigDecimal("95500"), new BigDecimal("0.01"))));
        pos.setClosedBy("STOP_LOSS");
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));

        AiTraderPlan plan = planOf("BTCUSDT", "BREAKOUT", openMs, false);
        plan.setPositionId(42L);
        plan.setSignalsUsed("突破前高+量比1.8");
        plan.setInvalidationCondition("1h收盘跌回98000下方");
        plan.setMarketState("TRENDING");
        plan.setMarketView("4h 连着三根放量阳线");
        plan.setTargetBasis("110000 是上周高点");
        plan.setStopLossPrice(new BigDecimal("95500"));
        plan.setTakeProfitsJson("[{\"price\":110000,\"percent\":100}]");
        plan.setRevisionsJson("[{\"time\":\"x\",\"type\":\"stop_loss\",\"change\":\"95500→96000\",\"reason\":\"锁利\"}]");
        plan.setEntryCtxJson("{\"adx1h\":31.2,\"bollBw1h\":2.8,\"atr1h\":350.5,\"stopAtr\":12.8,\"stopPct\":4.5,\"hourBj\":9,"
                + "\"orderType\":\"MARKET\",\"leverage\":10,\"eventMin\":-90,\"eventTitle\":\"CPI\",\"funding\":0.0001}");
        when(planMapper.selectList(any())).thenReturn(List.of(plan));

        // 目标距离 10000、止损距离 4500
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(List.of(
                bar5m(openMs, "100000", "101000", "99800", "100800"),
                bar5m(openMs + M5, "100800", "102500", "100500", "102000"),   // 浮盈 2500 = 目标 25%，第 5 分钟
                bar5m(FROM + 2 * H, "102000", "102200", "99500", "99700"),     // 首次收回入场价
                bar5m(FROM + 5 * H, "99700", "99900", "95000", "95200"),       // 逆向 5000 = 止损的 111%
                bar5m(closeMs + M5, "95200", "97000", "95000", "96500"),       // 出场之后只有零星几根
                bar5m(FROM + 20 * H, "96500", "99000", "96000", "98000")));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).startsWith("【这一批单子】");
        assertThat(cases).contains("- [42] BTCUSDT LONG " + TIME.format(Instant.ofEpochMilli(openMs)) + " → "
                + TIME.format(Instant.ofEpochMilli(closeMs))
                + "（持有 5小时）｜ 入场 100000 止损 95500 目标 110000(100%) 出场 95000，止损带走 ｜ 净 -50，资金费 —\n");
        // R = 4500：最大浮盈 2500 是 +0.56R、最大逆向 5000 是 -1.11R；第一根就到了 +0.5R，+1R 没到过
        assertThat(cases).contains("  价格路径（以最终均价为参照）：最大浮盈 102500（" + HM.format(Instant.ofEpochMilli(openMs + M5))
                + "，+0.56R）｜ 最大逆向 95000（-1.11R）｜ 到 +0.5R / +1R 用时 5 / — 分 ｜ 首次收回入场价 "
                + HM.format(Instant.ofEpochMilli(FROM + 2 * H)) + "\n"
                + "  止损之后：4 小时内的 K 线还不全；24 小时内的 K 线还不全。\n"
                + "  1h 收盘：102000 99700 95200\n");
        assertThat(cases).doesNotContain("重放");
        assertThat(cases).contains("  计划：BREAKOUT ｜ 论点 突破前高+量比1.8 ｜ 失效 1h收盘跌回98000下方 ｜ 开仓时判断行情 单边，看法 4h 连着三根放量阳线"
                + " ｜ 目标依据 110000 是上周高点 ｜ 修订 stop_loss 95500→96000（锁利）");
        assertThat(cases).contains("  入场上下文：1h ATR 350.5 ｜ 止损 12.8 个 ATR（4.5%）｜ 距最近的美国 High 事件 -90 分 CPI"
                + " ｜ 新加坡时间 9 时 ｜ 资金费 0.0001 ｜ MARKET 10x")
                .doesNotContain("ADX").doesNotContain("布林");
    }

    /**
     * 出场之后那一行，数是 CaseFileBuilderTest 里那两笔的：多单止损后很快走回去，碰到入场价、24 小时内到过第一档止盈；
     * 空单止损后接着朝不利方向走，没回到入场价。不是止损带走的叫出场之后；没亏着出场、没设止盈的不写那两项
     */
    @Test
    void afterLineSaysHowFarPriceWentEachWay() {
        CaseFileRenderer renderer = new CaseFileRenderer(prompts);
        CaseFileBuilder.After swept4h = new CaseFileBuilder.After(new BigDecimal("0.41"), new BigDecimal("2.35"), true, false);
        CaseFileBuilder.After swept24h = new CaseFileBuilder.After(new BigDecimal("0.41"), new BigDecimal("6.54"), true, true);
        CaseFileBuilder.After held4h = new CaseFileBuilder.After(new BigDecimal("3.80"), new BigDecimal("0.20"), false, false);
        CaseFileBuilder.After held24h = new CaseFileBuilder.After(new BigDecimal("6.20"), new BigDecimal("0.20"), false, false);

        assertThat(renderer.afterLine(true, swept4h, swept24h, AgentLang.ZH)).isEqualTo(
                "  止损之后：4 小时内朝不利方向最远走了 0.41%，朝原方向最远走了 2.35%，回到过入场价，没到过第一档止盈；"
                        + "24 小时内不利方向最远 0.41%，原方向最远 6.54%，回到过入场价，到过第一档止盈。");
        assertThat(renderer.afterLine(true, held4h, held24h, AgentLang.ZH)).isEqualTo(
                "  止损之后：4 小时内朝不利方向最远走了 3.80%，朝原方向最远走了 0.20%，没回到过入场价，没到过第一档止盈；"
                        + "24 小时内不利方向最远 6.20%，原方向最远 0.20%，没回到过入场价，没到过第一档止盈。");
        assertThat(renderer.afterLine(true, held4h, held24h, AgentLang.EN)).isEqualTo(
                "  After the stop: within 4h price went at most 3.80% against the trade's direction and at most 0.20% in its direction, "
                        + "did not come back to the entry price, did not reach the first take-profit; within 24h at most 6.20% against, "
                        + "0.20% in its direction, did not come back to the entry price, did not reach the first take-profit.");
        assertThat(renderer.afterLine(false, new CaseFileBuilder.After(new BigDecimal("0.00"), new BigDecimal("0.99"), null, null),
                null, AgentLang.ZH)).isEqualTo(
                "  出场之后：4 小时内朝不利方向最远走了 0.00%，朝原方向最远走了 0.99%；24 小时内的 K 线还不全。");
    }

    /** 吃多档盘口的出场价、加仓后的均价带 8 位小数：事实表里取整写 */
    @Test
    void caseRoundsLongDecimalPrices() {
        long openMs = FROM + H;
        long closeMs = FROM + 2 * H;
        FuturesPositionDTO pos = closedPos("SHORT", "60404.11267605", "60313.68751174", "192.61", openMs, closeMs);
        pos.setId(44L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));
        AiTraderPlan plan = planOf("BTCUSDT", "TREND_FOLLOW", openMs, false);
        plan.setSide("SHORT");
        plan.setPositionId(44L);
        plan.setStopLossPrice(new BigDecimal("61280"));
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(List.of(
                bar5m(openMs, "60404.1", "60500", "60300", "60350"),
                bar5m(closeMs + M5, "60313.7", "60400", "59586.3", "59600")));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).contains("入场 60404.11 止损 61280").contains("出场 60313.69，");
    }

    /** 价位写法：至少 2 位小数、凑够 6 位有效数字，末尾的 0 去掉 */
    @Test
    void priceKeepsSixSignificantDigitsAndAtLeastTwoDecimals() {
        assertThat(CaseFileRenderer.price(new BigDecimal("770.10738775"))).isEqualTo("770.107");
        assertThat(CaseFileRenderer.price(new BigDecimal("0.14532149"))).isEqualTo("0.145321");
        assertThat(CaseFileRenderer.price(new BigDecimal("58420"))).isEqualTo("58420");
    }

    /** 没有 K 线：路径全部留空、没有 1h 收盘行，其余事实照出；计划行里没标类型的写"未标类型"，老计划没写的行情判断写"没写" */
    @Test
    void caseWithoutBarsLeavesPathBlank() {
        FuturesPositionDTO pos = closedPos("LONG", "100000", "101000", "10", FROM + H, FROM + 2 * H);
        pos.setId(45L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));
        when(planMapper.selectList(any())).thenReturn(List.of(boundPlan(45L, null, FROM + H)));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).contains("  计划：未标类型 ｜ 论点 信号-null ｜ 失效 失效-null ｜ 开仓时判断行情 没写，看法 没写 ｜ 目标依据 没设止盈 ｜ 修订 —");
        assertThat(cases).contains("  价格路径（以最终均价为参照）：最大浮盈 —（—，—）｜ 最大逆向 —（—）｜ 到 +0.5R / +1R 用时 — / — 分 ｜ 首次收回入场价 —\n"
                + "  出场之后：4 小时内的 K 线还不全；24 小时内的 K 线还不全。\n");
        assertThat(cases).doesNotContain("1h 收盘");
        assertThat(cases).doesNotContain("入场上下文");
    }

    /** 限价单记了下单时刻：入场上下文行带上挂了多久才成交 */
    @Test
    void limitEntryShowsHowLongItRested() {
        long openMs = FROM + 2 * H;
        FuturesPositionDTO pos = closedPos("LONG", "100000", "101000", "10", openMs, openMs + H);
        pos.setId(44L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos));
        AiTraderPlan plan = planOf("BTCUSDT", "PULLBACK", FROM + H, false);
        plan.setPositionId(44L);
        plan.setEntryCtxJson("{\"orderType\":\"LIMIT\",\"leverage\":10,\"placedAt\":" + (openMs - 35 * 60_000L) + "}");
        when(planMapper.selectList(any())).thenReturn(List.of(plan));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).contains("｜ LIMIT 10x（挂了 35分钟 才成交）");
    }

    /** 没绑过仓位就归档的计划单列一块：从最后一次见它还挂着的那轮起，价格穿没穿过限价位、到没到过原目标 */
    @Test
    void cancelledLimitOrdersListedWithWhatPriceDidNext() {
        AiTraderPlan plan = planOf("BTCUSDT", "PULLBACK", FROM + H, false);
        plan.setEntryPrice(new BigDecimal("99000"));
        plan.setStopLossPrice(new BigDecimal("98000"));
        plan.setTakeProfitsJson("[{\"price\":102000,\"percent\":100}]");
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        // 归档那轮之前的最后一轮：那时单子还挂着，撤单发生在它之后
        long lastSeen = FROM + H + 6 * M5;
        AiTraderDecision before = new AiTraderDecision();
        before.setWakeTime(lastSeen);
        when(decisionMapper.selectOne(any())).thenReturn(before);
        // 之后最低 99200 没穿过限价位，最高 102300 到了目标
        when(historyStore.load("BTCUSDT", "5m", lastSeen, lastSeen + 24 * H)).thenReturn(List.of(
                bar5m(FROM + 2 * H, "100000", "100500", "99200", "100400"),
                bar5m(FROM + 2 * H + M5, "100400", "102300", "100300", "102000")));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).contains("这一批没有单子");
        assertThat(cases).contains("没成交就撤掉的限价档（撤单后 24 小时内的 5m K线）：\n- BTCUSDT LONG 限价 99000 止损 98000 目标 102000(100%)，"
                + TIME.format(Instant.ofEpochMilli(FROM + 2 * H)) + " 结束：撤单原因未知 ｜ 之后价格没穿过限价位，到过原目标 1/1 档");
    }

    // ==================== 这一批单子：收哪些、怎么排 ====================

    /**
     * 收的是计划正好绑着、已归档、主人没标不算数、还没在整理记忆时看过、平仓不晚于窗口右端的单子，窗口之前平的也收；
     * 计划还没归档的、在整理记忆时看过的、标了不算数的、按时间就近才配上计划的、窗口之后才平的不收。按平仓先后排，每笔都给完整事实表
     */
    @Test
    void batchIsClosedPairedTradesNotYetReviewedListedInCloseOrder() {
        FuturesPositionDTO p1 = closedPos("LONG", "100000", "99960", "-40", FROM - 40 * H, FROM - 39 * H);
        p1.setId(1L);
        FuturesPositionDTO p2 = closedPos("LONG", "100000", "100010", "10", FROM + 3 * H, FROM + 4 * H);
        p2.setId(2L);
        FuturesPositionDTO p3 = closedPos("LONG", "100000", "100500", "500", FROM + 5 * H, FROM + 6 * H);
        p3.setId(3L);
        FuturesPositionDTO p4 = closedPos("LONG", "100000", "99995", "-5", FROM + 7 * H, FROM + 8 * H);
        p4.setId(4L);
        FuturesPositionDTO notArchived = closedPos("LONG", "100000", "99997", "-3", FROM + 9 * H, FROM + 10 * H);
        notArchived.setId(5L);
        FuturesPositionDTO reviewed = closedPos("LONG", "100000", "99111", "-9", FROM - 45 * H, FROM - 44 * H);
        reviewed.setId(6L);
        FuturesPositionDTO stale = closedPos("LONG", "100000", "99222", "-8", FROM - 45 * H, FROM - 44 * H);
        stale.setId(7L);
        FuturesPositionDTO unbound = closedPos("LONG", "100000", "99333", "-7", FROM + 11 * H, FROM + 12 * H);
        unbound.setId(8L);
        FuturesPositionDTO closedLater = closedPos("LONG", "100000", "99444", "-6", TO + H, TO + 2 * H);
        closedLater.setId(9L);
        // sim 给的顺序和平仓先后不一样
        when(simTradeClient.getClosedPositions(eq(99L), anyInt()))
                .thenReturn(List.of(p3, p1, closedLater, p4, p2, notArchived, reviewed, stale, unbound));
        AiTraderPlan alreadyReviewed = boundPlan(6L, "RANGE", FROM - 45 * H);
        alreadyReviewed.setReviewId(800L);
        AiTraderPlan stalePlan = boundPlan(7L, "RANGE", FROM - 45 * H);
        stalePlan.setStale(true);
        AiTraderPlan unboundPlan = planOf("BTCUSDT", "RANGE", FROM + 11 * H, false);
        unboundPlan.setId(108L);
        when(planMapper.selectList(any())).thenReturn(List.of(
                boundPlan(1L, "PULLBACK", FROM - 40 * H), boundPlan(2L, "PULLBACK", FROM + 3 * H),
                boundPlan(3L, "BREAKOUT", FROM + 5 * H), boundPlan(4L, "RANGE", FROM + 7 * H),
                livePlan(5L, "RANGE", FROM + 9 * H), alreadyReviewed, stalePlan, unboundPlan,
                boundPlan(9L, "RANGE", TO + H)));

        ReviewMaterialAssembler.ReviewMaterial m = assembler.assemble(trader(), FROM, TO, AgentLang.ZH);

        String cases = m.casesBlock();
        // 块头下面直接是平仓最早的那笔
        assertThat(cases).contains("）\n- [1] BTCUSDT LONG ");
        assertThat(cases.indexOf("- [1] ")).isLessThan(cases.indexOf("- [2] "));
        assertThat(cases.indexOf("- [2] ")).isLessThan(cases.indexOf("- [3] "));
        assertThat(cases.indexOf("- [3] ")).isLessThan(cases.indexOf("- [4] "));
        assertThat(cases).contains("出场 99960").contains("出场 100010").contains("出场 100500").contains("出场 99995")
                .doesNotContain("99997").doesNotContain("99111").doesNotContain("99222").doesNotContain("99333")
                .doesNotContain("99444");
        // 落库后要盖编号的计划行
        assertThat(m.planIds()).containsExactly(101L, 102L, 103L, 104L);
        // 有单子就算有素材；窗口右端以前平的那几笔都收了之后，只剩窗口之后才平的
        assertThat(assembler.hasNewMaterial(trader(), TO)).isTrue();
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(notArchived, reviewed, stale, unbound, closedLater));
        assertThat(assembler.hasNewMaterial(trader(), TO)).isFalse();
        // 下一篇窗口盖住它平仓，才收
        long nextTo = TO + 86_400_000L;
        assertThat(assembler.hasNewMaterial(trader(), nextTo)).isTrue();
        assertThat(assembler.assemble(trader(), TO, nextTo, AgentLang.ZH).planIds()).containsExactly(109L);
    }

    /** 一篇最多收 20 笔，取平仓最早的；收不下的不盖编号，留给下一篇 */
    @Test
    void batchTakesTheEarliestClosedTradesUpToTheCap() {
        List<FuturesPositionDTO> closed = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        for (long id = 1; id <= ReviewMaterialAssembler.MAX_BATCH + 2; id++) {
            FuturesPositionDTO p = closedPos("LONG", "100000", "100010", "10", FROM + id * H, FROM + id * H + M5);
            p.setId(id);
            // sim 给的是新的在前
            closed.addFirst(p);
            plans.add(boundPlan(id, "PULLBACK", FROM + id * H));
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(closed);
        when(planMapper.selectList(any())).thenReturn(plans);

        ReviewMaterialAssembler.ReviewMaterial m = assembler.assemble(trader(), FROM, TO, AgentLang.ZH);

        assertThat(m.planIds()).hasSize(ReviewMaterialAssembler.MAX_BATCH).contains(101L, 120L).doesNotContain(121L, 122L);
        // 收不下的不给事实表，在块末尾列成还没进这一批
        String opened21 = TIME.format(Instant.ofEpochMilli(FROM + 21 * H));
        assertThat(m.casesBlock()).contains("- [20] BTCUSDT LONG " + TIME.format(Instant.ofEpochMilli(FROM + 20 * H)) + " →")
                .doesNotContain("- [21] BTCUSDT LONG " + opened21 + " →")
                .contains("- [21] BTCUSDT LONG PULLBACK ｜ " + opened21 + " 开仓，均价 100000 ｜ 窗口里已平仓，还没进这一批");
    }

    /**
     * 窗口里持有过、不在这一批的仓位在块末尾各列一行，不给盈亏：窗口之后才平的、现在还拿着的（上个窗口开的也算）、
     * 窗口里平了但计划还没归档的；有首批成交档的写首档成交价（不是加仓后的均价），没有的写均价。
     * 窗口之前就平了的、窗口之后才开的、主人标了不算数的不列；两次查 sim 之间平掉、两边都有的只列一次。
     * 窗口左端最多回看 48 小时
     */
    @Test
    void positionsHeldInTheWindowOutsideTheBatchAreListedAfterTheCases() {
        FuturesPositionDTO inBatch = closedPos("LONG", "100000", "100010", "10", FROM + 3 * H, FROM + 4 * H);
        inBatch.setId(1L);
        FuturesPositionDTO closedLater = closedPos("SHORT", "60191", "60488", "853", FROM + 5 * H, TO + 3 * H);
        closedLater.setId(2L);
        FuturesPositionDTO notArchived = closedPos("LONG", "100000", "99997", "-3", FROM + 6 * H, FROM + 7 * H);
        notArchived.setId(3L);
        FuturesPositionDTO closedBefore = closedPos("LONG", "100000", "99111", "-9", FROM - 5 * H, FROM - 4 * H);
        closedBefore.setId(4L);
        FuturesPositionDTO openedAfter = closedPos("LONG", "100000", "99222", "-8", TO + H, TO + 2 * H);
        openedAfter.setId(5L);
        FuturesPositionDTO ignored = closedPos("LONG", "100000", "99333", "-7", FROM + 2 * H, TO + H);
        ignored.setId(6L);
        FuturesPositionDTO longAgo = closedPos("LONG", "100000", "99444", "-6", FROM - 31 * H, FROM - 30 * H);
        longAgo.setId(9L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt()))
                .thenReturn(List.of(inBatch, closedLater, notArchived, closedBefore, openedAfter, ignored, longAgo));
        FuturesPositionDTO stillHeld = new FuturesPositionDTO();
        stillHeld.setId(7L);
        stillHeld.setSymbol("BTCUSDT");
        stillHeld.setSide("SHORT");
        stillHeld.setEntryPrice(new BigDecimal("61800"));
        stillHeld.setCreatedAt(at(FROM - 2 * H));
        FuturesPositionDTO heldButNew = new FuturesPositionDTO();
        heldButNew.setId(8L);
        heldButNew.setSymbol("BTCUSDT");
        heldButNew.setSide("LONG");
        heldButNew.setEntryPrice(new BigDecimal("62000"));
        heldButNew.setCreatedAt(at(TO + H));
        // 2 号在取当前持仓时还开着，取已平仓位时已经平了：两边都有
        FuturesPositionDTO closedMeanwhile = new FuturesPositionDTO();
        closedMeanwhile.setId(2L);
        closedMeanwhile.setSymbol("BTCUSDT");
        closedMeanwhile.setSide("SHORT");
        closedMeanwhile.setEntryPrice(new BigDecimal("60191"));
        closedMeanwhile.setCreatedAt(at(FROM + 5 * H));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(stillHeld, heldButNew, closedMeanwhile));
        // 2 号加过仓：首档 61831.8，加仓后均价 60191
        AiTraderPlan withAdd = boundPlan(2L, "TREND_FOLLOW", FROM + 5 * H);
        PlanEntry first = new PlanEntry();
        first.setQuantity(new BigDecimal("0.62"));
        first.setStop(new BigDecimal("62500"));
        first.setPlacedAt(FROM + 5 * H);
        first.setClosedAt(FROM + 5 * H);
        first.setStatus("FILLED");
        first.setFilledPrice(new BigDecimal("61831.8"));
        PlanEntry add = new PlanEntry();
        add.setQuantity(new BigDecimal("0.88"));
        add.setStop(new BigDecimal("62500"));
        add.setPlacedAt(FROM + 6 * H);
        add.setClosedAt(FROM + 6 * H);
        add.setAdd(true);
        add.setStatus("FILLED");
        add.setFilledPrice(new BigDecimal("59000"));
        PlanEntry.save(withAdd, List.of(first, add));
        AiTraderPlan stale = boundPlan(6L, "REVERSAL", FROM + 2 * H);
        stale.setStale(true);
        when(planMapper.selectList(any())).thenReturn(List.of(
                boundPlan(1L, "PULLBACK", FROM + 3 * H), withAdd, livePlan(3L, "PULLBACK", FROM + 6 * H),
                livePlan(4L, "PULLBACK", FROM - 5 * H), boundPlan(5L, "PULLBACK", TO + H), stale,
                boundPlan(7L, "RANGE", FROM - 2 * H), boundPlan(8L, "RANGE", TO + H),
                livePlan(9L, "PULLBACK", FROM - 31 * H)));

        String cases = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).casesBlock();

        assertThat(cases).endsWith("窗口里持有过、不在这一批的仓位（盈亏和细节等以后整理记忆轮到它们再看）：\n"
                + "- [7] BTCUSDT SHORT RANGE ｜ " + TIME.format(Instant.ofEpochMilli(FROM - 2 * H)) + " 开仓，均价 61800 ｜ 窗口结束时还拿着\n"
                + "- [2] BTCUSDT SHORT TREND_FOLLOW ｜ " + TIME.format(Instant.ofEpochMilli(FROM + 5 * H)) + " 开仓，首档成交价 61831.8 ｜ 窗口结束时还拿着\n"
                + "- [3] BTCUSDT LONG PULLBACK ｜ " + TIME.format(Instant.ofEpochMilli(FROM + 6 * H)) + " 开仓，均价 100000 ｜ 窗口里已平仓，还没进这一批\n");
        // 2 号的出场价不给
        assertThat(cases).doesNotContain("60488");

        // 本局第一次整理记忆，窗口从头算：窗口右端往前 48 小时之内平的 4 号列出来，更早平的 9 号不列
        String fromRoundStart = assembler.assemble(trader(), 0, TO, AgentLang.ZH).casesBlock();
        assertThat(fromRoundStart).contains("- [4] BTCUSDT LONG PULLBACK").doesNotContain("- [9] ");
    }

    @Test
    void noBatchTradesSaysSo() {
        ReviewMaterialAssembler.ReviewMaterial m = assembler.assemble(trader(), FROM, TO, AgentLang.ZH);

        // 窗口里没有不在这一批的仓位，也要写明没有
        assertThat(m.casesBlock()).startsWith("【这一批单子】").contains("这一批没有单子")
                .endsWith("窗口里持有过、不在这一批的仓位（盈亏和细节等以后整理记忆轮到它们再看）：\n（没有）\n");
        assertThat(m.planIds()).isEmpty();
        assertThat(m.shadowIds()).isEmpty();
        assertThat(assembler.hasNewMaterial(trader(), TO)).isFalse();
    }

    /** 主人标了不算数的单子不进这一批 */
    @Test
    void staleTradeIsNotInTheBatch() {
        FuturesPositionDTO stalePos = closedPos("LONG", "100000", "99000", "-50", FROM + H, FROM + 2 * H);
        stalePos.setId(1L);
        FuturesPositionDTO keptPos = closedPos("LONG", "100000", "101000", "30", FROM + 3 * H, FROM + 4 * H);
        keptPos.setId(2L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(stalePos, keptPos));
        AiTraderPlan stale = boundPlan(1L, "REVERSAL", FROM + H);
        stale.setStale(true);
        when(planMapper.selectList(any())).thenReturn(List.of(stale, boundPlan(2L, "PULLBACK", FROM + 3 * H)));

        ReviewMaterialAssembler.ReviewMaterial m = assembler.assemble(trader(), FROM, TO, AgentLang.ZH);

        assertThat(m.casesBlock()).contains("  计划：PULLBACK ｜")
                .doesNotContain("REVERSAL").doesNotContain("-50");
        assertThat(m.planIds()).containsExactly(102L);
    }

    /** 平仓比窗口右端早 7 天以上的单子不进这一批，也不算素材 */
    @Test
    void tradeClosedMoreThanSevenDaysBeforeTheWindowEndIsLeftOut() {
        FuturesPositionDTO old = closedPos("LONG", "100000", "99000", "-50", TO - 9 * 24 * H, TO - 8 * 24 * H);
        old.setId(1L);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(old));
        when(planMapper.selectList(any())).thenReturn(List.of(boundPlan(1L, "REVERSAL", TO - 9 * 24 * H)));

        assertThat(assembler.hasNewMaterial(trader(), TO)).isFalse();
        assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).planIds()).isEmpty();
    }

    // ==================== 配对与了结方式 ====================

    @Test
    void closeMannerFollowsClosingOrder() {
        // 强平状态直判
        FuturesPositionDTO liq = closedPos("LONG", "100000", "90000", "-500", FROM, FROM + 1);
        liq.setStatus("LIQUIDATED");
        assertThat(TradePairing.closeManner(prompts, liq, AgentLang.ZH)).isEqualTo("强平");

        // 空头止盈 95000 触发后按盘口买回，成交在 95010、没越过止盈价：照样是止盈带走，不拿价去猜
        FuturesPositionDTO tp = closedPos("SHORT", "100000", "95010", "49", FROM, FROM + 1);
        tp.setTakeProfits(List.of(new FuturesTakeProfit("t1", new BigDecimal("95000"), new BigDecimal("0.01"))));
        tp.setClosedBy("TAKE_PROFIT");
        assertThat(TradePairing.closeManner(prompts, tp, AgentLang.ZH)).isEqualTo("止盈带走");

        FuturesPositionDTO sl = closedPos("LONG", "100000", "95400", "-46", FROM, FROM + 1);
        sl.setClosedBy("STOP_LOSS");
        assertThat(TradePairing.closeManner(prompts, sl, AgentLang.ZH)).isEqualTo("止损带走");

        // 主动平仓（模型自己调 close_position）是 FILLED
        FuturesPositionDTO manual = closedPos("LONG", "100000", "101000", "10", FROM, FROM + 1);
        assertThat(TradePairing.closeManner(prompts, manual, AgentLang.ZH)).isEqualTo("主动平仓");

        // 没有平仓单：判不出来
        FuturesPositionDTO unknown = closedPos("LONG", "100000", "101000", "10", FROM, FROM + 1);
        unknown.setClosedBy(null);
        assertThat(TradePairing.closeManner(prompts, unknown, AgentLang.ZH)).isEqualTo(TradePairing.MANNER_UNKNOWN);
    }

    /** 精确趟：position_id 说了算，时间就近想反着配也翻不了案——配对漂移的根治 */
    @Test
    void pairAllPrefersPositionIdOverTimeProximity() {
        FuturesPositionDTO pos1 = closedPos("LONG", "100000", "101000", "10", FROM + H, FROM + 2 * H);
        pos1.setId(101L);
        FuturesPositionDTO pos2 = closedPos("LONG", "100000", "99000", "-10", FROM + 3 * H, FROM + 4 * H);
        pos2.setId(102L);
        // planA 绑 pos1，但开仓时刻造得离 pos2 更近（反之亦然）：贪心时间就近会交叉错配
        AiTraderPlan planA = planOf("BTCUSDT", "BREAKOUT", FROM + 3 * H, false);
        planA.setPositionId(101L);
        AiTraderPlan planB = planOf("BTCUSDT", "PULLBACK", FROM + H, false);
        planB.setPositionId(102L);

        var paired = TradePairing.pairAll(List.of(pos1, pos2), List.of(planA, planB));

        assertThat(paired.get(pos1)).isSameAs(planA);
        assertThat(paired.get(pos2)).isSameAs(planB);
    }

    /** 兜底趟喂入顺序无关：统一按平仓时刻升序后，怎么喂结果都一样 */
    @Test
    void pairAllFallbackIsFeedOrderIndependent() {
        FuturesPositionDTO early = closedPos("LONG", "100000", "101000", "10", FROM + H, FROM + 3 * H);
        FuturesPositionDTO late = closedPos("LONG", "100000", "99000", "-10", FROM + 2 * H, FROM + 4 * H);
        AiTraderPlan plan = planOf("BTCUSDT", "BREAKOUT", FROM + 2 * H, false);

        var ascFeed = TradePairing.pairAll(List.of(early, late), List.of(plan));
        var descFeed = TradePairing.pairAll(List.of(late, early), List.of(plan));

        assertThat(ascFeed.get(early)).isSameAs(plan);
        assertThat(ascFeed.get(late)).isNull();
        assertThat(descFeed.get(early)).isSameAs(plan);
        assertThat(descFeed.get(late)).isNull();
    }

    /** 已绑别的仓位的计划不许被兜底趟借走 */
    @Test
    void pairAllNeverLendsBoundPlanToOtherPosition() {
        FuturesPositionDTO pos = closedPos("LONG", "100000", "101000", "10", FROM + H, FROM + 2 * H);
        pos.setId(101L);
        AiTraderPlan boundElsewhere = planOf("BTCUSDT", "BREAKOUT", FROM + H, false);
        boundElsewhere.setPositionId(999L);

        var paired = TradePairing.pairAll(List.of(pos), List.of(boundElsewhere));

        assertThat(paired.get(pos)).isNull();
    }

    // ==================== 本期行情 ====================

    /** 每个币一行 OHLC 与极值时刻、低到高幅度；没 K 线的币写明 */
    @Test
    void marketBlockPerSymbol() {
        AiTrader t = trader();
        t.setSymbols("BTCUSDT, ETHUSDT");
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(List.of(
                bar5m(FROM, "61000", "61500", "60800", "61200"),
                bar5m(FROM + H, "61200", "64000", "61100", "63500")));

        String market = assembler.assemble(t, FROM, TO, AgentLang.ZH).marketBlock();

        // (64000-60800)/60800 = 5.26%
        assertThat(market).startsWith("【本期行情】");
        assertThat(market).contains("- BTCUSDT 61000 → 63500，最低 60800（" + TIME.format(Instant.ofEpochMilli(FROM))
                + "）最高 64000（" + TIME.format(Instant.ofEpochMilli(FROM + H)) + "），低到高 5.26%");
        assertThat(market).contains("- ETHUSDT：这一段没有K线数据");
    }

    /** 行情块最多回看 48h：本局第一次整理记忆 fromMs=0 也只取最近两天 */
    @Test
    void marketBlockLooksBackAtMost48h() {
        assembler.assemble(trader(), 0L, TO, AgentLang.ZH);

        verify(historyStore).load(eq("BTCUSDT"), eq("5m"), eq(TO - ReviewMaterialAssembler.MARKET_LOOKBACK_MS), eq(TO));
    }

    // ==================== 现在的记忆 ====================

    private static AiTraderReminder reminder(long id, String kind, String status) {
        AiTraderReminder r = new AiTraderReminder();
        r.setId(id);
        r.setKind(kind);
        r.setStatus(status);
        return r;
    }

    /**
     * 现在的记忆按四段列：真做过的单子来的行情经验、影子单来的没做的单子（各带编号和行情，行情词是记忆更新里那一套）、
     * 还在提醒的毛病（名字、提醒、代码记的时间段、最近一次）、过期的毛病
     */
    @Test
    void remindersBlockListsEverythingWithIds() {
        AiTraderReminder market = reminder(1L, AiTraderReminder.KIND_MARKET, AiTraderReminder.STATUS_ACTIVE);
        market.setRegime("DOWN");
        market.setText("下跌行情里：反抽到跌破的位置再空比较顺。不是下跌行情时别这么空。");
        AiTraderReminder untaken = reminder(2L, AiTraderReminder.KIND_UNTAKEN, AiTraderReminder.STATUS_ACTIVE);
        untaken.setRegime("RANGE");
        untaken.setText("想做没做、后来到了目标：07-26 ETHUSDT 做多。");
        AiTraderReminder mistake = reminder(3L, AiTraderReminder.KIND_MISTAKE, AiTraderReminder.STATUS_ACTIVE);
        mistake.setTitle("追晚了");
        mistake.setText("要提前埋伏");
        mistake.setLatestCase("07-25 BTCUSDT 做空，跌完才追");
        mistake.setSpansJson("[{\"state\":\"SEEN\",\"from\":\"2026-07-20\",\"to\":\"2026-07-25\"},"
                + "{\"state\":\"CLEAR\",\"from\":\"2026-07-26\",\"to\":\"2026-07-26\"}]");
        AiTraderReminder expired = reminder(4L, AiTraderReminder.KIND_MISTAKE, AiTraderReminder.STATUS_EXPIRED);
        expired.setTitle("止损太窄");
        expired.setText("止损放在正常波动之外");
        expired.setSpansJson("[{\"state\":\"SEEN\",\"from\":\"2026-07-01\",\"to\":\"2026-07-03\"}]");
        when(reminderMapper.selectList(any())).thenReturn(List.of(market, untaken, mistake, expired));

        String block = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).remindersBlock();

        assertThat(block).isEqualTo("""
                【现在的记忆】（每条前面 # 后面是编号，记忆更新里用）
                行情经验（真做过的单子来的）：
                #1 下跌 ｜ 下跌行情里：反抽到跌破的位置再空比较顺。不是下跌行情时别这么空。
                没做的单子（影子单来的）：
                #2 震荡 ｜ 想做没做、后来到了目标：07-26 ETHUSDT 做多。
                自己的毛病（还在提醒的，每条都要判一次）：
                #3 追晚了 ｜ 要提前埋伏 ｜ 07-20 到 07-25 出现；07-26 正常 ｜ 最近一次：07-25 BTCUSDT 做空，跌完才追
                过期的毛病（不再提醒；这一期又犯了就判「还有」，它会重新提醒）：
                #4 止损太窄 ｜ 止损放在正常波动之外 ｜ 07-01 到 07-03 出现 ｜ 最近一次：—
                """);
    }

    @Test
    void emptyMemorySaysOnlyAddsPossible() {
        assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).remindersBlock())
                .isEqualTo("【现在的记忆】（每条前面 # 后面是编号，记忆更新里用）\n（还没有任何记忆，这一期只能新增）\n");
    }

    // ==================== 影子单 ====================

    /** 一张影子单：BTCUSDT，数量 0.01，入场 100000，按方向摆止损和目标，记下 24 小时到期；别的栏用例自己设 */
    private static AiTraderShadow shadow(long id, String side, long placedAt, long settledAt, String status) {
        boolean isLong = "LONG".equals(side);
        AiTraderShadow s = new AiTraderShadow();
        s.setId(id);
        s.setSymbol("BTCUSDT");
        s.setSide(side);
        s.setQuantity(new BigDecimal("0.01"));
        s.setEntryPrice(new BigDecimal("100000"));
        s.setStopPrice(new BigDecimal(isLong ? "99000" : "101000"));
        s.setTargetPrice(new BigDecimal(isLong ? "101500" : "98500"));
        s.setWhyNot("把握不够");
        s.setWakeTime(placedAt);
        s.setPlacedAt(placedAt);
        s.setExpiresAt(placedAt + 24 * H);
        s.setSettledAt(settledAt);
        s.setStatus(status);
        return s;
    }

    /**
     * 这一期收的影子单：不再开着（出了结果、限价到期没成交、K 线不全算不出）、还没在整理记忆时看过、结果不晚于窗口右端的，按出结果的先后；
     * 还开着的、在整理记忆时看过的、结果晚于窗口右端的不收。每张下面跟记下它的那一轮对这个币的结论（同一毫秒醒的别的币的单币轮不算），
     * 和它开着时同币同向的真单；不给合计。一笔真单都没有、只有影子单出了结果，也算有素材；只有没成交、算不出的不算
     */
    @Test
    void shadowBlockListsThisPeriodsOrdersWithTheirRoundAndRealTrades() {
        AiTraderShadow stopped = shadow(7L, "LONG", FROM + 2 * H, FROM + 6 * H, AiTraderShadow.STATUS_SETTLED);
        stopped.setWhyNot("震荡里不追多");
        stopped.setOutcome(AiTraderShadow.OUTCOME_STOP);
        stopped.setExitPrice(new BigDecimal("99000"));
        stopped.setR(new BigDecimal("-1.02"));
        stopped.setPnl(new BigDecimal("-10.2"));
        AiTraderShadow unfilled = shadow(8L, "SHORT", FROM - 22 * H, FROM + 2 * H, AiTraderShadow.STATUS_UNFILLED);
        unfilled.setLimitPrice(new BigDecimal("100000"));
        AiTraderShadow noData = shadow(11L, "SHORT", FROM - 20 * H, FROM + 4 * H, AiTraderShadow.STATUS_NO_DATA);
        AiTraderShadow earlier = shadow(3L, "LONG", FROM - 40 * H, FROM - 30 * H, AiTraderShadow.STATUS_SETTLED);
        earlier.setR(new BigDecimal("0.50"));
        earlier.setReviewId(880L);
        AiTraderShadow later = shadow(9L, "LONG", TO - H, TO + H, AiTraderShadow.STATUS_SETTLED);
        later.setR(new BigDecimal("2.00"));
        AiTraderShadow open = shadow(10L, "LONG", TO - 2 * H, 0, AiTraderShadow.STATUS_OPEN);
        open.setSettledAt(null);

        // 只有没成交、算不出的：不算有素材；有一张出了结果：算
        when(shadowStore.list(7L, 1)).thenReturn(List.of(open, later, noData, unfilled, earlier));
        assertThat(assembler.hasNewMaterial(trader(), TO)).isFalse();
        when(shadowStore.list(7L, 1)).thenReturn(List.of(open, later, noData, unfilled, stopped, earlier));
        assertThat(assembler.hasNewMaterial(trader(), TO)).isTrue();

        // 一笔这一批的多单在 7 号开着时在场，还有一笔多单现在还拿着
        FuturesPositionDTO batch = closedPos("LONG", "100000", "99000", "-100", FROM + 3 * H, FROM + 5 * H);
        batch.setId(1L);
        FuturesPositionDTO held = closedPos("LONG", "100000", "100000", "0", FROM + 4 * H, FROM + 4 * H);
        held.setId(2L);
        held.setStatus("OPEN");
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(batch));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(held));
        when(planMapper.selectList(any())).thenReturn(List.of(boundPlan(1L, "PULLBACK", FROM + 3 * H)));
        AiTraderDecision round = new AiTraderDecision();
        round.setId(321L);
        round.setWakeTime(FROM + 2 * H);
        round.setReasoning("先看盘……\n[本轮结论]\n空仓观望\n[BTCUSDT]\n看法：4h 看涨\n动作：HOLD，不追多");
        // 同一毫秒醒的 ETH 单币轮
        AiTraderDecision ethRound = new AiTraderDecision();
        ethRound.setId(322L);
        ethRound.setWakeTime(FROM + 2 * H);
        ethRound.setSymbol("ETHUSDT");
        ethRound.setReasoning("[本轮结论]\n[ETHUSDT]\n看法：4h 看跌");
        when(decisionMapper.selectList(any())).thenReturn(List.of(round, ethRound));

        ReviewMaterialAssembler.ReviewMaterial m = assembler.assemble(trader(), FROM, TO, AgentLang.ZH);

        assertThat(m.shadowIds()).containsExactly(8L, 11L, 7L);
        assertThat(m.shadowBlock()).startsWith("【影子单】").endsWith("""
                [S8] %s 记 ｜ BTCUSDT SHORT 数量 0.01 入场 100000（限价）止损 101000 目标 98500 ｜ 为什么不真做：把握不够 ｜ 结果：限价挂满 24 小时到期，一直没成交
                    记下它的那一轮没找到
                    它开着的那段时间没有同币同向的真单
                [S11] %s 记 ｜ BTCUSDT SHORT 数量 0.01 入场 100000（现价入场）止损 101000 目标 98500 ｜ 为什么不真做：把握不够 ｜ 结果：K 线拉不齐，算不出结果
                    记下它的那一轮没找到
                    它开着的那段时间没有同币同向的真单
                [S7] %s 记 ｜ BTCUSDT LONG 数量 0.01 入场 100000（现价入场）止损 99000 目标 101500 ｜ 为什么不真做：震荡里不追多 ｜ 结果：%s 到止损，-1.02R，要是做了净 -10.20 USDT
                    记下它的那一轮（决策 #321）对这个币的结论：看法：4h 看涨 动作：HOLD，不追多
                    它开着的那段时间同币同向的真单：[1] %s 开（在这一批单子里）、[2] %s 开（还拿着）
                """.formatted(TIME.format(Instant.ofEpochMilli(FROM - 22 * H)), TIME.format(Instant.ofEpochMilli(FROM - 20 * H)),
                TIME.format(Instant.ofEpochMilli(FROM + 2 * H)),
                TIME.format(Instant.ofEpochMilli(FROM + 6 * H)), TIME.format(Instant.ofEpochMilli(FROM + 3 * H)),
                TIME.format(Instant.ofEpochMilli(FROM + 4 * H))));
    }

    // ==================== 上次整理记忆定位 ====================

    @Test
    void lastReviewReturnsNullWhenNone() {
        when(decisionMapper.selectOne(any())).thenReturn(null);
        assertThat(assembler.lastReview(7L, 1)).isNull();

        AiTraderDecision review = new AiTraderDecision();
        review.setWakeTime(FROM);
        when(decisionMapper.selectOne(any())).thenReturn(review);
        assertThat(assembler.lastReview(7L, 1).getWakeTime()).isEqualTo(FROM);
    }

    // ==================== 盯盘布防 ====================

    /**
     * 期间布的条件、命中，以及得知命中那轮的交易动作与该币结论段都进块。
     * 动作记了时刻的前面带时刻，没记的不带；结论后面带那一轮写完的时刻
     */
    @Test
    void watchBlockListsHitsAndFollowUp() {
        AiTraderWatch hit = watch(31L, AiTraderWatch.CLOSE_ABOVE, FROM + H);
        hit.setStatus(AiTraderWatch.STATUS_FIRED);
        hit.setFiredAt(FROM + 3 * H);
        hit.setFiredPrice(new BigDecimal("63120"));
        hit.setWokeAt(FROM + 3 * H + 1);
        AiTraderWatch armed = watch(32L, AiTraderWatch.TOUCH_BELOW, FROM + 2 * H);
        when(watchStore.inWindow(7L, 1, FROM, TO)).thenReturn(List.of(hit, armed));
        when(watchStore.armed(7L, 1)).thenReturn(List.of(armed));
        AiTraderDecision woke = new AiTraderDecision();
        woke.setKind(AiTraderDecision.KIND_WATCH);
        long openedAt = FROM + 3 * H + 2 * 60_000L;
        long writtenAt = FROM + 3 * H + M5;
        woke.setCreatedAt(at(writtenAt));
        woke.setActionsJson("[{\"tool\":\"indicators\"},{\"tool\":\"open_position\",\"status\":\"ok\",\"at\":" + openedAt + "},{\"tool\":\"set_watch\",\"rejected\":\"太多\"},"
                + "{\"tool\":\"close_position\",\"status\":\"error\",\"error\":\"x\"}]");
        woke.setReasoning("先看结构…\n" + prompts.get(AgentLang.ZH, "trader.mark.conclusion")
                + "\n总评：顺势\n[BTCUSDT]\n判断：1h 收盘站上 63000，突破确认\n动作：开多 0.01\n等待：无\n[ETHUSDT]\n判断：跟随\n动作：HOLD\n等待：无");
        when(decisionMapper.selectOne(any())).thenReturn(woke);

        String block = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).watchBlock();

        assertThat(block).startsWith("【盯盘布防】")
                .contains("- 期间布防 2 条（BTCUSDT）；命中 1 条；整理记忆时仍在盯 1 条\n")
                .contains("- " + TIME.format(Instant.ofEpochMilli(FROM + 3 * H))
                        + " 命中：BTCUSDT 1h 收盘 63120 站上 63000 ｜ 布时备注：突破确认 ｜ 得知于 "
                        + TIME.format(Instant.ofEpochMilli(FROM + 3 * H + 1))
                        + "（WATCH）｜ 那轮对该币的交易动作：" + TIME.format(Instant.ofEpochMilli(openedAt))
                        + " open_position, set_watch（被拒）, close_position（失败） ｜ 那轮该币结论（"
                        + TIME.format(Instant.ofEpochMilli(writtenAt)) + " 写完）：判断：1h 收盘站上 63000，突破确认 动作：开多 0.01 等待：无");
    }

    @Test
    void watchFollowUpReportsEachReverseLegWithoutInventingAnOpening() {
        AiTraderWatch hit = watch(31L, AiTraderWatch.CLOSE_ABOVE, FROM + H);
        hit.setStatus(AiTraderWatch.STATUS_FIRED);
        hit.setFiredAt(FROM + 3 * H);
        hit.setFiredPrice(new BigDecimal("63120"));
        hit.setWokeAt(FROM + 3 * H + 1);
        when(watchStore.inWindow(7L, 1, FROM, TO)).thenReturn(List.of(hit));
        AiTraderDecision woke = new AiTraderDecision();
        woke.setKind(AiTraderDecision.KIND_WATCH);
        woke.setCreatedAt(at(FROM + 3 * H + M5));
        for (String openStatus : List.of("error", "unknown", "not_attempted")) {
            woke.setActionsJson("""
                    [{"tool":"reverse_position","status":"partial","result":{
                      "close":{"tool":"close_position","status":"ok"},
                      "open":{"tool":"open_position","status":"%s"}
                    }}]
                    """.formatted(openStatus));
            when(decisionMapper.selectOne(any())).thenReturn(woke);
            String label = switch (openStatus) {
                case "error" -> "失败";
                case "unknown" -> "结果未知";
                default -> "未发起";
            };
            assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).watchBlock())
                    .contains("那轮对该币的交易动作：close_position, open_position（" + label + "）");
        }
    }

    /**
     * 盯 BTC 价格、为 SOL 布的条件：算 SOL 布了条件；得知那轮的结论段取 SOL 的。
     * 命中时那一轮已经在跑、中途插话告诉它的：woke_at 是插进去那一刻，对不上哪一轮的 wake_time，按时段找那时在跑的那一轮，
     * 说明那一轮几点开始、几点告诉的，不说"得知于"；交易动作只列告诉它之后对 SOL 做的（仓位编号按计划认币）
     */
    @Test
    void watchBlockCountsConditionUnderItsOwnerAndMarksMidRoundHit() {
        AiTraderWatch hit = watch(41L, AiTraderWatch.CLOSE_ABOVE, FROM + H);
        hit.setForSymbol("SOLUSDT");
        hit.setStatus(AiTraderWatch.STATUS_FIRED);
        hit.setFiredAt(FROM + 3 * H);
        hit.setFiredPrice(new BigDecimal("63120"));
        long toldAt = FROM + 3 * H + 30_000L;
        hit.setWokeAt(toldAt);
        when(watchStore.inWindow(7L, 1, FROM, TO)).thenReturn(List.of(hit));
        when(watchStore.armed(7L, 1)).thenReturn(List.of());
        AiTraderPlan sol = new AiTraderPlan();
        sol.setPositionId(5L);
        sol.setSymbol("SOLUSDT");
        when(planMapper.selectList(any())).thenReturn(List.of(sol));
        AiTraderDecision woke = new AiTraderDecision();
        woke.setWakeTime(FROM + 2 * H);
        woke.setKind(AiTraderDecision.KIND_TRADE);
        long writtenAt = toldAt + 2 * 60_000L;
        woke.setCreatedAt(at(writtenAt));
        woke.setActionsJson("[{\"tool\":\"set_stop_loss\",\"args\":{\"positionId\":5},\"status\":\"ok\",\"at\":" + (toldAt - 60_000L) + "},"
                + "{\"tool\":\"close_position\",\"args\":{\"positionId\":5},\"status\":\"ok\",\"at\":" + (toldAt + 60_000L) + "},"
                + "{\"tool\":\"open_position\",\"args\":{\"symbol\":\"BTCUSDT\",\"side\":\"LONG\"},\"status\":\"ok\",\"at\":" + (toldAt + 90_000L) + "}]");
        woke.setReasoning(prompts.get(AgentLang.ZH, "trader.mark.conclusion")
                + "\n[SOLUSDT]\n判断：跟着 BTC 突破\n动作：HOLD\n等待：无");
        // 按 wake_time 对不上；按时段找到那时在跑的那一轮
        when(decisionMapper.selectOne(any())).thenReturn(null, woke);

        String block = assembler.assemble(trader(), FROM, TO, AgentLang.ZH).watchBlock();

        assertThat(block)
                .contains("- 期间布防 1 条（SOLUSDT）；命中 1 条；整理记忆时仍在盯 0 条\n")
                .contains("命中：BTCUSDT 1h 收盘 63120 站上 63000（为 SOLUSDT 布的）")
                .contains("命中时 " + TIME.format(Instant.ofEpochMilli(FROM + 2 * H)) + " 开始的那一轮（TRADE）正在跑，"
                        + TIME.format(Instant.ofEpochMilli(toldAt)) + " 中途告诉了它 ｜ 那轮在这之后对该币的交易动作："
                        + TIME.format(Instant.ofEpochMilli(toldAt + 60_000L)) + " close_position ｜")
                .contains("那轮该币结论（" + TIME.format(Instant.ofEpochMilli(writtenAt)) + " 写完）：判断：跟着 BTC 突破 动作：HOLD 等待：无")
                .doesNotContain("得知于");
    }

    /** 窗口里一条都没布也要说；命中了还没哪轮告诉过它的照样列出来 */
    @Test
    void watchBlockWithoutWatchesOrUnreportedHit() {
        when(watchStore.inWindow(7L, 1, FROM, TO)).thenReturn(List.of());
        when(watchStore.armed(7L, 1)).thenReturn(List.of());

        assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).watchBlock())
                .contains("- 期间布防 0 条（—）；命中 0 条；整理记忆时仍在盯 0 条\n");

        AiTraderWatch hit = watch(33L, AiTraderWatch.TOUCH_ABOVE, FROM + H);
        hit.setStatus(AiTraderWatch.STATUS_FIRED);
        hit.setFiredAt(FROM + 2 * H);
        hit.setFiredPrice(new BigDecimal("64000"));
        when(watchStore.inWindow(7L, 1, FROM, TO)).thenReturn(List.of(hit));

        assertThat(assembler.assemble(trader(), FROM, TO, AgentLang.ZH).watchBlock())
                .contains("命中：BTCUSDT 标记价 64000 触及 63000 以上 ｜ 布时备注：突破确认 ｜ 命中后还没有哪轮唤醒告诉过它");
    }

    private static AiTraderWatch watch(long id, String kind, long createdWakeTime) {
        AiTraderWatch w = new AiTraderWatch();
        w.setId(id);
        w.setTraderId(7L);
        w.setRoundNo(1);
        w.setSymbol("BTCUSDT");
        w.setForSymbol("BTCUSDT");
        w.setKind(kind);
        w.setLevel(new BigDecimal("63000"));
        w.setPeriod(kind.startsWith("CLOSE_") ? "1h" : null);
        w.setNote("突破确认");
        w.setStatus(AiTraderWatch.STATUS_ARMED);
        w.setCreatedWakeTime(createdWakeTime);
        return w;
    }
}
