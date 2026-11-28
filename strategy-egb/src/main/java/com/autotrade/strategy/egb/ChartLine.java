package com.autotrade.strategy.egb;

import java.util.List;
import java.util.Map;

import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.strategy.Decision;
import com.autotrade.strategy.MarketState;
import com.autotrade.strategy.OptionSide;
import com.autotrade.strategy.PositionView;
import com.autotrade.strategy.SideView;
import com.autotrade.strategy.Stage;
import com.autotrade.strategy.Strategy;

/**
 * The owner's hand-drawn chart lines as a strategy of the live set (plan docs/plans/2026-11-28-chart-line-live-plan.md,
 * section 3.1). A line acts on the index tick that crosses it, not on a feature snapshot, so the session's chart-line
 * host (the replay's chart desk; live in phase L1) places and closes the trades; this instance never orders anything.
 * It exists so the strategy has a slot like any other: the switch, the Strategies page, the matrix row.
 * <p>
 * Phase L0: it reports IDLE on both sides. L1 makes it report the armed line's state in place of scores.
 */
public final class ChartLine implements Strategy {

    /** The strategy id of every chart-line trade (replay desk from L0, live set from L1). */
    public static final String ID = "chart-line";

    private static final Map<String, Boolean> NO_CONDITIONS = Map.of();

    private final ChartLineConfig config;

    ChartLine(ChartLineConfig config) {
        this.config = config;
    }

    @Override
    public String id() {
        return ID;
    }

    @Override
    public String configHash() {
        return config.hash();
    }

    @Override
    public Decision decide(FeatureSnapshot snapshot, PositionView position) {
        Stage stage = position.open() ? Stage.CONFIRMED : Stage.IDLE;
        SideView ce = new SideView(OptionSide.CE, stage, Double.NaN, Double.NaN, Double.NaN, NO_CONDITIONS);
        SideView pe = new SideView(OptionSide.PE, stage, Double.NaN, Double.NaN, Double.NaN, NO_CONDITIONS);
        MarketState state = new MarketState(Double.NaN, Double.NaN, Double.NaN, Double.NaN, "CHART_LINE", null);
        return new Decision(snapshot.time(), snapshot.underlying(), state, ce, pe, List.of());
    }
}
