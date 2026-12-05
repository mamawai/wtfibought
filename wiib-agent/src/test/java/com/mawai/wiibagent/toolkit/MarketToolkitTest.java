package com.mawai.wiibagent.toolkit;
import com.mawai.wiibquant.market.service.MarketAssembly;
import com.mawai.wiibquant.market.service.MarketDataService;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class MarketToolkitTest {

    private final MarketDataService dataService = mock(MarketDataService.class);
    private final MarketToolkit toolkit = new MarketToolkit(dataService);

    /** 共用造件见 TestAssemblies（record 无法可靠 mock，统一真实构造）。 */
    private MarketAssembly assemblyWithSnapshot() {
        return TestAssemblies.available();
    }

    /** 原始读数原样并进输出，带取数时刻；打分字段和 regime 标签不再出现 */
    @Test
    void marketSnapshotOutputsRawReadings() {
        when(dataService.assemble("BTCUSDT")).thenReturn(assemblyWithSnapshot());

        String json = toolkit.marketSnapshot("BTCUSDT");

        assertThat(json).contains("65000").contains("\"asOf\":\"").contains("fearGreed").contains("price_change")
                .contains("\"accountLongShort\":{\"ratio\":1.13}")
                .contains("\"liquidations\":{\"last30m\":{\"longUsd\":562,\"shortUsd\":99,\"count\":4}}")
                .doesNotContain("lsrExtreme").doesNotContain("liquidationPressure").doesNotContain("regime");
    }

    /** 一个到期日四档（现价 65000）：平值 call 和 put、虚值 6% 多的 call 和 put 各一档 */
    private static String expiryRows(String expiry, double atmIv, double otmCallIv, double otmPutIv) {
        return String.join(",",
                "{\"instrument_name\":\"BTC-" + expiry + "-65000-C\",\"mark_iv\":" + atmIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-65000-P\",\"mark_iv\":" + atmIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-69000-C\",\"mark_iv\":" + otmCallIv + ",\"underlying_price\":65000}",
                "{\"instrument_name\":\"BTC-" + expiry + "-61000-P\",\"mark_iv\":" + otmPutIv + ",\"underlying_price\":65000}");
    }

    /** 按到期日一行行给：交割时刻（新加坡时间）、还剩几天、平值 IV、虚值价差；一天内交割的不出 */
    @Test
    void optionIvListsEachExpiry() {
        String book = "{\"result\":[" + String.join(",", expiryRows("22SEP26", 40, 41, 42),
                expiryRows("23SEP26", 48.04, 50, 60.126), expiryRows("30SEP26", 55, 54, 58)) + "]}";
        // 09-21 20:00 UTC：22 日 08:00 交割只剩 12 小时，不出；23 日还剩 1.5 天，30 日还剩 8.5 天
        when(dataService.assemble("BTCUSDT")).thenReturn(
                TestAssemblies.withOptionBook(52.0, 48.0, book, Instant.parse("2026-09-21T20:00:00Z")));

        JsonNode out = MAPPER.readTree(toolkit.optionIv("BTCUSDT"));

        assertThat(out.get("dvolIndex").asDouble()).isEqualTo(52.0);
        assertThat(out.has("ivSummary")).isFalse();
        assertThat(out.get("expiries")).hasSize(2);
        assertThat(out.get("expiries").get(0).toString()).isEqualTo(
                "{\"expiry\":\"2026-09-23 16:00\",\"daysToExpiry\":1.5,\"atmIv\":48.0,\"otmSkew\":-10.13}");
        assertThat(out.get("expiries").get(1).toString()).isEqualTo(
                "{\"expiry\":\"2026-09-30 16:00\",\"daysToExpiry\":8.5,\"atmIv\":55.0,\"otmSkew\":-4.00}");
    }

    /** 快照没取到现价：认不出哪档是平值，到期日不出，DVOL 照给，不整个报失败 */
    @Test
    void optionIvWithoutLastPriceStillGivesDvol() {
        String book = "{\"result\":[" + expiryRows("30SEP26", 55, 54, 58) + "]}";
        when(dataService.assemble("BTCUSDT")).thenReturn(TestAssemblies.withoutLastPrice(52.0, book));

        String json = toolkit.optionIv("BTCUSDT");

        assertThat(json).contains("\"dvolIndex\":52.0").contains("\"expiries\":[]");
    }

    /** SOL/XRP 只有期权簿没有 DVOL：不许出 dvolIndex:0 让模型当成读数；没有期权的币到期日是空的 */
    @Test
    void optionIvWithoutDvolOmitsIt() {
        when(dataService.assemble("SOLUSDT")).thenReturn(TestAssemblies.withIv(0, 78.2));

        String json = toolkit.optionIv("SOLUSDT");

        assertThat(json).doesNotContain("dvolIndex").contains("\"expiries\":[]");
    }

    @Test
    void unavailableAssemblyDegradesGracefully() {
        when(dataService.assemble("BTCUSDT")).thenReturn(MarketAssembly.unavailable("BTCUSDT", Map.of()));

        assertThat(toolkit.marketSnapshot("BTCUSDT")).contains("\"available\":false");
        assertThat(toolkit.optionIv("BTCUSDT")).contains("\"available\":false");
    }

    /** 取数失败必须给模型一个结构完整的 available:false，而不是半截 JSON 或异常字符串 */
    @Test
    void 资金费取数失败返回不可用JSON() {
        when(dataService.fundingHistory("BTCUSDT")).thenReturn(null);

        String json = toolkit.fundingHistory("BTCUSDT");

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"funding data unavailable\"}");
    }

    /** 熔断期两边都只剩过期缓存时工具仍要能正常作答——这是本次改动要救的那条路，也是三个契约字段的锁 */
    @Test
    void 历史与资金费上下文都在时输出完整() {
        // 2025-09-04 16:00 / 2025-09-05 00:00 新加坡时间
        when(dataService.fundingHistory("BTCUSDT"))
                .thenReturn("[{\"fundingTime\":1756972800000,\"fundingRate\":\"0.0001\"}]");
        when(dataService.premiumIndex("BTCUSDT"))
                .thenReturn("{\"nextFundingTime\":1757001600000,\"lastFundingRate\":\"0.0002\",\"markPrice\":\"100\"}");

        String json = toolkit.fundingHistory("BTCUSDT");

        // 三个字段的名字和取值都钉住：数据源刚被换掉，换错了模型是看不出来的；时刻给的是新加坡时间
        assertThat(json).contains("\"available\":true")
                .contains("\"time\":\"2025-09-04 16:00\"")
                .contains("\"nextFundingTime\":\"2025-09-05 00:00\"")
                .contains("\"lastFundingRate\":\"0.0002\"")
                .contains("\"markPrice\":\"100\"");
    }

    /** 资金费上下文取不到时也要给结构完整的不可用，而不是让 NPE 冒成一句 Java 异常喂给模型 */
    @Test
    void 资金费上下文取不到时返回不可用JSON() {
        when(dataService.fundingHistory("BTCUSDT")).thenReturn("[]");
        when(dataService.premiumIndex("BTCUSDT")).thenReturn(null);

        String json = toolkit.fundingHistory("BTCUSDT");

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"funding data unavailable\"}");
    }

    /** 盘口 WS 和 REST 双双落空时同理：挂限价单的 agent 必须明确知道没数据 */
    @Test
    void 盘口取数失败返回不可用JSON() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(null);

        String json = toolkit.orderbookDepth("BTCUSDT");

        assertThat(json).isEqualTo("{\"available\":false,\"reason\":\"orderbook unavailable\"}");
    }

    /** 数据源是 WS 的 top20，工具描述承诺 top10——不截档就是新造一处"描述与实际不符" */
    @Test
    void 盘口截到前十档() {
        when(dataService.orderbook("BTCUSDT")).thenReturn(depthWithLevels(20));

        JsonNode out = MAPPER.readTree(toolkit.orderbookDepth("BTCUSDT"));

        assertThat(out.get("bids")).hasSize(10);
        assertThat(out.get("asks")).hasSize(10);
        assertThat(out.get("bids").get(0).path(0).asString(null)).isEqualTo("0"); // 仍是最优档打头
    }

    private static String depthWithLevels(int levels) {
        ArrayNode bids = MAPPER.createArrayNode();
        ArrayNode asks = MAPPER.createArrayNode();
        for (int i = 0; i < levels; i++) {
            bids.addArray().add(String.valueOf(i)).add("1");
            asks.addArray().add(String.valueOf(i)).add("1");
        }
        ObjectNode book = MAPPER.createObjectNode();
        book.set("bids", bids);
        book.set("asks", asks);
        return MAPPER.writeValueAsString(book);
    }
}
