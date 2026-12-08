package com.autotrade.features.time;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;
import com.autotrade.core.time.MarketTime;
import com.autotrade.features.config.FeatureConfig;

/**
 * Draft nse-bse-sessions v4 (8 Dec 2026, docs/EXCHANGE-TIMINGS-DEC-2026.md): from 7 Dec 2026 the cash market trades
 * continuously until 15:30, the closing auction runs 15:30-15:40 (matching until 15:45) and derivatives close at 15:45.
 * v3 (CAS 15:15-15:35, derivatives 15:40) stays right for the sessions before 7 Dec.
 */
class SessionClockV4Test {

    private static final LocalDate MON_7_DEC = LocalDate.of(2026, 12, 7);

    private static FeatureConfig config(String exchange) {
        return FeatureConfig.from(ThresholdConfig.load(Path.of("..", "config", "features", "features.v15.yaml")),
                ThresholdConfig.load(Path.of("..", "config", "exchange", exchange)));
    }

    private static Instant at(String hm) {
        return MON_7_DEC.atTime(LocalTime.parse(hm)).atZone(MarketTime.IST).toInstant();
    }

    @Test
    void v4TimesTheCashCloseAuctionAndDerivativesClose() {
        FeatureConfig v4 = config("nse-bse-sessions.v4.yaml");
        assertThat(v4.continuousClose()).isEqualTo(LocalTime.of(15, 30));
        assertThat(v4.casStart()).isEqualTo(LocalTime.of(15, 30));
        assertThat(v4.casReferenceEnd()).isEqualTo(LocalTime.of(15, 31));
        assertThat(v4.casMarketAndLimitEnd()).isEqualTo(LocalTime.of(15, 36));
        assertThat(v4.casLimitOnlyEnd()).isEqualTo(LocalTime.of(15, 40));
        assertThat(v4.casEnd()).isEqualTo(LocalTime.of(15, 45));
        assertThat(v4.derivativesClose()).isEqualTo(LocalTime.of(15, 45));
        assertThat(v4.casSettlementMethod()).isEqualTo("INDEX_VWAP_LAST_30_MIN_CTS");
        assertThat(v4.indexIepAvailable()).isFalse();
    }

    @Test
    void underV4TheIndexIsContinuousUntilHalfPastThree() {
        SessionClock v4 = new SessionClock(config("nse-bse-sessions.v4.yaml"));
        assertThat(v4.phase(at("15:14"))).isEqualTo(SessionPhase.LATE);
        assertThat(v4.phase(at("15:20"))).isEqualTo(SessionPhase.LATE);
        assertThat(v4.phase(at("15:29:59")).isContinuous()).isTrue();
        assertThat(v4.phase(at("15:30"))).isEqualTo(SessionPhase.CAS_REFERENCE);
        assertThat(v4.phase(at("15:33"))).isEqualTo(SessionPhase.CAS_MARKET_AND_LIMIT);
        assertThat(v4.phase(at("15:38"))).isEqualTo(SessionPhase.CAS_LIMIT_ONLY);
        assertThat(v4.phase(at("15:42"))).isEqualTo(SessionPhase.CAS_MATCHING);
        assertThat(v4.phase(at("15:45"))).isEqualTo(SessionPhase.CLOSED);
        assertThat(v4.continuousMinutesLeft(at("15:00"))).isEqualTo(30);
    }

    @Test
    void v3StillDescribesTheSessionsBeforeSevenDecember() {
        SessionClock v3 = new SessionClock(config("nse-bse-sessions.v3.yaml"));
        // v3 is the file for sessions to 4 Dec (ExchangeFiles picks it by date); read on a day from 7 Dec it would call
        // the still-continuous 15:15-15:30 "CAS", which is why the engine no longer uses one file for every session.
        assertThat(v3.phase(at("15:20")).isCas()).isTrue();
        assertThat(v3.phase(at("15:37"))).isEqualTo(SessionPhase.DERIVATIVES_ONLY);
        assertThat(v3.phase(at("15:42"))).isEqualTo(SessionPhase.CLOSED);
        assertThat(v3.continuousMinutesLeft(at("15:00"))).isEqualTo(15);
    }

    @Test
    void v4KeepsV3sCalendarAndEvents() {
        FeatureConfig v3 = config("nse-bse-sessions.v3.yaml"), v4 = config("nse-bse-sessions.v4.yaml");
        assertThat(v4.holidays()).isEqualTo(v3.holidays());
        assertThat(v4.marketOpen()).isEqualTo(v3.marketOpen());
        SessionClock c3 = new SessionClock(v3), c4 = new SessionClock(v4);
        for (LocalDate d = LocalDate.of(2026, 1, 1); d.getYear() == 2026; d = d.plusDays(1)) {
            assertThat(c4.isTradingDay(d)).as(d.toString()).isEqualTo(c3.isTradingDay(d));
        }
    }
}
