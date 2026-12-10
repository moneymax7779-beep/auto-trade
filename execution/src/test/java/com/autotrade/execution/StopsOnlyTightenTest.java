package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import org.assertj.core.data.Offset;
import org.junit.jupiter.api.Test;

/** Fix 1 (10 Dec 2026): the pure rules behind "a stop is never widened". */
class StopsOnlyTightenTest {

    @Test
    void anAddBelowTheAverageKeepsTheTrigger() {
        double pct = FollowerSimulator.stopPctKeepingTrigger(100, 40, 90);          // trigger 60 on an average of 90
        assertThat(pct).isCloseTo(100 * (1 - 60.0 / 90), Offset.offset(1e-12));
        assertThat(90 * (1 - pct / 100)).isCloseTo(60, Offset.offset(1e-9));
    }

    @Test
    void anAddAtOrAboveTheAverageKeepsThePct() {
        assertThat(FollowerSimulator.stopPctKeepingTrigger(100, 40, 100)).isEqualTo(40);
        assertThat(FollowerSimulator.stopPctKeepingTrigger(100, 40, 120)).isEqualTo(40);   // trigger rises: tighter
    }

    @Test
    void anAverageThroughTheOldTriggerOrUnknownsKeepThePct() {
        assertThat(FollowerSimulator.stopPctKeepingTrigger(100, 40, 60)).isEqualTo(40);
        assertThat(FollowerSimulator.stopPctKeepingTrigger(100, Double.NaN, 90)).isNaN();
        assertThat(FollowerSimulator.stopPctKeepingTrigger(Double.NaN, 40, 90)).isEqualTo(40);
    }

    @Test
    void looserMeansFartherBelowTheEntry() {
        assertThat(FollowerSimulator.looser(40, 30)).isTrue();
        assertThat(FollowerSimulator.looser(30, 30)).isFalse();
        assertThat(FollowerSimulator.looser(20, 30)).isFalse();
        assertThat(FollowerSimulator.looser(40, Double.NaN)).as("nothing resting to compare").isFalse();
    }
}
