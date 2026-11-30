package com.autotrade.execution;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Time;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.execution.ChartLines.Kind;
import com.autotrade.execution.ChartLines.Lines;

/**
 * The live set's chart lines (V58; plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1): the owner's entry,
 * stop and target lines armed for the live set, which both live sessions trade as strategy {@value #STRATEGY}. The
 * line's own state is {@code exec.chart_line.status}; each session's outcome is its {@code exec.chart_line_leg} row.
 * Every write that changes a line raises its version; the owner's writes are compare-and-set on the version read.
 */
public final class ChartLineStore {

    /** The strategy id of every chart-line trade (= strategy-egb {@code ChartLine.ID}). */
    public static final String STRATEGY = "chart-line";

    /** A line still to be watched: waiting for its entry, or fired with a session's position perhaps open. */
    public static final Set<String> WORKING = Set.of("ARMED", "FIRED");

    /**
     * Waiting lines one index may hold at once (user, 29 Nov 2026: "I can have multiple line strategies"; chose "Bracket:
     * first fill cancels rest"): while one line of the index is in a trade (FIRED) the others wait, and the first whose
     * buy fills cancels them ({@link #cancelSiblings}); a refused or unfilled buy leaves them waiting. The index still has
     * one trade at a time (the order manager keys a strategy's position by index; V62 keeps one FIRED line per day and
     * index).
     */
    public static final int MAX_WAITING = 3;

    /** {@link #claim}'s answer when another line of the index is FIRED: nothing written, the line keeps waiting. */
    public static final String BLOCKED = "BLOCKED";

    /** A leg still holding (or buying, or selling) a position. */
    public static final Set<String> LEG_WORKING = Set.of("TRIGGERED", "OPEN", "EXITING");

    public record Line(long id, LocalDate day, String createdBy, String underlying, String side, Kind kind, double entry,
                       double stop, double target, double buffer, double noChase, int lots, LocalTime validUntil,
                       String mode, String status, String reason, Instant exitRequestedAt, int version) {

        public Lines lines() {
            return new Lines(side, entry, stop, target, buffer, noChase);
        }

        public boolean working() {
            return WORKING.contains(status);
        }
    }

    public record Leg(long lineId, long sessionId, String label, String status, String reason, String symbol,
                      Integer lots, Double entryPremium, String exitReason, Double net, String entryDecisionKey,
                      Instant updatedAt) {
    }

    public record Event(long id, long lineId, Instant at, String kind, String actor, Double index, String detail) {
    }

    /**
     * One follower account's outcome of a line's published entry (review 28 Nov 2026: the panel showed only the two
     * sessions, never which real accounts bought, were refused or still hold): its mode, the intent's state and refusal,
     * and its position.
     */
    public record Follower(long lineId, String account, String mode, String state, String refusal, String position,
                           Long quantityOpen, String exitReason, Double net) {
    }

    /** The day's follower outcomes of chart-line entries, by line (from the ENTER decisions' chart_line_id). */
    public List<Follower> followers(LocalDate day) {
        return jdbc.query("select (d.context->>'chart_line_id')::float8::bigint as line_id, a.display_name, "
                + "i.execution_mode, i.state, coalesce(i.reject_code || ': ' || i.reject_reason, i.reject_code) as refusal, "
                + "p.status as position, p.quantity_open, p.exit_reason, "
                + "case when p.status = 'CLOSED' then p.realised_gross - p.charges end as net "
                + "from exec.signal_decision d join exec.trade_batch b on b.signal_decision_id = d.id "
                + "join exec.trade_intent i on i.trade_batch_id = b.id join acct.broker_account a on a.id = i.broker_account_id "
                + "left join exec.position p on p.entry_trade_intent_id = i.id "
                + "where d.session_date = ? and d.strategy_id = ? and d.action = 'ENTER' and d.context->>'chart_line_id' is not null "
                + "order by i.id", (rs, n) -> new Follower(rs.getLong("line_id"), rs.getString("display_name"),
                rs.getString("execution_mode"), rs.getString("state"), rs.getString("refusal"), rs.getString("position"),
                (Long) rs.getObject("quantity_open"), rs.getString("exit_reason"), doubleOrNull(rs, "net")),
                Date.valueOf(day), STRATEGY);
    }

    private static final String COLUMNS = "id, session_date, created_by, underlying, option_side, entry_kind, entry_price, "
            + "stop_price, target_price, buffer_points, no_chase_points, lots, valid_until, line_mode, status, status_reason, "
            + "exit_requested_at, version";

    private final JdbcTemplate jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    /**
     * Review 28 Nov 2026: the sessions call this under their trading lock; a slow database must cost a refused write,
     * never a frozen trading loop, so every statement times out after {@link #QUERY_TIMEOUT_SEC} s.
     */
    static final int QUERY_TIMEOUT_SEC = 2;

    public ChartLineStore(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(QUERY_TIMEOUT_SEC);
        this.tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        this.tx.setTimeout(QUERY_TIMEOUT_SEC * 2);
    }

    // ---- the owner's writes (the API) ----

    /** Arms a PAPER line; IllegalStateException when the index has a line in a trade or {@link #MAX_WAITING} waiting. */
    public Line arm(LocalDate day, String by, String underlying, Kind kind, Lines lines, int lots, LocalTime validUntil,
                    double index) {
        return arm(day, by, underlying, kind, lines, lots, validUntil, index, "PAPER", null);
    }

    /**
     * Arms a line of {@code mode} PAPER or LIVE (D2); a LIVE line records who confirmed it (the typed LIVE) and the rupee
     * risk they were shown ({@code confirmedRisk}, null when unknown). IllegalStateException when a line of the index is
     * in a trade (FIRED) or it already has {@link #MAX_WAITING} waiting lines (checked under a lock per day and index).
     */
    public Line arm(LocalDate day, String by, String underlying, Kind kind, Lines lines, int lots, LocalTime validUntil,
                    double index, String mode, Double confirmedRisk) {
        if (!"PAPER".equals(mode) && !"LIVE".equals(mode)) {
            throw new IllegalArgumentException("mode: PAPER or LIVE");
        }
        boolean live = "LIVE".equals(mode);
        Long id = tx.execute(st -> {
            lockIndex(day, underlying);
            List<java.util.Map<String, Object>> working = jdbc.queryForList("select id, status from exec.chart_line "
                    + "where session_date = ? and underlying = ? and status in ('ARMED', 'FIRED') order by id",
                    Date.valueOf(day), underlying);
            for (java.util.Map<String, Object> w : working) {
                if ("FIRED".equals(w.get("status"))) {
                    throw new IllegalStateException("chart line #" + w.get("id") + " on " + underlying + " is in a trade: "
                            + "wait for it to finish, or Exit now, before arming another line");
                }
            }
            if (working.size() >= MAX_WAITING) {
                throw new IllegalStateException("at most " + MAX_WAITING + " waiting chart lines on " + underlying
                        + ": cancel one first");
            }
            return jdbc.queryForObject("insert into exec.chart_line (session_date, created_by, underlying, option_side, "
                    + "entry_kind, entry_price, stop_price, target_price, buffer_points, no_chase_points, lots, valid_until, "
                    + "line_mode, live_confirmed_by, live_confirmed_at, confirmed_risk, status) values (?, ?, ?, ?, ?, ?, ?, ?, "
                    + "?, ?, ?, ?, ?, ?, case when ? then now() end, ?, 'ARMED') returning id", Long.class,
                    Date.valueOf(day), by, underlying, lines.side(), kind.name(), lines.entry(), lines.stop(), lines.target(),
                    lines.buffer(), lines.noChase(), lots, Time.valueOf(validUntil), mode, live ? by : null, live,
                    live ? confirmedRisk : null);
        });
        event(id, "ARMED", by, index, kind.name().toLowerCase(java.util.Locale.ROOT) + ", " + lots + " lot(s) on the model, "
                + "until " + validUntil + ", " + mode + (live && confirmedRisk != null
                        ? String.format(java.util.Locale.ROOT, " (confirmed, risk shown %.0f)", confirmedRisk) : ""));
        return find(id).orElseThrow();
    }

    /** A LIVE line's stop widened: confirmed again by {@code by} (the typed LIVE) with the new rupee risk shown. */
    public void reconfirm(long id, String by, Double confirmedRisk) {
        jdbc.update("update exec.chart_line set live_confirmed_by = ?, live_confirmed_at = now(), "
                + "confirmed_risk = coalesce(?, confirmed_risk) where id = ? and line_mode = 'LIVE'", by, confirmedRisk, id);
        event(id, "LIVE_RECONFIRMED", by, Double.NaN, confirmedRisk == null ? "" : String.format(java.util.Locale.ROOT,
                "risk shown %.0f", confirmedRisk));
    }

    /** Moves a working line's lines (the caller validated them); IllegalStateException when it changed meanwhile. */
    public Line move(long id, int version, double entry, double stop, double target, Kind kind, String by, double index) {
        int n = jdbc.update("update exec.chart_line set entry_price = ?, stop_price = ?, target_price = ?, entry_kind = ?, "
                + "version = version + 1, updated_at = now() where id = ? and version = ? and status in ('ARMED', 'FIRED')",
                entry, stop, target, kind.name(), id, version);
        if (n == 0) {
            throw changed(id);
        }
        event(id, "MOVED", by, index, "entry " + entry + ", stop " + stop + ", target " + target);
        return find(id).orElseThrow();
    }

    /** Cancels a waiting line; IllegalStateException when it is not ARMED (or changed since {@code version}). */
    public Line cancel(long id, Integer version, String by, String reason, double index) {
        int n = jdbc.update("update exec.chart_line set status = 'CANCELLED', status_reason = ?, version = version + 1, "
                + "updated_at = now() where id = ? and status = 'ARMED' and (cast(? as integer) is null or version = ?)",
                reason, id, version, version);
        if (n == 0) {
            throw changed(id);
        }
        event(id, "CANCELLED", by, index, reason);
        return find(id).orElseThrow();
    }

    /** The owner's Exit now on a fired line: every session sells what it holds from it at its next look. */
    public Line requestExit(long id, String by, double index) {
        int n = jdbc.update("update exec.chart_line set exit_requested_at = coalesce(exit_requested_at, now()), "
                + "version = version + 1, updated_at = now() where id = ? and status = 'FIRED'", id);
        if (n == 0) {
            throw changed(id);
        }
        event(id, "EXIT_REQUESTED", by, index, "Exit now");
        doneIfFlat(id);                       // review 28 Nov 2026: a fired line nobody holds ends here, not never
        return find(id).orElseThrow();
    }

    // ---- the sessions' writes ----

    /**
     * A session's claim of a line it saw cross its entry (review 28 Nov 2026): in ONE statement the line becomes FIRED
     * and this session's leg is written TRIGGERED, so no moment exists in which the line is FIRED with no working leg
     * of this session (the other session's refused leg could otherwise mark it DONE while this one is still buying).
     * Accepted from ARMED, from FIRED (the other session fired it on the same tick: this one takes its own leg) and
     * from DONE without an Exit now (the other session's buy was refused and ended it first). Refused when this session
     * already has a leg of the line (never a second buy), when Exit now was asked, or when the owner ended it (cancelled,
     * void, expired). Returns the line's status before the claim, null when refused, {@link #BLOCKED} when another line
     * of its index is FIRED (V62: nothing written, the line keeps waiting). Taken under the same lock per day and index as
     * {@link #arm}, so a line armed meanwhile always sees this one FIRED.
     */
    public String claim(long id, long sessionId, String label, double index) {
        String before;
        try {
            before = tx.execute(st -> {
                jdbc.query("select session_date, underlying from exec.chart_line where id = ?", rs -> {
                    if (rs.next()) {
                        lockIndex(rs.getDate(1).toLocalDate(), rs.getString(2));
                    }
                    return null;
                }, id);
                return jdbc.query("with f as (update exec.chart_line l set status = 'FIRED', status_reason = null, "
                + "version = l.version + 1, updated_at = now() from exec.chart_line o where l.id = ? and o.id = l.id "
                + "and l.status in ('ARMED', 'FIRED', 'DONE') and l.exit_requested_at is null "
                + "and not exists (select 1 from exec.chart_line_leg g where g.chart_line_id = l.id and g.session_id = ?) "
                + "returning l.id, o.status as before), "
                + "g as (insert into exec.chart_line_leg (chart_line_id, session_id, session_label, status) "
                + "select id, ?, ?, 'TRIGGERED' from f returning chart_line_id) "
                + "select f.before from f join g on g.chart_line_id = f.id",
                rs -> rs.next() ? rs.getString(1) : null, id, sessionId, sessionId, label);
            });
        } catch (DuplicateKeyException e) {          // thrown out of the transaction, so it is rolled back, not committed
            return BLOCKED;                          // chart_line_one_fired: another line of the index is in a trade
        }
        if (before != null) {
            event(id, switch (before) {
                case "ARMED" -> "FIRED";
                case "DONE" -> "REOPENED";
                default -> "JOINED";
            }, label, index, "");
        }
        return before;
    }

    /**
     * The bracket's other half (29 Nov 2026): line {@code id}'s buy filled, so every other waiting line of its day and
     * index is cancelled. Idempotent (both sessions call it when their buy fills); returns the lines cancelled.
     */
    public int cancelSiblings(long id, String actor, double index) {
        String reason = "chart line #" + id + " was bought first: one trade per index (bracket)";
        List<Long> cancelled = jdbc.queryForList("update exec.chart_line s set status = 'CANCELLED', status_reason = ?, "
                + "version = s.version + 1, updated_at = now() from exec.chart_line l where l.id = ? "
                + "and s.session_date = l.session_date and s.underlying = l.underlying and s.status = 'ARMED' and s.id <> l.id "
                + "returning s.id", Long.class, reason, id);
        cancelled.forEach(other -> event(other, "CANCELLED", actor, index, reason));
        return cancelled.size();
    }

    /** One writer at a time per day and index (arm and claim), for the bracket's limits; held to the transaction's end. */
    private void lockIndex(LocalDate day, String underlying) {
        jdbc.query("select pg_advisory_xact_lock(hashtext(?))", rs -> null, "chart_line|" + day + "|" + underlying);
    }

    /** Tests: as {@link #claim} for an actor with no session (the line only: no leg). */
    public boolean fire(long id, String actor, double index) {
        boolean fired = jdbc.update("update exec.chart_line set status = 'FIRED', status_reason = null, "
                + "version = version + 1, updated_at = now() where id = ? and status = 'ARMED'", id) == 1;
        if (fired) {
            event(id, "FIRED", actor, index, "");
        }
        return fired;
    }

    /** ARMED -> {@code status} (VOID, EXPIRED, CANCELLED); false when it was no longer waiting. */
    public boolean end(long id, String status, String reason, String actor, double index) {
        boolean ended = jdbc.update("update exec.chart_line set status = ?, status_reason = ?, version = version + 1, "
                + "updated_at = now() where id = ? and status = 'ARMED'", status, reason, id) == 1;
        if (ended) {
            event(id, status, actor, index, reason);
        }
        return ended;
    }

    /** Writes one session's outcome of a line. */
    public void leg(Leg leg) {
        jdbc.update("insert into exec.chart_line_leg (chart_line_id, session_id, session_label, status, status_reason, "
                + "symbol, lots, entry_premium, exit_reason, net, entry_decision_key) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "on conflict (chart_line_id, session_id) do update set status = excluded.status, "
                + "status_reason = excluded.status_reason, symbol = coalesce(excluded.symbol, exec.chart_line_leg.symbol), "
                + "lots = coalesce(excluded.lots, exec.chart_line_leg.lots), "
                + "entry_premium = coalesce(excluded.entry_premium, exec.chart_line_leg.entry_premium), "
                + "exit_reason = coalesce(excluded.exit_reason, exec.chart_line_leg.exit_reason), "
                + "net = coalesce(excluded.net, exec.chart_line_leg.net), "
                + "entry_decision_key = coalesce(excluded.entry_decision_key, exec.chart_line_leg.entry_decision_key), "
                + "updated_at = now()",
                leg.lineId(), leg.sessionId(), leg.label(), leg.status(), leg.reason(), leg.symbol(), leg.lots(),
                leg.entryPremium(), leg.exitReason(), leg.net(), leg.entryDecisionKey());
        if (!LEG_WORKING.contains(leg.status())) {
            doneIfFlat(leg.lineId());
        }
    }

    /**
     * FIRED -> DONE once no session's leg of the line is still working. The line's row is locked first and the legs read
     * in a statement after it (review 28 Nov 2026): a claim that commits meanwhile holds that lock, so its TRIGGERED leg
     * is always seen and a line is never DONE while a session is buying it.
     */
    public void doneIfFlat(long id) {
        Boolean done = tx.execute(status -> {
            String now = jdbc.queryForList("select status from exec.chart_line where id = ? for update", String.class, id)
                    .stream().findFirst().orElse(null);
            if (!"FIRED".equals(now)) {
                return false;
            }
            Integer working = jdbc.queryForObject("select count(*) from exec.chart_line_leg where chart_line_id = ? "
                    + "and status in ('TRIGGERED', 'OPEN', 'EXITING')", Integer.class, id);
            if (working != null && working > 0) {
                return false;
            }
            return jdbc.update("update exec.chart_line set status = 'DONE', version = version + 1, updated_at = now() "
                    + "where id = ?", id) == 1;
        });
        if (Boolean.TRUE.equals(done)) {
            event(id, "DONE", "system", Double.NaN, "no session holds a position from this line");
        }
    }

    /**
     * A session of {@code label} starting: the working legs of its earlier sessions are LOST (a live session does not
     * restore positions after a restart: they were sold as SESSION_STOPPED, or the process died), and their lines DONE
     * when nothing else holds them. Returns the legs marked.
     */
    public int startSession(String label, long sessionId) {
        List<Long> lines = jdbc.queryForList("update exec.chart_line_leg set status = 'LOST', status_reason = "
                + "'the session ended without closing it', updated_at = now() where session_label = ? and session_id <> ? "
                + "and status in ('TRIGGERED', 'OPEN', 'EXITING') returning chart_line_id", Long.class, label, sessionId);
        lines.forEach(this::doneIfFlat);
        return lines.size();
    }

    /** Earlier days' lines still working (a service stopped before they ended): waiting ones EXPIRED, fired ones DONE. */
    public int closePastDays(LocalDate today) {
        int expired = jdbc.update("update exec.chart_line set status = 'EXPIRED', status_reason = 'the day ended', "
                + "version = version + 1, updated_at = now() where session_date < ? and status = 'ARMED'", Date.valueOf(today));
        int done = jdbc.update("update exec.chart_line set status = 'DONE', status_reason = 'the day ended', "
                + "version = version + 1, updated_at = now() where session_date < ? and status = 'FIRED'", Date.valueOf(today));
        jdbc.update("update exec.chart_line_leg g set status = 'LOST', status_reason = 'the day ended', updated_at = now() "
                + "from exec.chart_line l where l.id = g.chart_line_id and l.session_date < ? "
                + "and g.status in ('TRIGGERED', 'OPEN', 'EXITING')", Date.valueOf(today));
        return expired + done;
    }

    /**
     * The reason of an engaged STRATEGY kill switch of {@code strategy} in the owner's tenant (Telegram /kill, V46), null
     * when none: the live set's lines then arm nothing and waiting lines are cancelled. Null tenant: none known, null.
     */
    public String strategyKill(Long tenantId, String strategy) {
        if (tenantId == null) {
            return null;
        }
        return jdbc.queryForList("select reason from exec.kill_switch where released_at is null and scope = 'STRATEGY' "
                + "and tenant_id = ? and strategy_id = ? order by id limit 1", String.class, tenantId, strategy)
                .stream().findFirst().orElse(null);
    }

    public void event(long id, String kind, String actor, double index, String detail) {
        jdbc.update("insert into exec.chart_line_event (chart_line_id, kind, actor, index_price, detail) values (?, ?, ?, ?, ?)",
                id, kind, actor, Double.isFinite(index) ? index : null, detail == null ? "" : detail);
    }

    // ---- reads ----

    public Optional<Line> find(long id) {
        return jdbc.query("select " + COLUMNS + " from exec.chart_line where id = ?", ChartLineStore::line, id)
                .stream().findFirst();
    }

    /** The day's lines, oldest first. */
    public List<Line> day(LocalDate day) {
        return jdbc.query("select " + COLUMNS + " from exec.chart_line where session_date = ? order by id",
                ChartLineStore::line, Date.valueOf(day));
    }

    public List<Leg> legs(LocalDate day) {
        return jdbc.query("select g.* from exec.chart_line_leg g join exec.chart_line l on l.id = g.chart_line_id "
                + "where l.session_date = ? order by g.chart_line_id, g.session_id", (rs, i) -> new Leg(
                rs.getLong("chart_line_id"), rs.getLong("session_id"), rs.getString("session_label"), rs.getString("status"),
                rs.getString("status_reason"), rs.getString("symbol"), (Integer) rs.getObject("lots"),
                doubleOrNull(rs, "entry_premium"), rs.getString("exit_reason"), doubleOrNull(rs, "net"),
                rs.getString("entry_decision_key"), rs.getTimestamp("updated_at").toInstant()), Date.valueOf(day));
    }

    public List<Event> events(LocalDate day) {
        return jdbc.query("select e.* from exec.chart_line_event e join exec.chart_line l on l.id = e.chart_line_id "
                + "where l.session_date = ? order by e.id", (rs, i) -> new Event(rs.getLong("id"),
                rs.getLong("chart_line_id"), rs.getTimestamp("at").toInstant(), rs.getString("kind"), rs.getString("actor"),
                doubleOrNull(rs, "index_price"), rs.getString("detail")), Date.valueOf(day));
    }

    private static Line line(ResultSet rs, int row) throws SQLException {
        Timestamp exit = rs.getTimestamp("exit_requested_at");
        return new Line(rs.getLong("id"), rs.getDate("session_date").toLocalDate(), rs.getString("created_by"),
                rs.getString("underlying"), rs.getString("option_side"), Kind.valueOf(rs.getString("entry_kind")),
                rs.getDouble("entry_price"), rs.getDouble("stop_price"), rs.getDouble("target_price"),
                rs.getDouble("buffer_points"), rs.getDouble("no_chase_points"), rs.getInt("lots"),
                rs.getTime("valid_until").toLocalTime(), rs.getString("line_mode"), rs.getString("status"),
                rs.getString("status_reason"), exit == null ? null : exit.toInstant(), rs.getInt("version"));
    }

    private static Double doubleOrNull(ResultSet rs, String column) throws SQLException {
        double v = rs.getDouble(column);
        return rs.wasNull() ? null : v;
    }

    private IllegalStateException changed(long id) {
        return new IllegalStateException(find(id).map(l -> "chart line #" + id + " is " + l.status() + " (version "
                + l.version() + "): it changed meanwhile, look again").orElse("no chart line #" + id));
    }
}
