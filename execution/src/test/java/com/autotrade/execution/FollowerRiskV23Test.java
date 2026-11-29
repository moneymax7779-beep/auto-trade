package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** follower-risk v23 (user 29 Nov 2026): v21 with session-break-retest choosable for LIVE, nothing else. */
class FollowerRiskV23Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v23IsV21WithSessionBreakRetest() {
        FollowerRisk before = load("v21"), after = load("v23");
        assertThat(after.version()).isEqualTo("follower-risk-v23");
        Set<String> added = new HashSet<>(after.live().strategies());
        added.removeAll(before.live().strategies());
        assertThat(added).containsExactly("session-break-retest");
        Set<String> removed = new HashSet<>(before.live().strategies());
        removed.removeAll(after.live().strategies());
        assertThat(removed).isEmpty();
        assertThat(after.live().defaults()).isEqualTo(before.live().defaults());
        assertThat(after.live().maxLotsPerOrder()).isEqualTo(before.live().maxLotsPerOrder());
        assertThat(after.live().maxOpenPositions()).isEqualTo(before.live().maxOpenPositions());
        assertThat(after.stopRiskCountsRealised()).isEqualTo(before.stopRiskCountsRealised());
        assertThat(after.maxStopRiskPct()).isEqualTo(before.maxStopRiskPct());
        assertThat(after.limits()).isEqualTo(before.limits());
        assertThat(after.dailyLossCountsOpen()).isEqualTo(before.dailyLossCountsOpen());
        assertThat(after.orders()).isEqualTo(before.orders());
        assertThat(after.maxLotsPerUnderlying()).isEqualTo(before.maxLotsPerUnderlying());
        assertThat(after.combined()).isEqualTo(before.combined());
        assertThat(after.fillLiveAllocation()).isEqualTo(before.fillLiveAllocation());
        assertThat(after.paperFill()).isEqualTo(before.paperFill());
    }
}
