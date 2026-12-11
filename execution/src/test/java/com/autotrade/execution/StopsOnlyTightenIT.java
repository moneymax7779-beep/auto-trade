package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.autotrade.config.ThresholdConfig;
import com.autotrade.sim.CostModel;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Chart-line phase L1 (plan docs/plans/2026-11-28-chart-line-live-plan.md): a chart-line decision fans out to PAPER
 * subscriptions only, never to a DRY_RUN or LIVE account, and a follower refuses a non-PAPER chart-line intent that got
 * through anyway (LINE_PAPER_ONLY). Another strategy's decision still reaches the DRY_RUN account as before.
 */
/**
 * Fix 1 of the firefighting audit (user 10 Dec 2026, "a stop is never widened"): a RESTOP only tightens the premium stop
 * and the index stop (a LIVE chart line's owner excepted: ChartLineFollowerIT), and an add below the average keeps the
 * broker stop's trigger where it rested.
 */
@Testcontainers(disabledWithoutDocker = true)
class StopsOnlyTightenIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final LocalDate DAY = LocalDate.of(2026, 11, 30);

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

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
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static Instant ist(String time) {
        return LocalDateTime.parse(DAY + "T" + time).atZone(java.time.ZoneId.of("Asia/Kolkata")).toInstant();
    }

    private static CostModel costs() {
        return CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs", "india-index-options-costs.v2.yaml")));
    }

    @Test
    void aPaperLinesRestopNeverWidensTheStopOrTheIndexStop() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner-tight");
        long owner = accounts.ensureUser("kc-owner-tight", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-T", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-T", signal);
        String risk = "../config/risk/follower-risk.v19.yaml";
        long paper = accounts.ensureFollowerAccount(tenant, owner, "PAPER-T", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        FanOut fanOut = new FanOut(dataSource);
        fanOut.subscribe(group, paper, List.of(ChartLineStore.STRATEGY), 1.0);
        SignalDecisionStore store = new SignalDecisionStore(dataSource);
        store.insert(new SignalDecision(group, 9201, DAY, ist("10:02:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.ENTER, "CE", null, "CHART", "chart #5 BREAKOUT 23100", 7, "NSE_FO|7", "NIFTY 23100 CE",
                65, 100, 6_500, 500_000, 1, group + ":chart:5:ENTER", Map.of("strategy_lots", 1.0, "intended_lots", 1.0,
                        "stop_pct", 30.0, "chart_line_id", 5.0, "index_stop", 23_068.0)));
        fanOut.fanOut(group, DAY);
        BrokerAccount account = accounts.followers(group).stream().filter(a -> a.id() == paper).findFirst().orElseThrow();
        FollowerSimulator simulator = new FollowerSimulator(dataSource, costs(), FollowerRisk.load(Path.of(risk)), 1e9);
        assertThat(simulator.run(account, group, DAY).executed()).isEqualTo(1);
        String stopRow = "select s.direction || ' ' || s.spot_level::float8 from exec.position_spot_stop s join "
                + "exec.position p on p.id = s.position_id where p.broker_account_id = ?";
        String pct = "select stop_pct from exec.position where broker_account_id = ? and status = 'OPEN'";
        assertThat(jdbc.queryForObject(stopRow, String.class, paper)).isEqualTo("DOWN 23068");

        // a looser stop % (40 > 30): refused, both stops kept
        store.insert(new SignalDecision(group, 9201, DAY, ist("10:10:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #5 stop 23050", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                100, Double.NaN, 500_000, 1, group + ":chart:5:2:RESTOP", Map.of("stop_pct", 40.0, "chart_line_id", 5.0,
                        "index_stop", 23_050.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).reasons()).containsEntry("SKIPPED_STOP_WIDER", 1);
        assertThat(jdbc.queryForObject(pct, Double.class, paper)).isEqualTo(30.0);
        assertThat(jdbc.queryForObject(stopRow, String.class, paper)).as("index stop not widened").isEqualTo("DOWN 23068");

        // a tighter % with an index stop farther away: the % moves, the index stop stays
        store.insert(new SignalDecision(group, 9201, DAY, ist("10:12:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #5 stop 23040", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                100, Double.NaN, 500_000, 1, group + ":chart:5:3:RESTOP", Map.of("stop_pct", 25.0, "chart_line_id", 5.0,
                        "index_stop", 23_040.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).reasons()).containsEntry("EXECUTED", 1);
        assertThat(jdbc.queryForObject(pct, Double.class, paper)).isEqualTo(25.0);
        assertThat(jdbc.queryForObject(stopRow, String.class, paper)).isEqualTo("DOWN 23068");

        // both tighter: both move
        store.insert(new SignalDecision(group, 9201, DAY, ist("10:14:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #5 stop 23080", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                100, Double.NaN, 500_000, 1, group + ":chart:5:4:RESTOP", Map.of("stop_pct", 20.0, "chart_line_id", 5.0,
                        "index_stop", 23_080.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).reasons()).containsEntry("EXECUTED", 1);
        assertThat(jdbc.queryForObject(pct, Double.class, paper)).isEqualTo(20.0);
        assertThat(jdbc.queryForObject(stopRow, String.class, paper)).isEqualTo("DOWN 23080");
    }

    @Test
    void anAddBelowTheAverageKeepsTheStopsTrigger() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner-add");
        long owner = accounts.ensureUser("kc-owner-add", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-A", 500_000, DAY,
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "SET-A", signal);
        String risk = "../config/risk/follower-risk.v2.yaml";
        long id = accounts.ensureFollowerAccount(tenant, owner, "F-A", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        FanOut fanOut = new FanOut(dataSource);
        fanOut.subscribe(group, id, List.of("expiry-trend-rider"), 1.0);
        SignalDecisionStore store = new SignalDecisionStore(dataSource);
        // 1 of 4 units at 100 with Rs 4L -> scale 50 -> 50 lots, stop 40 % (trigger ~60); the add of 1 unit fills at 80
        store.insert(new SignalDecision(group, 9202, DAY, ist("12:20:00"), "expiry-trend-rider", 3, "SENSEX",
                SignalDecision.Action.ENTER, "CE", null, "CONFIRMED", "BREAK", 8, null, "SENSEX E", 20, 100, 400_000, 500_000,
                50, "SA:1", Map.of("strategy_lots", 1.0, "intended_lots", 4.0, "stop_pct", 40.0)));
        fanOut.fanOut(group, DAY);
        BrokerAccount account = accounts.followers(group).getFirst();
        FollowerSimulator simulator = new FollowerSimulator(dataSource, costs(), FollowerRisk.load(Path.of(risk)), 1e9);
        assertThat(simulator.run(account, group, DAY).executed()).isEqualTo(1);
        Map<String, Object> before = jdbc.queryForMap("select average_entry, stop_pct from exec.position where "
                + "broker_account_id = ?", id);
        double avg0 = ((Number) before.get("average_entry")).doubleValue();
        double pct0 = ((Number) before.get("stop_pct")).doubleValue();
        assertThat(pct0).isEqualTo(40.0);

        store.insert(new SignalDecision(group, 9202, DAY, ist("12:40:00"), "expiry-trend-rider", 3, "SENSEX",
                SignalDecision.Action.ADD, "CE", null, "RUNNER", "ADD", 8, null, "SENSEX E", 20, 80, Double.NaN, 500_000,
                50, "SA:2", Map.of("strategy_lots", 1.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).executed()).isEqualTo(1);
        Map<String, Object> after = jdbc.queryForMap("select quantity_open, average_entry, stop_pct from exec.position "
                + "where broker_account_id = ?", id);
        double avg1 = ((Number) after.get("average_entry")).doubleValue();
        double pct1 = ((Number) after.get("stop_pct")).doubleValue();
        assertThat(((Number) after.get("quantity_open")).longValue()).isEqualTo(2000L);
        assertThat(avg1).isLessThan(avg0);
        assertThat(pct1).as("a tighter % on the lower average").isLessThan(pct0);
        assertThat(avg1 * (1 - pct1 / 100)).as("the trigger did not move").isCloseTo(avg0 * (1 - pct0 / 100),
                org.assertj.core.data.Offset.offset(1e-9));
    }
}
