package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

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

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * V74 (user 7 Dec 2026: "I should be able to place live orders for all traders with line strategy", then "even the
 * manual trade should be eligible for LIVE trade"): the database is
 * migrated to V72, the accounts of 7 Dec are made (the owner's LIVE account with no LIVE choice of its own on v23, a
 * member's LIVE account on v24 in a workspace the LIVE-SET group is shared with, its paper twin, and accounts V74 must
 * leave alone), then V74 runs. Afterwards a LIVE line reaches both LIVE accounts LIVE at 1 lot, the others as before, and
 * both may buy manual LIVE.
 */
@Testcontainers(disabledWithoutDocker = true)
class ChartLineLiveAllIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 7);
    private static final String RISK = "../config/risk/follower-risk.";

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
        jdbc = new JdbcTemplate(dataSource);
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").target(target).load();
    }

    /** A real account made LIVE as the Accounts page does it (a broker app, LIVE trading on). */
    private static void live(long tenant, long account, String app) {
        long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, name, "
                + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', ?, 'file:kite-key', 'file:kite-secret') returning id",
                Long.class, tenant, app);
        jdbc.update("update acct.broker_account set credential_profile_id = ?, trade_mode = 'LIVE', "
                + "live_trading_enabled = true where id = ?", profile, account);
    }

    private static Map<String, Object> row(long id) {
        return jdbc.queryForMap("select risk_file, live_strategies::text as live from acct.broker_account where id = ?", id);
    }

    private static List<Long> chartLineSubscribers(long group) {
        return jdbc.queryForList("select broker_account_id from acct.strategy_subscription where copy_group_id = ? "
                + "and strategy_id = 'chart-line' and enabled order by 1", Long.class, group);
    }

    @Test
    void everyLiveTraderTakesALiveLineAtOneLotAndNothingElseChanges() {
        flyway("72").migrate();
        AccountStore accounts = new AccountStore(dataSource);
        long ownerTenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        accounts.ensureMembership(ownerTenant, owner, "OWNER");
        long signal = accounts.ensureSignalSourceAccount(ownerTenant, owner, "SIGNAL-1", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        long group = accounts.ensureCopyGroup(ownerTenant, "LIVE-SET", signal);
        long memberTenant = accounts.ensureTenant("family-member");
        long member = accounts.ensureUser("kc-member", "member");
        accounts.ensureMembership(memberTenant, member, "OWNER");
        jdbc.update("insert into acct.copy_group_share (copy_group_id, tenant_id, granted_by) values (?, ?, ?)", group,
                memberTenant, owner);
        // a group of the same name in a workspace with no share: V74 subscribes nobody there
        long otherTenant = accounts.ensureTenant("other");
        long otherSignal = accounts.ensureSignalSourceAccount(otherTenant, owner, "SIGNAL-O", 500_000, DAY,
                "config/risk/signal-source.v3.yaml");
        long otherGroup = accounts.ensureCopyGroup(otherTenant, "LIVE-SET", otherSignal);

        // the owner's LIVE account: v23, no LIVE choice of its own (it trades the owner's global list), subscribed already
        long zerodha = accounts.ensureFollowerAccount(ownerTenant, owner, "ZERODHA-1", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, RISK + "v23.yaml", 100);
        live(ownerTenant, zerodha, "kite-owner");
        // a member's LIVE account: v24, its own choice without chart-line, not subscribed; its paper twin
        long member1 = accounts.createFollowerAccount(memberTenant, member, "myzerodha", BrokerType.ZERODHA,
                TradeMode.DRY_RUN, 50_000, EquityMode.FIXED, DAY, RISK + "v24.yaml", 100);
        live(memberTenant, member1, "kite-member");
        jdbc.update("update acct.broker_account set live_strategies = array['ma-cross', 'wall-break-rider'] where id = ?",
                member1);
        long twin = accounts.createFollowerAccount(memberTenant, member, "myzerodha paper", BrokerType.PAPER,
                TradeMode.PAPER, 50_000, EquityMode.FIXED, DAY, RISK + "v24.yaml", 100);
        jdbc.update("update acct.broker_account set paper_of_account_id = ? where id = ?", member1, twin);
        // left alone: a LIVE account on another file, a DRY_RUN account on v23, a PAPER book
        long otherFile = accounts.createFollowerAccount(memberTenant, member, "kotak-v19", BrokerType.ZERODHA,
                TradeMode.DRY_RUN, 200_000, EquityMode.FIXED, DAY, RISK + "v19.yaml", 100);
        live(memberTenant, otherFile, "kite-member-2");
        long dry = accounts.ensureFollowerAccount(ownerTenant, owner, "DRY-1", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, RISK + "v23.yaml", 100);
        FanOut fanOut = new FanOut(dataSource);
        fanOut.subscribe(group, zerodha, List.of(ChartLineStore.STRATEGY, "ma-cross"), 1.0);
        fanOut.subscribe(group, member1, List.of("ma-cross"), 1.0);
        fanOut.subscribe(group, otherFile, List.of("ma-cross"), 1.0);
        jdbc.update("insert into acct.live_strategy_policy (id, strategies, changed_by) values (1, "
                + "array['ma-cross', 'wall-break-rider', 'oi-burst-cross'], 'owner') on conflict (id) do update set "
                + "strategies = excluded.strategies");

        // before V74: no LIVE account would take a LIVE line
        ChartLinePreview before = new ChartLinePreview(dataSource);
        assertThat(before.resolve("LIVE")).noneMatch(t -> "LIVE".equals(t.outcome()));
        Map<String, Object> otherBefore = row(otherFile), dryBefore = row(dry);
        // user 9 Dec 2026: manual needs only the file's LIVE limits, not manual in its list (v23 has none listed)
        assertThat(ManualOrders.liveRefusal(dataSource, accounts.byId(zerodha).orElseThrow(),
                FollowerRisk.load(java.nio.file.Path.of(RISK + "v23.yaml")), DAY)).isNull();

        flyway("74").migrate();

        assertThat(jdbc.queryForObject("select array_to_string(strategies, ',') from acct.live_strategy_policy", String.class))
                .isEqualTo("ma-cross,wall-break-rider,oi-burst-cross,chart-line,manual");
        assertThat(row(zerodha)).containsEntry("risk_file", RISK + "v29.yaml").containsEntry("live", null);
        assertThat(row(member1)).containsEntry("risk_file", RISK + "v30.yaml")
                .containsEntry("live", "{ma-cross,wall-break-rider,chart-line,manual}");
        assertThat(row(otherFile)).isEqualTo(otherBefore);
        assertThat(row(dry)).isEqualTo(dryBefore);
        assertThat(chartLineSubscribers(group)).containsExactly(zerodha, member1, twin);
        assertThat(chartLineSubscribers(otherGroup)).isEmpty();
        assertThat(jdbc.queryForList("select broker_account_id from exec.audit_log where action = 'CHART_LINE_LIVE' "
                + "order by 1", Long.class)).containsExactly(zerodha, member1);
        assertThat(jdbc.queryForObject("select detail->>'riskFileBefore' from exec.audit_log where action = "
                + "'CHART_LINE_LIVE' and broker_account_id = ?", String.class, member1)).isEqualTo(RISK + "v24.yaml");

        // what a LIVE line now does on each subscriber: both LIVE accounts LIVE at 1 lot; the twin on paper
        ChartLinePreview preview = new ChartLinePreview(dataSource);
        Map<Long, ChartLinePreview.Target> live = new java.util.HashMap<>();
        preview.resolve("LIVE").forEach(t -> live.put(t.accountId(), t));
        assertThat(live.get(zerodha).outcome()).isEqualTo("LIVE");
        assertThat(live.get(zerodha).maxLots()).isEqualTo(1);
        assertThat(live.get(member1).outcome()).isEqualTo("LIVE");
        assertThat(live.get(member1).maxLots()).isEqualTo(1);
        assertThat(live.get(twin).outcome()).isEqualTo("PAPER");
        assertThat(live).doesNotContainKeys(otherFile, dry);
        // ZERODHA-1's LIVE strategies are the global list's, as before, with chart-line added
        LiveStrategies strategies = new LiveStrategies(dataSource);
        assertThat(strategies.effective(zerodha, FollowerRisk.load(java.nio.file.Path.of(RISK + "v29.yaml"))))
                .containsExactlyInAnyOrder("chart-line", "ma-cross", "manual", "oi-burst-cross", "wall-break-rider");
        // the manual buy panel's LIVE reason (ManualTradeController) is gone on both LIVE accounts
        for (long id : List.of(zerodha, member1)) {
            com.autotrade.account.BrokerAccount a = accounts.byId(id).orElseThrow();
            assertThat(ManualOrders.liveRefusal(dataSource, a, FollowerRisk.load(java.nio.file.Path.of(a.riskFile())), DAY))
                    .as(a.displayName()).isNull();
        }
        // a PAPER line still reaches the paper books only
        assertThat(preview.resolve("PAPER")).filteredOn(t -> !"NONE".equals(t.outcome()))
                .extracting(ChartLinePreview.Target::accountId).containsExactly(twin);

        // the account takes chart-line off its own LIVE choice: the line is not taken LIVE there
        jdbc.update("update acct.broker_account set live_strategies = array['ma-cross'] where id = ?", member1);
        assertThat(preview.resolve("LIVE")).filteredOn(t -> t.accountId() == member1)
                .extracting(ChartLinePreview.Target::outcome).containsExactly("NONE");
        // ... and manual off it: user 9 Dec 2026, the trader's manual buy is not one of the strategies chosen for LIVE
        assertThat(ManualOrders.liveRefusal(dataSource, accounts.byId(member1).orElseThrow(),
                FollowerRisk.load(java.nio.file.Path.of(RISK + "v30.yaml")), DAY)).isNull();
    }
}
