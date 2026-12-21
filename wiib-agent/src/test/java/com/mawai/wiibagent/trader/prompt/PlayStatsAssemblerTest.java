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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 论点战绩统计单测：数字必须对——模型只许复述，代码错一位就是给指令生成器喂假账。
 * 配对走 TradePairing.pairAll 同一套算法，这里重点验 stale 的"配对后过滤"语义。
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

    /**
     * 5 笔一样的分档单：首批三档只成交了第一档，之后加过一次仓（入场上下文里记的是加仓那一单的市价）。入场方式按首批算是分档
     */
    @Test
    void ladderBucketUsesInitialEntries() {
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        for (int n = 0; n < 5; n++) {
            long open = T0 + n * 7200_000L;
            AiTraderPlan plan = plan("PULLBACK", open, false); plan.setPositionId(open);
            plan.setEntryCtxJson("{\"orderType\":\"MARKET\"}");
            List<PlanEntry> entries = new ArrayList<>();
            String[] prices = {"100", "98", "96", "101"}, quantities = {"3", "4", "3", "1"};
            for (int i = 0; i < 4; i++) {
                var entry = new PlanEntry();
                entry.setLimitPrice(new BigDecimal(prices[i])); entry.setQuantity(new BigDecimal(quantities[i]));
                entry.setStop(new BigDecimal(i == 3 ? "99" : "94")); entry.setPlacedAt(open); entry.setClosedAt(open);
                entry.setStatus(i == 0 || i == 3 ? "FILLED" : "CANCELLED"); entry.setAdd(i == 3);
                if ("FILLED".equals(entry.getStatus())) { entry.setFilledPrice(entry.getLimitPrice()); entry.setFee(new BigDecimal("0.06")); }
                entries.add(entry);
            }
            PlanEntry.save(plan, entries);
            plans.add(plan);
            positions.add(pos("-10", open));
        }
        when(planMapper.selectList(any())).thenReturn(plans);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);

        assertThat(assembler.assemble(trader(), AgentLang.ZH)).contains("按入场方式：分档 5笔 0胜5负 合计-50.00 USDT");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("ladder 5 trades, 0W 5L, total -50.00 USDT");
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
     * 止盈到达、最近 10 笔两行。11 笔多单入场 100、止损 98（R=2），最近的在前：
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
                .contains("最近 10 笔：做多 10笔 4胜6负 合计+55.00 USDT\n");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("Last 10 trades: long 10 trades, 4W 6L, total +55.00 USDT\n");
    }

    /**
     * 按方向和方向对账：5 笔多单 3 胜 2 负合计 +35，1 笔空单样本不足；各笔开仓那根收在 100。
     * 多单开仓后整 4h 那根收在 101 / 99 / 101 / 100 / 101（100 那笔不算走了），整 24h 那根 102 / 98 / 还没有 / 101 / 99；
     * 空单 4h 收在 99、24h 收在 101
     */
    @Test
    void bucketsBySideAndChecksDirection() {
        String[][] trades = {
                // 方向、盈亏、4h 那根收盘、24h 那根收盘
                {"LONG", "10", "101", "102"}, {"LONG", "-5", "99", "98"}, {"LONG", "20", "101", null},
                {"LONG", "-5", "100", "101"}, {"LONG", "15", "101", "99"}, {"SHORT", "-8", "99", "101"}};
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        List<KlineBar> bars = new ArrayList<>();
        for (int i = 0; i < trades.length; i++) {
            String[] t = trades[i];
            long open = T0 + (trades.length - i) * 2 * 86_400_000L;
            FuturesPositionDTO p = pos(t[1], open);
            p.setSide(t[0]);
            p.setEntryPrice(new BigDecimal("100"));
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setSide(t[0]);
            plans.add(pl);
            bars.add(flatBar(open, "100"));
            bars.add(flatBar(open + 4 * 3_600_000L, t[2]));
            if (t[3] != null) {
                bars.add(flatBar(open + 24 * 3_600_000L, t[3]));
            }
        }
        bars.sort(java.util.Comparator.comparingLong(KlineBar::openTime));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("按方向：做多 5笔 3胜2负 合计+35.00 USDT ｜ 做空 1笔（样本不足）\n")
                .contains("一样的不算走了）：做多 4h 3/5、24h 2/4 ｜ 做空 4h 1/1、24h 0/1\n")
                .contains("最近 6 笔：做多 5笔 3胜2负 合计+35.00 USDT ｜ 做空 1笔（样本不足）\n");
        assertThat(assembler.assemble(trader(), AgentLang.EN))
                .contains("By side: long 5 trades, 3W 2L, total +35.00 USDT | short 1 trades (insufficient sample)\n")
                .contains("unchanged does not count as moved): long 4h 3/5, 24h 2/4 | short 4h 1/1, 24h 0/1\n");
    }

    /** 开高低收都是 close 的一根 5m */
    private static KlineBar flatBar(long at, String close) {
        BigDecimal c = new BigDecimal(close);
        return new KlineBar(at, at + 299_999L, c, c, c, c, BigDecimal.ONE);
    }

    /** 按开仓时写的行情判断分桶：单边、震荡、说不准、老计划没写的这个顺序，空桶不列，样本不足的只给笔数 */
    @Test
    void bucketsByMarketStateAtEntry() {
        String[] states = {"RANGING", "RANGING", "RANGING", "RANGING", "RANGING", "TRENDING", null};
        String[] pnls = {"-10", "20", "-10", "-10", "15", "30", "7"};
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        for (int i = 0; i < states.length; i++) {
            long open = T0 + i * 7200_000L;
            positions.add(pos(pnls[i], open));
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setMarketState(states[i]);
            plans.add(pl);
        }
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("按开仓时的行情判断：单边 1笔（样本不足） ｜ 震荡 5笔 2胜3负 合计+5.00 USDT ｜ 没写 1笔（样本不足）\n");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("By market state at entry: trending 1 trades "
                + "(insufficient sample) | ranging 5 trades, 2W 3L, total +5.00 USDT | not written 1 trades (insufficient sample)\n");
    }

    /**
     * 按进场位置分桶：开仓那根之前 12 根 5m 里逆着方向的极值，
     * 到首批最早成交那一档的成交价，是首开时记的 1h ATR（2）的几倍。
     * 五笔各隔一天开，K 线只铺各自开仓前的 12 根：多单首批最早成交在 101（加仓那档不算）、之前最低 100，0.5 倍；
     * 没有逐档记录的多单按入场价 103 算、之前最低 100，1.5 倍；空单入场 97、之前最高 99，正好 1 倍；
     * 没记 ATR 的、开仓前 12 根缺一根的算不出
     */
    @Test
    void bucketsByEntryLocationInOneHourAtr() {
        String atr = "{\"orderType\":\"MARKET\",\"atr1h\":2,\"openAtr1h\":2}";
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        List<KlineBar> bars = new ArrayList<>();
        String[][] trades = {
                // 方向、入场价、开仓上下文、开仓前 12 根的高 / 低、其中一根的极值、铺几根
                {"LONG", "100.8", atr, "101", "100.5", "100", "12"},
                {"LONG", "103", atr, "101", "100.5", "100", "12"},
                {"SHORT", "97", atr, "98.5", "98", "99", "12"},
                {"LONG", "100", null, "101", "100.5", "100", "12"},
                {"LONG", "100", atr, "101", "100.5", "100", "11"}};
        for (int i = 0; i < trades.length; i++) {
            String[] t = trades[i];
            long open = T0 + (trades.length - i) * 86_400_000L;
            FuturesPositionDTO p = pos(i % 2 == 0 ? "10" : "-5", open);
            p.setSide(t[0]);
            p.setEntryPrice(new BigDecimal(t[1]));
            positions.add(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            pl.setSide(t[0]);
            pl.setEntryCtxJson(t[2]);
            plans.add(pl);
            boolean isLong = "LONG".equals(t[0]);
            for (int k = 0; k < Integer.parseInt(t[6]); k++) {
                // 第 3 根是逆着方向的那个极值
                BigDecimal high = new BigDecimal(!isLong && k == 2 ? t[5] : t[3]);
                BigDecimal low = new BigDecimal(isLong && k == 2 ? t[5] : t[4]);
                long at = open - (12 - k) * 300_000L;
                bars.add(new KlineBar(at, at + 299_999L, low, high, low, low, BigDecimal.ONE));
            }
        }
        // 第一笔有逐档记录：首批两档，最早成交的那档在 101；更早成交的加仓档不算
        PlanEntry add = filled("105", positions.getFirst().getId() - 60_000L);
        add.setAdd(true);
        PlanEntry.save(plans.getFirst(), List.of(add, filled("100.5", positions.getFirst().getId() + 600_000L),
                filled("101", positions.getFirst().getId())));
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assemble(trader(), AgentLang.ZH)).contains("按进场位置（开仓前 12 根 5m 里逆着这一单方向的极值，"
                + "到首批成交价的距离是首开时 1h ATR 的几倍）：不到 1 倍 1笔（样本不足） ｜ 1～1.5 倍 1笔（样本不足） ｜ "
                + "1.5 倍以上 1笔（样本不足）；另 2 笔算不出\n");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains(": under 1x 1 trades (insufficient sample) | "
                + "1x to 1.5x 1 trades (insufficient sample) | 1.5x and over 1 trades (insufficient sample); "
                + "cannot be worked out for 2 more\n");
    }

    /** 首批的一档：在 time 那一刻以 price 成交，止损 95 */
    private static PlanEntry filled(String price, long time) {
        PlanEntry e = new PlanEntry();
        e.setLimitPrice(new BigDecimal(price));
        e.setStop(new BigDecimal("95"));
        e.setQuantity(BigDecimal.ONE);
        e.setPlacedAt(time);
        e.setStatus("FILLED");
        e.setFilledPrice(new BigDecimal(price));
        e.setClosedAt(time);
        return e;
    }

    /**
     * 亏损离场之后：只数平仓满 24 小时、首批设了止盈（104）的亏损单，出场后那段从平仓那根的下一根 5m 起、齐了是 287 根。
     * 出场后齐的三笔多单：一笔出场后 2 小时到过 104.5，一笔 10 小时后才到 105，一笔 24 小时内最高 103、开盘在整 24 小时的那根才到 110；
     * 出场后不齐的一笔不数进笔数、另报笔数（它 10 分钟后就到过 104.5）；赚的、没设止盈的、平仓还不满 24 小时的不数
     */
    @Test
    void afterLosingExitsCountsFirstTargetReachedWithin4hAnd24h() {
        long day = 86_400_000L;
        assembler.nowMs = () -> T0 + 10 * day;
        Object[][] trades = {
                // 开仓时刻、盈亏、有没有止盈、出场后那段铺不铺满、出场后的高点：平仓那根之后第几根、最高价
                {T0, "-10", true, true, new Object[][]{{24, "104.5"}}},
                {T0 + 3 * day, "-10", true, true, new Object[][]{{120, "105"}}},
                {T0 + 5 * day, "-10", true, false, new Object[][]{{2, "104.5"}}},
                {T0 + 6 * day, "-10", true, true, new Object[][]{{6, "103"}, {288, "110"}}},
                {T0 + 7 * day, "20", true, false, new Object[][]{{1, "106"}}},
                {T0 + 8 * day, "-10", false, false, new Object[][]{{1, "106"}}},
                {T0 + 9 * day, "-10", true, false, new Object[][]{}}};
        List<FuturesPositionDTO> positions = new ArrayList<>();
        List<AiTraderPlan> plans = new ArrayList<>();
        List<KlineBar> bars = new ArrayList<>();
        for (Object[] t : trades) {
            long open = (long) t[0];
            FuturesPositionDTO p = pos((String) t[1], open);
            p.setEntryPrice(new BigDecimal("100"));
            p.setClosedPrice(new BigDecimal("99"));
            positions.addFirst(p);
            AiTraderPlan pl = plan("PULLBACK", open, false);
            if ((boolean) t[2]) {
                pl.setTakeProfitsJson("[{\"price\":104,\"percent\":100}]");
            }
            plans.addFirst(pl);
            Map<Integer, String> highs = new HashMap<>();
            for (Object[] h : (Object[][]) t[4]) {
                highs.put((int) h[0], (String) h[1]);
            }
            // pos() 的平仓时刻是开仓后 1 小时，正好落在一根 5m 的开头；铺满的铺到第 287 根，其余只有列出来的那几根
            long closeBar = open + 3_600_000L;
            for (int k = 1; k <= 288; k++) {
                String high = highs.get(k);
                if (high != null || (boolean) t[3] && k < 288) {
                    long at = closeBar + k * 300_000L;
                    bars.add(new KlineBar(at, at + 299_999L, new BigDecimal("100"), new BigDecimal(high == null ? "101" : high),
                            new BigDecimal("99"), new BigDecimal("100"), BigDecimal.ONE));
                }
            }
        }
        when(historyStore.load(eq("BTCUSDT"), eq("5m"), anyLong(), anyLong())).thenReturn(bars);
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(positions);
        when(planMapper.selectList(any())).thenReturn(plans);

        assertThat(assembler.assemble(trader(), AgentLang.ZH)).contains("亏损离场之后（平仓满 24 小时、首批设了止盈的亏损单 3 笔）："
                + "出场后 4 小时内价格到过第一档止盈 1 笔，24 小时内到过 2 笔；另 1 笔出场后 K 线不齐、算不出\n");
        assertThat(assembler.assemble(trader(), AgentLang.EN)).contains("After losing exits (3 losing trades closed at least "
                + "24h ago whose initial entry set a take-profit): price reached the first take-profit rung within 4h of the "
                + "exit in 1, within 24h in 2; cannot be worked out for 1 more whose candles after the exit are incomplete\n");
    }

    /** 一边不够样本线的最近几笔只给笔数，没做过的那边不列；一笔都没设止盈就没有止盈到达那一行 */
    @Test
    void recentLineUnderTheSampleLineGivesCountsOnly() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos("10", T0), pos("-5", T0 + 7200_000L)));
        when(planMapper.selectList(any())).thenReturn(List.of(plan("PULLBACK", T0, false), plan("PULLBACK", T0 + 7200_000L, false)));

        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .contains("最近 2 笔：做多 2笔（样本不足）\n")
                .doesNotContain("止盈到达");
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

    /** 无已平仓位 / 全配不上计划 → null，这一块缺席 */
    @Test
    void returnsNullWhenNoPairedTrades() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of());
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();

        when(simTradeClient.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(pos("10", T0)));
        when(planMapper.selectList(any())).thenReturn(List.of());
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();
    }

    /** sim 抖一下不许把指令生成器带崩：统计块缺席即可 */
    @Test
    void returnsNullOnSimFailure() {
        when(simTradeClient.getClosedPositions(eq(99L), anyInt()))
                .thenThrow(new IllegalStateException("sim down"));
        assertThat(assembler.assemble(trader(), AgentLang.ZH)).isNull();
    }
}
