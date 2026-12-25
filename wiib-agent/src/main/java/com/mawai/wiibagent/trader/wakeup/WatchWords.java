package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 盯盘条件怎么说（{@link WatchText}）：命中的一句话、还在盯的条件本身、带的预案动作和它的执行结果。 */
public interface WatchWords {

    WatchWords WATCH = Texts.of(WatchWords.class);

    @Text(zh = "{{symbol}} 标记价 {{price}} 触及 {{level}} 以上",
          en = "{{symbol}} mark price {{price}} touched {{level}} or above")
    String touchAbove(String symbol, String price, String level);

    @Text(zh = "{{symbol}} 标记价 {{price}} 触及 {{level}} 以下",
          en = "{{symbol}} mark price {{price}} touched {{level}} or below")
    String touchBelow(String symbol, String price, String level);

    // 收盘类：只比这一根收盘价在价位哪一侧，不看上一根在哪
    @Text(zh = "{{symbol}} {{period}} 收盘价 {{price}}，在 {{level}} 或以上",
          en = "{{symbol}} {{period}} close {{price}} is at or above {{level}}")
    String closeAbove(String symbol, String period, String price, String level);

    @Text(zh = "{{symbol}} {{period}} 收盘价 {{price}}，在 {{level}} 或以下",
          en = "{{symbol}} {{period}} close {{price}} is at or below {{level}}")
    String closeBelow(String symbol, String period, String price, String level);

    @Text(zh = "{{symbol}} 到了你定的时刻 {{at}}，当时标记价 {{price}}",
          en = "{{symbol}} reached the moment you set, {{at}}; mark price then {{price}}")
    String atTime(String symbol, String at, String price);

    /** 盯的是别的币的价格时，接在命中那一句和承诺块那一条后面 */
    @Text(zh = "（为 {{symbol}} 布的）",
          en = " (set for {{symbol}})")
    String forTag(String symbol);

    /** 布的时候标了证伪线的，接在命中那一句和承诺块那一条后面 */
    @Text(zh = "（{{symbol}} 看法的证伪线）",
          en = " (falsification line of your {{symbol}} view)")
    String falsifyTag(String symbol);

    // 还在盯的价格类条件本身（承诺块用）
    @Text(zh = "触及 {{level}} 以上",
          en = "touch {{level}} or above")
    String armedTouchAbove(String level);

    @Text(zh = "触及 {{level}} 以下",
          en = "touch {{level}} or below")
    String armedTouchBelow(String level);

    @Text(zh = "{{period}} 收盘价在 {{level}} 或以上",
          en = "{{period}} close at or above {{level}}")
    String armedCloseAbove(String period, String level);

    @Text(zh = "{{period}} 收盘价在 {{level}} 或以下",
          en = "{{period}} close at or below {{level}}")
    String armedCloseBelow(String period, String level);

    // 预案：条件带的动作（接在承诺块那条条件后面），和命中后的执行结果（接在备注后面）
    @Text(zh = "；预案：命中后平台把 {{symbol}} {{side}}（positionId {{positionId}}）的止损移到 {{stop}}，不叫醒你",
          en = """
            ; standing order: when it fires the platform moves the stop of {{symbol}} {{side}} (positionId {{positionId}}) to \
            {{stop}}, without waking you""")
    String presetMoveStop(String symbol, String side, String positionId, String stop);

    @Text(zh = "；预案：命中后平台市价平掉 {{symbol}} {{side}}（positionId {{positionId}}）的 {{percent}}%，然后叫醒你",
          en = """
            ; standing order: when it fires the platform closes {{percent}}% of {{symbol}} {{side}} (positionId {{positionId}}) at \
            market, then wakes you""")
    String presetClose(String symbol, String side, String positionId, String percent);

    @Text(zh = "；预案：命中后平台撤掉 {{symbol}} {{side}} 挂单（orderId {{orderId}}），不叫醒你",
          en = """
            ; standing order: when it fires the platform cancels the {{symbol}} {{side}} pending order (orderId {{orderId}}), \
            without waking you""")
    String presetCancelOrder(String symbol, String side, String orderId);

    @Text(zh = "{{note}}｜预案已由平台执行：{{result}}",
          en = "{{note}} | standing order carried out by the platform: {{result}}")
    String presetDone(String note, String result);

    @Text(zh = "{{note}}｜预案没做成：{{result}}",
          en = "{{note}} | standing order did not complete: {{result}}")
    String presetFailed(String note, String result);
}
