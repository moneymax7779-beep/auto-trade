package com.autotrade.account;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Small accounts trade from one pool (user 9 Dec 2026: "move My Upstox to v32 too, which ever having the capital 1 lac or
 * less should use the same"). A real broker follower account (not a paper book, not a paper twin) with a capital of
 * Rs 1 L or less is put on follower-risk v32, whose pool puts the full capital on the first signal of any of its
 * strategies, its broker stop fitted to the day's loss room. Applied when such an account is created and at every save
 * of its settings (the Accounts page and the trader's day plan); V77 / V78 moved the accounts that existed. Only an
 * older follower-risk file is replaced (vN, N &lt; 32): a later file, or a file of another kind, is left as chosen. An
 * account raised above Rs 1 L stays on v32, which trades as v31 above it (the pool is off).
 */
public final class SmallAccounts {

    /** The capital at or under which an account trades from one pool (v32's pool.at_most_equity). */
    public static final double AT_MOST_CAPITAL = 100_000;
    /** The first follower-risk version with the small-account pool. */
    public static final int POOL_VERSION = 32;

    private static final Pattern FOLLOWER_RISK = Pattern.compile("^(.*)follower-risk\\.v(\\d+)\\.yaml$");

    private SmallAccounts() {
    }

    /**
     * The risk file a real broker account of this capital should be on: {@code current} with its file name replaced by
     * follower-risk.v32.yaml (same folder) when the account is a small one on an older follower-risk file; else
     * {@code current} itself.
     */
    public static String riskFile(String current, double capital, BrokerType broker) {
        if (current == null || broker == null || broker == BrokerType.PAPER || !(capital > 0) || capital > AT_MOST_CAPITAL) {
            return current;
        }
        Matcher m = FOLLOWER_RISK.matcher(current);
        if (!m.matches() || Integer.parseInt(m.group(2)) >= POOL_VERSION) {
            return current;
        }
        return m.group(1) + "follower-risk.v" + POOL_VERSION + ".yaml";
    }
}
