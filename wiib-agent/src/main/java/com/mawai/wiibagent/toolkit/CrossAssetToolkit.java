package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibquant.market.service.CrossAssetService;
import com.mawai.wiibquant.market.service.CrossAssetService.Quote;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.stereotype.Component;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 跨资产快照工具（chat 主 agent 和 trader 唤醒都挂）：美股、美元、美债、VIX、黄金、原油的现价和涨跌，取 CrossAssetService 缓存的那份。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CrossAssetToolkit {

    private final CrossAssetService crossAssets;

    @Tool(name = "cross_asset_snapshot")
    @Text(zh = """
            宏观跨资产快照（Yahoo Finance）：标普 500 与纳斯达克综合指数（现货指数，只在美股交易时段动）、
            标普 500 与纳斯达克 100 期货（接近 24 小时交易）、日经 225、韩国综指 KOSPI、恒生指数（现货指数，只在各自的交易时段动）、
            美元指数、美国十年期国债收益率（单位 %）、VIX、黄金期货（美元/盎司）、WTI 原油期货（美元/桶）。
            每个品种给 price 现价、time 报价时刻（新加坡时间）、changePct1h / changePct4h 相对报价时刻前 1 小时 / 4 小时那一刻的涨跌幅（%，
            按 5m 线；那一刻休市或没有数据就没有这一项）、changePct1d 相对昨收的涨跌幅（%）、changePct5d 相对 5 个交易日前收盘的涨跌幅（%）。
            十年美债那行的涨跌是收益率数值本身的百分比变化，不是基点。
            拿 time 和 now 比：休市时现货指数就是上次收盘价。非官方来源，报价可能延迟最多 15 分钟。
            黄金、原油平台上也有合约（XAUUSDT / CLUSDT），那是平台合约价，用 market_snapshot 查。""",
          en = """
            Macro cross-asset snapshot (Yahoo Finance): S&P 500 and Nasdaq Composite (cash indices, move only
            in US hours), S&P 500 and Nasdaq 100 futures (trade nearly 24h), Nikkei 225, KOSPI and the Hang Seng
            Index (cash indices, move only in their own trading hours), US Dollar Index, US 10-year
            Treasury yield (in %), VIX, gold futures (USD/oz) and WTI crude futures (USD/bbl). Per instrument:
            price, time = quote time (UTC+8), changePct1h / changePct4h = change in % vs the price 1 hour / 4 hours
            before the quote time (from 5m candles; absent when the instrument was not trading or has no data at
            that moment), changePct1d = change vs the previous close in %, changePct5d = change vs the close 5
            sessions ago in %. For the 10Y yield the changes are % moves of the yield level
            itself, not basis points. Compare time with now: outside its trading hours a cash index is just the
            last close. Unofficial source; quotes may lag by up to 15 minutes.
            Gold and oil also trade as platform contracts (XAUUSDT / CLUSDT); that is the platform contract
            price, looked up with market_snapshot.""")
    public String crossAssetSnapshot() {
        List<Quote> quotes = crossAssets.snapshot();
        log.info("[CrossAssetTool] cross_asset_snapshot {} 个品种", quotes.size());
        ObjectNode out = MAPPER.createObjectNode();
        if (quotes.isEmpty()) {
            out.put("available", false);
            out.put("reason", "cross-asset quotes unavailable");
            return MAPPER.writeValueAsString(out);
        }
        out.put("available", true);
        out.put("timezone", "UTC+8");
        out.put("now", SGT.format(System.currentTimeMillis()));
        ArrayNode arr = out.putArray("quotes");
        for (Quote q : quotes) {
            ObjectNode row = arr.addObject()
                    .put("symbol", q.symbol())
                    .put("name", q.name())
                    .put("price", q.price())
                    .put("time", SGT.format(q.timeMs()));
            if (q.changePct1h() != null) {
                row.put("changePct1h", q.changePct1h());
            }
            if (q.changePct4h() != null) {
                row.put("changePct4h", q.changePct4h());
            }
            row.put("changePct1d", q.changePct1d())
                    .put("changePct5d", q.changePct5d());
        }
        return MAPPER.writeValueAsString(out);
    }
}
