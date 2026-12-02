package com.autotrade.exec.app;

import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.autotrade.config.ThresholdConfig;

/**
 * Scheduled market events (config/events/market-events.vN.yaml; news-awareness plan N0, 2 Dec 2026): RBI and Fed
 * decisions, US CPI, the Budget. For the user's awareness only: Telegram reminders ({@link MarketEventReminders}) and the
 * trading screen's banner ({@link MarketEventsController}). No strategy, risk, kill-switch or order code reads it. An
 * unreadable file means no events (logged), never a failed start.
 */
@Component
class MarketEvents {

    private static final Logger log = LoggerFactory.getLogger(MarketEvents.class);
    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Market hours for reminders: an event in this span on a weekday gets one 15 minutes before it. */
    static final LocalTime MARKET_FROM = LocalTime.of(9, 0), MARKET_TO = LocalTime.of(15, 30);

    record Event(String id, ZonedDateTime at, String name, String kind, int windowMin, boolean confirmed, String source) {

        /** Whether the reminder belongs in market hours (else the 15:35 / 08:40 messages carry it). */
        boolean inMarketHours() {
            LocalTime t = at.toLocalTime();
            java.time.DayOfWeek d = at.getDayOfWeek();
            return d != java.time.DayOfWeek.SATURDAY && d != java.time.DayOfWeek.SUNDAY && !t.isBefore(MARKET_FROM)
                    && !t.isAfter(MARKET_TO);
        }

        /** The banner's span: 15 minutes before to {@code windowMin} after. */
        boolean bannerAt(ZonedDateTime now) {
            return !now.isBefore(at.minusMinutes(15)) && now.isBefore(at.plusMinutes(windowMin));
        }

        String line() {
            return at.toLocalTime() + " IST " + name + (confirmed ? "" : " (time not confirmed)");
        }
    }

    private final List<Event> events;
    private final String version;

    @org.springframework.beans.factory.annotation.Autowired
    MarketEvents(@Value("${autotrade.execution.events-file:config/events/market-events.v1.yaml}") String file) {
        this(load(Path.of(file)), file);
    }

    MarketEvents(List<Event> events, String version) {
        this.events = events.stream().sorted(Comparator.comparing(Event::at)).toList();
        this.version = version;
    }

    @SuppressWarnings("unchecked")
    static List<Event> load(Path file) {
        try {
            ThresholdConfig config = ThresholdConfig.load(file);
            List<Event> out = new ArrayList<>();
            for (Object item : (List<Object>) config.get("events")) {
                Map<String, Object> e = (Map<String, Object>) item;
                out.add(new Event(String.valueOf(e.get("id")),
                        LocalDateTime.parse(String.valueOf(e.get("at"))).atZone(IST), String.valueOf(e.get("name")),
                        String.valueOf(e.get("kind")), ((Number) e.get("window_min")).intValue(),
                        Boolean.TRUE.equals(e.get("confirmed")), String.valueOf(e.get("source"))));
            }
            return out;
        } catch (RuntimeException e) {
            log.warn("market events file {} not readable ({}): no event reminders", file, e.getMessage());
            return List.of();
        }
    }

    String version() {
        return version;
    }

    List<Event> all() {
        return events;
    }

    /** Events at or after {@code from} and before {@code to}. */
    List<Event> between(ZonedDateTime from, ZonedDateTime to) {
        return events.stream().filter(e -> !e.at().isBefore(from) && e.at().isBefore(to)).toList();
    }

    /** The events whose banner is up now. */
    List<Event> active(ZonedDateTime now) {
        return events.stream().filter(e -> e.bannerAt(now)).toList();
    }

    /**
     * Market-hours events in their reminder span now: from 15 minutes before until they start (the caller sends each once,
     * so a worker that starts at 09:52 still reminds of a 10:00 event).
     */
    List<Event> remindersDue(ZonedDateTime now) {
        return events.stream().filter(Event::inMarketHours).filter(e -> {
            Duration until = Duration.between(now, e.at());
            return until.isPositive() && until.compareTo(Duration.ofMinutes(15)) <= 0;
        }).toList();
    }
}
