package com.autotrade.lab;

import com.autotrade.config.ThresholdConfig;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Trading days and scheduled events, from the exchange file's {@code holidays} and {@code events} lists. */
public final class LabCalendar {

    private final Set<LocalDate> holidays = new HashSet<>();
    private final Set<LocalDate> events = new HashSet<>();

    public LabCalendar(ThresholdConfig exchangeFile) {
        if (exchangeFile.has("holidays")) {
            for (Object o : (List<?>) exchangeFile.get("holidays")) {
                holidays.add(LocalDate.parse(String.valueOf(o)));
            }
        }
        if (exchangeFile.has("events")) {
            for (Object o : (List<?>) exchangeFile.get("events")) {
                if (o instanceof Map<?, ?> m && m.get("date") != null) {
                    events.add(LocalDate.parse(String.valueOf(m.get("date"))));
                }
            }
        }
    }

    public LabCalendar(Set<LocalDate> holidays, Set<LocalDate> events) {
        this.holidays.addAll(holidays);
        this.events.addAll(events);
    }

    public boolean isSession(LocalDate d) {
        return d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY && !holidays.contains(d);
    }

    public boolean isEventDay(LocalDate d) {
        return events.contains(d);
    }

    /** The trading day {@code n} sessions before {@code expiry}. */
    public LocalDate sessionsBefore(LocalDate expiry, int n) {
        LocalDate d = expiry;
        int k = 0;
        while (k < n) {
            d = d.minusDays(1);
            if (isSession(d)) {
                k++;
            }
        }
        return d;
    }

    /** Trading sessions after {@code day} up to and including {@code expiry}. */
    public int sessionsLeft(LocalDate day, LocalDate expiry) {
        int k = 0;
        for (LocalDate d = day.plusDays(1); !d.isAfter(expiry); d = d.plusDays(1)) {
            if (isSession(d)) {
                k++;
            }
        }
        return k;
    }
}
