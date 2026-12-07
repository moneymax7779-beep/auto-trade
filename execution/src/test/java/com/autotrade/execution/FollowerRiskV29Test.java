package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * follower-risk v29 and v30 (user 7 Dec 2026: "I should be able to place live orders for all traders with line
 * strategy", then "even the manual trade should be eligible for LIVE trade"): v23 and v24, the files the LIVE accounts
 * trade on, each with chart-line and manual choosable for LIVE, the v22 pilot's two chart-line limits (1 lot an entry, D3;
 * a Rs 10,000 day loss, D5) and a Rs 10,000 manual day loss. Nothing else changes.
 */
class FollowerRiskV29Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @ParameterizedTest
    @CsvSource({"v23, v29", "v24, v30"})
    void theNewFileIsItsBaseWithChartLineManualAndTheirLimits(String base, String next) {
        FollowerRisk before = load(base), after = load(next);
        assertThat(after.version()).isEqualTo("follower-risk-" + next);
        Set<String> added = new HashSet<>(after.live().strategies());
        added.removeAll(before.live().strategies());
        assertThat(added).containsExactlyInAnyOrder("chart-line", "manual");
        assertThat(after.live().strategies()).containsAll(before.live().strategies());
        assertThat(after.live().defaults()).isEqualTo(before.live().defaults()).doesNotContain("chart-line", "manual");
        assertThat(after.strategyLimits().maxLotsFor("chart-line")).isEqualTo(1);
        assertThat(after.strategyLimits().maxLotsFor("ma-cross")).isNull();
        assertThat(after.strategyLimits().maxLotsFor("manual")).as("sized by its own 2 % risk").isNull();
        assertThat(after.strategyLimits().dailyLossFor("manual")).isEqualTo(10_000);
        assertThat(after.strategyLimits().dailyLossFor("chart-line")).isEqualTo(10_000);
        assertThat(after.strategyLimits().dailyLossFor("ma-cross")).isNaN();
        assertThat(before.strategyLimits()).isEqualTo(FollowerRisk.StrategyLimits.NONE);
        // everything else is the base file's
        assertThat(after.live().maxLotsPerOrder()).isEqualTo(before.live().maxLotsPerOrder());
        assertThat(after.live().maxOpenPositions()).isEqualTo(before.live().maxOpenPositions());
        assertThat(after.limits()).isEqualTo(before.limits());
        assertThat(after.orders()).isEqualTo(before.orders());
        assertThat(after.maxStopRiskPct()).isEqualTo(before.maxStopRiskPct());
        assertThat(after.stopRiskCountsRealised()).isEqualTo(before.stopRiskCountsRealised());
        assertThat(after.dailyLossCountsOpen()).isEqualTo(before.dailyLossCountsOpen());
        assertThat(after.maxLotsPerUnderlying()).isEqualTo(before.maxLotsPerUnderlying());
        assertThat(after.fillLiveAllocation()).isEqualTo(before.fillLiveAllocation());
        assertThat(after.paperFill()).isEqualTo(before.paperFill());
        assertThat(after.pool()).isEqualTo(before.pool());
    }
}
