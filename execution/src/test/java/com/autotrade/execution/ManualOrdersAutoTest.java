package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/** The one-click automatic choice (user, 1 Dec 2026): the strike by delta, the lots by the risk budget. */
class ManualOrdersAutoTest {

    private static ManualOrders.Candidate c(long token, double strike, double spreadPct, String refusal) {
        return new ManualOrders.Candidate(token, "NIFTY " + (int) strike + " CE", strike, LocalDate.now(), 65, 100, 100.5,
                6500, spreadPct, Instant.now(), refusal);
    }

    private static ManualOrders.Greeks d(double delta) {
        return new ManualOrders.Greeks(0.15, delta, 0.001, -10);
    }

    @Test
    void theStrikeWithDeltaNearestTheTargetWins() {
        var cs = List.of(c(1, 23000, 0.5, null), c(2, 23050, 0.5, null), c(3, 23100, 0.2, null), c(4, 23150, 0.3, null));
        var g = Map.of(1L, d(0.71), 2L, d(0.62), 3L, d(0.51), 4L, d(0.40));
        assertThat(ManualOrders.byDelta(cs, g, 23105).token()).as("0.51 is 0.04 from 0.55, 0.62 is 0.07").isEqualTo(3);
    }

    @Test
    void putDeltasCountByTheirSize() {
        var cs = List.of(c(1, 23100, 0.5, null), c(2, 23150, 0.5, null));
        var g = Map.of(1L, d(-0.45), 2L, d(-0.57));
        assertThat(ManualOrders.byDelta(cs, g, 23120).token()).isEqualTo(2);
    }

    @Test
    void aRefusedOrPricelessStrikeIsNeverChosenAndATieTakesTheTighterSpread() {
        var cs = List.of(c(1, 23050, 0.1, "spread 6.0 % over 5 %"), c(2, 23100, 0.9, null), c(3, 23150, 0.4, null),
                c(4, 23200, 0.1, null));
        var g = Map.of(1L, d(0.55), 2L, d(0.60), 3L, d(0.50), 4L, ManualOrders.Greeks.NONE);
        assertThat(ManualOrders.byDelta(cs, g, 23110).token()).as("0.60 and 0.50 tie: 0.4 % beats 0.9 %").isEqualTo(3);
        assertThat(ManualOrders.byDelta(List.of(c(4, 23200, 0.1, null)), g, 23110)).as("no delta: none").isNull();
    }

    @Test
    void theLotsKeepTheLossAtTheStopWithinTheBudget() {
        // lot ₹6,500, one lot loses ~1,868 at the 25 % stop (filled up to 5 % below); ₹5 L at 2 % = ₹10,000 → 5 lots
        double lotCost = 6_500, perLot = lotCost * (1 - 0.75 * 0.95);
        assertThat(ManualOrders.lots(lotCost, perLot, 10_000, 500_000, 6_500, 65)).isEqualTo(5);
        assertThat(ManualOrders.lots(lotCost, perLot, 10_000, 500_000, 130, 65)).as("only 2 lots on the ask").isEqualTo(2);
        assertThat(ManualOrders.lots(lotCost, perLot, 1_000_000, 50_000_000, 1_000_000, 65)).as("never over the cap")
                .isEqualTo(ManualOrders.MAX_LOTS);
    }

    @Test
    void aSmallAccountBuysOneLotOrNothing() {
        double lotCost = 6_500, perLot = lotCost * (1 - 0.75 * 0.95);
        assertThat(ManualOrders.lots(lotCost, perLot, 400, 20_000, 6_500, 65)).as("budget under a lot: one lot, the least")
                .isEqualTo(1);
        assertThat(ManualOrders.lots(lotCost, perLot, 140, 7_000, 6_500, 65)).as("one lot over 90 % of capital").isZero();
        assertThat(ManualOrders.lots(lotCost, perLot, 3_000, 15_000, 6_500, 65)).as("cash allows 2, risk 1").isEqualTo(1);
    }

    @Test
    void theConfirmedStrikeIsKeptWhileItsDeltaIsNearlyAsGood() {
        var cs2 = List.of(new ManualOrders.Candidate(1, "A", 23100, LocalDate.now(), 65, 100, 100.5, 6500, 0.2, Instant.now(), null),
                new ManualOrders.Candidate(2, "B", 23150, LocalDate.now(), 65, 100, 100.5, 6500, 0.3, Instant.now(), null),
                new ManualOrders.Candidate(3, "C", 23200, LocalDate.now(), 65, 100, 100.5, 6500, 0.3, Instant.now(), "spread 6.0 % over 5 %"));
        var g = Map.of(1L, d(0.56), 2L, d(0.49), 3L, d(0.55));
        ManualOrders.Candidate best = ManualOrders.byDelta(cs2, g, 23120);
        assertThat(best.symbol()).isEqualTo("A");
        assertThat(ManualOrders.keepConfirmed(cs2, g, best, "B")).as("0.06 vs 0.01: within 0.05").extracting(
                ManualOrders.Candidate::symbol).isEqualTo("B");
        assertThat(ManualOrders.keepConfirmed(cs2, g, best, "C")).as("refused now").isNull();
        assertThat(ManualOrders.keepConfirmed(cs2, Map.of(1L, d(0.55), 2L, d(0.40)), best, "B")).as("0.15 off: too far")
                .isNull();
        assertThat(ManualOrders.keepConfirmed(cs2, g, best, "A")).as("the best itself: nothing to keep").isNull();
    }
}
