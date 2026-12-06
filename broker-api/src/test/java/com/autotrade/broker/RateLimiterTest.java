package com.autotrade.broker;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class RateLimiterTest {

    @Test
    void neverMoreThanTheRateInAnyRollingSecond() throws Exception {
        RateLimiter limiter = new RateLimiter(3);
        List<Long> at = new CopyOnWriteArrayList<>();
        Thread[] callers = new Thread[8];
        for (int i = 0; i < callers.length; i++) {
            boolean urgent = i % 3 == 0;
            callers[i] = Thread.ofVirtual().start(() -> {
                try {
                    if (urgent) {
                        RateLimiter.urgent(() -> {
                            limiter.acquire();
                            return null;
                        });
                    } else {
                        limiter.acquire();
                    }
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                at.add(System.nanoTime());
            });
        }
        for (Thread t : callers) {
            t.join(10_000);
        }
        List<Long> sorted = at.stream().sorted().toList();
        assertThat(sorted).hasSize(8);
        for (int i = 3; i < sorted.size(); i++) {
            assertThat(sorted.get(i) - sorted.get(i - 3)).as("permit %d and the 3rd before it", i)
                    .isGreaterThanOrEqualTo(990_000_000L);
        }
    }

    @Test
    void aPersonsExitTakesTheNextPermitAheadOfTheQueuedOrdinaryCallers() throws Exception {
        // user 6 Dec 2026: Kite's quote API is one call a second for the whole app; an exit's quote waited behind the
        // marks and chases of every account. Here two ordinary callers queue first; the exit still gets the next permit
        RateLimiter limiter = new RateLimiter(1);
        limiter.acquire();                                       // the window is full for the next second
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch queued = new CountDownLatch(2);
        Thread a = Thread.ofVirtual().start(() -> { queued.countDown(); limiter.acquire(); order.add("mark"); });
        Thread b = Thread.ofVirtual().start(() -> { queued.countDown(); limiter.acquire(); order.add("chase"); });
        queued.await(2, TimeUnit.SECONDS);
        Thread.sleep(100);                                       // both are waiting inside acquire
        long asked = System.nanoTime();
        RateLimiter.urgent(() -> {
            limiter.acquire();
            order.add("exit");
            return null;
        });
        long waited = (System.nanoTime() - asked) / 1_000_000;
        a.join(5_000);
        b.join(5_000);
        assertThat(order.getFirst()).isEqualTo("exit");
        assertThat(order).containsExactlyInAnyOrder("exit", "mark", "chase");
        assertThat(waited).as("ms: at most the rest of the full second, never behind the queue").isLessThan(1_000);
        assertThat(RateLimiter.isUrgent()).isFalse();
    }
}
