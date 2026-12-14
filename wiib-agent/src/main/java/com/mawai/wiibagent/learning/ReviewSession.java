package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.agy.AgyRunner;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.llm.BoundedRuns;
import com.mawai.wiibagent.llm.LlmClient;
import com.mawai.wiibagent.llm.ModelCallLimiter;
import com.mawai.wiibagent.llm.ReactLoop;
import com.mawai.wiibagent.llm.ToolCallTraceHook;
import com.mawai.wiibagent.llm.UsageTrackingChatModel;
import com.mawai.wiibagent.trader.TraderModelFactory;
import com.mawai.wiibagent.trader.wakeup.WakeTrace;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.enums.AgentLang;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 带只读工具的复盘会话，单笔复盘和每日反思共用：给系统提示词、分好块的开场素材、工具和模型调用次数上限，限时跑到它交出正文。
 * 主人的 trader 配了 agy 的交给 agy 跑（工具经 MCP 给它），别的走自家的 ReAct 循环。
 * 工具调用和用量落在 finally：超时作废的那次，调过的工具和烧掉的 token 也是真的。过程记进轨迹，不上现场流
 */
@Component
@RequiredArgsConstructor
class ReviewSession {

    private final TraderModelFactory modelFactory;
    private final PromptCatalog prompts;
    /** 限时跑会话：到点或关停叫停 */
    private final BoundedRuns runs;
    private final AgyRunner agy;

    /**
     * 返回最后一条有正文的回复，没有返回 null
     *
     * @param userParts 开场素材，一块一条；自家循环接成一条消息，agy 一条装不下时在整块之间分开发
     * @param label     这一次是谁，当线程名
     */
    String run(AiTrader trader, String system, List<String> userParts, List<ToolCallback> tools, int maxCalls,
               AgentLang lang, AiTraderDecision d, WakeTrace trace, long deadline, String label) throws Exception {
        if (trader.getAgyModel() != null) {
            return runOnAgy(trader, system, userParts, tools, maxCalls, lang, d, trace, deadline, label);
        }
        String user = String.join("", userParts);
        UsageTrackingChatModel model = new UsageTrackingChatModel(modelFactory.modelFor(trader));
        ToolCallTraceHook calls = new ToolCallTraceHook();
        LlmClient client = LlmClient.builder().model(model).systemPrompt(system).tools(tools).build();
        String notExecuted = prompts.get(lang, "llm.callLimit.notExecuted");
        ReactLoop loop = ReactLoop.builder().client(client)
                .limiter(new ModelCallLimiter(maxCalls, notExecuted, prompts.get(lang, "llm.callLimit.lastCall")))
                .trace(calls)
                .build();
        trace.prompt(system, user);
        // 停止信号交给循环：到点或叫停时完成它，在途模型流不再往下烧
        BoundedRuns.Work<ReactLoop.Result> session = stop -> {
            trace.callStart();
            return loop.run(List.of(new UserMessage(user)), null, stop, new ReactLoop.Listener() {
                @Override
                public void message(Message m) {
                    if (m instanceof AssistantMessage assistant) {
                        trace.callEnd(assistant.getText(), assistant.getToolCalls());
                    } else if (m instanceof ToolResponseMessage responses) {
                        for (ToolResponseMessage.ToolResponse r : responses.getResponses()) {
                            // 回的是保险丝那句占位：这次调用没执行
                            if (notExecuted.equals(r.responseData())) {
                                trace.toolSkipped(r.id(), r.name(), r.responseData());
                            } else {
                                trace.toolResult(r.id(), r.name(), r.responseData());
                            }
                        }
                        trace.callStart();
                    }
                }
            });
        };
        try {
            // 叫停之后不等线程停下
            ReactLoop.Result result = runs.run(label, session, deadline, Duration.ZERO);
            String output = null;
            for (Message m : result.messages()) {
                if (m instanceof AssistantMessage assistant && assistant.getText() != null && !assistant.getText().isBlank()) {
                    output = assistant.getText();
                }
            }
            return output;
        } finally {
            d.setActionsJson(MAPPER.writeValueAsString(calls.calls()));
            d.setToolCalls(calls.calls().size());
            UsageTrackingChatModel.UsageSnapshot usage = model.snapshot();
            d.setModelCalls(usage.modelCalls());
            d.setPromptTokens(usage.promptTokens());
            d.setCompletionTokens(usage.completionTokens());
            d.setTotalTokens(usage.totalTokens());
            d.setCachedTokens(usage.cachedTokens());
        }
    }

    /**
     * 同一个会话换成由 agy 跑：工具经 MCP 给它，过程照样记进轨迹。
     * 素材一条消息装不下就分几条先后发，只在整块之间分；前面几条末尾交代一句还没发完，它答一句就发下一条。
     * 返回它最后答的全文。工具都是只读的，叫停之后不等在途的
     */
    private String runOnAgy(AiTrader trader, String system, List<String> userParts, List<ToolCallback> tools, int maxCalls,
                            AgentLang lang, AiTraderDecision d, WakeTrace trace, long deadline, String label) throws Exception {
        // 工具在 agy 那里的名字带前缀，接在系统提示词后面交代一句
        String systemPrompt = system + "\n\n" + prompts.get(lang, "agy.toolNote");
        List<String> messages = AgyRunner.messages(userParts, AgyRunner.MESSAGE_BYTES);
        for (int i = 0; i < messages.size() - 1; i++) {
            messages.set(i, messages.get(i) + "\n"
                    + prompts.get(lang, "agy.moreToCome", Map.of("no", i + 1, "total", messages.size())));
        }
        Iterator<String> rest = messages.subList(1, messages.size()).iterator();
        // 两种复盘共用一个工作目录：它们共用一个复盘位，不会同时跑。
        // 前面每条它各答一次，这几次不占复盘本身的调用次数
        AgyRunner.Round round = agy.open(new AgyRunner.Job(trader.getUserId(), "t" + trader.getId() + "/review",
                trader.getAgyModel(), systemPrompt, false, tools,
                new ModelCallLimiter(maxCalls + messages.size() - 1, prompts.get(lang, "llm.callLimit.notExecuted"),
                        prompts.get(lang, "llm.callLimit.lastCall")),
                prompts.get(lang, "agy.builtinResult")), new Traced(trace), List::of);
        trace.prompt(systemPrompt, messages.getFirst());
        try {
            return round.run(label, messages.getFirst(),
                    (reply, exhausted) -> rest.hasNext() ? Optional.of(rest.next()) : Optional.empty(),
                    deadline, Duration.ZERO).getLast();
        } finally {
            AgyRunner.Tally tally = round.close(Duration.ZERO);
            d.setActionsJson(MAPPER.writeValueAsString(tally.toolCalls()));
            d.setToolCalls(tally.toolCalls().size());
            d.setModelCalls(tally.modelCalls());
            d.setPromptTokens(tally.usage().promptTokens());
            d.setCompletionTokens(tally.usage().completionTokens());
            d.setTotalTokens(tally.usage().totalTokens());
            d.setCachedTokens(tally.usage().cachedTokens());
        }
    }

    /** 轨迹接上 agy 那头报过来的过程 */
    private record Traced(WakeTrace trace) implements AgyRunner.Trace {

        @Override
        public void callStart() {
            trace.callStart();
        }

        @Override
        public void stage(String instruction) {
            trace.stage(instruction);
        }

        @Override
        public void token(String text) {
            trace.token(text);
        }

        @Override
        public void callEnd(String text, List<AssistantMessage.ToolCall> toolCalls) {
            trace.callEnd(text, toolCalls);
        }

        @Override
        public void toolResult(String id, String name, String result) {
            trace.toolResult(id, name, result);
        }

        @Override
        public void toolSkipped(String id, String name, String result) {
            trace.toolSkipped(id, name, result);
        }
    }
}
