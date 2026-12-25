package com.mawai.wiibcommon.market;

import com.mawai.wiibcommon.mapper.ForceOrderMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/** 首页爆仓卡的一小时汇总：库里按方向各给一行，这里拼成"多头被强平 / 空头被强平 / 总笔数" */
class ForceOrderTotalsTest {

    private final ForceOrderMapper mapper = mock(ForceOrderMapper.class);
    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final ForceOrderService service = new ForceOrderService(mapper, redisTemplate);

    private static ForceOrderMapper.SideTotal row(String side, String amount, long count) {
        ForceOrderMapper.SideTotal t = new ForceOrderMapper.SideTotal();
        t.setSide(side);
        t.setAmount(new BigDecimal(amount));
        t.setCount(count);
        return t;
    }

    /** SELL 是多头被强平，BUY 是空头被强平——反了的话首页多空比条整个颠倒 */
    @Test
    void 卖方向算多头被强平_买方向算空头被强平() {
        when(mapper.totalsBySideSince(any())).thenReturn(List.of(row("SELL", "1200.50", 3), row("BUY", "800.00", 2)));

        ForceOrderService.RecentTotals totals = service.recentTotals(60);

        assertThat(totals.longAmount()).isEqualByComparingTo("1200.50");
        assertThat(totals.shortAmount()).isEqualByComparingTo("800.00");
        assertThat(totals.count()).isEqualTo(5);
    }

    /** 这一小时一笔强平都没有时库里一行不给，两边都得是 0 而不是空 */
    @Test
    void 一笔都没有时两边都是零() {
        when(mapper.totalsBySideSince(any())).thenReturn(List.of());

        ForceOrderService.RecentTotals totals = service.recentTotals(60);

        assertThat(totals.longAmount()).isEqualByComparingTo("0");
        assertThat(totals.shortAmount()).isEqualByComparingTo("0");
        assertThat(totals.count()).isZero();
    }

    /** 强平流最近收到消息的时刻：5 秒内只写一次 Redis；读的时候从没写过是 0 */
    @Test
    @SuppressWarnings("unchecked")
    void 强平流的最后消息时刻节流写入_没写过读到零() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(ops);

        service.touchStream(1_700_000_000_000L);
        service.touchStream(1_700_000_004_999L);
        service.touchStream(1_700_000_005_000L);

        verify(ops).set("feed:last-msg:ForceOrder", "1700000000000");
        verify(ops).set("feed:last-msg:ForceOrder", "1700000005000");
        verifyNoMoreInteractions(ops);
        assertThat(service.streamLastMessageMs()).isZero();
    }

    /** 记这个时刻时 Redis 出错不往外抛：feed 是在处理这一帧强平消息的开头调它的，抛了这一帧就不入库了 */
    @Test
    void 强平流的最后消息时刻写不进Redis也不抛() {
        when(redisTemplate.opsForValue()).thenThrow(new IllegalStateException("redis down"));

        assertThatCode(() -> service.touchStream(1_700_000_000_000L)).doesNotThrowAnyException();
    }
}
