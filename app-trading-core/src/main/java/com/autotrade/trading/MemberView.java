package com.autotrade.trading;

import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The owner's switch for what each trader (member) login sees (user 28 Nov 2026: "create a flag or toggle for the owner to
 * enable so that trader accounts can see what exactly owner/primary account can see"; V57), set per trader since
 * 29 Nov 2026 (user: "This flag has to be specific to a trader, should not be global"; V62).
 * <ul>
 *   <li>Off (the default for every trader, and whenever their setting cannot be read): the trader sees the index chart and
 *       the trades only, as since 10 Nov 2026.</li>
 *   <li>On: that trader reads the index pages with every panel the owner sees there (user, 28 Nov: "users should only see
 *       the index pages with all their panels"; {@link SecurityConfig#FULL_VIEW_GETS}), for the sessions those pages show
 *       ({@link MemberSessions}). Read-only: the owner's other pages and every write on trading-core stay the operator's.
 *       What a member may see and do on the execution API is still decided by their own workspace roles.</li>
 * </ul>
 * A trader is named by their login: the signed-in principal's name (Keycloak preferred_username, the username the Family
 * page lists), in lower case. The owner (operator role) and mode none always see everything. Each trader's setting is read
 * from the database at most every {@link #REFRESH} (every request asks), so a change reaches every request within that
 * time; a change made here takes effect at once.
 */
@Component
public class MemberView {

    private static final Logger log = LoggerFactory.getLogger(MemberView.class);
    static final Duration REFRESH = Duration.ofSeconds(5);

    private final JdbcTemplate jdbc;
    private final Clock clock;
    /**
     * Per trader, their setting with when it was read, swapped as one (review 28 Nov 2026: two fields let a slow read undo
     * a change). Keyed by signed-in logins only, so it holds at most one entry per trader account.
     */
    private final Map<String, Snapshot> snapshots = new ConcurrentHashMap<>();

    private record Snapshot(State state, Instant readAt) {
    }

    /** A trader's setting: who changed it and when (both null when never set). */
    record State(String member, boolean fullView, String changedBy, Instant changedAt) {
        static State off(String member) {
            return new State(member, false, null, null);
        }

        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("member", member);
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

    /**
     * A setting that never changes (no database: the web slice tests, mode none): every trader on, or every trader off
     * ({@code false} is the member default).
     */
    static MemberView fixed(boolean fullView) {
        return fixed(member -> fullView);
    }

    /** A setting that never changes: the named traders on, every other trader off. */
    static MemberView fixed(String... membersOn) {
        Set<String> on = java.util.Arrays.stream(membersOn).map(MemberView::key).collect(java.util.stream.Collectors.toSet());
        return fixed(on::contains);
    }

    private static MemberView fixed(java.util.function.Predicate<String> on) {
        return new MemberView(null, Clock.systemUTC()) {
            @Override
            State current(String member) {
                String key = key(member);
                return new State(key, key != null && on.test(key), null, null);
            }

            @Override
            List<State> all() {
                return List.of();
            }

            @Override
            State set(String member, boolean fullView, String by) {
                throw new UnsupportedOperationException("no database here");
            }
        };
    }

    /** A trader's login as their setting is kept: trimmed, lower case; null when there is none. */
    static String key(String member) {
        if (member == null || member.isBlank()) {
            return null;
        }
        return member.trim().toLowerCase(Locale.ROOT);
    }

    /** True when the owner has let this trader see the index pages with all their panels. */
    boolean fullView(String member) {
        return current(member).fullView();
    }

    /**
     * True when this signed-in user sees the index pages with all their panels: the owner (operator role) and mode none
     * always; a member while the owner has turned their own switch on.
     */
    boolean fullView(AuthProperties auth, Principal principal) {
        return !auth.member(principal) || (principal != null && fullView(principal.getName()));
    }

    /**
     * A member whose index pages are trimmed to the chart and the trades: signed in without the operator role while the
     * owner's switch for them is off. The owner (and mode none) never is.
     */
    boolean restricted(AuthProperties auth, Principal principal) {
        return !fullView(auth, principal);
    }

    /** This trader's setting, read again at most every {@link #REFRESH}; off when never set or unreadable. */
    State current(String member) {
        String key = key(member);
        if (key == null) {
            return State.off(null);
        }
        Instant now = clock.instant();
        Snapshot seen = snapshots.get(key);
        if (seen != null && seen.readAt().plus(REFRESH).isAfter(now)) {
            return seen.state();
        }
        State read;
        try {
            // the trader's newest row by insertion order (review 28 Nov 2026: by changed_at a clock step back hid a change);
            // the old global rows (member null, V57) count for nobody
            List<State> rows = jdbc.query("select member, full_view, changed_by, changed_at from acct.member_view_change "
                    + "where member = ? order by id desc limit 1",
                    (rs, i) -> new State(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getTimestamp(4).toInstant()),
                    key);
            read = rows.isEmpty() ? State.off(key) : rows.get(0);
        } catch (RuntimeException e) {
            // fails closed: an unreadable setting is off (the trader sees the chart and the trades only)
            log.warn("member view setting for {} unreadable, they see the chart only: {}", key, e.toString());
            read = State.off(key);
        }
        // a change made here while this read ran wins: only the snapshot this read started from is replaced
        Snapshot next = new Snapshot(read, now);
        boolean swapped = seen == null ? snapshots.putIfAbsent(key, next) == null : snapshots.replace(key, seen, next);
        return swapped ? read : snapshots.get(key).state();
    }

    /** Every trader the owner has set, with their newest change (the owner's Family page; traders never set are off). */
    List<State> all() {
        return jdbc.query("select distinct on (member) member, full_view, changed_by, changed_at "
                        + "from acct.member_view_change where member is not null order by member, id desc",
                (rs, i) -> new State(rs.getString(1), rs.getBoolean(2), rs.getString(3), rs.getTimestamp(4).toInstant()));
    }

    /** The owner turns one trader's full view on or off; recorded with who did it. */
    State set(String member, boolean on, String by) {
        String key = key(member);
        if (key == null) {
            throw new IllegalArgumentException("which trader? member is required");
        }
        String who = by == null || by.isBlank() ? "unknown" : by;
        Instant at = clock.instant();
        jdbc.update("insert into acct.member_view_change (member, full_view, changed_by, changed_at) values (?, ?, ?, ?)",
                key, on, who, java.sql.Timestamp.from(at));
        State changed = new State(key, on, who, at);
        snapshots.put(key, new Snapshot(changed, at));
        log.info("member full view for {} turned {} by {}", key, on ? "ON" : "OFF", who);
        return changed;
    }
}
