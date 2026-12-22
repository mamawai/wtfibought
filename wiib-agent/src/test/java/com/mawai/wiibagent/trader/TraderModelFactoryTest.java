package com.mawai.wiibagent.trader;

import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.UserLlmEndpoint;
import com.mawai.wiibagent.llm.ApiKeyCrypto;
import com.mawai.wiibagent.llm.ByokModelBuilder;
import com.mawai.wiibagent.llm.LlmEndpointService;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** BYOK 建模：构造期不许抛（纯本地构造，不发网络请求）；端点怎么选；端点换了要换模型，没端点要响亮失败。 */
class TraderModelFactoryTest {

    private final ApiKeyCrypto crypto = new ApiKeyCrypto(Base64.getEncoder().encodeToString(new byte[32]));
    private final LlmEndpointService endpointService = mock(LlmEndpointService.class);

    private TraderModelFactory factory() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ObservationRegistry> op = mock(ObjectProvider.class);
        when(op.getIfUnique(any())).thenReturn(ObservationRegistry.NOOP);
        return new TraderModelFactory(endpointService, new ByokModelBuilder(crypto, mock(ToolCallingManager.class), op));
    }

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(1L);
        t.setUserId(9L);
        return t;
    }

    private UserLlmEndpoint endpoint(long id, String protocol, String model) {
        UserLlmEndpoint e = new UserLlmEndpoint();
        e.setId(id);
        e.setUserId(9L);
        e.setApiProtocol(protocol);
        e.setBaseUrl("https://api.deepseek.com");
        e.setModel(model);
        e.setApiKeyEnc(crypto.encrypt("sk-fake-key"));
        return e;
    }

    /**
     * openai 协议建模：OpenAiChatModel.builder() 只给 sync client 时会拿 options 自建 async client，
     * 而 options 里没有 key → SDK 抛 "At least one credential source must be specified"。
     */
    @Test
    void openAiProtocolModelBuildsWithoutCredentialError() {
        when(endpointService.defaultOf(9L)).thenReturn(endpoint(1, "openai", "deepseek-chat"));

        ChatModel model = factory().modelFor(trader());

        assertThat(model).isNotNull();
    }

    @Test
    void responsesProtocolModelBuilds() {
        when(endpointService.defaultOf(9L)).thenReturn(endpoint(1, "responses", "grok-4"));

        assertThat(factory().modelFor(trader())).isNotNull();
    }

    /** trader 用哪条端点：选了的那条拿得到就用它；没选、或拿不到（被删了、不归这个用户）用默认端点 */
    @Test
    void endpointForUsesChosenElseDefault() {
        UserLlmEndpoint chosen = endpoint(5, "openai", "deepseek-reasoner");
        UserLlmEndpoint dft = endpoint(1, "openai", "deepseek-chat");
        when(endpointService.get(9L, 5L)).thenReturn(chosen);
        when(endpointService.defaultOf(9L)).thenReturn(dft);
        AiTrader explicit = trader();
        explicit.setLlmEndpointId(5L);
        AiTrader gone = trader();
        gone.setLlmEndpointId(6L);

        assertThat(factory().endpointFor(explicit)).isSameAs(chosen);
        assertThat(factory().endpointFor(trader())).isSameAs(dft);
        assertThat(factory().endpointFor(gone)).isSameAs(dft);
    }

    /** 同一端点复用缓存；换到另一条端点（指纹变）下次唤醒拿到新模型 */
    @Test
    void endpointChangeRebuildsModel() {
        TraderModelFactory f = factory();
        UserLlmEndpoint a = endpoint(1, "openai", "deepseek-chat");
        when(endpointService.defaultOf(9L)).thenReturn(a);
        ChatModel first = f.modelFor(trader());
        assertThat(f.modelFor(trader())).isSameAs(first);

        when(endpointService.defaultOf(9L)).thenReturn(endpoint(2, "openai", "deepseek-reasoner"));

        assertThat(f.modelFor(trader())).isNotSameAs(first);
    }

    /** 同一条端点只换了 key 也要重建：key 是建模要素 */
    @Test
    void keyChangeRebuildsModel() {
        TraderModelFactory f = factory();
        UserLlmEndpoint a = endpoint(1, "openai", "deepseek-chat");
        when(endpointService.defaultOf(9L)).thenReturn(a);
        ChatModel first = f.modelFor(trader());

        UserLlmEndpoint rekeyed = endpoint(1, "openai", "deepseek-chat");
        rekeyed.setApiKeyEnc(crypto.encrypt("sk-another-key"));
        when(endpointService.defaultOf(9L)).thenReturn(rekeyed);

        assertThat(f.modelFor(trader())).isNotSameAs(first);
    }

    /** 一轮的模型和联网开关按同一次查到的端点定，端点只查一次 */
    @Test
    void roundModelLooksUpEndpointOnce() {
        when(endpointService.defaultOf(9L)).thenReturn(endpoint(1, "responses", "grok-4"));

        factory().roundModel(trader());

        verify(endpointService, times(1)).defaultOf(9L);
    }

    /** 联网搜索两道闸：委托人开了开关、端点也开了才算开 */
    @Test
    void webSearchNeedsTraderSwitchAndEndpoint() {
        UserLlmEndpoint endpoint = endpoint(1, "responses", "grok-4");
        endpoint.setWebSearch(true);
        when(endpointService.defaultOf(9L)).thenReturn(endpoint);
        AiTrader switchedOn = trader();
        switchedOn.setWebSearchEnabled(true);

        assertThat(factory().roundModel(switchedOn).webSearch()).isTrue();
        assertThat(factory().roundModel(trader()).webSearch()).isFalse();

        endpoint.setWebSearch(false);
        assertThat(factory().roundModel(switchedOn).webSearch()).isFalse();
    }

    /** 用 agy 跑的：给人看的模型名是 agy 的那个；联网只看委托人的开关，有没有端点、端点开没开都不管 */
    @Test
    void agyTraderShowsAgyModelAndSearchesOnOwnSwitchAlone() {
        AiTrader onAgy = trader();
        onAgy.setAgyModel("gemini-4-neon-high");
        onAgy.setWebSearchEnabled(true);
        UserLlmEndpoint endpoint = endpoint(1, "openai", "deepseek-chat");

        assertThat(TraderModelFactory.modelName(onAgy, endpoint)).isEqualTo("gemini-4-neon-high");
        assertThat(TraderModelFactory.webSearchEnabled(onAgy, null)).isTrue();
        // 走端点的照旧：端点的模型名，端点删光了是 null
        assertThat(TraderModelFactory.modelName(trader(), endpoint)).isEqualTo("deepseek-chat");
        assertThat(TraderModelFactory.modelName(trader(), null)).isNull();
    }

    /** 用户把端点删光：抛异常让 runner 的失败处理接管，不能悄悄返回 null 让下游 NPE */
    @Test
    void noEndpointThrows() {
        when(endpointService.defaultOf(9L)).thenReturn(null);

        assertThatThrownBy(() -> factory().modelFor(trader()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("模型端点");
    }
}
