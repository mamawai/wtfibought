package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 固定收尾格式的标记：模型按它收尾，代码按它找结论块、看法块和等待行（{@link DecisionText}）。换语言就换这一套。 */
public interface MarkWords {

    MarkWords MARK = Texts.of(MarkWords.class);

    /** 方括号与 [SYMBOL] 段头同款；非拉丁字母，SEGMENT_TAG 不会把它认成币种段 */
    @Text(zh = "[本轮结论]",
          en = "[ROUND CONCLUSION]")
    String conclusion();

    /** 第一段末尾的看法块：下面按 [SYMBOL] 分段、每段一行看法，代码读它挑经验提醒（DecisionText.roundViews），只认这一轮的语言 */
    @Text(zh = "[本轮看法]",
          en = "[ROUND VIEWS]")
    String views();

    @Text(zh = "等待",
          en = "Waiting")
    String waiting();

    /** 模型有时写全"等待条件："：解析要两种都认，长的排前面（正则按先到先得） */
    @Text(zh = "等待条件",
          en = "Waiting for")
    String waitingLong();

    /** 等待行写了它就是"没在等什么"，动手前对照不念 */
    @Text(zh = "无",
          en = "none")
    String waitingNone();

    /** 单币轮这个币没变化时只写一行「BTCUSDT 无变化」里的那个词；段身只写了它的段按没写算，读的时候两门语言都认 */
    @Text(zh = "无变化",
          en = "unchanged")
    String unchanged();

    /** 看法行：每个币段的第一行，4h、24h 方向各三选一，行情类型三选一（TraderViews 落库对账）。读的时候两门语言都认，认不出的项按没写 */
    @Text(zh = "看法",
          en = "View")
    String view();

    @Text(zh = "看涨",
          en = "bullish")
    String viewDirUp();

    @Text(zh = "看跌",
          en = "bearish")
    String viewDirDown();

    @Text(zh = "不确定",
          en = "uncertain")
    String viewDirUnsure();

    @Text(zh = "单边",
          en = "trending")
    String viewRegimeTrending();

    @Text(zh = "震荡",
          en = "ranging")
    String viewRegimeRanging();

    @Text(zh = "说不准",
          en = "unsure")
    String viewRegimeUnsure();

    /** 看法行里行情类型前面的那个词，认行情类型那一项靠它 */
    @Text(zh = "行情",
          en = "market")
    String viewMarket();

    /** 看法行下面那一行：和上一次写的比改了什么、为什么（ai_trader_view.reason） */
    @Text(zh = "原因",
          en = "Reason")
    String viewReason();
}
