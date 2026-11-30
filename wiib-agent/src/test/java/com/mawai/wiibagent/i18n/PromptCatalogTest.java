package com.mawai.wiibagent.i18n;

import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.trader.trade.TradeGuard;
import com.mawai.wiibcommon.enums.AgentLang;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 生产提示词词表的装配验收。引擎行为（装配规则、缺 key、占位符、撞 key）归
 * wiib-common 的 {@code LangBundleTest}，这里只验 prompts/ 那份真词表装得起来、真有双语。
 */
class PromptCatalogTest {

    /** 生产那份 prompts/ 得装得起来，behavior 现役 key 两门语言都真有自己的文案 */
    @Test
    void 生产词表两门语言都装得起来() {
        PromptCatalog production = new PromptCatalog();

        for (AgentLang lang : AgentLang.values()) {
            assertThat(production.get(lang, "behavior.system", Map.of("schema", "<SCHEMA>")))
                    .contains("<SCHEMA>");
            assertThat(production.get(lang, "behavior.intro", Map.of("userId", 7L))).contains("7");
        }
        // 英文缺 key 会静默回落中文，看 get 有没有返回是查不出漏翻译的：两边一字不差才是没翻
        for (String key : List.of("behavior.system", "behavior.intro",
                "behavior.section.user-profile", "behavior.section.futures-stats")) {
            assertThat(production.find(AgentLang.EN, key))
                    .as("英文词表缺 %s，回落成中文了", key)
                    .isNotEqualTo(production.find(AgentLang.ZH, key));
        }
    }

    /** 行情数据工具的说明只给数字：阈值判读、止损单位、用途建议都不许写回去 */
    @Test
    void 行情工具说明不带判读() {
        PromptCatalog production = new PromptCatalog();
        Map<AgentLang, List<String>> readings = Map.of(
                AgentLang.ZH, List.of("超买", "超卖", "挤压", "趋势中", "adx>25", "震荡", "止损距离", "carry", "拥挤", "用于",
                        "动量", "量能确认", "才调它"),
                AgentLang.EN, List.of("overbought", "oversold", "squeeze", "trending", "ranging", "stop", "carry", "crowded", "Useful",
                        "momentum", "volume confirmation", "Call it when"));
        readings.forEach((lang, words) -> {
            for (String tool : List.of("klines", "indicators", "market_snapshot", "funding_history", "option_iv", "orderbook_depth")) {
                assertThat(production.get(lang, "tool." + tool)).as("%s tool.%s", lang.code(), tool).doesNotContain(words);
            }
        });
    }

    /** 统一复盘的四种结局、开仓时写的三种行情判断加老计划没写的，两门语言都有自己的叫法 */
    @Test
    void 结局和行情判断两门语言都有叫法() {
        PromptCatalog production = new PromptCatalog();
        List<String> keys = new ArrayList<>();
        for (CaseFileBuilder.Ending ending : CaseFileBuilder.Ending.values()) {
            keys.add("reviewer.label.ending." + ending.name().toLowerCase(Locale.ROOT));
        }
        List<String> states = new ArrayList<>(TradeGuard.MARKET_STATES);
        states.add(null);
        for (String state : states) {
            keys.add("trader.label.marketState." + CaseFileRenderer.marketKey(state));
        }
        for (String key : keys) {
            assertThat(production.find(AgentLang.ZH, key)).as(key).isNotBlank();
            assertThat(production.find(AgentLang.EN, key)).as("英文词表缺 %s，回落成中文了", key)
                    .isNotEqualTo(production.find(AgentLang.ZH, key));
        }
    }
}
