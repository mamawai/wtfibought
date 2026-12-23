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

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 变动记录：订单、修订史、看法三处拼成一条线，先后对得上，不漏也不重 */
@InLang(AgentLang.ZH)
class ChangeLogTest {

    /** 醒来的时刻，开场白那一块从 13:00 开始 */
    private static final long NOW = at("21:00:00");

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderView.class);
    }

    private final AiTraderViewMapper viewMapper = mock(AiTraderViewMapper.class);
    private final SimTradeClient sim = mock(SimTradeClient.class);
    private final TraderPlanStore planStore = mock(TraderPlanStore.class);
    private final ChangeLog changeLog = new ChangeLog(sim, planStore, new TraderViews(viewMapper,
            mock(AiTraderDecisionMapper.class), new DecisionText(), mock(KlineHistoryStore.class), mock(TraderWatchStore.class)));

    private final AiTrader trader = new AiTrader();

    {
        trader.setId(51L);
        trader.setRoundNo(3);
        trader.setSimUserId(2073L);
        trader.setSymbols("BTCUSDT,SOLUSDT");
        changeLog.nowMs = () -> NOW;
    }

    /** beta 12-22 21:00 那一轮 BTC 的真实记录：看空、加仓、没把握、止损，一件一行 */
    @Test
    void 一天的变动按先后一件一行() {
        when(viewMapper.selectList(any())).thenReturn(List.of(
                view(1, "BTCUSDT", "08:04:18", null, null, "UNSURE", "DOWN", "RANGING"),
                view(2, "BTCUSDT", "13:29:57", "13:26:54", "45200.30000000", "DOWN", "DOWN", "RANGING"),
                view(3, "BTCUSDT", "16:39:56", "16:39:09", "45483.33538406", "UNSURE", "DOWN", "RANGING"),
                view(4, "BTCUSDT", "18:43:30", "18:42:32", "45599.90000000", "UNSURE", "UNSURE", "RANGING")));
        FuturesPositionDTO position = position(2899, "BTCUSDT", "SHORT", "45242.62295082", "11:11:07");
        close(position, "17:18:53", "-142.05");
        FuturesOrderResponse add = resting(9668, "OPEN_SHORT", "0.35", "44940", "14:05:18", "FILLED", "14:15:56");
        add.setPositionId(2899L);
        add.setStopLosses(List.of(new FuturesStopLoss("a", new BigDecimal("45640"), new BigDecimal("0.35"))));
        orders(resting(9660, "OPEN_SHORT", "0.56", "45950", "11:04:27", "CANCELLED", "13:29:27"),
                exit(9667, 2899, "CLOSE_SHORT", "TAKE_PROFIT", "0.14", "44732.31857143", "13:50:45"),
                add,
                resting(9669, "OPEN_SHORT", "0.45", "45220", "14:05:18", "CANCELLED", "15:03:22"),
                exit(9672, 2899, "CLOSE_SHORT", "STOP_LOSS", "0.61", "45648.5", "17:18:53"));
        AiTraderPlan plan = plan(2019, "BTCUSDT", "SHORT", 2899L, revision("14:04:50", "移动止损", "46680→45640"));
        plan.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(9668, true, "46680"))));

        assertThat(changeLog.recent(trader, "BTCUSDT", List.of(), () -> List.of(position), List.of(plan), NOW)).isEqualTo("""

                【近 8 小时变动记录】（代码从订单、计划的修订史和你写下的看法里逐件列出，按币分开、按发生的先后排，同一分钟里也是；影子单和盯盘条件不在这里）
                [BTCUSDT]
                - 12-22 13:26 看法 4h 不确定→看跌（当时标记价 45200.3）
                - 12-22 13:29 撤单 SHORT 0.56 @45950
                - 12-22 13:50 止盈带走 SHORT 0.14 @44732.31857143
                - 12-22 14:04 移动止损 SHORT 46680→45640
                - 12-22 14:05 挂单 SHORT 0.35 @44940
                - 12-22 14:05 挂单 SHORT 0.45 @45220
                - 12-22 14:15 加仓成交 SHORT 0.35 @44940，止损 45640
                - 12-22 15:03 撤单 SHORT 0.45 @45220
                - 12-22 16:39 看法 4h 看跌→不确定（当时标记价 45483.33538406）
                - 12-22 17:18 止损带走 SHORT 0.61 @45648.5，全部了结；12-22 11:11 开，均价 45242.62295082，净盈亏 -142.05
                - 12-22 18:42 看法 24h 看跌→不确定（当时标记价 45599.9）
                """);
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

        assertThat(rows(changeLog.recent(trader, null, List.of(), () -> List.of(position), List.of(), NOW))).containsExactly(
                "[BTCUSDT]",
                "- 12-22 14:02 看法 4h 看涨，24h 不确定，行情 震荡（当时标记价 100）",
                "- 12-22 14:03 开仓成交 LONG 1 @101",
                "- 12-22 14:03 挂单 LONG 2 @99",
                "- 12-22 14:30 看法 行情 震荡→单边",
                "- 12-22 15:00 止损带走 LONG 1 @95，全部了结；12-22 14:03 开，均价 101，净盈亏 -9.00",
                "- 12-22 15:00 撤单 LONG 2 @99（仓位了结，平台撤单）");
        PromptI18nAssertions.assertNoCjk("英文变动记录",
                en(() -> changeLog.recent(trader, null, List.of(), () -> List.of(position), List.of(), NOW)));
    }

    /**
     * 窗口之前挂的单在窗口里成交，只有成交那一行；挂上就成交的限价单不算挂过；只改了止损、还挂着的单只有挂单那一行；
     * 仓位过了终点才了结的，之前那次部分平仓不写成了结。止损价先看订单自己的，没有再看计划那一档。
     * 同一秒里连着成交两档，只有先成交的那张是开仓。同一次下单里有档没下成、平台撤回的那档带原因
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
        orders(batch, immediate, withdrawn,
                resting(32, "OPEN_LONG", "3", "98", "13:30:00", "PENDING", "13:40:00"),
                exit(33, 7, "CLOSE_LONG", "FILLED", "1", "105", "13:50:00"),
                filled(34, 8, "OPEN_SHORT", "1", "3000", "14:00:00"),
                filled(35, 8, "OPEN_SHORT", "2", "3001", "14:00:00"));
        AiTraderPlan btc = plan(1, "BTCUSDT", "LONG", 7L);
        btc.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(30, false, "90"), rung(31, true, "96"), rung(32, true, "90"))));
        // 开它的时候还有一张同方向挂单，那一档标的是加仓，仓位却是它开出来的
        AiTraderPlan eth = plan(2, "ETHUSDT", "SHORT", 8L);
        eth.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(34, true, "3100"), rung(35, false, "3100"))));

        assertThat(rows(changeLog.recent(trader, null, List.of(held), () -> List.of(older), List.of(btc, eth), NOW)))
                .containsExactly("[BTCUSDT]",
                        "- 12-22 13:10 同批成交 LONG 1 @100，止损 95",
                        "- 12-22 13:20 加仓成交 LONG 2 @102，止损 96",
                        "- 12-22 13:30 挂单 LONG 3 @98",
                        "- 12-22 13:45 挂单 LONG 4 @97",
                        "- 12-22 13:45 撤单 LONG 4 @97（同一次下单里有别的档没下成，平台撤回）",
                        "- 12-22 13:50 主动平仓 LONG 1 @105",
                        "[ETHUSDT]",
                        "- 12-22 14:00 开仓成交 SHORT 1 @3000，止损 3100",
                        "- 12-22 14:00 同批成交 SHORT 2 @3001，止损 3100");
    }

    /** 修订史两门语言写的都认，内容照抄；续立抄过去的那份不重复；委托人标了不算数的单子，成交、挂单、移止损都不列 */
    @Test
    void 移止损照修订史抄_不算数的不列() {
        String moved = revision("14:00:00", "移动止损", "100→98；仓位没确认改成");
        AiTraderPlan first = plan(1, "BTCUSDT", "LONG", null, moved, revision("14:01:00", "加仓", "旧论点被新论点覆盖"));
        AiTraderPlan carried = plan(2, "BTCUSDT", "LONG", null, moved,
                revision("14:05:00", "stop moved by standing order", "98→99"),
                revision("14:06:00", "移动止盈", "110(50%)→112(50%)"));
        AiTraderPlan ignored = plan(3, "ETHUSDT", "SHORT", 9L, revision("14:07:00", "移动止损", "3100→3000"));
        ignored.setStale(true);
        ignored.setEntriesJson(MAPPER.writeValueAsString(List.of(rung(41, false, "3100"))));
        FuturesPositionDTO position = position(9, "ETHUSDT", "SHORT", "3000", "14:02:00");
        orders(filled(40, 9, "OPEN_SHORT", "1", "3000", "14:02:00"),
                resting(41, "OPEN_SHORT", "1", "3050", "14:02:00", "CANCELLED", "14:03:00"));

        assertThat(rows(changeLog.recent(trader, null, List.of(position), List::of, List.of(carried, ignored, first), NOW)))
                .containsExactly("[BTCUSDT]",
                        "- 12-22 14:00 移动止损 LONG 100→98；仓位没确认改成",
                        "- 12-22 14:05 stop moved by standing order LONG 98→99",
                        "- 12-22 14:06 移动止盈 LONG 110(50%)→112(50%)");
    }

    /** 8 小时里没动过，和这次没取到，是两句话 */
    @Test
    void 没有变动和没取到分得开() {
        assertThat(rows(changeLog.recent(trader, null, List.of(), List::of, List.of(), NOW))).containsExactly("- 没有变动");
        when(sim.getOrdersBetween(anyLong(), anyLong(), anyLong())).thenThrow(new IllegalStateException("sim 没答上来"));
        assertThat(rows(changeLog.recent(trader, null, List.of(), List::of, List.of(), NOW))).containsExactly("- 这次没取到");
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
                    .put("type", "移动止损").put("change", "第" + i + "次")));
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
                .extracting(JsonNode::asString).containsExactly("[ETHUSDT]", "- 12-22 14:20 移动止损 SHORT 第241次");
        assertThatThrownBy(() -> tool.changeLog("2026-12-22 14:00", "2026-12-22 14:00", null))
                .hasMessage("from 要早于 to，你给的是从 2026-12-22 14:00 到 2026-12-22 14:00");
        assertThatThrownBy(() -> tool.changeLog("12-22 14:00", null, null))
                .hasMessage("from、to 要写成新加坡时间 yyyy-MM-dd HH:mm，你给了 12-22 14:00");
        assertThatThrownBy(() -> tool.changeLog("2026-12-22 13:00", null, "btc"))
                .hasMessage("这一段里没有 BTC 的变动，它也不是可交易的币。symbol 要写完整的币码，可交易的是 BTCUSDT,SOLUSDT");
        assertThat(MAPPER.readTree(tool.changeLog("2026-12-22 13:00", null, "SOLUSDT")).path("rows")).isEmpty();
    }

    // ==================== 造数据 ====================

    /** 12-22 这一天的时刻 */
    private static long at(String time) {
        return LocalDateTime.parse("2026-12-22T" + time).atZone(SGT.ZONE).toInstant().toEpochMilli();
    }

    /** 开场白那一块去掉块头剩下的行 */
    private static List<String> rows(String block) {
        List<String> lines = block.strip().lines().toList();
        return lines.subList(1, lines.size());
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

    private static String revision(String time, String type, String change) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("time", at(time)).put("type", type)
                .put("change", change).put("reason", "理由不进变动记录"));
    }

    private static PlanEntry rung(long orderId, boolean add, String stop) {
        PlanEntry e = new PlanEntry();
        e.setOrderId(orderId);
        e.setAdd(add);
        e.setStop(new BigDecimal(stop));
        return e;
    }
}
