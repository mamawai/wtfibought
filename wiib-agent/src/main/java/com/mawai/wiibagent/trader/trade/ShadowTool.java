package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static com.mawai.wiibagent.toolkit.Decimals.plain;
import static com.mawai.wiibagent.trader.trade.TradeActions.UNKNOWN;
import static com.mawai.wiibagent.trader.trade.TradeActions.replyPrefix;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 记影子单的工具：它考虑过但不真做的单子。不碰账户，不进账户闸；在 sim 里按真单规则成交、结束了抄回来。
 * 跟 {@link TradeTools} 一样每次唤醒 new 一个，由它创建，两边的动作记在同一份轨迹里。
 */
@RequiredArgsConstructor
public class ShadowTool {

    /** 它不改账户，不在 {@link TradeTools#SERIAL_TOOLS} 里；但进了方法同样一定留动作记录 */
    public static final String NAME = "open_shadow";

    private final Set<String> symbolWhitelist;
    /** 现价查询（symbol → mark price） */
    private final Function<String, BigDecimal> markPrice;
    private final TradeTools.WakeCtx ctx;
    private final PromptCatalog prompts;
    /** 影子单：记、查、结算 */
    private final TraderShadowStore shadows;
    private final ActionTrail trail;

    // 工具描述在词表 tool.<工具名>（见 LocalizedToolCallbacks）
    @Tool(name = NAME)
    public String openShadow(@ToolParam(description = "Symbol, e.g. BTCUSDT") String symbol,
                             @ToolParam(description = "LONG or SHORT") String side,
                             @ToolParam(description = "Quantity in coins, sized as you would for a real order") Double quantity,
                             @ToolParam(description = "Limit entry price; omit to enter at the current price", required = false) Double entryPrice,
                             @ToolParam(description = "Stop-loss price, REQUIRED") Double stopLossPrice,
                             @ToolParam(description = "Target price, REQUIRED") Double targetPrice,
                             @ToolParam(description = "One sentence: why you are not taking this trade for real") String whyNot,
                             @ToolParam(description = "Hours from recording until it expires (1-168, 24 when omitted)", required = false) Integer lifeHours) {
        ObjectNode args = MAPPER.createObjectNode().put("symbol", symbol).put("side", side).put("quantity", quantity)
                .put("entryPrice", entryPrice).put("stopLossPrice", stopLossPrice).put("targetPrice", targetPrice)
                .put("whyNot", whyNot).put("lifeHours", lifeHours);
        if (ctx.expired()) {
            return trail.expired(NAME, args);
        }
        if (symbol == null || !symbolWhitelist.contains(symbol)) {
            return trail.rejected(NAME, args, prompts.get(ctx.lang(), "trader.reject.symbolNotWhitelisted",
                    Map.of("whitelist", symbolWhitelist, "given", String.valueOf(symbol))));
        }
        String other = ctx.otherSymbol(symbol, prompts);
        if (other != null) {
            return trail.rejected(NAME, args, other);
        }
        try {
            BigDecimal mark = markPrice.apply(symbol);
            TraderShadowStore.Spec spec = new TraderShadowStore.Spec(symbol, side, decimal(quantity), decimal(entryPrice),
                    decimal(stopLossPrice), decimal(targetPrice), whyNot, lifeHours);
            String reject = TraderShadowStore.validate(spec, mark, prompts, ctx.lang());
            if (reject != null) {
                return trail.rejected(NAME, args, reject);
            }
            // 同一个币同一个方向只留一张由库里的唯一索引兜着
            return place(spec, mark, args);
        } catch (Exception e) {
            return trail.fail(NAME, args, e);
        }
    }

    /**
     * 这个币这个方向没有没结束的影子单才记；有就拒，把那张说清楚。
     * 记的结果：记下了回入场价（当场成交的是实际成交价）和到期时刻；按实际成交价止损不够远的没记下，按成交价说拒因；
     * 模拟盘没回结果的说可能已记下、别重记
     */
    private String place(TraderShadowStore.Spec spec, BigDecimal mark, ObjectNode args) {
        AiTraderShadow open = shadows.openOne(ctx.traderId(), ctx.roundNo(), spec.symbol(), spec.side());
        if (open != null) {
            return alreadyOpen(open, args);
        }
        TraderShadowStore.Placed placed;
        try {
            placed = shadows.place(ctx.traderId(), ctx.roundNo(), ctx.wakeTime(), spec, mark);
        } catch (DuplicateKeyException e) {
            // 同时在跑的另一轮先记上了同一个方向
            AiTraderShadow other = shadows.openOne(ctx.traderId(), ctx.roundNo(), spec.symbol(), spec.side());
            return other == null ? trail.fail(NAME, args, e) : alreadyOpen(other, args);
        } catch (SimTradeClient.SimBizException e) {
            return trail.rejected(NAME, args, trail.simReason(e));
        }
        return switch (placed) {
            case TraderShadowStore.Placed.Ok(AiTraderShadow s) -> trail.ok(NAME, args, MAPPER.createObjectNode()
                    .put("shadowId", s.getId()).put("symbol", s.getSymbol()).put("side", s.getSide())
                    .put("quantity", s.getQuantity()).put("entryPrice", s.getEntryPrice())
                    .put("stopLossPrice", s.getStopPrice()).put("targetPrice", s.getTargetPrice())
                    .put("expiresAt", SGT.format(s.getExpiresAt())));
            case TraderShadowStore.Placed.Rejected(BigDecimal entry) -> {
                // 当场成交的按实际成交价重查一遍，拒因说的就是那个价
                TraderShadowStore.Spec atFill = new TraderShadowStore.Spec(spec.symbol(), spec.side(), spec.quantity(), null,
                        spec.stopPrice(), spec.targetPrice(), spec.whyNot(), spec.lifeHours());
                String reason = TraderShadowStore.validate(atFill, entry, prompts, ctx.lang());
                yield trail.rejected(NAME, args, reason != null ? reason
                        : prompts.get(ctx.lang(), "trader.guard.stopLossDirection", Map.of("rule", prompts.get(ctx.lang(),
                        "LONG".equals(spec.side()) ? "trader.guard.stopLossRuleLong" : "trader.guard.stopLossRuleShort"),
                        "entry", plain(entry))));
            }
            case TraderShadowStore.Placed.Unknown(AiTraderShadow s) -> {
                String msg = prompts.get(ctx.lang(), "trader.reject.shadowUnknown");
                trail.record(ActionTrail.action(NAME, args).put("status", UNKNOWN).put("error", msg).put("shadowId", s.getId()));
                yield replyPrefix(UNKNOWN) + msg;
            }
        };
    }

    private String alreadyOpen(AiTraderShadow open, ObjectNode args) {
        return trail.rejected(NAME, args, prompts.get(ctx.lang(), "trader.reject.shadowAlreadyOpen", Map.of(
                "symbol", open.getSymbol(), "side", open.getSide(), "placed", SGT.shortFormat(open.getPlacedAt()),
                "entry", plain(open.getEntryPrice()), "stop", plain(open.getStopPrice()),
                "target", plain(open.getTargetPrice()), "expires", SGT.shortFormat(open.getExpiresAt()))));
    }

    private static BigDecimal decimal(Double v) {
        return v == null ? null : BigDecimal.valueOf(v);
    }
}
