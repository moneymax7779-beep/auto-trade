package com.autotrade.execution;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * One account's exits against its turn's account-wide book-keeping (user 7 Dec 2026, exits off the account's lane).
 * <ul>
 *   <li>Exits share it ({@link #enterExit}): any number at once, each selling its own positions under
 *       {@link PositionLocks}.</li>
 *   <li>The turn's account-wide steps hold it alone, and only try ({@link #tryTurn}): booking the broker stops' fills,
 *       late fills, re-arming stops, the daily-loss check, the reconciliation's verdict. While an exit runs they wait for
 *       the next turn: they read the broker's book and would book or cut what the exit is selling right now.</li>
 *   <li>{@link #epoch()} moves when an exit starts and when it ends: a reconciliation that read the broker before an exit
 *       ran does not judge on that read ({@link #tryTurnSince}).</li>
 * </ul>
 * An exit waits at most for one such step, never for the turn.
 */
public final class ExitGate {

    /** The gate of replays and tests: always open, nothing to wait for. */
    public static final ExitGate OPEN = new ExitGate(true);

    private final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
    private final AtomicLong epoch = new AtomicLong();
    private final boolean open;

    public ExitGate() {
        this(false);
    }

    private ExitGate(boolean open) {
        this.open = open;
    }

    /**
     * The turn's account-wide step: true when no exit runs or waits (release with {@link #endTurn}); never waits. Code
     * review 7 Dec 2026: a write lock's tryLock barges past queued threads, so without the queue check the turn's four
     * steps could each go ahead of an exit already waiting, and the exit would wait for all of them (each may be a slow
     * broker read) instead of the one step it found running.
     */
    public boolean tryTurn() {
        return open || !lock.hasQueuedThreads() && lock.writeLock().tryLock();
    }

    /** As {@link #tryTurn}, and only when no exit started or ended since {@code since} ({@link #epoch()}). */
    public boolean tryTurnSince(long since) {
        if (!tryTurn()) {
            return false;
        }
        if (epoch.get() != since) {
            endTurn();
            return false;
        }
        return true;
    }

    public void endTurn() {
        if (!open && lock.isWriteLockedByCurrentThread()) {
            lock.writeLock().unlock();
        }
    }

    /** An exit starts: waits at most {@code wait} for a turn step that holds the gate; false when not got. */
    public boolean enterExit(Duration wait) {
        try {
            if (!lock.readLock().tryLock(Math.max(0, wait.toMillis()), TimeUnit.MILLISECONDS)) {
                return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        epoch.incrementAndGet();
        return true;
    }

    public void leaveExit() {
        epoch.incrementAndGet();
        lock.readLock().unlock();
    }

    /** Moves when an exit starts or ends. */
    public long epoch() {
        return epoch.get();
    }

    /** Whether an exit waits for the gate now (a turn step holds it). */
    boolean exitsWaiting() {
        return lock.hasQueuedThreads();
    }

    /** Whether an exit runs now. */
    public boolean exitsRunning() {
        return lock.getReadLockCount() > 0;
    }
}
