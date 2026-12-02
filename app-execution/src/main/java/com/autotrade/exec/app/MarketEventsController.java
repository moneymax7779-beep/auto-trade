package com.autotrade.exec.app;

import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code /api/execution/market-events} (news-awareness plan N0, 2 Dec 2026): the events whose banner is up now (15
 * minutes before to their window after) and the next 24 hours' events, for the trading screen's banner. Any signed-in
 * user; the events are public calendar facts.
 */
@RestController
class MarketEventsController {

    private final MarketEvents events;
    private final Access access;
    private NewsService news;
    private NewsStore store;

    MarketEventsController(MarketEvents events, Access access) {
        this.events = events;
        this.access = access;
    }

    /** The news service, when present: the banner also shows an unusual move of the last 15 minutes. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void news(NewsService news, NewsStore store) {
        this.news = news;
        this.store = store;
    }

    @GetMapping("/api/execution/market-events")
    Map<String, Object> marketEvents(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        access.user(subject);                            // a signed-in user (review 2 Dec 2026: also without the header)
        ZonedDateTime now = ZonedDateTime.now(MarketEvents.IST);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", view(events.active(now)));
        out.put("upcoming", view(events.between(now, now.plusHours(24))));
        out.put("version", events.version());
        List<Map<String, Object>> moves = List.of();
        if (news != null && news.running()) {
            java.time.LocalTime cutoff = now.toLocalTime().minusMinutes(15);
            moves = store.flags(now.toLocalDate()).stream().filter(f -> java.time.LocalTime.parse(String.valueOf(
                    f.get("minute"))).isAfter(cutoff) && now.toLocalTime().isAfter(cutoff)).map(f -> {
                        Map<String, Object> m = new LinkedHashMap<>();
                        m.put("underlying", f.get("underlying"));
                        m.put("minute", f.get("minute"));
                        m.put("message", f.get("message"));
                        return m;
                    }).toList();
        }
        out.put("moves", moves);
        return out;
    }

    private static List<Map<String, Object>> view(List<MarketEvents.Event> list) {
        return list.stream().map(e -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", e.id());
            m.put("at", e.at().toOffsetDateTime().toString());
            m.put("name", e.name());
            m.put("kind", e.kind());
            m.put("windowMin", e.windowMin());
            m.put("confirmed", e.confirmed());
            return m;
        }).toList();
    }
}
