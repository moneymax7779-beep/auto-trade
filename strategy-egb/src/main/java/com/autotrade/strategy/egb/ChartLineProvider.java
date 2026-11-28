package com.autotrade.strategy.egb;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.strategy.StrategyFactory;
import com.autotrade.strategy.StrategyProvider;

/** Registers chart-line with {@link com.autotrade.strategy.Strategies}. */
public final class ChartLineProvider implements StrategyProvider {

    @Override
    public String strategyKey() {
        return ChartLine.ID;
    }

    @Override
    public StrategyFactory create(ThresholdConfig config) {
        return new ChartLineFactory(config);
    }
}
