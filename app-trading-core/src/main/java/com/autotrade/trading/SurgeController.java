package com.autotrade.trading;

import java.security.Principal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;


import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.autotrade.core.history.CombinedSessionHistory;
import com.autotrade.core.time.MarketTime;
import com.autotrade.md.store.OwnSessionHistory;
import com.autotrade.md.store.ReferenceStore;
import com.autotrade.md.zt.ZtReadOnlyDataSource;
import com.autotrade.md.zt.ZtSessionHistory;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Futures-volume surges with the open-interest flow around each, for the Live page (display only;
 * no strategy reads it). A surge is a minute whose futures volume is at least 5 × the median of the
 * same minute over the previous 10 sessions (zt-tiger-v2's volume history, read-only, or the own capture's when newer or zt-tiger-v2 is unreachable). Prices, OI and
 * quotes come from this service's own capture (md.*), last tick of each minute; each flow compares
 * minute t − 1 with minute t + 1, so a surge is shown once minute t + 1 has closed.
 */
@RestController
@RequestMapping("/api")
class SurgeController {

    private static final Logger log = LoggerFactory.getLogger(SurgeController.class);
    private static final double SURGE_MIN = 5.0;
    private static final int HISTORY_SESSIONS = 10;
    private static final int HISTORY_MIN = 5;
    private static final LocalTime FIRST = LocalTime.of(9, 15);
    /**
     * The last minute a surge is looked for (the continuous session; the surge alerts read these). The index and volume
     * series run to the day's chart end ({@link ChartDay#end}: 15:30, 15:41 from 7 Dec 2026).
     */
    private static final LocalTime LAST = LocalTime.of(15, 29);
    private static final String IST = "Asia/Kolkata";

    private record Cached(long at, Map<String, Object> value) {
    }

    private record Quote(double bid, double ask, double oi) {
        double mid() {
            return (bid + ask) / 2;
        }
    }

    private static final String KIND = "surges";

    private final ChartDb db;
    private final JdbcTemplate jdbc;
    private final TradingProperties properties;
    private final AuthProperties auth;
    private final MemberView memberView;
    private final Map<String, Map<LocalTime, Double>> medians = new ConcurrentHashMap<>();
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();
    /** A surge's flow is fixed once minute t + 1 has closed: computed once per day, underlying and minute. */
    private final Map<String, Map<String, Object>> flows = new ConcurrentHashMap<>();
    private volatile HikariDataSource zt;

    SurgeController(ChartDb db, TradingProperties properties, AuthProperties auth) {
        this(db, properties, auth, MemberView.fixed(false));
    }

    /** @param memberView the owner's switch, per trader: a member it is on for reads the whole chart data (28/29 Nov 2026) */
    @org.springframework.beans.factory.annotation.Autowired
    SurgeController(ChartDb db, TradingProperties properties, AuthProperties auth, MemberView memberView) {
        this.memberView = memberView;
        this.db = db;
        this.auth = auth;
        this.jdbc = db.jdbc();                               // the charts pool, never the engine's (28 Oct 2026)
        this.properties = properties;
    }

    @GetMapping("/surges")
    Map<String, Object> surges(@RequestParam(required = false) String date, Principal principal) {
        boolean member = memberView.restricted(auth, principal);
        LocalDate day = date != null ? LocalDate.parse(date) : latestDay();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("date", day == null ? null : day.toString());
        List<Object> underlyings = new ArrayList<>();
        if (day != null) {
            // every recorded index (BANKNIFTY too, for its chart); the surge alerts read the traded ones only (SurgeAlerter)
            for (String underlying : properties.trading().underlyings()) {
                underlyings.add(member ? chartOnly(cached(day, underlying)) : cached(day, underlying));
            }
        }
        result.put("underlyings", underlyings);
        result.put("rule", Map.of("surgeMin", SURGE_MIN, "historySessions", HISTORY_SESSIONS,
                "futuresOiMinPct", SurgeFlow.FUTURES_OI_MIN * 100, "optionsOiMinPct", SurgeFlow.OPTIONS_OI_MIN * 100));
        return result;
    }

    /**
     * A member's chart (user, 10 Nov 2026: the chart and the trades only): the index by minute and the futures volume
     * under it; no surges, OI flow or expiries.
     */
    static Map<String, Object> chartOnly(Map<String, Object> full) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", full.get("underlying"));
        out.put("index", full.getOrDefault("index", List.of()));
        out.put("volume", full.getOrDefault("volume", List.of()));
        out.put("surges", List.of());
        return out;
    }

    LocalDate latestDay() {
        List<LocalDate> days = jdbc.query("select session_date from md.index_tick order by recv_ts desc limit 1",
                (rs, i) -> rs.getObject(1, LocalDate.class));
        return days.isEmpty() ? null : days.getFirst();
    }

    /**
     * A finished day is computed once and kept in md.chart_day_cache (a restart or deploy reads it back); today is
     * recomputed at most every 20 seconds.
     */
    Map<String, Object> cached(LocalDate day, String underlying) {
        String key = day + "|" + underlying;
        boolean today = day.equals(LocalDate.now(MarketTime.IST));
        Cached hit = cache.get(key);
        long now = System.currentTimeMillis();
        // a past day held in memory from before its chart end (computed while it was still today) is read again
        if (hit != null && ((!today && ranked(hit.value()) && ChartDay.whole(day, hit.value().get("until")))
                || now - hit.at() < 20_000)) {
            return hit.value();
        }
        boolean finished = ChartDb.finished(day);
        Map<String, Object> value = finished ? db.loadJson(KIND, day, underlying) : null;
        if (value == null || !ranked(value) || !reaches(value, day)) {
            value = compute(day, underlying, today);
            if (finished && ranked(value)) {
                db.saveJson(KIND, day, underlying, value);
            }
        }
        cache.put(key, new Cached(now, value));
        return value;
    }

    /**
     * A day computed with its volume history (15 Nov 2026): one computed without it (zt-tiger-v2 unreachable, no own
     * history yet) is not kept for good, so the day is ranked once the history can be read.
     */
    private static boolean ranked(Map<String, Object> value) {
        return !Boolean.FALSE.equals(value.get("historyAvailable"));
    }

    /**
     * Whether a kept day runs to its chart end: one kept to 15:30 before the end moved (7 and 8 Dec 2026) does not. Days
     * kept before "until" was recorded, with a 15:30 end, are as they were.
     */
    static boolean reaches(Map<String, Object> value, LocalDate day) {
        return ChartDay.whole(day, value.get("until"))
                || !ChartDay.end(day).isAfter(ChartDay.DEFAULT_END) && !value.containsKey("until");
    }

    private Map<String, Object> compute(LocalDate day, String underlying, boolean today) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", underlying);
        LocalTime end = ChartDay.end(day);
        out.put("until", ChartDay.readTo(day, Instant.now()).toString());    // as far as it could be read now
        Instant from = day.atTime(9, 14).atZone(MarketTime.IST).toInstant();
        Instant to = day.atTime(end.plusMinutes(1)).atZone(MarketTime.IST).toInstant();
        double step = underlying.equals("NIFTY") ? 50 : 100;

        Map<LocalTime, Double> index = new TreeMap<>();
        jdbc.query("select (date_trunc('minute', recv_ts) at time zone '" + IST + "')::time m, "
                + "(array_agg(price order by recv_ts desc, src_seq desc))[1] from md.index_tick "
                + "where underlying = ? and recv_ts >= ? and recv_ts < ? group by 1 order by 1",
                rs -> { index.put(rs.getObject(1, LocalTime.class), rs.getDouble(2)); },
                underlying, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));
        List<Object> series = new ArrayList<>();
        index.forEach((t, p) -> {
            if (!t.isBefore(FIRST) && !t.isAfter(end)) {
                series.add(List.of(t.toString(), p));
            }
        });
        out.put("index", series);

        // the nearest-expiry future, last price / OI / cumulative volume per minute
        List<LocalDate> expiries = jdbc.query("select min(expiry) from md.future_tick where underlying = ? "
                + "and recv_ts >= ? and recv_ts < ? and expiry >= ?", (rs, i) -> rs.getObject(1, LocalDate.class),
                underlying, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to), day);
        LocalDate futureExpiry = expiries.isEmpty() ? null : expiries.getFirst();
        Map<LocalTime, double[]> futures = new TreeMap<>();
        if (futureExpiry != null) {
            jdbc.query("select (date_trunc('minute', recv_ts) at time zone '" + IST + "')::time m, "
                    + "(array_agg(price order by recv_ts desc, src_seq desc))[1], (array_agg(oi order by recv_ts desc, src_seq desc))[1], "
                    + "(array_agg(volume order by recv_ts desc, src_seq desc))[1] from md.future_tick "
                    + "where underlying = ? and expiry = ? and recv_ts >= ? and recv_ts < ? group by 1 order by 1",
                    rs -> { futures.put(rs.getObject(1, LocalTime.class), new double[] {rs.getDouble(2), rs.getDouble(3), rs.getDouble(4)}); },
                    underlying, futureExpiry, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to));
        }
        Map<LocalTime, Double> volume = new TreeMap<>();
        double previous = 0;
        for (Map.Entry<LocalTime, double[]> e : futures.entrySet()) {
            volume.put(e.getKey(), e.getValue()[2] - previous);
            previous = e.getValue()[2];
        }
        Map<LocalTime, Double> median = median(day, underlying);
        out.put("historyAvailable", !median.isEmpty());
        // futures volume per minute with the same minute's normal (median of the previous sessions), for the volume pane
        List<Object> volumes = new ArrayList<>();
        volume.forEach((t, v) -> {
            if (!t.isBefore(FIRST) && t.isBefore(end)) {
                Double normal = median.get(t);
                List<Object> row = new ArrayList<>(3);
                row.add(t.toString());
                row.add(Math.round(Math.max(0, v)));
                row.add(normal == null || !(normal > 0) ? null : Math.round(normal));
                volumes.add(row);
            }
        });
        out.put("volume", volumes);

        List<LocalDate> optionExpiries = jdbc.query("select min(expiry) from md.option_tick where underlying = ? "
                + "and recv_ts >= ? and recv_ts < ? and expiry >= ?", (rs, i) -> rs.getObject(1, LocalDate.class),
                underlying, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to), day);
        LocalDate optionExpiry = optionExpiries.isEmpty() ? null : optionExpiries.getFirst();
        out.put("futuresExpiry", futureExpiry == null ? null : futureExpiry.toString());
        out.put("optionsExpiry", optionExpiry == null ? null : optionExpiry.toString());

        LocalTime nowIst = LocalTime.now(MarketTime.IST);
        List<Object> surges = new ArrayList<>();
        for (Map.Entry<LocalTime, Double> e : volume.entrySet()) {
            LocalTime t = e.getKey();
            Double normal = median.get(t);
            if (t.isBefore(FIRST) || t.isAfter(LAST) || normal == null || !(normal > 0) || e.getValue() / normal < SURGE_MIN) {
                continue;
            }
            LocalTime before = t.minusMinutes(1);
            LocalTime after = t.plusMinutes(1);
            if (today && nowIst.isBefore(t.plusMinutes(2))) {
                continue;                                      // minute t + 1 has not closed yet
            }
            String flowKey = day + "|" + underlying + "|" + t;
            Map<String, Object> fixed = flows.get(flowKey);
            if (fixed != null) {
                Map<String, Object> s = new LinkedHashMap<>(fixed);
                outcome(s, index, t);
                surges.add(s);
                continue;
            }
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("t", t.toString());
            s.put("vol", Math.round(e.getValue()));
            s.put("x", Math.round(e.getValue() / normal * 10) / 10.0);
            s.put("spot", index.get(t));
            List<Integer> scores = new ArrayList<>();
            double[] f0 = futures.get(before);
            double[] f1 = futures.get(after);
            if (f0 != null && f1 != null) {
                SurgeFlow.Reading r = SurgeFlow.futures(f0[0], f0[1], f1[0], f1[1]);
                s.put("futures", Map.of("oi", Math.round(f1[1] - f0[1]), "pct", round(100 * (f1[1] - f0[1]) / f0[1], 2),
                        "px", round(f1[0] - f0[0], 2), "label", r.label(), "score", r.score()));
                scores.add(r.score());
            }
            Double spotBefore = index.get(before);
            if (optionExpiry != null && spotBefore != null) {
                double atm = Math.round(spotBefore / step) * step;
                Map<String, Quote> q = quotes(underlying, optionExpiry, day, before, after, atm, step);
                for (String type : List.of("CE", "PE")) {
                    Map<String, Object> side = optionSide(q, type, atm, step);
                    if (side != null) {
                        s.put(type, side);
                        scores.add((Integer) side.get("score"));
                    }
                }
                s.put("atm", atm);
            }
            if (futureExpiry != null) {
                s.put("aggressor", aggressor(underlying, futureExpiry, day, t));
            }
            s.put("flow", scores.size() < 2 ? "mixed" : SurgeFlow.overall(scores));
            flows.put(flowKey, new LinkedHashMap<>(s));
            outcome(s, index, t);
            surges.add(s);
        }
        out.put("surges", surges);
        return out;
    }

    /** Futures quantity bought at the ask and sold at the bid in minute t (AggressorSplit). */
    private Map<String, Object> aggressor(String underlying, LocalDate expiry, LocalDate day, LocalTime t) {
        Instant start = day.atTime(t).atZone(MarketTime.IST).toInstant();
        List<AggressorSplit.Tick> previous = jdbc.query("select price, volume, bid_px[1], ask_px[1] from md.future_tick "
                + "where underlying = ? and expiry = ? and recv_ts >= ? and recv_ts < ? order by recv_ts desc, src_seq desc limit 1",
                (rs, i) -> tick(rs), underlying, expiry, java.sql.Timestamp.from(start.minusSeconds(300)), java.sql.Timestamp.from(start));
        List<AggressorSplit.Tick> minute = jdbc.query("select price, volume, bid_px[1], ask_px[1] from md.future_tick "
                + "where underlying = ? and expiry = ? and recv_ts >= ? and recv_ts < ? order by recv_ts, src_seq",
                (rs, i) -> tick(rs), underlying, expiry, java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(60)));
        AggressorSplit.Split split = AggressorSplit.of(previous.isEmpty() ? null : previous.getFirst(), minute);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("bought", split.bought());
        out.put("sold", split.sold());
        out.put("unclassified", split.unclassified());
        out.put("boughtPct", split.boughtPct());
        return out;
    }

    private static AggressorSplit.Tick tick(java.sql.ResultSet rs) throws java.sql.SQLException {
        double volume = rs.getDouble(2);
        double bid = rs.getDouble(3);
        boolean noBid = rs.wasNull();
        double ask = rs.getDouble(4);
        boolean noAsk = rs.wasNull();
        return new AggressorSplit.Tick(rs.getDouble(1), volume, noBid ? Double.NaN : bid, noAsk ? Double.NaN : ask);
    }

    private static Map<String, Object> optionSide(Map<String, Quote> q, String type, double atm, double step) {
        double oi0 = 0;
        double oi1 = 0;
        for (int i = -2; i <= 2; i++) {
            Quote a = q.get("a|" + type + "|" + (atm + i * step));
            Quote b = q.get("b|" + type + "|" + (atm + i * step));
            if (a == null || b == null) {
                return null;                                   // a strike without quotes: not evaluable
            }
            oi0 += a.oi();
            oi1 += b.oi();
        }
        Quote a = q.get("a|" + type + "|" + atm);
        Quote b = q.get("b|" + type + "|" + atm);
        SurgeFlow.Reading r = SurgeFlow.options(type.equals("CE"), oi0, oi1, a.mid(), b.mid());
        Map<String, Object> side = new LinkedHashMap<>();
        side.put("oi", Math.round(oi1 - oi0));
        side.put("pct", round(oi0 > 0 ? 100 * (oi1 - oi0) / oi0 : 0, 2));
        side.put("mid0", round(a.mid(), 2));
        side.put("mid1", round(b.mid(), 2));
        side.put("bid", b.bid());
        side.put("ask", b.ask());
        side.put("label", r.label());
        side.put("score", r.score());
        return side;
    }

    /** Last quote of minute {@code before} ("a") and minute {@code after} ("b") of the ATM ± 2 strikes. */
    private Map<String, Quote> quotes(String underlying, LocalDate expiry, LocalDate day, LocalTime before, LocalTime after,
                                      double atm, double step) {
        Instant a0 = day.atTime(before).atZone(MarketTime.IST).toInstant();
        Instant b0 = day.atTime(after).atZone(MarketTime.IST).toInstant();
        Map<String, Quote> q = new LinkedHashMap<>();
        // one index probe per contract and minute (md.option_tick_contract_time, V14)
        String sql = "select bid_px[1], ask_px[1], oi from md.option_tick where underlying = ? and expiry = ? and strike = ? "
                + "and option_type = ? and recv_ts >= ? and recv_ts < ? order by recv_ts desc, src_seq desc limit 1";
        for (String window : List.of("a", "b")) {
            Instant start = window.equals("a") ? a0 : b0;
            for (String type : List.of("CE", "PE")) {
                for (int i = -2; i <= 2; i++) {
                    double strike = atm + i * step;
                    jdbc.query(sql, rs -> { q.put(window + "|" + type + "|" + strike, new Quote(rs.getDouble(1), rs.getDouble(2), rs.getDouble(3))); },
                            underlying, expiry, strike, type, java.sql.Timestamp.from(start), java.sql.Timestamp.from(start.plusSeconds(60)));
                }
            }
        }
        return q;
    }

    /**
     * What the index did after the flow became known: the flow compares t−1 with t+1, so it can be acted on only
     * once minute t+1 has closed. Every horizon is measured from that close (index points): +5, +15 and +30
     * minutes later, and the best and worst minute close within the 15 minutes after it.
     */
    private static void outcome(Map<String, Object> s, Map<LocalTime, Double> index, LocalTime t) {
        LocalTime known = t.plusMinutes(1);
        s.put("from", known.toString());
        s.put("move5", move(index, known, 5));
        s.put("move15", move(index, known, 15));
        s.put("move30", move(index, known, 30));
        Double base = index.get(known);
        Double best = null, worst = null;
        for (int m = 1; m <= 15 && base != null; m++) {
            Double p = index.get(known.plusMinutes(m));
            if (p != null) {
                best = best == null ? p - base : Math.max(best, p - base);
                worst = worst == null ? p - base : Math.min(worst, p - base);
            }
        }
        s.put("best15", best == null ? null : round(best, 2));
        s.put("worst15", worst == null ? null : round(worst, 2));
    }

    private static Double move(Map<LocalTime, Double> index, LocalTime from, int minutes) {
        Double now = index.get(from);
        Double later = index.get(from.plusMinutes(minutes));
        return now == null || later == null ? null : round(later - now, 2);
    }

    /** Same-minute median futures volume of the previous sessions, fetched once per day and underlying. */
    private Map<LocalTime, Double> median(LocalDate day, String underlying) {
        String key = day + "|" + underlying;
        Map<LocalTime, Double> known = medians.get(key);
        if (known != null) {
            return known;
        }
        Map<LocalTime, Double> computed = computeMedian(day, underlying);
        if (!computed.isEmpty()) {
            medians.put(key, computed);                        // an empty result (zt down) is retried next time
        }
        return computed;
    }

    private Map<LocalTime, Double> computeMedian(LocalDate day, String underlying) {
            try {
                List<Map<LocalTime, Long>> history = volumeHistory(day, underlying);
                Map<LocalTime, List<Long>> byMinute = new TreeMap<>();
                for (Map<LocalTime, Long> session : history) {
                    session.forEach((t, v) -> {
                        if (v != null && v > 0) {
                            byMinute.computeIfAbsent(t, x -> new ArrayList<>()).add(v);
                        }
                    });
                }
                Map<LocalTime, Double> result = new TreeMap<>();
                byMinute.forEach((t, values) -> {
                    if (values.size() >= HISTORY_MIN) {
                        List<Long> sorted = values.stream().sorted().toList();
                        int n = sorted.size();
                        result.put(t, n % 2 == 1 ? sorted.get(n / 2) : (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2.0);
                    }
                });
                return result;
            } catch (Exception e) {
                log.warn("futures volume history unavailable for {} {}: {}", underlying, day, e.getMessage());
                return new TreeMap<>();
            }
    }

    /**
     * The previous sessions' futures minute volumes as the engine reads them (SessionRunner): zt-tiger-v2's and
     * auto-trade's own capture, the more recent source winning (CombinedSessionHistory). Own capture alone when
     * zt-tiger-v2 cannot be read (15 Nov 2026: the Mac's replays have no zt-tiger-v2, so the surge pane stayed empty).
     */
    private List<Map<LocalTime, Long>> volumeHistory(LocalDate day, String underlying) {
        OwnSessionHistory own = new OwnSessionHistory(db.dataSource());
        try {
            return new CombinedSessionHistory(new ZtSessionHistory(zt()), own, new ReferenceStore(db.dataSource()))
                    .futuresMinuteVolumes(underlying, day, HISTORY_SESSIONS);
        } catch (Exception e) {
            log.info("zt-tiger-v2 volume history unavailable for {} {} ({}): own capture only", underlying, day,
                    e.getMessage());
            return own.futuresMinuteVolumes(underlying, day, HISTORY_SESSIONS);
        }
    }

    private HikariDataSource zt() throws java.sql.SQLException {
        HikariDataSource source = zt;
        if (source == null) {
            synchronized (this) {
                if (zt == null) {
                    TradingProperties.Source s = properties.source();
                    zt = ZtReadOnlyDataSource.open(new ZtReadOnlyDataSource.Settings(s.url(), s.username(), s.password(),
                            s.passwordFile(), s.passwordKey(), "autotrade-surges", 2));
                }
                source = zt;
            }
        }
        return source;
    }

    private static double round(double value, int digits) {
        double f = Math.pow(10, digits);
        return Math.round(value * f) / f;
    }
}
