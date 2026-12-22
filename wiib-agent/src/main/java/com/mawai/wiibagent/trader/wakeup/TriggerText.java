package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.market.TradeEvent;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;
import java.util.stream.Collectors;

import static com.mawai.wiibagent.trader.wakeup.TriggerWords.TRIGGER;

/**
 * 触发的成文：把它叫醒的事一条一句、"上次唤醒 / 距下次例行"那一行、每种触发在单币轮里问什么。
 * 事实全由代码注入。了结的净盈亏和当时的计划在观察包的【自上次唤醒以来】里，这里不再算一遍。
 */
@Component
class TriggerText {

    /**
     * 开场白的头：逐条报把它叫醒的事，几条一起来的按先后各带自己的时刻；再是"上次唤醒 / 距下次例行"那行，
     * 单币轮那行说的是这个币上次被看到是什么时候，和它"自上次唤醒以来"的窗口同一个起点
     *
     * @param wakeTime     真正醒来的时刻(ms)，"距下一次例行"按它算
     * @param lastWakeTime 整盘轮：本局上一次交易唤醒的时刻；单币轮：这个币上次被看到的时刻。null=本局还没有
     * @param symbol       单币轮只处理的那个币；整盘轮为 null
     */
    String head(AiTrader trader, List<WakeTrigger> triggers, long wakeTime, Long lastWakeTime, String symbol) {
        StringBuilder sb = new StringBuilder();
        boolean batch = triggers.size() > 1;
        if (batch) {
            sb.append(TRIGGER.batch(triggers.size())).append('\n');
        }
        for (WakeTrigger t : triggers) {
            sb.append(batch ? "- " : "").append(line(t)).append('\n');
        }
        return sb.append(lastWakeLine(trader, wakeTime, lastWakeTime, symbol)).append('\n').toString();
    }

    /** 一条触发的一句话：警报报振幅/方向/现价，事件报币/方向/量/价，盯盘命中报条件与命中价和备注，权益回落报现在多少、最高到过多少、回落百分之几，都带自己的时刻 */
    String line(WakeTrigger t) {
        String time = SGT.shortFormat(t.triggeredAt());
        return switch (t) {
            case AlertTrigger a -> TRIGGER.alertHeader(time, a.symbol(), a.amplitudePct().stripTrailingZeros().toPlainString(),
                    direction(a.direction()), a.price().stripTrailingZeros().toPlainString());
            case EventTrigger e -> TRIGGER.eventHeader(time, eventDetail(e.event()));
            // 盯盘条件的时刻带年份，和它条件里的时刻、账户块的 nowSingapore 同一种写法
            case WatchTrigger w -> TRIGGER.watchHeader(SGT.format(w.triggeredAt()),
                    WatchText.detail(w.watch(), w.price()) + WatchText.falsifyTag(w.watch()), WatchText.note(w.watch()));
            case EquityDropTrigger d -> TRIGGER.equityDropHeader(time, usdt(d.equity()), usdt(d.peak()), SGT.shortFormat(d.peakAt()),
                    d.dropPct().stripTrailingZeros().toPlainString(), d.thresholdPct().stripTrailingZeros().toPlainString());
        };
    }

    /** 权益回落警报叫醒的那一轮没跑成：留给下一次整盘轮在【自上次唤醒以来】里补报的那一行 */
    String missedEquityDrop(EquityDropTrigger d) {
        return TRIGGER.equityDropMissed(SGT.shortFormat(d.triggeredAt()), usdt(d.equity()), usdt(d.peak()), SGT.shortFormat(d.peakAt()),
                d.dropPct().stripTrailingZeros().toPlainString(), d.thresholdPct().stripTrailingZeros().toPlainString()) + '\n';
    }

    private static String usdt(BigDecimal v) {
        return Decimals.plain(v.setScale(2, RoundingMode.HALF_UP));
    }

    private static String direction(String code) {
        return switch (code) {
            case AlertTrigger.UP -> TRIGGER.directionUp();
            case AlertTrigger.DOWN -> TRIGGER.directionDown();
            default -> TRIGGER.directionFlat();
        };
    }

    /** 整盘轮被触发叫醒时，排在第一段的问题前面多问的话：权益回落警报问一句，别的触发没有，空串 */
    String bookQuestions(List<WakeTrigger> triggers) {
        return triggers.stream().anyMatch(EquityDropTrigger.class::isInstance)
                ? TRIGGER.equityDropQuestion() + '\n' : "";
    }

    /** 单币轮的问题：把它叫醒的每种事各问一句，同一种只问一次，按触发的先后 */
    String questions(List<WakeTrigger> triggers) {
        return triggers.stream().map(TriggerText::question).distinct().map(q -> q + '\n').collect(Collectors.joining());
    }

    /** 单币轮里问哪一句：盯盘命中（标了证伪线的问复核看法那一版）、波动警报、限价单成交、仓位没了（止损和强平） */
    private static String question(WakeTrigger t) {
        return switch (t) {
            case AlertTrigger _ -> TRIGGER.questionAlert();
            case WatchTrigger w -> Boolean.TRUE.equals(w.watch().getFalsifies())
                    ? TRIGGER.questionFalsified() : TRIGGER.questionWatch();
            case EventTrigger e -> TradeEvent.LIMIT_FILLED.equals(e.event().type())
                    ? TRIGGER.questionLimitFilled() : TRIGGER.questionStopped();
            case EquityDropTrigger _ -> throw new IllegalStateException("权益回落叫醒的是整盘轮，不走单币轮的问题");
        };
    }

    /**
     * 一轮进行中到来的触发，插进对话的那段：发生了什么、接着要它回答什么、这个币现在的样子
     *
     * @param coinState 这个币现在的持仓、挂单和盯盘条件；不归某一个币的触发没有，传 null
     */
    String interjection(WakeTrigger t, String coinState) {
        StringBuilder sb = new StringBuilder(TRIGGER.interjectHead()).append(line(t)).append('\n').append(followUp(t));
        if (coinState != null) {
            sb.append('\n').append(TRIGGER.interjectState(t.symbol(), coinState));
        }
        return sb.toString();
    }

    /** 插话里接着要它回答的那一句 */
    private static String followUp(WakeTrigger t) {
        return switch (t) {
            case AlertTrigger _ -> TRIGGER.interjectAlert();
            case WatchTrigger w -> Boolean.TRUE.equals(w.watch().getFalsifies())
                    ? TRIGGER.interjectFalsified() : TRIGGER.interjectWatch();
            case EquityDropTrigger _ -> TRIGGER.interjectEquityDrop();
            case EventTrigger e -> switch (e.event().type()) {
                case TradeEvent.CROSS_LIQUIDATION -> TRIGGER.interjectCrossLiquidation();
                case TradeEvent.LIMIT_FILLED -> TRIGGER.interjectLimitFilled();
                default -> TRIGGER.interjectStopped();
            };
        };
    }

    /** 整盘轮进行中例行到点了，插进对话的那段 */
    String routineDue(AiTrader trader, long boundary) {
        return TRIGGER.interjectRoutine(trader.getIntervalCode(), SGT.shortFormat(boundary));
    }

    /** 事件一句话：按类型选文案，币/方向/量/价填进去（全仓爆仓没有币和价，qty 是爆掉的仓位数） */
    private static String eventDetail(TradeEvent e) {
        String qty = Decimals.plain(e.quantity());
        String price = Decimals.plain(e.price());
        return switch (e.type()) {
            case TradeEvent.STOP_LOSS -> TRIGGER.eventStopLoss(e.symbol(), e.side(), qty, price);
            case TradeEvent.LIQUIDATION -> TRIGGER.eventLiquidation(e.symbol(), e.side(), qty, price);
            case TradeEvent.CROSS_LIQUIDATION -> TRIGGER.eventCrossLiquidation(qty);
            case TradeEvent.LIMIT_FILLED -> TRIGGER.eventLimitFilled(e.symbol(), e.side(), qty, price);
            default -> TRIGGER.eventOther(e.type(), e.symbol(), e.side(), qty, price);
        };
    }

    /**
     * "你上次唤醒…，距下一次例行唤醒还有约 N 分钟"：非例行开场白都带这一行；单币轮说的是"你上次看这个币…"。
     * 下次例行要看时段：下一边界落在时段外就是更晚的那个（时段末尾被叫醒，下次醒可能是第二天）。
     */
    private String lastWakeLine(AiTrader trader, long triggeredAt, Long lastWakeTime, String symbol) {
        long intervalMs = WakeIntervals.MS.get(trader.getIntervalCode());
        long next = WakeIntervals.align(triggeredAt, intervalMs) + intervalMs;
        WakeWindow window = WakeWindow.of(trader);
        if (window != null) {
            long inWindow = window.nextBoundaryFrom(next, intervalMs);
            if (inWindow > 0) {
                next = inWindow;
            }
        }
        long toNextMin = Math.max(1, (next - triggeredAt) / 60_000);
        if (lastWakeTime == null) {
            return symbol == null
                    ? TRIGGER.alertNoWake(toNextMin)
                    : TRIGGER.alertFirstSeen(symbol, toNextMin);
        }
        String lastWake = TRIGGER.alertWakeAt(SGT.shortFormat(lastWakeTime), Math.max(1, (triggeredAt - lastWakeTime) / 60_000));
        return symbol == null
                ? TRIGGER.alertLastWake(lastWake, toNextMin)
                : TRIGGER.alertLastSeen(symbol, lastWake, toNextMin);
    }
}
