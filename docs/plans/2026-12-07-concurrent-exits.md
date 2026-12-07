# Concurrent position exits (7 Dec 2026)

User, 7 Dec 2026: "exit has become dead slow, ravali kite failed to close on broker -- these are very serious concerns
I want you to find best optimal robust concurrent positions exit, no exception to this, we are losing money."

Branch `feature/concurrent-exits` (from main bff59c6d). No schema change.

## What happened on 7 Dec (GCP, read only)

| Account | What | Evidence |
|---|---|---|
| Ravali Kotak Neo 2 (21) | EMERGENCY_EXIT order 848 at 09:24:37 **REJECTED by our own LIVE guard**: "the order book could not be read, … not sent: GET /quick/user/orders timed out". Nothing tried again; the stop was re-armed (849); the position was sold by hand, booked by the reconciler as MANUAL_EXIT at 09:28:47. Kotak's positions read had timed out repeatedly 09:14–09:23. | `exec.order_execution`, `audit_log`, container log |
| myzerodha (36) | First exit click ~14:16:35 waited **288.6 s for the account's lane**; 4 clicks queued, 3 callers hit the 120 s `TimeoutException` at `ExecutionLoop.onLane`; sold 14:21:23 (order 904). | audit `lane_wait_ms`, container log |
| ZERODHA-1 (1) | lane waits 49 s and 87 s | audit |
| Ravali (21), admin exit 36 | 35 s, 89 s | audit |

Two separate faults:

1. **An exit waited for the account's whole turn.** Every exit ran on the account's single lane, behind the turn
   (reconciliation, stop booking, late fills, re-stops, entries), and behind any other exit. One slow broker read in the
   turn held every exit of that account.
2. **An exit whose order was never sent was never tried again.** The LIVE guard's order-book read failing is
   `RETRYABLE`, but the exit booked it as `BROKER_REJECTED` and stopped; the rest was re-stopped and left open.

The logs do not say what held account 36's lane for 288 s (no lock waits in Postgres; no thread dump). That is not
proven; a lane watchdog now logs the lane thread's stack when a turn runs over 20 s, so the next one is visible.

## Design

- **A person's exit runs on an exit thread, never on the lane** (`ExecutionLoop.exitNow`, pool `exit-run-*`). It needs
  the account's lease held by this worker (otherwise the old lane path). Its broker calls go first on the shared rate
  limiter (`RateLimiter.urgent`). It builds its own `FollowerSimulator` (the turn's is not thread safe).
- **Per-position locks** (`PositionLocks`). An exit *waits* for its position (at most 60 s: one step, such as a strategy
  exit's chase or a stop being placed) and re-reads it inside the lock. The turn only *tries* the lock: a position an exit
  is selling is left for the next turn (`PENDING_POSITION_EXITING`), so the turn never blocks on an exit. Retries, ADD,
  RESTOP and strategy EXIT intents all go through the lock.
- **Per-account exit gate** (`ExitGate`, read/write lock + epoch). Exits share it; the turn's account-wide steps that read
  the broker's book and could book or cut what an exit is selling (stop fills, late fills, re-arming stops, the daily
  loss stop, the reconciliation's verdict) only `tryTurn()` and wait for the next turn while an exit runs
  (`WAITS_FOR_EXIT`); they also stand aside while an exit is *waiting* for the gate, so a waiting exit waits for at most
  the one step that holds it. The epoch moves when an exit starts or ends, so a reconciliation that read the broker before or
  during an exit does not judge on that read ("RECONCILIATION NEXT TURN") and never kills on it.
- **Clicks at the same moment sell once.** Exits are deduplicated per `account:position:quantity` (`ALL` for the whole
  account or the whole position); a second identical click joins the running one and is told so. A full exit is never
  swallowed by a running partial one.
- `PositionLocks` are never trimmed (a trim raced a thread that had just looked a lock up).
- **The LIVE guard checks and sends one sell at a time** (a fair lock) per connection (`LiveGuard.place` for SELL, `modify`), so two
  concurrent sells of one contract can never both pass the never-short check.
- **An exit that was not sent or not filled is tried again** for up to 45 s (`EXIT_RETRY_FOR`), back-off 250 ms, 500 ms,
  1 s, then 2 s, on `NOT_SENT`, `NO_QUOTE`, `NOT_FILLED`, `EXIT_NOT_FILLED`, `PARTIAL`; each try re-reads the position
  and the broker's holding, releases the stop and books what it sold first. `ORDER_UNKNOWN` is never retried (it may have
  filled). `NOT_SENT` is only the guard's own "book could not be read" (`BrokerException.notSent()`), never any RETRYABLE
  from the broker: Kite answers a 5xx / NetworkException on a place as RETRYABLE although the order may be at its OMS. The line says "(N tries)" and the audit has `tries`. `NOT_SENT` is classed as a clean refusal (nothing at the
  broker).
- **Whole-account exits** (Flatten) sweep again on the lane afterwards if anything is still open (a buy that filled in
  the turn that ran meanwhile).
- The caller waits at most 5 min for the result (was 120 s on the lane, then a `TimeoutException`); the exit runs on.

## Not changed

- The EOD square-off and strategy exits still run on the lane (they are the turn's own work).
- PAPER/DRY_RUN replays use `ExitGate.OPEN`: identical behaviour.

## Tests

- `ExecutionLoopIT.aPersonsExitSellsWhileTheAccountsTurnIsStuck`: the lane is blocked; the exit sells within 3 s on the
  exit thread.
- `ExecutionLoopIT.clicksAtTheSameMomentSellOnce`: 4 concurrent clicks; 1300 sold once.
- `ExecutionLoopIT.anExitThatWasNotSentIsTriedAgain`: one `NOT_SENT`, then sold "(2 tries)".
- `ExecutionLoopIT.theReconciliationAndTheTurnsStopChecksStandAsideWhileAnExitRuns`: no verdict and no kill switch on a
  read taken across an exit; the turn's steps wait (`WAITS_FOR_EXIT`).
- `LiveGuardTest.twoSellsAtTheSameMomentNeverBothPassTheShortCheck`.
- `ExitOutcomeTest`: `NOT_SENT` is REFUSED (known, nothing sent).
- `ExitGateTest` (2): a turn step does not barge past a waiting exit.

All simulators are PAPER/DRY_RUN; nothing reaches a broker.

## Review (7 Dec 2026, after d13a641d)

Fixed:

- **A strategy intent could act on a position that an exit held.**
  - What went wrong: `onPosition` locked the position it read first, but the step then read the strategy's open
    position again. If a Flatten had just closed that one and was selling the next, the step would release the next
    position's stop and send a second sell. Only the LIVE guard's never-short check stood in the way, and on PAPER
    nothing did.
  - Fix: `onPosition` reads again inside the lock and leaves the intent pending if the open position changed.
- **After a Flatten, a position that filled meanwhile could stay open.**
  - What went wrong: the sweep counted open positions before the turn that ran beside the exit had booked its buy.
  - Fix: the sweep is always queued on the lane, as a normal task that does not make the turn yield, and counts there.
- **An exit could keep retrying after its worker lost the account's lease.**
  - Fix: before each retry it checks that the lease it started under is still held, and stops if not.
- **The daily-loss stop sat out every running exit, and could be minutes late.**
  - Fix: it no longer waits for the gate. Its flatten goes through the position locks: a position an exit is selling
    is reported busy and sold again on the stop's own back-off.
- **A manual exit's messages could contradict each other.**
  - What went wrong: when the exit thread could not start, the result said "not exited, exit again" next to the lane's
    sale, inviting a second click.
  - Fix: that message is dropped.
- **A manual exit skipped busy positions without saying so.**
  - Fix: it now writes a line for each position another exit is selling.

Not changed:

- **The other account-wide steps still wait while an exit runs.** These are stop-fill booking, late fills, the stop
  re-check and the reconciliation, and an exit can run for tens of seconds. A stop's fill is booked when the exit
  releases that stop.
- **An exception inside the retry loop (a lost session, a database error) skips re-arming the stop and the audit row.**
  The re-arm is still covered: `recheckProtection` runs in a finally block, so the next turn checks and re-arms the
  stop.
- **The LIVE guard's sells lock belongs to one connection.** A route reopened during an exit gets a new lock. That only
  happens after the lease is lost, and the exit now stops retrying then.
- **Kotak's tag echo is still marked UNCONFIRMED in the code.** In practice Kotak echoes our tags: all 37 of Ravali's
  orders in the last 7 days that reached Kotak resolved by tag.
- **No test covers the `onPosition` race, because the window is a few milliseconds.** The fix is the re-read inside
  the lock.
