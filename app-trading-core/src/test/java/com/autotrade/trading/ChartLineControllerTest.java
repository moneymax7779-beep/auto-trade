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

        // review 28 Nov 2026: the signal source must read them too, or a line reaches the model only
        TradingSession signal = mock(TradingSession.class);
        when(signal.chartLinesOn()).thenReturn(true);
        when(signal.accountLabel()).thenReturn("SIGNAL-1");
        when(signal.runState()).thenReturn("FAILED");
        assertThat(ChartLineController.unavailable(session, List.of(session, signal))).startsWith("SIGNAL-1")
                .contains("reach the model only");
        when(signal.runState()).thenReturn("RUNNING");
        when(signal.chartLinesLastLoad()).thenReturn(Instant.now());
        assertThat(ChartLineController.unavailable(session, List.of(session, signal))).isNull();
    }

    /** Review 28 Nov 2026: a line waits no later than the sessions take a new entry (14:45 on the live risk files). */
    @Test
    void aLineWaitsNoLaterThanTheSessionsLastEntry() {
        TradingSession paper = mock(TradingSession.class), signal = mock(TradingSession.class);
        when(paper.chartLinesOn()).thenReturn(true);
        when(paper.lastEntry()).thenReturn(LocalTime.of(14, 45));
        when(signal.chartLinesOn()).thenReturn(true);
        when(signal.lastEntry()).thenReturn(LocalTime.of(14, 50));
        assertThat(ChartLineController.latestValidUntil(LocalTime.of(15, 5), List.of(paper, signal)))
                .isEqualTo(LocalTime.of(14, 45));
        assertThat(ChartLineController.latestValidUntil(LocalTime.of(14, 30), List.of(paper, signal)))
                .isEqualTo(LocalTime.of(14, 30));
        assertThat(ChartLineController.latestValidUntil(LocalTime.of(15, 5), List.of())).isEqualTo(LocalTime.of(15, 5));
    }

    /** What SIGNAL-1 publishes for a line's entry: the model's spend, the book's lot cap, no set budgets, its own key. */
    @Test
    void aLinesPublishedEntry() {
        ChartLineStore.Line line = new ChartLineStore.Line(9, DAY, "owner", "NIFTY", "CE", Kind.BREAKOUT, 23_100, 23_070,
                23_160, 2, 8, 3, LocalTime.of(14, 45), "PAPER", "FIRED", null, null, 2);
        com.autotrade.oms.Contract ce = new com.autotrade.oms.Contract(7, "NSE_FO|7", "NIFTY 23100 CE", "NSE", 65, 0.05,
                27);
        TradingSession.LineEntry entry = TradingSession.lineEntry(line, ce, 100, 31.5, 2 * 65);
        assertThat(entry.lots()).as("the book allows 2 of the 3 lots").isEqualTo(2);
        assertThat(entry.budget()).isEqualTo(3 * 65 * 100.0);
        assertThat(entry.key()).isEqualTo("chart:9:ENTER");
        assertThat(entry.context()).containsEntry("strategy_lots", 3.0).containsEntry("intended_lots", 3.0)
                .containsEntry("liquidity_lots", 2.0).containsEntry("stop_pct", 31.5).containsEntry("chart_line_id", 9.0)
                .containsEntry("line_live", 0.0).containsEntry("index_stop", 23_068.0);      // V60: stop 23070 less 2 pts
        ChartLineStore.Line put = new ChartLineStore.Line(11, DAY, "owner", "NIFTY", "PE", Kind.BREAKOUT, 23_100, 23_130,
                23_040, 2, 8, 1, LocalTime.of(14, 45), "PAPER", "FIRED", null, null, 2);
        assertThat(TradingSession.indexStop(put)).as("a put's stop sells 2 pts above its line").isEqualTo(23_132.0);
        assertThat(TradingSession.lineRestop(put, 100).context()).containsEntry("index_stop", 23_132.0);
        assertThat(entry.context().keySet()).noneMatch(k -> k.startsWith("budget:"));
        assertThat(TradingSession.lineEntry(line, ce, 100, 31.5, Long.MAX_VALUE).context().get("liquidity_lots"))
                .as("no book cap").isNaN();
        ChartLineStore.Line live = new ChartLineStore.Line(10, DAY, "owner", "NIFTY", "CE", Kind.BREAKOUT, 23_100, 23_070,
                23_160, 2, 8, 1, LocalTime.of(14, 45), "LIVE", "FIRED", null, null, 2);
        assertThat(TradingSession.lineEntry(live, ce, 100, 31.5, Long.MAX_VALUE).context())
                .as("D2: the line's mode travels to FanOut and the follower").containsEntry("line_live", 1.0);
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

        // review 28 Nov 2026: the model's leg ended while SIGNAL-1 still holds the line: it stays working on the panel
        List<ChartLineStore.Leg> signalHolds = List.of(
                new ChartLineStore.Leg(5, 11, "PAPER-1", "CLOSED", null, "NIFTY 23100 CE", 1, 100.0, "SL", -900.0, null,
                        Instant.now()),
                new ChartLineStore.Leg(5, 12, "SIGNAL-1", "OPEN", null, "NIFTY 23100 CE", 1, 101.0, null, null, null,
                        Instant.now()));
        assertThat(ChartLineController.view(line, "PAPER-1", signalHolds, List.of(), Map.of()))
                .containsEntry("status", "OPEN").containsEntry("reason", "SIGNAL-1 still holds it");

        ChartLineStore.Line armed = new ChartLineStore.Line(6, DAY, "owner", "NIFTY", "PE", Kind.PULLBACK, 23_100,
                23_130, 23_040, 2, 8, 1, LocalTime.of(14, 45), "PAPER", "ARMED", null, null, 1);
        assertThat(ChartLineController.view(armed, "PAPER-1", legs, List.of(), Map.of()))
                .containsEntry("status", "ARMED").doesNotContainKey("position");
    }
}
