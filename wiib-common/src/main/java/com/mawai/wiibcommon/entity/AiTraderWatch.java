package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 模型给自己布的盯盘条件，一条一行：到了就把它叫醒；带了动作的是预案，命中时代码先把动作做掉。
 * 类型：TOUCH_ABOVE / TOUCH_BELOW 标记价触及价位，CLOSE_ABOVE / CLOSE_BELOW 某周期收盘站上 / 跌破价位，AT_TIME 到某时刻。
 * 每条记两个币：盯哪个币的价格（symbol），为哪个可交易币布的（forSymbol），多数时候是同一个。
 * set_watch 一次整组替换"为某个币布的、盯某个币价格的"那一组：旧的标 REPLACED，新的 ARMED；命中标 FIRED 并记下时刻与价。
 * 只有 ARMED 的会被盯；FIRED / REPLACED 留着给时间线和整理记忆看。
 */
@Data
@TableName("ai_trader_watch")
public class AiTraderWatch {

    public static final String STATUS_ARMED = "ARMED";
    public static final String STATUS_FIRED = "FIRED";
    public static final String STATUS_REPLACED = "REPLACED";

    public static final String TOUCH_ABOVE = "TOUCH_ABOVE";
    public static final String TOUCH_BELOW = "TOUCH_BELOW";
    public static final String CLOSE_ABOVE = "CLOSE_ABOVE";
    public static final String CLOSE_BELOW = "CLOSE_BELOW";
    public static final String AT_TIME = "AT_TIME";
    public static final List<String> KINDS = List.of(TOUCH_ABOVE, TOUCH_BELOW, CLOSE_ABOVE, CLOSE_BELOW, AT_TIME);

    public static final String ACTION_MOVE_STOP = "MOVE_STOP";
    public static final String ACTION_CLOSE = "CLOSE";
    public static final String ACTION_CANCEL_ORDER = "CANCEL_ORDER";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** 盯的是哪个币的价格 */
    private String symbol;

    /** 为哪个可交易币布的：整组替换按它和 symbol 分组，命中时叫醒处理这个币的那一轮 */
    private String forSymbol;

    private String kind;

    /** 价位；AT_TIME 为空 */
    private BigDecimal level;

    /** CLOSE_* 的周期 5m/15m/1h/4h/1d；别的为空 */
    private String period;

    /** AT_TIME 的时刻 ms；别的为空 */
    private Long atTime;

    /** 模型给下一轮自己的备注：这条命中意味着什么 */
    private String note;

    /**
     * 预案：命中时由代码当场执行的动作 JSON，没带动作为 null。
     * type=MOVE_STOP（positionId、stopLossPrice）/ CLOSE（positionId、closePercent）/ CANCEL_ORDER（orderId），
     * 另带布下时那个仓位或挂单的 symbol、side
     */
    private String actionJson;

    /** 预案执行的结果一句话；没带动作或还没命中为 null */
    private String actionResult;

    /** 预案做成了没有；没带动作或还没命中为 null */
    private Boolean actionOk;

    /** 模型标了这条是为哪个币布的那个币的看法证伪线；没标为 null */
    private Boolean falsifies;

    /** ARMED / FIRED / REPLACED */
    private String status;

    private Long firedAt;

    private BigDecimal firedPrice;

    /** 模型得知这次命中的那轮唤醒时刻 ms（当作触发叫醒它，或在开场白里补报给它）；还没哪轮告诉过它则为空 */
    private Long wokeAt;

    /** 布下它的那轮唤醒时刻 ms */
    private Long createdWakeTime;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
