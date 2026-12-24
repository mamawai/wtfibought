package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.mawai.wiibagent.i18n.InLang;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderViewMapper;
import com.mawai.wiibagent.toolkit.DbTime;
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
import static org.mockito.Mockito.never;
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
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), AiTraderDecision.class);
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
     * 每个币段的看法行各记一行：中文、英文的标记都认；段里没写看法行的照看法块记，看法块里也没有的不记；认不出的项按没写；24h 不会被认成 4h；
     * 行情类型只认「行情」后面那个词，方向那两项里写「说不准」也算不确定。
     * 4h 方向和进交易决策段时一样（或结论里没写）的，带那一刻和当时的价，改了的不带。
     * 原因：三项都没再改的用看法块里写的，结论里补的「没改」不算，看法块里没写的才用结论里的；改了哪一项的用结论段里新写的那句；
     * 动作下面另起的那句不认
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
                原因：没改
                判断：反弹没过前高
                动作：HOLD
                等待：无
                [ETHUSDT]
                判断：没写看法
                动作：HOLD
                [LTCUSDT]
                判断：漏了看法行
                动作：开空
                [SOLUSDT]
                View: 4h bullish, 24h bearish, market trending
                Reason: retest held
                Judgement: breakout held
                [XRPUSDT]
                看法：24h 看涨，行情 随便
                原因：等非农
                判断：等
                [DOGEUSDT]
                看法：4h 看跌，24h 说不准，行情 震荡
                原因：24h 的支撑没了
                判断：等
                [BNBUSDT]
                View: 4h bearish (still trending down), 24h uncertain, market ranging
                Judgement: wait
                Action: closed half
                Reason: resistance held
                """);

        long decided = T - 120_000L;
        views.record(trader(), d, T, new TraderViews.Decided(Map.of(
                "BTCUSDT", new DecisionText.View("DOWN", "UNSURE", "RANGING", null, null, "只有价格变了"),
                "LTCUSDT", new DecisionText.View("DOWN", "UP", "TRENDING", null, null, "跌破前低"),
                "SOLUSDT", new DecisionText.View("DOWN", "DOWN", "TRENDING", null, null, "没改"),
                "XRPUSDT", new DecisionText.View("UP", "UP", "UNSURE", null, null, null),
                "DOGEUSDT", new DecisionText.View("DOWN", "DOWN", "RANGING", null, null, "没改")),
                decided, Map.of("BTCUSDT", new BigDecimal("45200.3"))));

        ArgumentCaptor<AiTraderView> rows = ArgumentCaptor.forClass(AiTraderView.class);
        verify(mapper, times(6)).insert(rows.capture());
        assertThat(rows.getAllValues()).extracting(AiTraderView::getDecidedAt, AiTraderView::getDecidedPrice, AiTraderView::getReason)
                .containsExactly(
                        tuple(decided, new BigDecimal("45200.3"), "只有价格变了"),
                        tuple(decided, null, "跌破前低"),
                        tuple(null, null, "retest held"),
                        tuple(decided, null, "等非农"),
                        tuple(decided, null, "24h 的支撑没了"),
                        tuple(null, null, null));
        assertThat(rows.getAllValues()).extracting(AiTraderView::getSymbol, AiTraderView::getDir4h, AiTraderView::getDir24h,
                AiTraderView::getRegime).containsExactly(
                tuple("BTCUSDT", "DOWN", "UNSURE", "RANGING"),
                tuple("LTCUSDT", "DOWN", "UP", "TRENDING"),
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

    /** 跑到一半失败的轮没有正文：看法块里写的照记，带进交易决策段那一刻；还没走到那一段就断的，什么都不记 */
    @Test
    void failedRoundRecordsWhatTheViewsBlockSaid() {
        AiTraderDecision d = new AiTraderDecision();
        d.setId(56L);

        views.record(trader(), d, T, null);
        verify(mapper, never()).insert(any(AiTraderView.class));

        views.record(trader(), d, T, new TraderViews.Decided(Map.of("BTCUSDT",
                new DecisionText.View("DOWN", "UNSURE", "RANGING", null, null, "买墙撤了")), T - 60_000L,
                Map.of("BTCUSDT", new BigDecimal("45200.3"))));
        ArgumentCaptor<AiTraderView> row = ArgumentCaptor.forClass(AiTraderView.class);
        verify(mapper).insert(row.capture());
        assertThat(row.getValue()).extracting(AiTraderView::getDecisionId, AiTraderView::getSymbol, AiTraderView::getDir4h,
                AiTraderView::getDecidedAt, AiTraderView::getDecidedPrice, AiTraderView::getReason).containsExactly(
                56L, "BTCUSDT", "DOWN", T - 60_000L, new BigDecimal("45200.3"), "买墙撤了");
    }

    /**
     * 第一段末尾的看法块：写了两块取最后一块，段里认不出看法行的币不在里面；英文轮认英文标记；
     * 没写这一轮语言的看法块是空表。震荡后面的区间几种写法都认，上下沿写反的按没写；看法行下面那句原因原样取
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
                原因：4h 不确定→看跌，买墙撤了一半
                [ETHUSDT]
                看法：4h 不确定，24h 看涨，行情 震荡 2,950.5–3,010
                [XRPUSDT]
                看法：4h 不确定，24h 不确定，行情 震荡（区间 2.31 ~ 2.18）
                原因：没改
                [SOLUSDT]
                还没想好
                """)).containsOnly(
                Map.entry("BTCUSDT", new DecisionText.View("DOWN", "UNSURE", "TRENDING", null, null, "4h 不确定→看跌，买墙撤了一半")),
                Map.entry("ETHUSDT", new DecisionText.View("UNSURE", "UP", "RANGING", new BigDecimal("2950.5"), new BigDecimal("3010"), null)),
                Map.entry("XRPUSDT", new DecisionText.View("UNSURE", "UNSURE", "RANGING", null, null, "没改")));
        String en = "[ROUND VIEWS]\n[BTCUSDT]\nView: 4h bullish, 24h bullish, market ranging <$44,610>-<$45,890>\nReason: no change";
        assertThat(en(() -> text.roundViews(en))).containsOnly(Map.entry("BTCUSDT", new DecisionText.View("UP", "UP", "RANGING",
                new BigDecimal("44610"), new BigDecimal("45890"), "no change")));
        assertThat(text.roundViews(en)).isEmpty();
    }

    /**
     * 唤醒回注：BTC 80 小时前看跌，30 小时前起看涨，之后四个例行轮里三轮重写了（30、20、2 小时前），10 小时前那一轮没重写，
     * 现在的看涨从 30 小时前起算过了 4 个例行轮；这段价格 100 → 104。
     * 证伪线只列看涨开始的那一轮和之后布下的：看跌时布下、看涨之后才命中的那条不列。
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
        // 看涨是 2 号那一轮开始的，它在 30 小时零 5 分钟前醒来
        long began = wake - 30 * HOUR - 300_000L;
        when(decisionMapper.selectById(2L)).thenReturn(routine(2L, wake - 30 * HOUR));
        when(watchStore.firedFalsifiers(7L, 2)).thenReturn(List.of(
                falsifier(wake - 60 * HOUR, wake - 12 * HOUR), falsifier(began, wake - 6 * HOUR)));

        Map<String, String> facts = views.facts(trader(), List.of("BTCUSDT", "ETHUSDT", "SOLUSDT"), wake);

        assertThat(facts).containsOnlyKeys("BTCUSDT");
        assertThat(facts.get("BTCUSDT")).isEqualTo("  看法对账（代码按已收盘的 5m 算）：\n"
                + "  - 现在的 4h 看法「看涨」从 " + SGT.shortFormat(wake - 30 * HOUR) + " 起没变过，这期间过了 4 个例行轮；"
                + "这段时间价格 +4.00%（第一次写下那根 5m 的收盘到最近一根已收盘 5m 的收盘）\n"
                + "  - 这个 4h 看法开始之后布下、已经命中的证伪线：" + SGT.shortFormat(wake - 6 * HOUR)
                + " BTCUSDT 标记价 98.9 触及 99 以下（" + SGT.shortFormat(began) + " 那一轮布的）\n");
    }

    /** 一条命中了的证伪线：setAt 是布下它的那一轮醒来的时刻 */
    private static AiTraderWatch falsifier(long setAt, long firedAt) {
        AiTraderWatch w = new AiTraderWatch();
        w.setTraderId(7L);
        w.setRoundNo(2);
        w.setSymbol("BTCUSDT");
        w.setForSymbol("BTCUSDT");
        w.setKind(AiTraderWatch.TOUCH_BELOW);
        w.setLevel(new BigDecimal("99"));
        w.setStatus(AiTraderWatch.STATUS_FIRED);
        w.setCreatedWakeTime(setAt);
        w.setFiredAt(firedAt);
        w.setFiredPrice(new BigDecimal("98.9"));
        w.setFalsifies(true);
        return w;
    }

    /**
     * 布线之前最近定下的 4h 看法：按进交易决策段那一刻算先后。布线前 1 分钟定下、布线后才落库的那条看跌算数，
     * 布线之后才定下的那条看涨不算
     */
    @Test
    void viewBeforeAWatchWasSetGoesByWhenItWasSettled() {
        long setAt = T + 10 * HOUR;
        AiTraderWatch w = falsifier(setAt - 180_000L, setAt + HOUR);
        w.setCreatedAt(DbTime.localOf(setAt));
        AiTraderView earlier = view("BTCUSDT", setAt - 5 * HOUR, "UP", null, null);
        AiTraderView settledBefore = view("BTCUSDT", setAt + 120_000L, "DOWN", null, null);
        settledBefore.setDecidedAt(setAt - 60_000L);
        AiTraderView settledAfter = view("BTCUSDT", setAt + 600_000L, "UP", null, null);
        settledAfter.setDecidedAt(setAt + 300_000L);
        when(mapper.selectList(any())).thenReturn(List.of(earlier, settledBefore, settledAfter));

        assertThat(views.beforeSet(w)).isSameAs(settledBefore);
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
