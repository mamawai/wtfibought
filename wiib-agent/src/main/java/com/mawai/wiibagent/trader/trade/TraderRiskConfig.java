package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.entity.AiTrader;

import java.math.BigDecimal;

/**
 * trader 的仓位规格配置：委托人设的硬参数，模型只能遵守不能评价。
 * 杠杆区间是"允许集合"而非上限——配 50~100 时模型选 20 也不行，必须回到 50 以上。
 * 保证金占比只有上限没有下限：仓位多小由模型自己定。
 * 越界一律拒绝不截断：平台悄悄改值，模型不知道自己被改了，后面的止损计算全错。
 */
public record TraderRiskConfig(int leverageMin, int leverageMax, BigDecimal marginPctMax,
                               boolean allowMultiPosition, boolean allowHedge) {

    /** 配置校验用的绝对边界；实际可用杠杆还受 sim 按名义价值分档限制（超档由 sim 拒并回传拒因） */
    public static final int LEVERAGE_HARD_MAX = 125;
    /** 占比上限本身的可配范围：最高 50%，一笔新仓最多押一半权益 */
    public static final BigDecimal MARGIN_PCT_HARD_MIN = new BigDecimal("0.1");
    public static final BigDecimal MARGIN_PCT_HARD_MAX = new BigDecimal("50");

    /** 委托人没填时的默认规格；建 trader 与改配置两处共用同一份 */
    public static final int DEF_LEV_MIN = 3;
    public static final int DEF_LEV_MAX = 20;
    public static final BigDecimal DEF_MARGIN_MAX = new BigDecimal("20");

    /** 从实体读，null 走默认值——老数据与手工插库都不至于炸。 */
    public static TraderRiskConfig of(AiTrader t) {
        return new TraderRiskConfig(
                t.getLeverageMin() == null ? DEF_LEV_MIN : t.getLeverageMin(),
                t.getLeverageMax() == null ? DEF_LEV_MAX : t.getLeverageMax(),
                t.getMarginPctMax() == null ? DEF_MARGIN_MAX : t.getMarginPctMax(),
                !Boolean.FALSE.equals(t.getAllowMultiPosition()),
                Boolean.TRUE.equals(t.getAllowHedge()));
    }
}
