package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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

/**
 * The owner's member switch (V57, 28 Nov 2026; per trader V61, 29 Nov 2026): each trader off until set, each change
 * recorded, read again within 5 s elsewhere.
 */
@Testcontainers(disabledWithoutDocker = true)
class MemberViewIT {

    private static final AuthProperties OIDC = new AuthProperties("oidc", null, null, null, null, null, null, null);
    private static final UsernamePasswordAuthenticationToken MEMBER = new UsernamePasswordAuthenticationToken("demo", "x",
            List.of(new SimpleGrantedAuthority("OIDC_USER")));
    private static final UsernamePasswordAuthenticationToken RAVALI = new UsernamePasswordAuthenticationToken("ravali", "x",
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
        // the V57 global switch turned on before V61, kept as history (and checked to grant nobody)
        Flyway.configure().dataSource(db).locations("classpath:db/migration").target("60").load().migrate();
        new JdbcTemplate(db).update("insert into acct.member_view_change (full_view, changed_by) values (true, 'satya')");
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
        jdbc.update("delete from acct.member_view_change where member is not null");
        Hand clock = new Hand();
        MemberView here = new MemberView(jdbc, clock), elsewhere = new MemberView(jdbc, clock);
        assertThat(here.fullView("demo")).as("never set: the trader sees the chart only").isFalse();
        assertThat(here.restricted(OIDC, MEMBER)).isTrue();
        assertThat(here.restricted(OIDC, OPERATOR)).as("the owner always sees everything").isFalse();
        assertThat(elsewhere.fullView("demo")).isFalse();

        MemberView.State on = here.set("Demo ", true, "satya");
        assertThat(on.member()).as("kept as the login, lower case").isEqualTo("demo");
        assertThat(on.fullView()).isTrue();
        assertThat(on.changedBy()).isEqualTo("satya");
        assertThat(here.fullView("demo")).as("at once where it was changed").isTrue();
        assertThat(here.restricted(OIDC, MEMBER)).isFalse();
        assertThat(elsewhere.fullView("demo")).as("another reader keeps its last read for up to 5 s").isFalse();
        clock.now = clock.now.plus(Duration.ofSeconds(6));
        assertThat(elsewhere.fullView("demo")).isTrue();

        clock.now = clock.now.plus(Duration.ofSeconds(1));
        here.set("demo", false, "satya");
        assertThat(here.restricted(OIDC, MEMBER)).isTrue();
        assertThat(jdbc.queryForList("select full_view from acct.member_view_change where member = 'demo' order by id",
                Boolean.class)).containsExactly(true, false);
    }

    /** User 29 Nov 2026: "This flag has to be specific to a trader, should not be global". */
    @Test
    void eachTraderHasTheirOwnSettingAndTheOldGlobalSwitchGrantsNobody() {
        JdbcTemplate jdbc = new JdbcTemplate(db);
        jdbc.update("delete from acct.member_view_change where member is not null");
        assertThat(jdbc.queryForObject("select count(*) from acct.member_view_change where member is null and full_view",
                Integer.class)).as("the V57 global switch, left on before V61").isEqualTo(1);
        Hand clock = new Hand();
        MemberView view = new MemberView(jdbc, clock);
        assertThat(view.fullView("demo")).as("the old global row counts for nobody").isFalse();
        assertThat(view.fullView("ravali")).isFalse();
        assertThat(view.all()).as("only traders the owner has set are listed").isEmpty();

        view.set("ravali", true, "satya");
        clock.now = clock.now.plus(Duration.ofSeconds(1));
        view.set("demo", true, "satya");
        clock.now = clock.now.plus(Duration.ofSeconds(1));
        view.set("demo", false, "satya");
        MemberView fresh = new MemberView(jdbc, clock);
        assertThat(fresh.fullView("ravali")).isTrue();
        assertThat(fresh.fullView("demo")).as("the newest row for the trader wins").isFalse();
        assertThat(fresh.fullView("someone-else")).isFalse();
        assertThat(fresh.restricted(OIDC, RAVALI)).isFalse();
        assertThat(fresh.restricted(OIDC, MEMBER)).isTrue();
        assertThat(fresh.all()).extracting(MemberView.State::member, MemberView.State::fullView, MemberView.State::changedBy)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("demo", false, "satya"),
                        org.assertj.core.groups.Tuple.tuple("ravali", true, "satya"));

        assertThatThrownBy(() -> jdbc.update("insert into acct.member_view_change (full_view, changed_by) values (true, 'x')"))
                .as("no new global row").isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> view.set(" ", true, "satya")).isInstanceOf(IllegalArgumentException.class);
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
        assertThat(view.fullView("demo")).isFalse();
        assertThat(view.restricted(OIDC, MEMBER)).isTrue();
        assertThat(view.restricted(OIDC, OPERATOR)).isFalse();
    }
}
