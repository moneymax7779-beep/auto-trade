package com.autotrade.exec.app;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.account.EquityMode;
import com.autotrade.account.TradeMode;
import com.autotrade.execution.FanOut;
import com.autotrade.execution.KillSwitches;

/**
 * Account management on the Accounts page (user, 24 Oct 2026: "start with account management on the Accounts page"),
 * every call scoped to the caller's tenants and audited:
 * <ul>
 *   <li>{@code GET /api/execution/accounts/{id}/details}: settings, Zerodha client id, credential profile, the daily
 *       loss limit, strategy subscriptions, the broker session and today's P&amp;L;</li>
 *   <li>{@code GET /api/execution/accounts/{id}/positions?day=}, {@code .../pnl?days=} and {@code .../ledger?days=}:
 *       positions of a day, the daily realised net, and the account's ledger (opening and closing equity per day);</li>
 *   <li>{@code GET /api/execution/credential-profiles}, {@code GET /api/execution/strategy-ids}: what a form offers;</li>
 *   <li>{@code POST /api/execution/accounts}: a new follower account (OWNER / ADMIN);</li>
 *   <li>{@code POST /api/execution/accounts/{id}/settings}: allocation, equity mode, daily loss limit, mode, enabled,
 *       client id, strategies (OWNER / ADMIN);</li>
 *   <li>{@code POST /api/execution/accounts/{id}/remove} {@code {"confirm": name}}: removes an account added by mistake,
 *       with its paper twin, only while neither ever logged in, traded or was a day's broker (OWNER / ADMIN).</li>
 * </ul>
 * Nothing here makes an account LIVE: the mode is PAPER or DRY_RUN only, and {@code live_trading_enabled} is never
 * touched (LIVE stays a separate, explicit step, and is refused by the broker registry in this build).
 * <p>
 * <b>DAILY_SWITCH workspaces</b> (trader workspaces, V29): a member connects any of the four brokers (Zerodha, Upstox,
 * Kotak Neo, Groww); a real broker account is created PAPER with its paper twin (same capital, limits and strategies,
 * kept in step by every change here); the broker app and client id may follow later on the Brokers page; the mode is
 * the day's switch, not a setting; a twin is never changed directly.
 */
@RestController
class AccountAdminController {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 _-]{1,39}");
    private static final Pattern CLIENT_ID = Pattern.compile("[A-Z]{2,3}[0-9]{3,6}");
    /** Upstox, Kotak Neo and Groww client codes (UCC): letters and digits. */
    private static final Pattern UCC = Pattern.compile("[A-Z0-9]{4,12}");
    /**
     * A strategy id: its name, and for a second version running beside the first its version after an {@code @}
     * ({@code VersionedFactory}: e.g. oi-burst-cross@obc-v31lvoirhe, FE since 26 Nov 2026). Fix 30 Nov 2026: the
     * {@code @} was refused, so no account subscribed to FE could save its strategies ("strategy id: ...").
     */
    static final Pattern STRATEGY = Pattern.compile("[a-z0-9][a-z0-9-]{1,59}(@[a-z0-9][a-z0-9.-]{0,59})?");
    private static final double MAX_CAPITAL = 100_000_000;               // Rs 10 Cr: a typo guard, not a policy
    private static final String DEFAULT_RISK = "config/risk/follower-risk.v3.yaml";
    /** A member's real broker account: the risk file with LIVE limits, one lot an entry (what LIVE eligibility needs). */
    private static final String MEMBER_BROKER_RISK = "config/risk/follower-risk.v9.yaml";   // v9: owner-chosen LIVE strategies

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KillSwitches audit;
    private final FanOut fanOut;
    private final ExecutionProperties properties;
    /** The brokers with an order adapter, and which are LIVE (16 Nov 2026, A2: no longer ZERODHA by name). */
    private final com.autotrade.execution.LiveBrokers liveBrokers;

    AccountAdminController(Access access, DataSource dataSource, TransactionTemplate tx, ExecutionProperties properties,
                           com.autotrade.execution.LiveBrokers liveBrokers) {
        this.liveBrokers = liveBrokers;
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = tx;
        this.audit = new KillSwitches(dataSource);
        this.fanOut = new FanOut(dataSource);
        this.properties = properties;
    }

    // ------------------------------------------------------------------------------------------------- reads

    @GetMapping("/api/execution/accounts/{id}/details")
    Map<String, Object> details(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id) {
        BrokerAccount a = visible(access.user(subject), id);
        Map<String, Object> row = jdbc.queryForMap("select a.external_broker_user_id, a.daily_loss_limit, a.connection_status, "
                + "p.name profile from acct.broker_account a left join acct.broker_credential_profile p on p.id = "
                + "a.credential_profile_id where a.id = ?", id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", a.id());
        out.put("name", a.displayName());
        out.put("broker", a.brokerType().name());
        out.put("mode", a.tradeMode().name());
        out.put("enabled", a.enabled());
        out.put("allocatedCapital", a.allocatedCapital());
        out.put("equityMode", a.equityMode().name());
        out.put("equityFrom", a.equityFrom().toString());
        out.put("riskFile", a.riskFile());
        out.put("sizeStepPct", a.sizeStepPct());
        // V65 (user 1 Dec 2026): the account's indices (null: every index the live set trades) and what the set trades
        com.autotrade.execution.AccountIndices indices = new com.autotrade.execution.AccountIndices(jdbc.getDataSource());
        out.put("underlyings", indices.chosen(a.paperOf() != null ? a.paperOf() : a.id()));
        out.put("setIndices", indices.setIndices());
        out.put("clientId", row.get("external_broker_user_id"));
        out.put("credentialProfile", row.get("profile"));
        out.put("dailyLossLimit", row.get("daily_loss_limit") == null ? null : ((BigDecimal) row.get("daily_loss_limit")).doubleValue());
        out.put("connection", row.get("connection_status"));
        out.put("paperOf", a.paperOf());
        out.put("paperTwinId", jdbc.queryForList("select id from acct.broker_account where paper_of_account_id = ?",
                Long.class, id).stream().findFirst().orElse(null));
        out.put("liveEligible", a.liveTradingEnabled());
        out.put("session", jdbc.queryForList("select status, to_char(expires_at at time zone 'Asia/Kolkata', 'DD Mon HH24:MI') "
                + "expires from acct.broker_session where broker_account_id = ? order by id desc limit 1", id).stream()
                .findFirst().orElse(null));
        // an OFF strategy (V35) is not shown to follower or demo accounts (user 11 Nov 2026); its subscription is kept
        out.put("strategies", jdbc.queryForList("select s.strategy_id, s.enabled, s.size_multiplier, g.name copy_group "
                + "from acct.strategy_subscription s join acct.copy_group g on g.id = s.copy_group_id "
                + "where s.broker_account_id = ? and s.strategy_id not in (select strategy from acct.strategy_off) "
                + "order by s.strategy_id", id));
        LocalDate today = LocalDate.now(IST);
        String mirrorOf = Mirrors.of(jdbc, id);
        out.put("mirrorOf", mirrorOf);                        // V49: its views show this engine account's trades
        out.put("today", jdbc.queryForMap("select count(*) filter (where status = 'OPEN') open, "
                + "count(*) filter (where status = 'CLOSED') closed, coalesce(sum(realised_gross - coalesce(charges, 0)) "
                + "filter (where status = 'CLOSED'), 0) net from " + source(mirrorOf)
                + " and (opened_at at time zone 'Asia/Kolkata')::date = ?", id, today));
        return out;
    }

    @GetMapping("/api/execution/accounts/{id}/positions")
    List<Map<String, Object>> positions(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                        @PathVariable long id, @RequestParam(required = false) String day) {
        visible(access.user(subject), id);
        LocalDate date = day == null || day.isBlank() ? LocalDate.now(IST) : LocalDate.parse(day);
        String mirrorOf = Mirrors.of(jdbc, id);
        return jdbc.queryForList("select id, strategy_id, underlying, option_side, symbol, quantity_open, average_entry, "
                + "to_char(opened_at at time zone 'Asia/Kolkata', 'HH24:MI:SS') opened, "
                + "to_char(closed_at at time zone 'Asia/Kolkata', 'HH24:MI:SS') closed, exit_reason, realised_gross, charges, "
                + "status from " + source(mirrorOf) + " and (opened_at at time zone 'Asia/Kolkata')::date = ? "
                + "order by opened_at", id, date);
    }

    @GetMapping("/api/execution/accounts/{id}/pnl")
    List<Map<String, Object>> pnl(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                  @PathVariable long id, @RequestParam(defaultValue = "30") int days) {
        visible(access.user(subject), id);
        int n = Math.max(1, Math.min(days, 366));
        return jdbc.queryForList("select (closed_at at time zone 'Asia/Kolkata')::date::text as day, count(*) as trades, "
                + "count(*) filter (where realised_gross - coalesce(charges, 0) > 0) wins, "
                + "sum(realised_gross - coalesce(charges, 0)) net from " + source(Mirrors.of(jdbc, id)) + " "
                + "and status = 'CLOSED' and closed_at > now() - make_interval(days => ?) group by 1 order by 1 desc",
                id, n);
    }

    /**
     * The account's own ledger (29 Oct 2026, user: "its own ledger"), newest day first: per day with closed trades (and
     * today while it has open ones) the opening equity as the follower sizes it (allocation + capital movements, plus the
     * realised net since the equity date when COMPOUNDING), trades, wins, gross, charges, net, closing equity (opening +
     * net, as acct.ledger_day) and, once the broker was reconciled, its net and the difference.
     */
    @GetMapping("/api/execution/accounts/{id}/ledger")
    List<Map<String, Object>> ledger(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                     @PathVariable long id, @RequestParam(defaultValue = "60") int days) {
        BrokerAccount a = visible(access.user(subject), id);
        List<Map<String, Object>> rows = jdbc.queryForList("select (coalesce(closed_at, opened_at) at time zone "
                + "'Asia/Kolkata')::date as day, count(*) filter (where status = 'CLOSED') trades, "
                + "count(*) filter (where status = 'CLOSED' and realised_gross - coalesce(charges, 0) > 0) wins, "
                + "count(*) filter (where status <> 'CLOSED') open, "
                + "coalesce(sum(realised_gross) filter (where status = 'CLOSED'), 0) gross, "
                + "coalesce(sum(charges) filter (where status = 'CLOSED'), 0) charges "
                + "from " + source(Mirrors.of(jdbc, id)) + " group by 1 order by 1", id);
        Map<LocalDate, Map<String, Object>> broker = new LinkedHashMap<>();
        jdbc.queryForList("select session_date, broker_net, difference from acct.ledger_day where broker_account_id = ?", id)
                .forEach(r -> broker.put(((java.sql.Date) r.get("session_date")).toLocalDate(), r));
        List<Map<String, Object>> out = new ArrayList<>();
        double realisedBefore = 0;                    // since the equity date, as the follower's sizing counts it
        for (Map<String, Object> r : rows) {
            LocalDate day = ((java.sql.Date) r.get("day")).toLocalDate();
            double gross = ((Number) r.get("gross")).doubleValue(), charges = ((Number) r.get("charges")).doubleValue();
            double net = gross - charges;
            double opening = com.autotrade.account.CapitalPolicy.equity(a, accounts.capitalMovements(id, day),
                    day.isBefore(a.equityFrom()) ? 0 : realisedBefore);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("day", day.toString());
            row.put("openingEquity", round(opening));
            row.put("trades", ((Number) r.get("trades")).intValue());
            row.put("wins", ((Number) r.get("wins")).intValue());
            row.put("open", ((Number) r.get("open")).intValue());
            row.put("gross", round(gross));
            row.put("charges", round(charges));
            row.put("net", round(net));
            row.put("closingEquity", round(opening + net));
            Map<String, Object> b = broker.get(day);
            row.put("brokerNet", b == null ? null : b.get("broker_net"));
            row.put("difference", b == null ? null : b.get("difference"));
            out.add(row);
            if (!day.isBefore(a.equityFrom())) {
                realisedBefore += net;
            }
        }
        java.util.Collections.reverse(out);
        return out.subList(0, Math.min(out.size(), Math.max(1, Math.min(days, 366))));
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }

    /**
     * The rows an account's trade views read, ending in a where clause with one parameter, the account's id: its own
     * exec.position rows, or a mirror account's (V49) mirrored engine trades ({@link Mirrors#SOURCE}).
     */
    private static String source(String mirrorOf) {
        return mirrorOf != null ? Mirrors.SOURCE + " m where true" : "exec.position where broker_account_id = ?";
    }

    @GetMapping("/api/execution/credential-profiles")
    List<Map<String, Object>> profiles(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        List<Map<String, Object>> out = new ArrayList<>();
        for (long tenant : user.tenants()) {                      // names and settings only, never a secret value
            out.addAll(jdbc.queryForList("select id, tenant_id, name, broker_type, redirect_uri, array_to_string(registered_ips, "
                    + "',') ips, status from acct.broker_credential_profile where tenant_id = ? order by name", tenant));
        }
        return out;
    }

    /**
     * Strategy ids a follower can take: those the copy groups its tenant may follow (its own and those shared with it)
     * have published, and those its own accounts are subscribed to (never another tenant's subscriptions). A tenant that
     * may follow the live set's group (LIVE-SET) is also offered what the live PAPER sessions run, so a strategy a deploy
     * added can be chosen from its first session, before its first signal (user 23 Nov 2026: ma-cross-open was missing).
     */
    @GetMapping("/api/execution/strategy-ids")
    List<String> strategyIds(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        Set<String> ids = new LinkedHashSet<>();
        boolean liveSet = false;
        for (long tenant : user.tenants()) {
            Long[] groups = accounts.followableCopyGroups(tenant).toArray(new Long[0]);
            if (!liveSet && jdbc.queryForObject("select count(*) from acct.copy_group where id = any(?) and name = 'LIVE-SET'",
                    Integer.class, (Object) groups) > 0) {
                liveSet = true;
                ids.addAll(new com.autotrade.execution.LiveStrategies(jdbc.getDataSource()).running());
            }
            ids.addAll(jdbc.queryForList("select distinct strategy_id from exec.signal_decision where copy_group_id = any(?) "
                    + "and session_date > current_date - 60 and strategy_id <> '"
                    + com.autotrade.execution.ManualOrders.STRATEGY + "'", String.class, (Object) groups));
            ids.addAll(jdbc.queryForList("select distinct s.strategy_id from acct.strategy_subscription s join "
                    + "acct.broker_account a on a.id = s.broker_account_id where a.tenant_id = ?", String.class, tenant));
        }
        ids.removeAll(off());                                   // V35: an OFF strategy is not offered (user 11 Nov 2026)
        return ids.stream().sorted().toList();
    }

    /** The strategies the platform owner turned OFF (V35): not shown, offered or subscribable on any account. */
    private Set<String> off() {
        return new com.autotrade.execution.LiveStrategies(jdbc.getDataSource()).off();
    }

    private void notOff(List<String> strategies) {
        Set<String> refused = new java.util.TreeSet<>(strategies);
        refused.retainAll(off());
        require(refused.isEmpty(), "turned OFF by the platform owner: " + refused);
    }

    // ------------------------------------------------------------------------------------------------- writes

    /**
     * True (as SQL) when the account {@code idExpr} holds anything a worker must still look after: an open position, an
     * order still working at the broker ({@link com.autotrade.execution.TradingDay#WORKING_ORDER_STATES}) or an entry not
     * yet done. Disable and mirror are refused while it is (review 19 Nov 2026: one definition, not one per caller).
     */
    private static String exposed(String idExpr) {
        return "(exists (select 1 from exec.position p where p.broker_account_id = " + idExpr + " and p.status <> 'CLOSED') "
                + "or exists (select 1 from exec.order_execution e where e.broker_account_id = " + idExpr + " and e.status in "
                + com.autotrade.execution.TradingDay.WORKING_ORDER_STATES + ") or exists (select 1 from exec.trade_intent i "
                + "where i.broker_account_id = " + idExpr + " and i.action = 'ENTER' and i.state in ('CREATED', 'VALIDATED', "
                + "'EXECUTING', 'RECONCILIATION_REQUIRED')))";
    }

    record Mirror(String mirrorOf) {
    }

    /**
     * Sets or clears a PAPER account's mirror (V49; account-management review 19 Nov 2026: it was set by SQL only). The
     * platform admin only; a PAPER follower account; {@code mirrorOf} an engine account with a live PAPER session
     * (trade.session PAPER_LIVE, e.g. PAPER-1), or blank to clear. Setting it is refused while the account holds open
     * positions, orders still working or entries not yet done (it would then hold trades its own views no longer show),
     * checked in the update itself. Audited ACCOUNT_MIRROR_SET / ACCOUNT_MIRROR_CLEARED.
     */
    @PostMapping("/api/execution/accounts/{id}/mirror")
    Map<String, Object> mirror(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                               @RequestBody Mirror body) {
        Access.User user = access.user(subject);
        Access.require(user.admin(), "only the platform admin sets a mirror");
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
        // review 19 Nov 2026: a member's workspace only with their grant, as every other change there
        Access.require(user.manages(a.tenantId()), "SUPPORT needs the member's grant (their Settings page) to change it");
        require(a.brokerType() == BrokerType.PAPER && a.role().name().equals("FOLLOWER_TRADE") && a.paperOf() == null,
                "only a PAPER follower account (not a paper twin) can mirror");
        String to = trimmed(body.mirrorOf());
        String from = Mirrors.of(jdbc, id);
        if (to == null) {
            jdbc.update("update acct.broker_account set mirror_of = null, updated_at = now() where id = ?", id);
            if (from != null) {
                audit.audit(a, user.subject(), "ACCOUNT_MIRROR_CLEARED", Map.of("mirrorOf", from));
            }
            return Map.of("id", id, "mirrorOf", "");
        }
        Integer engine = jdbc.queryForObject("select count(*) from trade.session where account = ? and mode = 'PAPER_LIVE'",
                Integer.class, to);
        require(engine != null && engine > 0, to + " is not an engine account with a live PAPER session");
        int rows = jdbc.update("update acct.broker_account set mirror_of = ?, updated_at = now() where id = ? and not "
                + exposed("acct.broker_account.id"), to, id);
        require(rows == 1, a.displayName() + " holds open positions, orders still working or entries not yet done: "
                + "flatten it first");
        if (!to.equals(from)) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("mirrorOf", to);
            detail.put("before", from);
            audit.audit(a, user.subject(), "ACCOUNT_MIRROR_SET", detail);
        }
        return Map.of("id", id, "mirrorOf", to);
    }

    record NewAccount(String name, String broker, String mode, String clientId, String credentialProfile,
                      Double allocation, String equityMode, String equityFrom, Double dailyLossLimit, List<String> strategies,
                      Boolean enabled, Long tenantId) {
    }

    @PostMapping("/api/execution/accounts")
    Map<String, Object> create(@RequestHeader(value = Access.HEADER, required = false) String subject,
                               @RequestBody NewAccount body) {
        Access.User user = access.user(subject);
        long tenant = body.tenantId() != null ? body.tenantId() : user.tenants().size() == 1 ? user.tenants().getFirst() : -1;
        Access.require(tenant > 0 && user.manages(tenant), tenant > 0 && user.support(tenant)
                ? "SUPPORT needs the member's grant (their Settings page) to add accounts"
                : "only an OWNER or ADMIN of the tenant may create accounts");
        String name = trimmed(body.name());
        require(name != null && NAME.matcher(name).matches(), "name: 2-40 letters, digits, space, _ or -");
        BrokerType broker = parse(BrokerType.class, body.broker(), "broker");
        boolean daily = dailySwitch(tenant);
        // 16 Nov 2026 (A2): any broker the worker has an order adapter for (it was ZERODHA by name); such an account starts
        // DRY_RUN against its adapter's simulator, and LIVE stays the LIVE switch's, for LIVE brokers only
        require(daily || broker == BrokerType.PAPER || liveBrokers.hasAdapter(broker),
                "broker: PAPER or one with an order adapter (none for " + broker + " yet)");
        TradeMode mode = daily ? TradeMode.PAPER : parse(TradeMode.class, body.mode() == null
                ? (broker == BrokerType.PAPER ? "PAPER" : "DRY_RUN") : body.mode(), "mode");
        require(!daily || body.mode() == null || "PAPER".equalsIgnoreCase(body.mode().trim()),
                "a member's broker account trades by the day's PAPER/LIVE switch, not a mode of its own");
        require(mode != TradeMode.LIVE, "an account is never created LIVE");
        require(broker != BrokerType.PAPER || mode == TradeMode.PAPER, "a PAPER broker account trades PAPER only");
        double allocation = capital(body.allocation(), "allocation");
        EquityMode equityMode = parse(EquityMode.class, body.equityMode() == null ? "FIXED" : body.equityMode(), "equity mode");
        LocalDate from = body.equityFrom() == null || body.equityFrom().isBlank() ? LocalDate.now(IST)
                : LocalDate.parse(body.equityFrom());
        Double loss = lossLimit(body.dailyLossLimit(), allocation);
        String clientId = clientId(broker, body.clientId());
        Long profile = null;
        if (broker != BrokerType.PAPER && !daily) {
            require(clientId != null, broker == BrokerType.ZERODHA ? "a Zerodha account needs its client id (e.g. AB1234)"
                    : "a " + broker + " account needs its client code (UCC)");
            profile = profileId(tenant, broker, body.credentialProfile());
        } else if (broker != BrokerType.PAPER && trimmed(body.credentialProfile()) != null) {
            profile = profileId(tenant, broker, body.credentialProfile());
        }
        long group = copyGroup(tenant);
        List<String> strategies = strategyList(body.strategies());
        notOff(strategies);
        Long profileId = profile;
        long id = tx.execute(t -> {
            Integer taken = jdbc.queryForObject("select count(*) from acct.broker_account where tenant_id = ? and display_name = ?",
                    Integer.class, tenant, name);
            require(taken != null && taken == 0, "an account named " + name + " already exists");
            sameClient(tenant, broker, clientId, null);                      // review 19 Nov 2026: every workspace
            if (daily && broker != BrokerType.PAPER) {
                Integer twinName = jdbc.queryForObject("select count(*) from acct.broker_account where tenant_id = ? "
                        + "and display_name = ?", Integer.class, tenant, name + " paper");
                require(twinName != null && twinName == 0, "an account named " + name + " paper already exists");
            }
            long owner = owner(user, tenant);
            boolean member = daily && broker != BrokerType.PAPER;
            long created = accounts.createFollowerAccount(tenant, owner, name, broker, mode, allocation, equityMode, from,
                    member ? MEMBER_BROKER_RISK : DEFAULT_RISK, member ? 0 : 100);
            jdbc.update("update acct.broker_account set credential_profile_id = ?, external_broker_user_id = ?, "
                    + "daily_loss_limit = ?, enabled = ?, updated_at = now() where id = ?", profileId, clientId, loss,
                    !Boolean.FALSE.equals(body.enabled()), created);
            if (!strategies.isEmpty()) {
                fanOut.subscribe(group, created, strategies, 1.0);
            }
            if (member) {
                accounts.ensurePaperTwin(created);
                accounts.syncPaperTwin(created);
            }
            Long chosen = jdbc.queryForObject("select default_broker_account_id from acct.tenant where id = ?", Long.class,
                    tenant);
            if (daily && chosen == null) {                       // the workspace's first account: its default broker
                jdbc.update("update acct.tenant set default_broker_account_id = ? where id = ?", created, tenant);
            }
            return created;
        });
        BrokerAccount account = accounts.byId(id).orElseThrow();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("broker", broker.name());
        detail.put("mode", mode.name());
        detail.put("allocation", allocation);
        detail.put("equityMode", equityMode.name());
        detail.put("dailyLossLimit", loss);
        detail.put("clientId", clientId);
        detail.put("strategies", strategies);
        audit.audit(account, user.subject(), "ACCOUNT_CREATED", detail);
        return Map.of("id", id, "name", name);
    }

    /**
     * {@code sizeStepPct} (11 Nov 2026): the share of the allocation-sized entry an account takes, 0 = one lot an entry
     * (the LIVE pilot), 100 = full size; a LIVE account above 0 needs a risk file that sizes LIVE from the allocation
     * (live.max_lots_per_order above 1, follower-risk v11).
     */
    record Settings(Double allocation, String equityMode, Double dailyLossLimit, Boolean clearDailyLossLimit, String mode,
                    Boolean enabled, String clientId, List<String> strategies, Double sizeStepPct, List<String> underlyings) {

        /** Without the indices (V65): unchanged. */
        Settings(Double allocation, String equityMode, Double dailyLossLimit, Boolean clearDailyLossLimit, String mode,
                 Boolean enabled, String clientId, List<String> strategies, Double sizeStepPct) {
            this(allocation, equityMode, dailyLossLimit, clearDailyLossLimit, mode, enabled, clientId, strategies, sizeStepPct,
                    null);
        }

        Settings(Double allocation, String equityMode, Double dailyLossLimit, Boolean clearDailyLossLimit, String mode,
                 Boolean enabled, String clientId, List<String> strategies) {
            this(allocation, equityMode, dailyLossLimit, clearDailyLossLimit, mode, enabled, clientId, strategies, null);
        }
    }

    @PostMapping("/api/execution/accounts/{id}/settings")
    Map<String, Object> settings(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                 @PathVariable long id, @RequestBody Settings body) {
        Access.User user = access.user(subject);
        BrokerAccount a = visible(user, id);
        Access.require(user.manages(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant (their Settings page) to change settings"
                : "only an OWNER or ADMIN may change an account's settings");
        // the trader day-link rules here too (review 30 Nov 2026): the admin's ceilings, only tighter after 09:15
        String refused = DayRules.money(jdbc, tradingDays, java.time.Clock.systemUTC(), user, a, body.allocation(),
                body.dailyLossLimit(), Boolean.TRUE.equals(body.clearDailyLossLimit()));
        require(refused == null, refused);
        String indexRefused = DayRules.indices(jdbc, tradingDays, java.time.Clock.systemUTC(), user, a, body.underlyings());
        require(indexRefused == null, indexRefused);
        return applySettings(user, subject, a, body);
    }

    /** The exchange calendar for the after-09:15 rule (absent in some tests: weekdays then). */
    private TradingDays tradingDays;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void tradingDays(TradingDays tradingDays) {
        this.tradingDays = tradingDays;
    }

    /**
     * The settings change itself, once the caller's right to it is checked: by {@link #settings} (OWNER / ADMIN) and by
     * today's plan ({@link DayPlanController}, within the platform admin's ceilings).
     */
    Map<String, Object> applySettings(Access.User user, String subject, BrokerAccount a, Settings body) {
        long id = a.id();
        require(a.role().name().equals("FOLLOWER_TRADE"), a.displayName() + " is not a follower account");
        require(a.paperOf() == null, a.displayName() + " is a paper twin: change its broker account, the twin follows");
        boolean daily = dailySwitch(a.tenantId());
        Long twin = jdbc.queryForList("select id from acct.broker_account where paper_of_account_id = ?", Long.class, id)
                .stream().findFirst().orElse(null);
        Map<String, Object> before = details(subject, id);
        Map<String, Object> changed = new LinkedHashMap<>();
        tx.executeWithoutResult(t -> {
            if (body.allocation() != null) {
                double allocation = capital(body.allocation(), "allocation");
                jdbc.update("update acct.broker_account set allocated_capital = ?, updated_at = now() where id = ?", allocation, id);
                changed.put("allocation", allocation);
            }
            if (body.equityMode() != null) {
                EquityMode m = parse(EquityMode.class, body.equityMode(), "equity mode");
                jdbc.update("update acct.broker_account set equity_mode = ?, updated_at = now() where id = ?", m.name(), id);
                changed.put("equityMode", m.name());
            }
            if (Boolean.TRUE.equals(body.clearDailyLossLimit())) {
                jdbc.update("update acct.broker_account set daily_loss_limit = null, updated_at = now() where id = ?", id);
                changed.put("dailyLossLimit", "risk file %");
            } else if (body.dailyLossLimit() != null) {
                double allocation = body.allocation() != null ? body.allocation() : a.allocatedCapital();
                Double loss = lossLimit(body.dailyLossLimit(), allocation);
                jdbc.update("update acct.broker_account set daily_loss_limit = ?, updated_at = now() where id = ?", loss, id);
                changed.put("dailyLossLimit", loss);
            }
            if (body.sizeStepPct() != null && body.sizeStepPct() != a.sizeStepPct()) {
                double step = body.sizeStepPct();
                require(step >= 0 && step <= 100, "size: 0 (one lot an entry) to 100 (full size)");
                if (step > 0 && (a.tradeMode() == TradeMode.LIVE || daily)) {
                    com.autotrade.execution.FollowerRisk risk;
                    try {
                        risk = com.autotrade.execution.FollowerRisk.load(java.nio.file.Path.of(a.riskFile()));
                    } catch (RuntimeException e) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "risk file " + a.riskFile()
                                + " not readable");
                    }
                    require(risk.live() == null || risk.live().maxLotsPerOrder() > 1, a.displayName() + " trades LIVE "
                            + "on " + risk.version() + ", one lot an entry: full size needs a risk file that sizes LIVE "
                            + "from the allocation (follower-risk v11)");
                }
                jdbc.update("update acct.broker_account set size_step_pct = ?, updated_at = now() where id = ?", step, id);
                changed.put("sizeStepPct", step);
            }
            if (body.mode() != null) {
                require(!daily, "a member's account trades by the day's PAPER/LIVE switch, not a mode of its own");
                TradeMode m = parse(TradeMode.class, body.mode(), "mode");
                require(m != TradeMode.LIVE, "LIVE is not switched here (a separate, explicit step)");
                require(a.brokerType() != BrokerType.PAPER || m == TradeMode.PAPER, "a PAPER broker account trades PAPER only");
                int rows = jdbc.update("update acct.broker_account set trade_mode = ?, updated_at = now() where id = ? "
                        + "and not live_trading_enabled", m.name(), id);
                require(rows == 1, a.displayName() + " is LIVE: use its LIVE switch to leave LIVE");   // code review 3 Nov
                changed.put("mode", m.name());
            }
            if (body.enabled() != null) {
                // code review 3 Nov 2026: a disabled account gets no turns, so its open positions would get no exits,
                // stop bookings or reconciliation (only the broker stop and MIS square-off would be left)
                if (body.enabled()) {
                    Object client = before.get("clientId");
                    if (!a.enabled() && client != null) {
                        sameClient(a.tenantId(), a.brokerType(), client.toString(), id);       // back on: still unique
                    }
                    jdbc.update("update acct.broker_account set enabled = true, updated_at = now() where id = ?", id);
                } else {
                    // review 19 Nov 2026: open positions, orders still working at the broker and entries not yet done, on
                    // the account or its paper twin, checked in the update itself (an entry that fills after a disable
                    // would get no turns: no exits, no stop bookings, no reconciliation)
                    int rows = jdbc.update("update acct.broker_account set enabled = false, updated_at = now() where id = ? "
                            + "and not exists (select 1 from acct.broker_account x where (x.id = ? or x.paper_of_account_id = ?) "
                            + "and " + exposed("x.id") + ")", id, id, id);
                    require(rows == 1, a.displayName() + " holds open positions, orders still working at the broker or "
                            + "entries not yet done (or its paper twin does): flatten it first, or engage its kill switch to "
                            + "stop new entries");
                }
                if (body.enabled() && !a.enabled()) {
                    // switched back on: it follows from now, not the entries it missed while off (code review 29 Oct)
                    jdbc.update("update acct.strategy_subscription set enabled_at = now() where broker_account_id = ? "
                            + "and enabled", id);
                }
                changed.put("enabled", body.enabled());
            }
            if (body.clientId() != null) {
                String clientId = clientId(a.brokerType(), body.clientId());
                require(clientId != null, "client id: required");
                sameClient(a.tenantId(), a.brokerType(), clientId, id);         // review 19 Nov 2026: every workspace
                Integer sessions = jdbc.queryForObject("select count(*) from acct.broker_session where broker_account_id = ? "
                        + "and status = 'ACTIVE'", Integer.class, id);
                require(sessions == null || sessions == 0 || clientId.equals(before.get("clientId")),
                        "log out first: the account has an ACTIVE session for client " + before.get("clientId"));
                jdbc.update("update acct.broker_account set external_broker_user_id = ?, updated_at = now() where id = ?",
                        clientId, id);
                changed.put("clientId", clientId);
                if (!clientId.equals(before.get("clientId")) && revokeEligibility(a, "client id changed")) {
                    changed.put("liveEligible", false);  // the admin's check was made for the old client (second review)
                }
            }
            if (body.strategies() != null) {
                List<String> wanted = strategyList(body.strategies());
                notOff(wanted);
                // the OFF strategies are not shown, so they are not in the list sent: their subscriptions stay as they are
                // (back as they were when the owner switches them on), and a position held in one keeps its exits
                Set<String> off = off();
                for (String held : jdbc.queryForList("select distinct strategy_id from exec.position where "
                        + "broker_account_id = any(?) and status <> 'CLOSED'", String.class,
                        (Object) (twin == null ? new Long[] {id} : new Long[] {id, twin}))) {
                    if (held.equals(com.autotrade.execution.ManualOrders.STRATEGY)) {
                        continue;                  // a manual position is no subscription: its EXIT is the trader's
                    }
                    // an unsubscribed strategy's EXIT is no longer fanned out to this account (code review 3 Nov 2026)
                    require(wanted.contains(held) || off.contains(held), a.displayName() + " holds an open " + held + " position: keep the "
                            + "strategy until it is closed");
                }
                long group = copyGroup(a.tenantId());
                jdbc.update("update acct.strategy_subscription set enabled = false where broker_account_id = ? "
                        + "and copy_group_id = ? and not (strategy_id = any(?)) and not (strategy_id = any(?))", id, group,
                        wanted.toArray(new String[0]), off.toArray(new String[0]));
                if (!wanted.isEmpty()) {
                    fanOut.subscribe(group, id, wanted, 1.0);
                }
                changed.put("strategies", wanted);
            }
            if (body.underlyings() != null) {
                // V65 (user 1 Dec 2026): the indices this account trades; every index of the set = no choice (null)
                List<String> wanted;
                try {
                    wanted = com.autotrade.execution.AccountIndices.validate(body.underlyings());
                } catch (IllegalArgumentException e) {
                    throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
                }
                jdbc.update("update acct.broker_account set underlyings = ?, updated_at = now() where id = ?",
                        wanted.containsAll(com.autotrade.execution.AccountIndices.ALL) ? null : wanted.toArray(new String[0]),
                        id);
                changed.put("underlyings", wanted);
            }
            if (twin != null) {
                accounts.syncPaperTwin(id);                    // the twin follows every change, in the same transaction
            }
        });
        require(!changed.isEmpty(), "nothing to change");
        Map<String, Object> detail = new LinkedHashMap<>(changed);
        detail.put("before", Map.of("allocation", before.get("allocatedCapital"), "equityMode", before.get("equityMode"),
                "dailyLossLimit", String.valueOf(before.get("dailyLossLimit")), "mode", before.get("mode"),
                "enabled", before.get("enabled"), "sizeStepPct", before.get("sizeStepPct")));
        audit.audit(accounts.byId(id).orElseThrow(), user.subject(), "ACCOUNT_SETTINGS", detail);
        return details(subject, id);
    }

    // ------------------------------------------------------------------------------------------------- helpers

    /**
     * Whose account a new one is: the caller's when they are its OWNER, TRADER or the ADMIN of their own tenant; when they
     * help in a member's workspace (SUPPORT, or ADMIN of a family tenant before V29), the member's (OWNER first, then
     * TRADER, VIEWER, AUDITOR), else the caller.
     */
    private long owner(Access.User user, long tenant) {
        String role = user.roles().get(tenant);
        Integer shared = jdbc.queryForObject("select count(*) from acct.copy_group_share where tenant_id = ?", Integer.class,
                tenant);
        if (!"SUPPORT".equals(role) && !("ADMIN".equals(role) && shared != null && shared > 0)) {
            return user.id();
        }
        return jdbc.queryForList("select app_user_id from acct.tenant_membership where tenant_id = ? and role not in "
                + "('ADMIN', 'SUPPORT') order by case role when 'OWNER' then 0 when 'TRADER' then 1 when 'VIEWER' then 2 "
                + "else 3 end, app_user_id limit 1", Long.class, tenant).stream().findFirst().orElse(user.id());
    }

    /**
     * Takes a real account's LIVE eligibility away (it was checked for its client id and broker app): PAPER-only again,
     * a LIVE day on it back to PAPER; refused while it holds a position or has a working order. False when it was not
     * eligible.
     */
    private boolean revokeEligibility(BrokerAccount a, String why) {
        if (!a.liveTradingEnabled()) {
            return false;
        }
        Integer open = jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? and status <> "
                + "'CLOSED'", Integer.class, a.id());
        require(open == null || open == 0, a.displayName() + " is LIVE-eligible and holds a position: flatten it before "
                + "changing its " + (why.startsWith("client") ? "client id" : "broker app"));
        jdbc.update("update acct.broker_account set trade_mode = 'PAPER', live_trading_enabled = false, updated_at = now() "
                + "where id = ?", a.id());
        new com.autotrade.execution.TradingDay(jdbc.getDataSource()).sessionLost(a, "eligibility");
        audit.audit(a, "execution", "LIVE_ELIGIBLE_OFF", Map.of("reason", why));
        return true;
    }

    record Remove(String confirm) {
    }

    /**
     * Removes an account added by mistake (user, 8 Nov 2026), with its paper twin. Only while neither has any history
     * (a broker session, an order, a position, a ledger day, a kill switch, a day's choice): an account that traded keeps
     * its record and is turned off instead. Its configuration (subscriptions, capital entries, lease) goes with it; its
     * audit rows stay, marked with the removed account's id and name.
     */
    @PostMapping("/api/execution/accounts/{id}/remove")
    Map<String, Object> remove(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                               @RequestBody Remove body) {
        Access.User user = access.user(subject);
        BrokerAccount a = visible(user, id);
        Access.require(user.manages(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant (their Settings page) to remove accounts"
                : "only an OWNER or ADMIN may remove an account");
        require(a.paperOf() == null, a.displayName() + " is a paper twin: remove its broker account, the twin goes with it");
        require(body != null && a.displayName().equals(body.confirm()), "confirm: type the account's name (" + a.displayName()
                + ")");
        String legacy = jdbc.queryForObject("select legacy_account_label from acct.broker_account where id = ?", String.class, id);
        require(legacy == null, a.displayName() + " is set up on the server (" + legacy + "): it is not removed here");
        // 18 Nov 2026: a static IP is real GCP infrastructure (and may be registered at the broker): retire it first
        require(jdbc.queryForObject("select count(*) from acct.broker_egress where broker_account_id = ? and state <> "
                + "'RETIRED'", Integer.class, id) == 0, a.displayName() + " has a static IP: it has to be retired first "
                + "(bin/egress retire, docs/runbooks/static-ip.md)");
        Long twin = jdbc.queryForList("select id from acct.broker_account where paper_of_account_id = ?", Long.class, id)
                .stream().findFirst().orElse(null);
        List<Long> ids = twin == null ? List.of(id) : List.of(id, twin);
        String in = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
        Object[] args = ids.toArray();
        tx.executeWithoutResult(t -> {
            // locked first: a login, a fill or a day's choice racing this waits on the rows (their foreign key checks)
            jdbc.queryForList("select id from acct.broker_account where id in (" + in + ") order by id for update", Long.class,
                    args);
            List<String> history = new ArrayList<>();
            for (String[] check : new String[][] {
                    {"acct.broker_session", "logged in"}, {"exec.trade_intent", "took a signal"},
                    {"exec.order_execution", "sent an order"}, {"exec.position", "held a position"},
                    {"acct.ledger_day", "has a ledger day"}, {"exec.kill_switch", "has a kill switch"},
                    {"acct.trading_day_event", "was a day's broker"}}) {
                Integer n = jdbc.queryForObject("select count(*) from " + check[0] + " where broker_account_id in (" + in + ")",
                        Integer.class, args);
                if (n != null && n > 0) {
                    history.add(check[1]);
                }
            }
            Integer source = jdbc.queryForObject("select count(*) from acct.copy_group where signal_source_account_id in ("
                    + in + ")", Integer.class, args);
            if (source != null && source > 0) {
                history.add("is a copy group's signal source");
            }
            if (!history.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, a.displayName() + " " + String.join(", ", history)
                        + ": it keeps its record; turn it off in Capital & strategies instead");
            }
            // the workspace's default broker moves to another of its broker accounts (none: unset)
            jdbc.update("update acct.tenant t set default_broker_account_id = (select min(x.id) from acct.broker_account x "
                    + "where x.tenant_id = t.id and x.broker_type <> 'PAPER' and x.paper_of_account_id is null and x.id <> ?) "
                    + "where t.id = ? and t.default_broker_account_id in (" + in + ")", concat(id, a.tenantId(), args));
            for (String table : List.of("acct.strategy_subscription", "acct.capital_movement", "exec.account_lease",
                    "acct.broker_egress")) {                      // only a RETIRED row can be left (checked above)
                jdbc.update("delete from " + table + " where broker_account_id in (" + in + ")", args);
            }
            jdbc.update("update exec.audit_log set detail = detail || jsonb_build_object('removedAccountId', broker_account_id, "
                    + "'removedAccountName', ?::text), tenant_id = coalesce(tenant_id, ?), broker_account_id = null "
                    + "where broker_account_id in (" + in + ")", concat(a.displayName(), a.tenantId(), args));
            if (twin != null) {
                jdbc.update("delete from acct.broker_account where id = ?", twin);
            }
            jdbc.update("delete from acct.broker_account where id = ?", id);
        });
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("account", id);
        detail.put("name", a.displayName());
        detail.put("broker", a.brokerType().name());
        detail.put("paperTwin", twin);
        audit.audit(a.tenantId(), null, user.subject(), "ACCOUNT_REMOVED", detail);
        return Map.of("id", id, "removed", true);
    }

    private static Object[] concat(Object first, Object second, Object[] rest) {
        Object[] all = new Object[rest.length + 2];
        all[0] = first;
        all[1] = second;
        System.arraycopy(rest, 0, all, 2, rest.length);
        return all;
    }

    /**
     * One account per broker client (two Kotak rows for V502G in one workspace, user 8 Nov 2026; account-management review
     * 19 Nov 2026: across workspaces too, an admin-workspace and a member-workspace copy of one client would place every
     * LIVE order twice and each would see the other's positions at reconciliation). Refused: the same client on any
     * account of this workspace, or on an enabled real account of any workspace (V50's unique index enforces the latter).
     */
    private void sameClient(long tenant, BrokerType broker, String clientId, Long except) {
        if (broker == BrokerType.PAPER || clientId == null) {
            return;
        }
        List<String> taken = jdbc.queryForList("select a.display_name || ' (' || t.name || ')' from acct.broker_account a "
                + "join acct.tenant t on t.id = a.tenant_id where a.broker_type = ? and upper(a.external_broker_user_id) = ? "
                + "and a.id <> coalesce(?, -1) and a.paper_of_account_id is null and (a.tenant_id = ? or a.enabled)",
                String.class, broker.name(), clientId.toUpperCase(java.util.Locale.ROOT), except, tenant);
        require(taken.isEmpty(), (taken.isEmpty() ? "" : taken.getFirst()) + " already uses " + broker + " client " + clientId
                + ": one account per broker client");
    }

    private boolean dailySwitch(long tenant) {
        return "DAILY_SWITCH".equals(jdbc.queryForList("select trading_control from acct.tenant where id = ?", String.class,
                tenant).stream().findFirst().orElse(null));
    }

    private BrokerAccount visible(Access.User user, long id) {
        return accounts.byId(id).filter(a -> user.sees(a.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
    }

    /**
     * The copy group subscriptions go to, among those the tenant may follow (its own and those shared with it): the
     * worker's configured group, else the only one.
     */
    private long copyGroup(long tenant) {
        String name = properties.copyGroup();
        Long[] followable = accounts.followableCopyGroups(tenant).toArray(new Long[0]);
        List<Long> ids = "*".equals(name) || name.contains(",") ? List.of(followable)
                : jdbc.queryForList("select id from acct.copy_group where id = any(?) and name = ?", Long.class,
                        followable, name);
        if (ids.size() > 1) {                    // several (drills): the live set's group, LIVE-SET, when it is one of them
            List<Long> live = jdbc.queryForList("select id from acct.copy_group where id = any(?) and name = 'LIVE-SET'",
                    Long.class, (Object) ids.toArray(new Long[0]));
            if (live.size() == 1) {
                return live.getFirst();
            }
        }
        require(ids.size() == 1, ids.isEmpty() ? "the tenant has no copy group to follow yet (the owner's is created by the "
                + "first signal-source session and shared with a family member when they are added)"
                : "the tenant may follow several copy groups and none is LIVE-SET");
        return ids.getFirst();
    }

    /**
     * A tenant's active broker app (credential profile) of this broker: the one named, or with no name its only one
     * (16 Nov 2026, A2: one lookup for every broker; the no-name case was Zerodha's only).
     */
    private long profileId(long tenant, BrokerType broker, String name) {
        String named = trimmed(name);
        List<Long> ids = named == null
                ? jdbc.queryForList("select id from acct.broker_credential_profile where tenant_id = ? and broker_type = ? "
                        + "and status = 'ACTIVE'", Long.class, tenant, broker.name())
                : jdbc.queryForList("select id from acct.broker_credential_profile where tenant_id = ? and broker_type = ? "
                        + "and status = 'ACTIVE' and name = ?", Long.class, tenant, broker.name(), named);
        String app = broker == BrokerType.ZERODHA ? "Zerodha" : broker.name();
        if (named != null) {
            require(ids.size() == 1, "no active " + app + " app named " + named + " in this workspace");
        } else {
            require(ids.size() == 1, ids.isEmpty() ? "no active " + app + " app (credential profile) for this tenant"
                    : "several " + app + " apps: choose one");
        }
        return ids.getFirst();
    }

    private static double capital(Double value, String what) {
        require(value != null && value > 0 && value <= MAX_CAPITAL, what + ": a positive amount up to Rs 10 Cr");
        return Math.round(value * 100) / 100.0;
    }

    private static Double lossLimit(Double value, double allocation) {
        if (value == null) {
            return null;
        }
        require(value > 0 && value <= allocation, "daily loss limit: a positive amount, at most the allocation");
        return Math.round(value * 100) / 100.0;
    }

    /** The broker's client id: Zerodha's 2-3 letters then 3-6 digits (AB1234, EWN787), the others' client code (UCC) of letters and digits. */
    static String clientId(BrokerType broker, String value) {
        String v = trimmed(value);
        if (v == null) {
            return null;
        }
        v = v.toUpperCase(Locale.ROOT);
        if (broker == BrokerType.ZERODHA || broker == BrokerType.PAPER) {
            require(CLIENT_ID.matcher(v).matches(), "client id: 2-3 letters then 3-6 digits (e.g. AB1234, EWN787)");
        } else {
            require(UCC.matcher(v).matches(), broker + " client code: 4-12 letters and digits");
        }
        return v;
    }

    static List<String> strategyList(List<String> values) {
        if (values == null) {
            return List.of();
        }
        List<String> out = values.stream().map(AccountAdminController::trimmed).filter(java.util.Objects::nonNull).distinct().toList();
        out.forEach(s -> require(STRATEGY.matcher(s).matches(), "strategy id: " + s));
        return out;
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value, String what) {
        try {
            return Enum.valueOf(type, String.valueOf(value).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, what + ": unknown " + value);
        }
    }

    private static String trimmed(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }
}
