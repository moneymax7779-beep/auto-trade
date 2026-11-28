package com.autotrade.strategy.egb;

import java.time.LocalDate;
import java.util.List;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.strategy.Strategy;
import com.autotrade.strategy.StrategyFactory;

/** Builds chart-line instances from a versioned strategy file (plan 2026-11-28-chart-line-live-plan.md, phase L0). */
public final class ChartLineFactory implements StrategyFactory {

    private final ChartLineConfig config;

    public ChartLineFactory(ThresholdConfig config) {
        if (!ChartLine.ID.equals(config.strategy())) {
            throw new IllegalArgumentException("not a chart-line file: " + config.sourceName());
        }
        this.config = ChartLineConfig.from(config);
    }

    @Override
    public String id() {
        return ChartLine.ID;
    }

    @Override
    public String configHash() {
        return config.hash();
    }

    @Override
    public String version() {
        return config.version();
    }

    /** The resting premium stop when a decision carries none; a line's own stop comes from ChartLines.safetyStopPct. */
    @Override
    public double premiumStopPct() {
        return config.premiumStopPct();
    }

    /** Reads nothing from the features: the lines are checked on index ticks. */
    @Override
    public List<String> requiredFeatureSections() {
        return List.of();
    }

    /**
     * NaN on purpose (plan section 4.4): a session publishes every slot's {@code premiumBudget()} as a
     * {@code budget:<strategy>} set budget, and follower-risk v17's fill allocation shares an account's equity among the
     * set budgets of the strategies it trades LIVE. A chart-line set budget would shrink the other strategies' LIVE sizes
     * whenever chart-line is ticked. A NaN budget is dropped by the follower (factor 1, left out of the sum). The line's
     * own budget is {@link #lineBudget()}, carried on its decision only.
     */
    @Override
    public double premiumBudget() {
        return Double.NaN;
    }

    @Override
    public int intendedLots() {
        return config.intendedLots();
    }

    /** Rupees of premium a line's position is sized to on the Rs 5 L model account (its decision's budget field). */
    public double lineBudget() {
        return config.premiumBudget();
    }

    /** Everything the file says, for the line host (L1). */
    public ChartLineConfig config() {
        return config;
    }

    @Override
    public Strategy create(String underlying, LocalDate session) {
        return new ChartLine(config);
    }
}
