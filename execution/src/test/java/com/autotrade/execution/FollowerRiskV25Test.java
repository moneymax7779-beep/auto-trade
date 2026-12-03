package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** follower-risk v25 (4 Dec 2026): v24 with sweep-reclaim choosable for LIVE and low priority in the pool, nothing else. */
class FollowerRiskV25Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v25IsV24WithSweepReclaim() {
        FollowerRisk before = load("v24"), after = load("v25");
        assertThat(after.version()).isEqualTo("follower-risk-v25");
        Set<String> added = new HashSet<>(after.live().strategies());
        added.removeAll(before.live().strategies());
        assertThat(added).containsExactly("sweep-reclaim");
        Set<String> removed = new HashSet<>(before.live().strategies());
        removed.removeAll(after.live().strategies());
        assertThat(removed).isEmpty();
        assertThat(after.live().defaults()).as("in no default list: LIVE only where the owner ticks it")
                .isEqualTo(before.live().defaults()).doesNotContain("sweep-reclaim");
        assertThat(after.live().maxLotsPerOrder()).isEqualTo(before.live().maxLotsPerOrder());
        assertThat(after.live().maxOpenPositions()).isEqualTo(before.live().maxOpenPositions());
        assertThat(after.pool().lowPriority()).isEqualTo(Set.of("session-break-retest", "oi-burst-cross@obc-v31lvoirhe",
                "sweep-reclaim"));
        assertThat(after.pool().belowEquity()).isEqualTo(before.pool().belowEquity());
        assertThat(after.pool().maxRiskPct()).isEqualTo(before.pool().maxRiskPct());
        assertThat(after.pool().maxOpen()).isEqualTo(before.pool().maxOpen());
        assertThat(after.pool().lowPriorityFreePct()).isEqualTo(before.pool().lowPriorityFreePct());
        assertThat(after.stopRiskCountsRealised()).isEqualTo(before.stopRiskCountsRealised());
        assertThat(after.maxStopRiskPct()).isEqualTo(before.maxStopRiskPct());
        assertThat(after.limits()).isEqualTo(before.limits());
        assertThat(after.dailyLossCountsOpen()).isEqualTo(before.dailyLossCountsOpen());
        assertThat(after.orders()).isEqualTo(before.orders());
        assertThat(after.maxOpenPositions()).isEqualTo(before.maxOpenPositions());
        assertThat(after.maxLotsPerUnderlying()).isEqualTo(before.maxLotsPerUnderlying());
        assertThat(after.combined()).isEqualTo(before.combined());
        assertThat(after.fillLiveAllocation()).isEqualTo(before.fillLiveAllocation());
        assertThat(after.paperFill()).isEqualTo(before.paperFill());
        assertThat(after.strategyLimits()).isEqualTo(before.strategyLimits());
    }
}
