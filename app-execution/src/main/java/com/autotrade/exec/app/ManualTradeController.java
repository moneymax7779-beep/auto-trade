package com.autotrade.exec.app;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountRole;
import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.TradeMode;
import com.autotrade.execution.FollowerRisk;
import com.autotrade.execution.KillSwitches;
import com.autotrade.execution.ManualOrders;

/**
 * The trader's manual BUY CE / BUY PE / EXIT (user, 9 Nov 2026), on follower accounts only ({@link ManualOrders} says
 * what is bought and how):
 * <ul>
 *   <li>{@code GET /api/execution/manual/accounts}: the follower accounts the caller may buy on, with mode and whether
 *       their risk file lets {@code manual} trade LIVE;</li>
 *   <li>{@code GET /api/execution/accounts/{id}/manual/quote?underlying=NIFTY&side=CE}: the contract a buy on the
 *       account would take now (the confirmation shows it; needs a role that may buy there);</li>
 *   <li>{@code GET /api/execution/accounts/{id}/manual/auto-quote?underlying=NIFTY&side=CE}: the one-click choice
 *       (2 Dec 2026): the strike nearest delta 0.55 of ATM +- 2, the lots by risk, its Greeks and reasoning;</li>
 *   <li>{@code POST /api/execution/accounts/{id}/manual/buy} with {@code {"underlying", "side", "symbol", "confirm",
 *       "lots"}}: {@code confirm} "BUY" ("BUY LIVE" on a LIVE account), {@code symbol} the contract the trader confirmed
 *       from the auto-quote (refused when the choice moved since), {@code lots} the confirmed lots (never more than the
 *       choice allows now; null = 1);</li>
 *   <li>{@code POST /api/execution/accounts/{id}/manual/exit} with {@code {"underlying", "confirm": "EXIT"}}: cancels a
 *       manual buy not yet sent and sells the index's manual position (no underlying: every index);</li>
 *   <li>{@code GET /api/execution/accounts/{id}/manual}: today's manual buys with their order states and positions.</li>
 * </ul>
 * Buying needs a role that may act; EXIT is open to SUPPORT as the per-position Exit is ({@link Access.User#emergency}).
 * A refusal is a 409 with the reason.
 */
@RestController
class ManualTradeController {

    private final Access access;
    private final AccountStore accounts;
    private final KillSwitches kills;
    private final ExecutionService service;
    private final JdbcTemplate jdbc;

    ManualTradeController(Access access, DataSource dataSource, ExecutionService service) {
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.kills = new KillSwitches(dataSource);
        this.service = service;
        this.jdbc = new JdbcTemplate(dataSource);
    }

    @GetMapping("/api/execution/manual/accounts")
    List<Map<String, Object>> manualAccounts(@RequestHeader(value = Access.HEADER, required = false) String subject) {
        Access.User user = access.user(subject);
        List<Map<String, Object>> out = new ArrayList<>();
        for (long tenant : user.tenants()) {
            for (BrokerAccount a : accounts.ofTenant(tenant)) {
                if (a.role() != AccountRole.FOLLOWER_TRADE || !a.enabled()) {
                    continue;
                }
                out.add(view(user, a));
            }
        }
        return out;
    }

    @GetMapping("/api/execution/accounts/{id}/manual/quote")
    Map<String, Object> quote(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                              @RequestParam String underlying, @RequestParam String side) {
        Access.User user = access.user(subject);
        BrokerAccount a = account(user, id, false);
        try {
            return pick(service.manualQuote(a.id(), underlying, side));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    /**
     * The one-click BUY's automatic choice (2 Dec 2026): the strike by delta, the lots by risk, with the reasoning the
     * confirmation shows. Its own path (review 2 Dec 2026): the chart-order ticket reads {@code /manual/quote} for the
     * spot and lot size and must not be refused for this choice's sizing.
     */
    @GetMapping("/api/execution/accounts/{id}/manual/auto-quote")
    Map<String, Object> autoQuote(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                  @PathVariable long id, @RequestParam String underlying, @RequestParam String side) {
        Access.User user = access.user(subject);
        BrokerAccount a = account(user, id, false);
        try {
            return auto(service.manualAutoQuote(a.id(), underlying, side));
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    /** {@code lots}: the lots the trader confirmed (the automatic choice's; null = 1). */
    record Buy(String underlying, String side, String symbol, String confirm, Integer lots) {

        /** Without lots: one lot. */
        Buy(String underlying, String side, String symbol, String confirm) {
            this(underlying, side, symbol, confirm, null);
        }
    }

    @PostMapping("/api/execution/accounts/{id}/manual/buy")
    Map<String, Object> buy(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                            @RequestBody Buy b) {
        Access.User user = access.user(subject);
        BrokerAccount a = account(user, id, false);
        String expected = a.tradeMode() == TradeMode.LIVE ? "BUY LIVE" : "BUY";
        Access.require(expected.equals(b.confirm()), "confirm with \"" + expected + "\"");
        try {
            ManualOrders.Placed placed = service.manualAutoBuy(a.id(), b.underlying(), b.side(), b.symbol(),
                    b.lots() == null ? 1 : b.lots(), user.subject());
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("account", a.displayName());
            out.put("mode", placed.mode());
            out.put("intentId", placed.intentId());
            out.put("quantity", placed.quantity());
            out.putAll(pick(placed.pick()));
            return out;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, e.getMessage());
        }
    }

    record Exit(String underlying, String confirm) {
    }

    @PostMapping("/api/execution/accounts/{id}/manual/exit")
    Map<String, Object> exit(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                             @RequestBody Exit e) throws Exception {
        Access.User user = access.user(subject);
        Access.require("EXIT".equals(e.confirm()), "confirm with \"EXIT\"");
        BrokerAccount a = account(user, id, true);
        try {
            return Map.of("account", a.displayName(), "result", service.manualExit(a.id(), e.underlying(),
                    user.subject()));
        } catch (IllegalArgumentException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, ex.getMessage());
        }
    }

    @GetMapping("/api/execution/accounts/{id}/manual")
    Map<String, Object> today(@RequestHeader(value = Access.HEADER, required = false) String subject,
                              @PathVariable long id) {
        Access.User user = access.user(subject);
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
        Map<String, Object> out = view(user, a);
        out.put("killSwitch", kills.engaged(a, ManualOrders.STRATEGY, null));
        out.put("orders", service.manualToday(a.id()));
        return out;
    }

    private Map<String, Object> view(Access.User user, BrokerAccount a) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("id", a.id());
        v.put("name", a.displayName());
        v.put("broker", a.brokerType().name());
        v.put("mode", a.tradeMode().name());
        v.put("liveSwitch", a.liveTradingEnabled());
        v.put("canBuy", user.mayAct(a.tenantId()));
        v.put("canExit", user.emergency(a.tenantId()));
        String why = null;
        if (a.tradeMode() == TradeMode.LIVE) {
            try {
                // the follower's own LIVE gates (7 Dec 2026), so an enabled button is never a buy refused with
                // LIVE_STRATEGY: the file's LIVE limits, OFF, the manual day loss (9 Dec 2026: not the account's chosen
                // LIVE strategies, which choose the system's trades)
                why = ManualOrders.liveRefusal(jdbc.getDataSource(), a, FollowerRisk.load(Path.of(a.riskFile())),
                        service.day());
            } catch (RuntimeException e) {
                why = "its risk file cannot be read: " + e.getMessage();
            }
            if (!a.liveTradingEnabled()) {
                why = "its LIVE switch is off";
            }
        }
        v.put("liveBlocked", why);
        // a DAILY_SWITCH workspace's account that does not take entries now: shown before the trader clicks
        v.put("blocked", new ManualOrders(jdbc.getDataSource()).notEntryTarget(a, service.day()));
        v.put("lots", ManualOrders.LOTS);
        v.put("open", jdbc.queryForList("select id, underlying, option_side side, symbol, quantity_open quantity, "
                + "average_entry entry from exec.position where broker_account_id = ? and strategy_id = ? and status <> "
                + "'CLOSED' and quantity_open > 0 order by opened_at", a.id(), ManualOrders.STRATEGY));
        return v;
    }

    private BrokerAccount account(Access.User user, long id, boolean emergency) {
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no account " + id));
        Access.require(emergency ? user.emergency(a.tenantId()) : user.mayAct(a.tenantId()), user.support(a.tenantId())
                ? "SUPPORT needs the member's grant for this" : "read-only role for this account");
        return a;
    }

    /** The automatic choice for the confirmation card: the contract, its Greeks, the lots and why. */
    private static Map<String, Object> auto(ManualOrders.AutoPick a) {
        Map<String, Object> out = pick(a.pick());
        ManualOrders.Greeks g = a.chosenGreeks();
        out.put("lots", a.lots());
        out.put("quantity", (long) a.lots() * a.pick().chosen().lotSize());
        out.put("cost", Math.round(a.lots() * a.pick().chosen().ask() * a.pick().chosen().lotSize()));
        out.put("riskPerLot", Math.round(a.riskPerLot()));
        out.put("risk", Math.round(a.lots() * a.riskPerLot()));
        out.put("riskBudget", Math.round(a.riskBudget()));
        out.put("riskPct", a.riskPct());
        out.put("capital", Math.round(a.capital()));
        out.put("sizing", a.sizing());
        out.put("warnings", a.warnings());                    // user 9 Dec 2026: why the turn would refuse it, before the click
        out.put("stopPct", ManualOrders.STOP_PCT);
        out.put("targetDelta", ManualOrders.TARGET_DELTA);
        out.put("delta", finite(g.delta()));
        out.put("gamma", finite(g.gamma()));
        out.put("iv", finite(g.iv()));
        out.put("thetaPerLotPerDay", Double.isFinite(g.thetaPerDay())
                ? Math.round(g.thetaPerDay() * a.pick().chosen().lotSize()) : null);
        out.put("zeroDte", a.pick().chosen().expiry().equals(a.pick().spotAt().atZone(java.time.ZoneId.of("Asia/Kolkata"))
                .toLocalDate()));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (ManualOrders.Candidate c : a.pick().candidates()) {
            ManualOrders.Greeks cg = a.greeks().getOrDefault(c.token(), ManualOrders.Greeks.NONE);
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("symbol", c.symbol());
            r.put("strike", c.strike());
            r.put("ask", c.ask());
            r.put("spreadPct", Double.isNaN(c.spreadPct()) ? null : c.spreadPct());
            r.put("delta", finite(cg.delta()));
            r.put("iv", finite(cg.iv()));
            r.put("refusal", c.refusal());
            r.put("chosen", c.token() == a.pick().chosen().token());
            rows.add(r);
        }
        out.put("strikes", rows);
        return out;
    }

    private static Double finite(double v) {
        return Double.isFinite(v) ? Math.round(v * 10_000) / 10_000.0 : null;
    }

    private static Map<String, Object> pick(ManualOrders.Pick p) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("underlying", p.underlying());
        out.put("side", p.side());
        out.put("spot", Math.round(p.spot() * 100) / 100.0);
        out.put("symbol", p.chosen().symbol());
        out.put("strike", p.chosen().strike());
        out.put("expiry", p.chosen().expiry().toString());
        out.put("lotSize", p.chosen().lotSize());
        out.put("bid", p.chosen().bid());
        out.put("ask", p.chosen().ask());
        out.put("spreadPct", Double.isNaN(p.chosen().spreadPct()) ? null : p.chosen().spreadPct());
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (ManualOrders.Candidate c : p.candidates()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("symbol", c.symbol());
            m.put("strike", c.strike());
            m.put("bid", c.bid());
            m.put("ask", c.ask());
            m.put("spreadPct", Double.isNaN(c.spreadPct()) ? null : c.spreadPct());
            m.put("refusal", c.refusal());
            candidates.add(m);
        }
        out.put("candidates", candidates);
        return out;
    }
}
