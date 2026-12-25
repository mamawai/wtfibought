package com.mawai.wiibcommon.market;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.mawai.wiibcommon.entity.ForceOrder;
import com.mawai.wiibcommon.mapper.ForceOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ForceOrderService {

    /** feed 最近一次收到强平流消息的时刻，键的写法同 feed 的 GapTracker */
    private static final String STREAM_LAST_MSG_KEY = "feed:last-msg:ForceOrder";
    private static final long STREAM_WRITE_INTERVAL_MS = 5_000L;

    private final ForceOrderMapper forceOrderMapper;
    private final StringRedisTemplate redisTemplate;

    private volatile long lastStreamWriteMs;

    public void handleForceOrder(String symbol, String side, BigDecimal price,
                                  BigDecimal avgPrice, BigDecimal qty, String status, long tradeTimeMs) {
        ForceOrder order = new ForceOrder();
        order.setSymbol(symbol);
        order.setSide(side);
        order.setPrice(price);
        order.setAvgPrice(avgPrice);
        order.setQuantity(qty);
        order.setAmount(avgPrice.multiply(qty).setScale(2, RoundingMode.HALF_UP));
        order.setStatus(status);
        order.setTradeTime(LocalDateTime.ofInstant(Instant.ofEpochMilli(tradeTimeMs), ZoneId.systemDefault()));
        forceOrderMapper.insert(order);

        log.info("[ForceOrder] {} {} qty={} avgPrice={} amount={}", symbol, side, qty, avgPrice, order.getAmount());
    }

    /** feed 每收到一帧强平流消息调一次，不入库的币也算；Redis 5 秒写一次，写失败只记日志，这一帧照常往下处理 */
    public void touchStream(long receivedAtMs) {
        if (receivedAtMs - lastStreamWriteMs < STREAM_WRITE_INTERVAL_MS) return;
        lastStreamWriteMs = receivedAtMs;
        try {
            redisTemplate.opsForValue().set(STREAM_LAST_MSG_KEY, String.valueOf(receivedAtMs));
        } catch (Exception e) {
            log.warn("[ForceOrder] 写强平流最近消息时刻失败: {}", e.toString());
        }
    }

    /** feed 最近一次收到强平流消息的时刻（比实际最多晚 5 秒）；从没写过是 0 */
    public long streamLastMessageMs() {
        String v = redisTemplate.opsForValue().get(STREAM_LAST_MSG_KEY);
        return v == null ? 0L : Long.parseLong(v);
    }

    public List<ForceOrder> getRecent(String symbol, int minutes) {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(minutes);
        return forceOrderMapper.selectList(new LambdaQueryWrapper<ForceOrder>()
                .eq(ForceOrder::getSymbol, symbol)
                .gt(ForceOrder::getTradeTime, cutoff)
                .orderByDesc(ForceOrder::getTradeTime));
    }

    public IPage<ForceOrder> getPage(String symbol, int pageNum, int pageSize) {
        Page<ForceOrder> page = Page.of(pageNum, pageSize);
        return forceOrderMapper.selectPage(page, new LambdaQueryWrapper<ForceOrder>()
                .eq(symbol != null && !symbol.isBlank(), ForceOrder::getSymbol, symbol)
                .orderByDesc(ForceOrder::getTradeTime));
    }

    /** 最近 minutes 分钟全市场的强平额，多空分开算。在库里汇总，笔数再多也不漏 */
    public RecentTotals recentTotals(int minutes) {
        return totals(forceOrderMapper.totalsBySideSince(LocalDateTime.now().minusMinutes(minutes)));
    }

    /** 同上，只算一个币 */
    public RecentTotals recentTotals(String symbol, int minutes) {
        return totals(forceOrderMapper.symbolTotalsBySideSince(symbol, LocalDateTime.now().minusMinutes(minutes)));
    }

    private static RecentTotals totals(List<ForceOrderMapper.SideTotal> rows) {
        BigDecimal longAmount = BigDecimal.ZERO;
        BigDecimal shortAmount = BigDecimal.ZERO;
        long count = 0;
        for (ForceOrderMapper.SideTotal t : rows) {
            if ("SELL".equals(t.getSide())) {
                longAmount = longAmount.add(t.getAmount());
            } else {
                shortAmount = shortAmount.add(t.getAmount());
            }
            count += t.getCount();
        }
        return new RecentTotals(longAmount, shortAmount, count);
    }

    /** 一段时间内的强平额：longAmount 是多头被强平的，shortAmount 是空头被强平的，count 是总笔数 */
    public record RecentTotals(BigDecimal longAmount, BigDecimal shortAmount, long count) {}
}
