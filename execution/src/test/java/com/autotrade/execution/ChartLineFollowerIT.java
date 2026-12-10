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
@Testcontainers(disabledWithoutDocker = true)
class ChartLineFollowerIT {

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

    private static SignalDecision enter(long group, String strategy, String key) {
        return new SignalDecision(group, 9101, DAY, ist("10:02:00"), strategy, 8, "NIFTY", SignalDecision.Action.ENTER,
                "CE", null, "CHART", "chart #1 BREAKOUT 23100", 7, "NSE_FO|7", "NIFTY 23100 CE", 65, 100, 6_500, 500_000,
                1, key, Map.of("strategy_lots", 1.0, "intended_lots", 1.0, "stop_pct", 30.0, "chart_line_id", 1.0));
    }

    private static SignalDecision liveEnter(long group, String key, String time, double budget) {
        return new SignalDecision(group, 9102, DAY, ist(time), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.ENTER, "CE", null, "CHART", "chart #2 BREAKOUT 23100 LIVE", 7, "NSE_FO|7",
                "NIFTY 23100 CE", 65, 100, budget, 500_000, 4, key, Map.of("strategy_lots", 4.0, "intended_lots", 4.0,
                        "stop_pct", 30.0, "chart_line_id", 2.0, "line_live", 1.0, "index_stop", 23_068.0));
    }

    /**
     * Phase L2 (D2, D3, D5): a LIVE line reaches the DRY_RUN subscriber too, which takes it at the v22 ceiling of 1 lot
     * whatever the model's size, and refuses chart-line entries once its own chart-line loss today reaches Rs 10,000.
     */
    @Test
    void aLiveLineReachesEverySubscriberAtOneLotUntilItsOwnLossLimit() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner-live");
        long owner = accounts.ensureUser("kc-owner-live", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-L", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        long group = accounts.ensureCopyGroup(tenant, "LIVE-SET-L", signal);
        String risk = "../config/risk/follower-risk.v22.yaml";
        long dry = accounts.ensureFollowerAccount(tenant, owner, "DRY-L", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        FanOut fanOut = new FanOut(dataSource);
        fanOut.subscribe(group, dry, List.of(ChartLineStore.STRATEGY), 1.0);
        SignalDecisionStore store = new SignalDecisionStore(dataSource);
        // the model bought 4 lots (Rs 26,000): scaled to this Rs 5 L account that is 4 lots, the v22 ceiling makes it 1
        store.insert(liveEnter(group, group + ":chart:2:ENTER", "10:02:00", 26_000));
        assertThat(fanOut.fanOut(group, DAY)).as("a LIVE line: the DRY_RUN subscriber too").isEqualTo(1);

        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk v22 = FollowerRisk.load(Path.of(risk));
        BrokerAccount account = accounts.followers(group).stream().filter(a -> a.id() == dry).findFirst().orElseThrow();
        FollowerSimulator simulator = new FollowerSimulator(dataSource, costs, v22, 1e9);
        assertThat(simulator.run(account, group, DAY).executed()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select quantity_open from exec.position where broker_account_id = ? "
                + "and strategy_id = 'chart-line'", Long.class, dry)).as("1 lot (live.max_lots)").isEqualTo(65L);
        // V60: the line's index stop on this side (a CE's: sold at or below 23068)
        String stopRow = "select s.direction || ' ' || s.spot_level::float8 || ' ' || s.chart_line_id from "
                + "exec.position_spot_stop s join exec.position p on p.id = s.position_id where p.broker_account_id = ?";
        assertThat(jdbc.queryForObject(stopRow, String.class, dry)).isEqualTo("DOWN 23068 2");

        // V59 RESTOP: the signal moved the line's stop; the follower's position takes the new stop_pct, sells nothing
        store.insert(new SignalDecision(group, 9102, DAY, ist("10:10:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #2 stop 23085", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                104, Double.NaN, 500_000, 4, group + ":chart:2:3:RESTOP", Map.of("stop_pct", 18.5, "chart_line_id", 2.0,
                        "line_live", 1.0, "index_stop", 23_083.0)));
        assertThat(fanOut.fanOut(group, DAY)).isEqualTo(1);
        FollowerSimulator.DayResult restopped = simulator.run(account, group, DAY);
        assertThat(restopped.reasons()).containsEntry("EXECUTED", 1);
        assertThat(restopped.closed()).isZero();
        assertThat(jdbc.queryForMap("select status, stop_pct, quantity_open from exec.position where broker_account_id = ? "
                + "and strategy_id = 'chart-line'", dry)).containsEntry("status", "OPEN").containsEntry("quantity_open", 65L)
                .extractingByKey("stop_pct").satisfies(v -> assertThat(((Number) v).doubleValue()).isEqualTo(18.5));
        assertThat(jdbc.queryForObject(stopRow, String.class, dry)).as("the index stop moved too").isEqualTo("DOWN 23083 2");

        // review 28 Nov 2026: a RESTOP whose stop would sit at or above the bid is skipped; the old stop stays
        jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, "
                + "symbol, expiry, strike, option_type, ltp, bid_px, bid_qty, bid_orders, ask_px, ask_qty, ask_orders, "
                + "analytics_complete, depth_complete) values (1, current_date, 'NIFTY', now(), 1, 7, 'NIFTY 23100 CE', "
                + "current_date + 4, 23100, 'CE', 90, array[90]::float8[], '{650}', '{3}', array[90.5]::float8[], '{650}', "
                + "'{3}', false, true)");
        store.insert(new SignalDecision(group, 9102, DAY, ist("10:12:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #2 stop 23098", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                92, Double.NaN, 500_000, 4, group + ":chart:2:4:RESTOP", Map.of("stop_pct", 5.0, "chart_line_id", 2.0,
                        "line_live", 1.0, "index_stop", 23_096.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).reasons()).containsEntry("SKIPPED_STOP_ABOVE_BID", 1);
        assertThat(jdbc.queryForObject("select stop_pct from exec.position where broker_account_id = ? and strategy_id = "
                + "'chart-line'", Double.class, dry)).as("the old stop kept").isEqualTo(18.5);
        assertThat(jdbc.queryForObject(stopRow, String.class, dry)).as("the index stop still moves").isEqualTo("DOWN 23096 2");

        // fix 1 (10 Dec 2026): a LIVE line's owner may loosen its stop (D2: only by confirming LIVE again); it moves, and
        // the audit says who and from what
        store.insert(new SignalDecision(group, 9102, DAY, ist("10:14:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.RESTOP, "CE", null, null, "chart #2 stop 23062", 7, "NSE_FO|7", "NIFTY 23100 CE", 65,
                104, Double.NaN, 500_000, 4, group + ":chart:2:5:RESTOP", Map.of("stop_pct", 22.0, "chart_line_id", 2.0,
                        "line_live", 1.0, "index_stop", 23_060.0)));
        fanOut.fanOut(group, DAY);
        assertThat(simulator.run(account, group, DAY).reasons()).containsEntry("EXECUTED", 1);
        assertThat(jdbc.queryForObject("select stop_pct from exec.position where broker_account_id = ? and strategy_id = "
                + "'chart-line'", Double.class, dry)).isEqualTo(22.0);
        assertThat(jdbc.queryForObject(stopRow, String.class, dry)).isEqualTo("DOWN 23060 2");
        assertThat(jdbc.queryForObject("select detail->>'from_pct' || '->' || (detail->>'to_pct') from exec.audit_log "
                + "where broker_account_id = ? and action = 'STOP_LOOSENED_BY_OWNER'", String.class, dry))
                .isEqualTo("18.5->22.0");

        // review 28 Nov 2026 (critical): the signal's EXIT carries no line_live; it must still reach the DRY_RUN account
        store.insert(new SignalDecision(group, 9102, DAY, ist("10:20:00"), ChartLineStore.STRATEGY, 8, "NIFTY",
                SignalDecision.Action.EXIT, "CE", null, null, "CHART_TARGET", 7, "NSE_FO|7", "NIFTY 23100 CE", 65, 120,
                Double.NaN, 500_000, 4, group + ":9102:9", Map.of("bought_quantity", 260.0)));
        assertThat(fanOut.fanOut(group, DAY)).as("the EXIT reaches the DRY_RUN follower").isEqualTo(1);
        assertThat(simulator.run(account, group, DAY).closed()).isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from exec.position where broker_account_id = ? and strategy_id = "
                + "'chart-line'", String.class, dry)).isEqualTo("CLOSED");

        // the position's day ends at a Rs 10,400 loss: chart-line's own limit (Rs 10,000) stops its next entry
        jdbc.update("update exec.position set realised_gross = -10400, charges = 0 where broker_account_id = ? "
                + "and strategy_id = 'chart-line'", dry);
        store.insert(liveEnter(group, group + ":chart:3:ENTER", "11:00:00", 26_000));
        fanOut.fanOut(group, DAY);
        FollowerSimulator.DayResult second = simulator.run(account, group, DAY);
        assertThat(second.reasons()).containsEntry("REJECTED_STRATEGY_DAILY_LOSS", 1);
    }

    @Test
    void chartLineReachesPaperBooksOnly() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(tenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(tenant, owner, "SIGNAL-1", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        long group = accounts.ensureCopyGroup(tenant, "LIVE-SET", signal);
        String risk = "../config/risk/follower-risk.v19.yaml";
        long paper = accounts.ensureFollowerAccount(tenant, owner, "PAPER-F", BrokerType.PAPER, TradeMode.PAPER, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        long dry = accounts.ensureFollowerAccount(tenant, owner, "DRY-F", BrokerType.ZERODHA, TradeMode.DRY_RUN, 500_000,
                EquityMode.FIXED, DAY, risk, 100);
        FanOut fanOut = new FanOut(dataSource);
        // (a LIVE account needs a broker login to exist here; the fan-out's rule is "PAPER only", so DRY_RUN shows it)
        for (long account : List.of(paper, dry)) {
            fanOut.subscribe(group, account, List.of(ChartLineStore.STRATEGY, "ma-cross"), 1.0);
        }
        // the ticket's dry fan-out (plan 4.3): what a PAPER and a LIVE line would do on each subscriber
        ChartLinePreview preview = new ChartLinePreview(dataSource);
        java.util.function.BiFunction<String, Long, String> outcome = (mode, id) -> preview.resolve(mode).stream()
                .filter(t -> t.accountId() == id).findFirst().orElseThrow().outcome();
        assertThat(outcome.apply("PAPER", paper)).isEqualTo("PAPER");
        assertThat(outcome.apply("PAPER", dry)).isEqualTo("NONE");
        assertThat(outcome.apply("LIVE", paper)).isEqualTo("PAPER");
        assertThat(outcome.apply("LIVE", dry)).isEqualTo("DRY_RUN");
        assertThat(preview.resolve("LIVE")).noneMatch(t -> t.accountId() == dry && "LIVE".equals(t.outcome()));

        SignalDecisionStore store = new SignalDecisionStore(dataSource);
        store.insert(enter(group, ChartLineStore.STRATEGY, group + ":chart:1:ENTER"));
        store.insert(enter(group, "ma-cross", group + ":9101:1"));

        fanOut.fanOut(group, DAY);
        assertThat(jdbc.queryForList("select broker_account_id from exec.trade_intent where strategy_id = 'chart-line' "
                + "and tenant_id = ?", Long.class, tenant)).as("chart-line: the PAPER book only").containsExactly(paper);
        assertThat(jdbc.queryForList("select broker_account_id from exec.trade_intent where strategy_id = 'ma-cross' "
                + "and tenant_id = ? order by broker_account_id", Long.class, tenant)).as("another strategy: as before").containsExactly(paper, dry);

        // a DRY_RUN chart-line intent that got through anyway is refused by the follower
        jdbc.update("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, broker_type, "
                + "execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, symbol, state, "
                + "idempotency_key) select tenant_id, trade_batch_id, ?, 'ZERODHA', 'DRY_RUN', strategy_id, priority, "
                + "underlying, action, option_side, instrument_token, symbol, 'CREATED', idempotency_key || ':forged' "
                + "from exec.trade_intent where strategy_id = 'chart-line' and broker_account_id = ?", dry, paper);
        jdbc.update("delete from exec.trade_intent where strategy_id = 'ma-cross' and broker_account_id = ?", dry);
        CostModel costs = CostModel.from(ThresholdConfig.load(Path.of("..", "config", "costs",
                "india-index-options-costs.v2.yaml")));
        FollowerRisk followerRisk = FollowerRisk.load(Path.of(risk));
        BrokerAccount dryAccount = accounts.followers(group).stream().filter(a -> a.id() == dry).findFirst().orElseThrow();
        FollowerSimulator.DayResult refused = new FollowerSimulator(dataSource, costs, followerRisk, 1e9)
                .run(dryAccount, group, DAY);
        assertThat(refused.reasons()).containsEntry("REJECTED_LINE_PAPER_ONLY", 1);
        assertThat(jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ?", Integer.class, dry))
                .isZero();
    }
}
