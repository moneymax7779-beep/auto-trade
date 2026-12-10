package com.autotrade.execution;

import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.sql.DataSource;

import org.springframework.jdbc.core.JdbcTemplate;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.CapitalPolicy;
import com.autotrade.account.LedgerDay;
import com.autotrade.broker.BrokerConnection;
import com.autotrade.broker.BrokerOrder;
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.BrokerTrade;
import com.autotrade.broker.OrderSide;
import com.autotrade.sim.CostModel;
import com.autotrade.sim.Side;

/**
 * Our book against the broker's (live plan section 4, "Reconciliation mismatch"; L2 "EOD broker reconciliation").
 * <ul>
 *   <li>{@link #check}: intraday, at every lease takeover and on a timer. The broker's net quantity per contract (our
 *       product only) against our open positions. A difference, including a position we do not hold (a manual trade),
 *       that is still there at the next check engages the account's kill switch (entries stop; exits for our positions
 *       continue) and is audited with both sides. One check alone is not enough (code review 3 Nov 2026): a stop that
 *       filled since the last turn is booked only after the check, and Kite's positions can lag its order book, so a
 *       normal stop-out or fill would otherwise stop the account's entries for the day. Nothing is flattened
 *       automatically. A difference a user released today is not engaged again while it stays the same
 *       ({@link #acceptedToday}, 16 Nov 2026). One difference is booked instead (6 Nov 2026, the second hand exit in two days on ZERODHA-1):
 *       a position of ours the broker no longer holds at all, with none of its stops live at the broker, sold by
 *       sells that are not ours ({@link #bookHandSale}). It closes as a MANUAL exit and the account is not stopped.</li>
 *   <li>{@link #endOfDay}: after the close. The broker's trade book against our fills, contract by contract (bought and
 *       sold quantity and value), and the day's ledger row: our gross and charges, the broker's gross from its trades with
 *       charges from the cost model on those trades (until contract notes are read), and the difference. A difference of
 *       a rupee or more must be acknowledged before the account's next live start ({@link LedgerDay}).</li>
 * </ul>
 */
public final class BrokerReconciler {

    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");

    /**
     * {@code skipped}: why nothing was judged (an exit ran on the account during the check), else null. {@code adopted}:
     * hand positions adopted by this check (fix 2, V82): their broker stops are placed by the account's next turn.
     */
    public record Check(boolean matched, List<String> differences, String skipped, int adopted) {
        public Check(boolean matched, List<String> differences) {
            this(matched, differences, null, 0);
        }

        public Check(boolean matched, List<String> differences, String skipped) {
            this(matched, differences, skipped, 0);
        }

        static Check skipped(String why) {
            return new Check(true, List.of(), why);
        }
    }

    /** The strategy of a position adopted from a hand trade (fix 2, V82); {@link FanOut} never copies it. */
    public static final String HAND = "hand";

    /**
     * The broker's positions (our product) as read at {@code at} by the last {@link #check} (review 2 Dec 2026: the
     * daily loss stop also counts what the broker says the account traded today, hand trades included).
     */
    public record BrokerDay(Instant at, List<BrokerPosition> positions) {
    }

    /** Each account's broker positions at its last successful check. */
    private final Map<Long, BrokerDay> brokerDays = new java.util.concurrent.ConcurrentHashMap<>();

    /** The account's broker positions at its last successful check (null: none on this worker). */
    public BrokerDay brokerDay(long accountId) {
        return brokerDays.get(accountId);
    }

    public record EndOfDay(LedgerDay ledger, List<String> differences) {
    }

    private final JdbcTemplate jdbc;
    private final AccountStore accounts;
    private final KillSwitches kills;
    private final CostModel costs;
    private final org.springframework.transaction.support.TransactionTemplate transactions;
    /**
     * The contracts that differed at each account's last check (a contract must differ twice in a row), each with the
     * time of the check before it first differed (null: none since the start): a hand sale came after that.
     */
    private final Map<Long, Map<String, Instant>> lastDifferences = new java.util.concurrent.ConcurrentHashMap<>();
    /** Review 8 Nov 2026: the last SELLS_CUT audited per account and contract (the same one is not audited again). */
    private final Map<String, String> lastCut = new java.util.concurrent.ConcurrentHashMap<>();
    /** The last SPLIT_PRODUCT audited per account and contract (the same quantities once a day). */
    private final Map<String, String> lastSplit = new java.util.concurrent.ConcurrentHashMap<>();
    /** The last NET_SHORT audited per account and contract (the same one is audited once a day). */
    private final Map<String, String> lastNetShort = new java.util.concurrent.ConcurrentHashMap<>();
    /** The last HAND_POSITION_NOT_ADOPTED audited per account and contract (the same reason once a day). */
    private final Map<String, String> lastNotAdopted = new java.util.concurrent.ConcurrentHashMap<>();
    /** The last RECONCILIATION_ACCEPTED audited per account (the same one is audited once a day). */
    private final Map<Long, String> lastAccepted = new java.util.concurrent.ConcurrentHashMap<>();
    private static final String MANUAL_NOTE = " (not ours: a manual trade?)";
    /** Each account's last check. */
    private final Map<Long, Instant> lastCheck = new java.util.concurrent.ConcurrentHashMap<>();
    /** Our order tags: F, the trade intent, the role letter (FollowerSimulator / BrokerVenue). */
    private static final java.util.regex.Pattern OUR_TAG = java.util.regex.Pattern.compile("F\\d+[A-Z].*");

    public BrokerReconciler(DataSource dataSource, CostModel costs) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.accounts = new AccountStore(dataSource);
        this.kills = new KillSwitches(dataSource);
        this.costs = costs;
        this.transactions = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
    }

    public Check check(BrokerAccount account, BrokerConnection broker) {
        return check(account, broker, ExitGate.OPEN);
    }

    /**
     * As above, beside the account's exits (user 7 Dec 2026: a person's exit runs on its own thread now, not after the
     * turn). An exit between our read and the broker's would show as a difference (sold at the broker, not booked yet),
     * and the cut of our working sells or a hand-sale booking would act on the very order the exit is working. So the
     * check judges only when no exit started or ended since before its reads, and holds {@code gate} while it judges (an
     * exit waits for that, never for the reads: the broker's books are read first). Otherwise it is skipped, nothing
     * judged or remembered, and runs again next turn.
     */
    public Check check(BrokerAccount account, BrokerConnection broker, ExitGate gate) {
        long since = gate.epoch();
        if (gate.exitsRunning()) {
            return Check.skipped("an exit runs on the account");
        }
        Instant now = Instant.now();
        Map<String, Long> ours = new TreeMap<>();
        jdbc.query("select instrument_key, sum(quantity_open) from exec.position where broker_account_id = ? "
                + "and status <> 'CLOSED' and quantity_open > 0 group by 1", rs -> {
                    ours.put(String.valueOf(rs.getString(1)), rs.getLong(2));
                }, account.id());
        List<BrokerPosition> positions = broker.positions();
        BrokerBooks books = new BrokerBooks(broker);
        if (!ours.isEmpty()) {
            books.prefetch();                                // read before the gate: an exit never waits for a read
        }
        if (!gate.tryTurnSince(since)) {
            return Check.skipped("an exit ran during the check");
        }
        try {
            return judge(account, broker, books, now, ours, positions);
        } finally {
            gate.endTurn();
        }
    }

    private Check judge(BrokerAccount account, BrokerConnection broker, BrokerBooks books, Instant now,
                        Map<String, Long> ours, List<BrokerPosition> positions) {
        Instant previous = lastCheck.put(account.id(), now);
        Map<String, Long> theirs = new TreeMap<>();
        brokerDays.put(account.id(), new BrokerDay(now, List.copyOf(positions)));
        for (BrokerPosition p : positions) {
            if (p.netQuantity() != 0) {
                theirs.merge(p.instrumentKey() == null ? p.symbol() : p.instrumentKey(), p.netQuantity(), Long::sum);
            }
        }
        Map<String, Instant> before = lastDifferences.getOrDefault(account.id(), Map.of());
        Map<String, Instant> differing = new TreeMap<>();
        List<String> differences = new ArrayList<>();
        List<String> repeated = new ArrayList<>();
        // review 16 Nov 2026: only "the broker holds more than ours" can be accepted by a release (a hand buy, the 16 Nov
        // case); the broker holding less means our stop or exit could oversell into a short, and engages every time
        java.util.Set<String> acceptable = new java.util.HashSet<>();
        boolean manageHand = managesHandPositions(account);
        int adopted = 0;
        for (String key : union(ours, theirs)) {
            long o = ours.getOrDefault(key, 0L), t = theirs.getOrDefault(key, 0L);
            if (o == t) {
                continue;
            }
            if (t < o) {
                cutOurSells(account, broker, books, key);
            }
            boolean again = before.containsKey(key);
            Instant since = again ? before.get(key) : previous;
            // ours open, the broker flat: sold by hand? (a stop's own fill is ours, booked by the next turn)
            if (again && o > 0 && t == 0 && bookHandSale(account, books, key, since)) {
                continue;
            }
            // fix 2 (V82): the broker holds more than ours for the second check in a row: a hand buy, adopted when the
            // account's switch is on and today's fills that are not ours explain it (else it stands, as before)
            if (again && manageHand && t > o && o >= 0 && adoptHandPosition(account, books, key, t - o, positions, broker.product())) {
                adopted++;
                continue;
            }
            differing.put(key, since);
            String difference = key + ": ours " + o + ", broker " + t + (o == 0 ? MANUAL_NOTE : "");
            differences.add(difference);
            if (t > o && o >= 0) {
                acceptable.add(difference);
            }
            if (again) {
                repeated.add(difference);
            }
        }
        if (differing.isEmpty()) {
            lastDifferences.remove(account.id());
        } else {
            lastDifferences.put(account.id(), differing);
        }
        if (!repeated.isEmpty()) {                                   // a contract that differed last time too
            java.util.Set<String> accepted = acceptedToday(account);
            java.util.function.Predicate<String> released = d -> acceptable.contains(d) && accepted.contains(core(d));
            if (repeated.stream().allMatch(released)) {
                // 16 Nov 2026: a manual MIS trade in Kite re-engaged the switch seconds after each Release (three times)
                String said = java.time.LocalDate.now(IST) + " " + repeated;
                if (!said.equals(lastAccepted.put(account.id(), said))) {
                    kills.audit(account, "reconciler", "RECONCILIATION_ACCEPTED", Map.of("differences", repeated,
                            "rule", "released by a user today with this exact difference"));
                }
            } else {
                lastAccepted.remove(account.id());
                kills.engageAccount(account, "RECONCILIATION: " + String.join("; ", differences.stream()
                        .filter(released.negate()).toList()), "reconciler");
            }
        }
        splitProducts(account, broker, books, ours.keySet());
        netShorts(account, books);
        return new Check(differences.isEmpty(), differences, null, adopted);
    }

    /** The account's V82 switch: hand positions adopted and managed (false when the column or account is not there). */
    private boolean managesHandPositions(BrokerAccount account) {
        try {
            return jdbc.queryForList("select manage_hand_positions from acct.broker_account where id = ?", Boolean.class,
                    account.id()).stream().findFirst().orElse(false);
        } catch (org.springframework.dao.DataAccessException e) {
            return false;
        }
    }

    /**
     * Fix 2 (user 10 Dec 2026, "Build fix 2"; firefighting audit: a hand position had no stop and no platform exit). The
     * broker holds {@code excess} more of option {@code key} (our product) than our positions, at two checks in a row.
     * It is adopted as a position of strategy {@link #HAND} when today's fills of the contract that are not ours (not our
     * order ids, not our tags) net to at least that much: a fill of ours the books have not caught up with is never taken
     * for a hand trade. The position is written as a RECOVERY batch with an EXECUTED intent (nothing is sent), at the
     * average of those hand buys (else the broker's average), with no stop % of its own: the account's default broker
     * stop is placed by the next turn, and every exit path (flatten, flatten-all, daily-loss flatten, square-off) sells
     * it. The account's kill switch is engaged as for any hand trade: entries wait until a person releases it. Returns
     * false (and audits why, once a day) when it is not adopted; the difference then stands as before.
     */
    private boolean adoptHandPosition(BrokerAccount account, BrokerBooks books, String key, long excess,
                                      List<BrokerPosition> positions, String product) {
        String why = adoptionRefusal(account, books, key, excess, positions, product);
        if (why == null) {
            return true;
        }
        String said = LocalDate.now(IST) + " " + why;
        if (!said.equals(lastNotAdopted.put(account.id() + ":" + key, said))) {
            kills.audit(account, "reconciler", "HAND_POSITION_NOT_ADOPTED", Map.of("instrument_key", key, "quantity",
                    excess, "why", why));
        }
        return false;
    }

    /** Adopts the hand position (see {@link #adoptHandPosition}); null when adopted, else why not. */
    private String adoptionRefusal(BrokerAccount account, BrokerBooks books, String key, long excess,
                                   List<BrokerPosition> positions, String product) {
        Map<String, Object> instrument = jdbc.queryForList("select i.type, i.underlying, i.lot_size, i.trading_symbol "
                + "from ref.instrument i join ref.instrument_snapshot s on s.id = i.snapshot_id where i.instrument_key = ? "
                + "order by s.snapshot_date desc, s.id desc limit 1", key).stream().findFirst().orElse(null);
        if (instrument == null) {
            return "the contract is not in the instrument master";
        }
        String side = (String) instrument.get("type");
        if (!"CE".equals(side) && !"PE".equals(side)) {
            return "not an option (" + side + "): only long options are adopted";
        }
        int lotSize = ((Number) instrument.get("lot_size")).intValue();
        if (lotSize <= 0 || excess % lotSize != 0) {
            return "the quantity " + excess + " is not whole lots of " + lotSize;
        }
        long token = InstrumentKeys.token(key);
        if (token < 0) {
            return "no capture token for " + key;
        }
        Long group = jdbc.queryForList("select copy_group_id from acct.strategy_subscription where broker_account_id = ? "
                + "order by enabled desc, copy_group_id limit 1", Long.class, account.id()).stream().findFirst().orElse(null);
        if (group == null) {
            return "the account follows no copy group";
        }
        List<BrokerTrade> hand;
        try {
            java.util.Set<String> ourOrders = ourOrderIds(account, books);
            // only fills of our product explain a holding of our product (a hand NRML buy of the same contract does not)
            java.util.Set<String> otherProduct = new java.util.HashSet<>();
            books.orders().stream().filter(o -> !o.ofProduct(product)).forEach(o -> otherProduct.add(o.brokerOrderId()));
            hand = books.trades().stream().filter(t -> key.equals(t.instrumentKey())
                    && !ourOrders.contains(t.brokerOrderId()) && !otherProduct.contains(t.brokerOrderId())).toList();
        } catch (com.autotrade.broker.BrokerException e) {
            return "the trade book is unreadable (" + e.getMessage() + ")";
        }
        long bought = hand.stream().filter(t -> t.side() == OrderSide.BUY).mapToLong(BrokerTrade::quantity).sum();
        long sold = hand.stream().filter(t -> t.side() == OrderSide.SELL).mapToLong(BrokerTrade::quantity).sum();
        if (bought - sold < excess) {
            return "today's fills that are not ours net " + (bought - sold) + ", not the " + excess + " held beyond ours";
        }
        double value = hand.stream().filter(t -> t.side() == OrderSide.BUY).mapToDouble(t -> t.quantity() * t.price()).sum();
        double average = bought > 0 ? value / bought : positions.stream().filter(p -> key.equals(p.instrumentKey()))
                .mapToDouble(BrokerPosition::averagePrice).findFirst().orElse(Double.NaN);
        if (!(average > 0)) {
            return "no buy price";
        }
        Instant opened = hand.stream().filter(t -> t.side() == OrderSide.BUY && t.time() != null).map(BrokerTrade::time)
                .min(Instant::compareTo).orElse(Instant.now());
        String underlying = (String) instrument.get("underlying");
        String symbol = (String) instrument.get("trading_symbol");
        LocalDate day = LocalDate.now(IST);
        double charges = costs.costs(day, "SENSEX".equals(underlying) ? "BSE" : "NSE", Side.BUY, average, excess).total();
        String idempotency = "hand:" + account.id() + ":" + key + ":" + Instant.now().toEpochMilli();
        long lots = excess / lotSize;
        long position = transactions.execute(tx -> {
            new SignalDecisionStore(jdbc.getDataSource()).insert(new SignalDecision(group, 0, day, Instant.now(), HAND, 0,
                    underlying, SignalDecision.Action.ENTER, side, null, "HAND", "adopted hand trade", token, key, symbol,
                    lotSize, average, excess * average, Double.NaN, (int) lots, idempotency,
                    Map.of("fixed_lots", (double) lots, "strategy_lots", (double) lots, "intended_lots", (double) lots)));
            long decision = jdbc.queryForObject("select id from exec.signal_decision where idempotency_key = ?", Long.class,
                    idempotency);
            long batch = jdbc.queryForObject("insert into exec.trade_batch (tenant_id, copy_group_id, signal_decision_id, "
                    + "source, idempotency_key, status) values (?, ?, ?, 'RECOVERY', ?, 'DONE') returning id", Long.class,
                    account.tenantId(), group, decision, idempotency);
            long intent = jdbc.queryForObject("insert into exec.trade_intent (tenant_id, trade_batch_id, broker_account_id, "
                    + "broker_type, execution_mode, strategy_id, priority, underlying, action, option_side, instrument_token, "
                    + "symbol, quantity, state, idempotency_key) values (?, ?, ?, ?, ?, ?, 0, ?, 'ENTER', ?, ?, ?, ?, "
                    + "'EXECUTED', ?) returning id", Long.class, account.tenantId(), batch, account.id(),
                    account.brokerType().name(), account.tradeMode().name(), HAND, underlying, side, token, symbol, excess,
                    idempotency + ":" + account.id());
            return jdbc.queryForObject("insert into exec.position (tenant_id, broker_account_id, entry_trade_intent_id, "
                    + "strategy_id, underlying, option_side, instrument_token, instrument_key, symbol, quantity_open, "
                    + "average_entry, opened_at, charges, status) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN') "
                    + "returning id", Long.class, account.tenantId(), account.id(), intent, HAND, underlying, side, token, key,
                    symbol, excess, average, java.sql.Timestamp.from(opened), charges);
        });
        Map<String, Object> detail = new java.util.LinkedHashMap<>();
        detail.put("position", position);
        detail.put("symbol", symbol);
        detail.put("quantity", excess);
        detail.put("average", Math.round(average * 100) / 100.0);
        detail.put("trades", hand.stream().map(BrokerTrade::tradeId).toList());
        detail.put("rule", "the broker holds more than ours twice in a row, explained by fills that are not ours");
        kills.audit(account, "reconciler", "HAND_POSITION_ADOPTED", detail);
        kills.engageAccount(account, "HAND_POSITION_ADOPTED: " + symbol + " x" + excess + " (now has the account's broker "
                + "stop and the platform's exits; release to resume entries)", "reconciler");
        return null;
    }

    /** Our order ids at the broker: those we recorded and those in its book with a tag of ours. */
    private java.util.Set<String> ourOrderIds(BrokerAccount account, BrokerBooks books) {
        java.util.Set<String> ourOrders = new java.util.HashSet<>(jdbc.queryForList("select broker_order_id from "
                + "exec.order_execution where broker_account_id = ? and broker_order_id is not null", String.class,
                account.id()));
        books.orders().stream().filter(o -> o.clientTag() != null && OUR_TAG.matcher(o.clientTag()).matches())
                .forEach(o -> ourOrders.add(o.brokerOrderId()));
        return ourOrders;
    }

    /**
     * Review 16 Nov 2026 (D2): a contract we hold whose holding across all products (carried in plus today's book) is
     * below what our product holds: something in another product sold against it (ZERODHA-1's hand NRML sell of our MIS
     * long). The positions we compare are our product's only and the net is not below zero, so nothing else sees it, and
     * our resting stop (or the broker's own square-off of our product) would leave the other product short overnight.
     * Our working sells are cut to what the account holds across products, and SPLIT_PRODUCT is audited (alerted) once a
     * day per contract and quantities. A connection that does not know its product cannot tell, and an unreadable book is
     * looked at again at the next check.
     */
    private void splitProducts(BrokerAccount account, BrokerConnection broker, BrokerBooks books, java.util.Set<String> keys) {
        String product = broker.product();
        if (product == null || keys.isEmpty()) {
            return;
        }
        List<BrokerOrder> book;
        Map<String, Long> carried;
        try {
            book = books.orders();
            carried = books.carried();
        } catch (com.autotrade.broker.BrokerException e) {
            if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                throw e;
            }
            return;
        }
        for (String key : keys) {
            long mine = LiveGuard.held(book, key, product), all = LiveGuard.heldAll(book, key, carried);
            if (mine <= 0 || all >= mine) {
                continue;
            }
            cutOurSells(account, broker, books, key);
            String said = java.time.LocalDate.now(IST) + " " + mine + " " + all;
            if (!said.equals(lastSplit.put(account.id() + ":" + key, said))) {
                String symbol = book.stream().filter(o -> key.equals(o.instrumentKey())).map(BrokerOrder::symbol)
                        .findFirst().orElse(key);
                kills.audit(account, "reconciler", "SPLIT_PRODUCT", Map.of("contract", key, "symbol", symbol,
                        "our_product", product, "our_product_quantity", mine, "all_products_quantity", all,
                        "rule", "another product is " + (mine - all) + " short against our " + product + " holding of "
                                + symbol + " (a sell by hand in another product?): our sells there were cut so none sells "
                                + "it short; the broker squares off the " + product + " side at its cut-off and leaves "
                                + "the other product short: buy it back or convert it"));
            }
        }
    }

    /**
     * Validation 16 Nov 2026: a contract the day's book shows net short across all products (an NRML sell by hand of a
     * contract held MIS, then the MIS side sold too: the positions we compare are MIS only, so the difference above never
     * shows it). The guard refuses any sell of ours that would do it; this alerts on one made another way, once a day per
     * contract and quantity (audited NET_SHORT; an option short overnight is unbounded risk). Reads only.
     */
    private void netShorts(BrokerAccount account, BrokerBooks books) {
        List<BrokerOrder> book;
        Map<String, Long> carried;
        try {
            book = books.orders();
            carried = books.carried();
        } catch (com.autotrade.broker.BrokerException e) {
            if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                throw e;
            }
            return;                                                  // unreadable now: the next check looks again
        }
        java.util.Set<String> keys = new java.util.TreeSet<>();
        for (BrokerOrder o : book) {
            if (o.instrumentKey() != null && (o.instrumentKey().startsWith("NSE_FO|")
                    || o.instrumentKey().startsWith("BSE_FO|"))) {
                keys.add(o.instrumentKey());
            }
        }
        for (String key : keys) {
            long net = LiveGuard.heldAll(book, key, carried);         // with what was carried into today
            if (net >= 0) {
                continue;
            }
            String said = java.time.LocalDate.now(IST) + " " + net;
            if (!said.equals(lastNetShort.put(account.id() + ":" + key, said))) {
                String symbol = book.stream().filter(o -> key.equals(o.instrumentKey())).map(BrokerOrder::symbol)
                        .findFirst().orElse(key);
                kills.audit(account, "reconciler", "NET_SHORT", Map.of("contract", key, "symbol", symbol,
                        "net_quantity", net, "rule", "what was carried into today plus today's filled buys less sells, across all products, is below zero: "
                                + "an option short (check NRML / hand orders at the broker)"));
            }
        }
    }

    /**
     * The differences a user accepted today: those listed by a RECONCILIATION switch of the account that a user (not the
     * reconciler) released since the start of the IST day. Releasing says "I know: it is my manual trade"; the switch is
     * not engaged again for the same contract with the same two quantities, when the broker holds more than ours (see
     * {@code acceptable} in {@link #check}). A changed quantity on either side, another contract, the next day, or the
     * broker holding less than ours engages it again. Kept in the database, so a restart does not forget a release.
     */
    private java.util.Set<String> acceptedToday(BrokerAccount account) {
        java.util.Set<String> accepted = new java.util.HashSet<>();
        for (String reason : jdbc.queryForList("select reason from exec.kill_switch where scope = 'ACCOUNT' and "
                + "broker_account_id = ? and released_at is not null and coalesce(released_by, 'reconciler') <> 'reconciler' "
                + "and released_at >= (now() at time zone 'Asia/Kolkata')::date::timestamp at time zone 'Asia/Kolkata' "
                + "and reason like 'RECONCILIATION: %'", String.class, account.id())) {
            for (String d : reason.substring("RECONCILIATION: ".length()).split("; ")) {
                accepted.add(core(d));
            }
        }
        return accepted;
    }

    /** A difference without its "not ours" note: contract and both quantities. */
    private static String core(String difference) {
        return difference.replace(MANUAL_NOTE, "").trim();
    }

    /**
     * Books a hand sale of our position in {@code key}: the broker holds none of it, none of its stops is live at the
     * broker (a live one could still sell: nothing is booked then), and today's sells of the contract that are not
     * ours (not our order ids, not our tags, not booked by an earlier hand sale) cover what we hold. Sells after
     * {@code since} (the check before the difference showed) come first, in time order, then the latest before it.
     * Each position closes as MANUAL at its sells' price, charged on them; the sells used are audited (MANUAL_EXIT).
     */
    private boolean bookHandSale(BrokerAccount account, BrokerBooks books, String key, Instant since) {
        List<Map<String, Object>> positions = jdbc.queryForList("select id, entry_trade_intent_id, underlying, symbol, "
                + "quantity_open, average_entry, opened_at from exec.position where broker_account_id = ? and status <> "
                + "'CLOSED' and quantity_open > 0 and instrument_key = ? order by opened_at, id", account.id(), key);
        for (Map<String, Object> p : positions) {
            for (String tag : jdbc.queryForList("select client_tag from exec.order_execution where trade_intent_id = ? "
                    + "and broker_account_id = ? and role = 'STOP'", String.class, p.get("entry_trade_intent_id"),
                    account.id())) {
                if (books.orders().stream().anyMatch(o -> tag.equals(o.clientTag()) && !o.status().isTerminal())) {
                    return false;
                }
            }
        }
        Instant opened = ((java.sql.Timestamp) positions.getFirst().get("opened_at")).toInstant();
        java.util.Set<String> ourOrders = ourOrderIds(account, books);
        java.util.Set<String> used = new java.util.HashSet<>(jdbc.queryForList("select jsonb_array_elements_text(detail "
                + "-> 'trades') from exec.audit_log where broker_account_id = ? and action = 'MANUAL_EXIT' and at > now() "
                + "- interval '2 days'", String.class, account.id()));
        List<BrokerTrade> sells = books.trades().stream().filter(t -> key.equals(t.instrumentKey())
                && t.side() == OrderSide.SELL && !ourOrders.contains(t.brokerOrderId()) && !used.contains(t.tradeId())
                && (t.time() == null || !t.time().isBefore(opened))).toList();
        List<BrokerTrade> ordered = new ArrayList<>(sells.stream().filter(t -> since != null && t.time() != null
                && t.time().isAfter(since)).sorted(java.util.Comparator.comparing(BrokerTrade::time)).toList());
        sells.stream().filter(t -> !ordered.contains(t))
                .sorted(java.util.Comparator.comparing(BrokerTrade::time, java.util.Comparator.nullsFirst(
                        java.util.Comparator.<Instant>naturalOrder())).reversed()).forEach(ordered::add);
        long held = positions.stream().mapToLong(p -> ((Number) p.get("quantity_open")).longValue()).sum();
        if (ordered.stream().mapToLong(BrokerTrade::quantity).sum() < held) {
            return false;                                            // no hand sale explains it: the kill switch
        }
        java.util.Iterator<BrokerTrade> next = ordered.iterator();
        BrokerTrade current = null;
        long left = 0;
        for (Map<String, Object> p : positions) {
            long open = ((Number) p.get("quantity_open")).longValue();
            double average = ((Number) p.get("average_entry")).doubleValue();
            String underlying = (String) p.get("underlying");
            long sold = 0;
            double value = 0, charges = 0;
            Instant at = null;
            List<String> trades = new ArrayList<>();
            while (sold < open) {
                if (left == 0) {
                    current = next.next();
                    left = current.quantity();
                }
                long q = Math.min(left, open - sold);
                sold += q;
                left -= q;
                value += q * current.price();
                LocalDate day = (current.time() == null ? Instant.now() : current.time()).atZone(IST).toLocalDate();
                charges += costs.costs(day, "SENSEX".equals(underlying) ? "BSE" : "NSE", Side.SELL, current.price(), q)
                        .total();
                at = current.time() == null || (at != null && at.isAfter(current.time())) ? at : current.time();
                trades.add(current.tradeId());
            }
            double price = value / sold;
            double gross = value - average * sold;
            jdbc.update("update exec.position set quantity_open = 0, realised_gross = coalesce(realised_gross, 0) + ?, "
                    + "charges = charges + ?, closed_at = ?, exit_reason = 'MANUAL', status = 'CLOSED' where id = ?",
                    gross, charges, java.sql.Timestamp.from(at == null ? Instant.now() : at), p.get("id"));
            kills.audit(account, "reconciler", "MANUAL_EXIT", Map.of("position", p.get("id"), "symbol", p.get("symbol"),
                    "quantity", sold, "price", Math.round(price * 100) / 100.0, "gross", Math.round(gross * 100) / 100.0,
                    "charges", Math.round(charges * 100) / 100.0, "trades", trades,
                    "rule", "broker holds none, no stop live, sold by hand"));
        }
        return true;
    }

    /**
     * Review 8 Nov 2026: the broker's positions show less of a contract than our book (a hand sale in Kite, the broker's
     * own square-off): our working sells there (a resting stop, an exit) could then sell what is no longer held, a short,
     * and a live stop also kept the hand sale from being booked. When the order book agrees (what it shows held, filled
     * buys less filled sells as {@link LiveGuard} counts it, is less than what our working sells could still sell: never
     * so in our own flows, and not fooled by positions that lag a fill), their total is cut to what is held, at once:
     * cancelled, or the one that crosses it reduced (cancelling only reduces risk). Audited SELLS_CUT. The position is
     * then booked by {@link #bookHandSale} at the next check (no stop live), or stays a reconciliation difference.
     */
    private void cutOurSells(BrokerAccount account, BrokerConnection broker, BrokerBooks books, String key) {
        long held = Math.max(0, LiveGuard.holds(books.orders(), key, broker.product(), books.carriedOrNone()));
        List<BrokerOrder> working = books.orders().stream().filter(o -> key.equals(o.instrumentKey())
                && o.ofProduct(broker.product())
                && o.side() == OrderSide.SELL && !o.status().isTerminal() && o.clientTag() != null
                && OUR_TAG.matcher(o.clientTag()).matches()).toList();
        if (working.stream().mapToLong(o -> o.quantity() - o.filledQuantity()).sum() <= held) {
            return;
        }
        long allowed = held;
        List<String> cut = new ArrayList<>();
        List<String> outcome = new ArrayList<>();                    // what was cut, without the broker's messages
        for (BrokerOrder o : working) {
            long rest = o.quantity() - o.filledQuantity();
            if (rest <= allowed) {
                allowed -= rest;
                continue;
            }
            try {
                if (allowed > 0) {
                    try {
                        broker.modify(o.clientTag(), o.filledQuantity() + allowed, 0, 0);
                        cut.add(o.clientTag() + " reduced to " + allowed);
                        outcome.add(cut.getLast());
                        allowed = 0;
                        continue;
                    } catch (com.autotrade.broker.BrokerException e) {
                        if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                            throw e;
                        }                                            // not reduced: cancelled instead
                    }
                }
                BrokerVenue.markCancelling(jdbc, o.clientTag());           // G1: our own cancel, not a stop that ended
                try {
                    broker.cancel(o.clientTag());
                } catch (com.autotrade.broker.BrokerException e) {
                    BrokerVenue.cancelFailed(jdbc, o.clientTag(), e);
                    throw e;
                }
                cut.add(o.clientTag() + " cancelled");
                outcome.add(cut.getLast());
            } catch (com.autotrade.broker.BrokerException e) {
                if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                    throw e;
                }
                cut.add(o.clientTag() + " NOT cut: " + e.getMessage());
                outcome.add(o.clientTag() + " NOT cut");
            }
        }
        // a cut that failed is tried at every check; the same outcome is audited (and alerted) once a day
        String said = java.time.LocalDate.now(IST) + " " + held + " " + outcome;
        if (!said.equals(lastCut.put(account.id() + ":" + key, said))) {
            kills.audit(account, "reconciler", "SELLS_CUT", Map.of("contract", key, "broker_holds", held, "orders", cut));
        }
    }

    /** The broker's order and trade books, each read once per check and only when needed. */
    private static final class BrokerBooks {
        private final BrokerConnection broker;
        private List<BrokerOrder> orders;
        private List<BrokerTrade> trades;
        private Map<String, Long> carried;

        BrokerBooks(BrokerConnection broker) {
            this.broker = broker;
        }

        /** Reads the order book and the carry now; one that fails is read again when it is needed. */
        void prefetch() {
            try {
                orders();
            } catch (com.autotrade.broker.BrokerException e) {
                if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                    throw e;
                }
            }
            carriedOrNone();
        }

        List<BrokerOrder> orders() {
            return orders == null ? (orders = broker.orders()) : orders;
        }

        /** The carry; thrown (RETRYABLE) while it is not known: a check that needs it skips (second review). */
        Map<String, Long> carried() {
            return carried == null ? (carried = broker.carriedIn()) : carried;
        }

        /** The carry, or none while it is not known (the cut to what is held goes by today's book, as before). */
        Map<String, Long> carriedOrNone() {
            try {
                return carried();
            } catch (com.autotrade.broker.BrokerException e) {
                if (e.kind() == com.autotrade.broker.BrokerException.Kind.SESSION) {
                    throw e;
                }
                return Map.of();
            }
        }

        List<BrokerTrade> trades() {
            return trades == null ? (trades = broker.trades()) : trades;
        }
    }

    public EndOfDay endOfDay(BrokerAccount account, BrokerConnection broker, LocalDate day) {
        Map<String, double[]> ours = new TreeMap<>();      // key -> bought qty, bought value, sold qty, sold value
        // every fill of the day by its decision's contract (a stop or emergency exit belongs to its entry's intent)
        jdbc.query("select d.instrument_key, e.order_side, sum(e.quantity_filled), "
                        + "sum(e.quantity_filled * e.average_fill_price), d.instrument_token from exec.order_execution e "
                        + "join exec.trade_intent i on i.id = e.trade_intent_id join exec.trade_batch b on b.id = i.trade_batch_id "
                        + "join exec.signal_decision d on d.id = b.signal_decision_id where e.broker_account_id = ? "
                        + "and e.quantity_filled > 0 and d.session_date = ? group by 1, 2, 5", rs -> {
                    // the exchange key, as the broker reports it (a zt replay's ZT|<token> normalised)
                    String key = keyOf(InstrumentKeys.normalize(rs.getString(1), rs.getLong(5)));
                    double[] v = ours.computeIfAbsent(key, k -> new double[4]);
                    int i = "BUY".equals(rs.getString(2)) ? 0 : 2;
                    v[i] += rs.getLong(3);
                    v[i + 1] += rs.getDouble(4);
                }, account.id(), Date.valueOf(day));
        Map<String, double[]> theirs = new TreeMap<>();
        double brokerCharges = 0;
        for (BrokerTrade t : broker.trades()) {
            if (t.time() != null && !t.time().atZone(IST).toLocalDate().equals(day)) {
                continue;
            }
            double[] v = theirs.computeIfAbsent(t.instrumentKey(), k -> new double[4]);
            int i = t.side() == OrderSide.BUY ? 0 : 2;
            v[i] += t.quantity();
            v[i + 1] += t.quantity() * t.price();
            brokerCharges += costs.costs(day, t.instrumentKey().startsWith("BSE") ? "BSE" : "NSE",
                    t.side() == OrderSide.BUY ? Side.BUY : Side.SELL, t.price(), t.quantity()).total();
        }
        List<String> differences = new ArrayList<>();
        double brokerGross = 0;
        for (String key : union(ours, theirs)) {
            double[] o = ours.getOrDefault(key, new double[4]), t = theirs.getOrDefault(key, new double[4]);
            brokerGross += t[3] - t[1];
            if (o[0] != t[0] || o[2] != t[2] || Math.abs(o[1] - t[1]) >= 1 || Math.abs(o[3] - t[3]) >= 1) {
                differences.add(String.format(java.util.Locale.ROOT, "%s: ours bought %.0f for %.2f, sold %.0f for %.2f; "
                        + "broker bought %.0f for %.2f, sold %.0f for %.2f", key, o[0], o[1], o[2], o[3], t[0], t[1], t[2], t[3]));
            }
        }
        Map<String, Object> own = jdbc.queryForMap("select coalesce(sum(realised_gross), 0) gross, coalesce(sum(charges), 0) "
                + "charges, count(*) trades from exec.position where broker_account_id = ? and status = 'CLOSED' "
                + "and (closed_at at time zone 'Asia/Kolkata')::date = ?", account.id(), Date.valueOf(day));
        double realisedBefore = jdbc.queryForObject("select coalesce(sum(realised_gross - charges), 0) from exec.position "
                + "where broker_account_id = ? and status = 'CLOSED' and (closed_at at time zone 'Asia/Kolkata')::date >= ? "
                + "and (closed_at at time zone 'Asia/Kolkata')::date < ?", Double.class, account.id(),
                Date.valueOf(account.equityFrom()), Date.valueOf(day));
        double opening = CapitalPolicy.equity(account, accounts.capitalMovements(account.id(), day), realisedBefore);
        LedgerDay ledger = LedgerDay.close(account.id(), day, opening, ((Number) own.get("gross")).doubleValue(),
                ((Number) own.get("charges")).doubleValue(), ((Number) own.get("trades")).intValue())
                .reconciled(brokerGross - brokerCharges, brokerCharges);
        accounts.writeLedgerDay(ledger);
        // each differing contract is kept with the day, so a gap can be traced after the worker's log has gone
        kills.audit(account, "reconciler", "END_OF_DAY", Map.of("day", day.toString(), "difference",
                String.valueOf(ledger.difference()), "contracts_different", differences.size(), "differences", differences));
        return new EndOfDay(ledger, differences);
    }

    private static String keyOf(String keyOrTag) {
        return keyOrTag == null ? "?" : keyOrTag;
    }

    private static java.util.Set<String> union(Map<String, ?> a, Map<String, ?> b) {
        java.util.Set<String> keys = new java.util.TreeSet<>(a.keySet());
        keys.addAll(b.keySet());
        return keys;
    }
}
