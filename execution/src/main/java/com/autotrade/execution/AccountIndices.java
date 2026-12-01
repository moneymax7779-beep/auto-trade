package com.autotrade.execution;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Which indices an account trades (V65 {@code acct.broker_account.underlyings}; user 1 Dec 2026: "as a trader/owner I
 * should be able to select which NIFTY/SENSEX/BANKNIFTY to be traded"). Null: every index the live set trades. The
 * follower refuses a strategy's entry or add on another index ({@link FollowerSimulator}, INDEX_OFF); exits always run.
 */
public final class AccountIndices {

    /** The indices an account may choose from. */
    public static final List<String> ALL = List.of("NIFTY", "SENSEX", "BANKNIFTY");

    private final JdbcTemplate jdbc;

    public AccountIndices(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    /** The account's chosen indices, sorted; null when it has made no choice (every index the set trades). */
    public List<String> chosen(long accountId) {
        List<List<String>> rows = jdbc.query("select underlyings from acct.broker_account where id = ?", (rs, i) -> {
            java.sql.Array a = rs.getArray(1);
            if (a == null) {
                return null;
            }
            List<String> out = new ArrayList<>();
            for (Object o : (Object[]) a.getArray()) {
                out.add(String.valueOf(o));
            }
            return List.copyOf(new TreeSet<>(out));
        }, accountId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** True when the account takes new entries on {@code underlying}. */
    public boolean trades(long accountId, String underlying) {
        List<String> chosen = chosen(accountId);
        return chosen == null || chosen.contains(underlying);
    }

    /**
     * The indices the live set's signals came on in the last 10 days (what an account can actually get), sorted;
     * NIFTY and SENSEX on 1 Dec 2026 (BANKNIFTY is recorded, not traded: A-483).
     */
    public List<String> setIndices() {
        return List.copyOf(new TreeSet<>(jdbc.queryForList("select distinct underlying from exec.signal_decision where "
                + "session_date > current_date - 10", String.class)));
    }

    /** A choice checked: at least one index, each one of {@link #ALL}; returned sorted and without repeats. */
    public static List<String> validate(java.util.Collection<String> wanted) {
        Set<String> out = new TreeSet<>();
        if (wanted != null) {
            for (String s : wanted) {
                if (s != null && !s.isBlank()) {
                    String u = s.trim().toUpperCase(java.util.Locale.ROOT);
                    if (!ALL.contains(u)) {
                        throw new IllegalArgumentException("index: NIFTY, SENSEX or BANKNIFTY, not " + s);
                    }
                    out.add(u);
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException("choose at least one index");
        }
        return List.copyOf(out);
    }
}
