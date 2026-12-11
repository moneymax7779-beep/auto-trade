package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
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

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.autotrade.execution.FanOut;
import com.autotrade.execution.FollowerRisk;
import com.autotrade.execution.SignalDecision;
import com.autotrade.execution.SignalDecisionStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * The trader's Overview (user 10 Dec 2026): a member sees their own accounts only, LIVE first; each book's money, the
 * day's worst case against the loss limit, today's signals with what became of them (taken against the signal's own
 * result, refused with the reason), the trader's own trades apart from the strategies', and the daily history.
 */
@Testcontainers(disabledWithoutDocker = true)
class TraderOverviewIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final long OBC = 3_000_050_001L, WBR = 3_000_050_002L, HAND = 3_000_050_003L;
    private static final long OBC2 = 3_000_050_004L, WBR2 = 3_000_050_005L, HAND2 = 3_000_050_006L;
    private static final java.time.ZoneId IST = java.time.ZoneId.of("Asia/Kolkata");
    private static final String RISK = "../config/risk/follower-risk.v29.yaml";

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static int seq;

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
        jdbc.update("insert into ref.instrument_snapshot (id, snapshot_date, source, file_sha256, instruments) values "
                + "(902, current_date, 'it', 'it', 6) on conflict do nothing");
        for (long token : List.of(OBC, WBR, HAND, OBC2, WBR2, HAND2)) {
            jdbc.update("insert into ref.instrument (snapshot_id, instrument_key, exchange_token, segment, exchange, type, "
                    + "underlying, trading_symbol, expiry, strike, lot_size, tick_size, freeze_quantity, weekly) values (902, "
                    + "?, ?, 'NSE_FO', 'NSE', 'CE', 'NIFTY', ?, current_date + 2, ?, 65, 0.05, 1755, true) "
                    + "on conflict do nothing", key(token), String.valueOf(token % 100_000), sym(token), strike(token));
        }
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    private static String key(long token) {
        return "NSE_FO|" + token % 100_000;
    }

    private static int strike(long token) {
        return (int) (24_600 + token % 10 * 50);
    }

    /**
     * The fixtures put today's trades up to 40 minutes before now; in the first 45 minutes after IST midnight those land on
     * yesterday (seen 11 Dec 2026 00:11), so the two tests that build them are skipped then, with the reason, not failed.
     */
    private static void todaysFixtureFitsInToday() {
        java.time.LocalTime now = java.time.LocalTime.now(IST);
        org.junit.jupiter.api.Assumptions.assumeTrue(now.isAfter(java.time.LocalTime.of(0, 45)),
                "skipped at " + now + " IST: today's 40-minute fixture would start yesterday; runs from 00:45 IST");
    }

    private static String sym(long token) {
        return "NIFTY " + strike(token) + " CE";
    }

    private static void decide(long group, long session, String strategy, SignalDecision.Action action, long token,
                               double price, int minutesAgo) {
        new SignalDecisionStore(dataSource).insert(new SignalDecision(group, session, LocalDate.now(IST),
                Instant.now().minusSeconds(60L * minutesAgo), strategy, 2, "NIFTY", action, "CE", null, "CONFIRMED", "IT",
                token, key(token), sym(token), 65, price, 9_500, 500_000, 0, group + ":" + session + ":" + (++seq), Map.of()));
        new FanOut(dataSource).fanOut(group, LocalDate.now(IST));
    }

    /** A manual buy's intent (ManualOrders writes its own; here a copy of another intent's batch, as the trader's). */
    private static long handIntent(long like, int n) {
        return copyIntent(like, n, "manual", "ENTER", HAND);
    }

    private static long copyIntent(long like, int n, String strategy, String action, long token) {
        return jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, broker_type, "
                + "execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, symbol, state, "
                + "idempotency_key) select tenant_id, trade_batch_id, broker_account_id, broker_type, 'LIVE', ?, "
                + "priority, underlying, ?, option_side, ?, ?, 'EXECUTED', idempotency_key || ':copy' || ? "
                + "from exec.trade_intent where id = ? returning id", Long.class, strategy, action, token, sym(token), n,
                like);
    }

    private static long lastIntent(long account) {
        return jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? order by id desc limit 1",
                Long.class, account);
    }

    private static long position(long tenant, long account, long intent, String strategy, long token, String status,
                                 double entry, String opened, String closed, Double gross, Double charges) {
        long qty = "CLOSED".equals(status) ? 0 : 65;
        return jdbc.queryForObject("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, "
                + "underlying, option_side, instrument_token, instrument_key, symbol, quantity_open, average_entry, opened_at, "
                + "closed_at, exit_reason, realised_gross, charges, status) values (?, ?, ?, ?, 'NIFTY', 'CE', ?, ?, ?, ?, ?, "
                + "now() - ?::interval, now() - ?::interval, ?, ?, ?, ?) returning id", Long.class, tenant, account, intent,
                strategy, token, key(token), sym(token), qty, entry, opened, closed, closed == null ? null : "EXIT", gross,
                charges, status);
    }

    private static void filled(long tenant, long account, long intent, String role, long filled, Double trigger, String status) {
        jdbc.update("insert into exec.order_execution (tenant_id, trade_intent_id, broker_account_id, broker_type, role, "
                + "client_tag, attempt_no, order_side, order_type, quantity_requested, quantity_filled, trigger_price, status) "
                + "values (?, ?, ?, 'ZERODHA', ?, ?, 1, ?, ?, 65, ?, ?, ?)", tenant, intent, account, role,
                "OV" + intent + role, role.equals("ENTRY") ? "BUY" : "SELL", role.equals("STOP") ? "STOP_LIMIT" : "LIMIT",
                filled, trigger, status);
    }

    private static void tick(long token, double bid) {
        jdbc.update("insert into md.option_tick (manifest_id, session_date, underlying, recv_ts, src_seq, instrument_token, "
                + "symbol, expiry, strike, option_type, ltp, bid_px, bid_qty, bid_orders, ask_px, ask_qty, ask_orders, "
                + "analytics_complete, depth_complete) values (1, current_date, 'NIFTY', now() - interval '20 seconds', 1, ?, "
                + "?, current_date + 2, ?, 'CE', ?, array[?]::float8[], '{650}', '{3}', array[?]::float8[], '{650}', '{3}', "
                + "false, true)", token, sym(token), strike(token), bid + 0.05, bid, bid + 0.05);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aTraderSeesTheirAccountsMoneyRiskSignalsAndHistory() {
        todaysFixtureFitsInToday();
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("family-ov");
        long trader = accounts.ensureUser("ov-trader", "Trader");
        accounts.ensureMembership(tenant, trader, "TRADER");
        long zerodha = accounts.ensureFollowerAccount(tenant, trader, "Z-OV", BrokerType.ZERODHA, TradeMode.PAPER,
                200_000, EquityMode.FIXED, LocalDate.now(IST), RISK, 0);
        long paper = accounts.ensureFollowerAccount(tenant, trader, "A-PAPER-OV", BrokerType.PAPER, TradeMode.PAPER,
                100_000, EquityMode.FIXED, LocalDate.now(IST), RISK, 0);
        jdbc.update("update acct.broker_account set daily_loss_limit = 10000 where id = ?", zerodha);
        // someone else's workspace: never in this trader's Overview
        long other = accounts.ensureTenant("other-ov");
        long stranger = accounts.ensureUser("ov-stranger", "Stranger");
        accounts.ensureMembership(other, stranger, "OWNER");
        accounts.ensureFollowerAccount(other, stranger, "NOT-MINE", BrokerType.PAPER, TradeMode.PAPER, 100_000,
                EquityMode.FIXED, LocalDate.now(IST), RISK, 0);

        long signal = accounts.ensureSignalSourceAccount(tenant, trader, "SIG-OV", 500_000, LocalDate.now(IST),
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "G-OV", signal);
        new FanOut(dataSource).subscribe(group, zerodha, List.of("oi-burst-cross", "wall-break-rider"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 day' where copy_group_id = ?", group);
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values ('SIG-OV', 'PAPER_LIVE', current_date, 'it', "
                + "'live-set', 'sha256:it', '{}'::jsonb, 'it', 'DONE') returning id", Long.class);

        // obc: signal 100 -> 130; taken at 101, sold by hand at 115 (gross 910, charges 50)
        decide(group, session, "oi-burst-cross", SignalDecision.Action.ENTER, OBC, 100, 30);
        long obc = lastIntent(zerodha);
        jdbc.update("update exec.trade_intent set execution_mode = 'LIVE', state = 'EXECUTED' where id = ?", obc);
        position(tenant, zerodha, obc, "oi-burst-cross", OBC, "CLOSED", 101, "29 minutes", "20 minutes", 910.0, 50.0);
        filled(tenant, zerodha, obc, "ENTRY", 65, null, "FILLED");
        decide(group, session, "oi-burst-cross", SignalDecision.Action.EXIT, OBC, 130, 10);
        // wbr: refused by the daily loss limit
        decide(group, session, "wall-break-rider", SignalDecision.Action.ENTER, WBR, 80, 25);
        long wbr = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? and strategy_id = "
                + "'wall-break-rider' and action = 'ENTER'", Long.class, zerodha);
        jdbc.update("update exec.trade_intent set execution_mode = 'LIVE', state = 'REJECTED', reject_code = 'DAILY_LOSS', "
                + "reject_reason = 'daily loss limit 10000 reached' where id = ?", wbr);
        decide(group, session, "wall-break-rider", SignalDecision.Action.EXIT, WBR, 70, 5);
        // the trader's own buy: closed at a loss, and one open with a working broker stop
        long hand = handIntent(obc, 1);
        position(tenant, zerodha, hand, "manual", HAND, "CLOSED", 100, "15 minutes", "12 minutes", -450.0, 50.0);
        filled(tenant, zerodha, hand, "ENTRY", 65, null, "FILLED");
        long hand2 = handIntent(obc, 2);
        position(tenant, zerodha, hand2, "manual", HAND, "OPEN", 100, "8 minutes", null, null, null);
        filled(tenant, zerodha, hand2, "ENTRY", 65, null, "FILLED");
        filled(tenant, zerodha, hand2, "STOP", 0, 75.0, "OPEN");
        tick(HAND, 110);
        // three days ago: one LIVE trade for the history
        position(tenant, zerodha, obc, "oi-burst-cross", OBC, "CLOSED", 100, "3 days 01:00:00", "3 days", 1300.0, 60.0);
        jdbc.update("insert into exec.broker_funds_reading (broker_account_id, available, read_at) values (?, 123456, now())",
                zerodha);

        jdbc.update("update acct.broker_account set trade_mode = 'LIVE' where id = ?", zerodha);   // after the fan-outs
        TraderOverviewController api = new TraderOverviewController(new Access(dataSource), dataSource,
                new LiveBookController(new Access(dataSource), dataSource));
        Map<String, Object> view = api.overview("ov-trader", 30);
        List<Map<String, Object>> list = (List<Map<String, Object>>) view.get("accounts");
        assertThat(list).extracting(a -> a.get("name")).as("LIVE first, never another workspace's")
                .containsExactly("Z-OV", "A-PAPER-OV");

        Map<String, Object> z = list.getFirst();
        assertThat(z).containsEntry("mode", "LIVE").containsEntry("broker", "ZERODHA").containsEntry("capital", 200_000.0)
                .containsEntry("lossLimit", 10_000.0).containsEntry("lossLimitFrom", "account").containsEntry("canExit", true);
        assertThat((Map<String, Object>) z.get("funds")).containsEntry("available", 123_456.0);
        List<Map<String, Object>> books = (List<Map<String, Object>>) z.get("books");
        assertThat(books).extracting(b -> b.get("mode")).as("no PAPER entries: the LIVE book only").containsExactly("LIVE");
        Map<String, Object> live = books.getFirst();
        assertThat((List<Map<String, Object>>) live.get("closed")).as("today's only, not three days ago").hasSize(2);
        assertThat(live).containsEntry("botNet", 860.0).containsEntry("handNet", -500.0);
        assertThat((List<Map<String, Object>>) live.get("open")).singleElement()
                .satisfies(p -> assertThat(p).containsEntry("pnl", 650.0).containsEntry("stop", 75.0));

        // the day: realised 860 - 500 = 360; open +650; at the stop the open one loses (75 - 100) x 65 = -1,625
        Map<String, Object> today = (Map<String, Object>) z.get("today");
        assertThat(today).containsEntry("realised", 360.0).containsEntry("open", 650.0).containsEntry("net", 1010.0)
                .containsEntry("worstCase", -1265.0).containsEntry("room", 8735.0).containsEntry("unprotected", 0);

        List<Map<String, Object>> signals = (List<Map<String, Object>>) z.get("signals");
        assertThat(signals).as("strategy entries only, not the trader's own buys").hasSize(2);
        assertThat(signals.get(0)).containsEntry("strategy", "oi-burst-cross").containsEntry("outcome", "TAKEN")
                .containsEntry("signalEntry", 100.0).containsEntry("signalExit", 130.0).containsEntry("signalPerLot", 1950.0)
                .containsEntry("yourNet", 860.0).containsEntry("signalAtYourSize", 1950.0)
                .containsEntry("difference", -1040.0);                           // gross 910 against the signal's 1,950
        assertThat(signals.get(1)).containsEntry("strategy", "wall-break-rider").containsEntry("outcome", "REFUSED")
                .containsEntry("code", "DAILY_LOSS").containsEntry("reason", "daily loss limit 10000 reached")
                .containsEntry("signalPerLot", -650.0);                           // the refusal saved a loser

        List<Map<String, Object>> history = (List<Map<String, Object>>) z.get("history");
        assertThat(history).hasSize(2);
        assertThat(history.getFirst()).containsEntry("live", 1240.0).containsEntry("liveTrades", 1);
        assertThat(history.getLast()).containsEntry("day", LocalDate.now(IST).toString()).containsEntry("live", 360.0)
                .containsEntry("liveTrades", 2);

        Map<String, Object> p = list.get(1);
        double pct = FollowerRisk.load(Path.of(RISK)).limits().dailyLossPct();
        assertThat(p).containsEntry("mode", "PAPER").containsEntry("lossLimit", Math.round(100_000 * pct) / 100.0)
                .doesNotContainKey("funds");
        assertThat((String) p.get("lossLimitFrom")).endsWith("% of capital");
        assertThat((List<Map<String, Object>>) p.get("books")).extracting(b -> b.get("mode")).containsExactly("PAPER");

        // the stranger sees only their own
        List<Map<String, Object>> theirs = (List<Map<String, Object>>) api.overview("ov-stranger", 30).get("accounts");
        assertThat(theirs).extracting(a -> a.get("name")).containsExactly("NOT-MINE");

        // review 11 Dec 2026: the light read the owner's Overview polls for the loss limits: the same numbers, own accounts only
        List<Map<String, Object>> limits = api.limits("ov-trader");
        assertThat(limits).extracting(a -> a.get("id")).as("the trading accounts, not the signal source")
                .containsExactlyInAnyOrder(zerodha, paper);
        assertThat(limits).filteredOn(a -> a.get("id").equals(zerodha)).singleElement().satisfies(a -> assertThat(a)
                .containsEntry("lossLimit", 10_000.0).containsEntry("lossLimitFrom", "account"));
        assertThat(limits).filteredOn(a -> a.get("id").equals(paper)).singleElement().satisfies(a -> assertThat(a)
                .containsEntry("lossLimit", Math.round(100_000 * pct) / 100.0));
        assertThat(api.limits("ov-stranger")).extracting(a -> a.get("id")).doesNotContain(zerodha, paper);
    }

    /**
     * Review 10 Dec 2026: a gapped stop counts at the bid, not its trigger; a position with adds shows no difference; an
     * order held for reconciliation is UNKNOWN, not "not taken"; a PAPER entry on a LIVE account is its own book whose
     * exit buttons are off; a DAILY_SWITCH workspace's own limit is shown; the platform admin (SUPPORT) sees the
     * workspace's name on each card and gives a reason for an exit.
     */
    @Test
    @SuppressWarnings("unchecked")
    void gappedStopsAddsUnknownOrdersPaperBooksAndTheWorkspaceLimit() {
        todaysFixtureFitsInToday();
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("family-two-ov");
        long trader = accounts.ensureUser("ov-trader-2", "Trader two");
        accounts.ensureMembership(tenant, trader, "OWNER");
        long admin = accounts.ensureUser("ov-admin", "Admin");
        accounts.ensureMembership(accounts.ensureTenant("admin-ov"), admin, "OWNER");
        accounts.ensureMembership(tenant, admin, "SUPPORT");
        long z = accounts.ensureFollowerAccount(tenant, trader, "Z2-OV", BrokerType.ZERODHA, TradeMode.PAPER,
                300_000, EquityMode.FIXED, LocalDate.now(IST), RISK, 0);
        long signal = accounts.ensureSignalSourceAccount(tenant, trader, "SIG2-OV", 500_000, LocalDate.now(IST),
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "G2-OV", signal);
        new FanOut(dataSource).subscribe(group, z, List.of("oi-burst-cross", "wall-break-rider"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 day' where copy_group_id = ?", group);
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values ('SIG2-OV', 'PAPER_LIVE', current_date, 'it', "
                + "'live-set', 'sha256:it', '{}'::jsonb, 'it', 'DONE') returning id", Long.class);

        // obc: signal 100 -> 120 (an exit decision at 0 before it is no price); taken 65 at 100, added 65: 130 sold
        decide(group, session, "oi-burst-cross", SignalDecision.Action.ENTER, OBC2, 100, 40);
        long obc = lastIntent(z);
        jdbc.update("update exec.trade_intent set execution_mode = 'LIVE', state = 'EXECUTED' where id = ?", obc);
        filled(tenant, z, obc, "ENTRY", 65, null, "FILLED");
        long add = copyIntent(obc, 1, "oi-burst-cross", "ADD", OBC2);
        jdbc.update("update exec.trade_intent set created_at = now() - interval '35 minutes' where id = ?", add);
        filled(tenant, z, add, "ENTRY", 65, null, "FILLED");
        position(tenant, z, obc, "oi-burst-cross", OBC2, "CLOSED", 100, "39 minutes", "20 minutes", 1950.0, 100.0);
        decide(group, session, "oi-burst-cross", SignalDecision.Action.EXIT, OBC2, 0, 30);
        decide(group, session, "oi-burst-cross", SignalDecision.Action.EXIT, OBC2, 120, 20);
        // wbr: the order's fate unknown (held for reconciliation)
        decide(group, session, "wall-break-rider", SignalDecision.Action.ENTER, WBR2, 80, 25);
        long wbr = jdbc.queryForObject("select id from exec.trade_intent where broker_account_id = ? and strategy_id = "
                + "'wall-break-rider' and action = 'ENTER'", Long.class, z);
        jdbc.update("update exec.trade_intent set execution_mode = 'LIVE', state = 'RECONCILIATION_REQUIRED', "
                + "reject_reason = 'broker answer lost' where id = ?", wbr);
        // a LIVE position whose stop-limit gapped: trigger 90, bid 60
        long hand = copyIntent(obc, 2, "manual", "ENTER", HAND2);
        position(tenant, z, hand, "manual", HAND2, "OPEN", 100, "10 minutes", null, null, null);
        filled(tenant, z, hand, "ENTRY", 65, null, "FILLED");
        filled(tenant, z, hand, "STOP", 0, 90.0, "OPEN");
        tick(HAND2, 60);
        // a PAPER entry on this account (a strategy's PAPER override): no broker stop
        decide(group, session, "wall-break-rider", SignalDecision.Action.ENTER, WBR2, 50, 6);
        long paperEntry = lastIntent(z);
        jdbc.update("update exec.trade_intent set execution_mode = 'PAPER', state = 'EXECUTED' where id = ?", paperEntry);
        position(tenant, z, paperEntry, "wall-break-rider", WBR2, "OPEN", 50, "5 minutes", null, null, null);
        tick(WBR2, 55);
        jdbc.update("update acct.broker_account set trade_mode = 'LIVE' where id = ?", z);   // after the fan-outs
        jdbc.update("update acct.tenant set trading_control = 'DAILY_SWITCH', daily_loss_limit = 5000 where id = ?", tenant);

        TraderOverviewController api = new TraderOverviewController(new Access(dataSource), dataSource,
                new LiveBookController(new Access(dataSource), dataSource));
        Map<String, Object> view = api.overview("ov-trader-2", 30);
        Map<String, Object> a = ((List<Map<String, Object>>) view.get("accounts")).getFirst();
        assertThat(a).containsEntry("name", "Z2-OV").doesNotContainKey("workspace").containsEntry("reasonRequired", false);

        List<Map<String, Object>> books = (List<Map<String, Object>>) a.get("books");
        assertThat(books).extracting(b -> b.get("mode")).containsExactly("LIVE", "PAPER");
        Map<String, Object> live = books.get(0), paper = books.get(1);
        assertThat((List<Map<String, Object>>) live.get("open")).singleElement().satisfies(p -> assertThat(p)
                .containsEntry("pnl", -2600.0).containsEntry("atStop", -2600.0)      // the bid, not the 90 trigger
                .containsEntry("exitable", true));
        assertThat(live).containsEntry("realised", 1850.0).containsEntry("worstCase", -750.0);
        assertThat((List<Map<String, Object>>) paper.get("open")).singleElement().satisfies(p -> assertThat(p)
                .containsEntry("pnl", 325.0).containsEntry("atStop", -3250.0)         // no broker stop: the premium
                .containsEntry("exitable", false));                                  // the account routes LIVE now
        assertThat(paper).containsEntry("worstCase", -3250.0);

        // the account's day as its turn counts it: every mode
        assertThat((Map<String, Object>) a.get("today")).containsEntry("realised", 1850.0).containsEntry("open", -2275.0)
                .containsEntry("worstCase", -4000.0).containsEntry("unprotected", 1);

        List<Map<String, Object>> signals = (List<Map<String, Object>>) a.get("signals");
        assertThat(signals).hasSize(3);
        assertThat(signals.get(0)).containsEntry("outcome", "TAKEN").containsEntry("signalExit", 120.0)
                .containsEntry("quantity", 65L).containsEntry("signalAtYourSize", 1300.0).containsEntry("adds", true)
                .doesNotContainKey("difference");                                    // 130 sold against 65 entered
        assertThat(signals.get(1)).containsEntry("outcome", "UNKNOWN").containsEntry("reason", "broker answer lost");
        assertThat(signals.get(2)).containsEntry("outcome", "TAKEN").containsEntry("mode", "PAPER").containsEntry("open", true)
                .containsEntry("yourOpen", 325.0).containsEntry("signalExit", null);    // the signal still holds

        // the workspace's own LIVE limit: closed LIVE 1,850, open LIVE -2,600 (the PAPER one never counts)
        assertThat((List<Map<String, Object>>) view.get("workspaces")).singleElement().satisfies(w -> assertThat(w)
                .containsEntry("lossLimit", 5000.0).containsEntry("liveDay", -750.0).containsEntry("worstCase", -750.0)
                .containsEntry("room", 4250.0));

        // the platform admin: the workspace named on the card, a reason with each exit
        List<Map<String, Object>> theirs = (List<Map<String, Object>>) api.overview("ov-admin", 30).get("accounts");
        assertThat(theirs).singleElement().satisfies(c -> assertThat(c).containsEntry("workspace", "family-two-ov")
                .containsEntry("reasonRequired", true).containsEntry("canExit", true));
    }

    /** V83: the Overview's reads have their indexes (position by entry intent, by account and close; intents by account). */
    @Test
    void theOverviewsIndexesExist() {
        assertThat(jdbc.queryForList("select indexname from pg_indexes where schemaname = 'exec' and indexname in "
                + "('position_entry_intent', 'position_account_closed', 'trade_intent_account_created')", String.class))
                .containsExactlyInAnyOrder("position_entry_intent", "position_account_closed", "trade_intent_account_created");
    }

    /**
     * V83 in use: with 20,000 closed positions over 200 days, today's closed trades of one account are read through
     * position_account_closed (the Overview filters on closed_at itself, not on a date computed from it).
     */
    @Test
    void todaysClosedTradesAreReadThroughTheIndex() {
        AccountStore accounts = new AccountStore(dataSource);
        long tenant = accounts.ensureTenant("plan-ov");
        long user = accounts.ensureUser("ov-plan", "Plan");
        accounts.ensureMembership(tenant, user, "OWNER");
        long account = accounts.ensureFollowerAccount(tenant, user, "PLAN-OV", BrokerType.PAPER, TradeMode.PAPER, 100_000,
                EquityMode.FIXED, LocalDate.now(IST), RISK, 0);
        long signal = accounts.ensureSignalSourceAccount(tenant, user, "SIG-PLAN", 500_000, LocalDate.now(IST),
                "config/risk/signal-source.v2.yaml");
        long group = accounts.ensureCopyGroup(tenant, "G-PLAN", signal);
        new FanOut(dataSource).subscribe(group, account, List.of("oi-burst-cross"), 1.0);
        jdbc.update("update acct.strategy_subscription set enabled_at = now() - interval '1 day' where copy_group_id = ?", group);
        long session = jdbc.queryForObject("insert into trade.session (account, mode, session_date, feed, strategy_id, "
                + "strategy_hash, configs, code_version, status) values ('SIG-PLAN', 'PAPER_LIVE', current_date, 'it', "
                + "'live-set', 'sha256:it', '{}'::jsonb, 'it', 'DONE') returning id", Long.class);
        decide(group, session, "oi-burst-cross", SignalDecision.Action.ENTER, OBC, 100, 50);
        long intent = lastIntent(account);
        jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, underlying, "
                + "option_side, instrument_token, instrument_key, symbol, quantity_open, average_entry, opened_at, closed_at, "
                + "exit_reason, realised_gross, charges, status) select ?, ?, ?, 'oi-burst-cross', 'NIFTY', 'CE', ?, ?, ?, 0, "
                + "100, now() - make_interval(mins => g * 15) - interval '5 minutes', now() - make_interval(mins => g * 15), "
                + "'EXIT', 10, 1, 'CLOSED' from generate_series(1, 20000) g", tenant, account, intent, OBC, key(OBC), sym(OBC));
        jdbc.execute("analyze exec.position");
        java.time.Instant start = LocalDate.now(IST).atStartOfDay(IST).toInstant();
        String plan = String.join("\n", jdbc.queryForList("explain select coalesce(sum(realised_gross - charges), 0) "
                + "from exec.position where broker_account_id = " + account + " and status = 'CLOSED' and closed_at >= '"
                + start + "'::timestamptz and closed_at < '" + start.plusSeconds(86_400) + "'::timestamptz", String.class));
        assertThat(plan).contains("position_account_closed");
    }
}
