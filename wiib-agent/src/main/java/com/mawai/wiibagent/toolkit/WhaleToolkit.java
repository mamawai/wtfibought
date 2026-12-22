package com.mawai.wiibagent.toolkit;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibquant.whale.WhaleQueryService;
import com.mawai.wiibquant.whale.WhaleQueryService.CoinDetail;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.Locale;
import java.util.stream.StreamSupport;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * Hyperliquid 大户持仓工具（chat 主 agent 和 trader 唤醒都挂）：地址池在一个币上的大额杠杆仓位，多空两边的成本与强平分布。
 * 取的是 Coin 页那份最新快照（{@link WhaleQueryService#coin}），分桶只给名义最大的几桶，强平桶只在现价附近挑。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WhaleToolkit {

    /** 成本 / 强平分桶每边各取名义最大的几桶 */
    static final int TOP_BUCKETS = 5;
    /** 强平分桶默认只在现价上下这么远以内挑（现价的百分之几） */
    static final int DEFAULT_LIQ_RANGE_PCT = 15;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);

    private final WhaleQueryService whales;

    @Tool(name = "whale_positions")
    @Text(zh = """
            Hyperliquid 大户持仓（只有 BTC / ETH / SOL / XRP / DOGE）：每天认证一次的地址池（账户净值 ≥100 万美元，
            或在这五个币上持有名义 ≥10 万美元的仓位；持仓不超过 10 个、不含 vault，最多 1000 个地址；poolSize 是池内地址数）在这个币上的大额杠杆永续仓位，每 10 分钟一轮快照
            （observedAt，新加坡时间）。只算 ≥10 万美元的仓位。是 Hyperliquid 链上数据，不是 Binance。
            - price：快照时的 Hyperliquid 标记价
            - long / short：count 该方向地址数；notional 仓位名义合计（美元）；wavgEntry 按数量加权的开仓均价；
              medianEntry 各地址开仓价的中位数；top1Share 最大一户占该方向名义的比例；upnl 浮动盈亏合计（美元）。
              count=0 是没人持该方向，其余字段这时不出现
            - liqAbove / liqBelow：现价上方 5% 内的空头强平名义 / 下方 5% 内的多头强平名义，和名义最大那一桶的价位；
              5% 内没有这个字段就不出现
            - hlOpenInterest：Hyperliquid 全市场该币持仓量（美元）；coverage 是池内名义除以它，分两边
            - entryClusters / liqClusters：按开仓价 / 按强平价分桶，每边各给名义最大的 5 桶（bucketWidth 是现价的
              0.25% / 0.5%，price 是桶下界，distancePct 是它离现价百分之几、负数在现价下方）。均价会把双峰抹平，看桶才看得出成本分布。
              liqClusters 只在现价上下 liqRangePct% 以内挑（默认 15，可传 1~100，用的值在 rangePct 里）；entryClusters 不限远近
            样本小、鲸鱼主导（看 count、top1Share、coverage），场外对冲看不到。""",
          en = """
            Hyperliquid whale positions for a crypto symbol (BTC / ETH / SOL / XRP / DOGE only): the large
            leveraged perp positions of a daily-qualified address pool (accounts worth >= $1M, or holding a
            position of >= $100k notional in one of these five coins; at most 10 positions, no vaults, up to 1000
            addresses; poolSize = addresses in the pool), snapshotted every 10 minutes (observedAt, UTC+8).
            Only positions >= $100k count. On-chain Hyperliquid data, not Binance.
            - price: Hyperliquid mark price at the snapshot
            - long / short: count = addresses on that side; notional = total position value USD; wavgEntry =
              size-weighted average entry; medianEntry = median entry across addresses; top1Share = the largest
              address's share of that side's notional; upnl = total unrealized PnL USD. count=0 = nobody on that
              side, and the other fields are then absent
            - liqAbove / liqBelow: short (above price) / long (below price) liquidation notional within 5% of
              price, and the bucket price where it peaks; absent = nothing within 5%
            - hlOpenInterest: Hyperliquid whole-market open interest of the coin, USD; coverage = pool notional
              divided by it, per side
            - entryClusters / liqClusters: per side, the 5 price buckets holding the most notional by entry
              price / by liquidation price (bucketWidth = 0.25% / 0.5% of price, price = bucket lower bound,
              distancePct = how far it is from the current price in %, negative = below); an average hides a
              two-peaked cost base, the clusters show it. liqClusters is picked only within liqRangePct% of the
              current price on each side (default 15, pass 1-100; the value used is in rangePct); entryClusters
              has no distance limit
            The sample is small and whale-dominated (read count, top1Share, coverage) and off-platform hedges
            are invisible.""")
    public String whalePositions(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                                 @ToolParam(required = false, description = """
                                         How far from the current price liqClusters reaches, in percent of price on each side
                                         (1-100, default 15); its largest buckets are picked within that range""")
                                 Integer liqRangePct) {
        String coin = symbol.strip().toUpperCase(Locale.ROOT).replaceFirst("USDT$", "");
        CoinDetail d = whales.coin(coin);
        if (d == null) {
            log.info("[WhaleTool] whale_positions {} 无快照", coin);
            ObjectNode out = MAPPER.createObjectNode();
            out.put("available", false);
            out.put("reason", "no whale snapshot for " + coin + " (tracked: BTC / ETH / SOL / XRP / DOGE)");
            return MAPPER.writeValueAsString(out);
        }
        ObjectNode out = MAPPER.createObjectNode();
        out.put("available", true);
        out.put("observedAt", SGT.format(d.observedAt()));
        out.put("poolSize", d.poolSize());
        out.setAll((ObjectNode) MAPPER.valueToTree(d.view()));
        BigDecimal price = d.view().price();
        // 成本桶不限远近：深套在哪本身就是要看的；强平桶离得太远的没用，只在现价附近挑
        out.set("entryClusters", clusters(MAPPER.readTree(d.entryBuckets()), price, null));
        out.set("liqClusters", clusters(MAPPER.readTree(d.liqBuckets()), price,
                liqRangePct == null ? DEFAULT_LIQ_RANGE_PCT : Math.clamp(liqRangePct, 1, 100)));
        log.info("[WhaleTool] whale_positions {} 多 {} 空 {}", coin, d.view().longSide().count(), d.view().shortSide().count());
        return MAPPER.writeValueAsString(out);
    }

    /**
     * 桶 JSON {"width":w,"buckets":[[下界,多头名义,空头名义],...]} → 两边各取名义最大的几桶。
     *
     * @param rangePct 只在现价上下这么远以内挑（现价的百分之几）；null 不限
     */
    private static ObjectNode clusters(JsonNode bucketJson, BigDecimal price, Integer rangePct) {
        ObjectNode o = MAPPER.createObjectNode();
        o.put("bucketWidth", bucketJson.path("width").asDecimal(null));
        if (rangePct != null) {
            o.put("rangePct", rangePct);
        }
        o.set("long", top(bucketJson.get("buckets"), 1, price, rangePct));
        o.set("short", top(bucketJson.get("buckets"), 2, price, rangePct));
        return o;
    }

    private static ArrayNode top(JsonNode buckets, int col, BigDecimal price, Integer rangePct) {
        ArrayNode arr = MAPPER.createArrayNode();
        StreamSupport.stream(buckets.spliterator(), false)
                .filter(b -> b.get(col).asDecimal(null).signum() > 0)
                .filter(b -> rangePct == null
                        || distancePct(b.get(0).asDecimal(null), price).abs().compareTo(BigDecimal.valueOf(rangePct)) <= 0)
                .sorted(Comparator.comparing((JsonNode b) -> b.get(col).asDecimal(null)).reversed())
                .limit(TOP_BUCKETS)
                .forEach(b -> arr.addObject()
                        .put("price", b.get(0).asDecimal(null))
                        .put("notional", b.get(col).asDecimal(null))
                        .put("distancePct", distancePct(b.get(0).asDecimal(null), price)));
        return arr;
    }

    /** 桶下界离现价百分之几，负数在现价下方 */
    private static BigDecimal distancePct(BigDecimal bucketPrice, BigDecimal price) {
        return bucketPrice.subtract(price).multiply(HUNDRED).divide(price, 2, RoundingMode.HALF_UP);
    }
}
