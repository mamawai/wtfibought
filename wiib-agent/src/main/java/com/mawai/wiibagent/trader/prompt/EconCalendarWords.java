package com.mawai.wiibagent.trader.prompt;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 财经日历块（{@link EconCalendarAssembler}）：只给事实，怎么用交给委托人的指令和模型自己。 */
public interface EconCalendarWords {

    EconCalendarWords ECON_CALENDAR = Texts.of(EconCalendarWords.class);

    @Text(zh = """
            【财经日历】美国 High 级宏观事件（新加坡时间）。「刚公布」段是最近一根已收盘的心跳 K 线开盘以来公布的事件，\
            实际值相对预测、前值的偏差是本轮的新事实。""",
          en = """
            [Economic calendar] US high-impact macro events (Singapore time, UTC+8). The 'Just released' section holds the events \
            released since the open of the latest closed heartbeat candle; how the actual compares with forecast and previous is \
            this round's new fact.""")
    String header();

    /** 等待闸刚拿到的实际值 */
    @Text(zh = "刚公布：",
          en = "Just released:")
    String justPublished();

    @Text(zh = "已公布（过去3天）：",
          en = "Released (last 3 days):")
    String published();

    @Text(zh = "即将公布（未来 48 小时）：",
          en = "Upcoming (next 48 hours):")
    String upcoming();

    @Text(zh = "实际:",
          en = "actual:")
    String actual();

    @Text(zh = "实际:暂缺",
          en = "actual:pending")
    String actualPending();

    @Text(zh = "预测:",
          en = "forecast:")
    String forecast();

    @Text(zh = "前值:",
          en = "previous:")
    String previous();
}
