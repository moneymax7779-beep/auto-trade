package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZonedDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

class MarketEventsTest {

    private static final Path FILE = Path.of("../config/events/market-events.v1.yaml");
    private static final String EXCHANGE = "../config/exchange/nse-bse-sessions.v3.yaml";

    private static ZonedDateTime at(String local) {
        return LocalDateTime.parse(local).atZone(MarketEvents.IST);
    }

    private static MarketEvents real() {
        return new MarketEvents(MarketEvents.load(FILE), "v1");
    }

    @Test
    void theV1FileLoadsWithEveryEvent() {
        List<MarketEvents.Event> events = MarketEvents.load(FILE);
        assertThat(events).extracting(MarketEvents.Event::id).contains("rbi-mpc-2026-12", "fomc-2026-12",
                "us-cpi-2026-11");
        assertThat(events).allSatisfy(e -> assertThat(e.windowMin()).isPositive());
    }

    @Test
    void theBannerRunsFrom15MinutesBeforeToTheEndOfTheWindow() {
        MarketEvents events = real();
        assertThat(events.active(at("2026-12-04T09:44"))).isEmpty();
        assertThat(events.active(at("2026-12-04T09:45"))).extracting(MarketEvents.Event::id).containsExactly("rbi-mpc-2026-12");
        assertThat(events.active(at("2026-12-04T10:44"))).hasSize(1);
        assertThat(events.active(at("2026-12-04T10:45"))).isEmpty();
    }

    @Test
    void remindersGoOnceForMarketHourEventsAndOvernightOnesAreInTheDailyMessages() {
        MarketEventReminders reminders = new MarketEventReminders(real(), new TradingDays(EXCHANGE), null, true);
        assertThat(reminders.messages(at("2026-12-04T09:44"))).isEmpty();
        assertThat(reminders.messages(at("2026-12-04T09:45"))).singleElement().asString().startsWith("In 15 min: 10:00 IST RBI");
        assertThat(reminders.messages(at("2026-12-04T09:52"))).as("once").isEmpty();
        // the Fed at 00:30 on 10 Dec and US CPI at 19:00 on 10 Dec: no reminder at night, in the 15:35 and 08:40 lines
        assertThat(reminders.messages(at("2026-12-10T00:15"))).isEmpty();
        assertThat(reminders.messages(at("2026-12-09T15:35"))).singleElement().asString().contains("FOMC")
                .doesNotContain("CPI");
        assertThat(reminders.messages(at("2026-12-10T08:40"))).singleElement().asString().contains("FOMC");
        assertThat(reminders.messages(at("2026-12-10T15:35"))).singleElement().asString().contains("US CPI");
        assertThat(reminders.messages(at("2026-12-07T08:40"))).as("Friday evening's US jobs report").singleElement().asString()
                .contains("US jobs report");
        assertThat(reminders.messages(at("2026-12-08T08:40"))).as("a day without events says nothing").isEmpty();
    }

    @Test
    void anUnreadableFileMeansNoEvents() {
        assertThat(MarketEvents.load(Path.of("no-such-file.yaml"))).isEmpty();
    }
}
