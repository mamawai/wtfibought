package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 一笔已了结交易的事实表文本：交易行、入场安排、价格路径、出场之后、1h 收盘、计划（论点标签与论点、失效、开仓时写的行情判断与目标依据、修订史）、入场上下文。
 * 数由 {@link CaseFileBuilder} 算好，这里只管写成行；行模板在 {@link PromptCatalog} 的 {@code reviewer.label.case*}。
 */
@Component
@RequiredArgsConstructor
public class CaseFileRenderer {

    /** 一笔交易的 1h 收盘最多列几根 */
    static final int MAX_HOURLY = 24;
    /** 时刻按新加坡时间写，与入场上下文的 hourBj 同一时区 */
    private static final DateTimeFormatter HM_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(SGT.ZONE);

    private final PromptCatalog prompts;

    /** 事实表的读法：目标、入场安排、路径行、出场之后那一行各是什么意思 */
    public String guide(AgentLang lang) {
        return prompts.get(lang, "reviewer.label.caseGuide");
    }

    /** 一笔的事实表，每行末尾带换行 */
    public String render(CaseFileBuilder.TradeCase c, AgentLang lang) {
        AiTraderPlan plan = c.plan();
        CaseFileBuilder.Path p = c.path();
        String none = prompts.get(lang, "reviewer.label.none");
        StringBuilder sb = new StringBuilder(tradeLine(c.pos(), plan, lang)).append('\n');
        sb.append(entriesLine(plan, lang));
        sb.append(prompts.get(lang, "reviewer.label.casePath", Map.of(
                "mfe", or(p.mfePrice(), none),
                "mfeAt", p.mfeAt() == null ? none : HM_FMT.format(Instant.ofEpochMilli(p.mfeAt())),
                "mfeR", p.mfeR() == null ? none : signedR(p.mfeR()),
                "mae", or(p.maePrice(), none),
                "maeR", p.maeR() == null ? none : signedR(p.maeR().negate()),
                "tHalf", p.minToHalfR() == null ? none : String.valueOf(p.minToHalfR()),
                "t1", p.minTo1R() == null ? none : String.valueOf(p.minTo1R()),
                "firstBack", p.firstBackAt() == null ? none : HM_FMT.format(Instant.ofEpochMilli(p.firstBackAt()))))).append('\n');
        sb.append(afterLine(TradePairing.MANNER_STOP_LOSS.equals(TradePairing.closeMannerKey(c.pos())),
                p.after4h(), p.after24h(), lang)).append('\n');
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
            sb.append(prompts.get(lang, "reviewer.label.caseHourly", Map.of("closes", closes.toString()))).append('\n');
        }
        if (plan == null) {
            sb.append(prompts.get(lang, "reviewer.label.caseNoPlan")).append('\n');
        } else {
            sb.append(prompts.get(lang, "reviewer.label.casePlan", Map.of(
                    "play", plan.getPlayType() == null ? prompts.get(lang, "reviewer.label.caseGeneral") : plan.getPlayType(),
                    "signals", nullSafe(plan.getSignalsUsed()),
                    "invalidation", nullSafe(plan.getInvalidationCondition()),
                    "state", marketState(plan.getMarketState(), lang),
                    "view", written(plan.getMarketView(), lang),
                    "basis", TargetRung.of(plan).isEmpty() ? prompts.get(lang, "reviewer.label.caseNoTarget")
                            : written(plan.getTargetBasis(), lang),
                    "revisions", revisions(plan.getRevisionsJson(), lang, none)))).append('\n');
        }
        if (c.entryCtx() != null) {
            sb.append(ctxLine(c.entryCtx(), c.pos(), lang)).append('\n');
        }
        return sb.toString();
    }

    /** 开仓时行情判断在词表 trader.label.marketState 下的键：trending / ranging / unsure，老计划没写是 none */
    public static String marketKey(String state) {
        return state == null ? "none" : state.toLowerCase(Locale.ROOT);
    }

    /** 开仓时行情判断的叫法（单边、震荡、说不准），老计划没写的写"没写" */
    String marketState(String state, AgentLang lang) {
        return prompts.get(lang, "trader.label.marketState." + marketKey(state));
    }

    /** 开仓时写下的一段话，老计划没写的写"没写" */
    private String written(String text, AgentLang lang) {
        return text == null ? prompts.get(lang, "trader.label.marketState.none") : text;
    }

    /** 止盈档的写法；没设止盈写"无" */
    String targets(List<TargetRung> rungs, AgentLang lang) {
        return rungs.isEmpty() ? prompts.get(lang, "reviewer.label.none") : TargetRung.text(rungs);
    }

    /** "到过原目标 1/2 档"；没设止盈写另一句 */
    String targetsAfter(List<TargetRung> targets, Integer reached, AgentLang lang) {
        return targets.isEmpty() ? prompts.get(lang, "reviewer.label.caseNoTarget")
                : prompts.get(lang, "reviewer.label.caseTargetsAfter", Map.of("hit", reached, "total", targets.size()));
    }

    /**
     * 出场之后那一行：止损带走的叫「止损之后」，别的叫「出场之后」；4 小时、24 小时两段各一句，那段 K 线不齐的写还不全。
     * 回到过入场价只在出场价落在入场价不利一侧时写，到过第一档止盈只在设了止盈时写
     *
     * @param stopped 止损带走的
     */
    String afterLine(boolean stopped, CaseFileBuilder.After h4, CaseFileBuilder.After h24, AgentLang lang) {
        return prompts.get(lang, stopped ? "reviewer.label.caseAfter.stop" : "reviewer.label.caseAfter.exit", Map.of(
                "h4", afterWindow(h4, "h4", 4, lang), "h24", afterWindow(h24, "h24", 24, lang)));
    }

    /** 出场之后一段的那一句；key 是这一段的句式 */
    private String afterWindow(CaseFileBuilder.After a, String key, int hours, AgentLang lang) {
        if (a == null) {
            return prompts.get(lang, "reviewer.label.caseAfter.gap", Map.of("hours", hours));
        }
        String marks = (a.backToEntry() == null ? ""
                : prompts.get(lang, a.backToEntry() ? "reviewer.label.caseAfter.back" : "reviewer.label.caseAfter.notBack"))
                + (a.firstTarget() == null ? ""
                : prompts.get(lang, a.firstTarget() ? "reviewer.label.caseAfter.target" : "reviewer.label.caseAfter.notTarget"));
        return prompts.get(lang, "reviewer.label.caseAfter." + key, Map.of(
                "adverse", a.adversePct().toPlainString(), "favourable", a.favourablePct().toPlainString(), "marks", marks));
    }

    /** 一笔的交易行：仓位编号 / 币 / 方向 / 开平时刻 / 持有 / 入场 止损 目标 出场 / 了结方式 / 净额 / 资金费 */
    private String tradeLine(FuturesPositionDTO pos, AiTraderPlan plan, AgentLang lang) {
        String none = prompts.get(lang, "reviewer.label.none");
        return prompts.get(lang, "reviewer.label.caseTrade", Map.ofEntries(
                Map.entry("id", pos.getId()),
                Map.entry("symbol", pos.getSymbol()),
                Map.entry("side", pos.getSide()),
                Map.entry("opened", SGT.shortFormat(TradePairing.msOf(pos.getCreatedAt()))),
                Map.entry("closed", SGT.shortFormat(TradePairing.msOf(pos.getUpdatedAt()))),
                Map.entry("held", humanize(prompts, TradePairing.msOf(pos.getUpdatedAt()) - TradePairing.msOf(pos.getCreatedAt()), lang)),
                Map.entry("entry", price(pos.getEntryPrice())),
                Map.entry("stop", plan == null ? none : price(plan.getStopLossPrice())),
                Map.entry("target", targets(TargetRung.of(plan), lang)),
                Map.entry("exit", price(pos.getClosedPrice())),
                Map.entry("manner", TradePairing.closeManner(prompts, pos, lang)),
                Map.entry("pnl", signed(pos.getClosedPnl())),
                Map.entry("funding", pos.getFundingFeeTotal() == null ? none : signed(pos.getFundingFeeTotal()))));
    }

    private String entriesLine(AiTraderPlan plan, AgentLang lang) {
        List<PlanEntry> entries = PlanEntry.read(plan);
        if (entries.isEmpty() || entries.size() == 1 && "FILLED".equals(entries.getFirst().getStatus())) return "";
        List<String> rows = new ArrayList<>();
        BigDecimal planned = BigDecimal.ZERO, filled = BigDecimal.ZERO;
        for (PlanEntry entry : entries) {
            planned = planned.add(entry.getQuantity());
            String state = switch (entry.getStatus()) {
                case "FILLED" -> {
                    filled = filled.add(entry.getQuantity());
                    yield prompts.get(lang, "reviewer.label.entryFilled", Map.of("price", price(entry.getFilledPrice()),
                            "time", SGT.shortFormat(entry.getClosedAt())));
                }
                case "CANCELLED" -> prompts.get(lang, "reviewer.label.entryCancelled",
                        Map.of("time", SGT.shortFormat(entry.getClosedAt()), "reason",
                                entry.getReason() == null ? prompts.get(lang, "trader.cancelReason.unknown") : entry.getReason()));
                case "UNKNOWN" -> prompts.get(lang, "reviewer.label.entryUnknown");
                default -> prompts.get(lang, "reviewer.label.entryPending");
            };
            rows.add(prompts.get(lang, "reviewer.label.entryRow", Map.of(
                    "price", entry.getLimitPrice() == null ? prompts.get(lang, "reviewer.label.entryMarket") : price(entry.getLimitPrice()),
                    "qty", plain(entry.getQuantity()), "add", entry.isAdd() ? prompts.get(lang, "reviewer.label.entryAdd") : "", "state", state)));
        }
        return prompts.get(lang, "reviewer.label.caseEntries", Map.of("entries", String.join(" / ", rows),
                "planned", plain(planned), "filled", plain(filled))) + "\n";
    }

    /**
     * 入场上下文一行；限价单记了下单时刻的，带上挂了多久才成交。
     * 加仓会把上下文换成加仓那一单的，它的下单时刻晚于仓位开仓，这时不带
     */
    private String ctxLine(JsonNode ctx, FuturesPositionDTO pos, AgentLang lang) {
        String none = prompts.get(lang, "reviewer.label.none");
        long pendingMs = TradePairing.msOf(pos.getCreatedAt()) - ctx.path("placedAt").asLong();
        String pending = "LIMIT".equals(ctx.path("orderType").asString(null)) && ctx.has("placedAt") && pendingMs >= 0
                ? prompts.get(lang, "reviewer.label.casePending", Map.of("held", humanize(prompts, pendingMs, lang)))
                : "";
        return prompts.get(lang, "reviewer.label.caseCtx", Map.ofEntries(
                Map.entry("pending", pending),
                Map.entry("atr", text(ctx, "atr1h", none)),
                Map.entry("stopAtr", text(ctx, "stopAtr", none)),
                Map.entry("stopPct", text(ctx, "stopPct", none)),
                Map.entry("eventMin", text(ctx, "eventMin", none)),
                Map.entry("eventTitle", text(ctx, "eventTitle", "")),
                Map.entry("hour", text(ctx, "hourBj", none)),
                Map.entry("funding", text(ctx, "funding", none)),
                Map.entry("orderType", text(ctx, "orderType", none)),
                Map.entry("leverage", text(ctx, "leverage", none))));
    }

    /** 修订史一行：类型 变化（理由），理由截 60 字 */
    private String revisions(String json, AgentLang lang, String none) {
        if (json == null || json.isBlank()) {
            return none;
        }
        ArrayNode arr = MAPPER.readValue(json, ArrayNode.class);
        List<String> parts = new ArrayList<>();
        for (JsonNode r : arr) {
            String reason = r.path("reason").asString("");
            parts.add(prompts.get(lang, "reviewer.label.caseRevision", Map.of(
                    "type", r.path("type").asString(""),
                    "change", r.path("change").asString(""),
                    "reason", reason.length() > 60 ? reason.substring(0, 60) + "…" : reason)));
        }
        return parts.isEmpty() ? none : String.join("；", parts);
    }

    /** 时长写成几分钟、几小时、几天：不到 2 小时写分钟，不到 2 天写小时 */
    static String humanize(PromptCatalog prompts, long ms, AgentLang lang) {
        long min = Math.max(0, ms / 60_000);
        if (min < 120) {
            return prompts.get(lang, "reviewer.label.duration.minutes", Map.of("n", min));
        }
        long hours = min / 60;
        return hours < 48
                ? prompts.get(lang, "reviewer.label.duration.hours", Map.of("n", hours))
                : prompts.get(lang, "reviewer.label.duration.days", Map.of("n", hours / 24));
    }

    // ==================== 数字写法 ====================

    static String plain(BigDecimal v) {
        return v == null ? "?" : v.stripTrailingZeros().toPlainString();
    }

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
