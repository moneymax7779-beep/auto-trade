package com.autotrade.lab.arms;

import com.autotrade.lab.Arm;
import com.autotrade.lab.LabContext;
import com.autotrade.lab.MarketState;
import com.autotrade.lab.Structure;
import com.autotrade.lab.Structure.Leg;

import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;

/**
 * Index-futures arms (design §2b), 1 lot of the nearest future, trading at the bid/ask. Intraday: flat by 15:15 (A7),
 * a stop that keeps a trade inside the per-trade cap (A1). Signals are the A-846 / A-851 rules as registered.
 */
public final class FuturesArm implements Arm {

    public enum Rule { BASIS_FOLLOW, MOMENTUM, ORB15, VWAP, EMA, FII_OI, TREND60 }

    public record Params(String id, Structure.Label label, List<String> underlyings, Rule rule, int lots,
                         double stopPct, boolean enabled) {
    }

    static final LocalTime EXIT = LocalTime.of(15, 15);
    static final LocalTime LAST_ENTRY = LocalTime.of(14, 50);

    private final Params p;
    private final Map<String, Double> prevBasis = new HashMap<>();
    private final Map<String, List<Double>> basisMoves = new HashMap<>();
    private final Map<String, List<Double>> fiveMin = new HashMap<>();
    private final Map<String, List<Double>> dailyCloses = new HashMap<>();
    private final Map<String, LocalDate> tradedOn = new HashMap<>();
    private final Map<String, String> contract = new HashMap<>();             // und → futures expiry the series is on

    public FuturesArm(Params p) {
        this.p = p;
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
        return false;
    }

    @Override
    public List<String> underlyings() {
        return p.enabled() ? p.underlyings() : List.of();
    }

    @Override
    public void onMinute(LabContext ctx, String und) {
        MarketState.Und u = ctx.und(und);
        LocalTime t = ctx.time();
        LocalDate series = u.futExpiry();
        if (series != null && !series.toString().equals(contract.get(und))) {
            if (contract.containsKey(und)) {              // the roll: the old contract's basis and bars mean nothing now
                prevBasis.remove(und);
                fiveMin.remove(und);
            }
            contract.put(und, series.toString());
        }
        for (Structure s : ctx.openStructures(p.id(), und)) {
            manage(ctx, u, s, t);
        }
        if (p.rule() == Rule.EMA && t.getMinute() % 5 == 0) {
            Double c = u.futMinutes().floorEntry(t.minusMinutes(1)) == null ? null
                    : u.futMinutes().floorEntry(t.minusMinutes(1)).getValue();
            if (c != null) {
                List<Double> l = fiveMin.computeIfAbsent(und, k -> new ArrayList<>());
                l.add(c);
                if (l.size() > 200) {
                    l.remove(0);
                }
            }
        }
        if (!ctx.openStructures(p.id(), und).isEmpty() || ctx.session().equals(tradedOn.get(und))
                || u.fut() == null || Double.isNaN(u.spot())) {
            return;
        }
        Integer dir = signal(ctx, u, und, t);
        if (dir != null && dir != 0 && (t.isBefore(LAST_ENTRY) || p.rule() == Rule.MOMENTUM)) {
            enter(ctx, u, und, dir, t);
        }
    }

    Integer signal(LabContext ctx, MarketState.Und u, String und, LocalTime t) {
        double fut = u.fut().ltp();
        switch (p.rule()) {
            case BASIS_FOLLOW -> {
                if (!t.equals(LocalTime.of(10, 0)) || prevBasis.get(und) == null) {
                    return null;
                }
                double move = (fut - u.spot()) - prevBasis.get(und);
                List<Double> h = basisMoves.computeIfAbsent(und, k -> new ArrayList<>());
                Integer dir = null;
                if (h.size() >= 20) {
                    List<Double> sorted = new ArrayList<>(h);
                    sorted.sort(Double::compare);
                    double p70 = sorted.get((int) Math.floor(0.7 * (sorted.size() - 1)));
                    dir = Math.abs(move) >= p70 ? (int) Math.signum(move) : 0;
                }
                h.add(Math.abs(move));
                if (h.size() > 250) {
                    h.remove(0);
                }
                return dir;
            }
            case MOMENTUM -> {
                if (!t.equals(LocalTime.of(14, 45)) || u.prevClose() == null) {
                    return null;
                }
                Map.Entry<LocalTime, Double> m = u.spotMinutes().floorEntry(LocalTime.of(9, 44));
                return m == null ? null : (int) Math.signum(m.getValue() - u.prevClose());
            }
            case ORB15 -> {
                if (t.isBefore(LocalTime.of(9, 31))) {
                    return null;
                }
                NavigableMap<LocalTime, Double> r = u.futMinutes().subMap(LocalTime.of(9, 15), true, LocalTime.of(9, 29), true);
                if (r.isEmpty()) {
                    return null;
                }
                double hi = r.values().stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
                double lo = r.values().stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
                Map.Entry<LocalTime, Double> last = u.futMinutes().floorEntry(t.minusMinutes(1));
                if (last == null) {
                    return null;
                }
                if (last.getValue() > hi) {
                    orbStop.put(und, last.getValue() - lo);
                    return 1;
                }
                if (last.getValue() < lo) {
                    orbStop.put(und, hi - last.getValue());
                    return -1;
                }
                return null;
            }
            case VWAP -> {
                if (!t.equals(LocalTime.of(10, 30)) || u.futVwap() == null) {
                    return null;
                }
                return (int) Math.signum(fut - u.futVwap());
            }
            case EMA -> {
                if (t.isBefore(LocalTime.of(9, 45)) || t.getMinute() % 5 != 0) {
                    return null;
                }
                List<Double> l = fiveMin.get(und);
                if (l == null || l.size() < 21) {
                    return null;
                }
                double f1 = ema(l, 9, l.size() - 1), s1 = ema(l, 20, l.size() - 1);
                double f0 = ema(l, 9, l.size() - 2), s0 = ema(l, 20, l.size() - 2);
                if (f0 <= s0 && f1 > s1) {
                    return 1;
                }
                if (f0 >= s0 && f1 < s1) {
                    return -1;
                }
                return null;
            }
            case FII_OI -> {
                if (!t.equals(LocalTime.of(9, 20))) {
                    return null;
                }
                Double x = ctx.fiiNetChange(ctx.session());
                return x == null ? null : (int) Math.signum(x);
            }
            case TREND60 -> {
                if (!t.equals(LocalTime.of(9, 16))) {
                    return null;
                }
                List<Double> c = dailyCloses.get(und);
                if (c == null || c.size() < 61) {
                    return null;
                }
                return c.get(c.size() - 1) > c.get(c.size() - 61) ? 1 : 0;   // long-only (A-851 best arm)
            }
        }
        return null;
    }

    private final Map<String, Double> orbStop = new HashMap<>();

    static double ema(List<Double> xs, int n, int upto) {
        double k = 2.0 / (n + 1);
        double e = xs.get(0);
        for (int i = 1; i <= upto; i++) {
            e = xs.get(i) * k + e * (1 - k);
        }
        return e;
    }

    void enter(LabContext ctx, MarketState.Und u, String und, int dir, LocalTime t) {
        if (u.lot() == null || u.futExpiry() == null) {
            return;
        }
        Structure s = new Structure(p.id(), p.label(), und, u.futExpiry(), u.lot(), p.lots());
        s.legs().add(Leg.future(u.futExpiry(), dir));
        double qty = s.qty();
        double capPts = ctx.perTradeCap() * 0.9 / qty;
        double stopPts = p.rule() == Rule.ORB15 && orbStop.get(und) != null ? orbStop.get(und)
                : p.stopPct() > 0 ? u.fut().ltp() * p.stopPct() / 100 : capPts;
        if (stopPts > capPts) {
            if (p.rule() == Rule.ORB15) {
                ctx.event(p.id(), und, "SKIP", Map.of("why", "opening range wider than the per-trade cap"));
                tradedOn.put(und, ctx.session());
                return;
            }
            stopPts = capPts;
        }
        s.meta().put("stopPts", Math.round(stopPts * 100) / 100.0);
        if (p.rule() == Rule.TREND60) {
            s.meta().put("overnight", true);
        }
        if (ctx.open(s)) {
            tradedOn.put(und, ctx.session());
        }
    }

    void manage(LabContext ctx, MarketState.Und u, Structure s, LocalTime t) {
        Leg l = s.legs().get(0);
        if (!l.open() || u.fut() == null) {
            return;
        }
        double stopPts = ((Number) s.meta().get("stopPts")).doubleValue();
        double px = l.sign > 0 ? u.fut().bid() : u.fut().ask();
        if (l.sign * (px - l.entryPx()) <= -stopPts) {
            ctx.close(s, "STOP");
            return;
        }
        if (p.rule() == Rule.TREND60) {
            return;                                      // exits on the daily signal (onDayEnd) or the stop
        }
        if (!t.isBefore(EXIT)) {
            ctx.close(s, "A7_TIME");
            return;
        }
        if (p.rule() == Rule.VWAP && u.futVwap() != null && l.sign * (u.fut().ltp() - u.futVwap()) < 0) {
            ctx.close(s, "VWAP_CROSS");
        }
    }

    @Override
    public void onDayEnd(LabContext ctx, String und) {
        MarketState.Und u = ctx.und(und);
        Map.Entry<LocalTime, Double> f = u.futMinutes().floorEntry(LocalTime.of(15, 25));
        Map.Entry<LocalTime, Double> s = u.spotMinutes().floorEntry(LocalTime.of(15, 25));
        if (f != null && s != null) {
            prevBasis.put(und, f.getValue() - s.getValue());
        }
        if (!Double.isNaN(u.spot())) {
            List<Double> c = dailyCloses.computeIfAbsent(und, k -> new ArrayList<>());
            c.add(u.spot());
            if (c.size() > 130) {
                c.remove(0);
            }
            if (p.rule() == Rule.TREND60 && c.size() >= 61 && c.get(c.size() - 1) <= c.get(c.size() - 61)) {
                for (Structure st : ctx.openStructures(p.id(), und)) {
                    ctx.close(st, "TREND_OFF");
                }
            }
        }
    }

    @Override
    public Map<String, Object> memory() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("prevBasis", new HashMap<>(prevBasis));
        m.put("basisMoves", new HashMap<>(basisMoves));
        m.put("fiveMin", new HashMap<>(fiveMin));
        m.put("dailyCloses", new HashMap<>(dailyCloses));
        Map<String, String> traded = new HashMap<>();
        tradedOn.forEach((k, v) -> traded.put(k, v.toString()));
        m.put("tradedOn", traded);
        m.put("contract", new HashMap<>(contract));
        return m;
    }

    @Override
    @SuppressWarnings("unchecked")
    public void restore(Map<String, Object> memory) {
        Object pb = memory.get("prevBasis");
        if (pb instanceof Map<?, ?> mm) {
            ((Map<String, Object>) mm).forEach((k, v) -> prevBasis.put(k, ((Number) v).doubleValue()));
        }
        restoreLists(memory.get("basisMoves"), basisMoves);
        restoreLists(memory.get("fiveMin"), fiveMin);
        restoreLists(memory.get("dailyCloses"), dailyCloses);
        if (memory.get("tradedOn") instanceof Map<?, ?> mm) {
            mm.forEach((k, v) -> tradedOn.put(String.valueOf(k), LocalDate.parse(String.valueOf(v))));
        }
        if (memory.get("contract") instanceof Map<?, ?> mm) {
            mm.forEach((k, v) -> contract.put(String.valueOf(k), String.valueOf(v)));
        }
    }

    @SuppressWarnings("unchecked")
    private static void restoreLists(Object o, Map<String, List<Double>> into) {
        if (o instanceof Map<?, ?> mm) {
            ((Map<String, Object>) mm).forEach((k, v) -> {
                List<Double> l = new ArrayList<>();
                ((List<Object>) v).forEach(x -> l.add(((Number) x).doubleValue()));
                into.put(k, l);
            });
        }
    }
}
