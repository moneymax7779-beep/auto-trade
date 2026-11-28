package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/** The owner's member switch (V57, 28 Nov 2026): off until set, each change recorded, read again within 5 s elsewhere. */
@Testcontainers(disabledWithoutDocker = true)
class MemberViewIT {

    private static final AuthProperties OIDC = new AuthProperties("oidc", null, null, null, null, null, null, null);
    private static final UsernamePasswordAuthenticationToken MEMBER = new UsernamePasswordAuthenticationToken("demo", "x",
            List.of(new SimpleGrantedAuthority("OIDC_USER")));
    private static final UsernamePasswordAuthenticationToken OPERATOR = new UsernamePasswordAuthenticationToken("satya", "x",
            List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));

    private static PostgreSQLContainer postgres;
    private static HikariDataSource db;

    @BeforeAll
    static void start() {
        postgres = new PostgreSQLContainer(DockerImageName.parse("timescale/timescaledb:2.30.1-pg17")
                .asCompatibleSubstituteFor("postgres"));
        postgres.start();
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        db = new HikariDataSource(config);
        Flyway.configure().dataSource(db).locations("classpath:db/migration").load().migrate();
    }

    @AfterAll
    static void stop() {
        db.close();
        postgres.stop();
    }

    /** A clock moved by hand. */
    static final class Hand extends Clock {
        Instant now = Instant.parse("2026-11-28T04:00:00Z");

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void offUntilTheOwnerTurnsItOnAndEveryChangeIsKept() {
        JdbcTemplate jdbc = new JdbcTemplate(db);
        jdbc.update("delete from acct.member_view_change");
        Hand clock = new Hand();
        MemberView here = new MemberView(jdbc, clock), elsewhere = new MemberView(jdbc, clock);
        assertThat(here.fullView()).as("never set: members see the chart only").isFalse();
        assertThat(here.restricted(OIDC, MEMBER)).isTrue();
        assertThat(here.restricted(OIDC, OPERATOR)).isFalse();
        assertThat(elsewhere.fullView()).isFalse();

        MemberView.State on = here.set(true, "satya");
        assertThat(on.fullView()).isTrue();
        assertThat(on.changedBy()).isEqualTo("satya");
        assertThat(here.fullView()).as("at once where it was changed").isTrue();
        assertThat(here.restricted(OIDC, MEMBER)).isFalse();
        assertThat(elsewhere.fullView()).as("another reader keeps its last read for up to 5 s").isFalse();
        clock.now = clock.now.plus(Duration.ofSeconds(6));
        assertThat(elsewhere.fullView()).isTrue();

        clock.now = clock.now.plus(Duration.ofSeconds(1));
        here.set(false, "satya");
        assertThat(here.restricted(OIDC, MEMBER)).isTrue();
        assertThat(jdbc.queryForList("select full_view from acct.member_view_change order by id", Boolean.class))
                .containsExactly(true, false);
    }

    /** A member reads one session's data only for a live session the index pages show (MemberSessions, real query). */
    @Test
    void membersReadOnlyTheLiveSessionsTheIndexPagesShow() {
        JdbcTemplate jdbc = new JdbcTemplate(db);
        String insert = "insert into trade.session (account, mode, session_date, feed, strategy_id, strategy_hash, configs, "
                + "code_version, status) values (?, ?, date '2026-11-27', 'test', 'set', 'h', '{}'::jsonb, 'test', 'DONE') "
                + "returning id";
        long live = jdbc.queryForObject(insert, Long.class, "PAPER-1", "PAPER_LIVE");
        long signal = jdbc.queryForObject(insert, Long.class, "SIGNAL-1", "PAPER_LIVE");
        long shadow = jdbc.queryForObject(insert, Long.class, "SHADOW-1", "PAPER_LIVE");
        long replay = jdbc.queryForObject(insert, Long.class, "PAPER-1", "PAPER_REPLAY");
        MemberSessions sessions = new MemberSessions(jdbc);
        assertThat(sessions.shown(live)).isTrue();
        assertThat(sessions.shown(signal)).isFalse();
        assertThat(sessions.shown(shadow)).isFalse();
        assertThat(sessions.shown(replay)).isFalse();
        assertThat(sessions.shown(Long.MAX_VALUE)).as("no such session").isFalse();
    }

    @Test
    void anUnreadableSettingIsOff() {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(postgres.getJdbcUrl());
        config.setUsername(postgres.getUsername());
        config.setPassword(postgres.getPassword());
        HikariDataSource closed = new HikariDataSource(config);
        MemberView view = new MemberView(new JdbcTemplate(closed), new Hand());
        closed.close();
        assertThat(view.fullView()).isFalse();
        assertThat(view.restricted(OIDC, MEMBER)).isTrue();
    }
}
