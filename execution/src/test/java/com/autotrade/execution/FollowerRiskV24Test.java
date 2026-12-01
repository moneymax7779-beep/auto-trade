package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** follower-risk v24 (A-745): v23 plus the small-account pool, and the pool's sizing. */
class FollowerRiskV24Test {

    private static FollowerRisk load(String v) {
        return FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk." + v + ".yaml"));
    }

    @Test
    void v24IsV23WithThePool() {
        FollowerRisk v23 = load("v23"), v24 = load("v24");
        assertThat(v24.version()).isEqualTo("follower-risk-v24");
        assertThat(v23.pool()).isNull();
        assertThat(v24.pool()).isEqualTo(new FollowerRisk.Pool(100_000, 15, 2,
                Set.of("session-break-retest", "oi-burst-cross@obc-v31lvoirhe"), 50));
        assertThat(v24.live()).isEqualTo(v23.live());
        assertThat(v24.limits()).isEqualTo(v23.limits());
        assertThat(v24.orders()).isEqualTo(v23.orders());
        assertThat(v24.maxOpenPositions()).isEqualTo(v23.maxOpenPositions());
        assertThat(v24.maxStopRiskPct()).isEqualTo(v23.maxStopRiskPct());
        assertThat(v24.dailyLossCountsOpen()).isEqualTo(v23.dailyLossCountsOpen());
        assertThat(v24.fillLiveAllocation()).isEqualTo(v23.fillLiveAllocation());
        assertThat(v24.strategyLimits()).isEqualTo(v23.strategyLimits());
        assertThat(v24.pool().applies(20_000)).isTrue();
        assertThat(v24.pool().applies(99_999)).isTrue();
        assertThat(v24.pool().applies(100_000)).as("at and above Rs 1 L: the shares, as v23").isFalse();
        assertThat(v24.pool().applies(0)).isFalse();
    }

    @Test
    void thePoolSizesByFreeCapitalAndTheRiskCap() {
        FollowerRisk.Pool pool = new FollowerRisk.Pool(100_000, 15, 2, Set.of(), 50);
        // Rs 20K, NIFTY at 96 x 65 = 6,240 a lot, stop share ~0.29: risk 1,810 a lot; cap 3,000 -> 1 lot; cash 3 lots
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 96, 65, 0.2875, pool)).isEqualTo(1);
        // a cheaper lot (40 x 65 = 2,600, risk 748): cap 3,000 -> 4 lots; cash 0.97 x 20,000 / 2,600 = 7
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 40, 65, 0.2875, pool)).isEqualTo(4);
        // SENSEX 500 x 20 = 10,000, risk 2,875 <= cap 3,000: 1 lot (today's split refused this: Rs 2K-10K budgets)
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 500, 20, 0.2875, pool)).isEqualTo(1);
        // one lot whose risk is over the cap but within 1.5x: still one lot (A-744 G)
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 600, 20, 0.2875, pool)).isEqualTo(1);
        // over 1.5x the cap: none
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 800, 20, 0.2875, pool)).isZero();
        // not enough free capital (one position already uses most of it)
        assertThat(FollowerSimulator.poolLots(20_000, 5_820, 96, 65, 0.2875, pool)).isZero();
        assertThat(FollowerSimulator.poolLots(20_000, 0, 96, 65, 0.2875, pool)).isZero();
        // review 1 Dec 2026: the broker's usable funds bound the cash (18,000 = 90 % of a 20K balance): a cheap lot
        // (2,600) gets 4 by risk and 6 by 18,000 of cash, so 4; a 9,500 lot gets 1, not the 2 that 19,400 would buy
        assertThat(FollowerSimulator.poolLots(20_000, 18_000, 40, 65, 0.2875, pool)).isEqualTo(4);
        FollowerRisk.Pool loose = new FollowerRisk.Pool(100_000, 100, 2, Set.of(), 50);
        assertThat(FollowerSimulator.poolLots(20_000, 18_000, 9_500, 1, 0.2875, loose)).isEqualTo(1);
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 9_500, 1, 0.2875, loose)).isEqualTo(2);
        assertThat(FollowerSimulator.poolLots(20_000, 19_400, 0, 65, 0.2875, pool)).isZero();
    }

    @Test
    void aBadPoolIsRefusedAtLoad() {
        assertThatThrownBy(() -> new FollowerRisk.Pool(0, 15, 2, Set.of(), 50)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FollowerRisk.Pool(100_000, 0, 2, Set.of(), 50)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FollowerRisk.Pool(100_000, 15, 0, Set.of(), 50)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new FollowerRisk.Pool(100_000, 15, 2, Set.of(), 120)).isInstanceOf(IllegalArgumentException.class);
    }
}
