package com.autotrade.lab;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Defence monitor (defence design §2, §4), VIRTUAL: every minute it records each open structure's risk snapshot,
 * raises an alert when a firefighting condition starts and clears it when it ends, and keeps an entry-block state.
 * It never trades and never blocks an exit. With {@code enforce} off (the default) an entry it would block is only
 * logged (DEFENCE_WOULD_BLOCK), so the lab's results are unchanged; on, the entry is refused.
 *
 * <p>Thresholds are fixed here (not tuned on any data; A-852 found no adjustment worth automating):
 * sudden move = 2.5 σ in 15 min (σ from the ATM IV); vol shock = ATM IV up 3 vol points within 30 min; both block that
 * underlying's entries for 30 min. Margin proxy above 80 % of the pool blocks all entries; above 95 % advises a reduce.
 * Short tested = the nearest short has moved 0.5 σ (its own IV over the time left) closer to the money than when the
 * monitor first saw the structure (a fly's shorts start at the money, a condor's out of it). Gamma risk = ½·|Γ|·(1-day σ move)² above half the
 * loss room. Pin risk = expiry day after 15:00, a short within 0.5 %, ½·|Γ|·(0.3 % S)² above 25 % of the credit.
 */
public final class DefenceMonitor {

    static final double SUDDEN_SIGMAS = 2.5;
    static final int SUDDEN_WINDOW_MIN = 15;
    static final double VOL_SHOCK_PTS = 3.0;
    static final int VOL_WINDOW_MIN = 30;
    static final Duration BLOCK_FOR = Duration.ofMinutes(30);
    static final double MARGIN_BLOCK = 0.80, MARGIN_REDUCE = 0.95;
    static final double TESTED_SHIFT_SIGMA = 0.5;
    static final LocalTime PIN_FROM = LocalTime.of(15, 0);
    static final Map<String, Integer> DEFAULT_STEPS = Map.of("NIFTY", 50, "SENSEX", 100, "BANKNIFTY", 100);

    private final LabSink sink;
    private final double poolCapital;
    private boolean enforce;
    private final Map<String, Integer> steps;
    private final Set<String> active = new HashSet<>();
    private final Map<String, Instant> blockedUntil = new HashMap<>();
    private final Map<String, String> blockWhy = new HashMap<>();
    private final Map<String, NavigableMap<LocalTime, Double>> atmIv = new HashMap<>();
    private final Map<String, Double> lastSpot = new HashMap<>();
    private final Map<String, Double> prevSessionSpot = new HashMap<>();
    private final Set<String> seenToday = new HashSet<>();
    private final Map<Long, DefenceRisk.Snapshot> latest = new LinkedHashMap<>();
    private final Map<Long, Double> firstShortDist = new HashMap<>();
    private LocalDate session;
    private double marginUse;

    public DefenceMonitor(LabSink sink, double poolCapital, Map<String, Integer> steps) {
        this.sink = sink;
        this.poolCapital = poolCapital;
        this.steps = steps == null ? DEFAULT_STEPS : steps;
    }

    public DefenceMonitor enforce(boolean on) {
        this.enforce = on;
        return this;
    }

    public boolean enforcing() {
        return enforce;
    }

    /** The last snapshot of each structure seen this minute (open, not awaiting settlement). */
    public Map<Long, DefenceRisk.Snapshot> latest() {
        return latest;
    }

    public double marginUse() {
        return marginUse;
    }

    /** Why a new entry on {@code und} would be blocked now, or null. Exits are never asked. */
    public String blockReason(String und, Instant now) {
        if (active.contains("POOL:MARGIN_HIGH")) {
            return "MARGIN_HIGH: margin proxy " + Math.round(marginUse * 100) + " % of the pool";
        }
        Instant until = blockedUntil.get(und);
        return until != null && now.isBefore(until) ? blockWhy.get(und) : null;
    }

    void onMinute(Instant now, LocalDate day, LocalTime minute, List<Structure> structures, MarketState state,
                  java.util.function.Predicate<Structure> account) {
        if (!day.equals(session)) {
            session = day;
            prevSessionSpot.putAll(lastSpot);
            seenToday.clear();
            atmIv.clear();
        }
        latest.clear();
        Set<String> unds = new HashSet<>(state.underlyings());   // watched with or without a position (entry block)
        for (Structure s : structures) {
            unds.add(s.und);
        }
        for (String u : unds) {
            underlying(now, minute, u, state.und(u));
        }
        double margin = 0;
        for (Structure s : structures) {
            MarketState.Und u = state.und(s.und);
            if (Double.isNaN(u.spot())) {
                continue;
            }
            DefenceRisk.Snapshot snap = DefenceRisk.compute(s, u, now, steps.getOrDefault(s.und, 50));
            latest.put(s.id, snap);
            sink.snapshot(snap);
            if (account.test(s)) {
                margin += snap.margin();
            }
            structure(now, day, minute, s, snap);
        }
        for (String u : unds) {
            Double sp = state.und(u).spot();
            if (!Double.isNaN(sp)) {
                lastSpot.put(u, sp);
                seenToday.add(u);
            }
        }
        marginUse = poolCapital > 0 ? margin / poolCapital : 0;
        toggle(now, "POOL", "-", "POOL:MARGIN_HIGH", "MARGIN_HIGH", marginUse > MARGIN_BLOCK,
                Map.of("marginUse", round(marginUse), "marginRs", Math.round(margin), "action", "entries blocked"));
        toggle(now, "POOL", "-", "POOL:REDUCE_ADVISED", "REDUCE_ADVISED", marginUse > MARGIN_REDUCE,
                Map.of("marginUse", round(marginUse), "action", "reduce the structure with the worst max loss / credit"));
    }

    private void underlying(Instant now, LocalTime minute, String name, MarketState.Und u) {
        if (Double.isNaN(u.spot())) {
            return;
        }
        LocalDate exp = u.nearestExpiry(session);
        double iv = Double.NaN;
        if (exp != null) {
            double tau = DefenceRisk.tau(now, exp);
            iv = DefenceRisk.atmIv(u, exp, DefenceRisk.forward(u, exp, now), tau, now);
        }
        NavigableMap<LocalTime, Double> ivs = atmIv.computeIfAbsent(name, k -> new TreeMap<>());
        if (!Double.isNaN(iv)) {
            ivs.put(minute, iv);
        }
        boolean sudden = false;
        Map<String, Object> d = new LinkedHashMap<>();
        var past = u.spotMinutes().floorEntry(minute.minusMinutes(SUDDEN_WINDOW_MIN));
        if (past != null && !Double.isNaN(iv) && minute.minusMinutes(SUDDEN_WINDOW_MIN).isAfter(MarketState.OPEN)) {
            double sigma = iv * u.spot() / Math.sqrt(365) * Math.sqrt(SUDDEN_WINDOW_MIN / 375.0);
            double moved = u.spot() - past.getValue();
            sudden = Math.abs(moved) >= SUDDEN_SIGMAS * sigma;
            d.put("move", round(moved));
            d.put("sigma15", round(sigma));
        }
        if (toggle(now, "DEFENCE", name, name + ":SUDDEN_MOVE", "SUDDEN_MOVE", sudden, d)) {
            block(name, now, "SUDDEN_MOVE " + d);
        }
        boolean shock = false;
        Map<String, Object> v = new LinkedHashMap<>();
        if (!Double.isNaN(iv)) {
            double lo = ivs.subMap(minute.minusMinutes(VOL_WINDOW_MIN), true, minute, true).values().stream()
                    .mapToDouble(Double::doubleValue).min().orElse(iv);
            shock = (iv - lo) * 100 >= VOL_SHOCK_PTS;
            v.put("atmIv", round(iv * 100));
            v.put("min30", round(lo * 100));
        }
        if (toggle(now, "DEFENCE", name, name + ":VOL_SHOCK", "VOL_SHOCK", shock, v)) {
            block(name, now, "VOL_SHOCK " + v);
        }
    }

    private void structure(Instant now, LocalDate day, LocalTime minute, Structure s, DefenceRisk.Snapshot x) {
        String k = s.id + ":";
        Map<String, Object> base = new LinkedHashMap<>();
        base.put("id", s.id);
        base.put("pnl", Math.round(x.pnl()));
        base.put("maxLoss", Double.isNaN(x.maxLoss()) ? "-" : Math.round(x.maxLoss()));
        base.put("delta", Math.round(x.delta()));
        base.put("gamma", round(x.gamma()));
        if (!Double.isNaN(x.shortDistSigma())) {
            firstShortDist.putIfAbsent(s.id, x.shortDistSigma());
        }
        Double first = firstShortDist.get(s.id);
        toggle(now, s.arm, s.und, k + "SHORT_TESTED", "SHORT_TESTED",
                first != null && !Double.isNaN(x.shortDistSigma()) && x.shortDistSigma() <= first - TESTED_SHIFT_SIGMA,
                with(base, "shortDistPct", round(x.shortDistPct()), "shortDistSigma", round(x.shortDistSigma()),
                        "atFirstSigma", round(first == null ? Double.NaN : first)));
        boolean gap = false;
        Double prev = prevSessionSpot.get(s.und);
        if (!seenToday.contains(s.und) && prev != null) {
            for (Structure.Leg l : s.legs) {
                if (l.open() && l.sign < 0 && l.kind == Structure.Kind.OPTION) {
                    boolean call = l.type == com.autotrade.core.event.OptionTick.OptionType.CE;
                    boolean itmNow = call ? x.spot() > l.strike : x.spot() < l.strike;
                    boolean otmBefore = call ? prev <= l.strike : prev >= l.strike;
                    gap |= itmNow && otmBefore;
                }
            }
        }
        if (gap) {                                    // a one-off at the open, logged, not a standing state
            sink.event(now, s.arm, s.und, "DEFENCE_ALERT", with(base, "alert", "GAP_THROUGH_SHORT", "prevClose", prev,
                    "open", x.spot()));
        }
        double room = x.lossRoom();
        double sigmaDay = (Double.isNaN(x.atmIv()) ? 0.15 : x.atmIv()) * x.spot() / Math.sqrt(365);
        double gammaHit = 0.5 * Math.abs(x.gamma()) * sigmaDay * sigmaDay;
        toggle(now, s.arm, s.und, k + "GAMMA_RISK", "GAMMA_RISK",
                x.gamma() < 0 && !Double.isNaN(room) && gammaHit > 0.5 * room,
                with(base, "gamma1SigmaRs", Math.round(gammaHit), "lossRoom", Double.isNaN(room) ? "-" : Math.round(room)));
        double pinHit = 0.5 * Math.abs(x.gamma()) * Math.pow(0.003 * x.spot(), 2);
        toggle(now, s.arm, s.und, k + "PIN_RISK", "PIN_RISK",
                day.equals(s.expiry) && !minute.isBefore(PIN_FROM) && !Double.isNaN(x.shortDistPct())
                        && Math.abs(x.shortDistPct()) <= 0.5 && x.creditRs() > 0 && pinHit > 0.25 * x.creditRs(),
                with(base, "pinRs", Math.round(pinHit), "creditRs", Math.round(x.creditRs())));
        toggle(now, s.arm, s.und, k + "STALE_QUOTE", "STALE_QUOTE", "STALE".equals(x.liquidity()), base);
        toggle(now, s.arm, s.und, k + "ILLIQUID", "ILLIQUID", "ILLIQUID".equals(x.liquidity()), base);
    }

    /** Records the start and the end of a condition; returns true while it holds. */
    private boolean toggle(Instant now, String arm, String und, String key, String alert, boolean on,
                           Map<String, Object> detail) {
        if (on && active.add(key)) {
            sink.event(now, arm, und, "DEFENCE_ALERT", with(detail, "alert", alert));
        } else if (!on && active.remove(key)) {
            sink.event(now, arm, und, "DEFENCE_CLEAR", with(detail, "alert", alert));
        }
        return on;
    }

    private void block(String und, Instant now, String why) {
        blockedUntil.put(und, now.plus(BLOCK_FOR));
        blockWhy.put(und, why);
    }

    /** A structure that closed takes its open alerts with it (no clear event needed). */
    void forget(Structure s) {
        active.removeIf(k -> k.startsWith(s.id + ":"));
        firstShortDist.remove(s.id);
    }

    private static Map<String, Object> with(Map<String, Object> m, Object... kv) {
        Map<String, Object> out = new LinkedHashMap<>(m);
        for (int i = 0; i < kv.length; i += 2) {
            out.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return out;
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
