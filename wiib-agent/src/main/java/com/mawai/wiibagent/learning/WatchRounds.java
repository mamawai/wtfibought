package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TradeTools;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 盯盘条件命中之后：告诉它这次命中的是哪一轮，那一轮对这个币做了哪些交易动作。
 * 统一复盘的盯盘布防块和尺子（{@link Ruler}）共用
 */
@Component
@RequiredArgsConstructor
public class WatchRounds {

    private final AiTraderDecisionMapper decisionMapper;

    /** 告诉它这次命中的那一轮；midRound 是这一轮进行中插话告诉的，那一轮的 wake_time 早于 woke_at */
    public record Told(AiTraderDecision round, boolean midRound) {
    }

    /** 交易动作的一条腿（反手拆成平仓、开仓两条），at 是这条动作做成的时刻，老行没记为 null */
    public record Leg(JsonNode node, Long at) {
    }

    /**
     * 告诉它这次命中的那一轮。开场白里告诉的，woke_at 就是那一轮的 wake_time；进行中插话告诉的，找那时在跑的那一轮。
     * 还没告诉过它为 null；插话那种找不到那一轮时 round 为 null
     */
    public Told told(AiTrader t, AiTraderWatch w) {
        if (w.getWokeAt() == null) {
            return null;
        }
        // 日线边界上 REVIEW 行与例行轮同一个 wake_time，只认唤醒轮
        AiTraderDecision d = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .eq(AiTraderDecision::getWakeTime, w.getWokeAt())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .last("LIMIT 1"));
        if (d != null) {
            return new Told(d, false);
        }
        // 这个币的单币轮和整盘轮都在跑时，命中交给的是单币轮：PG 升序空值排在后面，单币轮在前
        return new Told(decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                .and(q -> q.isNull(AiTraderDecision::getSymbol).or().eq(AiTraderDecision::getSymbol, w.getForSymbol()))
                .le(AiTraderDecision::getWakeTime, w.getWokeAt())
                .ge(AiTraderDecision::getCreatedAt, TradePairing.localOf(w.getWokeAt()))
                .orderByAsc(AiTraderDecision::getSymbol)
                .last("LIMIT 1")), true);
    }

    /**
     * 一批命中各是哪一轮告诉它的，按条件编号给，还没告诉过的不在里面。尺子要数整局的命中：
     * 开场白里告诉的一次查出来、只取认动作要的几列，进行中插话告诉的少，逐条找
     */
    public Map<Long, Told> toldAll(AiTrader t, List<AiTraderWatch> fired) {
        List<AiTraderWatch> told = fired.stream().filter(w -> w.getWokeAt() != null).toList();
        Map<Long, AiTraderDecision> atOpening = new HashMap<>();
        if (!told.isEmpty()) {
            decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                            .select(AiTraderDecision::getId, AiTraderDecision::getWakeTime, AiTraderDecision::getSymbol,
                                    AiTraderDecision::getActionsJson)
                            .eq(AiTraderDecision::getTraderId, t.getId())
                            .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                            .in(AiTraderDecision::getKind, AiTraderDecision.WAKE_KINDS)
                            .in(AiTraderDecision::getWakeTime, told.stream().map(AiTraderWatch::getWokeAt).collect(Collectors.toSet())))
                    .forEach(d -> atOpening.putIfAbsent(d.getWakeTime(), d));
        }
        Map<Long, Told> out = new HashMap<>();
        for (AiTraderWatch w : told) {
            AiTraderDecision d = atOpening.get(w.getWokeAt());
            out.put(w.getId(), d != null ? new Told(d, false) : told(t, w));
        }
        return out;
    }

    /**
     * 那一轮对这个币的交易动作，一条腿一个，按做的先后。认不出动的是哪个币的照列
     *
     * @param since 插话告诉它的时刻：只要这之后做的；老行的动作没记时刻，照列。开场白里告诉的给 null
     */
    public static List<Leg> legs(AiTraderDecision d, String symbol, Long since, Coins coins) {
        List<Leg> out = new ArrayList<>();
        if (d.getActionsJson() == null || d.getActionsJson().isBlank()) {
            return out;
        }
        for (JsonNode action : MAPPER.readTree(d.getActionsJson())) {
            if (since != null && action.path("at").asLong(Long.MAX_VALUE) < since) {
                continue;
            }
            // 反手拆成两条腿，腿上没有时刻，用外层这条的
            Long at = action.has("at") ? action.path("at").asLong() : null;
            for (JsonNode a : TradeActions.legs(action)) {
                String tool = a.path("tool").asString(null);
                String coin = coins.of(a, d);
                if (tool != null && TradeTools.SERIAL_TOOLS.contains(tool) && (coin == null || coin.equals(symbol))) {
                    out.add(new Leg(a, at));
                }
            }
        }
        return out;
    }

    /** 认动作动的是哪个币：本局各计划绑的仓位编号、入场档的订单号各是哪个币的 */
    public record Coins(Map<Long, String> byPosition, Map<Long, String> byOrder) {
        public static Coins of(List<AiTraderPlan> plans) {
            Map<Long, String> byPosition = new HashMap<>();
            Map<Long, String> byOrder = new HashMap<>();
            for (AiTraderPlan p : plans) {
                if (p.getPositionId() != null) {
                    byPosition.put(p.getPositionId(), p.getSymbol());
                }
                PlanEntry.read(p).stream().map(PlanEntry::getOrderId).filter(Objects::nonNull)
                        .forEach(id -> byOrder.put(id, p.getSymbol()));
            }
            return new Coins(byPosition, byOrder);
        }

        /**
         * 这条动作动的是哪个币；认不出给 null。盯盘按为哪个币布的认：写了 forSymbol 用它，没写的单币轮是这一轮的币、整盘轮是被盯的币；
         * 其余看参数里的币，没写币的按仓位编号、订单号查
         */
        String of(JsonNode leg, AiTraderDecision d) {
            JsonNode args = leg.path("args");
            if ("set_watch".equals(leg.path("tool").asString(null))) {
                String forSymbol = args.path("forSymbol").asString(null);
                return forSymbol != null ? forSymbol : d.getSymbol() != null ? d.getSymbol() : args.path("symbol").asString(null);
            }
            String symbol = args.path("symbol").asString(null);
            if (symbol != null) {
                return symbol;
            }
            symbol = byPosition.get(args.path("positionId").asLong(0));
            if (symbol != null) {
                return symbol;
            }
            // 撤单：看撤的是哪几张单
            for (JsonNode id : args.path("orderIds")) {
                symbol = byOrder.get(id.asLong(0));
                if (symbol != null) {
                    return symbol;
                }
            }
            return null;
        }
    }
}
