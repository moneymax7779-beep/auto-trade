package com.autotrade.lab.arms;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** The exit rule in profit form (audit D-06): identical to the registered "cost to close vs credit" rule without a hedge. */
class OptionSellArmTest {

    @Test
    void withoutAHedgeTheProfitFormIsTheRegisteredRule() {
        double credit = 249;
        // registered: SL when cost to close ≥ 1.5 × 249 = 373.5, i.e. profit ≤ 249 − 373.5 = −124.5
        assertThat(OptionSellArm.exitReason(credit - 373.4, credit, 1.5, null)).isNull();
        assertThat(OptionSellArm.exitReason(credit - 373.6, credit, 1.5, null)).isEqualTo("SL");
        // registered: TP 50 % when cost to close ≤ 124.5, i.e. profit ≥ 124.5
        assertThat(OptionSellArm.exitReason(credit - 124.6, credit, 2.0, 50.0)).isNull();
        assertThat(OptionSellArm.exitReason(credit - 124.4, credit, 2.0, 50.0)).isEqualTo("TP");
        assertThat(OptionSellArm.exitReason(Double.NaN, credit, 1.5, 50.0)).isNull();
    }

    @Test
    void aHedgeDoesNotShrinkTheStopsRoom() {
        // fly credit 249, hedged; options and hedge together at −100: inside the −124.5 room, so no stop
        assertThat(OptionSellArm.exitReason(-100, 249, 1.5, null)).isNull();
        assertThat(OptionSellArm.exitReason(-125, 249, 1.5, null)).isEqualTo("SL");
    }
}
