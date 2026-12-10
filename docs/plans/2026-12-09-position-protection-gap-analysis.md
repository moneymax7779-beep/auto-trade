# Position protection: what exists, what is missing (9 Dec 2026)

Input: an outside reviewer's "fault-tolerant position protection system" proposal (pasted by the user, 9 Dec). It asked
first for an assessment of the repository and a gap analysis. This is that assessment. It was read from local main
d9faa958 (execution worker) and branch feature/exit-engine (exit engine; based on 3adba1cb). Nothing was built or changed.
Where a risk below was checked in the code by hand, it says **checked**. Otherwise it is **from reading** and needs a
DRY_RUN fault test before anyone relies on it.

## 1. Already built (the proposal's items that exist on main)

| Proposal item | What main does today | Where |
|---|---|---|
| Broker reconciliation | Every 30 s and at lease takeover: broker net quantity per contract vs `exec.position`. A difference seen twice → account kill switch (entries stop, exits continue, nothing flattened). Our working sells are cut so we never go short. A hand sale at the broker is booked as MANUAL. Entries held when the last good read is > 75 s old; Telegram after 3 failed reads. End-of-day trade-book + ledger check. LIVE and DRY_RUN; PAPER is not reconciled (it has no broker). | `BrokerReconciler`, `ExecutionLoop` |
| Idempotent exits | Every order row is written (CREATED) **before** the broker call, with a deterministic tag `F{intent}{role}{attempt}`. A restart resumes by tag and never places twice. Targets and spot exits use DB compare-and-set states (WAITING→ARMED→FIRING→SELLING→DONE/ENDED/FAILED). One single-thread lane per account; account lease (advisory lock + epoch). An order of unknown outcome is never retried: account killed, late fill adopted. | `BrokerVenue`, `FollowerSimulator`, `PositionTargets`, `AccountLease` |
| Partial fills | Entry: cancelled after its timeout; the stop covers what filled. Exit: remainder re-stopped and retried (NOT_SENT / NO_QUOTE / NOT_FILLED / PARTIAL, back-off 0.25–2 s, person exits 45 s). Freeze-quantity slicing. | `BrokerVenue`, `FollowerSimulator`, `ExecutionLoop` |
| Stop acknowledgement | Stop-limit (SL, limit = trigger − 5 %). After placing, the book is read: REJECTED → emergency sell + kill switch; trigger and quantity compared with the broker and modified/replaced when they differ; not confirmed after 5 tries → `STOP_NOT_ARMED` kill switch. | `BrokerVenue:458-636`, `FollowerSimulator:393-404, 1936-2060` |
| Restart recovery | New lease forgets the reconciliation state, so entries are held until one good read. Each turn: book stop fills, adopt late fills of UNKNOWN orders, re-arm every open position's stop from `exec.position`, resume intents by tag. | `ExecutionLoop:570-579`, `FollowerSimulator:337-404, 2068-2108` |
| Exit execution | Marketable limit at bid − max(4 ticks, 1 %), re-priced every 2 s up to 6 times, then 5 % through the bid. No bid → no order. No MARKET or SL-M orders. | `BrokerVenue`, follower-risk files |
| Ownership | `exec.position.strategy_id`: strategy id, `manual`, `chart-line`, `desk`. A strategy's EXIT/RESTOP matches its own id + contract, so it cannot touch a manual position. The OFF switch blocks only entries and adds. | V21, `FollowerSimulator:2678` |
| Account risk governor | Daily loss limit counting open positions (sells all, stops entries), max open positions, open premium ≤ equity, broker funds + 10 %, stop risk ≤ day limit, per-strategy day loss, lots per underlying, contract slots, never short. Kill switches block entries only; exits always run. | follower-risk v31, `RiskEngine`, `LiveGuard`, `KillSwitches` |
| Watchdog | `bin/offsite-watchdog` (launchd on the Mac, every 60 s, over IAP SSH): worker up/stale, account states, broker session, trading-core health, PAPER_LIVE session, open positions. Telegram on start / every 15 min / cleared / daily. | `bin/offsite-watchdog` |
| Exit engine (branch) | P1 stop-failed with GUARD, P3 blind (dead feed vs quiet contract), P4 catastrophe on remaining quantity, A1 SHADOW; DB circuit breaker; V69 decision table with `inputs` json, reason, held-exit comparison; 15-min cooldown; admin page; Telegram; replay hook + two injectable faults (stop reject, feed blackout). All SHADOW, PAPER scope. | `feature/exit-engine` |

So the proposal's P0 list is mostly already there: reconciliation, idempotent orders, partial fills, restart recovery.
A second, parallel "exit coordinator" or "ownership registry" would duplicate working code.

## 2. Real gaps, by money at risk

LIVE accounts are trading today, so the gaps on **main's LIVE path** come before anything on the exit-engine branch.

| # | Gap | Evidence | Risk |
|---|---|---|---|
| G1 | **A stop cancelled or rejected after it was accepted is never noticed.** Once every stop of the day is confirmed, `protectionChecked` is set and `ensureProtected` does not run again that day; it is reset only by fills, a lost session or a partial exit. `stopFills` reads the book every turn and writes the new status to the row, but acts only on fills. An RMS cancel, or a cancel by hand in the broker app, leaves the position with no stop and no alert. | checked: `FollowerSimulator:393-400`, `BrokerVenue:780-806` | LIVE position with no stop for the rest of the day |
| G2 | **A triggered stop-limit that gaps past its 5 % limit is not chased.** TRIGGER_PENDING and OPEN are both stored as "OPEN", so a triggered-but-unfilled stop looks the same as a waiting one. | checked: `BrokerVenue:903` | a fast fall leaves the stop resting below the market (this is what exit-engine P1 is for, but P1 is SHADOW/PAPER) |
| G3 | **A person or EOD exit's resting sell after a worker crash is not adopted.** `unresolvedSell` and `lateFills` look only at UNKNOWN / RECONCILIATION_REQUIRED. A SUBMITTED/OPEN EMERGENCY_EXIT row is not chased. `LiveGuard.free` counts that resting sell, so the re-armed stop gets BROKER_HOLDS_LESS, which does not count toward STOP_NOT_ARMED. | partly checked (`BrokerVenue:668-677`); the stop interaction is from reading | position behind a stale limit sell with no stop, silently |
| G4 | **No stop while an exit is chasing.** Every exit cancels the stop first. The position is unprotected for the chase (~15–20 s) plus up to 45 s of retries. | from reading | small; a gap only in a crash-speed fall |
| G5 | **Cross-worker fencing.** The lease epoch is recorded on orders but not checked at send. Per-position locks and the duplicate-click guard are in-process only. | from reading | only if two workers ever hold an account (lease prevents it today) |
| G6 | **Watchdog is Mac-only and alert-only.** Blind when the Mac sleeps. No feed, order-stream or broker-API probe of its own. No healthchecks except Postgres. | from reading | a dead worker at night/when the Mac sleeps is not reported |
| G7 | **Reconciliation needs two reads (~60 s), and the memory is reset on restart.** A partial hand sale at the broker is not booked; it ends in a kill switch for the user to book. | from reading | slow, but safe-side (entries stop) |
| G8 | **Exits do not look at spread or depth**; the final 5 % cross through the bid can cost a lot on a thin strike. | from reading | slippage on far OTM |
| G9 | **No combined NIFTY + SENSEX same-direction cap.** | not found | this is an entry rule, not plumbing: it changes results and needs a screen. A-797 (same-side cap) is that test: it passed the bar screen, the ticks disagreed, and the engine replay is still pending |
| G10 | **Strategy/follower exits price at a stale bid of any age.** No shared quote-quality filter. | from reading | wrong P&L, rarely a wrong exit |

**Exit-engine branch gaps** (only matter once the branch is merged):

- It is 34 commits behind main and conflicts in `ExecutionLoop`, `FollowerSimulator`, `SessionRunner` and others.
  Main's concurrent-exits work sends PERSON_EXITS down the off-lane `exitNow` path with its own retries. The branch adds
  EXIT_ENGINE to that list, so it needs re-plumbing.
- Flyway V69/V70 sit below main's V72–V75, so they must be renumbered to V76+.
- Market hours are hard-coded 09:15–15:30, and the scorer uses 15:15. Both are wrong after CAS 2.0 (7 Dec).
- GUARD acts only on LIVE positions, but the scope is PAPER, so GUARD is unproven where it matters.
- P2 has no takeover/hand-back state (the config refuses P2 ACT).
- The scorer has one horizon (the strategy's own exit or 15:15), not 1/3/5/10/15 min.
- The plan's CLOSED_BY_EXIT_ENGINE refusal of adds is not built.
- Uncommitted: ReplayExitEngine, ReplayFaults, exit-engine.v2.yaml and edits.

## 3. Where I differ from the proposal

- **Do not build** a second exit coordinator, ownership registry table or "protection score". The tag/compare-and-set/lane
  design already gives one exit per remaining quantity. `strategy_id` already gives ownership. A score adds a number
  nobody acts on. The one ownership question that is real: the account-wide flatten (daily loss, EOD, kill) sells manual
  positions too. That is by design today, and changing it is the user's call.
- **Two-stage P4 (warn, then exit):** a warning that blocks adds is cheap and harmless. Low value, since P4 never fired
  on 46 tick days.
- **Agree fully** that the alpha rules stay SHADOW and that no more exit indicators should be built.

## 4. Proposed order (each a branch, PAPER/DRY_RUN tested; deploy only on the user's word)

1. **G1 + G2 on main (LIVE stop watch).** BUILT 9 Dec on feature/live-stop-watch (off d9faa958, uncommitted,
   not merged or deployed): see docs/LIVE-STOP-WATCH.md on that branch. Differences from the sketch below: TRIGGER_PENDING
   is not stored separately (the per-turn book read tells triggered from waiting, and a chase also needs the last trade at
   or under the trigger); our own stop cancels are marked CANCEL_PENDING so they never raise an alert.
   - Every turn, check each open LIVE position's stop row against the broker book. CANCELLED or REJECTED after
     acceptance → re-arm once, Telegram; still unarmed → STOP_NOT_ARMED kill switch, as today.
   - Store TRIGGER_PENDING separately from OPEN. A stop that has triggered and is unfilled for N seconds with the bid
     below its limit → chase it like an exit.
   - Tests: DRY_RUN simulator faults (cancel the stop at the broker, gap through the limit).
2. **G3: adopt resting person/EOD exit sells after a restart**, so a crash never leaves a stale limit sell and no stop.
   DRY_RUN restart-during-exit test.
3. **G6: a watchdog on GCP itself** (a small container or cron next to the worker, Telegram on stale worker / feed /
   broker reads), so it does not depend on the Mac being awake.
4. **Exit-engine branch: rebase onto main**: V76+, CAS 2.0 hours, the `exitNow` path, multi-horizon scorer, more
   injectable faults (broker outage, order reject, bad tick, worker restart). Then the shadow week, then E2 on the
   user's word. PAPER-1 stays frozen until ~19 Jan, so the E2 step on PAPER-1 waits for that anyway.
5. G5, G7, G8 when 1–4 are done. G9 is research (A-797), not this track.
