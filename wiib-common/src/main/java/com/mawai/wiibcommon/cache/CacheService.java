package com.mawai.wiibcommon.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.*;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 缓存服务 - 封装Redis操作
 */
@Service
@RequiredArgsConstructor
public class CacheService {

    private final RedisTemplate<String, Object> redisTemplate;
    private final StringRedisTemplate stringRedisTemplate;

    // L1: 加密货币价格，key 跟 Redis 里的同一个。put 刷新只在 feed 进程（WS tick），
    // sim/quant 读进程无人回填，必须短过期回源 Redis——否则拆进程后首读值永久冻结（曾致标记价/成交价死价）
    private final Cache<String, BigDecimal> cryptoPriceCache = Caffeine.newBuilder()
            .maximumSize(50).expireAfterWrite(Duration.ofSeconds(1)).build();

    // ==================== 加密货币价格 ====================

    /** 现货最新价，feed 的 SpotStreamHandler 写 */
    public static String spotPriceKey(String symbol) {
        return "market:price:" + symbol;
    }

    private static String markPriceKey(String symbol) {
        return "market:markprice:" + symbol;
    }

    /** 最近一帧标记价 feed 收到的时刻 */
    private static String markPriceAtKey(String symbol) {
        return "market:markprice-at:" + symbol;
    }

    private static String futuresPriceKey(String symbol) {
        return "market:futures-price:" + symbol;
    }

    public BigDecimal getCryptoPrice(String symbol) {
        return cachedPrice(spotPriceKey(symbol));
    }

    public Map<String, BigDecimal> getCryptoPrices(List<String> symbols) {
        if (symbols == null || symbols.isEmpty()) return Map.of();
        Map<String, BigDecimal> result = new HashMap<>();
        for (String s : symbols) {
            BigDecimal price = getCryptoPrice(s);
            if (price != null) result.put(s, price);
        }
        return result;
    }

    public BigDecimal getMarkPrice(String symbol) {
        return cachedPrice(markPriceKey(symbol));
    }

    public BigDecimal getFuturesPrice(String symbol) {
        return cachedPrice(futuresPriceKey(symbol));
    }

    /** 先看本地一秒缓存，没有再读 Redis 并回填；Redis 里也没有返回 null。本地缓存和 Redis 用同一个 key */
    private BigDecimal cachedPrice(String key) {
        BigDecimal cached = cryptoPriceCache.getIfPresent(key);
        if (cached != null) return cached;
        String val = stringRedisTemplate.opsForValue().get(key);
        if (val == null) return null;
        BigDecimal price = new BigDecimal(val);
        cryptoPriceCache.put(key, price);
        return price;
    }

    public void putCryptoPrice(String symbol, BigDecimal price) {
        cryptoPriceCache.put(spotPriceKey(symbol), price);
    }

    /** feed 每帧写：标记价和这帧的收到时刻一次 MSET 落 Redis（feed 自己不读合约价，不进 L1）。收到时刻是 sim 市价开仓判行情活没活着的心跳 */
    public void setMarkPrice(String symbol, String price, long receivedAtMs) {
        stringRedisTemplate.opsForValue().multiSet(Map.of(markPriceKey(symbol), price,
                markPriceAtKey(symbol), Long.toString(receivedAtMs)));
    }

    /** feed 每帧写：最新价落 Redis */
    public void setFuturesPrice(String symbol, String price) {
        stringRedisTemplate.opsForValue().set(futuresPriceKey(symbol), price);
    }

    // ==================== 合约 24h 成交额（feed 从 miniTicker 写，行情列表读） ====================

    // 冷门合约没成交时币安可能很久不推 miniTicker，短了会把还有效的成交额清掉；feed 停满一天才过期
    private static final Duration QUOTE_VOLUME_TTL = Duration.ofDays(1);

    private static String quoteVolumeKey(String symbol) {
        return "market:futures-qv:" + symbol;
    }

    /** 币安自己平台 24h 滚动窗口的成交额（USDT），miniTicker 的 q */
    public void setFuturesQuoteVolume(String symbol, String quoteVolume) {
        stringRedisTemplate.opsForValue().set(quoteVolumeKey(symbol), quoteVolume, QUOTE_VOLUME_TTL);
    }

    /** 一次取一批；没写过、过期了、或者存的不是数的，都不放进结果（一个坏值不连累整批） */
    public Map<String, BigDecimal> getFuturesQuoteVolumes(List<String> symbols) {
        if (symbols.isEmpty()) return Map.of();
        List<String> vals = stringRedisTemplate.opsForValue().multiGet(
                symbols.stream().map(CacheService::quoteVolumeKey).toList());
        Map<String, BigDecimal> out = new LinkedHashMap<>();
        for (int i = 0; i < symbols.size(); i++) {
            String v = vals == null ? null : vals.get(i);
            if (v == null) continue;
            try {
                out.put(symbols.get(i), new BigDecimal(v));
            } catch (NumberFormatException ignored) {
                // feed 只写币安给的数字串，进到这里只能是键被别处写坏了；这一个币当没数据
            }
        }
        return out;
    }

    /** 最近一帧标记价 feed 收到的时刻（毫秒）；没写过回 null */
    public Long getMarkPriceAt(String symbol) {
        String v = stringRedisTemplate.opsForValue().get(markPriceAtKey(symbol));
        return v == null ? null : Long.parseLong(v);
    }

    // ==================== 资金费率（feed 从 markPrice 推送里写，sim 结算与前端查询读） ====================

    /** 当期费率、下次结算时刻（毫秒）、feed 写入时刻 */
    public record FundingRate(BigDecimal rate, long nextTime, long updatedAt) {}

    // feed 几秒写一次；feed 停了就过期，sim 不按旧的结算时刻收、前端不显示旧数
    private static final Duration FUNDING_RATE_TTL = Duration.ofMinutes(10);

    private static String fundingRateKey(String symbol) {
        return "market:funding:" + symbol;
    }

    public void putFundingRate(String symbol, BigDecimal rate, long nextTimeMs, long nowMs) {
        stringRedisTemplate.opsForValue().set(fundingRateKey(symbol),
                MAPPER.writeValueAsString(new FundingRate(rate, nextTimeMs, nowMs)), FUNDING_RATE_TTL);
    }

    public FundingRate getFundingRate(String symbol) {
        String v = stringRedisTemplate.opsForValue().get(fundingRateKey(symbol));
        return v != null ? MAPPER.readValue(v, FundingRate.class) : null;
    }

    // ==================== 通用缓存 ====================

    public void set(String key, String value, Duration duration) {
        stringRedisTemplate.opsForValue().set(key, value, duration);
    }

    public String get(String key) {
        return stringRedisTemplate.opsForValue().get(key);
    }

    public void delete(String key) {
        stringRedisTemplate.unlink(key);
    }

    // ==================== 对象序列化（使用RedisTemplate） ====================

    public void setObject(String key, Object obj, Duration ttl) {
        redisTemplate.opsForValue().set(key, obj, ttl);
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> getList(String key) {
        return (List<T>) redisTemplate.opsForValue().get(key);
    }

    // ==================== ZSet操作 ====================

    public Boolean zAdd(String key, String value, double score) {
        return stringRedisTemplate.opsForZSet().add(key, value, score);
    }

    public Long zRemove(String key, Object... values) {
        return stringRedisTemplate.opsForZSet().remove(key, values);
    }

    public Double zScore(String key, String value) {
        return stringRedisTemplate.opsForZSet().score(key, value);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Double> zRangeByScoreAndRemove(String key, double min, double max) {
        String lua = """
                local hits = redis.call('ZRANGEBYSCORE', KEYS[1], ARGV[1], ARGV[2])
                if #hits == 0 then return {} end
                local result = {}
                for i, m in ipairs(hits) do
                    result[#result + 1] = m
                    result[#result + 1] = redis.call('ZSCORE', KEYS[1], m)
                end
                redis.call('ZREM', KEYS[1], unpack(hits))
                return result
                """;
        List<String> raw = stringRedisTemplate.execute(
                RedisScript.of(lua, List.class),
                List.of(key),
                String.valueOf(min), String.valueOf(max));
        if (raw.isEmpty()) return Map.of();
        Map<String, Double> result = new LinkedHashMap<>();
        for (int i = 0; i < raw.size(); i += 2) {
            result.put(raw.get(i), Double.parseDouble(raw.get(i + 1)));
        }
        return result;
    }

    public Set<ZSetOperations.TypedTuple<String>> zRangeByScoreWithScores(String key, double min, double max) {
        return stringRedisTemplate.opsForZSet().rangeByScoreWithScores(key, min, max);
    }
}
