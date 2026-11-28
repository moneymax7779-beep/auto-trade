package com.autotrade.trading;

import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The owner's switch for what the trader (member) logins see (user 28 Nov 2026: "create a flag or toggle for the owner to
 * enable so that trader accounts can see what exactly owner/primary account can see"; V57).
 * <ul>
 *   <li>Off (the default, and whenever the setting cannot be read): a member sees the index chart and the trades only, as
 *       since 10 Nov 2026.</li>
 *   <li>On: a member reads the index pages with every panel the owner sees there (user, same day: "users should only see
 *       the index pages with all their panels"; {@link SecurityConfig#FULL_VIEW_GETS}), for the sessions those pages show
 *       ({@link MemberSessions}). Read-only: the owner's other pages and every write on trading-core stay the operator's.
 *       What a member may see and do on the execution API is still decided by their own workspace roles.</li>
 * </ul>
 * Read from the database at most every {@link #REFRESH} (every request asks), so a change reaches every request within
 * that time; a change made here takes effect at once.
 */
@Component
public class MemberView {

    private static final Logger log = LoggerFactory.getLogger(MemberView.class);
    static final Duration REFRESH = Duration.ofSeconds(5);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private static final State OFF = new State(false, null, null);
    /** The setting with when it was read, swapped as one (review 28 Nov 2026: two fields let a slow read undo a change). */
    private final java.util.concurrent.atomic.AtomicReference<Snapshot> snapshot =
            new java.util.concurrent.atomic.AtomicReference<>(new Snapshot(OFF, Instant.MIN));

    private record Snapshot(State state, Instant readAt) {
    }

    /** The current setting: who changed it and when (null when never set). */
    record State(boolean fullView, String changedBy, Instant changedAt) {
        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("fullView", fullView);
            m.put("changedBy", changedBy);
            m.put("changedAt", changedAt == null ? null : changedAt.toString());
            return m;
        }
    }

    @Autowired
    MemberView(DataSource dataSource) {
        this(new JdbcTemplate(dataSource), Clock.systemUTC());
    }

    MemberView(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /** A setting that never changes (no database: the web slice tests, mode none); {@code false} is the member default. */
    static MemberView fixed(boolean fullView) {
        MemberView view = new MemberView(null, Clock.systemUTC()) {
            @Override
            State current() {
                return new State(fullView, null, null);
            }

            @Override
            State set(boolean on, String by) {
                throw new UnsupportedOperationException("no database here");
            }
        };
        return view;
    }

    /** True when the owner has let the members see the index pages with all their panels. */
    boolean fullView() {
        return current().fullView();
    }

    /**
     * A member whose index pages are trimmed to the chart and the trades: signed in without the operator role while the
     * switch is off. The owner (and mode none) never is.
     */
    boolean restricted(AuthProperties auth, Principal principal) {
        return auth.member(principal) && !fullView();
    }

    State current() {
        Instant now = clock.instant();
        Snapshot seen = snapshot.get();
        if (seen.readAt().plus(REFRESH).isAfter(now)) {
            return seen.state();
        }
        State read;
        try {
            // the newest row by insertion order (review 28 Nov 2026: by changed_at a clock step back hid a change)
            List<State> rows = jdbc.query("select full_view, changed_by, changed_at from acct.member_view_change "
                    + "order by id desc limit 1",
                    (rs, i) -> new State(rs.getBoolean(1), rs.getString(2), rs.getTimestamp(3).toInstant()));
            read = rows.isEmpty() ? OFF : rows.get(0);
        } catch (RuntimeException e) {
            // fails closed: an unreadable setting is off (members see the chart and the trades only)
            log.warn("member view setting unreadable, members see the chart only: {}", e.toString());
            read = OFF;
        }
        // a change made here while this read ran wins: only the snapshot this read started from is replaced
        return snapshot.compareAndSet(seen, new Snapshot(read, now)) ? read : snapshot.get().state();
    }

    /** The owner turns the members' full view on or off; recorded with who did it. */
    State set(boolean on, String by) {
        String who = by == null || by.isBlank() ? "unknown" : by;
        Instant at = clock.instant();
        jdbc.update("insert into acct.member_view_change (full_view, changed_by, changed_at) values (?, ?, ?)",
                on, who, java.sql.Timestamp.from(at));
        State changed = new State(on, who, at);
        snapshot.set(new Snapshot(changed, at));
        log.info("member full view turned {} by {}", on ? "ON" : "OFF", who);
        return changed;
    }
}
