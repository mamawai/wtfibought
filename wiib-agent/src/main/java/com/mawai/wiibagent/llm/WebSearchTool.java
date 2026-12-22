package com.mawai.wiibagent.llm;

import com.mawai.wiibagent.i18n.Text;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 联网搜索包成的本地工具 web_search，trader 用（见 WakeSession）；chat 侧走服务端搜索，不挂它。
 * 模型调它时，用同一个模型单独发一次只带服务端搜索、不带函数工具的请求，把据搜索结果写的答复和来源交回给模型。
 * 那次请求走阻塞路径，来源从 generation metadata 上取（见 {@link SseChatModel} 的帧合并）。
 * <p>
 * 挂了它就是"调用方授权"那一半；那次请求里的服务端搜索还要过端点那道闸（{@link SseChatModel#WEB_SEARCH_KEY}）。
 */
public class WebSearchTool {

    public static final String NAME = "web_search";

    private final LlmClient searcher;

    /**
     * @param model       挂这个工具的 agent 自己的模型：带账本的话，搜索这次也记在它账上
     * @param instruction 这次搜索请求的系统提示
     */
    public WebSearchTool(ChatModel model, String instruction) {
        this.searcher = LlmClient.builder().model(model).systemPrompt(instruction).webSearch(true).build();
    }

    @Tool(name = NAME)
    @Text(zh = """
            联网搜索：单独发一次请求给搜索模型，按 query 搜网页，返回根据搜索结果写成的答复（answer）和它用到的来源（sources：标题与链接）。
            没有收到搜索事件时返回 available=false；这不证明没有相关事件。有来源也不代表回答中的每项说法已核实。""",
          en = """
            Search the web for the query in a separate request to the search model. Returns an answer written from the search results (answer) and the
            sources it drew on (sources: title and url). Returns available=false when no search event was received;
            this does not prove there was no relevant event. Sources do not verify every claim in the answer.""")
    public String webSearch(@ToolParam(description = "What to search for: a search query or a question") String query) {
        ChatResponse response = searcher.execute(List.of(new UserMessage(query)));
        List<SearchEvent> events = response.getResult().getMetadata().getOrDefault(SearchEvent.KEY, List.of());
        ObjectNode out = MAPPER.createObjectNode();
        // 收到了上游的搜索事件才算搜过，不代表答案已核实
        if (events.isEmpty()) {
            out.put("available", false).put("reason", "no web results");
            return MAPPER.writeValueAsString(out);
        }
        // 来源按 url 去重
        Map<String, SearchEvent.Source> sources = new LinkedHashMap<>();
        for (SearchEvent event : events) {
            for (SearchEvent.Source source : event.sources()) {
                sources.putIfAbsent(source.url(), source);
            }
        }
        out.put("answer", response.getResult().getOutput().getText());
        out.set("sources", SearchEvent.Source.toJson(List.copyOf(sources.values())));
        return MAPPER.writeValueAsString(out);
    }
}
