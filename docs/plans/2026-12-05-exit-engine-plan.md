# Independent exit engine: implementation plan

5 Dec 2026. Request (user): "an independent exit engine for the open positions, irrespective of which strategy opened the
position … it shouldn't disturb the strategy exit logic, but when this exit engine feels to exit should take priority and
exit, the exit has to be justified."

## 1. What it must do (the contract)

1. **Independent.** It watches every open position of every account (strategy, chart-line, manual, desk) from the
   execution worker. It never reads or changes a strategy's code, config, state, stop or target.
2. **Priority.** When it decides to exit, it sells the whole position at once through the same per-position exit path the
   trader's Exit uses. Whatever the strategy decides later finds the position closed.
3. **Justified.** Every exit, and every exit it *would* have made, is recorded with the rule, the numbers that triggered
   it, and later what holding would have made instead. No rule exits without a written reason a person can check.
4. **Safe.** Exits go out with no lag and no kill switch (memory: exit-no-lag). An engine bug must not be able to sell
   everything: it has its own circuit breaker. PAPER first; LIVE accounts only on the user's word.

## 2. What the evidence says first (it shapes the design)

The ledger has tested exits more than anything else, and the result is consistent:

| Test | Exits tried | Result |
|---|---|---|
| A-478 / A-479 | 45 overlays (give-back, ratchets, stale peak, afternoon tightening, theta) + 8 literature rules | 0 pass |
| A-385 | hold to 15:15, extend +60 / +120 min, hold if trend proven | all fail (−20 L overall) |
| A-405 / A-406 | pasted exit engine v31 | fail |
| A-764 / A-765 | pasted scale-out / breakeven / trail; 3-layer EMA/swing | −40 L / −55 L on 34 days |
| A-766 | ridge model on 14 in-trade inputs | −30 L blind |
| A-767 – A-769 | OI wall + futures volume climax; wall defence; 215 wall touches | fail; walls break 61 %, nothing separates |
| A-161 | OI-climax exit on aob | the only pass, thin; strategy retired |
| A-332 | mac-v20: 60-min time stop only if never +1R | passes for ma-cross only |

The gap to the perfect exit is real (A-478: +148 L at the best bid vs +77.6 L actual; A-761: +5.06 L vs −1.84 L on 3 Dec),
but no rule has captured any of it out of sample. A-743 / A-780 show the lever is position size, not exit timing.

**Design consequence: two kinds of rule, treated differently.**

- **Protective rules** exit because *risk is unmanaged*: a stop that did not fill, a position nobody is managing, a feed
  that went blind, a loss far past the position's own stop. They need no profit edge to be right; they are judged on
  "was the trigger real", not on P&L. These may act (after a shadow week).
- **Alpha rules** exit because they *predict* the position will do worse if held (trails, give-back, OI, time stops).
  Every one tried so far failed. They run in **SHADOW only** (record what they would have done) until a pre-registered
  test and a forward record prove them, one rule at a time, promoted only by the user.

The engine's main value on day one is safety and honest measurement. It should not be expected to add profit until a rule
passes.

## 3. Architecture

```
  md.option_tick / index / future / VIX ─┐
  exec.position (open)  ──────────────────┤
  strategy liveness (chart engine beat,   │   ┌──────────────┐   decision    ┌──────────┐
  trade.session, live list, OFF list) ────┼──▶│  Snapshot    │──────────────▶│ Arbiter  │──▶ ExecutionLoop.exitAt(...)
  broker stop state (exec.order_execution)│   │  builder     │  rules (pure) │ (claim,  │      (account lane, cancel stop,
  MarketEvents (RBI/Fed/CPI)  ────────────┘   └──────────────┘               │  breaker)│       sell, retries)
                                                                             └────┬─────┘
                                       exit_engine.decision (every decision, shadow or acted) ◀┘
                                       counterfactual scorer (after close) → report, Telegram, UI badge
```

- **Where:** the execution worker (app-execution / execution), beside `PositionTargets` and `SpotTargets`, which already
  prove the pattern: a watcher with its own thread, a compare-and-set claim per position across workers, a state
  machine (WATCHING → FIRING → DONE / ENDED / SELLING / FAILED), retries that back off, no kill switch, exit reason of
  its own.
- **New module `exit-engine`:** the rules as pure functions, `ExitRule.evaluate(PositionState, Snapshot) →
  Optional<ExitDecision>`, with no database or broker code. The same classes run in three places, so what is tested is
  what runs:
  1. the **minute-path screen** (seconds, over the saved bid paths / research Parquet; memory: screen-before-replays);
  2. the **follower replay** (FollowerSimulator replays a day);
  3. **live**, in the execution worker.
- **Components in the worker:** `ExitEngineWatcher` (one look every 2 s per open position, own pool),
  `SnapshotBuilder` (bid/ask/age of the option, index, future, VIX, peak since entry, broker-stop state, strategy
  liveness), `ExitArbiter` (mode per rule, claim, circuit breaker, cooldowns), `DecisionLog` (V69+ table),
  `Counterfactual` (after the close), `ExitEngineController` (API for the page).

## 4. Priority without disturbing the strategy

- **Same path, first one wins.** The engine sells through `ExecutionLoop.exitAt(account, position, day, audit,
  "EXIT_ENGINE:<rule>", "exit-engine")`. Exits run on the account's lane one at a time, so the engine and a strategy exit
  can never both sell: the second finds the position closed (ExitOutcome ALREADY_CLOSED), as happens today between a
  target and a strategy stop.
- **The strategy is not told and not changed.** Its signal-side position (SIGNAL-1) keeps its own life; only the follower
  position is closed.
- **After an engine exit:**
  - a later ADD or RESTOP of that entry is refused with reason `CLOSED_BY_EXIT_ENGINE`;
  - a new ENTER of the same strategy and index waits `reentry_cooldown_min` (default 15). Re-entering at once would
    contradict the reason just given; the cooldown is configurable per rule.
- **The broker stop stays the floor.** The engine never moves or removes it, except to cancel it as the first step of its
  own sale (the existing exit path already does this).
- **Coexists with everything else:** the trader's Exit, % target, spot exit, the daily loss stop and the square-off are
  untouched. Whichever acts first closes the position.

## 5. Rules, version 1

Every rule has: an id, a version, a mode (OFF / SHADOW / ACT), a scope (accounts, strategies, PAPER/LIVE), its thresholds
in the versioned config, and a reason template filled with the real numbers.

### Protective (may ACT after the shadow week)

| Id | Trigger | Why it is justified | Example reason text |
|---|---|---|---|
| P1 stop-failed | the bid has been ≥ 3 % below the position's stop price for 5 s and the position is still open (a stop-limit that did not fill in a fast fall), or no broker stop is confirmed armed 60 s into market hours | the position is past its own stop with nothing protecting it | "NIFTY 25900 PE: bid 41.20 is 6.8 % below its stop 44.20 for 7 s; broker stop did not fill" |
| P2 orphan | the strategy engine is silent (chart engine beat or session older than 120 s in market hours), or the position's strategy is OFF or out of the live list | nobody can send this position's exit | "obc-v31 has sent nothing for 4 min (engine beat 10:42:05); position handed to the exit engine" |
| P3 blind | no option quote younger than 30 s (own capture and broker quote both fail) while open, and no armed broker stop | the position cannot be valued or protected | "no price for SENSEX 80500 CE for 45 s and no broker stop" |
| P4 catastrophe | open loss ≥ 1.5 × the position's own stop distance, or ≥ `max_position_loss_pct` of account equity | the loss is past anything the strategy planned | "loss −₹48,200 = 1.9 × its 25 % stop; limit 1.5 ×" |

How P2 manages an orphan: it does not sell at once. It takes over with a fallback: the strategy's own stop % as a hard
stop, plus a time exit at the strategy's `flat_by` (else 15:10). It sells only if one of those is hit, and hands back if
the strategy engine comes back before then.

### Alpha candidates (SHADOW only until proven)

| Id | Idea | Ledger history it must beat |
|---|---|---|
| A1 give-back trail | sell when the bid falls X % from its peak after reaching +Y % | A-478: 45 overlays failed |
| A2 never-+1R time stop | sell after N min if the trade never reached +1R | A-332: passes for ma-cross only → per-strategy candidate |
| A3 OI climax | sell on a near-ATM OI climax against the position | A-161 thin pass; A-767–A-769 fail |
| A4 expiry decay | 0DTE, after 15:00, out of the money by Z % | untested as an exit; screen first |
| A5 event guard | sell T−5 min before a scheduled event (RBI / Fed / CPI) | untested; evidence-free, so opt-in per strategy |

New ideas, including any pasted rule, enter here as SHADOW and go through the gates in section 7.

## 6. "Justified": the decision record

Table `exit_engine.decision` (next free Flyway version at build time: V69+, after V66/V67 are renumbered):

| Column | What |
|---|---|
| position_id, account, strategy, contract | which position |
| rule_id, rule_version, mode | SHADOW or ACT |
| decided_at, inputs (jsonb) | bid, ask, spread, age, entry, peak, P&L %, stop, index, VIX, data ages, strategy liveness |
| threshold, reason | the limit crossed and the filled reason text |
| outcome, fill_price, sold_at | for ACT: what the sale did (ExitOutcome) |
| held_exit_price, held_exit_at, held_by | what holding would have got: the strategy's own exit (or the 15:15 bid) for an engine exit, the engine's price for a shadow one |
| saved_rupees | (engine price − held price) × quantity: positive = the engine helped |

- **Telegram, on an ACT exit:** "EXIT ENGINE · P1 stop-failed · NIFTY 25900 PE (obc-v31, ZERODHA-1) · sold 520 at 40.80 ·
  bid was 6.8 % below its stop 44.20 for 7 s". It goes out once, and never through the news channel.
- **Page:** a badge on each position ("exit engine: watching / armed: P4 at −1.3 × / exited: P1"), and a Decisions table
  with filters by rule and mode.
- **After the close:** a scorecard per rule, with decisions, acted, false triggers, saved_rupees and its sum over the last
  20 decisions.

## 7. Gates (registered before any rule acts)

1. **Screen** (minutes, no replays): every rule on the saved minute bid paths of the tick days, showing the worst day
   first, then all days. This is the same harness that killed A-764 to A-768.
2. **Parity:** one replayed day, decisions from the live code equal decisions from the screen.
3. **Shadow:** the rule runs SHADOW on the live PAPER accounts for at least 5 sessions (protective) or 20 sessions and 30
   decisions (alpha).
4. **Promotion bar:**
   - protective: every trigger in the shadow week reviewed and real (no bad-tick or clock triggers);
   - alpha: saved_rupees > 0 in both halves, still > 0 without the best day, and the screen passed.
   Promotion is the user's decision, as a new config version.
5. **Demotion is automatic:**
   - an ACT alpha rule whose last 20 decisions sum below zero goes back to SHADOW and alerts;
   - a protective rule with a false trigger goes back to SHADOW until reviewed.

## 8. Config (versioned, like strategies)

```yaml
# config/exit-engine/exit-engine.v1.yaml
version: exit-engine-v1
name: exit-engine
status: UNCALIBRATED
look_every_ms: 2000
breaker: { max_exits_per_account_10min: 3, max_exits_total_10min: 8 }   # tripped → all rules to SHADOW + alert
reentry_cooldown_min: 15
scope: { modes: [PAPER], accounts: all }                                # LIVE accounts only by the user's word
rules:
  P1_stop_failed: { mode: SHADOW, below_stop_pct: 3, for_sec: 5, unarmed_after_sec: 60 }
  P2_orphan:      { mode: SHADOW, silent_sec: 120, fallback_flat_by: "15:10" }
  P3_blind:       { mode: SHADOW, quote_age_sec: 30 }
  P4_catastrophe: { mode: SHADOW, stop_multiple: 1.5, max_position_loss_pct: 8 }
  A1_giveback:    { mode: SHADOW, arm_gain_pct: 30, giveback_pct: 40 }
  A2_time_stop:   { mode: OFF, strategies: [ma-cross], minutes: 60 }
  A5_event_guard: { mode: OFF, minutes_before: 5 }
```

## 9. Phases

| Phase | What | Done when | Effort |
|---|---|---|---|
| E0 | `exit-engine` module (rules P1–P4, A1), watcher, decision table, every rule SHADOW on PAPER | decisions recorded live; unit tests per rule; breaker test | 2 days |
| E1 | counterfactual scorer, after-close scorecard, page badge and Decisions table, Telegram text | first full shadow day scored | 1–2 days |
| E2 | screen + parity harness; protective rules reviewed after 5 sessions → P1–P4 ACT on PAPER (user) | 5 clean sessions | 1 day + 5 sessions |
| E3 | P1–P4 ACT on LIVE accounts | the user says so | — |
| E4 | alpha candidates through section 7, one at a time | each rule's own registered test | per rule |

## 10. Risks

| Risk | Guard |
|---|---|
| A bug sells everything | breaker (3 per account / 8 total in 10 min → all SHADOW + alert); PAPER first |
| A bad tick triggers a sale | SpotTargets' bad-tick filter (median check); a trigger must hold `for_sec`; crossed quotes ignored |
| Double sale with the strategy, a target or the trader | one lane per account; claim per position; LiveGuard never sells more than held |
| A partial fill or lost session | the existing SELLING retries / session waits of the exit path |
| Replay and live disagree | same pure rule classes everywhere; parity gate |
| An alpha rule loses quietly | counterfactual per decision; automatic demotion |
| Latency | own thread pool; 2 s looks; the sale itself uses the existing zero-lag path |

## 11. Decisions for the user

1. Which protective rules go to ACT first after the shadow week: all four, or P1 and P2 only (the clearest
   "nobody is managing it" cases)?
2. Re-entry cooldown after an engine exit: 15 min, or block that strategy and index for the rest of the day?
3. LIVE accounts: same day as PAPER ACT, or after a further week?

## 12. Status, 5 Dec 2026 (branch feature/exit-engine, uncommitted)

E0 + E1 built; every rule still SHADOW (exit-engine.v1), PAPER scope only. Nothing sells until a rule goes ACT in a new
config version on the user's word.

- **Scoring (E1):** ExitEngineScorer scores every decision. SHADOW: the fresh bid a look after the decision vs the
  position's own later exit fills. SOLD: the engine's fills vs the bid when the strategy sent its own exit (else 15:15).
  The scorer runs every 10 min of the session; after the close it sends a Telegram digest. A losing ACT alpha rule
  (last 20 sales sum < 0, at least 5) is demoted to SHADOW automatically.
- **Re-entry cooldown:** after a SOLD, no new entry of that strategy + index on that account for 15 min
  (EXIT_ENGINE_COOLDOWN).
- **Admin page:** /admin/exit-engine shows rules with their effective modes, overrides (SHADOW/OFF, '*'), breaker reset,
  positions with badges, decisions and the scorecard. The admin desk shows an engine badge per open position.
- **Telegram:** every ACT sale, breaker trip, override and demotion is sent at once.
- **Tick-day screen:** `bin/autotrade exit-screen` runs the real ExitEngine over stored ticks of replayed trades.
  - It leaves out held-out days, and refuses market hours unless --force.
  - It scores only the quantity still open at the decision, against that trade's own later fills.
- **Review fixes (independent review, 5 Dec):**
  - Price rules (P1 price branch, P4, A1) need a newer quote to confirm, so one bad print never decides.
  - Quotes must be two-sided (bid and ask).
  - An ACT rule held back by the breaker, an override, or another sale acts once that lifts, if still true.
  - A refused sale waits 30 s before retrying.
  - The breaker's day reset happens at each look.
  - P1 "no broker stop" holds 15 s and counts from max(entry, 09:15).
  - A PAPER engine sale needs a bid of the last 30 s (else refused, never a stale price).
  - Fills are tied to the position.
  - A SHADOW repeat within 60 s is recorded once, since unheld accounts are seen by every worker.
- **Screen findings, live set, 46 tick days 28 Sep–4 Dec, 187 trades:**
  - P1 and P4 never fired.
  - P3 at 30 s fired 26 times, all on capture gaps (−₹94.7K), and at 60 s none, so v1 uses 60 s.
  - A1 give-back lost ≈ −₹44 L (consistent with A-478).
- **Committed:** E0+E1 as f6131cc0 on feature/exit-engine.
- **Open items fixed (after f6131cc0):**
  - The breaker is in the database (V70: exit_engine.breaker_exit, breaker_trip). Every worker shares the total, a reset
    reaches every worker, and a restart keeps a trip. One advisory lock makes recording atomic: 12 racing workers record
    exactly 8. If V70 is missing, each worker falls back to its own memory breaker, and the admin page says so.
  - P1 reads each account's broker_stop.limit_offset_pct from its own risk file. The config value is only the fallback.
    An account whose limit sits deeper keeps the same 3-point margin beyond it.
  - P3 looks at the underlying's whole feed: the newest quote of any of its contracts in the last 2 minutes.
    - A dead or unknown feed is blind at 60 s.
    - A quiet contract on a live feed is blind only at 300 s (quiet_contract_sec).
    - The reason says which it is. The screen judges the feed the same way.
- **Migration numbers:** V69 and V70 are taken, so V66 (ai-shadow) and V67 (unified-account-plan) must renumber to V71+.
  The CLI's Flyway already applied V69 to the local autotrade DB, and it applies V70 on its next run.
- **Known limits (before any ACT):**
  - Scoring leaves out charges.

### 12.1 Tick-day replays, 5 Dec 2026 (engine inside the trading-core replay)

- **What ran:** deployed live set (risk v74, features v15, 8 strategy files), ₹5 L, own-capture tick days.
  - 46 days, 28 Sep–4 Dec.
  - Three arms: R0 baseline; R1 P1/P3/P4 ACT; R2 R1 + A1 ACT.
  - The hook (ReplayExitEngine, uncommitted on feature/exit-engine) sells with the strategy's own exit path. It also applies
    the 15-min re-entry cooldown after a sale. P2 is not judged in a replay.
  - Configs `exit-engine.rr1/rr2.yaml` are replay research only, kept in the scratchpad and not in config/.
- **R1 = R0 on every day.** P1, P3 and P4 never fired. A1 recorded 872 SHADOW decisions. The protective rules cost nothing,
  and on these days they also saved nothing.
- **R2 (A1 give-back ACT):** 84 sales on 37 days, and positions rose from 209 to 253 (re-entries after a sale).

  | | R0 | R2 | R2 − R0 |
  |---|---:|---:|---:|
  | Net, 46 days | +96.78 L | +66.59 L | **−30.19 L** |
  | H1 (23 days) | +68.82 L | +47.13 L | −21.69 L |
  | H2 (23 days) | +27.96 L | +19.46 L | −8.50 L |
  | Mean / sd per day | 0.63 | 0.74 | |
  | Worst day | −2.16 L | −1.25 L | |
  | Day sd | 3.35 L | 1.96 L | |

  - It helps on R0's 13 loss days (+8.32 L) but costs −38.51 L on its 33 winning days.
    - 15 Oct: −7.92 L.
    - 20 Nov: −6.05 L.
    - 23 Nov: −5.52 L.
    - 12 Oct: −5.16 L.
    - 1 Oct: −5.05 L.
  - R2 loses money in both halves: **FAIL**. The same answer as the screen (−44.4 L), A-478 and A-761.
  - Its risk-adjusted lead lives in H1: 1.03 vs 0.79. In H2 it is 0.49 vs 0.47.
  - Cutting R0's size to R2's sd keeps a mean of 1.23 L/day vs R2's 1.45 L. This is in-sample and not a case for ACT.
- A1 stays SHADOW. P1/P3/P4 ACT on PAPER remains the E2 decision. It is harmless on these days, but these days hold no
  failed stop, no blind feed and no catastrophe to prove it on.

### 12.2 Alpha closed; protective layer proven under faults (6 Dec 2026, overnight)

- **Exit alpha: FAIL everywhere.** The study is docs/studies/2026-12-05-x0-hold-value-labels.md.
  - The hindsight ceiling is +95 L.
  - On ticks, 1,016 causal rules: none passes both halves and the placebo.
  - On 432 out-of-sample bar days (2,693 positions), 4 registered and 890 exploratory rules: none passes.
  - The engine gets no alpha layer. A1 stays SHADOW.
- **Fault replays (460):** stop orders rejected, feed blackouts, both together.
  - v1's P1 unarmed SELL would cost −94.6 L. It is replaced by GUARD, where the engine is the stop at the position's own
    trigger: −0.28 L against holding, and it matches the clean days with real stops.
  - P3 blind-selling cost −26.6 L, so it stays SHADOW (an alert).
  - The proposed E2 set (P1 GUARD + P4 ACT, P3 SHADOW): identical to baseline on all 46 clean days, and +0.13 L against no
    engine under the double fault.
- **Config:** exit-engine.v2.yaml (all SHADOW, P1 GUARD) is the default on the branch. E2 is a v3 with P1 + P4 ACT, scope
  PAPER, on the user's word.
- **Known limits:**
  - In replay the GUARD fires on the bid, while a broker triggers on the last price.
  - In live, GUARD uses the position's stop_pct; pyramid capping exists only in the trading-core OMS.
  - No tail event (a crash during a fault) is in the 46 days, so the layer's upside is unmeasured: it is insurance.
- **Build:** `mvn -q install` is green, 1,589 tests in 27 modules, including Testcontainers ITs.
  - ExitEngineE1IT failed 2 tests on the committed 91a51211 too, whenever run before 10:00 IST: its T10 was in the future,
    so the window for finding fills was empty. Fixed: it uses yesterday until 10:02.
- **Not done:** nothing is committed (the user's rule), and nothing is merged, deployed, or ACT anywhere.

### 12.3 X3: the trader's whole read, also FAIL (6 Dec 2026, morning)

User: "understand the type of the day, move previously happened, levels, gamma, theta, vega, OI strength, overall,
relative strength, book partial profit, try everything". Registered 06:20 IST before computing (study doc, X3):
- 7 registered rules: greeks, levels, chain OI, sister index, breadth, exhausted range, partial booking.
- A walk-forward gradient-boosting model over all 66 features.
All fail on the 432 bar days. Then, exploratory:
- 612 decile rules: 0 pass.
- 28 partial-booking variants: all lose.
- 32 day-type-conditional bookings: 0 pass.
- 24 partial-booking variants on the 46 tick days: all lose.

The reason is measured. On ticks, positions that touched +50 % earned a further +35.8 L after that (over a third of the
whole net). No alpha rule enters the engine; it stays the protective layer of 12.2. The next profit levers are size and
entries, not exits.
