package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static com.mawai.wiibcommon.entity.AiTraderReminder.KIND_MARKET;
import static com.mawai.wiibcommon.entity.AiTraderReminder.KIND_MISTAKE;
import static com.mawai.wiibcommon.entity.AiTraderReminder.KIND_UNTAKEN;
import static com.mawai.wiibcommon.entity.AiTraderReminder.STATUS_ACTIVE;
import static com.mawai.wiibcommon.entity.AiTraderReminder.STATUS_DELETED;
import static com.mawai.wiibcommon.entity.AiTraderReminder.STATUS_EXPIRED;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 经验提醒（ai_trader_reminder）：整理记忆时写下的行情经验、自己的毛病、没做的单子，一条一行，条数不设上限。
 * 改它的是整理记忆（{@link #apply}），委托人可以删；trader 每轮按自己判断的行情挑着看（{@link #forWake}），
 * 全文写回 ai_trader.memory 给对话看，整理记忆的 REVIEW 行里也存一份（{@link #writeMemory}）；公开页直接读这张表。字都在词表 {@code reminder.*}。
 * <p>
 * 毛病的时间段由代码记，模型每次整理记忆对每条在用的毛病只判三选一：这一期还有、这一期没有、没碰到相关的单子。
 * 还有：最后一段是出现，结束日挪到这一天，最后一段是正常就新开一段出现；没有：同样地延长或新开一段正常；没碰到：不动。
 * 最后一次出现在 7 天以前的毛病过期，不给 trader 看、委托人页留着；过期之后又出现，回到在用、新开一段出现。
 * 过期每天整理记忆的时刻都看，没素材那天、暂停的和关着记忆开关的交易员也看（{@link #expire}）。
 * 这一天是那次整理记忆窗口右端的新加坡日期（{@link ReviewRunner#day}），这一批单子的平仓日都不晚于它
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TraderReminders {

    /** 行情经验适用的行情：下跌、上涨、震荡 */
    public enum Regime { DOWN, UP, RANGE }

    /** 整理记忆时对一条毛病的判定：这一期还有、这一期没有、没碰到相关的单子 */
    public enum Verdict { PRESENT, ABSENT, NO_TRADE }

    /** 毛病最后一次出现之后超过这么多天没再出现就过期 */
    private static final int EXPIRE_DAYS = 7;
    private static final String SEEN = "SEEN";
    private static final String CLEAR = "CLEAR";
    private static final DateTimeFormatter MONTH_DAY = DateTimeFormatter.ofPattern("MM-dd");

    private final AiTraderReminderMapper mapper;
    private final AiTraderMapper traderMapper;
    private final PromptCatalog prompts;

    /** 毛病的一段：出现（SEEN）或正常（CLEAR），起止是 yyyy-MM-dd，两头都含 */
    public record Span(String state, String from, String to) {
    }

    /** 整理记忆的一行改动 */
    public sealed interface Op permits Add, AddMistake, Rewrite, Delete, Judge {
    }

    /** 新增一条行情经验：kind 是 MARKET（真做过的单子来的）或 UNTAKEN（影子单来的，没做的单子） */
    public record Add(String kind, Regime regime, String text) implements Op {
    }

    /** 新增一条毛病：叫什么、一句提醒、最近一次的经过 */
    public record AddMistake(String title, String text, String latestCase) implements Op {
    }

    /** 改写一条行情经验或没做的单子 */
    public record Rewrite(long id, Regime regime, String text) implements Op {
    }

    /** 删一条行情经验或没做的单子 */
    public record Delete(long id) implements Op {
    }

    /** 对一条毛病的判定；还有的可以带上最近一次的经过 */
    public record Judge(long id, Verdict verdict, String latestCase) implements Op {
    }

    /** 本局没删的：在用的和过期的，按编号 */
    public List<AiTraderReminder> list(long traderId, int roundNo) {
        return mapper.selectList(new LambdaQueryWrapper<AiTraderReminder>()
                .eq(AiTraderReminder::getTraderId, traderId)
                .eq(AiTraderReminder::getRoundNo, roundNo)
                .ne(AiTraderReminder::getStatus, STATUS_DELETED)
                .orderByAsc(AiTraderReminder::getId));
    }

    // ==================== 给 trader 看 ====================

    /**
     * 一轮里 trader 看到的两块：真做过的单子来的（行情经验和自己的毛病），影子单来的（没做的单子）。
     * 毛病不分行情，在用的都给；行情经验只给映射里出现的行情，按行情分组，写明它刚把哪几个币判成这种行情。
     * 映射里没有的币不给行情经验。一条都没有返回 null
     */
    public String forWake(AiTrader trader, Map<String, Regime> regimeBySymbol, AgentLang lang) {
        List<AiTraderReminder> active = active(trader.getId(), trader.getRoundNo());
        Map<Regime, List<String>> symbols = new EnumMap<>(Regime.class);
        regimeBySymbol.forEach((symbol, regime) -> symbols.computeIfAbsent(regime, k -> new ArrayList<>()).add(symbol));
        // 每组的组头：它刚把哪几个币判成了这种行情
        Function<Regime, String> intro = r -> prompts.get(lang, "reminder.wake.regimeIntro", Map.of(
                "symbols", String.join(prompts.get(lang, "reminder.symbolSep"), symbols.get(r)),
                "regime", regimeName(r, lang)));
        List<String> blocks = new ArrayList<>();
        String taken = taken(prompts.get(lang, "reminder.wake.takenHeader"),
                market(active, KIND_MARKET, symbols.keySet(), intro, lang), mistakes(active, lang), lang);
        if (taken != null) {
            blocks.add(taken);
        }
        List<String> untaken = market(active, KIND_UNTAKEN, symbols.keySet(), intro, lang);
        if (!untaken.isEmpty()) {
            blocks.add(prompts.get(lang, "reminder.wake.untakenHeader") + "\n\n" + String.join("\n", untaken));
        }
        return blocks.isEmpty() ? null : String.join("\n\n", blocks);
    }

    /** 全文：在用的全部列出、不分行情挑，写进 ai_trader.memory 给对话看。一条都没有返回 null */
    private String renderAll(long traderId, int roundNo, AgentLang lang) {
        List<AiTraderReminder> active = active(traderId, roundNo);
        Set<Regime> all = Set.of(Regime.values());
        List<String> blocks = new ArrayList<>();
        String taken = taken(prompts.get(lang, "reminder.all.takenHeader"),
                market(active, KIND_MARKET, all, r -> regimeTitle(r, lang), lang), mistakes(active, lang), lang);
        if (taken != null) {
            blocks.add(taken);
        }
        List<String> untaken = market(active, KIND_UNTAKEN, all, r -> regimeTitle(r, lang), lang);
        if (!untaken.isEmpty()) {
            blocks.add(prompts.get(lang, "reminder.all.untakenHeader") + "\n\n" + String.join("\n", untaken));
        }
        return blocks.isEmpty() ? null : String.join("\n\n", blocks);
    }

    /** 全文按列写回 ai_trader.memory（一条都没有写 null）；返回全文 */
    public String writeMemory(AiTrader trader, AgentLang lang) {
        String rendered = renderAll(trader.getId(), trader.getRoundNo(), lang);
        traderMapper.update(null, new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, trader.getId())
                .set(AiTrader::getMemory, rendered)
                .set(AiTrader::getUpdatedAt, LocalDateTime.now()));
        return rendered;
    }

    private List<AiTraderReminder> active(long traderId, int roundNo) {
        return list(traderId, roundNo).stream().filter(r -> STATUS_ACTIVE.equals(r.getStatus())).toList();
    }

    /** 真做过的单子来的那块：标题，行情经验一节，毛病一节；两节都空返回 null */
    private String taken(String header, List<String> market, List<String> mistakes, AgentLang lang) {
        if (market.isEmpty() && mistakes.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(header);
        if (!market.isEmpty()) {
            sb.append("\n\n").append(prompts.get(lang, "reminder.marketTitle")).append("\n\n").append(String.join("\n", market));
        }
        if (!mistakes.isEmpty()) {
            sb.append("\n\n").append(prompts.get(lang, "reminder.mistakeTitle")).append('\n').append(String.join("\n", mistakes));
        }
        return sb.toString();
    }

    /**
     * 行情经验（kind 是 MARKET）或没做的单子（UNTAKEN），按行情（下跌、上涨、震荡的顺序）分组，每组先一行组头，组和组之间空一行；只给 regimes 里有的。
     * 空行是给时间线上的记忆行的：那里按 Markdown 画，不空行的话下一组的组头会接到上一条后面
     */
    private List<String> market(List<AiTraderReminder> active, String kind, Set<Regime> regimes,
                                Function<Regime, String> head, AgentLang lang) {
        List<String> lines = new ArrayList<>();
        for (Regime regime : Regime.values()) {
            if (!regimes.contains(regime)) {
                continue;
            }
            List<AiTraderReminder> entries = active.stream()
                    .filter(r -> kind.equals(r.getKind()) && regime.name().equals(r.getRegime())).toList();
            if (entries.isEmpty()) {
                continue;
            }
            if (!lines.isEmpty()) {
                lines.add("");
            }
            lines.add(head.apply(regime));
            entries.forEach(r -> lines.add(prompts.get(lang, "reminder.entry", Map.of("text", r.getText()))));
        }
        return lines;
    }

    /** 在用的毛病，每条三行：名字和提醒、哪几天出现哪几天正常、最近一次 */
    private List<String> mistakes(List<AiTraderReminder> active, AgentLang lang) {
        List<String> lines = new ArrayList<>();
        for (AiTraderReminder m : active) {
            if (!KIND_MISTAKE.equals(m.getKind())) {
                continue;
            }
            lines.add(prompts.get(lang, "reminder.mistake", Map.of("title", m.getTitle(), "text", m.getText())));
            lines.add(prompts.get(lang, "reminder.spans", Map.of("spans", spansText(spans(m), lang))));
            if (m.getLatestCase() != null) {
                lines.add(prompts.get(lang, "reminder.latestCase", Map.of("case", m.getLatestCase())));
            }
        }
        return lines;
    }

    /** 几段时间写成一句："12-01 到 12-10 出现；12-11 到 12-18 正常"，起止同一天只写一天 */
    String spansText(List<Span> spans, AgentLang lang) {
        return spans.stream().map(s -> {
            String key = SEEN.equals(s.state()) ? "reminder.span.seen" : "reminder.span.clear";
            return s.from().equals(s.to())
                    ? prompts.get(lang, key + "Day", Map.of("day", monthDay(s.from())))
                    : prompts.get(lang, key, Map.of("from", monthDay(s.from()), "to", monthDay(s.to())));
        }).collect(Collectors.joining(prompts.get(lang, "reminder.spanSep")));
    }

    private String regimeName(Regime regime, AgentLang lang) {
        return prompts.get(lang, "reminder.regime." + regime.name().toLowerCase(Locale.ROOT));
    }

    private String regimeTitle(Regime regime, AgentLang lang) {
        return prompts.get(lang, "reminder.all.regimeTitle", Map.of("regime", regimeName(regime, lang)));
    }

    private static String monthDay(String isoDate) {
        return LocalDate.parse(isoDate).format(MONTH_DAY);
    }

    // ==================== 整理记忆改 ====================

    /**
     * 按顺序落一次整理记忆的改动，再把最后一次出现在 7 天以前的毛病标成过期；返回这一篇改了什么，一条一行，写进 REVIEW 行的公开正文。
     * 认不出的行丢掉、记日志：编号不是本局没删的、改写删除对的是毛病、判定对的不是毛病、过期的毛病判了还有以外的
     *
     * @param day 这一篇记在哪一天（{@link ReviewRunner#day}）
     */
    public List<String> apply(long traderId, int roundNo, long reviewId, LocalDate day, List<Op> ops, AgentLang lang) {
        Map<Long, AiTraderReminder> byId = new LinkedHashMap<>();
        list(traderId, roundNo).forEach(r -> byId.put(r.getId(), r));
        List<String> changes = new ArrayList<>();
        for (Op op : ops) {
            switch (op) {
                case Add a -> {
                    AiTraderReminder r = entry(traderId, roundNo, reviewId, a.kind());
                    r.setRegime(a.regime().name());
                    r.setText(a.text());
                    mapper.insert(r);
                    changes.add(prompts.get(lang, KIND_MARKET.equals(a.kind()) ? "reminder.change.addMarket"
                            : "reminder.change.addUntaken", Map.of("regime", regimeName(a.regime(), lang), "text", a.text())));
                }
                case AddMistake a -> {
                    AiTraderReminder r = entry(traderId, roundNo, reviewId, KIND_MISTAKE);
                    r.setTitle(a.title());
                    r.setText(a.text());
                    r.setLatestCase(a.latestCase());
                    r.setSpansJson(json(mark(List.of(), SEEN, day)));
                    mapper.insert(r);
                    changes.add(prompts.get(lang, "reminder.change.addMistake", Map.of("title", a.title(), "text", a.text())));
                }
                case Rewrite w -> {
                    AiTraderReminder r = byId.get(w.id());
                    if (r == null || KIND_MISTAKE.equals(r.getKind())) {
                        log.info("[Reminder] 改写对不上本局的行情经验，丢掉 traderId={} id={}", traderId, w.id());
                        continue;
                    }
                    mapper.update(null, upd(w.id(), reviewId)
                            .set(AiTraderReminder::getRegime, w.regime().name())
                            .set(AiTraderReminder::getText, w.text()));
                    changes.add(prompts.get(lang, "reminder.change.rewrite", Map.of("id", w.id(),
                            "regime", regimeName(w.regime(), lang), "text", w.text())));
                }
                case Delete d -> {
                    AiTraderReminder r = byId.get(d.id());
                    if (r == null || KIND_MISTAKE.equals(r.getKind())) {
                        log.info("[Reminder] 删除对不上本局的行情经验，丢掉 traderId={} id={}", traderId, d.id());
                        continue;
                    }
                    mapper.update(null, upd(d.id(), reviewId).set(AiTraderReminder::getStatus, STATUS_DELETED));
                    byId.remove(d.id());
                    changes.add(prompts.get(lang, "reminder.change.delete", Map.of("id", d.id(), "text", r.getText())));
                }
                case Judge j -> {
                    AiTraderReminder r = byId.get(j.id());
                    if (r == null || !KIND_MISTAKE.equals(r.getKind())) {
                        log.info("[Reminder] 判定对不上本局的毛病，丢掉 traderId={} id={}", traderId, j.id());
                        continue;
                    }
                    String change = judge(r, j, reviewId, day);
                    if (change != null) {
                        changes.add(prompts.get(lang, change, Map.of("id", r.getId(), "title", r.getTitle())));
                    }
                }
            }
        }
        changes.addAll(markExpired(byId.values(), reviewId, day, lang));
        return changes;
    }

    /**
     * 整理记忆的时刻没有素材、或者这个交易员不整理记忆：不落 REVIEW 行，只把这一天过期的毛病标出来，再把 ai_trader.memory 对一遍
     *
     * @param day 和有素材时同一个算法（{@link ReviewRunner#day}）
     */
    public void expire(AiTrader trader, LocalDate day, AgentLang lang) {
        markExpired(list(trader.getId(), trader.getRoundNo()), null, day, lang);
        // 全文和库里那份不一样就重写：有毛病过期了，或者那一列被别处写过
        if (!Objects.equals(renderAll(trader.getId(), trader.getRoundNo(), lang), trader.getMemory())) {
            writeMemory(trader, lang);
        }
    }

    /** 在用的毛病里最后一次出现在这一天的 7 天以前的标成过期；返回改动那几行。reviewId 为 null 是没素材那天，不记哪次整理记忆 */
    private List<String> markExpired(Collection<AiTraderReminder> entries, Long reviewId, LocalDate day, AgentLang lang) {
        List<String> changes = new ArrayList<>();
        for (AiTraderReminder r : entries) {
            if (!KIND_MISTAKE.equals(r.getKind()) || !STATUS_ACTIVE.equals(r.getStatus())) {
                continue;
            }
            String lastSeen = lastSeen(spans(r));
            if (expired(lastSeen, day)) {
                mapper.update(null, upd(r.getId(), reviewId).set(AiTraderReminder::getStatus, STATUS_EXPIRED));
                changes.add(prompts.get(lang, "reminder.change.expired", Map.of("id", r.getId(), "title", r.getTitle(),
                        "day", monthDay(lastSeen), "days", EXPIRE_DAYS)));
            }
        }
        return changes;
    }

    /**
     * 一条毛病的判定落库；返回改动那一行的词表 key，什么都没动返回 null。内存里那份只改时间段，同一篇后面看过期要用。
     * 在用的：还有、没有各延长或新开一段（还有带了经过就换上），没碰到不动；过期的：只认还有，回到在用、新开一段出现
     */
    private String judge(AiTraderReminder r, Judge j, long reviewId, LocalDate day) {
        boolean active = STATUS_ACTIVE.equals(r.getStatus());
        if (j.verdict() == Verdict.NO_TRADE || !active && j.verdict() != Verdict.PRESENT) {
            return null;
        }
        List<Span> spans = spans(r);
        List<Span> next;
        if (!active) {
            next = new ArrayList<>(spans);
            next.add(new Span(SEEN, day.toString(), day.toString()));
        } else {
            next = mark(spans, j.verdict() == Verdict.PRESENT ? SEEN : CLEAR, day);
            if (j.verdict() == Verdict.ABSENT && next.equals(spans)) {
                // 这一天已经记过了（同一天整理了两次）
                return null;
            }
        }
        LambdaUpdateWrapper<AiTraderReminder> u = upd(r.getId(), reviewId).set(AiTraderReminder::getSpansJson, json(next));
        r.setSpansJson(json(next));
        if (j.verdict() == Verdict.PRESENT && j.latestCase() != null) {
            u.set(AiTraderReminder::getLatestCase, j.latestCase());
        }
        if (!active) {
            u.set(AiTraderReminder::getStatus, STATUS_ACTIVE);
        }
        mapper.update(null, u);
        return !active ? "reminder.change.revived"
                : j.verdict() == Verdict.PRESENT ? "reminder.change.seen" : "reminder.change.clear";
    }

    /**
     * 记一天：最后一段是同一种就把结束日挪到这一天，不是就新开一段。
     * 同一天整理了两次、判得不一样的，这一天算出现：已经记了出现的不动；记了正常的，把这一天从那段正常里拿出来
     */
    private static List<Span> mark(List<Span> spans, String state, LocalDate day) {
        List<Span> out = new ArrayList<>(spans);
        String d = day.toString();
        if (!out.isEmpty() && !out.getLast().state().equals(state) && out.getLast().to().equals(d)) {
            if (CLEAR.equals(state)) {
                return out;
            }
            Span clear = out.removeLast();
            if (!clear.from().equals(d)) {
                out.add(new Span(CLEAR, clear.from(), day.minusDays(1).toString()));
            }
        }
        if (!out.isEmpty() && out.getLast().state().equals(state)) {
            out.set(out.size() - 1, new Span(state, out.getLast().from(), d));
        } else {
            out.add(new Span(state, d, d));
        }
        return out;
    }

    /** 最后一次出现的那天（最后一段出现的结束日）；毛病的第一段总是出现 */
    private static String lastSeen(List<Span> spans) {
        for (int i = spans.size() - 1; i >= 0; i--) {
            if (SEEN.equals(spans.get(i).state())) {
                return spans.get(i).to();
            }
        }
        return null;
    }

    /** 最后一次出现在这一天的 7 天以前 */
    private static boolean expired(String lastSeen, LocalDate day) {
        return LocalDate.parse(lastSeen).isBefore(day.minusDays(EXPIRE_DAYS));
    }

    /** 一条毛病的时间段 */
    public static List<Span> spans(AiTraderReminder r) {
        return List.of(MAPPER.readValue(r.getSpansJson(), Span[].class));
    }

    private static String json(List<Span> spans) {
        return MAPPER.writeValueAsString(spans);
    }

    private static AiTraderReminder entry(long traderId, int roundNo, long reviewId, String kind) {
        AiTraderReminder r = new AiTraderReminder();
        r.setTraderId(traderId);
        r.setRoundNo(roundNo);
        r.setKind(kind);
        r.setStatus(STATUS_ACTIVE);
        r.setCreatedReviewId(reviewId);
        r.setUpdatedReviewId(reviewId);
        return r;
    }

    /** 按 id 改列的起手：记上这次整理记忆（没素材那天的过期没有对应的整理记忆行，不记）、带上 updated_at */
    private static LambdaUpdateWrapper<AiTraderReminder> upd(long id, Long reviewId) {
        return new LambdaUpdateWrapper<AiTraderReminder>()
                .eq(AiTraderReminder::getId, id)
                .set(reviewId != null, AiTraderReminder::getUpdatedReviewId, reviewId)
                .set(AiTraderReminder::getUpdatedAt, LocalDateTime.now());
    }

    // ==================== 委托人、清理 ====================

    /** 委托人删一条（本 trader 的、还没删的）；删到了返回 true */
    public boolean delete(long traderId, long id) {
        return mapper.update(null, new LambdaUpdateWrapper<AiTraderReminder>()
                .eq(AiTraderReminder::getId, id)
                .eq(AiTraderReminder::getTraderId, traderId)
                .ne(AiTraderReminder::getStatus, STATUS_DELETED)
                .set(AiTraderReminder::getStatus, STATUS_DELETED)
                .set(AiTraderReminder::getUpdatedAt, LocalDateTime.now())) > 0;
    }

    /** 保留窗口外的过期轮次整局清除 */
    public void purgeRounds(long traderId, int roundNoInclusive) {
        mapper.delete(new LambdaQueryWrapper<AiTraderReminder>()
                .eq(AiTraderReminder::getTraderId, traderId)
                .le(AiTraderReminder::getRoundNo, roundNoInclusive));
    }

    /** 删 trader：不分轮次全清 */
    public void purgeAll(long traderId) {
        mapper.delete(new LambdaQueryWrapper<AiTraderReminder>().eq(AiTraderReminder::getTraderId, traderId));
    }
}
