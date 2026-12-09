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
     * The expiry settlement from our own capture: mean of the expiry day's 15:00–15:29 IST index minute closes in
     * md.index_tick (the lab's own rule), or null when that window was not captured.
     */
    public static java.util.function.BiFunction<String, LocalDate, Double> settlementFrom(DataSource dataSource) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return (und, day) -> jdbc.queryForObject("select avg(price) from (select distinct on (m) price from ("
                + "select date_trunc('minute', recv_ts) m, recv_ts, price from md.index_tick where session_date = ? "
                + "and underlying = ? and (recv_ts at time zone 'Asia/Kolkata')::time >= time '15:00' "
                + "and (recv_ts at time zone 'Asia/Kolkata')::time < time '15:30') t order by m, recv_ts desc) x",
                Double.class, day, und);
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
        String scope = jdbc.queryForObject("select case kind when 'LIVE' then 'LIVE' else 'REPLAY:' || id end from lab.run "
                + "where id = ?", String.class, runId);
        Map<String, Map<String, Object>> guards = new LinkedHashMap<>();
        JdbcLabStore.readStates(jdbc, scope).forEach((k, v) -> {
            if (k.startsWith("guard:")) {
                guards.put(k.substring(6), v);
            }
        });
        return LabReport.render(rows, guards, armOrder);
    }
}
