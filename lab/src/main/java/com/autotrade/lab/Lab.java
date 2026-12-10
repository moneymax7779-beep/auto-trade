package com.autotrade.lab;

import com.autotrade.config.ThresholdConfig;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Assembles a lab engine from its versioned file, the exchange file (holidays, events) and a sink. */
public final class Lab {

    public final LabConfig config;
    public final LabEngine engine;
    public final LabSink sink;

    public Lab(LabConfig config, ThresholdConfig exchangeFile, LabSink sink, Function<LocalDate, Double> fii,
               boolean restore) {
        this.config = config;
        this.sink = sink;
        this.engine = new LabEngine(new LabCalendar(exchangeFile), config.arms, config.guards, config.pool(), sink, fii,
                restore);
    }

    public List<String> armIds() {
        return config.arms.stream().map(Arm::id).toList();
    }

    public Map<String, Map<String, Object>> guardStates() {
        Map<String, Map<String, Object>> m = new LinkedHashMap<>();
        config.guards.forEach((k, g) -> m.put(k, g.state()));
        return m;
    }

    /**
     * FII index-futures net position (long − short contracts) change of the last published day before {@code day}
     * against the day before it, from ref.participant_oi (NSE end-of-day file, published after the close).
     */
    public static Function<LocalDate, Double> fiiFrom(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return day -> {
            List<Double> net = jdbc.queryForList("select (future_index_long - future_index_short)::float8 from "
                    + "ref.participant_oi where client_type = 'FII' and session_date < ? order by session_date desc limit 2",
                    Double.class, day);
            return net.size() < 2 ? null : net.get(0) - net.get(1);
        };
    }

    /**
     * The exchange's final settlement price of an index expiry, or null while it is not known (audit D-01, 9 Dec 2026;
     * the lab used the mean of the 15:00–15:29 index minutes, off by up to 146 NIFTY / 358 SENSEX points):
     * <ol>
     *   <li>a price recorded in lab.settlement ({@code --mode=lab-fsp}, from the exchange's bhavcopy) — always first;</li>
     *   <li>expiries before 7 Dec 2026: the official closing price, which our capture records as the index's last print
     *       (it holds from ~15:30 to 15:45; equal to the exchange close on every expiry checked). Read only from a print
     *       at 15:35 or later, so a lab that ends its day at 15:31 waits for the next session instead of guessing;</li>
     *   <li>from 7 Dec 2026 (CAS 2.0): nothing else — the settlement is the index from its constituents' 15:00–15:30
     *       VWAP, published by the exchange, and the structure waits (SETTLEMENT_PENDING) until it is recorded.</li>
     * </ol>
     */
    public static java.util.function.BiFunction<String, LocalDate, Double> settlementFrom(DataSource dataSource) {
        return settlementFrom(dataSource, dataSource);
    }

    /** As {@link #settlementFrom(DataSource)}, with lab.settlement in the lab's own database and md.* in the capture's. */
    public static java.util.function.BiFunction<String, LocalDate, Double> settlementFrom(DataSource labDb,
                                                                                          DataSource marketData) {
        JdbcTemplate jdbc = new JdbcTemplate(labDb);
        JdbcTemplate md = new JdbcTemplate(marketData);
        return (und, expiry) -> {
            try {
                List<Double> fsp = jdbc.queryForList("select price::float8 from lab.settlement where underlying = ? "
                        + "and expiry = ?", Double.class, und, expiry);
                if (!fsp.isEmpty()) {
                    return fsp.getFirst();
                }
            } catch (org.springframework.dao.DataAccessException e) {
                // no lab schema (a replay with Flyway off): the capture rule below still applies before CAS 2.0
            }
            if (!expiry.isBefore(LabEngine.CAS2)) {
                return null;
            }
            List<Double> close = md.queryForList("select price from md.index_tick where session_date = ? and "
                    + "underlying = ? and price > 0 and (recv_ts at time zone 'Asia/Kolkata')::time between time '15:35' "
                    + "and time '15:50' order by recv_ts desc limit 1", Double.class, expiry, und);
            return close.isEmpty() ? null : close.getFirst();
        };
    }

    /** Scorecard of one stored lab run. */
    public static String report(DataSource dataSource, long runId, List<String> armOrder) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        List<LabReport.Row> rows = jdbc.query("select arm, label, book, underlying, (opened_at at time zone 'Asia/Kolkata')::date d, "
                + "coalesce(gross_rs, 0), coalesce(costs_rs, 0), coalesce(net_rs, 0), coalesce(close_reason, 'OPEN'), "
                + "closed_at is null from lab.structure where run_id = ? order by opened_at",
                (rs, i) -> new LabReport.Row(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getObject(5, LocalDate.class), rs.getDouble(6), rs.getDouble(7), rs.getDouble(8),
                        rs.getString(9), rs.getBoolean(10)), runId);
        String scope = jdbc.queryForObject("select kind || ':' || id from lab.run where id = ?", String.class, runId);
        Map<String, Map<String, Object>> guards = new LinkedHashMap<>();
        JdbcLabStore.readStates(jdbc, scope).forEach((k, v) -> {
            if (k.startsWith("guard:")) {
                guards.put(k.substring(6), v);
            }
        });
        return LabReport.render(rows, guards, armOrder);
    }
}
