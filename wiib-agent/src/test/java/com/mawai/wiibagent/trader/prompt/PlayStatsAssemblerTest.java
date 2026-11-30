package com.mawai.wiibagent.trader.prompt;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 论点战绩统计单测：数字必须对——模型只许复述，代码错一位就是给决策喂假账。
 * 配对走 ReviewMaterialAssembler.bestMatch 同一套算法，这里重点验 stale 的"配对后过滤"语义。
 */
class PlayStatsAssemblerTest {

    private static final long T0 = 1785110400000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
    }

    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);

    private final KlineHistoryStore historyStore = mock(KlineHistoryStore.class);

    private final PlayStatsAssembler assembler =
            new PlayStatsAssembler(simTradeClient, planMapper, new PromptCatalog(), new CaseFileBuilder(historyStore));

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        return t;
    }

    private static LocalDateTime at(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    /** 一笔已平多单，仓位编号就用开仓时刻 */
    private static FuturesPositionDTO pos(String pnl, long openMs) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(openMs);
        p.setSymbol("BTCUSDT");
        p.setSide("LONG");
        p.setStatus("CLOSED");
        p.setClosedPnl(new BigDecimal(pnl));
        p.setCreatedAt(at(openMs));
        p.setUpdatedAt(at(openMs + 3600_000L));
        return p;
    }

    private static AiTraderPlan plan(String playType, long openedWakeTime, boolean stale) {
        AiTraderPlan pl = new AiTraderPlan();
        pl.setSymbol("BTCUSDT");
        pl.setSide("LONG");
        pl.setPlayType(playType);
        pl.setStatus(AiTraderPlan.STATUS_CLOSED);
        pl.setOpenedWakeTime(openedWakeTime);
        pl.setStale(stale);
        return pl;
    }

    @Test
    void ladderBucketAndManagementSummaryUseInitialEntriesAndCountAdds() {
        AiTraderPlan plan = plan("PULLBACK", T0, false); plan.setPositionId(1L);
        plan.setEntryCtxJson("{\"orderType\":\"MARKET\"}"); plan.setStopLossPrice(new BigDecimal("99"));
        List<PlanEntry> entries = new ArrayList<>();
        String[] prices = {"100", "98", "96", "101"}, quantities = {"3", "4", "3", "1"};
        for (int i = 0; i < 4; i++) {
            var entry = new PlanEntry();
            entry.setLimitPrice(new BigDecimal(prices[i])); entry.setQuantity(new BigDecimal(quantities[i]));
            entry.setStop(new BigDecimal(i == 3 ? "99" : "94")); entry.setPlacedAt(T0); entry.setClosedAt(T0);
            entry.setStatus(i == 0 || i == 3 ? "FILLED" : "CANCELLED"); entry.setAdd(i == 3);
            if ("FILLED".equals(entry.getStatus())) { entry.setFilledPrice(entry.getLimitPrice()); entry.setFee(new BigDecimal("0.06")); }
            entries.add(entry);
        }
        PlanEntry.save(plan, entries);
        FuturesPositionDTO position = pos("-10", T0); position.setId(1L); position.setEntryPrice(new BigDecimal("100.25"));
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(position));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), eq(T0), anyLong())).thenReturn(List.of(
                new KlineBar(T0, T0 + 299999, new BigDecimal("100"), new BigDecimal("101"), new BigDecimal("99"), new BigDecimal("100"), BigDecimal.ONE),
                new KlineBar(T0 + 300000, T0 + 599999, new BigDecimal("100"), new BigDecimal("101"), new BigDecimal("93"), new BigDecimal("94"), BigDecimal.ONE)));
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).contains("分档 1笔");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("ladder 1 trades");
        var replays = List.of(new CaseFileBuilder(historyStore).replay(position, plan));
        assertThat(assembler.replayLines(replays, AgentLang.ZH)).contains("实际合计-0.25R", "其中 1 笔中途加过仓");
        assertThat(assembler.replayLines(replays, AgentLang.EN)).contains("actual total -0.25R", "1 of them were added to along the way");
    }

    /** 按标签聚合：达样本线的给胜负与盈亏合计，不足的只列笔数 */
    @Test
    void groupsByPlayTypeWithWinsAndPnl() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        // 6 笔 PULLBACK：4 胜 2 负，合计 +120.50
        String[] pnls = {"50", "40", "30", "10.50", "-5", "-5"};
        for (int i = 0; i < pnls.length; i++) {
            long open = T0 + i * 7200_000L;
            positions.add(pos(pnls[i], open));
            plans.add(plan("PULLBACK", open, false));
        }
        // 2 笔 NEWS：样本不足
        for (int i = 0; i < 2; i++) {
            long open = T0 + (10 + i) * 7200_000L;
            positions.add(pos("20", open));
            plans.add(plan("NEWS", open, false));
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(out).contains("最近8笔");
        assertThat(out).contains("PULLBACK：6笔 4胜2负 盈亏合计+120.50 USDT");
        assertThat(out).contains("NEWS：2笔（样本不足，不作参考）");
        // 排序按笔数降序：PULLBACK 行在 NEWS 行之前
        assertThat(out.indexOf("PULLBACK")).isLessThan(out.indexOf("NEWS"));
        // 没有一笔记了入场方式：不出那一行
        assertThat(out).doesNotContain("按入场方式");
    }

    /** 按入场方式分桶：限价 5 笔达样本线给胜负与合计，市价 2 笔只给笔数，没记方式的另计 */
    @Test
    void bucketsByEntryTypeFromEntryContext() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        String[] limitPnls = {"50", "40", "-10", "30", "-5"};
        for (int i = 0; i < limitPnls.length; i++) {
            long open = T0 + i * 7200_000L;
            positions.add(pos(limitPnls[i], open));
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setEntryCtxJson("{\"orderType\":\"LIMIT\",\"leverage\":10}");
            plans.add(pl);
        }
        for (int i = 0; i < 2; i++) {
            long open = T0 + (10 + i) * 7200_000L;
            positions.add(pos("-20", open));
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setEntryCtxJson("{\"orderType\":\"MARKET\",\"leverage\":10}");
            plans.add(pl);
        }
        long open = T0 + 20 * 7200_000L;
        positions.add(pos("7", open));
        plans.add(plan("PULLBACK", open, false));
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(out).contains("PULLBACK：8笔 4胜4负 盈亏合计+72.00 USDT");
        assertThat(out).contains("按入场方式：限价 5笔 3胜2负 合计+105.00 USDT ｜ 市价 2笔（样本不足）；另 1 笔未记录入场方式");
    }

    /** 按币分桶：标签合计是正的，拆到币上一个亏一个样本不足；笔数多的币在前 */
    @Test
    void bucketsBySymbol() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        // 前 2 笔 ETH 各 +100，后 5 笔 BTC 合计 -75
        String[] btcPnls = {"-30", "-20", "10", "-40", "5"};
        for (int i = 0; i < 7; i++) {
            long open = T0 + i * 7200_000L;
            String symbol = i < 2 ? "ETHUSDT" : "BTCUSDT";
            FuturesPositionDTO p = pos(i < 2 ? "100" : btcPnls[i - 2], open);
            p.setSymbol(symbol);
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setSymbol(symbol);
            plans.add(pl);
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(out).contains("PULLBACK：7笔 4胜3负 盈亏合计+125.00 USDT");
        assertThat(out).contains("按币：BTCUSDT 5笔 2胜3负 合计-75.00 USDT ｜ ETHUSDT 2笔（样本不足）\n");
    }

    /**
     * 止盈到达、最近 10 笔两行，开仓时的行情判断不再分桶。11 笔多单入场 100、止损 98（R=2），最近的在前：
     * 前 6 笔里第 3 笔赚 20、其余各亏 10，再 3 笔各赚 30（没设止盈），1 笔亏 5，最早 1 笔赚 15。
     * 设了止盈 104 的 8 笔里，第 3 笔和最早那笔持仓期间到过 104；没到的 6 笔里，第 1 笔和第 10 笔途中到过 +0.5R
     */
    @Test
    void targetReachAndRecentLines() {
        String[] pnls = {"-10", "-10", "20", "-10", "-10", "-10", "30", "30", "30", "-5", "15"};
        String[] highs = {"102", "100.5", "104.5", "100.5", "100.5", "100.5", null, null, null, "101.5", "105"};
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        // 这批单子的 K 线一次取回，旧在前
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < pnls.length; i++) {
            long open = T0 + (pnls.length - i) * 7200_000L;
            FuturesPositionDTO p = pos(pnls[i], open);
            p.setEntryPrice(new BigDecimal("100"));
            p.setClosedPrice(new BigDecimal("99"));
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setStopLossPrice(new BigDecimal("98"));
            if (highs[i] != null) {
                pl.setTakeProfitsJson("[{\"price\":104,\"percent\":100}]");
                // 成交那根只认收盘 100，下一根的最高价就是持仓期间的最有利价
                bars.addAll(0, List.of(
                        new KlineBar(open, open + 299_999L, new BigDecimal("100"), new BigDecimal("100.2"),
                                new BigDecimal("99.8"), new BigDecimal("100"), BigDecimal.ONE),
                        new KlineBar(open + 300_000L, open + 599_999L, new BigDecimal("100"), new BigDecimal(highs[i]),
                                new BigDecimal("99.5"), new BigDecimal("100"), BigDecimal.ONE)));
            }
            plans.add(pl);
        }
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("止盈到达（止盈档按首批下单时设的，加仓时改的不算）：设了止盈 8 笔，持仓期间到过第一档 2 笔；没到的 6 笔里，途中到过 +0.5R 的 2 笔\n")
                .contains("最近 10 笔：4胜6负 合计+55.00 USDT\n")
                .doesNotContain("行情判断");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("Last 10 trades: 4W 6L, total +55.00 USDT\n");
    }

    /** 不够样本线的最近几笔只给笔数；一笔都没设止盈就没有止盈到达那一行 */
    @Test
    void recentLineUnderTheSampleLineGivesCountsOnly() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos("10", T0), pos("-5", T0 + 7200_000L)));
        when(planMapper.selectList(any())).thenReturn(List.of(plan("PULLBACK", T0, false), plan("PULLBACK", T0 + 7200_000L, false)));

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("最近 2 笔（样本不足，不给胜负）\n")
                .doesNotContain("止盈到达");
    }

    /**
     * 单币轮只给两行：止盈到达只算这个币，最近几笔算全部币；按标签、入场方式、按币那几行不给。
     * 两笔 BTC 多单入场 100、止损 98、止盈 104：新的那笔最高到过 104.5，旧的只到 100.5；一笔 ETH 也到过止盈，不算进 BTC 那一行
     */
    @Test
    void symbolBlockGivesThatSymbolsTargetReachAndTheRecentTradesOfEverySymbol() {
        long ethOpen = T0 + 2 * 7200_000L, btcNew = T0 + 7200_000L;
        FuturesPositionDTO eth = pos("-5", ethOpen);
        eth.setSymbol("ETHUSDT");
        List<FuturesPositionDTO> positions = List.of(eth, pos("20", btcNew), pos("-10", T0));
        List<AiTraderPlan> plans = new ArrayList<>();
        for (FuturesPositionDTO p : positions) {
            p.setEntryPrice(new BigDecimal("100"));
            p.setClosedPrice(new BigDecimal("99"));
            AiTraderPlan pl = plan("PULLBACK", p.getId(), false);
            pl.setSymbol(p.getSymbol());
            pl.setStopLossPrice(new BigDecimal("98"));
            pl.setTakeProfitsJson("[{\"price\":104,\"percent\":100}]");
            plans.add(pl);
        }
        when(historyStore.load(eq("ETHUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars(ethOpen, "105"));
        List<KlineBar> btcBars = new ArrayList<>(bars(T0, "100.5"));
        btcBars.addAll(bars(btcNew, "104.5"));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(btcBars);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assembleForSymbol(trader(), "BTCUSDT", AgentLang.ZH))
                .startsWith("————— 本局战绩（代码统计，盈亏已计入手续费与资金费；止盈到达只算 BTCUSDT 的单子，最近几笔算全部币；")
                .contains("：设了止盈 2 笔，持仓期间到过第一档 1 笔；没到的 1 笔里，途中到过 +0.5R 的 0 笔\n")
                .contains("最近 3 笔（样本不足，不给胜负）\n")
                .doesNotContain("PULLBACK").doesNotContain("按入场方式").doesNotContain("按币");
        assertThat(assembler.assembleForSymbol(trader(), "BTCUSDT", AgentLang.EN))
                .contains("take-profit reach counts BTCUSDT trades only");
    }

    /** 一笔单子开仓那根和下一根 5m：开仓那根收在 100，下一根最高到 high */
    private static List<KlineBar> bars(long open, String high) {
        return List.of(
                new KlineBar(open, open + 299_999L, new BigDecimal("100"), new BigDecimal("100.2"),
                        new BigDecimal("99.8"), new BigDecimal("100"), BigDecimal.ONE),
                new KlineBar(open + 300_000L, open + 599_999L, new BigDecimal("100"), new BigDecimal(high),
                        new BigDecimal("99.5"), new BigDecimal("100"), BigDecimal.ONE));
    }

    /**
     * 重放汇总：5 笔多单入场 100、止损 98（R=2）、目标 106，开仓后那根 5m 最低 97.5、最高 100.5。
     * 止损原样被打（-1R），放宽到 1.5 倍以上没碰到；每笔净 -10、开仓数量 5，实际 = -10 ÷ (5×2) = -1R。
     * 复盘素材和指令生成器要的那份带这两行，交易员开场白那份不带。
     */
    @Test
    void replaySummaryCountsOutcomesPerStopWidth() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long open = T0 + i * 7200_000L;
            FuturesPositionDTO p = pos("-10", open);
            p.setEntryPrice(new BigDecimal("100"));
            p.setOpenedQuantity(new BigDecimal("5"));
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setStopLossPrice(new BigDecimal("98"));
            pl.setTakeProfitsJson("[{\"price\":106,\"percent\":100}]");
            plans.add(pl);
            when(historyStore.load(eq("BTCUSDT"), eq("5m"), eq(open), anyLong())).thenReturn(List.of(
                    new KlineBar(open + 300_000L, open + 599_999L, new BigDecimal("100"), new BigDecimal("100.5"),
                            new BigDecimal("97.5"), new BigDecimal("98"), BigDecimal.ONE)));
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assembleWithReplay(trader(), AgentLang.ZH);

        assertThat(out).contains("原计划不动重放 5笔（")
                .contains("：止损原样 到目标0 止损5 未决0 合计-5.20R ｜ 止损1.5倍 到目标0 止损0 未决5 合计+0R ｜ "
                        + "止损2倍 到目标0 止损0 未决5 合计+0R ｜ 止损3倍 到目标0 止损0 未决5 合计+0R\n")
                // 没有加过仓的单子，管理动作行不带加仓那半句
                .contains("管理动作 5笔：实际合计-5.00R，原计划不动合计-5.20R（两边都已扣手续费、都不含资金费）\n");
        assertThat(out.indexOf("管理动作")).isLessThan(out.indexOf("样本少时"));

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("PULLBACK：5笔 0胜5负 盈亏合计-50.00 USDT")
                .doesNotContain("原计划不动", "管理动作");
    }

    /**
     * stale 计划必须先配对占位再被过滤：把它从配对池里提前拿掉，
     * 它的仓位就会错配到同 symbol/side 的别的计划上，统计的盈亏合计会被顶乱。
     */
    @Test
    void stalePlanExcludedButStillConsumesPairing() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        // stale 的 REVERSAL：亏 -100，开仓时刻在最前
        positions.add(pos("-100", T0));
        plans.add(plan("REVERSAL", T0, true));
        // 5 笔正常 PULLBACK：合计 +100.50
        String[] pnls = {"10", "20", "30", "-5", "45.50"};
        for (int i = 0; i < pnls.length; i++) {
            long open = T0 + (i + 1) * 7200_000L;
            positions.add(pos(pnls[i], open));
            plans.add(plan("PULLBACK", open, false));
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assemble(trader(), AgentLang.ZH);

        // stale 那笔整体消失（标签不出现、-100 不进任何合计），正常五笔的账一分不乱
        assertThat(out).doesNotContain("REVERSAL");
        assertThat(out).contains("最近5笔");
        assertThat(out).contains("PULLBACK：5笔 4胜1负 盈亏合计+100.50 USDT");
    }

    /**
     * 精确趟归位：绑了 position_id 的计划不受时间就近摆布——亏单的 -100 必须挂在
     * 自己的 REVERSAL 名下，不许把贴着它开仓时刻的 PULLBACK 顶下水。
     */
    @Test
    void positionIdJoinKeepsPnlUnderRightPlay() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        // 5 笔 PULLBACK 各 +10，id 绑定
        for (int i = 0; i < 5; i++) {
            long open = T0 + i * 7200_000L;
            FuturesPositionDTO p = pos("10", open);
            p.setId((long) (i + 1));
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setPositionId((long) (i + 1));
            plans.add(pl);
        }
        // 亏 -100 的 REVERSAL：开仓时刻故意造得跟第一笔 PULLBACK 一样近，仅靠 id 区分
        FuturesPositionDTO loser = pos("-100", T0);
        loser.setId(6L);
        positions.add(loser);
        AiTraderPlan reversal = plan("REVERSAL", T0, false);
        reversal.setPositionId(6L);
        plans.add(reversal);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        String out = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(out).contains("PULLBACK：5笔 5胜0负 盈亏合计+50.00 USDT");
        assertThat(out).contains("REVERSAL：1笔");
    }

    /** 无已平仓位 / 全配不上计划 → null，不注入 */
    @Test
    void returnsNullWhenNoPairedTrades() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of());
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();

        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos("10", T0)));
        when(planMapper.selectList(any())).thenReturn(List.of());
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();
    }

    /** sim 抖一下不许把唤醒带崩：统计块缺席即可 */
    @Test
    void returnsNullOnSimFailure() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt()))
                .thenThrow(new IllegalStateException("sim down"));
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();
    }
}
