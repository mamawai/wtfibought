package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.PromptI18nAssertions;
import com.mawai.wiibagent.trader.trade.EntryContext;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 近期走势块的数：窗口截到唤醒时刻之前最后一根已收盘的 5m，三段走势、急拉急砸、位置、够得着都按本地 5m 算，1h ATR 取开仓同一个算法；
 * 那一段缺一根、缺 ATR、分母是 0 的格写占位，取数失败整块不出现
 */
class RecentPriceActionTest {

    /** 一个整点（新加坡时间 07-28 01:00）；唤醒在它后面 2 分钟，最后一根已收盘的 5m 是它前一根 */
    private static final long BOUNDARY = 1785171600000L;
    private static final long M5 = 300_000L;
    /** 72 小时那段的第一根 */
    private static final long FROM = BOUNDARY - 72 * 3_600_000L;
    /** 一次取 7 天（够得着那一行要）；测试数据只给最近 72 小时 */
    private static final long LOAD_FROM = BOUNDARY - 7 * 24 * 3_600_000L;
    private static final long NOW = BOUNDARY + 150_000L;

    private final KlineHistoryStore store = mock(KlineHistoryStore.class);
    private final EntryContext entryContext = mock(EntryContext.class);
    private final PromptCatalog prompts = new PromptCatalog();
    private final VolatilitySentinel sentinel = mock(VolatilitySentinel.class);
    private final RecentPriceAction action = new RecentPriceAction(store, entryContext, prompts, sentinel);

    {
        // BTC 波动警报现在的基准线 0.6%；别的币没有
        when(sentinel.baseThreshold("BTCUSDT")).thenReturn(new BigDecimal("0.6"));
    }

    /**
     * 72 小时 864 根 5m，第 i 根在 FROM + i×5m 开盘，没列出来的都是平的（开高低收都是上一根的收盘）：
     * 第 96 根涨到 101.5、第 108 根跌到 99、下一根回到 100（72h 里一来一回）；第 600 根跌到 99.5、第 603 根回到 100（24h 里一来一回）；
     * 最后 6 小时：第 792 根 100→102，第 793 根 102→101（碰到上一根实体中点 101），第 800 根 101→102，第 840 根 102→103，
     * 最后一根 102.5 开、最高 103.5、收 103.2
     */
    private static List<KlineBar> bars() {
        Map<Integer, double[]> moves = Map.of(
                96, new double[]{100, 101.5, 100, 101.5},
                108, new double[]{101.5, 101.5, 99, 99},
                109, new double[]{99, 100, 99, 100},
                600, new double[]{100, 100, 99.5, 99.5},
                603, new double[]{99.5, 100, 99.5, 100},
                792, new double[]{100, 102, 100, 102},
                793, new double[]{102, 102, 101, 101},
                800, new double[]{101, 102, 101, 102},
                840, new double[]{102, 103, 102, 103},
                863, new double[]{102.5, 103.5, 102.5, 103.2});
        List<KlineBar> out = new ArrayList<>();
        double close = 100;
        for (int i = 0; i < 864; i++) {
            double[] ohlc = moves.getOrDefault(i, new double[]{close, close, close, close});
            out.add(bar(i, ohlc));
            close = ohlc[3];
        }
        return out;
    }

    /** 72 小时 864 根 5m，开高低收一直是 price */
    private static List<KlineBar> flat(double price) {
        List<KlineBar> out = new ArrayList<>();
        for (int i = 0; i < 864; i++) {
            out.add(bar(i, new double[]{price, price, price, price}));
        }
        return out;
    }

    private static KlineBar bar(int i, double[] ohlc) {
        long at = FROM + i * M5;
        return new KlineBar(at, at + M5 - 1, BigDecimal.valueOf(ohlc[0]), BigDecimal.valueOf(ohlc[1]),
                BigDecimal.valueOf(ohlc[2]), BigDecimal.valueOf(ohlc[3]), BigDecimal.TEN);
    }

    /**
     * 6h：净 3.2、高低 100~103.5，5m 实体合计 2+1+1+1+0.7=5.7，效率 0.56；24h 多一来一回（99.5），15m 实体合计 4.2，效率 0.76；
     * 72h 低到 99，1h 实体合计 6.2，效率 0.52。近 24h 实体达到 0.6% 的有第 792、793、800、840、863 根；
     * 最后一根之后还没过 30 分钟，前 4 根里只有第 792 根之后回到了实体中点。
     * 最后一根收在 103.2；1h 前收 103、3h 前收 102，ATR 1.6。
     * 够得着：0.5～3 倍 ATR 折成 0.78% / 1.55% / 2.33% / 3.10% / 4.65%。4h 有 816 个起点：往上到 0.78% 的是第 48～95、108、744～815 根起的
     * 121 个，到 1.55% 的是第 744～791、793～799 根起的 55 个；往下到 0.78% 的是第 60～107、792 根起的 49 个，到 1.55%、2.33% 的
     * 是收在 101.5 的第 96～107 根起的 12 个。24h 有 576 个起点：往上 169 / 72 / 24 / 1 个，往下 108 / 12 / 12 个
     */
    @Test
    void 四行按已收盘的5m算() {
        when(store.load("BTCUSDT", "5m", LOAD_FROM, BOUNDARY)).thenReturn(bars());
        when(entryContext.atr14("BTCUSDT", "1h", NOW)).thenReturn(new BigDecimal("1.6"));

        assertThat(action.single("BTCUSDT", BOUNDARY + 120_000L, NOW, AgentLang.ZH)).isEqualTo("\n"
                + prompts.get(AgentLang.ZH, "trader.wake.moves.header") + "\n"
                + "- BTCUSDT 走势：6h 净涨跌 +3.20%、高低幅 3.50%、路径效率 0.56 ｜ 24h 净涨跌 +3.20%、高低幅 4.02%、路径效率 0.76"
                + " ｜ 72h 净涨跌 +3.20%、高低幅 4.55%、路径效率 0.52\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 5 根；其中已过 30 分钟的 4 根里，随后 30 分钟内回吐一半以上的 1 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 103.2（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 91% / 93% / 93%；"
                + "1h ATR14 1.6（这个收盘价的 1.55%）；最近 1h / 3h 涨跌 +0.1 / +0.8 倍 ATR（+0.19% / +1.18%）\n"
                + "  够得着：近 7 天从任一根 5m 收盘起，价格走出 0.5 / 1 / 1.5 / 2 / 3 倍 1h ATR（0.78% / 1.55% / 2.33% / 3.10% / 4.65%）的比例，"
                + "4h 内向上 14.8% / 6.7% / 0.0% / 0.0% / 0.0%、向下 6.0% / 1.5% / 1.5% / 0.0% / 0.0%；"
                + "24h 内向上 29.3% / 12.5% / 4.2% / 0.2% / 0.0%、向下 18.8% / 2.1% / 2.1% / 0.0% / 0.0%\n");
        String en = action.single("BTCUSDT", BOUNDARY + 120_000L, NOW, AgentLang.EN);
        PromptI18nAssertions.assertNoCjk("英文近期走势", en);
        assertThat(en).contains("- BTCUSDT moves: 6h net +3.20%, range 3.50%, path efficiency 0.56 | ")
                .contains("  spikes: over the last 24h, 5 single 5m candles with a body of at least 0.6%; "
                        + "of the 4 of them with 30 minutes already past, 1 gave back more than half within the next 30 minutes\n")
                .contains("  position: the last closed 5m candle's close 103.2 (closed 07-28 01:00 Singapore time) sits at 91% / 93% / 93%")
                .contains("last 1h / 3h change +0.1 / +0.8 ATR (+0.19% / +1.18%)\n")
                .contains("  reach: over the last 7 days, starting from any 5m close, the share of starts where price went "
                        + "0.5 / 1 / 1.5 / 2 / 3 times the 1h ATR (0.78% / 1.55% / 2.33% / 3.10% / 4.65%): "
                        + "within 4h up 14.8% / 6.7% / 0.0% / 0.0% / 0.0%, down 6.0% / 1.5% / 1.5% / 0.0% / 0.0%;");
    }

    /**
     * 本地缺了第 700 根：24h、72h 两段头尾都在也算不出，那几格和急拉急砸写占位，6h、12h 照算，1h、3h 前那两根在就照给涨跌；
     * 没取到 ATR 的格写占位；没有波动警报基准阈值的币不出急拉急砸那一行；整盘轮里不可交易的大盘参考带标注
     */
    @Test
    void 缺K线缺ATR的格写占位() {
        List<KlineBar> gap = new ArrayList<>(bars());
        gap.remove(700);
        when(store.load(eq("BTCUSDT"), anyString(), anyLong(), anyLong())).thenReturn(gap);

        assertThat(action.board(List.of("AAVEUSDT"), BOUNDARY, NOW, AgentLang.ZH)).isEqualTo("\n"
                + prompts.get(AgentLang.ZH, "trader.wake.moves.header") + "\n"
                + "- BTCUSDT（大盘参考，不可交易） 走势：6h 净涨跌 +3.20%、高低幅 3.50%、路径效率 0.56"
                + " ｜ 24h 净涨跌 —、高低幅 —、路径效率 — ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 — 根；其中已过 30 分钟的 — 根里，随后 30 分钟内回吐一半以上的 — 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 103.2（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 91% / — / —；"
                + "1h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 — / — 倍 ATR（+0.19% / +1.18%）\n"
                + NO_REACH
                + "- AAVEUSDT 走势：6h 净涨跌 —、高低幅 —、路径效率 — ｜ 24h 净涨跌 —、高低幅 —、路径效率 —"
                + " ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  位置：最后一根已收盘 5m 的收盘价 —（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 — / — 倍 ATR（— / —）\n"
                + NO_REACH);
    }

    /** 没有 ATR 或收盘价的够得着那一行 */
    private static final String NO_REACH = "  够得着：近 7 天从任一根 5m 收盘起，价格走出 0.5 / 1 / 1.5 / 2 / 3 倍 1h ATR（—）的比例，"
            + "4h 内向上 —、向下 —；24h 内向上 —、向下 —\n";

    /**
     * 分母是 0 只让那一格写占位：BTC 一直平在 100，路径效率和区间百分位算不出，别的格照给；
     * AAVE 一直是 0，涨跌、高低幅、占收盘价的百分比也都算不出；都不抛异常
     */
    @Test
    void 分母为零的格写占位() {
        when(store.load(eq("BTCUSDT"), anyString(), anyLong(), anyLong())).thenReturn(flat(100));
        when(store.load(eq("AAVEUSDT"), anyString(), anyLong(), anyLong())).thenReturn(flat(0));
        when(entryContext.atr14("BTCUSDT", "1h", NOW)).thenReturn(new BigDecimal("1.6"));
        when(entryContext.atr14("AAVEUSDT", "1h", NOW)).thenReturn(new BigDecimal("0.5"));

        assertThat(action.board(List.of("AAVEUSDT"), BOUNDARY, NOW, AgentLang.ZH)).isEqualTo("\n"
                + prompts.get(AgentLang.ZH, "trader.wake.moves.header") + "\n"
                + "- BTCUSDT（大盘参考，不可交易） 走势：6h 净涨跌 +0.00%、高低幅 0.00%、路径效率 — ｜ 24h 净涨跌 +0.00%、高低幅 0.00%、路径效率 —"
                + " ｜ 72h 净涨跌 +0.00%、高低幅 0.00%、路径效率 —\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 0 根；其中已过 30 分钟的 0 根里，随后 30 分钟内回吐一半以上的 0 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 100（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 1.6（这个收盘价的 1.60%）；最近 1h / 3h 涨跌 +0.0 / +0.0 倍 ATR（+0.00% / +0.00%）\n"
                + "  够得着：近 7 天从任一根 5m 收盘起，价格走出 0.5 / 1 / 1.5 / 2 / 3 倍 1h ATR（0.80% / 1.60% / 2.40% / 3.20% / 4.80%）的比例，"
                + "4h 内向上 0.0% / 0.0% / 0.0% / 0.0% / 0.0%、向下 0.0% / 0.0% / 0.0% / 0.0% / 0.0%；"
                + "24h 内向上 0.0% / 0.0% / 0.0% / 0.0% / 0.0%、向下 0.0% / 0.0% / 0.0% / 0.0% / 0.0%\n"
                + "- AAVEUSDT 走势：6h 净涨跌 —、高低幅 —、路径效率 — ｜ 24h 净涨跌 —、高低幅 —、路径效率 —"
                + " ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  位置：最后一根已收盘 5m 的收盘价 0（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 0.5（这个收盘价的 —）；最近 1h / 3h 涨跌 +0.0 / +0.0 倍 ATR（— / —）\n"
                + NO_REACH);
    }

    /** 本地 K 线取不到：整块不出现，不挡唤醒 */
    @Test
    void 取数失败整块不出现() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenThrow(new IllegalStateException("db down"));

        assertThat(action.board(List.of("ETHUSDT"), BOUNDARY, NOW, AgentLang.ZH)).isEmpty();
    }
}
