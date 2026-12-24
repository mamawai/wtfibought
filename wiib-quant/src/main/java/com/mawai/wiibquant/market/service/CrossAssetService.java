package com.mawai.wiibquant.market.service;

import com.mawai.wiibquant.external.yahoo.YahooFinanceClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.LongSupplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 跨资产快照：美股指数与期货、日经、韩国综指、恒生、美元指数、十年美债、VIX、黄金、原油的现价和涨跌，Yahoo 取数，整份一起缓存。
 * TTL 内复用；取新数据一个都没拿到时兜 15 分钟内的旧快照。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrossAssetService {

    record Instrument(String symbol, String name) {
    }

    /** 顺序就是输出顺序 */
    static final List<Instrument> INSTRUMENTS = List.of(
            new Instrument("^GSPC", "S&P 500"),
            new Instrument("^IXIC", "Nasdaq Composite"),
            new Instrument("ES=F", "S&P 500 futures"),
            new Instrument("NQ=F", "Nasdaq 100 futures"),
            new Instrument("^N225", "Nikkei 225"),
            new Instrument("^KS11", "KOSPI"),
            new Instrument("^HSI", "Hang Seng Index"),
            new Instrument("DX-Y.NYB", "US Dollar Index"),
            new Instrument("^TNX", "US 10Y Treasury yield (%)"),
            new Instrument("^VIX", "VIX"),
            new Instrument("GC=F", "Gold futures (USD/oz)"),
            new Instrument("CL=F", "WTI crude futures (USD/bbl)"));

    /**
     * changePct1h / changePct4h 相对报价时刻前 1 小时 / 4 小时那一刻的价，那一刻休市或断档的为 null；
     * changePct1d 相对昨收，changePct5d 相对 5 个交易日前的收盘。都是百分数
     */
    public record Quote(String symbol, String name, BigDecimal price, BigDecimal changePct1h, BigDecimal changePct4h,
                        BigDecimal changePct1d, BigDecimal changePct5d, long timeMs) {
    }

    private record Cached(List<Quote> quotes, long at) {
    }

    static final long TTL_MS = 60_000L;
    /** 兜旧快照的年龄上限 */
    static final long MAX_STALE_MS = 15 * 60_000L;
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final long BAR_SEC = 300;
    /** 前 N 小时那一刻往前找收盘的 5m 线，最多隔这么久；再早就算那一刻没有价 */
    private static final long NEAR_SEC = 2 * BAR_SEC;

    private final YahooFinanceClient yahoo;
    private volatile Cached cached;
    /** 可注入的墙钟，测 TTL 和兜底用 */
    LongSupplier nowMs = System::currentTimeMillis;

    /** 整份快照；取不到也没旧的可兜就空列表 */
    public List<Quote> snapshot() {
        Cached hit = cached;
        long now = nowMs.getAsLong();
        if (hit != null && now - hit.at() < TTL_MS) {
            return hit.quotes();
        }
        List<Quote> fresh = fetch();
        if (!fresh.isEmpty()) {
            cached = new Cached(fresh, now);
            return fresh;
        }
        return hit != null && now - hit.at() < MAX_STALE_MS ? hit.quotes() : List.of();
    }

    /** 几个代码一起取，拿到几个算几个 */
    private List<Quote> fetch() {
        List<CompletableFuture<String>> raws;
        // 出 try 块时全部取完
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            raws = INSTRUMENTS.stream()
                    .map(i -> CompletableFuture.supplyAsync(() -> yahoo.chart5d(i.symbol()), pool))
                    .toList();
        }
        List<Quote> out = new ArrayList<>();
        for (int n = 0; n < INSTRUMENTS.size(); n++) {
            Instrument i = INSTRUMENTS.get(n);
            String raw = raws.get(n).join();
            if (raw == null) {
                continue;
            }
            try {
                out.add(parse(i, MAPPER.readTree(raw).path("chart").path("result").path(0)));
            } catch (RuntimeException e) {
                log.warn("[CrossAsset] {} 回包解析失败: {}", i.symbol(), e.toString());
            }
        }
        return out;
    }

    /**
     * meta：regularMarketPrice 现价、regularMarketTime 报价时刻、regularMarketChangePercent 相对昨收、
     * chartPreviousClose 是 5 日窗口前一天的收盘；timestamp 和 close 是逐根 5m 线的开盘时刻、收盘价
     */
    static Quote parse(Instrument i, JsonNode result) {
        JsonNode meta = result.get("meta");
        BigDecimal price = meta.get("regularMarketPrice").asDecimal(null);
        BigDecimal prev5d = meta.get("chartPreviousClose").asDecimal(null);
        long quoteSec = meta.get("regularMarketTime").asLong();
        return new Quote(i.symbol(), i.name(), price.setScale(2, RoundingMode.HALF_UP),
                changePct(price, priceAt(result, quoteSec - 3600)), changePct(price, priceAt(result, quoteSec - 4 * 3600)),
                meta.get("regularMarketChangePercent").asDecimal(null).setScale(2, RoundingMode.HALF_UP),
                changePct(price, prev5d), quoteSec * 1000);
    }

    /** 那一刻的价：那一刻之前最后一根有收盘价的 5m 线的收盘；它收盘离那一刻太久（休市、断档）就是没有 */
    private static BigDecimal priceAt(JsonNode result, long atSec) {
        JsonNode starts = result.path("timestamp");
        JsonNode closes = result.path("indicators").path("quote").path(0).path("close");
        for (int k = starts.size() - 1; k >= 0; k--) {
            long closedAt = starts.get(k).asLong() + BAR_SEC;
            if (closedAt > atSec || closes.get(k).isNull()) {
                continue;
            }
            return atSec - closedAt > NEAR_SEC ? null : closes.get(k).asDecimal();
        }
        return null;
    }

    private static BigDecimal changePct(BigDecimal price, BigDecimal then) {
        return then == null ? null : price.subtract(then).multiply(HUNDRED).divide(then, 2, RoundingMode.HALF_UP);
    }
}
