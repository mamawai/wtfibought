package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.toolkit.Decimals;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.ChangeLog;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.mawai.wiibagent.trader.TradeWords.TRADE;
import static com.mawai.wiibagent.trader.wakeup.BeforeActingWords.CHECK;

/**
 * 交易决策段问题前面的【动手前对照】：把它先前写的、这一轮写的和现在的账户摆在一起，一个币一段，只列事实。
 * 每个币有得对照的才列：上次写的等待；写了震荡的，现价在它写的区间里什么位置，上次写了、这一轮不写了的对上次那个区间；
 * 还拿着的仓位，下单时、最近一次加仓时写的和这一轮写的；还挂着的入场单，下单时写的和这一轮写的；这两样的每一档止盈在区间里面还是外面；
 * 近 8 小时 4h 看法怎么改过来的、每次改的时候什么价；这一轮改了 4h 看法的，它自己标的证伪线里还没命中的。
 */
final class BeforeActing {

    private static final long FLIPS_MS = 8 * 3_600_000L;
    private static final long MINUTE_MS = 60_000L;

    /**
     * 这一轮开头它说过的和拿着的。
     *
     * @param segments  这一轮管的币各自最近一次写下的结论段，等待和上次写的区间从里面取
     * @param views     本局定下过的看法，全部币，按先后
     * @param positions 开头时的持仓
     * @param live      开头时活着的计划
     * @param armed     开头时还在盯的条件
     */
    record Said(Map<String, WakeObservation.Segment> segments, List<AiTraderView> views, List<FuturesPositionDTO> positions,
                List<AiTraderPlan> live, List<AiTraderWatch> armed) {
    }

    private BeforeActing() {
    }

    /**
     * 一个币都没有可对照的（多半是本局第一轮）返回空串。
     *
     * @param symbols      这一轮管的币
     * @param now          这一轮看法块里写的，没读到的币不在里面
     * @param marks        刚拉的标记价
     * @param account      刚取的账户快照，持仓、挂单和还在盯的条件从里面看
     * @param at           进交易决策段那一刻
     * @param decisionText 上次写的区间用它从结论段里读
     */
    static String text(Collection<String> symbols, Said said, Map<String, DecisionText.View> now, Map<String, BigDecimal> marks,
                       JsonNode account, long at, DecisionText decisionText) {
        JsonNode held = account.path("positions");
        Set<Long> pending = new HashSet<>();
        account.path("pendingOrders").forEach(o -> pending.add(o.path("orderId").asLong()));
        StringBuilder coins = new StringBuilder();
        for (String symbol : symbols.stream().sorted().toList()) {
            DecisionText.View view = now.get(symbol);
            List<AiTraderView> written = said.views().stream().filter(v -> symbol.equals(v.getSymbol())).toList();
            List<String> lines = new ArrayList<>();
            WakeObservation.Segment last = said.segments().get(symbol);
            String waiting = last == null ? null : WakeObservation.waiting(last);
            if (waiting != null) {
                lines.add(CHECK.waiting(SGT.shortFormat(last.wakeTime()), waiting));
            }
            BigDecimal mark = marks.get(symbol);
            boolean ranging = view != null && AiTraderView.RANGING.equals(view.regime());
            boolean rangeRead = rangeRead(view, mark);
            if (rangeRead) {
                lines.add(CHECK.range(Decimals.plain(view.low()), Decimals.plain(view.high()), point(view, mark)));
            } else if (ranging && (mark != null || view.low() == null)) {
                lines.add(CHECK.rangeUnread());
            } else if (!ranging && view != null && view.regime() != null && last != null) {
                // 上次写的是震荡、这一轮改口了的，把上次那个区间摆出来
                DecisionText.View before = decisionText.view(last.body());
                if (rangeRead(before, mark)) {
                    lines.add(CHECK.rangeBefore(Decimals.plain(before.low()), Decimals.plain(before.high()),
                            SGT.shortFormat(last.wakeTime()), point(before, mark), regimeWord(view.regime())));
                }
            }
            String thisRound = CHECK.wrote(dirWord(view == null ? null : view.dir4h()), regimeWord(view == null ? null : view.regime()), "");
            for (JsonNode p : held) {
                if (symbol.equals(p.path("symbol").asString())) {
                    position(p, said, thisRound, rangeRead ? view : null, lines);
                }
            }
            // 还挂着的入场单：一个方向一行，看最近下的那张
            said.live().stream().filter(plan -> symbol.equals(plan.getSymbol())).forEach(plan ->
                    PlanEntry.read(plan).stream().filter(e -> pending.contains(e.getOrderId()) && noted(e))
                            .max(Comparator.comparingLong(PlanEntry::getPlacedAt))
                            .ifPresent(e -> lines.add(CHECK.ordered(CHECK.resting(plan.getSide()), SGT.shortFormat(e.getPlacedAt()),
                                    wrote(e), "", thisRound))));
            if (rangeRead) {
                restingTargets(symbol, account.path("pendingOrders"), view, lines);
            }
            String dir4h = view == null ? null : view.dir4h();
            String flips = flips(written, dir4h, at);
            if (flips != null) {
                lines.add(CHECK.flips(flips));
            }
            String notFalsified = notFalsified(symbol, said, written, dir4h, account.path("watches"));
            if (!notFalsified.isEmpty()) {
                lines.add(CHECK.notFalsified(notFalsified));
            }
            if (!lines.isEmpty()) {
                coins.append(CHECK.coin(symbol, Decimals.price(mark))).append('\n').append(String.join("\n", lines)).append('\n');
            }
        }
        if (coins.isEmpty()) {
            return "";
        }
        List<String> positions = new ArrayList<>();
        held.forEach(p -> positions.add(p.path("symbol").asString() + " " + p.path("side").asString() + " "
                + Decimals.plain(p.path("quantity").asDecimal())));
        return CHECK.header() + "\n" + (positions.isEmpty() ? "" : CHECK.held(String.join(" / ", positions)) + "\n") + coins;
    }

    /** 写的是震荡、区间也读到了。和现价差着一倍以上的是读错了：写成了 44.9-45.9k，或者把「近 3-5 天」当成了价 */
    private static boolean rangeRead(DecisionText.View v, BigDecimal mark) {
        return v != null && AiTraderView.RANGING.equals(v.regime()) && mark != null && v.low() != null
                && v.high().multiply(BigDecimal.TWO).compareTo(mark) > 0 && mark.multiply(BigDecimal.TWO).compareTo(v.low()) > 0;
    }

    /** 现价在写的那个区间里百分之几的位置 */
    private static String point(DecisionText.View v, BigDecimal mark) {
        return mark.subtract(v.low()).multiply(BigDecimal.valueOf(100))
                .divide(v.high().subtract(v.low()), 0, RoundingMode.HALF_UP).toPlainString();
    }

    /**
     * 一个还拿着的仓位：下单时、最近一次加仓时写的和这一轮写的；写了震荡区间的，再列每一档止盈在区间里面还是外面。
     *
     * @param thisRound 这一轮写的
     * @param range     这一轮写的区间在它的 low、high 里，没写震荡或没读到为 null
     */
    private static void position(JsonNode p, Said said, String thisRound, DecisionText.View range, List<String> lines) {
        String side = p.path("side").asString();
        // 这一轮进行中限价单才成交出来的仓位，开头的持仓里没有它
        said.positions().stream().filter(o -> o.getId() == p.path("positionId").asLong()).findFirst().ifPresent(o -> {
            long opened = DbTime.msOf(o.getCreatedAt());
            List<PlanEntry> filled = said.live().stream()
                    .filter(plan -> plan.getSymbol().equals(o.getSymbol()) && plan.getSide().equals(side))
                    .flatMap(plan -> PlanEntry.read(plan).stream())
                    .filter(e -> "FILLED".equals(e.getStatus())).toList();
            // 把仓位开出来的那一档：成交之前就下了单
            filled.stream().filter(e -> e.getPlacedAt() <= opened).min(Comparator.comparing(PlanEntry::getClosedAt))
                    .filter(BeforeActing::noted).ifPresent(first -> {
                        // 后来又下的单才是加仓：开仓那次下单的几档前后脚挂出去，差不了一分钟
                        String added = filled.stream().filter(e -> e.getPlacedAt() - first.getPlacedAt() >= MINUTE_MS)
                                .max(Comparator.comparingLong(PlanEntry::getPlacedAt))
                                .map(e -> CHECK.added(SGT.shortFormat(e.getPlacedAt()), wrote(e))).orElse("");
                        lines.add(CHECK.ordered(CHECK.position(side), SGT.shortFormat(first.getPlacedAt()), wrote(first), added,
                                thisRound));
                    });
        });
        if (range != null && !p.path("takeProfits").isEmpty()) {
            lines.add(CHECK.targets(CHECK.position(side), String.join(" / ", against(p.path("takeProfits"), range))));
        }
    }

    /** 还挂着的入场单带的止盈，在这一轮写的区间里面还是外面：一个方向一行，几档挂单带着同一个价的只列一次 */
    private static void restingTargets(String symbol, JsonNode orders, DecisionText.View range, List<String> lines) {
        for (String side : List.of("LONG", "SHORT")) {
            Set<String> targets = new LinkedHashSet<>();
            for (JsonNode o : orders) {
                if (symbol.equals(o.path("symbol").asString()) && ("OPEN_" + side).equals(o.path("orderSide").asString())) {
                    targets.addAll(against(o.path("takeProfits"), range));
                }
            }
            if (!targets.isEmpty()) {
                lines.add(CHECK.targets(CHECK.resting(side), String.join(" / ", targets)));
            }
        }
    }

    /** 每一档止盈在这个区间里面还是外面，一档一句 */
    private static List<String> against(JsonNode takeProfits, DecisionText.View range) {
        List<String> out = new ArrayList<>();
        for (JsonNode target : takeProfits) {
            BigDecimal price = target.path("price").asDecimal();
            boolean outside = price.compareTo(range.low()) < 0 || price.compareTo(range.high()) > 0;
            out.add(outside ? CHECK.targetOutside(Decimals.plain(price)) : CHECK.targetInside(Decimals.plain(price)));
        }
        return out;
    }

    /** 这一档上记着下单时写的看法和论点；老计划的档没记，没得对照 */
    private static boolean noted(PlanEntry rung) {
        return rung.getPlayType() != null;
    }

    /** 下这一单时写的 4h 方向、行情判断和论点 */
    private static String wrote(PlanEntry rung) {
        // 引用的数据护栏不查，可能没写
        String thesis = rung.getSignalsUsed() == null ? "" : CHECK.thesis(ChangeLog.brief(rung.getSignalsUsed()));
        return CHECK.wrote(dirWord(rung.getDir4h()), regimeWord(rung.getMarketState()), CHECK.play(rung.getPlayType(), thesis));
    }

    /** 近 8 小时 4h 看法怎么改过来的，从窗口开始时在用的那个写到这一轮；没改过给 null */
    private static String flips(List<AiTraderView> written, String now, long at) {
        List<String> steps = new ArrayList<>();
        String dir = null;
        for (AiTraderView v : written) {
            if (v.getDir4h() == null || v.getDir4h().equals(dir)) {
                continue;
            }
            dir = v.getDir4h();
            if (TraderViews.settledAt(v) < at - FLIPS_MS) {
                steps.clear();
                steps.add(dirWord(dir));
            } else {
                String time = SGT.shortFormat(TraderViews.settledAt(v));
                steps.add(v.getDecidedPrice() == null ? CHECK.flipAt(dirWord(dir), time)
                        : CHECK.flipAtMark(dirWord(dir), time, Decimals.price(v.getDecidedPrice())));
            }
        }
        if (now != null && !now.equals(dir)) {
            steps.add(CHECK.flipNow(dirWord(now)));
        }
        return steps.size() < 2 ? null : String.join("→", steps);
    }

    /**
     * 这一轮改了 4h 看法的：它标成证伪线、到现在还没命中的条件，带是哪一轮布的；没改的、一条都没有的是空串。
     * 只列开头就在盯、现在也还在盯的：这一轮中间命中了的、第一段里换掉了的都不在里面
     *
     * @param now     这一轮写的 4h 方向
     * @param watches 现在还在盯的，账户快照里的
     */
    private static String notFalsified(String symbol, Said said, List<AiTraderView> written, String now, JsonNode watches) {
        String before = written.stream().map(AiTraderView::getDir4h).filter(Objects::nonNull).reduce((a, b) -> b).orElse(null);
        if (now == null || before == null || now.equals(before)) {
            return "";
        }
        return said.armed().stream()
                .filter(w -> symbol.equals(w.getForSymbol()) && Boolean.TRUE.equals(w.getFalsifies()) && watching(w, watches))
                .map(w -> CHECK.falsifier(w.getSymbol(), WatchText.armed(w), SGT.shortFormat(w.getCreatedWakeTime())))
                .collect(Collectors.joining(" / "));
    }

    /** 这条现在还在盯：快照里没有编号，按为哪个币布的、哪种条件、什么价位认 */
    private static boolean watching(AiTraderWatch w, JsonNode watches) {
        for (JsonNode row : watches) {
            if (w.getForSymbol().equals(row.path("forSymbol").asString()) && w.getKind().equals(row.path("kind").asString())
                    && w.getLevel().compareTo(row.path("level").asDecimal()) == 0) {
                return true;
            }
        }
        return false;
    }

    private static String dirWord(String dir) {
        return dir == null ? TRADE.marketStateNone() : TraderViews.dirWord(dir);
    }

    private static String regimeWord(String regime) {
        return regime == null ? TRADE.marketStateNone() : TraderViews.regimeWord(regime);
    }
}
