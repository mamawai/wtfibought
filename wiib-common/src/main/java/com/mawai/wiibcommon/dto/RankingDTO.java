package com.mawai.wiibcommon.dto;

import lombok.Data;
import java.io.Serializable;
import java.math.BigDecimal;

@Data
public class RankingDTO implements Serializable {
    private Integer rank;
    private Long userId;
    private String username;
    private String avatar;
    private BigDecimal totalAssets;
    private BigDecimal profitPct;
    /** 交易盈利 = 合约净盈亏 + 现货净盈亏 + 已下线功能的净盈亏 */
    private BigDecimal tradingProfit;
    /** 现金（可用 + 冻结），总资产里没进仓位的那部分 */
    private BigDecimal balanceWallet;
}
