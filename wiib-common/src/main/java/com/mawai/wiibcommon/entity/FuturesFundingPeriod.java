package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 资金费的一期：一个币一个结算时刻一行。到点快照谁拿着，币安公布费率后按快照收 */
@Data
@TableName("futures_funding_period")
public class FuturesFundingPeriod {

    /** 已定，等结算时刻 */
    public static final String SCHEDULED = "SCHEDULED";
    /** 已快照，等费率记录 */
    public static final String SNAPSHOT = "SNAPSHOT";
    public static final String CHARGED = "CHARGED";
    /** 过点超过 1 分钟才处理（停机），这一期不收 */
    public static final String SKIPPED_DOWNTIME = "SKIPPED_DOWNTIME";
    /** 币安改了结算间隔，这一期没了 */
    public static final String CANCELLED = "CANCELLED";
    /** 币安没有这一期的结算记录 */
    public static final String NO_RECORD = "NO_RECORD";

    @TableId(type = IdType.AUTO)
    private Long id;

    private String symbol;

    /** 结算时刻 ms */
    private Long fundingTime;

    private String status;

    private BigDecimal rate;

    /** 结算时的标记价 */
    private BigDecimal markPrice;

    /** 取费率记录的次数 */
    private Integer attempts;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
