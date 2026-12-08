package com.autotrade.features.regime;

import java.time.Instant;
import java.time.LocalDate;

/**
 * Regime Phase 0 (docs/REGIME-PHASE0.md): the market state of one underlying at {@code obsTime}, observed only. Nothing
 * in the trading path reads it. Every value is computed from what was known at {@code obsTime}: the feature snapshot of
 * that moment (itself built only from events received before it) and the one-minute tick bars of spot completed by then.
 * NaN = not known (warm-up, missing or stale input); nothing is filled in. No label: Phase 0 stores features only, the
 * thresholds that would turn them into regimes are fitted in Phase 1 on 2024–25 bars.
 *
 * <p>Units: ratios are plain numbers, {@code *Pct} are percent, {@code *Atr} are multiples of the snapshot's ATR3m,
 * {@code rv30} is annualised (√(252 × 375)), VIX in index points, ages in seconds.
 */
public record RegimeSnapshot(
        String underlying,
        LocalDate session,
        /** the feature snapshot's time: the decision time this state belongs to */
        Instant obsTime,
        /** the newest input used: obsTime minus the spot's age (the data watermark); null when the spot's age is unknown */
        Instant dataWatermark,
        String featureVersion,
        /** the features file hash of the snapshot it was built from */
        String featuresHash,
        String quality,
        int barsSeen,
        /** observed minutes among the last 60 whose ended minute had no spot tick (feed gap): no bar was added for them */
        int gapMinutes60,
        double spotAgeSec,
        double optionAgeSec,
        double vixAgeSec,
        // trend
        double er30,
        double er60,
        double adx30,
        double adx60,
        double move30Atr,
        double dayMoveAtr,
        // volatility
        double rv30,
        double vix,
        double vixChangeOpenPct,
        double vixChangePrevClosePts,
        double rv30VsVix,
        double prevDayRangePct,
        double dayRangeVsExpected,
        // expiry
        int dteTradingDays,
        long minutesToExpiryClose,
        /** null when the expiry is unknown */
        Boolean expiryDay,
        double straddleMid,
        /** straddle_mid / spot × 100: the ATM straddle as a % of spot (comparable when the ATM strike rolls) */
        double straddlePctOfSpot,
        double straddleSpreadPct,
        double gexProxy,
        // market position
        double spotVsOpenPct,
        double distPdhAtr,
        double distPdlAtr,
        double distVwapProxyAtr) {

    public static final String VERSION = "regime-features-v1";

    /** Quality: every input this version uses is present and fresh. */
    public static final String OK = "OK";
    /** Fewer completed bars than the longest lookback needs (2 × 60 for ADX60): the long-window values are NaN. */
    public static final String WARMUP = "WARMUP";
    /** Spot 60 s or older, or options older than 120 s, at obsTime. */
    public static final String STALE = "STALE";
    /** Spot, ATR3m or the day's open unknown: the snapshot cannot be described. */
    public static final String MISSING = "MISSING";
}
