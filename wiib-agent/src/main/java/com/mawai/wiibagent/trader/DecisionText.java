package com.mawai.wiibagent.trader;

import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.DbTime;
import com.mawai.wiibagent.trader.trade.TradeActions;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 决策正文的读法：结论块怎么定位、按币怎么分段、第一段的看法块怎么读、被委托人标记"不算数"（stale）的交易怎么从正文里剔掉。
 * 唤醒回注、对话回看、整理记忆的素材三处共用——各剔一套，被否掉的那笔交易会从某个口子漏回去继续教坏模型。
 * <p>
 * 结论标记在 {@link PromptCatalog} 的 {@code trader.mark.*}。
 * <b>读旧决策时两门语言的标记都认</b>：库里的决策是当时那门语言写的，用户切过语言后只认当前这套，
 * 整条时间线会被判成"没给等待条件"，观望对账直接空转。
 */
@Component
@RequiredArgsConstructor
public class DecisionText {

    private final PromptCatalog prompts;

    /** 命中的结论块（或第一段的看法块）：块正文 + 它是用哪门语言写的（小节标签得按同一门认） */
    public record Conclusion(AgentLang lang, int index, int markLength) {
        public String body(String reasoning) {
            return reasoning.substring(index + markLength).strip();
        }
    }

    /**
     * 找结论块：先认当前语言的标记，认不到再试别的语言。
     * 决策行按写入时的语言落库，中途切语言不能丢历史；两套标记字面不同，多认一套不误伤。
     */
    public Conclusion locateConclusion(String reasoning, AgentLang lang) {
        return locate(reasoning, lang, "trader.mark.conclusion");
    }

    /** 按 markKey 那个标记找最后一块：先认这门语言的，认不到再试别的语言 */
    private Conclusion locate(String text, AgentLang lang, String markKey) {
        Conclusion hit = match(text, lang, markKey);
        if (hit != null) {
            return hit;
        }
        for (AgentLang other : AgentLang.values()) {
            if (other != lang) {
                hit = match(text, other, markKey);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return null;
    }

    private Conclusion match(String text, AgentLang lang, String markKey) {
        String mark = prompts.get(lang, markKey);
        int idx = text.lastIndexOf(mark);
        return idx < 0 ? null : new Conclusion(lang, idx, mark.length());
    }

    /** 结论块全文（从标记起到末尾），两门语言的标记都认；没有 → null */
    public String conclusionBlock(String reasoning) {
        if (reasoning == null || reasoning.isBlank()) {
            return null;
        }
        Conclusion c = locateConclusion(reasoning, AgentLang.ZH);
        return c == null ? null : reasoning.substring(c.index());
    }

    // ==================== 结论分段（总分结构） ====================

    /**
     * 结论块内的币种分段标记：方括号币码独占一行（[BTCUSDT]）。语言无关——两门语言的模板同一形状。
     * 只在结论块正文里匹配，[ROUND CONCLUSION] 带空格够不到，[本轮结论]、[警报] 非拉丁字母也够不到。
     */
    private static final Pattern SEGMENT_TAG = Pattern.compile("(?m)^\\s*\\[([A-Z0-9]{2,20})]\\s*$");

    /** 结论块里的一个币种分段：段头币码 + 段身（判断/动作/等待） */
    public record ConclusionSegment(String symbol, String body) {
    }

    /**
     * 结论块正文按 [SYMBOL] 标记切段；无标记（错误格式）返回空列表。
     * 首个标记之前的引子（总评）不绑定任何币，不进结果——归属计算只认分段。
     * 段身只写了「无变化」的也不进结果，和没写这个币的段一样算
     */
    public List<ConclusionSegment> splitSegments(String conclusionBody) {
        Matcher m = SEGMENT_TAG.matcher(conclusionBody);
        List<ConclusionSegment> out = new ArrayList<>();
        String symbol = null;
        int start = 0;
        while (m.find()) {
            if (symbol != null) {
                out.add(new ConclusionSegment(symbol, conclusionBody.substring(start, m.start())));
            }
            symbol = m.group(1);
            start = m.end();
        }
        if (symbol != null) {
            out.add(new ConclusionSegment(symbol, conclusionBody.substring(start)));
        }
        return out.stream().filter(s -> !unchanged(s)).toList();
    }

    /** 段身只有「无变化」那个词：前面带着币名、末尾带个句号的也算，两门语言的都认 */
    private boolean unchanged(ConclusionSegment s) {
        String text = s.body().strip();
        if (text.startsWith(s.symbol())) {
            text = text.substring(s.symbol().length()).strip();
        }
        if (text.endsWith("。") || text.endsWith(".")) {
            text = text.substring(0, text.length() - 1);
        }
        for (AgentLang lang : AgentLang.values()) {
            if (text.equalsIgnoreCase(prompts.get(lang, "trader.mark.unchanged"))) {
                return true;
            }
        }
        return false;
    }

    /** 结论块正文里有没有 [SYMBOL] 段头 */
    public static boolean segmented(String conclusionBody) {
        return SEGMENT_TAG.matcher(conclusionBody).find();
    }

    /** 一轮结论里该币的那一段，压成一行；没写结论块、没按币分段或没有这个币的段（只写了「无变化」的也算没有）给 null */
    public String symbolSection(String reasoning, String symbol) {
        String block = conclusionBlock(reasoning);
        if (block == null) {
            return null;
        }
        return splitSegments(block).stream()
                .filter(s -> symbol.equals(s.symbol()))
                .map(s -> s.body().strip().replaceAll("\\s+", " "))
                .findFirst().orElse(null);
    }

    /** 结论段里的看法行：4h、24h 方向（UP / DOWN / UNSURE）、行情类型（TRENDING / RANGING / UNSURE），没写或认不出的项为 null */
    public record View(String dir4h, String dir24h, String regime) {
    }

    /** 看法行里 4h、24h 两个周期的写法；4h 前面不能紧挨着数字，免得把 24h 认成 4h */
    private static final String H4 = "(?<![0-9])4h";
    private static final String H24 = "24h";

    /**
     * 一个币段里的看法行，两门语言的标记都认：先认出看法行，再在行里找 4h、24h 后面跟的方向词，和「行情」后面跟的行情类型词。
     * 没有看法行、或一项都认不出给 null
     */
    public View view(String segmentBody) {
        for (AgentLang lang : AgentLang.values()) {
            Matcher line = Pattern.compile("(?m)^\\s*" + Pattern.quote(prompts.get(lang, "trader.mark.view")) + "\\s*[:：]\\s*(.+?)\\s*$")
                    .matcher(segmentBody);
            if (!line.find()) {
                continue;
            }
            String text = line.group(1);
            View v = new View(word(text, H4, "trader.mark.viewDir.", DIRS, lang), word(text, H24, "trader.mark.viewDir.", DIRS, lang),
                    word(text, Pattern.quote(prompts.get(lang, "trader.mark.viewMarket")), "trader.mark.viewRegime.", REGIMES, lang));
            return v.dir4h() == null && v.dir24h() == null && v.regime() == null ? null : v;
        }
        return null;
    }

    /**
     * 这一轮第一段末尾的看法块（{@code trader.mark.views} 起、按 [SYMBOL] 分段、每段一行看法）里各币的看法，
     * 看法块标记只认这一轮的语言，有几块取最后一块。没写看法块给空表；段里认不出看法行的币不在里面
     */
    public Map<String, View> roundViews(String text, AgentLang lang) {
        Conclusion block = match(text, lang, "trader.mark.views");
        Map<String, View> out = new HashMap<>();
        if (block == null) {
            return out;
        }
        for (ConclusionSegment s : splitSegments(block.body(text))) {
            View v = view(s.body());
            if (v != null) {
                out.put(s.symbol(), v);
            }
        }
        return out;
    }

    /** 方向词、行情类型词在词表里的 key 尾巴 → 落库的值 */
    private static final Map<String, String> DIRS = Map.of(
            "up", AiTraderView.UP, "down", AiTraderView.DOWN, "unsure", AiTraderView.UNSURE);
    private static final Map<String, String> REGIMES = Map.of(
            "trending", AiTraderView.TRENDING, "ranging", AiTraderView.RANGING, "unsure", AiTraderView.UNSURE);

    /**
     * prefix（4h、24h、「行情」）后面紧跟着的那个词，认出来给落库的值；没有给 null。
     * 方向的「不确定」和行情类型的「说不准」写在哪一项里都认
     */
    private String word(String text, String prefix, String keyPrefix, Map<String, String> codes, AgentLang lang) {
        Map<String, String> byWord = new HashMap<>();
        codes.forEach((key, code) -> byWord.put(prompts.get(lang, keyPrefix + key).toLowerCase(Locale.ROOT), code));
        for (String unsure : List.of("trader.mark.viewDir.unsure", "trader.mark.viewRegime.unsure")) {
            byWord.put(prompts.get(lang, unsure).toLowerCase(Locale.ROOT), AiTraderView.UNSURE);
        }
        String words = byWord.keySet().stream().sorted(Comparator.comparing(String::length).reversed())
                .map(Pattern::quote).collect(Collectors.joining("|"));
        Matcher m = Pattern.compile("(?i)" + prefix + "\\s*[:：]?\\s*(" + words + ")").matcher(text);
        return m.find() ? byWord.get(m.group(1).toLowerCase(Locale.ROOT)) : null;
    }

    /** 结论块正文里第一个 [SYMBOL] 标记之前的引子（总评、委托人留言的对账行）；没分段的整块都是引子 */
    public static String intro(String conclusionBody) {
        Matcher m = SEGMENT_TAG.matcher(conclusionBody);
        return (m.find() ? conclusionBody.substring(0, m.start()) : conclusionBody).strip();
    }

    // ==================== 被标记不算数的交易，从决策正文里剔掉 ====================

    /**
     * 委托人把某笔交易标记成"这笔不算数"（stale）之后，这行决策还剩多少字能用。
     * 时间线、唤醒回注、chat 都走这里，免得被否掉的那笔继续教坏模型。
     * 结论块按 [SYMBOL] 分了段的，只剔那个币的段，别的币照留；
     * 错误格式（没按币分段或没写结论块）剔不了段，退化成按轮兜底：这轮落在任一 stale 计划生命期内就整行不要返回 null，
     * 只处理一个币的轮只看那个币的计划。
     * 没有 stale 计划就原样返回，一个字不动，错误格式的行也照留。
     */
    public String staleFiltered(AiTraderDecision d, List<AiTraderPlan> plans) {
        String reasoning = d.getReasoning() == null ? "" : d.getReasoning();
        if (plans.stream().noneMatch(p -> Boolean.TRUE.equals(p.getStale()))) {
            return reasoning;
        }
        // 这一轮从醒来跑到落库；几轮同时在跑时，开仓前就醒、后来写了这笔的那一轮也落在里面
        Span span = new Span(d.getWakeTime(), DbTime.msOf(d.getCreatedAt()));
        // 起点语言随便给：locateConclusion 两门语言的标记都会尝试
        Conclusion c = reasoning.isBlank() ? null : locateConclusion(reasoning, AgentLang.ZH);
        if (c != null && segmented(c.body(reasoning))) {
            return scrubStaleSegments(reasoning, c, span, plans);
        }
        return inStaleLifetime(span, d.getSymbol(), plans) ? null : reasoning;
    }

    /** 一轮从醒来到落库的时段 */
    private record Span(long from, long to) {
    }

    /** 新格式剔段：结论块里被忽略交易的 [SYMBOL] 段连段头一起剔，引子（总评）与其余段保留 */
    private String scrubStaleSegments(String reasoning, Conclusion c, Span span, List<AiTraderPlan> plans) {
        int bodyStart = c.index() + c.markLength();
        String body = reasoning.substring(bodyStart);
        Matcher m = SEGMENT_TAG.matcher(body);
        StringBuilder out = new StringBuilder(reasoning.substring(0, bodyStart));
        String symbol = null;
        int segStart = 0;
        while (m.find()) {
            if (symbol == null) {
                out.append(body, 0, m.start());
            } else if (!staleSegment(symbol, span, plans)) {
                out.append(body, segStart, m.start());
            }
            symbol = m.group(1);
            segStart = m.start();
        }
        if (!staleSegment(symbol, span, plans)) {
            out.append(body, segStart, body.length());
        }
        return out.toString();
    }

    /**
     * 该轮该币的分段是否属于被忽略交易：这一轮的时段和某 stale 计划生命期有交集，且和它有交集的
     * 该币计划<b>全部</b> stale——双开粒度=币，任一方向没被忽略这段就得留。
     */
    private static boolean staleSegment(String symbol, Span span, List<AiTraderPlan> plans) {
        boolean hasStale = false;
        for (AiTraderPlan p : plans) {
            if (symbol.equals(p.getSymbol()) && covers(p, span)) {
                if (!Boolean.TRUE.equals(p.getStale())) {
                    return false;
                }
                hasStale = true;
            }
        }
        return hasStale;
    }

    /** 计划生命期和这一轮的时段有交集 */
    private static boolean covers(AiTraderPlan p, Span span) {
        return p.getOpenedWakeTime() != null && p.getOpenedWakeTime() <= span.to()
                && span.from() <= (p.getClosedWakeTime() == null ? Long.MAX_VALUE : p.getClosedWakeTime());
    }

    /**
     * 错误格式按轮兜底：这轮的时段和任一 stale 计划的生命期有交集，时间规则与新格式剔段同一条
     *
     * @param symbol 只处理一个币的轮那个币，只看它的计划；看整盘的轮给 null，哪个币的都看
     */
    private static boolean inStaleLifetime(Span span, String symbol, List<AiTraderPlan> plans) {
        for (AiTraderPlan p : plans) {
            if (Boolean.TRUE.equals(p.getStale()) && (symbol == null || symbol.equals(p.getSymbol())) && covers(p, span)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 单个动作是否属于被忽略交易（时间线摘要/chat 工具名共用同一识别核心）：
     * positionId 命中 stale 仓位绑定，或该轮是 stale 计划的开仓轮且动作开的正是该币向。
     */
    public static boolean staleAction(JsonNode action, long wakeTime, List<AiTraderPlan> plans) {
        // 平仓和反向开仓都被忽略时，隐藏整次反手。
        var legs = TradeActions.legs(action);
        if (legs.size() == 2) {
            return legs.stream().allMatch(a -> staleAction(a, wakeTime, plans));
        }
        JsonNode args = !action.hasNonNull("args") ? null : action.get("args");
        for (AiTraderPlan p : plans) {
            if (!Boolean.TRUE.equals(p.getStale())) {
                continue;
            }
            Long id = args == null || !args.hasNonNull("positionId") ? null : args.get("positionId").asLong();
            if (p.getPositionId() != null && id != null && id.longValue() == p.getPositionId()) {
                return true;
            }
            if ("open_position".equals(action.path("tool").asString(null))
                    && Objects.equals(p.getOpenedWakeTime(), wakeTime)
                    && args != null
                    && p.getSymbol().equals(args.path("symbol").asString(null))
                    && p.getSide().equals(args.path("side").asString(null))) {
                return true;
            }
        }
        return false;
    }

    /** 决策行的工具名列表（stale 治理后）：被忽略交易的动作名剔除，数据工具与其余动作照常 */
    public List<String> staleFilteredToolNames(AiTraderDecision d, List<AiTraderPlan> plans) {
        return staleFiltered(d, plans, a -> a.path("tool").asString(null));
    }

    /** 同上，给对话看的：没做成的动作名后面带状态（见 {@link TradeActions#label}） */
    public List<String> staleFilteredToolLabels(AiTraderDecision d, List<AiTraderPlan> plans) {
        return staleFiltered(d, plans, TradeActions::label);
    }

    private List<String> staleFiltered(AiTraderDecision d, List<AiTraderPlan> plans, Function<JsonNode, String> name) {
        if (d.getActionsJson() == null || d.getActionsJson().isBlank()) {
            return List.of();
        }
        try {
            ArrayNode arr = MAPPER.readValue(d.getActionsJson(), ArrayNode.class);
            List<String> out = new ArrayList<>(arr.size());
            for (JsonNode a : arr) {
                if (!a.hasNonNull("tool") || staleAction(a, d.getWakeTime(), plans)) {
                    continue;
                }
                out.add(name.apply(a));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }
}
