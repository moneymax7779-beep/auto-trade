# LIVE stop watch (G1 + G2, 9 Dec 2026)

Branch `feature/live-stop-watch` (off main d9faa958). Gap analysis: `docs/plans/2026-12-09-position-protection-gap-analysis.md`
(on the research checkout). Applies to broker accounts (LIVE and DRY_RUN); PAPER accounts have no broker stop and are
unchanged. No schema change, no risk or strategy file change.

## What was wrong

- **G1.** Once a day's stops were confirmed armed, nothing looked at them again. A stop the broker's RMS cancelled, or a
  person cancelled in the broker app, or the exchange rejected after accepting it, only had its row updated: the position
  stayed without a stop for the rest of the day and nobody was told.
- **G2.** A stop-limit whose market fell through its limit (trigger × 0.95) rests unfilled under the market. The app
  stored "trigger pending" and "triggered, resting" both as OPEN, so it could not tell the two apart and never acted.

## What it does now

Every turn already reads the broker's order book once (`BrokerVenue.watchStops`, which replaced `stopFills`; it still
books stop fills as before). From the same read:

**G1: a stop that ended unsold while its position is open** (CANCELLED or REJECTED, it had been working, quantity left)
- audit `STOP_ENDED` (Telegram): position, stops, status, broker message, unprotected quantity, ends today, what happens;
- the account's protection is checked again and `ensureProtected` places the stop again:
  - first end of the day, all CANCELLED: after **15 s** (`STOP_REARM_GRACE`), so a person who cancelled it to sell by
    hand has time to sell; the guard then sees the broker holding less and places nothing (as before);
  - first end, REJECTED: at once;
  - any later end the same day: after **30 s** (`PROTECT_BACK_OFF`), so a stop the exchange keeps rejecting is not placed
    every turn;
- the **3rd** end of one position's stops in a day also engages the account kill switch `STOP_KEEPS_ENDING`
  (entries only; exits and stops go on).
- **Our own cancels never alert.** Every cancel of a stop we send (an exit's release, a replace, a reconciliation cut)
  first marks the row `CANCEL_PENDING` (an existing status); the book read keeps that mark while the broker still shows the
  order working. A stop that then ends with the position still open (e.g. our exit's sell did not go through) is re-checked
  and re-armed quietly. A cancel the broker refuses (TERMINAL) takes the mark off; a timed-out or 5xx cancel keeps it.

**G2: a stop that triggered and rests unfilled** (the broker shows it OPEN or PARTIALLY_FILLED; every adapter reports a
waiting stop as TRIGGER_PENDING, and not our own cancel in flight)
- timed per stop; after **5 s** (`STOP_GAP_AFTER`) the broker's quote is read. Chase only when **both**:
  - the bid is under the stop's limit (it cannot fill), and
  - the last trade is at or under the stop's trigger (so a status quirk, e.g. a waiting stop shown "modified"/OPEN by
    Kotak/Upstox/Groww, plus a wide spread, never sells);
- the chase is the trader's Exit path (`flatten` for that position: stop off first, marketable limit at the bid,
  re-priced, then through the bid); audit `STOP_GAPPED` (Telegram) with trigger, limit, bid, last, resting seconds,
  the result and whether it closed;
- what a chase leaves open (a refused or partly filled sell) is chased again every 5 s while the last trade stays at or
  under the trigger; back over it, its re-armed stop protects it again;
- still resting after **30 s** without a chase (no bid, or the bid at the limit): `STOP_TRIGGERED_UNFILLED` once per stop
  (Telegram).

**Market hours only.** G1 and G2 act from 09:15 to 15:29 IST: stops the exchange ends at the close or at the expiring
contracts' 15:30 stop are not placed again.

## Limits (known, accepted)

- A person who cancels a stop in the broker app and does **not** sell will see it placed again after 15 s, with an
  alert. Exit through the app (its Exit button) instead. This is intended: an open LIVE position always has a stop.
- If the hand sale comes after the 15 s, the re-armed stop rests on a position the broker no longer holds until the
  reconciler cuts our sells (its next check, ~30 s). If that stop triggers in that window, the account goes short. This
  needs cancel-then-wait-longer-then-sell, on purpose, by hand; the alert says to use the app's Exit.
- If the chase cannot fill and the re-armed stop is refused because the price is already under its trigger, the existing
  STOP_PLACEMENT path engages the kill switch (alert) and the chase above keeps trying every 5 s while the last trade is
  under the trigger.
- In-memory counters (ends today, triggered timers, chased positions) reset on a restart: after a restart the 3-ends
  count starts again and a resting stop waits another 5 s before it is chased.
- Chases inside the turn get one sell attempt each (the turn's exit retries are 0); the next chase is the next try.

## Tests (DRY_RUN, Kite simulator; `execution/src/test/.../BrokerVenueIT.java`)

- `aStopCancelledAtTheBrokerAfterItWasArmedIsPlacedAgainAndAlerted`: both slices cancelled at the broker → new stops for
  2600 at 75, one alert, quiet turn sends nothing, 3rd end → STOP_KEEPS_ENDING, stops still placed.
- `aCancelledStopWaitsItsGraceAndALaterEndItsBackOff`: 15 s grace, one alert, then the 30 s back-off on a second end.
- `ourOwnSlowStopCancelIsNotAnEndedStopAndTheRestIsProtected`: the exit's stop cancel answers 500 but is done → no
  alert, no kill, the open rest has its stop, never short.
- `aStopThatTriggeredAndRestsUnderItsLimitIsChasedAtTheBid`: raw status TRIGGER PENDING → OPEN (triggered), not
  chased before the wait, then closed at the bid (STOP_GAPPED, broker net 0).
- `aGapChaseThatDoesNotCloseIsChasedAgain`: the first chase's sell refused → chased again until closed.
- `aTriggeredStopWithNoBidIsNotChasedAndIsAlertedOnce`: no bid → no sale, STOP_TRIGGERED_UNFILLED once per slice.
- `aStopShownOpenIsNotChasedWhileTheLastTradeIsOverItsTrigger`: wide book, last over the trigger → no sale.
- `afterTheCloseAnEndedStopIsNotPlacedAgain`: at 15:35 an ended stop sends nothing and raises nothing.
- Mutation checks: with G1's handling, the chase, the CANCEL_PENDING flag or the last-trade guard removed, the matching
  test fails.

## Deploy and rollback

Not merged, not deployed. Deploy only on the user's word, outside market hours: merge into main, build the execution
image (`mvn clean package`, check the jar), restart the execution worker. Rollback: the previous image. No migration,
so nothing to undo in the database. New Telegram alert actions: `STOP_ENDED`, `STOP_GAPPED`, `STOP_TRIGGERED_UNFILLED`.
