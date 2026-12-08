package com.autotrade.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.LocalTime;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;

/** 8 Dec 2026 (user: "allow entries - till 3.00PM from 2.45PM"): paper-risk v78 and signal-source v4 take entries until 15:00. */
class EntryCutoffTest {

    private static RiskLimits load(String file) {
        return RiskLimits.from(ThresholdConfig.load(Path.of("..", "config", "risk", file)));
    }

    @Test
    void theLiveFilesTakeEntriesUntilThree() {
        RiskLimits v78 = load("paper-risk.v78.yaml"), v74 = load("paper-risk.v74.yaml");
        RiskLimits v4 = load("signal-source.v4.yaml"), v3 = load("signal-source.v3.yaml");
        assertThat(v74.noNewEntriesAfter()).isEqualTo(LocalTime.of(14, 45));
        assertThat(v78.noNewEntriesAfter()).isEqualTo(LocalTime.of(15, 0));
        assertThat(v3.noNewEntriesAfter()).isEqualTo(LocalTime.of(14, 45));
        assertThat(v4.noNewEntriesAfter()).isEqualTo(LocalTime.of(15, 0));
        assertThat(v78.squareOffAt()).isEqualTo(v74.squareOffAt());
        assertThat(v78.capital()).isEqualTo(v74.capital());
        assertThat(v78.maxOpenPositions()).isEqualTo(v74.maxOpenPositions());
        assertThat(v4.entryFillsAtDecision()).as("v3's decision fills kept").isTrue();
        assertThat(v4.squareOffAt()).isEqualTo(v3.squareOffAt());
    }
}
