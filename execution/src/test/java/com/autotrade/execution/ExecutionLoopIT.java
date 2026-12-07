package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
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
import com.autotrade.zerodha.KiteSimulator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/** L1 workers on the real schema: incremental ticks, one worker per account (lease), takeover with a new epoch. */
@Testcontainers(disabledWithoutDocker = true)
class ExecutionLoopIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 16);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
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

    private static Instant ist(String time) {
        return LocalDateTime.parse("2026-10-16T" + time).atZone(ZoneId.of("Asia/Kolkata")).toInstant();
    }

    private static SignalDecision decision(long group, int seq, String time, SignalDecision.Action action, double price) {
        return new SignalDecision(group, 9100, DAY, ist(time), "opening-drive", 2, "NIFTY", action, "CE", null,
                "CONFIRMED", action.name(), 77, null, "NIFTY 23000 CE", 65, price, 100_000, 500_000, 10, "W:" + seq,
                Map.of("strategy_lots", 1.0, "intended_lots", 1.0));
    }

    @Test
    void oneWorkerPerAccountIncrementalTicksAndATakeoverWithTheNextEpoch() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-1", 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "LIVE-SET", signal);
        long follower = accounts.ensureFollowerAccount(tenant, owner, "DRY-W", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, "../config/risk/follower-risk.v2.yaml", 100);
        new FanOut(dataSource).subscribe(group, follower, List.of("opening-drive"), 1.0);
        SignalDecisionStore store = new SignalDecisionStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        QuoteSource none = (d, u, t, at) -> Double.NaN;

        try (ExecutionLoop a = new ExecutionLoop(dataSource, "owner", "LIVE-SET", "worker-A", costs, none, 1e9);
             ExecutionLoop b = new ExecutionLoop(dataSource, "owner", "LIVE-SET", "worker-B", costs, none, 1e9)) {
            store.insert(decision(group, 1, "09:16:00", SignalDecision.Action.ENTER, 150));
            assertThat(a.tick(DAY, 10_000)).isEqualTo(1);
            assertThat(a.status()).singleElement().satisfies(s -> {
                assertThat(s.state()).isEqualTo("RUNNING");
                assertThat(s.leaseEpoch()).isEqualTo(1L);
                assertThat(s.lastResult()).contains("executed 1");
            });
            b.tick(DAY, 10_000);                                                   // A holds the account
            assertThat(b.status()).singleElement().satisfies(s -> assertThat(s.state()).isEqualTo("LEASE_HELD_ELSEWHERE"));
            a.tick(DAY, 10_000);                                                   // nothing new: nothing run again
            assertThat(a.status().getFirst().lastResult()).startsWith("nothing new");

            a.close();                                                             // A stops; B takes over
            store.insert(decision(group, 2, "10:00:00", SignalDecision.Action.EXIT, 180));
            b.tick(DAY, 10_000);
            assertThat(b.status()).singleElement().satisfies(s -> {
                assertThat(s.state()).isEqualTo("RUNNING");
                assertThat(s.leaseEpoch()).isEqualTo(2L);
                assertThat(s.lastResult()).contains("executed 1");
            });
        }
        assertThat(jdbc.queryForList("select role || ':' || lease_epoch from exec.order_execution where broker_account_id = ? "
                + "order by id", String.class, follower)).containsExactly("ENTRY:1", "EXIT:2");
        assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                follower)).isEqualTo("CLOSED");
    }

    @Test
    void everyTenantsCopyGroupIsServedEachAccountOnItsOwnRouteAndFlattenClosesThroughTheBroker() throws Exception {
        // today: a flatten sells now, and the end-of-day reconciliation reads the day's broker trades
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        jdbc.update("insert into ref.instrument_snapshot (id, snapshot_date, source, file_sha256, instruments) values "
                + "(900, ?, 'it', 'it', 1) on conflict do nothing", java.sql.Date.valueOf(today));
        jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values (900, "
                + "'NSE_FO|47168', '47168', 'NSE_FO', 'NSE', 'PE', 'NIFTY', 'NIFTY 23100 PE', ?, 23100, 65, 0.05, 1755, true) "
                + "on conflict do nothing", java.sql.Date.valueOf(today.plusDays(4)));
        // two users, each their own tenant, copy group and follower
        long[] groups = new long[2];
        long[] followers = new long[3];
        String[] names = {"alice", "bob"};
        for (int i = 0; i < 2; i++) {
            long tenant = accounts.ensureTenant("t-" + names[i]);
            long user = accounts.ensureUser("kc-" + names[i], names[i]);
            accounts.ensureMembership(tenant, user, "OWNER");
            long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-" + names[i], 500_000, today,
                    "config/risk/signal-source.v2.yaml");
            groups[i] = accounts.ensureCopyGroup(tenant, "SET-" + names[i], signal);
            followers[i] = i == 0
                    ? accounts.ensureFollowerAccount(tenant, user, "ALICE-PAPER", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                            EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100)
                    : accounts.ensureFollowerAccount(tenant, user, "BOB-KITE", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000,
                            EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
            new FanOut(dataSource).subscribe(groups[i], followers[i], List.of("opening-drive"), 1.0);
            if (i == 1) {
                followers[2] = accounts.ensureFollowerAccount(tenant, user, "BOB-UPSTOX", BrokerType.UPSTOX,
                        TradeMode.DRY_RUN, 500_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
                new FanOut(dataSource).subscribe(groups[i], followers[2], List.of("opening-drive"), 1.0);
            }
            // subscribed before the session's decisions (V27: a mid-session subscription takes no earlier entry)
            jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                    groups[i]);
            new SignalDecisionStore(dataSource).insert(new SignalDecision(groups[i], 9200 + i, today, java.time.Instant.now().minusSeconds(60),
                    "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047168L,
                    "NSE_FO|47168", "NIFTY 23100 PE", 65, 100, 130_000, 500_000, 20, "M:" + i,
                    Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
        }
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-M", costs, none, 1e9)) {
            assertThat(loop.groups()).contains(groups[0], groups[1]);
            loop.tick(today, 20_000);
            Map<Long, ExecutionLoop.AccountStatus> byId = new java.util.HashMap<>();
            loop.status().forEach(st -> byId.put(st.accountId(), st));
            assertThat(byId.get(followers[0]).route()).isEqualTo("simulated fills");
            assertThat(byId.get(followers[1]).route()).startsWith("Kite simulator http://127.0.0.1:");
            assertThat(byId.get(followers[1]).lastResult()).contains("executed 1");
            assertThat(byId.get(followers[2])).satisfies(st -> {
                assertThat(st.state()).isEqualTo("REFUSED");
                assertThat(st.route()).contains("no order adapter for UPSTOX");
            });
            assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? "
                    + "and role = 'STOP' and status = 'OPEN'", Integer.class, followers[1])).isEqualTo(1);
            // each tenant sees only its own accounts
            assertThat(accounts.visibleTo("kc-alice")).extracting(a -> a.displayName()).contains("ALICE-PAPER")
                    .doesNotContain("BOB-KITE", "BOB-UPSTOX");

            List<String> flattened = loop.flatten(followers[1], "kc-bob", "drill", today);
            assertThat(flattened).singleElement().asString().contains("1300 sold");
            assertThat(jdbc.queryForObject("select status || ':' || exit_reason from exec.position where broker_account_id = ?",
                    String.class, followers[1])).isEqualTo("CLOSED:FLATTEN");
            assertThat(jdbc.queryForList("select role || ':' || status from exec.order_execution where broker_account_id = ? "
                    + "order by id", String.class, followers[1]))
                    .containsExactly("ENTRY:FILLED", "STOP:CANCELLED", "EMERGENCY_EXIT:FILLED");
            assertThat(loop.connections().simulator(followers[1], KiteSimulator.class).netQuantities())
                    .containsValue(0L);
            assertThat(new KillSwitches(dataSource).engaged(accounts.byId(followers[1]).orElseThrow(), "opening-drive",
                    "NSE_FO|47168")).startsWith("ACCOUNT: FLATTEN by kc-bob");

            List<BrokerReconciler.EndOfDay> eod = loop.endOfDay(today);
            assertThat(eod).singleElement().satisfies(d -> {
                assertThat(d.differences()).isEmpty();
                assertThat(d.ledger().difference()).isZero();
            });
        }
    }

    @Test
    void anExitForAnotherContractSellsNothingAndTheEndOfDaySquareOffClosesWithoutAKillSwitch() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        jdbc.update("insert into ref.instrument_snapshot (id, snapshot_date, source, file_sha256, instruments) values "
                + "(900, ?, 'it', 'it', 1) on conflict do nothing", java.sql.Date.valueOf(today));
        jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values (900, "
                + "'NSE_FO|47168', '47168', 'NSE_FO', 'NSE', 'PE', 'NIFTY', 'NIFTY 23100 PE', ?, 23100, 65, 0.05, 1755, true) "
                + "on conflict do nothing", java.sql.Date.valueOf(today.plusDays(4)));
        long tenant = accounts.ensureTenant("t-carol");
        long user = accounts.ensureUser("kc-carol", "carol");
        accounts.ensureMembership(tenant, user, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-carol", 500_000, today,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-carol", signal);
        long follower = accounts.ensureFollowerAccount(tenant, user, "CAROL-KITE", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(group, follower, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                group);                                     // subscribed before the session's decisions (V27)
        SignalDecisionStore decisions = new SignalDecisionStore(dataSource);
        decisions.insert(new SignalDecision(group, 9300, today, java.time.Instant.now().minusSeconds(120), "opening-drive", 2,
                "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047168L, "NSE_FO|47168",
                "NIFTY 23100 PE", 65, 100, 130_000, 500_000, 20, "C:enter",
                Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-carol", "SET-carol", "worker-C", costs, none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                    follower)).isEqualTo("OPEN");

            // a (restarted) signal source exits another strike of the same strategy: nothing is sold
            decisions.insert(new SignalDecision(group, 9301, today, java.time.Instant.now().minusSeconds(30), "opening-drive", 2,
                    "NIFTY", SignalDecision.Action.EXIT, "PE", null, "EXIT", "IT", 3000047169L, "NSE_FO|47169",
                    "NIFTY 23150 PE", 65, 120, 0, 500_000, 20, "C:exit", Map.of()));
            loop.tick(today, 20_000);
            assertThat(jdbc.queryForObject("select reject_code from exec.trade_intent i join exec.trade_batch b on "
                    + "b.id = i.trade_batch_id join exec.signal_decision d on d.id = b.signal_decision_id where "
                    + "i.broker_account_id = ? and d.action = 'EXIT'", String.class, follower)).isEqualTo("CONTRACT_MISMATCH");
            assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                    follower)).isEqualTo("OPEN");
            assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? "
                    + "and order_side = 'SELL' and role <> 'STOP'", Integer.class, follower)).isZero();

            // the end-of-day square-off closes it, without a kill switch (tomorrow trades normally)
            assertThat(loop.squareOff(today)).singleElement().asString().startsWith("CAROL-KITE: ").contains("1300 sold");
            assertThat(jdbc.queryForObject("select status || ':' || exit_reason from exec.position where broker_account_id = ?",
                    String.class, follower)).isEqualTo("CLOSED:EOD_SQUARE_OFF");
            assertThat(new KillSwitches(dataSource).engaged(accounts.byId(follower).orElseThrow(), "opening-drive",
                    "NSE_FO|47168")).isNull();
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'EOD_SQUARE_OFF'", Integer.class, follower)).isEqualTo(1);
            assertThat(loop.squareOff(today)).as("nothing left open").isEmpty();
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", group);   // not served by "*" workers
        }
    }

    @Test
    void theTraderExitsOnePositionAndBooksAHandExitAtTheirOwnPrice() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        jdbc.update("insert into ref.instrument_snapshot (id, snapshot_date, source, file_sha256, instruments) values "
                + "(900, ?, 'it', 'it', 1) on conflict do nothing", java.sql.Date.valueOf(today));
        jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values (900, "
                + "'NSE_FO|47168', '47168', 'NSE_FO', 'NSE', 'PE', 'NIFTY', 'NIFTY 23100 PE', ?, 23100, 65, 0.05, 1755, true) "
                + "on conflict do nothing", java.sql.Date.valueOf(today.plusDays(4)));
        long tenant = accounts.ensureTenant("t-dave");
        long user = accounts.ensureUser("kc-dave", "dave");
        accounts.ensureMembership(tenant, user, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-dave", 500_000, today,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-dave", signal);
        long kite = accounts.ensureFollowerAccount(tenant, user, "DAVE-KITE", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
        long paper = accounts.ensureFollowerAccount(tenant, user, "DAVE-PAPER", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(group, kite, List.of("opening-drive"), 1.0);
        new FanOut(dataSource).subscribe(group, paper, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                group);                                     // subscribed before the session's decisions (V27)
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, 9400, today, Instant.now().minusSeconds(120),
                "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047168L,
                "NSE_FO|47168", "NIFTY 23100 PE", 65, 100, 130_000, 500_000, 20, "D:enter",
                Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-dave", "SET-dave", "worker-D", costs, none, 1e9)) {
            loop.tick(today, 20_000);
            long kitePosition = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, kite);
            Instant entered = jdbc.queryForObject("select opened_at from exec.position where id = ?", java.sql.Timestamp.class,
                    kitePosition).toInstant();

            // a hand exit is not booked while its stop rests at the broker, nor while the broker still holds it
            assertThatThrownBy(() -> loop.bookManualExit(kite, kitePosition, 90, entered.plusSeconds(5), "kc-dave", false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("STOP OPEN");
            jdbc.update("update exec.order_execution set status = 'CANCELLED' where broker_account_id = ? and role = 'STOP'",
                    kite);
            assertThatThrownBy(() -> loop.bookManualExit(kite, kitePosition, 90, entered.plusSeconds(5), "kc-dave", true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("the broker still holds 1300");
            jdbc.update("update exec.order_execution set status = 'OPEN' where broker_account_id = ? and role = 'STOP'", kite);

            // Exit sells that one position now (stop off first); no kill switch, the account trades on
            assertThat(loop.exitPosition(kite, kitePosition, "kc-dave", today)).singleElement().asString()
                    .contains("1300 sold");
            assertThat(jdbc.queryForObject("select status || ':' || exit_reason from exec.position where id = ?", String.class,
                    kitePosition)).isEqualTo("CLOSED:TRADER_EXIT");
            assertThat(jdbc.queryForList("select role || ':' || status from exec.order_execution where broker_account_id = ? "
                    + "order by id", String.class, kite)).containsExactly("ENTRY:FILLED", "STOP:CANCELLED",
                    "EMERGENCY_EXIT:FILLED");
            assertThat(new KillSwitches(dataSource).engaged(accounts.byId(kite).orElseThrow(), "opening-drive",
                    "NSE_FO|47168")).isNull();
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'POSITION_EXIT'", Integer.class, kite)).isEqualTo(1);
            assertThat(loop.exitPosition(kite, kitePosition, "kc-dave", today)).containsExactly("position " + kitePosition
                    + " is not open");
            assertThatThrownBy(() -> loop.exitPosition(signal, kitePosition, "kc-dave", today))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("signal source");
            assertThatThrownBy(() -> loop.bookManualExit(signal, kitePosition, 90, Instant.now(), "kc-dave", true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("signal source");

            // a hand exit on an account whose broker cannot be read: only when the trader confirms booking unchecked
            Map<String, Object> held = jdbc.queryForMap("select id, quantity_open, average_entry, charges from exec.position "
                    + "where broker_account_id = ? and status = 'OPEN'", paper);
            long paperPosition = ((Number) held.get("id")).longValue();
            long quantity = ((Number) held.get("quantity_open")).longValue();
            double average = ((Number) held.get("average_entry")).doubleValue();
            Instant soldAt = Instant.now().minusSeconds(10);
            assertThatThrownBy(() -> loop.bookManualExit(paper, paperPosition, 118.55, soldAt, "kc-dave", false))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("confirm booking it unchecked");
            assertThatThrownBy(() -> loop.bookManualExit(paper, paperPosition, 0, soldAt, "kc-dave", true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("price");
            assertThatThrownBy(() -> loop.bookManualExit(paper, paperPosition, 118.55, soldAt.minusSeconds(3600), "kc-dave",
                    true)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("between the entry");
            assertThatThrownBy(() -> loop.bookManualExit(paper, kitePosition, 118.55, soldAt, "kc-dave", true))
                    .as("another account's position").isInstanceOf(IllegalArgumentException.class).hasMessageContaining("no position");
            assertThat(loop.bookManualExit(paper, paperPosition, 118.55, soldAt, "kc-dave", true))
                    .contains("booked sold by hand at 118.55");
            Map<String, Object> booked = jdbc.queryForMap("select status, exit_reason, quantity_open, realised_gross, charges, "
                    + "closed_at from exec.position where id = ?", paperPosition);
            assertThat(booked).containsEntry("status", "CLOSED").containsEntry("exit_reason", "MANUAL")
                    .containsEntry("quantity_open", 0L);
            assertThat(((Number) booked.get("realised_gross")).doubleValue()).isCloseTo((118.55 - average) * quantity,
                    org.assertj.core.data.Offset.offset(0.01));
            assertThat(((Number) booked.get("charges")).doubleValue()).isGreaterThan(((Number) held.get("charges")).doubleValue());
            assertThat(((java.sql.Timestamp) booked.get("closed_at")).toInstant()).isEqualTo(soldAt.truncatedTo(
                    java.time.temporal.ChronoUnit.MICROS));
            assertThat(jdbc.queryForObject("select actor || ':' || (detail ->> 'price') from exec.audit_log where "
                    + "broker_account_id = ? and action = 'MANUAL_EXIT'", String.class, paper)).isEqualTo("kc-dave:118.55");
            assertThatThrownBy(() -> loop.bookManualExit(paper, paperPosition, 118.55, soldAt, "kc-dave", true))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("already closed");
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", group);   // not served by "*" workers
        }
    }

    /** A ZERODHA DRY_RUN follower of a new tenant {@code name} on opening-drive, entered at 100 two minutes ago. */
    private record Kite(long group, long follower, CostModel costs) {
    }

    private Kite enteredKiteFollower(String name, LocalDate today) {
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        jdbc.update("insert into ref.instrument_snapshot (id, snapshot_date, source, file_sha256, instruments) values "
                + "(900, ?, 'it', 'it', 1) on conflict do nothing", java.sql.Date.valueOf(today));
        jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values (900, "
                + "'NSE_FO|47168', '47168', 'NSE_FO', 'NSE', 'PE', 'NIFTY', 'NIFTY 23100 PE', ?, 23100, 65, 0.05, 1755, true) "
                + "on conflict do nothing", java.sql.Date.valueOf(today.plusDays(4)));
        long tenant = accounts.ensureTenant("t-" + name);
        long user = accounts.ensureUser("kc-" + name, name);
        accounts.ensureMembership(tenant, user, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-" + name, 500_000, today,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-" + name, signal);
        long follower = accounts.ensureFollowerAccount(tenant, user, name.toUpperCase() + "-KITE", BrokerType.ZERODHA,
                TradeMode.DRY_RUN, 500_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(group, follower, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                group);
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, 9500, today, Instant.now().minusSeconds(120),
                "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047168L,
                "NSE_FO|47168", "NIFTY 23100 PE", 65, 100, 130_000, 500_000, 20, name + ":enter",
                Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
        return new Kite(group, follower, costs);
    }

    private static String positionState(long follower) {
        return jdbc.queryForObject("select status || coalesce(':' || exit_reason, '') from exec.position where "
                + "broker_account_id = ?", String.class, follower);
    }

    @Test
    void anEndOfDayThatFailsForOneAccountStillWritesTheOthersLedgerDay() {
        // review 8 Nov 2026: an exception from one account's reconciliation ended the loop, so another account (a LIVE
        // one, whose ledger row must be acknowledged before its next start) could get no ledger_day row
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("hal", today);
        AccountStore accounts = new AccountStore(dataSource);
        long other = accounts.ensureFollowerAccount(accounts.ensureTenant("t-hal"), accounts.ensureUser("kc-hal", "hal"),
                "HAL2-KITE", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000, EquityMode.FIXED, today,
                "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(k.group(), other, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                k.group());
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-hal", "SET-hal", "worker-H", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(loop.status()).extracting(ExecutionLoop.AccountStatus::accountId).contains(k.follower(), other);
            loop.connections().simulator(k.follower(), KiteSimulator.class).expireToken();  // its EOD trades read fails
            List<BrokerReconciler.EndOfDay> eod = loop.endOfDay(today);
            assertThat(eod).singleElement().satisfies(d -> assertThat(d.ledger().brokerAccountId()).isEqualTo(other));
            assertThat(jdbc.queryForObject("select count(*) from acct.ledger_day where broker_account_id = ? "
                    + "and session_date = ?", Integer.class, other, java.sql.Date.valueOf(today))).isEqualTo(1);
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'END_OF_DAY_FAILED'", Integer.class, k.follower())).isEqualTo(1);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    @Test
    void aReconciliationReadThatFailsDoesNotKeepTheExitFromGoingOut() {
        // review 8 Nov 2026: a non-session error of the reconciliation (its positions read) was rethrown, so the turn
        // skipped the simulator: while the read kept failing no exit went out
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("erin", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-erin", "SET-erin", "worker-E", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
            new SignalDecisionStore(dataSource).insert(new SignalDecision(k.group(), 9501, today,
                    Instant.now().minusSeconds(5), "opening-drive", 2, "NIFTY", SignalDecision.Action.EXIT, "PE", null,
                    "EXIT", "TARGET", 3000047168L, "NSE_FO|47168", "NIFTY 23100 PE", 65, 120, 0, 500_000, 20, "erin:exit",
                    Map.of()));
            loop.reconcileNextTurn(k.follower());
            loop.connections().simulator(k.follower(), KiteSimulator.class).failNext("positions",
                    KiteSimulator.Fault.HTTP_500);
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:TARGET");
            assertThat(loop.status()).filteredOn(st -> st.accountId() == k.follower()).singleElement()
                    .satisfies(st -> assertThat(st.lastResult()).contains("RECONCILIATION NOT DONE"));
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    @Test
    void entriesWaitWhileTheBrokerCannotBeReadAndExitsDoNot() throws Exception {
        // review 2 Dec 2026 (zt-mcp-forecast F-12): a failed reconciliation read was still counted as a reconciliation, so
        // entries went on while hand trades could not be seen. Now: no success yet on a worker -> held; the last success
        // too old -> held, alerted once at 3 failed reads in a row, and released (alerted) by the next success
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("hal", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-hal", "SET-hal", "worker-H", k.costs(), none, 1e9)) {
            assertThat(loop.entryHold(k.follower(), Instant.now())).as("no reconciliation yet").contains("no reconciliation");
            loop.withEntryHoldAfter(java.time.Duration.ofSeconds(1));
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).as("reconciled first, then entered").isEqualTo("OPEN");
            assertThat(loop.entryHold(k.follower(), Instant.now())).isNull();

            Thread.sleep(1_500);                                       // the last success is now older than the hold
            KiteSimulator kite = loop.connections().simulator(k.follower(), KiteSimulator.class);
            for (int i = 0; i < 3; i++) {
                loop.reconcileNextTurn(k.follower());
                kite.failNext("positions", KiteSimulator.Fault.HTTP_500);
                if (i == 2) {                                          // the held one exits; another contract enters
                    new SignalDecisionStore(dataSource).insert(new SignalDecision(k.group(), 9501, today,
                            Instant.now().minusSeconds(5), "opening-drive", 2, "NIFTY", SignalDecision.Action.EXIT, "PE",
                            null, "EXIT", "TARGET", 3000047168L, "NSE_FO|47168", "NIFTY 23100 PE", 65, 120, 0, 500_000, 20,
                            "hal:exit", Map.of()));
                    jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, "
                            + "type, underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) "
                            + "values (900, 'NSE_FO|47169', '47169', 'NSE_FO', 'NSE', 'PE', 'NIFTY', 'NIFTY 23150 PE', ?, "
                            + "23150, 65, 0.05, 1755, true) on conflict do nothing", java.sql.Date.valueOf(today.plusDays(4)));
                    new SignalDecisionStore(dataSource).insert(new SignalDecision(k.group(), 9502, today,
                            Instant.now().minusSeconds(5), "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE",
                            null, "CONFIRMED", "IT", 3000047169L, "NSE_FO|47169", "NIFTY 23150 PE", 65, 100, 130_000,
                            500_000, 20, "hal:enter2", Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
                }
                loop.tick(today, 20_000);
            }
            assertThat(positionState(k.follower())).as("the exit is not held").isEqualTo("CLOSED:TARGET");
            assertThat(jdbc.queryForObject("select reject_code from exec.trade_intent where broker_account_id = ? "
                    + "order by id desc limit 1", String.class, k.follower())).isEqualTo("RECONCILIATION_UNVERIFIED");
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'RECONCILIATION_FAILING'", Integer.class, k.follower())).isEqualTo(1);
            assertThat(loop.status()).filteredOn(st -> st.accountId() == k.follower()).singleElement()
                    .satisfies(st -> assertThat(st.lastResult()).contains("ENTRIES HELD"));

            loop.withEntryHoldAfter(ExecutionLoop.ENTRY_HOLD_AFTER);
            loop.reconcileNextTurn(k.follower());
            loop.tick(today, 20_000);
            assertThat(loop.entryHold(k.follower(), Instant.now())).isNull();
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'RECONCILIATION_RESTORED'", Integer.class, k.follower())).isEqualTo(1);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    @Test
    void aLiveAccountThatNoWorkerTradesIsSaidAtTheSquareOffNeverSkipped() throws Exception {
        // review 16 Nov 2026 (D9): the square-off walked this worker's leases only; a LIVE account whose route was refused
        // takes no lease, so its open positions were skipped in silence and its broker dropped from the retries
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("zed", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-zed", "SET-zed", "worker-I", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
        }
        // now LIVE, and no worker trades it (a refused route takes no lease)
        jdbc.update("update acct.broker_account set trade_mode = 'LIVE' where id = ?", k.follower());
        jdbc.update("delete from exec.account_lease where broker_account_id = ?", k.follower());
        String name = jdbc.queryForObject("select display_name from acct.broker_account where id = ?", String.class,
                k.follower());
        try {
            try (ExecutionLoop other = new ExecutionLoop(dataSource, "t-zed", "SET-nobody", "worker-J", k.costs(), none,
                    1e9)) {
                assertThat(other.squareOff(today)).anySatisfy(line -> assertThat(line)
                        .startsWith(name + ": NOT squared off").contains("1 position(s) open"));
                other.squareOff(today);
                assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                        + "'EOD_SQUARE_OFF'", Integer.class, k.follower())).as("said once a day").isEqualTo(1);
            }
        } finally {
            jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, closed_at = now() where "
                    + "broker_account_id = ?", k.follower());
            jdbc.update("update acct.broker_account set trade_mode = 'DRY_RUN', enabled = false where id = ?",
                    k.follower());                                        // out of the other tests' loops
        }
    }

    @Test
    void theEndOfDaySquareOffIsTriedAgainUntilNothingIsOpen() throws Exception {
        // review 8 Nov 2026: the 15:20 square-off was one attempt; a stop cancel that failed left the position open
        // overnight with only a log line
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("fay", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-fay", "SET-fay", "worker-F", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
            loop.connections().simulator(k.follower(), KiteSimulator.class).failNext("cancel",
                    KiteSimulator.Fault.HTTP_500);
            assertThat(loop.squareOff(today)).singleElement().asString().contains("NOT flattened");
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
            loop.squareOffRetry(java.time.Duration.ZERO);
            loop.tick(today, 20_000);
            awaitState(k.follower(), "CLOSED:EOD_SQUARE_OFF");              // retried off the tick
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'EOD_SQUARE_OFF'", Integer.class, k.follower())).isEqualTo(2);
            loop.tick(today, 20_000);                                    // flat: no more attempts
            Thread.sleep(500);
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'EOD_SQUARE_OFF'", Integer.class, k.follower())).isEqualTo(2);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /** A second ZERODHA DRY_RUN follower of {@code k}'s tenant and group, entered with it at its next tick. */
    private long secondKiteFollower(Kite k, String name, LocalDate today) {
        AccountStore accounts = new AccountStore(dataSource);
        long other = accounts.ensureFollowerAccount(accounts.ensureTenant("t-" + name), accounts.ensureUser("kc-" + name,
                name), name.toUpperCase() + "2-KITE", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000, EquityMode.FIXED,
                today, "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(k.group(), other, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                k.group());
        return other;
    }

    private static int eodAudits(long follower) {
        return jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'EOD_SQUARE_OFF'", Integer.class, follower);
    }

    @Test
    void aSlowAccountDoesNotHoldBackTheOthersSquareOffAndIsRetriedUntilFlat() throws Exception {
        // validation 16 Nov 2026 (A5): the square-off runs every account at once on its own lane; one stuck broker account
        // must not keep another from being flattened before the broker's own MIS cut-off
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("ivy", today);
        long slow = secondKiteFollower(k, "ivy", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-ivy", "SET-ivy", "worker-I", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
            assertThat(positionState(slow)).isEqualTo("OPEN");
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            loop.onLane(slow, () -> {                                       // its lane is stuck (a broker call hanging)
                try {
                    release.await(60, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            loop.connections().simulator(slow, KiteSimulator.class).failNext("cancel", KiteSimulator.Fault.HTTP_500);
            java.util.concurrent.CompletableFuture<List<String>> run = java.util.concurrent.CompletableFuture.supplyAsync(
                    () -> loop.squareOff(today));
            try {
                awaitState(k.follower(), "CLOSED:EOD_SQUARE_OFF");
                awaitEodAudits(k.follower(), 1);            // written just after the position closes (20 Nov 2026: raced)
                assertThat(positionState(slow)).as("still waiting for its lane").isEqualTo("OPEN");
                assertThat(run).as("the square-off waits for the slow account; the fast one did not").isNotDone();
            } finally {
                release.countDown();
            }
            List<String> lines = run.get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("IVY-KITE: ").contains("sold"));
            assertThat(lines).anySatisfy(l -> assertThat(l).startsWith("IVY2-KITE: ").contains("NOT flattened"));
            assertThat(positionState(slow)).isEqualTo("OPEN");
            assertThat(eodAudits(slow)).isEqualTo(1);

            loop.squareOffRetry(java.time.Duration.ZERO);
            loop.tick(today, 20_000);
            awaitState(slow, "CLOSED:EOD_SQUARE_OFF");                     // retried off the tick until flat
            awaitEodAudits(slow, 2);
            assertThat(eodAudits(k.follower())).as("flat: not squared off again").isEqualTo(1);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /**
     * Broker rules for the test: v1, with PAPER squared off at 15:10 and charged with costs v1 (Rs 20 an order) while
     * ZERODHA keeps 15:20 and costs v2 (Rs 30).
     */
    private static BrokerRules paperEarlyRules() throws java.io.IOException {
        Path dir = java.nio.file.Files.createTempDirectory("broker-rules");
        Path file = java.nio.file.Files.createDirectories(dir.resolve("config").resolve("brokers"))
                .resolve("broker-rules.v1.yaml");
        String v1 = java.nio.file.Files.readString(Path.of("..", "config", "brokers", "broker-rules.v1.yaml"));
        String paper = """
                  PAPER:
                    square_off: "15:20"
                    costs_file: config/costs/india-index-options-costs.v2.yaml
                """;
        assertThat(v1).contains(paper);
        String costs = Path.of("..", "config", "costs").toAbsolutePath().normalize() + "/";
        java.nio.file.Files.writeString(file, v1.replace(paper, paper.replace("15:20", "15:10")
                .replace("costs.v2", "costs.v1")).replace("config/costs/", costs));
        return BrokerRules.load(file);
    }

    @Test
    void eachBrokersAccountsAreSquaredOffAtItsOwnTimeAndChargedWithItsOwnCosts() throws Exception {
        // 16 Nov 2026 (A1, A3): one 15:20 square-off and one costs file served every broker
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("jo", today);
        AccountStore accounts = new AccountStore(dataSource);
        long paper = accounts.ensureFollowerAccount(accounts.ensureTenant("t-jo"), accounts.ensureUser("kc-jo", "jo"),
                "JO-PAPER", BrokerType.PAPER, TradeMode.PAPER, 500_000, EquityMode.FIXED, today,
                "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(k.group(), paper, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                k.group());
        BrokerRules rules = paperEarlyRules();
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-jo", "SET-jo", "worker-J", rules, none, 1e9,
                List.of(new ZerodhaDryRunAdapter(dataSource, 1e9)))) {
            loop.tick(today, 20_000);
            assertThat(positionState(k.follower())).isEqualTo("OPEN");
            assertThat(positionState(paper)).isEqualTo("OPEN");
            Map<String, Object> entry = jdbc.queryForMap("select average_entry, quantity_open, charges from exec.position "
                    + "where broker_account_id = ?", paper);
            double price = ((Number) entry.get("average_entry")).doubleValue();
            long quantity = ((Number) entry.get("quantity_open")).longValue();
            CostModel v1 = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                    "india-index-options-costs.v1.yaml")));
            assertThat(((Number) entry.get("charges")).doubleValue()).as("PAPER's costs file (v1), not ZERODHA's (v2)")
                    .isCloseTo(v1.costs(today, "NSE", com.autotrade.sim.Side.BUY, price, quantity).total(),
                            org.assertj.core.data.Offset.offset(0.01))
                    .isNotCloseTo(k.costs().costs(today, "NSE", com.autotrade.sim.Side.BUY, price, quantity).total(),
                            org.assertj.core.data.Offset.offset(0.01));

            assertThat(loop.squareOffDue(today, java.time.LocalTime.of(15, 9))).isEmpty();
            assertThat(loop.squareOffDue(today, java.time.LocalTime.of(15, 10))).singleElement().asString()
                    .startsWith("JO-PAPER: ");
            assertThat(positionState(paper)).isEqualTo("CLOSED:EOD_SQUARE_OFF");
            assertThat(positionState(k.follower())).as("ZERODHA's time is 15:20").isEqualTo("OPEN");
            assertThat(loop.squareOffDue(today, java.time.LocalTime.of(15, 11))).as("once a day per broker").isEmpty();
            assertThat(loop.squareOffDue(today, java.time.LocalTime.of(15, 20))).singleElement().asString()
                    .startsWith("JO-KITE: ").contains("sold");
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:EOD_SQUARE_OFF");
            assertThat(eodAudits(paper)).isEqualTo(1);
            assertThat(eodAudits(k.follower())).isEqualTo(1);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /** The square-off's audit row is written after its position closes: waited for, not read at once. */
    private static void awaitEodAudits(long follower, int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (eodAudits(follower) < count && System.currentTimeMillis() < deadline) {
            Thread.sleep(50);
        }
        assertThat(eodAudits(follower)).isEqualTo(count);
    }

    private static void awaitState(long follower, String state) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 30_000;
        while (!state.equals(positionState(follower)) && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
        assertThat(positionState(follower)).isEqualTo(state);
    }

    @Test
    void aSquareOffRetryDoesNotHoldUpTheTick() throws Exception {
        // review 8 Nov 2026 (second review): the retry ran inside the tick, so a slow flatten stalled every account's
        // turns from 15:20 to 15:29
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("gus", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-gus", "SET-gus", "worker-G", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            loop.connections().simulator(k.follower(), KiteSimulator.class).cancelLag(1_000_000);  // cancel never shows
            assertThat(loop.squareOff(today)).singleElement().asString().contains("NOT flattened");
            loop.squareOffRetry(java.time.Duration.ZERO);
            long start = System.nanoTime();
            loop.tick(today, 20_000);
            assertThat((System.nanoTime() - start) / 1e9).as("the tick does not wait for the retry's flatten (2 s or more)")
                    .isLessThan(1.5);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /** A captured quote of {@code token} with {@code bid}, {@code ago} old (an interval: "20 seconds"). */
    private static void tick(long token, String symbol, double bid, String ago) {
        jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, "
                + "symbol, expiry, strike, option_type, ltp, bid_px, bid_qty, bid_orders, ask_px, ask_qty, ask_orders, "
                + "analytics_complete, depth_complete) values (1, current_date, 'NIFTY', now() - ?::interval, 1, ?, ?, "
                + "current_date + 4, 23150, 'PE', ?, array[?]::float8[], '{650}', '{3}', array[?]::float8[], '{650}', '{3}', "
                + "false, true)", ago, token, symbol, bid, bid, bid + 0.5);
    }

    /**
     * Admin exit desk (user 20 Nov 2026, phase D1, as the review of the same day set it): a person's paper exit (the
     * trader's Exit, an admin's, a flatten) is never booked at the entry price: the bid of the last 5 minutes, else today's
     * newest bid however old (its age said in the line and the audit), else the contract's signal price today, else
     * refused. An admin's exit closes as ADMIN_EXIT with by_admin and the reason in the audit. The automated end-of-day
     * square-off keeps its old fallback and records where its price came from. The batch's lane-judged exit answers
     * SOLD, REFUSED and ALREADY_CLOSED from the position as read on the lane.
     */
    @Test
    void aPersonsPaperExitNeverBooksAtTheEntryPriceAndTheSquareOffSaysWhereItsPriceCameFrom() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        long tenant = accounts.ensureTenant("t-quin");
        long user = accounts.ensureUser("kc-quin", "quin");
        accounts.ensureMembership(tenant, user, "OWNER");
        long[] groups = new long[3], papers = new long[3], tokens = {3000047170L, 3000047171L, 3000047172L};
        String[] names = new String[3];
        for (int i = 0; i < 3; i++) {
            long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-quin-" + i, 500_000, today,
                    "config/risk/signal-source.v2.yaml");
            groups[i] = accounts.ensureCopyGroup(tenant, "SET-quin-" + i, signal);
            papers[i] = accounts.ensureFollowerAccount(tenant, user, "QUIN-PAPER-" + i, BrokerType.PAPER, TradeMode.PAPER,
                    500_000, EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
            new FanOut(dataSource).subscribe(groups[i], papers[i], List.of("opening-drive"), 1.0);
            jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                    groups[i]);
            new SignalDecisionStore(dataSource).insert(new SignalDecision(groups[i], 9402 + i, today,
                    Instant.now().minusSeconds(120), "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null,
                    "CONFIRMED", "IT", tokens[i], "NSE_FO|" + (47170 + i), "NIFTY 2315" + i + " PE", 65, 100, 130_000,
                    500_000, 20, "Q:" + i, Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
            names[i] = "NIFTY 2315" + i + " PE";
        }
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-quin", "SET-quin-0,SET-quin-1,SET-quin-2", "worker-Q",
                costs, none, 1e9)) {
            loop.tick(today, 20_000);
            long[] ids = new long[3];
            for (int i = 0; i < 3; i++) {
                ids[i] = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = 'OPEN'",
                        Long.class, papers[i]);
            }

            // 0: only a 6-minute-old bid today: the admin's exit sells there and says how old it is; ADMIN_EXIT, audited
            tick(tokens[0], names[0], 77.0, "6 minutes");
            assertThat(loop.exitPosition(papers[0], ids[0], "kc-admin", today, null, true, Map.of("by_admin", true,
                    "admin_reason", "drill", "consent", "not given"))).singleElement().asString()
                    .contains("sold at").contains("(last bid 6 min old)");
            assertThat(jdbc.queryForObject("select status || ':' || exit_reason from exec.position where id = ?",
                    String.class, ids[0])).isEqualTo("CLOSED:ADMIN_EXIT");
            Map<String, Object> audit = jdbc.queryForMap("select detail ->> 'actor' actor, detail ->> 'by_admin' by_admin, "
                    + "detail ->> 'admin_reason' reason, detail ->> 'consent' consent, detail ->> 'price_source' source "
                    + "from exec.audit_log where broker_account_id = ? and action = 'POSITION_EXIT' order by id desc limit 1",
                    papers[0]);
            assertThat(audit).containsEntry("actor", "kc-admin").containsEntry("by_admin", "true")
                    .containsEntry("reason", "drill").containsEntry("consent", "not given");
            assertThat((String) audit.get("source")).contains("stale-bid").contains("last bid 6 min old");
            // the lane-judged exit of a position closed by then: ALREADY_CLOSED, nothing sent
            ExitOutcome again = loop.exitPositionOutcome(papers[0], ids[0], "kc-admin", today, true, Map.of());
            assertThat(again.outcome()).isEqualTo(ExitOutcome.ALREADY_CLOSED);

            // 1a: no bid today and only the position's own ENTER signal: refused, never booked at (about) the entry price
            // (principal review 20 Nov 2026: the latest signal of the day is usually the entry itself)
            ExitOutcome entryOnly = loop.exitPositionOutcome(papers[1], ids[1], "kc-quin", today, false, Map.of());
            assertThat(entryOnly.outcome()).isEqualTo(ExitOutcome.REFUSED);
            assertThat(entryOnly.lines()).singleElement().asString().contains("no signal since the entry");
            // 1b: a signal of the contract decided after the position opened (an EXIT): sold at its price, said so
            jdbc.update("insert into exec.signal_decision (copy_group_id, signal_session_id, session_date, decided_at, "
                    + "strategy_id, priority, underlying, action, option_side, reason, instrument_token, instrument_key, "
                    + "symbol, lot_size, reference_price, idempotency_key) select copy_group_id, signal_session_id, "
                    + "session_date, now(), strategy_id, priority, underlying, 'EXIT', option_side, 'test exit', "
                    + "instrument_token, instrument_key, symbol, lot_size, 91.0, idempotency_key || '-exit' "
                    + "from exec.signal_decision where instrument_token = ? order by id limit 1", tokens[1]);
            ExitOutcome sold = loop.exitPositionOutcome(papers[1], ids[1], "kc-quin", today, false, Map.of());
            assertThat(sold.outcome()).isEqualTo(ExitOutcome.SOLD);
            assertThat(sold.before()).isPositive();
            assertThat(sold.after()).isZero();
            assertThat(sold.lines()).singleElement().asString().contains("(no bid today: the price of a signal after the entry)");

            // 2: no bid and no signal today (its signal moved to yesterday): refused, open, never at the entry price
            jdbc.update("update exec.signal_decision set decided_at = decided_at - interval '1 day' where instrument_token = ?",
                    tokens[2]);
            ExitOutcome refused = loop.exitPositionOutcome(papers[2], ids[2], "kc-quin", today, false, Map.of());
            assertThat(refused.outcome()).isEqualTo(ExitOutcome.REFUSED);
            assertThat(refused.lines()).singleElement().asString().contains("NOT exited, no bid today and no signal since the entry");
            assertThat(loop.flatten(papers[2], "kc-quin", "drill", today)).singleElement().asString()
                    .contains("NOT exited, no bid");
            assertThat(jdbc.queryForObject("select status from exec.position where id = ?", String.class, ids[2]))
                    .isEqualTo("OPEN");
            assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? "
                    + "and role = 'EMERGENCY_EXIT'", Integer.class, papers[2])).isZero();
            // second review 20 Nov 2026: an admin's flatten marks its kill by_admin (its alert goes to the admin chat
            // only; the member is told once by AdminExits)
            loop.flatten(papers[2], "kc-admin", "storm", today, Map.of("by_admin", true));
            assertThat(jdbc.queryForObject("select detail ->> 'by_admin' from exec.audit_log where broker_account_id = ? and "
                    + "action like 'KILL_ACCOUNT%' order by id desc limit 1", String.class, papers[2])).isEqualTo("true");
            // a position whose record needs reconciliation is not sold by an exit: said so, never a blank REFUSED
            jdbc.update("update exec.position set status = 'RECONCILIATION_REQUIRED' where id = ?", ids[2]);
            ExitOutcome reconcile = loop.exitPositionOutcome(papers[2], ids[2], "kc-admin", today, true, Map.of());
            assertThat(reconcile.outcome()).isEqualTo(ExitOutcome.REFUSED);
            assertThat(reconcile.detail()).contains("RECONCILIATION_REQUIRED").contains("nothing sent");
            jdbc.update("update exec.position set status = 'OPEN' where id = ?", ids[2]);

            // the automated square-off keeps its fallback (the signal's price, of any day) and records where it came from
            assertThat(loop.squareOff(today)).singleElement().asString().startsWith("QUIN-PAPER-2: ").contains("sold at");
            assertThat(jdbc.queryForObject("select exit_reason from exec.position where id = ?", String.class, ids[2]))
                    .isEqualTo("EOD_SQUARE_OFF");
            assertThat(jdbc.queryForObject("select detail ->> 'price_source' from exec.audit_log where broker_account_id = ? "
                    + "and action = 'FLATTEN' and detail ->> 'reason' = 'EOD_SQUARE_OFF' order by id desc limit 1",
                    String.class, papers[2])).contains("signal");
        } finally {
            for (long g : groups) {
                jdbc.update("update acct.copy_group set enabled = false where id = ?", g);
            }
        }
    }

    /** 17 Nov 2026: a partial Exit sells whole lots and keeps the rest open; more than is open sells what is open. */
    @Test
    void thePartialExitSellsWholeLotsAndKeepsTheRestOpen() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        AccountStore accounts = new AccountStore(dataSource);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        long tenant = accounts.ensureTenant("t-pia");
        long user = accounts.ensureUser("kc-pia", "pia");
        accounts.ensureMembership(tenant, user, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-pia", 500_000, today,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-pia", signal);
        long paper = accounts.ensureFollowerAccount(tenant, user, "PIA-PAPER", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, today, "../config/risk/follower-risk.v3.yaml", 100);
        new FanOut(dataSource).subscribe(group, paper, List.of("opening-drive"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 hour' where copy_group_id = ?",
                group);
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, 9401, today, Instant.now().minusSeconds(120),
                "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047169L,
                "NSE_FO|47169", "NIFTY 23150 PE", 65, 100, 130_000, 500_000, 20, "PIA:enter",
                Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 25.0)));
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-pia", "SET-pia", "worker-P2", costs, none, 1e9)) {
            loop.tick(today, 20_000);
            Map<String, Object> pos = jdbc.queryForMap("select id, quantity_open from exec.position where broker_account_id = ? "
                    + "and status = 'OPEN'", paper);
            long id = ((Number) pos.get("id")).longValue(), first = ((Number) pos.get("quantity_open")).longValue();
            assertThat(first).isGreaterThan(130);
            // 20 Nov 2026: a person's paper exit sells at a bid of the last 5 minutes only (never the entry price)
            tick(3000047169L, "NIFTY 23150 PE", 101.5, "20 seconds");

            // 25 Nov 2026 (the exit desk's partial batch): the lane-judged exit sells the part asked, SOLD as asked
            ExitOutcome part = loop.exitPositionOutcome(paper, id, "kc-admin", today, 65L, true, Map.of("by_admin", true));
            assertThat(part.outcome()).isEqualTo(ExitOutcome.SOLD);
            assertThat(part.detail()).isEqualTo("65 of " + first + " sold as asked, " + (first - 65) + " stay open");
            assertThat(part.after()).isEqualTo(first - 65);
            assertThat(jdbc.queryForObject("select detail->>'quantity' from exec.audit_log where broker_account_id = ? "
                    + "and action = 'POSITION_EXIT'", String.class, paper)).isEqualTo("65");
            assertThat(loop.exitPositionOutcome(paper, id, "kc-admin", today, 100L, true, Map.of()).outcome())
                    .as("not whole lots: nothing sold").isEqualTo(ExitOutcome.REFUSED);
            long held = jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, id);
            assertThat(held).isEqualTo(first - 65);
            assertThat(held).as("room for the 130 below and a rest").isGreaterThan(130);

            assertThatThrownBy(() -> loop.exitPosition(paper, id, "kc-pia", today, 100L))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("whole number of lots");
            assertThat(loop.exitPosition(paper, id, "kc-pia", today, 130L)).singleElement().asString()
                    .contains("130 of " + held + " sold").contains((held - 130) + " stay open");
            assertThat(jdbc.queryForObject("select status || ':' || quantity_open || ':' || (realised_gross is not null) "
                    + "from exec.position where id = ?", String.class, id)).isEqualTo("OPEN:" + (held - 130) + ":true");
            assertThat(jdbc.queryForObject("select detail->>'quantity' from exec.audit_log where broker_account_id = ? "
                    + "and action = 'POSITION_EXIT' order by id desc limit 1", String.class, paper)).isEqualTo("130");

            // review 25 Nov 2026, the backstop: a LIVE entry on this paper account's simulated route is never "sold" here
            // (our record would close while the real position stayed at the broker); nothing booked
            long intent = jdbc.queryForObject("select entry_trade_intent_id from exec.position where id = ?", Long.class, id);
            String entryMode = jdbc.queryForObject("select execution_mode from exec.trade_intent where id = ?", String.class,
                    intent);
            jdbc.update("update exec.trade_intent set execution_mode = 'LIVE' where id = ?", intent);
            assertThat(loop.exitPosition(paper, id, "kc-pia", today, null)).singleElement().asString()
                    .contains("NOT exited, it was entered LIVE but this account's orders no longer go to its LIVE broker");
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, id))
                    .isEqualTo(held - 130);
            jdbc.update("update exec.trade_intent set execution_mode = ? where id = ?", entryMode, intent);

            // asking for more than is open sells what is open
            assertThat(loop.exitPosition(paper, id, "kc-pia", today, held * 10)).singleElement().asString()
                    .contains((held - 130) + " sold");
            assertThat(jdbc.queryForObject("select status || ':' || exit_reason || ':' || quantity_open from exec.position "
                    + "where id = ?", String.class, id)).isEqualTo("CLOSED:TRADER_EXIT:0");
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", group);
        }
    }

    /**
     * User 6 Dec 2026 ("the exit button should immediately trigger the broker exit"; still slow on Fri 4 Dec): a person's
     * exit is told the moment the broker accepted its sell, with no wait of its own between the call and the place (the
     * Kite simulator of a DRY_RUN account: nothing real is sent), and the audit says how long that took.
     */
    @Test
    void aPersonsExitIsToldTheBrokersAcceptanceWithNoWaitOfItsOwn() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("uma", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-uma", "SET-uma", "worker-U", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            long position = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, k.follower());
            List<String> acks = new java.util.concurrent.CopyOnWriteArrayList<>();
            java.util.concurrent.atomic.AtomicLong ackAt = new java.util.concurrent.atomic.AtomicLong();
            long t0 = System.nanoTime();
            List<String> lines = loop.exitPosition(k.follower(), position, "kc-uma", today, null, false, Map.of(),
                    line -> { ackAt.compareAndSet(0, System.nanoTime()); acks.add(line); });
            assertThat(lines).singleElement().asString().contains("1300 sold");
            assertThat(acks).singleElement().asString().startsWith("NIFTY 23100 PE: sell 1300 sent to the broker at limit ")
                    .contains("(order F");
            long sentMs = (ackAt.get() - t0) / 1_000_000;
            // the lane is free and the simulator answers at once: the stop's cancel and the order-book reads are all that
            // stand before the place (the stop's cancel is confirmed within one 250 ms poll)
            assertThat(sentMs).as("call to the broker's acceptance, ms").isLessThan(1_500);
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:TRADER_EXIT");
            String audit = jdbc.queryForObject("select detail::text from exec.audit_log where broker_account_id = ? and "
                    + "action = 'POSITION_EXIT'", String.class, k.follower());
            assertThat(audit).contains("\"lane_wait_ms\"").contains("\"sent_ms\"");
            assertThat(loop.exitWaiting(k.follower())).isFalse();
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /**
     * User 6 Dec 2026: an exit waited for the account's whole running turn (reconciliation, stop checks, marks, entries);
     * the turn then gave the lane up at its next safe point. Since 7 Dec 2026 a person's exit does not wait for the lane
     * at all: here the running turn never gives it up and the exit sells anyway. A lane exit (another worker's lease, a
     * manual exit's lane step) still makes a starting turn yield (below).
     */
    @Test
    void aRunningTurnNeedNotGiveTheLaneUpForAnExit() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("val", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-val", "SET-val", "worker-V", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            long position = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, k.follower());
            java.util.concurrent.atomic.AtomicBoolean yielded = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean end = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Future<?> turn = loop.onLane(k.follower(), () -> {   // a long turn that would yield
                busy.countDown();
                long until = System.nanoTime() + 20_000_000_000L;
                while (!end.get() && System.nanoTime() < until) {
                    if (loop.exitWaiting(k.follower())) {
                        yielded.set(true);
                        return;
                    }
                    java.util.concurrent.locks.LockSupport.parkNanos(5_000_000);
                }
            });
            assertThat(busy.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long asked = System.nanoTime();
            List<String> lines = loop.exitPosition(k.follower(), position, "kc-val", today, null, false, Map.of(), null);
            long tookMs = (System.nanoTime() - asked) / 1_000_000;
            assertThat(lines).singleElement().asString().contains("1300 sold");
            assertThat(tookMs).as("ms: not the turn's 20 s").isLessThan(5_000);
            assertThat(yielded.get()).as("the turn was never asked to give the lane up").isFalse();
            end.set(true);
            turn.get(10, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(loop.exitWaiting(k.follower())).isFalse();

            // a turn that starts while an exit waits reads and sends nothing (the exit has the lane)
            FollowerSimulator.DayResult quiet = new FollowerSimulator(dataSource, k.costs(),
                    FollowerRisk.load(Path.of("..", "config", "risk", "follower-risk.v3.yaml")), 1e9).yieldTo(() -> true)
                    .run(new AccountStore(dataSource).byId(k.follower()).orElseThrow(), k.group(), today);
            assertThat(quiet.reasons()).containsEntry("YIELDED_TO_EXIT", 1);
            assertThat(quiet.executed() + quiet.rejected() + quiet.skipped()).isZero();
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /**
     * User 7 Dec 2026 ("exit has become dead slow ... no exception to this, we are losing money"): myzerodha's exit waited
     * 289 s behind its account's turn. A person's exit now runs on its own thread: here the account's lane is held by a
     * "turn" that never yields, and the exit still sells at once (the Kite simulator of a DRY_RUN account: nothing real).
     */
    @Test
    void aPersonsExitSellsWhileTheAccountsTurnIsStuck() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("wes", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-wes", "SET-wes", "worker-W", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            long position = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, k.follower());
            java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.Future<?> stuck = loop.onLane(k.follower(), () -> {   // a turn that never yields
                busy.countDown();
                try {
                    release.await(60, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            assertThat(busy.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            long asked = System.nanoTime();
            List<String> lines = loop.exitPosition(k.follower(), position, "kc-wes", today, null, false, Map.of(), null);
            long tookMs = (System.nanoTime() - asked) / 1_000_000;
            assertThat(lines).singleElement().asString().contains("1300 sold");
            assertThat(tookMs).as("ms, with the lane held the whole time").isLessThan(3_000);
            assertThat(stuck.isDone()).as("the turn is still stuck").isFalse();
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:TRADER_EXIT");
            String audit = jdbc.queryForObject("select detail::text from exec.audit_log where broker_account_id = ? and "
                    + "action = 'POSITION_EXIT'", String.class, k.follower());
            assertThat(audit).contains("\"path\": \"exit thread\"").contains("\"sent_ms\"");
            release.countDown();
            stuck.get(5, java.util.concurrent.TimeUnit.SECONDS);
            loop.tick(today, 20_000);                              // the next turn: nothing left to sell, nothing breaks
            assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? and "
                    + "role = 'EMERGENCY_EXIT'", Integer.class, k.follower())).isEqualTo(1);
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /** User 7 Dec 2026: four clicks on myzerodha's Exit queued four exits. Clicks at the same moment sell once. */
    @Test
    void clicksAtTheSameMomentSellOnce() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("xan", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-xan", "SET-xan", "worker-X", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            long position = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, k.follower());
            java.util.concurrent.ExecutorService clicks = java.util.concurrent.Executors.newFixedThreadPool(4);
            java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
            List<java.util.concurrent.Future<List<String>>> answers = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                answers.add(clicks.submit(() -> {
                    go.await();
                    return loop.exitPosition(k.follower(), position, "kc-xan", today, null, false, Map.of(), null);
                }));
            }
            go.countDown();
            List<String> all = new java.util.ArrayList<>();
            for (java.util.concurrent.Future<List<String>> a : answers) {
                all.addAll(a.get(60, java.util.concurrent.TimeUnit.SECONDS));
            }
            clicks.shutdown();
            assertThat(all).anyMatch(l -> l.contains("1300 sold"));
            assertThat(jdbc.queryForObject("select coalesce(sum(quantity_filled), 0) from exec.order_execution where "
                    + "broker_account_id = ? and role = 'EMERGENCY_EXIT'", Long.class, k.follower()))
                    .as("sold once").isEqualTo(1300L);
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:TRADER_EXIT");
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /**
     * User 7 Dec 2026, Ravali's 09:24 exit: Kotak's order book could not be read, the LIVE guard sent nothing (NOT_SENT),
     * and nothing tried again; it was sold by hand 3 minutes later. A person's exit now tries again: here the first sale is
     * not sent (the venue says what the guard said), the second sells. The turn's own flatten still tries once.
     */
    @Test
    void anExitThatWasNotSentIsTriedAgain() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("yen", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-yen", "SET-yen", "worker-Y", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            BrokerAccount account = new AccountStore(dataSource).byId(k.follower()).orElseThrow();
            FollowerRisk risk = FollowerRisk.load(Path.of(account.riskFile()));
            FollowerVenue real = loop.connections().route(account, risk).venue();
            java.util.concurrent.atomic.AtomicInteger notSent = new java.util.concurrent.atomic.AtomicInteger(1);
            FollowerVenue flaky = (FollowerVenue) java.lang.reflect.Proxy.newProxyInstance(FollowerVenue.class
                    .getClassLoader(), new Class<?>[] {FollowerVenue.class}, (proxy, method, args) -> {
                        if (method.getName().equals("execute") && notSent.getAndDecrement() > 0) {
                            return FollowerVenue.Fill.none("NOT_SENT", "LIVE guard: the order book could not be read, "
                                    + "F1X1 not sent: GET /quick/user/orders timed out", Instant.now());
                        }
                        try {
                            return method.invoke(real, args);
                        } catch (java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
            long position = jdbc.queryForObject("select id from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Long.class, k.follower());

            // the turn's own flatten (no retries): one try, the rest keeps its stop
            List<String> once = new FollowerSimulator(dataSource, k.costs(), risk, flaky, none)
                    .flatten(account, today, p -> 100.0, "TRADER_EXIT", position);
            assertThat(once).singleElement().asString().contains("0 of 1300 sold (NOT_SENT LIVE guard: the order book "
                    + "could not be read").contains("1300 stay open");

            // review 7 Dec 2026: an exit whose worker lost the account's lease meanwhile does not try again (another
            // worker owns the account's orders and stops now)
            notSent.set(1);
            List<Long> none0 = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<String> lost = new FollowerSimulator(dataSource, k.costs(), risk, flaky, none)
                    .asExit(java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(10)).exitPause(none0::add)
                    .whileLeased(() -> false)
                    .flatten(account, today, p -> new FollowerSimulator.ExitPrice(100, "given", null), "TRADER_EXIT",
                            position, null, Map.of());
            assertThat(lost).singleElement().asString().contains("0 of 1300 sold (NOT_SENT").doesNotContain("tries");
            assertThat(none0).as("no pause, no second try").isEmpty();
            assertThat(positionState(k.follower())).startsWith("OPEN");

            // a person's exit: tried again, sold
            notSent.set(1);
            List<Long> pauses = new java.util.concurrent.CopyOnWriteArrayList<>();
            List<String> lines = new FollowerSimulator(dataSource, k.costs(), risk, flaky, none)
                    .asExit(java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(10)).exitPause(pauses::add)
                    .flatten(account, today, p -> new FollowerSimulator.ExitPrice(100, "given", null), "TRADER_EXIT",
                            position, null, Map.of());
            assertThat(lines).singleElement().asString().contains("1300 sold at").endsWith("(2 tries)");
            assertThat(pauses).containsExactly(250L);
            assertThat(positionState(k.follower())).isEqualTo("CLOSED:TRADER_EXIT");
            assertThat(jdbc.queryForObject("select detail->'tries'->>'NIFTY 23100 PE' from exec.audit_log where "
                    + "broker_account_id = ? and action = 'POSITION_EXIT' order by id desc limit 1", String.class,
                    k.follower())).isEqualTo("2");
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }

    /**
     * User 7 Dec 2026: with exits beside the turn, the turn's account-wide steps and the reconciliation's verdict must not
     * act on what an exit is selling. A reconciliation whose broker read saw an exit run is skipped (nothing judged, no
     * kill); one that starts while an exit runs is skipped; the turn's stop checks wait for the next turn.
     */
    @Test
    void theReconciliationAndTheTurnsStopChecksStandAsideWhileAnExitRuns() throws Exception {
        LocalDate today = LocalDate.now(ZoneId.of("Asia/Kolkata"));
        Kite k = enteredKiteFollower("zed", today);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "t-zed", "SET-zed", "worker-Z", k.costs(), none, 1e9)) {
            loop.tick(today, 20_000);
            BrokerAccount account = new AccountStore(dataSource).byId(k.follower()).orElseThrow();
            FollowerRisk risk = FollowerRisk.load(Path.of(account.riskFile()));
            com.autotrade.broker.BrokerConnection real = loop.connections().route(account, risk).connection();
            ExitGate gate = new ExitGate();
            // the broker shows the account flat (as right after an exit's fill) and an exit runs during the read
            com.autotrade.broker.BrokerConnection flatDuringExit = (com.autotrade.broker.BrokerConnection)
                    java.lang.reflect.Proxy.newProxyInstance(com.autotrade.broker.BrokerConnection.class.getClassLoader(),
                            new Class<?>[] {com.autotrade.broker.BrokerConnection.class}, (proxy, method, args) -> {
                                if (method.getName().equals("positions")) {
                                    assertThat(gate.enterExit(java.time.Duration.ofSeconds(1))).isTrue();
                                    gate.leaveExit();
                                    return List.of();
                                }
                                try {
                                    return method.invoke(real, args);
                                } catch (java.lang.reflect.InvocationTargetException e) {
                                    throw e.getCause();
                                }
                            });
            BrokerReconciler reconciler = new BrokerReconciler(dataSource, k.costs());
            int kills = jdbc.queryForObject("select count(*) from exec.kill_switch", Integer.class);
            for (int i = 0; i < 3; i++) {                         // a difference seen twice would engage the kill switch
                BrokerReconciler.Check c = reconciler.check(account, flatDuringExit, gate);
                assertThat(c.skipped()).isEqualTo("an exit ran during the check");
            }
            assertThat(jdbc.queryForObject("select count(*) from exec.kill_switch", Integer.class)).isEqualTo(kills);

            // an exit running now: the check does not even read; the turn's stop checks wait (WAITS_FOR_EXIT)
            java.util.concurrent.CountDownLatch inExit = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            Thread exit = Thread.ofPlatform().start(() -> {
                gate.enterExit(java.time.Duration.ofSeconds(1));
                inExit.countDown();
                try {
                    done.await(30, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    gate.leaveExit();
                }
            });
            assertThat(inExit.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(reconciler.check(account, flatDuringExit, gate).skipped()).isEqualTo("an exit runs on the account");
            FollowerSimulator.DayResult turn = new FollowerSimulator(dataSource, k.costs(), risk,
                    loop.connections().route(account, risk).venue(), none).exitGate(gate).run(account, k.group(), today);
            assertThat(turn.reasons()).containsKey("WAITS_FOR_EXIT");
            done.countDown();
            exit.join(5_000);
            assertThat(gate.exitsRunning()).isFalse();
            assertThat(reconciler.check(account, real, gate).skipped()).as("no exit: judged").isNull();
        } finally {
            jdbc.update("update acct.copy_group set enabled = false where id = ?", k.group());
        }
    }
}
