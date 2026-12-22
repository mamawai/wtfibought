package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 预案执行结果（{@link PresetExecutor}）：写进盯盘条件行、开场白和时间线的 PRESET 行，公开展示。 */
public interface PresetWords {

    PresetWords PRESET = Texts.of(PresetWords.class);

    @Text(zh = "{{symbol}} {{side}} 止损 {{from}}→{{to}}",
          en = "{{symbol}} {{side}} stop {{from}}→{{to}}")
    String movedStop(String symbol, String side, String from, String to);

    @Text(zh = "{{symbol}} {{side}} 市价平掉 {{qty}} @{{price}}",
          en = "{{symbol}} {{side}} closed {{qty}} at market @{{price}}")
    String closed(String symbol, String side, String qty, String price);

    @Text(zh = "{{symbol}} {{side}} 挂单 {{orderId}} 已撤",
          en = "{{symbol}} {{side}} order {{orderId}} cancelled")
    String cancelled(String symbol, String side, long orderId);

    @Text(zh = "动作指的那个仓位已经不在",
          en = "the position the action names is no longer there")
    String positionGone();

    @Text(zh = "新止损 {{stop}} 在现价 {{mark}} 的另一侧，挂上去会立刻触发，没有移",
          en = "the new stop {{stop}} is on the far side of the current price {{mark}} and would fire at once; not moved")
    String stopWrongSide(String stop, String mark);

    @Text(zh = "新止损 {{stop}} 比现挂的 {{current}} 松，没有移（平台规则）",
          en = "the new stop {{stop}} is looser than the resting one at {{current}}; not moved (platform rule)")
    String stopLooser(String stop, String current);

    @Text(zh = "指令发给交易所后没问到结果（{{cause}}），可能已经执行、也可能没有；先核对账户里的仓位和挂单，再决定要不要补做",
          en = """
            the instruction was sent to the exchange and no result came back ({{cause}}); it may or may not have been carried out. \
            Check the account's positions and resting orders before deciding whether to redo it""")
    String unknown(String cause);

    @Text(zh = "预案命中：{{detail}}。布它时的备注：{{note}}。平台执行：{{result}}",
          en = "Standing order fired: {{detail}}. Note written when it was set: {{note}}. Carried out by the platform: {{result}}")
    String timeline(String detail, String note, String result);
}
