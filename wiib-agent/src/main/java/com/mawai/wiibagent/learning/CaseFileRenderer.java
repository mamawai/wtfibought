package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibagent.trader.trade.TradeGuard;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.market.KlineBar;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.mawai.wiibagent.learning.CaseWords.CASE;
import static com.mawai.wiibagent.toolkit.Decimals.plain;
import static com.mawai.wiibagent.trader.TradeWords.TRADE;
import static com.mawai.wiibagent.trader.trade.PlanWords.PLAN;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 一笔已了结交易的事实表文本：交易行、入场安排、价格路径、出场之后、1h 收盘、计划（论点标签与论点、失效、开仓时写的行情判断、看法与目标依据、修订史；加过仓的另给加仓时的行情判断）、破例、入场上下文。
 * 数由 {@link CaseFileBuilder} 算好，这里只管写成行；行模板在 {@link CaseWords}。
 */
@Component
public class CaseFileRenderer {

    /** 一笔交易的 1h 收盘最多列几根 */
    static final int MAX_HOURLY = 24;
    /** 时刻按新加坡时间写，与入场上下文的 hourBj 同一时区 */
    private static final DateTimeFormatter HM_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(SGT.ZONE);

    /** 一笔的事实表，每行末尾带换行 */
    public String render(CaseFileBuilder.TradeCase c) {
        AiTraderPlan plan = c.plan();
        CaseFileBuilder.Path p = c.path();
        String none = CASE.none();
        StringBuilder sb = new StringBuilder(tradeLine(c.pos(), plan)).append('\n');
        sb.append(entriesLine(plan));
        sb.append(CASE.path(or(p.mfePrice(), none), p.mfeAt() == null ? none : HM_FMT.format(Instant.ofEpochMilli(p.mfeAt())),
                p.mfeR() == null ? none : signedR(p.mfeR()), or(p.maePrice(), none),
                p.maeR() == null ? none : signedR(p.maeR().negate()),
                p.minToHalfR() == null ? none : String.valueOf(p.minToHalfR()),
                p.minTo1R() == null ? none : String.valueOf(p.minTo1R()),
                p.firstBackAt() == null ? none : HM_FMT.format(Instant.ofEpochMilli(p.firstBackAt())))).append('\n');
        sb.append(afterLine(TradePairing.MANNER_STOP_LOSS.equals(TradePairing.closeMannerKey(c.pos())),
                p.after4h(), p.after24h())).append('\n');
        if (!p.hourly().isEmpty()) {
            List<KlineBar> hourly = p.hourly().size() > MAX_HOURLY
                    ? p.hourly().subList(p.hourly().size() - MAX_HOURLY, p.hourly().size()) : p.hourly();
            StringBuilder closes = new StringBuilder(hourly.size() < p.hourly().size() ? "… " : "");
            for (KlineBar b : hourly) {
                if (!closes.isEmpty() && closes.charAt(closes.length() - 1) != ' ') {
                    closes.append(' ');
                }
                closes.append(price(b.close()));
            }
            sb.append(CASE.hourly(closes.toString())).append('\n');
        }
        if (plan == null) {
            sb.append(CASE.noPlan()).append('\n');
        } else {
            // 计划上的行情判断会被加仓换掉：开仓时的取首批那一档的，加过仓的再给计划上现在这份
            String openState = TradeGuard.marketName(CaseFileBuilder.openMarketState(plan));
            String view = written(plan.getMarketView());
            sb.append(CASE.plan(plan.getPlayType() == null ? CASE.untyped() : plan.getPlayType(),
                    nullSafe(plan.getSignalsUsed()), nullSafe(plan.getInvalidationCondition()),
                    CaseFileBuilder.added(plan)
                            ? CASE.readAfterAdd(openState, TradeGuard.marketName(plan.getMarketState()), view)
                            : CASE.readAtEntry(openState, view),
                    TargetRung.of(plan).isEmpty() ? CASE.noTarget() : written(plan.getTargetBasis()),
                    revisions(plan.getRevisionsJson(), none))).append('\n').append(departures(plan));
        }
        if (c.entryCtx() != null) {
            sb.append(ctxLine(c.entryCtx(), c.pos())).append('\n');
        }
        return sb.toString();
    }

    /** 破例那一行：一次下单的几档写的是同一句，并成一句，写明是开仓还是加仓，一档都没成交的注明；没破过例的没有这一行 */
    private String departures(AiTraderPlan plan) {
        Map<String, List<PlanEntry>> batches = PlanEntry.read(plan).stream().filter(e -> e.departure() != null)
                .collect(Collectors.groupingBy(PlanEntry::departure, LinkedHashMap::new, Collectors.toList()));
        List<String> said = new ArrayList<>();
        batches.forEach((text, rungs) -> {
            PlanEntry first = rungs.getFirst();
            said.add(CASE.departure(SGT.shortFormat(first.getPlacedAt()), first.isAdd() ? CASE.departureAdd() : CASE.departureOpen(),
                    text, rungs.stream().anyMatch(e -> "FILLED".equals(e.getStatus())) ? "" : CASE.departureUnfilled()));
        });
        return said.isEmpty() ? "" : CASE.departures(String.join(" / ", said)) + "\n";
    }

    /** 计划上自己写下的一段话，老计划没写的写"没写" */
    private String written(String text) {
        return text == null ? TRADE.marketStateNone() : text;
    }

    /** 止盈档的写法；没设止盈写"无" */
    String targets(List<TargetRung> rungs) {
        return rungs.isEmpty() ? CASE.none() : TargetRung.text(rungs);
    }

    /** "到过原目标 1/2 档"；没设止盈写另一句 */
    String targetsAfter(List<TargetRung> targets, Integer reached) {
        return targets.isEmpty() ? CASE.noTarget()
                : CASE.targetsAfter(reached, targets.size());
    }

    /**
     * 出场之后那一行：止损带走的叫「止损之后」，别的叫「出场之后」；4 小时、24 小时两段各一句，那段 K 线不齐的写还不全。
     * 回到过入场价只在出场价落在入场价不利一侧时写，到过第一档止盈只在设了止盈时写
     *
     * @param stopped 止损带走的
     */
    String afterLine(boolean stopped, CaseFileBuilder.After h4, CaseFileBuilder.After h24) {
        String first = afterWindow(h4, 4);
        String second = afterWindow(h24, 24);
        return stopped ? CASE.afterStop(first, second) : CASE.afterExit(first, second);
    }

    /** 出场之后一段的那一句，4 小时和 24 小时各有句式 */
    private String afterWindow(CaseFileBuilder.After a, int hours) {
        if (a == null) {
            return CASE.afterGap(hours);
        }
        String marks = (a.backToEntry() == null ? "" : a.backToEntry() ? CASE.afterBack() : CASE.afterNotBack())
                + (a.firstTarget() == null ? "" : a.firstTarget() ? CASE.afterTarget() : CASE.afterNotTarget());
        String adverse = a.adversePct().toPlainString();
        String favourable = a.favourablePct().toPlainString();
        return hours == 4 ? CASE.after4h(adverse, favourable, marks) : CASE.after24h(adverse, favourable, marks);
    }

    /** 一笔的交易行：仓位编号 / 币 / 方向 / 开平时刻 / 持有 / 入场 止损 目标 出场 / 了结方式 / 净额 / 资金费 */
    private String tradeLine(FuturesPositionDTO pos, AiTraderPlan plan) {
        String none = CASE.none();
        return CASE.trade(pos.getId(), pos.getSymbol(), pos.getSide(), SGT.shortFormat(DbTime.msOf(pos.getCreatedAt())),
                SGT.shortFormat(DbTime.msOf(pos.getUpdatedAt())),
                humanize(DbTime.msOf(pos.getUpdatedAt()) - DbTime.msOf(pos.getCreatedAt())), price(pos.getEntryPrice()),
                plan == null ? none : price(CaseFileBuilder.originalStop(plan)), targets(TargetRung.of(plan)), price(pos.getClosedPrice()),
                TradePairing.closeManner(pos), signed(pos.getClosedPnl()),
                pos.getFundingFeeTotal() == null ? none : signed(pos.getFundingFeeTotal()));
    }

    private String entriesLine(AiTraderPlan plan) {
        List<PlanEntry> entries = PlanEntry.read(plan);
        if (entries.isEmpty() || entries.size() == 1 && "FILLED".equals(entries.getFirst().getStatus())) return "";
        List<String> rows = new ArrayList<>();
        BigDecimal planned = BigDecimal.ZERO, filled = BigDecimal.ZERO;
        for (PlanEntry entry : entries) {
            planned = planned.add(entry.getQuantity());
            String state = switch (entry.getStatus()) {
                case "FILLED" -> {
                    filled = filled.add(entry.getQuantity());
                    yield CASE.entryFilled(price(entry.getFilledPrice()), SGT.shortFormat(entry.getClosedAt()));
                }
                case "CANCELLED" -> CASE.entryCancelled(SGT.shortFormat(entry.getClosedAt()),
                        entry.getReason() == null ? PLAN.cancelledUnknown() : entry.getReason());
                case "UNKNOWN" -> CASE.entryUnknown();
                default -> CASE.entryPending();
            };
            rows.add(CASE.entryRow(entry.getLimitPrice() == null ? CASE.entryMarket() : price(entry.getLimitPrice()),
                    plain(entry.getQuantity()), entry.isAdd() ? CASE.entryAdd() : "", state));
        }
        return CASE.entries(String.join(" / ", rows), plain(planned), plain(filled)) + "\n";
    }

    /**
     * 入场上下文一行；限价单记了下单时刻的，带上挂了多久才成交。
     * 加仓会把上下文换成加仓那一单的，它的下单时刻晚于仓位开仓，这时不带
     */
    private String ctxLine(JsonNode ctx, FuturesPositionDTO pos) {
        String none = CASE.none();
        long pendingMs = DbTime.msOf(pos.getCreatedAt()) - ctx.path("placedAt").asLong();
        String pending = "LIMIT".equals(ctx.path("orderType").asString(null)) && ctx.has("placedAt") && pendingMs >= 0
                ? CASE.pending(humanize(pendingMs))
                : "";
        return CASE.ctx(text(ctx, "atr1h", none), text(ctx, "stopAtr", none), text(ctx, "stopPct", none),
                text(ctx, "eventMin", none), text(ctx, "eventTitle", ""), text(ctx, "hourBj", none), text(ctx, "funding", none),
                text(ctx, "orderType", none), text(ctx, "leverage", none), pending);
    }

    /** 修订史一行：类型 变化（理由），理由截 60 字 */
    private String revisions(String json, String none) {
        if (json == null || json.isBlank()) {
            return none;
        }
        ArrayNode arr = MAPPER.readValue(json, ArrayNode.class);
        List<String> parts = new ArrayList<>();
        for (JsonNode r : arr) {
            String reason = r.path("reason").asString("");
            parts.add(CASE.revision(r.path("type").asString(""), r.path("change").asString(""),
                    reason.length() > 60 ? reason.substring(0, 60) + "…" : reason));
        }
        return parts.isEmpty() ? none : String.join(CASE.revisionSep(), parts);
    }

    /** 时长写成几分钟、几小时、几天：不到 2 小时写分钟，不到 2 天写小时 */
    static String humanize(long ms) {
        long min = Math.max(0, ms / 60_000);
        if (min < 120) {
            return CASE.minutes(min);
        }
        long hours = min / 60;
        return hours < 48
                ? CASE.hours(hours)
                : CASE.days(hours / 24);
    }

    // ==================== 数字写法 ====================

    /** 价位：按 priceScale 四舍五入，末尾的 0 去掉 */
    static String price(BigDecimal v) {
        return v == null ? "?" : v.setScale(priceScale(v), RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /** 价位写几位小数：至少 2 位，凑够 6 位有效数字（BTC 2 位、ZEC 3 位、DOGE 6 位） */
    static int priceScale(BigDecimal v) {
        return Math.max(2, 6 - (v.precision() - v.scale()));
    }

    static String signed(BigDecimal v) {
        if (v == null) {
            return "?";
        }
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }

    static String nullSafe(String s) {
        return s == null ? "—" : s;
    }

    private static String signedR(BigDecimal r) {
        return signed(r) + "R";
    }

    private static String or(BigDecimal v, String none) {
        return v == null ? none : price(v);
    }

    /** 数字按原样十进制给（0.0001 不写成 1.0E-4） */
    private static String text(JsonNode ctx, String field, String none) {
        JsonNode v = ctx.get(field);
        if (v == null || v.isNull()) {
            return none;
        }
        return v.isNumber() ? v.decimalValue().stripTrailingZeros().toPlainString() : v.asString();
    }
}
