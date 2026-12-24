package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibcommon.constant.QuantConstants;
import com.mawai.wiibquant.market.service.MarketDataService;
import com.mawai.wiibquant.market.service.MarketDataService.DerivSeries;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeMap;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 衍生品统计序列工具（chat 主 agent 和 trader 唤醒都挂）：Binance 合约的 OI、账户多空比、大户持仓多空比、主动买卖比，
 * 按周期各取最近 30 个点，四条线按时间戳对齐成一行一个点。取数走 MarketDataService 的裸缓存。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class DerivativesToolkit {

    static final int POINTS = 30;

    private final MarketDataService dataService;

    @Tool(name = "derivatives_history")
    @Text(zh = """
            Binance U 本位永续的衍生品统计序列：按给定周期（5m / 15m / 30m / 1h / 2h / 4h / 1d）取最近 30 个点
            （5m 是最近 2.5 小时，1h 是 30 小时，4h 是 5 天，1d 是 30 天；Binance 只保留 30 天）。
            只有 Binance 一家，不是跨所合计。一行一个点，旧在前，time 是新加坡时间：
            - oi：持仓量（币数）；oiUsd：折成美元
            - accountLsr：全部有持仓的账户里，净多账户数 ÷ 净空账户数（按账户数算，不按仓位大小加权）
            - topTraderPositionLsr：保证金余额前 20% 的账户，多头仓位名义 ÷ 空头仓位名义
            - takerBuySellRatio：周期内主动买入量 ÷ 主动卖出量；takerBuyVol / takerSellVol 是这两个量（币数）
            Binance 没返回的那条线列在 unavailable 里，行里就没有它的字段。
            market_snapshot 给持仓量和两个多空比的最新读数加 1 小时前、4 小时前的对照点，这里给的是整条序列。""",
          en = """
            Time series of Binance USDT-M perpetual derivatives statistics for a crypto symbol: the last 30
            points at the given period (5m / 15m / 30m / 1h / 2h / 4h / 1d; 5m = the last 2.5 hours, 1h = 30
            hours, 4h = 5 days, 1d = 30 days; Binance keeps only 30 days). Binance only, not a cross-exchange
            total. One row per point, oldest first, time in UTC+8:
            - oi: open interest in coins; oiUsd: the same in USD
            - accountLsr: among all accounts holding a position, net-long accounts / net-short accounts
              (counted by accounts, not weighted by position size)
            - topTraderPositionLsr: the top 20% of accounts by margin balance, long position notional /
              short position notional
            - takerBuySellRatio: taker buy volume / taker sell volume within the period; takerBuyVol /
              takerSellVol are those two volumes in coins
            A series Binance did not return is listed in `unavailable` and its fields are missing from the
            rows. market_snapshot gives the latest reading of open interest and the two ratios with the points
            1h and 4h earlier; this gives the whole series.""")
    public String derivativesHistory(
            @ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
            @ToolParam(description = "Period per point: 5m / 15m / 30m / 1h / 2h / 4h / 1d") String period) {
        String sym = QuantConstants.normalizeSymbolLenient(symbol);
        String p = period.strip().toLowerCase(Locale.ROOT);
        TreeMap<Long, ObjectNode> rows = new TreeMap<>();
        List<String> unavailable = new ArrayList<>();
        for (DerivSeries kind : DerivSeries.values()) {
            String raw = dataService.derivativesSeries(kind, sym, p, POINTS);
            ArrayNode pts = raw == null ? null : MAPPER.readValue(raw, ArrayNode.class);
            if (pts == null || pts.isEmpty()) {
                unavailable.add(field(kind));
                continue;
            }
            for (JsonNode pt : pts) {
                ObjectNode row = rows.computeIfAbsent(pt.get("timestamp").asLong(),
                        ts -> MAPPER.createObjectNode().put("time", SGT.format(ts)));
                switch (kind) {
                    case OPEN_INTEREST -> {
                        put(row, "oi", pt, "sumOpenInterest");
                        put(row, "oiUsd", pt, "sumOpenInterestValue");
                    }
                    case ACCOUNT_LSR -> put(row, "accountLsr", pt, "longShortRatio");
                    case TOP_TRADER_POSITION_LSR -> put(row, "topTraderPositionLsr", pt, "longShortRatio");
                    case TAKER_LSR -> {
                        put(row, "takerBuySellRatio", pt, "buySellRatio");
                        put(row, "takerBuyVol", pt, "buyVol");
                        put(row, "takerSellVol", pt, "sellVol");
                    }
                }
            }
        }
        log.info("[DerivativesTool] derivatives_history {} {} {} 行，缺 {}", sym, p, rows.size(), unavailable);
        ObjectNode out = MAPPER.createObjectNode();
        if (rows.isEmpty()) {
            out.put("available", false);
            out.put("reason", "derivatives history unavailable for " + sym + " " + p);
            return MAPPER.writeValueAsString(out);
        }
        out.put("available", true);
        out.put("symbol", sym);
        out.put("period", p);
        out.put("timezone", "UTC+8");
        if (!unavailable.isEmpty()) {
            out.set("unavailable", MAPPER.valueToTree(unavailable));
        }
        out.set("series", MAPPER.valueToTree(rows.values()));
        return MAPPER.writeValueAsString(out);
    }

    /** 行里代表这条线的字段名，缺线时报它 */
    private static String field(DerivSeries kind) {
        return switch (kind) {
            case OPEN_INTEREST -> "oi";
            case ACCOUNT_LSR -> "accountLsr";
            case TOP_TRADER_POSITION_LSR -> "topTraderPositionLsr";
            case TAKER_LSR -> "takerBuySellRatio";
        };
    }

    /** Binance 的数值都是字符串，转成数字放进行里 */
    private static void put(ObjectNode row, String key, JsonNode pt, String binanceField) {
        row.put(key, new BigDecimal(pt.get(binanceField).asString()));
    }
}
