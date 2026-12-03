package com.autotrade.strategy.egb;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.time.MarketTime;
import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.strategy.Decision;
import com.autotrade.strategy.MarketState;
import com.autotrade.strategy.OptionSide;
import com.autotrade.strategy.OrderIntent;
import com.autotrade.strategy.PositionView;
import com.autotrade.strategy.SideView;
import com.autotrade.strategy.Stage;
import com.autotrade.strategy.Strategy;

/**
 * Shared frame of the five setup families (docs/studies/2026-10-06-five-setups.md, ledger A-036 to A-040): minute
 * closes, the entry window, never the index on its expiry day (when configured), one ATM option per trade, and exits on
 * index levels: the structure stop, the target level, a time stop, {@code flat_by}; a wide resting premium stop is the
 * emergency stop. A family supplies only {@link #evaluate}: its state update each minute and, when allowed, an entry.
 */
abstract class SetupStrategy implements Strategy {

    /** What to buy and the plan: stop and target are index levels (NaN = none). */
    record Entry(OptionSide side, double stop, double target, String reason) {
    }

    protected final ThresholdConfig config;
    private final LocalTime entryFrom;
    private final LocalTime lastNewEntry;
    private final LocalTime flatBy;
    private final int timeStopMin;
    /**
     * A-469: from this many minutes after the entry, exit while the bid is below the average premium paid (0 = off); with
     * below_entry_0dte_only (default true) only when the option chain traded expires today (the expiry day's decay).
     */
    private final int belowEntryExitMin;
    private final boolean belowEntry0dteOnly;
    /** A-470: judge the bid as it stood at the end of each minute, not on every tick (one dip cut a winner in A-469). */
    private final boolean belowEntryMinuteClose;
    /** A-470: after a below-entry exit, no new entry in this index for the rest of the session (A-469 3 Nov re-entry). */
    private final boolean belowEntryNoReentry;
    private LocalTime beMinute;
    private double beLastBid = Double.NaN;
    private boolean belowEntryExited;
    /** A-603: the reason of the last exit this strategy sent (null before any). */
    protected String lastExitReason;
    /** A-087: the entry needs the ATM IV percentile at least this, or the ATM IV rising over 3 minutes (NaN = off). */
    private final double ivPercentileMin;
    /** A-088: the entry needs mover breadth at least this far in its direction (+ for calls, - for puts; NaN = off). */
    private final double breadthMinAgree;
    /** A-124: once the option's bid is this % above the average premium, the lock is armed (NaN = off). */
    private final double profitLockArmPct;
    /** A-124: an armed position exits when the bid falls back to this % above the average premium. */
    private final double profitLockFloorPct;
    private boolean profitLockArmed;
    /** A-103: inside [quietFrom, quietUntil) an entry needs the A-grade (IV and breadth below); null = no quiet window. */
    private final LocalTime quietFrom;
    private final LocalTime quietUntil;
    private final double quietIvPercentileMin;
    private final double quietBreadthMinAgree;
    private final boolean skipExpiringIndex;
    /** A-586: new entries only on the traded index's expiry day (dteTradingDays 0); off by default. */
    private final boolean expiryDayOnly;
    /** A-435 (sbr-v5): no new entry from this time when the traded index expires today (null = off). */
    private final LocalTime lastNewEntry0dte;
    private final double premiumStopPct;
    /** A-283: a premium target sold on the quote that reaches it (the order manager's bracket); NaN = none. */
    private final double premiumTargetPct;
    private final int strikeOffset;
    /** A-064/A-065: exit on a 3-minute close (09:15-based bars) back through the session VWAP. Default off. */
    private final boolean vwapTrail3m;
    /** A-065: false = ride without the target level (the runner). Default true. */
    private final boolean useTarget;
    /**
     * A-091: a peak trail on the held option (as the trend rider's A-049): armed once the bid is this % above the average
     * premium, then exit when the bid falls {@link #trailGivebackPct} % below its running peak. 0 = off.
     */
    private final double trailActivationPct;
    private final double trailGivebackPct;
    private double trailPeak = Double.NaN;

    /** A-407: the structure stop's minimum distance from the entry spot in ATR3m (NaN = off) and its grace in minutes. */
    private final double stopMinAtr;
    private final int stopGraceMin;
    /** A-755: after a minute close this many R in favour (R = entry spot to the entry's stop), the stop moves to the entry spot (NaN = off). */
    private final double breakevenAfterR;
    private double entrySpot = Double.NaN;
    private boolean breakevenArmed;
    /** A-756: after a minute close this many R in favour, exit on a close more than trailDistanceR R back from the best close (NaN = off). */
    private final double trailAfterR;
    private final double trailDistanceR;
    private double bestFavR = Double.NaN;

    /** Minute closes, newest last (the snapshot spot each minute). */
    protected final ArrayDeque<Double> closes = new ArrayDeque<>();

    private Entry plan;
    private Instant enteredAt;
    private boolean exitSent;
    private Map<String, Boolean> lastConditions = Map.of();

    protected SetupStrategy(ThresholdConfig config) {
        this.config = config;
        this.entryFrom = config.getTime("scope.entry_from");
        this.lastNewEntry = config.getTime("scope.last_new_entry");
        this.flatBy = config.getTime("scope.flat_by");
        this.timeStopMin = config.getInt("scope.time_stop_min");
        this.belowEntryExitMin = config.has("exits.below_entry_exit_min") ? config.getInt("exits.below_entry_exit_min") : 0;
        this.belowEntry0dteOnly = !config.has("exits.below_entry_0dte_only") || config.getBoolean("exits.below_entry_0dte_only");
        this.belowEntryMinuteClose = config.has("exits.below_entry_minute_close") && config.getBoolean("exits.below_entry_minute_close");
        this.belowEntryNoReentry = config.has("exits.below_entry_no_reentry") && config.getBoolean("exits.below_entry_no_reentry");
        this.ivPercentileMin = config.has("filters.iv_percentile_min") ? config.getDouble("filters.iv_percentile_min") : Double.NaN;
        this.breadthMinAgree = config.has("filters.breadth_min_agree") ? config.getDouble("filters.breadth_min_agree") : Double.NaN;
        this.profitLockArmPct = config.has("exits.profit_lock_arm_pct") ? config.getDouble("exits.profit_lock_arm_pct") : Double.NaN;
        this.profitLockFloorPct = config.has("exits.profit_lock_floor_pct") ? config.getDouble("exits.profit_lock_floor_pct") : Double.NaN;
        this.skipExpiringIndex = config.getBoolean("scope.skip_expiring_index");
        this.expiryDayOnly = config.has("scope.expiry_day_only") && config.getBoolean("scope.expiry_day_only");
        this.lastNewEntry0dte = config.has("scope.last_new_entry_0dte") ? config.getTime("scope.last_new_entry_0dte") : null;
        this.premiumStopPct = config.getDouble("exits.premium_stop_pct");
        // A-407: a structure stop at least stop_min_atr x ATR3m from the entry spot, and no STOP in the first stop_grace_min
        this.stopMinAtr = config.has("exits.stop_min_atr") ? config.getDouble("exits.stop_min_atr") : Double.NaN;
        this.stopGraceMin = config.has("exits.stop_grace_min") ? config.getInt("exits.stop_grace_min") : 0;
        this.breakevenAfterR = config.has("exits.breakeven_after_r") ? config.getDouble("exits.breakeven_after_r") : Double.NaN;
        if (!Double.isNaN(breakevenAfterR) && !(breakevenAfterR > 0)) {
            throw new IllegalArgumentException("exits.breakeven_after_r must be > 0");
        }
        this.trailAfterR = config.has("exits.trail_after_r") ? config.getDouble("exits.trail_after_r") : Double.NaN;
        this.trailDistanceR = config.has("exits.trail_distance_r") ? config.getDouble("exits.trail_distance_r") : Double.NaN;
        if (Double.isNaN(trailAfterR) != Double.isNaN(trailDistanceR)
                || !Double.isNaN(trailAfterR) && !(trailAfterR > 0 && trailDistanceR > 0)) {
            throw new IllegalArgumentException("exits.trail_after_r and exits.trail_distance_r: both or neither, both > 0");
        }
        this.premiumTargetPct = config.has("exits.premium_target_pct") ? config.getDouble("exits.premium_target_pct") : Double.NaN;
        this.strikeOffset = config.getInt("position.strike_offset");
        this.vwapTrail3m = config.has("exits.vwap_trail_3m") && config.getBoolean("exits.vwap_trail_3m");
        this.useTarget = !config.has("exits.use_target") || config.getBoolean("exits.use_target");
        this.trailActivationPct = config.has("exits.trail_activation_pct") ? config.getDouble("exits.trail_activation_pct") : 0;
        this.trailGivebackPct = config.has("exits.trail_giveback_pct") ? config.getDouble("exits.trail_giveback_pct") : 0;
        if (config.has("filters.quiet_window")) {                // A-103: "10:30-12:30"
            String[] w = config.getString("filters.quiet_window").split("-");
            this.quietFrom = LocalTime.parse(w[0].trim());
            this.quietUntil = LocalTime.parse(w[1].trim());
        } else {
            this.quietFrom = null;
            this.quietUntil = null;
        }
        this.quietIvPercentileMin = config.has("filters.quiet_iv_percentile_min")
                ? config.getDouble("filters.quiet_iv_percentile_min") : 50;
        this.quietBreadthMinAgree = config.has("filters.quiet_breadth_min_agree")
                ? config.getDouble("filters.quiet_breadth_min_agree") : 50;
    }

    @Override
    public String id() {
        return config.strategy();
    }

    @Override
    public String configHash() {
        return config.contentHash();
    }

    /**
     * The family's update for this minute ({@code closes} already holds this minute's close as the last element).
     * Records its conditions in {@code c}; returns an entry only when {@code canEnter}.
     */
    protected abstract Entry evaluate(FeatureSnapshot s, LocalTime time, boolean canEnter, Map<String, Boolean> c);

    @Override
    public Decision decide(FeatureSnapshot s, PositionView position) {
        current = s;                                         // A-649
        Instant now = s.time();
        LocalTime time = now.atZone(MarketTime.IST).toLocalTime();
        double spot = s.spot();
        if (Double.isFinite(spot)) {
            closes.addLast(spot);
            while (closes.size() > 240) {
                closes.removeFirst();
            }
        }
        boolean expiringIndex = skipExpiringIndex && s.regime().dteTradingDays() == 0;
        boolean window = !time.isBefore(entryFrom) && time.isBefore(lastNewEntry);
        if (expiryDayOnly) {                                     // A-586
            boolean expiryDay = s.regime().dteTradingDays() == 0;
            window = window && expiryDay;
        }
        Map<String, Boolean> c = new LinkedHashMap<>();
        if (lastNewEntry0dte != null && s.regime().dteTradingDays() == 0) {      // A-435: late 0DTE entries cut
            boolean early = time.isBefore(lastNewEntry0dte);
            c.put("expiry_window", early);
            window = window && early;
        }
        c.put("not_expiring_index", !expiringIndex);
        c.put("window", window);
        Entry entry = evaluate(s, time, window && !expiringIndex && !position.open() && Double.isFinite(spot), c);
        if (entry != null && belowEntryExited) {
            c.put("after_below_entry_exit", true);               // A-470: no re-entry today after a below-entry exit
            entry = null;
        }
        if (entry != null && !filtersPass(entry, s, c)) {
            entry = null;                                    // A-087 / A-088: the setup's trade, vetoed by its filter
        }
        if (entry != null && quietFrom != null && !time.isBefore(quietFrom) && time.isBefore(quietUntil)) {
            // A-103: the quiet window lets only an A-grade entry through (IV pct or IV rising, and breadth its way)
            double pct = s.volatility().atmIvPercentile(), change = s.options().atmIvChange3m(), b = s.breadth().moverBreadth();
            boolean grade = (pct >= quietIvPercentileMin || change > 0)
                    && (entry.side() == OptionSide.CE ? b >= quietBreadthMinAgree : b <= -quietBreadthMinAgree);
            c.put("quiet_window_a_grade", grade);
            if (!grade) {
                entry = null;
            }
        }

        List<OrderIntent> orders = new ArrayList<>();
        if (position.open()) {
            String exit = exitReason(position.side(), spot, now, time, s.structure().vwapSpotProxy());
            if (exit == null) {
                exit = customExit(s, position, time);              // a family's own exit (A-122); none by default
            }
            double beBid = position.bid();
            if (belowEntryMinuteClose) {                             // A-470: the bid at the close of the previous minute
                LocalTime minute = time.withSecond(0).withNano(0);
                boolean newMinute = beMinute != null && !minute.equals(beMinute);
                double closeBid = beLastBid;
                beMinute = minute;
                if (position.bid() > 0) {
                    beLastBid = position.bid();
                }
                beBid = newMinute ? closeBid : Double.NaN;
            }
            if (exit == null && belowEntryExitMin > 0 && !holdOnlyStructure() && enteredAt != null && position.averagePremium() > 0
                    && beBid > 0 && beBid < position.averagePremium()
                    && Duration.between(enteredAt, now).toMinutes() >= belowEntryExitMin
                    && (!belowEntry0dteOnly || (s.options() != null && s.options().expiry() != null
                            && s.options().expiry().equals(s.session().toString())))) {
                exit = "BELOW_ENTRY_" + belowEntryExitMin;           // A-469
                belowEntryExited |= belowEntryNoReentry;
            }
            if (exit == null && !Double.isNaN(profitLockArmPct) && position.averagePremium() > 0 && position.bid() > 0) {
                double gainPct = (position.bid() / position.averagePremium() - 1) * 100.0;   // A-124 profit lock
                profitLockArmed |= gainPct >= profitLockArmPct;
                if (profitLockArmed && gainPct <= profitLockFloorPct) {
                    exit = "PROFIT_LOCK";
                }
            }
            String trail = trailExit(position);                          // A-091: after the index exits
            if (exit == null) {
                exit = trail;
            }
            if (exit != null && !exitSent) {
                orders.add(OrderIntent.exit(position.side(), Stage.CONFIRMED, exit));
                exitSent = true;
                lastExitReason = exit;                               // A-603: the family may act on how it left
            }
        } else {
            exitSent = false;
            profitLockArmed = false;
            trailPeak = Double.NaN;
            beMinute = null;
            beLastBid = Double.NaN;
            if (entry != null) {
                orders.add(new OrderIntent(OrderIntent.Action.ENTER, entry.side(), entryLots(entry), Stage.CONFIRMED, entry.reason(),
                        premiumStopPct, strikeOffset(entry, s), premiumTargetPct, Double.NaN)
                        .withStopPoints(stopPoints(entry, spot)));
                plan = widenStop(entry, spot, s.structure().atr3m());
                enteredAt = now;
                entrySpot = spot;                                    // A-755
                breakevenArmed = false;
                bestFavR = Double.NaN;                               // A-756
            }
        }
        lastConditions = Collections.unmodifiableMap(c);
        Stage ce = stage(OptionSide.CE, position), pe = stage(OptionSide.PE, position);
        return new Decision(now, s.underlying(), new MarketState(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                expiringIndex ? "EXPIRING_INDEX" : "SETUP", null),
                new SideView(OptionSide.CE, ce, Double.NaN, Double.NaN, Double.NaN, lastConditions),
                new SideView(OptionSide.PE, pe, Double.NaN, Double.NaN, Double.NaN, lastConditions), List.copyOf(orders));
    }

    /** A-407: the entry with its stop moved out to at least {@code stop_min_atr} ATR3m from the entry spot (off: unchanged). */
    Entry widenStop(Entry entry, double spot, double atr) {
        if (Double.isNaN(stopMinAtr) || !(atr > 0) || !Double.isFinite(spot) || !Double.isFinite(entry.stop())) {
            return entry;
        }
        double floor = entry.side() == OptionSide.CE ? spot - stopMinAtr * atr : spot + stopMinAtr * atr;
        double stop = entry.side() == OptionSide.CE ? Math.min(entry.stop(), floor) : Math.max(entry.stop(), floor);
        return new Entry(entry.side(), stop, entry.target(), entry.reason());
    }

    /** A-091: the peak trail's exit reason, or null (off, not armed, or the bid still within the giveback). */
    private String trailExit(PositionView position) {
        if (!(trailActivationPct > 0) || !(position.bid() > 0) || !(position.averagePremium() > 0)) {
            return null;
        }
        if (Double.isNaN(trailPeak)) {
            if (position.bid() >= position.averagePremium() * (1 + trailActivationPct / 100.0)) {
                trailPeak = position.bid();
            }
            return null;
        }
        trailPeak = Math.max(trailPeak, position.bid());
        return position.bid() <= trailPeak * (1 - trailGivebackPct / 100.0) ? "TRAIL_" + Math.round(trailGivebackPct) : null;
    }

    /**
     * A-400: the entry's lots in units of the file's {@code position.intended_lots} (the budget is sized as lots /
     * intended_lots); 1 by default, so every family with intended_lots 1 buys its full budget as before.
     */
    protected int entryLots(Entry entry) {
        return 1;
    }

    /**
     * A-410: the index points from spot to the entry's stop, passed with the ENTER so a risk file with
     * {@code sizing.delta_risk_per_trade} can size from it; NaN (the default) = not passed, as before.
     */
    protected double stopPoints(Entry entry, double spot) {
        return Double.NaN;
    }

    /** The entry's strike in strikes from ATM (the file's {@code position.strike_offset}; A-283 overrides it). */
    protected int strikeOffset(Entry entry, FeatureSnapshot s) {
        return strikeOffset;
    }

    /** A-635: true while the open trade is held by its stop and structure only (no below-entry exit); none by default. */
    protected boolean holdOnlyStructure() {
        return false;
    }

    /** A family's own exit signal for an open position, checked after the frame's exits; null = none (default). */
    protected String customExit(FeatureSnapshot s, OptionSide side, LocalTime time) {
        return null;
    }

    /** The same with the position (A-161: its premium and bid); by default the side-only form. */
    protected String customExit(FeatureSnapshot s, PositionView position, LocalTime time) {
        return customExit(s, position.side(), time);
    }

    private String exitReason(OptionSide side, double spot, Instant now, LocalTime time, double vwap) {
        if (!time.isBefore(flatBy)) {
            return "FLAT_BY";
        }
        if (plan == null || !Double.isFinite(spot)) {
            return null;
        }
        double sign = side == OptionSide.CE ? 1 : -1;
        if (useTarget && Double.isFinite(plan.target()) && sign * (spot - plan.target()) >= 0) {
            return "TARGET";
        }
        boolean inGrace = stopGraceMin > 0 && enteredAt != null
                && Duration.between(enteredAt, now).toMinutes() <= stopGraceMin;          // A-407: closes t0+1 .. t0+grace
        if (!inGrace && Double.isFinite(plan.stop()) && sign * (spot - plan.stop()) < 0) {
            return "STOP";
        }
        if (!Double.isNaN(breakevenAfterR) && Double.isFinite(entrySpot) && Double.isFinite(plan.stop())) {   // A-755
            double r = sign * (entrySpot - plan.stop());
            if (breakevenArmed && sign * (spot - entrySpot) < 0) {
                return "BREAKEVEN";
            }
            breakevenArmed |= r > 0 && sign * (spot - entrySpot) >= breakevenAfterR * r;
        }
        if (!Double.isNaN(trailAfterR) && Double.isFinite(entrySpot) && Double.isFinite(plan.stop())) {   // A-756
            double r = sign * (entrySpot - plan.stop());
            if (r > 0) {
                double fav = sign * (spot - entrySpot) / r;
                bestFavR = Double.isNaN(bestFavR) ? fav : Math.max(bestFavR, fav);
                if (bestFavR >= trailAfterR && fav < bestFavR - trailDistanceR) {
                    return "R_TRAIL";
                }
            }
        }
        if (vwapTrail3m && threeMinuteClose(time) && Double.isFinite(vwap) && sign * (spot - vwap) < 0) {
            return "VWAP_TRAIL";
        }
        if (timeStopMin > 0 && enteredAt != null && Duration.between(enteredAt, now).toMinutes() >= timeStopMin
                && !holdPastTimeStop(side)) {
            return "TIME_" + timeStopMin;
        }
        return null;
    }

    /** The snapshot being decided (set at the start of {@link #decide}); for families' exit hooks. */
    protected FeatureSnapshot current;

    /** A-649: true to hold the open trade past the time stop this minute (none by default). */
    protected boolean holdPastTimeStop(OptionSide side) {
        return false;
    }

    /**
     * A-087 / A-088 entry filters (off unless the file sets them): the IV filter passes with the ATM IV percentile at least
     * {@code filters.iv_percentile_min} or the ATM IV rising over 3 minutes; the breadth filter passes with mover breadth
     * at least {@code filters.breadth_min_agree} in the trade's direction. Unknown values fail a filter that is on.
     */
    private boolean filtersPass(Entry entry, FeatureSnapshot s, Map<String, Boolean> c) {
        boolean pass = true;
        if (!Double.isNaN(ivPercentileMin)) {
            double pct = s.volatility().atmIvPercentile(), change = s.options().atmIvChange3m();
            boolean iv = pct >= ivPercentileMin || change > 0;           // NaN compares false
            c.put("iv_filter", iv);
            pass &= iv;
        }
        if (!Double.isNaN(breadthMinAgree)) {
            double b = s.breadth().moverBreadth();
            boolean breadth = entry.side() == OptionSide.CE ? b >= breadthMinAgree : b <= -breadthMinAgree;
            c.put("breadth_filter", breadth);
            pass &= breadth;
        }
        return pass;
    }

    /** The snapshot at 09:18, 09:21, ... carries the close of the 3-minute bar that just ended (bars from 09:15). */
    static boolean threeMinuteClose(LocalTime time) {
        int minutes = (int) Duration.between(LocalTime.of(9, 15), time).toMinutes();
        return minutes > 0 && minutes % 3 == 0;
    }

    private static Stage stage(OptionSide side, PositionView position) {
        return position.open() && position.side() == side ? Stage.CONFIRMED : Stage.WATCH;
    }

    // ---------------------------------------------------------------- helpers for the families

    /** The close {@code back} minutes ago (0 = this minute); NaN when there is none. */
    protected double close(int back) {
        if (back >= closes.size()) {
            return Double.NaN;
        }
        var it = closes.descendingIterator();
        double v = Double.NaN;
        for (int i = 0; i <= back; i++) {
            v = it.next();
        }
        return v;
    }

    /** The nearest level at least {@code minGap} beyond {@code from} in the trade's direction; NaN when none. */
    protected static double nextLevel(double from, double minGap, boolean up, double... levels) {
        double best = Double.NaN;
        for (double l : levels) {
            if (!Double.isFinite(l)) {
                continue;
            }
            double gap = up ? l - from : from - l;
            if (gap >= minGap && (Double.isNaN(best) || (up ? l < best : l > best))) {
                best = l;
            }
        }
        return best;
    }

    /** The target: the next level, else {@code fallbackAtr} ATR away. */
    protected static double target(double entry, double atr, boolean up, double minGapAtr, double fallbackAtr, double... levels) {
        double next = nextLevel(entry, minGapAtr * atr, up, levels);
        return Double.isFinite(next) ? next : entry + (up ? 1 : -1) * fallbackAtr * atr;
    }
}
