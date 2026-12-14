package com.mawai.wiibagent.trader;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.mawai.wiibcommon.config.BinanceProperties;
import com.mawai.wiibcommon.dto.FuturesCloseRequest;
import com.mawai.wiibcommon.dto.FuturesOrderResponse;
import com.mawai.wiibcommon.dto.FuturesPositionDTO;
import com.mawai.wiibcommon.entity.AiTrader;
import com.mawai.wiibcommon.entity.AiTraderDecision;
import com.mawai.wiibcommon.entity.AiTraderPlan;
import com.mawai.wiibcommon.entity.UserLlmEndpoint;
import com.mawai.wiibcommon.i18n.MessageCatalog;
import com.mawai.wiibcommon.i18n.RequestLang;
import com.mawai.wiibagent.agy.AgyCli;
import com.mawai.wiibagent.agy.AgyOwner;
import com.mawai.wiibagent.i18n.PromptCatalog;
import com.mawai.wiibagent.i18n.UserLangResolver;
import com.mawai.wiibagent.learning.ExperienceLedger;
import com.mawai.wiibagent.learning.ReviewScheduler;
import com.mawai.wiibagent.llm.LlmEndpointService;
import com.mawai.wiibquant.external.sim.SimOrderRetry;
import com.mawai.wiibquant.external.sim.SimTradeClient;
import com.mawai.wiibagent.mapper.AiTraderDecisionMapper;
import com.mawai.wiibagent.mapper.AiTraderMapper;
import com.mawai.wiibagent.trader.trade.TraderPlanStore;
import com.mawai.wiibagent.trader.trade.TraderRiskConfig;
import com.mawai.wiibagent.trader.trade.TraderShadowStore;
import com.mawai.wiibagent.trader.trade.TraderWatchStore;
import com.mawai.wiibagent.trader.wakeup.TraderLiveHub;
import com.mawai.wiibagent.trader.wakeup.TraderScheduler;
import com.mawai.wiibagent.trader.wakeup.WakeIntervals;
import com.mawai.wiibagent.trader.wakeup.WakeWindow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * trader 生命周期：创建（选端点→连通性校验→入库→开sim子账户注资）→ 启停 → 重置开新局。
 * 每用户最多 {@link #MAX_PER_USER} 个，同一个人名下不重名；每局一个独立 sim 子账户
 * （账号名 ai_trader_t{traderId}_r{round}），历史局留档。
 * <p>
 * 模型端点：从用户端点库（AI 页「模型配置」）里选一条记在 llm_endpoint_id，
 * 不选就跟随用户默认端点；唤醒时 {@link TraderModelFactory} 现解析。
 * 主人（{@link AgyOwner}）名下可以有一只 trader 改成用 agy 跑：模型名记在 agy_model，那时不看端点。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TraderService {

    public static final BigDecimal INITIAL_BALANCE = new BigDecimal("10000");
    /** 每用户最多几个 trader（前端 traderConfig.MAX_TRADERS 同一个数） */
    public static final int MAX_PER_USER = 3;
    /** 轮次保留窗口：每 trader 只留最近 10 局（R10），开新局时更早的整局数据连同 sim 子账户一并清除 */
    public static final int MAX_ROUNDS_KEPT = 10;
    /** 币种上限：单轮 16 次模型调用按币摊，一个币扎实求证约 3 次，3 币走得完（前端 traderConfig.MAX_SYMBOLS 同一个数） */
    public static final int MAX_SYMBOLS = 3;
    /** 主人交易指令字数上限，按 String.length() 算（前端指令框同一个数） */
    public static final int MAX_CUSTOM_PROMPT = 4000;
    /** 权益回落警报的比例%能设的范围（前端滑杆在这之内） */
    static final BigDecimal EQUITY_DROP_PCT_MIN = BigDecimal.ONE;
    static final BigDecimal EQUITY_DROP_PCT_MAX = new BigDecimal("90");

    private final AiTraderMapper traderMapper;
    private final AiTraderDecisionMapper decisionMapper;
    private final TraderModelFactory modelFactory;
    private final LlmEndpointService endpointService;
    /** 用 agy 跑时，模型名对不对问 agy 自己 */
    private final AgyCli agyCli;
    private final SimTradeClient simTradeClient;
    private final BinanceProperties binanceProperties;
    private final TraderPlanStore planStore;
    private final TraderWatchStore watchStore;
    /** 写下的看法：清旧局、删 trader 时一并清 */
    private final TraderViews views;
    /** 影子单：清旧局、删 trader 时一并清 */
    private final TraderShadowStore shadows;
    /** 删除时拦在途唤醒、清进程内那两份按 traderId 的记账 */
    private final TraderScheduler scheduler;
    /** 重置和删除还要拿到复盘位：复盘跑到一半局号变了，会把旧局的账本渲染盖到新局的 memory 上 */
    private final ReviewScheduler reviewScheduler;
    private final TraderLiveHub hub;
    /** 暂停原因落库即公开展示，跟 trader 主人的语言写入——与 TraderWakeupRunner 那几种同一口径 */
    private final PromptCatalog prompts;
    private final UserLangResolver langResolver;
    /** 校验回执是当场给用户看的话，跟当次请求的界面语言，与上面那份落库文案不是一个来源 */
    private final MessageCatalog messages;
    /** 经验账本：开新局带入、清旧局、删 trader 时一并清 */
    private final ExperienceLedger ledger;
    /** 创建时插行、开 sim 子账户、回写 sim_user_id 放一个事务 */
    private final TransactionTemplate transactionTemplate;

    /**
     * llmEndpointId：端点库里的一条；空=跟随用户默认端点。agyModel：用 agy 跑时的模型名，空=走端点；只有主人设得上，设了就不看 llmEndpointId。
     * wakeWindow：唤醒时段"HH:mm-HH:mm"（新加坡时间），null=全天。
     * webSearchEnabled：联网搜索开关，所用端点没开联网搜索的存 false。equityDropPct：权益回落警报的比例%，null=不启用
     */
    public record UpsertReq(String name, String symbols, String intervalCode, String customPrompt,
                            Long llmEndpointId, String agyModel,
                            Integer leverageMin, Integer leverageMax, BigDecimal marginPctMax,
                            Boolean allowMultiPosition, Boolean allowHedge,
                            Boolean alertEnabled, BigDecimal alertThresholdMult, BigDecimal equityDropPct,
                            Boolean reviewEnabled, Boolean learnedRestrictionHold,
                            Boolean webSearchEnabled, String wakeWindow) {
    }

    /** 创建结果：error 非空=没建成；建成了 id 是新 trader 的 id */
    public record CreateResult(String error, Long id) {
    }

    /** 名下全部 trader，按 id 升序 */
    public List<AiTrader> listMine(long userId) {
        return traderMapper.selectList(new LambdaQueryWrapper<AiTrader>()
                .eq(AiTrader::getUserId, userId).orderByAsc(AiTrader::getId));
    }

    /** 名下的一个；不归这个人的当不存在 */
    public AiTrader owned(long userId, long traderId) {
        AiTrader t = traderMapper.selectById(traderId);
        return t != null && t.getUserId() == userId ? t : null;
    }

    public AiTrader byId(long id) {
        return traderMapper.selectById(id);
    }

    public List<AiTrader> all() {
        return traderMapper.selectList(new LambdaQueryWrapper<AiTrader>().orderByAsc(AiTrader::getId));
    }

    /**
     * 创建：数量→校验→重名→选模型（端点测连通，agy 核对模型名）→入库。
     * 入库是一个事务：先插行（PAUSED，sim 账户空着）拿 id，按 id 开 sim 子账户，再回写 sim_user_id；
     * 开账户失败整个回滚不留行，没提交前调度器和竞技场都看不到它。
     */
    public CreateResult create(long userId, UpsertReq req) {
        List<AiTrader> mine = listMine(userId);
        if (mine.size() >= MAX_PER_USER) {
            return new CreateResult(messages.get("trader.limitReached", Map.of("max", MAX_PER_USER)), null);
        }
        String err = validate(req);
        if (err != null) {
            return new CreateResult(err, null);
        }
        if (nameTaken(mine, req.name(), null)) {
            return new CreateResult(messages.get("trader.config.nameTaken"), null);
        }
        ModelChoice model = chooseModel(userId, req, null, mine);
        if (model.error() != null) {
            return new CreateResult(model.error(), null);
        }
        AiTrader t = new AiTrader();
        t.setUserId(userId);
        applyConfig(t, req, model);
        t.setStatus(AiTrader.STATUS_PAUSED);
        t.setRoundNo(1);
        t.setConsecutiveFailures(0);
        transactionTemplate.executeWithoutResult(_ -> {
            traderMapper.insert(t);
            Long simUserId = simTradeClient.ensureAccount(accountName(t.getId(), 1), INITIAL_BALANCE);
            traderMapper.update(null, new LambdaUpdateWrapper<AiTrader>()
                    .eq(AiTrader::getId, t.getId())
                    .set(AiTrader::getSimUserId, simUserId));
        });
        log.info("[Trader] 创建 traderId={} userId={} model={}", t.getId(), userId,
                TraderModelFactory.modelName(t, model.endpoint()));
        return new CreateResult(null, t.getId());
    }

    /**
     * 改配置：换了端点（含"跟随默认"与显式之间切换到不同端点）就重测连通并逐出模型缓存；
     * 换了 agy 的模型名就重新核对。
     */
    public String updateConfig(long userId, long traderId, UpsertReq req) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        String err = validate(req);
        if (err != null) {
            return err;
        }
        List<AiTrader> mine = listMine(userId);
        if (nameTaken(mine, req.name(), t.getId())) {
            return messages.get("trader.config.nameTaken");
        }
        ModelChoice model = chooseModel(userId, req, t, mine);
        if (model.error() != null) {
            return model.error();
        }
        AiTrader probe = new AiTrader();
        applyConfig(probe, req, model);
        // 列级更新只写配置字段：整行 updateById 会把唤醒回路并发写的 status/连败计数盖回快照旧值
        // （连通性测试要出网数秒，窗口不小）——与 runner 侧"状态回写列级更新"是同一条铁律的两半
        LambdaUpdateWrapper<AiTrader> upd = new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, t.getId())
                .set(AiTrader::getName, probe.getName())
                .set(AiTrader::getSymbols, probe.getSymbols())
                .set(AiTrader::getIntervalCode, probe.getIntervalCode())
                .set(AiTrader::getCustomPrompt, probe.getCustomPrompt())
                .set(AiTrader::getLeverageMin, probe.getLeverageMin())
                .set(AiTrader::getLeverageMax, probe.getLeverageMax())
                .set(AiTrader::getMarginPctMax, probe.getMarginPctMax())
                .set(AiTrader::getAllowMultiPosition, probe.getAllowMultiPosition())
                .set(AiTrader::getAllowHedge, probe.getAllowHedge())
                .set(AiTrader::getAlertEnabled, probe.getAlertEnabled())
                .set(AiTrader::getAlertThresholdMult, probe.getAlertThresholdMult())
                .set(AiTrader::getEquityDropPct, probe.getEquityDropPct())
                .set(AiTrader::getReviewEnabled, probe.getReviewEnabled())
                .set(AiTrader::getLearnedRestrictionHold, probe.getLearnedRestrictionHold())
                .set(AiTrader::getWebSearchEnabled, probe.getWebSearchEnabled())
                .set(AiTrader::getWakeWindow, probe.getWakeWindow())
                .set(AiTrader::getAgyModel, probe.getAgyModel())
                .set(AiTrader::getUpdatedAt, LocalDateTime.now());
        // 用 agy 跑的不动端点那一列：清掉 agy 就回到原来那条
        if (probe.getAgyModel() == null) {
            upd.set(AiTrader::getLlmEndpointId, probe.getLlmEndpointId());
        }
        // 关掉权益回落警报，参照点一起清：再开的时候从那时的权益记起
        if (probe.getEquityDropPct() == null) {
            upd.set(AiTrader::getEquityPeak, null).set(AiTrader::getEquityPeakAt, null);
        }
        traderMapper.update(null, upd);
        return null;
    }

    /** 这次保存选定的模型：用 agy 跑的是 agyModel（endpoint 为 null），走端点的是 endpoint（agyModel 为 null）；error 非空=没选成 */
    private record ModelChoice(String error, String agyModel, UserLlmEndpoint endpoint) {
        static ModelChoice rejected(String error) {
            return new ModelChoice(error, null, null);
        }
    }

    /**
     * 定这次保存用哪个模型，换了才验：端点发一条最小请求测连通，agy 的模型名拿 agy 自己列的核对。
     * 用 agy 跑只有主人能选，而且名下同时只能有一只。
     *
     * @param current 改配置时是它现在的样子，创建传 null
     * @param mine    这个用户名下全部 trader
     */
    private ModelChoice chooseModel(long userId, UpsertReq req, AiTrader current, List<AiTrader> mine) {
        String agyModel = req.agyModel();
        if (agyModel != null) {
            if (!AgyOwner.is(userId)) {
                return ModelChoice.rejected(messages.get("trader.agy.notAllowed"));
            }
            // 一个 agy 只给一只 trader：别的 trader 已经在用就不给
            AiTrader holder = mine.stream()
                    .filter(o -> o.getAgyModel() != null && (current == null || !o.getId().equals(current.getId())))
                    .findFirst().orElse(null);
            if (holder != null) {
                return ModelChoice.rejected(messages.get("trader.agy.taken", Map.of("name", holder.getName())));
            }
            if (current == null || !agyModel.equals(current.getAgyModel())) {
                String err = agyModelError(agyModel);
                if (err != null) {
                    return ModelChoice.rejected(err);
                }
            }
            return new ModelChoice(null, agyModel, null);
        }
        UserLlmEndpoint endpoint = pickEndpoint(userId, req.llmEndpointId());
        if (endpoint == null) {
            return ModelChoice.rejected(messages.get("trader.noEndpoint"));
        }
        // 原来用 agy 跑的，换回端点也算换了
        UserLlmEndpoint was = current == null || current.getAgyModel() != null ? null : modelFactory.endpointFor(current);
        if (was == null || !was.getId().equals(endpoint.getId())) {
            String connErr = modelFactory.testConnection(endpoint);
            if (connErr != null) {
                return ModelChoice.rejected(messages.get("trader.connectFailed", Map.of("reason", connErr)));
            }
        }
        return new ModelChoice(null, null, endpoint);
    }

    /** agy 认不认这个模型名：认返回 null；不认、或者问不了（没装、没登录）返回给主人看的原因 */
    private String agyModelError(String model) {
        List<String> known;
        try {
            known = agyCli.models().stream().map(AgyCli.Model::name).toList();
        } catch (IOException e) {
            return messages.get("trader.agy.unavailable", Map.of("reason", e.getMessage()));
        }
        return known.contains(model) ? null
                : messages.get("trader.agy.unknownModel", Map.of("model", model, "models", String.join(", ", known)));
    }

    /** 显式选的端点必须是自己的；不选（null）= 跟随默认。两头都拿不到端点 → null */
    private UserLlmEndpoint pickEndpoint(long userId, Long endpointId) {
        if (endpointId != null) {
            return endpointService.get(userId, endpointId);
        }
        return endpointService.defaultOf(userId);
    }

    public String start(long userId, long traderId) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        // 爆仓是本局终态，只有重置能改：已是 LIQUIDATED 的改不到，回 0 行
        int updated = traderMapper.update(null, new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, t.getId())
                .ne(AiTrader::getStatus, AiTrader.STATUS_LIQUIDATED)
                .set(AiTrader::getStatus, AiTrader.STATUS_RUNNING)
                .set(AiTrader::getPausedReason, null)
                .set(AiTrader::getConsecutiveFailures, 0)
                .set(AiTrader::getUpdatedAt, LocalDateTime.now()));
        return updated == 0 ? messages.get("trader.liquidatedRound") : null;
    }

    public String pause(long userId, long traderId) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        // 同 start：已爆仓的改不到
        int updated = traderMapper.update(null, new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, t.getId())
                .ne(AiTrader::getStatus, AiTrader.STATUS_LIQUIDATED)
                .set(AiTrader::getStatus, AiTrader.STATUS_PAUSED)
                .set(AiTrader::getPausedReason, prompts.get(langResolver.of(userId), "trader.pause.manual"))
                .set(AiTrader::getUpdatedAt, LocalDateTime.now()));
        return updated == 0 ? messages.get("trader.liquidatedRound") : null;
    }

    /**
     * 标记/取消忽略一笔已归档计划：只有主人能标；LIVE 是在场纪律不许藏，只有 CLOSED 可标。
     * stale 只作用于教材层（论点战绩统计、复盘素材、经验账本的账），权益/排行榜照常。
     */
    public String setPlanStale(long userId, long traderId, long planId, boolean stale) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        AiTraderPlan p = planStore.byId(planId);
        if (p == null || !Objects.equals(p.getTraderId(), t.getId())) {
            return messages.get("trader.plan.notFound");
        }
        if (!AiTraderPlan.STATUS_CLOSED.equals(p.getStatus())) {
            return messages.get("trader.plan.notClosed");
        }
        planStore.setStale(planId, stale);
        // 账本的账跟着变了：重渲染 memory，trader 下一轮读到的是改后的
        ledger.writeMemory(t, langResolver.of(userId));
        return null;
    }

    /**
     * 重置开新局：旧账户挂单全撤、仓位全平，round+1、新 sim 子账户注资、PAUSED 待手动启动；旧账户与决策历史留档。
     * 有唤醒或复盘在跑时拒；旧账户清不干净也不重置。
     * carryNotes=false 时 memory 生效版本一并清空——历届存档在 REVIEW 行 memory_after 里，
     * 永远查得到，清的只是"下局还注不注入"。
     */
    public String reset(long userId, long traderId, boolean carryNotes) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        // 唤醒位和复盘位都要占住：有唤醒或复盘在跑就拒，重置期间新的也进不来
        if (!occupyBoth(t.getId())) {
            return messages.get("trader.reset.busy");
        }
        try {
            return openNewRound(t, userId, carryNotes);
        } finally {
            releaseBoth(t.getId());
        }
    }

    /** 同时拿唤醒位和复盘位；任一个在用就都不占 */
    private boolean occupyBoth(long traderId) {
        if (!scheduler.tryOccupy(traderId)) {
            return false;
        }
        if (!reviewScheduler.tryOccupy(traderId)) {
            scheduler.release(traderId);
            return false;
        }
        return true;
    }

    private void releaseBoth(long traderId) {
        reviewScheduler.release(traderId);
        scheduler.release(traderId);
    }

    private String openNewRound(AiTrader t, long userId, boolean carryNotes) {
        try {
            closeOut(t.getSimUserId());
        } catch (Exception e) {
            log.warn("[Trader] 重置前旧账户收尾失败 traderId={} round={}", t.getId(), t.getRoundNo(), e);
            return messages.get("trader.reset.closeOutFailed",
                    Map.of("reason", SimTradeClient.describe(e, messages, RequestLang.current())));
        }
        int newRound = t.getRoundNo() + 1;
        Long simUserId = simTradeClient.ensureAccount(accountName(t.getId(), newRound), INITIAL_BALANCE);
        // 本局存活计划随重置归档（不删）：论点/失效条件/修订史是公开凭证，也是reviewer的复盘原料
        planStore.archiveRound(t.getId(), t.getRoundNo(), System.currentTimeMillis());
        watchStore.archiveRound(t.getId(), t.getRoundNo());
        LambdaUpdateWrapper<AiTrader> upd = new LambdaUpdateWrapper<AiTrader>()
                .eq(AiTrader::getId, t.getId())
                .set(AiTrader::getRoundNo, newRound)
                .set(AiTrader::getSimUserId, simUserId)
                .set(AiTrader::getStatus, AiTrader.STATUS_PAUSED)
                .set(AiTrader::getPausedReason, null)
                .set(AiTrader::getConsecutiveFailures, 0)
                .set(AiTrader::getOwnerNote, null)
                .set(AiTrader::getOwnerNoteRounds, 0)
                .set(AiTrader::getUnreportedEvents, null)
                // 权益回落警报的参照点按局记，新局从头记
                .set(AiTrader::getEquityPeak, null)
                .set(AiTrader::getEquityPeakAt, null)
                .set(AiTrader::getUpdatedAt, LocalDateTime.now());
        if (!carryNotes) {
            upd.set(AiTrader::getMemory, null);
        } else if (ledger.carryOver(t.getId(), t.getRoundNo(), newRound) > 0 || ledger.isRendered(t.getMemory())) {
            // 账本行按局号存，带入=复制到新局；memory 文本按新局编号重渲染。一条都没带入、memory 又是账本渲染的
            // （只剩上一局影子单那一行），新局渲染出来是空的；老格式的自由文本原样留着
            upd.set(AiTrader::getMemory, ledger.render(t.getId(), newRound, langResolver.of(userId)));
        }
        traderMapper.update(null, upd);
        purgeExpiredRounds(t.getId(), newRound);
        log.info("[Trader] 重置开新局 traderId={} round={}", t.getId(), newRound);
        return null;
    }

    /** 旧局收尾：挂单全撤，仓位市价全平 */
    private void closeOut(Long simUserId) {
        for (FuturesOrderResponse order : simTradeClient.getPendingOrders(simUserId, null)) {
            simTradeClient.cancelOrder(simUserId, order.getOrderId());
        }
        for (FuturesPositionDTO position : simTradeClient.getAllPositions(simUserId)) {
            FuturesCloseRequest close = new FuturesCloseRequest();
            close.setPositionId(position.getId());
            // 数量留空：sim 在仓位锁内按实际数量全平
            close.setOrderType("MARKET");
            close.setClientRequestId(UUID.randomUUID().toString());
            SimOrderRetry.send(() -> simTradeClient.closePosition(simUserId, close));
        }
    }

    /**
     * 删 trader：决策/计划两表全轮次、每一局的 sim 子账户一并物理删除，
     * 竞技场里这个 trader 彻底消失，名额空出来可以再建。端点本身不动——那是全站 BYOK 配置，不归 trader。
     * <p>
     * 两道闸：名字要原样打一遍；在途唤醒时拒——那一轮跑完要写 decision 行、要调 sim 交易工具，
     * 中途删了就是留一行永远查不到的孤儿加一串报错。
     */
    public String delete(long userId, long traderId, String confirmName) {
        AiTrader t = owned(userId, traderId);
        if (t == null) {
            return messages.get("trader.notFound");
        }
        if (!t.getName().equals(confirmName)) {
            return messages.get("trader.delete.nameMismatch");
        }
        // 唤醒位和复盘位都要占住：有唤醒或复盘在跑就拒，删除期间新的也进不来
        if (!occupyBoth(t.getId())) {
            return messages.get("trader.delete.busy");
        }
        try {
            // 本地先清干净：ai_trader 行没了调度器就找不到它，之后销 sim 账户不会跟在途交易撞上
            decisionMapper.delete(new LambdaQueryWrapper<AiTraderDecision>()
                    .eq(AiTraderDecision::getTraderId, t.getId()));
            planStore.purgeAll(t.getId());
            watchStore.purgeAll(t.getId());
            views.purgeAll(t.getId());
            shadows.purgeAll(t.getId());
            ledger.purgeAll(t.getId());
            traderMapper.deleteById(t.getId());
            modelFactory.evict(t.getId());
            scheduler.forget(t.getId());
            hub.forget(t.getId());
            // 每局一个子账户，从 r1 扫一遍：出保留窗口的那些 purgeExpiredRounds 早清过，
            // sim 侧销户幂等删不存在的不报错，顺带把历史漏删的孤儿一并收走。
            // 单局失败不阻断——本地已经删净，剩下的孤儿账户无业务引用，同 purgeExpiredRounds 口径
            for (int round = 1; round <= t.getRoundNo(); round++) {
                try {
                    simTradeClient.deleteAccount(accountName(t.getId(), round));
                } catch (Exception e) {
                    log.warn("[Trader] 删除时 sim 子账户销户失败 traderId={} round={}", t.getId(), round, e);
                }
            }
        } finally {
            releaseBoth(t.getId());
        }
        log.info("[Trader] 删除 traderId={} userId={} rounds={}", t.getId(), userId, t.getRoundNo());
        return null;
    }

    /**
     * 清保留窗口（{@link #MAX_ROUNDS_KEPT}）外的旧局：决策/请求/计划三表按 roundNo ≤ 界外号
     * 整段删（顺带自愈历史漏删），sim 子账户只删刚出窗那一局。
     * sim 删失败不阻断开新局（新局账户已就绪），留 warn——遗留的孤儿账户无业务引用，无害。
     */
    private void purgeExpiredRounds(long traderId, int newRound) {
        int expired = newRound - MAX_ROUNDS_KEPT;
        if (expired < 1) {
            return;
        }
        decisionMapper.delete(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, traderId)
                .le(AiTraderDecision::getRoundNo, expired));
        planStore.purgeRounds(traderId, expired);
        watchStore.purgeRounds(traderId, expired);
        views.purgeRounds(traderId, expired);
        shadows.purgeRounds(traderId, expired);
        ledger.purgeRounds(traderId, expired);
        try {
            simTradeClient.deleteAccount(accountName(traderId, expired));
        } catch (Exception e) {
            log.warn("[Trader] 过期轮次 sim 子账户删除失败 traderId={} round={}", traderId, expired, e);
        }
        log.info("[Trader] 清理过期轮次 traderId={} round<={}", traderId, expired);
    }

    /**
     * 该 trader 最新权益（最后落库的那条带 equity 的决策行，权益是落库前取的；开局无决策时=初始资金）。
     * 暂停时还留着仓位或挂单的，给 sim 现在的（见 {@link #pausedEquity}）
     */
    public BigDecimal latestEquity(AiTrader t) {
        BigDecimal paused = pausedEquity(t);
        if (paused != null) {
            return paused;
        }
        AiTraderDecision d = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, t.getRoundNo())
                .isNotNull(AiTraderDecision::getEquity)
                .orderByDesc(AiTraderDecision::getCreatedAt)
                .last("LIMIT 1"));
        return d != null ? d.getEquity() : INITIAL_BALANCE;
    }

    /**
     * 暂停了、本局还有没了结的计划（暂停时留着仓位或挂单）：没有唤醒去记权益，仓位在 sim 里照样止盈止损，直接问 sim 要现在的权益。
     * 别的情况返回 null；sim 没答上来也返回 null，照旧用决策行上记的
     */
    private BigDecimal pausedEquity(AiTrader t) {
        if (!AiTrader.STATUS_PAUSED.equals(t.getStatus()) || planStore.list(t.getId(), t.getRoundNo()).isEmpty()) {
            return null;
        }
        try {
            return simTradeClient.getEquity(t.getSimUserId());
        } catch (Exception e) {
            log.warn("[Trader] 暂停中的权益没取到，用最后一次唤醒记的 traderId={} msg={}", t.getId(), e.toString());
            return null;
        }
    }

    /** 本局收益率（%，两位小数）：这个权益相对本局初始资金；竞技场和对话里显示的都是它 */
    public static BigDecimal pnlPct(BigDecimal equity) {
        return equity.subtract(INITIAL_BALANCE)
                .divide(INITIAL_BALANCE, 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP);
    }

    /**
     * 决策时间线。必须按局过滤：局与局之间是两个互不相干的 sim 子账户（各自注资 10000），
     * 混排会出现"曲线上没有的决策"，权益数字也在两条基线之间跳。round 传空=当前局。
     * from/to 是 wakeTime 区间 [from, to)，竞技场按天翻看用；与 before 分页可叠加。kinds 传空=全部类型。
     */
    public List<AiTraderDecision> decisions(long traderId, int limit, Long before, Integer round,
                                            Long from, Long to, Collection<String> kinds) {
        AiTrader t = traderMapper.selectById(traderId);
        if (t == null) {
            return List.of();
        }
        LambdaQueryWrapper<AiTraderDecision> q = new LambdaQueryWrapper<AiTraderDecision>()
                .eq(AiTraderDecision::getTraderId, traderId)
                .eq(AiTraderDecision::getRoundNo, round != null ? round : t.getRoundNo())
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT " + Math.clamp(limit, 1, 100));
        if (kinds != null) {
            q.in(AiTraderDecision::getKind, kinds);
        }
        if (before != null) {
            q.lt(AiTraderDecision::getWakeTime, before);
        }
        if (from != null) {
            q.ge(AiTraderDecision::getWakeTime, from);
        }
        if (to != null) {
            q.lt(AiTraderDecision::getWakeTime, to);
        }
        List<AiTraderDecision> page = decisionMapper.selectList(q);
        if (!page.isEmpty()) {
            // 有没有过程可看：trace_json 不背进列表，页内 id 再查一次哪些非空
            Set<Long> withTrace = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                            .select(AiTraderDecision::getId)
                            .in(AiTraderDecision::getId, page.stream().map(AiTraderDecision::getId).toList())
                            .isNotNull(AiTraderDecision::getTraceJson))
                    .stream().map(AiTraderDecision::getId).collect(Collectors.toSet());
            page.forEach(d -> d.setHasTrace(withTrace.contains(d.getId())));
        }
        return page;
    }

    /** 一条决策的过程轨迹（只带 id/traderId/traceJson）；没有轨迹或行不存在=null */
    public AiTraderDecision trace(long decisionId) {
        return decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getId, AiTraderDecision::getTraderId, AiTraderDecision::getTraceJson)
                .eq(AiTraderDecision::getId, decisionId)
                .isNotNull(AiTraderDecision::getTraceJson));
    }

    /**
     * 决策 token 合计，三个参数的语义与 {@link #decisions} 一致：round 缺省=当前局，[from, to) 是 wakeTime 区间。
     * 页面翻到哪天就统计哪天，切到哪局就统计哪局。
     * <p>整段都没有 usage（BYOK 网关不一定回）时 SUM 本身就是 null，原样返回让前端显示"—"，不补 0。
     */
    public Long sumTokens(long traderId, Integer round, Long from, Long to) {
        AiTrader t = traderMapper.selectById(traderId);
        if (t == null) {
            return null;
        }
        QueryWrapper<AiTraderDecision> q = new QueryWrapper<AiTraderDecision>()
                .select("SUM(total_tokens) AS total")
                .eq("trader_id", traderId)
                .eq("round_no", round != null ? round : t.getRoundNo());
        if (from != null) {
            q.ge("wake_time", from);
        }
        if (to != null) {
            q.lt("wake_time", to);
        }
        List<Map<String, Object>> rows = decisionMapper.selectMaps(q);
        // SUM 无行可加时回一行、列值 NULL，MyBatis 把整行全 null 的行映射成 null 元素，首行得先判空
        Map<String, Object> first = rows.isEmpty() ? null : rows.getFirst();
        // PG 的 SUM(bigint) 回 numeric，JDBC 给的是 BigDecimal，按 Number 收
        Object v = first == null ? null : first.get("total");
        return v instanceof Number n ? n.longValue() : null;
    }

    /**
     * 最近一条写了 memory 的 REVIEW 行的 wakeTime，没有=null。
     * 以 memoryAfter 非空为准（复盘行落了、后面写记忆那步没成的，memory 没动）。
     * 不按局过滤：memory 能带入新局，"最近一次复盘"也就跨局看。
     */
    public Long latestReviewTime(long traderId) {
        AiTraderDecision d = decisionMapper.selectOne(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getWakeTime)
                .eq(AiTraderDecision::getTraderId, traderId)
                .eq(AiTraderDecision::getKind, AiTraderDecision.KIND_REVIEW)
                .eq(AiTraderDecision::getStatus, AiTraderDecision.STATUS_OK)
                .isNotNull(AiTraderDecision::getMemoryAfter)
                .orderByDesc(AiTraderDecision::getWakeTime)
                .last("LIMIT 1"));
        return d == null ? null : d.getWakeTime();
    }

    /** 把计划各档盖上 sim 订单的最新状态，只改传进来的这几份，不写库；pending 是刚查到的挂单，撤单原因用主人的语言 */
    public void overlayEntries(AiTrader t, List<AiTraderPlan> plans, List<FuturesOrderResponse> pending) {
        planStore.overlayEntries(plans,
                pending.stream().map(FuturesOrderResponse::getOrderId).collect(Collectors.toSet()),
                t.getSimUserId(), langResolver.of(t.getUserId()));
    }

    /**
     * 净值曲线：(落库时刻, equity) 按落库先后；权益是落库前取的。round 缺省=当前局。
     * 看的是当前局、暂停时还留着仓位或挂单的，末尾补一个现在的点（见 {@link #pausedEquity}），这一点不落库
     */
    public List<AiTraderDecision> equityCurve(AiTrader t, Integer round) {
        List<AiTraderDecision> rows = decisionMapper.selectList(new LambdaQueryWrapper<AiTraderDecision>()
                .select(AiTraderDecision::getCreatedAt, AiTraderDecision::getEquity)
                .eq(AiTraderDecision::getTraderId, t.getId())
                .eq(AiTraderDecision::getRoundNo, round != null ? round : t.getRoundNo())
                .isNotNull(AiTraderDecision::getEquity)
                .orderByAsc(AiTraderDecision::getCreatedAt));
        BigDecimal paused = round == null || round.equals(t.getRoundNo()) ? pausedEquity(t) : null;
        if (paused == null) {
            return rows;
        }
        AiTraderDecision now = new AiTraderDecision();
        now.setCreatedAt(LocalDateTime.now());
        now.setEquity(paused);
        List<AiTraderDecision> out = new ArrayList<>(rows);
        out.add(now);
        return out;
    }

    private String validate(UpsertReq req) {
        if (req.name() == null || req.name().isBlank() || req.name().length() > 32) {
            return messages.get("trader.config.nameRequired");
        }
        if (req.intervalCode() == null || !WakeIntervals.CODES.contains(req.intervalCode())) {
            return messages.get("trader.config.badInterval");
        }
        WakeWindow window;
        try {
            window = WakeWindow.parse(req.wakeWindow());
        } catch (IllegalArgumentException e) {
            // parse 抛的是词表 key（见 WakeWindow.parse），成文在这一处
            return messages.get(e.getMessage());
        }
        // 4h 档选 21:00-23:00 这种时段里一根本档K线都不收盘 = 永远不醒，拦在入口
        if (window != null) {
            long intervalMs = WakeIntervals.MS.get(req.intervalCode());
            if (window.nextBoundaryFrom(WakeIntervals.align(System.currentTimeMillis(), intervalMs), intervalMs) < 0) {
                return messages.get("trader.config.windowNeverWakes", Map.of("interval", req.intervalCode()));
            }
        }
        String spec = validateSpec(req);
        if (spec != null) {
            return spec;
        }
        List<String> whitelist = binanceProperties.getAllCryptoSymbols();
        Set<String> symbols = parseSymbols(req.symbols());
        if (symbols.isEmpty()) {
            return messages.get("trader.config.symbolRequired");
        }
        // 存量 4~5 币的 trader 不动，下次改配置才被要求裁到 3
        if (symbols.size() > MAX_SYMBOLS) {
            return messages.get("trader.config.tooManySymbols", Map.of("max", MAX_SYMBOLS));
        }
        if (!new HashSet<>(whitelist).containsAll(symbols)) {
            return messages.get("trader.config.symbolNotAllowed", Map.of("whitelist", whitelist));
        }
        if (req.customPrompt() != null && req.customPrompt().length() > MAX_CUSTOM_PROMPT) {
            return messages.get("trader.config.promptTooLong");
        }
        return null;
    }

    /**
     * 仓位规格校验：区间本身要成立，边界不能离谱。
     * 杠杆上界只卡到 125——实际可用还受 sim 按名义价值分档限制，超档由 sim 拒并把原因回传给模型，
     * 这里不重复实现一套分档表（agent 进程读不到 sim 的 bracket registry）。
     */
    private String validateSpec(UpsertReq req) {
        int lmin = req.leverageMin() == null ? TraderRiskConfig.DEF_LEV_MIN : req.leverageMin();
        int lmax = req.leverageMax() == null ? TraderRiskConfig.DEF_LEV_MAX : req.leverageMax();
        if (lmin < 1 || lmax > TraderRiskConfig.LEVERAGE_HARD_MAX) {
            return messages.get("trader.config.leverageRange", Map.of("max", TraderRiskConfig.LEVERAGE_HARD_MAX));
        }
        if (lmin > lmax) {
            return messages.get("trader.config.leverageInverted");
        }
        BigDecimal mmax = req.marginPctMax() == null ? TraderRiskConfig.DEF_MARGIN_MAX : req.marginPctMax();
        if (mmax.compareTo(TraderRiskConfig.MARGIN_PCT_HARD_MIN) < 0
                || mmax.compareTo(TraderRiskConfig.MARGIN_PCT_HARD_MAX) > 0) {
            return messages.get("trader.config.marginRange");
        }
        // 双开天然要占两个仓位，单仓模式下勾它是自相矛盾的配置，直接拦在入口
        if (Boolean.FALSE.equals(req.allowMultiPosition()) && Boolean.TRUE.equals(req.allowHedge())) {
            return messages.get("trader.config.hedgeNeedsTwoSlots");
        }
        // 警报阈值只能调高：系数<1 等于把每币基准（平台下限）调低
        if (req.alertThresholdMult() != null && req.alertThresholdMult().compareTo(BigDecimal.ONE) < 0) {
            return messages.get("trader.config.alertMultTooLow");
        }
        if (req.equityDropPct() != null && (req.equityDropPct().compareTo(EQUITY_DROP_PCT_MIN) < 0
                || req.equityDropPct().compareTo(EQUITY_DROP_PCT_MAX) > 0)) {
            return messages.get("trader.config.equityDropRange",
                    Map.of("min", EQUITY_DROP_PCT_MIN, "max", EQUITY_DROP_PCT_MAX));
        }
        return null;
    }

    /** @param model 这次保存选定的模型 */
    private static void applyConfig(AiTrader t, UpsertReq req, ModelChoice model) {
        t.setName(req.name().trim());
        t.setAgyModel(model.agyModel());
        // 显式选的存 id，跟随默认存 null；用 agy 跑的不收这一项
        t.setLlmEndpointId(model.agyModel() == null ? req.llmEndpointId() : null);
        t.setSymbols(String.join(",", parseSymbols(req.symbols())));
        t.setIntervalCode(req.intervalCode());
        t.setCustomPrompt(req.customPrompt());
        t.setLeverageMin(req.leverageMin() == null ? TraderRiskConfig.DEF_LEV_MIN : req.leverageMin());
        t.setLeverageMax(req.leverageMax() == null ? TraderRiskConfig.DEF_LEV_MAX : req.leverageMax());
        t.setMarginPctMax(req.marginPctMax() == null ? TraderRiskConfig.DEF_MARGIN_MAX : req.marginPctMax());
        t.setAllowMultiPosition(!Boolean.FALSE.equals(req.allowMultiPosition()));
        // 单仓+双开这个自相矛盾的组合，validateSpec 已经在入口拒掉了，这里不必再判一次
        t.setAllowHedge(Boolean.TRUE.equals(req.allowHedge()));
        t.setAlertEnabled(!Boolean.FALSE.equals(req.alertEnabled()));
        t.setAlertThresholdMult(req.alertThresholdMult() == null ? BigDecimal.ONE : req.alertThresholdMult());
        t.setEquityDropPct(req.equityDropPct());
        t.setReviewEnabled(!Boolean.FALSE.equals(req.reviewEnabled()));
        t.setLearnedRestrictionHold(Boolean.TRUE.equals(req.learnedRestrictionHold()));
        // 端点没开联网搜索的，这个开关开不了；用 agy 跑的搜索是 agy 自带的，只看主人开没开
        t.setWebSearchEnabled(Boolean.TRUE.equals(req.webSearchEnabled())
                && (model.agyModel() != null || LlmEndpointService.searches(model.endpoint())));
        // 存归一化文本（validate 已 parse 过），全天存 null
        WakeWindow window = WakeWindow.parse(req.wakeWindow());
        t.setWakeWindow(window == null ? null : window.text());
    }

    private static Set<String> parseSymbols(String symbols) {
        if (symbols == null || symbols.isBlank()) {
            return Set.of();
        }
        return new HashSet<>(Arrays.stream(symbols.split(","))
                .map(s -> s.trim().toUpperCase()).filter(s -> !s.isEmpty()).toList());
    }

    /** 名下别的 trader 有没有叫这个名字的：去首尾空格、不分大小写；selfId 是改配置时它自己，创建传 null */
    private static boolean nameTaken(List<AiTrader> mine, String name, Long selfId) {
        String n = name.trim();
        return mine.stream().anyMatch(t -> !t.getId().equals(selfId) && t.getName().equalsIgnoreCase(n));
    }

    /** sim 子账户名：按 trader 和局号 */
    private static String accountName(long traderId, int round) {
        return "ai_trader_t" + traderId + "_r" + round;
    }
}
