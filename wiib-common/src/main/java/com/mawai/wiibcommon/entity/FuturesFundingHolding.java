package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** 资金费快照：结算那一刻谁拿着、拿多少，一个持有者一行；收过改 CHARGED，不重收 */
@Data
@TableName("futures_funding_holding")
public class FuturesFundingHolding {

    /** 真单仓位 */
    public static final String POSITION = "POSITION";
    /** 纸面单 */
    public static final String PAPER = "PAPER";

    public static final String PENDING = "PENDING";
    public static final String CHARGED = "CHARGED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long periodId;

    private String holderType;

    private Long holderId;

    /** 真单仓位的用户；纸面单为空 */
    private Long userId;

    private String side;

    /** 结算那一刻的数量 */
    private BigDecimal quantity;

    private String status;

    /** 实际扣到（正）或收到（负）的数 */
    private BigDecimal amount;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
