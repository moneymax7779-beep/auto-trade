package com.autotrade.execution;

import com.autotrade.broker.BrokerPosition;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 10 Dec 2026: the daily loss check's revaluation of our open positions against the broker's positions read now. */
class DailyLossRecheckTest {

    private static Map<String, Object> pos(long id, String key, long token, long quantity, double entry) {
        Map<String, Object> m = new HashMap<>();
        m.put("id", id);
        m.put("instrument_key", key);
        m.put("instrument_token", token);
        m.put("symbol", "SENSEX 84500 CE 10 DEC 26");
        m.put("quantity_open", quantity);
        m.put("average_entry", entry);
        return m;
    }

    @Test
    void aPositionTheBrokerSoldCountsAtItsSellPriceNotTheBid() {
        // myzerodha 10 Dec: 140 bought at 128.36, the broker stop sold them at 116; the bid is now 96.75
        var open = List.of(pos(376, "BSE_FO|823600", 6_000_823_600L, 140, 128.36));
        var fresh = List.of(new BrokerPosition(1, "SENSEX2612084500CE", 0, 0, "BSE_FO|823600", 140, 140,
                140 * 128.36, 140 * 116.0));
        check(open, fresh, 96.75, (116.0 - 128.36) * 140, 1);
    }

    @Test
    void aPositionTheBrokerStillHoldsCountsAtTheBidAsBefore() {
        var open = List.of(pos(1, "BSE_FO|823600", 6_000_823_600L, 140, 128.36));
        var fresh = List.of(new BrokerPosition(1, "X", 140, 128.36, "BSE_FO|823600", 140, 0, 140 * 128.36, 0));
        check(open, fresh, 96.75, (96.75 - 128.36) * 140, 0);
    }

    @Test
    void aPartSaleSplitsTheQuantityAndAnUnknownSalePriceFallsBackToTheBid() {
        var open = List.of(pos(1, "BSE_FO|823600", 6_000_823_600L, 140, 100));
        var partSold = List.of(new BrokerPosition(1, "X", 40, 100, "BSE_FO|823600", 140, 100, 14_000, 100 * 110.0));
        check(open, partSold, 90, (90 - 100) * 40 + (110 - 100) * 100, 1);
        // the broker does not list the contract at all: held 0, no sale price known: the bid, as before
        check(open, List.of(), 90, (90 - 100) * 140, 1);
    }

    @Test
    void anAdapterWithoutInstrumentKeysMatchesBySymbol() {
        var open = List.of(pos(1, null, 42L, 100, 100));
        var fresh = List.of(new BrokerPosition(42, "SENSEX 84500 CE 10 DEC 26", 0, 0, null, 100, 100, 10_000, 9_500));
        check(open, fresh, 80, (95 - 100) * 100, 1);
    }

    private static void check(List<Map<String, Object>> open, List<BrokerPosition> fresh, double bid,
                                             double expectedOpen, int expectedStale) {
        Map<Long, Double> marks = new HashMap<>();
        open.forEach(p -> marks.put(((Number) p.get("id")).longValue(), bid));
        FollowerSimulator.Recheck r = FollowerSimulator.recheck(open, marks, fresh);
        assertThat(r.openNet()).isCloseTo(expectedOpen, within(1e-6));
        assertThat(r.stale()).hasSize(expectedStale);
    }
}
