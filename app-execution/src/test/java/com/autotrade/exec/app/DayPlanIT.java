package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import com.autotrade.account.AccountStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

/**
 * Trader day link (plan docs/plans/2026-11-30-trader-day-link-plan.md): today's plan within the platform admin's ceilings
 * and the account's LIVE-choosable strategies, tighter only after 09:15, a member's LIVE switch only with today's plan and,
 * from a Telegram link session, only after a broker login made in it; the link itself (private chat only, a hash only,
 * revoked on request).
 */
@Testcontainers(disabledWithoutDocker = true)
class DayPlanIT {

    private static final DockerImageName TIMESCALE =
            DockerImageName.parse("timescale/timescaledb:2.30.1-pg17").asCompatibleSubstituteFor("postgres");
    private static final String V7 = "../config/risk/follower-risk.v7.yaml";
    private static final String EXCHANGE = "../config/exchange/nse-bse-sessions.v3.yaml";
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    private static PostgreSQLContainer postgres;
    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static Access access;
    private static MembersController members;
    private static AccountAdminController admin;
    private static WorkspaceController workspaces;
    private static DayLinks links;
    private static TradingDays tradingDays;
    private static TransactionTemplate tx;
    private static final List<String> sent = new ArrayList<>();

    /** Telegram that records what it would send (never a network call). */
    private static final class Captured extends TelegramNotifier {
        Captured(DataSource ds) {
            super(new KiteLoginProperties(null, null, null, null, null, "/nonexistent/bot.env"), ds);
        }

        @Override
        boolean sendToUser(long appUserId, String text, boolean alsoPush) {
            sent.add(appUserId + ":" + alsoPush + ":" + text);
            return true;
        }

        @Override
        boolean sendToUser(long appUserId, String text) {
            return sendToUser(appUserId, text, true);
        }
    }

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
        AccountStore accounts = new AccountStore(dataSource);
        long ownerTenant = accounts.ensureTenant("owner");
        long satya = accounts.ensureUser("satya", "satya");
        accounts.ensureMembership(ownerTenant, satya, "ADMIN");
        long signal = accounts.ensureSignalSourceAccount(ownerTenant, satya, "SIGNAL-1", 500_000, LocalDate.of(2026, 11, 1),
                "../config/risk/signal-source.v2.yaml");
        accounts.ensureCopyGroup(ownerTenant, "LIVE-SET", signal);

        access = new Access(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        ExecutionProperties properties = new ExecutionProperties(null, "*", 1000, null, 0, "it", null);
        TelegramNotifier telegram = new Captured(dataSource);
        members = new MembersController(access, dataSource, tx, new KeycloakAdmin(new KeycloakAdminProperties(null, null,
                null, null)), telegram);
        admin = new AccountAdminController(access, dataSource, tx, properties, TestBrokers.live(dataSource));
        workspaces = new WorkspaceController(access, dataSource, tx, telegram, TestBrokers.live(dataSource));
        tradingDays = new TradingDays(EXCHANGE);
        links = new DayLinks(dataSource, telegram, tradingDays, new KiteLoginProperties(null, null, "https://app.example",
                null, null, "/nonexistent/bot.env"));
    }

    @AfterAll
    static void stop() {
        dataSource.close();
        postgres.stop();
    }

    @AfterEach
    void noRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static DayPlanController at(String istDateTime) {
        Clock clock = Clock.fixed(ZonedDateTime.of(java.time.LocalDateTime.parse(istDateTime), IST).toInstant(), IST);
        return new DayPlanController(access, dataSource, admin, links, tradingDays, tx, clock);
    }

    private static DayPlanController now() {
        return new DayPlanController(access, dataSource, admin, links, tradingDays, tx, Clock.systemUTC());
    }

    private static int code(Runnable call) {
        try {
            call.run();
            return 200;
        } catch (ResponseStatusException e) {
            return e.getStatusCode().value();
        }
    }

    private static String reason(Runnable call) {
        try {
            call.run();
            return "";
        } catch (ResponseStatusException e) {
            return String.valueOf(e.getReason());
        }
    }

    private static long member(String username, String role) {
        return (Long) members.add("satya", new MembersController.NewMember(username, null, role, null, "SPOUSE", null, null))
                .get("tenantId");
    }

    private static long account(String who, long tenant, String name, String clientId) {
        long id = ((Number) admin.create(who, new AccountAdminController.NewAccount(name, "ZERODHA", null, clientId, null,
                300_000.0, "FIXED", null, null, List.of("ma-cross"), true, tenant)).get("id")).longValue();
        jdbc.update("update acct.broker_account set risk_file = ? where id = ?", V7, id);
        return id;
    }

    private static DayPlanController.DayPlan plan(double capital, double loss, List<String> live, List<String> paper) {
        return new DayPlanController.DayPlan(capital, loss, live, paper);
    }

    /** A request that came through a day-link session ({@link SignedUserFilter} sets the attribute). */
    private static void viaLink(long linkId) {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setAttribute(Access.LINK_ATTRIBUTE, Long.toString(linkId));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(r));
    }

    private static long usedLink(long appUserId) {
        return jdbc.queryForObject("insert into acct.day_link (token_hash, app_user_id, chat_id, expires_at, used_at, "
                + "session_ends_at) values (md5(random()::text), ?, '123', now() + interval '15 minutes', now(), now() + "
                + "interval '2 hours') returning id", Long.class, appUserId);
    }

    /** The member's grant to the platform admin (SUPPORT acts only with it). */
    private static void grant(long tenant, String member) {
        jdbc.update("insert into acct.support_grant (tenant_id, granted_to, granted_by, reason, expires_at) values (?, ?, ?, "
                + "'it', now() + interval '1 day')", tenant, userId("satya"), userId(member));
    }

    private static long userId(String subject) {
        return jdbc.queryForObject("select id from acct.app_user where external_subject = ?", Long.class, subject);
    }

    @Test
    void aPlanStaysWithinTheCeilingsAndTheChoosableStrategiesAndTheBrokersFundsAndOnlyTightensLiveAfterTheOpen() {
        assertThat(tradingDays.isTradingDay(LocalDate.of(2026, 12, 1))).isTrue();
        long ravi = member("ravi", "OWNER");
        long acc = account("ravi", ravi, "Kite", "RV1234");
        AccountStore accounts = new AccountStore(dataSource);
        accounts.ensureMembership(ravi, accounts.ensureUser("ravi-trader", "t"), "TRADER");
        accounts.ensureMembership(ravi, accounts.ensureUser("ravi-viewer", "v"), "VIEWER");
        DayPlanController early = at("2026-12-01T08:45:00");

        Map<String, Object> day = early.day("ravi");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows = (List<Map<String, Object>>) day.get("accounts");
        assertThat(rows).singleElement().satisfies(r -> {
            assertThat(r).containsEntry("id", acc).containsEntry("plan", null).containsEntry("canEdit", true)
                    .containsEntry("login", "/api/execution/accounts/" + acc + "/kite/login");
            assertThat((List<Object>) r.get("liveChoosable")).contains("ma-cross", "early-confirm-runner");
        });
        assertThat(day).containsEntry("marketOpen", false).containsEntry("viaLink", false);

        // the platform admin's ceilings; nobody else sets them
        assertThat(code(() -> early.ceilings("ravi", acc, new DayPlanController.Ceilings(200_000.0, 20_000.0))))
                .isEqualTo(403);
        early.ceilings("satya", acc, new DayPlanController.Ceilings(200_000.0, 20_000.0));
        assertThat(reason(() -> early.ceilings("satya", acc, new DayPlanController.Ceilings(100_000.0, 150_000.0))))
                .contains("at most the capital ceiling");
        // the Accounts page's settings keep to the same ceilings (review 30 Nov 2026: they went around the plan)
        assertThat(reason(() -> admin.settings("ravi", acc, new AccountAdminController.Settings(250_000.0, null, null, null,
                null, null, null, null)))).contains("at most Rs 200,000");
        assertThat(reason(() -> admin.settings("ravi", acc, new AccountAdminController.Settings(null, null, null, true,
                null, null, null, null)))).contains("stays in rupees");
        assertThat(reason(() -> early.setPlan("ravi", acc, plan(250_000, 10_000, List.of(), List.of()))))
                .contains("at most Rs 200,000");
        assertThat(reason(() -> early.setPlan("ravi", acc, plan(150_000, 25_000, List.of(), List.of()))))
                .contains("at most Rs 20,000");
        assertThat(reason(() -> early.setPlan("ravi", acc, plan(150_000, 160_000, List.of(), List.of()))))
                .contains("at most the capital");
        assertThat(reason(() -> early.setPlan("ravi", acc, plan(150_000, 10_000, List.of("wall-break-rider"), List.of()))))
                .contains("not LIVE-choosable");
        assertThat(code(() -> early.setPlan("ravi-viewer", acc, plan(100_000, 10_000, List.of(), List.of()))))
                .as("a VIEWER only reads").isEqualTo(403);

        // a TRADER sets the plan (the account settings stay the OWNER's)
        early.setPlan("ravi-trader", acc, plan(150_000, 15_000, List.of("ma-cross"), List.of("early-confirm-runner")));
        Map<String, Object> a = jdbc.queryForMap("select allocated_capital, daily_loss_limit from acct.broker_account "
                + "where id = ?", acc);
        assertThat(((Number) a.get("allocated_capital")).doubleValue()).isEqualTo(150_000);
        assertThat(((Number) a.get("daily_loss_limit")).doubleValue()).isEqualTo(15_000);
        assertThat(jdbc.queryForList("select strategy_id from acct.strategy_subscription where broker_account_id = ? "
                + "and enabled order by 1", String.class, acc)).containsExactly("early-confirm-runner", "ma-cross");
        assertThat(new com.autotrade.execution.LiveStrategies(dataSource).chosen(acc)).containsExactly("ma-cross");
        long twin = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, acc);
        assertThat(((Number) jdbc.queryForObject("select allocated_capital from acct.broker_account where id = ?",
                Number.class, twin)).doubleValue()).as("the paper twin follows").isEqualTo(150_000);
        assertThat(jdbc.queryForObject("select count(*) from exec.audit_log where broker_account_id = ? and action = "
                + "'DAY_PLAN'", Long.class, acc)).isOne();

        // user 9 Dec 2026: from 09:15 capital and loss limit still change, a raise only up to the broker's funds;
        // LIVE strategies and indices stay tighten-only, except for the platform admin
        DayPlanController open = at("2026-12-01T10:00:00");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> openRows = (List<Map<String, Object>>) open.day("ravi").get("accounts");
        assertThat(openRows).singleElement().satisfies(r -> assertThat(r).as("LIVE / index only")
                .containsEntry("tightenOnly", true));
        open.setPlan("ravi", acc, plan(160_000, 16_000, List.of("ma-cross"), List.of()));
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).capital())
                .as("a raise with no funds reading from today").isEqualTo(160_000);
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).dailyLossLimit()).isEqualTo(16_000);
        jdbc.update("insert into exec.broker_funds_reading (broker_account_id, available, read_at) values (?, 120000, "
                + "'2026-11-30 15:00:00+05:30')", acc);
        open.setPlan("ravi", acc, plan(170_000, 16_000, List.of("ma-cross"), List.of()));
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).capital())
                .as("yesterday's reading does not count").isEqualTo(170_000);
        jdbc.update("update exec.broker_funds_reading set read_at = '2026-12-01 09:58:00+05:30' where broker_account_id = ?",
                acc);
        assertThat(reason(() -> open.setPlan("ravi", acc, plan(180_000, 16_000, List.of("ma-cross"), List.of()))))
                .isEqualTo("capital: at most Rs 120,000 at the broker (free Rs 120,000 + Rs 0 in open positions, read "
                        + "09:58 IST)");
        open.setPlan("ravi", acc, plan(150_000, 15_000, List.of("ma-cross"), List.of()));
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).capital())
                .as("lowering always passes, even above the broker's funds").isEqualTo(150_000);
        assertThat(reason(() -> open.setPlan("ravi", acc, plan(150_000, 160_000, List.of("ma-cross"), List.of()))))
                .contains("at most the capital");
        assertThat(reason(() -> open.setPlan("ravi", acc, plan(150_000, 15_000, List.of("ma-cross",
                "early-confirm-runner"), List.of())))).contains("no strategy can be added to LIVE");
        open.setPlan("ravi", acc, plan(100_000, 10_000, List.of(), List.of("ma-cross", "early-confirm-runner")));
        // V65 (1 Dec 2026): the indices; taking one away after 09:15 is tighter, adding it back is refused
        open.setPlan("ravi", acc, new DayPlanController.DayPlan(100_000.0, 10_000.0, List.of(), List.of("ma-cross"),
                List.of("NIFTY")));
        assertThat(new com.autotrade.execution.AccountIndices(dataSource).chosen(acc)).containsExactly("NIFTY");
        long twinId = jdbc.queryForObject("select id from acct.broker_account where paper_of_account_id = ?", Long.class, acc);
        assertThat(new com.autotrade.execution.AccountIndices(dataSource).chosen(twinId)).as("the twin follows")
                .containsExactly("NIFTY");
        assertThat(reason(() -> open.setPlan("ravi", acc, new DayPlanController.DayPlan(100_000.0, 10_000.0, List.of(),
                List.of("ma-cross"), List.of("NIFTY", "SENSEX"))))).contains("no index can be added");
        assertThat(reason(() -> open.setPlan("ravi", acc, new DayPlanController.DayPlan(100_000.0, 10_000.0, List.of(),
                List.of("ma-cross"), List.of("MIDCAP"))))).contains("NIFTY, SENSEX or BANKNIFTY");
        assertThat(reason(() -> open.setPlan("ravi", acc, new DayPlanController.DayPlan(100_000.0, 10_000.0, List.of(),
                List.of("ma-cross"), List.of())))).contains("at least one index");
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).live()).isEmpty();
        assertThat(code(() -> open.setPlan("satya", acc, plan(180_000, 15_000, List.of("ma-cross"), List.of()))))
                .as("SUPPORT without the member's grant").isEqualTo(403);
        grant(ravi, "ravi");
        // the admin's reach needs a full sign-in: from a Telegram link the admin is not the admin (review 30 Nov 2026)
        viaLink(usedLink(userId("satya")));
        assertThat(code(() -> open.setPlan("satya", acc, plan(180_000, 15_000, List.of("ma-cross"), List.of()))))
                .as("SUPPORT's grant does not reach a link session").isEqualTo(403);
        assertThat(code(() -> open.ceilings("satya", acc, new DayPlanController.Ceilings(900_000.0, 90_000.0))))
                .isEqualTo(403);
        RequestContextHolder.resetRequestAttributes();
        open.setPlan("satya", acc, plan(180_000, 15_000, List.of("ma-cross"), List.of()));
        assertThat(DayPlanController.plan(jdbc, acc, LocalDate.of(2026, 12, 1)).capital()).isEqualTo(180_000);
    }

    /**
     * User 9 Dec 2026: the Accounts page's settings change capital and loss limit at any time of the day, within the
     * platform admin's ceilings and the broker's funds as the engine last read them today, plus the premium in the
     * account's open positions; lowering always passes; the loss limit never above the capital.
     */
    @Test
    void theAccountsPageRaisesCapitalAnyTimeUpToTheBrokersFundsAndKeepsTheLossLimitWithinTheCapital() {
        long asha = member("asha", "OWNER");
        long acc = account("asha", asha, "Kite", "AS1234");
        DayPlanController today = now();
        today.setPlan("asha", acc, plan(100_000, 5_000, List.of(), List.of("ma-cross")));
        // a plan exists today: before 9 Dec a raise after 09:15 was refused here; now only the broker's funds count
        admin.settings("asha", acc, settings(150_000.0, null));
        assertThat(capital(acc)).as("no funds reading from today: the raise passes").isEqualTo(150_000);

        jdbc.update("insert into exec.broker_funds_reading (broker_account_id, available, read_at) values (?, 160000, now())",
                acc);
        long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, source, idempotency_key, status) values "
                + "(?, 'MANUAL', ?, 'DONE') returning id", Long.class, asha, "funds-" + acc);
        long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, state, "
                + "idempotency_key) values (?, ?, ?, 'ZERODHA', 'DRY_RUN', 'ma-cross', 1, 'NIFTY', 'ENTER', 'PE', "
                + "'EXECUTED', ?) returning id", Long.class, asha, batch, acc, "funds-" + acc);
        jdbc.update("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, strategy_id, underlying, "
                + "option_side, instrument_token, instrument_key, symbol, quantity_open, average_entry, opened_at, status) "
                + "values (?, ?, ?, 'ma-cross', 'NIFTY', 'CE', 3000050001, 'NSE_FO|50001', 'NIFTY 23200 CE', 100, 200, now(), "
                + "'OPEN')", asha, acc, intent);
        String refused = reason(() -> admin.settings("asha", acc, settings(190_000.0, null)));
        assertThat(refused).startsWith("capital: at most Rs 180,000 at the broker (free Rs 160,000 + Rs 20,000 in open "
                + "positions, read ").endsWith(" IST)");
        assertThat(capital(acc)).isEqualTo(150_000);
        admin.settings("asha", acc, settings(180_000.0, null));
        assertThat(capital(acc)).as("free funds + the premium in open positions").isEqualTo(180_000);
        admin.settings("asha", acc, settings(80_000.0, null));
        assertThat(capital(acc)).as("lowering always passes").isEqualTo(80_000);

        // the loss limit: raised at any time, never above the capital
        admin.settings("asha", acc, settings(null, 8_000.0));
        assertThat(jdbc.queryForObject("select daily_loss_limit from acct.broker_account where id = ?", Double.class, acc))
                .isEqualTo(8_000);
        assertThat(reason(() -> admin.settings("asha", acc, settings(null, 90_000.0)))).contains("at most the capital");
        assertThat(reason(() -> admin.settings("asha", acc, settings(5_000.0, null))))
                .contains("at most the capital (Rs 5,000); the loss limit is Rs 8,000 now: lower it too");
        admin.settings("asha", acc, settings(5_000.0, 4_000.0));
        assertThat(capital(acc)).isEqualTo(5_000);

        // the platform admin (with the member's grant) is not bound by the broker's funds
        grant(asha, "asha");
        admin.settings("satya", acc, settings(900_000.0, null));
        assertThat(capital(acc)).isEqualTo(900_000);
    }

    private static AccountAdminController.Settings settings(Double allocation, Double loss) {
        return new AccountAdminController.Settings(allocation, null, loss, null, null, null, null, null);
    }

    private static double capital(long acc) {
        return jdbc.queryForObject("select allocated_capital from acct.broker_account where id = ?", Double.class, acc);
    }

    @Test
    void aMembersDayGoesLiveOnlyWithTodaysPlanAndFromALinkOnlyAfterABrokerLoginInIt() {
        long meera = member("meera", "OWNER");
        long acc = account("meera", meera, "Kite", "MR1234");
        long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, "
                + "api_key_ref, api_secret_ref) values (?, 'ZERODHA', 'USER_PRIVATE', 'app-m', 'store:k', 'store:s') "
                + "returning id", Long.class, meera);
        jdbc.update("update acct.broker_account set credential_profile_id = ? where id = ?", profile, acc);
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status, "
                + "created_at) values (?, 'file:x', now() - interval '1 hour', now() + interval '6 hours', 'ACTIVE', "
                + "now() - interval '1 hour')", acc);
        jdbc.update("update acct.broker_account set connection_status = 'ACTIVE' where id = ?", acc);
        jdbc.update("insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail) values (?, ?, 'it', "
                + "'SESSION_LOGIN', '{}')", meera, acc);
        workspaces.liveEligible("satya", acc, new WorkspaceController.Eligible(true, "Kite"));
        jdbc.update("insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail) values (?, ?, 'satya', "
                + "'CANARY_RESULT', jsonb_build_object('result', 'PASS', 'message', 'ok'))", meera, acc);
        workspaces.broker("meera", meera, new WorkspaceController.Broker(acc));

        assertThat(reason(() -> workspaces.mode("meera", meera, new WorkspaceController.Mode("LIVE", "LIVE"))))
                .contains("no plan for today");
        now().setPlan("meera", acc, plan(100_000, 10_000, List.of(), List.of("ma-cross")));
        assertThat(reason(() -> workspaces.mode("meera", meera, new WorkspaceController.Mode("LIVE", "LIVE"))))
                .contains("has no LIVE strategy");
        DayPlanController today = now();
        grant(meera, "meera");
        // a plan made now (any time of day): with a LIVE strategy; the admin may loosen an earlier plan after the open
        today.setPlan("satya", acc, plan(100_000, 10_000, List.of("ma-cross"), List.of()));

        // from a Telegram link session: the broker session is older than the link: refused
        long link = usedLink(userId("meera"));
        viaLink(link);
        assertThat(reason(() -> workspaces.mode("meera", meera, new WorkspaceController.Mode("LIVE", "LIVE"))))
                .contains("signed in from a Telegram link");
        @SuppressWarnings("unchecked")
        Map<String, Object> row = ((List<Map<String, Object>>) today.day("meera").get("accounts")).getFirst();
        assertThat(row).containsEntry("loggedInThisLink", false);
        // a login after the link was used but from a full sign-in (someone else's): still refused (review 30 Nov 2026)
        jdbc.update("update acct.broker_session set status = 'EXPIRED' where broker_account_id = ? and status = 'ACTIVE'",
                acc);
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status) values "
                + "(?, 'file:y', now(), now() + interval '6 hours', 'ACTIVE')", acc);
        assertThat(reason(() -> workspaces.mode("meera", meera, new WorkspaceController.Mode("LIVE", "LIVE"))))
                .contains("signed in from a Telegram link");
        // a login started in this link session: LIVE
        jdbc.update("update acct.broker_session set status = 'EXPIRED' where broker_account_id = ? and status = 'ACTIVE'",
                acc);
        jdbc.update("insert into acct.broker_session (broker_account_id, token_ref, acquired_at, expires_at, status, "
                + "day_link_id) values (?, 'file:z', now(), now() + interval '6 hours', 'ACTIVE', ?)", acc, link);
        workspaces.mode("meera", meera, new WorkspaceController.Mode("LIVE", "LIVE"));
        assertThat(jdbc.queryForObject("select mode from acct.trading_state(?, now())", String.class, meera))
                .isEqualTo("LIVE");
        workspaces.mode("meera", meera, new WorkspaceController.Mode("PAPER", null));

        // the link session ends when revoked: the next request is refused
        links.revoke(userId("meera"), "meera");
        assertThat(code(() -> today.day("meera"))).isEqualTo(401);
        RequestContextHolder.resetRequestAttributes();
        assertThat(code(() -> today.day("meera"))).as("a full sign-in is unaffected").isEqualTo(200);
    }

    @Test
    void aLinkGoesOnlyToAPrivateChatAsAHashAndTheMorningListHasTheMembersWithARealAccount() {
        long nila = member("nila", "OWNER");
        account("nila", nila, "Kite", "NL1234");
        long user = userId("nila");
        assertThat(links.send(user, "hi")).as("no linked chat").isNull();
        jdbc.update("update acct.app_user set telegram_chat_id = '-100123' where id = ?", user);
        assertThat(links.send(user, "hi")).as("a group chat").isNull();
        jdbc.update("update acct.app_user set telegram_chat_id = '555123' where id = ?", user);
        sent.clear();
        DayLinks.Issued issued = links.send(user, "Today's page.");
        assertThat(issued).isNotNull();
        String token = issued.url().substring(issued.url().indexOf('#') + 1);
        assertThat(issued.url()).as("the token in the fragment, never sent by a browser")
                .startsWith("https://app.example/day-link#");
        assertThat(token).hasSizeGreaterThanOrEqualTo(40);
        Map<String, Object> row = jdbc.queryForMap("select token_hash, chat_id, expires_at - created_at life from "
                + "acct.day_link where id = ?", issued.id());
        assertThat(row).containsEntry("token_hash", LoginStates.hash(token)).containsEntry("chat_id", "555123");
        assertThat(jdbc.queryForObject("select count(*) from acct.day_link where token_hash = ?", Long.class, token))
                .as("never the token itself").isZero();
        assertThat(sent).singleElement().satisfies(m -> assertThat(m).startsWith(user + ":false:")
                .as("Telegram only, never a phone push").contains(issued.url()).contains("Do not forward"));
        assertThat(links.send(user, "again")).as("one a minute").isNull();
        assertThat(links.morningPeople()).contains(user);
        assertThat(links.revoke(user, "nila")).isOne();
        // V65 review (1 Dec 2026): a paper twin made after the choice copies the account's indices
        AccountStore accounts = new AccountStore(dataSource);
        long real = accounts.ensureFollowerAccount(nila, user, "Kite-2", com.autotrade.account.BrokerType.ZERODHA,
                com.autotrade.account.TradeMode.PAPER, 50_000, com.autotrade.account.EquityMode.FIXED, LocalDate.of(2026, 12, 1),
                V7, 100);
        jdbc.update("update acct.broker_account set underlyings = array['SENSEX'] where id = ?", real);
        long twin = accounts.ensurePaperTwin(real);
        assertThat(new com.autotrade.execution.AccountIndices(dataSource).chosen(twin)).containsExactly("SENSEX");
        assertThat(links.revoke(user, "nila")).isZero();
    }
}
