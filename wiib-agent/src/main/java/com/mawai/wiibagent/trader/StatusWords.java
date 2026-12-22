package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 落库的几句话：写进 ai_trader_decision.error / reasoning 与 ai_trader.paused_reason。
 * 全部公开展示在竞技场时间线与 trader 面板上，按 trader 委托人的语言写入。
 */
public interface StatusWords {

    StatusWords STATUS = Texts.of(StatusWords.class);

    @Text(zh = "触发过晚（K线信号迟到），距下一边界不足{{seconds}}s，放弃本轮",
          en = "Triggered too late (the candle signal arrived late) - less than {{seconds}}s to the next boundary, this round is skipped")
    String lateTrigger(int seconds);

    @Text(zh = "唤醒超时({{seconds}}s)",
          en = "Wake-up timed out ({{seconds}}s)")
    String wakeTimeout(long seconds);

    @Text(zh = "服务更新，这一轮提前收尾",
          en = "Service update - this round was cut short")
    String wakeInterrupted();

    @Text(zh = "达单轮模型调用上限({{limit}})，提前收束",
          en = "Hit the per-round model-call limit ({{limit}}), cut short")
    String callLimit(int limit);

    @Text(zh = "账户权益已低于爆仓终局线，本局结束。可在配置页重置开新一局。",
          en = """
            Account equity has fallen below the liquidation floor; this round is over. You can reset and start a new round on the \
            config page.""")
    String liquidatedReasoning();

    @Text(zh = "爆仓终局：权益低于初始资金1%",
          en = "Liquidated: equity below 1% of the initial balance")
    String liquidatedReason();

    @Text(zh = "API key 无效或已失效，请更新端点配置后重新启动",
          en = "The API key is invalid or has expired - update the endpoint config and start it again")
    String keyInvalid();

    @Text(zh = "连续{{n}}次唤醒失败: {{error}}",
          en = "{{n}} consecutive wake-up failures: {{error}}")
    String consecutiveFailures(int n, String error);

    /** 用户自己按的暂停，不是故障 */
    @Text(zh = "手动暂停",
          en = "Paused by hand")
    String pausedManually();

    /** 保险丝在工具边收束、模型一句正文都没写时的占位（公开在时间线上） */
    @Text(zh = "本轮模型全程只在调用工具，没有产出决策正文。",
          en = "This round the model only ever called tools and produced no decision text.")
    String noReasoning();
}
