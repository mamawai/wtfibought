package com.mawai.wiibagent.learning;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibagent.agy.AgyFailure;
import com.mawai.wiibagent.i18n.LocalizedToolCallbacks;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.llm.LlmErrorMessages;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.wakeup.WakeTrace;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * 整理记忆回路，只做一件事：维护经验提醒（{@link TraderReminders}）。
 * 代码备料（这一批单子的事实表、这一期的影子单、看法对账、行情、盯盘布防、现在的记忆）→ 一个会话写【记忆更新】，
 * 只带 round_detail 一个工具查它自己过去某一轮；管理员的 trader 配了 agy 的交给 agy 跑，素材一条消息装不下时分几条先后发（{@link ReviewSession}）
 * → 落 REVIEW 行 → 按行落改动（毛病的时间段由代码记）→ 给这一批单子和这一期的影子单盖上这篇的编号 → 全文写回 ai_trader.memory。
 * REVIEW 行公开上时间线：本期改动加整理完的全文；memory_after 存全文快照（一条都没有是空串）；
 * 系统提示、用户消息和模型输出落 trace_json，只有委托人看得到。
 * <p>
 * 收平仓不晚于窗口右端、还没在整理记忆时看过的单子；行情、布防、撤单、看法对账的窗口整体晚 24 小时（见 {@link #WINDOW_LAG_MS}）。
 * 没有素材（没有可收的单子、也没有出了结果的影子单）不落行、不调模型，只看毛病过期，窗口并入下次。
 * 失败语义：ERROR 行留痕、记忆不动、这一批不盖编号下次还在、不计连败；
 * 没有【记忆更新】、或者一行都认不出也没写「本期无更新」都算失败，模型写的原文照存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ReviewRunner {

    /** 一篇最多跑多久 */
    static final int REVIEW_TIMEOUT_SECONDS = 1800;
    /** 一篇最多调几次模型：素材都在开场里，工具只用来查过去某一轮 */
    static final int MAX_MODEL_CALLS = 8;
    /** REVIEW 行的 interval 标记整理记忆的节奏（wake_time=日线边界），与 trader 唤醒档位无关 */
    static final String REVIEW_INTERVAL_CODE = "1d";
    /** 行情、布防、撤单、看法对账的窗口右端比整理记忆的时刻早多久，单子也要平仓满这么久才收：事实表要看到出场后 24 小时 */
    static final long WINDOW_LAG_MS = 24 * 3_600_000L;

    private final ReviewMaterialAssembler assembler;
    private final AiTraderDecisionMapper decisionMapper;
    private final PromptCatalog prompts;
    private final UserLangResolver userLangResolver;
    private final ReviewOutputParser parser;
    private final TraderReminders reminders;
    private final TraderPlanStore planStore;
    /** 这一期的影子单落库后记上这篇的编号 */
    private final TraderShadowStore shadowStore;
    /** 只取 round_detail 这一个工具 */
    private final DebriefToolkit debriefToolkit;
    private final LocalizedToolCallbacks localizedTools;
    /** 带工具的会话在这里跑：自家循环，或者交给 agy */
    private final ReviewSession session;
    private final TransactionTemplate transactionTemplate;

    /** 时限注入点：测试把它调短 */
    int timeoutSeconds = REVIEW_TIMEOUT_SECONDS;

    /** 点播与动作面板的准入预检：有没有素材要当场答复；查不动就当没有 */
    public boolean hasMaterial(AiTrader trader, long nowMs) {
        try {
            return assembler.hasNewMaterial(trader, nowMs - WINDOW_LAG_MS);
        } catch (Exception e) {
            log.warn("[Review] 素材预检失败 traderId={} msg={}", trader.getId(), e.toString());
            return false;
        }
    }

    /** 窗口左端接上一篇的右端；本局首篇从头 */
    private static long windowFrom(AiTraderDecision last) {
        return last == null ? 0 : last.getWakeTime() - WINDOW_LAG_MS;
    }

    /** 毛病的日期记哪一天：窗口右端那一刻的新加坡日期，右端正好是 0 点算前一天。这一批单子的平仓日都不晚于它 */
    static LocalDate day(long boundaryMs) {
        return Instant.ofEpochMilli(boundaryMs - WINDOW_LAG_MS - 1).atZone(SGT.ZONE).toLocalDate();
    }

    /** 到点了但不整理记忆的交易员（暂停的、关着记忆开关的）：只看毛病过期 */
    public void expireOnly(AiTrader trader, long boundaryMs) {
        reminders.expire(trader, day(boundaryMs), userLangResolver.of(trader.getUserId()));
    }

    /** 整理记忆入口，boundaryMs 是这篇的时刻（08:00 边界，或点播的那一刻）；无素材静默跳过 */
    public void review(AiTrader trader, long boundaryMs) {
        long start = System.currentTimeMillis();
        long deadline = start + timeoutSeconds * 1000L;
        // 语言查一次用到底：素材段名、系统提示、行首固定词必须是同一门
        AgentLang lang = userLangResolver.of(trader.getUserId());
        AiTraderDecision d = new AiTraderDecision();
        d.setTraderId(trader.getId());
        d.setRoundNo(trader.getRoundNo());
        d.setWakeTime(boundaryMs);
        d.setIntervalCode(REVIEW_INTERVAL_CODE);
        d.setKind(AiTraderDecision.KIND_REVIEW);
        d.setToolCalls(0);
        // 整理记忆不走现场流，轨迹自己拿着
        WakeTrace trace = new WakeTrace(trader.getId(), AiTraderDecision.KIND_REVIEW, null, boundaryMs, timeoutSeconds, null, 0, 0);
        try {
            long fromMs = windowFrom(assembler.lastReview(trader.getId(), trader.getRoundNo()));
            long toMs = boundaryMs - WINDOW_LAG_MS;
            LocalDate day = day(boundaryMs);
            if (!assembler.hasNewMaterial(trader, toMs)) {
                // 没素材也看毛病过期
                reminders.expire(trader, day, lang);
                log.info("[Review] 无新素材跳过 traderId={} boundary={}", trader.getId(), boundaryMs);
                return;
            }
            ReviewMaterialAssembler.ReviewMaterial material = assembler.assemble(trader, fromMs, toMs, lang);
            String output = session.run(trader, prompts.get(lang, "reviewer.system"),
                    userParts(trader, material, fromMs, toMs, boundaryMs, lang),
                    localizedTools.of(lang, debriefToolkit.roundDetailFor(trader)), MAX_MODEL_CALLS, lang, d, trace, deadline,
                    "review traderId=" + trader.getId());
            if (output == null || output.isBlank()) {
                d.setStatus(AiTraderDecision.STATUS_ERROR);
                d.setError(prompts.get(lang, "reviewer.error.emptyOutput"));
                insert(d, trace, start);
                log.warn("[Review] 模型输出为空 traderId={} boundary={}", trader.getId(), boundaryMs);
                return;
            }
            d.setReasoning(output.strip());
            ReviewOutputParser.Parsed parsed = parser.parse(output, lang);
            if (parsed == null || parsed.ops().isEmpty() && !parsed.noUpdates()) {
                // 没有【记忆更新】，或一行都认不出、也没写「本期无更新」：记成 ERROR，原文照存，记忆不动；这一批没盖编号，下次还在
                d.setStatus(AiTraderDecision.STATUS_ERROR);
                d.setError(prompts.get(lang, "reviewer.error.noOps"));
                insert(d, trace, start);
                log.warn("[Review] 记忆更新解析为空，记忆不动 traderId={}", trader.getId());
                return;
            }
            d.setStatus(AiTraderDecision.STATUS_OK);
            // 落行、落改动、盖编号、写全文在一个事务里：中途出错整篇回滚，这一批没盖编号下次还在
            transactionTemplate.executeWithoutResult(_ -> {
                // 先落行拿 id
                insert(d, trace, start);
                List<String> changes = reminders.apply(trader.getId(), trader.getRoundNo(), d.getId(), day, parsed.ops(), lang);
                planStore.markReviewed(material.planIds(), d.getId());
                shadowStore.markReviewed(material.shadowIds(), d.getId());
                log.info("[Review] 整理记忆落库 traderId={} 这一批单子{}笔 影子单{}张 认出{}行 生效{}条",
                        trader.getId(), material.planIds().size(), material.shadowIds().size(), parsed.ops().size(), changes.size());
                String rendered = reminders.writeMemory(trader, lang);
                d.setReasoning(publicText(changes, rendered, lang));
                // 一条都没有也存空串：「最近一次整理记忆的时刻」看的是这一列非空
                d.setMemoryAfter(rendered == null ? "" : rendered);
                decisionMapper.update(null, new LambdaUpdateWrapper<AiTraderDecision>()
                        .eq(AiTraderDecision::getId, d.getId())
                        .set(AiTraderDecision::getReasoning, d.getReasoning())
                        .set(AiTraderDecision::getMemoryAfter, d.getMemoryAfter()));
            });
        } catch (Exception e) {
            Throwable t = e instanceof ExecutionException && e.getCause() != null ? e.getCause() : e;
            // ERROR 行公开上时间线：只存归类文案（上游原文可能带网关 URL/key），原文进日志
            String msg = t instanceof BoundedRuns.CutException ? prompts.get(lang, "reviewer.error.interrupted")
                    : t instanceof TimeoutException
                    ? prompts.get(lang, "reviewer.error.timeout", Map.of("seconds", timeoutSeconds))
                    : AgyFailure.in(t) instanceof AgyFailure agyFailure ? agyFailure.describe(prompts, lang)
                    : LlmErrorMessages.classify(t, prompts, lang);
            // 落库那个事务回滚的话行已经不在了：id 清掉，重落一行 ERROR
            d.setId(null);
            d.setStatus(AiTraderDecision.STATUS_ERROR);
            d.setError(msg);
            insert(d, trace, start);
            // 不计连败不暂停：整理记忆失败没有资金风险，明天素材还在
            if (t instanceof BoundedRuns.CutException) {
                log.info("[Review] 服务关停，整理记忆提前收尾 traderId={} boundary={}", trader.getId(), boundaryMs);
            } else {
                log.warn("[Review] 整理记忆失败 traderId={} boundary={} msg={}", trader.getId(), boundaryMs, msg, t);
            }
        }
    }

    /** 落 REVIEW 行，带上耗时和过程轨迹 */
    private void insert(AiTraderDecision d, WakeTrace trace, long start) {
        d.setLatencyMs((int) (System.currentTimeMillis() - start));
        trace.end(d.getStatus(), d.getError(), null, d.getLatencyMs(), d.getModelCalls(), d.getTotalTokens());
        d.setTraceJson(trace.toJson());
        decisionMapper.insert(d);
    }

    /** REVIEW 行的公开正文：本期改动一条一行，空一行，再是整理完的全文 */
    private String publicText(List<String> changes, String rendered, AgentLang lang) {
        StringBuilder sb = new StringBuilder(prompts.get(lang, "reminder.change.header")).append('\n');
        if (changes.isEmpty()) {
            sb.append(prompts.get(lang, "reminder.change.none"));
        } else {
            sb.append(String.join("\n", changes));
        }
        return sb.append("\n\n").append(rendered == null ? prompts.get(lang, "reminder.none") : rendered).toString();
    }

    /**
     * 整理记忆的用户消息：窗口 + 委托人指令 + 这一批单子 + 影子单 + 看法对账 + 行情 + 盯盘布防 + 现在的记忆 + 收尾。
     * 给出来是切好的整块，接起来就是全文：交给 agy 时一条消息装不下，就在块和块之间分开发
     */
    List<String> userParts(AiTrader trader, ReviewMaterialAssembler.ReviewMaterial m, long fromMs, long toMs, long nowMs,
                           AgentLang lang) {
        String from = fromMs == 0 ? prompts.get(lang, "reviewer.label.windowStart")
                : SGT.shortFormat(fromMs);
        StringBuilder head = new StringBuilder();
        head.append(prompts.get(lang, "reviewer.label.window", Map.of(
                "from", from, "to", SGT.shortFormat(toMs), "now", SGT.shortFormat(nowMs)))).append("\n\n");
        // 委托人的交易指令是目标与边界，排在硬事实之前；委托人亲笔原样注入不翻译
        head.append(prompts.get(lang, "reviewer.label.ownerInstructions")).append('\n');
        head.append(trader.getCustomPrompt() == null || trader.getCustomPrompt().isBlank()
                ? prompts.get(lang, "reviewer.label.ownerInstructionsEmpty") : trader.getCustomPrompt()).append("\n\n");
        List<String> parts = new ArrayList<>();
        parts.add(head.toString());
        for (String block : List.of(m.casesBlock(), m.shadowBlock(), m.viewBlock(), m.marketBlock(), m.watchBlock())) {
            if (!block.isBlank()) {
                parts.add(block + '\n');
            }
        }
        // 输出语言硬收尾：用户消息最末一行，排在素材与记忆之后——它们可能是另一门语言
        parts.add(m.remindersBlock() + '\n' + prompts.get(lang, "reviewer.label.closing")
                + '\n' + prompts.get(lang, "reviewer.label.outputLanguage"));
        return parts;
    }
}
