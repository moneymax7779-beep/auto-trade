package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import org.junit.jupiter.api.Test;

import com.autotrade.broker.BrokerCapabilities;
import com.autotrade.broker.BrokerConnection;
import com.autotrade.broker.BrokerException;
import com.autotrade.broker.BrokerOrder;
import com.autotrade.broker.BrokerPosition;
import com.autotrade.broker.BrokerTrade;
import com.autotrade.broker.OrderRequest;
import com.autotrade.broker.OrderSide;
import com.autotrade.broker.OrderStatus;
import com.autotrade.broker.OrderType;
import com.autotrade.broker.OrderUpdate;
import com.autotrade.broker.Quote;

/** LiveGuard against an order book that also holds the owner's own hand-placed orders (code review 3 Nov 2026). */
class LiveGuardTest {

    private static final String CE = "NSE_FO|47168", PE = "NSE_FO|47169";
    private static final int LOT = 75;

    private final List<BrokerOrder> book = new ArrayList<>();
    private final List<OrderRequest> sent = new ArrayList<>();
    private BrokerException nextRead;                          // the next order-book read fails with this
    private final java.util.Map<String, Long> carried = new java.util.HashMap<>();   // overnight positions, all products
    private BrokerOrder searchHit;                             // what the gateway's own look-up by tag finds outside the book
    private final LiveGuard guard = new LiveGuard(new Book(), new FollowerRisk.LiveLimits(1, 2, Set.of("ma-cross")),
            key -> LOT);

    @Test
    void aHandPlacedSellWithoutATagIsCountedNotACrash() {
        book.add(order("F1", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        book.add(order(null, CE, OrderSide.SELL, OrderStatus.OPEN, LOT, 0));          // the owner's own sell, no tag
        assertThatThrownBy(() -> guard.place(sell("F1S1", CE, LOT)))
                .isInstanceOfSatisfying(BrokerException.class, e -> assertThat(e.kind()).isEqualTo(BrokerException.Kind.TERMINAL))
                .hasMessageContaining("never short");
        assertThat(sent).isEmpty();
    }

    @Test
    void anOrderIsFoundByItsTagOnlyInTheDaysBookNeverByTheGatewaysSearch() {
        // review 8 Dec 2026 (Upstox LIVE): UpstoxGateway.orderByTag falls back to Upstox's order history by tag; the guard
        // (and so the canary's READ_BY_TAG, the venue and the slot count) must read the book alone, so a book that drops
        // our tags shows at the canary instead of passing it while every guard check takes our orders for hand orders
        searchHit = order("F1E1", CE, OrderSide.BUY, OrderStatus.OPEN, LOT, 0);
        book.add(order(null, CE, OrderSide.BUY, OrderStatus.OPEN, LOT, 0));            // the same order, its tag dropped
        assertThat(guard.orderByTag("F1E1")).isEmpty();
        book.add(order("F1E1", CE, OrderSide.BUY, OrderStatus.OPEN, LOT, 0));
        assertThat(guard.orderByTag("F1E1")).isPresent();
    }

    @Test
    void sharesBoughtByHandAreNotContractsHeld() {
        book.add(order(null, "NSE|2885", OrderSide.BUY, OrderStatus.FILLED, 10, 10));
        book.add(order(null, "NSE|1594", OrderSide.BUY, OrderStatus.FILLED, 5, 5));
        guard.place(buy("F2", CE, LOT));
        assertThat(sent).hasSize(1);
    }

    @Test
    void aThirdContractIsRefused() {
        book.add(order("F1E1", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        book.add(order("F2E1", PE, OrderSide.BUY, OrderStatus.OPEN, LOT, 0));
        assertThatThrownBy(() -> guard.place(buy("F3", "NSE_FO|47170", LOT))).hasMessageContaining("max 2 contracts");
        assertThatThrownBy(() -> guard.place(buy("F4", CE, 2 * LOT))).hasMessageContaining("over 1 lot");
        assertThat(sent).isEmpty();
    }

    @Test
    void aTagAlreadyAtTheBrokerIsNeverSentAgain() {
        book.add(order("F1", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        book.add(order("F1X", CE, OrderSide.SELL, OrderStatus.OPEN, LOT, 0));   // an exit that timed out, then showed up
        guard.place(sell("F1X", CE, LOT));                                        // the retry with the same tag
        guard.place(buy("F1", CE, LOT));
        assertThat(sent).isEmpty();
    }

    @Test
    void aBookReadThatFailsBeforeAPlaceIsRetryableNotSentNeverUnknown() {
        // review 8 Nov 2026: a read timeout here was UNKNOWN, so the venue recorded ORDER_UNKNOWN for an order never sent
        book.add(order("F1", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        nextRead = new BrokerException(BrokerException.Kind.UNKNOWN, "GET /orders timed out");
        assertThatThrownBy(() -> guard.place(sell("F1X1", CE, LOT)))
                .isInstanceOfSatisfying(BrokerException.class, e -> {
                    assertThat(e.kind()).isEqualTo(BrokerException.Kind.RETRYABLE);
                    // code review 7 Dec 2026: certainly not sent, so a person's exit may send it again (NOT_SENT)
                    assertThat(e.isNotSent()).isTrue();
                })
                .hasMessageContaining("not sent");
        nextRead = new BrokerException(BrokerException.Kind.RETRYABLE, "HTTP 500");
        assertThatThrownBy(() -> guard.modify("F1S1", LOT, 70, 75))
                .isInstanceOfSatisfying(BrokerException.class, e -> assertThat(e.kind()).isEqualTo(BrokerException.Kind.RETRYABLE));
        nextRead = new BrokerException(BrokerException.Kind.SESSION, "token expired");
        assertThatThrownBy(() -> guard.place(sell("F1X1", CE, LOT)))
                .isInstanceOfSatisfying(BrokerException.class, e -> assertThat(e.kind()).isEqualTo(BrokerException.Kind.SESSION));
        assertThat(sent).isEmpty();
        guard.place(sell("F1X1", CE, LOT));                                       // the book is back: sent
        assertThat(sent).hasSize(1);
    }

    /**
     * User 7 Dec 2026: a person's exit runs beside the account's turn now. Two sells of one contract that read the book
     * at the same moment would both see it held and both be sent (a short); the guard checks and sends them one at a time.
     */
    @Test
    void twoSellsAtTheSameMomentNeverBothPassTheShortCheck() throws Exception {
        List<BrokerOrder> live = new java.util.concurrent.CopyOnWriteArrayList<>(List.of(order("F1", CE, OrderSide.BUY,
                OrderStatus.FILLED, LOT, LOT)));
        Book plain = new Book();
        BrokerConnection slow = (BrokerConnection) java.lang.reflect.Proxy.newProxyInstance(
                BrokerConnection.class.getClassLoader(), new Class<?>[] {BrokerConnection.class}, (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "orders" -> {
                            Thread.sleep(200);                            // a slow read: both would read before either sends
                            return List.copyOf(live);
                        }
                        case "place" -> {
                            OrderRequest r = (OrderRequest) args[0];
                            live.add(order(r.clientOrderId(), r.instrumentKey(), r.side(), OrderStatus.OPEN, r.quantity(), 0));
                            return null;
                        }
                        default -> {
                            return m.invoke(plain, args);
                        }
                    }
                });
        LiveGuard both = new LiveGuard(slow, new FollowerRisk.LiveLimits(1, 2, Set.of("ma-cross")), key -> LOT);
        java.util.concurrent.ExecutorService two = java.util.concurrent.Executors.newFixedThreadPool(2);
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.Future<?> exit = two.submit(() -> {
            go.await();
            both.place(sell("F1X1", CE, LOT));
            return null;
        });
        java.util.concurrent.Future<?> stop = two.submit(() -> {
            go.await();
            both.place(sell("F1S1", CE, LOT));
            return null;
        });
        go.countDown();
        int refused = 0;
        for (java.util.concurrent.Future<?> f : List.of(exit, stop)) {
            try {
                f.get(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                assertThat(e.getCause()).isInstanceOf(LiveGuard.Refusal.class).hasMessageContaining("never short");
                refused++;
            }
        }
        two.shutdown();
        assertThat(refused).isEqualTo(1);
        assertThat(live.stream().filter(o -> o.side() == OrderSide.SELL)).hasSize(1);
    }

    /**
     * User 7 Dec 2026 (ZERODHA-1): four MIS contracts bought by hand in Kite filled all the slots and the guard refused 5
     * ma-cross entries. Only our own orders take a slot: what we hold (not sold, by us or by hand) or are buying now.
     */
    @Test
    void handMisTradesTakeNoSlotOursStill() {
        book.add(order(null, CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));                 // hand, Kite web
        book.add(order(null, PE, OrderSide.BUY, OrderStatus.OPEN, LOT, 0));                     // hand, still buying
        book.add(order("sensibull", "NSE_FO|47170", OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));   // another app's tag
        guard.place(buy("F11E1", "NSE_FO|47171", LOT));
        assertThat(sent).as("3 hand contracts held, a slot free").hasSize(1);

        book.add(order("F11E1", "NSE_FO|47171", OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));  // ours: held
        book.add(order("F12E1", "NSE_FO|47172", OrderSide.BUY, OrderStatus.OPEN, LOT, 0));      // ours: being bought
        assertThatThrownBy(() -> guard.place(buy("F13E1", "NSE_FO|47173", LOT)))
                .hasMessageContaining("max 2 contracts of ours").hasMessageContaining("47171").hasMessageContaining("47172")
                .hasMessageNotContaining("47168").hasMessageNotContaining("47170");
        guard.place(buy("F11E2", "NSE_FO|47171", LOT));                    // a contract already ours takes no new slot
        assertThat(sent).hasSize(2);

        book.add(order(null, "NSE_FO|47171", OrderSide.SELL, OrderStatus.FILLED, LOT, LOT));   // ours sold by hand
        guard.place(buy("F13E2", "NSE_FO|47173", LOT));
        assertThat(sent).as("our contract sold by hand frees its slot").hasSize(3);
        assertThat(LiveGuard.ourContracts(book, "MIS")).containsExactly("NSE_FO|47172");
    }

    /** User 10 Dec 2026: a trader's manual LIVE buy honors only the account's loss limit: the contracts cap lets it by. */
    @Test
    void aManualBuyIsNotRefusedByTheContractsCapItsOtherChecksStay() {
        book.add(order("F11E1", "NSE_FO|47171", OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        book.add(order("F12E1", "NSE_FO|47172", OrderSide.BUY, OrderStatus.FILLED, LOT, LOT));
        assertThatThrownBy(() -> guard.place(buy("F13E1", "NSE_FO|47173", LOT))).hasMessageContaining("max 2 contracts");
        LiveGuard.manual(() -> { guard.place(buy("F13E1", "NSE_FO|47173", LOT)); return null; });
        assertThat(sent).as("the manual buy, past the cap").hasSize(1);
        assertThatThrownBy(() -> guard.place(buy("F14E1", "NSE_FO|47174", LOT)))
                .as("the flag holds for that place only").hasMessageContaining("max 2 contracts");
        assertThatThrownBy(() -> LiveGuard.manual(() -> { guard.place(buy("F15E1", "NSE_FO|47175", 100 * LOT)); return null; }))
                .as("lots per order still checked").hasMessageContaining("is over");
    }

    @Test
    void handNrmlOrdersNeitherTakeAContractSlotNorMakeAnMisSellSafe() {
        // validation 16 Nov 2026: ZERODHA-1's hand trades are NRML; the guard counted them as MIS holdings
        book.add(order(null, CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "NRML"));      // hand NRML long
        book.add(order(null, PE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "NRML"));
        book.add(order(null, "NSE_FO|47170", OrderSide.BUY, OrderStatus.OPEN, LOT, 0, "NRML"));
        assertThatThrownBy(() -> guard.place(sell("F7S1", CE, LOT))).hasMessageContaining("never short");  // no MIS short
        guard.place(buy("F8", "NSE_FO|47171", LOT));                                     // slots are ours only
        assertThat(sent).hasSize(1);
        book.add(order("F9", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "MIS"));
        guard.place(sell("F9S1", CE, LOT));                                              // our own MIS buy: held
        assertThat(sent).hasSize(2);
    }

    @Test
    void aSellThatWouldLeaveTheAccountNetShortAcrossProductsIsRefused() {
        // review 16 Nov 2026: our MIS long sold by hand as NRML; our MIS stop selling too would leave an NRML short
        book.add(order("F5", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "MIS"));
        book.add(order(null, CE, OrderSide.SELL, OrderStatus.FILLED, LOT, LOT, "NRML"));
        assertThatThrownBy(() -> guard.place(sell("F5S1", CE, LOT))).isInstanceOf(LiveGuard.Refusal.class)
                .hasMessageContaining("across products");
        assertThat(LiveGuard.holds(book, CE, "MIS", java.util.Map.of())).isZero();
        assertThat(sent).isEmpty();
    }

    @Test
    void anNrmlLotCarriedOvernightAndSoldByHandTodayDoesNotBlockOurExit() {
        // review 16 Nov 2026 (D1): today's book alone showed only the NRML sell, which netted out our MIS buy: our stop
        // and exit were refused and the position was left to the broker's square-off
        carried.put(CE, (long) LOT);                                                     // 75 NRML carried in
        book.add(order(null, CE, OrderSide.SELL, OrderStatus.FILLED, LOT, LOT, "NRML"));  // sold by hand today
        book.add(order("F6", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "MIS"));   // our entry
        guard.place(sell("F6S1", CE, LOT));
        assertThat(sent).hasSize(1);
        assertThat(LiveGuard.holds(book, CE, "MIS", carried)).isEqualTo(LOT);
        assertThat(LiveGuard.holds(book, CE, "MIS", java.util.Map.of())).as("without the carry: blocked").isZero();
    }

    @Test
    void aShortCarriedOvernightStillNeverLetsOurSellsAddToIt() {
        // the rule stays "never below zero across products": a carried NRML short against our MIS long is the account
        // already flat; our sell would make it short again
        carried.put(CE, -(long) LOT);
        assertThatThrownBy(() -> guard.place(buy("F7", CE, LOT))).as("second review: no buy that could not be exited")
                .isInstanceOf(LiveGuard.Refusal.class).hasMessageContaining("short " + LOT);
        book.add(order("F7", CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, "MIS"));      // bought by hand meanwhile
        assertThatThrownBy(() -> guard.place(sell("F7S1", CE, LOT))).hasMessageContaining("across products");
        assertThat(sent).isEmpty();
    }

    @Test
    void anOrderOfUnknownProductIsCounted() {
        book.add(order(null, CE, OrderSide.BUY, OrderStatus.FILLED, LOT, LOT, null));
        guard.place(sell("F1S1", CE, LOT));
        assertThat(sent).hasSize(1);
    }

    @Test
    void aGuardRefusalIsToldApartFromTheBrokers() {
        assertThatThrownBy(() -> guard.place(sell("F9S1", CE, LOT))).isInstanceOf(LiveGuard.Refusal.class);
    }

    private static BrokerOrder order(String tag, String key, OrderSide side, OrderStatus status, long quantity, long filled) {
        return order(tag, key, side, status, quantity, filled, "MIS");
    }

    private static BrokerOrder order(String tag, String key, OrderSide side, OrderStatus status, long quantity, long filled,
                                     String product) {
        return new BrokerOrder(tag, "B" + key + side + quantity + product, key, "SYM", side, OrderType.LIMIT, quantity,
                filled, 100, 100, 0, status, status.name(), null, Instant.now(), product);
    }

    private static OrderRequest buy(String tag, String key, long quantity) {
        return new OrderRequest(tag, 1, key, "SYM", "NFO", OrderSide.BUY, OrderType.LIMIT, quantity, 100, 0, tag);
    }

    private static OrderRequest sell(String tag, String key, long quantity) {
        return new OrderRequest(tag, 1, key, "SYM", "NFO", OrderSide.SELL, OrderType.STOP_LIMIT, quantity, 70, 75, tag);
    }

    private final class Book implements BrokerConnection {

        @Override
        public List<BrokerOrder> orders() {
            BrokerException e = nextRead;
            nextRead = null;
            if (e != null) {
                throw e;
            }
            return List.copyOf(book);
        }

        @Override
        public java.util.Optional<BrokerOrder> orderByTag(String tag) {
            return searchHit != null && tag.equals(searchHit.clientTag()) ? java.util.Optional.of(searchHit)
                    : BrokerConnection.super.orderByTag(tag);
        }

        @Override
        public void place(OrderRequest request) {
            sent.add(request);
        }

        @Override
        public String name() {
            return "TEST";
        }

        @Override
        public String product() {
            return "MIS";
        }

        @Override
        public BrokerCapabilities capabilities() {
            return null;
        }

        @Override
        public void onUpdate(Consumer<OrderUpdate> listener) {
        }

        @Override
        public void modify(String clientOrderId, long quantity, double limitPrice, double triggerPrice) {
        }

        @Override
        public void cancel(String clientOrderId) {
        }

        @Override
        public List<BrokerPosition> positions() {
            return List.of();
        }

        @Override
        public java.util.Map<String, Long> carriedIn() {
            return java.util.Map.copyOf(carried);
        }

        @Override
        public double availableFunds() {
            return 0;
        }

        @Override
        public Quote quote(String instrumentKey) {
            return null;
        }

        @Override
        public List<BrokerTrade> trades() {
            return List.of();
        }

        @Override
        public int poll() {
            return 0;
        }
    }
}
