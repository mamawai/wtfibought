package com.mawai.wiibagent.trader.prompt;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class TraderPromptAssemblerTest {

    /** 留言焚毁走 Lambda 条件构造器，要查 TableInfo；不预热的话本类单独跑会炸 */
    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
    }

    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final PromptCatalog prompts = new PromptCatalog();
    private final TraderPromptAssembler assembler = new TraderPromptAssembler(traderMapper, prompts);

    private AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setName("测试员");
        t.setSymbols("BTCUSDT,ETHUSDT");
        t.setIntervalCode("1h");
        t.setCustomPrompt("只做突破，不抄底。");
        return t;
    }

    // ---------- 委托人留言：进开场白不进 system，按轮次递减 ----------

    /**
     * 注入与递减必须是同一件事：注了没减，一句交代会每轮重念、被模型当成长期规则；
     * 减了没注，委托人的话直接蒸发。所以这条一次断言两头。
     */
    @Test
    void 留言注入的同时就消费一轮() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("今晚有 CPI 数据，仓位放轻一点");
        t.setOwnerNoteRounds(1);

        String block = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(block).contains("今晚有 CPI 数据，仓位放轻一点").contains("委托人的留言");
        verify(traderMapper).update(isNull(), any(LambdaUpdateWrapper.class));   // 注了就一定减了
        assertThat(t.getOwnerNote()).isNull();  // 同一轮里别处再读到它就会重复露面
    }

    /** 留言不进系统提示词：system 里的字跟纪律同层必被纪律压过，正文只走开场白段；assemble 不碰它也就不消费 */
    @Test
    void 系统提示词不含留言() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("今晚有 CPI 数据");
        t.setOwnerNoteRounds(3);

        String prompt = assembler.assemble(t, AgentLang.ZH);

        assertThat(prompt).doesNotContain("今晚有 CPI 数据").doesNotContain("————— 委托人的留言");
        verify(traderMapper, never()).update(any(), any());
        assertThat(t.getOwnerNoteRounds()).isEqualTo(3);
    }

    /** 节奏行按时段说真话；全天就不提时段 */
    @Test
    void wakeWindowTruthfulInTemplate() {
        AiTrader t = trader();
        t.setId(1L);
        t.setWakeWindow("21:00-08:30");
        assertThat(assembler.assemble(t, AgentLang.ZH))
                .contains("心跳：每天 21:00-08:30（新加坡时间，两端含）内每根 1h K线收盘例行唤醒你一次");

        t.setWakeWindow(null);
        assertThat(assembler.assemble(t, AgentLang.ZH)).contains("心跳：每根 1h K线收盘例行唤醒你一次");
    }

    /** 单轮留言消费完再取一次：不该复活，也不该再写一次库 */
    @Test
    void 单轮留言只出现一次() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("今晚有 CPI 数据");
        t.setOwnerNoteRounds(1);
        assembler.ownerNoteBlock(t, AgentLang.ZH);

        String second = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(second).isEmpty();
        verify(traderMapper, times(1)).update(isNull(), any(LambdaUpdateWrapper.class));
    }

    /**
     * 多轮留言：注入一次减一轮，正文留着下轮还念。措辞必须报出剩余次数——
     * 模型据此把它当持续叮嘱而不是"现在就执行一次"的动作指令，这是多轮重放风险的唯一防线。
     */
    @Test
    void 多轮留言逐轮递减且报出剩余次数() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("今晚有 CPI 数据");
        t.setOwnerNoteRounds(3);

        String first = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(first).contains("今晚有 CPI 数据").contains("本次之后还会出现 2 次");
        assertThat(t.getOwnerNote()).isNotNull();
        assertThat(t.getOwnerNoteRounds()).isEqualTo(2);
    }

    /** 最后一轮：措辞切回"只在本次出现"，内存副本与库写同构地清空 */
    @Test
    void 最后一轮留言注入后清空() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("今晚有 CPI 数据");
        t.setOwnerNoteRounds(1);

        String block = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(block).contains("只在本次唤醒出现").doesNotContain("还会出现");
        assertThat(t.getOwnerNote()).isNull();
        assertThat(t.getOwnerNoteRounds()).isZero();
    }

    /**
     * 举证责任倒置：执行不需要理由，否决只认撞硬规则或引数字的独立判断，纪律条文不是否决依据；
     * 结论里必须单起一行对账。旧「尽量考虑履行／观点不成立才可不听」等于给了万能借口，必须绝迹。
     */
    @Test
    void 留言否决只认数字不认纪律() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("ETH 提前止盈");
        t.setOwnerNoteRounds(1);

        String block = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(block)
                .contains("ETH 提前止盈")
                .contains("执行不需要理由")
                .contains("不引数字的反对视为没有反对")
                .contains("委托人留言：已执行")
                .as("收尾标记与系统提示词同源").contains("[本轮结论]")
                .as("开仓类留言：硬性字段自己补齐，不是拒绝理由").contains("止损、失效条件、论点标签由你自己补齐")
                .as("反重放跟正文同位置").contains("一次性动作做过不要再做")
                .doesNotContain("尽量考虑履行").doesNotContain("观点不成立").doesNotContain("不是常驻规则");

        AiTrader en = trader();
        en.setId(8L);
        en.setOwnerNote("take profit on ETH now");
        en.setOwnerNoteRounds(1);
        assertThat(assembler.ownerNoteBlock(en, AgentLang.EN))
                .contains("Acting needs no reason")
                .contains("an objection citing no number counts as no objection")
                .contains("Owner's message: acted")
                .contains("[ROUND CONCLUSION]")
                .contains("Do not repeat a one-shot action")
                .doesNotContain("try to act on it").doesNotContain("does not hold").doesNotContain("not a standing rule");
    }

    /** 没留言就别去动库：每轮唤醒都白写一次 UPDATE 是纯浪费 */
    @Test
    void 没有留言时不写库() {
        String block = assembler.ownerNoteBlock(trader(), AgentLang.ZH);

        assertThat(block).isEmpty();
        verify(traderMapper, never()).update(any(), any());
    }

    /** 空白留言等于没有：不注入也不写库 */
    @Test
    void 空白留言不注入() {
        AiTrader t = trader();
        t.setId(7L);
        t.setOwnerNote("   ");

        String block = assembler.ownerNoteBlock(t, AgentLang.ZH);

        assertThat(block).isEmpty();
        verify(traderMapper, never()).update(any(), any());
    }

    /**
     * 收尾格式是系统强制：自定义指令改不掉；骨架按真实币种生成，段头独占一行；
     * 位置在自定义指令之后、输出语言之前。整理记忆的素材/stale 剔段/观望门控全靠它切分币段。
     */
    @Test
    void 收尾格式系统强制且按币种生成骨架() {
        AiTrader t = trader();

        String prompt = assembler.assemble(t, AgentLang.ZH);

        assertThat(prompt)
                .contains("固定收尾格式（系统强制")
                .contains("\n[本轮结论]\n")
                // 每段第一行是看法
                .contains("\n[BTCUSDT]\n看法：4h 看涨/看跌/不确定，24h 看涨/看跌/不确定，行情 单边/震荡/说不准")
                .contains("\n[ETHUSDT]\n看法：")
                .as("计划内容只许写在该币段里").contains("入场/止损/目标/作废条件");
        // 认段头：模板正文里"按文末「固定收尾格式」收尾"那句指针排在前面，光看四个字会误判位置
        assertThat(prompt.indexOf("————— 固定收尾格式")).isGreaterThan(prompt.indexOf("只做突破，不抄底。"));
        assertThat(prompt.indexOf("————— 固定收尾格式")).isLessThan(prompt.indexOf("输出语言：中文。"));

        // 单币种只出一段，不留空段头
        AiTrader single = trader();
        single.setSymbols("BTCUSDT");
        String one = assembler.closingFormat(AgentLang.ZH, single.getSymbols());
        assertThat(one).contains("[BTCUSDT]").doesNotContain("[ETHUSDT]").doesNotContain("[]");
    }

    @Test
    void containsHardRulesAndCustomPrompt() {
        String prompt = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(prompt)
                .contains("3~20 倍")        // 默认杠杆区间
                .contains("最多占当前权益的 20%")        // 默认保证金上限
                .contains("不由你评价")     // 规格是委托人定的，模型不许评价
                .contains("BTCUSDT,ETHUSDT")
                .contains("只做突破，不抄底。");
    }

    /**
     * 模板只讲事实，两个方向都不带偏置：行动偏置（"不开仓才是失败"）与不动偏置（"HOLD 是常态"、
     * "浮亏不是平仓理由"、"退出只有四条路"）都必须绝迹，打法平台不写。
     */
    @Test
    void templateCarriesNoTradingOpinion() {
        String prompt = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(prompt)
                .contains("操盘一个账户：真实行情，Binance 合约规则。这个账户的权益在竞技场公开排名。")
                .doesNotContain("虚拟资金")
                .contains("失效条件")
                .contains("以文末「委托人的交易指令」为准")
                .doesNotContain("浮亏不是平仓理由")
                .doesNotContain("退出只有四条路")
                .doesNotContain("撕毁")
                .doesNotContain("做与不做都要有理由")
                .doesNotContain("亏损的实验也有产出")
                .doesNotContain("唯一真正的失败")
                .doesNotContain("HOLD 是常态")
                .doesNotContain("2:1");
    }

    /**
     * 模板必须交代护栏会拒的动作：把止损、止盈放到现价另一侧、给已有计划的仓再写计划、开仓没写行情判断；
     * 按出处分成交易所规则、平台规则两组：同币一个杠杆在交易所那组，开仓必带止损在平台那组
     */
    @Test
    void templateMentionsGuardRejections() {
        String prompt = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(prompt)
                .contains("write_plan")
                .contains("set_stop_loss 把止损放到现价另一侧")
                .contains("set_take_profit 把任一档放到现价另一侧")
                .contains("计划写下后不能改")
                .contains("marketState 行情判断（TRENDING / RANGING / UNSURE 三选一）")
                .contains("没写 targetBasis 目标依据");
        int exchange = prompt.indexOf("交易所规则（");
        int platform = prompt.indexOf("平台规则（");
        assertThat(exchange).isPositive().isLessThan(platform);
        assertThat(prompt.indexOf("- 同一个币用不同的杠杆")).isBetween(exchange, platform);
        assertThat(prompt.indexOf("- 开仓不带止损价")).isGreaterThan(platform);
        String en = assembler.assemble(trader(), AgentLang.EN);
        assertThat(en).contains("a marketState").contains("no targetBasis");
        assertThat(en.indexOf("- Two different leverages on one symbol"))
                .isBetween(en.indexOf("Exchange rules ("), en.indexOf("Platform rules ("));
        assertThat(en.indexOf("- Opening without a stop-loss price")).isGreaterThan(en.indexOf("Platform rules ("));
    }

    /** 仓位规格随配置渲染：杠杆措辞是"区间里选"而非上限——模型选低了同样被拒；保证金只有上限 */
    @Test
    void positionSpecRenderedFromTraderConfig() {
        AiTrader custom = trader();
        custom.setLeverageMin(50);
        custom.setLeverageMax(100);
        custom.setMarginPctMax(new BigDecimal("10"));

        String p = assembler.assemble(custom, AgentLang.ZH);
        assertThat(p).contains("50~100 倍").contains("不是上限：低于 50 倍同样被拒").contains("最多占当前权益的 10%，没有下限");
    }

    /** 单仓模式的措辞要把"挂单也占坑"讲明，否则模型会先挂单绕过 */
    @Test
    void singlePositionRuleMentionsPendingOrders() {
        AiTrader t = trader();
        t.setAllowMultiPosition(false);

        assertThat(assembler.assemble(t, AgentLang.ZH)).contains("挂单同样占坑");
    }

    /** 没写指令：段头照出、填占位句——模板正文"以文末委托人的交易指令为准"永远有落点；有字时才带"委托人亲笔"那句 */
    @Test
    void nullCustomPromptFillsPlaceholder() {
        AiTrader t = trader();
        t.setCustomPrompt(null);

        String p = assembler.assemble(t, AgentLang.ZH);
        assertThat(p).contains("————— 委托人的交易指令").contains("委托人没写指令")
                .doesNotContain("下面这段是你的委托人亲笔写的");
        assertThat(p.indexOf("委托人没写指令")).isGreaterThan(p.indexOf("————— 委托人的交易指令"));

        t.setCustomPrompt("  ");
        assertThat(assembler.assemble(t, AgentLang.ZH)).contains("委托人没写指令");
        assertThat(assembler.assemble(trader(), AgentLang.ZH))
                .doesNotContain("委托人没写指令").contains("下面这段是你的委托人亲笔写的").contains("只做突破，不抄底。");
    }

    /** 平台默认指令按语言取，两门都是四段、段名独占一行 */
    @Test
    void defaultInstructionsPerLanguage() {
        assertThat(assembler.defaultInstructions(AgentLang.ZH))
                .contains("【目标】\n").contains("【交给你定】\n").contains("【边界】\n").contains("【偏好】\n");
        assertThat(assembler.defaultInstructions(AgentLang.EN))
                .contains("[Goal]\n").contains("[Your call]\n").contains("[Limits]\n").contains("[Preferences]\n")
                .doesNotContain("【");
    }

    /** 模板说明事实块读法与收尾，每一轮分几段走留给那一轮的消息；具体交易判断仍由模型决定 */
    @Test
    void openingInventoryAndConclusionPointerWithoutFraming() {
        String p = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(p)
                .contains("各段往返共享上下文")
                .contains("都以那一轮的消息为准")
                .doesNotContain("都分三段", "未挂 web_search 时保留原流程")
                .contains("[本轮结论]")
                .contains("指令没覆盖到的，你自己定")
                .contains("开仓、加仓、反手只能在交易决策段做，在这之前会被拒；其余工具每一段都能用")
                .doesNotContain("已有事实要求")
                .doesNotContain("只需要回答一个问题")
                .doesNotContain("检验旧论点")
                .doesNotContain("先看大周期定方向");
    }

    /** 成本意识要有数字：没有数字的手续费纪律等于没有纪律 */
    @Test
    void feeNumbersRendered() {
        String p = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(p).contains("0.05%").contains("0.10%");
    }

    /** 用户风格指令的优先级必须明示：风格冲突听委托人的，仓位规格与硬性规则不可覆盖 */
    @Test
    void customPromptPriorityDeclared() {
        String p = assembler.assemble(trader(), AgentLang.ZH);

        assertThat(p).contains("听委托人的").contains("不在可覆盖范围").contains("只做突破，不抄底。");
    }

    /** system 只放身份/规则/格式：账户 JSON、最近决策、战绩块、经验提醒（memory 列）都不在这里 */
    @Test
    void systemPromptCarriesNoAccountOrHistoryData() {
        AiTrader t = trader();
        t.setMemory("【经验提醒】反转单要等确认");

        String prompt = assembler.assemble(t, AgentLang.ZH);

        assertThat(prompt)
                .doesNotContain("\"equity\"")
                .doesNotContain("最近决策（最新在前")
                .doesNotContain("本局论点战绩")
                .doesNotContain("反转单要等确认")
                .doesNotContain("账本");
    }
}
