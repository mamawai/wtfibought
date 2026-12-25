package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 查历史用的两个工具：某一轮用过的工具和开场白（round_detail）、本局已了结的单子（trade_history）。
 * 只读，查的都是这个交易员当前这一局的。整理记忆挂 round_detail，交易员唤醒挂 trade_history
 */
@Component
@RequiredArgsConstructor
public class DebriefToolkit {

    /** 轮次详情的总览里，每条工具回执带多少字；要全文按第几次模型调用再查 */
    static final int OVERVIEW_RESULT_CHARS = 300;
    /** 已了结单子的清单最多列几笔 */
    static final int LIST_LIMIT = 50;
    /** 能查过程的行：五种唤醒，加预案执行 */
    private static final List<String> ROUND_KINDS = Stream.concat(
            AiTraderDecision.WAKE_KINDS.stream(), Stream.of(AiTraderDecision.KIND_PRESET)).toList();

    private final AiTraderDecisionMapper decisionMapper;
    private final TraderPlanStore planStore;
    private final SimTradeClient simTradeClient;
    private final CaseFileBuilder caseFiles;
    private final CaseFileRenderer caseRenderer;

    /** 建循环时取一份绑着交易员的轮次详情挂上去，整理记忆用 */
    public RoundDetailTool roundDetailFor(AiTrader trader) {
        return new RoundDetailTool(this, trader);
    }

    /** 建循环时取一份绑着交易员的历史单子挂上去，交易员唤醒用 */
    public TradeHistoryTool tradeHistoryFor(AiTrader trader) {
        return new TradeHistoryTool(this, trader);
    }

    /** 交易员在建循环时定下，不做成工具参数 */
    @RequiredArgsConstructor
    public static class RoundDetailTool {

        private final DebriefToolkit toolkit;
        private final AiTrader trader;

        @Tool(name = "round_detail")
        @Text(zh = """
                查这个交易员某一轮当时用过的工具和看到的开场白，decisionId 是那一轮的决策编号（素材里「决策 #」后面的数字）。总览里不带那一轮写的字，要看给 call。
                回包都带：这一轮的唤醒时刻、类型、状态；只处理一个币的轮带 onlySymbol；记了耗时的轮带实际跑的时段 ranFrom、ranTo。
                什么都不带：这一轮每次模型调用写了多少字（textChars）、调了哪些工具、入参、回执（回执只带开头 300 字）。整块结论在最后一次写了字的调用里。
                给 call（总览里的调用序号）：那一次调用写的字（含别的币的结论段）和它的工具回执全文（存下来的最多 2000 字）。
                给 opening=true：这一轮醒来时看到的整篇开场白（账户、持仓、计划、承诺、上一轮结论、财经日历），和后面每一段开头给它的那段话。
                行情快照、盘口、资金流这类"当时是多少"，只有那一轮自己调过工具才看得到。没存过程的轮（旧记录、预案执行）只有正文和动作。""",
              en = """
                Look up the tools one of this trader's rounds used and the opening message it saw; decisionId is that round's decision id (the number after "decision #" in the material). The overview does not carry what the round wrote; give call to see it.
                Every reply carries the round's wake-up time, kind and status; a round that handled only one symbol carries onlySymbol; a round with a recorded duration carries when it actually ran, ranFrom and ranTo.
                With nothing else: for each model call of the round, how many characters it wrote (textChars), the tools it called, their arguments and results (results carry the first 300 characters only). The whole conclusion block is in the last call that wrote text.
                With call (the call number from the overview): what that call wrote (other symbols' conclusion segments included) and its tool results in full (as stored, at most 2000 characters each).
                With opening=true: the whole opening message the round woke up to (account, positions, plans, commitments, previous conclusion, economic calendar), and the message that started each later part.
                Point-in-time readings such as market snapshots, order book or fund flows are visible only if that round called the tool itself.
                Rounds with no stored trace - old records, standing-order executions (kind PRESET) - only have the text and the actions.""")
        public String roundDetail(
                @ToolParam(description = "Decision id of the round: the number after \"decision #\" in the material")
                long decisionId,
                @ToolParam(required = false, description = "Model-call number inside that round (the `call` field of the overview); give it to get that call's text and its tool results in full instead of the overview")
                Integer call,
                @ToolParam(required = false, description = "true to get the round's whole opening message, and the message that started each later part, instead of the overview")
                Boolean opening) {
            return toolkit.roundDetail(trader, decisionId, call, opening);
        }
    }

    /** 交易员在建循环时定下，不做成工具参数 */
    @RequiredArgsConstructor
    public static class TradeHistoryTool {

        private final DebriefToolkit toolkit;
        private final AiTrader trader;

        @Tool(name = "trade_history")
        @Text(zh = """
                本局已了结的单子。不给 positionId：清单，新的在前，最多 50 笔，每笔有仓位编号、币、方向、
                开仓时（首批下单时）写的单子类型（playType）和行情判断（marketState），加过仓的另带最近一次加仓时写的这两项
                （lastAddPlayType、lastAddMarketState）、开平时刻（新加坡时间）、
                了结方式（closeManner：stopLoss/takeProfit/manual/liquidated，判不出的是 UNKNOWN）、净盈亏，以及持仓期间的路径：
                maxFavorableR 最大浮盈几 R、maxAdverseR 最大逆向几 R（R＝最终均价到首批下单时所带止损的距离，加仓时换的不算），
                targets 首批下单时设了几档止盈（加仓时改的不算），targetsHit 按最大浮盈价到过其中几档。
                不适用或算不出的那一项不出现：没配上计划的单子，单子类型、行情判断和路径这几项都没有；没写行情判断的老单子没有 marketState；
                一直没到过入场价有利一侧的没有 maxFavorableR；首批没设止盈的 targets 是 0，没有 targetsHit。
                给 positionId：那一笔的事实表（factSheet：交易行、入场安排、价格路径、出场之后（止损带走的叫止损之后）、1h 收盘、计划、破例（破过的才有）和入场上下文，各占一行；
                行情看法全文在计划那一行，没加过仓的是开仓时写的，加过仓的是最近一次加仓时写的）。""",
              en = """
                The closed trades of this game. Without positionId: the list, newest first, at most 50, each with position id, symbol,
                side, the thesis tag (playType) and market state (marketState) written at entry (with the first batch), for a trade
                that was added to also the two as written at the latest add (lastAddPlayType, lastAddMarketState), open and close times
                (Singapore time), close manner (closeManner: stopLoss/takeProfit/manual/liquidated, UNKNOWN when it cannot be told),
                net P&L, and the path while it was held: maxFavorableR = the largest open profit in R, maxAdverseR = the largest
                move against the position in R (R = distance from the final average entry to the stop the first batch was
                placed with; a stop changed by a later add does not count),
                targets = how many take-profit rungs the first batch set (rungs changed by a later add do not count),
                targetsHit = how many of them the best price reached.
                A field that does not apply or cannot be worked out is absent. A trade with no plan paired has no thesis tag, market
                state or path fields; an older trade that never wrote a market state has no marketState; a trade never on the
                favourable side of its entry has no maxFavorableR; when the first batch set no take-profit, targets is 0 and there
                is no targetsHit.
                With positionId: that trade's fact sheet (factSheet: trade, entry arrangement, price path, after the exit (after the stop, for a trade taken by its stop), 1h closes, plan, off plan (only
                when you went off plan) and entry context, one row each; the full market view is in the plan row, written at entry
                for a trade never added to and at the latest add for one that was).""")
        public String tradeHistory(
                @ToolParam(required = false, description = "Position id of a closed trade; give it to get that trade's fact sheet instead of the list")
                Long positionId) {
            return toolkit.tradeHistory(trader, positionId);
        }
    }

    /**
     * 一轮当时用过的工具和看到的开场白。各段写的字在开场素材里给全了，总览里不重复。
     * 什么都不带：每次模型调用写了多少字、调了哪些工具（回执只带开头一段）；
     * 给 call：那一次调用写的字和工具回执全文（库里存的预览，最多 2000 字）；
     * opening 为真：整篇开场白，和后面每一段的段开场白。
     * 没存过程轨迹的行（旧行、预案行）只有正文和动作
     */
    String roundDetail(AiTrader t, long decisionId, Integer call, Boolean opening) {
        AiTraderDecision d = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getTraderId, AiTraderDecision::getRoundNo,
                        AiTraderDecision::getWakeTime, AiTraderDecision::getCreatedAt, AiTraderDecision::getLatencyMs,
                        AiTraderDecision::getKind, AiTraderDecision::getSymbol, AiTraderDecision::getStatus,
                        AiTraderDecision::getError, AiTraderDecision::getReasoning, AiTraderDecision::getActionsJson,
                        AiTraderDecision::getTraceJson)
                .eq(AiTraderDecision::getId, decisionId));
        if (d == null || !Objects.equals(d.getTraderId(), t.getId()) || !Objects.equals(d.getRoundNo(), t.getRoundNo())
                || !ROUND_KINDS.contains(d.getKind())) {
            return unavailable("no round with decision id " + decisionId);
        }
        ObjectNode out = MAPPER.createObjectNode()
                .put("decisionId", d.getId())
                .put("time", SGT.format(d.getWakeTime()))
                .put("kind", d.getKind())
                .put("status", d.getStatus());
        if (d.getSymbol() != null) {
            out.put("onlySymbol", d.getSymbol());
        }
        if (d.getLatencyMs() != null) {
            // 一轮实际跑的时段：落库时刻减去跑了多久，到落库时刻
            long end = DbTime.msOf(d.getCreatedAt());
            out.put("ranFrom", SGT.format(end - d.getLatencyMs())).put("ranTo", SGT.format(end));
        }
        if (d.getError() != null) {
            out.put("error", d.getError());
        }
        if (d.getTraceJson() == null) {
            out.put("reasoning", d.getReasoning());
            if (d.getActionsJson() != null) {
                ArrayNode actions = out.putArray("actions");
                for (JsonNode a : MAPPER.readTree(d.getActionsJson())) {
                    ObjectNode row = actions.addObject().put("tool", a.path("tool").asString(null));
                    row.set("args", a.get("args"));
                    row.put("status", TradeActions.status(a));
                }
            }
            return MAPPER.writeValueAsString(out);
        }
        JsonNode trace = MAPPER.readTree(d.getTraceJson());
        if (call != null) {
            for (JsonNode c : trace.path("calls")) {
                if (c.path("n").asInt() == call) {
                    out.put("call", call).put("text", c.path("text").asString(""));
                    out.set("tools", tools(c, Integer.MAX_VALUE));
                    return MAPPER.writeValueAsString(out);
                }
            }
            return unavailable("round " + decisionId + " has no model call " + call);
        }
        if (Boolean.TRUE.equals(opening)) {
            out.put("opening", trace.path("prompt").path("instruction").asString(null));
            // call 是这一段从第几次模型调用开始
            ArrayNode stages = out.putArray("stageOpenings");
            for (JsonNode stage : trace.path("stages")) {
                stages.addObject().put("call", stage.path("call").asInt())
                        .put("text", stage.path("instruction").asString(null));
            }
            return MAPPER.writeValueAsString(out);
        }
        // 每次调用都列，带上这次写了多少字：要看字用 call 点名
        ArrayNode calls = out.putArray("calls");
        for (JsonNode c : trace.path("calls")) {
            calls.addObject().put("call", c.path("n").asInt())
                    .put("textChars", c.path("text").asString("").length())
                    .set("tools", tools(c, OVERVIEW_RESULT_CHARS));
        }
        return MAPPER.writeValueAsString(out);
    }

    /** 一次模型调用里调的工具：名字、入参，和按调用 id 对上的回执（状态、正文最多 max 字） */
    private static ArrayNode tools(JsonNode call, int max) {
        ArrayNode out = MAPPER.createArrayNode();
        for (JsonNode tc : call.path("toolCalls")) {
            ObjectNode row = out.addObject().put("name", tc.path("name").asString(null));
            row.set("args", tc.get("args"));
            for (JsonNode r : call.path("results")) {
                if (r.path("id").asString("").equals(tc.path("id").asString(null))) {
                    String text = r.path("preview").asString("");
                    row.put("status", r.path("status").asString(null));
                    row.put("result", text.length() > max ? text.substring(0, max) + "…" : text);
                }
            }
        }
        return out;
    }

    /**
     * 不给仓位编号：本局已了结的单子，新的在前，最多 {@value #LIST_LIMIT} 笔，委托人标了不算数的不列；
     * 每笔带开仓时（首批下单时）写的单子类型和行情判断，加过仓的另带最近一次加仓时写的，
     * 和持仓期间的路径事实（{@link CaseFileBuilder#held}，平仓后不变，有缓存），不适用的那一项回包里不出现。
     * 给仓位编号：那一笔的事实表（行情看法全文在里面）
     */
    String tradeHistory(AiTrader t, Long positionId) {
        List<FuturesPositionDTO> closed = simTradeClient.getClosedPositions(t.getSimUserId(), PlayStatsAssembler.FETCH_LIMIT);
        Map<FuturesPositionDTO, AiTraderPlan> planByPos = TradePairing.pairAll(closed,
                planStore.listAll(t.getId(), t.getRoundNo()));
        List<FuturesPositionDTO> visible = closed.stream()
                .filter(p -> planByPos.get(p) == null || !Boolean.TRUE.equals(planByPos.get(p).getStale())).toList();
        if (positionId == null) {
            ArrayNode arr = MAPPER.createArrayNode();
            List<FuturesPositionDTO> listed = visible.stream().limit(LIST_LIMIT).toList();
            // 配上计划的才有持仓期间的路径事实，没配上的那几项是 null
            Map<Long, CaseFileBuilder.Held> heldByPos = caseFiles.held(
                    listed.stream().filter(planByPos::containsKey).toList(), planByPos);
            for (FuturesPositionDTO p : listed) {
                AiTraderPlan plan = planByPos.get(p);
                CaseFileBuilder.Held held = heldByPos.get(p.getId());
                // 计划上的单子类型和行情判断会被加仓换掉：开仓时的取首批那一档的，加过仓的另给计划上现在这份
                boolean added = plan != null && CaseFileBuilder.added(plan);
                arr.addObject()
                        .put("positionId", p.getId())
                        .put("symbol", p.getSymbol())
                        .put("side", p.getSide())
                        .put("playType", plan == null ? null : CaseFileBuilder.openPlayType(plan))
                        .put("marketState", plan == null ? null : CaseFileBuilder.openMarketState(plan))
                        .put("lastAddPlayType", added ? plan.getPlayType() : null)
                        .put("lastAddMarketState", added ? plan.getMarketState() : null)
                        .put("opened", SGT.format(DbTime.msOf(p.getCreatedAt())))
                        .put("closed", SGT.format(DbTime.msOf(p.getUpdatedAt())))
                        .put("closeManner", TradePairing.closeMannerKey(p))
                        .put("net", p.getClosedPnl())
                        .put("maxFavorableR", held == null ? null : held.maxFavorableR())
                        .put("maxAdverseR", held == null ? null : held.maxAdverseR())
                        .put("targetsHit", held == null ? null : held.targetsHit())
                        .put("targets", held == null ? null : held.targets());
            }
            return MAPPER.writeValueAsString(arr);
        }
        FuturesPositionDTO pos = visible.stream().filter(p -> positionId.equals(p.getId())).findFirst().orElse(null);
        if (pos == null) {
            return unavailable("no closed trade with position id " + positionId);
        }
        ObjectNode out = MAPPER.createObjectNode().put("positionId", positionId)
                .put("factSheet", caseRenderer.render(caseFiles.build(pos, planByPos.get(pos))));
        return MAPPER.writeValueAsString(out);
    }

    /** 和数据工具"没取到"同一个形状 */
    private static String unavailable(String reason) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("available", false).put("reason", reason));
    }
}
