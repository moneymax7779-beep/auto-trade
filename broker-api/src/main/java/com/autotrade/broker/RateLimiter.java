package com.autotrade.broker;

import java.util.concurrent.Callable;

/**
 * At most {@code perSecond} permits in any rolling second. Callers wait for a permit: an account's order limiter has one
 * caller, its lane; the quote and read limiters of an app are shared by every account and route on that app. Shared by
 * every broker adapter (8 Nov 2026).
 *
 * <p>Urgent callers first (user 6 Dec 2026, "the exit button should immediately trigger the broker exit"): a person's
 * exit runs its broker calls inside {@link #urgent}, and while an urgent caller waits for a permit no ordinary caller
 * takes one. Kite's quote limiter is one call a second for the whole app, so on Fri 4 Dec 2026 a manual exit's quote
 * could queue behind every account's marks, chases and probes. The rate itself is never exceeded: a permit is only given
 * under the lock when the oldest of the last {@code perSecond} permits is a second old.
 */
public final class RateLimiter {

    private static final ThreadLocal<Integer> URGENT = ThreadLocal.withInitial(() -> 0);

    private final long[] stamps;
    private int next;
    private int urgentWaiting;                                // guarded by this

    public RateLimiter(int perSecond) {
        this.stamps = new long[perSecond];
        java.util.Arrays.fill(stamps, Long.MIN_VALUE);
    }

    /** Runs {@code work} with this thread's broker calls ahead of ordinary callers (a person's exit). */
    public static <T> T urgent(Callable<T> work) throws Exception {
        URGENT.set(URGENT.get() + 1);
        try {
            return work.call();
        } finally {
            int left = URGENT.get() - 1;
            if (left <= 0) {
                URGENT.remove();
            } else {
                URGENT.set(left);
            }
        }
    }

    /** Whether this thread runs inside {@link #urgent}. */
    public static boolean isUrgent() {
        return URGENT.get() > 0;
    }

    public synchronized void acquire() {
        boolean urgent = isUrgent();
        if (urgent) {
            urgentWaiting++;
        }
        try {
            while (true) {
                if (!urgent && urgentWaiting > 0) {
                    if (!waitFor(50_000_000L)) {
                        break;                                // interrupted: the permit is taken now, as before
                    }
                    continue;
                }
                long now = System.nanoTime();
                long oldest = stamps[next];
                long wait = oldest == Long.MIN_VALUE ? 0 : oldest + 1_000_000_000L - now;
                if (wait <= 0) {
                    break;
                }
                // wait(), not sleep(): the lock is given up meanwhile, so an urgent caller that arrives now can take the
                // next permit; every waiter checks the window again when it wakes
                if (!waitFor(wait)) {
                    break;
                }
            }
            stamps[next] = System.nanoTime();
            next = (next + 1) % stamps.length;
        } finally {
            if (urgent) {
                urgentWaiting--;
            }
            notifyAll();
        }
    }

    /** Waits up to {@code nanos} (lock held by the caller); false when interrupted (the flag is set again). */
    private boolean waitFor(long nanos) {
        try {
            wait(Math.max(0, nanos / 1_000_000), (int) (nanos % 1_000_000));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
