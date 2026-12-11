package com.autotrade.trading;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.broker.paper.PaperBroker;
import com.autotrade.core.event.MarketEvent;
import com.autotrade.core.event.OptionTick;
import com.autotrade.core.history.ReferenceData;
import com.autotrade.core.history.SessionHistory;
import com.autotrade.core.time.MarketTime;
import com.autotrade.features.FeatureEngine;
import com.autotrade.features.config.FeatureConfig;
import com.autotrade.features.snapshot.FeatureSnapshot;
import com.autotrade.instruments.InstrumentMaster;
import com.autotrade.md.live.LiveFeed;
import com.autotrade.oms.Contract;
import com.autotrade.oms.ManagedPosition;
import com.autotrade.oms.MarketContext;
import com.autotrade.oms.OmsListener;
import com.autotrade.oms.OrderManager;
import com.autotrade.risk.KillSwitch;
import com.autotrade.risk.RiskDecision;
import com.autotrade.risk.RiskEngine;
import com.autotrade.risk.RiskLimits;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.FillModel;
import com.autotrade.strategy.Decision;
import com.autotrade.strategy.OptionSide;
import com.autotrade.strategy.OrderIntent;
import com.autotrade.strategy.SideView;
import com.autotrade.strategy.Strategy;
import com.autotrade.strategy.StrategyFactory;

/**
 * One PAPER trading session: feed → features → strategy → risk → OMS → paper broker, all on one
 * thread under one lock. In replay mode the clock follows event time; live, it is the wall clock
 * (so the paper broker also charges the feed's own delay as latency).
 */
public final class TradingSession {

    public enum Mode { PAPER_LIVE, PAPER_REPLAY }

    /**
     * {@code strategies}: every strategy traded in this session (each keeps its own positions).
     * {@code underlyings} are subscribed, recorded and get features; only {@code tradeUnderlyings}
     * (a subset; all of them when empty) are given strategies.
     */
    public record Settings(Mode mode, String account, LocalDate session, List<String> underlyings,
                           List<String> tradeUnderlyings, FeatureConfig features, SessionHistory history, List<StrategyFactory> strategies,
                           RiskLimits risk, CostModel costs, FillModel fills,
                           InstrumentMaster instruments, Map<String, String> configHashes, String codeVersion) {

        public Settings {
            if (strategies.isEmpty()) {
                throw new IllegalArgumentException("a trading session needs at least one strategy");
            }
            // Positions, OMS keys and decision rows are keyed by strategy id: two versions of one
            // strategy in the same session would share a position.
            Set<String> ids = new HashSet<>();
            for (StrategyFactory factory : strategies) {
                if (!ids.add(factory.id())) {
                    throw new IllegalArgumentException("strategy " + factory.id()
                            + " is configured twice; run one version per session");
                }
            }
            strategies = List.copyOf(strategies);
            tradeUnderlyings = tradeUnderlyings == null || tradeUnderlyings.isEmpty() ? List.copyOf(underlyings)
                    : List.copyOf(tradeUnderlyings);
            if (!underlyings.containsAll(tradeUnderlyings)) {
                throw new IllegalArgumentException("trade underlyings " + tradeUnderlyings + " must be among the "
                        + "recorded underlyings " + underlyings);
            }
        }
    }

    /** One strategy instance for one underlying, with the factory it came from. */
    private record Slot(StrategyFactory factory, Strategy strategy) {
    }

    private static final Logger log = LoggerFactory.getLogger(TradingSession.class);
    private static final Duration STALE_ALERT = Duration.ofSeconds(10);
    private static final tools.jackson.databind.json.JsonMapper SNAPSHOT_JSON =
            tools.jackson.databind.json.JsonMapper.builder().build();
    private static final Duration MAX_DECISION_AGE = Duration.ofSeconds(60);

    private final Settings settings;
    private final LiveFeed feed;
    private final TradeStore store;
    private final Object lock = new Object();
    private final AtomicReference<Instant> eventTime = new AtomicReference<>();
    private final Supplier<Instant> clock;
    private final KillSwitch killSwitch;
    private final RiskEngine risk;
    private java.util.Set<String> lowPriority = java.util.Set.of();   // A-475: risk file priority.low
    private double lowPriorityKeepFreePct;
    private boolean lowPriorityPreempt;                                 // A-476: risk file priority.low_preempt
    /** A-476: an entry refused for capital whose way is being cleared by closing low-priority positions. */
    private record Preempted(Slot slot, Decision decision, OrderIntent intent, Set<String> cleared, Instant until) {}
    private final Map<String, Preempted> preempted = new HashMap<>();   // strategy|underlying -> the entry to retry
    private PaperBroker broker;
    private OrderManager oms;
    private static final LocalTime OPTIONS_CLOSE = LocalTime.of(15, 30);
    private final ContractResolver contracts;
    private final Map<String, FeatureEngine> engines = new LinkedHashMap<>();
    private final Map<String, List<Slot>> strategies = new HashMap<>();
    /** Per strategy and underlying: the budget scale fixed at the position's entry (its adds use it too). */
    private final Map<String, BudgetSizing> sizings = new HashMap<>();
    private static final BudgetSizing NO_BUDGET = new BudgetSizing(Double.NaN);
    private final Map<String, Decision> lastDecisions = new LinkedHashMap<>();
    private final Map<String, Double> lastSpot = new HashMap<>();
    /** A-358: the last raw index print per underlying (the closing value once the feed has run past the close). */
    private final Map<String, Double> lastIndexPrice = new HashMap<>();
    private final List<String> recentRejections = new ArrayList<>();
    private final AtomicLong events = new AtomicLong();

    /** Market events replayed (or received) so far; 0 while a replay is still opening its day. */
    long eventsReplayed() {
        return events.get();
    }
    private long sessionId;
    private Instant lastReconcile;
    private Instant lastStaleAlert;
    private boolean squaredOff;
    private volatile String status = "STARTING";
    private com.autotrade.md.store.SnapshotWriter snapshotWriter;
    private volatile com.autotrade.md.live.ReplayControl replayControl;
    /** The charts' live push (LiveTicks): every index tick, handed on as it arrives; null when none. */
    private volatile java.util.function.Consumer<com.autotrade.core.event.IndexTick> indexTap;
    private final Map<String, FeatureSnapshot> lastSnapshots = new LinkedHashMap<>();
    /** Regime Phase 0 (docs/REGIME-PHASE0.md): observed only, never read by any decision; null = off. */
    private volatile RegimeWriter regimeWriter;
    private final Map<String, com.autotrade.features.regime.RegimeTracker> regimeTrackers = new java.util.HashMap<>();
    private final Map<String, Instant> regimeAt = new java.util.concurrent.ConcurrentHashMap<>();
    private SignalRecorder signals;                       // live execution L1: only on the signal-source session
    /** V35: the strategies the owner turned OFF (none unless {@link #strategySwitch} attached a reader: live sessions). */
    private volatile Supplier<Set<String>> switchedOff = Set::of;
    /** strategy|underlying|intent|minute already recorded as refused for OFF (one row a minute, not one per snapshot). */
    private final Set<String> offNoted = new HashSet<>();
    /** A replay's chart orders (user, 15 Nov 2026): the trader's lines on the replayed day; null when live. */
    private final ReplayChartOrders chart;
    /** A replay with the strategies' entries off (replay-strategies: off): only the trader's chart orders trade. */
    private volatile boolean strategiesOff;
    /** The live set's chart lines (plan 2026-11-28, phase L1): null in a replay and when chart-line is not in the set. */
    private volatile LiveChartLines liveLines;

    public TradingSession(Settings settings, LiveFeed feed, TradeStore store) {
        this.settings = settings;
        this.feed = feed;
        this.store = store;
        this.clock = settings.mode() == Mode.PAPER_REPLAY
                ? () -> eventTime.get() == null ? MarketTime.sessionStart(settings.session()) : eventTime.get()
                : Instant::now;
        this.killSwitch = new KillSwitch((scope, engagement) -> {
            if (sessionId > 0) {
                store.killSwitch(sessionId, scope, engagement != null,
                        engagement == null ? "released" : engagement.reason(), clock.get(),
                        engagement == null ? releasedBy.get() : engagement.by());
            }
            log.warn("kill switch {} {}", scope, engagement == null ? "RELEASED" : "ENGAGED: " + engagement.reason());
        });
        this.risk = new RiskEngine(settings.risk(), killSwitch);
        this.contracts = new ContractResolver(settings.session(), settings.instruments());
        this.chart = settings.mode() == Mode.PAPER_REPLAY
                ? new ReplayChartOrders(new ChartDesk(), Set.copyOf(settings.tradeUnderlyings())) : null;
        for (String underlying : settings.underlyings()) {
            List<Slot> slots = new ArrayList<>();
            if (settings.tradeUnderlyings().contains(underlying)) {
                for (StrategyFactory factory : settings.strategies()) {
                    slots.add(new Slot(factory, factory.create(underlying, settings.session())));
                }
            }
            strategies.put(underlying, slots);  // empty: recorded with features, never traded
            if (slots.isEmpty()) {
                log.info("{}: recorded with features, not traded (not in trade-underlyings)", underlying);
            }
            engines.put(underlying, new FeatureEngine(underlying, settings.session(), settings.features(),
                    settings.history(), this::onSnapshot));
            switch (engines.get(underlying).oiBaselineStatus()) {           // features v12 (A-090)
                case MISSING -> log.warn("{}: no OI baseline loaded (ref.oi_baseline empty); OI z-scores stay empty",
                        underlying);
                case MISMATCH -> log.warn("{}: the OI baseline was measured with other strikes, weights or window than "
                        + "this features file (or mixes definitions); OI z-scores stay empty - rebuild it with "
                        + "bin/build-oi-baseline.sql", underlying);
                default -> { }
            }
        }
    }

    /** Runs the session until the feed ends (replay) or {@link #stop()} (live). */
    public Map<String, Object> run() {
        String ids = String.join("+", settings.strategies().stream().map(StrategyFactory::id).toList());
        String hashes = String.join("+", settings.strategies().stream().map(StrategyFactory::configHash).toList());
        sessionId = store.startSession(settings.account(), settings.mode().name(), settings.session(), feed.name(),
                ids, hashes, settings.configHashes(), settings.codeVersion());
        if (snapshotWriter != null) {                           // the session's own snapshots, for its trade context
            store.snapshotRun(sessionId, snapshotWriter.runId());
        }
        // Order ids carry the session id so they never repeat across runs of the same day.
        // signal-source v3 (24 Nov 2026): the signal account's buys fill at their limit, so a decision is never lost to
        // its own simulated fill (an ENTRY_NOT_FILLED close reached the followers as an EXIT)
        broker = new PaperBroker(settings.account(), settings.fills().latency(), settings.fills().adverseBps(), clock,
                risk.limits().entryFillsAtDecision());
        StrategyFactory primary = settings.strategies().getFirst();
        oms = new OrderManager(settings.account(), settings.account() + "-S" + sessionId, primary.id(),
                settings.session(), broker, risk, settings.costs(), primary.premiumStopPct(), clock,
                new StoreListener());
        // user 29 Nov 2026: a chart line's buy follows the option up to entry_slice_max_drift_pct within the entry timeout
        // (a breakout's option runs away from a fixed limit); the other strategies keep the risk file's entry rule
        oms.repriceEntriesOf(com.autotrade.strategy.egb.ChartLine.ID);
        status = "RUNNING";
        if (signals != null) {
            signals.start(sessionId, settings.session());
        }
        if (liveLines != null) {
            liveLines.start(sessionId);
        }
        log.info("trading session {} ({} {}, {}) started on {}", sessionId, settings.mode(), settings.session(),
                settings.account(), feed.name());
        String error = null;
        try {
            feed.run(this::onEvent);
            synchronized (lock) {
                engines.values().forEach(FeatureEngine::finish);
                settleExpired();
                if (!oms.livePositions().isEmpty()) {
                    oms.exitAll(abandoned != null ? "SESSION_STOPPED" : "SESSION_END");
                }
                if (chart != null) {
                    chart.refresh(true);
                }
                if (liveLines != null) {
                    try {
                        liveLines.refresh();                   // the legs sold at the session's end are CLOSED
                    } catch (RuntimeException e) {
                        log.warn("chart lines not refreshed at the end: {}", e.toString());
                    }
                }
            }
            status = abandoned != null ? "STOPPED" : "DONE";
            error = abandoned;
        } catch (Exception e) {
            error = String.valueOf(e.getMessage());
            status = "FAILED";
            log.error("trading session {} failed", sessionId, e);
        }
        Map<String, Object> summary = summary();
        store.endSession(sessionId, status, summary, error);
        log.info("trading session {} {}: {}", sessionId, status, summary);
        return summary;
    }

    public void stop() {
        feed.stop();
    }

    /** Set by {@link #abandon}: why the session was ended before its feed did. */
    private volatile String abandoned;

    /**
     * Ends the session before its day did and marks it STOPPED with {@code reason}, not DONE (the replay bar's Restart,
     * 15 Nov 2026): open positions are sold as SESSION_STOPPED, waiting chart orders expire.
     */
    public void abandon(String reason) {
        abandoned = reason;
        feed.stop();
    }

    /**
     * When the feed ran to the options' close (15:30 IST), an option expiring today that is still held (one nobody bid
     * for, so the exit could not sell it; or a short leg the square-off left alone, A-358) settles for cash at its
     * intrinsic value against the last spot, the session's closing index value, as the exchange settles it. A feed that
     * ended earlier (zt-tiger-v2 history stops at 15:15) leaves it to the end-of-session exit.
     */
    private void settleExpired() {
        if (clock.get().atZone(MarketTime.IST).toLocalTime().isBefore(OPTIONS_CLOSE)) {
            return;
        }
        for (ManagedPosition position : List.copyOf(oms.livePositions())) {
            // a short (A-358) settles against the last raw index print, the exchange's closing value; the features'
            // spot stops following the index after the close (6 Oct 2026: 22717.95 vs the 22776.1 close) and would
            // mis-settle it. Longs keep the snapshot spot they always used.
            double spot = position.direction() == ManagedPosition.Direction.SHORT
                    ? lastIndexPrice.getOrDefault(position.underlying(), lastSpot.getOrDefault(position.underlying(), Double.NaN))
                    : lastSpot.getOrDefault(position.underlying(), Double.NaN);
            double strike = position.contract().strike();
            if (!contracts.expiresToday(position.contract().token()) || !Double.isFinite(spot) || !Double.isFinite(strike)) {
                continue;
            }
            double intrinsic = Math.max(0, position.side() == OptionSide.CE ? spot - strike : strike - spot);
            double price = Math.floor(intrinsic * 20) / 20;                   // whole ticks of 0.05
            log.info("{} {} {}settled at expiry: {} at {} (spot {})", position.underlying(), position.contract().symbol(),
                    position.direction() == ManagedPosition.Direction.SHORT ? "short " : "", position.quantity(), price, spot);
            oms.settleAtExpiry(position.contract().token(), price);
        }
    }

    /** Hands every index tick to {@code tap} (the charts' live push) as it arrives, before the engines see it. */
    public void indexTap(java.util.function.Consumer<com.autotrade.core.event.IndexTick> tap) {
        this.indexTap = tap;
    }

    /** A paced replay's controls: told of every completely filled order, so it can pause after an entry or exit. */
    public void replayControl(com.autotrade.md.live.ReplayControl control) {
        this.replayControl = control;
    }

    /**
     * V35 (user 11 Nov 2026): attaches the owner's OFF list. An OFF strategy's new entries and adds are refused here, so
     * no paper or LIVE account opens anything from it (followers copy only what this session enters); its exits always
     * run. Attached to live sessions only: replays and shadows stay reproducible from their files.
     */
    public void strategySwitch(Supplier<Set<String>> off) {
        this.switchedOff = off == null ? Set::of : off;
    }

    /** Saves every feature snapshot (the live decision evidence, and later IV history) through {@code writer}. */
    public void recordSnapshots(com.autotrade.md.store.SnapshotWriter writer) {
        this.snapshotWriter = writer;
    }

    /**
     * Regime Phase 0 (docs/REGIME-PHASE0.md): one regime snapshot a minute per underlying through {@code writer}, and each
     * candidate row names the one it was decided under. Observational: no decision, size, risk check or order reads it.
     */
    void recordRegime(RegimeWriter writer) {
        this.regimeWriter = writer;
    }

    /**
     * Risk file {@code priority} (A-475): the strategies in {@code low} enter only while, after the entry, at least
     * {@code keepFreePct} % of the capital is still free, so the other strategies keep the first claim on it. Empty = off.
     */
    void lowPriority(java.util.Collection<String> strategyIds, double keepFreePct) {
        lowPriority(strategyIds, keepFreePct, false);
    }

    /**
     * As {@link #lowPriority(java.util.Collection, double)}; with {@code preempt} (A-476) an entry of any other strategy
     * refused for capital closes low-priority positions (largest first) until the shortfall is covered, and is tried
     * again once they are closed (within {@link #PREEMPT_WAIT}); nothing is closed when they could not cover it.
     */
    void lowPriority(java.util.Collection<String> strategyIds, double keepFreePct, boolean preempt) {
        this.lowPriority = strategyIds == null ? java.util.Set.of() : java.util.Set.copyOf(strategyIds);
        this.lowPriorityKeepFreePct = keepFreePct;
        this.lowPriorityPreempt = preempt;
    }

    private static final Duration PREEMPT_WAIT = Duration.ofSeconds(60);
    private static final java.util.regex.Pattern CAPITAL_REFUSAL =
            java.util.regex.Pattern.compile("capital: premium (\\d+) \\+ in use (\\d+) over (\\d+)");

    private boolean isLowPriority(String strategyId) {
        String base = strategyId.contains("@") ? strategyId.substring(0, strategyId.indexOf('@')) : strategyId;
        return lowPriority.contains(base) || lowPriority.contains(strategyId);   // A-639: one version by its full id
    }

    /**
     * A-476: after {@code strategyId}'s entry was refused with {@code reason}, closes low-priority positions to make room
     * when that is a capital refusal they can cover; true when it closed something (the entry is then retried).
     */
    private boolean preemptFor(Slot slot, String underlying, Decision decision, OrderIntent intent, String reason,
                               Instant snapshotAt, LocalTime time) {
        String strategyId = slot.factory().id();
        if (!lowPriorityPreempt || reason == null || isLowPriority(strategyId)) {
            return false;
        }
        var m = CAPITAL_REFUSAL.matcher(reason);
        if (!m.find()) {
            return false;
        }
        double shortfall = Double.parseDouble(m.group(1)) + Double.parseDouble(m.group(2)) - Double.parseDouble(m.group(3));
        List<ManagedPosition> low = new ArrayList<>();
        for (ManagedPosition p : oms.livePositions()) {
            if (isLowPriority(p.strategy()) && p.state() != ManagedPosition.State.CANCELLING_FOR_EXIT
                    && p.state() != ManagedPosition.State.EXITING && p.state() != ManagedPosition.State.CLOSED) {
                low.add(p);
            }
        }
        low.sort((a, b) -> Double.compare(b.averageCost() * b.quantity(), a.averageCost() * a.quantity()));
        double available = 0;
        for (ManagedPosition p : low) {
            available += p.averageCost() * p.quantity();
        }
        if (low.isEmpty() || available < shortfall) {
            return false;
        }
        Set<String> cleared = new java.util.HashSet<>();
        double freed = 0;
        for (ManagedPosition p : low) {
            if (freed >= shortfall) {
                break;
            }
            freed += p.averageCost() * p.quantity();
            cleared.add(p.strategy() + "|" + p.underlying());
            oms.exit(p.strategy(), p.underlying(), "PREEMPTED");
            log.info("{} {} {} PREEMPTED (low priority): closed to make room for {} {} ENTER {} (short {})", time,
                    p.underlying(), p.strategy(), strategyId, underlying, intent.side(), Math.round(shortfall));
        }
        preempted.put(strategyId + "|" + underlying, new Preempted(slot, decision, intent, cleared,
                preemptDeadline(snapshotAt)));
        return true;
    }

    /**
     * A-476: until when an entry refused on the snapshot at {@code snapshotAt} is retried. Counted
     * in snapshot (grid) time, not the wall clock: snapshots come once a minute and are handled some ms after their grid
     * time, so a wall-clock deadline of refusal + 60 s ran out just before the next minute's snapshot was handled and the
     * entry was dropped unretried (PAPER-1, 11 Dec 2026 10:33 ma-cross SENSEX after both obc positions were pre-empted).
     */
    static Instant preemptDeadline(Instant snapshotAt) {
        return snapshotAt.plus(PREEMPT_WAIT);
    }

    /** A-476: true when the retry window ending {@code until} is over for the snapshot at {@code snapshotAt}. */
    static boolean preemptExpired(Instant until, Instant snapshotAt) {
        return snapshotAt.isAfter(until);
    }

    /** A-476: retries, on {@code underlying}'s snapshot, the entries whose low-priority positions are now closed. */
    private void retryPreempted(String underlying, FeatureSnapshot snapshot, MarketContext market, boolean stale,
                                LocalTime time) {
        if (preempted.isEmpty()) {
            return;
        }
        for (var it = preempted.entrySet().iterator(); it.hasNext(); ) {
            var e = it.next();
            Preempted p = e.getValue();
            String strategyId = p.slot().factory().id();
            if (!e.getKey().endsWith("|" + underlying)) {
                continue;
            }
            if (preemptExpired(p.until(), snapshot.time()) || oms.view(strategyId, underlying).open()) {
                it.remove();
                continue;
            }
            boolean waiting = false;
            for (ManagedPosition q : oms.livePositions()) {
                if (p.cleared().contains(q.strategy() + "|" + q.underlying())) {
                    waiting = true;
                    break;
                }
            }
            if (waiting) {
                continue;
            }
            it.remove();
            log.info("{} {} {} ENTER {} retried after the pre-emption", time, underlying, strategyId, p.intent().side());
            act(p.slot(), underlying, snapshot, p.decision(), p.intent(), market, stale, time);
            return;      // act may have changed the map
        }
    }

    /** The refusal of a low-priority entry costing {@code cost} (A-475), or null when allowed or off. */
    String lowPriorityRefusal(String strategyId, double cost) {
        if (!isLowPriority(strategyId)) {                     // A-639: by family or by full id
            return null;
        }
        double capital = risk.limits().capital();
        double freeAfter = capital - oms.premiumInUse(null) - cost;
        double keep = capital * lowPriorityKeepFreePct / 100.0;
        return freeAfter >= keep ? null : String.format(
                "low priority: %.0f free after this entry, below the %.0f (%.0f %%) kept for the other strategies",
                freeAfter, keep, lowPriorityKeepFreePct);
    }

    /**
     * Live execution L1: makes this session a signal source whose approved entries and adds, and every position close,
     * are recorded as exec.signal_decision rows. Only the signal-source session has one; PAPER-1 never does.
     */
    void publishSignals(SignalRecorder recorder) {
        this.signals = recorder;
    }

    private void onEvent(MarketEvent event) {
        java.util.function.Consumer<com.autotrade.core.event.IndexTick> tap = indexTap;
        if (tap != null && event instanceof com.autotrade.core.event.IndexTick index) {
            try {
                tap.accept(index);
            } catch (RuntimeException e) {                     // the charts never stop the session
                log.debug("index tap: {}", e.toString());
            }
        }
        synchronized (lock) {
            events.incrementAndGet();
            if (settings.mode() == Mode.PAPER_REPLAY) {
                eventTime.set(event.receivedAt());
            }
            if (event instanceof OptionTick tick) {
                contracts.accept(tick);
                oms.observe(tick);
            } else if (event instanceof com.autotrade.core.event.IndexTick index && index.price() > 0) {
                lastIndexPrice.put(index.underlying(), index.price());
            }
            if (ReferenceData.INDIA_VIX.equals(event.underlying())) {
                // Market-wide context: every underlying's engine takes India VIX.
                engines.values().forEach(engine -> engine.accept(event));
            } else {
                FeatureEngine engine = engines.get(event.underlying());
                if (engine != null) {
                    engine.accept(event);
                }
            }
            broker.accept(event);
            if (chart != null && event instanceof com.autotrade.core.event.IndexTick index) {
                chart.onIndexTick(index.underlying(), index.price());
            }
            LiveChartLines lines = liveLines;
            if (lines != null && event instanceof com.autotrade.core.event.IndexTick index) {
                try {
                    lines.onIndexTick(index.underlying(), index.price());
                } catch (RuntimeException e) {                 // a chart-line write never stops the session
                    log.warn("chart lines on {} tick: {}", index.underlying(), e.toString());
                }
            }
            reconcileIfDue();
        }
    }

    /** Wall-clock duties when live: OMS timers, the square-off even if the feed stops, stale-feed alerts. */
    public void heartbeat() {
        if (settings.mode() != Mode.PAPER_LIVE || oms == null) {
            return;
        }
        LiveChartLines lines = liveLines;
        List<com.autotrade.execution.ChartLineStore.Line> lineRows = lines == null ? null : lines.load();   // off the lock
        synchronized (lock) {
            Instant now = clock.get();
            oms.onTimer(now);
            if (lines != null) {
                try {
                    lines.apply(lineRows);
                } catch (RuntimeException e) {                 // never in the way of the square-off below
                    log.warn("chart lines not applied: {}", e.toString());
                }
            }
            LocalTime time = now.atZone(MarketTime.IST).toLocalTime();
            if (risk.squareOffDue(time) && !squaredOff && !oms.livePositions().isEmpty()) {
                squareOff("SQUARE_OFF");
                squaredOff = true;
            }
            Instant last = feed.lastEventTime();
            boolean marketHours = !time.isBefore(settings.features().marketOpen())
                    && time.isBefore(settings.features().derivativesClose());
            if (marketHours && last != null && Duration.between(last, now).compareTo(STALE_ALERT) > 0
                    && (lastStaleAlert == null || Duration.between(lastStaleAlert, now).toMinutes() >= 1)) {
                lastStaleAlert = now;
                log.warn("feed stale: last event {} s ago", Duration.between(last, now).toSeconds());
            }
            reconcileIfDue();
        }
    }

    private void onSnapshot(FeatureSnapshot snapshot) {
        String underlying = snapshot.underlying();
        LocalTime time = snapshot.time().atZone(MarketTime.IST).toLocalTime();
        lastSpot.put(underlying, snapshot.spot());
        lastSnapshots.put(underlying, snapshot);
        observeRegime(underlying, snapshot);
        LiveChartLines lines = liveLines;
        if (lines != null) {
            try {                                            // D7: after 15:15 the lines follow the synthetic index
                lines.onSynthetic(underlying, snapshot.options().syntheticSpot());
            } catch (RuntimeException e) {
                log.warn("chart lines on {} synthetic: {}", underlying, e.toString());
            }
        }
        if (snapshotWriter != null) {
            try {
                snapshotWriter.add(snapshot.session(), underlying, snapshot.time(), snapshot.phase(), snapshot.spot(),
                        SNAPSHOT_JSON.writeValueAsString(com.autotrade.features.snapshot.SnapshotFlattener.jsonSafe(
                                com.autotrade.features.snapshot.SnapshotFlattener.flatten(snapshot))));
            } catch (RuntimeException e) {
                log.warn("feature snapshot not saved: {}", e.getMessage());
            }
        }
        boolean squareOff = risk.squareOffDue(time);
        MarketContext market = new MarketContext(time, snapshot.secondsSinceSpot(), snapshot.secondsSinceOption());
        // Live: never open or add from a stale snapshot (e.g. while the feed catches up on the morning).
        boolean stale = settings.mode() == Mode.PAPER_LIVE
                && Duration.between(snapshot.time(), Instant.now()).compareTo(MAX_DECISION_AGE) > 0;
        if (!squareOff && !strategiesOff) {
            retryPreempted(underlying, snapshot, market, stale, time);                 // A-476
        }
        for (Slot slot : strategies.get(underlying)) {
            String strategyId = slot.factory().id();
            Decision decision = slot.strategy().decide(snapshot, oms.view(strategyId, underlying));
            lastDecisions.put(decisionKey(underlying, strategyId), decision);
            store.decision(sessionId, strategyId, decision, snapshot.spot());
            if (squareOff || strategiesOff) {
                continue;
            }
            for (OrderIntent intent : decision.orders()) {
                act(slot, underlying, snapshot, decision, intent, market, stale, time);
            }
        }
        if (squareOff && !oms.livePositions().isEmpty()) {
            squareOff("SQUARE_OFF");
        }
    }

    /** Regime Phase 0: observe only; a failure is logged and never reaches the decisions below it. */
    private void observeRegime(String underlying, FeatureSnapshot snapshot) {
        RegimeWriter writer = regimeWriter;
        if (writer == null) {
            return;
        }
        try {
            com.autotrade.features.regime.RegimeSnapshot regime = regimeTrackers
                    .computeIfAbsent(underlying, com.autotrade.features.regime.RegimeTracker::new).onSnapshot(snapshot);
            if (regime != null) {
                regimeAt.put(underlying, regime.obsTime());
                writer.add(sessionId, regime);
            }
        } catch (RuntimeException e) {
            regimeAt.remove(underlying);                     // never link a candidate to an older minute's state
            log.warn("regime snapshot not taken ({}): {}", underlying, e.toString());
        }
    }

    /**
     * The square-off closes every position except a short leg (A-358) of an option expiring today: the exchange settles
     * that for cash at the closing index, which {@link #settleExpired} applies at the session's end, whereas buying it
     * back now would price it off the post-close book. Long positions are closed exactly as before.
     */
    private void squareOff(String reason) {
        for (ManagedPosition position : oms.livePositions()) {
            if (position.direction() == ManagedPosition.Direction.SHORT
                    && contracts.expiresToday(position.contract().token())) {
                continue;
            }
            oms.exit(position.strategy(), position.underlying(), reason);
        }
    }

    /** V35: an OFF strategy's entries and adds are refused; its exits never are. */
    static boolean refusedAsOff(Set<String> off, String strategyId, OrderIntent.Action action) {
        return action != OrderIntent.Action.EXIT && off.contains(strategyId);
    }

    /** One strategy's intent through risk and the OMS, in that strategy's name. */
    private void act(Slot slot, String underlying, FeatureSnapshot snapshot, Decision decision, OrderIntent intent,
                     MarketContext market, boolean stale, LocalTime time) {
        String strategyId = slot.factory().id();
        if (stale && intent.action() != OrderIntent.Action.EXIT) {
            String reason = "snapshot " + Duration.between(snapshot.time(), Instant.now()).toSeconds() + " s old (catching up)";
            rejected(strategyId, underlying, intent.action() + (intent.side() == null ? "" : " " + intent.side()), reason);
            candidate(strategyId, underlying, snapshot, decision, intent, false, reason);
            return;
        }
        if (refusedAsOff(switchedOff.get(), strategyId, intent.action())) {
            String what = intent.action() + (intent.side() == null ? "" : " " + intent.side());
            String reason = "turned OFF by the owner: no new entry or add on any paper or LIVE account";
            if (offNoted.add(strategyId + "|" + underlying + "|" + what + "|" + time.withSecond(0).withNano(0))) {
                rejected(strategyId, underlying, what, reason);
                candidate(strategyId, underlying, snapshot, decision, intent, false, reason);
                log.info("{} {} {} {} REJECTED: {}", time, underlying, strategyId, what, reason);
            }
            return;
        }
        if (intent.action() == OrderIntent.Action.ENTER || intent.action() == OrderIntent.Action.ENTER_STRADDLE
                || intent.action() == OrderIntent.Action.SELL_STRADDLE) {
            String streak = losingStreakRefusal(strategyId, underlying);     // risk v13 (A-071)
            if (streak != null) {
                String what = intent.action() == OrderIntent.Action.ENTER ? "ENTER " + intent.side()
                        : intent.action() == OrderIntent.Action.SELL_STRADDLE ? "SELL STRADDLE" : "ENTER STRADDLE";
                rejected(strategyId, underlying, what, streak);
                candidate(strategyId, underlying, snapshot, decision, intent, false, streak);
                log.info("{} {} {} {} REJECTED: {}", time, underlying, strategyId, what, streak);
                return;
            }
        }
        switch (intent.action()) {
            case ENTER -> {
                var contract = contracts.find(underlying,
                        intent.strike(snapshot.options().atmStrike(), snapshot.options().strikeStep()), intent.side());
                if (contract.isEmpty()) {
                    rejected(strategyId, underlying, "ENTER " + intent.side(), "no quotes for the chosen strike yet");
                    candidate(strategyId, underlying, snapshot, decision, intent, false, "no quotes for the chosen strike yet");
                    return;
                }
                // with a premium budget the strategy's lots are units of its plan, scaled at this entry
                double stopPct = intent.stopPctOr(slot.factory().premiumStopPct());
                // risk v5: no more premium than the per-trade loss cap allows at this position's stop
                double ask = oms.ask(contract.get());
                // risk v17 (A-106): a larger budget when futures volume confirms (time-of-day RVOL at entry), using only
                // spare capital: never above 97 % of the free capital (the check prices at the ask plus the entry
                // buffer) and never below the normal budget, so an entry that fills the capital is exactly v12's
                double base = budget(slot.factory());
                double boost = risk.limits().rvolBoost(snapshot.futures().rvolTod());
                if (boost > 1) {
                    double free = risk.limits().capital() - oms.premiumInUse(null);
                    base = Math.max(base, Math.min(base * boost, 0.97 * free));
                }
                double budget = Math.min(base, risk.limits().premiumCapForStop(stopPct));
                // risk v6: the premium whose first stop (structure via delta, or premium) loses the risk per trade
                budget = Math.min(budget, risk.limits().premiumCapForRisk(stopPct, ask, oms.delta(contract.get()),
                        intent.stopPoints()));
                // risk v14 (A-084): on an expiry day the non-expiring index keeps the expiry reserve free
                double reserveRoom = expiryReserveRoom(underlying);
                boolean reserveBinds = reserveRoom < budget;
                budget = Math.min(budget, reserveRoom);
                if (budget < contract.get().lotSize() * ask) {        // an expiry-day budget already used
                    String reason = reserveBinds
                            ? String.format("expiry reserve (risk v14): %.0f left for non-expiring indices, one lot costs %.0f",
                                    Math.max(0, budget), contract.get().lotSize() * ask)
                            : String.format("expiry-day budget: %.0f left, one lot costs %.0f", budget,
                                    contract.get().lotSize() * ask);
                    rejected(strategyId, underlying, "ENTER " + intent.side(), reason);
                    candidate(strategyId, underlying, snapshot, decision, intent, false, reason);
                    return;
                }
                BudgetSizing sizing = BudgetSizing.at(budget, slot.factory().intendedLots(),
                        contract.get().lotSize(), ask);
                sizings.put(strategyId + "|" + underlying, sizing);
                int lots = sizing.lots(intent.lots());
                String lowPriorityRefusal = lowPriorityRefusal(strategyId, lots * (double) contract.get().lotSize() * ask);
                if (lowPriorityRefusal != null) {                     // A-475: the other strategies come first
                    rejected(strategyId, underlying, "ENTER " + intent.side(), lowPriorityRefusal);
                    candidate(strategyId, underlying, snapshot, decision, intent, false, lowPriorityRefusal);
                    log.info("{} {} {} ENTER {} REJECTED: {}", time, underlying, strategyId, intent.side(), lowPriorityRefusal);
                    return;
                }
                RiskDecision result = oms.enter(strategyId, underlying, intent.side(), contract.get(), lots,
                        intent.stage().name(), market, stopPct);
                // risk v16 (A-101): refused by the daily loss limit, an A-grade entry releases the switch (once a day)
                if (!result.approved() && result.reason() != null && result.reason().contains("daily loss limit")
                        && (autoReleaseDailyLoss(snapshot, intent.side(), strategyId, underlying, time)
                            || reentryReleaseDailyLoss(intent.reason(), intent.side(), strategyId, underlying, time))) {
                    result = oms.enter(strategyId, underlying, intent.side(), contract.get(), lots,
                            intent.stage().name(), market, stopPct);
                }
                if (result.approved() && Double.isFinite(intent.targetPct())) {
                    oms.bracket(strategyId, underlying, intent.targetPct(), stopPct);   // A-283: premium target on quotes
                }
                logDecision(strategyId, underlying, intent, lots, result, contract.get());
                if (!result.approved()) {
                    preemptFor(slot, underlying, decision, intent, result.reason(), snapshot.time(), time);     // A-476
                }
                candidate(strategyId, underlying, snapshot, decision, intent, result.approved(), result.reason());
                if (signals != null && result.approved()) {
                    // the lots published are those the order book allows (risk v12 participation), the follower's ceiling
                    long cap = oms.participationCapQuantity(contract.get()) / contract.get().lotSize();
                    Map<String, Double> signalSizing = new HashMap<>();
                    signalSizing.put("strategy_lots", (double) intent.lots());
                    signalSizing.put("intended_lots", (double) slot.factory().intendedLots());
                    signalSizing.put("liquidity_lots", cap >= Long.MAX_VALUE / contract.get().lotSize() ? Double.NaN : cap);
                    signalSizing.put("rvol_tod", snapshot.futures().rvolTod());
                    signalSizing.put("stop_pct", stopPct);
                    putSetBudgets(signalSizing);
                    signals.entered(clock.get(), strategyId, underlying, intent.side(), contract.get(), ask, budget,
                            (int) Math.min(lots, cap), intent.stage().name(), intent.reason(), null, signalSizing);
                }
            }
            case ENTER_STRADDLE -> {
                double atm = snapshot.options().atmStrike();
                double step = snapshot.options().strikeStep();
                boolean balanced = intent.strikeOffset() == OrderIntent.BALANCED_PAIR;
                var call = balanced ? java.util.Optional.<Contract>empty()
                        : contracts.find(underlying, intent.legStrike(OptionSide.CE, atm, step), OptionSide.CE);
                var put = balanced ? java.util.Optional.<Contract>empty()
                        : contracts.find(underlying, intent.legStrike(OptionSide.PE, atm, step), OptionSide.PE);
                if (balanced) {                                                    // A-285: the closest asks near ATM
                    double best = Double.POSITIVE_INFINITY;
                    int bestDistance = Integer.MAX_VALUE;
                    for (int kc = -1; kc <= 1; kc++) {
                        for (int kp = -1; kp <= 1; kp++) {
                            var c = contracts.find(underlying, atm + kc * step, OptionSide.CE);
                            var p = contracts.find(underlying, atm + kp * step, OptionSide.PE);
                            double callAsk = c.isEmpty() ? Double.NaN : oms.ask(c.get());
                            double putAsk = p.isEmpty() ? Double.NaN : oms.ask(p.get());
                            if (!(callAsk > 0) || !(putAsk > 0)) {
                                continue;
                            }
                            double diff = Math.abs(callAsk - putAsk);
                            int distance = Math.abs(kc) + Math.abs(kp);
                            if (diff < best - 1e-9 || Math.abs(diff - best) <= 1e-9 && distance < bestDistance) {
                                best = diff;
                                bestDistance = distance;
                                call = c;
                                put = p;
                            }
                        }
                    }
                }
                if (call.isEmpty() || put.isEmpty()) {
                    rejected(strategyId, underlying, "ENTER STRADDLE", "no quotes for the chosen strikes yet");
                    candidate(strategyId, underlying, snapshot, decision, intent, false, "no quotes for the chosen strikes yet");
                    return;
                }
                double straddleStop = intent.stopPctOr(slot.factory().premiumStopPct());
                // risk v5: the combined premium is capped so the combined stop loses at most the per-trade cap
                double straddleBudget = Math.min(intent.premiumBudget() * settings.risk().budgetScale(),   // risk v8 scale
                        risk.limits().premiumCapForStop(straddleStop));
                RiskDecision result = oms.enterStraddle(strategyId, underlying, call.get(), put.get(),
                        straddleBudget, intent.stage().name(), market, intent.targetPct(), straddleStop);
                log.info("{} {} {} ENTER STRADDLE {} + {} budget {} {}", time, underlying, strategyId,
                        call.get().symbol(), put.get().symbol(), Math.round(straddleBudget),
                        result.approved() ? "APPROVED" : "REJECTED: " + result.reason());
                candidate(strategyId, underlying, snapshot, decision, intent, result.approved(), result.reason());
                if (signals != null && result.approved()) {
                    String group = strategyId + "@" + time;
                    Map<String, Double> legs = new HashMap<>(Map.of("call_ask", oms.ask(call.get()),
                            "put_ask", oms.ask(put.get()), "stop_pct", straddleStop));
                    putSetBudgets(legs);
                    signals.entered(clock.get(), strategyId, underlying, OptionSide.CE, call.get(), oms.ask(call.get()),
                            straddleBudget, 0, intent.stage().name(), intent.reason(), group, legs);
                    signals.entered(clock.get(), strategyId, underlying, OptionSide.PE, put.get(), oms.ask(put.get()),
                            straddleBudget, 0, intent.stage().name(), intent.reason(), group, legs);
                }
            }
            case SELL_STRADDLE -> {                                            // A-358: PAPER only
                if (signals != null) {
                    // never on a signal source: a short would otherwise be copied to a member's broker account
                    String reason = "SELL STRADDLE is PAPER-only: refused on a signal-source session";
                    rejected(strategyId, underlying, "SELL STRADDLE", reason);
                    candidate(strategyId, underlying, snapshot, decision, intent, false, reason);
                    log.warn("{} {} {} SELL STRADDLE REJECTED: {}", time, underlying, strategyId, reason);
                    return;
                }
                double atm = snapshot.options().atmStrike();
                double step = snapshot.options().strikeStep();
                var call = contracts.find(underlying, intent.legStrike(OptionSide.CE, atm, step), OptionSide.CE);
                var put = contracts.find(underlying, intent.legStrike(OptionSide.PE, atm, step), OptionSide.PE);
                if (call.isEmpty() || put.isEmpty()) {
                    rejected(strategyId, underlying, "SELL STRADDLE", "no quotes for the chosen strikes yet");
                    candidate(strategyId, underlying, snapshot, decision, intent, false, "no quotes for the chosen strikes yet");
                    return;
                }
                double shortStop = intent.stopPctOr(slot.factory().premiumStopPct());
                RiskDecision result = oms.enterShortStraddle(strategyId, underlying, call.get(), put.get(), intent.lots(),
                        intent.stage().name(), market, shortStop);
                log.info("{} {} {} SELL STRADDLE {} + {} {} lot(s), stop +{} % of the credit {}", time, underlying,
                        strategyId, call.get().symbol(), put.get().symbol(), intent.lots(), Math.round(shortStop),
                        result.approved() ? "APPROVED" : "REJECTED: " + result.reason());
                candidate(strategyId, underlying, snapshot, decision, intent, result.approved(), result.reason());
            }
            case ADD -> {
                int lots = sizings.getOrDefault(strategyId + "|" + underlying, NO_BUDGET).lots(intent.lots());
                if (slot.factory().pyramidRiskCap()) {
                    oms.capRiskAtFirstEntry(strategyId, underlying);   // the adds never raise the loss at the stop
                }
                RiskDecision result = oms.add(strategyId, underlying, lots, intent.stage().name(), market);
                logDecision(strategyId, underlying, intent, lots, result, null);
                candidate(strategyId, underlying, snapshot, decision, intent, result.approved(), result.reason());
                if (signals != null && result.approved()) {
                    oms.livePositions().stream()
                            .filter(p -> p.strategy().equals(strategyId) && p.underlying().equals(underlying))
                            .findFirst().ifPresent(p -> signals.added(clock.get(), strategyId, underlying, p.side(),
                                    p.contract(), oms.ask(p.contract()), lots, intent.stage().name(), intent.reason(),
                                    Map.of("strategy_lots", (double) intent.lots())));
                }
            }
            case EXIT -> {
                oms.exit(strategyId, underlying, intent.reason());
                log.info("{} {} {} EXIT {} ({})", time, underlying, strategyId, intent.side(), intent.reason());
            }
        }
    }

    /**
     * follower-risk v17 (user 22 Nov 2026): every strategy's premium budget on this session, at the decision budget's scale,
     * under {@code budget:<strategy>}, so a LIVE follower can share its capital among the strategies selected for LIVE on
     * it in these proportions.
     */
    private void putSetBudgets(Map<String, Double> context) {
        double scale = settings.risk().budgetScale();
        for (List<Slot> slots : strategies.values()) {
            for (Slot slot : slots) {
                context.putIfAbsent("budget:" + slot.factory().id(), slot.factory().premiumBudget() * scale);
            }
        }
    }

    /**
     * A strategy's premium budget for this entry. When any traded underlying expires today (e.g. NIFTY on
     * a Tuesday also counts for a SENSEX entry, since the capital is shared) a strategy with an expiry-day
     * budget gets what is left of it across all underlyings, so the rest of the capital stays free.
     */
    private double budget(StrategyFactory factory) {
        double scale = settings.risk().budgetScale();               // risk v8: budgets follow the equity
        double expiryBudget = factory.expiryDayPremiumBudget() * scale;
        boolean expiryDay = settings.tradeUnderlyings().stream().anyMatch(contracts::expiresToday);
        if (!expiryDay || Double.isNaN(expiryBudget)) {
            return factory.premiumBudget() * scale;
        }
        return expiryBudget - oms.premiumInUse(factory.id());
    }

    /**
     * Risk v14 (A-084): how much premium an entry on {@code underlying} may still buy under the expiry reserve: on a day
     * when a traded underlying expires and this one does not, the non-expiring underlyings together may hold at most
     * {@link RiskLimits#nonExpiringPremiumCap()}; infinite otherwise (and with the reserve off).
     */
    private double expiryReserveRoom(String underlying) {
        double cap = risk.limits().nonExpiringPremiumCap();
        if (!Double.isFinite(cap) || contracts.expiresToday(underlying)
                || settings.tradeUnderlyings().stream().noneMatch(contracts::expiresToday)) {
            return Double.POSITIVE_INFINITY;
        }
        return cap - oms.premiumInUseOn(u -> !contracts.expiresToday(u));
    }

    /** Status key: the underlying alone with one strategy, "underlying · strategy" with several. */
    private String decisionKey(String underlying, String strategyId) {
        return settings.strategies().size() == 1 ? underlying : underlying + " · " + strategyId;
    }

    private void logDecision(String strategyId, String underlying, OrderIntent intent, int lots, RiskDecision result,
                             Contract contract) {
        log.info("{} {} {} {} {} {} lots {}{}", clock.get().atZone(MarketTime.IST).toLocalTime().withNano(0), underlying,
                strategyId, intent.action(), intent.side(), lots, result.approved() ? "APPROVED" : "REJECTED: " + result.reason(),
                contract == null ? "" : " " + contract.symbol());
    }

    private void reconcileIfDue() {
        Instant now = clock.get();
        if (lastReconcile == null || Duration.between(lastReconcile, now).toSeconds() >= settings.risk().reconcileEverySec()) {
            lastReconcile = now;
            oms.reconcile();
        }
    }

    /** Records an entry or add request with its market context (never fails the decision). */
    private void candidate(String strategyId, String underlying, FeatureSnapshot snapshot, Decision decision,
                           OrderIntent intent, boolean approved, String refusal) {
        try {
            SideView side = intent.side() == null ? null : intent.side() == OptionSide.CE ? decision.ce() : decision.pe();
            store.candidate(sessionId, strategyId, underlying, snapshot.time(), intent.action().name(),
                    intent.side() == null ? null : intent.side().name(), intent.reason(), approved,
                    approved ? null : refusal, snapshot.spot(), CandidateContext.of(snapshot, side, lastSnapshots),
                    regimeWriter == null ? null : regimeAt.get(underlying));
        } catch (RuntimeException e) {
            log.warn("candidate not recorded ({} {} {}): {}", strategyId, underlying, intent.action(), e.getMessage());
        }
    }

    /**
     * Risk v13 (A-071): the refusal when this strategy's last {@code max_consecutive_losses} closed trades on this
     * underlying today all lost (a straddle's legs, opened together, count as one trade); null when entries may go on.
     */
    private String losingStreakRefusal(String strategyId, String underlying) {
        int max = risk.limits().maxConsecutiveLosses();
        if (max <= 0) {
            return null;
        }
        Map<Instant, Double> tradeNet = new java.util.TreeMap<>();
        for (ManagedPosition p : oms.closedPositions()) {
            if (strategyId.equals(p.strategy()) && underlying.equals(p.underlying()) && p.openedAt() != null) {
                tradeNet.merge(p.openedAt(), p.net(), Double::sum);
            }
        }
        int streak = 0;
        List<Double> nets = new ArrayList<>(tradeNet.values());
        for (int i = nets.size() - 1; i >= 0 && nets.get(i) < 0; i--) {
            streak++;
        }
        return streak >= max ? max + " losing trades in a row on " + underlying + " today (risk v13): no new entries" : null;
    }

    private void rejected(String strategyId, String underlying, String intent, String reason) {
        store.rejection(sessionId, strategyId, underlying, intent, reason, clock.get());
        synchronized (recentRejections) {
            recentRejections.add(clock.get().atZone(MarketTime.IST).toLocalTime().withNano(0) + " " + underlying + " "
                    + intent + ": " + reason);
            if (recentRejections.size() > 20) {
                recentRejections.removeFirst();
            }
        }
    }

    // ---------------------------------------------------------------- operator actions

    /**
     * Who releases a switch on this thread (review 19 Nov 2026: every release was stored as "operator", so today's
     * 14:13 release had no name): the signed-in user for an operator release, "risk" for the application's own; read by
     * the kill switch's listener, which runs on the releasing thread.
     */
    private static final ThreadLocal<String> releasedBy = ThreadLocal.withInitial(() -> "operator");

    public void engageKillSwitch(String scope, String reason) {
        engageKillSwitch(scope, reason, "operator");
    }

    /** {@code by}: the signed-in user (the operator's name in the session's kill-switch history). */
    public void engageKillSwitch(String scope, String reason, String by) {
        killSwitch.engage(scope, reason, clock.get(), by == null || by.isBlank() ? "operator" : by);
    }

    /**
     * A-grade (A-100's definition, fixed from the 12 Oct evaluation of 118 trades): ATM IV percentile at least 50 or ATM
     * IV rising over 3 minutes, and mover breadth at least +50 for a call (at most -50 for a put). Unknown fails.
     */
    static boolean aGrade(FeatureSnapshot s, OptionSide side) {
        double pct = s.volatility().atmIvPercentile(), change = s.options().atmIvChange3m(), b = s.breadth().moverBreadth();
        boolean iv = pct >= 50 || change > 0;
        boolean breadth = side == OptionSide.CE ? b >= 50 : b <= -50;
        return iv && breadth;
    }

    /**
     * A-614 (risk v50, account.daily_loss_release_on_reentry): a strategy's same-side re-entry after its own stop (entry
     * reason *_REENTRY_*) uses the day's daily-loss release (daily_loss_releases_per_day, raising the limit by
     * daily_loss_release_raise_pct of equity), so the trend a stop shook it out of can still be caught; everything else
     * stays refused.
     */
    private boolean reentryReleaseDailyLoss(String reason, OptionSide side, String strategyId, String underlying, LocalTime time) {
        if (!settings.risk().dailyLossReleaseOnReentry() || reason == null || !reason.contains("_REENTRY_")
                || risk.dailyLossReleasesLeft() <= 0 || !(oms.dayPnl() > -risk.dailyLossLimitAfterRelease())) {
            return false;
        }
        String scope = "ACCOUNT:" + settings.account();
        if (!risk.releaseDailyLoss()) {
            return false;
        }
        releasedBy.set("risk");
        try {
            killSwitch.release(scope);
        } finally {
            releasedBy.remove();
        }
        log.warn("{} {} {} {}: re-entry, daily-loss kill switch RELEASED by the application (day {}, limit now {}, "
                        + "releases left {})", time, underlying, strategyId, side, Math.round(oms.dayPnl()),
                Math.round(risk.dailyLossLimit()), risk.dailyLossReleasesLeft());
        return true;
    }

    /**
     * risk v16 (A-101): the application releases the daily-loss switch itself for an A-grade entry, once a day, raising
     * the day's limit by 10 % of equity; only when that raise leaves room for the day's loss so far.
     */
    private boolean autoReleaseDailyLoss(FeatureSnapshot snapshot, OptionSide side, String strategyId, String underlying,
                                         LocalTime time) {
        if (!settings.risk().dailyLossAutoRelease() || risk.dailyLossReleasesLeft() <= 0 || !aGrade(snapshot, side)
                || !(oms.dayPnl() > -risk.dailyLossLimitAfterRelease())) {
            return false;
        }
        String scope = "ACCOUNT:" + settings.account();
        if (!risk.releaseDailyLoss()) {
            return false;
        }
        releasedBy.set("risk");
        try {
            killSwitch.release(scope);
        } finally {
            releasedBy.remove();
        }
        log.warn("{} {} {} {}: A-grade entry, daily-loss kill switch RELEASED by the application (day {}, limit now {}, "
                        + "releases left {})", time, underlying, strategyId, side, Math.round(oms.dayPnl()),
                Math.round(risk.dailyLossLimit()), risk.dailyLossReleasesLeft());
        return true;
    }

    /** What an operator release did: the scopes released, and why a scope was kept (null when none was). */
    public record Release(List<String> released, String refused) {
    }

    /**
     * Releases {@code scope}, or every engaged switch for "ALL". A person's release of the daily-loss switch (ACCOUNT
     * scope engaged by risk) overrides the daily loss limit for the rest of the day (user, 10 Dec 2026), whatever the
     * risk file's v16 release count says; the application's own releases (A-101, A-614) keep their v16 rules.
     */
    public Release releaseKillSwitch(String scope) {
        return releaseKillSwitch(scope, "operator");
    }

    /** As {@link #releaseKillSwitch(String)}, recording {@code by} (the signed-in user) as who released each switch. */
    public Release releaseKillSwitch(String scope, String by) {
        releasedBy.set(by == null || by.isBlank() ? "operator" : by);
        try {
            return releaseScopes(scope);
        } finally {
            releasedBy.remove();
        }
    }

    private Release releaseScopes(String scope) {
        List<String> scopes = "ALL".equals(scope) ? List.copyOf(killSwitch.engaged().keySet()) : List.of(scope);
        List<String> released = new ArrayList<>();
        String refused = null;
        for (String s : scopes) {
            KillSwitch.Engagement e = killSwitch.engaged().get(s);
            if (e == null) {
                continue;
            }
            boolean dailyLoss = s.equals("ACCOUNT:" + settings.account()) && "risk".equals(e.by())
                    && e.reason() != null && e.reason().startsWith("daily loss limit");
            if (dailyLoss) {
                // user 10 Dec 2026: a person's release is always honored. Before, the switch engaged again at the next
                // entry while the day's loss was still beyond the limit (six releases undone on PAPER-1 that day).
                risk.releaseDailyLoss();                      // v16 bookkeeping only; its refusal no longer applies
                risk.overrideDailyLoss(releasedBy.get());
            }
            if (killSwitch.release(s)) {
                released.add(s);
                if (dailyLoss) {
                    log.warn("daily-loss kill switch released by {}: the daily loss limit ({}) is overridden for the rest "
                            + "of the day (day so far {})", releasedBy.get(), Math.round(risk.dailyLossLimit()),
                            oms == null ? 0 : Math.round(oms.dayPnl()));
                }
            }
        }
        return new Release(List.copyOf(released), refused);
    }

    public void exitAll(String reason) {
        synchronized (lock) {
            if (oms != null) {
                oms.exitAll(reason);
            }
        }
    }

    /**
     * Exits one strategy's position on one index (both legs of a straddle) through the order manager, as the strategy's
     * own exit would (admin exit desk, 23 Nov 2026). On the signal source (SIGNAL-1) the close is published as an EXIT
     * decision, so every follower holding the trade exits too. Returns false when nothing of it is held (or an exit is
     * already under way).
     */
    public boolean exitPosition(String strategyId, String underlying, String reason) {
        synchronized (lock) {
            if (oms == null || !oms.holds(strategyId, underlying)) {
                return false;
            }
            oms.exit(strategyId, underlying, reason);
            return true;
        }
    }

    /**
     * A replay with every strategy's orders off (user, 15 Nov 2026, chart orders in a replay): the strategies still
     * decide (their states show), nothing of theirs is entered; only the trader's chart orders trade.
     */
    public void strategiesOff(boolean off) {
        this.strategiesOff = off;
    }

    /** STARTING, RUNNING, DONE or FAILED. */
    public String runState() {
        return status;
    }

    /** True for a replay: its chart orders can be drawn. */
    public boolean chartOrdersOn() {
        return chart != null;
    }

    /** The replay's chart orders, oldest first, as the panel reads them. */
    public List<Map<String, Object>> chartOrders() {
        synchronized (lock) {
            ReplayChartOrders book = chartBook();
            book.refresh(false);
            return book.orders().stream().map(ReplayChartOrders::view).toList();
        }
    }

    public Map<String, Object> chartArm(String underlying, String side, Double entry, Double stop, Double target,
                                        Integer lots, String validUntil, String expectKind) {
        synchronized (lock) {
            return ReplayChartOrders.view(chartBook().arm(underlying, side, entry, stop, target, lots, validUntil,
                    expectKind));
        }
    }

    public Map<String, Object> chartMove(long id, Integer version, Double entry, Double stop, Double target) {
        synchronized (lock) {
            return ReplayChartOrders.view(chartBook().move(id, version, entry, stop, target));
        }
    }

    public Map<String, Object> chartCancel(long id) {
        synchronized (lock) {
            return ReplayChartOrders.view(chartBook().cancel(id));
        }
    }

    public Map<String, Object> chartExit(long id) {
        synchronized (lock) {
            return ReplayChartOrders.view(chartBook().exitNow(id));
        }
    }

    /** The ATM option a chart order on {@code underlying} would buy now, for the ticket's risk estimate. */
    public Map<String, Object> chartQuote(String underlying, String side) {
        synchronized (lock) {
            if (liveLines == null) {
                chartBook();
            }
            FeatureSnapshot snapshot = lastSnapshots.get(underlying);
            if (snapshot == null || oms == null) {
                throw new IllegalArgumentException("no " + underlying + " option chain yet");
            }
            OptionSide optionSide = OptionSide.valueOf(side);
            Contract contract = contracts.find(underlying, snapshot.options().atmStrike(), optionSide)
                    .orElseThrow(() -> new IllegalArgumentException("no quotes for the ATM " + side + " yet"));
            Map<String, Object> quote = new LinkedHashMap<>();
            quote.put("symbol", contract.symbol());
            quote.put("lotSize", contract.lotSize());
            double ask = oms.ask(contract);
            quote.put("ask", Double.isFinite(ask) ? ask : null);
            quote.put("bid", null);
            double spot = lastIndexPrice.getOrDefault(underlying, Double.NaN);
            quote.put("spot", Double.isFinite(spot) ? spot : null);
            return quote;
        }
    }

    private ReplayChartOrders chartBook() {
        if (chart == null) {
            throw new IllegalStateException("chart orders in this service are the live engine's; this one is for replays");
        }
        if (oms == null) {
            throw new IllegalStateException("the replay has not started yet");
        }
        return chart;
    }

    /** A chart line's or chart order's buy: the position (null when refused) and what it was bought at. */
    private record ChartBuy(ManagedPosition position, Contract contract, double ask, double stopPct, String refused) {
    }

    /**
     * Buys the ATM {@code side} of {@code underlying} for a chart trade of {@code strategy} on this session's paper
     * account, with the premium stop resting under the index stop (plan 2026-11-14 section 2.3). Called under
     * {@link #lock}.
     */
    private ChartBuy chartBuy(String strategy, String underlying, String side, int lots,
                              com.autotrade.execution.ChartLines.Lines lines) {
        FeatureSnapshot snapshot = lastSnapshots.get(underlying);
        if (snapshot == null || !(snapshot.options().atmStrike() > 0)) {
            return new ChartBuy(null, null, Double.NaN, Double.NaN, "no " + underlying + " option chain yet");
        }
        OptionSide optionSide = OptionSide.valueOf(side);
        var contract = contracts.find(underlying, snapshot.options().atmStrike(), optionSide);
        if (contract.isEmpty()) {
            return new ChartBuy(null, null, Double.NaN, Double.NaN, "no quotes for the ATM " + side + " yet");
        }
        double ask = oms.ask(contract.get());
        double stopPct = com.autotrade.execution.ChartLines.safetyStopPct(lines, ask);
        LocalTime time = clock.get().atZone(MarketTime.IST).toLocalTime();
        RiskDecision result = oms.enter(strategy, underlying, optionSide, contract.get(), lots, "CHART",
                new MarketContext(time, snapshot.secondsSinceSpot(), snapshot.secondsSinceOption()), stopPct);
        log.info("{} {} {} BUY {} {} lot(s) {} (safety stop {} %)", time.withNano(0), underlying, strategy,
                contract.get().symbol(), lots, result.approved() ? "APPROVED" : "REJECTED: " + result.reason(), stopPct);
        if (!result.approved()) {
            return new ChartBuy(null, contract.get(), ask, stopPct, result.reason());
        }
        ManagedPosition position = oms.livePositions().stream()
                .filter(p -> strategy.equals(p.strategy()) && underlying.equals(p.underlying()))
                .findFirst().orElse(null);
        return new ChartBuy(position, contract.get(), ask, stopPct, position == null ? "the buy was not placed" : null);
    }

    // ---- the live set's chart lines (plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1) ----

    /**
     * Attaches the live set's chart lines to this live session (before {@link #run}); {@code ownerTenant}: the tenant
     * whose chart-line kill switch stops them (null: none known).
     */
    void chartLines(com.autotrade.execution.ChartLineStore store, Long ownerTenant) {
        if (settings.mode() != Mode.PAPER_LIVE) {
            throw new IllegalStateException("the live set's chart lines run in a live session only");
        }
        LocalTime syntheticFrom = chartLineConfig().map(com.autotrade.strategy.egb.ChartLineConfig::syntheticFrom)
                .orElse(LocalTime.of(15, 15));
        this.liveLines = new LiveChartLines(new LineDesk(), store, settings.account(), settings.session(), ownerTenant,
                syntheticFrom);
    }

    /** True when this live session trades the live set's chart lines. */
    public boolean chartLinesOn() {
        return liveLines != null;
    }

    /** Reads the day's lines now and applies them (the API pokes after every write). */
    public void chartLinesReload() {
        LiveChartLines lines = liveLines;
        if (lines == null || oms == null) {
            return;
        }
        List<com.autotrade.execution.ChartLineStore.Line> rows = lines.load();
        synchronized (lock) {
            try {
                lines.apply(rows);
            } catch (RuntimeException e) {                     // the 1 s heartbeat tries again
                log.warn("chart lines not applied: {}", e.toString());
            }
        }
    }

    /** When this session last read the lines (null: not yet, or no lines here). */
    public Instant chartLinesLastLoad() {
        LiveChartLines lines = liveLines;
        return lines == null ? null : lines.lastLoad();
    }

    /** The chart-line positions this session holds now, by line id. */
    public Map<Long, ManagedPosition> chartLinePositions() {
        LiveChartLines lines = liveLines;
        if (lines == null) {
            return Map.of();
        }
        synchronized (lock) {
            return lines.positions();
        }
    }

    /** The session's latest index print, NaN before the first. */
    public double indexPrice(String underlying) {
        synchronized (lock) {
            return lastIndexPrice.getOrDefault(underlying, Double.NaN);
        }
    }

    /** True when the owner turned {@code strategyId} OFF (V35). */
    public boolean strategyOff(String strategyId) {
        return switchedOff.get().contains(strategyId);
    }

    /** The chart-line strategy file this session runs (its slot's), empty when chart-line is not in its set. */
    public java.util.Optional<com.autotrade.strategy.egb.ChartLineConfig> chartLineConfig() {
        return settings.strategies().stream().filter(f -> f instanceof com.autotrade.strategy.egb.ChartLineFactory)
                .map(f -> ((com.autotrade.strategy.egb.ChartLineFactory) f).config()).findFirst();
    }

    /** The session's last new entry (its risk file's no_new_entries_after; CAS entries aside). */
    public LocalTime lastEntry() {
        return settings.risk().noNewEntriesAfter();
    }

    /** The trading underlyings of this session. */
    public List<String> tradeUnderlyings() {
        return settings.tradeUnderlyings();
    }

    /** This session's account label (PAPER-1, SIGNAL-1). */
    public String accountLabel() {
        return settings.account();
    }

    /**
     * V60: the index level at which the line's stop sells (ChartLines: the first tick at least the buffer beyond the stop
     * line), the level a follower's own index stop watches.
     */
    static double indexStop(com.autotrade.execution.ChartLineStore.Line line) {
        return line.stop() - line.lines().dir() * line.buffer();
    }

    /** What SIGNAL-1 publishes when a held line's stop moves (V59 RESTOP). */
    record LineRestop(Map<String, Double> context, String reason, String key) {
    }

    /**
     * A moved stop line as a follower's premium stop: {@link com.autotrade.execution.ChartLines#safetyStopPct} of the new
     * lines at the signal's own entry premium (each follower applies the % to its own entry), once per line version.
     */
    static LineRestop lineRestop(com.autotrade.execution.ChartLineStore.Line line, double entryPremium) {
        double stopPct = com.autotrade.execution.ChartLines.safetyStopPct(line.lines(), entryPremium);
        Map<String, Double> context = new HashMap<>();
        context.put("stop_pct", stopPct);
        context.put("chart_line_id", (double) line.id());
        context.put("line_live", "LIVE".equals(line.mode()) ? 1.0 : 0.0);
        context.put("index_stop", indexStop(line));            // V60: the follower's index stop moves too
        return new LineRestop(Map.copyOf(context), "chart #" + line.id() + " stop " + line.stop(),
                "chart:" + line.id() + ":" + line.version() + ":RESTOP");
    }

    /** What SIGNAL-1 publishes for a chart line's entry (plan 2026-11-28, 4.4). */
    record LineEntry(int lots, double budget, Map<String, Double> context, String reason, String key) {
    }

    /**
     * A chart line's published entry: the lots the order book allows (risk v12 participation, {@code capQuantity}), the
     * model's own spend as the budget (lots x lot size x ask: a follower takes the same share of its equity), the
     * sizing context (no {@code budget:<strategy>} set budgets: plan 4.4) and the line's own once-only key.
     */
    static LineEntry lineEntry(com.autotrade.execution.ChartLineStore.Line line, Contract contract, double ask,
                               double stopPct, long capQuantity) {
        long cap = capQuantity / contract.lotSize();
        Map<String, Double> context = new HashMap<>();
        context.put("strategy_lots", (double) line.lots());
        context.put("intended_lots", (double) line.lots());
        context.put("liquidity_lots", cap >= Long.MAX_VALUE / contract.lotSize() ? Double.NaN : cap);
        context.put("stop_pct", stopPct);
        context.put("chart_line_id", (double) line.id());
        context.put("line_live", "LIVE".equals(line.mode()) ? 1.0 : 0.0);   // D2: the followers' FanOut and check read it
        context.put("index_stop", indexStop(line));            // V60: the follower's own index stop
        String reason = "chart #" + line.id() + " " + line.kind() + " " + line.entry() + " (" + line.side() + ")";
        return new LineEntry((int) Math.min(line.lots(), cap), line.lots() * (double) contract.lotSize() * ask,
                Map.copyOf(context), reason, "chart:" + line.id() + ":ENTER");
    }

    /** The session's clock, prices, paper account and switch, lent to its chart lines (called under {@link #lock}). */
    private final class LineDesk implements LiveChartLines.Desk {

        @Override
        public Instant now() {
            return clock.get();
        }

        @Override
        public double spot(String underlying) {
            return lastIndexPrice.getOrDefault(underlying, Double.NaN);
        }

        @Override
        public LiveChartLines.Bought buy(com.autotrade.execution.ChartLineStore.Line line) {
            String strategy = com.autotrade.execution.ChartLineStore.STRATEGY;
            ChartBuy bought = chartBuy(strategy, line.underlying(), line.side(), line.lots(), line.lines());
            if (bought.position() == null || signals == null) {
                return new LiveChartLines.Bought(bought.position(), bought.refused(), null);
            }
            // SIGNAL-1: the entry reaches the followers like any strategy's; its key is the line's, so a restarted
            // session can never publish the same line's entry twice. The model's own spend is the budget: a follower
            // takes the same share of its equity. No budget:<strategy> set budgets (plan 4.4).
            Contract contract = bought.contract();
            LineEntry entry = lineEntry(line, contract, bought.ask(), bought.stopPct(),
                    oms.participationCapQuantity(contract));
            String key = signals.enteredOnce(clock.get(), strategy, line.underlying(), OptionSide.valueOf(line.side()),
                    contract, bought.ask(), entry.budget(), entry.lots(), "CHART", entry.reason(), entry.context(),
                    entry.key());
            return new LiveChartLines.Bought(bought.position(), null, key);
        }

        @Override
        public void exit(String underlying, String reason) {
            oms.exit(com.autotrade.execution.ChartLineStore.STRATEGY, underlying, reason);
        }

        @Override
        public String restop(com.autotrade.execution.ChartLineStore.Line line, ManagedPosition position) {
            if (signals == null || position.boughtQuantity() == 0) {
                return null;                                  // PAPER-1: its own index stop line already moved
            }
            LineRestop r = lineRestop(line, position.averageCost());
            return signals.restopped(clock.get(), com.autotrade.execution.ChartLineStore.STRATEGY, line.underlying(),
                    position.side(), position.contract(), position.lastBid(), position.lots(), r.reason(), r.context(),
                    r.key());
        }

        @Override
        public boolean switchedOff() {
            return switchedOff.get().contains(com.autotrade.execution.ChartLineStore.STRATEGY);
        }
    }

    /** The replay's clock, prices and paper account, lent to its chart orders (called under {@link #lock}). */
    private final class ChartDesk implements ReplayChartOrders.Desk {

        @Override
        public Instant now() {
            return clock.get();
        }

        @Override
        public double spot(String underlying) {
            return lastIndexPrice.getOrDefault(underlying, Double.NaN);
        }

        @Override
        public ReplayChartOrders.Bought buy(String underlying, String side, int lots,
                                            com.autotrade.execution.ChartLines.Lines lines) {
            ChartBuy bought = chartBuy(ReplayChartOrders.STRATEGY, underlying, side, lots, lines);
            return new ReplayChartOrders.Bought(bought.position(), bought.refused());
        }

        @Override
        public void exit(String underlying, String reason) {
            oms.exit(ReplayChartOrders.STRATEGY, underlying, reason);
        }
    }

    public long sessionId() {
        return sessionId;
    }

    public List<Map<String, Object>> orders() {
        return store.orders(sessionId);
    }

    public Map<String, Object> status() {
        synchronized (lock) {
            Map<String, Object> status = new LinkedHashMap<>();
            if (oms == null) {
                status.put("status", this.status);
                return status;
            }
            status.put("session", sessionId);
            status.put("status", this.status);
            status.put("mode", settings.mode());
            status.put("date", settings.session().toString());
            status.put("account", settings.account());
            // the exit desk's book choice (25 Nov 2026): a signal source's close reaches every follower, LIVE and paper
            status.put("signalSource", signals != null);
            status.put("feed", feed.name());
            status.put("events", events.get());
            Instant last = feed.lastEventTime();
            status.put("lastEvent", last == null ? null : last.atZone(MarketTime.IST).toLocalTime().toString());
            // the lag of a running live session only: after its stop the feed is closed on purpose (no lag to show)
            status.put("feedLagSeconds", last == null || settings.mode() == Mode.PAPER_REPLAY || !"RUNNING".equals(this.status) ? null
                    : Duration.between(last, Instant.now()).toMillis() / 1000.0);
            status.put("dayPnl", Math.round(oms.dayPnl()));
            status.put("capital", Math.round(settings.risk().capital()));
            status.put("startingCapital", Math.round(settings.risk().startingCapital()));
            status.put("dailyLossLimit", Math.round(risk.dailyLossLimit()));          // v16: raised by an operator release
            status.put("dailyLossReleasesLeft", risk.dailyLossReleasesLeft());
            status.put("dailyLossReleaseRaisePct", settings.risk().dailyLossReleaseRaisePct());
            status.put("dailyLossAutoRelease", settings.risk().dailyLossAutoRelease());
            if (risk.dailyLossOverriddenBy() != null) {                              // a person's release, 10 Dec 2026
                status.put("dailyLossOverriddenBy", risk.dailyLossOverriddenBy());
            }
            status.put("budgetScale", Math.round(settings.risk().budgetScale() * 100) / 100.0);
            status.put("killSwitches", killSwitch.engaged().keySet());
            List<Map<String, Object>> positions = new ArrayList<>();
            for (ManagedPosition position : oms.livePositions()) {
                positions.add(position(position));
            }
            status.put("openPositions", positions);
            List<Map<String, Object>> closed = new ArrayList<>();
            for (ManagedPosition position : oms.closedPositions()) {
                closed.add(position(position));
            }
            status.put("closedPositions", closed);
            Map<String, Object> stages = new LinkedHashMap<>();
            lastDecisions.forEach((key, decision) -> {
                String underlying = decision.underlying();
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("time", decision.time().atZone(MarketTime.IST).toLocalTime().toString());
                view.put("spot", lastSpot.getOrDefault(underlying, Double.NaN));
                view.put("CE", sideSummary(decision.ce()));
                view.put("PE", sideSummary(decision.pe()));
                view.put("state", decision.state());
                FeatureSnapshot snapshot = lastSnapshots.get(underlying);
                if (snapshot != null) {
                    view.put("volatility", volatilityPanel(snapshot));
                    view.put("cas", casPanel(snapshot));
                }
                stages.put(key, view);
            });
            status.put("strategy", stages);
            synchronized (recentRejections) {
                status.put("recentRejections", List.copyOf(recentRejections));
            }
            return status;
        }
    }

    /** The design's VOL REGIME panel: its inputs as the snapshot measured them (finite values only). */
    private static Map<String, Object> volatilityPanel(FeatureSnapshot s) {
        Map<String, Object> panel = new LinkedHashMap<>();
        put(panel, "dte", s.regime().dteTradingDays());
        put(panel, "minutesToExpiry", s.regime().minutesToExpiryClose());
        put(panel, "atmIvPct", s.options().atmIv() * 100);
        put(panel, "ivPercentile", s.volatility().atmIvPercentile());
        put(panel, "ivTrend", s.volatility().ivTrend());
        put(panel, "vix", s.volatility().vix());
        put(panel, "vixPercentile252d", s.volatility().vixPercentile252d());
        put(panel, "vixChange15m", s.volatility().vixChange15m());
        put(panel, "realizedVolPct", s.volatility().realizedVol() * 100);
        put(panel, "realizedVolPercentile", s.volatility().realizedVolPercentile());
        put(panel, "atrPercentile", s.volatility().atrPercentile());
        put(panel, "futuresRvol", s.futures().rvolTod());
        // the dealer-gamma proxy (A-471) for the index tape's GEX chip: context only, no strategy reads it from here.
        // Three decimals, not put's two: obc-v31 vetoes PE bursts above 0.06, and 0.055 rounded to 0.06 would hide that.
        double gex = s.options().gexShare();
        if (Double.isFinite(gex)) {
            panel.put("gexShare", Math.round(gex * 1000) / 1000.0);
        }
        put(panel, "expectedMoveRemaining", s.regime().expectedMoveRemaining());
        put(panel, "event", s.regime().marketEvent());
        return panel;
    }

    /** The design's CAS panel (from 15:15). */
    private static Map<String, Object> casPanel(FeatureSnapshot s) {
        Map<String, Object> panel = new LinkedHashMap<>();
        put(panel, "phase", s.cas().feedPhase());
        put(panel, "indicative", s.cas().indicativeIndex());
        put(panel, "reference", s.cas().referenceIndex());
        put(panel, "iepPressurePct", s.cas().weightedIepReturnPct());
        put(panel, "imbalance", s.cas().weightedImbalance());
        put(panel, "breadthPct", s.cas().casBreadthPct());
        put(panel, "top3", s.cas().topConcentration());
        put(panel, "futuresVsIndicative", s.cas().futuresVsIndicative());
        put(panel, "liquidityPercentile", s.cas().auctionLiquidityPercentile());
        put(panel, "coveragePct", s.cas().constituentCoveragePct());
        return panel;
    }

    private static void put(Map<String, Object> panel, String key, Object value) {
        if (value instanceof Double d && !Double.isFinite(d)) {
            return;
        }
        if (value != null) {
            panel.put(key, value instanceof Double d ? Math.round(d * 100) / 100.0 : value);
        }
    }

    private static String sideSummary(com.autotrade.strategy.SideView view) {
        return view.stage() + " early " + Math.round(view.earlyScore()) + " confirm " + Math.round(view.confirmScore())
                + " runner " + Math.round(view.runnerScore())
                + (Double.isNaN(view.casScore()) ? "" : " cas " + Math.round(view.casScore()));
    }

    private Map<String, Object> position(ManagedPosition p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("underlying", p.underlying());
        m.put("strategy", p.strategy());
        m.put("leg", p.leg());
        m.put("side", p.side());
        m.put("symbol", p.contract().symbol());
        m.put("state", p.state());
        m.put("quantity", p.quantity());
        m.put("boughtQuantity", p.boughtQuantity());
        m.put("lotSize", p.contract().lotSize());
        boolean shortLeg = p.direction() == ManagedPosition.Direction.SHORT;          // A-358
        m.put("direction", p.direction().name());
        m.put("averageCost", Math.round(p.averageCost() * 100) / 100.0);
        m.put("premiumPaid", Math.round(p.averageCost() * p.boughtQuantity()));     // a short: the credit received
        double bid = p.lastBid();
        double ask = p.lastAsk();
        m.put("bid", Double.isFinite(bid) ? bid : null);
        m.put("ask", Double.isFinite(ask) ? ask : null);
        double mark = shortLeg ? ask : bid;
        m.put("value", p.quantity() > 0 && Double.isFinite(mark) ? Math.round(mark * p.quantity()) : null);
        m.put("unrealised", Math.round(p.unrealised()));
        m.put("realised", Math.round(p.realised()));
        m.put("costs", Math.round(p.costs()));
        // closed: the average exit from the realised P&L over everything bought (a short: everything sold, bought back)
        m.put("exitPrice", p.quantity() == 0 && p.boughtQuantity() > 0
                ? Math.round((shortLeg ? p.averageCost() - p.realised() / p.boughtQuantity()
                        : p.averageCost() + p.realised() / p.boughtQuantity()) * 100) / 100.0 : null);
        double[] bracket = oms.bracket(p.strategy(), p.underlying());   // a straddle's, or a single leg's (A-283)
        m.put("targetPct", bracket == null || !Double.isFinite(bracket[0]) ? null : bracket[0]);
        m.put("stopPct", bracket == null || !Double.isFinite(bracket[1]) ? null : bracket[1]);
        m.put("stages", p.stages());
        m.put("net", Math.round(p.net()));
        m.put("exitReason", p.exitReason());
        m.put("opened", p.openedAt() == null ? null : p.openedAt().atZone(MarketTime.IST).toLocalTime().withNano(0).toString());
        m.put("closed", p.closedAt() == null ? null : p.closedAt().atZone(MarketTime.IST).toLocalTime().withNano(0).toString());
        return m;
    }

    private Map<String, Object> summary() {
        Map<String, Object> summary = new LinkedHashMap<>();
        List<ManagedPosition> closed = oms.closedPositions();
        summary.put("events", events.get());
        summary.put("positions", closed.size());
        summary.put("wins", closed.stream().filter(p -> p.net() > 0).count());
        summary.put("net", Math.round(oms.dayPnl()));
        summary.put("costs", Math.round(closed.stream().mapToDouble(ManagedPosition::costs).sum()));
        summary.put("stillOpen", oms.livePositions().size());
        summary.put("killSwitches", killSwitch.engaged().keySet());
        summary.put("reconciled", oms.reconcile());
        return summary;
    }

    /** Persists OMS activity and keeps the operator-facing rejection list. */
    private final class StoreListener implements OmsListener {
        @Override
        public void orderSent(ManagedPosition position, String role, OrderRequest request) {
            store.order(sessionId, position, role, request, clock.get());
        }

        @Override
        public void orderUpdated(ManagedPosition position, String role, OrderUpdate update) {
            store.orderEvent(update);
            if (update.isFill()) {
                log.info("{} {} {} {} filled {} @ {} ({})", update.time().atZone(MarketTime.IST).toLocalTime().withNano(0),
                        position.underlying(), role, position.contract().symbol(), update.lastFillQuantity(),
                        update.lastFillPrice(), update.status());
            }
        }

        @Override
        public void entryComplete(ManagedPosition position) {
            if (replayControl != null) {                       // a paced replay's "pause after the next entry"
                replayControl.filled("ENTRY", position.contract().symbol());
            }
        }

        @Override
        public void rejected(String strategyId, String underlying, String intent, String reason) {
            TradingSession.this.rejected(strategyId, underlying, intent, reason);
        }

        @Override
        public void closed(ManagedPosition position) {
            store.position(sessionId, position);
            if (replayControl != null && position.boughtQuantity() > 0) {   // "pause after the next exit": the position is flat
                replayControl.filled("EXIT", position.contract().symbol());
            }
            if (signals != null) {
                signals.closed(position);
            }
            log.info("{} {} {} closed: {} net ₹{}", position.closedAt().atZone(MarketTime.IST).toLocalTime().withNano(0),
                    position.underlying(), position.contract().symbol(), position.exitReason(), Math.round(position.net()));
        }

        @Override
        public void alert(String message) {
            log.error("ALERT {}", message);
        }
    }
}
