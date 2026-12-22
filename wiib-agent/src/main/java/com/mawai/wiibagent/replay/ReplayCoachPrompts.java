package com.mawai.wiibagent.replay;

import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;

import static com.mawai.wiibagent.replay.CoachWords.COACH;

/**
 * 复盘 AI 教练的提示词与入参校验：不碰模型不碰网络，单测直接钉。
 * <p>
 * 文本全在 {@link CoachWords}，骨架（表格拼接、数字格式化）留在这里。
 * <p>
 * 两个硬约束：
 * <ul>
 *   <li><b>只依据给定数据</b>：盲测局的时间是相对标签，系统提示明确禁止猜日期/引用真实历史事件——
 *       模型认得历史行情，一旦联想到具体日期就等于把答案告诉了正在盲测的用户；</li>
 *   <li><b>中性、不下单</b>：提示只讲结构/关键位/量能/风险点和"什么走势会确认或否定"，不给买卖指令；
 *       评估只对着成交与走势评行为，用户不用先写看法（一点就评）。</li>
 * </ul>
 */
@Component
public class ReplayCoachPrompts {

    /** 一次最多送多少根 K 线：HINT 一屏上下文够用，REVIEW 前端会把整局聚合到这个数以内 */
    public static final int MAX_BARS = 400;
    public static final int MAX_TRADES = 300;

    /** 入参校验：返回错误文案（会直接抛成 BizException 上屏），合法返回 null */
    public String validate(ReplayCoachRequest r) {
        if (r == null) {
            return COACH.errorEmpty();
        }
        if (!ReplayCoachRequest.MODE_REVIEW.equals(r.mode()) && !ReplayCoachRequest.MODE_HINT.equals(r.mode())) {
            return COACH.errorMode();
        }
        if (r.symbol() == null || r.symbol().isBlank() || r.symbol().length() > 20) {
            return COACH.errorSymbol();
        }
        if (r.intervalMin() == null || r.intervalMin() <= 0) {
            return COACH.errorInterval();
        }
        if (r.bars() == null || r.bars().isEmpty()) {
            return COACH.errorBarsEmpty();
        }
        if (r.bars().size() > MAX_BARS) {
            return COACH.errorBarsTooMany(MAX_BARS);
        }
        if (r.positions() != null && r.positions().size() > 2) {
            return COACH.errorPositions();
        }
        if (r.trades() != null && r.trades().size() > MAX_TRADES) {
            return COACH.errorTradesTooMany(MAX_TRADES);
        }
        return null;
    }

    public String system(ReplayCoachRequest r) {
        return ReplayCoachRequest.MODE_REVIEW.equals(r.mode()) ? COACH.reviewSystem() : COACH.hintSystem();
    }

    /** 用户消息：紧凑的表格文本，token 省着用（几百根 K 线一行一根） */
    public String user(ReplayCoachRequest r) {
        StringBuilder sb = new StringBuilder(64 + r.bars().size() * 48);
        sb.append(COACH.header(r.symbol(), r.intervalMin(),
                Boolean.TRUE.equals(r.blind()) ? COACH.blind() : COACH.realTime())).append('\n');
        if (r.startAt() != null && !r.startAt().isBlank()) {
            sb.append(COACH.startAt(r.startAt())).append('\n');
        }
        sb.append(COACH.barsHeader(r.bars().size())).append('\n');
        for (ReplayCoachRequest.Bar b : r.bars()) {
            sb.append(b.t()).append(' ').append(num(b.o())).append(' ').append(num(b.h())).append(' ')
                    .append(num(b.l())).append(' ').append(num(b.c())).append(' ').append(num(b.v())).append('\n');
        }
        List<ReplayCoachRequest.Position> positions = r.positions() == null ? List.of() : r.positions();
        if (ReplayCoachRequest.MODE_HINT.equals(r.mode())) {
            if (r.equity() != null) {
                sb.append(COACH.equity(num(Math.round(r.equity() * 100) / 100.0))).append('\n');
            }
            sb.append(COACH.positionsHeader());
            if (positions.isEmpty()) {
                sb.append(COACH.none());
            }
            for (ReplayCoachRequest.Position p : positions) {
                sb.append(COACH.position(side(p.side()), num(p.qty()), num(p.entryPrice()), lev(p.leverage()),
                        signed(p.unrealizedPnl())));
            }
            sb.append('\n');
            return outputLanguage(sb);
        }

        List<ReplayCoachRequest.Trade> trades = r.trades() == null ? List.of() : r.trades();
        sb.append(COACH.tradesHeader(trades.size())).append('\n');
        if (trades.isEmpty()) {
            sb.append(COACH.noTrades()).append('\n');
        }
        int i = 1;
        for (ReplayCoachRequest.Trade t : trades) {
            sb.append(COACH.trade(i++, side(t.side()), lev(t.leverage()), t.openAt(), num(t.entryPrice()),
                    reason(t.reason(), t.partial()), t.closeAt(), num(t.exitPrice()), num(t.qty()),
                    signed(t.pnl()))).append('\n');
        }
        ReplayCoachRequest.Stats s = r.stats();
        if (s != null) {
            sb.append(COACH.stats(num(s.initialBalance()), num(s.finalEquity()), signed(s.netProfit()), pct(s.returnPct()),
                    s.totalTrades(), s.wins(), s.losses(), pct(s.maxDrawdownPct()), num(s.totalFees()))).append('\n');
        }
        return outputLanguage(sb);
    }

    /** 输出语言硬收尾：用户消息最末一行。系统提示词里说过一次，这是第二次 */
    private String outputLanguage(StringBuilder sb) {
        return sb.append(COACH.outputLanguage()).append('\n').toString();
    }

    /** 去掉浮点尾巴：前端已按币种精度取整，这里只负责别把 3450.0 打成 3450.0000000001 */
    static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "-";
        }
        return BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    private static String signed(double v) {
        return (v >= 0 ? "+" : "") + num(Math.round(v * 100) / 100.0);
    }

    private static String pct(double ratio) {
        return (ratio >= 0 ? "+" : "") + num(Math.round(ratio * 10000) / 100.0) + "%";
    }

    /** 有效杠杆：整数照常，加仓换档产生的小数留一位 */
    private static String lev(double leverage) {
        return num(Math.round(leverage * 10) / 10.0) + "x";
    }

    private String side(String side) {
        return "SHORT".equals(side) ? COACH.sideShort() : COACH.sideLong();
    }

    private String reason(String reason, boolean partial) {
        if ("LIQUIDATION".equals(reason)) {
            return COACH.reasonLiquidation();
        }
        if ("END".equals(reason)) {
            return COACH.reasonEnd();
        }
        return partial ? COACH.reasonPartial() : COACH.reasonClose();
    }
}
