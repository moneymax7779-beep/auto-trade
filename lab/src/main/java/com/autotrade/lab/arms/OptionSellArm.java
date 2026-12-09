package com.autotrade.lab.arms;

import com.autotrade.core.event.OptionTick.OptionType;
import com.autotrade.lab.Arm;
import com.autotrade.lab.LabContext;
import com.autotrade.lab.MarketState;
import com.autotrade.lab.Structure;
import com.autotrade.lab.Structure.Leg;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Defined-risk option selling arm (design §2a): iron fly, iron condor, call or put credit spread, with the adjustment
 * playbook (§3) as switches. Entry once per expiry cycle per underlying at {@code entry}, {@code sessionsBefore} sessions
 * before the nearest expiry (or on the expiry day itself). Strikes in % of spot rounded to the strike step.
 */
public final class OptionSellArm implements Arm {

    public enum Shape { IRON_FLY, IRON_CONDOR, CALL_SPREAD, PUT_SPREAD }

    /** Frozen parameters of one arm. Null take-profit / stop / closeBy = not used. */
    public record Params(String id, Structure.Label label, List<String> underlyings, Shape shape, double shortPct,
                         double wingPct, boolean oiWall, int sessionsBefore, boolean expiryDay, LocalTime entry,
                         Double takeProfitPct, Double stopMult, LocalTime closeBy, boolean recenter, boolean rollUntested,
                         boolean hedge, boolean expiryDeRisk, boolean eventGuard, int lots, Map<String, Integer> steps,
                         int entryWindowMin) {
    }

    static final LocalTime DERISK = LocalTime.of(14, 45);

    private final Params p;
    private final Set<String> cycles = new HashSet<>();      // und|expiry entered (one entry a cycle; a re-centre is not an entry)

    public OptionSellArm(Params p) {
        this.p = p;
    }

    public Params params() {
        return p;
    }

    @Override
    public String id() {
        return p.id();
    }

    @Override
    public Structure.Label label() {
        return p.label();
    }

    @Override
    public boolean selling() {
        return true;
    }

    @Override
    public List<String> underlyings() {
        return p.underlyings();
    }

    @Override
    public void onMinute(LabContext ctx, String und) {
        MarketState.Und u = ctx.und(und);
        for (Structure s : ctx.openStructures(p.id(), und)) {
            manage(ctx, u, s);
        }
        // entry at p.entry(); if no fresh quote then (a feed gap, a thin wing), retried each minute for entryWindow minutes
        if (ctx.time().isBefore(p.entry()) || ctx.time().isAfter(p.entry().plusMinutes(p.entryWindowMin()))) {
            return;
        }
        LocalDate e = u.nearestExpiry(ctx.session());
        if (e == null || Double.isNaN(u.spot()) || u.lot() == null) {
            return;
        }
        boolean due = p.expiryDay() ? e.equals(ctx.session())
                : ctx.calendar().sessionsBefore(e, p.sessionsBefore()).equals(ctx.session());
        String key = und + "|" + e;
        if (!due && !p.expiryDay() && !cycles.contains(key)
                && ctx.session().isAfter(ctx.calendar().sessionsBefore(e, p.sessionsBefore()))) {
            // the entry day fell in the previous cycle (a holiday week) or the lab was not running then: skipped, logged
            ctx.event(p.id(), und, "SKIP", Map.of("why", "entry day " + ctx.calendar().sessionsBefore(e, p.sessionsBefore())
                    + " passed (holiday week or lab not running)", "expiry", e.toString()));
            cycles.add(key);
            return;
        }
        if (!due || cycles.contains(key) || !ctx.openStructures(p.id(), und).isEmpty()) {
            return;
        }
        if (p.eventGuard() && ctx.calendar().isEventDay(ctx.session())) {
            ctx.event(p.id(), und, "SKIP", Map.of("why", "A5 event day"));
            cycles.add(key);
            return;
        }
        Structure s = build(u, und, e, u.spot());
        if (s == null) {
            ctx.event(p.id(), und, "SKIP", Map.of("why", "no strike for a leg (OI wall or band)"));
            return;
        }
        if (ctx.open(s)) {
            cycles.add(key);
        }
    }

    int step(String und) {
        return p.steps().getOrDefault(und, 50);
    }

    static int round(double x, int step) {
        return (int) (Math.round(x / step) * step);
    }

    int offset(double spot, double pct, int step) {
        return Math.max(step, round(spot * pct / 100, step));
    }

    Structure build(MarketState.Und u, String und, LocalDate e, double spot) {
        int st = step(und);
        int atm = round(spot, st);
        int k = p.shortPct() <= 0 ? 0 : offset(spot, p.shortPct(), st);
        int w = offset(spot, p.wingPct(), st);
        Structure s = new Structure(p.id(), p.label(), und, e, u.lot(), p.lots());
        switch (p.shape()) {
            case IRON_FLY -> {
                s.legs().add(Leg.option(e, atm, OptionType.CE, -1));
                s.legs().add(Leg.option(e, atm, OptionType.PE, -1));
                s.legs().add(Leg.option(e, atm + w, OptionType.CE, +1));
                s.legs().add(Leg.option(e, atm - w, OptionType.PE, +1));
            }
            case IRON_CONDOR -> {                             // wing_pct: the long strikes' distance from ATM
                if (w <= k) {
                    return null;
                }
                s.legs().add(Leg.option(e, atm + k, OptionType.CE, -1));
                s.legs().add(Leg.option(e, atm - k, OptionType.PE, -1));
                s.legs().add(Leg.option(e, atm + w, OptionType.CE, +1));
                s.legs().add(Leg.option(e, atm - w, OptionType.PE, +1));
            }
            case CALL_SPREAD -> {
                Integer sh = p.oiWall() ? wall(u, e, OptionType.CE, spot) : Integer.valueOf(atm + k);
                if (sh == null) {
                    return null;
                }
                s.legs().add(Leg.option(e, sh, OptionType.CE, -1));
                s.legs().add(Leg.option(e, sh + w, OptionType.CE, +1));
            }
            case PUT_SPREAD -> {
                Integer sh = p.oiWall() ? wall(u, e, OptionType.PE, spot) : Integer.valueOf(atm - k);
                if (sh == null) {
                    return null;
                }
                s.legs().add(Leg.option(e, sh, OptionType.PE, -1));
                s.legs().add(Leg.option(e, sh - w, OptionType.PE, +1));
            }
        }
        s.meta().put("atm", atm);
        s.meta().put("W", w);
        s.meta().put("k", k);
        s.meta().put("spotAtEntry", Math.round(spot * 100) / 100.0);
        return s;
    }

    /** Largest-OI out-of-the-money strike of the side, from the captured chain. */
    static Integer wall(MarketState.Und u, LocalDate e, OptionType t, double spot) {
        Integer best = null;
        double bestOi = -1;
        for (Map.Entry<MarketState.OptKey, MarketState.Quote> en : u.options().entrySet()) {
            MarketState.OptKey k = en.getKey();
            if (!k.expiry().equals(e) || k.type() != t || en.getValue().oi() == null) {
                continue;
            }
            boolean otm = t == OptionType.CE ? k.strike() > spot : k.strike() < spot;
            if (otm && en.getValue().oi() > bestOi) {
                bestOi = en.getValue().oi();
                best = k.strike();
            }
        }
        return best;
    }

    void manage(LabContext ctx, MarketState.Und u, Structure s) {
        // marks: fresh bid/ask, or the conservative estimate of a leg the capture band lost (Structure.closePx, D-03)
        double pnl = s.openPnl(u, ctx.now());
        boolean expiryDay = ctx.session().equals(s.expiry);
        if (!Double.isNaN(pnl) && pnl - s.costs() <= -ctx.perTradeCap()) {
            ctx.close(s, "A1_CAP");
            return;
        }
        String exit = exitReason(s.optionPnlPts(u, ctx.now()), s.creditForExits(), p.stopMult(), p.takeProfitPct());
        if (exit != null) {
            ctx.close(s, exit);
            return;
        }
        if (expiryDay && p.closeBy() != null && !ctx.time().isBefore(p.closeBy())) {
            ctx.close(s, "TIME");
            return;
        }
        if (expiryDay && p.expiryDeRisk() && !ctx.time().isBefore(DERISK)) {
            for (Leg l : s.legs()) {
                if (l.open() && l.kind == Structure.Kind.OPTION && l.sign < 0
                        && Math.abs(l.strike - u.spot()) <= 0.005 * u.spot()) {
                    ctx.close(s, "A4_EXPIRY_DERISK");
                    return;
                }
            }
        }
        if (p.recenter() && p.shape() == Shape.IRON_FLY && !s.meta().containsKey("recentered")
                && s.meta().get("parent") == null) {
            int atm = ((Number) s.meta().get("atm")).intValue();
            int w = ((Number) s.meta().get("W")).intValue();
            if (Math.abs(u.spot() - atm) >= w / 2.0 && ctx.calendar().sessionsLeft(ctx.session(), s.expiry) >= 2) {
                if (ctx.close(s, "A2_RECENTER")) {
                    Structure n = build(u, s.und, s.expiry, u.spot());
                    if (n != null) {
                        n.meta().put("parent", s.id());
                        n.meta().put("recentered", true);
                        ctx.open(n);
                    }
                }
                return;
            }
        }
        if (p.rollUntested() && p.shape() == Shape.IRON_CONDOR && !s.meta().containsKey("rolled")) {
            rollUntested(ctx, u, s);
        }
        if (p.hedge()) {
            hedge(ctx, u, s);
        }
    }

    /**
     * Stop and target on the option legs' profit per unit ({@code pnlPts}, hedges included) against the base credit
     * ({@code credit}: entry credit + realised credit of rolled legs, hedges excluded). Without a hedge this is exactly
     * the registered rule "cost to close ≥ m × credit" / "≤ (1 − tp) × credit"; with one, a hedge's premium no longer
     * shrinks the stop's room (audit D-06, 9 Dec 2026). Null: neither.
     */
    static String exitReason(double pnlPts, double credit, Double stopMult, Double takeProfitPct) {
        if (Double.isNaN(pnlPts)) {
            return null;
        }
        if (stopMult != null && pnlPts <= -(stopMult - 1) * credit) {
            return "SL";
        }
        if (takeProfitPct != null && pnlPts >= takeProfitPct / 100 * credit) {
            return "TP";
        }
        return null;
    }

    /** A2 for condors: when the index reaches a short strike, move the untested spread to the same offset from spot, once. */
    void rollUntested(LabContext ctx, MarketState.Und u, Structure s) {
        Leg shortCe = null, shortPe = null, longCe = null, longPe = null;
        for (Leg l : s.legs()) {
            if (!l.open() || l.kind != Structure.Kind.OPTION) {
                continue;
            }
            if (l.type == OptionType.CE) {
                if (l.sign < 0) shortCe = l; else longCe = l;
            } else {
                if (l.sign < 0) shortPe = l; else longPe = l;
            }
        }
        if (shortCe == null || shortPe == null || longCe == null || longPe == null) {
            return;
        }
        double spot = u.spot();
        int st = step(s.und);
        int k = offset(spot, p.shortPct(), st);
        int w = Math.max(st, offset(spot, p.wingPct(), st) - k);          // the spread's width
        boolean upTested = spot >= shortCe.strike;
        boolean downTested = spot <= shortPe.strike;
        if (!upTested && !downTested) {
            return;
        }
        Leg oldShort = upTested ? shortPe : shortCe;
        Leg oldLong = upTested ? longPe : longCe;
        int newShort = upTested ? round(spot, st) - k : round(spot, st) + k;
        if (upTested ? newShort >= shortCe.strike : newShort <= shortPe.strike) {
            // a gap past the tested short: the new short would cross it (an inverted condor, both spreads in the money)
            ctx.event(p.id(), s.und, "SKIP", Map.of("why", "A2 roll would invert the condor (gap past the short)"));
            s.meta().put("rolled", true);
            return;
        }
        OptionType t = upTested ? OptionType.PE : OptionType.CE;
        Leg ns = Leg.option(s.expiry, newShort, t, -1);
        Leg nl = Leg.option(s.expiry, upTested ? newShort - w : newShort + w, t, +1);
        MarketState.Quote q1 = u.option(s.expiry, ns.strike, t), q2 = u.option(s.expiry, nl.strike, t);
        if (q1 == null || q2 == null) {
            return;
        }
        // close the old short first, then its long; open the new long before the new short, and the short only if the
        // long is in: the structure is never left with an uncovered short (addLeg refuses that too)
        if (!ctx.closeLeg(s, oldShort, "A2_ROLL_UNTESTED")) {
            return;
        }
        s.meta().put("rolled", true);                      // once a cycle, whatever happens next
        if (!ctx.closeLeg(s, oldLong, "A2_ROLL_UNTESTED")) {
            return;                                        // the old long stays: still defined risk, retried never
        }
        if (ctx.addLeg(s, nl, "A2_ROLL_UNTESTED")) {
            ctx.addLeg(s, ns, "A2_ROLL_UNTESTED");
        }
    }

    /**
     * A3: when the options' delta reaches ¾ lot, buy one ATM option of the structure's expiry against it (a call when
     * short delta, a put when long); sell it back when the rest is inside ¼ lot. A long option keeps the loss defined
     * (a futures hedge on a fly does not: design 4.3, review 9 Dec). Not evaluated when any leg's delta is missing.
     */
    void hedge(LabContext ctx, MarketState.Und u, Structure s) {
        Leg hedge = null;
        for (Leg l : s.legs()) {
            if (l.open() && l.hedge()) {                 // by its flag: "+26500CE" can also be the fly's own wing
                hedge = l;
            }
        }
        double total = s.delta(u);
        if (Double.isNaN(total)) {
            return;
        }
        double hedgeDelta = 0;
        if (hedge != null) {
            MarketState.Quote q = u.option(hedge.expiry, hedge.strike, hedge.type);
            if (q == null || q.delta() == null) {
                return;
            }
            hedgeDelta = q.delta() * s.qty();
        }
        double optDelta = total - hedgeDelta;
        if (hedge == null && Math.abs(optDelta) >= 0.75 * s.qty()) {
            Leg h = Leg.option(s.expiry, round(u.spot(), step(s.und)), optDelta < 0 ? OptionType.CE : OptionType.PE, +1)
                    .asHedge();
            if (ctx.addLeg(s, h, "A3_HEDGE")) {
                s.meta().put("hedgeLeg", h.toString());
            }
        } else if (hedge != null && Math.abs(optDelta) <= 0.25 * s.qty()) {
            if (ctx.closeLeg(s, hedge, "A3_UNHEDGE")) {
                s.meta().remove("hedgeLeg");
            }
        }
    }

    @Override
    public Map<String, Object> memory() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("cycles", new ArrayList<>(cycles));
        return m;
    }

    @Override
    public void restore(Map<String, Object> memory) {
        Object c = memory.get("cycles");
        if (c instanceof List<?> l) {
            l.forEach(x -> cycles.add(String.valueOf(x)));
        }
    }
}
