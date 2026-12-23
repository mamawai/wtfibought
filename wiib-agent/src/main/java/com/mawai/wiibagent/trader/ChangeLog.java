package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.wakeup.WakeScope;
import com.mawai.wiibcommon.constant.QuantConstants;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.mawai.wiibagent.trader.ChangeLogWords.CHANGE;
import static com.mawai.wiibagent.trader.MarkWords.MARK;
import static com.mawai.wiibagent.trader.TradeWords.TRADE;
import static com.mawai.wiibagent.trader.trade.PlanWords.PLAN;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 变动记录：一个 trader 本局一段时间里改过的看法、挂过撤过的单、成交、移过的止损止盈、平掉的仓，一件一行，按发生的先后排。
 * 两处用：开场白里近 8 小时那一块（{@link #recent}），和查询工具 change_log（{@link ChangeLogTool}）。
 * 每次都整段重读：挂单成交平仓看 sim 的订单，移止损止盈看计划的修订史，改看法看看法表。委托人标了不算数的单子不列。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChangeLog {

    private static final long RECENT_MS = 8 * 3_600_000L;
    private static final long MINUTE_MS = 60_000L;
    /** 工具一次最多给几行 */
    static final int MAX_ROWS = 200;
    /** 工具取多少笔已平仓位：sim 一次最多给这么多 */
    private static final int CLOSED_LIMIT = 500;
    /** 同一件事在仓位和订单上记的两个时刻，最多差几十毫秒 */
    public static final long SAME_EVENT_MS = 1_000L;

    /** 修订史里算变动的三种。类型存的是当时那门语言的字，两门都认 */
    private static final Set<String> MOVES = Arrays.stream(AgentLang.values())
            .flatMap(lang -> LangScope.call(lang, () ->
                    Stream.of(PLAN.reviseMoveStop(), PLAN.reviseMoveTarget(), PLAN.revisePresetMoveStop())))
            .collect(Collectors.toUnmodifiableSet());

    /** 同一毫秒里谁在前：先看法，再成交和平仓，其余的（挂单、撤单、移止损止盈）最后 */
    private enum Rank { VIEW, TRADE, REST }

    private record Change(String symbol, long at, Rank rank, long id, String what) {
    }

    private final SimTradeClient simTradeClient;
    private final TraderPlanStore planStore;
    private final TraderViews traderViews;

    /** 墙钟注入点：工具不填 to 时按它算 */
    LongSupplier nowMs = System::currentTimeMillis;

    /**
     * 开场白里近 8 小时那一块。没有变动写一行没有；sim 这次没答上来写一行没取到，不挡唤醒。
     *
     * @param symbol 单币轮只给这个币的；整盘轮为 null，全给
     * @param closed 本局已平仓位
     * @param plans  本局全部计划
     * @param asOf   截止时刻：开始取账户之前那一刻，之后才成交的账户里不一定看得到
     */
    public String recent(AiTrader t, String symbol, List<FuturesPositionDTO> open, Supplier<List<FuturesPositionDTO>> closed,
                         List<AiTraderPlan> plans, long asOf) {
        String body;
        try {
            List<String> rows = rows(changes(t, symbol, open, closed.get(), plans, asOf - RECENT_MS, asOf));
            body = rows.isEmpty() ? CHANGE.none() : String.join("\n", rows);
        } catch (Exception e) {
            log.warn("[ChangeLog] 变动记录没取到 traderId={} msg={}", t.getId(), e.toString());
            body = CHANGE.unavailable();
        }
        return "\n" + CHANGE.recentHeader() + "\n" + body + "\n";
    }

    /** 唤醒时挂上的查询工具，绑着这个 trader */
    public ChangeLogTool toolFor(AiTrader trader) {
        return new ChangeLogTool(this, trader);
    }

    /** 交易员在建循环时定下，不做成工具参数 */
    @RequiredArgsConstructor
    public static class ChangeLogTool {

        private final ChangeLog changeLog;
        private final AiTrader trader;

        @Tool(name = "change_log")
        @Text(zh = """
                本局一段时间里的变动记录：改看法（4h、24h 方向和行情类型）、挂单、成交、撤单、移止损和止盈、平仓，一件一行，
                按币分开、按发生的先后排，和开场白的【近 8 小时变动记录】是同一种写法。只有本局的。
                from、to 是新加坡时间 yyyy-MM-dd HH:mm，含 from 那一刻、不含 to 那一刻；to 不填是到现在，symbol 不填是全部币。
                一次最多 200 行，从 from 那头列起。remaining 是没列完还剩几行，没列完时 next 是接着查要填的 from。""",
              en = """
                What changed over a stretch of this game: views (4h and 24h direction and market type), limit orders placed, fills,
                cancellations, stop and take-profit moves, and closes, one item per line, by symbol and in the order they happened,
                written the same way as [Change log, last 8h] in the opening message. This game only.
                from and to are Singapore time yyyy-MM-dd HH:mm; from is included and to is not. Without to it runs to now, and
                without symbol it covers every symbol.
                At most 200 rows at a time, starting from from. remaining is how many rows were not listed; when some were not,
                next is the from to use to go on.""")
        public String changeLog(
                @ToolParam(description = "Start of the stretch, Singapore time yyyy-MM-dd HH:mm, included")
                String from,
                @ToolParam(required = false, description = "End of the stretch, same format, not included; omit to end at the current time")
                String to,
                @ToolParam(required = false, description = "Only this symbol, e.g. BTCUSDT; omit for every symbol")
                String symbol) {
            return changeLog.range(trader, from, to, symbol);
        }
    }

    private String range(AiTrader t, String from, String to, String symbol) {
        long start = moment(from);
        long end = to == null || to.isBlank() ? nowMs.getAsLong() : moment(to);
        if (start >= end) {
            throw new IllegalArgumentException(CHANGE.badSpan(from, SGT.format(end)));
        }
        String only = symbol == null || symbol.isBlank() ? null : QuantConstants.normalizeSymbolLenient(symbol);
        List<Change> all = changes(t, only, simTradeClient.getAllPositions(t.getSimUserId()),
                simTradeClient.getClosedPositions(t.getSimUserId(), CLOSED_LIMIT),
                planStore.listAll(t.getId(), t.getRoundNo()), start, end);
        // 币码写错也是一行都查不到，要和"这个币没动过"分开；换掉的老币在记录里还有，查得到就照给
        if (all.isEmpty() && only != null && !WakeScope.tradableOf(t).contains(only)) {
            throw new IllegalArgumentException(CHANGE.unknownSymbol(only, t.getSymbols()));
        }
        // 全部币混在一起截，截在整分钟上：同一分钟的不拆开，从 next 接着查才不漏也不重
        Long next = all.size() <= MAX_ROWS ? null : Math.floorDiv(all.get(MAX_ROWS).at(), MINUTE_MS) * MINUTE_MS;
        List<Change> listed = next == null ? all : all.stream().filter(c -> c.at() < next).toList();
        ObjectNode out = MAPPER.createObjectNode().put("from", SGT.format(start)).put("to", SGT.format(end));
        ArrayNode lines = out.putArray("rows");
        rows(listed).forEach(lines::add);
        out.put("remaining", all.size() - listed.size());
        if (next != null) {
            out.put("next", SGT.format(next));
        }
        return MAPPER.writeValueAsString(out);
    }

    /** 读 from、to；写得不对的，回给它的话里带上正确写法 */
    private static long moment(String text) {
        try {
            return SGT.parse(text);
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException(CHANGE.badTime(text));
        }
    }

    /** 按币分开成行，段头是 [币码]，段里保持先后 */
    private static List<String> rows(List<Change> changes) {
        List<String> out = new ArrayList<>();
        changes.stream().collect(Collectors.groupingBy(Change::symbol, TreeMap::new, Collectors.toList()))
                .forEach((symbol, own) -> {
                    out.add("[" + symbol + "]");
                    own.forEach(c -> out.add(CHANGE.row(SGT.shortFormat(c.at()), c.what())));
                });
        return out;
    }

    /** 发生在 [from, to) 的变动，按先后；symbol 为 null 是全部币 */
    private List<Change> changes(AiTrader t, String symbol, List<FuturesPositionDTO> open, List<FuturesPositionDTO> closed,
                                 List<AiTraderPlan> plans, long from, long to) {
        List<Change> all = new ArrayList<>();
        views(t, to, all);
        moves(plans, all);
        orders(t, open, closed, plans, from, to, all);
        return all.stream()
                .filter(c -> c.at() >= from && c.at() < to && (symbol == null || symbol.equals(c.symbol())))
                .sorted(Comparator.comparingLong(Change::at).thenComparing(Change::rank).thenComparingLong(Change::id))
                .toList();
    }

    /** 改看法：4h、24h 方向和行情类型各找各的上一次，这次没写的那项不算改 */
    private void views(AiTrader t, long to, List<Change> out) {
        Map<String, String[]> current = new HashMap<>();
        for (AiTraderView v : traderViews.settled(t, to)) {
            String[] was = current.computeIfAbsent(v.getSymbol(), _ -> new String[3]);
            String[] now = {v.getDir4h(), v.getDir24h(), v.getRegime()};
            List<String> items = new ArrayList<>();
            for (int i = 0; i < now.length; i++) {
                if (now[i] == null || now[i].equals(was[i])) {
                    continue;
                }
                items.add(CHANGE.viewItem(i == 0 ? "4h" : i == 1 ? "24h" : MARK.viewMarket(),
                        was[i] == null ? "" : viewWord(i, was[i]) + "→", viewWord(i, now[i])));
                was[i] = now[i];
            }
            if (!items.isEmpty()) {
                out.add(new Change(v.getSymbol(), TraderViews.settledAt(v), Rank.VIEW, v.getId(),
                        CHANGE.view(String.join(CHANGE.viewSep(), items), v.getDecidedPrice() == null ? ""
                                : CHANGE.viewPrice(Decimals.plain(v.getDecidedPrice())))));
            }
        }
    }

    /** 看法里第 i 项的叫法：前两项是方向，第三项是行情类型 */
    private static String viewWord(int i, String code) {
        if (i < 2) {
            return TraderViews.dirWord(code);
        }
        return switch (code) {
            case AiTraderView.TRENDING -> MARK.viewRegimeTrending();
            case AiTraderView.RANGING -> MARK.viewRegimeRanging();
            default -> MARK.viewRegimeUnsure();
        };
    }

    /** 移止损、移止盈：内容照修订史原样写。续立的计划抄着旧计划的修订，同一条只算原来那份的 */
    private static void moves(List<AiTraderPlan> plans, List<Change> out) {
        Set<List<Object>> seen = new HashSet<>();
        for (AiTraderPlan plan : plans.stream().sorted(Comparator.comparing(AiTraderPlan::getId)).toList()) {
            if (plan.getRevisionsJson() == null) {
                continue;
            }
            for (JsonNode r : MAPPER.readTree(plan.getRevisionsJson())) {
                String type = r.path("type").asString();
                long at = r.path("time").asLong();
                String change = r.path("change").asString();
                if (MOVES.contains(type) && seen.add(List.of(plan.getSymbol(), at, type, change)) && !ignored(plan)) {
                    out.add(new Change(plan.getSymbol(), at, Rank.REST, plan.getId(), CHANGE.moved(type, plan.getSide(), change)));
                }
            }
        }
    }

    private void orders(AiTrader t, List<FuturesPositionDTO> open, List<FuturesPositionDTO> closed, List<AiTraderPlan> plans,
                        long from, long to, List<Change> out) {
        Map<Long, PlanEntry> rungs = new HashMap<>();
        Set<Long> ignoredOrders = new HashSet<>();
        for (AiTraderPlan plan : plans) {
            for (PlanEntry rung : PlanEntry.read(plan)) {
                rungs.put(rung.getOrderId(), rung);
                if (ignored(plan)) {
                    ignoredOrders.add(rung.getOrderId());
                }
            }
        }
        Map<Long, FuturesPositionDTO> positions = new HashMap<>();
        Stream.concat(open.stream(), closed.stream()).forEach(p -> positions.put(p.getId(), p));
        Set<Long> ignoredPositions = TradePairing.pairAll(List.copyOf(positions.values()), plans).entrySet().stream()
                .filter(e -> ignored(e.getValue())).map(e -> e.getKey().getId()).collect(Collectors.toSet());

        // 平仓单比仓位了结晚写一点点，终点多放一点取，回头再按每件事自己的时刻筛
        List<FuturesOrderResponse> orders = simTradeClient.getOrdersBetween(t.getSimUserId(), from, to + SAME_EVENT_MS).stream()
                .filter(o -> !ignoredOrders.contains(o.getOrderId()) && !ignoredPositions.contains(o.getPositionId())).toList();
        Map<Long, Long> lastExits = orders.stream().filter(o -> o.getOrderSide().startsWith("CLOSE_"))
                .collect(Collectors.toMap(FuturesOrderResponse::getPositionId, FuturesOrderResponse::getOrderId, Math::max));
        Set<Long> settled = closed.stream().filter(p -> DbTime.msOf(p.getUpdatedAt()) < to)
                .map(p -> lastExits.get(p.getId())).collect(Collectors.toSet());
        Map<Long, FuturesOrderResponse> firstFills = orders.stream()
                .filter(o -> o.getOrderSide().startsWith("OPEN_") && "FILLED".equals(o.getStatus()))
                .collect(Collectors.toMap(FuturesOrderResponse::getPositionId, Function.identity(),
                        (a, b) -> b.getUpdatedAt().isBefore(a.getUpdatedAt()) ? b : a));
        for (FuturesOrderResponse o : orders) {
            FuturesPositionDTO position = positions.get(o.getPositionId());
            if (o.getOrderSide().startsWith("CLOSE_")) {
                exit(o, settled.contains(o.getOrderId()) ? position : null, out);
            } else {
                // 仓位是它开出来的：这一段里最早成交的那张，成交和仓位创建是同一件事
                boolean opening = o == firstFills.get(o.getPositionId()) && position != null
                        && Math.abs(DbTime.msOf(o.getUpdatedAt()) - DbTime.msOf(position.getCreatedAt())) < SAME_EVENT_MS;
                entry(o, opening, rungs.get(o.getOrderId()), out);
            }
        }
    }

    /** 一张开仓单：挂单、成交、撤单。还挂着或正在触发的只有挂单 */
    private static void entry(FuturesOrderResponse o, boolean opening, PlanEntry rung, List<Change> out) {
        String side = o.getOrderSide().substring("OPEN_".length());
        String qty = Decimals.plain(o.getQuantity());
        // 挂过的限价单才有冻结金额，挂上就成交的没有，不算挂过
        if (o.getFrozenAmount() != null) {
            out.add(new Change(o.getSymbol(), DbTime.msOf(o.getCreatedAt()), Rank.REST, o.getOrderId(),
                    CHANGE.placed(side, qty, Decimals.plain(o.getLimitPrice()))));
        }
        long done = DbTime.msOf(o.getUpdatedAt());
        if ("CANCELLED".equals(o.getStatus())) {
            // USER 是它自己撤的或者预案撤的，不写原因
            String reason = "USER".equals(o.getCancelReason()) ? ""
                    : CHANGE.cancelledBecause(TraderPlanStore.cancelReason(o.getCancelReason()));
            out.add(new Change(o.getSymbol(), done, Rank.REST, o.getOrderId(),
                    CHANGE.cancelled(side, qty, Decimals.plain(o.getLimitPrice()), reason)));
        } else if ("FILLED".equals(o.getStatus())) {
            // 挂过的单自己带着止损，挂着时改过的也算；当场成交的看计划里下单时写的
            BigDecimal stop = o.getStopLosses() != null ? o.getStopLosses().getFirst().getPrice()
                    : rung == null ? null : rung.getStop();
            String price = Decimals.plain(o.getFilledPrice());
            String withStop = stop == null ? "" : CHANGE.withStop(Decimals.plain(stop));
            String what;
            if (opening) {
                what = CHANGE.opened(side, qty, price, withStop);
            } else if (rung != null && !rung.isAdd()) {
                what = CHANGE.sameBatch(side, qty, price, withStop);
            } else {
                what = CHANGE.added(side, qty, price, withStop);
            }
            out.add(new Change(o.getSymbol(), done, Rank.TRADE, o.getOrderId(), what));
        }
    }

    /**
     * 一张平仓单。
     *
     * @param settled 这一张把仓位了结了的给那个仓位，时刻也用仓位的：连带撤掉的挂单和它是同一刻，排得出先后；只平掉一部分的为 null
     */
    private static void exit(FuturesOrderResponse o, FuturesPositionDTO settled, List<Change> out) {
        String manner = switch (o.getStatus()) {
            case "STOP_LOSS" -> TRADE.closedStopLoss();
            case "TAKE_PROFIT" -> TRADE.closedTakeProfit();
            case "LIQUIDATED" -> TRADE.closedLiquidated();
            default -> TRADE.closedManual();
        };
        out.add(new Change(o.getSymbol(), DbTime.msOf(settled == null ? o.getCreatedAt() : settled.getUpdatedAt()), Rank.TRADE,
                o.getOrderId(), CHANGE.closed(manner, o.getOrderSide().substring("CLOSE_".length()),
                Decimals.plain(o.getQuantity()), Decimals.plain(o.getFilledPrice()), settled == null ? ""
                        : CHANGE.settled(SGT.shortFormat(DbTime.msOf(settled.getCreatedAt())), Decimals.plain(settled.getEntryPrice()),
                        settled.getClosedPnl().setScale(2, RoundingMode.HALF_UP).toPlainString()))));
    }

    /** 委托人标了不算数 */
    private static boolean ignored(AiTraderPlan plan) {
        return Boolean.TRUE.equals(plan.getStale());
    }
}
