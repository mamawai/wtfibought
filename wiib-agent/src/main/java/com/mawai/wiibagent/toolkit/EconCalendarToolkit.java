package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibquant.mapper.EconCalendarMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 财经日历工具（chat 主 agent 和 trader 唤醒都挂）：库里的 TradingView High 级事件，只看美国的。
 * 不传指标给前 3 天已公布 + 后 7 天即将公布；传指标给标题含它的最近 12 条。
 * 时刻按新加坡时间成文，与 trader 开场白的日历块同口径（那一块也只认美国）。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EconCalendarToolkit {

    /** 对话工具和 trader 的日历都只认这个国家 */
    public static final String COUNTRY = "US";
    static final long PAST_MS = 3 * 86_400_000L;
    static final long AHEAD_MS = 7 * 86_400_000L;
    static final int SERIES_LIMIT = 12;

    private final EconCalendarMapper mapper;

    @Tool(name = "econ_calendar")
    @Text(zh = """
            美国财经日历：库里 TradingView High 级的美国宏观事件，只有美国，没有别的国家。
            不传 indicator：过去 3 天已公布（带实际值）和未来 7 天即将公布的事件。
            传 indicator（按事件标题关键字匹配，不分大小写）：标题含它的最近 12 条事件，新在前，含下一次已排期的。
            关键字宽会混进几条序列（"Inflation Rate" 同时命中 YoY / MoM / Core），只要一条序列就传完整标题，如 "Inflation Rate YoY"。
            标题是 TradingView 的英文叫法：CPI 叫 "Inflation Rate YoY/MoM"（核心加 Core），非农 "Non Farm Payrolls"，
            PCE "Core PCE Price Index MoM"，美联储决议 "Fed Interest Rate Decision"，纪要 "FOMC Minutes"，失业率 "Unemployment Rate"。
            字段：time（新加坡时间 UTC+8）、title、actual、forecast、previous。
            有 forecast/previous 的是数值型事件：时间已过而没有 actual 就是还没公布；两个都没有的是讲话、会议类。""",
          en = """
            US macro economic calendar: TradingView high-impact US events only, no other countries.
            Without indicator: events published in the last 3 days (with actual values) and scheduled in the
            next 7 days. With indicator (keyword matched against event titles, case-insensitive): the latest
            12 events whose title contains it, newest first, including the next scheduled one. A broad keyword
            mixes several series ("Inflation Rate" hits YoY / MoM / Core); for one series pass the full title,
            e.g. "Inflation Rate YoY".
            Titles follow TradingView naming: CPI is "Inflation Rate YoY/MoM" (core: "Core Inflation Rate"),
            NFP "Non Farm Payrolls", PCE "Core PCE Price Index MoM", Fed decision "Fed Interest Rate Decision",
            minutes "FOMC Minutes", unemployment "Unemployment Rate".
            Fields: time (UTC+8), title, actual, forecast, previous. An event with forecast/previous is
            numeric: past time and no actual means not published yet; neither forecast nor previous means
            a speech or meeting.""")
    public String econCalendar(
            @ToolParam(required = false, description = """
                    Keyword matched against event titles, e.g. "Inflation Rate YoY", "Non Farm Payrolls",
                    "Fed Interest Rate Decision"; omit for the 3-days-back / 7-days-ahead window""")
            String indicator) {
        return econCalendar(indicator, System.currentTimeMillis());
    }

    String econCalendar(String indicator, long nowMs) {
        String keyword = indicator == null || indicator.isBlank() ? null : indicator.strip();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("country", COUNTRY);
        out.put("timezone", "UTC+8");
        out.put("now", SGT.format(nowMs));
        if (keyword == null) {
            List<EconCalendarMapper.Row> rows = mapper.selectWindow(nowMs - PAST_MS, nowMs + AHEAD_MS).stream()
                    .filter(r -> COUNTRY.equals(r.getCountry())).toList();
            out.set("published", rows(rows.stream().filter(r -> r.getEventTime() <= nowMs).toList()));
            out.set("upcoming", rows(rows.stream().filter(r -> r.getEventTime() > nowMs).toList()));
            log.info("[EconCalendarTool] econ_calendar 窗口 {} 条", rows.size());
        } else {
            List<EconCalendarMapper.Row> rows = mapper.selectRecentByTitle(COUNTRY, keyword, SERIES_LIMIT);
            out.put("indicator", keyword);
            out.set("releases", rows(rows));
            log.info("[EconCalendarTool] econ_calendar 指标 {} {} 条", keyword, rows.size());
        }
        return MAPPER.writeValueAsString(out);
    }

    /** 没有的字段不出现 */
    private static ArrayNode rows(List<EconCalendarMapper.Row> rows) {
        ArrayNode arr = MAPPER.createArrayNode();
        for (EconCalendarMapper.Row r : rows) {
            ObjectNode o = arr.addObject();
            o.put("time", SGT.format(r.getEventTime()));
            o.put("title", r.getTitle());
            putIfPresent(o, "actual", r.getActual());
            putIfPresent(o, "forecast", r.getForecast());
            putIfPresent(o, "previous", r.getPrevious());
        }
        return arr;
    }

    private static void putIfPresent(ObjectNode o, String key, String value) {
        if (value != null) {
            o.put(key, value);
        }
    }
}
