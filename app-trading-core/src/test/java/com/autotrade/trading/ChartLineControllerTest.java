package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.autotrade.execution.ChartLineStore;
import com.autotrade.execution.ChartLines.Kind;
import com.autotrade.strategy.egb.ChartLine;

/** The live set's chart-line API (plan 2026-11-28, phase L1): when lines can be drawn, and how a line reads. */
class ChartLineControllerTest {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);

    @Test
    void theStrategyIdIsOneAcrossModules() {
        assertThat(ChartLineStore.STRATEGY).isEqualTo(ChartLine.ID).isEqualTo(ReplayChartOrders.STRATEGY);
    }

    @Test
    void linesAreDrawnOnlyWhileARunningLiveSessionReadsThem() {
        assertThat(ChartLineController.unavailable(null)).contains("no live session trades");
        TradingSession session = mock(TradingSession.class);
        when(session.chartLinesOn()).thenReturn(false);
        assertThat(ChartLineController.unavailable(session)).contains("no live session trades");
        when(session.chartLinesOn()).thenReturn(true);
        when(session.runState()).thenReturn("DONE");
        assertThat(ChartLineController.unavailable(session)).isEqualTo("the live session is DONE");
        when(session.runState()).thenReturn("RUNNING");
        assertThat(ChartLineController.unavailable(session)).contains("not reading the lines yet");
        when(session.chartLinesLastLoad()).thenReturn(Instant.now().minusSeconds(30));
        assertThat(ChartLineController.unavailable(session)).contains("not reading the lines (last");
        when(session.chartLinesLastLoad()).thenReturn(Instant.now());
        assertThat(ChartLineController.unavailable(session)).isNull();
    }

    @Test
    void aFiredLineReadsAsTheModelsLegWithEverySessionsOutcome() {
        ChartLineStore.Line line = new ChartLineStore.Line(5, DAY, "owner", "NIFTY", "CE", Kind.BREAKOUT, 23_100, 23_070,
                23_160, 2, 8, 1, LocalTime.of(14, 45), "PAPER", "FIRED", null, null, 4);
        List<ChartLineStore.Leg> legs = List.of(
                new ChartLineStore.Leg(5, 11, "PAPER-1", "OPEN", null, "NIFTY 23100 CE", 1, 100.0, null, null, null,
                        Instant.now()),
                new ChartLineStore.Leg(5, 12, "SIGNAL-1", "REFUSED", "capital", null, null, null, null, null, null,
                        Instant.now()));
        Map<String, Object> view = ChartLineController.view(line, "PAPER-1", legs, List.of(), Map.of());
        assertThat(view).containsEntry("status", "OPEN").containsEntry("lineStatus", "FIRED")
                .containsEntry("symbol", "NIFTY 23100 CE").containsEntry("strategy", "chart-line").containsEntry("version", 4);
        assertThat((List<?>) view.get("legs")).hasSize(2);
        assertThat(view.get("position")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsEntry("entry", 100.0);

        ChartLineStore.Line armed = new ChartLineStore.Line(6, DAY, "owner", "NIFTY", "PE", Kind.PULLBACK, 23_100,
                23_130, 23_040, 2, 8, 1, LocalTime.of(14, 45), "PAPER", "ARMED", null, null, 1);
        assertThat(ChartLineController.view(armed, "PAPER-1", legs, List.of(), Map.of()))
                .containsEntry("status", "ARMED").doesNotContainKey("position");
    }
}
