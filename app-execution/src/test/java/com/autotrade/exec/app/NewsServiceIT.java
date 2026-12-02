package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.autotrade.news.FeedItem;
import com.autotrade.news.MoveDetector;
import com.autotrade.news.NewsSource;
import com.autotrade.news.Tier;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The news service against the real schema (V68): items stored once per link and grouped into stories; nothing alerted
 * from a source's first read; an official decision alerted once (also after a "restart"), to the owner's chat and to
 * subscribers by level; quiet at night; a move recorded with the items just before it as possible causes.
 */
@Testcontainers(disabledWithoutDocker = true)
class NewsServiceIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 4);                 // a Friday, RBI policy day
    private static final String EXCHANGE = "../config/exchange/nse-bse-sessions.v3.yaml";
    private static final NewsSource RBI = new NewsSource("rbi-press", URI.create("https://example.test/rbi"), Tier.OFFICIAL,
            "RBI", Duration.ofSeconds(60), IST);
    private static final NewsSource ET = new NewsSource("et", URI.create("https://example.test/et"), Tier.MEDIA,
            "Economic Times", Duration.ofSeconds(60), IST);

    private static final com.autotrade.news.Constituents STOCKS = com.autotrade.news.Constituents.load(
            Path.of("../config/news/nifty-stocks.v1.yaml"), Path.of("../config/reference/weights"));
    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static long subscriberAll;
    private static long subscriberImportant;

    /** Captures what would go to Telegram. */
    static final class Captured extends TelegramNotifier {
        final List<String> admin = new ArrayList<>();
        final List<String> users = new ArrayList<>();

        Captured(Path dir) {
            super(new KiteLoginProperties(dir.toString(), dir.toString(), "https://example.test", "https://example.test",
                    "https://example.test", dir.resolve("none.env").toString()));
        }

        @Override
        void send(String text) {
            admin.add(text);
        }

        @Override
        String adminChat() {
            return "admin-chat";
        }

        @Override
        boolean sendTo(String chat, String text) {
            if ("admin-chat".equals(chat)) {
                admin.add(text);
            }
            return true;
        }

        @Override
        boolean sendToUser(long appUserId, String text, boolean alsoPush) {
            users.add(appUserId + ":" + text);
            return true;
        }
    }

    @TempDir
    Path dir;
    private Captured telegram;
    private NewsStore store;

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
        AccountStore accounts = new AccountStore(dataSource);
        subscriberAll = accounts.ensureUser("kc-all", "all");
        subscriberImportant = accounts.ensureUser("kc-important", "important");
    }

    @AfterAll
    static void stop() {
        if (dataSource != null) {
            dataSource.close();
        }
        if (postgres != null) {
            postgres.stop();
        }
    }

    @BeforeEach
    void clean() {
        jdbc.update("truncate news.item, news.source_state, news.alert_log, news.move_flag, news.minute_bar, news.subscriber");
        telegram = new Captured(dir);
        store = new NewsStore(dataSource);
        store.setLevel(subscriberAll, "ALL");
        store.setLevel(subscriberImportant, "IMPORTANT");
    }

    private NewsService service(String istTime) {
        Clock clock = Clock.fixed(DAY.atTime(LocalTime.parse(istTime)).atZone(IST).toInstant(), IST);
        return new NewsService(store, telegram, new MarketEvents(MarketEvents.load(Path.of(
                "../config/events/market-events.v1.yaml")), "v1"), new TradingDays(EXCHANGE), true, "unused", 10, true, "unused", "unused")
                .withClock(clock).sendingInline().withStocks(STOCKS);
    }

    private static FeedItem item(String title, String link, String istTime) {
        return new FeedItem(title, link, DAY.atTime(LocalTime.parse(istTime)).atZone(IST).toInstant(), "");
    }

    @Test
    void anOfficialDecisionIsSentOnceToTheOwnerAndBothSubscriberLevelsButNotFromAFirstRead() {
        NewsService news = service("10:02");
        FeedItem decision = item("Monetary Policy Statement, 2026-27: RBI raises repo rate by 25 bps to 5.75%",
                "https://rbi.example/1", "10:00");
        assertThat(news.accept(RBI, decision, false)).as("stored").isTrue();
        assertThat(telegram.admin).as("a first read is the backlog: nothing sent").isEmpty();

        FeedItem second = item("Governor's Statement: RBI raises repo rate by 25 bps", "https://rbi.example/2", "10:01");
        assertThat(news.accept(RBI, second, true)).isTrue();
        assertThat(telegram.admin).singleElement().asString().startsWith("RBI (official) · 10:01: Governor's Statement");
        assertThat(telegram.users).hasSize(2).anyMatch(u -> u.startsWith(subscriberImportant + ":"));
        assertThat(news.accept(RBI, second, true)).as("the same link again").isFalse();

        long root = jdbc.queryForObject("select coalesce(story_id, id) from news.item where link = 'https://rbi.example/2'",
                Long.class);
        assertThat(root).as("both statements are one story").isEqualTo(jdbc.queryForObject(
                "select id from news.item where link = 'https://rbi.example/1'", Long.class));
        NewsService restarted = service("10:03");
        restarted.dispatch("story:" + root + ":" + NewsService.IMPORTANT, NewsService.IMPORTANT, "again");
        assertThat(telegram.admin).as("sent once, across a restart").hasSize(1);
    }

    @Test
    void theSameStoryFromSeveralOutletsIsOneStoryAndAMediaItemAloneIsNotAlerted() {
        NewsService news = service("11:00");
        news.accept(ET, item("Rupee falls 55 paise to 92.97 against US dollar as crude oil prices surge",
                "https://et.example/1", "10:58"), true);
        assertThat(telegram.admin).as("one outlet, not official: feed only").isEmpty();
        NewsSource bs = new NewsSource("bs", URI.create("https://example.test/bs"), Tier.MEDIA, "Business Standard",
                Duration.ofSeconds(60), IST);
        NewsSource mint = new NewsSource("mint", URI.create("https://example.test/mint"), Tier.MEDIA, "Mint",
                Duration.ofSeconds(60), IST);
        news.accept(bs, item("Rupee falls 55 paise to 92.97 against dollar as crude prices surge", "https://bs.example/1",
                "10:59"), true);
        news.accept(mint, item("Rupee falls 55 paise to 92.97 vs US dollar; crude oil prices surge", "https://mint.example/1",
                "10:59"), true);
        assertThat(jdbc.queryForObject("select count(distinct coalesce(story_id, id)) from news.item", Integer.class))
                .isEqualTo(1);
        assertThat(telegram.admin).singleElement().asString().startsWith("DEVELOPING: Rupee falls").contains("3 outlets");
        assertThat(telegram.users).as("ALL gets it, IMPORTANT does not").singleElement().asString()
                .startsWith(subscriberAll + ":");
    }

    @Test
    void anOfficialReleaseNeverJoinsAPressStoryAndIsSentInItsOwnWords() {
        NewsService news = service("10:02");
        news.accept(ET, item("RBI keeps repo rate unchanged at 5.5% today, say economists", "https://et.example/7", "09:40"),
                true);
        news.accept(RBI, item("Monetary Policy Statement: RBI keeps repo rate unchanged at 5.5%", "https://rbi.example/7",
                "10:00"), true);
        assertThat(jdbc.queryForObject("select story_id from news.item where link = 'https://rbi.example/7'", Long.class))
                .isNull();
        assertThat(telegram.admin).singleElement().asString().startsWith("RBI (official) · 10:00: Monetary Policy Statement")
                .contains("https://rbi.example/7");
    }

    @Test
    void theHourlyCapNeverHoldsBackAnOfficialDecision() {
        NewsService news = service("10:30");
        for (int i = 0; i < 12; i++) {
            news.dispatch("move:test:" + i, NewsService.MOVE, "move " + i);
        }
        assertThat(telegram.admin).as("moves capped at 10 an hour").hasSize(10);
        news.accept(RBI, item("Monetary Policy Statement: RBI raises repo rate by 25 bps", "https://rbi.example/cap",
                "10:29"), true);
        assertThat(telegram.admin).hasSize(11).last().asString().startsWith("RBI (official)");
    }

    @Test
    void whatWasHeldAtNightGoesOutAt0700() {
        service("23:30").accept(RBI, item("RBI raises repo rate by 50 bps in an unscheduled policy statement",
                "https://rbi.example/n1", "23:29"), true);
        Clock seven = Clock.fixed(DAY.plusDays(1).atTime(7, 0, 30).atZone(IST).toInstant(), IST);
        NewsService morning = new NewsService(store, telegram, new MarketEvents(java.util.List.of(), "none"),
                new TradingDays(EXCHANGE), true, "unused", 10, true, "unused", "unused").withClock(seven).sendingInline();
        morning.overnight(DAY.plusDays(1));
        morning.overnight(DAY.plusDays(1));
        assertThat(telegram.admin).singleElement().asString().startsWith("OVERNIGHT · 1 held back").contains("RBI (official)");
    }

    @Test
    void tipsAndWrapsAreNotKeptAndAHeavyNiftyStocksResultIsSentAtOnce() {
        NewsService news = service("16:10");
        assertThat(news.accept(ET, item("Nifty bias bullish above 25,600; Vinay Rajani picks BHEL, GE Vernova",
                "https://et.example/tip", "16:05"), true)).as("a tip").isFalse();
        assertThat(news.accept(ET, item("Sensex, Nifty extend losses for second day as oil prices surge",
                "https://et.example/wrap", "16:05"), true)).as("a wrap").isFalse();
        assertThat(news.accept(ET, item("HDFC Bank Q3 net profit rises 12% to Rs 18,340 crore, beats estimates",
                "https://et.example/hdfc", "16:08"), true)).isTrue();
        assertThat(telegram.admin).singleElement().asString().startsWith("NIFTY STOCK · HDFCBANK 9.85% of NIFTY")
                .contains("Q3 net profit");
        assertThat(jdbc.queryForObject("select importance from news.item where link = 'https://et.example/hdfc'",
                Integer.class)).isEqualTo(3);
    }

    @Test
    void aLighterNiftyStocksEventAlertsOnceTwoOutletsCarryIt() {
        NewsService news = service("11:00");
        NewsSource bs = new NewsSource("bs", URI.create("https://example.test/bs"), Tier.MEDIA, "Business Standard",
                Duration.ofSeconds(60), IST);
        news.accept(ET, item("SEBI bars Wipro promoter entity from markets over insider trading", "https://et.example/w1",
                "10:58"), true);
        assertThat(telegram.admin).as("one outlet").isEmpty();
        news.accept(bs, item("SEBI bars Wipro promoter entity from securities markets over insider trading",
                "https://bs.example/w1", "10:59"), true);
        assertThat(telegram.admin).singleElement().asString().startsWith("NIFTY STOCK · WIPRO 0.45% of NIFTY")
                .contains("2 outlets");
    }

    @Test
    void storedNoiseIsRemovedWhenTheRulesChange() {
        long tip = store.insert("et", Tier.MEDIA, "ET", "Stocks to buy today: top picks", "https://et.example/old-tip", "",
                null, Instant.parse("2026-12-04T03:00:00Z"), java.util.Set.of("MARKET_MOVE"), 1, null).orElseThrow();
        long cpi = store.insert("et", Tier.MEDIA, "ET", "US CPI rises 0.4% in November", "https://et.example/old-cpi", "",
                null, Instant.parse("2026-12-04T03:00:00Z"), java.util.Set.of("US_DATA"), 1, null).orElseThrow();
        store.insert("bs", Tier.MEDIA, "BS", "Stocks to buy today: top picks", "https://bs.example/old-tip", "", null,
                Instant.parse("2026-12-04T03:01:00Z"), java.util.Set.of("MARKET_MOVE"), 1, tip);
        int[] r = store.retag(i -> com.autotrade.news.Topics.tag(i.tier(), i.title(), i.summary(), STOCKS), NewsService.KEEP);
        assertThat(r).containsExactly(1, 2);
        assertThat(jdbc.queryForObject("select importance from news.item where id = ?", Integer.class, cpi)).isEqualTo(2);
        assertThat(jdbc.queryForObject("select count(*) from news.item", Integer.class)).isEqualTo(1);
    }

    @Test
    void nothingIsSentAtNight() {
        NewsService news = service("23:30");
        news.accept(RBI, item("RBI raises repo rate by 50 bps in an unscheduled policy statement", "https://rbi.example/9",
                "23:29"), true);
        assertThat(telegram.admin).isEmpty();
        assertThat(jdbc.queryForObject("select kind from news.alert_log", String.class)).isEqualTo("QUIET");
    }

    @Test
    void aMoveIsRecordedWithTheItemsJustBeforeItAsPossibleCauses() {
        NewsService news = service("10:06");
        news.accept(RBI, item("Monetary Policy Statement: RBI raises repo rate by 25 bps to 5.75%", "https://rbi.example/5",
                "10:00"), true);
        MoveDetector.Move move = new MoveDetector.Move(MoveDetector.Kind.PRICE, LocalTime.of(10, 5), 5, -0.006, -147, 0.0025,
                24_350, 13.1, 13.9, 0.06, 0.04, Double.NaN);
        MoveDetector.Move sensex = new MoveDetector.Move(MoveDetector.Kind.PRICE, LocalTime.of(10, 5), 5, -0.0058, -470,
                0.0025, 80_100, 13.1, 13.9, 0.06, 0.04, Double.NaN);
        java.util.Map<String, MoveDetector.Move> both = new java.util.LinkedHashMap<>();
        both.put("NIFTY", move);
        both.put("SENSEX", sensex);
        news.flag(DAY, both);
        String message = jdbc.queryForObject("select message from news.move_flag where underlying = 'NIFTY'", String.class);
        assertThat(message.lines().findFirst().orElseThrow()).isEqualTo("NIFTY fut −147 pts (−0.60%) in 5 min to 24,350 · "
                + "SENSEX fut −470 pts (−0.58%) in 5 min to 80,100 · 10:05");
        assertThat(message).contains("Just before (possible causes, not confirmed)").contains("RBI raises repo rate")
                .contains("During: 10:00 IST RBI");
        assertThat(telegram.admin).as("one message for both indices").filteredOn(t -> t.startsWith("NIFTY fut")).hasSize(1);
        news.flag(DAY, both);
        assertThat(jdbc.queryForObject("select count(*) from news.move_flag", Integer.class)).as("once per minute and index")
                .isEqualTo(2);
        assertThat(telegram.admin).filteredOn(t -> t.startsWith("NIFTY fut")).hasSize(1);
    }

    @Test
    void everyQueryBehindTheNewsPageAndTheBannerRuns() {
        // review 2 Dec 2026: the moves query had a bare keyword alias ("minute") and failed on the first page load;
        // nothing had run it. Every read the page, the banner and the briefs use runs here against the real schema.
        NewsService news = service("10:06");
        news.accept(ET, item("Rupee falls 55 paise to 92.97 against US dollar as crude oil prices surge",
                "https://et.example/q", "10:01"), true);
        news.flag(DAY, java.util.Map.of("NIFTY", new MoveDetector.Move(MoveDetector.Kind.PRICE, LocalTime.of(10, 5), 5,
                -0.006, -147, 0.0025, 24_350, 13.1, 13.9, 0.06, 0.04, Double.NaN)));
        Instant from = DAY.atStartOfDay(IST).toInstant();
        assertThat(store.feed(from, 1, null, null, 50)).isNotEmpty().first()
                .satisfies(r -> assertThat(r).containsKeys("at", "topics", "story", "sources"));
        assertThat(store.feed(from, 1, "MEDIA", "RUPEE", 50)).hasSize(1);
        assertThat(store.flags(DAY)).singleElement().satisfies(f -> assertThat(f.get("minute")).isEqualTo("10:05"));
        assertThat(store.alerts(from, 50)).isNotEmpty().first().satisfies(r -> assertThat(r).containsKey("sent"));
        assertThat(store.headlines(from, DAY.plusDays(1).atStartOfDay(IST).toInstant(), 1, 50)).isNotEmpty();
        store.sourceOk("et", 1, "\"etag\"", null);
        store.sourceFailed("bs", "HTTP 500");
        assertThat(store.sourceStates()).hasSize(2);
        assertThat(store.level(subscriberAll)).isEqualTo("ALL");
        assertThat(store.telegramLinked(subscriberAll)).isFalse();
        assertThat(store.previousClose("NIFTY", DAY)).isNaN();
        assertThat(store.giftNifty()).isEmpty();
        assertThat(store.heldAtNight(from, DAY.plusDays(1).atStartOfDay(IST).toInstant())).isEmpty();
        assertThat(store.lastFlag("NIFTY", DAY)).contains(LocalTime.of(10, 5));
        assertThat(store.history("NIFTY", DAY, 20)).isEmpty();
        assertThat(store.purge(45)).isZero();
    }

    @Test
    void briefsGoOnceADayWithTheDaysEvents() {
        NewsService news = service("08:45");
        news.preOpen(DAY);
        news.preOpen(DAY);
        assertThat(telegram.admin).singleElement().asString().startsWith("PRE-OPEN").contains("RBI");
        assertThat(telegram.users).as("briefs go to both levels").hasSize(2);
    }

    @Test
    void minuteBarsAreBuiltFromStoredTicks() {
        LocalDate day = LocalDate.of(2026, 12, 3);
        long manifest = 1;                                    // md.future_tick has no foreign key on its manifest
        Instant t0 = day.atTime(9, 15, 5).atZone(IST).toInstant();
        for (int i = 0; i < 40; i++) {
            jdbc.update("insert into md.future_tick (manifest_id, session_date, underlying, recv_ts, src_seq, "
                    + "instrument_token, symbol, expiry, price, volume) values (?, ?, 'NIFTY', ?, ?, 1, 'NIFTY FUT', ?, ?, ?)",
                    manifest, day, java.sql.Timestamp.from(t0.plusSeconds(60L * i)), i, day.plusDays(20), 24_000.0 + i,
                    1_000L * (i + 1));
        }
        List<MoveDetector.Bar> bars = store.barsFromTicks("NIFTY", day, null);
        assertThat(bars).hasSize(40);
        assertThat(bars.get(5).volume()).isEqualTo(1_000L);
        assertThat(bars.getFirst().minute()).isEqualTo(LocalTime.of(9, 15));
    }
}
