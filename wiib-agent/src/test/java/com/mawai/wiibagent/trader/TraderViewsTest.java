package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderView;
import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.trader.ViewWords.VIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 看法：结论段里的看法行怎么记，对账怎么算（口径同尺子），唤醒回注、委托人页、整理记忆三处怎么读
 */
@InLang(AgentLang.ZH)
class TraderViewsTest {

    /** 一个整点 */
    private static final long T = 1785171600000L;
    private static final long HOUR = 3_600_000L;

    @BeforeAll
    static void initTableInfoCache() {
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderView.class);
    }

    private final AiTraderViewMapper mapper = mock(AiTraderViewMapper.class);
    private final AiTraderDecisionMapper decisionMapper = mock(AiTraderDecisionMapper.class);
    private final KlineHistoryStore store = mock(KlineHistoryStore.class);
    private final TraderWatchStore watchStore = mock(TraderWatchStore.class);
    private final TraderViews views = new TraderViews(mapper, decisionMapper, new DecisionText(), store, watchStore);

    private static AiTrader trader() {
        AiTrader t = new AiTrader();
        t.setId(7L);
        t.setRoundNo(2);
        return t;
    }

    private static AiTraderView view(String symbol, long at, String dir4h, String dir24h, String regime) {
        AiTraderView v = new AiTraderView();
        v.setSymbol(symbol);
        v.setWrittenAt(at);
        v.setDir4h(dir4h);
        v.setDir24h(dir24h);
        v.setRegime(regime);
        return v;
    }

    /** 某一轮写下的看法 */
    private static AiTraderView view(long decisionId, String symbol, long at, String dir4h, String dir24h) {
        AiTraderView v = view(symbol, at, dir4h, dir24h, null);
        v.setDecisionId(decisionId);
        return v;
    }

    /** 一个例行轮：开跑 5 分钟后在 end 结束 */
    private static AiTraderDecision routine(long id, long end) {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(id);
        d.setWakeTime(end - 300_000L);
        d.setLatencyMs(300_000);
        return d;
    }

    private static KlineBar bar(long at, String close) {
        BigDecimal c = new BigDecimal(close);
        return new KlineBar(at, at + 299_999L, c, c, c, c, BigDecimal.ONE);
    }

    /**
     * 每个币段的看法行各记一行：中文、英文的标记都认；没写看法行的段不记；认不出的项按没写；24h 不会被认成 4h；
     * 行情类型只认「行情」后面那个词，方向那两项里写「说不准」也算不确定。
     * 4h 方向和进交易决策段时一样（或结论里没写）的，带那一刻和当时的价；改了主意的、那时没写这个币的不带
     */
    @Test
    void recordsTheViewLineOfEachSegment() {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(55L);
        d.setReasoning("""
                先看一圈
                [本轮结论]
                总评：观望
                [BTCUSDT]
                看法：4h 看跌，24h 不确定，行情 震荡
                判断：反弹没过前高
                动作：HOLD
                等待：无
                [ETHUSDT]
                判断：没写看法
                动作：HOLD
                [SOLUSDT]
                View: 4h bullish, 24h bearish, market trending
                Judgement: breakout held
                [XRPUSDT]
                看法：24h 看涨，行情 随便
                判断：等
                [DOGEUSDT]
                看法：4h 看跌，24h 说不准，行情 震荡
                判断：等
                [BNBUSDT]
                View: 4h bearish (still trending down), 24h uncertain, market ranging
                Judgement: wait
                """);

        long decided = T - 120_000L;
        views.record(trader(), d, T, new TraderViews.Decided(Map.of(
                "BTCUSDT", new DecisionText.View("DOWN", "DOWN", "RANGING"),
                "SOLUSDT", new DecisionText.View("DOWN", "DOWN", "TRENDING"),
                "XRPUSDT", new DecisionText.View("UP", "UP", "UNSURE")), decided, Map.of("BTCUSDT", new BigDecimal("45200.3"))));

        ArgumentCaptor<AiTraderView> rows = ArgumentCaptor.forClass(AiTraderView.class);
        verify(mapper, times(5)).insert(rows.capture());
        assertThat(rows.getAllValues()).extracting(AiTraderView::getDecidedAt, AiTraderView::getDecidedPrice).containsExactly(
                tuple(decided, new BigDecimal("45200.3")),
                tuple(null, null),
                tuple(decided, null),
                tuple(null, null),
                tuple(null, null));
        assertThat(rows.getAllValues()).extracting(AiTraderView::getSymbol, AiTraderView::getDir4h, AiTraderView::getDir24h,
                AiTraderView::getRegime).containsExactly(
                tuple("BTCUSDT", "DOWN", "UNSURE", "RANGING"),
                tuple("SOLUSDT", "UP", "DOWN", "TRENDING"),
                tuple("XRPUSDT", null, "UP", null),
                tuple("DOGEUSDT", "DOWN", "UNSURE", "RANGING"),
                tuple("BNBUSDT", "DOWN", "UNSURE", "RANGING"));
        AiTraderView first = rows.getAllValues().getFirst();
        assertThat(first.getTraderId()).isEqualTo(7L);
        assertThat(first.getRoundNo()).isEqualTo(2);
        assertThat(first.getDecisionId()).isEqualTo(55L);
        assertThat(first.getWrittenAt()).isEqualTo(T);
    }

    /**
     * 第一段末尾的看法块：写了两块取最后一块，段里认不出看法行的币不在里面；英文轮认英文标记；
     * 没写这一轮语言的看法块是空表
     */
    @Test
    void roundViewsReadTheLastViewsBlock() {
        DecisionText text = new DecisionText();

        assertThat(text.roundViews("""
                先写一块草稿：
                [本轮看法]
                [BTCUSDT]
                看法：4h 看涨，24h 看涨，行情 单边
                改主意了，以下面为准。
                [本轮看法]
                [BTCUSDT]
                看法：4h 看跌，24h 不确定，行情 单边
                [ETHUSDT]
                看法：4h 不确定，24h 看涨，行情 震荡
                [SOLUSDT]
                还没想好
                """)).containsOnly(
                Map.entry("BTCUSDT", new DecisionText.View("DOWN", "UNSURE", "TRENDING")),
                Map.entry("ETHUSDT", new DecisionText.View("UNSURE", "UP", "RANGING")));
        String en = "[ROUND VIEWS]\n[BTCUSDT]\nView: 4h bullish, 24h bullish, market trending";
        assertThat(en(() -> text.roundViews(en)))
                .containsOnly(Map.entry("BTCUSDT", new DecisionText.View("UP", "UP", "TRENDING")));
        assertThat(text.roundViews(en)).isEmpty();
    }

    /**
     * 唤醒回注：BTC 80 小时前看跌，30 小时前起看涨，之后四个例行轮里三轮重写了（30、20、2 小时前），10 小时前那一轮没重写，
     * 现在的看涨从 30 小时前起算过了 4 个例行轮；这段价格 100 → 104；命中过的证伪线只数这段时间的。
     * ETH 本局没写过看法，没有它；SOL 只写过行情类型、没写过 4h 方向，也没有它
     */
    @Test
    void factsTellSinceWhenTheViewHeldAndWhatFalsifiedIt() {
        long wake = T + 100 * HOUR;
        when(mapper.selectList(any())).thenReturn(List.of(
                view(1L, "BTCUSDT", wake - 80 * HOUR, "DOWN", "DOWN"),
                view(2L, "BTCUSDT", wake - 30 * HOUR, "UP", "UNSURE"),
                view(3L, "BTCUSDT", wake - 20 * HOUR, "UP", "UP"),
                view(5L, "BTCUSDT", wake - 2 * HOUR, "UP", null)), List.of(),
                List.of(view("SOLUSDT", wake - 5 * HOUR, null, null, "RANGING")));
        when(decisionMapper.selectList(any())).thenReturn(List.of(routine(1L, wake - 80 * HOUR), routine(2L, wake - 30 * HOUR),
                routine(3L, wake - 20 * HOUR), routine(4L, wake - 10 * HOUR), routine(5L, wake - 2 * HOUR)));
        when(store.load("BTCUSDT", "5m", wake - 30 * HOUR, wake)).thenReturn(List.of(
                bar(wake - 30 * HOUR, "100"), bar(wake - 300_000L, "104")));
        when(watchStore.firedFalsifiers(7L, 2)).thenReturn(List.of(falsifier(wake - 50 * HOUR), falsifier(wake - 12 * HOUR)));

        Map<String, String> facts = views.facts(trader(), List.of("BTCUSDT", "ETHUSDT", "SOLUSDT"), wake);

        assertThat(facts).containsOnlyKeys("BTCUSDT");
        assertThat(facts.get("BTCUSDT")).isEqualTo("  看法对账（代码按已收盘的 5m 算）：\n"
                + "  - 现在的 4h 看法「看涨」从 " + SGT.shortFormat(wake - 30 * HOUR) + " 起没变过，这期间过了 4 个例行轮；"
                + "这段时间价格 +4.00%（第一次写下那根 5m 的收盘到最近一根已收盘 5m 的收盘）\n"
                + "  - 这个 4h 看法开始以来命中过的证伪线：" + SGT.shortFormat(wake - 12 * HOUR)
                + " BTCUSDT 标记价 98.9 触及 99 以下\n");
    }

    /** 一条命中了的证伪线 */
    private static AiTraderWatch falsifier(long firedAt) {
        AiTraderWatch w = new AiTraderWatch();
        w.setSymbol("BTCUSDT");
        w.setForSymbol("BTCUSDT");
        w.setKind(AiTraderWatch.TOUCH_BELOW);
        w.setLevel(new BigDecimal("99"));
        w.setStatus(AiTraderWatch.STATUS_FIRED);
        w.setFiredAt(firedAt);
        w.setFiredPrice(new BigDecimal("98.9"));
        w.setFalsifies(true);
        return w;
    }

    /**
     * 能力和尺子同一套：到期的看涨看跌 3 条（看涨后来涨、看涨后来跌、看跌后来跌），对 2 条；
     * 这 3 个时刻后来涨 1 次、跌 2 次，看涨占 2 条，随便选的期望 (1×2 + 2×1) ÷ 9 = 44.4%；不确定、没到期的不进分母
     */
    @Test
    void horizonSubtractsTheRandomExpectationOfTheSameMix() {
        List<TraderViews.Checked> checked = List.of(
                checked("UP", 1, null), checked("UP", -1, null), checked("DOWN", -1, null),
                checked("UNSURE", 1, null), checked("UP", null, null));

        assertThat(TraderViews.horizon(4, checked)).isEqualTo(new TraderViews.Horizon(4, 3, 1, 1, 3, 2,
                new BigDecimal("66.7"), new BigDecimal("44.4"), new BigDecimal("22.2"), new BigDecimal("28.9")));
        assertThat(TraderViews.horizon(24, checked)).isEqualTo(new TraderViews.Horizon(24, 0, 0, 0, 0, 0, null, null, null, null));
    }

    /**
     * 行情类型：算得出路径效率的 6 条三等分，最来回的一份到 0.20、最单边的一份从 0.50 起；
     * 写单边的算得出 3 条，2 条落在最单边那份；写震荡的 2 条，1 条落在最来回那份；算不出的单边只进写了几次
     */
    @Test
    void regimeChecksAgainstThirdsOfTheBatch() {
        List<TraderViews.Checked> checked = List.of(
                regime("RANGING", "0.10"), regime("TRENDING", "0.20"), regime("RANGING", "0.30"), regime("UNSURE", "0.40"),
                regime("TRENDING", "0.50"), regime("TRENDING", "0.60"), regime("TRENDING", null));

        assertThat(TraderViews.regime(checked)).isEqualTo(new TraderViews.Regime(4, 2, 1, 3, 2, 2, 1,
                new BigDecimal("0.20"), new BigDecimal("0.50")));
    }

    private static TraderViews.Checked checked(String dir4h, Integer move4h, Integer move24h) {
        return new TraderViews.Checked(view("BTCUSDT", T, dir4h, null, null), move4h, move24h, null);
    }

    private static TraderViews.Checked regime(String regime, String efficiency) {
        return new TraderViews.Checked(view("BTCUSDT", T, null, null, regime), null, null,
                efficiency == null ? null : new BigDecimal(efficiency));
    }

    /**
     * 整理记忆：各币 4h 看法连着同一个方向的各段，每个例行轮算一个点，只给起止、几次和这段价格，不给对错。
     * 三个例行轮里 BTC 每轮都重写：先看跌两次（100 → 101），再看涨一次；ETH 是两轮之间一个单币轮写的不确定，
     * 后两个例行轮沿用它，算两个点，没有 K 线。委托人页那份找得到最长的一段是 BTC 看跌那一小时；窗口里没有看法就是空串
     */
    @Test
    void reviewBlockListsTheRunsAndSummaryFindsTheLongest() {
        List<AiTraderView> written = List.of(view(1L, "BTCUSDT", T, "DOWN", null), view(9L, "ETHUSDT", T + HOUR / 2, "UNSURE", null),
                view(2L, "BTCUSDT", T + HOUR, "DOWN", null), view(3L, "BTCUSDT", T + 2 * HOUR, "UP", null));
        when(mapper.selectList(any())).thenReturn(written);
        when(decisionMapper.selectList(any())).thenReturn(List.of(routine(1L, T), routine(2L, T + HOUR), routine(3L, T + 2 * HOUR)));
        when(store.load(eq("BTCUSDT"), anyString(), anyLong(), anyLong())).thenReturn(new ArrayList<>(List.of(
                bar(T, "100"), bar(T + HOUR, "101"), bar(T + 2 * HOUR, "99"),
                bar(T + 4 * HOUR, "98"), bar(T + 5 * HOUR, "102"), bar(T + 6 * HOUR, "97"))));

        String block = views.reviewBlock(trader(), T - HOUR, T + 3 * HOUR);

        assertThat(block).isEqualTo(VIEW.reviewHeader(5) + "\n"
                + VIEW.reviewRuns() + "\n"
                + "- BTCUSDT " + SGT.shortFormat(T) + " → " + SGT.shortFormat(T + HOUR) + " 看跌 2 次：这段价格 +1.00%\n"
                + "- BTCUSDT " + SGT.shortFormat(T + 2 * HOUR) + " → " + SGT.shortFormat(T + 2 * HOUR) + " 看涨 1 次：这段价格 +0.00%\n"
                + "- ETHUSDT " + SGT.shortFormat(T + HOUR) + " → " + SGT.shortFormat(T + 2 * HOUR) + " 不确定 2 次：这段价格 —\n");
        TraderViews.Summary summary = views.summary(trader(), 0, T + 3 * HOUR);
        assertThat(summary.views()).isEqualTo(5);
        assertThat(summary.longest()).isEqualTo(new TraderViews.Streak("BTCUSDT", "DOWN", T, T + HOUR, 2));

        when(mapper.selectList(any())).thenReturn(List.of());
        assertThat(views.reviewBlock(trader(), T - HOUR, T + 3 * HOUR)).isEmpty();
    }
}
