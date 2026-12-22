package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.llm.ReactLoop;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibquant.external.sim.SimOrderRetry;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.trader.trade.TradeActions.ERROR;
import static com.mawai.wiibagent.trader.trade.TradeActions.OK;
import static com.mawai.wiibagent.trader.trade.TradeActions.REJECTED;
import static com.mawai.wiibagent.trader.trade.TradeActions.UNKNOWN;
import static com.mawai.wiibagent.trader.trade.TradeActions.replyPrefix;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 一轮唤醒的动作轨迹：交易工具和影子单每次调用（含被拒的）都在这里记一条，同时给出回给模型的那句话。
 * 唤醒回路收走序列化进 ai_trader_decision.actions_json。
 */
@Slf4j
@RequiredArgsConstructor
final class ActionTrail {

    private final long simUserId;
    private final TradeTools.WakeCtx ctx;
    private final PromptCatalog prompts;
    /** sim 那侧的拒因按错误码在这儿成文（余额不足/止损价非法等） */
    private final MessageCatalog messages;
    private final List<ObjectNode> actions = new ArrayList<>();

    /** 被打断的那批并发 get_account 可能还在往里记，拷一份出去 */
    synchronized List<ObjectNode> all() {
        return List.copyOf(actions);
    }

    static ObjectNode action(String tool, ObjectNode args) {
        ObjectNode a = MAPPER.createObjectNode().put("tool", tool);
        if (args != null) {
            a.set("args", args);
        }
        return a;
    }

    /**
     * 动作填完整了再入轨迹，经 ReactLoop 调进来的带上这次调用的 id（callId）：
     * 同一批里两个 get_account 会并发到这儿（别的交易工具都在 SERIAL_TOOLS 里）。
     * at 是做完那一刻：写动作都在账户闸里排队，几轮同时在跑时按它排就是在账户上生效的先后
     */
    synchronized void record(ObjectNode action) {
        if (ReactLoop.TOOL_CALL_ID.isBound()) {
            action.put("callId", ReactLoop.TOOL_CALL_ID.get());
        }
        action.put("at", System.currentTimeMillis());
        actions.add(action);
    }

    /** 成功：结果同时写进动作轨迹（摘要）与工具返回值（全文）。 */
    String ok(String tool, ObjectNode args, Object payload) {
        String s = payload instanceof String str ? str : MAPPER.writeValueAsString(payload);
        ObjectNode action = action(tool, args).put("status", OK);
        // 轨迹里只存摘要，防止 get_account 大 JSON 把决策行撑爆；开仓回执整条存
        if (s.length() > 1000 && !"open_position".equals(tool)) {
            action.put("result", s.substring(0, 1000) + "…");
        } else {
            try {
                action.set("result", MAPPER.readTree(s));
            } catch (Exception e) {
                action.put("result", s); // 不是 JSON 的结果原样入轨迹
            }
        }
        record(action);
        return s;
    }

    /** 护栏拒绝：与 open_position 的 REJECTED 同一语义，进动作轨迹，模型可修正重试。 */
    String rejected(String tool, ObjectNode args, String reason) {
        record(action(tool, args).put("rejected", reason));
        return replyPrefix(REJECTED) + reason;
    }

    /** 本轮预算已耗尽，不再动手 */
    String expired(String tool, ObjectNode args) {
        return rejected(tool, args, prompts.get(ctx.lang(), "trader.reject.expired"));
    }

    /** 结果未知：绝不能当普通失败回——模型看见 ERROR 会重下一单，那就是双仓。 */
    String unknown(String tool, ObjectNode args, SimOrderRetry.UnknownOutcome e) {
        String cause = String.valueOf(e.getCause().getMessage());
        if (cause.length() > 200) {
            cause = cause.substring(0, 200) + "…";
        }
        record(action(tool, args).put("status", UNKNOWN).put("error", cause));
        log.warn("[TradeTools] {} 结果未知 simUserId={} msg={}", tool, simUserId, cause);
        return prompts.get(ctx.lang(), "trader.reject.unknown", Map.of("cause", cause));
    }

    String fail(String tool, ObjectNode args, Exception e) {
        return fail(tool, args, simReason(e));
    }

    String fail(String tool, ObjectNode args, String msg) {
        record(action(tool, args).put("status", ERROR).put("error", msg));
        log.warn("[TradeTools] {} 失败 simUserId={} msg={}", tool, simUserId, msg);
        return replyPrefix(ERROR) + msg;
    }

    String simReason(Exception e) {
        return simReason(e, messages, ctx.lang());
    }

    /** sim 那侧的拒因成文 */
    static String simReason(Exception e, MessageCatalog messages, AgentLang lang) {
        // sim 拒因按码查词表跟 trader 委托人的语言：这句既进模型上下文又进公开时间线，
        // 跟不上语言的话英文 trader 会读到一句中文（模型立刻跟着混）
        String msg = SimTradeClient.describe(e, messages, lang);
        // 上游异常可能拖着整段响应体（曾见全市场premiumIndex数组进拒因），截断防烧token防撑爆轨迹
        return msg.length() > 300 ? msg.substring(0, 300) + "…" : msg;
    }
}
