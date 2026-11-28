package com.autotrade.strategy.egb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalTime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.autotrade.strategy.Decision;
import com.autotrade.strategy.PositionView;
import com.autotrade.strategy.Stage;
import com.autotrade.strategy.Strategies;
import com.autotrade.strategy.StrategyFactory;

/** Plan 2026-11-28-chart-line-live-plan.md, phase L0: chart-line loads like any strategy and never orders by itself. */
class ChartLineTest {

    private static final Path FILE = Path.of("..", "config", "strategy", "chart-line.v1.yaml");
    private static final StrategyFactory FACTORY = Strategies.load(FILE);

    @Test
    void loadsThroughTheGenericLoader() {
        assertThat(FACTORY).isInstanceOf(ChartLineFactory.class);
        assertThat(FACTORY.id()).isEqualTo("chart-line").isEqualTo(ChartLine.ID);
        assertThat(FACTORY.version()).isEqualTo("chart-line-v1");
        assertThat(FACTORY.premiumStopPct()).isEqualTo(25);
        assertThat(FACTORY.requiredFeatureSections()).isEmpty();
        assertThat(FACTORY.intendedLots()).isEqualTo(1);
        ChartLineConfig c = ((ChartLineFactory) FACTORY).config();
        assertThat(c.underlyings()).containsExactly("NIFTY", "SENSEX");
        assertThat(c.buffer()).containsEntry("NIFTY", 2.0).containsEntry("SENSEX", 6.0);
        assertThat(c.noChase()).containsEntry("NIFTY", 8.0).containsEntry("SENSEX", 25.0);
        assertThat(c.validUntilLatest()).isEqualTo(LocalTime.of(15, 5));
        assertThat(c.syntheticFrom()).isEqualTo(LocalTime.of(15, 15));
        assertThat(c.safetyMinPct()).isEqualTo(15);
        assertThat(c.safetyMaxPct()).isEqualTo(60);
        assertThat(c.target()).isEqualTo("single");
    }

    /** Plan 4.4: no budget:chart-line set budget, or ticking chart-line LIVE shrinks the other strategies (v17). */
    @Test
    void publishesNoSetBudgetButKeepsTheLineBudget() {
        assertThat(FACTORY.premiumBudget()).isNaN();
        assertThat(FACTORY.expiryDayPremiumBudget()).isNaN();
        assertThat(((ChartLineFactory) FACTORY).lineBudget()).isEqualTo(125_000);
    }

    @Test
    void decidesNothingByItself() {
        var strategy = FACTORY.create("NIFTY", Snapshots.SESSION);
        assertThat(strategy.id()).isEqualTo("chart-line");
        assertThat(strategy.configHash()).isEqualTo(FACTORY.configHash());
        Decision flat = strategy.decide(new Snapshots().set("spot", 24250.0).at("10:00"), PositionView.FLAT);
        assertThat(flat.orders()).isEmpty();
        assertThat(flat.ce().stage()).isEqualTo(Stage.IDLE);
        assertThat(flat.pe().stage()).isEqualTo(Stage.IDLE);
        assertThat(flat.state().regime()).isEqualTo("CHART_LINE");
    }

    @Test
    void refusesFilesThatBreakTheAcceptedDecisions(@TempDir Path dir) throws Exception {
        String v1 = Files.readString(FILE);
        assertRefused(dir, v1.replace("priority: last", "priority: first"), "scope.priority must be last");
        assertRefused(dir, v1.replace("kind: synthetic", "kind: future"), "reference.kind must be synthetic");
        assertRefused(dir, v1.replace("target: single", "target: split"), "exits.target must be single");
        assertRefused(dir, v1.replace("valid_until_latest: \"15:05\"", "valid_until_latest: \"15:20\""),
                "valid_until_latest must be 15:10 or earlier");
        assertRefused(dir, v1.replace("    SENSEX: 25", "    SENSEX: 0"), "lines.no_chase.SENSEX");
        assertRefused(dir, v1.replace("premium_budget: 125000", "premium_budget: 0"), "position.premium_budget");
    }

    private static void assertRefused(Path dir, String yaml, String problem) throws Exception {
        Path file = dir.resolve("chart-line.v1.yaml");
        Files.writeString(file, yaml);
        assertThatThrownBy(() -> Strategies.load(file)).hasStackTraceContaining(problem);
    }
}
