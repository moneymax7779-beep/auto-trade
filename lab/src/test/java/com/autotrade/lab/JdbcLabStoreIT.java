package com.autotrade.lab;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.autotrade.lab.LabEngineTest.ENTRY;
import static com.autotrade.lab.LabEngineTest.EXPIRY;
import static com.autotrade.lab.LabEngineTest.FLY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** V79 on the real schema: a live restart mid-cycle restores the open fly, its arm memory and guards, and settles it. */
@Testcontainers(disabledWithoutDocker = true)
class JdbcLabStoreIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(TIMESCALE);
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
    void aLiveRestartRestoresTheOpenFlyAndSettlesItAtExpiry() {
        LabEngineTest t = new LabEngineTest();
        LabConfig cfg = t.config(FLY);
        JdbcLabStore first = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:test", "it");
        LabEngine day1 = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, cfg.pool(), first,
                d -> null, true);
        day1.accept(t.index(ENTRY, "09:59:30", 26010));
        t.flyQuotes(day1, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        day1.accept(t.index(ENTRY, "10:00:05", 26012));
        day1.finish(false);                                        // restart at 10:00 on the entry day

        // the restarted process: same LIVE run (same config hash), the fly comes back, no second entry
        LabConfig cfg2 = t.config(FLY);
        JdbcLabStore second = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:test", "it");
        assertThat(second.runId()).isEqualTo(first.runId());
        LabEngine day1b = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg2.arms, cfg2.guards, cfg2.pool(), second,
                d -> null, true);
        assertThat(day1b.open()).hasSize(1);
        Structure s = day1b.open().getFirst();
        assertThat(s.book()).isEqualTo(Structure.Book.PAPER_SELL);
        assertThat(s.creditPts()).isCloseTo(249.0, within(1e-9));
        assertThat(((Number) s.meta().get("W")).intValue()).isEqualTo(500);
        // the arm's memory came back too: the cycle is taken, so a closed fly would not be re-entered this cycle
        assertThat(String.valueOf(cfg2.arms.getFirst().memory().get("cycles"))).contains("NIFTY|" + EXPIRY);
        day1b.accept(t.index(ENTRY, "10:01:05", 26012));
        t.flyQuotes(day1b, ENTRY, "10:01:40", 150, 151, 140, 141, 20, 21, 19, 20);
        day1b.accept(t.index(ENTRY, "10:02:05", 26012));              // inside the entry window, spot and quotes in
        assertThat(day1b.open()).hasSize(1);
        assertThat(jdbc().queryForObject("select count(*) from lab.structure where run_id = ?", Integer.class,
                first.runId())).isEqualTo(1);
        day1b.accept(t.index(ENTRY, "15:31:00", 26000));

        for (int m = 0; m < 30; m++) {
            day1b.accept(t.index(EXPIRY, String.format("15:%02d:30", m), m < 15 ? 26100 : 26200));
        }
        day1b.accept(t.index(EXPIRY, "15:31:05", 26200));
        day1b.finish(false);

        JdbcTemplate jdbc = jdbc();
        Map<String, Object> row = jdbc.queryForMap("select close_reason, gross_rs, net_rs, book from lab.structure "
                + "where run_id = ?", first.runId());
        assertThat(row.get("close_reason")).isEqualTo("EXPIRY");
        assertThat(((Number) row.get("gross_rs")).doubleValue()).isCloseTo((249 - 150) * 65.0, within(0.01));
        assertThat(row.get("book")).isEqualTo("PAPER_SELL");
        List<String> kinds = jdbc.queryForList("select kind from lab.event where run_id = ? order by id", String.class,
                first.runId());
        assertThat(kinds).contains("OPEN", "CLOSE");
        String report = Lab.report(dataSource, first.runId(), List.of("fly"));
        assertThat(report).contains("fly").contains("CANDIDATE");
    }

    private static JdbcTemplate jdbc() {
        return new JdbcTemplate(dataSource);
    }

    @Test
    void theAccountHolderUnpausesAPausedArm() {
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        JdbcLabStore store = new JdbcLabStore(dataSource, false, LocalDate.of(2026, 12, 1), "lab.v1.yaml", "sha256:x", "it");
        ArmGuard g = new ArmGuard(0, 0, 0, 1.5, 2);
        g.onClosed(-100);
        g.onClosed(-100);
        assertThat(g.paused()).isTrue();
        store.saveState("guard:fly", g.state());
        String scope = "REPLAY:" + store.runId();
        assertThat(JdbcLabStore.unpause(dataSource, scope, "nope")).isFalse();
        assertThat(JdbcLabStore.unpause(dataSource, scope, "fly")).isTrue();
        // a request, not an edit of the guard row (a running live lab would overwrite that at its next save)
        assertThat(store.loadState("unpause:fly")).containsKey("requested");
        ArmGuard back = new ArmGuard(0, 0, 0, 1.5, 2);
        back.restore(store.loadState("guard:fly"));
        assertThat(back.paused()).isTrue();
        assertThat(jdbc.queryForObject("select count(*) from lab.state where scope = ? and key = 'unpause:fly'",
                Integer.class, scope)).isEqualTo(1);
    }
}
