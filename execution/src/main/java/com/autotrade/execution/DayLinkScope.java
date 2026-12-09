package com.autotrade.execution;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * What a session started from a Telegram day link may reach (plan docs/plans/2026-11-30-trader-day-link-plan.md, P1a):
 * who they are, today's plan, the broker logins, the Today page's broker choice and PAPER / LIVE switch (LIVE is checked
 * further by the workers), the ways to stop trouble (kill switch, flatten, exit) and the trader's manual BUY / EXIT (user
 * 9 Dec 2026). Everything else (account settings,
 * broker apps and keys, members, research, every other page's data) needs a full sign-in. One list for both apps: the
 * UI's server refuses outside it, and the execution workers refuse again (a request naming a link session).
 */
public final class DayLinkScope {

    private record Rule(String method, Pattern path) {
    }

    private static final String N = "[0-9]+";

    private static final List<Rule> RULES = List.of(
            rule("GET", "/api/me"),
            rule("*", "/api/presence"),
            rule("POST", "/api/client-errors"),
            rule("GET", "/api/execution/day"),
            rule("POST", "/api/execution/accounts/" + N + "/day-plan"),
            rule("GET", "/api/execution/accounts/" + N + "/kite/login"),
            rule("GET", "/api/execution/kite/callback"),
            rule("GET", "/api/execution/accounts/" + N + "/upstox/login"),
            rule("GET", "/api/execution/upstox/callback"),
            rule("POST", "/api/execution/accounts/" + N + "/kotak/login"),
            rule("POST", "/api/execution/accounts/" + N + "/groww/login"),
            rule("GET", "/api/execution/workspaces/" + N + "/today"),
            rule("POST", "/api/execution/workspaces/" + N + "/today/broker"),
            rule("POST", "/api/execution/workspaces/" + N + "/today/mode"),
            rule("GET", "/api/execution/accounts"),
            rule("GET", "/api/execution/kill-switches"),
            rule("POST", "/api/execution/kill-switches"),
            rule("POST", "/api/execution/accounts/" + N + "/flatten"),
            rule("POST", "/api/execution/accounts/" + N + "/positions/" + N + "/exit"),
            rule("POST", "/api/execution/day-links/revoke"),
            // user 9 Dec 2026: "manual trading is always allowed by any trader account": the manual BUY / EXIT (a role
            // that may act on the account, checked by ManualTradeController; the account's own risk checks apply)
            rule("GET", "/api/execution/manual/accounts"),
            rule("GET", "/api/execution/accounts/" + N + "/manual"),
            rule("GET", "/api/execution/accounts/" + N + "/manual/quote"),
            rule("GET", "/api/execution/accounts/" + N + "/manual/auto-quote"),
            rule("POST", "/api/execution/accounts/" + N + "/manual/buy"),
            rule("POST", "/api/execution/accounts/" + N + "/manual/exit"));

    private DayLinkScope() {
    }

    private static Rule rule(String method, String path) {
        return new Rule(method, Pattern.compile(path));
    }

    /** True when a link session may make this request ({@code path} without the query). */
    public static boolean allowed(String method, String path) {
        if (method == null || path == null || path.contains("..") || path.contains("%")) {
            return false;
        }
        String m = method.toUpperCase(Locale.ROOT);
        String p = path.length() > 1 && path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        for (Rule r : RULES) {
            if ((r.method().equals("*") || r.method().equals(m)) && r.path().matcher(p).matches()) {
                return true;
            }
        }
        return false;
    }

    /** An API path (what the list governs); a page or a static file is not one. */
    public static boolean api(String path) {
        return path != null && (path.startsWith("/api/") || path.equals("/api") || path.startsWith("/actuator"));
    }
}
