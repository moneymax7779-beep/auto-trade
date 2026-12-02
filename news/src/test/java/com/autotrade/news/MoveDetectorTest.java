package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;

class MoveDetectorTest {

    /** A session of 1-minute bars: a random walk with 0.03 % steps, volume ~1,000 a minute, VIX ~15. */
    private static List<MoveDetector.Bar> day(long seed) {
        Random r = new Random(seed);
        List<MoveDetector.Bar> out = new ArrayList<>();
        double p = 24_000, vix = 15;
        for (LocalTime m = LocalTime.of(9, 15); !m.isAfter(LocalTime.of(15, 29)); m = m.plusMinutes(1)) {
            p *= 1 + r.nextGaussian() * 0.0003;
            vix *= 1 + r.nextGaussian() * 0.002;
            out.add(new MoveDetector.Bar(m, p, 800 + r.nextInt(400), vix));
        }
        return out;
    }

    private static MoveDetector.Baseline baseline() {
        List<List<MoveDetector.Bar>> days = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            days.add(day(i));
        }
        return MoveDetector.Baseline.of(days);
    }

    @Test
    void anOrdinaryMinuteIsNotAMoveAndASharpDropIs() {
        MoveDetector.Baseline b = baseline();
        assertThat(b.days()).isEqualTo(20);
        List<MoveDetector.Bar> today = new ArrayList<>(day(99).subList(0, 60));      // to 10:14
        assertThat(MoveDetector.evaluate(today, b, true)).isEmpty();
        MoveDetector.Bar last = today.getLast();
        today.add(new MoveDetector.Bar(last.minute().plusMinutes(1), last.future() * 0.996, 5_000, last.vix() * 1.08));
        var move = MoveDetector.evaluate(today, b, true);
        assertThat(move).hasValueSatisfying(m -> {
            assertThat(m.kind()).isEqualTo(MoveDetector.Kind.PRICE);
            assertThat(m.change()).as("the change that fired, with its sign").isLessThan(-0.003);
            assertThat(m.points()).isLessThan(-70);
            assertThat(m.threshold()).isGreaterThanOrEqualTo(m.window() == 1 ? 0.0012 : 0.0025);
        });
        String text = Messages.move(java.util.Map.of("NIFTY", move.get()), List.of(), List.of());
        assertThat(text.lines().findFirst().orElseThrow()).startsWith("NIFTY fut −").contains(" pts (−").contains(" to ");
        assertThat(text).contains("No market news in the 20 minutes before it.");
    }

    @Test
    void withoutHistoryTheFloorsAreRaised() {
        MoveDetector.Baseline none = MoveDetector.Baseline.of(List.of());
        assertThat(none.threshold(MoveDetector.Metric.RET5, LocalTime.of(10, 0))).isEqualTo(0.0025 * 1.5);
        assertThat(none.threshold(MoveDetector.Metric.VOLUME, LocalTime.of(10, 0))).isInfinite();
    }

    @Test
    void aGapInTheDataIsNotAMove() {
        MoveDetector.Baseline b = baseline();
        List<MoveDetector.Bar> today = new ArrayList<>(day(7).subList(0, 30));
        MoveDetector.Bar last = today.getLast();
        today.add(new MoveDetector.Bar(last.minute().plusMinutes(20), last.future() * 0.99, 900, last.vix()));
        assertThat(MoveDetector.evaluate(today, b, true)).isEmpty();
    }
}
