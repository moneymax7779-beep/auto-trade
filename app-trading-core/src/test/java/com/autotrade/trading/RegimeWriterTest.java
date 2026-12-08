package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;

import com.autotrade.features.regime.RegimeSnapshot;

/** Regime Phase 0: the writer never blocks or throws into the session, and every lost row is counted. */
class RegimeWriterTest {

    static RegimeSnapshot snapshot(String underlying, Instant at) {
        return new RegimeSnapshot(underlying, LocalDate.of(2026, 12, 7), at, at.minusSeconds(1), RegimeSnapshot.VERSION,
                "hash", RegimeSnapshot.OK, 130, 0, 1, 2, 3, 0.4, 0.3, 22, 25, 1.2, 2.5, 0.11, 11.2, 1.5, -0.2, 0.98, 1.1,
                0.9, 1, 700, false, 165, -3.5, 0.6, Double.NaN, 0.12, 1.4, -2.2, 0.3);
    }

    /** A DataSource whose connections always fail (the database is down). */
    static DataSource failing(CountDownLatch calls) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getConnection")) {
                        calls.countDown();
                        throw new SQLException("database down");
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    @Test
    void aDatabaseFailureIsCountedNeverThrown() throws Exception {
        CountDownLatch calls = new CountDownLatch(1);
        RegimeWriter writer = new RegimeWriter(failing(calls));
        assertThatCode(() -> {
            for (int i = 0; i < 50; i++) {
                writer.add(1, snapshot("NIFTY", Instant.parse("2026-12-07T05:00:00Z").plusSeconds(60L * i)));
            }
        }).doesNotThrowAnyException();
        assertThat(calls.await(10, TimeUnit.SECONDS)).isTrue();
        writer.close();
        assertThat(writer.failed()).isEqualTo(50);
        assertThat(writer.written()).isZero();
        assertThat(writer.dropped()).isZero();
    }

    @Test
    void aFullQueueDropsAndCountsWithoutBlocking() {
        CountDownLatch never = new CountDownLatch(1);
        // a connection that hangs keeps the writer thread busy, so the queue fills
        DataSource hanging = (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, args) -> {
                    never.await(2, TimeUnit.SECONDS);
                    throw new SQLException("slow database");
                });
        RegimeWriter writer = new RegimeWriter(hanging, 10);
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            writer.add(1, snapshot("NIFTY", Instant.parse("2026-12-07T05:00:00Z").plusSeconds(60L * i)));
        }
        assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).as("add never waits").isLessThan(500);
        writer.close();
        // the queue holds 10 and the writer thread may hold one batch it took before the database hung
        assertThat(writer.dropped()).isGreaterThanOrEqualTo(100 - 10 - 11);
        assertThat(writer.dropped() + writer.failed() + writer.written()).isEqualTo(100);
    }

    @Test
    void afterCloseRowsAreDroppedNotLost() {
        RegimeWriter writer = new RegimeWriter(failing(new CountDownLatch(1)));
        writer.close();
        writer.add(1, snapshot("NIFTY", Instant.parse("2026-12-07T05:00:00Z")));
        assertThat(writer.dropped()).isEqualTo(1);
    }
}
