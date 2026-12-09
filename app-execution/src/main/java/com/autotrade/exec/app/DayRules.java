package com.autotrade.exec.app;

import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.Collection;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.account.BrokerAccount;

/**
 * The trader day-link rules (plan 2026-11-30, decisions 4 and 5) applied wherever an account's capital, loss limit,
 * indices or LIVE strategies change, not only on today's page: the platform admin's ceilings, and from 09:15 IST on a
 * trading day, once today's plan exists, no new LIVE strategy or index. Review 30 Nov 2026: the Accounts page's settings
 * and LIVE-strategy choice let a workspace OWNER (every member by default) add LIVE after the open, around the plan.
 * User 9 Dec 2026 ("as a trader, I should be able to adjust my capital and loss limit any time of the day, as long as
 * broker capital exists"): capital and loss limit are no longer tighten-only after 09:15; a capital raise is checked
 * against the broker's funds instead ({@link #brokerFunds}). The platform admin is never bound by them.
 */
final class DayRules {

    private DayRules() {
    }

    /** From 09:15 IST on a trading day (weekdays when no exchange calendar is given). */
    static boolean marketOpen(TradingDays days, Clock clock) {
        LocalDate day = LocalDate.ofInstant(clock.instant(), DayPlanController.IST);
        boolean trading = days != null ? days.isTradingDay(day)
                : day.getDayOfWeek() != DayOfWeek.SATURDAY && day.getDayOfWeek() != DayOfWeek.SUNDAY;
        return trading && !LocalTime.ofInstant(clock.instant(), DayPlanController.IST).isBefore(DayPlanController.OPEN);
    }

    /**
     * Why a capital or loss-limit change is refused for this user; null when allowed. {@code allocation} / {@code loss}
     * null: unchanged; {@code clearLoss}: back to the risk file's percentage (no rupee ceiling of its own). Within the
     * platform admin's ceilings, at any time of the day (user 9 Dec 2026): lowering is always allowed, a capital raise
     * only up to what the broker holds ({@link #brokerFunds}), and the loss limit never above the capital.
     */
    static String money(JdbcTemplate jdbc, TradingDays days, Clock clock, Access.User user, BrokerAccount a,
                        Double allocation, Double loss, boolean clearLoss) {
        if (user.admin()) {
            return null;
        }
        java.util.Map<String, Object> c = jdbc.queryForMap("select trader_capital_max, trader_loss_max, allocated_capital, "
                + "daily_loss_limit from acct.broker_account where id = ?", a.id());
        Double capitalMax = number(c.get("trader_capital_max"));
        Double lossMax = number(c.get("trader_loss_max"));
        if (allocation != null && capitalMax != null && allocation > capitalMax) {
            return String.format("capital: at most Rs %,.0f (the platform admin's ceiling for %s)", capitalMax,
                    a.displayName());
        }
        if (loss != null && lossMax != null && loss > lossMax) {
            return String.format("loss limit: at most Rs %,.0f (the platform admin's ceiling for %s)", lossMax,
                    a.displayName());
        }
        if (clearLoss && lossMax != null) {
            return "the loss limit stays in rupees: the platform admin set a ceiling for " + a.displayName();
        }
        Double current = number(c.get("allocated_capital"));
        double capital = allocation != null ? allocation : current == null ? 0 : current;
        Double limit = clearLoss ? null : loss != null ? loss : number(c.get("daily_loss_limit"));
        if (limit != null && limit > capital) {
            return String.format("loss limit: at most the capital (Rs %,.0f)%s", capital, loss == null
                    ? String.format("; the loss limit is Rs %,.0f now: lower it too", limit) : "");
        }
        return allocation == null ? null : brokerFunds(jdbc, clock, a.id(), current == null ? 0 : current, allocation);
    }

    /**
     * User 9 Dec 2026: why raising the capital from {@code current} to {@code wanted} is refused; null when allowed. A
     * raise may go up to what the broker holds for the account: its free funds as the engine last read them today (IST)
     * on the account's lane ({@code exec.broker_funds_reading}, a LIVE account's, at most a minute old while its turns
     * run) plus the premium in its open positions (money already at the broker, spent on them). Lowering is always
     * allowed. With no reading from today (a PAPER account, a LIVE account before its first turn, a broker read that
     * keeps failing) the raise is allowed: every entry is capped at the broker's real funds at order time anyway
     * ({@code FollowerSimulator}: the broker's funds less {@code brokerFundsBufferPct}), so a capital above them only
     * sizes entries the broker then refuses or trims.
     */
    static String brokerFunds(JdbcTemplate jdbc, Clock clock, long accountId, double current, double wanted) {
        if (wanted <= current) {
            return null;
        }
        java.time.Instant dayStart = LocalDate.ofInstant(clock.instant(), DayPlanController.IST)
                .atStartOfDay(DayPlanController.IST).toInstant();
        java.util.List<java.util.Map<String, Object>> rows = jdbc.queryForList("select available, read_at from "
                + "exec.broker_funds_reading where broker_account_id = ? and read_at >= ?", accountId,
                java.sql.Timestamp.from(dayStart));
        if (rows.isEmpty()) {
            return null;
        }
        double free = number(rows.getFirst().get("available"));
        java.time.Instant readAt = ((java.sql.Timestamp) rows.getFirst().get("read_at")).toInstant();
        Double open = jdbc.queryForObject("select coalesce(sum(quantity_open * average_entry), 0) from exec.position "
                + "where broker_account_id = ? and status = 'OPEN'", Double.class, accountId);
        double inPositions = open == null ? 0 : open;
        double most = Math.round((free + inPositions) * 100) / 100.0;
        if (wanted <= most) {
            return null;
        }
        return String.format("capital: at most Rs %,.0f at the broker (free Rs %,.0f + Rs %,.0f in open positions, read "
                + "%s IST)", most, free, inPositions, java.time.LocalTime.ofInstant(readAt, DayPlanController.IST)
                .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm")));
    }

    private static Double number(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    /**
     * V65: why this choice of indices is refused for this user (null: unchanged); null when allowed. From 09:15, once
     * today's plan exists, no index can be added (taking one away is tighter).
     */
    static String indices(JdbcTemplate jdbc, TradingDays days, Clock clock, Access.User user, BrokerAccount a,
                          Collection<String> wanted) {
        if (wanted == null || user.admin()) {
            return null;
        }
        DayPlanController.Plan plan = DayPlanController.plan(jdbc, a.id(), LocalDate.ofInstant(clock.instant(),
                DayPlanController.IST));
        if (plan == null || !marketOpen(days, clock)) {
            return null;
        }
        java.util.List<String> before = new com.autotrade.execution.AccountIndices(jdbc.getDataSource()).chosen(a.id());
        Set<String> had = new TreeSet<>(before == null ? com.autotrade.execution.AccountIndices.ALL : before);
        Set<String> added = new TreeSet<>();
        for (String s : wanted) {
            if (s != null && !had.contains(s.trim().toUpperCase(java.util.Locale.ROOT))) {
                added.add(s.trim().toUpperCase(java.util.Locale.ROOT));
            }
        }
        return added.isEmpty() ? null : "after 09:15 no index can be added: " + added;
    }

    /** Why this LIVE list is refused for this user (null = back to the defaults); null when allowed. */
    static String live(JdbcTemplate jdbc, TradingDays days, Clock clock, Access.User user, BrokerAccount a,
                       Collection<String> wanted) {
        if (user.admin()) {
            return null;
        }
        DayPlanController.Plan plan = DayPlanController.plan(jdbc, a.id(), LocalDate.ofInstant(clock.instant(),
                DayPlanController.IST));
        if (plan == null || !marketOpen(days, clock)) {
            return null;
        }
        if (wanted == null) {
            return "after 09:15 the LIVE strategies cannot go back to the defaults (today's plan: " + plan.live() + ")";
        }
        Set<String> added = new TreeSet<>();
        for (String s : wanted) {
            if (s != null && !s.isBlank() && !plan.live().contains(s.trim())) {
                added.add(s.trim());
            }
        }
        return added.isEmpty() ? null : "after 09:15 no strategy can be added to LIVE: " + added;
    }
}
