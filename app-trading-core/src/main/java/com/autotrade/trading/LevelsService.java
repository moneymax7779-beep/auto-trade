package com.autotrade.trading;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.autotrade.core.time.MarketTime;

/**
 * Price levels for display and alert context, each with the minute it became knowable, so nothing is drawn
 * before it existed (no hindsight levels):
 * <ul>
 * <li>prior day: PDH, PDL, previous close, prior opening-range high / low (the live features at the open), and
 *     the 2-day high / low when both previous sessions are in the own capture — known from 09:15;</li>
 * <li>today: the day open (09:15), ORH / ORL (09:30);</li>
 * <li>lines: the spot VWAP (futures VWAP minus the 15-minute mean basis), and a 20-period EMA of minute closes;</li>
 * <li>tested zones: swing highs (lows) on minute bars, confirmed 3 minutes later, clustered within a tolerance;
 *     a cluster is a zone from its second touch's confirmation, and ends at a minute close beyond it;</li>
 * <li>period: the previous ISO week's and the previous calendar month's high / low (PWH, PWL, PMH, PML; features
 *     v12 at the open, else the stored one-minute bars), known from 09:15;</li>
 * <li>months (user, 5 Nov 2026: "previous month or previous 2 months next level to assess where market can go up"):
 *     each of the {@value #MONTHS} calendar months before this one, its high and low, and the high / low over all of
 *     them ("10M high" when only 10 of them are stored), from the stored one-minute bars and the own capture, known
 *     from 09:15. After a run beyond last month's range these are the nearest levels above / below.</li>
 * </ul>
 * Days without the own tick capture or live features (bar replays, archive days) fall back to the stored one-minute
 * bars (hist.candle): index bars for the chart, the previous bar session for the prior-day levels, and the nearest
 * futures contract's VWAP minus its trailing mean basis. {@code source} says which was used.
 * Context for a human, not a strategy input: zone-based rules showed no edge (A-017, A-018, A-025).
 */
@Component
class LevelsService {

    static final double TOLERANCE = 0.0004;          // 0.04 % of price: about 9 NIFTY / 29 SENSEX points
    static final int PIVOT = 3;                      // a swing needs 3 minutes either side
    static final int TOUCH_GAP_MIN = 5;              // touches closer than this are one touch
    static final int BASIS_WINDOW = 15;              // minutes of basis averaged for the chart's VWAP
    static final LocalTime ZONES_UNTIL = LocalTime.of(15, 15);   // no new zones in the closing minutes
    static final int MONTHS = 12;                    // calendar months of high / low before the day's month
    private static final String IST = "Asia/Kolkata";

    record Bar(LocalTime t, double open, double high, double low, double close) {
    }

    record Level(String name, String group, double price, String from) {
    }

    /**
     * A tested zone with its final band and touches, and {@code steps}: [time, lo, hi, touches] from its forming touch
     * and after each later one (the minute each was confirmed), so a replay shows only what was known by its clock.
     */
    record Zone(String kind, double lo, double hi, int touches, String from, String until, List<List<Object>> steps) {
    }

    private record Cached(long at, Map<String, Object> value) {
    }

    /** A calendar month's range; {@code month} is its first day. */
    record MonthRange(LocalDate month, double high, double low) {
    }

    private final JdbcTemplate jdbc;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** Months that ended before the current one, by index and month: they never change once read. */
    private final Map<String, MonthRange> months = new ConcurrentHashMap<>();

    LevelsService(DataSource target) {
        this.jdbc = new JdbcTemplate(target);
    }

    /** The day's levels; a finished day is computed once, today at most every 30 seconds. */
    Map<String, Object> levels(LocalDate day, String underlying) {
        String key = day + "|" + underlying;
        boolean today = day.equals(LocalDate.now(MarketTime.IST));
        Cached hit = cache.get(key);
        long now = System.currentTimeMillis();
        // a past day is kept for good only once complete (a day read before its data was there is read again: after 30 s,
        // or 5 minutes for a day with no index data at all, such as a weekend's date, so it is not recomputed all evening)
        long ttl = !today && Integer.valueOf(0).equals(hit == null ? null : hit.value().get("indexMinutes")) ? 300_000 : 30_000;
        if (hit != null && ((!today && complete(hit.value(), day)) || now - hit.at() < ttl)) {
            return hit.value();
        }
        Map<String, Object> value = compute(day, underlying);
        cache.put(key, new Cached(now, value));
        return value;
    }

    /** The day's index minute bars as the charts draw them; {@code fromBars}: the stored one-minute bars, not ticks. */
    record MinuteBars(List<Bar> bars, boolean fromBars) {
    }

    /**
     * The own tick capture's minute bars, else the stored one-minute bars (bar days, archive days), read with the given
     * connection pool (the session panels pass the charts pool).
     */
    static MinuteBars minuteBars(JdbcTemplate jdbc, LocalDate day, String underlying) {
        List<Bar> ticks = bars(jdbc, day, underlying);
        return ticks.isEmpty() ? new MinuteBars(candleBars(jdbc, day, underlying), true) : new MinuteBars(ticks, false);
    }

    private Map<String, Object> compute(LocalDate day, String underlying) {
        MinuteBars minutes = minuteBars(jdbc, day, underlying);
        List<Bar> bars = minutes.bars();
        boolean fromBars = minutes.fromBars();
        List<Level> levels = new ArrayList<>();
        Map<String, Double> open = openingFeatures(day, underlying);
        List<DailyRange> prior = List.of();
        if (open.get("structure.pdh") == null || open.get("structure.pwh") == null) {
            prior = priorCandleSessions(day, underlying);
        }
        if (open.get("structure.pdh") == null && !prior.isEmpty()) {
            DailyRange p = prior.getFirst();
            open.put("structure.pdh", p.high());
            open.put("structure.pdl", p.low());
            open.put("structure.prevClose", p.close());
            open.put("structure.prevOrHigh", p.orHigh());
            open.put("structure.prevOrLow", p.orLow());
        }
        add(levels, "PDH", "prior", open.get("structure.pdh"), "09:15");
        add(levels, "PDL", "prior", open.get("structure.pdl"), "09:15");
        add(levels, "Prev close", "prior", open.get("structure.prevClose"), "09:15");
        add(levels, "Prior ORH", "prior", open.get("structure.prevOrHigh"), "09:15");
        add(levels, "Prior ORL", "prior", open.get("structure.prevOrLow"), "09:15");
        if (!twoDay(day, underlying, open.get("structure.pdh"), open.get("structure.pdl"), levels) && prior.size() >= 2
                && Math.abs(prior.getFirst().high() - open.get("structure.pdh")) <= 1
                && Math.abs(prior.getFirst().low() - open.get("structure.pdl")) <= 1) {
            add(levels, "2-day high", "prior", Math.max(prior.get(0).high(), prior.get(1).high()), "09:15");
            add(levels, "2-day low", "prior", Math.min(prior.get(0).low(), prior.get(1).low()), "09:15");
        }
        periodLevels(day, open, prior, levels);
        monthLevels(monthRanges(day, underlying), levels);
        if (!bars.isEmpty()) {
            add(levels, "Day open", "today", bars.getFirst().open(), bars.getFirst().t().toString());
        }
        double orh = Double.NaN, orl = Double.NaN;
        for (Bar b : bars) {
            if (b.t().isBefore(LocalTime.of(9, 30))) {
                orh = Double.isNaN(orh) ? b.high() : Math.max(orh, b.high());
                orl = Double.isNaN(orl) ? b.low() : Math.min(orl, b.low());
            }
        }
        if (bars.stream().anyMatch(b -> !b.t().isBefore(LocalTime.of(9, 30)))) {
            add(levels, "ORH", "today", orh, "09:30");
            add(levels, "ORL", "today", orl, "09:30");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("date", day.toString());
        out.put("underlying", underlying);
        out.put("levels", levels);
        out.put("source", fromBars ? "bars" : "ticks");
        out.put("indexMinutes", bars.size());
        out.put("indexLast", bars.isEmpty() ? null : bars.getLast().t().toString());
        out.put("until", ChartDay.readTo(day, Instant.now()).toString());       // as far as it could be read now
        Map<String, Object> lines = new LinkedHashMap<>();
        // the live session's own VWAP feature; else the own capture's futures ticks (the same exchange VWAP the live
        // engine reads, 30 Nov 2026: the Mac has no live features since 1 Oct); else the stored futures bars
        List<Object> vwap = vwap(day, underlying);
        if (vwap.isEmpty()) {
            vwap = tickVwap(day, underlying);
        }
        lines.put("vwap", vwap.isEmpty() ? candleVwap(day, underlying) : vwap);
        lines.put("ema20", ema(bars, 20));
        out.put("lines", lines);
        out.put("zones", zones(bars));
        out.put("tolerancePct", TOLERANCE * 100);
        return out;
    }

    // ------------------------------------------------------------------------------------------ inputs

    private static List<Bar> bars(JdbcTemplate jdbc, LocalDate day, String underlying) {
        Instant from = day.atTime(9, 15).atZone(MarketTime.IST).toInstant();
        Instant to = day.atTime(ChartDay.end(day)).atZone(MarketTime.IST).toInstant();     // to the chart's end
        return jdbc.query("select (date_trunc('minute', recv_ts) at time zone '" + IST + "')::time m, "
                        + "(array_agg(price order by recv_ts, src_seq))[1] o, max(price) h, min(price) l, "
                        + "(array_agg(price order by recv_ts desc, src_seq desc))[1] c from md.index_tick "
                        + "where underlying = ? and recv_ts >= ? and recv_ts < ? group by 1 order by 1",
                (rs, i) -> new Bar(rs.getObject(1, LocalTime.class), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4),
                        rs.getDouble(5)),
                underlying, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));
    }

    /** Index minute bars from the stored one-minute history (bar days, archive days): 09:15 to the chart end. */
    private static List<Bar> candleBars(JdbcTemplate jdbc, LocalDate day, String underlying) {
        return jdbc.query("select (bar_start at time zone '" + IST + "')::time, open, high, low, close from hist.candle "
                        + "where underlying = ? and kind = 'INDEX' and bar_start >= ? and bar_start < ? order by bar_start",
                (rs, i) -> new Bar(rs.getObject(1, LocalTime.class), rs.getDouble(2), rs.getDouble(3), rs.getDouble(4),
                        rs.getDouble(5)),
                underlying, ts(day, LocalTime.of(9, 15)), ts(day, ChartDay.end(day)));
    }

    /** A previous session's range from the stored one-minute bars, newest first. */
    record DailyRange(LocalDate day, double high, double low, double close, double orHigh, double orLow) {
    }

    /**
     * Sessions before {@code day} (up to two months back), newest first: the stored one-minute bars, then the own capture's
     * ticks for the days after the newest bar session (5 Nov 2026: where the bars stopped on 6 Oct, 4 Nov's "previous
     * day" was 6 Oct). The capture's last tick is the official close (the closing auction prints at 15:29).
     */
    private List<DailyRange> priorCandleSessions(LocalDate day, String underlying) {
        List<DailyRange> out = new ArrayList<>(candleSessions(day, underlying));
        LocalDate after = out.isEmpty() ? day.minusMonths(2).withDayOfMonth(1).minusDays(1) : out.getFirst().day();
        out.addAll(0, jdbc.query("select session_date, max(price), min(price), (array_agg(price order by recv_ts desc))[1], "
                        + "max(price) filter (where (recv_ts at time zone '" + IST + "')::time < '09:30'), "
                        + "min(price) filter (where (recv_ts at time zone '" + IST + "')::time < '09:30') "
                        + "from md.index_tick where underlying = ? and session_date > ? and session_date < ? "
                        + "and recv_ts >= ? and recv_ts < ? "            // the time bounds prune the hypertable's chunks
                        + "and (recv_ts at time zone '" + IST + "')::time between '09:15' and '15:30' group by 1 order by 1 desc",
                (rs, i) -> new DailyRange(rs.getObject(1, LocalDate.class), rs.getDouble(2), rs.getDouble(3),
                        rs.getDouble(4), rs.getDouble(5), rs.getDouble(6)),
                underlying, after, day, ts(after.plusDays(1), LocalTime.MIN), ts(day, LocalTime.MIN)));
        return out;
    }

    private List<DailyRange> candleSessions(LocalDate day, String underlying) {
        return jdbc.query("select (bar_start at time zone '" + IST + "')::date d, max(high), min(low), "
                        + "(array_agg(close order by bar_start desc))[1], "
                        + "max(high) filter (where (bar_start at time zone '" + IST + "')::time < '09:30'), "
                        + "min(low) filter (where (bar_start at time zone '" + IST + "')::time < '09:30') "
                        + "from hist.candle where underlying = ? and kind = 'INDEX' and bar_start >= ? and bar_start < ? "
                        + "and (bar_start at time zone '" + IST + "')::time between '09:15' and '15:29' group by 1 order by 1 desc",
                (rs, i) -> new DailyRange(rs.getObject(1, LocalDate.class), rs.getDouble(2), rs.getDouble(3),
                        rs.getDouble(4), rs.getDouble(5), rs.getDouble(6)),
                underlying, ts(day.minusMonths(2).withDayOfMonth(1), LocalTime.MIN), ts(day, LocalTime.MIN));
    }

    /**
     * PWH / PWL / PMH / PML: the live features' values at the open (v12), else the previous ISO week (Monday-Friday
     * before this week) and previous calendar month from the stored bar sessions, as {@code PeriodLevels} defines them.
     */
    static void periodLevels(LocalDate day, Map<String, Double> open, List<DailyRange> prior, List<Level> levels) {
        Double pwh = open.get("structure.pwh"), pwl = open.get("structure.pwl");
        Double pmh = open.get("structure.pmh"), pml = open.get("structure.pml");
        if (pwh == null && pmh == null) {
            LocalDate weekStart = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
            LocalDate monthStart = day.withDayOfMonth(1);
            for (DailyRange r : prior) {
                if (!r.day().isBefore(weekStart.minusWeeks(1)) && r.day().isBefore(weekStart)) {
                    pwh = pwh == null ? r.high() : Math.max(pwh, r.high());
                    pwl = pwl == null ? r.low() : Math.min(pwl, r.low());
                }
                if (!r.day().isBefore(monthStart.minusMonths(1)) && r.day().isBefore(monthStart)) {
                    pmh = pmh == null ? r.high() : Math.max(pmh, r.high());
                    pml = pml == null ? r.low() : Math.min(pml, r.low());
                }
            }
        }
        add(levels, "PWH", "period", pwh, "09:15");
        add(levels, "PWL", "period", pwl, "09:15");
        add(levels, "PMH", "period", pmh, "09:15");
        add(levels, "PML", "period", pml, "09:15");
    }

    /**
     * Each month's high / low ("Oct high", "Oct low"; a month name is unique within {@value #MONTHS} months) and the high
     * / low over all of them, named for the months it covers ("12M high"), all known from 09:15.
     */
    static void monthLevels(List<MonthRange> ranges, List<Level> levels) {
        if (ranges.isEmpty()) {
            return;
        }
        double high = Double.NEGATIVE_INFINITY, low = Double.POSITIVE_INFINITY;
        for (MonthRange r : ranges) {
            String name = r.month().getMonth().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH);
            add(levels, name + " high", "months", r.high(), "09:15");
            add(levels, name + " low", "months", r.low(), "09:15");
            high = Math.max(high, r.high());
            low = Math.min(low, r.low());
        }
        add(levels, ranges.size() + "M high", "months", high, "09:15");
        add(levels, ranges.size() + "M low", "months", low, "09:15");
    }

    /**
     * The {@value #MONTHS} calendar months before {@code day}'s month that have data, oldest first: the stored one-minute
     * index bars, and the own capture's ticks for days the bars do not hold. Each month is over, so it is read once
     * (a month without data is remembered as empty).
     */
    private List<MonthRange> monthRanges(LocalDate day, String underlying) {
        LocalDate first = day.withDayOfMonth(1).minusMonths(MONTHS), end = day.withDayOfMonth(1);
        List<LocalDate> missing = new ArrayList<>();
        for (LocalDate m = first; m.isBefore(end); m = m.plusMonths(1)) {
            if (!months.containsKey(underlying + "|" + m)) {
                missing.add(m);
            }
        }
        if (!missing.isEmpty()) {
            LocalDate from = missing.getFirst(), to = missing.getLast().plusMonths(1);
            jdbc.query("select date_trunc('month', d)::date, max(h), min(l) from ("
                            + "select (bar_start at time zone '" + IST + "')::date d, high h, low l from hist.candle "
                            + "where underlying = ? and kind = 'INDEX' and bar_start >= ? and bar_start < ? "
                            + "and (bar_start at time zone '" + IST + "')::time between '09:15' and '15:29' "
                            + "union all select session_date, max(price), min(price) from md.index_tick "
                            + "where underlying = ? and session_date >= ? and session_date < ? and recv_ts >= ? and recv_ts < ? "
                            + "and (recv_ts at time zone '" + IST + "')::time between '09:15' and '15:30' group by 1) x "
                            + "group by 1",
                    rs -> {
                        LocalDate m = rs.getObject(1, LocalDate.class);
                        months.put(underlying + "|" + m, new MonthRange(m, rs.getDouble(2), rs.getDouble(3)));
                    },
                    underlying, ts(from, LocalTime.MIN), ts(to, LocalTime.MIN), underlying, from, to,
                    ts(from, LocalTime.MIN), ts(to, LocalTime.MIN));
            // a month that has ended and holds no data stays empty: remembered, so it is not read again every 30 s
            for (LocalDate m : missing) {
                months.putIfAbsent(underlying + "|" + m, new MonthRange(m, Double.NaN, Double.NaN));
            }
        }
        List<MonthRange> out = new ArrayList<>();
        for (LocalDate m = first; m.isBefore(end); m = m.plusMonths(1)) {
            MonthRange r = months.get(underlying + "|" + m);
            if (r != null && !Double.isNaN(r.high())) {
                out.add(r);
            }
        }
        return out;
    }

    /** The first live feature snapshot of the day: previous-session levels as the strategies saw them. */
    private Map<String, Double> openingFeatures(LocalDate day, String underlying) {
        Map<String, Double> out = new LinkedHashMap<>();
        String[] keys = {"structure.pdh", "structure.pdl", "structure.prevClose", "structure.prevOrHigh",
                "structure.prevOrLow", "structure.pwh", "structure.pwl", "structure.pmh", "structure.pml"};
        StringBuilder cols = new StringBuilder();
        for (String k : keys) {
            cols.append(cols.isEmpty() ? "" : ", ").append("features->>'").append(k).append("'");
        }
        jdbc.query("select " + cols + " from feat.snapshot s "
                        + "join research.run r on r.id = s.run_id where r.kind = 'LIVE_FEATURES' and s.session_date = ? "
                        + "and s.underlying = ? order by s.run_id desc, s.snap_time limit 1",
                rs -> {
                    for (int i = 0; i < keys.length; i++) {
                        Double v = parse(rs.getString(i + 1));
                        if (v != null && Double.isFinite(v)) {
                            out.put(keys[i], v);
                        }
                    }
                }, day, underlying);
        return out;
    }

    /**
     * The 2-day high / low: the previous session's high / low (as the features saw them) with the session before
     * it, only when the own capture holds both and its previous session agrees with the features' PDH / PDL.
     * False when the capture could not give them.
     */
    private boolean twoDay(LocalDate day, String underlying, Double pdh, Double pdl, List<Level> levels) {
        if (pdh == null || pdl == null) {
            return false;
        }
        List<double[]> prior = jdbc.query("select max(price), min(price) from md.index_tick where underlying = ? "
                        + "and session_date < ? and (recv_ts at time zone '" + IST + "')::time between '09:15' and '15:30' "
                        + "group by session_date order by session_date desc limit 2",
                (rs, i) -> new double[] {rs.getDouble(1), rs.getDouble(2)}, underlying, day);
        if (prior.size() < 2 || Math.abs(prior.get(0)[0] - pdh) > 1 || Math.abs(prior.get(0)[1] - pdl) > 1) {
            return false;
        }
        add(levels, "2-day high", "prior", Math.max(pdh, prior.get(1)[0]), "09:15");
        add(levels, "2-day low", "prior", Math.min(pdl, prior.get(1)[1]), "09:15");
        return true;
    }

    /**
     * The spot VWAP for the chart. The feature's proxy is the futures VWAP minus the latest tick basis,
     * and that basis jumps (SENSEX futures trade thinly: about 18 points a minute, median), so the chart
     * subtracts the basis averaged over the last {@link #BASIS_WINDOW} minutes instead. Strategies keep
     * reading the feature unchanged.
     */
    private List<Object> vwap(LocalDate day, String underlying) {
        List<String> times = new ArrayList<>();
        List<Double> proxy = new ArrayList<>();
        List<Double> basis = new ArrayList<>();
        jdbc.query("select to_char(s.snap_time at time zone '" + IST + "', 'HH24:MI'), "
                        + "s.features->>'structure.vwapSpotProxy', s.features->>'futures.basis' "
                        + "from feat.snapshot s join research.run r on r.id = s.run_id "
                        + "where r.kind = 'LIVE_FEATURES' and s.session_date = ? and s.underlying = ? "
                        + "and s.run_id = (select max(s2.run_id) from feat.snapshot s2 join research.run r2 on r2.id = s2.run_id "
                        + "where r2.kind = 'LIVE_FEATURES' and s2.session_date = ? and s2.underlying = ?) order by s.snap_time",
                rs -> {
                    times.add(rs.getString(1));
                    proxy.add(parse(rs.getString(2)));
                    basis.add(parse(rs.getString(3)));
                }, day, underlying, day, underlying);
        return smoothVwap(times, proxy, basis, BASIS_WINDOW);
    }

    /**
     * The chart VWAP from the own capture's futures ticks: the nearest future's session VWAP as the exchange sends it
     * (each tick's average traded price, what the live engine's {@code structure.vwapSpotProxy} starts from) at each
     * minute's last tick, less the futures-index basis averaged over the trailing {@link #BASIS_WINDOW} minutes.
     */
    private List<Object> tickVwap(LocalDate day, String underlying) {
        List<String> times = new ArrayList<>();
        List<Double> proxy = new ArrayList<>();
        List<Double> basis = new ArrayList<>();
        java.sql.Timestamp from = ts(day, LocalTime.of(9, 15)), to = ts(day, ChartDay.end(day));
        String minute = "(date_trunc('minute', recv_ts) at time zone '" + IST + "')::time";
        // every part bounded by recv_ts: the tick tables are chunked by it (session_date alone scanned every chunk)
        jdbc.query("with near as (select min(expiry) e from md.future_tick where underlying = ? and session_date = ? and expiry >= ? "
                        + "and recv_ts >= ? and recv_ts < ?), "
                        + "fut as (select " + minute + " m, (array_agg(price order by recv_ts desc, src_seq desc))[1] px, "
                        + "(array_agg(session_vwap order by recv_ts desc, src_seq desc) filter (where session_vwap > 0))[1] vw "
                        + "from md.future_tick where underlying = ? and session_date = ? and expiry = (select e from near) "
                        + "and recv_ts >= ? and recv_ts < ? group by 1), "
                        + "idx as (select " + minute + " m, (array_agg(price order by recv_ts desc, src_seq desc))[1] px "
                        + "from md.index_tick where underlying = ? and session_date = ? and recv_ts >= ? and recv_ts < ? group by 1) "
                        + "select to_char(f.m, 'HH24:MI'), f.vw, f.px - i.px from fut f join idx i on i.m = f.m "
                        + "where f.vw is not null order by f.m",
                rs -> {
                    double b = rs.getDouble(3);
                    times.add(rs.getString(1));
                    proxy.add(rs.getDouble(2) - b);
                    basis.add(b);
                }, underlying, day, day, from, to, underlying, day, from, to, underlying, day, from, to);
        return smoothVwap(times, proxy, basis, BASIS_WINDOW);
    }

    /**
     * Whether a past day's levels can be kept for good: computed with the day's index minutes, and (for a day of the last
     * week) with a VWAP line reaching to within 15 minutes of the index's last minute. The Mac's daily sync loads a day's
     * index ticks about half a minute before its futures ticks, and a day read in between, or before the sync (30 Nov
     * 2026: NIFTY's levels were kept at 17:50 with no index data at all), would otherwise be kept without them; it is read
     * again instead.
     */
    static boolean complete(Map<String, Object> value, LocalDate day) {
        if (!(value.get("indexMinutes") instanceof Number n) || n.intValue() == 0) {
            return false;
        }
        // read before its chart end had passed: a day kept to 15:30 before the end moved (7 and 8 Dec 2026, no "until"),
        // or one computed while it was still today; days with a 15:30 end kept before "until" was recorded are as they were
        if (!ChartDay.whole(day, value.get("until"))
                && (value.containsKey("until") || ChartDay.end(day).isAfter(ChartDay.DEFAULT_END))) {
            return false;
        }
        if (day.isBefore(LocalDate.now(MarketTime.IST).minusDays(7))) {
            return true;                                 // as it will stay
        }
        if (!(value.get("lines") instanceof Map<?, ?> lines) || !(lines.get("vwap") instanceof List<?> vwap)) {
            return true;
        }
        if (vwap.isEmpty()) {
            return false;
        }
        // the VWAP reaching to within 15 minutes of the index's last minute (a day read while its futures were loading has
        // a line that stops early)
        Object last = ((List<?>) vwap.getLast()).getFirst();
        return !(value.get("indexLast") instanceof String indexLast)
                || LocalTime.parse((String) last).plusMinutes(15).compareTo(LocalTime.parse(indexLast)) >= 0;
    }

    /**
     * The chart VWAP from the stored one-minute bars: the nearest futures contract's cumulative VWAP (typical price x
     * volume) minus the futures-index basis averaged over the trailing {@link #BASIS_WINDOW} minutes.
     */
    private List<Object> candleVwap(LocalDate day, String underlying) {
        List<String> times = new ArrayList<>();
        List<Double> proxy = new ArrayList<>();
        List<Double> basis = new ArrayList<>();
        double[] pv = {0, 0};
        jdbc.query("with near as (select min(expiry) e from hist.candle where underlying = ? and kind = 'FUTURE' "
                        + "and expiry >= ? and bar_start >= ? and bar_start < ?) "
                        + "select to_char(f.bar_start at time zone '" + IST + "', 'HH24:MI'), f.high, f.low, f.close, "
                        + "coalesce(f.volume, 0), i.close from hist.candle f left join hist.candle i on i.underlying = f.underlying "
                        + "and i.kind = 'INDEX' and i.bar_start = f.bar_start where f.underlying = ? and f.kind = 'FUTURE' "
                        + "and f.expiry = (select e from near) and f.bar_start >= ? and f.bar_start < ? order by f.bar_start",
                rs -> {
                    double typical = (rs.getDouble(2) + rs.getDouble(3) + rs.getDouble(4)) / 3;
                    long volume = rs.getLong(5);
                    pv[0] += typical * volume;
                    pv[1] += volume;
                    double spot = rs.getDouble(6);
                    if (rs.wasNull() || pv[1] == 0) {
                        return;
                    }
                    double b = rs.getDouble(4) - spot;
                    times.add(rs.getString(1));
                    proxy.add(pv[0] / pv[1] - b);
                    basis.add(b);
                }, underlying, day, ts(day, LocalTime.of(9, 15)), ts(day, ChartDay.end(day)),
                underlying, ts(day, LocalTime.of(9, 15)), ts(day, ChartDay.end(day)));
        return smoothVwap(times, proxy, basis, BASIS_WINDOW);
    }

    /** Futures VWAP (proxy + its basis) minus the trailing mean basis; causal: only minutes up to t. */
    static List<Object> smoothVwap(List<String> times, List<Double> proxy, List<Double> basis, int window) {
        List<Object> out = new ArrayList<>();
        java.util.ArrayDeque<Double> recent = new java.util.ArrayDeque<>();
        double sum = 0;
        for (int i = 0; i < times.size(); i++) {
            Double p = proxy.get(i), b = basis.get(i);
            if (b != null) {
                recent.addLast(b);
                sum += b;
                if (recent.size() > window) {
                    sum -= recent.removeFirst();
                }
            }
            if (p == null) {
                continue;
            }
            double v = b == null || recent.isEmpty() ? p : p + b - sum / recent.size();
            out.add(List.of(times.get(i), round(v)));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------ derived

    static List<Object> ema(List<Bar> bars, int period) {
        List<Object> out = new ArrayList<>();
        double k = 2.0 / (period + 1);
        Double e = null;
        int n = 0;
        for (Bar b : bars) {
            e = e == null ? b.close() : e + (b.close() - e) * k;
            if (++n >= period) {                         // shown once it has seen a full period
                out.add(List.of(b.t().toString(), round(e)));
            }
        }
        return out;
    }

    /** A cluster of swing pivots of one kind (resistance: highs, support: lows). */
    private static final class Cluster {
        final String kind;
        final List<Double> prices = new ArrayList<>();
        final List<LocalTime> touches = new ArrayList<>();
        LocalTime formed;                // confirmation of the second touch: the zone exists from here
        final List<List<Object>> steps = new ArrayList<>();   // [confirmed, lo, hi, touches] from formation on
        LocalTime broken;                // a minute close beyond it: the zone ends here

        Cluster(String kind, double price, LocalTime at) {
            this.kind = kind;
            prices.add(price);
            touches.add(at);
        }

        double mean() {
            return prices.stream().mapToDouble(Double::doubleValue).average().orElse(Double.NaN);
        }

        double lo() {
            return prices.stream().mapToDouble(Double::doubleValue).min().orElse(Double.NaN);
        }

        double hi() {
            return prices.stream().mapToDouble(Double::doubleValue).max().orElse(Double.NaN);
        }
    }

    /** Tested zones from swing pivots on minute bars, each from the minute it became knowable. */
    static List<Zone> zones(List<Bar> bars) {
        List<Cluster> clusters = new ArrayList<>();
        for (int i = PIVOT; i < bars.size(); i++) {
            Bar now = bars.get(i);
            int p = i - PIVOT;                           // a pivot at p is confirmed at the close of bar i
            if (p >= PIVOT) {
                Bar pivot = bars.get(p);
                boolean high = true, low = true;
                for (int j = p - PIVOT; j <= p + PIVOT; j++) {
                    if (j < p) {                         // strictly beyond the bars before it: no flat-tape pivots
                        high &= pivot.high() > bars.get(j).high();
                        low &= pivot.low() < bars.get(j).low();
                    } else if (j > p) {
                        high &= pivot.high() >= bars.get(j).high();
                        low &= pivot.low() <= bars.get(j).low();
                    }
                }
                high &= pivot.t().isBefore(ZONES_UNTIL);
                low &= pivot.t().isBefore(ZONES_UNTIL);
                if (high) {
                    touch(clusters, "resistance", pivot.high(), pivot.t(), now.t());
                }
                if (low) {
                    touch(clusters, "support", pivot.low(), pivot.t(), now.t());
                }
            }
            for (Cluster c : clusters) {                 // a formed zone ends at a minute close beyond it
                if (c.formed == null || c.broken != null || !now.t().isAfter(c.formed)) {
                    continue;
                }
                double tol = TOLERANCE * now.close();
                if (c.kind.equals("resistance") ? now.close() > c.hi() + tol : now.close() < c.lo() - tol) {
                    c.broken = now.t();
                }
            }
        }
        List<Zone> out = new ArrayList<>();
        for (Cluster c : clusters) {
            if (c.formed != null) {
                out.add(new Zone(c.kind, round(c.lo()), round(c.hi()), c.touches.size(), c.formed.toString(),
                        c.broken == null ? null : c.broken.toString(), List.copyOf(c.steps)));
            }
        }
        return out;
    }

    private static void touch(List<Cluster> clusters, String kind, double price, LocalTime pivotAt, LocalTime confirmedAt) {
        double tol = TOLERANCE * price;
        for (Cluster c : clusters) {
            if (c.kind.equals(kind) && c.broken == null && Math.abs(price - c.mean()) <= tol) {
                if (!pivotAt.isBefore(c.touches.getLast().plusMinutes(TOUCH_GAP_MIN))) {
                    c.prices.add(price);
                    c.touches.add(pivotAt);
                    if (c.formed == null) {
                        c.formed = confirmedAt;
                    }
                    c.steps.add(List.of(confirmedAt.toString(), round(c.lo()), round(c.hi()), c.touches.size()));
                }
                return;
            }
        }
        clusters.add(new Cluster(kind, price, pivotAt));
    }

    // ------------------------------------------------------------------------------------------ helpers

    private static void add(List<Level> levels, String name, String group, Double price, String from) {
        if (price != null && Double.isFinite(price) && price > 0) {
            levels.add(new Level(name, group, round(price), from));
        }
    }

    private static java.sql.Timestamp ts(LocalDate day, LocalTime time) {
        return java.sql.Timestamp.from(day.atTime(time).atZone(MarketTime.IST).toInstant());
    }

    private static Double parse(String s) {
        try {
            return s == null ? null : Double.valueOf(s);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
