package com.mawai.wiibcommon.market;

import com.mawai.wiibcommon.mapper.ForceOrderMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 首页爆仓卡的一小时汇总：库里按方向各给一行，这里拼成"多头被强平 / 空头被强平 / 总笔数" */
class ForceOrderTotalsTest {

    private final ForceOrderMapper mapper = mock(ForceOrderMapper.class);
    private final ForceOrderService service = new ForceOrderService(mapper);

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
}
