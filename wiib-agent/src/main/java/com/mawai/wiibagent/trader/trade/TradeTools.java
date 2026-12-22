package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.dto.FuturesCloseRequest;
import com.mawai.wiibcommon.dto.FuturesOpenRequest;
import com.mawai.wiibcommon.dto.FuturesOrderProtectionRequest;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.dto.FuturesTakeProfitRequest;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibquant.external.sim.SimOrderRetry;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static com.mawai.wiibagent.trader.trade.StopOrders.pctOfEquity;
import static com.mawai.wiibagent.trader.trade.TradeActions.ERROR;
import static com.mawai.wiibagent.trader.trade.TradeActions.LIQUIDATED;
import static com.mawai.wiibagent.trader.trade.TradeActions.NOT_ATTEMPTED;
import static com.mawai.wiibagent.trader.trade.TradeActions.OK;
import static com.mawai.wiibagent.trader.trade.TradeActions.PARTIAL;
import static com.mawai.wiibagent.trader.trade.TradeActions.REJECTED;
import static com.mawai.wiibagent.trader.trade.TradeActions.UNKNOWN;
import static com.mawai.wiibagent.trader.trade.TradeActions.replyPrefix;

/**
 * 交易工具（非 Spring bean）：每次唤醒 new 一个，绑定该 trader 的 sim 子账户与白名单。
 * 所有调用（含被 TradeGuard 拒绝的）都记进 {@link ActionTrail}——决策日志的动作轨迹，
 * 拒绝原因原样返回给模型，模型可自行修正重试。
 */
@Slf4j
public class TradeTools {

    /**
     * 唤醒上下文：计划落库与风险护栏所需的 trader 侧信息；interval＝心跳周期，开仓回执里的 ATR 按它算；
     * wakeTime＝这一轮的唤醒时刻（例行轮是 K 线边界，手动和非例行轮是醒来那一刻），和决策行的 wake_time 是同一个值；
     * deadlineMs＝本轮预算耗尽的墙钟时刻。
     * lang＝这只 trader 委托人的语言：拒因既回给模型也公开在竞技场时间线上，两处都得跟它走。
     * onlySymbol＝单币轮只能动的那个币，对别的币的交易和盯盘动作一律拒；整盘轮为 null。
     */
    public record WakeCtx(long traderId, int roundNo, String interval, long wakeTime, long deadlineMs,
                          TraderRiskConfig risk, AgentLang lang, String onlySymbol) {

        /** 本轮预算已耗尽：唤醒回路那边正在超时作废，这时候再下单就是给下一轮留没人认领的仓位。 */
        boolean expired() {
            return System.currentTimeMillis() > deadlineMs;
        }

        /** 单币轮只能动自己那个币：这个币不归这一轮管就给拒因，归这一轮管返回 null */
        String otherSymbol(String symbol, PromptCatalog prompts) {
            return onlySymbol == null || onlySymbol.equals(symbol) ? null
                    : prompts.get(lang, "trader.reject.otherSymbol",
                            Map.of("symbol", onlySymbol, "given", String.valueOf(symbol)));
        }
    }

    /** 改账户状态的工具名：同一批 tool_call 里有它们就整批串行，不和别的调用交错（ReactLoop.serialTools） */
    public static final Set<String> SERIAL_TOOLS = Set.of(
            "open_position", "close_position", "reverse_position", "set_stop_loss", "set_take_profit", "write_plan", "cancel_order", "set_watch");

    /** 开仓、反手、补计划三个工具共用的两项参数说明 */
    private static final String MARKET_STATE_DESC = "Your judgement of the market right now: TRENDING (moving one way), RANGING (going back and forth) or UNSURE (cannot tell)";
    private static final String MARKET_VIEW_DESC = "Your view of the market right now, in your own words";

    private final SimTradeClient simTradeClient;
    private final long simUserId;
    private final Set<String> symbolWhitelist;
    /** 能布盯盘条件的币：平台在采的全部币，不限可交易的那几个 */
    private final Set<String> watchSymbols;
    /** 现价查询（symbol → mark price）；由唤醒回路注入，取 Binance 实时标记价 */
    private final Function<String, BigDecimal> markPrice;
    private final TraderPlanStore planStore;
    /** 模型给自己布的盯盘条件 */
    private final TraderWatchStore watchStore;
    private final WakeCtx ctx;
    /** 拒因文案：回给模型、也进公开时间线，跟 {@code ctx.lang()} 走 */
    private final PromptCatalog prompts;
    /** sim 那侧的拒因按错误码在这儿成文（余额不足/止损价非法等），同样跟 {@code ctx.lang()} */
    private final MessageCatalog messages;
    /** 开仓那一套：护栏、逐档下单、立计划；普通开仓和反手的新仓共用 */
    private final PositionOpener opener;
    /** 现在能不能开仓、加仓、反手（一轮写完看法、进了交易决策那一段才许） */
    private final BooleanSupplier openingAllowed;
    /** 这个 trader 的账户闸：几轮同时在跑，写动作在这里排队 */
    private final AccountGate gate;
    /** 本次唤醒的动作轨迹，唤醒回路收走序列化进 ai_trader_decision.actions_json */
    private final ActionTrail trail;
    /** 同一轮里记影子单的工具，和这里共用一份动作轨迹 */
    private final ShadowTool shadowTool;
    /** 这一轮上次看到的账户，动手前拿现状和它比 */
    private final SeenAccount seen = new SeenAccount();
    /** 正在做的这个写动作动了哪几个币：过了动手前的检查才记上，做完按它刷新看到的账户、在闸里记一笔 */
    private final Set<String> touched = new LinkedHashSet<>();

    public TradeTools(SimTradeClient simTradeClient, long simUserId, Set<String> symbolWhitelist, Set<String> watchSymbols,
                      Function<String, BigDecimal> markPrice,
                      TraderPlanStore planStore, TraderWatchStore watchStore, WakeCtx ctx,
                      PromptCatalog prompts, MessageCatalog messages, EntryContext entryContext,
                      BooleanSupplier openingAllowed, AccountGate gate,
                      TraderShadowStore shadows) {
        this.gate = gate;
        this.simTradeClient = simTradeClient;
        this.simUserId = simUserId;
        this.symbolWhitelist = symbolWhitelist;
        this.watchSymbols = watchSymbols;
        this.markPrice = markPrice;
        this.planStore = planStore;
        this.watchStore = watchStore;
        this.ctx = ctx;
        this.prompts = prompts;
        this.messages = messages;
        this.opener = new PositionOpener(simTradeClient, simUserId, symbolWhitelist, planStore, ctx, prompts,
                messages, entryContext);
        this.openingAllowed = openingAllowed;
        this.trail = new ActionTrail(simUserId, ctx, prompts, messages);
        this.shadowTool = new ShadowTool(symbolWhitelist, markPrice, ctx, prompts, shadows, trail);
    }

    /** 唤醒回路收轨迹，影子单的也在里面 */
    public List<ObjectNode> actions() {
        return trail.all();
    }

    /** 记影子单的工具，和这里的工具一起挂 */
    public ShadowTool shadowTool() {
        return shadowTool;
    }

    // ==================== 几轮同时在跑：排队做，动手前比对 ====================

    /**
     * 开场白里给过的账户：持仓、挂单、全部在盯的条件，算这一轮看到过
     *
     * @param lastActionNo 取这份账户时账户闸里记到第几笔动作
     */
    public void seeOpening(List<FuturesPositionDTO> positions, List<FuturesOrderResponse> pending, List<AiTraderWatch> armed,
                           long lastActionNo) {
        seen.look(positions, pending, lastActionNo);
        seen.lookWatches(armed);
    }

    /** 现查这个币的持仓、挂单和为它布的盯盘条件，成文给模型看，同时算这一轮看到过。中途插进来的话里带它 */
    public String lookAt(String symbol) {
        return gate.exclusive(() -> {
            Account acct = account();
            List<AiTraderWatch> armed = watchStore.armed(ctx.traderId(), ctx.roundNo());
            seen.lookCoin(symbol, acct.positions(), acct.pending(), armed, gate.lastNo());
            return SeenAccount.now(symbol, acct.positions(), acct.pending(), armed).text();
        });
    }

    /**
     * 写动作都从这里进：在账户闸里排队做。动作真碰了账户（{@link #touched} 记了币）的，做完把这几个币现在的样子记成这一轮看到的，
     * 别的币不动——回执里只有动过的币；做成了的另在闸里记一笔，给别的轮看
     */
    private String acting(String tool, ObjectNode args, Supplier<String> body) {
        return gate.exclusive(() -> {
            touched.clear();
            String reply = body.get();
            if (!touched.isEmpty()) {
                try {
                    Account acct = account();
                    List<AiTraderWatch> armed = watchStore.armed(ctx.traderId(), ctx.roundNo());
                    long lastNo = gate.lastNo();
                    touched.forEach(symbol -> seen.lookCoin(symbol, acct.positions(), acct.pending(), armed, lastNo));
                } catch (Exception e) {
                    // 动作已经做了，这里出错不回给模型：回错会诱导它再做一次。下一次动手前会比出不一致、先提示再重新提交
                    log.warn("[TradeTools] 动作后刷新账户失败 traderId={} {} msg={}", ctx.traderId(), tool, e.getMessage());
                }
                if (!reply.startsWith(replyPrefix(REJECTED)) && !reply.startsWith(replyPrefix(ERROR))) {
                    String action = tool + " " + args;
                    String line = prompts.get(ctx.lang(), "trader.reject.changedLine", Map.of(
                            "round", ctx.onlySymbol() == null ? prompts.get(ctx.lang(), "trader.reject.roundBook")
                                    : prompts.get(ctx.lang(), "trader.reject.roundSingle", Map.of("symbol", ctx.onlySymbol())),
                            "time", SGT.shortFormat(System.currentTimeMillis()),
                            "action", action.length() > 200 ? action.substring(0, 200) + "…" : action));
                    touched.forEach(symbol -> gate.record(this, symbol, line));
                }
            }
            return reply;
        });
    }

    /**
     * 动手前比一下：这个币现在的持仓、挂单、盯盘条件和这一轮上次看到的不一样（别的轮动过、限价单成交、止损止盈触发、预案执行），
     * 这次就不执行，把变化告诉模型，由它按最新状态重新提交。开仓、加仓、反手另看别的币的仓位变没变。
     * 说了哪样就算它看到了哪样，重新提交不再为它拦。没变返回 null，并记下这次动作要动这个币
     */
    private String changedSince(String tool, String symbol, boolean opening, Account acct) {
        if (!seen.looked()) {
            touched.add(symbol);
            return null;
        }
        List<AiTraderWatch> armed = watchStore.armed(ctx.traderId(), ctx.roundNo());
        SeenAccount.Coin before = seen.seen(symbol);
        SeenAccount.Coin now = SeenAccount.now(symbol, acct.positions(), acct.pending(), armed);
        String othersBefore = seen.seenOthers(symbol);
        String othersNow = SeenAccount.holdingsOf(acct.positions(), symbol);
        List<String> notices = new ArrayList<>();
        if (!before.equals(now)) {
            notices.add(prompts.get(ctx.lang(), "trader.reject.changed", Map.of("tool", tool, "symbol", symbol,
                    "by", changedBy(symbol, false), "before", before.text(), "now", now.text())));
            seen.lookCoin(symbol, acct.positions(), acct.pending(), armed, gate.lastNo());
        }
        if (opening && !othersBefore.equals(othersNow)) {
            notices.add(prompts.get(ctx.lang(), "trader.reject.othersChanged", Map.of("tool", tool,
                    "by", changedBy(symbol, true), "before", othersBefore, "now", othersNow)));
            seen.lookHoldings(acct.positions());
        }
        if (notices.isEmpty()) {
            touched.add(symbol);
            return null;
        }
        return String.join("\n", notices);
    }

    /** 这个币这一轮能不能动：不归这一轮管、要开新仓但还不许开给拒因，上次查看之后变了给变化说明；都没问题返回 null */
    private String blocked(String tool, String symbol, boolean opening, Account acct) {
        String other = ctx.otherSymbol(symbol, prompts);
        if (other != null) {
            return other;
        }
        if (opening && !openingAllowed.getAsBoolean()) {
            return prompts.get(ctx.lang(), "trader.reject.openingStage");
        }
        return changedSince(tool, symbol, opening, acct);
    }

    /**
     * 平仓、反手、移止损、移止盈都从这里开头：本轮超时、仓位不在了、参数不对、这个币现在不能动（{@link #blocked}）的拒掉，
     * 都过了才做 body，给它要动的仓位和刚查的账户
     *
     * @param badArgs 参数不对的拒因，没问题给 null
     * @param opening 这个动作会不会开新仓（反手）
     */
    private String onPosition(String tool, ObjectNode args, long positionId, Supplier<String> badArgs, boolean opening,
                              BiFunction<FuturesPositionDTO, Account, String> body) {
        return acting(tool, args, () -> {
            if (ctx.expired()) {
                return trail.expired(tool, args);
            }
            try {
                Account acct = account();
                FuturesPositionDTO pos = acct.position(positionId);
                if (pos == null) {
                    return trail.rejected(tool, args, prompts.get(ctx.lang(), "trader.reject.positionIdNotFound"));
                }
                String reject = badArgs.get();
                if (reject == null) {
                    reject = blocked(tool, pos.getSymbol(), opening, acct);
                }
                return reject != null ? trail.rejected(tool, args, reject) : body.apply(pos, acct);
            } catch (Exception e) {
                return trail.fail(tool, args, e);
            }
        });
    }

    /**
     * 这一轮上次看到之后别的轮做过什么，接在"变了"后面；没有记录返回空串
     *
     * @param others false 只要 symbol 这个币上的，true 要除它以外各币上的
     */
    private String changedBy(String symbol, boolean others) {
        List<String> lines = gate.changes(this).stream()
                .filter(c -> others != symbol.equals(c.symbol()) && c.no() > seen.actionNo(c.symbol()))
                .map(AccountGate.Change::text).toList();
        return lines.isEmpty() ? "" : prompts.get(ctx.lang(), "trader.reject.changedBy",
                Map.of("changes", String.join("；", lines)));
    }

    // 本类工具的描述都在词表 tool.<工具名>（见 LocalizedToolCallbacks）
    @Tool(name = "get_account")
    public String getAccount() {
        try {
            return trail.ok("get_account", null, accountSnapshot());
        } catch (Exception e) {
            return trail.fail("get_account", null, e);
        }
    }

    /** 只读账户快照，不增加模型的工具调用记录；给出去的持仓、挂单和在盯的条件算这一轮看到过 */
    public String accountSnapshot() {
        ObjectNode out = MAPPER.createObjectNode();
        // 这里不进账户闸：先记下闸里记到第几笔，再取账户，取的过程中别的轮做的动作算没看到
        long lastActionNo = gate.lastNo();
        Map<String, Object> balance = simTradeClient.getBalanceDetail(simUserId);
        List<FuturesPositionDTO> positions = simTradeClient.getAllPositions(simUserId);
        // 权益是 sim 算好的，和开场白同一个数；available 是 sim 全仓账本的下单额度，钱包余额里还躺着已占用的保证金，不能当可用
        BigDecimal equity = SimTradeClient.equityOf(balance);
        out.put("equity", equity);
        out.put("lossAtAllStopsPctOfEquity", pctOfEquity(positions.stream().map(StopOrders::lossAtStops)
                .reduce(BigDecimal.ZERO, BigDecimal::add), equity));
        out.put("available", decimal(balance.get("available")));
        out.put("walletBalance", decimal(balance.get("balance")));
        ArrayNode ps = MAPPER.createArrayNode();
        for (FuturesPositionDTO p : positions) {
            ObjectNode row = MAPPER.createObjectNode();
            row.put("positionId", p.getId());
            row.put("symbol", p.getSymbol());
            row.put("side", p.getSide());
            row.put("quantity", p.getQuantity());
            row.put("entryPrice", p.getEntryPrice());
            row.put("leverage", p.getLeverage());
            row.put("margin", p.getMargin());
            row.put("unrealizedPnl", p.getUnrealizedPnl());
            row.put("liquidationPrice", p.getLiquidationPrice());
            row.set("stopLosses", protections(p.getStopLosses()));
            row.set("takeProfits", protections(p.getTakeProfits()));
            row.put("lossAtStopPctOfEquity", pctOfEquity(StopOrders.lossAtStops(p), equity));
            ps.add(row);
        }
        out.set("positions", ps);
        List<FuturesOrderResponse> pending = simTradeClient.getPendingOrders(simUserId, null);
        ArrayNode orders = MAPPER.valueToTree(pending);
        for (int i = 0; i < pending.size(); i++) {
            FuturesOrderResponse order = pending.get(i);
            ObjectNode row = (ObjectNode) orders.get(i);
            row.set("stopLosses", protections(order.getStopLosses()));
            row.set("takeProfits", protections(order.getTakeProfits()));
            row.put("lossAtStopPctOfEquity", pctOfEquity(StopOrders.lossAtStops(order), equity));
        }
        out.set("pendingOrders", orders);
        out.put("lossIfPendingFillPctOfEquity", pctOfEquity(pending.stream().map(StopOrders::lossAtStops)
                .reduce(BigDecimal.ZERO, BigDecimal::add), equity));
        // 在盯的条件也给，带了预案的连预案动作：别的轮刚换过的这里看得到，看过之后动手就不会再为它被拦
        List<AiTraderWatch> armed = watchStore.armed(ctx.traderId(), ctx.roundNo());
        ArrayNode watches = out.putArray("watches");
        for (AiTraderWatch w : armed) {
            ObjectNode row = watches.addObject().put("symbol", w.getSymbol()).put("forSymbol", w.getForSymbol())
                    .put("kind", w.getKind()).put("level", w.getLevel()).put("period", w.getPeriod())
                    .put("atTime", w.getAtTime() == null ? null : SGT.format(w.getAtTime())).put("note", w.getNote());
            if (w.getActionJson() != null) {
                row.set("action", MAPPER.readTree(w.getActionJson()));
            }
            // 证伪线的标记也给：set_watch 是整组替换，它要原样带回来才不会丢
            if (Boolean.TRUE.equals(w.getFalsifies())) {
                row.put("falsifies", true);
            }
        }
        seen.look(positions, pending, lastActionNo);
        seen.lookWatches(armed);
        return MAPPER.writeValueAsString(out);
    }

    private static BigDecimal decimal(Object v) {
        return v == null ? null : new BigDecimal(String.valueOf(v));
    }

    /** 仓位或挂单上带的止损、止盈单，挂单时刻换成新加坡时间；一张没带是 null */
    private static ArrayNode protections(List<?> orders) {
        if (orders == null) {
            return null;
        }
        ArrayNode rows = MAPPER.valueToTree(orders);
        rows.forEach(row -> {
            if (row.hasNonNull("createdAt")) {
                ((ObjectNode) row).put("createdAt", SGT.format(row.get("createdAt").asLong()));
            }
        });
        return rows;
    }

    @Tool(name = "open_position")
    public String openPosition(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                               @ToolParam(description = "LONG or SHORT") String side,
                               @ToolParam(description = "1–5 entry rungs {quantity, limitPrice}; omit limitPrice for market, at most one market rung") List<EntryRung> entries,
                               @ToolParam(description = "Leverage; must land inside the range your owner configured (see system prompt)") int leverage,
                               // 必须是包装类型：primitive 漏传会被绑成 0.0，护栏的 null 检查就成了摆设，
                               // LONG 的方向校验「0 >= 入场价」为假直接放行——裸多单就是这么开出去的
                               @ToolParam(description = "Stop-loss price, REQUIRED") Double stopLossPrice,
                               @ToolParam(description = "Take-profit rungs, optional: up to 3, each {price, percent}; they are recorded as the plan's targets", required = false) List<TargetRung> takeProfits,
                               @ToolParam(description = "Thesis label: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
                               @ToolParam(description = "One sentence citing concrete data behind this trade") String signalsUsed,
                               @ToolParam(description = "The condition under which this thesis is wrong") String invalidationCondition,
                               @ToolParam(description = MARKET_STATE_DESC) String marketState,
                               @ToolParam(description = MARKET_VIEW_DESC) String marketView,
                               @ToolParam(description = "What the take-profit targets are based on; required when takeProfits is set", required = false) String targetBasis) {
        TradeGuard.OpenReq req = new TradeGuard.OpenReq(symbol, side, entries, leverage,
                stopLossPrice == null ? null : BigDecimal.valueOf(stopLossPrice),
                takeProfits == null ? List.of() : takeProfits,
                playType, signalsUsed, invalidationCondition, marketState, marketView, targetBasis);
        ObjectNode argSummary = openArgs(req);
        return acting("open_position", argSummary, () -> {
            if (ctx.expired()) {
                return trail.expired("open_position", argSummary);
            }
            // 白名单挡在行情查询之前：模型重试时会丢参数（真实发生过），空 symbol 打到上游
            // 会拉回全市场 premiumIndex 数组炸掉解析，模型收到的就不是可修正的拒因了
            if (symbol == null || !symbolWhitelist.contains(symbol)) {
                return trail.rejected("open_position", argSummary, prompts.get(ctx.lang(), "trader.reject.symbolNotWhitelisted",
                        Map.of("whitelist", symbolWhitelist, "given", String.valueOf(symbol))));
            }
            String other = ctx.otherSymbol(symbol, prompts);
            if (other != null) {
                return trail.rejected("open_position", argSummary, other);
            }
            if (!openingAllowed.getAsBoolean()) {
                return trail.rejected("open_position", argSummary, prompts.get(ctx.lang(), "trader.reject.openingStage"));
            }
            try {
                BigDecimal mark = markPrice.apply(symbol);
                Account acct = account();
                BigDecimal equity = simTradeClient.getEquity(simUserId);
                String reject = opener.validate(req, acct, equity, mark);
                if (reject != null) {
                    return trail.rejected("open_position", argSummary, reject);
                }
                String changed = changedSince("open_position", symbol, true, acct);
                if (changed != null) {
                    return trail.rejected("open_position", argSummary, changed);
                }
                return openResult(argSummary, opener.execute(req, acct, equity, mark));
            } catch (Exception e) {
                return trail.fail("open_position", argSummary, e);
            }
        });
    }

    /**
     * 开仓回执：每档都成了照常回；部分成功、结果未知带状态前缀；整批被 sim 拒且什么都没留下的按失败回。
     */
    private String openResult(ObjectNode args, ObjectNode receipt) {
        String status = receipt.path("status").asString();
        if (OK.equals(status)) {
            return trail.ok("open_position", args, receipt);
        }
        String reason = receipt.path("reason").asString();
        if (REJECTED.equals(status)) {
            trail.record(ActionTrail.action("open_position", args).put("status", ERROR).put("error", reason));
            return replyPrefix(ERROR) + reason;
        }
        ObjectNode a = ActionTrail.action("open_position", args).put("status", status).put("error", reason);
        a.set("result", receipt);
        trail.record(a);
        return replyPrefix(status) + MAPPER.writeValueAsString(receipt);
    }

    @Tool(name = "close_position")
    public String closePosition(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                                @ToolParam(description = "Quantity in coins to close") double quantity,
                                @ToolParam(description = "One sentence: why close now") String reason) {
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("quantity", quantity)
                .put("reason", reason);
        return onPosition("close_position", args, positionId, () -> null, false, (pos, _) -> {
            FuturesCloseRequest req = new FuturesCloseRequest();
            req.setPositionId(positionId);
            req.setQuantity(BigDecimal.valueOf(quantity));
            req.setOrderType("MARKET");
            req.setClientRequestId(UUID.randomUUID().toString());
            try {
                FuturesOrderResponse resp = SimOrderRetry.send(() -> simTradeClient.closePosition(simUserId, req));
                // 平掉的数量进修订史，理由是模型给的；全平后计划到下轮开头对账归档
                revisePlan(pos.getSymbol(), pos.getSide(), prompts.get(ctx.lang(), "trader.revise.close"),
                        BigDecimal.valueOf(quantity).stripTrailingZeros().toPlainString(), reason);
                return trail.ok("close_position", args, resp);
            } catch (SimOrderRetry.UnknownOutcome e) {
                return trail.unknown("close_position", args, e);
            }
        });
    }

    @Tool(name = "reverse_position")
    public String reversePosition(
            @ToolParam(description = "Existing position id to close entirely") long positionId,
            @ToolParam(description = "NEW opposite position size in coins") double quantity,
            @ToolParam(description = "NEW position leverage, inside the configured range") int leverage,
            @ToolParam(description = "NEW position stop-loss price, REQUIRED") Double stopLossPrice,
            @ToolParam(description = "NEW position take-profit rungs, optional, up to 3 {price, percent}", required = false) List<TargetRung> takeProfits,
            @ToolParam(description = "NEW thesis: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
            @ToolParam(description = "Concrete market evidence for the new trade and why reverse now") String signalsUsed,
            @ToolParam(description = "The condition under which the NEW thesis is wrong") String invalidationCondition,
            @ToolParam(description = MARKET_STATE_DESC) String marketState,
            @ToolParam(description = MARKET_VIEW_DESC) String marketView,
            @ToolParam(description = "What the NEW position's take-profit targets are based on; required when takeProfits is set", required = false) String targetBasis) {
        ObjectNode args = MAPPER.createObjectNode().put("positionId", positionId)
                .put("quantity", quantity).put("leverage", leverage).put("stopLossPrice", stopLossPrice)
                .put("playType", playType).put("signalsUsed", signalsUsed)
                .put("invalidationCondition", invalidationCondition)
                .put("marketState", marketState).put("marketView", marketView).put("targetBasis", targetBasis);
        args.set("takeProfits", MAPPER.valueToTree(takeProfits));
        return onPosition("reverse_position", args, positionId, () -> null, true, (pos, before) -> reverse(pos, before,
                new TradeGuard.OpenReq(pos.getSymbol(), "LONG".equals(pos.getSide()) ? "SHORT" : "LONG",
                        List.of(new EntryRung(BigDecimal.valueOf(quantity), null)), leverage,
                        stopLossPrice == null ? null : BigDecimal.valueOf(stopLossPrice),
                        takeProfits == null ? List.of() : takeProfits, playType, signalsUsed, invalidationCondition,
                        marketState, marketView, targetBasis), args));
    }

    /**
     * 反手：先全平旧仓，再按新论点反向开仓；两条腿各记各的结果
     *
     * @param before 平仓之前的账户
     * @param req    反向要开的新仓
     */
    private String reverse(FuturesPositionDTO pos, Account before, TradeGuard.OpenReq req, ObjectNode args) {
        args.put("symbol", req.symbol()).put("side", req.side());
        // 预演平仓：扣掉旧仓，和平仓时 sim 会一起撤掉的同方向分组入场单
        Account afterClose = new Account(before.positions().stream()
                .filter(p -> !pos.getId().equals(p.getId())).toList(), before.pending().stream()
                .filter(o -> !(pos.getSymbol().equals(o.getSymbol())
                        && ("OPEN_" + pos.getSide()).equals(o.getOrderSide()) && o.getGroupId() != null)).toList());
        String reject = opener.validate(req, afterClose, simTradeClient.getEquity(simUserId), markPrice.apply(req.symbol()));
        if (reject != null) {
            return trail.rejected("reverse_position", args, reject);
        }
        if (ctx.expired()) {
            return trail.expired("reverse_position", args);
        }
        ObjectNode close = ActionTrail.action("close_position", MAPPER.createObjectNode().put("positionId", pos.getId())
                .put("quantity", pos.getQuantity()).put("reason", req.signalsUsed()));
        ObjectNode open = ActionTrail.action("open_position", openArgs(req)).put("status", NOT_ATTEMPTED);
        ObjectNode legs = MAPPER.createObjectNode();
        legs.set("close", close);
        legs.set("open", open);
        ObjectNode activeLeg = close;
        boolean closed = false;
        try {
            FuturesCloseRequest closeReq = new FuturesCloseRequest();
            closeReq.setPositionId(pos.getId());
            // quantity 留空：sim 在仓位锁内按实际数量全平。
            closeReq.setOrderType("MARKET");
            closeReq.setClientRequestId(UUID.randomUUID().toString());
            FuturesOrderResponse receipt = SimOrderRetry.send(() -> simTradeClient.closePosition(simUserId, closeReq));
            close.set("result", MAPPER.valueToTree(receipt));
            if ("LIQUIDATED".equals(receipt.getStatus())) {
                close.put("status", LIQUIDATED);
                return reverseResult(args, legs, PARTIAL, prompts.get(ctx.lang(), "trader.reject.reverseLiquidated"));
            }
            close.put("status", OK);
            closed = true;
            revisePlan(pos.getSymbol(), pos.getSide(), prompts.get(ctx.lang(), "trader.revise.close"),
                    receipt.getQuantity().stripTrailingZeros().toPlainString(), req.signalsUsed());
            activeLeg = open;
            Account after = account();
            BigDecimal mark = markPrice.apply(req.symbol());
            // 平完再查一次：护栏按平完之后的权益算占比
            BigDecimal equity = simTradeClient.getEquity(simUserId);
            reject = opener.validate(req, after, equity, mark);
            if (reject == null && ctx.expired()) {
                reject = prompts.get(ctx.lang(), "trader.reject.expired");
            }
            if (reject != null) {
                open.put("status", REJECTED).put("rejected", reject);
                return reverseResult(args, legs, PARTIAL, reject);
            }
            ObjectNode opened = opener.execute(req, after, equity, mark);
            open.set("result", opened);
            String openStatus = opened.path("status").asString();
            open.put("status", openStatus);
            return reverseResult(args, legs, OK.equals(openStatus) ? OK : UNKNOWN.equals(openStatus) ? UNKNOWN : PARTIAL,
                    opened.path("reason").asString(null));
        } catch (SimOrderRetry.UnknownOutcome e) {
            String cause = SimTradeClient.describe(e, messages, ctx.lang());
            String msg = prompts.get(ctx.lang(), "trader.reject.unknown",
                    Map.of("cause", cause.substring(0, Math.min(cause.length(), 200))));
            activeLeg.put("status", UNKNOWN).put("error", msg);
            return reverseResult(args, legs, UNKNOWN, msg);
        } catch (Exception e) {
            String msg = SimTradeClient.describe(e, messages, ctx.lang());
            msg = msg.substring(0, Math.min(msg.length(), 300));
            activeLeg.put("status", ERROR).put("error", msg);
            return reverseResult(args, legs, closed ? PARTIAL : ERROR, msg);
        }
    }

    /** 一次反手的完整开平仓回执。 */
    private String reverseResult(ObjectNode args, ObjectNode legs, String status, String error) {
        ObjectNode a = ActionTrail.action("reverse_position", args).put("status", status);
        a.set("result", legs);
        if (error != null) {
            a.put("error", error);
        }
        trail.record(a);
        String prefix = OK.equals(status) ? "" : replyPrefix(status);
        return prefix + MAPPER.writeValueAsString(a);
    }

    @Tool(name = "set_stop_loss")
    public String setStopLoss(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                              @ToolParam(description = "New stop-loss price") double stopLossPrice,
                              @ToolParam(description = "Why you move the stop now") String reason) {
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("stopLossPrice", stopLossPrice)
                .put("reason", reason);
        return onPosition("set_stop_loss", args, positionId,
                () -> reason == null || reason.isBlank() ? prompts.get(ctx.lang(), "trader.reject.stopReasonRequired") : null,
                false, (pos, _) -> moveStop(pos, BigDecimal.valueOf(stopLossPrice), reason, args));
    }

    private String moveStop(FuturesPositionDTO pos, BigDecimal newStop, String reason, ObjectNode args) {
        BigDecimal mark = markPrice.apply(pos.getSymbol());
        return switch (StopOrders.move(simTradeClient, simUserId, pos, newStop, mark, orderGroup(pos), false, trail::simReason)) {
            // 止损挂到现价另一侧，下一 tick 就是市价平仓
            case StopOrders.WrongSide _ -> trail.rejected("set_stop_loss", args, prompts.get(ctx.lang(), "trader.reject.stopWrongSide", Map.of(
                    "mark", mark.stripTrailingZeros().toPlainString(),
                    "rule", prompts.get(ctx.lang(), "LONG".equals(pos.getSide()) ? "trader.reject.stopRuleLong" : "trader.reject.stopRuleShort"),
                    "given", newStop.stripTrailingZeros().toPlainString())));
            case StopOrders.Moved m -> {
                reviseStop(pos, m.from(), newStop, syncedText(m.pending()), reason);
                yield trail.ok("set_stop_loss", args, stopReceipt(m.from(), m.pending()));
            }
            case StopOrders.PositionFailed f -> {
                String suffix = syncedText(f.pending()) + prompts.get(ctx.lang(), "trader.revise.positionUnconfirmed");
                reviseStop(pos, f.from(), newStop, suffix, reason);
                yield trail.fail("set_stop_loss", args, trail.simReason(f.cause()) + suffix);
            }
        };
    }

    /** 移止损记进修订史：原来的止损价（原来没设写"无"）→ 新的，后面接同组挂单改得怎样 */
    private void reviseStop(FuturesPositionDTO pos, BigDecimal from, BigDecimal to, String suffix, String reason) {
        revisePlan(pos.getSymbol(), pos.getSide(), prompts.get(ctx.lang(), "trader.revise.moveStop"),
                (from == null ? prompts.get(ctx.lang(), "trader.revise.none") : from.stripTrailingZeros().toPlainString())
                        + "→" + to.stripTrailingZeros().toPlainString() + suffix, reason);
    }

    @Tool(name = "set_take_profit")
    public String setTakeProfit(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                                @ToolParam(description = "The whole new set of take-profit rungs, each {price, percent}; an empty array removes them all") List<TargetRung> takeProfits,
                                @ToolParam(description = "Why you change the targets now") String reason) {
        List<TargetRung> rungs = takeProfits == null ? List.of() : takeProfits;
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("reason", reason);
        args.set("takeProfits", MAPPER.valueToTree(rungs));
        return onPosition("set_take_profit", args, positionId,
                () -> reason == null || reason.isBlank() ? prompts.get(ctx.lang(), "trader.reject.targetReasonRequired")
                        : TradeGuard.validateTargets(rungs, prompts, ctx.lang()),
                false, (pos, _) -> moveTargets(pos, rungs, reason, args));
    }

    private String moveTargets(FuturesPositionDTO pos, List<TargetRung> rungs, String reason, ObjectNode args) {
        String partial = "";
        try {
            String invalid;
            boolean isLong = "LONG".equals(pos.getSide());
            if (!rungs.isEmpty()) {
                // 哪一档站到现价另一侧都是秒触发，等于换了个名字的市价平仓
                BigDecimal mark = markPrice.apply(pos.getSymbol());
                for (TargetRung rung : rungs) {
                    if (isLong ? rung.price().compareTo(mark) <= 0 : rung.price().compareTo(mark) >= 0) {
                        return trail.rejected("set_take_profit", args, prompts.get(ctx.lang(), "trader.reject.targetWrongSide", Map.of(
                                "mark", mark.stripTrailingZeros().toPlainString(),
                                "rule", prompts.get(ctx.lang(), isLong ? "trader.reject.targetRuleLong" : "trader.reject.targetRuleShort"),
                                "given", rung.price().stripTrailingZeros().toPlainString())));
                    }
                }
                invalid = TradeGuard.targetQuantities(rungs, pos.getQuantity(), pos.getSymbol(), prompts, ctx.lang());
                if (invalid != null) {
                    return trail.rejected("set_take_profit", args, invalid);
                }
            }
            // 同组还挂着的档：每档按自己的数量折，哪一档折不够步长就整体拒，一张单都不动
            List<FuturesOrderResponse> pending = PendingProtection.orders(simTradeClient, simUserId,
                    pos.getSymbol(), pos.getSide(), orderGroup(pos));
            for (FuturesOrderResponse order : pending) {
                invalid = TradeGuard.targetQuantities(rungs, order.getQuantity(), pos.getSymbol(), prompts, ctx.lang());
                if (invalid != null) {
                    return trail.rejected("set_take_profit", args, invalid);
                }
            }
            List<PendingProtection.Change> changes = new ArrayList<>();
            for (FuturesOrderResponse order : pending) {
                List<BigDecimal> quantities = TargetRung.quantities(rungs, order.getQuantity(), pos.getSymbol());
                List<FuturesOpenRequest.TakeProfit> targets = new ArrayList<>();
                for (int i = 0; i < rungs.size(); i++) {
                    FuturesOpenRequest.TakeProfit target = new FuturesOpenRequest.TakeProfit();
                    target.setPrice(rungs.get(i).price());
                    target.setQuantity(quantities.get(i));
                    targets.add(target);
                }
                FuturesOrderProtectionRequest protection = new FuturesOrderProtectionRequest();
                protection.setTakeProfits(targets);
                changes.add(PendingProtection.update(simTradeClient, simUserId, order, protection, order.getTakeProfits(),
                        trail::simReason));
            }
            // 挂单处理完，再读持仓现量折算止盈。
            if (PendingProtection.count(changes, PendingProtection.UPDATED) > 0) {
                partial = syncedText(changes) + prompts.get(ctx.lang(), "trader.revise.positionUnconfirmed");
            }
            FuturesPositionDTO current = findPosition(pos.getId());
            invalid = current == null ? prompts.get(ctx.lang(), "trader.reject.positionIdNotFound")
                    : TradeGuard.targetQuantities(rungs, current.getQuantity(), current.getSymbol(), prompts, ctx.lang());
            if (invalid != null) {
                return partial.isEmpty() ? trail.rejected("set_take_profit", args, invalid)
                        : targetPositionFailed(pos, rungs, reason, args, invalid, partial);
            }
            List<BigDecimal> rungQty = TargetRung.quantities(rungs, current.getQuantity(), current.getSymbol());
            List<FuturesTakeProfitRequest.TakeProfitItem> items = new ArrayList<>();
            for (int i = 0; i < rungQty.size(); i++) {
                FuturesTakeProfitRequest.TakeProfitItem item = new FuturesTakeProfitRequest.TakeProfitItem();
                item.setPrice(rungs.get(i).price());
                item.setQuantity(rungQty.get(i));
                items.add(item);
            }
            FuturesTakeProfitRequest req = new FuturesTakeProfitRequest();
            req.setPositionId(pos.getId());
            req.setTakeProfits(items);
            simTradeClient.setTakeProfit(simUserId, req);
            revisePlan(pos.getSymbol(), pos.getSide(), prompts.get(ctx.lang(), "trader.revise.moveTarget"),
                    targetsText(TargetRung.of(current)) + "→" + targetsText(rungs) + syncedText(changes), reason);
            return trail.ok("set_take_profit", args, protectionReceipt(changes));
        } catch (Exception e) {
            return partial.isEmpty() ? trail.fail("set_take_profit", args, e)
                    : targetPositionFailed(pos, rungs, reason, args, trail.simReason(e), partial);
        }
    }

    /** 同组挂单改了、仓位那步没成：记修订，按失败回，都带上挂单改了几档 */
    private String targetPositionFailed(FuturesPositionDTO pos, List<TargetRung> rungs, String reason, ObjectNode args,
                                        String cause, String partial) {
        revisePlan(pos.getSymbol(), pos.getSide(), prompts.get(ctx.lang(), "trader.revise.moveTarget"),
                targetsText(rungs) + partial, reason);
        return trail.fail("set_take_profit", args, cause + partial);
    }

    private String orderGroup(FuturesPositionDTO pos) {
        AiTraderPlan plan = planStore.liveFor(ctx.traderId(), ctx.roundNo(), pos.getSymbol(), pos.getSide());
        return plan == null ? null : plan.getOrderGroup();
    }

    private String syncedText(List<PendingProtection.Change> changes) {
        return PendingProtection.summary(changes, prompts, ctx.lang());
    }

    private static String protectionReceipt(List<PendingProtection.Change> changes) {
        ObjectNode receipt = MAPPER.createObjectNode().put("ok", true);
        receipt.set("pending", MAPPER.valueToTree(changes));
        return MAPPER.writeValueAsString(receipt);
    }

    /** 移止损的回执：原来的止损价（原来没设为 null），和同组挂单改得怎样 */
    private static String stopReceipt(BigDecimal from, List<PendingProtection.Change> changes) {
        ObjectNode receipt = MAPPER.createObjectNode().put("ok", true).put("from", from);
        receipt.set("pending", MAPPER.valueToTree(changes));
        return MAPPER.writeValueAsString(receipt);
    }

    /** 修订史里的止盈档写法；一档没有写"无" */
    private String targetsText(List<TargetRung> rungs) {
        return rungs.isEmpty() ? prompts.get(ctx.lang(), "trader.revise.none") : TargetRung.text(rungs);
    }

    @Tool(name = "write_plan")
    public String writePlan(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                            @ToolParam(description = "Thesis label: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
                            @ToolParam(description = "One sentence citing concrete data behind holding this position") String signalsUsed,
                            @ToolParam(description = "The condition under which this thesis is wrong") String invalidationCondition,
                            @ToolParam(description = MARKET_STATE_DESC) String marketState,
                            @ToolParam(description = MARKET_VIEW_DESC) String marketView,
                            @ToolParam(description = "What the position's current take-profit orders are based on; required when it has any", required = false) String targetBasis) {
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("playType", playType)
                .put("signalsUsed", signalsUsed)
                .put("invalidationCondition", invalidationCondition)
                .put("marketState", marketState)
                .put("marketView", marketView)
                .put("targetBasis", targetBasis);
        return acting("write_plan", args, () -> filePlan(positionId, playType, signalsUsed, invalidationCondition,
                marketState, marketView, targetBasis, args));
    }

    private String filePlan(long positionId, String playType, String signalsUsed, String invalidationCondition,
                            String marketState, String marketView, String targetBasis, ObjectNode args) {
        try {
            FuturesPositionDTO pos = findPosition(positionId);
            if (pos == null) {
                return trail.rejected("write_plan", args, prompts.get(ctx.lang(), "trader.reject.positionIdNotFound"));
            }
            String other = ctx.otherSymbol(pos.getSymbol(), prompts);
            if (other != null) {
                return trail.rejected("write_plan", args, other);
            }
            if (planStore.liveFor(ctx.traderId(), ctx.roundNo(), pos.getSymbol(), pos.getSide()) != null) {
                return trail.rejected("write_plan", args,
                        prompts.get(ctx.lang(), "trader.reject.planAlreadyExists"));
            }
            if (playType == null || !TradeGuard.PLAY_TYPES.contains(playType)) {
                return trail.rejected("write_plan", args, prompts.get(ctx.lang(), "trader.guard.playTypeInvalid",
                        Map.of("types", TradeGuard.PLAY_TYPES)));
            }
            if (invalidationCondition == null || invalidationCondition.isBlank()) {
                return trail.rejected("write_plan", args,
                        prompts.get(ctx.lang(), "trader.guard.invalidationRequired"));
            }
            // 止损和止盈档都抄仓位现挂的单
            List<TargetRung> targets = TargetRung.of(pos);
            String read = TradeGuard.validateMarketRead(marketState, marketView, targetBasis, !targets.isEmpty(),
                    prompts, ctx.lang());
            if (read != null) {
                return trail.rejected("write_plan", args, read);
            }
            AiTraderPlan plan = new AiTraderPlan();
            plan.setTraderId(ctx.traderId());
            plan.setRoundNo(ctx.roundNo());
            plan.setSymbol(pos.getSymbol());
            plan.setSide(pos.getSide());
            plan.setPlayType(playType);
            plan.setSignalsUsed(signalsUsed);
            plan.setInvalidationCondition(invalidationCondition);
            plan.setMarketState(marketState);
            plan.setMarketView(marketView);
            plan.setTargetBasis(targets.isEmpty() ? null : targetBasis);
            plan.setEntryPrice(pos.getEntryPrice());
            plan.setStopLossPrice(StopOrders.tightest(pos));
            plan.setTakeProfitsJson(TargetRung.toJson(targets));
            // 补立也盖仓位id：入参已经 findPosition 对 sim 校验过，不是模型凭空抄的
            plan.setPositionId(pos.getId());
            // 持有时长按仓位真实开仓时间算，不是补立时刻——补立不能"清零仓龄"
            plan.setOpenedWakeTime(pos.getCreatedAt() != null ? DbTime.msOf(pos.getCreatedAt()) : ctx.wakeTime());
            TraderPlanStore.appendRevision(plan, System.currentTimeMillis(), prompts.get(ctx.lang(), "trader.revise.fileNew"),
                    prompts.get(ctx.lang(), "trader.revise.fileNewNote"), signalsUsed);
            // 前置校验已确认无计划，补立就是新立
            planStore.open(plan, simUserId, ctx.lang());
            return trail.ok("write_plan", args, "{\"ok\":true}");
        } catch (Exception e) {
            return trail.fail("write_plan", args, e);
        }
    }

    /**
     * 账户当前占位快照：已成交持仓 + 未成交挂单。
     * 每次开仓都现查——一轮里模型可能连开几笔，用唤醒开头的快照会算漏。
     * 挂单必须计入：只数持仓的话，先挂三个不同币的限价单就绕过了单仓限制。
     */
    record Account(List<FuturesPositionDTO> positions, List<FuturesOrderResponse> pending) {
        List<TradeGuard.PosSnap> snaps() {
            List<TradeGuard.PosSnap> out = new ArrayList<>();
            positions.forEach(p ->
                    out.add(new TradeGuard.PosSnap(p.getSymbol(), p.getSide(), p.getLeverage(), true, BigDecimal.ZERO)));
            for (FuturesOrderResponse o : pending) {
                // orderSide 形如 OPEN_LONG / CLOSE_LONG：只有开仓挂单才占坑，平仓挂单是在减仓
                String s = o.getOrderSide();
                if (s == null || !s.startsWith("OPEN_")) {
                    continue;
                }
                out.add(new TradeGuard.PosSnap(o.getSymbol(), s.substring("OPEN_".length()), o.getLeverage(), false,
                        o.getQuantity().multiply(o.getLimitPrice()).divide(BigDecimal.valueOf(o.getLeverage()), 8, RoundingMode.HALF_UP)));
            }
            return out;
        }

        /** 按仓位编号找持仓，没有给 null */
        FuturesPositionDTO position(long positionId) {
            return positions.stream().filter(p -> p.getId() != null && p.getId() == positionId).findFirst().orElse(null);
        }

        /** 同币同向的已成交仓位＝本次开仓是加仓（sim 会并入这一仓） */
        FuturesPositionDTO sameSide(String symbol, String side) {
            return positions.stream()
                    .filter(p -> p.getSymbol().equals(symbol) && p.getSide().equals(side))
                    .findFirst().orElse(null);
        }

        /** 同币同向还挂着的开仓单 */
        List<FuturesOrderResponse> pendingOpens(String symbol, String side) {
            return pending.stream()
                    .filter(o -> symbol.equals(o.getSymbol()) && ("OPEN_" + side).equals(o.getOrderSide())).toList();
        }
    }

    private Account account() {
        return new Account(simTradeClient.getAllPositions(simUserId),
                simTradeClient.getPendingOrders(simUserId, null));
    }

    /** 按 positionId 从 sim 现查持仓（工具间不共享缓存——sim 是唯一事实源）。 */
    private FuturesPositionDTO findPosition(long positionId) {
        return simTradeClient.getAllPositions(simUserId).stream()
                .filter(p -> p.getId() != null && p.getId() == positionId)
                .findFirst().orElse(null);
    }

    /**
     * 移止损/移止盈/平仓的留痕：按币向找存活计划，这是唤醒中唯一可靠的找法
     * （本轮内成交的限价仓要到下轮开头才绑上 id）。没有计划（旧仓）不强求，write_plan 是补救路径。
     * 交易已成交，留痕失败只记日志不回错——回错会诱导模型再做一次。
     */
    private void revisePlan(String symbol, String side, String type, String change, String reason) {
        try {
            AiTraderPlan plan = planStore.liveFor(ctx.traderId(), ctx.roundNo(), symbol, side);
            if (plan != null) {
                planStore.revise(plan, System.currentTimeMillis(), type, change, reason);
            }
        } catch (Exception e) {
            log.warn("[TradeTools] 修订落库失败 traderId={} {} msg={}", ctx.traderId(), symbol, e.getMessage());
        }
    }

    @Tool(name = "cancel_order")
    public String cancelOrder(@ToolParam(description = "One or more order ids from the [Account] block's pendingOrders in your opening message (or get_account)") List<Long> orderIds,
                              @ToolParam(description = "Why these pending orders should be cancelled") String reason) {
        ObjectNode args = MAPPER.createObjectNode().put("reason", reason);
        args.set("orderIds", MAPPER.valueToTree(orderIds));
        return acting("cancel_order", args, () -> cancel(orderIds, reason, args));
    }

    private String cancel(List<Long> orderIds, String reason, ObjectNode args) {
        if (ctx.expired()) {
            return trail.expired("cancel_order", args);
        }
        if (reason == null || reason.isBlank()) {
            return trail.rejected("cancel_order", args, prompts.get(ctx.lang(), "trader.reject.cancelReasonRequired"));
        }
        if (orderIds == null || orderIds.isEmpty()) {
            return trail.rejected("cancel_order", args, prompts.get(ctx.lang(), "trader.reject.orderIdsRequired"));
        }
        ObjectNode receipt = MAPPER.createObjectNode();
        ArrayNode orders = receipt.putArray("orders");
        List<FuturesOrderResponse> cancelled = new ArrayList<>();
        List<String> failures = new ArrayList<>();
        // 先认一遍这几张单各是哪个币的：不归这一轮管的币、上次查看之后变了的币，它的单这次不撤。一个币只比一次
        Account acct;
        try {
            acct = account();
        } catch (Exception e) {
            return trail.fail("cancel_order", args, e);
        }
        Map<Long, String> symbolOf = new HashMap<>();
        acct.pending().forEach(o -> symbolOf.put(o.getOrderId(), o.getSymbol()));
        Map<String, String> blockedOn = new HashMap<>();
        int held = 0;
        for (long orderId : new LinkedHashSet<>(orderIds)) {
            ObjectNode row = orders.addObject().put("orderId", orderId);
            String symbol = symbolOf.get(orderId);
            if (symbol != null && !blockedOn.containsKey(symbol)) {
                blockedOn.put(symbol, blocked("cancel_order", symbol, false, acct));
            }
            String blocked = symbol == null ? null : blockedOn.get(symbol);
            if (blocked != null) {
                row.put("status", "failed").put("reason", blocked);
                failures.add("#" + orderId + " " + blocked);
                held++;
                continue;
            }
            try {
                FuturesOrderResponse response = simTradeClient.cancelOrder(simUserId, orderId);
                cancelled.add(response);
                row.put("symbol", response.getSymbol()).put("orderSide", response.getOrderSide())
                        .put("limitPrice", response.getLimitPrice()).put("quantity", response.getQuantity())
                        .put("status", "cancelled");
            } catch (Exception e) {
                String message = trail.simReason(e);
                row.put("status", "failed").put("reason", message);
                failures.add("#" + orderId + " " + message);
            }
        }
        if (!cancelled.isEmpty()) {
            try {
                planStore.cancelEntries(ctx.traderId(), ctx.roundNo(), cancelled, reason, System.currentTimeMillis(), ctx.lang());
            } catch (Exception e) {
                log.warn("[TradeTools] 撤单标档失败 traderId={}", ctx.traderId(), e);
            }
        }
        if (failures.isEmpty()) {
            return trail.ok("cancel_order", args, receipt);
        }
        String error = String.join(" / ", failures);
        // 一张都没发给 sim：全是被拦下的，按拒绝回，模型看过说明可以重新提交
        if (held == failures.size()) {
            return trail.rejected("cancel_order", args, error);
        }
        if (cancelled.isEmpty()) {
            return trail.fail("cancel_order", args, error);
        }
        trail.record(ActionTrail.action("cancel_order", args).put("status", PARTIAL).put("error", error).set("result", receipt));
        return replyPrefix(PARTIAL) + MAPPER.writeValueAsString(receipt);
    }

    @Tool(name = "set_watch")
    public String setWatch(@ToolParam(description = "Symbol whose price or candle these conditions watch, e.g. BTCUSDT") String symbol,
                           @ToolParam(description = "The whole new list for this symbol (at most one upward, one downward, one AT_TIME); an empty array clears it") List<WatchSpec> watches,
                           @ToolParam(required = false, description = "The tradable symbol these conditions are set for: a hit wakes the round that handles that symbol. Leave it out when it is the watched symbol itself") String forSymbol) {
        ObjectNode args = MAPPER.createObjectNode().put("symbol", symbol);
        args.set("watches", MAPPER.valueToTree(watches));
        if (forSymbol != null && !forSymbol.isBlank()) {
            args.put("forSymbol", forSymbol);
        }
        return acting("set_watch", args, () -> arm(symbol, watches, forSymbol, args));
    }

    private String arm(String symbol, List<WatchSpec> watches, String forSymbol, ObjectNode args) {
        if (ctx.expired()) {
            return trail.expired("set_watch", args);
        }
        if (symbol == null || !watchSymbols.contains(symbol)) {
            return trail.rejected("set_watch", args, prompts.get(ctx.lang(), "trader.guard.watchSymbolInvalid",
                    Map.of("symbols", new TreeSet<>(watchSymbols))));
        }
        // 为哪个币布的：写明了用写明的；没写，单币轮就是这一轮的币，整盘轮就是被盯的币自己
        String owner = forSymbol != null && !forSymbol.isBlank() ? forSymbol
                : ctx.onlySymbol() != null ? ctx.onlySymbol() : symbol;
        if (!symbolWhitelist.contains(owner)) {
            return trail.rejected("set_watch", args, prompts.get(ctx.lang(), "trader.guard.watchForInvalid",
                    Map.of("given", owner, "whitelist", new TreeSet<>(symbolWhitelist))));
        }
        String other = ctx.otherSymbol(owner, prompts);
        if (other != null) {
            return trail.rejected("set_watch", args, other);
        }
        if (watches == null) {
            return trail.rejected("set_watch", args, prompts.get(ctx.lang(), "trader.guard.watchListRequired"));
        }
        try {
            // 现价只有 TOUCH 条件要用，清空或只布收盘/时刻条件不碰行情接口
            BigDecimal mark = watches.stream().anyMatch(s -> s.kind() != null && s.kind().startsWith("TOUCH_"))
                    ? markPrice.apply(symbol) : null;
            String reason = TradeGuard.validateWatch(watches, mark, System.currentTimeMillis(), prompts, ctx.lang());
            if (reason != null) {
                return trail.rejected("set_watch", args, reason);
            }
            // 预案动作对着账户查一遍，落库时带上那个仓位 / 挂单的币和方向
            Account acct = account();
            List<String> presets = new ArrayList<>();
            for (WatchSpec s : watches) {
                if (s.action() == null) {
                    presets.add(null);
                    continue;
                }
                ObjectNode action = MAPPER.valueToTree(s.action());
                reason = bindAction(s.action(), acct, action);
                if (reason != null) {
                    return trail.rejected("set_watch", args, reason);
                }
                presets.add(MAPPER.writeValueAsString(action));
            }
            String changed = changedSince("set_watch", owner, false, acct);
            if (changed != null) {
                return trail.rejected("set_watch", args, changed);
            }
            watchStore.replace(ctx.traderId(), ctx.roundNo(), owner, symbol, watches, presets, ctx.wakeTime());
            return trail.ok("set_watch", args, "{\"ok\":true,\"armed\":" + watches.size() + "}");
        } catch (Exception e) {
            return trail.fail("set_watch", args, e);
        }
    }

    /**
     * 预案动作指的仓位 / 挂单得在账户里，移止损的新价不能比现挂的松；查到了把币和方向写进 stored。
     * 通过返回 null，否则是拒因。新止损站在现价哪一侧到命中那一刻才知道，这里不查
     */
    private String bindAction(WatchAction a, Account acct, ObjectNode stored) {
        if (AiTraderWatch.ACTION_CANCEL_ORDER.equals(a.type())) {
            FuturesOrderResponse order = acct.pending().stream()
                    .filter(o -> a.orderId().equals(o.getOrderId())).findFirst().orElse(null);
            if (order == null) {
                return prompts.get(ctx.lang(), "trader.reject.orderIdNotFound");
            }
            stored.put("symbol", order.getSymbol()).put("side", order.getOrderSide());
            return ctx.otherSymbol(order.getSymbol(), prompts);
        }
        FuturesPositionDTO pos = acct.positions().stream()
                .filter(p -> a.positionId().equals(p.getId())).findFirst().orElse(null);
        if (pos == null) {
            return prompts.get(ctx.lang(), "trader.reject.positionIdNotFound");
        }
        String other = ctx.otherSymbol(pos.getSymbol(), prompts);
        if (other != null) {
            return other;
        }
        if (AiTraderWatch.ACTION_MOVE_STOP.equals(a.type())) {
            BigDecimal tightest = StopOrders.tightest(pos);
            boolean isLong = "LONG".equals(pos.getSide());
            if (tightest != null && (isLong ? a.stopLossPrice().compareTo(tightest) < 0
                    : a.stopLossPrice().compareTo(tightest) > 0)) {
                return prompts.get(ctx.lang(), "trader.reject.stopOnlyTighter",
                        Map.of("current", tightest.stripTrailingZeros().toPlainString()));
            }
        }
        stored.put("symbol", pos.getSymbol()).put("side", pos.getSide());
        return null;
    }

    private static ObjectNode openArgs(TradeGuard.OpenReq req) {
        ObjectNode args = MAPPER.createObjectNode()
                .put("symbol", req.symbol())
                .put("side", req.side())
                .put("leverage", req.leverage())
                .put("stopLossPrice", req.stopLossPrice());
        args.set("entries", MAPPER.valueToTree(req.entries()));
        args.set("takeProfits", MAPPER.valueToTree(req.takeProfits()));
        return args
                .put("playType", req.playType())
                .put("signalsUsed", req.signalsUsed())
                .put("invalidationCondition", req.invalidationCondition())
                .put("marketState", req.marketState())
                .put("marketView", req.marketView())
                .put("targetBasis", req.targetBasis());
    }
}
