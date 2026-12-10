package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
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
import com.autotrade.broker.Quote;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.autotrade.zerodha.KiteSimulator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The trader's BUY CE / BUY PE / EXIT (user, 9 Nov 2026) through the existing order path: the best ATM is the tightest
 * spread of the three strikes around spot; a PAPER follower buys and exits through the execution worker; a LIVE Kite
 * follower (a local simulator standing for api.kite.trade) sends the entry and its 25 % stop and sells on EXIT; an
 * entry that filled in part is the position EXIT sells, never more; a broker reject leaves nothing open; a kill switch
 * blocks the buy before and after it is written; EXIT before the buy ran cancels it; followers never copy it; a risk
 * file without manual in its LIVE list refuses it; buys only in trading hours.
 */
@Testcontainers(disabledWithoutDocker = true)
class ManualOrdersIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate DAY = LocalDate.now(IST);
    private static final String V3 = "../config/risk/follower-risk.v3.yaml";
    private static final String V7 = "../config/risk/follower-risk.v7.yaml";
    private static final String V8 = "../config/risk/follower-risk.v8.yaml";
    private static final String V13 = "../config/risk/follower-risk.v13.yaml";
    private static final String V29 = "../config/risk/follower-risk.v29.yaml";
    private static final BrokerRules RULES = BrokerRules.load(Path.of("..", "config", "brokers", "broker-rules.v1.yaml"));
    private static final int LOT = 65;
    private static final double[] STRIKES = {23050, 23100, 23150, 23200, 23250};
    private static final double SPOT = 23140;          // ATM 23150; 23100 and 23200 either side

    /**
     * The checks' clock: now while that is a trading minute, else 10:00 today (the LIVE entry cut-off is 15:10 IST and
     * manual buys start 09:15).
     */
    private static final Clock MORNING = morning();

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static CostModel costs;
    private static int seq;

    private KiteSimulator kite;
    private final AtomicReference<Optional<BrokerSessions.Access>> session = new AtomicReference<>();

    private static Clock morning() {
        ZonedDateTime now = ZonedDateTime.now(IST);
        Instant at = !now.toLocalTime().isBefore(LocalTime.of(9, 16)) && now.toLocalTime().isBefore(LocalTime.of(15, 9))
                ? now.toInstant() : now.toLocalDate().atTime(10, 0).atZone(IST).toInstant();
        return Clock.fixed(at, IST);
    }

    private static String key(double strike, String side) {
        return "NSE_FO|" + (47000 + (int) (strike - 23000) / 50 * 2 + (side.equals("CE") ? 0 : 1));
    }

    private static long token(double strike, String side) {
        return InstrumentKeys.token(key(strike, side));
    }

    private static String symbol(double strike, String side) {
        return "NIFTY " + (int) strike + " " + side;
    }

    private static String kiteSymbol(double strike, String side) {
        return "NIFTY26X03" + (int) strike + side;
    }

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(TIMESCALE);
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        // 16 (10 Dec 2026): the "*" worker loops serve every account the earlier tests left; 8 ran dry once the index-line
        // tests added theirs
        config.setMaximumPoolSize(16);
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs", "india-index-options-costs.v2.yaml")));
        long snapshot = jdbc.queryForObject("insert into ref.instrument_snapshot (snapshot_date, source, file_sha256, "
                + "instruments) values (?, 'UPSTOX:NSE-live.json.gz', 'manual-it', 10) returning id", Long.class, DAY);
        for (double strike : STRIKES) {
            for (String side : List.of("CE", "PE")) {
                jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, "
                        + "type, underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) "
                        + "values (?, ?, ?, 'NSE_FO', 'NSE', ?, 'NIFTY', ?, ?, ?, ?, 0.05, 1755, true)", snapshot,
                        key(strike, side), key(strike, side).substring(7), side, symbol(strike, side), DAY.plusDays(2),
                        strike, LOT);
            }
        }
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    @BeforeEach
    void market() throws Exception {
        jdbc.update("delete from md.index_tick");
        jdbc.update("delete from md.option_tick");
        Instant now = MORNING.instant();
        spot(now.minusSeconds(2), SPOT);
        // 23100: the tightest (0.1 %), 23150 (ATM): 0.5 %, 23200: 1.6 %; 23050 and 23250 are outside the three
        quote(23050, "CE", now.minusSeconds(3), 120.00, 120.05);
        quote(23100, "CE", now.minusSeconds(3), 100.00, 100.10);
        quote(23150, "CE", now.minusSeconds(3), 80.00, 80.40);
        quote(23200, "CE", now.minusSeconds(3), 61.00, 62.00);
        quote(23250, "CE", now.minusSeconds(3), 45.00, 45.05);
        for (double strike : STRIKES) {
            quote(strike, "PE", now.minusSeconds(3), 70.00, 70.20);
        }
        kite = new KiteSimulator(0, "real-key", "real-secret", 1_500);
        for (double strike : STRIKES) {
            for (String side : List.of("CE", "PE")) {
                kite.list(new KiteSimulator.Listing(Long.parseLong(key(strike, side).substring(7)), "NFO",
                        kiteSymbol(strike, side), "NIFTY", DAY.plusDays(2).toString(), strike, side, LOT, 0.05));
                kite.depth(key(strike, side), List.of(new Quote.Level(99.9, 65_000)),
                        List.of(new Quote.Level(100.0, 65_000)), 99.95);
            }
        }
        kite.funds(800_000);
        session.set(Optional.of(new BrokerSessions.Access("real-key", "day-token")));
    }

    @AfterEach
    void close() {
        kite.close();
    }

    private static void spot(Instant at, double price) {
        jdbc.update("insert into md.index_tick (manifest_id, session_date, underlying, recv_ts, src_seq, price) values "
                + "(1, ?, 'NIFTY', ?, 1, ?)", DAY, Timestamp.from(at), price);
    }

    private static void quote(double strike, String side, Instant at, double bid, double ask) {
        jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, "
                + "symbol, expiry, strike, option_type, lot_size, ltp, bid_px, bid_qty, bid_orders, ask_px, ask_qty, "
                + "ask_orders, analytics_complete, depth_complete) values (1, ?, 'NIFTY', ?, 1, ?, ?, ?, ?, ?, ?, ?, "
                + "array[?]::float8[], '{6500}', '{3}', array[?]::float8[], '{6500}', '{3}', false, true)", DAY,
                Timestamp.from(at), token(strike, side), symbol(strike, side), DAY.plusDays(2), strike, side, LOT,
                (bid + ask) / 2, bid, ask);
    }

    // ------------------------------------------------------------------------------------------------- accounts

    private record Setup(long tenant, long group, BrokerAccount account) {
    }

    /** A copy group and one follower of it ({@code broker} PAPER or ZERODHA, LIVE when {@code mode} is). */
    private Setup setup(BrokerType broker, TradeMode mode, String riskFile) {
        int n = ++seq;
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("manual-" + n);
        long owner = accounts.ensureUser("kc-manual-" + n, "owner " + n);
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIG-M" + n, 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "MANUAL-" + n, signal);
        long id = accounts.ensureFollowerAccount(tenant, owner, "MAN-" + n, broker,
                mode == TradeMode.LIVE ? TradeMode.DRY_RUN : mode, 200_000, EquityMode.FIXED, DAY, riskFile,
                mode == TradeMode.LIVE ? 0 : 100);
        if (mode == TradeMode.LIVE) {
            long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, name, "
                    + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', ?, 'file:kite-key', 'file:kite-secret') "
                    + "returning id", Long.class, tenant, "kite-app-m" + n);
            jdbc.update("update acct.broker_account set credential_profile_id = ?, trade_mode = 'LIVE', "
                    + "live_trading_enabled = true where id = ?", profile, id);
        }
        new FanOut(dataSource).subscribe(group, id, List.of("ma-cross"), 1.0);
        return new Setup(tenant, group, accounts.byId(id).orElseThrow());
    }

    private ManualOrders manual() {
        return new ManualOrders(dataSource).withClock(MORNING);
    }

    /** The contract the trader confirms (the best ATM now). */
    private String best(String side) {
        return manual().pick("NIFTY", side, DAY).chosen().symbol();
    }

    private BrokerConnections registry() {
        return new BrokerConnections(dataSource, 1e9,
                List.of(new ZerodhaDryRunAdapter(dataSource, 1e9, a -> session.get(), kite.baseUri())));
    }

    /** The account's follower over its LIVE Kite route, with the waits shortened. */
    private FollowerSimulator follower(BrokerConnections registry, BrokerAccount account) {
        FollowerRisk risk = FollowerRisk.load(Path.of(account.riskFile()));
        BrokerConnections.Route route = registry.route(account, risk);
        assertThat(route.venue()).as(route.description()).isNotNull();
        BrokerVenue venue = new BrokerVenue(dataSource, route.connection(), risk.orders().fast(), (k, u) -> 1755L, o -> { });
        // main 16 Nov 2026: no LIVE entry without the broker's trading-day rules (ZERODHA's last LIVE entry 15:10)
        return new FollowerSimulator(dataSource, costs, risk, venue, null).withBrokerRules(RULES).withClock(MORNING);
    }

    private static String intentState(long intent) {
        return jdbc.queryForObject("select state || coalesce('_' || reject_code, '') from exec.trade_intent where id = ?",
                String.class, intent);
    }

    private static Map<String, Object> position(BrokerAccount a) {
        return jdbc.queryForMap("select id, strategy_id, symbol, quantity_open, status, exit_reason from exec.position "
                + "where broker_account_id = ? order by id desc limit 1", a.id());
    }

    private static long positions(BrokerAccount a) {
        return jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ?", Long.class, a.id());
    }

    // ------------------------------------------------------------------------------------------------- tests

    @Test
    void theBestAtmIsTheTightestSpreadOfTheThreeStrikesAroundSpot() {
        ManualOrders.Pick pick = manual().pick("NIFTY", "CE", DAY);
        assertThat(pick.candidates()).extracting(ManualOrders.Candidate::strike).containsExactly(23100.0, 23150.0, 23200.0);
        assertThat(pick.chosen().symbol()).as("0.1 % beats the ATM's 0.5 %").isEqualTo("NIFTY 23100 CE");
        assertThat(pick.chosen().lotSize()).isEqualTo(LOT);
        assertThat(pick.instrumentKey()).isEqualTo(key(23100, "CE"));

        jdbc.update("update md.option_tick set recv_ts = recv_ts - interval '2 minutes' where strike = 23100 "
                + "and option_type = 'CE'");                                                  // its newest is 2 min old
        ManualOrders.Pick withoutStale = manual().pick("NIFTY", "CE", DAY);
        assertThat(withoutStale.chosen().symbol()).as("then the ATM's 0.5 % beats 1.6 %").isEqualTo("NIFTY 23150 CE");
        assertThat(withoutStale.candidates().getFirst().refusal()).startsWith("last quote");
        assertThat(withoutStale.candidates().get(2).refusal()).isNull();

        quote(23150, "CE", MORNING.instant().minusSeconds(1), 70.00, 80.00);                    // 13 % wide
        quote(23200, "CE", MORNING.instant().minusSeconds(1), 55.00, 0);                        // no ask
        assertThatThrownBy(() -> manual().pick("NIFTY", "CE", DAY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("can be bought now").hasMessageContaining("spread 13.3 %")
                .hasMessageContaining("no two-sided quote");

        jdbc.update("delete from md.index_tick");
        spot(MORNING.instant().minusSeconds(300), SPOT);
        assertThatThrownBy(() -> manual().pick("NIFTY", "PE", DAY)).hasMessageContaining("spot in the last 60 s");   // "market is closed" or "feed is not running" by the clock
    }

    @Test
    void aPaperBuyRunsThroughTheWorkerAndExitSellsItAndNoFollowerCopiesIt() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        // another follower of the same group, even subscribed to "manual", never gets the trader's order
        AccountStore accounts = new AccountStore(dataSource);
        long other = accounts.ensureFollowerAccount(s.tenant(), s.account().appUserId(), "OTHER-" + seq, BrokerType.PAPER,
                TradeMode.PAPER, 200_000, EquityMode.FIXED, DAY, V3, 100);
        new FanOut(dataSource).subscribe(s.group(), other, List.of("ma-cross", ManualOrders.STRATEGY), 1.0);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-manual", costs, none, 1e9)
                .manualClock(MORNING)) {
            ManualOrders.Placed placed = loop.manualBuy(s.account().id(), "nifty", "pe", best("PE"), "kc-trader", DAY);
            assertThat(placed.quantity()).isEqualTo(LOT);
            assertThat(placed.mode()).isEqualTo("PAPER");
            loop.tick(DAY, 20_000);
            assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
            assertThat(position(s.account())).satisfies(p -> {
                assertThat(p.get("strategy_id")).isEqualTo("manual");
                assertThat(p.get("symbol")).isEqualTo(placed.pick().chosen().symbol());
                assertThat(p.get("quantity_open")).isEqualTo((long) LOT);
                assertThat(p.get("status")).isEqualTo("OPEN");
            });
            assertThatThrownBy(() -> loop.manualBuy(s.account().id(), "NIFTY", "CE", best("CE"), "kc-trader", DAY))
                    .hasMessageContaining("already holds manual");
            // a contract the account holds is never bought again (it would share the position's token)
            ManualOrders.Pick again = loop.manualQuote(s.account().id(), "NIFTY", "PE", DAY);
            assertThat(again.candidates()).filteredOn(c -> c.symbol().equals(placed.pick().chosen().symbol()))
                    .singleElement().satisfies(c -> assertThat(c.refusal()).isEqualTo("held by this account's manual"));
            assertThat(again.chosen().symbol()).isNotEqualTo(placed.pick().chosen().symbol());

            assertThat(loop.manualExit(s.account().id(), "NIFTY", "kc-trader", DAY)).isNotEmpty();
            assertThat(position(s.account())).satisfies(p -> {
                assertThat(p.get("status")).isEqualTo("CLOSED");
                assertThat(p.get("exit_reason")).isEqualTo("TRADER_EXIT");
            });
            assertThat(loop.manualExit(s.account().id(), "NIFTY", "kc-trader", DAY))
                    .containsExactly("no manual NIFTY position or buy to exit");
        }
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                other)).as("followers never copy a manual order").isZero();
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_batch b join exec.signal_decision d on d.id = "
                + "b.signal_decision_id where d.copy_group_id = ? and b.source = 'SIGNAL'", Long.class, s.group())).isZero();
        assertThat(jdbc.queryForList("select action from exec.audit_log where broker_account_id = ? order by id",
                String.class, s.account().id())).contains("MANUAL_BUY", "POSITION_EXIT");
    }

    @Test
    void exitBeforeTheBuyRanCancelsItAndNothingIsSent() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-cancel", costs, none, 1e9)
                .manualClock(MORNING)) {
            ManualOrders.Placed placed = loop.manualBuy(s.account().id(), "NIFTY", "CE", "NIFTY 23100 CE", "kc-trader", DAY);
            assertThat(loop.manualExit(s.account().id(), null, "kc-trader", DAY))
                    .containsExactly("NIFTY 23100 CE: buy cancelled before it was sent");
            loop.tick(DAY, 20_000);
            assertThat(intentState(placed.intentId())).isEqualTo("CANCELLED_MANUAL_EXIT");
        }
        assertThat(positions(s.account())).isZero();
        assertThat(jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = ?", Long.class,
                s.account().id())).isZero();
    }

    @Test
    void exitNeverCancelsABuyWhoseOrderIsAlreadyAtTheBroker() throws Exception {
        // review 9 Nov 2026: an intent stays CREATED while its order waits at the broker (a session lost mid-entry)
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-at-broker", costs, none, 1e9)
                .manualClock(MORNING)) {
            ManualOrders.Placed placed = loop.manualBuy(s.account().id(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
            jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                    + "client_tag, attempt_no, order_side, order_type, quantity_requested, status) values (?, ?, ?, 'PAPER', "
                    + "'ENTRY', 'it-entry-1', 1, 'BUY', 'LIMIT', 65, 'SUBMITTED')", s.tenant(), placed.intentId(),
                    s.account().id());
            assertThat(loop.manualExit(s.account().id(), "NIFTY", "kc-trader", DAY)).singleElement()
                    .satisfies(line -> assertThat(line).contains("at the broker and its outcome is not known yet"));
            assertThat(intentState(placed.intentId())).as("left for its turn to resume").isEqualTo("CREATED");
        }
    }

    @Test
    void twoBuysAtTheSameMomentWriteOne() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        String symbol = best("CE");
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            List<java.util.concurrent.Future<String>> calls = new java.util.ArrayList<>();
            for (int i = 0; i < 2; i++) {
                calls.add(pool.submit(() -> {
                    go.await();
                    try {
                        manual().buy(s.account(), s.group(), "NIFTY", "CE", symbol, "kc-tab", DAY);
                        return "BOUGHT";
                    } catch (IllegalArgumentException e) {
                        return e.getMessage();
                    }
                }));
            }
            go.countDown();
            List<String> outcomes = new java.util.ArrayList<>();
            for (java.util.concurrent.Future<String> call : calls) {
                outcomes.add(call.get(30, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertThat(outcomes).containsOnlyOnce("BOUGHT");
            assertThat(outcomes).anySatisfy(o -> assertThat(o).contains("still working"));
        } finally {
            pool.shutdownNow();
        }
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                s.account().id())).isEqualTo(1L);
    }

    @Test
    void theConfirmedContractMustStillBeTheBestAtm() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "CE", null, "kc", DAY))
                .hasMessageContaining("confirm the contract");
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "CE", "NIFTY 23150 CE", "kc", DAY))
                .hasMessageContaining("the best contract is now NIFTY 23100 CE");
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                s.account().id())).isZero();
    }

    /** The one-click choice (user 1 Dec 2026): ATM +- 2 priced by Black-Scholes, the delta nearest 0.55, lots by risk. */
    @Test
    void theAutomaticChoiceTakesTheDeltaNearestTheTargetAndSizesByRisk() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(auto.pick().candidates()).extracting(ManualOrders.Candidate::strike)
                .containsExactly(23050.0, 23100.0, 23150.0, 23200.0, 23250.0);
        assertThat(auto.greeks().values()).as("every strike has a price, so an IV and a delta")
                .allSatisfy(g -> assertThat(g.delta()).isBetween(0.0, 1.0));
        double chosenGap = ManualOrders.deltaGap(auto.chosenGreeks().delta());
        assertThat(auto.greeks().values()).allSatisfy(g -> assertThat(ManualOrders.deltaGap(g.delta()))
                .isGreaterThanOrEqualTo(chosenGap));
        assertThat(auto.greeks().values()).extracting(ManualOrders.Greeks::delta).as("ITM above OTM").isSortedAccordingTo(
                java.util.Comparator.reverseOrder());
        // ₹2 L at 2 % = ₹4,000 at the 25 % stop
        ManualOrders.Candidate c = auto.pick().chosen();
        double lotCost = c.ask() * LOT;
        assertThat(auto.riskBudget()).isEqualTo(4_000);
        assertThat(auto.lots()).isEqualTo(ManualOrders.lots(lotCost, auto.riskPerLot(), 4_000, 200_000, 6_500, LOT))
                .isPositive();
        assertThat(auto.lots() * auto.riskPerLot()).isLessThanOrEqualTo(4_000);

        String symbol = c.symbol();
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", symbol, 9, "kc", DAY);
        assertThat(placed.quantity()).as("never more than the choice allows").isEqualTo(auto.lots() * LOT);
        assertThat(jdbc.queryForObject("select reason from exec.signal_decision where id = ?", String.class,
                placed.decisionId())).startsWith("manual BUY CE (auto: delta");
    }

    /**
     * User 10 Dec 2026 ("Manual trading should allow me to enter or select number of lots"): the trader's own lots are
     * quoted and bought as asked, over the automatic size, with the risk budget said as a warning, not a cut.
     */
    @Test
    void theTradersOwnLotsAreQuotedAndBoughtAsAsked() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(auto.ownLots()).isFalse();
        assertThat(auto.autoLots()).isEqualTo(auto.lots());
        int want = auto.lots() + 2;
        ManualOrders.AutoPick own = manual().autoPick(s.account(), "NIFTY", "CE", DAY, null, want);
        assertThat(own.ownLots()).isTrue();
        assertThat(own.lots()).as("as asked, not the automatic %d", auto.lots()).isEqualTo(want);
        assertThat(own.autoLots()).isEqualTo(auto.lots());
        assertThat(own.sizing()).startsWith("your " + want + " lot(s)");
        assertThat(own.warnings()).as("over the 2 % budget: said, not cut").anySatisfy(w -> assertThat(w)
                .contains(want + " lot(s) lose about").contains("the automatic size of " + auto.lots() + " lot(s) keeps to"));

        ManualOrders.AutoPick one = manual().autoPick(s.account(), "NIFTY", "CE", DAY, null, 1);
        assertThat(one.lots()).isEqualTo(1);
        assertThat(one.warnings()).as("one lot is within the budget").isEmpty();

        assertThatThrownBy(() -> manual().autoPick(s.account(), "NIFTY", "CE", DAY, null, 0))
                .hasMessageContaining("lots: 1 or more");

        // user 10 Dec 2026: "maximum lots should be on the capital": no fixed 10; more than the capital pays for is cut
        double lotCost = own.pick().chosen().ask() * own.pick().chosen().lotSize();
        assertThat(own.maxLots()).isEqualTo((int) Math.floor(own.capital() / lotCost)).isGreaterThan(10);
        ManualOrders.AutoPick eleven = manual().autoPick(s.account(), "NIFTY", "CE", DAY, null, 11);
        assertThat(eleven.lots()).as("11 lots, over the old fixed 10").isEqualTo(11);
        ManualOrders.AutoPick huge = manual().autoPick(s.account(), "NIFTY", "CE", DAY, null, own.maxLots() + 5);
        assertThat(huge.lots()).isEqualTo(own.maxLots());
        assertThat(huge.sizing()).contains("cut to " + own.maxLots()).contains("the account's capital");

        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE",
                own.pick().chosen().symbol(), want, "kc", DAY, null, true);
        assertThat(placed.quantity()).as("the trader's lots, not cut to the automatic size").isEqualTo((long) want * LOT);
        assertThat(jdbc.queryForObject("select reason from exec.signal_decision where id = ?", String.class,
                placed.decisionId())).contains(want + " lot(s), the trader's");
    }

    /** The most lots a trader's own size can buy (user 10 Dec 2026): what the capital pays for, no fixed ceiling. */
    @Test
    void theTradersOwnLotsStayWithinTheCapital() {
        assertThat(ManualOrders.capitalLots(10_000, 1_000_000)).isEqualTo(100);
        assertThat(ManualOrders.capitalLots(10_000, 50_000)).isEqualTo(5);
        assertThat(ManualOrders.capitalLots(10_000, 9_999)).isZero();
        assertThat(ManualOrders.capitalLots(10_000, Double.POSITIVE_INFINITY)).isEqualTo(Integer.MAX_VALUE);
    }

    /**
     * Review 2 Dec 2026: the one-click buy's lots are "up to": an account whose stop-risk room (v14: its daily loss limit)
     * holds one lot of the choice's two gets one lot, not a rejection.
     */
    @Test
    void anAutomaticBuyIsCutToTheStopRiskRoomNotRefused() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(auto.lots()).as("₹2 L at 2 %: two lots of the choice").isGreaterThanOrEqualTo(2);
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", 1.5 * auto.riskPerLot(),
                s.account().id());
        // this account's turn only (a worker loop serves every account the earlier tests left, their simulators closed)
        assertThat(manual().autoPick(s.account(), "NIFTY", "CE", DAY).lots())
                .as("user 9 Dec 2026: the quote already says what the stop-risk room allows").isEqualTo(1);
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                auto.lots(), "kc-trader", DAY);
        assertThat(placed.quantity()).isEqualTo((long) LOT);
        new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(s.account().riskFile())), 1e9)
                .withBrokerRules(RULES).withClock(MORNING).run(s.account(), s.group(), DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        assertThat(position(s.account()).get("quantity_open")).as("cut to the one lot that fits").isEqualTo((long) LOT);
    }

    /**
     * User 9 Dec 2026 (myzerodha: 18 manual buys refused STOP_RISK after a Rs 2,004 loss left Rs 1,496 of its Rs 3,500
     * limit): when one lot at the 25 % stop does not fit the room, the buy takes one lot with its broker stop tightened
     * so that, filled at the stop's limit with the round trip's charges, it loses at most the room; under a 10 % stop
     * it is refused as before.
     */
    @Test
    void aManualBuyTooBigForTheRoomAtItsStopTakesOneLotWithAFittedStop() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        double limit = 0.7 * auto.riskPerLot();
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", limit, s.account().id());
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                auto.lots(), "kc-trader", DAY);
        new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(s.account().riskFile())), 1e9)
                .withBrokerRules(RULES).withClock(MORNING).run(s.account(), s.group(), DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        Map<String, Object> pos = jdbc.queryForMap("select quantity_open, average_entry, stop_pct from exec.position "
                + "where broker_account_id = ? order by id desc limit 1", s.account().id());
        long quantity = ((Number) pos.get("quantity_open")).longValue();
        double average = ((Number) pos.get("average_entry")).doubleValue();
        double stop = ((Number) pos.get("stop_pct")).doubleValue();
        assertThat(quantity).as("one lot").isEqualTo((long) LOT);
        assertThat(stop).as("tightened, not under the 10 % floor").isLessThan(25).isGreaterThanOrEqualTo(10);
        assertThat(quantity * average * FollowerSimulator.lossShare(stop, 5)).as("within the room at the stop's limit")
                .isLessThanOrEqualTo(limit);

        Setup t = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick auto2 = manual().autoPick(t.account(), "NIFTY", "CE", DAY);
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", 0.4 * auto2.riskPerLot(),
                t.account().id());
        ManualOrders.Placed refused = manual().buyAuto(t.account(), t.group(), "NIFTY", "CE",
                auto2.pick().chosen().symbol(), auto2.lots(), "kc-trader", DAY);
        new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(t.account().riskFile())), 1e9)
                .withBrokerRules(RULES).withClock(MORNING).run(t.account(), t.group(), DAY);
        assertThat(intentState(refused.intentId())).isEqualTo("REJECTED_STOP_RISK");
        assertThat(jdbc.queryForObject("select reject_reason from exec.trade_intent where id = ?", String.class,
                refused.intentId())).endsWith("(even with the broker stop at 10.0 %)");
        // a worker tick in a later test serves every enabled account: these are not left to it
        jdbc.update("update acct.broker_account set enabled = false where id in (?, ?)", s.account().id(), t.account().id());
    }

    /** Review 2 Dec 2026: the same for the capital check: equity cut to under two lots' premium after the choice. */
    @Test
    void anAutomaticBuyIsCutToTheCapitalNotRefused() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(auto.lots()).isGreaterThanOrEqualTo(2);
        double lotCost = auto.pick().chosen().ask() * LOT;
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                auto.lots(), "kc-trader", DAY);
        // after the confirm: the equity drops to 1.5 lots' premium (a withdrawal); the stop-risk room stays wide
        new AccountStore(dataSource).addCapitalMovement(s.account().id(), DAY, 1.5 * lotCost - 200_000, "test", null);
        jdbc.update("update acct.broker_account set daily_loss_limit = 50000 where id = ?", s.account().id());
        new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(s.account().riskFile())), 1e9)
                .withBrokerRules(RULES).withClock(MORNING).run(s.account(), s.group(), DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        assertThat(position(s.account()).get("quantity_open")).as("one lot within the capital").isEqualTo((long) LOT);
    }

    /**
     * User 9 Dec 2026: the quote warns before the click what the account's turn would refuse: a stop-risk room under one
     * lot (with the loss limit that would take it) and a day's loss stop that already fired; the buy is still possible.
     */
    @Test
    void theQuoteWarnsWhenTheStopRiskRoomOrTheDaysLossStopWouldRefuseTheBuy() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick roomy = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(roomy.warnings()).isEmpty();
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", 0.5 * roomy.riskPerLot(),
                s.account().id());
        ManualOrders.AutoPick tight = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(tight.lots()).as("still quoted: the trader decides").isPositive();
        assertThat(tight.warnings()).as("half a lot's risk: even a 10 % stop (14.4 % lost) is more").singleElement()
                .satisfies(w -> assertThat(w)
                .contains(String.format("one lot risks Rs %,.0f", tight.riskPerLot()))
                .contains("not enough even with the broker stop at 10.0 %")
                .contains("this buy would be refused").contains("Raise the loss limit to at least Rs"));
        // user 9 Dec 2026: 70 % of a lot's risk fits one lot with a tighter broker stop: quoted as that, said first
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", 0.7 * roomy.riskPerLot(),
                s.account().id());
        ManualOrders.AutoPick fitted = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(fitted.lots()).isEqualTo(1);
        assertThat(fitted.warnings()).singleElement().satisfies(w -> assertThat(w)
                .contains("one lot only, with its broker stop at about 15.5 % instead of 25 %")
                .contains("for the full stop"));
        jdbc.update("update acct.broker_account set daily_loss_limit = 50000 where id = ?", s.account().id());
        jdbc.update("insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail, at) values (?, ?, "
                + "'execution', 'DAILY_LOSS_STOP', '{}', ?)", s.tenant(), s.account().id(),
                Timestamp.from(MORNING.instant()));
        assertThat(manual().autoPick(s.account(), "NIFTY", "CE", DAY).warnings()).singleElement()
                .satisfies(w -> assertThat(w).contains("the day's loss stop fired"));
    }

    /**
     * User 10 Dec 2026 ("maximum lots should be on the capital"; 9 Dec it was the broker's funds alone): a broker account's
     * manual buy is sized on the account's capital, within the broker's usable funds as last read today
     * (exec.broker_funds_reading): Rs 3,000 of capital does not pay for a lot of about Rs 5,000 even with Rs 8 L at the
     * broker; Rs 2 L of capital does, and a reading of Rs 5,000 still refuses it with the figures.
     */
    @Test
    void theQuoteSizesABrokerAccountByItsCapitalWithinTheBrokersFunds() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V29);
        jdbc.update("update acct.broker_account set allocated_capital = 3000, daily_loss_limit = 50000 where id = ?",
                s.account().id());
        BrokerAccount small = new AccountStore(dataSource).byId(s.account().id()).orElseThrow();
        jdbc.update("insert into exec.broker_funds_reading (broker_account_id, available, read_at) values (?, 800000, ?)",
                small.id(), Timestamp.from(MORNING.instant()));
        assertThatThrownBy(() -> manual().autoPick(small, "NIFTY", "CE", DAY)).hasMessageContaining("capital 3000");
        jdbc.update("update acct.broker_account set allocated_capital = 200000 where id = ?", small.id());
        BrokerAccount funded = new AccountStore(dataSource).byId(small.id()).orElseThrow();
        ManualOrders.AutoPick pick = manual().autoPick(funded, "NIFTY", "CE", DAY, null, 1000);
        double lotCost = pick.pick().chosen().ask() * pick.pick().chosen().lotSize();
        assertThat(pick.maxLots()).as("the capital, not the Rs 8 L at the broker")
                .isEqualTo((int) Math.floor(pick.capital() / lotCost));
        jdbc.update("update exec.broker_funds_reading set available = 5000 where broker_account_id = ?", small.id());
        assertThatThrownBy(() -> manual().autoPick(funded, "NIFTY", "CE", DAY))
                .hasMessageContaining("over the broker's usable funds 4500 (free 5000 less 10 %");
        // a worker tick in a later test serves every enabled account: this LIVE one (its Kite closed) is not left to it
        jdbc.update("update acct.broker_account set enabled = false where id = ?", small.id());
    }

    /**
     * Code review 9 Nov 2026: in a DAILY_SWITCH workspace only the entry account takes a buy, refused before anything is
     * written (idle() let other accounts through and the turn then rejected the written buy as TARGET_CHANGED).
     */
    @Test
    void inADailySwitchWorkspaceOnlyTheEntryAccountTakesABuy() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        AccountStore accounts = new AccountStore(dataSource);
        long otherId = accounts.ensureFollowerAccount(s.tenant(), s.account().appUserId(), "MAN-OTHER-" + seq,
                BrokerType.PAPER, TradeMode.PAPER, 200_000, EquityMode.FIXED, DAY, V3, 100);
        new FanOut(dataSource).subscribe(s.group(), otherId, List.of("ma-cross"), 1.0);
        BrokerAccount other = accounts.byId(otherId).orElseThrow();
        jdbc.update("update acct.tenant set trading_control = 'DAILY_SWITCH' where id = ?", s.tenant());
        String ce = best("CE");

        // nothing chosen today: trading is Off, no account takes a buy
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "CE", ce, "kc", DAY))
                .hasMessageContaining("trading is Off today");
        // the first account chosen (PAPER): the other one is refused, naming where entries go
        new TradingDay(dataSource).append(s.tenant(), s.account().id(), TradingDay.Mode.PAPER, "TODAYS_BROKER", null);
        assertThatThrownBy(() -> manual().buy(other, s.group(), "NIFTY", "CE", ce, "kc", DAY))
                .hasMessageContaining("entries go to " + s.account().displayName());
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                other.id())).isZero();
        assertThat(manual().notEntryTarget(s.account(), DAY)).isNull();
        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", ce, "kc", DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("CREATED");
    }

    /** A locked book (bid = ask) has spread 0 and can be bought; it never reaches the page as NaN. */
    @Test
    void aLockedBookHasSpreadZero() {
        quote(23150, "CE", MORNING.instant().minusSeconds(1), 80.00, 80.00);
        ManualOrders.Candidate locked = manual().pick("NIFTY", "CE", DAY).candidates().stream()
                .filter(c -> c.strike() == 23150).findFirst().orElseThrow();
        assertThat(locked.refusal()).isNull();
        assertThat(locked.spreadPct()).isZero();
        assertThat(manual().pick("NIFTY", "CE", DAY).chosen().symbol()).isEqualTo("NIFTY 23150 CE");
    }

    @Test
    void aLiveBuyOnKiteSendsTheEntryAndItsStopAndExitSellsIt() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V8);
        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        assertThat(placed.mode()).isEqualTo("LIVE");
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, s.account());
            follower.run(s.account(), s.group(), DAY);
            assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
            assertThat(position(s.account()).get("quantity_open")).isEqualTo((long) LOT);
            assertThat(kite.requests("place")).as("the entry and its resting stop reached Kite").isEqualTo(2);
            double fill = jdbc.queryForObject("select average_fill_price from exec.order_execution where broker_account_id = ? "
                    + "and role = 'ENTRY'", Double.class, s.account().id());
            double trigger = jdbc.queryForObject("select trigger_price from exec.order_execution where broker_account_id = ? "
                    + "and role = 'STOP'", Double.class, s.account().id());
            assertThat(trigger).as("the 25 % stop").isCloseTo(fill * 0.75, org.assertj.core.data.Offset.offset(0.1));
            assertThat(kite.netQuantities()).containsEntry(kiteSymbol(23100, "CE"), (long) LOT);

            long positionId = ((Number) position(s.account()).get("id")).longValue();
            follower.flatten(s.account(), DAY, p -> 99.9, "TRADER_EXIT", positionId);
        }
        assertThat(kite.netQuantities()).as("sold at Kite, never short").containsEntry(kiteSymbol(23100, "CE"), 0L);
        assertThat(position(s.account())).satisfies(p -> {
            assertThat(p.get("status")).isEqualTo("CLOSED");
            assertThat(p.get("exit_reason")).isEqualTo("TRADER_EXIT");
        });
    }

    @Test
    void aLiveBuyOnV13WithNoStrategiesChosenIsSentLikeOnV8() {
        // review 16 Nov 2026 (D4): v13 = v11 + manual; manual must be in the defaults too, or an account that has not
        // chosen its LIVE strategies refuses every manual buy (REJECTED_LIVE_STRATEGY)
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V13);
        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        assertThat(placed.mode()).isEqualTo("LIVE");
        try (BrokerConnections registry = registry()) {
            follower(registry, s.account()).run(s.account(), s.group(), DAY);
        }
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        assertThat(kite.requests("place")).as("the entry and its resting stop reached Kite").isEqualTo(2);
    }

    /**
     * User 9 Dec 2026 ("manual trading is always allowed by any trader account"): a LIVE risk file that does not list
     * manual (v7) still takes the trader's buy: the file's LIVE limits are what it needs.
     */
    @Test
    void aLiveRiskFileWithoutManualInItsStrategiesStillTakesTheBuy() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V7);
        assertThat(ManualOrders.liveRefusal(dataSource, s.account(), FollowerRisk.load(Path.of(V7)), DAY)).isNull();
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        ManualOrders.Placed placed;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-v7", costs, none, 1e9)
                .manualClock(MORNING)) {
            placed = loop.manualBuy(s.account().id(), "NIFTY", "PE", best("PE"), "kc-trader", DAY);
        }
        try (BrokerConnections registry = registry()) {
            follower(registry, s.account()).run(s.account(), s.group(), DAY);
        }
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        assertThat(kite.requests("place")).as("the entry and its resting stop reached Kite").isEqualTo(2);
    }

    /**
     * User 9 Dec 2026: a manual buy on a LIVE account is held to the broker's funds, not to the allocation: Rs 3,000
     * allocated (one lot costs Rs 6,500) and the broker holding Rs 8 L, it is sent; with the broker holding Rs 5,000 it
     * is refused BROKER_FUNDS and nothing is sent.
     */
    @Test
    void aLiveManualBuyIsHeldToTheBrokersFundsNotTheAllocation() {
        Setup t = setup(BrokerType.ZERODHA, TradeMode.LIVE, V29);
        jdbc.update("update acct.broker_account set daily_loss_limit = 50000 where id = ?", t.account().id());
        BrokerAccount poor = new AccountStore(dataSource).byId(t.account().id()).orElseThrow();
        kite.funds(5_000);
        ManualOrders.Placed refused = manual().buy(poor, t.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        try (BrokerConnections registry = registry()) {
            follower(registry, poor).run(poor, t.group(), DAY);
        }
        assertThat(intentState(refused.intentId())).isEqualTo("REJECTED_BROKER_FUNDS");
        assertThat(kite.requests("place")).as("nothing sent").isZero();

        kite.funds(800_000);
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V29);
        jdbc.update("update acct.broker_account set allocated_capital = 3000, daily_loss_limit = 50000 where id = ?",
                s.account().id());
        BrokerAccount small = new AccountStore(dataSource).byId(s.account().id()).orElseThrow();
        ManualOrders.Placed placed = manual().buy(small, s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        try (BrokerConnections registry = registry()) {
            follower(registry, small).run(small, s.group(), DAY);
        }
        assertThat(intentState(placed.intentId())).as("over the allocation, within the broker's funds")
                .isEqualTo("EXECUTED");
    }

    /**
     * User 7 Dec 2026: "even the manual trade should be eligible for LIVE trade". On follower-risk v29 a LIVE manual buy
     * passes (9 Dec 2026: whatever the account's chosen LIVE strategies) and is sent to the broker (Kite simulator). User 10
     * Dec 2026 ("any LIVE real account - manual trades should only honor the stop loss set for that account"): the file's
     * Rs 10,000 manual day loss no longer stops it; the account's own loss limit does, before anything is written and in
     * the follower.
     */
    @Test
    void aLiveManualBuyOnV29PassesItsGatesUntilTheAccountsOwnLossLimit() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V29);
        jdbc.update("update acct.broker_account set daily_loss_limit = 50000 where id = ?", s.account().id());
        BrokerAccount a = new AccountStore(dataSource).byId(s.account().id()).orElseThrow();
        QuoteSource none = (d, u, t, at) -> Double.NaN;
        try (ExecutionLoop loop = new ExecutionLoop(dataSource, "ignored", "*", "worker-v29", costs, none, 1e9)
                .manualClock(MORNING)) {
            // user 9 Dec 2026: manual is not one of the strategies chosen for LIVE: an account whose own choice leaves
            // it out (and the file's defaults, which do not hold it) still takes the trader's buy
            jdbc.update("update acct.broker_account set live_strategies = array['ma-cross'] where id = ?", a.id());
            assertThat(ManualOrders.liveRefusal(dataSource, a, FollowerRisk.load(Path.of(V29)), DAY)).isNull();
            ManualOrders.Placed placed = loop.manualBuy(a.id(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
            assertThat(placed.mode()).isEqualTo("LIVE");
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, s.group(), DAY);
            }
            assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
            assertThat(kite.requests("place")).as("the entry and its resting stop reached the Kite simulator").isEqualTo(2);

            // the position closed at a Rs 10,400 loss today, past the file's manual Rs 10,000 but well inside the account's
            // Rs 50,000: the next manual buy is taken
            jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, realised_gross = -10400, charges = 0, "
                    + "closed_at = ? where broker_account_id = ? and strategy_id = 'manual'",
                    Timestamp.from(MORNING.instant()), a.id());
            assertThat(ManualOrders.liveRefusal(dataSource, a, FollowerRisk.load(Path.of(V29)), DAY)).isNull();
            ManualOrders.Placed second = loop.manualBuy(a.id(), "NIFTY", "PE", best("PE"), "kc-trader", DAY);
            try (BrokerConnections registry = registry()) {
                follower(registry, a).run(a, s.group(), DAY);
            }
            assertThat(intentState(second.intentId())).as("past the file's manual day loss").isEqualTo("EXECUTED");
        }
        // the account's own limit reached (Rs 60,000 lost today): the follower refuses the next one, nothing sent
        jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, realised_gross = -30000, charges = 0, "
                + "closed_at = ? where broker_account_id = ? and strategy_id = 'manual'",
                Timestamp.from(MORNING.instant()), a.id());
        int sent = kite.requests("place");
        ManualOrders.Placed third = manual().buy(a, s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        try (BrokerConnections registry = registry()) {
            follower(registry, a).run(a, s.group(), DAY);
        }
        // the account's limit refuses it: past the day's loss, or (first) no stop-risk room left under that same limit
        assertThat(intentState(third.intentId())).isIn("REJECTED_DAILY_LOSS", "REJECTED_STOP_RISK");
        assertThat(jdbc.queryForObject("select reject_reason from exec.trade_intent where id = ?", String.class,
                third.intentId())).doesNotContain("manual lost");
        assertThat(kite.requests("place")).isEqualTo(sent);
    }

    /**
     * User 10 Dec 2026: a LIVE manual buy is not refused by the file's open-position cap (v29: 3 positions held here).
     */
    @Test
    void aLiveManualBuyIsNotRefusedByTheOpenPositionCap() {
        for (TradeMode mode : new TradeMode[] {TradeMode.LIVE}) {
            Setup s = setup(BrokerType.ZERODHA, mode, V29);
            // an intent the held positions hang on (never run: marked done)
            long seed = manual().buy(s.account(), s.group(), "NIFTY", "PE", best("PE"), "kc-trader", DAY).intentId();
            jdbc.update("update exec.trade_intent set state = 'EXECUTED' where id = ?", seed);
            for (int i = 0; i < 3; i++) {                     // three positions of the account's strategies held
                jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, "
                        + "underlying, option_side, instrument_token, symbol, quantity_open, average_entry, opened_at, "
                        + "realised_gross, charges, status, instrument_key) select tenant_id, id, ?, 'ma-cross', 'SENSEX', 'CE', "
                        + "?, ?, 20, 100, ?, 0, 0, 'OPEN', ? from acct.broker_account where id = ?", seed, 900_000L + i,
                        "SENSEX 8" + i + "000 CE", Timestamp.from(MORNING.instant()), "BSE_FO|" + (900_000 + i), s.account().id());
            }
            ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
            try (BrokerConnections registry = registry()) {
                follower(registry, s.account()).run(s.account(), s.group(), DAY);
            }
            assertThat(intentState(placed.intentId())).as(mode.name())
                    .isEqualTo("EXECUTED");
        }
    }

    @Test
    void anEntryThatFilledInPartIsWhatExitSellsNeverMore(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        // a 1-lot order cannot fill in part at the exchange (F&O fills are whole lots): two lots here, LIVE limit raised
        Path twoLots = dir.resolve("follower-risk.v8.yaml");
        Files.writeString(twoLots, Files.readString(Path.of(V8)).replace("max_lots_per_order: 1", "max_lots_per_order: 2"));
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, twoLots.toString());
        kite.partialFills(0.5);
        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY, 2);
        assertThat(placed.quantity()).isEqualTo(2L * LOT);
        try (BrokerConnections registry = registry()) {
            FollowerSimulator follower = follower(registry, s.account());
            follower.run(s.account(), s.group(), DAY);
            assertThat(position(s.account()).get("quantity_open")).as("one of two lots filled").isEqualTo((long) LOT);
            assertThat(jdbc.queryForObject("select status from exec.order_execution where broker_account_id = ? "
                    + "and role = 'ENTRY'", String.class, s.account().id())).as("the rest cancelled").isEqualTo("CANCELLED");
            long positionId = ((Number) position(s.account()).get("id")).longValue();
            assertThat(follower.flatten(s.account(), DAY, p -> 99.9, "TRADER_EXIT", positionId))
                    .containsExactly("NIFTY 23100 CE: 65 sold at 99.90");
        }
        assertThat(jdbc.queryForList("select role || ' ' || status || ' ' || quantity_filled || '/' || quantity_requested "
                + "from exec.order_execution where broker_account_id = ? order by id", String.class, s.account().id()))
                .as("only what filled is sold, its stop off first").containsExactly("ENTRY CANCELLED 65/130",
                        "STOP CANCELLED 0/65", "EMERGENCY_EXIT FILLED 65/65");
        assertThat(kite.netQuantities()).containsEntry(kiteSymbol(23100, "CE"), 0L);
        assertThat(position(s.account()).get("status")).isEqualTo("CLOSED");
    }

    @Test
    void aBrokerRejectLeavesNothingOpenAndTheNextBuyMayGo() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V8);
        kite.failNext("place", KiteSimulator.Fault.INPUT_ERROR);
        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY);
        try (BrokerConnections registry = registry()) {
            follower(registry, s.account()).run(s.account(), s.group(), DAY);
        }
        assertThat(intentState(placed.intentId())).matches("(FAILED|REJECTED).*");
        assertThat(jdbc.queryForObject("select status from exec.order_execution where broker_account_id = ? and role = 'ENTRY'",
                String.class, s.account().id())).isEqualTo("REJECTED");
        assertThat(positions(s.account())).isZero();
        assertThat(kite.netQuantities().getOrDefault(kiteSymbol(23100, "CE"), 0L)).isZero();
        assertThat(manual().today(s.account().id(), DAY)).singleElement().satisfies(r -> {
            assertThat(r.get("state")).isEqualTo(intentState(placed.intentId()).replaceAll("_.*", ""));
            assertThat((List<?>) r.get("orders")).isNotEmpty();
        });
        assertThat(manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY).intentId())
                .as("a rejected buy is not still working").isGreaterThan(placed.intentId());
    }

    @Test
    void aKillSwitchBlocksTheBuyBeforeAndAfterItIsWritten() {
        Setup s = setup(BrokerType.ZERODHA, TradeMode.LIVE, V8);
        KillSwitches kills = new KillSwitches(dataSource);
        kills.engageAccount(s.account(), "drill", "it");
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc-trader", DAY))
                .hasMessageContaining("kill switch engaged").hasMessageContaining("drill");
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                s.account().id())).isZero();
        assertThat(jdbc.queryForList("select action from exec.audit_log where broker_account_id = ?", String.class,
                s.account().id())).contains("MANUAL_BUY_REFUSED");
        jdbc.update("update exec.kill_switch set released_at = now() where broker_account_id = ?", s.account().id());

        long strategySwitch = kills.engage(s.tenant(), "STRATEGY", null, ManualOrders.STRATEGY, null, "no manual today", "it");
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "PE", best("PE"), "kc-trader", DAY))
                .hasMessageContaining("no manual today");
        jdbc.update("update exec.kill_switch set released_at = now() where id = ?", strategySwitch);

        ManualOrders.Placed placed = manual().buy(s.account(), s.group(), "NIFTY", "PE", best("PE"), "kc-trader", DAY);
        jdbc.update("insert into exec.kill_switch (scope, reason, engaged_by) values ('GLOBAL_LIVE', 'ops stop', 'it')");
        try (BrokerConnections registry = registry()) {
            follower(registry, s.account()).run(s.account(), s.group(), DAY);
        } finally {
            jdbc.update("update exec.kill_switch set released_at = now() where scope = 'GLOBAL_LIVE'");
        }
        assertThat(intentState(placed.intentId())).isEqualTo("REJECTED_KILL_SWITCH");
        assertThat(kite.requests("place")).as("nothing sent").isZero();
    }

    @Test
    void onlyFollowersInTradingHoursAndOneManualBuyAnIndexAtATime() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        Instant late = DAY.atTime(15, 12).atZone(IST).toInstant();
        Instant early = DAY.atTime(9, 10).atZone(IST).toInstant();
        assertThatThrownBy(() -> new ManualOrders(dataSource).withClock(Clock.fixed(late, IST))
                .buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc", DAY)).hasMessageContaining("only from 09:15 to 15:10");
        assertThatThrownBy(() -> new ManualOrders(dataSource).withClock(Clock.fixed(early, IST))
                .buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc", DAY)).hasMessageContaining("only from 09:15 to 15:10");
        BrokerAccount signal = new AccountStore(dataSource).byId(jdbc.queryForObject("select signal_source_account_id from "
                + "acct.copy_group where id = ?", Long.class, s.group())).orElseThrow();
        assertThatThrownBy(() -> manual().buy(signal, s.group(), "NIFTY", "CE", best("CE"), "kc", DAY))
                .hasMessageContaining("signal source");
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "BANKNIFTY", "CE", null, "kc", DAY))
                .hasMessageContaining("NIFTY or SENSEX");
        manual().buy(s.account(), s.group(), "NIFTY", "CE", best("CE"), "kc", DAY);
        assertThatThrownBy(() -> manual().buy(s.account(), s.group(), "NIFTY", "PE", best("PE"), "kc", DAY))
                .hasMessageContaining("still working");
    }

    // ------------------------------------------------------------- the trader's index lines (user 10 Dec 2026)

    private static final ManualOrders.IndexLines LINES = new ManualOrders.IndexLines(SPOT - 30, SPOT + 60);

    private FollowerSimulator paper(BrokerAccount a) {
        return new FollowerSimulator(dataSource, costs, FollowerRisk.load(Path.of(a.riskFile())), 1e9).withBrokerRules(RULES)
                .withClock(MORNING);
    }

    private static Map<String, Object> context(long decisionId) {
        return jdbc.queryForMap("select (context->>'index_stop')::float8 index_stop, (context->>'index_target')::float8 "
                + "index_target, (context->>'stop_pct')::float8 stop_pct, (context->>'min_stop_pct')::float8 min_stop_pct "
                + "from exec.signal_decision where id = ?", decisionId);
    }

    /**
     * Build 2 (user 10 Dec 2026): with the trader's index stop and target lines the buy is sized on the loss at the line
     * (its move past the noise buffer times the contract's delta, plus the spread paid), the broker stop rests wider
     * under it, and the filled position gets the line as its index stop (sold when the index falls to it) and the target
     * as its spot exit; the journal (build 1) keeps what was seen at the click.
     */
    @Test
    void aBuyWithIndexLinesIsSizedOnTheLineAndItsPositionGetsTheIndexStopAndTarget() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick premium = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        assertThat(premium.plan().mode()).as("no lines: the 25 % premium stop, as before").isEqualTo("PREMIUM");
        assertThat(premium.plan().brokerStopPct()).isEqualTo(ManualOrders.STOP_PCT);

        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY, LINES);
        ManualOrders.Candidate c = auto.pick().chosen();
        double delta = Math.abs(auto.chosenGreeks().delta());
        double perUnit = delta * (30 + 2) + (c.ask() - c.bid());
        ManualOrders.Plan plan = auto.plan();
        assertThat(plan.mode()).isEqualTo("INDEX");
        assertThat(plan.indexStop()).isEqualTo(SPOT - 30);
        assertThat(plan.indexTarget()).isEqualTo(SPOT + 60);
        assertThat(plan.stopPoints()).isEqualTo(30.0);
        assertThat(plan.targetPoints()).isEqualTo(60.0);
        assertThat(plan.lossPerLot()).isCloseTo(perUnit * LOT, org.assertj.core.data.Offset.offset(1e-6));
        assertThat(auto.riskPerLot()).as("the size budgets the line's loss").isEqualTo(plan.lossPerLot());
        assertThat(plan.brokerStopPct()).isEqualTo(ManualOrders.backstopPct(c.ask(), perUnit))
                .isGreaterThan(100 * perUnit / c.ask());
        assertThat(plan.rewardRisk()).isCloseTo((delta * 60 - (c.ask() - c.bid())) / perUnit,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(auto.lots()).as("a closer stop than 25 %% of the premium: at least as many lots")
                .isGreaterThanOrEqualTo(premium.lots());
        assertThat(auto.lots() * auto.riskPerLot()).isLessThanOrEqualTo(auto.riskBudget());

        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", c.symbol(), auto.lots(), "kc",
                DAY, LINES);
        assertThat(context(placed.decisionId())).containsEntry("index_stop", SPOT - 30)
                .containsEntry("index_target", SPOT + 60).containsEntry("stop_pct", plan.brokerStopPct())
                .containsEntry("min_stop_pct", ManualOrders.lineFloor(perUnit, c.ask()));
        assertThat(jdbc.queryForObject("select reason from exec.signal_decision where id = ?", String.class,
                placed.decisionId())).contains("index stop " + (SPOT - 30)).contains("target " + (SPOT + 60));
        Map<String, Object> j = jdbc.queryForMap("select * from exec.manual_journal where trade_intent_id = ?",
                placed.intentId());
        assertThat(j).containsEntry("stop_mode", "INDEX").containsEntry("index_stop", SPOT - 30)
                .containsEntry("symbol", c.symbol()).containsEntry("lots", auto.lots()).containsEntry("spot", SPOT)
                .containsEntry("ask", c.ask()).containsEntry("broker_stop_pct", plan.brokerStopPct());
        assertThat(((Number) j.get("loss_at_stop")).doubleValue()).isCloseTo(auto.lots() * plan.lossPerLot(),
                org.assertj.core.data.Offset.offset(1e-6));

        paper(s.account()).run(s.account(), s.group(), DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("EXECUTED");
        long position = ((Number) position(s.account()).get("id")).longValue();
        assertThat(jdbc.queryForMap("select direction, spot_level::float8 level, status, set_by from exec.position_spot_stop "
                + "where position_id = ?", position)).containsEntry("direction", "DOWN").containsEntry("level", SPOT - 30)
                .containsEntry("status", "WAITING").containsEntry("set_by", ManualOrders.LINES_ACTOR);
        assertThat(jdbc.queryForMap("select direction, spot_level::float8 level, status from exec.position_spot_target where "
                + "position_id = ?", position)).containsEntry("direction", "UP").containsEntry("level", SPOT + 60)
                .containsEntry("status", "WAITING");
        assertThat(((Number) jdbc.queryForObject("select stop_pct from exec.position where id = ?", Double.class, position))
                .doubleValue()).as("the broker stop under the lines").isEqualTo(plan.brokerStopPct());
    }

    /** A buy without lines writes its journal row too (PREMIUM), and gets no index stop or target. */
    @Test
    void aBuyWithoutLinesIsJournalledAsAPremiumStopAndGetsNoIndexLines() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                auto.lots(), "kc", DAY);
        assertThat(context(placed.decisionId())).containsEntry("index_stop", null).containsEntry("stop_pct", 25.0);
        assertThat(jdbc.queryForMap("select stop_mode, index_stop, broker_stop_pct from exec.manual_journal where "
                + "trade_intent_id = ?", placed.intentId())).containsEntry("stop_mode", "PREMIUM")
                .containsEntry("index_stop", null).containsEntry("broker_stop_pct", 25.0);
        paper(s.account()).run(s.account(), s.group(), DAY);
        long position = ((Number) position(s.account()).get("id")).longValue();
        assertThat(jdbc.queryForObject("select count(*) from exec.position_spot_stop where position_id = ?", Long.class,
                position)).isZero();
        assertThat(jdbc.queryForObject("select count(*) from exec.position_spot_target where position_id = ?", Long.class,
                position)).isZero();
    }

    @Test
    void linesOnTheWrongSideOrATargetWithoutAStopAreRefusedBeforeAnythingIsWritten() {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        assertThatThrownBy(() -> manual().autoPick(s.account(), "NIFTY", "CE", DAY,
                new ManualOrders.IndexLines(SPOT + 10, null))).hasMessageContaining("below the index");
        assertThatThrownBy(() -> manual().buyAuto(s.account(), s.group(), "NIFTY", "PE", best("PE"), 1, "kc", DAY,
                new ManualOrders.IndexLines(SPOT - 10, null))).hasMessageContaining("above the index");
        assertThat(jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = ?", Long.class,
                s.account().id())).isZero();
    }

    /** The account's turn never fits the broker stop inside the index line: a buy the room cannot hold there is refused. */
    @Test
    void theAccountsTurnNeverFitsTheBrokerStopInsideTheIndexLine() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, "../config/risk/follower-risk.v14.yaml");
        ManualOrders.AutoPick premium = manual().autoPick(s.account(), "NIFTY", "CE", DAY);
        // room for one lot at about a 15 % stop: a premium buy is fitted there (9 Dec), a far line's buy is not
        jdbc.update("update acct.broker_account set daily_loss_limit = ? where id = ?", 0.6 * premium.riskPerLot(),
                s.account().id());
        ManualOrders.IndexLines far = new ManualOrders.IndexLines(SPOT - 60, null);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY, far);
        assertThat(auto.warnings()).as("said before the click").anySatisfy(w -> assertThat(w).contains("would be refused"));
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                auto.lots(), "kc", DAY, far);
        double floor = (Double) context(placed.decisionId()).get("min_stop_pct");
        assertThat(floor).isGreaterThan(ManualOrders.MIN_FITTED_STOP_PCT);
        paper(s.account()).run(s.account(), s.group(), DAY);
        assertThat(intentState(placed.intentId())).isEqualTo("REJECTED_STOP_RISK");
        assertThat(jdbc.queryForObject("select reject_reason from exec.trade_intent where id = ?", String.class,
                placed.intentId())).contains("even with the broker stop at " + floor + " %");
    }

    /** Build 1: the journal adds the fill, the best and worst move while held, the net and the net in R. */
    @Test
    void theJournalMeasuresWhatHappenedAfterTheClick() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY, LINES);
        ManualOrders.Candidate c = auto.pick().chosen();
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", c.symbol(), 1, "kc", DAY,
                LINES);
        paper(s.account()).run(s.account(), s.group(), DAY);
        Map<String, Object> pos = jdbc.queryForMap("select id, opened_at, average_entry from exec.position where "
                + "entry_trade_intent_id = ?", placed.intentId());
        Instant opened = ((Timestamp) pos.get("opened_at")).toInstant();
        double entry = ((Number) pos.get("average_entry")).doubleValue();
        spot(opened.plusSeconds(10), SPOT + 25);
        spot(opened.plusSeconds(20), SPOT - 10);
        quote(c.strike(), "CE", opened.plusSeconds(10), entry + 12, entry + 12.2);
        quote(c.strike(), "CE", opened.plusSeconds(20), entry - 6, entry - 5.8);
        jdbc.update("update exec.position set status = 'CLOSED', quantity_open = 0, closed_at = opened_at + interval "
                + "'60 seconds', exit_reason = 'SPOT_STOP', realised_gross = ?, charges = 50 where id = ?", -6.0 * LOT,
                pos.get("id"));
        Map<String, Object> report = new ManualJournal(dataSource).report(s.account().id(), DAY, DAY);
        @SuppressWarnings("unchecked")
        Map<String, Object> t = ((List<Map<String, Object>>) report.get("trades")).getFirst();
        assertThat(t).containsEntry("stopMode", "INDEX").containsEntry("filled", (long) LOT)
                .containsEntry("bestIndexMove", 25.0).containsEntry("worstIndexMove", -10.0)
                .containsEntry("exitReason", "SPOT_STOP").containsEntry("net", Math.round(-6.0 * LOT - 50))
                .containsEntry("heldMinutes", 1.0);
        assertThat(((Number) t.get("bestPremium")).longValue()).isEqualTo(Math.round(12.0 * LOT));
        double planned = auto.plan().lossPerLot();
        assertThat((Double) t.get("r")).isEqualTo(Math.round((-6.0 * LOT - 50) / planned * 100) / 100.0);
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) report.get("summary");
        assertThat(summary).containsEntry("buys", 1).containsEntry("closed", 1).containsEntry("winRate", 0.0);
        assertThat(summary.get("byStopMode")).asString().contains("INDEX");
    }

    /** An open manual position's index stop can be dragged; never to where it would sell at once. */
    @Test
    void anOpenManualPositionsIndexStopMovesButNotPastTheIndex() throws Exception {
        Setup s = setup(BrokerType.PAPER, TradeMode.PAPER, V3);
        ManualOrders.AutoPick auto = manual().autoPick(s.account(), "NIFTY", "CE", DAY, LINES);
        ManualOrders.Placed placed = manual().buyAuto(s.account(), s.group(), "NIFTY", "CE", auto.pick().chosen().symbol(),
                1, "kc", DAY, LINES);
        paper(s.account()).run(s.account(), s.group(), DAY);
        long position = ((Number) position(s.account()).get("id")).longValue();
        spot(Instant.now(), SPOT);                                      // a fresh index price: the move is checked on it
        SpotTargets.View v = manual().moveIndexStop(s.account(), position, SPOT - 12, "kc-trader");
        assertThat(v.level()).isEqualTo(SPOT - 12);
        assertThat(jdbc.queryForObject("select set_by from exec.position_spot_stop where position_id = ?", String.class,
                position)).isEqualTo(ManualOrders.LINES_ACTOR);
        assertThat(jdbc.queryForList("select action from exec.audit_log where broker_account_id = ?", String.class,
                s.account().id())).contains("MANUAL_INDEX_STOP");
        assertThatThrownBy(() -> manual().moveIndexStop(s.account(), position, SPOT + 1, "kc-trader"))
                .hasMessageContaining("would sell at once");
        assertThatThrownBy(() -> manual().moveIndexStop(s.account(), position + 999, SPOT - 12, "kc-trader"))
                .hasMessageContaining("no open manual position");
        assertThat(manual().openLines(List.of(s.account().id()), "NIFTY")).singleElement()
                .satisfies(r -> assertThat(r).containsEntry("stop", SPOT - 12).containsEntry("target", SPOT + 60));
        assertThat(placed.intentId()).isPositive();
    }
}
