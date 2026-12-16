package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibcommon.dto.PaperOrderQuery;
import com.mawai.wiibcommon.dto.PaperOrderRequest;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.FuturesFeeRates;
import com.mawai.wiibcommon.market.TradeFilterDefaults;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 影子单：trader 认真考虑过但没真做的单子。这里管记、查和把结果抄回来，不碰账户。
 * 成交和结果在 sim 的纸面单里按真单规则跑（盘口成交、止损止盈、手续费、资金费、满 24 小时按盘口市价平）；
 * 用到的时候（同币同向再记一张、主人页列出来、每日反思备料）去 sim 同步一次，结束而且资金费收完了就抄回来、算 R 和钱
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraderShadowStore {

    /** 记下多久到期 */
    static final long LIFE_MS = 24 * 3_600_000L;
    /** 建单结果不明的，过了这么久 sim 那边还查不到就当没建成，删掉 */
    static final long UNKNOWN_GIVE_UP_MS = 5 * 60_000L;
    private static final int SCALE = 8;

    private final AiTraderShadowMapper mapper;
    private final SimTradeClient simTradeClient;

    /** 墙钟注入点 */
    LongSupplier nowMs = System::currentTimeMillis;

    /** 它要记的一张影子单，工具参数原样；limitPrice 为空是按现价入场 */
    public record Spec(String symbol, String side, BigDecimal quantity, BigDecimal limitPrice, BigDecimal stopPrice,
                       BigDecimal targetPrice, String whyNot, Long ledgerRef) {
    }

    /** 记一张的结果 */
    public sealed interface Placed {
        record Ok(AiTraderShadow shadow) implements Placed {
        }

        /** 现价入场按实际成交价复核止损没过，没记下；entry 是那个成交价 */
        record Rejected(BigDecimal entry) implements Placed {
        }

        /** sim 没回结果：行留着，之后同步时去 sim 确认，有就接上、没有就删 */
        record Unknown(AiTraderShadow shadow) implements Placed {
        }
    }

    /**
     * 一张影子单写得全不全：方向合法；数量为正、对得上步长和最小名义额（同真单）；止损、目标都有，各在入场价该在的那一侧；
     * 止损离入场价不小于来回手续费的 2 倍；限价不能当场就成交（同真单）；写了为什么不真做。通过返回 null，否则是拒因
     *
     * @param mark 现在的标记价
     */
    public static String validate(Spec spec, BigDecimal mark, PromptCatalog prompts, AgentLang lang) {
        boolean isLong = "LONG".equals(spec.side());
        if (!isLong && !"SHORT".equals(spec.side())) {
            return prompts.get(lang, "trader.guard.sideInvalid");
        }
        // 零和负数挡在方向校验之前：做多的止损、做空的目标填 0 也在「对的一侧」
        if (spec.stopPrice() == null || spec.stopPrice().signum() <= 0) {
            return prompts.get(lang, "trader.guard.stopLossRequired");
        }
        if (spec.targetPrice() == null || spec.targetPrice().signum() <= 0) {
            return prompts.get(lang, "trader.guard.shadowTargetRequired");
        }
        if (spec.whyNot() == null || spec.whyNot().isBlank()) {
            return prompts.get(lang, "trader.guard.shadowWhyNotRequired");
        }
        BigDecimal limit = spec.limitPrice();
        // 买入限价不低于现价、卖出限价不高于现价：记下去当场就算成交，不是限价
        if (limit != null && (isLong ? limit.compareTo(mark) >= 0 : limit.compareTo(mark) <= 0)) {
            return prompts.get(lang, "trader.guard.shadowLimitMarketable", Map.of(
                    "rule", prompts.get(lang, isLong ? "trader.guard.limitMarketableLong" : "trader.guard.limitMarketableShort"),
                    "limit", plain(limit), "mark", plain(mark)));
        }
        BigDecimal entry = limit == null ? mark : limit;
        String qty = quantityReject(spec, entry, prompts, lang);
        if (qty != null) return qty;
        if (isLong ? spec.stopPrice().compareTo(entry) >= 0 : spec.stopPrice().compareTo(entry) <= 0) {
            return prompts.get(lang, "trader.guard.stopLossDirection", Map.of(
                    "rule", prompts.get(lang, isLong ? "trader.guard.stopLossRuleLong" : "trader.guard.stopLossRuleShort"),
                    "entry", plain(entry)));
        }
        // 止损离入场价至少是来回手续费的 2 倍，手续费和结算时算 R 的同一套；回执里的最小距离往上取 4 位有效数字
        BigDecimal min = fees(entry, limit != null, spec.stopPrice()).multiply(BigDecimal.TWO);
        BigDecimal distance = entry.subtract(spec.stopPrice()).abs();
        if (distance.compareTo(min) < 0) {
            return prompts.get(lang, "trader.guard.shadowStopTooClose", Map.of("entry", plain(entry),
                    "distance", plain(distance), "min", plain(min.round(new MathContext(4, RoundingMode.UP)))));
        }
        if (isLong ? spec.targetPrice().compareTo(entry) <= 0 : spec.targetPrice().compareTo(entry) >= 0) {
            return prompts.get(lang, "trader.guard.takeProfitDirection", Map.of("rule",
                    prompts.get(lang, isLong ? "trader.guard.takeProfitRuleLong" : "trader.guard.takeProfitRuleShort")));
        }
        return null;
    }

    /** 数量和真单一样查：正数、交易所步长、最小名义额（按入场参照价） */
    private static String quantityReject(Spec spec, BigDecimal entry, PromptCatalog prompts, AgentLang lang) {
        BigDecimal qty = spec.quantity();
        if (qty == null || qty.signum() <= 0) {
            return prompts.get(lang, "trader.guard.quantityPositive");
        }
        TradeFilterDefaults.Filter filter = TradeFilterDefaults.futures(spec.symbol());
        if (filter == null) return null;
        if (qty.compareTo(filter.minQty()) < 0 || qty.remainder(filter.stepSize()).signum() != 0) {
            return prompts.get(lang, "trader.guard.qtyStep", Map.of("symbol", spec.symbol(),
                    "step", plain(filter.stepSize()), "min", plain(filter.minQty()), "given", plain(qty)));
        }
        BigDecimal notional = qty.multiply(entry);
        if (notional.compareTo(filter.minNotional()) < 0) {
            return prompts.get(lang, "trader.guard.minNotional", Map.of("symbol", spec.symbol(),
                    "notional", plain(notional.setScale(2, RoundingMode.HALF_UP)), "min", plain(filter.minNotional())));
        }
        return null;
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    // ==================== 记、查 ====================

    /** 这个币这个方向还没结束的那张（同时最多一张）：先去 sim 同步，结束了返回 null */
    public AiTraderShadow openOne(long traderId, int roundNo, String symbol, String side) {
        AiTraderShadow s = mapper.selectOne(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .eq(AiTraderShadow::getRoundNo, roundNo)
                .eq(AiTraderShadow::getSymbol, symbol)
                .eq(AiTraderShadow::getSide, side)
                .eq(AiTraderShadow::getStatus, AiTraderShadow.STATUS_OPEN));
        if (s == null) return null;
        sync(new ArrayList<>(List.of(s)));
        AiTraderShadow now = mapper.selectById(s.getId());
        return now != null && AiTraderShadow.STATUS_OPEN.equals(now.getStatus()) ? now : null;
    }

    /**
     * 记一张：先插行（同币同向已有没结束的会撞唯一索引），再拿行号当幂等键去 sim 建纸面单。
     * sim 明确拒了删行、往上抛；没回结果的行留着，之后同步再确认。入场参照价：限价，或现在的标记价，sim 成交了换成实际成交价
     *
     * @param wakeTime 记下它的那一轮的唤醒时刻
     */
    public Placed place(long traderId, int roundNo, long wakeTime, Spec spec, BigDecimal mark) {
        long now = nowMs.getAsLong();
        AiTraderShadow s = new AiTraderShadow();
        s.setTraderId(traderId);
        s.setRoundNo(roundNo);
        s.setWakeTime(wakeTime);
        s.setSymbol(spec.symbol());
        s.setSide(spec.side());
        s.setQuantity(spec.quantity());
        s.setLimitPrice(spec.limitPrice());
        s.setEntryPrice(spec.limitPrice() == null ? mark : spec.limitPrice());
        s.setStopPrice(spec.stopPrice());
        s.setTargetPrice(spec.targetPrice());
        s.setWhyNot(spec.whyNot().strip());
        s.setLedgerRef(spec.ledgerRef());
        s.setPlacedAt(now);
        s.setExpiresAt(now + LIFE_MS);
        s.setStatus(AiTraderShadow.STATUS_OPEN);
        mapper.insert(s);
        PaperOrderView v;
        try {
            v = simTradeClient.createPaperOrder(new PaperOrderRequest(clientKey(s), spec.symbol(), spec.side(),
                    spec.quantity(), spec.limitPrice(), spec.stopPrice(), spec.targetPrice()));
        } catch (RuntimeException e) {
            if (SimTradeClient.isTransportFailure(e)) {
                log.warn("[Shadow] 建纸面单没回结果，之后同步再确认 id={} msg={}", s.getId(), e.toString());
                return new Placed.Unknown(s);
            }
            mapper.deleteById(s.getId());
            throw e;
        }
        if (PaperOrderView.REJECTED.equals(v.status())) {
            mapper.deleteById(s.getId());
            return new Placed.Rejected(v.entryPrice());
        }
        attach(s, v);
        return new Placed.Ok(s);
    }

    /** 本局的影子单，新的在前；还没结束的先去 sim 同步 */
    public List<AiTraderShadow> list(long traderId, int roundNo) {
        List<AiTraderShadow> all = new ArrayList<>(mapper.selectList(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .eq(AiTraderShadow::getRoundNo, roundNo)
                .orderByDesc(AiTraderShadow::getId)));
        sync(all);
        return all;
    }

    /** 本局进过每日反思、出了结果的影子单：账本里"拦下几张"和按方向的合计数的就是这些 */
    public List<AiTraderShadow> reviewed(long traderId, int roundNo) {
        return mapper.selectList(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .eq(AiTraderShadow::getRoundNo, roundNo)
                .eq(AiTraderShadow::getStatus, AiTraderShadow.STATUS_SETTLED)
                .isNotNull(AiTraderShadow::getReviewId)
                .orderByAsc(AiTraderShadow::getId));
    }

    /** 这几张记上进了哪一篇每日反思 */
    public void markReviewed(List<Long> ids, long reviewId) {
        if (!ids.isEmpty()) {
            mapper.update(null, new LambdaUpdateWrapper<AiTraderShadow>()
                    .in(AiTraderShadow::getId, ids)
                    .set(AiTraderShadow::getReviewId, reviewId));
        }
    }

    /** 保留窗口外的过期轮次整局清除 */
    public void purgeRounds(long traderId, int maxRoundNo) {
        mapper.delete(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .le(AiTraderShadow::getRoundNo, maxRoundNo));
    }

    /** 删 trader：不分轮次全清 */
    public void purgeAll(long traderId) {
        mapper.delete(new LambdaQueryWrapper<AiTraderShadow>().eq(AiTraderShadow::getTraderId, traderId));
    }

    private static String clientKey(AiTraderShadow s) {
        return "shadow-" + s.getId();
    }

    /** 接上建好的纸面单：入场价、记下和到期时刻都以 sim 为准 */
    private void attach(AiTraderShadow s, PaperOrderView v) {
        mapper.attachPaper(s.getId(), v.id());
        s.setPaperOrderId(v.id());
        if (v.entryPrice() != null) s.setEntryPrice(v.entryPrice());
        s.setPlacedAt(v.createdAtMs());
        s.setExpiresAt(v.expireAtMs());
        mapper.updateById(s);
    }

    // ==================== 同步 ====================

    /**
     * 同步这些行（就地改，删掉的从列表里拿掉）。sim 不可用就照库里现状，不往外抛：主人页、每日反思照样能用。
     * 建单结果不明的：按幂等键去 sim 问，有就接上，过了一会儿还没有就删行；
     * 接上纸面单还没结束的：结束而且资金费收完了就抄回来
     */
    void sync(List<AiTraderShadow> rows) {
        try {
            resolveUnknown(rows);
            List<AiTraderShadow> tracked = rows.stream().filter(s -> s.getPaperOrderId() != null
                    && AiTraderShadow.STATUS_OPEN.equals(s.getStatus())).toList();
            if (tracked.isEmpty()) return;
            List<PaperOrderView> views = simTradeClient.queryPaperOrders(
                    new PaperOrderQuery(tracked.stream().map(AiTraderShadow::getPaperOrderId).toList(), null));
            for (AiTraderShadow s : tracked) {
                views.stream().filter(v -> v.id().equals(s.getPaperOrderId())).findFirst().ifPresent(v -> apply(s, v));
            }
        } catch (Exception e) {
            log.warn("[Shadow] 去 sim 同步影子单失败，照库里现状 msg={}", e.toString());
        }
    }

    /** 建单结果不明（没接上纸面单）的：按幂等键问 sim，有就接上；过了一会儿还没有就当没建成，删行 */
    private void resolveUnknown(List<AiTraderShadow> rows) {
        List<AiTraderShadow> unknown = rows.stream().filter(s -> s.getPaperOrderId() == null
                && AiTraderShadow.STATUS_OPEN.equals(s.getStatus())).toList();
        if (unknown.isEmpty()) return;
        List<PaperOrderView> found = simTradeClient.queryPaperOrders(
                new PaperOrderQuery(null, unknown.stream().map(TraderShadowStore::clientKey).toList()));
        long now = nowMs.getAsLong();
        for (AiTraderShadow s : unknown) {
            PaperOrderView v = found.stream().filter(f -> f.clientKey().equals(clientKey(s))).findFirst().orElse(null);
            if (v != null) {
                attach(s, v);
            } else if (now - s.getPlacedAt() > UNKNOWN_GIVE_UP_MS) {
                log.warn("[Shadow] 建纸面单一直查不到，当没建成，删掉 id={}", s.getId());
                mapper.deleteById(s.getId());
                rows.remove(s);
            }
        }
    }

    /** 纸面单的现状抄回来：成交了换上实际入场价；结束而且资金费收完了，抄结果、算 R 和钱 */
    private void apply(AiTraderShadow s, PaperOrderView v) {
        if (!v.settled()) {
            // 还没结束：只写入场价这一列，变了才写
            if (v.entryPrice() != null && v.entryPrice().compareTo(s.getEntryPrice()) != 0) {
                s.setEntryPrice(v.entryPrice());
                mapper.update(null, new LambdaUpdateWrapper<AiTraderShadow>()
                        .eq(AiTraderShadow::getId, s.getId())
                        .set(AiTraderShadow::getEntryPrice, v.entryPrice()));
            }
            return;
        }
        if (v.entryPrice() != null) s.setEntryPrice(v.entryPrice());
        s.setFunding(v.fundingTotal());
        s.setSettledAt(v.closedAtMs());
        switch (v.status()) {
            case "CLOSED" -> {
                BigDecimal qty = v.quantity();
                s.setStatus(AiTraderShadow.STATUS_SETTLED);
                s.setOutcome(v.outcome());
                s.setExitPrice(v.exitPrice());
                s.setEntryFee(v.entryFee());
                s.setExitFee(v.exitFee());
                BigDecimal net = net(s, v.entryPrice(), v.exitPrice(), qty, v.entryFee(), v.exitFee(), v.fundingTotal());
                s.setR(net.divide(v.entryPrice().subtract(s.getStopPrice()).abs().multiply(qty), 2, RoundingMode.HALF_UP));
                s.setPnl(net.setScale(SCALE, RoundingMode.HALF_UP));
            }
            case "UNFILLED" -> s.setStatus(AiTraderShadow.STATUS_UNFILLED);
            default -> s.setStatus(AiTraderShadow.STATUS_NO_DATA);
        }
        mapper.updateById(s);
    }

    /** 要是做了的净盈亏：价差 × 方向 × 数量 − 入场费 − 出场费 − 资金费 */
    private static BigDecimal net(AiTraderShadow s, BigDecimal entry, BigDecimal exit, BigDecimal qty,
                                  BigDecimal entryFee, BigDecimal exitFee, BigDecimal funding) {
        BigDecimal move = "LONG".equals(s.getSide()) ? exit.subtract(entry) : entry.subtract(exit);
        return move.multiply(qty).subtract(entryFee).subtract(exitFee).subtract(funding);
    }

    /** 来回手续费：入场一侧限价按 maker、按现价进按 taker，出场一侧按出场价 taker */
    private static BigDecimal fees(BigDecimal entry, boolean limit, BigDecimal exit) {
        return entry.multiply(limit ? FuturesFeeRates.MAKER : FuturesFeeRates.TAKER).add(exit.multiply(FuturesFeeRates.TAKER));
    }
}
