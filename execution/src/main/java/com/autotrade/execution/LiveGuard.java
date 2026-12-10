package com.autotrade.execution;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.ToIntFunction;

import com.autotrade.broker.BrokerCapabilities;
import com.autotrade.broker.BrokerConnection;
import com.autotrade.broker.BrokerException;
import com.autotrade.broker.BrokerOrder;
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.BrokerTrade;
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderType;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.broker.Quote;

/**
 * The last check in front of a LIVE broker connection (user, 2 Nov 2026: the Kite pilot from 4 Nov): whatever the
 * venue, the risk engine or a bug upstream asks, an order that breaks one of these rules never reaches the broker and is
 * refused as {@link BrokerException.Kind#TERMINAL} (refused, never shrunk):
 * <ul>
 *   <li>a buy is a limit order of at most {@code maxLotsPerOrder} lots of its contract;</li>
 *   <li>a buy in a new contract while {@code maxOpenPositions} contracts of ours (our OMS's orders, never a hand trade:
 *       7 Dec 2026) are already held or being bought is refused;</li>
 *   <li>a sell never sells more than is held: the day's filled buys less filled sells in that contract, less what other
 *       working sells there could still sell (no short option is ever created, by a stop and an exit both working or
 *       anything else); a modify that would raise a quantity past these is refused the same way.</li>
 * </ul>
 * What is held is read from the broker's own order book (the truth the venue also polls), not from its positions, which
 * can lag a fill by a moment; across all products it also counts what the account carried into today
 * ({@link BrokerConnection#carriedIn}, review 16 Nov 2026: an NRML lot carried overnight and sold by hand today netted
 * out our MIS buy of the same contract, and our exit and stop were refused with nothing said). An order whose tag is already in that book is not sent again. Reads, cancels, polls and
 * updates pass through unchanged: cancelling only ever reduces risk.
 */
public final class LiveGuard implements BrokerConnection {

    private final BrokerConnection broker;
    private final FollowerRisk.LiveLimits limits;
    private final ToIntFunction<String> lotSize;

    /** @param lotSize the contract's lot size at the broker by our instrument key (0 when it is not listed) */
    public LiveGuard(BrokerConnection broker, FollowerRisk.LiveLimits limits, ToIntFunction<String> lotSize) {
        this.broker = broker;
        this.limits = limits;
        this.lotSize = lotSize;
    }

    /**
     * Sells and modifies are checked and sent one at a time (user 7 Dec 2026: a person's exit now runs beside the account's
     * turn, not after it). Two sells of one contract that each read the book before the other was placed would both pass
     * the never-short check; under this lock the second reads a book that already holds the first. Held for one book read
     * and one place, never for a fill.
     */
    // code review 7 Dec 2026: fair, so a person's exit waiting here is next, never overtaken by the turn's next stop
    private final java.util.concurrent.locks.ReentrantLock sells = new java.util.concurrent.locks.ReentrantLock(true);

    /**
     * User 10 Dec 2026: a trader's manual buy on a LIVE account honors only the account's loss limit (checked before the
     * order), so the contracts cap ({@code live.max_open_positions}) does not refuse it. Set on the account turn's thread
     * for the buy's place only; every other check here (limit orders, lots per order, never short) stays.
     */
    private static final ThreadLocal<Boolean> MANUAL_BUY = ThreadLocal.withInitial(() -> false);

    /** Runs {@code place} as a trader's manual LIVE buy (see {@link #MANUAL_BUY}). */
    public static <T> T manual(java.util.function.Supplier<T> place) {
        MANUAL_BUY.set(true);
        try {
            return place.get();
        } finally {
            MANUAL_BUY.remove();
        }
    }

    @Override
    public void place(OrderRequest r) {
        if (r.side() != OrderSide.SELL) {
            checkedPlace(r);
            return;
        }
        sells.lock();
        try {
            checkedPlace(r);
        } finally {
            sells.unlock();
        }
    }

    private void checkedPlace(OrderRequest r) {
        List<BrokerOrder> book = book(r.clientOrderId());
        String product = broker.product();
        if (book.stream().anyMatch(o -> r.clientOrderId().equals(o.clientTag()))) {
            return;                 // code review 3 Nov 2026: this tag is already at the broker (a place that timed out
        }                           // and showed up late, a restart): never a second order with the same tag
        if (r.side() == OrderSide.BUY) {
            if (r.type() != OrderType.LIMIT) {
                throw refused("a buy is a limit order only, got " + r.type());
            }
            checkBuyQuantity(r.instrumentKey(), r.quantity());
            long all = heldAll(book, r.instrumentKey(), carried());
            if (all < 0) {
                // second review 16 Nov 2026: the account short of the contract across products (an NRML short carried or
                // sold by hand): our sells are refused while it is short, so a buy here could never be exited or stopped
                throw refused("buy of " + r.symbol() + ": the account is short " + (-all) + " of it across products: "
                        + "what this buys could not be sold again");
            }
            Set<String> held = ourContracts(book, product);
            if (!MANUAL_BUY.get() && !held.contains(r.instrumentKey()) && held.size() >= limits.maxOpenPositions()) {
                throw refused("max " + limits.maxOpenPositions() + " contracts of ours held or being bought: " + held);
            }
        } else {
            long free = free(book, r.instrumentKey(), r.clientOrderId(), product, carried());
            if (r.quantity() > free) {
                throw refused("sell " + r.quantity() + " of " + r.symbol() + " but only " + Math.max(0, free)
                        + " is held and not already being sold (in our product and across products): never short");
            }
        }
        broker.place(r);
    }

    @Override
    public void modify(String clientOrderId, long quantity, double limitPrice, double triggerPrice) {
        sells.lock();
        try {
            checkedModify(clientOrderId, quantity, limitPrice, triggerPrice);
        } finally {
            sells.unlock();
        }
    }

    private void checkedModify(String clientOrderId, long quantity, double limitPrice, double triggerPrice) {
        List<BrokerOrder> book = book(clientOrderId);
        String product = broker.product();
        BrokerOrder o = book.stream().filter(b -> clientOrderId.equals(b.clientTag())).findFirst().orElse(null);
        if (o != null && quantity > o.quantity()) {                     // a lower quantity only reduces risk
            if (o.side() == OrderSide.BUY) {
                checkBuyQuantity(o.instrumentKey(), quantity);
            } else {
                long free = free(book, o.instrumentKey(), clientOrderId, product, carried()) + o.filledQuantity();
                if (quantity > free) {
                    throw refused("modify " + clientOrderId + " to sell " + quantity + " but only " + Math.max(0, free)
                            + " is held: never short");
                }
            }
        }
        broker.modify(clientOrderId, quantity, limitPrice, triggerPrice);
    }

    /**
     * The order book the checks read. Review 8 Nov 2026: a read that fails (a timeout is UNKNOWN at the HTTP layer) means
     * nothing was sent, so it is rethrown as RETRYABLE "not sent", never as an order of unknown outcome (which kills the
     * account and abandons an exit). A lost session stays SESSION.
     */
    private List<BrokerOrder> book(String clientOrderId) {
        try {
            return broker.orders();
        } catch (BrokerException e) {
            if (e.kind() == BrokerException.Kind.SESSION) {
                throw e;
            }
            throw BrokerException.notSent("LIVE guard: the order book could not be read, " + clientOrderId
                    + " not sent: " + e.getMessage(), e);
        }
    }

    private void checkBuyQuantity(String instrumentKey, long quantity) {
        int lot = lotSize.applyAsInt(instrumentKey);
        if (lot <= 0) {
            throw refused(instrumentKey + " has no lot size at the broker");
        }
        if (quantity > (long) limits.maxLotsPerOrder() * lot) {
            throw refused("buy " + quantity + " is over " + limits.maxLotsPerOrder() + " lot(s) of " + lot);
        }
    }

    /** What the account carried into today (none when it cannot be read now: today's book alone, as before). */
    private java.util.Map<String, Long> carried() {
        return carriedOrNone(broker);
    }

    /**
     * {@code broker}'s carry into today, or none while it is not known (a failed read): the guard and the venue then go
     * by today's book alone, as before the carry was counted. A lost session is thrown.
     */
    static java.util.Map<String, Long> carriedOrNone(BrokerConnection broker) {
        try {
            return broker.carriedIn();
        } catch (BrokerException e) {
            if (e.kind() == BrokerException.Kind.SESSION) {
                throw e;
            }
            return java.util.Map.of();
        }
    }

    /** Our OMS's order tags ({@code F<intent><role><attempt>...}); a hand-placed order has none, another app's differs. */
    static final java.util.regex.Pattern OUR_TAG = java.util.regex.Pattern.compile("F\\d+[A-Z].*");

    static boolean ours(BrokerOrder o) {
        return o.clientTag() != null && OUR_TAG.matcher(o.clientTag()).matches();
    }

    /**
     * The contracts that take a {@code maxOpenPositions} slot: derivatives of {@code product} that our own orders hold
     * (our filled buys less our filled sells, at most what the account holds there) or are buying now. User 7 Dec 2026
     * (option 1 of the ZERODHA-1 review): four contracts bought by hand in Kite filled all three slots and the guard
     * refused 5 ma-cross entries, the day's TARGET winner among them; a hand trade no longer takes a slot (it was already
     * so for a hand NRML trade, 16 Nov 2026). The never-short and the short-across-products checks still read every order.
     */
    static Set<String> ourContracts(List<BrokerOrder> book, String product) {
        Set<String> held = new HashSet<>();
        for (BrokerOrder o : book) {                       // derivatives only: a share is no contract
            if (!ours(o) || !o.ofProduct(product) || !derivative(o.instrumentKey())) {
                continue;
            }
            if ((o.side() == OrderSide.BUY && !o.status().isTerminal())
                    || Math.min(heldOurs(book, o.instrumentKey(), product), held(book, o.instrumentKey(), product)) > 0) {
                held.add(o.instrumentKey());
            }
        }
        return held;
    }

    /** As {@link #held}, our own orders only. */
    static long heldOurs(List<BrokerOrder> book, String instrumentKey, String product) {
        long held = 0;
        for (BrokerOrder o : book) {
            if (ours(o) && instrumentKey.equals(o.instrumentKey()) && o.ofProduct(product)) {
                held += o.side() == OrderSide.BUY ? o.filledQuantity() : -o.filledQuantity();
            }
        }
        return held;
    }

    /**
     * Filled buys less filled sells of a contract in today's book, counting only orders of {@code product} (null: all).
     * 16 Nov 2026: the broker keeps MIS and NRML as separate positions, so an NRML buy by hand does not make an MIS sell
     * safe (it would be an MIS short), and does not count as a contract we hold.
     */
    static long held(List<BrokerOrder> book, String instrumentKey, String product) {
        long held = 0;
        for (BrokerOrder o : book) {
            if (instrumentKey.equals(o.instrumentKey()) && o.ofProduct(product)) {
                held += o.side() == OrderSide.BUY ? o.filledQuantity() : -o.filledQuantity();
            }
        }
        return held;
    }

    /**
     * What a sell of a contract may still sell: what is held less what other working sells (than {@code except}) could
     * sell, in our product (an NRML long does not cover an MIS sell) and across all products (16 Nov 2026: a hand NRML
     * sell of our MIS position leaves the account net flat; our MIS stop then selling too would leave an NRML short
     * nobody manages), whichever is less.
     */
    static long free(List<BrokerOrder> book, String instrumentKey, String except, String product,
                     java.util.Map<String, Long> carried) {
        long ours = held(book, instrumentKey, product) - workingSells(book, instrumentKey, except, product);
        long all = heldAll(book, instrumentKey, carried) - workingSells(book, instrumentKey, except, null);
        return Math.min(ours, all);
    }

    /** What is held of a contract in our product and across all products, whichever is less. */
    static long holds(List<BrokerOrder> book, String instrumentKey, String product, java.util.Map<String, Long> carried) {
        return Math.min(held(book, instrumentKey, product), heldAll(book, instrumentKey, carried));
    }

    /**
     * What the account holds of a contract across all products: what it carried into today plus today's filled buys less
     * filled sells of every product (a carried short is negative).
     */
    static long heldAll(List<BrokerOrder> book, String instrumentKey, java.util.Map<String, Long> carried) {
        return held(book, instrumentKey, null) + carried.getOrDefault(instrumentKey, 0L);
    }

    /** What working sells of a contract (other than {@code except}, of {@code product}; null: all) could still sell. */
    static long workingSells(List<BrokerOrder> book, String instrumentKey, String except, String product) {
        long working = 0;
        for (BrokerOrder o : book) {
            if (instrumentKey.equals(o.instrumentKey()) && o.ofProduct(product) && o.side() == OrderSide.SELL
                    && !o.status().isTerminal()
                    && !Objects.equals(o.clientTag(), except)) {               // a hand-placed order has no tag
                working += o.quantity() - o.filledQuantity();
            }
        }
        return working;
    }

    private static boolean derivative(String instrumentKey) {
        return instrumentKey != null && (instrumentKey.startsWith("NSE_FO|") || instrumentKey.startsWith("BSE_FO|"));
    }

    private static BrokerException refused(String why) {
        return new Refusal("LIVE guard: " + why);
    }

    /**
     * An order the guard refused (TERMINAL, nothing sent). Review 8 Nov 2026: told apart from a broker's own refusal, so
     * a protective stop the guard refuses (the broker holds less than our book) is not answered with an emergency sell,
     * which the guard would refuse too.
     */
    public static final class Refusal extends BrokerException {
        Refusal(String message) {
            super(BrokerException.Kind.TERMINAL, message);
        }
    }

    @Override
    public void cancel(String clientOrderId) {
        broker.cancel(clientOrderId);
    }

    @Override
    public String name() {
        return broker.name();
    }

    @Override
    public String product() {
        return broker.product();
    }

    @Override
    public BrokerCapabilities capabilities() {
        return broker.capabilities();
    }

    @Override
    public double availableFunds() {
        return broker.availableFunds();
    }

    @Override
    public Quote quote(String instrumentKey) {
        return broker.quote(instrumentKey);
    }

    @Override
    public List<BrokerOrder> orders() {
        return broker.orders();
    }

    @Override
    public List<BrokerTrade> trades() {
        return broker.trades();
    }

    @Override
    public List<BrokerPosition> positions() {
        return broker.positions();
    }

    @Override
    public java.util.Map<String, Long> carriedIn() {
        return broker.carriedIn();
    }

    @Override
    public int poll() {
        return broker.poll();
    }

    @Override
    public void onUpdate(Consumer<OrderUpdate> listener) {
        broker.onUpdate(listener);
    }

    @Override
    public void close() {
        broker.close();
    }
}
