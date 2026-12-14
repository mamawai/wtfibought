package com.mawai.wiibcommon.entity;

import com.baomidou.mybatisplus.annotation.*;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 每次唤醒落一行：这轮想了什么（reasoning）、调了什么工具做了什么（actionsJson）、
 * 当时权益多少。落库后只有统一复盘行还会改：正文末尾补代码写的追加段，memory_after 补记忆快照。
 * <p>
 * kind 四类：TRADE/ALERT/MANUAL/EVENT/WATCH/DRAWDOWN 是唤醒（例行K线/波动警报/主人手动叫醒/持仓事件/盯盘条件命中/权益回落警报），有权益；
 * REVIEW 是统一复盘，每天一篇，reasoning 装的是复盘全文，没权益；
 * DEBRIEF 是单笔复盘，一笔已了结的单子一篇，reasoning 装的是复盘全文，positionId 是那个仓位，没权益；
 * PRESET 是预案命中后代码执行的那一下，没跑模型，reasoning 是条件和执行结果，没权益。
 * status：OK 正常、ERROR 失败、SKIPPED 信号迟到、离下一根太近没跑——跳过也照写，时间线上不藏。
 * <p>
 * 三处在用：竞技场的时间线与净值曲线；下一轮唤醒回注最近几行轨迹和上一轮结论；单笔复盘和统一复盘拼素材。
 * reasoning 末尾的 [本轮结论] 块按 [SYMBOL] 一币一段，下游全靠这个形状切，模型没写就都退化。
 */
@Data
@TableName("ai_trader_decision")
public class AiTraderDecision {

    public static final String STATUS_OK = "OK";
    public static final String STATUS_ERROR = "ERROR";
    public static final String STATUS_SKIPPED = "SKIPPED";

    public static final String KIND_TRADE = "TRADE";
    public static final String KIND_ALERT = "ALERT";
    public static final String KIND_MANUAL = "MANUAL";
    public static final String KIND_EVENT = "EVENT";
    public static final String KIND_WATCH = "WATCH";
    public static final String KIND_REVIEW = "REVIEW";
    public static final String KIND_DEBRIEF = "DEBRIEF";
    public static final String KIND_PRESET = "PRESET";
    public static final String KIND_DRAWDOWN = "DRAWDOWN";
    /** 六种唤醒行（有权益、有动作）；复盘行和预案行不在内 */
    public static final List<String> WAKE_KINDS =
            List.of(KIND_TRADE, KIND_ALERT, KIND_MANUAL, KIND_EVENT, KIND_WATCH, KIND_DRAWDOWN);

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long traderId;

    private Integer roundNo;

    /** 触发本次唤醒的K线边界时刻(ms)；MANUAL/ALERT/EVENT/WATCH/DRAWDOWN 行是真正醒来的时刻，PRESET 行是命中时刻，都不是边界 */
    private Long wakeTime;

    private String intervalCode;

    /**
     * TRADE=例行K线唤醒 ALERT=波动哨兵警报唤醒 MANUAL=主人手动唤醒（对话轨 wake_trader，回路与例行相同）
     * EVENT=持仓事件唤醒（sim 的止损/强平/限价成交当场叫醒，止盈不叫） WATCH=模型自己布的盯盘条件命中
     * DRAWDOWN=权益回落警报唤醒（权益从参照点回落到主人设的比例，提前跑一轮整盘的）
     * REVIEW=统一复盘（reasoning=复盘全文，无equity） DEBRIEF=单笔复盘（reasoning=复盘全文，无equity）
     * PRESET=预案命中后代码执行动作（没跑模型，无equity）
     */
    private String kind;

    /** 这一轮只处理的那个币（单币轮）；看整盘的一轮、复盘行、预案行为 null */
    private String symbol;

    /** OK / ERROR / SKIPPED（信号迟到，离下一根太近没跑） */
    private String status;

    /** 唤醒时账户权益(USDT)，净值曲线数据源 */
    private BigDecimal equity;

    /** AI 最终回复全文——竞技场观赏核心 */
    private String reasoning;

    /** 本轮全部工具调用 JSON：[{tool,args,status,result/rejected/error}...]，交易动作带结构化论点标签 */
    private String actionsJson;

    private Integer toolCalls;

    /** 本轮模型调用次数：ReAct 是循环，一次唤醒会调很多次 */
    private Integer modelCalls;

    /** 本轮全部模型调用的 token 合计；null=上游端点没返回 usage，不是 0 */
    private Long promptTokens;
    private Long completionTokens;
    private Long totalTokens;
    /** promptTokens 里命中提示缓存的那部分；null=没命中或上游没报 */
    private Long cachedTokens;

    private Integer latencyMs;

    private String error;

    /**
     * 仅 REVIEW 行：本期学习完的记忆快照存档（学习演进史，append-only）。
     * ai_trader.memory 是滚动覆盖的"生效版本"，历史版本只活在这一列。
     */
    private String memoryAfter;

    /** 仅 REVIEW 行：这篇每日反思的简报，模型写的一小段白话；trader 用 daily_briefs 工具读得到。没写为 null */
    private String brief;

    /** 仅 DEBRIEF 行：这篇单笔复盘对应的 sim 仓位 id */
    private Long positionId;

    /** 唤醒过程轨迹 JSON（形状见 WakeTrace.toJson）；列表查询不背它，单独接口取。老行为空 */
    @TableField(select = false)
    private String traceJson;

    /** 时间线行有没有过程可看（trace_json 非空），decisions() 回填 */
    @TableField(exist = false)
    private Boolean hasTrace;

    @TableField(fill = FieldFill.INSERT)
    private LocalDateTime createdAt;
}
