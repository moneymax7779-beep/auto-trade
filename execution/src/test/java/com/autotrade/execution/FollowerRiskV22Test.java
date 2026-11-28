package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.autotrade.config.ThresholdConfig;

/**
 * follower-risk v22 (DRAFT, chart-line plan phase L0, decisions accepted 28 Nov 2026): v21 with chart-line choosable for
 * LIVE, a 1-lot chart-line ceiling and a Rs 10,000 chart-line loss sub-limit. Refused by the loader until phase L2
 * enforces the two limits, so it cannot be put on an account with them silently off.
 */
class FollowerRiskV22Test {

    private static final Path V21 = Path.of("..", "config", "risk", "follower-risk.v21.yaml");
    private static final Path V22 = Path.of("..", "config", "risk", "follower-risk.v22.yaml");

    @Test
    void v22IsRefusedUntilItsLimitsAreEnforced() {
        assertThatThrownBy(() -> FollowerRisk.load(V22)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("is not enforced yet");
        assertThat(FollowerRisk.load(V21).version()).isEqualTo("follower-risk-v21");
    }

    @Test
    void v22IsV21WithChartLineAndItsTwoLimits() {
        ThresholdConfig before = ThresholdConfig.load(V21), after = ThresholdConfig.load(V22);
        assertThat(after.version()).isEqualTo("follower-risk-v22");
        assertThat(after.getNumberMap("live.max_lots")).isEqualTo(Map.of("chart-line", 1.0));
        assertThat(after.getNumberMap("capital.strategy_daily_loss")).isEqualTo(Map.of("chart-line", 10000.0));
        @SuppressWarnings("unchecked")
        List<String> added = new ArrayList<>((List<String>) after.get("live.strategies"));
        added.removeAll((List<?>) before.get("live.strategies"));
        assertThat(added).containsExactly("chart-line");
        assertThat(after.get("live.default_strategies")).isEqualTo(before.get("live.default_strategies"));

        // everything else is v21's, key for key
        Map<String, Object> rest = new java.util.TreeMap<>(after.tree());
        rest.put("version", before.version());
        @SuppressWarnings("unchecked")
        Map<String, Object> capital = new java.util.TreeMap<>((Map<String, Object>) rest.get("capital"));
        capital.remove("strategy_daily_loss");
        rest.put("capital", capital);
        @SuppressWarnings("unchecked")
        Map<String, Object> live = new java.util.TreeMap<>((Map<String, Object>) rest.get("live"));
        live.remove("max_lots");
        live.put("strategies", before.get("live.strategies"));
        rest.put("live", live);
        assertThat(rest).isEqualTo(new java.util.TreeMap<>(before.tree()));
    }

    /** The guard is about the keys, not the file: any risk file carrying one is refused. */
    @Test
    void anyFileWithANotYetEnforcedKeyIsRefused(@TempDir Path dir) throws Exception {
        String v21 = Files.readString(V21);
        Path file = dir.resolve("follower-risk.v21.yaml");
        Files.writeString(file, v21 + "  max_lots:\n    ma-cross: 2\n");
        assertThatThrownBy(() -> FollowerRisk.load(file)).hasMessageContaining("live.max_lots is not enforced yet");
    }
}
