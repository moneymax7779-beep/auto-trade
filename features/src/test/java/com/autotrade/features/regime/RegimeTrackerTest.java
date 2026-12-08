package com.autotrade.features.regime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Constructor;
import java.lang.reflect.RecordComponent;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.autotrade.core.time.MarketTime;
import com.autotrade.features.snapshot.BookFeatures;
import com.autotrade.features.snapshot.BreadthFeatures;
import com.autotrade.features.snapshot.CasFeatures;
import com.autotrade.features.snapshot.CompressionFeatures;
import com.autotrade.features.snapshot.CueFeatures;
import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.features.snapshot.FuturesFeatures;
import com.autotrade.features.snapshot.GammaFeatures;
import com.autotrade.features.snapshot.LevelFeatures;
import com.autotrade.features.snapshot.OptionsFeatures;
import com.autotrade.features.snapshot.PreOpenFeatures;
import com.autotrade.features.snapshot.PremiumFeatures;
import com.autotrade.features.snapshot.RegimeFeatures;
import com.autotrade.features.snapshot.RetestFeatures;
import com.autotrade.features.snapshot.StructureFeatures;
import com.autotrade.features.snapshot.VolatilityFeatures;

class RegimeTrackerTest {

    static final LocalDate DAY = LocalDate.of(2026, 12, 7);

    /**
     * As production: one snapshot a minute on the grid from 09:16:00 to 15:30:00 (features interval_sec 60), each carrying
     * the tick OHLC of the minute that just ended (structure.lastMinuteHigh / Low / Close) and spot = that close.
     */
    static List<FeatureSnapshot> day(LocalDate session, double drift) {
        List<FeatureSnapshot> out = new ArrayList<>();
        LocalTime t = LocalTime.of(9, 16);
        int i = 0;
        while (!t.isAfter(LocalTime.of(15, 30))) {
            double close = 25700 + drift * i + 18 * Math.sin(i / 7.0) + 6 * Math.cos(i / 2.3);
            out.add(new Snap().set("spot", close).set("structure.dayOpen", 25700.0).set("structure.atr3m", 12.0)
                    .set("structure.lastMinuteHigh", close + 4).set("structure.lastMinuteLow", close - 4)
                    .set("structure.lastMinuteClose", close)
                    .set("structure.pdh", 25800.0).set("structure.pdl", 25600.0).set("structure.prevClose", 25650.0)
                    .set("volatility.vix", 11.0 + i * 0.001).set("volatility.secondsSinceVix", 3.0)
                    .set("regime.expiry", "2026-12-08").set("regime.dteTradingDays", 1).set("regime.minutesToExpiryClose", 700L)
                    .set("gamma.atmCeStrike", 25700.0).set("gamma.atmPeStrike", 25700.0)
                    .set("gamma.atmCeMid", 80.0 - i * 0.01).set("gamma.atmPeMid", 85.0 - i * 0.01)
                    .set("options.gexShare", 0.2)
                    .at(session, t, 1.0, 2.0));
            t = t.plusMinutes(1);
            i++;
        }
        return out;
    }

    static List<RegimeSnapshot> run(List<FeatureSnapshot> snapshots) {
        RegimeTracker tracker = new RegimeTracker("NIFTY");
        List<RegimeSnapshot> out = new ArrayList<>();
        for (FeatureSnapshot s : snapshots) {
            RegimeSnapshot r = tracker.onSnapshot(s);
            if (r != null) {
                out.add(r);
            }
        }
        return out;
    }

    @Test
    void oneSnapshotAMinuteFrom0916To1530() {
        List<RegimeSnapshot> out = run(day(DAY, 0.05));
        assertThat(out).hasSize(375);                        // 09:16 .. 15:30
        assertThat(out.getFirst().obsTime().atZone(MarketTime.IST).toLocalTime()).isEqualTo(LocalTime.of(9, 16));
        assertThat(out.getLast().obsTime().atZone(MarketTime.IST).toLocalTime()).isEqualTo(LocalTime.of(15, 30));
        assertThat(out).allSatisfy(r -> assertThat(r.featureVersion()).isEqualTo(RegimeSnapshot.VERSION));
    }

    @Test
    void sameInputSameOutput() {
        assertThat(run(day(DAY, 0.05))).isEqualTo(run(day(DAY, 0.05)));
    }

    @Test
    void laterDataNeverChangesAnEarlierSnapshot() {
        List<FeatureSnapshot> all = day(DAY, 0.05);
        List<RegimeSnapshot> full = run(all);
        for (int cut : new int[] {50, 150, 300}) {
            List<RegimeSnapshot> prefix = run(all.subList(0, cut));
            assertThat(full.subList(0, prefix.size())).isEqualTo(prefix);
        }
        // and a different future (a crash after 12:00) leaves everything before it untouched
        List<FeatureSnapshot> crash = new ArrayList<>(all);
        for (int i = 0; i < crash.size(); i++) {
            if (crash.get(i).time().atZone(MarketTime.IST).toLocalTime().isAfter(LocalTime.of(12, 0))) {
                crash.set(i, new Snap().set("spot", 25000.0).set("structure.dayOpen", 25700.0).set("structure.atr3m", 12.0)
                        .at(DAY, crash.get(i).time().atZone(MarketTime.IST).toLocalTime(), 1.0, 2.0));
            }
        }
        List<RegimeSnapshot> other = run(crash);
        int upTo1200 = (int) full.stream().filter(r -> !r.obsTime().atZone(MarketTime.IST).toLocalTime()
                .isAfter(LocalTime.of(12, 0))).count();
        assertThat(other.subList(0, upTo1200)).isEqualTo(full.subList(0, upTo1200));
    }

    @Test
    void warmUpThenOk() {
        List<RegimeSnapshot> out = run(day(DAY, 0.05));
        RegimeSnapshot first = out.getFirst();
        assertThat(first.quality()).isEqualTo(RegimeSnapshot.WARMUP);
        assertThat(first.barsSeen()).as("09:16 carries the 09:15 bar").isEqualTo(1);
        assertThat(first.er30()).isNaN();
        assertThat(first.adx30()).isNaN();
        assertThat(first.rv30()).isNaN();
        RegimeSnapshot at1046 = out.get(90);                 // 91 bars: ER30, ADX30 and RV30 known, ADX60 not yet
        assertThat(at1046.er30()).isBetween(0.0, 1.0);
        assertThat(at1046.adx30()).isBetween(0.0, 100.0);
        assertThat(at1046.adx60()).isNaN();
        assertThat(at1046.quality()).isEqualTo(RegimeSnapshot.WARMUP);
        RegimeSnapshot late = out.get(200);
        assertThat(late.quality()).isEqualTo(RegimeSnapshot.OK);
        assertThat(late.adx60()).isBetween(0.0, 100.0);
        assertThat(late.prevDayRangePct()).isCloseTo(200.0 / 25650 * 100, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(late.gexProxy()).isEqualTo(0.2);
        assertThat(late.straddleMid()).isFinite();
        assertThat(late.straddlePctOfSpot()).isCloseTo(late.straddleMid() / 25700 * 100, org.assertj.core.data.Offset.offset(0.01));
        assertThat(late.expiryDay()).isFalse();
        assertThat(late.gapMinutes60()).isZero();
        assertThat(late.dataWatermark()).isEqualTo(late.obsTime().minusSeconds(1));
    }

    @Test
    void trendScoresHigherThanChop() {
        RegimeSnapshot trend = run(day(DAY, 1.5)).get(300);
        RegimeSnapshot chop = run(day(DAY, 0.0)).get(300);
        assertThat(trend.er60()).isGreaterThan(chop.er60());
        assertThat(trend.adx60()).isGreaterThan(chop.adx60());
        assertThat(trend.move30Atr()).isPositive();
    }

    @Test
    void staleAndMissingInputsAreMarkedNotFilled() {
        RegimeTracker tracker = new RegimeTracker("NIFTY");
        RegimeSnapshot stale = tracker.onSnapshot(new Snap().set("spot", 25700.0).set("structure.dayOpen", 25700.0)
                .set("structure.atr3m", 12.0).at(DAY, LocalTime.of(10, 0), 75.0, 2.0));
        assertThat(stale.quality()).isEqualTo(RegimeSnapshot.STALE);
        RegimeSnapshot noSpot = tracker.onSnapshot(new Snap().set("structure.dayOpen", 25700.0)
                .set("structure.atr3m", 12.0).at(DAY, LocalTime.of(10, 1), 1.0, 2.0));
        assertThat(noSpot.quality()).isEqualTo(RegimeSnapshot.MISSING);
        assertThat(noSpot.spotVsOpenPct()).isNaN();
        assertThat(noSpot.vix()).isNaN();                    // never fabricated
        RegimeSnapshot noAtr = tracker.onSnapshot(new Snap().set("spot", 25700.0).at(DAY, LocalTime.of(10, 2), 1.0, 2.0));
        assertThat(noAtr.quality()).isEqualTo(RegimeSnapshot.MISSING);
        assertThat(noAtr.dayMoveAtr()).isNaN();
    }

    @Test
    void newSessionStartsClean() {
        RegimeTracker tracker = new RegimeTracker("NIFTY");
        day(DAY, 0.05).forEach(tracker::onSnapshot);
        RegimeSnapshot next = null;
        for (FeatureSnapshot s : day(DAY.plusDays(1), 0.05)) {
            RegimeSnapshot r = tracker.onSnapshot(s);
            if (r != null) {
                next = r;
                break;
            }
        }
        assertThat(next.session()).isEqualTo(DAY.plusDays(1));
        assertThat(next.barsSeen()).isEqualTo(1);
        assertThat(next.obsTime().atZone(MarketTime.IST).toLocalTime()).isEqualTo(LocalTime.of(9, 16));
        assertThat(next.er30()).isNaN();
    }

    @Test
    void expiryDayAndWrongUnderlying() {
        RegimeTracker tracker = new RegimeTracker("NIFTY");
        RegimeSnapshot r = tracker.onSnapshot(new Snap().set("spot", 25700.0).set("structure.dayOpen", 25700.0)
                .set("structure.atr3m", 12.0).set("regime.expiry", "2026-12-07").set("regime.dteTradingDays", 0)
                .at(DAY, LocalTime.of(11, 0), 1.0, 2.0));
        assertThat(r.expiryDay()).isTrue();
        RegimeSnapshot unknown = tracker.onSnapshot(new Snap().set("spot", 25700.0).set("regime.dteTradingDays", 0)
                .at(DAY, LocalTime.of(11, 1), 1.0, 2.0));
        assertThat(unknown.expiryDay()).as("no expiry known: null, not false or true").isNull();
        assertThat(unknown.dteTradingDays()).isEqualTo(-1);
        assertThatThrownBy(() -> tracker.onSnapshot(new Snap().set("underlying", "SENSEX").set("spot", 1.0)
                .at(DAY, LocalTime.of(11, 1), 1.0, 2.0))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void outsideMarketMinutesNothing() {
        RegimeTracker tracker = new RegimeTracker("NIFTY");
        assertThat(tracker.onSnapshot(new Snap().set("spot", 25700.0).at(DAY, LocalTime.of(9, 15, 30), 1.0, 2.0))).isNull();
        assertThat(tracker.onSnapshot(new Snap().set("spot", 25700.0).at(DAY, LocalTime.of(15, 31), 1.0, 2.0))).isNull();
    }

    @Test
    void handComputedEfficiencyRatioVolatilityAndAdx() {
        RegimeTracker er = new RegimeTracker("NIFTY");
        for (double c : new double[] {100, 101, 100, 102}) {
            er.addBarForTest(c, c, c);
        }
        assertThat(er.efficiencyRatio(3)).isCloseTo(0.5, org.assertj.core.data.Offset.offset(1e-12));   // |102-100| / (1+1+2)

        RegimeTracker rv = new RegimeTracker("NIFTY");
        for (double c : new double[] {100, 101, 100}) {
            rv.addBarForTest(c, c, c);
        }
        // returns +ln(1.01), ln(100/101): sample sd = ln(1.01)·√2, annualised by √(252 × 375)
        assertThat(rv.realisedVol(2)).isCloseTo(Math.log(1.01) * Math.sqrt(2) * Math.sqrt(252.0 * 375), org.assertj.core.data.Offset.offset(1e-9));
        assertThat(rv.realisedVol(2)).isCloseTo(4.3259, org.assertj.core.data.Offset.offset(1e-3));

        RegimeTracker up = new RegimeTracker("NIFTY"), down = new RegimeTracker("NIFTY"), flat = new RegimeTracker("NIFTY");
        for (int i = 0; i < 40; i++) {
            up.addBarForTest(10 + i, 9 + i, 9.5 + i);          // every bar one point higher: +DM only
            down.addBarForTest(100 - i, 99 - i, 99.5 - i);
            flat.addBarForTest(10, 9, 9.5);                    // identical bars: no directional movement
        }
        assertThat(up.adx(14)).isCloseTo(100.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(down.adx(14)).isCloseTo(100.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(flat.adx(14)).isZero();
        assertThat(up.adx(20)).isEqualTo(100.0);               // 40 bars = 2 × 20: just enough
        assertThat(up.adx(21)).isNaN();
    }

    @Test
    void aFeedGapAddsNoBarAndIsCounted() {
        List<FeatureSnapshot> snaps = new ArrayList<>(day(DAY, 0.05));
        // 10:30 and 10:31: no tick in the minutes that ended (spot 90 s old), the same old bar repeated
        for (int i = 0; i < snaps.size(); i++) {
            LocalTime t = snaps.get(i).time().atZone(MarketTime.IST).toLocalTime();
            if (t.equals(LocalTime.of(10, 30)) || t.equals(LocalTime.of(10, 31))) {
                snaps.set(i, new Snap().set("spot", 25710.0).set("structure.dayOpen", 25700.0).set("structure.atr3m", 12.0)
                        .set("structure.lastMinuteHigh", 25714.0).set("structure.lastMinuteLow", 25706.0)
                        .set("structure.lastMinuteClose", 25710.0).at(DAY, t, 90.0, 2.0));
            }
        }
        List<RegimeSnapshot> out = run(snaps);
        RegimeSnapshot at1030 = out.stream().filter(r -> r.obsTime().atZone(MarketTime.IST).toLocalTime()
                .equals(LocalTime.of(10, 30))).findFirst().orElseThrow();
        RegimeSnapshot at1032 = out.stream().filter(r -> r.obsTime().atZone(MarketTime.IST).toLocalTime()
                .equals(LocalTime.of(10, 32))).findFirst().orElseThrow();
        assertThat(at1030.quality()).isEqualTo(RegimeSnapshot.STALE);
        assertThat(at1030.gapMinutes60()).as("counted after the minute is observed").isZero();
        assertThat(at1032.gapMinutes60()).isEqualTo(2);
        assertThat(at1032.barsSeen()).isEqualTo(at1030.barsSeen() + 1);   // 10:30 and 10:31 added nothing, 10:32 one
        RegimeSnapshot at1132 = out.stream().filter(r -> r.obsTime().atZone(MarketTime.IST).toLocalTime()
                .equals(LocalTime.of(11, 32))).findFirst().orElseThrow();
        assertThat(at1132.gapMinutes60()).as("out of the 60-minute window").isZero();
    }

    @Test
    void straddleOnlyWhenBothLegsShareAStrike() {
        GammaFeatures g = new Snap().set("gamma.atmCeStrike", 25700.0).set("gamma.atmPeStrike", 25750.0)
                .set("gamma.atmCeMid", 80.0).set("gamma.atmPeMid", 85.0).at(DAY, LocalTime.NOON, 1, 1).gamma();
        assertThat(RegimeTracker.straddleMid(g)).isNaN();
    }

    /** Builds snapshots: every field unknown (NaN / 0 / false / null) unless set. */
    static final class Snap {
        private final Map<String, Object> values = new HashMap<>();

        Snap set(String path, Object value) {
            values.put(path, value);
            return this;
        }

        FeatureSnapshot at(LocalDate session, LocalTime time, double spotAge, double optionAge) {
            return new FeatureSnapshot(session.atTime(time).atZone(MarketTime.IST).toInstant(),
                    (String) values.getOrDefault("underlying", "NIFTY"), session, "MIDDAY",
                    (double) values.getOrDefault("spot", Double.NaN), spotAge, 0, optionAge,
                    build(StructureFeatures.class, "structure."), build(FuturesFeatures.class, "futures."),
                    build(OptionsFeatures.class, "options."), build(BreadthFeatures.class, "breadth."),
                    build(RegimeFeatures.class, "regime."), build(CasFeatures.class, "cas."),
                    build(LevelFeatures.class, "levels."), build(BookFeatures.class, "book."),
                    build(PremiumFeatures.class, "premium."), build(VolatilityFeatures.class, "volatility."),
                    build(CompressionFeatures.class, "compression."), build(GammaFeatures.class, "gamma."),
                    build(RetestFeatures.class, "retest."), build(CueFeatures.class, "cues."),
                    build(PreOpenFeatures.class, "preopen."), "hash", "exch");
        }

        private <T extends Record> T build(Class<T> type, String prefix) {
            RecordComponent[] components = type.getRecordComponents();
            Object[] args = new Object[components.length];
            Class<?>[] types = new Class<?>[components.length];
            for (int i = 0; i < components.length; i++) {
                Class<?> t = components[i].getType();
                types[i] = t;
                Object value = values.get(prefix + components[i].getName());
                if (value == null) {
                    value = t == double.class ? Double.NaN : t == int.class ? 0 : t == long.class ? 0L
                            : t == boolean.class ? false : null;
                } else if (t == double.class && value instanceof Number n) {
                    value = n.doubleValue();
                } else if (t == int.class && value instanceof Number n) {
                    value = n.intValue();
                } else if (t == long.class && value instanceof Number n) {
                    value = n.longValue();
                }
                args[i] = value;
            }
            try {
                Constructor<T> constructor = type.getDeclaredConstructor(types);
                return constructor.newInstance(args);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
