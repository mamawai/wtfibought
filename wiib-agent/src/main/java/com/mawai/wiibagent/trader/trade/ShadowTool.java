package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.dao.DuplicateKeyException;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.util.Set;
import java.util.function.Function;

import static com.mawai.wiibagent.toolkit.Decimals.plain;
import static com.mawai.wiibagent.trader.trade.GuardWords.GUARD;
import static com.mawai.wiibagent.trader.trade.RejectWords.REJECT;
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
    /** 影子单：记、查、结算 */
    private final TraderShadowStore shadows;
    private final ActionTrail trail;

    @Tool(name = NAME)
    @Text(zh = """
            记一张影子单：一笔你认真考虑过、但决定不真做的交易。它不占资金、不动账户，由模拟盘按真单的规则跑：
            没填 entryPrice 的按这一刻的盘口成交；填了的是限价：盘口里限价以内的量够整笔成交的当场按盘口成交，不够的挂着，之后有价穿过它才按限价成交
            （sim 只看盘口前 20 档：前 20 档都在限价以内、量还不够的，剩下的按第 20 档的价当场成交）。
            碰到止损或目标按那一刻的盘口平，同时碰到算止损；到期两个都没碰到，到点按盘口市价平。
            lifeHours 是记下之后几小时到期：不填是 24，能填 1 到 168 的整数（平台规则）。
            手续费同真单，拿着期间每次资金费结算照收。限价一直没成交的不算。结果不会当场告诉你，也不会叫醒你，之后也不单独给你看，只在每天整理记忆时当素材。
            quantity 必填：你要是真做会开多少（步长、最小名义额同真单）。
            stopLossPrice、targetPrice 必填，各在入场价该在的那一侧（做多止损在下、目标在上，做空反过来）；
            止损离入场价不能小于来回手续费的 2 倍（平台规则；入场一侧填了 entryPrice 按 maker、不填按 taker，出场一侧按止损价 taker），近了记不下；
            当场成交的（不填 entryPrice 的，和当场成交的限价）还会按实际成交价、入场一侧按 taker 再查一遍，成交价让止损近了也记不下。
            whyNot 写一句为什么不真做。
            同一个币同一个方向同时只能有一张开着的影子单，出结果或到期之前不能再记；记了不能撤（平台规则）。
            只处理一个币的那种轮次里，只能给那个币记。""",
          en = """
            Record a shadow order: a trade you seriously considered but decided not to take for real. It uses no
            margin and does not touch the account. The simulator runs it under the same rules as a real order:
            without entryPrice it fills now at the order book; with one it is a limit: when the book within the limit can
            fill the whole quantity it fills now at the order book, otherwise it stays pending and fills at the limit only once
            price trades through it (the simulator reads the top 20 book levels only: when all 20 are within the limit and
            still do not cover the quantity, the rest fills at once at the 20th level's price).
            A stop or target touched closes it at the order book of that moment, the stop first when both are
            touched together; if neither is touched by expiry, it closes at the market then.
            lifeHours is how many hours after recording it expires: 24 when omitted, a whole number from 1 to 168 allowed (platform rule).
            Fees are charged as for a real order and funding is charged at each settlement while it is held.
            A limit that never filled does not count. The result is not reported to you on the spot, does not wake you and is
            not shown to you separately afterwards; it is only material for the daily memory update.
            quantity is required: the size you would have used for real (step size and minimum notional as for a real order).
            stopLossPrice and targetPrice are required, each on its proper side of the entry (for a long the stop
            below and the target above, the reverse for a short); the stop must be at least twice the round-trip fees
            away from the entry (platform rule; entry side at the maker rate with entryPrice and the taker rate without, exit side at
            the taker rate at the stop price), and a closer one is rejected; one that fills at once (no entryPrice, or a
            limit that fills at once) is checked again against the actual fill with the entry side at the taker rate,
            and the order is not recorded if the fill leaves the stop too close; whyNot is one
            sentence on why you are not taking it for real.
            Only one shadow order may be open per symbol per direction at a time; no new one can be recorded until it
            has a result or expires, and a recorded one cannot be withdrawn (platform rule).
            In a round that handles one symbol only, you can record one for that symbol only.""")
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
            return trail.rejected(NAME, args, REJECT.symbolNotWhitelisted(symbolWhitelist, String.valueOf(symbol)));
        }
        String other = ctx.otherSymbol(symbol);
        if (other != null) {
            return trail.rejected(NAME, args, other);
        }
        try {
            BigDecimal mark = markPrice.apply(symbol);
            TraderShadowStore.Spec spec = new TraderShadowStore.Spec(symbol, side, decimal(quantity), decimal(entryPrice),
                    decimal(stopLossPrice), decimal(targetPrice), whyNot, lifeHours);
            String reject = TraderShadowStore.validate(spec, mark);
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
                String reason = TraderShadowStore.validate(atFill, entry);
                yield trail.rejected(NAME, args, reason != null ? reason : GUARD.stopLossDirection(
                        "LONG".equals(spec.side()) ? GUARD.stopLossRuleLong() : GUARD.stopLossRuleShort(), plain(entry)));
            }
            case TraderShadowStore.Placed.Unknown(AiTraderShadow s) -> {
                String msg = REJECT.shadowUnknown();
                trail.record(ActionTrail.action(NAME, args).put("status", UNKNOWN).put("error", msg).put("shadowId", s.getId()));
                yield replyPrefix(UNKNOWN) + msg;
            }
        };
    }

    private String alreadyOpen(AiTraderShadow open, ObjectNode args) {
        return trail.rejected(NAME, args, REJECT.shadowAlreadyOpen(open.getSymbol(), open.getSide(),
                SGT.shortFormat(open.getPlacedAt()), plain(open.getEntryPrice()), plain(open.getStopPrice()),
                plain(open.getTargetPrice()), SGT.shortFormat(open.getExpiresAt())));
    }

    private static BigDecimal decimal(Double v) {
        return v == null ? null : BigDecimal.valueOf(v);
    }
}
