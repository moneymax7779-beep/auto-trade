package com.autotrade.exec.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Broker logins started and not yet finished (plan 2026-11-30 P0; V63 {@code acct.broker_login_state}): the one-time
 * {@code state} sent to Kite or Upstox, bound to the account and the signed-in user who started the login. Kept in the
 * database (it was process memory: a restart dropped every pending login) and only as its SHA-256 hash. {@link #take}
 * uses it once, within {@link #LIFETIME}, and only for the same user: a redirect that comes back signed in as someone else
 * is refused (it was not checked before 30 Nov 2026).
 */
final class LoginStates {

    static final Duration LIFETIME = Duration.ofMinutes(10);

    /** A pending login: the account, who started it, and the day-link session it was started in (null: a full sign-in). */
    record Pending(long accountId, String subject, Long dayLinkId) {
    }

    /** What {@link #take} found: the pending login, or why there is none for this caller. */
    record Taken(Pending pending, String refusal) {
    }

    private final JdbcTemplate jdbc;
    private final SecureRandom random = new SecureRandom();

    LoginStates(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /** A new state for {@code broker} (ZERODHA or UPSTOX) and the account, started by {@code subject}. */
    String start(String broker, long accountId, String subject) {
        return start(broker, accountId, subject, null);
    }

    /** As {@link #start(String, long, String)}, from the day-link session {@code dayLinkId} (null: a full sign-in). */
    String start(String broker, long accountId, String subject, Long dayLinkId) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        String state = HexFormat.of().formatHex(bytes);
        jdbc.update("delete from acct.broker_login_state where created_at < now() - make_interval(secs => ?)",
                (double) LIFETIME.toSeconds());
        jdbc.update("insert into acct.broker_login_state (state_hash, broker, broker_account_id, subject, day_link_id) "
                + "values (?, ?, ?, ?, ?)", hash(state), broker, accountId, subject, dayLinkId);
        return state;
    }

    /**
     * The broker's redirect came back with {@code state} for {@code subject} (the user the browser is signed in as): the
     * pending login, used up whatever the outcome; a refusal when it is unknown, used, expired or another user's.
     */
    Taken take(String broker, String state, String subject) {
        if (state == null || state.isBlank()) {
            return new Taken(null, "This login link has expired or was already used. Start the login again.");
        }
        List<Pending> rows = jdbc.query("delete from acct.broker_login_state where state_hash = ? and broker = ? "
                        + "returning broker_account_id, subject, day_link_id, created_at > now() - make_interval(secs => ?) "
                        + "fresh",
                (rs, i) -> rs.getBoolean("fresh") ? new Pending(rs.getLong(1), rs.getString(2), (Long) rs.getObject(3))
                        : null,
                hash(state), broker, (double) LIFETIME.toSeconds());
        Pending p = rows.isEmpty() ? null : rows.getFirst();
        if (p == null) {
            return new Taken(null, "This login link has expired or was already used. Start the login again.");
        }
        if (subject == null || !subject.equals(p.subject())) {
            return new Taken(p, "This login was started by another user, not the one signed in here. Nothing was stored. "
                    + "Start the login again from your own page.");
        }
        return new Taken(p, null);
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
