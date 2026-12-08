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
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The chart's VWAP from the own capture's futures ticks when the live features are missing (30 Nov 2026: the Mac had no
 * live features since 1 Oct, so the VWAP line was blank on every day), and a finished day's levels kept in
 * md.chart_day_cache only once computed with the day's index minutes and VWAP (NIFTY's 30 Nov levels had been kept with
 * no index data at all).
 */
@Testcontainers(disabledWithoutDocker = true)
class LevelsTickVwapIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 27);
    private static final LocalDate EMPTY_DAY = LocalDate.of(2026, 11, 26);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;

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
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static Timestamp at(LocalDate day, LocalTime time) {
        return Timestamp.from(day.atTime(time).atZone(MarketTime.IST).toInstant());
    }

    /** One minute of ticks on {@code day}: the index, the near future (basis 100) with its session VWAP, a far future. */
    private static void minute(JdbcTemplate jdbc, LocalDate day, int i, Double vwap) {
        LocalTime t = LocalTime.of(9, 15).plusMinutes(i).plusSeconds(30);
        double index = 26_000 + i;
        jdbc.update("insert into md.index_tick (manifest_id, session_date, underlying, recv_ts, src_seq, price) values (1, ?, 'NIFTY', ?, ?, ?)",
                day, at(day, t), i, index);
        jdbc.update("insert into md.future_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, symbol, "
                + "expiry, price, session_vwap) values (1, ?, 'NIFTY', ?, ?, 1, 'NIFTY26DECFUT', ?, ?, ?)",
                day, at(day, t), i, LocalDate.of(2026, 12, 29), index + 100, vwap);
        // the next month's future: never the one read
        jdbc.update("insert into md.future_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, symbol, "
                + "expiry, price, session_vwap) values (1, ?, 'NIFTY', ?, ?, 2, 'NIFTY27JANFUT', ?, ?, ?)",
                day, at(day, t), 10_000 + i, LocalDate.of(2027, 1, 26), index + 250, 99_999.0);
    }

    @Test
    void theVwapComesFromTheNearFuturesSessionVwapLessTheTrailingBasis() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        for (int i = 0; i < 60; i++) {
            // a tick without the exchange's VWAP (09:20) gives no point
            minute(jdbc, DAY, i, i == 5 ? null : 26_050 + 0.5 * i);
        }
        Map<String, Object> levels = new LevelsService(dataSource).levels(DAY, "NIFTY");
        assertThat(levels).containsEntry("source", "ticks").containsEntry("indexMinutes", 60).containsEntry("indexLast", "10:14");
        @SuppressWarnings("unchecked")
        List<List<Object>> vwap = (List<List<Object>>) ((Map<String, Object>) levels.get("lines")).get("vwap");
        assertThat(vwap).hasSize(59);
        assertThat(vwap).noneMatch(p -> p.get(0).equals("09:20"));
        // the basis is 100 throughout, so the line is the futures VWAP less 100
        assertThat(vwap).contains(List.of("09:15", 25_950.0), List.of("09:30", 25_957.5), List.of("10:14", 25_979.5));
        assertThat(LevelsService.complete(levels, DAY)).isTrue();
    }

    @Test
    void aFinishedDayIsKeptOnlyOnceItsDataIsThere() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        // the day's load is recorded (the cache keeps a day under its active manifest), its ticks are not there yet
        jdbc.update("insert into md.load_manifest (kind, session_date, underlying, source_name, source_detail, datasets, status, "
                + "tool_version) values ('CAPTURE', ?, 'NIFTY', 'test', 'test', '{index_tick}', 'ACTIVE', 'test')", EMPTY_DAY);
        LevelsController controller = new LevelsController(new LevelsService(dataSource), new ChartDb(dataSource));
        // read before the day's ticks were loaded: answered, not kept
        Map<String, Object> early = controller.levels(EMPTY_DAY.toString(), "NIFTY");
        assertThat(early).containsEntry("indexMinutes", 0);
        assertThat(LevelsService.complete(early, EMPTY_DAY)).isFalse();
        assertThat(kept(jdbc, EMPTY_DAY)).isZero();

        // the ticks arrive (the Mac's 16:00 sync): a later read computes the day again and keeps it
        for (int i = 0; i < 40; i++) {
            minute(jdbc, EMPTY_DAY, i, 26_050.0);
        }
        Map<String, Object> later = new LevelsController(new LevelsService(dataSource), new ChartDb(dataSource))
                .levels(EMPTY_DAY.toString(), "NIFTY");
        assertThat(later).containsEntry("indexMinutes", 40);
        assertThat(kept(jdbc, EMPTY_DAY)).isEqualTo(1);
    }

    @Test
    void completeness() {
        LocalDate recent = LocalDate.now(MarketTime.IST).minusDays(1);
        // the index's last minute where the day's chart ends (15:29; 15:40 from 7 Dec 2026, CAS 2.0)
        String last = ChartDay.end(recent).minusMinutes(1).toString();
        // a VWAP line that stops well before the index's last minute: its futures were still loading
        String until = ChartDay.end(recent).toString();                      // read after the day's end
        Map<String, Object> early = Map.of("indexMinutes", 375, "indexLast", last, "until", until,
                "lines", Map.of("vwap", List.of(List.of("09:15", 1.0), List.of("12:00", 1.0))));
        assertThat(LevelsService.complete(early, recent)).isFalse();
        Map<String, Object> whole = Map.of("indexMinutes", 375, "indexLast", last, "until", until,
                "lines", Map.of("vwap", List.of(List.of("09:15", 1.0), List.of(ChartDay.end(recent).minusMinutes(10).toString(), 1.0))));
        assertThat(LevelsService.complete(whole, recent)).isTrue();
        Map<String, Object> noVwap = Map.of("indexMinutes", 375, "until", until, "lines", Map.of("vwap", List.of(), "ema20", List.of()));
        // a recent day without its VWAP may still be waiting for its futures ticks; an old one is as it will stay
        assertThat(LevelsService.complete(noVwap, LocalDate.now(MarketTime.IST).minusDays(1))).isFalse();
        LocalDate old = LocalDate.now(MarketTime.IST).minusDays(30);
        assertThat(LevelsService.complete(Map.of("indexMinutes", 375, "until", ChartDay.end(old).toString(),
                "lines", Map.of("vwap", List.of(), "ema20", List.of())), old)).isTrue();
        assertThat(LevelsService.complete(Map.of("indexMinutes", 0), DAY)).isFalse();
        // kept before v5: no count of index minutes, read again
        assertThat(LevelsService.complete(Map.of("source", "ticks"), DAY)).isFalse();
    }

    private static int kept(JdbcTemplate jdbc, LocalDate day) {
        return jdbc.queryForObject("select count(*) from md.chart_day_cache where kind like 'levels%' and session_date = ?",
                Integer.class, day);
    }
}
