package com.mawai.wiibagent.trader.wakeup;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.learning.TraderReminders;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.DecisionText;
import com.mawai.wiibagent.trader.prompt.TraderPromptAssembler;
import com.mawai.wiibagent.trader.trade.CaseFileBuilder;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderRiskConfig;
import com.mawai.wiibquant.market.service.CrossAssetService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;

import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import com.mawai.wiibcommon.market.TradeEvent;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 唤醒开场白的双语契约：每一段的收尾标记、看法块标记与系统提示词必须同源，否则模型同时收到两条冲突的
 * 格式指令，收尾格式失守、看法块读不出来。
 * <p>
 * 判据是"同源"而不是"等于某个字面量"：断言比的是 {@code trader.mark.*}
 * （系统提示词模板用的同一条 key）的实际取值——改词表两边一起变，测试照样绿；
 * 开场白改成硬编码，它立刻红。
 */
class WakeInstructionI18nTest {

    private static final long BOUNDARY = 1785171600000L;
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(SGT.ZONE);

    private final PromptCatalog prompts = new PromptCatalog();
    private final AiTraderMapper traderMapper = mock(AiTraderMapper.class);
    private final BinanceRestClient binance = mock(BinanceRestClient.class);

    /** 观察包成文走真实词表；取数侧（决策行）给 mock，走空数据路径 */
    private final PositionPath positionPath = mock(PositionPath.class);
    private final CrossAssetService crossAssets = mock(CrossAssetService.class);
    private final WakeObservation wakeObservation = new WakeObservation(
            mock(AiTraderDecisionMapper.class), mock(DecisionText.class), prompts, positionPath, crossAssets, binance);
    /** 近期走势块走真实成文；本地 K 线一根都没有，各格写占位。经验提醒一条都没有 */
    private final WakeFlows flows = new WakeFlows(prompts, wakeObservation, new TriggerText(prompts),
            new RecentPriceAction(mock(KlineHistoryStore.class), mock(EntryContext.class), prompts,
                    mock(VolatilitySentinel.class)), new DecisionText(prompts), mock(TraderReminders.class));

    {
        flows.nowMs = () -> BOUNDARY + 1_000L;
    }

    private WakeFlows.Brief brief(AiTrader t, String symbol, List<WakeTrigger> triggers, String observation,
                                  String calendar, String ownerNote, AgentLang lang) {
        return new WakeFlows.Brief(t, WakeScope.of(t, symbol), lang, BOUNDARY, triggers, List.of(),
                new WakeObservation.Pack(observation, Map.of()), calendar, ownerNote, Map.of(), "", "");
    }

    /** 整盘轮第一段：没开联网是两段的第一段，开了联网是核查事实 */
    private String bookOpening(AiTrader t, List<WakeTrigger> triggers, String observation, String ownerNote, AgentLang lang,
                               boolean webSearch) {
        return flows.choose(brief(t, null, triggers, observation, null, ownerNote, lang), webSearch).opening();
    }

    /** 波动警报叫醒的单币轮第一段 */
    private String alertOpening(AiTrader t, String observation, AgentLang lang) {
        return flows.choose(brief(t, "BTCUSDT", List.of(alert()), observation, null, "", lang), false).opening();
    }

    /** 一段一段答下去，走到交易决策段，返回那一段的话 */
    private static String decision(WakeFlows.Flow flow) {
        String next;
        do {
            flow.replied(new AssistantMessage("答完了。"));
            next = flow.next(false, () -> "{}").orElseThrow().getText();
        } while (!flow.openingAllowed());
        return next;
    }

    /** 整盘观察包：除了在盯的条件和补报的命中，别的都给空 */
    private WakeObservation.Pack pack(AgentLang lang, String planEvents, List<AiTraderWatch> firedQuietly,
                                      List<AiTraderWatch> armed, Map<String, BigDecimal> marks) {
        return wakeObservation.assemble(trader(), WakeScope.book(trader()), new BigDecimal("10000"), List.of(), List.of(), "",
                List.of(), planEvents, null, Map.of(), Map.of(), BOUNDARY, lang, firedQuietly, armed, marks);
    }

    /** 留言消费走 Lambda 条件构造器，要查 TableInfo；不预热的话本类单独跑会炸 */
    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTrader.class);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
    }

    /** 带一条待读留言的开场白段：注入即消费，每次现造 trader */
    private String noteBlock(AgentLang lang, String note) {
        AiTrader t = trader();
        t.setOwnerNote(note);
        t.setOwnerNoteRounds(2);
        return new TraderPromptAssembler(traderMapper, prompts).ownerNoteBlock(t, lang);
    }

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setUserId(1L);
        t.setRoundNo(1);
        t.setSymbols("BTCUSDT");
        t.setIntervalCode("1h");
        t.setReviewEnabled(true);
        return t;
    }

    private static AlertTrigger alert() {
        return new AlertTrigger("BTCUSDT", new BigDecimal("5.2"), new BigDecimal("100000"),
                AlertTrigger.UP, BOUNDARY);
    }

    /**
     * 整盘轮两段（没联网、联网）、单币轮两段、预算用完的收尾段：收尾标记都 = 系统提示词模板里的那一条，
     * 第一段的看法块标记也和模板同源；两门语言各钉一遍
     */
    @Test
    void 开场白的标记与系统提示词同源() {
        for (AgentLang lang : AgentLang.values()) {
            String mark = prompts.get(lang, "trader.mark.conclusion");
            String viewsMark = prompts.get(lang, "trader.mark.views");
            String template = new TraderPromptAssembler(traderMapper, prompts)
                    .platformTemplate(lang, "1h", "BTCUSDT", TraderRiskConfig.of(new AiTrader()), null);
            assertThat(template).as("%s 系统提示词要带收尾标记和看法块标记", lang.code()).contains(mark).contains(viewsMark);
            WakeFlows.Flow book = flows.choose(brief(trader(), null, List.of(), "", null, "", lang), false);
            WakeFlows.Flow search = flows.choose(brief(trader(), null, List.of(), "", null, "", lang), true);
            WakeFlows.Flow single = flows.choose(brief(trader(), "BTCUSDT", List.of(alert()), "", null, "", lang), false);
            List<String> partOnes = List.of(book.opening(), search.opening(), single.opening());
            for (String opening : partOnes) {
                assertThat(opening).as("%s 第一段要给看法块的样子", lang.code()).contains(viewsMark + "\n[BTCUSDT]\n");
            }
            List<String> texts = new ArrayList<>(partOnes);
            texts.add(decision(book));
            texts.add(decision(single));
            texts.add(flows.choose(brief(trader(), null, List.of(), "", null, "", lang), false)
                    .next(true, () -> "{}").orElseThrow().getText());
            for (String text : texts) {
                assertThat(text).as("%s 开场白的收尾标记要与系统提示词同源", lang.code()).contains(mark);
                // 另一门语言的标记一个都不许漏进来——那正是"两条指令打架"的形态
                for (AgentLang other : AgentLang.values()) {
                    if (other != lang) {
                        assertThat(text).as("%s 开场白里混进了 %s 的标记", lang.code(), other.code())
                                .doesNotContain(prompts.get(other, "trader.mark.conclusion"))
                                .doesNotContain(prompts.get(other, "trader.mark.views"));
                    }
                }
            }
        }
    }

    /** 英文唤醒的每一段（整盘轮两种走法、休眠提示、留言段、各种单币轮、交易决策段、预算用完的收尾）全文零中文 */
    @Test
    void 英文唤醒开场白全文无中文() {
        AgentLang en = AgentLang.EN;
        PromptI18nAssertions.assertNoCjk("英文第一段", bookOpening(trader(), List.of(), "", "", en, false));
        PromptI18nAssertions.assertNoCjk("英文第一段（联网）", bookOpening(trader(), List.of(), "", "", en, true));
        AiTrader windowed = trader();
        windowed.setWakeWindow("21:00-08:00");
        PromptI18nAssertions.assertNoCjk("英文第一段（带休眠提示）", bookOpening(windowed, List.of(), "", "", en, false));
        // 留言段的段头/亲笔提示/footer 都是平台文案，英文用户一个中文字都不许见；正文是委托人亲笔，拿英文造
        PromptI18nAssertions.assertNoCjk("英文第一段（带留言段）",
                bookOpening(trader(), List.of(), "", noteBlock(en, "Take profit on ETH now."), en, false));
        PromptI18nAssertions.assertNoCjk("英文交易决策段",
                decision(flows.choose(brief(trader(), null, List.of(), "", null, "", en), true)));
        PromptI18nAssertions.assertNoCjk("英文预算用完的收尾",
                flows.choose(brief(trader(), null, List.of(), "", null, "", en), true).next(true, () -> "{}").orElseThrow().getText());
        PromptI18nAssertions.assertNoCjk("viewsUnread", prompts.get(en, "trader.wake.viewsUnread",
                Map.of("mark", prompts.get(en, "trader.mark.views"), "symbols", "BTCUSDT")));

        // 单币轮：盯盘命中、波动警报、限价单成交、止损，再加强平；开了联网的交易决策段多一句要不要查外部信息；再加拒因
        AiTraderWatch watch = new AiTraderWatch();
        watch.setSymbol("BTCUSDT");
        watch.setKind("TOUCH_ABOVE");
        watch.setLevel(new BigDecimal("101000"));
        watch.setNote("breakout, chase long");
        List<WakeTrigger> triggers = List.of(new WatchTrigger(watch, new BigDecimal("101010"), BOUNDARY), alert(),
                event(TradeEvent.LIMIT_FILLED), event(TradeEvent.STOP_LOSS), event(TradeEvent.LIQUIDATION));
        for (boolean webSearch : new boolean[]{false, true}) {
            WakeFlows.Flow single = flows.choose(brief(trader(), "BTCUSDT", triggers, "", null, "", en), webSearch);
            PromptI18nAssertions.assertNoCjk("英文单币轮第一段", single.opening());
            PromptI18nAssertions.assertNoCjk("英文单币轮交易决策段", decision(single));
        }
        PromptI18nAssertions.assertNoCjk("otherSymbol", prompts.get(en, "trader.reject.otherSymbol",
                Map.of("symbol", "BTCUSDT", "given", "ETHUSDT")));
        PromptI18nAssertions.assertNoCjk("openingStage", prompts.get(en, "trader.reject.openingStage"));
    }

    private static EventTrigger event(String type) {
        return new EventTrigger(new TradeEvent(type, 42L, 9L, null, "BTCUSDT", "LONG",
                new BigDecimal("0.5"), new BigDecimal("99000"), null, BOUNDARY));
    }

    /**
     * 有待读留言：留言段整段压在第一段最末（user 消息最近因位置——留言在这儿才是"本轮要回答的问题之一"，
     * 放 system 里跟纪律同层必被压过）；反重放跟正文同位置。
     */
    @Test
    void 有留言时留言段压在第一段最末() {
        String block = noteBlock(AgentLang.ZH, "ETH 提前止盈");
        assertThat(block)
                .startsWith("\n")
                .contains("委托人的留言").contains("ETH 提前止盈")
                .as("留言段自带反重放").contains("一次性动作做过不要再做");
        assertThat(bookOpening(trader(), List.of(), "", block, AgentLang.ZH, false)).endsWith(block);

        String en = noteBlock(AgentLang.EN, "Take profit on ETH now.");
        assertThat(bookOpening(trader(), List.of(), "", en, AgentLang.EN, false))
                .endsWith(en)
                .contains("Do not repeat a one-shot action");
    }

    /** 财经日历块只在整盘轮第一段的事实区，排在这一段的问题之前 */
    @Test
    void 财经日历块排在问题之前() {
        String calendar = "【财经日历】美国 High 级宏观事件\n- 09-04 20:30 Non Farm Payrolls 实际:206K 预测:205K 前值:207K\n";
        String opening = flows.choose(brief(trader(), null, List.of(), "", calendar, "", AgentLang.ZH), false).opening();

        assertThat(opening).contains(calendar);
        assertThat(opening.indexOf(calendar)).isLessThan(opening.indexOf("本轮分两段，这是第一段"));
    }

    @Test
    void entryEventsShowCountsAndCancellationReasonInBothLanguages() {
        var plan = new AiTraderPlan(); plan.setSymbol("BTCUSDT"); plan.setSide("SHORT");
        var filled = new PlanEntry();
        filled.setLimitPrice(new BigDecimal("102")); filled.setQuantity(new BigDecimal("3")); filled.setFilledPrice(new BigDecimal("102.1"));
        var cancelled = new PlanEntry();
        cancelled.setLimitPrice(new BigDecimal("104")); cancelled.setQuantity(new BigDecimal("4"));
        for (AgentLang lang : AgentLang.values()) {
            cancelled.setReason(prompts.get(lang, "trader.cancelReason.groupClosed"));
            var counts = new TraderPlanStore.EntryCounts(3, 1, 0);
            List<UnreportedEvents.Line> lines = wakeObservation.planEvents(List.of(
                    new TraderPlanStore.EntryFilled(plan, filled, counts),
                    new TraderPlanStore.EntryCancelled(plan, cancelled, counts)), lang);
            assertThat(lines).extracting(UnreportedEvents.Line::symbol).containsExactly("BTCUSDT", "BTCUSDT");
            String text = pack(lang, lines.stream().map(UnreportedEvents.Line::text).collect(Collectors.joining()),
                    List.of(), List.of(), Map.of()).text();
            assertThat(text).contains("102 × 3", "104 × 4", "102.1", cancelled.getReason());
            assertThat(text).contains(lang == AgentLang.ZH ? "共 3 档，已成交 1 档，还挂 0 档" : "3 entries, 1 filled, 0 pending");
            if (lang == AgentLang.EN) PromptI18nAssertions.assertNoCjk("entry events", text);
        }
    }

    /** 观察包（账户/上一轮结论）的文案：英文侧零中文（含全角【】），中文侧段头齐全；没承诺、没事件就不算忙 */
    @Test
    void 观察包中英文案无中文() {
        WakeObservation.Pack en = pack(AgentLang.EN, "", List.of(), List.of(), Map.of());
        PromptI18nAssertions.assertNoCjk("英文观察包", en.text());
        PromptI18nAssertions.assertNoCjk("英文第一段（带观察包）", bookOpening(trader(), List.of(), en.text(), "", AgentLang.EN, false));
        assertThat(en.text()).contains("[Account]").contains("[Last round's conclusion]");

        WakeObservation.Pack zh = pack(AgentLang.ZH, "", List.of(), List.of(), Map.of());
        assertThat(zh.text()).contains("【当前账户】").contains("\"equity\":10000.00")
                .contains("【上一轮结论】本局还没有上一轮结论");
    }

    /**
     * 单币轮的观察包只列那个币的持仓和挂单、只带它自己的结论段；权益和合计风险照全账户算。
     * 账户概况里别的币只给数字，最后一行大盘参考；这个币本身是 BTCUSDT 时不给大盘参考
     */
    @Test
    void 单币轮观察包只出那个币账户概况别的币只给数字() {
        AiTrader t = trader();
        t.setSymbols("BTCUSDT,ETHUSDT");
        FuturesPositionDTO eth = openPos("ETHUSDT", "LONG", "2", "3000");
        FuturesPositionDTO btc = openPos("BTCUSDT", "SHORT", "0.1", "100000");
        // 别的币的挂单：限价 101000 × 0.1，止损 103000，成交后被打掉亏 200 = 权益的 2%
        FuturesOrderResponse btcOrder = new FuturesOrderResponse();
        btcOrder.setSymbol("BTCUSDT");
        btcOrder.setOrderSide("OPEN_SHORT");
        btcOrder.setLimitPrice(new BigDecimal("101000"));
        btcOrder.setQuantity(new BigDecimal("0.1"));
        btcOrder.setStopLosses(List.of(new FuturesStopLoss("s", new BigDecimal("103000"), new BigDecimal("0.1"))));
        Map<String, JsonNode> quotes = Map.of(
                "BTCUSDT", MAPPER.readTree("{\"markPrice\":\"100000.00\",\"lastFundingRate\":\"0.0001\"}"),
                "ETHUSDT", MAPPER.readTree("{\"markPrice\":\"3010.00\",\"lastFundingRate\":\"0.0002\"}"));
        when(positionPath.changes("BTCUSDT", BOUNDARY)).thenReturn(Arrays.asList(new BigDecimal("0.42"), null, null));
        when(positionPath.changes("ETHUSDT", BOUNDARY)).thenReturn(Arrays.asList(new BigDecimal("-0.10"), null, null));
        Map<String, WakeObservation.Segment> segments = Map.of(
                "ETHUSDT", new WakeObservation.Segment(BOUNDARY - 3_600_000L, AgentLang.ZH, "判断：区间\n动作：HOLD\n等待：无"));

        for (AgentLang lang : AgentLang.values()) {
            String packText = wakeObservation.assemble(t, WakeScope.of(t, "ETHUSDT"), new BigDecimal("10000"), List.of(eth, btc),
                    List.of(), "", List.of(), "", null, segments, Map.of("ETHUSDT", "  ETH 看法对账\n"), BOUNDARY, lang,
                    List.of(), List.of(), Map.of()).text();
            // 看法对账跟在这个币的结论段下面
            assertThat(packText).contains("\"symbol\":\"ETHUSDT\"").doesNotContain("\"symbol\":\"BTCUSDT\"")
                    .contains("[ETHUSDT]").contains("判断：区间\n动作：HOLD\n等待：无\n  ETH 看法对账\n").doesNotContain("[BTCUSDT]");
            String overview = wakeObservation.accountOverview("ETHUSDT", new BigDecimal("10000"), new BigDecimal("8200.5"),
                    List.of(eth, btc), List.of(btcOrder), quotes, BOUNDARY, lang);
            assertThat(overview).contains("10000.00").contains("8200.50").contains("BTCUSDT SHORT").contains("0.1 @100000")
                    .contains("101000").contains("2.00%").doesNotContain("ETHUSDT LONG");
            String coin = wakeObservation.coinFacts(t, "ETHUSDT", Map.of(), BOUNDARY, quotes, BOUNDARY, lang);
            assertThat(coin).contains("ETHUSDT").contains("3010").contains("-0.10%");
            if (lang == AgentLang.ZH) {
                assertThat(overview).contains("【账户概况】").contains("大盘参考：BTCUSDT 标记价 100000，1h / 4h / 24h 涨跌 +0.42% / — / —");
            } else {
                PromptI18nAssertions.assertNoCjk("英文账户概况", overview);
                PromptI18nAssertions.assertNoCjk("英文单币行情", coin);
            }
            assertThat(wakeObservation.accountOverview("BTCUSDT", new BigDecimal("10000"), null, List.of(btc), List.of(),
                    quotes, BOUNDARY, lang))
                    .doesNotContain(lang == AgentLang.ZH ? "大盘参考" : "Market benchmark")
                    .contains(prompts.get(lang, "trader.wake.single.otherNone"));
        }
    }

    private static FuturesPositionDTO openPos(String symbol, String side, String quantity, String entry) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId((long) symbol.hashCode());
        p.setSymbol(symbol);
        p.setSide(side);
        p.setQuantity(new BigDecimal(quantity));
        p.setEntryPrice(new BigDecimal(entry));
        p.setMarkPrice(new BigDecimal(entry));
        p.setLeverage(10);
        p.setUnrealizedPnl(BigDecimal.ZERO);
        return p;
    }

    /**
     * 近 24 小时自己的开平仓：开的、平的各一行，按币分开、各自按时间排。24 小时前开、这期间平的只有平仓那一行；
     * 这期间开、现在还拿着的注明还持有；配不上计划的开仓行不带止损和论点；更早开平的不列。单币轮只列那个币的；一件都没有就没有这一块
     */
    @Test
    void 近24小时的开平仓一件一行() {
        long hour = 3_600_000L;
        FuturesPositionDTO oldShort = position(1L, "BTCUSDT", "SHORT", "100000", BOUNDARY - 30 * hour);
        closed(oldShort, BOUNDARY - 20 * hour, "STOP_LOSS", "101500", "-35.2");
        FuturesPositionDTO btcLong = position(2L, "BTCUSDT", "LONG", "100000", BOUNDARY - 5 * hour);
        closed(btcLong, BOUNDARY - 3 * hour, "FILLED", "101000", "12");
        FuturesPositionDTO stale = position(3L, "ETHUSDT", "LONG", "3000", BOUNDARY - 40 * hour);
        closed(stale, BOUNDARY - 30 * hour, "FILLED", "3100", "50");
        FuturesPositionDTO ethHeld = position(4L, "ETHUSDT", "LONG", "3000", BOUNDARY - 2 * hour);
        FuturesPositionDTO btcHeld = position(5L, "BTCUSDT", "SHORT", "101200", BOUNDARY - hour);
        List<AiTraderPlan> plans = List.of(plan(2L, "BTCUSDT", "LONG", "98000", "BREAKOUT", "1h 收盘跌回 99000"),
                plan(4L, "ETHUSDT", "LONG", "2900", "PULLBACK", "跌破 2950"));
        List<FuturesPositionDTO> closedList = List.of(btcLong, oldShort, stale);
        List<FuturesPositionDTO> open = List.of(ethHeld, btcHeld);
        AiTrader t = trader();
        t.setSymbols("BTCUSDT,ETHUSDT");

        assertThat(wakeObservation.ownTrades(WakeScope.book(t), closedList, open, plans, BOUNDARY, AgentLang.ZH)).isEqualTo("\n"
                + "【近 24 小时你自己的开平仓】（代码按仓位记录逐件列出，按币分开、按时间排；净盈亏已计入手续费与资金费；影子单不在这里）\n"
                + "- BTCUSDT " + SGT.shortFormat(BOUNDARY - 20 * hour) + " SHORT 止损带走 @101500，净盈亏 -35.20 USDT\n"
                + "- BTCUSDT " + SGT.shortFormat(BOUNDARY - 5 * hour)
                + " 开 LONG @100000，计划止损 98000；计划里写的：BREAKOUT / 失效条件：1h 收盘跌回 99000\n"
                + "- BTCUSDT " + SGT.shortFormat(BOUNDARY - 3 * hour) + " LONG 主动平仓 @101000，净盈亏 12.00 USDT\n"
                + "- BTCUSDT " + SGT.shortFormat(BOUNDARY - hour) + " 开 SHORT @101200；现在还持有\n"
                + "- ETHUSDT " + SGT.shortFormat(BOUNDARY - 2 * hour)
                + " 开 LONG @3000，计划止损 2900；计划里写的：PULLBACK / 失效条件：跌破 2950；现在还持有\n");
        PromptI18nAssertions.assertNoCjk("英文开平仓",
                wakeObservation.ownTrades(WakeScope.book(t), closedList, open, List.of(), BOUNDARY, AgentLang.EN));
        assertThat(wakeObservation.ownTrades(WakeScope.of(t, "ETHUSDT"), closedList, open, plans, BOUNDARY, AgentLang.ZH))
                .contains("ETHUSDT").doesNotContain("BTCUSDT");
        assertThat(wakeObservation.ownTrades(WakeScope.book(t), List.of(stale), List.of(), plans, BOUNDARY, AgentLang.ZH)).isEmpty();
    }

    private static FuturesPositionDTO position(long id, String symbol, String side, String entry, long openedAt) {
        FuturesPositionDTO p = new FuturesPositionDTO();
        p.setId(id);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setEntryPrice(new BigDecimal(entry));
        p.setCreatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(openedAt), ZoneId.systemDefault()));
        p.setUpdatedAt(p.getCreatedAt());
        return p;
    }

    private static void closed(FuturesPositionDTO p, long closedAt, String closedBy, String price, String pnl) {
        p.setStatus("CLOSED");
        p.setClosedBy(closedBy);
        p.setClosedPrice(new BigDecimal(price));
        p.setClosedPnl(new BigDecimal(pnl));
        p.setUpdatedAt(LocalDateTime.ofInstant(Instant.ofEpochMilli(closedAt), ZoneId.systemDefault()));
    }

    private static AiTraderPlan plan(long positionId, String symbol, String side, String stop, String playType, String invalidation) {
        AiTraderPlan p = new AiTraderPlan();
        p.setPositionId(positionId);
        p.setSymbol(symbol);
        p.setSide(side);
        p.setStopLossPrice(new BigDecimal(stop));
        p.setPlayType(playType);
        p.setInvalidationCondition(invalidation);
        return p;
    }

    /**
     * 账户块下面那一行权益轨迹：24h / 72h 前取那一刻或更早最近的一次唤醒记下的权益，本局那时还没开始写占位；最高连现在一起比。
     * 本局 30 小时前醒过一次（9,500），20 小时前 10,400 是最高，2 小时前 9,900，现在 10,000
     */
    @Test
    void 权益轨迹取各次唤醒记下的权益() {
        AiTraderDecisionMapper decisions = mock(AiTraderDecisionMapper.class);
        WakeObservation obs = new WakeObservation(decisions, mock(DecisionText.class), prompts, positionPath, crossAssets, binance);
        long hour = 3_600_000L;
        when(decisions.selectList(any())).thenReturn(List.of(wake(BOUNDARY - 30 * hour, "9500"),
                wake(BOUNDARY - 20 * hour, "10400"), wake(BOUNDARY - 2 * hour, "9900")));

        assertThat(obs.equityTrack(trader(), new BigDecimal("10000"), BOUNDARY, AgentLang.ZH)).isEqualTo(
                "权益轨迹：现在 10000 USDT；24h 前 9500（07-26 19:00 那次唤醒）；72h 前 —；本局最高 10400（07-27 05:00）\n");
        String en = obs.equityTrack(trader(), new BigDecimal("10000"), BOUNDARY, AgentLang.EN);
        PromptI18nAssertions.assertNoCjk("英文权益轨迹", en);
        assertThat(en).contains("24h ago 9500 (the wake-up at 07-26 19:00)");
    }

    private static AiTraderDecision wake(long wakeTime, String equity) {
        AiTraderDecision d = new AiTraderDecision();
        d.setWakeTime(wakeTime);
        d.setEquity(new BigDecimal(equity));
        return d;
    }

    /** 承诺块：在盯的价格条件带"离现价多远"，中英各自成文；布了条件就算忙 */
    @Test
    void 承诺块列出在盯的条件与离现价多远() {
        AiTraderWatch w = new AiTraderWatch();
        w.setSymbol("BTCUSDT");
        w.setKind("TOUCH_ABOVE");
        w.setLevel(new BigDecimal("65000"));
        w.setNote("breakout, chase long"); // 备注是模型自己写的，英文 trader 写英文，不算平台文案
        w.setCreatedWakeTime(BOUNDARY - 3_600_000L);
        Map<String, BigDecimal> marks = Map.of("BTCUSDT", new BigDecimal("64000"));

        WakeObservation.Pack zh = pack(AgentLang.ZH, "", List.of(), List.of(w), marks);
        assertThat(zh.text()).contains("【你的承诺】")
                .contains("- BTCUSDT 触及 65000 以上（备注：breakout, chase long）：未命中；现价 64000，在 65000 下方 1.54%");

        WakeObservation.Pack en = pack(AgentLang.EN, "", List.of(), List.of(w), marks);
        PromptI18nAssertions.assertNoCjk("英文承诺块", en.text());
        assertThat(en.text()).contains("[Your commitments]").contains("1.54% below 65000");
    }

    /** 带预案的条件：承诺块里那条后面写明命中后平台会做什么、叫不叫醒；执行过的，补报时备注后面跟着结果 */
    @Test
    void 预案在承诺块写明动作命中后带上执行结果() {
        AiTraderWatch armed = new AiTraderWatch();
        armed.setSymbol("BTCUSDT");
        armed.setKind("TOUCH_BELOW");
        armed.setLevel(new BigDecimal("63000"));
        armed.setNote("market breaks, cut the alt");
        armed.setActionJson("{\"type\":\"CLOSE\",\"positionId\":12,\"closePercent\":50,\"symbol\":\"ETHUSDT\",\"side\":\"LONG\"}");
        AiTraderWatch fired = new AiTraderWatch();
        fired.setSymbol("ETHUSDT");
        fired.setKind("TOUCH_ABOVE");
        fired.setLevel(new BigDecimal("3100"));
        fired.setFiredAt(BOUNDARY - 600_000L);
        fired.setFiredPrice(new BigDecimal("3101"));
        fired.setNote("lock breakeven");
        fired.setActionJson("{\"type\":\"MOVE_STOP\",\"positionId\":12,\"stopLossPrice\":3050,\"symbol\":\"ETHUSDT\",\"side\":\"LONG\"}");
        fired.setActionOk(true);
        fired.setActionResult("ETHUSDT LONG 止损 3000→3050");

        String zh = pack(AgentLang.ZH, "", List.of(fired), List.of(armed), Map.of()).text();
        assertThat(zh)
                .contains("- BTCUSDT 触及 63000 以下（备注：market breaks, cut the alt）：未命中；预案：命中后平台市价平掉 ETHUSDT LONG（positionId 12）的 50%，然后叫醒你")
                .contains("你的备注：lock breakeven｜预案已由平台执行：ETHUSDT LONG 止损 3000→3050");

        fired.setActionResult("ETHUSDT LONG stop 3000→3050");
        String en = pack(AgentLang.EN, "", List.of(fired), List.of(armed), Map.of()).text();
        PromptI18nAssertions.assertNoCjk("英文预案", en);
        assertThat(en).contains("standing order: when it fires the platform closes 50% of ETHUSDT LONG (positionId 12) at market, then wakes you")
                .contains("standing order carried out by the platform: ETHUSDT LONG stop 3000→3050");
    }

    /**
     * 行情快照：大盘参考不在可交易币里也排第一行并标出来，涨跌缺的那格写"—"；
     * 美股参考只留纳指期货、标普期货、VIX；英文侧零中文
     */
    @Test
    void 行情快照带大盘参考和美股参考() {
        when(positionPath.changes("BTCUSDT", BOUNDARY))
                .thenReturn(Arrays.asList(new BigDecimal("0.42"), new BigDecimal("-1.30"), null));
        when(positionPath.changes("ZECUSDT", BOUNDARY))
                .thenReturn(List.of(new BigDecimal("-2.10"), new BigDecimal("3.05"), new BigDecimal("12.80")));
        when(crossAssets.snapshot()).thenReturn(List.of(
                new CrossAssetService.Quote("NQ=F", "Nasdaq 100 futures", new BigDecimal("25000.50"),
                        new BigDecimal("-0.85"), new BigDecimal("1.20"), BOUNDARY),
                new CrossAssetService.Quote("GC=F", "Gold futures (USD/oz)", new BigDecimal("4100.00"),
                        new BigDecimal("0.30"), new BigDecimal("2.00"), BOUNDARY)));
        Map<String, JsonNode> quotes = Map.of(
                "BTCUSDT", MAPPER.readTree("{\"markPrice\":\"100000.00\",\"lastFundingRate\":\"0.0001\"}"),
                "ZECUSDT", MAPPER.readTree("{\"markPrice\":\"512.30\",\"lastFundingRate\":\"-0.0002\"}"));

        assertThat(wakeObservation.snapshot(quotes, List.of("ZECUSDT"), BOUNDARY, AgentLang.ZH)).isEqualTo(
                "- BTCUSDT（大盘参考，不可交易） 标记价 100000，1h / 4h / 24h 涨跌 +0.42% / -1.30% / —，资金费率 0.0001\n"
                        + "- ZECUSDT 标记价 512.3，1h / 4h / 24h 涨跌 -2.10% / +3.05% / +12.80%，资金费率 -0.0002\n"
                        + prompts.get(AgentLang.ZH, "trader.wake.equitiesHeader") + "\n"
                        + "- 纳指期货 25000.5，较昨收 -0.85%（" + SGT.format(BOUNDARY) + "）\n");
        PromptI18nAssertions.assertNoCjk("英文行情快照",
                wakeObservation.snapshot(quotes, List.of("ZECUSDT"), BOUNDARY, AgentLang.EN));
    }

    /** 各币摘要：大盘参考不在可交易币里也给一行并标出来 */
    @Test
    void 各币摘要带大盘参考() {
        when(positionPath.symbol("BTCUSDT", null, BOUNDARY, 3_600_000L)).thenReturn(new CaseFileBuilder.MarketWindow(
                "BTCUSDT", BOUNDARY - 3_600_000L, BOUNDARY, new BigDecimal("100000"), new BigDecimal("100900"),
                BOUNDARY - 1_800_000L, new BigDecimal("99800"), BOUNDARY - 600_000L, new BigDecimal("100500")));
        AiTrader t = trader();
        t.setSymbols("ZECUSDT");

        List<String> rows = WakeObservation.board(List.of("ZECUSDT"));
        assertThat(wakeObservation.symbolsSummary(t, rows, List.of("ZECUSDT"), Map.of(), BOUNDARY, AgentLang.ZH))
                .contains("- BTCUSDT（大盘参考，不可交易） ").doesNotContain("ZECUSDT");
        PromptI18nAssertions.assertNoCjk("英文各币摘要",
                wakeObservation.symbolsSummary(t, rows, List.of("ZECUSDT"), Map.of(), BOUNDARY, AgentLang.EN));
    }

    /** 一个币的窗口从上次看过它的那一轮算起：看整盘的一轮，或只处理它的那一轮；只处理别的币的那几轮不算 */
    @Test
    void 各币的窗口从上次看过它的那一轮算起() {
        AiTraderDecisionMapper decisions = mock(AiTraderDecisionMapper.class);
        WakeObservation observation = new WakeObservation(decisions, mock(DecisionText.class), prompts, positionPath,
                crossAssets, binance);
        // 一小时前有一轮看整盘的，十分钟前有一轮只处理 ETH 的
        long book = BOUNDARY - 3_600_000L;
        long eth = BOUNDARY - 600_000L;
        when(decisions.selectList(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<AiTraderDecision> q = call.getArgument(0);
            assertThat(q.getSqlSegment()).contains("symbol IS NULL OR symbol =");
            AiTraderDecision d = new AiTraderDecision();
            d.setWakeTime(q.getParamNameValuePairs().containsValue("ETHUSDT") ? eth : book);
            return List.of(d);
        });

        assertThat(observation.lastSeen(trader(), BOUNDARY, List.of("BTCUSDT", "ETHUSDT")))
                .containsEntry("BTCUSDT", book).containsEntry("ETHUSDT", eth);
    }

    /** 整盘轮的近期走势进第一段的事实区：紧跟行情快照（含美股参考）、在日历之前；后面几段重拉快照时不再带 */
    @Test
    void 整盘轮近期走势跟在快照后面只出一次() {
        AiTrader t = trader();
        t.setSymbols("ZECUSDT");
        when(crossAssets.snapshot()).thenReturn(List.of(new CrossAssetService.Quote("NQ=F", "Nasdaq 100 futures",
                new BigDecimal("25000.50"), new BigDecimal("-0.85"), new BigDecimal("1.20"), BOUNDARY)));
        Map<String, JsonNode> quotes = Map.of(
                "ZECUSDT", MAPPER.readTree("{\"markPrice\":\"512.30\",\"lastFundingRate\":\"-0.0002\"}"));
        WakeFlows.Flow flow = flows.choose(new WakeFlows.Brief(t, WakeScope.book(t), AgentLang.ZH, BOUNDARY, List.of(), List.of(),
                new WakeObservation.Pack("", Map.of()), "【财经日历】\n", "", quotes, "", ""), true);

        String opening = flow.opening();
        String header = prompts.get(AgentLang.ZH, "trader.wake.moves.header");
        assertThat(opening.indexOf(header)).isGreaterThan(opening.indexOf("- 纳指期货")).isLessThan(opening.indexOf("【财经日历】"));
        // 后面两段：要不要搜，交易决策段（重拉了一次快照）
        flow.replied(new AssistantMessage("答完了。"));
        String search = flow.next(false, () -> "{}").orElseThrow().getText();
        assertThat(search + decision(flow)).doesNotContain(header);
    }

    /** 单币轮的近期走势接在这个币的行情那一行后面、账户概况之前：先是这个币，再是一份标成大盘参考的 BTCUSDT */
    @Test
    void 单币轮近期走势接在这个币的行情后面另附大盘参考() {
        AiTrader t = trader();
        t.setSymbols("BTCUSDT,ETHUSDT");
        Map<String, JsonNode> quotes = Map.of(
                "ETHUSDT", MAPPER.readTree("{\"markPrice\":\"3010.00\",\"lastFundingRate\":\"0.0002\"}"));
        AlertTrigger eth = new AlertTrigger("ETHUSDT", new BigDecimal("5.2"), new BigDecimal("3010"), AlertTrigger.UP, BOUNDARY);

        String opening = flows.choose(new WakeFlows.Brief(t, WakeScope.of(t, "ETHUSDT"), AgentLang.ZH, BOUNDARY, List.of(eth),
                List.of(), new WakeObservation.Pack("", Map.of()), null, "", quotes, "【账户概况】\n", ""), false).opening();

        assertThat(opening.indexOf("ETHUSDT 标记价 3010")).isLessThan(opening.indexOf("【近期走势】"));
        assertThat(opening.indexOf("\n- ETHUSDT 走势：")).isGreaterThan(opening.indexOf("【近期走势】"))
                .isLessThan(opening.indexOf("\n- BTCUSDT（大盘参考） 走势："));
        assertThat(opening.indexOf("\n- BTCUSDT（大盘参考） 走势：")).isLessThan(opening.indexOf("【账户概况】"));
    }

    /** 观察包紧跟头部事实：整盘轮在快照之前；单币轮在"只处理哪个币"之后、这一轮的问题之前 */
    @Test
    void 观察包排在头部事实之后() {
        String obs = "\n【当前账户】\n{}\n";
        Map<String, JsonNode> quotes = Map.of(
                "BTCUSDT", MAPPER.readTree("{\"markPrice\":\"100000\",\"lastFundingRate\":\"0.0001\"}"));
        String book = flows.choose(new WakeFlows.Brief(trader(), WakeScope.book(trader()), AgentLang.ZH, BOUNDARY, List.of(),
                List.of(), new WakeObservation.Pack(obs, Map.of()), null, "", quotes, "", ""), false).opening();
        assertThat(book.indexOf(obs)).isGreaterThan(book.indexOf("新一根 1h K线已收盘"));
        assertThat(book.indexOf(obs)).isLessThan(book.indexOf("行情快照"));

        String alert = alertOpening(trader(), obs, AgentLang.ZH);
        assertThat(alert.indexOf(obs)).isGreaterThan(alert.indexOf("这一轮只处理 BTCUSDT"));
        assertThat(alert.indexOf(obs)).isLessThan(alert.indexOf("上面是这个币的波动警报"));
    }

    /** 中文整盘轮第一段的头和问题逐字钉死：问题末尾是按可交易币生成的看法块样子 */
    @Test
    void 中文整盘轮第一段逐字不变() {
        assertThat(bookOpening(trader(), List.of(), "", "", AgentLang.ZH, false))
                .startsWith("新一根 1h K线已收盘（" + TIME_FMT.format(Instant.ofEpochMilli(BOUNDARY)) + "）。")
                .endsWith("本轮分两段，这是第一段。先对着【上一轮结论】里各币下面的看法对账，读上面的事实，"
                        + "给每个可交易币定下看法（4h、24h 方向和行情类型）。"
                        + "再处置你自己留下的事：【自上次唤醒以来】里的结局先对账，命中的盯盘条件，布它时你写的备注现在还该照做吗；"
                        + "【你的承诺】只处置有变化的——失效条件被触发或快到的、挂单该撤的、等的条件到了的，没变化的不用逐条复述；"
                        + "委托人的留言按它段内的说明办。"
                        + "开仓、加仓、反手要到下一段才能做，这一段会被拒；其余工具两段都能用。这一段不写[本轮结论]块。"
                        + "下一段会给刷新后的账户和行情、经验提醒（有的话），再由你决定交易、布盯盘并收尾。"
                        + "最后在回复末尾写本轮看法块，第一行照抄，每个可交易币一段：\n"
                        + "[本轮看法]\n[BTCUSDT]\n看法：4h 看涨/看跌/不确定，24h 看涨/看跌/不确定，行情 单边/震荡/说不准（每项三选一）");
        AiTrader two = trader();
        two.setSymbols("ETHUSDT,BTCUSDT");
        assertThat(bookOpening(two, List.of(), "", "", AgentLang.ZH, false)).endsWith("\n[本轮看法]\n[BTCUSDT]\n"
                + "看法：4h 看涨/看跌/不确定，24h 看涨/看跌/不确定，行情 单边/震荡/说不准（每项三选一）\n[ETHUSDT]\n看法：…（同上格式）");
    }

    /** 中文交易决策段（整盘轮、单币轮）和预算用完的收尾逐字钉死：没有经验提醒时只有刷新的账户、行情和问题 */
    @Test
    void 中文交易决策段和收尾逐字不变() {
        String head = "交易决策段。以下是刷新后的账户、挂单和行情，读取时间 " + TIME_FMT.format(Instant.ofEpochMilli(BOUNDARY))
                + "（UTC+8）。前面已经执行的动作仍然有效，以最新账户为准。\n{}\n";
        assertThat(decision(flows.choose(brief(trader(), null, List.of(), "", null, "", AgentLang.ZH), false)))
                .isEqualTo(head + "本轮看整盘，覆盖每个可交易币及现有持仓、挂单和承诺。\n"
                        + "结合最新事实、委托人留言和计划决定是否交易，可以开仓、加仓、反手或继续等待：仓位了结的，重进还是观望；"
                        + "前面没定下的挂单去留，也在这里定。用到外部材料的，按外部材料规则判断证据，采用时说明来源、时间和它改变了哪一点。"
                        + "需要改变盯盘条件时用 set_watch，一次替换该币整组条件，要保留的旧条件一起带上；每个方向只能布一条；"
                        + "还在盯的条件不用重布。最后用[本轮结论]固定格式收尾，只写有变化的币，看法行写你在本轮看法块里定下的，"
                        + "这一段改了主意的写改后的、在判断行说明改了什么；概括本轮各段实际执行的动作，已做的不要重做。");
        assertThat(decision(flows.choose(brief(trader(), "BTCUSDT", List.of(alert()), "", null, "", AgentLang.ZH), false)))
                .isEqualTo(head + "这一段：结合把你叫醒的事、你前面写下的看法和最新事实，决定 BTCUSDT 开仓、加仓、反手还是继续等。\n"
                        + "收尾：BTCUSDT 的盯盘条件要变就用 set_watch 重布（一次整组替换该币全部条件，要留的旧条件一并带上；"
                        + "每个方向只能布一条）；不用变就不动。"
                        + "最后用[本轮结论]固定格式收尾：BTCUSDT 本轮有变化（看法变了、判断变了、对它做了动作、或者等待条件变了）"
                        + "就写 [BTCUSDT] 这一段，看法行写你在本轮看法块里定下的，这一段改了主意的写改后的、在判断行说明改了什么，"
                        + "概括本轮实际执行的动作；没变化就不写这一段，[本轮结论]下面只写一行「BTCUSDT 无变化」，"
                        + "它最近一次写下的那段原样沿用。别的币的段都不写。");
        assertThat(flows.choose(brief(trader(), null, List.of(), "", null, "", AgentLang.ZH), false)
                .next(true, () -> "{}").orElseThrow().getText())
                .isEqualTo("本轮模型调用预算已用完，不再调用任何工具，set_watch 也不行。根据已有回执，用[本轮结论]固定格式收尾，"
                        + "只写有变化的币，看法行写你这一轮对它的看法（已经写了本轮看法块的，照那里定下的写）；"
                        + "概括本轮各段实际执行的动作，没核实的保持未知，没执行的交易和盯盘不能写成已完成，要等的条件写进等待行。");
        // 单币轮的收尾只写那个币
        assertThat(flows.choose(brief(trader(), "BTCUSDT", List.of(alert()), "", null, "", AgentLang.ZH), false)
                .next(true, () -> "{}").orElseThrow().getText())
                .isEqualTo("本轮模型调用预算已用完，不再调用任何工具，set_watch 也不行。根据已有回执，用[本轮结论]固定格式收尾："
                        + "BTCUSDT 本轮有变化就写 [BTCUSDT] 这一段，看法行写你这一轮对它的看法（已经写了本轮看法块的，照那里定下的写），"
                        + "概括本轮实际执行的动作；没变化就不写这一段，[本轮结论]下面只写一行「BTCUSDT 无变化」。别的币的段都不写。"
                        + "没核实的保持未知，没执行的交易和盯盘不能写成已完成，要等的条件写进等待行。");
    }

    /** 整盘的联网轮：开场白交代分三段，第一段只核查事实；被不归某一个币的事叫醒的整盘轮，头换成那件事，问题不变 */
    @Test
    void onlineFactsAndSearchAssessmentHaveSeparateInstructionsInBothLanguages() {
        for (AgentLang lang : AgentLang.values()) {
            String mark = prompts.get(lang, "trader.mark.conclusion");
            String search = prompts.get(lang, "trader.wake.searchQuestion");
            String facts = prompts.get(lang, "trader.wake.factsQuestion", Map.of("mark", mark, "views", "")).strip();
            assertThat(bookOpening(trader(), List.of(), "", "", lang, true))
                    .contains(prompts.get(lang, "trader.wake.routineFlow")).contains(facts).doesNotContain(search);
            assertThat(bookOpening(trader(), List.of(event(TradeEvent.CROSS_LIQUIDATION)), "", "", lang, true))
                    .contains(prompts.get(lang, "trader.wake.triggerNotice", Map.of("interval", "1h")))
                    .contains(facts).doesNotContain(search);
            for (String key : List.of("factsQuestion", "searchQuestion", "searchInstruction", "tradingQuestion", "exhausted")) {
                String text = prompts.get(lang, "trader.wake." + key, Map.of("mark", mark, "views", ""));
                assertThat(text).doesNotContain("{{");
                if (lang == AgentLang.EN) {
                    PromptI18nAssertions.assertNoCjk(key, text);
                }
            }
        }
        // 前两段只说代码真拦的：开仓、加仓、反手会被拒，别的不限
        for (String key : List.of("routineFlow", "factsQuestion", "searchQuestion")) {
            assertThat(prompts.get(AgentLang.ZH, "trader.wake." + key, Map.of("mark", "[本轮结论]", "views", "")))
                    .contains("开仓、加仓、反手要到").contains("其余工具")
                    .doesNotContain("不布盯盘").doesNotContain("收紧止损").doesNotContain("已有事实要求");
        }
    }

    /** 权益在两小时前到过 10000，现在 8500.12，回落 15% */
    private static EquityDropTrigger equityDrop() {
        return new EquityDropTrigger(new BigDecimal("10000.00000000"), BOUNDARY - 7_200_000L,
                new BigDecimal("8500.12345678"), new BigDecimal("15.00"), new BigDecimal("15.0"), BOUNDARY + 300_000L);
    }

    /**
     * 权益回落警报叫醒的整盘轮：开头报权益回落的事实、注明当前 K 线没收盘，第一段的问题前面多问一句，后面和例行轮一样走。
     * 插进在跑的整盘轮时问的是同一件事。中英各钉一遍，英文零中文
     */
    @Test
    void 权益回落警报的开场白和插话() {
        TriggerText triggerText = new TriggerText(prompts);
        assertThat(triggerText.line(equityDrop(), AgentLang.ZH)).isEqualTo("权益回落警报（"
                + TIME_FMT.format(Instant.ofEpochMilli(BOUNDARY + 300_000L)) + "）：账户权益现在 8500.12 USDT，上次回落警报以来最高到过 10000 USDT（"
                + TIME_FMT.format(Instant.ofEpochMilli(BOUNDARY - 7_200_000L)) + "），回落 15%，到了委托人设的 15%。");
        for (AgentLang lang : AgentLang.values()) {
            String line = triggerText.line(equityDrop(), lang);
            for (boolean webSearch : new boolean[]{false, true}) {
                String opening = bookOpening(trader(), List.of(equityDrop()), "", "", lang, webSearch);
                String stage = prompts.get(lang, webSearch ? "trader.wake.factsQuestion" : "trader.wake.stageQuestion",
                        Map.of("mark", prompts.get(lang, "trader.mark.conclusion"), "views", ""));
                assertThat(opening).startsWith(line)
                        .contains(prompts.get(lang, "trader.wake.triggerNotice", Map.of("interval", "1h")))
                        .contains(prompts.get(lang, "trader.wake.equityDropQuestion") + '\n' + stage.strip())
                        .doesNotContain("{{");
                if (lang == AgentLang.EN) {
                    PromptI18nAssertions.assertNoCjk("英文权益回落警报开场白", opening);
                }
            }
            String interjection = triggerText.interjection(equityDrop(), null, lang);
            assertThat(interjection).contains(line).endsWith(prompts.get(lang, "trader.wake.interject.equityDrop"));
            if (lang == AgentLang.EN) {
                PromptI18nAssertions.assertNoCjk("英文权益回落警报插话", interjection);
                PromptI18nAssertions.assertNoCjk("英文权益回落警报补报", triggerText.missedEquityDrop(equityDrop(), lang));
            }
        }
    }

    /** 警报里"距下一次例行唤醒"要看时段：时段末尾的警报，下次醒是时段再开门那一刻，不是下一根 */
    @Test
    void 警报开场白的下次例行唤醒按时段算() {
        AiTrader t = trader();
        // BOUNDARY 是新加坡时间 01:00，时段内最后一根；下一边界 02:00 已出时段，再醒是 08:00
        t.setWakeWindow("08:00-01:00");

        assertThat(alertOpening(t, "", AgentLang.ZH))
                .contains("距下一次例行唤醒还有约 420 分钟");
    }

    /** 中文波动警报的单币轮第一段逐字不变（中间这个币的行情和近期走势另有用例钉） */
    @Test
    void 中文警报开场白逐字不变() {
        String time = TIME_FMT.format(Instant.ofEpochMilli(BOUNDARY));
        assertThat(alertOpening(trader(), "", AgentLang.ZH))
                .startsWith("行情波动警报（" + time + "）：BTCUSDT 标记价 5 分钟内振幅 5.2%（最高减最低再除以最低），"
                        + "到了这个币的警报线（基准线 × 委托人设的灵敏度系数；基准线按近 14 天 5m K线算，算不出时用平台定的固定值）；"
                        + "方向：上涨（这 5 分钟末价对首价），标记价 100000\n"
                        + "本局还没有哪一轮看过 BTCUSDT，距下一次例行唤醒还有约 60 分钟。\n"
                        + "注意：本次不是例行唤醒，当前这根 1h K线还没收盘，此刻没有收盘价可对。\n"
                        + "这一轮只处理 BTCUSDT：交易和盯盘工具只对它生效，对别的币的动作会被拒；行情和数据工具不限币。"
                        + "别的币的结论和盯盘条件原样保留，由它们自己的那一轮和例行轮管。\n")
                .endsWith("\n本轮分两段：这一段先处理把你叫醒的事，最后写下这个币的看法；"
                        + "下一段给刷新后的账户和行情、经验提醒（有的话），再决定开不开仓并收尾。开仓、加仓、反手要到下一段才能做，这一段会被拒；其余工具两段都能用。\n"
                        + "上面是这个币的波动警报：它的仓位和挂单怎么处理？这波波动和持仓的计划对得上还是对不上，要不要先用工具求证、求证到哪一步由你定。\n"
                        + "被叫醒本身不是动作的理由，也不是不动的理由。\n"
                        + "这一段不写[本轮结论]块。最后在回复末尾写本轮看法块，第一行照抄，只写 BTCUSDT：\n"
                        + "[本轮看法]\n[BTCUSDT]\n看法：4h 看涨/看跌/不确定，24h 看涨/看跌/不确定，行情 单边/震荡/说不准（每项三选一）");
    }

    /** 单币轮说的是这个币上次被看到的时刻，和它的窗口同一个起点；整盘轮说上次唤醒 */
    @Test
    void 单币轮开场白说上次看这个币() {
        long seen = BOUNDARY - 600_000L;
        for (AgentLang lang : AgentLang.values()) {
            String single = flows.choose(new WakeFlows.Brief(trader(), WakeScope.of(trader(), "BTCUSDT"), lang, BOUNDARY,
                    List.of(alert()), List.of(), new WakeObservation.Pack("", Map.of("BTCUSDT", seen)), null, "",
                    Map.of(), "", ""), false).opening();
            String book = flows.choose(new WakeFlows.Brief(trader(), WakeScope.book(trader()), lang, BOUNDARY, List.of(alert()),
                    List.of(new WakeObservation.RecentWake(seen, AiTraderDecision.STATUS_OK, null, null, List.of(), "BTCUSDT")),
                    new WakeObservation.Pack("", Map.of()), null, "", Map.of(), "", ""), false).opening();
            String lastWake = prompts.get(lang, "trader.wake.alertWakeAt", Map.of(
                    "time", TIME_FMT.format(Instant.ofEpochMilli(seen)), "minutes", 10));
            assertThat(single).contains(prompts.get(lang, "trader.wake.alertLastSeen", Map.of("symbol", "BTCUSDT",
                    "lastWake", lastWake, "minutes", 60)));
            assertThat(book).contains(prompts.get(lang, "trader.wake.alertLastWake", Map.of("lastWake", lastWake, "minutes", 60)));
            // 整盘轮本局还没醒过：整句换成 alertNoWake
            String firstBook = flows.choose(new WakeFlows.Brief(trader(), WakeScope.book(trader()), lang, BOUNDARY,
                    List.of(alert()), List.of(), new WakeObservation.Pack("", Map.of()), null, "", Map.of(), "", ""),
                    false).opening();
            assertThat(firstBook).contains(prompts.get(lang, "trader.wake.alertNoWake", Map.of("minutes", 60)));
            if (lang == AgentLang.EN) {
                PromptI18nAssertions.assertNoCjk("英文单币轮上次看这个币", single);
            }
        }
    }

    /**
     * 单币轮各种触发各问各的：标了证伪线的盯盘命中问复核看法那一版，止损和强平先复核论点；
     * 开了联网的交易决策段多问一句要不要查外部信息，第一段不问
     */
    @Test
    void 单币轮各种触发各有各的问题() {
        AiTraderWatch watch = new AiTraderWatch();
        watch.setSymbol("BTCUSDT");
        watch.setForSymbol("BTCUSDT");
        watch.setKind("TOUCH_ABOVE");
        watch.setLevel(new BigDecimal("101000"));
        watch.setNote("突破追多");
        AiTraderWatch falsifier = new AiTraderWatch();
        falsifier.setSymbol("BTCUSDT");
        falsifier.setForSymbol("BTCUSDT");
        falsifier.setKind("TOUCH_BELOW");
        falsifier.setLevel(new BigDecimal("95000"));
        falsifier.setNote("跌破就是看错");
        falsifier.setFalsifies(true);
        Map<WakeTrigger, String> asked = Map.of(
                new WatchTrigger(watch, new BigDecimal("101010"), BOUNDARY), "你当时备注要做的事，现在做不做？命中之后价格是留在这一侧，还是回去了？",
                new WatchTrigger(falsifier, new BigDecimal("94990"), BOUNDARY), "（BTCUSDT 看法的证伪线）。你布它时的备注",
                alert(), "它的仓位和挂单怎么处理",
                event(TradeEvent.LIMIT_FILLED), "现在的局势和你挂单时的计划一致吗；一致的话是照计划拿着还是调整，不一致的话",
                event(TradeEvent.STOP_LOSS), "这个币的仓位已经没了。先复核：这笔开仓时的论点是什么",
                event(TradeEvent.LIQUIDATION), "这个币的仓位已经没了。先复核：这笔开仓时的论点是什么");
        String searchLine = "有没有会改变它们的外部信息还没查";
        asked.forEach((trigger, question) -> {
            WakeFlows.Flow flow = flows.choose(brief(trader(), "BTCUSDT", List.of(trigger), "", null, "", AgentLang.ZH), true);
            assertThat(flow.opening()).contains(question).contains("被叫醒本身不是动作的理由，也不是不动的理由")
                    .doesNotContain(searchLine);
            assertThat(decision(flow)).contains(searchLine);
        });
        WakeFlows.Flow offline = flows.choose(brief(trader(), "BTCUSDT",
                List.of(new WatchTrigger(falsifier, new BigDecimal("94990"), BOUNDARY)), "", null, "", AgentLang.ZH), false);
        assertThat(offline.opening()).contains("先复核看法").doesNotContain("你当时备注要做的事，现在做不做");
        assertThat(decision(offline)).doesNotContain(searchLine);
        // 止损那一轮：问题里重进不排第一个，同方向重进和反手都列出来
        String stopped = flows.choose(brief(trader(), "BTCUSDT", List.of(event(TradeEvent.STOP_LOSS)), "", null, "",
                AgentLang.ZH), false).opening();
        assertThat(stopped.indexOf("观望")).isLessThan(stopped.indexOf("重进"));
        assertThat(stopped).contains("观望、撤掉剩下的挂单、同方向重进，还是反手");
    }
}
