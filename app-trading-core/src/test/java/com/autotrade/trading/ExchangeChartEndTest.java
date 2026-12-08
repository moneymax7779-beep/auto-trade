package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.features.config.ExchangeFiles;

/**
 * The UI's per-day chart end (ui/src/components/chartView.ts, CHART_ENDS) against the exchange files the engine lists:
 * a day's charts end at 15:30, or a minute after the auction's limit-only end when that is later (from 7 Dec 2026,
 * CAS 2.0: 15:41), so the closing-auction lines and the close fit. A new exchange file that moves the auction needs a
 * new row there; this test says so.
 */
class ExchangeChartEndTest {

    private static final LocalTime DEFAULT_END = LocalTime.of(15, 30);

    private static LocalTime chartEnd(ThresholdConfig exchange) {
        LocalTime limitEnd = exchange.getTime("cas.limit_only_end");
        return limitEnd.isAfter(DEFAULT_END) ? limitEnd.plusMinutes(1) : DEFAULT_END;
    }

    @Test
    void theUisChartEndsMatchTheExchangeFilesInTheEngine() throws Exception {
        String yaml = Files.readString(Path.of("src", "main", "resources", "application.yml"));
        Matcher property = Pattern.compile("(?m)^\\s+exchange-file:[ \\t]*([^#\\n]+)").matcher(yaml);
        assertThat(property.find()).isTrue();
        List<ThresholdConfig> files = new ArrayList<>();
        for (String path : property.group(1).strip().split(",")) {
            files.add(ThresholdConfig.load(Path.of("..").resolve(path.strip())));
        }
        ExchangeFiles exchange = ExchangeFiles.of(files);
        // the rows the files call for: where the chart end changes, by effective_from
        Map<LocalDate, LocalTime> expected = new TreeMap<>();
        LocalTime previous = DEFAULT_END;
        for (ThresholdConfig file : files.stream()
                .sorted(java.util.Comparator.comparing(f -> String.valueOf(f.get("effective_from")))).toList()) {
            LocalTime end = chartEnd(file);
            if (!end.equals(previous)) {
                expected.put(LocalDate.parse(String.valueOf(file.get("effective_from"))), end);
            }
            previous = end;
        }
        String ui = Files.readString(Path.of("..", "ui", "src", "components", "chartView.ts"));
        Matcher table = Pattern.compile("const CHART_ENDS[^=]*=\\s*\\[(.*?)\\];", Pattern.DOTALL).matcher(ui);
        assertThat(table.find()).as("CHART_ENDS in chartView.ts").isTrue();
        Map<LocalDate, LocalTime> rows = new TreeMap<>();
        Matcher row = Pattern.compile("\\[\"(\\d{4}-\\d{2}-\\d{2})\",\\s*(\\d+)\\s*\\*\\s*60\\s*\\+\\s*(\\d+)\\]").matcher(table.group(1));
        while (row.find()) {
            rows.put(LocalDate.parse(row.group(1)), LocalTime.of(Integer.parseInt(row.group(2)), Integer.parseInt(row.group(3))));
        }
        assertThat(rows).isEqualTo(expected);
        assertThat(ChartDay.ends()).as("the server's table (ChartDay), which the OI tape, PCR, surges and levels read to")
                .isEqualTo(expected);
        assertThat(ChartDay.end(LocalDate.of(2026, 12, 4))).isEqualTo(DEFAULT_END);
        assertThat(ChartDay.end(LocalDate.of(2026, 12, 7))).isEqualTo(LocalTime.of(15, 41));
        assertThat(rows).containsEntry(LocalDate.of(2026, 12, 7), LocalTime.of(15, 41));
        // the close fits in its day's chart: from 7 Dec the whole auction window (to 15:40:30; 8 Dec's close printed at
        // 15:40:13). The old window's last 15-second bucket (15:30:15) was always past its 15:30 edge, as before.
        for (LocalDate day : List.of(LocalDate.of(2026, 12, 4), LocalDate.of(2026, 12, 7), LocalDate.of(2026, 12, 8))) {
            ThresholdConfig file = exchange.forSession(day);
            CloseAuctionController.Window window = CloseAuctionController.Window.of(file);
            assertThat(window.closeFrom()).isBefore(chartEnd(file));
            if (chartEnd(file).isAfter(DEFAULT_END)) {
                assertThat(window.until()).as(day + ": the auction window inside the chart").isBeforeOrEqualTo(chartEnd(file));
            }
        }
    }
}
