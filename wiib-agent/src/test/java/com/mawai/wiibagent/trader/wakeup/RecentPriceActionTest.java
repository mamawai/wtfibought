package com.mawai.wiibagent.trader.wakeup;

import com.mawai.wiibagent.i18n.InLang;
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

import static com.mawai.wiibagent.i18n.Langs.en;
import static com.mawai.wiibagent.trader.wakeup.MovesWords.MOVES;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 近期走势块的数：窗口截到唤醒时刻之前最后一根已收盘的 5m（那根还没入库就退一根），三段走势、急拉急砸、位置都按本地 5m 算，
 * 1h、4h 的 ATR 取开仓同一个算法；那一段中间缺一根、缺 ATR、分母是 0 的格写占位，取数失败整块不出现
 */
@InLang(AgentLang.ZH)
class RecentPriceActionTest {

    /** 一个整点（新加坡时间 07-28 01:00）；唤醒在它后面 2 分钟，最后一根已收盘的 5m 是它前一根 */
    private static final long BOUNDARY = 1785171600000L;
    private static final long M5 = 300_000L;
    /** 72 小时那段的第一根；一次取数从它前一根取起 */
    private static final long FROM = BOUNDARY - 72 * 3_600_000L;
    private static final long NOW = BOUNDARY + 150_000L;

    private final KlineHistoryStore store = mock(KlineHistoryStore.class);
    private final EntryContext entryContext = mock(EntryContext.class);
    private final VolatilitySentinel sentinel = mock(VolatilitySentinel.class);
    private final RecentPriceAction action = new RecentPriceAction(store, entryContext, sentinel);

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
     * 路径效率三段都按 1h 一根：6h 净 3.2、高低 100~103.5，1h 实体合计 2+1+0.2=3.2，效率 1.00；24h 多的一来一回（99.5）落在同一小时里，
     * 实体合计还是 3.2，效率 1.00；72h 低到 99，1h 实体合计 6.2，效率 0.52。近 24h 实体达到 0.6% 的有第 792、793、800、840、863 根；
     * 最后一根之后还没过 30 分钟，前 4 根里只有第 792 根之后回到了实体中点，另 3 根没回吐到一半。
     * 最后一根收在 103.2；1h 前收 103、3h 前收 102，1h ATR 1.6、4h ATR 3.2。
     */
    @Test
    void 三行按已收盘的5m算() {
        when(store.load("BTCUSDT", "5m", FROM - M5, BOUNDARY)).thenReturn(bars());
        when(entryContext.atr14("BTCUSDT", "1h", NOW)).thenReturn(new BigDecimal("1.6"));
        when(entryContext.atr14("BTCUSDT", "4h", NOW)).thenReturn(new BigDecimal("3.2"));

        assertThat(action.single("BTCUSDT", BOUNDARY + 120_000L, NOW)).isEqualTo("\n"
                + MOVES.header() + "\n"
                + "- BTCUSDT 走势：6h 净涨跌 +3.20%、高低幅 3.50%、路径效率 1.00 ｜ 24h 净涨跌 +3.20%、高低幅 4.02%、路径效率 1.00"
                + " ｜ 72h 净涨跌 +3.20%、高低幅 4.55%、路径效率 0.52\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 5 根；其中已过 30 分钟的 4 根里，随后 30 分钟内回吐一半以上的 1 根、没回吐到一半的 3 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 103.2（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的"
                + " 91%（100-103.5） / 93%（99.5-103.5） / 93%（99-103.5）；"
                + "1h ATR14 1.6（这个收盘价的 1.55%），4h ATR14 3.2（这个收盘价的 3.10%）；"
                + "最近 1h / 3h 涨跌 +0.1 / +0.8 倍 1h ATR（+0.19% / +1.18%）\n");
        String en = en(() -> action.single("BTCUSDT", BOUNDARY + 120_000L, NOW));
        PromptI18nAssertions.assertNoCjk("英文近期走势", en);
        assertThat(en).contains("- BTCUSDT moves: 6h net +3.20%, range 3.50%, path efficiency 1.00 | ")
                .contains("  spikes: over the last 24h, 5 single 5m candles with a body of at least 0.6%; "
                        + "of the 4 of them with 30 minutes already past, 1 gave back at least half within the next 30 minutes and 3 did not\n")
                .endsWith("  location: the last closed 5m candle's close 103.2 (closed 07-28 01:00 Singapore time) sits at"
                        + " 91% (100-103.5) / 93% (99.5-103.5) / 93% (99-103.5) of its 12h / 24h / 72h high-low range;"
                        + " 1h ATR14 1.6 (1.55% of that close), 4h ATR14 3.2 (3.10% of that close);"
                        + " last 1h / 3h change = +0.1 / +0.8 times the 1h ATR14 (+0.19% / +1.18%)\n");
    }

    /**
     * 刚收盘那根（第 863 根）还没入库、它前面的都在：窗口退到第 862 根为止，位置那一行写的是它的收盘时刻 00:55。
     * 6h 从第 791 根起：净 3、高低 100~103，1h 实体合计 2+1=3，效率 1.00；72h 从多取的那一根起，1h 实体合计 6，效率 0.50。
     * 近 24h 实体达到 0.6% 的剩第 792、793、800、840 根，都已过 30 分钟。收在 103；1h 前收 103、3h 前收 102
     */
    @Test
    void 最后一根没入库时窗口退一根() {
        List<KlineBar> late = new ArrayList<>(bars());
        late.removeLast();
        late.addFirst(bar(-1, new double[]{100, 100, 100, 100}));
        when(store.load("BTCUSDT", "5m", FROM - M5, BOUNDARY)).thenReturn(late);
        when(entryContext.atr14("BTCUSDT", "1h", NOW)).thenReturn(new BigDecimal("1.6"));
        when(entryContext.atr14("BTCUSDT", "4h", NOW)).thenReturn(new BigDecimal("3.2"));

        assertThat(action.single("BTCUSDT", BOUNDARY, NOW)).isEqualTo("\n"
                + MOVES.header() + "\n"
                + "- BTCUSDT 走势：6h 净涨跌 +3.00%、高低幅 3.00%、路径效率 1.00 ｜ 24h 净涨跌 +3.00%、高低幅 3.52%、路径效率 1.00"
                + " ｜ 72h 净涨跌 +3.00%、高低幅 4.04%、路径效率 0.50\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 4 根；其中已过 30 分钟的 4 根里，随后 30 分钟内回吐一半以上的 1 根、没回吐到一半的 3 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 103（新加坡时间 07-28 00:55 收盘）在近 12h / 24h / 72h 高低区间的"
                + " 100%（100-103） / 100%（99.5-103） / 100%（99-103）；"
                + "1h ATR14 1.6（这个收盘价的 1.55%），4h ATR14 3.2（这个收盘价的 3.11%）；"
                + "最近 1h / 3h 涨跌 +0.0 / +0.6 倍 1h ATR（+0.00% / +0.98%）\n");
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

        assertThat(action.board(List.of("AAVEUSDT"), BOUNDARY, NOW)).isEqualTo("\n"
                + MOVES.header() + "\n"
                + "- BTCUSDT（大盘参考，不可交易） 走势：6h 净涨跌 +3.20%、高低幅 3.50%、路径效率 1.00"
                + " ｜ 24h 净涨跌 —、高低幅 —、路径效率 — ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 — 根；其中已过 30 分钟的 — 根里，随后 30 分钟内回吐一半以上的 — 根、没回吐到一半的 — 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 103.2（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 91%（100-103.5） / — / —；"
                + "1h ATR14 —（这个收盘价的 —），4h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 — / — 倍 1h ATR（+0.19% / +1.18%）\n"
                + "- AAVEUSDT 走势：6h 净涨跌 —、高低幅 —、路径效率 — ｜ 24h 净涨跌 —、高低幅 —、路径效率 —"
                + " ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  位置：最后一根已收盘 5m 的收盘价 —（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 —（这个收盘价的 —），4h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 — / — 倍 1h ATR（— / —）\n");
    }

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

        assertThat(action.board(List.of("AAVEUSDT"), BOUNDARY, NOW)).isEqualTo("\n"
                + MOVES.header() + "\n"
                + "- BTCUSDT（大盘参考，不可交易） 走势：6h 净涨跌 +0.00%、高低幅 0.00%、路径效率 — ｜ 24h 净涨跌 +0.00%、高低幅 0.00%、路径效率 —"
                + " ｜ 72h 净涨跌 +0.00%、高低幅 0.00%、路径效率 —\n"
                + "  急拉急砸：近 24h 单根 5m 实体达到 0.6% 的 0 根；其中已过 30 分钟的 0 根里，随后 30 分钟内回吐一半以上的 0 根、没回吐到一半的 0 根\n"
                + "  位置：最后一根已收盘 5m 的收盘价 100（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 1.6（这个收盘价的 1.60%），4h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 +0.0 / +0.0 倍 1h ATR（+0.00% / +0.00%）\n"
                + "- AAVEUSDT 走势：6h 净涨跌 —、高低幅 —、路径效率 — ｜ 24h 净涨跌 —、高低幅 —、路径效率 —"
                + " ｜ 72h 净涨跌 —、高低幅 —、路径效率 —\n"
                + "  位置：最后一根已收盘 5m 的收盘价 0（新加坡时间 07-28 01:00 收盘）在近 12h / 24h / 72h 高低区间的 — / — / —；"
                + "1h ATR14 0.5（这个收盘价的 —），4h ATR14 —（这个收盘价的 —）；最近 1h / 3h 涨跌 +0.0 / +0.0 倍 1h ATR（— / —）\n");
    }

    /** 本地 K 线取不到：整块不出现，不挡唤醒 */
    @Test
    void 取数失败整块不出现() {
        when(store.load(anyString(), anyString(), anyLong(), anyLong())).thenThrow(new IllegalStateException("db down"));

        assertThat(action.board(List.of("ETHUSDT"), BOUNDARY, NOW)).isEmpty();
    }
}
