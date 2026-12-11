package com.mawai.wiibsim.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.mawai.wiibcommon.entity.FuturesPosition;
import com.mawai.wiibcommon.entity.User;
import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.enums.LedgerBizType;
import com.mawai.wiibcommon.exception.BizException;
import com.mawai.wiibsim.config.FuturesLeverageBracketRegistry;
import com.mawai.wiibsim.dto.CrossSnapshotRow;
import com.mawai.wiibsim.ledger.LedgerCtx;
import com.mawai.wiibsim.mapper.FuturesPositionMapper;
import com.mawai.wiibsim.mapper.UserMapper;
import com.mawai.wiibcommon.handover.RoleChanged;
import com.mawai.wiibcommon.handover.Start;
import org.springframework.context.event.EventListener;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static com.mawai.wiibsim.service.FuturesHelper.calculatePnl;

/**
 * 全仓账本核心（占用制）。
 *
 * <p>占用制一句话：全仓开仓不划钱，本金一直躺在余额钱包里，仓位上只记"占用了多少起始保证金"。
 * 举例：钱包 10000 开一笔占用 2000 的全仓后，钱包仍是 10000，可用变 8000；
 * 浮盈 +500 时可用 8500——浮盈开仓由公式天然成立，不需要特殊逻辑。</p>
 *
 * <p>三条核心公式（只看全仓仓位，逐仓/游戏钱包不参与）：
 * <pre>
 * equity    = 余额 + Σ浮盈亏                    （账户净值，强平判定用）
 * available = equity − Σ占用保证金 − Σ挂单占用    （唯一额度口径，对齐 Binance availableBalance）
 * 强平条件   = equity ≤ Σ维持保证金 → 全组爆
 * </pre></p>
 *
 * <p>available 是余额钱包所有去向的统一闸门：全仓开仓、逐仓开仓/加仓/挂单/追加保证金、
 * 现货买入、划转游戏钱包，一律走 {@link #assertCanAfford}。占用制承诺的"这 2000 是给全仓仓位兜底的"
 * 只有堵死全部出口才成立——放行任一出口按"维持保证金"这种宽口径，全仓仓位就会被抽到只剩
 * 维持保证金（20x 下差一个数量级），下一个 tick 就爆。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CrossMarginService {

    // 全局：持有全仓仓位的用户；按symbol：价格tick定向找人；按用户：记录其持仓symbol，刷新时做差集清理
    static final String CROSS_USERS_KEY = "futures:cross:users";

    static String symUsersKey(String symbol) {
        return "futures:cross:sym:" + symbol;
    }

    private static String userSymsKey(String uid) {
        return "futures:cross:user:" + uid;
    }

    private final UserMapper userMapper;
    private final FuturesPositionMapper positionMapper;
    private final FuturesPrices prices;
    private final FuturesLeverageBracketRegistry bracketRegistry;
    private final FuturesPositionIndexService positionIndexService;
    private final BankruptcyService bankruptcyService;
    private final StringRedisTemplate redis;
    private final CrossBandRegistry bandRegistry;

    /** userId → 索引刷新锁，只增不删 */
    private final ConcurrentHashMap<Long, Object> indexLocks = new ConcurrentHashMap<>();

    /** 冷启动上任时重建索引；交接上任不做，旧实例一直维护着 */
    @EventListener
    public void rebuildOnColdStart(RoleChanged changed) {
        if (changed.how() != Start.COLD) {
            return;
        }
        // 重建索引：Redis 里的旧成员 ∪ DB 实际持有人，逐个按 DB 实况刷新（多退少补，自愈脏数据）
        Set<String> stale = redis.opsForSet().members(CROSS_USERS_KEY);
        Set<Long> userIds = positionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                        .eq(FuturesPosition::getStatus, "OPEN")
                        .eq(FuturesPosition::getMarginMode, FuturesPosition.CROSS)
                        .select(FuturesPosition::getUserId))
                .stream().map(FuturesPosition::getUserId).collect(Collectors.toSet());
        if (stale != null) {
            stale.forEach(s -> userIds.add(Long.parseLong(s)));
        }
        userIds.forEach(this::refreshUserIndex);
        log.info("重建futures全仓索引 共{}个用户", userIds.size());
    }

    /** 全仓账户快照：一次算齐 equity/available/维持保证金，四处（开仓校验/划转/强平/展示）共用一个口径 */
    public CrossAccount snapshot(Long userId) {
        return snapshot(userId, null, null);
    }

    /**
     * 带钉住价的快照（插针语义）：pinSymbol 的估值用 pinPrice 而非缓存价，其余 symbol 照缓存。
     * 强平巡检用——触发 tick 的插针价哪怕下一秒回落，判定仍按触发那一刻的价格。
     */
    public CrossAccount snapshot(Long userId, String pinSymbol, BigDecimal pinPrice) {
        // 三查合一（余额/持仓/挂单占用）：tick 巡检每用户每秒打一次 snapshot，
        // 拿池次数 3→1 是压测定的主优化（见 selectCrossSnapshot 注释）
        List<CrossSnapshotRow> rows = positionMapper.selectCrossSnapshot(userId);
        if (rows.isEmpty()) throw new BizException(ErrorCode.USER_NOT_FOUND);

        BigDecimal upnl = BigDecimal.ZERO;
        BigDecimal usedMargin = BigDecimal.ZERO;
        BigDecimal mm = BigDecimal.ZERO;
        List<FuturesPosition> positions = new ArrayList<>();
        // 每 symbol 只解析一次并记入 refPrices：安全带必须锚在快照实际所用价上，
        // 同 symbol 多仓（多空对冲）估值也因此严格同价。钉价 symbol 用 pinPrice（插针语义）
        Map<String, BigDecimal> refPrices = new HashMap<>();
        for (CrossSnapshotRow row : rows) {
            if (row.getPositionId() == null) continue; // LEFT JOIN 空行：有账号无全仓持仓
            FuturesPosition pos = toPosition(userId, row);
            BigDecimal price = refPrices.computeIfAbsent(pos.getSymbol(),
                    s -> s.equals(pinSymbol) ? pinPrice : resolvePrice(pos));
            upnl = upnl.add(calculatePnl(pos.getSide(), pos.getEntryPrice(), price, pos.getQuantity()));
            usedMargin = usedMargin.add(pos.getMargin());
            mm = mm.add(bracketRegistry.calcMaintenanceMargin(pos.getSymbol(), price.multiply(pos.getQuantity())));
            positions.add(pos);
        }

        CrossSnapshotRow head = rows.getFirst();
        return new CrossAccount(head.getBalance(), upnl, usedMargin, head.getPendingReserved(), mm, positions, refPrices);
    }

    /** 快照行还原为仓位对象。不含 SL/TP（快照消费方不读，见 CrossSnapshotRow 注释） */
    private static FuturesPosition toPosition(Long userId, CrossSnapshotRow row) {
        FuturesPosition p = new FuturesPosition();
        p.setId(row.getPositionId());
        p.setUserId(userId);
        p.setSymbol(row.getSymbol());
        p.setSide(row.getSide());
        p.setMarginMode(FuturesPosition.CROSS);
        p.setLeverage(row.getLeverage());
        p.setQuantity(row.getQuantity());
        p.setEntryPrice(row.getEntryPrice());
        p.setMargin(row.getMargin());
        p.setFundingFeeTotal(row.getFundingFeeTotal());
        p.setStatus("OPEN");
        return p;
    }

    /** mark价优先、合约价兜底；都缺退回开仓价（浮盈亏按0算，别让快照因行情缺失炸掉） */
    private BigDecimal resolvePrice(FuturesPosition pos) {
        try {
            return prices.mark(pos.getSymbol());
        } catch (BizException e) {
            return pos.getEntryPrice();
        }
    }

    /**
     * 余额钱包动钱的唯一额度闸：available ≥ cost，不足抛 FUTURES_CROSS_AVAILABLE_NOT_ENOUGH。
     *
     * <p>它只管一件事：这笔钱是不是已经被全仓仓位占着。真要划走现金的场景（逐仓开仓、现货买入、
     * 划转游戏钱包）还得各自过 balance ≥ cost——浮盈算得进 available，但浮盈不是钱包里的现金。</p>
     *
     * <p>必须在落库占用/扣款的同一个事务里调：内部先锁 user 行再取快照，锁到事务提交才放。</p>
     */
    public void assertCanAfford(Long userId, BigDecimal cost) {
        // 先锁 user 行再读快照，锁持有到调用方事务提交
        userMapper.selectByIdForUpdate(userId);
        if (snapshot(userId).available().compareTo(cost) < 0) {
            throw new BizException(ErrorCode.FUTURES_CROSS_AVAILABLE_NOT_ENOUGH);
        }
    }

    /**
     * 全仓仓位的预估强平价（展示用）。
     * 把"余额 + 其他全仓仓位浮盈亏 − 其他仓位维持保证金"当作本仓的兜底金，
     * 套逐仓静态强平价公式即得——其他仓位价格按当下冻结，是 Binance 同款近似。
     */
    public BigDecimal estimateLiqPrice(FuturesPosition position, CrossAccount account) {
        // 兜底金 = 余额 + 其他仓位浮盈亏 − 其他仓位维持保证金（其他仓位价格按当下冻结）
        // 套逐仓静态公式：margin参数换成兜底金即可，本仓占用的margin本来就没离开余额，不重复计
        BigDecimal othersUpnl = BigDecimal.ZERO;
        BigDecimal othersMm = BigDecimal.ZERO;
        for (FuturesPosition other : account.positions()) {
            if (other.getId().equals(position.getId())) continue;
            BigDecimal price = resolvePrice(other);
            othersUpnl = othersUpnl.add(calculatePnl(other.getSide(), other.getEntryPrice(), price, other.getQuantity()));
            othersMm = othersMm.add(bracketRegistry.calcMaintenanceMargin(other.getSymbol(), price.multiply(other.getQuantity())));
        }
        BigDecimal backing = account.balance().add(othersUpnl).subtract(othersMm);
        return positionIndexService.calcStaticLiqPrice(position.getSymbol(), position.getSide(),
                position.getEntryPrice(), backing, position.getQuantity());
    }

    /**
     * 全仓资金结算（平仓盈亏/手续费/资金费）：直接加减余额，允许为负；
     * 扣穿且已无全仓仓位 = 穿仓落地 → 立即破产（清空两钱包，次日重置）。
     * 仍有仓位的负余额留给强平巡检——浮盈可能救回来，不在这里武断处决。
     * <p>
     * 这笔流水记成 type，关联 refType/refId（没有关联对象就传 null）；币种跟调用方那一段的走。
     * 全仓的钱全从这一个口子结（平仓净额、资金费、SL/TP、强平），是哪一种由调用方说。
     * 标注紧贴着动钱那一句打：金额为 0 不动钱，也就不打，不会留一个没人取的标注
     */
    public void settle(Long userId, BigDecimal delta, LedgerBizType type, String refType, Long refId) {
        if (delta.signum() != 0) {
            LedgerCtx.mark(type, refType, refId);
            userMapper.atomicSettleBalance(userId, delta);
        }
        refreshUserIndex(userId);
        User user = userMapper.selectById(userId);
        if (user.getBalance().signum() < 0 && !hasCrossPositions(userId)) {
            log.warn("全仓穿仓落地 userId={} balance={} → 立即破产", userId, user.getBalance());
            bankruptcyService.bankruptNow(userId);
        }
    }

    // 查库，事务内能看到本事务刚开/刚平的仓位
    private boolean hasCrossPositions(Long userId) {
        return positionMapper.exists(new LambdaQueryWrapper<FuturesPosition>()
                .eq(FuturesPosition::getUserId, userId)
                .eq(FuturesPosition::getStatus, "OPEN")
                .eq(FuturesPosition::getMarginMode, FuturesPosition.CROSS));
    }

    /** 按 DB 实况同步该用户的全仓索引（开/平/强平后调用，幂等自愈）。事务内调用时等提交后才刷 */
    public void refreshUserIndex(Long userId) {
        // 全仓状态变动（开平仓/成交/SL·TP/强平/资金费/调杠杆）的汇合点：
        // 先作废安全带（事务内自动补提交后第二跳，竞态闭合见 bump 注释），再刷 Redis 索引
        bandRegistry.bump(userId);
        // 在事务里：挂到提交后再刷，回滚不刷；不在事务里：立即刷
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    if (status == STATUS_COMMITTED) syncIndexFromDb(userId);
                }
            });
        } else {
            syncIndexFromDb(userId);
        }
    }

    /** 按库里的全仓持仓重写该用户的 Redis 索引。同一用户的读库+写 Redis 整体串行 */
    private void syncIndexFromDb(Long userId) {
        synchronized (indexLocks.computeIfAbsent(userId, k -> new Object())) {
            Set<String> newSyms = positionMapper.selectList(new LambdaQueryWrapper<FuturesPosition>()
                            .eq(FuturesPosition::getUserId, userId)
                            .eq(FuturesPosition::getStatus, "OPEN")
                            .eq(FuturesPosition::getMarginMode, FuturesPosition.CROSS)
                            .select(FuturesPosition::getSymbol))
                    .stream().map(FuturesPosition::getSymbol).collect(Collectors.toSet());

            String uid = userId.toString();
            String userSymsKey = userSymsKey(uid);
            Set<String> oldSyms = redis.opsForSet().members(userSymsKey);

            if (oldSyms != null) {
                for (String sym : oldSyms) {
                    if (!newSyms.contains(sym)) redis.opsForSet().remove(symUsersKey(sym), uid);
                }
            }
            redis.delete(userSymsKey);
            if (newSyms.isEmpty()) {
                redis.opsForSet().remove(CROSS_USERS_KEY, uid);
                return;
            }
            for (String sym : newSyms) {
                redis.opsForSet().add(symUsersKey(sym), uid);
            }
            redis.opsForSet().add(userSymsKey, newSyms.toArray(String[]::new));
            redis.opsForSet().add(CROSS_USERS_KEY, uid);
        }
    }

    /** 某 symbol 上持有全仓仓位的用户集合（价格 tick 定向触发健康检查用） */
    public Set<String> usersOnSymbol(String symbol) {
        Set<String> members = redis.opsForSet().members(symUsersKey(symbol));
        return members != null ? members : Set.of();
    }

    /** 全局持有全仓仓位的用户集合（兜底轮询用） */
    public Set<String> allCrossUsers() {
        Set<String> members = redis.opsForSet().members(CROSS_USERS_KEY);
        return members != null ? members : Set.of();
    }

    /**
     * 账户快照。positions 为快照时点的全仓持仓（价格已冻结在 unrealizedPnl/maintenanceMargin 里）；
     * refPrices 为快照估值实际用到的各 symbol 价格——安全带必须锚在这组价上（带的数学保证
     * 以快照时点状态为基准，事后重取缓存价会引入漂移）。
     */
    public record CrossAccount(BigDecimal balance,
                               BigDecimal unrealizedPnl,
                               BigDecimal usedMargin,
                               BigDecimal pendingReserved,
                               BigDecimal maintenanceMargin,
                               List<FuturesPosition> positions,
                               Map<String, BigDecimal> refPrices) {

        public BigDecimal equity() {
            return balance.add(unrealizedPnl);
        }

        public BigDecimal available() {
            return equity().subtract(usedMargin).subtract(pendingReserved);
        }

        /** 最大可流出现金 = min(可用额度, 余额钱包)：浮盈顶得了开仓额度，但顶不了现金流出 */
        public BigDecimal maxOutflow() {
            return available().min(balance).max(BigDecimal.ZERO);
        }

        /** 强平线：净值 ≤ 维持保证金（与逐仓判定符号一致，等于也爆） */
        public boolean liquidatable() {
            return !positions.isEmpty() && equity().compareTo(maintenanceMargin) <= 0;
        }
    }
}
