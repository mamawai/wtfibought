package com.mawai.wiibsim.config;

import com.mawai.wiibcommon.enums.ErrorCode;
import com.mawai.wiibcommon.exception.BizException;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 档位：表里的币照表；表外的抛未配置。
 */
class FuturesLeverageBracketRegistryTest {

    private final FuturesLeverageBracketRegistry registry = new FuturesLeverageBracketRegistry();

    @Test
    void 表里的币照表() {
        assertThat(registry.getEffectiveMaxLeverage("BTCUSDT", new BigDecimal("1000"))).isEqualTo(150);
        assertThat(registry.getAllBrackets()).hasSize(22);
    }

    @Test
    void 每张表_首档从0起_档位首尾相接_杠杆逐档不升_MMR逐档不降_速算数自洽() {
        registry.getAllBrackets().forEach((symbol, list) -> {
            var first = list.get(0);
            assertThat(first.notionalFloor()).as(symbol + " 首档下界").isEqualByComparingTo("0");
            assertThat(first.maintAmount()).as(symbol + " 首档速算数").isEqualByComparingTo("0");
            for (int i = 1; i < list.size(); i++) {
                var prev = list.get(i - 1);
                var cur = list.get(i);
                String at = symbol + " 档" + cur.tier();
                assertThat(cur.notionalFloor()).as(at).isEqualByComparingTo(prev.notionalCap());
                assertThat(cur.maxLeverage()).as(at).isLessThanOrEqualTo(prev.maxLeverage());
                assertThat(cur.mmr()).as(at).isGreaterThanOrEqualTo(prev.mmr());
                // 速算数 = 上一档速算数 + 本档下界 × (本档 MMR − 上一档 MMR)
                BigDecimal expect = prev.maintAmount().add(cur.notionalFloor().multiply(cur.mmr().subtract(prev.mmr())));
                assertThat(cur.maintAmount()).as(at).isEqualByComparingTo(expect);
            }
        });
    }

    @Test
    void 表外的币_抛未配置() {
        assertThat(registry.getBrackets("PEPEUSDT")).isNull();
        assertThatThrownBy(() -> registry.getEffectiveMaxLeverage("PEPEUSDT", BigDecimal.TEN))
                .isInstanceOf(BizException.class)
                .extracting("code").isEqualTo(ErrorCode.FUTURES_SYMBOL_NOT_CONFIGURED.getCode());
        assertThatThrownBy(() -> registry.calcMaintenanceMargin("PEPEUSDT", BigDecimal.TEN))
                .isInstanceOf(BizException.class)
                .extracting("code").isEqualTo(ErrorCode.FUTURES_SYMBOL_NOT_CONFIGURED.getCode());
    }
}
