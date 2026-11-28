package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * follower-risk v22 (chart-line plan 2026-11-28, decisions accepted 28 Nov 2026): v21 with chart-line choosable for LIVE,
 * a 1-lot chart-line ceiling for DRY_RUN and LIVE entries (D3) and a Rs 10,000 chart-line loss sub-limit (D5). Phase L2
 * enforces both (FollowerSimulator), so the file loads; it is still on no account.
 */
class FollowerRiskV22Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v22IsV21WithChartLineAndItsTwoLimits() {
        FollowerRisk before = load("v21"), after = load("v22");
        assertThat(after.version()).isEqualTo("follower-risk-v22");
        Set<String> added = new HashSet<>(after.live().strategies());
        added.removeAll(before.live().strategies());
        assertThat(added).containsExactly("chart-line");
        assertThat(after.live().defaults()).isEqualTo(before.live().defaults());
        assertThat(after.strategyLimits().maxLotsFor("chart-line")).isEqualTo(1);
        assertThat(after.strategyLimits().maxLotsFor("ma-cross")).isNull();
        assertThat(after.strategyLimits().dailyLossFor("chart-line")).isEqualTo(10_000);
        assertThat(after.strategyLimits().dailyLossFor("ma-cross")).isNaN();
        assertThat(before.strategyLimits()).isEqualTo(FollowerRisk.StrategyLimits.NONE);
        // everything else is v21's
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
    }

    /** A typing mistake in either limit is refused rather than traded. */
    @Test
    void aBadStrategyLimitIsRefused(@TempDir Path dir) throws Exception {
        String v22 = Files.readString(Path.of("..", "config", "risk", "follower-risk.v22.yaml"));
        Path file = dir.resolve("follower-risk.v22.yaml");
        Files.writeString(file, v22.replace("  max_lots:                            # v22 (D3): a per-strategy lot ceiling "
                + "on top of the scaled size\n    chart-line: 1", "  max_lots:\n    chart-line: 0"));
        assertThatThrownBy(() -> FollowerRisk.load(file)).hasMessageContaining("live.max_lots.chart-line must be 1 or more");
        Files.writeString(file, v22.replace("    chart-line: 10000", "    chart-line: -5"));
        assertThatThrownBy(() -> FollowerRisk.load(file)).hasMessageContaining("capital.strategy_daily_loss.chart-line");
        Files.writeString(file, v22.replace("    chart-line: 1\n", "    chart-line: 1.5\n"));
        assertThatThrownBy(() -> FollowerRisk.load(file)).hasMessageContaining("whole lots");
    }
}
