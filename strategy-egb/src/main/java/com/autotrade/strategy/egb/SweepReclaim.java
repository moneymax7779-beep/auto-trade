package com.autotrade.strategy.egb;

import java.time.Duration;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.features.snapshot.StructureFeatures;
import com.autotrade.strategy.OptionSide;

/**
 * A-751 (swr): the 1-hour high/low liquidity sweep and reclaim, as taught in the video the user asked to test: a completed
 * 5-minute candle trades through the last completed 1-hour candle's low (high) and closes back inside; within the next
 * {@code setup.cisd_within_bars} 5-minute candles a close through the CISD level (the open of the first candle of the
 * opposite-coloured run that ends at the sweep) confirms; then the first minute close back at the CISD level within
 * {@code setup.retest_within_min} minutes is the entry (the video's limit order at the retest). Stop: the sweep's extreme
 * {@code setup.stop_buffer_atr} ATR3m beyond; target: the 1-hour candle's opposite level {@code setup.target_buffer_atr}
 * ATR3m short; no entry below {@code setup.min_reward_risk}. A close beyond the sweep's extreme cancels the setup at every
 * step. Candles are 09:15-based and built from the one-minute snapshots (each minute's high / low is its close, widened to
 * the day high / low when that moved in the minute), so a wick inside a minute is not seen.
 */
final class SweepReclaim extends SetupStrategy {

    /** A-751 debug: one log line per setup event (sweep, CISD, retest, drop and its reason); no effect on decisions. */
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(SweepReclaim.class);

    private static final LocalTime OPEN = LocalTime.of(9, 15);

    /** An OHLC candle of {@code minutes} minutes; {@code index} counts from 09:15. */
    static final class Candle {
        final int index;
        final double open;
        double high, low, close;

        Candle(int index, double open, double high, double low, double close) {
            this.index = index;
            this.open = open;
            this.high = high;
            this.low = low;
            this.close = close;
        }

        boolean bullish() {
            return close > open;
        }

        boolean bearish() {
            return close < open;
        }
    }

    /** One side's setup: a sweep waiting for its CISD, then for its retest. */
    static final class Setup {
        final boolean up;                     // true: a sweep of the low, the trade is a call
        final double cisd;                    // the CISD level
        final double target;                  // the 1-hour candle's opposite level (before the buffer)
        double extreme;                       // the sweep's extreme (lowest low / highest high since the sweep)
        int barsLeft;
        LocalTime confirmedAt;                // null until the CISD close

        Setup(boolean up, double cisd, double target, double extreme, int barsLeft) {
            this.up = up;
            this.cisd = cisd;
            this.target = target;
            this.extreme = extreme;
            this.barsLeft = barsLeft;
        }
    }

    private final int cisdWithinBars;
    private final int retestWithinMin;
    private final double stopBufferAtr;
    private final double targetBufferAtr;
    private final double minRewardRisk;
    /** A-752: > 0 = the exit target this many ATR3m beyond the 1-hour level (the 1:2 check keeps v1's target); 0 = off. */
    private final double targetBeyondAtr;
    /** A-754: the exit stop this many ATR3m beyond the sweep's extreme (the 1:2 check keeps stop_buffer_atr); default = stop_buffer_atr. */
    private final double exitStopBufferAtr;
    /** A-760: true = enter on the CISD close itself (no retest); default false. */
    private final boolean entryAtCisd;
    /** A-760: skip an entry whose stop is nearer than this many ATR3m to the entry spot; 0 = off (default). */
    private final double minRiskAtr;
    /**
     * A-774: the 5-minute ATM ± 5 option-OI gate at the retest: 0 = off (default), +1 = "with" (enter only if put minus call
     * OI change over the 5 minutes ending now points the trade's way), -1 = "against" (only if it points the other way).
     */
    private final int oiFlow5m;

    private Candle bar5, bar60;
    private final List<Candle> done5 = new ArrayList<>();
    private Candle lastHour;                  // the most recent completed 1-hour candle
    private Candle levelsHour;                // the 1-hour candle whose levels the running 5-minute candle is judged on
    private boolean lowUsed, highUsed;        // levels used once each (per 1-hour candle)
    private int levelsHourUsedIndex = -1;
    private Setup bull, bear;
    private double lastClose = Double.NaN, lastDayHigh = Double.NaN, lastDayLow = Double.NaN;

    SweepReclaim(ThresholdConfig c) {
        super(c);
        cisdWithinBars = c.getInt("setup.cisd_within_bars");
        retestWithinMin = c.getInt("setup.retest_within_min");
        stopBufferAtr = c.getDouble("setup.stop_buffer_atr");
        targetBufferAtr = c.getDouble("setup.target_buffer_atr");
        minRewardRisk = c.getDouble("setup.min_reward_risk");
        targetBeyondAtr = c.has("setup.target_beyond_atr") ? c.getDouble("setup.target_beyond_atr") : 0;
        if (!(targetBeyondAtr >= 0)) {
            throw new IllegalArgumentException("sweep-reclaim: setup.target_beyond_atr must be >= 0");
        }
        exitStopBufferAtr = c.has("setup.exit_stop_buffer_atr") ? c.getDouble("setup.exit_stop_buffer_atr") : stopBufferAtr;
        if (!(exitStopBufferAtr >= 0)) {
            throw new IllegalArgumentException("sweep-reclaim: setup.exit_stop_buffer_atr must be >= 0");
        }
        entryAtCisd = c.has("setup.entry_at_cisd") && c.getBoolean("setup.entry_at_cisd");
        minRiskAtr = c.has("setup.min_risk_atr") ? c.getDouble("setup.min_risk_atr") : 0;
        if (!(minRiskAtr >= 0)) {
            throw new IllegalArgumentException("sweep-reclaim: setup.min_risk_atr must be >= 0");
        }
        String gate = c.has("setup.oi_flow_5m") ? c.getString("setup.oi_flow_5m") : "off";
        oiFlow5m = switch (gate) {
            case "off" -> 0;
            case "with" -> 1;
            case "against" -> -1;
            default -> throw new IllegalArgumentException("sweep-reclaim: setup.oi_flow_5m must be off, with or against");
        };
        if (cisdWithinBars < 1 || retestWithinMin < 1 || !(stopBufferAtr >= 0) || !(targetBufferAtr >= 0) || !(minRewardRisk > 0)) {
            throw new IllegalArgumentException("sweep-reclaim: cisd_within_bars and retest_within_min >= 1, buffers >= 0, "
                    + "min_reward_risk > 0");
        }
    }

    @Override
    protected Entry evaluate(FeatureSnapshot s, LocalTime time, boolean canEnter, Map<String, Boolean> c) {
        StructureFeatures st = s.structure();
        double spot = s.spot();
        LocalTime minute = time.minusMinutes(1).withSecond(0).withNano(0);   // the snapshot at t closes minute t-1
        if (!Double.isFinite(spot) || minute.isBefore(OPEN)) {
            return null;
        }
        double hi = spot, lo = spot;
        if (Double.isFinite(st.dayHigh()) && Double.isFinite(lastDayHigh) && st.dayHigh() > lastDayHigh) hi = Math.max(hi, st.dayHigh());
        if (Double.isFinite(st.dayLow()) && Double.isFinite(lastDayLow) && st.dayLow() < lastDayLow) lo = Math.min(lo, st.dayLow());
        if (Double.isFinite(st.dayHigh())) lastDayHigh = st.dayHigh();
        if (Double.isFinite(st.dayLow())) lastDayLow = st.dayLow();
        double open = Double.isFinite(lastClose) ? lastClose : spot;
        lastClose = spot;

        int m = (int) Duration.between(OPEN, minute).toMinutes();
        bar5 = add(bar5, m / 5, open, hi, lo, spot, true);
        bar60 = add(bar60, m / 60, open, hi, lo, spot, false);
        if ((m + 1) % 60 == 0 && bar60 != null) {                 // the hour's last minute: the 1-hour candle is complete
            lastHour = bar60;
            bar60 = null;
        }
        if ((m + 1) % 5 == 0 && bar5 != null) {                   // the 5-minute candle is complete
            onBar5(bar5, st.atr3m());
            bar5 = null;
        }

        Entry entry = null;
        for (Setup x : new Setup[] {bull, bear}) {
            if (entryAtCisd && x != null && x.confirmedAt != null) {             // A-760: the CISD close is the entry
                drop(x);
                double atr = st.atr3m();
                if (!(atr > 0)) {
                    dbg(time, x, "DROP no ATR at the CISD close");
                    continue;
                }
                double sign = x.up ? 1 : -1;
                double stop = x.extreme - sign * stopBufferAtr * atr;
                double target = x.target - sign * targetBufferAtr * atr;
                double risk = sign * (spot - stop);
                double rr = risk > 0 ? sign * (target - spot) / risk : Double.NaN;
                boolean riskOk = risk >= minRiskAtr * atr && risk > 0;
                boolean rrOk = rr >= minRewardRisk;
                c.put(x.up ? "cisd_up_ok" : "cisd_down_ok", riskOk && rrOk);
                ctx(time, x, s, spot);
                dbg(time, x, String.format("CISD-ENTRY spot %.2f stop %.2f target %.2f rr %.2f risk_atr %.2f canEnter %s -> %s", spot, stop,
                        target, rr, risk / atr, canEnter, !riskOk ? "DROP risk below " + minRiskAtr + " ATR" : !rrOk ? "DROP rr below "
                        + minRewardRisk : canEnter && entry == null ? "ENTRY" : "no entry (window/position)"));
                if (canEnter && entry == null && riskOk && rrOk) {
                    entry = newEntry(x, sign, atr, target);
                }
                continue;
            }
            if (x == null || x.confirmedAt == null || !time.isAfter(x.confirmedAt)) {
                continue;
            }
            double sign = x.up ? 1 : -1;
            if (sign * (spot - x.extreme) < 0 || Duration.between(x.confirmedAt, time).toMinutes() > retestWithinMin) {
                dbg(time, x, sign * (spot - x.extreme) < 0 ? "DROP close beyond extreme after CISD, spot " + spot
                        : "DROP no retest within " + retestWithinMin + " min");
                drop(x);                                                // closed beyond the extreme, or no retest in time
                continue;
            }
            if (sign * (spot - x.cisd) > 0) {
                continue;                                               // not back at the CISD level yet
            }
            drop(x);                                                    // the retest: one try, taken or not
            double atr = st.atr3m();
            if (!(atr > 0)) {
                dbg(time, x, "DROP no ATR at the retest");
                continue;
            }
            double stop = x.extreme - sign * stopBufferAtr * atr;
            double target = x.target - sign * targetBufferAtr * atr;
            double rr = sign * (target - spot) / (sign * (spot - stop));
            c.put(x.up ? "retest_up_rr_ok" : "retest_down_rr_ok", rr >= minRewardRisk);
            boolean oiOk = true;
            String oiNote = "";
            if (oiFlow5m != 0) {                                        // A-774
                double ce5 = Double.NaN, pe5 = Double.NaN;
                try {
                    ce5 = s.options().atmBand5CallChange5m();
                    pe5 = s.options().atmBand5PutChange5m();
                } catch (RuntimeException e) {
                    // no options features: the gate fails
                }
                double flow = sign * (pe5 - ce5);
                oiOk = Double.isFinite(flow) && flow * oiFlow5m > 0;
                c.put(x.up ? "retest_up_oi_ok" : "retest_down_oi_ok", oiOk);
                oiNote = String.format(" oi5 ce %+.0f pe %+.0f flow %+.0f %s", ce5, pe5, flow, oiOk ? "pass" : "VETO");
            }
            ctx(time, x, s, spot);                                      // A-758: log only
            dbg(time, x, String.format("RETEST spot %.2f stop %.2f target %.2f rr %.2f canEnter %s%s -> %s", spot, stop, target, rr,
                    canEnter, oiNote, rr < minRewardRisk ? "DROP rr below " + minRewardRisk : !oiOk ? "DROP oi_flow_5m"
                            : canEnter && entry == null ? "ENTRY" : "no entry (window/position)"));
            if (canEnter && entry == null && oiOk && rr >= minRewardRisk && sign * (spot - stop) >= minRiskAtr * atr) {
                entry = newEntry(x, sign, atr, target);
            }
        }
        c.put("bull_setup", bull != null);
        c.put("bear_setup", bear != null);
        return entry;
    }

    private Entry newEntry(Setup x, double sign, double atr, double target) {
        double exitTarget = targetBeyondAtr > 0 ? x.target + sign * targetBeyondAtr * atr : target;   // A-752
        double exitStop = x.extreme - sign * exitStopBufferAtr * atr;                                   // A-754
        return new Entry(x.up ? OptionSide.CE : OptionSide.PE, exitStop, exitTarget, x.up ? "SWEEP_RECLAIM_LOW" : "SWEEP_RECLAIM_HIGH");
    }

    private Candle add(Candle bar, int index, double open, double hi, double lo, double close, boolean five) {
        if (bar != null && bar.index != index) {                   // a gap left the previous candle unfinished: close it
            if (five) {
                onBar5(bar, current == null ? Double.NaN : current.structure().atr3m());
            } else {
                lastHour = bar;
            }
            bar = null;
        }
        if (bar == null) {
            if (five) {
                levelsHour = lastHour;                                 // a 5-minute candle is judged on the hour before it
            }
            return new Candle(index, open, Math.max(open, hi), Math.min(open, lo), close);
        }
        bar.high = Math.max(bar.high, hi);
        bar.low = Math.min(bar.low, lo);
        bar.close = close;
        return bar;
    }

    private void onBar5(Candle b, double atr) {
        done5.add(b);
        for (Setup x : new Setup[] {bull, bear}) {                    // setups waiting for their CISD close
            if (x == null || x.confirmedAt != null) {
                continue;
            }
            double sign = x.up ? 1 : -1;
            if (sign * (b.close - x.extreme) < 0) {
                dbg(barEnd(b), x, "DROP 5m close " + b.close + " beyond extreme before CISD");
                drop(x);
                continue;
            }
            x.extreme = x.up ? Math.min(x.extreme, b.low) : Math.max(x.extreme, b.high);
            if (sign * (b.close - x.cisd) > 0) {
                x.confirmedAt = barEnd(b);
                dbg(x.confirmedAt, x, "CISD 5m close " + b.close);
            } else if (--x.barsLeft <= 0) {
                dbg(barEnd(b), x, "DROP no CISD within " + cisdWithinBars + " candles");
                drop(x);
            }
        }
        for (Setup x : new Setup[] {bull, bear}) {                    // extremes after the CISD, before the retest
            if (x != null && x.confirmedAt != null) {
                x.extreme = x.up ? Math.min(x.extreme, b.low) : Math.max(x.extreme, b.high);
            }
        }
        Candle h = levelsHour;
        if (h == null) {
            return;
        }
        if (h.index != levelsHourUsedIndex) {                         // a new 1-hour candle: both its levels unused
            levelsHourUsedIndex = h.index;
            lowUsed = false;
            highUsed = false;
        }
        if (bull == null && !lowUsed && b.low < h.low && b.close > h.low) {
            lowUsed = true;
            double cisd = runOpen(false);
            if (Double.isFinite(cisd)) {
                bull = new Setup(true, cisd, h.high, b.low, cisdWithinBars);
                dbg(barEnd(b), bull, "SWEEP of hour low " + h.low + " (hour high " + h.high + "), 5m low " + b.low + " close " + b.close);
            } else {
                LOG.info("A751DBG {} {} up NO-SETUP sweep of {} but no bearish run for a CISD level", underlying(), barEnd(b), h.low);
            }
        }
        if (bear == null && !highUsed && b.high > h.high && b.close < h.high) {
            highUsed = true;
            double cisd = runOpen(true);
            if (Double.isFinite(cisd)) {
                bear = new Setup(false, cisd, h.low, b.high, cisdWithinBars);
                dbg(barEnd(b), bear, "SWEEP of hour high " + h.high + " (hour low " + h.low + "), 5m high " + b.high + " close " + b.close);
            } else {
                LOG.info("A751DBG {} {} down NO-SETUP sweep of {} but no bullish run for a CISD level", underlying(), barEnd(b), h.high);
            }
        }
    }

    /**
     * The open of the first candle of the run of bearish ({@code bullishRun} false) or bullish candles that ends at the
     * newest completed candle (or the one before it, when the newest is the other colour); NaN when there is none.
     */
    private double runOpen(boolean bullishRun) {
        int i = done5.size() - 1;
        if (i >= 0 && !(bullishRun ? done5.get(i).bullish() : done5.get(i).bearish())) {
            i--;
        }
        double open = Double.NaN;
        while (i >= 0 && (bullishRun ? done5.get(i).bullish() : done5.get(i).bearish())) {
            open = done5.get(i).open;
            i--;
        }
        return open;
    }

    private String underlying() {
        return current == null ? "?" : current.underlying();
    }

    /** A-758: the engine's greeks / positioning at a retest, one log line (no behaviour change). */
    private void ctx(LocalTime t, Setup x, FeatureSnapshot s, double spot) {
        if (!LOG.isInfoEnabled()) {
            return;
        }
        StringBuilder b = new StringBuilder();
        java.util.function.BiConsumer<String, Object> put = (k, v) -> b.append(' ').append(k).append('=').append(
                v instanceof Double d ? String.format("%.6g", d) : String.valueOf(v));
        put.accept("spot", spot);
        try {
            var g = s.gamma();
            put.accept("gammaPct", g.gammaPct()); put.accept("gammaRegime", g.gammaRegime());
            put.accept("ceDelta", g.atmCeDelta()); put.accept("ceGamma", g.atmCeGamma()); put.accept("ceTheta", g.atmCeThetaPerMin());
            put.accept("ceMid", g.atmCeMid()); put.accept("ceSpread", g.atmCeSpreadPct());
            put.accept("peDelta", g.atmPeDelta()); put.accept("peGamma", g.atmPeGamma()); put.accept("peTheta", g.atmPeThetaPerMin());
            put.accept("peMid", g.atmPeMid()); put.accept("peSpread", g.atmPeSpreadPct());
            put.accept("itmCeDelta", g.itmCeDelta()); put.accept("itmPeDelta", g.itmPeDelta());
        } catch (RuntimeException e) { put.accept("gammaErr", e.getClass().getSimpleName()); }
        try {
            var o = s.options();
            put.accept("ceIv", o.atmCeIv()); put.accept("peIv", o.atmPeIv()); put.accept("ivChg5", o.atmIvChange5m());
            put.accept("ivSkew", o.ivSkew()); put.accept("straddleChg5", o.straddleChange5m()); put.accept("gexShare", o.gexShare());
            put.accept("ceOiChg5", o.ceOiChange5m()); put.accept("peOiChg5", o.peOiChange5m());
            put.accept("ceOiFlow", o.ceOiFlow()); put.accept("peOiFlow", o.peOiFlow());
        } catch (RuntimeException e) { put.accept("optErr", e.getClass().getSimpleName()); }
        try {
            var v = s.volatility();
            put.accept("vix", v.vix()); put.accept("vixChg15", v.vixChange15m()); put.accept("ivPct", v.atmIvPercentile()); put.accept("rvIv", v.rvIvRatio());
        } catch (RuntimeException e) { put.accept("volErr", e.getClass().getSimpleName()); }
        try {
            var f = s.futures();
            put.accept("futOiChg3", f.oiChange3m()); put.accept("futOiState", f.oiState()); put.accept("basisChg3", f.basisChange3m());
            put.accept("rvol", f.rvolTod()); put.accept("mom3", f.momentum3m());
        } catch (RuntimeException e) { put.accept("futErr", e.getClass().getSimpleName()); }
        try {
            put.accept("moverBreadth", s.breadth().moverBreadth()); put.accept("dayBreadth", s.breadth().dayBreadth());
        } catch (RuntimeException e) { put.accept("brErr", e.getClass().getSimpleName()); }
        try {
            put.accept("dte", s.regime().dteTradingDays());
        } catch (RuntimeException e) { put.accept("dteErr", e.getClass().getSimpleName()); }
        dbg(t, x, "CTX" + b);
    }

    private void dbg(LocalTime t, Setup x, String what) {
        if (LOG.isInfoEnabled()) {
            LOG.info("A751DBG {} {} {} cisd {} extreme {} target {} : {}", underlying(), t, x.up ? "up" : "down",
                    String.format("%.2f", x.cisd), String.format("%.2f", x.extreme), String.format("%.2f", x.target), what);
        }
    }

    private static LocalTime barEnd(Candle b) {
        return OPEN.plusMinutes(5L * (b.index + 1));
    }

    private void drop(Setup x) {
        if (x == bull) {
            bull = null;
        } else if (x == bear) {
            bear = null;
        }
    }
}
