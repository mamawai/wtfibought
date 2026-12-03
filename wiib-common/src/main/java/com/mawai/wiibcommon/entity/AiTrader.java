package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * AI Trader：用户 BYOK 自主交易代理（每用户最多 3 个，各自独立 sim 子账户，公开竞技场）。
 */
@Data
@TableName("ai_trader")
public class AiTrader {

    public static final String STATUS_PAUSED = "PAUSED";
    public static final String STATUS_RUNNING = "RUNNING";
    public static final String STATUS_LIQUIDATED = "LIQUIDATED";

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long userId;

    private String name;

    /** PAUSED / RUNNING / LIQUIDATED */
    private String status;

    /** 暂停原因（连败自动暂停/爆仓终局）；手动恢复时清空。ALWAYS：清空=写 null */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String pausedReason;

    /** 交易币种白名单子集，逗号分隔，如 BTCUSDT,ETHUSDT */
    private String symbols;

    /** 心跳周期：1h/4h */
    private String intervalCode;

    /** 主人的交易指令（目标、边界、偏好，没写到的模型自己定），追加在平台系统提示词之后；每次唤醒现读现拼，改完下一根K线生效 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String customPrompt;

    /**
     * 复盘笔记：统一复盘落账后由代码渲染写入（限长文本），每次唤醒注入提示词。
     * trader 侧只读只注入——本字段即记忆学习的接口。ALWAYS：清空笔记=写 null
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String memory;

    /**
     * 主人留言：trader 动作面板写入，随提示词注入，每注入一次 {@link #ownerNoteRounds} 减 1，
     * 减到 0 连同本列一起清空。与 memory 的分工：memory 是复盘沉淀的长期笔记，
     * 这里是主人阶段性交代的一句话。
     * ALWAYS：清空=写 null
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String ownerNote;

    /**
     * 留言剩余注入轮次，0=无待读留言。1 即"念一次就清"，上限 24。
     * 列是 NOT NULL DEFAULT 0，注入处按整数直接用；取到 0/null 时按 1 轮兜底，
     * 保证有正文就一定会被念到、且只念一次。
     */
    private Integer ownerNoteRounds;

    /** 对账出来、还没成功告诉过模型的事件行，按币存的 JSON 数组；管那个币的那一轮在开场白里报，成功了才清 */
    private String unreportedEvents;

    /** 复盘开关：管单笔复盘和统一复盘两种；关掉只停复盘，已有笔记照常注入 */
    private Boolean reviewEnabled;

    /** 经验账本里限制型规律能否作为观望理由；false=只供参考 */
    private Boolean learnedRestrictionHold;

    /** 波动哨兵警报开关 */
    private Boolean alertEnabled;

    /** 警报灵敏度系数 ≥1.0 只能调高：生效阈值 = 每币基准 × 本系数 */
    private BigDecimal alertThresholdMult;

    /** 权益回落警报的比例%：权益从参照点回落到这个比例，叫醒一轮整盘的；null=不启用。ALWAYS：关掉=写 null */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private BigDecimal equityDropPct;

    /** 权益回落警报的参照点：上次报警之后权益到过的最高点，没报过警就是启用以来的最高点；没启用、还没查过为 null */
    private BigDecimal equityPeak;

    /** 权益到参照点的时刻 ms */
    private Long equityPeakAt;

    /** 联网搜索开关：开了且所用端点也开了联网搜索，唤醒时才挂 web_search、才多问一句要不要搜；用 agy 跑的只看这个开关 */
    private Boolean webSearchEnabled;

    /**
     * 唤醒时段（新加坡时间）"HH:mm-HH:mm"，5 分钟粒度、两端含、可跨午夜；null=全天。
     * 只管交易类唤醒（例行/警报），手动唤醒不拦；单笔复盘和统一复盘不看它——夜里交易了就该复盘夜里的交易。
     * 解析与判断见 WakeWindow。改回全天=写 null（updateConfig 列级 set）
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String wakeWindow;

    /** 用的端点（user_llm_endpoint.id），null=跟随用户默认端点；解析见 TraderModelFactory.endpointFor */
    private Long llmEndpointId;

    /** 用 agy（谷歌官方的命令行）跑时的模型名，`agy models` 列出来的那种、名字里带档位；null=照旧走端点。只有管理员的 trader 设得上，同时只给一只 */
    private String agyModel;

    /** 当前局 sim 子账户 userId（每局一个独立子账户，重置开新局） */
    private Long simUserId;

    /** 局数：爆仓/手动重置后 +1 开新局，历史决策与战绩留档 */
    private Integer roundNo;

    /** 连续唤醒失败计数：成功清零，≥5 自动 PAUSED */
    private Integer consecutiveFailures;

    /** 杠杆区间：模型必须从 [min,max] 里选，越界护栏拒。不截断——悄悄改值会让模型的止损计算失真 */
    private Integer leverageMin;
    private Integer leverageMax;

    /** 单笔保证金占权益%上限，没有下限；只约束开新仓，加仓量由模型自己斟酌 */
    private BigDecimal marginPctMax;

    /** 允许同时持有多个仓位；false=全账户至多一仓（挂单一并计数） */
    private Boolean allowMultiPosition;

    /** 允许同币多空双开；仅在 allowMultiPosition=true 时有意义 */
    private Boolean allowHedge;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;

    @TableField(fill = FieldFill.INSERT_UPDATE)
    private LocalDateTime updatedAt;
}
