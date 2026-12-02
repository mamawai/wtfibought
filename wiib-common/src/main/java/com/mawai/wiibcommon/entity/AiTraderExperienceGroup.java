package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.FieldFill;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 经验账本的大类：同一类问题的条目归在一起（条目的 groupId 指向它）。统一复盘建类、归入、改名、移出、删除；
 * 大类把下面条目名下的单子合起来算，转正、降级、闲置退役按大类判。退役不删，下面的条目随它一起不再生效；
 * 下面的条目都走了就删掉，主人钉住的留着。
 */
@Data
@TableName("ai_trader_experience_group")
public class AiTraderExperienceGroup {

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** 类名：这一类问题的共同点 */
    private String name;

    /** HYPOTHESIS / RULE；只放执行缺口的大类是 GAP */
    private String kind;

    /** 自己按合起来的账转正过；只因为归进了规律才算规律的是 false */
    private Boolean promoted;

    /** 和下面的条目一致：OPPORTUNITY / RESTRICTION / EXECUTION */
    private String direction;

    /** ACTIVE / RETIRED */
    private String status;

    /** 当前段从哪篇复盘之后算起；null＝从头算 */
    private Long segmentReviewId;

    /** 连续几篇复盘下面的条目都没有新单子 */
    private Integer idleReviews;

    /** 主人钉住：不自动降级、不自动退役，复盘删不掉 */
    private Boolean pinned;

    private Long createdReviewId;

    private Long retiredReviewId;

    private String retireReason;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
