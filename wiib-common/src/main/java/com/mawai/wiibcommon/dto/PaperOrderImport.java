package com.mawai.wiibcommon.dto;

import java.math.BigDecimal;

/**
 * 把一张老影子单导进来接着实时跟。数量由 sim 给名义数量（第一档那么小），钱不算；
 * 成交以来的资金费 sim 按币安结算记录补算到现在（或结束时刻）。
 *
 * @param status     PENDING（限价还没成交）或 OPEN（已成交）
 * @param entryPrice 已成交的入场价；PENDING 为空
 * @param filledAtMs 已成交的时刻；PENDING 为空
 * @param fromMs     老算法已经算到的时刻，从这里往后用 1m K 线补
 */
public record PaperOrderImport(String clientKey, String symbol, String side, BigDecimal limitPrice,
                               BigDecimal stopPrice, BigDecimal targetPrice, long createdAtMs, long expireAtMs,
                               String status, BigDecimal entryPrice, Long filledAtMs, long fromMs) {
}
