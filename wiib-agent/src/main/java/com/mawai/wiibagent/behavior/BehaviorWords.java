package com.mawai.wiibagent.behavior;

import com.mawai.wiibagent.i18n.Text;
import com.mawai.wiibagent.i18n.Texts;

/** 行为分析的文案：喂给模型的系统指令和段标题，推给用户看的进度，和没跑成时的说法。 */
public interface BehaviorWords {

    BehaviorWords BEHAVIOR = Texts.of(BehaviorWords.class);

    /** 一次性行为分析的系统指令。{{schema}} 由代码注入（BehaviorAnalysisReport 自动生成的 JSON Schema） */
    @Text(zh = """
            你是专业的用户行为分析师。下面会一次性给出该用户各维度的原始数据（JSON），请据此全面分析：
            1. 交易行为：加密货币现货、bStock 代币化美股、合约（分加密/大宗商品/TradFi 美股三个品类评述）、Prediction
            2. 风险画像：根据杠杆使用、破产历史判断风险等级(保守/稳健/激进/赌徒)
            3. 给出针对性建议

            某段数据形如 {"error": ...} 表示该维度这次没取到：对应数值填 0，并在建议里点明这块数据缺失，不要臆造。
            报告里所有文本字段（建议、风险等级、分类名等）一律用中文写。
            输出必须是严格符合下述 JSON Schema 的 JSON，不要输出任何其他文字：
            {{schema}}
            """,
          en = """
            You are a professional user-behaviour analyst. Below you get this user's raw data (JSON) for every
            dimension at once. Analyse all of it:
            1. Trading: crypto spot, bStock tokenized US equities, futures (comment on crypto / commodity /
               TradFi US-equity categories separately), Prediction
            2. Risk profile: judge the risk level (Conservative / Steady / Aggressive / Gambler) from leverage
               usage and bankruptcy history
            3. Give targeted, actionable suggestions

            A section shaped like {"error": ...} means that dimension could not be fetched this time: put 0 in the
            matching numbers and say in the suggestions that this data is missing. Never invent it.
            Write every text field of the report (suggestions, risk level, category labels, ...) in English.
            Output must be JSON strictly matching the JSON Schema below, and nothing else:
            {{schema}}
            """)
    String system(String schema);

    /** 用户消息开头，后面按段拼各维度原始数据 */
    @Text(zh = """
            分析用户#{{userId}}的全部行为数据，以下是该用户各维度的原始数据：
            """,
          en = """
            Analyse all behaviour data of user #{{userId}}. Here is this user's raw data per dimension:
            """)
    String intro(long userId);

    // 段标题，一个对应 sim 的一个 internal 端点；模型只靠它认这段 JSON 是什么
    @Text(zh = "用户基础信息（余额、冻结余额、破产次数、注册时间）",
          en = "User basics (balance, frozen balance, bankruptcy count, sign-up time)")
    String sectionUserProfile();

    @Text(zh = "实时资产概览（总资产、持仓市值、杠杆负债、盈亏，精确计算含实时价格）",
          en = "Live portfolio overview (total assets, position market value, margin debt, PnL; priced live)")
    String sectionPortfolioSummary();

    @Text(zh = "近30日资产快照（每日总资产与各品类盈亏趋势）",
          en = "Asset snapshots of the last 30 days (daily total assets and per-category PnL trend)")
    String sectionAssetSnapshots();

    @Text(zh = "加密货币交易统计（买入总额、卖出总额、持仓数、杠杆使用情况）",
          en = "Crypto spot trading stats (total bought, total sold, open positions, leverage usage)")
    String sectionCryptoStats();

    @Text(zh = "bStock(代币化美股)交易统计（持仓数、买入总额、卖出总额）",
          en = "bStock (tokenized US equities) trading stats (open positions, total bought, total sold)")
    String sectionBstockStats();

    @Text(zh = """
            合约交易统计（已实现盈亏、订单数、多空偏好、平均杠杆、止损率、爆仓次数，\
            含分品类拆解(crypto加密/commodity大宗金油/tradfi美股ETF)）""",
          en = """
            Futures trading stats (realized PnL, order count, long/short bias, average leverage, stop-loss rate, liquidation \
            count, broken down by category - crypto / commodity gold & oil / tradfi US-equity ETFs)""")
    String sectionFuturesStats();

    @Text(zh = "Prediction统计（参与次数、净盈亏、胜率、方向偏好）",
          en = "Prediction stats (entries, net PnL, win rate, direction bias)")
    String sectionPredictionStats();

    // 阶段进度：工具跑在对话里，这两条推给 SSE 让用户看见跑到哪了
    @Text(zh = "正在采集你的行为数据 {{done}}/{{total}}",
          en = "Collecting your behaviour data {{done}}/{{total}}")
    String progressCollecting(int done, int total);

    @Text(zh = "数据已齐，正在生成行为分析报告",
          en = "Data is in, writing the behaviour report")
    String progressAnalyzing();

    // 准入层的失败回执。它既回给模型（据此向用户解释），也可能被模型原样引用
    @Text(zh = "当前分析人数已满，请稍后再试",
          en = "Too many analyses running right now, try again shortly")
    String errorBusy();

    @Text(zh = "分析执行失败：{{msg}}",
          en = "Analysis failed to run: {{msg}}")
    String errorRunFailed(String msg);

    @Text(zh = "分析结果解析失败",
          en = "Could not parse the analysis result")
    String errorParseFailed();

    @Text(zh = "分析结果不完整，请重试",
          en = "The analysis came back incomplete, please retry")
    String errorIncomplete();
}
