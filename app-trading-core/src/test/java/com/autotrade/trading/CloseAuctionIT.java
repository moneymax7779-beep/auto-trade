package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.core.time.MarketTime;
import com.autotrade.features.config.ExchangeFiles;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The closing-auction lines read from the database on a CAS 2.0 expiry day (8 Dec 2026, shaped on the real one): the
 * index moves to 15:30, holds, and the close prints at 15:40:13; the expiring options keep being quoted to 15:40 though
 * they stopped trading at 15:30. With only the expiring contract captured (the own capture subscribes the nearest expiry
 * alone) the synthetic line ends at 15:30; with the next expiry captured it uses that one to the window's end.
 */
@Testcontainers(disabledWithoutDocker = true)
class CloseAuctionIT {

    private static final LocalDate TUE = LocalDate.of(2026, 12, 8), NEXT = LocalDate.of(2026, 12, 15);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static CloseAuctionController controller;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(DockerImageName.parse("timescale/timescaledb:2.30.1-pg17")
                .asCompatibleSubstituteFor("postgres"));
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        dataSource = new HikariDataSource(config);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // the same index path for both underlyings; NIFTY has only the expiring options, BANKNIFTY (a stand-in) both
        for (String u : List.of("NIFTY", "BANKNIFTY")) {
            index(jdbc, u);
            options(jdbc, u, TUE);
        }
        options(jdbc, "BANKNIFTY", NEXT);
        controller = new CloseAuctionController(new ChartDb(dataSource), new MarketHours(null, ExchangeFiles.load(
                "../config/exchange/nse-bse-sessions.v3.yaml,../config/exchange/nse-bse-sessions.v4.yaml")));
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static Timestamp at(LocalTime t) {
        return Timestamp.from(TUE.atTime(t).atZone(MarketTime.IST).toInstant());
    }

    /** The index from 15:00: +1 a 15 s step to 15:30 (25,900 → 26,020), held, then the close 26,050 at 15:40:13. */
    private static double indexAt(LocalTime t) {
        return t.isBefore(LocalTime.of(15, 30)) ? 25_900 + (t.toSecondOfDay() - LocalTime.of(15, 0).toSecondOfDay()) / 15.0 : 26_020;
    }

    private static void index(JdbcTemplate jdbc, String u) {
        long seq = 0;
        for (LocalTime t = LocalTime.of(15, 0); t.isBefore(LocalTime.of(15, 45)); t = t.plusSeconds(15)) {
            double p = t.isBefore(LocalTime.of(15, 40, 13)) ? indexAt(t) : 26_050;
            jdbc.update("insert into md.index_tick (manifest_id, session_date, underlying, recv_ts, src_seq, price) "
                    + "values (1, ?, ?, ?, ?, ?)", TUE, u, at(t.plusSeconds(1)), seq++, p);
        }
        jdbc.update("insert into md.index_tick (manifest_id, session_date, underlying, recv_ts, src_seq, price) "
                + "values (1, ?, ?, ?, ?, 26050)", TUE, u, at(LocalTime.of(15, 40, 13)), seq);
    }

    /** Calls and puts 25,950-26,100 quoted every 15 s from 15:00 to 15:40 around a forward 10 above the index; after
     *  15:30 the quotes run on as if the index kept rising (stale quotes of a contract that no longer trades). */
    private static void options(JdbcTemplate jdbc, String u, LocalDate expiry) {
        long seq = 0;
        for (LocalTime t = LocalTime.of(15, 0); t.isBefore(LocalTime.of(15, 40)); t = t.plusSeconds(15)) {
            double f = (t.isBefore(LocalTime.of(15, 30)) ? indexAt(t)
                    : 26_020 + (t.toSecondOfDay() - LocalTime.of(15, 30).toSecondOfDay()) / 15.0 * 5) + 10;
            for (double k = 25_950; k <= 26_100; k += 50) {
                for (String type : List.of("CE", "PE")) {
                    double mid = Math.max(0, type.equals("CE") ? f - k : k - f) + 20;
                    jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, "
                            + "instrument_token, symbol, expiry, strike, option_type, ltp, bid_px, bid_qty, bid_orders, ask_px, "
                            + "ask_qty, ask_orders, analytics_complete, depth_complete) values (1, ?, ?, ?, ?, 1, 'X', ?, ?, ?, ?, "
                            + "array[?, 0, 0, 0, 0]::float8[], array[1,0,0,0,0]::bigint[], array[1,0,0,0,0], "
                            + "array[?, 0, 0, 0, 0]::float8[], array[1,0,0,0,0]::bigint[], array[1,0,0,0,0], false, true)",
                            TUE, u, at(t.plusSeconds(2)), seq++, expiry, k, type, mid, mid - 0.5, mid + 0.5);
                }
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<List<Object>> series(Map<String, Object> out) {
        return (List<List<Object>>) out.get("series");
    }

    @Test
    void onlyTheExpiringContractCapturedTheSyntheticEndsAt1530AndTheCloseIsThe1540Print() {
        Map<String, Object> out = controller.read(TUE, "NIFTY");
        assertThat(out.get("expiry")).isEqualTo("2026-12-08");
        assertThat(out.get("optionsUntil")).isEqualTo("15:30:00");
        assertThat(out.get("freeze")).isEqualTo(26_020.0);                  // held from 15:30 (not a moving 15:16 print)
        assertThat(out.get("close")).isEqualTo(26_050.0);
        assertThat(out.get("closeAt")).isEqualTo("15:40:13");
        assertThat((Map<String, Object>) out.get("window")).containsEntry("freeze", "15:30:00").containsEntry("until", "15:40:30");
        List<List<Object>> s = series(out);
        assertThat(s.getFirst().getFirst()).isEqualTo("15:25:00");
        assertThat(s.getLast().getFirst()).isEqualTo("15:29:45");          // nothing from the stale quotes after 15:30
        assertThat((Double) s.getLast().get(1)).isBetween(26_000.0, 26_030.0);
    }

    /** The index chart's minute bars (candles, levels) run to the day's chart end, 15:41: the close is in the last one. */
    @Test
    void theIndexMinuteBarsRunToTheChartEndWithTheClose() {
        List<LevelsService.Bar> bars = LevelsService.minuteBars(new JdbcTemplate(dataSource), TUE, "NIFTY").bars();
        assertThat(bars.getLast().t()).isEqualTo(LocalTime.of(15, 40));
        assertThat(bars.getLast().close()).isEqualTo(26_050.0);
        assertThat(bars.stream().filter(b -> b.t().equals(LocalTime.of(15, 35))).findFirst().orElseThrow().close())
                .isEqualTo(26_020.0);                                       // held through the auction
    }

    @Test
    void withTheNextExpiryCapturedTheSyntheticReadsItToTheWindowsEnd() {
        Map<String, Object> out = controller.read(TUE, "BANKNIFTY");
        assertThat(out.get("expiry")).isEqualTo("2026-12-15");
        assertThat(out.get("optionsUntil")).isNull();
        List<List<Object>> s = series(out);
        assertThat(s.getLast().getFirst()).isEqualTo("15:40:15");
    }
}
