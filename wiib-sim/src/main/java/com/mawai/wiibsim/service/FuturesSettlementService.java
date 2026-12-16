package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.entity.FuturesFundingHolding;
import com.mawai.wiibcommon.entity.FuturesOrder;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.FuturesTakeProfit;
import com.mawai.wiibcommon.entity.User;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.market.TradeEvent;
import com.mawai.wiibsim.config.FuturesLeverageBracketRegistry;
import com.mawai.wiibsim.config.TradingConfig;
import com.mawai.wiibsim.ledger.LedgerCtx;
import com.mawai.wiibsim.ledger.LedgerTx;
import com.mawai.wiibsim.mapper.FuturesFundingHoldingMapper;
import com.mawai.wiibsim.mapper.FuturesOrderMapper;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import com.mawai.wiibsim.mapper.UserMapper;
import com.mawai.wiibsim.util.FairLockRegistry;
import com.mawai.wiibcommon.handover.RoleChanged;
import com.mawai.wiibcommon.handover.Start;
import org.springframework.context.event.EventListener;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.Executor;
import java.util.concurrent.locks.Lock;

import static com.mawai.wiibcommon.enums.LedgerBizType.*;
import static com.mawai.wiibsim.service.FuturesHelper.*;
import static com.mawai.wiibsim.util.FairLockRegistry.posKey;
import static com.mawai.wiibsim.util.FairLockRegistry.symKey;

@Slf4j
@Service
@RequiredArgsConstructor
public class FuturesSettlementService {

    private static final int PRICE_SCALE = 8;

    private final UserService userService;
    private final UserMapper userMapper;
    private final FuturesPositionMapper positionMapper;
    private final FuturesOrderMapper orderMapper;
    private final TradingConfig tradingConfig;
    private final FuturesLeverageBracketRegistry bracketRegistry;
    private final FuturesPrices prices;
    private final FuturesPositionIndexService positionIndexService;
    private final FuturesRiskService riskService;
    private final CrossMarginService crossMarginService;
    private final CrossLiquidationService crossLiquidationService;
    private final FairLockRegistry lockRegistry;
    private final LedgerTx ledgerTx;
    /** 限价开仓成交告诉 agent：trader 的单子成交了，当场叫醒它 */
    private final TradeEventPublisher eventPublisher;
    private final LimitOrderIndex limitIndex;
    private final ClosedPositionCleanup closedPositionCleanup;
    /** 资金费快照：收之前先认领 */
    private final FuturesFundingHoldingMapper holdingMapper;
    /** 补处理孤儿单交给它，关停时等它清零 */
    private final Executor executor;

    /** amount：实际扣到（正）或收到（负）的数 */
    record FundingFeeChargeResult(boolean success, boolean checkLiquidation, BigDecimal amount) {}

    /** 冷启动上任时重建索引；交接上任不做，旧实例一直维护着 */
    @EventListener
    public void rebuildOnColdStart(RoleChanged changed) {
        // 重建与每小时对账是同一件事：按 DB 的 PENDING 单把索引补回去（ZADD 同 member 覆盖 score）
        if (changed.how() == Start.COLD) {
            reconcileLimitOrderIndex();
        }
    }

    // ==================== 限价单触发 ====================

    /**
     * 这段行情穿过的限价单：买单（开多、平空）要有价低于挂单价，卖单（开空、平多）要有价高于挂单价，
     * 挂单时就穿价的 taker 单碰到挂单价就算；挂单之后的行情才算。逐笔成交、补漏 K 线、兜底巡检都走这里
     */
    public List<TradeHit> limitHits(String symbol, List<PriceTick> ticks) {
        List<TradeHit> hits = new ArrayList<>();
        for (var crossed : limitIndex.crossedFutures(symbol, ticks, orderMapper::selectById)) {
            FuturesOrder order = crossed.order();
            hits.add(new TradeHit(crossed.tick(), false, order.getUserId(),
                    () -> triggerLimitOrder(order, crossed.price())));
        }
        return hits;
    }

    /** pending 是捞索引时读到的那张挂单，这里只用它的 id 和它在索引里的位置 */
    private void triggerLimitOrder(FuturesOrder pending, BigDecimal triggerPrice) {
        Long orderId = pending.getId();
        try {
            // 同一单被几条路径（成交 Stream、补漏、巡检）并发打进来也只有一个CAS成功，其余affected=0，无害
            boolean triggered = markOrderTriggered(orderId, triggerPrice);
            // CAS正常返回才摘索引：没改到说明这单早不是PENDING，索引是过期项，一样该清；
            // 抛异常不摘，单子还是PENDING、索引还在，下一笔穿过再来
            limitIndex.remove(pending);
            if (!triggered) return;
            FuturesOrder order = orderMapper.selectById(orderId);
            if (order != null) {
                processTriggeredOrder(order);
            }
        } catch (Exception e) {
            log.error("futures限价单触发失败 orderId={}", orderId, e);
        }
    }

    boolean markOrderTriggered(Long orderId, BigDecimal triggerPrice) {
        int affected = orderMapper.casUpdateToTriggered(orderId, triggerPrice);
        if (affected > 0) {
            log.info("futures限价单触发 orderId={} triggerPrice={}", orderId, triggerPrice);
            return true;
        }
        return false;
    }

    void processTriggeredOrder(FuturesOrder order) {
        if (!"TRIGGERED".equals(order.getStatus())) return;

        if (!order.getOrderSide().startsWith("OPEN")) {
            Lock lock = lockRegistry.tryLockAsSystem(posKey(order.getPositionId()));
            if (lock == null) {
                log.warn("futures限价成交获锁超时，交给补扫 orderId={} posId={}", order.getId(), order.getPositionId());
                return;
            }
            try {
                processLocked(order);
            } finally {
                lock.unlock();
            }
            return;
        }

        // 开仓成交可能并入同向仓位：币种锁与市价开仓/调杠杆互斥，发现同向仓位再压仓位锁
        // （锁序 sym→pos 与交易侧一致防死锁）；等锁超时留给 TRIGGERED 孤儿补扫
        Lock symLock = lockRegistry.tryLockAsSystem(symKey(order.getUserId(), order.getSymbol()));
        if (symLock == null) {
            log.warn("futures限价开仓成交获锁超时，交给补扫 orderId={}", order.getId());
            return;
        }
        try {
            String side = order.getOrderSide().contains("LONG") ? "LONG" : "SHORT";
            FuturesPosition sameSide = openPositionsOf(order.getUserId(), order.getSymbol()).stream()
                    .filter(p -> p.getSide().equals(side)).findFirst().orElse(null);
            if (sameSide == null) {
                processLocked(order);
                return;
            }
            Lock posLock = lockRegistry.tryLockAsSystem(posKey(sameSide.getId()));
            if (posLock == null) {
                log.warn("futures限价开仓成交获锁超时，交给补扫 orderId={} posId={}", order.getId(), sameSide.getId());
                return;
            }
            try {
                processLocked(order);
            } finally {
                posLock.unlock();
            }
        } finally {
            symLock.unlock();
        }
    }

    // 锁内处理一单。每笔的精确类型由四个执行方法里的 LedgerCtx.mark 给，FUTURES_LIMIT_DEDUCT 只是默认
    private void processLocked(FuturesOrder order) {
        ledgerTx.run(FUTURES_LIMIT_DEDUCT, () -> doProcessTriggeredOrder(order));
    }

    void doProcessTriggeredOrder(FuturesOrder order) {
        LedgerCtx.symbol(order.getSymbol());
        if (!"TRIGGERED".equals(order.getStatus())) return;

        // 先抢占订单处理权，再做资金/仓位副作用；否则实时触发和补偿扫描可能重复成交。
        int processing = orderMapper.casMarkProcessing(order.getId());
        if (processing == 0) return;
        order.setStatus("PROCESSING");

        User user = userService.getById(order.getUserId());
        if (user != null && Boolean.TRUE.equals(user.getIsBankrupt())) {
            orderMapper.casCancel(order.getId(), "PROCESSING", "BANKRUPT");
            return;
        }

        if (order.getOrderSide().startsWith("CLOSE")) {
            processTriggeredCloseOrder(order);
        } else {
            processTriggeredOpenOrder(order);
        }
    }

    private void processTriggeredOpenOrder(FuturesOrder order) {
        boolean isCross = FuturesPosition.CROSS.equals(order.getMarginMode());
        String side = order.getOrderSide().contains("LONG") ? "LONG" : "SHORT";

        // 挂单期间币种格局可能已变（新开了仓/调了杠杆）：成交前按币种级一致性复查，
        // 冲突不硬成交也不改单，直接撤单退款（Binance订单不带杠杆无此问题，我们以撤代改最干净）
        FuturesPosition sameSide = null;
        for (FuturesPosition p : openPositionsOf(order.getUserId(), order.getSymbol())) {
            if (p.isCross() != isCross) {
                cancelTriggeredOrderAndRefund(order, "margin_mode_conflict");
                return;
            }
            if (!Objects.equals(p.getLeverage(), order.getLeverage())) {
                cancelTriggeredOrderAndRefund(order, "leverage_mismatch");
                return;
            }
            if (side.equals(p.getSide())) sameSide = p;
        }

        // 挂着的单是被别人吃掉的，成交价就是挂单价，穿价那一下的好处不归挂单方
        BigDecimal executePrice = order.getLimitPrice();
        BigDecimal quantity = order.getQuantity();
        // 同向并入按合并后总持仓过档
        BigDecimal bracketQty = sameSide != null ? sameSide.getQuantity().add(quantity) : quantity;
        if (!isLeverageAllowed(order.getSymbol(), order.getLeverage(), executePrice.multiply(bracketQty))) {
            cancelTriggeredOrderAndRefund(order, "leverage_not_allowed");
            return;
        }

        // 随单的止损止盈从成交这一刻起算
        long filledAt = System.currentTimeMillis();
        if (order.getStopLosses() != null) order.getStopLosses().forEach(sl -> sl.setCreatedAt(filledAt));
        if (order.getTakeProfits() != null) order.getTakeProfits().forEach(tp -> tp.setCreatedAt(filledAt));

        if (sameSide != null) {
            fillOpenOrderIntoPosition(order, sameSide, executePrice);
            return;
        }

        BigDecimal positionValue = executePrice.multiply(quantity).setScale(2, RoundingMode.HALF_UP);
        BigDecimal margin = positionValue.divide(BigDecimal.valueOf(order.getLeverage()), 2, RoundingMode.CEILING);
        BigDecimal commission = tradingConfig.calculateFuturesCommission(positionValue, false, false);
        if (!chargeOpenFill(order, margin, commission)) return;

        FuturesPosition position = new FuturesPosition();
        position.setUserId(order.getUserId());
        position.setSymbol(order.getSymbol());
        position.setSide(order.getOrderSide().contains("LONG") ? "LONG" : "SHORT");
        position.setMarginMode(order.getMarginMode());
        position.setLeverage(order.getLeverage());
        position.setQuantity(quantity);
        position.setEntryPrice(executePrice);
        position.setMargin(margin);
        position.setFundingFeeTotal(BigDecimal.ZERO);
        position.setStatus("OPEN");

        position.setStopLosses(order.getStopLosses());
        position.setTakeProfits(order.getTakeProfits());

        positionMapper.insert(position);

        // 回填 position_id：限价开仓下单时仓位未生成，不补上这单的开仓手续费就聚合不进仓位已实现盈亏
        int filled = orderMapper.casUpdateToFilled(order.getId(), position.getId(), quantity, executePrice, positionValue,
                commission, margin, null);
        if (filled == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);

        positionIndexService.registerPositionIndex(position);
        if (isCross) crossMarginService.refreshUserIndex(order.getUserId());
        eventPublisher.publishAfterCommit(new TradeEvent(TradeEvent.LIMIT_FILLED, order.getUserId(), position.getId(),
                order.getId(), order.getSymbol(), position.getSide(), quantity, executePrice, null, System.currentTimeMillis()));

        log.info("futures限价开仓成交 orderId={} mode={} price={} margin={}",
                order.getId(), order.getMarginMode(), executePrice, margin);
    }

    /**
     * 限价开仓单成交并入同向仓位（Binance 语义：同向下单即合并，均价加权）。
     * 随单SL/TP追加到仓位现有档位；合计条数超4撤单退款（总量恒不超：仓位≤持仓、订单≤订单量）。
     * 并入不发成交事件，不叫醒 trader
     */
    private void fillOpenOrderIntoPosition(FuturesOrder order, FuturesPosition position, BigDecimal executePrice) {
        BigDecimal addQty = order.getQuantity();
        int leverage = position.getLeverage(); // 一致性已复查，与订单杠杆相同
        BigDecimal oldQty = position.getQuantity();
        BigDecimal newQty = oldQty.add(addQty);

        List<FuturesStopLoss> mergedSl;
        List<FuturesTakeProfit> mergedTp;
        try {
            mergedSl = mergeSlList(position.getStopLosses(), order.getStopLosses(), oldQty, position.getSide());
            mergedTp = mergeTpList(position.getTakeProfits(), order.getTakeProfits(), oldQty, position.getSide());
        } catch (BizException e) {
            // 动钱之前拦住：档位超限不硬成交，撤单退款
            cancelTriggeredOrderAndRefund(order, "sltp_split_limit");
            return;
        }

        BigDecimal addValue = executePrice.multiply(addQty).setScale(2, RoundingMode.HALF_UP);
        BigDecimal addMargin = addValue.divide(BigDecimal.valueOf(leverage), 2, RoundingMode.CEILING);
        BigDecimal commission = tradingConfig.calculateFuturesCommission(addValue, false, false);
        if (!chargeOpenFill(order, addMargin, commission)) return;

        BigDecimal newEntryPrice = position.getEntryPrice().multiply(oldQty)
                .add(executePrice.multiply(addQty))
                .divide(newQty, PRICE_SCALE, RoundingMode.HALF_UP);

        int affected = positionMapper.atomicIncreasePosition(position.getId(), newEntryPrice, addQty, addMargin);
        if (affected == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);

        if (mergedSl != null) positionMapper.updateStopLosses(position.getId(), mergedSl);
        if (mergedTp != null) positionMapper.updateTakeProfits(position.getId(), mergedTp);
        syncProtectionIndex(position, mergedSl, mergedTp, positionIndexService);

        if (!position.isCross()) {
            BigDecimal newMargin = position.getMargin().add(addMargin);
            BigDecimal liqPrice = positionIndexService.calcStaticLiqPrice(position.getSymbol(), position.getSide(),
                    newEntryPrice, newMargin, newQty);
            positionIndexService.updateLiquidationPrice(position.getId(), position.getSymbol(), position.getSide(), liqPrice);
        }
        // 同 mergeNow：全仓加仓并入必须汇入 refreshUserIndex 作废强平安全带（bump 在其内）
        if (position.isCross()) crossMarginService.refreshUserIndex(order.getUserId());

        // 回填 position_id：开仓手续费聚合进仓位已实现盈亏
        int filled = orderMapper.casUpdateToFilled(order.getId(), position.getId(), addQty, executePrice, addValue,
                commission, addMargin, null);
        if (filled == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);

        log.info("futures限价开仓并入 orderId={} posId={} price={} addMargin={} 新均价={}",
                order.getId(), position.getId(), executePrice, addMargin, newEntryPrice);
    }

    /**
     * 限价开仓成交的资金动作，成本 = 成交价下的保证金+手续费。
     * 成本超出挂单时冻结/预留的 frozenAmount（挂单后手续费率调高了）：超出部分要过全仓可用额度，
     * 逐仓还要从余额补扣，过不去就撤单退款、返回 false。
     */
    private boolean chargeOpenFill(FuturesOrder order, BigDecimal margin, BigDecimal commission) {
        BigDecimal frozenAmount = order.getFrozenAmount();
        BigDecimal extra = margin.add(commission).subtract(frozenAmount);
        // 可用额度里已扣掉本单预留，只校验超出部分
        if (extra.signum() > 0) {
            // 先锁 user 行再读可用额度，同 assertCanAfford，不够撤单不抛异常
            userMapper.selectByIdForUpdate(order.getUserId());
            if (crossMarginService.snapshot(order.getUserId()).available().compareTo(extra) < 0) {
                cancelTriggeredOrderAndRefund(order, "insufficient_available");
                return false;
            }
        }

        if (FuturesPosition.CROSS.equals(order.getMarginMode())) {
            // 全仓：挂单期间只是占用记账，成交只实扣手续费（挂单占用随状态翻转自动消失）
            LedgerCtx.mark(FUTURES_OPEN_FEE, "FUTURES_ORDER", order.getId());
            userMapper.atomicSettleBalance(order.getUserId(), commission.negate());
            return true;
        }

        // 逐仓：超出部分先从余额补扣，补不上撤单退冻结；补上了再销冻结
        if (extra.signum() > 0) {
            LedgerCtx.mark(FUTURES_LIMIT_DEDUCT, "FUTURES_ORDER", order.getId());
            if (userMapper.atomicUpdateBalance(order.getUserId(), extra.negate()) == null) {
                cancelTriggeredOrderAndRefund(order, "insufficient_balance");
                return false;
            }
        }
        LedgerCtx.mark(FUTURES_LIMIT_DEDUCT, "FUTURES_ORDER", order.getId());
        BigDecimal afterFrozen = userMapper.atomicDeductFrozenBalance(order.getUserId(), frozenAmount);
        if (afterFrozen == null) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
        if (extra.signum() < 0) {
            LedgerCtx.mark(FUTURES_LIMIT_REFUND, "FUTURES_ORDER", order.getId());
            userMapper.atomicUpdateBalance(order.getUserId(), extra.negate());
        }
        return true;
    }

    private List<FuturesPosition> openPositionsOf(Long userId, String symbol) {
        return positionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                .eq(FuturesPosition::getUserId, userId)
                .eq(FuturesPosition::getSymbol, symbol)
                .eq(FuturesPosition::getStatus, "OPEN"));
    }

    private void processTriggeredCloseOrder(FuturesOrder order) {
        FuturesPosition position = positionMapper.selectById(order.getPositionId());
        if (position == null || !"OPEN".equals(position.getStatus())) {
            orderMapper.casUpdateStatus(order.getId(), "PROCESSING", "CANCELLED");
            return;
        }

        // 剩下的仓位不够这张单平，就把剩下的全平掉
        BigDecimal closeQty = order.getQuantity().min(position.getQuantity());
        // 挂着的单是被别人吃掉的，成交价就是挂单价
        BigDecimal executePrice = order.getLimitPrice();

        boolean isFullClose = closeQty.compareTo(position.getQuantity()) == 0;

        BigDecimal marginPart = isFullClose ? position.getMargin()
                : position.getMargin().multiply(closeQty).divide(position.getQuantity(), 2, RoundingMode.HALF_UP);
        CloseFill fill = closeFill(position, executePrice, closeQty, marginPart, tradingConfig, false);
        BigDecimal closeValue = fill.value(closeQty);

        if (isFullClose) {
            int affected = positionMapper.casClosePosition(position.getId(), "CLOSED", fill.price(), fill.pnl());
            if (affected == 0) {
                // 仓位已被并发平掉，订单取消，禁止重复返款
                orderMapper.casUpdateStatus(order.getId(), "PROCESSING", "CANCELLED");
                return;
            }

            closedPositionCleanup.run(position);
        } else {
            int affected = positionMapper.atomicPartialClose(position.getId(), closeQty, marginPart);
            if (affected == 0) {
                // 仓位已被并发平掉或改掉，订单取消，禁止重复返款
                orderMapper.casUpdateStatus(order.getId(), "PROCESSING", "CANCELLED");
                return;
            }

            if (!position.isCross()) {
                // 限价部分平仓成交后 qty/margin 已变，刷新逐仓强平索引。
                BigDecimal newQty = position.getQuantity().subtract(closeQty);
                BigDecimal newMargin = position.getMargin().subtract(marginPart);
                BigDecimal liqPrice = positionIndexService.calcStaticLiqPrice(
                        position.getSymbol(), position.getSide(), position.getEntryPrice(), newMargin, newQty);
                positionIndexService.updateLiquidationPrice(position.getId(), position.getSymbol(), position.getSide(), liqPrice);
            }
        }

        // 全仓只结盈亏净额(可为负，穿仓由settle处理)；逐仓返还保证金±盈亏−手续费，closeFill 已封顶
        if (position.isCross()) {
            crossMarginService.settle(order.getUserId(), fill.pnl().subtract(fill.commission()),
                    FUTURES_CLOSE_SETTLE, "POSITION", position.getId());
        } else {
            // 覆盖方法级默认 FUTURES_LIMIT_DEDUCT：这笔是平仓结算返还，不是开仓扣款
            LedgerCtx.mark(FUTURES_CLOSE_SETTLE, "FUTURES_ORDER", order.getId());
            userMapper.atomicUpdateBalance(order.getUserId(), fill.left(marginPart));
        }
        int filled = orderMapper.casUpdateToFilled(order.getId(), null, closeQty, fill.price(), closeValue,
                fill.commission(), null, fill.pnl());
        if (filled == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);

        log.info("futures限价平仓成交 orderId={} qty={} price={} pnl={}",
                order.getId(), closeQty, fill.price(), fill.pnl());
    }

    private boolean isLeverageAllowed(String symbol, int leverage, BigDecimal notional) {
        int maxAllowed = bracketRegistry.getEffectiveMaxLeverage(symbol, notional);
        return leverage <= maxAllowed;
    }

    private void cancelTriggeredOrderAndRefund(FuturesOrder order, String reason) {
        int affected = orderMapper.casCancel(order.getId(), "PROCESSING", reason);
        if (affected == 0) return;

        // 全仓单没冻结过钱，状态翻转后挂单占用自动消失，无需退款
        BigDecimal frozenAmount = order.getFrozenAmount();
        if (!FuturesPosition.CROSS.equals(order.getMarginMode())
                && frozenAmount != null && frozenAmount.compareTo(BigDecimal.ZERO) > 0) {
            // 退款是"扣冻结 + 进可用"两笔，语义不同：前者销账、后者才是真退回
            LedgerCtx.mark(FUTURES_LIMIT_DEDUCT, "FUTURES_ORDER", order.getId());
            BigDecimal afterFrozen = userMapper.atomicDeductFrozenBalance(order.getUserId(), frozenAmount);
            // 异常状态：cancel 前 frozen 必然存在，扣不到说明数据被并发改动，整事务回滚避免余额凭空增加
            if (afterFrozen == null) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
            LedgerCtx.mark(FUTURES_LIMIT_UNFREEZE, "FUTURES_ORDER", order.getId());
            userMapper.atomicUpdateBalance(order.getUserId(), frozenAmount);
        }
        log.info("futures限价单触发后取消 orderId={} reason={} refund={}",
                order.getId(), reason, frozenAmount);
    }

    // ==================== 补处理TRIGGERED孤儿单 ====================

    public void executeTriggeredOrders() {
        List<FuturesOrder> triggeredOrders = orderMapper.selectList(new LambdaQueryWrapper<FuturesOrder>()
                .eq(FuturesOrder::getStatus, "TRIGGERED")
                .eq(FuturesOrder::getOrderType, "LIMIT"));
        if (triggeredOrders.isEmpty()) return;

        for (FuturesOrder order : triggeredOrders) {
            executor.execute(() -> {
                try {
                    processTriggeredOrder(order);
                } catch (Exception e) {
                    log.error("补处理TRIGGERED订单失败 orderId={}", order.getId(), e);
                }
            });
        }
        log.info("补处理TRIGGERED孤儿单 共{}个", triggeredOrders.size());
    }

    // ==================== 资金费率扣除 ====================

    /**
     * 按资金费快照收一个真单仓位的这一期：金额 = 结算时标记价 × 快照数量 × 费率（到分），费率为正多付空收。
     * 拿不到仓位锁返回 false，调用方过一会儿再来；收过的（快照已认领）、仓位或用户没了的都算处理完
     */
    public boolean chargeHolding(FuturesFundingHolding h, BigDecimal rate, BigDecimal markPrice) {
        Lock lock = lockRegistry.tryLockAsSystem(posKey(h.getHolderId()));
        if (lock == null) {
            log.warn("futures资金费获锁超时，稍后再收 posId={}", h.getHolderId());
            return false;
        }
        FundingFeeChargeResult result;
        try {
            result = ledgerTx.call(FUNDING_FEE_PAY, () -> doChargeHolding(h, rate, markPrice));
        } finally {
            lock.unlock();
        }
        if (result.checkLiquidation()) {
            FuturesPosition latest = positionMapper.selectById(h.getHolderId());
            if (latest == null) return true;
            if (latest.isCross()) {
                crossLiquidationService.checkUser(latest.getUserId());
            } else if ("OPEN".equals(latest.getStatus())) {
                BigDecimal price = markPriceOrNull(latest.getSymbol());
                if (price == null) {
                    log.warn("futures资金费扣光保证金后取不到mark价，本次跳过强平复核 posId={}", latest.getId());
                } else {
                    riskService.checkAndLiquidate(latest.getId(), price);
                }
            }
        }
        return true;
    }

    /**
     * 调用方拿着仓位锁、压着 FUNDING_FEE_PAY 的记账事务。第一句先认领快照：认领不到说明收过了，直接返回；
     * 后面动钱出错整个回滚，快照也回到没收
     */
    FundingFeeChargeResult doChargeHolding(FuturesFundingHolding h, BigDecimal rate, BigDecimal markPrice) {
        if (holdingMapper.casCharged(h.getId()) == 0) return new FundingFeeChargeResult(true, false, BigDecimal.ZERO);
        FuturesPosition pos = positionMapper.selectById(h.getHolderId());
        if (pos == null) {
            holdingMapper.setAmount(h.getId(), BigDecimal.ZERO);
            return new FundingFeeChargeResult(true, false, BigDecimal.ZERO);
        }
        LedgerCtx.symbol(pos.getSymbol());
        // 真实转移机制：正=本仓应付，负=本仓应收（费率>0 多付空收，费率<0 反向）
        BigDecimal transfer = fundingTransfer(h.getSide(), markPrice.multiply(h.getQuantity()), rate);
        FundingFeeChargeResult result = "OPEN".equals(pos.getStatus())
                ? chargeOpen(pos, transfer) : chargeClosed(pos, transfer);
        holdingMapper.setAmount(h.getId(), result.amount());
        return result;
    }

    /**
     * 快照之后已经平掉（含强平）的仓位：收的进余额；付的从余额扣，扣到零为止，差的不收。
     * funding_fee_total 记实际扣到的数，不动 updated_at（已平仓位拿它当平仓时刻）。全仓用户刷新索引、之后做账户级复核
     */
    private FundingFeeChargeResult chargeClosed(FuturesPosition pos, BigDecimal transfer) {
        User user = userMapper.selectByIdForUpdate(pos.getUserId());
        if (user == null || transfer.signum() == 0) return new FundingFeeChargeResult(true, false, BigDecimal.ZERO);
        BigDecimal amount = transfer.signum() < 0 ? transfer : transfer.min(user.getBalance().max(BigDecimal.ZERO));
        if (amount.signum() == 0) return new FundingFeeChargeResult(true, false, BigDecimal.ZERO);
        if (pos.isCross()) {
            crossMarginService.settle(pos.getUserId(), amount.negate(),
                    amount.signum() > 0 ? FUNDING_FEE_PAY : FUNDING_FEE_RECV, "POSITION", pos.getId());
        } else {
            LedgerCtx.mark(amount.signum() > 0 ? FUNDING_FEE_PAY : FUNDING_FEE_RECV, "POSITION", pos.getId());
            userMapper.atomicSettleBalance(pos.getUserId(), amount.negate());
        }
        if (positionMapper.addFundingFeeTotalClosed(pos.getId(), amount) == 0) {
            throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
        }
        return new FundingFeeChargeResult(true, pos.isCross() && amount.signum() > 0, amount);
    }

    /** 还开着的仓位，金额已经按快照算好；收付和兜底同原来那套 */
    private FundingFeeChargeResult chargeOpen(FuturesPosition pos, BigDecimal transfer) {
        if (transfer.signum() == 0) return new FundingFeeChargeResult(true, false, BigDecimal.ZERO);

        if (pos.isCross()) {
            // 全仓：资金费直接对余额结算（可为负，没有"扣保证金"兜底——保证金只是占用数字）；应付方结算后账户级复核
            crossMarginService.settle(pos.getUserId(), transfer.negate(),
                    transfer.signum() > 0 ? FUNDING_FEE_PAY : FUNDING_FEE_RECV, "POSITION", pos.getId());
            int added = positionMapper.atomicAddFundingFeeTotal(pos.getId(), transfer);
            if (added == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
            return new FundingFeeChargeResult(true, transfer.signum() > 0, transfer);
        }

        if (transfer.signum() < 0) {
            // 收取方：入余额；funding_fee_total 记负（净口径，排行榜按累计净付扣回时自然冲正）
            LedgerCtx.mark(FUNDING_FEE_RECV, "POSITION", pos.getId());
            userMapper.atomicUpdateBalance(pos.getUserId(), transfer.negate());
            int added = positionMapper.atomicAddFundingFeeTotal(pos.getId(), transfer);
            if (added == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
            return new FundingFeeChargeResult(true, false, transfer);
        }

        // 支付方三级兜底：余额 → 保证金 → 保证金扣光并触发强平复核
        // 注意：这句返 null（余额不够）是正常分支，切面照样把 mark 取走丢掉、不记账，
        // 不会泄漏到下面扣保证金那条 SQL 上。
        BigDecimal fee = transfer;
        LedgerCtx.mark(FUNDING_FEE_PAY, "POSITION", pos.getId());
        BigDecimal afterPay = userMapper.atomicUpdateBalance(pos.getUserId(), fee.negate());
        if (afterPay != null) {
            int added = positionMapper.atomicAddFundingFeeTotal(pos.getId(), fee);
            if (added == 0) throw new BizException(ErrorCode.CONCURRENT_UPDATE_FAILED);
            return new FundingFeeChargeResult(true, false, fee);
        }

        // 后两级扣的是仓位保证金，不穿过 user 表。那条 SQL 的参数里只有 positionId，
        // 切面既拿不到 userId 也拿不到扣款额，两者都得在这儿标进去。
        // fee 已在 fundingTransfer 里 setScale(2)，与 futures_position.margin 的 numeric(18,2) 对齐，
        // 所以账本的 delta 与 balanceAfter 严格自洽，没有舍入偏差
        LedgerCtx.markPositionFee(pos.getUserId(), pos.getId(), fee);
        BigDecimal marginAfter = positionMapper.atomicDeductFundingFee(pos.getId(), fee);
        if (marginAfter != null) {
            BigDecimal liqPrice = positionIndexService.calcStaticLiqPrice(pos.getSymbol(), pos.getSide(), pos.getEntryPrice(),
                    marginAfter, pos.getQuantity());
            positionIndexService.updateLiquidationPrice(pos.getId(), pos.getSymbol(), pos.getSide(), liqPrice);
            return new FundingFeeChargeResult(true, false, fee);
        }

        // 扣光那条连金额参数都没有（SET margin = 0），扣的就是当前全部保证金，同样由调用点带进来。
        // 按项目对整体覆写的既定做法先加行锁读一次，锁住之后 UPDATE 抹掉的就是这个数，
        // 不会记出"delta=旧快照 / balanceAfter=0"这种自相矛盾的行。
        // 读不到（仓位已关/已删）说明没什么可扣，直接返回——紧跟的 UPDATE 本来也一行不改
        BigDecimal deducted = positionMapper.selectMarginForUpdate(pos.getId());
        if (deducted == null) {
            return new FundingFeeChargeResult(false, false, BigDecimal.ZERO);
        }
        LedgerCtx.markPositionFee(pos.getUserId(), pos.getId(), deducted);
        marginAfter = positionMapper.atomicDeductFundingFeePartial(pos.getId());
        if (marginAfter != null) {
            FuturesPosition updated = positionMapper.selectById(pos.getId());
            if (updated != null && "OPEN".equals(updated.getStatus())) {
                BigDecimal liqPrice = positionIndexService.calcStaticLiqPrice(
                        updated.getSymbol(), updated.getSide(), updated.getEntryPrice(),
                        updated.getMargin(), updated.getQuantity());
                positionIndexService.updateLiquidationPrice(updated.getId(), updated.getSymbol(), updated.getSide(), liqPrice);
            }
            return new FundingFeeChargeResult(true, true, deducted);
        }
        return new FundingFeeChargeResult(false, false, BigDecimal.ZERO);
    }

    // ==================== ZSet索引重建/对账 ====================

    /**
     * 限价单索引对账（周期跑）：把DB里所有PENDING挂单补回ZSet。纯追加不删、幂等——ZADD同member只覆盖score，
     * 重复跑无害；Redis丢键、或触发/撤单路径中途出岔子掉出索引的挂单，靠这个捞回来接着盯价。
     */
    public void reconcileLimitOrderIndex() {
        List<FuturesOrder> pendingOrders = pendingLimitOrders();
        if (pendingOrders.isEmpty()) return;
        for (FuturesOrder order : pendingOrders) {
            limitIndex.add(order);
        }
        log.info("futures限价单索引对账 挂单{}个", pendingOrders.size());
    }

    private List<FuturesOrder> pendingLimitOrders() {
        return orderMapper.selectList(new LambdaQueryWrapper<FuturesOrder>()
                .eq(FuturesOrder::getStatus, "PENDING")
                .eq(FuturesOrder::getOrderType, "LIMIT"));
    }

    // ==================== 内部工具 ====================

    private BigDecimal markPriceOrNull(String symbol) {
        try {
            return prices.mark(symbol);
        } catch (Exception e) {
            return null;
        }
    }
}
