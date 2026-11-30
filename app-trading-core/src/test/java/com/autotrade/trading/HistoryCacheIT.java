package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalTime;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.core.time.MarketTime;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The history cache's v4 fingerprint (29 Nov 2026, user: "think about not clearing the cache on docker restart"): what a
 * Postgres restart or crash recovery changes (start time, statistics, write counters) must leave it as it was, and a new
 * bar fetch must change it, also when the bar aggregate comes from the memo.
 */
@Testcontainers(disabledWithoutDocker = true)
class HistoryCacheIT {

    private static final LocalDate DAY = LocalDate.of(2026, 11, 27);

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

    private static void fetch(JdbcTemplate jdbc, LocalDate day, double close) {
        Timestamp start = Timestamp.from(day.atTime(LocalTime.of(9, 15)).atZone(MarketTime.IST).toInstant());
        jdbc.update("insert into hist.candle (instrument_key, underlying, kind, bar_start, open, high, low, close, source) "
                + "values ('NSE_INDEX|Nifty 50', 'NIFTY', 'INDEX', ?, ?, ?, ?, ?, 'test')", start, close, close, close, close);
        jdbc.update("insert into hist.fetch_log (underlying, kind, instrument_key, from_date, to_date, candles, status) "
                + "values ('NIFTY', 'INDEX', 'NSE_INDEX|Nifty 50', ?, ?, 1, 'OK')", day, day);
    }

    @Test
    void theFingerprintSurvivesWhatARestartChangesAndFollowsANewBarFetch(@TempDir Path dir) throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        fetch(jdbc, DAY.minusDays(1), 26_000);
        Path memo = dir.resolve("memo");
        String before = HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, memo);
        assertThat(Files.list(memo)).as("the bar aggregate is remembered").isNotEmpty();

        jdbc.execute("select pg_stat_reset()");                   // what crash recovery does to the write counters
        assertThat(HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, memo))
                .as("statistics reset").isEqualTo(before);

        fetch(jdbc, DAY.minusDays(2), 25_900);                    // one more bar, fetched and logged as BarFetcher does
        String after = HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, memo);
        assertThat(after).as("a new bar before the day").isNotEqualTo(before);
        assertThat(HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, memo)).isEqualTo(after);

        fetch(jdbc, DAY.plusDays(1), 26_100);                     // a bar after the day is not in its history
        assertThat(HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, memo))
                .as("a fetch after the day changes only the bar memo's key, not the day's bars")
                .isEqualTo(HistoryCache.fingerprint(dataSource, null, "ticks|backfill=true", DAY, null));
    }

    @Test
    void theZtIdentityIsTheDatabaseAndItsTablesSizesNotItsStartTime() throws Exception {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("create table if not exists public.market_candles (bar_start timestamptz, close double precision)");
        jdbc.execute("create table if not exists public.option_tick_snapshots (captured_at timestamptz, iv double precision)");
        String before = HistoryCache.fingerprint(dataSource, dataSource, "ticks", DAY, null);
        jdbc.execute("select pg_stat_reset()");
        assertThat(HistoryCache.fingerprint(dataSource, dataSource, "ticks", DAY, null)).isEqualTo(before);
        jdbc.update("insert into public.market_candles select now() - interval '30 days', g from generate_series(1, 400) g");
        assertThat(HistoryCache.fingerprint(dataSource, dataSource, "ticks", DAY, null))
                .as("rows written to zt's candles").isNotEqualTo(before);
    }
}
