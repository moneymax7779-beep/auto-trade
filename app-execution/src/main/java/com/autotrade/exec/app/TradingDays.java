package com.autotrade.exec.app;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.Yaml;

/**
 * Whether a date has a session: a weekday that is not in the exchange file's {@code holidays} (the same file trading-core
 * runs on). An unreadable file means no holidays are known: every weekday counts (a message too many, never one missed).
 */
@Component
class TradingDays {

    private static final Logger log = LoggerFactory.getLogger(TradingDays.class);

    private final Set<LocalDate> holidays;

    /**
     * {@code files}: one path or a comma-separated list, as trading-core's {@code exchange-file} (each version by its
     * effective date, 8 Dec 2026). The holidays are the newest file's (latest {@code effective_from}), the list
     * trading-core's calendar uses, so the login links and the sessions agree on which days trade. A list read as one
     * path would not be found and every weekday would silently count as a session.
     */
    TradingDays(@Value("${autotrade.execution.exchange-file:config/exchange/nse-bse-sessions.v3.yaml}") String files) {
        this.holidays = load(newest(java.util.Arrays.stream(files.split(",")).map(String::strip).filter(f -> !f.isEmpty())
                .map(Path::of).toList()));
    }

    /** The file with the latest {@code effective_from} (a file without one counts as the oldest); the last on a tie. */
    static Path newest(List<Path> files) {
        Path best = files.isEmpty() ? Path.of("") : files.getFirst();
        String bestFrom = "";
        for (Path file : files) {
            String from = effectiveFrom(file);
            if (from.compareTo(bestFrom) >= 0) {
                best = file;
                bestFrom = from;
            }
        }
        return best;
    }

    private static String effectiveFrom(Path file) {
        try (Reader in = Files.newBufferedReader(file)) {
            Object root = new Yaml().load(in);
            Object from = root instanceof Map<?, ?> m ? m.get("effective_from") : null;
            return from instanceof java.util.Date d ? d.toInstant().atZone(java.time.ZoneOffset.UTC).toLocalDate().toString()
                    : from == null ? "" : from.toString().strip();
        } catch (IOException | RuntimeException e) {
            return "";                                         // unreadable: load() warns when it is the one chosen
        }
    }

    boolean isTradingDay(LocalDate day) {
        return day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY
                && !holidays.contains(day);
    }

    /**
     * Review 2 Dec 2026: what the exchange file is missing on {@code today}, or null. A year with no holiday listed means
     * the file was not updated for it (every weekday would count as a session); from 1 December the next year is checked
     * too, since NSE publishes its list in December.
     */
    String calendarGap(LocalDate today) {
        return calendarGap(holidays, today);
    }

    static String calendarGap(Set<LocalDate> holidays, LocalDate today) {
        List<Integer> missing = new java.util.ArrayList<>();
        missing.add(today.getYear());
        if (today.getMonthValue() == 12) {
            missing.add(today.getYear() + 1);
        }
        missing.removeIf(year -> holidays.stream().anyMatch(d -> d.getYear() == year));
        if (missing.isEmpty()) {
            return null;
        }
        return "The exchange file has no trading holidays for " + missing.stream().map(String::valueOf)
                .collect(Collectors.joining(" and ")) + ": every weekday of " + (missing.size() == 1 ? "that year" : "those "
                + "years") + " counts as a session (login links, the login board). Add NSE's holiday list as a new version of "
                + "config/exchange/nse-bse-sessions (and point trading-core and execution at it) once NSE publishes it.";
    }

    static Set<LocalDate> load(Path file) {
        try (Reader in = Files.newBufferedReader(file)) {
            Object root = new Yaml().load(in);
            Object list = root instanceof Map<?, ?> m ? m.get("holidays") : null;
            if (!(list instanceof List<?> days)) {
                log.warn("no holidays in {}: every weekday is a trading day", file);
                return Set.of();
            }
            // each entry on its own: one unreadable date is skipped with a warning, it does not drop every holiday; an
            // unquoted YAML date arrives as java.util.Date (UTC midnight), a quoted one as text
            Set<LocalDate> holidays = new java.util.HashSet<>();
            for (Object d : days) {
                try {
                    holidays.add(d instanceof java.util.Date date ? date.toInstant().atZone(java.time.ZoneOffset.UTC)
                            .toLocalDate() : LocalDate.parse(d.toString().trim()));
                } catch (RuntimeException e) {
                    log.warn("exchange file {}: holiday '{}' not a date, skipped", file, d);
                }
            }
            return Set.copyOf(holidays);
        } catch (IOException | RuntimeException e) {
            log.warn("exchange file {} not readable ({}): every weekday is a trading day", file, e.getMessage());
            return Set.of();
        }
    }
}
