package com.autotrade.lab;

import com.autotrade.core.event.DepthLevels;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.event.OptionTick.OptionType;
import com.autotrade.lab.Structure.Leg;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static com.autotrade.lab.LabEngineTest.EXPIRY;
import static com.autotrade.lab.LabEngineTest.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** Defence monitor (VIRTUAL): risk numbers, alerts and the entry block. */
class DefenceMonitorTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 10);
    final LabEngineTest t = new LabEngineTest();

    // ------------------------------------------------------------------ Black-76

    @Test
    void black76KeepsPutCallParityAndRecoversItsOwnVol() {
        double f = 26010, k = 26000, tau = 5.0 / 365;
        double c = Black76.price(true, f, k, 0.12, tau), p = Black76.price(false, f, k, 0.12, tau);
        assertThat(c - p).isCloseTo(f - k, within(1e-6));
        assertThat(Black76.impliedVol(true, f, k, c, tau)).isCloseTo(0.12, within(1e-6));
        assertThat(Black76.impliedVol(true, f, k, 5.0, tau)).isNaN();          // below intrinsic 10: no vol
        Black76.Greeks g = Black76.greeks(true, f, k, 0.12, tau);
        double h = 0.5;
        double numDelta = (Black76.price(true, f + h, k, 0.12, tau) - Black76.price(true, f - h, k, 0.12, tau)) / (2 * h);
        assertThat(g.delta()).isCloseTo(numDelta, within(1e-4));
        double numGamma = (Black76.price(true, f + h, k, 0.12, tau) - 2 * c + Black76.price(true, f - h, k, 0.12, tau)) / (h * h);
        assertThat(g.gamma()).isCloseTo(numGamma, within(1e-5));
        double numVega = (Black76.price(true, f, k, 0.1201, tau) - Black76.price(true, f, k, 0.1199, tau)) / 0.02;
        assertThat(g.vega()).isCloseTo(numVega, within(1e-3));
        double numTheta = Black76.price(true, f, k, 0.12, tau - 1.0 / 365) - c;
        assertThat(g.theta()).isCloseTo(numTheta, within(Math.abs(numTheta) * 0.1));
    }

    @Test
    void depthWalkPaysEachLevelAndTheLastBeyondIt() {
        assertThat(DefenceRisk.walk(new double[]{100, 99}, new long[]{65, 65}, 130)).isCloseTo(99.5, within(1e-9));
        assertThat(DefenceRisk.walk(new double[]{100}, new long[]{65}, 130)).isCloseTo(100, within(1e-9));
        assertThat(DefenceRisk.walk(new double[]{}, new long[]{}, 65)).isNaN();
    }

    // ------------------------------------------------------------------ one structure's risk

    OptionTick tick(String und, LocalDate d, String hms, int strike, OptionType type, double[] bids, long[] bq,
                    double[] asks, long[] aq, int lot) {
        Instant at = at(d, hms);
        int[] n = new int[bids.length];
        return new OptionTick(at, at, und, ++t.seq, 1, "X", EXPIRY, strike, type, lot, (bids[0] + asks[0]) / 2, null,
                1000.0, null, null, DepthLevels.of(bids, bq, n), DepthLevels.of(asks, aq, new int[asks.length]), null, null,
                null, null, null, null, null, true, true);
    }

    /** The fly of LabEngineTest at 26000 ± 500, credit 249, on {@code lots} × {@code lot}, with or without the PE wing. */
    Structure fly(MarketState m, String und, int lot, boolean peWing) {
        LocalDate d = DAY;
        Instant at = at(d, "11:00:00");
        m.newSession(d);
        m.accept(new com.autotrade.core.event.IndexTick(at, at, und, ++t.seq, 26010, 25900.0, null));
        long q = lot * 10L;
        m.accept(tick(und, d, "11:00:01", 26000, OptionType.CE, new double[]{150}, new long[]{q}, new double[]{151}, new long[]{q}, lot));
        m.accept(tick(und, d, "11:00:01", 26000, OptionType.PE, new double[]{140}, new long[]{q}, new double[]{141}, new long[]{q}, lot));
        m.accept(tick(und, d, "11:00:01", 26500, OptionType.CE, new double[]{20}, new long[]{q}, new double[]{21}, new long[]{q}, lot));
        if (peWing) {
            m.accept(tick(und, d, "11:00:01", 25500, OptionType.PE, new double[]{19}, new long[]{q}, new double[]{20}, new long[]{q}, lot));
        }
        Structure s = new Structure("fly", Structure.Label.CANDIDATE, und, EXPIRY, lot, 1);
        double[] px = {150, 140, 21, 20};
        int[] k = {26000, 26000, 26500, 25500};
        OptionType[] ty = {OptionType.CE, OptionType.PE, OptionType.CE, OptionType.PE};
        int[] sg = {-1, -1, +1, +1};
        for (int i = 0; i < 4; i++) {
            Leg l = Leg.option(EXPIRY, k[i], ty[i], sg[i]);
            l.entryPx = px[i];
            l.entryCost = 40;
            s.legs.add(l);
        }
        s.id = 7;
        return s;
    }

    @Test
    void aShortFlyIsShortGammaAndVegaLongThetaAndItsMaxLossIsTheWingLessTheCredit() {
        MarketState m = new MarketState();
        Structure s = fly(m, "NIFTY", 65, true);
        DefenceRisk.Snapshot x = DefenceRisk.compute(s, m.und("NIFTY"), at(DAY, "11:00:30"), 50);
        assertThat(x.gamma()).isNegative();
        assertThat(x.vega()).isNegative();
        assertThat(x.theta()).isPositive();
        assertThat(Math.abs(x.delta())).isLessThan(0.15 * 65);                 // near flat at the money
        assertThat(x.maxLoss()).isCloseTo((500 - 249) * 65.0 + 4 * 40, within(1e-6));
        assertThat(x.stressWorst()).isNegative();
        assertThat(x.stressWorst()).isGreaterThanOrEqualTo(-x.maxLoss() - 4 * 40); // full revaluation stays inside the payoff
        assertThat(x.margin()).isEqualTo(Math.max(x.maxLoss(), -x.stressWorst()));
        assertThat(x.estimated()).isFalse();
        assertThat(x.liquidity()).isEqualTo("OK");
        assertThat(x.creditRs()).isCloseTo(249 * 65.0, within(1e-9));
        // liquidation: buy back shorts at the ask, sell wings at the bid: −(151 + 141 − 20 − 19) × 65, less exit costs
        assertThat(x.liqValue()).isLessThan(-(151 + 141 - 20 - 19) * 65.0).isGreaterThan(-(151 + 141 - 20 - 19) * 65.0 - 400);
    }

    @Test
    void everyRupeeNumberScalesWithTheContractsLotSize() {
        MarketState a = new MarketState(), b = new MarketState();
        DefenceRisk.Snapshot n = DefenceRisk.compute(fly(a, "NIFTY", 65, true), a.und("NIFTY"), at(DAY, "11:00:30"), 50);
        DefenceRisk.Snapshot x = DefenceRisk.compute(fly(b, "SENSEX", 20, true), b.und("SENSEX"), at(DAY, "11:00:30"), 50);
        double r = 20.0 / 65;
        assertThat(x.gamma()).isCloseTo(n.gamma() * r, within(Math.abs(n.gamma()) * 1e-9));
        assertThat(x.vega()).isCloseTo(n.vega() * r, within(Math.abs(n.vega()) * 1e-9));
        assertThat(x.theta()).isCloseTo(n.theta() * r, within(Math.abs(n.theta()) * 1e-9));
        assertThat(x.maxLoss() - 160).isCloseTo((n.maxLoss() - 160) * r, within(1e-6));   // entry costs are per leg
    }

    @Test
    void aWingOutOfTheBandMakesTheSnapshotEstimatedAndStale() {
        MarketState m = new MarketState();
        Structure s = fly(m, "NIFTY", 65, false);
        DefenceRisk.Snapshot x = DefenceRisk.compute(s, m.und("NIFTY"), at(DAY, "11:00:30"), 50);
        assertThat(x.estimated()).isTrue();
        assertThat(x.liquidity()).isEqualTo("STALE");
        assertThat(x.maxLoss()).isCloseTo((500 - 249) * 65.0 + 4 * 40, within(1e-6));    // max loss needs no quote
    }

    @Test
    void anOrderBeyondTheFirstLevelIsThin() {
        MarketState m = new MarketState();
        Structure s = fly(m, "NIFTY", 65, true);
        Structure big = new Structure("fly", Structure.Label.CANDIDATE, "NIFTY", EXPIRY, 65, 20);   // 1,300 units > 650
        big.legs.addAll(s.legs);
        big.id = 8;
        assertThat(DefenceRisk.compute(big, m.und("NIFTY"), at(DAY, "11:00:30"), 50).liquidity()).isEqualTo("THIN");
    }

    // ------------------------------------------------------------------ alerts and the entry block

    @Test
    void marginAboveEightyPercentRaisesOneAlertAndBlocksEntriesUntilItClears() {
        MarketState m = new MarketState();
        Structure s = fly(m, "NIFTY", 65, true);
        LabSink.Memory sink = new LabSink.Memory();
        DefenceMonitor mon = new DefenceMonitor(sink, 18_000, null);       // the fly's ~16.5 K max loss is > 80 %
        Instant now = at(DAY, "11:00:30");
        mon.onMinute(now, DAY, java.time.LocalTime.of(11, 0), List.of(s), m, x -> true);
        mon.onMinute(now.plusSeconds(60), DAY, java.time.LocalTime.of(11, 1), List.of(s), m, x -> true);
        assertThat(sink.events).filteredOn(e -> e.contains("DEFENCE_ALERT") && e.contains("MARGIN_HIGH")).hasSize(1);
        assertThat(mon.blockReason("NIFTY", now)).startsWith("MARGIN_HIGH");
        assertThat(sink.snapshots).hasSize(2);
        mon.onMinute(now.plusSeconds(120), DAY, java.time.LocalTime.of(11, 2), List.of(), m, x -> true);
        assertThat(sink.events).filteredOn(e -> e.contains("DEFENCE_CLEAR") && e.contains("MARGIN_HIGH")).hasSize(1);
        assertThat(mon.blockReason("NIFTY", now)).isNull();
    }

    /** 25,700 at 09:30, 26,010 at 09:50: a 310-point run in 20 min against a 15-min σ of about 30 points. */
    LabEngine suddenMoveBeforeTheEntry(LabSink.Memory sink, boolean enforce) {
        LabEngine e = t.engine(t.config(LabEngineTest.FLY), sink);
        e.defence().enforce(enforce);
        LocalDate d = LabEngineTest.ENTRY;
        e.accept(t.index(d, "09:30:00", 25700));
        t.flyQuotes(e, d, "09:50:10", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(t.index(d, "09:50:30", 26010));
        e.accept(t.index(d, "09:51:05", 26010));
        t.flyQuotes(e, d, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(t.index(d, "09:59:45", 26010));
        e.accept(t.index(d, "10:00:05", 26012));
        return e;
    }

    @Test
    void aSuddenMoveOnlyLogsTheBlockWhenNotEnforcingSoTheLabsResultsDoNotChange() {
        LabSink.Memory sink = new LabSink.Memory();
        suddenMoveBeforeTheEntry(sink, false);
        assertThat(sink.events).anyMatch(e -> e.contains("DEFENCE_ALERT") && e.contains("SUDDEN_MOVE"));
        Structure s = sink.structures.getFirst();
        assertThat(s.book()).isEqualTo(Structure.Book.PAPER_SELL);
        assertThat(sink.events).anyMatch(e -> e.contains("DEFENCE_WOULD_BLOCK") && e.contains("SUDDEN_MOVE"));
    }

    @Test
    void enforcingKeepsTheEntryOffTheAccountButStillMeasuresIt() {
        LabSink.Memory sink = new LabSink.Memory();
        suddenMoveBeforeTheEntry(sink, true);
        Structure s = sink.structures.getFirst();
        assertThat(s.book()).isEqualTo(Structure.Book.VIRTUAL);
        assertThat(s.bookReason).startsWith("defence: SUDDEN_MOVE");
        assertThat(sink.events).noneMatch(e -> e.contains("DEFENCE_WOULD_BLOCK"));
    }

    @Test
    void theMonitorRecordsEveryOpenStructureEachMinuteAndNeverClosesOne() {
        LabSink.Memory sink = new LabSink.Memory();
        LabEngine e = t.engine(t.config(LabEngineTest.FLY), sink);
        LocalDate d = LabEngineTest.ENTRY;
        e.accept(t.index(d, "09:59:30", 26010));
        t.flyQuotes(e, d, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(t.index(d, "10:00:05", 26012));
        for (int i = 1; i <= 5; i++) {
            t.flyQuotes(e, d, String.format("10:%02d:10", i), 150, 151, 140, 141, 20, 21, 19, 20);
            e.accept(t.index(d, String.format("10:%02d:20", i), 26012));
        }
        Structure s = sink.structures.getFirst();
        assertThat(s.isOpen()).isTrue();
        assertThat(sink.snapshots).hasSizeGreaterThanOrEqualTo(4);
        assertThat(sink.snapshots).allMatch(x -> x.structureId() == s.id() && x.maxLoss() > 0);
        assertThat(e.defence().latest()).containsKey(s.id());
    }

    @Test
    void aShortIsTestedWhenItMovesHalfASigmaTowardsTheMoneyFromWhereItStarted() {
        MarketState m = new MarketState();
        Structure s = fly(m, "NIFTY", 65, true);
        LabSink.Memory sink = new LabSink.Memory();
        DefenceMonitor mon = new DefenceMonitor(sink, 10_000_000, null);
        mon.onMinute(at(DAY, "11:00:30"), DAY, java.time.LocalTime.of(11, 0), List.of(s), m, x -> true);
        assertThat(sink.events).noneMatch(e -> e.contains("SHORT_TESTED"));    // at the money from the start: not tested
        m.accept(new com.autotrade.core.event.IndexTick(at(DAY, "11:01:00"), at(DAY, "11:01:00"), "NIFTY", ++t.seq,
                26300, 25900.0, null));
        m.accept(tick("NIFTY", DAY, "11:01:01", 26000, OptionType.CE, new double[]{330}, new long[]{650}, new double[]{332}, new long[]{650}, 65));
        m.accept(tick("NIFTY", DAY, "11:01:01", 26000, OptionType.PE, new double[]{30}, new long[]{650}, new double[]{31}, new long[]{650}, 65));
        mon.onMinute(at(DAY, "11:01:30"), DAY, java.time.LocalTime.of(11, 1), List.of(s), m, x -> true);
        assertThat(sink.events).filteredOn(e -> e.contains("DEFENCE_ALERT") && e.contains("SHORT_TESTED")).hasSize(1);
    }
}
