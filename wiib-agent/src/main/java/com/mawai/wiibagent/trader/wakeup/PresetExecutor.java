package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.trader.trade.AccountGates;
import com.mawai.wiibagent.trader.trade.StopOrders;
import com.mawai.wiibagent.trader.trade.PendingProtection;
import com.mawai.wiibagent.trader.trade.TargetRung;
import com.mawai.wiibagent.trader.trade.TradeActions;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.dto.FuturesCloseRequest;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.handover.InFlight;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibquant.external.sim.SimOrderRetry;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 预案执行：带动作的盯盘条件命中时，由代码当场把动作做掉——移止损、平掉一部分或全部、撤一张挂单，都只会减风险。
 * 结果记三处：条件行（action_ok / action_result）、那个仓位的计划修订史、时间线上一行 PRESET。
 * 不看 trader 是不是在运行、在不在唤醒时段：预案和止损止盈单一样是挂出去的承诺。
 * 执行放在虚拟线程上，不占行情线程和 K 线事件线程；同一个 trader 这时要醒，先等它的预案做完（{@link #awaitIdle}）。
 * 在执行的预案是一份手上的活（presets），秒级，关停时等它做完。
 * 交接期间被旧实例持有的 trader，预案转给旧实例执行（要过旧实例进程里的账户闸）；旧实例只在还持有时执行转来的
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PresetExecutor implements InFlight {

    private final SimTradeClient simTradeClient;
    private final AiTraderMapper traderMapper;
    private final AiTraderDecisionMapper decisionMapper;
    private final TraderPlanStore planStore;
    private final TraderWatchStore watchStore;
    private final UserLangResolver userLangResolver;
    private final PromptCatalog prompts;
    private final MessageCatalog messages;
    /** 每个 trader 一个账户闸，预案动作也从这里过 */
    private final AccountGates gates;
    /** 被旧实例持有的看这里 */
    private final Desks desks;
    private final TraderPeer peer;

    /** trader → 它还没做完的预案 */
    private final Map<Long, Set<CompletableFuture<Boolean>>> running = new ConcurrentHashMap<>();

    /** 墙钟注入点：计划修订、撤档和时间线那一行的动作，记的都是做成那一刻 */
    LongSupplier nowMs = System::currentTimeMillis;

    /** 一次执行的结果：做没做成，和一句话 */
    private record Done(boolean ok, String text) {
    }

    /**
     * 把这条命中的预案交给虚拟线程执行。登记是同步做的：调用一返回，{@link #awaitIdle} 就等得到它。
     *
     * @param price 命中时的价
     * @param at    命中时刻 ms
     * @return 做完后给出要不要为这次命中叫醒模型
     */
    public CompletableFuture<Boolean> submit(AiTraderWatch w, BigDecimal price, long at) {
        if (desks.isHeldByOld(w.getTraderId())) {
            return track(w.getTraderId(), () -> forward(w, price, at));
        }
        return track(w.getTraderId(), () -> executeHere(w, price, at));
    }

    /** 登记一件预案（awaitIdle 等得到它），在虚拟线程上跑 work；出错按"结果未知，要叫醒"。先摘登记再完成 */
    private CompletableFuture<Boolean> track(long traderId, BooleanSupplier work) {
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        Set<CompletableFuture<Boolean>> mine = running.computeIfAbsent(traderId, _ -> ConcurrentHashMap.newKeySet());
        mine.add(done);
        Thread.startVirtualThread(() -> {
            boolean wake;
            try {
                wake = work.getAsBoolean();
            } catch (Exception e) {
                log.warn("[Preset] 执行出错 traderId={} msg={}", traderId, e.toString());
                wake = true;
            }
            mine.remove(done);
            done.complete(wake);
        });
        return done;
    }

    /** 和这个 trader 各轮的交易动作排着队做 */
    private boolean executeHere(AiTraderWatch w, BigDecimal price, long at) {
        return gates.of(w.getTraderId()).exclusive(() -> execute(w, price, at));
    }

    /**
     * 新实例：转给持有它的旧实例执行；旧实例已不持有就本地做，调不通按"结果未知，要叫醒"。
     * 旧实例做完把结果记在库里，这里读回来写到 w 上，和本地执行一样
     */
    private boolean forward(AiTraderWatch w, BigDecimal price, long at) {
        TraderPeer.PresetReply reply;
        try {
            reply = peer.preset(w.getTraderId(), w.getId(), price, at);
        } catch (Exception e) {
            log.warn("[Preset] 转给旧实例失败，当结果未知 traderId={} watchId={} msg={}", w.getTraderId(), w.getId(), e.toString());
            return true;
        }
        if (!reply.held()) {
            return executeHere(w, price, at);
        }
        AiTraderWatch done = watchStore.byId(w.getId());
        if (done != null) {
            w.setActionOk(done.getActionOk());
            w.setActionResult(done.getActionResult());
        }
        return reply.wake();
    }

    /**
     * 旧实例：新实例转来的预案。还持有这个 trader 就在 desk 锁里登记、执行、等它做完；不持有（或条件找不到）回"不持有"，
     * 新实例本地做
     */
    public TraderPeer.PresetReply runForPeer(long watchId, BigDecimal price, long at) {
        AiTraderWatch w = watchStore.byId(watchId);
        if (w == null) {
            return new TraderPeer.PresetReply(false, false);
        }
        List<CompletableFuture<Boolean>> started = new ArrayList<>(1);
        if (!desks.whileHeldHere(w.getTraderId(), () -> started.add(track(w.getTraderId(), () -> executeHere(w, price, at))))) {
            return new TraderPeer.PresetReply(false, false);
        }
        return new TraderPeer.PresetReply(true, started.getFirst().join());
    }

    /** 这个 trader 有没有预案还没做完 */
    public boolean busy(long traderId) {
        Set<CompletableFuture<Boolean>> mine = running.get(traderId);
        return mine != null && !mine.isEmpty();
    }

    /** 有预案还没做完的 trader */
    public Set<Long> busyTraders() {
        Set<Long> out = new HashSet<>();
        running.forEach((id, mine) -> {
            if (!mine.isEmpty()) {
                out.add(id);
            }
        });
        return out;
    }

    /** 这个 trader 此刻手上的预案都做完时完成 */
    public CompletableFuture<Void> whenIdle(long traderId) {
        Set<CompletableFuture<Boolean>> mine = running.get(traderId);
        return mine == null ? CompletableFuture.completedFuture(null)
                : CompletableFuture.allOf(mine.toArray(CompletableFuture[]::new));
    }

    @Override
    public String name() {
        return "presets";
    }

    /** 还没做完的预案数 */
    @Override
    public int count() {
        return running.values().stream().mapToInt(Set::size).sum();
    }

    /** 等这个 trader 手上的预案都做完：唤醒开头调，读到的账户和命中记录才是做完之后的 */
    public void awaitIdle(long traderId) {
        Set<CompletableFuture<Boolean>> mine = running.get(traderId);
        if (mine != null) {
            CompletableFuture.allOf(mine.toArray(CompletableFuture[]::new)).join();
        }
    }

    /**
     * 执行这条命中的预案，结果写回 w 和库里。
     *
     * @return 要不要为这次命中叫醒模型：移止损和撤单做成了不叫，平仓做成了叫，没做成或结果未知的都叫
     */
    boolean execute(AiTraderWatch w, BigDecimal price, long at) {
        AiTrader trader = traderMapper.selectById(w.getTraderId());
        if (trader == null) {
            return false;
        }
        AgentLang lang = userLangResolver.of(trader.getUserId());
        JsonNode action = MAPPER.readTree(w.getActionJson());
        String type = action.path("type").asString();
        Done done;
        try {
            done = switch (type) {
                case AiTraderWatch.ACTION_MOVE_STOP -> moveStop(trader, w, action, lang);
                case AiTraderWatch.ACTION_CLOSE -> close(trader, w, action, lang);
                default -> cancel(trader, w, action, lang);
            };
        } catch (SimOrderRetry.UnknownOutcome e) {
            // 重发也没问到结果：可能已经成交，不能说成没做成，不然模型照备注再平一次
            log.warn("[Preset] 结果未知 traderId={} watchId={} msg={}", trader.getId(), w.getId(), e.getCause().toString());
            done = new Done(false, prompts.get(lang, "trader.preset.unknown",
                    Map.of("cause", String.valueOf(e.getCause().getMessage()))));
        } catch (Exception e) {
            // sim 拒了或连不上：按没做成报，叫醒模型自己处理
            log.warn("[Preset] 执行失败 traderId={} watchId={} msg={}", trader.getId(), w.getId(), e.toString());
            done = new Done(false, SimTradeClient.describe(e, messages, lang));
        }
        w.setActionOk(done.ok());
        w.setActionResult(done.text());
        try {
            watchStore.recordAction(w.getId(), done.ok(), done.text());
            timeline(trader, w, action, price, at, done, lang);
        } catch (Exception e) {
            // 动作已经做了，记账失败不许把该有的唤醒也带没
            log.warn("[Preset] 结果落库失败 traderId={} watchId={} msg={}", trader.getId(), w.getId(), e.toString());
        }
        log.info("[Preset] traderId={} watchId={} {} ok={} {}", trader.getId(), w.getId(), type, done.ok(), done.text());
        return !done.ok() || AiTraderWatch.ACTION_CLOSE.equals(type);
    }

    private Done moveStop(AiTrader trader, AiTraderWatch w, JsonNode action, AgentLang lang) {
        FuturesPositionDTO pos = position(trader, action);
        if (pos == null) {
            return new Done(false, prompts.get(lang, "trader.preset.positionGone"));
        }
        BigDecimal stop = action.path("stopLossPrice").asDecimal();
        // 预案移止损只许收紧：比仓位现挂最紧那档松就不移
        BigDecimal current = StopOrders.tightest(pos);
        if (current != null && ("LONG".equals(pos.getSide()) ? stop.compareTo(current) < 0 : stop.compareTo(current) > 0)) {
            return new Done(false, prompts.get(lang, "trader.preset.stopLooser", Map.of(
                    "stop", Decimals.plain(stop), "current", Decimals.plain(current))));
        }
        AiTraderPlan plan = planStore.liveFor(trader.getId(), trader.getRoundNo(), pos.getSymbol(), pos.getSide());
        return switch (StopOrders.move(simTradeClient, trader.getSimUserId(), pos, stop, pos.getMarkPrice(),
                plan == null ? null : plan.getOrderGroup(), true, e -> SimTradeClient.describe(e, messages, lang))) {
            case StopOrders.Moved m -> {
                String from = m.from() == null ? prompts.get(lang, "trader.revise.none") : Decimals.plain(m.from());
                // 同组还挂着的档改得怎样，跟在修订和结果后面；没有挂单就没有这半句
                String synced = PendingProtection.summary(m.pending(), prompts, lang);
                revise(trader, pos, prompts.get(lang, "trader.revise.presetMoveStop"),
                        from + "→" + Decimals.plain(stop) + synced, w.getNote());
                yield new Done(true, prompts.get(lang, "trader.preset.movedStop", Map.of(
                        "symbol", pos.getSymbol(), "side", pos.getSide(), "from", from, "to", Decimals.plain(stop))) + synced);
            }
            case StopOrders.PositionFailed f -> {
                String from = f.from() == null ? prompts.get(lang, "trader.revise.none") : Decimals.plain(f.from());
                String suffix = PendingProtection.summary(f.pending(), prompts, lang)
                        + prompts.get(lang, "trader.revise.positionUnconfirmed");
                revise(trader, pos, prompts.get(lang, "trader.revise.presetMoveStop"),
                        from + "→" + Decimals.plain(stop) + suffix, w.getNote());
                yield new Done(false, SimTradeClient.describe(f.cause(), messages, lang) + suffix);
            }
            case StopOrders.WrongSide _ -> new Done(false, prompts.get(lang, "trader.preset.stopWrongSide", Map.of(
                    "stop", Decimals.plain(stop), "mark", Decimals.plain(pos.getMarkPrice()))));
        };
    }

    private Done close(AiTrader trader, AiTraderWatch w, JsonNode action, AgentLang lang) {
        FuturesPositionDTO pos = position(trader, action);
        if (pos == null) {
            return new Done(false, prompts.get(lang, "trader.preset.positionGone"));
        }
        // 数量按命中这一刻的仓位折
        BigDecimal qty = TargetRung.share(action.path("closePercent").asDecimal(), pos.getQuantity(), pos.getSymbol());
        FuturesCloseRequest req = new FuturesCloseRequest();
        req.setPositionId(pos.getId());
        req.setQuantity(qty);
        req.setOrderType("MARKET");
        req.setClientRequestId(UUID.randomUUID().toString());
        FuturesOrderResponse resp = SimOrderRetry.send(() -> simTradeClient.closePosition(trader.getSimUserId(), req));
        revise(trader, pos, prompts.get(lang, "trader.revise.presetClose"), Decimals.plain(qty), w.getNote());
        return new Done(true, prompts.get(lang, "trader.preset.closed", Map.of(
                "symbol", pos.getSymbol(), "side", pos.getSide(),
                "qty", Decimals.plain(qty), "price", Decimals.plain(resp.getFilledPrice()))));
    }

    private Done cancel(AiTrader trader, AiTraderWatch w, JsonNode action, AgentLang lang) {
        String symbol = action.path("symbol").asString();
        String orderSide = action.path("side").asString();
        FuturesOrderResponse response = simTradeClient.cancelOrder(trader.getSimUserId(), action.path("orderId").asLong());
        try {
            planStore.cancelEntries(trader.getId(), trader.getRoundNo(), List.of(response), w.getNote(), nowMs.getAsLong(), lang);
        } catch (Exception e) {
            log.warn("[Preset] 撤单标档失败 traderId={} watchId={} msg={}", trader.getId(), w.getId(), e.toString());
        }
        return new Done(true, prompts.get(lang, "trader.preset.cancelled", Map.of(
                "symbol", symbol, "side", orderSide, "orderId", action.path("orderId").asLong())));
    }

    /** 动作指的那个仓位现在还在不在；不在给 null */
    private FuturesPositionDTO position(AiTrader trader, JsonNode action) {
        long positionId = action.path("positionId").asLong();
        return simTradeClient.getAllPositions(trader.getSimUserId()).stream()
                .filter(p -> p.getId() == positionId).findFirst().orElse(null);
    }

    /** 往这个仓位的计划记一条修订：时刻是做成那一刻，理由是模型布预案时写的备注；记不上只打日志 */
    private void revise(AiTrader trader, FuturesPositionDTO pos, String type, String change, String reason) {
        try {
            AiTraderPlan plan = planStore.liveFor(trader.getId(), trader.getRoundNo(), pos.getSymbol(), pos.getSide());
            if (plan != null) {
                planStore.appendRevision(plan.getId(), nowMs.getAsLong(), type, change, reason);
            }
        } catch (Exception e) {
            log.warn("[Preset] 修订落库失败 traderId={} {} msg={}", trader.getId(), pos.getSymbol(), e.toString());
        }
    }

    /** 时间线上记一行：哪条条件命中、做了什么。没跑模型，没有权益 */
    private void timeline(AiTrader trader, AiTraderWatch w, JsonNode action, BigDecimal price, long at, Done done, AgentLang lang) {
        AiTraderDecision d = new AiTraderDecision();
        d.setTraderId(trader.getId());
        d.setRoundNo(trader.getRoundNo());
        d.setWakeTime(at);
        d.setIntervalCode(trader.getIntervalCode());
        d.setKind(AiTraderDecision.KIND_PRESET);
        d.setStatus(done.ok() ? AiTraderDecision.STATUS_OK : AiTraderDecision.STATUS_ERROR);
        d.setReasoning(prompts.get(lang, "trader.preset.timeline", Map.of(
                "detail", WatchText.detail(w, price, prompts, lang),
                "note", w.getNote(),
                "result", done.text())));
        ObjectNode row = MAPPER.createObjectNode().put("tool", "preset");
        row.set("args", action);
        row.put("status", done.ok() ? TradeActions.OK : TradeActions.ERROR).put(done.ok() ? "result" : "error", done.text());
        // 做完那一刻，和唤醒轮里的动作同一个口径
        row.put("at", nowMs.getAsLong());
        d.setActionsJson(MAPPER.writeValueAsString(List.of(row)));
        d.setToolCalls(1);
        if (!done.ok()) {
            d.setError(done.text());
        }
        decisionMapper.insert(d);
    }
}
