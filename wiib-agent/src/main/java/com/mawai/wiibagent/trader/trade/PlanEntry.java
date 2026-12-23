package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.entity.AiTraderPlan;
import lombok.Data;
import tools.jackson.databind.node.ArrayNode;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 计划里的一档入场：最初的安排，加上后来成交或撤单的事实。存在 ai_trader_plan.entries_json 里。
 * limitPrice / quantity / stop / targets / placedAt / add / playType / signalsUsed / dir4h / marketState / offPlan 是下单时写下的，之后不改；
 * 计划本身的论点会被加仓覆盖，每一批当时怎么想的只在这里留着
 */
@Data
public class PlanEntry {

    /** 破例那一项只写了「无」这一个词：前后可以有标点，两门语言的都认；后面还有话的照原话算 */
    private static final Pattern NOTHING_OFF_PLAN = Pattern.compile("(?i)[\\s\\p{P}\\p{S}]*(无|none)[\\s\\p{P}\\p{S}]*");

    /** sim 订单 id；下单结果未知、还没认领到时为空 */
    private Long orderId;
    /** 限价；市价档为空 */
    private BigDecimal limitPrice;
    private BigDecimal quantity;
    /** 下单时带的止损价 */
    private BigDecimal stop;
    /** 下单时带的止盈分档，没设为空 */
    private List<TargetRung> targets;
    /** 挂出时刻 ms */
    private long placedAt;
    /** 是不是之后加仓带来的档；首批为 false */
    private boolean add;
    /** 下单时写的论点标签、论点引用的数据和行情判断 */
    private String playType;
    private String signalsUsed;
    private String marketState;
    /** 下单那一轮看法块里写的 4h 方向 UP / DOWN / UNSURE，没读到为空 */
    private String dir4h;
    /** 失效条件：计划上那条被后来的加仓换掉时抄到这里；空着的，这一批的就是计划上现在那条 */
    private String invalidationCondition;
    /** 下单时写的：这一批和它自己先前写的哪里对不上、为什么；都对得上写的是「无」 */
    private String offPlan;
    /** PENDING 挂着 / FILLED 成交 / CANCELLED 已撤 / UNKNOWN 下单结果未知 */
    private String status;
    private BigDecimal filledPrice;
    /** 实际开仓手续费 */
    private BigDecimal fee;
    /** 成交或撤单的时刻 ms */
    private Long closedAt;
    /** 撤单理由 */
    private String reason;

    /** 计划里的各档；没有逐档记录给空表 */
    public static List<PlanEntry> read(AiTraderPlan plan) {
        return plan == null || plan.getEntriesJson() == null ? new ArrayList<>()
                : new ArrayList<>(List.of(MAPPER.readValue(plan.getEntriesJson(), PlanEntry[].class)));
    }

    public static void save(AiTraderPlan plan, List<PlanEntry> entries) {
        plan.setEntriesJson(MAPPER.writeValueAsString(entries));
    }

    /** 这一批下单时写的失效条件，plan 是它所在的计划 */
    public String invalidation(AiTraderPlan plan) {
        return invalidationCondition == null ? plan.getInvalidationCondition() : invalidationCondition;
    }

    /** 这一批破的例；写了「无」的、老计划没写的给 null */
    public String departure() {
        return offPlan == null || NOTHING_OFF_PLAN.matcher(offPlan).matches() ? null : offPlan;
    }

    /** 给模型看的轻量版：每档的限价、成交价、数量、状态、是不是加仓 */
    public static ArrayNode summary(AiTraderPlan plan) {
        ArrayNode out = MAPPER.createArrayNode();
        for (PlanEntry e : read(plan)) {
            out.add(MAPPER.createObjectNode()
                    .put("limitPrice", e.limitPrice)
                    .put("filledPrice", e.filledPrice)
                    .put("quantity", e.quantity)
                    .put("status", e.status)
                    .put("add", e.add));
        }
        return out;
    }
}
