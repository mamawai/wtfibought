package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.learning.TraderReminders;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.prompt.EconCalendarAssembler;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 一轮唤醒怎么走，和每一段的开场白怎么写。
 * <p>
 * 每一轮都先看盘后给经验，分两段：第一段给行情和账户，它在回复末尾写本轮看法块（每个币一行看法）；
 * 第二段（交易决策段）重拉账户和行情，把看法对上的行情经验和自己的毛病给它（记忆开关开着、有内容才给），它决定交易并按固定格式收尾。
 * 第一段不许开仓、加仓、反手，到交易决策段才放开。开了联网的整盘轮在两段之间多一段，独立判断要不要搜外部信息。
 * 单币轮也是两段，只管把它叫醒的那个币。权益回落警报叫醒的整盘轮走法和例行轮一样，只是开头报的是权益回落、第一段前面多问一句。
 * 一轮开头用 {@link #choose} 建好一个 {@link Flow}，之后循环和交易工具都只问它。
 */
@Component
@RequiredArgsConstructor
class WakeFlows {

    private final PromptCatalog prompts;
    private final WakeObservation wakeObservation;
    private final TriggerText triggerText;
    /** 【近期走势】块：整盘轮跟在快照后面，单币轮跟在这个币的行情后面 */
    private final RecentPriceAction recentPriceAction;
    /** 第一段末尾的看法块从这里读 */
    private final DecisionText decisionText;
    /** 交易决策段给的经验提醒 */
    private final TraderReminders reminders;

    /** 墙钟注入点：休眠提示的小时数、交易决策段的时刻和快照按它算 */
    LongSupplier nowMs = System::currentTimeMillis;

    /**
     * 一轮开头备好的素材，走法和成文都从这里取。
     *
     * @param scope     这一轮管哪些币
     * @param triggers  把它叫醒的触发，空＝例行或手动轮
     * @param pack      观察包
     * @param calendar  财经日历块，null＝整块缺席；单币轮不带
     * @param ownerNote 委托人留言段，空串＝没有；只有按点的例行轮和手动轮带
     * @param quotes    开场那一刻拉的各币标记价和资金费率
     * @param overview  单币轮的账户概况；整盘轮是空串
     * @param busyNote  整盘轮里的一句：此刻另有单币轮在处理哪几个币；没有是空串
     */
    record Brief(AiTrader trader, WakeScope scope, AgentLang lang, long wakeTime, List<WakeTrigger> triggers,
                 List<WakeObservation.RecentWake> recent, WakeObservation.Pack pack, String calendar, String ownerNote,
                 Map<String, JsonNode> quotes, String overview, String busyNote) {

        /** 整盘轮开场白里的观察包：后面跟上别的轮正在处理哪几个币 */
        String bookObservation() {
            return pack.text() + busyNote;
        }
    }

    Flow choose(Brief brief, boolean webSearch) {
        return new Flow(brief, webSearch);
    }

    /** 一轮走到哪一段：看盘写看法、要不要搜（只有联网的整盘轮）、交易决策、收完了 */
    private enum Stage { VIEWS, SEARCH, DECISION, FINISH }

    /** 一轮的走法：开场白、后面几段、能不能开仓、正文取哪几段，循环和交易工具都问它 */
    final class Flow {
        private final Brief b;
        private final boolean webSearch;
        private Stage stage = Stage.VIEWS;
        /** 模型上一条回复要了工具：交易决策段里还要工具就是预算在工具边用完了，要给它收尾那一段 */
        private boolean lastReplyUsedTools;
        /** 交易决策段之前模型写的字：看法块从里面读，有几块取最后一块 */
        private final StringBuilder partOne = new StringBuilder();

        private Flow(Brief b, boolean webSearch) {
            this.b = b;
            this.webSearch = webSearch;
        }

        /** 第一段的开场白 */
        String opening() {
            return b.scope().single() ? singleOpening(b) : bookOpening(b, searching());
        }

        /**
         * 模型纯文本答完一段（或预算在工具边用完）时问一次：返回下一段的开场白，空就结束这一轮。
         *
         * @param budgetExhausted 模型调用只剩最后一次或已到上限：下一段只能收尾，再要工具只会拿到未执行占位
         * @param account         现取一份账户快照，交易决策段要用
         */
        Optional<UserMessage> next(boolean budgetExhausted, Supplier<String> account) {
            if (stage == Stage.FINISH || stage == Stage.DECISION && !lastReplyUsedTools) {
                return Optional.empty();
            }
            AgentLang lang = b.lang();
            if (budgetExhausted) {
                String skipped = stage == Stage.VIEWS && searching() ? prompts.get(lang, "trader.wake.searchSkipped") + '\n' : "";
                stage = Stage.FINISH;
                String mark = prompts.get(lang, "trader.mark.conclusion");
                // 单币轮的收尾只写那个币
                String closing = b.scope().single()
                        ? prompts.get(lang, "trader.wake.single.exhausted", Map.of("symbol", b.scope().symbol(),
                                "mark", mark, "unchanged", prompts.get(lang, "trader.mark.unchanged")))
                        : prompts.get(lang, "trader.wake.exhausted", Map.of("mark", mark));
                return Optional.of(new UserMessage(skipped + closing));
            }
            if (stage == Stage.VIEWS && searching()) {
                stage = Stage.SEARCH;
                return Optional.of(new UserMessage(prompts.get(lang, "trader.wake.searchQuestion")));
            }
            stage = Stage.DECISION;
            return Optional.of(new UserMessage(decision(account.get())));
        }

        /** 现在能不能开仓、加仓、反手：交易决策段才许 */
        boolean openingAllowed() {
            return stage == Stage.DECISION;
        }

        /** 决策正文只取最后一段（联网的整盘轮，搜索过程留在现场），还是各段都留 */
        boolean finalStageOnly() {
            return searching();
        }

        /** 模型每答一条知会一声 */
        void replied(AssistantMessage reply) {
            lastReplyUsedTools = reply.hasToolCalls();
            if (stage == Stage.VIEWS || stage == Stage.SEARCH) {
                partOne.append(reply.getText()).append('\n');
            }
        }

        /** 这一轮中间有没有判断要不要搜的那一段 */
        private boolean searching() {
            return webSearch && !b.scope().single();
        }

        /** 交易决策段：重拉的账户和行情（计划对账仍只在唤醒开头做）、经验提醒、这一段的问题 */
        private String decision(String account) {
            AgentLang lang = b.lang();
            long now = nowMs.getAsLong();
            StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.wake.tradingHeader", Map.of("time", SGT.shortFormat(now))))
                    .append('\n').append(account).append('\n');
            if (b.scope().single()) {
                String symbol = b.scope().symbol();
                sb.append(wakeObservation.coinQuotes(symbol,
                        wakeObservation.quotes(Set.copyOf(List.of(symbol, WakeObservation.BENCHMARK))), now, lang));
            } else {
                String snapshot = wakeObservation.snapshot(wakeObservation.quotes(WakeObservation.board(b.scope().tradable())),
                        b.scope().tradable(), now, lang);
                if (!snapshot.isEmpty()) {
                    sb.append(prompts.get(lang, "trader.wake.snapshotHeader")).append('\n').append(snapshot);
                }
            }
            sb.append(experience());
            String mark = prompts.get(lang, "trader.mark.conclusion");
            if (!b.scope().single()) {
                return sb.append(prompts.get(lang, "trader.wake.routineScope")).append('\n')
                        .append(prompts.get(lang, "trader.wake.tradingQuestion", Map.of("mark", mark))).toString();
            }
            String symbol = b.scope().symbol();
            sb.append(prompts.get(lang, "trader.wake.single.decide", Map.of("symbol", symbol))).append('\n');
            if (webSearch) {
                sb.append(prompts.get(lang, "trader.wake.single.search", Map.of("symbol", symbol))).append('\n');
            }
            return sb.append(prompts.get(lang, "trader.wake.single.closing", Map.of("symbol", symbol,
                    "mark", mark, "unchanged", prompts.get(lang, "trader.mark.unchanged")))).toString();
        }

        /**
         * 经验提醒：看法块里每个币的看法对上一种行情，拿去挑行情经验，毛病都给；记忆开关关着、或一条都给不出来是空串。
         * 看法块里读不到看法的币先点名一句
         */
        private String experience() {
            if (!b.trader().getReviewEnabled()) {
                return "";
            }
            AgentLang lang = b.lang();
            Map<String, DecisionText.View> views = decisionText.roundViews(partOne.toString(), lang);
            Map<String, TraderReminders.Regime> regimes = new LinkedHashMap<>();
            List<String> unread = new ArrayList<>();
            for (String symbol : b.scope().symbols().stream().sorted().toList()) {
                DecisionText.View view = views.get(symbol);
                if (view == null) {
                    unread.add(symbol);
                    continue;
                }
                TraderReminders.Regime regime = regimeOf(view);
                if (regime != null) {
                    regimes.put(symbol, regime);
                }
            }
            String text = reminders.forWake(b.trader(), regimes, lang);
            if (text == null) {
                return "";
            }
            String unreadLine = unread.isEmpty() ? "" : prompts.get(lang, "trader.wake.viewsUnread", Map.of(
                    "symbols", String.join(prompts.get(lang, "reminder.symbolSep"), unread),
                    "mark", prompts.get(lang, "trader.mark.views"))) + "\n";
            return "\n" + unreadLine + text + "\n\n";
        }
    }

    /** 看法对上的行情：单边按 4h 方向分下跌、上涨，震荡就是震荡；说不准、单边但 4h 方向不确定或没写的对不上 */
    private static TraderReminders.Regime regimeOf(DecisionText.View view) {
        if (AiTraderView.RANGING.equals(view.regime())) {
            return TraderReminders.Regime.RANGE;
        }
        if (!AiTraderView.TRENDING.equals(view.regime())) {
            return null;
        }
        return AiTraderView.DOWN.equals(view.dir4h()) ? TraderReminders.Regime.DOWN
                : AiTraderView.UP.equals(view.dir4h()) ? TraderReminders.Regime.UP : null;
    }

    // ========== 第一段的开场白 ==========

    /**
     * 整盘轮第一段：头、观察包、整盘事实（各币摘要 → 轨迹 → 快照 → 近期走势 → 日历 → 休眠提示）、
     * 联网的多交代这一轮分三段、权益回落警报叫醒的多问一句、这一段的问题（末尾写看法块）、委托人留言
     */
    private String bookOpening(Brief b, boolean searching) {
        AgentLang lang = b.lang();
        long intervalMs = WakeIntervals.MS.get(b.trader().getIntervalCode());
        // 手动唤醒的 wakeTime 是按下按钮那一刻，"已收盘的那根"和休眠提示要按对齐边界说；例行轮本来就对齐
        String facts = facts(b.trader(), WakeIntervals.align(b.wakeTime(), intervalMs), intervalMs,
                wakeObservation.symbolsSummary(b.trader(), WakeObservation.board(b.scope().tradable()), b.scope().tradable(),
                        b.pack().lastSeen(), b.wakeTime(), lang),
                wakeObservation.trajectory(b.recent(), lang),
                wakeObservation.snapshot(b.quotes(), b.scope().tradable(), nowMs.getAsLong(), lang),
                recentPriceAction.board(b.scope().tradable(), b.wakeTime(), nowMs.getAsLong(), lang), b.calendar(), lang);
        return bookHead(b.trader(), b.triggers(), b.wakeTime(), lastRealWake(b.recent()), lang)
                + b.bookObservation()
                + facts
                + (searching ? prompts.get(lang, "trader.wake.routineScope") + '\n'
                        + prompts.get(lang, "trader.wake.routineFlow") + '\n' : "")
                + triggerText.bookQuestions(b.triggers(), lang)
                + prompts.get(lang, searching ? "trader.wake.factsQuestion" : "trader.wake.stageQuestion",
                        Map.of("mark", prompts.get(lang, "trader.mark.conclusion"), "views", viewsFormat(b)))
                + b.ownerNote();
    }

    /**
     * 单币轮第一段：把它叫醒的事 → 当前 K 线未收盘 → 这一轮只处理哪个币 → 这个币的观察包和行情 → 近期走势 → 账户概况
     * → 这一轮分两段 → 每种触发各自的问题 → 四种共用的那一句 → 这一段末尾写这个币的看法块
     */
    private String singleOpening(Brief b) {
        AgentLang lang = b.lang();
        AiTrader trader = b.trader();
        String symbol = b.scope().symbol();
        return triggerText.head(trader, b.triggers(), b.wakeTime(), b.pack().lastSeen().get(symbol), symbol, lang)
                + prompts.get(lang, "trader.wake.triggerNotice", Map.of("interval", trader.getIntervalCode())) + '\n'
                + prompts.get(lang, "trader.wake.single.scope", Map.of("symbol", symbol)) + '\n'
                + b.pack().text()
                + wakeObservation.coinFacts(trader, symbol, b.pack().lastSeen(), b.wakeTime(), b.quotes(), nowMs.getAsLong(), lang)
                + recentPriceAction.single(symbol, b.wakeTime(), nowMs.getAsLong(), lang)
                + b.overview()
                + '\n' + prompts.get(lang, "trader.wake.single.flow") + '\n'
                + triggerText.questions(b.triggers(), lang)
                + prompts.get(lang, "trader.wake.single.wokenNote") + '\n'
                + prompts.get(lang, "trader.wake.single.views", Map.of("symbol", symbol,
                        "mark", prompts.get(lang, "trader.mark.conclusion"), "views", viewsFormat(b)));
    }

    /** 看法块的样子：标记一行，这一轮管的币各一段，第一个币写全看法行的写法，其余照它 */
    private String viewsFormat(Brief b) {
        AgentLang lang = b.lang();
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.mark.views"));
        List<String> symbols = b.scope().symbols().stream().sorted().toList();
        for (int i = 0; i < symbols.size(); i++) {
            sb.append('\n').append(prompts.get(lang, i == 0 ? "trader.wake.views.line" : "trader.wake.views.lineMore",
                    Map.of("symbol", symbols.get(i))));
        }
        return sb.toString();
    }

    /** 上次真跑过的唤醒时刻：SKIPPED 行（触发过晚）没跑模型，不算醒过 */
    private static Long lastRealWake(List<WakeObservation.RecentWake> recent) {
        for (WakeObservation.RecentWake w : recent) {
            if (!AiTraderDecision.STATUS_SKIPPED.equals(w.status())) {
                return w.wakeTime();
            }
        }
        return null;
    }

    /**
     * 整盘轮开场白的头：例行和手动轮是"新一根 K 线已收盘"；被触发叫醒的是那几件事各一句、上次唤醒那行，加一句当前 K 线未收盘
     */
    private String bookHead(AiTrader trader, List<WakeTrigger> triggers, long wakeTime, Long lastWakeTime, AgentLang lang) {
        if (triggers.isEmpty()) {
            return prompts.get(lang, "trader.wake.routineHeader", Map.of(
                    "interval", trader.getIntervalCode(),
                    "time", SGT.shortFormat(WakeIntervals.align(wakeTime, WakeIntervals.MS.get(trader.getIntervalCode())))));
        }
        return triggerText.head(trader, triggers, wakeTime, lastWakeTime, null, lang)
                + prompts.get(lang, "trader.wake.triggerNotice", Map.of("interval", trader.getIntervalCode())) + '\n';
    }

    /**
     * 整盘事实区：各币摘要 → 轨迹 → 快照 → 近期走势 → 日历 → 休眠提示
     *
     * @param calendar 财经日历块（{@link EconCalendarAssembler}），null=整块缺席
     */
    private String facts(AiTrader trader, long boundaryTime, long intervalMs, String symbols, String trajectory,
                         String snapshot, String moves, String calendar, AgentLang lang) {
        return symbols
                + trajectory
                + (snapshot.isEmpty() ? "" : "\n" + prompts.get(lang, "trader.wake.snapshotHeader") + "\n" + snapshot)
                + moves
                + (calendar == null ? "" : "\n" + calendar)
                // 休眠提示放快照之后（事实区）、问题之前：不让"要睡了"成为模型读到的第一件事
                + sleepNotice(prompts, lang, WakeWindow.of(trader), boundaryTime, intervalMs, nowMs.getAsLong());
    }

    /**
     * 时段内末次唤醒的休眠提示：只给事实（例行唤醒到哪根为止、下次何时醒、期间止损止盈照常），并明说休眠本身
     * 不是任何方向动作的理由——"13 小时看不见"既诱导睡前减仓/收紧止损，也诱导"赶在休眠前多开一笔"，
     * 与警报开场白治的是同一种病（被事件驱动的非计划动作），措辞红线同一条。
     * 措辞不说"本轮是末次"：手动唤醒也走这条开场白（boundary 是当前边界），"到 X 那根为止"对两种轮次都成立；
     * 小时数从 now 算，手动轮晚于边界几十分钟也不会说错。不是末次或全天 → 空串。
     */
    static String sleepNotice(PromptCatalog prompts, AgentLang lang, WakeWindow window,
                              long boundaryTime, long intervalMs, long now) {
        if (window == null || !window.isLastBoundary(boundaryTime, intervalMs)) {
            return "";
        }
        // 末次唤醒⇒下一天同一时刻仍在时段内，一天之内必有下一根，不会 -1
        long next = window.nextBoundaryFrom(boundaryTime + intervalMs, intervalMs);
        double hours = (next - now) / 3_600_000.0;
        return "\n" + prompts.get(lang, "trader.wake.sleepNotice", Map.of(
                "window", window.text(),
                "lastBar", SGT.shortFormat(boundaryTime),
                "next", SGT.shortFormat(next),
                "hours", String.format(Locale.ROOT, "%.1f", hours))) + "\n";
    }
}
