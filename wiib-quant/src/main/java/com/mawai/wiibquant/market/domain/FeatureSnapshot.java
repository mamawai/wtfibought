package com.mawai.wiibquant.market.domain;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public record FeatureSnapshot(
        String symbol,
        LocalDateTime snapshotTime,
        BigDecimal lastPrice,

        // 多周期技术指标: timeframe → indicatorName → value
        Map<String, Map<String, Object>> indicatorsByTimeframe,
        // 多周期价格变化: label → pct
        Map<String, BigDecimal> priceChanges,

        // 恐惧贪婪指数: 0=极度恐惧, 100=极度贪婪；没取到为 null
        Integer fearGreedIndex,

        // 决策周期的 ATR14
        BigDecimal atr,

        // 期权隐含波动率（Deribit）。DVOL、ATM IV 不会真是 0，0=无数据；偏斜和期限斜率可以真是 0，无数据是 null
        double dvolIndex,
        double dvol24hAgo,
        double atmIv,
        Double ivSkew25d,
        Double ivTermSlope,

        // 数据质量
        List<String> qualityFlags
) {
    public FeatureSnapshot {
        indicatorsByTimeframe = indicatorsByTimeframe == null ? Map.of() : Map.copyOf(indicatorsByTimeframe);
        priceChanges = priceChanges == null ? Map.of() : Map.copyOf(priceChanges);
        qualityFlags = qualityFlags == null ? List.of() : List.copyOf(qualityFlags);
    }

    /** @param noData 无数据时的占位文案——调用方按自己的语言/口径给（工具 JSON 给英文，深研判跟产出语言） */
    public String toIvSummary(String noData) {
        // 缺哪段就不出哪段：SOL/XRP 没有 DVOL，写成 DVOL=0.0 会被当成读数
        StringBuilder summary = new StringBuilder();
        if (dvolIndex > 0) summary.append("DVOL=%.1f".formatted(dvolIndex));
        if (atmIv > 0) summary.append(" ATM_IV=%.1f".formatted(atmIv));
        if (ivSkew25d != null) summary.append(" 25d_skew=%.2f".formatted(ivSkew25d));
        if (ivTermSlope != null) summary.append(" term_slope=%.2f".formatted(ivTermSlope));
        return summary.isEmpty() ? noData : summary.toString().trim();
    }
}
