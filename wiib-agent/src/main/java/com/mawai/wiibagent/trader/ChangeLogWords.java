package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 变动记录（{@link ChangeLog}）的文案：每个币段里那一块的块头，和每一种变动那一行怎么写。只写事实和它自己写过的原因。 */
public interface ChangeLogWords {

    ChangeLogWords CHANGE = Texts.of(ChangeLogWords.class);

    @Text(zh = "【近 24 小时你自己的开平仓和变动】",
          en = "[Your own opens and closes, last 24h, and other changes]")
    String header();

    @Text(zh = "- 24 小时内没有动过仓位，8 小时内没有别的变动",
          en = "- no position changes in the last 24h, no other changes in the last 8h")
    String none();

    @Text(zh = "- 这次没取到",
          en = "- could not be fetched this time")
    String unavailable();

    /** 一行几段拼成：开头写明是看法、挂单还是仓位，再是这一笔、单子的条件、做完之后什么样、原因；没有的那段是空的 */
    @Text(zh = "- {{time}} {{head}} {{what}}{{terms}}{{after}}{{note}}",
          en = "- {{time}} {{head}} {{what}}{{terms}}{{after}}{{note}}")
    String row(String time, String head, String what, String terms, String after, String note);

    // ==================== 开头 ====================

    @Text(zh = "看法",
          en = "view")
    String view();

    @Text(zh = "挂单 {{side}}",
          en = "limit order placed {{side}}")
    String placed(String side);

    /** 挂的时候这个币这个方向已经有仓位 */
    @Text(zh = "挂单 加仓 {{side}}",
          en = "limit order placed to add {{side}}")
    String placedToAdd(String side);

    @Text(zh = "撤单 {{side}}",
          en = "limit order cancelled {{side}}")
    String cancelled(String side);

    /** 动了仓位的都用它：what 是下面三种成交、了结方式，或者修订史里原样的「移动止损」 */
    @Text(zh = "仓位 {{what}} {{side}}",
          en = "position {{what}} {{side}}")
    String position(String what, String side);

    // 三种开仓成交：仓位是它开出来的；计划里标着加仓的；同一次下单里晚一步成交的档
    @Text(zh = "开仓",
          en = "opened")
    String opened();

    @Text(zh = "加仓",
          en = "added")
    String added();

    @Text(zh = "同批成交",
          en = "same-batch entry filled")
    String sameBatch();

    // ==================== 这一笔 ====================

    // 看法：变了的几项，每项一段；before 是「不确定→」这样带箭头的，本局第一次写的是空的
    @Text(zh = "{{name}} {{before}}{{after}}",
          en = "{{name}} {{before}}{{after}}")
    String viewItem(String name, String before, String after);

    @Text(zh = "，",
          en = ", ")
    String viewSep();

    @Text(zh = "{{qty}} @{{price}}",
          en = "{{qty}} @{{price}}")
    String lot(String qty, String price);

    // ==================== 单子的条件 ====================

    @Text(zh = "（当时标记价 {{price}}）",
          en = " (mark price then {{price}})")
    String viewPrice(String price);

    @Text(zh = "，止损 {{stop}}",
          en = ", stop {{stop}}")
    String withStop(String stop);

    /** 下单时写的论点标签和行情判断；老计划没有 */
    @Text(zh = "，{{play}}，行情 {{market}}",
          en = ", {{play}}, market {{market}}")
    String withThesis(String play, String market);

    /** 平台撤的单才有 */
    @Text(zh = "（{{reason}}）",
          en = " ({{reason}})")
    String cancelledBecause(String reason);

    // ==================== 做完之后 ====================

    @Text(zh = "；共 {{qty}}，均价 {{average}}",
          en = "; {{qty}} in total after it, average entry {{average}}")
    String total(String qty, String average);

    @Text(zh = "；还剩 {{qty}}",
          en = "; {{qty}} left")
    String left(String qty);

    /** 整仓了结的那一行才有；净盈亏已计入手续费与资金费 */
    @Text(zh = "；全部了结，{{opened}} 开，均价 {{entry}}，净盈亏 {{pnl}}",
          en = "; fully closed, opened {{opened}}, average entry {{entry}}, net PnL {{pnl}}")
    String settled(String opened, String entry, String pnl);

    // ==================== 原因 ====================

    /** 改看法、撤单、移止损止盈、平仓时它自己写的理由 */
    @Text(zh = "。原因：{{text}}",
          en = ". Reason: {{text}}")
    String because(String text);

    /** 下单时写的：这笔和它先前写的哪里对不上、为什么；写了「无」的没有 */
    @Text(zh = "。破例：{{text}}",
          en = ". Off plan: {{text}}")
    String offPlan(String text);

    // ==================== 查询工具填错时回给它的话 ====================

    @Text(zh = "from、to 要写成新加坡时间 yyyy-MM-dd HH:mm，你给了 {{given}}",
          en = "from and to need to be Singapore time yyyy-MM-dd HH:mm, you gave {{given}}")
    String badTime(String given);

    @Text(zh = "from 要早于 to，你给的是从 {{from}} 到 {{to}}",
          en = "from needs to be earlier than to, you gave {{from}} to {{to}}")
    String badSpan(String from, String to);

    @Text(zh = "这一段里没有 {{given}} 的变动，它也不是可交易的币。symbol 要写完整的币码，可交易的是 {{tradable}}",
          en = "no changes for {{given}} in this stretch, and it is not a tradable symbol. symbol takes the full code; tradable: {{tradable}}")
    String unknownSymbol(String given, String tradable);
}
