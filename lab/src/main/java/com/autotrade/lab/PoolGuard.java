package com.autotrade.lab;

import com.autotrade.config.ThresholdConfig;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The shared ₹25 L pool's limits (Phase 0 §1a, approved 9 Dec 2026) over the PAPER-SELL and PAPER-FUT books.
 * Shadow and virtual structures never count here.
 */
public final class PoolGuard {

    final double capital;
    final double hardDd;
    final double cutDd;
    final double dailyGlobal;
    final double dailyEngine;
    final double weekly;
    final double marginSell;
    final double marginFut;
    final int maxSellStructures;
    final int maxFutLotsPerIndex;
    final int maxConsecutiveLosses;
    final double perTradeMaxLoss;

    double realized;
    final Map<String, Double> realizedBy = new LinkedHashMap<>();     // engine → realised net
    final Map<String, Double> lastOpen = new LinkedHashMap<>();       // engine → last open mark (net of entry costs)
    final Map<String, Double> engineDayStart = new LinkedHashMap<>(); // engine → realised + open mark at day start
    double peak;
    double dayStart;
    double weekStart;
    LocalDate day;
    LocalDate week;
    boolean hardStopped;
    String hardReason;
    boolean weekPaused;
    final Set<String> noEntry = new HashSet<>();       // "ALL", "SELL", "FUT": no new entries today
    final Set<String> flatten = new HashSet<>();       // "SELL", "FUT": loss kills, flat and kept flat today
    final Map<String, Integer> lossesInRow = new LinkedHashMap<>();

    public PoolGuard(ThresholdConfig cfg) {
        capital = cfg.getDouble("pool.capital");
        hardDd = cfg.getDouble("pool.hard_drawdown_pct") / 100;
        cutDd = cfg.getDouble("pool.size_cut_drawdown_pct") / 100;
        dailyGlobal = cfg.getDouble("pool.daily_loss_global_pct") / 100;
        dailyEngine = cfg.getDouble("pool.daily_loss_engine_pct") / 100;
        weekly = cfg.getDouble("pool.weekly_loss_pct") / 100;
        marginSell = cfg.getDouble("pool.margin_selling");
        marginFut = cfg.getDouble("pool.margin_futures");
        maxSellStructures = cfg.getInt("pool.max_selling_structures");
        maxFutLotsPerIndex = cfg.getInt("pool.max_futures_lots_per_index");
        maxConsecutiveLosses = cfg.getInt("pool.max_consecutive_losses");
        perTradeMaxLoss = cfg.getDouble("pool.per_trade_max_loss");
        peak = capital;
        dayStart = capital;
        weekStart = capital;
    }

    static String engine(Structure s) {
        return s.book == Structure.Book.PAPER_FUT ? "FUT" : "SELL";
    }

    /**
     * A new session. Day and week loss are measured from the previous close's marks (realised + open structures marked
     * at their last bid/ask), so an overnight position's old loss is not counted as today's. A restart on the same day
     * keeps the day's kills.
     */
    public void newDay(LocalDate d) {
        if (d.equals(day)) {
            return;
        }
        day = d;
        dayStart = equity(openTotal());
        for (String e : ENGINES) {
            engineDayStart.put(e, realizedBy.getOrDefault(e, 0.0) + lastOpen.getOrDefault(e, 0.0));
        }
        noEntry.clear();
        flatten.clear();
        LocalDate monday = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        if (!monday.equals(week)) {
            week = monday;
            weekStart = dayStart;
            weekPaused = false;
        }
    }

    static final String[] ENGINES = {"SELL", "FUT"};

    private double openTotal() {
        return lastOpen.getOrDefault("SELL", 0.0) + lastOpen.getOrDefault("FUT", 0.0);
    }

    public double equity(double openPnl) {
        return capital + realized + openPnl;
    }

    /** Book a closed account structure. */
    public void onClosed(Structure s) {
        String e = engine(s);
        realized += s.net();
        realizedBy.merge(e, s.net(), Double::sum);
        lossesInRow.put(e, s.net() < 0 ? lossesInRow.getOrDefault(e, 0) + 1 : 0);
        if (lossesInRow.get(e) >= maxConsecutiveLosses) {
            noEntry.add(e);                              // that engine takes no new entry today; the count starts again
            lossesInRow.put(e, 0);
        }
    }

    /**
     * Minute check with the account's open marks per engine (net of entry costs; a structure without a fresh quote at
     * its last mark). Returns a newly triggered limit ("ALL", "SELL", "FUT") or null; {@link #mustBeFlat} says what has
     * to be flat now (every minute, so a close deferred by a stale quote is retried).
     */
    /**
     * The open marks after the day's last check (closes at 15:30 and the expiry settlement have moved their P&L into
     * realised): stored so the next {@link #newDay} does not count a settled structure twice.
     */
    public void marks(double openSell, double openFut) {
        lastOpen.put("SELL", openSell);
        lastOpen.put("FUT", openFut);
    }

    public String check(double openSell, double openFut) {
        lastOpen.put("SELL", openSell);
        lastOpen.put("FUT", openFut);
        double eq = equity(openSell + openFut);
        peak = Math.max(peak, eq);
        if (!hardStopped && eq <= peak * (1 - hardDd)) {
            hardStopped = true;
            hardReason = String.format("pool drawdown %.1f %% from peak ₹%,.0f (hard stop %.0f %%)",
                    (peak - eq) / peak * 100, peak, hardDd * 100);
            return "ALL";
        }
        if (!noEntry.contains("ALL") && eq - dayStart <= -dailyGlobal * capital) {
            noEntry.add("ALL");
            flatten.addAll(List.of(ENGINES));
            return "ALL";
        }
        if (!weekPaused && eq - weekStart <= -weekly * capital) {
            weekPaused = true;
            return "ALL";
        }
        for (String e : ENGINES) {
            double eqE = realizedBy.getOrDefault(e, 0.0) + lastOpen.getOrDefault(e, 0.0);
            if (!flatten.contains(e) && eqE - engineDayStart.getOrDefault(e, 0.0) <= -dailyEngine * capital) {
                noEntry.add(e);
                flatten.add(e);
                return e;
            }
        }
        return null;
    }

    /** True when the engine's account structures must be flat now. */
    public boolean mustBeFlat(String engine) {
        return hardStopped || weekPaused || flatten.contains(engine);
    }

    /** Why an account entry is refused, or null. {@code open}: the account's open structures. */
    public String refuse(Structure s, double maxLossRs, double marginRs, Collection<Structure> open, double openPnl) {
        String e = engine(s);
        if (hardStopped) {
            return "pool hard stop: " + hardReason + " (restart needs a written review and the account holder's word)";
        }
        if (weekPaused) {
            return "weekly loss limit: paused until next week";
        }
        if (noEntry.contains("ALL") || noEntry.contains(e)) {
            return "no entry today (" + (noEntry.contains("ALL") ? "global daily loss" : e + " daily loss or "
                    + maxConsecutiveLosses + " losses in a row") + ")";
        }
        double eq = equity(openPnl);
        if (eq <= peak * (1 - cutDd)) {
            return String.format("size cut: pool %.1f %% below peak; 1 lot cannot be halved, so no new entry",
                    (peak - eq) / peak * 100);
        }
        if (maxLossRs > perTradeMaxLoss) {
            return String.format("max loss ₹%,.0f > per-trade limit ₹%,.0f", maxLossRs, perTradeMaxLoss);
        }
        double used = 0;
        int sell = 0, futLots = 0;
        for (Structure o : open) {
            if (engine(o).equals(e)) {
                used += margin(o);
            }
            if ("SELL".equals(engine(o))) {
                sell++;
            } else if (o.und.equals(s.und)) {
                futLots += o.lots;
            }
        }
        if ("SELL".equals(e) && sell >= maxSellStructures) {
            return "already " + sell + " selling structures open (max " + maxSellStructures + ")";
        }
        if ("FUT".equals(e) && futLots + s.lots > maxFutLotsPerIndex) {
            return "futures lots on " + s.und + " would exceed " + maxFutLotsPerIndex;
        }
        double cap = "SELL".equals(e) ? marginSell : marginFut;
        if (used + marginRs > cap) {
            return String.format("margin ₹%,.0f + ₹%,.0f > %s cap ₹%,.0f", used, marginRs, e, cap);
        }
        return null;
    }

    static double margin(Structure s) {
        Object m = s.meta.get("marginRs");
        return m instanceof Number n ? n.doubleValue() : 0;
    }

    public Map<String, Object> state() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("realized", realized);
        m.put("realizedBy", new LinkedHashMap<>(realizedBy));
        m.put("lastOpen", new LinkedHashMap<>(lastOpen));
        m.put("engineDayStart", new LinkedHashMap<>(engineDayStart));
        m.put("peak", peak);
        m.put("day", day == null ? null : day.toString());
        m.put("dayStart", dayStart);
        m.put("noEntry", new ArrayList<>(noEntry));
        m.put("flatten", new ArrayList<>(flatten));
        m.put("hardStopped", hardStopped);
        m.put("hardReason", hardReason);
        m.put("weekPaused", weekPaused);
        m.put("week", week == null ? null : week.toString());
        m.put("weekStart", weekStart);
        m.put("lossesInRow", new LinkedHashMap<>(lossesInRow));
        return m;
    }

    public void restore(Map<String, Object> m) {
        if (m.isEmpty()) {
            return;
        }
        realized = num(m.get("realized"), 0);
        doubles(m.get("realizedBy"), realizedBy);
        doubles(m.get("lastOpen"), lastOpen);
        doubles(m.get("engineDayStart"), engineDayStart);
        peak = num(m.get("peak"), capital);
        day = m.get("day") == null ? null : LocalDate.parse((String) m.get("day"));
        dayStart = num(m.get("dayStart"), capital);
        if (m.get("noEntry") instanceof List<?> l) {
            l.forEach(x -> noEntry.add(String.valueOf(x)));
        }
        if (m.get("flatten") instanceof List<?> l) {
            l.forEach(x -> flatten.add(String.valueOf(x)));
        }
        hardStopped = Boolean.TRUE.equals(m.get("hardStopped"));
        hardReason = (String) m.get("hardReason");
        weekPaused = Boolean.TRUE.equals(m.get("weekPaused"));
        week = m.get("week") == null ? null : LocalDate.parse((String) m.get("week"));
        weekStart = num(m.get("weekStart"), capital);
        if (m.get("lossesInRow") instanceof Map<?, ?> lm) {
            lm.forEach((k, v) -> lossesInRow.put(String.valueOf(k), ((Number) v).intValue()));
        }
    }

    private static double num(Object o, double def) {
        return o instanceof Number n ? n.doubleValue() : def;
    }

    private static void doubles(Object o, Map<String, Double> into) {
        if (o instanceof Map<?, ?> mm) {
            mm.forEach((k, v) -> into.put(String.valueOf(k), ((Number) v).doubleValue()));
        }
    }
}
