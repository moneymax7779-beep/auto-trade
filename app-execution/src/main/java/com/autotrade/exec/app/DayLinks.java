package com.autotrade.exec.app;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * The Telegram day link (plan docs/plans/2026-11-30-trader-day-link-plan.md, P1a and P2; user 30 Nov 2026: "We will send
 * the user telegram link if he has subscribed with the link that know the user details and should consider if he is
 * coming through that link as valid user and then ask for broker login").
 * <ul>
 *   <li>{@link #send}: a one-time link (32 random bytes, stored only as its SHA-256 hash, {@link #LIFETIME}) to the
 *       person's own linked private chat (a group chat, negative id, never gets one; the chat is linked by the person
 *       from their signed-in Settings page). Opening it shows a Continue button; pressing it signs them in for the day
 *       with a limited session (app-trading-core, {@code DayLinkController}).</li>
 *   <li>08:30 IST trading days: every member who may act in a member workspace (DAILY_SWITCH) and has a real broker
 *       account gets their link ({@link #morning}); 09:05: a reminder with a new link to a member whose day's broker has
 *       no plan today ({@link #reminder}).</li>
 *   <li>{@link #revoke}: ends every link session of a person.</li>
 * </ul>
 * Every link is a row of {@code acct.day_link} (sent, used with IP and browser, ended, revoked): the record of who
 * signed in this way.
 */
@Component
class DayLinks {

    private static final Logger log = LoggerFactory.getLogger(DayLinks.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final Duration LIFETIME = Duration.ofMinutes(15);

    private final JdbcTemplate jdbc;
    private final TelegramNotifier telegram;
    private final TradingDays tradingDays;
    private final String publicBase;
    private final SecureRandom random = new SecureRandom();

    DayLinks(DataSource dataSource, TelegramNotifier telegram, TradingDays tradingDays, KiteLoginProperties kite) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.telegram = telegram;
        this.tradingDays = tradingDays;
        this.publicBase = kite == null ? null : kite.publicBaseUrl();
    }

    /** A sent link: its row, and the address (only for tests: it is never logged). */
    record Issued(long id, String url) {
    }

    /**
     * Makes a link for the person and sends it to their private chat with {@code why} in front; null (nothing made) when
     * there is no public address, no linked private chat, or Telegram did not take it.
     */
    Issued send(long appUserId, String why) {
        if (publicBase == null) {
            log.warn("user {}: no day link (no public-base-url set)", appUserId);
            return null;
        }
        String chat = jdbc.queryForList("select telegram_chat_id from acct.app_user where id = ? and status = 'ACTIVE' "
                + "and telegram_chat_id is not null", String.class, appUserId).stream().findFirst().orElse(null);
        if (!privateChat(chat)) {
            log.info("user {}: no day link (no linked private chat)", appUserId);
            return null;
        }
        // at most one a minute (review 30 Nov 2026: each link is a live credential; /day pressed repeatedly made many)
        Boolean recent = jdbc.queryForObject("select exists (select 1 from acct.day_link where app_user_id = ? and "
                + "created_at > now() - interval '1 minute')", Boolean.class, appUserId);
        if (Boolean.TRUE.equals(recent)) {
            log.info("user {}: no day link (one was sent less than a minute ago)", appUserId);
            return null;
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Long id = jdbc.queryForObject("insert into acct.day_link (token_hash, app_user_id, chat_id, expires_at) values "
                + "(?, ?, ?, ?) returning id", Long.class, LoginStates.hash(token), appUserId, chat,
                Timestamp.from(Instant.now().plus(LIFETIME)));
        // the token in the fragment (review 30 Nov 2026): a browser never sends it, so it is in no access log, Referer or
        // link preview; the page's Continue button posts it
        String url = publicBase + "/day-link#" + token;
        // Telegram only (never a phone push): the link is the key to the day; previews are off (TelegramNotifier)
        boolean sent = telegram.sendToUser(appUserId, why + "\n\n" + url + "\n\nOne tap signs you in for today: it works "
                + "once, for " + LIFETIME.toMinutes() + " minutes. Do not forward it. You can then log in to your broker, "
                + "set today's capital, loss limit and strategies, and switch LIVE after a broker login.", false);
        if (!sent) {
            jdbc.update("update acct.day_link set revoked_at = now(), revoked_by = 'not-sent' where id = ?", id);
            log.info("user {}: day link {} not delivered", appUserId, id);
            return null;
        }
        log.info("user {}: day link {} sent", appUserId, id);
        return new Issued(id, url);
    }

    /** A linked private chat: Telegram gives groups and channels negative ids. */
    static boolean privateChat(String chat) {
        return chat != null && chat.matches("[0-9]{1,20}");
    }

    /** Ends every link session (and unused link) of the person; how many. */
    int revoke(long appUserId, String by) {
        return jdbc.update("update acct.day_link set revoked_at = now(), revoked_by = ? where app_user_id = ? "
                + "and revoked_at is null and (used_at is null and expires_at > now() or session_ends_at > now())", by,
                appUserId);
    }

    /**
     * The people who get a morning link: active, with a linked chat, OWNER / ADMIN / TRADER (or SUPPORT with a grant: not
     * here, they have the admin's chat) of a member workspace (DAILY_SWITCH) that has an enabled real broker account.
     */
    List<Long> morningPeople() {
        return jdbc.queryForList("select distinct u.id from acct.app_user u join acct.tenant_membership m on m.app_user_id "
                + "= u.id join acct.tenant t on t.id = m.tenant_id where u.status = 'ACTIVE' and u.telegram_chat_id is not "
                + "null and t.trading_control = 'DAILY_SWITCH' and m.role in ('OWNER', 'ADMIN', 'TRADER') and exists (select "
                + "1 from acct.broker_account a where a.tenant_id = t.id and a.enabled and a.broker_type <> 'PAPER' and "
                + "a.account_role = 'FOLLOWER_TRADE' and a.paper_of_account_id is null) order by u.id", Long.class);
    }

    /** 08:30 IST, trading days: each member's day link (every broker, not only Zerodha). */
    @Scheduled(cron = "0 30 8 * * MON-FRI", zone = "Asia/Kolkata")
    void morning() {
        if (!tradingDays.isTradingDay(LocalDate.now(IST))) {
            return;
        }
        for (long user : morningPeople()) {
            try {
                send(user, "Good morning. Today's trading page (broker login, capital, loss limit, strategies). Your "
                        + "accounts trade PAPER until you confirm today's plan and switch LIVE.");
            } catch (RuntimeException e) {
                log.warn("user {}: morning day link failed: {}", user, e.toString());
            }
        }
    }

    /**
     * 09:05 IST, trading days: a member whose day's broker (a real account) has no plan for today gets a reminder with a
     * new link.
     */
    @Scheduled(cron = "0 5 9 * * MON-FRI", zone = "Asia/Kolkata")
    void reminder() {
        LocalDate today = LocalDate.now(IST);
        if (!tradingDays.isTradingDay(today)) {
            return;
        }
        // one message a person (all their accounts without a plan), and none to someone holding an unused link or an
        // open link session already (review 30 Nov 2026)
        for (Map<String, Object> row : jdbc.queryForList("select m.app_user_id, string_agg(distinct a.display_name, ', ') "
                + "accounts from acct.tenant t join acct.tenant_membership m on m.tenant_id = t.id join acct.app_user u on "
                + "u.id = m.app_user_id join acct.broker_account a on a.id = (select broker_account_id from "
                + "acct.trading_state(t.id, now())) where t.trading_control = 'DAILY_SWITCH' and m.role in ('OWNER', 'ADMIN', "
                + "'TRADER') and u.status = 'ACTIVE' and u.telegram_chat_id is not null and a.broker_type <> 'PAPER' and "
                + "a.enabled and not exists (select 1 from acct.account_day_plan p where p.broker_account_id = a.id and "
                + "p.trade_date = ?) and not exists (select 1 from acct.day_link d where d.app_user_id = u.id and "
                + "d.revoked_at is null and ((d.used_at is null and d.expires_at > now()) or d.session_ends_at > now())) "
                + "group by m.app_user_id", today)) {
            long user = ((Number) row.get("app_user_id")).longValue();
            try {
                send(user, row.get("accounts") + ": no plan for today, so it stays PAPER until you confirm one.");
            } catch (RuntimeException e) {
                log.warn("user {}: day-plan reminder failed: {}", user, e.toString());
            }
        }
    }
}
