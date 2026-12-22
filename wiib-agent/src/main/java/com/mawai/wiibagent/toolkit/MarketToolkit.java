package com.mawai.wiibagent.toolkit;
import com.mawai.wiibagent.i18n.Text;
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

    @Tool(name = "market_snapshot")
    @Text(zh = """
            获取加密永续合约标的的实时横截面：各数据源最新的原始读数，不打分。哪一段、哪个字段没出现，就是那个数据源这次没取到或算不出。时刻都是新加坡时间。
            - asOf：这份快照的取数时刻（最多缓存一分钟）
            - lastPrice 现价；atr 是 5m 周期的 atr14，别的周期的在 indicators 里
            - price_change：{5m,15m,30m,1h,4h,24h} 各窗口涨跌幅（%）
            - accountLongShort：Binance 账户多空比，最新一个 5m 点的 ratio、longAccount / shortAccount（多空账户各占多少），
              low24h / high24h 是最近 24 小时里这个比值的最低和最高
            - openInterest：持仓量，最新一个 5m 点的币数 coins 和美元值 usd，1 小时前的 coins1hAgo / usd1hAgo，
              以及取到的最早那个点（约 4 小时前）的 coinsEarliest / usdEarliest、earliestTime
            - topTraderPositionLongShort：大户持仓多空比，最新一个 5m 点的 ratio，和取到的最早那个点（约 2 小时前）的 ratioEarliest、earliestTime
            - takerVolume5m：最新 5 分钟的主动买量 buy、主动卖量 sell（币数）和两者之比
            - funding：当期资金费率 rate（原始小数、按每期计，0.0001＝0.01%）、下次结算时刻 nextFundingTime、标记价、指数价
            - liquidations：last5m、last30m 两个窗口各自的 longUsd（多头被爆的金额）、shortUsd（空头被爆的金额）和 count（笔数）。
              只有 Binance 一家，而且它的强平推送是抽样的、不是全量，所以金额是下限，行情越急少得越多；只有平台在采爆仓的币有这一段
            - futuresBookTop5 / spotBookTop5：合约、现货盘口前 5 档的买量合计 bidQty、卖量合计 askQty（币数）
            - trades：最近 windowSeconds 秒的主动买入额 takerBuyUsd、主动卖出额 takerSellUsd（USDT），其中单笔超过 largeThresholdUsd 的
              largeBuyUsd、largeSellUsd，以及成交笔数 count；只有平台在采逐笔成交的币有这一段。
              默认 180 秒、门槛 5 万 USDT（所有币同一个），随快照缓存；可传 tradesWindowSeconds（30~1800）和 largeTradeUsd（1000~10000000）
              换窗口和门槛，传了的这一段当场现算，带它自己的 asOf。平台只留着每个币最近约 3 万笔成交，成交密的时候盖不满要的窗口，
              windowSeconds 写的是这次实际盖住的秒数
            - spotPerpBasisBps：合约相对现货的基差（基点），正=合约升水；这个币没有现货价时没有这个字段
            - fearGreed：恐惧贪婪指数（alternative.me），0~100，0 是最恐惧；没取到时没有这个字段
            - qualityFlags：列出的 NO_* 表示该项数据缺失
            要看持仓量和几个多空比是怎么变过来的，用 derivatives_history。""",
          en = """
            Get a real-time cross-section of a crypto perpetual symbol: the latest raw reading from each data
            source, with no scoring. A section or field that is absent means that source was not available or could
            not be worked out this time. Times are UTC+8.
            - asOf: when this snapshot was collected (it is cached for up to a minute)
            - lastPrice; atr is the 5m atr14; other timeframes are in `indicators`
            - price_change: {5m,15m,30m,1h,4h,24h} percent change per window
            - accountLongShort: Binance long/short account ratio, latest 5m point: ratio, longAccount and shortAccount
              (shares of accounts), plus low24h / high24h = the lowest and highest ratio over the last 24h
            - openInterest: latest 5m point in coins and usd, the same one hour earlier (coins1hAgo / usd1hAgo) and
              at the earliest point fetched, about 4h back (coinsEarliest / usdEarliest, earliestTime)
            - topTraderPositionLongShort: top traders' position long/short ratio, latest 5m point, and the earliest
              point fetched, about 2h back (ratioEarliest, earliestTime)
            - takerVolume5m: taker buy and sell volume (in coins) and their ratio over the latest 5m
            - funding: current rate as a raw decimal per settlement (0.0001 = 0.01%), nextFundingTime, markPrice, indexPrice
            - liquidations: last5m and last30m, each with longUsd (longs liquidated), shortUsd (shorts liquidated) and
              count. Binance only; its liquidation stream is sampled, not complete, so the amounts are a lower
              bound and fall further short the faster the market moves; only for coins the platform collects liquidations for
            - futuresBookTop5 / spotBookTop5: total bid quantity and ask quantity (coins) over the top 5 levels
            - trades: taker buy and taker sell notional (USDT) over the last windowSeconds seconds (takerBuyUsd /
              takerSellUsd), how much of each came from single trades above largeThresholdUsd (largeBuyUsd /
              largeSellUsd), and the trade count; only for coins the platform streams trades for. By default
              180 seconds and 50,000 USDT (the same threshold for every coin), cached with the snapshot; pass
              tradesWindowSeconds (30-1800) and largeTradeUsd (1000-10000000) for another window or threshold,
              and the section is then worked out on the spot with its own asOf. The platform keeps only about the last
              30,000 trades per coin, so in a busy market they do not reach back the whole window; windowSeconds is the
              number of seconds actually covered this time
            - spotPerpBasisBps: perp premium over spot in basis points; positive = perp trading rich; absent when the
              coin has no spot price
            - fearGreed: the Fear & Greed Index (alternative.me), 0-100, 0 = most fearful; absent when it was not available
            - qualityFlags: each NO_* names an input that is missing
            To see how open interest and the ratios moved over time, use derivatives_history.""")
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
        out.put("asOf", SGT.format(a.assembledAt().toEpochMilli()));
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
                out.set("trades", trades.put("asOf", SGT.format(System.currentTimeMillis())));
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
    @Text(zh = """
            获取标的在 Deribit 的期权隐含波动率上下文。
            覆盖范围：BTC/ETH 有 DVOL 指数与 ATM IV；SOL/XRP 只有 ATM IV（USDC 结算期权，没有 DVOL）；其他币没有期权数据。
            - asOf：这份期权数据的取数时刻（新加坡时间，和 market_snapshot 同一份取的，最多缓存一分钟）
            - dvolIndex：Deribit 的 30 天隐含波动率指数（年化 %），只有 BTC/ETH 有这个字段
            - expiries：距交割一天以上的各到期日，近的在前，一个到期日一行；没有期权的币是空的。
              expiry 交割时刻（新加坡时间）；daysToExpiry 离交割还有几天；
              atmIv＝这个到期日里最接近平值的 call 的隐含波动率（年化 %）；
              otmSkew＝虚值 5%~8% 的 call IV 均值 − 虚值 5%~8% 的 put IV 均值（正＝call 更贵），是按虚值幅度取的档，不是 25 delta；
              档位不够算不出时没有这个字段""",
          en = """
            Get option implied-volatility context for a crypto symbol from Deribit.
            Coverage: BTC/ETH have the DVOL index plus ATM IV; SOL/XRP have ATM IV only
            (USDC-settled options, no DVOL); other symbols have no option data.
            - asOf: when this option data was collected (UTC+8; collected together with market_snapshot's, cached for up to a minute)
            - dvolIndex: Deribit's 30-day implied volatility index (annualized %), present only for BTC/ETH
            - expiries: every expiry more than a day away, nearest first, one row each; empty for a symbol
              with no options. expiry = settlement time (UTC+8); daysToExpiry = days left until then;
              atmIv = mark IV of the call nearest the money in that expiry, annualized %;
              otmSkew = avg IV of calls 5-8% OTM minus avg IV of puts 5-8% OTM (positive = calls richer),
              picked by moneyness, not 25-delta; the field is absent when there are not enough strikes""")
    public String optionIv(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol) {
        MarketAssembly a = dataService.assemble(symbol);
        if (!a.available()) {
            return unavailableJson(a);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", a.snapshot().symbol());
        // 期权簿随整份快照一起取的，这是取数的时刻
        out.put("asOf", SGT.format(a.assembledAt().toEpochMilli()));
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
            row.put("expiry", SGT.format(e.settlesAt().toEpochMilli()));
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
    @Text(zh = """
            获取永续合约最近的资金费率历史（最近 30 次结算；结算间隔各合约不同，多数 8 小时，也有 4 小时、1 小时的），
            外加下次结算时间与标记价 markPrice，markPriceTime 是这个标记价的时刻（取不到新的时会给最多 15 分钟前的那份）；
            时刻都是新加坡时间。费率是原始小数、按每期计：0.0001＝0.01%。
            费率为正是多头付给空头，为负反过来。""",
          en = """
            Get recent funding rate history (last 30 settlements; the interval is per contract, 8h for
            most, 4h or 1h for some) plus the next funding time and the mark price for a crypto
            perpetual symbol; markPriceTime is when that mark price was taken (when a fresh one can't be
            fetched, the one from up to 15 minutes ago is given). Times are UTC+8. Rates are raw decimals per
            settlement: 0.0001 = 0.01%. A positive rate means longs pay shorts, a negative one the reverse.""")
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
                row.put("time", h.hasNonNull("fundingTime") ? SGT.format(h.get("fundingTime").asLong()) : null);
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
                    ? SGT.format(premium.get("nextFundingTime").asLong()) : null);
            out.put("lastFundingRate", premium.path("lastFundingRate").asString(null));
            out.put("markPrice", premium.path("markPrice").asString(null));
            // 标记价是哪一刻的：币安回包自带的时刻，取不到新的、兜了旧数据时它就是旧的那一刻
            if (premium.hasNonNull("time")) {
                out.put("markPriceTime", SGT.format(premium.get("time").asLong()));
            }
            return MAPPER.writeValueAsString(out);
        } catch (Exception e) {
            return errorJson("funding data unavailable: " + e.getMessage());
        }
    }

    @Tool(name = "orderbook_depth")
    @Text(zh = """
            合约盘口，按一个价格单位归并后的买卖盘，每边从最优价往外最多 10 行。只有平台上有的合约币能查，别的币回不可用。
            - asOf：这份盘口最近一帧收到的时刻（新加坡时间，超过 2 秒没更新就回不可用）
            - bestBid / bestAsk：没归并过的买一价、卖一价
            - step：这次用的价格单位；steps：这个币可选的单位（最小价位的 1、10、100、1000 倍）。
              不传 step 时用让价格留 3 位有效数字的那个（几万的币是 100，几百的是 1）
            - bids / asks：每行 [价格, 数量]，数量是币数，是落在这一格里的挂单加起来的。买盘的价格是这一格的下沿，
              卖盘的是上沿；每边第一行只算到最优价为止，不是整格
            - farLevelsSince：最优 20 档以外的挂单是从这个时刻（新加坡时间）起一笔笔变动攒出来的，这之后没变动过的挂单不在里面，
              所以离最优价远的行可能比实际少，这个时刻越近越明显；没有这一项时只有最优 20 档""",
          en = """
            The futures order book of a perpetual symbol, merged by one price step: up to 10 rows per
            side from the best price outward. Only the perpetuals listed on this platform have one; any other
            symbol comes back unavailable.
            - asOf: when the latest frame of this book was received (UTC+8; a book not updated for 2 seconds comes back unavailable)
            - bestBid / bestAsk: the unmerged best bid and best ask
            - step: the price step used; steps: the steps available for this symbol (its tick size times 1, 10,
              100, 1000). Without step, the one that keeps 3 significant digits of the price is used (100 for a
              price in the tens of thousands, 1 for a price in the hundreds)
            - bids / asks: rows of [price, quantity], quantity in coins, summed over the resting orders that fall
              in the row. A bid row's price is the lower edge of its range, an ask row's the upper edge; the first
              row of each side only reaches as far as the best price, not a full range
            - farLevelsSince: orders beyond the best 20 levels are collected from order book updates since this
              time (UTC+8); an order unchanged since then is not included, so rows far from the best price can
              show less than is resting there, the more so the more recent this time is. When the field is
              absent only the best 20 levels are there""")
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
        out.put("asOf", SGT.format(snapshot.atMs()));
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
            out.put("farLevelsSince", SGT.format(farSince));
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
