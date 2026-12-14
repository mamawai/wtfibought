package com.mawai.wiibagent.trader.trade;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderShadowMapper;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.FuturesFeeRates;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Map;

/**
 * 影子单：trader 认真考虑过但没真做的单子。这里管记、查和结算，不碰账户。
 * 结算在用到的时候才做：同一个币同一个方向要再记一张时、主人页列出来时。用的是库里的 5m K 线（算之前先补缺的），晚算结果一样
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraderShadowStore {

    static final long BAR_MS = KlineHistoryStore.DEFAULT_BAR_MILLIS;
    /** 记下多久到期：到期还没碰到止损和目标的，按收盘价出 */
    static final long LIFE_MS = 24 * 3_600_000L;

    private final AiTraderShadowMapper mapper;
    private final KlineHistoryStore historyStore;

    /** 它要记的一张影子单，工具参数原样；limitPrice 为空是按现价入场 */
    public record Spec(String symbol, String side, BigDecimal limitPrice, BigDecimal stopPrice, BigDecimal targetPrice,
                       String whyNot, Long ledgerRef) {
    }

    /**
     * 一张影子单写得全不全：方向合法；止损、目标都有，各在入场价该在的那一侧；止损离入场价不小于来回手续费的 2 倍；
     * 限价不能当场就成交；写了为什么不真做。通过返回 null，否则是拒因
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

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    /** 这个币这个方向还开着的那张（同时最多一张）：能出结果就先算掉，算完没有开着的返回 null */
    public AiTraderShadow openOne(long traderId, int roundNo, String symbol, String side) {
        AiTraderShadow s = mapper.selectOne(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .eq(AiTraderShadow::getRoundNo, roundNo)
                .eq(AiTraderShadow::getSymbol, symbol)
                .eq(AiTraderShadow::getSide, side)
                .eq(AiTraderShadow::getStatus, AiTraderShadow.STATUS_OPEN));
        return s == null || settle(s) ? null : s;
    }

    /**
     * 记一张。入场参照价：填了限价就是限价，没填是 mark
     *
     * @param wakeTime 记下它的那一轮的唤醒时刻
     * @param placedAt 记下的时刻；从它后面那根 5m 起算结果，满 24 小时到期
     */
    public AiTraderShadow place(long traderId, int roundNo, long wakeTime, Spec spec, BigDecimal mark, long placedAt) {
        AiTraderShadow s = new AiTraderShadow();
        s.setTraderId(traderId);
        s.setRoundNo(roundNo);
        s.setWakeTime(wakeTime);
        s.setSymbol(spec.symbol());
        s.setSide(spec.side());
        s.setLimitPrice(spec.limitPrice());
        s.setEntryPrice(spec.limitPrice() == null ? mark : spec.limitPrice());
        s.setStopPrice(spec.stopPrice());
        s.setTargetPrice(spec.targetPrice());
        s.setWhyNot(spec.whyNot().strip());
        s.setLedgerRef(spec.ledgerRef());
        s.setPlacedAt(placedAt);
        s.setExpiresAt(placedAt + LIFE_MS);
        s.setStatus(AiTraderShadow.STATUS_OPEN);
        mapper.insert(s);
        return s;
    }

    /** 本局的影子单，新的在前；开着的能出结果就先算掉 */
    public List<AiTraderShadow> list(long traderId, int roundNo) {
        List<AiTraderShadow> all = mapper.selectList(new LambdaQueryWrapper<AiTraderShadow>()
                .eq(AiTraderShadow::getTraderId, traderId)
                .eq(AiTraderShadow::getRoundNo, roundNo)
                .orderByDesc(AiTraderShadow::getId));
        all.stream().filter(s -> AiTraderShadow.STATUS_OPEN.equals(s.getStatus())).forEach(this::settle);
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

    /** 这一张能出结果就算掉、落库；还没出结果返回 false */
    private boolean settle(AiTraderShadow s) {
        long from = firstBar(s);
        // 先把这段已收盘的 5m 补齐，库里不缺就不发请求；补不上照库里有的算
        try {
            historyStore.backfillMissing(s.getSymbol(), from, Math.min(s.getExpiresAt(), System.currentTimeMillis()));
        } catch (Exception e) {
            log.warn("[Shadow] 结算前补 5m K 线失败 id={} {} msg={}", s.getId(), s.getSymbol(), e.toString());
        }
        // 从记下那根的下一根起，到收盘不晚于到期时刻的最后一根
        if (!walk(s, historyStore.load(s.getSymbol(), KlineHistoryStore.DEFAULT_INTERVAL, from, s.getExpiresAt() - BAR_MS + 1))) {
            return false;
        }
        mapper.updateById(s);
        return true;
    }

    /** 记下那根的下一根 5m 的开盘时刻，结果从这根起算 */
    private static long firstBar(AiTraderShadow s) {
        return s.getPlacedAt() - Math.floorMod(s.getPlacedAt(), BAR_MS) + BAR_MS;
    }

    /**
     * 逐根走，出了结果就写到 s 上、返回 true。没填入场价的从第一根起就在场；填了限价的要有价穿过限价才算成交
     * （多单要有价低于限价，空单要有价高于，正好等于不算，和模拟盘一样）。
     * 每根先看止损再看目标，同一根里两个都碰到算止损；限价成交的那一根里目标不算（分不清是成交前还是成交后到的）。
     * 只走从第一根起一根接一根连着的那一段，缺了一根，后面的都不用。
     * 到期多等一根 5m 再算（最后那根要先入库）：K 线不全的记算不出；全的，成交了按最后一根的收盘价出，一直没成交记没成交
     *
     * @param bars 记下那根的下一根起、收盘不晚于到期时刻的 5m，按先后
     */
    static boolean walk(AiTraderShadow s, List<KlineBar> bars) {
        boolean isLong = "LONG".equals(s.getSide());
        BigDecimal limit = s.getLimitPrice();
        boolean filled = limit == null;
        KlineBar last = null;
        // 下一根该是哪个开盘时刻
        long next = firstBar(s);
        for (KlineBar bar : bars) {
            if (bar.openTime() != next) {
                break;
            }
            next += BAR_MS;
            boolean filledNow = false;
            if (!filled) {
                if (isLong ? bar.low().compareTo(limit) >= 0 : bar.high().compareTo(limit) <= 0) {
                    continue;
                }
                filled = true;
                filledNow = true;
            }
            last = bar;
            if (isLong ? bar.low().compareTo(s.getStopPrice()) <= 0 : bar.high().compareTo(s.getStopPrice()) >= 0) {
                settled(s, AiTraderShadow.OUTCOME_STOP, s.getStopPrice(), bar.openTime() + BAR_MS);
                return true;
            }
            if (!filledNow && (isLong ? bar.high().compareTo(s.getTargetPrice()) >= 0 : bar.low().compareTo(s.getTargetPrice()) <= 0)) {
                settled(s, AiTraderShadow.OUTCOME_TARGET, s.getTargetPrice(), bar.openTime() + BAR_MS);
                return true;
            }
        }
        if (System.currentTimeMillis() < s.getExpiresAt() + BAR_MS) {
            return false;
        }
        // 连着的那段没走到收盘不晚于到期时刻的最后一根
        if (next + BAR_MS <= s.getExpiresAt()) {
            s.setStatus(AiTraderShadow.STATUS_NO_DATA);
            s.setSettledAt(s.getExpiresAt());
        } else if (last == null) {
            s.setStatus(AiTraderShadow.STATUS_UNFILLED);
            s.setSettledAt(s.getExpiresAt());
        } else {
            settled(s, AiTraderShadow.OUTCOME_EXPIRED, last.close(), s.getExpiresAt());
        }
        return true;
    }

    /** 出了结果：R 是出入场价差扣掉手续费，除以入场参照价到止损的距离 */
    private static void settled(AiTraderShadow s, String outcome, BigDecimal exit, long settledAt) {
        BigDecimal entry = s.getEntryPrice();
        BigDecimal move = "LONG".equals(s.getSide()) ? exit.subtract(entry) : entry.subtract(exit);
        s.setStatus(AiTraderShadow.STATUS_SETTLED);
        s.setOutcome(outcome);
        s.setExitPrice(exit);
        s.setR(move.subtract(fees(entry, s.getLimitPrice() != null, exit))
                .divide(entry.subtract(s.getStopPrice()).abs(), 2, RoundingMode.HALF_UP));
        s.setSettledAt(settledAt);
    }

    /** 来回手续费：入场一侧限价按 maker、按现价进按 taker，出场一侧按出场价 taker */
    private static BigDecimal fees(BigDecimal entry, boolean limit, BigDecimal exit) {
        return entry.multiply(limit ? FuturesFeeRates.MAKER : FuturesFeeRates.TAKER).add(exit.multiply(FuturesFeeRates.TAKER));
    }
}
