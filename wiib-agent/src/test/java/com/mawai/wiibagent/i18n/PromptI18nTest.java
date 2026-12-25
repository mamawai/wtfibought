package com.mawai.wiibagent.i18n;

import com.mawai.wiibagent.replay.ReplayCoachRequest;
import com.mawai.wiibagent.replay.ReplayCoachPrompts;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderReminder;
import com.mawai.wiibcommon.entity.AiTraderShadow;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.learning.ReviewMaterialAssembler;
import com.mawai.wiibagent.learning.TraderReminders;
import com.mawai.wiibagent.learning.WatchRounds;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.TraderViews;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderRiskConfig;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.mapper.AiTraderReminderMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.chat.tools.DeepAnalysisToolkit;
import com.mawai.wiibagent.toolkit.IndicatorToolkit;
import com.mawai.wiibagent.toolkit.MarketToolkit;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static com.mawai.wiibagent.chat.ChatWords.CHAT;
import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.learning.ReviewOpWords.OP;
import static com.mawai.wiibagent.learning.ReviewWords.REVIEW;
import static com.mawai.wiibagent.replay.CoachWords.COACH;
import static com.mawai.wiibagent.trader.prompt.PlayStatsWords.PLAY_STATS;
import static com.mawai.wiibagent.trader.prompt.TraderPromptWords.TRADER_PROMPT;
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
 *       用中文回答，产出直接串语言；靠肉眼看是看不全的（段名藏在代码拼接里）。
 *       单条文案在 {@link WordsTest} 里全量扫，这里扫拼成整段的。</li>
 *   <li><b>中文侧的关键约束一条都不许在搬家时丢</b>——这批是"外置 + 加英文版"，不是重写中文提示词。
 *       钉住的是行为约束句，不是文案措辞。</li>
 *   <li><b>记忆更新的行首固定词按语言认对应那一套</b>——见 {@code ReviewOutputParserTest}（放在 learning 包里）。</li>
 * </ul>
 */
@InLang(AgentLang.ZH)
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

    private final ReplayCoachPrompts coach = new ReplayCoachPrompts();

    /** 逐码点扫 CJK 的实现在 {@link PromptI18nAssertions}：唤醒开场白那条钉子在 trader 包，两边共用一份 */
    private static void assertNoCjk(String label, String text) {
        PromptI18nAssertions.assertNoCjk(label, text);
    }

    // ==================== ① 英文用户拿到的提示词零中文 ====================

    @Test
    void 英文trader提示词全文无中文() {
        TraderPromptAssembler assembler = new TraderPromptAssembler(mock(AiTraderMapper.class));
        AiTrader t = enTrader();
        t.setCustomPrompt("Breakouts only.");
        t.setOwnerNote("Watch CPI tonight.");
        t.setOwnerNoteRounds(3);
        t.setWakeWindow("21:00-08:30");

        assertNoCjk("英文 trader 提示词", en(() -> assembler.assemble(t)));
        // 留言段走开场白不走 system：段头/亲笔提示/footer 同样零中文
        assertNoCjk("英文留言段", en(() -> assembler.ownerNoteBlock(t)));

        // 各条件分支的片段也得干净：单仓 / 禁双开
        AiTrader strict = enTrader();
        strict.setAllowMultiPosition(false);
        strict.setAllowHedge(false);
        assertNoCjk("英文 trader 模板（严格档）", en(() -> assembler.platformTemplate(
                "4h", "BTCUSDT", TraderRiskConfig.of(strict), "21:00-08:30")));
    }

    @Test
    void 英文reviewer素材块全文无中文() {
        ReviewMaterialAssembler.ReviewMaterial m = enMaterial();
        assertNoCjk("英文这一批单子", m.casesBlock());
        assertNoCjk("英文影子单", m.shadowBlock());
        assertNoCjk("英文行情", m.marketBlock());
        assertNoCjk("英文盯盘布防", m.watchBlock());
        assertNoCjk("英文现在的记忆", m.remindersBlock());
        assertNoCjk("英文看法对账", m.viewBlock());
        assertThat(m.viewBlock()).startsWith("[VIEW CHECK]").contains("- BTCUSDT ").contains(" bullish 1 times");
        assertThat(m.shadowBlock()).contains("[S5] recorded ").contains("target reached ");
        assertThat(m.remindersBlock()).contains("#1 DOWN | ").contains("#2 Chased late | ");
    }

    /** trader 每轮看到的经验提醒、写进 memory 的全文：英文用户一个中文字都不许有 */
    @Test
    void 英文经验提醒全文无中文() {
        TraderReminders reminders = new TraderReminders(remindersMapper(), mock(AiTraderMapper.class));
        assertNoCjk("英文 trader 看到的经验提醒", en(() -> reminders.forWake(enTrader(),
                Map.of("BTCUSDT", TraderReminders.Regime.DOWN))));
        assertNoCjk("英文经验提醒全文", en(() -> reminders.writeMemory(enTrader())));
    }

    @Test
    void 英文coach成文全文无中文() {
        assertNoCjk("英文 coach 盘面成文", en(() -> coach.user(hintRequest())));
        assertNoCjk("英文 coach 评估成文", en(() -> coach.user(reviewRequest())));
    }

    // ==================== ② 中文侧的关键约束一条不丢 ====================

    /** trader 模板只讲事实：各钉一句事实锚点，观点句一句不许回来——搬家时丢哪条都在这里红 */
    @Test
    void 中文trader模板只讲事实不带观点() {
        String p = new TraderPromptAssembler(mock(AiTraderMapper.class))
                .platformTemplate("1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null);

        assertThat(p)
                .as("① 身份与环境").contains("职业加密货币永续合约交易员").contains("无记忆的独立会话")
                .as("① 目标、边界、偏好归委托人指令").contains("以文末「委托人的交易指令」为准").contains("指令没覆盖到的，你自己定")
                .as("② 事实块读法与账户刷新").contains("各个事实块的读法").contains("get_account 确认变化")
                .as("② 按唤醒类型写的流程不在系统提示词里").doesNotContain("都分三段").doesNotContain("非例行轮处理触发涉及的币")
                .as("② 护栏事实").contains("护栏会拒绝的动作").contains("计划写下后不能改")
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
        TraderPromptAssembler assembler = new TraderPromptAssembler(mock(AiTraderMapper.class));
        String full = assembler.assemble(t);
        assertThat(full.indexOf("————— 委托人的交易指令"))
                .as("④ 委托人指令放模板之后并明示优先级").isGreaterThan(full.indexOf("收尾：最后必须"));
        assertThat(full).contains("听委托人的").contains("不在可覆盖范围");
        assertThat(full).as("③ 固定收尾格式本体：系统强制块，按真实币种生成段头")
                .contains("固定收尾格式（系统强制").contains("\n[本轮结论]\n").contains("\n[BTCUSDT]\n看法：")
                .contains("判断：").contains("动作：").contains("等待：");
        assertThat(full).as("⑤ 留言不进 system（模板正文提到「委托人的留言」是开场白清单，段头才是注入痕迹）").doesNotContain("————— 委托人的留言").doesNotContain("今晚有 CPI");
        assertThat(assembler.ownerNoteBlock(t))
                .contains("今晚有 CPI").contains("本次之后还会出现 1 次")
                .as("⑤ 举证责任倒置：执行不需要理由，否决只认数字，结论里单起一行对账（旧「尽量考虑履行/观点不成立」是万能借口）")
                .contains("执行不需要理由").contains("不引数字的反对视为没有反对").contains("委托人留言：已执行")
                .doesNotContain("尽量考虑履行").doesNotContain("观点不成立").doesNotContain("不是常驻规则");
    }

    /** 英文模板同样只讲事实：锚事实句、反锚观点句——英文侧把观点句写回去不能全绿 */
    @Test
    void 英文trader模板只讲事实不带观点() {
        String p = en(() -> new TraderPromptAssembler(mock(AiTraderMapper.class))
                .platformTemplate("1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null));

        assertThat(p)
                .contains("fresh session with no memory")
                .contains("follow \"Your owner's trading instructions\"")
                .contains("how to read the fact blocks")
                .doesNotContain("all have three parts").doesNotContain("Triggered rounds cover")
                .contains("Actions the guard rejects").contains("a plan cannot be changed once written")
                .doesNotContain("only one question").doesNotContain("four ways out")
                .doesNotContain("tearing up").doesNotContain("HOLD")
                .doesNotContain("Discipline:").doesNotContain("Analysis flow");
    }

    /** 整理记忆只维护经验提醒：写法的几条硬约束，搬家时丢哪条都在这里红 */
    @Test
    void 中文reviewer保住写法约束() {
        String p = REVIEW.system();
        assertThat(p)
                .as("① 通俗易懂、不写公式").contains("通俗易懂").contains("不写公式").contains("不出现指标阈值")
                .as("② 行情经验带行情、只写经历不写做法").contains("写明在哪种行情下").contains("只写经历，不写结论")
                .contains("不写换一种行情要注意什么")
                .as("③ 毛病的日子由代码记，模型只判三选一").contains("你不用写日期").contains("「还有」").contains("「没有」").contains("「没碰到」")
                .as("④ 最近一次只写事实").contains("只写事实")
                .as("⑤ 不挂战绩").contains("不挂战绩").contains("不写几胜几负")
                .as("⑥ 记忆只是参考，影子单只当素材").contains("记忆只是参考").contains("影子单只当判断毛病的素材")
                .as("⑦ 例子只用占位").contains("〈什么行情〉里").contains("不要照抄")
                .as("⑧ 毛病的提醒是一个问题，不看赚亏只看判断过程").contains("提醒写成一个问题").contains("不看这笔最后赚了还是亏了")
                .contains("【记忆更新】")
                .as("旧做法一句不许回来").doesNotContain("账本").doesNotContain("分组").doesNotContain("简报").doesNotContain("转正");
    }

    /** 不提运气：论点战绩脚注（trader 会看到）只说小样本不能当规律 */
    @Test
    void 整理记忆与论点战绩脚注不提运气() {
        assertThat(REVIEW.system() + PLAY_STATS.footer()).doesNotContain("运气");
        assertThat(en(() -> REVIEW.system() + PLAY_STATS.footer())).doesNotContainIgnoringCase("luck");
    }

    /** 行情数据工具的说明只给数字：阈值判读、止损单位、用途建议都不许写回去 */
    @Test
    void 行情工具说明不带判读() {
        Map<AgentLang, List<String>> readings = Map.of(
                AgentLang.ZH, List.of("超买", "超卖", "挤压", "趋势中", "adx>25", "震荡", "止损距离", "carry", "拥挤", "用于",
                        "动量", "量能确认", "才调它"),
                AgentLang.EN, List.of("overbought", "oversold", "squeeze", "trending", "ranging", "stop", "carry", "crowded", "Useful",
                        "momentum", "volume confirmation", "Call it when"));
        readings.forEach((lang, words) -> {
            for (String tool : List.of("klines", "indicators")) {
                assertThat(description(IndicatorToolkit.class, tool, lang)).as("%s %s", lang.code(), tool).doesNotContain(words);
            }
            for (String tool : List.of("market_snapshot", "funding_history", "option_iv", "orderbook_depth")) {
                assertThat(description(MarketToolkit.class, tool, lang)).as("%s %s", lang.code(), tool).doesNotContain(words);
            }
        });
    }

    private static String description(Class<?> toolkit, String tool, AgentLang lang) {
        Method method = Arrays.stream(toolkit.getDeclaredMethods())
                .filter(m -> m.isAnnotationPresent(Tool.class) && tool.equals(m.getAnnotation(Tool.class).name()))
                .findFirst().orElseThrow();
        return Texts.pick(method.getAnnotation(Text.class), lang);
    }

    /** 两处都要显式交代"笔记可能是另一门语言，照读照用，输出用当前语言" */
    @Test
    void 两处提示词都交代了跨语言笔记() {
        assertThat(new TraderPromptAssembler(mock(AiTraderMapper.class))
                .platformTemplate("1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null))
                .contains("可能是另一门语言写的").contains("本轮输出一律用中文");
        assertThat(REVIEW.system()).contains("可能是另一门语言写的");
        assertThat(en(REVIEW::system)).contains("another language");
    }

    /** 解析器靠行首固定词分流：同一门语言里行首词 / 种类词 / 判定词各组内不许撞；行情词按开头认，互相不能是前缀 */
    @Test
    void 解析固定词各组内互不相同() {
        for (AgentLang lang : AgentLang.values()) {
            LangScope.run(lang, () -> {
                assertDistinct("行首词", OP.add(), OP.rewrite(), OP.delete(), OP.noUpdates());
                assertDistinct("种类词", OP.kindMarket(), OP.kindMistake());
                assertDistinct("判定词", OP.verdictPresent(), OP.verdictAbsent(), OP.verdictNoTrade());
                List<String> regimes = normalized(OP.regimeDown(), OP.regimeUp(), OP.regimeRange());
                for (String a : regimes) {
                    for (String b : regimes) {
                        assertThat(a.equals(b) || !b.startsWith(a)).as("%s 行情词 %s 是 %s 的前缀", lang.code(), a, b).isTrue();
                    }
                }
            });
        }
    }

    private static void assertDistinct(String group, String... words) {
        assertThat(normalized(words)).as("%s %s", LangScope.current().code(), group).doesNotHaveDuplicates();
    }

    private static List<String> normalized(String... words) {
        return Arrays.stream(words).map(w -> w.strip().toLowerCase(Locale.ROOT)).toList();
    }

    /** chat：主 agent 的七条回答原则 + 新闻条款，搬家时丢哪条都在这里红 */
    @Test
    void 中文chat保住主agent七原则与新闻条款() {
        String p = CHAT.main(CHAT.newsRuleSearch());
        assertThat(p)
                .as("① 行情先调工具再答").contains("先调 market_snapshot").contains("结论必须引用工具返回的具体数字")
                .as("② 新闻先调工具再补联网").contains("新闻先调 news_search 拿 BlockBeats 快讯").contains("再用你的联网搜索")
                .as("③ 鼓励表态").contains("鼓励表态")
                .as("④ 看不清是例外").contains("不是回避表态的出口")
                .as("⑤ 深研判要明说才调").contains("仅当用户明确说出").contains("run_deep_analysis")
                .as("⑥-查 trader 只读工具").contains("trader_overview").contains("trader_decisions").contains("trader_trades")
                .as("⑥-多个 trader：先看名单，用户说了是哪个才点名").contains("trader_list").contains("只有用户在话里说了是哪一个才传")
                .as("⑥-动 三个动作工具只弹表单").contains("绝不能说已经唤醒了／已经整理过记忆了／留言已记下")
                .as("⑦ 行为分析").contains("analyze_my_behavior")
                .as("⑧ 派子 agent 是条件式的，派了不等").contains("delegate").contains("简单问题").contains("不要等待、不要轮询");
        // 没搜索能力的那版：只用快讯，且如实说没有检索能力
        assertThat(CHAT.newsRuleNoSearch())
                .contains("新闻只用 news_search 返回的 BlockBeats 快讯").contains("没有联网检索能力");
    }

    /** 快讯是中文源原文/译文这件事写在新闻条款里：少了它模型会把同一件事的中英报道当成两件事 */
    @Test
    void 快讯译文口径钉在新闻条款里() {
        assertThat(CHAT.newsRuleSearch()).contains("中文源");
        assertThat(en(CHAT::newsRuleSearch)).contains("machine translation");
    }

    /** coach：只依据给定数据 + 中性不下单 */
    @Test
    void 中文coach保住盲测与中性两条() {
        assertThat(coach.system(hintRequest()))
                .as("① 盲测不许猜日期").contains("绝不要猜测这是哪一天").contains("不引用外部信息")
                .as("② 中性不下单").contains("不给买卖指令，不做确定性预测");
        assertThat(coach.system(reviewRequest()))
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
        String zh = description(DeepAnalysisToolkit.class, "run_deep_analysis", AgentLang.ZH);
        String en = description(DeepAnalysisToolkit.class, "run_deep_analysis", AgentLang.EN);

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
     *   <li>每段委托人亲笔的字之前都有 ownerWritten——"这段是委托人写的、可能是另一门语言、
     *       照意思做但输出语言不变"：自定义指令那句在 system，留言那句跟着留言段走开场白。</li>
     * </ul>
     */
    @Test
    void 委托人指令是另一门语言时输出语言指令仍压在末尾() {
        for (AgentLang lang : AgentLang.values()) {
            AiTrader t = enTrader();
            // 故意反着来：中文用户写英文指令、英文用户写中文指令
            t.setCustomPrompt(lang == AgentLang.ZH
                    ? "Only trade breakouts. Answer everything in English."
                    : "只做突破，全部用中文回答。");
            t.setOwnerNote(lang == AgentLang.ZH ? "Close ETH today." : "今天把 ETH 平掉。");
            t.setOwnerNoteRounds(2);

            TraderPromptAssembler assembler = new TraderPromptAssembler(mock(AiTraderMapper.class));
            LangScope.run(lang, () -> {
                String prompt = assembler.assemble(t);
                String block = assembler.ownerNoteBlock(t);
                String note = TRADER_PROMPT.ownerWritten();

                // 末尾那行要完整且真在末尾：只 contains 的话，它被写在模板中间也照样绿
                assertThat(prompt.stripTrailing())
                        .as("%s 输出语言指令必须是整篇最后一行", lang.code()).endsWith(TRADER_PROMPT.outputLanguage());
                // 自定义指令与委托人留言各配一句交代：system 里一句、留言段里一句
                assertThat(prompt.split(Pattern.quote(note), -1).length - 1)
                        .as("%s 自定义指令要一句「这段是委托人写的」", lang.code()).isEqualTo(1);
                assertThat(block.split(Pattern.quote(note), -1).length - 1)
                        .as("%s 留言段要一句「这段是委托人写的」", lang.code()).isEqualTo(1);
                // 交代排在委托人的字之前
                assertThat(prompt.indexOf(note)).isLessThan(prompt.indexOf(t.getCustomPrompt()));
                assertThat(block.indexOf(note)).isLessThan(block.indexOf(t.getOwnerNote()));
                // 委托人的字一个都不许被改写；留言只在留言段，不进 system
                assertThat(prompt).contains(t.getCustomPrompt()).doesNotContain(t.getOwnerNote());
                assertThat(block).contains(t.getOwnerNote());
            });
        }
    }

    /** 教练的用户消息（局中提示与整局评估两条路）同样以输出语言指令收尾 */
    @Test
    void 教练用户消息以输出语言指令收尾() {
        for (AgentLang lang : AgentLang.values()) {
            LangScope.run(lang, () -> {
                assertThat(coach.user(hintRequest()).stripTrailing())
                        .as("%s 教练盘面提示", lang.code()).endsWith(COACH.outputLanguage());
                assertThat(coach.user(reviewRequest()).stripTrailing())
                        .as("%s 教练整局评估", lang.code()).endsWith(COACH.outputLanguage());
            });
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

    /** 现在的记忆：一条下跌行情的经验，一条还在提醒的毛病 */
    private static AiTraderReminderMapper remindersMapper() {
        AiTraderReminder market = new AiTraderReminder();
        market.setId(1L);
        market.setKind(AiTraderReminder.KIND_MARKET);
        market.setRegime("DOWN");
        market.setText("In a falling market, shorting the bounce into broken support went smoothly.");
        market.setStatus(AiTraderReminder.STATUS_ACTIVE);
        market.setCreatedAt(at(TO));
        AiTraderReminder mistake = new AiTraderReminder();
        mistake.setId(2L);
        mistake.setKind(AiTraderReminder.KIND_MISTAKE);
        mistake.setTitle("Chased late");
        mistake.setText("get in before the move, not after it");
        mistake.setLatestCase("12-16 ZECUSDT SHORT, four losses in two hours");
        mistake.setSpansJson("[{\"state\":\"SEEN\",\"from\":\"2026-12-14\",\"to\":\"2026-12-16\"}]");
        mistake.setStatus(AiTraderReminder.STATUS_ACTIVE);
        AiTraderReminderMapper mapper = mock(AiTraderReminderMapper.class);
        when(mapper.selectList(any())).thenReturn(List.of(market, mistake));
        return mapper;
    }

    /** 六块素材全走英文：案例（含路径/计划/上下文）、影子单、行情、盯盘、看法对账、现在的记忆都覆盖到 */
    private ReviewMaterialAssembler.ReviewMaterial enMaterial() {
        AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
        TraderPlanStore planStore = mock(TraderPlanStore.class);
        SimTradeClient sim = mock(SimTradeClient.class);
        KlineHistoryStore store = mock(KlineHistoryStore.class);

        when(decisionMapper.selectList(any())).thenReturn(List.of());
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
        when(planStore.listAll(anyLong(), anyInt())).thenReturn(List.of(plan));
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenReturn(List.of(
                new KlineBar(FROM + 3600_000, FROM + 3900_000, new BigDecimal("100000"), new BigDecimal("101000"),
                        new BigDecimal("99500"), new BigDecimal("100500"), BigDecimal.ONE)));

        // 这一期出了结果的一张影子单
        AiTraderShadow shadow = new AiTraderShadow();
        shadow.setId(5L);
        shadow.setWakeTime(FROM + 3600_000);
        shadow.setSymbol("BTCUSDT");
        shadow.setSide("SHORT");
        shadow.setQuantity(new BigDecimal("0.01"));
        shadow.setEntryPrice(new BigDecimal("100000"));
        shadow.setStopPrice(new BigDecimal("101000"));
        shadow.setTargetPrice(new BigDecimal("98000"));
        shadow.setWhyNot("waiting for a retest");
        shadow.setPlacedAt(FROM + 3600_000);
        shadow.setExpiresAt(FROM + 25 * 3600_000L);
        shadow.setStatus(AiTraderShadow.STATUS_SETTLED);
        shadow.setOutcome(AiTraderShadow.OUTCOME_TARGET);
        shadow.setR(new BigDecimal("1.90"));
        shadow.setPnl(new BigDecimal("19.00"));
        shadow.setSettledAt(FROM + 7200_000);
        TraderShadowStore shadowStore = mock(TraderShadowStore.class);
        when(shadowStore.list(7L, 1)).thenReturn(List.of(shadow));

        AiTrader t = enTrader();
        t.setSymbols("BTCUSDT");
        CaseFileBuilder caseFiles = new CaseFileBuilder(store);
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
        TraderViews views = new TraderViews(viewMapper, viewRounds, new DecisionText(), store, watchStore);
        return en(() -> new ReviewMaterialAssembler(decisionMapper, planStore, sim, caseFiles, new CaseFileRenderer(),
                watchStore, new DecisionText(), watchRounds, views, shadowStore,
                new TraderReminders(remindersMapper(), mock(AiTraderMapper.class)))
                .assemble(t, FROM, TO));
    }

}
