package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/**
 * follower-risk v32 (user 9 Dec 2026: "budget below 1 lac rupees should use the full capital and trade, honoring the stop
 * loss limit, which ever strategy triggers first open that position"): v31 with v28's pool and its 3 % broker funds
 * buffer, nothing else.
 */
class FollowerRiskV32Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v32IsV31WithV28sPool() {
        FollowerRisk v28 = load("v28"), v31 = load("v31"), v32 = load("v32");
        assertThat(v32.version()).isEqualTo("follower-risk-v32");
        assertThat(v32.pool()).isEqualTo(v28.pool());
        assertThat(v32.pool().fitsStop()).isTrue();
        assertThat(v32.pool().maxOpen()).isEqualTo(1);
        assertThat(v32.pool().lowPriority()).isEmpty();
        assertThat(v32.pool().applies(35_000)).isTrue();
        assertThat(v32.pool().applies(100_000)).isTrue();
        assertThat(v32.pool().applies(100_001)).isFalse();
        assertThat(v31.pool()).isNull();
        assertThat(v32.limits().brokerFundsBufferPct()).isEqualTo(3);
        assertThat(v32.limits().dailyLossPct()).isEqualTo(v31.limits().dailyLossPct());
        assertThat(v32.limits().maxPremiumPerTradePct()).isEqualTo(v31.limits().maxPremiumPerTradePct());
        assertThat(v32.limits().maxOpenPremiumPct()).isEqualTo(v31.limits().maxOpenPremiumPct());
        assertThat(v32.live()).isEqualTo(v31.live());
        assertThat(v32.orders()).isEqualTo(v31.orders());
        assertThat(v32.maxOpenPositions()).isEqualTo(v31.maxOpenPositions());
        assertThat(v32.maxLotsPerUnderlying()).isEqualTo(v31.maxLotsPerUnderlying());
        assertThat(v32.trimToLotCap()).isEqualTo(v31.trimToLotCap());
        assertThat(v32.maxStopRiskPct()).isEqualTo(v31.maxStopRiskPct());
        assertThat(v32.stopRiskCountsRealised()).isEqualTo(v31.stopRiskCountsRealised());
        assertThat(v32.dailyLossCountsOpen()).isEqualTo(v31.dailyLossCountsOpen());
        assertThat(v32.fillLiveAllocation()).isEqualTo(v31.fillLiveAllocation());
        assertThat(v32.strategyLimits()).isEqualTo(v31.strategyLimits());
        assertThat(v32.paperFill()).isEqualTo(v31.paperFill());
        assertThat(v32.combined()).isEqualTo(v31.combined());
    }
}
