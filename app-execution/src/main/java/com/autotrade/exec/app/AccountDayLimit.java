package com.autotrade.exec.app;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.CapitalPolicy;
import com.autotrade.execution.FollowerRisk;

/**
 * An account's daily loss limit and its trades closed today, as its turn counts them ({@code FollowerSimulator}): the
 * account's own limit, else the risk file's % of its equity (CapitalPolicy, compounded by the realised net since its
 * equity date). Shared by the trader's Overview and the admin's Open positions (11 Dec 2026), so both say the same limit.
 */
final class AccountDayLimit {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Map<String, FollowerRisk> RISKS = new ConcurrentHashMap<>();

    /** The limit (null: not known here) and where it comes from ("account", "2 % of capital"). */
    record Limit(Double amount, String from, boolean sellsOpen) { }

    private final JdbcTemplate jdbc;
    private final AccountStore accounts;

    AccountDayLimit(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.accounts = new AccountStore(dataSource);
    }

    /** Equity as the account's turn sizes from. */
    double equity(BrokerAccount a, LocalDate today) {
        return CapitalPolicy.equity(a, accounts.capitalMovements(a.id(), today), realisedNetSince(a.id(), a.equityFrom(), today));
    }

    /** The account's daily loss limit on {@code equity}. */
    Limit limit(BrokerAccount a, double equity) {
        Double own = jdbc.queryForObject("select daily_loss_limit::float8 from acct.broker_account where id = ?",
                Double.class, a.id());
        FollowerRisk risk = risk(a.riskFile());
        // from follower-risk v11 the limit counts open positions and, reached, sells them; before, new entries stop only
        boolean sellsOpen = risk != null && risk.dailyLossCountsOpen();
        if (own != null && own > 0) {
            return new Limit(own, "account", sellsOpen);
        }
        if (risk != null) {
            double pct = risk.limits().dailyLossPct();
            return new Limit(equity * pct / 100, String.format("%s %% of capital", trim(pct)), sellsOpen);
        }
        return new Limit(null, null, sellsOpen);
    }

    /** The account's trades closed today as its turn adds them up (FollowerSimulator.realisedNet: every mode). */
    double closedToday(long accountId, LocalDate today) {
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and closed_at >= ? and closed_at < ?", Double.class,
                accountId, start(today), start(today.plusDays(1)));
        return net == null ? 0 : net;
    }

    /** The realised net from the equity date up to (not including) today, as the account's turn compounds it. */
    private double realisedNetSince(long accountId, LocalDate from, LocalDate today) {
        if (from == null) {
            return 0;
        }
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and closed_at >= ? and closed_at < ?", Double.class,
                accountId, start(from), start(today));
        return net == null ? 0 : net;
    }

    /** A risk file read once (they are versioned: a change is a new file); null when it cannot be read. */
    static FollowerRisk risk(String file) {
        if (file == null) {
            return null;
        }
        FollowerRisk cached = RISKS.get(file);
        if (cached != null) {
            return cached;
        }
        try {
            FollowerRisk r = FollowerRisk.load(java.nio.file.Path.of(file));
            RISKS.put(file, r);
            return r;
        } catch (RuntimeException e) {
            return null;                    // a test account, a moved file: the limit is not known here; the turn reads it
        }
    }

    /**
     * The start of an IST day as an instant: a range on {@code closed_at} itself, so the V83 index (account, closed_at)
     * serves it (a filter on the IST date computed from it cannot); the same days (IST has no daylight saving).
     */
    static Timestamp start(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(IST).toInstant());
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
