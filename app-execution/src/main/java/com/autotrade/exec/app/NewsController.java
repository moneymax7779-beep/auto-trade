package com.autotrade.exec.app;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.news.NewsSource;
import com.autotrade.news.Topics;

/**
 * The News page (news-awareness plan): the feed, today's unusual moves, the scheduled events of the next 7 days, the
 * sources' health, the messages sent today, and the caller's own Telegram alert level. Any signed-in user reads it (public
 * news); each person sets only their own level.
 */
@RestController
class NewsController {

    static final Set<String> LEVELS = Set.of("ALL", "IMPORTANT", "OFF");

    private final NewsService news;
    private final NewsStore store;
    private final MarketEvents events;
    private final Access access;

    NewsController(NewsService news, NewsStore store, MarketEvents events, Access access) {
        this.news = news;
        this.store = store;
        this.events = events;
        this.access = access;
    }

    @GetMapping("/api/execution/news")
    Map<String, Object> news(@RequestHeader(value = Access.HEADER, required = false) String subject,
                             @RequestParam(defaultValue = "24") int hours,
                             @RequestParam(defaultValue = "1") int minImportance,
                             @RequestParam(required = false) String tier,
                             @RequestParam(required = false) String topic) {
        Access.User user = access.user(subject);
        if (tier != null && !Set.of("OFFICIAL", "WIRE", "MEDIA").contains(tier)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "tier: OFFICIAL, WIRE or MEDIA");
        }
        if (topic != null && java.util.Arrays.stream(Topics.Topic.values()).noneMatch(t -> t.name().equals(topic))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown topic");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("running", news.running());
        if (!news.running()) {
            out.put("reason", "news is off on this worker, or the news schema (V68) is not applied yet");
            out.put("events", upcoming());
            return out;
        }
        Instant now = Instant.now();
        int h = Math.max(1, Math.min(hours, 72));
        LocalDate today = LocalDate.now(NewsStore.IST);
        out.put("items", store.feed(now.minus(Duration.ofHours(h)), Math.max(1, Math.min(3, minImportance)), tier, topic, 300));
        out.put("moves", store.flags(today));
        out.put("events", upcoming());
        List<Map<String, Object>> alerts = store.alerts(today.atStartOfDay(NewsStore.IST).toInstant(), 80);
        // sent vs held back (night, cap): a held RBI alert must be visible somewhere (review 2 Dec 2026)
        out.put("alerts", alerts.stream().filter(a -> !Set.of("QUIET", "CAPPED", "NONE").contains(a.get("kind"))).toList());
        out.put("held", alerts.stream().filter(a -> Set.of("QUIET", "CAPPED").contains(a.get("kind"))).toList());
        boolean admin = user.admin();
        out.put("admin", admin);
        out.put("sources", sources(admin));
        out.put("hourlyCap", news.hourlyCap());
        out.put("topics", java.util.Arrays.stream(Topics.Topic.values()).map(Enum::name).toList());
        out.put("level", store.level(user.id()));
        out.put("telegramLinked", store.telegramLinked(user.id()));
        out.put("canSubscribe", !user.viaLink());
        return out;
    }

    record Level(String level) {
    }

    @PostMapping("/api/execution/news/subscription")
    Map<String, Object> subscribe(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                  @RequestBody Level body) {
        Access.User user = access.user(subject);
        if (user.viaLink()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "sign in fully to change your alerts");
        }
        if (body == null || body.level() == null || !LEVELS.contains(body.level())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "level: ALL, IMPORTANT or OFF");
        }
        if (!news.running()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "news is not running");
        }
        store.setLevel(user.id(), body.level());
        return Map.of("level", body.level());
    }

    private List<Map<String, Object>> upcoming() {
        ZonedDateTime now = ZonedDateTime.now(MarketEvents.IST);
        return events.between(now.minusHours(2), now.plusDays(7)).stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("at", e.at().toOffsetDateTime().toString());
            m.put("name", e.name());
            m.put("kind", e.kind());
            m.put("confirmed", e.confirmed());
            return m;
        }).toList();
    }

    /** Sources' health; the error text only for the platform admin (members see up / down). */
    private List<Map<String, Object>> sources(boolean admin) {
        NewsSource.Config config = news.config();
        Map<String, NewsStore.SourceState> states = new LinkedHashMap<>();
        store.sourceStates().forEach(s -> states.put(s.sourceId(), s));
        return config.sources().stream().map(s -> {
            NewsStore.SourceState st = states.get(s.id());
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", s.id());
            m.put("publisher", s.publisher());
            m.put("tier", s.tier().name());
            m.put("lastOk", st == null || st.lastOk() == null ? null : st.lastOk().toString());
            m.put("failures", st == null ? 0 : st.failures());
            m.put("lastError", st == null || !admin ? null : st.lastError());
            return m;
        }).toList();
    }
}
