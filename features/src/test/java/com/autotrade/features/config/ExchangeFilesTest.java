package com.autotrade.features.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;

/** A session reads the exchange file in force on its own date (8 Dec 2026: v3 until 6 Dec, v4 from 7 Dec). */
class ExchangeFilesTest {

    private static final String V3 = "../config/exchange/nse-bse-sessions.v3.yaml";
    private static final String V4 = "../config/exchange/nse-bse-sessions.v4.yaml";

    private static String version(ThresholdConfig file) {
        return file.getString("version");
    }

    @Test
    void oneFileServesEveryDateAsBefore() {
        ExchangeFiles only = ExchangeFiles.load(V3);
        for (String day : new String[] {"2025-06-02", "2026-08-03", "2026-12-07", "2027-01-19"}) {
            assertThat(version(only.forSession(LocalDate.parse(day)))).as(day).isEqualTo("nse-bse-sessions-v3");
        }
        assertThat(version(only.latest())).isEqualTo("nse-bse-sessions-v3");
    }

    @Test
    void theListPicksTheFileInForceOnTheSessionDate() {
        ExchangeFiles files = ExchangeFiles.load(V3 + "," + V4);
        assertThat(version(files.forSession(LocalDate.of(2025, 6, 2)))).as("before v3's date: the earliest file")
                .isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 4)))).isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 6)))).isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 7)))).isEqualTo("nse-bse-sessions-v4");
        assertThat(version(files.forSession(LocalDate.of(2027, 1, 19)))).isEqualTo("nse-bse-sessions-v4");
        assertThat(version(files.latest())).isEqualTo("nse-bse-sessions-v4");
    }

    @Test
    void orderAndBlanksInTheListDoNotMatter() {
        ExchangeFiles files = ExchangeFiles.load(" " + V4 + " ,  " + V3 + " ");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 4)))).isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 8)))).isEqualTo("nse-bse-sessions-v4");
    }

    @Test
    void aListRefusesAFileWithoutADateOrTwoFilesWithTheSameDate() {
        ThresholdConfig v3 = ThresholdConfig.load(Path.of(V3));
        ThresholdConfig undated = ThresholdConfig.parse("undated.yaml", "version: x\nname: nse-bse-sessions\n");
        assertThatThrownBy(() -> ExchangeFiles.of(List.of(v3, undated))).hasMessageContaining("effective_from");
        assertThatThrownBy(() -> ExchangeFiles.of(List.of(v3, v3))).hasMessageContaining("share effective_from");
        assertThatThrownBy(() -> ExchangeFiles.load(" , ")).hasMessageContaining("no exchange file");
        ThresholdConfig bad = ThresholdConfig.parse("bad.yaml", "version: x\nname: nse-bse-sessions\neffective_from: 7 Dec\n");
        assertThatThrownBy(() -> ExchangeFiles.of(List.of(v3, bad))).hasMessageContaining("bad.yaml")
                .hasMessageContaining("not a date");
    }

    @Test
    void anUnquotedEffectiveFromReadsAsTheSameDate() {
        ThresholdConfig v3 = ThresholdConfig.load(Path.of(V3));
        ThresholdConfig unquoted = ThresholdConfig.parse("u.yaml", "version: u\nname: nse-bse-sessions\neffective_from: 2026-12-07\n");
        ExchangeFiles files = ExchangeFiles.of(List.of(v3, unquoted));
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 6)))).isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 7)))).isEqualTo("u");
    }

    @Test
    void theTradingCorePropertyResolvesV4FromSevenDecember() throws Exception {
        String yaml = java.nio.file.Files.readString(Path.of("..", "app-trading-core", "src", "main", "resources",
                "application.yml"));
        // the whole value (a list may have blanks after its commas), less a trailing comment
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?m)^\\s+exchange-file:[ \\t]*([^#\\n]+)").matcher(yaml);
        assertThat(m.find()).isTrue();
        assertThat(m.group(1)).doesNotContain("${");                     // a placeholder would hide the real default
        String spec = m.group(1).strip().replace("config/", "../config/");
        ExchangeFiles files = ExchangeFiles.load(spec);
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 4)))).isEqualTo("nse-bse-sessions-v3");
        assertThat(version(files.forSession(LocalDate.of(2026, 12, 8)))).isEqualTo("nse-bse-sessions-v4");
    }
}
