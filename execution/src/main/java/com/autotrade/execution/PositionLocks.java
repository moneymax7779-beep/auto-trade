package com.autotrade.execution;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One lock per open position, for everything that sells it, re-stops it, adds to it or books a fill of it (user 7 Dec
 * 2026: "exit has become dead slow ... find best optimal robust concurrent positions exit"). A person's exit no longer
 * waits for the account's whole turn: it runs on its own thread and takes only the locks of the positions it sells.
 * <ul>
 *   <li>an exit <b>waits</b> for its position's lock (at most the one step that holds it: a strategy exit's chase, a
 *       stop being placed), then reads the position again;</li>
 *   <li>the account's turn only <b>tries</b> it: a position an exit is selling is left for the next turn (PENDING), never
 *       waited for, so a turn never blocks on an exit.</li>
 * </ul>
 * Process-wide: the account's lease makes this worker the only one that sends its orders. Reentrant: a flatten inside a
 * step that already holds the lock takes it again.
 */
public final class PositionLocks {

    /**
     * Never trimmed (code review 7 Dec 2026): dropping a free lock raced a thread that had just looked it up and was about
     * to take it, so two threads could each hold "the" lock of one position, and an unlock could miss the lock held (the
     * position then busy for good). One small lock per position the process touched: a few thousand at most a week.
     */
    private static final Map<Long, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    private PositionLocks() {
    }

    private static ReentrantLock of(long positionId) {
        return LOCKS.computeIfAbsent(positionId, id -> new ReentrantLock());
    }

    /** The turn's try: true when held now (release with {@link #unlock}); false while an exit holds it. */
    public static boolean tryLock(long positionId) {
        return of(positionId).tryLock();
    }

    /** An exit's wait, at most {@code wait}; false when it was not got (the thread's interrupt flag is kept). */
    public static boolean lock(long positionId, Duration wait) {
        try {
            return of(positionId).tryLock(Math.max(0, wait.toMillis()), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public static void unlock(long positionId) {
        ReentrantLock lock = LOCKS.get(positionId);
        if (lock == null || !lock.isHeldByCurrentThread()) {
            return;
        }
        lock.unlock();
    }

    /** Whether some thread holds the position's lock now (an exit is selling it). */
    public static boolean busy(long positionId) {
        ReentrantLock lock = LOCKS.get(positionId);
        return lock != null && lock.isLocked();
    }
}
