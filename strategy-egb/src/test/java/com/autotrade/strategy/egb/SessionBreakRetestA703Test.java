package com.autotrade.strategy.egb;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.autotrade.strategy.OrderIntent;
import com.autotrade.strategy.PositionView;
import com.autotrade.strategy.Strategies;
import com.autotrade.strategy.Strategy;

/**
 * A-703 sbr-v28 key (setup.swing_min_touches) on sbr-v1's frame. A synthetic morning: the 09:40 bar's high 25,060 becomes a session-high swing
 * line (major, one touch) at the 09:50 close, the 10:05 close 25,075 breaks it (buffer 7.56, EM 252), the 10:10 bar retests
 * (low 25,065) and closes 25,085: v1 buys the call at 10:10, before the 10:15 first-hour lines exist.
 */
class SessionBreakRetestA703Test {

    private static final String[][] BARS = {{"09:20", "25020", "24990", "25000"}, {"09:25", "25030", "25000", "25020"},
            {"09:30", "25035", "25010", "25025"}, {"09:35", "25040", "25015", "25030"}, {"09:40", "25060", "25025", "25040"},
            {"09:45", "25040", "25010", "25020"}, {"09:50", "25030", "25000", "25010"}, {"09:55", "25035", "25005", "25025"},
            {"10:00", "25045", "25020", "25040"}, {"10:05", "25080", "25045", "25075"}, {"10:10", "25090", "25065", "25085"}};

    @TempDir
    Path dir;
    private double atr3m = Double.NaN;

    private Strategy v1With(String extra) throws IOException {
        String v1 = Files.readString(Path.of("..", "config", "strategy", "session-break-retest.v1.yaml"));
        assertThat(v1).contains("  max_entries_per_day: 2\n");
        Path f = dir.resolve("session-break-retest.v1.yaml");
        Files.writeString(f, v1.replace("  max_entries_per_day: 2\n", "  max_entries_per_day: 2\n" + extra));
        return Strategies.load(f).create("NIFTY", Snapshots.SESSION);
    }

    /** The minute of the first order, or null. */
    private LocalTime firstEntry(Strategy strategy) {
        for (String[] b : BARS) {
            LocalTime end = LocalTime.parse(b[0]);
            for (int k = 4; k >= 0; k--) {
                double c = Double.parseDouble(b[3]);
                Snapshots s = new Snapshots().set("spot", c).set("structure.dayOpen", 25000.0).set("structure.pdh", 25200.0)
                        .set("structure.lastMinuteHigh", Double.parseDouble(b[1]))
                        .set("structure.lastMinuteLow", Double.parseDouble(b[2])).set("structure.lastMinuteClose", c)
                        .set("structure.atr3m", atr3m).set("volatility.vix", 16.0).set("options.expiry", "2026-09-29");
                List<OrderIntent> o = strategy.decide(s.at(end.minusMinutes(k).toString()), PositionView.FLAT).orders();
                if (!o.isEmpty()) {
                    return end.minusMinutes(k);
                }
            }
        }
        return null;
    }

    @Test
    void swingMinTouchesSkipsTheBreakOfAOneTouchSwing() throws IOException {
        assertThat(firstEntry(v1With(""))).as("v1 trades the one-touch swing break").isEqualTo(LocalTime.of(10, 10));
        assertThat(firstEntry(v1With("  swing_min_touches: 1\n"))).as("1 = today's behaviour").isEqualTo(LocalTime.of(10, 10));
        assertThat(firstEntry(v1With("  swing_min_touches: 2\n"))).as("one touch < 2: not traded").isNull();
    }
}
