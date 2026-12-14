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
 * trader 记下的一张影子单：它认真考虑过但没真做的单子。不占资金、不发到模拟盘，
 * 结果由代码按 5m K 线算：先看止损再看目标，记下满 24 小时没走完按收盘价出
 */
@Data
@TableName("ai_trader_shadow")
public class AiTraderShadow {

    public static final String STATUS_OPEN = "OPEN";
    public static final String STATUS_SETTLED = "SETTLED";
    /** 到期时限价一直没成交：不计入任何合计 */
    public static final String STATUS_UNFILLED = "UNFILLED";
    /** 到期时 5m K 线还不全，算不出结果，没有 R：不计入任何合计 */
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

    /** 限价入场价；没填为空，按记下那一刻的标记价入场 */
    private BigDecimal limitPrice;

    /** 入场参照价：限价，或记下那一刻的标记价；R 按它到止损的距离算 */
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

    /** 结果几 R：出入场价差扣掉手续费，除以入场参照价到止损的距离 */
    private BigDecimal r;

    /** 出结果的时刻 ms：碰到止损或目标那根 5m 的收盘，或到期时刻（没成交、算不出的也记到期时刻） */
    private Long settledAt;

    /** 进了哪一篇每日反思（REVIEW 行 id）；null=还没进 */
    private Long reviewId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
