package com.autotrade.exec.app;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.execution.FollowerRisk;
import com.autotrade.execution.KillSwitches;
import com.autotrade.execution.LiveStrategies;

/**
 * Today's plan per account (plan docs/plans/2026-11-30-trader-day-link-plan.md, P1b; user 30 Nov 2026: "should be able
 * to mention the capital and loss for the day along with the strategies to keep live and paper").
 * <ul>
 *   <li>{@code GET /api/execution/day}: the caller's real broker accounts with their broker session, capital, loss
 *       limit, the platform admin's ceilings, the strategies (LIVE, PAPER, choosable), today's plan and what may change
 *       now.</li>
 *   <li>{@code POST /api/execution/accounts/{id}/day-plan}: whoever may act on the account (OWNER, ADMIN, TRADER,
 *       SUPPORT with a grant) sets today's capital, loss limit, LIVE and PAPER strategies. Within the ceilings
 *       (not for the platform admin); LIVE only from what the account may choose; from 09:15 IST on a trading day, once a
 *       plan exists for today, no new LIVE strategy or index. Capital and loss limit change at any time (user 9 Dec
 *       2026), a capital raise only up to the broker's funds ({@link DayRules#brokerFunds}). Applied through the account
 *       settings and the LIVE strategy choice (the paper twin follows), recorded in {@code acct.account_day_plan},
 *       audited {@code DAY_PLAN}.</li>
 *   <li>{@code POST /api/execution/accounts/{id}/ceilings}: the platform admin's ceilings (full sign-in).</li>
 *   <li>{@code POST /api/execution/day-links}: send me a day link now; {@code POST /api/execution/day-links/revoke}: end
 *       my link sessions.</li>
 * </ul>
 * A member workspace's day's broker goes LIVE only with today's plan ({@link WorkspaceController}).
 */
@RestController
class DayPlanController {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    static final LocalTime OPEN = LocalTime.of(9, 15);

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final AccountAdminController admin;
    private final KillSwitches audit;
    private final DayLinks links;
    private final TradingDays tradingDays;
    private final java.time.Clock clock;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    @org.springframework.beans.factory.annotation.Autowired
    DayPlanController(Access access, DataSource dataSource, AccountAdminController admin, DayLinks links,
                      TradingDays tradingDays, org.springframework.transaction.support.TransactionTemplate tx) {
        this(access, dataSource, admin, links, tradingDays, tx, java.time.Clock.systemUTC());
    }

    DayPlanController(Access access, DataSource dataSource, AccountAdminController admin, DayLinks links,
                      TradingDays tradingDays, org.springframework.transaction.support.TransactionTemplate tx,
                      java.time.Clock clock) {
        this.tx = tx;
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.admin = admin;
        this.audit = new KillSwitches(dataSource);
        this.links = links;
        this.tradingDays = tradingDays;
        this.clock = clock;
    }

    /** Today's plan for an account (the newest row of the IST day), as recorded. */
    record Plan(long id, double capital, double dailyLossLimit, List<String> live, List<String> paper, long appUserId,
                Long dayLinkId, Instant at, List<String> underlyings) {
    }

    /** The newest plan of the account for {@code day}; null when none. */
    static Plan plan(JdbcTemplate jdbc, long accountId, LocalDate day) {
        List<Plan> rows = jdbc.query("select id, capital, daily_loss_limit, live_strategies, paper_strategies, app_user_id, "
                + "day_link_id, created_at, underlyings from acct.account_day_plan where broker_account_id = ? and "
                + "trade_date = ? order by id desc limit 1", (rs, i) -> new Plan(rs.getLong(1), rs.getDouble(2),
                rs.getDouble(3), strings(rs.getArray(4)), strings(rs.getArray(5)), rs.getLong(6), (Long) rs.getObject(7),
                rs.getTimestamp(8).toInstant(), rs.getArray(9) == null ? null : strings(rs.getArray(9))), accountId, day);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private static List<String> strings(java.sql.Array array) throws java.sql.SQLException {
        List<String> out = new ArrayList<>();
        if (array != null) {
            for (Object o : (Object[]) array.getArray()) {
                out.add(String.valueOf(o));
            }
        }
        return List.copyOf(new TreeSet<>(out));
    }

    LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), IST);
    }

    /** From 09:15 IST on a trading day: a plan already made today adds no LIVE strategy or index. */
    boolean marketOpen() {
        return DayRules.marketOpen(tradingDays, clock);
    }

    /**
     * Above the ceilings, the broker-funds check and the after-09:15 LIVE / index rule: the platform admin signed in
     * fully (review 30 Nov 2026: never from a Telegram link session, whose own limits are the point).
     */
    private static boolean privileged(Access.User user) {
        return user.admin() && !user.viaLink();
    }

    /**
     * Today's page is for a member workspace's accounts (DAILY_SWITCH: every day starts PAPER, LIVE by the day's switch).
     * Review 30 Nov 2026: the owner's own accounts trade by their own mode, and a "plan" there would rewrite a LIVE
     * account's settings with no gate behind it; they keep their Accounts page.
     */
    private boolean dailySwitch(long tenant) {
        return "DAILY_SWITCH".equals(jdbc.queryForList("select trading_control from acct.tenant where id = ?",
                String.class, tenant).stream().findFirst().orElse(null));
    }

    // ------------------------------------------------------------------------------------------------------- reads

    @GetMapping("/api/execution/day")
    Map<String, Object> day(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        LocalDate today = today();
        boolean open = marketOpen();
        List<Map<String, Object>> out = new ArrayList<>();
        List<String> offered = offered(user);
        for (long tenant : user.tenants()) {
            if (!dailySwitch(tenant)) {
                continue;
            }
            for (BrokerAccount a : accounts.ofTenant(tenant)) {
                if (!real(a) || !a.enabled()) {
                    continue;
                }
                out.add(view(user, a, today, open, offered));
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("day", today.toString());
        m.put("tradingDay", tradingDays.isTradingDay(today));
        m.put("marketOpen", open);
        m.put("user", user.subject());
        m.put("viaLink", user.viaLink());
        m.put("linkSince", user.linkSince() == null ? null : user.linkSince().toString());
        m.put("accounts", out);
        return m;
    }

    private static boolean real(BrokerAccount a) {
        return a.role().name().equals("FOLLOWER_TRADE") && a.brokerType() != BrokerType.PAPER && a.paperOf() == null;
    }

    /** The strategies the user's accounts may take, without the owner's OFF ones (read once a request). */
    private List<String> offered(Access.User user) {
        Set<String> ids = new TreeSet<>(admin.strategyIds(user.subject()));
        ids.removeAll(new LiveStrategies(jdbc.getDataSource()).off());
        return List.copyOf(ids);
    }

    private Map<String, Object> view(Access.User user, BrokerAccount a, LocalDate today, boolean open, List<String> offered) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", a.id());
        m.put("account", a.displayName());
        m.put("broker", a.brokerType().name());
        m.put("tenantId", a.tenantId());
        boolean daily = "DAILY_SWITCH".equals(jdbc.queryForList("select trading_control from acct.tenant where id = ?",
                String.class, a.tenantId()).stream().findFirst().orElse(null));
        m.put("dailySwitch", daily);
        Map<String, Object> state = daily ? jdbc.queryForList("select broker_account_id, mode from acct.trading_state(?, "
                + "now())", a.tenantId()).stream().findFirst().orElse(Map.of()) : Map.of();
        m.put("todaysBroker", daily && state.get("broker_account_id") != null
                && ((Number) state.get("broker_account_id")).longValue() == a.id());
        m.put("todayMode", daily ? state.get("mode") : a.tradeMode().name());
        Object dayBroker = state.get("broker_account_id");
        m.put("dayBroker", dayBroker == null ? null : accounts.byId(((Number) dayBroker).longValue())
                .map(BrokerAccount::displayName).orElse(null));
        m.put("dayMode", state.get("mode"));
        m.put("openPositions", jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? and "
                + "status <> 'CLOSED'", Long.class, a.id()));
        m.put("killed", jdbc.queryForList("select reason from exec.kill_switch where released_at is null and ((scope = "
                + "'TENANT' and tenant_id = ?) or (scope = 'ACCOUNT' and broker_account_id = ?)) limit 1", String.class,
                a.tenantId(), a.id()).stream().findFirst().orElse(null));
        Map<String, Object> session = jdbc.queryForList("select expires_at, day_link_id from acct.broker_session where "
                + "broker_account_id = ? and status = 'ACTIVE' and expires_at > now() order by id desc limit 1", a.id())
                .stream().findFirst().orElse(null);
        m.put("connection", jdbc.queryForObject("select connection_status from acct.broker_account where id = ?",
                String.class, a.id()));
        m.put("sessionUntil", session == null ? null : ((Timestamp) session.get("expires_at")).toInstant().toString());
        m.put("loggedInThisLink", user.viaLink() && session != null && session.get("day_link_id") != null
                && ((Number) session.get("day_link_id")).longValue() == user.linkId());
        m.put("login", switch (a.brokerType()) {
            case ZERODHA -> "/api/execution/accounts/" + a.id() + "/kite/login";
            case UPSTOX -> "/api/execution/accounts/" + a.id() + "/upstox/login";
            case KOTAK_NEO -> "kotak";
            case GROWW -> "groww";
            default -> null;
        });
        Map<String, Object> money = jdbc.queryForMap("select allocated_capital, daily_loss_limit, trader_capital_max, "
                + "trader_loss_max from acct.broker_account where id = ?", a.id());
        m.put("capital", number(money.get("allocated_capital")));
        m.put("dailyLossLimit", number(money.get("daily_loss_limit")));
        m.put("capitalMax", number(money.get("trader_capital_max")));
        m.put("lossMax", number(money.get("trader_loss_max")));
        FollowerRisk risk = riskOrNull(a);
        LiveStrategies live = new LiveStrategies(jdbc.getDataSource());
        m.put("liveChoosable", risk == null ? List.of() : live.choosable(risk));
        // follower-risk v24 (A-745): a small account trades from one pool, not per-strategy shares; say so on the page
        Double capitalNow = number(money.get("allocated_capital"));
        if (risk != null && risk.pool() != null && capitalNow != null && risk.pool().applies(capitalNow)) {
            Map<String, Object> pool = new LinkedHashMap<>();
            pool.put("maxRiskPct", risk.pool().maxRiskPct());
            pool.put("maxRisk", Math.round(risk.pool().maxRiskPct() / 100 * capitalNow));
            pool.put("maxOpen", risk.pool().maxOpen());
            pool.put("lowPriority", List.copyOf(new TreeSet<>(risk.pool().lowPriority())));
            pool.put("lowPriorityFreePct", risk.pool().lowPriorityFreePct());
            pool.put("belowEquity", risk.pool().belowEquity());
            pool.put("atMost", risk.pool().atMost());                                   // v28: Rs 1 L itself too
            // v28: the entry takes 97 % of the free capital and its broker stop is fitted to the day's loss limit
            pool.put("fitsStop", risk.pool().fitsStop());
            pool.put("minStopPct", risk.pool().fitsStop() ? risk.pool().minStopPct() : null);
            m.put("pool", pool);
        } else {
            m.put("pool", null);
        }
        m.put("live", risk == null ? List.of() : live.effective(a.id(), risk));
        Set<String> off = live.off();
        // the owner's OFF strategies are not offered (their subscriptions stay as they are, untouched by a plan)
        m.put("subscribed", subscribed(a.id()).stream().filter(x -> !off.contains(x)).toList());
        com.autotrade.execution.AccountIndices indices = new com.autotrade.execution.AccountIndices(jdbc.getDataSource());
        m.put("underlyings", indices.chosen(a.id()));                  // V65: null = every index the set trades
        m.put("setIndices", indices.setIndices());
        m.put("offered", offered);
        Plan plan = plan(jdbc, a.id(), today);
        m.put("plan", plan == null ? null : planMap(plan));
        boolean mayAct = user.mayAct(a.tenantId());
        m.put("canEdit", mayAct);
        m.put("canSwitchLive", user.manages(a.tenantId()));             // LIVE is the OWNER's (WorkspaceController.mode)
        m.put("canStop", user.emergency(a.tenantId()));
        // LIVE strategies and indices only: capital and loss limit change at any time of the day (user 9 Dec 2026)
        m.put("tightenOnly", mayAct && open && plan != null && !privileged(user));
        return m;
    }

    private static Double number(Object v) {
        return v == null ? null : ((Number) v).doubleValue();
    }

    private static Map<String, Object> planMap(Plan p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("capital", p.capital());
        m.put("dailyLossLimit", p.dailyLossLimit());
        m.put("live", p.live());
        m.put("paper", p.paper());
        m.put("at", p.at().toString());
        m.put("viaLink", p.dayLinkId() != null);
        m.put("underlyings", p.underlyings());
        return m;
    }

    private List<String> subscribed(long accountId) {
        return List.copyOf(new TreeSet<>(jdbc.queryForList("select distinct strategy_id from acct.strategy_subscription "
                + "where broker_account_id = ? and enabled", String.class, accountId)));
    }

    private static FollowerRisk riskOrNull(BrokerAccount a) {
        return riskOrNull(a.riskFile());
    }

    private static FollowerRisk riskOrNull(String riskFile) {
        try {
            return FollowerRisk.load(Path.of(riskFile));
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ------------------------------------------------------------------------------------------------------ writes

    /** Today's plan: capital and loss limit in rupees, the strategies to trade LIVE and those to trade PAPER. */
    record DayPlan(Double capital, Double dailyLossLimit, List<String> live, List<String> paper, List<String> underlyings) {

        /** Without indices (V65): the account's choice unchanged. */
        DayPlan(Double capital, Double dailyLossLimit, List<String> live, List<String> paper) {
            this(capital, dailyLossLimit, live, paper, null);
        }
    }

    @PostMapping("/api/execution/accounts/{id}/day-plan")
    Map<String, Object> setPlan(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                @PathVariable long id, @RequestBody DayPlan body) {
        Access.User user = access.user(subject);
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
        Access.require(user.mayAct(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant to set today's plan" : "read-only role in this workspace");
        require(real(a), a.displayName() + " is not a real broker account (a paper twin follows its broker account)");
        require(dailySwitch(a.tenantId()), a.displayName() + " trades by its own mode: change it on the Accounts page");
        require(a.enabled(), a.displayName() + " is disabled");
        require(body.capital() != null && body.capital() > 0, "capital: a positive amount in rupees");
        require(body.dailyLossLimit() != null && body.dailyLossLimit() > 0, "loss limit: a positive amount in rupees");
        double capital = Math.round(body.capital() * 100) / 100.0;
        double loss = Math.round(body.dailyLossLimit() * 100) / 100.0;
        require(loss <= capital, "loss limit: at most the capital");
        Set<String> live = clean(body.live());
        Set<String> paper = clean(body.paper());
        paper.removeAll(live);                                  // LIVE wins: a strategy is LIVE or PAPER, not both
        Map<String, Object> ceilings = jdbc.queryForMap("select trader_capital_max, trader_loss_max from "
                + "acct.broker_account where id = ?", id);
        Double capitalMax = number(ceilings.get("trader_capital_max"));
        Double lossMax = number(ceilings.get("trader_loss_max"));
        if (!privileged(user)) {
            require(capitalMax == null || capital <= capitalMax, String.format("capital: at most Rs %,.0f (the platform "
                    + "admin's ceiling for %s)", capitalMax == null ? 0 : capitalMax, a.displayName()));
            require(lossMax == null || loss <= lossMax, String.format("loss limit: at most Rs %,.0f (the platform admin's "
                    + "ceiling for %s)", lossMax == null ? 0 : lossMax, a.displayName()));
        }
        // the file the save leaves the account on: at Rs 1 L or less the small-account pool's v32 (applySettings moves it)
        FollowerRisk risk = riskOrNull(com.autotrade.account.SmallAccounts.riskFile(a.riskFile(), capital, a.brokerType()));
        LiveStrategies liveStrategies = new LiveStrategies(jdbc.getDataSource());
        if (!live.isEmpty()) {
            require(risk != null && risk.live() != null, a.displayName() + "'s risk file has no LIVE limits: PAPER only");
            Set<String> notChoosable = new TreeSet<>(live);
            notChoosable.removeAll(liveStrategies.choosable(risk));
            require(notChoosable.isEmpty(), "not LIVE-choosable on " + a.displayName() + ": " + notChoosable
                    + " (may choose from " + liveStrategies.choosable(risk) + ")");
        }
        LocalDate today = today();
        List<String> underlyings;
        try {
            underlyings = body.underlyings() == null ? null
                    : com.autotrade.execution.AccountIndices.validate(body.underlyings());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        Set<String> offIds = liveStrategies.off();
        Set<String> turnedOff = new TreeSet<>(live);
        turnedOff.addAll(paper);
        turnedOff.retainAll(offIds);
        require(turnedOff.isEmpty(), "turned OFF by the platform owner: " + turnedOff);
        List<String> subscriptions = new ArrayList<>(new TreeSet<>(live));
        subscriptions.addAll(paper);
        // one transaction under the workspace's lock (review 30 Nov 2026): today's plan is read and checked, and the
        // settings (capital, loss limit, subscriptions; the paper twin follows), the LIVE choice and the plan row land
        // together or not at all; two saves (or a save and the LIVE switch, which takes the same lock) never interleave
        Plan[] before = new Plan[1];
        Long planId = tx.execute(t -> {
            new com.autotrade.execution.TradingDay(jdbc.getDataSource()).lock(a.tenantId());
            before[0] = plan(jdbc, id, today);
            if (!privileged(user)) {
                // user 9 Dec 2026: capital and loss limit change at any time of the day; a raise only up to what the
                // broker holds for the account (no reading from today: allowed, entries are capped at order time)
                Double current = jdbc.queryForObject("select allocated_capital from acct.broker_account where id = ?",
                        Double.class, id);
                String funds = DayRules.brokerFunds(jdbc, clock, id, current == null ? 0 : current, capital);
                require(funds == null, funds);
            }
            if (before[0] != null && marketOpen() && !privileged(user)) {
                // from 09:15 no new LIVE strategy or index (decision 5): that needs the platform admin
                Set<String> added = new TreeSet<>(live);
                added.removeAll(before[0].live());
                require(added.isEmpty(), "after 09:15 no strategy can be added to LIVE: " + added);
                String indexRefused = DayRules.indices(jdbc, tradingDays, clock, user, a, underlyings);
                require(indexRefused == null, indexRefused);
            }
            admin.applySettings(user, subject, a, new AccountAdminController.Settings(capital, null, loss, null, null, null,
                    null, subscriptions, null, underlyings));
            if (risk != null && risk.live() != null) {
                try {
                    liveStrategies.choose(id, risk, live);
                } catch (IllegalArgumentException e) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
                }
            }
            return jdbc.queryForObject("insert into acct.account_day_plan (broker_account_id, trade_date, capital, "
                    + "daily_loss_limit, live_strategies, paper_strategies, app_user_id, day_link_id, underlyings) values (?, ?, "
                    + "?, ?, ?, ?, ?, ?, ?) returning id", Long.class, id, today, BigDecimal.valueOf(capital),
                    BigDecimal.valueOf(loss), live.toArray(new String[0]), paper.toArray(new String[0]), user.id(),
                    user.linkId(), underlyings == null ? null : underlyings.toArray(new String[0]));
        });
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("plan", planId);
        detail.put("capital", capital);
        detail.put("dailyLossLimit", loss);
        detail.put("live", List.copyOf(live));
        detail.put("paper", List.copyOf(paper));
        detail.put("viaLink", user.viaLink());
        if (underlyings != null) {
            detail.put("underlyings", underlyings);
        }
        if (before[0] != null) {
            detail.put("before", planMap(before[0]));
        }
        audit.audit(accounts.byId(id).orElseThrow(), user.subject(), "DAY_PLAN", detail);
        return view(user, accounts.byId(id).orElseThrow(), today, marketOpen(), offered(user));
    }

    private static Set<String> clean(List<String> values) {
        Set<String> out = new TreeSet<>();
        if (values != null) {
            for (String v : values) {
                if (v != null && !v.isBlank()) {
                    require(v.trim().matches("[A-Za-z0-9@._-]{1,80}"), "strategy id: " + v);
                    out.add(v.trim());
                }
            }
        }
        return out;
    }

    /** The platform admin's ceilings for what the account's own people may set; null clears one (no ceiling). */
    record Ceilings(Double capitalMax, Double lossMax) {
    }

    @PostMapping("/api/execution/accounts/{id}/ceilings")
    Map<String, Object> ceilings(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                 @PathVariable long id, @RequestBody Ceilings body) {
        Access.User user = access.user(subject);
        Access.require(user.admin() && !user.viaLink(), "only the platform admin, signed in, sets the ceilings");
        BrokerAccount a = accounts.byId(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "no such account"));
        require(real(a), a.displayName() + " is not a real broker account");
        require(body.capitalMax() == null || body.capitalMax() > 0, "capital ceiling: a positive amount, or empty for none");
        require(body.lossMax() == null || body.lossMax() > 0, "loss ceiling: a positive amount, or empty for none");
        require(body.lossMax() == null || body.capitalMax() == null || body.lossMax() <= body.capitalMax(),
                "loss ceiling: at most the capital ceiling");
        Map<String, Object> before = jdbc.queryForMap("select trader_capital_max, trader_loss_max from acct.broker_account "
                + "where id = ?", id);
        jdbc.update("update acct.broker_account set trader_capital_max = ?, trader_loss_max = ?, updated_at = now() where "
                + "id = ?", body.capitalMax() == null ? null : BigDecimal.valueOf(body.capitalMax()),
                body.lossMax() == null ? null : BigDecimal.valueOf(body.lossMax()), id);
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("capitalMax", body.capitalMax());
        detail.put("lossMax", body.lossMax());
        detail.put("before", Map.of("capitalMax", String.valueOf(before.get("trader_capital_max")), "lossMax",
                String.valueOf(before.get("trader_loss_max"))));
        audit.audit(a, user.subject(), "DAY_PLAN_CEILINGS", detail);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("capitalMax", body.capitalMax());
        out.put("lossMax", body.lossMax());
        return out;
    }

    // ---------------------------------------------------------------------------------------------------- day links

    @PostMapping("/api/execution/day-links")
    Map<String, Object> sendLink(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        DayLinks.Issued sent = links.send(user.id(), "Your trading page for today, as you asked.");
        require(sent != null, "no link sent: link your Telegram chat on the Settings page first");
        return Map.of("sent", true);
    }

    @PostMapping("/api/execution/day-links/revoke")
    Map<String, Object> revoke(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        int ended = links.revoke(user.id(), user.subject());
        return Map.of("revoked", ended);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }
}
