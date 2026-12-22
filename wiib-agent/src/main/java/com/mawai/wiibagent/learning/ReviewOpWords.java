package com.mawai.wiibagent.learning;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/**
 * 【记忆更新】的段标记和行首固定词。{@link ReviewOutputParser} 只认这一轮用的那门语言的一套：
 * 提示词刚让模型用哪套，交回另一套就是格式失守。
 */
public interface ReviewOpWords {

    ReviewOpWords OP = Texts.of(ReviewOpWords.class);

    @Text(zh = "【记忆更新】",
          en = "[MEMORY UPDATES]")
    String updatesMark();

    @Text(zh = "新增",
          en = "ADD")
    String add();

    @Text(zh = "改写",
          en = "REWRITE")
    String rewrite();

    @Text(zh = "删除",
          en = "DELETE")
    String delete();

    /** 【记忆更新】下没有要写的行时，单独写的那一行 */
    @Text(zh = "本期无更新",
          en = "NO_UPDATES")
    String noUpdates();

    // 新增行的种类：真做过的单子来的行情经验、影子单来的没做的单子、自己的毛病
    @Text(zh = "行情经验",
          en = "MARKET")
    String kindMarket();

    @Text(zh = "没做的单子",
          en = "UNTAKEN")
    String kindUntaken();

    @Text(zh = "毛病",
          en = "MISTAKE")
    String kindMistake();

    // 行情：字段就是这三个词之一
    @Text(zh = "下跌",
          en = "DOWN")
    String regimeDown();

    @Text(zh = "上涨",
          en = "UP")
    String regimeUp();

    @Text(zh = "震荡",
          en = "RANGE")
    String regimeRange();

    // 对一条毛病的判定：这一期还有、这一期没有、没碰到相关的单子
    @Text(zh = "还有",
          en = "PRESENT")
    String verdictPresent();

    @Text(zh = "没有",
          en = "ABSENT")
    String verdictAbsent();

    @Text(zh = "没碰到",
          en = "NO_TRADE")
    String verdictNoTrade();

    /** 模型在经过前面自己写了这个词就剥掉，渲染时代码会加 */
    @Text(zh = "最近一次",
          en = "Latest")
    String latest();
}
