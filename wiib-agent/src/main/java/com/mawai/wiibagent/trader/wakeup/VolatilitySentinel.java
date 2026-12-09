package com.mawai.wiibagent.trader.wakeup;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibagent.toolkit.BeijingTime;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.handover.Carried;
import com.mawai.wiibcommon.handover.Intake;
import com.mawai.wiibcommon.handover.Start;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.KlineHistoryStore;
import com.mawai.wiibcommon.market.MarketStreamChannels;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.NonNull;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;

import static com.mawai.wiibcommon.util.JsonUtils.MAPPER;

/**
 * 波动哨兵（探测层）：feed markPrice tick（~1s）→ 每币 5 分钟滚动窗口振幅，超过
 * "币基准阈值 × trader 灵敏度系数"且该 trader 持有该币仓位/挂单时，
 * 广播一条 {@link TriggerFired}，调度器接住后交给处理这个币的那一轮（在跑就插进去，没有就起一轮单币轮）。
 * 例行 K 线唤醒的补充而非替代——只认"世界变了"级别的波动，空仓者不惊动。
 * <p>
 * 边沿触发：振幅从基准线下穿上去算一段行情开始，回落到基准线的八成以下算结束（{@link #REARM_RATIO}，
 * 在基准线附近来回蹭不算几段）。一段行情里每个 trader 最多被叫一次（振幅碰到它自己的阈值那一刻），
 * 持续高位不重复叫；结束后再穿上来才是新一段。
 * <p>
 * 基准阈值每天按这个币最近 {@value #CALIBRATION_DAYS} 天的本地 5m K 线重算一次（{@link #recalibrate}，新加坡时间 0 点刚过，启动时也算一次）：
 * 每根振幅 = (high-low)/low，按新加坡时间分天数"振幅 ≥ 候选阈值"的根数，候选按 0.1% 一档往上试，
 * 取 95 分位那一天少于 20 根的最低一档。那 14 天缺 K 线算不出的币用 {@link #FALLBACK_THRESHOLD_PCT}。
 * 进活的口是"报警"：关着时照常采样攒窗口，只是不报警；订阅不随口开关。
 * 交接时带走的是"volatility"：进行中的每段行情里还没被叫过的 trader。新实例按它建这段行情的名单，叫过的不会再叫；
 * 没出现的币就是没有进行中的行情。
 */
@Slf4j
@Component
@Order(40)
@RequiredArgsConstructor
public class VolatilitySentinel implements MessageListener, Intake, Carried {

    /**
     * 每币基准阈值%的兜底（2026-11-06 按 05-11 ~ 11-05 的 5m K 线校准），近 14 天 K 线不齐算不出时用它；
     * 只有这几个币有波动警报。行尾是那次校准窗口里平日 / 波动日每天超线几根
     */
    static final Map<String, BigDecimal> FALLBACK_THRESHOLD_PCT = Map.of(
            "BTCUSDT", new BigDecimal("0.6"),    // 1 / 11
            "BNBUSDT", new BigDecimal("0.6"),    // 1 / 12.8
            "ETHUSDT", new BigDecimal("0.7"),    // 3 / 18
            "SOLUSDT", new BigDecimal("0.9"),    // 2 / 16
            "DOGEUSDT", new BigDecimal("0.9"),   // 2 / 16.2
            "XRPUSDT", new BigDecimal("0.9"),    // 1 / 18.4
            "HYPEUSDT", new BigDecimal("1.2"),   // 1 / 18.2
            "ZECUSDT", new BigDecimal("1.6"));   // 2 / 16.2
    /** 基准阈值按最近几天的 5m 算 */
    static final int CALIBRATION_DAYS = 14;
    /** 候选阈值一档多宽（%），最高试到多少 */
    static final BigDecimal STEP_PCT = new BigDecimal("0.1");
    static final BigDecimal MAX_PCT = new BigDecimal("10");
    /** 波动日（每天超线根数的 95 分位）要少于这么多根 */
    static final int MAX_DAILY_HITS = 20;
    private static final long DAY_MS = 86_400_000L;
    private static final int BARS_PER_DAY = (int) (DAY_MS / KlineHistoryStore.DEFAULT_BAR_MILLIS);

    static final long WINDOW_MS = 5 * 60_000L;
    private static final long SAMPLE_INTERVAL_MS = 1_000L;
    /** 回落余量：振幅跌到基准线的八成以下这段行情才算完；八成线到基准线之间既不开新段也不结束 */
    static final BigDecimal REARM_RATIO = new BigDecimal("0.8");

    private final RedisMessageListenerContainer listenerContainer;
    private final AiTraderMapper traderMapper;
    private final SimTradeClient simTradeClient;
    private final ApplicationEventPublisher events;
    /** 重算基准阈值读本地 5m */
    private final KlineHistoryStore historyStore;

    /** 过线之后的重活在哪跑：缺省起虚拟线程，不占 Redis 订阅线程；测试里换成就地跑 */
    Executor offload = Thread::startVirtualThread;
    /** 墙钟注入点：重算按它定最近 14 天 */
    LongSupplier nowMs = System::currentTimeMillis;
    /** 按最近 14 天重算出来的基准阈值%；算不出的币不在里面 */
    private volatile Map<String, BigDecimal> calibrated = Map.of();

    /**
     * 全都要并发安全：Redis 容器是线程池分发（见 RedisMessageConfig，4~16 线程）、所有币又共用
     * 一个 PRICE channel，同一 symbol 的两个 tick 会真并发进来。1s 采样门是非原子的
     * get-then-put，挡不住，所以窗口和行情名单自己 synchronized 守（见 PriceWindow / Incident）
     */
    private final Map<String, PriceWindow> windows = new ConcurrentHashMap<>();
    private final Map<String, Long> lastSampleAt = new ConcurrentHashMap<>();
    /** 每币进行中的一段行情；振幅回落到基准线八成以下就摘掉 */
    private final Map<String, Incident> incidents = new ConcurrentHashMap<>();
    /** 报警的口 */
    private volatile boolean alerting;

    @PostConstruct
    public void init() {
        listenerContainer.addMessageListener(this, new ChannelTopic(MarketStreamChannels.PRICE));
        log.info("[Sentinel] 订阅 {} 启动(type=markprice) 兜底基准={}", MarketStreamChannels.PRICE, FALLBACK_THRESHOLD_PCT);
        // 启动时算一次，不挡启动；算完之前用兜底
        offload.execute(this::recalibrate);
    }

    /** 这个币现在的基准阈值%：按最近 14 天重算出来的，算不出用兜底；没有波动警报的币为 null */
    public BigDecimal baseThreshold(String symbol) {
        BigDecimal fallback = FALLBACK_THRESHOLD_PCT.get(symbol);
        return fallback == null ? null : calibrated.getOrDefault(symbol, fallback);
    }

    /** 有波动警报的每个币现在的基准阈值% */
    public Map<String, BigDecimal> baseThresholds() {
        Map<String, BigDecimal> out = new TreeMap<>();
        FALLBACK_THRESHOLD_PCT.keySet().forEach(s -> out.put(s, baseThreshold(s)));
        return out;
    }

    /** 每天新加坡时间 0 点 5 分，按刚过完的 14 天重算各币的基准阈值 */
    @Scheduled(cron = "0 5 0 * * *", zone = "Asia/Singapore")
    public void recalibrate() {
        long to = BeijingTime.dayStart(nowMs.getAsLong());
        long from = to - CALIBRATION_DAYS * DAY_MS;
        Map<String, BigDecimal> out = new HashMap<>();
        for (String symbol : FALLBACK_THRESHOLD_PCT.keySet()) {
            try {
                BigDecimal t = calibrate(historyStore.load(symbol, KlineHistoryStore.DEFAULT_INTERVAL, from, to), from);
                if (t != null) {
                    out.put(symbol, t);
                }
            } catch (Exception e) {
                log.warn("[Sentinel] 基准阈值重算失败，{} 用兜底 msg={}", symbol, e.toString());
            }
        }
        calibrated = Map.copyOf(out);
        log.info("[Sentinel] 基准阈值重算 {}，算不出用兜底的 {}", out,
                FALLBACK_THRESHOLD_PCT.keySet().stream().filter(s -> !out.containsKey(s)).sorted().toList());
    }

    /**
     * 一个币的基准阈值%：从 from 起 {@value #CALIBRATION_DAYS} 天，每天数振幅（(高−低)÷低）达到候选阈值的根数，
     * 候选从 0.1% 起一档一档往上，取 95 分位那一天少于 {@value #MAX_DAILY_HITS} 根的最低一档。
     * 哪一天缺 K 线、或试到 {@link #MAX_PCT} 都不满足，算不出给 null
     *
     * @param from 第一天的新加坡时间 0 点
     */
    static BigDecimal calibrate(List<KlineBar> bars, long from) {
        List<List<BigDecimal>> days = new ArrayList<>();
        for (int d = 0; d < CALIBRATION_DAYS; d++) {
            days.add(new ArrayList<>());
        }
        for (KlineBar b : bars) {
            int d = (int) ((b.openTime() - from) / DAY_MS);
            if (d >= 0 && d < CALIBRATION_DAYS && b.low().signum() > 0) {
                days.get(d).add(b.high().subtract(b.low()).multiply(BigDecimal.valueOf(100)).divide(b.low(), 6, RoundingMode.HALF_UP));
            }
        }
        if (days.stream().anyMatch(d -> d.size() < BARS_PER_DAY)) {
            return null;
        }
        for (BigDecimal c = STEP_PCT; c.compareTo(MAX_PCT) <= 0; c = c.add(STEP_PCT)) {
            BigDecimal candidate = c;
            double[] hits = days.stream().mapToDouble(d -> d.stream().filter(a -> a.compareTo(candidate) >= 0).count())
                    .sorted().toArray();
            if (percentile95(hits) < MAX_DAILY_HITS) {
                return candidate;
            }
        }
        return null;
    }

    /** 排好序的一组数的 95 分位，线性插值（和 PostgreSQL percentile_cont 一样） */
    static double percentile95(double[] sorted) {
        double pos = 0.95 * (sorted.length - 1);
        int lo = (int) Math.floor(pos);
        int hi = Math.min(lo + 1, sorted.length - 1);
        return sorted[lo] + (pos - lo) * (sorted[hi] - sorted[lo]);
    }

    @Override
    public void open(Start how) {
        alerting = true;
    }

    @Override
    public void close() {
        alerting = false;
    }

    @Override
    public String key() {
        return "volatility";
    }

    /** 进行中的每段行情里还没被叫过的 trader */
    @Override
    public JsonNode export() {
        ObjectNode pending = MAPPER.createObjectNode();
        incidents.forEach((symbol, incident) -> incident.pendingIds().forEach(pending.putArray(symbol)::add));
        ObjectNode out = MAPPER.createObjectNode();
        out.set("pending", pending);
        return out;
    }

    /** 按交来的名单重建每段行情：名单还是查库建，只留没被叫过的那几个 */
    @Override
    public void accept(JsonNode state) {
        state.path("pending").properties().forEach(e -> {
            Set<Long> ids = new HashSet<>();
            e.getValue().forEach(n -> ids.add(n.asLong()));
            Incident all = candidates(e.getKey());
            incidents.put(e.getKey(), all.only(ids));
        });
    }

    @Override
    public void onMessage(@NonNull Message message, byte[] pattern) {
        try {
            MarkPriceTick tick = MarkPriceTick.parse(message);
            if (tick != null) {
                onPriceTick(tick.symbol(), tick.price(), System.currentTimeMillis());
            }
        } catch (Exception e) {
            // 单条解析失败只丢本 tick，下一 tick 补上
            log.debug("[Sentinel] tick解析失败: {}", e.toString());
        }
    }

    /** 在订阅线程上只做采样和算振幅（纯内存）；过线之后的查库、调 sim 交给 {@link #offload} */
    void onPriceTick(String symbol, BigDecimal price, long now) {
        BigDecimal base = baseThreshold(symbol);
        if (base == null) {
            return;
        }
        Long lastSample = lastSampleAt.get(symbol);
        if (lastSample != null && now - lastSample < SAMPLE_INTERVAL_MS) {
            return;
        }
        lastSampleAt.put(symbol, now);
        PriceWindow window = windows.computeIfAbsent(symbol, k -> new PriceWindow());
        window.add(now, price);
        BigDecimal amp = window.amplitudePct();
        if (amp.compareTo(base.multiply(REARM_RATIO)) < 0) {
            // 回落到八成线下：这段行情结束，下次再穿上基准线算新一段
            incidents.remove(symbol);
            return;
        }
        if (amp.compareTo(base) < 0 || !alerting) {
            return;
        }
        String direction = window.direction();
        offload.execute(() -> {
            try {
                alert(symbol, amp, price, direction, now);
            } catch (Exception e) {
                // 换了线程之后没人接得住，不打日志就彻底无声
                log.warn("[Sentinel] 警报处理失败 symbol={} msg={}", symbol, e.toString());
            }
        });
    }

    /** 振幅过了基准线：穿越的那一刻查一次库定下名单，之后振幅碰到谁的阈值、谁又持有这个币，就报谁 */
    private void alert(String symbol, BigDecimal amp, BigDecimal price, String direction, long now) {
        // 查库放在 map 外面做，不占着 CHM 的桶锁
        Incident incident = incidents.get(symbol);
        if (incident == null) {
            Incident fresh = candidates(symbol);
            incident = incidents.putIfAbsent(symbol, fresh);
            if (incident == null) {
                incident = fresh;
            }
        }
        for (AiTrader t : incident.due(amp)) {
            if (engaged(t, symbol)) {
                events.publishEvent(new TriggerFired(t.getId(), new AlertTrigger(symbol, amp, price, direction, now)));
            }
        }
    }

    /** 一段行情的名单：开关开 + 交易这个币的 RUNNING trader，各带自己的生效阈值 */
    private Incident candidates(String symbol) {
        List<Candidate> out = new ArrayList<>();
        for (AiTrader t : traderMapper.selectList(new LambdaQueryWrapper<AiTrader>()
                .eq(AiTrader::getStatus, AiTrader.STATUS_RUNNING))) {
            if (Boolean.FALSE.equals(t.getAlertEnabled())) {
                continue;
            }
            if (t.getSymbols() == null || !Arrays.asList(t.getSymbols().split(",")).contains(symbol)) {
                continue;
            }
            out.add(new Candidate(t, effectiveThreshold(symbol, t.getAlertThresholdMult())));
        }
        return new Incident(out);
    }

    /** 生效阈值 = 币基准 × 灵敏度系数；null/低于 1 回落 1.0（入口有校验，这里兜手工插库）。 */
    BigDecimal effectiveThreshold(String symbol, BigDecimal mult) {
        BigDecimal m = mult == null || mult.compareTo(BigDecimal.ONE) < 0 ? BigDecimal.ONE : mult;
        return baseThreshold(symbol).multiply(m);
    }

    /** 持有该币仓位/挂单才惊动：空仓者被惊醒只有追单一个动作可做，正撞纪律枪口。 */
    private boolean engaged(AiTrader t, String symbol) {
        try {
            boolean holdsPosition = simTradeClient.getAllPositions(t.getSimUserId()).stream()
                    .anyMatch(p -> symbol.equals(p.getSymbol()));
            return holdsPosition || !simTradeClient.getPendingOrders(t.getSimUserId(), symbol).isEmpty();
        } catch (Exception e) {
            // 查不到就不惊动——警报是补充不是义务
            log.warn("[Sentinel] 持仓查询失败 traderId={} msg={}", t.getId(), e.getMessage());
            return false;
        }
    }

    /** 名单里的一个人：trader 和它自己的生效阈值 */
    record Candidate(AiTrader trader, BigDecimal threshold) {
    }

    /**
     * 一段行情里还没被叫过的人。振幅碰到谁的阈值就把谁拿走，拿走的不再回来——一段行情每人最多一次。
     * tick 并发喂进来，所以 synchronized。
     */
    static final class Incident {
        private final List<Candidate> pending;

        Incident(List<Candidate> pending) {
            this.pending = new ArrayList<>(pending);
        }

        synchronized List<AiTrader> due(BigDecimal amp) {
            List<AiTrader> out = new ArrayList<>();
            pending.removeIf(c -> {
                if (amp.compareTo(c.threshold()) < 0) {
                    return false;
                }
                out.add(c.trader());
                return true;
            });
            return out;
        }

        /** 还没被叫过的 trader id */
        synchronized List<Long> pendingIds() {
            return pending.stream().map(c -> c.trader().getId()).toList();
        }

        /** 只留这几个 trader */
        synchronized Incident only(Set<Long> ids) {
            return new Incident(pending.stream().filter(c -> ids.contains(c.trader().getId())).toList());
        }
    }

    /**
     * 5 分钟滚动窗口（1s 采样）：振幅 (max−min)/min 与方向（窗口首价 vs 现价）。
     * 全部方法 synchronized——tick 由线程池并发喂进来，裸 ArrayDeque 会被写坏：
     * 迭代撞到被 poll 空的槽抛 CME、驱逐时 peekFirst 被别的线程 poll 走抛 NPE，
     * 而这些异常在 onMessage 里被吞成 debug 日志，表面无事、实则窗口静默损坏。
     * 窗口至多 300 个 tick，锁开销可忽略，不值得上并发结构。
     */
    static final class PriceWindow {
        private record Tick(long at, BigDecimal price) {
        }

        private final ArrayDeque<Tick> ticks = new ArrayDeque<>();

        synchronized void add(long now, BigDecimal price) {
            ticks.addLast(new Tick(now, price));
            while (!ticks.isEmpty() && ticks.peekFirst().at() < now - WINDOW_MS) {
                ticks.pollFirst();
            }
        }

        synchronized BigDecimal amplitudePct() {
            if (ticks.size() < 2) {
                return BigDecimal.ZERO;
            }
            BigDecimal max = null;
            BigDecimal min = null;
            for (Tick t : ticks) {
                max = max == null ? t.price() : max.max(t.price());
                min = min == null ? t.price() : min.min(t.price());
            }
            if (min.signum() <= 0) {
                return BigDecimal.ZERO;
            }
            return max.subtract(min).multiply(new BigDecimal("100"))
                    .divide(min, 4, RoundingMode.HALF_UP);
        }

        /** 语言无关的方向码：文案在 AlertTrigger 的注释里说明，由开场白按语言取 */
        synchronized String direction() {
            if (ticks.size() < 2) {
                return AlertTrigger.FLAT;
            }
            int cmp = ticks.peekLast().price().compareTo(ticks.peekFirst().price());
            return cmp > 0 ? AlertTrigger.UP : cmp < 0 ? AlertTrigger.DOWN : AlertTrigger.FLAT;
        }
    }
}
