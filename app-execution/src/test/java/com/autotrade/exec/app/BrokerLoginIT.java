package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * A member's broker apps and the daily logins of Upstox, Kotak Neo and Groww against stand-ins for their APIs: the keys
 * are write-only (owner-only files, never in an answer), each login must be the pinned client, a code or state is used
 * once, a TOTP/MPIN only passes through, a base URL that is not Kotak's is never trusted, Groww's checksum, and a logout
 * sends a LIVE day back to PAPER.
 */
@Testcontainers(disabledWithoutDocker = true)
class BrokerLoginIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");

    @TempDir
    static Path dir;

    private static PostgreSQLContainer postgres;
    private static HikariDataSourceHolder db;
    private static JdbcTemplate jdbc;
    private static HttpServer broker;
    private static final Map<String, String> seen = new ConcurrentHashMap<>();
    private static volatile String kotakBase;                  // what tradeApiValidate returns as baseUrl
    private static volatile String upstoxUser = "7AB12C", kotakUcc = "KT1234", growwUcc = "924189";
    private static MembersController members;
    private static AccountAdminController admin;
    private static BrokerAppController apps;
    private static BrokerLoginController logins;
    private static UpstoxLogin upstox;
    private static WorkspaceController workspaces;
    private static AccountRemoval removal;
    private static WorkspaceRemoval workspaceRemoval;
    private static KiteLoginProperties kiteProps;
    private static BrokerLoginProperties brokerProps;
    private static SessionActivation activation;
    private static TransactionTemplate transactions;

    /** Keeps the pool for the class. */
    private record HikariDataSourceHolder(com.zaxxer.hikari.HikariDataSource ds) {
    }

    @BeforeAll
    static void start() throws IOException {
        postgres = new PostgreSQLContainer(TIMESCALE);
        postgres.start();
        com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        db = new HikariDataSourceHolder(new com.zaxxer.hikari.HikariDataSource(config));
        Flyway.configure().dataSource(db.ds()).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(db.ds());
        broker = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        broker.createContext("/", BrokerLoginIT::handle);
        broker.start();
        String base = "http://127.0.0.1:" + broker.getAddress().getPort();
        kotakBase = base;

        AccountStore accounts = new AccountStore(db.ds());
        long owner = accounts.ensureTenant("owner");
        long satya = accounts.ensureUser("satya", "satya");
        accounts.ensureMembership(owner, satya, "ADMIN");
        long signal = accounts.ensureSignalSourceAccount(owner, satya, "SIGNAL-1", 500_000, LocalDate.of(2026, 11, 1),
                "../config/risk/signal-source.v2.yaml");
        accounts.ensureCopyGroup(owner, "LIVE-SET", signal);

        Access access = new Access(db.ds());
        TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(db.ds()));
        KiteLoginProperties kite = new KiteLoginProperties(dir.resolve("secrets").toString(),
                dir.resolve("sessions").toString(), "https://app.example", null, null, "/nonexistent/bot.env");
        BrokerLoginProperties props = new BrokerLoginProperties(dir.resolve("store").toString(), base, base, base,
                "34.1.2.3");
        TelegramNotifier telegram = new TelegramNotifier(kite, db.ds());
        members = new MembersController(access, db.ds(), tx, new KeycloakAdmin(new KeycloakAdminProperties(null, null, null,
                null)), telegram);
        admin = new AccountAdminController(access, db.ds(), tx, new ExecutionProperties(null, "*", 1000, null, 0, "it", null),
                TestBrokers.live(db.ds()));
        apps = new BrokerAppController(access, db.ds(), tx, kite, props, TestBrokers.live(db.ds()));
        SessionActivation sessions = new SessionActivation(db.ds(), tx, kite, props);
        upstox = new UpstoxLogin(sessions, db.ds(), props);
        kiteProps = kite;
        brokerProps = props;
        activation = sessions;
        transactions = tx;
        logins = new BrokerLoginController(access, db.ds(), upstox, new KotakNeoLogin(sessions, props),
                new GrowwLogin(sessions, props), sessions);
        workspaces = new WorkspaceController(access, db.ds(), tx, telegram, TestBrokers.live(db.ds()));
        removal = new AccountRemoval(access, db.ds(), tx, sessions, telegram);
        workspaceRemoval = new WorkspaceRemoval(access, db.ds(), tx, removal, telegram);
    }

    @AfterAll
    static void stop() {
        broker.stop(0);
        db.ds().close();
        postgres.stop();
    }

    private static void handle(HttpExchange x) throws IOException {
        String path = x.getRequestURI().getPath();
        String body = new String(x.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        seen.put(path, body + " | " + x.getRequestHeaders().entrySet());
        switch (path) {
            case "/v2/login/authorization/token" -> reply(x, body.contains("code=good") && body.contains("client_secret=up-secret")
                    ? 200 : 400, body.contains("code=good") ? "{\"user_id\":\"" + upstoxUser + "\",\"access_token\":\"up-token\"}"
                    : "{\"status\":\"error\",\"errors\":[{\"error_code\":\"UDAPI100057\",\"message\":\"Invalid Auth code\"}]}");
            case "/v2/user/get-funds-and-margin" -> reply(x, 200, "{\"data\":{\"equity\":{\"available_margin\":125000.5}}}");
            case "/login/1.0/tradeApiLogin" -> reply(x, 200, body.contains("\"totp\":\"123456\"")
                    ? "{\"data\":{\"token\":\"view\",\"sid\":\"s1\",\"ucc\":\"" + kotakUcc + "\"}}"
                    : "{\"error\":[{\"code\":\"10\",\"message\":\"Invalid TOTP\"}]}");
            case "/login/1.0/tradeApiValidate" -> reply(x, 200, body.contains("\"mpin\":\"4321\"")
                    ? "{\"data\":{\"token\":\"trade\",\"sid\":\"s2\",\"ucc\":\"" + kotakUcc + "\",\"baseUrl\":\"" + kotakBase + "\"}}"
                    : "{\"error\":[{\"code\":\"11\",\"message\":\"Invalid MPIN\"}]}");
            case "/quick/user/limits" -> reply(x, 200, "{\"Net\":\"98000.25\",\"stat\":\"Ok\"}");
            case "/v1/token/api/access" -> {
                String ts = body.replaceAll(".*\"timestamp\":\"([0-9]+)\".*", "$1");
                boolean ok = body.contains("\"checksum\":\"" + GrowwLogin.checksum("gr-secret-xyz", ts) + "\"");
                reply(x, ok ? 200 : 400, ok ? "{\"token\":\"gr-token\",\"expiry\":\"2099-01-01T06:00:00\",\"isActive\":true}"
                        : "{\"status\":\"FAILURE\",\"error\":{\"displayMessage\":\"Key not approved\"}}");
            }
            case "/v1/user/detail" -> reply(x, 200, "{\"status\":\"SUCCESS\",\"payload\":{\"ucc\":\"" + growwUcc + "\"}}");
            case "/v1/margins/detail/user" -> reply(x, 200,
                    "{\"payload\":{\"fno_margin_details\":{\"option_buy_balance_available\":51000}}}");
            default -> reply(x, 404, "{}");
        }
    }

    private static void reply(HttpExchange x, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        x.sendResponseHeaders(status, bytes.length);
        x.getResponseBody().write(bytes);
        x.close();
    }

    private static int code(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private static long member(String username) {
        return (Long) members.add("satya", new MembersController.NewMember(username, null, "OWNER", null, "CHILD", null, null))
                .get("tenantId");
    }

    private static long account(String who, long tenant, String name, String brokerType, String clientId) {
        // one enabled account per broker client (V50): an earlier test's account on this client is history now
        jdbc.update("update acct.broker_account set enabled = false where upper(external_broker_user_id) = upper(?) "
                + "and broker_type = ?", clientId, brokerType);
        return ((Number) admin.create(who, new AccountAdminController.NewAccount(name, brokerType, null, clientId, null,
                200_000.0, "FIXED", null, null, List.of("ma-cross"), true, tenant)).get("id")).longValue();
    }

    private static long app(String who, long tenant, String brokerType, String name) {
        return ((Number) apps.create(who, tenant, new BrokerAppController.NewApp(brokerType, name)).get("id")).longValue();
    }

    @Test
    @SuppressWarnings("unchecked")
    void keysAreWriteOnlyAndAnAppIsTheWorkspacesOwn() throws Exception {
        long t = member("kavi");
        long id = app("kavi", t, "UPSTOX", "My Upstox");
        assertThat(code(() -> app("kavi", t, "UPSTOX", "My Upstox"))).as("names are unique").isEqualTo(400);
        assertThat(code(() -> app("kavi", t, "PAPER", "x1"))).isEqualTo(400);
        assertThat(code(() -> apps.keys("kavi", id, new BrokerAppController.Keys("short", "secret-12345", null))))
                .isEqualTo(400);
        assertThat(code(() -> apps.keys("kavi", id, new BrokerAppController.Keys("has space key", "secret-12345", null))))
                .isEqualTo(400);
        assertThat(code(() -> apps.keys("kavi", id, new BrokerAppController.Keys("same-value-1", "same-value-1", null))))
                .isEqualTo(400);
        apps.keys("kavi", id, new BrokerAppController.Keys("up-key-abcd", "up-secret", null));
        Map<String, Object> view = apps.apps("kavi", t);
        Map<String, Object> a = ((List<Map<String, Object>>) view.get("apps")).getFirst();
        assertThat(a).containsEntry("keysSet", true).containsEntry("key_hint", "...abcd").containsEntry("secret_set_by", "kavi")
                .containsEntry("redirect_uri", "https://app.example/api/execution/upstox/callback");
        assertThat(a.toString()).doesNotContain("up-key-abcd").doesNotContain("up-secret");
        assertThat(((Map<String, Object>) view.get("register")).get("ZERODHA").toString()).contains("34.1.2.3");
        Path file = dir.resolve("store").resolve("t" + t + "-p" + id + "-secret");
        assertThat(Files.readString(file)).isEqualTo("up-secret");
        assertThat(Files.getPosixFilePermissions(file)).containsExactlyInAnyOrder(PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where detail::text like '%up-secret%' "
                + "or detail::text like '%up-key-abcd%'", Integer.class)).isZero();
        // another workspace: not found; SUPPORT without a grant: refused
        long other = member("lata");
        assertThat(code(() -> apps.keys("lata", id, new BrokerAppController.Keys("x-key-1234", "x-secret-1", null))))
                .isEqualTo(404);
        assertThat(code(() -> apps.keys("satya", id, new BrokerAppController.Keys("x-key-1234", "x-secret-1", null))))
                .isEqualTo(403);
        // linking: the same workspace and broker, an active app, not while logged in
        long acc = account("kavi", t, "Upstox", "UPSTOX", "7AB12C");
        long kite = app("kavi", t, "ZERODHA", "My Kite");
        assertThat(code(() -> apps.link("kavi", acc, new BrokerAppController.Link(kite)))).isEqualTo(400);
        long lataApp = app("lata", other, "UPSTOX", "Lata Upstox");
        assertThat(code(() -> apps.link("kavi", acc, new BrokerAppController.Link(lataApp)))).isEqualTo(404);
        apps.link("kavi", acc, new BrokerAppController.Link(id));
        apps.status("kavi", id, new BrokerAppController.Status(false));
        assertThat(code(() -> apps.link("kavi", acc, new BrokerAppController.Link(id)))).isEqualTo(400);
        apps.status("kavi", id, new BrokerAppController.Status(true));
    }

    /** User, 7 Nov 2026: an app entered wrongly is renamed or deleted; deleting is refused while an account uses it. */
    @Test
    void anAppIsRenamedAndDeletedOnlyWhenNoAccountUsesIt() {
        long t = member("nila");
        long id = app("nila", t, "ZERODHA", "BH4567");
        app("nila", t, "ZERODHA", "Nila Kite");
        assertThat(code(() -> apps.rename("nila", id, new BrokerAppController.Rename("Nila Kite")))).as("names stay unique")
                .isEqualTo(400);
        assertThat(code(() -> apps.rename("nila", id, new BrokerAppController.Rename("x")))).isEqualTo(400);
        apps.rename("nila", id, new BrokerAppController.Rename("Nila Zerodha"));
        assertThat(jdbc.queryForObject("select name from acct.broker_credential_profile where id = ?", String.class, id))
                .isEqualTo("Nila Zerodha");
        apps.rename("nila", id, new BrokerAppController.Rename("Nila Zerodha"));
        member("oma");
        assertThat(code(() -> apps.rename("oma", id, new BrokerAppController.Rename("Mine")))).as("another workspace")
                .isEqualTo(404);
        assertThat(code(() -> apps.delete("oma", id))).isEqualTo(404);
        assertThat(code(() -> apps.delete("satya", id))).as("SUPPORT without a grant").isEqualTo(403);
        // in use: refused, nothing removed
        apps.keys("nila", id, new BrokerAppController.Keys("kite-key-nila", "kite-secret", null));
        long acc = account("nila", t, "Kite", "ZERODHA", "BH4567");
        apps.link("nila", acc, new BrokerAppController.Link(id));
        assertThat(code(() -> apps.delete("nila", id))).isEqualTo(409);
        Path key = dir.resolve("store").resolve("t" + t + "-p" + id + "-key");
        assertThat(key).exists();
        // logged in: its session was issued for the current key and is read only through an active app
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) values "
                + "(?, 'session-file:kite-' || ?::text || '.token', now(), now() + interval '6 hours', 'ACTIVE')", acc, acc);
        assertThat(code(() -> apps.keys("nila", id, new BrokerAppController.Keys("kite-key-new1", "kite-secret2", null))))
                .isEqualTo(409);
        assertThat(code(() -> apps.status("nila", id, new BrokerAppController.Status(false)))).isEqualTo(409);
        apps.rename("nila", id, new BrokerAppController.Rename("Nila Zerodha 2"));
        jdbc.update("update acct.broker_session set status = 'EXPIRED' where broker_account_id = ?", acc);
        apps.keys("nila", id, new BrokerAppController.Keys("kite-key-nila", "kite-secret", null));
        // free again: deleted with its stored keys, audited without a value
        long other = ((Number) jdbc.queryForObject("select id from acct.broker_credential_profile where tenant_id = ? and "
                + "name = 'Nila Kite'", Long.class, t)).longValue();
        apps.link("nila", acc, new BrokerAppController.Link(other));
        assertThat(apps.delete("nila", id)).containsEntry("deleted", true);
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_credential_profile where id = ?", Integer.class, id))
                .isZero();
        assertThat(key).doesNotExist();
        assertThat(dir.resolve("store").resolve("t" + t + "-p" + id + "-secret")).doesNotExist();
        assertThat(code(() -> apps.delete("nila", id))).isEqualTo(404);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where action in ('BROKER_APP_RENAMED', "
                + "'BROKER_APP_DELETED') and detail->>'app' = ?", Integer.class, String.valueOf(id))).isEqualTo(3);
        // an app set up on the server (env:/file: keys, autotrade kite-profile) is not renamed or deleted here
        long server = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, "
                + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', 'TENANT_SHARED', 'kite-server', 'env:KITE_API_KEY', "
                + "'file:kite-secret') returning id", Long.class, t);
        assertThat(code(() -> apps.rename("nila", server, new BrokerAppController.Rename("Other")))).isEqualTo(400);
        assertThat(code(() -> apps.delete("nila", server))).isEqualTo(400);
        assertThat(apps.apps("nila", t).get("apps").toString()).contains("managedHere=false");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where detail::text like '%kite-secret%' "
                + "or detail::text like '%kite-key-nila%'", Integer.class)).isZero();
    }

    /** User, 8 Nov 2026: an account added by mistake is removed with its twin; one that has history stays. */
    @Test
    void anUnusedAccountIsRemovedWithItsTwinAndAClientIsUsedOnce() {
        long t = member("ravi");
        long first = account("ravi", t, "Kotak", "KOTAK_NEO", "V502G");
        assertThat(code(() -> account("ravi", t, "Kotak Neo", "KOTAK_NEO", "V502G"))).as("same client twice").isEqualTo(400);
        long second = account("ravi", t, "Kotak Neo", "KOTAK_NEO", "V502H");
        assertThat(code(() -> admin.settings("ravi", second, new AccountAdminController.Settings(null, null, null, null, null,
                null, "v502g", null)))).as("a client id taken by another account").isEqualTo(400);
        long firstTwin = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, first);
        assertThat(jdbc.queryForObject("select default_broker_account_id from acct.tenant where id = ?", Long.class, t))
                .isEqualTo(first);
        // refused: the twin itself, another workspace (one click, no typed name: user 7 Dec 2026)
        assertThat(code(() -> removal.remove("ravi", firstTwin))).isEqualTo(400);
        member("sita");
        assertThat(code(() -> removal.remove("sita", first))).isEqualTo(404);
        assertThat(removal.check("ravi", first)).containsEntry("removable", true).containsEntry("how", "DELETE");
        // removed with its twin; the default broker moves on; the audit rows stay, marked
        assertThat(removal.remove("ravi", first)).containsEntry("removed", true).containsEntry("how", "DELETED");
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_account where id in (?, ?)", Integer.class, first,
                firstTwin)).isZero();
        assertThat(jdbc.queryForObject("select default_broker_account_id from acct.tenant where id = ?", Long.class, t))
                .isEqualTo(second);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where detail->>'removedAccountId' = ? and "
                + "detail->>'removedAccountName' = 'Kotak' and broker_account_id is null", Integer.class, String.valueOf(first)))
                .isPositive();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where action = 'ACCOUNT_REMOVED' and tenant_id = ?",
                Integer.class, t)).isEqualTo(1);
        // the client is free again
        account("ravi", t, "Kotak again", "KOTAK_NEO", "V502G");
        // an account that logged in keeps its record: detached, not deleted (7 Dec 2026)
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) values "
                + "(?, 'session-file:kotak-x.token', now() - interval '1 day', now() - interval '20 hours', 'EXPIRED')", second);
        assertThat(removal.check("ravi", second)).containsEntry("how", "DETACH");
        assertThat(removal.remove("ravi", second)).containsEntry("how", "DETACHED");
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_account where id = ? and removed_at is not null",
                Integer.class, second)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_session where broker_account_id = ?", Integer.class,
                second)).as("its session history stays").isEqualTo(1);
    }

    /**
     * User, 7 Dec 2026 ("delete the broker details so that some other trading account may or may not use it"): a broker
     * account that logged in and traded is removed by its trader in one click: refused while it holds a position, has a
     * pending order or is LIVE today; then its session, token file, app and client id go, it leaves today's choice, its
     * trades and P&amp;L stay readable, and another trader registers the same client.
     */
    @Test
    void aTradedAccountIsDetachedAndItsClientIsFreeForAnotherTrader() {
        upstoxUser = "NH4455";
        try {
            long t = member("divya");
            long app = app("divya", t, "UPSTOX", "Neha app");
            apps.keys("divya", app, new BrokerAppController.Keys("neha-key-123", "up-secret", null));
            long acc = account("divya", t, "Upstox BM", "UPSTOX", "NH4455");
            long kotak = account("divya", t, "Kotak", "KOTAK_NEO", "KT7788");
            long twin = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, acc);
            apps.link("divya", acc, new BrokerAppController.Link(app));
            Access.User neha = new Access(db.ds()).user("divya");
            String state = upstox.start(neha, acc).getQuery().replaceAll(".*state=", "");
            assertThat(upstox.callback("good", state, "divya").ok()).isTrue();
            Path token = dir.resolve("sessions").resolve("upstox-" + acc + ".token");
            assertThat(token).exists();
            workspaces.broker("divya", t, new WorkspaceController.Broker(acc));
            long omarTenant = member("farid");
            assertThat(code(() -> create("farid", omarTenant, "Upstox", "UPSTOX", "NH4455"))).as("the client is taken")
                    .isEqualTo(400);

            // a trade on its paper twin: open, then closed (history)
            long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, source, idempotency_key, status) "
                    + "values (?, 'MANUAL', 'n1', 'DONE') returning id", Long.class, t);
            long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                    + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, "
                    + "idempotency_key) values (?, ?, ?, 'PAPER', 'PAPER', 'ma-cross', 1, 'NIFTY', 'ENTER', 'CE', 'EXECUTED', "
                    + "'n1') returning id", Long.class, t, batch, twin);
            jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, "
                    + "underlying, option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, status) "
                    + "values (?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 77, 'NIFTY 23000 CE', 65, 100, now(), 'OPEN')", t, twin,
                    intent);
            assertThat(removal.check("divya", acc)).containsEntry("removable", false).containsEntry("how", "DETACH");
            assertThat(message(() -> removal.remove("divya", acc))).isEqualTo("409 Upstox BM cannot be removed now: 1 open "
                    + "position. Exit or cancel first.");
            assertThat(brokerRow(workspaces.today("divya", t), acc)).containsEntry("canRemove", true)
                    .extractingByKey("removeBlock").asString().contains("1 open position");
            jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, closed_at = now(), "
                    + "realised_gross = 1300, charges = 40 where entry_trade_intent_id = ?", intent);
            // a pending entry
            long pending = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                    + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, "
                    + "idempotency_key) values (?, ?, ?, 'PAPER', 'PAPER', 'ma-cross', 1, 'NIFTY', 'ENTER', 'PE', 'CREATED', "
                    + "'n2') returning id", Long.class, t, batch, twin);
            assertThat(message(() -> removal.remove("divya", acc))).contains("1 pending order");
            jdbc.update("update exec.trade_intent set state = 'SKIPPED' where id = ?", pending);
            // LIVE today
            jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason) values (?, ?, "
                    + "'LIVE', 'IT')", t, acc);
            assertThat(message(() -> removal.remove("divya", acc))).contains("LIVE today");
            jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason) values (?, ?, "
                    + "'PAPER', 'IT')", t, acc);

            // who: another workspace no, a TRADER whose account it is not no, the account's own TRADER and the admin yes
            assertThat(code(() -> removal.remove("farid", acc))).isEqualTo(404);
            AccountStore store = new AccountStore(db.ds());
            long tara = store.ensureUser("gauri", "gauri");
            store.ensureMembership(t, tara, "TRADER");
            assertThat(code(() -> removal.remove("gauri", acc))).isEqualTo(403);
            jdbc.update("update acct.broker_account set app_user_id = ? where id = ?", tara, kotak);
            assertThat(removal.check("gauri", kotak)).containsEntry("removable", true);
            // removed on a day that is Off (no broker chosen): fine (a null day's broker once threw here)
            jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason) values (?, null, "
                    + "'PAPER', 'IT')", t);
            jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) "
                    + "values (?, 'session-file:kotak-g.token', now() - interval '1 day', now() - interval '20 hours', "
                    + "'EXPIRED')", kotak);
            assertThat(removal.remove("gauri", kotak)).containsEntry("how", "DETACHED");
            workspaces.broker("divya", t, new WorkspaceController.Broker(acc));
            assertThat(removal.check("satya", acc)).as("the platform admin").containsEntry("removable", true);

            Map<String, Object> r = removal.remove("divya", acc);
            assertThat(r).containsEntry("removed", true).containsEntry("how", "DETACHED");
            Map<String, Object> row = jdbc.queryForMap("select * from acct.broker_account where id = ?", acc);
            assertThat(row).containsEntry("display_name", "Upstox BM (removed #" + acc + ")")
                    .containsEntry("removed_name", "Upstox BM").containsEntry("removed_client_id", "NH4455")
                    .containsEntry("removed_by", "divya").containsEntry("external_broker_user_id", null)
                    .containsEntry("credential_profile_id", null).containsEntry("enabled", false)
                    .containsEntry("live_trading_enabled", false).containsEntry("account_role", "DISABLED")
                    .containsEntry("connection_status", "DISCONNECTED");
            assertThat(jdbc.queryForObject("select account_role from acct.broker_account where id = ?", String.class, twin))
                    .isEqualTo("DISABLED");
            // credentials and tokens gone: sessions revoked, token file deleted, the app (used by nothing else) deleted
            assertThat(jdbc.queryForObject("select count(*) from acct.broker_session where broker_account_id = ? and "
                    + "status = 'ACTIVE'", Integer.class, acc)).isZero();
            assertThat(token).doesNotExist();
            assertThat(jdbc.queryForObject("select count(*) from acct.broker_credential_profile where id = ?", Integer.class,
                    app)).isZero();
            // out of today's choice: the day is Off, the default broker moved on, the Brokers page no longer lists it
            assertThat(jdbc.queryForObject("select broker_account_id from acct.trading_state(?, now())", Long.class, t))
                    .isNull();
            assertThat(jdbc.queryForObject("select default_broker_account_id from acct.tenant where id = ?", Long.class, t))
                    .as("no other broker left").isNull();
            assertThat(brokerRow(workspaces.today("divya", t), acc)).isNull();
            assertThat(jdbc.queryForObject("select detail->>'how' from exec.audit_log where action = 'ACCOUNT_REMOVED' and "
                    + "broker_account_id = ?", String.class, acc)).isEqualTo("DETACHED");
            // history stays readable for the workspace
            assertThat(admin.positions("divya", twin, null)).hasSize(1).first().satisfies(p -> assertThat(p)
                    .containsEntry("status", "CLOSED"));
            assertThat(admin.pnl("divya", twin, 30)).hasSize(1);
            assertThat(admin.details("divya", acc)).containsEntry("name", "Upstox BM (removed #" + acc + ")");
            // nothing is set on it again
            assertThatThrownByMessage(() -> upstox.start(neha, acc), "was removed");
            long other = app("divya", t, "UPSTOX", "Neha app 2");
            assertThat(code(() -> apps.link("divya", acc, new BrokerAppController.Link(other)))).isEqualTo(400);
            assertThat(code(() -> workspaces.broker("divya", t, new WorkspaceController.Broker(acc)))).isEqualTo(400);
            assertThat(code(() -> removal.remove("divya", acc))).as("removed already").isEqualTo(400);
            // review 7 Dec 2026: a second click that passed the checks before the first removal committed reaches the
            // locked part with the row it read then; it is refused there and changes nothing (no second suffix, the saved
            // client id kept)
            BrokerAccount before = new AccountStore(db.ds()).byId(acc).orElseThrow();
            assertThat(message(() -> transactions.execute(x -> removal.removeLocked(neha, before, new java.util.LinkedHashMap<>(),
                    new java.util.ArrayList<>())))).isEqualTo("409 Upstox BM (removed #" + acc + ") is removed already");
            assertThat(jdbc.queryForMap("select display_name, removed_client_id from acct.broker_account where id = ?", acc))
                    .containsEntry("display_name", "Upstox BM (removed #" + acc + ")").containsEntry("removed_client_id", "NH4455");

            // the client is free: another trader registers it; the name is free in the workspace
            create("farid", omarTenant, "Upstox", "UPSTOX", "NH4455");
            create("divya", t, "Upstox BM", "UPSTOX", "NH4456");
        } finally {
            upstoxUser = "7AB12C";
        }
    }

    /**
     * User, 7 Dec 2026 ("I should be also able to delete workspace, if by mistake duplicate is created"): a duplicate that
     * never traded is deleted entirely (its unused broker account and app with it) and its name is free; the owner's only
     * workspace, the platform's own and someone else's are refused.
     */
    @Test
    void aDuplicateWorkspaceIsDeletedEntirely() {
        long home = member("hari");
        long dup = ((Number) members.addWorkspace("satya", new MembersController.NewWorkspace("hari two", "hari", "OWNER"))
                .get("tenantId")).longValue();
        long app = app("hari", dup, "UPSTOX", "Hari dup app");
        apps.keys("hari", app, new BrokerAppController.Keys("hari-key-123", "up-secret", null));
        long acc = create("hari", dup, "Upstox", "UPSTOX", "HR1234");
        apps.link("hari", acc, new BrokerAppController.Link(app));
        Path keyFile = dir.resolve("store");
        long storedBefore = count(keyFile);

        // who: another member's workspace 404; the platform's own 400; the owner's only workspace 403 (here: not the only)
        member("iqbal");
        assertThat(code(() -> workspaceRemoval.delete("iqbal", dup))).isEqualTo(404);
        long owner = jdbc.queryForObject("select id from acct.tenant where name = 'owner'", Long.class);
        assertThat(message(() -> workspaceRemoval.delete("satya", owner))).contains("platform's own workspace");
        assertThat(message(() -> workspaceRemoval.delete("iqbal", jdbc.queryForObject("select tenant_id from "
                + "acct.tenant_membership m join acct.app_user u on u.id = m.app_user_id where u.external_subject = 'iqbal'",
                Long.class)))).startsWith("403").contains("only workspace");

        assertThat(workspaceRemoval.check("hari", dup)).containsEntry("removable", true).containsEntry("how", "DELETE");
        assertThat(workspaceRemoval.delete("hari", dup)).containsEntry("how", "DELETED").containsEntry("accounts", 1);
        assertThat(jdbc.queryForObject("select count(*) from acct.tenant where id = ?", Integer.class, dup)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_account where tenant_id = ? or id = ?",
                Integer.class, dup, acc)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_credential_profile where id = ?", Integer.class,
                app)).isZero();
        assertThat(count(keyFile)).as("the app's stored key gone").isLessThan(storedBefore);
        assertThat(jdbc.queryForObject("select count(*) from acct.tenant_membership where tenant_id = ?", Integer.class, dup))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where action = 'WORKSPACE_DELETED' and "
                + "detail->>'name' = 'hari two'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where detail->>'deletedTenantId' = ?",
                Integer.class, String.valueOf(dup))).as("its audit rows stay, marked").isPositive();
        // hari is back to one workspace: their only one is not theirs to delete
        assertThat(code(() -> workspaceRemoval.delete("hari", home))).isEqualTo(403);
        // the name and the client are free again
        long again = ((Number) members.addWorkspace("satya", new MembersController.NewWorkspace("hari two", "hari", "OWNER"))
                .get("tenantId")).longValue();
        create("hari", again, "Upstox", "UPSTOX", "HR1234");
    }

    /**
     * User, 7 Dec 2026: a workspace that traded is closed, not erased: refused while a position is open; then its broker
     * accounts are removed (detached), it is renamed and marked deleted, nothing is added or chosen there again, and its
     * trades stay readable.
     */
    @Test
    void aWorkspaceThatTradedIsClosedAndItsTradesStayReadable() {
        long t = member("kiran");
        long acc = create("kiran", t, "Kotak", "KOTAK_NEO", "KR5566");
        long twin = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, acc);
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) values "
                + "(?, 'session-file:kotak-k.token', now() - interval '1 hour', now() + interval '8 hours', 'ACTIVE')", acc);
        workspaces.broker("kiran", t, new WorkspaceController.Broker(acc));
        long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, source, idempotency_key, status) values "
                + "(?, 'MANUAL', 'k1', 'DONE') returning id", Long.class, t);
        long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, "
                + "idempotency_key) values (?, ?, ?, 'PAPER', 'PAPER', 'ma-cross', 1, 'NIFTY', 'ENTER', 'CE', 'EXECUTED', 'k1') "
                + "returning id", Long.class, t, batch, twin);
        jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, underlying, "
                + "option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, status) values "
                + "(?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 77, 'NIFTY 23000 CE', 65, 100, now(), 'OPEN')", t, twin, intent);
        assertThat(workspaceRemoval.check("satya", t)).containsEntry("removable", false).containsEntry("how", "CLOSE");
        assertThat(message(() -> workspaceRemoval.delete("satya", t))).startsWith("409").contains("1 open position");
        jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, closed_at = now(), realised_gross = 500, "
                + "charges = 20 where entry_trade_intent_id = ?", intent);

        assertThat(workspaceRemoval.delete("satya", t)).containsEntry("how", "CLOSED").containsEntry("accounts", 1);
        Map<String, Object> row = jdbc.queryForMap("select name, deleted_name, deleted_by, deleted_at is not null deleted "
                + "from acct.tenant where id = ?", t);
        assertThat(row).containsEntry("name", "family-kiran (deleted #" + t + ")").containsEntry("deleted_name",
                "family-kiran").containsEntry("deleted_by", "satya").containsEntry("deleted", true);
        assertThat(jdbc.queryForMap("select removed_client_id, account_role, enabled from acct.broker_account where id = ?",
                acc)).containsEntry("removed_client_id", "KR5566").containsEntry("account_role", "DISABLED")
                .containsEntry("enabled", false);
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_session where broker_account_id = ? and status = "
                + "'ACTIVE'", Integer.class, acc)).isZero();
        assertThat(jdbc.queryForObject("select broker_account_id from acct.trading_state(?, now())", Long.class, t)).isNull();
        // its people keep reading it; nothing is added or chosen there again
        assertThat(admin.positions("kiran", twin, null)).hasSize(1);
        assertThat(admin.pnl("kiran", twin, 30)).hasSize(1);
        assertThat(members.me("kiran").get("tenants").toString()).contains("deleted=true");
        assertThat(message(() -> create("kiran", t, "Kotak again", "KOTAK_NEO", "KR5567"))).contains("workspace is deleted");
        assertThat(message(() -> app("kiran", t, "KOTAK_NEO", "Another app"))).contains("workspace is deleted");
        assertThat(code(() -> workspaces.broker("kiran", t, new WorkspaceController.Broker(acc)))).isEqualTo(400);
        assertThat(message(() -> workspaceRemoval.delete("satya", t))).contains("deleted already");
        // the client is free for another workspace
        long other = member("lalit");
        create("lalit", other, "Kotak", "KOTAK_NEO", "KR5566");
    }

    private static long count(Path dir) {
        try (var files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).count();
        } catch (IOException e) {
            return 0;
        }
    }

    private static long create(String who, long tenant, String name, String brokerType, String clientId) {
        return ((Number) admin.create(who, new AccountAdminController.NewAccount(name, brokerType, null, clientId, null,
                200_000.0, "FIXED", null, null, List.of("ma-cross"), true, tenant)).get("id")).longValue();
    }

    private static String message(Runnable call) {
        try {
            call.run();
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value() + " " + e.getReason();
        }
        throw new AssertionError("expected a refusal");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> brokerRow(Map<String, Object> today, long id) {
        return ((List<Map<String, Object>>) today.get("brokers")).stream()
                .filter(b -> ((Number) b.get("id")).longValue() == id).findFirst().orElse(null);
    }

    /** User, 8 Nov 2026: the app is set up from the account's row (created, linked, keys stored) in one step. */
    @Test
    void anAccountSetsUpItsOwnAppInOneStep() {
        long t = member("uma");
        long acc = account("uma", t, "Uma Kotak", "KOTAK_NEO", "V7001");
        // keys that would fail create nothing
        assertThat(code(() -> apps.setup("uma", acc, new BrokerAppController.Keys("neo-token-uma", null, "12345"))))
                .isEqualTo(400);
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_credential_profile where tenant_id = ?", Integer.class,
                t)).isZero();
        Map<String, Object> r = apps.setup("uma", acc, new BrokerAppController.Keys("neo-token-uma", null, "98765 43210"));
        assertThat(r).containsEntry("name", "Uma Kotak app").containsEntry("created", true).containsEntry("keyHint", "...-uma");
        long app = ((Number) r.get("app")).longValue();
        assertThat(jdbc.queryForObject("select credential_profile_id from acct.broker_account where id = ?", Long.class, acc))
                .isEqualTo(app);
        assertThat(jdbc.queryForObject("select settings->>'mobileNumber' from acct.broker_credential_profile where id = ?",
                String.class, app)).isEqualTo("+919876543210");
        assertThat(dir.resolve("store").resolve("t" + t + "-p" + app + "-key")).exists();
        // again: the linked app's keys are replaced, no second app
        assertThat(apps.setup("uma", acc, new BrokerAppController.Keys("neo-token-new2", null, "9876543210")))
                .containsEntry("created", false).containsEntry("app", app);
        assertThat(jdbc.queryForObject("select count(*) from acct.broker_credential_profile where tenant_id = ?", Integer.class,
                t)).isEqualTo(1);
        // a second account gets its own app name; another workspace and SUPPORT without a grant are refused
        long acc2 = account("uma", t, "Uma Upstox", "UPSTOX", "7XY12Z");
        assertThat(code(() -> apps.setup("uma", acc2, new BrokerAppController.Keys("up-key-1", "up-key-1", null))))
                .isEqualTo(400);
        assertThat(apps.setup("uma", acc2, new BrokerAppController.Keys("up-key-uma1", "up-secret-1", null)))
                .containsEntry("name", "Uma Upstox app");
        member("vani");
        assertThat(code(() -> apps.setup("vani", acc, new BrokerAppController.Keys("x-key-1234", null, "9876543210"))))
                .isEqualTo(404);
        assertThat(code(() -> apps.setup("satya", acc, new BrokerAppController.Keys("x-key-1234", null, "9876543210"))))
                .isEqualTo(403);
        Long paper = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, acc);
        assertThat(code(() -> apps.setup("uma", paper, new BrokerAppController.Keys("x-key-1234", "x-secret-1", null))))
                .isEqualTo(400);
    }

    @Test
    void upstoxLogsInThePinnedClientOnceAndLogoutEndsALiveDay() {
        long t = member("mala");
        long id = app("mala", t, "UPSTOX", "Upstox app");
        apps.keys("mala", id, new BrokerAppController.Keys("up-key-mala", "up-secret", null));
        long acc = account("mala", t, "Upstox", "UPSTOX", "7AB12C");
        apps.link("mala", acc, new BrokerAppController.Link(id));
        Access.User mala = new Access(db.ds()).user("mala");
        URI url = upstox.start(mala, acc);
        assertThat(url.toString()).startsWith(kotakBase + "/v2/login/authorization/dialog?response_type=code&client_id="
                + "up-key-mala&redirect_uri=https%3A%2F%2Fapp.example%2Fapi%2Fexecution%2Fupstox%2Fcallback&state=");
        String state = url.getQuery().replaceAll(".*state=", "");
        assertThat(upstox.callback("bad", state, "mala").ok()).isFalse();
        assertThat(upstox.callback("good", state, "mala").message()).as("a state is used once").contains("expired or was already used");
        // P0 (30 Nov 2026): the redirect must come back as the user who started the login
        state = upstox.start(mala, acc).getQuery().replaceAll(".*state=", "");
        assertThat(upstox.callback("good", state, "someone-else").message()).contains("started by another user")
                .contains("Nothing was stored");
        state = upstox.start(mala, acc).getQuery().replaceAll(".*state=", "");
        KiteLogin.Result r = upstox.callback("good", state, "mala");
        assertThat(r.ok()).isTrue();
        assertThat(r.message()).contains("Upstox client 7AB12C").contains("125,001");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class, acc))
                .isEqualTo("ACTIVE");
        assertThat(jdbc.queryForObject("select token_ref from acct.broker_session where broker_account_id = ? and status = "
                + "'ACTIVE'", String.class, acc)).isEqualTo("session-file:upstox-" + acc + ".token");
        assertThat(dir.resolve("sessions").resolve("upstox-" + acc + ".token")).exists();
        assertThat(jdbc.queryForObject("select verified_at is not null from acct.broker_credential_profile where id = ?",
                Boolean.class, id)).isTrue();
        // another client's login is refused and stores nothing
        upstoxUser = "ZZ9999";
        state = upstox.start(mala, acc).getQuery().replaceAll(".*state=", "");
        assertThat(upstox.callback("good", state, "mala").message()).contains("ZZ9999").contains("Nothing was stored");
        upstoxUser = "7AB12C";
        // logout: the session ends here, the token file goes, and a LIVE day there would go back to PAPER
        jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason) values (?, ?, 'LIVE', "
                + "'IT')", t, acc);
        logins.logout("mala", acc);
        assertThat(dir.resolve("sessions").resolve("upstox-" + acc + ".token")).doesNotExist();
        assertThat(jdbc.queryForObject("select mode from acct.trading_state(?, now())", String.class, t)).isEqualTo("PAPER");
        member("pia");
        assertThat(code(() -> logins.logout("pia", acc))).as("another workspace's account").isEqualTo(404);
    }

    /** Review 8 Nov 2026: zt-tiger-v2's Upstox app key and Upstox user are refused at the key save and the login. */
    @Test
    void ztTigersUpstoxAppAndUserAreNeverSavedOrLoggedIn() {
        UpstoxDenyList deny = new UpstoxDenyList(List.of("zt-app-key-1"), List.of("BM6462", "7AB12C"), List.of());
        BrokerAppController denying = new BrokerAppController(new Access(db.ds()), db.ds(), transactions, kiteProps,
                brokerProps, deny, TestBrokers.live(db.ds()));
        UpstoxLogin denyingLogin = new UpstoxLogin(activation, db.ds(), brokerProps, deny);
        long t = member("zara");
        long id = app("zara", t, "UPSTOX", "Zt app");
        assertThat(code(() -> denying.keys("zara", id, new BrokerAppController.Keys(" ZT-APP-KEY-1 ", "zt-secret-1",
                null)))).as("zt's key, any case and spacing").isEqualTo(400);
        assertThat(dir.resolve("store").resolve("t" + t + "-p" + id + "-key")).doesNotExist();
        long acc = account("zara", t, "Upstox Z", "UPSTOX", "QZ2222");
        assertThat(code(() -> denying.setup("zara", acc, new BrokerAppController.Keys("zt-app-key-1", "zt-secret-1",
                null)))).isEqualTo(400);
        assertThat(jdbc.queryForObject("select credential_profile_id is null from acct.broker_account where id = ?",
                Boolean.class, acc)).as("nothing created for a refused key").isTrue();
        assertThat(denying.keys("zara", id, new BrokerAppController.Keys("own-app-key-9", "up-secret", null)))
                .containsEntry("keyHint", "...ey-9");

        // a key stored before the deny list knew it: the login refuses to start
        apps.keys("zara", id, new BrokerAppController.Keys("zt-app-key-1", "zt-secret-1", null));
        apps.link("zara", acc, new BrokerAppController.Link(id));
        Access.User zara = new Access(db.ds()).user("zara");
        assertThatThrownByMessage(() -> denyingLogin.start(zara, acc), "market data service");
        assertThat(upstox.start(zara, acc)).as("without the deny list it would have started").isNotNull();

        // the app is the member's own, but Upstox answers as a denied user: nothing is stored
        apps.keys("zara", id, new BrokerAppController.Keys("own-app-key-9", "up-secret", null));
        String state = denyingLogin.start(zara, acc).getQuery().replaceAll(".*state=", "");
        KiteLogin.Result r = denyingLogin.callback("good", state, "zara");   // the stand-in answers as 7AB12C
        assertThat(r.ok()).isFalse();
        assertThat(r.message()).contains("market data service").contains("Nothing was stored");
        assertThat(dir.resolve("sessions").resolve("upstox-" + acc + ".token")).doesNotExist();

        // a pinned client that is denied: refused before Upstox is asked
        long acc2 = account("zara", t, "Upstox Z2", "UPSTOX", "BM6462");
        apps.link("zara", acc2, new BrokerAppController.Link(id));
        assertThatThrownByMessage(() -> denyingLogin.start(zara, acc2), "market data service");

        // user 25 Nov 2026: listed for zt's user, the account's own app may log in; zt's app key is still refused
        UpstoxLogin listedLogin = new UpstoxLogin(activation, db.ds(), brokerProps, new UpstoxDenyList(
                List.of("zt-app-key-1"), List.of("BM6462", "7AB12C"), List.of(Long.toString(acc2))));
        assertThat(listedLogin.start(zara, acc2)).as("listed, own app").isNotNull();
        apps.keys("zara", id, new BrokerAppController.Keys("zt-app-key-1", "zt-secret-1", null));
        assertThatThrownByMessage(() -> listedLogin.start(zara, acc2), "market data service");
        apps.keys("zara", id, new BrokerAppController.Keys("own-app-key-9", "up-secret", null));
    }

    private static void assertThatThrownByMessage(Runnable call, String part) {
        try {
            call.run();
        } catch (RuntimeException e) {
            assertThat(e.getMessage()).contains(part);
            return;
        }
        throw new AssertionError("expected a refusal containing '" + part + "'");
    }

    /** Code review 7 Nov 2026: a session or app an open position depends on is never taken away. */
    @Test
    void anAccountHoldingAPositionKeepsItsSessionAndItsApp() {
        long t = member("qadir");
        long id = app("qadir", t, "UPSTOX", "Q app");
        apps.keys("qadir", id, new BrokerAppController.Keys("q-key-12345", "q-secret-1", null));
        long acc = account("qadir", t, "Upstox", "UPSTOX", "7AB12C");
        apps.link("qadir", acc, new BrokerAppController.Link(id));
        long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, source, idempotency_key, status) values "
                + "(?, 'MANUAL', 'q1', 'DONE') returning id", Long.class, t);
        long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, "
                + "idempotency_key) values (?, ?, ?, 'UPSTOX', 'LIVE', 'ma-cross', 1, 'NIFTY', 'ENTER', 'CE', 'EXECUTED', "
                + "'q1') returning id", Long.class, t, batch, acc);
        jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, underlying, "
                + "option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, status) values "
                + "(?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 77, 'NIFTY 23000 CE', 65, 100, now(), 'OPEN')", t, acc, intent);
        assertThat(code(() -> logins.logout("qadir", acc))).isEqualTo(409);
        assertThat(code(() -> apps.status("qadir", id, new BrokerAppController.Status(false)))).isEqualTo(409);
        assertThat(code(() -> apps.keys("qadir", id, new BrokerAppController.Keys("q-key-99999", "q-secret-2", null))))
                .isEqualTo(409);
        assertThat(code(() -> logins.logout("satya", acc))).as("SUPPORT without a grant").isEqualTo(403);
        jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, closed_at = now() where broker_account_id = ?",
                acc);
        assertThat(code(() -> logins.logout("qadir", acc))).isEqualTo(200);
    }

    @Test
    void kotakPassesTheCodesThroughAndTrustsOnlyItsOwnBaseUrl() {
        long t = member("neha");
        long id = app("neha", t, "KOTAK_NEO", "Neo app");
        assertThat(code(() -> apps.keys("neha", id, new BrokerAppController.Keys("consumer-key-1", null, "12345"))))
                .as("a mobile number").isEqualTo(400);
        apps.keys("neha", id, new BrokerAppController.Keys("consumer-key-1", null, "98765 43210"));
        long acc = account("neha", t, "Kotak", "KOTAK_NEO", "KT1234");
        apps.link("neha", acc, new BrokerAppController.Link(id));
        assertThat(code(() -> logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("12345", "4321"))))
                .isEqualTo(400);
        assertThat(code(() -> logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("123456", "12")))).isEqualTo(400);
        Map<String, Object> wrong = logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("654321", "4321"));
        assertThat(wrong).containsEntry("ok", false);
        assertThat(String.valueOf(wrong.get("message"))).contains("Invalid TOTP").doesNotContain("654321");
        Map<String, Object> ok = logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("123456", "4321"));
        assertThat(ok).containsEntry("ok", true);
        assertThat(String.valueOf(ok.get("message"))).contains("98,000");
        assertThat(seen.get("/login/1.0/tradeApiLogin")).contains("\"mobileNumber\":\"+919876543210\"")
                .contains("\"ucc\":\"KT1234\"").contains("Authorization=[consumer-key-1]").containsIgnoringCase("neo-fin-key=[neotradeapi]");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where detail::text like '%4321%' "
                + "or detail::text like '%123456%'", Integer.class)).as("never audited").isZero();
        // a base URL that is not Kotak's: nothing stored, nothing sent there
        kotakBase = "https://evil.example.com";
        Map<String, Object> evil = logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("123456", "4321"));
        assertThat(evil).containsEntry("ok", false);
        assertThat(String.valueOf(evil.get("message"))).contains("unexpected base URL");
        // one rule with the adapter (code review 8 Nov 2026): a base URL the worker would use is stored, and no other
        kotakBase = "http://localhost:" + broker.getAddress().getPort();
        assertThat(logins.kotakLogin("neha", acc, new BrokerLoginController.KotakCodes("123456", "4321")))
                .containsEntry("ok", true);
        for (String base : List.of("https://e21.kotaksecurities.com", "http://e21.kotaksecurities.com", "http://localhost:1",
                "https://127.0.0.1:9", "http://evil.example.com", "https://kotaksecurities.com.evil.example",
                "http://127.0.0.1:" + broker.getAddress().getPort())) {
            assertThat(KotakNeoLogin.trustedBase(base)).as(base)
                    .isEqualTo(com.autotrade.kotak.KotakConfig.trustedBase(java.net.URI.create(base)));
        }
        kotakBase = "http://127.0.0.1:" + broker.getAddress().getPort();
    }

    /**
     * Production gaps B1 (16 Nov 2026): Kotak's session must be created from the IP that sends its orders, so the login
     * leaves from the account's egress address; an address this host does not have refuses the login with the reason and
     * sends nothing (never from the default route instead).
     */
    @Test
    void kotakLogsInFromTheAccountsEgressAddressAndNeverFromAnotherOne() {
        long t = member("ravali");
        long id = app("ravali", t, "KOTAK_NEO", "Neo app R");
        apps.keys("ravali", id, new BrokerAppController.Keys("consumer-key-r", null, "98765 43211"));
        long acc = account("ravali", t, "Kotak R", "KOTAK_NEO", "KT5678");
        apps.link("ravali", acc, new BrokerAppController.Link(id));
        String ucc = kotakUcc;
        kotakUcc = "KT5678";
        try {
            BrokerLoginController missing = new BrokerLoginController(new Access(db.ds()), db.ds(), upstox,
                    new KotakNeoLogin(activation, brokerProps, com.autotrade.execution.AccountEgress.parse(
                            acc + "=192.0.2.77", null)), new GrowwLogin(activation, brokerProps), activation);
            seen.remove("/login/1.0/tradeApiLogin");
            Map<String, Object> refused = missing.kotakLogin("ravali", acc, new BrokerLoginController.KotakCodes("123456",
                    "4321"));
            assertThat(refused).containsEntry("ok", false);
            assertThat(String.valueOf(refused.get("message"))).contains("192.0.2.77").contains("not on this host");
            assertThat(seen).as("nothing sent from the default route").doesNotContainKey("/login/1.0/tradeApiLogin");

            BrokerLoginController bound = new BrokerLoginController(new Access(db.ds()), db.ds(), upstox,
                    new KotakNeoLogin(activation, brokerProps, com.autotrade.execution.AccountEgress.parse(
                            acc + "=127.0.0.1", null)), new GrowwLogin(activation, brokerProps), activation);
            assertThat(bound.kotakLogin("ravali", acc, new BrokerLoginController.KotakCodes("123456", "4321")))
                    .containsEntry("ok", true);
            assertThat(seen).containsKey("/login/1.0/tradeApiLogin");
        } finally {
            kotakUcc = ucc;
        }
    }

    @Test
    void growwNeedsTheDaysApprovalAndThePinnedClient() {
        long t = member("ojas");
        long id = app("ojas", t, "GROWW", "Groww app");
        apps.keys("ojas", id, new BrokerAppController.Keys("gr-key-abcdef", "gr-secret-wrong", null));
        long acc = account("ojas", t, "Groww", "GROWW", "924189");
        apps.link("ojas", acc, new BrokerAppController.Link(id));
        Map<String, Object> refused = logins.growwLogin("ojas", acc);
        assertThat(refused).containsEntry("ok", false);
        assertThat(String.valueOf(refused.get("message"))).contains("Key not approved");
        apps.keys("ojas", id, new BrokerAppController.Keys("gr-key-abcdef", "gr-secret-xyz", null));
        Map<String, Object> ok = logins.growwLogin("ojas", acc);
        assertThat(ok).containsEntry("ok", true);
        assertThat(String.valueOf(ok.get("message"))).contains("Groww client 924189").contains("51,000");
        assertThat(jdbc.queryForObject("select expires_at::text from acct.broker_session where broker_account_id = ? "
                + "and status = 'ACTIVE'", String.class, acc)).startsWith("2099-01-01");
        // the pinned client: a key of another client stores nothing
        growwUcc = "111111";
        assertThat(String.valueOf(logins.growwLogin("ojas", acc).get("message"))).contains("client 111111");
        growwUcc = "924189";
        // no LIVE for brokers without an adapter: the switch says so
        workspaces.broker("ojas", t, new WorkspaceController.Broker(acc));
        assertThat(code(() -> workspaces.mode("ojas", t, new WorkspaceController.Mode("LIVE", "LIVE")))).isEqualTo(409);
    }
}
