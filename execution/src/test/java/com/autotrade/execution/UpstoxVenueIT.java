package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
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
import com.autotrade.broker.BrokerCapabilities;
import com.autotrade.broker.BrokerConnection;
import com.autotrade.broker.BrokerOrder;
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.BrokerTrade;
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderType;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.broker.PartlyFilledModifyRefused;
import com.autotrade.broker.Quote;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.autotrade.upstox.orders.UpstoxConfig;
import com.autotrade.upstox.orders.UpstoxGateway;
import com.autotrade.upstox.orders.UpstoxHttp;
import com.autotrade.upstox.orders.UpstoxInstruments;
import com.autotrade.upstox.orders.UpstoxSimulator;
import com.autotrade.upstox.orders.UpstoxSimulator.Fault;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Step B2's gate: an UPSTOX DRY_RUN follower through the whole broker path (FollowerSimulator, BrokerVenue,
 * UpstoxGateway, HTTP, the local Upstox simulator), against a PAPER follower on the same day, and the essential cases of
 * {@link BrokerVenueIT}'s failure matrix (as {@link KotakVenueIT}): an unknown place outcome adopted not duplicated, an
 * order not yet acknowledged, a partial entry and its stop, a stop that sells as its cancel arrives, an expired token
 * (and Upstox's static-IP refusal, UDAPI1154), an exit retried, a restart resumed by tag, a restart with an empty broker
 * book, a stop cancel that shows late, a refused stop, a hand sale booked as MANUAL, a partly filled exit re-priced
 * without a resize, a stop modify the adapter refuses (replaced by cancel and place); and the adapter's own STORED route.
 */
@Testcontainers(disabledWithoutDocker = true)
class UpstoxVenueIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final LocalDate DAY = LocalDate.of(2026, 10, 19);
    private static final String KEY = "NSE_FO|47168";
    private static final String SYMBOL = "NIFTY 23100 PE 20 OCT 26";
    private static final int LOT = 65;
    private static final long FREEZE = 1755;                  // 27 lots
    private static final String V3 = "../config/risk/follower-risk.v3.yaml";

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static CostModel costs;
    private static int seq;

    private UpstoxSimulator sim;
    private UpstoxGateway gateway;
    private UpstoxHttp http;
    private BrokerAdapter.DryRun dryRun;
    private final AtomicReference<double[]> bookOverride = new AtomicReference<>();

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
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    @AfterEach
    void closeSim() throws Exception {
        if (sim != null) {
            sim.close();
        }
        if (dryRun != null) {
            dryRun.closeAll();
        }
    }

    private static Instant ist(String time) {
        return LocalDateTime.parse(DAY + "T" + time).atZone(ZoneId.of("Asia/Kolkata")).toInstant();
    }

    private record Setup(long group, long session, BrokerAccount broker, BrokerAccount paper) {
    }

    private Setup setup(boolean paperTwin) {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("uc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIG-U" + n, 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "UPSTOX-" + n, signal);
        FanOut fanOut = new FanOut(dataSource);
        long broker = accounts.ensureFollowerAccount(tenant, owner, "UPSTOX-" + n, BrokerType.UPSTOX, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, V3, 100);
        fanOut.subscribe(group, broker, List.of("opening-drive"), 1.0);
        Long paper = null;
        if (paperTwin) {
            paper = accounts.ensureFollowerAccount(tenant, owner, "UPAPERTWIN-" + n, BrokerType.PAPER, TradeMode.PAPER,
                    500_000, EquityMode.FIXED, DAY, V3, 100);
            fanOut.subscribe(group, paper, List.of("opening-drive"), 1.0);
        }
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values (?, 'PAPER_REPLAY', ?, 'it', 'live-set', 'sha256:it', "
                + "'{}'::jsonb, 'it', 'DONE') returning id", Long.class, "SIG-U" + n, DAY);
        Long paperId = paper;
        return new Setup(group, session, account(broker), paperId == null ? null : account(paperId));
    }

    private static BrokerAccount account(long id) {
        return new AccountStore(dataSource).byId(id).orElseThrow();
    }

    private void decide(Setup s, String time, SignalDecision.Action action, double price) {
        int i = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                s.group()) + 1;
        Map<String, Double> context = action == SignalDecision.Action.EXIT ? Map.of()
                : Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "liquidity_lots", 1000.0, "stop_pct", 25.0);
        new SignalDecisionStore(dataSource).insert(new SignalDecision(s.group(), s.session(), DAY, ist(time), "opening-drive",
                2, "NIFTY", action, "PE", null, "CONFIRMED", action == SignalDecision.Action.EXIT ? "TARGET" : "IT",
                3000047168L, KEY, SYMBOL, LOT, price, action == SignalDecision.Action.ENTER ? 260_000 : Double.NaN, 500_000,
                0, s.group() + ":" + s.session() + ":" + i, context));
        new FanOut(dataSource).fanOut(s.group(), DAY);
    }

    /** A follower for the broker account through a fresh Upstox simulator (fast order rules). */
    private FollowerSimulator brokerFollower() throws Exception {
        return brokerFollower(c -> c);
    }

    /** As {@link #brokerFollower()}, the venue trading through {@code wrap} of the gateway. */
    private FollowerSimulator brokerFollower(java.util.function.UnaryOperator<BrokerConnection> wrap) throws Exception {
        sim = new UpstoxSimulator(0, 1_500);
        sim.list(new UpstoxSimulator.Listing(KEY, "NIFTY 23100 PE 20 OCT 26", "NIFTY", LocalDate.of(2026, 10, 20), 23100,
                "PE", LOT, 0.05));
        UpstoxConfig config = UpstoxConfig.simulator(sim.baseUri());
        http = new UpstoxHttp(config);
        UpstoxInstruments instruments = UpstoxInstruments.load(http, DAY);
        http.session("dry-run");
        gateway = new UpstoxGateway(config, http, instruments, sim::book);
        FollowerRisk risk = FollowerRisk.load(Path.of(V3));
        BrokerVenue venue = new BrokerVenue(dataSource, wrap.apply(gateway), risk.orders().fast(), (k, u) -> FREEZE, o -> {
            sim.clock(o::at);
            double[] book = bookOverride.getAndSet(null);
            if (book != null) {
                sim.quote(KEY, book[0], (long) book[1], book[2], (long) book[3], book[4]);
            } else if (o.price() > 0) {
                sim.quote(KEY, o.price(), 1_000_000, o.price(), 1_000_000, o.price());
            }
        });
        return new FollowerSimulator(dataSource, costs, risk, venue, null);
    }

    private static FollowerSimulator paperFollower() {
        return new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(V3)), 1e9);
    }

    private static Map<String, Object> position(BrokerAccount a) {
        return jdbc.queryForMap("select quantity_open, average_entry, realised_gross, charges, status, exit_reason "
                + "from exec.position where broker_account_id = ? order by id desc limit 1", a.id());
    }

    private static List<Map<String, Object>> orders(BrokerAccount a) {
        return jdbc.queryForList("select role, client_tag, quantity_requested, quantity_filled, status, trigger_price "
                + "from exec.order_execution where broker_account_id = ? order by id", a.id());
    }

    private static String intentState(BrokerAccount a, String action) {
        return jdbc.queryForObject("select i.state || coalesce('_' || i.reject_code, '') from exec.trade_intent i "
                + "where i.broker_account_id = ? and i.action = ? order by i.id desc limit 1", String.class, a.id(), action);
    }

    @Test
    void aDryRunDayThroughTheUpstoxSimulatorEqualsThePaperFollowersDay() throws Exception {
        Setup s = setup(true);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        List<Map<String, Object>> rows = orders(s.broker());
        assertThat(rows).filteredOn(r -> r.get("role").equals("ENTRY")).extracting(r -> r.get("quantity_filled"))
                .containsExactly(1755L, 845L);
        assertThat(rows).filteredOn(r -> r.get("role").equals("STOP")).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("status")).isEqualTo("OPEN");
            assertThat((Double) r.get("trigger_price")).isEqualTo(75.0);
        });
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        upstox.run(s.broker(), s.group(), DAY);
        paperFollower().run(s.paper(), s.group(), DAY);

        Map<String, Object> viaUpstox = position(s.broker()), viaPaper = position(s.paper());
        assertThat(viaUpstox.get("status")).isEqualTo("CLOSED");
        assertThat(viaUpstox.get("exit_reason")).isEqualTo("TARGET");
        assertThat((Double) viaUpstox.get("realised_gross")).isEqualTo(20.0 * 2600).isEqualTo(viaPaper.get("realised_gross"));
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        assertThat(sim.netQuantities()).as("flat at the broker: no short from a stop and an exit")
                .containsEntry(KEY, 0L);

        // the end-of-day ledger from Upstox's books (trades and positions by instrument key) matches ours
        BrokerReconciler.EndOfDay eod = new BrokerReconciler(dataSource, costs).endOfDay(s.broker(), gateway, DAY);
        assertThat(eod.differences()).isEmpty();
        assertThat(eod.ledger().difference()).isZero();
        assertThat(eod.ledger().trades()).isEqualTo(1);
        assertThat(sim.requests("place")).as("two entries, two stops, two exits").isEqualTo(6);
    }

    @Test
    void aPlaceWithAnUnknownOutcomeIsAdoptedNotDuplicated() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        sim.failNext("place", Fault.TIMEOUT_PROCESSED);
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        assertThat(orders(s.broker()).stream().filter(r -> r.get("role").equals("ENTRY")).count()).isEqualTo(2);
        assertThat(sim.netQuantities()).containsEntry(KEY, 2600L);
    }

    @Test
    void anOrderUpstoxHasNotAcknowledgedYetIsWaitedForNotDuplicated() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        sim.ackLag(2);                                                  // "put order req received" for two book reads
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        assertThat(orders(s.broker()).stream().filter(r -> r.get("role").equals("ENTRY")).count()).isEqualTo(2);
        assertThat(sim.netQuantities()).containsEntry(KEY, 2600L);
    }

    @Test
    void anInvalidTokenOnThePlaceSendsNothingAndKeepsTheAccountOutUntilTheLogin() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        sim.failNext("place", Fault.TOKEN_INVALID);                    // UDAPI100050 (HTTP 401)
        FollowerSimulator.DayResult r = upstox.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(sim.orderCount()).isZero();
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).isEqualTo("TOKEN_EXPIRED");
    }

    @Test
    void aPartialEntryFillIsThePositionAndItsStopCoversIt() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        sim.partialFills(0.5);
        upstox.run(s.broker(), s.group(), DAY);
        long open = (Long) position(s.broker()).get("quantity_open");
        assertThat(open).isLessThan(2600L).isPositive();
        assertThat(open % LOT).isZero();
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("ENTRY"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        long stopped = orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP"))
                .mapToLong(r -> (Long) r.get("quantity_requested")).sum();
        assertThat(stopped).isEqualTo(open);
        assertThat(sim.netQuantities()).containsEntry(KEY, open);
    }

    @Test
    void aStopThatSellsAsItsCancelArrivesMeansNoExitIsSent() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 76.0);         // above the trigger: still resting
        sim.fillStopOnCancel(true);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 74);
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("SKIPPED_STOPPED_AT_BROKER");
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("BROKER_STOP");
        });
        assertThat(orders(s.broker())).noneMatch(r -> r.get("role").equals("EXIT"));
        assertThat(sim.netQuantities()).as("never short").containsEntry(KEY, 0L);
    }

    @Test
    void anExpiredSessionRefusesEntriesAndKeepsTheExitForTheNextLogin() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        sim.expireSession();
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        FollowerSimulator.DayResult r = upstox.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).isEqualTo("TOKEN_EXPIRED");
        // the next login (Upstox's OAuth): a new token, the account ACTIVE again; the exit goes out
        UpstoxSimulator.Session login = sim.login();
        http.session(login.accessToken());
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
    }

    @Test
    void anUnregisteredIpWhileAnEntryWorksKeepsTheIntentAndResumesItByTagAfterTheLogin() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator upstox = brokerFollower();
        sim.failNext("orders", Fault.STATIC_IP);                       // placed, then Upstox's UDAPI1154 on the book read
        FollowerSimulator.DayResult r = upstox.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).isEqualTo("TOKEN_EXPIRED");
        assertThat(sim.netQuantities()).containsEntry(KEY, 1300L);
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        int before = sim.orderCount();
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(sim.orderCount() - before).as("no second entry: only the stop is new").isEqualTo(1);
    }

    @Test
    void anUnregisteredIpOnThePlaceSendsNothingAndNeverPlacesTwice() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator upstox = brokerFollower();
        sim.failNext("place", Fault.STATIC_IP);                        // UDAPI1154 (HTTP 403) on the place itself
        FollowerSimulator.DayResult r = upstox.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(sim.orderCount()).isZero();
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        upstox.run(s.broker(), s.group(), DAY);
        // the venue's rule (as for Kite and Kotak): a child refused for its session is ended, never sent again under
        // its tag
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("REJECTED_NOT_FILLED");
        assertThat(sim.orderCount()).isZero();
    }

    @Test
    void anExitThatFailsOnceIsSentAgainAndCloses() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        bookOverride.set(new double[] {0, 0, 121, 650, 120});          // no bid for a moment
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("status")).isEqualTo("OPEN");
        bookOverride.set(null);
        jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                + "and action = 'EXIT'", s.broker().id());
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
    }

    @Test
    void aRestartMidOrderResumesByTagAndAManualTradeIsAReconciliationDifference() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ?", Long.class,
                s.broker().id());
        // a worker died after placing the first child: its row says SUBMITTED, and Upstox has the order (our tag)
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("F" + intent + "E1N1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY,
                OrderType.LIMIT, 1755, 100.2, 0, "F" + intent + "E1N1"));
        jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                + "client_tag, attempt_no, order_side, order_type, quantity_requested, status) values (?, ?, ?, 'UPSTOX', "
                + "'ENTRY', ?, 1, 'BUY', 'LIMIT', 1755, 'SUBMITTED')", s.broker().tenantId(), intent, s.broker().id(),
                "F" + intent + "E1N1");
        int before = sim.orderCount();
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount() - before).as("only the second child and the stops are new").isEqualTo(1 + 2);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);

        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        gateway.place(new OrderRequest("MANUAL1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUAL1"));
        BrokerReconciler.Check c = reconciler.check(s.broker(), gateway);
        assertThat(c.matched()).isFalse();
        assertThat(c.differences()).singleElement().asString().contains("ours 2600, broker 2665");
    }

    @Test
    void theAdaptersStoredRouteTradesItsOwnSimulatorAndHasNoLiveConnection() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerRisk risk = FollowerRisk.load(Path.of(V3));
        UpstoxDryRunAdapter adapter = new UpstoxDryRunAdapter(dataSource, 1e9);
        assertThat(adapter.broker()).isEqualTo(BrokerType.UPSTOX);
        dryRun = adapter.dryRun(s.broker(), risk.orders());
        assertThat(dryRun.description()).startsWith("Upstox simulator http://127.0.0.1:");
        BrokerVenue venue = new BrokerVenue(dataSource, dryRun.connection(), risk.orders().fast(), (k, u) -> FREEZE,
                dryRun.beforeOrder());
        FollowerSimulator follower = new FollowerSimulator(dataSource, costs, risk, venue, null);
        follower.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        UpstoxSimulator own = (UpstoxSimulator) dryRun.resource();
        assertThat(own.netQuantities()).containsValue(2600L);

        // a restart: a new simulator is given the open position, so the exit sells what the account holds
        dryRun.closeAll();
        dryRun = adapter.dryRun(s.broker(), risk.orders());
        assertThat(((UpstoxSimulator) dryRun.resource()).netQuantities()).containsValue(2600L);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        new FollowerSimulator(dataSource, costs, risk, new BrokerVenue(dataSource, dryRun.connection(),
                risk.orders().fast(), (k, u) -> FREEZE, dryRun.beforeOrder()), null).run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(((UpstoxSimulator) dryRun.resource()).netQuantities()).containsValue(0L);
        assertThat(adapter.live(s.broker(), null).description()).as("16 Nov 2026: no LIVE Upstox without the account's static IP")
                .contains("registered static IP");
    }

    // ------------------------------------------------------------------ review 8 Dec 2026 (Upstox LIVE): KotakVenueIT's rest

    @Test
    void aRestartWithAnEmptyBrokerBookReArmsTheStopsAndTheExitStillGoesOut() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): as Kotak's; stale OPEN stop rows a new process's book does not have
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.close();
        // a new process: a fresh simulator that holds the position (as the adapter seeds it), but none of the old stops;
        // the old stop rows still say OPEN
        FollowerSimulator restarted = brokerFollower();
        sim.holding(KEY, 2600, 100);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        restarted.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"))
                .hasSize(4);                                             // two stale, two re-armed then taken off
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
    }

    @Test
    void anExitWaitsInTheSameTurnForItsStopCancelToShow() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): a cancel Upstox's book shows late must not let the exit oversell
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 76.0);         // above the trigger: still resting
        sim.cancelLag(3);                                               // Upstox's book shows the cancel three reads late
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 74);
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).as("exited in one turn").isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        assertThat(sim.netQuantities()).as("flat, never short").containsEntry(KEY, 0L);
    }

    @Test
    void aRefusedStopExitsThePositionAtOnce() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): a position Upstox will not protect is sold at once and the account stopped
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        // one entry child (20 lots, under the freeze quantity), then the stop's place is refused (a price-band refusal)
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        sim.failNext("place", Fault.NONE);
        sim.failNext("place", Fault.INPUT_ERROR);
        upstox.run(s.broker(), s.group(), DAY);
        Map<String, Object> p = position(s.broker());
        assertThat(p.get("status")).isEqualTo("CLOSED");
        assertThat(p.get("exit_reason")).isEqualTo("STOP_PLACEMENT_FAILED");
        assertThat(orders(s.broker())).extracting(r -> r.get("role") + ":" + r.get("status"))
                .containsExactly("ENTRY:FILLED", "STOP:REJECTED", "EMERGENCY_EXIT:FILLED");
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY))
                .startsWith("ACCOUNT: STOP_PLACEMENT_FAILED");
    }

    @Test
    void aPositionSoldByHandAfterItsStopsWereCancelledIsBookedAsAManualExitNotAKill() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): a hand sale in the Upstox app is a MANUAL exit, not a reconciliation kill
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        // the user cancels the bot's stops in the Upstox app and sells the position by hand (tags that are not ours)
        orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP"))
                .forEach(r -> gateway.cancel((String) r.get("client_tag")));
        sim.quote(KEY, 90, 1_000_000, 90.05, 1_000_000, 90);
        for (int i = 1; i <= 4; i++) {
            gateway.place(new OrderRequest("HAND" + i, 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.SELL, OrderType.LIMIT,
                    650, 90, 0, "HAND" + i));
        }
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);

        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).differences()).singleElement().asString()
                .contains("ours 2600, broker 0");
        assertThat(position(s.broker()).get("status")).as("one check alone books nothing").isEqualTo("OPEN");
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        Map<String, Object> p = position(s.broker());
        assertThat(p.get("status")).isEqualTo("CLOSED");
        assertThat(p.get("exit_reason")).isEqualTo("MANUAL");
        assertThat((Double) p.get("realised_gross")).isEqualTo(-10.0 * 2600);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'MANUAL_EXIT'", Integer.class, s.broker().id())).isEqualTo(1);
    }

    @Test
    void aPartlyFilledExitIsRePricedWithoutItsQuantityAndTheRestSoldAnew() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): unlike Kotak's, Upstox's modify may leave the quantity out, so the exit chase
        // re-prices a partly filled exit by price alone; the order is never re-sized and the rest is sold by a new exit
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);
        long bought = (Long) position(s.broker()).get("quantity_open");
        long half = bought / 2 / LOT * LOT;
        assertThat(half).isPositive();
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        bookOverride.set(new double[] {120, half, 120.5, 650, 120});    // bids for half only
        int modifies = sim.requests("modify");
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(sim.requests("modify")).as("the partly filled exit is re-priced").isGreaterThan(modifies);
        Map<String, Object> first = orders(s.broker()).stream().filter(r -> r.get("role").equals("EXIT")).findFirst()
                .orElseThrow();
        assertThat(first.get("status")).isEqualTo("CANCELLED");
        assertThat(((Number) first.get("quantity_filled")).longValue()).isEqualTo(half);
        assertThat(gateway.orders()).filteredOn(o -> first.get("client_tag").equals(o.clientTag())).singleElement()
                .satisfies(o -> assertThat(o.quantity()).as("never re-sized")
                        .isEqualTo(((Number) first.get("quantity_requested")).longValue()));
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(bought - half);
        assertThat(sim.netQuantities()).as("never short").containsEntry(KEY, bought - half);
        jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                + "and action = 'EXIT'", s.broker().id());
        upstox.run(s.broker(), s.group(), DAY);                         // the rest, at a full book
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void aPartlyFilledExitWhoseRePriceIsRefusedIsCancelledAtOnceAndTheRestSoldAnew() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): when the adapter refuses the modify of a partly filled exit
        // (PartlyFilledModifyRefused, as UpstoxGateway does for a resize), the chase cancels at once, never guesses a
        // re-price, and the rest is sold by a new exit (as Kotak's)
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator upstox = brokerFollower(Refusing::new);
        upstox.run(s.broker(), s.group(), DAY);
        long bought = (Long) position(s.broker()).get("quantity_open");
        long half = bought / 2 / LOT * LOT;
        assertThat(half).isPositive();
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        bookOverride.set(new double[] {120, half, 120.5, 650, 120});    // bids for half only
        int modifies = sim.requests("modify");
        int cancels = sim.requests("cancel");
        upstox.run(s.broker(), s.group(), DAY);
        assertThat(sim.requests("modify")).as("no re-price sent for a partly filled exit").isEqualTo(modifies);
        assertThat(sim.requests("cancel")).as("the stops and the partly filled exit").isGreaterThan(cancels);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("EXIT")).first().satisfies(r -> {
            assertThat(r.get("status")).isEqualTo("CANCELLED");
            assertThat(((Number) r.get("quantity_filled")).longValue()).isEqualTo(half);
        });
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(bought - half);
        jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                + "and action = 'EXIT'", s.broker().id());
        upstox.run(s.broker(), s.group(), DAY);                         // the rest, at a full book
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(sim.netQuantities()).containsEntry(KEY, 0L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void aStopModifyTheAdapterRefusesIsCancelledAndPlacedAgain() throws Exception {
        // review 8 Dec 2026 (Upstox LIVE): a stop UpstoxGateway will not re-size is replaced, never left off nor answered
        // with an emergency sell
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator upstox = brokerFollower();
        upstox.run(s.broker(), s.group(), DAY);                         // 1,300 bought, one stop at 75
        long positionId = jdbc.queryForObject("select id from exec.position where broker_account_id = ?", Long.class,
                s.broker().id());
        jdbc.update("update exec.position set stop_pct = 10 where id = ?", positionId);
        BrokerVenue venue = new BrokerVenue(dataSource, new Refusing(gateway), FollowerRisk.load(Path.of(V3)).orders().fast(),
                (k, u) -> FREEZE, o -> { });
        FollowerVenue.Protection p = venue.protect(s.broker(), positionId, null);
        assertThat(p.failure()).isNull();
        assertThat(p.sold()).isEmpty();
        List<Map<String, Object>> stops = orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP")).toList();
        assertThat(stops).extracting(r -> r.get("status")).containsExactly("CANCELLED", "OPEN");
        assertThat(((Number) stops.get(1).get("trigger_price")).doubleValue()).isEqualTo(90.0);
        assertThat(gateway.orders()).filteredOn(o -> o.type() == OrderType.STOP_LIMIT && !o.status().isTerminal())
                .singleElement().satisfies(o -> {
                    assertThat(o.quantity()).isEqualTo(1300L);
                    assertThat(o.triggerPrice()).isEqualTo(90.0);
                });
        assertThat(sim.netQuantities()).as("nothing sold").containsEntry(KEY, 1300L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    /** The gateway, whose every modify is refused as UpstoxGateway refuses to re-size a partly filled order. */
    private static final class Refusing implements BrokerConnection {
        private final BrokerConnection c;

        Refusing(BrokerConnection c) {
            this.c = c;
        }

        @Override public String name() { return c.name(); }
        @Override public String product() { return c.product(); }
        @Override public BrokerCapabilities capabilities() { return c.capabilities(); }
        @Override public void onUpdate(java.util.function.Consumer<OrderUpdate> l) { c.onUpdate(l); }
        @Override public void place(OrderRequest r) { c.place(r); }
        @Override public void cancel(String tag) { c.cancel(tag); }
        @Override public double availableFunds() { return c.availableFunds(); }
        @Override public Quote quote(String k) { return c.quote(k); }
        @Override public List<BrokerOrder> orders() { return c.orders(); }
        @Override public java.util.Optional<BrokerOrder> orderByTag(String tag) { return c.orderByTag(tag); }
        @Override public Map<String, Long> carriedIn() { return c.carriedIn(); }
        @Override public List<BrokerTrade> trades() { return c.trades(); }
        @Override public List<BrokerPosition> positions() { return c.positions(); }
        @Override public int poll() { return c.poll(); }

        @Override
        public void modify(String tag, long quantity, double limit, double trigger) {
            throw new PartlyFilledModifyRefused("modify " + tag + " refused: resize a partly filled order by cancel and "
                    + "re-place");
        }
    }
}
