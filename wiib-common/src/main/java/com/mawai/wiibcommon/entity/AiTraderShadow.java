package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * trader 记下的一张影子单：它认真考虑过但没真做的单子。不占资金。
 * 成交和结果在 sim 的纸面单里按真单规则跑（盘口成交、止损止盈、手续费、资金费、满 24 小时按盘口市价平），结束了抄回来。
 * 老影子单（没有数量）是按 5m K 线算的，还开着的会转成纸面单接着跑
 */
@Data
@TableName("ai_trader_shadow")
public class AiTraderShadow {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_SETTLED = "SETTLED";
    /** 到期时限价一直没成交：不计入任何合计 */
    public static final String STATUS_UNFILLED = "UNFILLED";
    /** K 线拉不齐，算不出结果，没有 R：不计入任何合计 */
    public static final String STATUS_NO_DATA = "NO_DATA";

    public static final String OUTCOME_TARGET = "TARGET";
    public static final String OUTCOME_STOP = "STOP";
    public static final String OUTCOME_EXPIRED = "EXPIRED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** 记下它的那一轮的唤醒时刻 ms，和那一轮决策行的 wake_time 是同一个值 */
    private Long wakeTime;

    private String symbol;

    /** LONG / SHORT */
    private String side;

    /** 它填的数量；老影子单为空（没有钱） */
    private BigDecimal quantity;

    /** 限价入场价；没填为空，按现价入场 */
    private BigDecimal limitPrice;

    /** 入场价：成交了是实际成交价，限价还没成交是限价；老影子单是限价或记下那一刻的标记价。R 按它到止损的距离算 */
    private BigDecimal entryPrice;

    private BigDecimal stopPrice;

    private BigDecimal targetPrice;

    /** 它写的为什么不真做 */
    private String whyNot;

    /** 它填的和经验账本哪一条有关（ai_trader_experience.id），没填为空 */
    private Long ledgerRef;

    /** 记下的时刻 ms */
    private Long placedAt;

    /** 到期时刻 ms */
    private Long expiresAt;

    /** OPEN / SETTLED / UNFILLED / NO_DATA */
    private String status;

    /** TARGET / STOP / EXPIRED，没出结果为空 */
    private String outcome;

    private BigDecimal exitPrice;

    /** 入场手续费；老影子单是每单位 */
    private BigDecimal entryFee;

    /** 出场手续费；老影子单是每单位 */
    private BigDecimal exitFee;

    /** 资金费，付为正、收为负；老影子单是每单位；null=还没算 */
    private BigDecimal funding;

    /** 要是做了的净盈亏 USDT：价差 − 手续费 − 资金费；老影子单没数量为空 */
    private BigDecimal pnl;

    /** 结果几 R：（出场 − 入场）× 方向 × 数量 − 手续费 − 资金费，除以 数量 × |入场 − 止损| */
    private BigDecimal r;

    /** 出结果的时刻 ms：触发止损止盈的那一刻，或到期时刻（没成交、算不出的也记到期时刻） */
    private Long settledAt;

    /** sim 里对应的纸面单；null=老影子单还没转，或建单结果还没确认 */
    private Long paperOrderId;

    /** 进了哪一篇每日反思（REVIEW 行 id）；null=还没进 */
    private Long reviewId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
