package com.mawai.wiibagent.toolkit;
import com.mawai.wiibquant.market.service.MarketAssembly;

import com.mawai.wiibquant.market.domain.FeatureSnapshot;

import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/** 测试共用的 MarketAssembly 造件：record 无法可靠 mock（accessor 直通），统一真实构造。 */
final class TestAssemblies {

    private TestAssemblies() {
    }

    /** 可用 assembly：BTCUSDT、现价 65000、恐贪 72、DVOL 52.0（24 小时前 50.4），没带期权簿；快照自带一个质量标记 NO_TOP_TRADER */
    static MarketAssembly available() {
        return build("BTCUSDT", new BigDecimal("65000"), 72, 52.0, null, Instant.now());
    }

    /** 恐贪指数没取到的版本 */
    static MarketAssembly withoutFearGreed() {
        return build("BTCUSDT", new BigDecimal("65000"), null, 52.0, null, Instant.now());
    }

    /**
     * 期权面可调的版本：哪个币、现价（null＝快照没取到）、DVOL（0＝没有，有的话 24 小时前是 50.4）、
     * 期权簿原文（null＝这次没取到）、这份数据是什么时候取的
     */
    static MarketAssembly options(String symbol, BigDecimal lastPrice, double dvolIndex, String optionBook, Instant assembledAt) {
        return build(symbol, lastPrice, 72, dvolIndex, optionBook, assembledAt);
    }

    private static MarketAssembly build(String symbol, BigDecimal lastPrice, Integer fearGreed, double dvolIndex,
                                        String optionBook, Instant assembledAt) {
        FeatureSnapshot s = new FeatureSnapshot(
                symbol, LocalDateTime.now(), lastPrice,
                null, null,
                fearGreed, new BigDecimal("350"),
                dvolIndex, dvolIndex > 0 ? 50.4 : 0, 48.0, -0.05, 0.02, List.of("NO_TOP_TRADER"));
        // 原始读数放两段，够看工具把它们原样并进输出
        ObjectNode readings = MAPPER.createObjectNode();
        readings.putObject("accountLongShort").put("ratio", new BigDecimal("1.13"));
        readings.putObject("liquidations").putObject("last30m").put("longUsd", 562).put("shortUsd", 99).put("count", 4);
        return new MarketAssembly(symbol, true,
                optionBook == null ? Map.of() : Map.of("option_book_summary", optionBook),
                Map.of("price_change_map", Map.of("24h", "+2.3%"), "readings", readings),
                s, assembledAt);
    }
}
