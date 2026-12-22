package com.mawai.wiibagent.analysis;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

import java.math.BigDecimal;

/** 深度研判的文案：Bull∥Bear 辩论和 Judge 裁决的提示词，和过程轨上的阶段进度。 */
public interface DeepAnalysisWords {

    DeepAnalysisWords DEEP_ANALYSIS = Texts.of(DeepAnalysisWords.class);

    /** 子运行在过程轨与报告标注里的名字 */
    @Text(zh = "深研判 {{symbol}}",
          en = "Deep analysis {{symbol}}")
    String label(String symbol);

    @Text(zh = "无新闻上下文",
          en = "no news context")
    String noNews();

    @Text(zh = "无数据",
          en = "no data")
    String noIv();

    @Text(zh = """
            你是加密货币研判系统的做多辩手(Bull)。基于以下数据，严格站在"未来6-24小时偏多"立场构建最强论据。
            - 你的唯一目标是论证偏多情景，不要替对方辩护，不要自我质疑
            - 引用具体数据（如"资金费率 0.0003，而最近 30 分钟空头爆仓 120 万美元"）
            - 指出有利于多头的持仓结构、资金费、微结构信号""",
          en = """
            You are the long-side debater (Bull) of a crypto research system. From the data below, build the
            strongest possible case for "leaning long over the next 6-24 hours", and hold that line strictly.
            - Your only goal is to argue the bullish scenario: do not argue the other side, do not second-guess yourself
            - Cite concrete data (e.g. "funding rate 0.0003 while 1.2M USD of shorts were liquidated in the last 30 minutes")
            - Point out the positioning structure, funding and microstructure signals that favour longs""")
    String bullStance();

    @Text(zh = """
            你是加密货币研判系统的做空辩手(Bear)。基于以下数据，严格站在"未来6-24小时偏空或震荡"立场构建最强论据。
            - 你的唯一目标是论证偏空/震荡情景，不要替对方辩护，不要自我质疑
            - 引用具体数据（如"账户多空比 1.13、到了 24 小时最高，持仓量 1 小时增加 3%"）
            - 指出资金费率、持仓量、爆仓信号中不利于多头的部分""",
          en = """
            You are the short-side debater (Bear) of a crypto research system. From the data below, build the
            strongest possible case for "leaning short or range-bound over the next 6-24 hours", and hold that
            line strictly.
            - Your only goal is to argue the bearish/range scenario: do not argue the other side, do not second-guess yourself
            - Cite concrete data (e.g. "account long/short ratio 1.13, the 24h high, with open interest up 3% in an hour")
            - Point out the parts of funding, open interest and liquidation signals that work against longs""")
    String bearStance();

    @Text(zh = """
            {{stance}}

            {{data}}

            限300字，纯文字论述，不要返回JSON。""",
          en = """
            {{stance}}

            {{data}}

            Under 300 words, prose only, do not return JSON.""")
    String arguePrompt(String stance, String data);

    @Text(zh = "{{side}}辩手未能提供论据",
          en = "The {{side}} debater could not produce an argument")
    String argueFailed(String side);

    @Text(zh = """
            你是加密货币研判系统的裁判(Judge)。Bull 与 Bear 辩手已在完全隔离的环境中独立完成辩论。
            请综合原始数据与双方论据，产出一份"市场研判"——把信号综合成可读、可证伪的情景研判，
            并给出明确的涨跌方向判断：哪方证据更硬就旗帜鲜明地偏向哪方，
            概率分布要拉开差距体现你的倾向，不要为了显得中立把三情景摊平。

            ========== 原始数据 ==========
            {{data}}

            ========== 辩论论据 ==========
            【Bull辩手（做多方）】
            {{bull}}

            【Bear辩手（做空/观望方）】
            {{bear}}

            ========== 产出要求 ==========
            1. narrative：一段研判叙事(150字内)——先亮明方向观点，再给"若X兑现 → 未来Yh可能Z"的后果式人话
            2. bullPct/rangePct/bearPct：未来6-24h三情景概率，和必须等于100；按证据强弱拉开差距，
               体现你真实的方向倾向，不要习惯性输出接近均匀的分布
            3. noDirection：仅当多空证据确实势均力敌、给不出任何倾向时才设 true——这是例外不是默认
            4. invalidation：一句话反事实失效条件，必须可证伪，"若A则本研判作废"
            5. judgeReasoning：裁决推理(100字内)——谁的证据更具体、更有数据支撑

            {{format}}
            """,
          en = """
            You are the judge (Judge) of a crypto research system. Bull and Bear have debated independently,
            in complete isolation from each other.
            Weigh the raw data against both cases and produce one "market read" — signals synthesised into a
            readable, falsifiable scenario call — and state a clear directional verdict: lean openly towards
            whichever side has the harder evidence, and let the probability spread show that lean instead of
            flattening the three scenarios out to look neutral.

            ========== RAW DATA ==========
            {{data}}

            ========== DEBATE ==========
            [Bull (long side)]
            {{bull}}

            [Bear (short/range side)]
            {{bear}}

            ========== WHAT TO PRODUCE ==========
            1. narrative: one block of market read (under 150 words) — state the direction first, then the
               consequence in plain words: "if X plays out → Z is possible over the next Y hours"
            2. bullPct/rangePct/bearPct: probabilities of the three scenarios over the next 6-24h, summing to
               exactly 100. Spread them according to how strong the evidence is, showing your real lean
               instead of habitually printing something close to a uniform split
            3. noDirection: set true only when the evidence really is evenly matched and you can lean nowhere
               — the exception, not the default
            4. invalidation: one counterfactual invalidation condition, falsifiable, of the form "if A, this read is void"
            5. judgeReasoning: the verdict's reasoning (under 100 words) — whose evidence was more concrete and better backed by data

            {{format}}
            """)
    String judgePrompt(String data, String bull, String bear, String format);

    @Text(zh = """
            【市场数据】暂不可用
            【新闻上下文】{{news}}""",
          en = """
            [MARKET DATA] unavailable
            [NEWS CONTEXT] {{news}}""")
    String dataUnavailable(String news);

    @Text(zh = """
            【标的】{{symbol}} 现价={{price}}
            【衍生品与微结构读数】（各数据源的原始读数，没有加工成分数；字段含义同 market_snapshot）{{micro}}
            【期权IV】{{iv}}
            【新闻上下文】
            {{news}}""",
          en = """
            [SYMBOL] {{symbol}} last={{price}}
            [DERIVATIVES AND MICROSTRUCTURE READINGS] (raw readings per data source, not turned into scores; fields as in market_snapshot) {{micro}}
            [OPTION IV] {{iv}}
            [NEWS CONTEXT]
            {{news}}""")
    String dataContext(String symbol, BigDecimal price, String micro, String iv, String news);

    @Text(zh = "深研判 {{symbol}} 启动：Bull/Bear 并行辩论中（约需数分钟）",
          en = "Deep analysis of {{symbol}} started: Bull/Bear debating in parallel (a few minutes)")
    String progressStart(String symbol);

    @Text(zh = "Bull 多方论证完成",
          en = "Bull case complete")
    String progressBullDone();

    @Text(zh = "Bear 空方论证完成",
          en = "Bear case complete")
    String progressBearDone();

    @Text(zh = "辩论汇齐，Judge 裁决中",
          en = "Debate collected, Judge deliberating")
    String progressJudging();

    @Text(zh = "裁决完成，报告已回传",
          en = "Verdict in, report delivered")
    String progressJudged();
}
