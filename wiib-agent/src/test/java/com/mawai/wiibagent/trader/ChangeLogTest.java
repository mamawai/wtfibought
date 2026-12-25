package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.trader.ChangeLogWords.CHANGE;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 变动记录：订单、修订史、看法三处拼成一条线，先后对得上，不漏也不重 */
@InLang(AgentLang.ZH)
class ChangeLogTest {

    /** 醒来的时刻：开场白里开平仓从前一天 21:00 列起，别的从 13:00 列起 */
    private static final long NOW = at("21:00:00");

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderView.class);
    }

    private final AiTraderViewMapper viewMapper = mock(AiTraderViewMapper.class);
    private final SimTradeClient sim = mock(SimTradeClient.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    private final TraderViews views = new TraderViews(viewMapper, mock(AiTraderDecisionMapper.class), new DecisionText(),
            mock(KlineHistoryStore.class), mock(TraderWatchStore.class));
    private final ChangeLog changeLog = new ChangeLog(sim, planStore, views);

    private final AiTrader trader = new AiTrader();

    {
        trader.setId(51L);
        trader.setRoundNo(3);
        trader.setSimUserId(2073L);
        trader.setSymbols("BTCUSDT,SOLUSDT");
        changeLog.nowMs = () -> NOW;
    }

    /**
     * beta 12-22 21:00 那一轮 BTC 的真实记录：开空、看空、加仓、没把握、止损，一件一行，动了仓位的写做完还剩多少。
     * 原因和破例接在行尾：看法的原因每行都写，同一次下单的破例只写在最早那行。一次挂的两档并成一行。
     * 8 小时以前那条看法里，只有震荡现在还在用，只列这一项
     */
    @Test
    void 一天的变动按先后一件一行() {
        AiTraderView bearish = view(2, "BTCUSDT", "13:29:57", "13:26:54", "45200.30000000", "DOWN", "DOWN", "RANGING");
        AiTraderView unsure = view(3, "BTCUSDT", "16:39:56", "16:39:09", "45483.33538406", "UNSURE", "DOWN", "RANGING");
        AiTraderView daily = view(4, "BTCUSDT", "18:43:30", "18:42:32", "45599.90000000", "UNSURE", "UNSURE", "RANGING");
        bearish.setReason("13:00 放量跌破，卖墙没撤");
        unsure.setReason("只有价格变了");
        daily.setReason("只有价格变了");
        when(viewMapper.selectList(any())).thenReturn(List.of(
                view(1, "BTCUSDT", "08:04:18", null, null, "UNSURE", "DOWN", "RANGING"), bearish, unsure, daily));
        FuturesPositionDTO position = position(2899, "BTCUSDT", "SHORT", "45242.62295082", "11:11:07");
        close(position, "17:18:53", "-142.05");
        FuturesOrderResponse open = resting(9659, "OPEN_SHORT", "0.4", "45650", "11:04:27", "FILLED", "11:11:07");
        open.setPositionId(2899L);
        FuturesOrderResponse add = resting(9668, "OPEN_SHORT", "0.35", "44940", "14:05:18", "FILLED", "14:15:56");
        add.setPositionId(2899L);
        add.setStopLosses(List.of(new FuturesStopLoss("a", new BigDecimal("45640"), new BigDecimal("0.35"))));
        orders(open, resting(9660, "OPEN_SHORT", "0.56", "45950", "11:04:27", "CANCELLED", "13:29:27"),
                exit(9667, 2899, "CLOSE_SHORT", "TAKE_PROFIT", "0.14", "44732.31857143", "13:50:45"),
                add,
                resting(9669, "OPEN_SHORT", "0.45", "45220", "14:05:18", "CANCELLED", "15:03:22"),
                exit(9672, 2899, "CLOSE_SHORT", "STOP_LOSS", "0.61", "45648.5", "17:18:53"));
        AiTraderPlan plan = plan(2019, "BTCUSDT", "SHORT", 2899L, revision("14:04:50", "移动止损", "46680→45640", "第一档落袋，剩下的保本"));
        PlanEntry cancelled = rung(9660, false, "46680");
        cancelled.setReason("离现价太远");
        plan.setEntriesJson(MAPPER.writeValueAsString(List.of(thesis(rung(9659, false, "46680"), "RANGE", "无"), cancelled,
                thesis(rung(9668, true, "46680"), "PULLBACK", "等的 44,700 还没跌破，卖墙先堆上来了"),
                thesis(rung(9669, true, "46680"), "PULLBACK", "等的 44,700 还没跌破，卖墙先堆上来了"))));

        assertThat(recent("BTCUSDT", List.of(), List.of(position), plan)).containsOnly(Map.entry("BTCUSDT", List.of(
                "- 12-22 08:04 看法 行情 震荡",
                "- 12-22 11:11 仓位 开仓 SHORT 0.4 @45650，止损 46680，RANGE，行情 震荡",
                "- 12-22 13:26 看法 4h 不确定→看跌（当时标记价 45200.3）。原因：13:00 放量跌破，卖墙没撤",
                "- 12-22 13:29 撤单 SHORT 0.56 @45950。原因：离现价太远",
                "- 12-22 13:50 仓位 止盈带走 SHORT 0.14 @44732.32；还剩 0.26",
                "- 12-22 14:04 仓位 移动止损 SHORT 46680→45640。原因：第一档落袋，剩下的保本",
                "- 12-22 14:05 挂单 加仓 SHORT 0.35 @44940 / 0.45 @45220。破例：等的 44,700 还没跌破，卖墙先堆上来了",
                "- 12-22 14:15 仓位 加仓 SHORT 0.35 @44940，止损 45640，PULLBACK，行情 震荡；共 0.61，均价 45242.62",
                "- 12-22 15:03 撤单 SHORT 0.45 @45220",
                "- 12-22 16:39 看法 4h 看跌→不确定（当时标记价 45483.34）。原因：只有价格变了",
                "- 12-22 17:18 仓位 止损带走 SHORT 0.61 @45648.5；全部了结，12-22 11:11 开，均价 45242.62，净盈亏 -142.05",
                "- 12-22 18:42 看法 24h 看跌→不确定（当时标记价 45599.9）。原因：只有价格变了")));
    }

    /**
     * 动了仓位的列 24 小时，别的列 8 小时；现在还拿着的从开仓那一笔列起，哪怕是三天前开的，中间移过的止损也在。
     * 现在在用的看法更早定下的也列：4h、24h、行情各从改成它的那一条算，只写还在用的那几项，后来又写了一遍的不算改；换掉的老币不列。
     * 24 小时之前开、这期间平的，只有平仓那一行，做完什么样照样从开仓累起
     */
    @Test
    void 仓位列一天_还拿着的从开仓列起_别的列8小时() {
        when(viewMapper.selectList(any())).thenReturn(List.of(view(1, "BTCUSDT", "12-18T09:00:00", null, null, "DOWN", "UP", null),
                view(2, "BTCUSDT", "12-20T09:00:00", null, null, "UP", "DOWN", null), view(4, "XRPUSDT", "12-20T09:30:00", null, null, "UP", null, null),
                view(5, "BTCUSDT", "12-21T09:00:00", null, null, "UP", "UP", null), view(6, "BTCUSDT", "14:00:00", null, null, "UP", null, null)));
        FuturesPositionDTO held = position(7, "BTCUSDT", "LONG", "100", "12-19T10:00:00");
        FuturesPositionDTO reduced = position(8, "ETHUSDT", "SHORT", "3000", "12-21T15:00:00");
        close(reduced, "12-22T09:00:00", "20");
        FuturesPositionDTO gone = position(9, "ETHUSDT", "SHORT", "3000", "12-20T08:00:00");
        close(gone, "12-21T20:59:59", "-5");
        FuturesOrderResponse lastExit = exit(45, 8, "CLOSE_SHORT", "TAKE_PROFIT", "1", "2950", "12-22T09:00:00");
        lastExit.setSymbol("ETHUSDT");
        FuturesOrderResponse firstExit = exit(44, 8, "CLOSE_SHORT", "TAKE_PROFIT", "2", "2970", "12-21T21:00:00");
        firstExit.setSymbol("ETHUSDT");
        FuturesOrderResponse goneExit = exit(41, 9, "CLOSE_SHORT", "STOP_LOSS", "1", "3010", "12-21T20:59:59");
        goneExit.setSymbol("ETHUSDT");
        orders(filled(40, 7, "OPEN_LONG", "2", "100", "12-19T10:00:00"), goneExit, filled(42, 8, "OPEN_SHORT", "3", "3000", "12-21T15:00:00"),
                firstExit, lastExit);

        assertThat(recent(null, List.of(held), List.of(reduced, gone),
                plan(1, "BTCUSDT", "LONG", 7L, revision("12:59:59", "移动止损", "90→95", "跟上来")))).containsOnly(
                Map.entry("BTCUSDT", List.of("- 12-19 10:00 仓位 开仓 LONG 2 @100",
                        "- 12-20 09:00 看法 4h 看跌→看涨",
                        "- 12-21 09:00 看法 24h 看跌→看涨",
                        "- 12-22 12:59 仓位 移动止损 LONG 90→95。原因：跟上来")),
                Map.entry("ETHUSDT", List.of(
                        "- 12-21 21:00 仓位 止盈带走 SHORT 2 @2970；还剩 1",
                        "- 12-22 09:00 仓位 止盈带走 SHORT 1 @2950；全部了结，12-21 15:00 开，均价 3000，净盈亏 20.00")));
        verify(sim).getOrdersBetween(2073L, at("12-19T09:59:59"), at("21:00:01"));
    }

    /**
     * 早就了结的仓位不算：ETH 是三天前开、今早平的，为了从它开仓那一笔累起，订单要往前多取；
     * 更早开、前天就平掉的 BTC 于是只取到后半截，先减后加正好是零，算进来连均价都算不出
     */
    @Test
    void 早就了结的仓位只取到后半截的单子不算() {
        FuturesPositionDTO eth = position(8, "ETHUSDT", "SHORT", "3000", "12-19T10:00:00");
        close(eth, "12-22T09:00:00", "20");
        FuturesPositionDTO btc = position(7, "BTCUSDT", "LONG", "100", "12-18T10:00:00");
        close(btc, "12-20T10:00:00", "5");
        FuturesOrderResponse ethExit = exit(44, 8, "CLOSE_SHORT", "TAKE_PROFIT", "1", "2950", "12-22T09:00:00");
        ethExit.setSymbol("ETHUSDT");
        orders(filled(40, 8, "OPEN_SHORT", "1", "3000", "12-19T10:00:00"), filled(41, 7, "OPEN_LONG", "1", "101", "12-19T12:00:00"),
                exit(42, 7, "CLOSE_LONG", "TAKE_PROFIT", "2", "110", "12-19T14:00:00"),
                filled(43, 7, "OPEN_LONG", "1", "102", "12-19T16:00:00"), ethExit);

        assertThat(recent(null, List.of(), List.of(eth, btc))).containsOnly(Map.entry("ETHUSDT", List.of(
                "- 12-22 09:00 仓位 止盈带走 SHORT 1 @2950；全部了结，12-19 10:00 开，均价 3000，净盈亏 20.00")));
        verify(sim).getOrdersBetween(2073L, at("12-19T09:59:59"), at("21:00:01"));
    }

    /**
     * 两处时刻会骗人：看法存库比开仓晚，按进交易决策段那一刻排到开仓前面，没记那一刻的按存库时刻、不写价；
     * 连带撤掉的挂单和仓位了结是同一刻，平仓单却晚写几十毫秒，了结排在撤单前面。英文一行中文都没有
     */
    @Test
    void 看法排在它引出的开仓前面_了结排在连带撤单前面() {
        when(viewMapper.selectList(any())).thenReturn(List.of(
                view(1, "BTCUSDT", "14:04:54", "14:02:43", "100", "UP", "UNSURE", "RANGING"),
                view(2, "BTCUSDT", "14:30:00", null, null, null, "UNSURE", "TRENDING")));
        FuturesPositionDTO position = position(7, "BTCUSDT", "LONG", "101", "14:03:57");
        close(position, "15:00:00", "-9");
        FuturesOrderResponse pending = resting(20, "OPEN_LONG", "2", "99", "14:03:57", "CANCELLED", "15:00:00");
        pending.setCancelReason("GROUP_CLOSED");
        FuturesOrderResponse stopped = exit(22, 7, "CLOSE_LONG", "STOP_LOSS", "1", "95", "15:00:00");
        stopped.setCreatedAt(stopped.getCreatedAt().plusNanos(30_000_000));
        orders(pending, filled(21, 7, "OPEN_LONG", "1", "101", "14:03:57"), stopped);

        assertThat(recent(null, List.of(), List.of(position)).get("BTCUSDT")).containsExactly(
                "- 12-22 14:02 看法 4h 看涨，24h 不确定，行情 震荡（当时标记价 100）",
                "- 12-22 14:03 仓位 开仓 LONG 1 @101",
                "- 12-22 14:03 挂单 LONG 2 @99",
                "- 12-22 14:30 看法 行情 震荡→单边",
                "- 12-22 15:00 仓位 止损带走 LONG 1 @95；全部了结，12-22 14:03 开，均价 101，净盈亏 -9.00",
                "- 12-22 15:00 撤单 LONG 2 @99（仓位了结，平台撤单）");
        PromptI18nAssertions.assertNoCjk("英文变动记录",
                en(() -> CHANGE.header() + recent(null, List.of(), List.of(position))));
    }

    /**
     * 窗口之前挂的单在窗口里成交，只有成交那一行；挂上就成交的限价单不算挂过；只改了止损、还挂着的单只有挂单那一行；
     * 仓位过了终点才了结的，之前那次部分平仓不写成了结。止损价先看订单自己的，没有再看计划那一档。
     * 是同批还是加仓，看和开仓那张是不是同一次下的单。同一次下单里有档没下成、平台撤回的那档带原因。
     * 主动平仓的理由取修订史里时刻挨着它的那一条
     */
    @Test
    void 成交分开仓加仓同批_窗口边上的不写错() {
        FuturesPositionDTO older = position(7, "BTCUSDT", "LONG", "101", "12:00:30");
        close(older, "22:00:00", "5");
        FuturesPositionDTO held = position(8, "ETHUSDT", "SHORT", "3000", "14:00:00");
        FuturesOrderResponse batch = resting(30, "OPEN_LONG", "1", "100", "12:00:30", "FILLED", "13:10:00");
        batch.setPositionId(7L);
        batch.setStopLosses(List.of(new FuturesStopLoss("a", new BigDecimal("95"), BigDecimal.ONE)));
        FuturesOrderResponse immediate = filled(31, 7, "OPEN_LONG", "2", "102", "13:20:00");
        immediate.setOrderType("LIMIT");
        immediate.setLimitPrice(new BigDecimal("103"));
        FuturesOrderResponse withdrawn = resting(36, "OPEN_LONG", "4", "97", "13:45:00", "CANCELLED", "13:45:01");
        withdrawn.setCancelReason("BATCH_WITHDRAWN");
        // 先挂的后成交，要按做完的先后累
        orders(exit(33, 7, "CLOSE_LONG", "FILLED", "1", "105", "13:50:00"), batch,
                filled(29, 7, "OPEN_LONG", "1", "101", "12:00:30"), immediate, withdrawn,
                resting(32, "OPEN_LONG", "3", "98", "13:30:00", "PENDING", "13:40:00"),
                filled(34, 8, "OPEN_SHORT", "1", "3000", "14:00:00"),
                filled(35, 8, "OPEN_SHORT", "2", "3001", "14:00:00"));
        AiTraderPlan btc = plan(1, "BTCUSDT", "LONG", 7L, revision("13:49:00", "平仓", "1", "上一次平的"),
                revision("13:50:01", "平仓", "1", "前高受阻"));
        btc.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(30, false, "90"), rung(31, true, "96"), rung(32, true, "90"))));
        // 开它的时候还有一张同方向挂单，那一档标的是加仓，仓位却是它开出来的
        AiTraderPlan eth = plan(2, "ETHUSDT", "SHORT", 8L);
        eth.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(34, true, "3100"), rung(35, false, "3100"))));

        assertThat(recent(null, List.of(held), List.of(older), btc, eth)).containsOnly(
                Map.entry("BTCUSDT", List.of(
                        "- 12-22 12:00 仓位 开仓 LONG 1 @101",
                        "- 12-22 13:10 仓位 同批成交 LONG 1 @100，止损 95；共 2，均价 100.5",
                        "- 12-22 13:20 仓位 加仓 LONG 2 @102，止损 96；共 4，均价 101.25",
                        "- 12-22 13:30 挂单 加仓 LONG 3 @98",
                        "- 12-22 13:45 挂单 加仓 LONG 4 @97",
                        "- 12-22 13:45 撤单 LONG 4 @97（同一次下单里有别的档没下成，平台撤回）",
                        "- 12-22 13:50 仓位 主动平仓 LONG 1 @105；还剩 3。原因：前高受阻")),
                Map.entry("ETHUSDT", List.of(
                        "- 12-22 14:00 仓位 开仓 SHORT 1 @3000，止损 3100",
                        "- 12-22 14:00 仓位 同批成交 SHORT 2 @3001，止损 3100；共 3，均价 3000.667")));
    }

    /**
     * 修订史两门语言写的都认（旧的英文移止盈 target moved 也认），内容照抄；续立抄过去的那份不重复；委托人标了不算数的单子，成交、挂单、移止损都不列。
     * 理由压成一行，超过 100 字的截掉后面
     */
    @Test
    void 移止损照修订史抄_不算数的不列() {
        String moved = revision("14:00:00", "移动止损", "100→98；仓位没确认改成", "一\n" + "长".repeat(99));
        AiTraderPlan first = plan(1, "BTCUSDT", "LONG", null, moved, revision("14:01:00", "加仓", "旧论点被新论点覆盖", "加仓不在这里"));
        AiTraderPlan carried = plan(2, "BTCUSDT", "LONG", null, moved,
                revision("14:05:00", "stop moved by standing order", "98→99", "lock it in"),
                revision("14:06:00", "移动止盈", "110(50%)→112(50%)", "往外挪"),
                revision("14:08:00", "target moved", "112(50%)→113(50%)", "wider"));
        AiTraderPlan ignored = plan(3, "ETHUSDT", "SHORT", 9L, revision("14:07:00", "移动止损", "3100→3000", "不算数"));
        ignored.setStale(true);
        ignored.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(41, false, "3100"))));
        FuturesPositionDTO position = position(9, "ETHUSDT", "SHORT", "3000", "14:02:00");
        orders(filled(40, 9, "OPEN_SHORT", "1", "3000", "14:02:00"),
                resting(41, "OPEN_SHORT", "1", "3050", "14:02:00", "CANCELLED", "14:03:00"));

        assertThat(recent(null, List.of(position), List.of(), carried, ignored, first)).containsOnly(Map.entry("BTCUSDT", List.of(
                "- 12-22 14:00 仓位 移动止损 LONG 100→98；仓位没确认改成。原因：一 " + "长".repeat(98) + "…",
                "- 12-22 14:05 仓位 stop moved by standing order LONG 98→99。原因：lock it in",
                "- 12-22 14:06 仓位 移动止盈 LONG 110(50%)→112(50%)。原因：往外挪",
                "- 12-22 14:08 仓位 target moved LONG 112(50%)→113(50%)。原因：wider")));
    }

    /** 没动过是空的，这次没取到是 null */
    @Test
    void 没有变动和没取到分得开() {
        assertThat(recent(null, List.of(), List.of())).isEmpty();
        when(sim.getOrdersBetween(anyLong(), anyLong(), anyLong())).thenThrow(new IllegalStateException("sim 没答上来"));
        assertThat(recent(null, List.of(), List.of())).isNull();
    }

    /**
     * 两段接着查，一条看法只在一段里：21:02 定下、21:04 才存库的，算 21:02 的。
     * 看法多取一轮的时间，订单的终点多放一秒，晚存进库的才取得到
     */
    @Test
    @SuppressWarnings("unchecked")
    void 看法按定下的时刻归到一段里() {
        when(viewMapper.selectList(any())).thenReturn(List.of(
                view(1, "BTCUSDT", "21:04:54", "21:02:43", "45157.35", "DOWN", "DOWN", "RANGING")));
        ChangeLog.ChangeLogTool tool = changeLog.toolFor(trader);

        assertThat(MAPPER.readTree(tool.changeLog("2026-12-22 21:00", "2026-12-22 21:03", null)).path("rows"))
                .extracting(JsonNode::asString)
                .containsExactly("[BTCUSDT]", "- 12-22 21:02 看法 4h 看跌，24h 看跌，行情 震荡（当时标记价 45157.35）");
        verify(sim).getOrdersBetween(2073L, at("21:00:00"), at("21:03:01"));
        ArgumentCaptor<LambdaQueryWrapper<AiTraderView>> query = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(viewMapper).selectList(query.capture());
        query.getValue().getTargetSql();
        assertThat(query.getValue().getParamNameValuePairs().values()).contains(at("21:18:00"));

        assertThat(MAPPER.readTree(tool.changeLog("2026-12-22 21:03", "2026-12-22 21:10", null)).path("rows")).isEmpty();
    }

    /**
     * 工具一次列不完：全部币混在一起从起点截，截在整分钟上，照 next 接着查，两次拼起来正好是全部。
     * to 不填到现在；symbol 只看一个币；起点不早于终点、时刻或币码写得不对的，报错里写明怎么写。
     * 可交易的币没动过是空表，不算写错；换掉的老币有记录就照给
     */
    @Test
    void 查询工具列不完时接着查不漏不重() {
        // 从 13:00 起每 20 秒一条，BTC、ETH 轮着来，一共 250 条
        List<String> btc = new ArrayList<>();
        List<String> eth = new ArrayList<>();
        for (int i = 0; i < 250; i++) {
            (i % 2 == 0 ? btc : eth).add(MAPPER.writeValueAsString(MAPPER.createObjectNode().put("time", at("13:00:00") + i * 20_000L)
                    .put("type", "移动止损").put("change", "第" + i + "次").put("reason", "理由" + i)));
        }
        when(planStore.listAll(51L, 3)).thenReturn(List.of(plan(1, "BTCUSDT", "LONG", null, btc.toArray(String[]::new)),
                plan(2, "ETHUSDT", "SHORT", null, eth.toArray(String[]::new))));
        ChangeLog.ChangeLogTool tool = changeLog.toolFor(trader);

        JsonNode page = MAPPER.readTree(tool.changeLog("2026-12-22 13:00", null, null));
        assertThat(page.path("to").asString()).isEqualTo("2026-12-22 21:00");
        // 第 201 条在 14:06:40，这一分钟的三条都留给下一次
        assertThat(page.path("next").asString()).isEqualTo("2026-12-22 14:06");
        assertThat(page.path("remaining").asInt()).isEqualTo(52);
        JsonNode rest = MAPPER.readTree(tool.changeLog("2026-12-22 14:06", "2026-12-22 21:00", " "));
        assertThat(rest.path("remaining").asInt()).isZero();
        assertThat(rest.has("next")).isFalse();
        List<String> listed = new ArrayList<>();
        page.path("rows").forEach(r -> listed.add(r.asString()));
        rest.path("rows").forEach(r -> listed.add(r.asString()));
        assertThat(listed.stream().filter(r -> r.startsWith("- "))).hasSize(250).doesNotHaveDuplicates();

        assertThat(MAPPER.readTree(tool.changeLog("2026-12-22 14:20", "2026-12-22 14:21", "ethusdt")).path("rows"))
                .extracting(JsonNode::asString).containsExactly("[ETHUSDT]", "- 12-22 14:20 仓位 移动止损 SHORT 第241次。原因：理由241");
        assertThatThrownBy(() -> tool.changeLog("2026-12-22 14:00", "2026-12-22 14:00", null))
                .hasMessage("from 要早于 to，你给的是从 2026-12-22 14:00 到 2026-12-22 14:00");
        assertThatThrownBy(() -> tool.changeLog("12-22 14:00", null, null))
                .hasMessage("from、to 要写成新加坡时间 yyyy-MM-dd HH:mm，你给了 12-22 14:00");
        assertThatThrownBy(() -> tool.changeLog("2026-12-22 13:00", null, "btc"))
                .hasMessage("这一段里没有 BTC 的变动，它也不是可交易的币。symbol 要写完整的币码，可交易的是 BTCUSDT,SOLUSDT");
        assertThat(MAPPER.readTree(tool.changeLog("2026-12-22 13:00", null, "SOLUSDT")).path("rows")).isEmpty();
    }

    // ==================== 造数据 ====================

    /** 只写时刻的是 12-22 这一天，别的日子写成 12-19T10:00:00 */
    private static long at(String time) {
        return LocalDateTime.parse("2026-" + (time.contains("T") ? time : "12-22T" + time)).atZone(SGT.ZONE).toInstant().toEpochMilli();
    }

    private Map<String, List<String>> recent(String symbol, List<FuturesPositionDTO> open, List<FuturesPositionDTO> closed,
                                             AiTraderPlan... plans) {
        return changeLog.recent(trader, symbol, open, () -> closed, List.of(plans), views.settled(trader, NOW), NOW);
    }

    private void orders(FuturesOrderResponse... orders) {
        when(sim.getOrdersBetween(anyLong(), anyLong(), anyLong())).thenReturn(List.of(orders));
    }

    /** decided 为 null 是没记下进交易决策段那一刻的 */
    private static AiTraderView view(long id, String symbol, String written, String decided, String price, String dir4h,
                                     String dir24h, String regime) {
        AiTraderView v = new AiTraderView();
        v.setId(id);
        v.setSymbol(symbol);
        v.setWrittenAt(at(written));
        v.setDecidedAt(decided == null ? null : at(decided));
        v.setDecidedPrice(price == null ? null : new BigDecimal(price));
        v.setDir4h(dir4h);
        v.setDir24h(dir24h);
        v.setRegime(regime);
        return v;
    }

    private static FuturesPositionDTO position(long id, String symbol, String side, String entry, String opened) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(id);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setEntryPrice(new BigDecimal(entry));
        p.setCreatedAt(DbTime.localOf(at(opened)));
        p.setUpdatedAt(p.getCreatedAt());
        return p;
    }

    private static void close(FuturesPositionDTO p, String closed, String pnl) {
        p.setUpdatedAt(DbTime.localOf(at(closed)));
        p.setClosedPnl(new BigDecimal(pnl));
    }

    private static FuturesOrderResponse order(long id, String side, String status, String qty, String created, String updated) {
        FuturesOrderResponse o = new FuturesOrderResponse();
        o.setOrderId(id);
        o.setOrderSide(side);
        o.setOrderType("MARKET");
        o.setStatus(status);
        o.setQuantity(new BigDecimal(qty));
        o.setCreatedAt(DbTime.localOf(at(created)));
        o.setUpdatedAt(DbTime.localOf(at(updated)));
        return o;
    }

    /** 挂过的限价单：有冻结金额；撤掉的默认是它自己撤的 */
    private static FuturesOrderResponse resting(long id, String side, String qty, String price, String created, String status,
                                                String updated) {
        FuturesOrderResponse o = order(id, side, status, qty, created, updated);
        o.setSymbol("BTCUSDT");
        o.setOrderType("LIMIT");
        o.setLimitPrice(new BigDecimal(price));
        o.setFilledPrice(new BigDecimal(price));
        o.setFrozenAmount(BigDecimal.TEN);
        o.setCancelReason("USER");
        return o;
    }

    /** 当场成交的开仓单 */
    private static FuturesOrderResponse filled(long id, long positionId, String side, String qty, String price, String time) {
        FuturesOrderResponse o = order(id, side, "FILLED", qty, time, time);
        o.setSymbol(positionId == 7 ? "BTCUSDT" : "ETHUSDT");
        o.setPositionId(positionId);
        o.setFilledPrice(new BigDecimal(price));
        return o;
    }

    private static FuturesOrderResponse exit(long id, long positionId, String side, String status, String qty, String price,
                                             String time) {
        FuturesOrderResponse o = order(id, side, status, qty, time, time);
        o.setSymbol("BTCUSDT");
        o.setPositionId(positionId);
        o.setFilledPrice(new BigDecimal(price));
        return o;
    }

    private static AiTraderPlan plan(long id, String symbol, String side, Long positionId, String... revisions) {
        AiTraderPlan p = new AiTraderPlan();
        p.setId(id);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setPositionId(positionId);
        p.setRevisionsJson(revisions.length == 0 ? null
                : MAPPER.writeValueAsString(Arrays.stream(revisions).map(MAPPER::readTree).toList()));
        return p;
    }

    private static String revision(String time, String type, String change, String reason) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("time", at(time)).put("type", type)
                .put("change", change).put("reason", reason));
    }

    /** 下单时写的论点标签、行情判断（都是震荡）和破例 */
    private static PlanEntry thesis(PlanEntry rung, String playType, String offPlan) {
        rung.setPlayType(playType);
        rung.setMarketState("RANGING");
        rung.setOffPlan(offPlan);
        return rung;
    }

    private static PlanEntry rung(long orderId, boolean add, String stop) {
        PlanEntry e = new PlanEntry();
        e.setOrderId(orderId);
        e.setAdd(add);
        e.setStop(new BigDecimal(stop));
        return e;
    }
}
