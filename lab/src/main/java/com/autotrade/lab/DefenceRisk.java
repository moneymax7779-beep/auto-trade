package com.autotrade.lab;

import com.autotrade.core.event.OptionTick.OptionType;
import com.autotrade.core.time.MarketTime;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * The risk of one open structure at one minute (defence design §2), in rupees for its actual quantity
 * (lot × lots from the instrument). Everything is computed from the captured book: Black-76 on the synthetic forward
 * with each leg's IV solved from its mid; an unquoted leg takes the ATM IV and makes the snapshot {@code estimated}.
 * It changes nothing: the monitor records it.
 */
public final class DefenceRisk {

    static final double[] STRESS_SIGMAS = {-3, -2, -1, 0, 1, 2, 3};
    static final double[] STRESS_VOL_PTS = {-5, 0, 5, 10};
    static final double Z99 = 2.33;
    static final Duration STALE = Duration.ofSeconds(60);
    static final LocalTime EXPIRY_CLOSE = LocalTime.of(15, 30);

    private DefenceRisk() {
    }

    /**
     * @param delta  ₹ per index point; gamma ₹ per point² (P&L ≈ delta·dS + ½·gamma·dS²); vega ₹ per vol point;
     *               theta ₹ per calendar day
     * @param liqValue  what closing every open leg now would bring in (+) or cost (−), depth-walked, net of exit costs
     * @param maxLoss   remaining worst loss at expiry from the entry (realised + open legs held to expiry), ≥ 0; NaN for
     *                  a futures structure (its stop bounds it)
     * @param stressWorst  worst P&L change over the spot × IV × horizon grid (full revaluation), ≤ 0
     * @param shortDistPct nearest short strike's distance from spot, % (negative: in the money); NaN without shorts
     * @param liquidity  OK, ILLIQUID (spread ≥ 3× the ATM band's median, in % and in points), THIN (qty beyond level 1), STALE (a quote
     *                   older than 60 s or missing); worst first
     */
    public record Snapshot(long structureId, String arm, String und, Instant at, double spot, double forward,
                           double atmIv, double delta, double gamma, double theta, double vega, double liqValue,
                           boolean estimated, double realized, double unrealized, double maxLoss, double stressWorst,
                           String stressCell, double margin, double shortDistPct, double shortDistSigma,
                           String liquidity, double creditRs, double tau) {

        public double pnl() {
            return realized + unrealized;
        }

        /** Further loss still possible before the worst case at expiry: max loss less what is already lost. */
        public double lossRoom() {
            return Double.isNaN(maxLoss) ? Double.NaN : Math.max(0, maxLoss + Math.min(0, pnl()));
        }
    }

    /** Years from {@code now} to 15:30 IST on {@code expiry}, ACT/365, at least one minute. */
    public static double tau(Instant now, LocalDate expiry) {
        ZonedDateTime end = expiry.atTime(EXPIRY_CLOSE).atZone(MarketTime.IST);
        double min = Duration.between(now, end.toInstant()).toSeconds() / 60.0;
        return Math.max(min, 1) / (365.0 * 24 * 60);
    }

    /** Synthetic forward from put–call parity at the quoted strike nearest spot; the spot when no pair is quoted. */
    public static double forward(MarketState.Und u, LocalDate expiry, Instant now) {
        double s = u.spot();
        Integer best = null;
        double bestF = s;
        for (MarketState.OptKey k : u.options().keySet()) {
            if (!k.expiry().equals(expiry) || k.type() != OptionType.CE) {
                continue;
            }
            MarketState.Quote c = Structure.fresh(u.option(expiry, k.strike(), OptionType.CE), now);
            MarketState.Quote p = Structure.fresh(u.option(expiry, k.strike(), OptionType.PE), now);
            if (c == null || p == null) {
                continue;
            }
            if (best == null || Math.abs(k.strike() - s) < Math.abs(best - s)) {
                best = k.strike();
                bestF = k.strike() + c.mid() - p.mid();
            }
        }
        return bestF;
    }

    /** Mean of the ATM call and put IVs (strike nearest the forward with both quoted), or NaN. */
    public static double atmIv(MarketState.Und u, LocalDate expiry, double f, double tau, Instant now) {
        Integer best = null;
        for (MarketState.OptKey k : u.options().keySet()) {
            if (k.expiry().equals(expiry) && Structure.fresh(u.option(expiry, k.strike(), OptionType.CE), now) != null
                    && Structure.fresh(u.option(expiry, k.strike(), OptionType.PE), now) != null
                    && (best == null || Math.abs(k.strike() - f) < Math.abs(best - f))) {
                best = k.strike();
            }
        }
        if (best == null) {
            return Double.NaN;
        }
        double c = Black76.impliedVol(true, f, best, u.option(expiry, best, OptionType.CE).mid(), tau);
        double p = Black76.impliedVol(false, f, best, u.option(expiry, best, OptionType.PE).mid(), tau);
        return Double.isNaN(c) ? p : Double.isNaN(p) ? c : (c + p) / 2;
    }

    /** Median spread of the quoted options within ±5 strikes of spot, same expiry: {% of mid, points}. */
    static double[] bandMedianSpread(MarketState.Und u, LocalDate expiry, int step, Instant now) {
        List<Double> xs = new ArrayList<>();
        List<Double> abs = new ArrayList<>();
        for (var e : u.options().entrySet()) {
            MarketState.Quote q = Structure.fresh(e.getValue(), now);
            if (q != null && e.getKey().expiry().equals(expiry) && Math.abs(e.getKey().strike() - u.spot()) <= 5.0 * step
                    && q.mid() > 0) {
                xs.add((q.ask() - q.bid()) / q.mid());
                abs.add(q.ask() - q.bid());
            }
        }
        if (xs.isEmpty()) {
            return new double[]{Double.NaN, Double.NaN};
        }
        xs.sort(null);
        abs.sort(null);
        return new double[]{xs.get(xs.size() / 2), abs.get(abs.size() / 2)};
    }

    /** Price to close {@code qty} units against the captured depth (sell into bids, buy from asks); NaN without one. */
    static double walk(double[] px, long[] qty, double units) {
        double left = units, cash = 0, lastPx = Double.NaN;
        for (int i = 0; i < px.length && left > 0; i++) {
            if (px[i] <= 0) {
                continue;
            }
            double take = Math.min(left, i < qty.length ? qty[i] : 0);
            cash += take * px[i];
            left -= take;
            lastPx = px[i];
        }
        if (Double.isNaN(lastPx)) {
            return Double.NaN;
        }
        cash += left * lastPx;                        // beyond the visible depth: at the last visible level
        return cash / units;
    }

    public static Snapshot compute(Structure s, MarketState.Und u, Instant now, int step) {
        double spot = u.spot();
        double tau = tau(now, s.expiry);
        double f = forward(u, s.expiry, now);
        double atm = atmIv(u, s.expiry, f, tau, now);
        double qty = s.qty();
        double[] band = bandMedianSpread(u, s.expiry, step, now);
        double delta = 0, gamma = 0, theta = 0, vega = 0, liq = 0, realized = 0, unrealized = 0, credit = 0;
        boolean estimated = false, hasOptions = false, futures = false;
        int liqRank = 0;                              // 0 OK, 1 THIN, 2 ILLIQUID, 3 STALE
        double nearest = Double.NaN, nearestSigma = Double.NaN;
        List<double[]> optLegs = new ArrayList<>();   // {call?1:0, strike, sign, vol, entry}
        double futSign = 0, futEntry = 0;
        for (Structure.Leg l : s.legs) {
            if (!l.open()) {
                if (!Double.isNaN(l.entryPx) && !Double.isNaN(l.exitPx)) {
                    realized += l.sign * (l.exitPx - l.entryPx) * qty - l.entryCost - l.exitCost;
                }
                continue;
            }
            if (l.sign < 0 && l.kind == Structure.Kind.OPTION && !l.hedge) {
                credit += l.entryPx;
            } else if (l.sign > 0 && l.kind == Structure.Kind.OPTION && !l.hedge) {
                credit -= l.entryPx;
            }
            MarketState.Quote raw = l.quote(u);
            MarketState.Quote q = Structure.fresh(raw, now);
            if (raw == null || Duration.between(raw.at(), now).compareTo(STALE) > 0) {
                liqRank = Math.max(liqRank, 3);
            }
            double exitPx;
            if (l.kind == Structure.Kind.FUTURE) {
                futures = true;
                delta += l.sign * qty;
                futSign += l.sign;
                futEntry = l.entryPx;
                exitPx = q == null ? Double.NaN : (l.sign > 0 ? q.bid() : q.ask());
                if (Double.isNaN(exitPx)) {
                    exitPx = u.spot();
                    estimated = true;
                }
                liq += l.sign * exitPx * qty - LabCosts.future(s.und, exitPx, qty, l.sign > 0);
                unrealized += l.sign * (exitPx - l.entryPx) * qty - l.entryCost
                        - LabCosts.future(s.und, exitPx, qty, l.sign > 0);
                continue;
            }
            hasOptions = true;
            boolean call = l.type == OptionType.CE;
            double vol;
            if (q != null) {
                vol = Black76.impliedVol(call, f, l.strike, q.mid(), tau);
                if (Double.isNaN(vol)) {
                    vol = Black76.MIN_VOL;            // at or below intrinsic: priced as intrinsic
                }
                MarketState.Book b = u.book(l.expiry, l.strike, l.type);
                double walked = b == null ? Double.NaN
                        : l.sign > 0 ? walk(b.bidPx(), b.bidQty(), qty) : walk(b.askPx(), b.askQty(), qty);
                exitPx = Double.isNaN(walked) ? (l.sign > 0 ? q.bid() : q.ask()) : walked;
                if (b != null && (l.sign > 0 ? b.bidQty1() : b.askQty1()) < qty) {
                    liqRank = Math.max(liqRank, 1);
                }
                double spr = (q.ask() - q.bid()) / q.mid();
                // both wide in % and in points: a cheap wing's 1-point spread is normal, a 5-point one is not
                if (!Double.isNaN(band[0]) && spr >= 3 * band[0] && q.ask() - q.bid() >= Math.max(0.10, 3 * band[1])) {
                    liqRank = Math.max(liqRank, 2);
                }
            } else {
                vol = Double.isNaN(atm) ? 0.15 : atm;
                double est = s.closePx(l, u, now);
                exitPx = Double.isNaN(est) ? Black76.price(call, f, l.strike, vol, tau) : est;
                estimated = true;
            }
            Black76.Greeks g = Black76.greeks(call, f, l.strike, vol, tau);
            delta += l.sign * g.delta() * qty;
            gamma += l.sign * g.gamma() * qty;
            theta += l.sign * g.theta() * qty;
            vega += l.sign * g.vega() * qty;
            double exitCost = exitPx > 0 ? LabCosts.option(s.und, exitPx, qty, l.sign > 0) : 0;
            liq += l.sign * exitPx * qty - exitCost;
            unrealized += l.sign * (exitPx - l.entryPx) * qty - l.entryCost - exitCost;
            optLegs.add(new double[]{call ? 1 : 0, l.strike, l.sign, vol, l.entryPx});
            if (l.sign < 0) {
                double d = (call ? l.strike - spot : spot - l.strike) / spot * 100;
                if (Double.isNaN(nearest) || d < nearest) {
                    nearest = d;
                    nearestSigma = d / 100 / (vol * Math.sqrt(tau));
                }
            }
        }
        // remaining max loss at expiry: realised + open legs held to expiry, worst over a strike grid (piecewise linear)
        double maxLoss = Double.NaN;
        if (hasOptions && !futures) {
            List<Double> grid = new ArrayList<>(List.of(0.0));
            double lo = Double.MAX_VALUE, hi = 0;
            for (double[] o : optLegs) {
                grid.add(o[1]);
                lo = Math.min(lo, o[1]);
                hi = Math.max(hi, o[1]);
            }
            grid.add(hi * 2);
            double openEntryCosts = 0;
            for (Structure.Leg l : s.legs) {
                if (l.open()) {
                    openEntryCosts += l.entryCost;
                }
            }
            double worst = Double.POSITIVE_INFINITY;
            for (double sx : grid) {
                double p = realized - openEntryCosts;
                for (double[] o : optLegs) {
                    double intr = Math.max(0, o[0] == 1 ? sx - o[1] : o[1] - sx);
                    p += o[2] * (intr - o[4]) * qty;
                }
                worst = Math.min(worst, p);
            }
            maxLoss = Math.max(0, -worst);
        }
        // stress: full revaluation on spot ± k × the 1-day 99 % move, IV shifts, now and one day later
        double ivForMove = Double.isNaN(atm) ? 0.15 : atm;
        double move = Z99 * ivForMove * spot / Math.sqrt(365);
        double stressWorst = 0;
        String cell = "0s/0v/0d";
        double base = value(optLegs, f, 0, tau) * qty;
        for (int h = 0; h <= 1; h++) {
            double t2 = Math.max(Black76.MIN_TAU, tau - h / 365.0);
            for (double k : STRESS_SIGMAS) {
                for (double dv : STRESS_VOL_PTS) {
                    double dS = k * move;
                    double p = value(optLegs, f + dS, dv / 100, t2) * qty - base + futSign * dS * qty;
                    if (p < stressWorst) {
                        stressWorst = p;
                        cell = String.format("%+.0fs/%+.0fv/%dd", k, dv, h);
                    }
                }
            }
        }
        double margin;
        if (hasOptions && !futures) {
            margin = Math.max(maxLoss, -stressWorst);
        } else {
            Object m = s.meta.get("marginRs");
            margin = m instanceof Number n ? n.doubleValue() : Math.abs(futSign) * 0.12 * futEntry * qty;
        }
        String liquidity = switch (liqRank) {
            case 3 -> "STALE";
            case 2 -> "ILLIQUID";
            case 1 -> "THIN";
            default -> "OK";
        };
        return new Snapshot(s.id, s.arm, s.und, now, spot, f, atm, delta, gamma, theta, vega, liq, estimated, realized,
                unrealized, maxLoss, stressWorst, cell, margin, nearest, nearestSigma, liquidity, credit * qty, tau);
    }

    /** Model value per unit of the open option legs at forward {@code f}, each leg's IV shifted by {@code dv}. */
    private static double value(List<double[]> legs, double f, double dv, double tau) {
        double v = 0;
        for (double[] o : legs) {
            v += o[2] * Black76.price(o[0] == 1, f, o[1], Math.max(Black76.MIN_VOL, o[3] + dv), tau);
        }
        return v;
    }
}
