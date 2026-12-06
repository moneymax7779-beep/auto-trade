package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * follower-risk v28 (user 6 Dec 2026: capital of Rs 1 L or less puts 97 % on one signal at a time, and the open positions
 * never lose more than the day's loss limit): v25 with the pool changed and a 3 % broker funds buffer.
 */
class FollowerRiskV28Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v28IsV25WithTheFullPool() {
        FollowerRisk v25 = load("v25"), v28 = load("v28");
        assertThat(v28.version()).isEqualTo("follower-risk-v28");
        assertThat(v28.pool()).isEqualTo(new FollowerRisk.Pool(100_000, 100, 1, Set.of(), 0, true, 10));
        assertThat(v28.pool().fitsStop()).isTrue();
        assertThat(v25.pool().fitsStop()).isFalse();
        assertThat(v28.pool().applies(100_000)).as("Rs 1 L itself").isTrue();
        assertThat(v25.pool().applies(100_000)).as("v25: under Rs 1 L only").isFalse();
        assertThat(v28.pool().applies(20_000)).isTrue();
        assertThat(v28.pool().applies(100_001)).isFalse();
        assertThat(v28.pool().applies(0)).isFalse();
        assertThat(v28.limits().brokerFundsBufferPct()).isEqualTo(3);
        assertThat(v28.limits().dailyLossPct()).isEqualTo(v25.limits().dailyLossPct());
        assertThat(v28.limits().maxPremiumPerTradePct()).isEqualTo(v25.limits().maxPremiumPerTradePct());
        assertThat(v28.limits().maxOpenPremiumPct()).isEqualTo(v25.limits().maxOpenPremiumPct());
        assertThat(v28.live()).isEqualTo(v25.live());
        assertThat(v28.orders()).isEqualTo(v25.orders());
        assertThat(v28.maxOpenPositions()).isEqualTo(v25.maxOpenPositions());
        assertThat(v28.maxStopRiskPct()).isEqualTo(v25.maxStopRiskPct());
        assertThat(v28.stopRiskCountsRealised()).isEqualTo(v25.stopRiskCountsRealised());
        assertThat(v28.dailyLossCountsOpen()).isEqualTo(v25.dailyLossCountsOpen());
        assertThat(v28.fillLiveAllocation()).isEqualTo(v25.fillLiveAllocation());
        assertThat(v28.strategyLimits()).isEqualTo(v25.strategyLimits());
        assertThat(v28.paperFill()).isEqualTo(v25.paperFill());
        assertThat(v28.combined()).isEqualTo(v25.combined());
    }

    @Test
    void thePoolSizesToNinetySevenPercentByCashAlone() {
        FollowerRisk.Pool pool = load("v28").pool();
        // Rs 1 L: 97,000 of cash at 100 x 65 = 6,500 a lot: 14 lots; the 100 % risk cap never binds a 25 % stop
        assertThat(FollowerSimulator.poolLots(100_000, 97_000, 100, 65, 0.2875, pool)).isEqualTo(14);
        // even a 100 % stop (no stop): 97,000 at risk is within 100 % of the equity
        assertThat(FollowerSimulator.poolLots(100_000, 97_000, 100, 65, 1, pool)).isEqualTo(14);
    }

    @Test
    void theBrokerStopIsFittedToTheDaysLossRoom() {
        // 14 lots x 65 x 100 = 91,000; a 25 % stop filled 5 % under loses 28.75 % = 26,163 > 22,000: the stop moves up to
        // where it loses 22,000 at most: needed 24.18 % -> trigger 20.18 % -> 20.0 % (down to 0.5 %)
        FollowerSimulator.PoolStop s = FollowerSimulator.fitPoolStop(14, 65, 100, 25, 25, 5, 22_000, 10);
        assertThat(s.lots()).isEqualTo(14);
        assertThat(s.stopPct()).isEqualTo(20.0);
        assertThat(91_000 * FollowerSimulator.lossShare(s.stopPct(), 5)).isLessThanOrEqualTo(22_000);
        // a strategy stop that already fits is kept (a 15 % stop: 19.25 % x 91,000 = 17,518)
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, 15, 25, 5, 22_000, 10))
                .isEqualTo(new FollowerSimulator.PoolStop(14, 15));
        // no stop of its own (NaN): the default 25 %, fitted the same way
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, Double.NaN, 25, 5, 22_000, 10).stopPct()).isEqualTo(20.0);
        // a 50 % emergency stop (52.5 % = 47,775) is fitted too
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, 50, 25, 5, 22_000, 10).stopPct()).isEqualTo(20.0);
        // a losing morning (-12,000): room 10,000, the fit would be 6.3 % < 10 %: sized down to what a 10 % stop allows
        // (14.5 % a lot of 6,500 = 942.5 a lot: 10 lots)
        FollowerSimulator.PoolStop down = FollowerSimulator.fitPoolStop(14, 65, 100, 25, 25, 5, 10_000, 10);
        assertThat(down).isEqualTo(new FollowerSimulator.PoolStop(10, 10));
        assertThat(10 * 6_500 * FollowerSimulator.lossShare(10, 5)).isLessThanOrEqualTo(10_000);
        // a strategy stop tighter than the floor (8 %) is never loosened to it: sized down at 8 % (12.6 % = 819 a lot: 12)
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, 8, 25, 5, 10_000, 10))
                .isEqualTo(new FollowerSimulator.PoolStop(12, 8));
        // the day's room is spent: nothing
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, 25, 25, 5, 0, 10).lots()).isZero();
        assertThat(FollowerSimulator.fitPoolStop(14, 65, 100, 25, 25, 5, 500, 10).lots()).isZero();
    }

    /** Review 6 Dec 2026: the stop for what did fill, priced as the broker venue prices it (ticks), charges included. */
    @Test
    void theFilledStopIsFittedOnTheBrokersTicksAndTheChargesToo() {
        // 910 bought at 103 (the ask, not the signal's 100): 93,730; room 22,000 less 60 of sale charges
        double s = FollowerSimulator.fitStopToRoom(910, 103, 20, 5, 0.05, 22_000, lim -> 60);
        double trigger = Math.round(103 * (1 - s / 100) / 0.05) * 0.05;
        double limit = Math.round(trigger * 0.95 / 0.05) * 0.05;
        assertThat(910 * (103 - limit) + 60).isLessThanOrEqualTo(22_000);
        assertThat(s).as("the 20 % fitted on the signal's price is too loose at 103").isLessThan(20);
        double looser = s + 0.5;
        double t2 = Math.round(103 * (1 - looser / 100) / 0.05) * 0.05;
        assertThat(910 * (103 - Math.round(t2 * 0.95 / 0.05) * 0.05) + 60).as("the loosest that fits").isGreaterThan(22_000);
        // a stop that fits is kept as it is (not rounded)
        assertThat(FollowerSimulator.fitStopToRoom(910, 100, 13.3, 5, 0.05, 22_000, lim -> 60)).isEqualTo(13.3);
        // a non-0.5 start goes down to the 0.5 grid
        assertThat(FollowerSimulator.fitStopToRoom(910, 103, 20.3, 5, 0.05, 22_000, lim -> 60)).isEqualTo(s);
        // no room: the tightest, never looser than asked
        assertThat(FollowerSimulator.fitStopToRoom(910, 103, 20, 5, 0.05, 0, lim -> 60)).isEqualTo(0.5);
        assertThat(FollowerSimulator.fitStopToRoom(910, 103, 0.3, 5, 0.05, 0, lim -> 60)).isEqualTo(0.3);
    }

    @Test
    void aBadFullPoolIsRefused() {
        assertThatThrownBy(() -> new FollowerRisk.Pool(100_000, 100, 1, Set.of(), 0, true, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FollowerRisk.Pool(100_000, 100, 1, Set.of(), 0, true, 100))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
