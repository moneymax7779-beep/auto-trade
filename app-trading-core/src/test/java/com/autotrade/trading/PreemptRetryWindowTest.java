package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

/**
 * A-476 retry window (PAPER-1, 11 Dec 2026). ma-cross SENSEX ENTER PE was refused for capital on the 10:33:00
 * snapshot, handled at 10:33:00.114 (wall clock). Both oi-burst-cross positions were PREEMPTED and closed by
 * 10:33:01.4. Snapshots come once a minute, so the retry's first chance was the 10:34:00 snapshot. That snapshot is
 * handled a few hundred ms after the grid, past a wall-clock deadline of 10:34:00.114, so the entry was dropped
 * without a retry. The window is counted in snapshot time, so the next snapshot is always inside it.
 */
class PreemptRetryWindowTest {

    private static Instant ist(String time) {
        return Instant.parse("2026-12-11T" + time + "Z").minusSeconds(19_800);   // IST = UTC+05:30
    }

    @Test
    void theNextMinutesSnapshotRetriesTheEntryWhateverItsWallClock() {
        // refused on the 10:33:00 snapshot (handled 10:33:00.114; the wall clock no longer counts)
        Instant until = TradingSession.preemptDeadline(ist("10:33:00"));

        // the 10:34 snapshot retries it however late it is handled (before the fix: 10:34:00.114 wall clock)
        assertThat(TradingSession.preemptExpired(until, ist("10:34:00"))).isFalse();
        // the 10:35 snapshot is past the 60 s window: the entry is dropped, as before
        assertThat(TradingSession.preemptExpired(until, ist("10:35:00"))).isTrue();
    }
}
