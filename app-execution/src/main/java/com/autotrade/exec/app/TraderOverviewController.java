package com.autotrade.exec.app;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.autotrade.account.AccountRole;
import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.account.CapitalPolicy;
import com.autotrade.account.TradeMode;
import com.autotrade.execution.FollowerRisk;

/**
 * The trader's Overview (user 10 Dec 2026: "should we show the Overview page for trader with LIVE and PAPER trades, right
 * now trader user doesn't have anything like this"): every trading account the signed-in person sees, real money first,
 * in one read.
 * <ul>
 * <li><b>Money now</b>, per book (LIVE entries, PAPER entries; never added together): realised today, open P&amp;L at
 * the bid, the worst case at the stops; capital and the broker's free funds as last read today.</li>
 * <li><b>Risk now</b>: the account's daily loss limit (its own, else the risk file's % of its equity) against the day as
 * the account's turn counts it ({@code FollowerSimulator.dailyLossStop}: trades closed today in any mode, plus each open
 * position at the bid on what is still open), and the worst case: those closed trades plus every open position at its
 * working broker stop (never better than the bid: a gapped stop-limit) or at nothing (the whole premium) without one.
 * In a DAILY_SWITCH workspace with its own limit, that limit too ({@code workspaces}).</li>
 * <li><b>Signals vs you</b>: each strategy entry signal that reached the account today and what happened: taken (your
 * result beside the signal's own, on the signal's reference prices at your entry quantity) or refused, with the reason
 * the engine wrote.</li>
 * <li><b>History</b>: net per day of closed trades, LIVE and PAPER apart.</li>
 * </ul>
 * Read-only: exits go through the existing exit endpoints; each open position says whether its buttons may send
 * ({@code exitable}: the account's turn routes that book now and the broker still holds it). A signal's result is on its
 * reference prices (what the strategy saw when it decided), not a fill. One account that cannot be read gets an error
 * card; the others are shown.
 */
@RestController
class TraderOverviewController {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    /** Strategy ids of the trader's own orders (manual buy, chart lines, the admin desk): "yours", not a signal's. */
    static final Set<String> HAND = Set.of(com.autotrade.execution.ManualOrders.STRATEGY,
            com.autotrade.execution.ChartLineStore.STRATEGY, com.autotrade.execution.DeskOrders.STRATEGY);
    static final int MAX_DAYS = 120;

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final LiveBookController books;
    private final com.autotrade.execution.TradingDay tradingDay;
    private Clock clock = Clock.system(IST);
    private static final java.util.Map<String, FollowerRisk> RISKS = new java.util.concurrent.ConcurrentHashMap<>();
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(TraderOverviewController.class);

    TraderOverviewController(Access access, DataSource dataSource, LiveBookController books) {
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.books = books;
        this.tradingDay = new com.autotrade.execution.TradingDay(dataSource);
    }

    /** Tests: a fixed day. */
    TraderOverviewController withClock(Clock clock) {
        this.clock = clock;
        return this;
    }

    @GetMapping("/api/execution/overview")
    Map<String, Object> overview(@RequestHeader(value = Access.HEADER, required = false) String subject,
                                 @RequestParam(defaultValue = "30") int days) {
        Access.User user = access.user(subject);
        int window = Math.max(1, Math.min(days, MAX_DAYS));
        LocalDate today = LocalDate.now(clock);
        List<Long> tenants = user.tenants();
        Map<Long, String> names = new HashMap<>();
        List<BrokerAccount> shown = new ArrayList<>();
        for (long tenant : tenants) {
            names.put(tenant, jdbc.queryForList("select name from acct.tenant where id = ?", String.class, tenant)
                    .stream().findFirst().orElse(""));
            for (BrokerAccount a : accounts.ofTenant(tenant)) {
                // a disabled account still shows while it holds a position: open money is never hidden
                if (a.role() == AccountRole.FOLLOWER_TRADE && (a.enabled() || holdsOpen(a.id()))) {
                    shown.add(a);
                }
            }
        }
        // real money first (a LIVE account), then by workspace and name
        shown.sort(Comparator.comparing((BrokerAccount a) -> a.tradeMode() != TradeMode.LIVE)
                .thenComparing(a -> names.getOrDefault(a.tenantId(), ""), String.CASE_INSENSITIVE_ORDER)
                .thenComparing(BrokerAccount::displayName, String.CASE_INSENSITIVE_ORDER));
        List<Map<String, Object>> out = new ArrayList<>();
        for (BrokerAccount a : shown) {
            Map<String, Object> card;
            try {
                card = account(user, a, today, window);
            } catch (RuntimeException e) {
                // one account that cannot be read (a quote, a row) never takes the others' cards with it
                log.warn("overview: account {} could not be read", a.id(), e);
                card = new LinkedHashMap<>();
                card.put("id", a.id());
                card.put("name", a.displayName());
                card.put("mode", a.tradeMode().name());
                card.put("broker", a.brokerType().name());
                card.put("error", "could not be read just now; it is tried again on the next refresh");
            }
            if (tenants.size() > 1) {
                card.put("workspace", names.get(a.tenantId()));    // the platform admin sees several workspaces' accounts
            }
            out.add(card);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("day", today.toString());
        body.put("days", window);
        body.put("workspaces", memberLimits(tenants, names, out, today));
        body.put("accounts", out);
        return body;
    }

    /**
     * A DAILY_SWITCH workspace's own loss limit (acct.tenant.daily_loss_limit, set on Today), which the engine checks on
     * top of each account's: the workspace's LIVE day, every broker together (FollowerSimulator.dailyLossStop):
     * closed LIVE trades plus the open LIVE positions at the bid. Its worst case takes those at their stops.
     */
    private List<Map<String, Object>> memberLimits(List<Long> tenants, Map<Long, String> names,
                                                   List<Map<String, Object>> cards, LocalDate today) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (long tenant : tenants) {
            if (!tradingDay.dailySwitch(tenant)) {
                continue;
            }
            Double limit = tradingDay.dailyLossLimit(tenant);
            if (limit == null || !(limit > 0)) {
                continue;
            }
            double closed = tradingDay.liveNet(tenant, today), open = 0, atStops = 0;
            for (Map<String, Object> c : cards) {
                if (!Long.valueOf(tenant).equals(tenantOf(c)) || !(c.get("books") instanceof List<?> books)) {
                    continue;
                }
                for (Object o : books) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> b = (Map<String, Object>) o;
                    if (!"LIVE".equals(b.get("mode"))) {
                        continue;
                    }
                    for (Map<String, Object> p : openRows(b)) {
                        open += num(p.get("pnl"));
                        atStops += num(p.get("atStop"));
                    }
                }
            }
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("tenantId", tenant);
            w.put("name", names.get(tenant));
            w.put("lossLimit", round(limit));
            w.put("liveDay", round(closed + open));
            w.put("worstCase", round(closed + atStops));
            w.put("room", round(limit + closed + atStops));
            out.add(w);
        }
        return out;
    }

    private Long tenantOf(Map<String, Object> card) {
        Object t = card.get("tenantId");
        return t == null ? null : ((Number) t).longValue();
    }

    private Map<String, Object> account(Access.User user, BrokerAccount a, LocalDate today, int window) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", a.id());
        out.put("tenantId", a.tenantId());
        out.put("name", a.displayName());
        out.put("broker", a.brokerType().name());
        out.put("mode", a.tradeMode().name());
        out.put("enabled", a.enabled());
        String mirrorOf = LiveBookController.mirrorOf(jdbc, a.id());
        out.put("mirror", mirrorOf != null);
        out.put("canExit", user.mayExit(a.tenantId()));
        out.put("reasonRequired", user.byAdmin(a.tenantId()));
        if (mirrorOf != null) {
            // a mirror of an engine session (V49): its trades only; the session holds its open positions and its limits
            Map<String, Object> b = trimmed(books.liveBook(user.subject(), a.id(), 1), "PAPER", today, false);
            out.put("books", List.of(b));
            out.put("killSwitches", List.of());
            out.put("signals", List.of());
            out.put("history", List.of());
            return out;
        }

        // equity as the account's turn sizes from, and its daily loss limit
        double equity = CapitalPolicy.equity(a, accounts.capitalMovements(a.id(), today),
                realisedNetSince(a.id(), a.equityFrom(), today));
        out.put("capital", round(equity));
        Double own = jdbc.queryForObject("select daily_loss_limit::float8 from acct.broker_account where id = ?",
                Double.class, a.id());
        FollowerRisk risk = risk(a.riskFile());
        Double lossLimit = null;
        String limitFrom = null;
        if (own != null && own > 0) {
            lossLimit = own;
            limitFrom = "account";
        } else if (risk != null) {
            double pct = risk.limits().dailyLossPct();
            lossLimit = equity * pct / 100;
            limitFrom = String.format("%s %% of capital", trim(pct));
        }
        out.put("lossLimit", lossLimit == null ? null : round(lossLimit));
        out.put("lossLimitFrom", limitFrom);
        // from follower-risk v11 the limit counts open positions and, reached, sells them; before, new entries stop only
        out.put("limitSellsOpen", risk != null && risk.dailyLossCountsOpen());
        if (a.brokerType() != BrokerType.PAPER) {
            out.put("funds", funds(a.id(), today));
        }

        // the books: a PAPER account's PAPER entries; a broker account's LIVE ones and, when it has any in the window or
        // is in PAPER mode now, its PAPER ones. Exits go only where the account's turn routes them now (an entry made
        // PAPER on an account trading LIVE is refused at exit: FollowerSimulator.routeMismatch)
        String route = a.brokerType() == BrokerType.PAPER ? "PAPER" : a.tradeMode().name();
        List<Map<String, Object>> bookList = new ArrayList<>();
        if (a.brokerType() == BrokerType.PAPER) {
            bookList.add(trimmed(books.book(user, a, 1, "PAPER"), "PAPER", today, "PAPER".equals(route)));
        } else {
            bookList.add(trimmed(books.book(user, a, 1, "LIVE"), "LIVE", today, "LIVE".equals(route)));
            if (a.tradeMode() != TradeMode.LIVE || hasEntries(a.id(), "PAPER", window)) {
                bookList.add(trimmed(books.book(user, a, 1, "PAPER"), "PAPER", today, "PAPER".equals(route)));
            }
        }
        out.put("books", bookList);
        Object kills = bookList.getFirst().get("killSwitches");
        out.put("killSwitches", kills == null ? List.of() : kills);

        // the account's day as its turn counts it against the limit (FollowerSimulator.dailyLossStop): its trades closed
        // today, whatever their mode, plus each open position at the bid on what is still open (a partial sale of an
        // open position counts once the position closes)
        double closed = engineClosedNet(a.id(), today), openPnl = 0, atStops = 0, booked = 0;
        int unprotected = 0, unpriced = 0;
        for (Map<String, Object> b : bookList) {
            booked += num(b.get("bookedOnOpen"));
            for (Map<String, Object> p : openRows(b)) {
                openPnl += num(p.get("pnl"));
                atStops += num(p.get("atStop"));
                if (!Boolean.TRUE.equals(p.get("stopWorking"))) {
                    unprotected++;
                }
                if (p.get("pnl") == null) {
                    unpriced++;
                }
            }
        }
        Map<String, Object> day = new LinkedHashMap<>();
        day.put("realised", round(closed));
        day.put("bookedOnOpen", round(booked));
        day.put("open", round(openPnl));
        day.put("net", round(closed + openPnl));
        day.put("worstCase", round(closed + atStops));
        day.put("room", lossLimit == null ? null : round(lossLimit + closed + atStops));
        day.put("unprotected", unprotected);
        day.put("unpriced", unpriced);
        out.put("today", day);

        out.put("signals", signals(a, today, bookList));
        out.put("history", history(a.id(), today, window));
        return out;
    }

    /**
     * One book with only today's closed trades (each marked the strategy's or the trader's own), each open position's
     * value at its stop ({@code atStop}) and whether the exit buttons may send ({@code exitable}), and the book's own day.
     */
    private static Map<String, Object> trimmed(Map<String, Object> book, String mode, LocalDate today, boolean routed) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("mode", mode);
        b.put("killSwitches", book.get("killSwitches"));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = book.get("summary") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        double booked = num(summary.get("bookedOnOpen"));
        List<Map<String, Object>> open = new ArrayList<>();
        double openPnl = 0, atStops = 0;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawOpen = (List<Map<String, Object>>) book.getOrDefault("open", List.of());
        for (Map<String, Object> p : rawOpen) {
            Map<String, Object> row = new LinkedHashMap<>(p);
            double entry = num(p.get("entry")), qty = num(p.get("quantity"));
            Double bid = p.get("bid") == null ? null : num(p.get("bid"));
            double at;
            if (Boolean.TRUE.equals(p.get("stopWorking")) && p.get("stop") != null) {
                // a stop-limit the market fell through (STOP_GAPPED) sells below its trigger: never better than the bid
                double stop = num(p.get("stop"));
                at = ((bid == null ? stop : Math.min(stop, bid)) - entry) * qty;
            } else {
                at = -entry * qty;                                   // no working stop: the premium is what can be lost
            }
            row.put("atStop", round(at));
            row.put("yours", HAND.contains(String.valueOf(p.get("strategy"))));
            // a position the broker no longer holds (sold by hand outside the app) is booked, never sold again
            row.put("exitable", routed && p.get("notAtBroker") == null);
            open.add(row);
            openPnl += num(p.get("pnl"));
            atStops += at;
        }
        b.put("open", open);
        List<Map<String, Object>> closed = new ArrayList<>();
        double bot = 0, hand = 0;
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> all = (List<Map<String, Object>>) book.getOrDefault("closed", List.of());
        String day = today.toString();
        for (Map<String, Object> c : all) {
            Object at = c.get("closed");
            if (at == null || !at.toString().startsWith(day)) {
                continue;
            }
            boolean yours = HAND.contains(String.valueOf(c.get("strategy")));
            Map<String, Object> row = new LinkedHashMap<>(c);
            row.put("yours", yours);
            closed.add(row);
            if (yours) {
                hand += num(c.get("net"));
            } else {
                bot += num(c.get("net"));
            }
        }
        b.put("closed", closed);
        b.put("botNet", round(bot));
        b.put("handNet", round(hand));
        b.put("realised", round(bot + hand));
        b.put("bookedOnOpen", round(booked));
        b.put("openPnl", round(openPnl));
        b.put("worstCase", round(bot + hand + atStops));
        return b;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> openRows(Map<String, Object> book) {
        return (List<Map<String, Object>>) book.getOrDefault("open", List.of());
    }

    /**
     * Today's strategy entry signals that reached the account (an entry intent), oldest first, each with what became of
     * it and the signal's own result on its reference prices: its exit decision for the same contract, or still holding.
     * The comparison is on the entry leg only: a position with adds (more bought than the entry filled) shows both
     * results but no difference.
     */
    private List<Map<String, Object>> signals(BrokerAccount a, LocalDate today, List<Map<String, Object>> bookList) {
        // the positions the books priced, by their entry intent: closed (net, quantity, exit) and open (P&L at the bid)
        Map<Long, Map<String, Object>> byIntent = new HashMap<>();
        for (Map<String, Object> b : bookList) {
            for (String k : List.of("open", "closed")) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> rows = (List<Map<String, Object>>) b.getOrDefault(k, List.of());
                for (Map<String, Object> r : rows) {
                    if (r.get("entryIntent") != null) {
                        byIntent.putIfAbsent(((Number) r.get("entryIntent")).longValue(), r);
                    }
                }
            }
        }
        String exitOf = "from exec.signal_decision x where x.copy_group_id = d.copy_group_id "
                + "and x.session_date = d.session_date and x.strategy_id = d.strategy_id "
                + "and x.instrument_token = d.instrument_token and x.action = 'EXIT' and x.decided_at >= d.decided_at "
                + "and x.reference_price > 0 order by x.decided_at, x.id limit 1";
        List<Map<String, Object>> rows = jdbc.queryForList("select i.id, i.strategy_id, i.underlying, i.option_side, "
                + "i.symbol, i.execution_mode, i.state, i.reject_code, i.reject_reason, d.decided_at, "
                + "d.reference_price entry_ref, d.lot_size, "
                + "(select x.reference_price " + exitOf + ") exit_ref, (select x.decided_at " + exitOf + ") exit_at, "
                + "(select coalesce(sum(o.quantity_filled), 0) from exec.order_execution o where o.broker_account_id = "
                + "i.broker_account_id and o.trade_intent_id = i.id and o.role = 'ENTRY') entry_filled "
                + "from exec.trade_intent i join exec.trade_batch b on b.id = i.trade_batch_id "
                + "join exec.signal_decision d on d.id = b.signal_decision_id "
                + "where i.tenant_id = ? and i.broker_account_id = ? and i.action = 'ENTER' and d.session_date = ? "
                + "and i.created_at >= ? and i.execution_mode in ('LIVE', 'PAPER') and i.strategy_id <> all(?) "
                + "order by d.decided_at, i.id", a.tenantId(), a.id(), Date.valueOf(today),
                Timestamp.from(today.atStartOfDay(IST).toInstant()), HAND.toArray(String[]::new));
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            long intentId = ((Number) r.get("id")).longValue();
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("intentId", intentId);
            s.put("at", ist((Timestamp) r.get("decided_at")));
            s.put("strategy", r.get("strategy_id"));
            s.put("underlying", r.get("underlying"));
            s.put("side", r.get("option_side"));
            s.put("symbol", r.get("symbol"));
            s.put("mode", r.get("execution_mode"));
            Double entryRef = positive(r.get("entry_ref"));
            Double exitRef = positive(r.get("exit_ref"));
            int lotSize = r.get("lot_size") == null ? 0 : ((Number) r.get("lot_size")).intValue();
            s.put("signalEntry", entryRef);
            s.put("signalExit", exitRef);
            s.put("signalExitAt", ist((Timestamp) r.get("exit_at")));
            Double points = entryRef != null && exitRef != null ? exitRef - entryRef : null;
            s.put("signalPoints", points == null ? null : round(points));
            s.put("signalPerLot", points == null || lotSize <= 0 ? null : round(points * lotSize));
            String state = (String) r.get("state");
            Map<String, Object> p = byIntent.get(intentId);
            long entryFilled = r.get("entry_filled") == null ? 0 : ((Number) r.get("entry_filled")).longValue();
            if (p != null) {
                s.put("outcome", "TAKEN");
                s.put("positionId", p.get("id"));
                s.put("entry", p.get("entry"));
                s.put("quantity", entryFilled > 0 ? entryFilled : ((Number) p.get("quantity")).longValue());
                boolean closed = p.get("closed") != null;
                s.put("open", !closed);
                if (closed) {
                    s.put("exit", p.get("exit"));
                    s.put("exitReason", p.get("exitReason"));
                    s.put("yourNet", p.get("net"));
                    s.put("yourGross", p.get("gross"));
                } else {
                    s.put("yourOpen", p.get("pnl"));
                }
                if (points != null && entryFilled > 0) {
                    s.put("signalAtYourSize", round(points * entryFilled));
                }
                long bought = p.get("quantity") == null ? 0 : ((Number) p.get("quantity")).longValue();
                boolean adds = closed && bought > entryFilled;
                s.put("adds", adds);
                if (closed && !adds && points != null && entryFilled > 0 && p.get("gross") != null) {
                    // gross against gross: the signal's result has no charges either
                    s.put("difference", round(num(p.get("gross")) - points * entryFilled));
                }
            } else if ("REJECTED".equals(state)) {
                s.put("outcome", "REFUSED");
                s.put("code", r.get("reject_code"));
                s.put("reason", r.get("reject_reason"));
            } else if ("RECONCILIATION_REQUIRED".equals(state)) {
                // the order's fate is not known: it may be filled at the broker
                s.put("outcome", "UNKNOWN");
                s.put("code", state);
                s.put("reason", r.get("reject_reason"));
            } else if ("CREATED".equals(state) || "VALIDATED".equals(state) || "EXECUTING".equals(state)) {
                s.put("outcome", "WORKING");
            } else {
                // executed without a position (an order that did not fill), skipped, failed, cancelled
                s.put("outcome", "NOT_TAKEN");
                s.put("code", r.get("reject_code") != null ? r.get("reject_code") : state);
                s.put("reason", r.get("reject_reason"));
            }
            out.add(s);
        }
        return out;
    }

    /** The account's trades closed today as its turn adds them up (FollowerSimulator.realisedNet: every mode). */
    private double engineClosedNet(long accountId, LocalDate today) {
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and closed_at >= ? and closed_at < ?", Double.class,
                accountId, start(today), start(today.plusDays(1)));
        return net == null ? 0 : net;
    }

    /** A risk file read once (they are versioned: a change is a new file); null when it cannot be read. */
    private static FollowerRisk risk(String file) {
        if (file == null) {
            return null;
        }
        FollowerRisk cached = RISKS.get(file);
        if (cached != null) {
            return cached;
        }
        try {
            FollowerRisk r = FollowerRisk.load(java.nio.file.Path.of(file));
            RISKS.put(file, r);
            return r;
        } catch (RuntimeException e) {
            return null;                    // a test account, a moved file: the limit is not known here; the turn reads it
        }
    }

    private static Double positive(Object v) {
        return v == null || !(((Number) v).doubleValue() > 0) ? null : ((Number) v).doubleValue();
    }

    /** Net per IST day of the account's closed trades over the window, LIVE and PAPER apart, oldest first. */
    private List<Map<String, Object>> history(long accountId, LocalDate today, int window) {
        List<Map<String, Object>> rows = jdbc.queryForList("select (p.closed_at at time zone 'Asia/Kolkata')::date d, "
                + "i.execution_mode m, count(*) n, sum(p.realised_gross - coalesce(p.charges, 0)) net "
                + "from exec.position p join exec.trade_intent i on i.id = p.entry_trade_intent_id "
                + "where p.broker_account_id = ? and p.status = 'CLOSED' and i.execution_mode in ('LIVE', 'PAPER') "
                + "and p.closed_at >= ? and p.closed_at < ? group by 1, 2 order by 1",
                accountId, start(today.minusDays(window - 1L)), start(today.plusDays(1)));
        Map<String, Map<String, Object>> byDay = new LinkedHashMap<>();
        for (Map<String, Object> r : rows) {
            String d = r.get("d").toString();
            Map<String, Object> day = byDay.computeIfAbsent(d, k -> {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("day", k);
                return m;
            });
            String m = (String) r.get("m");
            day.put(m.equals("LIVE") ? "live" : "paper", round(num(r.get("net"))));
            day.put(m.equals("LIVE") ? "liveTrades" : "paperTrades", ((Number) r.get("n")).intValue());
        }
        return new ArrayList<>(byDay.values());
    }

    private boolean holdsOpen(long accountId) {
        Boolean held = jdbc.queryForObject("select exists (select 1 from exec.position where broker_account_id = ? "
                + "and status <> 'CLOSED')", Boolean.class, accountId);
        return Boolean.TRUE.equals(held);
    }

    private boolean hasEntries(long accountId, String mode, int window) {
        Boolean any = jdbc.queryForObject("select exists (select 1 from exec.position p join exec.trade_intent i on "
                + "i.id = p.entry_trade_intent_id where p.broker_account_id = ? and i.execution_mode = ? "
                + "and (p.status <> 'CLOSED' or p.closed_at > now() - make_interval(days => ?)))", Boolean.class,
                accountId, mode, window);
        return Boolean.TRUE.equals(any);
    }

    private Map<String, Object> funds(long accountId, LocalDate today) {
        List<Map<String, Object>> rows = jdbc.queryForList("select available, read_at from exec.broker_funds_reading "
                + "where broker_account_id = ? and read_at >= ? order by read_at desc limit 1", accountId,
                Timestamp.from(today.atStartOfDay(IST).toInstant()));
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> f = new LinkedHashMap<>();
        f.put("available", round(num(rows.getFirst().get("available"))));
        f.put("at", ist((Timestamp) rows.getFirst().get("read_at")));
        return f;
    }

    /** The realised net from the equity date up to (not including) today, as the account's turn compounds it. */
    private double realisedNetSince(long accountId, LocalDate from, LocalDate today) {
        if (from == null) {
            return 0;
        }
        Double net = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and closed_at >= ? and closed_at < ?", Double.class,
                accountId, start(from), start(today));
        return net == null ? 0 : net;
    }

    /**
     * The start of an IST day as an instant: a range on {@code closed_at} itself, so the V83 index (account, closed_at)
     * serves it (a filter on the IST date computed from it cannot); the same days (IST has no daylight saving).
     */
    private static Timestamp start(LocalDate day) {
        return Timestamp.from(day.atStartOfDay(IST).toInstant());
    }

    private static String trim(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }

    private static String ist(Timestamp t) {
        return t == null ? null : t.toInstant().atZone(IST).toLocalDateTime().toString();
    }

    private static double num(Object v) {
        return v == null ? 0 : ((Number) v).doubleValue();
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
