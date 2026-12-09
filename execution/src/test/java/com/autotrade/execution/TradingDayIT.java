package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Trader workspaces (V29): the day's broker and its PAPER/LIVE switch decide where a DAILY_SWITCH workspace's entries go,
 * as of each decision's time, once per decision; exits and adds reach whoever holds the position; idle real accounts get
 * no turn; a lost session sends the day back to PAPER; the member's kill switch and LIVE loss limit; ACCOUNT_MODE
 * workspaces unchanged.
 */
@Testcontainers(disabledWithoutDocker = true)
class TradingDayIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 20);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static int seq;

    @BeforeAll
    static void start() {
        IstMidnight.awaitClear();            // the TradingDay.today() tests read the database clock: never across midnight
        postgres = new PostgreSQLContainer(TIMESCALE);
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        config.setMaximumPoolSize(8);
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    /** A workspace: the owner's signal group shared with a DAILY_SWITCH member tenant holding a real broker account. */
    private record Workspace(long group, long tenant, long member, long real, long twin) {
    }

    private static Workspace workspace(String name, LocalDate day, boolean liveEligible) {
        AccountStore accounts = new AccountStore(dataSource);
        long owner = accounts.ensureTenant("owner-" + name);
        long ownerUser = accounts.ensureUser("kc-owner-" + name, "owner");
        accounts.ensureMembership(owner, ownerUser, "ADMIN");
        long signal = accounts.ensureSignalSourceAccount(owner, ownerUser, "SIG-" + name, 500_000, day,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(owner, "SET-" + name, signal);
        long tenant = accounts.ensureTenant("family-" + name);
        long member = accounts.ensureUser("kc-" + name, name);
        accounts.ensureMembership(tenant, member, "OWNER");
        accounts.shareCopyGroup(group, tenant, ownerUser);
        jdbc.update("update acct.tenant set trading_control = 'DAILY_SWITCH' where id = ?", tenant);
        long real = accounts.createFollowerAccount(tenant, member, name + " Zerodha", BrokerType.ZERODHA, TradeMode.PAPER,
                300_000, EquityMode.FIXED, day, "../config/risk/follower-risk.v7.yaml", 0);
        long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, "
                + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', 'USER_PRIVATE', ?, 'env:KITE_K', 'env:KITE_S') "
                + "returning id", Long.class, tenant, "app-" + name);
        // one enabled account per broker client (V50): each workspace its own client id
        jdbc.update("update acct.broker_account set credential_profile_id = ?, external_broker_user_id = ? "
                + "where id = ?", profile, String.format("AB%04d", real % 10_000), real);
        if (liveEligible) {
            jdbc.update("update acct.broker_account set trade_mode = 'LIVE', live_trading_enabled = true, "
                    + "connection_status = 'ACTIVE' where id = ?", real);
            // the day's login, before any LIVE switch of the tests (LIVE counts only when switched during the session):
            // 08:00 on the day, or for today 10 minutes before the wall clock when that is earlier (25 Nov 2026: 08:00
            // of today lay ahead of the database's clock before 08:00 IST, so every LIVE switch "preceded" the login)
            Instant login = ist(day, "08:00:00");
            if (Instant.now().minusSeconds(600).isBefore(login)) {
                login = Instant.now().minusSeconds(600);
            }
            jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status, "
                    + "created_at) values (?, 'session-file:kite-x.token', ?, now() + interval '1 day', 'ACTIVE', ?)", real,
                    Timestamp.from(login), Timestamp.from(login));
        }
        new FanOut(dataSource).subscribe(group, real, List.of("ma-cross"), 1.0);
        long twin = accounts.ensurePaperTwin(real);
        accounts.syncPaperTwin(real);
        // subscribed well before the workspace's day: anchored to that day, not to now() (19 Nov 2026: now() - 30 days
        // fell on DAY itself mid-session, so the fixed-DAY entries came "before" their subscription and never fanned out)
        jdbc.update("update acct.strategy_subscription set enabled_at = cast(? as timestamptz) - interval '30 days' "
                + "where copy_group_id = ?", Timestamp.from(ist(day, "00:00:00")), group);
        jdbc.update("update acct.tenant set default_broker_account_id = ? where id = ?", real, tenant);
        // a default the workspace has had all along (V44: a default counts from its change, -infinity for old ones)
        jdbc.update("update acct.tenant set default_since = '-infinity' where id = ?", tenant);
        return new Workspace(group, tenant, member, real, twin);
    }

    private static Instant ist(LocalDate day, String time) {
        return LocalDateTime.of(day, java.time.LocalTime.parse(time)).atZone(IST).toInstant();
    }

    private static void event(Workspace w, Long account, String mode, Instant at) {
        jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason, changed_by, changed_at) "
                + "values (?, ?, ?, 'IT', ?, ?)", w.tenant(), account, mode, w.member(), Timestamp.from(at));
    }

    private static void decide(Workspace w, LocalDate day, Instant at, SignalDecision.Action action) {
        seq++;
        new SignalDecisionStore(dataSource).insert(new SignalDecision(w.group(), 9300, day, at, "ma-cross", 2, "NIFTY",
                action, "CE", null, "CONFIRMED", action.name(), 77, null, "NIFTY 23000 CE", 65, 100, 100_000, 500_000, 10,
                "TD:" + seq, Map.of("strategy_lots", 1.0, "intended_lots", 1.0)));
    }

    /** account:mode of the workspace's intents for one action, in decision order. */
    private static List<String> intents(Workspace w, String action) {
        return jdbc.queryForList("select case when i.broker_account_id = ? then 'REAL' else 'TWIN' end || ':' "
                + "|| i.execution_mode from exec.trade_intent i join exec.trade_batch b on b.id = i.trade_batch_id "
                + "join exec.signal_decision d on d.id = b.signal_decision_id where i.tenant_id = ? and d.action = ? "
                + "order by d.decided_at, i.broker_account_id", String.class, w.real(), w.tenant(), action);
    }

    @Test
    void entriesFollowTheDaysSwitchAsOfTheirDecisionTimeAndExitsReachBothAccounts() {
        Workspace w = workspace("asha", DAY, true);
        FanOut fanOut = new FanOut(dataSource);
        // no event: the default broker, PAPER -> the twin
        decide(w, DAY, ist(DAY, "09:40:00"), SignalDecision.Action.ENTER);
        // LIVE from 10:00: a decision at 09:59:59 (fanned out late) stays PAPER, one at 10:05 goes to the broker
        event(w, w.real(), "LIVE", ist(DAY, "10:00:00"));
        decide(w, DAY, ist(DAY, "09:59:59"), SignalDecision.Action.ENTER);
        decide(w, DAY, ist(DAY, "10:05:00"), SignalDecision.Action.ENTER);
        // back to PAPER at 10:20; Off at 10:40
        event(w, w.real(), "PAPER", ist(DAY, "10:20:00"));
        decide(w, DAY, ist(DAY, "10:25:00"), SignalDecision.Action.ENTER);
        event(w, null, "PAPER", ist(DAY, "10:40:00"));
        decide(w, DAY, ist(DAY, "10:45:00"), SignalDecision.Action.ENTER);
        decide(w, DAY, ist(DAY, "10:30:00"), SignalDecision.Action.EXIT);
        fanOut.fanOut(w.group(), DAY);

        assertThat(intents(w, "ENTER")).containsExactly("TWIN:PAPER", "TWIN:PAPER", "REAL:LIVE", "TWIN:PAPER");
        assertThat(intents(w, "EXIT")).containsExactlyInAnyOrder("REAL:LIVE", "TWIN:PAPER");

        // a re-run (every tick) adds nothing, even after a later event that would point the 09:40 entry elsewhere
        event(w, w.real(), "LIVE", ist(DAY, "09:30:00"));
        assertThat(fanOut.fanOut(w.group(), DAY)).isZero();
        assertThat(intents(w, "ENTER")).hasSize(4);
    }

    @Test
    void liveFallsBackToTheTwinWithoutASessionOrEligibilityAndADayStartsPaper() {
        Workspace w = workspace("bina", DAY, true);
        TradingDay td = new TradingDay(dataSource);
        event(w, w.real(), "LIVE", ist(DAY, "10:00:00"));
        assertThat(td.entryTarget(w.tenant(), ist(DAY, "10:01:00"))).isEqualTo(w.real());
        jdbc.update("update acct.broker_account set connection_status = 'TOKEN_EXPIRED' where id = ?", w.real());
        assertThat(td.entryTarget(w.tenant(), ist(DAY, "10:01:00"))).isEqualTo(w.twin());
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", w.real());
        // the next day: the broker carries over, the mode does not
        TradingDay.State next = td.state(w.tenant(), ist(DAY.plusDays(1), "09:20:00"));
        assertThat(next.brokerAccountId()).isEqualTo(w.real());
        assertThat(next.mode()).isEqualTo(TradingDay.Mode.PAPER);
        assertThat(td.entryTarget(w.tenant(), ist(DAY.plusDays(1), "09:20:00"))).isEqualTo(w.twin());
        // a broker that is not LIVE-eligible is PAPER whatever the switch says
        Workspace v = workspace("chitra", DAY, false);
        event(v, v.real(), "LIVE", ist(DAY, "10:00:00"));
        assertThat(td.entryTarget(v.tenant(), ist(DAY, "10:01:00"))).isEqualTo(v.twin());
        // Off and nothing chosen: no target
        event(v, null, "PAPER", ist(DAY, "11:00:00"));
        assertThat(td.entryTarget(v.tenant(), ist(DAY, "11:01:00"))).isNull();
        jdbc.update("update acct.tenant set default_broker_account_id = null where id = ?", v.tenant());
        assertThat(td.entryTarget(v.tenant(), ist(DAY, "09:00:00"))).isNull();
    }

    @Test
    void anAccountModeWorkspaceIsUnchanged() {
        Workspace w = workspace("deepa", DAY, true);
        jdbc.update("update acct.tenant set trading_control = 'ACCOUNT_MODE' where id = ?", w.tenant());
        decide(w, DAY, ist(DAY, "09:45:00"), SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), DAY);
        assertThat(intents(w, "ENTER")).containsExactlyInAnyOrder("REAL:LIVE", "TWIN:PAPER");
        assertThat(new TradingDay(dataSource).idle(new AccountStore(dataSource).byId(w.real()).orElseThrow())).isFalse();
    }

    /**
     * User 9 Dec 2026: a LIVE account's free funds at its broker are kept in exec.broker_funds_reading (what a capital
     * raise is checked against), read at most once a minute per account; a failed read never fails the turn.
     */
    @Test
    void theBrokersFundsAreRecordedAtMostOnceAMinuteAndAFailedReadIsHarmless() {
        Workspace w = workspace("funda", TradingDay.today(), true);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        java.util.concurrent.atomic.AtomicReference<Object> funds = new java.util.concurrent.atomic.AtomicReference<>(
                54_321.456);
        java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();
        com.autotrade.broker.BrokerConnection connection = (com.autotrade.broker.BrokerConnection) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(), new Class<?>[] {com.autotrade.broker.BrokerConnection.class},
                        (proxy, method, args) -> {
                            if (!method.getName().equals("availableFunds")) {
                                throw new UnsupportedOperationException(method.getName());
                            }
                            reads.incrementAndGet();
                            if (funds.get() instanceof RuntimeException e) {
                                throw e;
                            }
                            return funds.get();
                        });
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-TD", costs, none, 1e9)) {
            loop.recordFunds(real, connection);
            assertThat(reading(w.real())).isEqualTo("54321.46");
            funds.set(10_000.0);
            loop.recordFunds(real, connection);
            assertThat(reads.get()).as("once a minute").isEqualTo(1);
            assertThat(reading(w.real())).isEqualTo("54321.46");
        }
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-TD", costs, none, 1e9)) {
            funds.set(new com.autotrade.broker.BrokerException(com.autotrade.broker.BrokerException.Kind.RETRYABLE, "busy"));
            loop.recordFunds(real, connection);
            assertThat(reading(w.real())).as("a failed read keeps the older reading").isEqualTo("54321.46");
        }
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-TD", costs, none, 1e9)) {
            funds.set(new IllegalStateException("bad answer"));
            loop.recordFunds(real, connection);
            funds.set(61_000.0);
            loop.recordFunds(real, connection);
            assertThat(reading(w.real())).as("the minute counts from the failed try").isEqualTo("54321.46");
        }
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-TD", costs, none, 1e9)) {
            loop.recordFunds(real, connection);
            assertThat(reading(w.real())).as("overwritten by the next read").isEqualTo("61000.00");
        }
        assertThat(reads.get()).isEqualTo(4);
    }

    private static String reading(long accountId) {
        return jdbc.queryForObject("select available::text from exec.broker_funds_reading where broker_account_id = ?",
                String.class, accountId);
    }

    @Test
    void anIdleRealAccountGetsNoTurnAndItsExitsAndAddsAreClosed() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("esha", today, true);
        AccountStore accounts = new AccountStore(dataSource);
        TradingDay td = new TradingDay(dataSource);
        BrokerAccount real = accounts.byId(w.real()).orElseThrow();
        // PAPER today (no event): the real account is idle
        assertThat(td.idle(real)).isTrue();
        assertThat(td.idle(accounts.byId(w.twin()).orElseThrow())).isFalse();         // a twin is never idle
        decide(w, today, Instant.now().minusSeconds(5), SignalDecision.Action.EXIT);
        new FanOut(dataSource).fanOut(w.group(), today);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-TD", costs, none, 1e9)) {
            loop.tick(today, 20_000);
            ExecutionLoop.AccountStatus status = loop.status().stream().filter(s -> s.accountId() == w.real()).findFirst()
                    .orElseThrow();
            assertThat(status.state()).isEqualTo("IDLE");
            assertThat(status.lastResult()).contains("1 exit/add closed NOT_HELD");
        }
        assertThat(jdbc.queryForObject("select count(*) from exec.account_lease where broker_account_id = ?", Integer.class,
                w.real())).isZero();
        // the day's LIVE broker (with a session) is not idle; nor is one holding a position
        jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason) values (?, ?, 'LIVE', 'IT')",
                w.tenant(), w.real());
        assertThat(td.idle(real)).isFalse();
        td.append(w.tenant(), w.real(), TradingDay.Mode.PAPER, "IT", null);
        assertThat(td.idle(real)).isTrue();
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? limit 1", Long.class,
                w.real());
        jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, underlying, "
                + "option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, status) values "
                + "(?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 77, 'NIFTY 23000 CE', 65, 100, now(), 'OPEN')", w.tenant(), w.real(),
                intent);
        assertThat(td.idle(real)).isFalse();
    }

    @Test
    void aLostSessionSendsALiveDayBackToPaperOnce() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("farah", today, true);
        TradingDay td = new TradingDay(dataSource);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        td.sessionLost(real, "IT");                                          // PAPER already: nothing
        assertThat(jdbc.queryForObject("select count(*) from acct.trading_day_event where tenant_id = ?", Integer.class,
                w.tenant())).isZero();
        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        td.sessionLost(real, "IT");
        td.sessionLost(real, "IT");                                          // the second loss finds PAPER
        assertThat(jdbc.queryForList("select mode || ':' || reason from acct.trading_day_event where tenant_id = ? "
                + "order by id", String.class, w.tenant())).containsExactly("LIVE:IT", "PAPER:SESSION_LOST");
        assertThat(td.state(w.tenant(), Instant.now()).brokerAccountId()).isEqualTo(w.real());
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'MODE_PAPER_SESSION_LOST'", Integer.class, w.real())).isEqualTo(1);
    }

    @Test
    void theMembersKillSwitchAndLiveLossLimitCoverAllTheirAccounts() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("gita", today, true);
        AccountStore accounts = new AccountStore(dataSource);
        KillSwitches kills = new KillSwitches(dataSource);
        TradingDay td = new TradingDay(dataSource);
        kills.engage(w.tenant(), "TENANT", null, null, null, "member stop", "kc-gita");
        assertThat(kills.engaged(accounts.byId(w.twin()).orElseThrow(), "ma-cross", "NSE_FO|77")).startsWith("TENANT:");
        assertThat(kills.engaged(accounts.byId(w.real()).orElseThrow(), "ma-cross", "NSE_FO|77")).startsWith("TENANT:");
        assertThat(kills.tenantEngaged(w.tenant())).isTrue();
        // another workspace is not touched
        Workspace other = workspace("hema", today, true);
        assertThat(kills.engaged(accounts.byId(other.twin()).orElseThrow(), "ma-cross", "NSE_FO|77")).isNull();

        // loss limit: LIVE positions only, every broker together
        jdbc.update("update acct.tenant set daily_loss_limit = 10000 where id = ?", other.tenant());
        decide(other, today, Instant.now().minusSeconds(90), SignalDecision.Action.ENTER);
        jdbc.update("insert into acct.trading_day_event (tenant_id, broker_account_id, mode, reason, changed_at) values "
                + "(?, ?, 'LIVE', 'IT', now() - interval '1 minute')", other.tenant(), other.real());
        decide(other, today, Instant.now().minusSeconds(20), SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(other.group(), today);
        for (Object[] row : new Object[][] {{other.twin(), "PAPER", -50_000.0}, {other.real(), "LIVE", -6_000.0}}) {
            long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? and "
                    + "execution_mode = ? limit 1", Long.class, row[0], row[1]);
            jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, "
                    + "underlying, option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, closed_at, "
                    + "realised_gross, charges, status) values (?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 77, 'NIFTY 23000 CE', 0, "
                    + "100, now(), now(), ?, 100, 'CLOSED')", other.tenant(), row[0], intent, row[2]);
        }
        assertThat(td.liveNet(other.tenant(), today)).isEqualTo(-6_100.0);           // the paper loss does not count
        assertThat(td.dailyLossReached(other.tenant(), today)).isFalse();
        jdbc.update("update acct.tenant set daily_loss_limit = 6000 where id = ?", other.tenant());
        assertThat(td.dailyLossReached(other.tenant(), today)).isTrue();
        assertThat(td.liveExposure(other.tenant())).isEmpty();
    }

    @Test
    void anEntryIsRefusedWhenTheSwitchMovedAfterItsFanOut() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("jaya", today, true);
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk risk = FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk.v7.yaml"));
        decide(w, today, Instant.now().minusSeconds(10), SignalDecision.Action.ENTER);
        decide(w, today, Instant.now().minusSeconds(5), SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        assertThat(intents(w, "ENTER")).containsExactly("TWIN:PAPER", "TWIN:PAPER");
        BrokerAccount twin = accounts.byId(w.twin()).orElseThrow();
        // the member switched LIVE before the twin ran its intents: both are refused, nothing is bought anywhere
        new TradingDay(dataSource).append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        FollowerSimulator.DayResult result = new FollowerSimulator(dataSource, costs, risk, 1e9).run(twin, w.group(), today);
        assertThat(result.reasons()).containsEntry("REJECTED_TARGET_CHANGED", 2);
        assertThat(jdbc.queryForObject("select count(*) from exec.position where tenant_id = ?", Integer.class, w.tenant()))
                .isZero();
        // back to PAPER: the next entry on the twin runs
        new TradingDay(dataSource).append(w.tenant(), w.real(), TradingDay.Mode.PAPER, "IT", w.member());
        decide(w, today, Instant.now().minusSeconds(1), SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        result = new FollowerSimulator(dataSource, costs, risk, 1e9).run(twin, w.group(), today);
        assertThat(result.executed()).isEqualTo(1);
    }

    /**
     * Fix 2 (23 Nov 2026): an entry the real account's broker could not take (its session lost while LIVE) is refused there
     * and made again for the paper twin, which takes it; before, it was lost to both (myzerodha's etr 12:06 entry).
     */
    @Test
    void anEntryTheBrokerCouldNotTakeIsMadeAgainForThePaperTwin() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("nila", today, true);
        jdbc.update("update acct.broker_session set created_at = now() - interval '2 minutes' where broker_account_id = ?",
                w.real());
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk risk = FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk.v7.yaml"));
        TradingDay td = new TradingDay(dataSource);
        event(w, w.real(), "LIVE", Instant.now().minusSeconds(60));       // switched LIVE a minute ago
        decide(w, today, Instant.now().minusSeconds(5), SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        assertThat(intents(w, "ENTER")).containsExactly("REAL:LIVE");
        // the session goes before the real account runs it: the day goes back to PAPER
        BrokerAccount real = accounts.byId(w.real()).orElseThrow();
        new KillSwitches(dataSource).loseSession(real, "IT", Map.of("message", "TokenException"));
        assertThat(td.sessionLost(real, "IT")).isTrue();
        FollowerVenue broker = new FollowerVenue() {
            public boolean broker() {
                return true;
            }

            public boolean live() {
                return true;
            }

            public Fill execute(OrderSpec order) {
                throw new AssertionError("nothing is sent to a broker whose session is lost");
            }

            public double funds(BrokerAccount account) {
                return 1e9;
            }
        };
        FollowerSimulator.DayResult onReal = new FollowerSimulator(dataSource, costs, risk, broker, null)
                .run(accounts.byId(w.real()).orElseThrow(), w.group(), today);
        assertThat(onReal.reasons()).containsEntry("REJECTED_BROKER_SESSION", 1);
        assertThat(intents(w, "ENTER")).containsExactly("REAL:LIVE", "TWIN:PAPER");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'ENTRY_TO_PAPER_TWIN'", Integer.class, w.real())).isEqualTo(1);
        // the twin takes it on its own turn; running the real account again makes no second copy
        new FollowerSimulator(dataSource, costs, risk, broker, null).run(accounts.byId(w.real()).orElseThrow(), w.group(),
                today);
        assertThat(intents(w, "ENTER")).hasSize(2);
        FollowerSimulator.DayResult onTwin = new FollowerSimulator(dataSource, costs, risk, 1e9)
                .run(accounts.byId(w.twin()).orElseThrow(), w.group(), today);
        assertThat(onTwin.executed()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ?", Integer.class,
                w.twin())).isEqualTo(1);

    }

    /**
     * Fix 4 (23 Nov 2026): on follower-risk v19 a paper twin's entry fills as a real one would on the captured book: one
     * whose ask ran away (as on 23 Nov 11:03) is NOT_FILLED with a cancelled order row; one whose ask held fills at it.
     */
    @Test
    void aV19TwinsEntryFillsOnTheCapturedBookOrNotAtAll() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("ira", today, true);
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk v19 = FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk.v19.yaml"));
        assertThat(v19.paperFill()).isNotNull();
        Instant ran = Instant.now().minusSeconds(120), held = Instant.now().minusSeconds(60);
        tick(77, ran.minusMillis(300), 100.00);
        tick(77, ran.plusMillis(200), 103.00);                 // gone above the limit (100.20) before it arrives
        tick(77, held.minusMillis(300), 100.00);
        tick(77, held.plusMillis(400), 100.10);                // still within the limit on arrival
        decide(w, today, ran, SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        FollowerSimulator.DayResult first = new FollowerSimulator(dataSource, costs, v19, 1e9)
                .run(accounts.byId(w.twin()).orElseThrow(), w.group(), today);
        assertThat(first.reasons()).containsEntry("REJECTED_NOT_FILLED", 1);
        assertThat(jdbc.queryForObject("select status || ':' || raw_status || ':' || quantity_filled from "
                + "exec.order_execution where broker_account_id = ?", String.class, w.twin()))
                .isEqualTo("CANCELLED:PAPER_SIMULATED:0");
        decide(w, today, held, SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        FollowerSimulator.DayResult second = new FollowerSimulator(dataSource, costs, v19, 1e9)
                .run(accounts.byId(w.twin()).orElseThrow(), w.group(), today);
        assertThat(second.executed()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select average_entry from exec.position where broker_account_id = ?", Double.class,
                w.twin())).isEqualTo(100.10);
    }

    private static void tick(long token, Instant at, double ask) {
        jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, "
                + "symbol, expiry, strike, option_type, lot_size, ltp, bid_px, bid_qty, bid_orders, ask_px, ask_qty, "
                + "ask_orders, analytics_complete, depth_complete) values (1, ?, 'NIFTY', ?, 1, ?, 'NIFTY 23000 CE', ?, 23000, "
                + "'CE', 65, ?, array[?]::float8[], '{650}', '{3}', array[?]::float8[], '{650}', '{3}', false, true)",
                TradingDay.today(), Timestamp.from(at), token, TradingDay.today().plusDays(2), ask, ask - 0.1, ask);
    }

    /** Review 23 Nov 2026: an entry refused past the LIVE entry age is never handed to the twin (late, at an old price). */
    @Test
    void aLateRefusedEntryIsNotHandedToTheTwin() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("omar", today, true);
        jdbc.update("update acct.broker_session set created_at = now() - interval '10 minutes' where broker_account_id = ?",
                w.real());
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk risk = FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk.v7.yaml"));
        event(w, w.real(), "LIVE", Instant.now().minusSeconds(300));
        decide(w, today, Instant.now().minus(FollowerSimulator.LIVE_ENTRY_MAX_AGE).minusSeconds(30),
                SignalDecision.Action.ENTER);
        new FanOut(dataSource).fanOut(w.group(), today);
        assertThat(intents(w, "ENTER")).containsExactly("REAL:LIVE");
        BrokerAccount real = accounts.byId(w.real()).orElseThrow();
        new KillSwitches(dataSource).loseSession(real, "IT", Map.of("message", "TokenException"));
        new TradingDay(dataSource).sessionLost(real, "IT");
        FollowerVenue broker = new FollowerVenue() {
            public boolean broker() {
                return true;
            }

            public boolean live() {
                return true;
            }

            public Fill execute(OrderSpec order) {
                throw new AssertionError("nothing is sent");
            }

            public double funds(BrokerAccount account) {
                return 1e9;
            }
        };
        new FollowerSimulator(dataSource, costs, risk, broker, null).run(accounts.byId(w.real()).orElseThrow(), w.group(),
                today);
        assertThat(intents(w, "ENTER")).containsExactly("REAL:LIVE");
    }

    /** Fix 3 (23 Nov 2026): no market data sends a LIVE day back to PAPER said as what it is; the session stays valid. */
    @Test
    void noMarketDataSendsALiveDayBackToPaperWithoutLosingTheSession() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("zoya", today, true);
        TradingDay td = new TradingDay(dataSource);
        KillSwitches kills = new KillSwitches(dataSource);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        assertThat(td.noMarketData(real, "IT")).isTrue();
        assertThat(td.noMarketData(real, "IT")).as("PAPER already").isFalse();
        assertThat(kills.noMarketData(real, "IT", Map.of("message", "NO_MARKET_DATA"))).isTrue();
        assertThat(kills.noMarketData(real, "IT", Map.of("message", "NO_MARKET_DATA"))).as("once a day").isFalse();
        assertThat(jdbc.queryForList("select mode || ':' || reason from acct.trading_day_event where tenant_id = ? "
                + "order by id", String.class, w.tenant())).containsExactly("LIVE:IT", "PAPER:NO_MARKET_DATA");
        assertThat(jdbc.queryForList("select action from exec.audit_log where broker_account_id = ? order by id",
                String.class, w.real())).containsExactly("MODE_PAPER_NO_MARKET_DATA", "NO_MARKET_DATA");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                w.real())).as("a new login would change nothing: the session is left as it is").isEqualTo("ACTIVE");
        // My accounts' route line (23 Nov 2026): why it takes no entries, in plain words
        assertThat(td.notTargetReason(real)).isEqualTo("PAPER today: its paper twin takes the entries");
        td.append(w.tenant(), null, TradingDay.Mode.PAPER, "IT", w.member());
        assertThat(td.notTargetReason(real)).isEqualTo("trading is Off today");
    }

    /** Code review 7 Nov 2026: an add fanned out to an idle LIVE-eligible account keeps it idle and is closed. */
    @Test
    void anAddToAnIdleLiveEligibleAccountDoesNotWakeIt() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("kavya", today, true);
        TradingDay td = new TradingDay(dataSource);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        decide(w, today, Instant.now().minusSeconds(3), SignalDecision.Action.ADD);
        new FanOut(dataSource).fanOut(w.group(), today);
        assertThat(jdbc.queryForObject("select execution_mode from exec.trade_intent where broker_account_id = ?",
                String.class, w.real())).isEqualTo("LIVE");
        assertThat(td.idle(real)).as("a pending add does not count").isTrue();
        assertThat(td.closeIdleIntents(w.real())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select state || ':' || reject_code from exec.trade_intent where broker_account_id = ?",
                String.class, w.real())).isEqualTo("SKIPPED:NOT_HELD");
        // a LIVE entry left over from another day does not keep it awake either
        jdbc.update("update exec.trade_intent set state = 'CREATED', action = 'ENTER', created_at = now() - interval "
                + "'2 days' where broker_account_id = ?", w.real());
        assertThat(td.idle(real)).isTrue();
    }

    /** Code review 7 Nov 2026: after a lost session and a new login, the day is PAPER until switched LIVE again. */
    @Test
    void aReloginAfterALostSessionIsPaperUntilSwitchedAgainAndABrokerChangeIsNeverUndone() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("lalita", today, true);
        TradingDay td = new TradingDay(dataSource);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        assertThat(td.entryTargetNow(w.tenant())).isEqualTo(w.real());
        // a new session (a re-login) without a new switch: the old LIVE switch does not carry into it
        jdbc.update("update acct.broker_session set status = 'EXPIRED' where broker_account_id = ?", w.real());
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) values "
                + "(?, 'session-file:kite-y.token', now(), now() + interval '1 day', 'ACTIVE')", w.real());
        assertThat(td.entryTargetNow(w.tenant())).isEqualTo(w.twin());
        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        assertThat(td.entryTargetNow(w.tenant())).isEqualTo(w.real());
        // the member changes broker; a session-lost report for the old broker arriving after it changes nothing
        Long other = new AccountStore(dataSource).createFollowerAccount(w.tenant(), w.member(), "lalita Upstox",
                BrokerType.UPSTOX, TradeMode.PAPER, 100_000, EquityMode.FIXED, today, "x", 0);
        new AccountStore(dataSource).ensurePaperTwin(other);
        td.append(w.tenant(), other, TradingDay.Mode.PAPER, "BROKER", w.member());
        td.sessionLost(real, "IT");
        assertThat(td.stateNow(w.tenant()).brokerAccountId()).isEqualTo(other);
        // a disabled member's LIVE day goes back to PAPER
        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "IT", w.member());
        assertThat(td.personDisabled(w.member(), "IT")).containsExactly(w.tenant());
        assertThat(td.stateNow(w.tenant()).mode()).isEqualTo(TradingDay.Mode.PAPER);
        assertThat(td.stateNow(w.tenant()).brokerAccountId()).isEqualTo(w.real());
    }

    /**
     * Second review, 7 Nov 2026: a LIVE switch committing while the session-lost fallback waits for the workspace's lock
     * is seen (clock_timestamp, not the transaction's start) and sent back to PAPER; a new session records PAPER.
     */
    @Test
    void aSwitchCommittedWhileTheFallbackWaitsIsSeenAndANewSessionRecordsPaper() throws Exception {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("meera", today, true);
        TradingDay td = new TradingDay(dataSource);
        BrokerAccount real = new AccountStore(dataSource).byId(w.real()).orElseThrow();
        org.springframework.transaction.support.TransactionTemplate tx = new org.springframework.transaction.support
                .TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        java.util.concurrent.CountDownLatch locked = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread person = Thread.ofPlatform().start(() -> tx.executeWithoutResult(t -> {
            td.lock(w.tenant());                                     // the HTTP switch holds the lock ...
            locked.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "SWITCH", w.member());     // ... and commits LIVE
        }));
        locked.await();
        java.util.concurrent.Future<?> fallback = java.util.concurrent.Executors.newSingleThreadExecutor()
                .submit(() -> td.sessionLost(real, "IT"));          // the worker's fallback starts its wait now
        Thread.sleep(300);
        release.countDown();
        person.join();
        fallback.get(10, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(jdbc.queryForList("select mode || ':' || reason from acct.trading_day_event where tenant_id = ? order by id",
                String.class, w.tenant())).containsExactly("LIVE:SWITCH", "PAPER:SESSION_LOST");

        td.append(w.tenant(), w.real(), TradingDay.Mode.LIVE, "SWITCH", w.member());
        assertThat(td.sessionStarted(real, "IT")).isTrue();
        assertThat(td.stateNow(w.tenant()).mode()).isEqualTo(TradingDay.Mode.PAPER);
        assertThat(td.sessionStarted(real, "IT")).as("PAPER already: nothing").isFalse();
    }

    @Test
    void aTwinKeepsInStepWithItsRealAccount() {
        Workspace w = workspace("indu", DAY, false);
        AccountStore accounts = new AccountStore(dataSource);
        jdbc.update("update acct.broker_account set allocated_capital = 450000, daily_loss_limit = 9000 where id = ?", w.real());
        new FanOut(dataSource).subscribe(w.group(), w.real(), List.of("early-confirm-runner"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled = false where broker_account_id = ? and strategy_id = "
                + "'ma-cross'", w.real());
        accounts.syncPaperTwin(w.real());
        BrokerAccount twin = accounts.byId(w.twin()).orElseThrow();
        assertThat(twin.allocatedCapital()).isEqualTo(450_000);
        assertThat(twin.brokerType()).isEqualTo(BrokerType.PAPER);
        assertThat(twin.displayName()).isEqualTo("indu Zerodha paper");
        assertThat(jdbc.queryForList("select strategy_id || ':' || enabled from acct.strategy_subscription where "
                + "broker_account_id = ? order by strategy_id", String.class, w.twin()))
                .containsExactly("early-confirm-runner:true", "ma-cross:false");
        assertThat(accounts.ensurePaperTwin(w.real())).isEqualTo(w.twin());               // once
    }

    /**
     * 17 Nov 2026 (family-satyatrader): the workspace's first switch, at 10:24, moved its default broker from an account
     * with no strategies to one with them; the as-of target of the 09:21 entries (no event before them: the default as
     * it is now) became the new twin, and the next fan-out bought them an hour late at the 09:21 price, one of them
     * already exited by the strategy at 09:36. An entry whose batch predates a switch gets no intent after it.
     */
    @Test
    void aFirstSwitchNeverHandsEarlierEntriesToTheNewBroker() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("ravi", today, false);
        AccountStore accounts = new AccountStore(dataSource);
        long upstox = accounts.createFollowerAccount(w.tenant(), w.member(), "ravi Upstox", BrokerType.UPSTOX,
                TradeMode.PAPER, 30_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v7.yaml", 0);
        accounts.ensurePaperTwin(upstox);
        jdbc.update("update acct.tenant set default_broker_account_id = ? where id = ?", upstox, w.tenant());
        jdbc.update("update acct.tenant set default_since = '-infinity' where id = ?", w.tenant());
        assertThat(jdbc.queryForObject("select count(*) from acct.trading_day_event where tenant_id = ?", Integer.class,
                w.tenant())).isZero();
        FanOut fanOut = new FanOut(dataSource);
        decide(w, today, Instant.now().minusSeconds(60), SignalDecision.Action.ENTER);
        decide(w, today, Instant.now().minusSeconds(30), SignalDecision.Action.EXIT);
        fanOut.fanOut(w.group(), today);
        assertThat(intents(w, "ENTER")).as("the default broker subscribes to nothing").isEmpty();
        assertThat(intents(w, "EXIT")).containsExactlyInAnyOrder("REAL:PAPER", "TWIN:PAPER");

        // the member's first switch, as WorkspaceController.broker does it: the event and the new default
        new TradingDay(dataSource).append(w.tenant(), w.real(), TradingDay.Mode.PAPER, "BROKER", w.member());
        jdbc.update("update acct.tenant set default_broker_account_id = ? where id = ?", w.real(), w.tenant());
        assertThat(jdbc.queryForObject("select acct.entry_target(?, now() - interval '60 seconds')", Long.class,
                w.tenant())).as("V44: a default changed now does not rewrite the morning (unknown before it: Off)").isNull();
        assertThat(jdbc.queryForObject("select acct.entry_target(?, now())", Long.class, w.tenant())).isEqualTo(w.twin());
        assertThat(fanOut.fanOut(w.group(), today)).isZero();
        assertThat(intents(w, "ENTER")).isEmpty();

        // an entry after the switch goes to the new broker's twin
        decide(w, today, Instant.now().plusMillis(5), SignalDecision.Action.ENTER);
        assertThat(fanOut.fanOut(w.group(), today)).isEqualTo(1);
        assertThat(intents(w, "ENTER")).containsExactly("TWIN:PAPER");
    }

    /** Review 17 Nov 2026: an entry the switch rule holds back is audited once (ENTRY_DROPPED_SWITCH), never in silence. */
    @Test
    void anEntryHeldBackBySwitchIsAuditedOnce() {
        LocalDate today = TradingDay.today();
        Workspace w = workspace("ana", today, false);
        FanOut fanOut = new FanOut(dataSource);
        jdbc.update("update acct.broker_account set enabled = false where id = ?", w.twin());    // no account takes it now
        decide(w, today, Instant.now().minusSeconds(60), SignalDecision.Action.ENTER);
        fanOut.fanOut(w.group(), today);
        assertThat(intents(w, "ENTER")).isEmpty();
        // the member switches, then the twin is on again: the earlier entry is not made late, and that is said once
        new TradingDay(dataSource).append(w.tenant(), w.real(), TradingDay.Mode.PAPER, "BROKER", w.member());
        jdbc.update("update acct.broker_account set enabled = true where id = ?", w.twin());
        assertThat(fanOut.fanOut(w.group(), today)).isZero();
        fanOut.fanOut(w.group(), today);
        assertThat(jdbc.queryForList("select broker_account_id || ':' || (detail->>'strategy') from exec.audit_log "
                + "where tenant_id = ? and action = 'ENTRY_DROPPED_SWITCH'", String.class, w.tenant()))
                .containsExactly(w.twin() + ":ma-cross");
        assertThat(intents(w, "ENTER")).isEmpty();
    }
}
