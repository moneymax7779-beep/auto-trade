package com.autotrade.lab;

import com.autotrade.core.event.OptionTick.OptionType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** The lab's own tables (V79: lab.run, lab.structure, lab.event, lab.state, lab.settlement). */
public final class JdbcLabStore implements LabSink {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<Map<String, Object>> MAP = new TypeReference<>() { };
    private static final TypeReference<List<Map<String, Object>>> LIST = new TypeReference<>() { };

    private final JdbcTemplate jdbc;
    private final long runId;
    private final String scope;
    private final boolean live;
    private final List<Object[]> events = new ArrayList<>();
    private final List<Object[]> snapshots = new ArrayList<>();

    /**
     * {@code live}: reuses the newest LIVE run with the same config hash (so open structures and guard state carry from
     * day to day); otherwise a new REPLAY run. State (pool, guards, arm memory) is scoped to the run, LIVE:&lt;id&gt; or
     * REPLAY:&lt;id&gt;, like the structures it belongs to (audit D-12, 9 Dec 2026: one shared "LIVE" scope carried a pool
     * and guards over to a new lab file version while its open structures stayed behind in the old run).
     */
    public JdbcLabStore(DataSource dataSource, boolean live, LocalDate first, String configFile, String configHash,
                        String codeVersion) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.live = live;
        Long existing = null;
        if (live) {
            List<Long> ids = jdbc.queryForList("select id from lab.run where kind = 'LIVE' and config_hash = ? "
                    + "order by id desc limit 1", Long.class, configHash);
            existing = ids.isEmpty() ? null : ids.getFirst();
        }
        if (existing != null) {
            runId = existing;
        } else {
            GeneratedKeyHolder key = new GeneratedKeyHolder();
            jdbc.update(c -> {
                PreparedStatement ps = c.prepareStatement("insert into lab.run (kind, first_session, config_file, "
                        + "config_hash, code_version) values (?, ?, ?, ?, ?)", new String[]{"id"});
                ps.setString(1, live ? "LIVE" : "REPLAY");
                ps.setObject(2, first);
                ps.setString(3, configFile);
                ps.setString(4, configHash);
                ps.setString(5, codeVersion);
                return ps;
            }, key);
            runId = key.getKey().longValue();
        }
        scope = (live ? "LIVE:" : "REPLAY:") + runId;
    }

    public long runId() {
        return runId;
    }

    @Override
    public long opened(Structure s) {
        GeneratedKeyHolder key = new GeneratedKeyHolder();
        jdbc.update(c -> {
            PreparedStatement ps = c.prepareStatement("insert into lab.structure (run_id, arm, label, book, book_reason, "
                    + "underlying, expiry, lot, lots, opened_at, credit_pts, max_loss_rs, legs, adjustments, meta) "
                    + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb)", Statement.RETURN_GENERATED_KEYS);
            ps.setLong(1, runId);
            ps.setString(2, s.arm);
            ps.setString(3, s.label.name());
            ps.setString(4, s.book.name());
            ps.setString(5, s.bookReason);
            ps.setString(6, s.und);
            ps.setObject(7, s.expiry);
            ps.setInt(8, s.lot);
            ps.setInt(9, s.lots);
            ps.setTimestamp(10, Timestamp.from(s.openedAt));
            ps.setDouble(11, round(s.creditPts()));
            ps.setObject(12, s.meta.get("maxLossRs"));
            ps.setString(13, JSON.writeValueAsString(legs(s)));
            ps.setString(14, JSON.writeValueAsString(s.adjustments));
            ps.setString(15, JSON.writeValueAsString(s.meta));
            return ps;
        }, key);
        Object id = key.getKeys() != null ? key.getKeys().get("id") : key.getKey();
        return ((Number) id).longValue();
    }

    @Override
    public void updated(Structure s) {
        boolean closed = s.closedAt != null;
        jdbc.update("update lab.structure set book = ?, book_reason = ?, closed_at = ?, close_reason = ?, gross_rs = ?, "
                        + "costs_rs = ?, net_rs = ?, legs = ?::jsonb, adjustments = ?::jsonb, meta = ?::jsonb where id = ?",
                s.book.name(), s.bookReason, closed ? Timestamp.from(s.closedAt) : null, s.reason,
                closed ? round(s.gross()) : null, closed ? round(s.costs()) : null, closed ? round(s.net()) : null,
                JSON.writeValueAsString(legs(s)), JSON.writeValueAsString(s.adjustments), JSON.writeValueAsString(s.meta),
                s.id);
    }

    @Override
    public void event(Instant at, String arm, String und, String kind, Map<String, Object> detail) {
        events.add(new Object[]{runId, Timestamp.from(at), arm, und, kind, JSON.writeValueAsString(detail)});
        if (events.size() >= 500) {
            flush();
        }
    }

    @Override
    public void snapshot(DefenceRisk.Snapshot x) {
        snapshots.add(new Object[]{runId, x.structureId(), Timestamp.from(x.at()), num(x.spot()), num(x.forward()),
                num(x.atmIv()), num(x.delta()), num(x.gamma()), num(x.theta()), num(x.vega()), num(x.liqValue()),
                x.estimated(), num(x.realized()), num(x.unrealized()), num(x.maxLoss()), num(x.stressWorst()),
                x.stressCell(), num(x.margin()), num(x.shortDistPct()), num(x.shortDistSigma()), x.liquidity()});
        if (snapshots.size() >= 500) {
            flush();
        }
    }

    private static Double num(double v) {
        return Double.isFinite(v) ? v : null;
    }

    @Override
    public void flush() {
        if (!events.isEmpty()) {
            jdbc.batchUpdate("insert into lab.event (run_id, at, arm, underlying, kind, detail) values (?, ?, ?, ?, ?, "
                    + "?::jsonb)", events);
            events.clear();
        }
        if (!snapshots.isEmpty()) {
            jdbc.batchUpdate("insert into lab.defence_snapshot (run_id, structure_id, at, spot, forward, atm_iv, delta, "
                    + "gamma, theta, vega, liq_value, estimated, realized, unrealized, max_loss, stress_worst, "
                    + "stress_cell, margin, short_dist_pct, short_dist_sigma, liquidity) values (?, ?, ?, ?, ?, ?, ?, ?, "
                    + "?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict do nothing", snapshots);
            snapshots.clear();
        }
    }

    @Override
    public void saveState(String key, Map<String, Object> state) {
        jdbc.update("insert into lab.state (scope, key, state) values (?, ?, ?::jsonb) on conflict (scope, key) do update "
                + "set state = excluded.state, updated_at = now()", scope, key, JSON.writeValueAsString(state));
    }

    @Override
    public Map<String, Object> loadState(String key) {
        List<String> rows = jdbc.queryForList("select state::text from lab.state where scope = ? and key = ?", String.class,
                scope, key);
        return rows.isEmpty() ? Map.of() : JSON.readValue(rows.getFirst(), MAP);
    }

    public String scope() {
        return scope;
    }

    /**
     * Open structures in LIVE runs of another lab file version. The live lab does not start while there are any: they
     * would be unmanaged (no stop, no settlement) and missing from the new run's pool. Point autotrade.lab.file back to
     * the version that opened them until they are closed or settled.
     */
    public static int openUnderOtherLiveVersions(DataSource dataSource, String configHash) {
        Integer n = new JdbcTemplate(dataSource).queryForObject("select count(*) from lab.structure s join lab.run r "
                + "on r.id = s.run_id where r.kind = 'LIVE' and r.config_hash <> ? and s.closed_at is null",
                Integer.class, configHash);
        return n == null ? 0 : n;
    }

    /** The state scope of the newest LIVE run of a lab file version (LIVE:&lt;id&gt;), or null when it never ran live. */
    public static String liveScope(DataSource dataSource, String configHash) {
        List<Long> ids = new JdbcTemplate(dataSource).queryForList("select id from lab.run where kind = 'LIVE' and "
                + "config_hash = ? order by id desc limit 1", Long.class, configHash);
        return ids.isEmpty() ? null : "LIVE:" + ids.getFirst();
    }

    /**
     * Records the exchange's final settlement price of an expiry (NSE/BSE F&amp;O bhavcopy). Required for every expiry
     * from 7 Dec 2026 (CAS 2.0: the index from its constituents' 15:00–15:30 VWAP, which no capture of ours
     * reproduces); before that the lab reads the official close from our own capture. Applied at the next session
     * start to every structure of that index and expiry still waiting for it.
     */
    public static void recordSettlement(DataSource dataSource, String und, LocalDate expiry, double price, String source) {
        new JdbcTemplate(dataSource).update("insert into lab.settlement (underlying, expiry, price, source) values (?, ?, ?, ?) "
                + "on conflict (underlying, expiry) do update set price = excluded.price, source = excluded.source, "
                + "entered_at = now()", und, expiry, price, source);
    }

    /**
     * Asks to un-pause a paused arm (the account holder's decision, design 4.3). Written as a request the engine applies
     * at the next session start: editing the guard row while a live lab runs would be overwritten by its next save.
     * Returns false when no paused arm with that id exists in the scope.
     */
    public static boolean unpause(DataSource dataSource, String scope, String arm) {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        List<String> rows = jdbc.queryForList("select state::text from lab.state where scope = ? and key = ?",
                String.class, scope, "guard:" + arm);
        if (rows.isEmpty() || !Boolean.TRUE.equals(JSON.readValue(rows.getFirst(), MAP).get("paused"))) {
            return false;
        }
        String req = JSON.writeValueAsString(Map.of("requested", java.time.Instant.now().toString()));
        jdbc.update("insert into lab.state (scope, key, state, updated_at) values (?, ?, ?::jsonb, now()) "
                + "on conflict (scope, key) do update set state = excluded.state, updated_at = now()",
                scope, "unpause:" + arm, req);
        return true;
    }

    /**
     * A settlement price for one expired structure the lab could not settle (no official settlement price recorded
     * for its index and expiry). Applied at the next session start. Returns false when no open structure has that id.
     */
    public static boolean settleByHand(DataSource dataSource, long id, double price) {
        return new JdbcTemplate(dataSource).update("update lab.structure set meta = meta || jsonb_build_object("
                + "'settlementManual', ?::double precision) where id = ? and closed_at is null", price, id) == 1;
    }

    static Map<String, Map<String, Object>> readStates(JdbcTemplate jdbc, String scope) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        jdbc.query("select key, state::text from lab.state where scope = ? order by key",
                rs -> {
                    out.put(rs.getString(1), JSON.readValue(rs.getString(2), MAP));
                }, scope);
        return out;
    }

    @Override
    public List<Structure> openStructures() {
        return jdbc.query("select * from lab.structure where run_id = ? and closed_at is null order by id", (rs, i) -> {
            Structure s = new Structure(rs.getString("arm"), Structure.Label.valueOf(rs.getString("label")),
                    rs.getString("underlying"), rs.getObject("expiry", LocalDate.class), rs.getInt("lot"), rs.getInt("lots"));
            s.id = rs.getLong("id");
            s.book = Structure.Book.valueOf(rs.getString("book"));
            s.bookReason = rs.getString("book_reason");
            s.openedAt = rs.getTimestamp("opened_at").toInstant();
            for (Map<String, Object> l : JSON.readValue(rs.getString("legs"), LIST)) {
                Structure.Kind kind = Structure.Kind.valueOf((String) l.get("kind"));
                Structure.Leg leg = new Structure.Leg(kind, LocalDate.parse((String) l.get("expiry")),
                        ((Number) l.getOrDefault("strike", 0)).intValue(),
                        l.get("type") == null ? null : OptionType.valueOf((String) l.get("type")),
                        ((Number) l.get("sign")).intValue());
                leg.entryPx = num(l.get("entryPx"));
                leg.exitPx = num(l.get("exitPx"));
                leg.entryCost = zero(l.get("entryCost"));
                leg.exitCost = zero(l.get("exitCost"));
                leg.hedge = Boolean.TRUE.equals(l.get("hedge"));
                s.legs.add(leg);
            }
            s.adjustments.addAll(JSON.readValue(rs.getString("adjustments"), new TypeReference<List<String>>() { }));
            s.meta.putAll(JSON.readValue(rs.getString("meta"), MAP));
            return s;
        }, runId);
    }

    /** The last session this run has finished (the nightly forward run's watermark), or null. */
    public LocalDate lastSession() {
        return jdbc.queryForObject("select last_session from lab.run where id = ?", LocalDate.class, runId);
    }

    @Override
    public void runEnded(LocalDate lastSession) {
        flush();
        if (live) {
            jdbc.update("update lab.run set last_session = ? where id = ?", lastSession, runId);
        } else {
            jdbc.update("update lab.run set last_session = ?, ended_at = now() where id = ?", lastSession, runId);
        }
    }

    static List<Map<String, Object>> legs(Structure s) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Structure.Leg l : s.legs) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", l.kind.name());
            m.put("expiry", l.expiry.toString());
            m.put("strike", l.strike);
            m.put("type", l.type == null ? null : l.type.name());
            m.put("sign", l.sign);
            m.put("entryPx", Double.isNaN(l.entryPx) ? null : l.entryPx);
            m.put("exitPx", Double.isNaN(l.exitPx) ? null : l.exitPx);
            m.put("entryCost", round(l.entryCost));
            m.put("exitCost", round(l.exitCost));
            if (l.hedge) {
                m.put("hedge", true);
            }
            out.add(m);
        }
        return out;
    }

    private static double round(double x) {
        return Math.round(x * 100) / 100.0;
    }

    private static double num(Object o) {
        return o instanceof Number n ? n.doubleValue() : Double.NaN;
    }

    private static double zero(Object o) {
        return o instanceof Number n ? n.doubleValue() : 0;
    }
}
