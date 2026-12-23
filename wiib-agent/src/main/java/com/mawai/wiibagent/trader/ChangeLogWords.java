package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 变动记录（{@link ChangeLog}）的文案：开场白那一块的块头，和每一种变动那一行怎么写。只写时间、动作、价格、数量。 */
public interface ChangeLogWords {

    ChangeLogWords CHANGE = Texts.of(ChangeLogWords.class);

    @Text(zh = """
            【近 8 小时变动记录】（代码从订单、计划的修订史和你写下的看法里逐件列出，按币分开、按发生的先后排，同一分钟里也是；\
            影子单和盯盘条件不在这里）""",
          en = """
            [Change log, last 8h] (listed item by item by code from the orders, the plans' revision histories and the views you \
            wrote; by symbol, in the order things happened, within the same minute too; shadow orders and watch conditions are \
            not here)""")
    String recentHeader();

    @Text(zh = "- 没有变动",
          en = "- no changes")
    String none();

    @Text(zh = "- 这次没取到",
          en = "- could not be fetched this time")
    String unavailable();

    @Text(zh = "- {{time}} {{what}}",
          en = "- {{time}} {{what}}")
    String row(String time, String what);

    // 看法：变了的几项，每项一段；before 是「不确定→」这样带箭头的，本局第一次写的是空的
    @Text(zh = "看法 {{items}}{{price}}",
          en = "view {{items}}{{price}}")
    String view(String items, String price);

    @Text(zh = "{{name}} {{before}}{{after}}",
          en = "{{name}} {{before}}{{after}}")
    String viewItem(String name, String before, String after);

    @Text(zh = "，",
          en = ", ")
    String viewSep();

    @Text(zh = "（当时标记价 {{price}}）",
          en = " (mark price then {{price}})")
    String viewPrice(String price);

    @Text(zh = "挂单 {{side}} {{qty}} @{{price}}",
          en = "limit order placed {{side}} {{qty}} @{{price}}")
    String placed(String side, String qty, String price);

    // 三种开仓成交：仓位是它开出来的；计划里标着加仓的；同一次下单里晚一步成交的档
    @Text(zh = "开仓成交 {{side}} {{qty}} @{{price}}{{stop}}",
          en = "opened {{side}} {{qty}} @{{price}}{{stop}}")
    String opened(String side, String qty, String price, String stop);

    @Text(zh = "加仓成交 {{side}} {{qty}} @{{price}}{{stop}}",
          en = "added {{side}} {{qty}} @{{price}}{{stop}}")
    String added(String side, String qty, String price, String stop);

    @Text(zh = "同批成交 {{side}} {{qty}} @{{price}}{{stop}}",
          en = "same-batch entry filled {{side}} {{qty}} @{{price}}{{stop}}")
    String sameBatch(String side, String qty, String price, String stop);

    @Text(zh = "，止损 {{stop}}",
          en = ", stop {{stop}}")
    String withStop(String stop);

    @Text(zh = "撤单 {{side}} {{qty}} @{{price}}{{reason}}",
          en = "limit order cancelled {{side}} {{qty}} @{{price}}{{reason}}")
    String cancelled(String side, String qty, String price, String reason);

    @Text(zh = "（{{reason}}）",
          en = " ({{reason}})")
    String cancelledBecause(String reason);

    /** type 和 change 是修订史里原样的字：「移动止损」「46680→45640」 */
    @Text(zh = "{{type}} {{side}} {{change}}",
          en = "{{type}} {{side}} {{change}}")
    String moved(String type, String side, String change);

    @Text(zh = "{{manner}} {{side}} {{qty}} @{{price}}{{settled}}",
          en = "{{manner}} {{side}} {{qty}} @{{price}}{{settled}}")
    String closed(String manner, String side, String qty, String price, String settled);

    // 查询工具填错时回给它的话
    @Text(zh = "from、to 要写成新加坡时间 yyyy-MM-dd HH:mm，你给了 {{given}}",
          en = "from and to need to be Singapore time yyyy-MM-dd HH:mm, you gave {{given}}")
    String badTime(String given);

    @Text(zh = "from 要早于 to，你给的是从 {{from}} 到 {{to}}",
          en = "from needs to be earlier than to, you gave {{from}} to {{to}}")
    String badSpan(String from, String to);

    @Text(zh = "这一段里没有 {{given}} 的变动，它也不是可交易的币。symbol 要写完整的币码，可交易的是 {{tradable}}",
          en = "no changes for {{given}} in this stretch, and it is not a tradable symbol. symbol takes the full code; tradable: {{tradable}}")
    String unknownSymbol(String given, String tradable);

    /** 整仓了结的那一行才有；净盈亏已计入手续费与资金费 */
    @Text(zh = "，全部了结；{{opened}} 开，均价 {{entry}}，净盈亏 {{pnl}}",
          en = ", fully closed; opened {{opened}}, average entry {{entry}}, net PnL {{pnl}}")
    String settled(String opened, String entry, String pnl);
}
