package com.mawai.wiibsim.service;

import java.math.BigDecimal;
import java.time.LocalDate;

public interface MarginAccountService {

    void addLoanPrincipal(Long userId, BigDecimal principalDelta);

    void applyCashInflow(Long userId, BigDecimal amount, String reason);

    void accrueDailyInterest(LocalDate today);
}

