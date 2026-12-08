package com.autotrade.features.regime;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

import com.autotrade.core.time.MarketTime;
import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.features.snapshot.GammaFeatures;
import com.autotrade.features.snapshot.StructureFeatures;

/**
 * Regime Phase 0 (docs/REGIME-PHASE0.md): turns one underlying's feature snapshots into one {@link RegimeSnapshot} a
 * minute. Observational only: it reads the (immutable) snapshots it is given and its own state, and nothing in the
 * trading path reads what it returns.
 *
 * <p>Bars: the features engine closes every one-minute spot bar that ended at or before a snapshot's time before it
 * takes the snapshot ({@code StructureState.advanceTo}), so the snapshot at M:00 carries the true tick OHLC of minute
 * M−1 ({@code structure.lastMinuteHigh / Low / Close}). The tracker appends that bar once per observed minute, so the
 * trend and volatility windows end at the latest completed minute (no lag) and use real highs and lows. A minute whose
 * spot is 60 s or more old (no tick in the minute that just ended: a feed gap) adds no bar and is counted in
 * {@code gapMinutes60}, so a gap is never filled with a repeated price.
 *
 * <p>Point in time: the output for minute M uses only the snapshot of M (built from events before it) and earlier
 * snapshots. The same snapshots in the same order always give the same output (live and replay share this class).
 * One minute is emitted at most once, from 09:16 to 15:30 IST; nothing before 09:15 is used.
 *
 * <p>Not thread-safe: one tracker per underlying, fed from the session's snapshot thread (under its lock).
 */
public final class RegimeTracker {

    static final LocalTime FIRST = LocalTime.of(9, 16);
    static final LocalTime LAST = LocalTime.of(15, 30);
    static final double ANNUAL = Math.sqrt(252.0 * 375.0);
    static final double STALE_SPOT_SEC = 60;
    static final double STALE_OPTION_SEC = 120;
    static final int WARMUP_BARS = 120;                       // ADX60 needs 2 × 60 completed bars
    static final int GAP_WINDOW = 60;

    record Bar(double high, double low, double close) {}

    private final String underlying;
    private LocalDate session;
    private LocalTime lastEmitted;
    private double firstVix = Double.NaN;
    private final List<Bar> bars = new ArrayList<>();
    private final Deque<Boolean> fresh = new ArrayDeque<>();   // the last GAP_WINDOW observed minutes: a bar added?

    public RegimeTracker(String underlying) {
        this.underlying = underlying;
    }

    /** The regime state when {@code s} is the first snapshot of a new minute inside 09:16–15:30, else null. */
    public RegimeSnapshot onSnapshot(FeatureSnapshot s) {
        if (!underlying.equals(s.underlying())) {
            throw new IllegalArgumentException("tracker for " + underlying + " got " + s.underlying());
        }
        if (!s.session().equals(session)) {
            reset(s.session());
        }
        LocalTime minute = s.time().atZone(MarketTime.IST).toLocalTime().truncatedTo(ChronoUnit.MINUTES);
        if (minute.isBefore(FIRST) || minute.isAfter(LAST) || (lastEmitted != null && !minute.isAfter(lastEmitted))) {
            return null;
        }
        double vix = s.volatility() == null ? Double.NaN : s.volatility().vix();
        if (Double.isNaN(firstVix) && Double.isFinite(vix) && vix > 0) {
            firstVix = vix;                                    // the first VIX seen from 09:16 (snapshots start then)
        }
        boolean added = addBar(s);
        RegimeSnapshot out;
        try {
            out = build(s, vix);
        } catch (RuntimeException e) {                        // leave no trace: the minute stays open for the next snapshot
            if (added) {
                bars.removeLast();
            }
            throw e;
        }
        recordFresh(added);
        lastEmitted = minute;
        return out;
    }

    private void reset(LocalDate day) {
        session = day;
        lastEmitted = null;
        firstVix = Double.NaN;
        bars.clear();
        fresh.clear();
    }

    /** Appends the minute that just ended, unless the feed had no tick in it. */
    private boolean addBar(FeatureSnapshot s) {
        StructureFeatures st = s.structure();
        if (st == null || !(s.secondsSinceSpot() < STALE_SPOT_SEC)) {
            return false;
        }
        double h = st.lastMinuteHigh(), l = st.lastMinuteLow(), c = st.lastMinuteClose();
        if (!(h > 0) || !(l > 0) || !(c > 0) || h < l) {
            return false;
        }
        bars.add(new Bar(h, l, c));
        return true;
    }

    private void recordFresh(boolean added) {
        fresh.addLast(added);
        if (fresh.size() > GAP_WINDOW) {
            fresh.removeFirst();
        }
    }

    private RegimeSnapshot build(FeatureSnapshot s, double vix) {
        StructureFeatures st = s.structure();
        double spot = s.spot();
        double atr = st == null ? Double.NaN : st.atr3m();
        double open = st == null ? Double.NaN : st.dayOpen();
        boolean atrOk = Double.isFinite(atr) && atr > 0;
        boolean spotOk = Double.isFinite(spot) && spot > 0;
        boolean openOk = Double.isFinite(open) && open > 0;
        double spotAge = s.secondsSinceSpot();
        double optionAge = s.secondsSinceOption();
        double vixAge = s.volatility() == null ? Double.NaN : s.volatility().secondsSinceVix();
        int gaps = (int) fresh.stream().filter(f -> !f).count();

        String quality;
        if (!spotOk || !atrOk || !openOk) {
            quality = RegimeSnapshot.MISSING;
        } else if (!(spotAge < STALE_SPOT_SEC) || !(optionAge <= STALE_OPTION_SEC)) {
            quality = RegimeSnapshot.STALE;
        } else if (bars.size() < WARMUP_BARS) {
            quality = RegimeSnapshot.WARMUP;
        } else {
            quality = RegimeSnapshot.OK;
        }

        int n = bars.size();
        double move30 = n > 30 && atrOk ? (bars.get(n - 1).close() - bars.get(n - 31).close()) / atr : Double.NaN;
        double rv30 = realisedVol(30);
        double straddle = straddleMid(s.gamma());
        double prevRange = st == null || !(st.prevClose() > 0) ? Double.NaN : (st.pdh() - st.pdl()) / st.prevClose() * 100;
        GammaFeatures g = s.gamma();
        double spread = g == null ? Double.NaN : maxFinite(g.atmCeSpreadPct(), g.atmPeSpreadPct());
        boolean dteKnown = s.regime() != null && s.regime().expiry() != null && !s.regime().expiry().isBlank();
        int dte = dteKnown ? s.regime().dteTradingDays() : -1;

        return new RegimeSnapshot(underlying, s.session(), s.time(),
                Double.isFinite(spotAge) && spotAge >= 0 ? s.time().minusMillis(Math.round(spotAge * 1000)) : null,
                RegimeSnapshot.VERSION, s.featuresHash(), quality, n, gaps, spotAge, optionAge, vixAge,
                efficiencyRatio(30), efficiencyRatio(60), adx(30), adx(60), move30,
                atrOk && spotOk && openOk ? (spot - open) / atr : Double.NaN,
                rv30, vix,
                Double.isFinite(vix) && firstVix > 0 ? (vix / firstVix - 1) * 100 : Double.NaN,
                s.volatility() == null ? Double.NaN : s.volatility().vixChangeDay(),
                Double.isFinite(rv30) && vix > 0 ? rv30 / (vix / 100) : Double.NaN,
                prevRange,
                s.regime() == null ? Double.NaN : s.regime().dayRangeVsExpected(),
                dte, dteKnown ? s.regime().minutesToExpiryClose() : -1, dteKnown ? Boolean.valueOf(dte == 0) : null,
                straddle,
                Double.isFinite(straddle) && spotOk ? straddle / spot * 100 : Double.NaN,
                spread, s.options() == null ? Double.NaN : s.options().gexShare(),
                openOk && spotOk ? (spot / open - 1) * 100 : Double.NaN,
                st == null ? Double.NaN : st.distPdhAtr(),
                st == null ? Double.NaN : st.distPdlAtr(),
                st == null ? Double.NaN : st.distVwapAtr());
    }

    /** |close − close n bars earlier| / Σ|bar-to-bar change| over the last n completed bars; NaN before n + 1 bars. */
    double efficiencyRatio(int n) {
        int size = bars.size();
        if (size < n + 1) {
            return Double.NaN;
        }
        double path = 0;
        for (int i = size - n; i < size; i++) {
            path += Math.abs(bars.get(i).close() - bars.get(i - 1).close());
        }
        return path == 0 ? Double.NaN : Math.abs(bars.get(size - 1).close() - bars.get(size - 1 - n).close()) / path;
    }

    /**
     * Wilder's ADX with period n on the completed one-minute tick bars: TR, +DM and −DM Wilder-smoothed from the sum of
     * the first n, ADX seeded with the mean of the first n DX values; NaN before 2 × n bars.
     */
    double adx(int n) {
        int size = bars.size();
        if (size < 2 * n) {
            return Double.NaN;
        }
        double tr = 0, plus = 0, minus = 0, adx = Double.NaN, dxSum = 0;
        int dxCount = 0;
        for (int i = 1; i < size; i++) {
            Bar b = bars.get(i), p = bars.get(i - 1);
            double t = Math.max(b.high() - b.low(), Math.max(Math.abs(b.high() - p.close()), Math.abs(b.low() - p.close())));
            double up = b.high() - p.high(), down = p.low() - b.low();
            double pdm = up > down && up > 0 ? up : 0, mdm = down > up && down > 0 ? down : 0;
            if (i <= n) {
                tr += t;
                plus += pdm;
                minus += mdm;
                if (i < n) {
                    continue;
                }
            } else {
                tr = tr - tr / n + t;
                plus = plus - plus / n + pdm;
                minus = minus - minus / n + mdm;
            }
            double pdi = tr == 0 ? 0 : 100 * plus / tr, mdi = tr == 0 ? 0 : 100 * minus / tr;
            double dx = pdi + mdi == 0 ? 0 : 100 * Math.abs(pdi - mdi) / (pdi + mdi);
            if (dxCount < n) {
                dxSum += dx;
                if (++dxCount == n) {
                    adx = dxSum / n;
                }
            } else {
                adx = (adx * (n - 1) + dx) / n;
            }
        }
        return adx;
    }

    /** Annualised sample standard deviation of the last n one-minute log returns; NaN before n + 1 bars. */
    double realisedVol(int n) {
        int size = bars.size();
        if (size < n + 1) {
            return Double.NaN;
        }
        double sum = 0, sumSq = 0;
        for (int i = size - n; i < size; i++) {
            double r = Math.log(bars.get(i).close() / bars.get(i - 1).close());
            sum += r;
            sumSq += r * r;
        }
        double mean = sum / n;
        return Math.sqrt(Math.max(0, (sumSq - n * mean * mean) / (n - 1))) * ANNUAL;
    }

    /** Test hook: bars appended so far. */
    void addBarForTest(double high, double low, double close) {
        bars.add(new Bar(high, low, close));
    }

    /** The ATM straddle's mid (call + put of one strike); NaN when the two legs are not the same strike or unquoted. */
    static double straddleMid(GammaFeatures g) {
        if (g == null || !(g.atmCeStrike() > 0) || g.atmCeStrike() != g.atmPeStrike()) {
            return Double.NaN;
        }
        double mid = g.atmCeMid() + g.atmPeMid();
        return Double.isFinite(mid) && mid > 0 ? mid : Double.NaN;
    }

    private static double maxFinite(double a, double b) {
        return Double.isFinite(a) ? Double.isFinite(b) ? Math.max(a, b) : a : b;
    }
}
