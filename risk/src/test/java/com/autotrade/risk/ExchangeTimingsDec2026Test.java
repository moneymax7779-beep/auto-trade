package com.autotrade.risk;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.LocalTime;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;

/**
 * Drafts paper-risk v79 and signal-source v5 (8 Dec 2026, docs/EXCHANGE-TIMINGS-DEC-2026.md). From 7 Dec 2026, expiring
 * index contracts stop trading at 15:30, so the square-off moves from 15:36 to 15:25 and the 15:20-15:30 CAS entry window
 * goes. Nothing else in either file changes.
 */
class ExchangeTimingsDec2026Test {

    private static RiskLimits load(String file) {
        return RiskLimits.from(ThresholdConfig.load(Path.of("..", "config", "risk", file)));
    }

    private static final LocalTime EXPIRING_INDEX_CLOSE = LocalTime.of(15, 30);

    @Test
    void theSquareOffLandsBeforeExpiringIndexContractsStop() {
        for (String file : new String[] {"paper-risk.v79.yaml", "signal-source.v5.yaml"}) {
            RiskLimits limits = load(file);
            assertThat(limits.squareOffAt()).as(file).isEqualTo(LocalTime.of(15, 25)).isBefore(EXPIRING_INDEX_CLOSE);
            assertThat(limits.squareOffAt()).as(file + ": after every strategy's flat_by").isAfter(LocalTime.of(15, 15));
        }
        assertThat(load("paper-risk.v78.yaml").squareOffAt()).as("v78, the live file: after the stop")
                .isEqualTo(LocalTime.of(15, 36)).isAfter(EXPIRING_INDEX_CLOSE);
    }

    @Test
    void noEntryPassesTheTimeGateAfterTheCutOff() {
        for (String file : new String[] {"paper-risk.v79.yaml", "signal-source.v5.yaml"}) {
            RiskLimits limits = load(file);
            for (LocalTime t : new LocalTime[] {LocalTime.of(15, 20), LocalTime.of(15, 25), LocalTime.of(15, 29)}) {
                assertThat(limits.inCasEntryWindow(t)).as(file + " " + t).isFalse();
            }
        }
        assertThat(load("paper-risk.v78.yaml").inCasEntryWindow(LocalTime.of(15, 25))).as("v78 still opens it").isTrue();
    }

    @Test
    void theSquareOffFiresAtTheNewTime() {
        RiskEngine engine = new RiskEngine(load("paper-risk.v79.yaml"), new KillSwitch((scope, e) -> { }));
        assertThat(engine.squareOffDue(LocalTime.of(15, 24, 59))).isFalse();
        assertThat(engine.squareOffDue(LocalTime.of(15, 25))).isTrue();
    }

    @Test
    void everythingElseIsTheLiveFiles() {
        RiskLimits v79 = load("paper-risk.v79.yaml"), v78 = load("paper-risk.v78.yaml");
        RiskLimits v5 = load("signal-source.v5.yaml"), v4 = load("signal-source.v4.yaml");
        assertThat(v79.noNewEntriesAfter()).isEqualTo(v78.noNewEntriesAfter()).isEqualTo(LocalTime.of(15, 0));
        assertThat(v5.noNewEntriesAfter()).isEqualTo(v4.noNewEntriesAfter());
        assertThat(v79.capital()).isEqualTo(v78.capital());
        assertThat(v79.maxOpenPositions()).isEqualTo(v78.maxOpenPositions());
        assertThat(v5.entryFillsAtDecision()).isEqualTo(v4.entryFillsAtDecision());
        // Only the time section and the version differ: the same file with those lines normalised hashes the same.
        assertThat(normalised("paper-risk.v79.yaml")).isEqualTo(normalised("paper-risk.v78.yaml"));
        assertThat(normalised("signal-source.v5.yaml")).isEqualTo(normalised("signal-source.v4.yaml"));
    }

    /** The file's YAML lines without comments, the version line and the two changed time keys. */
    private static java.util.List<String> normalised(String file) {
        try {
            return java.nio.file.Files.readAllLines(Path.of("..", "config", "risk", file)).stream()
                    .map(line -> line.replaceAll("\\s+#.*$", "").stripTrailing())
                    .filter(line -> !line.isBlank() && !line.stripLeading().startsWith("#"))
                    .filter(line -> !line.startsWith("version:"))
                    .filter(line -> !line.contains("square_off_at:") && !line.contains("cas_entry_window:"))
                    .toList();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }
}
