package com.autotrade.strategy.egb;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.strategy.StrategyFactory;
import com.autotrade.strategy.StrategyProvider;

/** Registers the five setup families with {@link com.autotrade.strategy.Strategies} (one provider per strategy key). */
public final class SetupProviders {

    private SetupProviders() {
    }

    private abstract static class Base implements StrategyProvider {
        @Override
        public StrategyFactory create(ThresholdConfig config) {
            return new SetupFactory(config);
        }
    }

    public static final class OpeningReclaimProvider extends Base {
        @Override
        public String strategyKey() {
            return "opening-reclaim";
        }
    }

    public static final class BreakRetestProvider extends Base {
        @Override
        public String strategyKey() {
            return "break-retest";
        }
    }

    public static final class FailedBreakoutProvider extends Base {
        @Override
        public String strategyKey() {
            return "failed-breakout";
        }
    }

    public static final class RangeFadeProvider extends Base {
        @Override
        public String strategyKey() {
            return "range-fade";
        }
    }

    public static final class BreakRetestRunnerProvider extends Base {
        @Override
        public String strategyKey() {
            return "break-retest-runner";
        }
    }

    public static final class TrendDayRiderProvider extends Base {
        @Override
        public String strategyKey() {
            return "trend-day-rider";
        }
    }

    public static final class MaCrossProvider extends Base {
        @Override
        public String strategyKey() {
            return "ma-cross";
        }
    }

    /** A-537. */
    public static final class MaCrossOpenProvider extends Base {
        @Override
        public String strategyKey() {
            return "ma-cross-open";
        }
    }

    public static final class OpeningRangeContinuationProvider extends Base {
        @Override
        public String strategyKey() {
            return "opening-range-continuation";
        }
    }

    public static final class TrendStateProvider extends Base {
        @Override
        public String strategyKey() {
            return "trend-state";
        }
    }

    public static final class OpeningRangeBreakoutProvider extends Base {
        @Override
        public String strategyKey() {
            return "opening-range-breakout";
        }
    }

    public static final class OpeningDriveMomentumProvider extends Base {
        @Override
        public String strategyKey() {
            return "opening-drive-momentum";
        }
    }

    public static final class ZoneBreakFlowProvider extends Base {
        @Override
        public String strategyKey() {
            return "zone-break-flow";
        }
    }

    public static final class AuctionPressureProvider extends Base {
        @Override
        public String strategyKey() {
            return "auction-pressure";
        }
    }

    public static final class AtmOiBurstProvider extends Base {
        @Override
        public String strategyKey() {
            return "atm-oi-burst";
        }
    }

    public static final class OiBurstCrossProvider extends Base {
        @Override
        public String strategyKey() {
            return "oi-burst-cross";
        }
    }

    public static final class OiBurstAlldayProvider extends Base {
        @Override
        public String strategyKey() {
            return "oi-burst-allday";
        }
    }

    public static final class GapFadeProvider extends Base {
        @Override
        public String strategyKey() {
            return "gap-fade";
        }
    }

    public static final class ExpiryLateAtmProvider extends Base {
        @Override
        public String strategyKey() {
            return "expiry-late-atm";
        }
    }

    public static final class ExpiryLevelStraddleProvider extends Base {
        @Override
        public String strategyKey() {
            return "expiry-level-straddle";
        }
    }

    public static final class SessionBreakRetestProvider extends Base {   // A-428
        @Override
        public String strategyKey() {
            return "session-break-retest";
        }
    }

    /** A-751: the 1-hour sweep and reclaim (swr). */
    public static final class SweepReclaimProvider extends Base {
        @Override
        public String strategyKey() {
            return "sweep-reclaim";
        }
    }
}
