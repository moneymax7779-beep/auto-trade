package com.autotrade.execution;

import java.nio.file.Path;

import com.autotrade.account.CapitalLimits;
import com.autotrade.config.ThresholdConfig;

/**
 * A follower's risk file (config/risk/follower-risk.vN.yaml): capital limits, position and lot limits, the RVOL boost
 * (v2), the simulated fill model and, from v3, the broker order rules ({@code orders}: null before v3, when only
 * simulated fills are possible). Limits a file does not set are off (v1: no position, lot or boost rules). From v7,
 * {@code live}: the limits a LIVE account trades under (null: the file cannot be used LIVE). From v11,
 * {@code dailyLossCountsOpen} (capital.daily_loss_counts_open): the day's loss is closed trades plus what the open
 * positions would lose sold at the bid now, and reaching the limit sells every open position and stops entries for the
 * day (before v11: closed trades only, and reaching it only refuses new entries). From v12,
 * {@code convictionRvolFull} (sizing.conviction_rvol_full; NaN = off): an entry whose signal carries futures RVOL at or
 * above it is taken at full size whatever the account's size step (A-378, the PAPER forward test of A-377's X1 flag).
 * From v14, {@code maxStopRiskPct} (capital.max_stop_risk_pct_of_daily_loss; NaN = off; review 19 Nov 2026): what the
 * open positions plus a new entry could lose before their broker stops sell them (each stop-limit filled at its limit)
 * may be at most this % of the day's loss limit; an entry is sized down to fit and refused under one lot. From v15,
 * {@code stopRiskCountsRealised} (capital.stop_risk_counts_realised; review 19 Nov 2026): the day's realised loss is taken
 * off that room too, so a losing morning plus the broker stops still stays within the day's limit. From v17,
 * {@code fillLiveAllocation} (live.fill_allocation; user 22 Nov 2026): on a LIVE intent, the strategies selected for LIVE
 * on the account (and subscribed, and in the signal's set) share its whole equity in PAPER-1's proportions: when their
 * budgets add up to less than the reference capital, each is scaled up by reference / their sum, never below 1. From
 * v31, {@code trimToLotCap} (positions.trim_to_lot_cap; user 8 Dec 2026, after ZERODHA-1's 13:08 wall-break-rider entry
 * was refused MAX_LOTS): an entry or add over {@code maxLotsPerUnderlying} (lots held in the index + this one) is cut
 * to the lots still free under it instead of refused; it is refused only when no lot is free.
 */
public record FollowerRisk(String version, CapitalLimits limits, int maxOpenPositions, int maxLotsPerUnderlying,
                           double rvolBoostThreshold, double rvolBoostFactor, double adverseBps, OrderRules orders,
                           Combined combined, LiveLimits live, boolean dailyLossCountsOpen, double convictionRvolFull,
                           double maxStopRiskPct, boolean stopRiskCountsRealised, boolean fillLiveAllocation,
                           PaperFill paperFill, StrategyLimits strategyLimits, Pool pool, boolean trimToLotCap) {

    /** A file without {@code positions.trim_to_lot_cap} (every file before v31): an entry over the lot cap is refused. */
    public FollowerRisk(String version, CapitalLimits limits, int maxOpenPositions, int maxLotsPerUnderlying,
                        double rvolBoostThreshold, double rvolBoostFactor, double adverseBps, OrderRules orders,
                        Combined combined, LiveLimits live, boolean dailyLossCountsOpen, double convictionRvolFull,
                        double maxStopRiskPct, boolean stopRiskCountsRealised, boolean fillLiveAllocation,
                        PaperFill paperFill, StrategyLimits strategyLimits, Pool pool) {
        this(version, limits, maxOpenPositions, maxLotsPerUnderlying, rvolBoostThreshold, rvolBoostFactor, adverseBps,
                orders, combined, live, dailyLossCountsOpen, convictionRvolFull, maxStopRiskPct, stopRiskCountsRealised,
                fillLiveAllocation, paperFill, strategyLimits, pool, false);
    }

    /** A file without a small-account pool (every file before v24). */
    public FollowerRisk(String version, CapitalLimits limits, int maxOpenPositions, int maxLotsPerUnderlying,
                        double rvolBoostThreshold, double rvolBoostFactor, double adverseBps, OrderRules orders,
                        Combined combined, LiveLimits live, boolean dailyLossCountsOpen, double convictionRvolFull,
                        double maxStopRiskPct, boolean stopRiskCountsRealised, boolean fillLiveAllocation,
                        PaperFill paperFill, StrategyLimits strategyLimits) {
        this(version, limits, maxOpenPositions, maxLotsPerUnderlying, rvolBoostThreshold, rvolBoostFactor, adverseBps,
                orders, combined, live, dailyLossCountsOpen, convictionRvolFull, maxStopRiskPct, stopRiskCountsRealised,
                fillLiveAllocation, paperFill, strategyLimits, null);
    }

    /**
     * v24, the small-account pool (A-744 / A-745; user 1 Dec 2026: "When the capital is low like 20k or 30k - there
     * shouldn't be split between strategies - allocate full budget to that strategy only", then chose variant G). While the
     * account's equity is below {@code belowEquity} ({@code pool.below_equity}), an entry is not given its strategy's share
     * of the equity: any strategy's entry takes the free capital, first come first served, sized so that its premium stop
     * risks at most {@code maxRiskPct} % of the equity ({@code pool.max_risk_pct}; one lot when one lot's stop risk is
     * within 1.5x that), with at most {@code maxOpen} positions open ({@code pool.max_open}). A {@code lowPriority}
     * strategy ({@code pool.low_priority}) enters only while at least {@code lowPriorityFreePct} % of the equity is free
     * ({@code pool.low_priority_free_pct}). Pool entries take no adds. Every other check (daily loss, stop-risk cap,
     * capital, broker funds, liquidity, the strategy's own ceilings) still applies.
     * <p>
     * v28 (user 6 Dec 2026: "If the capital is 1 lac and less - allocate money 100% to any signal if other strategies
     * generate signals ignore"; then "utilize 97% and shouldn't exceed daily stop loss limit ... any open position or all
     * positions daily loss limit shouldn't exceed 22%", and "while a position is open"): {@code atMost}
     * ({@code pool.at_most_equity} in place of below_equity): the pool applies at its limit too (Rs 1,00,000 itself).
     * {@code minStopPct} ({@code pool.fit_stop_to_daily_loss: true} with {@code pool.min_stop_pct}; NaN = off): an entry is
     * not sized down by the stop-risk cap; its resting broker stop is set instead where a fill at the stop's limit loses at
     * most the day's loss room (the cap less the open positions' stop risk and today's realised loss), never looser than the
     * strategy's own stop. Only when that stop would be tighter than {@code minStopPct} is the entry sized down, to what
     * fits with a stop at {@code minStopPct}.
     */
    public record Pool(double belowEquity, double maxRiskPct, int maxOpen, java.util.Set<String> lowPriority,
                       double lowPriorityFreePct, boolean atMost, double minStopPct) {

        /** A v24-v25 pool: under below_equity, sized by its risk cap. */
        public Pool(double belowEquity, double maxRiskPct, int maxOpen, java.util.Set<String> lowPriority,
                    double lowPriorityFreePct) {
            this(belowEquity, maxRiskPct, maxOpen, lowPriority, lowPriorityFreePct, false, Double.NaN);
        }

        public Pool {
            if (!(belowEquity > 0) || !(maxRiskPct > 0 && maxRiskPct <= 100) || maxOpen < 1
                    || !(lowPriorityFreePct >= 0 && lowPriorityFreePct <= 100)) {
                throw new IllegalArgumentException("pool: below_equity > 0, max_risk_pct in (0, 100], max_open >= 1, "
                        + "low_priority_free_pct in [0, 100]");
            }
            if (!Double.isNaN(minStopPct) && !(minStopPct > 0 && minStopPct < 100)) {
                throw new IllegalArgumentException("pool.min_stop_pct must be in (0, 100), not " + minStopPct);
            }
            lowPriority = java.util.Set.copyOf(lowPriority);
        }

        /** True when an account of this equity trades from the pool. */
        public boolean applies(double equity) {
            return equity > 0 && (atMost ? equity <= belowEquity : equity < belowEquity);
        }

        /** v28: true when a pool entry's broker stop is fitted to the day's loss room instead of the entry sized down. */
        public boolean fitsStop() {
            return !Double.isNaN(minStopPct);
        }
    }

    /** A file without per-strategy limits (every file before v22). */
    public FollowerRisk(String version, CapitalLimits limits, int maxOpenPositions, int maxLotsPerUnderlying,
                        double rvolBoostThreshold, double rvolBoostFactor, double adverseBps, OrderRules orders,
                        Combined combined, LiveLimits live, boolean dailyLossCountsOpen, double convictionRvolFull,
                        double maxStopRiskPct, boolean stopRiskCountsRealised, boolean fillLiveAllocation,
                        PaperFill paperFill) {
        this(version, limits, maxOpenPositions, maxLotsPerUnderlying, rvolBoostThreshold, rvolBoostFactor, adverseBps,
                orders, combined, live, dailyLossCountsOpen, convictionRvolFull, maxStopRiskPct, stopRiskCountsRealised,
                fillLiveAllocation, paperFill, StrategyLimits.NONE);
    }

    /**
     * v22 (chart-line plan 2026-11-28, decisions D3 and D5): limits of one strategy on top of the account's.
     * {@code maxLots} ({@code live.max_lots}): a ceiling on a DRY_RUN or LIVE entry's lots after its scaled size (the
     * one-lot pilot of a strategy, e.g. chart-line: 1). {@code dailyLoss} ({@code capital.strategy_daily_loss}): the
     * strategy's own day loss on the account (realised + open at the bid) at or past this many rupees stops its new
     * entries and adds; the other strategies keep trading and the account's own limit still covers everything.
     */
    public record StrategyLimits(java.util.Map<String, Integer> maxLots, java.util.Map<String, Double> dailyLoss) {

        public static final StrategyLimits NONE = new StrategyLimits(java.util.Map.of(), java.util.Map.of());

        public StrategyLimits {
            maxLots = java.util.Map.copyOf(maxLots);
            dailyLoss = java.util.Map.copyOf(dailyLoss);
            maxLots.forEach((k, v) -> {
                if (v == null || v < 1) {
                    throw new IllegalArgumentException("live.max_lots." + k + " must be 1 or more, not " + v);
                }
            });
            dailyLoss.forEach((k, v) -> {
                if (v == null || !(v > 0) || !Double.isFinite(v)) {
                    throw new IllegalArgumentException("capital.strategy_daily_loss." + k + " must be rupees above 0, not "
                            + v);
                }
            });
        }

        /** The strategy's lot ceiling for DRY_RUN and LIVE entries, or null when none. */
        public Integer maxLotsFor(String strategyId) {
            return maxLots.get(strategyId);
        }

        /** The strategy's own day loss limit in rupees, NaN when none. */
        public double dailyLossFor(String strategyId) {
            Double v = dailyLoss.get(strategyId);
            return v == null ? Double.NaN : v;
        }
    }

    /**
     * From v19 (23 Nov 2026), {@code simulation.entry_fill: captured_book}: how a simulated (PAPER, or DRY_RUN without a
     * broker) entry fills. Null: at the signal's price, always (v1-v18). Otherwise as a real marketable limit would on our
     * own captured book (md.option_tick): its limit is the ask when the signal was decided plus the entry buffer; it
     * arrives {@code latencyMs} later and fills at the ask then if that is within the limit, else at its limit the first
     * time the ask comes down to it before the entry timeout, else not at all (NOT_FILLED, as a broker entry). A contract
     * with no captured book around the signal fills at the signal's price, as before.
     */
    public record PaperFill(long latencyMs) {
        public PaperFill {
            if (latencyMs < 0 || latencyMs > 5_000) {
                throw new IllegalArgumentException("simulation.latency_ms must be 0..5000, not " + latencyMs);
            }
        }
    }

    public FollowerRisk {
        if (paperFill != null && orders == null) {
            throw new IllegalArgumentException("simulation.entry_fill: captured_book needs the orders section (entry buffer "
                    + "and timeout)");
        }
        if (fillLiveAllocation && live == null) {
            throw new IllegalArgumentException("live.fill_allocation needs a live section");
        }
        if (pool != null && pool.fitsStop() && (Double.isNaN(maxStopRiskPct) || orders == null)) {
            // v28: the fitted stop is fitted to the stop-risk cap's room, and the stop-limit offset is the orders'
            throw new IllegalArgumentException("pool.fit_stop_to_daily_loss needs capital.max_stop_risk_pct_of_daily_loss "
                    + "and the orders section");
        }
        strategyLimits = strategyLimits == null ? StrategyLimits.NONE : strategyLimits;
        if (!strategyLimits.maxLots().isEmpty() && live == null) {
            throw new IllegalArgumentException("live.max_lots needs a live section");
        }
        // v14: a share of the daily loss limit; off (NaN) or positive only
        if (!Double.isNaN(maxStopRiskPct) && !(maxStopRiskPct > 0 && Double.isFinite(maxStopRiskPct))) {
            throw new IllegalArgumentException("capital.max_stop_risk_pct_of_daily_loss must be a positive %, not "
                    + maxStopRiskPct);
        }
        // review 12 Nov 2026: a threshold of 0 or below (a typo) would take every entry at full size, a LIVE account's
        // size step included; only off (absent = NaN) or a positive RVOL is accepted
        if (!Double.isNaN(convictionRvolFull) && !(convictionRvolFull > 0 && Double.isFinite(convictionRvolFull))) {
            throw new IllegalArgumentException("sizing.conviction_rvol_full must be a positive RVOL, not "
                    + convictionRvolFull);
        }
    }

    /**
     * v7 (the Kite LIVE pilot, user 2 Nov 2026): a LIVE account's hard limits, checked again in front of the broker
     * connection ({@link LiveGuard}): lots per buy order, contracts held at once, and the only strategies it may enter.
     */
    /**
     * {@code strategies}: what may trade LIVE on an account (v9: what the owner may choose from); {@code defaults}: what
     * trades LIVE on an account the owner has not chosen for (live.default_strategies; a file without them: all of
     * {@code strategies}). See {@link LiveStrategies}.
     */
    public record LiveLimits(int maxLotsPerOrder, int maxOpenPositions, java.util.Set<String> strategies,
                             java.util.Set<String> defaults) {

        public LiveLimits {
            if (maxLotsPerOrder < 1 || maxOpenPositions < 1 || strategies == null || strategies.isEmpty()) {
                throw new IllegalArgumentException("live: max_lots_per_order, max_open_positions >= 1 and strategies");
            }
            strategies = java.util.Set.copyOf(strategies);
            defaults = defaults == null ? strategies : java.util.Set.copyOf(defaults);
            if (!strategies.containsAll(defaults)) {
                throw new IllegalArgumentException("live: default_strategies must be among live.strategies");
            }
        }

        public LiveLimits(int maxLotsPerOrder, int maxOpenPositions, java.util.Set<String> strategies) {
            this(maxLotsPerOrder, maxOpenPositions, strategies, null);
        }
    }

    /**
     * v4 (L6): limits across a tenant's broker-routed accounts (DRY_RUN and LIVE; PAPER accounts trade no real book).
     * {@code maxOpenPremiumPct}: their premium in use + this entry <= this % of their combined allocated capital;
     * {@code maxLotsPerContract}: lots of one contract held across them; {@code shareLiquidity}: a decision's usable
     * depth (liquidity_lots) is split across the tenant's broker-routed accounts that follow it, pro rata to allocation.
     */
    public record Combined(double maxOpenPremiumPct, long maxLotsPerContract, boolean shareLiquidity) {
    }

    public static FollowerRisk load(Path file) {
        ThresholdConfig c = ThresholdConfig.load(file);
        return new FollowerRisk(c.version(), new CapitalLimits(c.getDouble("capital.daily_loss_pct"),
                c.getDouble("capital.max_premium_per_trade_pct"), c.getDouble("capital.max_open_premium_pct"),
                c.getDouble("capital.broker_funds_buffer_pct")),
                c.has("positions.max_open_positions") ? c.getInt("positions.max_open_positions") : Integer.MAX_VALUE,
                c.has("positions.max_lots_per_underlying") ? c.getInt("positions.max_lots_per_underlying") : Integer.MAX_VALUE,
                c.has("sizing.rvol_boost_threshold") ? c.getDouble("sizing.rvol_boost_threshold") : Double.NaN,
                c.has("sizing.rvol_boost_factor") ? c.getDouble("sizing.rvol_boost_factor") : 1.0,
                c.has("simulation.adverse_bps") ? c.getDouble("simulation.adverse_bps") : 0, OrderRules.from(c),
                c.has("combined.max_open_premium_pct") ? new Combined(c.getDouble("combined.max_open_premium_pct"),
                        c.getInt("combined.max_lots_per_contract"), c.getBoolean("combined.share_liquidity")) : null,
                c.has("live.max_lots_per_order") ? new LiveLimits(c.getInt("live.max_lots_per_order"),
                        c.getInt("live.max_open_positions"), names(c.get("live.strategies")),
                        c.has("live.default_strategies") ? names(c.get("live.default_strategies")) : null) : null,
                c.has("capital.daily_loss_counts_open") && c.getBoolean("capital.daily_loss_counts_open"),
                c.has("sizing.conviction_rvol_full") ? c.getDouble("sizing.conviction_rvol_full") : Double.NaN,
                c.has("capital.max_stop_risk_pct_of_daily_loss") ? c.getDouble("capital.max_stop_risk_pct_of_daily_loss")
                        : Double.NaN,
                c.has("capital.stop_risk_counts_realised") && c.getBoolean("capital.stop_risk_counts_realised"),
                c.has("live.fill_allocation") && c.getBoolean("live.fill_allocation"), paperFill(c), strategyLimits(c),
                pool(c), c.has("positions.trim_to_lot_cap") && c.getBoolean("positions.trim_to_lot_cap"));
    }

    /** v24: the small-account pool; null when the file has no {@code pool.below_equity}. */
    private static Pool pool(ThresholdConfig c) {
        boolean below = c.has("pool.below_equity"), atMost = c.has("pool.at_most_equity");
        if (!below && !atMost) {
            return null;
        }
        if (below && atMost) {
            throw new IllegalArgumentException("pool: below_equity or at_most_equity, not both");
        }
        boolean fit = c.has("pool.fit_stop_to_daily_loss") && c.getBoolean("pool.fit_stop_to_daily_loss");
        if (fit != c.has("pool.min_stop_pct")) {
            throw new IllegalArgumentException("pool.fit_stop_to_daily_loss: true goes with pool.min_stop_pct");
        }
        return new Pool(c.getDouble(atMost ? "pool.at_most_equity" : "pool.below_equity"), c.getDouble("pool.max_risk_pct"),
                c.getInt("pool.max_open"),
                c.has("pool.low_priority") ? names(c.get("pool.low_priority")) : java.util.Set.of(),
                c.has("pool.low_priority_free_pct") ? c.getDouble("pool.low_priority_free_pct") : 0, atMost,
                fit ? c.getDouble("pool.min_stop_pct") : Double.NaN);
    }

    /** v22: {@code live.max_lots} and {@code capital.strategy_daily_loss}, by strategy id. */
    private static StrategyLimits strategyLimits(ThresholdConfig c) {
        java.util.Map<String, Integer> lots = new java.util.HashMap<>();
        if (c.has("live.max_lots")) {
            c.getNumberMap("live.max_lots").forEach((k, v) -> {
                if (v != Math.floor(v)) {
                    throw new IllegalArgumentException("live.max_lots." + k + " must be whole lots, not " + v);
                }
                lots.put(k, v.intValue());
            });
        }
        java.util.Map<String, Double> loss = c.has("capital.strategy_daily_loss")
                ? c.getNumberMap("capital.strategy_daily_loss") : java.util.Map.of();
        return new StrategyLimits(lots, loss);
    }

    private static PaperFill paperFill(ThresholdConfig c) {
        String mode = c.has("simulation.entry_fill") ? String.valueOf(c.get("simulation.entry_fill")).trim() : "signal_price";
        return switch (mode) {
            case "signal_price" -> null;
            case "captured_book" -> new PaperFill(c.has("simulation.latency_ms") ? c.getInt("simulation.latency_ms") : 500);
            default -> throw new IllegalArgumentException("simulation.entry_fill: signal_price or captured_book, not " + mode);
        };
    }

    private static java.util.Set<String> names(Object list) {
        return ((java.util.List<?>) list).stream().map(String::valueOf).collect(java.util.stream.Collectors.toSet());
    }

    /** The budget multiplier for an entry at this RVOL (risk v17: the factor at or above the threshold, else 1). */
    public double boost(double rvolTod) {
        return !Double.isNaN(rvolBoostThreshold) && rvolTod >= rvolBoostThreshold ? rvolBoostFactor : 1.0;
    }

    /** v14: whether the stop-risk cap is on. */
    public boolean capsStopRisk() {
        return !Double.isNaN(maxStopRiskPct);
    }

    /** v12 (A-378): true when an entry at this RVOL is taken at full size whatever the size step (a missing RVOL: no). */
    public boolean fullSizeAt(double rvolTod) {
        return !Double.isNaN(convictionRvolFull) && rvolTod >= convictionRvolFull;
    }
}
