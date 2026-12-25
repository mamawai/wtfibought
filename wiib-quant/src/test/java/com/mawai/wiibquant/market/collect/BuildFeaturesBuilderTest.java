package com.mawai.wiibquant.market.collect;

import com.mawai.wiibcommon.enums.KlineInterval;
import com.mawai.wiibquant.market.domain.FeatureSnapshot;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

/**
 * BuildFeaturesBuilder 纯解析函数的行为锚定：这些函数直接吃 Binance/alternative.me 原始 JSON，
 * 上游字段变更/脏数据时靠这里第一时间红。
 */
class BuildFeaturesBuilderTest {

    /** 2026-11-10 12:00:00 新加坡时间 */
    private static final long NOON = 1794283200000L;
    private static final long MINUTE = 60_000L;
    private static final long HOUR = 3_600_000L;

    // ---- buildFeatures: 空输入的输出形状 ----

    /** 什么都没取到：形状照旧，缺的打质量标记，恐贪指数是空的，不拿 0 冒充 */
    @Test
    void emptyRawDataKeepsOutputShape() {
        BuildFeaturesBuilder builder = new BuildFeaturesBuilder(KlineInterval.M1);

        Map<String, Object> result = builder.buildFeatures("BTCUSDT", Map.of("kline_map", Map.of("BTCUSDT", Map.of())));

        assertThat(result).containsKeys("feature_snapshot", "price_change_map", "readings");
        FeatureSnapshot snapshot = (FeatureSnapshot) result.get("feature_snapshot");
        assertThat(snapshot.symbol()).isEqualTo("BTCUSDT");
        assertThat(snapshot.qualityFlags())
                .contains("NO_INDICATORS", "NO_PRICE", "PARTIAL_KLINE_DATA", "NO_PREMIUM_INDEX", "NO_FEAR_GREED");
        assertThat(snapshot.fearGreedIndex()).isNull();
    }

    // ---- price_change: 窗口起点 ----

    /**
     * 末根还在走：1h 的起点是最后一根已收盘的再往回数 60 根的收盘（正好一小时前那一刻的价），
     * 不是连在走的那根一起往回数 60 根（那样只回看了 59 分钟多）
     */
    @Test
    void priceChangeStartsAFullWindowBeforeTheLastClosedBar() {
        BuildFeaturesBuilder builder = new BuildFeaturesBuilder(KlineInterval.M1);
        builder.nowMs = () -> NOON + 30_000;
        // 120 根 1m，第 i 根收盘价 100+i：末根 12:00 开盘还在走（219），最后一根已收盘的是 11:59 那根（218），
        // 再往回数 60 根是 11:00:00 收盘的那根（158），往回数 5 根是 11:55:00 收盘的那根（213）
        StringBuilder klines = new StringBuilder("[");
        for (int i = 0; i < 120; i++) {
            long open = NOON - (119 - i) * MINUTE;
            int close = 100 + i;
            klines.append(i == 0 ? "" : ",").append("[%d,\"%d\",\"%d\",\"%d\",\"%d\",\"10\",%d,\"1\",1,\"5\",\"1\",\"0\"]"
                    .formatted(open, close, close + 1, close - 1, close, open + MINUTE - 1));
        }
        klines.append(']');

        Map<String, Object> result = builder.buildFeatures("BTCUSDT",
                Map.of("kline_map", Map.of("BTCUSDT", Map.of("1m", klines.toString()))));

        assertThat(result.get("price_change_map")).hasToString("{5m=2.82, 15m=7.88, 30m=16.49, 1h=38.61}");
    }

    // ---- 爆仓流断没断 ----

    /** 爆仓流超过 3 分钟没来消息打 STALE_FORCE_ORDER，3 分钟内的不打 */
    @Test
    void staleForceOrderStreamIsFlagged() {
        BuildFeaturesBuilder builder = new BuildFeaturesBuilder(KlineInterval.M1);
        builder.nowMs = () -> NOON;

        assertThat(flags(builder, NOON - 3 * MINUTE - 1)).contains("STALE_FORCE_ORDER");
        assertThat(flags(builder, NOON - 3 * MINUTE)).doesNotContain("STALE_FORCE_ORDER");
    }

    private static List<String> flags(BuildFeaturesBuilder builder, long streamLastMessageMs) {
        Map<String, Object> raw = Map.of("kline_map", Map.of("BTCUSDT", Map.of()), "force_orders_map",
                Map.of("BTCUSDT", "{\"streamLastMessageMs\":" + streamLastMessageMs + ",\"windows\":{}}"));
        return ((FeatureSnapshot) builder.buildFeatures("BTCUSDT", raw).get("feature_snapshot")).qualityFlags();
    }

    // ---- calcFearGreed ----

    @Test
    void fearGreedParsesAlternativeMePayload() {
        assertThat(BuildFeaturesBuilder.calcFearGreed("{\"data\":[{\"value\":73}]}")).isEqualTo(73);
        assertThat(BuildFeaturesBuilder.calcFearGreed("{}")).isNull();
        assertThat(BuildFeaturesBuilder.calcFearGreed(null)).isNull();
    }

    // ---- parseDvol ----

    /** 现在的值是末根的收盘；24 小时前的值是那一刻（11-09 12:30）所在那根小时线的开盘；线够不到 24 小时前就只有现在的值 */
    @Test
    void dvolGivesLatestCloseAndTheOpenOfTheCandleADayAgo() {
        long now = NOON + 30 * MINUTE;
        String candles = "[" + (NOON - 25 * HOUR) + ",50,51,49,50.5],[" + (NOON - 24 * HOUR) + ",51,52,50,51.5],["
                + (NOON - 23 * HOUR) + ",52,53,51,52.5],[" + NOON + ",60,61,59,60.5]";

        assertThat(BuildFeaturesBuilder.parseDvol("{\"result\":{\"data\":[" + candles + "]}}", now)).containsExactly(60.5, 51);
        assertThat(BuildFeaturesBuilder.parseDvol("{\"result\":{\"data\":[[" + NOON + ",60,61,59,60.5]]}}", now))
                .containsExactly(60.5, 0);
    }

    // ---- parseOptionIv: 距交割不足一天的到期日不参与 ----

    /** 一个到期日四档：三档 call + 一档平值 put，平值 call 的 IV 取 atmIv */
    private static String expiryRows(String expiry, double atmIv) {
        return String.join(",",
                "{\"instrument_name\":\"BTC-" + expiry + "-80000-C\",\"mark_iv\":60,\"underlying_price\":85700}",
                "{\"instrument_name\":\"BTC-" + expiry + "-85500-C\",\"mark_iv\":" + atmIv + ",\"underlying_price\":85700}",
                "{\"instrument_name\":\"BTC-" + expiry + "-90000-C\",\"mark_iv\":45,\"underlying_price\":85700}",
                "{\"instrument_name\":\"BTC-" + expiry + "-85500-P\",\"mark_iv\":" + atmIv + ",\"underlying_price\":85700}");
    }

    @Test
    void optionIvSkipsExpiriesSettlingWithinADay() {
        String book = "{\"result\":[" + String.join(",",
                expiryRows("22SEP26", 32), expiryRows("23SEP26", 35), expiryRows("24SEP26", 37)) + "]}";

        // 09-22 01:30 UTC：22日 08:00 交割只剩 6.5 小时，跳过；近月=23日，次近月=24日
        BuildFeaturesBuilder.OptionIv iv = BuildFeaturesBuilder.parseOptionIv(book, new BigDecimal("85700"),
                Instant.parse("2026-09-22T01:30:00Z"));

        assertThat(iv.atmIv()).isEqualTo(35);
        assertThat(iv.termSlope()).isEqualTo(2, offset(1e-9));
        // 没有虚值 5%~8% 的 put：偏斜是没有，不是 0
        assertThat(iv.skew25d()).isNull();
    }

    @Test
    void optionIvEmptyWhenEveryExpirySettlesWithinADay() {
        String book = "{\"result\":[" + expiryRows("22SEP26", 32) + "]}";

        assertThat(BuildFeaturesBuilder.parseOptionIv(book, new BigDecimal("85700"),
                Instant.parse("2026-09-22T01:30:00Z"))).isEqualTo(BuildFeaturesBuilder.OptionIv.EMPTY);
    }
}
