package com.autotrade.exec.app;

import java.time.LocalDate;
import java.time.ZoneId;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Review 2 Dec 2026 (zt-mcp-forecast's "exchange holidays are not an open session" fix): the exchange file listed 2026's
 * holidays only, so from 1 Jan 2027 every weekday would have counted as a session and nobody would have been told. Each
 * weekday at 08:15 IST, a missing year ({@link TradingDays#calendarGap}) is logged and sent on Telegram (admin chat).
 */
@Component
class HolidayCalendarCheck {

    private static final Logger log = LoggerFactory.getLogger(HolidayCalendarCheck.class);
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private final TradingDays tradingDays;
    private final TelegramNotifier telegram;

    HolidayCalendarCheck(TradingDays tradingDays, TelegramNotifier telegram) {
        this.tradingDays = tradingDays;
        this.telegram = telegram;
    }

    @Scheduled(cron = "0 15 8 * * MON-FRI", zone = "Asia/Kolkata")
    void check() {
        String gap = tradingDays.calendarGap(LocalDate.now(IST));
        if (gap != null) {
            log.warn(gap);
            telegram.send("Exchange calendar: " + gap);
        }
    }
}
