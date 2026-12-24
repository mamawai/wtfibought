package com.mawai.wiibagent.trader.prompt;

import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibquant.mapper.EconCalendarMapper;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.mawai.wiibagent.i18n.Langs.en;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 财经日历注入块：刚公布（上一边界以来，置顶）→ 过去 3 天已公布 → 未来 48 小时即将公布；
 * 无内容返回 null 整块缺席，与 PlayStatsAssembler 同语义。
 */
@InLang(AgentLang.ZH)
class EconCalendarAssemblerTest {

    /** 2025-09-04 15:33:20 UTC = 新加坡 23:33:20 */
    private static final long NOW = 1_757_000_000_000L;
    private static final long HOUR = 3_600_000L;
    /** 1h 档：上一边界一小时前 */
    private static final long SINCE = NOW - HOUR;

    private final EconCalendarMapper mapper = mock(EconCalendarMapper.class);
    private final EconCalendarAssembler assembler = new EconCalendarAssembler(mapper);

    private static EconCalendarMapper.Row row(long time, String country, String currency, String title,
                                              String actual, String forecast, String previous) {
        EconCalendarMapper.Row r = new EconCalendarMapper.Row();
        r.setEventTime(time);
        r.setCountry(country);
        r.setCurrency(currency);
        r.setTitle(title);
        r.setActual(actual);
        r.setForecast(forecast);
        r.setPrevious(previous);
        return r;
    }

    @Test
    void 三段_刚公布置顶_只留美国的事件() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of(
                row(NOW - 5 * HOUR, "US", "USD", "GDP q/q", "0.4%", "0%", "0.3%"),
                row(NOW - 4 * HOUR, "CN", "CNY", "CPI y/y", "0.2%", "0.1%", "0%"),
                row(NOW - 30 * 60_000L, "US", "USD", "CPI m/m", "0.4%", "0.3%", "0.2%"),
                row(NOW + 10 * 60_000L, "US", "USD", "Michigan Consumer Sentiment Prel", null, "51", "55.2")));

        String block = assembler.assemble(NOW, SINCE);

        assertThat(block).contains(" CPI m/m 实际:0.4% 预测:0.3% 前值:0.2%").doesNotContain("CPI y/y").doesNotContain("USD");
        // 三段顺序：刚公布 → 已公布 → 即将公布
        assertThat(block.indexOf("刚公布")).isLessThan(block.indexOf("已公布"));
        assertThat(block.indexOf("已公布")).isLessThan(block.indexOf("即将公布（未来 48 小时）"));
        assertThat(block.indexOf("CPI m/m")).isLessThan(block.indexOf("GDP q/q"));
        // 还没到点的不写暂缺
        assertThat(block).contains("Michigan Consumer Sentiment Prel 预测:51");
        // 窗口钉死：过去 72h 到未来 48h
        verify(mapper).selectWindow(NOW - 72 * HOUR, NOW + 48 * HOUR);
    }

    /** 到了点的两段（刚公布、过去 3 天已公布）都写 */
    @Test
    void 已到点的数字型事件缺实际值写暂缺_讲话类不写() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of(
                row(NOW - 5 * HOUR, "US", "USD", "Retail Sales m/m", null, "0.2%", "0.1%"),
                row(NOW - 10 * 60_000L, "US", "USD", "PPI m/m", null, "0.3%", "0.2%"),
                row(NOW - 10 * 60_000L, "US", "USD", "Fed Press Conference", null, null, null)));

        String block = assembler.assemble(NOW, SINCE);

        assertThat(block).contains("PPI m/m 实际:暂缺 预测:0.3%").contains("Retail Sales m/m 实际:暂缺 预测:0.2%");
        assertThat(block).contains("Fed Press Conference\n");
    }

    @Test
    void 恰在上一边界的那条归刚公布() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of(
                row(SINCE, "US", "USD", "Non Farm Payrolls", "206K", "205K", "207K")));

        String block = assembler.assemble(NOW, SINCE);

        assertThat(block).contains("刚公布").doesNotContain("已公布（");
    }

    @Test
    void 窗口内无事件_返回null整块缺席() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of());
        assertThat(assembler.assemble(NOW, SINCE)).isNull();
    }

    @Test
    void 查询失败_返回null不拖垮唤醒() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenThrow(new RuntimeException("db down"));
        assertThat(assembler.assemble(NOW, SINCE)).isNull();
    }

    @Test
    void 英文版全文无中文() {
        when(mapper.selectWindow(anyLong(), anyLong())).thenReturn(List.of(
                row(NOW - 30 * 60_000L, "US", "USD", "CPI m/m", "0.4%", "0.3%", "0.2%"),
                row(NOW - 5 * HOUR, "GB", "GBP", "GDP m/m", null, "0%", "0.3%"),
                row(NOW + 10 * 60_000L, "US", "USD", "Fed Press Conference", null, null, null)));

        PromptI18nAssertions.assertNoCjk("英文财经日历块", en(() -> assembler.assemble(NOW, SINCE)));
    }
}
