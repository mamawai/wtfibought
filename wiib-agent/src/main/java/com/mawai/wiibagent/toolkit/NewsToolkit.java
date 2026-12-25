package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibquant.market.service.NewsCache;
import com.mawai.wiibquant.market.service.NewsFlashLocalizer;
import com.mawai.wiibquant.market.service.NewsFlashLocalizer.LocalizedFlash;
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
 * 新闻工具（对话 news_agent 预取 + trader 唤醒挂工具）：不带参数返回缓存里的重要快讯列表，
 * 带关键字或时间窗查本地存档（news_event）。快讯短、信息密——直接给全量正文，不再有单篇精读。
 * <p>
 * 源是 BlockBeats 中文快讯：按语言取一份（英文取采集轨补译的译文，缺译文回落中文原文），
 * 与首页快讯卡取的是同一份，不会出现"用户看到译文、trader 读到原文"。
 * 取哪门跟这一趟的语言走，<b>不做成工具参数</b>——做成参数就等于让模型自己挑新闻用哪门语言，
 * 同 {@code TraderQueryToolkit} 烤 userId 的道理。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class NewsToolkit {

    /** 查存档时默认往回看多久、最多往回看多久（小时） */
    static final int DEFAULT_HOURS = 24;
    static final int MAX_HOURS = 168;
    /** 查存档一次最多给几条 */
    static final int ARCHIVE_LIMIT = 30;
    /** 只要标题时一次最多给几条 */
    static final int TITLES_LIMIT = 100;

    private final NewsCache newsCache;
    private final NewsFlashLocalizer localizer;

    /**
     * keyword、hours 都不传：缓存里最新的那批快讯。传了关键字或小时数：查本地存档，
     * 往回看 hours 小时（没传按 24，最多 168）里标题或正文含关键字的，最多 30 条。
     * titlesOnly 为真：只给标题和时刻，最多 100 条
     */
    @Tool(name = "news_search")
    @Text(zh = """
            重要快讯（标题+正文+时间，时间都是新加坡时间）。快讯已是完整内容，没有单篇精读这回事。
            不带 keyword 和 hours：最新的一批。带 keyword（标题或正文含它，中英文都搜）或 hours（往回看多少小时，1~168，超出的按边界取，只给 keyword 时按 24）：
            查本地存档，新的在前，最多 30 条。titlesOnly=true 只给标题和时间、不带正文，查存档时最多 100 条。
            回包里 matched 是这段时间符合的一共几条，returned 是这次给了几条，flashes 是给的那几条；
            matched 比 returned 大，就是更早的没列出来。查存档时另带 archiveLatest：存档里最新一条快讯的时间（不受 keyword、hours 限制），
            这个时间之后存档里一条都没有。""",
          en = """
            Important news flashes (title + full body + time; times are UTC+8). A flash is already the complete
            text — there is no such thing as deep-reading a single one. A flash not translated yet comes in Chinese.
            Without keyword and hours: the latest batch. With keyword (matched in title or body, Chinese and
            English both searched) or hours (how far back to look, 1-168, clamped to that range; 24 when only a
            keyword is given): search the local archive, newest first, at most 30 flashes. titlesOnly=true gives
            titles and times only, without bodies, and an archive search then returns up to 100.
            In the reply, matched is how many flashes in the window fit, returned is how many this call gives
            and flashes holds them; matched larger than returned means the earlier ones were left out. An archive search
            also returns archiveLatest, the time of the newest flash in the archive (whatever the keyword and hours): the
            archive holds nothing after that time.""")
    public String newsSearch(
            @ToolParam(required = false, description = "Keyword to match in title or body, Chinese or English, case-insensitive (e.g. ETH)")
            String keyword,
            @ToolParam(required = false, description = "Look back this many hours in the archive (1-168; 24 when only a keyword is given)")
            Integer hours,
            @ToolParam(required = false, description = "true = titles and times only, without bodies; an archive search then returns up to 100 flashes instead of 30")
            Boolean titlesOnly) {
        AgentLang lang = LangScope.current();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        boolean titles = Boolean.TRUE.equals(titlesOnly);
        if (!hasKeyword && hours == null) {
            List<LocalizedFlash> flashes = localizer.localize(newsCache.getFlashes(), lang);
            log.info("[NewsTool] news_search 被调用（{}），最新一批快讯 {} 条", lang.code(), flashes.size());
            if (flashes.isEmpty()) {
                ObjectNode out = MAPPER.createObjectNode();
                out.put("available", false);
                out.put("reason", "news feed unavailable");
                return MAPPER.writeValueAsString(out);
            }
            return reply(flashes.size(), flashes, titles, null);
        }
        long now = System.currentTimeMillis();
        Found found = archived(hasKeyword ? keyword.strip() : null,
                now - Math.clamp(hours == null ? DEFAULT_HOURS : hours, 1, MAX_HOURS) * 3_600_000L, now + 1,
                titles ? TITLES_LIMIT : ARCHIVE_LIMIT, lang);
        log.info("[NewsTool] news_search 被调用（{}，keyword={} hours={} titlesOnly={}），共 {} 条，给了 {} 条",
                lang.code(), keyword, hours, titles, found.matched(), found.flashes().size());
        return reply(found.matched(), found.flashes(), titles, localizer.latestTime());
    }

    /** 存档里查到的：这段时间一共几条，和这次取出来的那几条（新的在前） */
    private record Found(int matched, List<LocalizedFlash> flashes) {
    }

    private Found archived(String keyword, long fromMs, long toMs, int limit, AgentLang lang) {
        List<LocalizedFlash> flashes = localizer.search(keyword, fromMs, toMs, limit, lang);
        // 没取满就是全部了，不用再数一遍
        return new Found(flashes.size() < limit ? flashes.size() : localizer.count(keyword, fromMs, toMs), flashes);
    }

    /**
     * 回包：matched 这段时间一共几条，returned 这次给了几条，flashes 是给的那几条；titlesOnly 时不带正文
     *
     * @param archiveLatest 存档里最新一条的时刻，查存档才给；没给、存档是空的都不带这一项
     */
    private static String reply(int matched, List<LocalizedFlash> flashes, boolean titlesOnly, String archiveLatest) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("matched", matched);
        out.put("returned", flashes.size());
        if (archiveLatest != null) {
            out.put("archiveLatest", archiveLatest);
        }
        ArrayNode arr = out.putArray("flashes");
        for (LocalizedFlash f : flashes) {
            ObjectNode o = arr.addObject().put("title", f.title());
            if (!titlesOnly) {
                o.put("content", f.plain());
            }
            o.put("time", f.createTime());
        }
        return MAPPER.writeValueAsString(out);
    }
}
