package com.autotrade.strategy.egb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.autotrade.strategy.Decision;
import com.autotrade.strategy.OptionSide;
import com.autotrade.strategy.OrderIntent;
import com.autotrade.strategy.PositionView;
import com.autotrade.strategy.Strategies;
import com.autotrade.strategy.Strategy;

/** A-751: the 1-hour sweep and reclaim (swr-v1). Snapshots at t carry the close of minute t-1; ATR3m 20. */
class SweepReclaimTest {

    private static final class Day {
        final Strategy strategy;
        double high = Double.NaN, low = Double.NaN;

        Day(Path file) {
            strategy = Strategies.load(file).create("NIFTY", Snapshots.SESSION);
        }

        Decision at(LocalTime t, double spot, PositionView p) {
            high = Double.isNaN(high) ? spot : Math.max(high, spot);
            low = Double.isNaN(low) ? spot : Math.min(low, spot);
            return strategy.decide(new Snapshots().set("spot", spot).set("structure.dayHigh", high).set("structure.dayLow", low)
                    .set("structure.atr3m", 20.0).set("regime.dteTradingDays", 1).at(t.toString()), p);
        }
    }

    private static final Path V1 = Path.of("..", "config", "strategy", "sweep-reclaim.v1.yaml");

    /**
     * 09:15-10:15: 22,600 / 22,650 alternating with one 22,800 print (hour high 22,800, low 22,600). Then a bearish 10:15
     * candle (opens 22,650: the CISD level), the 10:20 candle sweeps the low (22,595) and closes back above 22,600.
     */
    private static List<Double> hourThenSweep() {
        List<Double> m = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            m.add(i == 15 ? 22800.0 : 22600.0 + (i % 2) * 50);
        }
        m.addAll(List.of(22640.0, 22630.0, 22625.0, 22620.0, 22615.0));    // 10:15 candle: bearish, opens at 22,650
        m.addAll(List.of(22610.0, 22598.0, 22595.0, 22602.0, 22605.0));    // 10:20 candle: the sweep of 22,600, back inside
        return m;
    }

    private static List<Decision> feed(Day d, List<Double> minutes) {
        List<Decision> out = new ArrayList<>();
        LocalTime t = LocalTime.of(9, 16);
        for (double spot : minutes) {
            out.add(d.at(t, spot, PositionView.FLAT));
            t = t.plusMinutes(1);
        }
        return out;
    }

    @Test
    void buysTheCallOnTheRetestAfterTheCisdCloseAndStopsBeyondTheSweep() {
        Day d = new Day(V1);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));    // 10:25 candle closes above 22,650: the CISD
        List<Decision> before = feed(d, m);
        assertThat(before).allSatisfy(x -> assertThat(x.orders()).isEmpty());
        assertThat(d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT).orders()).as("not back at 22,650 yet").isEmpty();
        Decision entry = d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT);   // the retest: R:R (22,795-22,648)/(22,648-22,590)
        assertThat(entry.orders()).singleElement().satisfies(o -> {
            assertThat(o.side()).isEqualTo(OptionSide.CE);
            assertThat(o.reason()).isEqualTo("SWEEP_RECLAIM_LOW");
        });
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 33), 22591, holding).orders()).as("inside the 0.25 ATR buffer").isEmpty();
        assertThat(d.at(LocalTime.of(10, 34), 22589, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("STOP");       // 22,595 - 0.25 x 20 = 22,590
    }

    @Test
    void targetsJustShortOfTheHourHigh() {
        Day d = new Day(V1);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).hasSize(1);
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 40), 22794, holding).orders()).isEmpty();
        assertThat(d.at(LocalTime.of(10, 41), 22795, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("TARGET");     // 22,800 - 0.25 x 20
    }

    @Test
    void aCloseBelowTheSweepBeforeTheCisdCancelsIt() {
        Day d = new Day(V1);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22600.0, 22590.0, 22585.0, 22588.0, 22590.0));    // 10:25 candle closes below the sweep's 22,595
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));    // then above 22,650: too late
        feed(d, m);
        assertThat(d.at(LocalTime.of(10, 37), 22648, PositionView.FLAT).orders()).isEmpty();
    }

    @Test
    void skipsTheRetestBelowTheMinimumRewardToRisk() throws Exception {
        Day d = new Day(V1);
        List<Double> m = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            m.add(22600.0 + (i % 2) * 50);                                  // hour high only 22,650: no room for 1:2
        }
        m.addAll(List.of(22640.0, 22630.0, 22625.0, 22620.0, 22615.0));
        m.addAll(List.of(22610.0, 22598.0, 22595.0, 22602.0, 22605.0));
        m.addAll(List.of(22620.0, 22630.0, 22635.0, 22645.0, 22652.0));    // the CISD close above 22,650
        feed(d, m);
        Decision retest = d.at(LocalTime.of(10, 31), 22648, PositionView.FLAT);
        assertThat(retest.orders()).isEmpty();
        assertThat(retest.ce().conditions()).containsEntry("retest_up_rr_ok", false);
    }

    @Test
    void refusesANonPositiveRewardToRisk(@TempDir Path dir) throws Exception {
        Path bad = dir.resolve("sweep-reclaim.v99.yaml");
        Files.writeString(bad, Files.readString(V1).replace("version: swr-v1", "version: swr-v99")
                .replace("min_reward_risk: 2.0", "min_reward_risk: 0"));
        assertThatThrownBy(() -> Strategies.load(bad).create("NIFTY", Snapshots.SESSION))
                .hasStackTraceContaining("min_reward_risk");
    }

    @Test
    void v3PutsTheTargetOneAtrBeyondTheHourHighAndKeepsTheEntry(@TempDir Path dir) throws Exception {
        Path v3 = dir.resolve("sweep-reclaim.v3.yaml");
        Files.writeString(v3, Files.readString(V1).replace("version: swr-v1", "version: swr-v3")
                .replace("  min_reward_risk: 2.0", "  min_reward_risk: 2.0\n  target_beyond_atr: 1.0"));
        Day d = new Day(v3);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).as("same entry as v1").hasSize(1);
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 40), 22795, holding).orders()).as("v1's target is no longer the exit").isEmpty();
        assertThat(d.at(LocalTime.of(10, 41), 22819, holding).orders()).isEmpty();
        assertThat(d.at(LocalTime.of(10, 42), 22820, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("TARGET");     // 22,800 + 1 x 20
    }

    @Test
    void refusesANegativeTargetBeyond(@TempDir Path dir) throws Exception {
        Path bad = dir.resolve("sweep-reclaim.v98.yaml");
        Files.writeString(bad, Files.readString(V1).replace("version: swr-v1", "version: swr-v98")
                .replace("  min_reward_risk: 2.0", "  min_reward_risk: 2.0\n  target_beyond_atr: -1"));
        assertThatThrownBy(() -> Strategies.load(bad).create("NIFTY", Snapshots.SESSION))
                .hasStackTraceContaining("target_beyond_atr");
    }

    @Test
    void a754ExitStopIsWiderButTheEntryIsUnchanged(@TempDir Path dir) throws Exception {
        Path v13 = dir.resolve("sweep-reclaim.v13.yaml");
        Files.writeString(v13, Files.readString(V1).replace("version: swr-v1", "version: swr-v13")
                .replace("  min_reward_risk: 2.0", "  min_reward_risk: 2.0\n  exit_stop_buffer_atr: 1.5"));
        Day d = new Day(v13);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).as("same entry as v1 (1:2 on the 0.25 ATR stop)").hasSize(1);
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 33), 22589, holding).orders()).as("v1's stop 22,590 no longer exits").isEmpty();
        assertThat(d.at(LocalTime.of(10, 34), 22566, holding).orders()).isEmpty();
        assertThat(d.at(LocalTime.of(10, 35), 22564, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("STOP");       // 22,595 - 1.5 x 20 = 22,565
    }

    @Test
    void a754RefusesANegativeExitStopBuffer(@TempDir Path dir) throws Exception {
        Path bad = dir.resolve("sweep-reclaim.v97.yaml");
        Files.writeString(bad, Files.readString(V1).replace("version: swr-v1", "version: swr-v97")
                .replace("  min_reward_risk: 2.0", "  min_reward_risk: 2.0\n  exit_stop_buffer_atr: -0.5"));
        assertThatThrownBy(() -> Strategies.load(bad).create("NIFTY", Snapshots.SESSION))
                .hasStackTraceContaining("exit_stop_buffer_atr");
    }

    private static Path v2With(Path dir, String name, String exitLine) throws Exception {
        Path f = dir.resolve(name);
        Files.writeString(f, Files.readString(V1).replace("version: swr-v1", "version: " + name.replace("sweep-reclaim.v", "swr-v").replace(".yaml", ""))
                .replace("exits:\n", "exits:\n  use_target: false\n" + exitLine));
        return f;
    }

    @Test
    void a755MovesTheStopToTheEntryAfterOneR(@TempDir Path dir) throws Exception {
        Day d = new Day(v2With(dir, "sweep-reclaim.v15.yaml", "  breakeven_after_r: 1.0\n"));
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).hasSize(1);   // entry 22,648, stop 22,590: R 58
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 33), 22640, holding).orders()).as("below entry, not armed yet").isEmpty();
        assertThat(d.at(LocalTime.of(10, 34), 22705, holding).orders()).as("+0.98R: not armed").isEmpty();
        assertThat(d.at(LocalTime.of(10, 35), 22647, holding).orders()).as("still not armed").isEmpty();
        assertThat(d.at(LocalTime.of(10, 36), 22706, holding).orders()).as("+1R: armed, no exit").isEmpty();
        assertThat(d.at(LocalTime.of(10, 37), 22900, holding).orders()).as("no target in v2").isEmpty();
        assertThat(d.at(LocalTime.of(10, 38), 22648, holding).orders()).as("at the entry: not through it").isEmpty();
        assertThat(d.at(LocalTime.of(10, 39), 22647, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("BREAKEVEN");
    }

    @Test
    void a755WithoutTheKeyTheV2StopIsUnchanged(@TempDir Path dir) throws Exception {
        Day d = new Day(v2With(dir, "sweep-reclaim.v2.yaml", ""));
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).hasSize(1);
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 33), 22720, holding).orders()).isEmpty();
        assertThat(d.at(LocalTime.of(10, 34), 22600, holding).orders()).as("back below the entry: v2 holds").isEmpty();
        assertThat(d.at(LocalTime.of(10, 35), 22589, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("STOP");
    }

    @Test
    void a755RefusesANonPositiveBreakeven(@TempDir Path dir) throws Exception {
        Path bad = v2With(dir, "sweep-reclaim.v96.yaml", "  breakeven_after_r: 0\n");
        assertThatThrownBy(() -> Strategies.load(bad).create("NIFTY", Snapshots.SESSION)).hasStackTraceContaining("breakeven_after_r");
    }

    @Test
    void a756TrailsOneRBehindTheBestCloseOnceTwoRIsReached(@TempDir Path dir) throws Exception {
        Day d = new Day(v2With(dir, "sweep-reclaim.v16.yaml", "  trail_after_r: 2.0\n  trail_distance_r: 1.0\n"));
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        feed(d, m);
        d.at(LocalTime.of(10, 31), 22655, PositionView.FLAT);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).hasSize(1);   // entry 22,648, stop 22,590: R 58
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 33), 22763, holding).orders()).as("+1.98R: not armed").isEmpty();
        assertThat(d.at(LocalTime.of(10, 34), 22700, holding).orders()).as("not armed: a 1.1R pullback holds").isEmpty();
        assertThat(d.at(LocalTime.of(10, 35), 22880, holding).orders()).as("+4R: armed, best").isEmpty();
        assertThat(d.at(LocalTime.of(10, 36), 22822, holding).orders()).as("exactly 1R back: holds").isEmpty();
        assertThat(d.at(LocalTime.of(10, 37), 22821, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("R_TRAIL");
    }

    @Test
    void a756NeedsBothTrailKeys(@TempDir Path dir) throws Exception {
        Path bad = v2With(dir, "sweep-reclaim.v95.yaml", "  trail_after_r: 2.0\n");
        assertThatThrownBy(() -> Strategies.load(bad).create("NIFTY", Snapshots.SESSION)).hasStackTraceContaining("trail_distance_r");
    }

    private static final Path V18 = Path.of("..", "config", "strategy", "sweep-reclaim.v18.yaml");

    @Test
    void a760BuysOnTheCisdCloseWithoutWaitingForARetest() {
        Day d = new Day(V18);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));    // the 10:25 candle closes 22,662 above the CISD 22,650
        List<Decision> out = feed(d, m);
        assertThat(out.subList(0, out.size() - 1)).allSatisfy(x -> assertThat(x.orders()).isEmpty());
        assertThat(out.get(out.size() - 1).orders()).as("10:30: the CISD close is the entry (risk 72 = 3.6 ATR, rr 1.85)")
                .singleElement().satisfies(o -> {
                    assertThat(o.side()).isEqualTo(OptionSide.CE);
                    assertThat(o.reason()).isEqualTo("SWEEP_RECLAIM_LOW");
                });
        PositionView holding = new PositionView(true, OptionSide.CE, 1, 50, null, 52);
        assertThat(d.at(LocalTime.of(10, 31), 22591, holding).orders()).isEmpty();
        assertThat(d.at(LocalTime.of(10, 32), 22589, holding).orders()).singleElement()
                .extracting(OrderIntent::reason).isEqualTo("STOP");       // v1's stop: 22,595 - 0.25 x 20
    }

    @Test
    void a760SkipsACisdCloseWhoseStopIsTooNear(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("sweep-reclaim.v18.yaml");
        Files.writeString(f, Files.readString(V18).replace("min_risk_atr: 1.5", "min_risk_atr: 4.0"));
        Day d = new Day(f);
        List<Double> m = hourThenSweep();
        m.addAll(List.of(22620.0, 22640.0, 22655.0, 22660.0, 22662.0));
        List<Decision> out = feed(d, m);
        Decision last = out.get(out.size() - 1);
        assertThat(last.orders()).as("risk 3.6 ATR < 4").isEmpty();
        assertThat(last.ce().conditions()).containsEntry("cisd_up_ok", false);
        assertThat(d.at(LocalTime.of(10, 32), 22648, PositionView.FLAT).orders()).as("no retest entry afterwards").isEmpty();
    }

    @Test
    void allA752VersionsLoad() {
        for (int v = 1; v <= 18; v++) {
            Path f = Path.of("..", "config", "strategy", "sweep-reclaim.v" + v + ".yaml");
            assertThat(Strategies.load(f).create("NIFTY", Snapshots.SESSION).id()).isEqualTo("sweep-reclaim");
        }
    }

    /** The live-set file (4 Dec 2026): swr-v15 at half budget, every rule the same. */
    @Test
    void v15hIsV15AtHalfBudget() {
        Path dir = Path.of("..", "config", "strategy");
        var v15 = com.autotrade.config.ThresholdConfig.load(dir.resolve("sweep-reclaim.v15.yaml"));
        var v15h = com.autotrade.config.ThresholdConfig.load(dir.resolve("sweep-reclaim.v15h.yaml"));
        assertThat(v15h.version()).isEqualTo("swr-v15h");
        assertThat(v15h.getDouble("position.premium_budget")).isEqualTo(v15.getDouble("position.premium_budget") / 2);
        java.util.Map<String, Object> a = new java.util.HashMap<>(v15.tree()), b = new java.util.HashMap<>(v15h.tree());
        for (var m : java.util.List.of(a, b)) {
            m.remove("version");
            m.remove("source");
            m.remove("position");
        }
        assertThat(b).isEqualTo(a);
        java.util.Map<String, Object> pa = new java.util.HashMap<>(v15.getMap("position")), pb = new java.util.HashMap<>(v15h.getMap("position"));
        pa.remove("premium_budget");
        pb.remove("premium_budget");
        assertThat(pb).isEqualTo(pa);
        assertThat(Strategies.load(dir.resolve("sweep-reclaim.v15h.yaml")).create("NIFTY", Snapshots.SESSION)).isNotNull();
    }
}
