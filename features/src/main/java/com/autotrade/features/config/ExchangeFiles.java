package com.autotrade.features.config;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

import com.autotrade.config.ThresholdConfig;

/**
 * The exchange session files the engine runs on, each in force from its {@code effective_from} date. Exchange timings
 * change on a date (CAS on 3 Aug 2026, CAS 2.0 on 7 Dec 2026: docs/EXCHANGE-TIMINGS-DEC-2026.md), and a replay of an
 * older day must keep that day's timings, so a session reads the file in force on its own date.
 *
 * <p>The property is one path (every session uses it, as before) or a comma-separated list. In a list every file needs
 * a distinct {@code effective_from}. A session gets the file with the latest {@code effective_from} on or before its
 * date, and a date before the earliest file gets the earliest file, as a single file always did.
 */
public final class ExchangeFiles {

    private record Entry(LocalDate from, ThresholdConfig file) {
    }

    private final List<Entry> entries;

    private ExchangeFiles(List<Entry> entries) {
        this.entries = entries;
    }

    /** {@code spec}: one path, or paths separated by commas (blanks around them ignored). */
    public static ExchangeFiles load(String spec) {
        List<String> paths = Arrays.stream(spec.split(",")).map(String::strip).filter(p -> !p.isEmpty()).toList();
        if (paths.isEmpty()) {
            throw new IllegalArgumentException("no exchange file given");
        }
        return of(paths.stream().map(p -> ThresholdConfig.load(Path.of(p))).toList());
    }

    public static ExchangeFiles of(List<ThresholdConfig> files) {
        if (files.isEmpty()) {
            throw new IllegalArgumentException("no exchange file given");
        }
        if (files.size() == 1) {
            return new ExchangeFiles(List.of(new Entry(LocalDate.MIN, files.get(0))));
        }
        List<Entry> entries = new ArrayList<>();
        for (ThresholdConfig file : files) {
            if (!file.has("effective_from")) {
                throw new IllegalArgumentException(file.sourceName() + ": an exchange file in a list needs effective_from");
            }
            LocalDate from;
            try {
                // quoted or not, the YAML reader gives the date as text
                from = LocalDate.parse(String.valueOf(file.get("effective_from")).strip());
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException(file.sourceName() + ": effective_from '" + file.get("effective_from")
                        + "' is not a date (yyyy-mm-dd)", e);
            }
            entries.add(new Entry(from, file));
        }
        entries.sort(Comparator.comparing(Entry::from));
        for (int i = 1; i < entries.size(); i++) {
            if (entries.get(i).from().equals(entries.get(i - 1).from())) {
                throw new IllegalArgumentException("exchange files " + entries.get(i - 1).file().sourceName() + " and "
                        + entries.get(i).file().sourceName() + " share effective_from " + entries.get(i).from());
            }
        }
        return new ExchangeFiles(List.copyOf(entries));
    }

    /** The file in force on {@code session}; before the earliest file's date, the earliest file. */
    public ThresholdConfig forSession(LocalDate session) {
        ThresholdConfig chosen = entries.get(0).file();
        for (Entry entry : entries) {
            if (!entry.from().isAfter(session)) {
                chosen = entry.file();
            }
        }
        return chosen;
    }

    /**
     * Every file, oldest first: a session's recorded configs list them all, so one run (the same settings over many
     * days) keeps one config identity across a timing change; the file a day used follows from its date.
     */
    public List<ThresholdConfig> all() {
        return entries.stream().map(Entry::file).toList();
    }

    /** The newest file: the holiday calendar and other date-independent reads (it carries the newest holiday list). */
    public ThresholdConfig latest() {
        return entries.get(entries.size() - 1).file();
    }
}
