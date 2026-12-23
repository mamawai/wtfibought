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
 * trader 在一轮结论里给一个币写下的看法，一个币一行：4h、24h 方向和行情类型。
 * 决策行落库后从结论块各币段的看法行解析出来，段里漏写的、跑到一半失败没有结论块的，取看法块里写的；
 * 没写或认不出的项为空，一项都认不出的段不记。对账在读的时候按 5m 收盘价算
 */
@Data
@TableName("ai_trader_view")
public class AiTraderView {

    public static final String UP = "UP";
    public static final String DOWN = "DOWN";
    /** 方向和行情类型共用：不确定 / 说不准 */
    public static final String UNSURE = "UNSURE";
    public static final String TRENDING = "TRENDING";
    public static final String RANGING = "RANGING";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** 写下它的那一轮决策行（ai_trader_decision.id） */
    private Long decisionId;

    private String symbol;

    /** 写下的时刻 ms：那一轮决策行落库那一刻 */
    private Long writtenAt;

    /**
     * 进交易决策段那一刻 ms，写完看法、还没开仓的时候。没走到那一段、看法块里没写这个币、收尾时 4h 方向又改了的为空，
     * 老看法也为空；为空的先后按 writtenAt 算
     */
    private Long decidedAt;

    /** 那一刻的标记价；decidedAt 为空、或当时没取到价的为空 */
    private BigDecimal decidedPrice;

    /** 4h 方向 UP / DOWN / UNSURE，没写为空 */
    private String dir4h;

    /** 24h 方向 UP / DOWN / UNSURE，没写为空 */
    private String dir24h;

    /** 行情类型 TRENDING / RANGING / UNSURE，没写为空 */
    private String regime;

    /** 看法行下面那句原因，它自己写的：和上一次写的比改了什么、为什么；没写为空 */
    private String reason;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
