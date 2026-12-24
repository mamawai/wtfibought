package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.FuturesOpenRequest;
import com.mawai.wiibcommon.dto.FuturesOrderProtectionRequest;
import com.mawai.wiibcommon.dto.FuturesCloseRequest;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.dto.FuturesStopLossRequest;
import com.mawai.wiibcommon.dto.FuturesTakeProfitRequest;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.FuturesTakeProfit;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibquant.external.sim.SimOrderRetry;
import com.mawai.wiibcommon.dto.FuturesBracket;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibagent.mapper.AiTraderWatchMapper;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.dto.PaperOrderRequest;
import com.mawai.wiibcommon.dto.PaperOrderView;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.context.ApplicationEventPublisher;
import java.util.Arrays;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.mawai.wiibagent.trader.trade.GuardWords.GUARD;
import static com.mawai.wiibagent.trader.trade.RejectWords.REJECT;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 交易工具直测：止损挪动、止盈分档与可选、预案动作对着账户的校验、计划不可改写只可修订留痕。
 * 这些约束是"计划=事前承诺"的工具层执行——提示词只能劝，工具拒绝才是真禁止。
 */
@InLang(AgentLang.ZH)
class TradeToolsTest {

    private static final MessageCatalog MESSAGES = new MessageCatalog();

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderWatch.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderShadow.class);
    }

    /** 本轮截止时间：默认给足，只有专门验"超时后拒发"的用例才把它设到过去 */
    private static final long DEADLINE = System.currentTimeMillis() + 600_000;

    private final SimTradeClient simTradeClient = mock(SimTradeClient.class);
    private final AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
    private final AiTraderWatchMapper watchMapper = mock(AiTraderWatchMapper.class);
    private final EntryContext entryContext = mock(EntryContext.class);
    private final TraderWatchStore watchStore = new TraderWatchStore(watchMapper, mock(ApplicationEventPublisher.class));
    private final TraderPlanStore planStore = new TraderPlanStore(planMapper,
            new TransactionTemplate(mock(PlatformTransactionManager.class)), simTradeClient);
    private final AccountGate gate = new AccountGate();
    private final AiTraderShadowMapper shadowMapper = mock(AiTraderShadowMapper.class);
    private final TraderShadowStore shadowStore = new TraderShadowStore(shadowMapper, simTradeClient);
    private final TradeTools tools = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
            sym -> new BigDecimal("100000"),
            planStore, watchStore,
            new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                    new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
            MESSAGES, entryContext, () -> true, _ -> "DOWN", gate, shadowStore);

    /** 布盯盘：这只 trader 只交易 BTCUSDT，条件都挂在它名下 */
    private String setWatch(String symbol, List<WatchSpec> watches) {
        return tools.setWatch(symbol, watches, "BTCUSDT");
    }

    @BeforeEach
    void ladderFixtures() {
        when(simTradeClient.getEquity(99L)).thenReturn(new BigDecimal("10000"));
        when(simTradeClient.getBrackets(any())).thenReturn(Map.of("BTCUSDT", List.of(
                new FuturesBracket(1, BigDecimal.ZERO, new BigDecimal("1000000000"), 150, BigDecimal.ZERO, BigDecimal.ZERO))));
        when(planMapper.selectByIdForUpdate(anyLong())).thenAnswer(_ -> planMapper.selectOne(null));
    }

    /** 多单：入场10万，当前止损9.5万、止盈11万 */
    private FuturesPositionDTO longPosition() {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(5L);
        p.setSymbol("BTCUSDT");
        p.setSide("LONG");
        p.setQuantity(new BigDecimal("0.01"));
        p.setEntryPrice(new BigDecimal("100000"));
        p.setStopLosses(List.of(new FuturesStopLoss("s1", new BigDecimal("95000"), new BigDecimal("0.01"))));
        p.setTakeProfits(List.of(new FuturesTakeProfit("t1", new BigDecimal("110000"), new BigDecimal("0.01"))));
        p.setCreatedAt(LocalDateTime.of(2026, 8, 6, 18, 0));
        return p;
    }

    private AiTraderPlan existingPlan() {
        AiTraderPlan plan = new AiTraderPlan();
        plan.setId(21L);
        plan.setTraderId(7L);
        plan.setRoundNo(1);
        plan.setSymbol("BTCUSDT");
        plan.setSide("LONG");
        plan.setPlayType("BREAKOUT");
        plan.setSignalsUsed("突破前高");
        plan.setInvalidationCondition("1h收盘跌回98000下方");
        plan.setStopLossPrice(new BigDecimal("95000"));
        plan.setTakeProfitsJson("[{\"price\":110000,\"percent\":100}]");
        plan.setOpenedWakeTime(1785168000000L);
        return plan;
    }

    private FuturesOrderResponse pendingEntry(long id, String price, String stop, String qty) {
        FuturesOrderResponse order = new FuturesOrderResponse();
        order.setOrderId(id); order.setSymbol("BTCUSDT"); order.setOrderSide("OPEN_LONG");
        order.setGroupId("group"); order.setStatus("PENDING"); order.setLimitPrice(new BigDecimal(price)); order.setQuantity(new BigDecimal(qty));
        order.setStopLosses(List.of(new FuturesStopLoss("s" + id, new BigDecimal(stop), order.getQuantity())));
        order.setUpdatedAt(LocalDateTime.of(2026, 8, 6, 18, 5));
        return order;
    }

    private AiTraderPlan groupPlan() {
        AiTraderPlan plan = existingPlan(); plan.setOrderGroup("group"); plan.setStatus(AiTraderPlan.STATUS_LIVE);
        when(planMapper.selectOne(any())).thenReturn(plan);
        return plan;
    }

    @Test
    void cancelOrderRequiresReasonAndMarksEntryWithRevision() {
        AiTraderPlan plan = groupPlan();
        PlanEntry entry = new PlanEntry(); entry.setOrderId(11L); entry.setStatus("PENDING");
        entry.setLimitPrice(new BigDecimal("99000")); entry.setQuantity(new BigDecimal("0.01"));
        PlanEntry second = new PlanEntry(); second.setOrderId(12L); second.setStatus("PENDING");
        second.setLimitPrice(new BigDecimal("98000")); second.setQuantity(new BigDecimal("0.02"));
        PlanEntry.save(plan, List.of(entry, second));
        FuturesOrderResponse cancelled = pendingEntry(11, "99000", "95000", "0.01"); cancelled.setStatus("CANCELLED");
        when(simTradeClient.cancelOrder(99L, 11L)).thenReturn(cancelled);
        FuturesOrderResponse cancelledSecond = pendingEntry(12, "98000", "95000", "0.02"); cancelledSecond.setStatus("CANCELLED");
        when(simTradeClient.cancelOrder(99L, 12L)).thenReturn(cancelledSecond);
        when(simTradeClient.cancelOrder(99L, 13L)).thenThrow(new IllegalStateException("已成交"));
        assertThat(tools.cancelOrder(List.of(11L), " ")).startsWith("REJECTED");
        assertThat(tools.cancelOrder(List.of(), "突破失败")).startsWith("REJECTED").contains("orderIds");
        verify(simTradeClient, never()).cancelOrder(anyLong(), anyLong());
        assertThat(tools.cancelOrder(List.of(11L, 13L, 12L, 11L), "突破失败")).startsWith("PARTIAL: ").contains("cancelled", "failed", "已成交");
        assertThat(PlanEntry.read(plan)).hasSize(2).allSatisfy(e -> {
            assertThat(e.getStatus()).isEqualTo("CANCELLED"); assertThat(e.getReason()).isEqualTo("突破失败");
            assertThat(e.getClosedAt()).isEqualTo(DbTime.msOf(cancelled.getUpdatedAt()));
        });
        assertThat(MAPPER.readTree(plan.getRevisionsJson())).hasSize(1);
        assertThat(plan.getRevisionsJson()).contains("撤单", "99000 × 0.01 / 98000 × 0.02", "突破失败");
        assertThat(tools.actions().get(2).path("status").asString()).isEqualTo("partial");
        InOrder order = inOrder(simTradeClient);
        order.verify(simTradeClient).cancelOrder(99L, 11L);
        order.verify(simTradeClient).cancelOrder(99L, 13L);
        order.verify(simTradeClient).cancelOrder(99L, 12L);
        order.verifyNoMoreInteractions();
    }

    @Test
    void batchCancellationReportsAllFailures() {
        when(simTradeClient.cancelOrder(anyLong(), anyLong())).thenThrow(new IllegalStateException("已成交"));
        assertThat(tools.cancelOrder(List.of(11L, 12L), "计划失效")).isEqualTo("ERROR: #11 已成交 / #12 已成交");
        assertThat(tools.actions().get(0).path("status").asString()).isEqualTo("error");
    }

    /** 开仓前查账户失败：按失败回，轨迹里留一条 */
    @Test
    void openFailureBeforeOrderingIsRecorded() {
        when(simTradeClient.getAllPositions(99L)).thenThrow(new IllegalStateException("sim 连不上"));

        assertThat(tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0,
                null, "TREND_FOLLOW", "趋势延续", "1h收盘跌破95000", "TRENDING", "1h 沿均线上行", null, "无")).isEqualTo("ERROR: sim 连不上");
        assertThat(tools.actions()).singleElement()
                .satisfies(a -> assertThat(a.path("status").asString()).isEqualTo("error"));
    }

    @Test
    void cancellationReceiptSurvivesPlanWriteFailure() {
        when(simTradeClient.cancelOrder(99L, 11L)).thenReturn(pendingEntry(11, "99000", "95000", "0.01"));
        when(planMapper.selectOne(any())).thenThrow(new IllegalStateException("写计划失败"));
        JsonNode receipt = MAPPER.readTree(tools.cancelOrder(List.of(11L), "计划失效"));
        assertThat(receipt.path("orders").get(0).path("status").asString()).isEqualTo("cancelled");
        assertThat(tools.actions().get(0).path("status").asString()).isEqualTo("ok");
    }

    @Test
    void stopUpdatesEligiblePendingEntriesBeforeWholePosition() {
        AiTraderPlan plan = groupPlan();
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(
                pendingEntry(1, "99000", "95000", "0.01"), pendingEntry(2, "99000", "98500", "0.01"),
                pendingEntry(3, "97000", "95000", "0.01"), pendingEntry(4, "99500", "94000", "0.01")));
        doThrow(new IllegalStateException("already triggered")).when(simTradeClient).setOrderProtection(eq(99L), eq(4L), any());
        String result = tools.setStopLoss(5, 98000, "收紧");
        var order = inOrder(simTradeClient);
        ArgumentCaptor<FuturesOrderProtectionRequest> pending = ArgumentCaptor.forClass(FuturesOrderProtectionRequest.class);
        order.verify(simTradeClient).setOrderProtection(eq(99L), eq(1L), pending.capture());
        // 第 2 档自己带的 98500 比新止损紧，照样改
        order.verify(simTradeClient).setOrderProtection(eq(99L), eq(2L), any());
        order.verify(simTradeClient).setOrderProtection(eq(99L), eq(4L), any());
        ArgumentCaptor<FuturesStopLossRequest> position = ArgumentCaptor.forClass(FuturesStopLossRequest.class);
        order.verify(simTradeClient).setStopLoss(eq(99L), position.capture());
        assertThat(pending.getValue().getStopLosses().getFirst().getQuantity()).isEqualByComparingTo("0.01");
        assertThat(pending.getValue().getTakeProfits()).isNull();
        assertThat(position.getValue().getStopLosses().getFirst().getQuantity()).isNull();
        verify(simTradeClient, never()).setOrderProtection(eq(99L), eq(3L), any());
        assertThat(result).contains("updated", "retained", "failed", "already triggered");
        // 回执带原来的止损价
        assertThat(MAPPER.readTree(result).path("from").decimalValue()).isEqualByComparingTo("95000");
        assertThat(plan.getRevisionsJson()).contains("同组挂单改了 2 档", "保留原样 1 档", "没改成 1 档");
    }

    @Test
    void targetsUpdatePendingThenRereadPositionQuantity() {
        AiTraderPlan plan = groupPlan();
        FuturesPositionDTO refreshed = longPosition(); refreshed.setQuantity(new BigDecimal("0.02"));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()), List.of(refreshed));
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(pendingEntry(1, "99000", "95000", "0.004")));
        assertThat(tools.setTakeProfit(5, List.of(rung("105000", "50"), rung("110000", "50")), "分批止盈")).contains("updated");
        var order = inOrder(simTradeClient);
        order.verify(simTradeClient).getAllPositions(99L);
        ArgumentCaptor<FuturesOrderProtectionRequest> pending = ArgumentCaptor.forClass(FuturesOrderProtectionRequest.class);
        order.verify(simTradeClient).setOrderProtection(eq(99L), eq(1L), pending.capture());
        order.verify(simTradeClient).getAllPositions(99L);
        ArgumentCaptor<FuturesTakeProfitRequest> position = ArgumentCaptor.forClass(FuturesTakeProfitRequest.class);
        order.verify(simTradeClient).setTakeProfit(eq(99L), position.capture());
        assertThat(pending.getValue().getTakeProfits()).extracting(t -> t.getQuantity().stripTrailingZeros().toPlainString()).containsExactly("0.002", "0.002");
        assertThat(pending.getValue().getStopLosses()).isNull();
        assertThat(position.getValue().getTakeProfits()).extracting(t -> t.getQuantity().stripTrailingZeros().toPlainString()).containsExactly("0.01", "0.01");
        assertThat(plan.getRevisionsJson()).contains("同组挂单改了 1 档");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stopPositionFailureReportsUpdatedEntries(boolean pendingUpdated) {
        AiTraderPlan plan = groupPlan();
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(pendingEntry(1, "99000", "95000", "0.01")));
        if (!pendingUpdated) {
            doThrow(new IllegalStateException("挂单已成交")).when(simTradeClient).setOrderProtection(eq(99L), eq(1L), any());
        }
        doThrow(new IllegalStateException("仓位已平")).when(simTradeClient).setStopLoss(eq(99L), any());
        String result = tools.setStopLoss(5, 98000, "收紧");
        assertThat(result).startsWith("ERROR: 仓位已平");
        assertThat(tools.actions().getFirst().path("status").asString()).isEqualTo("error");
        if (pendingUpdated) {
            assertThat(result).contains("同组挂单改了 1 档", "仓位没确认改成");
            assertThat(MAPPER.readTree(plan.getRevisionsJson())).hasSize(1);
            assertThat(plan.getRevisionsJson()).contains("95000→98000", "仓位没确认改成");
        } else {
            assertThat(result).isEqualTo("ERROR: 仓位已平");
            assertThat(plan.getRevisionsJson()).isNull();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SMALLER", "SET_ERROR"})
    void targetPositionFailureReportsUpdatedEntries(String failure) {
        AiTraderPlan plan = groupPlan();
        FuturesPositionDTO refreshed = longPosition(); refreshed.setQuantity(new BigDecimal("0.001"));
        var reads = when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        switch (failure) {
            case "SMALLER" -> reads.thenReturn(List.of(refreshed));
            case "SET_ERROR" -> {
                reads.thenReturn(List.of(longPosition()));
                doThrow(new IllegalStateException("设置失败")).when(simTradeClient).setTakeProfit(eq(99L), any());
            }
        }
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(pendingEntry(1, "99000", "95000", "0.004")));
        String result = tools.setTakeProfit(5, List.of(rung("105000", "50"), rung("110000", "50")), "分档");
        assertThat(result).startsWith("ERROR:").contains("同组挂单改了 1 档", "仓位没确认改成");
        assertThat(MAPPER.readTree(plan.getRevisionsJson())).hasSize(1);
        assertThat(plan.getRevisionsJson()).contains("105000(50%) / 110000(50%)", "同组挂单改了 1 档", "仓位没确认改成");
        verify(simTradeClient).setOrderProtection(eq(99L), eq(1L), any());
        verify(simTradeClient, times("SET_ERROR".equals(failure) ? 1 : 0)).setTakeProfit(eq(99L), any());
    }

    @Test
    void targetBelowPendingEntryStepRejectsBeforeAnyMutation() {
        groupPlan(); when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(pendingEntry(1, "99000", "95000", "0.001")));
        assertThat(tools.setTakeProfit(5, List.of(rung("105000", "50"), rung("110000", "50")), "分档")).startsWith("REJECTED");
        verify(simTradeClient, never()).setOrderProtection(anyLong(), anyLong(), any());
        verify(simTradeClient, never()).setTakeProfit(anyLong(), any());
    }

    /** 不带预案动作的盯盘条件 */
    private static WatchSpec watch(String kind, Double level, String period, String at, String note) {
        return new WatchSpec(kind, level, period, at, note, null, null);
    }

    private static TargetRung rung(String price, String percent) {
        return new TargetRung(new BigDecimal(price), new BigDecimal(percent));
    }

    /** 一档 100% 的止盈 */
    private static List<TargetRung> oneRung(String price) {
        return List.of(rung(price, "100"));
    }

    private FuturesOrderResponse reverseCloseReceipt(String status) {
        FuturesOrderResponse r = new FuturesOrderResponse();
        r.setStatus("FILLED");
        r.setUpdatedAt(LocalDateTime.now());
        r.setPositionId(5L);
        r.setStatus(status);
        r.setQuantity(new BigDecimal("0.01"));
        return r;
    }

    private String reverseLong() {
        return tools.reversePosition(5L, 0.02, 10, 105000.0, oneRung("90000"),
                "REVERSAL", "跌破支撑，反手做空", "重回支撑上方", "TRENDING", "1h 跌破箱体下沿后放量", "90000 是箱体高度", "说好等反抽，没等");
    }

    private String ladderOpen() {
        return tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(new BigDecimal("0.01"), null),
                new EntryRung(new BigDecimal("0.02"), new BigDecimal("98000")),
                new EntryRung(new BigDecimal("0.03"), new BigDecimal("97000"))), 10, 95000.0,
                oneRung("110000"), "PULLBACK", "回踩", "跌破支撑", "TRENDING", "1h 沿均线上行", "前高 110000", "无");
    }

    private static FuturesOrderResponse entryReceipt(long id, String status, FuturesOpenRequest req) {
        FuturesOrderResponse r = new FuturesOrderResponse();
        r.setOrderId(id); r.setStatus(status); r.setQuantity(req.getQuantity());
        r.setLimitPrice(req.getLimitPrice()); r.setGroupId(req.getGroupId());
        r.setUpdatedAt(LocalDateTime.now());
        if ("FILLED".equals(status)) { r.setPositionId(42L); r.setFilledPrice(new BigDecimal("100000")); r.setCommission(new BigDecimal("0.4")); }
        return r;
    }

    @Test
    void ladderSendsLimitsBeforeMarketWithSharedGroupAndPerLegProtection() {
        var id = new AtomicLong(10);
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> {
            FuturesOpenRequest req = call.getArgument(1);
            return entryReceipt(id.incrementAndGet(), req.getLimitPrice() == null ? "FILLED" : "PENDING", req);
        });
        JsonNode out = MAPPER.readTree(ladderOpen());
        assertThat(out.path("status").asString()).isEqualTo("ok");
        ArgumentCaptor<FuturesOpenRequest> requests = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient, times(3)).openPosition(eq(99L), requests.capture());
        assertThat(requests.getAllValues()).extracting(FuturesOpenRequest::getOrderType).containsExactly("LIMIT", "LIMIT", "MARKET");
        assertThat(requests.getAllValues().stream().map(FuturesOpenRequest::getGroupId).distinct()).hasSize(1);
        assertThat(requests.getAllValues().stream().map(FuturesOpenRequest::getClientRequestId).distinct()).hasSize(3);
        requests.getAllValues().forEach(r -> {
            assertThat(r.getStopLosses().getFirst().getQuantity()).isEqualByComparingTo(r.getQuantity());
            assertThat(r.getTakeProfits().getFirst().getQuantity()).isEqualByComparingTo(r.getQuantity());
        });
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(PlanEntry.read(plan.getValue())).hasSize(3);
    }

    /** 挂上就成交的限价档和市价档一样，排在挂着等的档后面下 */
    @Test
    void limitThatFillsAtOnceGoesAfterRestingLimits() {
        var id = new AtomicLong(10);
        when(simTradeClient.openPosition(eq(99L), any()))
                .thenAnswer(call -> entryReceipt(id.incrementAndGet(), "PENDING", call.getArgument(1)));

        tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(new BigDecimal("0.01"), new BigDecimal("100500")),
                        new EntryRung(new BigDecimal("0.02"), new BigDecimal("98000"))), 10, 95000.0,
                oneRung("110000"), "PULLBACK", "回踩", "跌破支撑", "TRENDING", "1h 沿均线上行", "前高 110000", "无");

        ArgumentCaptor<FuturesOpenRequest> requests = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient, times(2)).openPosition(eq(99L), requests.capture());
        assertThat(requests.getAllValues()).extracting(r -> r.getLimitPrice().intValue()).containsExactly(98000, 100500);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ladderRejectionRollsBackPendingButKeepsFills(boolean filled) {
        var sent = new AtomicInteger();
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> {
            if (sent.incrementAndGet() == 2) throw new SimTradeClient.SimBizException(1100, "rejected");
            return entryReceipt(10, filled ? "FILLED" : "PENDING", call.getArgument(1));
        });
        FuturesOrderResponse cancelled = new FuturesOrderResponse(); cancelled.setUpdatedAt(LocalDateTime.now());
        when(simTradeClient.withdrawOrder(99L, 10L)).thenReturn(cancelled);
        String out = ladderOpen();
        JsonNode action = tools.actions().getFirst();
        if (filled) {
            // 先挂的那档已经成交撤不掉：带 PARTIAL 前缀，动作行顶层有原因，回执里逐档列结果
            assertThat(out).startsWith("PARTIAL: ");
            assertThat(action.path("status").asString()).isEqualTo("partial");
            assertThat(action.path("error").asString()).isNotBlank();
            JsonNode entries = MAPPER.readTree(out.substring("PARTIAL: ".length())).path("entries");
            assertThat(entries.get(0).path("status").asString()).isEqualTo("filled");
            assertThat(entries.get(1).path("status").asString()).isEqualTo("rejected");
            assertThat(entries.get(2).path("status").asString()).isEqualTo("not_attempted");
        } else {
            // 先挂的那档撤回来了，什么都没留下：按失败回，说明撤回了几档
            assertThat(out).startsWith("ERROR: ").contains("已挂上的 1 档已全部撤回");
            assertThat(action.path("status").asString()).isEqualTo("error");
            assertThat(action.path("error").asString()).contains("已挂上的 1 档已全部撤回");
        }
        verify(planMapper, times(filled ? 1 : 0)).insert(any(AiTraderPlan.class));
        // 平台撤回的，不算它自己撤的
        verify(simTradeClient, times(filled ? 0 : 1)).withdrawOrder(99L, 10L);
        assertThat(TradeActions.opened(action)).isEqualTo(filled);
    }

    @Test
    void firstUnknownEntryStillPersistsGroupAndStopsSending() {
        when(simTradeClient.openPosition(eq(99L), any())).thenThrow(new ResourceAccessException("timeout"));
        String out = ladderOpen();
        assertThat(out).startsWith("UNKNOWN: ");
        assertThat(tools.actions().getFirst().path("status").asString()).isEqualTo("unknown");
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(plan.getValue().getOrderGroup()).isNotBlank();
        assertThat(PlanEntry.read(plan.getValue())).singleElement().satisfies(e -> {
            assertThat(e.getStatus()).isEqualTo("UNKNOWN"); assertThat(e.getOrderId()).isNull();
        });
        verify(simTradeClient, never()).withdrawOrder(anyLong(), anyLong());
    }

    /** 交易决策段之前：开仓、反手被拒并记进动作，反手不会先把原仓平掉 */
    @Test
    void openingBeforeDecisionIsRecordedAndReverseDoesNotCloseFirst() {
        TradeTools partOne = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"), planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, mock(EntryContext.class), () -> false, _ -> null, new AccountGate(), shadowStore);
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        String rejected = REJECT.openingStage();

        assertThat(partOne.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, null,
                "TREND_FOLLOW", "趋势延续", "1h收盘跌破95000", "TRENDING", "1h 沿均线上行", null, "无"))
                .startsWith("REJECTED:").contains(rejected);
        assertThat(partOne.reversePosition(5L, 0.02, 10, 105000.0, oneRung("90000"),
                "REVERSAL", "跌破支撑，反手做空", "重回支撑上方", "TRENDING", "1h 跌破箱体下沿后放量", "90000 是箱体高度", "无"))
                .startsWith("REJECTED:").contains(rejected);

        assertThat(partOne.actions()).hasSize(2).allSatisfy(action -> assertThat(action.has("rejected")).isTrue());
        verify(simTradeClient, never()).closePosition(anyLong(), any());
        verify(simTradeClient, never()).openPosition(anyLong(), any());
        verifyNoInteractions(planMapper, watchMapper);
    }

    /** 单币轮只认自己那个币：对别的币开仓、平仓、改止损、撤单、布盯盘都被拒，拒因说明这一轮只处理哪个币；自己那个币照常 */
    @Test
    void singleSymbolRoundRejectsActionsOnOtherSymbols() {
        TradeTools ethRound = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT", "ETHUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"), planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), "ETHUSDT"),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), shadowStore);
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        FuturesOrderResponse btcOrder = new FuturesOrderResponse();
        btcOrder.setOrderId(77L);
        btcOrder.setSymbol("BTCUSDT");
        when(simTradeClient.getPendingOrders(99L, null)).thenReturn(List.of(btcOrder));
        String only = "这一轮只处理 ETHUSDT";

        assertThat(ethRound.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10,
                95000.0, null, "TREND_FOLLOW", "趋势延续", "1h收盘跌破95000", "TRENDING", "1h 沿均线上行", null, "无"))
                .startsWith("REJECTED:").contains(only);
        assertThat(ethRound.closePosition(5L, 0.01, "到目标位")).startsWith("REJECTED:").contains(only);
        assertThat(ethRound.setStopLoss(5L, 99000, "锁保本")).startsWith("REJECTED:").contains(only);
        assertThat(ethRound.cancelOrder(List.of(77L), "计划失效")).contains(only);
        assertThat(ethRound.setWatch("BTCUSDT", List.of(), "BTCUSDT")).startsWith("REJECTED:").contains(only);

        verify(simTradeClient, never()).closePosition(anyLong(), any());
        verify(simTradeClient, never()).openPosition(anyLong(), any());
        verify(simTradeClient, never()).cancelOrder(anyLong(), anyLong());
        verifyNoInteractions(watchMapper);
    }

    /** 同一个 trader 的一轮：onlySymbol 为 null 是整盘轮；几轮共用同一个账户闸 */
    private TradeTools roundTools(String onlySymbol, AccountGate shared) {
        return new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT", "ETHUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"), planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), onlySymbol),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, shared, shadowStore);
    }

    private FuturesPositionDTO btcLong(String quantity) {
        FuturesPositionDTO p = longPosition();
        p.setQuantity(new BigDecimal(quantity));
        return p;
    }

    /**
     * 两轮同时管一个币：先动的直接生效；后动的那一轮手里是旧状态，动手时先收到说明（哪一轮做了什么、上次看到的和现在的），
     * 这次不执行；看过说明按最新状态重新提交，才成交
     */
    @Test
    void laterRoundIsToldTheSymbolChangedThenResubmits() {
        AccountGate shared = new AccountGate();
        TradeTools book = roundTools(null, shared);
        TradeTools btc = roundTools("BTCUSDT", shared);
        // 两轮开场白里看到的是同一份账户：BTC 多单 0.01
        book.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        btc.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01")));
        // 平掉一半之后，sim 里剩 0.005
        when(simTradeClient.closePosition(eq(99L), any())).thenAnswer(_ -> {
            when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.005")));
            return reverseCloseReceipt("FILLED");
        });

        assertThat(book.closePosition(5L, 0.005, "先减一半")).doesNotContain("REJECTED");
        String told = btc.closePosition(5L, 0.01, "全平");

        assertThat(told).startsWith("REJECTED:").contains("这次 close_position 没有执行")
                .contains("BTCUSDT 在你上次查看之后变了").contains("看整盘的那一轮").contains("先减一半")
                .contains("\"quantity\":0.01").contains("\"quantity\":0.005");
        verify(simTradeClient, times(1)).closePosition(eq(99L), any());

        assertThat(btc.closePosition(5L, 0.005, "按最新数量全平")).doesNotContain("REJECTED");
        verify(simTradeClient, times(2)).closePosition(eq(99L), any());
    }

    /** 不是别的轮动的（止损止盈触发、限价成交、预案执行）一样拦：只给上次看到的和现在的，不带"谁做的" */
    @Test
    void changeNotMadeByAnotherRoundIsStillTold() {
        TradeTools btc = roundTools("BTCUSDT", new AccountGate());
        btc.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        // 两次唤醒之间一档止盈平掉了一半
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.005")));

        String told = btc.closePosition(5L, 0.01, "全平");

        assertThat(told).startsWith("REJECTED:").contains("BTCUSDT 在你上次查看之后变了。你上次看到的");
        verify(simTradeClient, never()).closePosition(anyLong(), any());
    }

    /** 开仓、加仓、反手另看别的币的仓位：别的币的仓位变了先说明；平仓不为别的币的变化拦 */
    @Test
    void openingIsHeldWhenOtherSymbolsPositionsChanged() {
        TradeTools book = roundTools(null, new AccountGate());
        book.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        FuturesPositionDTO eth = longPosition();
        eth.setId(6L);
        eth.setSymbol("ETHUSDT");
        // 另一轮刚开了 ETH
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01"), eth));
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("FILLED"));

        String told = book.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10,
                95000.0, null, "TREND_FOLLOW", "趋势延续", "1h收盘跌破95000", "TRENDING", "1h 沿均线上行", null, "无");

        assertThat(told).startsWith("REJECTED:").contains("别的币的仓位在你上次查看之后变了").contains("ETHUSDT");
        verify(simTradeClient, never()).openPosition(anyLong(), any());

        // 换一轮：同样的变化，平 BTC 不拦
        TradeTools closer = roundTools(null, new AccountGate());
        closer.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        assertThat(closer.closePosition(5L, 0.01, "到目标位")).doesNotContain("REJECTED");
    }

    /** 对一个币动手只算看到了那个币：别的币在这之前变了的，轮到动它时照样先说明 */
    @Test
    void actingOnOneSymbolLeavesOtherSymbolsUnseen() {
        TradeTools book = roundTools(null, new AccountGate());
        book.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        // 开场白之后，别的轮开了一笔 ETH
        FuturesPositionDTO eth = longPosition();
        eth.setId(6L);
        eth.setSymbol("ETHUSDT");
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01"), eth));
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("FILLED"));

        assertThat(book.closePosition(5L, 0.01, "到目标位")).doesNotContain("REJECTED");

        assertThat(book.closePosition(6L, 0.01, "顺手平掉")).startsWith("REJECTED:")
                .contains("ETHUSDT 在你上次查看之后变了");
        verify(simTradeClient, times(1)).closePosition(eq(99L), any());
    }

    /** 为 BTC 布的一条条件，actionJson 是带的预案（没带给 null） */
    private static AiTraderWatch btcWatch(String kind, String level, String note, String actionJson) {
        AiTraderWatch watch = new AiTraderWatch();
        watch.setSymbol("BTCUSDT");
        watch.setForSymbol("BTCUSDT");
        watch.setKind(kind);
        watch.setLevel(new BigDecimal(level));
        watch.setNote(note);
        watch.setActionJson(actionJson);
        return watch;
    }

    /** get_account 带着在盯的条件和它带的预案：别的轮刚换过 BTC 的条件，查过一次账户再动 BTC，不再为它被拦 */
    @Test
    void getAccountShowsWatchesAndCountsThemAsSeen() {
        TradeTools book = roundTools(null, new AccountGate());
        book.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(), 0);
        // 开场白之后，只处理 BTC 的那一轮给 BTC 布了一条条件
        when(watchMapper.selectList(any())).thenReturn(List.of(btcWatch("TOUCH_ABOVE", "101000", "突破追多",
                "{\"type\":\"MOVE_STOP\",\"positionId\":5,\"stopLossPrice\":100500}")));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01")));
        when(simTradeClient.getBalanceDetail(99L)).thenReturn(Map.of("balance", "10000", "frozenBalance", "0", "equity", "10000"));
        when(simTradeClient.getPendingOrders(99L, null)).thenReturn(List.of());
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("FILLED"));

        assertThat(book.getAccount()).contains("\"watches\":[{\"symbol\":\"BTCUSDT\",\"forSymbol\":\"BTCUSDT\",\"kind\":\"TOUCH_ABOVE\"")
                .contains("突破追多").contains("\"action\":{\"type\":\"MOVE_STOP\"");
        assertThat(book.closePosition(5L, 0.01, "到目标位")).doesNotContain("REJECTED");
    }

    /** get_account 里止损、止盈单的挂单时刻是新加坡时间的字符串：仓位上的和挂单上带的一样 */
    @Test
    void getAccountShowsProtectionTimesInSingaporeTime() {
        TradeTools book = roundTools(null, new AccountGate());
        FuturesPositionDTO position = btcLong("0.01");
        FuturesStopLoss held = new FuturesStopLoss("s1", new BigDecimal("95000"), new BigDecimal("0.01"));
        held.setCreatedAt(1794283200000L);
        position.setStopLosses(List.of(held));
        FuturesOrderResponse order = new FuturesOrderResponse();
        order.setOrderId(77L);
        order.setSymbol("BTCUSDT");
        FuturesTakeProfit resting = new FuturesTakeProfit("t9", new BigDecimal("110000"), new BigDecimal("0.01"));
        resting.setCreatedAt(1794283200000L);
        order.setTakeProfits(List.of(resting));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(position));
        when(simTradeClient.getBalanceDetail(99L)).thenReturn(Map.of("balance", "10000", "frozenBalance", "0", "equity", "10000"));
        when(simTradeClient.getPendingOrders(99L, null)).thenReturn(List.of(order));

        JsonNode account = MAPPER.readTree(book.getAccount());

        assertThat(account.get("positions").get(0).get("stopLosses").get(0).get("createdAt").asString())
                .isEqualTo("2026-11-10 12:00");
        assertThat(account.get("pendingOrders").get(0).get("takeProfits").get(0).get("createdAt").asString())
                .isEqualTo("2026-11-10 12:00");
    }

    /**
     * 仓位 0.01、止损 95000 × 0.01、两档止盈各 0.005，平掉 0.005：sim 只减仓位数量，止损止盈单上的数量不变。
     * 回执带还剩 0.005，各档按剩下的数量摊：止损 0.005，近的那档止盈把 0.005 占满，远的那档摊不到、不列；get_account 同一个口径
     */
    @Test
    void partialCloseReceiptTellsWhatEachRestingRungWouldCloseNow() {
        TradeTools book = roundTools(null, new AccountGate());
        FuturesPositionDTO before = btcLong("0.01");
        before.setTakeProfits(List.of(new FuturesTakeProfit("t1", new BigDecimal("105000"), new BigDecimal("0.005")),
                new FuturesTakeProfit("t2", new BigDecimal("110000"), new BigDecimal("0.005"))));
        FuturesPositionDTO after = btcLong("0.005");
        after.setTakeProfits(before.getTakeProfits());
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(before));
        when(simTradeClient.getBalanceDetail(99L)).thenReturn(Map.of("balance", "10000", "frozenBalance", "0", "equity", "10000"));
        when(simTradeClient.closePosition(eq(99L), any())).thenAnswer(_ -> {
            when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(after));
            return reverseCloseReceipt("FILLED");
        });

        JsonNode remaining = MAPPER.readTree(book.closePosition(5L, 0.005, "先减一半")).path("remaining");

        assertThat(remaining.path("quantity").asDecimal()).isEqualByComparingTo("0.005");
        assertThat(remaining.path("stopLosses")).hasSize(1);
        assertThat(remaining.path("stopLosses").get(0).path("quantity").asDecimal()).isEqualByComparingTo("0.005");
        assertThat(remaining.path("takeProfits")).hasSize(1);
        assertThat(remaining.path("takeProfits").get(0).path("price").asDecimal()).isEqualByComparingTo("105000");
        assertThat(remaining.path("takeProfits").get(0).path("quantity").asDecimal()).isEqualByComparingTo("0.005");
        JsonNode held = MAPPER.readTree(book.getAccount()).path("positions").get(0);
        assertThat(held.path("stopLosses").get(0).path("quantity").asDecimal()).isEqualByComparingTo("0.005");
        assertThat(held.path("takeProfits")).hasSize(1);
        // 全平之后仓位不在了，回执不带 remaining
        when(simTradeClient.closePosition(eq(99L), any())).thenAnswer(_ -> {
            when(simTradeClient.getAllPositions(99L)).thenReturn(List.of());
            return reverseCloseReceipt("FILLED");
        });
        assertThat(MAPPER.readTree(book.closePosition(5L, 0.005, "剩下的也平掉")).has("remaining")).isFalse();
    }

    /** 别的轮只给 BTC 的条件加了预案（价位、备注都没变）：动 BTC 之前照样看得出变了，说明里带着那条预案 */
    @Test
    void presetAddedToAWatchCountsAsAChange() {
        TradeTools book = roundTools(null, new AccountGate());
        book.seeOpening(List.of(btcLong("0.01")), List.of(), List.of(btcWatch("TOUCH_BELOW", "95000", "破位就走", null)), 0);
        when(watchMapper.selectList(any())).thenReturn(List.of(btcWatch("TOUCH_BELOW", "95000", "破位就走",
                "{\"type\":\"CLOSE\",\"positionId\":5,\"closePercent\":100}")));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01")));

        assertThat(book.closePosition(5L, 0.01, "到目标位")).startsWith("REJECTED:")
                .contains("BTCUSDT 在你上次查看之后变了").contains("\"type\":\"CLOSE\"");
        verify(simTradeClient, never()).closePosition(anyLong(), any());
    }

    /** 同一个账户上的动作一次只做一个：前一个还在等 sim，后一个在闸外等着 */
    @Test
    void actionsOnTheSameAccountRunOneAtATime() throws Exception {
        AccountGate shared = new AccountGate();
        TradeTools book = roundTools(null, shared);
        TradeTools eth = roundTools("ETHUSDT", shared);
        FuturesPositionDTO ethPos = longPosition();
        ethPos.setId(6L);
        ethPos.setSymbol("ETHUSDT");
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(btcLong("0.01"), ethPos));
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        when(simTradeClient.closePosition(eq(99L), any())).thenAnswer(_ -> {
            entered.countDown();
            release.await();
            return reverseCloseReceipt("FILLED");
        });

        Thread first = Thread.startVirtualThread(LangScope.carry(() -> book.closePosition(5L, 0.01, "先来")));
        entered.await();
        Thread second = Thread.startVirtualThread(LangScope.carry(() -> eth.closePosition(6L, 0.01, "后到")));

        verify(simTradeClient, after(300).times(1)).closePosition(eq(99L), any());
        release.countDown();
        first.join();
        second.join();
        verify(simTradeClient, times(2)).closePosition(eq(99L), any());
    }

    /**
     * 盯盘条件挂在一个可交易币名下：盯别的币的价格要用 forSymbol 写明为哪个币布的；
     * 被盯的币不可交易又没写，拒。只处理一个币的那种轮次里，不写就是那个币
     */
    @Test
    void watchConditionsBelongToATradableSymbol() {
        // tools 只交易 BTCUSDT：盯 ETH 的价格，不写为谁布的 → 拒
        assertThat(tools.setWatch("ETHUSDT", List.of(watch("TOUCH_BELOW", 90000.0, null, null, "大盘破位")), null))
                .startsWith("REJECTED").contains("ETHUSDT 不是可交易币").contains("forSymbol");
        verify(watchMapper, never()).insert(any(AiTraderWatch.class));

        // 写明为 BTCUSDT 布的 → 落库，两个币都记下
        assertThat(tools.setWatch("ETHUSDT", List.of(watch("TOUCH_BELOW", 90000.0, null, null, "大盘破位")), "BTCUSDT"))
                .contains("\"armed\":1");
        // 单币轮里不写，就是这一轮的币
        TradeTools ethRound = roundTools("ETHUSDT", new AccountGate());
        assertThat(ethRound.setWatch("BTCUSDT", List.of(watch("TOUCH_BELOW", 90000.0, null, null, "大盘破位")), null))
                .contains("\"armed\":1");

        ArgumentCaptor<AiTraderWatch> rows = ArgumentCaptor.forClass(AiTraderWatch.class);
        verify(watchMapper, times(2)).insert(rows.capture());
        assertThat(rows.getAllValues()).extracting(AiTraderWatch::getSymbol).containsExactly("ETHUSDT", "BTCUSDT");
        assertThat(rows.getAllValues()).extracting(AiTraderWatch::getForSymbol).containsExactly("BTCUSDT", "ETHUSDT");
    }

    private void mockReverseClose() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()), List.of());
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("FILLED"));
    }

    @Test
    void reverseSchemaOnlyTakesTraderParameters() {
        ToolCallback cb = Arrays.stream(ToolCallbacks.from(tools))
                .filter(t -> "reverse_position".equals(t.getToolDefinition().name())).findFirst().orElseThrow();
        JsonNode schema = MAPPER.readTree(cb.getToolDefinition().inputSchema());
        assertThat(schema.path("properties").propertyNames()).containsExactlyInAnyOrder(
                "positionId", "quantity", "leverage", "stopLossPrice", "takeProfits", "playType", "signalsUsed", "invalidationCondition",
                "marketState", "marketView", "targetBasis", "offPlan");
        assertThat(schema.path("required").valueStream().map(JsonNode::asString).toList()).containsExactlyInAnyOrder(
                "positionId", "quantity", "leverage", "stopLossPrice", "playType", "signalsUsed", "invalidationCondition",
                "marketState", "marketView", "offPlan");
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        cb.call("""
                {"positionId":5,"quantity":0.02,"leverage":10,"playType":"REVERSAL",
                 "signalsUsed":"跌破支撑","invalidationCondition":"重回支撑上方","marketState":"TRENDING","marketView":"跌破箱体","offPlan":"无"}
                """);
        verify(simTradeClient, never()).closePosition(anyLong(), any());
        assertThat(tools.actions().getFirst().has("rejected")).isTrue();
    }

    @Test
    void reverseClosesAllThenOpensChosenSizeWithProtectionAndPlan() {
        mockReverseClose();
        FuturesOrderResponse opened = new FuturesOrderResponse();
        opened.setStatus("FILLED");
        opened.setUpdatedAt(LocalDateTime.now());
        opened.setPositionId(9L);
        opened.setStatus("FILLED");
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(opened);

        JsonNode result = MAPPER.readTree(reverseLong());
        assertThat(result.path("status").asString()).isEqualTo("ok");
        assertThat(tools.actions()).hasSize(1);
        assertThat(result.path("result").path("open").path("result").has("facts")).isTrue();
        InOrder order = inOrder(simTradeClient);
        ArgumentCaptor<FuturesCloseRequest> close = ArgumentCaptor.forClass(FuturesCloseRequest.class);
        ArgumentCaptor<FuturesOpenRequest> open = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        order.verify(simTradeClient).closePosition(eq(99L), close.capture());
        order.verify(simTradeClient).getAllPositions(99L);
        order.verify(simTradeClient).openPosition(eq(99L), open.capture());
        assertThat(close.getValue().getQuantity()).isNull();
        assertThat(open.getValue().getSymbol()).isEqualTo("BTCUSDT");
        assertThat(open.getValue().getSide()).isEqualTo("SHORT");
        assertThat(open.getValue().getOrderType()).isEqualTo("MARKET");
        assertThat(open.getValue().getQuantity()).isEqualByComparingTo("0.02");
        assertThat(open.getValue().getLeverage()).isEqualTo(10);
        assertThat(open.getValue().getStopLosses().getFirst().getPrice()).isEqualByComparingTo("105000");
        assertThat(open.getValue().getTakeProfits().getFirst().getQuantity()).isEqualByComparingTo("0.02");
        assertThat(open.getValue().getClientRequestId()).isNotBlank().isNotEqualTo(close.getValue().getClientRequestId());
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(plan.getValue().getPositionId()).isEqualTo(9L);
        assertThat(plan.getValue().getSide()).isEqualTo("SHORT");
        assertThat(plan.getValue().getSignalsUsed()).isEqualTo("跌破支撑，反手做空");
        // 新仓开仓时写的行情判断随计划落库，反手动作里的开仓腿也带着
        assertThat(plan.getValue().getMarketState()).isEqualTo("TRENDING");
        assertThat(plan.getValue().getMarketView()).isEqualTo("1h 跌破箱体下沿后放量");
        assertThat(plan.getValue().getTargetBasis()).isEqualTo("90000 是箱体高度");
        assertThat(PlanEntry.read(plan.getValue())).extracting(PlanEntry::getOffPlan).containsExactly("说好等反抽，没等");
        JsonNode openArgs = result.path("result").path("open").path("args");
        assertThat(openArgs.path("marketState").asString()).isEqualTo("TRENDING");
        assertThat(openArgs.path("offPlan").asString()).isEqualTo("说好等反抽，没等");
    }

    @Test
    void reverseShortToLongAllowsChangingLeverageUnderSinglePositionNoHedgeRule() {
        FuturesPositionDTO shortPos = longPosition();
        shortPos.setSide("SHORT");
        shortPos.setLeverage(5);
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(shortPos), List.of());
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("FILLED"));
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> entryReceipt(9, "FILLED", call.getArgument(1)));
        TradeTools single = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT"),
                sym -> new BigDecimal("100000"), planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), false, false), null),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), shadowStore);
        String result = single.reversePosition(5L, 0.02, 10, 95000.0, null, "REVERSAL", "反弹突破", "跌回突破位",
                "UNSURE", "反弹力度还看不清", null, "无");
        assertThat(MAPPER.readTree(result).path("status").asString()).isEqualTo("ok");
        ArgumentCaptor<FuturesOpenRequest> open = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient).openPosition(eq(99L), open.capture());
        assertThat(open.getValue().getSide()).isEqualTo("LONG");
        assertThat(open.getValue().getLeverage()).isEqualTo(10);
        assertThat(open.getValue().getTakeProfits()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reversePrecheckRemovesOnlyGroupedEntries(boolean grouped) {
        mockReverseClose();
        FuturesOrderResponse first = pendingEntry(11, "99000", "95000", "0.01");
        FuturesOrderResponse second = pendingEntry(12, "98000", "95000", "0.01");
        first.setLeverage(10); second.setLeverage(10);
        if (!grouped) {
            first.setGroupId(null); second.setGroupId(null);
        }
        when(simTradeClient.getPendingOrders(99L, null)).thenReturn(List.of(first, second), List.of());
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> entryReceipt(9, "FILLED", call.getArgument(1)));
        TradeTools noHedge = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT"),
                sym -> new BigDecimal("100000"), planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, false), null),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), shadowStore);
        String result = noHedge.reversePosition(5L, 0.02, 10, 105000.0, oneRung("90000"),
                "REVERSAL", "跌破支撑", "重回支撑", "TRENDING", "跌破箱体", "箱体高度", "无");
        if (grouped) {
            assertThat(MAPPER.readTree(result).path("status").asString()).isEqualTo("ok");
            InOrder order = inOrder(simTradeClient);
            order.verify(simTradeClient).closePosition(eq(99L), any());
            order.verify(simTradeClient).openPosition(eq(99L), any());
        } else {
            assertThat(result).isEqualTo("REJECTED: " + GUARD.hedgeNotAllowed("BTCUSDT"));
            verify(simTradeClient, never()).closePosition(anyLong(), any());
            verify(simTradeClient, never()).openPosition(anyLong(), any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reverseValidatesPendingOrdersBeforeAndAfterClose(boolean afterClose) {
        mockReverseClose();
        FuturesOrderResponse pending = new FuturesOrderResponse();
        pending.setStatus("PENDING");
        pending.setQuantity(new BigDecimal("0.01"));
        pending.setLimitPrice(new BigDecimal("98000"));
        pending.setUpdatedAt(LocalDateTime.now());
        pending.setSymbol("BTCUSDT");
        pending.setOrderSide("OPEN_LONG");
        pending.setLeverage(5);
        when(simTradeClient.getPendingOrders(99L, null))
                .thenReturn(afterClose ? List.of() : List.of(pending), List.of(pending));
        assertThat(reverseLong()).startsWith(afterClose ? "PARTIAL:" : "REJECTED:");
        verify(simTradeClient, times(afterClose ? 1 : 0)).closePosition(anyLong(), any());
        verify(simTradeClient, never()).openPosition(anyLong(), any());
    }

    @Test
    void reverseOpenFailureKeepsSuccessfulCloseInOneCompleteAction() {
        mockReverseClose();
        when(simTradeClient.openPosition(eq(99L), any())).thenThrow(new IllegalStateException("余额不足"));
        assertThat(reverseLong()).startsWith("PARTIAL:");
        assertThat(tools.actions()).hasSize(1);
        JsonNode action = tools.actions().getFirst();
        assertThat(action.path("status").asString()).isEqualTo("partial");
        assertThat(action.path("result").path("close").path("status").asString()).isEqualTo("ok");
        assertThat(action.path("result").path("open").path("status").asString()).isEqualTo("rejected");
        verify(planMapper, never()).insert(any(AiTraderPlan.class));
    }

    @Test
    void reverseDoesNotOpenAfterLiquidationOrDefiniteCloseFailure() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(reverseCloseReceipt("LIQUIDATED"))
                .thenThrow(new IllegalStateException("仓位已关闭"));
        assertThat(reverseLong()).startsWith("PARTIAL:");
        assertThat(reverseLong()).startsWith("ERROR:");
        verify(simTradeClient, never()).openPosition(anyLong(), any());
    }

    @Test
    void reverseUnknownCloseNeverOpensAndRetriesWithSameId() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(simTradeClient.closePosition(eq(99L), any())).thenThrow(new ResourceAccessException("timeout"));
        assertThat(reverseLong()).startsWith("UNKNOWN:").contains("get_account");
        ArgumentCaptor<FuturesCloseRequest> close = ArgumentCaptor.forClass(FuturesCloseRequest.class);
        verify(simTradeClient, times(3)).closePosition(eq(99L), close.capture());
        assertThat(close.getAllValues()).extracting(FuturesCloseRequest::getClientRequestId).doesNotContainNull().containsOnly(close.getValue().getClientRequestId());
        verify(simTradeClient, never()).openPosition(anyLong(), any());
        assertThat(tools.actions().getFirst().path("result").path("open").path("status").asString()).isEqualTo("not_attempted");
    }

    @Test
    void reverseUnknownOpenPreservesCloseAndDoesNotReportClosedOnly() {
        mockReverseClose();
        when(simTradeClient.openPosition(eq(99L), any()))
                .thenThrow(new SimOrderRetry.UnknownOutcome(new ResourceAccessException("timeout")));
        assertThat(reverseLong()).startsWith("UNKNOWN:").contains("get_account");
        JsonNode action = tools.actions().getFirst();
        assertThat(action.path("status").asString()).isEqualTo("unknown");
        assertThat(action.path("result").path("close").path("status").asString()).isEqualTo("ok");
        assertThat(action.path("result").path("open").path("status").asString()).isEqualTo("unknown");
        verify(simTradeClient).closePosition(eq(99L), any());
        verify(simTradeClient).openPosition(eq(99L), any());
    }

    /** sim 回的一张纸面单；lifeHours 为空是默认时长 */
    private static PaperOrderView paper(long id, String status, String entry, long createdAt, Integer lifeHours, boolean settled) {
        return new PaperOrderView(id, "shadow-" + id, "BTCUSDT", "SHORT", new BigDecimal("0.01"), null,
                new BigDecimal("102000"), new BigDecimal("97000"), status, null, createdAt, createdAt + PaperOrderRequest.lifeMs(lifeHours),
                entry == null ? null : new BigDecimal(entry), null, null, null, null, null, BigDecimal.ZERO, settled);
    }

    /**
     * 影子单：写不全的、数量对不上步长的、不可交易的币、同币同向已有一张没结束的都拒；
     * 通过的先插行再去 sim 建纸面单（带上它定的时长），入场价换成实际成交价、到期时刻以 sim 为准，进动作轨迹，不碰账户
     */
    @Test
    void openShadowGuardAndRecord() {
        // 现价 100000
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 102000.0, null, "守规矩不追空", null))
                .startsWith("REJECTED").contains("targetPrice");
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.0105, null, 102000.0, 97000.0, "守规矩不追空", null))
                .startsWith("REJECTED").contains("0.001");
        assertThat(tools.shadowTool().openShadow("ETHUSDT", "SHORT", 0.01, null, 102000.0, 97000.0, "守规矩不追空", null))
                .startsWith("REJECTED").contains("不是委托人选的可交易币");
        AiTraderShadow open = new AiTraderShadow();
        open.setId(5L);
        open.setSymbol("BTCUSDT");
        open.setSide("SHORT");
        open.setQuantity(new BigDecimal("0.01"));
        open.setPaperOrderId(50L);
        open.setEntryPrice(new BigDecimal("99000"));
        open.setStopPrice(new BigDecimal("101000"));
        open.setTargetPrice(new BigDecimal("96000"));
        open.setPlacedAt(System.currentTimeMillis());
        open.setExpiresAt(open.getPlacedAt() + PaperOrderRequest.lifeMs(null));
        open.setStatus(AiTraderShadow.STATUS_OPEN);
        when(shadowMapper.selectOne(any())).thenReturn(open);
        when(shadowMapper.selectById(5L)).thenReturn(open);
        when(simTradeClient.queryPaperOrders(any())).thenReturn(List.of(paper(50L, "OPEN", "99000", open.getPlacedAt(), null, false)));
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 102000.0, 97000.0, "等反抽再说", null))
                .startsWith("REJECTED").contains("已有一张影子单开着").contains("入场 99000");
        verify(shadowMapper, never()).insert(any(AiTraderShadow.class));

        when(shadowMapper.selectOne(any())).thenReturn(null);
        doAnswer(inv -> {
            inv.<AiTraderShadow>getArgument(0).setId(7L);
            return 1;
        }).when(shadowMapper).insert(any(AiTraderShadow.class));
        when(simTradeClient.createPaperOrder(any())).thenReturn(paper(55L, "OPEN", "99980", 1_800_000_000_000L, 72, false));
        String ok = tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 102000.0, 97000.0, "等反抽再说", 72);

        ArgumentCaptor<AiTraderShadow> saved = ArgumentCaptor.forClass(AiTraderShadow.class);
        verify(shadowMapper).insert(saved.capture());
        AiTraderShadow s = saved.getValue();
        assertThat(s.getLimitPrice()).isNull();
        assertThat(s.getQuantity()).isEqualByComparingTo("0.01");
        assertThat(s.getWhyNot()).isEqualTo("等反抽再说");
        assertThat(s.getWakeTime()).isEqualTo(1785171600000L);
        // 接上纸面单：入场价是实际成交价，记下、到期时刻以 sim 为准
        assertThat(s.getPaperOrderId()).isEqualTo(55L);
        assertThat(s.getEntryPrice()).isEqualByComparingTo("99980");
        assertThat(s.getPlacedAt()).isEqualTo(1_800_000_000_000L);
        assertThat(s.getExpiresAt()).isEqualTo(1_800_000_000_000L + 72 * 3_600_000L);
        verify(simTradeClient).createPaperOrder(argThat(r -> r.clientKey().equals("shadow-7")
                && r.quantity().compareTo(new BigDecimal("0.01")) == 0 && r.limitPrice() == null && r.lifeHours() == 72));
        assertThat(MAPPER.readTree(ok).path("entryPrice").asDouble()).isEqualTo(99980.0);
        assertThat(tools.actions()).last().satisfies(a -> {
            assertThat(a.path("tool").asString()).isEqualTo("open_shadow");
            assertThat(a.path("status").asString()).isEqualTo("ok");
        });
    }

    /**
     * 建纸面单的三种不顺：按实际成交价止损不够远（没记下，拒因说成交价）、sim 业务拒（删行回拒因）、
     * sim 没回结果（行留着，回结果未知，别重记）
     */
    @Test
    void openShadowWhenSimRejectsOrDoesNotAnswer() {
        doAnswer(inv -> {
            inv.<AiTraderShadow>getArgument(0).setId(7L);
            return 1;
        }).when(shadowMapper).insert(any(AiTraderShadow.class));

        // 现价 100000 时止损 100250 够远（来回手续费 2 倍约 200），盘口吃到 100100 就只剩 150
        PaperOrderView rejected = paper(0L, PaperOrderView.REJECTED, "100100", 0L, null, false);
        when(simTradeClient.createPaperOrder(any())).thenReturn(rejected);
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 100250.0, 97000.0, "x", null))
                .startsWith("REJECTED").contains("100100");
        verify(shadowMapper).deleteById(7L);

        when(simTradeClient.createPaperOrder(any())).thenThrow(new SimTradeClient.SimBizException(1601, "价格不可用"));
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 102000.0, 97000.0, "x", null)).startsWith("REJECTED");
        verify(shadowMapper, times(2)).deleteById(7L);

        reset(simTradeClient);
        when(simTradeClient.createPaperOrder(any())).thenThrow(new ResourceAccessException("timeout"));
        assertThat(tools.shadowTool().openShadow("BTCUSDT", "SHORT", 0.01, null, 102000.0, 97000.0, "x", null)).startsWith("UNKNOWN:");
        verify(shadowMapper, times(2)).deleteById(7L);
        assertThat(tools.actions()).last().satisfies(a -> assertThat(a.path("status").asString()).isEqualTo("unknown"));
    }

    /** 盯盘条件：护栏逐条拒（同一路超过一条、kind、周期、已越过的价位、过去的时刻、note 超长、白名单），通过的整组落库并进动作轨迹 */
    @Test
    void setWatchGuardAndReplace() {
        // 触及和收盘算同一路，向上、向下、到时刻各最多一条
        assertThat(setWatch("BTCUSDT", List.of(
                watch("TOUCH_ABOVE", 101000.0, null, null, "多"),
                watch("CLOSE_ABOVE", 102000.0, "15m", null, "追"))))
                .startsWith("REJECTED").contains("向上").contains("只能布一条");
        assertThat(setWatch("BTCUSDT", List.of(
                watch("TOUCH_BELOW", 99000.0, null, null, "回踩"),
                watch("CLOSE_BELOW", 98000.0, "1h", null, "破位"))))
                .startsWith("REJECTED").contains("向下");
        assertThat(setWatch("BTCUSDT", List.of(
                watch("AT_TIME", null, null, "2099-01-01 00:00", "公布前"),
                watch("AT_TIME", null, null, "2099-01-01 01:00", "公布后"))))
                .startsWith("REJECTED").contains("到时刻");
        assertThat(setWatch("BTCUSDT", List.of(watch("ABOVE", 101000.0, null, null, "")))).contains("kind 必须是");
        assertThat(setWatch("BTCUSDT", List.of(watch("CLOSE_ABOVE", 101000.0, "3h", null, "")))).contains("period");
        // 现价 100000：TOUCH_ABOVE 99000 已被越过，布下去立刻触发
        assertThat(setWatch("BTCUSDT", List.of(watch("TOUCH_ABOVE", 99000.0, null, null, "")))).contains("已被现价");
        assertThat(setWatch("BTCUSDT", List.of(watch("AT_TIME", null, null, "2020-01-01 00:00", "")))).contains("已过去");
        // note 中文上限 200 字
        assertThat(setWatch("BTCUSDT", List.of(watch("TOUCH_ABOVE", 101000.0, null, null, "多".repeat(201)))))
                .startsWith("REJECTED").contains("有 201 字").contains("上限 200 字");
        // 平台没在采的币布不了；不可交易但平台在采的（ETHUSDT）可以，见下面
        assertThat(setWatch("PEPEUSDT", List.of())).startsWith("REJECTED").contains("平台没在采").contains("BTCUSDT, ETHUSDT");
        // 漏传 watches 不是清空，是拒
        assertThat(setWatch("BTCUSDT", null)).startsWith("REJECTED").contains("watches 必填");
        verify(watchMapper, never()).insert(any(AiTraderWatch.class));
        verify(watchMapper, never()).update(any(), any());

        // 向上、向下、到时刻各一条（心跳 1h 布 1h 收盘也行）
        String ok = setWatch("BTCUSDT", List.of(
                watch("TOUCH_ABOVE", 101000.0, null, null, "突破看追多"),
                watch("CLOSE_BELOW", 98000.0, "1h", null, "区间失守"),
                watch("AT_TIME", null, null, "2099-01-01 00:00", "数据公布后复查")));

        assertThat(ok).contains("\"armed\":3");
        verify(watchMapper, times(3)).insert(any(AiTraderWatch.class));
        assertThat(tools.actions()).anySatisfy(a -> {
            assertThat(a.path("tool").asString(null)).isEqualTo("set_watch");
            assertThat(a.path("status").asString(null)).isEqualTo("ok");
            assertThat(a.path("args").path("watches").size()).isEqualTo(3);
        });
        assertThat(setWatch("ETHUSDT", List.of(watch("CLOSE_BELOW", 2000.0, "1h", null, "大盘破位"))))
                .contains("\"armed\":1");
    }

    /**
     * 模型传进来的是 JSON：框架要能把 watches 数组落成 WatchSpec 列表，schema 里也得有字段名。
     * 必填的只有 kind 和 note，action 里只有 type：不带动作的条件不用填 action
     */
    @Test
    void setWatchBindsJsonArgumentsThroughToolCallback() {
        ToolCallback cb = Arrays.stream(ToolCallbacks.from(tools))
                .filter(c -> "set_watch".equals(c.getToolDefinition().name())).findFirst().orElseThrow();
        assertThat(cb.getToolDefinition().inputSchema()).contains("watches").contains("kind").contains("level").contains("note")
                .contains("action").contains("closePercent");
        JsonNode item = MAPPER.readTree(cb.getToolDefinition().inputSchema()).at("/properties/watches/items");
        assertThat(item.path("required")).extracting(JsonNode::asString).containsExactlyInAnyOrder("kind", "note");
        assertThat(item.at("/properties/action/required")).extracting(JsonNode::asString).containsExactly("type");
        assertThat(item.at("/properties/action/description").asString()).contains("Leave it out");

        String r = cb.call("{\"symbol\":\"BTCUSDT\",\"watches\":[{\"kind\":\"TOUCH_BELOW\",\"level\":95000,\"note\":\"回踩需求区\"}]}");

        assertThat(r).contains("\"armed\":1");
        // 字串和数字都绑进了记录（字段怎么落库归 TraderWatchStoreTest）
        ArgumentCaptor<AiTraderWatch> row = ArgumentCaptor.forClass(AiTraderWatch.class);
        verify(watchMapper).insert(row.capture());
        assertThat(row.getValue().getKind()).isEqualTo("TOUCH_BELOW");
        assertThat(row.getValue().getLevel()).isEqualByComparingTo("95000");
    }

    /** 预案：动作对着账户查——指的仓位 / 挂单得在，移止损不能比现挂的松；通过的落库时带上那个仓位的币和方向 */
    @Test
    void setWatchActionCheckedAgainstAccount() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));

        // 形状不对：CLOSE 没给占比
        assertThat(setWatch("ETHUSDT", List.of(preset(new WatchAction("CLOSE", 5L, null, null, null)))))
                .startsWith("REJECTED").contains("action 不合规");
        assertThat(setWatch("ETHUSDT", List.of(preset(new WatchAction("CLOSE", 6L, null, new BigDecimal("50"), null)))))
                .startsWith("REJECTED").contains("positionId不存在");
        // 现挂的止损 95000，预案要移到 94000 是放宽
        assertThat(setWatch("ETHUSDT", List.of(preset(new WatchAction("MOVE_STOP", 5L, new BigDecimal("94000"), null, null)))))
                .startsWith("REJECTED").contains("预案的 MOVE_STOP 只能把止损收紧");
        assertThat(setWatch("ETHUSDT", List.of(preset(new WatchAction("CANCEL_ORDER", null, null, null, 600L)))))
                .startsWith("REJECTED").contains("orderId不在");
        verify(watchMapper, never()).insert(any(AiTraderWatch.class));

        // ETH 跌破 1900 就把 BTC 多单的止损收到 97000：条件的币不是动作的币
        String ok = setWatch("ETHUSDT", List.of(preset(new WatchAction("MOVE_STOP", 5L, new BigDecimal("97000"), null, null))));

        assertThat(ok).contains("\"armed\":1");
        ArgumentCaptor<AiTraderWatch> row = ArgumentCaptor.forClass(AiTraderWatch.class);
        verify(watchMapper).insert(row.capture());
        JsonNode action = MAPPER.readTree(row.getValue().getActionJson());
        assertThat(action.path("type").asString()).isEqualTo("MOVE_STOP");
        assertThat(action.path("positionId").asLong()).isEqualTo(5L);
        assertThat(action.path("stopLossPrice").asDecimal()).isEqualByComparingTo("97000");
        assertThat(action.path("symbol").asString()).isEqualTo("BTCUSDT");
        assertThat(action.path("side").asString()).isEqualTo("LONG");
    }

    /** ETH 触及 1900 以下这条条件，带一个预案动作 */
    private static WatchSpec preset(WatchAction action) {
        return new WatchSpec("TOUCH_BELOW", 1900.0, null, null, "大盘破位", action, null);
    }

    /** 止损往远挪（多单 95000 → 94000）照样放行，计划留修订（理由进历史，下轮无记忆的模型看得见） */
    @Test
    void stopLossMovedFartherExecutesAndRevisesPlan() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());

        String r = tools.setStopLoss(5L, 94000.0, "给它多一点空间");

        assertThat(r).contains("ok");
        ArgumentCaptor<FuturesStopLossRequest> req = ArgumentCaptor.forClass(FuturesStopLossRequest.class);
        verify(simTradeClient).setStopLoss(eq(99L), req.capture());
        assertThat(req.getValue().getStopLosses().getFirst().getPrice()).isEqualByComparingTo("94000");
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(cap.capture());
        assertThat(cap.getValue().getRevisionsJson()).contains("移动止损").contains("95000→94000").contains("多一点空间");
        // 计划本体价格字段是原始快照，修订只进历史
        assertThat(cap.getValue().getStopLossPrice()).isEqualByComparingTo("95000");
    }

    /** 动作和修订都记做成的那一刻，不记这一轮开始的时刻：几轮同时在跑时按它分先后 */
    @Test
    void actionAndRevisionCarryTheMomentTheyWereDone() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());
        long before = System.currentTimeMillis();

        tools.setStopLoss(5L, 98000.0, "价格+2R，上移锁保本");

        long after = System.currentTimeMillis();
        assertThat(tools.actions().getLast().path("at").asLong()).isBetween(before, after);
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(cap.capture());
        assertThat(MAPPER.readTree(cap.getValue().getRevisionsJson()).get(0).path("time").asLong()).isBetween(before, after);
    }

    // ---------- 止损站到现价另一侧 ----------

    /** 多单止损挂到现价之上，下一 tick 就是市价平仓：拒 */
    @Test
    void stopLossAboveMarkRejectedForLong() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));

        String r = tools.setStopLoss(5L, 105000.0, "先挂上面看看");

        assertThat(r).startsWith("REJECTED").contains("现价");
        verify(simTradeClient, never()).setStopLoss(anyLong(), any());
    }

    /** 空单反过来：止损挂到现价之下＝立刻市价买回平仓 */
    @Test
    void stopLossBelowMarkRejectedForShort() {
        FuturesPositionDTO p = longPosition();
        p.setSide("SHORT");
        p.setStopLosses(List.of());
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(p));

        String r = tools.setStopLoss(5L, 95000.0, "锁一点利润");

        assertThat(r).startsWith("REJECTED").contains("现价");
        verify(simTradeClient, never()).setStopLoss(anyLong(), any());
    }

    /** 方向对的首次补挂必须放行——给裸奔仓位补保护单是该鼓励的动作 */
    @Test
    void firstStopLossOnUnprotectedPositionPasses() {
        FuturesPositionDTO p = longPosition();
        p.setStopLosses(List.of());
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(p));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());

        String r = tools.setStopLoss(5L, 97000.0, "裸奔仓位补挂保护");

        assertThat(r).contains("ok");
        verify(simTradeClient).setStopLoss(eq(99L), any());
    }

    /** 止盈哪一档挂到现价另一侧都是秒触发的平仓：多单现价 100000，一档 95000 拒 */
    @Test
    void takeProfitRungOnWrongSideOfMarkRejected() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));

        String r = tools.setTakeProfit(5L, List.of(rung("120000", "50"), rung("95000", "50")), "落袋为安");

        assertThat(r).startsWith("REJECTED").contains("现价").contains("95000");
        verify(simTradeClient, never()).setTakeProfit(anyLong(), any());
    }

    /** 止盈可以往近挪（110000 → 105000，仍在现价有利一侧），修订史记下前后 */
    @Test
    void takeProfitMayMoveNearerAndRevisesPlan() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());

        String r = tools.setTakeProfit(5L, oneRung("105000"), "动能衰减，先落袋");

        assertThat(r).contains("ok");
        verify(simTradeClient).setTakeProfit(eq(99L), any());
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(cap.capture());
        assertThat(cap.getValue().getRevisionsJson()).contains("移动止盈")
                .contains("110000(100%)→105000(100%)").contains("动能衰减");
    }

    /**
     * 止损不传数量，sim 在锁内取全仓。
     */
    @Test
    void stopLossAlwaysCoversWholePosition() {
        FuturesPositionDTO p = longPosition();
        // 加仓后仓位涨到 0.02，而旧止损档还停在 0.01
        p.setQuantity(new BigDecimal("0.02"));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(p));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());

        String r = tools.setStopLoss(5L, 98000.0, "价格+2R，上移锁保本");

        assertThat(r).contains("ok");
        ArgumentCaptor<FuturesStopLossRequest> cap = ArgumentCaptor.forClass(FuturesStopLossRequest.class);
        verify(simTradeClient).setStopLoss(eq(99L), cap.capture());
        assertThat(cap.getValue().getStopLosses()).singleElement()
                .extracting(FuturesStopLossRequest.StopLossItem::getQuantity)
                .isNull();
    }

    /** 止盈分档：占比按仓位当前数量折成数量、按步长向下取整，合计 100% 时最后一档拿余数 */
    @Test
    void takeProfitLadderQuantitiesFollowCurrentPosition() {
        FuturesPositionDTO p = longPosition();
        p.setQuantity(new BigDecimal("0.01"));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(p));

        // 0.01 的 30% = 0.003；后两档 35% = 0.0035 向下取到 0.003，最后一档拿余数 0.004
        String r = tools.setTakeProfit(5L, List.of(rung("105000", "30"), rung("110000", "35"), rung("120000", "35")), "分三档");

        assertThat(r).contains("ok");
        ArgumentCaptor<FuturesTakeProfitRequest> cap = ArgumentCaptor.forClass(FuturesTakeProfitRequest.class);
        verify(simTradeClient).setTakeProfit(eq(99L), cap.capture());
        assertThat(cap.getValue().getTakeProfits())
                .extracting(i -> i.getPrice().toPlainString() + "×" + i.getQuantity().toPlainString())
                .containsExactly("105000×0.003", "110000×0.003", "120000×0.004");
    }

    /** 传空数组就是把止盈全部撤掉 */
    @Test
    void emptyTakeProfitsClearsThem() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        groupPlan();
        when(simTradeClient.getPendingOrders(99L, "BTCUSDT")).thenReturn(List.of(pendingEntry(1, "99000", "95000", "0.01")));

        String r = tools.setTakeProfit(5L, List.of(), "不设目标");

        assertThat(r).contains("ok");
        ArgumentCaptor<FuturesTakeProfitRequest> cap = ArgumentCaptor.forClass(FuturesTakeProfitRequest.class);
        verify(simTradeClient).setTakeProfit(eq(99L), cap.capture());
        assertThat(cap.getValue().getTakeProfits()).isEmpty();
        ArgumentCaptor<FuturesOrderProtectionRequest> pending = ArgumentCaptor.forClass(FuturesOrderProtectionRequest.class);
        verify(simTradeClient).setOrderProtection(eq(99L), eq(1L), pending.capture());
        assertThat(pending.getValue().getTakeProfits()).isEmpty();
        assertThat(pending.getValue().getStopLosses()).isNull();
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(plan.capture());
        assertThat(plan.getValue().getRevisionsJson()).contains("110000(100%)→无");
    }

    /** get_account 的描述只说返回什么、点明账户状态每轮已注入，不带 ALWAYS 这类强指令 */
    @Test
    void getAccountDescriptionDoesNotContradictSystemPrompt() throws Exception {
        Text text = TradeTools.class.getMethod("getAccount").getAnnotation(Text.class);

        assertThat(text.en()).doesNotContain("ALWAYS");
        assertThat(text.en()).contains("equity").contains("available").contains("wallet balance").contains("already");
        assertThat(text.zh()).contains("权益").contains("available").contains("钱包余额").contains("每轮已注入");
    }

    /** 已有计划的仓不许 write_plan——否则它就是改论点的后门 */
    @Test
    void writePlanRejectedWhenPlanExists() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(existingPlan());

        String r = tools.writePlan(5L, "RANGE", "x", "跌破区间下沿", "RANGING", "x", "x");

        assertThat(r).startsWith("REJECTED").contains("已有计划");
        verify(planMapper, never()).insert(any(AiTraderPlan.class));
    }

    /** 补立同样要写行情判断；仓位挂着止盈单的还要目标依据 */
    @Test
    void writePlanRequiresTheMarketRead() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(null);

        assertThat(tools.writePlan(5L, "RANGE", "区间下沿获支撑", "1h收盘跌破区间下沿94000", null, "区间来回", "上沿"))
                .startsWith("REJECTED").contains("marketState");
        assertThat(tools.writePlan(5L, "RANGE", "区间下沿获支撑", "1h收盘跌破区间下沿94000", "RANGING", "区间来回", null))
                .startsWith("REJECTED").contains("targetBasis");
        verify(planMapper, never()).insert(any(AiTraderPlan.class));
    }

    /** 无计划持仓补立：字段取自真实仓位（入场价/当前止损/当前止盈档），修订史起点=补立 */
    @Test
    void writePlanBackfillsPlanlessPosition() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        when(planMapper.selectOne(any())).thenReturn(null);

        String r = tools.writePlan(5L, "RANGE", "区间下沿获支撑", "1h收盘跌破区间下沿94000",
                "RANGING", "94000~110000 区间来回", "110000 是区间上沿");

        assertThat(r).contains("ok");
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(cap.capture());
        AiTraderPlan p = cap.getValue();
        assertThat(p.getSymbol()).isEqualTo("BTCUSDT");
        assertThat(p.getSide()).isEqualTo("LONG");
        assertThat(p.getEntryPrice()).isEqualByComparingTo("100000");
        assertThat(p.getStopLossPrice()).isEqualByComparingTo("95000");
        assertThat(TargetRung.of(p)).singleElement().satisfies(t -> {
            assertThat(t.price()).isEqualByComparingTo("110000");
            assertThat(t.percent()).isEqualByComparingTo("100");
        });
        assertThat(p.getInvalidationCondition()).contains("94000");
        assertThat(p.getMarketState()).isEqualTo("RANGING");
        assertThat(p.getMarketView()).isEqualTo("94000~110000 区间来回");
        assertThat(p.getTargetBasis()).isEqualTo("110000 是区间上沿");
        assertThat(p.getRevisionsJson()).contains("补立");
        // 补立同样绑仓位：id 已经 findPosition 对 sim 校验过
        assertThat(p.getPositionId()).isEqualTo(5L);
    }

    /** 市价开仓响应即带仓位 id，计划落库时直接绑定——配对从"事后算"变成"当场存"的源头 */
    @Test
    void marketOpenPersistsPositionIdFromResponse() {
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(888L);
        resp.setPositionId(42L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        String r = openOnce(tools);

        assertThat(r).contains("888");
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(cap.capture());
        assertThat(cap.getValue().getPositionId()).isEqualTo(42L);
        assertThat(cap.getValue().getMarketState()).isEqualTo("TRENDING");
        assertThat(cap.getValue().getTargetBasis()).isEqualTo("110000 是箱体高度");
        // 上下文异步补写，落库那一刻为空
        assertThat(cap.getValue().getEntryCtxJson()).isNull();
    }

    /**
     * 回执带 facts：市价开 taker 0.05% + 平仓 taker 0.05%，名义 1000 → 往返 1；
     * 止损 5000 = 5% = 2.5 倍 1h ATR(2000) = 1.25 倍 4h ATR(4000)；止损打掉亏 50+1、到目标赚 100−1，R=1.94；亏 51 占权益 10000 的 0.51%。
     * 只有这些数，没有历史上够不够得着的比例
     */
    @Test
    void openReceiptCarriesFacts() {
        EntryContext entryContext = mock(EntryContext.class);
        when(entryContext.atr14(eq("BTCUSDT"), eq("1h"), anyLong())).thenReturn(new BigDecimal("2000"));
        when(entryContext.atr14(eq("BTCUSDT"), eq("4h"), anyLong())).thenReturn(new BigDecimal("4000"));
        TradeTools withAtr = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"),
                planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, entryContext, () -> true, _ -> null, new AccountGate(), shadowStore);
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(890L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        JsonNode receipt = MAPPER.readTree(openOnce(withAtr));

        assertThat(receipt.path("entries").get(0).path("orderId").asLong()).isEqualTo(890L);
        JsonNode facts = receipt.path("facts").path("batch");
        assertThat(facts.path("entryRef").asDecimal()).isEqualByComparingTo("100000");
        assertThat(facts.path("notional").asDecimal()).isEqualByComparingTo("1000");
        assertThat(facts.path("feeRoundTrip").asDecimal()).isEqualByComparingTo("1");
        assertThat(facts.path("stopDistancePct").asDecimal()).isEqualByComparingTo("5");
        assertThat(facts.path("atrInterval").asString(null)).isEqualTo("1h");
        assertThat(facts.path("stopDistanceAtr").asDecimal()).isEqualByComparingTo("2.5");
        assertThat(facts.path("atr14Of4h").asDecimal()).isEqualByComparingTo("4000");
        assertThat(facts.path("stopDistanceAtrOf4h").asDecimal()).isEqualByComparingTo("1.25");
        assertThat(facts.path("lossAtStop").asDecimal()).isEqualByComparingTo("51");
        assertThat(facts.path("gainAtTargets").asDecimal()).isEqualByComparingTo("99");
        assertThat(facts.path("rewardRiskAfterFees").asDecimal()).isEqualByComparingTo("1.94");
        assertThat(facts.path("targetsCoverPct").asDecimal()).isEqualByComparingTo("100");
        assertThat(facts.path("riskPctOfEquity").asDecimal()).isEqualByComparingTo("0.51");
        assertThat(facts.has("stopReach")).isFalse();
        assertThat(facts.has("targetReach")).isFalse();
    }

    /** 心跳本身是 4h：回执里心跳周期的那几项就是 4h 的，不再另给一份 */
    @Test
    void fourHourHeartbeatReceiptDoesNotRepeatTheFourHourAtr() {
        EntryContext entryContext = mock(EntryContext.class);
        when(entryContext.atr14(eq("BTCUSDT"), eq("4h"), anyLong())).thenReturn(new BigDecimal("4000"));
        TradeTools fourHour = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"),
                planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "4h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, entryContext, () -> true, _ -> null, new AccountGate(), shadowStore);
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(892L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        JsonNode facts = MAPPER.readTree(openOnce(fourHour)).path("facts").path("batch");

        assertThat(facts.path("atrInterval").asString(null)).isEqualTo("4h");
        assertThat(facts.path("stopDistanceAtr").asDecimal()).isEqualByComparingTo("1.25");
        assertThat(facts.has("atr14Of4h")).isFalse();
        assertThat(facts.has("stopDistanceAtrOf4h")).isFalse();
    }

    /** 限价单按限价计算、开仓手续费按 maker 0.02%：名义 960 → 往返 960×(0.02%+0.05%)=0.67；ATR 取不到就没有那几项 */
    @Test
    void limitReceiptUsesLimitPriceAndMakerFee() {
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(891L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        JsonNode facts = MAPPER.readTree(tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), BigDecimal.valueOf(96000.0))), 10, 95000.0, oneRung("110000"), "PULLBACK", "回踩支撑", "1h收盘跌破95000",
                "TRENDING", "1h 沿均线上行", "前高 110000", "无")).path("facts").path("batch");

        assertThat(facts.path("entryRef").asDecimal()).isEqualByComparingTo("96000");
        assertThat(facts.path("feeRoundTrip").asDecimal()).isEqualByComparingTo("0.67");
        assertThat(facts.path("stopDistancePct").asDecimal()).isEqualByComparingTo("1.04");
        assertThat(facts.has("stopDistanceAtr")).isFalse();
        assertThat(facts.has("atrInterval")).isFalse();
    }

    /**
     * 做多限价 102000 高于现价 100000：sim 当场成交、响应带仓位 id，计划绑上这个仓，止损随单挂上；
     * 这一档自己存着打法、4h 方向、行情判断和破的例；
     * facts 按现价和 taker 估：名义 1000 → 往返 1
     */
    @Test
    void marketableLimitOpensPositionAndBindsPlanAndStop() {
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> entryReceipt(893, "FILLED", call.getArgument(1)));
        when(planMapper.selectOne(any())).thenReturn(null);

        JsonNode receipt = MAPPER.readTree(tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), BigDecimal.valueOf(102000.0))), 10, 95000.0, oneRung("110000"), "BREAKOUT", "突破前高", "1h收盘跌回箱体内",
                "TRENDING", "1h 放量突破", "110000 是箱体高度", "等的 97000 回踩还没到，盘口先撤了墙"));

        assertThat(receipt.path("status").asString()).isEqualTo("ok");
        assertThat(receipt.path("entries").get(0).path("status").asString()).isEqualTo("filled");
        ArgumentCaptor<FuturesOpenRequest> req = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient).openPosition(eq(99L), req.capture());
        assertThat(req.getValue().getOrderType()).isEqualTo("LIMIT");
        assertThat(req.getValue().getLimitPrice()).isEqualByComparingTo("102000");
        assertThat(req.getValue().getStopLosses()).singleElement().satisfies(sl -> assertThat(sl.getPrice()).isEqualByComparingTo("95000"));
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(plan.getValue().getPositionId()).isEqualTo(42L);
        assertThat(plan.getValue().getEntryPrice()).isEqualByComparingTo("100000");
        assertThat(plan.getValue().getStopLossPrice()).isEqualByComparingTo("95000");
        assertThat(PlanEntry.read(plan.getValue())).singleElement().satisfies(e -> {
            assertThat(e.getStatus()).isEqualTo("FILLED");
            assertThat(e.getFilledPrice()).isEqualByComparingTo("100000");
            assertThat(e.getPlayType()).isEqualTo("BREAKOUT");
            assertThat(e.getDir4h()).isEqualTo("DOWN");
            assertThat(e.getMarketState()).isEqualTo("TRENDING");
            assertThat(e.getOffPlan()).isEqualTo("等的 97000 回踩还没到，盘口先撤了墙");
        });
        // 只写了「无」一个词的不算破例，带标点、引号也一样；后面还有话的照原话算
        PlanEntry said = new PlanEntry();
        for (String nothing : List.of("无", "「无」。", "None.")) {
            said.setOffPlan(nothing);
            assertThat(said.departure()).as(nothing).isNull();
        }
        for (String something : List.of("无需等跌破，直接做", "None, but the close has not printed yet")) {
            said.setOffPlan(something);
            assertThat(said.departure()).isEqualTo(something);
        }
        JsonNode facts = receipt.path("facts").path("batch");
        assertThat(facts.path("entryRef").asDecimal()).isEqualByComparingTo("100000");
        assertThat(facts.path("feeRoundTrip").asDecimal()).isEqualByComparingTo("1");
    }

    /** 不设止盈也能开：sim 那边一张止盈单都没有，计划没有目标位，回执没有盈利和盈亏比两项 */
    @Test
    void openWithoutTakeProfit() {
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(892L);
        resp.setPositionId(42L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        JsonNode receipt = MAPPER.readTree(tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, null, "TREND_FOLLOW", "趋势延续", "1h收盘跌破95000",
                "TRENDING", "1h 沿均线上行", "写了也不存", "无"));

        ArgumentCaptor<FuturesOpenRequest> req = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient).openPosition(eq(99L), req.capture());
        assertThat(req.getValue().getTakeProfits()).isEmpty();
        assertThat(req.getValue().getStopLosses()).hasSize(1);
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(plan.getValue().getTakeProfitsJson()).isNull();
        // 没有目标位，目标依据也不存
        assertThat(plan.getValue().getTargetBasis()).isNull();
        assertThat(plan.getValue().getMarketView()).isEqualTo("1h 沿均线上行");
        assertThat(receipt.path("facts").path("batch").has("lossAtStop")).isTrue();
        assertThat(receipt.path("facts").path("batch").has("gainAtTargets")).isFalse();
        assertThat(receipt.path("facts").path("batch").has("rewardRiskAfterFees")).isFalse();
    }

    /** 开仓带分档止盈：sim 收到的是每档的价位和折好的数量，计划里存的是价位和占比 */
    @Test
    void openWithTakeProfitLadder() {
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(893L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);

        tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, List.of(rung("105000", "50"), rung("110000", "30")), "BREAKOUT", "突破前高", "1h收盘跌回箱体内",
                "TRENDING", "1h 放量突破箱体", "箱体高度", "无");

        ArgumentCaptor<FuturesOpenRequest> req = ArgumentCaptor.forClass(FuturesOpenRequest.class);
        verify(simTradeClient).openPosition(eq(99L), req.capture());
        assertThat(req.getValue().getTakeProfits())
                .extracting(t -> t.getPrice().toPlainString() + "×" + t.getQuantity().toPlainString())
                .containsExactly("105000×0.005", "110000×0.003");
        ArgumentCaptor<AiTraderPlan> plan = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(plan.capture());
        assertThat(TargetRung.text(TargetRung.of(plan.getValue()))).isEqualTo("105000(50%) / 110000(30%)");
    }

    /** 加仓带的止盈档追加在仓位现有档位后面，合计超过 sim 的 4 档就拒 */
    @Test
    void addOnTakeProfitRungsCappedBySimLimit() {
        FuturesPositionDTO held = longPosition();
        held.setTakeProfits(List.of(
                new FuturesTakeProfit("t1", new BigDecimal("106000"), new BigDecimal("0.005")),
                new FuturesTakeProfit("t2", new BigDecimal("107000"), new BigDecimal("0.005"))));
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(held));

        String r = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, List.of(rung("105000", "30"), rung("110000", "30"), rung("120000", "40")), "PULLBACK", "回踩确认支撑", "1h收盘跌破97000",
                "TRENDING", "1h 沿均线上行", "前高", "无");

        assertThat(r).startsWith("REJECTED").contains("已经有 2 个止盈价位").contains("最多 4 个");
        verify(simTradeClient, never()).openPosition(anyLong(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void targetPriceLimitIncludesPendingEntries(boolean reusePrices) {
        List<FuturesOrderResponse> pending = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            FuturesOrderResponse order = pendingEntry(11 + i, "99000", "95000", "0.01");
            order.setLeverage(10);
            order.setTakeProfits(List.of(new FuturesTakeProfit("t" + i, BigDecimal.valueOf(105000 + i * 1000), order.getQuantity())));
            pending.add(order);
        }
        when(simTradeClient.getPendingOrders(99L, null)).thenReturn(pending);
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(call -> entryReceipt(9, "FILLED", call.getArgument(1)));
        String result = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(new BigDecimal("0.01"), null)),
                10, 95000.0, reusePrices ? List.of(rung("105000.0", "50"), rung("106000.0", "50"))
                        : List.of(rung("110000", "50"), rung("120000", "50")), "PULLBACK", "回踩", "跌破支撑",
                "TRENDING", "1h 沿均线上行", "前高", "无");
        if (reusePrices) {
            assertThat(MAPPER.readTree(result).path("status").asString()).isEqualTo("ok");
            verify(simTradeClient).openPosition(eq(99L), any());
        } else {
            assertThat(result).startsWith("REJECTED").contains("已经有 3 个止盈价位");
            verify(simTradeClient, never()).openPosition(anyLong(), any());
        }
    }

    /** 开仓上下文异步补写：计划先落库拿 id，虚拟线程抓到后按列写回这条计划的 entry_ctx_json；首开不是覆盖、不递旧上下文 */
    @Test
    void entryContextWrittenAsyncAfterPlanPersisted() {
        EntryContext entryContext = mock(EntryContext.class);
        when(entryContext.capture(eq("BTCUSDT"), eq("MARKET"), argThat(v -> v.compareTo(new BigDecimal("100000")) == 0),
                eq(BigDecimal.valueOf(95000.0)), eq(10), anyLong(), eq(false), isNull()))
                .thenReturn("{\"regime\":\"RANGE\"}");
        when(planMapper.insert(any(AiTraderPlan.class))).thenAnswer(inv -> {
            inv.<AiTraderPlan>getArgument(0).setId(43L);
            return 1;
        });
        TradeTools withCtx = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"),
                planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, entryContext, () -> true, _ -> null, new AccountGate(), shadowStore);
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(889L);
        resp.setPositionId(43L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        when(planMapper.selectOne(any())).thenReturn(null);
        when(planMapper.selectByIdForUpdate(43L)).thenAnswer(_ -> { AiTraderPlan p = existingPlan(); p.setId(43L); return p; });

        openOnce(withCtx);

        ArgumentCaptor<AiTraderPlan> inserted = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getEntryCtxJson()).isNull();
        ArgumentCaptor<AiTraderPlan> updated = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper, timeout(2000)).updateById(updated.capture());
        assertThat(updated.getValue().getEntryCtxJson()).isEqualTo("{\"regime\":\"RANGE\"}");
        assertThat(updated.getValue().getId()).isEqualTo(43L);
    }

    // ---------- 下单结果未知：幂等键 + 同键重发 ----------

    /** 常规开仓参数（护栏全过），下单链路的用例都用它 */
    private String openOnce(TradeTools t) {
        return t.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, oneRung("110000"), "BREAKOUT", "突破前高", "1h收盘跌回箱体内",
                "TRENDING", "1h 放量突破箱体", "110000 是箱体高度", "无");
    }

    /**
     * 读超时和 sim 回的"处理中"都只说明结果未知——sim 那边很可能已经成交了。
     * 必须拿同一个 clientRequestId 重发去问结果（sim 侧幂等，重发不会多成交），
     * 而不是当失败回给模型让它重下一单。
     */
    @Test
    void timeoutResentWithSameRequestIdUntilResultKnown() {
        List<String> keys = new ArrayList<>();
        when(simTradeClient.openPosition(eq(99L), any())).thenAnswer(inv -> {
            keys.add(((FuturesOpenRequest) inv.getArgument(1)).getClientRequestId());
            if (keys.size() == 1) {
                throw new ResourceAccessException("I/O error on POST request: 读超时");
            }
            if (keys.size() == 2) {
                throw new SimTradeClient.SimBizException(ErrorCode.ORDER_IN_FLIGHT.getCode(),
                        "请求处理中，请稍后用同一 clientRequestId 重试");
            }
            FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
            resp.setOrderId(888L);
            return resp;
        });

        String r = openOnce(tools);

        assertThat(r).contains("888");
        assertThat(keys).hasSize(3).doesNotContainNull();
        // 三次同一个键：sim 侧幂等据此判定是同一笔，只会成交一次
        assertThat(Set.copyOf(keys)).hasSize(1);
        assertThat(tools.actions()).singleElement()
                .satisfies(a -> assertThat(a.path("status").asString(null)).isEqualTo("ok"));
    }

    /**
     * 重发到头仍问不到结果：不能回 ERROR——模型看见失败会重下一单，那就是双仓。
     * 必须明说结果未知并让它先去核对账户。
     */
    @Test
    void unknownOutcomeTellsModelToCheckAccountInsteadOfRetrying() {
        when(simTradeClient.openPosition(eq(99L), any()))
                .thenThrow(new ResourceAccessException("I/O error on POST request: 读超时"));

        String r = openOnce(tools);

        assertThat(r).startsWith("UNKNOWN: ").contains("可能已经成交")
                .contains("get_account").contains("切勿直接重复下单");
        verify(simTradeClient, times(3)).openPosition(eq(99L), any());
        assertThat(tools.actions()).singleElement()
                .satisfies(a -> assertThat(a.path("status").asString(null)).isEqualTo("unknown"));
        verify(planMapper).insert(any(AiTraderPlan.class));
    }

    /** 明确的业务失败（没成交）不重发，原样回给模型 */
    @Test
    void businessFailureNotResent() {
        when(simTradeClient.openPosition(eq(99L), any()))
                .thenThrow(new IllegalStateException("sim api 业务失败 code=1751 msg=余额不足"));

        String r = openOnce(tools);

        assertThat(r).startsWith("ERROR: ").contains("余额不足");
        assertThat(tools.actions()).singleElement()
                .satisfies(a -> assertThat(a.path("status").asString(null)).isEqualTo("error"));
        verify(simTradeClient, times(1)).openPosition(eq(99L), any());
    }

    /**
     * 本轮预算已耗尽：唤醒回路那边正在超时作废，cancel(true) 未必立刻停住图里的工具调用，
     * 写工具必须自己拒发——否则作废的一轮还会往 sim 塞单，下一轮开局就是没人认领的仓位。
     */
    @Test
    void expiredRoundRejectsAllWriteTools() {
        TradeTools late = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> new BigDecimal("100000"),
                planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, System.currentTimeMillis() - 1,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), shadowStore);

        assertThat(openOnce(late)).startsWith("REJECTED").contains("本轮已超时");
        assertThat(late.closePosition(5L, 0.01, "失效条件触发")).contains("本轮已超时");
        assertThat(late.setStopLoss(5L, 98000.0, "上移锁保本")).contains("本轮已超时");
        assertThat(late.setTakeProfit(5L, oneRung("120000"), "趋势加速")).contains("本轮已超时");
        assertThat(late.cancelOrder(List.of(11L), "计划失效")).contains("本轮已超时");
        // 连持仓查询都不该发出：超时后一次 sim 调用都不欠
        verifyNoInteractions(simTradeClient);
    }

    /**
     * 真跑事故复现：模型重试时丢了 symbol 参数，空 symbol 打到上游拉回全市场数组炸掉解析。
     * 白名单必须挡在行情查询之前——模型要收到的是可修正的拒因，不是解析异常。
     */
    @Test
    void blankSymbolRejectedBeforeMarketFetch() {
        TradeTools strict = new TradeTools(simTradeClient, 99L, Set.of("BTCUSDT"), Set.of("BTCUSDT", "ETHUSDT"),
                sym -> { throw new IllegalStateException("不该发起行情查询"); },
                planStore, watchStore,
                new TradeTools.WakeCtx(7L, 1, "1h", 1785171600000L, DEADLINE,
                        new TraderRiskConfig(1, 20, new BigDecimal("50"), true, true), null),
                MESSAGES, mock(EntryContext.class), () -> true, _ -> null, new AccountGate(), shadowStore);

        String r = strict.openPosition(null, "SHORT", List.of(new EntryRung(BigDecimal.valueOf(0.64), null)), 20, 64980.0, oneRung("64640"), "BREAKOUT", "突破", "收回箱体",
                "TRENDING", "跌破箱体", "箱体高度", "无");

        assertThat(r).startsWith("REJECTED").contains("不是委托人选的可交易币").contains("完整给出全部参数");
    }

    /**
     * 真跑事故复现：模型重试时丢参数。stopLossPrice 曾是 primitive double，漏传绑成 0.0，
     * 护栏的 null 检查永不触发、LONG 的方向校验「0 >= 入场价」为假——直接放行一张
     * 止损价为0（永不触发）的裸多单，工具还回执成功。必须拒。
     */
    @Test
    void missingStopLossRejectedInsteadOfOpeningNakedLong() {
        String r = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, null, oneRung("110000"), "BREAKOUT", "突破前高", "1h收盘跌回箱体内",
                "TRENDING", "1h 放量突破箱体", "箱体高度", "无");

        assertThat(r).startsWith("REJECTED").contains("止损");
        verify(simTradeClient, never()).openPosition(anyLong(), any());
    }

    /**
     * 同向已有仓位＝加仓，现在直接成交：审批闸门拆掉后这条路径不该再被拦下，
     * 且计划要走加仓覆盖（coversPlan）而不是新立一份。
     */
    @Test
    void addOnFillsImmediately() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(777L);
        resp.setPositionId(5L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        AiTraderPlan old = existingPlan();
        old.setEntryCtxJson("{\"atr1h\":1500,\"openAtr1h\":1400}");
        when(planMapper.selectOne(any())).thenReturn(old);

        String r = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.01), null)), 10, 95000.0, oneRung("110000"), "PULLBACK", "回踩确认支撑", "1h收盘跌破97000",
                "RANGING", "97000~110000 来回", "区间上沿", "无");

        assertThat(r).doesNotStartWith("REJECTED").contains("777");
        assertThat(tools.actions().get(0).path("status").asString(null)).isEqualTo("ok");
        verify(simTradeClient).openPosition(eq(99L), any());
        // coversPlan 由同向持仓/开仓挂单推出：覆盖走 updateById，判成新立就会多插一行
        verify(planMapper, atLeastOnce()).updateById(any(AiTraderPlan.class));
        verify(planMapper, never()).insert(any(AiTraderPlan.class));
        // 抓入场上下文时标成覆盖，递过去的是库里那份旧上下文，首开那份 ATR 从里面带
        verify(entryContext, timeout(2000)).capture(eq("BTCUSDT"), any(), any(), any(), anyInt(), anyLong(),
                eq(true), eq("{\"atr1h\":1500,\"openAtr1h\":1400}"));
        // 现有保护单的数量没超过仓位，不重挂
        verify(simTradeClient, never()).setStopLoss(anyLong(), any());
        verify(simTradeClient, never()).setTakeProfit(anyLong(), any());
    }

    /** 同币同向还挂着限价单时再挂一张：计划走覆盖，不能把挂着那张的计划归档掉 */
    @Test
    void secondOrderWhileSameSidePendingCoversPlan() {
        when(entryContext.capture(any(), any(), any(), any(), anyInt(), anyLong(), anyBoolean(), any()))
                .thenThrow(new IllegalStateException("上下文不可用"));
        FuturesOrderResponse pending = new FuturesOrderResponse();
        pending.setStatus("PENDING");
        pending.setQuantity(new BigDecimal("0.01"));
        pending.setLimitPrice(new BigDecimal("98000"));
        pending.setUpdatedAt(LocalDateTime.now());
        pending.setOrderId(600L);
        pending.setSymbol("BTCUSDT");
        pending.setOrderSide("OPEN_LONG");
        pending.setLimitPrice(new BigDecimal("98000"));
        pending.setLeverage(10);
        when(simTradeClient.getPendingOrders(eq(99L), any())).thenReturn(List.of(pending));
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(601L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);
        AiTraderPlan first = existingPlan();
        PlanEntry batch = new PlanEntry();
        batch.setOffPlan("首批破的例");
        PlanEntry.save(first, List.of(batch));
        when(planMapper.selectOne(any())).thenReturn(first);

        String r = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.02), BigDecimal.valueOf(97000.0))), 10, 95000.0, oneRung("110000"), "PULLBACK", "二次回踩", "1h收盘跌破96000",
                "RANGING", "96000~110000 来回", "区间上沿", "加仓破的例");

        assertThat(r).doesNotStartWith("REJECTED").contains("601");
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(cap.capture());
        assertThat(cap.getValue().getId()).isEqualTo(21L);
        assertThat(cap.getValue().getRevisionsJson()).contains("1h收盘跌回98000下方");
        // 加仓覆盖：行情判断和论点一样换成新的
        assertThat(cap.getValue().getMarketState()).isEqualTo("RANGING");
        assertThat(cap.getValue().getMarketView()).isEqualTo("96000~110000 来回");
        assertThat(cap.getValue().getTargetBasis()).isEqualTo("区间上沿");
        // 逐档记录是追加的：首批的原样留着，新的一批带自己的论点和破例；计划上的失效条件换成了新的，首批那条抄在它自己身上
        assertThat(PlanEntry.read(cap.getValue())).extracting(PlanEntry::isAdd, PlanEntry::getSignalsUsed, PlanEntry::getOffPlan,
                e -> e.invalidation(cap.getValue())).containsExactly(tuple(false, null, "首批破的例", "1h收盘跌回98000下方"),
                tuple(true, "二次回踩", "加仓破的例", "1h收盘跌破96000"));
        verify(planMapper, never()).insert(any(AiTraderPlan.class));
    }

    /** 平仓同理：进来就是市价单，不再有转请求那一跳 */
    @Test
    void closeFillsImmediately() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(778L);
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(resp);

        String r = tools.closePosition(5L, 0.01, "失效条件触发");

        assertThat(r).doesNotStartWith("REJECTED").contains("778");
        verify(simTradeClient).closePosition(eq(99L), any());
    }

    /** 平不存在的仓位：与 sl/tp 同一句拒因，不把模型抄错的 id 打到 sim */
    @Test
    void closeUnknownPositionRejectedBeforeSim() {
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(longPosition()));

        String r = tools.closePosition(999L, 0.01, "x");

        assertThat(r).startsWith("REJECTED").contains("positionId不存在");
        verify(simTradeClient, never()).closePosition(anyLong(), any());
    }

    /** 平仓理由进计划修订史：归档后整理记忆看得到"为什么平"，不再只留在 actions_json 里。计划按仓位币向找 */
    @Test
    void closeLeavesReasonInPlanRevisions() {
        FuturesPositionDTO pos = longPosition();
        pos.setId(42L);
        when(simTradeClient.getAllPositions(99L)).thenReturn(List.of(pos));
        AiTraderPlan plan = existingPlan();
        plan.setPositionId(42L);
        when(planMapper.selectOne(any())).thenReturn(plan);
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(779L);
        when(simTradeClient.closePosition(eq(99L), any())).thenReturn(resp);

        String r = tools.closePosition(42L, 0.01, "失效条件触发：1h收盘跌破64200");

        assertThat(r).contains("779");
        ArgumentCaptor<AiTraderPlan> cap = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(cap.capture());
        assertThat(cap.getValue().getRevisionsJson()).contains("平仓").contains("1h收盘跌破64200").contains("0.01");
    }

    /**
     * 保证金占比按开仓那一刻现算的权益：同一轮先平后开，护栏要按平完之后的权益算。
     * 按 10000 权益合法的数量（保证金 4000=40%），权益只剩 5000 时就是 80%，拒且给出上限处的数量
     */
    @Test
    void marginCapUsesEquityAtOpenTime() {
        when(simTradeClient.getEquity(99L)).thenReturn(new BigDecimal("5000"));

        String r = tools.openPosition("BTCUSDT", "LONG", List.of(new EntryRung(BigDecimal.valueOf(0.4), null)), 10, 95000.0, null, "BREAKOUT", "突破前高", "1h收盘跌回箱体内",
                "TRENDING", "1h 放量突破箱体", null, "无");

        assertThat(r).startsWith("REJECTED").contains("本次各档合计数量最多");
        verify(simTradeClient, never()).openPosition(anyLong(), any());
    }

    /** 同轮内平掉再开同向仓＝重开不是加仓：sim 上无同向持仓/挂单，计划走新立，旧计划由 TraderPlanStore.open 归档 */
    @Test
    void reentryWithoutExposureOpensNewPlan() {
        when(planMapper.selectOne(any())).thenReturn(existingPlan());
        FuturesOrderResponse resp = new FuturesOrderResponse();
        resp.setStatus("FILLED");
        resp.setUpdatedAt(LocalDateTime.now());
        resp.setOrderId(889L);
        resp.setPositionId(43L);
        when(simTradeClient.openPosition(eq(99L), any())).thenReturn(resp);

        String r = openOnce(tools);

        assertThat(r).contains("889");
        ArgumentCaptor<AiTraderPlan> archived = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).updateById(archived.capture());
        assertThat(archived.getValue().getId()).isEqualTo(21L);
        assertThat(archived.getValue().getStatus()).isEqualTo(AiTraderPlan.STATUS_CLOSED);
        ArgumentCaptor<AiTraderPlan> inserted = ArgumentCaptor.forClass(AiTraderPlan.class);
        verify(planMapper).insert(inserted.capture());
        assertThat(inserted.getValue().getPositionId()).isEqualTo(43L);
        assertThat(inserted.getValue().getRevisionsJson()).isNull();
    }
}
