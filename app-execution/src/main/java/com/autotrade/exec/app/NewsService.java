package com.autotrade.exec.app;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import com.autotrade.news.Constituents;
import com.autotrade.news.FeedItem;
import com.autotrade.news.FeedParser;
import com.autotrade.news.Headline;
import com.autotrade.news.Messages;
import com.autotrade.news.MoveDetector;
import com.autotrade.news.NewsSource;
import com.autotrade.news.Stories;
import com.autotrade.news.Tier;
import com.autotrade.news.Topics;

/**
 * Market news for the owner's and traders' awareness (docs/plans/2026-12-02-news-awareness-plan.md). Reads the feeds of
 * config/news/news-sources.vN.yaml, keeps market-relevant items (topics, importance; never a direction), groups the same
 * story across outlets, watches the index futures and India VIX for unusual moves, and tells the owner's Telegram chat
 * (and subscribed people's own chats and phones):
 * <ul>
 *   <li>an official release that matters (RBI, SEBI, the Fed);</li>
 *   <li>a story three or more outlets carry within the hour ("developing", not confirmed), or a market-wide shock;</li>
 *   <li>an unusual move, with what came out in the 20 minutes before it as possible causes ("cause unknown" if none);</li>
 *   <li>a pre-open brief at 08:45 and a post-close review at 15:45 on trading days.</li>
 * </ul>
 * Nothing in strategies, risk, kill switches or orders reads any of it. It runs on its own threads (a slow site never
 * delays the execution worker's ticks), sends each message once (news.alert_log, across restarts), at most
 * {@code hourly-cap} alerts an hour, none between 22:00 and 07:00 IST (they wait for the pre-open brief), and stays off
 * until trading-core has applied V68.
 */
@Component
class NewsService implements org.springframework.beans.factory.DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(NewsService.class);
    static final List<String> UNDERLYINGS = List.of("NIFTY", "SENSEX");
    /** Alert kinds; IMPORTANT-level subscribers get only {@link #IMPORTANT_KINDS}. */
    static final String OFFICIAL = "OFFICIAL", DEVELOPING = "DEVELOPING", IMPORTANT = "IMPORTANT", MOVE = "MOVE",
            BRIEF = "BRIEF", SOURCE = "SOURCE", DETAIL = "DETAIL";
    static final Set<String> IMPORTANT_KINDS = Set.of(IMPORTANT, MOVE, BRIEF, DETAIL);
    /**
     * Only these share the hourly cap (review 2 Dec 2026: with every kind capped, a morning of moves used the budget up
     * and the RBI decision itself was held back). Official, important, detail and briefs always go.
     */
    static final List<String> CAPPED = List.of(DEVELOPING, MOVE);
    /** An item older than this when first seen is stored for the screen but never alerted. */
    static final Duration FRESH = Duration.ofMinutes(30);
    static final Duration STORY_WINDOW = Duration.ofHours(12);
    static final Duration MOVE_COOLDOWN = Duration.ofMinutes(10);
    static final int HISTORY_SESSIONS = 20;

    private final NewsStore store;
    private final TelegramNotifier telegram;
    private final MarketEvents events;
    private final TradingDays tradingDays;
    private final boolean enabled;
    private final String sourcesFile;
    private final int hourlyCap;
    /** Items below this importance are not kept (user 2 Dec 2026: "keep only the important ones"). */
    static final int KEEP = 2;
    private final String stocksFile;
    private final String weightsDir;
    private volatile Constituents stocks = Constituents.NONE;
    /** Whether the owner's admin chat gets news (else the owner subscribes on the News page like anyone). */
    private final boolean ownerChat;
    private Clock clock = Clock.system(NewsStore.IST);

    private volatile NewsSource.Config config;
    private volatile NewsFetcher fetcher;
    private volatile boolean running;
    private ScheduledExecutorService timer;
    private ExecutorService readers;
    private final Map<String, Instant> nextRead = new ConcurrentHashMap<>();
    private final Set<String> reading = ConcurrentHashMap.newKeySet();
    private final Object stories = new Object();
    private final List<Story> recent = new ArrayList<>();      // guarded by stories
    private final Map<String, MoveDetector.Baseline> baselines = new ConcurrentHashMap<>();
    private volatile LocalDate baselineDay;
    private volatile String barsStoredKey;

    private record Story(long id, Set<String> words, long root, Tier rootTier, Instant at) {
    }

    /** Links stored recently: an unchanged feed without an ETag is not inserted again every read (guarded by stories). */
    private final Map<String, Boolean> knownLinks = new java.util.LinkedHashMap<>(16, 0.75f, false) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > 20_000;
        }
    };
    static final int RETENTION_DAYS = 45;
    private volatile LocalDate purgedDay;

    NewsService(NewsStore store, TelegramNotifier telegram, MarketEvents events, TradingDays tradingDays,
                @Value("${autotrade.news.enabled:false}") boolean enabled,
                @Value("${autotrade.news.sources-file:config/news/news-sources.v2.yaml}") String sourcesFile,
                @Value("${autotrade.news.hourly-cap:10}") int hourlyCap,
                @Value("${autotrade.news.owner-chat:true}") boolean ownerChat,
                @Value("${autotrade.news.stocks-file:config/news/nifty-stocks.v1.yaml}") String stocksFile,
                @Value("${autotrade.news.weights-dir:config/reference/weights}") String weightsDir) {
        this.store = store;
        this.telegram = telegram;
        this.events = events;
        this.tradingDays = tradingDays;
        this.enabled = enabled;
        this.sourcesFile = sourcesFile;
        this.hourlyCap = hourlyCap;
        this.ownerChat = ownerChat;
        this.stocksFile = stocksFile;
        this.weightsDir = weightsDir;
    }

    /** Tests: the NIFTY stocks headlines are matched against. */
    NewsService withStocks(Constituents stocks) {
        this.stocks = stocks;
        return this;
    }

    /** Tests: the clock every time decision reads. */
    NewsService withClock(Clock clock) {
        this.clock = clock;
        return this;
    }

    /** Whether the 08:45 brief carries the day's events (the event reminders then skip their 08:40 list). */
    boolean briefsOn() {
        return running;
    }

    // ------------------------------------------------------------------ lifecycle

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        try {
            startNews();
        } catch (Throwable e) {                                    // review 2 Dec 2026: never fail the worker's start
            log.error("news: not started ({}); trading is unaffected", e.toString());
        }
    }

    private void startNews() {
        if (!enabled) {
            log.info("news: off (autotrade.news.enabled=false)");
            return;
        }
        try {
            config = NewsSource.load(Path.of(sourcesFile));
        } catch (RuntimeException e) {
            log.error("news: sources file {} not usable ({}): news stays off", sourcesFile, e.getMessage());
            return;
        }
        fetcher = new NewsFetcher(config.userAgent(), config.timeout());
        try {
            stocks = Constituents.load(Path.of(stocksFile), Path.of(weightsDir));
            log.info("news: {} NIFTY stocks, weights as of {}", stocks.size(), stocks.weightsAsOf());
        } catch (RuntimeException e) {
            log.error("news: NIFTY stocks not loaded ({}): stock news is not kept", e.getMessage());
        }
        timer = Executors.newScheduledThreadPool(2, r -> Thread.ofPlatform().name("news-timer").daemon(true).unstarted(r));
        readers = Executors.newFixedThreadPool(4, r -> Thread.ofPlatform().name("news-reader").daemon(true).unstarted(r));
        timer.scheduleWithFixedDelay(guard("start", this::waitForSchema), 0, 5, TimeUnit.MINUTES);
    }

    private void waitForSchema() {
        if (running) {
            return;
        }
        if (!store.ready()) {
            log.warn("news: schema news (V68) not applied yet: start trading-core first; checking again in 5 min");
            return;
        }
        int[] retag = store.retag(i -> Topics.tag(i.tier(), i.title(), i.summary(), stocks), KEEP);
        if (retag[0] + retag[1] > 0) {
            log.info("news: re-tagged stored items: {} kept, {} removed (below importance {})", retag[0], retag[1], KEEP);
        }
        synchronized (stories) {
            for (NewsStore.Recent r : store.recent(clock.instant().minus(Duration.ofDays(3)))) {
                knownLinks.put(r.link(), Boolean.TRUE);
                if (!r.at().isBefore(clock.instant().minus(STORY_WINDOW))) {
                    recent.add(new Story(r.id(), Stories.words(r.title()), r.root(), r.tier(), r.at()));
                }
            }
        }
        running = true;
        log.info("news: on, {} sources ({}), hourly cap {}", config.sources().size(), config.version(), hourlyCap);
        timer.scheduleWithFixedDelay(guard("read", this::readDue), 5, 15, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(guard("moves", this::detectMoves), 30, 20, TimeUnit.SECONDS);
        timer.scheduleWithFixedDelay(guard("daily", this::daily), 20, 30, TimeUnit.SECONDS);
    }

    @Override
    public void destroy() {
        running = false;
        if (timer != null) {
            timer.shutdownNow();
        }
        if (readers != null) {
            readers.shutdownNow();
        }
        if (sender instanceof ExecutorService e) {
            e.shutdown();                                         // queued messages still go out, for a few seconds
            try {
                if (!e.awaitTermination(5, TimeUnit.SECONDS)) {
                    log.warn("news: {} message(s) not sent at shutdown", e.shutdownNow().size());
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private static Runnable guard(String name, Runnable work) {
        return () -> {
            try {
                work.run();
            } catch (Throwable e) {
                log.warn("news {}: {}", name, e.toString());       // never kills the schedule (an Error would)
            }
        };
    }

    // ------------------------------------------------------------------ reading

    private boolean marketHours(ZonedDateTime now) {
        LocalTime t = now.toLocalTime();
        return tradingDays.isTradingDay(now.toLocalDate()) && !t.isBefore(LocalTime.of(9, 0)) && t.isBefore(LocalTime.of(15, 45));
    }

    private void readDue() {
        Instant now = clock.instant();
        boolean market = marketHours(now.atZone(NewsStore.IST));
        for (NewsSource s : config.sources()) {
            Instant due = nextRead.getOrDefault(s.id(), Instant.EPOCH);
            if (now.isBefore(due) || !reading.add(s.id())) {
                continue;
            }
            Duration every = market ? s.poll() : s.poll().multipliedBy(3).compareTo(Duration.ofSeconds(60)) < 0
                    ? Duration.ofSeconds(60) : s.poll().multipliedBy(3);
            nextRead.put(s.id(), now.plus(every));
            readers.execute(() -> {
                try {
                    guard("read " + s.id(), () -> read(s)).run();
                } finally {
                    reading.remove(s.id());
                }
            });
        }
    }

    /** Reads one source and stores (and alerts) what is new. Failures are recorded, with a growing wait. */
    void read(NewsSource s) {
        Optional<NewsStore.SourceState> state = store.sourceState(s.id());
        boolean primed = state.map(NewsStore.SourceState::primed).orElse(false);
        try {
            NewsFetcher.Result r = fetcher.fetch(s.url(), state.map(NewsStore.SourceState::etag).orElse(null),
                    state.map(NewsStore.SourceState::lastModified).orElse(null));
            int added = 0;
            if (!r.notModified()) {
                for (FeedItem item : FeedParser.parse(r.body(), s.zone())) {
                    if (accept(s, item, primed)) {
                        added++;
                    }
                }
            }
            store.sourceOk(s.id(), added, r.etag(), r.lastModified());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            store.sourceFailed(s.id(), e.getClass().getSimpleName() + ": " + e.getMessage());
            int failures = store.sourceState(s.id()).map(NewsStore.SourceState::failures).orElse(1);
            // back off: 1, 2, 4 ... 15 minutes
            long wait = Math.min(15, 1L << Math.min(4, failures - 1));
            nextRead.put(s.id(), clock.instant().plus(Duration.ofMinutes(wait)));
            log.info("news source {}: {} (failure {} in a row, next try in {} min)", s.id(), e.getMessage(), failures, wait);
        }
    }

    /** Stores one feed item if it is market news and new; alerts when it qualifies. Returns whether it was stored. */
    boolean accept(NewsSource s, FeedItem item, boolean primed) {
        Topics.Tagged tagged = Topics.tag(s.tier(), item.title(), item.summary(), stocks);
        if (tagged.importance() < KEEP) {
            return false;                                          // user 2 Dec 2026: only the important ones are kept
        }
        Instant now = clock.instant();
        Instant published = item.published();
        if (published != null && published.isBefore(now.minus(Duration.ofDays(2)))) {
            return false;                                          // old news: not stored
        }
        Set<String> topics = tagged.tags();
        // an aggregator repeats the title (and its outlet) as the summary: shown once
        String bare = Stories.bareTitle(item.title());
        String summary = item.summary().startsWith(bare) || bare.startsWith(item.summary()) ? "" : item.summary();
        Set<String> words = Stories.words(item.title());
        // an aggregator's item names its outlet at the end of the title: that outlet, not "Google News", counts
        String publisher = s.url().getHost().endsWith("news.google.com") && Stories.suffixPublisher(item.title()) != null
                ? Stories.suffixPublisher(item.title()) : s.publisher();
        Story best = null;
        Optional<Long> id;
        long root;
        synchronized (stories) {
            if (knownLinks.putIfAbsent(item.link(), Boolean.TRUE) != null) {
                return false;                                      // stored on an earlier read (or being stored now)
            }
            recent.removeIf(st -> st.at().isBefore(now.minus(STORY_WINDOW)));
            double bestScore = 0;
            for (Story st : recent) {
                // review 2 Dec 2026: an official release never joins a press story (it would be sent, or listed, under
                // the press headline, or not at all once that story had alerted); press items may join an official one
                if (s.tier() == Tier.OFFICIAL && st.rootTier() != Tier.OFFICIAL) {
                    continue;
                }
                double sim = Stories.match(words, st.words());
                if (sim > bestScore) {
                    best = st;
                    bestScore = sim;
                }
            }
            // the match and the insert under one lock (2 Dec 2026: done apart, two readers carrying the same story at the
            // same moment both made it a new story; news has its own pool, so this lock never waits on trading's)
            Long storyId = best == null ? null : best.root();
            id = store.insert(s.id(), s.tier(), publisher, item.title(), item.link(), summary, published, now, topics,
                    tagged.importance(), storyId);
            if (id.isEmpty()) {
                return false;                                      // already stored (same link)
            }
            root = storyId == null ? id.get() : storyId;
            recent.add(new Story(id.get(), words, root, best == null ? s.tier() : best.rootTier(),
                    published == null ? now : published));
        }
        Instant at = published == null || published.isAfter(now) ? now : published;
        if (primed && !at.isBefore(now.minus(FRESH))) {
            alertItem(id.get(), root, s.tier(), tagged.importance());
        }
        return true;
    }

    /**
     * An item that qualifies, in its own words: important (3), official (2+), or its story developing (2+ with 3+ outlets
     * in the hour). Each story sends each kind once (a developing story can still be confirmed by an official release).
     */
    private void alertItem(long id, long root, Tier tier, int importance) {
        Optional<Headline> item = store.item(id, root);
        Optional<Headline> story = store.story(root);
        if (item.isEmpty() || story.isEmpty()) {
            return;
        }
        Headline h = item.get(), st = story.get();
        boolean stock = !Messages.stocks(h).isEmpty();
        if (importance >= 3) {
            dispatch("story:" + root + ":" + IMPORTANT, IMPORTANT, stock ? Messages.stock(h) : tier == Tier.OFFICIAL
                    ? Messages.official(h, store.summary(id)) : Messages.developing(h));
        } else if (tier == Tier.OFFICIAL && importance >= 2) {
            dispatch("story:" + root + ":" + OFFICIAL, OFFICIAL, Messages.official(h, store.summary(id)));
        } else if (tier == Tier.WIRE && officialSentWithin(root, Duration.ofMinutes(15))) {
            // the official release's title is a document name ("Monetary Policy Statement"); the first wire report on
            // it usually says what was decided (review 2 Dec 2026)
            dispatch("story:" + root + ":" + DETAIL, DETAIL, Messages.detail(h));
        } else if (st.importance() >= 2 && st.sources() >= (stock ? 2 : 3)
                && !st.at().isBefore(clock.instant().minus(Duration.ofHours(1)))
                && !store.claimed("story:" + root + ":" + IMPORTANT) && !store.claimed("story:" + root + ":" + OFFICIAL)) {
            // a NIFTY stock's event alerts once two outlets carry it (one could be wrong); other stories at three
            dispatch("story:" + root + ":" + DEVELOPING, DEVELOPING, stock ? Messages.stock(st) : Messages.developing(st));
        }
    }

    private boolean officialSentWithin(long root, Duration within) {
        Instant since = clock.instant().minus(within);
        return store.claimedAt("story:" + root + ":" + IMPORTANT).filter(at -> at.isAfter(since)).isPresent()
                || store.claimedAt("story:" + root + ":" + OFFICIAL).filter(at -> at.isAfter(since)).isPresent();
    }

    /** A scheduled-event reminder (MarketEventReminders): to the owner and every subscriber, once per key. */
    void relay(String key, String text) {
        dispatch(key, BRIEF, text);
    }

    // ------------------------------------------------------------------ alerts

    /** Sends once per key: the owner's chat always, subscribers by level; capped per hour; quiet at night. */
    void dispatch(String key, String kind, String text) {
        ZonedDateTime now = clock.instant().atZone(NewsStore.IST);
        LocalTime t = now.toLocalTime();
        boolean quiet = !BRIEF.equals(kind) && (t.isBefore(LocalTime.of(7, 0)) || !t.isBefore(LocalTime.of(22, 0)));
        boolean capped = CAPPED.contains(kind) && store.sentSince(clock.instant().minus(Duration.ofHours(1)), CAPPED)
                >= hourlyCap;
        if (quiet || capped) {
            store.claim(key, quiet ? "QUIET" : "CAPPED", text, clock.instant());    // never sent later: it is in the next brief instead
            return;
        }
        if (!store.claim(key, kind, text, clock.instant())) {
            return;                                               // already sent (this run or before a restart)
        }
        String admin = telegram.adminChat();
        List<Long> users = SOURCE.equals(kind) ? List.of() : store.subscribers().stream()
                .filter(sub -> "ALL".equals(sub.level()) || IMPORTANT_KINDS.contains(kind))
                .filter(sub -> !ownerChat || admin == null || !admin.equals(sub.chat()))    // never twice to one chat
                .map(NewsStore.Subscriber::appUserId).toList();
        // review 2 Dec 2026: a Telegram call can take ~25 s per person; sent in order on its own thread, so reading the
        // feeds and watching the market never wait on Telegram
        Instant claimed = clock.instant();
        sender.execute(() -> {
            try {
                long late = Duration.between(claimed, clock.instant()).toMinutes();
                if (late >= 5 && (MOVE.equals(kind) || DEVELOPING.equals(kind))) {
                    log.warn("news: {} not sent, {} min late (Telegram slow or down)", key, late);
                    return;                                       // a move told 5 minutes late misleads: on the page only
                }
                String body = late >= 2 ? "(delayed " + late + " min) " + text : text;
                // the owner's chat, without the admin phone push (that carries kill-switch and exit alerts: news must not
                // bury them); subscribers get their chat and, if they allowed it, their phone
                if ((ownerChat || SOURCE.equals(kind)) && admin != null) {
                    telegram.sendTo(admin, body);
                }
                users.forEach(u -> telegram.sendToUser(u, body, true));
            } catch (RuntimeException e) {
                log.warn("news: sending {} failed: {}", key, e.toString());
            }
        });
    }

    /** Sends in order, one message at a time; tests replace it with the calling thread. */
    private java.util.concurrent.Executor sender = new java.util.concurrent.ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(200), r -> Thread.ofPlatform().name("news-sender").daemon(true)
            .unstarted(r), (r, e) -> log.warn("news: send queue full (Telegram down?): a message was dropped"));

    /** Tests: send on the calling thread. */
    NewsService sendingInline() {
        this.sender = Runnable::run;
        return this;
    }

    // ------------------------------------------------------------------ moves

    private void detectMoves() {
        ZonedDateTime now = clock.instant().atZone(NewsStore.IST);
        LocalTime t = now.toLocalTime();
        LocalDate today = now.toLocalDate();
        if (!tradingDays.isTradingDay(today) || t.isBefore(LocalTime.of(9, 21)) || t.isAfter(LocalTime.of(15, 32))) {
            return;
        }
        ensureBaselines(today);
        LocalTime minute = t.withSecond(0).withNano(0);
        Map<String, MoveDetector.Move> found = new LinkedHashMap<>();
        for (String u : UNDERLYINGS) {
            List<MoveDetector.Bar> bars = store.barsFromTicks(u, today, minute.minusMinutes(12)).stream()
                    .filter(b -> b.minute().isBefore(minute)).toList();          // complete minutes only
            if (bars.isEmpty() || bars.getLast().minute().isBefore(minute.minusMinutes(3))) {
                continue;                                                        // no live data: nothing to judge
            }
            MoveDetector.Baseline baseline = baselines.get(u);
            if (baseline == null) {
                continue;
            }
            Optional<MoveDetector.Move> move = MoveDetector.evaluate(bars, baseline, u.equals(UNDERLYINGS.getFirst()));
            if (move.isEmpty()) {
                continue;
            }
            MoveDetector.Move m = move.get();
            Optional<LocalTime> last = store.lastFlag(u, today);
            if (last.isPresent() && !m.minute().isAfter(last.get().plus(MOVE_COOLDOWN))) {
                continue;
            }
            found.put(u, m);
        }
        if (!found.isEmpty()) {
            flag(today, found);                                   // NIFTY and SENSEX at the same minute: one message
        }
    }

    /** Records the moves of one minute (one or both indices) with their possible causes, and sends one message. */
    void flag(LocalDate day, Map<String, MoveDetector.Move> moves) {
        LocalTime minute = moves.values().iterator().next().minute();
        Instant at = day.atTime(minute).atZone(NewsStore.IST).toInstant().plusSeconds(59);
        List<Headline> causes = Messages.causes(store.headlines(at.minus(Duration.ofMinutes(25)), at.plus(Duration.ofMinutes(3)),
                1, 100), at);
        List<String> scheduled = events.active(at.atZone(NewsStore.IST)).stream().map(MarketEvents.Event::line).toList();
        String text = Messages.move(moves, causes, scheduled);
        boolean any = false;
        for (Map.Entry<String, MoveDetector.Move> e : moves.entrySet()) {
            MoveDetector.Move m = e.getValue();
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("window", m.window());
            detail.put("change", m.change());
            detail.put("points", m.points());
            detail.put("threshold", m.threshold());
            detail.put("future", m.future());
            detail.put("vix5", m.vix5());
            detail.put("volumeX", m.volumeX());
            String json = detail.entrySet().stream().map(d -> "\"" + d.getKey() + "\":" + (d.getValue() instanceof Double x
                    && !Double.isFinite(x) ? "null" : d.getValue())).collect(Collectors.joining(",", "{", "}"));
            any |= store.insertFlag(e.getKey(), day, minute, m.kind().name(), json, causes.stream().map(Headline::id).toList(),
                    text).isPresent();
        }
        if (any) {
            dispatch("move:" + day + ":" + minute, MOVE, text);
        }
    }

    private void ensureBaselines(LocalDate today) {
        if (today.equals(baselineDay) && baselines.size() == UNDERLYINGS.size()) {
            return;
        }
        for (String u : UNDERLYINGS) {
            baselines.put(u, MoveDetector.Baseline.of(store.history(u, today, HISTORY_SESSIONS)));
        }
        baselineDay = today;
        log.info("news: move baselines for {} from {} / {} sessions", today, baselines.get("NIFTY").days(),
                baselines.get("SENSEX").days());
    }

    // ------------------------------------------------------------------ daily

    private void daily() {
        ZonedDateTime now = clock.instant().atZone(NewsStore.IST);
        LocalDate today = now.toLocalDate();
        LocalTime t = now.toLocalTime();
        boolean tradingDay = tradingDays.isTradingDay(today);
        if (!t.isBefore(LocalTime.of(7, 0)) && t.isBefore(LocalTime.of(8, 0))) {
            overnight(today);
        }
        if (tradingDay && !t.isBefore(LocalTime.of(8, 45)) && t.isBefore(LocalTime.of(9, 15))) {
            preOpen(today);
        }
        if (tradingDay && !t.isBefore(LocalTime.of(15, 45)) && t.isBefore(LocalTime.of(17, 0))) {
            postClose(today);
        }
        if (!t.isBefore(LocalTime.of(15, 50)) || t.isBefore(LocalTime.of(9, 0))) {
            storeBars(today, tradingDay && !t.isBefore(LocalTime.of(15, 50)));
        }
        if (tradingDay && marketHours(now)) {
            staleSources(today);
        }
        if (!t.isBefore(LocalTime.of(16, 30)) && !today.equals(purgedDay)) {
            purgedDay = today;
            int n = store.purge(RETENTION_DAYS);
            if (n > 0) {
                log.info("news: removed {} item(s) older than {} days", n, RETENTION_DAYS);
            }
        }
    }

    /**
     * 07:00: what was held back at night (an overnight Fed decision, a shock), in one message, so nobody learns it only
     * at 08:45 (review 2 Dec 2026). Nothing when nothing was held.
     */
    void overnight(LocalDate today) {
        String key = "overnight:" + today;
        if (store.claimed(key)) {
            return;
        }
        Instant from = today.minusDays(1).atTime(21, 59).atZone(NewsStore.IST).toInstant();
        List<String> held = store.heldAtNight(from, today.atTime(7, 0).atZone(NewsStore.IST).toInstant());
        if (held.isEmpty()) {
            store.claim(key, "NONE", "", clock.instant());
            return;
        }
        dispatch(key, BRIEF, "OVERNIGHT · " + held.size() + " held back since 22:00:\n• " + held.stream()
                .map(m -> m.lines().findFirst().orElse(m)).collect(Collectors.joining("\n• ")));
    }

    void preOpen(LocalDate today) {
        if (store.claimed("brief:pre:" + today)) {
            return;
        }
        Instant since = previousClose(today);
        ZonedDateTime now = clock.instant().atZone(NewsStore.IST);
        List<Headline> top = Messages.top(store.headlines(since, clock.instant(), 2, 300), 6);
        List<String> todays = events.between(today.atStartOfDay(NewsStore.IST), today.plusDays(1).atStartOfDay(NewsStore.IST))
                .stream().map(e -> e.line() + (e.at().isBefore(now) ? " (done)" : "")).toList();
        dispatch("brief:pre:" + today, BRIEF, Messages.preOpen(today, cues(today), todays, top));
    }

    /** GIFT Nifty against NIFTY's last close: the implied gap in points and %, the brief's first fact. */
    String cues(LocalDate today) {
        Optional<double[]> gift = store.giftNifty();
        if (gift.isEmpty()) {
            return "";
        }
        double g = gift.get()[0], close = store.previousClose("NIFTY", today);
        if (Double.isNaN(close) || close <= 0) {
            return String.format(java.util.Locale.ROOT, "GIFT Nifty %,.0f", g);
        }
        return String.format(java.util.Locale.ROOT, "GIFT Nifty %,.0f vs NIFTY close %,.0f: %s%,.0f pts (%+.2f%%) implied gap",
                g, close, g >= close ? "+" : "−", Math.abs(g - close), (g / close - 1) * 100);
    }

    void postClose(LocalDate today) {
        if (store.claimed("brief:post:" + today)) {
            return;
        }
        List<String> moves = new ArrayList<>();
        for (Map<String, Object> f : store.flags(today)) {
            String[] lines = String.valueOf(f.get("message")).split("\n");
            String what = lines.length > 1 ? lines[1] : "";
            String cause = java.util.Arrays.stream(lines).filter(l -> l.startsWith("1) ")).findFirst()
                    .map(l -> "possible cause: " + l.substring(3)).orElse("cause unknown");
            moves.addFirst(f.get("minute") + " " + f.get("underlying") + ": " + what + "; " + cause);
        }
        List<Headline> top = Messages.top(store.headlines(today.atTime(9, 0).atZone(NewsStore.IST).toInstant(),
                clock.instant(), 2, 300), 6);
        LocalDate next = nextTradingDay(today);
        List<String> tonight = events.between(clock.instant().atZone(NewsStore.IST), next.atTime(9, 15).atZone(NewsStore.IST))
                .stream().map(e -> (e.at().toLocalDate().equals(today) ? "" : e.at().toLocalDate() + " ") + e.line()).toList();
        dispatch("brief:post:" + today, BRIEF, Messages.postClose(today, moves, top, tonight));
    }

    /**
     * After the close: today's minute bars; and, outside market hours, any of the last sessions not stored yet (the
     * detector's history), then the baselines are rebuilt.
     */
    private void storeBars(LocalDate today, boolean includeToday) {
        String key = today + ":" + includeToday;                  // before 09:00 the history, after 15:50 today as well
        if (key.equals(barsStoredKey)) {
            return;
        }
        barsStoredKey = key;                                      // once per window even if it fails (no 30 s rescans)
        int stored = 0;
        LocalDate d = includeToday ? today : today.minusDays(1);
        for (int sessions = 0; sessions < HISTORY_SESSIONS + 5; d = d.minusDays(1)) {
            if (!tradingDays.isTradingDay(d)) {
                continue;
            }
            sessions++;
            for (String u : UNDERLYINGS) {
                if (store.hasBars(u, d)) {
                    continue;
                }
                List<MoveDetector.Bar> bars = store.barsFromTicks(u, d, null);
                if (bars.size() >= 30) {
                    store.saveBars(u, d, bars);
                    stored++;
                }
            }
        }
        baselineDay = null;                                       // rebuilt at the next detection
        if (stored > 0) {
            log.info("news: stored {} session(s) of minute bars", stored);
        }
    }

    private void staleSources(LocalDate today) {
        Instant now = clock.instant();
        for (NewsStore.SourceState s : store.sourceStates()) {
            if (s.failures() == 0 || s.lastErrorAt() == null) {
                continue;
            }
            Instant since = s.lastOk();
            if (since != null && since.isAfter(now.minus(Duration.ofMinutes(30)))) {
                continue;
            }
            dispatch("source:" + s.sourceId() + ":" + today, SOURCE, "News source " + s.sourceId() + " cannot be read "
                    + (since == null ? "since this worker started" : "since " + since.atZone(NewsStore.IST).toLocalTime()
                    .withNano(0) + " IST") + " (" + s.failures() + " failures: " + s.lastError() + "). Other sources go on.");
        }
    }

    private Instant previousClose(LocalDate day) {
        LocalDate d = day.minusDays(1);
        while (!tradingDays.isTradingDay(d)) {
            d = d.minusDays(1);
        }
        return d.atTime(15, 30).atZone(NewsStore.IST).toInstant();
    }

    private LocalDate nextTradingDay(LocalDate day) {
        LocalDate d = day.plusDays(1);
        while (!tradingDays.isTradingDay(d)) {
            d = d.plusDays(1);
        }
        return d;
    }

    // ------------------------------------------------------------------ the screen

    NewsSource.Config config() {
        return config;
    }

    boolean running() {
        return running;
    }

    int hourlyCap() {
        return hourlyCap;
    }
}
