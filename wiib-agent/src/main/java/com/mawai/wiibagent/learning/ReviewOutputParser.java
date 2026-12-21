package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 整理记忆输出的解析：【记忆更新】之后的行翻成经验提醒的改动（{@link TraderReminders.Op}），
 * 另记有没有单独一行「本期无更新」。段标记和行首固定词只认当前语言那一套（词表 reviewer.mark.updates、reviewer.op.*），按提示词里的写法认；
 * 判定词和「本期无更新」后面带了句号的、判定词后面用冒号接着写经过的也认。
 * 字段用「｜」或「|」分隔；行首的 "- " / "* " / "1. " 先剥掉。结构不对的行整行丢掉、记日志
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewOutputParser {

    private static final Pattern SEP = Pattern.compile("\\s*[｜|]\\s*");
    private static final Pattern BULLET = Pattern.compile("^(?:[-*]\\s+|\\d+\\.\\s+)");
    /** 判定行的头：#编号，一个空格，判定词；判定词后面直接跟了句号、或者用冒号接着写经过的也认 */
    private static final Pattern JUDGE = Pattern.compile("^#(\\d+) ([^\\s：:。.]+)[：:。.]?\\s*(.*)$");
    /** 「本期无更新」那一行末尾带的句号 */
    private static final Pattern FULL_STOP = Pattern.compile("[。.]$");
    /** 改写、删除后面的编号 */
    private static final Pattern ID = Pattern.compile("^#(\\d+)$");

    private final PromptCatalog prompts;

    /** 认出来的改动，和有没有单独一行「本期无更新」 */
    public record Parsed(List<TraderReminders.Op> ops, boolean noUpdates) {
    }

    /** 最后一个【记忆更新】之后的行；没有这个标记返回 null */
    public Parsed parse(String output, AgentLang lang) {
        String mark = prompts.get(lang, "reviewer.mark.updates");
        int idx = output.lastIndexOf(mark);
        if (idx < 0) {
            return null;
        }
        Words w = new Words(lang);
        List<TraderReminders.Op> ops = new ArrayList<>();
        boolean noUpdates = false;
        for (String raw : output.substring(idx + mark.length()).split("\\R")) {
            String line = BULLET.matcher(raw.strip()).replaceFirst("").strip();
            if (line.isEmpty()) {
                continue;
            }
            if (FULL_STOP.matcher(line).replaceFirst("").equals(w.noUpdates)) {
                noUpdates = true;
                continue;
            }
            TraderReminders.Op op = op(SEP.split(line), w);
            if (op == null) {
                log.info("[Review] 记忆更新里认不出的行已丢掉 line={}", line);
            } else {
                ops.add(op);
            }
        }
        return new Parsed(ops, noUpdates);
    }

    /**
     * 一行：#编号 判定 [｜ 最近一次]；新增 行情经验|没做的单子 ｜ 行情 ｜ 经验；新增 毛病 ｜ 叫什么 ｜ 提醒 [｜ 最近一次]；
     * 改写 #编号 ｜ 行情 ｜ 经验；删除 #编号。认不出返回 null
     */
    private static TraderReminders.Op op(String[] parts, Words w) {
        String head = parts[0];
        Matcher judge = JUDGE.matcher(head);
        if (judge.matches()) {
            TraderReminders.Verdict verdict = w.verdict(judge.group(2));
            if (verdict == null) {
                return null;
            }
            // 经过：判定词后面同一段里接着写的，加上后面各段
            String tail = judge.group(3).isEmpty() || parts.length == 1
                    ? judge.group(3) + joinFrom(parts, 1) : judge.group(3) + " ｜ " + joinFrom(parts, 1);
            String latest = verdict == TraderReminders.Verdict.PRESENT ? w.latest(tail) : null;
            return new TraderReminders.Judge(Long.parseLong(judge.group(1)), verdict, latest);
        }
        String rest;
        if ((rest = after(head, w.add)) != null) {
            if (rest.equals(w.mistake)) {
                if (parts.length < 3 || parts[1].isBlank() || parts[2].isBlank()) {
                    return null;
                }
                return new TraderReminders.AddMistake(parts[1].strip(), parts[2].strip(), w.latest(joinFrom(parts, 3)));
            }
            String kind = rest.equals(w.market) ? AiTraderReminder.KIND_MARKET
                    : rest.equals(w.untaken) ? AiTraderReminder.KIND_UNTAKEN : null;
            TraderReminders.Regime regime = parts.length >= 3 ? w.regime(parts[1]) : null;
            String text = text(parts);
            return kind == null || regime == null || text == null ? null : new TraderReminders.Add(kind, regime, text);
        }
        if ((rest = after(head, w.rewrite)) != null) {
            Long id = id(rest);
            TraderReminders.Regime regime = parts.length >= 3 ? w.regime(parts[1]) : null;
            String text = text(parts);
            return id == null || regime == null || text == null ? null : new TraderReminders.Rewrite(id, regime, text);
        }
        if ((rest = after(head, w.delete)) != null) {
            Long id = id(rest);
            return id == null ? null : new TraderReminders.Delete(id);
        }
        return null;
    }

    /** 行首是这个固定词加一个空格，给出后面那段；不是返回 null */
    private static String after(String head, String word) {
        return head.startsWith(word + " ") ? head.substring(word.length() + 1).strip() : null;
    }

    /** 经验正文：第三段起到行尾，空的返回 null */
    private static String text(String[] parts) {
        String text = joinFrom(parts, 2).strip();
        return text.isEmpty() ? null : text;
    }

    /** 从第 from 段起到行尾（字里自己带了分隔符的接回去）；没有这一段给空串 */
    private static String joinFrom(String[] parts, int from) {
        return from >= parts.length ? "" : String.join(" ｜ ", Arrays.copyOfRange(parts, from, parts.length));
    }

    private static Long id(String s) {
        Matcher m = ID.matcher(s);
        return m.matches() ? Long.parseLong(m.group(1)) : null;
    }

    /** 当前语言的固定词 */
    private final class Words {
        final String add;
        final String rewrite;
        final String delete;
        final String noUpdates;
        final String market;
        final String untaken;
        final String mistake;
        /** 「最近一次」：模型自己在经过前面写了这个词就剥掉，渲染时代码会加 */
        private final String latest;
        private final Map<String, TraderReminders.Regime> regimes;
        private final Map<String, TraderReminders.Verdict> verdicts;

        Words(AgentLang lang) {
            add = prompts.get(lang, "reviewer.op.add");
            rewrite = prompts.get(lang, "reviewer.op.rewrite");
            delete = prompts.get(lang, "reviewer.op.delete");
            noUpdates = prompts.get(lang, "reviewer.op.noUpdates");
            market = prompts.get(lang, "reviewer.op.kind.market");
            untaken = prompts.get(lang, "reviewer.op.kind.untaken");
            mistake = prompts.get(lang, "reviewer.op.kind.mistake");
            latest = prompts.get(lang, "reviewer.op.latest");
            regimes = Map.of(
                    prompts.get(lang, "reviewer.op.regime.down"), TraderReminders.Regime.DOWN,
                    prompts.get(lang, "reviewer.op.regime.up"), TraderReminders.Regime.UP,
                    prompts.get(lang, "reviewer.op.regime.range"), TraderReminders.Regime.RANGE);
            verdicts = Map.of(
                    prompts.get(lang, "reviewer.op.verdict.present"), TraderReminders.Verdict.PRESENT,
                    prompts.get(lang, "reviewer.op.verdict.absent"), TraderReminders.Verdict.ABSENT,
                    prompts.get(lang, "reviewer.op.verdict.noTrade"), TraderReminders.Verdict.NO_TRADE);
        }

        TraderReminders.Regime regime(String s) {
            return regimes.get(s);
        }

        TraderReminders.Verdict verdict(String s) {
            return verdicts.get(s);
        }

        /** 最近一次的经过：前面带了「最近一次」和冒号的剥掉；空的返回 null */
        String latest(String s) {
            String t = s.strip();
            if (t.startsWith(latest)) {
                t = t.substring(latest.length()).replaceFirst("^\\s*[：:]?\\s*", "");
            }
            return t.isBlank() ? null : t.strip();
        }
    }
}
