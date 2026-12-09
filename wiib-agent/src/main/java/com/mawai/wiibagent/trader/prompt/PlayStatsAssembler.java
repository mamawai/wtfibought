package com.mawai.wiibagent.trader.prompt;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.learning.CaseFileBuilder;
import com.mawai.wiibagent.learning.CaseFileRenderer;
import com.mawai.wiibagent.trader.trade.PlanEntry;
import com.mawai.wiibagent.trader.trade.TradeGuard;
import com.mawai.wiibagent.trader.TradePairing;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderPlanMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 本局论点战绩统计（纯代码，可单测）：sim 已平仓位 ⟵配对⟶ 本局计划，按论点标签聚合成
 * 统计块，另按入场方式、按币、按开仓时写的行情判断、按方向各分一次桶，再加方向对账一行、止盈到达一行（用持仓期间的路径事实
 * {@link CaseFileBuilder#held}）、亏损离场之后一行（方向对账和它用进场离场两头的事实 {@link CaseFileBuilder#timing}）、
 * 最近 {@value #RECENT} 笔按多空分开一行。三份：整盘轮开场白的（{@link #assemble}）；单币轮开场白的没有按标签、入场方式、币分的那几行，
 * 止盈到达和亏损离场之后只算这个币（{@link #assembleForSymbol}）；复盘素材和指令生成器的多一行按进场位置分的桶、
 * 一段开仓后不动的重放汇总（{@link #assembleWithReplay}）。
 * 配对复用 {@link TradePairing#pairAll}——复盘/竞技场/统计
 * 三处必须同一套算法。事实裁定归代码，模型只许引用不许自算，与复盘战绩表同一条纪律。
 * <p>
 * stale 过滤在<b>配对之后</b>：被忽略的计划仍参与配对占位，先滤后配会让它的仓位
 * 错配到同 symbol/side 的别的计划上。
 * <p>
 * 任何取数/配对失败返回 null——统计块缺席不挡唤醒。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlayStatsAssembler {

    /** 统计窗口：最近配对成功的了结笔数上限 */
    static final int MAX_TRADES = 50;
    /** 单标签低于这个样本量只列笔数不给胜负——样本少时看不出方法好坏 */
    static final int MIN_SAMPLE = 5;
    /** 最近这么多笔单独一行 */
    static final int RECENT = 10;
    /** 已平仓位拉取上限，与复盘素材同口径；唤醒取已平仓位也用它，两处口径必须一致 */
    public static final int FETCH_LIMIT = 200;
    /** 进场位置三组的界：不到 1 倍、1～1.5 倍（含 1 不含 1.5）、1.5 倍以上 */
    private static final BigDecimal ENTRY_ATR_FAR = new BigDecimal("1.5");
    /** 亏损离场之后只看平仓满这么久的 */
    private static final long AFTER_EXIT_MS = 24 * 3_600_000L;

    private final SimTradeClient simTradeClient;
    private final AiTraderPlanMapper planMapper;
    private final PromptCatalog prompts;
    private final CaseFileBuilder caseFiles;

    /** 墙钟注入点：亏损离场之后那一行按它数平仓满没满 24 小时 */
    LongSupplier nowMs = System::currentTimeMillis;

    /** 一笔已了结、配上了计划的交易，带持仓期间的路径事实和进场离场两头的事实 */
    public record Settled(FuturesPositionDTO pos, AiTraderPlan plan, CaseFileBuilder.Held held, CaseFileBuilder.Timing timing) {
    }

    /** 交易员每轮开场白的统计块；本局无可统计交易或任何失败 → null（不注入） */
    public String assemble(AiTrader t, AgentLang lang) {
        return orAbsent(t, () -> block(settled(t), false, "", lang));
    }

    /**
     * 单币轮开场白的统计块：按开仓时的行情判断、按方向、方向对账、最近几笔算全部币，止盈到达和亏损离场之后只算这个币；
     * 本局无可统计交易或任何失败 → null（不注入）
     */
    public String assembleForSymbol(AiTrader t, String symbol, AgentLang lang) {
        return orAbsent(t, () -> {
            List<Settled> trades = settled(t);
            if (trades.isEmpty()) {
                return null;
            }
            List<Settled> mine = trades.stream().filter(s -> symbol.equals(s.pos().getSymbol())).toList();
            StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.label.playStatsHeaderSymbol",
                    Map.of("symbol", symbol))).append('\n');
            sb.append(marketLine(trades, lang)).append('\n');
            sb.append(sideLine(trades, lang)).append('\n');
            sb.append(directionLine(trades, lang)).append('\n');
            appendLine(sb, targetLine(mine, lang));
            appendLine(sb, lossExitLine(mine, lang));
            sb.append(recentLine(trades.subList(0, Math.min(RECENT, trades.size())), lang)).append('\n');
            sb.append(prompts.get(lang, "trader.label.playStatsFooter")).append('\n');
            return sb.toString();
        });
    }

    /** 复盘素材和指令生成器的统计块：比开场白那份多一行按进场位置分的桶，和一段开仓后不动的重放汇总（样本够了才带） */
    public String assembleWithReplay(AiTrader t, AgentLang lang) {
        return orAbsent(t, () -> {
            List<Settled> trades = settled(t);
            List<CaseFileBuilder.Replay> replays = trades.stream()
                    .map(s -> caseFiles.replay(s.pos(), s.plan())).filter(Objects::nonNull).toList();
            return block(trades, true, replays.size() >= MIN_SAMPLE ? replayLines(replays, lang) : "", lang);
        });
    }

    /** 取数、配对出错不挡调用方：这一块缺席 */
    private String orAbsent(AiTrader t, Supplier<String> block) {
        try {
            return block.get();
        } catch (Exception e) {
            log.warn("[PlayStats] 论点战绩统计失败，本轮不注入 traderId={} msg={}", t.getId(), e.toString());
            return null;
        }
    }

    /** 本局最近了结、配上了计划的交易，最近的在前，最多 {@value #MAX_TRADES} 笔；主人标了不算数的不在里面 */
    private List<Settled> settled(AiTrader t) {
        return settled(t, MAX_TRADES);
    }

    /**
     * 本局最近了结、配上了计划的交易，最近的在前，最多 limit 笔；主人标了不算数的不在里面。
     * 战绩块和尺子（{@link com.mawai.wiibagent.learning.Ruler}）同一个取数入口
     */
    public List<Settled> settled(AiTrader t, int limit) {
        List<FuturesPositionDTO> closed = simTradeClient.getClosedPositions(t.getSimUserId(), FETCH_LIMIT);
        if (closed.isEmpty()) {
            return List.of();
        }
        List<AiTraderPlan> plans = planMapper.selectList(new LambdaQueryWrapper<AiTraderPlan>()
                .eq(AiTraderPlan::getTraderId, t.getId())
                .eq(AiTraderPlan::getRoundNo, t.getRoundNo()));
        // 配对走 pairAll 统一入口；sim 按 updatedAt 倒序返回，顺序遍历即最近优先
        Map<FuturesPositionDTO, AiTraderPlan> planByPos = TradePairing.pairAll(closed, plans);
        List<FuturesPositionDTO> picked = new ArrayList<>();
        for (FuturesPositionDTO pos : closed) {
            AiTraderPlan plan = planByPos.get(pos);
            if (plan == null || plan.getPlayType() == null || pos.getClosedPnl() == null
                    || Boolean.TRUE.equals(plan.getStale())) {
                continue;
            }
            picked.add(pos);
            if (picked.size() >= limit) {
                break;
            }
        }
        Map<Long, CaseFileBuilder.Held> held = caseFiles.held(picked, planByPos);
        Map<Long, CaseFileBuilder.Timing> timing = caseFiles.timing(picked, planByPos);
        return picked.stream().map(pos -> new Settled(pos, planByPos.get(pos), held.get(pos.getId()), timing.get(pos.getId())))
                .toList();
    }

    /**
     * 成文：标签行、入场方式行、按币行、按行情判断行、按方向行、方向对账行、按进场位置行（entryAtr 时才有）、止盈到达行、
     * 亏损离场之后行、最近几笔行，extra 接在后面，最后是 footer；一笔都没有返回 null
     */
    private String block(List<Settled> trades, boolean entryAtr, String extra, AgentLang lang) {
        if (trades.isEmpty()) {
            return null;
        }
        Map<String, List<BigDecimal>> byPlay = new LinkedHashMap<>();
        // 同一批了结再按入场方式（限价 / 市价 / 分档）分一次桶；入场上下文里没记的另计笔数
        Map<String, List<BigDecimal>> byEntry = new LinkedHashMap<>();
        int unknownEntry = 0;
        // 再按币分一次桶
        Map<String, List<BigDecimal>> bySymbol = new LinkedHashMap<>();
        for (Settled s : trades) {
            BigDecimal pnl = s.pos().getClosedPnl();
            byPlay.computeIfAbsent(s.plan().getPlayType(), k -> new ArrayList<>()).add(pnl);
            String entry = entryType(s.plan());
            if (entry == null) {
                unknownEntry++;
            } else {
                byEntry.computeIfAbsent(entry, k -> new ArrayList<>()).add(pnl);
            }
            bySymbol.computeIfAbsent(s.pos().getSymbol(), k -> new ArrayList<>()).add(pnl);
        }
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.label.playStatsHeader",
                Map.of("n", trades.size()))).append('\n');
        byPlay.entrySet().stream()
                .sorted((a, b) -> b.getValue().size() - a.getValue().size())
                .forEach(e -> sb.append(row(e.getKey(), e.getValue(), lang)).append('\n'));
        if (!byEntry.isEmpty()) {
            sb.append(entryLine(byEntry, unknownEntry, lang)).append('\n');
        }
        sb.append(prompts.get(lang, "trader.label.playStatsSymbolLine", Map.of("rows", bucketRows(
                bySymbol.entrySet().stream().sorted((a, b) -> b.getValue().size() - a.getValue().size()).toList(),
                symbol -> symbol, lang)))).append('\n');
        sb.append(marketLine(trades, lang)).append('\n');
        sb.append(sideLine(trades, lang)).append('\n');
        sb.append(directionLine(trades, lang)).append('\n');
        if (entryAtr) {
            appendLine(sb, entryAtrLine(trades, lang));
        }
        appendLine(sb, targetLine(trades, lang));
        appendLine(sb, lossExitLine(trades, lang));
        sb.append(recentLine(trades.subList(0, Math.min(RECENT, trades.size())), lang)).append('\n');
        sb.append(extra);
        sb.append(prompts.get(lang, "trader.label.playStatsFooter")).append('\n');
        return sb.toString();
    }

    /** 有这一行才接上 */
    private static void appendLine(StringBuilder sb, String line) {
        if (line != null) {
            sb.append(line).append('\n');
        }
    }

    /** 按开仓时写的行情判断一行：单边、震荡、说不准、老计划没写的，这个顺序，空桶不列 */
    private String marketLine(List<Settled> trades, AgentLang lang) {
        Map<String, List<BigDecimal>> byMarket = new LinkedHashMap<>();
        TradeGuard.MARKET_STATES.forEach(state -> byMarket.put(CaseFileRenderer.marketKey(state), new ArrayList<>()));
        byMarket.put(CaseFileRenderer.marketKey(null), new ArrayList<>());
        trades.forEach(s -> byMarket.get(CaseFileRenderer.marketKey(s.plan().getMarketState())).add(s.pos().getClosedPnl()));
        byMarket.values().removeIf(List::isEmpty);
        return prompts.get(lang, "trader.label.playStatsMarketLine", Map.of("rows", bucketRows(byMarket.entrySet(),
                key -> prompts.get(lang, "trader.label.marketState." + key), lang)));
    }

    /**
     * 按进场位置一行：不到 1 倍、1～1.5 倍、1.5 倍以上，这个顺序，空桶不列；没有首开时的 1h ATR、缺 K 线算不出的另报笔数。
     * 一笔都算不出就不出这一行
     */
    private String entryAtrLine(List<Settled> trades, AgentLang lang) {
        Map<String, List<BigDecimal>> byAtr = new LinkedHashMap<>();
        List.of("near", "mid", "far").forEach(key -> byAtr.put(key, new ArrayList<>()));
        int unknown = 0;
        for (Settled s : trades) {
            BigDecimal multiple = s.timing().entryAtr();
            if (multiple == null) {
                unknown++;
                continue;
            }
            String key = multiple.compareTo(BigDecimal.ONE) < 0 ? "near" : multiple.compareTo(ENTRY_ATR_FAR) < 0 ? "mid" : "far";
            byAtr.get(key).add(s.pos().getClosedPnl());
        }
        byAtr.values().removeIf(List::isEmpty);
        if (byAtr.isEmpty()) {
            return null;
        }
        return prompts.get(lang, "trader.label.playStatsEntryAtrLine", Map.of(
                "rows", bucketRows(byAtr.entrySet(), key -> prompts.get(lang, "trader.label.playStatsEntryAtr." + key), lang),
                "unknown", unknown == 0 ? "" : prompts.get(lang, "trader.label.playStatsEntryAtrUnknown", Map.of("n", unknown))));
    }

    /**
     * 亏损离场之后一行：平仓满 24 小时、首批设了止盈的亏损单里，出场后 K 线齐的几笔、其中 4 小时内和 24 小时内价格到过首批第一档止盈的各几笔，
     * K 线不齐的另报笔数；这样的亏损单一笔都没有就不出这一行
     */
    private String lossExitLine(List<Settled> trades, AgentLang lang) {
        long closedBefore = nowMs.getAsLong() - AFTER_EXIT_MS;
        List<CaseFileBuilder.Timing> losses = trades.stream()
                .filter(s -> s.pos().getClosedPnl().signum() < 0 && s.held().targets() > 0
                        && TradePairing.msOf(s.pos().getUpdatedAt()) <= closedBefore)
                .map(Settled::timing).toList();
        if (losses.isEmpty()) {
            return null;
        }
        List<CaseFileBuilder.Timing> complete = losses.stream().filter(CaseFileBuilder.Timing::afterComplete).toList();
        int unknown = losses.size() - complete.size();
        return prompts.get(lang, "trader.label.playStatsLossExitLine", Map.of(
                "n", complete.size(),
                "in4h", complete.stream().filter(CaseFileBuilder.Timing::targetIn4h).count(),
                "in24h", complete.stream().filter(CaseFileBuilder.Timing::targetIn24h).count(),
                "unknown", unknown == 0 ? "" : prompts.get(lang, "trader.label.playStatsLossExitUnknown", Map.of("n", unknown))));
    }

    /** 持仓期间到过第一档止盈：最有利价碰到过离入场最近的那一档 */
    private static boolean reachedFirstTarget(CaseFileBuilder.Held held) {
        return held.targetsHit() != null && held.targetsHit() > 0;
    }

    /** 止盈到达一行：设了止盈的几笔，持仓期间到过第一档的几笔，没到的里面途中到过 +0.5R 的几笔；一笔都没设止盈就不出这一行 */
    private String targetLine(List<Settled> trades, AgentLang lang) {
        List<CaseFileBuilder.Held> withTargets = trades.stream().map(Settled::held).filter(h -> h.targets() > 0).toList();
        if (withTargets.isEmpty()) {
            return null;
        }
        long hit = withTargets.stream().filter(PlayStatsAssembler::reachedFirstTarget).count();
        long half = withTargets.stream().filter(h -> !reachedFirstTarget(h) && h.minutesToHalfR() != null).count();
        return prompts.get(lang, "trader.label.playStatsTargetLine", Map.of(
                "n", withTargets.size(), "hit", hit, "missed", withTargets.size() - hit, "half", half));
    }

    /** 最近几笔一行：做多、做空各自的笔数、胜负与合计，一边不够样本线的只给笔数 */
    private String recentLine(List<Settled> recent, AgentLang lang) {
        return prompts.get(lang, "trader.label.playStatsRecentLine", Map.of("n", recent.size(), "rows", sideRows(recent, lang)));
    }

    /** 按方向一行：做多、做空各自的笔数、胜负与合计 */
    private String sideLine(List<Settled> trades, AgentLang lang) {
        return prompts.get(lang, "trader.label.playStatsSideLine", Map.of("rows", sideRows(trades, lang)));
    }

    /** 做多、做空两个桶，这个顺序，空桶不列；样本不足的只给笔数 */
    private String sideRows(List<Settled> trades, AgentLang lang) {
        Map<String, List<BigDecimal>> bySide = new LinkedHashMap<>();
        for (String side : List.of("LONG", "SHORT")) {
            List<BigDecimal> pnls = trades.stream().filter(s -> side.equals(s.pos().getSide()))
                    .map(s -> s.pos().getClosedPnl()).toList();
            if (!pnls.isEmpty()) {
                bySide.put(side, pnls);
            }
        }
        return bucketRows(bySide.entrySet(), side -> prompts.get(lang, "trader.label.playStatsSide." + side.toLowerCase(Locale.ROOT)), lang);
    }

    /**
     * 方向对账一行：做多、做空各自开仓后整 4h、24h 那根 5m 收盘比开仓那根收盘朝这一单方向走了的笔数 / 已经到期的笔数；
     * 一样的不算朝这一单方向走了。没做过的那一边不列
     */
    private String directionLine(List<Settled> trades, AgentLang lang) {
        List<String> rows = new ArrayList<>();
        for (String side : List.of("LONG", "SHORT")) {
            List<CaseFileBuilder.Timing> ts = trades.stream().filter(s -> side.equals(s.pos().getSide())).map(Settled::timing).toList();
            if (ts.isEmpty()) {
                continue;
            }
            int sign = "LONG".equals(side) ? 1 : -1;
            rows.add(prompts.get(lang, "trader.label.playStatsDirectionRow", Map.of(
                    "side", prompts.get(lang, "trader.label.playStatsSide." + side.toLowerCase(Locale.ROOT)),
                    "w4", ts.stream().filter(t -> t.move4h() != null && t.move4h() == sign).count(),
                    "n4", ts.stream().filter(t -> t.move4h() != null).count(),
                    "w24", ts.stream().filter(t -> t.move24h() != null && t.move24h() == sign).count(),
                    "n24", ts.stream().filter(t -> t.move24h() != null).count())));
        }
        return prompts.get(lang, "trader.label.playStatsDirectionLine",
                Map.of("rows", String.join(prompts.get(lang, "trader.label.playStatsEntrySep"), rows)));
    }

    /** 首批档的入场方式；旧计划从入场上下文取。 */
    private static String entryType(AiTraderPlan plan) {
        var initial = PlanEntry.read(plan).stream().filter(e -> !e.isAdd()).toList();
        if (initial.size() > 1) return "LADDER";
        if (initial.size() == 1) return initial.getFirst().getLimitPrice() == null ? "MARKET" : "LIMIT";
        if (plan.getEntryCtxJson() == null) {
            return null;
        }
        String type = MAPPER.readTree(plan.getEntryCtxJson()).path("orderType").asString(null);
        return "LIMIT".equals(type) || "MARKET".equals(type) || "LADDER".equals(type) ? type : null;
    }

    private String row(String play, List<BigDecimal> pnls, AgentLang lang) {
        int n = pnls.size();
        if (n < MIN_SAMPLE) {
            return prompts.get(lang, "trader.label.playStatsRowSmall", Map.of("play", play, "n", n));
        }
        long wins = pnls.stream().filter(p -> p.signum() > 0).count();
        return prompts.get(lang, "trader.label.playStatsRow", Map.of(
                "play", play, "n", n, "wins", wins, "losses", n - wins, "pnl", signedSum(pnls)));
    }

    /** 按入场方式一行：限价、市价各自的笔数、胜负、合计；样本不足的只给笔数 */
    private String entryLine(Map<String, List<BigDecimal>> byEntry, int unknown, AgentLang lang) {
        return prompts.get(lang, "trader.label.playStatsEntryLine", Map.of(
                "rows", bucketRows(byEntry.entrySet(),
                        entry -> prompts.get(lang, "trader.label.playStatsEntry." + entry.toLowerCase(Locale.ROOT)), lang),
                "unknown", unknown == 0 ? "" : prompts.get(lang, "trader.label.playStatsEntryUnknown", Map.of("n", unknown))));
    }

    /** 几个桶拼成一行，每桶：名字、笔数、胜负、合计；样本不足的只给笔数 */
    private String bucketRows(Collection<Map.Entry<String, List<BigDecimal>>> buckets, Function<String, String> name, AgentLang lang) {
        StringBuilder rows = new StringBuilder();
        for (Map.Entry<String, List<BigDecimal>> e : buckets) {
            int n = e.getValue().size();
            if (!rows.isEmpty()) {
                rows.append(prompts.get(lang, "trader.label.playStatsEntrySep"));
            }
            if (n < MIN_SAMPLE) {
                rows.append(prompts.get(lang, "trader.label.playStatsBucketRowSmall", Map.of("name", name.apply(e.getKey()), "n", n)));
            } else {
                long wins = e.getValue().stream().filter(p -> p.signum() > 0).count();
                rows.append(prompts.get(lang, "trader.label.playStatsBucketRow", Map.of(
                        "name", name.apply(e.getKey()), "n", n, "wins", wins, "losses", n - wins, "pnl", signedSum(e.getValue()))));
            }
        }
        return rows.toString();
    }

    /**
     * 重放汇总：一行按止损宽度列到目标 / 止损 / 未决各几笔与折算盈亏合计；
     * "实际"和"开仓后不动"两边都有数的笔够了再加一行管理动作。复盘素材的本期汇总也用它。
     */
    public String replayLines(List<CaseFileBuilder.Replay> replays, AgentLang lang) {
        CaseFileBuilder.ReplaySummary s = CaseFileBuilder.summarize(replays);
        StringBuilder rows = new StringBuilder();
        for (CaseFileBuilder.WidthTally w : s.widths()) {
            if (!rows.isEmpty()) {
                rows.append(prompts.get(lang, "trader.label.playStatsEntrySep"));
            }
            rows.append(prompts.get(lang, "trader.label.playStatsReplayRow", Map.of(
                    "width", w.width().compareTo(BigDecimal.ONE) == 0
                            ? prompts.get(lang, "trader.label.playStatsReplayOriginal")
                            : prompts.get(lang, "trader.label.playStatsReplayWidth", Map.of("width", w.width().toPlainString())),
                    "target", w.target(), "stop", w.stop(), "open", w.open(), "r", signed(w.r()))));
        }
        StringBuilder sb = new StringBuilder(prompts.get(lang, "trader.label.playStatsReplayLine",
                Map.of("n", s.trades(), "rows", rows.toString()))).append('\n');
        if (s.managed() > 0) {
            String adds = s.withAdds() == 0 ? ""
                    : prompts.get(lang, "trader.label.playStatsManageAdds", Map.of("n", s.withAdds()));
            sb.append(prompts.get(lang, "trader.label.playStatsManageLine", Map.of(
                    "n", s.managed(), "actual", signed(s.actualR()), "untouched", signed(s.untouchedR()), "adds", adds))).append('\n');
        }
        return sb.toString();
    }

    private static String signedSum(List<BigDecimal> pnls) {
        return signed(pnls.stream().reduce(BigDecimal.ZERO, BigDecimal::add).setScale(2, RoundingMode.HALF_UP));
    }

    private static String signed(BigDecimal v) {
        return v.signum() >= 0 ? "+" + v.toPlainString() : v.toPlainString();
    }
}
