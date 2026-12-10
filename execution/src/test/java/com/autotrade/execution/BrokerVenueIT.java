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
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderType;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.autotrade.zerodha.KiteAuth;
import com.autotrade.zerodha.KiteConfig;
import com.autotrade.zerodha.KiteGateway;
import com.autotrade.zerodha.KiteHttp;
import com.autotrade.zerodha.KiteInstruments;
import com.autotrade.zerodha.KiteSimulator;
import com.autotrade.zerodha.KiteSimulator.Fault;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * L2: a ZERODHA DRY_RUN follower through the whole broker path (FollowerSimulator, BrokerVenue, KiteGateway, HTTP, the
 * local Kite simulator) against the same day on a PAPER follower, and the failure matrix of live plan section 4:
 * unknown place outcome, partial entry fill, a stop that sells as its cancel arrives, a stop that sells while held, an
 * expired token, a refused stop, an exit that cannot fill, a restart mid-order, a manual trade, the kill switch, the
 * end-of-day ledger.
 */
@Testcontainers(disabledWithoutDocker = true)
class BrokerVenueIT {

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

    private KiteSimulator sim;
    private KiteGateway gateway;
    private KiteHttp http;
    /** What the next order's hook sets: the book at the order's price (as SimulatorMarket), unless a test overrides. */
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
    void closeSim() {
        if (sim != null) {
            sim.close();
        }
    }

    private static Instant ist(String time) {
        return LocalDateTime.parse(DAY + "T" + time).atZone(ZoneId.of("Asia/Kolkata")).toInstant();
    }

    /** One copy group with a ZERODHA DRY_RUN follower (and a PAPER twin when {@code paperTwin}) on opening-drive. */
    private record Setup(long group, long session, BrokerAccount broker, BrokerAccount paper) {
    }

    private Setup setup(boolean paperTwin) {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIG-B" + n, 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "BROKER-" + n, signal);
        FanOut fanOut = new FanOut(dataSource);
        long broker = accounts.ensureFollowerAccount(tenant, owner, "KITE-" + n, BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, V3, 100);
        fanOut.subscribe(group, broker, List.of("opening-drive"), 1.0);
        Long paper = null;
        if (paperTwin) {
            paper = accounts.ensureFollowerAccount(tenant, owner, "PAPERTWIN-" + n, BrokerType.PAPER, TradeMode.PAPER,
                    500_000, EquityMode.FIXED, DAY, V3, 100);
            fanOut.subscribe(group, paper, List.of("opening-drive"), 1.0);
        }
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values (?, 'PAPER_REPLAY', ?, 'it', 'live-set', 'sha256:it', "
                + "'{}'::jsonb, 'it', 'DONE') returning id", Long.class, "SIG-B" + n, DAY);
        Long paperId = paper;
        return new Setup(group, session, account(broker), paperId == null ? null : account(paperId));
    }

    private static BrokerAccount account(long id) {
        return new AccountStore(dataSource).byId(id).orElseThrow();
    }

    private void decide(Setup s, String time, SignalDecision.Action action, double price) {
        decide(s, time, action, price, "TARGET");
    }

    /** {@code exitReason}: the signal's reason on an EXIT (an ENTER or ADD says IT). */
    private void decide(Setup s, String time, SignalDecision.Action action, double price, String exitReason) {
        int i = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                s.group()) + 1;
        Map<String, Double> context = action == SignalDecision.Action.EXIT ? Map.of()
                : Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "liquidity_lots", 1000.0, "stop_pct", 25.0);
        new SignalDecisionStore(dataSource).insert(new SignalDecision(s.group(), s.session(), DAY, ist(time), "opening-drive", 2,
                "NIFTY", action, "PE", null, "CONFIRMED", action == SignalDecision.Action.EXIT ? exitReason : "IT", 3000047168L,
                KEY, SYMBOL, LOT, price, action == SignalDecision.Action.ENTER ? 260_000 : Double.NaN, 500_000, 0,
                s.group() + ":" + s.session() + ":" + i, context));
        new FanOut(dataSource).fanOut(s.group(), DAY);
    }

    /** A decision with its own budget and context (RESTOP: the moved stop's stop_pct). */
    private void decide(Setup s, String time, SignalDecision.Action action, double price, double budget,
                        Map<String, Double> context) {
        int i = jdbc.queryForObject("select count(*) from exec.signal_decision where copy_group_id = ?", Integer.class,
                s.group()) + 1;
        new SignalDecisionStore(dataSource).insert(new SignalDecision(s.group(), s.session(), DAY, ist(time), "opening-drive", 2,
                "NIFTY", action, "PE", null, "CONFIRMED", "IT", 3000047168L, KEY, SYMBOL, LOT, price, budget, 500_000, 0,
                s.group() + ":" + s.session() + ":" + i, context));
        new FanOut(dataSource).fanOut(s.group(), DAY);
    }

    private static final Map<String, Double> ENTRY = Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "liquidity_lots",
            1000.0, "stop_pct", 25.0);

    private static List<Map<String, Object>> workingStops(BrokerAccount a) {
        return orders(a).stream().filter(r -> r.get("role").equals("STOP")
                && !List.of("CANCELLED", "REJECTED").contains(r.get("status"))).toList();
    }

    /** A follower simulator for the broker account through a fresh Kite simulator (fast order rules). */
    private FollowerSimulator brokerFollower() throws Exception {
        sim = new KiteSimulator(0, "sim-api-key", "sim-secret", 1_500);
        sim.list(new KiteSimulator.Listing(47168, "NFO", "NIFTY26O2023100PE", "NIFTY", "2026-10-20", 23100, "PE", LOT, 0.05));
        KiteConfig config = KiteConfig.simulator(sim.baseUri());
        http = new KiteHttp(config);
        http.accessToken("dry-run");
        gateway = new KiteGateway(config, http, KiteInstruments.load(http));
        FollowerRisk risk = FollowerRisk.load(Path.of(V3));
        BrokerVenue venue = new BrokerVenue(dataSource, gateway, risk.orders().fast(), (k, u) -> FREEZE, o -> {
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

    // ------------------------------------------------------------------ the day, both ways

    @Test
    void aDryRunDayThroughTheKiteSimulatorEqualsThePaperFollowersDay() throws Exception {
        Setup s = setup(true);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        // 40 lots = 2,600 > the freeze quantity: two entry children; the stop rests for the whole quantity, in two
        List<Map<String, Object>> rows = orders(s.broker());
        assertThat(rows).filteredOn(r -> r.get("role").equals("ENTRY")).extracting(r -> r.get("quantity_filled"))
                .containsExactly(1755L, 845L);
        assertThat(rows).filteredOn(r -> r.get("role").equals("STOP")).hasSize(2).allSatisfy(r -> {
            assertThat(r.get("status")).isEqualTo("OPEN");
            assertThat((Double) r.get("trigger_price")).isEqualTo(75.0);   // 25 % under the 100.00 fill
        });
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        kite.run(s.broker(), s.group(), DAY);
        paperFollower().run(s.paper(), s.group(), DAY);

        Map<String, Object> viaKite = position(s.broker()), viaPaper = position(s.paper());
        assertThat(viaKite.get("status")).isEqualTo("CLOSED");
        assertThat(viaKite.get("exit_reason")).isEqualTo("TARGET");
        assertThat((Double) viaKite.get("realised_gross")).isEqualTo(20.0 * 2600).isEqualTo(viaPaper.get("realised_gross"));
        // the same fills; the broker path's charges are per executed order (two entry and two exit children, against
        // one each on the PAPER follower), so they are higher by the per-order brokerage
        assertThat((Double) viaKite.get("charges")).isGreaterThan((Double) viaPaper.get("charges"));
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        assertThat(sim.netQuantities()).as("flat at the broker: no short from a stop and an exit")
                .containsEntry("NIFTY26O2023100PE", 0L);

        BrokerReconciler.EndOfDay eod = new BrokerReconciler(dataSource, costs).endOfDay(s.broker(), gateway, DAY);
        assertThat(eod.differences()).isEmpty();
        assertThat(eod.ledger().difference()).isZero();
        assertThat(eod.ledger().trades()).isEqualTo(1);
    }

    // ------------------------------------------------------------------ V59 RESTOP (chart-line plan 2026-11-28, IT 3)

    /** One stop slice: a RESTOP moves its trigger with the broker's modify, in place; nothing is sold or placed. */
    @Test
    void aRestopModifiesTheOneRestingStopInPlace() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100, 100_000, ENTRY);  // 15 lots = 975, one stop slice
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(workingStops(s.broker())).singleElement()
                .satisfies(r -> assertThat((Double) r.get("trigger_price")).isEqualTo(75.0));
        int placed = sim.requests("place");
        decide(s, "09:40:00", SignalDecision.Action.RESTOP, 104, Double.NaN, Map.of("stop_pct", 15.0));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "RESTOP")).isEqualTo("EXECUTED");
        assertThat(sim.requests("modify")).isEqualTo(1);
        assertThat(sim.requests("place")).as("nothing placed").isEqualTo(placed);
        assertThat(workingStops(s.broker())).singleElement().satisfies(r -> {
            assertThat((Double) r.get("trigger_price")).isEqualTo(85.0);           // 15 % under the 100.00 fill
            assertThat(r.get("quantity_requested")).isEqualTo(975L);
        });
        assertThat(position(s.broker())).containsEntry("status", "OPEN").containsEntry("quantity_open", 975L);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 975L);
    }

    /** Two stop slices (over the freeze quantity): a RESTOP cancels both and places them again at the new trigger. */
    @Test
    void aRestopReplacesSeveralStopSlices() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100, 260_000, ENTRY);  // 40 lots = 2,600: two stop slices
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(workingStops(s.broker())).hasSize(2);
        decide(s, "09:40:00", SignalDecision.Action.RESTOP, 104, Double.NaN, Map.of("stop_pct", 15.0));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "RESTOP")).isEqualTo("EXECUTED");
        assertThat(workingStops(s.broker())).hasSize(2).allSatisfy(r -> assertThat((Double) r.get("trigger_price"))
                .isEqualTo(85.0));
        assertThat(workingStops(s.broker()).stream().mapToLong(r -> (Long) r.get("quantity_requested")).sum())
                .isEqualTo(2600L);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP") && r.get("status").equals("CANCELLED"))
                .hasSize(2).allSatisfy(r -> assertThat((Double) r.get("trigger_price")).isEqualTo(75.0));
        assertThat(position(s.broker())).containsEntry("status", "OPEN").containsEntry("quantity_open", 2600L);
        assertThat(sim.netQuantities()).as("no sell: still long the whole position").containsEntry("NIFTY26O2023100PE",
                2600L);
    }

    /** A modify the broker refuses (e.g. a partly filled stop): the stop is cancelled and placed again, never sold. */
    @Test
    void aRefusedModifyIsCancelledAndPlacedAgain() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100, 100_000, ENTRY);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.failNext("modify", Fault.INPUT_ERROR);
        decide(s, "09:40:00", SignalDecision.Action.RESTOP, 104, Double.NaN, Map.of("stop_pct", 15.0));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "RESTOP")).isEqualTo("EXECUTED");
        assertThat(workingStops(s.broker())).singleElement()
                .satisfies(r -> assertThat((Double) r.get("trigger_price")).isEqualTo(85.0));
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP") && r.get("status").equals("CANCELLED"))
                .singleElement().satisfies(r -> assertThat((Double) r.get("trigger_price")).isEqualTo(75.0));
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 975L);
    }

    /**
     * Review 28 Nov 2026: the broker refuses the moved stop outright (the modify, then its re-place): the position keeps a
     * stop at the OLD level; no emergency sell, no kill switch (a RESTOP is never an entry's protection failure).
     */
    @Test
    void aRefusedRestopKeepsTheOldStopAndNeverSells() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100, 100_000, ENTRY);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.failNext("modify", Fault.INPUT_ERROR);
        sim.failNext("place", Fault.INPUT_ERROR);
        decide(s, "09:40:00", SignalDecision.Action.RESTOP, 104, Double.NaN, Map.of("stop_pct", 15.0));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "RESTOP")).isEqualTo("REJECTED_RESTOP_FAILED");
        assertThat(workingStops(s.broker())).singleElement()
                .satisfies(r -> assertThat((Double) r.get("trigger_price")).isEqualTo(75.0));
        assertThat(orders(s.broker())).noneMatch(r -> "EMERGENCY_EXIT".equals(r.get("role")));
        assertThat(jdbc.queryForObject("select count(*) from exec.kill_switch where broker_account_id = ? and released_at "
                + "is null", Integer.class, s.broker().id())).as("the account keeps trading").isZero();
        assertThat(position(s.broker())).containsEntry("status", "OPEN").containsEntry("quantity_open", 975L);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 975L);
    }

    /** A RESTOP for a strategy the account does not hold is skipped; nothing reaches the broker. */
    @Test
    void aRestopWithNothingHeldIsSkipped() throws Exception {
        Setup s = setup(false);
        FollowerSimulator kite = brokerFollower();
        decide(s, "09:40:00", SignalDecision.Action.RESTOP, 104, Double.NaN, Map.of("stop_pct", 15.0));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "RESTOP")).isEqualTo("SKIPPED_NOT_HELD");
        assertThat(sim.requests("modify")).isZero();
        assertThat(sim.requests("place")).isZero();
    }

    // ------------------------------------------------------------------ section 4 scenarios

    @Test
    void aPlaceWithAnUnknownOutcomeIsAdoptedNotDuplicated() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        // review 8 Nov 2026: processed, then a 500 (TIMEOUT_PROCESSED stalls 1.5 s here, inside the client's 2 s read
        // timeout, so the place used to succeed normally and this test never exercised the unknown outcome)
        sim.failNext("place", Fault.HTTP_500_PROCESSED);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP")).count()).isEqualTo(2);
        assertThat(sim.requests("place")).as("2 entry slices (the uncertain one found by its tag, never placed again) "
                + "and 2 stop slices: a second entry place would make 5").isEqualTo(4);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        assertThat(orders(s.broker()).stream().filter(r -> r.get("role").equals("ENTRY")).count()).isEqualTo(2);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 2600L);
    }

    /**
     * User 29 Nov 2026: a chart line's entry follows the option. The venue's quote is a second stale (ask 100.00, as the
     * 27 Nov 10:30 NIFTY 25800 PE was when its signal was decided) while the book is at 101.50: the fixed limit 100.20
     * rests until the timeout; with the chase it is raised to 101.70 at the first step (cap 102.20) and fills at 101.50.
     */
    @Test
    void aChartLinesEntryFollowsTheAskAtTheBrokerWithinItsCap() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? and action = 'ENTER'",
                Long.class, s.broker().id());
        sim = new KiteSimulator(0, "sim-api-key", "sim-secret", 1_500);
        sim.list(new KiteSimulator.Listing(47168, "NFO", "NIFTY26O2023100PE", "NIFTY", "2026-10-20", 23100, "PE", LOT, 0.05));
        KiteConfig config = KiteConfig.simulator(sim.baseUri());
        http = new KiteHttp(config);
        http.accessToken("dry-run");
        gateway = new KiteGateway(config, http, KiteInstruments.load(http));
        java.util.concurrent.atomic.AtomicBoolean staleOnce = new java.util.concurrent.atomic.AtomicBoolean(true);
        com.autotrade.broker.BrokerConnection stale = (com.autotrade.broker.BrokerConnection) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] {com.autotrade.broker.BrokerConnection.class}, (proxy, m, args) -> {
                    if (m.getName().equals("quote") && staleOnce.getAndSet(false)) {
                        sim.quote(KEY, 99.8, 1_000_000, 100.0, 1_000_000, 100.0);          // the venue reads 100.00 ...
                        Object q = m.invoke(gateway, args);
                        sim.quote(KEY, 101.3, 1_000_000, 101.5, 1_000_000, 101.5);         // ... the order meets 101.50
                        return q;
                    }
                    try {
                        return m.invoke(gateway, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
        OrderRules rules = new OrderRules(4, 3.5, 4, 1.0, 0.05, 6, 5, 25, 5, 0.05, 50, true);
        BrokerVenue venue = new BrokerVenue(dataSource, stale, rules, (k, u) -> FREEZE, null);

        FollowerVenue.Fill fixed = venue.execute(new FollowerVenue.OrderSpec(s.broker(), intent, "DRY_RUN", "ENTRY", "BUY",
                "NIFTY", 3000047168L, KEY, SYMBOL, LOT, LOT, 100, ist("09:25:00"), 1, null));
        assertThat(fixed.quantity()).as("the fixed limit 100.20 never meets 101.50").isZero();

        staleOnce.set(true);
        FollowerVenue.Fill chased = venue.execute(new FollowerVenue.OrderSpec(s.broker(), intent, "DRY_RUN", "ENTRY", "BUY",
                "NIFTY", 3000047168L, KEY, SYMBOL, LOT, LOT, 100, ist("09:25:00"), 2, null, new FollowerVenue.EntryChase(2.0, 1)));
        assertThat(chased.quantity()).isEqualTo(LOT);
        assertThat(chased.price()).isEqualTo(101.5);
        assertThat(new FollowerVenue.EntryChase(2.0, 1).cap(100.20, 0.05)).isEqualTo(102.20, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void aPartialEntryFillIsThePositionAndItsStopCoversIt() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        sim.partialFills(0.5);
        kite.run(s.broker(), s.group(), DAY);
        long open = (Long) position(s.broker()).get("quantity_open");
        assertThat(open).isLessThan(2600L).isPositive();
        assertThat(open % LOT).isZero();
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("ENTRY"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        long stopped = orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP"))
                .mapToLong(r -> (Long) r.get("quantity_requested")).sum();
        assertThat(stopped).isEqualTo(open);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", open);
    }

    @Test
    void aStopThatSellsAsItsCancelArrivesMeansNoExitIsSent() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 76.0);        // above the trigger: still resting
        sim.fillStopOnCancel(true);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 74);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("SKIPPED_STOPPED_AT_BROKER");
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("BROKER_STOP");
        });
        assertThat(orders(s.broker())).noneMatch(r -> r.get("role").equals("EXIT"));
        assertThat(sim.netQuantities()).as("never short").containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void anExitWaitsInTheSameTurnForItsStopCancelToShow() throws Exception {
        // 4 Nov 2026, first LIVE day: one book read right after the cancel still showed the stop, so the exit went out a
        // turn later (about 1.15 s); now the book is read again until the cancel shows (up to STOP_RELEASE_WAIT_SEC)
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 76.0);        // above the trigger: still resting
        sim.cancelLag(3);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 74);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).as("exited in one turn").isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"));
        assertThat(sim.netQuantities()).as("flat, never short").containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aStopCancelThatNeverShowsSendsNoExitThisTurn() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 76.0);
        sim.cancelLag(1_000_000);                                       // longer than the wait
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 74);
        long start = System.nanoTime();
        kite.run(s.broker(), s.group(), DAY);
        assertThat((System.nanoTime() - start) / 1e9).as("the wait is bounded")
                .isLessThan(BrokerVenue.STOP_RELEASE_WAIT_SEC + 3);
        assertThat(intentState(s.broker(), "EXIT")).as("left for the next turn").isEqualTo("CREATED");
        assertThat(orders(s.broker())).noneMatch(r -> r.get("role").equals("EXIT"));
        assertThat(sim.netQuantities()).as("still long, no exit beside a stop").containsEntry("NIFTY26O2023100PE", 2600L);
    }

    @Test
    void aStopThatSellsWhileHeldIsBookedAndTheSignalsExitFindsNothing() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 74.0, 1_000_000, 74.5, 1_000_000, 74.9);        // through the 75 trigger: both stops sell
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("BROKER_STOP");
            assertThat((Double) p.get("realised_gross")).isEqualTo(-26.0 * 2600);
        });
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 70);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("SKIPPED_NOT_HELD");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void theSignalsOwnUnfilledEntryNeverSellsAFollowersFill() throws Exception {
        // 24 Nov 2026: the signal account's simulated entry did not fill (ENTRY_NOT_FILLED, nothing bought), so it
        // closed and an EXIT reached every follower; one whose own entry filled sold it seconds later. Now it keeps it.
        Setup s = setup(true);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        FollowerSimulator paper = paperFollower();
        kite.run(s.broker(), s.group(), DAY);
        paper.run(s.paper(), s.group(), DAY);
        long held = ((Number) position(s.broker()).get("quantity_open")).longValue();
        assertThat(held).isPositive();
        decide(s, "09:25:12", SignalDecision.Action.EXIT, 100, "ENTRY_NOT_FILLED");
        kite.run(s.broker(), s.group(), DAY);
        paper.run(s.paper(), s.group(), DAY);
        for (BrokerAccount a : List.of(s.broker(), s.paper())) {
            assertThat(intentState(a, "EXIT")).isEqualTo("SKIPPED_SIGNAL_NOT_FILLED");
            assertThat(position(a)).satisfies(p -> {
                assertThat(p.get("status")).isNotEqualTo("CLOSED");
                assertThat(((Number) p.get("quantity_open")).longValue()).isEqualTo(held);
            });
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                    + "and action = 'SIGNAL_NOT_FILLED'", Integer.class, a.id())).isEqualTo(1);
        }
        assertThat(orders(s.broker())).extracting(o -> o.get("role")).doesNotContain("EXIT");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", held);
        // a strategy exit after it is still obeyed
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("exit_reason")).isEqualTo("TARGET");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void anExpiredTokenRefusesEntriesAndKeepsTheExitForTheNextLogin() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sim.expireToken();
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        FollowerSimulator.DayResult r = kite.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("CREATED");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).isEqualTo("TOKEN_EXPIRED");
        // the next morning's login: a new token, the account ACTIVE again; the exit goes out
        KiteAuth login = new KiteAuth(KiteConfig.simulator(sim.baseUri()), http);
        http.accessToken(login.exchange("req", "sim-secret").accessToken());
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aLostSessionIsAuditedOnceNotOnEveryCheck() {
        // 7 Nov 2026: a LIVE account nobody logged in to wrote BROKER_SESSION_LOST (each one sent on Telegram) on every
        // 30 s reconciliation; now once when the session goes, once a day while it stays gone, and again after a login
        Setup s = setup(false);
        KillSwitches kills = new KillSwitches(dataSource);
        java.util.function.IntSupplier rows = () -> jdbc.queryForObject("select count(*) from exec.audit_log where "
                + "broker_account_id = ? and action = 'BROKER_SESSION_LOST'", Integer.class, s.broker().id());
        assertThat(kills.loseSession(s.broker(), "test", Map.of("during", "reconciliation"))).isTrue();
        assertThat(kills.loseSession(s.broker(), "test", Map.of("during", "reconciliation"))).isFalse();
        assertThat(kills.loseSession(s.broker(), "test", Map.of("during", "reconciliation"))).isFalse();
        assertThat(rows.getAsInt()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).isEqualTo("TOKEN_EXPIRED");
        // yesterday's row only (no login since): told again today, once
        jdbc.update("update exec.audit_log set at = at - interval '1 day' where broker_account_id = ?", s.broker().id());
        assertThat(kills.loseSession(s.broker(), "test", Map.of())).isTrue();
        assertThat(kills.loseSession(s.broker(), "test", Map.of())).isFalse();
        // a login, then the session goes again the same day: told again
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        assertThat(kills.loseSession(s.broker(), "test", Map.of())).isTrue();
        assertThat(rows.getAsInt()).isEqualTo(3);
    }

    @Test
    void aRefusedStopExitsThePositionAtOnce() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        // one entry child (20 lots, under the freeze quantity), then the stop's place call is refused (price band)
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        sim.failNext("place", Fault.NONE);
        sim.failNext("place", Fault.INPUT_ERROR);
        kite.run(s.broker(), s.group(), DAY);
        Map<String, Object> p = position(s.broker());
        assertThat(p.get("status")).isEqualTo("CLOSED");
        assertThat(p.get("exit_reason")).isEqualTo("STOP_PLACEMENT_FAILED");
        assertThat(orders(s.broker())).extracting(r -> r.get("role") + ":" + r.get("status"))
                .containsExactly("ENTRY:FILLED", "STOP:REJECTED", "EMERGENCY_EXIT:FILLED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).startsWith("ACCOUNT: STOP_PLACEMENT_FAILED");
        // a new entry is refused by the kill switch; it is audited
        decide(s, "11:00:00", SignalDecision.Action.ENTER, 100);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("REJECTED_KILL_SWITCH");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'KILL_ACCOUNT'", Integer.class, s.broker().id())).isEqualTo(1);
    }

    @Test
    void anExitThatCannotFillKeepsTheStopAndKillsTheAccount() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        // no bid at all; code review 3 Nov 2026: tried EXIT_ATTEMPTS times, EXIT_RETRY_AFTER apart, each audited, before giving up
        for (int attempt = 1; attempt < FollowerSimulator.EXIT_ATTEMPTS; attempt++) {
            bookOverride.set(new double[] {0, 0, 121, 650, 120});    // still no bid (the override is used once)
            kite.run(s.broker(), s.group(), DAY);
            assertThat(intentState(s.broker(), "EXIT")).startsWith("CREATED");
            assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
            kite.run(s.broker(), s.group(), DAY);                     // too soon: waits, nothing sent
            assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                    + "'EXIT_RETRY'", Integer.class, s.broker().id())).isEqualTo(attempt);
            jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                    + "and action = 'EXIT'", s.broker().id());
        }
        bookOverride.set(new double[] {0, 0, 121, 650, 120});
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("FAILED_EXIT_NOT_FILLED");
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("OPEN");
            assertThat(p.get("quantity_open")).isEqualTo(2600L);
        });
        long resting = orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP") && r.get("status").equals("OPEN"))
                .mapToLong(r -> (Long) r.get("quantity_requested")).sum();
        assertThat(resting).as("re-armed for what is still held").isEqualTo(2600L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).contains("EXIT_NOT_FILLED");
    }

    @Test
    void anExitThatFailsOnceIsSentAgainAndCloses() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        bookOverride.set(new double[] {0, 0, 121, 650, 120});        // no bid for a moment
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("status")).isEqualTo("OPEN");
        bookOverride.set(null);                                       // the book is back
        jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                + "and action = 'EXIT'", s.broker().id());
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        assertThat(orders(s.broker())).extracting(r -> r.get("role") + ":" + r.get("client_tag").toString().replaceAll("^F\\d+", ""))
                .contains("EXIT:E2N1").noneMatch(t -> t.startsWith("EXIT:E1"));
    }

    @Test
    void aRestartMidOrderResumesByTagAndAManualTradeIsAReconciliationDifference() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ?", Long.class,
                s.broker().id());
        // a worker died after placing the first child: its row says SUBMITTED, and the broker has the order
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("F" + intent + "E1N1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY,
                OrderType.LIMIT, 1755, 100.2, 0, "F" + intent + "E1N1"));
        jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                + "client_tag, attempt_no, order_side, order_type, quantity_requested, status) values (?, ?, ?, 'ZERODHA', "
                + "'ENTRY', ?, 1, 'BUY', 'LIMIT', 1755, 'SUBMITTED')", s.broker().tenantId(), intent, s.broker().id(),
                "F" + intent + "E1N1");
        FollowerSimulator restarted = kite;
        int before = sim.orderCount();
        restarted.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount() - before).as("only the second child and the stops are new").isEqualTo(1 + 2);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);

        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        gateway.place(new OrderRequest("MANUAL1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUAL1"));
        BrokerReconciler.Check c = reconciler.check(s.broker(), gateway);
        assertThat(c.matched()).isFalse();
        assertThat(c.differences()).singleElement().asString().contains("ours 2600, broker 2665");
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY))
                .as("one check alone: a stop not yet booked or a lagging position looks the same").isNull();
        assertThat(reconciler.check(s.broker(), gateway).matched()).isFalse();
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).startsWith("ACCOUNT: RECONCILIATION");

        // the end-of-day check names the contract, in its result and in the day's audit row
        BrokerReconciler.EndOfDay eod = reconciler.endOfDay(s.broker(), gateway, DAY);
        assertThat(eod.differences()).singleElement().asString().startsWith(KEY + ": ours bought 2600");
        assertThat(jdbc.queryForObject("select detail -> 'differences' ->> 0 from exec.audit_log where broker_account_id = ? "
                + "and action = 'END_OF_DAY'", String.class, s.broker().id())).isEqualTo(eod.differences().get(0));
    }

    /** Sells by hand (no tag of ours) of {@code lots} × 650 at {@code price}, as the user does in Kite. */
    private void sellByHand(String tag, int lots, double price) {
        sim.quote(KEY, price, 1_000_000, price + 0.05, 1_000_000, price);
        for (int i = 1; i <= lots; i++) {
            gateway.place(new OrderRequest(tag + i, 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.SELL, OrderType.LIMIT,
                    650, price, 0, tag + i));
        }
    }

    @Test
    void aPositionSoldByHandAfterItsStopsWereCancelledIsBookedAsAManualExitNotAKill() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(2600L);
        // 6 Nov 2026 on ZERODHA-1: the user cancels the bot's stops in Kite and sells the position by hand
        orders(s.broker()).stream().filter(r -> r.get("role").equals("STOP"))
                .forEach(r -> gateway.cancel((String) r.get("client_tag")));
        sellByHand("HAND", 4, 90);

        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).differences()).singleElement().asString()
                .contains("ours 2600, broker 0");
        assertThat(position(s.broker()).get("status")).as("one check alone books nothing").isEqualTo("OPEN");
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        Map<String, Object> p = position(s.broker());
        assertThat(p.get("status")).isEqualTo("CLOSED");
        assertThat(p.get("exit_reason")).isEqualTo("MANUAL");
        assertThat(p.get("quantity_open")).isEqualTo(0L);
        assertThat((Double) p.get("realised_gross")).isEqualTo(-10.0 * 2600);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        Map<String, Object> audit = jdbc.queryForMap("select detail ->> 'quantity' q, detail ->> 'price' price, "
                + "jsonb_array_length(detail -> 'trades') n from exec.audit_log where broker_account_id = ? "
                + "and action = 'MANUAL_EXIT'", s.broker().id());
        assertThat(audit).containsEntry("q", "2600").containsEntry("price", "90.0").containsEntry("n", 4);

        // the strategy's exit later finds nothing to sell: no order goes to the broker, the account stays tradable
        int before = sim.orderCount();
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount()).isEqualTo(before);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'MANUAL_EXIT'", Integer.class, s.broker().id())).as("the hand sells are used once").isEqualTo(1);
    }

    @Test
    void aHandSaleWhileAStopIsStillLiveCutsTheStopsSoTheyCannotSellShortAndIsBooked() throws Exception {
        // review 8 Nov 2026: a hand sale in Kite with our stops still resting left them live (only a kill), so a later
        // fall through the trigger sold 2,600 the account no longer held: a short. Now the first check cuts our working
        // sells to what the broker holds, and the next books the hand sale
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        sellByHand("HANDX", 4, 90);                                   // the stops still rest: they could sell again
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isFalse();
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*"))
                .hasSize(2).allSatisfy(o -> assertThat(o.status()).isEqualTo(com.autotrade.broker.OrderStatus.CANCELLED));
        sim.quote(KEY, 72, 1_000_000, 72.05, 1_000_000, 72);         // through the 75 trigger, above the 71.25 limit
        assertThat(sim.netQuantities()).as("never short").containsEntry("NIFTY26O2023100PE", 0L);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("MANUAL");
        });
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'SELLS_CUT'", Integer.class, s.broker().id())).isEqualTo(1);
        kite.run(s.broker(), s.group(), DAY);                          // the turn after: nothing re-armed, still flat
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aReleasedReconciliationDifferenceIsNotEngagedAgainUntilItChanges() throws Exception {
        // 16 Nov 2026 on ZERODHA-1: a manual MIS buy in Kite; each Release was undone by the next check seconds later
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("MANUALR1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUALR1"));
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        KillSwitches kills = new KillSwitches(dataSource);
        reconciler.check(s.broker(), gateway);
        reconciler.check(s.broker(), gateway);
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).contains("ours 2600, broker 2665");
        long id = accountSwitch(kills, s.broker());
        assertThat(kills.release(id, s.broker().tenantId(), "satyacp99")).isTrue();

        for (int i = 0; i < 3; i++) {
            assertThat(reconciler.check(s.broker(), gateway).matched()).as("still a difference").isFalse();
        }
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).as("released: the same difference").isNull();
        BrokerReconciler restarted = new BrokerReconciler(dataSource, costs);
        restarted.check(s.broker(), gateway);
        assertThat(restarted.check(s.broker(), gateway).matched()).isFalse();
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).as("a restart remembers the release").isNull();
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'RECONCILIATION_ACCEPTED'", Integer.class, s.broker().id())).as("audited once per reconciler").isEqualTo(2);

        // another hand buy: the quantities change, so the switch engages again
        gateway.place(new OrderRequest("MANUALR2", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUALR2"));
        reconciler.check(s.broker(), gateway);
        reconciler.check(s.broker(), gateway);
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).contains("ours 2600, broker 2730");
    }

    @Test
    void aReleaseNeverAcceptsTheBrokerHoldingLessThanOurs() throws Exception {
        // review 16 Nov 2026: the broker holding less than ours (a partial hand sale, a phantom position) means our stop or
        // exit could oversell; a release accepted it, so the same difference later in the day engaged nothing
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("MANUALS1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.SELL, OrderType.LIMIT, 65,
                99.8, 0, "MANUALS1"));
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        KillSwitches kills = new KillSwitches(dataSource);
        reconciler.check(s.broker(), gateway);
        reconciler.check(s.broker(), gateway);
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).contains("ours 2600, broker 2535");
        assertThat(kills.release(accountSwitch(kills, s.broker()), s.broker().tenantId(), "satyacp99")).isTrue();
        reconciler.check(s.broker(), gateway);
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).as("engaged again at once")
                .contains("ours 2600, broker 2535");
    }

    @Test
    void aReconciliationSwitchReleasedByTheReconcilerItselfAcceptsNothing() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("MANUALQ1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUALQ1"));
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        KillSwitches kills = new KillSwitches(dataSource);
        reconciler.check(s.broker(), gateway);
        reconciler.check(s.broker(), gateway);
        kills.release(accountSwitch(kills, s.broker()), s.broker().tenantId(), "reconciler");
        reconciler.check(s.broker(), gateway);
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).startsWith("ACCOUNT: RECONCILIATION");
    }

    private static long accountSwitch(KillSwitches kills, com.autotrade.account.BrokerAccount account) {
        return kills.list(null).stream().filter(k -> "ACCOUNT".equals(k.scope()) && account.id() == k.accountId())
                .findFirst().orElseThrow().id();
    }

    @Test
    void theSameReconciliationDifferenceEveryCheckWritesOneKillRow() throws Exception {
        // 6 Nov 2026: the same difference every 30 s wrote 1,076 audit rows (each one an alert)
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("MANUALB1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY, OrderType.LIMIT, 65,
                100.2, 0, "MANUALB1"));                                 // bought by hand: the broker holds more
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        for (int i = 0; i < 4; i++) {
            assertThat(reconciler.check(s.broker(), gateway).matched()).isFalse();
        }
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).startsWith("ACCOUNT: RECONCILIATION");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action like "
                + "'KILL_ACCOUNT%'", Integer.class, s.broker().id())).as("the same difference every check: one row").isEqualTo(1);
    }

    @Test
    void aCutOfOurSellsThatFailsIsAuditedOnceNotAtEveryCheck() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sellByHand("HANDC", 4, 90);
        for (int i = 0; i < 4; i++) {
            sim.failNext("cancel", Fault.HTTP_500);                      // two stops, two checks: no cancel goes through
        }
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        reconciler.check(s.broker(), gateway);
        reconciler.check(s.broker(), gateway);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'SELLS_CUT'", Integer.class, s.broker().id())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select detail::text from exec.audit_log where broker_account_id = ? "
                + "and action = 'SELLS_CUT'", String.class, s.broker().id())).contains("NOT cut");
    }

    @Test
    void aResumeWhoseBookReadFailsIsWatchedAndItsUnbookedFillIsAdopted() throws Exception {
        // review 8 Nov 2026 (second review): the resumed order whose read failed kept its status, so nothing watched it,
        // and a fill recorded before the lost session (never booked) was taken as booked
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.partialFills(0.5);
        sim.failNext("orders", Fault.NONE);                            // the first read records 650 filled
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                   // then the session goes
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        assertThat(orders(s.broker())).singleElement().satisfies(r -> assertThat(r.get("quantity_filled")).isEqualTo(650L));
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);           // the rest fills meanwhile: 1,300 held
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        sim.failNext("orders", Fault.HTTP_500);                        // the resume's read fails
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("RECONCILIATION_REQUIRED_ORDER_UNKNOWN");
        assertThat(orders(s.broker())).singleElement().satisfies(r -> assertThat(r.get("status")).isEqualTo("UNKNOWN"));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
    }

    @Test
    void anEntryWithOrdersAtTheBrokerWaitsWhileTheSessionIsLostAndIsResumedAfterTheLogin() throws Exception {
        // review 8 Nov 2026 (second review): a turn with the session still lost refused it (BROKER_SESSION), and a
        // refusal written before resuming left it refused when the session went again mid-resume
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                   // placed, then the first read fails
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);                          // still logged out
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        new KillSwitches(dataSource).engageAccount(s.broker(), "drill: killed while logged out", "it");
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                   // the session goes again while it is resumed
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        int before = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(sim.orderCount() - before).as("only the stop is new").isEqualTo(1);
    }

    @Test
    void aRecordedOrderPlacedAgainThatFailsIsOfUnknownOutcomeNeverRejected() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ?", Long.class,
                s.broker().id());
        // a worker stopped after recording the order: not in the broker's book, so it is placed again (by its tag)
        jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                + "client_tag, attempt_no, order_side, order_type, quantity_requested, status) values (?, ?, ?, 'ZERODHA', "
                + "'ENTRY', ?, 1, 'BUY', 'LIMIT', 1300, 'SUBMITTED')", s.broker().tenantId(), intent, s.broker().id(),
                "F" + intent + "E1");
        sim.failNext("place", Fault.INPUT_ERROR);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(orders(s.broker())).singleElement().satisfies(r -> assertThat(r.get("status")).isEqualTo("UNKNOWN"));
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("RECONCILIATION_REQUIRED_ORDER_UNKNOWN");
    }

    @Test
    void aDryRunRestartThatLostTheBookDoesNotLeaveAnUnresolvedSellBlockingTheExit() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ?", Long.class,
                s.broker().id());
        // an emergency exit whose cancel was not confirmed, in a simulator a restart has since replaced
        jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                + "client_tag, broker_order_id, attempt_no, order_side, order_type, quantity_requested, status) values "
                + "(?, ?, ?, 'ZERODHA', 'EMERGENCY_EXIT', ?, ?, 9, 'SELL', 'LIMIT', 1300, 'RECONCILIATION_REQUIRED')",
                s.broker().tenantId(), intent, s.broker().id(), "F" + intent + "X9", "lost-" + intent);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aHandNrmlSellOfOurMisHoldingCutsOurStopsAndIsAlertedOnce() throws Exception {
        // review 16 Nov 2026 (D2): our MIS long sold by hand as NRML. Our product's positions still match (ours 2600,
        // broker MIS 2600) and the account is not net short, so nothing saw it; our resting stop (or Kite's MIS square-off)
        // would then leave an NRML short of 2600 overnight
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);              // 2,600 MIS with its stops resting
        com.autotrade.broker.BrokerOrder handNrml = new com.autotrade.broker.BrokerOrder(null, "HANDNRML1", KEY, SYMBOL,
                com.autotrade.broker.OrderSide.SELL, com.autotrade.broker.OrderType.LIMIT, 2600, 2600, 90, 90, 0,
                com.autotrade.broker.OrderStatus.FILLED, "COMPLETE", null, Instant.now(), "NRML");
        com.autotrade.broker.BrokerConnection split = (com.autotrade.broker.BrokerConnection) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(), new Class<?>[] {com.autotrade.broker.BrokerConnection.class},
                        (proxy, m, args) -> {
                            if (m.getName().equals("orders")) {
                                List<com.autotrade.broker.BrokerOrder> book = new java.util.ArrayList<>(gateway.orders());
                                book.add(handNrml);
                                return book;
                            }
                            try {
                                return m.invoke(gateway, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), split).matched()).as("our product's positions still match").isTrue();
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*"))
                .hasSize(2).allSatisfy(o -> assertThat(o.status()).isEqualTo(com.autotrade.broker.OrderStatus.CANCELLED));
        reconciler.check(s.broker(), split);
        assertThat(jdbc.queryForList("select detail::text from exec.audit_log where broker_account_id = ? "
                + "and action = 'SPLIT_PRODUCT'", String.class, s.broker().id())).as("alerted once").singleElement()
                .asString().contains("2600 short against our MIS holding");
    }

    @Test
    void aCarryThatCannotBeReadNeverCutsOurStops() throws Exception {
        // second review 16 Nov 2026: a failed positions read was "nothing carried"; with the owner's carried NRML lot sold
        // by hand today, all products looked short of ours and the reconciler cut our stops (and alerted SPLIT_PRODUCT)
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);              // 2,600 MIS with its stops resting
        com.autotrade.broker.BrokerOrder carriedSold = new com.autotrade.broker.BrokerOrder(null, "HANDNRML2", KEY, SYMBOL,
                com.autotrade.broker.OrderSide.SELL, com.autotrade.broker.OrderType.LIMIT, 2600, 2600, 90, 90, 0,
                com.autotrade.broker.OrderStatus.FILLED, "COMPLETE", null, Instant.now(), "NRML");
        com.autotrade.broker.DailyCarry carry = new com.autotrade.broker.DailyCarry("TEST");
        com.autotrade.broker.BrokerConnection unreadable = (com.autotrade.broker.BrokerConnection) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(), new Class<?>[] {com.autotrade.broker.BrokerConnection.class},
                        (proxy, m, args) -> {
                            if (m.getName().equals("orders")) {
                                List<com.autotrade.broker.BrokerOrder> book = new java.util.ArrayList<>(gateway.orders());
                                book.add(carriedSold);
                                return book;
                            }
                            if (m.getName().equals("carriedIn")) {        // the positions read times out
                                return carry.get(() -> {
                                    throw new com.autotrade.broker.BrokerException(
                                            com.autotrade.broker.BrokerException.Kind.RETRYABLE, "positions timed out");
                                });
                            }
                            try {
                                return m.invoke(gateway, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        reconciler.check(s.broker(), unreadable);
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*"))
                .hasSize(2).allSatisfy(o -> assertThat(o.status().isTerminal()).as("our stops stay").isFalse());
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'SPLIT_PRODUCT'", Integer.class, s.broker().id())).isZero();
    }

    @Test
    void positionsThatLagAFillNeverCutAStop() throws Exception {
        // Kite's positions can lag its order book: a fresh entry not yet in them is no reason to cut its stop
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        com.autotrade.broker.BrokerConnection lagging = (com.autotrade.broker.BrokerConnection) java.lang.reflect.Proxy
                .newProxyInstance(getClass().getClassLoader(), new Class<?>[] {com.autotrade.broker.BrokerConnection.class},
                        (proxy, m, args) -> {
                            if (m.getName().equals("positions")) {
                                return List.of();
                            }
                            try {
                                return m.invoke(gateway, args);
                            } catch (java.lang.reflect.InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), lagging).differences()).singleElement().asString()
                .contains("ours 2600, broker 0");
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*"))
                .hasSize(2).allSatisfy(o -> assertThat(o.status().isTerminal()).isFalse());
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'SELLS_CUT'", Integer.class, s.broker().id())).isZero();
    }

    @Test
    void aPartialHandSaleReducesTheStopToWhatIsStillHeld() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        brokerFollower().run(s.broker(), s.group(), DAY);              // 1,300 with one stop of 1,300
        sellByHand("HANDP", 1, 90);                                    // 650 sold by hand: 650 still held
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        assertThat(reconciler.check(s.broker(), gateway).matched()).isFalse();
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*"))
                .singleElement().satisfies(o -> {
                    assertThat(o.status().isTerminal()).isFalse();
                    assertThat(o.quantity()).isEqualTo(650L);
                });
        sim.quote(KEY, 72, 1_000_000, 72.05, 1_000_000, 72);         // through the 75 trigger, above the 71.25 limit
        assertThat(sim.netQuantities()).as("the reduced stop sold what was held, no more").containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aFilledEntryIsNotCancelledAsUnseenWhileTheOrderBookCannotBeRead() throws Exception {
        // review 8 Nov 2026: a read that failed counted as "not in the book"; Kite's read timeout is 5 s, so one slow read
        // cancelled a filled entry as never seen and left it at the broker with no position and no stop
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        for (int i = 0; i < 4; i++) {
            sim.failNext("orders", Fault.TIMEOUT);                     // 4 x 1.5 s: the book unreadable for 6 s
        }
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void anEntryCutShortByALostSessionIsStillResumedWhenTheAccountWasKilledMeanwhile() throws Exception {
        // review 8 Nov 2026: the resumed entry ran its checks first (kill switch, and LIVE: signal age, time) and was
        // refused, so its filled order at the broker never became a position and had no stop
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                  // placed, then the first order-book read fails
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        new KillSwitches(dataSource).engageAccount(s.broker(), "drill: killed while logged out", "it");
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        int before = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(sim.orderCount() - before).as("no second entry: only the stop is new").isEqualTo(1);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
    }

    @Test
    void anEntryWhoseCancelWasNotConfirmedIsAdoptedWhenItFillsLater() throws Exception {
        // review 8 Nov 2026: the rest of an entry whose cancel failed filled later and was never booked or protected
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.partialFills(0.5);                                        // 650 of 1,300 fill, the rest rests
        sim.failNext("cancel", Fault.HTTP_500);                       // the timeout's cancel does not go through
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(650L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).contains("ORDER_UNKNOWN");
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);           // the resting rest of the entry fills
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("quantity_open")).isEqualTo(1300L);
            assertThat((Double) p.get("average_entry")).isEqualTo(100.0, org.assertj.core.data.Offset.offset(0.01));
        });
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP") && r.get("status").equals("OPEN"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("ENTRY"))
                .extracting(r -> r.get("status")).containsExactly("FILLED");
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? "
                + "and action = 'LATE_FILL'", Integer.class, s.broker().id())).isEqualTo(1);
        kite.run(s.broker(), s.group(), DAY);                          // booked once
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
    }

    @Test
    void anEntryOfUnknownOutcomeThatShowsUpFilledLaterBecomesAPositionWithItsStop() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.failNext("place", Fault.TIMEOUT);                         // not processed: looked up, not found: unknown
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("RECONCILIATION_REQUIRED_ORDER_UNKNOWN");
        assertThat(jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ?", Integer.class,
                s.broker().id())).isZero();
        // Kite's book shows the order after all, filled
        long intent = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ?", Long.class,
                s.broker().id());
        sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
        gateway.place(new OrderRequest("F" + intent + "E1", 3000047168L, KEY, SYMBOL, "NSE_FO", OrderSide.BUY,
                OrderType.LIMIT, 1300, 100.2, 0, "F" + intent + "E1"));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("OPEN");
            assertThat(p.get("quantity_open")).isEqualTo(1300L);
        });
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED_LATE_FILL");
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("quantity_open")).as("booked once").isEqualTo(1300L);
    }

    @Test
    void aStopWhosePlaceHasAnUnknownOutcomeIsTriedAgainNotAnEmergencyExit() throws Exception {
        // review 8 Nov 2026: any non-session error placing the stop (a 5xx, a timeout, a failed read) sold the whole
        // position at once and killed the account; now only a stop the broker refused does
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.failNext("place", Fault.NONE);
        sim.failNext("place", Fault.HTTP_500);                         // the stop: not processed, outcome unknown
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("status")).isEqualTo("OPEN");
        assertThat(orders(s.broker())).noneMatch(r -> r.get("role").equals("EMERGENCY_EXIT"));
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        int before = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);                          // backed off: nothing placed every turn
        assertThat(sim.orderCount()).isEqualTo(before);
        kite.withProtectBackOff(java.time.Duration.ZERO);
        kite.run(s.broker(), s.group(), DAY);                          // the next try arms it
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP") && r.get("status").equals("OPEN"))
                .extracting(r -> r.get("quantity_requested")).containsExactly(1300L);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
    }

    @Test
    void aStopCheckThatFailsAfterARestartIsTriedAgainNextTurn() throws Exception {
        // review 8 Nov 2026: the account was marked checked before its stops were, so one failed read after a redeploy
        // left the positions without a broker stop for the day
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.close();
        FollowerSimulator restarted = brokerFollower();
        sim.holding(KEY, 2600, 100);
        sim.failNext("orders", Fault.NONE);                            // the stop-fill read
        sim.failNext("orders", Fault.HTTP_500);                        // the stop check's read
        restarted.run(s.broker(), s.group(), DAY);
        restarted.run(s.broker(), s.group(), DAY);
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*")
                && !o.status().isTerminal()).extracting(o -> o.quantity()).containsExactlyInAnyOrder(1755L, 845L);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void everyEmergencyExitGetsItsOwnTagSoALaterOneIsReallySent() throws Exception {
        // review 8 Nov 2026: the emergency exit's tag restarted at X1 on every call, so the second exit attempt's
        // emergency sell "resumed" the first one's refused order and sent nothing
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        for (int i = 0; i < 3; i++) {
            sim.failNext("place", Fault.INPUT_ERROR);                  // the exit, the re-armed stop, the emergency exit
        }
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker()).get("status")).isEqualTo("OPEN");
        jdbc.update("update exec.trade_intent set updated_at = now() - interval '1 minute' where broker_account_id = ? "
                + "and action = 'EXIT'", s.broker().id());
        sim.failNext("place", Fault.INPUT_ERROR);                      // the second exit
        sim.failNext("place", Fault.INPUT_ERROR);                      // its stop; the emergency exit goes through
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("STOP_PLACEMENT_FAILED");
        });
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("EMERGENCY_EXIT"))
                .extracting(r -> r.get("client_tag").toString().replaceAll("^F\\d+", "") + ":" + r.get("status"))
                .containsExactly("X1:REJECTED", "X2:FILLED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aStopReplacedAfterAnAddWaitsForItsCancelsToShow() throws Exception {
        // review 8 Nov 2026: replacing several stops looked each cancel up once; a cancel that showed a read later
        // was STOP_CANCEL_UNCONFIRMED and the whole position was sold as an emergency
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 182000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);                          // 28 lots = 1,820: stops of 1,755 and 65
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP")).hasSize(2);
        decide(s, "09:40:00", SignalDecision.Action.ADD, 100);
        sim.cancelLag(2);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ADD")).isEqualTo("EXECUTED");
        assertThat(orders(s.broker())).noneMatch(r -> r.get("role").equals("EMERGENCY_EXIT"));
        long open = (Long) position(s.broker()).get("quantity_open");
        assertThat(open).isGreaterThan(1820L);
        assertThat(gateway.orders()).filteredOn(o -> o.clientTag() != null && o.clientTag().matches("F\\d+S.*")
                && !o.status().isTerminal()).extracting(o -> o.quantity()).asInstanceOf(
                        org.assertj.core.api.InstanceOfAssertFactories.list(Long.class))
                .satisfies(q -> assertThat(q.stream().mapToLong(Long::longValue).sum()).isEqualTo(open));
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void aDifferenceGoneByTheNextCheckEngagesNothing() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        BrokerReconciler reconciler = new BrokerReconciler(dataSource, costs);
        // the broker stop sold everything, not yet booked (the next turn books it): one check sees ours open, broker flat
        jdbc.update("update exec.position set quantity_open = quantity_open + 65 where broker_account_id = ?", s.broker().id());
        assertThat(reconciler.check(s.broker(), gateway).matched()).isFalse();
        jdbc.update("update exec.position set quantity_open = quantity_open - 65 where broker_account_id = ?", s.broker().id());
        assertThat(reconciler.check(s.broker(), gateway).matched()).isTrue();
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void killSwitchesOfEveryScopeRefuseEntriesNeverExits() throws Exception {
        Setup s = setup(false);
        KillSwitches kills = new KillSwitches(dataSource);
        long id = kills.engage(s.broker().tenantId(), "STRATEGY", null, "opening-drive", null, "drill", "it");
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("REJECTED_KILL_SWITCH");
        assertThat(kills.release(id, s.broker().tenantId(), "it")).isTrue();
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).isNull();
        long instrument = kills.engage(null, "INSTRUMENT", null, null, KEY, "drill", "it");
        assertThat(kills.engaged(s.broker(), "other", KEY)).startsWith("INSTRUMENT");
        kills.release(instrument, null, "it");
        long global = kills.engage(null, "GLOBAL_LIVE", null, null, null, "drill", "it");
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).as("GLOBAL_LIVE covers LIVE accounts only").isNull();
        kills.release(global, null, "it");
    }

    @Test
    void aRestartWithAnEmptyBrokerBookReArmsTheStopsAndTheExitStillGoesOut() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        brokerFollower().run(s.broker(), s.group(), DAY);
        sim.close();
        // a new process: a fresh simulator that holds the position (as BrokerConnections seeds it), but none of the
        // old stops; the old stop rows still say OPEN
        FollowerSimulator restarted = brokerFollower();
        sim.holding(KEY, 2600, 100);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 120);
        restarted.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "EXIT")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("status")).isEqualTo("CLOSED");
        assertThat(orders(s.broker())).filteredOn(r -> r.get("role").equals("STOP"))
                .allSatisfy(r -> assertThat(r.get("status")).isEqualTo("CANCELLED"))
                .hasSize(4);                                             // two stale, two re-armed then taken off
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
    }

    @Test
    void aSessionLostWhileAnEntryWorksKeepsTheIntentAndResumesItByTagAfterTheLogin() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                  // placed, then the first order-book read fails
        FollowerSimulator.DayResult r = kite.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        int before = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(sim.orderCount() - before).as("no second entry: only the stop is new").isEqualTo(1);
    }

    @Test
    void aSessionLostWhileAnUnknownPlaceIsLookedUpIsNeverRejectedAndTheFillIsAdoptedWithItsStopAfterTheLogin()
            throws Exception {
        // review 8 Nov 2026: the gateway rethrew the lookup's SESSION, so the row was written REJECTED although the order
        // had reached Kite (and filled); nothing watched it
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        jdbc.update("update exec.signal_decision set premium_budget = 130000 where copy_group_id = ?", s.group());
        FollowerSimulator kite = brokerFollower();
        // processed, then a 500 (this simulator's 1.5 s TIMEOUT is inside the client's 2 s read timeout)
        sim.failNext("place", Fault.HTTP_500_PROCESSED);
        sim.failNext("orders", Fault.TOKEN_EXPIRED);                   // the token expires as it is looked up by tag
        FollowerSimulator.DayResult r = kite.run(s.broker(), s.group(), DAY);
        assertThat(r.reasons()).containsKey("PENDING_BROKER_SESSION");
        assertThat(jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                s.broker().id())).as("the session loss is noticed").isEqualTo("TOKEN_EXPIRED");
        assertThat(orders(s.broker())).singleElement().satisfies(o -> assertThat(o.get("status")).isEqualTo("UNKNOWN"));
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
        kite.run(s.broker(), s.group(), DAY);                          // still logged out: it waits
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("CREATED");
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", s.broker().id());
        int before = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(intentState(s.broker(), "ENTER")).isEqualTo("EXECUTED");
        assertThat(position(s.broker()).get("quantity_open")).isEqualTo(1300L);
        assertThat(orders(s.broker())).filteredOn(o -> o.get("role").equals("STOP")).singleElement().satisfies(o -> {
            assertThat(o.get("quantity_requested")).isEqualTo(1300L);
            assertThat(o.get("status")).isEqualTo("OPEN");
        });
        assertThat(sim.orderCount() - before).as("no second entry: only the stop is new").isEqualTo(1);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 1300L);
    }

    @Test
    void anInstrumentKillSwitchOfOneTenantDoesNotReachAnother() {
        Setup s = setup(false);
        KillSwitches kills = new KillSwitches(dataSource);
        long other = new AccountStore(dataSource).ensureTenant("someone-else");
        long id = kills.engage(other, "INSTRUMENT", null, null, KEY, "their drill", "it");
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).isNull();
        kills.release(id, other, "it");
        long mine = kills.engage(s.broker().tenantId(), "INSTRUMENT", null, null, KEY, "my drill", "it");
        assertThat(kills.engaged(s.broker(), "opening-drive", KEY)).startsWith("INSTRUMENT");
        kills.release(mine, s.broker().tenantId(), "it");
    }

    // ------------------------------------------------------------------ L6: several accounts of one tenant

    /** Two ZERODHA DRY_RUN accounts of one new tenant on {@code riskFile}, following opening-drive in one group. */
    private record Pair(long group, long session, BrokerAccount a, BrokerAccount b) {
    }

    private Pair pair(String riskFile, double capitalA, double capitalB) {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("pair-" + n);
        long owner = accounts.ensureUser("kc-pair-" + n, "pair");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIG-P" + n, 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "PAIR-" + n, signal);
        long a = accounts.ensureFollowerAccount(tenant, owner, "PA-" + n, BrokerType.ZERODHA, TradeMode.DRY_RUN, capitalA,
                EquityMode.FIXED, DAY, riskFile, 100);
        long b = accounts.ensureFollowerAccount(tenant, owner, "PB-" + n, BrokerType.ZERODHA, TradeMode.DRY_RUN, capitalB,
                EquityMode.FIXED, DAY, riskFile, 100);
        new FanOut(dataSource).subscribe(group, a, List.of("opening-drive"), 1.0);
        new FanOut(dataSource).subscribe(group, b, List.of("opening-drive"), 1.0);
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values (?, 'PAPER_REPLAY', ?, 'it', 'live-set', 'sha256:it', "
                + "'{}'::jsonb, 'it', 'DONE') returning id", Long.class, "SIG-P" + n, DAY);
        return new Pair(group, session, account(a), account(b));
    }

    private void enterDecision(Pair p, double budget, double liquidityLots) {
        new SignalDecisionStore(dataSource).insert(new SignalDecision(p.group(), p.session(), DAY, ist("09:25:00"),
                "opening-drive", 2, "NIFTY", SignalDecision.Action.ENTER, "PE", null, "CONFIRMED", "IT", 3000047168L, KEY,
                SYMBOL, LOT, 100, budget, 500_000, 0, p.group() + ":" + p.session() + ":1", Map.of("strategy_lots", 1.0,
                "intended_lots", 1.0, "liquidity_lots", liquidityLots, "stop_pct", 25.0)));
        new FanOut(dataSource).fanOut(p.group(), DAY);
    }

    private FollowerSimulator follower(String riskFile) {
        FollowerRisk risk = FollowerRisk.load(Path.of(riskFile));
        return new FollowerSimulator(dataSource, costs, risk, new BrokerVenue(dataSource, gateway, risk.orders().fast(),
                (k, u) -> FREEZE, o -> {
                    sim.clock(o::at);
                    sim.quote(KEY, 100, 1_000_000, 100, 1_000_000, 100);
                }), null);
    }

    @Test
    void aDecisionsBookIsSharedAcrossATenantsBrokerAccountsProRataToAllocation() throws Exception {
        brokerFollower();                                                // the simulator and gateway
        Pair p = pair("../config/risk/follower-risk.v4.yaml", 500_000, 250_000);
        enterDecision(p, 500_000, 30);                                   // the book allows 30 lots in all
        follower("../config/risk/follower-risk.v4.yaml").run(p.a(), p.group(), DAY);
        follower("../config/risk/follower-risk.v4.yaml").run(p.b(), p.group(), DAY);
        assertThat(position(p.a()).get("quantity_open")).as("2/3 of 30 lots").isEqualTo(20L * LOT);
        assertThat(position(p.b()).get("quantity_open")).as("1/3 of 30 lots").isEqualTo(10L * LOT);
    }

    @Test
    void combinedLimitsAcrossATenantsBrokerAccountsRefuseTheEntryThatWouldPassThem() throws Exception {
        brokerFollower();
        String lotsFile = "src/test/resources/follower-risk.v900.yaml";
        Pair lots = pair(lotsFile, 500_000, 500_000);
        enterDecision(lots, 130_000, 1000);                               // 20 lots each; the tenant's cap is 25
        follower(lotsFile).run(lots.a(), lots.group(), DAY);
        follower(lotsFile).run(lots.b(), lots.group(), DAY);
        assertThat(position(lots.a()).get("quantity_open")).isEqualTo(20L * LOT);
        assertThat(intentState(lots.b(), "ENTER")).isEqualTo("REJECTED_COMBINED_LOTS");

        String premiumFile = "src/test/resources/follower-risk.v901.yaml";
        Pair premium = pair(premiumFile, 500_000, 500_000);
        enterDecision(premium, 130_000, 1000);                            // 1.3L each; 20 % of 10L = 2L for both
        follower(premiumFile).run(premium.a(), premium.group(), DAY);
        follower(premiumFile).run(premium.b(), premium.group(), DAY);
        assertThat(position(premium.a()).get("quantity_open")).isEqualTo(20L * LOT);
        assertThat(intentState(premium.b(), "ENTER")).isEqualTo("REJECTED_COMBINED_PREMIUM");
    }

    @Test
    void aKilledAccountGivesUpItsShareAndParallelLanesStayWithinTheCombinedCap() throws Exception {
        brokerFollower();
        Pair p = pair("../config/risk/follower-risk.v4.yaml", 500_000, 250_000);
        new KillSwitches(dataSource).engageAccount(p.b(), "drill", "it");
        enterDecision(p, 500_000, 30);
        follower("../config/risk/follower-risk.v4.yaml").run(p.a(), p.group(), DAY);
        assertThat(position(p.a()).get("quantity_open")).as("all 30 lots: B cannot take its share").isEqualTo(30L * LOT);

        String lotsFile = "src/test/resources/follower-risk.v900.yaml";
        Pair q = pair(lotsFile, 500_000, 500_000);
        enterDecision(q, 130_000, 1000);                                  // 20 lots each, cap 25: one of them only
        FollowerSimulator a = follower(lotsFile), b = follower(lotsFile);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        var fa = pool.submit(() -> a.run(q.a(), q.group(), DAY));
        var fb = pool.submit(() -> b.run(q.b(), q.group(), DAY));
        fa.get();
        fb.get();
        pool.shutdown();
        assertThat(jdbc.queryForObject("select coalesce(sum(quantity_open), 0) from exec.position where broker_account_id in "
                + "(?, ?)", Long.class, q.a().id(), q.b().id())).isEqualTo(20L * LOT);
    }

    // ------------------------------------------------------------------ G1 / G2 (9 Dec 2026): the LIVE stop watch

    private static int audits(BrokerAccount a, String action) {
        return jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = ?",
                Integer.class, a.id(), action);
    }

    private static List<String> workingStopTags(BrokerAccount a) {
        return workingStops(a).stream().map(r -> (String) r.get("client_tag")).toList();
    }

    /** G1/G2 at 10:00 on DAY (market hours), with G1's grace and the waits given. */
    private FollowerSimulator watched(java.time.Duration grace, java.time.Duration gapAfter, java.time.Duration alertAfter)
            throws Exception {
        return brokerFollower().withStopWatch(grace, gapAfter, alertAfter, () -> ist("10:00:00"));
    }

    private static long workingStopQuantity(BrokerAccount a) {
        return workingStops(a).stream().mapToLong(r -> ((Number) r.get("quantity_requested")).longValue()).sum();
    }

    @Test
    void aStopCancelledAtTheBrokerAfterItWasArmedIsPlacedAgainAndAlerted() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, STOP_GAP, STOP_GAP)
                .withProtectBackOff(java.time.Duration.ZERO);
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);                          // the day's stops confirmed: checked once, before G1
        List<String> first = workingStopTags(s.broker());
        assertThat(first).hasSize(2);                                  // 2600 = 1755 + 845 (freeze quantity)
        assertThat(audits(s.broker(), "STOP_ENDED")).isZero();

        // the broker's RMS (or a person in Kite) cancels both slices after they were accepted
        first.forEach(gateway::cancel);
        kite.run(s.broker(), s.group(), DAY);
        List<Map<String, Object>> now = workingStops(s.broker());
        assertThat(now).extracting(r -> (String) r.get("client_tag")).doesNotContainAnyElementsOf(first);
        assertThat(workingStopQuantity(s.broker())).isEqualTo(2600L);
        assertThat(now).allSatisfy(r -> assertThat(((Number) r.get("trigger_price")).doubleValue()).isEqualTo(75.0));
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 2600L);
        assertThat(position(s.broker())).containsEntry("status", "OPEN").containsEntry("quantity_open", 2600L);
        assertThat(audits(s.broker(), "STOP_ENDED")).as("one alert for the position's two slices").isEqualTo(1);
        assertThat(jdbc.queryForObject("select detail ->> 'unprotected_quantity' from exec.audit_log where "
                + "broker_account_id = ? and action = 'STOP_ENDED'", String.class, s.broker().id())).isEqualTo("2600");
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();

        // a quiet turn: nothing ended, nothing sent
        int orders = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount()).isEqualTo(orders);
        assertThat(audits(s.broker(), "STOP_ENDED")).isEqualTo(1);

        // it keeps happening: the third time the account's entries stop, and the stop is still placed again
        workingStopTags(s.broker()).forEach(gateway::cancel);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
        workingStopTags(s.broker()).forEach(gateway::cancel);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(audits(s.broker(), "STOP_ENDED")).isEqualTo(3);
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).contains("STOP_KEEPS_ENDING");
        assertThat(workingStopQuantity(s.broker())).isEqualTo(2600L);
    }

    @Test
    void aCancelledStopWaitsItsGraceAndALaterEndItsBackOff() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(FollowerSimulator.STOP_REARM_GRACE, STOP_GAP, STOP_GAP);
        kite.run(s.broker(), s.group(), DAY);
        workingStopTags(s.broker()).forEach(gateway::cancel);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(workingStops(s.broker())).as("the grace: a person selling by hand gets the time to").isEmpty();
        assertThat(jdbc.queryForObject("select detail ->> 'action' from exec.audit_log where broker_account_id = ? "
                + "and action = 'STOP_ENDED'", String.class, s.broker().id())).contains("in 15 s");
        kite.run(s.broker(), s.group(), DAY);
        assertThat(workingStops(s.broker())).isEmpty();
        assertThat(audits(s.broker(), "STOP_ENDED")).as("alerted once, not every turn of the grace").isEqualTo(1);

        kite.withProtectBackOff(java.time.Duration.ZERO);               // the grace ran out
        kite.run(s.broker(), s.group(), DAY);
        assertThat(workingStopQuantity(s.broker())).isEqualTo(2600L);

        // a second end the same day waits the back-off (a stop the exchange keeps rejecting is not placed every turn)
        kite.withProtectBackOff(FollowerSimulator.PROTECT_BACK_OFF);
        workingStopTags(s.broker()).forEach(gateway::cancel);
        int orders = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount()).isEqualTo(orders);
        assertThat(jdbc.queryForObject("select detail ->> 'action' from exec.audit_log where broker_account_id = ? "
                + "and action = 'STOP_ENDED' order by id desc limit 1", String.class, s.broker().id())).contains("in 30 s");
    }

    @Test
    void ourOwnSlowStopCancelIsNotAnEndedStopAndTheRestIsProtected() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, STOP_GAP, STOP_GAP);
        kite.run(s.broker(), s.group(), DAY);
        // the strategy exits; the broker does the stop's cancel but answers 500: the exit is not confirmed this turn
        sim.failNext("cancel", Fault.HTTP_500_PROCESSED);
        decide(s, "10:00:00", SignalDecision.Action.EXIT, 90);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).containsEntry("status", "OPEN");
        kite.run(s.broker(), s.group(), DAY);
        Map<String, Object> p = position(s.broker());
        assertThat(audits(s.broker(), "STOP_ENDED")).as("our own cancel, not the broker's").isZero();
        assertThat(audits(s.broker(), "KILL_ACCOUNT")).isZero();
        if ("OPEN".equals(p.get("status"))) {
            assertThat(workingStopQuantity(s.broker())).as("while the exit waits to try again, its stop is back")
                    .isEqualTo(((Number) p.get("quantity_open")).longValue());
        }
        assertThat(sim.netQuantities().get("NIFTY26O2023100PE")).as("never short")
                .isEqualTo(((Number) p.get("quantity_open")).longValue());
    }

    @Test
    void aStopThatTriggeredAndRestsUnderItsLimitIsChasedAtTheBid() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, java.time.Duration.ofHours(1), java.time.Duration.ofHours(2));
        kite.run(s.broker(), s.group(), DAY);
        assertThat(stopRawStatuses(s.broker())).containsOnly("TRIGGER PENDING");
        // a fast fall: the last trade 70 is through the 75 trigger, the bid 60 is under the 71.25 limit: the stop-limit
        // triggers and rests unfilled
        sim.quote(KEY, 60.0, 1_000_000, 60.5, 1_000_000, 70.0);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(stopRawStatuses(s.broker())).as("triggered, resting as a limit").containsOnly("OPEN");
        assertThat(position(s.broker())).as("not before it has rested STOP_GAP_AFTER").containsEntry("status", "OPEN");
        assertThat(audits(s.broker(), "STOP_GAPPED")).isZero();

        kite.withStopWatch(java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ofHours(2),
                () -> ist("10:00:00"));
        bookOverride.set(new double[] {60.0, 1_000_000, 60.5, 1_000_000, 60.0});
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("STOP_GAPPED");
            assertThat((Double) p.get("realised_gross")).isEqualTo(-40.0 * 2600);
        });
        assertThat(audits(s.broker(), "STOP_GAPPED")).isEqualTo(1);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
        assertThat(workingStops(s.broker())).isEmpty();
        assertThat(new KillSwitches(dataSource).engaged(s.broker(), "opening-drive", KEY)).isNull();
    }

    @Test
    void aGapChaseThatDoesNotCloseIsChasedAgain() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ofHours(2))
                .withProtectBackOff(java.time.Duration.ZERO);
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 60.0, 1_000_000, 60.5, 1_000_000, 70.0);         // triggered, the bid under the limit
        sim.failNext("place", Fault.INPUT_ERROR);                      // the first chase's sell is refused
        kite.run(s.broker(), s.group(), DAY);
        assertThat(audits(s.broker(), "STOP_GAPPED")).isEqualTo(1);
        assertThat(position(s.broker())).containsEntry("status", "OPEN");
        assertThat(jdbc.queryForObject("select detail ->> 'closed' from exec.audit_log where broker_account_id = ? "
                + "and action = 'STOP_GAPPED'", String.class, s.broker().id())).isEqualTo("false");
        for (int turn = 0; turn < 4 && "OPEN".equals(position(s.broker()).get("status")); turn++) {
            sim.quote(KEY, 60.0, 1_000_000, 60.5, 1_000_000, 60.0);
            kite.run(s.broker(), s.group(), DAY);
        }
        assertThat(position(s.broker())).containsEntry("status", "CLOSED").containsEntry("quantity_open", 0L);
        assertThat(sim.netQuantities()).containsEntry("NIFTY26O2023100PE", 0L);
        assertThat(audits(s.broker(), "STOP_GAPPED")).isGreaterThan(1);
    }

    @Test
    void aTriggeredStopWithNoBidIsNotChasedAndIsAlertedOnce() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ZERO);
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 0, 0, 60.5, 1_000_000, 70.0);                    // triggered; no bid at all
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(position(s.broker())).containsEntry("status", "OPEN").containsEntry("quantity_open", 2600L);
        assertThat(audits(s.broker(), "STOP_GAPPED")).isZero();
        assertThat(audits(s.broker(), "STOP_TRIGGERED_UNFILLED")).as("per stop slice, once").isEqualTo(2);
        assertThat(audits(s.broker(), "STOP_ENDED")).isZero();
    }

    @Test
    void aStopShownOpenIsNotChasedWhileTheLastTradeIsOverItsTrigger() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = watched(java.time.Duration.ZERO, java.time.Duration.ZERO, java.time.Duration.ofHours(2));
        kite.run(s.broker(), s.group(), DAY);
        sim.quote(KEY, 60.0, 1_000_000, 60.5, 1_000_000, 70.0);         // triggered
        bookOverride.set(null);
        sim.quote(KEY, 60.0, 1_000_000, 85.0, 1_000_000, 80.0);         // a wide book, the last trade back over 75
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);
        assertThat(audits(s.broker(), "STOP_GAPPED")).as("a wide spread alone never sells").isZero();
        assertThat(position(s.broker())).containsEntry("status", "OPEN");
    }

    @Test
    void afterTheCloseAnEndedStopIsNotPlacedAgain() throws Exception {
        Setup s = setup(false);
        decide(s, "09:25:00", SignalDecision.Action.ENTER, 100);
        FollowerSimulator kite = brokerFollower().withStopWatch(java.time.Duration.ZERO, STOP_GAP, STOP_GAP,
                () -> ist("15:35:00"));
        kite.run(s.broker(), s.group(), DAY);
        kite.run(s.broker(), s.group(), DAY);
        workingStopTags(s.broker()).forEach(gateway::cancel);           // the exchange ends the day's orders
        int orders = sim.orderCount();
        kite.run(s.broker(), s.group(), DAY);
        assertThat(sim.orderCount()).isEqualTo(orders);
        assertThat(audits(s.broker(), "STOP_ENDED")).isZero();
    }

    private static final java.time.Duration STOP_GAP = java.time.Duration.ofHours(1);

    private static List<String> stopRawStatuses(BrokerAccount a) {
        return jdbc.queryForList("select raw_status from exec.order_execution where broker_account_id = ? and role = 'STOP' "
                + "and status not in ('CANCELLED', 'REJECTED')", String.class, a.id());
    }
}
