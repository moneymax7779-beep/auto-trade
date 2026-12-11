package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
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
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.BrokerException;
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderType;
import com.autotrade.broker.Quote;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.autotrade.zerodha.KiteSimulator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The Kite LIVE pilot (user, 2 Nov 2026): a ZERODHA follower switched LIVE, on follower-risk v7 at one lot an entry,
 * sends its orders to "the real Kite" (here a local simulator standing for api.kite.trade) behind the {@link LiveGuard}:
 * the entry and its resting stop reach Kite; a buy over one lot, a third contract, a sell beyond what is held, a strategy
 * outside the file's live list, an engaged GLOBAL_LIVE switch, an account without its LIVE switch and a drill on another
 * day never send anything.
 */
@Testcontainers(disabledWithoutDocker = true)
class LiveIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate DAY = IstMidnight.awaitClear();     // a member test reads the database clock too
    /**
     * The tests' one clock, today at 10:00 IST ({@code -Dexecution.it.time=HH:mm} for another time; the entries that
     * should reach Kite need one before the 15:10 last LIVE entry): subscriptions, decisions and the LIVE checks read it,
     * never the wall clock. Decisions made at the wall clock were STALE_SIGNAL against a fixed 10:00 check clock before
     * 09:59, and fell "before" a subscription stamped by the database container's clock, a few ms ahead of the JVM's,
     * so FanOut gave them no intent (6 Nov 2026).
     */
    private static final Clock CLOCK = Clock.fixed(DAY.atTime(LocalTime.parse(System.getProperty("execution.it.time",
            "10:00"))).atZone(IST).toInstant(), IST);
    private static final String V7 = "../config/risk/follower-risk.v7.yaml";
    private static final String V11 = "../config/risk/follower-risk.v11.yaml";
    private static final String V14 = "../config/risk/follower-risk.v14.yaml";
    private static final String V15 = "../config/risk/follower-risk.v15.yaml";
    private static final String V16 = "../config/risk/follower-risk.v16.yaml";
    private static final String V17 = "../config/risk/follower-risk.v17.yaml";
    private static final String V23 = "../config/risk/follower-risk.v23.yaml";
    private static final String V24 = "../config/risk/follower-risk.v24.yaml";
    private static final String V28 = "../config/risk/follower-risk.v28.yaml";
    private static final String V32 = "../config/risk/follower-risk.v32.yaml";
    /** The worker's broker rules (16 Nov 2026, A1): ZERODHA's last LIVE entry 15:10, square-off 15:20. */
    private static final BrokerRules RULES = BrokerRules.load(Path.of("..", "config", "brokers", "broker-rules.v1.yaml"));
    private static final int LOT = 65;
    private static final String[] KEYS = {"NSE_FO|47168", "NSE_FO|47169", "NSE_FO|47170"};
    private static final String[] SYMBOLS = {"NIFTY 23100 PE", "NIFTY 23150 PE", "NIFTY 23200 PE"};
    private static final String[] KITE_SYMBOLS = {"NIFTY26X0323100PE", "NIFTY26X0323150PE", "NIFTY26X0323200PE"};
    private static final double[] STRIKES = {23100, 23150, 23200};

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static CostModel costs;
    private static int seq;

    /** Stands for api.kite.trade: in LIVE, orders do reach it. */
    private KiteSimulator kite;
    private final AtomicReference<Optional<BrokerSessions.Access>> session = new AtomicReference<>();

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
        costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs", "india-index-options-costs.v2.yaml")));
        long snapshot = jdbc.queryForObject("insert into ref.instrument_snapshot (snapshot_date, source, file_sha256, "
                + "instruments) values (?, 'UPSTOX:NSE-live.json.gz', 'live', 3) returning id", Long.class, DAY);
        for (int i = 0; i < KEYS.length; i++) {
            jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                    + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values "
                    + "(?, ?, ?, 'NSE_FO', 'NSE', 'PE', 'NIFTY', ?, ?, ?, ?, 0.05, 1755, true)", snapshot, KEYS[i],
                    KEYS[i].substring(7), SYMBOLS[i], DAY.plusDays(2), STRIKES[i], LOT);
        }
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    @BeforeEach
    void realKite() throws Exception {
        kite = new KiteSimulator(0, "real-key", "real-secret", 1_500);
        for (int i = 0; i < KEYS.length; i++) {
            kite.list(new KiteSimulator.Listing(Long.parseLong(KEYS[i].substring(7)), "NFO", KITE_SYMBOLS[i], "NIFTY",
                    DAY.plusDays(2).toString(), STRIKES[i], "PE", LOT, 0.05));
            kite.depth(KEYS[i], List.of(new Quote.Level(99.5, 65_000)), List.of(new Quote.Level(100.0, 65_000)), 99.8);
        }
        kite.funds(800_000);
        session.set(Optional.of(new BrokerSessions.Access("real-key", "day-token")));
    }

    @AfterEach
    void close() {
        kite.close();
    }

    /** A ZERODHA follower on v7 at one lot an entry, switched LIVE ({@code live}) or LIVE without its switch. */
    private BrokerAccount account(long group, boolean live, String... strategies) {
        return account(group, live, V7, 0, strategies);
    }

    /** A ZERODHA follower on {@code riskFile} at {@code sizeStep} (v11: 100 = full size from the allocation). */
    private BrokerAccount account(long group, boolean live, String riskFile, double sizeStep, String... strategies) {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long id = accounts.ensureFollowerAccount(tenant, owner, "KITE-L" + n, BrokerType.ZERODHA, TradeMode.DRY_RUN,
                200_000, EquityMode.FIXED, DAY, riskFile, sizeStep);
        long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, name, "
                + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', ?, 'file:kite-key', 'file:kite-secret') returning id",
                Long.class, tenant, "kite-app-" + n);
        jdbc.update("update acct.broker_account set credential_profile_id = ?, trade_mode = 'LIVE', "
                + "live_trading_enabled = ? where id = ?", profile, live, id);
        new FanOut(dataSource).withClock(CLOCK).subscribe(group, id, List.of(strategies), 1.0);
        return accounts.byId(id).orElseThrow();
    }

    private long group() {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIG-L" + n, 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        return accounts.ensureCopyGroup(tenant, "LIVEPILOT-" + n, signal);
    }

    private long signalSession(long group) {
        return jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values (?, 'PAPER_REPLAY', ?, 'it', 'live-set', 'sha256:it', "
                + "'{}'::jsonb, 'it', 'DONE') returning id", Long.class, "SIG-" + group, DAY);
    }

    /** An ENTER of {@code strategy} in contract {@code i}, decided at {@link #CLOCK}, fanned out. */
    private void enter(long group, long sessionId, String strategy, int i) {
        enter(group, sessionId, strategy, i, Double.NaN);
    }

    /** The same, with the signal's futures RVOL ({@code rvol_tod}; NaN: none published). */
    private void enter(long group, long sessionId, String strategy, int i, double rvol) {
        enter(group, sessionId, strategy, i, rvol, Map.of());
    }

    /** The same, with more context (v17: the set's budgets under budget:<strategy>). */
    private void enter(long group, long sessionId, String strategy, int i, double rvol, Map<String, Double> extra) {
        int n = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                group) + 1;
        long token = 3_000_000_000L + Long.parseLong(KEYS[i].substring(7));
        Map<String, Double> sizing = new java.util.HashMap<>(
                Map.of("strategy_lots", 40.0, "intended_lots", 40.0, "liquidity_lots", 1000.0, "stop_pct", 25.0));
        if (!Double.isNaN(rvol)) {
            sizing.put("rvol_tod", rvol);
        }
        sizing.putAll(extra);
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, sessionId, DAY, CLOCK.instant(), strategy, 2,
                "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", token, KEYS[i], SYMBOLS[i], LOT, 100,
                260_000, 500_000, 0, group + ":" + sessionId + ":" + n, sizing));
        new FanOut(dataSource).fanOut(group, DAY);
    }

    private BrokerConnections registry() {
        return new BrokerConnections(dataSource, 1e9,
                List.of(new ZerodhaDryRunAdapter(dataSource, 1e9, a -> session.get(), kite.baseUri())));
    }

    /** The account's follower over its LIVE route, with the waits shortened. */
    private FollowerSimulator follower(BrokerConnections registry, BrokerAccount account) {
        FollowerRisk risk = FollowerRisk.load(Path.of(account.riskFile()));
        BrokerConnections.Route route = registry.route(account, risk);
        assertThat(route.venue()).as(route.description()).isNotNull();
        BrokerVenue venue = new BrokerVenue(dataSource, route.connection(), risk.orders().fast(), (k, u) -> 1755L, o -> { });
        return new FollowerSimulator(dataSource, costs, risk, venue, null).withBrokerRules(RULES).withClock(CLOCK);
    }

    private static String intentState(BrokerAccount a) {
        return jdbc.queryForObject("select i.state || coalesce('_' || i.reject_code, '') from exec.trade_intent i "
                + "where i.broker_account_id = ? order by i.id desc limit 1", String.class, a.id());
    }

    @Test
    void aLiveEntryFollowsItsSignalAtOnceOrNotAtAll() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        Instant decided = CLOCK.instant();                                          // decided 10:00, run at 10:02
        try (BrokerConnections registry = registry()) {
            follower(registry, a).withClock(Clock.fixed(decided.plusSeconds(120), IST)).run(a, group, DAY);
        }
        assertThat(intentState(a)).isEqualTo("REJECTED_STALE_SIGNAL");
        assertThat(kite.requests("place")).as("nothing sent").isZero();
    }

    @Test
    void noLiveEntryJustBeforeTheSquareOff() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        Instant at1512 = DAY.atTime(15, 12).atZone(IST).toInstant();
        Instant decided = CLOCK.instant();
        Instant clockAt = decided.isAfter(at1512) ? decided.plusSeconds(1)    // a clock set late in the day: the same day
                : at1512;                                                    // decided earlier: 15:12 today
        try (BrokerConnections registry = registry()) {
            follower(registry, a).withClock(Clock.fixed(clockAt, IST)).run(a, group, DAY);
        }
        assertThat(intentState(a)).isEqualTo("REJECTED_LATE_ENTRY");
        assertThat(kite.requests("place")).as("nothing sent").isZero();
    }

    @Test
    void theLastLiveEntryIsTheAccountsBrokersAndNoneWithoutTheRules() throws Exception {
        // 16 Nov 2026 (A1): the last LIVE entry was one 15:10 for every broker; it is now the broker rules' for the
        // account's broker, and a follower without the rules takes no LIVE entry at all
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            BrokerVenue venue = new BrokerVenue(dataSource, registry.route(a, FollowerRisk.load(Path.of(V7))).connection(),
                    FollowerRisk.load(Path.of(V7)).orders().fast(), (k, u) -> 1755L, o -> { });
            new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(V7)), venue, null).withClock(CLOCK)
                    .run(a, group, DAY);
        }
        assertThat(intentState(a)).isEqualTo("REJECTED_NO_BROKER_RULES");

        long group2 = group();
        BrokerAccount b = account(group2, true, "ma-cross");
        enter(group2, signalSession(group2), "ma-cross", 0);
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("broker-rules");
        java.nio.file.Path file = java.nio.file.Files.createDirectories(dir.resolve("config/brokers"))
                .resolve("broker-rules.v1.yaml");
        LocalTime clockTime = CLOCK.instant().atZone(IST).toLocalTime().withSecond(0).withNano(0);
        org.junit.jupiter.api.Assumptions.assumeTrue(clockTime.isBefore(LocalTime.of(15, 10)),
                "a clock before v1's 15:10, so only the moved last entry refuses");
        String time = clockTime.toString();                       // ZERODHA's last LIVE entry moved to the clock's minute
        java.nio.file.Files.writeString(file, java.nio.file.Files.readString(Path.of("..", "config", "brokers",
                "broker-rules.v1.yaml")).replace("last_live_entry: \"15:10\"", "last_live_entry: \"" + time + "\"")
                .replace("config/costs/", Path.of("..", "config", "costs").toAbsolutePath().normalize() + "/"));
        BrokerRules early = BrokerRules.load(file);
        try (BrokerConnections registry = registry()) {
            follower(registry, b).withBrokerRules(early).run(b, group2, DAY);
        }
        assertThat(intentState(b)).as("ZERODHA's last LIVE entry read from the rules").isEqualTo("REJECTED_LATE_ENTRY");
        assertThat(kite.requests("place")).as("nothing sent").isZero();
    }

    @Test
    void aLiveEntryOfOneLotAndItsStopReachKite() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                a.id())).as("one lot, whatever the signal's 40").isEqualTo((long) LOT);
        assertThat(kite.requests("place")).as("the entry and its resting stop were sent to Kite").isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? "
                + "and role = 'STOP'", Integer.class, a.id())).isEqualTo(1);
    }

    @Test
    void aV11LiveEntryIsSizedFromTheAllocationAndItsStopCoversAllOfIt() {
        long group = group();
        BrokerAccount a = account(group, true, V11, 100, "ma-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        // the signal's 40 lots on a 260,000 budget at 5 L reference capital; this account's 2 L: 104,000, 16 lots at 100
        long held = jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                a.id());
        assertThat(held).as("the allocation's share of the signal, not one lot").isEqualTo(16L * LOT);
        assertThat(jdbc.queryForObject("select max(quantity_requested) from exec.order_execution where broker_account_id = ? "
                + "and role = 'STOP'", Long.class, a.id())).as("the broker stop covers the whole position").isEqualTo(held);
    }

    /**
     * v12 (A-378): at size step 40 % an entry whose signal carries RVOL >= 2.5 is taken at full size; below 2.5, or with no
     * RVOL published, the step applies exactly as on v11. The 2 L account's budget is 1,04,000 (16 lots at 100); at RVOL
     * 3.0 the v17 boost (1.5x on spare capital) makes it 1,56,000 = 24 lots.
     */
    @Test
    void aV12EntryAtHighRvolIsFullSizeOtherwiseTheSizeStepApplies() {
        String v12 = "../config/risk/follower-risk.v12.yaml";
        long[] lots = new long[5];
        Object[][] cases = {{v12, 3.0}, {V11, 3.0}, {v12, 2.0}, {V11, 2.0}, {v12, Double.NaN}};
        for (int c = 0; c < cases.length; c++) {
            long group = group();
            BrokerAccount a = account(group, true, (String) cases[c][0], 40, "ma-cross");
            enter(group, signalSession(group), "ma-cross", 0, (Double) cases[c][1]);
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, group, DAY);
            }
            lots[c] = jdbc.queryForObject("select coalesce(sum(quantity_open), 0) from exec.position "
                    + "where broker_account_id = ?", Long.class, a.id()) / LOT;
        }
        assertThat(lots[0]).as("v12, RVOL 3.0: full size (boosted)").isEqualTo(24);
        assertThat(lots[1]).as("v11, RVOL 3.0: 40 % of 24").isEqualTo(9);
        assertThat(lots[2]).as("v12, RVOL 2.0: the step applies, 40 % of the boosted 24").isEqualTo(9);
        assertThat(lots[3]).as("v11, RVOL 2.0").isEqualTo(9);
        assertThat(lots[4]).as("v12, no RVOL published: 40 % of 16").isEqualTo(6);
    }

    /**
     * A-378's arms as they run: PAPER followers (simulated fills, no broker) on v12 and v11 at 40 %. The same signal at
     * RVOL 3.0 gives the v12 arm full size and the v11 arm 40 %; at RVOL 1.0 (no boost) both take 40 % of 16 lots.
     */
    @Test
    void paperArmsOnV12AndV11DifferOnlyOnHighRvolEntries() {
        String v12 = "../config/risk/follower-risk.v12.yaml";
        Object[][] cases = {{v12, 3.0, 24L}, {V11, 3.0, 9L}, {v12, 1.0, 6L}, {V11, 1.0, 6L}};
        for (Object[] c : cases) {
            long group = group();
            int n = ++seq;
            AccountStore accounts = new AccountStore(dataSource);
            long tenant = accounts.ensureTenant("owner");
            long owner = accounts.ensureUser("kc-owner", "owner");
            long id = accounts.createFollowerAccount(tenant, owner, "PAPER-A378-" + n, BrokerType.PAPER, TradeMode.PAPER,
                    200_000, EquityMode.FIXED, DAY, (String) c[0], 40);
            new FanOut(dataSource).withClock(CLOCK).subscribe(group, id, List.of("ma-cross"), 1.0);
            BrokerAccount a = accounts.byId(id).orElseThrow();
            enter(group, signalSession(group), "ma-cross", 0, (Double) c[1]);
            new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(a.riskFile())), 1e9).withClock(CLOCK)
                    .run(a, group, DAY);
            assertThat(jdbc.queryForObject("select coalesce(sum(quantity_open), 0) from exec.position "
                    + "where broker_account_id = ?", Long.class, id) / LOT).as(c[0] + " at RVOL " + c[1]).isEqualTo(c[2]);
        }
    }

    @Test
    void aV11DailyLossWithOpenPositionsSellsEverythingAndStopsEntriesForTheDay() {
        long group = group();
        BrokerAccount a = account(group, true, V11, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enter(group, session, "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            long held = jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?",
                    Long.class, a.id());
            assertThat(held).isEqualTo(16L * LOT);

            // the bid drops 9 a unit: 1,040 x 9 = 9,360 open loss, under the 10,000 limit: nothing happens
            kite.depth(KEYS[0], List.of(new Quote.Level(91.0, 65_000)), List.of(new Quote.Level(91.5, 65_000)), 91.2);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                    a.id())).isEqualTo("OPEN");

            // 11 a unit: 11,440 open loss: past the limit, sold now (the next mark is 5 s later)
            kite.depth(KEYS[0], List.of(new Quote.Level(89.0, 65_000)), List.of(new Quote.Level(89.5, 65_000)), 89.2);
            FollowerSimulator later = follower.withClock(Clock.fixed(CLOCK.instant().plusSeconds(6), IST));
            later.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select status || ' ' || quantity_open from exec.position "
                    + "where broker_account_id = ?", String.class, a.id())).isEqualTo("CLOSED 0");
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'DAILY_LOSS_STOP'", Integer.class, a.id())).isEqualTo(1);

            // a new entry the same day is refused, here and by a fresh follower (a restarted worker)
            enter(group, session, "oi-burst-cross", 1);
            later.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("REJECTED_DAILY_LOSS");
        }
        try (BrokerConnections registry = registry()) {
            enter(group, signalSession(group), "ma-cross", 2);
            FollowerSimulator restarted = follower(registry, a).withClock(Clock.fixed(CLOCK.instant().plusSeconds(7), IST));
            restarted.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("REJECTED_DAILY_LOSS");

            // user 10 Dec 2026 ("manual override should always be honored"; 9 Dec it was not): a person who raises the
            // capital and loss limit after the day's stop reopens entries: the day is judged by the new limit
            jdbc.update("update acct.broker_account set daily_loss_limit = 50000, allocated_capital = allocated_capital * 2 "
                    + "where id = ?", a.id());
            jdbc.update("insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail) select tenant_id, "
                    + "id, 'satya', 'ACCOUNT_SETTINGS', '{\"dailyLossLimit\": 50000}'::jsonb from acct.broker_account "
                    + "where id = ?", a.id());
            BrokerAccount raised = new AccountStore(dataSource).byId(a.id()).orElseThrow();
            enter(group, signalSession(group), "oi-burst-cross", 1);
            restarted.withClock(Clock.fixed(CLOCK.instant().plusSeconds(8), IST)).run(raised, group, DAY);
            assertThat(intentState(a)).as("a raised limit after the day's stop").isEqualTo("EXECUTED");
        }
        try (BrokerConnections registry = registry()) {
            // and a worker restarted after that change keeps it (the latch counts only what came after the change)
            BrokerAccount raised = new AccountStore(dataSource).byId(a.id()).orElseThrow();
            enter(group, signalSession(group), "ma-cross", 2);
            follower(registry, raised).withClock(Clock.fixed(CLOCK.instant().plusSeconds(9), IST)).run(raised, group, DAY);
            // past the daily-loss check: refused only by the lots already held
            assertThat(intentState(a)).as("after a restart").isEqualTo("REJECTED_MAX_LOTS");

            // lowering it again below the day's loss latches on the next entry
            jdbc.update("update acct.broker_account set daily_loss_limit = 5000 where id = ?", a.id());
            BrokerAccount lowered = new AccountStore(dataSource).byId(a.id()).orElseThrow();
            enter(group, signalSession(group), "oi-burst-cross", 1);
            follower(registry, lowered).withClock(Clock.fixed(CLOCK.instant().plusSeconds(10), IST)).run(lowered, group, DAY);
            assertThat(intentState(a)).as("a limit lowered under the day's loss").isEqualTo("REJECTED_DAILY_LOSS");
        }
    }

    /**
     * Review 2 Dec 2026: the daily loss stop counts the broker's own day too. Rs 10,000 limit; our 16 lots are 1 a unit
     * down (1,040 open loss), far from it; a hand trade the broker reports closed at -12,000 today takes the broker's day
     * past the limit, so ours are sold and entries stop (basis BROKER). Without the broker's day nothing happens.
     */
    @Test
    void aHandTradeLossTheBrokerReportsCountsTowardTheDailyLossStop() {
        long group = group();
        BrokerAccount a = account(group, true, V11, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            Map<String, Object> ours = jdbc.queryForMap("select quantity_open, average_entry from exec.position "
                    + "where broker_account_id = ?", a.id());
            long held = ((Number) ours.get("quantity_open")).longValue();
            double average = ((Number) ours.get("average_entry")).doubleValue();
            kite.depth(KEYS[0], List.of(new Quote.Level(average - 1, 65_000)), List.of(new Quote.Level(average - 0.5,
                    65_000)), average - 0.8);
            FollowerSimulator later = follower.withClock(Clock.fixed(CLOCK.instant().plusSeconds(6), IST));
            later.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                    a.id())).as("ours alone: about 1,040 down").isEqualTo("OPEN");

            BrokerReconciler.BrokerDay brokerDay = new BrokerReconciler.BrokerDay(CLOCK.instant().plusSeconds(10), List.of(
                    new BrokerPosition(3000047168L, KITE_SYMBOLS[0], held, average, KEYS[0], held, 0, held * average, 0),
                    new BrokerPosition(3000047170L, KITE_SYMBOLS[2], 0, 0, KEYS[2], 650, 650, 78_000, 66_000)));
            // the same hand trade at the broker itself: the check reads the broker's positions again before it trips
            kite.holding(KEYS[2], 650, 120);
            kite.sold(KEYS[2], 650, 66_000 / 650.0);
            FollowerSimulator withBroker = later.withBrokerDay(brokerDay)
                    .withClock(Clock.fixed(CLOCK.instant().plusSeconds(12), IST));
            withBroker.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select status || ' ' || quantity_open from exec.position "
                    + "where broker_account_id = ?", String.class, a.id())).isEqualTo("CLOSED 0");
            assertThat(jdbc.queryForObject("select detail ->> 'basis' from exec.audit_log where broker_account_id = ? "
                    + "and action = 'DAILY_LOSS_STOP'", String.class, a.id())).isEqualTo("BROKER");
        }
    }

    /**
     * 10 Dec 2026 (myzerodha 12:18:55): a broker stop that filled before our book booked it. Rs 10,000 limit, 16 lots
     * (1,040). The broker sold all of them 2 a unit down (2,080 lost); our book still has them open, and the bid has since
     * dropped 11 a unit (11,440 on our book: past the limit). The broker's positions read before tripping show the sale:
     * the day is 2,080 down, nothing trips and entries go on. Without that sale at the broker the same bid trips.
     */
    @Test
    void aBrokerStopThatFilledBeforeOurBookBookedItDoesNotTripTheDailyLoss() {
        long group = group();
        BrokerAccount a = account(group, true, V11, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            Map<String, Object> ours = jdbc.queryForMap("select quantity_open, average_entry from exec.position "
                    + "where broker_account_id = ?", a.id());
            long held = ((Number) ours.get("quantity_open")).longValue();
            double average = ((Number) ours.get("average_entry")).doubleValue();
            assertThat(held).isEqualTo(16L * LOT);

            kite.sold(KEYS[0], held, average - 2);
            kite.depth(KEYS[0], List.of(new Quote.Level(average - 11, 65_000)), List.of(new Quote.Level(average - 10.5,
                    65_000)), average - 10.8);
            follower.withClock(Clock.fixed(CLOCK.instant().plusSeconds(6), IST)).run(a, group, DAY);
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'DAILY_LOSS_STOP'", Integer.class, a.id())).as("sold at the broker 2 down").isZero();

            enter(group, signalSession(group), "oi-burst-cross", 1);
            follower.withClock(Clock.fixed(CLOCK.instant().plusSeconds(7), IST)).run(a, group, DAY);
            assertThat(intentState(a)).as("entries go on").isNotEqualTo("REJECTED_DAILY_LOSS");
        }
    }

    /**
     * v14 (review 19 Nov 2026): the stop-risk cap. Rs 10,000 day limit, a 25 % broker stop filled at its limit 5 % lower
     * loses 28.75 % of the premium: 65 x 100 x 0.2875 = 1,868.75 a lot, so 5 lots fit (9,343.75), not v11's 16. A second
     * entry while those are open has 656 of room: under one lot, refused.
     */
    @Test
    void aV14EntryIsSizedDownByTheStopRiskCapAndASecondOneIsRefused() {
        long group = group();
        BrokerAccount a = account(group, true, V14, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enter(group, session, "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                    a.id())).as("sized to the cap, not the allocation's 16 lots").isEqualTo(5L * LOT);
            enter(group, session, "oi-burst-cross", 1);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("REJECTED_STOP_RISK");
        }
    }

    /**
     * v15 (user 19 Nov 2026): the day's realised loss comes off the stop-risk room. Rs 10,000 limit; the first entry takes
     * 5 lots (as v14), is sold 15 a unit lower (5 x 65 x 15 = 4,875 lost plus charges); the next entry has about 5,000
     * of room left: 2 lots of 1,868.75, where v14 would take 5 again.
     */
    @Test
    void aV15EntryAfterALossIsSizedByWhatIsLeftOfTheDaysLimit() {
        long group = group();
        BrokerAccount a = account(group, true, V15, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enter(group, session, "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                    a.id())).isEqualTo(5L * LOT);
            kite.depth(KEYS[0], List.of(new Quote.Level(85.0, 65_000)), List.of(new Quote.Level(85.5, 65_000)), 85.2);
            exit(group, session, 0);
            follower.run(a, group, DAY);
            double lost = jdbc.queryForObject("select realised_gross - charges from exec.position where broker_account_id = ? "
                    + "and status = 'CLOSED'", Double.class, a.id());
            assertThat(lost).isLessThan(-4_875).isGreaterThan(-5_600);
            enter(group, session, "oi-burst-cross", 1);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ? "
                    + "and status = 'OPEN'", Long.class, a.id())).as("what is left of the day's limit").isEqualTo(2L * LOT);
        }
    }

    /** The set's budgets the signal source publishes (follower-risk v17): mac 2.6 L (the decision's), obc and wbr 2.5 L. */
    private static final Map<String, Double> SET_BUDGETS = Map.of("budget:ma-cross", 260_000.0,
            "budget:oi-burst-cross", 250_000.0, "budget:wall-break-rider", 250_000.0);

    /** A v16/v17 LIVE follower (2 L, full size, a 1 L day limit so the stop-risk cap does not bind) choosing {@code live}. */
    private long liveEntry(String riskFile, List<String> live) {
        long group = group();
        BrokerAccount a = account(group, true, riskFile, 100, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set daily_loss_limit = 100000 where id = ?", a.id());
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(riskFile)), live);
        enter(group, signalSession(group), "ma-cross", 0, Double.NaN, SET_BUDGETS);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        return jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                a.id()) / LOT;
    }

    /**
     * v17 (user 22 Nov 2026): the strategies selected for LIVE share the whole equity in PAPER-1's proportions, never less
     * than today. 2 L account, signal budget 2.6 L at 5 L reference = 1,04,000 = 16 lots (v11/v16). With only ma-cross
     * selected (obc deselected, wbr not subscribed) it fills the equity: 5 / 2.6 = 2,00,000, from spare capital only
     * (0.97 x 2 L free = 1,94,000) = 29 lots at 6,500. With mac and obc selected (5.1 L of budgets, over 100 %) nothing
     * changes. On v16 nothing changes either way.
     */
    @Test
    void aV17LiveEntryFillsTheEquityAmongTheSelectedStrategiesNeverLess() {
        assertThat(liveEntry(V17, List.of("ma-cross"))).as("mac alone fills the spare equity").isEqualTo(29L);
        assertThat(liveEntry(V17, List.of("ma-cross", "oi-burst-cross"))).as("already 100 %: unchanged").isEqualTo(16L);
        assertThat(liveEntry(V16, List.of("ma-cross"))).as("v16: today's fraction").isEqualTo(16L);
    }

    /** An ENTER like {@link #enter} with the decision's own premium budget (sbr-sized 50,000 at the 5 L reference). */
    private void enterWithBudget(long group, long sessionId, String strategy, int i, double budget) {
        int n = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                group) + 1;
        long token = 3_000_000_000L + Long.parseLong(KEYS[i].substring(7));
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, sessionId, DAY, CLOCK.instant(), strategy, 2,
                "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", token, KEYS[i], SYMBOLS[i], LOT, 100,
                budget, 500_000, 0, group + ":" + sessionId + ":" + n, Map.of("strategy_lots", 40.0, "intended_lots", 40.0,
                "liquidity_lots", 1000.0, "stop_pct", 25.0)));
        new FanOut(dataSource).fanOut(group, DAY);
    }

    /** A Rs 20,000 LIVE follower on {@code riskFile} at the one-lot pilot (size step 0), as myzerodha on 1 Dec. */
    private BrokerAccount smallAccount(long group, String riskFile) {
        BrokerAccount a = account(group, true, riskFile, 0, "ma-cross", "oi-burst-cross", "wall-break-rider");
        jdbc.update("update acct.broker_account set allocated_capital = 20000, daily_loss_limit = 6600 where id = ?", a.id());
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(riskFile)),
                List.of("ma-cross", "oi-burst-cross", "wall-break-rider"));
        return new AccountStore(dataSource).byId(a.id()).orElseThrow();
    }

    /**
     * v24 (A-745, user 1 Dec 2026): a small account trades from one pool. Rs 20,000 equity; one lot is 65 x ~100 = ~6,500,
     * its 25 % stop (+5 % limit offset) risks ~1,870, within 15 % of the equity (3,000). A 50,000-budget signal gets
     * 50,000 x 20,000 / 5 L = 2,000 on v23: under one lot, refused SIZE (1 Dec: 4 of 5 entries). On v24 it buys a lot;
     * a second strategy's entry fits in what is free; a third is refused at the pool's two open positions.
     */
    @Test
    void aV24SmallAccountTakesEntriesFromThePoolNotTheStrategyShare() {
        long g23 = group();
        BrokerAccount split = smallAccount(g23, V23);
        enterWithBudget(g23, signalSession(g23), "ma-cross", 0, 50_000);
        try (BrokerConnections registry = registry()) {
            follower(registry, split).run(split, g23, DAY);
        }
        assertThat(intentState(split)).as("v23: the strategy's share is under one lot").isEqualTo("REJECTED_SIZE");

        long group = group();
        BrokerAccount a = smallAccount(group, V24);
        long session = signalSession(group);
        enterWithBudget(group, session, "ma-cross", 0, 50_000);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ? "
                    + "and strategy_id = 'ma-cross'", Long.class, a.id())).as("the pool: one lot (the 15 % risk cap)")
                    .isEqualTo((long) LOT);
            enterWithBudget(group, session, "oi-burst-cross", 1, 50_000);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ? "
                    + "and strategy_id = 'oi-burst-cross'", Long.class, a.id())).as("a second one fits what is free")
                    .isEqualTo((long) LOT);
            enterWithBudget(group, session, "wall-break-rider", 2, 250_000);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).as("two open: the pool's limit").isEqualTo("REJECTED_POOL_MAX_OPEN");
        }
    }

    /**
     * v24 (review 1 Dec 2026): a low-priority strategy (sbr) enters the pool only while half the equity is free. Rs 12,000:
     * ma-cross takes one lot (~6,500; its ~1,870 stop risk is over 15 % = 1,800 but within 1.5x, so one lot); 5,500 is left,
     * under half of 12,000: sbr is refused POOL_LOW_PRIORITY (the open limit, 2, is not reached).
     */
    @Test
    void aV24LowPriorityStrategyWaitsForHalfThePoolFree() {
        long group = group();
        BrokerAccount a = account(group, true, V24, 0, "ma-cross", "session-break-retest");
        jdbc.update("update acct.broker_account set allocated_capital = 12000, daily_loss_limit = 4000 where id = ?", a.id());
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(V24)),
                List.of("ma-cross", "session-break-retest"));
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enterWithBudget(group, session, "ma-cross", 0, 250_000);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                    a.id())).isEqualTo((long) LOT);
            enterWithBudget(group, session, "session-break-retest", 1, 50_000);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("REJECTED_POOL_LOW_PRIORITY");
        }
    }

    /**
     * v28 (user 6 Dec 2026: "If the capital is 1 lac and less - allocate money 100% to any signal if other strategies
     * generate signals ignore"; "utilize 97% and shouldn't exceed daily stop loss limit", 22 %; "while a position is
     * open"). Rs 1,00,000 exactly (v25's pool was under Rs 1 L only), day loss limit Rs 22,000: ma-cross's signal takes
     * 97 % of the capital (14 lots of 65 at ~100), not sized down by the stop-risk cap; its 25 % broker stop would lose
     * ~26 K, so the stop rests where a fill at its limit loses at most 22 K. oi-burst-cross's signal is refused while it is
     * open; after ma-cross's exit sells it, wall-break-rider's signal takes the capital again.
     */
    @Test
    void aV28AccountOfOneLakhPutsOneSignalAtATimeOnNinetySevenPercentWithinTheDayLimit() {
        long group = group();
        BrokerAccount a = account(group, true, V28, 0, "ma-cross", "oi-burst-cross", "wall-break-rider");
        jdbc.update("update acct.broker_account set allocated_capital = 100000, daily_loss_limit = 22000 where id = ?",
                a.id());
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(V28)),
                List.of("ma-cross", "oi-burst-cross", "wall-break-rider"));
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enterWithBudget(group, session, "ma-cross", 0, 50_000);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            Map<String, Object> pos = jdbc.queryForMap("select quantity_open, average_entry, stop_pct from exec.position "
                    + "where broker_account_id = ? and strategy_id = 'ma-cross'", a.id());
            long quantity = ((Number) pos.get("quantity_open")).longValue();
            double average = ((Number) pos.get("average_entry")).doubleValue();
            double stop = ((Number) pos.get("stop_pct")).doubleValue();
            assertThat(quantity * average).as("97 % of Rs 1 L, whole lots").isBetween(97_000 - LOT * average, 97_000.0);
            assertThat(stop).as("tighter than the strategy's 25 %, at least the pool's 10 %").isLessThan(25).isGreaterThanOrEqualTo(10);
            assertThat(quantity * average * FollowerSimulator.lossShare(stop, 5)).as("a fill at the stop's limit")
                    .isLessThanOrEqualTo(22_000);
            assertThat(quantity * average * FollowerSimulator.lossShare(stop + 1, 5)).as("not tighter than it needs")
                    .isGreaterThan(22_000);

            enterWithBudget(group, session, "oi-burst-cross", 1, 250_000);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).as("another strategy while one is open").isEqualTo("REJECTED_POOL_MAX_OPEN");

            exit(group, session, 0);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? and status = "
                    + "'OPEN'", Integer.class, a.id())).isZero();
            enterWithBudget(group, session, "wall-break-rider", 2, 50_000);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForObject("select quantity_open * average_entry from exec.position where "
                    + "broker_account_id = ? and strategy_id = 'wall-break-rider'", Double.class, a.id()))
                    .as("sold: the next signal takes the capital again").isGreaterThan(85_000);
        }
    }

    /**
     * v32 (user 9 Dec 2026: "budget below 1 lac rupees should use the full capital and trade, honoring the stop loss
     * limit, which ever strategy triggers first open that position"). Ravali's size: Rs 35,000 with the file's 22 % day
     * limit (Rs 7,700): ma-cross's signal takes 97 % of the capital in whole lots (5 of 65 at ~100) with its broker stop
     * fitted so a fill at its limit loses at most Rs 7,700, and oi-burst-cross's signal is refused while it is open.
     * myzerodha's size: Rs 54,000 with its own Rs 3,500 limit: even a 10 % stop on 97 % would lose more, so the entry is
     * sized down to what a 10 % stop keeps within Rs 3,500 (3 lots), never refused for want of one lot.
     */
    @Test
    void aV32SmallAccountPutsTheFirstSignalOnItsFullCapitalWithinItsDayLimit() {
        long group = group();
        BrokerAccount ravali = account(group, true, V32, 0, "ma-cross", "oi-burst-cross");
        jdbc.update("update acct.broker_account set allocated_capital = 35000 where id = ?", ravali.id());
        new LiveStrategies(dataSource).choose(ravali.id(), FollowerRisk.load(Path.of(V32)),
                List.of("ma-cross", "oi-burst-cross"));
        ravali = new AccountStore(dataSource).byId(ravali.id()).orElseThrow();
        long session = signalSession(group);
        enterWithBudget(group, session, "ma-cross", 0, 10_000);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, ravali);
            follower.run(ravali, group, DAY);
            Map<String, Object> pos = jdbc.queryForMap("select quantity_open, average_entry, stop_pct from exec.position "
                    + "where broker_account_id = ? and strategy_id = 'ma-cross'", ravali.id());
            long quantity = ((Number) pos.get("quantity_open")).longValue();
            double average = ((Number) pos.get("average_entry")).doubleValue();
            double stop = ((Number) pos.get("stop_pct")).doubleValue();
            assertThat(quantity * average).as("97 % of Rs 35,000, whole lots, not its per-strategy share")
                    .isBetween(35_000 * 0.97 - LOT * average, 35_000 * 0.97);
            assertThat(stop).isLessThan(25).isGreaterThanOrEqualTo(10);
            assertThat(quantity * average * FollowerSimulator.lossShare(stop, 5)).as("within the 22 % day limit")
                    .isLessThanOrEqualTo(7_700);

            enterWithBudget(group, session, "oi-burst-cross", 1, 10_000);
            follower.run(ravali, group, DAY);
            assertThat(intentState(ravali)).as("the first signal holds the pool").isEqualTo("REJECTED_POOL_MAX_OPEN");
        }

        long group2 = group();
        BrokerAccount myzerodha = account(group2, true, V32, 0, "ma-cross");
        jdbc.update("update acct.broker_account set allocated_capital = 54000, daily_loss_limit = 3500 where id = ?",
                myzerodha.id());
        new LiveStrategies(dataSource).choose(myzerodha.id(), FollowerRisk.load(Path.of(V32)), List.of("ma-cross"));
        myzerodha = new AccountStore(dataSource).byId(myzerodha.id()).orElseThrow();
        enterWithBudget(group2, signalSession(group2), "ma-cross", 0, 10_000);
        try (BrokerConnections registry = registry()) {
            follower(registry, myzerodha).run(myzerodha, group2, DAY);
        }
        Map<String, Object> pos = jdbc.queryForMap("select quantity_open, average_entry, stop_pct from exec.position "
                + "where broker_account_id = ? and strategy_id = 'ma-cross'", myzerodha.id());
        long quantity = ((Number) pos.get("quantity_open")).longValue();
        double average = ((Number) pos.get("average_entry")).doubleValue();
        double stop = ((Number) pos.get("stop_pct")).doubleValue();
        assertThat(quantity).as("sized down to the Rs 3,500 limit, at least one lot").isGreaterThanOrEqualTo(LOT);
        assertThat(stop).as("the pool's 10 % floor").isEqualTo(10);
        assertThat(quantity * average * FollowerSimulator.lossShare(stop, 5)).isLessThanOrEqualTo(3_500);
        assertThat((quantity + LOT) * average * FollowerSimulator.lossShare(stop, 5)).as("no smaller than it needs")
                .isGreaterThan(3_500);
    }

    /**
     * v28 review (6 Dec 2026): a LIVE entry fills at the broker's ask (here 103), not the signal's 100 the stop was first
     * fitted on. The resting stop is fitted again on the fill: the broker's own stop order, filled at its limit, plus the
     * round trip's charges, loses at most the day's Rs 22,000.
     */
    @Test
    void aV28StopIsFittedAgainOnAFillAboveTheSignal() {
        kite.depth(KEYS[0], List.of(new Quote.Level(102.5, 65_000)), List.of(new Quote.Level(103.0, 65_000)), 102.8);
        long group = group();
        BrokerAccount a = account(group, true, V28, 0, "ma-cross");
        jdbc.update("update acct.broker_account set allocated_capital = 100000, daily_loss_limit = 22000 where id = ?",
                a.id());
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(V28)), List.of("ma-cross"));
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        enterWithBudget(group, signalSession(group), "ma-cross", 0, 50_000);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        Map<String, Object> pos = jdbc.queryForMap("select quantity_open, average_entry, stop_pct, charges from "
                + "exec.position where broker_account_id = ? and strategy_id = 'ma-cross'", a.id());
        long quantity = ((Number) pos.get("quantity_open")).longValue();
        double average = ((Number) pos.get("average_entry")).doubleValue();
        double stop = ((Number) pos.get("stop_pct")).doubleValue();
        double buyCharges = ((Number) pos.get("charges")).doubleValue();
        assertThat(average).as("filled at the broker's ask").isEqualTo(103.0);
        double trigger = Math.round(average * (1 - stop / 100) / 0.05) * 0.05;
        double limit = Math.round(trigger * 0.95 / 0.05) * 0.05;
        assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ? and "
                + "role = 'STOP' and abs(trigger_price - ?) < 0.001", Integer.class, a.id(), trigger))
                .as("the stop resting at the broker is at that trigger").isPositive();
        assertThat(quantity * (average - limit) + buyCharges).as("a stop-out, before its own sale charges")
                .isLessThan(22_000);
        assertThat(quantity * (average - limit) + buyCharges + 0.005 * quantity * average)
                .as("not tighter than it needs (0.5 % steps)").isGreaterThan(22_000);
    }

    /** V65 (user 1 Dec 2026): an account that trades SENSEX only refuses a NIFTY entry (INDEX_OFF); with NIFTY it buys. */
    @Test
    void anAccountTradesOnlyTheIndicesItChose() {
        long group = group();
        BrokerAccount a = account(group, true, V24, 0, "ma-cross");
        jdbc.update("update acct.broker_account set underlyings = array['SENSEX'], daily_loss_limit = 100000 where id = ?",
                a.id());
        new LiveStrategies(dataSource).choose(a.id(), FollowerRisk.load(Path.of(V24)), List.of("ma-cross"));
        a = new AccountStore(dataSource).byId(a.id()).orElseThrow();
        long session = signalSession(group);
        enterWithBudget(group, session, "ma-cross", 0, 250_000);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("REJECTED_INDEX_OFF");
            jdbc.update("update acct.broker_account set underlyings = array['NIFTY', 'SENSEX'] where id = ?", a.id());
            enterWithBudget(group, session, "ma-cross", 1, 250_000);
            follower.run(a, group, DAY);
            assertThat(intentState(a)).isEqualTo("EXECUTED");
        }
    }

    /**
     * Review 19 Nov 2026: a member workspace's own loss limit counts open LIVE positions and sells at the limit (it used
     * to count closed trades only and refuse entries). The account's own limit is far away (1 crore); the workspace's
     * Rs 10,000 is reached by an 11-a-unit drop on 16 lots (11,440): sold, audited with scope MEMBER.
     */
    @Test
    void aMemberWorkspaceLimitCountsOpenLiveLossAndSellsEverything() {
        long group = group();
        BrokerAccount a = account(group, true, V11, 100, "ma-cross");
        AccountStore accounts = new AccountStore(dataSource);
        long member = accounts.ensureTenant("member-" + a.id());
        jdbc.update("update acct.tenant set trading_control = 'DAILY_SWITCH', daily_loss_limit = 10000 where id = ?", member);
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(member, owner, "OWNER");
        jdbc.update("update acct.broker_account set tenant_id = ?, daily_loss_limit = 10000000 where id = ?", member, a.id());
        jdbc.update("update acct.broker_credential_profile set tenant_id = ? where id = (select credential_profile_id from "
                + "acct.broker_account where id = ?)", member, a.id());
        accounts.shareCopyGroup(group, member, owner);
        // the switch is LIVE only after today's broker login (acct.entry_target), and before both the signal's own time
        // (the fan-out's target as of the decision, 10:00 on the test clock) and the wall clock: the fan-out drops an
        // entry whose batch (stamped by the database) predates the switch, and the follower's last check reads the
        // database's clock (25 Nov 2026: LIVE pinned at 09:00 today lay ahead of the wall clock before 09:00 IST)
        Instant switched = CLOCK.instant().minusSeconds(3600);
        if (Instant.now().minusSeconds(300).isBefore(switched)) {
            switched = Instant.now().minusSeconds(300);
        }
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", a.id());
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status, created_at) "
                + "values (?, 'file:kite-it.token', ?, ?, 'ACTIVE', ?)", a.id(), java.sql.Timestamp.from(switched
                .minusSeconds(300)), java.sql.Timestamp.from(CLOCK.instant().plusSeconds(21600)),
                java.sql.Timestamp.from(switched.minusSeconds(300)));
        long live = new TradingDay(dataSource).append(member, a.id(), TradingDay.Mode.LIVE, "IT", null);
        jdbc.update("update acct.trading_day_event set changed_at = ? where id = ?", java.sql.Timestamp.from(switched), live);
        a = accounts.byId(a.id()).orElseThrow();
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, a);
            follower.run(a, group, DAY);
            assertThat(jdbc.queryForList("select i.state || coalesce('_' || i.reject_code, '') || coalesce(' ' || i.reject_reason, '') "
                    + "from exec.trade_intent i where i.broker_account_id = ?", String.class, a.id())).containsExactly("EXECUTED");
            assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ?", Long.class,
                    a.id())).isEqualTo(16L * LOT);
            kite.depth(KEYS[0], List.of(new Quote.Level(89.0, 65_000)), List.of(new Quote.Level(89.5, 65_000)), 89.2);
            follower.withClock(Clock.fixed(CLOCK.instant().plusSeconds(6), IST)).run(a, group, DAY);
            assertThat(jdbc.queryForObject("select status || ' ' || quantity_open from exec.position "
                    + "where broker_account_id = ?", String.class, a.id())).isEqualTo("CLOSED 0");
            assertThat(jdbc.queryForObject("select detail->>'scope' from exec.audit_log where broker_account_id = ? "
                    + "and action = 'DAILY_LOSS_STOP'", String.class, a.id())).isEqualTo("MEMBER");
        }
    }

    @Test
    void theGuardRefusesWhatThePilotForbidsAndNothingReachesKite() {
        FollowerRisk.LiveLimits limits = FollowerRisk.load(Path.of(V7)).live();
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        try (BrokerConnections registry = registry()) {
            var c = registry.route(a, FollowerRisk.load(Path.of(V7))).connection();
            assertThat(c).isInstanceOf(LiveGuard.class);
            assertThatThrownBy(() -> c.place(buy("F9E1", 0, 2L * LOT))).isInstanceOf(BrokerException.class)
                    .hasMessageContaining("over 1 lot");
            assertThatThrownBy(() -> c.place(sell("F9X1", 0, LOT))).isInstanceOf(BrokerException.class)
                    .hasMessageContaining("never short");
            assertThat(kite.requests("place")).isZero();
            // 7 Dec 2026: only our OMS's tags (F<intent><role><attempt>) take a contract slot, never a hand trade
            c.place(buy("F1E1", 0, LOT));
            c.place(buy("F2E1", 1, LOT));
            assertThat(limits.maxOpenPositions()).isEqualTo(2);
            assertThatThrownBy(() -> c.place(buy("F3E1", 2, LOT))).isInstanceOf(BrokerException.class)
                    .hasMessageContaining("max 2 contracts");
            c.place(sell("F1X1", 0, LOT));                                // what is held may be sold
            assertThatThrownBy(() -> c.place(sell("F1X2", 0, LOT))).as("held, but already being sold")
                    .isInstanceOf(BrokerException.class).hasMessageContaining("never short");
            assertThat(kite.requests("place")).isEqualTo(3);
        }
    }

    @Test
    void aStrategyOutsideTheLiveListIsRefused() {
        long group = group();
        BrokerAccount a = account(group, true, "opening-drive-momentum");
        enter(group, signalSession(group), "opening-drive-momentum", 0);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        assertThat(intentState(a)).isEqualTo("REJECTED_LIVE_STRATEGY");
        assertThat(kite.requests("place")).isZero();
    }

    /** V32 (user 9 Nov 2026): the owner's choice decides what trades LIVE, within the risk file's list. */
    @Test
    void theOwnersChoiceOfLiveStrategiesRefusesADeselectedOne() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross", "oi-burst-cross");
        FollowerRisk risk = FollowerRisk.load(Path.of(V7));
        LiveStrategies live = new LiveStrategies(dataSource);
        assertThat(live.chosen(a.id())).isNull();
        assertThat(live.effective(a.id(), risk)).containsExactly("early-confirm-runner", "ma-cross", "oi-burst-cross");
        live.choose(a.id(), risk, List.of("oi-burst-cross"));                     // ma-cross deselected
        assertThat(live.effective(a.id(), risk)).containsExactly("oi-burst-cross");
        enter(group, signalSession(group), "ma-cross", 0);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, group, DAY);
        }
        assertThat(intentState(a)).isEqualTo("REJECTED_LIVE_STRATEGY");
        assertThat(kite.requests("place")).isZero();
        // never wider than the file: a strategy it does not list cannot be chosen
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> live.choose(a.id(), risk, List.of("opening-drive")))
                .hasMessageContaining("not allowed LIVE by the risk file: [opening-drive]");
        live.choose(a.id(), risk, null);                                           // back to the defaults
        assertThat(live.chosen(a.id())).isNull();
    }

    /** V33: the owner's global list governs every account without its own list; a strategy left out stays PAPER. */
    @Test
    void theGlobalListRefusesAStrategyLeftOutOnEveryAccountWithoutItsOwnList() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross", "oi-burst-cross");
        BrokerAccount own = account(group, true, "ma-cross");
        FollowerRisk risk = FollowerRisk.load(Path.of(V7));
        LiveStrategies live = new LiveStrategies(dataSource);
        try {
            live.choose(own.id(), risk, List.of("ma-cross"));                       // keeps its own list
            live.chooseGlobal(List.of("oi-burst-cross"), risk.live().strategies(), "it");
            assertThat(live.source(a.id())).isEqualTo(LiveStrategies.Source.GLOBAL);
            assertThat(live.effective(a.id(), risk)).containsExactly("oi-burst-cross");
            assertThat(live.source(own.id())).isEqualTo(LiveStrategies.Source.ACCOUNT);
            // user 11 Nov 2026: the owner's PAPER caps the account's own list (ma-cross is not in the owner's LIVE list)
            assertThat(live.effective(own.id(), risk)).isEmpty();
            enter(group, signalSession(group), "ma-cross", 0);
            try (BrokerConnections registry = registry()) {
                follower(registry, own).run(own, group, DAY);
            }
            assertThat(intentState(own)).isEqualTo("REJECTED_LIVE_STRATEGY");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> live.choose(own.id(), risk, List.of("ma-cross")))
                    .hasMessageContaining("on PAPER only");
            enter(group, signalSession(group), "ma-cross", 0);
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, group, DAY);
            }
            assertThat(intentState(a)).isEqualTo("REJECTED_LIVE_STRATEGY");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> live.chooseGlobal(List.of("opening-drive"),
                    risk.live().strategies(), "it")).hasMessageContaining("not a LIVE strategy of any account's risk file");
            live.chooseGlobal(null, risk.live().strategies(), "it");
            assertThat(live.global()).isNull();
            assertThat(live.source(a.id())).isEqualTo(LiveStrategies.Source.DEFAULT);
        } finally {
            jdbc.update("delete from acct.live_strategy_policy");                 // other tests run without a global list
        }
    }

    /**
     * V35 (user 11 Nov 2026): a strategy the owner turned OFF opens nothing on a LIVE account, even from a signal that
     * reached the follower, whatever the account's lists say; it cannot be chosen LIVE while OFF.
     */
    @Test
    void aStrategyTurnedOffIsRefusedOnALiveAccount() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross", "oi-burst-cross");
        FollowerRisk risk = FollowerRisk.load(Path.of(V7));
        LiveStrategies live = new LiveStrategies(dataSource);
        try {
            live.choose(a.id(), risk, List.of("ma-cross", "oi-burst-cross"));
            live.chooseOff(List.of("ma-cross"), java.util.Set.of("ma-cross", "oi-burst-cross"), "it");
            assertThat(live.effective(a.id(), risk)).containsExactly("oi-burst-cross");
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> live.choose(a.id(), risk, List.of("ma-cross")))
                    .hasMessageContaining("turned OFF for every account: [ma-cross]");
            enter(group, signalSession(group), "ma-cross", 0);
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, group, DAY);
            }
            assertThat(intentState(a)).isEqualTo("REJECTED_STRATEGY_OFF");
            assertThat(kite.requests("place")).isZero();
        } finally {
            jdbc.update("delete from acct.strategy_off");                         // other tests run with every strategy on
        }
    }

    /** follower-risk v9: every live-set strategy may be chosen; v7's three trade until the owner chooses. */
    @Test
    void riskV9OffersTheLiveSetAndDefaultsToV7sList() {
        FollowerRisk v9 = FollowerRisk.load(Path.of("../config/risk/follower-risk.v9.yaml"));
        FollowerRisk v7 = FollowerRisk.load(Path.of(V7));
        assertThat(v9.live().strategies()).containsExactlyInAnyOrder("early-confirm-runner", "expiry-trend-rider",
                "ma-cross", "oi-burst-cross", "wall-break-rider", "break-retest-runner");
        assertThat(v9.live().defaults()).isEqualTo(v7.live().strategies());
        assertThat(v7.live().defaults()).isEqualTo(v7.live().strategies());   // a file without defaults: all of its list
        assertThat(v9.live().maxLotsPerOrder()).isEqualTo(v7.live().maxLotsPerOrder());
        assertThat(v9.live().maxOpenPositions()).isEqualTo(v7.live().maxOpenPositions());
        assertThat(v9.maxOpenPositions()).isEqualTo(v7.maxOpenPositions());
        assertThat(v9.maxLotsPerUnderlying()).isEqualTo(v7.maxLotsPerUnderlying());
    }

    @Test
    void anEngagedGlobalLiveSwitchRefusesEntries() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        long kill = new KillSwitches(dataSource).engage(null, "GLOBAL_LIVE", null, null, null, "test", "it");
        try {
            enter(group, signalSession(group), "ma-cross", 0);
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, group, DAY);
            }
            assertThat(intentState(a)).isEqualTo("REJECTED_KILL_SWITCH");
            assertThat(kite.requests("place")).isZero();
        } finally {
            new KillSwitches(dataSource).release(kill, null, "it");
        }
    }

    @Test
    void withoutItsLiveSwitchALiveAccountHasNoRoute() {
        long group = group();
        BrokerAccount a = account(group, false, "ma-cross");
        try (BrokerConnections registry = registry()) {
            BrokerConnections.Route route = registry.route(a, FollowerRisk.load(Path.of(V7)));
            assertThat(route.venue()).isNull();
            assertThat(route.description()).contains("LIVE switch is off");
        }
        FollowerRisk v6 = FollowerRisk.load(Path.of("../config/risk/follower-risk.v6.yaml"));
        BrokerAccount on = account(group, true, "ma-cross");
        try (BrokerConnections registry = registry()) {
            assertThat(registry.route(on, v6).description()).contains("no live limits");
        }
        assertThat(kite.requests()).isZero();
    }

    @Test
    void aDrillOnAnotherDayNeverSendsALiveOrder() {
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "owner", "LIVEPILOT-" + (seq - 1), "drill-l", costs, none,
                1e9, x -> session.get(), kite.baseUri())) {
            loop.tick(DAY.minusDays(7), 5_000);
            assertThat(loop.status()).filteredOn(s -> s.accountId() == a.id()).singleElement()
                    .satisfies(s -> assertThat(s.lastResult()).contains("only today's session"));
        }
        assertThat(kite.requests("place")).isZero();
    }

    @Test
    void aStopMissingFromOneLiveBookReadIsNotTakenAsCancelledAndNothingIsSoldBesideIt() throws Exception {
        // review 8 Nov 2026: a stop absent from one order-book read was marked CANCELLED, so the exit went out beside
        // it (refused by the guard), the stop was "re-armed" (refused) and the account was emergency-killed
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        long session = signalSession(group);
        enter(group, session, "ma-cross", 0);
        HidingStops book = new HidingStops(rawKite());
        FollowerSimulator f = liveFollower(new LiveGuard(book, FollowerRisk.load(Path.of(V7)).live(), k -> LOT));
        f.run(a, group, DAY);
        assertThat(kite.requests("place")).as("the entry and its stop").isEqualTo(2);
        exit(group, session, 0);
        book.hideOnRead = 3;            // the stop-fill and broker-holding reads see it, the exit's release does not
        f.run(a, group, DAY);
        assertThat(intentState(a)).as("left for the next turn").isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("select status from exec.order_execution where broker_account_id = ? and role = "
                + "'STOP'", String.class, a.id())).isEqualTo("OPEN");
        assertThat(kite.requests("place")).as("no exit beside the stop").isEqualTo(2);
        assertThat(new KillSwitches(dataSource).engaged(a, "ma-cross", KEYS[0])).isNull();
        f.run(a, group, DAY);
        assertThat(intentState(a)).isEqualTo("EXECUTED");
        assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ?", String.class,
                a.id())).isEqualTo("CLOSED");
        assertThat(kite.netQuantities()).containsEntry(KITE_SYMBOLS[0], 0L);
    }

    @Test
    void aHandSaleThenTheStrategysExitSendNoRefusedOrderAndKillNothingAndTheSaleIsBooked() throws Exception {
        // review 8 Nov 2026 (second review): after a hand sale in Kite the stop is cut; a strategy exit or a stop check
        // before the next reconciliation then wrote an order our guard refused (a REJECTED row, a Telegram alert) every
        // turn, and STOP_NOT_ARMED killed the account after 5 turns
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        long session = signalSession(group);
        enter(group, session, "ma-cross", 0);
        com.autotrade.zerodha.KiteGateway raw = rawKite();
        LiveGuard guard = new LiveGuard(raw, FollowerRisk.load(Path.of(V7)).live(), k -> LOT);
        FollowerSimulator f = liveFollower(guard);
        f.run(a, group, DAY);
        raw.place(new OrderRequest("HAND1", 3_000_000_000L + 47168, KEYS[0], SYMBOLS[0], "NFO", OrderSide.SELL,
                OrderType.LIMIT, LOT, 99.0, 0, "HAND1"));                 // sold by hand in Kite (no tag of ours)
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(a, guard).matched()).isFalse();       // our stop is cut
        exit(group, session, 0);                                            // the strategy's exit, before the next check
        for (int i = 0; i < 6; i++) {
            f.run(a, group, DAY);
        }
        FollowerSimulator restarted = liveFollower(guard);                 // a redeploy: its stops are checked again
        for (int i = 0; i < 6; i++) {
            restarted.run(a, group, DAY);
        }
        assertThat(kite.requests("place")).as("the entry, its stop, the hand sale: nothing refused").isEqualTo(3);
        assertThat(jdbc.queryForList("select role || ':' || status from exec.order_execution where broker_account_id = ? "
                + "order by id", String.class, a.id())).containsExactly("ENTRY:FILLED", "STOP:CANCELLED");
        assertThat(new KillSwitches(dataSource).engaged(a, "ma-cross", KEYS[0])).isNull();
        assertThat(reconciler.check(a, guard).matched()).isTrue();         // the next check books the hand sale
        assertThat(jdbc.queryForObject("select status || ':' || exit_reason from exec.position where broker_account_id = ?",
                String.class, a.id())).isEqualTo("CLOSED:MANUAL");
        f.run(a, group, DAY);
        assertThat(intentState(a)).isEqualTo("SKIPPED_NOT_HELD");
        assertThat(new KillSwitches(dataSource).engaged(a, "ma-cross", KEYS[0])).isNull();
        assertThat(kite.netQuantities()).containsEntry(KITE_SYMBOLS[0], 0L);
    }

    @Test
    void aHandBuyIsAdoptedOnlyWithTheSwitchOnThenGetsTheBrokerStopAndIsSoldByAFlatten() throws Exception {
        // fix 2 (V85, user 10 Dec 2026): a hand buy in Kite had no stop and no platform exit; with the account's switch on
        // it is adopted as a 'hand' position (the kill switch still stops entries), stopped and flattened like ours
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        com.autotrade.zerodha.KiteGateway raw = rawKite();
        LiveGuard guard = new LiveGuard(raw, FollowerRisk.load(Path.of(V7)).live(), k -> LOT);
        raw.place(new OrderRequest("HAND2", 3_000_000_000L + 47169, KEYS[1], SYMBOLS[1], "NFO", OrderSide.BUY,
                OrderType.LIMIT, LOT, 100.5, 0, "HAND2"));                  // bought by hand in Kite (no tag of ours)
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        String hand = "select count(*) from exec.position where broker_account_id = ? and strategy_id = 'hand'";

        // the switch off (the default): as before, a difference, the kill switch at the second check, nothing adopted
        assertThat(reconciler.check(a, guard).matched()).isFalse();
        assertThat(reconciler.check(a, guard).adopted()).isZero();
        assertThat(new KillSwitches(dataSource).engaged(a, "ma-cross", KEYS[0])).contains("RECONCILIATION");
        assertThat(jdbc.queryForObject(hand, Integer.class, a.id())).isZero();

        // the switch on: the next check adopts it, and the books match from then on
        jdbc.update("update acct.broker_account set manage_hand_positions = true where id = ?", a.id());
        BrokerReconciler.Check adopted = reconciler.check(a, guard);
        assertThat(adopted.adopted()).isEqualTo(1);
        assertThat(adopted.matched()).isTrue();
        Map<String, Object> pos = jdbc.queryForMap("select instrument_key, option_side, quantity_open, average_entry, "
                + "stop_pct, status from exec.position where broker_account_id = ? and strategy_id = 'hand'", a.id());
        assertThat(pos).containsEntry("instrument_key", KEYS[1]).containsEntry("option_side", "PE")
                .containsEntry("quantity_open", (long) LOT).containsEntry("status", "OPEN");
        assertThat(pos.get("stop_pct")).as("the account's default stop").isNull();
        assertThat(((Number) pos.get("average_entry")).doubleValue()).isBetween(99.0, 101.0);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'HAND_POSITION_ADOPTED'", Integer.class, a.id())).isEqualTo(1);
        assertThat(new FanOut(dataSource).fanOut(group, DAY)).as("an adopted hand trade is never copied").isZero();
        assertThat(reconciler.check(a, guard).matched()).isTrue();

        // the next turn places its broker stop; a flatten sells it at the broker
        FollowerSimulator f = liveFollower(guard);
        f.run(a, group, DAY);
        assertThat(jdbc.queryForList("select e.role || ':' || e.order_side from exec.order_execution e join exec.position p "
                + "on p.entry_trade_intent_id = e.trade_intent_id where p.broker_account_id = ? and p.strategy_id = 'hand'",
                String.class, a.id())).containsExactly("STOP:SELL");
        f.flatten(a, DAY, position -> 99.5, "FLATTEN");
        assertThat(kite.netQuantities()).containsEntry(KITE_SYMBOLS[1], 0L);
        assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ? and strategy_id = "
                + "'hand'", String.class, a.id())).isEqualTo("CLOSED");
        assertThat(reconciler.check(a, guard).matched()).isTrue();
    }

    @Test
    void aBuyWithOurTagIsNeverAdoptedAsAHandTrade() throws Exception {
        // fix 2 (V85): the switch on, but the extra holding came from an order tagged ours (a fill of ours not booked yet):
        // never taken for a hand trade; the difference stands and engages the kill switch as before
        long group = group();
        BrokerAccount a = account(group, true, "ma-cross");
        jdbc.update("update acct.broker_account set manage_hand_positions = true where id = ?", a.id());
        com.autotrade.zerodha.KiteGateway raw = rawKite();
        LiveGuard guard = new LiveGuard(raw, FollowerRisk.load(Path.of(V7)).live(), k -> LOT);
        raw.place(new OrderRequest("F99999E1", 3_000_000_000L + 47170, KEYS[2], SYMBOLS[2], "NFO", OrderSide.BUY,
                OrderType.LIMIT, LOT, 100.5, 0, "F99999E1"));
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        reconciler.check(a, guard);
        assertThat(reconciler.check(a, guard).adopted()).isZero();
        assertThat(jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? and strategy_id = "
                + "'hand'", Integer.class, a.id())).isZero();
        assertThat(jdbc.queryForObject("select detail->>'why' from exec.audit_log where broker_account_id = ? and action = "
                + "'HAND_POSITION_NOT_ADOPTED'", String.class, a.id())).startsWith("today's fills that are not ours net 0");
        assertThat(new KillSwitches(dataSource).engaged(a, "ma-cross", KEYS[0])).contains("RECONCILIATION");
    }

    /** A Kite gateway of its own to the simulator standing for Kite (below any guard). */
    private com.autotrade.zerodha.KiteGateway rawKite() throws java.io.IOException {
        com.autotrade.zerodha.KiteConfig config = new com.autotrade.zerodha.KiteConfig("real-key", kite.baseUri(),
                kite.baseUri(), "MIS", java.time.Duration.ofSeconds(2), 8, java.time.Duration.ofMillis(50));
        com.autotrade.zerodha.KiteHttp http = new com.autotrade.zerodha.KiteHttp(config);
        http.accessToken("day-token");
        return new com.autotrade.zerodha.KiteGateway(config, http, com.autotrade.zerodha.KiteInstruments.load(http));
    }

    /** A LIVE follower on v7 over {@code guard}, with the waits shortened. */
    private FollowerSimulator liveFollower(LiveGuard guard) {
        FollowerRisk risk = FollowerRisk.load(Path.of(V7));
        return new FollowerSimulator(dataSource, costs, risk, new BrokerVenue(dataSource, guard, risk.orders().fast(),
                (k, u) -> 1755L, o -> { }), null).withBrokerRules(RULES).withClock(CLOCK);
    }

    /** The strategy's EXIT of contract {@code i}, decided now, fanned out. */
    /**
     * An exit's decision time: now, but never before {@link #CLOCK}'s entries (a run before 10:00 IST would otherwise
     * decide the exit before the entry it closes; merge of the test-clock branch, 9 Nov 2026).
     */
    private static Instant exitAt() {
        Instant now = Instant.now();
        return now.isAfter(CLOCK.instant()) ? now : CLOCK.instant().plusSeconds(1);
    }

    private void exit(long group, long session, int i) {
        long token = 3_000_000_000L + Long.parseLong(KEYS[i].substring(7));
        int n = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                group) + 1;
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, session, DAY, exitAt(), "ma-cross", 2,
                "NIFTY", SignalDecision.Action.EXIT, "PE", null, "EXIT", "IT", token, KEYS[i], SYMBOLS[i], LOT, 100,
                Double.NaN, 500_000, 0, group + ":" + session + ":" + n, Map.of()));
        new FanOut(dataSource).fanOut(group, DAY);
    }

    /** Kite, except that one order-book read ({@code hideOnRead}: the n-th from now) leaves out the stop orders. */
    private static final class HidingStops implements com.autotrade.broker.BrokerConnection {
        private final com.autotrade.broker.BrokerConnection kite;
        int hideOnRead;

        HidingStops(com.autotrade.broker.BrokerConnection kite) {
            this.kite = kite;
        }

        @Override
        public String product() {
            return kite.product();
        }

        @Override
        public java.util.List<com.autotrade.broker.BrokerOrder> orders() {
            java.util.List<com.autotrade.broker.BrokerOrder> book = kite.orders();
            if (hideOnRead > 0 && --hideOnRead == 0) {
                return book.stream().filter(o -> o.type() != OrderType.STOP_LIMIT).toList();
            }
            return book;
        }

        @Override
        public void place(OrderRequest r) {
            kite.place(r);
        }

        @Override
        public void modify(String tag, long quantity, double limit, double trigger) {
            kite.modify(tag, quantity, limit, trigger);
        }

        @Override
        public void cancel(String tag) {
            kite.cancel(tag);
        }

        @Override
        public String name() {
            return kite.name();
        }

        @Override
        public com.autotrade.broker.BrokerCapabilities capabilities() {
            return kite.capabilities();
        }

        @Override
        public void onUpdate(java.util.function.Consumer<com.autotrade.broker.OrderUpdate> listener) {
            kite.onUpdate(listener);
        }

        @Override
        public java.util.List<com.autotrade.broker.BrokerPosition> positions() {
            return kite.positions();
        }

        @Override
        public double availableFunds() {
            return kite.availableFunds();
        }

        @Override
        public Quote quote(String instrumentKey) {
            return kite.quote(instrumentKey);
        }

        @Override
        public java.util.List<com.autotrade.broker.BrokerTrade> trades() {
            return kite.trades();
        }

        @Override
        public int poll() {
            return kite.poll();
        }
    }

    private static OrderRequest buy(String tag, int i, long quantity) {
        return new OrderRequest(tag, 3_000_000_000L + Long.parseLong(KEYS[i].substring(7)), KEYS[i], SYMBOLS[i], "NFO",
                OrderSide.BUY, OrderType.LIMIT, quantity, 100.2, 0, tag);
    }

    private static OrderRequest sell(String tag, int i, long quantity) {
        return new OrderRequest(tag, 3_000_000_000L + Long.parseLong(KEYS[i].substring(7)), KEYS[i], SYMBOLS[i], "NFO",
                OrderSide.SELL, OrderType.LIMIT, quantity, 99.0, 0, tag);
    }
}
