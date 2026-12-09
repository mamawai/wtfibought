package com.mawai.wiibagent.toolkit;
import com.mawai.wiibquant.market.service.MarketAssembly;

import com.mawai.wiibquant.market.domain.FeatureSnapshot;

import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/** 测试共用的 MarketAssembly 造件：record 无法可靠 mock（accessor 直通），统一真实构造。 */
final class TestAssemblies {

    private TestAssemblies() {
    }

    /** 可用 assembly：只填工具/快照输出关心的字段，其余 0/null 由 compact constructor 兜底。 */
    static MarketAssembly available() {
        return withIv(52.0, 48.0);
    }

    /** 期权面可调的版本：dvolIndex=0 模拟 SOL/XRP 这类只有期权簿、没有 DVOL 的币 */
    static MarketAssembly withIv(double dvolIndex, double atmIv) {
        return withOptionBook(dvolIndex, atmIv, null, Instant.now());
    }

    /** 带期权簿原文的版本：option_iv 按它逐个到期日出读数，assembledAt 定这份数据是什么时候取的；现价是 65000 */
    static MarketAssembly withOptionBook(double dvolIndex, double atmIv, String optionBook, Instant assembledAt) {
        return build(new BigDecimal("65000"), dvolIndex, atmIv, optionBook, assembledAt);
    }

    /** 有期权簿、但快照没取到现价的版本 */
    static MarketAssembly withoutLastPrice(double dvolIndex, String optionBook) {
        return build(null, dvolIndex, 0, optionBook, Instant.now());
    }

    /** 没有现货价（算不出基差）、恐贪指数也没取到的版本 */
    static MarketAssembly withoutBasisAndFearGreed() {
        return build(new BigDecimal("65000"), null, null, 52.0, 48.0, null, Instant.now());
    }

    private static MarketAssembly build(BigDecimal lastPrice, double dvolIndex, double atmIv,
                                        String optionBook, Instant assembledAt) {
        return build(lastPrice, 4.2, 72, dvolIndex, atmIv, optionBook, assembledAt);
    }

    private static MarketAssembly build(BigDecimal lastPrice, Double basisBps, Integer fearGreed, double dvolIndex,
                                        double atmIv, String optionBook, Instant assembledAt) {
        FeatureSnapshot s = new FeatureSnapshot(
                "BTCUSDT", LocalDateTime.now(), lastPrice,
                null, null, basisBps,
                fearGreed, new BigDecimal("350"),
                dvolIndex, atmIv, -0.05, 0.02, null);
        // 原始读数放三段，够看工具把它们原样并进输出
        ObjectNode readings = MAPPER.createObjectNode();
        readings.putObject("accountLongShort").put("ratio", new BigDecimal("1.13"));
        readings.putObject("liquidations").putObject("last30m").put("longUsd", 562).put("shortUsd", 99).put("count", 4);
        readings.putObject("trades").put("windowSeconds", 180).put("takerBuyUsd", 1_000_000).put("largeThresholdUsd", 50_000);
        return new MarketAssembly("BTCUSDT", true,
                optionBook == null ? Map.of() : Map.of("option_book_summary", optionBook),
                Map.of("price_change_map", Map.of("24h", "+2.3%"), "readings", readings),
                s, assembledAt);
    }
}
