package com.autotrade.exec.app;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.execution.ExecutionLoop;
import com.autotrade.execution.KillSwitches;

/**
 * The multi-user execution API (live plan sections 2a and 4), every call scoped to the caller's tenants:
 * <ul>
 *   <li>{@code GET /api/execution/accounts}: the caller's accounts with this worker's last turn of each;</li>
 *   <li>{@code GET /api/execution/kill-switches}, {@code POST} (engage), {@code POST .../{id}/release};</li>
 *   <li>{@code POST /api/execution/accounts/{id}/flatten} with {@code {"confirm": "FLATTEN", "reason": ...}} and
 *       {@code POST /api/execution/flatten-all} with {@code {"confirm": "FLATTEN ALL"}}: kill switch, then every open
 *       position exited (broker stops off first);</li>
 *   <li>{@code GET /api/execution/audit?account=}: the audit log.</li>
 * </ul>
 * Stopping trouble (engage a kill switch, flatten, exit one position) is open to SUPPORT in a member's workspace without
 * a grant ({@link Access.User#emergency}); releasing a switch, booking a hand exit and setting a session are not.
 */
@RestController
class AccountsController {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AccountsController.class);

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final Access access;
    private final AccountStore accounts;
    private final KillSwitches kills;
    private final ExecutionService service;
    private final JdbcTemplate jdbc;
    private final com.autotrade.execution.TradingDay tradingDay;

    AccountsController(Access access, DataSource dataSource, ExecutionService service) {
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.kills = new KillSwitches(dataSource);
        this.service = service;
        this.jdbc = new JdbcTemplate(dataSource);
        this.tradingDay = new com.autotrade.execution.TradingDay(dataSource);
    }

    /**
     * One account. {@code paperOf}: the real account this one is the paper twin of (null otherwise), so the page can
     * show a twin under its account. {@code today}: the account's own book for today (IST), see {@link DayBook}
     * (Accounts page layout, user 9 Nov 2026).
     */
    record AccountView(long id, long tenantId, String name, String broker, String mode, String role, boolean enabled,
                       double allocatedCapital, String riskFile, String connection, ExecutionLoop.AccountStatus lastTurn,
                       Long paperOf, DayBook today, String mirrorOf, String dayRole, Canary canary) {
    }

    /**
     * The latest canary of a real account (user 23 Nov 2026: My accounts showed LIVE-ELIGIBLE and LOGGED IN on an account
     * whose three canaries had failed): PASS, FAIL or REFUSED, when (IST), and its message. Null when none ran.
     */
    record Canary(String result, String at, String message) {
    }

    /**
     * A DAILY_SWITCH workspace's real account today (user 23 Nov 2026): LIVE (it takes the entries, real orders), PAPER
     * (today's broker on a PAPER day, or LIVE without a valid session: its paper twin takes them), OTHER (another account
     * is today's broker) or OFF (no trading today). Null for twins, paper accounts and other workspaces.
     */
    private String dayRole(BrokerAccount a) {
        if (a.brokerType() == com.autotrade.account.BrokerType.PAPER || !tradingDay.dailySwitch(a.tenantId())) {
            return null;
        }
        com.autotrade.execution.TradingDay.State now = tradingDay.stateNow(a.tenantId());
        if (now.brokerAccountId() == null) {
            return "OFF";
        }
        if (!Long.valueOf(a.id()).equals(now.brokerAccountId())) {
            return "OTHER";
        }
        return Long.valueOf(a.id()).equals(tradingDay.entryTargetNow(a.tenantId())) ? "LIVE" : "PAPER";
    }

    private Canary canary(BrokerAccount a) {
        if (a.brokerType() == com.autotrade.account.BrokerType.PAPER) {
            return null;
        }
        return jdbc.query("select coalesce(detail ->> 'result', '?') result, to_char(at at time zone 'Asia/Kolkata', "
                + "'DD Mon HH24:MI') at, coalesce(detail ->> 'message', '') message from exec.audit_log l where "
                // fix 1 Dec 2026: the row's timestamp, not the select list's "DD Mon" text (as text "29 Nov" > "01 Dec")
                + "l.broker_account_id = ? and l.action = 'CANARY_RESULT' order by l.at desc, l.id desc limit 1",
                (rs, i) -> new Canary(rs.getString(1), rs.getString(2), rs.getString(3)), a.id()).stream().findFirst()
                .orElse(null);
    }

    /**
     * Positions closed today (net after charges, count) and open now; the {@code live*} figures are the part entered
     * with a LIVE intent (real money). Split by the intent, not by the account's mode now: an account switched back
     * to PAPER after a LIVE morning still shows that morning as LIVE (code review 9 Nov 2026).
     */
    record DayBook(double net, int trades, int open, double liveNet, int liveTrades, int liveOpen) {
        static final DayBook NONE = new DayBook(0, 0, 0, 0, 0, 0);
    }
    @GetMapping("/api/execution/accounts")
    List<AccountView> accounts(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        Map<Long, ExecutionLoop.AccountStatus> turns = new LinkedHashMap<>();
        service.status().forEach(s -> turns.put(s.accountId(), s));
        List<AccountView> out = new ArrayList<>();
        LocalDate today = LocalDate.now(IST);
        for (long tenant : user.tenants()) {
            Map<Long, String> connections = accounts.connectionStatuses(tenant);
            Map<Long, DayBook> books = dayBooks(tenant, today);
            // V49 mirror accounts: the engine account whose trades they show (the UI labels them and drops stop controls)
            Map<Long, String> mirrors = new LinkedHashMap<>();
            jdbc.query("select id, mirror_of from acct.broker_account where tenant_id = ? and mirror_of is not null",
                    rs -> { mirrors.put(rs.getLong(1), rs.getString(2)); }, tenant);
            for (BrokerAccount a : accounts.ofTenant(tenant)) {
                out.add(new AccountView(a.id(), a.tenantId(), a.displayName(), a.brokerType().name(), a.tradeMode().name(),
                        a.role().name(), a.enabled(), a.allocatedCapital(), a.riskFile(), connections.get(a.id()),
                        turns.get(a.id()), a.paperOf(), books.getOrDefault(a.id(), DayBook.NONE), mirrors.get(a.id()),
                        dayRole(a), canary(a)));
            }
        }
        return out;
    }

    /** Today's book of every account of {@code tenant} with a position open now or closed today, in one query. */
    private Map<Long, DayBook> dayBooks(long tenant, LocalDate day) {
        Map<Long, DayBook> books = new LinkedHashMap<>();
        java.sql.Timestamp from = java.sql.Timestamp.from(day.atStartOfDay(IST).toInstant());
        jdbc.query("select p.broker_account_id id, i.execution_mode = 'LIVE' live, "
                + "coalesce(sum(p.realised_gross - coalesce(p.charges, 0)) filter (where p.status = 'CLOSED'), 0)::float8 net, "
                + "count(*) filter (where p.status = 'CLOSED') trades, count(*) filter (where p.status <> 'CLOSED') open "
                + "from exec.position p join exec.trade_intent i on i.id = p.entry_trade_intent_id "
                + "where p.tenant_id = ? and (p.status <> 'CLOSED' or p.closed_at >= ?) group by 1, 2", rs -> {
                    long id = rs.getLong("id");
                    boolean live = rs.getBoolean("live");
                    double net = rs.getDouble("net");
                    int trades = rs.getInt("trades"), open = rs.getInt("open");
                    DayBook b = books.getOrDefault(id, DayBook.NONE);
                    books.put(id, new DayBook(cents(b.net() + net), b.trades() + trades, b.open() + open,
                            live ? cents(b.liveNet() + net) : b.liveNet(), b.liveTrades() + (live ? trades : 0),
                            b.liveOpen() + (live ? open : 0)));
                }, tenant, from);
        // a mirror account (V49) shows the mirrored engine account's closed trades of the day, never its own (it takes
        // none); its open positions live in the running session only (the UI shows them from /api/status)
        for (java.util.Map<String, Object> m : jdbc.queryForList("select id, mirror_of from acct.broker_account where "
                + "tenant_id = ? and mirror_of is not null", tenant)) {
            java.util.Map<String, Object> r = jdbc.queryForMap("select coalesce(sum(realised_gross - coalesce(charges, 0)) "
                    + "filter (where status = 'CLOSED'), 0)::float8 net, count(*) filter (where status = 'CLOSED') trades, "
                    + "0 open from " + Mirrors.SOURCE + " m where closed_at >= ?", ((Number) m.get("id")).longValue(), from);
            books.put(((Number) m.get("id")).longValue(), new DayBook(cents(((Number) r.get("net")).doubleValue()),
                    ((Number) r.get("trades")).intValue(), ((Number) r.get("open")).intValue(), 0, 0, 0));
        }
        return books;
    }

    private static double cents(double v) {
        return Math.round(v * 100) / 100.0;
    }

    record Session(String status) {
    }

    /**
     * The account's broker session after the day's login (ACTIVE: entries resume, waiting exits go out, stops are
     * verified) or taken down (DISCONNECTED). The Kite request-token exchange itself is L3 (Secret Manager); until then
     * the owner logs in and marks the session here.
     */
    @PostMapping("/api/execution/accounts/{id}/session")
    Map<String, Object> session(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                @PathVariable long id, @RequestBody Session body) {
        Access.User user = access.user(subject);
        BrokerAccount a = own(user, id, false);
        String status = body.status() == null ? "" : body.status();
        Access.require(status.equals("ACTIVE") || status.equals("DISCONNECTED"), "status: ACTIVE or DISCONNECTED");
        Integer linked = jdbc.queryForObject("select count(*) from acct.broker_account where id = ? and credential_profile_id "
                + "is not null", Integer.class, a.id());
        Access.require(!"ACTIVE".equals(status) || linked == null || linked == 0,
                a.displayName() + " is linked to a Kite app: log in with Kite (its session is set by the login, not by hand)");
        accounts.setConnectionStatus(a.id(), status);
        kills.audit(a, user.subject(), "SESSION_" + status, Map.of());
        if (status.equals("DISCONNECTED")) {
            new com.autotrade.execution.TradingDay(jdbc.getDataSource()).sessionLost(a, user.subject());
        }
        return Map.of("account", a.displayName(), "connection", status);
    }

    @GetMapping("/api/execution/kill-switches")
    List<KillSwitches.Switch> switches(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        if (user.admin()) {
            return kills.list(null);
        }
        return kills.list(null).stream().filter(s -> s.tenantId() == null ? s.scope().equals("GLOBAL_LIVE")
                || s.scope().equals("INSTRUMENT") : user.sees(s.tenantId())).toList();
    }

    /**
     * For STRATEGY and INSTRUMENT: {@code tenantId}, which tenant's accounts (needed when the caller may act for several),
     * or {@code allTenants}, one switch for each tenant they may act for (the owner stopping a strategy for the family).
     */
    record Engage(String scope, Long accountId, String strategyId, String instrumentKey, String reason, Long tenantId,
                  Boolean allTenants) {
    }

    @PostMapping("/api/execution/kill-switches")
    Map<String, Object> engage(@RequestHeader(value = Access.HEADER, required = false) String subject,
                               @RequestBody Engage e) {
        Access.User user = access.user(subject);
        if (e.reason() == null || e.reason().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "a reason is required");
        }
        String scope = e.scope() == null ? "" : e.scope();
        if (Boolean.TRUE.equals(e.allTenants()) && (scope.equals("STRATEGY") || scope.equals("INSTRUMENT"))) {
            List<Long> tenants = user.tenants().stream().filter(user::emergency).toList();
            Access.require(!tenants.isEmpty(), "no tenant you may act for");
            List<Long> ids = new ArrayList<>();
            for (long tenant : tenants) {
                ids.add(kills.engage(tenant, scope, null, scope.equals("STRATEGY") ? e.strategyId() : null,
                        scope.equals("INSTRUMENT") ? e.instrumentKey() : null, e.reason(), user.subject()));
            }
            return Map.of("id", ids.getFirst(), "ids", ids);
        }
        long id = switch (scope) {
            case "GLOBAL_LIVE" -> {
                Access.require(user.admin(), "GLOBAL_LIVE needs ADMIN");
                yield kills.engage(null, scope, null, null, null, e.reason(), user.subject());
            }
            case "TENANT" -> kills.engage(actingTenant(user, e.tenantId()), scope, null, null, null, e.reason(),
                    user.subject());           // a member's own switch: every account of theirs (V29)
            case "ACCOUNT" -> {
                BrokerAccount a = own(user, e.accountId(), true);
                yield kills.engage(a.tenantId(), scope, a.id(), null, null, e.reason(), user.subject());
            }
            case "STRATEGY" -> kills.engage(actingTenant(user, e.tenantId()), scope, null, e.strategyId(), null, e.reason(),
                    user.subject());
            case "INSTRUMENT" -> kills.engage(actingTenant(user, e.tenantId()), scope, null, null, e.instrumentKey(), e.reason(),
                    user.subject());
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "scope: GLOBAL_LIVE, TENANT, ACCOUNT, "
                    + "STRATEGY or INSTRUMENT");
        };
        return Map.of("id", id);
    }

    @PostMapping("/api/execution/kill-switches/{id}/release")
    Map<String, Object> release(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                @PathVariable long id) {
        Access.User user = access.user(subject);
        KillSwitches.Switch s = kills.list(null).stream().filter(x -> x.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no engaged switch " + id));
        Access.require(s.tenantId() == null ? user.admin() : user.mayAct(s.tenantId()), "not yours to release");
        return Map.of("released", kills.release(id, s.tenantId(), user.subject()));
    }

    record Flatten(String confirm, String reason) {
    }

    @PostMapping("/api/execution/accounts/{id}/flatten")
    Map<String, Object> flatten(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                @PathVariable long id, @RequestBody Flatten f) throws Exception {
        Access.User user = access.user(subject);
        Access.require("FLATTEN".equals(f.confirm()), "confirm with \"FLATTEN\"");
        BrokerAccount a = exitable(user, id);
        if (!user.byAdmin(a.tenantId())) {
            return Map.of("account", a.displayName(), "result", service.flatten(a.id(), user.subject(),
                    f.reason() == null ? "manual" : f.reason(), LocalDate.now(IST)));
        }
        // admin exit desk (user 20 Nov 2026): the platform admin on someone else's account says why, it is audited as
        // theirs (by_admin, consent) and the members are told
        String reason = AdminExits.requireReason(f.reason());
        List<String> result = service.flatten(a.id(), user.subject(), reason, LocalDate.now(IST),
                adminExits == null ? Map.of("by_admin", true, "admin_reason", reason) : adminExits.audit(user, a, reason));
        if (adminExits != null) {
            adminExits.exited(a, user.subject(), reason, AdminExits.news(result, true));
        }
        return Map.of("account", a.displayName(), "result", result);
    }

    /**
     * {@code quantity}: whole lots to sell, the rest stays open (null: all); {@code key}: the click's own id, so a repeated
     * request (a double click, a retry after a timeout) returns the first one's result and sells nothing more.
     */
    record PositionExit(String confirm, Long quantity, String key, String reason) {
        PositionExit(String confirm, Long quantity, String key) {
            this(confirm, quantity, key, null);
        }
    }

    /** An exit already asked for with a key: its result (or the failure) for every repeat within {@link #EXIT_KEY_TTL}. */
    private record KeyedExit(java.time.Instant at, java.util.concurrent.CompletableFuture<Map<String, Object>> result) {
    }

    static final java.time.Duration EXIT_KEY_TTL = java.time.Duration.ofMinutes(15);

    /** Runs one position's exit (the worker's; tests give their own to see how the key answers each outcome). */
    interface ExitRunner {
        List<String> run(long accountId, long positionId, String actor, LocalDate day, Long quantity) throws Exception;
    }

    /** As {@link ExitRunner}, with who asked ({@code byAdmin}) and the audit detail (admin exit desk, 20 Nov 2026). */
    interface AuditedExitRunner {
        List<String> run(long accountId, long positionId, String actor, LocalDate day, Long quantity, boolean byAdmin,
                         Map<String, Object> audit) throws Exception;
    }

    /**
     * As {@link AuditedExitRunner}, with {@code onSent} told the moment the broker accepted the sell order (user 6 Dec 2026:
     * "the exit button should immediately trigger the broker exit"); a simulated exit never calls it.
     */
    interface AckedExitRunner {
        List<String> run(long accountId, long positionId, String actor, LocalDate day, Long quantity, boolean byAdmin,
                         Map<String, Object> audit, java.util.function.Consumer<String> onSent) throws Exception;
    }

    private AckedExitRunner exitRunner;

    /** Tests: the exit is run by {@code runner} instead of the worker. */
    AccountsController withExitRunner(ExitRunner runner) {
        this.exitRunner = (account, position, actor, day, quantity, byAdmin, audit, sent) -> runner.run(account, position,
                actor, day, quantity);
        return this;
    }

    /** Tests: as above, seeing who asked and the audit detail. */
    AccountsController withExitRunner(AuditedExitRunner runner) {
        this.exitRunner = (account, position, actor, day, quantity, byAdmin, audit, sent) -> runner.run(account, position,
                actor, day, quantity, byAdmin, audit);
        return this;
    }

    /** Tests: as above, telling the broker's acceptance of the sell. */
    AccountsController withExitRunner(AckedExitRunner runner) {
        this.exitRunner = runner;
        return this;
    }

    /**
     * How long an Exit click waits for the broker's acceptance of its sell (or the exit's end, whichever is first) before
     * it answers QUEUED: the exit then still runs and its result is read from {@link #exitStatus}.
     */
    static final java.time.Duration EXIT_ACK_WAIT = java.time.Duration.ofSeconds(30);

    /** An exit answered before its end (SENT or QUEUED): its state as it goes on (DONE, FAILED). */
    record ExitState(java.time.Instant at, long tenantId, String account, String state, List<String> result) {
    }

    private final Map<String, ExitState> exits = new java.util.concurrent.ConcurrentHashMap<>();

    /** The admin exits' reason, audit detail and member notices (null in tests that never exit as the admin). */
    private AdminExits adminExits;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void adminExits(AdminExits adminExits) {
        this.adminExits = adminExits;
    }

    /** Tests: the admin exits' helper (a recording one). */
    AccountsController withAdminExits(AdminExits adminExits) {
        this.adminExits = adminExits;
        return this;
    }
    private final Map<String, KeyedExit> exitsByKey = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * The trader's per-position Exit (7 Nov 2026): sells that one position now, or part of it (17 Nov 2026, whole lots),
     * the account keeps trading.
     */
    @PostMapping("/api/execution/accounts/{id}/positions/{positionId}/exit")
    Map<String, Object> exitPosition(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                     @PathVariable long id, @PathVariable long positionId, @RequestBody PositionExit e)
            throws Exception {
        Access.User user = access.user(subject);
        Access.require("EXIT".equals(e.confirm()), "confirm with \"EXIT\"");
        BrokerAccount a = exitable(user, id);
        if (e.quantity() != null && e.quantity() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "quantity must be above 0");
        }
        String mirror = Mirrors.of(jdbc, a.id());
        if (mirror != null) {
            // V49: a mirror holds none of its own; the positions it shows are the engine account's (admin exit desk)
            throw new ResponseStatusException(HttpStatus.CONFLICT, a.displayName() + " is a mirror of " + mirror
                    + ": it holds no positions of its own; exit at the source (" + mirror + ")");
        }
        // admin exit desk (user 20 Nov 2026): someone other than the workspace's own people gives a reason (server-side)
        String reason = user.byAdmin(a.tenantId()) ? AdminExits.requireReason(e.reason()) : null;
        if (e.key() == null || e.key().isBlank()) {
            return exitNow(a, positionId, user, e.quantity(), reason);
        }
        if (e.key().length() > 100) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "key: at most 100 characters");
        }
        java.time.Instant now = java.time.Instant.now();
        exitsByKey.values().removeIf(k -> k.at().isBefore(now.minus(EXIT_KEY_TTL)));
        String k = a.id() + ":" + positionId + ":" + e.key();
        KeyedExit mine = new KeyedExit(now, new java.util.concurrent.CompletableFuture<>());
        KeyedExit first = exitsByKey.putIfAbsent(k, mine);
        if (first != null) {
            try {
                Map<String, Object> earlier = new java.util.LinkedHashMap<>(first.result().get(2, java.util.concurrent.TimeUnit.MINUTES));
                earlier.put("repeat", true);                      // the same click again: nothing more was sold
                return earlier;
            } catch (java.util.concurrent.ExecutionException ex) {
                throw ex.getCause() instanceof ResponseStatusException r ? r
                        : new ResponseStatusException(HttpStatus.CONFLICT, "the first request of this exit failed ("
                                + ex.getCause().getMessage() + "): it may have sold; check the position before trying again");
            } catch (java.util.concurrent.TimeoutException | InterruptedException ex) {
                if (ex instanceof InterruptedException) {
                    Thread.currentThread().interrupt();
                }
                // review 17 Nov 2026: was a raw 500 while the first sale may still be running
                throw new ResponseStatusException(HttpStatus.CONFLICT, "the first request of this exit is still running: "
                        + "check the position before trying again (nothing more is sold for this click)");
            }
        }
        try {
            Map<String, Object> result = exitNow(a, positionId, user, e.quantity(), reason);
            mine.result().complete(result);
            return result;
        } catch (ResponseStatusException ex) {
            if (ex.getStatusCode().is4xxClientError()) {
                // review 17 Nov 2026: a refusal sold nothing; a retry with the same key (the sheet still open) runs again
                exitsByKey.remove(k, mine);
            }
            mine.result().completeExceptionally(ex);
            throw ex;
        } catch (Exception ex) {
            mine.result().completeExceptionally(ex);           // the outcome is unknown: this key stays answered
            throw ex;
        }
    }

    /**
     * Runs one exit and answers at the first of (user 6 Dec 2026: "the exit button should immediately trigger the broker
     * exit ... still very slow on the exit"): the exit's end (a paper fill, a refusal, nothing to sell: answered as before,
     * state DONE); the broker's acceptance of the sell order (state SENT: the button shows it at once, the fill follows in
     * {@code GET /api/execution/exits/{exitId}} and the positions); {@link #EXIT_ACK_WAIT} (state QUEUED: the sell is not at
     * the broker yet; since 7 Dec 2026 an exit no longer waits for the account's lane, only for its own position's current
     * step and the broker's retries; never sent twice). The exit itself runs to its end either way.
     */
    private Map<String, Object> exitNow(BrokerAccount a, long positionId, Access.User user, Long quantity, String reason)
            throws Exception {
        boolean byAdmin = user.byAdmin(a.tenantId());
        Map<String, Object> audit = byAdmin && adminExits != null ? adminExits.audit(user, a, reason)
                : new LinkedHashMap<>(Map.of("by_admin", byAdmin));
        AckedExitRunner runner = exitRunner != null ? exitRunner : service::exitPosition;
        long asked = System.nanoTime();
        java.util.concurrent.CompletableFuture<String> sent = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<List<String>> done = new java.util.concurrent.CompletableFuture<>();
        String subject = user.subject();
        LocalDate day = LocalDate.now(IST);
        Thread.ofVirtual().name("exit-" + a.id() + "-" + positionId).start(() -> {
            try {
                done.complete(runner.run(a.id(), positionId, subject, day, quantity, byAdmin, audit, sent::complete));
            } catch (Throwable t) {
                done.completeExceptionally(t);
            }
        });
        try {
            java.util.concurrent.CompletableFuture.anyOf(sent, done).get(EXIT_ACK_WAIT.toMillis(),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException | java.util.concurrent.ExecutionException ex) {
            // a timeout is answered QUEUED below; a failure is read from done
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        if (done.isDone()) {
            List<String> result;
            try {
                result = done.join();
            } catch (java.util.concurrent.CompletionException ex) {
                Throwable cause = ex.getCause();
                if (cause instanceof IllegalArgumentException iae) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, iae.getMessage());
                }
                throw cause instanceof Exception e ? e : ex;
            }
            notifyMembers(a, subject, reason, byAdmin, result);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("account", a.displayName());
            out.put("result", result);
            out.put("state", "DONE");
            out.put("tookMs", (System.nanoTime() - asked) / 1_000_000);
            return out;
        }
        String exitId = java.util.UUID.randomUUID().toString();
        boolean acked = sent.isDone();
        List<String> first = acked ? List.of(sent.join()) : List.of("queued: " + a.displayName() + "'s sell is not at the "
                + "broker yet (the position's current step, or the broker not answering: it is tried again); nothing is sent "
                + "twice: check the position before doing anything else");
        java.time.Instant now = java.time.Instant.now();
        exits.values().removeIf(x -> x.at().isBefore(now.minus(EXIT_KEY_TTL)));
        exits.put(exitId, new ExitState(now, a.tenantId(), a.displayName(), acked ? "SENT" : "QUEUED", first));
        if (!acked) {
            sent.thenAccept(line -> exits.computeIfPresent(exitId, (k, x) -> "QUEUED".equals(x.state())
                    ? new ExitState(x.at(), x.tenantId(), x.account(), "SENT", List.of(line)) : x));
        }
        done.whenComplete((result, failure) -> {
            if (failure == null) {
                exits.computeIfPresent(exitId, (k, x) -> new ExitState(x.at(), x.tenantId(), x.account(), "DONE", result));
                try {
                    notifyMembers(a, subject, reason, byAdmin, result);
                } catch (RuntimeException e) {
                    log.warn("exit {} of account {}: members not told ({})", exitId, a.id(), e.getMessage());
                }
            } else {
                Throwable cause = failure instanceof java.util.concurrent.CompletionException c && c.getCause() != null
                        ? c.getCause() : failure;
                log.error("exit {} of position {} (account {}) failed after it was {}", exitId, positionId, a.id(),
                        acked ? "sent" : "queued", cause);
                exits.computeIfPresent(exitId, (k, x) -> new ExitState(x.at(), x.tenantId(), x.account(), "FAILED",
                        List.of("the exit failed after it was " + (acked ? "sent" : "queued") + " (" + cause.getMessage()
                                + "): it may have sold; check the position before trying again")));
            }
        });
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("account", a.displayName());
        out.put("result", first);
        out.put("state", acked ? "SENT" : "QUEUED");
        out.put("exitId", exitId);
        out.put("tookMs", (System.nanoTime() - asked) / 1_000_000);
        return out;
    }

    /**
     * Telegram + push to the members (decision 3), only of what it sold or may have (second review 20 Nov 2026: a position
     * closed by its strategy first, "position 7 is not open", is not an exit by the admin).
     */
    private void notifyMembers(BrokerAccount a, String subject, String reason, boolean byAdmin, List<String> result) {
        List<String> news = AdminExits.news(result, false);
        if (byAdmin && adminExits != null && !news.isEmpty()) {
            adminExits.exited(a, subject, reason, news);
        }
    }

    /**
     * An Exit answered SENT or QUEUED (user 6 Dec 2026): its state now (SENT, QUEUED, DONE with what sold, FAILED), for
     * {@link #EXIT_KEY_TTL}. Read-only; the caller must see the account's workspace.
     */
    @GetMapping("/api/execution/exits/{exitId}")
    Map<String, Object> exitState(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                  @PathVariable String exitId) {
        Access.User user = access.user(subject);
        ExitState x = exits.get(exitId);
        if (x == null || !(user.sees(x.tenantId()) || user.admin())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such exit (answers are kept 15 minutes)");
        }
        return Map.of("exitId", exitId, "account", x.account(), "state", x.state(), "result", x.result());
    }

    /** {@code at}: ISO local date-time in IST (e.g. 2026-11-06T09:57:30); {@code unchecked}: book without a broker read. */
    record HandExit(Double price, String at, Boolean unchecked) {
    }

    /**
     * Book a hand exit (7 Nov 2026): a position the trader sold outside the app closes in our record as MANUAL at the
     * price and time they enter ({@link com.autotrade.execution.ManualExit} says when it is refused).
     */
    @PostMapping("/api/execution/accounts/{id}/positions/{positionId}/hand-exit")
    Map<String, Object> handExit(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                 @PathVariable long id, @PathVariable long positionId, @RequestBody HandExit h) throws Exception {
        Access.User user = access.user(subject);
        BrokerAccount a = own(user, id, false);
        if (h.price() == null || h.at() == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "price and at are required");
        }
        java.time.Instant at;
        try {
            at = java.time.LocalDateTime.parse(h.at()).atZone(IST).toInstant();
        } catch (java.time.format.DateTimeParseException ex) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "at: a date-time like 2026-11-06T09:57:30");
        }
        try {
            return Map.of("account", a.displayName(), "result", service.bookManualExit(a.id(), positionId, h.price(), at,
                    user.subject(), Boolean.TRUE.equals(h.unchecked())));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage());
        }
    }

    /** Flattens one account for flatten-all (the worker's; tests give their own to see one account fail). */
    interface Flattener {
        List<String> flatten(long accountId, String actor, String reason, LocalDate day, Map<String, ?> audit)
                throws Exception;
    }

    private Flattener flattener;

    /** Tests: flatten-all's accounts flattened by {@code f} instead of the worker. */
    AccountsController withFlattener(Flattener f) {
        this.flattener = f;
        return this;
    }

    /**
     * Flatten every enabled trading account the caller may stop: for the platform admin every tenant's, a member of it
     * or not (admin exit desk, user 20 Nov 2026); never a mirror (V49: it holds nothing of its own) nor a view-only or
     * signal-source account (FOLLOWER_TRADE only, as before). Review 20 Nov 2026: the platform admin and SUPPORT give a
     * reason (400 without), passed to each account's audit and its members' message; one account that fails is reported
     * FAILED with why and the others are still flattened.
     */
    @PostMapping("/api/execution/flatten-all")
    Map<String, Object> flattenAll(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                   @RequestBody Flatten f) throws Exception {
        Access.User user = access.user(subject);
        Access.require("FLATTEN ALL".equals(f.confirm()), "confirm with \"FLATTEN ALL\"");
        boolean admins = user.admin() || user.roles().containsValue("SUPPORT");
        String reason = admins ? AdminExits.requireReason(f.reason())
                : f.reason() == null || f.reason().isBlank() ? "flatten all" : f.reason().trim();
        List<Long> tenants = user.admin()
                ? jdbc.queryForList("select id from acct.tenant order by id", Long.class) : user.tenants();
        java.util.Set<Long> mirrors = new java.util.HashSet<>(jdbc.queryForList("select id from acct.broker_account "
                + "where mirror_of is not null", Long.class));
        Flattener run = flattener != null ? flattener
                : (id, actor, why, day, audit) -> service.flatten(id, actor, why, day, audit);
        Map<String, Object> out = new LinkedHashMap<>();
        for (long tenant : tenants) {
            if (!user.mayExit(tenant)) {
                continue;
            }
            for (BrokerAccount a : accounts.ofTenant(tenant)) {
                if (!a.enabled() || !a.role().name().equals("FOLLOWER_TRADE") || mirrors.contains(a.id())) {
                    continue;
                }
                boolean byAdmin = user.byAdmin(tenant) && adminExits != null;
                try {
                    List<String> lines = run.flatten(a.id(), user.subject(), reason, LocalDate.now(IST),
                            byAdmin ? adminExits.audit(user, a, reason) : Map.of());
                    if (byAdmin) {
                        adminExits.exited(a, user.subject(), reason, AdminExits.news(lines, true));
                    }
                    out.put(a.displayName(), lines);
                } catch (Exception e) {
                    org.slf4j.LoggerFactory.getLogger(AccountsController.class).error("flatten all: {} failed",
                            a.displayName(), e);
                    out.put(a.displayName(), List.of("FAILED: " + e.getMessage()));
                }
            }
        }
        return out;
    }

    /**
     * What a VIEWER's history shows (11 Nov 2026): what happened to their own accounts, the settings they trade with and
     * the stops and exits on them. Not the workspace's members, logins, broker apps, keys or support access, and not the
     * engine's internals (late fills, retries, reconciliation): those are for the people who run the workspace.
     */
    static final List<String> VIEWER_ACTIONS = List.of("ACCOUNT_CREATED", "ACCOUNT_SETTINGS", "LIVE_ON", "LIVE_OFF",
            "LIVE_ELIGIBLE_ON", "LIVE_ELIGIBLE_OFF", "LIVE_STRATEGIES", "TODAYS_BROKER", "KILL_ACCOUNT", "KILL_RELEASED",
            "FLATTEN", "POSITION_EXIT", "MANUAL_EXIT", "EOD_SQUARE_OFF", "MODE_PAPER_SESSION_LOST", "MODE_PAPER_NEW_SESSION",
            "BROKER_SESSION_LOST", "NO_MARKET_DATA", "MODE_PAPER_NO_MARKET_DATA", "MODE_PAPER_CANARY_FAILED", "ENTRY_TO_PAPER_TWIN",
            "DESK_ORDER", "DESK_EXIT");                  // 23 Nov 2026: the owner's desk trades on the member's paper book

    /**
     * The audit log of the caller's tenants, newest first. Every role but VIEWER (an AUDITOR included) reads it whole; a
     * VIEWER reads {@link #VIEWER_ACTIONS} on accounts only, and who did it as "you", "admin" (a person) or "system" (the
     * engine), never a username (user, 11 Nov 2026: "is audit log required for Follower/Demo accounts?").
     */
    @GetMapping("/api/execution/audit")
    List<Map<String, Object>> audit(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                    @RequestParam(value = "account", required = false) Long accountId) {
        Access.User user = access.user(subject);
        if (accountId != null) {
            accounts.byId(accountId).filter(x -> user.sees(x.tenantId()))
                    .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no account " + accountId));
        }
        Long[] full = user.roles().entrySet().stream().filter(e -> !"VIEWER".equals(e.getValue())).map(Map.Entry::getKey)
                .toArray(Long[]::new);
        Long[] viewing = user.roles().entrySet().stream().filter(e -> "VIEWER".equals(e.getValue())).map(Map.Entry::getKey)
                .toArray(Long[]::new);
        return jdbc.queryForList("select l.id, l.tenant_id, l.broker_account_id, case when l.tenant_id = any(?) then l.actor "
                        + "when l.actor = ? then 'you' when exists (select 1 from acct.app_user u where u.external_subject = "
                        + "l.actor) then 'admin' else 'system' end actor, l.action, l.detail::text detail, l.at "
                        + "from exec.audit_log l where (l.tenant_id = any(?) or (l.tenant_id = any(?) and l.broker_account_id "
                        + "is not null and l.action = any(?))) and (?::bigint is null or l.broker_account_id = ?) "
                        + "order by l.id desc limit 200", full, user.subject(), full, viewing,
                VIEWER_ACTIONS.toArray(new String[0]), accountId, accountId);
    }

    /**
     * An account the caller may act on ({@code emergency}: or stop, as SUPPORT may without a grant); 404 when it is another
     * tenant's (its existence is not revealed).
     */
    private BrokerAccount own(Access.User user, Long accountId, boolean emergency) {
        if (accountId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "accountId is required");
        }
        BrokerAccount a = accounts.byId(accountId).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no account " + accountId));
        Access.require(emergency ? user.emergency(a.tenantId()) : user.mayAct(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant for this" : "read-only role for this account");
        return a;
    }

    /**
     * An account whose positions the caller may exit or flatten (admin exit desk, user 20 Nov 2026, decision 4): as
     * {@link #own} with stopping rights, and the platform admin in every tenant; 404 for anyone else's.
     */
    private BrokerAccount exitable(Access.User user, Long accountId) {
        if (accountId == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "accountId is required");
        }
        BrokerAccount a = accounts.byId(accountId).filter(x -> user.sees(x.tenantId()) || user.admin())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no account " + accountId));
        Access.require(user.mayExit(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant for this" : "read-only role for this account");
        return a;
    }

    /**
     * The tenant a STRATEGY or INSTRUMENT switch is for: the one asked for (the caller must be able to act for it), else
     * the caller's only such tenant (29 Oct 2026: an owner who is ADMIN of family members' tenants must say whose).
     */
    private static long actingTenant(Access.User user, Long requested) {
        if (requested != null) {
            Access.require(user.sees(requested) && user.emergency(requested), "no right to act for tenant " + requested);
            return requested;
        }
        List<Long> acting = user.tenants().stream().filter(user::emergency).toList();
        Access.require(!acting.isEmpty(), "no tenant you may act for");
        if (acting.size() > 1) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "you act for several tenants: give tenantId");
        }
        return acting.getFirst();
    }
}
