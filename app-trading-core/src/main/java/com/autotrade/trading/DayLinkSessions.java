package com.autotrade.trading;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * The Telegram day links in the database ({@code acct.day_link}, V63; plan 2026-11-30 P1a): {@link #redeem} uses a link
 * once (unexpired, unrevoked, the person still ACTIVE) and starts its session; {@link #active} says whether a session is
 * still on (not revoked, not past its end), read at most every {@link #RECHECK} per link. Fails closed: when the database
 * cannot be read, a session is over.
 */
@Component
public class DayLinkSessions {

    private static final Logger log = LoggerFactory.getLogger(DayLinkSessions.class);
    static final Duration RECHECK = Duration.ofSeconds(15);

    /** A used link: who, which row, until when. */
    public record Redeemed(long linkId, String subject, Instant endsAt) {
    }

    private record Seen(boolean active, Instant at) {
    }

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Map<Long, Seen> seen = new ConcurrentHashMap<>();

    @Autowired
    public DayLinkSessions(DataSource dataSource) {
        this(new JdbcTemplate(dataSource), Clock.systemUTC());
    }

    DayLinkSessions(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Uses the link: null when the token is unknown, used, expired or revoked, or its person is disabled. The session
     * ends at 16:00 IST that day (after the close), or 2 hours from now when that is later.
     */
    public Redeemed redeem(String token, String ip, String agent) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{20,100}")) {
            return null;
        }
        List<Redeemed> rows = jdbc.query("update acct.day_link d set used_at = now(), used_ip = ?, used_agent = ?, "
                + "session_ends_at = greatest((date_trunc('day', now() at time zone 'Asia/Kolkata') + interval '16 hours') "
                + "at time zone 'Asia/Kolkata', now() + interval '2 hours') from acct.app_user u where d.token_hash = ? "
                + "and d.used_at is null and d.revoked_at is null and d.expires_at > now() and u.id = d.app_user_id "
                // the chat it was sent to is still the person's (review 30 Nov 2026: unlinking a lost phone ends it)
                + "and u.status = 'ACTIVE' and u.telegram_chat_id = d.chat_id returning d.id, u.external_subject, d.session_ends_at",
                (rs, i) -> new Redeemed(rs.getLong(1), rs.getString(2), rs.getTimestamp(3).toInstant()),
                trim(ip, 100), trim(agent, 300), hash(token));
        if (rows.isEmpty()) {
            return null;
        }
        Redeemed r = rows.getFirst();
        log.info("day link {} used by {} (session until {})", r.linkId(), r.subject(), r.endsAt());
        return r;
    }

    /** True while the link session is on: not revoked, not past its end. */
    public boolean active(long linkId) {
        Instant now = clock.instant();
        Seen last = seen.get(linkId);
        if (last != null && last.at().plus(RECHECK).isAfter(now)) {
            return last.active();
        }
        boolean on;
        try {
            Boolean row = jdbc.queryForObject("select exists (select 1 from acct.day_link where id = ? and revoked_at is "
                    + "null and session_ends_at > now())", Boolean.class, linkId);
            on = Boolean.TRUE.equals(row);
        } catch (RuntimeException e) {
            log.warn("day link {}: not readable, the session ends: {}", linkId, e.toString());
            on = false;
        }
        if (seen.size() > 10_000) {
            seen.clear();
        }
        seen.put(linkId, new Seen(on, now));
        return on;
    }

    static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String trim(String s, int max) {
        return s == null ? null : s.length() > max ? s.substring(0, max) : s;
    }
}
