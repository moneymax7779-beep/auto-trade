package com.autotrade.execution;

import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * The moment a person's exit reached the broker (user 6 Dec 2026: "the exit button should immediately trigger the broker
 * exit"): the Exit button shows the broker's acceptance of the sell order, not the fill a chase may take seconds to get.
 * The exit runs inside {@link #listen} on the account's lane; {@link BrokerVenue} calls {@link #placed} as soon as the
 * broker accepted an EMERGENCY_EXIT order. A simulated venue has no ack: its exit simply finishes.
 */
public final class ExitAck {

    private static final ThreadLocal<Consumer<String>> LISTENER = new ThreadLocal<>();

    private ExitAck() {
    }

    /** Runs {@code work} with {@code listener} told of each exit order the broker accepted (null: nobody listens). */
    public static <T> T listen(Consumer<String> listener, Callable<T> work) throws Exception {
        Consumer<String> before = LISTENER.get();
        LISTENER.set(listener);
        try {
            return work.call();
        } finally {
            if (before == null) {
                LISTENER.remove();
            } else {
                LISTENER.set(before);
            }
        }
    }

    /** Whether a person's exit runs on this thread now (its broker calls skip reads made just before). */
    static boolean listening() {
        return LISTENER.get() != null;
    }

    /** An exit order was accepted by the broker; {@code line} says what was sent. Never throws. */
    static void placed(String line) {
        Consumer<String> listener = LISTENER.get();
        if (listener == null) {
            return;
        }
        try {
            listener.accept(line);
        } catch (RuntimeException e) {
            // the listener only shows the ack; the exit goes on whatever it does
        }
    }
}
