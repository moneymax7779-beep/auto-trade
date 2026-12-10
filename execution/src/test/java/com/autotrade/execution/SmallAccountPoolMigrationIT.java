package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;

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
 * V77 (user 9 Dec 2026: "budget below 1 lac rupees should use the full capital and trade, honoring the stop loss limit,
 * which ever strategy triggers first open that position"): the accounts of 9 Dec are made on V76, then V77 runs. The
 * real accounts of Rs 1 L or less on v29-v31 (Ravali's Kotak on v29, myzerodha on v30) and myzerodha's paper twin (v24)
 * move to v32, audited; ZERODHA-1 (Rs 5 L), the PAPER-1 book, a disabled account and one on another file stay. Then
 * V78 ("which ever having the capital 1 lac or less should use the same"): every real account of Rs 1 L or less on an
 * older follower-risk file (My Upstox on v9, a disabled one, one on v19) and its twin move too; a removed account, a
 * later file, the paper books and the signal source stay.
 */
@Testcontainers(disabledWithoutDocker = true)
class SmallAccountPoolMigrationIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 9);
    private static final String RISK = "config/risk/follower-risk.";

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

    private static String file(long id) {
        return jdbc.queryForObject("select risk_file from acct.broker_account where id = ?", String.class, id);
    }

    @Test
    void realAccountsOfOneLakhOrLessAndTheirTwinsMoveToV32AndNothingElse() {
        flyway("76").migrate();
        AccountStore accounts = new AccountStore(dataSource);
        long ownerTenant = accounts.ensureTenant("owner");
        long owner = accounts.ensureUser("kc-owner", "owner");
        long memberTenant = accounts.ensureTenant("member");
        long member = accounts.ensureUser("kc-member", "member");
        long zerodha1 = accounts.ensureFollowerAccount(ownerTenant, owner, "ZERODHA-1", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                500_000, EquityMode.FIXED, DAY, RISK + "v29.yaml", 100);
        long paper1 = accounts.ensureFollowerAccount(ownerTenant, owner, "PAPER-1", BrokerType.PAPER, TradeMode.PAPER,
                80_000, EquityMode.FIXED, DAY, RISK + "v29.yaml", 100);
        long ravali = accounts.createFollowerAccount(memberTenant, member, "Ravali Kotak", BrokerType.KOTAK_NEO, TradeMode.DRY_RUN,
                35_000, EquityMode.FIXED, DAY, RISK + "v29.yaml", 100);
        long myzerodha = accounts.createFollowerAccount(memberTenant, member, "myzerodha", BrokerType.ZERODHA,
                TradeMode.DRY_RUN, 54_000, EquityMode.FIXED, DAY, RISK + "v30.yaml", 100);
        long twin = accounts.createFollowerAccount(memberTenant, member, "myzerodha paper", BrokerType.PAPER,
                TradeMode.PAPER, 54_000, EquityMode.FIXED, DAY, RISK + "v24.yaml", 100);
        jdbc.update("update acct.broker_account set paper_of_account_id = ? where id = ?", myzerodha, twin);
        long disabled = accounts.createFollowerAccount(memberTenant, member, "old kite", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                40_000, EquityMode.FIXED, DAY, RISK + "v31.yaml", 100);
        jdbc.update("update acct.broker_account set enabled = false where id = ?", disabled);
        long otherFile = accounts.createFollowerAccount(memberTenant, member, "kotak-v19", BrokerType.KOTAK_NEO, TradeMode.DRY_RUN,
                50_000, EquityMode.FIXED, DAY, RISK + "v19.yaml", 100);

        // (real broker accounts stay DRY_RUN here: V77 moves them by size and file, whatever their mode)
        flyway("77").migrate();

        assertThat(file(ravali)).isEqualTo(RISK + "v32.yaml");
        assertThat(file(myzerodha)).isEqualTo(RISK + "v32.yaml");
        assertThat(file(twin)).as("the twin sizes a PAPER day as the LIVE day would").isEqualTo(RISK + "v32.yaml");
        assertThat(file(zerodha1)).as("over Rs 1 L").isEqualTo(RISK + "v29.yaml");
        assertThat(file(paper1)).as("a paper book (frozen)").isEqualTo(RISK + "v29.yaml");
        assertThat(file(disabled)).isEqualTo(RISK + "v31.yaml");
        assertThat(file(otherFile)).isEqualTo(RISK + "v19.yaml");
        assertThat(jdbc.queryForList("select broker_account_id from exec.audit_log where actor = 'migration V77' and "
                + "action = 'SMALL_ACCOUNT_POOL' order by 1", Long.class)).containsExactly(ravali, myzerodha, twin);
        assertThat(jdbc.queryForObject("select detail->>'riskFileBefore' from exec.audit_log where actor = 'migration V77' "
                + "and broker_account_id = ?", String.class, twin)).isEqualTo(RISK + "v24.yaml");

        // V78 (user 9 Dec 2026: "move My Upstox to v32 too, which ever having the capital 1 lac or less should use the
        // same"): every real account of Rs 1 L or less on an older follower-risk file, enabled or not, and its twin
        long upstox = accounts.createFollowerAccount(memberTenant, member, "My Upstox", BrokerType.UPSTOX, TradeMode.PAPER,
                50_000, EquityMode.FIXED, DAY, RISK + "v9.yaml", 0);
        long upstoxTwin = accounts.ensurePaperTwin(upstox);
        long tiny = accounts.createFollowerAccount(memberTenant, member, "venkat", BrokerType.ZERODHA, TradeMode.PAPER,
                10_000, EquityMode.FIXED, DAY, "../" + RISK + "v3.yaml", 0);
        long removed = accounts.createFollowerAccount(memberTenant, member, "removed", BrokerType.UPSTOX, TradeMode.PAPER,
                35_000, EquityMode.FIXED, DAY, RISK + "v19.yaml", 0);
        jdbc.update("update acct.broker_account set account_role = 'DISABLED', enabled = false where id = ?", removed);
        long later = accounts.createFollowerAccount(memberTenant, member, "later", BrokerType.ZERODHA, TradeMode.DRY_RUN,
                60_000, EquityMode.FIXED, DAY, RISK + "v33.yaml", 100);
        long research = accounts.createFollowerAccount(ownerTenant, owner, "PAPER-40", BrokerType.PAPER, TradeMode.PAPER,
                100_000, EquityMode.FIXED, DAY, RISK + "v11.yaml", 40);
        long signal = accounts.ensureSignalSourceAccount(ownerTenant, owner, "SIGNAL-1", 50_000, DAY,
                "config/risk/signal-source.v2.yaml");

        flyway("78").migrate();

        assertThat(file(upstox)).isEqualTo(RISK + "v32.yaml");
        assertThat(file(upstoxTwin)).isEqualTo(RISK + "v32.yaml");
        assertThat(file(tiny)).as("same folder").isEqualTo("../" + RISK + "v32.yaml");
        assertThat(file(disabled)).as("disabled, still Rs 1 L or less").isEqualTo(RISK + "v32.yaml");
        assertThat(file(otherFile)).as("any older follower-risk file").isEqualTo(RISK + "v32.yaml");
        assertThat(file(zerodha1)).isEqualTo(RISK + "v29.yaml");
        assertThat(file(paper1)).isEqualTo(RISK + "v29.yaml");
        assertThat(file(removed)).as("a removed account").isEqualTo(RISK + "v19.yaml");
        assertThat(file(later)).as("a later file").isEqualTo(RISK + "v33.yaml");
        assertThat(file(research)).as("a paper book").isEqualTo(RISK + "v11.yaml");
        assertThat(file(signal)).isEqualTo("config/risk/signal-source.v2.yaml");
        assertThat(jdbc.queryForList("select broker_account_id from exec.audit_log where actor = 'migration V78' and "
                + "action = 'SMALL_ACCOUNT_POOL' order by 1", Long.class))
                .containsExactlyInAnyOrder(disabled, otherFile, upstox, upstoxTwin, tiny);
        assertThat(jdbc.queryForObject("select detail->>'riskFileBefore' from exec.audit_log where actor = 'migration V78' "
                + "and broker_account_id = ?", String.class, upstoxTwin)).isEqualTo(RISK + "v9.yaml");
    }
}
