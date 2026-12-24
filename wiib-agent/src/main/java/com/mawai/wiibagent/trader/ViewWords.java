package com.mawai.wiibagent.trader;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 看法对账（{@link TraderViews}）的文案：唤醒开场白里跟在每个币结论段下面的，和整理记忆素材里的那一块。都由代码算好，只列事实。 */
public interface ViewWords {

    ViewWords VIEW = Texts.of(ViewWords.class);

    /** 每个币段下面跟的看法对账（{@link TraderViews#facts}）；本局没写过 4h 方向的币没有 */
    @Text(zh = "  看法对账（代码按已收盘的 5m 算）：",
          en = "  View check (computed by code from closed 5m candles):")
    String header();

    @Text(zh = """
            \s - 现在的 4h 看法「{{dir}}」从 {{since}} 起没变过，这期间过了 {{n}} 个例行轮；这段时间价格 {{change}}（第一次写下那根 \
            5m 的收盘到最近一根已收盘 5m 的收盘）""",
          en = """
            \s - Your current 4h view "{{dir}}" has not changed since {{since}}, with {{n}} routine rounds passed since; price over \
            that time {{change}} (from the close of the 5m candle it was first written in to the last closed 5m close)""")
    String current(String dir, String since, int n, String change);

    /** 只列这个看法开始的那一轮和之后布下的；更早布的线是给先前的看法布的，不在这里 */
    @Text(zh = "  - 这个 4h 看法开始之后布下、已经命中的证伪线：{{rows}}",
          en = "  - Falsification lines set since this 4h view began that have been hit: {{rows}}")
    String falsified(String rows);

    @Text(zh = "{{time}} {{detail}}（{{setAt}} 那一轮布的）",
          en = "{{time}} {{detail}} (set in the {{setAt}} round)")
    String falsifiedRow(String time, String detail, String setAt);

    @Text(zh = "；",
          en = "; ")
    String falsifiedSep();

    /** 整理记忆素材里的那一块（{@link TraderViews#reviewBlock}）：这次整理的窗口里每轮结论写下的 4h 看法连着没变的各段 */
    @Text(zh = """
            【看法对账】（代码按这次整理的窗口里的例行轮算的，每个例行轮每个币算一次，共 {{n}} 次：那一轮结束时对这个币的看法，\
            这一轮没重写就按沿用上一次写的算。只许原样引用，禁止自行计算）""",
          en = """
            [VIEW CHECK] (worked out by code over the routine rounds in the window of this update, once per routine round per \
            symbol, {{n}} in all: your view of the symbol when that round ended, and a round that did not rewrite it counts as \
            keeping the one last written. Quote as is, never recompute)""")
    String reviewHeader(int n);

    @Text(zh = "各币 4h 看法连着同一个方向的各段（按先后，次数是这一段里的例行轮数；这段价格是第一个到最后一个那一刻所在 5m 的收盘涨跌）：",
          en = """
            Stretches in which each symbol's 4h view kept the same direction (in order; the count is the routine rounds in the \
            stretch; the price is the change from the 5m close at the first of them to that at the last):""")
    String reviewRuns();

    @Text(zh = "- {{symbol}} {{from}} → {{to}} {{dir}} {{n}} 次：这段价格 {{change}}",
          en = "- {{symbol}} {{from}} → {{to}} {{dir}} {{n}} times: price {{change}}")
    String reviewRun(String symbol, String from, String to, String dir, int n, String change);
}
