package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 经验提醒的一条：整理记忆时写下的，trader 每轮按自己判断的行情挑着看。
 * 行情经验（MARKET，真做过的单子里的具体经历）带行情；自己的毛病（MISTAKE）带时间段。
 * 库里 kind 为 UNTAKEN 的行是旧数据，哪里都不读
 */
@Data
@TableName("ai_trader_reminder")
public class AiTraderReminder {

    /** 行情经验：真做过的单子里的具体经历 */
    public static final String KIND_MARKET = "MARKET";
    public static final String KIND_MISTAKE = "MISTAKE";
    public static final String STATUS_ACTIVE = "ACTIVE";
    /** 过期，不给 trader 看：毛病是最后一次出现之后超过 7 天没再出现（委托人页留着），行情经验是写入满 7 天 */
    public static final String STATUS_EXPIRED = "EXPIRED";
    public static final String STATUS_DELETED = "DELETED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** MARKET / MISTAKE */
    private String kind;

    /** 只有行情经验：DOWN / UP / RANGE */
    private String regime;

    /** 只有毛病：这类毛病叫什么 */
    private String title;

    /** 行情经验是那段经历；毛病是一句提醒 */
    private String text;

    /** 只有毛病：最近一次犯的经过，只写事实 */
    private String latestCase;

    /** 只有毛病：哪几天出现、哪几天正常，按先后 [{state, from, to}] */
    private String spansJson;

    private String status;

    /** 建它的那次整理记忆（REVIEW 行 id） */
    private Long createdReviewId;

    /** 最近一次改动它的那次整理记忆 */
    private Long updatedReviewId;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
