package com.mawai.wiibagent.toolkit;
import com.mawai.wiibcommon.market.DepthStreamCache;
import com.mawai.wiibcommon.market.OrderFlowAggregator;
import com.mawai.wiibquant.market.collect.MarketReadings;
import com.mawai.wiibquant.market.service.DeribitOptionBook;
import com.mawai.wiibquant.market.service.MarketAssembly;
import com.mawai.wiibquant.market.service.MarketDataService;

import com.mawai.wiibquant.market.domain.FeatureSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 市场状态工具：实时快照 / 期权IV 走 MarketDataService 共享组装缓存；
 * 盘口读 feed 按价格单位归并好的那份，超过 2 秒没更新就报不可用。
 * 快照里的逐笔成交那段，模型给了不是默认的窗口或大单门槛时，从 OrderFlowAggregator 现算一份放进回包，缓存里那份不动。
 *
 * <p>本类所有取数一律经 MarketDataService，自己不直连 REST——ReAct 循环里工具会被反复调，
 * 裸奔的真请求既吃配额又绕开熔断兜底。算钱的路径（下单量/结算价）另有直调
 * BinanceRestClient 的实时通道，不受这层缓存影响。</p>
 */
@Component
@RequiredArgsConstructor
public class MarketToolkit {

    /** 大单流窗口能传的范围（秒）：成交 Stream 只留着最近几十分钟 */
    static final int MIN_TRADES_WINDOW = 30;
    static final int MAX_TRADES_WINDOW = 1800;
    /** 大单门槛能传的范围（USDT） */
    static final long MIN_LARGE_TRADE = 1_000;
    static final long MAX_LARGE_TRADE = 10_000_000;

    private final MarketDataService dataService;
    /** 大单流按模型传的窗口和门槛现算时用 */
    private final OrderFlowAggregator orderFlow;

    // 本类工具的描述都在词表 tool.<工具名>（见 LocalizedToolCallbacks）
    @Tool(name = "market_snapshot")
    public String marketSnapshot(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                                 @ToolParam(required = false, description = "Window of the trades section in seconds (30-1800, default 180)")
                                 Integer tradesWindowSeconds,
                                 @ToolParam(required = false, description = "A single trade above this many USDT counts as large in the trades section (1000-10000000, default 50000)")
                                 Long largeTradeUsd) {
        MarketAssembly a = dataService.assemble(symbol);
        if (!a.available()) {
            return unavailableJson(a);
        }
        FeatureSnapshot s = a.snapshot();
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", s.symbol());
        out.put("asOf", BeijingTime.format(a.assembledAt().toEpochMilli()));
        out.put("lastPrice", s.lastPrice());
        out.put("atr", s.atr());
        out.set("price_change", MAPPER.valueToTree(a.featureOutput().get("price_change_map")));
        // 整份快照按币缓存、几个调用方共用：这里只往回包里放，不动缓存里那份
        out.setAll((ObjectNode) a.featureOutput().get("readings"));
        int window = tradesWindowSeconds == null ? MarketReadings.TRADES_WINDOW_SECONDS
                : Math.clamp(tradesWindowSeconds, MIN_TRADES_WINDOW, MAX_TRADES_WINDOW);
        long large = largeTradeUsd == null ? (long) OrderFlowAggregator.LARGE_TRADE_USDT
                : Math.clamp(largeTradeUsd, MIN_LARGE_TRADE, MAX_LARGE_TRADE);
        if (window != MarketReadings.TRADES_WINDOW_SECONDS || large != (long) OrderFlowAggregator.LARGE_TRADE_USDT) {
            // 不是默认窗口和门槛的现算一份，带上算它的时刻
            ObjectNode trades = MarketReadings.trades(s.symbol(), orderFlow, window, large);
            if (trades == null) {
                out.remove("trades");
            } else {
                out.set("trades", trades.put("asOf", BeijingTime.format(System.currentTimeMillis())));
            }
        }
        if (s.spotPerpBasisBps() != null) {
            out.put("spotPerpBasisBps", s.spotPerpBasisBps());
        }
        if (s.fearGreedIndex() != null) {
            out.put("fearGreed", s.fearGreedIndex());
        }
        if (!s.qualityFlags().isEmpty()) {
            out.set("qualityFlags", MAPPER.valueToTree(s.qualityFlags()));
        }
        return MAPPER.writeValueAsString(out);
    }

    @Tool(name = "option_iv")
    public String optionIv(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol) {
        MarketAssembly a = dataService.assemble(symbol);
        if (!a.available()) {
            return unavailableJson(a);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", a.snapshot().symbol());
        // 期权簿随整份快照一起取的，这是取数的时刻
        out.put("asOf", BeijingTime.format(a.assembledAt().toEpochMilli()));
        // 没有 DVOL 的币（SOL/XRP）不出这个字段，0 不是读数
        if (a.snapshot().dvolIndex() > 0) {
            out.put("dvolIndex", a.snapshot().dvolIndex());
        }
        // 各到期日的读数，近的在前；一天内交割的不出，没有期权的币是空的
        Instant now = a.assembledAt();
        ArrayNode expiries = out.putArray("expiries");
        // 没取到现价就认不出哪档是平值，到期日不出，DVOL 照给
        BigDecimal lastPrice = a.snapshot().lastPrice();
        List<DeribitOptionBook.ExpiryIv> readings = lastPrice == null || lastPrice.signum() <= 0 ? List.of()
                : DeribitOptionBook.parse((String) a.rawData().get("option_book_summary"))
                        .expiryIvs(lastPrice.doubleValue(), now.plus(Duration.ofDays(1)));
        for (DeribitOptionBook.ExpiryIv e : readings) {
            ObjectNode row = expiries.addObject();
            row.put("expiry", BeijingTime.format(e.settlesAt().toEpochMilli()));
            row.put("daysToExpiry", round(Duration.between(now, e.settlesAt()).toMinutes() / 1440.0, 1));
            row.put("atmIv", round(e.atmIv(), 1));
            // 虚值档位不够算不出的不出这个字段，0 不是读数
            if (e.otmSkew() != 0) {
                row.put("otmSkew", round(e.otmSkew(), 2));
            }
        }
        return MAPPER.writeValueAsString(out);
    }

    private static BigDecimal round(double v, int scale) {
        return BigDecimal.valueOf(v).setScale(scale, RoundingMode.HALF_UP);
    }

    @Tool(name = "funding_history")
    public String fundingHistory(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol) {
        String raw = dataService.fundingHistory(symbol);
        if (raw == null) {
            return errorJson("funding data unavailable");
        }
        try {
            ObjectNode out = MAPPER.createObjectNode();
            out.put("available", true);
            ArrayNode compact = MAPPER.createArrayNode();
            for (JsonNode h : MAPPER.readValue(raw, ArrayNode.class)) {
                ObjectNode row = MAPPER.createObjectNode();
                row.put("time", h.hasNonNull("fundingTime") ? BeijingTime.format(h.get("fundingTime").asLong()) : null);
                row.put("rate", h.path("fundingRate").asString(null));
                compact.add(row);
            }
            out.set("history", compact);
            // 先判空再解析：取不到且没有过期缓存可兜时这里给 null，readTree(null) 直接抛参数异常，
            // 异常信息会顺着 catch 喂给模型
            String premiumRaw = dataService.premiumIndex(symbol);
            if (premiumRaw == null) {
                return errorJson("funding data unavailable");
            }
            JsonNode premium = MAPPER.readTree(premiumRaw);
            out.put("nextFundingTime", premium.hasNonNull("nextFundingTime")
                    ? BeijingTime.format(premium.get("nextFundingTime").asLong()) : null);
            out.put("lastFundingRate", premium.path("lastFundingRate").asString(null));
            out.put("markPrice", premium.path("markPrice").asString(null));
            // 标记价是哪一刻的：币安回包自带的时刻，取不到新的、兜了旧数据时它就是旧的那一刻
            if (premium.hasNonNull("time")) {
                out.put("markPriceTime", BeijingTime.format(premium.get("time").asLong()));
            }
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            return errorJson("funding data unavailable: " + e.getMessage());
        }
    }

    @Tool(name = "orderbook_depth")
    public String orderbookDepth(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                                 @ToolParam(required = false, description = """
                                         Price step the book is merged by: one of the steps the reply lists for the symbol
                                         (its tick size times 1, 10, 100, 1000). Default: the step that keeps 3 significant
                                         digits of the price, e.g. 100 for a price in the tens of thousands""")
                                 BigDecimal step) {
        DepthStreamCache.Snapshot snapshot = dataService.orderbook(symbol);
        if (snapshot == null) {
            return errorJson("orderbook unavailable");
        }
        JsonNode book = MAPPER.readTree(snapshot.json());
        JsonNode ladders = book.get("ladders");
        BigDecimal bestBid = book.get("bid").decimalValue();
        BigDecimal bestAsk = book.get("ask").decimalValue();
        List<BigDecimal> steps = new ArrayList<>();
        ladders.forEach(ladder -> steps.add(stepOf(ladder)));
        JsonNode ladder = step == null ? defaultLadder(ladders, bestBid) : ladderAt(ladders, step);
        if (ladder == null) {
            return errorJson("step " + step.toPlainString() + " not available for " + symbol + ", available: "
                    + steps.stream().map(BigDecimal::toPlainString).toList());
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        // 这份盘口是 feed 什么时候收到的
        out.put("asOf", BeijingTime.format(snapshot.atMs()));
        out.put("bestBid", bestBid);
        out.put("bestAsk", bestAsk);
        out.put("step", stepOf(ladder));
        ArrayNode available = out.putArray("steps");
        steps.forEach(available::add);
        out.set("bids", ladder.get("b"));
        out.set("asks", ladder.get("a"));
        // 20 档以外是 feed 从这个时刻起一档档攒的；还没开始攒就没有这一项
        long farSince = book.get("since").asLong();
        if (farSince > 0) {
            out.put("farLevelsSince", BeijingTime.format(farSince));
        }
        return MAPPER.writeValueAsString(out);
    }

    private static BigDecimal stepOf(JsonNode ladder) {
        return new BigDecimal(ladder.get("step").asString());
    }

    /** 没点名价格单位时用哪份：让价格留 3 位有效数字的那个单位（几万的币是 100，几百的是 1）；没有正好的，取比它小的里最大的 */
    private static JsonNode defaultLadder(JsonNode ladders, BigDecimal price) {
        BigDecimal target = BigDecimal.ONE.scaleByPowerOfTen(price.precision() - price.scale() - 3);
        JsonNode picked = ladders.get(0);
        for (JsonNode ladder : ladders) {
            if (stepOf(ladder).compareTo(target) <= 0) {
                picked = ladder;
            }
        }
        return picked;
    }

    private static JsonNode ladderAt(JsonNode ladders, BigDecimal step) {
        for (JsonNode ladder : ladders) {
            if (stepOf(ladder).compareTo(step) == 0) {
                return ladder;
            }
        }
        return null;
    }

    private static String errorJson(String reason) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", false);
        out.put("reason", reason);
        return MAPPER.writeValueAsString(out);
    }

    private static String unavailableJson(MarketAssembly a) {
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", false);
        out.put("reason", "market data unavailable for " + a.symbol());
        return MAPPER.writeValueAsString(out);
    }
}
