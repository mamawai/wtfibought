package com.mawai.wiibagent.llm;

import com.mawai.wiibagent.i18n.LangScope;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.StreamingParts;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolCallPart;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import reactor.core.publisher.Flux;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static com.mawai.wiibagent.i18n.Langs.en;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 执行工具：拼错工具名回执报错；同批多个 tool_call 并发跑、回执按 tool_call 顺序、语言跟过去；
 * 批里有串行工具就整批串行；收件箱里的消息在下一次调模型前追加进历史；调用方说收工就在回执入历史后结束；
 * 分段：纯文本答完一段就追加下一段接着跑，预算用尽也进下一段收尾，叫停了就不进。
 */
class ReactLoopTest {

    public static class EchoTools {
        @Tool(name = "echo", description = "回声")
        public String echo(String text) {
            return text;
        }
    }

    /** 两个工具各自在栅栏上等对方：顺序执行的话先跑的那个等到超时，只有并发才都能过；过了就报自己这根线程上的语言 */
    public static class BarrierTools {
        private final CyclicBarrier barrier = new CyclicBarrier(2);

        @Tool(name = "left", description = "左")
        public String left() {
            String r = await();
            // 故意比 right 晚完成：回执顺序要跟 tool_call 顺序走，不跟完成顺序走
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return r + " left";
        }

        @Tool(name = "right", description = "右")
        public String right() {
            return await() + " right";
        }

        private String await() {
            try {
                barrier.await(5, TimeUnit.SECONDS);
                return LangScope.current().code();
            } catch (Exception e) {
                return "ERROR " + e.getClass().getSimpleName();
            }
        }
    }

    /** 记同时在跑的最大个数与开跑顺序 */
    public static class CountingTools {
        private final AtomicInteger inFlight = new AtomicInteger();
        private final AtomicInteger maxInFlight = new AtomicInteger();
        private final List<String> started = Collections.synchronizedList(new ArrayList<>());

        @Tool(name = "trade", description = "动作")
        public String trade() {
            return run("trade");
        }

        @Tool(name = "quote", description = "行情")
        public String quote() {
            return run("quote");
        }

        private String run(String name) {
            started.add(name);
            maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            inFlight.decrementAndGet();
            return name + " ok";
        }
    }

    @Test
    void unknownToolNameAnsweredWithErrorInsteadOfThrowing() {
        ReactLoop.Result result = loop(modelCalling(List.of(call("c1", "ecoh", "{\"text\":\"hi\"}"))),
                Set.of(), new EchoTools())
                .run(List.of(new UserMessage("说点什么")), null, null, null);

        ToolResponseMessage.ToolResponse response = toolResponses(result).getFirst();
        assertThat(response.id()).isEqualTo("c1");
        assertThat(response.responseData()).startsWith("ERROR:").contains("ecoh").contains("echo");
        assertThat(result.modelCalls()).isEqualTo(2);
    }

    @Test
    void sameBatchToolsRunConcurrentlyInTheRunsLanguageAndRepliesKeepCallOrder() {
        ReactLoop loop = loop(modelCalling(List.of(call("c1", "left", "{}"), call("c2", "right", "{}"))),
                Set.of(), new BarrierTools());

        ReactLoop.Result result = en(() -> loop.run(List.of(new UserMessage("两边一起")), null, null, null));

        List<ToolResponseMessage.ToolResponse> responses = toolResponses(result);
        assertThat(responses).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("c1", "c2");
        // 字符串返回值经 Spring AI 默认转换器 JSON 编码，带引号
        assertThat(responses).extracting(ToolResponseMessage.ToolResponse::responseData)
                .containsExactly("\"en left\"", "\"en right\"");
    }

    /** 收件箱在每次调模型前取一次，追加在历史尾部：第一次调用之后到的消息，第二次调用就看得见 */
    @Test
    void inboxMessagesAppendedBeforeNextModelCall() {
        List<Prompt> prompts = new ArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return round.incrementAndGet() == 1
                    ? new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                            .toolCalls(List.of(call("c1", "echo", "{\"text\":\"hi\"}"))).build())))
                    : new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("收尾").build())));
        });
        java.util.Deque<Message> inbox = new java.util.ArrayDeque<>();
        ReactLoop.Listener listener = new ReactLoop.Listener() {
            @Override
            public List<Message> inbox() {
                List<Message> arrived = new ArrayList<>(inbox);
                inbox.clear();
                return arrived;
            }

            @Override
            public void message(Message message) {
                // 第一次模型回复之后"到达"一条报告
                if (message instanceof AssistantMessage assistant && assistant.hasToolCalls()) {
                    inbox.add(new UserMessage("【后台任务#1 完成】报告正文"));
                }
            }
        };

        ReactLoop.Result result = loop(model, Set.of(), new EchoTools())
                .run(List.of(new UserMessage("开始")), null, null, listener);

        // 第一次调用还没有报告，第二次调用的输入末尾（工具回执之后）有它
        assertThat(prompts.getFirst().getInstructions()).noneMatch(m -> "【后台任务#1 完成】报告正文".equals(m.getText()));
        assertThat(prompts.get(1).getInstructions().getLast().getText()).isEqualTo("【后台任务#1 完成】报告正文");
        assertThat(result.messages()).anyMatch(m -> "【后台任务#1 完成】报告正文".equals(m.getText()));
    }

    @Test
    void batchWithSerialToolRunsWholeBatchInOrder() {
        CountingTools tools = new CountingTools();
        loop(modelCalling(List.of(call("c1", "quote", "{}"), call("c2", "trade", "{}"))), Set.of("trade"), tools)
                .run(List.of(new UserMessage("先看后动")), null, null, null);

        assertThat(tools.maxInFlight.get()).isEqualTo(1);
        assertThat(tools.started).containsExactly("quote", "trade");
    }

    /** 调用方说收工：这批回执进了历史就结束，不再拿它去调模型 */
    @Test
    void stopWhenEndsRunOnceRepliesAreInHistory() {
        ReactLoop.Result result = ReactLoop.builder()
                .client(client(modelCalling(List.of(call("c1", "echo", "{\"text\":\"问题\"}"))), new EchoTools()))
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完"))
                .stopWhen(() -> true)
                .build()
                .run(List.of(new UserMessage("问用户")), null, null, null);

        assertThat(result.modelCalls()).isEqualTo(1);
        assertThat(result.messages().getLast()).isInstanceOf(ToolResponseMessage.class);
    }

    /** 分段：这一段答完（纯文本）就追加下一段的 user 消息接着调模型，前几段全在历史里；没有下一段才结束 */
    @Test
    void stagesAppendNextUserMessageAfterTextReplyUntilNoneLeft() {
        List<Prompt> prompts = new ArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(inv -> {
            prompts.add(inv.getArgument(0));
            return switch (round.incrementAndGet()) {
                case 1 -> response(AssistantMessage.builder().content("")
                        .toolCalls(List.of(call("c1", "echo", "{\"text\":\"查\"}"))).build());
                case 2 -> response(AssistantMessage.builder().content("第一段答完").build());
                default -> response(AssistantMessage.builder().content("第二段结论").build());
            };
        });
        Deque<UserMessage> pending = new ArrayDeque<>(List.of(new UserMessage("第二段：收尾")));
        List<Boolean> exhausted = new ArrayList<>();

        ReactLoop.Result result = ReactLoop.builder()
                .client(client(model, new EchoTools()))
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完"))
                .stages(budgetExhausted -> {
                    exhausted.add(budgetExhausted);
                    return Optional.ofNullable(pending.poll());
                })
                .build()
                .run(List.of(new UserMessage("第一段：处置")), null, null, null);

        assertThat(result.modelCalls()).isEqualTo(3);
        assertThat(exhausted).containsExactly(false, false);
        // 第三次调用的输入：第一段开场白、工具往返、第一段答复都在，第二段开场白压在最末
        List<Message> third = prompts.get(2).getInstructions();
        assertThat(third).anyMatch(m -> "第一段：处置".equals(m.getText()));
        assertThat(third.get(third.size() - 2).getText()).isEqualTo("第一段答完");
        assertThat(third.getLast().getText()).isEqualTo("第二段：收尾");
        assertThat(result.messages().getLast().getText()).isEqualTo("第二段结论");
    }

    /** 预算在工具边用尽（占位回执收束）也要进下一段让它收尾，问的时候标 budgetExhausted=true */
    @Test
    void stageStillEnteredWhenBudgetExhaustedAtToolEdge() {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(inv -> round.incrementAndGet() <= 2
                ? response(AssistantMessage.builder().content("")
                        .toolCalls(List.of(call("c" + round.get(), "echo", "{\"text\":\"再查\"}"))).build())
                : response(AssistantMessage.builder().content("预算尽了，直接收尾").build()));
        Deque<UserMessage> pending = new ArrayDeque<>(List.of(new UserMessage("第二段：不查了，写结论")));
        List<Boolean> exhausted = new ArrayList<>();

        ReactLoop.Result result = ReactLoop.builder()
                .client(client(model, new EchoTools()))
                .limiter(new ModelCallLimiter(2, "未执行", "预算已用完"))
                .stages(budgetExhausted -> {
                    exhausted.add(budgetExhausted);
                    return Optional.ofNullable(pending.poll());
                })
                .build()
                .run(List.of(new UserMessage("第一段")), null, null, null);

        assertThat(result.modelCalls()).isEqualTo(3);
        assertThat(exhausted).containsExactly(true, true);
        // 第二次的 tool_call 没执行：占位回执之后紧跟第二段，再是收尾正文
        List<Message> tail = result.messages().subList(result.messages().size() - 3, result.messages().size());
        assertThat(tail.get(0)).isInstanceOf(ToolResponseMessage.class);
        assertThat(((ToolResponseMessage) tail.get(0)).getResponses().getFirst().responseData()).isEqualTo("未执行");
        assertThat(tail.get(1).getText()).isEqualTo("第二段：不查了，写结论");
        assertThat(tail.get(2).getText()).isEqualTo("预算尽了，直接收尾");
    }

    /** 只剩最后一次调用时答完一段：下一段标 budgetExhausted=true，那一次只够收尾 */
    @Test
    void oneCallLeftCountsAsExhaustedForNextStage() {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(inv -> switch (round.incrementAndGet()) {
            case 1 -> response(AssistantMessage.builder().content("")
                    .toolCalls(List.of(call("c1", "echo", "{\"text\":\"查\"}"))).build());
            case 2 -> response(AssistantMessage.builder().content("第一段答完").build());
            default -> response(AssistantMessage.builder().content("收尾").build());
        });
        Deque<UserMessage> pending = new ArrayDeque<>(List.of(new UserMessage("第二段")));
        List<Boolean> exhausted = new ArrayList<>();

        ReactLoop.Result result = ReactLoop.builder()
                .client(client(model, new EchoTools()))
                .limiter(new ModelCallLimiter(3, "未执行", "预算已用完"))
                .stages(budgetExhausted -> {
                    exhausted.add(budgetExhausted);
                    return Optional.ofNullable(pending.poll());
                })
                .build()
                .run(List.of(new UserMessage("第一段")), null, null, null);

        // 第 2 次答完时还剩 1 次：标已用尽；第 3 次是最后一次，答完就收工
        assertThat(exhausted).containsExactly(true, true);
        assertThat(result.modelCalls()).isEqualTo(3);
    }

    /** 已被叫停就不开下一段：文本答完发现 cancel 已完成，连问都不问，直接收工 */
    @Test
    void cancelledRunDoesNotEnterNextStage() {
        CompletableFuture<Void> cancel = new CompletableFuture<>();
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        when(model.call(any(Prompt.class))).thenAnswer(inv -> {
            cancel.complete(null);
            return response(AssistantMessage.builder().content("第一段答完").build());
        });
        AtomicInteger asked = new AtomicInteger();

        ReactLoop.Result result = ReactLoop.builder()
                .client(client(model, new EchoTools()))
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完"))
                .stages(budgetExhausted -> {
                    asked.incrementAndGet();
                    return Optional.of(new UserMessage("第二段"));
                })
                .build()
                .run(List.of(new UserMessage("第一段")), null, cancel, null);

        assertThat(result.modelCalls()).isEqualTo(1);
        assertThat(asked.get()).isZero();
        assertThat(result.messages().getLast().getText()).isEqualTo("第一段答完");
    }

    /** 流式一帧一帧来（帧的形状和 OpenAiChatModel 出的一样，各部件带序号）：文字拼起来，推理和上游挂在工具调用上的签名在后面的帧里没有，也要留在历史里，下一次原样发回去 */
    @Test
    void streamedReasoningAndToolCallPayloadStayInTheHistory() {
        ToolCallPart signed = new ToolCallPart(call("c1", "echo", "{\"text\":\"hi\"}"),
                new OpaquePayload("openai.chat", "tool_call_additional_properties", "{\"sig\":\"abc\"}"), Map.of());
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.stream(any(Prompt.class))).thenAnswer(_ -> round.incrementAndGet() == 1
                ? Flux.just(frame(StreamingParts.partial(ReasoningPart.of("先看看"), 0)),
                        frame(StreamingParts.partial(TextPart.of("我查"), 1)), frame(StreamingParts.partial(TextPart.of("一下"), 1)),
                        frame(StreamingParts.partial(ToolCallPart.of(call("c1", "echo", "{\"te")), 2)),
                        frame(StreamingParts.complete(signed, 2)), frame(TextPart.of("")))
                : Flux.just(frame(TextPart.of("收尾"))));

        ReactLoop.Result result = ReactLoop.builder().client(client(model, new EchoTools())).streaming(true)
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完")).build()
                .run(List.of(new UserMessage("说点什么")), null, null, null);

        AssistantMessage first = (AssistantMessage) result.messages().get(1);
        assertThat(first.getText()).isEqualTo("我查一下");
        assertThat(first.getReasoning()).extracting(ReasoningPart::text).containsExactly("先看看");
        assertThat(first.getParts()).filteredOn(ToolCallPart.class::isInstance).containsExactly(signed);
    }

    /** 流式的帧合完就放掉：最后一帧上屏时，第一帧已经没人拿着，能被回收 */
    @Test
    void streamedFramesAreReleasedOnceMerged() {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        when(model.stream(any(Prompt.class))).thenReturn(Flux.range(1, 3).map(i -> frame(TextPart.of(String.valueOf(i)))));
        List<WeakReference<ChatResponse>> shown = new ArrayList<>();
        AtomicBoolean firstReleased = new AtomicBoolean();

        ReactLoop.Result result = ReactLoop.builder().client(client(model, new EchoTools())).streaming(true)
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完")).build()
                .run(List.of(new UserMessage("说点什么")), null, null, new ReactLoop.Listener() {
                    @Override
                    public void chunk(ChatResponse frame) {
                        shown.add(new WeakReference<>(frame));
                        if (shown.size() == 3) {
                            System.gc();
                            firstReleased.set(shown.getFirst().get() == null);
                        }
                    }
                });

        assertThat(result.messages().getLast().getText()).isEqualTo("123");
        assertThat(firstReleased).isTrue();
    }

    private static ChatResponse frame(MessagePart part) {
        return response(AssistantMessage.builder().part(part).build());
    }

    private static ChatResponse response(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static AssistantMessage.ToolCall call(String id, String name, String arguments) {
        return new AssistantMessage.ToolCall(id, "function", name, arguments);
    }

    /** 第一次回这批 tool_call，第二次收尾 */
    private static ChatModel modelCalling(List<AssistantMessage.ToolCall> toolCalls) {
        ChatModel model = mock(ChatModel.class);
        when(model.getOptions()).thenReturn(ToolCallingChatOptions.builder().build());
        AtomicInteger round = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(inv -> round.incrementAndGet() == 1
                ? new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("")
                        .toolCalls(toolCalls).build())))
                : new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("收尾").build()))));
        return model;
    }

    private static ReactLoop loop(ChatModel model, Set<String> serialTools, Object toolkit) {
        return ReactLoop.builder()
                .client(client(model, toolkit))
                .limiter(new ModelCallLimiter(5, "未执行", "预算已用完"))
                .serialTools(serialTools)
                .build();
    }

    private static LlmClient client(ChatModel model, Object toolkit) {
        return LlmClient.builder()
                .model(model)
                .systemPrompt("测试")
                .tools(List.of(ToolCallbacks.from(toolkit)))
                .build();
    }

    private static List<ToolResponseMessage.ToolResponse> toolResponses(ReactLoop.Result result) {
        return result.messages().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast)
                .flatMap(t -> t.getResponses().stream())
                .toList();
    }
}
