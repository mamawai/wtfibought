package com.mawai.wiibsim.service;

import com.mawai.wiibcommon.entity.User;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 排行榜的现金 = 可用 + 冻结：漏了冻结，挂着限价单的用户看起来就凭空少一截钱 */
class RankingWalletSplitTest {

    @Test
    void balanceWalletIncludesFrozen() {
        User u = new User();
        u.setBalance(new BigDecimal("8000"));
        u.setFrozenBalance(new BigDecimal("1500"));

        assertEquals(0, new BigDecimal("9500.00").compareTo(RankingService.balanceWalletOf(u)));
    }
}
