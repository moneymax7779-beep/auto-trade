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
        day1b.settlementSource((u, d) -> d.equals(EXPIRY) ? 26150.0 : null);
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

    @Test
    void aLiveRestartStartsTheDayFromYesterdaysClosingMarks() {
        // audit D-05: the closing mark must reach the database, or the restarted pool starts the day from −entry costs
        LabEngineTest t = new LabEngineTest();
        LabConfig cfg = t.config(FLY);
        JdbcLabStore store = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:d05", "it");
        LabEngine day1 = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, cfg.pool(), store,
                d -> null, true);
        day1.accept(t.index(ENTRY, "09:59:30", 26010));
        t.flyQuotes(day1, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        day1.accept(t.index(ENTRY, "10:00:05", 26012));
        // the close: cost to close 400 + 5 − 110 − 1 = 294 vs a 249 credit → −45 points, −₹2,925 before costs
        t.flyQuotes(day1, ENTRY, "15:29:40", 399, 400, 4, 5, 110, 111, 1, 2);
        day1.accept(t.index(ENTRY, "15:30:10", 26300));
        day1.accept(t.index(ENTRY, "15:31:00", 26300));             // day end
        day1.finish(false);

        LabConfig cfg2 = t.config(FLY);
        PoolGuard pool2 = cfg2.pool();
        JdbcLabStore again = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:d05", "it");
        LabEngine day2 = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg2.arms, cfg2.guards, pool2, again,
                d -> null, true);                                    // a new process: no quotes at all
        Structure s = day2.open().getFirst();
        double lastMark = ((Number) s.meta().get("lastMark")).doubleValue();
        assertThat(lastMark).isLessThan(-2_925);                    // −2,925 and the entry costs
        day2.accept(t.index(ENTRY.plusDays(1), "09:15:30", 26300));
        double sellStart = ((Number) ((Map<?, ?>) pool2.state().get("engineDayStart")).get("SELL")).doubleValue();
        assertThat(sellStart).isCloseTo(lastMark, within(0.01));
        day2.finish(false);
    }

    @Test
    void liveStateBelongsToItsRunAndAnotherVersionsOpenStructuresAreCounted() {
        // audit D-12: a new lab file version gets its own pool, guards and arm memory, and sees the old run's open ones
        JdbcLabStore a = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:ver-a", "it");
        JdbcLabStore b = new JdbcLabStore(dataSource, true, ENTRY, "lab.v2.yaml", "sha256:ver-b", "it");
        assertThat(a.scope()).isEqualTo("LIVE:" + a.runId());
        assertThat(b.scope()).isNotEqualTo(a.scope());
        a.saveState("pool", Map.of("realized", -12_345));
        assertThat(b.loadState("pool")).isEmpty();
        assertThat(JdbcLabStore.liveScope(dataSource, "sha256:ver-a")).isEqualTo(a.scope());
        assertThat(JdbcLabStore.liveScope(dataSource, "sha256:never")).isNull();

        int before = JdbcLabStore.openUnderOtherLiveVersions(dataSource, "sha256:ver-b");
        jdbc().update("insert into lab.structure (run_id, arm, label, book, underlying, expiry, lot, lots, opened_at, legs) "
                + "values (?, 'fly', 'CANDIDATE', 'PAPER_SELL', 'NIFTY', ?, 65, 1, now(), '[]')", a.runId(), EXPIRY);
        assertThat(JdbcLabStore.openUnderOtherLiveVersions(dataSource, "sha256:ver-b")).isEqualTo(before + 1);
        assertThat(JdbcLabStore.openUnderOtherLiveVersions(dataSource, "sha256:ver-a"))
                .isEqualTo(JdbcLabStore.openUnderOtherLiveVersions(dataSource, "sha256:ver-b") - 1);
    }

    @Test
    void theSettlementIsTheOfficialCloseBeforeCas2AndTheRecordedPriceFromIt() {
        // audit D-01: never the mean of the last half hour
        JdbcTemplate jdbc = jdbc();
        LocalDate before = LocalDate.of(2026, 12, 1), unseen = LocalDate.of(2026, 11, 24), cas2 = LocalDate.of(2026, 12, 8);
        String insert = "insert into md.index_tick (manifest_id, session_date, underlying, recv_ts, src_seq, price) "
                + "values (0, ?, 'NIFTY', (?::date + ?::time) at time zone 'Asia/Kolkata', 1, ?)";
        jdbc.update(insert, before, before, "15:20:00", 25950.0);
        jdbc.update(insert, before, before, "15:30:20", 25893.25);
        jdbc.update(insert, before, before, "15:36:00", 25893.25);
        jdbc.update(insert, before, before, "15:44:59", 25893.25);
        jdbc.update(insert, unseen, unseen, "15:30:20", 25500.0);          // the day's capture ended before 15:35
        jdbc.update(insert, cas2, cas2, "15:44:59", 25935.35);             // the CAS close: not the settlement
        java.util.function.BiFunction<String, LocalDate, Double> fsp = Lab.settlementFrom(dataSource);

        assertThat(fsp.apply("NIFTY", before)).isEqualTo(25893.25);
        assertThat(fsp.apply("NIFTY", unseen)).isNull();
        assertThat(fsp.apply("NIFTY", cas2)).isNull();
        JdbcLabStore.recordSettlement(dataSource, "NIFTY", cas2, 25929.4, "test");
        assertThat(fsp.apply("NIFTY", cas2)).isEqualTo(25929.4);
        JdbcLabStore.recordSettlement(dataSource, "NIFTY", unseen, 25510.0, "test");   // a recorded price always wins
        assertThat(fsp.apply("NIFTY", unseen)).isEqualTo(25510.0);
        assertThat(fsp.apply("SENSEX", before)).isNull();
    }

    @Test
    void theDefenceMonitorWritesOneRiskRowPerOpenStructurePerMinute() {
        LabEngineTest t = new LabEngineTest();
        LabConfig cfg = t.config(FLY);
        JdbcLabStore store = new JdbcLabStore(dataSource, true, ENTRY, "lab.v1.yaml", "sha256:defence", "it");
        LabEngine e = new LabEngine(new LabCalendar(Set.of(), Set.of()), cfg.arms, cfg.guards, cfg.pool(), store,
                d -> null, true);
        e.accept(t.index(ENTRY, "09:59:30", 26010));
        t.flyQuotes(e, ENTRY, "09:59:40", 150, 151, 140, 141, 20, 21, 19, 20);
        e.accept(t.index(ENTRY, "10:00:05", 26012));
        for (int i = 0; i <= 3; i++) {                              // quotes every minute, as the feed sends them
            t.flyQuotes(e, ENTRY, String.format("10:%02d:10", i), 150, 151, 140, 141, 20, 21, 19, 20);
            e.accept(t.index(ENTRY, String.format("10:%02d:20", i), 26012));
        }
        e.finish(false);
        long id = e.open().getFirst().id();
        Map<String, Object> row = jdbc().queryForMap("select count(*) n, max(max_loss) ml, min(gamma) g, "
                + "bool_and(not estimated) quoted, max(liquidity) liq from lab.defence_snapshot where structure_id = ?", id);
        assertThat(((Number) row.get("n")).intValue()).isGreaterThanOrEqualTo(3);
        assertThat(((Number) row.get("ml")).doubleValue()).isGreaterThan((500 - 249) * 65.0);
        assertThat(((Number) row.get("g")).doubleValue()).isNegative();
        assertThat(row.get("quoted")).isEqualTo(true);
        assertThat(row.get("liq")).isEqualTo("OK");
    }
}
