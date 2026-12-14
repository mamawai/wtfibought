package com.mawai.wiibagent.i18n;

import java.util.Map;
import com.mawai.wiibagent.replay.ReplayCoachRequest;
import com.mawai.wiibagent.replay.ReplayCoachPrompts;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderExperience;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.learning.ExperienceLedger;
import com.mawai.wiibagent.learning.ExperienceOpParser;
import com.mawai.wiibagent.learning.ReviewMaterialAssembler;
import com.mawai.wiibagent.learning.Ruler;
import com.mawai.wiibagent.learning.WatchRounds;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TradeRecordService;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.prompt.PlayStatsAssembler;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderRiskConfig;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 交易链三处提示词的双语契约。三条底线，每条对应一类"上线才发现"的事故：
 * <ul>
 *   <li><b>英文用户不许收到一个中文字</b>——逐码点扫 CJK。提示词里混一段中文，模型多半会跟着
 *       用中文回答，产出直接串语言；靠肉眼看是看不全的（段名藏在代码拼接里）。</li>
 *   <li><b>中文侧的关键约束一条都不许在搬家时丢</b>——这批是"外置 + 加英文版"，不是重写中文提示词。
 *       钉住的是行为约束句，不是文案措辞。</li>
 *   <li><b>分隔符按语言认对应那一套</b>——见 {@code PromptMarkParsingTest}（要包内可见的
 *       parse/userPrompt，放在 learning 包里）。</li>
 * </ul>
 */
class PromptI18nTest {

    private static final long FROM = 1785110400000L;
    private static final long TO = FROM + 86_400_000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderPlan.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderView.class);
    }

    private final PromptCatalog prompts = new PromptCatalog();
    private final ReplayCoachPrompts coach = new ReplayCoachPrompts(prompts);

    /** 逐码点扫 CJK 的实现在 {@link PromptI18nAssertions}：唤醒开场白那条钉子在 trader 包，两边共用一份 */
    private static void assertNoCjk(String label, String text) {
        PromptI18nAssertions.assertNoCjk(label, text);
    }

    // ==================== ① 英文用户拿到的提示词零中文 ====================

    @Test
    void 英文trader提示词全文无中文() {
        TraderPromptAssembler assembler =
                new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class));
        AiTrader t = enTrader();
        t.setMemory("突破回踩不守住颈线就别追。");            // 旧笔记是中文：原样注入不算违规
        t.setCustomPrompt("Breakouts only.");
        t.setOwnerNote("Watch CPI tonight.");
        t.setOwnerNoteRounds(3);
        t.setWakeWindow("21:00-08:30");

        String full = assembler.assemble(t, AgentLang.EN);
        // 用户自己写的字与旧笔记原样注入，扫描前剥掉——它们本来就不该被翻译
        String platform = full.replace(t.getMemory(), "");
        assertNoCjk("英文 trader 提示词", platform);
        // 留言段走开场白不走 system：段头/亲笔提示/footer 同样零中文
        assertNoCjk("英文留言段", assembler.ownerNoteBlock(t, AgentLang.EN));

        // 各条件分支的片段也得干净：单仓 / 禁双开
        AiTrader strict = enTrader();
        strict.setAllowMultiPosition(false);
        strict.setAllowHedge(false);
        assertNoCjk("英文 trader 模板（严格档）", assembler.platformTemplate(
                AgentLang.EN, "4h", "BTCUSDT", TraderRiskConfig.of(strict), "21:00-08:30"));
    }

    @Test
    void 英文reviewer提示词与素材块全文无中文() {
        assertNoCjk("英文 reviewer 系统提示词", prompts.get(AgentLang.EN, "reviewer.system"));
        assertNoCjk("英文 reviewer 收尾指令", prompts.get(AgentLang.EN, "reviewer.label.closing"));
        assertNoCjk("英文 reviewer 输出语言硬收尾",
                prompts.get(AgentLang.EN, "reviewer.label.outputLanguage"));

        ReviewMaterialAssembler.ReviewMaterial m = enMaterial();
        assertNoCjk("英文战绩表", m.statsBlock());
        assertNoCjk("英文论点战绩", m.playStatsBlock());
        assertNoCjk("英文本批单子", m.casesBlock());
        assertNoCjk("英文行情", m.marketBlock());
        assertNoCjk("英文账本", m.ledgerBlock());
        assertNoCjk("英文看法对账", m.viewBlock());
        assertThat(m.viewBlock()).startsWith("[VIEW CHECK]").contains("- BTCUSDT ").contains(" bullish 1 times");
        // 单笔复盘正文和它的归类都进了素材
        assertThat(m.casesBlock()).contains("  Debrief (written 24h after the close):\n    Path: ran straight to the target\n");
        assertThat(m.ledgerBlock()).contains("This batch's trades the debriefs sorted here: UNDER [1] BTCUSDT LONG BREAKOUT ");
    }

    @Test
    void 英文debrief提示词与标签全文无中文() {
        for (String key : List.of("debrief.system", "debrief.mark.body", "debrief.mark.classify",
                "debrief.label.ownerInstructions", "debrief.label.ownerInstructionsEmpty", "debrief.label.closing",
                "debrief.label.outputLanguage", "debrief.label.roundsHeader", "debrief.label.roundsNone",
                "debrief.label.noAction", "debrief.label.ledgerEmpty", "debrief.label.citedNone",
                "debrief.error.emptyOutput", "debrief.error.noClassify",
                "tool.round_detail", "tool.trade_history", "tool.news_archive")) {
            assertNoCjk("英文 " + key, prompts.get(AgentLang.EN, key));
        }
        assertNoCjk("英文事实表块头", prompts.get(AgentLang.EN, "debrief.label.factsHeader",
                Map.of("guide", prompts.get(AgentLang.EN, "reviewer.label.caseGuide"))));
        // 各轮块的标签，有的带占位符，取原文看
        for (String key : List.of("roundTitle", "roundScope", "roundOverlap", "roundOpening", "roundPosition", "positionNotYet", "positionGone",
                "pendingEntries", "account", "roundActions", "actionArgs", "actionReceipt", "actionFailed", "closedMidRound",
                "roundWatches", "stageText", "wholeText", "beforeConclusion", "roundOverall", "roundSymbol",
                "symbolAbsent", "notSegmented", "closedMark")) {
            assertNoCjk("英文 debrief.label." + key, prompts.bundle.find(AgentLang.EN, "debrief.label." + key));
        }
    }

    /** 单笔复盘各轮标题行里的唤醒类型：五种唤醒加预案执行，两门语言都得有叫法 */
    @Test
    void debrief各轮标题的唤醒类型两门语言都有叫法() {
        List<String> kinds = new java.util.ArrayList<>(AiTraderDecision.WAKE_KINDS);
        kinds.add(AiTraderDecision.KIND_PRESET);
        for (String kind : kinds) {
            String key = "debrief.label.kind." + kind.toLowerCase(java.util.Locale.ROOT);
            assertThat(prompts.get(AgentLang.ZH, key)).as("中文 " + key).isNotBlank();
            assertNoCjk("英文 " + key, prompts.get(AgentLang.EN, key));
        }
    }

    @Test
    void 英文chat全链路提示词与过程文案全文无中文() {
        for (String key : List.of("chat.cancelledNote", "chat.cancelledEmpty",
                "chat.childRun.started", "chat.childRun.refused.disabled", "chat.childRun.refused.busy",
                "chat.childRun.timeout", "chat.childRun.empty", "chat.childRun.status.done", "chat.childRun.status.failed",
                "chat.wake.instruction", "chat.wake.header",
                "chat.delegate.unknownWorker", "chat.delegate.emptyBrief",
                "chat.worker.researcher", "chat.worker.analyst", "chat.worker.label.researcher", "chat.worker.label.analyst",
                "tool.delegate",
                "chat.deferred.prefix", "chat.hitl.label", "chat.hitl.reason", "chat.hitl.notExecuted",
                "chat.hitl.resumeMessage", "chat.form.wake", "chat.form.review", "chat.form.note",
                "chat.compact.instruction", "chat.compact.preamble", "chat.compact.progress",
                "chat.deepAnalysis.noNews", "chat.deepAnalysis.noIv",
                "chat.deepAnalysis.bullStance",
                "chat.deepAnalysis.bearStance",
                "chat.deepAnalysis.progress.bullDone", "chat.deepAnalysis.progress.judging",
                "chat.deepAnalysis.progress.judged", "chat.outputLanguage",
                "chat.turn.timePrefix", "chat.turn.questionPrefix",
                "chat.traderQuery.wakeWindowAllDay", "chat.traderQuery.memoryNote",
                "chat.traderQuery.kindNote",
                "chat.traderQuery.planNote", "chat.traderQuery.tradeNote", "chat.traderQuery.noTrader",
                "chat.traderQuery.listNote", "chat.traderQuery.notPicked",
                "llm.callLimit.notExecuted",
                "tool.run_deep_analysis", "tool.news_search", "tool.web_search",
                // 已搬进词表的工具描述：英文侧不许混中文
                "tool.market_snapshot", "tool.option_iv", "tool.funding_history", "tool.orderbook_depth",
                "tool.klines", "tool.indicators", "tool.kline_structure", "tool.derivatives_history",
                "tool.econ_calendar", "tool.whale_positions", "tool.cross_asset_snapshot", "tool.fund_flows",
                "tool.price_reach",
                "tool.trader_list", "tool.trader_overview", "tool.trader_positions", "tool.trader_decisions",
                "tool.trader_plans", "tool.trader_trades",
                "tool.wake_trader", "tool.review_trader_now", "tool.leave_note_to_trader",
                "tool.get_account", "tool.open_position", "tool.close_position",
                "tool.set_stop_loss", "tool.set_take_profit", "tool.write_plan", "tool.cancel_order")) {
            assertNoCjk("英文 " + key, prompts.get(AgentLang.EN, key));
        }
        // 带占位符的那些：真填一遍再扫，模板里的中文标点藏在占位符两边。
        // 主 agent 两版新闻条款（有无联网搜索）都要扫，哪版被建出来取决于用户端点配置
        assertNoCjk("英文主 agent(search)", main(AgentLang.EN, "chat.newsRule.search"));
        assertNoCjk("英文主 agent(noSearch)", main(AgentLang.EN, "chat.newsRule.noSearch"));
        assertNoCjk("英文补答标头",
                prompts.get(AgentLang.EN, "chat.deferred.header", Map.of("question", "btc?")));
        assertNoCjk("英文后台任务标注", prompts.get(AgentLang.EN, "chat.childRun.tag",
                Map.of("id", "1", "label", "research", "status", "done")));
        assertNoCjk("英文后台任务上限拒因", prompts.get(AgentLang.EN, "chat.childRun.refused.limit", Map.of("limit", 3)));
        assertNoCjk("英文深研判子运行名", prompts.get(AgentLang.EN, "chat.deepAnalysis.label", Map.of("symbol", "BTCUSDT")));
        assertNoCjk("英文 HITL 待确认", prompts.get(AgentLang.EN, "chat.hitl.pendingMessage",
                Map.of("label", "deep analysis", "reason", "3 calls")));
        assertNoCjk("英文 HITL 已拒绝", prompts.get(AgentLang.EN, "chat.hitl.rejectedReply",
                Map.of("label", "deep analysis")));
        assertNoCjk("英文 HITL 一次一个", prompts.get(AgentLang.EN, "chat.hitl.oneAtATime",
                Map.of("label", "deep analysis")));
        assertNoCjk("英文表单回执", prompts.get(AgentLang.EN, "chat.form.opened", Map.of("label", "wake-up")));
        assertNoCjk("英文表单回执（失败）",
                prompts.get(AgentLang.EN, "chat.form.failed", Map.of("label", "wake-up")));
        assertNoCjk("英文深研判辩论提示词", prompts.get(AgentLang.EN, "chat.deepAnalysis.arguePrompt",
                Map.of("stance", "bull", "data", "d")));
        assertNoCjk("英文深研判裁决提示词", prompts.get(AgentLang.EN, "chat.deepAnalysis.judgePrompt",
                Map.of("data", "d", "bull", "b", "bear", "b", "format", "{}")));
        assertNoCjk("英文深研判数据块", prompts.get(AgentLang.EN, "chat.deepAnalysis.dataContext",
                Map.of("symbol", "BTCUSDT", "price", "1", "micro", "m", "iv", "i", "news", "n")));
        assertNoCjk("英文轮起始标记", prompts.get(AgentLang.EN, "chat.turn.timeMark",
                Map.of("time", "2026-08-18 14:32")));
        assertNoCjk("英文唤醒时段说明", prompts.get(AgentLang.EN, "chat.traderQuery.wakeWindowNote",
                Map.of("window", "21:00-08:30")));
        assertNoCjk("英文杠杆区间", prompts.get(AgentLang.EN, "chat.traderQuery.leverage",
                Map.of("min", 3, "max", 20)));
        assertNoCjk("英文 kind 参数说明", prompts.get(AgentLang.EN, "chat.traderQuery.unknownKind",
                Map.of("kind", "RETRO")));
        assertNoCjk("英文点名不中", prompts.get(AgentLang.EN, "chat.traderQuery.unknownName",
                Map.of("name", "Gamma")));
        assertNoCjk("英文只能查它", prompts.get(AgentLang.EN, "chat.traderQuery.onlyThis",
                Map.of("name", "Alpha")));
        assertNoCjk("英文加仓覆盖留痕", prompts.get(AgentLang.EN, "trader.revise.addOnNote",
                Map.of("playType", "BREAKOUT", "invalidation", "loses 99000")));
    }

    /** 翻译是平台后台任务（没有"当前用户"）：提示词整篇取英文，混一个中文字都可能把译文带回中文 */
    @Test
    void 英文翻译提示词与快讯行模板全文无中文() {
        assertNoCjk("英文翻译提示词", prompts.get(AgentLang.EN, "news.translate",
                Map.of("flashes", "id=1 TITLE: t BODY: b")));
        assertNoCjk("英文快讯行模板", prompts.get(AgentLang.EN, "news.flashLine",
                Map.of("id", 1, "title", "t", "content", "b")));
    }

    @Test
    void 英文coach系统提示词与成文全文无中文() {
        assertNoCjk("英文 coach 盘面提示", coach.system(hintRequest(), AgentLang.EN));
        assertNoCjk("英文 coach 整局评估", coach.system(reviewRequest(), AgentLang.EN));
        assertNoCjk("英文 coach 盘面成文", coach.user(hintRequest(), AgentLang.EN));
        assertNoCjk("英文 coach 评估成文", coach.user(reviewRequest(), AgentLang.EN));
        assertNoCjk("英文 coach 校验文案",
                coach.validate(new ReplayCoachRequest("CHAT", null, "BTCUSDT", 60, false, null,
                        List.of(new ReplayCoachRequest.Bar("x", 1, 2, 0.5, 1.5, 10)),
                        null, null, null, null), AgentLang.EN));
    }

    // ==================== ② 中文侧的关键约束一条不丢 ====================

    /** trader 模板只讲事实：各钉一句事实锚点，观点句一句不许回来——搬家时丢哪条都在这里红 */
    @Test
    void 中文trader模板只讲事实不带观点() {
        String p = new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class))
                .platformTemplate(AgentLang.ZH, "1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null);

        assertThat(p)
                .as("① 身份与环境").contains("职业加密货币永续合约交易员").contains("无记忆的独立会话")
                .as("① 目标、边界、偏好归主人指令").contains("以文末「主人的交易指令」为准").contains("指令没覆盖到的，你自己定")
                .as("② 事实块读法与账户刷新").contains("各个事实块的读法").contains("get_account 确认变化")
                .as("② 按唤醒类型写的流程不在系统提示词里").doesNotContain("都分三段").doesNotContain("非例行轮处理触发涉及的币")
                .as("② 护栏事实").contains("护栏会拒绝的动作").contains("计划不可改写")
                // ③ 模板里只留一行指针（标记同源），格式本体是系统强制块，在 assemble 里另验
                .as("③ 固定收尾格式").contains("[本轮结论]").contains("固定收尾格式")
                // 观点句：单问题框架、默认 HOLD、退出路数、撕毁计划、同向放大、磨损——一句都不许回来
                .doesNotContain("只需要回答一个问题").doesNotContain("计划需要改变吗")
                .doesNotContain("退出只有四条路").doesNotContain("撕毁").doesNotContain("浮亏不是平仓理由")
                .doesNotContain("同一笔风险放大").doesNotContain("磨损越快").doesNotContain("HOLD")
                .doesNotContain("纪律：").doesNotContain("分析流程");
        // ④ 在 assemble 的拼接段里（模板之外）；⑤ 的留言段走开场白（ownerNoteBlock），system 里一个字不留
        AiTrader t = new AiTrader();
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        t.setCustomPrompt("只做突破");
        t.setOwnerNote("今晚有 CPI");
        t.setOwnerNoteRounds(2);
        t.setId(7L);
        TraderPromptAssembler assembler =
                new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class));
        String full = assembler.assemble(t, AgentLang.ZH);
        assertThat(full.indexOf("————— 主人的交易指令"))
                .as("④ 主人指令放模板之后并明示优先级").isGreaterThan(full.indexOf("收尾：最后必须"));
        assertThat(full).contains("听主人的").contains("不在可覆盖范围");
        assertThat(full).as("③ 固定收尾格式本体：系统强制块，按真实币种生成段头")
                .contains("固定收尾格式（系统强制").contains("\n[本轮结论]\n").contains("\n[BTCUSDT]\n看法：")
                .contains("判断：").contains("动作：").contains("等待：");
        assertThat(full).as("⑤ 留言不进 system（模板正文提到「主人的留言」是开场白清单，段头才是注入痕迹）").doesNotContain("————— 主人的留言").doesNotContain("今晚有 CPI");
        assertThat(assembler.ownerNoteBlock(t, AgentLang.ZH))
                .contains("今晚有 CPI").contains("本次之后还会出现 1 次")
                .as("⑤ 举证责任倒置：执行不需要理由，否决只认数字，结论里单起一行对账（旧「尽量考虑履行/观点不成立」是万能借口）")
                .contains("执行不需要理由").contains("不引数字的反对视为没有反对").contains("主人留言：已执行")
                .doesNotContain("尽量考虑履行").doesNotContain("观点不成立").doesNotContain("不是常驻规则");
    }

    /** 英文模板同样只讲事实：锚事实句、反锚观点句——英文侧把观点句写回去不能全绿 */
    @Test
    void 英文trader模板只讲事实不带观点() {
        String p = new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class))
                .platformTemplate(AgentLang.EN, "1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null);

        assertThat(p)
                .contains("fresh session with no memory")
                .contains("follow \"Your owner's trading instructions\"")
                .contains("how to read the fact blocks")
                .doesNotContain("all have three parts").doesNotContain("Triggered rounds cover")
                .contains("Actions the guard rejects").contains("plans cannot be rewritten")
                .doesNotContain("only one question").doesNotContain("four ways out")
                .doesNotContain("tearing up").doesNotContain("HOLD")
                .doesNotContain("Discipline:").doesNotContain("Analysis flow");
    }

    /** 统一复盘的事实纪律三件套 */
    @Test
    void 中文reviewer保住事实纪律三条() {
        String p = prompts.get(AgentLang.ZH, "reviewer.system");
        assertThat(p)
                .as("① 数字只许引用事实表").contains("所有数字只许引用事实表里的，禁止自算或美化")
                .contains("战绩一行只许原样复述")
                .as("② 不逐笔重做；编号归类行只补单笔复盘之后才新增的条目").contains("不要逐笔重做")
                .contains("某笔下面列了「做这笔单笔复盘时还没有的条目」的").contains("除此之外不写编号归类行，写了也不算数")
                .as("③ 不抄指令、不继承旧教训").contains("主人指令里的规定不能当假设写进账本")
                .contains("上期的教训不许重抄")
                .contains("【本期复盘】").contains("【经验更新】");
    }

    /** 单笔复盘的纪律：数字只许引用、分清当时和之后、只判这一笔、归类不看赚亏 */
    @Test
    void 中文debrief保住四条纪律() {
        assertThat(prompts.get(AgentLang.ZH, "debrief.system"))
                .as("① 数字只许引用").contains("数字只许引用事实表和工具回执里的，禁止自算或美化")
                .as("② 当时和之后分开").contains("平仓之后的走势和消息只能用来解释结果，不能用来说当时该怎么做")
                .as("③ 只判这一笔").contains("不提\"下次改什么\"，不提新规矩")
                .as("④ 归类不看赚亏").contains("不看这笔最后赚了还是亏了")
                .contains("【单笔复盘】").contains("【归类】");
    }

    /** 不提运气：复盘赢单只问对在哪；论点战绩脚注（trader 和复盘都会看到）只说小样本不能当规律 */
    @Test
    void 复盘与论点战绩脚注不提运气() {
        for (String key : List.of("reviewer.system", "debrief.system", "trader.label.playStatsFooter")) {
            assertThat(prompts.get(AgentLang.ZH, key)).as(key).doesNotContain("运气");
            assertThat(prompts.get(AgentLang.EN, key)).as(key).doesNotContainIgnoringCase("luck");
        }
    }

    /** 两处都要显式交代"笔记可能是另一门语言，照读照用，输出用当前语言" */
    @Test
    void 两处提示词都交代了跨语言笔记() {
        assertThat(new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class))
                .platformTemplate(AgentLang.ZH, "1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null))
                .contains("可能是另一门语言写的").contains("本轮输出一律用中文");
        assertThat(prompts.get(AgentLang.ZH, "reviewer.system")).contains("可能是另一门语言写的");
        assertThat(prompts.get(AgentLang.EN, "reviewer.system")).contains("another language");
    }

    /** 解析器靠行首固定词和标记词分流：同一门语言里标记词 / 格子词 / 方向词各组内不许撞 */
    @Test
    void 解析固定词各组内互不相同() {
        for (AgentLang lang : AgentLang.values()) {
            assertDistinct(lang, "标记词", "reviewer.op.under", "reviewer.op.miscited", "reviewer.op.kept",
                    "reviewer.op.broken", "reviewer.op.none");
            assertDistinct(lang, "格子词", "reviewer.op.slot.entry", "reviewer.op.slot.failDef", "reviewer.op.slot.failHandle",
                    "reviewer.op.slot.profitHandle", "reviewer.op.slot.risk", "reviewer.op.slot.exec");
            assertDistinct(lang, "方向词", "reviewer.op.dir.opportunity", "reviewer.op.dir.restriction", "reviewer.op.dir.execution");
        }
    }

    private void assertDistinct(AgentLang lang, String group, String... keys) {
        List<String> words = java.util.Arrays.stream(keys)
                .map(k -> prompts.get(lang, k).strip().toLowerCase(java.util.Locale.ROOT)).toList();
        assertThat(words).as("%s %s", lang.code(), group).doesNotHaveDuplicates();
    }

    /** 英文侧不是漏翻回落：两门语言的同一 key 一字不差就说明英文没写 */
    @Test
    void 三个域的英文词表都真有自己的文案() {
        for (String key : List.of("trader.template", "trader.label.memory", "trader.mark.conclusion",
                "reviewer.system", "reviewer.mark.updates", "reviewer.label.statsHeader",
                "tool.run_deep_analysis", "tool.news_search", "tool.web_search", "tool.delegate",
                "chat.main", "chat.newsRule.search", "chat.newsRule.noSearch",
                "chat.worker.researcher", "chat.worker.analyst", "chat.wake.instruction",
                "chat.compact.instruction", "chat.compact.preamble", "chat.deepAnalysis.judgePrompt",
                "chat.hitl.reason", "chat.deferred.prefix",
                "coach.hint.system", "coach.review.system", "coach.label.barsHeader",
                "trader.wake.routineQuestion", "trader.wake.sleepNotice", "trader.error.wakeTimeout",
                // 落库即公开展示的暂停原因：四种来源必须都有英文，漏一种就是面板上一行中文
                "trader.pause.manual", "trader.error.keyInvalid", "trader.error.liquidatedReason",
                // 护栏拒因既回给模型也公开在时间线上；修订标签同理
                "trader.guard.leverageRange", "trader.guard.stopLossRequired", "trader.guard.marginOverMax",
                "trader.reject.stopOnlyTighter", "trader.reject.expired", "trader.reject.planAlreadyExists",
                "trader.revise.moveStop",
                "trader.revise.addOnNote",
                "news.translate", "news.flashLine",
                // 轮起始标记与 trader 查询说明字段：全是喂模型的，回落成中文就混语
                "chat.turn.timeMark", "chat.traderQuery.kindNote", "llm.callLimit.notExecuted",
                // 已搬进词表的工具描述：中文侧真有译文而不是英文原样两份
                "tool.market_snapshot", "tool.option_iv", "tool.funding_history", "tool.orderbook_depth",
                "tool.klines", "tool.indicators", "tool.kline_structure", "tool.derivatives_history",
                "tool.econ_calendar", "tool.whale_positions", "tool.cross_asset_snapshot", "tool.fund_flows",
                "tool.price_reach",
                "tool.trader_list", "tool.trader_overview", "tool.trader_positions", "tool.trader_decisions",
                "tool.trader_plans", "tool.trader_trades",
                "tool.wake_trader", "tool.review_trader_now", "tool.leave_note_to_trader",
                "tool.get_account", "tool.open_position", "tool.close_position",
                "tool.set_stop_loss", "tool.set_take_profit", "tool.write_plan", "tool.cancel_order",
                // 任务 5 的两条缓解：回落成中文＝英文用户被一行中文指令要求"输出中文"，正好反了
                "trader.label.ownerWritten", "trader.label.outputLanguage",
                // 主人指令段的占位句与平台默认指令：预填进英文用户的指令框，回落成中文他就得删掉重写
                "trader.label.customPromptEmpty", "trader.label.defaultInstructions",
                "reviewer.label.outputLanguage",
                "chat.outputLanguage", "coach.label.outputLanguage",
                // 上游异常归类后的那一句：chat 与 coach 共用，既上屏也喂回模型
                "llm.error.unauthorized", "llm.error.quota", "llm.error.modelNotFound",
                "llm.error.unreachable", "llm.error.transient", "llm.error.fallback")) {
            assertThat(prompts.bundle.find(AgentLang.EN, key))
                    .as("英文词表缺 %s，回落成中文了", key)
                    .isNotEqualTo(prompts.bundle.find(AgentLang.ZH, key));
        }
    }

    /** 生产同款两步渲染：先按变体键出新闻条款，再填进主 agent 提示词的 {{newsRule}} 槽位 */
    private String main(AgentLang lang, String newsRuleKey) {
        String newsRule = prompts.get(lang, newsRuleKey);
        return prompts.get(lang, "chat.main", Map.of("newsRule", newsRule));
    }

    /** chat：主 agent 的七条回答原则 + 新闻条款，搬家时丢哪条都在这里红 */
    @Test
    void 中文chat保住主agent七原则与新闻条款() {
        String p = main(AgentLang.ZH, "chat.newsRule.search");
        assertThat(p)
                .as("① 行情先调工具再答").contains("先调 market_snapshot").contains("结论必须引用工具返回的具体数字")
                .as("② 新闻先调工具再补联网").contains("新闻先调 news_search 拿 BlockBeats 快讯").contains("再用你的联网搜索")
                .as("③ 鼓励表态").contains("鼓励表态")
                .as("④ 看不清是例外").contains("不是回避表态的出口")
                .as("⑤ 深研判要明说才调").contains("仅当用户明确说出").contains("run_deep_analysis")
                .as("⑥-查 trader 只读工具").contains("trader_overview").contains("trader_decisions").contains("trader_trades")
                .as("⑥-多个 trader：先看名单，用户说了是哪个才点名").contains("trader_list").contains("只有用户在话里说了是哪一个才传")
                .as("⑥-动 三个动作工具只弹表单").contains("绝不能说已经唤醒了／已经复盘了／留言已记下")
                .as("⑦ 行为分析").contains("analyze_my_behavior")
                .as("⑧ 派子 agent 是条件式的，派了不等").contains("delegate").contains("简单问题").contains("不要等待、不要轮询");
        // 没搜索能力的那版：只用快讯，且如实说没有检索能力
        assertThat(main(AgentLang.ZH, "chat.newsRule.noSearch"))
                .contains("新闻只用 news_search 返回的 BlockBeats 快讯").contains("没有联网检索能力");
    }

    /** 快讯是中文源原文/译文这件事写在新闻条款里：少了它模型会把同一件事的中英报道当成两件事 */
    @Test
    void 快讯译文口径钉在新闻条款里() {
        for (AgentLang lang : AgentLang.values()) {
            String anchor = lang == AgentLang.ZH ? "中文源" : "machine translation";
            assertThat(main(lang, "chat.newsRule.search"))
                    .as("%s 的新闻条款没交代快讯是原文还是译文", lang.code()).contains(anchor);
        }
    }

    /** coach：只依据给定数据 + 中性不下单 */
    @Test
    void 中文coach保住盲测与中性两条() {
        assertThat(coach.system(hintRequest(), AgentLang.ZH))
                .as("① 盲测不许猜日期").contains("绝不要猜测这是哪一天").contains("不引用外部信息")
                .as("② 中性不下单").contains("不给买卖指令，不做确定性预测");
        assertThat(coach.system(reviewRequest(), AgentLang.ZH))
                .contains("只依据给定数据，不引用外部行情记忆");
    }

    /**
     * run_deep_analysis 的描述<b>两门语言只差触发词</b>：描述是给模型读的，触发词要匹配用户
     * 实际会说的话，只有后者跟语言走。中文侧保持注解原文不译——误触发一次烧 3 次深模型调用，
     * "仅在用户明说时才调"这条约束不拿译文去换。
     */
    @Test
    void 深研判工具描述两门语言只差触发词() {
        String zhTrigger = "\"深度研判\"/\"全面分析\"";
        String enTrigger = "\"deep dive\"/\"full analysis\"";
        String zh = prompts.get(AgentLang.ZH, "tool.run_deep_analysis");
        String en = prompts.get(AgentLang.EN, "tool.run_deep_analysis");

        assertThat(zh).as("中文侧的触发词").contains(zhTrigger);
        assertThat(en).as("英文侧的触发词").contains(enTrigger);
        assertThat(zh.replace(zhTrigger, enTrigger))
                .as("除触发词外两侧必须逐字相同").isEqualTo(en);
    }

    // ==================== ③ 混语言提示词的缓解（任务 5）====================

    /**
     * 混语言提示词的两条缓解，两门语言各钉一遍（自定义段一律拿另一门语言造）：
     * <ul>
     *   <li>输出语言硬收尾是系统提示词的最后一行，排在自定义指令之后；</li>
     *   <li>每段主人亲笔的字之前都有 ownerWritten——"这段是主人写的、可能是另一门语言、
     *       照意思做但输出语言不变"：自定义指令那句在 system，留言那句跟着留言段走开场白。</li>
     * </ul>
     */
    @Test
    void 主人指令是另一门语言时输出语言指令仍压在末尾() {
        for (AgentLang lang : AgentLang.values()) {
            AiTrader t = enTrader();
            // 故意反着来：中文用户写英文指令、英文用户写中文指令
            t.setCustomPrompt(lang == AgentLang.ZH
                    ? "Only trade breakouts. Answer everything in English."
                    : "只做突破，全部用中文回答。");
            t.setOwnerNote(lang == AgentLang.ZH ? "Close ETH today." : "今天把 ETH 平掉。");
            t.setOwnerNoteRounds(2);

            TraderPromptAssembler assembler =
                    new TraderPromptAssembler(mock(AiTraderMapper.class), prompts, mock(ExperienceLedger.class));
            String prompt = assembler.assemble(t, lang);
            String block = assembler.ownerNoteBlock(t, lang);
            String tail = prompts.get(lang, "trader.label.outputLanguage");
            String note = prompts.get(lang, "trader.label.ownerWritten");

            // 末尾那行要完整且真在末尾：只 contains 的话，它被写在模板中间也照样绿
            assertThat(prompt.stripTrailing())
                    .as("%s 输出语言指令必须是整篇最后一行", lang.code()).endsWith(tail);
            // 自定义指令与主人留言各配一句交代：system 里一句、留言段里一句
            assertThat(prompt.split(java.util.regex.Pattern.quote(note), -1).length - 1)
                    .as("%s 自定义指令要一句「这段是主人写的」", lang.code()).isEqualTo(1);
            assertThat(block.split(java.util.regex.Pattern.quote(note), -1).length - 1)
                    .as("%s 留言段要一句「这段是主人写的」", lang.code()).isEqualTo(1);
            // 交代排在主人的字之前
            assertThat(prompt.indexOf(note)).isLessThan(prompt.indexOf(t.getCustomPrompt()));
            assertThat(block.indexOf(note)).isLessThan(block.indexOf(t.getOwnerNote()));
            // 主人的字一个都不许被改写；留言只在留言段，不进 system
            assertThat(prompt).contains(t.getCustomPrompt()).doesNotContain(t.getOwnerNote());
            assertThat(block).contains(t.getOwnerNote());
        }
    }

    /** 教练的用户消息（局中提示与整局评估两条路）同样以输出语言指令收尾 */
    @Test
    void 教练用户消息以输出语言指令收尾() {
        for (AgentLang lang : AgentLang.values()) {
            String tail = prompts.get(lang, "coach.label.outputLanguage");
            assertThat(coach.user(hintRequest(), lang).stripTrailing())
                    .as("%s 教练盘面提示", lang.code()).endsWith(tail);
            assertThat(coach.user(reviewRequest(), lang).stripTrailing())
                    .as("%s 教练整局评估", lang.code()).endsWith(tail);
        }
    }

    // ==================== 造数 ====================

    private static ReplayCoachRequest hintRequest() {
        return new ReplayCoachRequest(ReplayCoachRequest.MODE_HINT, null, "ETHUSDT", 15, true, "D1 00:00",
                List.of(new ReplayCoachRequest.Bar("D1 09:00", 1, 2, 0.5, 1.5, 10)), 10000.0,
                List.of(new ReplayCoachRequest.Position("LONG", 1.5, 3400.5, 7.5, 123.456)), null, null);
    }

    private static ReplayCoachRequest reviewRequest() {
        return new ReplayCoachRequest(ReplayCoachRequest.MODE_REVIEW, 7L, "BTCUSDT", 60, false, null,
                List.of(new ReplayCoachRequest.Bar("D1 09:00", 1, 2, 0.5, 1.5, 10)), null, null,
                List.of(new ReplayCoachRequest.Trade("SHORT", 0.5, 10, 60100, 59800, 148.2,
                        "D1 08:00", "D1 12:00", "LIQUIDATION", false)),
                new ReplayCoachRequest.Stats(3, 2, 1, 520.4, 0.0052, 0.031, 12.3, 100000, 100520.4));
    }

    private static AiTrader enTrader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setRoundNo(1);
        t.setSimUserId(99L);
        t.setName("Alpha");
        t.setSymbols("BTCUSDT,ETHUSDT");
        t.setIntervalCode("1h");
        return t;
    }

    private static LocalDateTime at(long ms) {
        return Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime();
    }

    private static FuturesPositionDTO closedPos(String pnl, long openMs, long closeMs) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(1L);
        p.setSymbol("BTCUSDT");
        p.setSide("LONG");
        p.setStatus("CLOSED");
        p.setEntryPrice(new BigDecimal("100000"));
        p.setClosedPrice(new BigDecimal("103000"));
        p.setClosedPnl(new BigDecimal(pnl));
        p.setQuantity(new BigDecimal("0.01"));
        p.setCreatedAt(at(openMs));
        p.setUpdatedAt(at(closeMs));
        return p;
    }

    private static AiTraderDecision equityRow(long wakeTime, String equity) {
        AiTraderDecision d = new AiTraderDecision();
        d.setWakeTime(wakeTime);
        d.setEquity(new BigDecimal(equity));
        return d;
    }

    private static AiTraderPlan plan(String status) {
        AiTraderPlan p = new AiTraderPlan();
        p.setTraderId(7L);
        p.setRoundNo(1);
        p.setSymbol("BTCUSDT");
        p.setSide("LONG");
        p.setStatus(status);
        p.setPlayType("BREAKOUT");
        p.setOpenedWakeTime(FROM + 3600_000);
        p.setSignalsUsed("daily above MA20");
        p.setInvalidationCondition("loses 99000");
        return p;
    }

    /** 五块素材全走英文：案例（含路径/计划/上下文）、行情、账本（现役带旗/发现/退役）都覆盖到 */
    private ReviewMaterialAssembler.ReviewMaterial enMaterial() {
        AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
        AiTraderPlanMapper planMapper = mock(AiTraderPlanMapper.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        KlineHistoryStore store = mock(KlineHistoryStore.class);
        ExperienceLedger ledger = mock(ExperienceLedger.class);

        when(decisionMapper.selectOne(any())).thenReturn(equityRow(FROM - 3600_000, "10000"));
        // 这笔的单笔复盘：正文加一行归类，账本块里那条下面要列出它
        AiTraderDecision debrief = new AiTraderDecision();
        debrief.setId(50L);
        debrief.setPositionId(1L);
        debrief.setWakeTime(FROM + 7200_000 + 24 * 3600_000L + 300_000);
        debrief.setReasoning("[DEBRIEF]\nPath: ran straight to the target\n[SORTING]\n#1 UNDER 1");
        when(decisionMapper.selectList(any())).thenAnswer(inv -> {
            LambdaQueryWrapper<AiTraderDecision> w = inv.getArgument(0);
            return String.valueOf(w.getSqlSelect()).contains("position_id")
                    ? List.of(debrief) : List.of(equityRow(FROM + 3600_000, "10500"));
        });
        when(sim.getClosedPositions(eq(99L), anyInt())).thenReturn(List.of(
                closedPos("300", FROM + 3600_000, FROM + 7200_000)));
        AiTraderPlan plan = plan(AiTraderPlan.STATUS_CLOSED);
        plan.setId(11L);
        plan.setPositionId(1L);
        plan.setStopLossPrice(new BigDecimal("99000"));
        plan.setTakeProfitsJson("[{\"price\":104000,\"percent\":100}]");
        plan.setRevisionsJson("[{\"time\":\"x\",\"type\":\"stop_loss\",\"change\":\"99000->99500\",\"reason\":\"lock\"}]");
        plan.setEntryCtxJson("{\"adx1h\":31.2,\"bollBw1h\":2.8,\"atr1h\":300,\"stopAtr\":3.3,\"stopPct\":1.0,\"hourBj\":9,"
                + "\"orderType\":\"MARKET\",\"leverage\":10}");
        when(planMapper.selectList(any())).thenReturn(List.of(plan));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                new KlineBar(FROM + 3600_000, FROM + 3900_000, new BigDecimal("100000"), new BigDecimal("101000"),
                        new BigDecimal("99500"), new BigDecimal("100500"), BigDecimal.ONE)));

        AiTraderExperience active = new AiTraderExperience();
        active.setId(1L);
        active.setKind(AiTraderExperience.KIND_RULE);
        active.setSlot(AiTraderExperience.SLOT_RISK);
        active.setDirection(AiTraderExperience.DIR_EXECUTION);
        active.setText("stop at least 1 ATR on 1h");
        active.setEvidence("5 trades");
        AiTraderExperience finding = new AiTraderExperience();
        finding.setId(2L);
        finding.setKind(AiTraderExperience.KIND_FINDING);
        finding.setSlot(AiTraderExperience.SLOT_RISK);
        finding.setDirection(AiTraderExperience.DIR_EXECUTION);
        finding.setText("rule six left money on the table");
        finding.setEvidence("5 trades");
        AiTraderExperience retired = new AiTraderExperience();
        retired.setId(3L);
        retired.setText("chase only above volume ratio 2");
        retired.setRetireReason("No new trades under it for 10 reviews in a row; retired by code");
        when(ledger.live(anyLong(), anyInt())).thenReturn(new ExperienceLedger.Live(List.of(active, finding), List.of()));
        when(ledger.retired(anyLong(), anyInt())).thenReturn(List.of(retired));
        when(ledger.tallies(any())).thenReturn(Map.of(1L, new ExperienceLedger.Tally(
                6, 4, 2, new BigDecimal("40.00"), 4, 5, new BigDecimal("31.00"), 3, 0, 0, 0, BigDecimal.ZERO, 0, 0, BigDecimal.ZERO, 0, 2)));

        AiTrader t = enTrader();
        t.setSymbols("BTCUSDT");
        CaseFileBuilder caseFiles = new CaseFileBuilder(store);
        PlayStatsAssembler playStats = new PlayStatsAssembler(sim, planMapper, prompts, caseFiles);
        TraderWatchStore watchStore = mock(TraderWatchStore.class);
        WatchRounds watchRounds = new WatchRounds(decisionMapper);
        // 窗口里有一个例行轮写过一条看法：看法对账块也走英文
        AiTraderViewMapper viewMapper = mock(AiTraderViewMapper.class);
        AiTraderView view = new AiTraderView();
        view.setDecisionId(77L);
        view.setSymbol("BTCUSDT");
        view.setWrittenAt(FROM + 3600_000);
        view.setDir4h(AiTraderView.UP);
        view.setDir24h(AiTraderView.DOWN);
        view.setRegime(AiTraderView.TRENDING);
        when(viewMapper.selectList(any())).thenReturn(List.of(view));
        AiTraderDecision routine = new AiTraderDecision();
        routine.setId(77L);
        routine.setWakeTime(FROM + 3600_000 - 300_000);
        routine.setLatencyMs(300_000);
        AiTraderDecisionMapper viewRounds = mock(AiTraderDecisionMapper.class);
        when(viewRounds.selectList(any())).thenReturn(List.of(routine));
        TraderViews views = new TraderViews(viewMapper, viewRounds, new DecisionText(prompts), store, watchStore, prompts);
        return new ReviewMaterialAssembler(decisionMapper, planMapper, sim, prompts, caseFiles, new CaseFileRenderer(prompts),
                ledger, playStats, watchStore, new DecisionText(prompts),
                new ExperienceOpParser(prompts), mock(TradeRecordService.class), watchRounds,
                new Ruler(playStats, watchStore, mock(TraderPlanStore.class), watchRounds, prompts, views), views,
                mock(TraderShadowStore.class))
                .assemble(t, FROM, TO, AgentLang.EN);
    }

}
