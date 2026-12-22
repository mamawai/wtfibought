package com.mawai.wiibagent.promptgen;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.llm.LlmClient;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static com.mawai.wiibagent.promptgen.PromptGenFacts.NOTES_MARK;
import static com.mawai.wiibagent.promptgen.PromptGenWords.PROMPT_GEN;
import static com.mawai.wiibagent.trader.TraderService.MAX_CUSTOM_PROMPT;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 生成器 agent 自己的三个工具，每轮新建、绑在这一轮的现场上。
 * 读 trader 数据的另外五个直接用 {@code TraderQueryToolkit}。
 */
public class PromptGenToolkit {

    public static final String ASK_USER = "ask_user";
    public static final String WRITE_DRAFT = "write_draft";
    /** 两版之间最多问几题 */
    public static final int MAX_ASKS = 10;

    private static final Pattern NOTES_LINE =
            Pattern.compile("^[ \\t]*" + Pattern.quote(NOTES_MARK) + "[ \\t]*$", Pattern.MULTILINE);

    private final PromptGenRun run;
    /** 写稿人：同一个模型、不挂工具、系统提示词是写稿规则 */
    private final LlmClient writer;
    private final PlayStatsAssembler playStats;

    /** 写稿人的输出拆开后 */
    record Draft(String body, String notes) {
    }

    PromptGenToolkit(PromptGenRun run, LlmClient writer, PlayStatsAssembler playStats) {
        this.run = run;
        this.writer = writer;
        this.playStats = playStats;
    }

    // 论点战绩是代码配对算好的，样本少的标签只给笔数
    @Tool(name = "trader_play_stats")
    @Text(zh = "取委托人的 trader 本局按论点标签（playType）聚合的已平仓战绩：每个标签的笔数、胜负与盈亏，由代码配对统计。",
          en = """
            Get the owner's trader closed-trade record in the current game grouped by thesis tag (playType):
            trade count, wins/losses and PnL per tag, paired and computed by code.""")
    public String traderPlayStats() {
        if (run.trader() == null) {
            return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("hasTrader", false));
        }
        String block = playStats.assemble(run.trader());
        return block == null ? PROMPT_GEN.noPlayStats() : block;
    }

    // 推题卡即收工，回答作为下一条用户消息进来
    @Tool(name = ASK_USER)
    @Text(zh = """
            给用户展示一张题卡并结束这一轮，用户的回答会作为下一条消息到来。
            题卡上是：题目、你推荐的选项和理由、2~4 个其他选项；用户也可以不选、自己填写。""",
          en = """
            Show the user one question card and end this turn; their answer arrives as the next message.
            A card has the question, your recommended option with the reason, and 2-4 other options;
            the user can also skip the options and type their own answer.""")
    public String askUser(
            @ToolParam(description = "Short English slug for what this question settles; required items must use their fixed keys")
            String key,
            @ToolParam(description = "The question, in the conversation language")
            String question,
            @ToolParam(description = "The option you recommend, phrased so it can go straight into the instruction")
            String recommended,
            @ToolParam(description = "Why you recommend it: cite the data you read (numbers and sample size) or say what you based it on")
            String reason,
            @ToolParam(description = "2-4 other options, mutually exclusive with the recommended one and with each other")
            List<String> options) {
        if (run.asked()) {
            return askRefused(PROMPT_GEN.askOnePerTurn());
        }
        List<PromptGenHistory.Step> steps = PromptGenHistory.steps(run.messages());
        // 还缺的必问项不受题数上限管：不然问满了又写不了稿，对话就卡死了
        boolean missingRequired = PromptGenHistory.missing(steps, run.required(steps))
                .contains(PromptGenHistory.key(key));
        if (!missingRequired && PromptGenHistory.asksSinceDraft(steps) >= MAX_ASKS) {
            return askRefused(PROMPT_GEN.askLimit(MAX_ASKS));
        }
        // 题卡内容就是这次调用的参数，这一轮收工后页面从历史里读
        run.markAsked();
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("shown", true)
                .put("message", PROMPT_GEN.askShown()));
    }

    // 正文由写稿人流式写，写完回给 agent
    @Tool(name = WRITE_DRAFT)
    @Text(zh = "让写稿人按目前的问答写出指令的新一版，正文流式展示给用户，写完把正文和 notes 回给你。",
          en = """
            Have the writer produce the next version of the instruction from the Q&A so far. The body is streamed
            to the user; when done you get the body and notes back.""")
    public String writeDraft(
            @ToolParam(description = "What the writer needs beyond the Q&A log (attached automatically): data findings with numbers, how you read the answers, and for a revision exactly what to change")
            String brief,
            @ToolParam(description = "true when you have nothing left to ask and this is the final version")
            boolean finalVersion) {
        // 题卡已经推出去了：先等用户回答，不然这道题在历史里永远配不上回答
        if (run.asked()) {
            return notWritten(PROMPT_GEN.draftAfterAsk());
        }
        List<PromptGenHistory.Step> steps = PromptGenHistory.steps(run.messages());
        List<String> missing = PromptGenHistory.missing(steps, run.required(steps));
        if (!missing.isEmpty()) {
            return notWritten(PROMPT_GEN.requiredMissing(String.join(", ", missing)));
        }
        if (run.staged() != null) {
            return notWritten(PROMPT_GEN.draftOnce());
        }

        PromptGenHistory.Drafted last = PromptGenHistory.lastDraft(steps);
        String transcript = PromptGenHistory.transcript(steps, PROMPT_GEN.userNote());
        UserMessage input = new UserMessage(PROMPT_GEN.writerInput(transcript.isEmpty() ? PROMPT_GEN.noQa() : transcript,
                Objects.requireNonNullElse(brief, ""), last == null ? PROMPT_GEN.noPrevious() : last.body()));

        run.status("writing");
        String raw = write(List.of(input));
        Draft draft = raw == null ? null : split(raw);
        if (draft != null && draft.body().length() > MAX_CUSTOM_PROMPT) {
            // 超长只重写一次；再发一次 writing，页面据此把首稿清掉
            run.status("writing");
            raw = write(List.of(input, AssistantMessage.builder().content(raw).build(),
                    new UserMessage(PROMPT_GEN.shrink(MAX_CUSTOM_PROMPT, NOTES_MARK))));
            draft = raw == null ? null : split(raw);
        }
        if (draft == null) {
            return notWritten(PROMPT_GEN.writeCancelled());
        }
        if (draft.body().isBlank()) {
            return notWritten(PROMPT_GEN.emptyDraft());
        }
        if (draft.body().length() > MAX_CUSTOM_PROMPT) {
            draft = new Draft(truncate(draft.body(), MAX_CUSTOM_PROMPT), (draft.notes() + "\n"
                    + PROMPT_GEN.truncatedNote(MAX_CUSTOM_PROMPT)).strip());
        }

        PromptGenHistory.Drafted drafted = new PromptGenHistory.Drafted(
                run.store().nextNo(run.userId()), draft.body(), draft.notes(), finalVersion);
        run.stage(drafted);
        return MAPPER.writeValueAsString(MAPPER.createObjectNode()
                .put("no", drafted.no())
                .put("finalVersion", finalVersion)
                .put("body", drafted.body())
                .put("notes", drafted.notes()));
    }

    /** 流式写稿，逐段推给页面；用户点了停止返回 null */
    private String write(List<Message> messages) {
        StringBuilder out = new StringBuilder();
        try (Stream<ChatResponse> frames = writer.streamingExecute(messages, run.cancel()).toStream()) {
            Iterator<ChatResponse> iterator = frames.iterator();
            while (!run.cancelled() && iterator.hasNext()) {
                ChatResponse frame = iterator.next();
                if (frame.getResults().isEmpty()) {
                    continue;
                }
                String text = frame.getResults().getFirst().getOutput().getText();
                if (text != null && !text.isEmpty()) {
                    out.append(text);
                    run.emit("draft", MAPPER.createObjectNode().put("text", text));
                }
            }
        }
        return run.cancelled() ? null : out.toString();
    }

    /** 正文 + 单独一行分界 + notes；没写分界就全算正文 */
    static Draft split(String raw) {
        String[] parts = NOTES_LINE.split(raw.replace("\r\n", "\n").strip(), 2);
        return new Draft(parts[0].strip(), parts.length > 1 ? parts[1].strip() : "");
    }

    /** 截到 max 个 UTF-16 单元，不把代理对切成半个 */
    static String truncate(String text, int max) {
        return text.substring(0, Character.isHighSurrogate(text.charAt(max - 1)) ? max - 1 : max);
    }

    private static String askRefused(String message) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("shown", false).put("message", message));
    }

    private static String notWritten(String message) {
        return MAPPER.writeValueAsString(MAPPER.createObjectNode().put("written", false).put("message", message));
    }
}
