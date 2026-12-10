package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.entity.FuturesStopLoss;
import com.mawai.wiibcommon.entity.FuturesTakeProfit;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibcommon.dto.FuturesBracket;
import com.mawai.wiibsim.config.FuturesLeverageBracketRegistry;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import com.mawai.wiibcommon.cache.CacheService;
import com.mawai.wiibcommon.handover.RoleChanged;
import com.mawai.wiibcommon.handover.Start;
import org.springframework.context.event.EventListener;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.List;

import static com.mawai.wiibsim.service.FuturesHelper.*;

/**
 * 强平/止损/止盈触发索引的写入侧（Redis ZSet），消费侧 FuturesLiquidationService。
 * <p>
 * <b>逐条 zAdd/zRemove 是刻意的，别改回 pipeline。</b>Spring Boot 4（spring-data-redis 4.1.0）删了
 * {@code StringRedisTemplate.preProcessConnection}，{@code executePipelined} 里那句
 * {@code (StringRedisConnection) connection} 必抛 CCE——接口还在，编译期毫无动静，只运行期炸。
 * 保 pipeline 改手写 {@code getBytes} 更糟：序列化契约分叉两份，跟消费侧对不上就是静默错 key。
 * 何况单仓位最多 1 强平 + 4 SL + 4 TP，pipeline 本就省不出什么。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FuturesPositionIndexService {

    private static final int PRICE_SCALE = 8;

    private final FuturesPositionMapper positionMapper;
    private final CacheService cacheService;
    private final FuturesLeverageBracketRegistry bracketRegistry;


    /** 冷启动上任时重建仓位索引；交接上任不做，旧实例一直维护着 */
    @EventListener
    public void rebuildOnColdStart(RoleChanged changed) {
        if (changed.how() == Start.COLD) {
            reconcilePositionIndex();
        }
    }

    /**
     * 按库里所有 OPEN 仓位把触发索引补回去（ZADD 同 member 只覆盖 score，重复跑无害）。启动重建和每小时对账都是它：
     * 摘了索引、事务却回滚的那些（Redis 不跟着回滚），靠这个捞回来接着盯价
     */
    public void reconcilePositionIndex() {
        List<FuturesPosition> positions = positionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                .eq(FuturesPosition::getStatus, "OPEN"));

        int ok = 0;
        int failed = 0;
        for (FuturesPosition pos : positions) {
            try {
                registerPositionIndex(pos);
                ok++;
            } catch (Exception e) {
                // 单条仓位失败不挂启动：未配置档位的 symbol 或脏数据时仅记录告警
                failed++;
                log.warn("对账futures仓位索引失败 posId={} symbol={} side={}: {}",
                        pos.getId(), pos.getSymbol(), pos.getSide(), e.getMessage());
            }
        }

        log.info("对账futures仓位索引 共{}个仓位 成功={} 失败={}", positions.size(), ok, failed);
    }

    /** 开仓时注册该仓位全部触发索引：LIQ(仅逐仓) + SL + TP。SL/TP 为 null 或空即跳过 */
    public void registerPositionIndex(FuturesPosition position) {
        Long positionId = position.getId();
        String symbol = position.getSymbol();
        String side = position.getSide();

        // 强平价必须先算：档位没配会在这里抛 FUTURES_SYMBOL_NOT_CONFIGURED，此时 SL/TP 一条都还没写进去
        registerLiquidation(position);

        registerStopLosses(positionId, symbol, side, position.getStopLosses());
        registerTakeProfits(positionId, symbol, side, position.getTakeProfits());
    }

    /** 逐仓按仓位当前保证金/数量算强平价写进强平索引（已在就覆盖）；全仓不注册 */
    public void registerLiquidation(FuturesPosition position) {
        // 逐仓注册静态强平价；全仓强平价随账户动态变化，不走ZSet，由CrossLiquidationService账户级巡检
        if (position.isCross()) return;
        BigDecimal liqPrice = calcStaticLiqPrice(position.getSymbol(), position.getSide(), position.getEntryPrice(),
                position.getMargin(), position.getQuantity());
        cacheService.zAdd(liqKey(position.getSymbol(), position.getSide()), position.getId().toString(),
                liqPrice.doubleValue());
    }

    /** 平仓/强平/爆仓/重置时摘掉该仓位全部触发索引 */
    public void unregisterAll(FuturesPosition position) {
        Long positionId = position.getId();
        String symbol = position.getSymbol();
        String side = position.getSide();

        // 强平索引无条件摘：全仓本来就没注册过，多删一次 ZREM 返 0，比按 isCross 分支更耐脏数据（改过保证金模式的老仓位）
        cacheService.zRemove(liqKey(symbol, side), positionId.toString());
        unregisterStopLosses(positionId, symbol, side, position.getStopLosses());
        unregisterTakeProfits(positionId, symbol, side, position.getTakeProfits());
    }

    public void updateLiquidationPrice(Long positionId, String symbol, String side, BigDecimal liqPrice) {
        String key = liqKey(symbol, side);
        Double existing = cacheService.zScore(key, positionId.toString());
        if (existing != null) {
            cacheService.zAdd(key, positionId.toString(), liqPrice.doubleValue());
        }
    }

    public void registerStopLosses(Long positionId, String symbol, String side, List<FuturesStopLoss> stopLosses) {
        if (stopLosses == null || stopLosses.isEmpty()) return;
        String key = slKey(symbol, side);
        for (FuturesStopLoss sl : stopLosses) {
            cacheService.zAdd(key, member(positionId, sl.getId()), sl.getPrice().doubleValue());
        }
    }

    public void registerTakeProfits(Long positionId, String symbol, String side, List<FuturesTakeProfit> takeProfits) {
        if (takeProfits == null || takeProfits.isEmpty()) return;
        String key = tpKey(symbol, side);
        for (FuturesTakeProfit tp : takeProfits) {
            cacheService.zAdd(key, member(positionId, tp.getId()), tp.getPrice().doubleValue());
        }
    }

    public void unregisterStopLosses(Long positionId, String symbol, String side, List<FuturesStopLoss> stopLosses) {
        if (stopLosses == null || stopLosses.isEmpty()) return;
        String key = slKey(symbol, side);
        for (FuturesStopLoss sl : stopLosses) {
            cacheService.zRemove(key, member(positionId, sl.getId()));
        }
    }

    public void unregisterTakeProfits(Long positionId, String symbol, String side, List<FuturesTakeProfit> takeProfits) {
        if (takeProfits == null || takeProfits.isEmpty()) return;
        String key = tpKey(symbol, side);
        for (FuturesTakeProfit tp : takeProfits) {
            cacheService.zRemove(key, member(positionId, tp.getId()));
        }
    }

    // key/member 拼装：必须与消费侧 FuturesLiquidationService 一致

    private static String liqKey(String symbol, String side) {
        return "LONG".equals(side) ? LIQ_LONG_PREFIX + symbol : LIQ_SHORT_PREFIX + symbol;
    }

    private static String slKey(String symbol, String side) {
        return "LONG".equals(side) ? SL_LONG_PREFIX + symbol : SL_SHORT_PREFIX + symbol;
    }

    private static String tpKey(String symbol, String side) {
        return "LONG".equals(side) ? TP_LONG_PREFIX + symbol : TP_SHORT_PREFIX + symbol;
    }

    /** SL/TP 的 member 带档位 id：一个仓位可有多档，光 positionId 会互相覆盖 */
    private static String member(Long positionId, String itemId) {
        return positionId + ":" + itemId;
    }

    /**
     * 强平价计算：按强平价落点匹配 Binance 档位 MMR+速算数。
     * <pre>MM = notional × MMR − maintAmount</pre>
     * <p>
     * 强平条件：margin + unrealizedPnl = notional × MMR − maintAmount
     * <p>
     * LONG (价格下跌亏损):
     *   margin + (liq - entry) × qty = liq × qty × MMR − maintAmount
     *   entry × qty − margin − maintAmount = liq × qty × (1 − MMR) </br>
     *   liq = (entry × qty − margin − maintAmount) / (qty × (1 − MMR))
     * <p>
     * SHORT (价格上涨亏损):
     *   margin + (entry − liq) × qty = liq × qty × MMR − maintAmount
     *   entry × qty + margin + maintAmount = liq × qty × (1 + MMR) </br>
     *   liq = (entry × qty + margin + maintAmount) / (qty × (1 + MMR))
     * <p>
     * 档位选择：按"强平价 × qty"定档。强平价不随当前 markPrice 跳动，但候选价若
     * 跨档，必须用落点档位重算。
     * 未配置 symbol 抛 FUTURES_SYMBOL_NOT_CONFIGURED。
     */
    public BigDecimal calcStaticLiqPrice(String symbol, String side, BigDecimal entryPrice, BigDecimal margin, BigDecimal quantity) {
        BigDecimal notional = entryPrice.multiply(quantity);
        List<FuturesBracket> brackets = bracketRegistry.getBrackets(symbol);
        if (brackets == null) {
            throw new BizException(ErrorCode.FUTURES_SYMBOL_NOT_CONFIGURED);
        }

        BigDecimal entryBracketPrice = null;
        FuturesBracket entryBracket = bracketRegistry.findBracket(symbol, notional);
        for (int i = 0; i < brackets.size(); i++) {
            FuturesBracket bracket = brackets.get(i);
            BigDecimal liqPrice = calcLiqPriceByBracket(side, notional, margin, quantity, bracket);
            if (entryBracketPrice == null && entryBracket.tier() == bracket.tier()) {
                entryBracketPrice = liqPrice;
            }

            BigDecimal liqNotional = liqPrice.multiply(quantity);
            boolean lastBracket = i == brackets.size() - 1;
            if (isInBracket(liqNotional, bracket, lastBracket)) {
                return liqPrice;
            }
        }

        // 全档位无落点：保证金极大导致强平价为负或越界。返回开仓档位算出值，前端见负值视为"永不强平"展示 N/A。
        return entryBracketPrice;
    }

    private BigDecimal calcLiqPriceByBracket(String side, BigDecimal notional, BigDecimal margin, BigDecimal quantity,
                                             FuturesBracket bracket) {
        BigDecimal mmr = bracket.mmr();
        BigDecimal maintAmount = bracket.maintAmount();
        BigDecimal num;
        BigDecimal den;
        if ("LONG".equals(side)) {
            num = notional.subtract(margin).subtract(maintAmount);
            den = quantity.multiply(BigDecimal.ONE.subtract(mmr));
        } else {
            num = notional.add(margin).add(maintAmount);
            den = quantity.multiply(BigDecimal.ONE.add(mmr));
        }
        return num.divide(den, PRICE_SCALE, RoundingMode.HALF_UP);
    }

    private boolean isInBracket(BigDecimal notional, FuturesBracket bracket,
                                boolean lastBracket) {
        if (notional.compareTo(bracket.notionalFloor()) < 0) {
            return false;
        }
        return lastBracket || notional.compareTo(bracket.notionalCap()) < 0;
    }
}
