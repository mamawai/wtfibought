package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 计划里公开展示的说法：入场档被撤的原因，和修订历史里的动作名。 */
public interface PlanWords {

    PlanWords PLAN = Texts.of(PlanWords.class);

    // 入场档被撤的原因：sim 的撤单原因码成文（TraderPlanStore.cancelReason），你自己撤单时写的理由不走这里
    @Text(zh = "仓位了结，平台撤单",
          en = "position fully closed; platform cancelled the entry")
    String cancelledGroupClosed();

    @Text(zh = "主动撤单，没记下理由",
          en = "cancelled voluntarily, no reason recorded")
    String cancelledUser();

    @Text(zh = "同一次下单里有别的档没下成，平台撤回",
          en = "another entry in the same call was not placed; platform withdrew this one")
    String cancelledWithdrawn();

    @Text(zh = "破产清理，平台撤单",
          en = "platform cancelled during bankruptcy cleanup")
    String cancelledBankrupt();

    @Text(zh = "触发时保证金不足，平台撤单",
          en = "platform cancelled at trigger time: insufficient margin")
    String cancelledMargin();

    @Text(zh = "触发时杠杆不符或超过档位限制，平台撤单",
          en = "platform cancelled at trigger time: leverage mismatch or over the notional bracket limit")
    String cancelledLeverage();

    @Text(zh = "触发时保护单价位过多，平台撤单",
          en = "platform cancelled at trigger time: too many protection prices")
    String cancelledProtectionLimit();

    @Text(zh = "触发时保证金模式冲突，平台撤单",
          en = "platform cancelled at trigger time: margin mode conflict")
    String cancelledMarginMode();

    @Text(zh = "全仓爆仓，平台撤单",
          en = "cross-margin liquidation; platform cancelled the entry")
    String cancelledCrossLiquidated();

    @Text(zh = "撤单原因未知",
          en = "cancellation reason unknown")
    String cancelledUnknown();

    // 计划修订历史里的动作名与"原本没有"的占位，同样公开展示
    @Text(zh = "撤单",
          en = "entry cancelled")
    String reviseCancelEntry();

    /** 改止损止盈时同组还挂着的档改得怎样，跟在修订的变化后面（PendingProtection.summary）；没有挂单不出现 */
    @Text(zh = "；同组挂单改了 {{updated}} 档，保留原样 {{retained}} 档，没改成 {{failed}} 档",
          en = "; pending orders in the group: {{updated}} updated, {{retained}} kept as they were, {{failed}} not changed")
    String reviseSyncedEntries(long updated, long retained, long failed);

    @Text(zh = "；仓位没确认改成",
          en = "; the position change was not confirmed")
    String revisePositionUnconfirmed();

    @Text(zh = "加仓",
          en = "added to position")
    String reviseAddOn();

    /** 加仓覆盖时旧论点进修订历史的留痕（TraderPlanStore.cover） */
    @Text(zh = "旧论点[{{playType}} / {{invalidation}}]被新论点覆盖",
          en = "old thesis [{{playType}} / {{invalidation}}] superseded by the new one")
    String reviseAddOnNote(String playType, String invalidation);

    /** 同一论点下另起一行的留痕（TraderPlanStore.reconcile）：旧仓了结后续立给新仓/挂单，或给间隙里又开又平的一笔补归档行 */
    @Text(zh = "续立",
          en = "carried over")
    String reviseCarry();

    @Text(zh = "旧仓 {{positionId}} 已了结",
          en = "position {{positionId}} closed")
    String reviseCarryChange(String positionId);

    @Text(zh = "同一论点下的下一笔仓位另起一行，论点与修订史继承",
          en = "next position under the same thesis gets its own row; thesis and revision history carried over")
    String reviseCarryReason();

    @Text(zh = "补立",
          en = "plan filed")
    String reviseFileNew();

    @Text(zh = "为无计划持仓补立计划",
          en = "filed a plan for a position that had none")
    String reviseFileNewNote();

    @Text(zh = "移动止损",
          en = "stop moved")
    String reviseMoveStop();

    @Text(zh = "移动止盈",
          en = "take-profit moved")
    String reviseMoveTarget();

    /** 平仓/减仓留痕（TradeTools.closePosition）：change 是平掉的数量，reason 是模型给的理由 */
    @Text(zh = "平仓",
          en = "closed")
    String reviseClose();

    @Text(zh = "无",
          en = "none")
    String reviseNone();

    /** 预案执行的留痕（PresetExecutor）：reason 是模型布这条预案时写的备注 */
    @Text(zh = "预案移止损",
          en = "stop moved by standing order")
    String revisePresetMoveStop();

    @Text(zh = "预案平仓",
          en = "closed by standing order")
    String revisePresetClose();
}
