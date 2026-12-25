package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TradeGuard;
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
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.mawai.wiibagent.trader.ChangeLogWords.CHANGE;
import static com.mawai.wiibagent.trader.MarkWords.MARK;
import static com.mawai.wiibagent.trader.TradeWords.TRADE;
import static com.mawai.wiibagent.trader.trade.PlanWords.PLAN;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 变动记录：一个 trader 本局一段时间里改过的看法、挂过撤过的单、成交、移过的止损止盈、平掉的仓，按币分开、按发生的先后排，一件一行。
 * 动了仓位的行以「仓位」开头，开仓、加仓、平仓写明做完还剩多少；它自己写过的原因和破例接在行尾。
 * 两处用：开场白里每个币段下面那一块（{@link #recent}），和查询工具 change_log（{@link ChangeLogTool}）。
 * 每次都整段重读：挂单成交平仓看 sim 的订单，移止损止盈看计划的修订史，改看法看看法表。委托人标了不算数的单子不列。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ChangeLog {

    /** 开场白里动了仓位的（开仓、加仓、平仓、移止损止盈）列近多久的，别的变动列近多久的 */
    private static final long TRADES_MS = 24 * 3_600_000L;
    private static final long OTHERS_MS = 8 * 3_600_000L;
    private static final long MINUTE_MS = 60_000L;
    /** 工具一次最多给几行 */
    static final int MAX_ROWS = 200;
    /** 工具取多少笔已平仓位：sim 一次最多给这么多 */
    private static final int CLOSED_LIMIT = 500;
    /** 同一件事在仓位和订单上记的两个时刻，最多差几十毫秒 */
    private static final long SAME_EVENT_MS = 1_000L;
    /** 平仓的理由在平仓单之后才记进修订史，最多晚这么久：sim 一次下单连重试最坏约 22 秒 */
    private static final long CLOSE_REASON_MS = 30_000L;
    /** 一句原因最多给多长，多的截掉：中文按字数，别的语言按字符数。交易工具的说明里写着这两个数 */
    private static final int NOTE_MAX_ZH = 100;
    private static final int NOTE_MAX = 240;

    /** 修订史里算变动的三种，和平仓的两种。类型存的是当时那门语言的字，两门都认；库里旧的英文移止盈存的是 target moved，也认 */
    private static final Set<String> MOVES = Stream.concat(
            inBothLangs(PLAN::reviseMoveStop, PLAN::reviseMoveTarget, PLAN::revisePresetMoveStop).stream(),
            Stream.of("target moved")).collect(Collectors.toUnmodifiableSet());
    private static final Set<String> CLOSES = inBothLangs(PLAN::reviseClose, PLAN::revisePresetClose);

    /** 一条看法里的三项：4h 方向、24h 方向、行情类型 */
    private static final List<Function<AiTraderView, String>> ITEMS =
            List.of(AiTraderView::getDir4h, AiTraderView::getDir24h, AiTraderView::getRegime);

    @SafeVarargs
    private static Set<String> inBothLangs(Supplier<String>... words) {
        return Arrays.stream(AgentLang.values())
                .flatMap(lang -> Arrays.stream(words).map(word -> LangScope.call(lang, word::get)))
                .collect(Collectors.toUnmodifiableSet());
    }

    /** 同一毫秒里谁在前：先看法，再成交和平仓，其余的（挂单、撤单、移止损止盈）最后 */
    private enum Rank { VIEW, TRADE, REST }

    /**
     * 一件变动。写成一行是：开头、这一笔、单子的条件、做完之后什么样、原因，没有的那段是空串
     *
     * @param position 动了仓位的是哪个仓位；看法、挂单、撤单为 null
     */
    private record Change(String symbol, long at, Rank rank, long id, String head, String what, String terms, String after,
                          String note, Long position) {

        /** 同一分钟里紧接着的同一种动作：一次挂的几档、一次撤的几张 */
        boolean sameBatch(Change next) {
            return at / MINUTE_MS == next.at / MINUTE_MS && head.equals(next.head) && terms.equals(next.terms) && note.equals(next.note);
        }

        /** 并成一行：几笔都列出来，做完之后什么样看后面那笔 */
        Change with(Change next) {
            return new Change(symbol, at, rank, id, head, what + " / " + next.what, terms, next.after, note, position);
        }
    }

    /** 一个仓位走到某一笔时的数量和均价；ordered 是把它开出来的那张单下单的时刻 */
    private record Holding(BigDecimal qty, BigDecimal average, long ordered) {

        Holding plus(BigDecimal more, BigDecimal price) {
            BigDecimal total = qty.add(more);
            return new Holding(total, qty.multiply(average).add(more.multiply(price)).divide(total, 8, RoundingMode.HALF_UP), ordered);
        }

        Holding minus(BigDecimal less) {
            return new Holding(qty.subtract(less), average, ordered);
        }
    }

    private final SimTradeClient simTradeClient;
    private final TraderPlanStore planStore;
    private final TraderViews traderViews;

    /** 墙钟注入点：工具不填 to 时按它算 */
    LongSupplier nowMs = System::currentTimeMillis;

    /**
     * 开场白里各币的变动，按币给行，没动过的币不在里面：动了仓位的列近 24 小时的，现在还拿着的仓位从开仓那一笔列起；
     * 别的列近 8 小时的；可交易的币现在在用的看法更早定下的也列，只写还在用的那几项。sim 这次没答上来给 null，不挡唤醒。
     *
     * @param symbol 单币轮只给这个币的；整盘轮为 null，全给
     * @param closed 本局已平仓位
     * @param plans  本局全部计划
     * @param views  本局 asOf 之前定下的看法（{@link TraderViews#settled}）
     * @param asOf   截止时刻：开始取账户之前那一刻，之后才成交的账户里不一定看得到
     */
    public Map<String, List<String>> recent(AiTrader t, String symbol, List<FuturesPositionDTO> open,
                                            Supplier<List<FuturesPositionDTO>> closed, List<AiTraderPlan> plans,
                                            List<AiTraderView> views, long asOf) {
        long trades = asOf - TRADES_MS;
        Set<Long> held = open.stream().map(FuturesPositionDTO::getId).collect(Collectors.toSet());
        Set<String> tradable = WakeScope.tradableOf(t);
        List<Set<Long>> inUse = ITEMS.stream().map(item -> inUse(views, item)).toList();
        List<Change> said = views(views, (v, i) -> TraderViews.settledAt(v) >= asOf - OTHERS_MS
                || tradable.contains(v.getSymbol()) && inUse.get(i).contains(v.getId()));
        try {
            return rows(changes(t, symbol, open, closed.get(), plans, said, Math.min(trades, firstOpened(open.stream())), asOf,
                    c -> c.rank() == Rank.VIEW || c.at() >= asOf - OTHERS_MS
                            || c.position() != null && (c.at() >= trades || held.contains(c.position()))));
        } catch (Exception e) {
            log.warn("[ChangeLog] 变动记录没取到 traderId={} msg={}", t.getId(), e.toString());
            return null;
        }
    }

    /** 各币现在在用的这一项看法是哪一条定下的 */
    private static Set<Long> inUse(List<AiTraderView> settled, Function<AiTraderView, String> item) {
        Map<String, AiTraderView> last = new HashMap<>();
        settled.stream().filter(v -> item.apply(v) != null)
                .forEach(v -> last.merge(v.getSymbol(), v, (was, now) -> item.apply(was).equals(item.apply(now)) ? was : now));
        return last.values().stream().map(AiTraderView::getId).collect(Collectors.toSet());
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
                本局一段时间里的变动记录：改看法（4h、24h 方向和行情类型）、挂单、成交、撤单、移止损和止盈、平仓，带你当时写的原因和破例，
                一件一行，按币分开、按发生的先后排，和开场白各币的【近 24 小时你自己的开平仓和变动】是同一种写法。只有本局的。
                from、to 是新加坡时间 yyyy-MM-dd HH:mm，含 from 那一刻、不含 to 那一刻；to 不填是到现在，symbol 不填是全部币。
                一次最多 200 行，从 from 那头列起。remaining 是没列完还剩几行，没列完时 next 是接着查要填的 from。""",
              en = """
                What changed over a stretch of this game: views (4h and 24h direction and market type), limit orders placed, fills,
                cancellations, stop and take-profit moves, and closes, with the reasons and off-plan notes you wrote then, one item
                per line, by symbol and in the order they happened, written the same way as each symbol's [Your own opens and
                closes, last 24h, and other changes] in the opening message. This game only.
                `from` and `to` are Singapore time yyyy-MM-dd HH:mm; the `from` moment is included and the `to` moment is not.
                Without `to` it runs to the present, and without symbol it covers every symbol.
                At most 200 rows at a time, listed from the `from` end. remaining is how many rows were not listed; when some
                were not, `next` is the value to pass as `from` to go on.""")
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
                planStore.listAll(t.getId(), t.getRoundNo()), views(traderViews.settled(t, end), (_, _) -> true), start, end,
                c -> c.at() >= start);
        // 币码写错也是一行都查不到，要和"这个币没动过"分开；换掉的老币在记录里还有，查得到就照给
        if (all.isEmpty() && only != null && !WakeScope.tradableOf(t).contains(only)) {
            throw new IllegalArgumentException(CHANGE.unknownSymbol(only, t.getSymbols()));
        }
        // 全部币混在一起截，截在整分钟上：同一分钟的不拆开，从 next 接着查才不漏也不重
        Long next = all.size() <= MAX_ROWS ? null : Math.floorDiv(all.get(MAX_ROWS).at(), MINUTE_MS) * MINUTE_MS;
        List<Change> listed = next == null ? all : all.stream().filter(c -> c.at() < next).toList();
        ObjectNode out = MAPPER.createObjectNode().put("from", SGT.format(start)).put("to", SGT.format(end));
        ArrayNode lines = out.putArray("rows");
        rows(listed).forEach((coin, own) -> {
            lines.add("[" + coin + "]");
            own.forEach(lines::add);
        });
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

    /** 按币分开成行，各币保持先后。同一句原因、破例只写在最早那行（一次下单分几次成交、一次撤几张）；看法的每行都写 */
    private static Map<String, List<String>> rows(List<Change> changes) {
        Map<String, List<String>> out = new TreeMap<>();
        Set<List<String>> told = new HashSet<>();
        for (Change c : changes) {
            boolean repeated = !told.add(List.of(c.symbol(), c.note())) && c.rank() != Rank.VIEW;
            out.computeIfAbsent(c.symbol(), _ -> new ArrayList<>()).add(CHANGE.row(SGT.shortFormat(c.at()), c.head(), c.what(),
                    c.terms(), c.after(), repeated ? "" : c.note()));
        }
        return out;
    }

    /**
     * to 之前要列的变动，按先后，同一分钟里紧接着的同一种动作并成一件；symbol 为 null 是全部币。
     *
     * @param said  改看法的那些
     * @param from  订单从哪一刻取起
     * @param shown 哪些要列
     */
    private List<Change> changes(AiTrader t, String symbol, List<FuturesPositionDTO> open, List<FuturesPositionDTO> closed,
                                 List<AiTraderPlan> plans, List<Change> said, long from, long to, Predicate<Change> shown) {
        List<Change> all = new ArrayList<>(said);
        moves(plans, all);
        orders(t, open, closed, plans, from, to, all);
        List<Change> out = new ArrayList<>();
        // 各币最近一件排在 out 的第几个
        Map<String, Integer> last = new HashMap<>();
        all.stream()
                .filter(c -> c.at() < to && (symbol == null || symbol.equals(c.symbol())) && shown.test(c))
                .sorted(Comparator.comparingLong(Change::at).thenComparing(Change::rank).thenComparingLong(Change::id))
                .forEach(c -> {
                    Integer i = last.get(c.symbol());
                    if (i != null && out.get(i).sameBatch(c)) {
                        out.set(i, out.get(i).with(c));
                    } else {
                        last.put(c.symbol(), out.size());
                        out.add(c);
                    }
                });
        return out;
    }

    /**
     * 改看法：4h、24h 方向和行情类型各找各的上一次，这次没写的那项不算改。
     *
     * @param listed 哪条看法的第几项要列
     */
    private static List<Change> views(List<AiTraderView> settled, BiPredicate<AiTraderView, Integer> listed) {
        List<Change> out = new ArrayList<>();
        Map<String, String[]> current = new HashMap<>();
        for (AiTraderView v : settled) {
            String[] was = current.computeIfAbsent(v.getSymbol(), _ -> new String[ITEMS.size()]);
            List<String> items = new ArrayList<>();
            for (int i = 0; i < was.length; i++) {
                String now = ITEMS.get(i).apply(v);
                if (now == null || now.equals(was[i])) {
                    continue;
                }
                if (listed.test(v, i)) {
                    items.add(CHANGE.viewItem(i == 0 ? "4h" : i == 1 ? "24h" : MARK.viewMarket(),
                            was[i] == null ? "" : viewWord(i, was[i]) + "→", viewWord(i, now)));
                }
                was[i] = now;
            }
            if (!items.isEmpty()) {
                out.add(new Change(v.getSymbol(), TraderViews.settledAt(v), Rank.VIEW, v.getId(), CHANGE.view(),
                        String.join(CHANGE.viewSep(), items),
                        v.getDecidedPrice() == null ? "" : CHANGE.viewPrice(Decimals.price(v.getDecidedPrice())), "",
                        because(v.getReason()), null));
            }
        }
        return out;
    }

    /** 看法里第 i 项的叫法：前两项是方向，第三项是行情类型 */
    private static String viewWord(int i, String code) {
        return i < 2 ? TraderViews.dirWord(code) : TraderViews.regimeWord(code);
    }

    /** 移止损、移止盈：内容照修订史原样写。续立的计划抄着旧计划的修订，同一条只算原来那份的 */
    private static void moves(List<AiTraderPlan> plans, List<Change> out) {
        Set<List<Object>> seen = new HashSet<>();
        for (AiTraderPlan plan : plans.stream().sorted(Comparator.comparing(AiTraderPlan::getId)).toList()) {
            for (JsonNode r : revisions(plan)) {
                String type = r.path("type").asString();
                long at = r.path("time").asLong();
                String change = r.path("change").asString();
                if (MOVES.contains(type) && seen.add(List.of(plan.getSymbol(), at, type, change)) && !ignored(plan)) {
                    out.add(new Change(plan.getSymbol(), at, Rank.REST, plan.getId(), CHANGE.position(type, plan.getSide()), change,
                            "", "", because(r.path("reason").asString(null)), plan.getPositionId()));
                }
            }
        }
    }

    private static List<JsonNode> revisions(AiTraderPlan plan) {
        return plan.getRevisionsJson() == null ? List.of()
                : List.of(MAPPER.readValue(plan.getRevisionsJson(), JsonNode[].class));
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
        // 不列的仓位：委托人标了不算数的，和 from 之前就了结了的——后一种的订单可能只取到后半截，累出来的数量是错的
        Set<Long> skipped = TradePairing.pairAll(List.copyOf(positions.values()), plans).entrySet().stream()
                .filter(e -> ignored(e.getValue())).map(e -> e.getKey().getId()).collect(Collectors.toCollection(HashSet::new));
        closed.stream().filter(p -> DbTime.msOf(p.getUpdatedAt()) < from).forEach(p -> skipped.add(p.getId()));

        // 一笔做完剩多少、均价多少，要从开仓那一笔累起：这一段里还在的仓位，从最早开的那个开始取。
        // 平仓单比仓位了结晚写一点点，终点多放一点取，回头再按每件事自己的时刻筛
        long since = Math.min(from, firstOpened(Stream.concat(open.stream(),
                closed.stream().filter(p -> DbTime.msOf(p.getUpdatedAt()) >= from))));
        List<FuturesOrderResponse> orders = simTradeClient.getOrdersBetween(t.getSimUserId(), since, to + SAME_EVENT_MS).stream()
                .filter(o -> !ignoredOrders.contains(o.getOrderId()) && !skipped.contains(o.getPositionId()))
                .sorted(Comparator.comparingLong(ChangeLog::doneAt).thenComparing(FuturesOrderResponse::getOrderId)).toList();
        Map<Long, Long> lastExits = orders.stream().filter(o -> o.getOrderSide().startsWith("CLOSE_"))
                .collect(Collectors.toMap(FuturesOrderResponse::getPositionId, FuturesOrderResponse::getOrderId, Math::max));
        Set<Long> settled = closed.stream().filter(p -> DbTime.msOf(p.getUpdatedAt()) < to)
                .map(p -> lastExits.get(p.getId())).collect(Collectors.toSet());
        Set<Long> held = open.stream().map(FuturesPositionDTO::getId).collect(Collectors.toSet());
        Map<Long, Holding> holdings = new HashMap<>();
        for (FuturesOrderResponse o : orders) {
            if (o.getOrderSide().startsWith("CLOSE_")) {
                Holding left = holdings.computeIfPresent(o.getPositionId(), (_, h) -> h.minus(o.getQuantity()));
                exit(o, settled.contains(o.getOrderId()) ? positions.get(o.getPositionId()) : null, left, plans, out);
            } else {
                long placed = DbTime.msOf(o.getCreatedAt());
                boolean toAdd = positions.values().stream().anyMatch(p -> p.getSymbol().equals(o.getSymbol())
                        && o.getOrderSide().equals("OPEN_" + p.getSide()) && DbTime.msOf(p.getCreatedAt()) < placed
                        && (held.contains(p.getId()) || DbTime.msOf(p.getUpdatedAt()) > placed));
                entry(o, toAdd, rungs.get(o.getOrderId()), holdings, out);
            }
        }
    }

    /** 这几个仓位里最早开仓的时刻；开仓那张单的时刻比仓位的创建时刻可能早一点点，往前多放一点。一个仓位都没有给最大值 */
    private static long firstOpened(Stream<FuturesPositionDTO> positions) {
        return positions.mapToLong(p -> DbTime.msOf(p.getCreatedAt()) - SAME_EVENT_MS).min().orElse(Long.MAX_VALUE);
    }

    /** 一张单做完的时刻：平仓单是创建那一刻，开仓单是成交或撤掉那一刻 */
    private static long doneAt(FuturesOrderResponse o) {
        return DbTime.msOf(o.getOrderSide().startsWith("CLOSE_") ? o.getCreatedAt() : o.getUpdatedAt());
    }

    /**
     * 一张开仓单：挂单、成交、撤单。还挂着或正在触发的只有挂单
     *
     * @param toAdd    挂的时候这个币这个方向已经有仓位
     * @param rung     计划里的这一档，没有逐档记录的老计划为 null
     * @param holdings 各仓位走到这一刻的数量和均价，成交的往上加
     */
    private static void entry(FuturesOrderResponse o, boolean toAdd, PlanEntry rung, Map<Long, Holding> holdings, List<Change> out) {
        String side = o.getOrderSide().substring("OPEN_".length());
        String qty = Decimals.plain(o.getQuantity());
        String departure = rung == null ? null : rung.departure();
        String offPlan = departure == null ? "" : CHANGE.offPlan(brief(departure));
        // 挂过的限价单才有冻结金额，挂上就成交的没有，不算挂过
        if (o.getFrozenAmount() != null) {
            out.add(new Change(o.getSymbol(), DbTime.msOf(o.getCreatedAt()), Rank.REST, o.getOrderId(),
                    toAdd ? CHANGE.placedToAdd(side) : CHANGE.placed(side),
                    CHANGE.lot(qty, Decimals.plain(o.getLimitPrice())), "", "", offPlan, null));
        }
        if ("CANCELLED".equals(o.getStatus())) {
            // USER 是它自己撤的或者预案撤的，理由记在那一档上；别的是平台撤的
            boolean own = "USER".equals(o.getCancelReason());
            out.add(new Change(o.getSymbol(), doneAt(o), Rank.REST, o.getOrderId(), CHANGE.cancelled(side),
                    CHANGE.lot(qty, Decimals.plain(o.getLimitPrice())),
                    own ? "" : CHANGE.cancelledBecause(TraderPlanStore.cancelReason(o.getCancelReason())), "",
                    own && rung != null ? because(rung.getReason()) : "", null));
        } else if ("FILLED".equals(o.getStatus())) {
            // 挂过的单自己带着止损，挂着时改过的也算；当场成交的看计划里下单时写的
            BigDecimal stop = o.getStopLosses() != null ? o.getStopLosses().getFirst().getPrice()
                    : rung == null ? null : rung.getStop();
            String terms = (stop == null ? "" : CHANGE.withStop(Decimals.plain(stop)))
                    + (rung == null || rung.getPlayType() == null ? ""
                    : CHANGE.withThesis(rung.getPlayType(), TradeGuard.marketName(rung.getMarketState())));
            // 这个仓位最早成交的那张把它开出来，之后的是加仓，或者同一次下单里晚一步成交的档：一次下单的几档前后脚挂出去，差不了一分钟
            long ordered = DbTime.msOf(o.getCreatedAt());
            Holding before = holdings.get(o.getPositionId());
            Holding now = before == null ? new Holding(o.getQuantity(), o.getFilledPrice(), ordered)
                    : before.plus(o.getQuantity(), o.getFilledPrice());
            holdings.put(o.getPositionId(), now);
            String kind = before == null ? CHANGE.opened()
                    : Math.abs(ordered - before.ordered()) < MINUTE_MS ? CHANGE.sameBatch() : CHANGE.added();
            out.add(new Change(o.getSymbol(), doneAt(o), Rank.TRADE, o.getOrderId(), CHANGE.position(kind, side),
                    CHANGE.lot(qty, Decimals.price(o.getFilledPrice())), terms,
                    before == null ? "" : CHANGE.total(Decimals.plain(now.qty()), Decimals.price(now.average())),
                    offPlan, o.getPositionId()));
        }
    }

    /**
     * 一张平仓单。
     *
     * @param settled 这一张把仓位了结了的给那个仓位，时刻也用仓位的：连带撤掉的挂单和它是同一刻，排得出先后；只平掉一部分的为 null
     * @param left    平完还剩多少；开仓那张没取到的（仓位太老，不在已平列表里）为 null
     */
    private static void exit(FuturesOrderResponse o, FuturesPositionDTO settled, Holding left, List<AiTraderPlan> plans,
                             List<Change> out) {
        String side = o.getOrderSide().substring("CLOSE_".length());
        String manner = switch (o.getStatus()) {
            case "STOP_LOSS" -> TRADE.closedStopLoss();
            case "TAKE_PROFIT" -> TRADE.closedTakeProfit();
            case "LIQUIDATED" -> TRADE.closedLiquidated();
            default -> TRADE.closedManual();
        };
        out.add(new Change(o.getSymbol(), settled == null ? doneAt(o) : DbTime.msOf(settled.getUpdatedAt()), Rank.TRADE,
                o.getOrderId(), CHANGE.position(manner, side),
                CHANGE.lot(Decimals.plain(o.getQuantity()), Decimals.price(o.getFilledPrice())), "",
                settled != null ? CHANGE.settled(SGT.shortFormat(DbTime.msOf(settled.getCreatedAt())),
                        Decimals.price(settled.getEntryPrice()),
                        settled.getClosedPnl().setScale(2, RoundingMode.HALF_UP).toPlainString())
                        : left == null ? "" : CHANGE.left(Decimals.plain(left.qty())),
                // 止损止盈和强平是平台平的，没有理由
                "FILLED".equals(o.getStatus()) ? because(closeReason(o, side, plans)) : "", o.getPositionId()));
    }

    /** 主动平仓、预案平仓时写的理由：这个币这个方向的修订史里，和这张平仓单时刻最近的那条平仓；没记下给 null */
    private static String closeReason(FuturesOrderResponse o, String side, List<AiTraderPlan> plans) {
        long at = doneAt(o);
        return plans.stream().filter(p -> p.getSymbol().equals(o.getSymbol()) && p.getSide().equals(side))
                .flatMap(p -> revisions(p).stream())
                .filter(r -> CLOSES.contains(r.path("type").asString()) && Math.abs(r.path("time").asLong() - at) < CLOSE_REASON_MS)
                .min(Comparator.comparingLong(r -> Math.abs(r.path("time").asLong() - at)))
                .map(r -> r.path("reason").asString(null)).orElse(null);
    }

    private static String because(String reason) {
        return reason == null || reason.isBlank() ? "" : CHANGE.because(brief(reason));
    }

    /** 它写过的一段话压成一行，太长的截掉后面 */
    public static String brief(String text) {
        String line = text.strip().replaceAll("\\s+", " ");
        int max = LangScope.current() == AgentLang.ZH ? NOTE_MAX_ZH : NOTE_MAX;
        return line.length() > max ? line.substring(0, max) + "…" : line;
    }

    /** 委托人标了不算数 */
    private static boolean ignored(AiTraderPlan plan) {
        return Boolean.TRUE.equals(plan.getStale());
    }
}
