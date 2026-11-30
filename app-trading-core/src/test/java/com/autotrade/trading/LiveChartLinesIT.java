package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.autotrade.broker.paper.PaperBroker;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.event.DepthLevels;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.time.MarketTime;
import com.autotrade.execution.ChartLineStore;
import com.autotrade.execution.ChartLineStore.Line;
import com.autotrade.execution.ChartLines;
import com.autotrade.execution.FanOut;
import com.autotrade.execution.SignalDecisionStore;
import com.autotrade.oms.Contract;
import com.autotrade.oms.MarketContext;
import com.autotrade.oms.OmsListener;
import com.autotrade.oms.OrderManager;
import com.autotrade.risk.KillSwitch;
import com.autotrade.risk.RiskDecision;
import com.autotrade.risk.RiskEngine;
import com.autotrade.risk.RiskLimits;
import com.autotrade.sim.CostModel;
import com.autotrade.strategy.OptionSide;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The live set's chart lines (plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1) on the real schema (V58):
 * PAPER-1 and SIGNAL-1 each trade an armed line on their own OMS as strategy chart-line, SIGNAL-1's entry is published
 * once under the line's key and reaches PAPER followers only; restarts, cancels between reads, OFF, expiry, Exit now and
 * the no-chase void each behave as section 7 says.
 */
@Testcontainers(disabledWithoutDocker = true)
class LiveChartLinesIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);
    private static final RiskLimits LIMITS =
            RiskLimits.from(ThresholdConfig.load(Path.of("..", "config", "risk", "paper-risk.v2.yaml")));
    private static final CostModel COSTS =
            CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs", "india-index-options-costs.v1.yaml")));
    private static final Contract CE = new Contract(7, "NSE_FO|7", "NIFTY 23100 CE", "NSE", 65, 0.05, 27);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(DockerImageName.parse("timescale/timescaledb:2.30.1-pg17")
                .asCompatibleSubstituteFor("postgres"));
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private final AtomicReference<Instant> clock = new AtomicReference<>(at("10:00:00"));
    private final Map<String, Double> spot = new HashMap<>();
    private final AtomicBoolean off = new AtomicBoolean();
    private ChartLineStore store;
    private Book paper;
    private Book signal;

    /** One live session's paper account and its chart-line host. */
    private final class Book {
        final PaperBroker broker = new PaperBroker("paper", Duration.ofMillis(250), 0, clock::get);
        final OrderManager oms;
        final LiveChartLines lines;
        final SignalRecorder recorder;
        /** True: this session's buys are refused (its capital full, its kill switch engaged). */
        boolean refuse;

        Book(String label, long sessionId, SignalRecorder recorder) {
            this(label, sessionId, recorder, null);
        }

        Book(String label, long sessionId, SignalRecorder recorder, Long tenant) {
            this.recorder = recorder;
            oms = new OrderManager(label, label + "-S" + sessionId, "ecr", DAY, broker,
                    new RiskEngine(LIMITS, new KillSwitch((s, e) -> {
                    })), COSTS, 25, clock::get, new OmsListener() {
                    });
            lines = new LiveChartLines(new LiveChartLines.Desk() {
                @Override
                public Instant now() {
                    return clock.get();
                }

                @Override
                public double spot(String underlying) {
                    return spot.getOrDefault(underlying, Double.NaN);
                }

                @Override
                public LiveChartLines.Bought buy(Line line) {
                    if (refuse) {
                        return new LiveChartLines.Bought(null, "capital: no room", null);
                    }
                    LocalTime time = clock.get().atZone(MarketTime.IST).toLocalTime();
                    double ask = oms.ask(CE);
                    double stopPct = ChartLines.safetyStopPct(line.lines(), ask);
                    RiskDecision r = oms.enter(ChartLineStore.STRATEGY, line.underlying(), OptionSide.valueOf(line.side()),
                            CE, line.lots(), "CHART", new MarketContext(time, 0.2, 0.2), stopPct);
                    if (!r.approved()) {
                        return new LiveChartLines.Bought(null, r.reason(), null);
                    }
                    // the session's own published entry (TradingSession.lineEntry), as LineDesk publishes it
                    TradingSession.LineEntry entry = TradingSession.lineEntry(line, CE, ask, stopPct, Long.MAX_VALUE);
                    String key = recorder == null ? null : recorder.enteredOnce(clock.get(), ChartLineStore.STRATEGY,
                            line.underlying(), OptionSide.valueOf(line.side()), CE, ask, entry.budget(), entry.lots(),
                            "CHART", entry.reason(), entry.context(), entry.key());
                    return new LiveChartLines.Bought(oms.livePositions().getFirst(), null, key);
                }

                @Override
                public void exit(String underlying, String reason) {
                    oms.exit(ChartLineStore.STRATEGY, underlying, reason);
                }

                @Override
                public String restop(Line line, com.autotrade.oms.ManagedPosition position) {
                    if (recorder == null) {
                        return null;
                    }
                    TradingSession.LineRestop r = TradingSession.lineRestop(line, position.averageCost());
                    return recorder.restopped(clock.get(), ChartLineStore.STRATEGY, line.underlying(), position.side(),
                            position.contract(), position.lastBid(), position.lots(), r.reason(), r.context(), r.key());
                }

                @Override
                public boolean switchedOff() {
                    return off.get();
                }
            }, store, label, DAY, tenant);
            lines.start(sessionId);
        }

        void reload() {
            lines.apply(lines.load());
        }
    }

    private long group;
    private long tenant;
    private long paperFollower;
    private long dryFollower;
    private static long sessions = 100;

    @BeforeEach
    void setUp() {
        jdbc.update("delete from exec.chart_line_event");
        jdbc.update("delete from exec.chart_line_leg");
        jdbc.update("delete from exec.chart_line");
        jdbc.update("delete from exec.trade_intent");
        jdbc.update("delete from exec.trade_batch");
        jdbc.update("delete from exec.signal_decision");
        store = new ChartLineStore(dataSource);
        AccountStore accounts = new AccountStore(dataSource);
        tenant = accounts.ensureTenant("owner");
        jdbc.update("delete from exec.kill_switch where scope = 'STRATEGY'");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signalAccount = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-1", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        group = accounts.ensureCopyGroup(tenant, "LIVE-SET", signalAccount);
        String risk = "../config/risk/follower-risk.v19.yaml";
        paperFollower = accounts.ensureFollowerAccount(tenant, owner, "PAPER-F", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        dryFollower = accounts.ensureFollowerAccount(tenant, owner, "DRY-F", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        FanOut fanOut = new FanOut(dataSource);
        fanOut.subscribe(group, paperFollower, List.of(ChartLineStore.STRATEGY), 1.0);
        fanOut.subscribe(group, dryFollower, List.of(ChartLineStore.STRATEGY), 1.0);
        long signalSession = ++sessions;
        SignalRecorder recorder = new SignalRecorder(new SignalDecisionStore(dataSource), group, 500_000,
                List.of("ma-cross", ChartLineStore.STRATEGY));
        recorder.start(signalSession, DAY);
        paper = new Book("PAPER-1", ++sessions, null);
        signal = new Book("SIGNAL-1", signalSession, recorder);
    }

    private Line arm(double entry, double stop, double target, String until) {
        return arm("CE", entry, stop, target, until);
    }

    private Line arm(String side, double entry, double stop, double target, String until) {
        ChartLines.Lines lines = new ChartLines.Lines(side, entry, stop, target, 2, 8);
        ChartLines.Kind kind = ChartLines.validate(lines, spot.get("NIFTY"));
        Line line = store.arm(DAY, "owner", "NIFTY", kind, lines, 1, LocalTime.parse(until), spot.get("NIFTY"));
        paper.reload();
        signal.reload();
        return line;
    }

    private String status(long id) {
        return store.find(id).orElseThrow().status();
    }

    private Map<String, String> legs(long id) {
        Map<String, String> out = new HashMap<>();
        store.legs(DAY).stream().filter(g -> g.lineId() == id).forEach(g -> out.put(g.label() + "#" + g.sessionId(),
                g.status()));
        return out;
    }

    private List<String> legStatuses(long id, String label) {
        return store.legs(DAY).stream().filter(g -> g.lineId() == id && g.label().equals(label))
                .map(ChartLineStore.Leg::status).toList();
    }

    @Test
    void bothSessionsTradeTheLineAndOnlyPaperFollowersGetTheEntry() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        assertThat(status(line.id())).isEqualTo("ARMED");

        index("10:02:00", 23_102);                         // the buffer past the entry: both sessions buy
        assertThat(status(line.id())).isEqualTo("FIRED");
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("TRIGGERED");
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("TRIGGERED");
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_105);
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("OPEN");
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("OPEN");
        assertThat(paper.oms.livePositions()).singleElement()
                .satisfies(p -> assertThat(p.strategy()).isEqualTo("chart-line"));

        // SIGNAL-1 published the entry once, under the line's own key; PAPER-1 published nothing
        List<Map<String, Object>> decisions = jdbc.queryForList("select strategy_id, action, idempotency_key, "
                + "context->>'chart_line_id' as line, context->>'stop_pct' as stop from exec.signal_decision "
                + "where copy_group_id = ? and session_date = ?", group, DAY);
        assertThat(decisions).singleElement().satisfies(d -> {
            assertThat(d).containsEntry("strategy_id", "chart-line").containsEntry("action", "ENTER")
                    .containsEntry("idempotency_key", group + ":chart:" + line.id() + ":ENTER");
            assertThat(Double.parseDouble((String) d.get("line"))).isEqualTo(line.id());
            assertThat(d.get("stop")).isNotNull();
        });
        // phase L1: the PAPER follower gets the intent, the DRY_RUN follower none
        assertThat(new FanOut(dataSource).fanOut(group, DAY)).isEqualTo(1);
        assertThat(jdbc.queryForList("select broker_account_id from exec.trade_intent where strategy_id = 'chart-line'",
                Long.class)).containsExactly(paperFollower);

        index("10:30:00", 23_067);                          // the buffer past the stop: both sell
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("EXITING");
        quote("10:30:01", 89, 90, 89);
        quote("10:30:02", 89, 90, 89);
        paper.lines.refresh();
        signal.lines.refresh();
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("CLOSED");
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("CLOSED");
        assertThat(status(line.id())).as("no leg holds it any more").isEqualTo("DONE");
        assertThat(store.legs(DAY)).allSatisfy(g -> assertThat(g.exitReason()).isEqualTo("CHART_STOP"));
        assertThat(store.events(DAY)).extracting(ChartLineStore.Event::kind)
                .contains("ARMED", "FIRED", "BUY_SENT", "FILLED", "CHART_STOP", "CLOSED", "DONE");
    }

    /** Phase L2 (V59): a dragged stop on a held line is published once as RESTOP and reaches the followers. */
    @Test
    void aMovedStopIsPublishedOnceAsRestop() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:02:00", 23_102);
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_110);
        Line moved = store.move(line.id(), store.find(line.id()).orElseThrow().version(), 23_100, 23_085, 23_160,
                line.kind(), "owner", 23_110);
        paper.reload();
        signal.reload();
        signal.reload();                                    // read again: nothing new to publish
        List<Map<String, Object>> restops = jdbc.queryForList("select idempotency_key, context->>'stop_pct' as stop "
                + "from exec.signal_decision where action = 'RESTOP'");
        assertThat(restops).singleElement().satisfies(r -> {
            assertThat(r.get("idempotency_key")).isEqualTo(group + ":chart:" + line.id() + ":" + moved.version() + ":RESTOP");
            assertThat(Double.parseDouble((String) r.get("stop"))).as("a nearer stop line: a smaller premium stop")
                    .isLessThan(Double.parseDouble(jdbc.queryForObject("select context->>'stop_pct' from exec.signal_decision "
                            + "where action = 'ENTER'", String.class)));
        });
        new FanOut(dataSource).fanOut(group, DAY);
        assertThat(jdbc.queryForList("select broker_account_id from exec.trade_intent where action = 'RESTOP'", Long.class))
                .as("a PAPER line: the PAPER follower").containsExactly(paperFollower);
        assertThat(store.events(DAY)).extracting(ChartLineStore.Event::kind).contains("RESTOP");
        assertThat(signal.oms.livePositions()).as("a RESTOP sells nothing").hasSize(1);
    }

    /** Phase L2 (D2): a LIVE line records its confirmation and reaches the DRY_RUN follower as well as the PAPER one. */
    @Test
    void aLiveLineIsPublishedLiveAndReachesEverySubscriber() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        ChartLines.Lines lines = new ChartLines.Lines("CE", 23_100, 23_070, 23_160, 2, 8);
        Line line = store.arm(DAY, "satya", "NIFTY", ChartLines.validate(lines, 23_080), lines, 1, LocalTime.of(14, 45),
                23_080, "LIVE", 3_400.0);
        assertThat(line.mode()).isEqualTo("LIVE");
        assertThat(jdbc.queryForMap("select live_confirmed_by, live_confirmed_at, confirmed_risk from exec.chart_line "
                + "where id = ?", line.id())).containsEntry("live_confirmed_by", "satya").containsEntry("confirmed_risk", 3400.0)
                .extractingByKey("live_confirmed_at").isNotNull();
        paper.reload();
        signal.reload();
        index("10:02:00", 23_102);
        assertThat(jdbc.queryForObject("select context->>'line_live' from exec.signal_decision where strategy_id = "
                + "'chart-line'", String.class)).isEqualTo("1.0");
        assertThat(new FanOut(dataSource).fanOut(group, DAY)).isEqualTo(2);
        assertThat(jdbc.queryForList("select broker_account_id from exec.trade_intent where strategy_id = 'chart-line' "
                + "order by broker_account_id", Long.class)).containsExactlyInAnyOrder(paperFollower, dryFollower);
        assertThatThrownBy(() -> store.arm(DAY, "satya", "SENSEX", ChartLines.Kind.BREAKOUT,
                new ChartLines.Lines("CE", 80_000, 79_900, 80_200, 6, 25), 1, LocalTime.of(14, 45), 79_950, "MAYBE", null))
                .hasMessageContaining("PAPER or LIVE");
    }

    /** Review 28 Nov 2026: PAPER-1's refused buy left the line DONE, and SIGNAL-1 on the same tick then bought nothing. */
    @Test
    void theModelsRefusedBuyDoesNotStopTheSignalSourcesOwn() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        paper.refuse = true;
        index("10:02:00", 23_102);                         // PAPER-1 handles the tick first, then SIGNAL-1
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("REFUSED");
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("TRIGGERED");
        assertThat(status(line.id())).isEqualTo("FIRED");
        assertThat(signal.oms.livePositions()).hasSize(1);
        assertThat(jdbc.queryForObject("select count(*) from exec.signal_decision where strategy_id = 'chart-line'",
                Integer.class)).isEqualTo(1);
        assertThat(store.events(DAY)).extracting(ChartLineStore.Event::kind).contains("REOPENED");

        // ... but a line the owner asked to exit is never opened again
        store.requestExit(line.id(), "owner", 23_102);
        signal.reload();
        quote("10:03:00", 103, 104, 103);
        quote("10:03:01", 103, 104, 103);
        signal.lines.refresh();
        assertThat(status(line.id())).isEqualTo("DONE");
        assertThat(store.fire(line.id(), "SIGNAL-1", 23_110)).isFalse();
    }

    /** Review 28 Nov 2026: a claim writes the session's leg with the line, so a line is never DONE while one buys. */
    @Test
    void aLineIsNeverDoneWhileASessionHoldsItsClaim() {
        index("10:00:00", 23_080);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        assertThat(store.claim(line.id(), 501, "PAPER-1", 23_102)).isEqualTo("ARMED");
        assertThat(store.claim(line.id(), 501, "PAPER-1", 23_102)).as("never a second claim of one session").isNull();
        assertThat(store.claim(line.id(), 502, "SIGNAL-1", 23_102)).as("the other session joins").isEqualTo("FIRED");
        store.leg(new ChartLineStore.Leg(line.id(), 501, "PAPER-1", "REFUSED", "capital", null, null, null, null, null,
                null, null));
        assertThat(status(line.id())).as("SIGNAL-1's claim still works it").isEqualTo("FIRED");
        store.leg(new ChartLineStore.Leg(line.id(), 502, "SIGNAL-1", "REFUSED", "capital", null, null, null, null, null,
                null, null));
        assertThat(status(line.id())).isEqualTo("DONE");
        assertThat(store.claim(line.id(), 501, "PAPER-1", 23_102)).as("a refused session never buys it again").isNull();
    }

    /** Review 28 Nov 2026: a read older than one already applied never reverts a dragged stop nor publishes it. */
    @Test
    void aStaleReadNeverRevertsAMovedStop() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:02:00", 23_102);
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_110);
        List<Line> stale = signal.lines.load();             // read before the drag, applied after it
        Line moved = store.move(line.id(), store.find(line.id()).orElseThrow().version(), 23_100, 23_085, 23_160,
                line.kind(), "owner", 23_110);
        signal.reload();
        signal.lines.apply(stale);
        assertThat(jdbc.queryForObject("select count(*) from exec.signal_decision where action = 'RESTOP'", Integer.class))
                .as("one RESTOP, the new stop's").isEqualTo(1);
        index("10:03:00", 23_080);                          // past the new stop (23085 - 2): sold
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("EXITING");
        assertThat(moved.stop()).isEqualTo(23_085);
    }

    /** Review 28 Nov 2026: a stop dragged before the buy filled is published once it fills, not lost. */
    @Test
    void aStopMovedBeforeTheFillIsPublishedAfterIt() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:02:00", 23_102);                          // bought, not yet filled (no quote since)
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("TRIGGERED");
        store.move(line.id(), store.find(line.id()).orElseThrow().version(), 23_100, 23_080, 23_160, line.kind(), "owner",
                23_102);
        signal.reload();
        assertThat(jdbc.queryForObject("select count(*) from exec.signal_decision where action = 'RESTOP'", Integer.class))
                .isZero();
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_105);                          // filled: the moved stop goes out now
        assertThat(jdbc.queryForObject("select count(*) from exec.signal_decision where action = 'RESTOP'", Integer.class))
                .isEqualTo(1);
    }

    /** Review 28 Nov 2026: Exit now on a fired line nobody holds ends it (it no longer blocks the index all day). */
    @Test
    void exitNowEndsAFiredLineNobodyHolds() {
        index("10:00:00", 23_080);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        store.fire(line.id(), "test", 23_102);               // fired, no session's leg (a crashed buy)
        store.requestExit(line.id(), "owner", 23_102);
        assertThat(status(line.id())).isEqualTo("DONE");
        assertThat(arm(23_150, 23_120, 23_200, "14:45").status()).as("the index is free again").isEqualTo("ARMED");
    }

    @Test
    void aRestartedSessionNeverTakesALineFiredBeforeItStarted() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:02:00", 23_102);
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_105);
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("OPEN");

        // SIGNAL-1 restarts (a live session does not restore positions): the new one marks the old leg LOST and,
        // seeing the line FIRED, never buys it, whatever the index does
        Book restarted = new Book("SIGNAL-1", ++sessions, signal.recorder);
        restarted.reload();
        assertThat(restarted.lines.watched()).isEmpty();
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("LOST");
        index("10:05:00", 23_090);
        index("10:06:00", 23_103, restarted);
        assertThat(restarted.oms.livePositions()).isEmpty();
        assertThat(jdbc.queryForObject("select count(*) from exec.signal_decision where strategy_id = 'chart-line'",
                Integer.class)).as("the entry is published once").isEqualTo(1);
        assertThat(status(line.id())).as("PAPER-1 still holds it").isEqualTo("FIRED");
    }

    @Test
    void aLineCancelledSinceTheLastReadIsNeverBought() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        store.cancel(line.id(), null, "owner", "cancelled by the owner", 23_080);   // no reload: the sessions still hold it ARMED
        index("10:02:00", 23_102);
        assertThat(paper.oms.livePositions()).isEmpty();
        assertThat(signal.oms.livePositions()).isEmpty();
        assertThat(status(line.id())).isEqualTo("CANCELLED");
        assertThat(legs(line.id())).isEmpty();
        assertThat(paper.lines.watched()).isEmpty();
    }

    @Test
    void turnedOffCancelsAWaitingLineAndAPassedValidUntilExpiresOne() {
        index("10:00:00", 23_080);
        Line first = arm(23_100, 23_070, 23_160, "14:45");
        off.set(true);
        paper.reload();
        assertThat(status(first.id())).isEqualTo("CANCELLED");
        assertThat(store.find(first.id()).orElseThrow().reason()).contains("turned OFF");
        off.set(false);

        Line second = arm(23_100, 23_070, 23_160, "10:30");
        clock.set(at("10:31:00"));
        paper.reload();
        assertThat(status(second.id())).isEqualTo("EXPIRED");
        index("10:32:00", 23_103);
        assertThat(paper.oms.livePositions()).isEmpty();
    }

    /** L2 (plan section 7): the owner's chart-line kill switch (Telegram /kill, V46) cancels waiting lines. */
    @Test
    void theStrategysKillSwitchCancelsWaitingLines() {
        Book watched = new Book("PAPER-1", ++sessions, null, tenant);
        index("10:00:00", 23_080);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        jdbc.update("insert into exec.kill_switch (tenant_id, scope, strategy_id, reason, engaged_by) values "
                + "(?, 'STRATEGY', 'chart-line', 'telegram /kill chart-line', 'owner')", tenant);
        watched.reload();
        assertThat(status(line.id())).isEqualTo("CANCELLED");
        assertThat(store.find(line.id()).orElseThrow().reason()).contains("kill switch").contains("telegram /kill");
        assertThat(store.strategyKill(tenant + 1, "chart-line")).as("another tenant's kill: not the owner's").isNull();
    }

    /** D7: from 15:15 the frozen index no longer counts; the synthetic K + C - P does. */
    @Test
    void afterQuarterPastThreeTheStopFollowsTheSyntheticIndex() {
        index("14:30:00", 23_080);
        quote("14:30:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("14:32:00", 23_102);
        quote("14:32:01", 99.5, 100, 100);
        index("14:32:01", 23_105);
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("OPEN");
        index("15:16:00", 23_050);                          // the closing auction's index: past the stop, not counted
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("OPEN");
        clock.set(at("15:16:30"));
        paper.lines.onSynthetic("NIFTY", 23_090);           // inside the lines: nothing
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("OPEN");
        paper.lines.onSynthetic("NIFTY", 23_066);           // the buffer past the stop on the synthetic: sold
        assertThat(legStatuses(line.id(), "PAPER-1")).containsExactly("EXITING");
        assertThat(store.events(DAY)).filteredOn(e -> e.kind().equals("CHART_STOP"))
                .singleElement().extracting(ChartLineStore.Event::detail).isEqualTo("synthetic K+C-P");
        clock.set(at("14:00:00"));
        signal.lines.onSynthetic("NIFTY", 23_000);          // before 15:15 the synthetic is ignored
        assertThat(legStatuses(line.id(), "SIGNAL-1")).containsExactly("OPEN");
    }

    @Test
    void exitNowSellsEverySessionsPosition() {
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:02:00", 23_102);
        quote("10:02:01", 99.5, 100, 100);
        index("10:02:01", 23_105);
        store.requestExit(line.id(), "owner", 23_105);
        paper.reload();
        signal.reload();
        quote("10:03:00", 103, 104, 103);
        quote("10:03:01", 103, 104, 103);
        paper.lines.refresh();
        signal.lines.refresh();
        assertThat(store.legs(DAY)).hasSize(2).allSatisfy(g -> {
            assertThat(g.status()).isEqualTo("CLOSED");
            assertThat(g.exitReason()).isEqualTo("CHART_EXIT");
        });
        assertThat(status(line.id())).isEqualTo("DONE");
        assertThatThrownBy(() -> store.requestExit(line.id(), "owner", 23_105)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aGapPastTheEntryVoidsTheLine() {
        index("10:00:00", 23_080);
        Line line = arm(23_100, 23_070, 23_160, "14:45");
        index("10:03:00", 23_109);                          // 9 past, the no-chase limit is 8
        assertThat(status(line.id())).isEqualTo("VOID");
        assertThat(paper.oms.livePositions()).isEmpty();
        assertThat(arm(23_150, 23_120, 23_200, "14:45").status()).as("the index is free again").isEqualTo("ARMED");
    }

    @Test
    void aBracketKeepsOneTradePerIndexAndTheFirstFillCancelsTheOthers() {
        // user 29 Nov 2026: up to 3 waiting lines per index, "first fill cancels rest"
        index("10:00:00", 23_080);
        quote("10:00:00", 99.5, 100, 100);
        Line up = arm(23_100, 23_070, 23_160, "14:45");                       // a CE breakout above the range
        Line down = arm("PE", 23_050, 23_090, 23_000, "14:45");               // a PE breakdown below it
        Line higher = arm(23_120, 23_090, 23_180, "14:45");
        assertThatThrownBy(() -> arm(23_130, 23_100, 23_190, "14:45")).hasMessageContaining("at most 3 waiting chart lines");

        index("10:02:00", 23_102);                          // the CE line's entry: both sessions buy it
        assertThat(status(up.id())).isEqualTo("FIRED");
        assertThat(legStatuses(up.id(), "PAPER-1")).containsExactly("TRIGGERED");
        assertThat(legStatuses(up.id(), "SIGNAL-1")).containsExactly("TRIGGERED");
        assertThat(status(down.id())).as("the others wait while it buys").isEqualTo("ARMED");
        index("10:02:00", 23_122);                          // the higher line's entry while the first is still buying
        assertThat(status(higher.id())).as("one FIRED line per index: it keeps waiting").isEqualTo("ARMED");
        assertThat(legStatuses(higher.id(), "PAPER-1")).isEmpty();
        assertThatThrownBy(() -> arm("PE", 23_050, 23_090, 23_000, "14:45")).hasMessageContaining("is in a trade");

        quote("10:02:01", 99.5, 100, 100);                  // the buys fill: the others are cancelled
        index("10:02:01", 23_105);
        assertThat(legStatuses(up.id(), "PAPER-1")).containsExactly("OPEN");
        assertThat(status(down.id())).isEqualTo("CANCELLED");
        assertThat(status(higher.id())).isEqualTo("CANCELLED");
        assertThat(store.find(down.id()).orElseThrow().reason()).contains("#" + up.id() + " was bought first");
        index("10:10:00", 23_049);                          // the cancelled PE's entry: no put is bought
        assertThat(paper.oms.livePositions()).noneMatch(p -> p.contract().symbol().endsWith("PE"));
        assertThat(legStatuses(down.id(), "PAPER-1")).isEmpty();
    }

    @Test
    void earlierDaysLinesAreClosedWhenASessionStarts() {
        jdbc.update("insert into exec.chart_line (session_date, created_by, underlying, option_side, entry_kind, "
                + "entry_price, stop_price, target_price, buffer_points, no_chase_points, lots, valid_until, status) values "
                + "(?, 'owner', 'NIFTY', 'CE', 'BREAKOUT', 23100, 23070, 23160, 2, 8, 1, '14:45', 'ARMED')", DAY.minusDays(3));
        new Book("PAPER-1", ++sessions, null);
        assertThat(jdbc.queryForObject("select status from exec.chart_line where session_date = ?", String.class,
                DAY.minusDays(3))).isEqualTo("EXPIRED");
    }

    private void index(String time, double price) {
        index(time, price, null);
    }

    private void index(String time, double price, Book extra) {
        clock.set(at(time));
        spot.put("NIFTY", price);
        paper.lines.onIndexTick("NIFTY", price);
        signal.lines.onIndexTick("NIFTY", price);
        if (extra != null) {
            extra.lines.onIndexTick("NIFTY", price);
        }
    }

    private void quote(String time, double bid, double ask, double ltp) {
        Instant at = at(time);
        clock.set(at);
        OptionTick tick = new OptionTick(at, at, "NIFTY", 1, 7, "NIFTY 23100 CE", DAY.plusDays(1), 23100,
                OptionTick.OptionType.CE, 65, ltp, 0L, 0.0, 0.0, 0.0,
                DepthLevels.of(new double[] {bid}, new long[] {10_000}, new int[] {1}),
                DepthLevels.of(new double[] {ask}, new long[] {10_000}, new int[] {1}),
                0.1, 0.5, 0.001, -10.0, 12.0, 1.0, at, true, true);
        for (Book b : List.of(paper, signal)) {
            b.oms.observe(tick);
            b.broker.accept(tick);
        }
    }

    private static Instant at(String time) {
        return DAY.atTime(LocalTime.parse(time)).atZone(MarketTime.IST).toInstant();
    }
}
