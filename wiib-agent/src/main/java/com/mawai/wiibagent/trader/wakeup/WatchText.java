package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;

import static com.mawai.wiibagent.toolkit.Decimals.plain;
import static com.mawai.wiibagent.trader.wakeup.WatchWords.WATCH;
import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 盯盘条件的成文：命中的一句话（币、类型、价位 / 周期 / 时刻、命中价）、还在盯的条件本身、带的预案动作和它的执行结果。
 * 命中轮首行、【自上次唤醒以来】、承诺块、整理记忆的盯盘布防块共用
 */
public final class WatchText {

    private WatchText() {
    }

    /** 一条命中：币、类型、价位 / 周期 / 时刻、命中价；盯的是别的币的价格时，后面注明是为哪个币布的 */
    public static String detail(AiTraderWatch w, BigDecimal price) {
        String symbol = w.getSymbol();
        String hit = plain(price);
        String level = plain(w.getLevel());
        return switch (w.getKind()) {
            case AiTraderWatch.TOUCH_ABOVE -> WATCH.touchAbove(symbol, hit, level);
            case AiTraderWatch.TOUCH_BELOW -> WATCH.touchBelow(symbol, hit, level);
            case AiTraderWatch.CLOSE_ABOVE -> WATCH.closeAbove(symbol, w.getPeriod(), hit, level);
            case AiTraderWatch.CLOSE_BELOW -> WATCH.closeBelow(symbol, w.getPeriod(), hit, level);
            default -> WATCH.atTime(symbol, SGT.format(w.getAtTime()), hit);
        } + forTag(w);
    }

    /** 盯的是别的币的价格时的一句注明：为哪个币布的；盯的就是它自己返回空串 */
    public static String forTag(AiTraderWatch w) {
        return w.getForSymbol() == null || w.getForSymbol().equals(w.getSymbol()) ? ""
                : WATCH.forTag(w.getForSymbol());
    }

    /** 标了证伪线的一句注明：是为哪个币布的那个币看法的证伪线；没标返回空串。命中那一句、承诺块那一条后面接 */
    public static String falsifyTag(AiTraderWatch w) {
        return Boolean.TRUE.equals(w.getFalsifies())
                ? WATCH.falsifyTag(w.getForSymbol()) : "";
    }

    /** 一条还在盯的价格类条件本身：触及 X 以上 / 1h 收盘价在 X 或以上，承诺块用；AT_TIME 另有写法不走这儿 */
    public static String armed(AiTraderWatch w) {
        String level = plain(w.getLevel());
        return switch (w.getKind()) {
            case AiTraderWatch.TOUCH_ABOVE -> WATCH.armedTouchAbove(level);
            case AiTraderWatch.TOUCH_BELOW -> WATCH.armedTouchBelow(level);
            case AiTraderWatch.CLOSE_ABOVE -> WATCH.armedCloseAbove(w.getPeriod(), level);
            default -> WATCH.armedCloseBelow(w.getPeriod(), level);
        };
    }

    /** 条件带的预案动作一句话（命中后平台会做什么、做完叫不叫醒）；没带动作返回空串。承诺块用 */
    public static String action(AiTraderWatch w) {
        if (w.getActionJson() == null) {
            return "";
        }
        JsonNode a = MAPPER.readTree(w.getActionJson());
        String symbol = a.path("symbol").asString();
        String side = a.path("side").asString();
        return switch (a.path("type").asString()) {
            case AiTraderWatch.ACTION_MOVE_STOP -> WATCH.presetMoveStop(symbol, side, a.path("positionId").asString(),
                    plain(a.path("stopLossPrice").asDecimal()));
            case AiTraderWatch.ACTION_CLOSE -> WATCH.presetClose(symbol, side, a.path("positionId").asString(),
                    plain(a.path("closePercent").asDecimal()));
            default -> WATCH.presetCancelOrder(symbol, side, a.path("orderId").asString());
        };
    }

    /** 命中后念给模型的备注；预案执行过的，后面跟上做成了什么或者为什么没做成 */
    public static String note(AiTraderWatch w) {
        if (w.getActionOk() == null) {
            return w.getNote();
        }
        return w.getActionOk() ? WATCH.presetDone(w.getNote(), w.getActionResult())
                : WATCH.presetFailed(w.getNote(), w.getActionResult());
    }
}
