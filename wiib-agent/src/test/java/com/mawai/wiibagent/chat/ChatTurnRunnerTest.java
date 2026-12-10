package com.mawai.wiibagent.chat;

import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.chat.gate.ApprovalRegistry;
import com.mawai.wiibagent.chat.gate.WorkbenchRunRegistry;
import com.mawai.wiibagent.chat.run.ChildRun;
import com.mawai.wiibagent.chat.run.ChildRunRegistry;
import com.mawai.wiibagent.chat.store.ChatContextStore;
import com.mawai.wiibagent.llm.ChatEndpoints;
import com.mawai.wiibagent.llm.SearchEvent;
import com.mawai.wiibagent.analysis.DeepAnalysisService;
import com.mawai.wiibagent.behavior.BehaviorAnalysisService;
import com.mawai.wiibagent.toolkit.CrossAssetToolkit;
import com.mawai.wiibagent.toolkit.DerivativesToolkit;
import com.mawai.wiibagent.toolkit.EconCalendarToolkit;
import com.mawai.wiibagent.toolkit.FundFlowToolkit;
import com.mawai.wiibagent.toolkit.IndicatorToolkit;
import com.mawai.wiibagent.toolkit.MarketToolkit;
import com.mawai.wiibagent.toolkit.NewsToolkit;
import com.mawai.wiibagent.toolkit.WhaleToolkit;
import com.mawai.wiibagent.trader.TraderChatService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 一轮对话的编排。跑的是<b>生产叶子</b>（真 {@link ChatAgentFactory} + 打桩的 ChatModel），
 * 不是手搭的假 agent——要钉的正是"runner 与真叶子接在一起"这件事。
 */
class ChatTurnRunnerTest {

    private static final String SESSION = "wb-1-runner";
    /** 生产口径的调用上限 */
    private static final int LIMIT = 8;

    private final ChatModel deep = ChatTestEndpoints.model();
    private final ChatModel light = ChatTestEndpoints.model();
    private final ApprovalRegistry registry = new ApprovalRegistry();
    private final ChatContextStore contextStore = ChatTestEndpoints.contextStore();
    private final ChildRunRegistry childRuns = ChatTestEndpoints.childRuns(contextStore);
    private final NewsToolkit newsToolkit = ChatTestEndpoints.newsToolkit();
    private final TraderChatService traderChatService = mock(TraderChatService.class);
    /** userId=1 名下唯一的 trader */
    private final AiTrader mine = new AiTrader();

    /** 主 agent 每次收到的 Prompt：上下文到底喂进去了什么，只有它说得清 */
    private final List<Prompt> mainPrompts = new CopyOnWriteArrayList<>();
    private final StringBuilder answer = new StringBuilder();
    /** 主 agent 报的搜索过程 */
    private final List<SearchEvent> search = new CopyOnWriteArrayList<>();
    /** 真注册表 + 只收 tool_calls 的出口：工具调用事件是不是连名带参推出去了 */
    private final WorkbenchRunRegistry runRegistry = new WorkbenchRunRegistry();
    private final List<ObjectNode> toolCallEvents = new CopyOnWriteArrayList<>();
    /** 叶子用的端点（叶子指纹含 userId，trader 工具按它认人）；要别的端点能力的用例自己换 */
    private ChatEndpoints llmConfig = ChatTestEndpoints.eps(1L, "gpt-5");

    private static ChatResponse responseOf(AssistantMessage message) {
        return new ChatResponse(List.of(new Generation(message)));
    }

    private static AssistantMessage toolCall(String name, String args) {
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", name, args))).build();
    }

    /** 与 SseChatModel.searchFrame 同形：空文本帧 + 响应 metadata 上挂事件 JSON */
    private static ChatResponse searchFrame(SearchEvent event) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(""))),
                ChatResponseMetadata.builder().keyValue(SearchEvent.KEY, event.toJson()).build());
    }

    /** 主 agent 一句话收尾，顺手记下它收到的 Prompt */
    private void mainAnswers(String text) {
        when(deep.stream(any(Prompt.class))).thenAnswer(inv -> {
            mainPrompts.add(inv.getArgument(0));
            return Flux.just(responseOf(new AssistantMessage(text)));
        });
    }

    /** 主 agent 先调一个工具再收尾：真走一遍 ReAct 的工具边，否则验不到工具挂没挂上 */
    private void mainCallsThenAnswers(String tool, String args, String text) {
        AtomicInteger calls = new AtomicInteger();
        when(deep.stream(any(Prompt.class))).thenAnswer(inv -> {
            mainPrompts.add(inv.getArgument(0));
            return Flux.just(calls.getAndIncrement() == 0
                    ? responseOf(toolCall(tool, args))
                    : responseOf(new AssistantMessage(text)));
        });
    }

    /** 主 agent 跑在 Antigravity 来源的端点上，先调 web_search 再收尾 */
    private void mainWebSearchesThenAnswers() {
        llmConfig = new ChatEndpoints(1L, ChatTestEndpoints.antigravity("gemini-4-argon-high"), null);
        mainCallsThenAnswers("web_search", "{\"query\":\"BTC ETF\"}", "这是答案");
    }

    private ChatAgentFactory.Leaves leaves() {
        ChatModelFactory chatModelFactory = mock(ChatModelFactory.class);
        when(chatModelFactory.modelsFor(any())).thenReturn(new ChatModelFactory.Models(deep, light));
        return new ChatAgentFactory(chatModelFactory, mock(MarketToolkit.class), mock(IndicatorToolkit.class), newsToolkit,
                mock(EconCalendarToolkit.class), mock(WhaleToolkit.class), mock(DerivativesToolkit.class),
                mock(CrossAssetToolkit.class), mock(FundFlowToolkit.class),
                mock(DeepAnalysisService.class), mock(BehaviorAnalysisService.class), traderChatService,
                ChatTestEndpoints.oneTrader(1L, mine, traderChatService), mock(WorkbenchRunRegistry.class), childRuns,
                registry, ChatTestEndpoints.PROMPTS, ChatTestEndpoints.TOOLS,
                LIMIT)
                .leavesFor(llmConfig, AgentLang.ZH);
    }

    /** 整理器用默认的：这几跑的历史够不着整理线，整理那件事归 {@link ChatTurnContextTest} */
    private ChatTurnRunner runner() {
        return new ChatTurnRunner(contextStore, childRuns, ChatTestEndpoints.PROMPTS, runRegistry,
                ChatTestEndpoints.compactor());
    }

    private void turn(String message) {
        turn(message, null);
    }

    private void turn(String message, ChatIntent intent) {
        runRegistry.start(SESSION, (event, data) -> {
            if ("tool_calls".equals(event)) {
                toolCallEvents.add(data);
            }
            return true;
        }, new CompletableFuture<>());
        runner().run(leaves(), 1L, SESSION, message, intent, answer::append, search::add, new CompletableFuture<>());
    }

    private static String textOf(Prompt prompt) {
        return prompt.getInstructions().stream()
                .map(m -> m.getText() == null ? "" : m.getText())
                .collect(Collectors.joining("\n"));
    }

    private String mainInput() {
        return textOf(mainPrompts.getLast());
    }

    /** 主 agent 真正收到的最后一条消息（形态钉子看的就是它） */
    private Message mainLastInput() {
        return mainPrompts.getLast().getInstructions().getLast();
    }

    /** 落库的终态 */
    private List<Message> saved() {
        ArgumentCaptor<ChatContextStore.State> saved = ArgumentCaptor.captor();
        verify(contextStore).save(eq(SESSION), eq(1L), saved.capture());
        return saved.getValue().messages();
    }

    /** 落库终态拼成一段文本比对 */
    private String savedText() {
        return saved().stream()
                .map(m -> m.getText() == null ? "" : m.getText())
                .collect(Collectors.joining("\n"));
    }

    private List<String> toolResponses() {
        return mainPrompts.getLast().getInstructions().stream()
                .filter(m -> m instanceof ToolResponseMessage)
                .map(m -> ((ToolResponseMessage) m).getResponses().getFirst().responseData())
                .toList();
    }

    /**
     * 这条同时钉住两件容易各自坏掉的事：生产叶子的主 agent 上真挂着 {@link com.mawai.wiibagent.chat.tools.TraderQueryToolkit}、
     * 以及 <b>userId 是建叶子时烤死的</b>——工具签名里没有用户参数，查的只能是 userId=1 名下的 trader。
     */
    @Test
    void 主agent直接调trader只读工具且只读自己那份() {
        String overview = "{\"hasTrader\":true,\"status\":\"RUNNING\"}";
        when(traderChatService.overview(mine, AgentLang.ZH)).thenReturn(overview);
        mainCallsThenAnswers("trader_overview", "{}", "你的 trader 正在运行");

        turn("我的 trader 怎么样");

        verify(traderChatService).overview(mine, AgentLang.ZH);
        // 工具回执进了主 agent 的上下文，第二次调用才写得出答案
        assertThat(toolResponses()).containsExactly(overview);
        assertThat(answer.toString()).isEqualTo("你的 trader 正在运行");
    }

    /** 前端的过程条目靠它：模型每批 tool_call 连名带参推出去，主 agent 自己的不带 runId */
    @Test
    void 主agent每批工具调用连名带参推给前端() {
        when(traderChatService.decisions(mine, 3, "TRADE", AgentLang.ZH)).thenReturn("[]");
        mainCallsThenAnswers("trader_decisions", "{\"limit\":3,\"kind\":\"TRADE\"}", "最近三笔都是顺势单");

        turn("它最近做了什么");

        assertThat(toolCallEvents).singleElement().satisfies(event -> {
            assertThat(event.has("runId")).isFalse();
            assertThat(event.get("calls")).hasSize(1);
            ObjectNode call = (ObjectNode) event.get("calls").get(0);
            assertThat(call.get("name").asString(null)).isEqualTo("trader_decisions");
            assertThat(call.get("args").get("limit").intValue()).isEqualTo(3);
            assertThat(call.get("args").get("kind").asString(null)).isEqualTo("TRADE");
        });
        assertThat(answer.toString()).isEqualTo("最近三笔都是顺势单");
    }

    /** 新闻是主 agent 的工具不是预取：语言烤在叶子里，模型没法挑新闻用哪门语言 */
    @Test
    void news工具挂在主agent上且按叶子语言取快讯() {
        when(newsToolkit.newsSearch(AgentLang.ZH, null, null, null)).thenReturn("BlockBeats 快讯原文若干");
        mainCallsThenAnswers("news_search", "{}", "这是答案");

        turn("最近有什么新闻");

        verify(newsToolkit).newsSearch(AgentLang.ZH, null, null, null);
        assertThat(toolResponses()).singleElement().asString().contains("BlockBeats 快讯原文若干");
        assertThat(answer.toString()).isEqualTo("这是答案");
    }

    /** 模型层把搜索过程挂在帧 metadata 上（空文本帧），runner 逐帧取出交给 searchSink，正文不受影响 */
    @Test
    void 帧metadata上的搜索事件交给searchSink() {
        when(deep.stream(any(Prompt.class))).thenReturn(Flux.just(
                searchFrame(SearchEvent.searching("BTC news")),
                searchFrame(SearchEvent.searched("BTC news", List.of(new SearchEvent.Source("https://a.com/1", "A1")))),
                responseOf(new AssistantMessage("这是答案"))));

        turn("BTC 新闻");

        assertThat(search).extracting(SearchEvent::phase)
                .containsExactly(SearchEvent.SEARCHING, SearchEvent.SEARCHED);
        assertThat(search.get(1).sources()).extracting(SearchEvent.Source::url).containsExactly("https://a.com/1");
        assertThat(answer.toString()).isEqualTo("这是答案");
    }

    /**
     * Antigravity 来源的搜索是本地工具 web_search：调用画成"正在搜索"、回执到了画成"搜索了 N 个网站"，跟原生搜索一个样；
     * 它不当普通工具条目推，来源随回执进 searchSink（答案底部与落库都从那攒）
     */
    @Test
    void web_search的调用与回执画成搜索事件() {
        mainWebSearchesThenAnswers();
        when(deep.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(new AssistantMessage("据报道"),
                ChatGenerationMetadata.builder().finishReason("STOP").metadata(SearchEvent.KEY, List.of(SearchEvent.searched(
                        "BTC ETF flows", List.of(new SearchEvent.Source("https://a.com/1", "a.com"))))).build()))));

        turn("BTC ETF 最近怎么样");

        assertThat(search).extracting(SearchEvent::phase).containsExactly(SearchEvent.SEARCHING, SearchEvent.SEARCHED);
        assertThat(search).extracting(SearchEvent::query).containsOnly("BTC ETF");
        assertThat(search.get(1).sources()).extracting(SearchEvent.Source::url).containsExactly("https://a.com/1");
        assertThat(toolCallEvents).isEmpty();
        assertThat(answer.toString()).isEqualTo("这是答案");
    }

    /** web_search 没搜成（这里是上游没执行搜索，工具回 available=false）：那条画成搜索失败，不带来源 */
    @Test
    void web_search没搜成画成搜索失败() {
        mainWebSearchesThenAnswers();
        when(deep.call(any(Prompt.class))).thenReturn(responseOf(new AssistantMessage("凭记忆答的")));

        turn("BTC ETF 最近怎么样");

        assertThat(search).extracting(SearchEvent::phase).containsExactly(SearchEvent.SEARCHING, SearchEvent.FAILED);
        assertThat(search.get(1).query()).isEqualTo("BTC ETF");
        assertThat(search.get(1).sources()).isEmpty();
    }

    /** 按钮直发的一轮：收尾指令里钉死"本轮必须调这个工具"，输出语言照样是最后一句 */
    @Test
    void 按钮意图轮垫动作指令() {
        mainAnswers("这是答案");

        turn("分析我的行为", ChatIntent.BEHAVIOR);

        Message last = mainLastInput();
        assertThat(last).isInstanceOf(UserMessage.class);
        assertThat(last.getText()).isEqualTo(
                ChatTestEndpoints.PROMPTS.get(AgentLang.ZH, ChatIntent.BEHAVIOR.promptKey()) + "\n"
                        + ChatTestEndpoints.PROMPTS.get(AgentLang.ZH, "chat.outputLanguage"));
    }

    /**
     * 续聊上下文来自 {@link ChatContextStore}：上一轮的对话要喂进这一轮的主 agent，这一轮的产出要落回去。
     * 两头任何一头断了，用户看到的都是"AI 失忆"。
     */
    @Test
    void 上一轮历史进得来本轮产出落得回去() {
        when(contextStore.load(SESSION)).thenReturn(new ChatContextStore.State(List.of(
                new UserMessage("上轮问题"), new AssistantMessage("上轮回答")), null, null));
        mainAnswers("这是本轮答案");

        turn("这一轮问题");

        // 进：上轮内容原样在主 agent 的输入里
        assertThat(mainInput()).contains("上轮问题").contains("上轮回答");
        // 出：终态整体覆盖回存储，含本轮提问与答案
        assertThat(savedText())
                .contains("上轮问题").contains("这一轮问题").contains("这是本轮答案");
    }

    /**
     * 循环里排进上下文的子运行报告，中断收尾落库的是 working：报告得跟着进去。
     * 不然它既不在 working 也不再在收件箱，落库就没了，pending 还是假，再也不会被唤醒
     */
    @Test
    void 中断时循环里排进的报告也落库() {
        when(newsToolkit.newsSearch(AgentLang.ZH, null, null, null)).thenReturn("快讯");
        CompletableFuture<Void> cancel = new CompletableFuture<>();
        AtomicInteger calls = new AtomicInteger();
        when(deep.stream(any(Prompt.class))).thenAnswer(inv -> {
            mainPrompts.add(inv.getArgument(0));
            if (calls.getAndIncrement() == 0) {
                // 第一次调用期间子运行跑完：报告进收件箱，第二次调用前被排进上下文
                ChildRunRegistry.Spawn spawn = childRuns.spawn(new ChildRunRegistry.Spec(SESSION, 1L,
                        ChildRun.Kind.DELEGATE, "调研", "任务书", AgentLang.ZH), run -> "报告正文");
                while (spawn.run().status() == ChildRun.Status.RUNNING) {
                    Thread.sleep(10);
                }
                return Flux.just(responseOf(toolCall("news_search", "{}")));
            }
            cancel.complete(null);   // 报告刚排进去，用户点了停止
            return Flux.just(responseOf(new AssistantMessage("不该出现的答案")));
        });

        runner().run(leaves(), 1L, SESSION, "看看", null, answer::append, search::add, cancel);

        assertThat(mainInput()).contains("报告正文");
        assertThat(savedText()).contains("报告正文").doesNotContain("不该出现的答案");
    }

    /** 作答摔了也要把提问留住：不落库的话下一轮不知道这句问过 */
    @Test
    void 作答失败时用户消息仍然落库() {
        when(deep.stream(any(Prompt.class))).thenThrow(new RuntimeException("上游挂了"));

        assertThatThrownBy(() -> turn("看看行情")).isInstanceOf(RuntimeException.class);

        assertThat(savedText()).contains("看看行情");
    }

    /** 没按钮意图时最后一条就是输出语言硬收尾，一个字不多 */
    @Test
    void 普通轮只垫输出语言() {
        mainAnswers("这是答案");

        turn("你好呀");

        assertThat(mainLastInput()).isInstanceOf(UserMessage.class);
        assertThat(mainLastInput().getText())
                .isEqualTo(ChatTestEndpoints.PROMPTS.get(AgentLang.ZH, "chat.outputLanguage"));
    }

    /**
     * 输出语言硬收尾恒在整轮输入的最后一条，两门语言各钉一遍。
     * 用户打的字不翻译，聊天输入随时可能是另一门语言，而它近因权重最高。
     */
    @Test
    void 输出语言硬收尾恒在整轮输入末尾() {
        ChatTurnRunner runner = runner();
        for (AgentLang lang : AgentLang.values()) {
            String tail = ChatTestEndpoints.PROMPTS.get(lang, "chat.outputLanguage");
            assertThat(runner.turnTail(lang, null)).as("%s 普通轮", lang.code()).isEqualTo(tail);
            // 按钮意图那句垫在前面，语言指令照样是最后一句
            assertThat(runner.turnTail(lang, ChatIntent.BEHAVIOR))
                    .as("%s 按钮意图轮", lang.code()).endsWith(tail)
                    .contains(ChatTestEndpoints.PROMPTS.get(lang, ChatIntent.BEHAVIOR.promptKey()));
            // 另一门语言的那条一个字都不许混进来
            for (AgentLang other : AgentLang.values()) {
                if (other != lang) {
                    assertThat(runner.turnTail(lang, ChatIntent.BEHAVIOR))
                            .doesNotContain(ChatTestEndpoints.PROMPTS.get(other, "chat.outputLanguage"));
                }
            }
        }
    }

    /**
     * 内容相同的消息不许被静默丢弃：同一句话问第二遍，第二条也要进上下文，模型才看得见本轮问题。
     * 钉子看<b>落库终态里那句话出现两次</b>。
     */
    @Test
    void 内容相同的消息不再被静默丢弃() {
        when(contextStore.load(SESSION)).thenReturn(
                new ChatContextStore.State(List.of(new UserMessage("同一句话")), null, null));
        mainAnswers("这是答案");

        turn("同一句话");

        assertThat(saved()).filteredOn(m -> "同一句话".equals(m.getText())).hasSize(2);
    }

    /** 一轮跑完必须落库，否则下一轮从零起跑（用户表现为 AI 失忆） */
    @Test
    void 没有工具参与时也要落库() {
        mainAnswers("这是答案");

        turn("随便问问");

        verify(contextStore).save(eq(SESSION), anyLong(), any());
        assertThat(answer.toString()).isEqualTo("这是答案");
    }
}
