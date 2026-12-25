package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.dto.FuturesCloseRequest;
import com.mawai.wiibcommon.dto.FuturesOpenRequest;
import com.mawai.wiibcommon.dto.FuturesOrderProtectionRequest;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.dto.FuturesTakeProfitRequest;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.SGT;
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
import java.util.function.UnaryOperator;

import static com.mawai.wiibagent.trader.trade.GuardWords.GUARD;
import static com.mawai.wiibagent.trader.trade.PlanWords.PLAN;
import static com.mawai.wiibagent.trader.trade.RejectWords.REJECT;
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
     * onlySymbol＝单币轮只能动的那个币，对别的币的交易和盯盘动作一律拒；整盘轮为 null。
     */
    public record WakeCtx(long traderId, int roundNo, String interval, long wakeTime, long deadlineMs,
                          TraderRiskConfig risk, String onlySymbol) {

        /** 本轮预算已耗尽：唤醒回路那边正在超时作废，这时候再下单就是给下一轮留没人认领的仓位。 */
        boolean expired() {
            return System.currentTimeMillis() > deadlineMs;
        }

        /** 单币轮只能动自己那个币：这个币不归这一轮管就给拒因，归这一轮管返回 null */
        String otherSymbol(String symbol) {
            return onlySymbol == null || onlySymbol.equals(symbol) ? null
                    : REJECT.otherSymbol(onlySymbol, String.valueOf(symbol));
        }
    }

    /** 改账户状态的工具名：同一批 tool_call 里有它们就整批串行，不和别的调用交错（ReactLoop.serialTools） */
    public static final Set<String> SERIAL_TOOLS = Set.of(
            "open_position", "close_position", "reverse_position", "set_stop_loss", "set_take_profit", "write_plan", "cancel_order", "set_watch");

    /** 开仓、反手、补计划三个工具共用的两项参数说明 */
    private static final String MARKET_STATE_DESC = "Your judgement of the market right now: TRENDING (trending: moving one way), RANGING (ranging: going back and forth) or UNSURE (unsure: cannot tell)";
    private static final String MARKET_VIEW_DESC = "Your view of the market right now, in your own words";
    /** 开仓、反手共用 */
    private static final String OFF_PLAN_DESC = "Where this trade does not match the waiting line you last wrote or the view you wrote this round (what you waited for has not arrived, the waiting line did not mention this trade, or the play or the targets do not fit the view) and why you still take it; just the word none when everything matches";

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
    /** sim 那侧的拒因按错误码在这儿成文（余额不足/止损价非法等），跟 trader 委托人的语言 */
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
                      MessageCatalog messages, EntryContext entryContext,
                      BooleanSupplier openingAllowed, UnaryOperator<String> dir4h, AccountGate gate,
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
        this.messages = messages;
        this.opener = new PositionOpener(simTradeClient, simUserId, symbolWhitelist, planStore, ctx,
                messages, entryContext, dir4h);
        this.openingAllowed = openingAllowed;
        this.trail = new ActionTrail(simUserId, messages);
        this.shadowTool = new ShadowTool(symbolWhitelist, markPrice, ctx, shadows, trail);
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
                    String line = REJECT.changedLine(
                            ctx.onlySymbol() == null ? REJECT.roundBook() : REJECT.roundSingle(ctx.onlySymbol()),
                            SGT.shortFormat(System.currentTimeMillis()),
                            action.length() > 200 ? action.substring(0, 200) + "…" : action);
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
            notices.add(REJECT.changed(tool, symbol, changedBy(symbol, false), before.text(), now.text()));
            seen.lookCoin(symbol, acct.positions(), acct.pending(), armed, gate.lastNo());
        }
        if (opening && !othersBefore.equals(othersNow)) {
            notices.add(REJECT.othersChanged(tool, changedBy(symbol, true), othersBefore, othersNow));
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
        String other = ctx.otherSymbol(symbol);
        if (other != null) {
            return other;
        }
        if (opening && !openingAllowed.getAsBoolean()) {
            return REJECT.openingStage();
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
                    return trail.rejected(tool, args, REJECT.positionIdNotFound());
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
        return lines.isEmpty() ? "" : REJECT.changedBy(String.join(REJECT.changeSep(), lines));
    }

    // 只客观说"返回什么"，不下行为指令：系统提示词明说账户状态每轮已注入，这里再写"每次都查"就是两条强指令打架
    @Tool(name = "get_account")
    @Text(zh = """
            获取你的完整账户状态：权益、available（扣掉持仓保证金和挂单占用后，还能用来下新单的额度）、钱包余额、
            在场持仓（含 id、方向、数量、开仓价、杠杆、未实现盈亏、强平价、当前止损/止盈各档的价和数量：数量按仓位现量由先触发的那一档摊起，摊不到的档不列）、未成交限价单，
            和还在盯的盯盘条件（盯哪个币的价格、为哪个币布的、条件、备注，带了预案的还有命中后平台会做的动作 action，标了证伪线的带 falsifies）。
            止损全被打掉亏权益的百分之几（按开仓价算，不含手续费，负数是已锁住的利润）：lossAtStopPctOfEquity 是单个仓位或挂单的，
            lossAtAllStopsPctOfEquity 是全部持仓合计，lossIfPendingFillPctOfEquity 是挂单全成交再全止损另外多亏的。
            这份状态每轮已注入开场白的【当前账户】和各币的【你的承诺】。""",
          en = """
            Get your full account state: equity, available (what is still free for new orders after
            position margin and pending-order reservations), wallet balance, open positions (with id,
            side, quantity, entry price, leverage, unrealized PnL, liquidation price, and each current
            stop-loss / take-profit rung's price and quantity: the quantity is what the rung would close on the
            position's current size, allocated starting with the rung that fires first, and a rung with nothing
            left for it is not listed), pending limit orders, and the watch conditions still armed (whose
            price is watched, which symbol it was set for, the condition, the note, for one with a standing
            order the action the platform takes when it hits, and falsifies on one flagged as a falsification line).
            Loss as a % of equity if the stops fire (from the entry price, fees not included, negative = profit
            already locked in): lossAtStopPctOfEquity for one position or pending order, lossAtAllStopsPctOfEquity for
            all positions together, lossIfPendingFillPctOfEquity = the extra loss if every pending order fills and is
            then stopped out. This same state is
            already injected into your opening message every round (the [Account] block and each symbol's
            [Your commitments]).""")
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
            // 各档数量按仓位现量摊过，和开场白【当前账户】里的同一个口径
            row.set("stopLosses", protections(StopOrders.effective(p)));
            row.set("takeProfits", protections(StopOrders.effectiveTargets(p)));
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
    @Text(zh = """
            按 entries 一次安排 1–5 档入场（全仓模式），每档 {quantity, limitPrice}。
            市价档省略 limitPrice，每次最多一档（平台规则）；先下挂着等的限价档，最后下当场成交的档（市价档、挂上就成交的限价档）。
            限价须在标记价 ±5% 内（平台规则）；做多高于、做空低于标记价的限价，盘口里限价以内的量够整笔成交就下单当场按盘口成交、收 taker 手续费，
            不够就整笔按限价挂着，之后按限价成交、收 maker 手续费。sim 只看盘口前 20 档：前 20 档都在限价以内、量还不够的，剩下的按第 20 档的价当场成交。
            每档各自满足数量步长与最小名义额。
            杠杆必须落在委托人配置区间内，并与该币已有仓位或挂单一致。没有同向成交仓位时，
            本次各档与同向挂单的保证金合计不得超过委托人设的权益占比上限；已有成交仓位的加仓豁免。
            按已有同向仓位、同向挂单和本次各档的合计名义额预检杠杆分档，成交时 sim 仍会复检。
            stopLossPrice 必填（平台规则），且在本次所有入场价外侧。takeProfits 可选，最多 3 档 {price, percent}（平台规则），
            须在所有入场价的有利一侧，占比合计不超过 100；每个入场档分出的止盈数量都要够步长。
            不传 takeProfits 就不挂止盈。playType：BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER。
            signalsUsed 引用具体数据，别的币上已经拿着同方向仓位的，写明和那几笔是不是同一个判断；invalidationCondition 写这个论点错了的条件。
            marketState 是你对现在行情的判断：TRENDING 单边、RANGING 震荡、UNSURE 说不准；marketView 是你对现在行情的看法；
            设了 takeProfits 的，targetBasis 写这些目标价的依据。
            offPlan 必填（平台规则，只查写没写）：拿这笔对你上次写的等待和这一轮写的看法（方向、行情、区间），写哪里对不上、为什么还做——
            等的还没到，上次的等待里没提过这一笔，或者打法、目标和这一轮的看法对不上；单子就挂在等的那个价上的，算对得上。
            都对得上就只写一个「无」字。开场白里只给回前 100 字。
            各档、止损、目标、论点和这几项判断统一写入计划。回执逐档报结果：只成了一部分的以 PARTIAL: 开头，已成交的档留着；
            有档结果未知的以 UNKNOWN: 开头，先 get_account 核对，不要直接重下；整批被拒时，已挂上的档会撤回，返回 ERROR 和原因。
            facts.batch 是本次情景估算，按提交的全部档算（被拒、没下的档也在内）：数量、加权均价、名义额、往返手续费、
            止损距离（stopDistancePct 是 %；stopDistanceAtr 是心跳周期 ATR14 的倍数；心跳不是 4h 的另给 stopDistanceAtrOf4h，4h ATR14 的倍数）、
            止损处损失（lossAtStop，含往返手续费）及它占权益的百分比（riskPctOfEquity）；设了目标再给目标收益
            （gainAtTargets：只算止盈档盖住的那部分仓位，已扣整笔的往返手续费）和盈亏比（rewardRiskAfterFees＝gainAtTargets ÷ lossAtStop）。
            facts.sameSide 是这个币这个方向合计：下单前已有的仓位和挂单按现挂止损、加上本次留下的各档，全部被止损打掉的价差亏损（lossAtStops）
            和它占权益的百分比（riskPctOfEquity），不含手续费。
            止损处损失按止损价算，不含出场滑点。""",
          en = """
            Open a futures position (cross margin) using entries: 1–5 rungs
            {quantity, limitPrice}. Omit limitPrice for a market rung; at most one market rung per call (platform rule).
            Limit rungs that will stay pending go first; rungs that fill at once (the market rung, limits that fill when placed) go last.
            Limits must be within 5% of mark (platform rule); a LONG limit above mark or a SHORT
            limit below mark fills the moment it is placed, against the order book, paying the taker fee, when the
            book within the limit can fill the whole quantity; otherwise the whole order stays pending at the limit and later
            fills at the limit price, paying the maker fee. The simulator reads the top 20 book levels only: when all 20
            are within the limit and still do not cover the quantity, the rest fills at once at the 20th level's price.
            Each rung must meet quantity steps and minimum notional. Leverage must be inside your owner's
            range and match any position or pending order you already have on the same symbol. When you hold no filled
            position on this symbol and side, the margin of this batch plus that of same-side pending orders on the symbol must
            stay within your owner's cap on margin as a share of equity; adding to a filled position is exempt. Leverage tiers
            are prechecked on the total notional of the same-side position, same-side pending orders and this batch, and
            rechecked by the simulator at fill time.
            stopLossPrice is required (platform rule), beyond every entry price (LONG: below all of them; SHORT: above all of
            them). Optional takeProfits: up to 3 {price, percent} rungs (platform rule) on the favorable side of every entry,
            percents sum to at most 100; quantities must meet the step for each entry. Omit takeProfits to place no take-profit.
            playType: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER.
            signalsUsed cites concrete data and, when you already hold the same side on another symbol, says whether
            this is the same judgement as those; invalidationCondition is the condition under which this thesis is
            wrong. marketState is your judgement of the market right now: TRENDING (trending: moving
            one way), RANGING (ranging: going back and forth) or UNSURE (unsure: cannot tell); marketView is your view
            of the market right now; with takeProfits set, targetBasis says what the targets are based on.
            offPlan is required (platform rule; only whether it is written is checked): set this trade against the waiting
            line you last wrote and the view you wrote this round (direction, market type, range), and write where it does
            not match and why you still take it - what you waited for has not arrived, that waiting line did not mention
            this trade, or the play or the targets do not fit this round's view; a pending order at the very price you
            were waiting for does match. Write just the word none when everything matches. Opening messages give back only
            its first 240 characters.
            Entries, stop, targets, thesis and these judgements are recorded in one plan.
            The receipt lists each rung. If only part of the batch went through, the reply starts with
            PARTIAL: and the rungs that filled stay. If a rung's outcome is unknown it starts with UNKNOWN: —
            reconcile with get_account before resubmitting. If the whole batch is refused, rungs already
            pending are withdrawn and the reply is an ERROR with the reason. facts.batch is a scenario estimate for this
            call over every rung submitted (rungs refused or not attempted included): quantity, weighted entry, notional,
            round-trip fees, stop distance (stopDistancePct in %; stopDistanceAtr in multiples of the ATR14 of your
            heartbeat interval; when that is not 4h, also stopDistanceAtrOf4h in multiples of the 4h ATR14), loss at stop
            (lossAtStop, round-trip fees included) and its share of equity (riskPctOfEquity); when take-profits are set, also
            the gain at the targets (gainAtTargets: only the part of the position the rungs cover, with the whole batch's
            round-trip fees taken off) and reward/risk (rewardRiskAfterFees = gainAtTargets ÷ lossAtStop).
            facts.sameSide is the total for this symbol and direction:
            the positions and pending orders already there at their current stops plus the rungs this call left in place,
            the price-difference loss if every one of those stops fires (lossAtStops) and its share of equity
            (riskPctOfEquity), fees not included. Losses at stop use the stop price, excluding exit slippage.""")
    public String openPosition(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                               @ToolParam(description = "LONG or SHORT") String side,
                               @ToolParam(description = "1–5 entry rungs {quantity, limitPrice}; omit limitPrice for market, at most one market rung") List<EntryRung> entries,
                               @ToolParam(description = "Leverage; must land inside the range your owner configured (see system prompt)") int leverage,
                               // 必须是包装类型：primitive 漏传会被绑成 0.0，护栏的 null 检查就成了摆设，
                               // LONG 的方向校验「0 >= 入场价」为假直接放行——裸多单就是这么开出去的
                               @ToolParam(description = "Stop-loss price, REQUIRED") Double stopLossPrice,
                               @ToolParam(description = "Take-profit rungs, optional: up to 3, each {price, percent}; they are recorded as the plan's targets", required = false) List<TargetRung> takeProfits,
                               @ToolParam(description = "Thesis tag: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
                               @ToolParam(description = "One sentence citing concrete data behind this trade; when you already hold the same side on another symbol, also whether it is the same judgement") String signalsUsed,
                               @ToolParam(description = "The condition under which this thesis is wrong") String invalidationCondition,
                               @ToolParam(description = MARKET_STATE_DESC) String marketState,
                               @ToolParam(description = MARKET_VIEW_DESC) String marketView,
                               @ToolParam(description = "What the take-profit targets are based on; required when takeProfits is set", required = false) String targetBasis,
                               @ToolParam(description = OFF_PLAN_DESC) String offPlan) {
        TradeGuard.OpenReq req = new TradeGuard.OpenReq(symbol, side, entries, leverage,
                stopLossPrice == null ? null : BigDecimal.valueOf(stopLossPrice),
                takeProfits == null ? List.of() : takeProfits,
                playType, signalsUsed, invalidationCondition, marketState, marketView, targetBasis, offPlan);
        ObjectNode argSummary = openArgs(req);
        return acting("open_position", argSummary, () -> {
            if (ctx.expired()) {
                return trail.expired("open_position", argSummary);
            }
            // 白名单挡在行情查询之前：模型重试时会丢参数（真实发生过），空 symbol 打到上游
            // 会拉回全市场 premiumIndex 数组炸掉解析，模型收到的就不是可修正的拒因了
            if (symbol == null || !symbolWhitelist.contains(symbol)) {
                return trail.rejected("open_position", argSummary,
                        REJECT.symbolNotWhitelisted(symbolWhitelist, String.valueOf(symbol)));
            }
            String other = ctx.otherSymbol(symbol);
            if (other != null) {
                return trail.rejected("open_position", argSummary, other);
            }
            if (!openingAllowed.getAsBoolean()) {
                return trail.rejected("open_position", argSummary, REJECT.openingStage());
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
    @Text(zh = """
            按 positionId（见开场白【当前账户】的持仓，或 get_account）市价平掉持仓的全部或一部分。
            quantity：要平的币数；传持仓全量即全平。reason：一句话说明为什么现在平，开场白里只给回前 100 字。
            全平时，平台一并撤掉这个币这个方向带组标识的未成交入场单；部分平仓、部分止盈不撤。
            部分平仓只减仓位数量，现挂的止盈、止损单不改：之后哪一档触发，按这一档挂单上的数量和仓位剩下的数量取小来平。
            例：仓位 1.0、两档止盈各 0.5，平掉 0.5 之后，近的那一档一到就把剩下的 0.5 全平，远的那一档轮不到。set_take_profit 的各档占比按仓位当前数量折算。
            回执里 realizedPnl 是这次平掉的数量按成交价算的价差盈亏，不含手续费；commission 是这次平仓的手续费，开仓时收过的手续费不在这张回执里。""",
          en = """
            Close (part of) an open position by positionId (from the [Account] block in your opening message, or get_account), at market price.
            quantity: coins to close; pass the full position quantity to close it entirely.
            reason: one sentence on why you are closing now; opening messages give back only its first 240 characters.
            A full close also cancels all unfilled grouped entry orders for this symbol and direction. Partial closes or partial take-profits leave them pending.
            A partial close only reduces the position's quantity and leaves its resting take-profit and stop-loss orders unchanged:
            when a rung fires later it closes the smaller of that order's quantity and what is left of the position.
            Example: position 1.0 with two take-profit rungs of 0.5 each; after closing 0.5, the nearer rung closes the remaining 0.5
            in full when it is reached and the farther rung never gets anything. set_take_profit works its percents out on the position's current quantity.
            In the receipt, realizedPnl is the price-difference PnL on the quantity closed, before fees; commission is this close's fee,
            and the fees charged when the position was opened are not in this receipt.""")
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
                revisePlan(pos.getSymbol(), pos.getSide(), PLAN.reviseClose(),
                        BigDecimal.valueOf(quantity).stripTrailingZeros().toPlainString(), reason);
                return trail.ok("close_position", args, resp);
            } catch (SimOrderRetry.UnknownOutcome e) {
                return trail.unknown("close_position", args, e);
            }
        });
    }

    @Tool(name = "reverse_position")
    @Text(zh = """
            按 positionId 市价全平旧仓，确认后市价开同币反向仓。symbol 与反向 side 从旧仓推导，不传。
            quantity、leverage 是新仓的数量和杠杆，数量不必等于旧仓；stopLossPrice 是新仓止损，必填（平台规则）。
            takeProfits 可选，其余 playType、signalsUsed、invalidationCondition、marketState、marketView、targetBasis、offPlan 与 open_position 同义；
            signalsUsed 同时说明当下反手的数据依据。新仓沿用开仓护栏、全仓模式、计划记录和 facts 回执；
            若反向已有持仓，按普通开仓的加仓语义处理。全平前先预检，平完再按最新账户与价格校验开仓。
            平仓和反向开仓分别执行。partial 表示未完整执行，查看平仓、开仓的回执确认已完成的部分；
            unknown 表示某笔订单可能已成交，先 get_account 核对，不能直接重下。旧仓全平时，平台一并撤掉这个币这个方向带组标识的未成交入场单；盯盘条件仍保留。
            平仓回执里 realizedPnl、commission 的读法同 close_position。""",
          en = """
            Fully close positionId at market, then open the opposite side of the same symbol at market.
            quantity and leverage describe the new position; quantity need not match the old position.
            stopLossPrice is required for the new side (platform rule). Optional takeProfits, required playType, signalsUsed,
            invalidationCondition, marketState, marketView and offPlan, and targetBasis (required with takeProfits) have the same
            meaning as open_position; signalsUsed also explains why you are reversing now. The symbol and opposite side are inferred from the current position.
            The new position uses cross margin like any other. The new order is checked against the same opening rules
            before closing, then checked again using the refreshed account and mark price after closing. If you already hold
            a position on that opposite side (the side being opened), the new order is treated as an add to it, as in
            open_position. This is two orders, not an atomic transaction:
            partial means execution was incomplete; inspect both leg receipts. unknown means
            an order may have filled, so reconcile with get_account before placing another order.
            The receipt includes each leg and the new order's facts; opening files a plan.
            A full close also cancels all unfilled grouped entry orders for the old symbol and direction. Watch conditions remain in place.
            The close leg's realizedPnl and commission read as in close_position.""")
    public String reversePosition(
            @ToolParam(description = "Existing position id to close entirely") long positionId,
            @ToolParam(description = "NEW opposite position size in coins") double quantity,
            @ToolParam(description = "NEW position leverage, inside the configured range") int leverage,
            @ToolParam(description = "NEW position stop-loss price, REQUIRED") Double stopLossPrice,
            @ToolParam(description = "NEW position take-profit rungs, optional, up to 3 {price, percent}", required = false) List<TargetRung> takeProfits,
            @ToolParam(description = "NEW thesis tag: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
            @ToolParam(description = "Concrete market evidence for the new trade and why reverse now") String signalsUsed,
            @ToolParam(description = "The condition under which the NEW thesis is wrong") String invalidationCondition,
            @ToolParam(description = MARKET_STATE_DESC) String marketState,
            @ToolParam(description = MARKET_VIEW_DESC) String marketView,
            @ToolParam(description = "What the NEW position's take-profit targets are based on; required when takeProfits is set", required = false) String targetBasis,
            @ToolParam(description = OFF_PLAN_DESC) String offPlan) {
        ObjectNode args = MAPPER.createObjectNode().put("positionId", positionId)
                .put("quantity", quantity).put("leverage", leverage).put("stopLossPrice", stopLossPrice)
                .put("playType", playType).put("signalsUsed", signalsUsed)
                .put("invalidationCondition", invalidationCondition)
                .put("marketState", marketState).put("marketView", marketView).put("targetBasis", targetBasis)
                .put("offPlan", offPlan);
        args.set("takeProfits", MAPPER.valueToTree(takeProfits));
        return onPosition("reverse_position", args, positionId, () -> null, true, (pos, before) -> reverse(pos, before,
                new TradeGuard.OpenReq(pos.getSymbol(), "LONG".equals(pos.getSide()) ? "SHORT" : "LONG",
                        List.of(new EntryRung(BigDecimal.valueOf(quantity), null)), leverage,
                        stopLossPrice == null ? null : BigDecimal.valueOf(stopLossPrice),
                        takeProfits == null ? List.of() : takeProfits, playType, signalsUsed, invalidationCondition,
                        marketState, marketView, targetBasis, offPlan), args));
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
                return reverseResult(args, legs, PARTIAL, REJECT.reverseLiquidated());
            }
            close.put("status", OK);
            closed = true;
            revisePlan(pos.getSymbol(), pos.getSide(), PLAN.reviseClose(),
                    receipt.getQuantity().stripTrailingZeros().toPlainString(), req.signalsUsed());
            activeLeg = open;
            Account after = account();
            BigDecimal mark = markPrice.apply(req.symbol());
            // 平完再查一次：护栏按平完之后的权益算占比
            BigDecimal equity = simTradeClient.getEquity(simUserId);
            reject = opener.validate(req, after, equity, mark);
            if (reject == null && ctx.expired()) {
                reject = REJECT.expired();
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
            String cause = SimTradeClient.describe(e, messages, LangScope.current());
            String msg = REJECT.unknown(cause.substring(0, Math.min(cause.length(), 200)));
            activeLeg.put("status", UNKNOWN).put("error", msg);
            return reverseResult(args, legs, UNKNOWN, msg);
        } catch (Exception e) {
            String msg = SimTradeClient.describe(e, messages, LangScope.current());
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
    @Text(zh = """
            替换持仓的止损（positionId 见开场白【当前账户】的持仓，或 get_account）。新止损始终覆盖整个仓位——不传数量。
            可以往近挪也可以往远挪；新止损得在现价的止损一侧（LONG 在下方、SHORT 在上方），不然会立刻触发。
            reason 必填（平台规则），一句话：进入该仓位公开的计划修订史，开场白里只给回前 100 字。
            先改同组还处于 PENDING 的入场档，再改持仓；新止损落在该档入场价里侧的，该档保留原止损。
            回执逐档列出修改、保留和失败的结果。一档都没成交、还没有仓位 id 时，要改保护单就带理由撤单后重新下。""",
          en = """
            Replace the stop-loss of an open position (positionId from the [Account] block in your opening message, or get_account). The new stop
            always covers the whole position — you do not pass a quantity. The stop may move nearer or
            farther; it must stay on the stop side of the current price (LONG below, SHORT above),
            otherwise it would fire at once.
            reason is required (platform rule), one sentence: it becomes part of the position's public plan revision
            history, and opening messages give back only its first 240 characters.
            The tool itself first updates the PENDING entries of the same plan group, then the position. An entry keeps its
            own stop when the new stop is not beyond that entry's price (LONG: not below it; SHORT: not above it); the
            receipt lists updated, retained and failed entries. With no filled position yet, cancel the entries with reasons
            and place them again.""")
    public String setStopLoss(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                              @ToolParam(description = "New stop-loss price") double stopLossPrice,
                              @ToolParam(description = "Why you move the stop now") String reason) {
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("stopLossPrice", stopLossPrice)
                .put("reason", reason);
        return onPosition("set_stop_loss", args, positionId,
                () -> reason == null || reason.isBlank() ? REJECT.stopReasonRequired() : null,
                false, (pos, _) -> moveStop(pos, BigDecimal.valueOf(stopLossPrice), reason, args));
    }

    private String moveStop(FuturesPositionDTO pos, BigDecimal newStop, String reason, ObjectNode args) {
        BigDecimal mark = markPrice.apply(pos.getSymbol());
        return switch (StopOrders.move(simTradeClient, simUserId, pos, newStop, mark, orderGroup(pos), false, trail::simReason)) {
            // 止损挂到现价另一侧，下一 tick 就是市价平仓
            case StopOrders.WrongSide _ -> trail.rejected("set_stop_loss", args, REJECT.stopWrongSide(
                    mark.stripTrailingZeros().toPlainString(),
                    "LONG".equals(pos.getSide()) ? REJECT.stopRuleLong() : REJECT.stopRuleShort(),
                    newStop.stripTrailingZeros().toPlainString()));
            case StopOrders.Moved m -> {
                reviseStop(pos, m.from(), newStop, PendingProtection.summary(m.pending()), reason);
                yield trail.ok("set_stop_loss", args, stopReceipt(m.from(), m.pending()));
            }
            case StopOrders.PositionFailed f -> {
                String suffix = PendingProtection.summary(f.pending()) + PLAN.revisePositionUnconfirmed();
                reviseStop(pos, f.from(), newStop, suffix, reason);
                yield trail.fail("set_stop_loss", args, trail.simReason(f.cause()) + suffix);
            }
        };
    }

    /** 移止损记进修订史：原来的止损价（原来没设写"无"）→ 新的，后面接同组挂单改得怎样 */
    private void reviseStop(FuturesPositionDTO pos, BigDecimal from, BigDecimal to, String suffix, String reason) {
        revisePlan(pos.getSymbol(), pos.getSide(), PLAN.reviseMoveStop(),
                (from == null ? PLAN.reviseNone() : from.stripTrailingZeros().toPlainString())
                        + "→" + to.stripTrailingZeros().toPlainString() + suffix, reason);
    }

    @Tool(name = "set_take_profit")
    @Text(zh = """
            整组替换持仓的止盈单（positionId 见开场白【当前账户】的持仓，或 get_account）：最多 3 档（平台规则），每档一个价位加
            平掉当前仓位的百分之几（各档占比合计不超过 100，没盖住的那部分仓位没有止盈单）。传空数组就是把止盈全部撤掉。
            可以往近挪也可以往远挪；每档都得还在现价有利一侧（LONG 在上方、SHORT 在下方），不然会立刻触发。
            reason 必填（平台规则），一句话：进入公开的计划修订史，开场白里只给回前 100 字。
            先按各自数量修改同组 PENDING 入场档，再重读持仓数量、替换持仓止盈；任何一档折算后不足一个步长，在修改前整体拒绝。
            空数组同时清掉挂单和持仓止盈。一档都没成交、还没有仓位 id 时，要改保护单就带理由撤单后重新下。""",
          en = """
            Replace all take-profit orders of an open position (positionId from the [Account] block in your opening
            message, or get_account) with a new set of rungs: up to 3 (platform rule), each a price plus the percent of the current
            position it closes (percents sum to at most 100; whatever is left has no take-profit order). An empty
            array removes every take-profit order. Rungs may move nearer or farther; each must still be on the
            profit side of the current price (LONG above, SHORT below), otherwise it would fire at once.
            reason is required (platform rule), one sentence: it goes into the public plan revision history, and opening
            messages give back only its first 240 characters.
            The tool first updates the PENDING entries of the same plan group, each by its own quantity, then rereads the
            position size and replaces the position's take-profits. A rung that works out to less than one quantity step
            rejects the whole request before anything is changed. An empty array clears the take-profits on both the pending
            entries and the position. With no filled position yet, cancel the entries with reasons and place them again.""")
    public String setTakeProfit(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                                @ToolParam(description = "The whole new set of take-profit rungs, each {price, percent}; an empty array removes them all") List<TargetRung> takeProfits,
                                @ToolParam(description = "Why you change the take-profits now") String reason) {
        List<TargetRung> rungs = takeProfits == null ? List.of() : takeProfits;
        ObjectNode args = MAPPER.createObjectNode()
                .put("positionId", positionId)
                .put("reason", reason);
        args.set("takeProfits", MAPPER.valueToTree(rungs));
        return onPosition("set_take_profit", args, positionId,
                () -> reason == null || reason.isBlank() ? REJECT.targetReasonRequired()
                        : TradeGuard.validateTargets(rungs),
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
                        return trail.rejected("set_take_profit", args, REJECT.targetWrongSide(
                                mark.stripTrailingZeros().toPlainString(),
                                isLong ? REJECT.targetRuleLong() : REJECT.targetRuleShort(),
                                rung.price().stripTrailingZeros().toPlainString()));
                    }
                }
                invalid = TradeGuard.targetQuantities(rungs, pos.getQuantity(), pos.getSymbol());
                if (invalid != null) {
                    return trail.rejected("set_take_profit", args, invalid);
                }
            }
            // 同组还挂着的档：每档按自己的数量折，哪一档折不够步长就整体拒，一张单都不动
            List<FuturesOrderResponse> pending = PendingProtection.orders(simTradeClient, simUserId,
                    pos.getSymbol(), pos.getSide(), orderGroup(pos));
            for (FuturesOrderResponse order : pending) {
                invalid = TradeGuard.targetQuantities(rungs, order.getQuantity(), pos.getSymbol());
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
                partial = PendingProtection.summary(changes) + PLAN.revisePositionUnconfirmed();
            }
            FuturesPositionDTO current = findPosition(pos.getId());
            invalid = current == null ? REJECT.positionIdNotFound()
                    : TradeGuard.targetQuantities(rungs, current.getQuantity(), current.getSymbol());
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
            revisePlan(pos.getSymbol(), pos.getSide(), PLAN.reviseMoveTarget(),
                    targetsText(TargetRung.of(current)) + "→" + targetsText(rungs) + PendingProtection.summary(changes), reason);
            return trail.ok("set_take_profit", args, protectionReceipt(changes));
        } catch (Exception e) {
            return partial.isEmpty() ? trail.fail("set_take_profit", args, e)
                    : targetPositionFailed(pos, rungs, reason, args, trail.simReason(e), partial);
        }
    }

    /** 同组挂单改了、仓位那步没成：记修订，按失败回，都带上挂单改了几档 */
    private String targetPositionFailed(FuturesPositionDTO pos, List<TargetRung> rungs, String reason, ObjectNode args,
                                        String cause, String partial) {
        revisePlan(pos.getSymbol(), pos.getSide(), PLAN.reviseMoveTarget(), targetsText(rungs) + partial, reason);
        return trail.fail("set_take_profit", args, cause + partial);
    }

    private String orderGroup(FuturesPositionDTO pos) {
        AiTraderPlan plan = planStore.liveFor(ctx.traderId(), ctx.roundNo(), pos.getSymbol(), pos.getSide());
        return plan == null ? null : plan.getOrderGroup();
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
        return rungs.isEmpty() ? PLAN.reviseNone() : TargetRung.text(rungs);
    }

    @Tool(name = "write_plan")
    @Text(zh = """
            给一个没有计划记录的在场持仓补立交易计划（positionId 见开场白【当前账户】的持仓，或 get_account）。
            止损价和止盈分档都抄仓位当前挂着的单。playType、signalsUsed、invalidationCondition、marketState、marketView 与 open_position 同义；
            仓位挂着止盈单的，targetBasis 写这些目标价的依据。
            已有计划的仓位会被拒：计划写下后不能改（平台规则）；加仓时写的新论点会覆盖旧的，平仓后重开会立新计划。""",
          en = """
            Backfill a trading plan for an open position that has no plan record (positionId from the
            [Account] block in your opening message, or get_account). The stop and the take-profit rungs are
            copied from the position's current orders. playType, signalsUsed, invalidationCondition, marketState and
            marketView have the same meaning as open_position; when the position has take-profit orders, targetBasis
            says what those targets are based on.
            Rejected if the position already has a plan: a plan cannot be changed once written (platform rule); adding to the position
            overwrites it with the thesis written for the add, and closing and reopening files a new plan.""")
    public String writePlan(@ToolParam(description = "Position id from the [Account] block in your opening message (or get_account)") long positionId,
                            @ToolParam(description = "Thesis tag: BREAKOUT/PULLBACK/REVERSAL/TREND_FOLLOW/RANGE/NEWS/FUNDING/OTHER") String playType,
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
                return trail.rejected("write_plan", args, REJECT.positionIdNotFound());
            }
            String other = ctx.otherSymbol(pos.getSymbol());
            if (other != null) {
                return trail.rejected("write_plan", args, other);
            }
            if (planStore.liveFor(ctx.traderId(), ctx.roundNo(), pos.getSymbol(), pos.getSide()) != null) {
                return trail.rejected("write_plan", args, REJECT.planAlreadyExists());
            }
            if (playType == null || !TradeGuard.PLAY_TYPES.contains(playType)) {
                return trail.rejected("write_plan", args, GUARD.playTypeInvalid(TradeGuard.PLAY_TYPES));
            }
            if (invalidationCondition == null || invalidationCondition.isBlank()) {
                return trail.rejected("write_plan", args, GUARD.invalidationRequired());
            }
            // 止损和止盈档都抄仓位现挂的单
            List<TargetRung> targets = TargetRung.of(pos);
            String read = TradeGuard.validateMarketRead(marketState, marketView, targetBasis, !targets.isEmpty());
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
            TraderPlanStore.appendRevision(plan, System.currentTimeMillis(), PLAN.reviseFileNew(),
                    PLAN.reviseFileNewNote(), signalsUsed);
            // 前置校验已确认无计划，补立就是新立
            planStore.open(plan, simUserId);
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
    @Text(zh = "按 orderIds（见开场白【当前账户】的挂单，或 get_account 的 pendingOrders）撤掉一张或多张未成交限价单。reason 必填（平台规则），一句话：记入各档和计划修订史，开场白里只给回前 100 字。部分撤成以 PARTIAL: 开头。",
          en = "Cancel one or more pending limit orders by orderIds (from the [Account] block's pendingOrders in your opening message, or get_account). reason is required (platform rule), one sentence: it records why these entries were cancelled in the plan and its revision history, and opening messages give back only its first 240 characters. Partial success starts with PARTIAL:.")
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
            return trail.rejected("cancel_order", args, REJECT.cancelReasonRequired());
        }
        if (orderIds == null || orderIds.isEmpty()) {
            return trail.rejected("cancel_order", args, REJECT.orderIdsRequired());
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
                planStore.cancelEntries(ctx.traderId(), ctx.roundNo(), cancelled, reason, System.currentTimeMillis());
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
    @Text(zh = """
            给一个币整组替换盯盘条件：两次唤醒之间系统盯着它们，命中就把你叫醒（非例行唤醒，开场白写明命中了哪条和你当时的 note）。
            symbol 是盯哪个币的价格，平台在采的币都可以盯，不限你可交易的那几个。
            每组条件挂在一个可交易币名下（平台规则），命中时叫醒的是只处理那个币的那一轮：盯的就是可交易币自己时不用写 forSymbol；
            盯别的币的价格时用 forSymbol 写明是为哪个可交易币布的（比如盯 BTCUSDT 的价格、forSymbol 填 ETHUSDT）。只处理一个币的那种轮次里，条件一律挂在那个币名下。
            kind：TOUCH_ABOVE / TOUCH_BELOW 标记价触及 level；CLOSE_ABOVE / CLOSE_BELOW 某周期（period 5m/15m/1h/4h/1d）一根 K 线的收盘价在 level 或以上 / 或以下，
            只看这一根收盘在哪一侧，不看上一根在哪：布的时候价格已经在那一侧的，下一根收盘就命中（带预案的当场执行）；
            心跳及更长周期的收盘命中正赶上同一刻的例行唤醒，在那轮开场白里念给你，不另外叫醒；
            AT_TIME 到 at 时刻（新加坡时间 yyyy-MM-dd HH:mm，当前新加坡时间在【当前账户】的 nowSingapore）。
            note：给下一轮自己的一句话，这条命中意味着什么，不超过 200 字。
            每组向上（TOUCH_ABOVE / CLOSE_ABOVE）、向下（TOUCH_BELOW / CLOSE_BELOW）、到时刻（AT_TIME）各最多一条（平台规则），先到的那条叫醒你；任何一轮里你都可以重布、修改或清掉盯盘条件；
            传的是"为同一个币布的、盯同一个币价格的"从现在起要盯的全部条件，旧的整组作废，传空数组 [] 清掉；一条命中一次就摘掉。
            没命中的在本局内一直盯着，不用每轮重布，当前在盯的都列在各币的【你的承诺】里。
            条件可以带一个 action，就是预案：条件命中那一刻平台当场替你执行，不等你醒。动作只有三种，都只会减风险（平台规则），
            指的可以是你任何一个仓位或挂单（不必在这个币上）：
            MOVE_STOP（positionId、stopLossPrice：把那个仓位的止损收紧到这个价）、CLOSE（positionId、closePercent：市价平掉那个仓位的
            百分之几，100 是全平）、CANCEL_ORDER（orderId：撤掉那张挂单）。没有开仓的动作。
            MOVE_STOP 和 CANCEL_ORDER 做成了不叫醒你：下一轮开场白报做了什么，在那之前这个币这个方向没有条件在盯。CLOSE 做成了叫醒你。
            CLOSE 只平掉一部分时，那个仓位现挂的止盈、止损单不跟着改，之后各档怎么平同 close_position 说明里的部分平仓。
            动作没做成（仓位或挂单已经不在、新止损比现挂的松或站到了现价另一侧）也叫醒你并说明原因。
            falsifies：标 true 就是说这条是你对它挂在名下的那个币现在看法的证伪线。它命中时叫醒的还是只处理那个币的那一轮，开场白里的问题换成先复核看法；
            命中后列进那个币的看法对账（那里只列现在这个 4h 看法开始之后布下的线，看法改了没重布的旧线不列）；【你的承诺】里这条后面注明是证伪线，get_account 的 watches 里这条带 falsifies。
            重布这一组时要留着它就照样带上 falsifies，不带就成了普通的盯盘条件。
            get_account 的 watches 里 AT_TIME 的时刻叫 atTime，重布时填到 at。""",
          en = """
            Replace all your watch conditions on one symbol. symbol is the coin whose price is watched: any coin
            the platform tracks, not only your tradable ones. The platform
            watches them between wake-ups and wakes you the moment one is met: a non-routine wake-up whose opening
            message names the condition and your note.
            Every set belongs to a tradable symbol (platform rule), and a hit wakes the round that handles only that symbol: leave
            forSymbol out when the watched coin is the tradable symbol itself, and set forSymbol to the tradable
            symbol the conditions are for when you watch another coin's price (watch BTCUSDT with forSymbol ETHUSDT,
            for example). In a round that handles a single symbol the conditions always belong to that symbol.
            kind: TOUCH_ABOVE / TOUCH_BELOW (mark price touches level), CLOSE_ABOVE / CLOSE_BELOW (a candle of
            period 5m/15m/1h/4h/1d closes at or above / at or below level; only the side that one close is on counts, not
            where the previous candle closed, so a condition set while price is already on that side is hit at the next
            close of that period, and a standing order on it is carried out then; a close of your heartbeat interval or
            longer lands on the routine wake-up at that moment and is read out there, not as a separate wake-up),
            AT_TIME (at `at`, Singapore time yyyy-MM-dd HH:mm).
            The current Singapore time is nowSingapore in the [Account] block. note: one sentence to your next self about
            what it means when this fires, at most 400 characters. At most one upward (TOUCH_ABOVE / CLOSE_ABOVE), one downward
            (TOUCH_BELOW / CLOSE_BELOW) and one AT_TIME per set (platform rule): whichever comes first wakes you; in any
            round you may re-arm, change or clear watch conditions. The previous set "for the same symbol, watching the same coin's price" is replaced in full, an
            empty array clears it. A condition fires once and is removed. One that has not fired stays armed for the rest of this
            game, with no need to re-set it at every wake-up, and everything currently armed is listed in each symbol's
            [Your commitments].
            A condition may carry an action — a standing order the platform carries out by itself the moment the
            condition fires, without waiting for you. There are three actions, all of which only reduce risk (platform rule), on any of your
            positions or pending orders (not necessarily on this symbol):
            MOVE_STOP (positionId, stopLossPrice: tighten that position's stop to this price), CLOSE (positionId,
            closePercent: close that percent of the position at market, 100 = all), CANCEL_ORDER (orderId: cancel
            that pending order). There is no action that opens a position. After MOVE_STOP or CANCEL_ORDER you are
            not woken: the next opening message reports what was done, and until then that direction on this
            symbol has no condition armed. After CLOSE you are woken. When CLOSE closes only part of the position, the
            take-profit and stop-loss orders resting on it are left as they are, and what each rung closes afterwards
            is as described for a partial close in close_position. If the action cannot be carried out (the
            position or order is gone, the stop would loosen or sit on the wrong side of the price) you are woken
            with the reason.
            falsifies: true says this condition is the falsification line of your current view on the symbol it belongs
            to. When it fires it still wakes the round that handles only that symbol, and the opening message's question
            becomes a review of the view first; the hit is listed in that symbol's view check (which lists only lines set since
            your current 4h view began, not an older line you did not re-set after changing the view), [Your commitments]
            marks it as a falsification line, and its row in get_account's watches carries falsifies. When you re-set the
            list and want to keep it, pass falsifies again; without it the condition becomes an ordinary watch condition.
            get_account's watches give the AT_TIME moment as atTime; pass it as `at` when you re-set it.""")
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
            return trail.rejected("set_watch", args, GUARD.watchSymbolInvalid(new TreeSet<>(watchSymbols)));
        }
        // 为哪个币布的：写明了用写明的；没写，单币轮就是这一轮的币，整盘轮就是被盯的币自己
        String owner = forSymbol != null && !forSymbol.isBlank() ? forSymbol
                : ctx.onlySymbol() != null ? ctx.onlySymbol() : symbol;
        if (!symbolWhitelist.contains(owner)) {
            return trail.rejected("set_watch", args, GUARD.watchForInvalid(owner, new TreeSet<>(symbolWhitelist)));
        }
        String other = ctx.otherSymbol(owner);
        if (other != null) {
            return trail.rejected("set_watch", args, other);
        }
        if (watches == null) {
            return trail.rejected("set_watch", args, GUARD.watchListRequired());
        }
        try {
            // 现价只有 TOUCH 条件要用，清空或只布收盘/时刻条件不碰行情接口
            BigDecimal mark = watches.stream().anyMatch(s -> s.kind() != null && s.kind().startsWith("TOUCH_"))
                    ? markPrice.apply(symbol) : null;
            String reason = TradeGuard.validateWatch(watches, mark, System.currentTimeMillis());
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
                return REJECT.orderIdNotFound();
            }
            stored.put("symbol", order.getSymbol()).put("side", order.getOrderSide());
            return ctx.otherSymbol(order.getSymbol());
        }
        FuturesPositionDTO pos = acct.positions().stream()
                .filter(p -> a.positionId().equals(p.getId())).findFirst().orElse(null);
        if (pos == null) {
            return REJECT.positionIdNotFound();
        }
        String other = ctx.otherSymbol(pos.getSymbol());
        if (other != null) {
            return other;
        }
        if (AiTraderWatch.ACTION_MOVE_STOP.equals(a.type())) {
            BigDecimal tightest = StopOrders.tightest(pos);
            boolean isLong = "LONG".equals(pos.getSide());
            if (tightest != null && (isLong ? a.stopLossPrice().compareTo(tightest) < 0
                    : a.stopLossPrice().compareTo(tightest) > 0)) {
                return REJECT.stopOnlyTighter(tightest.stripTrailingZeros().toPlainString());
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
                .put("targetBasis", req.targetBasis())
                .put("offPlan", req.offPlan());
    }
}
