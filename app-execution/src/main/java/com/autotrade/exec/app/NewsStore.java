package com.autotrade.exec.app;

import java.sql.Array;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.autotrade.news.Headline;
import com.autotrade.news.MoveDetector;
import com.autotrade.news.Tier;

/**
 * The news schema (V68): items, sources' state, the move detector's minute bars and flags, the sent-message log and the
 * subscribers. Reads md.future_tick / md.index_tick only to build minute bars (one session at a time, by time range).
 */
@Component
class NewsStore implements org.springframework.beans.factory.DisposableBean {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final String AT = "case when i.published_at is not null and i.published_at <= i.seen_at "
            + "+ interval '5 minutes' then i.published_at else i.seen_at end";

    /** One outlet however a feed names it: "The Economic Times" (Google News) = "Economic Times", "Mint" = "livemint.com". */
    static final String OUTLET = "regexp_replace(regexp_replace(lower(j.publisher), '^the |\\.(com|in)$|^live', '', 'g'), "
            + "'[^a-z0-9]', '', 'g')";
    /** {@code AT >= ?} implies {@code seen_at >= ? - 5 min}: this prefix lets the seen_at index prune. */
    private static final String SEEN_FROM = "i.seen_at >= ?::timestamptz - interval '6 minutes' and ";

    private final JdbcTemplate jdbc;
    private final org.springframework.transaction.support.TransactionTemplate tx;
    private final com.zaxxer.hikari.HikariDataSource own;

    /**
     * Review 2 Dec 2026: news has its own small pool (3 connections, 5 s to get one, 10 s per query) instead of the
     * execution worker's, so a slow news query or a burst of feeds can never take a connection a trading lane waits for.
     */
    @org.springframework.beans.factory.annotation.Autowired
    NewsStore(@org.springframework.beans.factory.annotation.Value("${spring.datasource.url}") String url,
              @org.springframework.beans.factory.annotation.Value("${spring.datasource.username}") String user,
              @org.springframework.beans.factory.annotation.Value("${spring.datasource.password}") String password) {
        this(pool(url, user, password), true);
    }

    NewsStore(DataSource dataSource) {
        this(dataSource, false);
    }

    private NewsStore(DataSource dataSource, boolean owned) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.jdbc.setQueryTimeout(10);
        this.tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        this.own = owned ? (com.zaxxer.hikari.HikariDataSource) dataSource : null;
    }

    /** Opened on its first use: on a worker with news off it never starts (review 2 Dec 2026). */
    private static DataSource pool(String url, String user, String password) {
        com.zaxxer.hikari.HikariDataSource c = new com.zaxxer.hikari.HikariDataSource();
        c.setJdbcUrl(url);
        c.setUsername(user);
        c.setPassword(password);
        c.setPoolName("news");
        c.setMaximumPoolSize(3);
        c.setMinimumIdle(0);
        c.setConnectionTimeout(5_000);
        c.setIdleTimeout(120_000);
        c.setInitializationFailTimeout(-1);                  // the database not up yet is not a failed start
        return c;
    }

    @Override
    public void destroy() {
        if (own != null) {
            own.close();
        }
    }

    /** Whether V68 is applied (trading-core owns the migrations; until then the news service stays off). */
    boolean ready() {
        try {
            return jdbc.queryForObject("select to_regclass('news.item') is not null", Boolean.class);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------ sources

    record SourceState(String sourceId, Instant lastOk, String lastError, Instant lastErrorAt, int failures, int lastItems,
                       String etag, String lastModified, boolean primed) {
    }

    Optional<SourceState> sourceState(String id) {
        return jdbc.query("select * from news.source_state where source_id = ?", (rs, i) -> new SourceState(
                rs.getString("source_id"), instant(rs.getTimestamp("last_ok")), rs.getString("last_error"),
                instant(rs.getTimestamp("last_error_at")), rs.getInt("failures"), rs.getInt("last_items"),
                rs.getString("etag"), rs.getString("last_modified"), rs.getBoolean("primed")), id).stream().findFirst();
    }

    List<SourceState> sourceStates() {
        return jdbc.query("select * from news.source_state order by source_id", (rs, i) -> new SourceState(
                rs.getString("source_id"), instant(rs.getTimestamp("last_ok")), rs.getString("last_error"),
                instant(rs.getTimestamp("last_error_at")), rs.getInt("failures"), rs.getInt("last_items"),
                rs.getString("etag"), rs.getString("last_modified"), rs.getBoolean("primed")));
    }

    void sourceOk(String id, int items, String etag, String lastModified) {
        jdbc.update("insert into news.source_state (source_id, last_ok, failures, last_items, etag, last_modified, primed) "
                + "values (?, now(), 0, ?, ?, ?, true) on conflict (source_id) do update set last_ok = now(), failures = 0, "
                + "last_items = excluded.last_items, etag = coalesce(excluded.etag, news.source_state.etag), "
                + "last_modified = coalesce(excluded.last_modified, news.source_state.last_modified), primed = true",
                id, items, etag, lastModified);
    }

    void sourceFailed(String id, String error) {
        String e = error == null ? "error" : error.length() > 300 ? error.substring(0, 300) : error;
        jdbc.update("insert into news.source_state (source_id, last_error, last_error_at, failures) values (?, ?, now(), 1) "
                + "on conflict (source_id) do update set last_error = excluded.last_error, last_error_at = now(), "
                + "failures = news.source_state.failures + 1", id, e);
    }

    // ------------------------------------------------------------------ items

    /** Stores a new item; its id, or empty when the link is already stored. */
    Optional<Long> insert(String sourceId, Tier tier, String publisher, String title, String link, String summary,
                          Instant published, Instant seen, Set<String> topics, int importance, Long storyId) {
        return jdbc.query("insert into news.item (source_id, tier, publisher, title, link, summary, published_at, seen_at, "
                        + "topics, importance, story_id) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) on conflict (link) do nothing "
                        + "returning id", (rs, i) -> rs.getLong(1), sourceId, tier.name(), publisher, title, link, summary,
                published == null ? null : Timestamp.from(published), Timestamp.from(seen), topics.toArray(new String[0]),
                importance, storyId).stream().findFirst();
    }

    /** Items seen since {@code since}, for the story clusterer: id, title, story root, publisher, time. */
    record Recent(long id, String title, long root, Tier tier, String link, Instant at) {
    }

    List<Recent> recent(Instant since) {
        return jdbc.query("select i.id, i.title, coalesce(i.story_id, i.id) as root, r.tier, i.link, " + AT + " as at "
                + "from news.item i join news.item r on r.id = coalesce(i.story_id, i.id) where i.seen_at >= ? order by i.id",
                (rs, i) -> new Recent(rs.getLong(1), rs.getString(2), rs.getLong(3), Tier.valueOf(rs.getString(4)),
                        rs.getString(5), rs.getTimestamp(6).toInstant()), Timestamp.from(since));
    }

    /** The stories (first items) whose time is in [from, to), with their outlets and highest importance. */
    List<Headline> headlines(Instant from, Instant to, int minImportance, int limit) {
        return jdbc.query("select i.id, i.tier, i.publisher, i.title, i.link, " + AT + " as at, s.importance, i.topics, "
                + "s.sources from news.item i join lateral (select max(j.importance) as importance, count(distinct " + OUTLET + ") "
                + "as sources from news.item j where j.id = i.id or j.story_id = i.id) s on true "
                + "where " + SEEN_FROM + "i.story_id is null and " + AT + " >= ? and " + AT + " < ? and s.importance >= ? "
                + "order by " + AT + " desc limit ?", (rs, i) -> headline(rs), Timestamp.from(from), Timestamp.from(from),
                Timestamp.from(to), minImportance, limit);
    }

    /** One story by its root id. */
    Optional<Headline> story(long root) {
        return jdbc.query("select i.id, i.tier, i.publisher, i.title, i.link, " + AT + " as at, s.importance, i.topics, "
                + "s.sources from news.item i join lateral (select max(j.importance) as importance, count(distinct " + OUTLET + ") "
                + "as sources from news.item j where j.id = i.id or j.story_id = i.id) s on true where i.id = ?",
                (rs, i) -> headline(rs), root).stream().findFirst();
    }

    /** One item by id, with its story's outlets and highest importance (the alert text is the item's own). */
    Optional<Headline> item(long id, long root) {
        return jdbc.query("select i.id, i.tier, i.publisher, i.title, i.link, " + AT + " as at, i.importance, i.topics, "
                + "s.sources from news.item i join lateral (select count(distinct " + OUTLET + ") as sources from news.item j "
                + "where j.id = ? or j.story_id = ?) s on true where i.id = ?", (rs, i) -> headline(rs), root, root, id)
                .stream().findFirst();
    }

    /** The screen's feed: every item (not only roots) in the span, newest first, with its story's outlet count. */
    List<Map<String, Object>> feed(Instant from, int minImportance, String tier, String topic, int limit) {
        List<Object> args = new ArrayList<>(List.of(Timestamp.from(from), Timestamp.from(from), minImportance));
        String where = "";
        if (tier != null) {
            where += " and i.tier = ?";
            args.add(tier);
        }
        if (topic != null) {
            where += " and ? = any(i.topics)";
            args.add(topic);
        }
        args.add(limit);
        return jdbc.queryForList("select i.id, i.tier, i.publisher, i.title, i.link, i.summary, " + Iso.of("(" + AT + ")") + " as at, "
                + "i.importance, array_to_string(i.topics, ',') as topics, coalesce(i.story_id, i.id) as story, "
                + "(select count(distinct " + OUTLET + ") from news.item j where j.id = coalesce(i.story_id, i.id) "
                + "or j.story_id = coalesce(i.story_id, i.id)) as sources from news.item i where " + SEEN_FROM + AT + " >= ? "
                + "and i.importance >= ?" + where
                + " order by " + AT + " desc, i.id desc limit ?", args.toArray());
    }

    private static Headline headline(java.sql.ResultSet rs) throws java.sql.SQLException {
        Array topics = rs.getArray("topics");
        return new Headline(rs.getLong("id"), Tier.valueOf(rs.getString("tier")), rs.getString("publisher"),
                rs.getString("title"), rs.getString("link"), rs.getTimestamp("at").toInstant(), rs.getInt("importance"),
                topics == null ? Set.of() : Set.of((String[]) topics.getArray()), rs.getInt("sources"));
    }

    // ------------------------------------------------------------------ minute bars

    /**
     * One session's minute bars of an index's nearest future (and India VIX), 09:15-15:30, from the stored ticks;
     * {@code since}: only bars from that minute (the live detector), null for the whole session.
     */
    List<MoveDetector.Bar> barsFromTicks(String underlying, LocalDate day, LocalTime since) {
        Instant open = day.atTime(9, 15).atZone(IST).toInstant(), close = day.atTime(15, 31).atZone(IST).toInstant();
        Instant from = since == null ? open : day.atTime(since).atZone(IST).toInstant();
        Timestamp f = Timestamp.from(from.minusSeconds(120)), t = Timestamp.from(close);
        List<LocalDate> expiry = jdbc.query("select min(expiry) from md.future_tick where underlying = ? and recv_ts >= ? "
                + "and recv_ts < ? and expiry >= ?", (rs, i) -> rs.getObject(1, LocalDate.class), underlying, f, t, day);
        if (expiry.isEmpty() || expiry.getFirst() == null) {
            return List.of();
        }
        Map<LocalTime, Double> vix = new LinkedHashMap<>();
        jdbc.query("select (date_trunc('minute', recv_ts) at time zone 'Asia/Kolkata')::time as m, "
                + "(array_agg(price order by recv_ts desc, src_seq desc))[1] from md.index_tick where underlying = 'INDIA_VIX' "
                + "and recv_ts >= ? and recv_ts < ? group by 1", rs -> {
                    vix.put(rs.getObject(1, LocalTime.class), rs.getDouble(2));
                }, f, t);
        List<MoveDetector.Bar> out = new ArrayList<>();
        long[] previous = {-1};
        jdbc.query("select (date_trunc('minute', recv_ts) at time zone 'Asia/Kolkata')::time as m, "
                + "(array_agg(price order by recv_ts desc, src_seq desc))[1] as p, max(volume) filter (where volume is not null) as v "
                + "from md.future_tick "
                + "where underlying = ? and expiry = ? and recv_ts >= ? and recv_ts < ? group by 1 order by 1", rs -> {
                    LocalTime m = rs.getObject(1, LocalTime.class);
                    // cumulative day volume: a minute without it is 0 and does not reset the running total (review 2 Dec)
                    Object raw = rs.getObject(3);
                    long inMinute = 0;
                    if (raw != null) {
                        long v = ((Number) raw).longValue();
                        inMinute = previous[0] < 0 || v < previous[0] ? 0 : v - previous[0];
                        previous[0] = v;
                    }
                    if (!m.isBefore(LocalTime.of(9, 15)) && !m.isAfter(LocalTime.of(15, 30))
                            && (since == null || !m.isBefore(since))) {
                        out.add(new MoveDetector.Bar(m, rs.getDouble(2), inMinute, vix.getOrDefault(m, Double.NaN)));
                    }
                }, underlying, expiry.getFirst(), f, t);
        return out;
    }

    /** One session's bars, all or none (review 2 Dec 2026: a failure between delete and insert left a partial day). */
    void saveBars(String underlying, LocalDate day, List<MoveDetector.Bar> bars) {
        tx.executeWithoutResult(status -> saveBarsNow(underlying, day, bars));
    }

    private void saveBarsNow(String underlying, LocalDate day, List<MoveDetector.Bar> bars) {
        jdbc.update("delete from news.minute_bar where underlying = ? and session_date = ?", underlying, day);
        jdbc.batchUpdate("insert into news.minute_bar (underlying, session_date, minute, future, volume, vix) "
                + "values (?, ?, ?, ?, ?, ?)", bars.stream().map(b -> new Object[] {underlying, day, b.minute(), b.future(),
                b.volume(), Double.isNaN(b.vix()) ? null : b.vix()}).toList());
    }

    boolean hasBars(String underlying, LocalDate day) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from news.minute_bar where underlying = ? "
                + "and session_date = ?)", Boolean.class, underlying, day));
    }

    /** The last {@code sessions} stored sessions' bars before {@code before}, oldest first. */
    List<List<MoveDetector.Bar>> history(String underlying, LocalDate before, int sessions) {
        Map<LocalDate, List<MoveDetector.Bar>> days = new LinkedHashMap<>();
        jdbc.query("select session_date, minute, future, volume, vix from news.minute_bar where underlying = ? and "
                + "session_date in (select distinct session_date from news.minute_bar where underlying = ? and session_date < ? "
                + "order by session_date desc limit ?) order by session_date, minute", rs -> {
                    double vix = rs.getDouble(5);
                    days.computeIfAbsent(rs.getObject(1, LocalDate.class), d -> new ArrayList<>()).add(new MoveDetector.Bar(
                            rs.getObject(2, LocalTime.class), rs.getDouble(3), rs.getLong(4), rs.wasNull() ? Double.NaN : vix));
                }, underlying, underlying, before, sessions);
        return new ArrayList<>(days.values());
    }

    // ------------------------------------------------------------------ flags

    Optional<Long> insertFlag(String underlying, LocalDate day, LocalTime minute, String kind, String detailJson,
                              List<Long> causes, String message) {
        return jdbc.query("insert into news.move_flag (underlying, session_date, minute, kind, detail, cause_ids, message) "
                        + "values (?, ?, ?, ?, ?::jsonb, ?, ?) on conflict do nothing returning id", (rs, i) -> rs.getLong(1),
                underlying, day, minute, kind, detailJson, causes.toArray(new Long[0]), message).stream().findFirst();
    }

    /** The latest flag of an underlying today (its minute), for the cool-down. */
    Optional<LocalTime> lastFlag(String underlying, LocalDate day) {
        return jdbc.query("select max(minute) from news.move_flag where underlying = ? and session_date = ?",
                (rs, i) -> rs.getObject(1, LocalTime.class), underlying, day).stream().filter(java.util.Objects::nonNull)
                .findFirst();
    }

    List<Map<String, Object>> flags(LocalDate day) {
        return jdbc.queryForList("select id, underlying, to_char(minute, 'HH24:MI') as minute, kind, detail::text as detail, "
                + "message, " + Iso.of("created_at") + " as created from news.move_flag where session_date = ? order by minute "
                + "desc, id desc", day);
    }

    // ------------------------------------------------------------------ alerts and subscribers

    /** Marks a message sent; false when one with this key already was (it is then not sent again). */
    boolean claim(String key, String kind, String message, Instant at) {
        return jdbc.update("insert into news.alert_log (key, kind, message, sent_at) values (?, ?, ?, ?) on conflict do "
                + "nothing", key, kind, message, Timestamp.from(at)) == 1;
    }

    /** Whether a message with this key was already handled (sent, or held back at night or by the cap). */
    boolean claimed(String key) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from news.alert_log where key = ?)",
                Boolean.class, key));
    }

    /** Messages of these kinds sent since {@code since} (the hourly cap). */
    int sentSince(Instant since, List<String> kinds) {
        return jdbc.queryForObject("select count(*) from news.alert_log where sent_at >= ? and kind = any(?)", Integer.class,
                Timestamp.from(since), kinds.toArray(new String[0]));
    }

    List<Map<String, Object>> alerts(Instant since, int limit) {
        return jdbc.queryForList("select key, kind, message, " + Iso.of("sent_at") + " as sent from news.alert_log where "
                + "sent_at >= ? order by sent_at desc limit ?", Timestamp.from(since), limit);
    }

    record Subscriber(long appUserId, String level, String chat) {
    }

    List<Subscriber> subscribers() {
        return jdbc.query("select s.app_user_id, s.level, u.telegram_chat_id from news.subscriber s join acct.app_user u "
                + "on u.id = s.app_user_id where u.status = 'ACTIVE'", (rs, i) -> new Subscriber(rs.getLong(1),
                rs.getString(2), rs.getString(3)));
    }

    /** When a key was claimed (sent or held back). */
    Optional<Instant> claimedAt(String key) {
        return jdbc.query("select sent_at from news.alert_log where key = ?", (rs, i) -> rs.getTimestamp(1).toInstant(), key)
                .stream().findFirst();
    }

    /** An item's own summary (the official alert says what was decided). */
    String summary(long id) {
        return jdbc.query("select summary from news.item where id = ?", (rs, i) -> rs.getString(1), id).stream()
                .findFirst().orElse("");
    }

    /** Messages held back at night since {@code since}, oldest first (the 07:00 overnight digest). */
    List<String> heldAtNight(Instant since, Instant until) {
        return jdbc.queryForList("select message from news.alert_log where kind = 'QUIET' and sent_at >= ? and sent_at < ? "
                + "order by sent_at", String.class, Timestamp.from(since), Timestamp.from(until));
    }

    /** The index's last price of the session before {@code day} (NaN when not stored): the pre-open brief's gap. */
    double previousClose(String underlying, LocalDate day) {
        LocalDate d = day.minusDays(1);
        for (int i = 0; i < 7; i++, d = d.minusDays(1)) {
            Instant from = d.atTime(15, 20).atZone(IST).toInstant(), to = d.atTime(15, 35).atZone(IST).toInstant();
            List<Double> last = jdbc.queryForList("select price from md.index_tick where underlying = ? and recv_ts >= ? "
                    + "and recv_ts < ? order by recv_ts desc, src_seq desc limit 1", Double.class, underlying,
                    Timestamp.from(from), Timestamp.from(to));
            if (!last.isEmpty()) {
                return last.getFirst();
            }
        }
        return Double.NaN;
    }

    /** Whether the person has linked a Telegram chat (alerts reach them only then; their phone too if they allowed it). */
    boolean telegramLinked(long appUserId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from acct.app_user where id = ? and "
                + "telegram_chat_id is not null)", Boolean.class, appUserId));
    }

    String level(long appUserId) {
        return jdbc.query("select level from news.subscriber where app_user_id = ?", (rs, i) -> rs.getString(1), appUserId)
                .stream().findFirst().orElse("OFF");
    }

    void setLevel(long appUserId, String level) {
        if ("OFF".equals(level)) {
            jdbc.update("delete from news.subscriber where app_user_id = ?", appUserId);
        } else {
            jdbc.update("insert into news.subscriber (app_user_id, level) values (?, ?) on conflict (app_user_id) do update "
                    + "set level = excluded.level, updated_at = now()", appUserId, level);
        }
    }

    /** The newest GIFT Nifty quote fetched in the last 14 hours: last price and its day change %. */
    Optional<double[]> giftNifty() {
        return jdbc.query("select last_price, coalesce(day_change_pct, 'NaN') from ref.gift_nifty_quote where fetched_at > "
                + "now() - interval '14 hours' and expiry >= current_date order by expiry, exchange_ts desc limit 1", (rs, i) -> new double[] {rs.getDouble(1),
                rs.getDouble(2)}).stream().findFirst();
    }

    /** A stored item as the tagger reads it. */
    record Stored(long id, Tier tier, String title, String summary) {
    }

    /**
     * Re-tags every stored item with today's rules (the rules changed, 2 Dec 2026): below {@code keep} removed, the rest
     * get the new importance and tags; a story whose first item was removed is led by its next one. Returns {kept,
     * removed}.
     */
    int[] retag(java.util.function.Function<Stored, com.autotrade.news.Topics.Tagged> tagger, int keep) {
        int kept = 0, removed = 0;
        for (Stored i : jdbc.query("select id, tier, title, summary from news.item order by id", (rs, n) -> new Stored(
                rs.getLong(1), Tier.valueOf(rs.getString(2)), rs.getString(3), rs.getString(4)))) {
            com.autotrade.news.Topics.Tagged t = tagger.apply(i);
            if (t.importance() < keep) {
                jdbc.update("delete from news.item where id = ?", i.id());
                removed++;
            } else {
                jdbc.update("update news.item set importance = ?, topics = ?::text[] where id = ? and (importance <> ? or topics <> ?::text[])",
                        t.importance(), t.tags().toArray(new String[0]), i.id(), t.importance(), t.tags().toArray(new String[0]));
                kept++;
            }
        }
        if (removed > 0) {
            // each orphaned story: its earliest remaining item becomes the root, the rest point at it
            jdbc.update("with orphan as (select story_id old, min(id) root from news.item i where story_id is not null and not "
                    + "exists (select 1 from news.item r where r.id = i.story_id) group by story_id) "
                    + "update news.item i set story_id = case when i.id = o.root then null else o.root end "
                    + "from orphan o where i.story_id = o.old");
        }
        return new int[] {kept, removed};
    }

    /** Retention: items, sent messages and flags older than {@code days} (minute bars are kept: the detector's history). */
    int purge(int days) {
        String age = "now() - make_interval(days => ?)";
        int n = jdbc.update("delete from news.item where seen_at < " + age + " or importance < 2", days);
        jdbc.update("delete from news.alert_log where sent_at < " + age, days);
        jdbc.update("delete from news.move_flag where created_at < " + age, days);
        return n;
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
