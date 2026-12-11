package com.autotrade.execution;

import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.CapitalPolicy;
import com.autotrade.account.EntryDecision;
import com.autotrade.account.TradeMode;
import com.autotrade.broker.BrokerException;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.Side;

/**
 * Live execution L1: runs one follower account's PAPER or DRY_RUN intents of a day, in decision order (time, then the
 * live set's priority), sizing and refusing as PAPER-1's risk engine does for the same equity (sizing parity, 16 Oct):
 * <ul>
 *   <li><b>ENTER (single leg)</b>: skipped when the account already holds that strategy's position on the underlying.
 *       Budget = the decision's budget x equity / reference capital x subscription multiplier, raised by the RVOL boost
 *       on spare capital only (at most 97 % of free capital, never below the budget). A budget under one lot refuses.
 *       The scale fixed at this entry = budget / (intended lots x lot size x price); lots = max(1, floor(strategy lots x
 *       scale)), as BudgetSizing; then the size step (0 = one-lot pilot) and the signal's liquidity ceiling.
 *       <b>Pool</b> (follower-risk v24, A-745): below the file's {@code pool.below_equity} the strategy's share and the size
 *       step are not used: the entry takes the free capital (within the broker's usable funds) up to the pool's risk cap,
 *       with the pool's open-position and low-priority limits ({@link #poolLots}); the same checks follow. v28 (at most
 *       Rs 1 L, one position): the stop-risk cap does not size the entry down; its broker stop is fitted to the day's loss
 *       room instead, before the order and again on the fill ({@link #fitPoolStop}, {@link #fitStopToRoom}), and a
 *       RESTOP never moves it looser than that room.</li>
 *   <li><b>ADD</b>: max(1, floor(strategy lots x the position's scale)); none in the one-lot pilot.</li>
 *   <li><b>ENTER straddle</b> (both legs, one leg group): lots = floor(min(budget, free capital) / ((call ask + put ask)
 *       x lot size)), as the OMS sizes a straddle (it shrinks to free capital; a single leg is refused instead).</li>
 *   <li><b>Checks</b>, in the risk engine's order: daily loss (latched for the day once reached), open positions (not
 *       for adds; a straddle counts two), lots per underlying, capital (premium in use + this entry <= equity), broker
 *       funds in DRY_RUN (with the buffer).</li>
 *   <li><b>EXIT</b>: closes the matching position (a straddle leg by its side) at the signal's price; skipped when the
 *       account holds none.</li>
 * </ul>
 * <b>Retry</b>: an add refused for capital stays pending while its position is open and is retried whenever an exit
 * frees capital, at that moment's ask (as PAPER-1's strategies re-ask every snapshot; entries are not retried).
 * <b>Replay depth ceiling</b>: a position (entry plus adds, each straddle leg) never exceeds what the signal account's
 * own position got filled through the same order book (its trade.position quantity: PAPER-1's rules slice entries to
 * the visible depth and cancel the rest after the entry timeout). This stands in for depth in replays only; a live
 * follower's own broker book decides its fills.
 * Fills are simulated at the signal's price moved against the account by the risk file's adverse bps; charges from the
 * cost model. DRY_RUN records the order it would have sent; broker funds are {@code simulatedBrokerFunds} (a real broker
 * read in L2). LIVE intents run only on a LIVE venue ({@link FollowerVenue#live()}), and a LIVE venue runs nothing else.
 * Known difference from PAPER-1: the day net is realised only.
 */
public final class FollowerSimulator {

    /** One account's day: intents executed, skipped and rejected, positions closed and their net. */
    public record DayResult(String account, int executed, int skipped, int rejected, int closed, double net,
                            Map<String, Integer> reasons) {
    }

    private record Pending(long intentId, long copyGroupId, String mode, String action, String strategyId, String underlying,
                           String side, long token, String instrumentKey, String symbol, int lotSize, double price,
                           double budget, double referenceCapital, int lots, String legGroup, Instant at, String reason,
                           double sizeMultiplier, double strategyLots, double intendedLots, double liquidityLots,
                           double rvol, double callAsk, double putAsk, double bookQuantity, double stopPct,
                           int fixedLots, Map<String, Double> setBudgets, boolean lineLive, double indexStop,
                           double chartLineId, boolean lotsUpTo) {
    }

    /** A broker exit is sent this many times at most, this far apart (code review 3 Nov 2026). */
    static final int EXIT_ATTEMPTS = 5;
    /**
     * The signal account's exit reasons that mean its own simulated entry did not fill (OrderManager), not a strategy
     * decision: a follower holding its own fill never sells on them (24 Nov 2026; signal-source v3 makes them rare).
     */
    static final Set<String> SIGNAL_NOT_FILLED = Set.of("ENTRY_NOT_FILLED", "LEG_NOT_FILLED");
    static final java.time.Duration EXIT_RETRY_AFTER = java.time.Duration.ofSeconds(10);
    /**
     * A LIVE entry older than this is refused (code review 3 Nov 2026); so is one from its broker's last LIVE entry
     * ({@link BrokerRules}; 16 Nov 2026, A1: it was one 15:10 for every broker).
     */
    static final java.time.Duration LIVE_ENTRY_MAX_AGE = java.time.Duration.ofSeconds(60);
    /**
     * Review 8 Nov 2026: a position whose broker stop is not confirmed armed this many times in a row (it is tried again
     * every turn) stops the account's entries (an alert); a stop the broker refused is tried again after
     * {@link #PROTECT_RETRY_AFTER}.
     */
    static final int UNARMED_KILL_AFTER = 5;
    static final java.time.Duration PROTECT_RETRY_AFTER = java.time.Duration.ofSeconds(60);
    /** Review 8 Nov 2026: a stop place that failed (not refused by the broker) is tried again after this. */
    static final java.time.Duration PROTECT_BACK_OFF = java.time.Duration.ofSeconds(30);
    private static final Logger log = LoggerFactory.getLogger(FollowerSimulator.class);

    /** The wall clock of the LIVE entry checks (tests set their own). */
    private java.time.Clock clock = java.time.Clock.systemUTC();
    /** Each broker's last LIVE entry ({@link #withBrokerRules}); none: every LIVE entry is refused. */
    private BrokerRules brokerRules;

    private final JdbcTemplate jdbc;
    private final AccountStore accounts;
    private final CostModel costs;
    private final FollowerRisk risk;
    private final FollowerVenue venue;
    private final QuoteSource quotes;            // null: capital-refused adds are not retried
    private final KillSwitches kills;
    private final TradingDay tradingDay;
    private final LiveStrategies liveStrategies;
    private final AccountIndices indices;

    public FollowerSimulator(DataSource dataSource, CostModel costs, FollowerRisk risk, double simulatedBrokerFunds) {
        this(dataSource, costs, risk, simulatedBrokerFunds, null);
    }

    /** With {@code quotes}, a capital-refused add is retried when the account's capital frees (see {@link #retry}). */
    public FollowerSimulator(DataSource dataSource, CostModel costs, FollowerRisk risk, double simulatedBrokerFunds,
                             QuoteSource quotes) {
        this(dataSource, costs, risk, new SimulatedVenue(dataSource, simulatedBrokerFunds), quotes);
    }

    /** Orders through {@code venue} (a {@link BrokerVenue} for a broker-routed account). */
    public FollowerSimulator(DataSource dataSource, CostModel costs, FollowerRisk risk, FollowerVenue venue,
                             QuoteSource quotes) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.accounts = new AccountStore(dataSource);
        this.costs = costs;
        this.risk = risk;
        this.venue = venue;
        this.quotes = quotes;
        this.kills = new KillSwitches(dataSource);
        this.tradingDay = new TradingDay(dataSource);
        this.liveStrategies = new LiveStrategies(dataSource);
        this.indices = new AccountIndices(dataSource);
        this.spotStops = SpotTargets.stops(dataSource);
        this.spotTargets = new SpotTargets(dataSource);
    }

    /** V60: chart lines' index stops on this side (written when a chart-line entry fills, moved by RESTOP). */
    private final SpotTargets spotStops;
    /** V56: the spot exits; a manual buy with index lines gets its target line here when it fills (10 Dec 2026). */
    private final SpotTargets spotTargets;

    private String workerId;                     // set by an execution worker: claim intents before running them
    private Long leaseEpoch;                     // the worker's lease epoch, recorded on every order (fencing)
    private final Map<String, Day> days = new java.util.HashMap<>();   // per account and date, across worker ticks
    private final Set<String> protectionChecked = java.util.concurrent.ConcurrentHashMap.newKeySet();   // account:date, stops verified
    private final Map<Long, Integer> unarmedTries = new java.util.HashMap<>();   // position -> stop not confirmed, in a row
    private final Map<Long, Instant> protectRetryAt = new java.util.HashMap<>(); // position -> its stop's next try
    private final Map<String, Integer> stopEnds = new java.util.HashMap<>();     // G1: date:position -> stop ends today
    private final Map<String, Instant> triggeredSince = new java.util.HashMap<>(); // G2: account:tag -> first seen triggered
    private final Set<String> triggeredAlerted = new HashSet<>();                 // G2: account:tag said resting unfilled
    private final Map<Long, Gap> gapped = new java.util.HashMap<>();              // G2: position -> chased, still open

    /** G2: a position whose stop gapped and was chased, and is still (partly) open: chased again while under its trigger. */
    private record Gap(long accountId, String symbol, String instrumentKey, double trigger, Instant chasedAt) {
    }

    /** G1 (9 Dec 2026): the stop ends of one position in a day (its slices at one look count once) that stop entries. */
    static final int STOP_ENDS_KILL_AFTER = 3;
    /**
     * G1 review: a stop cancelled at the broker (not rejected) is placed again after this, the first time in a day: a
     * person who cancels it in the broker's app to sell by hand gets the time to sell (the guard then sees the broker
     * holding less and places nothing), and an RMS cancel is re-armed seconds later. Later ends wait
     * {@link #PROTECT_BACK_OFF} (a stop the exchange keeps rejecting is not placed again every turn).
     */
    static final java.time.Duration STOP_REARM_GRACE = java.time.Duration.ofSeconds(15);
    /** G2 (9 Dec 2026): how long a triggered stop may rest unfilled with the bid under its limit before it is chased. */
    static final java.time.Duration STOP_GAP_AFTER = java.time.Duration.ofSeconds(5);
    /** G2: a triggered stop still resting this long (no bid, or the bid at its limit) is audited once (an alert). */
    static final java.time.Duration STOP_TRIGGERED_ALERT_AFTER = java.time.Duration.ofSeconds(30);
    /** G1/G2 act only while the contracts trade (IST): a stop the exchange ends at the close is not placed again. */
    static final java.time.LocalTime STOP_WATCH_FROM = java.time.LocalTime.of(9, 15);
    static final java.time.LocalTime STOP_WATCH_UNTIL = java.time.LocalTime.of(15, 29);
    private java.time.Duration stopRearmGrace = STOP_REARM_GRACE;
    private java.time.Duration stopGapAfter = STOP_GAP_AFTER;
    private java.time.Duration stopTriggeredAlertAfter = STOP_TRIGGERED_ALERT_AFTER;
    private java.util.function.Supplier<Instant> stopClock = Instant::now;

    /** Tests: G1's grace, G2's waits and the clock their market hours are read from. */
    FollowerSimulator withStopWatch(java.time.Duration rearmGrace, java.time.Duration gapAfter, java.time.Duration alertAfter,
                                    java.util.function.Supplier<Instant> clock) {
        this.stopRearmGrace = rearmGrace;
        this.stopGapAfter = gapAfter;
        this.stopTriggeredAlertAfter = alertAfter;
        this.stopClock = clock;
        return this;
    }

    private boolean stopWatchHours() {
        java.time.LocalTime t = stopClock.get().atZone(java.time.ZoneId.of("Asia/Kolkata")).toLocalTime();
        return !t.isBefore(STOP_WATCH_FROM) && t.isBefore(STOP_WATCH_UNTIL);
    }

    /** Makes this an execution worker's simulator: intents are claimed by {@code id} and orders carry the epoch. */
    public FollowerSimulator asWorker(String id, long epoch) {
        this.workerId = id;
        this.leaseEpoch = epoch;
        return this;
    }

    /**
     * Why new entries and adds are held this turn (null: not held). Set by the execution worker before each turn from its
     * reconciliation state (review 2 Dec 2026, from zt-mcp-forecast's F-12: a failed broker read still counted as a
     * reconciliation, so entries went on while hand trades could not be seen). Exits, stops and restops are never held.
     */
    private volatile String entryHold;

    /** The broker's positions at the worker's last reconciliation (null: not known); see {@link #brokerDayNet}. */
    private volatile BrokerReconciler.BrokerDay brokerDay;

    /** The execution worker's latest broker positions for this account, read by the daily loss stop. */
    public FollowerSimulator withBrokerDay(BrokerReconciler.BrokerDay day) {
        this.brokerDay = day;
        return this;
    }

    /** Holds new entries and adds with {@code reason} (null releases them); see {@link #entryHold}. */
    public FollowerSimulator holdEntries(String reason) {
        this.entryHold = reason;
        return this;
    }

    private java.time.Duration protectBackOff = PROTECT_BACK_OFF;

    /** Tests: how long a stop place that failed waits before it is tried again (the waits now running end). */
    FollowerSimulator withProtectBackOff(java.time.Duration backOff) {
        this.protectBackOff = backOff;
        protectRetryAt.clear();
        return this;
    }

    /**
     * The broker rules whose last LIVE entry the account's broker is held to (the execution worker's; 16 Nov 2026, A1).
     * Without them no LIVE entry is taken.
     */
    public FollowerSimulator withBrokerRules(BrokerRules rules) {
        this.brokerRules = rules;
        return this;
    }

    /** Tests: the clock the LIVE entry checks read (signal age, last entry time). */
    FollowerSimulator withClock(java.time.Clock clock) {
        this.clock = clock;
        return this;
    }

    /** A capital-refused add waiting for capital: the add's decision and the position it belongs to. */
    private record Retry(Pending add, long positionId) {
    }

    /** The state of one account's day while its intents run. */
    private final class Day {
        final BrokerAccount account;
        final LocalDate date;
        final CapitalPolicy policy = new CapitalPolicy(risk.limits());
        final double equity;
        final double dailyLossLimit;                 // the account's own rupee limit (V25), NaN = the risk file's %
        boolean dailyLossLatched;
        boolean dailyLossStopped;                    // v11: the loss with open positions reached the limit: all sold
        Instant lossCheckedAt;                       // v11: the last mark of the open positions
        Instant lossFlattenAt;                       // v11: the last sale of what was still open after the stop
        int lossFlattenTries;                        // v11: sales after the stop (each waits twice as long, to 5 min)
        final List<Retry> retries = new ArrayList<>();
        final Map<String, Integer> retried = new LinkedHashMap<>();

        Day(BrokerAccount account, LocalDate date) {
            this.account = account;
            this.date = date;
            this.equity = CapitalPolicy.equity(account, accounts.capitalMovements(account.id(), date),
                    realisedNet(account.id(), account.equityFrom(), date));
            this.dailyLossLimit = dailyLossLimit(account.id());
        }

        double todayNet() {
            return realisedNet(account.id(), date, date.plusDays(1));
        }
    }

    /**
     * Runs the account's not yet run intents of the day. Called once for a replayed day, or on every worker tick: the
     * day's state (the daily loss latch, pending retries) lives on between calls and is rebuilt from the database the
     * first time (after a restart).
     */
    /**
     * Whether a person's exit waits for this account's lane (user 6 Dec 2026, exits still slow on 4 Dec): {@link #run}
     * then stops at its next safe point (before its broker reads, before the next intent) and the rest runs next turn.
     */
    private java.util.function.BooleanSupplier yieldTo = () -> false;

    public FollowerSimulator yieldTo(java.util.function.BooleanSupplier exitWaiting) {
        this.yieldTo = exitWaiting == null ? () -> false : exitWaiting;
        return this;
    }

    /**
     * The account's exits against this turn's account-wide steps ({@link ExitGate}, user 7 Dec 2026: exits run on their own
     * thread now, beside the turn): stop fills, late fills, stops re-armed and the daily-loss check wait for the next turn
     * while an exit runs. {@link ExitGate#OPEN} (replays, tests): never.
     */
    private ExitGate exitGate = ExitGate.OPEN;

    public FollowerSimulator exitGate(ExitGate gate) {
        this.exitGate = gate == null ? ExitGate.OPEN : gate;
        return this;
    }

    /**
     * How long {@link #flatten} waits for a position another step is selling or re-stopping ({@link PositionLocks}); zero
     * (the turn's own flatten): it only tries, and leaves a busy position to the exit that holds it.
     */
    private java.time.Duration positionWait = java.time.Duration.ZERO;
    /**
     * How long {@link #flatten} keeps trying a sale that did not reach the broker or did not fill (user 7 Dec 2026, "no
     * exception to this"); zero: one try, as before.
     */
    private java.time.Duration exitRetryFor = java.time.Duration.ZERO;
    /** Sleeps between an exit's tries (tests: none). */
    private java.util.function.LongConsumer exitPause = FollowerSimulator::pause;

    /** Makes this simulator a person's exit: it waits for its positions and keeps trying a sale for {@code retryFor}. */
    public FollowerSimulator asExit(java.time.Duration positionWait, java.time.Duration retryFor) {
        this.positionWait = positionWait;
        this.exitRetryFor = retryFor;
        return this;
    }

    /** Whether this worker still holds the account's lease an exit started under (checked before every try again). */
    private java.util.function.BooleanSupplier stillLeased = () -> true;

    public FollowerSimulator whileLeased(java.util.function.BooleanSupplier leased) {
        this.stillLeased = leased;
        return this;
    }

    FollowerSimulator exitPause(java.util.function.LongConsumer pause) {
        this.exitPause = pause;
        return this;
    }

    private static void pause(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The gate for one account-wide step of the turn: true when no exit runs on the account (the caller ends it with
     * {@link ExitGate#endTurn}); false: the step is left for the next turn.
     */
    private boolean turnStep(Map<String, Integer> reasons) {
        if (exitGate.tryTurn()) {
            return true;
        }
        reasons.merge("WAITS_FOR_EXIT", 1, Integer::sum);
        return false;
    }

    /** Every stop of the account is checked again on the next turn (an exit beside the turn may have left a rest). */
    public void recheckProtection(long accountId) {
        protectionChecked.removeIf(k -> k.startsWith(accountId + ":"));
    }

    private boolean yielding(Map<String, Integer> reasons) {
        if (!yieldTo.getAsBoolean()) {
            return false;
        }
        reasons.merge("YIELDED_TO_EXIT", 1, Integer::sum);
        return true;
    }

    public DayResult run(BrokerAccount account, long copyGroupId, LocalDate date) {
        // the day's state is rebuilt (latch and retries restored from the database) when the account's sizing settings
        // change, so an edit on the Accounts page applies from the next turn, not the next day
        String prefix = account.id() + ":" + date + ":";
        String key = prefix + account.allocatedCapital() + "/" + account.equityMode() + "/" + account.sizeStepPct() + "/"
                + dailyLossLimit(account.id());
        boolean personChanged = false;
        if (!days.containsKey(key)) {
            // user 10 Dec 2026 ("manual override should always be honored"): a day already running whose capital or loss
            // limit a person changed is judged by the new settings, not latched by what the old ones refused
            personChanged = days.keySet().stream().anyMatch(k -> k.startsWith(prefix));
            days.keySet().removeIf(k -> k.startsWith(prefix));
        }
        boolean changedNow = personChanged;
        Day day = days.computeIfAbsent(key, k -> restore(new Day(account, date), copyGroupId, changedNow));
        int executed = 0, skipped = 0, rejected = 0, closed = 0;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        boolean sessionLost = venue.broker() && sessionLost(account);
        BrokerException lostBy = null;                         // what lost it this turn (null: known lost before)
        if (yielding(reasons)) {
            // nothing read or sent this turn: the waiting exit has the lane; every step below runs next turn
            return new DayResult(account.displayName(), 0, 0, 0, 0, day.todayNet(), reasons);
        }
        // user 7 Dec 2026: a person's exit runs beside this turn now; each account-wide step below books or re-arms what an
        // exit may be selling right now, so it runs only while no exit runs (ExitGate) and is otherwise left for next turn
        List<FollowerVenue.StopTriggered> triggered = null;    // G2: null = the stops were not looked at this turn
        if (venue.broker() && !sessionLost && turnStep(reasons)) {
            try {
                FollowerVenue.StopWatch watch = venue.watchStops(account);
                for (FollowerVenue.StopFill stop : watch.fills()) {             // stops that sold while held
                    book(day, stop.positionId(), stop.quantity(), stop.price(), stop.at(), "BROKER_STOP");
                    closed++;
                }
                if (stopWatchHours()) {
                    Map<Long, List<FollowerVenue.StopEnded>> endedBy = new LinkedHashMap<>();
                    for (FollowerVenue.StopEnded e : watch.ended()) {
                        if (e.ours()) {
                            recheckProtection(account.id());         // our own cancel left it open: re-armed below
                        } else {
                            endedBy.computeIfAbsent(e.positionId(), k -> new ArrayList<>()).add(e);
                        }
                    }
                    endedBy.values().forEach(ended -> stopEnded(day, ended));   // G1: re-armed below
                    triggered = watch.triggered();
                }
            } catch (BrokerException e) {
                if (e.kind() == BrokerException.Kind.SESSION) {
                    sessionLost = true;
                    lostBy = e;
                    loseSession(account, e);
                } else {
                    reasons.merge("STOP_READ_" + e.kind(), 1, Integer::sum);     // read again next turn
                }
            } finally {
                exitGate.endTurn();
            }
        }
        if (venue.broker() && !sessionLost && turnStep(reasons)) {
            try {
                adoptLateFills(day);
            } catch (BrokerException e) {
                if (e.kind() == BrokerException.Kind.SESSION) {
                    sessionLost = true;
                    lostBy = e;
                    loseSession(account, e);
                } else {
                    reasons.merge("LATE_FILL_READ_" + e.kind(), 1, Integer::sum);
                }
            } finally {
                exitGate.endTurn();
            }
        }
        // review 8 Nov 2026: marked checked only once every open position's stop is confirmed armed (it was marked
        // before the check, so a position whose stop failed after a redeploy stayed without one all day); tried each turn
        String checked = account.id() + ":" + date;
        if (venue.broker() && !sessionLost && !protectionChecked.contains(checked) && turnStep(reasons)) {
            try {
                int unarmed = ensureProtected(day);         // recovery: every open position has its broker stop
                if (unarmed < 0) {
                    sessionLost = true;
                } else if (unarmed == 0) {
                    protectionChecked.add(checked);
                }
            } finally {
                exitGate.endTurn();
            }
        }
        if (venue.broker() && !sessionLost && triggered != null) {
            try {
                closed += chaseGappedStops(day, triggered);
            } catch (BrokerException e) {
                if (e.kind() != BrokerException.Kind.SESSION) {
                    throw e;
                }
                sessionLost = true;
                lostBy = e;
                loseSession(account, e);
            }
        }
        // v11's own-limit stop, or (review 19 Nov 2026) a member workspace's limit on a LIVE broker account. Review 7 Dec
        // 2026: never waits for an exit (it could be minutes late): its marks are reads, its latch only stops entries, and
        // its flatten takes each position's lock (one an exit is selling is said busy and sold again after its back-off)
        if ((risk.dailyLossCountsOpen() || venue.live()) && venue.broker() && !sessionLost) {
            try {
                String stop = dailyLossStop(day);
                if (stop != null) {
                    reasons.merge(stop, 1, Integer::sum);
                }
            } catch (BrokerException e) {
                if (e.kind() != BrokerException.Kind.SESSION) {
                    throw e;
                }
                sessionLost = true;
                lostBy = e;
                loseSession(account, e);
            } finally {
                exitGate.endTurn();
            }
        }
        List<Pending> pending = pending(account.id(), copyGroupId, date);
        Set<Long> handled = new HashSet<>();
        for (Pending p : pending) {
            if (handled.contains(p.intentId())) {
                continue;                                          // the second leg of a straddle already handled
            }
            if (yielding(reasons)) {
                break;                                             // the rest are still pending: read again next turn
            }
            handled.add(p.intentId());
            List<String> outcomes = new ArrayList<>();
            if (sessionLost) {
                // entries refused; exits wait for the next login. Review 8 Nov 2026: so does an entry with orders already at
                // the broker (it is resumed by tag after the login; refused, its fill would have no position or stop)
                if (!holdsOnly(p) && !(venue.broker() && hasOrders(p.intentId(), "ENTRY"))) {
                    outcomes.add(refuseToTwin(account, p, brokerCode(lostBy), lostBy != null && lostBy.isNoMarketData()
                            ? lostBy.getMessage() : "the broker session is not valid: log in again"));
                } else {
                    outcomes.add("PENDING_BROKER_SESSION");
                }
            } else {
                java.util.concurrent.locks.ReentrantLock tenantLock = risk.combined() != null && venue.broker()
                        && !holdsOnly(p) ? TENANT_ENTRY_LOCKS.computeIfAbsent(account.tenantId(),
                        t -> new java.util.concurrent.locks.ReentrantLock()) : null;
                if (tenantLock != null) {
                    tenantLock.lock();
                }
                try {
                    if (p.legGroup() != null && p.action().equals("ENTER")) {
                        Pending other = pending.stream().filter(q -> q.intentId() != p.intentId()
                                && p.legGroup().equals(q.legGroup()) && q.action().equals("ENTER")).findFirst().orElse(null);
                        if (other != null) {
                            handled.add(other.intentId());
                        }
                        outcomes.addAll(enterStraddle(day, p, other));
                    } else {
                        outcomes.add(switch (p.action()) {
                            case "ENTER" -> enter(day, p);
                            case "ADD" -> onPosition(day, p, () -> add(day, p));
                            case "RESTOP" -> onPosition(day, p, () -> restop(day, p));
                            case "EXIT" -> onPosition(day, p, () -> exit(day, p));
                            default -> reject(p, "UNKNOWN_ACTION", "no such action: " + p.action());
                        });
                    }
                } catch (BrokerException e) {
                    if (e.kind() != BrokerException.Kind.SESSION) {
                        throw e;
                    }
                    sessionLost = true;
                    lostBy = e;
                    loseSession(account, e);
                    // an exit, or an entry with an order already at the broker, waits for the next login (it resumes
                    // by tag); an entry that sent nothing is refused (and an ENTER made again for the paper twin)
                    outcomes.add(holdsOnly(p) || hasOrders(p.intentId()) ? "PENDING_BROKER_SESSION"
                            : refuseToTwin(account, p, brokerCode(e), e.getMessage()));
                } finally {
                    if (tenantLock != null) {
                        tenantLock.unlock();
                    }
                }
            }
            for (String outcome : outcomes) {
                if (outcome.startsWith("PENDING")) {
                    reasons.merge(outcome, 1, Integer::sum);           // left for the next turn, nothing changed
                    continue;
                }
                reasons.merge(outcome, 1, Integer::sum);
                if (outcome.equals("EXECUTED")) {
                    executed++;
                    if (p.action().equals("EXIT")) {
                        closed++;
                    }
                } else if (outcome.startsWith("SKIPPED")) {
                    skipped++;
                } else {
                    rejected++;
                }
            }
        }
        // a retried add counts once as refused (when refused) and once more here when it later filled
        day.retried.forEach((outcome, n) -> reasons.merge(outcome, n, Integer::sum));
        executed += day.retried.getOrDefault("EXECUTED_RETRY", 0);
        rejected -= day.retried.getOrDefault("EXECUTED_RETRY", 0);
        return new DayResult(account.displayName(), executed, skipped, rejected, closed, day.todayNet(), reasons);
    }

    /** v11: how often the open positions are marked for the daily loss, and how often a stop's unsold rest is sold again. */
    static final java.time.Duration DAILY_LOSS_MARK_EVERY = java.time.Duration.ofSeconds(5);
    static final java.time.Duration DAILY_LOSS_SELL_AGAIN = java.time.Duration.ofSeconds(30);
    static final java.time.Duration DAILY_LOSS_SELL_AGAIN_MAX = java.time.Duration.ofMinutes(5);
    /** v11: own capture younger than this marks a position; older, the broker's quote is read. */
    static final java.time.Duration DAILY_LOSS_FRESH_TICK = java.time.Duration.ofSeconds(15);

    /**
     * v11 (capital.daily_loss_counts_open, user 11 Nov 2026: "Count open loss, close all"): the day's loss is the closed
     * trades' net plus what every open position would make sold at the bid now (own capture in the last minute, else the
     * broker's quote; exit charges not counted). When it reaches the limit (the account's own rupee limit, else the risk
     * file's % of equity), entries and adds stop for the day (the daily loss latch) and every open position is sold like
     * the Flatten button: broker stop off first, then sold. Audited DAILY_LOSS_STOP (a Telegram alert), once a day; what a
     * sale leaves open (a sell of unknown outcome, a contract sold by hand that reconciliation has not booked yet, a part
     * fill) is sold again after {@link #DAILY_LOSS_SELL_AGAIN}, each wait twice the last, at most
     * {@link #DAILY_LOSS_SELL_AGAIN_MAX} (every try is a FLATTEN alert). Today's session only. The limit is a trigger,
     * not a cap: the day ends below it by the move during the sale, the exit charges and up to one mark interval.
     * Returns the turn's outcome, or null when nothing happened.
     */
    private String dailyLossStop(Day day) {
        java.time.ZoneId ist = java.time.ZoneId.of("Asia/Kolkata");
        if (!day.date.equals(LocalDate.now(clock.withZone(ist)))) {
            return null;                                           // a mark is now: never on another day's replay
        }
        Instant now = clock.instant();
        if (day.dailyLossStopped) {
            java.time.Duration wait = DAILY_LOSS_SELL_AGAIN.multipliedBy(1L << Math.min(day.lossFlattenTries, 10));
            if (wait.compareTo(DAILY_LOSS_SELL_AGAIN_MAX) > 0) {
                wait = DAILY_LOSS_SELL_AGAIN_MAX;
            }
            if (day.lossFlattenAt != null && now.isBefore(day.lossFlattenAt.plus(wait)) || openPositions(day.account.id()) == 0) {
                return null;
            }
            day.lossFlattenAt = now;
            day.lossFlattenTries++;
            flatten(day.account, day.date, this::markOrEntry, "DAILY_LOSS_STOP", null, null, Map.of());
            return "DAILY_LOSS_STOP_SELL_AGAIN";
        }
        if (day.lossCheckedAt != null && now.isBefore(day.lossCheckedAt.plus(DAILY_LOSS_MARK_EVERY))) {
            return null;
        }
        day.lossCheckedAt = now;                                   // the mark interval covers the lookups below too
        long tenant = day.account.tenantId();
        // review 19 Nov 2026: a member workspace's own rupee limit (Today page) counts open LIVE positions too, and at the
        // limit sells, as v11 does for one account (it used to count closed trades and only refuse entries)
        Double memberLimit = venue.live() && tradingDay.dailySwitch(tenant) ? tradingDay.dailyLossLimit(tenant) : null;
        if (!risk.dailyLossCountsOpen() && memberLimit == null) {
            return null;
        }
        List<Map<String, Object>> open = jdbc.queryForList("select id, instrument_token, instrument_key, symbol, "
                + "quantity_open, average_entry from exec.position where broker_account_id = ? and status = 'OPEN' "
                + "and quantity_open > 0 order by id", day.account.id());
        double brokerNet = risk.dailyLossCountsOpen() ? brokerDayNet(day) : Double.NaN;
        if (open.isEmpty() && Double.isNaN(brokerNet)) {
            return null;
        }
        double limit = day.dailyLossLimit > 0 ? day.dailyLossLimit : day.equity * risk.limits().dailyLossPct() / 100;
        double openNet = 0;
        List<String> unmarked = new ArrayList<>();
        Map<Long, Double> marks = new java.util.HashMap<>();
        for (Map<String, Object> pos : open) {
            double bid = mark(day.account, pos);
            marks.put(((Number) pos.get("id")).longValue(), bid);
            if (!(bid > 0)) {
                unmarked.add((String) pos.get("symbol"));          // not known now: counted at nothing, marked next time
                continue;
            }
            openNet += (bid - ((Number) pos.get("average_entry")).doubleValue())
                    * ((Number) pos.get("quantity_open")).longValue();
        }
        double closedNet = day.todayNet();
        // review 2 Dec 2026 (zt-mcp-forecast's broker-M2M gate): the worse of our books and the broker's own day, so trades
        // made by hand (released at reconciliation, or not yet seen) count toward the account's limit too
        double ourNet = closedNet + openNet;
        boolean brokerWorse = !Double.isNaN(brokerNet) && brokerNet < ourNet;
        double accountNet = brokerWorse ? brokerNet : ourNet;
        boolean accountHit = risk.dailyLossCountsOpen() && limit > 0 && accountNet <= -limit;
        double memberDay = Double.NaN;
        if (memberLimit != null && memberLimit > 0 && !open.isEmpty()) {   // as before: only with open positions here
            // the workspace's LIVE day: closed LIVE trades of every broker + this account's open + its other real brokers'
            // open LIVE positions (each account sells its own on its own turn; they all see the same total)
            double others = 0;
            for (Map<String, Object> pos : jdbc.queryForList("select p.id, p.instrument_token, p.instrument_key, p.symbol, "
                    + "p.quantity_open, p.average_entry from exec.position p join exec.trade_intent i on i.id = "
                    + "p.entry_trade_intent_id where p.tenant_id = ? and p.broker_account_id <> ? and p.status = 'OPEN' "
                    + "and p.quantity_open > 0 and i.execution_mode = 'LIVE'", tenant, day.account.id())) {
                double bid = mark(day.account, pos);
                if (bid > 0) {
                    others += (bid - ((Number) pos.get("average_entry")).doubleValue())
                            * ((Number) pos.get("quantity_open")).longValue();
                }
            }
            memberDay = tradingDay.liveNet(tenant, day.date) + openNet + others;
        }
        boolean memberHit = !Double.isNaN(memberDay) && memberDay <= -memberLimit;
        if (!accountHit && !memberHit) {
            return null;
        }
        // 10 Dec 2026 (myzerodha 12:18:55): before tripping, read the broker's positions now. A broker stop that filled
        // after our last reconciliation still looks open in our book (and in the reconciler's read, up to 2 min old), so
        // it was counted at today's bid instead of the price it sold at, and tripped the limit on a day that ended under
        // it. With a fresh read, what the broker no longer holds counts at its day's average sell price, and the broker's
        // own day is taken from the same read. No read (paper, an error): the check decides as before.
        List<Map<String, Object>> stale = new ArrayList<>();
        List<com.autotrade.broker.BrokerPosition> fresh = venue.broker() ? venue.brokerPositions(day.account) : null;
        if (fresh != null) {
            Recheck re = recheck(open, marks, fresh);
            stale = re.stale();
            double freshBroker = risk.dailyLossCountsOpen() ? brokerDayNet(day.account, fresh) : Double.NaN;
            if (Double.isNaN(freshBroker)) {
                freshBroker = brokerNet;                     // the read has no day values: keep the reconciler's (hand trades)
            }
            double freshOurs = closedNet + re.openNet();
            boolean freshBrokerWorse = !Double.isNaN(freshBroker) && freshBroker < freshOurs;
            double freshAccount = freshBrokerWorse ? freshBroker : freshOurs;
            boolean freshAccountHit = risk.dailyLossCountsOpen() && limit > 0 && freshAccount <= -limit;
            double freshMember = Double.isNaN(memberDay) ? Double.NaN : memberDay - openNet + re.openNet();
            boolean freshMemberHit = !Double.isNaN(freshMember) && freshMember <= -memberLimit;
            if (!freshAccountHit && !freshMemberHit) {
                log.info("account {} ({}): daily loss {} looked past the limit {} on our book (closed {} + open {}, broker "
                        + "{}), but not on the broker's positions read now (ours {}, broker {}; sold at the broker, not "
                        + "booked yet: {}): not tripped", day.account.id(), day.account.displayName(),
                        Math.round(accountHit ? accountNet : memberDay), Math.round(accountHit ? limit : memberLimit),
                        Math.round(closedNet), Math.round(openNet), Double.isNaN(brokerNet) ? "-" : Math.round(brokerNet),
                        Math.round(freshOurs), Double.isNaN(freshBroker) ? "-" : Math.round(freshBroker), stale);
                return null;
            }
            openNet = re.openNet();
            brokerNet = freshBroker;
            brokerWorse = freshBrokerWorse;
            accountNet = freshAccount;
            accountHit = freshAccountHit;
            memberDay = freshMember;
            memberHit = freshMemberHit;
        }
        day.dailyLossLatched = true;
        day.dailyLossStopped = true;
        day.lossFlattenAt = now;
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("scope", accountHit ? "ACCOUNT" : "MEMBER");
        detail.put("limit", Math.round(accountHit ? limit : memberLimit));
        if (memberHit) {
            detail.put("memberDay", Math.round(memberDay));
        }
        detail.put("closed", Math.round(closedNet));
        detail.put("open", Math.round(openNet));
        if (!Double.isNaN(brokerNet)) {
            detail.put("broker_day", Math.round(brokerNet));     // the broker's own day (gross of charges), hand trades in
            detail.put("basis", brokerWorse ? "BROKER" : "OURS");
        }
        detail.put("positions", open.size());
        if (!unmarked.isEmpty()) {
            detail.put("unmarked", unmarked);
        }
        detail.put("broker_read_now", fresh != null);
        if (!stale.isEmpty()) {
            detail.put("sold_at_broker_not_booked", stale);
        }
        kills.audit(day.account, "execution", "DAILY_LOSS_STOP", detail);
        log.warn("account {} ({}): {} daily loss {} (account closed {} + open {}) reached the limit {}: selling every open "
                + "position, no entries today", day.account.id(), day.account.displayName(), accountHit ? "the account's"
                : "the member workspace's", Math.round(accountHit ? accountNet : memberDay), Math.round(closedNet),
                Math.round(openNet), Math.round(accountHit ? limit : memberLimit));
        if (!open.isEmpty()) {
            flatten(day.account, day.date, this::markOrEntry, "DAILY_LOSS_STOP", null, null, Map.of());
        }
        return "DAILY_LOSS_STOP";
    }

    /** Our open positions valued against a broker read: their open net, and the ones the broker no longer fully holds. */
    record Recheck(double openNet, List<Map<String, Object>> stale) {
    }

    /**
     * 10 Dec 2026: our open positions against the broker's positions read now. The quantity the broker still holds counts
     * at its mark (as before); what it no longer holds (a broker stop that filled, a hand sale, not booked by us yet)
     * counts at the broker's average sell price of the contract today, or at the mark when the broker reports none. A
     * position without a mark is counted at nothing, as before. Package-private for the test.
     */
    static Recheck recheck(List<Map<String, Object>> open, Map<Long, Double> marks,
                           List<com.autotrade.broker.BrokerPosition> fresh) {
        Map<String, Long> held = new java.util.HashMap<>();
        Map<String, double[]> sold = new java.util.HashMap<>();             // key -> {quantity, value}
        for (com.autotrade.broker.BrokerPosition p : fresh) {
            String key = p.instrumentKey() != null ? p.instrumentKey() : p.symbol();
            held.merge(key, p.netQuantity(), Long::sum);
            if (p.daySellQuantity() > 0 && Double.isFinite(p.daySellValue())) {
                double[] s = sold.computeIfAbsent(key, k -> new double[2]);
                s[0] += p.daySellQuantity();
                s[1] += p.daySellValue();
            }
        }
        double openNet = 0;
        List<Map<String, Object>> stale = new ArrayList<>();
        for (Map<String, Object> pos : open) {
            long token = ((Number) pos.get("instrument_token")).longValue();
            String key = InstrumentKeys.normalize((String) pos.get("instrument_key"), token);
            String symbol = (String) pos.get("symbol");
            if (!held.containsKey(key) && symbol != null && held.containsKey(symbol)) {
                key = symbol;                                // adapters that report no instrument key
            }
            long quantity = ((Number) pos.get("quantity_open")).longValue();
            double entry = ((Number) pos.get("average_entry")).doubleValue();
            Double bid = marks.get(((Number) pos.get("id")).longValue());
            long holds = Math.max(0, Math.min(quantity, held.getOrDefault(key, 0L)));
            long gone = quantity - holds;
            if (bid != null && bid > 0) {
                openNet += (bid - entry) * holds;
            }
            if (gone > 0) {
                double[] s = sold.get(key);
                double price = s != null && s[0] > 0 ? s[1] / s[0] : bid != null && bid > 0 ? bid : Double.NaN;
                if (Double.isFinite(price)) {
                    openNet += (price - entry) * gone;
                }
                Map<String, Object> note = new LinkedHashMap<>();
                note.put("symbol", symbol);
                note.put("ours", quantity);
                note.put("broker", holds);
                note.put("sold_at", Double.isFinite(price) ? Math.round(price * 100) / 100.0 : null);
                stale.add(note);
            }
        }
        return new Recheck(openNet, stale);
    }

    /** The broker positions read longer ago than this are not used (the worker reconciles every 30 s). */
    static final java.time.Duration BROKER_DAY_FRESH = java.time.Duration.ofMinutes(2);

    /**
     * Review 2 Dec 2026: today's net as the broker reports it for this account's product, hand trades included: what it
     * sold minus what it bought today, plus today's still-open quantity at its mark ({@link #mark}; unknown: at the
     * broker's average, i.e. flat). Gross of charges (ours is net, so with no hand trades ours is the worse and decides).
     * NaN when not known: no positions read, read over {@link #BROKER_DAY_FRESH} ago or on another day, or an adapter
     * that does not report the day's values (the paper broker).
     */
    private double brokerDayNet(Day day) {
        BrokerReconciler.BrokerDay read = brokerDay;
        if (read == null || !venue.broker() || read.at().isBefore(clock.instant().minus(BROKER_DAY_FRESH))
                || !LocalDate.ofInstant(read.at(), java.time.ZoneId.of("Asia/Kolkata")).equals(day.date)) {
            return Double.NaN;
        }
        return brokerDayNet(day.account, read.positions());
    }

    /** {@link #brokerDayNet(Day)} of one read of the broker's positions; NaN when the adapter does not report day values. */
    private double brokerDayNet(BrokerAccount account, List<com.autotrade.broker.BrokerPosition> positions) {
        double net = 0;
        for (com.autotrade.broker.BrokerPosition p : positions) {
            if (!Double.isFinite(p.dayBuyValue()) || !Double.isFinite(p.daySellValue())) {
                return Double.NaN;
            }
            net += p.daySellValue() - p.dayBuyValue();
            long stillOpen = p.dayBuyQuantity() - p.daySellQuantity();
            if (stillOpen != 0) {
                Map<String, Object> pos = new java.util.HashMap<>();
                pos.put("instrument_token", p.instrumentToken());
                pos.put("instrument_key", p.instrumentKey());
                pos.put("symbol", p.symbol());
                double mark;
                try {
                    mark = mark(account, pos);
                } catch (RuntimeException e) {
                    mark = Double.NaN;
                }
                net += stillOpen * (mark > 0 ? mark : p.averagePrice());
            }
        }
        return net;
    }

    /**
     * An open position's bid now: own capture of the last {@link #DAILY_LOSS_FRESH_TICK}, else the broker's quote, else
     * the newest captured bid of today however old (a stale bid beats counting the position at nothing); NaN when none.
     */
    private double mark(BrokerAccount account, Map<String, Object> pos) {
        long token = ((Number) pos.get("instrument_token")).longValue();
        List<Map<String, Object>> captured = jdbc.queryForList("select bid_px[1] bid, recv_ts from md.option_tick "
                + "where instrument_token = ? and recv_ts > ? and bid_px[1] > 0 order by recv_ts desc limit 1", token,
                Timestamp.from(clock.instant().minus(java.time.Duration.ofHours(8))));
        Double bid = captured.isEmpty() ? null : (Double) captured.getFirst().get("bid");
        Instant at = captured.isEmpty() ? null : ((Timestamp) captured.getFirst().get("recv_ts")).toInstant();
        if (bid != null && at.isAfter(clock.instant().minus(DAILY_LOSS_FRESH_TICK))) {
            return bid;
        }
        double quoted = venue.bid(account, InstrumentKeys.normalize((String) pos.get("instrument_key"), token));
        return quoted > 0 ? quoted : bid != null ? bid : Double.NaN;
    }

    /**
     * The simulated sale price of a flatten (a broker venue prices from the broker): the mark, else the entry. An automated
     * exit (the daily loss stop) keeps this; its source is recorded in the audit detail (user 20 Nov 2026).
     */
    private ExitPrice markOrEntry(Map<String, Object> pos) {
        double bid;
        try {
            bid = jdbc.queryForList("select bid_px[1] from md.option_tick where instrument_token = ? and bid_px[1] > 0 "
                    + "order by recv_ts desc limit 1", Double.class, ((Number) pos.get("instrument_token")).longValue())
                    .stream().filter(java.util.Objects::nonNull).findFirst().orElse(Double.NaN);
        } catch (RuntimeException e) {
            bid = Double.NaN;
        }
        return bid > 0 ? new ExitPrice(bid, "mark", null)
                : new ExitPrice(((Number) pos.get("average_entry")).doubleValue(), "entry", null);
    }

    /**
     * A day met again after a restart, or rebuilt after a settings change: the latched daily loss and the adds still
     * waiting for capital. The latch and the v11 stop come back only from refusals and stops after the person's last
     * change of the account's capital or loss limit today (ACCOUNT_SETTINGS; user 10 Dec 2026: a manual override is
     * always honored), and not at all when {@code personChanged} (the change this worker just saw): the new settings
     * judge the day from here, and the next entry latches again if the day's loss is still past the new limit.
     */
    private Day restore(Day day, long copyGroupId, boolean personChanged) {
        java.sql.Timestamp changedAt = jdbc.queryForObject("select max(at) from exec.audit_log where broker_account_id = ? "
                + "and action = 'ACCOUNT_SETTINGS' and (at at time zone 'Asia/Kolkata')::date = ? "
                + "and jsonb_exists_any(detail, array['dailyLossLimit', 'allocation', 'equityMode'])", java.sql.Timestamp.class,
                day.account.id(), Date.valueOf(day.date));
        java.sql.Timestamp since = changedAt == null ? new java.sql.Timestamp(0) : changedAt;
        Integer latched = personChanged ? 0 : jdbc.queryForObject("select count(*) from exec.trade_intent i "
                + "join exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on d.id = b.signal_decision_id "
                + "where i.broker_account_id = ? and d.session_date = ? and i.reject_code = 'DAILY_LOSS' and i.updated_at > ?",
                Integer.class, day.account.id(), Date.valueOf(day.date), since);
        day.dailyLossLatched = latched != null && latched > 0;
        Boolean stopped = !personChanged && jdbc.queryForObject("select exists (select 1 from exec.audit_log where "
                + "broker_account_id = ? and action = 'DAILY_LOSS_STOP' and (at at time zone 'Asia/Kolkata')::date = ? "
                + "and at > ?)", Boolean.class, day.account.id(), Date.valueOf(day.date), since);
        if (personChanged || changedAt != null) {
            log.info("account {} ({}): daily loss latch judged by the settings changed {} (limit {})", day.account.id(),
                    day.account.displayName(), personChanged ? "just now" : "at " + changedAt.toInstant(),
                    Double.isNaN(day.dailyLossLimit) ? "risk file %" : Math.round(day.dailyLossLimit));
        }
        if (Boolean.TRUE.equals(stopped)) {                          // v11: a stop before a restart holds all day
            day.dailyLossLatched = true;
            day.dailyLossStopped = true;
        }
        if (quotes != null) {
            for (Pending add : query(PENDING + "where i.broker_account_id = ? and d.copy_group_id = ? and d.session_date = ? "
                    + "and i.state = 'REJECTED' and i.reject_code = 'CAPITAL' and d.action = 'ADD' "
                    + "order by d.decided_at, d.priority, d.id", day.account.id(), copyGroupId, Date.valueOf(day.date))) {
                Map<String, Object> position = openPosition(day.account.id(), add.strategyId(), add.underlying(), null);
                if (position != null) {
                    day.retries.add(new Retry(add, ((Number) position.get("id")).longValue()));
                }
            }
        }
        return day;
    }

    // ---------------------------------------------------------------- entries

    private String enter(Day day, Pending p) {
        boolean resumable = venue.broker() && hasOrders(p.intentId(), "ENTRY");
        if (openPosition(day.account.id(), p.strategyId(), p.underlying(), null) != null) {
            return resumable ? resumeEntry(day, p)
                    : skip(p, "ALREADY_HELD", "the account already holds this strategy's position");
        }
        if (p.fixedLots() > 0) {
            return enterFixed(day, p);
        }
        double price = buyPrice(p.price());
        double free = day.equity - openPremium(day.account.id());
        double step = day.account.sizeStepPct();
        double scale;
        long lots;
        FollowerRisk.Pool pool = risk.pool();
        if (pool != null && pool.applies(day.equity)) {
            // v24 (A-745): a small account trades from one pool, not per-strategy shares; no adds (no scale)
            String why = poolRefusal(day, p, pool, free);
            if (why != null) {
                return resumable ? resumeEntry(day, p) : reject(p, why.substring(0, why.indexOf(':')),
                        why.substring(why.indexOf(':') + 2));
            }
            // review 1 Dec 2026: within the broker's usable funds too (check() refuses past them, never sizes down), so
            // a small account whose broker balance is at or under its capital is sized to what the broker takes
            double cash = 0.97 * free;
            if (TradeMode.valueOf(p.mode()).needsBrokerFunds()) {
                double funds = funds(day.account, p.mode());
                cash = funds >= 0 ? Math.min(cash, funds * (1 - risk.limits().brokerFundsBufferPct() / 100)) : 0;
            }
            long fitPool = poolLots(day.equity, cash, price, p.lotSize(), stopLossShare(p.stopPct()), pool);
            if (fitPool < 1) {
                return resumable ? resumeEntry(day, p) : reject(p, "SIZE", String.format("the pool's usable cash %.0f or "
                        + "its %.0f %% risk cap fits no lot (one lot %.0f)", cash, pool.maxRiskPct(), p.lotSize() * price));
            }
            lots = fitPool;
            scale = Double.NaN;
            step = 0;                                                                   // insertPosition: no sizing scale
        } else {
            double budget = scaledBudget(day, p);
            double boost = risk.boost(p.rvol());
            if (boost > 1) {
                budget = Math.max(budget, Math.min(budget * boost, 0.97 * free));      // risk v17: spare capital only
            }
            if (!(price > 0) || budget < p.lotSize() * price) {
                return resumable ? resumeEntry(day, p) : reject(p, "SIZE", String.format("budget %.0f is under one lot "
                        + "(%.0f)", budget, p.lotSize() * price));
            }
            scale = p.intendedLots() > 0 && p.strategyLots() > 0
                    ? budget / (p.intendedLots() * p.lotSize() * price) : Double.NaN;
            lots = Double.isNaN(scale) ? (long) Math.floor(budget / (p.lotSize() * price))
                    : Math.max(1, (long) Math.floor(p.strategyLots() * scale));
            if (step == 0) {
                lots = 1;                                                               // the one-lot pilot
            } else if (step < 100 && !risk.fullSizeAt(p.rvol())) {                      // v12 (A-378): high RVOL = full
                lots = (long) Math.floor(lots * step / 100);
                scale = scale * step / 100;
            }
        }
        if (p.liquidityLots() > 0) {
            lots = Math.min(lots, (long) Math.floor(p.liquidityLots() * liquidityShare(day, p)));   // what the book allowed
            if (lots < 1) {
                return resumable ? resumeEntry(day, p) : reject(p, "LIQUIDITY_SHARE",
                        "this account's share of the book is under one lot");
            }
        }
        if (p.bookQuantity() >= 0) {                                                    // replay depth ceiling
            if (p.bookQuantity() < p.lotSize()) {
                return resumable ? resumeEntry(day, p) : skip(p, "BOOK_EMPTY", "the signal account got no fill in this book");
            }
            lots = Math.min(lots, (long) p.bookQuantity() / p.lotSize());
        }
        if (lots < 1) {
            return resumable ? resumeEntry(day, p) : reject(p, "SIZE", "under one lot after the size step");
        }
        Integer strategyCap = strategyLotCap(p);                                       // v22 (D3): e.g. chart-line 1 lot
        if (strategyCap != null && lots > strategyCap) {
            log.info("account {} ({}): {} {} sized {} -> {} lots by {}'s live.max_lots", day.account.id(),
                    day.account.displayName(), p.strategyId(), p.symbol(), lots, strategyCap, risk.version());
            scale = Double.isNaN(scale) ? scale : scale * strategyCap / lots;
            lots = strategyCap;
        }
        double entryStop = p.stopPct();
        if (pool != null && pool.applies(day.equity) && pool.fitsStop()) {
            // v28: the whole entry stays; its broker stop is fitted to the day's loss room (sized down only under the
            // pool's min_stop_pct)
            // the room less the round trip's charges (review 6 Dec 2026: the day's loss is counted net of them)
            long planned = lots * p.lotSize();
            double room = stopRiskRoom(day) - charge(day.date, p.underlying(), Side.BUY, price, planned)
                    - charge(day.date, p.underlying(), Side.SELL, price, planned);
            PoolStop fitted = fitPoolStop(lots, p.lotSize(), price, p.stopPct(), risk.orders().defaultStopPct(),
                    risk.orders().stopLimitOffsetPct(), room, pool.minStopPct());
            if (fitted.lots() < 1) {
                return resumable ? resumeEntry(day, p) : reject(p, "STOP_RISK", stopRiskReason(day, p, price,
                        Math.min(pool.minStopPct(), Double.isNaN(p.stopPct()) ? risk.orders().defaultStopPct() : p.stopPct())));
            }
            if (fitted.lots() < lots || !sameStop(fitted.stopPct(), p.stopPct())) {
                log.info("account {} ({}): {} {} pool entry {} -> {} lots, broker stop {} -> {} % (the day's loss room "
                        + "{} after charges)", day.account.id(), day.account.displayName(), p.strategyId(), p.symbol(), lots,
                        fitted.lots(), Double.isNaN(p.stopPct()) ? "default" : p.stopPct(), fitted.stopPct(),
                        Math.round(room));
            }
            lots = fitted.lots();
            entryStop = fitted.stopPct();
        }
        long fit = stopRiskFit(day, p, price, entryStop);                              // v14: the stop-risk cap
        if (fit < lots) {
            if (fit < 1) {
                return resumable ? resumeEntry(day, p) : reject(p, "STOP_RISK", stopRiskReason(day, p, price, entryStop));
            }
            log.info("account {} ({}): {} {} sized {} -> {} lots by the stop-risk cap", day.account.id(),
                    day.account.displayName(), p.strategyId(), p.symbol(), lots, fit);
            scale = Double.isNaN(scale) ? scale : scale * fit / lots;
            lots = fit;
        }
        long capped = lotCapFit(day, p, lots);                                         // v31: cut to the lot cap
        if (capped < lots) {
            scale = Double.isNaN(scale) ? scale : scale * capped / lots;
            lots = capped;
        }
        long quantity = lots * p.lotSize();
        String refused = check(day, p, false, 1, lots, quantity * price);
        if (refused != null) {
            return resumable ? resumeEntry(day, p) : refused;          // check() wrote it: resumeEntry undoes it
        }
        FollowerVenue.Fill fill = order(day.account, p, "ENTRY", "BUY", quantity, price, 1);
        if (fill.quantity() == 0) {
            return notFilled(day, p, fill);
        }
        if (pool != null && pool.applies(day.equity) && pool.fitsStop()) {
            // review 6 Dec 2026: a LIVE entry fills at the broker's ask + 4 ticks, not at the signal's price the stop was
            // fitted on: fitted again on what did fill, as the broker venue rounds the stop, charges included
            entryStop = poolStopAfterFill(day, p, fill, entryStop);
        }
        long positionId = insertPosition(day, p, p.side(), fill, step == 0 ? Double.NaN : scale, entryStop);
        protect(day, p, positionId);
        reconcileIfUnknown(day, p, fill);
        return done(p, fill.quantity());
    }

    /** v24: why the pool refuses this entry before sizing ("CODE: reason"), null when it may size it. */
    private String poolRefusal(Day day, Pending p, FollowerRisk.Pool pool, double free) {
        int open = openPositions(day.account.id());
        if (open >= pool.maxOpen()) {
            return "POOL_MAX_OPEN: the pool holds " + open + " position(s), its limit is " + pool.maxOpen();
        }
        if (pool.lowPriority().contains(p.strategyId()) && free < pool.lowPriorityFreePct() / 100 * day.equity) {
            return String.format("POOL_LOW_PRIORITY: %s enters only while %.0f %% of the equity is free (free %.0f of %.0f)",
                    p.strategyId(), pool.lowPriorityFreePct(), free, day.equity);
        }
        return null;
    }

    /**
     * v24 (A-744 variant G): the lots a pool entry takes: what {@code cash} buys (97 % of the free capital, within the
     * broker's usable funds on a broker account), at most what keeps the stop risk (lots x lot size x price x the stop's
     * loss share) within max_risk_pct % of the equity; one lot when one lot's stop risk is within 1.5x that cap. 0 when no
     * lot fits.
     */
    static long poolLots(double equity, double cash, double price, int lotSize, double stopShare, FollowerRisk.Pool pool) {
        double lotCost = lotSize * price;
        if (!(lotCost > 0) || !(cash > 0)) {
            return 0;
        }
        long byCash = (long) Math.floor(cash / lotCost);
        double cap = pool.maxRiskPct() / 100 * equity;
        double perLotRisk = lotCost * (stopShare > 0 ? stopShare : 1);
        long byRisk = (long) Math.floor(cap / perLotRisk);
        if (byRisk < 1 && perLotRisk <= 1.5 * cap) {
            byRisk = 1;
        }
        return Math.max(0, Math.min(byCash, byRisk));
    }

    /**
     * V60: a chart-line position gets the line's index stop on this side (the decision's index_stop), so it is sold at the
     * line even when the signal source stops without publishing an exit. A failure is logged: the broker stop protects
     * the position meanwhile, and it never undoes the entry.
     */
    private void lineStop(Day day, Pending p, long positionId, String positionSide) {
        lineStop(day, p, positionId, positionSide, false);
    }

    /** {@code tightenOnly}: a RESTOP's index stop never moves farther from the index (fix 1, 10 Dec 2026). */
    private void lineStop(Day day, Pending p, long positionId, String positionSide, boolean tightenOnly) {
        if (manual(p) && p.indexStop() > 0) {
            manualLines(day, p, positionId, positionSide);
            return;
        }
        if (!ChartLineStore.STRATEGY.equals(p.strategyId()) || !(p.indexStop() > 0)) {
            return;
        }
        try {
            boolean set = spotStops.setStop(day.account.id(), positionId, p.underlying(), positionSide, p.indexStop(),
                    Double.isNaN(p.chartLineId()) ? null : (long) p.chartLineId(), "chart-line", tightenOnly);
            if (!set && tightenOnly) {
                log.info("account {} ({}): {} {} index stop {} not moved (never widened, or selling now)", day.account.id(),
                        day.account.displayName(), p.strategyId(), p.symbol(), p.indexStop());
            }
        } catch (RuntimeException e) {
            log.warn("account {} ({}): the chart line's index stop of position {} not written: {}", day.account.id(),
                    day.account.displayName(), positionId, e.toString());
        }
    }

    /**
     * User 10 Dec 2026 ("build 1, 2 and 6"): a manual buy placed with index lines (the decision's index_stop and
     * index_target, {@link ManualOrders#buyAuto}) gets them when it fills: the stop on the index-stop watcher (V60, sold
     * when the index reaches it against the position, exit reason SPOT_STOP) and the target as the position's spot exit
     * (V56, SPOT_TARGET). Both run in the execution worker on PAPER and LIVE alike; the broker stop (the decision's
     * stop_pct) stays under them for when the worker or the feed is down. A failure is logged: the broker stop still
     * protects the position, and it never undoes the entry.
     */
    /**
     * The tightest broker stop a manual buy is fitted to: {@link ManualOrders#fittedStopFloor}, and with index lines
     * (10 Dec 2026) never inside the index stop's premium equivalent (the decision's min_stop_pct), so that the broker
     * stop does not sell before the trader's line.
     */
    private double manualStopFloor(Pending p) {
        double floor = ManualOrders.fittedStopFloor(risk);
        if (p.indexStop() > 0) {
            Double line = jdbc.queryForList("select (d.context->>'min_stop_pct')::float8 from exec.trade_intent i join "
                    + "exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on d.id = "
                    + "b.signal_decision_id where i.id = ?", Double.class, p.intentId()).stream()
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
            if (line != null && line > floor) {
                floor = line;
            }
        }
        return floor;
    }

    private void manualLines(Day day, Pending p, long positionId, String positionSide) {
        try {
            spotStops.setStop(day.account.id(), positionId, p.underlying(), positionSide, p.indexStop(), null,
                    ManualOrders.LINES_ACTOR);
        } catch (RuntimeException e) {
            log.warn("account {} ({}): the manual buy's index stop of position {} not written: {}", day.account.id(),
                    day.account.displayName(), positionId, e.toString());
        }
        Double target = jdbc.queryForList("select (d.context->>'index_target')::float8 from exec.trade_intent i join "
                + "exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on d.id = b.signal_decision_id "
                + "where i.id = ?", Double.class, p.intentId()).stream().filter(java.util.Objects::nonNull).findFirst()
                .orElse(null);
        if (target == null || !(target > 0)) {
            return;
        }
        try {
            spotTargets.set(day.account, positionId, target, ManualOrders.LINES_ACTOR);
        } catch (RuntimeException e) {
            // e.g. the index already at the target by the fill: the trader's Exit and the stops still work
            log.warn("account {} ({}): the manual buy's index target {} of position {} not set: {}", day.account.id(),
                    day.account.displayName(), target, positionId, e.getMessage());
        }
    }

    /**
     * A trader's manual buy (9 Nov 2026, {@link ManualOrders}): exactly the decision's {@code fixed_lots}, no budget
     * scaling, size step, liquidity share or replay ceiling; every check of {@link #check} still applies (kill switches,
     * entry times, daily loss, positions, lots per underlying, broker funds) and the order goes through the venue as any
     * entry (marketable limit, what is unfilled after the timeout cancelled, then its broker stop). User 9 Dec 2026: a
     * manual buy on a broker-routed account is not held to the account's chosen LIVE strategies nor to the allocation's
     * premium caps, only to the broker's real funds.
     */
    private String enterFixed(Day day, Pending p) {
        boolean resumable = venue.broker() && hasOrders(p.intentId(), "ENTRY");
        double price = buyPrice(p.price());
        if (!(price > 0)) {
            return resumable ? resumeEntry(day, p) : reject(p, "SIZE", "no price to buy at");
        }
        long lots = p.fixedLots();
        Integer strategyCap = manualLive(day, p) ? null : strategyLotCap(p);           // v22 (D3)
        if (strategyCap != null) {
            lots = Math.min(lots, strategyCap);
        }
        long fit = stopRiskFit(day, p, price);
        double entryStop = p.stopPct();
        if (fit < 1 && lots >= 1 && (lots == 1 || p.lotsUpTo()) && manual(p) && risk.capsStopRisk()) {
            // user 9 Dec 2026 (myzerodha: 18 manual buys refused STOP_RISK, one lot at the 25 % stop over the Rs 3,500
            // limit's room): one lot with its broker stop tightened so that, filled at the stop's limit with the round
            // trip's charges, it loses at most the room; never tighter than ManualOrders.fittedStopFloor (10 %)
            long one = p.lotSize();
            double room = stopRiskRoom(day) - charge(day.date, p.underlying(), Side.BUY, price, one)
                    - charge(day.date, p.underlying(), Side.SELL, price, one);
            double floor = manualStopFloor(p);
            PoolStop fitted = fitPoolStop(1, p.lotSize(), price, p.stopPct(), risk.orders().defaultStopPct(),
                    risk.orders().stopLimitOffsetPct(), room, floor);
            if (fitted.lots() >= 1) {
                log.info("account {} ({}): manual buy {} {} -> 1 lot, broker stop {} -> {} % (the day's loss room {} "
                        + "after charges)", day.account.id(), day.account.displayName(), p.symbol(), lots,
                        Double.isNaN(p.stopPct()) ? "default" : p.stopPct(), fitted.stopPct(), Math.round(room));
                lots = 1;
                fit = 1;
                entryStop = fitted.stopPct();
            } else {
                return reject(p, "STOP_RISK", stopRiskReason(day, p, price, floor)
                        + " (even with the broker stop at " + floor + " %)");
            }
        }
        if (fit < lots && p.lotsUpTo() && fit >= 1) {
            // the one-click buy (2 Dec 2026): its lots are "up to"; the account-wide stop-risk room (open positions'
            // stops, today's loss) takes fewer rather than none
            log.info("account {} ({}): manual buy {} cut from {} to {} lot(s) by the stop-risk cap", day.account.id(),
                    day.account.displayName(), p.symbol(), lots, fit);
            lots = fit;
        }
        if (fit < lots) {                                                              // v14: the stop-risk cap
            return reject(p, "STOP_RISK", stopRiskReason(day, p, price));
        }
        if (p.lotsUpTo()) {
            lots = upToFit(day, p, price, lots);
        }
        long quantity = lots * p.lotSize();
        String refused = check(day, p, false, 1, lots, quantity * price);
        if (refused != null) {
            return resumable ? resumeEntry(day, p) : refused;
        }
        FollowerVenue.Fill fill = manualLive(day, p)
                ? LiveGuard.manual(() -> order(day.account, p, "ENTRY", "BUY", quantity, price, 1))
                : order(day.account, p, "ENTRY", "BUY", quantity, price, 1);
        if (fill.quantity() == 0) {
            return notFilled(day, p, fill);
        }
        if (!sameStop(entryStop, p.stopPct())) {
            // a fitted manual stop is fitted again on what filled (the broker's ask, its buy charges), as a pool entry's
            entryStop = poolStopAfterFill(day, p, fill, entryStop);
        }
        long positionId = insertPosition(day, p, p.side(), fill, Double.NaN, entryStop);
        protect(day, p, positionId);
        reconcileIfUnknown(day, p, fill);
        return done(p, fill.quantity());
    }

    /**
     * v31 ({@code positions.trim_to_lot_cap}; user 8 Dec 2026): an entry or add whose lots, with the lots the account
     * already holds in the index, would pass {@code positions.max_lots_per_underlying} is cut to the lots still free
     * under it. Unchanged when the file does not trim, when it fits, or when no lot is free ({@link #check} then refuses
     * it MAX_LOTS as before).
     */
    private long lotCapFit(Day day, Pending p, long lots) {
        if (!risk.trimToLotCap()) {
            return lots;
        }
        long fit = lotCapFit(true, risk.maxLotsPerUnderlying(), lotsHeld(day.account.id(), p.underlying()), lots, 1);
        if (fit < lots) {
            log.info("account {} ({}): {} {} sized {} -> {} lots by the lot cap {} per index", day.account.id(),
                    day.account.displayName(), p.strategyId(), p.symbol(), lots, fit, risk.maxLotsPerUnderlying());
        }
        return fit;
    }

    /**
     * v31: {@code units} of {@code lotsPerUnit} lots (1 for an entry or add, 2 for a straddle's lot pair) cut to what the
     * cap leaves above {@code held}; unchanged when not trimming, when they fit, or when not one unit is free (the check
     * then refuses MAX_LOTS).
     */
    static long lotCapFit(boolean trim, int cap, long held, long units, int lotsPerUnit) {
        if (!trim || units * lotsPerUnit + held <= cap) {
            return units;
        }
        long free = (cap - held) / lotsPerUnit;
        return free >= 1 ? free : units;
    }

    /**
     * The one-click buy's lots (2 Dec 2026, "up to"): at most what the lots per index and the capital checks (premium per
     * trade, premium open, broker funds) allow, at least 1 (one lot that does not fit is refused by {@link #check} as
     * any entry). {@link CapitalPolicy#checkEntry} is a pure check, asked with fewer lots until it passes.
     */
    private long upToFit(Day day, Pending p, double price, long lots) {
        long fit = manualLive(day, p) ? lots
                : Math.min(lots, Math.max(1, risk.maxLotsPerUnderlying() - lotsHeld(day.account.id(), p.underlying())));
        double open = openPremium(day.account.id()), funds = funds(day.account, p.mode()), net = day.todayNet();
        while (fit > 1) {
            EntryDecision d = day.policy.checkEntry(TradeMode.valueOf(p.mode()), day.equity, fit * p.lotSize() * price, open,
                    net, funds, day.dailyLossLimit, manual(p));
            if (d.approved() || "DAILY_LOSS".equals(d.code())) {
                break;
            }
            fit--;
        }
        if (fit < lots) {
            log.info("account {} ({}): manual buy {} cut from {} to {} lot(s) by the lots per index or the capital checks",
                    day.account.id(), day.account.displayName(), p.symbol(), lots, fit);
        }
        return fit;
    }

    /**
     * Review 8 Nov 2026: an entry refused before any order this turn (a stale signal, the time, an engaged kill switch,
     * its size) whose orders already reached the broker before its turn was cut short (a session lost while it worked, a
     * stopped worker) is not dropped: its orders are resumed by their tags without any check (they were checked when
     * sent), and what filled there is a position with its stop. Nothing new is placed; a child not found at the broker is
     * left to {@link #adoptLateFills}. Its own position already booked (a worker stopped just after) is kept. An entry that
     * passes its checks again resumes them through its order as before (and sends the children not sent).
     */
    private String resumeEntry(Day day, Pending p) {
        // a refusal check() already wrote is undone: if the session goes while resuming, the intent stays resumable
        jdbc.update("update exec.trade_intent set state = 'CREATED', reject_code = null, reject_reason = null, "
                + "updated_at = now() where id = ? and state in ('REJECTED', 'SKIPPED')", p.intentId());
        if (!jdbc.queryForList("select id from exec.position where entry_trade_intent_id = ? and broker_account_id = ?",
                Long.class, p.intentId(), day.account.id()).isEmpty()) {
            return skip(p, "ALREADY_HELD", "the entry's own position is already booked");
        }
        Long requested = jdbc.queryForObject("select sum(quantity_requested) from exec.order_execution where "
                + "trade_intent_id = ? and broker_account_id = ? and role = 'ENTRY'", Long.class, p.intentId(),
                day.account.id());
        FollowerVenue.Fill fill = venue.resume(spec(day.account, p, "ENTRY", "BUY", requested == null ? 0 : requested,
                buyPrice(p.price()), 1));
        if (fill.quantity() == 0) {
            return notFilled(day, p, fill);
        }
        double stop = p.stopPct();
        FollowerRisk.Pool pool = risk.pool();
        if (pool != null && pool.applies(day.equity) && pool.fitsStop() && p.fixedLots() <= 0) {
            // v28: an entry resumed after a restart gets its stop fitted to the day's loss room for what did fill
            stop = poolStopAfterFill(day, p, fill, p.stopPct());
        }
        long positionId = insertPosition(day, p, p.side(), fill, Double.NaN, stop);
        protect(day, p, positionId);
        reconcileIfUnknown(day, p, fill);
        return done(p, fill.quantity());
    }

    private String add(Day day, Pending p) {
        Map<String, Object> position = openPosition(day.account.id(), p.strategyId(), p.underlying(), null);
        if (position == null) {
            return skip(p, "NOT_HELD", "no position to add to");
        }
        if (day.account.sizeStepPct() == 0) {
            return skip(p, "PILOT_NO_ADD", "the one-lot pilot takes no adds");
        }
        Object scaleValue = position.get("sizing_scale");
        double scale = scaleValue == null ? Double.NaN : ((Number) scaleValue).doubleValue();
        if (Double.isNaN(scale) || !(p.strategyLots() > 0)) {
            return skip(p, "NO_SCALE", "the position's entry scale or the add's size is unknown");
        }
        long lots = Math.max(1, (long) Math.floor(p.strategyLots() * scale));
        long held = ((Number) position.get("quantity_open")).longValue();
        Integer strategyCap = strategyLotCap(p);                           // v22: the cap is on what is held, adds too
        if (strategyCap != null) {
            long heldLots = held / p.lotSize();
            if (heldLots >= strategyCap) {
                return skip(p, "STRATEGY_MAX_LOTS", p.strategyId() + " holds " + heldLots + " lot(s), its ceiling is "
                        + strategyCap + " (" + risk.version() + ")");
            }
            lots = Math.min(lots, strategyCap - heldLots);
        }
        if (risk.combined() != null && risk.combined().shareLiquidity() && venue.broker() && p.liquidityLots() > 0) {
            lots = Math.min(lots, (long) Math.floor(p.liquidityLots() * liquidityShare(day, p)));   // v4: the add's book share
            if (lots < 1) {
                return skip(p, "LIQUIDITY_SHARE", "this account's share of the add's book is under one lot");
            }
        }
        if (p.bookQuantity() >= 0) {                                    // replay depth ceiling: entry + adds
            lots = Math.min(lots, (long) (p.bookQuantity() - held) / p.lotSize());
            if (lots < 1) {
                return skip(p, "BOOK_LIMIT", "the signal account's fills leave no room for this add");
            }
        }
        double price = buyPrice(p.price());
        long fit = stopRiskFit(day, p, price);                                         // v14: the stop-risk cap
        if (fit < lots) {
            if (fit < 1) {
                return skip(p, "STOP_RISK", stopRiskReason(day, p, price));
            }
            lots = fit;
        }
        lots = lotCapFit(day, p, lots);                                                 // v31: cut to the lot cap
        long quantity = lots * p.lotSize();
        String refused = check(day, p, true, 0, lots, quantity * price);
        if (refused != null) {
            if (refused.equals("REJECTED_CAPITAL") && quotes != null) {
                day.retries.add(new Retry(p, ((Number) position.get("id")).longValue()));
            }
            return refused;
        }
        FollowerVenue.Fill fill = order(day.account, p, "ENTRY", "BUY", quantity, price, 1);
        if (fill.quantity() == 0) {
            return notFilled(day, p, fill);
        }
        long positionId = ((Number) position.get("id")).longValue();
        double averageBefore = ((Number) position.get("average_entry")).doubleValue();
        addToPosition(day, p, positionId, held, averageBefore, fill);
        holdTriggerOnAdd(day, p, positionId, averageBefore, position.get("stop_pct"));
        protect(day, p, positionId);                                   // the stop re-sized to the new quantity
        reconcileIfUnknown(day, p, fill);
        return done(p, fill.quantity());
    }

    private List<String> enterStraddle(Day day, Pending first, Pending second) {
        if (second == null) {
            return List.of(skip(first, "STRADDLE_LEG_MISSING", "the other leg of the straddle was not published"));
        }
        Pending ce = "CE".equals(first.side()) ? first : second;
        Pending pe = ce == first ? second : first;
        if (openPosition(day.account.id(), ce.strategyId(), ce.underlying(), "CE") != null
                || openPosition(day.account.id(), pe.strategyId(), pe.underlying(), "PE") != null) {
            return List.of(skip(ce, "ALREADY_HELD", "the account already holds this straddle"),
                    skip(pe, "ALREADY_HELD", "the account already holds this straddle"));
        }
        FollowerRisk.Pool pool = risk.pool();
        if (pool != null && pool.fitsStop() && pool.applies(day.equity)) {
            // v28 (user 6 Dec 2026: other strategies' signals are ignored while a position is open): a straddle too
            // (v24-v25 pools: straddles as before)
            int open = openPositions(day.account.id());
            if (open >= pool.maxOpen()) {
                String why = "the pool holds " + open + " position(s), its limit is " + pool.maxOpen();
                return List.of(reject(ce, "POOL_MAX_OPEN", why), reject(pe, "POOL_MAX_OPEN", why));
            }
        }
        double ceAsk = buyPrice(ce.price()), peAsk = buyPrice(pe.price());
        double perLot = (ceAsk + peAsk) * ce.lotSize();
        double free = day.equity - openPremium(day.account.id());
        long lots = perLot > 0 ? (long) Math.floor(Math.min(scaledBudget(day, ce), free) / perLot) : 0;
        double step = day.account.sizeStepPct();
        if (step == 0 && lots >= 1) {
            lots = 1;
        } else if (step > 0 && step < 100 && !risk.fullSizeAt(ce.rvol())) {           // v12 (A-378), as enter()
            lots = (long) Math.floor(lots * step / 100);
        }
        for (Pending leg : List.of(ce, pe)) {                            // replay depth ceiling, per leg
            if (leg.bookQuantity() >= 0) {
                lots = Math.min(lots, (long) leg.bookQuantity() / leg.lotSize());
            }
        }
        if (risk.capsStopRisk() && lots >= 1) {                        // v14 (review 19 Nov 2026): both legs capped
            double perLotRisk = ce.lotSize() * (ceAsk * stopLossShare(ce.stopPct()) + peAsk * stopLossShare(pe.stopPct()));
            long fit = perLotRisk > 0 ? Math.max(0, (long) Math.floor(stopRiskRoom(day) / perLotRisk)) : lots;
            if (fit < 1) {
                String why = String.format("the stop-risk cap: open positions could lose %.0f before their broker stops, one "
                        + "lot pair of this straddle %.0f more, the cap is %.0f", stopRisk(day.account.id()), perLotRisk,
                        stopRiskCap(day));
                return List.of(reject(ce, "STOP_RISK", why), reject(pe, "STOP_RISK", why));
            }
            lots = Math.min(lots, fit);
        }
        if (risk.trimToLotCap() && lots >= 1) {                                       // v31: both legs within the lot cap
            long pairs = lotCapFit(true, risk.maxLotsPerUnderlying(), lotsHeld(day.account.id(), ce.underlying()), lots, 2);
            if (pairs < lots) {
                log.info("account {} ({}): straddle {} sized {} -> {} lot pairs by the lot cap {} per index",
                        day.account.id(), day.account.displayName(), ce.underlying(), lots, pairs,
                        risk.maxLotsPerUnderlying());
                lots = pairs;
            }
        }
        if (lots < 1) {
            return List.of(reject(ce, "SIZE", "the straddle budget buys no lot pair"),
                    reject(pe, "SIZE", "the straddle budget buys no lot pair"));
        }
        String refused = check(day, ce, false, 2, 2 * lots, lots * perLot);
        if (refused != null) {
            reject(pe, refused.replace("REJECTED_", ""), "the straddle's other leg was refused");
            return List.of(refused, refused);
        }
        long quantity = lots * ce.lotSize();
        List<String> outcomes = new ArrayList<>();
        for (Pending leg : List.of(ce, pe)) {                            // a leg that does not fill leaves the other held
            FollowerVenue.Fill fill = order(day.account, leg, "ENTRY", "BUY", quantity, leg == ce ? ceAsk : peAsk, 1);
            if (fill.quantity() == 0) {
                outcomes.add(notFilled(day, leg, fill));
                continue;
            }
            long positionId = insertPosition(day, leg, leg.side(), fill, Double.NaN);
            protect(day, leg, positionId);
            reconcileIfUnknown(day, leg, fill);
            outcomes.add(done(leg, fill.quantity()));
        }
        return outcomes;
    }

    /** The risk engine's checks in its order; null = approved, else the REJECTED_ outcome (intent updated). */
    /** A trader's own manual buy (user 9 Dec 2026: always allowed, within the broker's money and the hard limits). */
    private static boolean manual(Pending p) {
        return ManualOrders.STRATEGY.equals(p.strategyId());
    }

    /**
     * A trader's manual buy on a LIVE account (user 10 Dec 2026: "any LIVE real account - manual trades should only honor
     * the stop loss set for that account"): only the account's own loss limit applies (the day's loss, the stop-risk room
     * under it), with the broker's funds, the broker's last entry time and the kill switches; none of the trading limits
     * (open positions, lots per index, lots per contract across accounts, the file's manual day loss and lot caps, the
     * LIVE guard's contracts cap).
     */
    private static boolean manualLive(Day day, Pending p) {
        return manual(p) && (day.account.tradeMode() == TradeMode.LIVE || TradeMode.LIVE.name().equals(p.mode()));
    }

    private String check(Day day, Pending p, boolean add, int newPositions, long lots, double premium) {
        String killed = kills.engaged(day.account, p.strategyId(), p.instrumentKey());
        if (killed != null) {
            return reject(p, "KILL_SWITCH", killed);
        }
        String held = entryHold;
        if (held != null) {
            return reject(p, "RECONCILIATION_UNVERIFIED", held);
        }
        if (!ManualOrders.STRATEGY.equals(p.strategyId()) && !DeskOrders.STRATEGY.equals(p.strategyId())
                && !indices.trades(day.account.id(), p.underlying())) {
            // V65 (user 1 Dec 2026): the account's own choice of indices; a trader's manual or desk trade is theirs
            return reject(p, "INDEX_OFF", day.account.displayName() + " does not trade " + p.underlying() + " (its indices: "
                    + indices.chosen(day.account.id()) + ")");
        }
        if (liveStrategies.off().contains(p.strategyId())) {
            // V35 (user 11 Nov 2026): the owner turned the strategy OFF; a signal published before the switch opens nothing
            return reject(p, "STRATEGY_OFF", p.strategyId() + " is turned OFF by the owner (no new entry or add)");
        }
        // chart-line (plan 2026-11-28, D2): a PAPER line reaches PAPER books only; FanOut makes no other intent for it, and
        // this refuses one that got through anyway. A LIVE line goes on to the LIVE strategy list below like any strategy.
        if (ChartLineStore.STRATEGY.equals(p.strategyId()) && !p.lineLive()
                && (day.account.tradeMode() != TradeMode.PAPER || !TradeMode.PAPER.name().equals(p.mode()))) {
            return reject(p, "LINE_PAPER_ONLY", "a PAPER chart line trades PAPER books only");
        }
        // v22 (D5): the strategy's own day loss on this account stops its new entries and adds; the others keep trading
        double strategyLimit = manualLive(day, p) ? Double.NaN : risk.strategyLimits().dailyLossFor(p.strategyId());
        if (Double.isFinite(strategyLimit)) {
            double lost = -strategyNetToday(day, p.strategyId());
            if (lost >= strategyLimit) {
                return reject(p, "STRATEGY_DAILY_LOSS", String.format("%s lost %.0f today on this account, at or past its "
                        + "own limit of %.0f (%s)", p.strategyId(), lost, strategyLimit, risk.version()));
            }
        }
        // a desk trade (23 Nov 2026, PAPER only) goes to the paper book the owner chose, whatever the workspace's day is
        String switched = DeskOrders.STRATEGY.equals(p.strategyId()) && !TradeMode.LIVE.name().equals(p.mode()) ? null
                : dailySwitchRefusal(day, add);
        if (switched != null) {
            return reject(p, switched.substring(0, switched.indexOf(':')), switched.substring(switched.indexOf(':') + 2));
        }
        if (day.account.tradeMode() == TradeMode.LIVE || TradeMode.LIVE.name().equals(p.mode())) {
            // the owner's choice of LIVE strategies within the risk file's list (V32, user 9 Nov 2026)
            // user 9 Dec 2026 ("manual trading is always allowed by any trader account"): a trader's manual buy is not
            // one of the strategies chosen for LIVE; on a LIVE account it needs only the file's LIVE limits (the owner's
            // OFF switch above still stops it)
            if (manual(p)) {
                if (risk.live() == null) {
                    return reject(p, "LIVE_STRATEGY", "the risk file " + risk.version() + " has no LIVE limits");
                }
            } else {
                List<String> live = liveStrategies.effective(day.account.id(), risk);
                if (!live.contains(p.strategyId())) {
                    return reject(p, "LIVE_STRATEGY", p.strategyId() + " is not one of the account's LIVE strategies "
                            + live);
                }
            }
        }
        if (venue.live()) {
            // code review 3 Nov 2026: a LIVE entry follows its signal at once or not at all (a worker that was down, a lease
            // taken over late: the decision's moment has passed), and none is opened just before the square-off
            java.time.LocalTime last = brokerRules == null ? null : brokerRules.lastLiveEntry(day.account.brokerType());
            if (last == null) {
                return reject(p, "NO_BROKER_RULES", "no LIVE entry: no trading-day rules for "
                        + day.account.brokerType());
            }
            if (!java.time.LocalTime.now(clock.withZone(java.time.ZoneId.of("Asia/Kolkata"))).isBefore(last)) {
                return reject(p, "LATE_ENTRY", "no LIVE entry from " + last + " IST (" + day.account.brokerType()
                        + " square-off " + brokerRules.squareOff(day.account.brokerType()) + ", " + brokerRules.version()
                        + ")");
            }
            java.time.Duration age = java.time.Duration.between(p.at(), clock.instant());
            if (age.compareTo(LIVE_ENTRY_MAX_AGE) > 0) {
                return reject(p, "STALE_SIGNAL", "decided " + age.toSeconds() + " s ago (LIVE entries follow within "
                        + LIVE_ENTRY_MAX_AGE.toSeconds() + " s)");
            }
        }
        if (day.dailyLossLatched) {
            return reject(p, "DAILY_LOSS", "the daily loss limit was reached earlier today");
        }
        String combined = combinedRefusal(day, p, lots, premium);
        if (combined != null) {
            return reject(p, combined.substring(0, combined.indexOf(':')), combined.substring(combined.indexOf(':') + 2));
        }
        EntryDecision capital = day.policy.checkEntry(TradeMode.valueOf(p.mode()), day.equity, premium,
                openPremium(day.account.id()), day.todayNet(), funds(day.account, p.mode()), day.dailyLossLimit, manual(p));
        if (!capital.approved() && capital.code().equals("DAILY_LOSS")) {
            day.dailyLossLatched = true;
            return reject(p, capital.code(), capital.reason());
        }
        if (!add && !manualLive(day, p) && openPositions(day.account.id()) + newPositions > risk.maxOpenPositions()) {
            return reject(p, "MAX_POSITIONS", "max open positions " + risk.maxOpenPositions());
        }
        if (!manualLive(day, p) && lotsHeld(day.account.id(), p.underlying()) + lots > risk.maxLotsPerUnderlying()) {
            return reject(p, "MAX_LOTS", "max lots per underlying " + risk.maxLotsPerUnderlying());
        }
        if (!capital.approved()) {
            return reject(p, capital.code(), capital.reason());
        }
        return null;
    }

    /**
     * A DAILY_SWITCH workspace's checks on today's live session (V29, {@link TradingDay}); null = passes. An entry runs only
     * on the account that is the workspace's entry target now (the member may have switched broker or mode since the
     * fan-out: refused, never sent elsewhere); a LIVE add only while the day is still LIVE on this broker; a LIVE entry or
     * add only while the member's loss limit (LIVE net across all their brokers today) is not reached. Replayed days
     * (another date than today) are left to the fan-out's decision.
     */
    private String dailySwitchRefusal(Day day, boolean add) {
        if (!day.date.equals(TradingDay.today()) || !tradingDay.dailySwitch(day.account.tenantId())) {
            return null;
        }
        if (!add || venue.live()) {
            Long target = tradingDay.entryTargetNow(day.account.tenantId());          // the database's clock
            if (!Long.valueOf(day.account.id()).equals(target)) {
                return "TARGET_CHANGED: the day's broker or PAPER/LIVE switch changed: this account no longer takes "
                        + (add ? "adds" : "entries");
            }
        }
        if (venue.live() && tradingDay.dailyLossReached(day.account.tenantId(), day.date)) {
            return "TENANT_DAILY_LOSS: the member's daily loss limit (LIVE, all brokers) is reached";
        }
        return null;
    }

    /** The tenant's broker-routed accounts (DRY_RUN, LIVE) that the combined limits cover. */
    private static final String TENANT_BROKER_ACCOUNTS = "select id from acct.broker_account where tenant_id = ? "
            + "and enabled and account_role = 'FOLLOWER_TRADE' and trade_mode = ?";
    /**
     * Broker-routed accounts of one mode, of any tenant entitled to a copy group (its own or one it is shared with), that
     * can take a trade now: connected and not killed. Parameters: the copy group (twice), the mode.
     */
    private static final String GROUP_BROKER_ACCOUNTS_TAKING = "select id from acct.broker_account where tenant_id in "
            + "(select tenant_id from acct.copy_group where id = ? union select tenant_id from acct.copy_group_share "
            + "where copy_group_id = ?) and enabled and account_role = 'FOLLOWER_TRADE' and trade_mode = ?"
            + " and connection_status not in ('TOKEN_EXPIRED', 'TOKEN_REJECTED', 'DISCONNECTED') and not exists (select 1 "
            + "from exec.kill_switch k where k.scope = 'ACCOUNT' and k.broker_account_id = acct.broker_account.id "
            + "and k.released_at is null)";
    /** One entry at a time per tenant in this worker while combined limits apply (check, order and booking together). */
    private static final Map<Long, java.util.concurrent.locks.ReentrantLock> TENANT_ENTRY_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * L6 cross-account limits (risk v4 {@code combined}, broker-routed accounts only, counted per trade mode so a DRY_RUN
     * rehearsal never uses a LIVE account's room): COMBINED_PREMIUM when the tenant's premium in use + this entry exceeds
     * the % of their combined allocation, COMBINED_LOTS when lots of this contract across them would exceed the cap;
     * null = within. Entries of a tenant are serialised in this worker while these apply ({@link #TENANT_ENTRY_LOCKS});
     * a tenant's accounts must be served by one worker.
     */
    private String combinedRefusal(Day day, Pending p, long lots, double premium) {
        FollowerRisk.Combined c = risk.combined();
        if (c == null || !venue.broker()) {
            return null;
        }
        Map<String, Object> t = jdbc.queryForMap("select coalesce(sum(p.quantity_open * p.average_entry), 0) premium, "
                        + "coalesce(sum(case when p.instrument_key = ? then p.quantity_open else 0 end), 0) contract_quantity, "
                        + "(select coalesce(sum(allocated_capital), 0) from acct.broker_account where id in ("
                        + TENANT_BROKER_ACCOUNTS + ")) allocations from exec.position p where p.status = 'OPEN' "
                        + "and p.broker_account_id in (" + TENANT_BROKER_ACCOUNTS + ")", p.instrumentKey(),
                day.account.tenantId(), day.account.tradeMode().name(), day.account.tenantId(),
                day.account.tradeMode().name());
        double inUse = ((Number) t.get("premium")).doubleValue();
        double allowed = ((Number) t.get("allocations")).doubleValue() * c.maxOpenPremiumPct() / 100;
        if (!manual(p) && inUse + premium > allowed) {               // a manual buy: the broker's funds, not allocations
            return String.format(java.util.Locale.ROOT, "COMBINED_PREMIUM: the tenant's broker accounts hold %.0f, + %.0f "
                    + "is over %.0f", inUse, premium, allowed);
        }
        long heldLots = ((Number) t.get("contract_quantity")).longValue() / Math.max(1, p.lotSize());
        if (!manualLive(day, p) && heldLots + lots > c.maxLotsPerContract()) {
            return "COMBINED_LOTS: " + heldLots + " lots of " + p.symbol() + " held across the tenant's accounts, + " + lots
                    + " is over " + c.maxLotsPerContract();
        }
        return null;
    }

    /**
     * L6 liquidity allocator (risk v4 {@code share_liquidity}): the account's share of a decision's usable depth = its
     * allocation over the allocations of the broker-routed accounts of the same mode subscribed to the strategy in the
     * copy group that can take it now (connected, not killed), across every tenant entitled to the group (29 Oct 2026:
     * family members' accounts buy the same strike at the same second from the same book as the owner's). 1 otherwise.
     */
    private double liquidityShare(Day day, Pending p) {
        FollowerRisk.Combined c = risk.combined();
        if (c == null || !c.shareLiquidity() || !venue.broker()) {
            return 1;
        }
        Double all = jdbc.queryForObject("select coalesce(sum(a.allocated_capital), 0) from acct.broker_account a "
                + "join acct.strategy_subscription s on s.broker_account_id = a.id and s.enabled where s.copy_group_id = ? "
                + "and s.strategy_id = ? and a.id in (" + GROUP_BROKER_ACCOUNTS_TAKING + ")", Double.class, p.copyGroupId(),
                p.strategyId(), p.copyGroupId(), p.copyGroupId(), day.account.tradeMode().name());
        return all == null || all <= 0 ? 1 : Math.min(1, day.account.allocatedCapital() / all);
    }

    private double scaledBudget(Day day, Pending p) {
        if (!(p.budget() > 0) || !(p.referenceCapital() > 0)) {
            return 0;
        }
        double base = p.budget() * (day.equity / p.referenceCapital()) * p.sizeMultiplier();
        double fill = fillFactor(day, p);
        if (!(fill > 1)) {
            return base;
        }
        // v17: the extra comes from spare capital only (as the RVOL boost), so it never exceeds what is free and never
        // makes an entry smaller than today's
        double free = day.equity - openPremium(day.account.id());
        return Math.max(base, Math.min(base * fill, 0.97 * free));
    }

    /**
     * follower-risk v17 (user 22 Nov 2026: "real capital should be allocated just like how the PAPER allocation does, and if
     * any of the strategy is not selected for live should auto adjusted among all other remaining strategies"): on a LIVE
     * intent, 1 unless the strategies selected for LIVE on the account, subscribed and in the signal's set have budgets
     * adding up to less than the reference capital; then reference / their sum, so they fill the account's equity in
     * PAPER-1's proportions. The factor is never below 1 and {@link #scaledBudget} takes the extra from spare capital only,
     * so one entry is never smaller than v16's; but a filled entry can leave no capital for a later one the same day (the
     * same strategy on the other index, or another selected strategy), which v16's smaller entries would both have fit.
     */
    private double fillFactor(Day day, Pending p) {
        // the same LIVE test as check() (review 22 Nov 2026): the account's mode or the intent's
        boolean live = day.account.tradeMode() == TradeMode.LIVE || TradeMode.LIVE.name().equals(p.mode());
        if (!risk.fillLiveAllocation() || !live || p.setBudgets().isEmpty()) {
            return 1;
        }
        java.util.Set<String> selected = new java.util.HashSet<>(liveStrategies.effective(day.account.id(), risk));
        // every copy group the account follows (review 22 Nov 2026), not only this decision's
        selected.retainAll(jdbc.queryForList("select distinct strategy_id from acct.strategy_subscription "
                + "where broker_account_id = ? and enabled", String.class, day.account.id()));
        return fillFactor(p.setBudgets(), selected, p.strategyId(), p.referenceCapital());
    }

    /** The v17 factor for {@code strategy}: reference / (sum of the selected strategies' set budgets), at least 1. */
    static double fillFactor(Map<String, Double> setBudgets, java.util.Collection<String> selected, String strategy,
                             double referenceCapital) {
        if (!selected.contains(strategy) || !setBudgets.containsKey(strategy) || !(referenceCapital > 0)) {
            return 1;
        }
        double sum = 0;
        for (String s : new java.util.HashSet<>(selected)) {
            Double b = setBudgets.get(s);
            if (b != null && b > 0) {
                sum += b;
            }
        }
        return sum > 0 ? Math.max(1, referenceCapital / sum) : 1;
    }

    // ---------------------------------------------------------------- v14 stop-risk cap

    /**
     * The share of an entry's premium lost when its broker stop sells it: the stop's trigger % below the entry, then the
     * stop-limit filled at its limit, {@code stopLimitOffsetPct} % below the trigger (a 50 % stop: 52.5 %).
     */
    private double stopLossShare(double stopPct) {
        double stop = Double.isNaN(stopPct) && risk.orders() != null ? risk.orders().defaultStopPct() : stopPct;
        double offset = risk.orders() == null ? 0 : risk.orders().stopLimitOffsetPct();
        return Double.isNaN(stop) ? 1 : 1 - (1 - stop / 100) * (1 - offset / 100);
    }

    /** What the account's open positions could lose before their broker stops sell them. */
    private double stopRisk(long accountId) {
        double total = 0;
        for (Map<String, Object> pos : jdbc.queryForList("select quantity_open, average_entry, stop_pct from exec.position "
                + "where broker_account_id = ? and status = 'OPEN' and quantity_open > 0", accountId)) {
            Object stop = pos.get("stop_pct");
            total += ((Number) pos.get("quantity_open")).longValue() * ((Number) pos.get("average_entry")).doubleValue()
                    * stopLossShare(stop == null ? Double.NaN : ((Number) stop).doubleValue());
        }
        return total;
    }

    /** The cap in rupees: max_stop_risk_pct_of_daily_loss of the day's loss limit (the account's own, else the %). */
    private double stopRiskCap(Day day) {
        double limit = day.dailyLossLimit > 0 ? day.dailyLossLimit : day.equity * risk.limits().dailyLossPct() / 100;
        return limit * risk.maxStopRiskPct() / 100;
    }

    /**
     * v14 (review 19 Nov 2026: on 19 Nov two oi-burst-cross entries with 50 % broker stops put Rs 41.7K at risk against
     * ZERODHA-1's Rs 22K day limit): the most lots this entry may take so that the open positions plus it could lose at
     * most the cap before their broker stops sell them; Long.MAX_VALUE when the cap is off.
     */
    private long stopRiskFit(Day day, Pending p, double price) {
        return stopRiskFit(day, p, price, p.stopPct());
    }

    /** As {@link #stopRiskFit(Day, Pending, double)} with the entry's broker stop at {@code stopPct} (v28: a fitted one). */
    private long stopRiskFit(Day day, Pending p, double price, double stopPct) {
        if (!risk.capsStopRisk()) {
            return Long.MAX_VALUE;
        }
        double perLot = p.lotSize() * price * stopLossShare(stopPct);
        return perLot > 0 ? Math.max(0, (long) Math.floor(stopRiskRoom(day) / perLot)) : Long.MAX_VALUE;
    }

    /**
     * The room left under the cap: the cap less what the open positions could lose to their broker stops and, from v15
     * (review 19 Nov 2026: a -15K morning left v14 a full 22K of stop risk), less the day's realised loss.
     */
    private double stopRiskRoom(Day day) {
        return stopRiskCap(day) - stopRisk(day.account.id()) - realisedLossToday(day);
    }

    /** v15: today's realised loss on this account (0 on a day in profit); 0 when the risk file does not count it. */
    private double realisedLossToday(Day day) {
        return risk.stopRiskCountsRealised() ? Math.max(0, -day.todayNet()) : 0;
    }

    private String stopRiskReason(Day day, Pending p, double price) {
        return stopRiskReason(day, p, price, p.stopPct());
    }

    private String stopRiskReason(Day day, Pending p, double price, double stopPct) {
        return String.format("the stop-risk cap: open positions could lose %.0f before their broker stops%s, one lot of this "
                + "entry %.0f more, the cap is %.0f", stopRisk(day.account.id()), realisedLossToday(day) > 0
                ? String.format(" and %.0f is lost today", realisedLossToday(day)) : "",
                p.lotSize() * price * stopLossShare(stopPct), stopRiskCap(day));
    }

    /** v28: a pool entry's lots and the stop % its broker stop rests at (NaN: the default stop, as the signal's). */
    record PoolStop(long lots, double stopPct) {
    }

    /**
     * v28 (user 6 Dec 2026: 97 % of the capital, and the open positions never past the day's loss limit): the lots of a
     * pool entry and its broker stop so that, filled at the stop's limit ({@code offsetPct} % under the trigger), the
     * entry loses at most {@code room}. The strategy's own stop ({@code strategyStopPct}, NaN: {@code defaultStopPct}) when
     * it fits; else the loosest stop that fits, rounded down to 0.5 %, when that is at least {@code minStopPct} (or the
     * strategy's own stop when that is tighter); else the lots that fit with a stop there. Lots 0: nothing fits.
     */
    static PoolStop fitPoolStop(long lots, int lotSize, double price, double strategyStopPct, double defaultStopPct,
                                double offsetPct, double room, double minStopPct) {
        double own = Double.isNaN(strategyStopPct) ? defaultStopPct : strategyStopPct;
        double lotValue = lotSize * price;
        if (lots < 1 || !(lotValue > 0) || !(room > 0)) {
            return new PoolStop(0, strategyStopPct);
        }
        if (lots * lotValue * lossShare(own, offsetPct) <= room) {
            return new PoolStop(lots, strategyStopPct);
        }
        double needed = room / (lots * lotValue);
        double stop = Math.floor(200 * (1 - (1 - needed) / (1 - offsetPct / 100))) / 2;
        double floor = Math.min(minStopPct, own);
        if (stop >= floor) {
            return new PoolStop(lots, stop);
        }
        long fit = (long) Math.floor(room / (lotValue * lossShare(floor, offsetPct)));
        return new PoolStop(Math.max(0, Math.min(lots, fit)), floor);
    }

    /**
     * v28 (review 6 Dec 2026): the loosest stop, at most {@code startStop} %, then down in 0.5 % steps, at which a position of
     * {@code quantity} bought at {@code average}, its broker stop priced as {@link BrokerVenue} prices it (trigger and limit
     * on the tick) and filled at its limit, loses at most {@code room} with the sale's charges ({@code sellCharges} of the
     * limit price). 0.5 % when none does (the day's room is spent: the day's loss limit sells it anyway).
     */
    static double fitStopToRoom(long quantity, double average, double startStop, double offsetPct, double tick, double room,
                                java.util.function.DoubleUnaryOperator sellCharges) {
        double s = startStop;
        while (s > 0.5) {
            double trigger = Math.round(average * (1 - s / 100) / tick) * tick;
            double limit = Math.max(tick, Math.round(trigger * (1 - offsetPct / 100) / tick) * tick);
            if (quantity * (average - limit) + sellCharges.applyAsDouble(limit) <= room) {
                return s;
            }
            double next = Math.floor(s * 2) / 2;
            s = next < s ? next : s - 0.5;
        }
        return Math.min(startStop, 0.5);
    }

    /** v28: the stop % (at most {@code planned}; NaN: the default) a filled pool entry rests at, its buy charges paid. */
    private double poolStopAfterFill(Day day, Pending p, FollowerVenue.Fill fill, double planned) {
        OrderRules o = risk.orders();
        double room = stopRiskRoom(day) - buyCharges(day, p, fill);
        double stop = fitStopToRoom(fill.quantity(), fill.price(), Double.isNaN(planned) ? o.defaultStopPct() : planned,
                o.stopLimitOffsetPct(), o.tick(), room,
                limit -> charge(day.date, p.underlying(), Side.SELL, limit, fill.quantity()));
        if (!sameStop(stop, planned) && !(Double.isNaN(planned) && stop == o.defaultStopPct())) {
            log.info("account {} ({}): {} {} filled {} at {}: broker stop {} -> {} % (the day's loss room {})",
                    day.account.id(), day.account.displayName(), p.strategyId(), p.symbol(), fill.quantity(), fill.price(),
                    Double.isNaN(planned) ? "default" : planned, stop, Math.round(room));
            return stop;
        }
        return planned;
    }

    /** The share of the premium lost by a stop {@code stopPct} % under the entry filled {@code offsetPct} % under that. */
    static double lossShare(double stopPct, double offsetPct) {
        return 1 - (1 - stopPct / 100) * (1 - offsetPct / 100);
    }

    private static boolean sameStop(double a, double b) {
        return Double.isNaN(a) ? Double.isNaN(b) : a == b;
    }

    // ---------------------------------------------------------------- exits

    /**
     * An intent on the account's open position of its strategy (ADD, RESTOP, EXIT) runs holding that position's lock
     * (user 7 Dec 2026): while a person's exit is selling it, the intent waits for the next turn (PENDING), never for the
     * exit. Nothing held: the step itself says so.
     */
    private String onPosition(Day day, Pending p, java.util.function.Supplier<String> step) {
        String legSide = "EXIT".equals(p.action()) && p.legGroup() != null && p.legGroup().startsWith("STRADDLE:")
                ? p.legGroup().substring(9) : null;
        Map<String, Object> position = openPosition(day.account.id(), p.strategyId(), p.underlying(), legSide);
        if (position == null) {
            return step.get();
        }
        long positionId = ((Number) position.get("id")).longValue();
        if (!PositionLocks.tryLock(positionId)) {
            return "PENDING_POSITION_EXITING";
        }
        try {
            // review 7 Dec 2026: the step reads the strategy's open position again on its own; read it again inside the
            // lock, so the step can only act on the position held here. Between the read above and the lock, an exit may
            // have closed this one and be selling the next (a Flatten goes position by position): that one is the exit's,
            // and the intent waits for the next turn
            Map<String, Object> locked = openPosition(day.account.id(), p.strategyId(), p.underlying(), legSide);
            if (locked != null && ((Number) locked.get("id")).longValue() != positionId) {
                return "PENDING_POSITION_EXITING";
            }
            return step.get();
        } finally {
            PositionLocks.unlock(positionId);
        }
    }

    private String exit(Day day, Pending p) {
        String legSide = p.legGroup() != null && p.legGroup().startsWith("STRADDLE:") ? p.legGroup().substring(9) : null;
        Map<String, Object> position = openPosition(day.account.id(), p.strategyId(), p.underlying(), legSide);
        if (position == null) {
            return skip(p, "NOT_HELD", "the account holds no position to exit");
        }
        long heldToken = ((Number) position.get("instrument_token")).longValue();
        if (p.token() > 0 && heldToken != p.token()) {
            // code review 24 Oct 2026: never sell a contract the account does not hold (a restarted signal source can
            // exit a different strike than the follower's orphaned position); the held one is left to its broker stop,
            // the end-of-day square-off or a flatten
            return skip(p, "CONTRACT_MISMATCH", "the exit is for " + p.symbol() + " but the account holds another contract "
                    + "of this strategy (instrument " + heldToken + ")");
        }
        if (p.reason() != null && SIGNAL_NOT_FILLED.contains(p.reason())) {
            // 24 Nov 2026 (user: "in LIVE it may place the order so in that case it immediately closes the LIVE
            // position?"): the signal account's own simulated entry did not fill, so it closed with nothing bought. That
            // is not a strategy exit: this account's position is its own fill. Nothing is sold; the position keeps its
            // broker stop, the end-of-day square-off and the trader's Exit. An alert says it has no strategy exits.
            long held = ((Number) position.get("id")).longValue();
            kills.audit(day.account, "execution", "SIGNAL_NOT_FILLED", Map.of("intent", p.intentId(), "position", held,
                    "strategy", p.strategyId(), "symbol", p.symbol() == null ? "" : p.symbol(), "signal_reason", p.reason()));
            return skip(p, "SIGNAL_NOT_FILLED", "the signal account's entry did not fill (" + p.reason() + "): not a "
                    + "strategy exit; position " + held + " is kept with its broker stop and the end-of-day square-off");
        }
        if (!(p.price() > 0) && !venue.broker()) {
            return reject(p, "NO_EXIT_PRICE", "the signal's exit price is unknown");
        }
        long positionId = ((Number) position.get("id")).longValue();
        long quantity = ((Number) position.get("quantity_open")).longValue();
        Map<String, Object> tries = jdbc.queryForMap("select attempts, updated_at > now() - interval '"
                + EXIT_RETRY_AFTER.toSeconds() + " seconds' recent from exec.trade_intent where id = ?", p.intentId());
        int attempts = ((Number) tries.get("attempts")).intValue();
        if (venue.broker() && attempts > 0 && Boolean.TRUE.equals(tries.get("recent"))) {
            return "PENDING_EXIT_RETRY";                               // the last attempt failed moments ago: wait
        }
        String unresolved = venue.unresolvedSell(day.account, positionId, p.intentId());
        if (unresolved != null) {
            // review 8 Nov 2026: an earlier sell of this contract may have sold already (its end is not known yet):
            // nothing more is sold until it is (adoptLateFills books it, or finds it never reached the broker)
            return "PENDING_UNRESOLVED_SELL";
        }
        Long brokerHolds = venue.brokerHolds(day.account, InstrumentKeys.normalize((String) position.get("instrument_key"),
                heldToken));
        if (brokerHolds != null && brokerHolds < quantity) {
            // review 8 Nov 2026: the broker's book holds less than our position (sold by hand in Kite): our guard would
            // refuse the sell (a refused order and an alert every retry, then a kill); its stop stays as it is, nothing is
            // sent, and the reconciliation books the hand sale (or engages the kill switch)
            return "PENDING_BROKER_HOLDS_LESS";
        }
        // plan section 3, exit sequencing: the broker stop comes off first; if it already sold, nothing more is sent
        FollowerVenue.Release release = venue.release(day.account, positionId);
        if (release.retryLater()) {
            return "PENDING_STOP_RELEASE";
        }
        if (release.soldQuantity() > 0) {
            book(day, positionId, release.sold(), release.at(), "BROKER_STOP");
            quantity -= release.soldQuantity();
        }
        String outcome;
        if (quantity <= 0) {
            outcome = skip(p, "STOPPED_AT_BROKER", "the broker stop sold the position before this exit");
        } else {
            FollowerVenue.Fill fill = order(day.account, p, "EXIT", "SELL", quantity, sellPrice(p.price()), 1 + attempts);
            if (fill.quantity() > 0) {
                book(day, positionId, fill.parts(), fill.at(), p.reason());
            }
            if (fill.quantity() < quantity) {
                // the rest keeps a broker stop. Code review 3 Nov 2026: a broker exit is tried again (a quote that failed
                // once, a refused place, a chase that ran out), EXIT_ATTEMPTS times in all, EXIT_RETRY_AFTER apart, each
                // audited (an alert); only then is it given up and the account's entries stopped. An order of unknown
                // outcome is not retried (a second sell could be a short): the account is reconciled. Review 8 Nov 2026:
                // nor is a stop re-armed beside it (both could sell); ensureProtected arms it once its end is known
                if (fill.unknown()) {
                    protectionChecked.remove(day.account.id() + ":" + day.date);
                } else {
                    protect(day, p, positionId);
                }
                String left = (quantity - fill.quantity()) + " of " + p.symbol() + " still held (" + fill.code() + ": "
                        + fill.reason() + ")";
                if (venue.broker() && !fill.unknown() && attempts + 1 < EXIT_ATTEMPTS) {
                    jdbc.update("update exec.trade_intent set attempts = attempts + 1, reject_code = ?, reject_reason = ?, "
                            + "updated_at = now() where id = ?", fill.code(), "retrying: " + left, p.intentId());
                    kills.audit(day.account, "execution", "EXIT_RETRY", Map.of("attempt", attempts + 1, "of", EXIT_ATTEMPTS,
                            "left", left));
                    return "PENDING_EXIT_RETRY";
                }
                kills.engageAccount(day.account, "EXIT_NOT_FILLED: " + left + " after " + (attempts + 1) + " attempt(s)",
                        "execution");
                return fail(p, fill.unknown() ? "ORDER_UNKNOWN" : "EXIT_NOT_FILLED", fill.reason());
            }
            outcome = done(p, quantity);
        }
        day.retries.removeIf(r -> r.positionId() == positionId);       // its pending adds die with the position
        retry(day, p.at());                                            // this exit freed capital
        return outcome;
    }

    /**
     * Capital-refused adds, retried when an exit frees capital, as PAPER-1's strategies re-ask every snapshot: each
     * pending add whose position is still open is re-sized at the position's scale (and the replay depth ceiling),
     * priced at the contract's ask at that moment (stored ticks), and checked again; a retry still refused for capital
     * stays pending, any other refusal or a missing quote drops it.
     */
    private void retry(Day day, Instant at) {
        for (Retry r : List.copyOf(day.retries)) {
            if (!PositionLocks.tryLock(r.positionId())) {
                continue;                                  // an exit is selling it: tried again when another exit frees capital
            }
            try {
                retryOne(day, at, r);
            } finally {
                PositionLocks.unlock(r.positionId());
            }
        }
    }

    private void retryOne(Day day, Instant at, Retry r) {
        Pending p = r.add();
        Map<String, Object> position = jdbc.queryForList("select id, quantity_open, average_entry, sizing_scale, status "
                + "from exec.position where id = ?", r.positionId()).getFirst();
        if (!"OPEN".equals(position.get("status"))) {
            day.retries.remove(r);
            return;
        }
        double ask = quotes.askAt(day.date, p.underlying(), p.token(), at);
        if (!(ask > 0)) {
            day.retries.remove(r);
            day.retried.merge("RETRY_NO_QUOTE", 1, Integer::sum);
            return;
        }
        double scale = ((Number) position.get("sizing_scale")).doubleValue();
        long held = ((Number) position.get("quantity_open")).longValue();
        long lots = Math.max(1, (long) Math.floor(p.strategyLots() * scale));
        if (p.bookQuantity() >= 0) {
            lots = Math.min(lots, (long) (p.bookQuantity() - held) / p.lotSize());
        }
        if (lots < 1) {
            day.retries.remove(r);
            return;
        }
        long quantity = lots * p.lotSize();
        double price = buyPrice(ask);
        String refused = check(day, p, true, 0, lots, quantity * price);
        if (refused != null) {
            if (!refused.equals("REJECTED_CAPITAL")) {
                day.retries.remove(r);
            }
            return;
        }
        FollowerVenue.Fill fill = order(day.account, p, "ENTRY", "BUY", quantity, price, 2);
        if (fill.quantity() == 0) {
            day.retries.remove(r);
            return;
        }
        addToPosition(day, p, r.positionId(), held, ((Number) position.get("average_entry")).doubleValue(), fill);
        protect(day, p, r.positionId());
        jdbc.update("update exec.trade_intent set state = 'EXECUTED', quantity = ?, attempts = attempts + 1, "
                + "reject_code = 'CAPITAL_RETRIED', reject_reason = ?, updated_at = now() where id = ?", fill.quantity(),
                "filled on retry at " + at + " for " + fill.price(), p.intentId());
        day.retries.remove(r);
        day.retried.merge("EXECUTED_RETRY", 1, Integer::sum);
    }

    // ---------------------------------------------------------------- records

    /** The new position (its stop_pct: the signal's, else none); returns its id. */
    private long insertPosition(Day day, Pending p, String side, FollowerVenue.Fill fill, double scale) {
        return insertPosition(day, p, side, fill, scale, p.stopPct());
    }

    /** As above with the position's stop_pct {@code stopPct} (v28: a pool entry's fitted stop; NaN: none). */
    private long insertPosition(Day day, Pending p, String side, FollowerVenue.Fill fill, double scale, double stopPct) {
        long id = jdbc.queryForObject("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, "
                        + "strategy_id, underlying, option_side, instrument_token, instrument_key, symbol, quantity_open, "
                        + "average_entry, opened_at, charges, status, sizing_scale, stop_pct) values (?, ?, ?, ?, ?, ?, ?, ?, ?, "
                        + "?, ?, ?, ?, 'OPEN', ?, ?) returning id", Long.class, day.account.tenantId(), day.account.id(),
                p.intentId(), p.strategyId(), p.underlying(), side, p.token(), p.instrumentKey(), p.symbol(), fill.quantity(),
                fill.price(), Timestamp.from(fill.at()), buyCharges(day, p, fill), Double.isNaN(scale) ? null : scale,
                Double.isNaN(stopPct) ? null : stopPct);
        lineStop(day, p, id, side);                // V60: every chart-line position gets its line's index stop (review)
        return id;
    }

    /**
     * Fix 1 (10 Dec 2026, "a stop is never widened"): the broker stop is average x (1 - stop_pct), so an add filled below
     * the average would pull the trigger down. The stop_pct is re-set so the trigger stays where it rested; an add above
     * the average raises it (tighter), as before.
     */
    private void holdTriggerOnAdd(Day day, Pending p, long positionId, double averageBefore, Object stopPct) {
        double pct = restingStopPct(stopPct);
        double averageAfter = jdbc.queryForObject("select average_entry from exec.position where id = ?", Double.class,
                positionId);
        double kept = stopPctKeepingTrigger(averageBefore, pct, averageAfter);
        if (kept != pct && !Double.isNaN(kept)) {
            jdbc.update("update exec.position set stop_pct = ? where id = ?", kept, positionId);
            log.info("account {} ({}): {} {} add below the average ({} -> {}): stop {} % -> {} % keeps its trigger {}",
                    day.account.id(), day.account.displayName(), p.strategyId(), p.symbol(), averageBefore, averageAfter,
                    pct, kept, averageBefore * (1 - pct / 100));
        }
    }

    /**
     * The stop % that keeps the trigger {@code averageBefore x (1 - pct)} once the average is {@code averageAfter}: the same
     * pct when the average did not fall (or nothing is known), else the smaller pct with the same trigger. An average at or
     * under the old trigger (the add filled through the stop) keeps the pct: the stop is then already due.
     */
    static double stopPctKeepingTrigger(double averageBefore, double pct, double averageAfter) {
        if (!(pct > 0) || !(averageBefore > 0) || !(averageAfter > 0) || averageAfter >= averageBefore) {
            return pct;
        }
        double trigger = averageBefore * (1 - pct / 100);
        return averageAfter > trigger ? 100 * (1 - trigger / averageAfter) : pct;
    }

    /** True when stop % {@code asked} sits further below the entry than {@code resting} (NaN resting: nothing to compare). */
    static boolean looser(double asked, double resting) {
        return !Double.isNaN(resting) && asked > resting + 1e-9;
    }

    /** The stop % resting on a position: its own, else the risk file's default (NaN when neither is known). */
    private double restingStopPct(Object stopPct) {
        if (stopPct != null) {
            return ((Number) stopPct).doubleValue();
        }
        return risk.orders() != null ? risk.orders().defaultStopPct() : Double.NaN;
    }

    /** A LIVE chart line: its owner can loosen its stop only by confirming LIVE again (ChartLineController, D2). */
    private static boolean ownerConfirmedLine(Pending p) {
        return ChartLineStore.STRATEGY.equals(p.strategyId()) && p.lineLive();
    }

    private void addToPosition(Day day, Pending p, long positionId, long held, double average, FollowerVenue.Fill fill) {
        long total = held + fill.quantity();
        jdbc.update("update exec.position set quantity_open = ?, average_entry = ?, charges = charges + ? where id = ?",
                total, (average * held + fill.price() * fill.quantity()) / total, buyCharges(day, p, fill), positionId);
    }

    /**
     * Books a sale (its executed orders, each charged on its own): realised gross and charges added; the position closes
     * when nothing is left.
     */
    private void book(Day day, long positionId, List<FollowerVenue.Part> parts, Instant at, String reason) {
        Map<String, Object> pos = jdbc.queryForMap("select underlying, quantity_open, average_entry from exec.position "
                + "where id = ?", positionId);
        long open = ((Number) pos.get("quantity_open")).longValue();
        double average = ((Number) pos.get("average_entry")).doubleValue();
        String underlying = (String) pos.get("underlying");
        long sold = 0;
        double gross = 0, charges = 0;
        for (FollowerVenue.Part part : parts) {
            long q = Math.min(part.quantity(), open - sold);
            if (q <= 0) {
                break;
            }
            sold += q;
            gross += (part.price() - average) * q;
            charges += charge(day.date, underlying, Side.SELL, part.price(), q);
        }
        long total = parts.stream().mapToLong(FollowerVenue.Part::quantity).sum();
        if (total > open) {
            // review 8 Nov 2026: a sale over what our book holds of the position (the broker may now be short, or our book
            // is wrong) was capped silently: booked up to what is held, and the account's entries stop (an alert)
            kills.engageAccount(day.account, "SELL_OVER_POSITION: " + total + " sold (" + reason + ") of position "
                    + positionId + " holding " + open, "execution");
        }
        if (sold <= 0) {
            return;
        }
        boolean closes = sold == open;
        jdbc.update("update exec.position set quantity_open = quantity_open - ?, realised_gross = coalesce(realised_gross, 0) "
                        + "+ ?, charges = charges + ?, closed_at = case when ? then ? else closed_at end, exit_reason = case "
                        + "when ? then ? else exit_reason end, status = case when ? then 'CLOSED' else status end where id = ?",
                sold, gross, charges, closes, Timestamp.from(at), closes, reason, closes, positionId);
    }

    private void book(Day day, long positionId, long quantity, double price, Instant at, String reason) {
        book(day, positionId, List.of(new FollowerVenue.Part(quantity, price)), at, reason);
    }

    /** Charges of the buy orders of a fill, each child order on its own. */
    private double buyCharges(Day day, Pending p, FollowerVenue.Fill fill) {
        double total = 0;
        for (FollowerVenue.Part part : fill.parts()) {
            total += charge(day.date, p.underlying(), Side.BUY, part.price(), part.quantity());
        }
        return total;
    }

    /**
     * Arms (or re-sizes) the position's broker stop. A stop that sold in the meantime is booked first and the rest
     * re-protected. A stop that cannot be placed means an emergency exit (the long-option rule): every stop of the
     * position comes off first (so nothing is sold twice), then what is left is sold, and the account's entries stop.
     */
    private void protect(Day day, Pending p, long positionId) {
        try {
            protect(day, p, positionId, p.symbol());
        } catch (BrokerException e) {
            if (e.kind() != BrokerException.Kind.SESSION) {
                throw e;
            }
            // the fill is booked; the stop is placed at the next login (ensureProtected), entries wait till then
            loseSession(day.account, e);
        }
    }

    /**
     * G1 (9 Dec 2026): a stop that ended at the broker without selling (an RMS cancel, a cancel or reject after it was
     * accepted). Before, only its row was updated: once the day's stops were confirmed, nothing checked them again, so the
     * position stayed without a stop for the rest of the day and nobody was told. Now: audited STOP_ENDED (an alert) and
     * every stop of the account is checked again ({@link #ensureProtected} re-arms it; the broker holding less, a hand
     * sale, is left to reconciliation as before). The first cancel of the day is re-armed after {@link #STOP_REARM_GRACE},
     * a reject at once, any later end after {@link #PROTECT_BACK_OFF}. The {@link #STOP_ENDS_KILL_AFTER}th end of one
     * position's stops in a day also stops the account's entries: something keeps taking its stop away.
     */
    private void stopEnded(Day day, List<FollowerVenue.StopEnded> stops) {
        FollowerVenue.StopEnded e = stops.getFirst();                     // one position's stops (its slices) at one look
        int ends = stopEnds.merge(day.date + ":" + e.positionId(), 1, Integer::sum);
        stopEnds.keySet().removeIf(k -> !k.startsWith(day.date + ":"));
        java.time.Duration wait = ends > 1 ? protectBackOff
                : stops.stream().allMatch(x -> "CANCELLED".equals(x.status())) ? stopRearmGrace : java.time.Duration.ZERO;
        if (!wait.isZero()) {
            protectRetryAt.put(e.positionId(), Instant.now().plus(wait));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("position", e.positionId());
        detail.put("symbol", e.symbol());
        detail.put("stop", stops.stream().map(FollowerVenue.StopEnded::tag).toList());
        detail.put("status", e.status());
        detail.put("broker_message", e.message() == null ? "" : e.message());
        detail.put("unprotected_quantity", stops.stream().mapToLong(FollowerVenue.StopEnded::unsold).sum());
        detail.put("ends_today", ends);
        detail.put("action", "its broker stop is placed again " + (wait.isZero() ? "now" : "in " + wait.toSeconds() + " s")
                + ", unless the broker no longer holds it (sold by hand)");
        kills.audit(day.account, "execution", "STOP_ENDED", detail);
        log.warn("account {} ({}): stop {} of {} ended {} at the broker unsold ({}); re-armed {}", day.account.id(),
                day.account.displayName(), e.tag(), e.symbol(), e.status(), e.message(),
                wait.isZero() ? "now" : "in " + wait.toSeconds() + " s");
        recheckProtection(day.account.id());
        if (ends == STOP_ENDS_KILL_AFTER) {
            kills.engageAccount(day.account, "STOP_KEEPS_ENDING: the broker stop of " + e.symbol() + " ended unsold " + ends
                    + " times today (last " + e.status() + ": " + e.message() + ")", "execution");
        }
    }

    /**
     * G2 (9 Dec 2026): a stop-limit whose market fell through its limit rests unfilled (TRIGGER_PENDING and OPEN were
     * both written OPEN, so nothing told it from a waiting stop). One triggered and unfilled for {@link #STOP_GAP_AFTER}
     * is chased when the broker's quote confirms it: the last trade at or under its trigger (a status quirk, a waiting
     * stop shown OPEN after a modify, never sells) and the bid under its limit. Its position is exited the trader's
     * Exit's way (stop off first, a marketable limit re-priced at the bid, then through it), audited STOP_GAPPED (an
     * alert). What a chase leaves open is chased again every {@link #STOP_GAP_AFTER} while the last trade stays at or
     * under the trigger (its re-armed stop may be refused, or rest under the market again); back over it, its stop
     * protects it again. The bid at or above the limit: it should fill, so it waits; still resting after
     * {@link #STOP_TRIGGERED_ALERT_AFTER} (no bid, or the bid at the limit): STOP_TRIGGERED_UNFILLED once. Returns how
     * many positions it closed.
     */
    private int chaseGappedStops(Day day, List<FollowerVenue.StopTriggered> triggered) {
        String prefix = day.account.id() + ":";
        Instant now = stopClock.get();
        Set<String> seen = new HashSet<>();
        triggered.forEach(t -> seen.add(prefix + t.tag()));
        triggeredSince.keySet().removeIf(k -> k.startsWith(prefix) && !seen.contains(k));
        triggeredAlerted.removeIf(k -> k.startsWith(prefix) && !seen.contains(k));
        int closed = 0;
        Set<Long> chased = new HashSet<>();
        for (FollowerVenue.StopTriggered t : triggered) {
            String key = prefix + t.tag();
            Instant since = triggeredSince.computeIfAbsent(key, k -> now);
            java.time.Duration resting = java.time.Duration.between(since, now);
            if (resting.compareTo(stopGapAfter) < 0 || chased.contains(t.positionId())) {
                continue;
            }
            com.autotrade.broker.Quote q = venue.quote(day.account, t.instrumentKey());
            double bid = q != null && q.bid() > 0 ? q.bid() : Double.NaN;
            double last = q != null && q.last() > 0 ? q.last() : Double.NaN;
            if (Double.isFinite(bid) && bid < t.limit() && Double.isFinite(last) && last <= t.trigger()) {
                chased.add(t.positionId());
                triggeredSince.remove(key);
                closed += chase(day, t.positionId(), t.symbol(), t.instrumentKey(), t.trigger(), Map.of("stop", t.tag(),
                        "trigger", t.trigger(), "limit", t.limit(), "bid", bid, "last", last, "unfilled", t.unfilled(),
                        "resting_sec", resting.toSeconds()), now);
            } else if (resting.compareTo(stopTriggeredAlertAfter) >= 0 && triggeredAlerted.add(key)) {
                kills.audit(day.account, "execution", "STOP_TRIGGERED_UNFILLED", Map.of("position", t.positionId(),
                        "symbol", t.symbol(), "stop", t.tag(), "limit", t.limit(), "trigger", t.trigger(),
                        "bid", Double.isFinite(bid) ? bid : "unknown", "last", Double.isFinite(last) ? last : "unknown",
                        "unfilled", t.unfilled(), "resting_sec", resting.toSeconds()));
            }
        }
        // what an earlier chase left open (and no triggered stop above speaks for it)
        for (Map.Entry<Long, Gap> g : new ArrayList<>(gapped.entrySet())) {
            Gap gap = g.getValue();
            long positionId = g.getKey();
            if (gap.accountId() != day.account.id() || chased.contains(positionId)
                    || triggered.stream().anyMatch(t -> t.positionId() == positionId)) {
                continue;
            }
            Integer open = jdbc.queryForObject("select count(*) from exec.position where id = ? and status = 'OPEN' "
                    + "and quantity_open > 0", Integer.class, positionId);
            if (open == null || open == 0) {
                gapped.remove(positionId);
                continue;
            }
            if (java.time.Duration.between(gap.chasedAt(), now).compareTo(stopGapAfter) < 0) {
                continue;
            }
            com.autotrade.broker.Quote q = venue.quote(day.account, gap.instrumentKey());
            double bid = q != null && q.bid() > 0 ? q.bid() : Double.NaN;
            double last = q != null && q.last() > 0 ? q.last() : Double.NaN;
            if (Double.isFinite(last) && last > gap.trigger()) {
                gapped.remove(positionId);                     // back over its trigger: its stop protects it again
            } else if (Double.isFinite(bid) && Double.isFinite(last)) {
                closed += chase(day, positionId, gap.symbol(), gap.instrumentKey(), gap.trigger(), Map.of("trigger",
                        gap.trigger(), "bid", bid, "last", last, "again", true), now);
            }
        }
        return closed;
    }

    /** One G2 chase of a position: flatten it, audit STOP_GAPPED with what happened; 1 when it closed. */
    private int chase(Day day, long positionId, String symbol, String instrumentKey, double trigger, Map<String, Object> why,
                      Instant now) {
        List<String> lines = flatten(day.account, day.date, this::markOrEntry, "STOP_GAPPED", positionId, null, why);
        boolean closed = Integer.valueOf(1).equals(jdbc.queryForObject("select count(*) from exec.position where id = ? "
                + "and status = 'CLOSED'", Integer.class, positionId));
        if (closed) {
            gapped.remove(positionId);
        } else {
            gapped.put(positionId, new Gap(day.account.id(), symbol, instrumentKey, trigger, now));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("position", positionId);
        detail.put("symbol", symbol);
        detail.putAll(why);
        detail.put("result", lines);
        detail.put("closed", closed);
        kills.audit(day.account, "execution", "STOP_GAPPED", detail);
        log.warn("account {} ({}): stop of {} gapped {}: {}", day.account.id(), day.account.displayName(), symbol, why,
                lines);
        return closed ? 1 : 0;
    }

    /**
     * Every open position of the account has its broker stop (after a restart, a takeover or a login): stops are
     * re-armed where missing, sales by stops booked. Returns -1 when the session turned out to be lost, else how many
     * open positions have no confirmed stop (review 8 Nov 2026: the check is repeated each turn until none).
     */
    private int ensureProtected(Day day) {
        int unarmed = 0;
        for (Map<String, Object> pos : jdbc.queryForList("select id, symbol from exec.position where broker_account_id = ? "
                + "and status = 'OPEN' and quantity_open > 0 order by id", day.account.id())) {
            long id = ((Number) pos.get("id")).longValue();
            Instant retryAt = protectRetryAt.get(id);
            if (retryAt != null && retryAt.isAfter(Instant.now())) {
                unarmed++;                                  // its stop failed a moment ago: not every turn
                continue;
            }
            try {
                if (!protect(day, null, id, (String) pos.get("symbol"))) {
                    unarmed++;
                }
            } catch (BrokerException e) {
                if (e.kind() != BrokerException.Kind.SESSION) {
                    throw e;
                }
                loseSession(day.account, e);
                return -1;
            }
        }
        return unarmed;
    }

    private boolean hasOrders(long intentId) {
        return hasOrders(intentId, null);
    }

    /** The intent has order rows (of {@code role}, null = any). */
    private boolean hasOrders(long intentId, String role) {
        Integer n = jdbc.queryForObject("select count(*) from exec.order_execution where trade_intent_id = ? "
                + "and (?::text is null or role = ?)", Integer.class, intentId, role, role);
        return n != null && n > 0;
    }

    /**
     * {@code p} null (flatten, recovery): a stop that cannot be placed is reported, not followed by another exit. Returns
     * true when the position's stop is confirmed armed (or nothing is left to protect).
     */
    private boolean protect(Day day, Pending p, long positionId, String symbol) {
        if (p == null) {
            return protectRest(day, positionId, symbol) == RestStop.ARMED;
        }
        for (int round = 0; round < 3; round++) {
            FollowerVenue.Protection r = venue.protect(day.account, positionId, leaseEpoch);
            if (r.soldQuantity() > 0) {
                book(day, positionId, r.sold(), r.at(), "BROKER_STOP");
                continue;
            }
            if (r.isLater()) {
                // review 8 Nov 2026: a read or place that failed, a stop not yet in the book, a sell of unknown outcome:
                // not a refused stop, so no emergency sell; tried again later (ensureProtected)
                return unarmed(day, positionId, p.symbol(), r);
            }
            if (r.failure() == null) {
                return armed(positionId);
            }
            FollowerVenue.Release release = venue.release(day.account, positionId);
            if (release.retryLater()) {
                kills.engageAccount(day.account, "STOP_PLACEMENT_FAILED on " + p.symbol() + " (" + r.failure()
                        + ") and the stop's state is not confirmed: " + release.reason(), "execution");
                return unarmed(day, positionId, p.symbol(), FollowerVenue.Protection.later(release.reason()));
            }
            if (release.soldQuantity() > 0) {
                book(day, positionId, release.sold(), release.at(), "BROKER_STOP");
            }
            long open = jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, positionId);
            // review 8 Nov 2026: each emergency exit gets its own tag (the round restarted at 1 on every call, so a later
            // one met the earlier order's row and "resumed" it: nothing was sent)
            int attempt = jdbc.queryForObject("select coalesce(max(attempt_no), 0) + 1 from exec.order_execution "
                    + "where trade_intent_id = ? and role = 'EMERGENCY_EXIT'", Integer.class, p.intentId());
            FollowerVenue.Fill fill = open <= 0 ? null
                    : order(day.account, p, "EMERGENCY_EXIT", "SELL", open, sellPrice(p.price()), attempt);
            if (fill != null && fill.quantity() > 0) {
                book(day, positionId, fill.parts(), fill.at(), "STOP_PLACEMENT_FAILED");
            }
            long left = open - (fill == null ? 0 : fill.quantity());
            kills.engageAccount(day.account, "STOP_PLACEMENT_FAILED on " + p.symbol() + ": " + r.failure()
                    + (left > 0 ? "; " + left + " still held" : "; exited"), "execution");
            if (left > 0) {
                protectRetryAt.put(positionId, Instant.now().plus(PROTECT_RETRY_AFTER));
                protectionChecked.remove(day.account.id() + ":" + day.date);     // tried again (ensureProtected)
            }
            return left <= 0;
        }
        kills.engageAccount(day.account, "the stop of " + p.symbol() + " kept selling while being re-armed", "execution");
        protectionChecked.remove(day.account.id() + ":" + day.date);
        return false;
    }

    /**
     * What a flatten or recovery left the position's stop as (user 25 Nov 2026: a partial exit said "NOT placed yet" for
     * a stop that was placed and only not yet in Kite's order book on the read right after placing it).
     */
    enum RestStop { ARMED, PLACED_UNSEEN, NOT_CONFIRMED, FAILED }

    /** {@link #protect} for a flatten or recovery ({@code p} null), saying what the stop was left as. */
    private RestStop protectRest(Day day, long positionId, String symbol) {
        FollowerVenue.Protection r = venue.protect(day.account, positionId, leaseEpoch);
        if (r.soldQuantity() > 0) {
            book(day, positionId, r.sold(), r.at(), "BROKER_STOP");
            protectionChecked.remove(day.account.id() + ":" + day.date);   // the rest is protected next turn
            return RestStop.NOT_CONFIRMED;
        }
        if (r.isLater()) {
            unarmed(day, positionId, symbol, r);
            return r.later() == FollowerVenue.Protection.Later.PLACED_UNSEEN ? RestStop.PLACED_UNSEEN
                    : RestStop.NOT_CONFIRMED;
        }
        if (r.failure() != null) {
            protectRetryAt.put(positionId, Instant.now().plus(PROTECT_RETRY_AFTER));
            kills.engageAccount(day.account, "flatten left " + symbol + " without a broker stop: " + r.failure(),
                    "flatten");
            return RestStop.FAILED;
        }
        armed(positionId);
        return RestStop.ARMED;
    }

    /**
     * How a partial exit's line describes the rest's stop: nothing on a simulated venue; FAILED engages the kill switch,
     * so only that one says entries wait (user 25 Nov 2026).
     */
    static String restStopNote(boolean broker, RestStop stop) {
        if (!broker) {
            return "";
        }
        return switch (stop) {
            case ARMED -> " with a new broker stop";
            case PLACED_UNSEEN -> " with a new broker stop (placed; confirmed in the broker's book on the next check)";
            case NOT_CONFIRMED -> ", their broker stop not confirmed yet (checked again next turn)";
            case FAILED -> ", their broker stop NOT placed yet (retried; the account takes no new entries until it is)";
        };
    }

    /** The position's stop is confirmed: its not-armed count is cleared. */
    private boolean armed(long positionId) {
        unarmedTries.remove(positionId);
        protectRetryAt.remove(positionId);
        return true;
    }

    /**
     * Review 8 Nov 2026: the position's stop is not confirmed armed: checked again by ensureProtected, next turn or, when
     * a place failed or the broker holds less than our book, after {@link #PROTECT_BACK_OFF} (no order row every turn).
     * After {@link #UNARMED_KILL_AFTER} such tries in a row the account's entries stop (an alert); the broker holding less
     * does not count (reconciliation books the hand sale or engages the kill switch). Returns false.
     */
    private boolean unarmed(Day day, long positionId, String symbol, FollowerVenue.Protection r) {
        protectionChecked.remove(day.account.id() + ":" + day.date);
        if (r.later() != FollowerVenue.Protection.Later.NEXT_TURN
                && r.later() != FollowerVenue.Protection.Later.PLACED_UNSEEN) {
            protectRetryAt.put(positionId, Instant.now().plus(protectBackOff));
        }
        if (r.later() == FollowerVenue.Protection.Later.BROKER_HOLDS_LESS) {
            return false;
        }
        int tries = unarmedTries.merge(positionId, 1, Integer::sum);
        if (tries == UNARMED_KILL_AFTER) {
            kills.engageAccount(day.account, "STOP_NOT_ARMED: " + symbol + " has no confirmed broker stop after " + tries
                    + " tries (" + r.failure() + ")", "execution");
        }
        return false;
    }

    /**
     * Review 8 Nov 2026: fills of orders whose end was not known when their turn ended ({@link FollowerVenue#lateFills}):
     * an entry's becomes (or adds to) the position of its intent, which gets its broker stop at once; an exit's or
     * emergency exit's is booked as a sale of the open position of its contract (its stop is re-sized next turn). Each is
     * audited LATE_FILL (an alert); the kill switch the unknown order engaged stays until the user releases it.
     */
    private void adoptLateFills(Day day) {
        for (FollowerVenue.LateFill f : venue.lateFills(day.account)) {
            FollowerVenue.Fill fill = FollowerVenue.Fill.of(List.of(new FollowerVenue.Part(f.quantity(), f.price())),
                    f.at(), "FILLED", null);
            Long positionId = null;
            if (f.role().equals("ENTRY")) {
                Pending p = query(PENDING + "where i.id = ?", f.intentId()).getFirst();
                List<Map<String, Object>> held = jdbc.queryForList("select id, quantity_open, average_entry from exec.position "
                        + "where broker_account_id = ? and status = 'OPEN' and (entry_trade_intent_id = ? or (? = 'ADD' "
                        + "and strategy_id = ? and underlying = ? and instrument_token = ?)) order by id desc limit 1",
                        day.account.id(), f.intentId(), p.action(), p.strategyId(), p.underlying(), p.token());
                if (held.isEmpty()) {
                    positionId = insertPosition(day, p, p.side(), fill, Double.NaN);
                } else {
                    positionId = ((Number) held.getFirst().get("id")).longValue();
                    addToPosition(day, p, positionId, ((Number) held.getFirst().get("quantity_open")).longValue(),
                            ((Number) held.getFirst().get("average_entry")).doubleValue(), fill);
                }
                jdbc.update("update exec.trade_intent set state = 'EXECUTED', quantity = coalesce(quantity, 0) + ?, "
                        + "reject_code = 'LATE_FILL', reject_reason = ?, updated_at = now() where id = ?", f.quantity(),
                        f.tag() + " filled " + f.quantity() + " after its turn ended", f.intentId());
                protect(day, p, positionId);
            } else {
                List<Long> ids = jdbc.queryForList("select p.id from exec.position p join exec.trade_intent i on i.id = ? "
                        + "where p.broker_account_id = ? and p.status = 'OPEN' and (p.entry_trade_intent_id = i.id "
                        + "or p.instrument_token = i.instrument_token) order by (p.entry_trade_intent_id = i.id) desc, p.id "
                        + "limit 1", Long.class, f.intentId(), day.account.id());
                if (ids.isEmpty()) {
                    kills.engageAccount(day.account, "LATE_FILL: sell " + f.tag() + " filled " + f.quantity()
                            + " with no open position of its contract", "execution");
                } else {
                    positionId = ids.getFirst();
                    book(day, positionId, f.quantity(), f.price(), f.at(), "LATE_" + f.role());
                    protectionChecked.remove(day.account.id() + ":" + day.date);   // the stop re-sized (ensureProtected)
                }
            }
            kills.audit(day.account, "execution", "LATE_FILL", Map.of("tag", f.tag(), "role", f.role(), "quantity",
                    f.quantity(), "price", Math.round(f.price() * 100) / 100.0, "position",
                    positionId == null ? "none" : positionId));
        }
    }

    private FollowerVenue.Fill order(BrokerAccount account, Pending p, String role, String side, long quantity, double price,
                                     int attempt) {
        // v19 (23 Nov 2026): a simulated entry fills as a marketable limit would have on our captured book, not at the
        // signal's price always. A first attempt of a single-leg entry or add only: a retried add is priced at its retry's
        // ask already, and a straddle's two legs fill together or not at all (one leg alone would be a different trade)
        if (risk.paperFill() != null && !venue.broker() && role.equals("ENTRY") && attempt == 1 && p.legGroup() == null
                && p.token() > 0) {
            CapturedEntryFill.Outcome book = new CapturedEntryFill(jdbc.getDataSource(), clock)
                    .fill(p.token(), p.at(), risk.orders(), risk.paperFill().latencyMs(), entryChase(p, role));
            if (book.filled()) {
                price = book.price();
            } else if (book.kind() == CapturedEntryFill.Outcome.Kind.NOT_FILLED) {
                jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, "
                        + "role, client_tag, attempt_no, order_side, order_type, quantity_requested, quantity_filled, "
                        + "limit_price, status, raw_status, raw_error, lease_epoch) values (?, ?, ?, ?, ?, ?, ?, ?, 'LIMIT', "
                        + "?, 0, ?, 'CANCELLED', ?, ?, ?)", account.tenantId(), p.intentId(), account.id(),
                        account.brokerType().name(), role, spec(account, p, role, side, quantity, price, attempt).tag(),
                        attempt, side, quantity, book.limit(), p.mode().equals("DRY_RUN") ? "DRY_RUN_SIMULATED"
                                : "PAPER_SIMULATED", book.reason(), leaseEpoch);
                return FollowerVenue.Fill.none("NOT_FILLED", book.reason(), p.at());
            }
        }
        return venue.execute(spec(account, p, role, side, quantity, price, attempt));
    }

    private FollowerVenue.OrderSpec spec(BrokerAccount account, Pending p, String role, String side, long quantity,
                                         double price, int attempt) {
        return new FollowerVenue.OrderSpec(account, p.intentId(), p.mode(), role, side, p.underlying(), p.token(),
                p.instrumentKey(), p.symbol(), p.lotSize(), quantity, price, p.at(), attempt, leaseEpoch, entryChase(p, role));
    }

    /** A chart line's entry follows the option (ChartLines#ENTRY_CHASE, user 29 Nov 2026); every other order keeps its limit. */
    private static FollowerVenue.EntryChase entryChase(Pending p, String role) {
        return "ENTRY".equals(role) && ChartLineStore.STRATEGY.equals(p.strategyId()) && p.legGroup() == null
                ? ChartLines.ENTRY_CHASE : null;
    }

    /** An order that filled nothing: refused (its code), or unknown at the broker (the account must be reconciled). */
    private String notFilled(Day day, Pending p, FollowerVenue.Fill fill) {
        if (fill.unknown()) {
            kills.engageAccount(day.account, "ORDER_UNKNOWN for intent " + p.intentId() + ": " + fill.reason(), "execution");
            jdbc.update("update exec.trade_intent set state = 'RECONCILIATION_REQUIRED', reject_code = ?, reject_reason = ?, "
                    + "updated_at = now() where id = ?", fill.code(), fill.reason(), p.intentId());
            return "RECONCILIATION_" + fill.code();
        }
        return reject(p, fill.code(), fill.reason());
    }

    /**
     * Flatten (live plan section 4, "Flatten all live"): every open position of the account is exited now, its broker
     * stop taken off first (what the stop already sold is booked, never sold twice). {@code price} gives the simulated
     * exit price of a position (a broker venue prices from the broker). The caller engages the kill switch first.
     * Returns one line per position.
     */
    public List<String> flatten(BrokerAccount account, LocalDate date, java.util.function.ToDoubleFunction<Map<String, Object>> price,
                                String reason) {
        return flatten(account, date, price, reason, null);
    }

    /**
     * Flatten, or with {@code onlyPosition} exit that one open position the same way (the trader's per-position Exit,
     * 7 Nov 2026): stop off first, then sold now; audited FLATTEN, or POSITION_EXIT for one position.
     */
    public List<String> flatten(BrokerAccount account, LocalDate date, java.util.function.ToDoubleFunction<Map<String, Object>> price,
                                String reason, Long onlyPosition) {
        return flatten(account, date, price, reason, onlyPosition, null);
    }

    /**
     * {@code quantity} (17 Nov 2026, the trader's partial Exit): with {@code onlyPosition}, sell this many of it (whole lots,
     * at most what is open); the rest stays open and its broker stop is placed again for it. Null: all of it.
     */
    public List<String> flatten(BrokerAccount account, LocalDate date, java.util.function.ToDoubleFunction<Map<String, Object>> price,
                                String reason, Long onlyPosition, Long quantity) {
        return flatten(account, date, pos -> new ExitPrice(price.applyAsDouble(pos), "given", null), reason, onlyPosition,
                quantity, Map.of());
    }

    /**
     * A simulated exit's price and where it came from ({@code source}: bid, stale-bid, signal, entry, mark, given; {@code
     * note}: what the line and the audit say of it, e.g. "last bid 14 min old"), recorded in the
     * audit detail (admin exit desk, user 20 Nov 2026: an automated exit keeps its price and says where it came from).
     * {@code refusal} non-null: a simulated venue sells nothing and says why (a person's paper exit without a fresh
     * quote is refused, never booked at the entry price); a broker venue prices from the broker and ignores it.
     */
    public record ExitPrice(double price, String source, String refusal, String note) {
        public ExitPrice(double price, String source, String refusal) {
            this(price, source, refusal, null);
        }
    }

    /**
     * Why this account's venue must not exit a position entered in {@code mode} (review 25 Nov 2026), or null. The exit
     * goes by the account's route now, the position's book by its entry: a PAPER or DRY_RUN entry on a venue that is a
     * LIVE broker would be a real sell order (possibly of the holder's own contracts); a LIVE entry on a venue that is not
     * would close our record while the real position stays at the broker. Every mode change (the LIVE switch, the daily
     * switch, a broker app or eligibility change) requires the account to hold no position, so this is the backstop.
     */
    String routeMismatch(String mode) {
        boolean liveEntry = "LIVE".equals(mode);
        if (liveEntry == venue.live()) {
            return null;
        }
        return liveEntry
                ? "it was entered LIVE but this account's orders no longer go to its LIVE broker: the real position is "
                        + "at the broker and is not sold here; sell it in the broker app, then book that exit by hand"
                : "it was entered " + mode + " but this account trades LIVE now: its exit would be a real order at the "
                        + "broker; nothing was sent: book its exit by hand (no order)";
    }

    /**
     * As above, priced by {@code price}, with {@code audit} added to the audit row's detail (who asked, whether it was
     * the platform admin, their reason and the member's consent; admin exit desk, user 20 Nov 2026).
     */
    public List<String> flatten(BrokerAccount account, LocalDate date,
                                java.util.function.Function<Map<String, Object>, ExitPrice> price, String reason,
                                Long onlyPosition, Long quantity, Map<String, ?> audit) {
        if (quantity != null && (onlyPosition == null || quantity <= 0)) {
            throw new IllegalArgumentException("a quantity needs one position and must be above 0");
        }
        Day day = new Day(account, date);
        List<String> lines = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        Map<String, Object> tries = new LinkedHashMap<>();
        for (Map<String, Object> listed : jdbc.queryForList(FLATTEN_POSITIONS + "and (?::bigint is null or p.id = ?) "
                + "order by p.id", account.id(), onlyPosition, onlyPosition)) {
            long positionId = ((Number) listed.get("id")).longValue();
            // user 7 Dec 2026: an exit runs beside the account's turn; it holds the position while it sells it, and waits
            // (positionWait) for a step that is selling or re-stopping it now, then reads it again
            if (!PositionLocks.lock(positionId, positionWait)) {
                String symbol = (String) listed.get("symbol");
                lines.add(symbol + ": NOT flattened, another step is selling or re-stopping it right now; exit again "
                        + "once that ends");
                sources.add(symbol + ": busy");
                continue;
            }
            try {
                List<Map<String, Object>> now = jdbc.queryForList(FLATTEN_POSITIONS + "and p.id = ?", account.id(),
                        positionId);
                if (!now.isEmpty()) {          // else closed while it waited (another exit, its strategy, its stop)
                    flattenOne(day, account, now.getFirst(), price, reason, quantity, lines, sources, tries);
                }
            } finally {
                PositionLocks.unlock(positionId);
            }
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("reason", reason);
        detail.put("positions", lines);
        if (quantity != null) {
            detail.put("quantity", quantity);
        }
        if (!sources.isEmpty()) {
            detail.put("price_source", sources);
        }
        if (!tries.isEmpty()) {
            detail.put("tries", tries);
        }
        audit.forEach((k, v) -> detail.putIfAbsent(k, v));
        kills.audit(account, "flatten", onlyPosition == null ? "FLATTEN" : "POSITION_EXIT", detail);
        return lines;
    }

    /** The open positions {@link #flatten} sells, with what it needs of each (the caller adds its filter and order). */
    private static final String FLATTEN_POSITIONS = "select p.id, p.entry_trade_intent_id, p.strategy_id, p.underlying, "
            + "p.option_side, p.instrument_token, p.instrument_key, p.symbol, p.quantity_open, p.average_entry, p.opened_at, "
            + "d.lot_size, i.execution_mode from exec.position p join exec.trade_intent i on i.id = p.entry_trade_intent_id "
            + "join exec.trade_batch b on b.id = i.trade_batch_id join exec.signal_decision d on d.id = b.signal_decision_id "
            + "where p.broker_account_id = ? and p.status = 'OPEN' ";

    /**
     * A sale an exit tries again within {@link #exitRetryFor} (user 7 Dec 2026, "no exception to this"): nothing reached
     * the broker (NOT_SENT: the LIVE guard's book read timed out; NO_QUOTE), or what was sent did not fill all of it (the
     * chase ran out). An order of unknown outcome is never tried again (a second sell could be a short), nor a refusal by
     * the broker or the guard's own rule.
     */
    static final Set<String> EXIT_RETRY_CODES = Set.of("NOT_SENT", "NO_QUOTE", "NOT_FILLED", "EXIT_NOT_FILLED", "PARTIAL");

    /** The waits between an exit's tries: 0.25 s, 0.5 s, 1 s, then 2 s. */
    static long exitBackOffMs(int tries) {
        return Math.min(2_000L, 250L << Math.min(Math.max(0, tries - 1), 3));
    }

    /**
     * One position of {@link #flatten}, its lock held: the stop off first, then sold now; a sale that did not reach the
     * broker, or did not fill, is tried again within {@link #exitRetryFor} (the stop stays off meanwhile, as the position is
     * being sold); what is still open at the end gets its broker stop back.
     */
    private void flattenOne(Day day, BrokerAccount account, Map<String, Object> pos,
                            java.util.function.Function<Map<String, Object>, ExitPrice> price, String reason, Long quantity,
                            List<String> lines, List<String> sources, Map<String, Object> triesBySymbol) {
        long positionId = ((Number) pos.get("id")).longValue();
        String symbol = (String) pos.get("symbol");
        String why = routeMismatch((String) pos.get("execution_mode"));
        if (why != null) {
            // nothing sent, its stop untouched: the exit would not reach the book the position is in
            lines.add(symbol + ": NOT exited, " + why);
            sources.add(symbol + ": refused (route)");
            log.error("account {} ({}): position {} not exited: {}", account.id(), account.displayName(), positionId, why);
            return;
        }
        ExitPrice priced;
        if (venue.broker()) {
            // second review 20 Nov 2026: a broker prices the sale from its own quote; the estimate only stands in for a
            // DRY_RUN replay's missing quote, so an estimate that fails or has no price never stops a real exit (the
            // entry price stands in, as before this change)
            // user 6 Dec 2026 (exits still slow on 4 Dec): a LIVE broker never uses the estimate, and reading it is a
            // stored-bid query on md.option_tick by token (no token index) before every sale; it is skipped there
            try {
                priced = venue.live() ? null : price.apply(pos);
            } catch (RuntimeException e) {
                log.warn("account {}: exit estimate of {} not read ({}): the broker prices it", account.id(), symbol,
                        e.getMessage());
                priced = null;
            }
            if (priced == null || priced.refusal() != null || !(priced.price() > 0)) {
                priced = new ExitPrice(((Number) pos.get("average_entry")).doubleValue(), "entry", null);
            }
        } else {
            priced = price.apply(pos);
        }
        if (!venue.broker() && priced.refusal() != null) {
            // admin exit desk, user 20 Nov 2026: a person's paper exit without a fresh quote is refused (it used to be
            // booked at the entry price, a fake zero P&L); nothing is sold, the position stays open
            lines.add(symbol + ": NOT exited, " + priced.refusal());
            sources.add(symbol + ": refused (" + priced.source() + ")");
            return;
        }
        sources.add(symbol + ": " + (venue.broker() ? "broker" : priced.source()
                + (priced.note() == null ? "" : " (" + priced.note() + ")")));
        // a simulated sale not at a fresh bid says what it was priced at (review 20 Nov 2026: "last bid 14 min old")
        String priceNote = venue.broker() || priced.note() == null ? "" : " (" + priced.note() + ")";
        int lotSize = ((Number) pos.get("lot_size")).intValue();
        if (quantity != null && (lotSize <= 0 || quantity % lotSize != 0)) {
            throw new IllegalArgumentException(quantity + " is not a whole number of lots of " + lotSize);
        }
        long token = ((Number) pos.get("instrument_token")).longValue();
        String key = InstrumentKeys.normalize((String) pos.get("instrument_key"), token);
        long intent = ((Number) pos.get("entry_trade_intent_id")).longValue();
        long deadline = System.nanoTime() + exitRetryFor.toNanos();
        int tries = 0;
        boolean released = false;                    // the stop is off (or there was none): what stays open needs it back
        long firstOpen = -1, asked = -1, sold = 0;
        double soldValue = 0;
        FollowerVenue.Fill last = null;
        String stopped = null;                       // why the tries ended before a sale was tried (or tried again)
        while (true) {
            tries++;
            String unresolved = venue.unresolvedSell(account, positionId, null);
            if (unresolved != null) {
                // review 8 Nov 2026: an earlier sell of the contract may have sold it already: its stop stays, nothing sold
                stopped = "NOT flattened, sell " + unresolved + " has an unknown outcome (looked at each turn)";
                break;
            }
            long open = jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, positionId);
            if (open <= 0) {
                break;
            }
            Long brokerHolds = venue.brokerHolds(account, key);
            if (brokerHolds != null && brokerHolds < open) {
                // review 8 Nov 2026: sold by hand in Kite: the guard would refuse the sell; the stop stays as it is
                stopped = "NOT flattened, the broker holds " + brokerHolds + " of our " + open
                        + " (sold by hand? reconciliation books it)";
                break;
            }
            FollowerVenue.Release release = venue.release(account, positionId);
            if (release.retryLater()) {
                if (tryAgain(deadline, tries)) {
                    continue;
                }
                stopped = "NOT flattened, " + release.reason();
                break;
            }
            released = true;
            if (release.soldQuantity() > 0) {
                book(day, positionId, release.sold(), release.at(), "BROKER_STOP");
            }
            open = jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, positionId);
            if (open <= 0) {
                if (sold == 0) {
                    stopped = "the broker stop had sold it";
                }
                break;
            }
            if (firstOpen < 0) {
                firstOpen = open;
                asked = quantity == null ? open : Math.min(open, quantity);
            }
            long sell = Math.min(open, asked - sold);
            if (sell <= 0) {
                break;
            }
            int attempt = jdbc.queryForObject("select coalesce(max(attempt_no), 0) + 1 from exec.order_execution "
                    + "where trade_intent_id = ? and role = 'EMERGENCY_EXIT'", Integer.class, intent);
            FollowerVenue.Fill fill = venue.execute(new FollowerVenue.OrderSpec(account, intent,
                    (String) pos.get("execution_mode"), "EMERGENCY_EXIT", "SELL", (String) pos.get("underlying"), token,
                    key, symbol, lotSize, sell, priced.price(), java.time.Instant.now(), attempt, leaseEpoch));
            last = fill;
            if (fill.quantity() > 0) {
                book(day, positionId, fill.parts(), fill.at(), reason);
                sold += fill.quantity();
                soldValue += fill.price() * fill.quantity();
            }
            if (sold >= asked || fill.unknown() || !EXIT_RETRY_CODES.contains(fill.code()) || !tryAgain(deadline, tries)) {
                break;
            }
        }
        if (tries > 1) {
            triesBySymbol.put(symbol, tries);
        }
        String tried = tries > 1 ? " (" + tries + " tries)" : "";
        long left = jdbc.queryForObject("select case when status = 'OPEN' then quantity_open else 0 end from exec.position "
                + "where id = ?", Long.class, positionId);
        if (last == null) {
            // nothing was sent: the stop untouched, or taken off and (below) put back on
            String rest = left > 0 && released ? restStopNote(venue.broker(), protectRest(day, positionId, symbol)) : "";
            if (stopped != null) {
                lines.add(symbol + ": " + stopped + (left > 0 && released ? rest : "") + tried);
            }
            return;
        }
        double average = sold > 0 ? soldValue / sold : 0;
        if (left > 0) {
            // review 17 Nov 2026: say whether the rest really has its stop again (protect may fail: the account is then
            // stopped with "flatten left ... without a broker stop" and the stop is retried); user 25 Nov 2026: a stop
            // placed but not yet in the broker's book on the read right after is said as placed
            String rest = restStopNote(venue.broker(), protectRest(day, positionId, symbol));
            lines.add(sold == asked && asked < firstOpen
                    ? symbol + ": " + sold + " of " + firstOpen + " sold at " + String.format(java.util.Locale.ROOT, "%.2f",
                            average) + priceNote + "; " + left + " stay open" + rest + tried
                    : symbol + ": " + sold + " of " + asked + " sold (" + last.code() + " " + last.reason() + "); " + left
                            + " stay open" + rest + (stopped == null ? "" : "; then " + stopped) + tried);
        } else {
            lines.add(symbol + ": " + sold + " sold at " + String.format(java.util.Locale.ROOT, "%.2f", average) + priceNote
                    + tried);
        }
    }

    /** Whether an exit tries again before {@code deadline} (System.nanoTime), after its back-off pause. */
    private boolean tryAgain(long deadline, int tries) {
        long pause = exitBackOffMs(tries);
        if (System.nanoTime() + pause * 1_000_000L >= deadline || !stillLeased.getAsBoolean()) {
            return false;
        }
        exitPause.accept(pause);
        return !Thread.currentThread().isInterrupted() && stillLeased.getAsBoolean();
    }

    /** A child order whose end is not known (a cancel not confirmed): what filled is booked, the account reconciled. */
    private void reconcileIfUnknown(Day day, Pending p, FollowerVenue.Fill fill) {
        if (fill.unknown()) {
            kills.engageAccount(day.account, "ORDER_UNKNOWN for intent " + p.intentId() + " (" + fill.quantity()
                    + " booked): " + fill.reason(), "execution");
        }
    }

    private String fail(Pending p, String code, String reason) {
        jdbc.update("update exec.trade_intent set state = 'FAILED', reject_code = ?, reject_reason = ?, updated_at = now() "
                + "where id = ?", code, reason, p.intentId());
        return "FAILED_" + code;
    }

    /** True when the account's broker session is known to be invalid (set by {@link #loseSession}, cleared at login). */
    private boolean sessionLost(BrokerAccount account) {
        String status = jdbc.queryForObject("select connection_status from acct.broker_account where id = ?", String.class,
                account.id());
        return "TOKEN_EXPIRED".equals(status) || "TOKEN_REJECTED".equals(status) || "DISCONNECTED".equals(status);
    }

    private void loseSession(BrokerAccount account, BrokerException e) {
        protectionChecked.removeIf(k -> k.startsWith(account.id() + ":"));   // stops are verified again after the login
        if (e.isNoMarketData()) {
            // 23 Nov 2026: the login is valid, the app may not read prices: the session is left as it is (a new login
            // changes nothing) and the day goes back to PAPER, said as what it is
            kills.noMarketData(account, "execution", Map.of("message", String.valueOf(e.getMessage())));
            tradingDay.noMarketData(account, "execution");
            return;
        }
        kills.loseSession(account, "execution", Map.of("message", String.valueOf(e.getMessage())));
        tradingDay.sessionLost(account, "execution");      // a DAILY_SWITCH workspace's LIVE day goes back to PAPER
    }

    /** The refusal code of an entry its account's broker could not take (no session, or no market data). */
    private static String brokerCode(BrokerException e) {
        return e != null && e.isNoMarketData() ? "NO_MARKET_DATA" : "BROKER_SESSION";
    }

    /**
     * 23 Nov 2026: an ENTER refused on a real account because its broker cannot take it (a lost session, no market data)
     * with nothing sent is refused there and, when its DAILY_SWITCH workspace's entry target is now that account's paper
     * twin (the LIVE day went back to PAPER), made again for the twin, so the paper record keeps the trade. Before, only
     * the later entries went to the twin: on 23 Nov the entry that found the failure (etr 12:06, +63 % by 15:15) was lost
     * to both, and its adds were skipped for want of a position. Returns the refused intent's outcome.
     */
    private String refuseToTwin(BrokerAccount account, Pending p, String code, String reason) {
        String outcome = reject(p, code, reason);
        // review 23 Nov 2026: never a straddle leg (the twin would hold one leg of it), and never late: past the LIVE
        // entry age the twin would buy at the signal's old price, which the fan-out refuses too (17 Nov 2026)
        if (!p.action().equals("ENTER") || p.legGroup() != null
                || account.brokerType() == com.autotrade.account.BrokerType.PAPER
                || java.time.Duration.between(p.at(), clock.instant()).compareTo(LIVE_ENTRY_MAX_AGE) > 0
                || !tradingDay.dailySwitch(account.tenantId())) {
            return outcome;
        }
        Long twin = tradingDay.paperTwin(account.id());
        if (twin == null || !twin.equals(tradingDay.entryTargetNow(account.tenantId()))) {
            return outcome;                                    // still LIVE on it, or the day moved elsewhere: no copy
        }
        int made = jdbc.update("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, broker_type, "
                + "execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, symbol, state, "
                + "idempotency_key) select i.tenant_id, i.trade_batch_id, t.id, t.broker_type, "
                + "coalesce(s.mode_override, t.trade_mode), i.strategy_id, i.priority, i.underlying, i.action, i.option_side, "
                + "i.instrument_token, i.symbol, 'CREATED', d.idempotency_key || ':' || t.id "
                + "from exec.trade_intent i join exec.trade_batch b on b.id = i.trade_batch_id "
                + "join exec.signal_decision d on d.id = b.signal_decision_id "
                + "join acct.broker_account t on t.id = ? and t.enabled and t.tenant_id = i.tenant_id "
                + "join acct.strategy_subscription s on s.copy_group_id = d.copy_group_id and s.broker_account_id = t.id "
                + "and s.strategy_id = i.strategy_id and s.enabled "
                + "where i.id = ? on conflict (tenant_id, broker_account_id, idempotency_key) do nothing", twin,
                p.intentId());
        if (made > 0) {
            kills.audit(account, "execution", "ENTRY_TO_PAPER_TWIN", Map.of("intent", p.intentId(), "twin", twin,
                    "strategy", String.valueOf(p.strategyId()), "symbol", String.valueOf(p.symbol()), "why", code));
        }
        return outcome;
    }

    /** An intent about a position already held (EXIT, RESTOP): it waits for a login, never refused to a paper twin. */
    private static boolean holdsOnly(Pending p) {
        return p.action().equals("EXIT") || p.action().equals("RESTOP");
    }

    /**
     * RESTOP (V59, chart-line plan 2026-11-28 section 5): the signal moved a held position's stop; the position's
     * stop_pct becomes the decision's (of this account's own entry price) and its resting broker stop follows it
     * ({@link FollowerVenue#protect}: the broker's modify where it can, else cancel and place again). Holding nothing:
     * skipped. A position the decision's stop would already have sold is left to its stop and the exits.
     * <p>
     * User 10 Dec 2026 (firefighting audit, fix 1: "a stop is never widened"): a RESTOP only tightens. A stop % above the
     * one resting, or an index stop farther from the index, is refused and the old stop kept ({@code STOP_WIDER}). The one
     * exception is a LIVE chart line, whose owner can move its stop away from the entry only by confirming LIVE again
     * (ChartLineController, D2): that is the owner's explicit decision, and a looser stop it sets is written to the
     * audit ({@code STOP_LOOSENED_BY_OWNER}).
     */
    private String restop(Day day, Pending p) {
        Map<String, Object> pos = openPosition(day.account.id(), p.strategyId(), p.underlying(), null);
        if (pos == null) {
            return skip(p, "NOT_HELD", "no open " + p.strategyId() + " position on " + p.underlying());
        }
        if (!(p.stopPct() > 0 && p.stopPct() < 100)) {
            return reject(p, "BAD_STOP", "RESTOP needs a stop_pct between 0 and 100, not " + p.stopPct());
        }
        long token = ((Number) pos.get("instrument_token")).longValue();
        if (token != p.token()) {
            // review 28 Nov 2026: never re-price another contract's stop (a position left from an earlier line)
            return skip(p, "CONTRACT_MISMATCH", "the open " + p.strategyId() + " position is " + pos.get("symbol")
                    + ", the RESTOP is for " + p.symbol());
        }
        long positionId = ((Number) pos.get("id")).longValue();
        boolean ownerMayLoosen = ownerConfirmedLine(p);
        double resting = restingStopPct(pos.get("stop_pct"));
        if (!ownerMayLoosen && looser(p.stopPct(), resting)) {
            return skip(p, "STOP_WIDER", String.format(java.util.Locale.ROOT, "a stop is never widened: %.2f %% asked, "
                    + "%.2f %% rests; the old stop (and index stop) kept", p.stopPct(), resting));
        }
        lineStop(day, p, positionId, (String) pos.get("option_side"), !ownerMayLoosen);   // V60: the index stop moves first
        double average = ((Number) pos.get("average_entry")).doubleValue();
        double moved = p.stopPct();
        FollowerRisk.Pool pool = risk.pool();
        if (pool != null && pool.fitsStop() && pool.applies(day.equity)) {
            // v28 (review 6 Dec 2026: the open positions never past the day's loss limit): a moved stop is never looser
            // than the day's loss room allows; this position's own stop risk is in the room it may use
            long held = ((Number) pos.get("quantity_open")).longValue();
            Object was = pos.get("stop_pct");
            double room = stopRiskRoom(day) + held * average * stopLossShare(was == null ? Double.NaN
                    : ((Number) was).doubleValue());
            double fitted = fitStopToRoom(held, average, moved, risk.orders().stopLimitOffsetPct(), risk.orders().tick(),
                    room, limit -> charge(day.date, p.underlying(), Side.SELL, limit, held));
            if (fitted < moved) {
                log.info("account {} ({}): {} {} RESTOP {} % held to {} % by the day's loss room {}", day.account.id(),
                        day.account.displayName(), p.strategyId(), p.symbol(), moved, fitted, Math.round(room));
                moved = fitted;
            }
        }
        double trigger = average * (1 - moved / 100);
        double bid;
        try {
            bid = mark(day.account, pos);
        } catch (RuntimeException e) {
            bid = Double.NaN;
        }
        if (bid > 0 && trigger >= bid) {
            // review 28 Nov 2026: a stop at or above the bid is refused by the broker (or sells at once); the old stop is
            // kept, and the line's own exits (the signal's EXIT, the index stop) sell the position
            return skip(p, "STOP_ABOVE_BID", String.format(java.util.Locale.ROOT, "the moved stop %.2f is at or above "
                    + "the bid %.2f: the old stop is kept", trigger, bid));
        }
        Object oldPct = pos.get("stop_pct");
        if (looser(moved, resting)) {                                 // only a LIVE line's owner gets here (above)
            log.warn("account {} ({}): {} {} stop LOOSENED {} % -> {} % by the LIVE line's owner (re-confirmed LIVE)",
                    day.account.id(), day.account.displayName(), p.strategyId(), p.symbol(), resting, moved);
            kills.audit(day.account, "execution", "STOP_LOOSENED_BY_OWNER", Map.of("position", positionId, "symbol",
                    p.symbol(), "strategy", p.strategyId(), "from_pct", resting, "to_pct", moved, "chart_line_id",
                    Double.isNaN(p.chartLineId()) ? "none" : (Object) (long) p.chartLineId()));
        }
        jdbc.update("update exec.position set stop_pct = ? where id = ?", moved, positionId);
        String outcome = restopProtect(day, p, positionId, oldPct);
        log.info("account {} ({}): {} {} stop moved to {} % below entry (RESTOP): {}", day.account.id(),
                day.account.displayName(), p.strategyId(), p.symbol(), moved, outcome);
        if (outcome != null) {
            return reject(p, "RESTOP_FAILED", outcome);
        }
        long open = jdbc.queryForObject("select quantity_open from exec.position where id = ?", Long.class, positionId);
        return open > 0 ? done(p, open) : skip(p, "SOLD", "the position was sold while its stop moved");
    }

    /**
     * Moves the broker stop for a RESTOP. Unlike an entry's protection, a refusal never sells the position nor stops the
     * account (review 28 Nov 2026): the position had a working stop, so the old stop_pct is put back and the stop placed
     * again at it. Only when even that fails is it an unprotected position, handled as any (protectRest). Returns null
     * when the moved stop rests, else why not.
     */
    private String restopProtect(Day day, Pending p, long positionId, Object oldPct) {
        FollowerVenue.Protection r;
        try {
            r = venue.protect(day.account, positionId, leaseEpoch);
        } catch (BrokerException e) {
            if (e.kind() == BrokerException.Kind.SESSION) {
                throw e;
            }
            r = FollowerVenue.Protection.later(e.getMessage());
        }
        if (r.soldQuantity() > 0) {
            book(day, positionId, r.sold(), r.at(), "BROKER_STOP");
            return null;
        }
        if (r.isLater()) {
            unarmed(day, positionId, p.symbol(), r);                // re-armed next turn, as any unconfirmed stop
            return null;
        }
        if (r.failure() == null) {
            armed(positionId);
            return null;
        }
        jdbc.update("update exec.position set stop_pct = ? where id = ?", oldPct, positionId);
        RestStop back = protectRest(day, positionId, p.symbol());
        return "the broker refused the moved stop (" + r.failure() + "); the old stop is "
                + (back == RestStop.ARMED ? "back" : "being restored: " + back);
    }

    private String done(Pending p, long quantity) {
        jdbc.update("update exec.trade_intent set state = 'EXECUTED', quantity = ?, attempts = attempts + 1, "
                + "reject_code = null, updated_at = now() where id = ?", quantity, p.intentId());   // a retried exit's code goes
        return "EXECUTED";
    }

    private String skip(Pending p, String code, String reason) {
        jdbc.update("update exec.trade_intent set state = 'SKIPPED', reject_code = ?, reject_reason = ?, updated_at = now() "
                + "where id = ?", code, reason, p.intentId());
        return "SKIPPED_" + code;
    }

    private String reject(Pending p, String code, String reason) {
        jdbc.update("update exec.trade_intent set state = 'REJECTED', reject_code = ?, reject_reason = ?, updated_at = now() "
                + "where id = ?", code, reason, p.intentId());
        return "REJECTED_" + code;
    }

    private double funds(BrokerAccount account, String mode) {
        return TradeMode.valueOf(mode).needsBrokerFunds() ? venue.funds(account) : Double.NaN;
    }

    private double buyPrice(double price) {
        return price * (1 + risk.adverseBps() / 10_000);
    }

    private double sellPrice(double price) {
        return price * (1 - risk.adverseBps() / 10_000);
    }

    private double charge(LocalDate day, String underlying, Side side, double price, long quantity) {
        return costs.costs(day, "SENSEX".equals(underlying) ? "BSE" : "NSE", side, price, quantity).total();
    }

    // ---------------------------------------------------------------- queries

    /** The open position of a strategy on an underlying; {@code side} narrows to one straddle leg. */
    private Map<String, Object> openPosition(long accountId, String strategyId, String underlying, String side) {
        List<Map<String, Object>> rows = jdbc.queryForList("select id, entry_trade_intent_id, quantity_open, average_entry, "
                + "sizing_scale, instrument_token, instrument_key, option_side, stop_pct, symbol from exec.position "
                + "where broker_account_id = ? and strategy_id = ? "
                + "and underlying = ? "
                + "and status = 'OPEN' and (?::text is null or option_side = ?) order by id limit 1", accountId, strategyId,
                underlying, side, side);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** The account's own daily loss limit in rupees (acct.broker_account.daily_loss_limit, V25); NaN when not set. */
    private double dailyLossLimit(long accountId) {
        java.math.BigDecimal v = jdbc.queryForObject("select daily_loss_limit from acct.broker_account where id = ?",
                java.math.BigDecimal.class, accountId);
        return v == null ? Double.NaN : v.doubleValue();
    }

    private double openPremium(long accountId) {
        Double premium = jdbc.queryForObject("select coalesce(sum(quantity_open * average_entry), 0) from exec.position "
                + "where broker_account_id = ? and status = 'OPEN'", Double.class, accountId);
        return premium == null ? 0 : premium;
    }

    private int openPositions(long accountId) {
        Integer open = jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? "
                + "and status = 'OPEN'", Integer.class, accountId);
        return open == null ? 0 : open;
    }

    /** Lots held in an underlying, each position's quantity over its contract's lot size. */
    private long lotsHeld(long accountId, String underlying) {
        Long lots = jdbc.queryForObject("select coalesce(sum(p.quantity_open / nullif(d.lot_size, 0)), 0) from exec.position p "
                + "join exec.trade_intent i on i.id = p.entry_trade_intent_id join exec.trade_batch b on b.id = i.trade_batch_id "
                + "join exec.signal_decision d on d.id = b.signal_decision_id where p.broker_account_id = ? "
                + "and p.underlying = ? and p.status = 'OPEN'", Long.class, accountId, underlying);
        return lots == null ? 0 : lots;
    }

    /** Realised net (gross minus charges) of the account's positions closed on days [from, until). */
    /** v22 (D3): the strategy's lot ceiling for a DRY_RUN or LIVE entry, null for PAPER or when the file has none. */
    private Integer strategyLotCap(Pending p) {
        return TradeMode.PAPER.name().equals(p.mode()) ? null : risk.strategyLimits().maxLotsFor(p.strategyId());
    }

    /**
     * v22 (D5): the strategy's net today on this account: its closed positions' realised net plus its open positions at
     * the bid now (as the daily loss stop marks them; a position with no bid is counted at its entry).
     */
    private double strategyNetToday(Day day, String strategyId) {
        Double closed = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and strategy_id = ? and status = 'CLOSED' "
                + "and (closed_at at time zone 'Asia/Kolkata')::date = ?", Double.class, day.account.id(), strategyId,
                Date.valueOf(day.date));
        double open = 0;
        for (Map<String, Object> pos : jdbc.queryForList("select id, instrument_token, instrument_key, symbol, "
                + "quantity_open, average_entry, charges from exec.position where broker_account_id = ? and strategy_id = ? "
                + "and status = 'OPEN' and quantity_open > 0", day.account.id(), strategyId)) {
            double bid;
            try {
                bid = mark(day.account, pos);
            } catch (RuntimeException e) {
                bid = Double.NaN;
            }
            double entry = ((Number) pos.get("average_entry")).doubleValue();
            open += ((bid > 0 ? bid : entry) - entry) * ((Number) pos.get("quantity_open")).longValue()
                    - ((Number) pos.get("charges")).doubleValue();
        }
        return (closed == null ? 0 : closed) + open;
    }

    private double realisedNet(long accountId, LocalDate from, LocalDate until) {
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and (closed_at at time zone 'Asia/Kolkata')::date >= ? "
                + "and (closed_at at time zone 'Asia/Kolkata')::date < ?", Double.class, accountId, Date.valueOf(from),
                Date.valueOf(until));
        return net == null ? 0 : net;
    }

    private static final String PENDING = "select i.id, d.copy_group_id, i.execution_mode, d.action, d.strategy_id, d.underlying, "
            + "d.option_side, d.instrument_token, d.instrument_key, d.symbol, d.lot_size, d.reference_price, d.premium_budget, "
            + "d.reference_capital, d.lots, d.leg_group, d.decided_at, d.reason, coalesce(s.size_multiplier, 1) as size_multiplier, "
            + "(d.context->>'strategy_lots')::float8 as strategy_lots, (d.context->>'intended_lots')::float8 as intended_lots, "
            + "(d.context->>'liquidity_lots')::float8 as liquidity_lots, (d.context->>'rvol_tod')::float8 as rvol_tod, "
            + "(d.context->>'call_ask')::float8 as call_ask, (d.context->>'put_ask')::float8 as put_ask, "
            + "(d.context->>'stop_pct')::float8 as stop_pct, (d.context->>'fixed_lots')::float8::int as fixed_lots, "
            + "d.context::text as context_json, coalesce((d.context->>'line_live')::float8, 0) = 1 as line_live, "
            + "(d.context->>'index_stop')::float8 as index_stop, (d.context->>'chart_line_id')::float8 as chart_line_id, "
            + "coalesce((d.context->>'lots_up_to')::float8, 0) = 1 as lots_up_to, "
            // replay depth ceiling: what the signal account's own position got filled through the same book
            + "(select tp.quantity from trade.position tp where tp.session_id = d.signal_session_id "
            + "and tp.strategy_id = d.strategy_id and tp.underlying = d.underlying and tp.symbol = d.symbol "
            + "and tp.opened_at <= d.decided_at + interval '60 seconds' "
            + "and (tp.closed_at is null or tp.closed_at >= d.decided_at) "
            + "order by abs(extract(epoch from tp.opened_at - d.decided_at)) limit 1) as book_quantity "
            + "from exec.trade_intent i join exec.trade_batch b on b.id = i.trade_batch_id "
            + "join exec.signal_decision d on d.id = b.signal_decision_id "
            + "left join acct.strategy_subscription s on s.copy_group_id = d.copy_group_id "
            + "and s.broker_account_id = i.broker_account_id and s.strategy_id = d.strategy_id ";

    private List<Pending> pending(long accountId, long copyGroupId, LocalDate day) {
        // a LIVE venue runs LIVE intents only (not one made while the account was still DRY_RUN); any other venue never
        // runs a LIVE intent
        String[] modes = venue.live() ? new String[] {"LIVE"} : new String[] {"PAPER", "DRY_RUN"};
        if (workerId != null) {
            // a worker claims what it runs (the lease already makes it the account's only writer; this is the second lock)
            jdbc.update("update exec.trade_intent set claimed_by = ?, claimed_at = now() where id in (select i.id "
                    + "from exec.trade_intent i where i.broker_account_id = ? and i.state = 'CREATED' "
                    + "and i.execution_mode = any(?) and (i.claimed_by is null or i.claimed_by = ? "
                    + "or i.claimed_at < now() - interval '60 seconds') for update skip locked)", workerId, accountId,
                    modes, workerId);
            return query(PENDING + "where i.broker_account_id = ? and d.copy_group_id = ? and d.session_date = ? "
                    + "and i.state = 'CREATED' and i.claimed_by = ? and i.execution_mode = any(?) "
                    + "order by d.decided_at, d.priority, d.id", accountId, copyGroupId, Date.valueOf(day), workerId, modes);
        }
        return query(PENDING + "where i.broker_account_id = ? and d.copy_group_id = ? and d.session_date = ? "
                + "and i.state = 'CREATED' and i.execution_mode = any(?) order by d.decided_at, d.priority, d.id",
                accountId, copyGroupId, Date.valueOf(day), modes);
    }

    private List<Pending> query(String sql, Object... args) {
        return jdbc.query(sql, FollowerSimulator::pendingRow, args);
    }

    private static double orNaN(ResultSet rs, String column) throws SQLException {
        double value = rs.getDouble(column);
        return rs.wasNull() ? Double.NaN : value;
    }

    /** -1 when the signal session's position is not found (no ceiling, e.g. decisions written without a session). */
    private static double bookQuantity(ResultSet rs) throws SQLException {
        long quantity = rs.getLong("book_quantity");
        return rs.wasNull() ? -1 : quantity;
    }

    private static Pending pendingRow(ResultSet rs, int i) throws SQLException {
        return new Pending(rs.getLong("id"), rs.getLong("copy_group_id"), rs.getString("execution_mode"), rs.getString("action"),
                rs.getString("strategy_id"), rs.getString("underlying"), rs.getString("option_side"),
                rs.getLong("instrument_token"), InstrumentKeys.normalize(rs.getString("instrument_key"),
                        rs.getLong("instrument_token")), rs.getString("symbol"), rs.getInt("lot_size"),
                orNaN(rs, "reference_price"), orNaN(rs, "premium_budget"), orNaN(rs, "reference_capital"),
                rs.getInt("lots"), rs.getString("leg_group"), rs.getTimestamp("decided_at").toInstant(),
                rs.getString("reason"), rs.getDouble("size_multiplier"), orNaN(rs, "strategy_lots"),
                orNaN(rs, "intended_lots"), orNaN(rs, "liquidity_lots"), orNaN(rs, "rvol_tod"), orNaN(rs, "call_ask"),
                orNaN(rs, "put_ask"), bookQuantity(rs), orNaN(rs, "stop_pct"), rs.getInt("fixed_lots"),
                setBudgets(rs.getString("context_json")), rs.getBoolean("line_live"), orNaN(rs, "index_stop"),
                orNaN(rs, "chart_line_id"), rs.getBoolean("lots_up_to"));
    }

    /** v17: each strategy's premium budget on the signal's session ({@code budget:<strategy>} keys of the context). */
    static Map<String, Double> setBudgets(String contextJson) {
        Map<String, Double> out = new java.util.HashMap<>();
        SignalDecisionStore.context(contextJson).forEach((key, value) -> {
            if (key.startsWith(SET_BUDGET_PREFIX) && value != null && value > 0 && Double.isFinite(value)) {
                out.put(key.substring(SET_BUDGET_PREFIX.length()), value);
            }
        });
        return out;
    }

    /** The context key prefix the signal source publishes each strategy's budget under (follower-risk v17). */
    public static final String SET_BUDGET_PREFIX = "budget:";
}
