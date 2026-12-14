package com.mawai.wiibagent.trader.trade;

import com.mawai.wiibcommon.entity.AiTraderWatch;
import com.mawai.wiibcommon.enums.AgentLang;
import com.mawai.wiibcommon.market.TradeFilterDefaults;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.toolkit.SGT;
import com.mawai.wiibcommon.dto.FuturesBracket;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 开仓硬校验：AI 会幻觉出荒谬参数，入口一票否决。拒绝原因按主人的语言原样返回给模型——
 * 模型看得懂就能自行修正重试。
 * 杠杆区间/保证金占比上限/仓位数/双开来自主人的 {@link TraderRiskConfig}，越界一律拒不截断：
 * 这是模拟盘，仓位规格是主人说了算的硬参数，范围内取多少由模型自己定。
 */
public final class TradeGuard {

    /** 论点标签枚举：写入时结构化，未来挖掘"哪些打法反复赚钱"直接 SQL 分桶 */
    public static final Set<String> PLAY_TYPES = Set.of(
            "BREAKOUT", "PULLBACK", "REVERSAL", "TREND_FOLLOW", "RANGE", "NEWS", "FUNDING", "OTHER");

    /** 开仓时它对行情的判断：单边、震荡、说不准 */
    public static final List<String> MARKET_STATES = List.of("TRENDING", "RANGING", "UNSURE");

    /** 限价偏离现价上限：防模型幻觉出离谱价格，与用户配置无关，不开放 */
    public static final BigDecimal MAX_LIMIT_DEVIATION = new BigDecimal("0.05");

    /** CLOSE_* 可盯的周期 */
    public static final List<String> WATCH_PERIODS = List.of("5m", "15m", "1h", "4h", "1d");

    /** 盯盘条件的 note 最多写多长：中文按字数，别的语言按字符数 */
    public static final int WATCH_NOTE_MAX_ZH = 200;
    public static final int WATCH_NOTE_MAX = 400;

    /**
     * 账户占位快照：已成交持仓 + 未成交挂单统一成这个形状。
     * 挂单必须一起计数——只看持仓的话，模型挂三个不同币的限价单，成交后就绕过了单仓限制。
     *
     * @param filled true=已成交持仓，false=未成交挂单。这个区分不能省：
     *               sim 只与已成交持仓并仓，把挂单也当成"已有同向仓"会让加仓判定为真、
     *               从而跳过保证金区间校验——先挂一个不会成交的限价单，之后开仓就不受约束了
     */
    public record PosSnap(String symbol, String side, Integer leverage, boolean filled, BigDecimal pendingMargin) {
    }

    /** 止盈最多分几档 */
    public static final int MAX_TARGET_RUNGS = 3;

    /** 一次开仓最多分几档入场 */
    public static final int MAX_ENTRY_RUNGS = 5;

    /** sim 一个仓位最多挂几档止盈（止损同）；加仓带的档位是追加上去的 */
    public static final int SIM_SPLIT_LIMIT = 4;

    /**
     * 开仓请求（工具参数的结构化镜像）。takeProfits 是止盈分档，空表＝不设止盈。
     * marketState / marketView / targetBasis 是它开仓时写下的行情判断、行情看法、目标依据。
     * 变体构造归测试侧（TradeGuardTest 的 with* 助手）。
     */
    public record OpenReq(String symbol, String side, List<EntryRung> entries, Integer leverage,
                          BigDecimal stopLossPrice, List<TargetRung> takeProfits,
                          String playType, String signalsUsed, String invalidationCondition,
                          String marketState, String marketView, String targetBasis) {

        /** 各档数量合计 */
        public BigDecimal quantity() {
            return entries.stream().map(EntryRung::quantity).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        /** 各档名义额合计：限价档按限价、市价档按现价 */
        public BigDecimal notional(BigDecimal mark) {
            return entries.stream().map(e -> e.quantity().multiply(e.price(mark))).reduce(BigDecimal.ZERO, BigDecimal::add);
        }

        /** 各档按数量加权的入场参照价 */
        public BigDecimal entryPrice(BigDecimal mark) {
            return notional(mark).divide(quantity(), 8, RoundingMode.HALF_UP);
        }

        /** 入场方式：多于一档是 LADDER，单档是 MARKET / LIMIT */
        public String orderType() {
            return entries.size() > 1 ? "LADDER" : entries.getFirst().orderType();
        }
    }

    private TradeGuard() {
    }

    /**
     * 杠杆分档预检：合计名义额落在哪一档，杠杆就不能超过那一档的上限。通过返回 null。
     * 只是下单前先拦一道，sim 成交时还会复检
     */
    public static String validateBracket(BigDecimal notional, int leverage, List<FuturesBracket> brackets,
                                         PromptCatalog prompts, AgentLang lang) {
        boolean allowed = brackets.stream().anyMatch(b -> notional.compareTo(b.notionalFloor()) >= 0
                && notional.compareTo(b.notionalCap()) < 0 && leverage <= b.maxLeverage());
        if (allowed) {
            return null;
        }
        // 这个杠杆还用得了的最高一档的名义额上界
        BigDecimal cap = brackets.stream().filter(b -> leverage <= b.maxLeverage())
                .map(FuturesBracket::notionalCap).max(BigDecimal::compareTo).orElse(BigDecimal.ZERO);
        return prompts.get(lang, "trader.guard.bracketExceeded",
                Map.of("leverage", leverage, "notional", plain(notional), "cap", plain(cap)));
    }

    /**
     * 多单取最高价/空单取最低价：几档止损里最紧的那一档。sim 是整组替换，"只许收紧"按最紧档做基线，
     * 替换后才不会比原来任何一档更松。
     */
    public static BigDecimal extremePrice(List<BigDecimal> prices, boolean isLong) {
        return prices.stream().filter(java.util.Objects::nonNull)
                .reduce((a, b) -> isLong ? a.max(b) : a.min(b)).orElse(null);
    }

    /**
     * 返回 null=放行；否则给出拒因（回给模型，同时公开在竞技场时间线上，故跟 trader 主人的语言）。
     *
     * @param cfg   主人设的仓位规格（区间是允许集合，越界拒不截断）
     * @param snaps 当前账户占位：已成交持仓 + 未成交挂单
     */
    public static String validateOpen(OpenReq req, BigDecimal equity, BigDecimal markPrice,
                                      Set<String> symbolWhitelist, TraderRiskConfig cfg,
                                      List<PosSnap> snaps, PromptCatalog prompts, AgentLang lang) {
        if (req.symbol() == null || !symbolWhitelist.contains(req.symbol())) {
            return prompts.get(lang, "trader.guard.symbolNotWhitelisted", Map.of("whitelist", symbolWhitelist));
        }
        // 交易所的数量步长 / 最小名义额：sim 拒了只回一句通用文案，这里先拒并把数字说清
        TradeFilterDefaults.Filter filter = TradeFilterDefaults.futures(req.symbol());
        boolean isLong = "LONG".equals(req.side());
        if (!isLong && !"SHORT".equals(req.side())) {
            return prompts.get(lang, "trader.guard.sideInvalid");
        }
        // 档数 1 到上限，不带限价的市价档最多一档
        if (req.entries() == null || req.entries().isEmpty() || req.entries().size() > MAX_ENTRY_RUNGS
                || req.entries().stream().filter(e -> e != null && e.limitPrice() == null).count() > 1) {
            return prompts.get(lang, "trader.guard.entryRungsInvalid", Map.of("max", MAX_ENTRY_RUNGS));
        }
        if (req.entries().stream().anyMatch(e -> e == null || e.quantity() == null || e.quantity().signum() <= 0)) {
            return prompts.get(lang, "trader.guard.quantityPositive");
        }
        if (req.leverage() == null || req.leverage() < cfg.leverageMin() || req.leverage() > cfg.leverageMax()) {
            return prompts.get(lang, "trader.guard.leverageRange", Map.of(
                    "min", cfg.leverageMin(), "max", cfg.leverageMax(), "given", String.valueOf(req.leverage())));
        }
        if (req.playType() == null || !PLAY_TYPES.contains(req.playType())) {
            return prompts.get(lang, "trader.guard.playTypeInvalid", Map.of("types", PLAY_TYPES));
        }
        if (req.invalidationCondition() == null || req.invalidationCondition().isBlank()) {
            return prompts.get(lang, "trader.guard.invalidationRequired");
        }
        String read = validateMarketRead(req.marketState(), req.marketView(), req.targetBasis(),
                !req.takeProfits().isEmpty(), prompts, lang);
        if (read != null) {
            return read;
        }
        for (EntryRung entry : req.entries()) {
            if (entry.limitPrice() != null) {
                BigDecimal deviation = entry.limitPrice().subtract(markPrice).abs()
                        .divide(markPrice, 8, RoundingMode.HALF_UP);
                if (deviation.compareTo(MAX_LIMIT_DEVIATION) > 0) {
                    return prompts.get(lang, "trader.guard.limitTooFar", Map.of(
                            "pct", deviation.multiply(new BigDecimal("100")).setScale(1, RoundingMode.HALF_UP),
                            "mark", markPrice.stripTrailingZeros().toPlainString()));
                }
                // 买入限价不低于现价、卖出限价不高于现价：挂出去当场按现价成交，不是挂单
                boolean marketable = isLong ? entry.limitPrice().compareTo(markPrice) >= 0
                        : entry.limitPrice().compareTo(markPrice) <= 0;
                if (marketable) {
                    return prompts.get(lang, "trader.guard.limitMarketable", Map.of(
                            "rule", prompts.get(lang, isLong ? "trader.guard.limitMarketableLong" : "trader.guard.limitMarketableShort"),
                            "limit", entry.limitPrice().stripTrailingZeros().toPlainString(),
                            "mark", markPrice.stripTrailingZeros().toPlainString()));
                }
            }
        }
        // 只有已成交持仓才算加仓：sim 不会与挂单并仓，把挂单算进来等于送出一条绕过保证金区间的路
        boolean isAddOn = snaps.stream().filter(PosSnap::filled)
                .anyMatch(p -> p.symbol().equals(req.symbol()) && p.side().equals(req.side()));

        // 币种级杠杆一致性：sim 侧 validateSymbolConsistency 会拒不一致的加仓，护栏提前拦并说清楚，
        // 免得模型对着 sim 的错误码猜半天
        Integer symLev = snaps.stream()
                .filter(p -> p.symbol().equals(req.symbol()))
                .map(PosSnap::leverage).filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
        if (symLev != null && !symLev.equals(req.leverage())) {
            return prompts.get(lang, "trader.guard.symbolLeverageMismatch",
                    Map.of("symbol", req.symbol(), "lev", symLev));
        }
        // 单仓模式：加仓不占新坑（sim 同向自动并仓），其余一律拒
        if (!cfg.allowMultiPosition() && !isAddOn
                && snaps.stream().anyMatch(p -> !p.symbol().equals(req.symbol()) || !p.side().equals(req.side()))) {
            return prompts.get(lang, "trader.guard.singlePositionOnly", Map.of("occupied", describe(snaps)));
        }
        // 双开：同币反向占的是另一个坑，只可能在多仓位模式下发生
        if (!cfg.allowHedge() && snaps.stream()
                .anyMatch(p -> p.symbol().equals(req.symbol()) && !p.side().equals(req.side()))) {
            return prompts.get(lang, "trader.guard.hedgeNotAllowed", Map.of("symbol", req.symbol()));
        }

        // 入场参考价：限价单按限价、市价单按现价
        BigDecimal entryRef = req.entryPrice(markPrice);
        // 保证金占比只有上限，且只管开新仓：加仓多大由模型自己斟酌（主人的原话）
        if (!isAddOn) {
            // 还没成交的同币同向挂单和本次各档合起来算一个新仓
            BigDecimal pendingMargin = snaps.stream()
                    .filter(p -> !p.filled() && p.symbol().equals(req.symbol()) && p.side().equals(req.side()))
                    .map(PosSnap::pendingMargin).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal margin = req.notional(markPrice)
                    .divide(BigDecimal.valueOf(req.leverage()), 8, RoundingMode.HALF_UP).add(pendingMargin);
            BigDecimal pct = margin.multiply(new BigDecimal("100"))
                    .divide(equity, 4, RoundingMode.HALF_UP);
            if (pct.compareTo(cfg.marginPctMax()) > 0) {
                // 上限扣掉挂单已占的，剩下的才是本次还能用的保证金
                BigDecimal marginRoom = equity.multiply(cfg.marginPctMax()).divide(new BigDecimal("100"), 8, RoundingMode.HALF_UP)
                        .subtract(pendingMargin).max(BigDecimal.ZERO);
                // 占比原样展示不四舍五入：20.005% 若显示成"20.00%超过上限20%"是自相矛盾，模型会懵
                return prompts.get(lang, "trader.guard.marginOverMax", Map.of(
                        "margin", margin.setScale(0, RoundingMode.HALF_UP),
                        "pct", pct.stripTrailingZeros().toPlainString(),
                        "max", cfg.marginPctMax().stripTrailingZeros().toPlainString(),
                        "lev", req.leverage(),
                        "qtyMax", qtyAtCap(marginRoom, req.leverage(), entryRef, filter)));
            }
        }
        for (EntryRung entry : req.entries()) {
            BigDecimal price = entry.price(markPrice);
            if (filter != null) {
                if (entry.quantity().compareTo(filter.minQty()) < 0
                        || entry.quantity().remainder(filter.stepSize()).signum() != 0) {
                    return prompts.get(lang, "trader.guard.qtyStep", Map.of(
                            "symbol", req.symbol(),
                            "step", plain(filter.stepSize()),
                            "min", plain(filter.minQty()),
                            "given", plain(entry.quantity())));
                }
                BigDecimal notional = entry.quantity().multiply(price);
                if (notional.compareTo(filter.minNotional()) < 0) {
                    return prompts.get(lang, "trader.guard.minNotional", Map.of(
                            "symbol", req.symbol(),
                            "notional", plain(notional.setScale(2, RoundingMode.HALF_UP)),
                            "min", plain(filter.minNotional())));
                }
            }
        }
        if (req.stopLossPrice() == null) {
            return prompts.get(lang, "trader.guard.stopLossRequired");
        }
        // 零/负必须挡在方向校验之前：LONG 的「0 >= 入场价」为假会直接放行，
        // 开出止损价为0（永不触发）的裸单——真实成因多半是重试时漏传了这个参数
        if (req.stopLossPrice().signum() <= 0) {
            return prompts.get(lang, "trader.guard.stopLossPositive", Map.of(
                    "given", req.stopLossPrice().stripTrailingZeros().toPlainString(),
                    "entry", entryRef.stripTrailingZeros().toPlainString(),
                    "hint", isLong
                            ? prompts.get(lang, "trader.guard.stopLossHintLong",
                                    Map.of("example", pctOf(entryRef, "0.98")))
                            : prompts.get(lang, "trader.guard.stopLossHintShort",
                                    Map.of("example", pctOf(entryRef, "1.02")))));
        }
        String targets = validateTargets(req.takeProfits(), prompts, lang);
        if (targets != null) {
            return targets;
        }
        for (EntryRung entry : req.entries()) {
            BigDecimal price = entry.price(markPrice);
            if (isLong ? req.stopLossPrice().compareTo(price) >= 0
                    : req.stopLossPrice().compareTo(price) <= 0) {
                return prompts.get(lang, "trader.guard.stopLossDirection", Map.of(
                        "rule", prompts.get(lang, isLong ? "trader.guard.stopLossRuleLong" : "trader.guard.stopLossRuleShort"),
                        "entry", price.stripTrailingZeros().toPlainString()));
            }
            // 止盈可以不设；设了的每档都要在入场价有利一侧
            for (TargetRung rung : req.takeProfits()) {
                if (isLong ? rung.price().compareTo(price) <= 0 : rung.price().compareTo(price) >= 0) {
                    return prompts.get(lang, "trader.guard.takeProfitDirection", Map.of("rule",
                            prompts.get(lang, isLong ? "trader.guard.takeProfitRuleLong" : "trader.guard.takeProfitRuleShort")));
                }
            }
            String quantities = targetQuantities(req.takeProfits(), entry.quantity(), req.symbol(), prompts, lang);
            if (quantities != null) return quantities;
        }
        return null;
    }

    /**
     * 开仓时写下的行情判断：marketState 三选一、marketView 不空，设了止盈的 targetBasis 也不空。只看写没写，不看写的什么。通过返回 null
     *
     * @param hasTargets 这份计划有没有止盈档
     */
    public static String validateMarketRead(String marketState, String marketView, String targetBasis, boolean hasTargets,
                                            PromptCatalog prompts, AgentLang lang) {
        if (marketState == null || !MARKET_STATES.contains(marketState)) {
            return prompts.get(lang, "trader.guard.marketStateInvalid", Map.of("states", MARKET_STATES));
        }
        if (marketView == null || marketView.isBlank()) {
            return prompts.get(lang, "trader.guard.marketViewRequired");
        }
        if (hasTargets && (targetBasis == null || targetBasis.isBlank())) {
            return prompts.get(lang, "trader.guard.targetBasisRequired");
        }
        return null;
    }

    /** 止盈分档的形状：最多 {@link #MAX_TARGET_RUNGS} 档，每档有正的价位和占比，占比合计不超过 100。通过返回 null */
    public static String validateTargets(List<TargetRung> rungs, PromptCatalog prompts, AgentLang lang) {
        boolean shaped = rungs.size() <= MAX_TARGET_RUNGS && rungs.stream().allMatch(r ->
                r.price() != null && r.price().signum() > 0 && r.percent() != null && r.percent().signum() > 0);
        if (!shaped || rungs.stream().map(TargetRung::percent).reduce(BigDecimal.ZERO, BigDecimal::add)
                .compareTo(BigDecimal.valueOf(100)) > 0) {
            return prompts.get(lang, "trader.guard.targetRungsInvalid", Map.of("max", MAX_TARGET_RUNGS));
        }
        return null;
    }

    /** 每档按占比折成数量后都得够一个步长。通过返回 null */
    public static String targetQuantities(List<TargetRung> rungs, BigDecimal positionQty, String symbol,
                                          PromptCatalog prompts, AgentLang lang) {
        List<BigDecimal> quantities = TargetRung.quantities(rungs, positionQty, symbol);
        for (int i = 0; i < quantities.size(); i++) {
            if (quantities.get(i).signum() <= 0) {
                return prompts.get(lang, "trader.guard.targetRungTooSmall", Map.of(
                        "n", i + 1, "symbol", symbol, "quantity", plain(positionQty)));
            }
        }
        return null;
    }

    /**
     * set_watch 的护栏：kind 合法；向上（TOUCH_ABOVE / CLOSE_ABOVE）、向下（TOUCH_BELOW / CLOSE_BELOW）、到时刻各最多一条；
     * 价格类有正价位、TOUCH 的价位没被现价越过（布下去会立刻触发）、CLOSE 类有合法周期；AT_TIME 有能解析且还没到的时刻；
     * 带预案动作的，动作类型合法、参数齐全。
     * 整组一起校验，一条不对整组拒。通过返回 null。markPrice 只在有 TOUCH 条件时才需要，没有可传 null。
     */
    public static String validateWatch(List<WatchSpec> specs, BigDecimal markPrice, long now,
                                       PromptCatalog prompts, AgentLang lang) {
        for (WatchSpec s : specs) {
            if (s.kind() == null || !AiTraderWatch.KINDS.contains(s.kind())) {
                return prompts.get(lang, "trader.guard.watchKindInvalid", Map.of("kinds", AiTraderWatch.KINDS));
            }
        }
        // 向上、向下、到时刻各最多一条
        Map<String, Long> perSide = specs.stream()
                .collect(Collectors.groupingBy(s -> side(s.kind()), Collectors.counting()));
        for (String side : List.of("up", "down", "time")) {
            long given = perSide.getOrDefault(side, 0L);
            if (given > 1) {
                return prompts.get(lang, "trader.guard.watchOnePerSide", Map.of(
                        "side", prompts.get(lang, "trader.guard.watchSide." + side), "given", given));
            }
        }
        for (WatchSpec s : specs) {
            if (AiTraderWatch.AT_TIME.equals(s.kind())) {
                Long at = parseWatchTime(s.at());
                if (at == null) {
                    return prompts.get(lang, "trader.guard.watchTimeInvalid",
                            Map.of("given", String.valueOf(s.at()), "now", SGT.format(now)));
                }
                if (at <= now) {
                    return prompts.get(lang, "trader.guard.watchTimePast",
                            Map.of("given", s.at(), "now", SGT.format(now)));
                }
                continue;
            }
            if (s.level() == null || s.level() <= 0) {
                return prompts.get(lang, "trader.guard.watchLevelRequired", Map.of("kind", s.kind()));
            }
            if (s.kind().startsWith("CLOSE_") && (s.period() == null || !WATCH_PERIODS.contains(s.period()))) {
                return prompts.get(lang, "trader.guard.watchPeriodInvalid", Map.of("periods", WATCH_PERIODS));
            }
            BigDecimal level = BigDecimal.valueOf(s.level());
            boolean alreadyMet = AiTraderWatch.TOUCH_ABOVE.equals(s.kind()) && level.compareTo(markPrice) <= 0
                    || AiTraderWatch.TOUCH_BELOW.equals(s.kind()) && level.compareTo(markPrice) >= 0;
            if (alreadyMet) {
                return prompts.get(lang, "trader.guard.watchAlreadyMet",
                        Map.of("kind", s.kind(), "level", plain(level), "mark", plain(markPrice)));
            }
        }
        int noteMax = lang == AgentLang.ZH ? WATCH_NOTE_MAX_ZH : WATCH_NOTE_MAX;
        for (WatchSpec s : specs) {
            if (s.note() == null || s.note().isBlank()) {
                return prompts.get(lang, "trader.guard.watchNoteRequired", Map.of("kind", s.kind()));
            }
            if (s.note().length() > noteMax) {
                return prompts.get(lang, "trader.guard.watchNoteTooLong",
                        Map.of("kind", s.kind(), "given", s.note().length(), "max", noteMax));
            }
        }
        // 预案动作的形状：类型合法，该类型要的参数齐全。仓位 / 挂单在不在由 TradeTools 对着账户查
        for (WatchSpec s : specs) {
            WatchAction a = s.action();
            if (a == null) {
                continue;
            }
            boolean shaped = switch (String.valueOf(a.type())) {
                case AiTraderWatch.ACTION_MOVE_STOP -> a.positionId() != null
                        && a.stopLossPrice() != null && a.stopLossPrice().signum() > 0;
                case AiTraderWatch.ACTION_CLOSE -> a.positionId() != null && a.closePercent() != null
                        && a.closePercent().signum() > 0 && a.closePercent().compareTo(BigDecimal.valueOf(100)) <= 0;
                case AiTraderWatch.ACTION_CANCEL_ORDER -> a.orderId() != null;
                default -> false;
            };
            if (!shaped) {
                return prompts.get(lang, "trader.guard.watchActionInvalid");
            }
        }
        return null;
    }

    /** 条件走哪一路：向上 / 向下 / 到时刻 */
    private static String side(String kind) {
        return switch (kind) {
            case AiTraderWatch.TOUCH_ABOVE, AiTraderWatch.CLOSE_ABOVE -> "up";
            case AiTraderWatch.TOUCH_BELOW, AiTraderWatch.CLOSE_BELOW -> "down";
            default -> "time";
        };
    }

    /** AT_TIME 的 at（新加坡时间 yyyy-MM-dd HH:mm）→ epoch ms；没写或格式不对给 null */
    public static Long parseWatchTime(String text) {
        if (text == null) {
            return null;
        }
        try {
            return SGT.parse(text);
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** 拒因里给个可直接照抄的止损建议价（入场价的某个比例）。 */
    private static String pctOf(BigDecimal entryRef, String factor) {
        return entryRef.multiply(new BigDecimal(factor))
                .setScale(2, RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    /**
     * 拒因里把还能用的保证金折成数量直接算给模型，省一轮试错。
     * 向下取整：模型会照抄提示数字重试（一晚 8 次贴边拒绝的实测教训——HALF_UP 算出的数被模型截位后又越界，陷入拒绝循环）。
     * 再按交易所步长取整，照抄过去 sim 那关也能过。
     */
    private static String qtyAtCap(BigDecimal marginRoom, int leverage,
                                   BigDecimal entryRef, TradeFilterDefaults.Filter filter) {
        BigDecimal qty = marginRoom.multiply(BigDecimal.valueOf(leverage))
                .divide(entryRef, 6, RoundingMode.FLOOR);
        if (filter != null) {
            qty = qty.divide(filter.stepSize(), 0, RoundingMode.FLOOR).multiply(filter.stepSize());
        }
        return plain(qty);
    }

    private static String plain(BigDecimal v) {
        return v.stripTrailingZeros().toPlainString();
    }

    private static String describe(List<PosSnap> snaps) {
        return snaps.stream().map(p -> p.symbol() + " " + p.side())
                .collect(java.util.stream.Collectors.joining("、"));
    }
}
