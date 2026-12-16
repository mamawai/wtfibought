package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.dto.PaperOrderImport;
import com.mawai.wiibcommon.dto.PaperOrderQuery;
import com.mawai.wiibcommon.dto.PaperOrderRequest;
import com.mawai.wiibcommon.dto.PaperOrderView;
import com.mawai.wiibcommon.entity.FuturesFundingPeriod;
import com.mawai.wiibcommon.entity.FuturesPaperOrder;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.market.BinanceRestClient;
import com.mawai.wiibcommon.market.KlineBar;
import com.mawai.wiibcommon.market.TradeFilterDefaults;
import com.mawai.wiibsim.config.TradeFilterRegistry;
import com.mawai.wiibsim.config.TradingConfig;
import com.mawai.wiibsim.mapper.FuturesFundingPeriodMapper;
import com.mawai.wiibsim.mapper.FuturesPaperOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * 纸面单：按真单的规则成交，不碰任何账户。
 * <ul>
 * <li>建单：现价按这一刻的盘口吃；限价挂上就吃得到当场成交，吃不到挂着（{@link #create}）。</li>
 * <li>触发：和真单走同一个入口 {@link TradeStreamConsumer}，逐笔成交、补漏 K 线、30 秒巡检都覆盖（{@link #hits}）。
 * 限价严格穿过按挂单价成交（maker），止损止盈摸到就按那一刻盘口吃（taker）。</li>
 * <li>满 24 小时：闹钟准时处理，先等到期前的成交处理完，没成交的归档，拿着的按盘口市价平（{@link #expire}）。</li>
 * <li>过点超过 1 分钟才处理（停机、卡住）、导入老影子单：按单走 1m K 线（{@link #walk}）。</li>
 * </ul>
 * 改状态一律带条件，同一时刻几条路径进来只有一条改得成；时刻都记触发它的那一格行情的时刻
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PaperOrderService implements Alarms.Source {

    static final long LIFE_MS = 24 * 3_600_000L;
    /** 到点晚了这么久以上（停机、卡住）就不等成交流了，按 1m K 线补 */
    static final long RECOVER_AFTER_MS = 60_000L;
    /** 平仓价取不到、补完落库被别的路径抢先改了，隔多久再来 */
    private static final long CLOSE_RETRY_MS = 5_000L;
    /** 1m K 线没拉齐隔多久再来、最多来几次 */
    private static final long KLINE_RETRY_MS = 60_000L;
    private static final int KLINE_MAX_ATTEMPTS = 30;
    /** 导入老单时离结算不到这么久就不导 */
    private static final long FUNDING_GUARD_MS = 120_000L;
    private static final long MINUTE_MS = 60_000L;
    private static final int SCALE = 8;

    private final FuturesPaperOrderMapper mapper;
    private final FuturesFundingPeriodMapper periodMapper;
    private final PaperOrderIndex index;
    private final Alarms alarms;
    private final BookFillPricer fillPricer;
    private final FuturesPrices prices;
    private final TradeFilterRegistry filters;
    private final TradingConfig tradingConfig;
    private final BinanceRestClient restClient;
    private final TradeWatermark watermark;
    private final TraderSymbolService traderSymbolService;
    private final StringRedisTemplate redisTemplate;
    private final TransactionTemplate tx;

    /** 墙钟注入点 */
    LongSupplier nowMs = System::currentTimeMillis;

    // ==================== 建单、导入、查询 ====================

    /** 建一张。幂等键已有就原样返回；按实际成交价复核止损没过的不留单，回 REJECTED 和成交价 */
    public PaperOrderView create(PaperOrderRequest req) {
        FuturesPaperOrder existing = byKey(req.clientKey());
        if (existing != null) return view(existing);
        boolean isLong = side(req.side());
        if (req.quantity() == null || req.quantity().signum() <= 0) throw new BizException(ErrorCode.FUTURES_INVALID_QUANTITY);
        if (req.stopPrice() == null || req.stopPrice().signum() <= 0) throw new BizException(ErrorCode.FUTURES_INVALID_STOP_LOSS);
        if (req.targetPrice() == null || req.targetPrice().signum() <= 0) throw new BizException(ErrorCode.FUTURES_INVALID_TAKE_PROFIT);
        BigDecimal mark = prices.fresh(req.symbol());
        BigDecimal limit = req.limitPrice();
        filters.validateFuturesOrder(req.symbol(), req.quantity(), limit == null ? mark : limit);

        long now = nowMs.getAsLong();
        FuturesPaperOrder o = new FuturesPaperOrder();
        o.setClientKey(req.clientKey());
        o.setSymbol(req.symbol());
        o.setSide(req.side());
        o.setQuantity(req.quantity());
        o.setLimitPrice(limit);
        o.setStopPrice(req.stopPrice());
        o.setTargetPrice(req.targetPrice());
        o.setCreatedAtMs(now);
        o.setExpireAtMs(now + LIFE_MS);
        o.setFundingTotal(BigDecimal.ZERO);
        o.setAttempts(0);

        BigDecimal taken;
        if (limit == null) {
            taken = fillPricer.futures(req.symbol(), isLong, req.quantity(), mark);
        } else {
            if (!priced(o, limit, true)) throw new BizException(ErrorCode.FUTURES_INVALID_STOP_LOSS);
            taken = fillPricer.futuresWithinLimit(req.symbol(), isLong, req.quantity(), limit, mark);
        }
        if (taken != null) {
            // 当场成交：按实际成交价再查一遍止损、目标
            if (!priced(o, taken, false)) return rejected(o, taken);
            o.setStatus(FuturesPaperOrder.OPEN);
            o.setEntryPrice(taken);
            o.setEntryMaker(false);
            o.setEntryFee(fee(taken, o.getQuantity(), false));
            o.setFilledAtMs(now);
        } else {
            o.setStatus(FuturesPaperOrder.PENDING);
        }
        tx.executeWithoutResult(_ -> {
            mapper.insert(o);
            arm(o);
        });
        refreshSymbols();
        return view(o);
    }

    /**
     * 导入一张老影子单接着实时跟。先在内存里按 1m K 线把老算法算到的时刻之后补到现在，
     * 再按币安结算记录补上成交以来（到现在或结束时刻）的资金费，然后落库：
     * K 线、结算记录拉不齐就整个失败（不落库），调用方下次再导。数量给名义数量（第一档那么小），钱不算
     */
    public PaperOrderView importLegacy(PaperOrderImport req) {
        FuturesPaperOrder existing = byKey(req.clientKey());
        if (existing != null) return view(existing);
        side(req.side());
        BigDecimal ref = req.entryPrice() != null ? req.entryPrice() : req.limitPrice();
        if (ref == null) throw new BizException(ErrorCode.FUTURES_INVALID_QUANTITY);
        FuturesPaperOrder o = new FuturesPaperOrder();
        o.setClientKey(req.clientKey());
        o.setSymbol(req.symbol());
        o.setSide(req.side());
        o.setQuantity(nominalQuantity(req.symbol(), ref));
        o.setLimitPrice(req.limitPrice());
        o.setStopPrice(req.stopPrice());
        o.setTargetPrice(req.targetPrice());
        o.setCreatedAtMs(req.createdAtMs());
        o.setExpireAtMs(req.expireAtMs());
        o.setAttempts(0);
        o.setFundingTotal(BigDecimal.ZERO);
        if (FuturesPaperOrder.OPEN.equals(req.status())) {
            o.setStatus(FuturesPaperOrder.OPEN);
            o.setEntryPrice(req.entryPrice());
            o.setEntryMaker(req.limitPrice() != null);
            o.setEntryFee(fee(req.entryPrice(), o.getQuantity(), req.limitPrice() != null));
            o.setFilledAtMs(req.filledAtMs());
        } else {
            o.setStatus(FuturesPaperOrder.PENDING);
        }
        long now = nowMs.getAsLong();
        long until = Math.min(now, o.getExpireAtMs());
        // 老算法算到的时刻已经过了到期（它到期要多等一根 5m）：至少拉到期前那一根，拿它的收盘价平
        long from = Math.min(req.fromMs(), until - 1);
        List<KlineBar> bars = bars(o.getSymbol(), from, until);
        if (bars == null) throw new BizException(ErrorCode.CRYPTO_PRICE_UNAVAILABLE);
        walk(o, bars, from, until);
        if (o.getFilledAtMs() != null) {
            BigDecimal funding = fundingSince(o, o.live() ? now : o.getClosedAtMs());
            if (funding == null) throw new BizException(ErrorCode.CRYPTO_PRICE_UNAVAILABLE);
            o.setFundingTotal(funding);
            // 前后 2 分钟内有结算的不导，等下次
            if (nearFunding(o.getSymbol(), now, nowMs.getAsLong())) throw new BizException(ErrorCode.PAPER_IMPORT_NEAR_FUNDING);
        }
        tx.executeWithoutResult(_ -> {
            mapper.insert(o);
            if (o.live()) arm(o);
        });
        if (o.live()) refreshSymbols();
        return view(o);
    }

    /** 按 id 或幂等键批量查 */
    public List<PaperOrderView> query(PaperOrderQuery q) {
        List<FuturesPaperOrder> found = new ArrayList<>();
        if (q.ids() != null && !q.ids().isEmpty()) found.addAll(mapper.selectByIds(q.ids()));
        if (q.clientKeys() != null && !q.clientKeys().isEmpty()) {
            found.addAll(mapper.selectList(new LambdaQueryWrapper<FuturesPaperOrder>()
                    .in(FuturesPaperOrder::getClientKey, q.clientKeys())));
        }
        if (found.isEmpty()) return List.of();
        List<FuturesFundingPeriod> undecided = undecided(found.stream().map(FuturesPaperOrder::getSymbol).distinct().toList());
        return found.stream().distinct().map(o -> view(o, settled(o, undecided))).toList();
    }

    /** 这几个币还没定论的期：还没快照的、快照了还没收完的 */
    private List<FuturesFundingPeriod> undecided(List<String> symbols) {
        return periodMapper.selectList(new LambdaQueryWrapper<FuturesFundingPeriod>()
                .in(FuturesFundingPeriod::getSymbol, symbols)
                .in(FuturesFundingPeriod::getStatus, FuturesFundingPeriod.SCHEDULED, FuturesFundingPeriod.SNAPSHOT));
    }

    /** 结果定了：结束了，而且拿着的那段里这个币没有还没定论的期 */
    private static boolean settled(FuturesPaperOrder o, List<FuturesFundingPeriod> undecided) {
        if (o.live()) return false;
        if (o.getFilledAtMs() == null) return true;
        return undecided.stream().noneMatch(p -> p.getSymbol().equals(o.getSymbol())
                && p.getFundingTime() > o.getFilledAtMs() && p.getFundingTime() < o.getClosedAtMs());
    }

    // ==================== 触发 ====================

    /**
     * 这段行情碰到的纸面单：限价严格穿过（挂单之后、到期之前的格子），止损止盈摸到就算（成交之后、到期之前）。
     * 同一张单碰到几样取最先碰到的那格，同格止损在前。分组键是负的纸面单 id，同一张单的事件串行
     */
    public List<TradeHit> hits(String symbol, List<PriceTick> ticks) {
        List<TradeHit> hits = new ArrayList<>();
        for (Long id : index.candidates(symbol, ticks)) {
            FuturesPaperOrder o = mapper.selectById(id);
            if (o == null) continue;
            if (!o.live()) {
                index.removeAll(o);
                continue;
            }
            boolean isLong = o.isLong();
            if (FuturesPaperOrder.PENDING.equals(o.getStatus())) {
                int i = before(ticks, PriceTick.firstTouch(ticks, o.getCreatedAtMs(), o.getLimitPrice(), isLong, true), o);
                if (i >= 0) hits.add(new TradeHit(i, false, -id, () -> fill(o, ticks.get(i).at())));
                continue;
            }
            int si = before(ticks, PriceTick.firstTouch(ticks, o.getFilledAtMs(), o.getStopPrice(), isLong, false), o);
            int ti = before(ticks, PriceTick.firstTouch(ticks, o.getFilledAtMs(), o.getTargetPrice(), !isLong, false), o);
            if (si < 0 && ti < 0) continue;
            boolean stop = si >= 0 && (ti < 0 || si <= ti);
            int i = stop ? si : ti;
            BigDecimal level = stop ? o.getStopPrice() : o.getTargetPrice();
            // 多头止损、空头止盈是价从上往下摸
            BigDecimal touch = ticks.get(i).touchPrice(level, stop == isLong);
            long at = ticks.get(i).at();
            hits.add(new TradeHit(i, stop, -id, () -> closeOnTouch(o, stop, touch, at)));
        }
        return hits;
    }

    /** 碰到的那格在到期之前才算 */
    private static int before(List<PriceTick> ticks, int i, FuturesPaperOrder o) {
        return i >= 0 && ticks.get(i).at() < o.getExpireAtMs() ? i : -1;
    }

    /** 挂着的被穿过：按挂单价成交，挂单费率 */
    private void fill(FuturesPaperOrder o, long at) {
        BigDecimal price = o.getLimitPrice();
        if (mapper.casFill(o.getId(), price, fee(price, o.getQuantity(), true), true, at) == 0) return;
        index.removeLimit(o);
        o.setStatus(FuturesPaperOrder.OPEN);
        o.setEntryPrice(price);
        o.setFilledAtMs(at);
        index.addStops(o);
    }

    /** 止损止盈摸到：按那一刻的盘口吃，旧价超过 1 秒按触发价 */
    private void closeOnTouch(FuturesPaperOrder o, boolean stop, BigDecimal touch, long at) {
        BigDecimal price = fillPricer.futures(o.getSymbol(), !o.isLong(), o.getQuantity(), touch, at);
        String outcome = stop ? FuturesPaperOrder.OUTCOME_STOP : FuturesPaperOrder.OUTCOME_TARGET;
        if (mapper.casClose(o.getId(), outcome, price, fee(price, o.getQuantity(), false), at) == 0) return;
        index.removeStops(o);
        alarms.cancel(alarmName(o.getId()));
    }

    // ==================== 满 24 小时 ====================

    /** 到期闹钟：过点不久就准时处理，晚太久（停机、卡住）就按 1m K 线补 */
    void expire(long id) {
        FuturesPaperOrder o = mapper.selectById(id);
        if (o == null || !o.live()) return;
        long t = o.getExpireAtMs();
        long now = nowMs.getAsLong();
        if (now < t) {
            alarms.set(alarmName(id), t, () -> expire(id));
            return;
        }
        if (now - t > RECOVER_AFTER_MS) {
            recover(o);
            return;
        }
        // 先取平仓价（还挂着的也取：等的这会儿可能被到期前的成交穿过）
        BigDecimal closePrice = closePrice(o);
        if (!watermark.awaitCaughtUp(o.getSymbol(), t, alarms::isOpen)) return;
        o = mapper.selectById(id);
        if (o == null || !o.live()) return;
        if (FuturesPaperOrder.PENDING.equals(o.getStatus())) {
            if (mapper.casUnfilled(id, t) > 0) {
                index.removeLimit(o);
                return;
            }
            // 改不成：刚被到期前的成交穿过，接着按拿着的平
            o = mapper.selectById(id);
            if (o == null || !o.live()) return;
        }
        BigDecimal price = closePrice != null ? closePrice : closePrice(o);
        if (price == null) {
            log.warn("[Paper] 到期平仓取不到价，{}ms 后再来 id={} {}", CLOSE_RETRY_MS, id, o.getSymbol());
            alarms.set(alarmName(id), nowMs.getAsLong() + CLOSE_RETRY_MS, () -> expire(id));
            return;
        }
        if (mapper.casClose(id, FuturesPaperOrder.OUTCOME_EXPIRED, price, fee(price, o.getQuantity(), false), t) > 0) {
            index.removeStops(o);
        }
    }

    /** 这一刻按盘口市价平掉的价；取不到为 null */
    private BigDecimal closePrice(FuturesPaperOrder o) {
        BigDecimal latest;
        try {
            latest = prices.latest(o.getSymbol());
        } catch (Exception e) {
            latest = null;
        }
        BigDecimal price = fillPricer.futures(o.getSymbol(), !o.isLong(), o.getQuantity(), latest);
        return price == null ? null : price.setScale(SCALE, RoundingMode.HALF_UP);
    }

    /**
     * 过点太久才处理：从 sim 上次活着的时刻（不早于成交或建单）按 1m K 线走到到期，按走出来的结果落库。
     * K 线拉不齐隔一分钟再来，来够次数记算不出
     */
    private void recover(FuturesPaperOrder o) {
        long t = o.getExpireAtMs();
        long since = o.getFilledAtMs() != null ? o.getFilledAtMs() : o.getCreatedAtMs();
        long from = Math.clamp(MatchPriceConsumer.lastAlive(redisTemplate), since, t - 1);
        List<KlineBar> bars = bars(o.getSymbol(), from, t);
        if (bars == null) {
            Integer attempts = mapper.incAttempts(o.getId());
            if (attempts != null && attempts >= KLINE_MAX_ATTEMPTS) {
                log.warn("[Paper] 补到期的 1m K 线一直拉不齐，记算不出 id={} {}", o.getId(), o.getSymbol());
                if (mapper.casNoData(o.getId(), t) > 0) index.removeAll(o);
                return;
            }
            alarms.set(alarmName(o.getId()), nowMs.getAsLong() + KLINE_RETRY_MS, () -> expire(o.getId()));
            return;
        }
        String before = o.getStatus();
        walk(o, bars, from, t);
        if (!persistWalk(o, before)) {
            alarms.set(alarmName(o.getId()), nowMs.getAsLong() + CLOSE_RETRY_MS, () -> expire(o.getId()));
        }
    }

    /**
     * 走完的结果落库：成交了先记成交，结束了再记结束。哪一步改不到说明别的路径先改了，停。
     * 返回是不是这里把它结束的；不是的，调用方过一会儿按库里的现状再来一遍
     */
    private boolean persistWalk(FuturesPaperOrder o, String before) {
        if (FuturesPaperOrder.PENDING.equals(before) && o.getFilledAtMs() != null) {
            if (mapper.casFill(o.getId(), o.getEntryPrice(), o.getEntryFee(), true, o.getFilledAtMs()) == 0) return false;
        }
        int changed = switch (o.getStatus()) {
            case FuturesPaperOrder.CLOSED -> mapper.casClose(o.getId(), o.getOutcome(), o.getExitPrice(), o.getExitFee(), o.getClosedAtMs());
            case FuturesPaperOrder.UNFILLED -> mapper.casUnfilled(o.getId(), o.getClosedAtMs());
            default -> 0;
        };
        if (changed > 0) index.removeAll(o);
        return changed > 0;
    }

    /**
     * 按单走 1m K 线（恢复、导入共用），结果写在 o 上。开盘早于 until 的根都算，
     * 只是走到到期的，横跨到期时刻的那一根里有到期之后的行情，不拿它判。
     * 挂着的：第一根严格穿过限价的按限价成交，那一根只看止损不看目标（分不清先后）。
     * 拿着的：逐根先看止损再看目标，碰到按触发价平（跳空按开盘价），不扫盘口。
     * 走到到期还活着：挂着的记没成交；拿着的按到期前最后的价平（横跨到期那根的开盘价，没有就是前一根的收盘价），结局到期
     */
    void walk(FuturesPaperOrder o, List<KlineBar> bars, long fromMs, long untilMs) {
        boolean isLong = o.isLong();
        boolean toExpiry = untilMs >= o.getExpireAtMs();
        for (KlineBar bar : bars) {
            if (bar.openTime() >= untilMs) break;
            if (toExpiry && bar.closeTime() >= untilMs) break;
            boolean justFilled = false;
            if (FuturesPaperOrder.PENDING.equals(o.getStatus())) {
                boolean crossed = isLong ? bar.low().compareTo(o.getLimitPrice()) < 0 : bar.high().compareTo(o.getLimitPrice()) > 0;
                if (!crossed) continue;
                o.setStatus(FuturesPaperOrder.OPEN);
                o.setEntryPrice(o.getLimitPrice());
                o.setEntryMaker(true);
                o.setEntryFee(fee(o.getLimitPrice(), o.getQuantity(), true));
                o.setFilledAtMs(Math.max(bar.openTime(), o.getCreatedAtMs()));
                justFilled = true;
            }
            PriceTick tick = PriceTick.of(bar);
            long at = Math.max(bar.openTime(), o.getFilledAtMs());
            if (isLong ? bar.low().compareTo(o.getStopPrice()) <= 0 : bar.high().compareTo(o.getStopPrice()) >= 0) {
                closeAt(o, FuturesPaperOrder.OUTCOME_STOP, tick.touchPrice(o.getStopPrice(), isLong), at);
                return;
            }
            if (!justFilled && (isLong ? bar.high().compareTo(o.getTargetPrice()) >= 0 : bar.low().compareTo(o.getTargetPrice()) <= 0)) {
                closeAt(o, FuturesPaperOrder.OUTCOME_TARGET, tick.touchPrice(o.getTargetPrice(), !isLong), at);
                return;
            }
        }
        if (!toExpiry) return;
        long t = o.getExpireAtMs();
        if (FuturesPaperOrder.PENDING.equals(o.getStatus())) {
            o.setStatus(FuturesPaperOrder.UNFILLED);
            o.setClosedAtMs(t);
            return;
        }
        KlineBar last = null;
        for (KlineBar bar : bars) {
            if (bar.openTime() < t) last = bar;
        }
        if (last != null) closeAt(o, FuturesPaperOrder.OUTCOME_EXPIRED, last.closeTime() >= t ? last.open() : last.close(), t);
    }

    private void closeAt(FuturesPaperOrder o, String outcome, BigDecimal price, long at) {
        o.setStatus(FuturesPaperOrder.CLOSED);
        o.setOutcome(outcome);
        o.setExitPrice(price);
        o.setExitFee(fee(price, o.getQuantity(), false));
        o.setClosedAtMs(at);
    }

    /**
     * [fromMs 所在分钟, untilMs) 的 1m K 线，要一根不缺；正在走的那一分钟（还没收盘）也算进来。
     * 拉不到、熔断中、有缺口返回 null
     */
    private List<KlineBar> bars(String symbol, long fromMs, long untilMs) {
        long first = fromMs / MINUTE_MS * MINUTE_MS;
        long last = (untilMs - 1) / MINUTE_MS * MINUTE_MS;
        if (last < first) return List.of();
        List<KlineBar> got = restClient.futuresBars1m(symbol, first, untilMs);
        List<KlineBar> out = new ArrayList<>();
        long expect = first;
        for (KlineBar bar : got) {
            if (bar.openTime() < first) continue;
            if (bar.openTime() > last) break;
            if (bar.openTime() != expect) return null;
            out.add(bar);
            expect += MINUTE_MS;
        }
        return expect == last + MINUTE_MS ? out : null;
    }

    /**
     * 成交之后、end 之前的每一期资金费合计（付为正），按币安结算记录的费率和结算时标记价。
     * 结算记录的时刻比整点多几毫秒，按最近的整分钟算结算时刻。取不到记录返回 null
     */
    private BigDecimal fundingSince(FuturesPaperOrder o, long end) {
        List<BinanceRestClient.FundingRecord> records = restClient.fundingRecords(o.getSymbol(), o.getFilledAtMs(), end + MINUTE_MS);
        if (records == null) return null;
        BigDecimal total = BigDecimal.ZERO;
        for (BinanceRestClient.FundingRecord r : records) {
            long t = Math.round(r.fundingTime() / (double) MINUTE_MS) * MINUTE_MS;
            if (t <= o.getFilledAtMs() || t >= end) continue;
            BigDecimal amount = r.markPrice().multiply(o.getQuantity()).multiply(r.rate());
            total = total.add(o.isLong() ? amount : amount.negate());
        }
        return total.setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** [fromMs − 2 分钟, toMs + 2 分钟] 里有这个币的结算时刻（期表里的，过去的、要来的都算） */
    private boolean nearFunding(String symbol, long fromMs, long toMs) {
        return periodMapper.selectCount(new LambdaQueryWrapper<FuturesFundingPeriod>()
                .eq(FuturesFundingPeriod::getSymbol, symbol)
                .between(FuturesFundingPeriod::getFundingTime, fromMs - FUNDING_GUARD_MS, toMs + FUNDING_GUARD_MS)) > 0;
    }

    // ==================== 闹钟、索引的重定 ====================

    /** 开口、每小时：按库把还在跑的纸面单的索引补回去、到期闹钟重定一遍 */
    @Override
    public void rearm() {
        List<FuturesPaperOrder> live = mapper.selectList(new LambdaQueryWrapper<FuturesPaperOrder>()
                .in(FuturesPaperOrder::getStatus, FuturesPaperOrder.PENDING, FuturesPaperOrder.OPEN));
        for (FuturesPaperOrder o : live) arm(o);
        if (!live.isEmpty()) log.info("[Paper] 重定 {} 张纸面单的索引和到期闹钟", live.size());
    }

    /** 挂索引、定到期闹钟（索引在事务里就等提交后才挂） */
    private void arm(FuturesPaperOrder o) {
        if (FuturesPaperOrder.PENDING.equals(o.getStatus())) {
            index.addLimit(o);
        } else {
            index.addStops(o);
        }
        long id = o.getId();
        alarms.set(alarmName(id), o.getExpireAtMs(), () -> expire(id));
    }

    static String alarmName(long id) {
        return "paper:" + id;
    }

    // ==================== 小工具 ====================

    /**
     * 止损、目标在入场价对的一边，止损离入场价不小于来回手续费的 2 倍（入场按 maker 或 taker，出场按止损价 taker），
     * 和 agent 记影子单时的那道检查同一个算法
     */
    private boolean priced(FuturesPaperOrder o, BigDecimal entry, boolean maker) {
        boolean isLong = o.isLong();
        BigDecimal stop = o.getStopPrice();
        BigDecimal target = o.getTargetPrice();
        if (isLong ? stop.compareTo(entry) >= 0 : stop.compareTo(entry) <= 0) return false;
        if (isLong ? target.compareTo(entry) <= 0 : target.compareTo(entry) >= 0) return false;
        BigDecimal roundTrip = entry.multiply(maker ? tradingConfig.getFuturesOpenCommissionRate() : tradingConfig.getFuturesTakerCommissionRate())
                .add(stop.multiply(tradingConfig.getFuturesTakerCommissionRate()));
        return entry.subtract(stop).abs().compareTo(roundTrip.multiply(BigDecimal.TWO)) >= 0;
    }

    /** 手续费，8 位小数（纸面单不进账本，不用对齐到分） */
    private BigDecimal fee(BigDecimal price, BigDecimal qty, boolean maker) {
        BigDecimal rate = maker ? tradingConfig.getFuturesOpenCommissionRate() : tradingConfig.getFuturesTakerCommissionRate();
        return price.multiply(qty).multiply(rate).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** 名义数量：够这个币最小名义额的最小步长整数倍，吃盘口就是第一档 */
    private BigDecimal nominalQuantity(String symbol, BigDecimal price) {
        TradeFilterDefaults.Filter f = filters.allFutures().get(symbol);
        if (f == null) f = TradeFilterDefaults.futures(symbol);
        if (f == null) return BigDecimal.ONE;
        BigDecimal steps = f.minNotional().divide(price.multiply(f.stepSize()), 0, RoundingMode.CEILING);
        return f.stepSize().multiply(steps).max(f.minQty());
    }

    private static boolean side(String side) {
        if ("LONG".equals(side)) return true;
        if ("SHORT".equals(side)) return false;
        throw new BizException(ErrorCode.PARAM_ERROR);
    }

    private FuturesPaperOrder byKey(String clientKey) {
        if (clientKey == null || clientKey.isBlank()) throw new BizException(ErrorCode.PARAM_ERROR);
        return mapper.selectOne(new LambdaQueryWrapper<FuturesPaperOrder>().eq(FuturesPaperOrder::getClientKey, clientKey));
    }

    private static PaperOrderView rejected(FuturesPaperOrder o, BigDecimal taken) {
        return new PaperOrderView(null, o.getClientKey(), o.getSymbol(), o.getSide(), o.getQuantity(), o.getLimitPrice(),
                o.getStopPrice(), o.getTargetPrice(), PaperOrderView.REJECTED, null, o.getCreatedAtMs(), o.getExpireAtMs(),
                taken, null, null, null, null, null, BigDecimal.ZERO, false);
    }

    private PaperOrderView view(FuturesPaperOrder o) {
        return view(o, settled(o, o.live() ? List.of() : undecided(List.of(o.getSymbol()))));
    }

    private static PaperOrderView view(FuturesPaperOrder o, boolean settled) {
        return new PaperOrderView(o.getId(), o.getClientKey(), o.getSymbol(), o.getSide(), o.getQuantity(),
                o.getLimitPrice(), o.getStopPrice(), o.getTargetPrice(), o.getStatus(), o.getOutcome(),
                o.getCreatedAtMs(), o.getExpireAtMs(), o.getEntryPrice(), o.getEntryFee(), o.getFilledAtMs(),
                o.getExitPrice(), o.getExitFee(), o.getClosedAtMs(), o.getFundingTotal(), settled);
    }

    /** 让巡检马上带上这个币；出错只记一笔，每分钟的定时会再算 */
    private void refreshSymbols() {
        try {
            traderSymbolService.refresh();
        } catch (Exception e) {
            log.warn("[Paper] 刷新盯着的币失败，等每分钟的定时 msg={}", e.toString());
        }
    }
}
