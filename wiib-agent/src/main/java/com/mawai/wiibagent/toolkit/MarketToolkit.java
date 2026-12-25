package com.mawai.wiibagent.toolkit;
import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibcommon.market.DepthStreamCache;
import com.mawai.wiibcommon.market.OrderFlowAggregator;
import com.mawai.wiibquant.external.deribit.DeribitClient;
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
 * 盘口读 feed 按价格单位归并好的那份，超过 2 秒没更新就报不可用；feed 每分钟存档的里面取 60、15 分钟前的两帧，跟现在的并排给。
 * 快照里的逐笔成交那段不在缓存里，模型传了窗口或大单门槛才从 OrderFlowAggregator 现算一份放进回包。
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
    /** 盘口除了现在这一帧，还给这几个分钟数以前的，早的在前 */
    private static final int[] ORDERBOOK_EARLIER_MINUTES = {60, 15};

    private final MarketDataService dataService;
    /** 大单流按模型传的窗口和门槛现算时用 */
    private final OrderFlowAggregator orderFlow;

    @Tool(name = "market_snapshot")
    @Text(zh = """
            获取加密永续合约标的的实时横截面：各数据源最新的原始读数，带上之前是多少，不打分。哪一段、哪个字段没出现，就是那个数据源这次没取到或算不出。时刻都是新加坡时间。
            - asOf：这份快照的取数时刻（最多缓存一分钟）
            - lastPrice 现价；atr 是 5m 周期的 atr14，别的周期的在 indicators 里
            - price_change：{5m,15m,30m,1h,4h,24h} 各窗口涨跌幅（%），现价对比窗口那么久之前的收盘价。窗口从最后一根已收盘 K 线的收盘时刻往回量
              （5m~1h 按 1m 线，4h 按 5m 线，24h 按 15m 线），量到现价为止，所以实际跨度比窗口多出不到一根 K 线
            - accountLongShort：Binance 账户多空比，最新一个 5m 点（time）的 ratio、longAccount / shortAccount（多空账户各占多少）；
              ratio1hAgo / ratio4hAgo 是比 time 早 1 小时、4 小时那个点的比值；low24h / high24h 是最近 24 小时里这个比值的最低和最高
            - openInterest：持仓量，最新一个 5m 点（time）的币数 coins 和美元值 usd，以及比 time 早 1 小时、4 小时那个点的
              coins1hAgo / usd1hAgo、coins4hAgo / usd4hAgo
            - topTraderPositionLongShort：大户持仓多空比，最新一个 5m 点（time）的 ratio，ratio1hAgo / ratio4hAgo、low24h / high24h 同上
              （这三段里，Binance 没给那一刻的点时，对应的 …hAgo 字段就没有）
            - takerVolume5m：最近 1 小时每 5 分钟一行 [这 5 分钟开始的时刻, 主动买量, 主动卖量]（币数，取自合约 5m K 线），旧在前，只有走完的 5 分钟
            - funding：rate 是下一次结算的预估费率（原始小数、按每期计，0.0001＝0.01%），结算前会变，以结算时为准；
              nextFundingTime 下次结算时刻、markPrice 标记价、indexPrice 指数价
            - premiumIndex：Binance 的溢价指数，合约（按盘口冲击买卖价）相对指数价的溢价，单位基点，正＝合约更贵。bps 是现在的值；
              bps1hAgo / bps4hAgo 是 1 小时前、4 小时前的（那一刻之前最后一根收盘的 5m 线的收盘值）；low24h / high24h 是最近 24 小时里
              各根 5m 线收盘值的最低和最高，根内瞬时的尖刺不算
            - liquidations：last5m、last30m、last4h、last24h 四个窗口各自的 longUsd（多头被爆的金额）、shortUsd（空头被爆的金额）和 count（笔数）。
              只有 Binance 一家，而且它的强平推送是抽样的、不是全量，所以金额是下限，行情越急少得越多；只有平台在采爆仓的币有这一段。
              streamLastMessage 是平台最近一次收到这条强平推送（任何币的）的时刻；它超过 3 分钟没更新时 qualityFlags 里有 STALE_FORCE_ORDER，
              这时窗口里的 0 可能是没收到。平台没连着的那段时间里的爆仓不在任何窗口里
            - trades：只有传了 tradesWindowSeconds 或 largeTradeUsd 才有这一段，当场现算，asOf 是算它的时刻。最近 windowSeconds 秒的
              主动买入额 takerBuyUsd、主动卖出额 takerSellUsd（USDT），其中单笔超过 largeThresholdUsd 的 largeBuyUsd、largeSellUsd，以及成交笔数 count。
              tradesWindowSeconds 可传 30~1800，largeTradeUsd 可传 1000~10000000，超出的按边界取；只传一个时另一个是 180 秒 / 5 万 USDT（门槛所有币同一个）。
              窗口里不到 10 笔成交、或平台没在采这个币的逐笔成交时没有这一段。笔数和"单笔"按 Binance 的聚合成交记录（aggTrade）计：
              一笔吃单在同一价位的成交合成一条、扫过几个价位就是几条，不等于独立订单。平台只留着每个币最近约 3 万笔成交，
              成交密的时候盖不满要的窗口，windowSeconds 写的是这次实际盖住的秒数
            - fearGreed：恐惧贪婪指数（alternative.me），0~100，0 是最恐惧；没取到时没有这个字段
            - qualityFlags：这次哪些输入有问题，没问题就没有这个字段。
              NO_*＝那一项没取到：NO_PRICE 现价、NO_INDICATORS 所有周期的指标、NO_ATR、NO_FUNDING、NO_PREMIUM_INDEX、NO_LONG_SHORT_RATIO 账户多空比、
              NO_TOP_TRADER 大户多空比、NO_OI_HISTORY 持仓量、NO_FEAR_GREED、NO_OPTION_IV（这个币在 Deribit 有期权，但这次没取到）；
              MISSING_TF_<周期>＝那个周期的 K 线没取到（周期写作 1M / 5M / 15M / 1H / 4H / 1D，1M 是 1 分钟），有任何一个时另带 PARTIAL_KLINE_DATA；
              INSUFFICIENT_BARS_<周期>＝那个周期取到的 K 线不到 30 根；STALE_FORCE_ORDER 见 liquidations；
              传了 trades 的参数时还可能有 NO_AGG_TRADE（没有 trades 这一段）、STALE_AGG_TRADE（逐笔成交超过 30 秒没来新的）
            要看持仓量和几个多空比是怎么变过来的，用 derivatives_history。""",
          en = """
            Get a real-time cross-section of a crypto perpetual symbol: the latest raw reading from each data
            source together with where it was earlier, with no scoring. A section or field that is absent means
            that source was not available or could not be worked out this time. Times are UTC+8.
            - asOf: when this snapshot was collected (it is cached for up to a minute)
            - lastPrice; atr is the 5m atr14; other timeframes are in `indicators`
            - price_change: {5m,15m,30m,1h,4h,24h} percent change, the current price against the close that
              long ago. The window is measured back from the close time of the last closed candle (1m candles
              for 5m-1h, 5m candles for 4h, 15m candles for 24h) and runs up to the current price, so the real
              span is longer than the window by less than one candle
            - accountLongShort: Binance long/short account ratio at the latest 5m point (`time`): ratio,
              longAccount and shortAccount (shares of accounts); ratio1hAgo / ratio4hAgo = the ratio at the point
              1h / 4h before `time`; low24h / high24h = the lowest and highest ratio over the last 24h
            - openInterest: the latest 5m point (`time`) in coins and usd, and the same at the points 1h and 4h
              before `time` (coins1hAgo / usd1hAgo, coins4hAgo / usd4hAgo)
            - topTraderPositionLongShort: top traders' position long/short ratio at the latest 5m point
              (`time`), with ratio1hAgo / ratio4hAgo and low24h / high24h as above
              (in these three sections an ...hAgo field is absent when Binance has no point at that time)
            - takerVolume5m: one row per 5 minutes over the last hour, [start time of the 5 minutes, taker buy
              volume, taker sell volume] in coins, taken from the 5m futures candles, oldest first, finished
              5-minute periods only
            - funding: rate = the estimated rate of the next settlement, a raw decimal per settlement (0.0001 =
              0.01%); it keeps changing until the settlement and the settled value is the one that counts;
              nextFundingTime, markPrice, indexPrice
            - premiumIndex: Binance's premium index, the premium of the perpetual (by the impact bid/ask prices
              of its order book) over the index price, in basis points, positive = the perpetual is richer.
              bps = the value now; bps1hAgo / bps4hAgo = 1h / 4h ago (the close of the last 5m candle that had
              closed by then); low24h / high24h = the lowest and highest close of the 5m candles over the last
              24h, not counting momentary spikes inside a candle
            - liquidations: last5m, last30m, last4h and last24h, each with longUsd (longs liquidated), shortUsd
              (shorts liquidated) and count. Binance only; its liquidation stream is sampled, not complete, so
              the amounts are a lower bound and fall further short the faster the market moves; only for coins
              the platform collects liquidations for. streamLastMessage = when the platform last received a
              message (for any coin) on that stream; when it is more than 3 minutes old, qualityFlags carries
              STALE_FORCE_ORDER and a 0 in the windows may be a message that was never received. Liquidations
              that happened while the platform was disconnected are in none of the windows
            - trades: present only when tradesWindowSeconds or largeTradeUsd is passed; worked out on the spot,
              asOf = when. Taker buy and taker sell notional (USDT) over the last windowSeconds seconds
              (takerBuyUsd / takerSellUsd), how much of each came from single trades above largeThresholdUsd
              (largeBuyUsd / largeSellUsd), and count = the number of trades. tradesWindowSeconds takes 30-1800,
              largeTradeUsd 1000-10000000, values outside are clamped to the range; when only one is passed the
              other is 180 seconds / 50,000 USDT (the same threshold for every coin). The section is absent when
              the window holds fewer than 10 trades or the platform does not stream trades for the coin. Trades
              are Binance aggregate trades (aggTrade): the fills of one taker order at one price are merged into
              one record and an order that sweeps several prices becomes several records, so a record is not an
              independent order. The platform keeps only about the last 30,000 trades per coin, so in a busy market they do not
              reach back the whole window; windowSeconds is the number of seconds actually covered this time
            - fearGreed: the Fear & Greed Index (alternative.me), 0-100, 0 = most fearful; absent when it was not available
            - qualityFlags: which inputs had a problem this time; absent when none had.
              NO_* = that input was not fetched: NO_PRICE the price, NO_INDICATORS the indicators of every
              timeframe, NO_ATR, NO_FUNDING, NO_PREMIUM_INDEX, NO_LONG_SHORT_RATIO the account ratio,
              NO_TOP_TRADER the top-trader ratio, NO_OI_HISTORY open interest, NO_FEAR_GREED, NO_OPTION_IV (the
              coin has options on Deribit but they were not fetched this time);
              MISSING_TF_<timeframe> = the candles of that timeframe were not fetched (timeframes are written
              1M / 5M / 15M / 1H / 4H / 1D, 1M being one minute), and PARTIAL_KLINE_DATA comes with any of
              them; INSUFFICIENT_BARS_<timeframe> = fewer than 30 candles came back for that timeframe;
              STALE_FORCE_ORDER: see liquidations; when a trades parameter is passed there can also be
              NO_AGG_TRADE (there is no trades section) and STALE_AGG_TRADE (no new trade has arrived for more
              than 30 seconds)
            To see how open interest and the ratios moved over time, use derivatives_history.""")
    public String marketSnapshot(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                                 @ToolParam(required = false, description = "Window of the trades section in seconds (30-1800); the section is only returned when this or largeTradeUsd is passed")
                                 Integer tradesWindowSeconds,
                                 @ToolParam(required = false, description = "A single trade above this many USDT counts as large in the trades section (1000-10000000); the section is only returned when this or tradesWindowSeconds is passed")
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
        List<String> qualityFlags = new ArrayList<>(s.qualityFlags());
        if (tradesWindowSeconds != null || largeTradeUsd != null) {
            // 逐笔成交只在点名要的时候现算，带上算它的时刻；它的质量标记也按这次算的来
            int window = tradesWindowSeconds == null ? MarketReadings.TRADES_WINDOW_SECONDS
                    : Math.clamp(tradesWindowSeconds, MIN_TRADES_WINDOW, MAX_TRADES_WINDOW);
            long large = largeTradeUsd == null ? (long) OrderFlowAggregator.LARGE_TRADE_USDT
                    : Math.clamp(largeTradeUsd, MIN_LARGE_TRADE, MAX_LARGE_TRADE);
            long now = System.currentTimeMillis();
            ObjectNode trades = MarketReadings.trades(s.symbol(), orderFlow, window, large);
            if (trades != null) {
                out.set("trades", trades.put("asOf", SGT.format(now)));
            }
            String flag = MarketReadings.tradesFlag(s.symbol(), orderFlow, trades, now);
            if (flag != null) {
                qualityFlags.add(flag);
            }
        }
        if (s.fearGreedIndex() != null) {
            out.put("fearGreed", s.fearGreedIndex());
        }
        if (!qualityFlags.isEmpty()) {
            out.set("qualityFlags", MAPPER.valueToTree(qualityFlags));
        }
        return MAPPER.writeValueAsString(out);
    }

    @Tool(name = "option_iv")
    @Text(zh = """
            获取标的在 Deribit 的期权隐含波动率上下文。
            覆盖范围：BTC/ETH 有 DVOL 指数与 ATM IV；SOL/XRP 只有 ATM IV（USDC 结算期权，没有 DVOL）；
            其他币在 Deribit 没有期权，回 available:false，reason 写明是没有期权；有期权但这次什么都没取到，reason 写明是没取到。
            - asOf：这份期权数据的取数时刻（新加坡时间，和 market_snapshot 同一份取的，最多缓存一分钟）
            - dvolIndex：Deribit 的 30 天隐含波动率指数（年化 %）现在的值，dvolIndex24hAgo 是 24 小时前那个整点的值；只有 BTC/ETH 有这两个字段
            - expiries：距交割一天以上的各到期日，近的在前，一个到期日一行。没有这个字段＝期权簿这次没取到（或没取到现价，认不出哪档是平值）；
              空数组＝取到了，但没有合约数够的到期日。
              expiry 交割时刻（新加坡时间）；daysToExpiry 离交割还有几天；
              atmIv＝这个到期日里最接近平值的 call 的隐含波动率（年化 %）；
              otmSkew＝虚值 5%~8% 的 call IV 均值 − 虚值 5%~8% 的 put IV 均值（正＝call 更贵，0＝两边一样），是按虚值幅度取的档，不是 25 delta；
              哪一边没有这个幅度的档位时没有这个字段。各到期日取的都是虚值 5%~8% 的档，离到期越远这一档离平值相对越近，
              不同到期日的 otmSkew 之间不能直接比""",
          en = """
            Get option implied-volatility context for a crypto symbol from Deribit.
            Coverage: BTC/ETH have the DVOL index plus ATM IV; SOL/XRP have ATM IV only (USDC-settled options,
            no DVOL); any other symbol has no options on Deribit and comes back available:false with a reason
            saying so; a symbol that has options but for which nothing was fetched this time comes back
            available:false with a reason saying that.
            - asOf: when this option data was collected (UTC+8; collected together with market_snapshot's, cached for up to a minute)
            - dvolIndex: Deribit's 30-day implied volatility index (annualized %) now; dvolIndex24hAgo = its
              value at the top of the hour 24 hours ago; both present only for BTC/ETH
            - expiries: every expiry more than a day away, nearest first, one row each. The field is absent
              when the option book was not fetched this time (or the price was not, so the strike nearest the
              money cannot be told); an empty array means it was fetched but no expiry has enough contracts.
              expiry = settlement time (UTC+8); daysToExpiry = days left until then;
              atmIv = mark IV of the call nearest the money in that expiry, annualized %;
              otmSkew = avg IV of calls 5-8% OTM minus avg IV of puts 5-8% OTM (positive = calls richer, 0 =
              the same on both sides), picked by moneyness, not 25-delta; the field is absent when either
              side has no strike in that 5-8% band. Every expiry uses the same 5-8% OTM strikes, which sit
              relatively closer to the money the further away the expiry is, so otmSkew is not directly
              comparable between expiries""")
    public String optionIv(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol) {
        MarketAssembly a = dataService.assemble(symbol);
        if (!a.available()) {
            return unavailableJson(a);
        }
        FeatureSnapshot s = a.snapshot();
        if (!DeribitClient.supports(DeribitClient.coinOf(s.symbol()))) {
            return errorJson("no options on Deribit for " + s.symbol());
        }
        String book = (String) a.rawData().get("option_book_summary");
        if (s.dvolIndex() <= 0 && book == null) {
            return errorJson("option data was not fetched this time for " + s.symbol());
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("symbol", s.symbol());
        // 期权簿随整份快照一起取的，这是取数的时刻
        Instant now = a.assembledAt();
        out.put("asOf", SGT.format(now.toEpochMilli()));
        // 没有 DVOL 的币（SOL/XRP）不出这两个字段，0 不是读数
        if (s.dvolIndex() > 0) {
            out.put("dvolIndex", s.dvolIndex());
        }
        if (s.dvol24hAgo() > 0) {
            out.put("dvolIndex24hAgo", s.dvol24hAgo());
        }
        // 期权簿没取到、或没取到现价认不出哪档是平值：不出 expiries，DVOL 照给
        BigDecimal lastPrice = s.lastPrice();
        if (book != null && lastPrice != null && lastPrice.signum() > 0) {
            // 各到期日的读数，近的在前；一天内交割的不出
            ArrayNode expiries = out.putArray("expiries");
            for (DeribitOptionBook.ExpiryIv e : DeribitOptionBook.parse(book)
                    .expiryIvs(lastPrice.doubleValue(), now.plus(Duration.ofDays(1)))) {
                ObjectNode row = expiries.addObject();
                row.put("expiry", SGT.format(e.settlesAt().toEpochMilli()));
                row.put("daysToExpiry", round(Duration.between(now, e.settlesAt()).toMinutes() / 1440.0, 1));
                row.put("atmIv", round(e.atmIv(), 1));
                // 哪一边没有虚值档位算不出的不出这个字段；两边一样贵的 0 照给
                if (e.otmSkew() != null) {
                    row.put("otmSkew", round(e.otmSkew(), 2));
                }
            }
        }
        return MAPPER.writeValueAsString(out);
    }

    private static BigDecimal round(double v, int scale) {
        return BigDecimal.valueOf(v).setScale(scale, RoundingMode.HALF_UP);
    }

    @Tool(name = "funding_history")
    @Text(zh = """
            获取永续合约最近的资金费率历史（history：最近 30 次已经结算的费率；结算间隔各合约不同，多数 8 小时，也有 4 小时、1 小时的），
            外加下次结算时间 nextFundingTime、lastFundingRate 与标记价 markPrice，markPriceTime 是这个标记价的时刻（取不到新的时会给最多 15 分钟前的那份）。
            lastFundingRate 是下一次结算的预估费率（字段名是 Binance 原样的），结算前会变，以结算时为准；它不是 history 里已经结算的那种费率。
            时刻都是新加坡时间。费率是原始小数、按每期计：0.0001＝0.01%。
            费率为正是多头付给空头，为负反过来。""",
          en = """
            Get recent funding rate history (`history`: the last 30 settled rates; the interval is per
            contract, 8h for most, 4h or 1h for some) plus nextFundingTime, lastFundingRate and the mark price
            for a crypto perpetual symbol; markPriceTime is when that mark price was taken (when a fresh one
            can't be fetched, the one from up to 15 minutes ago is given). lastFundingRate is the estimated
            rate of the next settlement (the field name is Binance's own); it keeps changing until the
            settlement and the settled value is the one that counts; it is not a settled rate like the ones
            in `history`. Times are UTC+8. Rates are raw decimals per settlement: 0.0001 = 0.01%. A positive
            rate means longs pay shorts, a negative one the reverse.""")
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
            合约盘口，三帧并排：60 分钟前、15 分钟前、现在。每一帧是那一刻的盘口，按一个价格单位归并后的买卖盘，
            每边从它自己那一刻的最优价往外最多 10 行。只有平台上有的合约币能查，别的币回不可用；现在这一帧超过 2 秒没更新也回不可用。
            - step：这次用的价格单位，三帧用同一个；steps：这个币可选的单位（最小价位的 1、10、100、1000 倍）。
              不传 step 时用让现价留 3 位有效数字的那个（几万的币是 100，几百的是 1）
            - frames：三帧，早的在前。每一帧里：
              - minutesAgo：要的是多少分钟前的（60、15、0）；at：这一帧实际的时刻（新加坡时间）。前两帧取自平台每分钟存一次的盘口，
                取离那一刻最近的一份，at 跟整 60、15 分钟前最多差一分半
              - available 是 false：平台没有那一刻附近的盘口可给（那时没在存，或盘口断着、刚重连），这一帧没有别的项
              - bestBid / bestAsk：那一刻没归并过的买一价、卖一价
              - bids / asks：每行 [价格, 数量]，数量是币数，是落在这一格里的挂单加起来的。买盘的价格是这一格的下沿，
                卖盘的是上沿；每边第一行只算到最优价为止，不是整格；没有挂单的格不列
              - farLevelsSince：这一帧里最优 20 档以外的挂单是从这个时刻（新加坡时间）起一笔笔变动攒出来的，这之后没变动过的挂单不在里面，
                所以离最优价远的行可能比实际少，这个时刻离这一帧越近越明显；没有这一项时这一帧只有最优 20 档
            挂单随时可以撤改，每一帧只是那一刻的样子，两帧之间发生过什么不在里面。""",
          en = """
            The futures order book of a perpetual symbol as three frames side by side: 60 minutes ago, 15 minutes
            ago and now. Each frame is the book as it was at that moment, merged by one price step: up to 10 rows
            per side, from that frame's own best price outward. Only the perpetuals listed on this platform have
            one; any other symbol comes back unavailable, and so does a book whose latest frame has not been
            updated for 2 seconds.
            - step: the price step used, the same for all three frames; steps: the steps available for this symbol
              (its tick size times 1, 10, 100, 1000). Without step, the one that keeps 3 significant digits of the
              current price is used (100 for a price in the tens of thousands, 1 for a price in the hundreds)
            - frames: the three frames, earliest first. In each frame:
              - minutesAgo: which moment was asked for (60, 15, 0); at: when this frame was actually taken (UTC+8).
                The two earlier frames come from the copies of the book the platform saves once a minute, taking the
                one nearest to that moment, so `at` can differ from the exact 60 or 15 minutes by up to a minute
                and a half
              - available false: the platform has no book to give near that moment (it was not saving one then, or
                the book was disconnected or had just reconnected); such a frame has no other fields
              - bestBid / bestAsk: the unmerged best bid and best ask at that moment
              - bids / asks: rows of [price, quantity], quantity in coins, summed over the resting orders that fall
                in the row. A bid row's price is the lower edge of its range, an ask row's the upper edge; the first
                row of each side only reaches as far as the best price, not a full range; a range with no resting
                orders has no row
              - farLevelsSince: in this frame, orders beyond the best 20 levels are collected from order book updates
                since this time (UTC+8); an order unchanged since then is not included, so rows far from the best
                price can show less than is resting there, the more so the closer this time is to the frame. When
                the field is absent the frame has only the best 20 levels
            Resting orders can be cancelled or changed at any moment; each frame is only what the book looked like
            at that moment, and what happened between two frames is not in it.""")
    public String orderbookDepth(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                                 @ToolParam(required = false, description = """
                                         Price step the book is merged by: one of the steps the reply lists for the symbol
                                         (its tick size times 1, 10, 100, 1000). Default: the step that keeps 3 significant
                                         digits of the price, e.g. 100 for a price in the tens of thousands""")
                                 BigDecimal step) {
        DepthStreamCache.Snapshot now = dataService.orderbook(symbol);
        if (now == null) {
            return errorJson("orderbook unavailable");
        }
        JsonNode book = MAPPER.readTree(now.json());
        JsonNode ladders = book.get("ladders");
        List<BigDecimal> steps = new ArrayList<>();
        ladders.forEach(ladder -> steps.add(stepOf(ladder)));
        JsonNode ladder = step == null ? defaultLadder(ladders, book.get("bid").decimalValue()) : ladderAt(ladders, step);
        if (ladder == null) {
            return errorJson("step " + step.toPlainString() + " not available for " + symbol + ", available: "
                    + steps.stream().map(BigDecimal::toPlainString).toList());
        }
        BigDecimal used = stepOf(ladder);
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("step", used);
        ArrayNode available = out.putArray("steps");
        steps.forEach(available::add);
        // 三帧用同一个价格单位，早的在前；前两帧从现在这一帧的时刻往回数
        ArrayNode frames = out.putArray("frames");
        for (int minutesAgo : ORDERBOOK_EARLIER_MINUTES) {
            frames.add(orderbookFrame(minutesAgo, dataService.orderbookAt(symbol, now.atMs() - minutesAgo * 60_000L), used));
        }
        frames.add(orderbookFrame(0, now, used));
        return MAPPER.writeValueAsString(out);
    }

    /**
     * 盘口的一帧：这一帧的时刻、没归并过的买一卖一、按 step 归并的买卖盘。
     * 那一刻没存到盘口，或者存的那份里没有这个价格单位（最小价位是 feed 猜的，刚连上时可能猜大），只标 available:false
     */
    private static ObjectNode orderbookFrame(int minutesAgo, DepthStreamCache.Snapshot snapshot, BigDecimal step) {
        ObjectNode frame = MAPPER.createObjectNode().put("minutesAgo", minutesAgo);
        JsonNode book = snapshot == null ? null : MAPPER.readTree(snapshot.json());
        JsonNode ladder = book == null ? null : ladderAt(book.get("ladders"), step);
        if (ladder == null) {
            return frame.put("available", false);
        }
        frame.put("at", SGT.format(snapshot.atMs()));
        frame.put("bestBid", book.get("bid").decimalValue());
        frame.put("bestAsk", book.get("ask").decimalValue());
        frame.set("bids", ladder.get("b"));
        frame.set("asks", ladder.get("a"));
        // 20 档以外是 feed 从这个时刻起一档档攒的；那一帧的时候还没开始攒就没有这一项
        long farSince = book.get("since").asLong();
        if (farSince > 0) {
            frame.put("farLevelsSince", SGT.format(farSince));
        }
        return frame;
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
