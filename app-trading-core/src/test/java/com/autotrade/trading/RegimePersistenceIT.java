package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.time.LocalDate;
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

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/** Regime Phase 0 (V75): snapshots persist, NaN is stored as null, and a candidate links to its snapshot. */
@Testcontainers(disabledWithoutDocker = true)
class RegimePersistenceIT {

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

    @Test
    void snapshotsPersistAndCandidatesLinkToThem() {
        TradeStore store = new TradeStore(dataSource);
        long session = store.startSession("PAPER-1", "PAPER_REPLAY", LocalDate.of(2026, 12, 7), "test", "ma-cross",
                "sha256:x", Map.of(), "test");
        Instant t1 = Instant.parse("2026-12-07T07:57:00Z"), t2 = t1.plusSeconds(60);
        RegimeWriter writer = new RegimeWriter(dataSource);
        writer.add(session, RegimeWriterTest.snapshot("NIFTY", t1));
        writer.add(session, RegimeWriterTest.snapshot("NIFTY", t2));
        writer.add(session, RegimeWriterTest.snapshot("NIFTY", t2));         // the same minute twice: kept once
        writer.close();
        assertThat(writer.written()).as("the repeated minute is not stored, so not counted").isEqualTo(2);
        assertThat(writer.failed()).isZero();

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("select count(*) from trade.regime_snapshot where session_id = ?", Long.class, session))
                .isEqualTo(2);
        Map<String, Object> row = jdbc.queryForMap("select * from trade.regime_snapshot where session_id = ? and obs_time = ?",
                session, java.sql.Timestamp.from(t1));
        assertThat(row.get("quality")).isEqualTo("OK");
        assertThat(row.get("feature_version")).isEqualTo("regime-features-v1");
        assertThat(row.get("gex_proxy")).as("NaN stored as null").isNull();
        assertThat((Double) row.get("straddle_spread_pct")).isEqualTo(0.6);
        assertThat((Double) row.get("spot_vs_open_pct")).isEqualTo(0.12);

        // a candidate decided under the 07:58 snapshot, and one recorded with regime snapshots off
        store.candidate(session, "ma-cross", "NIFTY", t2.plusSeconds(25), "ENTER", "PE", "CROSS", true, null, 25744.25,
                Map.of("k", 1), t2);
        store.candidate(session, "ma-cross", "NIFTY", t2.plusSeconds(30), "ENTER", "CE", "CROSS", false, "budget", 25744.25,
                Map.of("k", 1));
        List<Map<String, Object>> linked = jdbc.queryForList("select c.side, r.obs_time, r.adx60 from trade.candidate c "
                + "left join trade.regime_snapshot r on r.session_id = c.session_id and r.underlying = c.underlying "
                + "and r.obs_time = c.regime_at where c.session_id = ? order by c.at", session);
        assertThat(linked).hasSize(2);
        assertThat(linked.get(0).get("side")).isEqualTo("PE");
        assertThat((Double) linked.get(0).get("adx60")).isEqualTo(25.0);
        assertThat(linked.get(1).get("obs_time")).as("off: no link").isNull();

        // regime snapshots on against a database without V75's column: the candidate is still recorded, without the link
        jdbc.execute("alter table trade.candidate drop column regime_at");
        try {
            store.candidate(session, "ma-cross", "NIFTY", t2.plusSeconds(40), "ENTER", "CE", "CROSS", true, null, 25744.25,
                    Map.of("k", 1), t2);
            assertThat(jdbc.queryForObject("select count(*) from trade.candidate where session_id = ?", Long.class, session))
                    .isEqualTo(3);
        } finally {
            jdbc.execute("alter table trade.candidate add column if not exists regime_at timestamptz");
        }
    }
}
