package com.mawai.wiibquant.market.service;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.OptionalDouble;
import java.util.TreeMap;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * Deribit 期权簿(getBookSummaryByCurrency)解析：按到期日升序分组，供 ATM IV / skew / term slope 取值。
 *
 * <p>到期日必须用 dMMMuu + Locale.ENGLISH 解析：Deribit 单位数日期无前导零(如 3JAN26，dd 会解析失败)，
 * 月份缩写是英文(缺 Locale 在中文 JVM 上直接抛异常)。曾因两处各写一份 formatter 漂移，导致 IV 采集静默失败。</p>
 */
public final class DeribitOptionBook {

    public static final DateTimeFormatter EXPIRY_FMT = new DateTimeFormatterBuilder()
            .parseCaseInsensitive().appendPattern("dMMMuu").toFormatter(Locale.ENGLISH);

    /** Deribit 期权统一在到期日 08:00 UTC 交割 */
    private static final LocalTime EXPIRY_TIME_UTC = LocalTime.of(8, 0);
    /** 合约数不到这么多的到期日不出读数 */
    private static final int MIN_QUOTES = 4;

    /** 单档报价。call=false 即 put。 */
    public record Quote(double strike, boolean call, double markIv) {}

    private final double underlyingPrice;
    private final TreeMap<LocalDate, List<Quote>> byExpiry;

    private DeribitOptionBook(double underlyingPrice, TreeMap<LocalDate, List<Quote>> byExpiry) {
        this.underlyingPrice = underlyingPrice;
        this.byExpiry = byExpiry;
    }

    /**
     * 解析 bookSummary JSON。逐行跳过 mark_iv<=0 或命名不合期权格式(BTC-28MAR25-90000-C / SOL_USDC-25SEP26-118-C)的条目，
     * 坏行不影响其他行。一本簿只能装一个标的：标的价取首个有效条目的。
     */
    public static DeribitOptionBook parse(String bookSummaryJson) {
        TreeMap<LocalDate, List<Quote>> byExpiry = new TreeMap<>();
        double underlying = 0;
        if (bookSummaryJson == null || bookSummaryJson.isBlank()) {
            return new DeribitOptionBook(underlying, byExpiry);
        }
        JsonNode results = MAPPER.readValue(bookSummaryJson, ObjectNode.class).path("result");
        if (!results.isArray()) {
            return new DeribitOptionBook(underlying, byExpiry);
        }
        for (JsonNode item : results) {
            double markIv = item.path("mark_iv").asDouble(0);
            if (markIv <= 0) {
                continue;
            }
            if (underlying <= 0) {
                underlying = item.path("underlying_price").asDouble(0);
            }
            String name = item.path("instrument_name").asString(null);
            if (name == null) {
                continue;
            }
            String[] parts = name.split("-");
            if (parts.length < 4) {
                continue;
            }
            boolean call = "C".equals(parts[3]);
            if (!call && !"P".equals(parts[3])) {
                continue;
            }
            double strike;
            LocalDate expiry;
            try {
                // 小数行权价用 d 代小数点：XRP 的 1d52 即 1.52
                strike = Double.parseDouble(parts[2].replace('d', '.'));
                expiry = LocalDate.parse(parts[1], EXPIRY_FMT);
            } catch (RuntimeException e) {
                continue;
            }
            byExpiry.computeIfAbsent(expiry, k -> new ArrayList<>()).add(new Quote(strike, call, markIv));
        }
        return new DeribitOptionBook(underlying, byExpiry);
    }

    public boolean isEmpty() {
        return byExpiry.isEmpty();
    }

    /** 首个 mark_iv>0 条目的 underlying_price，无有效条目为 0。 */
    public double underlyingPrice() {
        return underlyingPrice;
    }

    /** 到期日升序(按日期而非字符串——字符串序会把 27FEB 排到 3JAN 前面)的分组视图。 */
    public TreeMap<LocalDate, List<Quote>> byExpiry() {
        return byExpiry;
    }

    /** 交割时刻晚于 cutoff 的分组，仍按到期日升序 */
    public TreeMap<LocalDate, List<Quote>> expiringAfter(Instant cutoff) {
        TreeMap<LocalDate, List<Quote>> out = new TreeMap<>();
        byExpiry.forEach((date, quotes) -> {
            if (settlesAt(date).isAfter(cutoff)) {
                out.put(date, quotes);
            }
        });
        return out;
    }

    /**
     * 一个到期日的隐含波动率读数。
     *
     * @param settlesAt 交割时刻
     * @param atmIv     行权价最接近现价的 call 的 IV
     * @param otmSkew   虚值 5%~8% 的 call IV 均值减虚值 5%~8% 的 put IV 均值（正＝call 更贵）；哪一边没有档位是 null，两边一样贵是 0
     */
    public record ExpiryIv(LocalDate expiry, Instant settlesAt, double atmIv, Double otmSkew) {
    }

    /** 交割时刻晚于 cutoff、合约数够、有 call 的各到期日的读数，近的在前 */
    public List<ExpiryIv> expiryIvs(double spot, Instant cutoff) {
        List<ExpiryIv> out = new ArrayList<>();
        expiringAfter(cutoff).forEach((date, quotes) -> {
            Double atmIv = atmCallIv(quotes, spot);
            if (quotes.size() >= MIN_QUOTES && atmIv != null) {
                out.add(new ExpiryIv(date, settlesAt(date), atmIv, otmSkew(quotes, spot)));
            }
        });
        return out;
    }

    private static Instant settlesAt(LocalDate expiry) {
        return expiry.atTime(EXPIRY_TIME_UTC).toInstant(ZoneOffset.UTC);
    }

    private static Double otmSkew(Collection<Quote> quotes, double spot) {
        OptionalDouble callIv = quotes.stream()
                .filter(q -> q.call() && q.strike() >= spot * 1.05 && q.strike() <= spot * 1.08)
                .mapToDouble(Quote::markIv).average();
        OptionalDouble putIv = quotes.stream()
                .filter(q -> !q.call() && q.strike() >= spot * 0.92 && q.strike() <= spot * 0.95)
                .mapToDouble(Quote::markIv).average();
        return callIv.isPresent() && putIv.isPresent() ? callIv.getAsDouble() - putIv.getAsDouble() : null;
    }

    /** 组内 strike 最接近 spot 的 call 的 mark_iv；没有 call 是 null。 */
    public static Double atmCallIv(Collection<Quote> quotes, double spot) {
        Double best = null;
        double bestDist = Double.MAX_VALUE;
        for (Quote q : quotes) {
            if (!q.call()) {
                continue;
            }
            double dist = Math.abs(q.strike() - spot);
            if (dist < bestDist) {
                bestDist = dist;
                best = q.markIv();
            }
        }
        return best;
    }
}
