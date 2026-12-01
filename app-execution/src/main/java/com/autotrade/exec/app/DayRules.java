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
 * The trader day-link rules (plan 2026-11-30, decisions 4 and 5) applied wherever an account's capital, loss limit or
 * LIVE strategies change, not only on today's page: the platform admin's ceilings, and from 09:15 IST on a trading day,
 * once today's plan exists, only tighter. Review 30 Nov 2026: the Accounts page's settings and LIVE-strategy choice let a
 * workspace OWNER (every member by default) raise capital, clear the loss limit or add LIVE after the open, around the
 * plan. The platform admin is never bound by them.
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
     * null: unchanged; {@code clearLoss}: back to the risk file's percentage (no rupee ceiling of its own).
     */
    static String money(JdbcTemplate jdbc, TradingDays days, Clock clock, Access.User user, BrokerAccount a,
                        Double allocation, Double loss, boolean clearLoss) {
        if (user.admin()) {
            return null;
        }
        java.util.Map<String, Object> c = jdbc.queryForMap("select trader_capital_max, trader_loss_max from "
                + "acct.broker_account where id = ?", a.id());
        Double capitalMax = c.get("trader_capital_max") == null ? null : ((Number) c.get("trader_capital_max")).doubleValue();
        Double lossMax = c.get("trader_loss_max") == null ? null : ((Number) c.get("trader_loss_max")).doubleValue();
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
        DayPlanController.Plan plan = DayPlanController.plan(jdbc, a.id(), LocalDate.ofInstant(clock.instant(),
                DayPlanController.IST));
        if (plan != null && marketOpen(days, clock)) {
            if (allocation != null && allocation > plan.capital()) {
                return String.format("after 09:15 the capital can only go down (today's plan: Rs %,.0f)", plan.capital());
            }
            if (loss != null && loss > plan.dailyLossLimit()) {
                return String.format("after 09:15 the loss limit can only go down (today's plan: Rs %,.0f)",
                        plan.dailyLossLimit());
            }
            if (clearLoss) {
                return "after 09:15 the loss limit stays as today's plan has it";
            }
        }
        return null;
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
