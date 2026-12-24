package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesStopLossRequest;
import com.mawai.wiibcommon.dto.FuturesOrderProtectionRequest;
import com.mawai.wiibcommon.dto.FuturesOpenRequest;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.FuturesTakeProfit;
import com.mawai.wiibquant.external.sim.SimTradeClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;

/**
 * 改止损的那条路，set_stop_loss 和预案的移止损共用：新止损得站在现价的止损一侧（多单在下、空单在上，
 * 不然下一个 tick 就成了市价平仓）；过了才调 sim，整仓一档。
 */
public final class StopOrders {

    private StopOrders() {
    }

    /** 移止损的结果：成功、仓位修改失败、站到了现价另一侧 */
    public sealed interface Outcome permits Moved, PositionFailed, WrongSide {
    }

    /** 挪成了；from 是原来最紧那档，原来没挂止损为 null */
    public record Moved(BigDecimal from, List<PendingProtection.Change> pending) implements Outcome {
    }

    /** 挂单改了，改仓位那步报错 */
    public record PositionFailed(BigDecimal from, List<PendingProtection.Change> pending, Exception cause) implements Outcome {
    }

    /** 新止损在现价的另一侧 */
    public record WrongSide() implements Outcome {
    }

    /**
     * 仓位现挂的止损单按触发先后（最紧的先）摊到仓位现量上，摊不到的不算。
     * 分批止盈或部分平仓之后 sim 只减仓位数量、不减止损单的数量，各档合计会超过仓位；真触发时 sim 也是按仓位现量封顶
     */
    public static List<FuturesStopLoss> effective(FuturesPositionDTO pos) {
        if (pos.getStopLosses() == null) {
            return List.of();
        }
        boolean isLong = "LONG".equals(pos.getSide());
        Comparator<FuturesStopLoss> byPrice = Comparator.comparing(FuturesStopLoss::getPrice);
        List<FuturesStopLoss> out = new ArrayList<>();
        BigDecimal left = pos.getQuantity();
        for (FuturesStopLoss sl : pos.getStopLosses().stream().sorted(isLong ? byPrice.reversed() : byPrice).toList()) {
            BigDecimal qty = sl.getQuantity().min(left);
            if (qty.signum() > 0) {
                FuturesStopLoss part = new FuturesStopLoss(sl.getId(), sl.getPrice(), qty);
                part.setCreatedAt(sl.getCreatedAt());
                out.add(part);
                left = left.subtract(qty);
            }
        }
        return out;
    }

    /**
     * 仓位现挂的止盈单按触发先后（最近的先）摊到仓位现量上，摊不到的不算。
     * 手动或预案平掉一部分之后 sim 只减仓位数量、不减止盈单的数量；真触发时 sim 按止盈单数量和仓位现量取小
     */
    public static List<FuturesTakeProfit> effectiveTargets(FuturesPositionDTO pos) {
        if (pos.getTakeProfits() == null) {
            return List.of();
        }
        boolean isLong = "LONG".equals(pos.getSide());
        Comparator<FuturesTakeProfit> byPrice = Comparator.comparing(FuturesTakeProfit::getPrice);
        List<FuturesTakeProfit> out = new ArrayList<>();
        BigDecimal left = pos.getQuantity();
        for (FuturesTakeProfit tp : pos.getTakeProfits().stream().sorted(isLong ? byPrice : byPrice.reversed()).toList()) {
            BigDecimal qty = tp.getQuantity().min(left);
            if (qty.signum() > 0) {
                FuturesTakeProfit part = new FuturesTakeProfit(tp.getId(), tp.getPrice(), qty);
                part.setCreatedAt(tp.getCreatedAt());
                out.add(part);
                left = left.subtract(qty);
            }
        }
        return out;
    }

    /**
     * 这个仓位当前的止损单全被打掉，相对开仓价亏多少（止损已经挪过成本的是负数，即锁住的利润）；不计手续费，没挂止损的仓位算 0。
     * 数量按仓位现量封顶：分批止盈之后止损单上的数量还是旧的
     */
    public static BigDecimal lossAtStops(FuturesPositionDTO pos) {
        return effective(pos).stream().map(sl -> ("LONG".equals(pos.getSide())
                ? pos.getEntryPrice().subtract(sl.getPrice()) : sl.getPrice().subtract(pos.getEntryPrice()))
                .multiply(sl.getQuantity())).reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    /** 这张开仓挂单成交后被它带的止损打掉的价差损失，不含手续费；平仓挂单算 0 */
    public static BigDecimal lossAtStops(FuturesOrderResponse order) {
        if (order.getOrderSide() == null || !order.getOrderSide().startsWith("OPEN_")) {
            return BigDecimal.ZERO;
        }
        FuturesPositionDTO pending = new FuturesPositionDTO();
        pending.setSide(order.getOrderSide().substring("OPEN_".length()));
        pending.setEntryPrice(order.getLimitPrice());
        pending.setQuantity(order.getQuantity());
        pending.setStopLosses(order.getStopLosses());
        return lossAtStops(pending);
    }

    public static BigDecimal pctOfEquity(BigDecimal amount, BigDecimal equity) {
        return amount.multiply(BigDecimal.valueOf(100)).divide(equity, 2, RoundingMode.HALF_UP);
    }

    /** 仓位现挂止损里最紧的那一档；没挂为 null */
    public static BigDecimal tightest(FuturesPositionDTO pos) {
        return TradeGuard.extremePrice(pos.getStopLosses() == null ? List.of()
                : pos.getStopLosses().stream().map(FuturesStopLoss::getPrice).toList(), "LONG".equals(pos.getSide()));
    }

    /**
     * 把仓位止损换成 newStop，同组还挂着的入场档一起改
     *
     * @param tightenOnly 同组挂单只改新止损比它自己带的止损紧的档（预案移止损）；false 时往哪边挪都改
     */
    public static Outcome move(SimTradeClient sim, long simUserId, FuturesPositionDTO pos, BigDecimal newStop, BigDecimal mark,
                               String group, boolean tightenOnly, Function<Exception, String> describe) {
        boolean isLong = "LONG".equals(pos.getSide());
        if (isLong ? newStop.compareTo(mark) >= 0 : newStop.compareTo(mark) <= 0) {
            return new WrongSide();
        }
        BigDecimal tightest = tightest(pos);
        // 先改同组还挂着的档，最后改仓位
        List<PendingProtection.Change> changes = new ArrayList<>();
        for (FuturesOrderResponse order : PendingProtection.orders(sim, simUserId, pos.getSymbol(), pos.getSide(), group)) {
            BigDecimal ownStop = TradeGuard.extremePrice(order.getStopLosses() == null ? List.of()
                    : order.getStopLosses().stream().map(FuturesStopLoss::getPrice).toList(), isLong);
            // 新止损得在这档入场价的外侧，不然这档保留原样；tightenOnly 时还得比它自己带的止损紧
            boolean outside = isLong ? newStop.compareTo(order.getLimitPrice()) < 0 : newStop.compareTo(order.getLimitPrice()) > 0;
            boolean tighter = ownStop == null || (isLong ? newStop.compareTo(ownStop) > 0 : newStop.compareTo(ownStop) < 0);
            if (!outside || tightenOnly && !tighter) {
                changes.add(new PendingProtection.Change(order.getOrderId(), PendingProtection.RETAINED, order.getStopLosses(), null));
                continue;
            }
            FuturesOpenRequest.StopLoss sl = new FuturesOpenRequest.StopLoss();
            sl.setPrice(newStop);
            sl.setQuantity(order.getQuantity());
            FuturesOrderProtectionRequest protection = new FuturesOrderProtectionRequest();
            protection.setStopLosses(List.of(sl));
            changes.add(PendingProtection.update(sim, simUserId, order, protection, order.getStopLosses(), describe));
        }
        FuturesStopLossRequest req = new FuturesStopLossRequest();
        req.setPositionId(pos.getId());
        FuturesStopLossRequest.StopLossItem item = new FuturesStopLossRequest.StopLossItem();
        item.setPrice(newStop);
        // 不传数量：sim 在仓位锁内取整仓现量。
        req.setStopLosses(List.of(item));
        try {
            sim.setStopLoss(simUserId, req);
        } catch (Exception e) {
            if (PendingProtection.count(changes, PendingProtection.UPDATED) > 0) {
                return new PositionFailed(tightest, changes, e);
            }
            throw e;
        }
        return new Moved(tightest, changes);
    }
}
