package com.mawai.wiibagent.trader;

import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.UserLlmEndpoint;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 对话轨读 trader 的唯一入口：只查询、不动手，动作归 {@link TraderActionService}。
 * chat 主 agent 的 trader 只读工具（TraderQueryToolkit）全部落在这里。
 * <p>
 * <b>两个 agent 的解耦纪律在这里落地</b>：chat 与 trader 从不互相对话，查询只读 trader
 * 自己写下的表。trader 依旧是那个"醒来读库→决策→写库→睡去"的无状态回路，
 * 它根本不知道有人在跟它聊天。
 * <p>
 * 五个查询拿的是已经定位好的 trader：查谁的、查哪个由调用方按烤死的 userId 定（见 TraderLocator）。
 * 返回都带 trader 名字，模型清楚自己看的是哪一个，下次也能直接点名。
 */
@Service
@RequiredArgsConstructor
public class TraderChatService {

    /** 决策一次最多给几条：reasoning 是全文，给多了挤掉问题本身 */
    static final int MAX_DECISIONS = 20;
    static final int DEFAULT_DECISIONS = 5;
    /** 已了结交易一次最多给几笔，上限与竞技场一页相同 */
    static final int MAX_TRADES = TradeRecordService.LIMIT;
    static final int DEFAULT_TRADES = 10;
    private static final int RECENT_CLOSED_PLANS = 5;
    private static final List<String> ALL_KINDS =
            Stream.concat(AiTraderDecision.WAKE_KINDS.stream(),
                    Stream.of(AiTraderDecision.KIND_REVIEW, AiTraderDecision.KIND_PRESET)).toList();

    private final TraderService traderService;
    private final TraderModelFactory modelFactory;
    private final TraderPlanStore planStore;
    private final SimTradeClient simTradeClient;
    /** 已了结交易的配对（仓位 ⟵ 计划 ⟵ 决策），与竞技场同一份算法 */
    private final TradeRecordService tradeRecordService;
    /** 只借它的唤醒三项（上次/下次唤醒、能不能唤醒）；动作不从这里走 */
    private final TraderActionService actionService;
    /** stale 教材过滤的共用入口（与复盘时间线/唤醒回注同一套识别逻辑） */
    private final DecisionText decisionText;
    /** 返回 JSON 里的说明字段（chat.traderQuery.*）按 lang 取：这些字段是喂给 chat 模型看的 */
    private final PromptCatalog prompts;

    // ===== 查询（纯读库） =====

    /** 名下全部 trader 的简表：名字、状态、本局收益率、心跳、币种、模型 */
    public String list(long userId, AgentLang lang) {
        List<AiTrader> mine = traderService.listMine(userId);
        if (mine.isEmpty()) {
            return noTrader(lang);
        }
        ArrayNode arr = MAPPER.createArrayNode();
        for (AiTrader t : mine) {
            UserLlmEndpoint endpoint = modelFactory.endpointFor(t);
            arr.add(MAPPER.createObjectNode()
                    .put("name", t.getName())
                    .put("status", t.getStatus())
                    .put("pnlPct", TraderService.pnlPct(traderService.latestEquity(t)))
                    .put("intervalCode", t.getIntervalCode())
                    .put("symbols", t.getSymbols())
                    .put("model", TraderModelFactory.modelName(t, endpoint)));
        }
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .set("traders", arr)
                .put("listNote", prompts.get(lang, "chat.traderQuery.listNote")));
    }

    /**
     * 概况：状态/权益/轮次/配置 + 上次/下次唤醒与拦因 + 经验账本全文（账本是"它学到了什么"的唯一载体，必须给全）。
     * 唤醒三项与动作面板同源，表单卡上给用户看的就是它们。
     */
    public String overview(AiTrader t, AgentLang lang) {
        UserLlmEndpoint endpoint = modelFactory.endpointFor(t);   // 模型名从端点库现解析，ai_trader 已没有 model 列；用 agy 跑的是 agy_model
        TraderActionService.WakeState wake = actionService.wakeState(t, lang);
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("trader", t.getName())
                .put("status", t.getStatus())
                .put("pausedReason", t.getPausedReason())
                .put("roundNo", t.getRoundNo())
                .put("equity", traderService.latestEquity(t))
                .put("initialBalance", TraderService.INITIAL_BALANCE)
                .put("symbols", t.getSymbols())
                .put("intervalCode", t.getIntervalCode())
                .put("model", TraderModelFactory.modelName(t, endpoint))
                .put("consecutiveFailures", t.getConsecutiveFailures())
                .put("reviewEnabled", t.getReviewEnabled())
                .put("learnedRestrictionHold", t.getLearnedRestrictionHold())
                .put("alertEnabled", t.getAlertEnabled())
                // 权益回落警报的比例%，null=没启用
                .put("equityDropPct", t.getEquityDropPct())
                // 联网搜索真开着没有：主人的开关和端点两道都过才算（用 agy 跑的只看主人的开关），跟唤醒时判的是同一处
                .put("webSearchEnabled", TraderModelFactory.webSearchEnabled(t, endpoint))
                .put("wakeWindow", t.getWakeWindow() == null
                        ? prompts.get(lang, "chat.traderQuery.wakeWindowAllDay")
                        : prompts.get(lang, "chat.traderQuery.wakeWindowNote", Map.of("window", t.getWakeWindow())))
                .put("lastWakeAt", time(wake.lastWakeAt()))
                // 例行唤醒只在 RUNNING 下发生，暂停/强平的不给下次时刻
                .put("nextWakeAt", AiTrader.STATUS_RUNNING.equals(t.getStatus()) ? time(wake.nextWakeAt()) : null)
                .put("wakeBlockedReason", wake.blockedReason())
                .put("leverageRange", prompts.get(lang, "chat.traderQuery.leverage",
                        Map.of("min", t.getLeverageMin(), "max", t.getLeverageMax())))
                .put("marginPctMax", plain(t.getMarginPctMax()) + "%")
                .put("memory", t.getMemory())
                .put("memoryNote", prompts.get(lang, "chat.traderQuery.memoryNote"))
                .put("customPrompt", t.getCustomPrompt())
                .put("pendingOwnerNote", t.getOwnerNote())
                // 剩余轮次一并给：模型答"我刚留的话还剩几次"只能靠库里这个数，卡片本身不进对话历史
                .put("pendingOwnerNoteRounds", t.getOwnerNoteRounds()));
    }

    /** 当前持仓：口径与唤醒时注入给 trader 的账户状态一致，免得两处说法对不上。 */
    public String positions(AiTrader t, AgentLang lang) {
        ArrayNode arr = MAPPER.createArrayNode();
        for (FuturesPositionDTO p : simTradeClient.getAllPositions(t.getSimUserId())) {
            ObjectNode row = MAPPER.createObjectNode()
                    .put("positionId", p.getId())
                    .put("symbol", p.getSymbol())
                    .put("side", p.getSide())
                    .put("quantity", p.getQuantity())
                    .put("entryPrice", p.getEntryPrice())
                    .put("leverage", p.getLeverage())
                    .put("unrealizedPnl", p.getUnrealizedPnl())
                    .put("marginMode", p.getMarginMode());
            if (p.getStopLosses() != null && !p.getStopLosses().isEmpty()) {
                row.set("currentStopLoss", MAPPER.valueToTree(p.getStopLosses().stream().map(FuturesStopLoss::getPrice).toList()));
            }
            if (p.getTakeProfits() != null && !p.getTakeProfits().isEmpty()) {
                ArrayNode tps = MAPPER.createArrayNode();
                p.getTakeProfits().forEach(tp -> tps.add(MAPPER.createObjectNode()
                        .put("price", tp.getPrice()).put("quantity", tp.getQuantity())));
                row.set("currentTakeProfit", tps);
            }
            arr.add(row);
        }
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("trader", t.getName())
                .put("equity", traderService.latestEquity(t))
                .set("positions", arr));
    }

    /**
     * 决策时间线。<b>reasoning 给全文</b>：用户质询"你那笔为什么开多"靠的就是它，
     * 截断了正好把收尾的[本轮结论]切掉，剩一堆行情铺垫等于没给。
     *
     * @param kind 只取这一类（TRADE/ALERT/MANUAL/REVIEW，不分大小写），空=全部。问复盘只拉 REVIEW，不用连带交易轮的全文
     */
    public String decisions(AiTrader t, Integer limit, String kind, AgentLang lang) {
        int n = limit == null ? DEFAULT_DECISIONS : Math.clamp(limit, 1, MAX_DECISIONS);
        String kindFilter = kind == null || kind.isBlank() ? null : kind.trim().toUpperCase(Locale.ROOT);
        if (kindFilter != null && !ALL_KINDS.contains(kindFilter)) {
            // 错参数不能变成空名单：模型会据此答用户"还没复盘过"
            return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                    .put("hasTrader", true)
                    .put("error", prompts.get(lang, "chat.traderQuery.unknownKind", Map.of("kind", kind))));
        }
        // stale 教材过滤（口径3：chat 跟随忽略）：新格式剔段、错误格式落在 stale 生命期内整轮剔，与复盘时间线同一套识别
        List<AiTraderPlan> allPlans = planStore.listAll(t.getId(), t.getRoundNo());
        ArrayNode arr = MAPPER.createArrayNode();
        for (AiTraderDecision d : traderService.decisions(t.getId(), n, null, null, null, null,
                kindFilter == null ? null : List.of(kindFilter))) {
            String reasoning = d.getReasoning();
            boolean tradeRow = AiTraderDecision.WAKE_KINDS.contains(d.getKind());
            if (tradeRow) {
                reasoning = decisionText.staleFiltered(d, allPlans);
                if (reasoning == null) {
                    continue;
                }
            }
            arr.add(MAPPER.createObjectNode()
                    .put("time", time(d.getWakeTime()))
                    .put("wakeTime", d.getWakeTime())
                    .put("kind", d.getKind())
                    // 只处理一个币的轮是哪个币；看整盘的轮、复盘行、预案行为空
                    .put("symbol", d.getSymbol())
                    .put("status", d.getStatus())
                    .put("equity", d.getEquity())
                    .put("toolCalls", d.getToolCalls())
                    .put("error", d.getError())
                    // 交易行的工具名同样过 stale：被忽略交易的 open/close 动作名不出现
                    .set("tools", MAPPER.valueToTree(tradeRow ? decisionText.staleFilteredToolLabels(d, allPlans)
                            : toolNames(d.getActionsJson())))
                    .put("reasoning", reasoning));
        }
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("trader", t.getName())
                .put("roundNo", t.getRoundNo())
                .set("decisions", arr)
                .put("kindNote", prompts.get(lang, "chat.traderQuery.kindNote")));
    }

    /** 交易计划：存活的全给，另附最近归档的几条——"上一笔为什么平了"只看 LIVE 是答不了的。 */
    public String plans(AiTrader t, AgentLang lang) {
        ArrayNode live = MAPPER.createArrayNode();
        planStore.list(t.getId(), t.getRoundNo()).forEach(p -> live.add(planJson(p)));
        ArrayNode closed = MAPPER.createArrayNode();
        // 主人标记忽略的不进对话教材（口径3），滤掉后可能不足 N 条——诚实缺席好过顶替
        planStore.recentClosed(t.getId(), t.getRoundNo(), RECENT_CLOSED_PLANS).stream()
                .filter(p -> !Boolean.TRUE.equals(p.getStale()))
                .forEach(p -> closed.add(planJson(p)));
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("trader", t.getName())
                .set("livePlans", live)
                .set("recentClosedPlans", closed)
                .put("planNote", prompts.get(lang, "chat.traderQuery.planNote")));
    }

    /**
     * 已了结交易：仓位配对计划与开/平那轮的决策，带已实现盈亏与了结方式——"最近几笔赢亏/哪种论点赚钱"
     * 看这个，plans 没有盈亏、overview 只有总权益。
     * 主人标记忽略（stale）的那笔不进对话教材（口径3），与 plans 同口径。count/wins/totalClosedPnl 只算返回的这几笔。
     */
    public String trades(AiTrader t, Integer limit, AgentLang lang) {
        int n = limit == null ? DEFAULT_TRADES : Math.clamp(limit, 1, MAX_TRADES);
        ArrayNode arr = MAPPER.createArrayNode();
        int wins = 0;
        BigDecimal total = BigDecimal.ZERO;
        for (TradeRecordService.TradeRecord r : tradeRecordService.closedTrades(t)) {
            if (arr.size() >= n) {
                break;
            }
            if (r.plan() != null && Boolean.TRUE.equals(r.plan().getStale())) {
                continue;
            }
            ObjectNode row = MAPPER.createObjectNode()
                    .put("symbol", r.symbol())
                    .put("side", r.side())
                    .put("leverage", r.leverage())
                    .put("entryPrice", r.entryPrice())
                    .put("closedPrice", r.closedPrice())
                    .put("closedPnl", r.closedPnl())
                    .put("openedAt", time(r.openedAt()))
                    .put("closedAt", time(r.closedAt()))
                    .put("closeManner", r.closeMannerKey());
            if (r.plan() != null) {
                row.put("playType", r.plan().getPlayType())
                        .put("signalsUsed", r.plan().getSignalsUsed())
                        .put("invalidationCondition", r.plan().getInvalidationCondition())
                        .put("marketState", r.plan().getMarketState())
                        .put("marketView", r.plan().getMarketView())
                        .put("targetBasis", r.plan().getTargetBasis())
                        .put("originalStop", r.plan().getStopLossPrice())
                        .set("targets", MAPPER.valueToTree(TargetRung.of(r.plan())));
            }
            if (r.openDecision() != null) {
                row.put("openDecisionAt", time(r.openDecision().wakeTime()));
            }
            if (r.closeDecision() != null) {
                // 只有主动平仓才挂平仓决策：它调 close_position 平的，理由是它写的那句话；它布的预案平的，理由是那一行预案执行（条件、备注、结果）
                boolean preset = AiTraderDecision.KIND_PRESET.equals(r.closeDecision().kind());
                row.put("closeDecisionAt", time(r.closeDecision().wakeTime()))
                        .put("closedByPreset", preset)
                        .put("closeReason", preset ? r.closeDecision().reasoning() : r.closeDecision().reason());
            }
            if (r.closedPnl() != null) {
                total = total.add(r.closedPnl());
                if (r.closedPnl().signum() > 0) {
                    wins++;
                }
            }
            arr.add(row);
        }
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("trader", t.getName())
                .put("count", arr.size())
                .put("wins", wins)
                .put("totalClosedPnl", total)
                .set("trades", arr)
                .put("tradeNote", prompts.get(lang, "chat.traderQuery.tradeNote")));
    }

    // ===== 定不到 trader 时的回执 =====

    public String noTrader(AgentLang lang) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", false)
                .put("message", prompts.get(lang, "chat.traderQuery.noTrader")));
    }

    /** 点的名字名下没有：把名单一并给回去 */
    public String unknownName(String name, List<AiTrader> mine, AgentLang lang) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("error", prompts.get(lang, "chat.traderQuery.unknownName", Map.of("name", name)))
                .set("traders", MAPPER.valueToTree(mine.stream().map(AiTrader::getName).toList())));
    }

    /** 选择卡上没选（超时或点了停止）：这一轮随即结束 */
    public String notPicked(AgentLang lang) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("error", prompts.get(lang, "chat.traderQuery.notPicked")));
    }

    /** 指令生成器里点了别的名字：这段对话只能查它为之写的那一个 */
    public String onlyThis(AiTrader t, AgentLang lang) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("hasTrader", true)
                .put("error", prompts.get(lang, "chat.traderQuery.onlyThis", Map.of("name", t.getName()))));
    }

    // ===== 内部 =====

    private static String time(Long epochMs) {
        return epochMs == null ? null : BeijingTime.shortFormat(epochMs);
    }

    private static ObjectNode planJson(AiTraderPlan p) {
        ObjectNode row = MAPPER.createObjectNode()
                .put("symbol", p.getSymbol())
                .put("side", p.getSide())
                .put("status", p.getStatus())
                .put("playType", p.getPlayType())
                .put("signalsUsed", p.getSignalsUsed())
                .put("invalidationCondition", p.getInvalidationCondition())
                .put("marketState", p.getMarketState())
                .put("marketView", p.getMarketView())
                .put("targetBasis", p.getTargetBasis())
                .put("entryPrice", p.getEntryPrice())
                .put("originalStop", p.getStopLossPrice())
                .put("openedAt", time(p.getOpenedWakeTime()));
        row.set("targets", MAPPER.valueToTree(TargetRung.of(p)));
        if (p.getClosedWakeTime() != null) {
            row.put("closedAt", time(p.getClosedWakeTime()));
        }
        if (p.getRevisionsJson() != null && !p.getRevisionsJson().isBlank()) {
            row.set("revisions", MAPPER.readTree(p.getRevisionsJson()));
        }
        return row;
    }

    /** 动作轨迹只取工具名（没做成的带状态）：全文可能上万字符，而这里要的只是"那一轮它动手没有"。 */
    private static List<String> toolNames(String actionsJson) {
        if (actionsJson == null || actionsJson.isBlank()) {
            return List.of();
        }
        try {
            return MAPPER.readValue(actionsJson, ArrayNode.class).valueStream()
                    .filter(o -> o.hasNonNull("tool"))
                    .map(TradeActions::label)
                    .toList();
        } catch (Exception e) {
            return List.of();
        }
    }

    private static String plain(BigDecimal v) {
        return v == null ? "" : v.stripTrailingZeros().toPlainString();
    }

}
