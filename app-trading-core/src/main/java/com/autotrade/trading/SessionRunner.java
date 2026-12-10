package com.autotrade.trading;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.build.CodeVersion;
import com.autotrade.core.time.MarketTime;
import com.autotrade.features.config.FeatureConfig;
import com.autotrade.features.time.SessionClock;
import com.autotrade.instruments.InstrumentMaster;
import com.autotrade.instruments.InstrumentStore;
import com.autotrade.instruments.UpstoxInstrumentFile;
import com.autotrade.md.live.LiveFeed;
import com.autotrade.md.live.ReplayAsLiveFeed;
import com.autotrade.md.live.ZtTailFeed;
import com.autotrade.md.zt.ZtReadOnlyDataSource;
import com.autotrade.core.history.SessionHistory;
import com.autotrade.core.history.CombinedSessionHistory;
import com.autotrade.core.history.IndexWeightFiles;
import com.autotrade.md.store.LiveCapture;
import com.autotrade.md.store.BarSessionHistory;
import com.autotrade.md.store.OwnSessionHistory;
import com.autotrade.md.store.ReferenceStore;
import com.autotrade.md.store.Runs;
import com.autotrade.md.store.SnapshotWriter;
import com.autotrade.md.zt.ZtSessionHistory;
import com.autotrade.upstox.UpstoxCandles;
import com.autotrade.md.zt.ZtSessionSource;
import com.autotrade.risk.RiskLimits;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.FillModel;
import com.autotrade.strategy.Strategies;
import com.autotrade.strategy.StrategyFactory;
import com.autotrade.upstox.UpstoxFeed;
import com.autotrade.upstox.UpstoxFeeds;
import com.autotrade.upstox.UpstoxLogin;
import com.autotrade.upstox.ZtTigerTokenSource;
import com.autotrade.upstox.UpstoxToken;
import com.autotrade.upstox.UpstoxTokenStore;
import com.autotrade.upstox.UpstoxUniverse;
import com.zaxxer.hikari.HikariDataSource;

/** Builds and runs the trading session selected on the command line. */
@Component
class SessionRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SessionRunner.class);

    private static final int MAX_STARTS_PER_DAY = 3;
    private static final Duration RESTART_BACKOFF = Duration.ofMinutes(1);
    /** V35: how often a live session re-reads the owner's OFF list (a switch applies within this). */
    static final Duration OFF_READ_EVERY = Duration.ofSeconds(5);
    /**
     * How often the live capture's buffered ticks are written (23 Nov 2026; was 5 s). The LIVE routes that price orders
     * from our capture (Kotak, Upstox, Groww: CapturedQuotes) see a quote at most about this old plus the write itself.
     */
    static final Duration CAPTURE_FLUSH = Duration.ofSeconds(1);
    /** How long the session end waits for a capture flush in progress before the recorder's last one. */
    static final Duration CAPTURE_FLUSH_STOP_WAIT = Duration.ofSeconds(30);

    /** A running session and what it owns. */
    private record Running(LocalDate date, TradingSession session, Thread worker, ScheduledExecutorService timer) {
    }

    private final TradingProperties properties;
    private final DataSource target;
    private final ConfigurableApplicationContext context;
    private volatile TradingSession current;
    private volatile Running running;
    private volatile String mode = "live";
    private SessionClock calendar;
    private final Map<LocalDate, Integer> startsPerDay = new HashMap<>();
    /** Days on which the Upstox feed failed; later starts that day use the zt-tiger-v2 tail. */
    private final java.util.Set<LocalDate> upstoxFailed = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private Instant lastStart;
    /** The day a valid Upstox token was seen before the start (waitForToken), and when it was last looked for. */
    private LocalDate tokenSeenOn;
    private Instant lastTokenLook;
    private Instant lastTokenWaitLog;

    private final AlertService alerts;
    private volatile Thread shadowThread;
    private volatile LocalDate shadowTriedOn;          // the day this process finished (or found nothing left of) a shadow run
    // a shadow run that failed (a file, or the run) is retried: at most SHADOW_ATTEMPTS a day, SHADOW_RETRY apart
    static final int SHADOW_ATTEMPTS = 3;
    static final java.time.Duration SHADOW_RETRY = java.time.Duration.ofMinutes(10);
    private volatile LocalDate shadowFailedOn;
    private volatile int shadowFailures;
    private volatile Instant shadowRetryAt;

    private volatile Thread signalWorker;                 // live execution L1: the signal source alongside, if any
    /** The signal source's session alongside (SIGNAL-1), for the admin exit desk's read-only engine rows (20 Nov 2026). */
    private volatile TradingSession signalSession;
    /** A paced replay's pause / speed controls (one replay runs at a time in this service). */
    private final com.autotrade.md.live.ReplayControl replayControl = new com.autotrade.md.live.ReplayControl();

    SessionRunner(TradingProperties properties, DataSource target, ConfigurableApplicationContext context,
                  AlertService alerts) {
        this.properties = properties;
        this.target = target;
        this.context = context;
        this.alerts = alerts;
    }

    /** True on exchange trading days; false when the scheduler is off (not --mode=auto). */
    boolean tradingDay(LocalDate day) {
        return calendar != null && calendar.isTradingDay(day);
    }

    TradingSession current() {
        return current;
    }

    /**
     * The sessions running now (admin exit desk, user 20 Nov 2026): the current one (PAPER-1) and the signal source
     * alongside it (SIGNAL-1), when there is one; the engine's own positions are read from their status.
     */
    List<TradingSession> sessions() {
        List<TradingSession> out = new java.util.ArrayList<>();
        TradingSession main = current, signal = signalSession;
        if (main != null) {
            out.add(main);
        }
        if (signal != null && signal != main) {
            out.add(signal);
        }
        return out;
    }

    /**
     * A replay stopped before its day ended (Ctrl-C on bin/replay-desk, 15 Nov 2026) would stay RUNNING in trade.session,
     * and a RUNNING replay row has blocked a day's shadow run before: it is closed as STOPPED. Live sessions are left to
     * {@link #closeOrphanedLiveSessions} as before.
     */
    @jakarta.annotation.PreDestroy
    void stopUnfinishedReplay() {
        TradingSession session = current;
        if (session == null || !session.chartOrdersOn() || session.sessionId() <= 0
                || !"RUNNING".equals(session.runState())) {
            return;
        }
        try {
            new TradeStore(target).endSession(session.sessionId(), "STOPPED", Map.of(),
                    "stopped before the replay's end (the service shut down)");
            log.info("replay session {} stopped before its end: marked STOPPED", session.sessionId());
        } catch (RuntimeException e) {
            log.warn("replay session {} could not be marked STOPPED: {}", session.sessionId(), e.getMessage());
        }
    }

    /** The day of this process's replay (--mode=replay), for the replay bar's Restart. */
    private volatile LocalDate replayDay;
    /** A Restart in progress ("RESTARTING"), its failure ("FAILED: …"), or null. */
    private volatile String replayRestart;

    /**
     * The replay bar's Restart (user, 15 Nov 2026: "add a restart button in the replay bar"): ends this process's replay
     * (STOPPED, "restarted from the replay bar") if it still runs, and starts the same day again with the same settings
     * (speed, pause-at, strategies on/off), in the background: loading the day takes about a minute. Only a replay
     * started to stay up after its end (bin/replay-desk, replay-keep-serving), never a live or scheduled process.
     */
    synchronized String restartReplay() {
        if (!"replay".equals(mode) || replayDay == null
                || !context.getEnvironment().getProperty("autotrade.trading.replay-keep-serving", Boolean.class, false)) {
            throw new IllegalStateException("only a replay started with bin/replay-desk can be restarted here");
        }
        if ("RESTARTING".equals(replayRestart)) {
            throw new IllegalStateException("the replay is already restarting");
        }
        Running old = running;
        if (old != null && old.worker().isAlive() && old.session().eventsReplayed() == 0) {
            // 29 Nov 2026: a replay still opening its day sits in one database read and cannot stop; the restart then
            // failed after 2 minutes and left the desk idle. Refused until the first event (the UI disables it too)
            throw new IllegalStateException("the replay is still reading its day (no event replayed yet): Restart once "
                    + "the chart has started");
        }
        LocalDate day = replayDay;
        replayRestart = "RESTARTING";
        Thread.ofPlatform().name("replay-restart-" + day).start(() -> {
            try {
                if (old != null && old.worker().isAlive()) {
                    old.session().abandon("restarted from the replay bar");
                    if (!old.worker().join(Duration.ofMinutes(2))) {
                        throw new IllegalStateException("the running replay did not stop within 2 minutes");
                    }
                }
                Thread signalThread = signalWorker;
                if (signalThread != null && !signalThread.join(Duration.ofMinutes(2))) {
                    throw new IllegalStateException("the replay's signal source did not stop within 2 minutes");
                }
                log.info("replay {}: restarted from the replay bar", day);
                Running next = start(day, true);
                replayRestart = next == null ? "FAILED: the replay could not start (see the service log)" : null;
            } catch (Exception e) {
                log.warn("replay {} restart failed", day, e);
                replayRestart = "FAILED: " + e.getMessage();
            }
        });
        return replayRestart;
    }

    String replayRestart() {
        return replayRestart;
    }

    com.autotrade.md.live.ReplayControl replayControl() {
        return replayControl;
    }

    /** Scheduler state for the UI when no session is running. */
    Map<String, Object> schedule() {
        Map<String, Object> schedule = new LinkedHashMap<>();
        schedule.put("mode", mode);
        if ("auto".equals(mode) && calendar != null) {
            schedule.put("nextStart", nextStart(ZonedDateTime.now(MarketTime.IST)).toString());
            schedule.put("dailyWindow", properties.trading().startAt() + "-" + properties.trading().stopAfter() + " IST");
        }
        return schedule;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        mode = first(args, "mode", "live");
        switch (mode) {
            case "serve" -> log.info("serving the UI and history API only (no trading session); open http://127.0.0.1:{}",
                    context.getEnvironment().getProperty("server.port", "8095"));
            case "auto" -> {
                closeOrphanedLiveSessions();
                closeOrphanedShadowSessions();
                startScheduler();
            }
            case "surge-preview" -> {
                // SurgeAlerter prints the day's surge alerts; no session here
                log.info("surge alert preview (nothing is sent)");
                Thread.ofPlatform().start(() -> {
                    try {
                        Thread.sleep(2000);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    exit(0);
                });
            }
            case "fetch-bars" -> {
                // historical one-minute bars from Upstox into hist.candle: --from=YYYY-MM-DD --to=YYYY-MM-DD
                // [--underlyings=NIFTY,SENSEX] [--parts=index,equities,futures,options]
                LocalDate from = LocalDate.parse(first(args, "from", LocalDate.now(MarketTime.IST).minusDays(7).toString()));
                LocalDate to = LocalDate.parse(first(args, "to", LocalDate.now(MarketTime.IST).minusDays(1).toString()));
                List<String> underlyings = List.of(first(args, "underlyings", String.join(",", properties.trading().tradeUnderlyingList())).split(","));
                java.util.Set<BarFetcher.Part> parts = new java.util.LinkedHashSet<>();
                for (String p : first(args, "parts", "index,equities,futures,options").split(",")) {
                    parts.add(BarFetcher.Part.valueOf(p.trim().toUpperCase(java.util.Locale.ROOT)));
                }
                java.util.Optional<UpstoxToken> token = java.util.Optional.empty();
                if (parts.contains(BarFetcher.Part.FUTURES) || parts.contains(BarFetcher.Part.OPTIONS)) {
                    // one short-lived connection for the token (the reader role's connection cap is small)
                    try (HikariDataSource zt = ZtReadOnlyDataSource.open(new ZtReadOnlyDataSource.Settings(
                            properties.source().url(), properties.source().username(), properties.source().password(),
                            properties.source().passwordFile(), properties.source().passwordKey(), "autotrade-bars", 1))) {
                        token = upstoxToken(zt);
                    } catch (Exception e) {
                        log.warn("zt-tiger-v2 token lookup failed ({}); trying the token file", e.getMessage());
                        token = new UpstoxTokenStore(Path.of(properties.upstox().tokenFile())).valid(Instant.now());
                    }
                    log.info("Upstox token: {}", token.isPresent() ? "valid (user " + token.get().userId() + ")" : "none");
                }
                InstrumentMaster master = new InstrumentStore(target).latest(to);
                BarFetcher.Summary summary = new BarFetcher(target, Path.of(properties.upstox().instrumentDir()),
                        Path.of("config", "reference", "weights")).fetch(from, to, underlyings, parts, token, master);
                summary.candles().forEach((what, n) -> log.info("fetched {}: {} candles", what, n));
                summary.problems().forEach(problem -> log.warn("fetch: {}", problem));
                log.info("fetch-bars {}..{} done: {} candles, {} problems", from, to,
                        summary.candles().values().stream().mapToInt(Integer::intValue).sum(), summary.problems().size());
                exit(summary.problems().isEmpty() ? 0 : 2);
            }
            case "fetch-cues" -> {
                // GIFT Nifty quotes from NSE IX, once (the scheduler polls them when autotrade.cues.enabled)
                int added = new CueFetcher(new com.autotrade.md.store.ReferenceStore(target)).fetchGiftNifty();
                log.info("fetch-cues: {} new GIFT Nifty quotes stored", added);
                exit(0);
            }
            case "fetch-participant-oi" -> {
                // NSE participant-wise OI for each weekday in --from..--to (default: the last 10 days); 404 = no file
                LocalDate from = LocalDate.parse(first(args, "from", LocalDate.now(MarketTime.IST).minusDays(10).toString()));
                LocalDate to = LocalDate.parse(first(args, "to", LocalDate.now(MarketTime.IST).toString()));
                CueFetcher fetcher = new CueFetcher(new com.autotrade.md.store.ReferenceStore(target));
                int days = 0, missing = 0, failed = 0;
                for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                    if (d.getDayOfWeek().getValue() >= 6) {
                        continue;
                    }
                    try {
                        java.util.Optional<Integer> rows = fetcher.fetchParticipantOi(d);
                        if (rows.isPresent()) {
                            days++;
                            log.info("participant OI {}: {} rows", d, rows.get());
                        } else {
                            missing++;
                            log.info("participant OI {}: no file (holiday or not published)", d);
                        }
                    } catch (Exception e) {
                        failed++;
                        log.warn("participant OI {}: {}", d, e.getMessage());
                    }
                    Thread.sleep(1000);                       // a polite pace for NSE's archive
                }
                log.info("fetch-participant-oi {}..{}: {} days stored, {} without a file, {} failed", from, to, days,
                        missing, failed);
                exit(failed == 0 ? 0 : 2);
            }
            case "shadow" -> {
                // the shadow strategies on a captured day, by hand (the scheduler does this after each live session)
                LocalDate session = LocalDate.parse(first(args, "session", LocalDate.now(MarketTime.IST).toString()));
                ShadowRunner.Outcome outcome = new ShadowRunner(properties, target).run(session);
                log.info("{}", outcome.summary() == null ? "no shadow session finished" : outcome.summary());
                outcome.failed().forEach(f -> log.error("shadow failed: {}", f));
                exit(outcome.failed().isEmpty() ? 0 : 2);
            }
            case "lab-replay" -> {
                // the Phase 3 PAPER lab over own-capture days --from..--to (no PAPER-1 session, no broker)
                LocalDate from = LocalDate.parse(first(args, "from", LocalDate.now(MarketTime.IST).toString()));
                LocalDate to = LocalDate.parse(first(args, "to", from.toString()));
                exit(labReplay(from, to, first(args, "lab-file", labFile()), "memory".equals(first(args, "lab-store", "db"))));
            }
            case "lab-forward" -> {
                // the lab's forward record (10 Dec 2026): each finished session's own capture, after the close, into
                // one continuing run in the lab database; positions, arm memory and guards carry from night to night
                String from = first(args, "from", "");
                LocalDate to = LocalDate.parse(first(args, "to", LocalDate.now(MarketTime.IST).toString()));
                exit(labForward(from.isBlank() ? null : LocalDate.parse(from), to, first(args, "lab-file", labFile()),
                        first(args, "fsp-file", "")));
            }
            case "lab-unpause" -> {
                // the account holder un-pauses an arm the arm-kill paused (design 4.3): --arm=ID [--run=N for a replay;
                // default: the live run of the current lab file version, whose state is scoped LIVE:<run id>]
                String arm = first(args, "arm", "");
                String run = first(args, "run", "");
                String scope = run.isBlank()
                        ? com.autotrade.lab.JdbcLabStore.liveScope(labDb(),
                                com.autotrade.lab.LabConfig.load(Path.of(first(args, "lab-file", labFile()))).file.contentHash())
                        : "REPLAY:" + run;
                boolean done = !arm.isBlank() && scope != null && com.autotrade.lab.JdbcLabStore.unpause(labDb(), scope, arm);
                log.info("lab-unpause {} ({}): {}", arm, scope, done ? "requested; it takes effect at the next session "
                        + "start (drawdown then measured from there)" : "no paused arm with that id in that scope");
                exit(done ? 0 : 2);
            }
            case "lab-settle" -> {
                // an expired structure the lab could not settle (SETTLE_FAILED): --id=N --price=P, applied next session
                long id = Long.parseLong(first(args, "id", "0"));
                double price = Double.parseDouble(first(args, "price", "NaN"));
                boolean done = id > 0 && Double.isFinite(price) && price > 0
                        && com.autotrade.lab.JdbcLabStore.settleByHand(labDb(), id, price);
                log.info("lab-settle {} @ {}: {}", id, price, done ? "set; settled at the next session start"
                        : "no open lab structure with that id (or no valid --price)");
                exit(done ? 0 : 2);
            }
            case "lab-fsp" -> {
                // the exchange's final settlement price of an index expiry (F&O bhavcopy): --und=NIFTY --expiry=YYYY-MM-DD
                // --price=P [--source=text]. Required from 7 Dec 2026 (CAS 2.0); lab structures waiting for it settle
                // at the next session start (or the next lab-replay over that expiry)
                String und = first(args, "und", "");
                String expiry = first(args, "expiry", "");
                double price = Double.parseDouble(first(args, "price", "NaN"));
                if (und.isBlank() || expiry.isBlank() || !Double.isFinite(price) || price <= 0) {
                    log.error("lab-fsp needs --und, --expiry and a positive --price");
                    exit(2);
                    return;
                }
                com.autotrade.lab.JdbcLabStore.recordSettlement(labDb(), und, LocalDate.parse(expiry), price,
                        first(args, "source", "bhavcopy, entered by hand"));
                log.info("lab-fsp {} {} = {}: recorded", und, expiry, price);
                exit(0);
            }
            case "lab-report" -> {
                long run = Long.parseLong(first(args, "run", "0"));
                if (run <= 0) {
                    log.error("lab-report needs --run=N (lab.run.id)");
                    exit(2);
                    return;
                }
                com.autotrade.lab.LabConfig cfg = com.autotrade.lab.LabConfig.load(Path.of(first(args, "lab-file", labFile())));
                log.info("lab run {}:\n{}", run, com.autotrade.lab.Lab.report(labDb(), run,
                        cfg.arms.stream().map(com.autotrade.lab.Arm::id).toList()));
                exit(0);
            }
            case "replay" -> {
                LocalDate session = LocalDate.parse(first(args, "session", LocalDate.now(MarketTime.IST).toString()));
                replayDay = session;
                Running replay = start(session, true);
                if (replay == null) {
                    exit(0);
                    return;
                }
                replay.worker().join();
                Thread signalThread = signalWorker;                // live execution L1: let the signal source drain
                if (signalThread != null) {
                    signalThread.join();
                }
                // a replay traded by hand (bin/replay-desk) stays up after the day ends, so its trades can be looked at
                if (context.getEnvironment().getProperty("autotrade.trading.replay-keep-serving", Boolean.class, false)) {
                    log.info("replay {} {}; still serving the UI (replay-keep-serving), stop it with Ctrl-C", session,
                            replay.session().status().get("status"));
                    return;
                }
                exit("DONE".equals(replay.session().status().get("status")) ? 0 : 1);
            }
            default -> {
                LocalDate session = LocalDate.parse(first(args, "session", LocalDate.now(MarketTime.IST).toString()));
                closeOrphanedLiveSessions();
                start(session, false);
            }
        }
    }

    /** This process is the only live one for the account: any live session still RUNNING was orphaned. */
    private void closeOrphanedLiveSessions() {
        TradeStore store = new TradeStore(target);
        int closed = store.closeOrphanedLiveSessions(properties.trading().account());
        TradingProperties.SignalSource signal = properties.signalSource();
        if (signal != null && signal.on()) {                  // the signal source's live session (SIGNAL-1) too
            closed += store.closeOrphanedLiveSessions(signal.accountLabel());
        }
        if (closed > 0) {
            log.warn("marked {} live session(s) left RUNNING by an earlier crash or restart as STOPPED", closed);
        }
    }

    /**
     * Only this always-on process runs the after-close shadow replays (a by-hand --mode=shadow run is a separate
     * process: don't run one across a restart of this service), so a shadow session still RUNNING at its start was
     * cut short. Marked STOPPED, its strategy file is pending again and the scheduler resumes it (21 Oct: the 15:52
     * deploy killed shadow replay 937, which stayed RUNNING and blocked that day's shadow run).
     */
    private void closeOrphanedShadowSessions() {
        int closed = new TradeStore(target).closeOrphanedShadowSessions(ShadowRunner.ACCOUNT);
        if (closed > 0) {
            log.warn("marked {} shadow session(s) left RUNNING by an earlier crash or restart as STOPPED; "
                    + "the after-close shadow run resumes them", closed);
        }
    }

    /**
     * Always-on mode: serves the UI and starts the live session itself at {@code start-at} IST on every
     * trading day (exchange holiday file), stops it at {@code stop-after}, and after a restart during
     * market hours starts it again at once (the live engine never trades on stale catch-up data).
     */
    private void startScheduler() throws Exception {
        TradingProperties.Trading t = properties.trading();
        calendar = new SessionClock(FeatureConfig.from(ThresholdConfig.load(Path.of(t.featuresFile())),
                com.autotrade.features.config.ExchangeFiles.load(t.exchangeFile()).latest()));
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                runnable -> Thread.ofPlatform().name("session-scheduler").daemon(true).unstarted(runnable));
        scheduler.scheduleWithFixedDelay(safe(this::tick), 0, 20, TimeUnit.SECONDS);
        log.info("scheduler on: live PAPER sessions {}-{} IST on trading days; next start {}", t.startAt(), t.stopAfter(),
                nextStart(ZonedDateTime.now(MarketTime.IST)));
    }

    private synchronized void tick() {
        ZonedDateTime now = ZonedDateTime.now(MarketTime.IST);
        LocalDate today = now.toLocalDate();
        LocalTime time = now.toLocalTime();
        LocalTime startAt = LocalTime.parse(properties.trading().startAt());
        LocalTime stopAfter = LocalTime.parse(properties.trading().stopAfter());
        boolean window = calendar.isTradingDay(today) && !time.isBefore(startAt) && time.isBefore(stopAfter);
        shadowAfterClose(today, time, stopAfter);
        dailySummaryAfterClose(today, time, stopAfter);
        Running active = running;
        boolean alive = active != null && active.worker().isAlive();
        if (!window || alive) {
            return;
        }
        boolean todayDone = active != null && active.date().equals(today)
                && "DONE".equals(active.session().status().get("status"));
        int starts = startsPerDay.getOrDefault(today, 0);
        boolean backoff = lastStart != null && Duration.between(lastStart, Instant.now()).compareTo(RESTART_BACKOFF) < 0;
        if (todayDone || starts >= MAX_STARTS_PER_DAY || backoff) {
            return;
        }
        if (waitForToken(today, time)) {
            return;                                         // not an attempt: the start waits for the token
        }
        startsPerDay.merge(today, 1, Integer::sum);
        lastStart = Instant.now();
        log.info("scheduler: starting today's live session (attempt {} of {})", starts + 1, MAX_STARTS_PER_DAY);
        try {
            start(today, false);
        } catch (Exception e) {
            log.error("scheduler: could not start today's session: {}", e.getMessage(), e);
        }
    }

    /** Until when an early start waits for zt-tiger-v2's Upstox token; from then it starts as before (the zt tail). */
    static final LocalTime TOKEN_WAIT_UNTIL = LocalTime.of(9, 0);
    /** How often the waiting start looks for the token (one short zt connection and one Upstox profile call each). */
    static final Duration TOKEN_LOOK_EVERY = Duration.ofMinutes(1);

    /**
     * Whether an early start (start-at before 09:00) still waits for the Upstox token (user 20 Nov 2026, start at 07:30):
     * a session started without a valid token runs the whole day on the zt-tiger-v2 tail ({@link #start}), and zt's
     * Upstox sign-in is done by hand in the morning, often after 07:30. Waits only before {@link #TOKEN_WAIT_UNTIL}
     * and only for the Upstox feed; a failed look counts as no token (zt not up yet).
     */
    static boolean waitsForToken(String feed, LocalTime time, boolean tokenSeenToday) {
        return "upstox".equals(feed) && time.isBefore(TOKEN_WAIT_UNTIL) && !tokenSeenToday;
    }

    private boolean waitForToken(LocalDate today, LocalTime time) {
        if (!waitsForToken(properties.trading().feed(), time, today.equals(tokenSeenOn))) {
            return false;
        }
        Instant now = Instant.now();
        if (lastTokenLook != null && Duration.between(lastTokenLook, now).compareTo(TOKEN_LOOK_EVERY) < 0) {
            return true;
        }
        lastTokenLook = now;
        boolean valid = false;
        try (HikariDataSource zt = ZtReadOnlyDataSource.open(new ZtReadOnlyDataSource.Settings(
                properties.source().url(), properties.source().username(), properties.source().password(),
                properties.source().passwordFile(), properties.source().passwordKey(), "autotrade-token-wait", 1))) {
            valid = upstoxToken(zt).isPresent();
        } catch (Exception e) {
            log.warn("scheduler: the Upstox token look failed ({})", e.getMessage());
        }
        if (valid) {
            tokenSeenOn = today;
            log.info("scheduler: Upstox token valid; starting today's live session");
            return false;
        }
        if (lastTokenWaitLog == null || Duration.between(lastTokenWaitLog, now).compareTo(Duration.ofMinutes(10)) >= 0) {
            lastTokenWaitLog = now;
            log.info("scheduler: waiting for zt-tiger-v2's Upstox token (sign in to Upstox in zt); starts anyway at {}",
                    TOKEN_WAIT_UNTIL);
        }
        return true;
    }

    /**
     * Shadow mode: once today's live session is DONE (5 minutes after stop-after), the shadow strategies replay
     * the day from own capture on account SHADOW-1, and the result is sent with the alerts. Each strategy file runs
     * once per day: after a restart only the files without a finished session run. A run with failed files (or one that
     * failed outright) is retried for the files still pending, at most {@link #SHADOW_ATTEMPTS} times a day and
     * {@link #SHADOW_RETRY} apart, so a file that cannot start is neither lost for the day nor retried every minute.
     * Runs on its own thread; never touches the live session.
     */
    private void shadowAfterClose(LocalDate today, LocalTime time, LocalTime stopAfter) {
        List<String> files = properties.trading().shadowStrategyFiles();
        if (files == null || files.isEmpty() || !calendar.isTradingDay(today) || time.isBefore(stopAfter.plusMinutes(5))
                || today.equals(shadowTriedOn) || (shadowThread != null && shadowThread.isAlive())) {
            return;
        }
        if (today.equals(shadowFailedOn) && (shadowFailures >= SHADOW_ATTEMPTS || Instant.now().isBefore(shadowRetryAt))) {
            return;
        }
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(target);
        Integer liveDone = jdbc.queryForObject("select count(*) from trade.session where mode = 'PAPER_LIVE' "
                + "and account = ? and session_date = ? and status = 'DONE'", Integer.class, properties.trading().account(),
                today);                                             // PAPER-1's session, not the signal source's
        if (liveDone == null || liveDone == 0) {
            return;
        }
        ShadowRunner shadow = new ShadowRunner(properties, target);
        List<String> pending = shadow.pending(today);
        if (pending.isEmpty()) {
            shadowTriedOn = today;
            return;
        }
        if (pending.size() < files.size()) {
            log.info("shadow run for {} resumes {} of {} strategy files: {}", today, pending.size(), files.size(), pending);
        }
        shadowThread = Thread.ofPlatform().name("shadow-" + today).start(() -> {
            List<String> failed;
            try {
                ShadowRunner.Outcome outcome = shadow.run(today, pending);
                if (outcome.summary() != null) {
                    alerts.info(outcome.summary());
                }
                failed = outcome.failed();
            } catch (Exception e) {
                log.warn("shadow run for {} failed: {}", today, e.getMessage(), e);
                failed = List.of(String.valueOf(e.getMessage()));
            }
            if (failed.isEmpty()) {
                shadowTriedOn = today;
                return;
            }
            int attempt = today.equals(shadowFailedOn) ? shadowFailures + 1 : 1;
            shadowFailedOn = today;
            shadowFailures = attempt;
            shadowRetryAt = Instant.now().plus(SHADOW_RETRY);
            alerts.raise("shadow", AlertService.Level.WARN, "Shadow run for " + today + ", attempt " + attempt + " of "
                    + SHADOW_ATTEMPTS + ": " + failed.size() + " failed (" + String.join("; ", failed) + ")"
                    + (attempt < SHADOW_ATTEMPTS ? "; retrying the pending files in " + SHADOW_RETRY.toMinutes() + " min" : "; no more retries today"));
        });
    }

    /**
     * The daily P&amp;L summary to Telegram (admin and group), once per trading day after today's live session is DONE
     * (5 minutes after stop-after). A marker file under .local/daily-summary keeps it to one message a day, also after
     * a restart.
     */
    private void dailySummaryAfterClose(LocalDate today, LocalTime time, LocalTime stopAfter) {
        if (!calendar.isTradingDay(today) || time.isBefore(stopAfter.plusMinutes(5))) {
            return;
        }
        Path marker = Path.of(".local", "daily-summary", today + ".sent");
        if (java.nio.file.Files.exists(marker)) {
            return;
        }
        try {
            String text = new DailySummary(target).build(properties.trading().account(), today);
            if (text == null) {
                return;     // no finished live session today (yet)
            }
            alerts.dailySummary(text);
            java.nio.file.Files.createDirectories(marker.getParent());
            java.nio.file.Files.writeString(marker, java.time.Instant.now().toString());
        } catch (Exception e) {
            log.warn("daily summary for {} failed: {}", today, e.getMessage(), e);
        }
    }

    /** The next start time: today if still before the window's start, else the next trading day. */
    private ZonedDateTime nextStart(ZonedDateTime now) {
        LocalTime startAt = LocalTime.parse(properties.trading().startAt());
        LocalTime stopAfter = LocalTime.parse(properties.trading().stopAfter());
        LocalDate day = now.toLocalDate();
        if (calendar.isTradingDay(day) && now.toLocalTime().isBefore(stopAfter)) {
            return now.toLocalTime().isBefore(startAt) ? day.atTime(startAt).atZone(MarketTime.IST) : now;
        }
        do {
            day = day.plusDays(1);
        } while (!calendar.isTradingDay(day));
        return day.atTime(startAt).atZone(MarketTime.IST);
    }

    /** Builds and starts one session on a worker thread; null when {@code session} is not a trading day. */
    private Running start(LocalDate session, boolean replay) throws Exception {
        TradingProperties.Trading t = properties.trading();

        List<ThresholdConfig> strategyFiles = t.strategyFileList().stream()
                .map(file -> ThresholdConfig.load(Path.of(file))).toList();
        ThresholdConfig featuresFile = ThresholdConfig.load(Path.of(t.featuresFile()));
        // the exchange file in force on this session's date (a replay of an older day keeps that day's timings); the
        // holidays from the newest file, which carries the newest list (as the scheduler's calendar)
        com.autotrade.features.config.ExchangeFiles exchangeFiles = com.autotrade.features.config.ExchangeFiles.load(t.exchangeFile());
        ThresholdConfig exchangeFile = exchangeFiles.forSession(session);
        ThresholdConfig costsFile = ThresholdConfig.load(Path.of(t.costsFile()));
        // live execution L1: a signal-source session trades the virtual SIGNAL-1 account under signal-source.v1
        TradingProperties.SignalSource signal = properties.signalSource();
        boolean signalOn = signal != null && signal.on();
        // alongside: the signal source runs next to this session on a tee of its feed (always live; replay with tee)
        boolean alongside = signalOn && (!replay || signal.teeOn());
        boolean signalSource = signalOn && !alongside;      // replay without tee: this session is the signal source
        String account = signalSource ? signal.accountLabel() : t.account();
        ThresholdConfig riskFile = ThresholdConfig.load(Path.of(signalSource ? signal.riskFileOr() : t.riskFile()));
        FeatureConfig features = FeatureConfig.from(featuresFile, exchangeFile);
        if (!new SessionClock(FeatureConfig.from(featuresFile, exchangeFiles.latest())).isTradingDay(session)) {
            log.warn("{} is not a trading day (weekend or exchange holiday); no session", session);
            return null;
        }
        List<StrategyFactory> strategies = new ArrayList<>();
        for (ThresholdConfig file : strategyFiles) {
            StrategyFactory factory = Strategies.create(file);
            for (String section : factory.requiredFeatureSections()) {
                // a section, or a switch inside one (e.g. structure.box_minutes), which must then be on (> 0)
                boolean off = !featuresFile.has(section)
                        || featuresFile.get(section) instanceof Number n && n.doubleValue() <= 0;
                if (!off) {
                    continue;
                }
                String problem = file.sourceName() + " needs feature section '" + section + "' (features file "
                        + t.featuresFile() + " lacks it or has it off)";
                if (!(replay && t.missingFeaturesAllowed())) {
                    throw new IllegalStateException(problem);
                }
                log.warn("{}: replay runs anyway (allow-missing-features), so that part of the strategy is inert", problem);
            }
            strategies.add(factory);
        }
        // two versions of one strategy (etr-v1 and etr-v5) run under distinct ids: <id>@<version> for the later one
        List<StrategyFactory> unique = com.autotrade.strategy.VersionedFactory.unique(strategies);
        strategies.clear();
        strategies.addAll(unique);
        Map<String, String> hashes = new LinkedHashMap<>();
        List<ThresholdConfig> files = new ArrayList<>(strategyFiles);
        // every listed exchange file, not only the day's: a replay batch across a timing change (7 Dec 2026) is one run on
        // the Sessions page (its runs are keyed by these configs); the day's file follows from its date and is logged
        files.add(featuresFile);
        files.addAll(exchangeFiles.all());
        files.addAll(List.of(costsFile, riskFile));
        log.info("session {}: exchange file {}", session, exchangeFile.sourceName());
        for (ThresholdConfig file : files) {
            hashes.put(file.sourceName(), file.contentHash());
        }

        // a bar replay reads only hist.candle: no zt-tiger-v2 connection at all (and none of its connection cap)
        boolean bars = replay && t.replayFromBars();
        HikariDataSource source = bars ? null : ZtReadOnlyDataSource.open(new ZtReadOnlyDataSource.Settings(
                properties.source().url(), properties.source().username(), properties.source().password(),
                properties.source().passwordFile(), properties.source().passwordKey(), "autotrade-trading-core", 6));
        InstrumentMaster instruments = new InstrumentStore(target).latest(session);
        if (instruments.size() == 0) {
            log.warn("no contract master loaded for {}; using quote facts and default tick/freeze limits", session);
        }
        LiveFeed feed = null;
        if (replay) {
            // replay-speed (market seconds per second; 0 = as fast as possible) lets the UI be watched
            // replay-source own: auto-trade's own live capture, the same ticks the live session saw (zt: zt-tiger-v2's)
            com.autotrade.core.event.SessionEventSource events = bars
                    ? new BarReplaySource(target, new IndexWeightFiles(Path.of("config", "reference", "weights")),
                            t.barOptionsWithoutExtremes())
                    : t.replayFromOwnCapture() ? new OwnCaptureSource(target, source, t.replaySpeed() > 0)
                    : new ZtSessionSource(source, false);
            replayControl.reset(t.replaySpeed());
            feed = t.replaySpeed() > 0
                    ? new ReplayAsLiveFeed(events, session, t.underlyings(), t.replaySpeed(), replayControl)
                    : new ReplayAsLiveFeed(events, session, t.underlyings(), t.replaySpeed());
        } else if ("upstox".equals(t.feed()) && !upstoxFailed.contains(session)) {
            // Upstox feed (auction data, futures book, VIX) with the token zt-tiger-v2 holds; anything
            // missing or failing falls back to tailing zt-tiger-v2's capture.
            try {
                java.util.Optional<UpstoxToken> token = upstoxToken(source);
                if (token.isEmpty()) {
                    log.warn("no valid Upstox token (sign in to Upstox in zt-tiger-v2); using the zt-tiger-v2 tail today");
                } else {
                    refreshInstruments(session, t.underlyings());
                    instruments = new InstrumentStore(target).latest(session);
                    feed = upstoxFeed(session, t.underlyings(), instruments, new ZtSessionHistory(source), token.get());
                    log.info("live feed: Upstox (user {}, token until {})", token.get().userId(), token.get().expiresAt());
                }
            } catch (Exception e) {
                log.warn("Upstox feed unavailable ({}); using the zt-tiger-v2 tail today", e.getMessage());
            }
        }
        if (feed == null) {
            feed = new ZtTailFeed(source, session, t.underlyings(), Duration.ofMillis(t.pollIntervalMs()),
                    Duration.ofMillis(t.recheckWindowMs()));
        }
        // The Upstox feed is recorded into auto-trade's own md.* tables (auction data, futures book, VIX
        // included): zt-tiger-v2 keeps only its newest sessions and none of that data.
        UpstoxFeed upstoxFeed = feed instanceof UpstoxFeed u ? u : null;
        LiveCapture capture = null;
        if (upstoxFeed != null) {
            capture = new LiveCapture(target, session, "UPSTOX_V3_LIVE", CodeVersion.current());
            feed = new CapturingFeed(feed, capture);
        }
        // Phase 3 PAPER lab (9 Dec 2026): its own branch of the live feed, off unless autotrade.lab.enabled. It never
        // blocks the session (FAIL overflow: the lab stops for the day instead) and never places a broker order. Teed
        // before the signal branch, so its offer runs after the session's and the LIVE signal source's.
        QueueFeed labFeed = null;
        if (!replay && context.getEnvironment().getProperty("autotrade.lab.enabled", Boolean.class, false)) {
            labFeed = startLabAlongside(feed.name(), session, exchangeFiles.forSession(session));
            if (labFeed != null) {
                feed = new TeeFeed(feed, labFeed);
            }
        }
        // live execution L1: the signal source's branch of this feed (this session first, the branch never blocks it live)
        QueueFeed signalFeed = null;
        if (alongside) {
            signalFeed = new QueueFeed(feed.name() + "+signal", replay ? QueueFeed.Overflow.BLOCK : QueueFeed.Overflow.FAIL,
                    200_000, feed.replay());
            feed = new TeeFeed(feed, signalFeed);
        }
        ReferenceStore referenceStore = new ReferenceStore(target);
        LiveReference liveReference = replay ? null : new LiveReference(referenceStore, session, new UpstoxCandles());
        SessionHistory history = bars
                ? new CombinedSessionHistory(new BarSessionHistory(target), new OwnSessionHistory(target), new BarSessionHistory(target))
                : new CombinedSessionHistory(new ZtSessionHistory(source), new OwnSessionHistory(target),
                        replay ? referenceStore : liveReference);
        // features v12 (A-090): older sessions' spot bars and the OI baseline from the stored one-minute bars
        history = com.autotrade.md.store.SessionHistories.forFeatures(history, features.barBackfill(), target);
        if (replay) {          // 22 Nov 2026: earlier sessions' answers cached across replays (AUTOTRADE_REPLAY_CACHE_DIR)
            history = HistoryCache.wrap(history, target, source, (bars ? "bars" : "ticks") + "|backfill="
                    + features.barBackfill(), session);
        }
        // risk v8: live sizes from the account's equity (starting capital + realised net of finished live sessions);
        // a replay uses the starting capital, so its results stay comparable day to day, unless replay-equity chains days
        RiskLimits baseRisk = RiskLimits.from(riskFile);
        RiskLimits risk = EquityLedger.apply(baseRisk,
                replay ? t.replayRealisedNet(baseRisk.startingCapital())
                        : new EquityLedger(target).realisedNet(account, baseRisk.equityFrom()));
        if (risk.equityMode()) {
            log.info("sizing from equity: capital {} (starting {}), daily loss limit {}, budget scale {}",
                    Math.round(risk.capital()), Math.round(risk.startingCapital()), Math.round(risk.dailyLossLimit()),
                    String.format("%.2f", risk.budgetScale()));
        }
        TradingSession.Settings settings = new TradingSession.Settings(
                replay ? TradingSession.Mode.PAPER_REPLAY : TradingSession.Mode.PAPER_LIVE, account, session,
                t.underlyings(), t.tradeUnderlyingList(), features, history, strategies,
                risk, CostModel.from(costsFile), FillModel.from(costsFile, t.fillModel()),
                instruments, hashes, CodeVersion.current());
        TradingSession trading = new TradingSession(settings, feed, new TradeStore(target));
        if (riskFile.has("priority.low")) {                  // A-475: low-priority strategies use spare capital only
            List<String> low = riskFile.get("priority.low") instanceof List<?> l ? l.stream().map(String::valueOf).toList()
                    : List.of(String.valueOf(riskFile.get("priority.low")));
            double keep = riskFile.has("priority.low_keep_free_pct") ? riskFile.getDouble("priority.low_keep_free_pct") : 0;
            boolean preempt = riskFile.has("priority.low_preempt") && riskFile.getBoolean("priority.low_preempt");
            trading.lowPriority(low, keep, preempt);                 // A-476: preempt closes them for a refused entry
            log.info("low-priority strategies {}: an entry must leave {} % of the capital free; pre-empted for others: {}",
                    low, keep, preempt);
        }
        if (!replay) {
            trading.strategySwitch(com.autotrade.execution.LiveStrategies.offReader(target, OFF_READ_EVERY));   // V35
        }
        if (replay && t.replaySpeed() > 0) {
            trading.replayControl(replayControl);
            // chart orders in a replay (15 Nov 2026): replay-pause-at HH:mm runs to that time and pauses, so lines can be
            // drawn before the moment of interest (e.g. 09:16, once the first minute's option chain is there)
            String pauseAt = context.getEnvironment().getProperty("autotrade.trading.replay-pause-at");
            if (pauseAt != null && !pauseAt.isBlank()) {
                replayControl.pauseAt(session.atTime(java.time.LocalTime.parse(pauseAt.length() == 5 ? pauseAt + ":00" : pauseAt))
                        .atZone(MarketTime.IST).toInstant());
            }
        }
        // replay-strategies: off (replays only): the strategies still decide, none of their orders is placed, so the
        // trader's chart orders trade the replay's paper account alone
        if (replay && "off".equalsIgnoreCase(context.getEnvironment().getProperty("autotrade.trading.replay-strategies", "on"))) {
            trading.strategiesOff(true);
            log.info("replay-strategies off: only chart orders trade in this replay");
        }
        List<java.util.function.Consumer<com.autotrade.core.event.IndexTick>> taps = new ArrayList<>();
        // the charts' live push: a live session's index ticks, and a paced replay's (an unpaced one runs ahead of any page)
        if (!replay || t.replaySpeed() > 0) {
            String mode = replay ? "PAPER_REPLAY" : "PAPER_LIVE";
            context.getBeanProvider(LiveTicks.class).ifAvailable(ticks -> taps.add(tick -> ticks.accept(tick, session, mode)));
        }
        // chart orders (14 Nov 2026, plan 2026-11-14-chart-line-trading-plan.md): the trader's entry, stop and target lines,
        // checked on every live index tick in memory; autotrade.chart-orders.enabled=false turns them off
        com.autotrade.execution.ChartOrderEngine chartEngine = null;
        if (!replay && context.getEnvironment().getProperty("autotrade.chart-orders.enabled", Boolean.class, true)) {
            com.autotrade.execution.ChartOrderEngine engine = new com.autotrade.execution.ChartOrderEngine(target, session)
                    .start();
            taps.add(tick -> engine.onIndexTick(tick.underlying(), tick.price(), tick.receivedAt()));
            chartEngine = engine;
        }
        // the live set's chart lines (plan 2026-11-28-chart-line-live-plan.md, phase L1): when chart-line is in the strategy
        // files, PAPER-1 (and SIGNAL-1 below) trade the owner's lines; autotrade.chart-lines.enabled=false turns them off
        boolean chartLines = !replay && chartLinesWanted(strategies);
        if (chartLines) {
            trading.chartLines(new com.autotrade.execution.ChartLineStore(target), ownerTenant(signal));
            log.info("chart lines: {} trades the live set's chart lines as {}", account,
                    com.autotrade.execution.ChartLineStore.STRATEGY);
        }
        if (!taps.isEmpty()) {
            List<java.util.function.Consumer<com.autotrade.core.event.IndexTick>> all = List.copyOf(taps);
            trading.indexTap(tick -> all.forEach(tap -> tap.accept(tick)));
        }
        com.autotrade.execution.ChartOrderEngine chartOrders = chartEngine;
        // review 16 Nov 2026 (D9): the engine was started before the steps below; one that threw (the signal source, the
        // snapshot run) left its sync thread running, and the retry started a second engine beside it
        boolean workerStarted = false;
        RegimeWriter regimeToClose = null;                   // closed below if the session never starts
        ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
        // 23 Nov 2026: the capture is flushed on its own thread every CAPTURE_FLUSH (was every 5 s on the heartbeat's
        // timer). LIVE Kotak, Upstox and Groww orders are priced from these rows (CapturedQuotes); at 5 s a Kotak entry
        // at 12:06:00 was priced from the 12:05:58 ask, sat below the market and went unfilled.
        ScheduledExecutorService captureTimer = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread th = new Thread(r, "live-capture-flush");
            th.setDaemon(true);
            return th;
        });
        try {
            if (signalSource) {
                com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
                long tenant = accounts.ensureTenant(signal.tenantName());
                long owner = accounts.ensureUser(signal.ownerSubjectOr(), "owner");
                accounts.ensureMembership(tenant, owner, "OWNER");
                long signalAccount = accounts.ensureSignalSourceAccount(tenant, owner, account, baseRisk.startingCapital(),
                        session, signal.riskFileOr());
                long copyGroup = accounts.ensureCopyGroup(tenant, signal.copyGroupName(), signalAccount);
                trading.publishSignals(new SignalRecorder(new com.autotrade.execution.SignalDecisionStore(target), copyGroup,
                        baseRisk.startingCapital(), strategies.stream().map(StrategyFactory::id).toList()));
                log.info("signal source: account {} (risk {}), copy group {} (id {})", account, signal.riskFileOr(),
                        signal.copyGroupName(), copyGroup);
            }
            if (alongside) {
                startSignalAlongside(signal, signalFeed, session, replay, t, features, history, strategies, costsFile,
                        instruments, hashes);
            }
            current = trading;

            if (!replay) {
                timer.scheduleAtFixedRate(safe(trading::heartbeat), 1, 1, TimeUnit.SECONDS);
                timer.scheduleAtFixedRate(safe(() -> {
                    LocalTime now = ZonedDateTime.now(MarketTime.IST).toLocalTime();
                    if (!now.isBefore(features.marketOpen()) && now.isBefore(features.derivativesClose().plusMinutes(1))) {
                        liveReference.poll();
                    }
                }), 5, 30, TimeUnit.SECONDS);
                LocalTime stopAfter = LocalTime.parse(t.stopAfter());
                if (upstoxFeed != null) {
                    UpstoxFeed upstox = upstoxFeed;
                    // A silent Upstox feed in market hours fails the session; the scheduler restarts it on the tail.
                    timer.scheduleAtFixedRate(safe(() -> {
                        LocalTime now = ZonedDateTime.now(MarketTime.IST).toLocalTime();
                        Instant last = upstox.lastEventTime();
                        // to a minute before the day's derivatives close (15:39 on v3 days, 15:44 from 7 Dec, CAS 2.0)
                        boolean marketHours = now.isAfter(LocalTime.of(9, 16))
                                && now.isBefore(features.derivativesClose().minusMinutes(1));
                        if (marketHours && (last == null || Duration.between(last, Instant.now()).toSeconds() > 60)) {
                            upstoxFailed.add(session);
                            upstox.fail("no market data for over 60 s (" + upstox.connection() + ")");
                        }
                    }), 30, 15, TimeUnit.SECONDS);
                }
                timer.scheduleAtFixedRate(safe(() -> {
                    ZonedDateTime now = ZonedDateTime.now(MarketTime.IST);
                    if (!now.toLocalTime().isBefore(stopAfter) || now.toLocalDate().isAfter(session)) {
                        trading.stop();
                    }
                }), 10, 10, TimeUnit.SECONDS);
            }
            boolean upstoxFeedUsed = upstoxFeed != null;
            LiveCapture recorder = capture;
            if (recorder != null) {
                long every = CAPTURE_FLUSH.toMillis();
                captureTimer.scheduleWithFixedDelay(safe(recorder::flush), every, every, TimeUnit.MILLISECONDS);
            }
            Runs runs = new Runs(target);
            Long snapshotRun = null;
            SnapshotWriter snapshots = null;
            if (!replay || t.storeReplaySnapshots()) {
                // Live feature snapshots: the decision evidence, and IV history for later sessions. A replay's (opt-in) go
                // under their own run kind, which nothing reading LIVE_FEATURES (IV history, chart levels) ever sees.
                snapshotRun = runs.start(replay ? "REPLAY_FEATURES" : "LIVE_FEATURES", CodeVersion.current(), feed.name(), List.of(session),
                        t.underlyings(), new tools.jackson.databind.json.JsonMapper().writeValueAsString(hashes));
                snapshots = new SnapshotWriter(target, snapshotRun);
                trading.recordSnapshots(snapshots);
                replayControl.onPause(replay ? safe(snapshots::flush) : null);
                timer.scheduleAtFixedRate(safe(snapshots::flush), 60, 60, TimeUnit.SECONDS);
            }
            SnapshotWriter snapshotWriter = snapshots;
            Long snapshotRunId = snapshotRun;
            // Regime Phase 0 (docs/REGIME-PHASE0.md): observational regime snapshots, off unless asked for
            RegimeWriter regimeWriter = null;
            if (regimeSnapshotsOn()) {
                regimeWriter = new RegimeWriter(target);
                regimeToClose = regimeWriter;
                trading.recordRegime(regimeWriter);
                log.info("regime snapshots on (Phase 0: observed only, no decision reads them)");
            }
            RegimeWriter regimeOut = regimeWriter;
            SessionHistory cachedHistory = history;
            Thread worker = Thread.ofPlatform().name("trading-session-" + session).start(() -> {
                Map<String, Object> summary;
                try {
                    summary = trading.run();
                } catch (RuntimeException e) {
                    // second review 16 Nov 2026: a session ending in an exception skipped every close below, so its chart
                    // engine kept syncing (its heartbeat said "running") beside the next session's; closed the same now
                    log.error("session {} ended by an error; closing its parts", session, e);
                    summary = Map.of("error", e.toString());
                }
                context.getBeanProvider(LiveTicks.class).ifAvailable(LiveTicks::clear);   // its prices are history now
                if (chartOrders != null) {
                    chartOrders.close();
                }
                stopCaptureFlush(captureTimer);              // its last flush ends before the recorder's own
                if (recorder != null) {
                    recorder.close();
                }
                if (snapshotWriter != null) {
                    try {
                        snapshotWriter.close();
                        runs.finish(snapshotRunId, "{\"snapshots\": " + snapshotWriter.written() + "}");
                    } catch (Exception e) {
                        log.warn("live snapshot run not finalised: {}", e.getMessage());
                    }
                }
                if (regimeOut != null) {
                    try {
                        regimeOut.close();
                    } catch (RuntimeException e) {
                        log.warn("regime writer not closed: {}", e.toString());
                    }
                }
                if (upstoxFeedUsed && "FAILED".equals(trading.status().get("status"))) {
                    upstoxFailed.add(session);
                }
                timer.shutdownNow();
                if (source != null) {
                        source.close();                      // none for a bar replay
                    }
                log.info("session summary: {}", summary);
                HistoryCache.report(cachedHistory);
            });
            Running started = new Running(session, trading, worker, timer);
            running = started;
            workerStarted = true;
            return started;
        } finally {
            if (!workerStarted) {
                if (chartOrders != null) {
                    chartOrders.close();
                }
                if (regimeToClose != null) {
                    regimeToClose.close();
                }
                timer.shutdownNow();                             // its heartbeat and snapshot flush, too
                captureTimer.shutdownNow();
                if (signalFeed != null) {
                    // third review 16 Nov 2026: a signal source started alongside read a feed nothing would ever fill;
                    // its feed is ended, so its run returns and its own finally stops its timer
                    signalFeed.stop();
                    signalFeed.end();
                }
                if (labFeed != null) {
                    labFeed.end();                               // the lab thread saves its state and closes its pool
                }
            }
        }
    }

    /** Regime Phase 0 (docs/REGIME-PHASE0.md): autotrade.trading.regime-snapshots, off unless set to true. */
    private boolean regimeSnapshotsOn() {
        return context.getEnvironment().getProperty("autotrade.trading.regime-snapshots", Boolean.class, false);
    }

    /** The owner's tenant of the signal source (its chart-line kill stops the lines), null when there is none. */
    private Long ownerTenant(TradingProperties.SignalSource signal) {
        if (signal == null || !signal.on()) {
            return null;
        }
        try {
            return new com.autotrade.account.AccountStore(target).ensureTenant(signal.tenantName());
        } catch (RuntimeException e) {
            log.warn("chart lines: the owner's tenant not read ({}); its kill switch is not watched", e.getMessage());
            return null;
        }
    }

    /** True when chart-line is in the strategy files and autotrade.chart-lines.enabled is not false. */
    private boolean chartLinesWanted(List<StrategyFactory> strategies) {
        return context.getEnvironment().getProperty("autotrade.chart-lines.enabled", Boolean.class, true)
                && strategies.stream().anyMatch(f -> com.autotrade.execution.ChartLineStore.STRATEGY.equals(f.id()));
    }

    /**
     * Live execution L1: starts the copy group's signal source next to the session, on its own thread and heartbeat,
     * fed by {@code feed} (the tee's branch). It trades the virtual account (SIGNAL-1, signal-source risk) with the same
     * strategies, features and history, records decisions only (no capture, no feature snapshots) and ends when the
     * session's feed ends. A failure stops it alone; the session is never touched.
     */
    private void startSignalAlongside(TradingProperties.SignalSource signal, QueueFeed feed, LocalDate session,
                                      boolean replay, TradingProperties.Trading t, FeatureConfig features,
                                      SessionHistory history, List<StrategyFactory> strategies,
                                      ThresholdConfig costsFile, InstrumentMaster instruments,
                                      Map<String, String> hashes) {
        ThresholdConfig riskFile = ThresholdConfig.load(Path.of(signal.riskFileOr()));
        RiskLimits risk = RiskLimits.from(riskFile);
        Map<String, String> signalHashes = new LinkedHashMap<>(hashes);
        signalHashes.put(riskFile.sourceName(), riskFile.contentHash());
        TradingSession.Settings settings = new TradingSession.Settings(
                replay ? TradingSession.Mode.PAPER_REPLAY : TradingSession.Mode.PAPER_LIVE, signal.accountLabel(), session,
                t.underlyings(), t.tradeUnderlyingList(), features, history, strategies, risk, CostModel.from(costsFile),
                FillModel.from(costsFile, t.fillModel()), instruments, signalHashes, CodeVersion.current());
        TradingSession signalSession = new TradingSession(settings, feed, new TradeStore(target));
        this.signalSession = signalSession;
        if (!replay) {
            signalSession.strategySwitch(com.autotrade.execution.LiveStrategies.offReader(target, OFF_READ_EVERY));   // V35
            if (chartLinesWanted(strategies)) {                       // plan 2026-11-28, phase L1: publishes line entries
                signalSession.chartLines(new com.autotrade.execution.ChartLineStore(target), ownerTenant(signal));
            }
        }
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(signal.tenantName());
        long owner = accounts.ensureUser(signal.ownerSubjectOr(), "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signalAccount = accounts.ensureSignalSourceAccount(tenant, owner, signal.accountLabel(),
                risk.startingCapital(), session, signal.riskFileOr());
        long copyGroup = accounts.ensureCopyGroup(tenant, signal.copyGroupName(), signalAccount);
        signalSession.publishSignals(new SignalRecorder(new com.autotrade.execution.SignalDecisionStore(target), copyGroup,
                risk.startingCapital(), strategies.stream().map(StrategyFactory::id).toList()));
        // Regime Phase 0: the signal source links its own candidates (its own rows, its own writer and lifecycle)
        RegimeWriter signalRegime = regimeSnapshotsOn() ? new RegimeWriter(target) : null;
        if (signalRegime != null) {
            signalSession.recordRegime(signalRegime);
        }
        ScheduledExecutorService signalTimer = Executors.newSingleThreadScheduledExecutor();
        if (!replay) {
            signalTimer.scheduleAtFixedRate(safe(signalSession::heartbeat), 1, 1, TimeUnit.SECONDS);
        }
        signalWorker = Thread.ofPlatform().name("signal-source-" + session).start(() -> {
            String failure = null;
            try {
                Map<String, Object> summary = signalSession.run();
                log.info("signal source summary: {}", summary);
                if ("FAILED".equals(String.valueOf(signalSession.status().get("status")))) {
                    failure = "the signal session failed (see the trading-core log)";
                }
            } catch (RuntimeException e) {
                failure = String.valueOf(e.getMessage());
                log.error("signal source failed (the session continues): {}", e.getMessage());
            } finally {
                signalTimer.shutdownNow();
                if (signalRegime != null) {
                    signalRegime.close();
                }
                if (feed.failure() != null) {
                    failure = feed.failure();
                    log.error("signal source stopped: {}", feed.failure());
                }
                feed.release();                       // nothing more is queued for a branch that no longer reads
                if (failure != null && !replay && alerts != null) {   // code review 24 Oct 2026: a silent stop strands followers
                    alerts.raise("signal-source", AlertService.Level.CRITICAL, "Signal source " + signal.accountLabel()
                            + " stopped: " + failure + ". PAPER-1 continues; followers get no further signals today, so "
                            + "their open positions get no EXIT signal (the worker's end-of-day square-off closes them).");
                }
            }
        });
        log.info("signal source alongside: account {} (risk {}), copy group {} (id {}), tee {}", signal.accountLabel(),
                signal.riskFileOr(), signal.copyGroupName(), copyGroup, feed.name());
    }

    /**
     * Today's Upstox token: zt-tiger-v2's (token-source zt, read-only, never re-issued by auto-trade),
     * else auto-trade's own token file; checked against the profile API before use.
     */
    java.util.Optional<UpstoxToken> upstoxToken(DataSource ztDatabase) throws IOException {
        TradingProperties.Upstox upstox = properties.upstox();
        java.util.Optional<UpstoxToken> token = java.util.Optional.empty();
        if (!"file".equals(upstox.tokenSource())) {
            token = new ZtTigerTokenSource(ztDatabase).current(Instant.now());
        }
        if (token.isEmpty()) {
            token = new UpstoxTokenStore(Path.of(upstox.tokenFile())).valid(Instant.now());
        }
        if (token.isPresent()) {
            try {
                UpstoxLogin.verify(token.get(), java.net.http.HttpClient.newHttpClient());
            } catch (Exception e) {
                log.warn("the Upstox token was refused: {}", e.getMessage());
                return java.util.Optional.empty();
            }
        }
        return token;
    }

    /**
     * Downloads today's Upstox contract files (public, no token) unless present, and loads them into
     * ref.instrument. Keeps the previous master when the download fails.
     */
    private void refreshInstruments(LocalDate session, List<String> underlyings) {
        Path directory = Path.of(properties.upstox().instrumentDir());
        java.util.Set<String> wanted = new java.util.HashSet<>(underlyings);
        InstrumentStore store = new InstrumentStore(target);
        for (String exchange : List.of("NSE", "BSE")) {
            Path file = directory.resolve(exchange + "-" + session + ".json.gz");
            if (Files.exists(file)) {
                continue;
            }
            try {
                Files.createDirectories(directory);
                Path partial = directory.resolve(exchange + "-" + session + ".json.gz.part");
                java.net.http.HttpResponse<Path> response = java.net.http.HttpClient.newBuilder()
                        .followRedirects(java.net.http.HttpClient.Redirect.NORMAL).build()
                        .send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
                                "https://assets.upstox.com/market-quote/instruments/exchange/" + exchange + ".json.gz"))
                                .timeout(Duration.ofSeconds(60)).GET().build(),
                                java.net.http.HttpResponse.BodyHandlers.ofFile(partial));
                if (response.statusCode() != 200) {
                    Files.deleteIfExists(partial);
                    throw new IOException("HTTP " + response.statusCode());
                }
                Files.move(partial, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                long id = store.save(session, "UPSTOX:" + file.getFileName(), file,
                        UpstoxInstrumentFile.read(file, wanted));
                log.info("contract master {} loaded (snapshot {})", file.getFileName(), id);
            } catch (Exception e) {
                log.warn("could not refresh the {} contract file: {}", exchange, e.getMessage());
            }
        }
    }

    /** Upstox V3 feed: needs a valid token and the contract files. */
    private LiveFeed upstoxFeed(LocalDate session, List<String> underlyings, InstrumentMaster instruments,
                                ZtSessionHistory history, UpstoxToken token) throws Exception {
        TradingProperties.Upstox upstox = properties.upstox();
        IndexWeightFiles official = new IndexWeightFiles(Path.of("config", "reference", "weights"));
        return UpstoxFeeds.build(token, instruments, session, underlyings, Path.of(upstox.instrumentDir()),
                underlying -> {
                    Map<String, Double> weights = official.weights(underlying, session);
                    return weights.isEmpty() ? history.constituentWeights(underlying, session) : weights;
                }, upstox.strikesEachSide(), upstox.recenterStrikes());
    }

    private void exit(int code) {
        int exitCode = SpringApplication.exit(context, () -> code);
        System.exit(exitCode);
    }

    /**
     * Stops the capture flusher and lets a flush in progress finish (no interrupt: a COPY cut mid-way loses its batch),
     * so the recorder's closing flush never runs beside it.
     */
    static void stopCaptureFlush(ScheduledExecutorService captureTimer) {
        captureTimer.shutdown();
        try {
            if (!captureTimer.awaitTermination(CAPTURE_FLUSH_STOP_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                log.warn("live capture flush still running after {} s; closing the recorder beside it",
                        CAPTURE_FLUSH_STOP_WAIT.toSeconds());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Runnable safe(Runnable task) {
        return () -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                log.error("scheduled task failed", e);
            }
        };
    }

    private String labFile() {
        return context.getEnvironment().getProperty("autotrade.lab.file", "config/lab/lab.v2.yaml");
    }

    /**
     * Starts the live lab on its own thread, fed by a new queue branch; returns the branch, or null (logged) when the
     * lab cannot start. A lab failure never reaches the session: the branch is released and the lab stops for the day.
     */
    private QueueFeed startLabAlongside(String feedName, LocalDate session, ThresholdConfig exchangeFile) {
        HikariDataSource labDb = null;
        try {
            com.autotrade.lab.LabConfig cfg = com.autotrade.lab.LabConfig.load(Path.of(labFile()));
            if (!labDbUrl().isBlank()) {
                labDb = null;                    // the lab's own database (its pool is shared by the lab modes)
            } else {
                labDb = labPool();               // its own 2 connections: the lab never takes one from PAPER-1's pool
            }
            javax.sql.DataSource db = labDb != null ? labDb : labDb();
            int orphaned = com.autotrade.lab.JdbcLabStore.openUnderOtherLiveVersions(db, cfg.file.contentHash());
            if (orphaned > 0) {
                // audit D-12: a new version would leave them unmanaged and outside its pool; the session runs, the lab not
                log.error("lab {} not started: {} structure(s) still open under another lab file version. Set "
                        + "autotrade.lab.file back to that version until they are closed or settled (lab.structure where "
                        + "closed_at is null)", session, orphaned);
                if (labDb != null) {
                    labDb.close();
                }
                return null;
            }
            com.autotrade.lab.JdbcLabStore store = new com.autotrade.lab.JdbcLabStore(db, true, session,
                    cfg.file.sourceName(), cfg.file.contentHash(), CodeVersion.current());
            com.autotrade.lab.Lab lab = new com.autotrade.lab.Lab(cfg, exchangeFile, store,
                    com.autotrade.lab.Lab.fiiFrom(target), true);
            lab.engine.settlementSource(com.autotrade.lab.Lab.settlementFrom(db, target));
            HikariDataSource ownDb = labDb;
            QueueFeed labFeed = new QueueFeed(feedName + "+lab", QueueFeed.Overflow.FAIL, 200_000, false);
            Thread.ofPlatform().name("lab-" + session).start(() -> {
                try {
                    labFeed.run(lab.engine);
                } catch (Exception e) {
                    log.warn("lab {} stopped: {}", session, e.toString());
                } finally {
                    labFeed.release();
                    try {
                        lab.engine.finish(false);           // a restart or stop mid-day settles nothing
                    } catch (RuntimeException e) {
                        log.warn("lab {} day end failed: {}", session, e.toString());
                    } finally {
                        if (ownDb != null) {
                            ownDb.close();
                        }
                    }
                }
            });
            log.info("lab {}: PAPER lab on ({} arms, run {}, {})", session, cfg.arms.size(), store.runId(),
                    cfg.file.sourceName());
            return labFeed;
        } catch (RuntimeException e) {
            log.warn("lab {} not started: {}", session, e.toString());
            if (labDb != null) {
                labDb.close();
            }
            return null;
        }
    }

    /** A 2-connection pool on the same database for the live lab; null when the target is not a Hikari pool. */
    private HikariDataSource labPool() {
        if (!(target instanceof HikariDataSource main)) {
            return null;
        }
        com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
        config.setJdbcUrl(main.getJdbcUrl());
        config.setUsername(main.getUsername());
        config.setPassword(main.getPassword());
        config.setMaximumPoolSize(2);
        config.setPoolName("lab");
        return new HikariDataSource(config);
    }

    private HikariDataSource labStoreDb;

    private String labDbUrl() {
        return context.getEnvironment().getProperty("autotrade.lab.db-url", "");
    }

    /**
     * Where the lab keeps its runs, structures, events and state. With {@code autotrade.lab.db-url} set (a separate
     * database on the same server, e.g. jdbc:postgresql://postgres:5432/autotrade_lab), that database, migrated here by
     * Flyway on first use; never the trading database: a URL equal to the trading one is refused. Without it, the
     * trading database (its lab schema must then exist).
     */
    private synchronized javax.sql.DataSource labDb() {
        String url = labDbUrl();
        if (url.isBlank()) {
            return target;
        }
        if (labStoreDb == null) {
            if (!(target instanceof HikariDataSource main)) {
                throw new IllegalStateException("autotrade.lab.db-url needs a Hikari trading pool for its credentials");
            }
            if (url.equals(main.getJdbcUrl())) {
                throw new IllegalStateException("autotrade.lab.db-url is the trading database; the lab migrates its "
                        + "own database and must never run Flyway on the trading one");
            }
            com.zaxxer.hikari.HikariConfig config = new com.zaxxer.hikari.HikariConfig();
            config.setJdbcUrl(url);
            config.setUsername(main.getUsername());
            config.setPassword(main.getPassword());
            config.setMaximumPoolSize(2);
            config.setPoolName("lab-db");
            labStoreDb = new HikariDataSource(config);
            var result = org.flywaydb.core.Flyway.configure().dataSource(labStoreDb).locations("classpath:db/migration")
                    .load().migrate();
            log.info("lab database {}: schema at {} ({} migrations applied now)", url, result.targetSchemaVersion,
                    result.migrationsExecuted);
        }
        return labStoreDb;
    }

    /**
     * --mode=lab-forward: the lab's forward record. Each finished session from the day after the run's last one (or
     * --from on the first night) to --to (default today) is replayed from the own capture into one continuing LIVE
     * run in the lab database, restored from its saved state; positions carry from night to night. Today is taken
     * only after 15:50 IST (the capture is complete). Refused while the live lab tee is on (both would write one run).
     */
    private int labForward(LocalDate fromArg, LocalDate to, String labFile, String fspFile) {
        if (context.getEnvironment().getProperty("autotrade.lab.enabled", Boolean.class, false)) {
            log.error("lab-forward: the live lab (autotrade.lab.enabled) is on; it already keeps the forward record");
            return 2;
        }
        java.time.ZonedDateTime nowIst = java.time.ZonedDateTime.now(MarketTime.IST);
        LocalDate today = nowIst.toLocalDate();
        if (!to.isBefore(today) && nowIst.toLocalTime().isBefore(LocalTime.of(15, 50))) {
            to = today.minusDays(1);                          // today's capture is not complete yet
        }
        TradingProperties.Trading t = properties.trading();
        com.autotrade.features.config.ExchangeFiles exchange = com.autotrade.features.config.ExchangeFiles.load(t.exchangeFile());
        com.autotrade.lab.LabConfig cfg = com.autotrade.lab.LabConfig.load(Path.of(labFile));
        javax.sql.DataSource db = labDb();
        if (!fspFile.isBlank()) {
            // the exchange settlement prices the nightly bhavcopy fetch keeps (und,expiry,price,source), loaded before
            // the run so a CAS 2.0 expiry waiting in SETTLEMENT_PENDING settles at the next session start
            try {
                int n = 0;
                for (String line : java.nio.file.Files.readAllLines(Path.of(fspFile))) {
                    String[] c = line.split(",", 4);
                    if (c.length < 3 || c[0].equals("und") || c[0].isBlank()) {
                        continue;
                    }
                    double px = Double.parseDouble(c[2].trim());
                    if (px > 0) {
                        com.autotrade.lab.JdbcLabStore.recordSettlement(db, c[0].trim(), LocalDate.parse(c[1].trim()), px,
                                c.length > 3 ? c[3].trim() : "fsp file");
                        n++;
                    }
                }
                log.info("lab-forward: {} settlement price(s) from {}", n, fspFile);
            } catch (java.io.IOException | RuntimeException e) {
                log.warn("lab-forward: settlement file {} not read ({}); expiries from 7 Dec wait for it", fspFile,
                        e.toString());
            }
        }
        int other = com.autotrade.lab.JdbcLabStore.openUnderOtherLiveVersions(db, cfg.file.contentHash());
        if (other > 0) {
            log.warn("lab-forward: {} structure(s) open under another lab file version are not managed by this run", other);
        }
        com.autotrade.lab.JdbcLabStore store = new com.autotrade.lab.JdbcLabStore(db, true,
                fromArg != null ? fromArg : to, cfg.file.sourceName(), cfg.file.contentHash(), CodeVersion.current());
        LocalDate last = store.lastSession();
        LocalDate from = last != null ? last.plusDays(1) : fromArg;
        if (from == null) {
            log.error("lab-forward: run {} has no finished session yet; give --from=YYYY-MM-DD for the first night",
                    store.runId());
            return 2;
        }
        if (from.isAfter(to)) {
            log.info("lab-forward: run {} is up to date (last session {})", store.runId(), last);
            return 0;
        }
        com.autotrade.lab.Lab lab = new com.autotrade.lab.Lab(cfg, exchange.latest(), store,
                com.autotrade.lab.Lab.fiiFrom(target), true);
        lab.engine.settlementSource(com.autotrade.lab.Lab.settlementFrom(db, target));
        com.autotrade.lab.LabCalendar calendar = new com.autotrade.lab.LabCalendar(exchange.latest());
        @SuppressWarnings("unchecked")
        List<String> unds = (List<String>) cfg.file.get("underlyings");
        OwnCaptureSource source = new OwnCaptureSource(target);
        int days = 0, empty = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!calendar.isSession(d)) {
                continue;
            }
            long delivered;
            try {
                delivered = source.replay(d, unds, lab.engine).delivered();
            } catch (Exception e) {
                // stop here: the watermark stays on the last finished day, so the next night starts again at d
                log.error("lab-forward {}: {} (stopped; run {} stays at {})", d, e.toString(), store.runId(), last);
                lab.engine.finish(false);
                return 2;
            }
            if (delivered == 0) {
                empty++;
                store.event(java.time.Instant.now(), "LAB", "-", "NO_CAPTURE", Map.of("session", d.toString(),
                        "why", "no own-capture events: the lab missed this session"));
                log.warn("lab-forward {}: no captured events; the session is skipped", d);
            } else {
                days++;
                log.info("lab-forward {}: {} events, {} open structures", d, delivered, lab.engine.open().size());
            }
            lab.engine.finish(true);                          // the day is over; the run's watermark moves to d
            store.runEnded(d);
            last = d;
        }
        log.info("lab-forward run {} ({}): {} days, {} without capture, last session {}\n{}", store.runId(),
                cfg.file.sourceName(), days, empty, last, com.autotrade.lab.Lab.report(db, store.runId(), lab.armIds()));
        return 0;
    }

    /** --mode=lab-replay: the lab over every captured session in from..to, one engine (positions carry across days). */
    private int labReplay(LocalDate from, LocalDate to, String labFile, boolean memory) {
        TradingProperties.Trading t = properties.trading();
        com.autotrade.features.config.ExchangeFiles exchange = com.autotrade.features.config.ExchangeFiles.load(t.exchangeFile());
        com.autotrade.lab.LabConfig cfg = com.autotrade.lab.LabConfig.load(Path.of(labFile));
        com.autotrade.lab.LabSink sink = memory ? new com.autotrade.lab.LabSink.Memory()
                : new com.autotrade.lab.JdbcLabStore(labDb(), false, from, cfg.file.sourceName(), cfg.file.contentHash(),
                CodeVersion.current());
        com.autotrade.lab.Lab lab = new com.autotrade.lab.Lab(cfg, exchange.latest(), sink,
                com.autotrade.lab.Lab.fiiFrom(target), false);
        lab.engine.settlementSource(memory ? com.autotrade.lab.Lab.settlementFrom(target)
                : com.autotrade.lab.Lab.settlementFrom(labDb(), target));
        com.autotrade.lab.LabCalendar calendar = new com.autotrade.lab.LabCalendar(exchange.latest());
        @SuppressWarnings("unchecked")
        List<String> unds = (List<String>) cfg.file.get("underlyings");
        OwnCaptureSource source = new OwnCaptureSource(target);
        int days = 0, empty = 0, failed = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (!calendar.isSession(d)) {
                continue;
            }
            try {
                long delivered = source.replay(d, unds, lab.engine).delivered();
                if (delivered == 0) {
                    empty++;
                    log.info("lab-replay {}: no captured events", d);
                } else {
                    days++;
                    log.info("lab-replay {}: {} events, {} open structures", d, delivered, lab.engine.open().size());
                }
            } catch (Exception e) {
                failed++;
                log.warn("lab-replay {}: {}", d, e.toString());
            }
        }
        lab.engine.finish();
        String report = memory
                ? com.autotrade.lab.LabReport.render(com.autotrade.lab.LabReport.rows(((com.autotrade.lab.LabSink.Memory) sink).structures),
                        lab.guardStates(), lab.armIds())
                : com.autotrade.lab.Lab.report(labDb(), ((com.autotrade.lab.JdbcLabStore) sink).runId(), lab.armIds());
        if (sink instanceof com.autotrade.lab.LabSink.Memory m) {       // trade-by-trade files for checks
            try {
                Path dir = Path.of(".local", "lab");
                java.nio.file.Files.createDirectories(dir);
                java.nio.file.Files.writeString(dir.resolve("replay-" + from + "_" + to + "-structures.csv"),
                        com.autotrade.lab.LabReport.csv(m.structures));
                java.nio.file.Files.write(dir.resolve("replay-" + from + "_" + to + "-events.txt"), m.events);
                com.autotrade.lab.LabReport.snapshotsCsv(m.snapshots, dir.resolve("replay-" + from + "_" + to
                        + "-defence.csv"));
            } catch (java.io.IOException e) {
                log.warn("lab-replay: could not write the trade files: {}", e.toString());
            }
        }
        log.info("lab-replay {}..{}: {} days, {} without capture, {} failed{}\n{}", from, to, days, empty, failed,
                memory ? "" : " (run " + ((com.autotrade.lab.JdbcLabStore) sink).runId() + ")", report);
        return failed == 0 ? 0 : 2;
    }

    private static String first(ApplicationArguments args, String name, String fallback) {
        List<String> values = args.getOptionValues(name);
        return values == null || values.isEmpty() ? fallback : values.getFirst();
    }
}
