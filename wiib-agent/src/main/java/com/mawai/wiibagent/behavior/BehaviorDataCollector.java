package com.mawai.wiibagent.behavior;

import com.mawai.wiibagent.i18n.LangScope;
import com.mawai.wiibquant.external.sim.SimInternalClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import static com.mawai.wiibagent.behavior.BehaviorWords.BEHAVIOR;

/**
 * 行为分析的数据采集：并发拉 sim 的 7 个 {@code /internal/behavior} 端点（{@link SimInternalClient}），
 * quant 与 sim 编译解耦。
 * <p>这 7 段是固定的——每个端点的入参只有 userId、路径写死，模型在"查什么"上没有决策空间，
 * 所以不做成 @Tool 让它一轮轮来要，分析前一次性拉齐（见 {@link BehaviorAnalysisWorkflow}）。
 * <p>老 GBM 股市/期权已下线，bStock 代币化美股为现役维度。
 */
@Component
@RequiredArgsConstructor
public class BehaviorDataCollector {

    /** 端点名，和这段数据在 prompt 里的标题；先后即 prompt 段序 */
    @RequiredArgsConstructor
    public enum Endpoint {
        USER_PROFILE("user-profile", BEHAVIOR::sectionUserProfile),
        PORTFOLIO_SUMMARY("portfolio-summary", BEHAVIOR::sectionPortfolioSummary),
        ASSET_SNAPSHOTS("asset-snapshots", BEHAVIOR::sectionAssetSnapshots),
        CRYPTO_STATS("crypto-stats", BEHAVIOR::sectionCryptoStats),
        BSTOCK_STATS("bstock-stats", BEHAVIOR::sectionBstockStats),
        FUTURES_STATS("futures-stats", BEHAVIOR::sectionFuturesStats),
        PREDICTION_STATS("prediction-stats", BEHAVIOR::sectionPredictionStats);

        private final String path;
        private final Supplier<String> title;

        public String title() {
            return title.get();
        }
    }

    /** 采集到的一段：json 可能是错误 JSON，见 {@link #collect} */
    public record Section(Endpoint endpoint, String json) {
    }

    /**
     * 采集进度回调：只报数，拼字的活归 {@link BehaviorAnalysisWorkflow}。
     * <p>会被多个线程回调，实现方自己保证线程安全。
     */
    public interface ProgressSink {
        void onCollected(int done, int total);
    }

    private final SimInternalClient simClient;

    /**
     * 并发拉齐全部 7 段。单段失败不抛——{@link SimInternalClient#getJson} 失败返回错误 JSON，
     * 这里原样带走：一个端点挂了只该让模型知道这块没有数据，不该整份报告作废。
     * <p>7 个都是纯阻塞 HTTP（连接 1s / 读 5s），虚拟线程直接一段一根，总耗时按最慢的那段算。
     */
    public List<Section> collect(long userId, ProgressSink onProgress) {
        AtomicInteger done = new AtomicInteger();
        // 进度文案就在这些线程上取，语言要跟过去
        try (ExecutorService pool = Executors.newThreadPerTaskExecutor(LangScope.THREADS)) {
            List<CompletableFuture<Section>> tasks = Arrays.stream(Endpoint.values())
                    .map(endpoint -> CompletableFuture.supplyAsync(
                            () -> fetch(userId, endpoint, done, onProgress), pool))
                    .toList();
            // 按提交顺序 join：prompt 里的段序恒等于 Endpoint 的先后，不随网络快慢抖动
            return tasks.stream().map(CompletableFuture::join).toList();
        }
    }

    private Section fetch(long userId, Endpoint endpoint, AtomicInteger done, ProgressSink onProgress) {
        String json = simClient.getJson("/internal/behavior/" + userId + "/" + endpoint.path);
        onProgress.onCollected(done.incrementAndGet(), Endpoint.values().length);
        return new Section(endpoint, json);
    }
}
