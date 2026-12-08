package com.autotrade.trading;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * Where the index charts end each day (display only): the server side of the UI's {@code chartDayEnd}
 * (ui/src/components/chartView.ts, CHART_ENDS). 15:30 before CAS 2.0; from 7 Dec 2026 15:41, a minute after the closing
 * auction's last order minute, so the auction and its close (8 Dec: 15:40:13) are on the chart. The OI tape, PCR,
 * surges and levels read their ticks up to it, so their panes run as far as the chart does. {@code ExchangeChartEndTest}
 * checks this table and the UI's against the exchange files the engine lists.
 */
final class ChartDay {

    static final LocalTime DEFAULT_END = LocalTime.of(15, 30);
    /** From each date on, the charts end at this minute. */
    private static final NavigableMap<LocalDate, LocalTime> ENDS = new TreeMap<>(Map.of(
            LocalDate.of(2026, 12, 7), LocalTime.of(15, 41)));
    /** The latest end of any day (the OI tape's per-step arrays are this long). */
    static final LocalTime LATEST = ENDS.values().stream().max(LocalTime::compareTo).orElse(DEFAULT_END);

    private ChartDay() {
    }

    /** The minute {@code day}'s charts end. */
    static LocalTime end(LocalDate day) {
        Map.Entry<LocalDate, LocalTime> e = ENDS.floorEntry(day);
        return e == null ? DEFAULT_END : e.getValue();
    }

    /**
     * How far {@code day}'s charts can be read at {@code now}: its end once that has passed (with the capture's write lag,
     * {@link OiTapeController#WRITE_LAG}), else the minute reached so far. A value computed with less than its end is not
     * kept as the finished day.
     */
    static LocalTime readTo(LocalDate day, java.time.Instant now) {
        java.time.ZoneId ist = com.autotrade.core.time.MarketTime.IST;
        java.time.Instant written = now.minus(OiTapeController.WRITE_LAG);
        if (!written.isBefore(day.atTime(end(day)).atZone(ist).toInstant())) {
            return end(day);
        }
        if (written.isBefore(day.atStartOfDay(ist).toInstant())) {
            return LocalTime.MIN;
        }
        return LocalTime.ofInstant(written, ist).truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    }

    /** Whether a value computed to {@code until} (its "until", HH:mm) holds the whole of {@code day}'s chart. */
    static boolean whole(LocalDate day, Object until) {
        return end(day).toString().equals(until);
    }

    /** The table, for the test that checks it against the exchange files. */
    static NavigableMap<LocalDate, LocalTime> ends() {
        return java.util.Collections.unmodifiableNavigableMap(ENDS);
    }
}
