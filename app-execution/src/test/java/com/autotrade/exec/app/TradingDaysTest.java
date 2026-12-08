package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TradingDaysTest {

    @Test
    void quotedUnquotedAndBadHolidaysAreEachReadOnTheirOwn(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("sessions.yaml");
        Files.writeString(file, "holidays:\n  - \"2026-11-10\"\n  - 2026-11-24\n  - not-a-date\n");
        assertThat(TradingDays.load(file)).containsExactlyInAnyOrder(LocalDate.of(2026, 11, 10),
                LocalDate.of(2026, 11, 24));
    }

    @Test
    void aYearWithoutHolidaysIsAGapAndDecemberChecksTheNextYear() {
        java.util.Set<LocalDate> only2026 = java.util.Set.of(LocalDate.of(2026, 1, 26), LocalDate.of(2026, 12, 25));
        assertThat(TradingDays.calendarGap(only2026, LocalDate.of(2026, 11, 30))).isNull();
        assertThat(TradingDays.calendarGap(only2026, LocalDate.of(2026, 12, 1))).contains("2027").doesNotContain("2026 and");
        assertThat(TradingDays.calendarGap(only2026, LocalDate.of(2027, 1, 4))).contains("2027");
        java.util.Set<LocalDate> both = java.util.Set.of(LocalDate.of(2026, 1, 26), LocalDate.of(2027, 1, 26));
        assertThat(TradingDays.calendarGap(both, LocalDate.of(2026, 12, 1))).isNull();
        assertThat(TradingDays.calendarGap(java.util.Set.of(), LocalDate.of(2026, 12, 1))).contains("2026 and 2027");
    }

    @Test
    void aCommaListUsesTheNewestFilesHolidaysAsTradingCoreDoes(@TempDir Path dir) throws Exception {
        Path v3 = dir.resolve("v3.yaml"), v4 = dir.resolve("v4.yaml");
        Files.writeString(v3, "effective_from: \"2026-08-03\"\nholidays:\n  - \"2026-11-10\"\n  - \"2026-12-24\"\n");
        // the newer file drops 24 Dec (a holiday cancelled) and adds 25 Dec; listed first, it still wins by its date
        Files.writeString(v4, "effective_from: 2026-12-07\nholidays:\n  - \"2026-11-10\"\n  - \"2026-12-25\"\n");
        TradingDays days = new TradingDays(v4 + " , " + v3);
        assertThat(days.isTradingDay(LocalDate.of(2026, 12, 25))).isFalse();
        assertThat(days.isTradingDay(LocalDate.of(2026, 12, 24))).isTrue();
        assertThat(days.isTradingDay(LocalDate.of(2026, 11, 10))).isFalse();
    }

    @Test
    void theExecutionPropertyItselfReadsTheNewestFileAndKeepsTheHolidays() throws Exception {
        String yaml = Files.readString(Path.of("src", "main", "resources", "application.yml"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s+exchange-file:[ \\t]*([^#\\n]+)").matcher(yaml);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).doesNotContain("${");
        String spec = m.group(1).strip().replace("config/", "../config/");
        assertThat(TradingDays.newest(java.util.Arrays.stream(spec.split(",")).map(String::strip).map(Path::of).toList())
                .getFileName().toString()).isEqualTo("nse-bse-sessions.v4.yaml");
        TradingDays days = new TradingDays(spec);
        assertThat(days.isTradingDay(LocalDate.of(2026, 11, 10))).isFalse();     // Diwali Balipratipada
        assertThat(days.isTradingDay(LocalDate.of(2026, 12, 25))).isFalse();     // Christmas
        assertThat(days.isTradingDay(LocalDate.of(2026, 12, 8))).isTrue();
    }
}
