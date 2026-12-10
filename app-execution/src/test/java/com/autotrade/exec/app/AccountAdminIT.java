package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Account management on the Accounts page: an OWNER creates and edits follower accounts (never LIVE), a TRADER or VIEWER
 * cannot, another tenant's account is not found, every change is audited, and the rupee loss limit is stored.
 */
@Testcontainers(disabledWithoutDocker = true)
class AccountAdminIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static AccountAdminController api;
    private static long otherTenantAccount;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(TIMESCALE);
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner"), other = accounts.ensureTenant("t-other");
        long me = accounts.ensureUser("local-owner", "me");
        accounts.ensureMembership(tenant, me, "OWNER");
        accounts.ensureMembership(tenant, accounts.ensureUser("kc-trader", "trader"), "TRADER");
        accounts.ensureMembership(tenant, accounts.ensureUser("kc-viewer", "viewer"), "VIEWER");
        long stranger = accounts.ensureUser("kc-other", "other");
        accounts.ensureMembership(other, stranger, "OWNER");
        LocalDate day = LocalDate.of(2026, 10, 26);
        long signal = accounts.ensureSignalSourceAccount(tenant, me, "SIGNAL-1", 500_000, day, "config/risk/signal-source.v2.yaml");
        accounts.ensureCopyGroup(tenant, "LIVE-SET", signal);
        jdbc.update("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, api_key_ref, api_secret_ref) "
                + "values (?, 'ZERODHA', 'TENANT_SHARED', 'KITE-1', 'env:KITE_API_KEY', 'env:KITE_API_SECRET')", tenant);
        otherTenantAccount = accounts.ensureFollowerAccount(other, stranger, "OTHER-1",
                com.autotrade.account.BrokerType.PAPER, com.autotrade.account.TradeMode.PAPER, 100_000,
                com.autotrade.account.EquityMode.FIXED, day, "../config/risk/follower-risk.v3.yaml", 100);
        jdbc.update("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, api_key_ref, api_secret_ref) "
                + "values (?, 'ZERODHA', 'TENANT_SHARED', 'KITE-O', 'env:KITE_API_KEY', 'env:KITE_API_SECRET')", other);
        accounts.ensureMembership(tenant, accounts.ensureUser("kc-admin", "admin"), "ADMIN");
        api = new AccountAdminController(new Access(dataSource), dataSource,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                new ExecutionProperties("owner", "LIVE-SET", 0, null, 0, "it", null), TestBrokers.live(dataSource));
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static int status(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private static AccountAdminController.NewAccount zerodha(String name, String clientId, double allocation, Double loss) {
        return new AccountAdminController.NewAccount(name, "ZERODHA", "DRY_RUN", clientId, null, allocation, "FIXED", null, loss,
                List.of("ma-cross", "early-confirm-runner"), true, null);
    }

    private static String reason(Runnable call) {
        try {
            call.run();
            return "";
        } catch (ResponseStatusException e) {
            return String.valueOf(e.getReason());
        }
    }

    private static long idOf(Map<String, Object> created) {
        return ((Number) created.get("id")).longValue();
    }

    /** Review 19 Nov 2026: one account per broker client across workspaces (it was per member workspace only). */
    @Test
    void oneEnabledAccountPerBrokerClientAcrossWorkspaces() {
        AccountStore store = new AccountStore(dataSource);
        long group = jdbc.queryForObject("select id from acct.copy_group where name = 'LIVE-SET'", Long.class);
        store.shareCopyGroup(group, store.ensureTenant("t-other"), store.ensureUser("local-owner", "me"));
        long ours = idOf(api.create("local-owner", zerodha("ONE-CLIENT", "QZ1111", 100_000, null)));
        AccountAdminController.NewAccount copy = new AccountAdminController.NewAccount("COPY", "ZERODHA", "DRY_RUN", "qz1111",
                "KITE-O", 100_000.0, "FIXED", null, null, List.of(), true, null);
        assertThat(reason(() -> api.create("kc-other", copy))).contains("ONE-CLIENT (owner)")
                .contains("one account per broker client");
        assertThat(reason(() -> api.create("local-owner", zerodha("SAME-WS", "QZ1111", 100_000, null))))
                .as("the same workspace").contains("one account per broker client");
        api.settings("local-owner", ours, new AccountAdminController.Settings(null, null, null, null, null, false, null, null,
                null));
        long theirs = idOf(api.create("kc-other", copy));                     // ours is disabled: history only
        assertThat(reason(() -> api.settings("local-owner", ours, new AccountAdminController.Settings(null, null, null, null,
                null, true, null, null, null)))).as("back on while theirs is enabled").contains("COPY (t-other)");
        assertThat(reason(() -> api.settings("kc-other", theirs, new AccountAdminController.Settings(null, null, null, null,
                null, null, "QZ1111", null, null)))).as("an edit to the same client is still its own").isEmpty();
        // the database holds it too (V50): two enabled real accounts on one client cannot be written
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> jdbc.update("update acct.broker_account set enabled = true "
                + "where id = ?", ours)).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }

    /** Review 19 Nov 2026: disable is refused while an entry is not yet done (the check is in the update itself). */
    @Test
    void anAccountWithAnEntryNotYetDoneIsNotDisabled() {
        long id = idOf(api.create("local-owner", zerodha("PENDING-1", "QZ2222", 100_000, null)));
        long tenant = jdbc.queryForObject("select tenant_id from acct.broker_account where id = ?", Long.class, id);
        long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, source, idempotency_key, status) values "
                + "(?, 'MANUAL', 'it-pending', 'CREATED') returning id", Long.class, tenant);
        long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, idempotency_key) "
                + "values (?, ?, ?, 'ZERODHA', 'DRY_RUN', 'ma-cross', 1, 'NIFTY', 'ENTER', 'CE', 'CREATED', 'it-pending') "
                + "returning id", Long.class, tenant, batch, id);
        AccountAdminController.Settings off = new AccountAdminController.Settings(null, null, null, null, null, false, null,
                null, null);
        assertThat(reason(() -> api.settings("local-owner", id, off))).contains("entries not yet done");
        jdbc.update("update exec.trade_intent set state = 'EXECUTED' where id = ?", intent);
        assertThat(reason(() -> api.settings("local-owner", id, off))).isEmpty();
        assertThat(jdbc.queryForObject("select enabled from acct.broker_account where id = ?", Boolean.class, id)).isFalse();
    }

    /** Review 19 Nov 2026: a PAPER account's mirror is set and cleared in the app (it was SQL only), by the admin only. */
    @Test
    void theAdminSetsAndClearsAPaperAccountsMirror() {
        long paper = idOf(api.create("local-owner", new AccountAdminController.NewAccount("MIRROR-1", "PAPER", null, null, null,
                500_000.0, "FIXED", null, null, List.of(), true, null)));
        long zerodha = idOf(api.create("local-owner", zerodha("NOT-PAPER", "QZ3333", 100_000, null)));
        jdbc.update("insert into trade.session (account, mode, session_date, feed, strategy_id, strategy_hash, configs, "
                + "code_version, status) values ('PAPER-1', 'PAPER_LIVE', ?, 'it', 'live-set', 'sha256:it', '{}'::jsonb, 'it', "
                + "'DONE')", LocalDate.of(2026, 11, 19));
        assertThat(status(() -> api.mirror("local-owner", paper, new AccountAdminController.Mirror("PAPER-1"))))
                .as("an OWNER is not the platform admin").isEqualTo(403);
        assertThat(reason(() -> api.mirror("kc-admin", zerodha, new AccountAdminController.Mirror("PAPER-1"))))
                .contains("only a PAPER follower");
        assertThat(reason(() -> api.mirror("kc-admin", paper, new AccountAdminController.Mirror("NOPE-9"))))
                .contains("not an engine account");
        assertThat(api.mirror("kc-admin", paper, new AccountAdminController.Mirror("PAPER-1"))).containsEntry("mirrorOf", "PAPER-1");
        assertThat(jdbc.queryForObject("select mirror_of from acct.broker_account where id = ?", String.class, paper))
                .isEqualTo("PAPER-1");
        assertThat(api.mirror("kc-admin", paper, new AccountAdminController.Mirror(" "))).containsEntry("mirrorOf", "");
        assertThat(jdbc.queryForList("select action from exec.audit_log where broker_account_id = ? and action like "
                + "'ACCOUNT_MIRROR%' order by id", String.class, paper))
                .containsExactly("ACCOUNT_MIRROR_SET", "ACCOUNT_MIRROR_CLEARED");
    }

    @Test
    void anOwnerCreatesAZerodhaAccountWithItsLimitClientIdAppAndStrategies() {
        Map<String, Object> created = api.create("local-owner", zerodha("ZERODHA-2", "ab1234", 200_000, 20_000.0));
        long id = ((Number) created.get("id")).longValue();
        Map<String, Object> d = api.details("local-owner", id);
        assertThat(d).containsEntry("broker", "ZERODHA").containsEntry("mode", "DRY_RUN").containsEntry("enabled", true)
                .containsEntry("allocatedCapital", 200_000.0).containsEntry("equityMode", "FIXED")
                .containsEntry("clientId", "AB1234").containsEntry("credentialProfile", "KITE-1")
                .containsEntry("dailyLossLimit", 20_000.0).containsEntry("connection", "PENDING_CONNECT");
        assertThat(jdbc.queryForList("select strategy_id from acct.strategy_subscription where broker_account_id = ? and enabled "
                + "order by 1", String.class, id)).containsExactly("early-confirm-runner", "ma-cross");
        assertThat(jdbc.queryForObject("select live_trading_enabled from acct.broker_account where id = ?", Boolean.class, id))
                .isFalse();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'ACCOUNT_CREATED'", Integer.class, id)).isEqualTo(1);
        assertThat(api.strategyIds("local-owner")).contains("early-confirm-runner", "ma-cross");
        assertThat(api.profiles("local-owner")).extracting(p -> p.get("name")).containsExactly("KITE-1");
        assertThat(api.positions("local-owner", id, null)).isEmpty();
        assertThat(api.pnl("local-owner", id, 30)).isEmpty();
    }

    /**
     * 11 Nov 2026: the size per entry is a setting (one lot / full); a LIVE account goes above one lot only on a risk file
     * that sizes LIVE from the allocation (v11), and always back to one lot.
     */
    @Test
    void aLiveAccountGoesToFullSizeOnlyOnV11AndBackToOneLotAnyTime() {
        long id = ((Number) api.create("local-owner", zerodha("ZERODHA-SIZE", "AB5555", 100_000, 10_000.0)).get("id"))
                .longValue();
        // as ZERODHA-1 today: LIVE on v10 at one lot an entry (a new account starts at full size)
        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v10.yaml', trade_mode = 'LIVE', "
                + "live_trading_enabled = true, size_step_pct = 0 where id = ?", id);
        AccountAdminController.Settings full = new AccountAdminController.Settings(null, null, null, null, null, null, null,
                null, 100.0);
        try {
            api.settings("local-owner", id, full);
            throw new AssertionError("v10 must refuse full size");
        } catch (ResponseStatusException e) {
            assertThat(e.getReason()).as("v10 is the one-lot pilot").contains("one lot an entry");
        }
        assertThat(api.details("local-owner", id)).containsEntry("sizeStepPct", 0.0);

        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v11.yaml' where id = ?", id);
        assertThat(api.settings("local-owner", id, full)).containsEntry("sizeStepPct", 100.0);
        assertThat(jdbc.queryForObject("select detail ->> 'sizeStepPct' from exec.audit_log where broker_account_id = ? "
                + "and action = 'ACCOUNT_SETTINGS' order by id desc limit 1", String.class, id)).isEqualTo("100.0");
        assertThat(status(() -> api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null,
                null, null, null, null, 150.0)))).isEqualTo(400);
        assertThat(status(() -> api.settings("kc-trader", id, new AccountAdminController.Settings(null, null, null, null,
                null, null, null, null, 0.0)))).as("a trader does not change settings").isEqualTo(403);

        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v10.yaml' where id = ?", id);
        assertThat(api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null, null, null,
                null, null, 0.0))).as("back to one lot on any file").containsEntry("sizeStepPct", 0.0);
    }

    /** Fix 2 (V85, user 10 Dec 2026): the hand-trade switch is off by default and only an OWNER or ADMIN turns it on. */
    @Test
    void theHandTradeSwitchIsOffByDefaultAndAnOwnersToTurnOn() {
        long id = ((Number) api.create("local-owner", zerodha("ZERODHA-HAND", "AB7777", 100_000, 10_000.0)).get("id"))
                .longValue();
        assertThat(api.details("local-owner", id)).containsEntry("manageHandPositions", false);
        AccountAdminController.Settings on = new AccountAdminController.Settings(null, null, null, null, null, null, null,
                null, null, null, true);
        assertThat(status(() -> api.settings("kc-trader", id, on))).as("a trader does not change it").isEqualTo(403);
        assertThat(api.settings("local-owner", id, on)).containsEntry("manageHandPositions", true);
        assertThat(jdbc.queryForObject("select detail ->> 'manageHandPositions' from exec.audit_log where broker_account_id "
                + "= ? and action = 'ACCOUNT_SETTINGS' order by id desc limit 1", String.class, id)).isEqualTo("true");
    }

    /**
     * V35 (user 11 Nov 2026): an OFF strategy does not appear on a follower or demo account (its details, the strategies
     * it may take, a workspace's list); saving the account's strategies keeps its OFF subscription as it was, so it is
     * back when the owner switches it on; it cannot be added while OFF.
     */
    @Test
    void anOffStrategyIsHiddenFromAccountsAndKeptForWhenItIsBackOn() {
        long id = ((Number) api.create("local-owner", zerodha("ZERODHA-OFF", "AB9876", 200_000, 20_000.0)).get("id"))
                .longValue();
        jdbc.update("insert into acct.strategy_off (strategy, changed_by) values ('ma-cross', 'it')");
        try {
            assertThat(api.details("local-owner", id).get("strategies")).asString().doesNotContain("ma-cross")
                    .contains("early-confirm-runner");
            assertThat(api.strategyIds("local-owner")).doesNotContain("ma-cross").contains("early-confirm-runner");
            // the form sends what it shows (ma-cross not among it): ma-cross stays subscribed
            api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null, null, null, null,
                    List.of("early-confirm-runner", "oi-burst-cross")));
            assertThat(jdbc.queryForList("select strategy_id from acct.strategy_subscription where broker_account_id = ? "
                    + "and enabled order by 1", String.class, id))
                    .containsExactly("early-confirm-runner", "ma-cross", "oi-burst-cross");
            assertThat(status(() -> api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null,
                    null, null, null, null, List.of("ma-cross"))))).isEqualTo(400);
            assertThat(status(() -> api.create("local-owner", zerodha("ZERODHA-OFF2", "AB9875", 100_000, null))))
                    .isEqualTo(400);
        } finally {
            jdbc.update("delete from acct.strategy_off");
        }
        // switched back on: there again, as it was
        assertThat(api.details("local-owner", id).get("strategies")).asString().contains("ma-cross");
        assertThat(api.strategyIds("local-owner")).contains("ma-cross");
    }

    @Test
    void creationIsValidatedAndNeverLive() {
        assertThat(status(() -> api.create("local-owner", zerodha("NO-ID", null, 100_000, null)))).isEqualTo(400);
        assertThat(status(() -> api.create("local-owner", zerodha("BAD-ID", "1234AB", 100_000, null)))).isEqualTo(400);
        assertThat(status(() -> api.create("local-owner", zerodha("BIG-LOSS", "AB1235", 100_000, 150_000.0)))).isEqualTo(400);
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("LIVE-1", "ZERODHA", "LIVE",
                "AB1236", null, 100_000.0, "FIXED", null, null, List.of(), true, null)))).isEqualTo(400);
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("UP-1", "UPSTOX", "DRY_RUN",
                null, null, 100_000.0, "FIXED", null, null, List.of(), true, null)))).as("no client code").isEqualTo(400);
        api.create("local-owner", new AccountAdminController.NewAccount("PAPER-F", "PAPER", null, null, null, 100_000.0,
                "COMPOUNDING", null, null, List.of("ma-cross"), true, null));
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("PAPER-F", "PAPER", null, null,
                null, 100_000.0, "FIXED", null, null, List.of(), true, null)))).as("duplicate name").isEqualTo(400);
        assertThat(status(() -> api.create("kc-trader", zerodha("BY-TRADER", "AB1237", 100_000, null)))).isEqualTo(403);
        assertThat(status(() -> api.create("kc-viewer", zerodha("BY-VIEWER", "AB1238", 100_000, null)))).isEqualTo(403);
    }

    @Test
    void anAccountOfAnyBrokerWithAnAdapterIsCreatedDryRunWithItsOwnApp() {
        // 16 Nov 2026 (A2): it was PAPER or ZERODHA by name; Upstox, Kotak Neo and Groww have order adapters (DRY_RUN)
        long tenant = new AccountStore(dataSource).ensureTenant("owner");
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("UP-2", "UPSTOX", "DRY_RUN",
                "ab12cd", null, 100_000.0, "FIXED", null, null, List.of(), true, null))))
                .as("no Upstox app in the workspace").isEqualTo(400);
        jdbc.update("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, api_key_ref, "
                + "api_secret_ref) values (?, 'UPSTOX', 'TENANT_SHARED', 'UPSTOX-1', 'env:UP_KEY', 'env:UP_SECRET')", tenant);
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("UP-3", "UPSTOX", "LIVE",
                "AB12CD", null, 100_000.0, "FIXED", null, null, List.of(), true, null)))).as("never created LIVE")
                .isEqualTo(400);
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("UP-4", "UPSTOX", "DRY_RUN",
                "ab-12", null, 100_000.0, "FIXED", null, null, List.of(), true, null)))).as("client code format")
                .isEqualTo(400);
        long id = ((Number) api.create("local-owner", new AccountAdminController.NewAccount("UP-5", "UPSTOX", null,
                "ab12cd", null, 100_000.0, "FIXED", null, null, List.of(), true, null)).get("id")).longValue();
        assertThat(api.details("local-owner", id)).containsEntry("broker", "UPSTOX").containsEntry("mode", "DRY_RUN")
                .containsEntry("clientId", "AB12CD").containsEntry("credentialProfile", "UPSTOX-1");
        assertThat(status(() -> api.create("local-owner", new AccountAdminController.NewAccount("KOTAK-1", "KOTAK_NEO",
                "DRY_RUN", "KX1234", null, 100_000.0, "FIXED", null, null, List.of(), true, null))))
                .as("no Kotak app in the workspace").isEqualTo(400);
    }

    @Test
    void settingsChangeTheAccountAreAuditedAndStayOffLive() {
        long id = ((Number) api.create("local-owner", zerodha("ZERODHA-3", "AB2345", 200_000, 20_000.0)).get("id")).longValue();
        Map<String, Object> after = api.settings("local-owner", id, new AccountAdminController.Settings(300_000.0, "COMPOUNDING",
                25_000.0, null, null, false, null, List.of("ma-cross")));
        assertThat(after).containsEntry("allocatedCapital", 300_000.0).containsEntry("equityMode", "COMPOUNDING")
                .containsEntry("dailyLossLimit", 25_000.0).containsEntry("enabled", false);
        assertThat(jdbc.queryForList("select strategy_id from acct.strategy_subscription where broker_account_id = ? and enabled",
                String.class, id)).containsExactly("ma-cross");
        assertThat(api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, true, null, null, null,
                null))).containsEntry("dailyLossLimit", null);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'ACCOUNT_SETTINGS'", Integer.class, id)).isEqualTo(2);

        assertThat(status(() -> api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null,
                "LIVE", null, null, null)))).isEqualTo(400);
        assertThat(status(() -> api.settings("local-owner", id, new AccountAdminController.Settings(null, null, 400_000.0, null,
                null, null, null, null)))).as("loss over the allocation").isEqualTo(400);
        assertThat(status(() -> api.settings("kc-trader", id, new AccountAdminController.Settings(1.0, null, null, null, null,
                null, null, null)))).isEqualTo(403);
        assertThat(status(() -> api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null, null,
                null, null, null)))).as("nothing to change").isEqualTo(400);
    }

    /**
     * User 9 Dec 2026: "which ever having the capital 1 lac or less should use the same" (follower-risk v32, the
     * small-account pool): a real account created at Rs 1 L or less starts on v32; one saved at Rs 1 L or less on an older
     * file moves to v32 (audited SMALL_ACCOUNT_POOL, in the settings audit too); a larger one, a later file and a PAPER
     * book stay as they are, and an account raised above Rs 1 L keeps v32 (it trades as v31 above it).
     */
    @Test
    void anAccountOfOneLakhOrLessIsPutOnTheSmallAccountPool() {
        long small = idOf(api.create("local-owner", zerodha("SMALL-1", "QZ7001", 50_000, null)));
        assertThat(api.details("local-owner", small).get("riskFile").toString()).endsWith("follower-risk.v32.yaml");
        assertThat(jdbc.queryForObject("select detail ->> 'riskFile' from exec.audit_log where broker_account_id = ? and "
                + "action = 'ACCOUNT_CREATED'", String.class, small)).endsWith("follower-risk.v32.yaml");
        long big = idOf(api.create("local-owner", zerodha("BIG-1", "QZ7002", 150_000, null)));
        assertThat(api.details("local-owner", big).get("riskFile").toString()).endsWith("follower-risk.v3.yaml");

        // lowered to Rs 1 L: moves (and the setting is the account's)
        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v9.yaml' where id = ?", big);
        api.settings("local-owner", big, new AccountAdminController.Settings(100_000.0, null, null, null, null, null, null,
                null, null));
        assertThat(api.details("local-owner", big).get("riskFile")).isEqualTo("../config/risk/follower-risk.v32.yaml");
        assertThat(jdbc.queryForObject("select detail ->> 'riskFileBefore' from exec.audit_log where broker_account_id = ? "
                + "and action = 'SMALL_ACCOUNT_POOL'", String.class, big)).isEqualTo("../config/risk/follower-risk.v9.yaml");
        assertThat(jdbc.queryForObject("select detail ->> 'riskFile' from exec.audit_log where broker_account_id = ? and "
                + "action = 'ACCOUNT_SETTINGS' order by id desc limit 1", String.class, big))
                .isEqualTo("../config/risk/follower-risk.v32.yaml");
        // raised above Rs 1 L: stays on v32 (the pool is off above it)
        api.settings("local-owner", big, new AccountAdminController.Settings(300_000.0, null, null, null, null, null, null,
                null, null));
        assertThat(api.details("local-owner", big).get("riskFile")).isEqualTo("../config/risk/follower-risk.v32.yaml");

        // any save of a small account on an older file moves it, not only a capital change
        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v29.yaml' where id = ?", small);
        api.settings("local-owner", small, new AccountAdminController.Settings(null, null, 5_000.0, null, null, null, null,
                null, null));
        assertThat(api.details("local-owner", small).get("riskFile")).isEqualTo("../config/risk/follower-risk.v32.yaml");
        // a later file is left as chosen
        jdbc.update("update acct.broker_account set risk_file = '../config/risk/follower-risk.v33.yaml' where id = ?", small);
        api.settings("local-owner", small, new AccountAdminController.Settings(60_000.0, null, null, null, null, null, null,
                null, null));
        assertThat(api.details("local-owner", small).get("riskFile")).isEqualTo("../config/risk/follower-risk.v33.yaml");

        // a PAPER book is not a broker account: as created
        long paper = idOf(api.create("local-owner", new AccountAdminController.NewAccount("SMALL-PAPER", "PAPER", null, null,
                null, 50_000.0, "FIXED", null, null, List.of(), true, null)));
        assertThat(api.details("local-owner", paper).get("riskFile").toString()).endsWith("follower-risk.v3.yaml");
        for (long id : new long[] {small, big, paper}) {
            api.settings("local-owner", id, new AccountAdminController.Settings(null, null, null, null, null, false, null,
                    null, null));
        }
    }

    @Test
    void anotherTenantsAccountIsNotFound() {
        assertThat(status(() -> api.details("local-owner", otherTenantAccount))).isEqualTo(404);
        assertThat(status(() -> api.positions("local-owner", otherTenantAccount, null))).isEqualTo(404);
        assertThat(status(() -> api.settings("local-owner", otherTenantAccount, new AccountAdminController.Settings(1.0, null,
                null, null, null, null, null, null)))).isEqualTo(404);
        assertThat(api.details("kc-other", otherTenantAccount)).containsEntry("name", "OTHER-1");
    }
}
