package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/**
 * follower-risk v31 (user 8 Dec 2026, after ZERODHA-1's 13:08 wall-break-rider entry at Rs 34 was refused MAX_LOTS):
 * v29 with the lot cap per index 50 -> 150, trimmed instead of refused, and 60 lots a broker order (NIFTY's freeze slice is
 * 54 lots). Nothing else changes, and every older file still refuses over the cap.
 */
class FollowerRiskV31Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v31IsV29WithTheLotCapRaisedAndTrimmed() {
        FollowerRisk before = load("v29"), after = load("v31");
        assertThat(after.version()).isEqualTo("follower-risk-v31");
        assertThat(after.maxLotsPerUnderlying()).isEqualTo(150);
        assertThat(after.trimToLotCap()).isTrue();
        assertThat(after.live().maxLotsPerOrder()).isEqualTo(60);
        assertThat(before.maxLotsPerUnderlying()).isEqualTo(50);
        assertThat(before.trimToLotCap()).isFalse();
        assertThat(before.live().maxLotsPerOrder()).isEqualTo(50);
        // everything else is v29's
        assertThat(after.live().strategies()).isEqualTo(before.live().strategies());
        assertThat(after.live().defaults()).isEqualTo(before.live().defaults());
        assertThat(after.live().maxOpenPositions()).isEqualTo(before.live().maxOpenPositions());
        assertThat(after.limits()).isEqualTo(before.limits());
        assertThat(after.orders()).isEqualTo(before.orders());
        assertThat(after.maxOpenPositions()).isEqualTo(before.maxOpenPositions());
        assertThat(after.maxStopRiskPct()).isEqualTo(before.maxStopRiskPct());
        assertThat(after.stopRiskCountsRealised()).isEqualTo(before.stopRiskCountsRealised());
        assertThat(after.dailyLossCountsOpen()).isEqualTo(before.dailyLossCountsOpen());
        assertThat(after.fillLiveAllocation()).isEqualTo(before.fillLiveAllocation());
        assertThat(after.paperFill()).isEqualTo(before.paperFill());
        assertThat(after.strategyLimits()).isEqualTo(before.strategyLimits());
        assertThat(after.pool()).isEqualTo(before.pool());
        assertThat(after.combined()).isEqualTo(before.combined());
    }

    @Test
    void noOlderFileTrims() {
        for (String v : new String[] {"v11", "v23", "v24", "v28", "v29", "v30"}) {
            assertThat(load(v).trimToLotCap()).as(v).isFalse();
        }
    }

    @Test
    void anEntryOverTheCapIsCutToWhatIsFree() {
        // 8 Dec 13:08: nothing held in NIFTY, the allocation buys 67 lots; v29 (cap 50, no trim) refuses, v31 (150) fits
        assertThat(FollowerSimulator.lotCapFit(false, 50, 0, 67, 1)).isEqualTo(67);      // unchanged: check() refuses
        assertThat(FollowerSimulator.lotCapFit(true, 50, 0, 67, 1)).isEqualTo(50);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 0, 67, 1)).isEqualTo(67);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 120, 67, 1)).isEqualTo(30);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 149, 67, 1)).isEqualTo(1);
        // no lot free: unchanged, so check() refuses MAX_LOTS as before
        assertThat(FollowerSimulator.lotCapFit(true, 150, 150, 67, 1)).isEqualTo(67);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 160, 5, 1)).isEqualTo(5);
    }

    @Test
    void aStraddleIsCutInLotPairs() {
        assertThat(FollowerSimulator.lotCapFit(true, 150, 0, 80, 2)).isEqualTo(75);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 147, 10, 2)).isEqualTo(1);
        assertThat(FollowerSimulator.lotCapFit(true, 150, 149, 10, 2)).isEqualTo(10);   // no pair free: refused as before
        assertThat(FollowerSimulator.lotCapFit(true, 150, 0, 75, 2)).isEqualTo(75);
    }
}
