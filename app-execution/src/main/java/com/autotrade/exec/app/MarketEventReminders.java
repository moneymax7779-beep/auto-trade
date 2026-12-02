package com.autotrade.exec.app;

import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Telegram reminders of scheduled market events (news-awareness plan N0, 2 Dec 2026), to the admin chat: awareness only,
 * nothing in trading reads them.
 * <ul>
 *   <li>08:40 IST on a trading day: today's events, and those since yesterday's close (an overnight Fed decision).</li>
 *   <li>15 minutes before an event in market hours: one reminder.</li>
 *   <li>15:35 IST on a trading day: events before the next 09:15 (tonight's US data and Fed).</li>
 * </ul>
 * With the news service on, its 08:45 and 15:45 briefs carry the 08:40 and 15:35 lists instead. Off unless
 * {@code autotrade.execution.event-reminders} (default: {@code autotrade.news.enabled}), so only the worker that sends
 * news sends reminders. Nothing is sent on a day without events. Each message goes once per worker run (a restart inside a reminder's 15
 * minutes sends it again: one message too many, never one missed).
 */
@Component
class MarketEventReminders implements org.springframework.beans.factory.DisposableBean {

    private final MarketEvents events;
    private final TradingDays tradingDays;
    private final TelegramNotifier telegram;
    private final boolean enabled;
    private final Set<String> sent = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** The news service: when its 08:45 pre-open brief runs, it carries the day's events and the 08:40 list is skipped. */
    private java.util.function.BooleanSupplier briefsOn = () -> false;
    /** With news running, reminders go through it: to subscribers too, once per key across restarts (review 2 Dec 2026). */
    private java.util.function.BiConsumer<String, String> relay;

    MarketEventReminders(MarketEvents events, TradingDays tradingDays, TelegramNotifier telegram,
                         @Value("${autotrade.execution.event-reminders:${autotrade.news.enabled:false}}") boolean enabled) {
        this.events = events;
        this.tradingDays = tradingDays;
        this.telegram = telegram;
        this.enabled = enabled;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void news(NewsService news) {
        this.briefsOn = news::briefsOn;
        this.relay = (key, text) -> {
            if (news.running()) {
                news.relay(key, text);
            } else {
                telegram.send(text);
            }
        };
    }

    @Override
    public void destroy() {
        sender.shutdown();
    }

    /** Telegram calls can take seconds: sent here, never on Spring's shared scheduler thread (review 2 Dec 2026). */
    private final java.util.concurrent.ExecutorService sender = java.util.concurrent.Executors.newSingleThreadExecutor(
            r -> Thread.ofPlatform().name("event-reminders").daemon(true).unstarted(r));

    @Scheduled(cron = "0 * * * * *", zone = "Asia/Kolkata")
    void tick() {
        if (enabled) {
            List<String> due = messages(ZonedDateTime.now(MarketEvents.IST));
            if (!due.isEmpty()) {
                String day = java.time.LocalDate.now(MarketEvents.IST).toString();
                sender.submit(() -> due.forEach(text -> {
                    if (relay != null) {
                        relay.accept("event:" + day + ":" + Integer.toHexString(text.hashCode()), text);
                    } else {
                        telegram.send(text);
                    }
                }));
            }
        }
    }

    /** The messages due at {@code now} that were not sent yet (marked sent). */
    List<String> messages(ZonedDateTime now) {
        List<String> out = new java.util.ArrayList<>();
        LocalDate today = now.toLocalDate();
        boolean tradingDay = tradingDays.isTradingDay(today);
        LocalTime t = now.toLocalTime().withSecond(0).withNano(0);
        if (tradingDay && !t.isBefore(LocalTime.of(8, 40)) && t.isBefore(LocalTime.of(9, 0)) && !briefsOn.getAsBoolean()) {
            ZonedDateTime from = previousClose(today);
            List<MarketEvents.Event> list = events.between(from, today.atTime(15, 30).atZone(MarketEvents.IST));
            if (!list.isEmpty() && sent.add("today:" + today)) {
                out.add("Market events, " + today + " (since yesterday's close and today):\n" + lines(list, now));
            }
        }
        for (MarketEvents.Event e : events.remindersDue(now)) {
            if (sent.add("remind:" + e.id())) {
                long min = java.time.Duration.between(now, e.at()).toMinutes();
                out.add("In " + Math.max(1, min) + " min: " + e.line() + ". Expect a fast move from a few minutes before "
                        + "to about " + e.windowMin() + " min after; spreads may widen. (Awareness only: nothing in "
                        + "trading changes.)");
            }
        }
        if (tradingDay && !t.isBefore(LocalTime.of(15, 35)) && t.isBefore(LocalTime.of(15, 45)) && !briefsOn.getAsBoolean()) {   // else in the 15:45 brief
            List<MarketEvents.Event> list = events.between(now, nextOpen(today));
            if (!list.isEmpty() && sent.add("tonight:" + today)) {
                out.add("Before tomorrow's open:\n" + lines(list, now));
            }
        }
        return out;
    }

    private ZonedDateTime previousClose(LocalDate day) {
        LocalDate d = day.minusDays(1);
        while (!tradingDays.isTradingDay(d)) {
            d = d.minusDays(1);
        }
        return d.atTime(15, 30).atZone(MarketEvents.IST);
    }

    private ZonedDateTime nextOpen(LocalDate day) {
        LocalDate d = day.plusDays(1);
        while (!tradingDays.isTradingDay(d)) {
            d = d.plusDays(1);
        }
        return d.atTime(9, 15).atZone(MarketEvents.IST);
    }

    private static String lines(List<MarketEvents.Event> list, ZonedDateTime now) {
        return list.stream().map(e -> "• " + (e.at().toLocalDate().equals(now.toLocalDate()) ? "" : e.at().toLocalDate()
                + " ") + e.line()).collect(Collectors.joining("\n"));
    }
}
