package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 一笔单子的几种叫法：怎么了结的、开仓时写的是什么行情。 */
public interface TradeWords {

    TradeWords TRADE = Texts.of(TradeWords.class);

    @Text(zh = "强平",
          en = "liquidated")
    String closedLiquidated();

    @Text(zh = "止损带走",
          en = "taken by stop")
    String closedStopLoss();

    @Text(zh = "止盈带走",
          en = "taken by take-profit")
    String closedTakeProfit();

    @Text(zh = "主动平仓",
          en = "closed by you")
    String closedManual();

    // 开仓时写的行情判断（marketState）的叫法，战绩块、事实表、整理记忆共用；老计划没写的叫"没写"
    @Text(zh = "单边",
          en = "trending")
    String marketStateTrending();

    @Text(zh = "震荡",
          en = "ranging")
    String marketStateRanging();

    @Text(zh = "说不准",
          en = "unsure")
    String marketStateUnsure();

    @Text(zh = "没写",
          en = "not written")
    String marketStateNone();
}
