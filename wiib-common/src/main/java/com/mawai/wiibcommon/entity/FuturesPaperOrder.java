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
 * 纸面单：按真单的规则成交（市价按盘口、限价挂着严格穿过、止损止盈摸到按盘口），收手续费和资金费，不碰任何账户。
 * AI Trader 的影子单在 sim 里的那一半，sim 不认识 trader。金额都是 8 位小数
 */
@Data
@TableName("futures_paper_order")
public class FuturesPaperOrder {

    /** 限价挂着 */
    public static final String PENDING = "PENDING";
    /** 已成交、拿着 */
    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";
    /** 到期一直没成交 */
    public static final String UNFILLED = "UNFILLED";
    /** 恢复时 1m K 线一直拉不齐，算不出 */
    public static final String NO_DATA = "NO_DATA";

    public static final String OUTCOME_STOP = "STOP";
    public static final String OUTCOME_TARGET = "TARGET";
    /** 到期按盘口市价平 */
    public static final String OUTCOME_EXPIRED = "EXPIRED";

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 调用方给的幂等键 */
    private String clientKey;

    private String symbol;

    /** LONG / SHORT */
    private String side;

    private BigDecimal quantity;

    /** 空是按现价入场 */
    private BigDecimal limitPrice;

    private BigDecimal stopPrice;

    private BigDecimal targetPrice;

    private String status;

    private String outcome;

    private Long createdAtMs;

    /** 到期时刻：建单时刻加建单时定的时长 */
    private Long expireAtMs;

    private BigDecimal entryPrice;

    private BigDecimal entryFee;

    /** 入场按挂单费率收 */
    private Boolean entryMaker;

    /** 触发成交的那一格行情的时刻 */
    private Long filledAtMs;

    private BigDecimal exitPrice;

    private BigDecimal exitFee;

    /** 触发止损止盈的那一格行情的时刻；到期、没成交是到期时刻 */
    private Long closedAtMs;

    /** 资金费累计，付为正、收为负 */
    private BigDecimal fundingTotal;

    /** 恢复时拉 1m K 线没拉齐的次数 */
    private Integer attempts;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    public boolean isLong() {
        return "LONG".equals(side);
    }

    /** 还在跑：挂着或拿着 */
    public boolean live() {
        return PENDING.equals(status) || OPEN.equals(status);
    }
}
