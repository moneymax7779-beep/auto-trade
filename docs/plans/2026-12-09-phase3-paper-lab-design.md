# Phase 3 — PAPER strategy lab for options selling and index futures: design

**Date:** Wed 9 Dec 2026. **Asked by:** the account holder, 9 Dec: "implement everything later we will work on
adjustments when something happens, or design the adjustments also so that we don't need to worry about that these
strategies are not working."
**Mode:** PAPER only. **Isolation:** nothing in PAPER-1 (buying, ₹5 L, frozen until ~19 Jan 2027) changes; Phase 0
section 1b applies to every line of code here.

---

## 0. What this is, stated plainly

Phase 2 found **no validated selling or futures strategy**. One weak candidate exists: the weekly iron fly with a
1.5× stop (A-850). The account holder chose to implement every tested strategy anyway, as forward PAPER arms, and to
build the adjustments in from the start. This design does that, under three honesty rules:

1. **Every arm carries its evidence label**, visible in the UI, the logs and the daily report:
   - `CANDIDATE`: passed a hold-out, unproven;
   - `COMPARISON`: a control arm for a candidate;
   - `RESEARCH-FAILED`: failed its registered test; run only to watch it forward.

   No label changes without a registered forward read.
2. **Adjustments are risk control, not edge.** They cap and reshape losses; they do not turn a negative-expectancy
   structure positive. The weekly strangle with adjustments (A-196/197) is the ledger's proof. Each adjustment is a
   switchable rule with its own arm, so the forward record shows whether it helps.
3. **The lab removes the need to watch it, not the need for evidence.** An automatic arm-kill (section 4.3) pauses an
   arm whose forward record says it is losing. "Don't need to worry" means the system stops a losing arm by itself, not
   that losing arms are impossible.

## 1. Accounts and capital

| Account | Arms | Capital | Limits |
|---|---|---|---|
| `PAPER-SELL` | CANDIDATE selling arms only (changed 9 Dec after the first lab replay: COMPARISON arms on the pool took the §1a 3-structure slots and kept the candidate off the account in 3 of 8 cycles; they now run in SHADOW-LAB like the failed arms) | the shared ₹25 L pool | Phase 0 §1a, enforced |
| `PAPER-FUT` | futures arms with a CANDIDATE label (none today) | same ₹25 L pool (margin ≤ ₹5 L) | Phase 0 §1a, enforced |
| `SHADOW-LAB` | every RESEARCH-FAILED arm, selling and futures | none: each arm is its own virtual 1-lot book | per-arm loss cap only; never touches the pool |

Why split: a dozen failed arms trading on the pool would hit the ₹50 K daily kill and stop the candidate from being
measured. Research arms are measured virtually, exactly as the existing shadow runner measures buying shadows.

## 2. Strategy catalogue (all 1 lot, NIFTY and SENSEX unless stated)

### 2a. Options selling (defined risk only; naked shorts stay prohibited by the master prompt)

| Arm | Rule (frozen from the ledger) | Evidence | Label |
|---|---|---|---|
| `if-w2-sl15` | weekly iron fly: entry 10:00, 4 sessions before expiry; sell ATM CE + PE, buy ± 2 % wings; close at cost-to-close ≥ 1.5 × credit; else settle | A-850: hold-out +₹18.1 K / 34 cycles, PF 1.14, CI incl. 0 | **CANDIDATE** |
| `if-w2-sl20` | same, stop 2 × credit | A-848 tracker / A-847 corrected ≈ 0 | COMPARISON |
| `if-w2-sl15-recenter` | `if-w2-sl15` + adjustment A2 (re-centre once) | untested | COMPARISON (adjustment test) |
| `if-w2-sl15-hedge` | `if-w2-sl15` + adjustment A3 (long-option delta hedge; was a futures hedge until the 9 Dec review) | untested | COMPARISON (adjustment test) |
| `ccs-k1-w05` | call credit spread: short 1 % OTM call, long + 0.5 %, entry as above, hold to expiry | A-847: +₹32 K / 143, DSR 0.02 | RESEARCH-FAILED |
| `pcs-k1-w05` | put credit spread, mirror | A-847: −₹83 K | RESEARCH-FAILED |
| `ic-k1-w2` | weekly iron condor: shorts ± 1 %, wings ± 2 % from ATM (inside the capture's ±20 strikes), 50 % take / 2× stop | A-512 FAIL | RESEARCH-FAILED |
| `ic-k1-w2-adj` | `ic-k1-w2` + A2 roll of the untested side + A1 cap (the defined-risk version of the adjusted strangle A-196/197) | A-196/197 FAIL (naked) | RESEARCH-FAILED |
| `exp-fly-w1` | expiry-day iron fly: 12:00 on the index's own expiry, wings ± 1 %, stop 1.5 × credit, close by 15:00 (defined-risk version of `ExpiryShortStraddle`) | A-292/293/515: edge gone in 2026 | RESEARCH-FAILED (re-test after ~30 CAS 2.0 expiries) |
| `oi-wall-ccs` / `oi-wall-pcs` | credit spread with the short strike at the largest call / put OI wall, wing + 0.5 % | A-495 / A-769 FAIL | RESEARCH-FAILED |

### 2b. Index futures (intraday, flat by 15:15)

| Arm | Rule | Evidence | Label |
|---|---|---|---|
| `fut-basis-follow` | Δ(fut − index) prev 15:25 → 10:00 beyond its 70th pct: trade with it to 15:15 | A-846 F6: +₹1.38 L / 161, DSR 0.12 | RESEARCH-FAILED (watch) |
| `fut-momentum` | sign of prev close → 09:45, traded 14:45 → 15:15 | A-846 F2: gross +₹190, net < 0 | RESEARCH-FAILED |
| `fut-orb15` | 15-min ORB, stop the opposite side | A-846 F1 FAIL | RESEARCH-FAILED |
| `fut-vwap` | 10:30 side of VWAP, exit on cross | A-846 F3 FAIL | RESEARCH-FAILED |
| `fut-ema` | 5-min EMA9/20 cross, first of the day | A-846 F4 FAIL | RESEARCH-FAILED |
| `fut-fii-oi` | FII index-futures net OI change → direction for the day | A-846 F5 FAIL | RESEARCH-FAILED |
| `fut-trend-60` | 60-day momentum, long-only, 1.5 % stop, multi-day | A-851: Sharpe 0.52, DSR 0.61 | RESEARCH-FAILED, **OFF**: overnight futures are not approved (§1a) |

## 3. Adjustment playbook (rules the engine applies by itself)

Evaluated each minute on executable marks (asks to buy back shorts, bids to sell longs) from the own capture. Every
rule is a config switch per arm and is logged with the reason and the marks it used.

| # | Rule | Applies to | What it does | Evidence / note |
|---|---|---|---|---|
| A1 | **Hard loss cap** | all | close everything when open loss ≥ the arm's cap (selling: ≤ ₹25 K a structure by sizing; futures: stop distance × qty + costs ≤ ₹25 K) | §1a; always on, cannot be switched off |
| A2 | **Re-centre / roll** | flies, condors | when the index reaches the midpoint between the short strike and a wing: close the structure and open the same structure at the new ATM, **at most once a cycle**, only if ≥ 2 sessions remain | untested; its own arm; costs two extra round trips |
| A3 | **Delta hedge with a long option** | flies | when the options' delta (the feed's own greeks) reaches ¾ of a lot, buy 1 lot of the ATM option of the same expiry against it (a call when short delta, a put when long); sell it back when the rest is inside ¼ lot | untested. Changed 9 Dec (code review): a futures hedge on a fly makes one side's loss unbounded (a short future above the fly's upper wing), which the master prompt's defined-risk rule forbids; the engine now refuses any futures leg on an option structure |
| A4 | **Expiry de-risk** | all selling | on expiry day close any structure with a short strike within 0.5 % of the index by 14:45 (CAS 2.0 settles on the 15:00–15:30 VWAP) | pin-risk control |
| A5 | **Event guard** | all new entries | no new entry on a day in the exchange file's events list (RBI, FOMC, CPI, budget) | exchange file v3+ events |
| A6 | **Profit take** | per arm | close at X % of credit captured (A-850 uses none; condors 50 %) | from each arm's frozen rule |
| A7 | **Futures time exit** | futures | flat by 15:15; no entry after 14:50 (except the momentum arm's 14:45) | §1a overnight rule |
| A8 | **Margin guard** | PAPER-SELL / FUT | refuse an entry if estimated margin would exceed the engine's share (selling ≤ ₹7.5 L, futures ≤ ₹5 L) | §1a |

### 4.3 Automatic arm-kill (the "don't need to worry" part)

Every arm is checked after each closed trade:

- **Drawdown kill:** the arm's forward drawdown exceeds 1.5 × the worst drawdown of its backtest → arm PAUSED.
- **Sequential test (SPRT):** H0 = mean trade ≥ the backtest mean, H1 = mean trade ≤ 0, α = β = 0.05, on per-trade
  nets → when H1 is accepted, arm PAUSED.
- **Streak kill:** 6 losing cycles in a row (selling) or 8 losing days (futures) → arm PAUSED.
- **Pool rules (§1a)** stay on top: 15 % drawdown hard stop, 2 % daily kill, 4 % weekly pause, 4 losses in a row →
  engine stops for the day.

A PAUSED arm keeps being computed virtually (so its record continues) but places no PAPER orders. Un-pausing needs
the account holder's word: `--mode=lab-unpause --arm=ID [--run=N]` writes a request that the engine applies at the
next session start (its drawdown then measured from there, streak and SPRT restarted; logged as ARM_UNPAUSED). It is
a request, not an edit of the guard row, because a running live lab would overwrite that at its next save. The daily report lists each arm: label, trades, net, PF, SPRT state, paused or not.

## 4. Architecture (built 9 Dec 2026, worktree `auto-trade-lab`, branch `feature/paper-lab`; committed cc25ef9d, pushed)

### 4.1 Why a separate module, not the existing OMS

The buying engine's `TradingSession` / `OrderManager` / `PaperBroker` are single-leg and are what PAPER-1 runs on
(frozen until ~19 Jan 2027). Teaching them multi-leg structures would change code PAPER-1 executes. So the lab is a
new Maven module, `lab`, that touches none of it:

| Piece | Class | What it does |
|---|---|---|
| Market view | `MarketState` | index spot + minute series, nearest future top of book, every captured option's top of book; ignores everything before 09:15 (pre-open books are crossed); clock = `receivedAt` (no look-ahead) |
| Fills | `LabEngine.Ctx.open/close` | buy at the ask, sell at the bid of the latest quote; a quote older than 120 s is not tradable (the action is deferred and logged) |
| Costs | `LabCosts` | 2026 statutory rates (STT 0.15 % sold options / exercise, 0.05 % sold futures; exchange, SEBI, stamp, GST; ₹30 an order) |
| Expiry | `LabEngine.endDay` | expiring legs settle at intrinsic on the mean of the 15:00–15:29 index minute closes (CAS 2.0 settlement proxy); exercise STT on long ITM legs |
| Naked-short block | `LabEngine.maxLossPts` | worst payoff at expiry over every strike; unbounded → `OPEN_REFUSED`, always |
| Arms | `OptionSellArm` (fly / condor / call or put spread / OI-wall spread, A2 re-centre or roll, A3 hedge, A4, A5, A6, stop) and `FuturesArm` (basis, momentum, ORB, VWAP, EMA, FII OI, trend) | one class per family, parameters from the lab file |
| Arm-kill | `ArmGuard` | drawdown > 1.5 × backtest worst, 6/8 losers in a row, Wald SPRT (H0 = backtest mean, H1 = 0, α = β = 0.05) → PAUSED; a paused arm keeps trading in the VIRTUAL book |
| Pool | `PoolGuard` | §1a: 15 % hard stop, 10 % size cut (1 lot cannot halve → no entry), ₹25 K a trade, 2 % daily global, 1.5 % daily per engine, 4 % weekly, margin caps (selling ₹7.5 L / futures ₹5 L, margin ≈ 1.5 × max loss until the broker margin call exists), ≤ 3 selling structures, ≤ 1 futures lot an index, 4 losses in a row → engine off for the day |
| Books | `Structure.Book` | `PAPER_SELL` / `PAPER_FUT` (CANDIDATE only, on the pool), `SHADOW_LAB` (COMPARISON and RESEARCH_FAILED, virtual 1 lot), `VIRTUAL` (paused arm or pool refusal, with the reason) |
| Storage | `JdbcLabStore` + migration `V79__lab.sql` (renumbered from V78 on 9 Dec: main took V78 for the small-account pool) | own schema `lab`: `run`, `structure` (legs, adjustments, costs, net, book + reason), `event` (every open, close, adjustment, skip, refusal, pause, pool kill), `state` (arm memory and guard state, so a restart mid-day re-enters nothing and loses no close) |
| Config | `config/lab/lab.v1.yaml` | arms, labels, frozen rules, guard references (backtest mean / sd / worst DD per trade), §1a pool limits; validated like every threshold file; a change is `lab.v2.yaml` |
| Report | `LabReport` | per arm: label, trades, account trades, net, per trade, PF, win %, worst DD, costs, guard state |

### 4.2 How it runs

- **Live (PAPER):** `SessionRunner` adds a third branch to the live feed (`TeeFeed` + `QueueFeed`, FAIL overflow) only
  when `autotrade.lab.enabled=true` (default **false**). The lab runs on its own thread; if it falls behind or fails,
  its branch is released and it stops for the day — the PAPER-1 session never waits on it. One LIVE `lab.run` row per
  config hash carries open structures and guard state from day to day.
- **Replay:** `--mode=lab-replay --from=D --to=D [--lab-store=memory|db] [--lab-file=...]` streams the own capture
  day by day into one engine (structures carry across days, as live), then prints the scorecard.
  `--mode=lab-report --run=N` prints a stored run's scorecard (open structures counted separately, never in the net).
  `--mode=lab-settle --id=N --price=P` settles an expired structure the lab could not (SETTLE_FAILED), at the next
  session start.
- **Restarts:** the live lab saves its state every minute something changes; a stop or restart before 15:30 settles
  and closes nothing (`finish(false)`), the restarted lab restores its open structures, arm memory, guards and pool.
- **Expiry settlement, in order:** the 15:00–15:29 minute-close mean the lab captured at 15:30 → a price set by
  `lab-settle` → the same mean from our own capture (`md.index_tick`) when the lab missed the day → the last index
  price it saw (closed as EXPIRY_UNSEEN) → SETTLE_FAILED (left open, still marked at its last mark in the pool). A day
  whose capture has no 15:00–15:29 minutes closes as EXPIRY_APPROX on the last price.
- **Isolation:** the lab uses its own 2-connection DB pool, not PAPER-1's; its branch is teed so its queue offer runs
  after the session's and the LIVE signal source's; a session that fails to start ends the lab's branch.
- **Never a broker order.** The lab module has no broker dependency at all.

### 4.3 Adjustments A4 and A5 in v1

A4 (expiry de-risk) and A5 (event guard) are built as switches but are **off on every v1 arm**: the CANDIDATE's and
COMPARISON's evidence was measured without them, and switching them on would change the rule being tested. They
can get their own COMPARISON arm in `lab.v2` once the candidate has forward cycles to compare against.

### 4.4 Known limits (stated, not fixed)

- Fills are top of book for 1 lot; no queue position, no partial fills, no impact. Selling 1 lot at the touch is
  realistic on NIFTY / SENSEX weeklies; more lots would not be.
- Decisions run once a minute on the previous minute's state; the A-848 tracker checks stops on every quote, so the
  two can differ by up to a minute on a stop.
- Settlement uses the minute-close mean, not the exchange's traded VWAP.
- Margin is a stand-in (1.5 × max loss; futures 12 % of notional) until the broker's order-margin call is built.
- The A3 hedge uses the feed's own option deltas; when a leg's delta is missing (null, or the proto default 0.0 without
  complete analytics) the hedge is not evaluated that minute.
- Pool equity marks a structure without a fresh quote at its last mark, net of entry costs (never 0).
- A lab-file change starts a new LIVE run; open structures of the old run are warned about at start but no longer
  managed or marked (close them, or let them settle, before changing the file).
- Max loss and margin after an adjustment are recomputed on the open legs only.
- The own capture holds the nearest expiry only, ±20 strikes: a holiday-week entry day or a far OI wall is skipped
  and logged.

## 5. First lab replay, 9 Dec 2026 (DESCRIPTIVE, in-sample: these 48 tick days were already used by A-846..A-848)

`--mode=lab-replay --from=2026-09-28 --to=2026-12-08 --lab-store=memory` (lab.v1, 48 own-capture days, 1 lot an arm;
files `auto-trade-lab/.local/lab/replay-2026-09-28_2026-12-08-*`). Two engine bugs found by the first run and fixed
before this one: the nearest future never rolled (futures arms stopped after the October expiry) and condor wings sat
outside the capture band. The COMPARISON arms now run in SHADOW-LAB (section 1).

| Arm | Label | Trades | Net ₹ | PF | Note |
|---|---|---|---|---|---|
| if-w2-sl15 | CANDIDATE | 8 | +17,646 | 1.68 | all 8 on PAPER-SELL |
| if-w2-sl20 | COMPARISON | 8 | +19,784 | 1.76 | = A-848 tracker on all 9 cycles (same entries and credits; 5 exits to the rupee, 3 take-profits a minute later; one waited a day because the lab refuses a quote > 120 s old): −₹2,446 vs the tracker |
| if-w2-sl15-recenter | COMPARISON | 11 | −4,434 | 0.86 | A2 re-centre: two extra round trips, worse here |
| if-w2-sl15-hedge | COMPARISON | 8 | +6,724 | 1.26 | A3 fired in 5 cycles; −₹10.9 K vs unhedged |
| ccs / pcs / ic / ic-adj / exp-fly / oi-wall | RESEARCH_FAILED | 8–20 each | −10.3 K … +19.2 K | 0.62 … ∞ | 8–20 trades: nothing to read |
| fut-* (6 intraday rules) | RESEARCH_FAILED | 25–92 | −1.90 L … +0.43 L | 0.15 … 1.18 | all six auto-PAUSED by the arm-kill (5 by the 8-loss streak, basis-follow by drawdown > 1.5 × backtest worst); costs ≈ ₹920 a round trip |

**Regression gate:** the 48-day PAPER-1 buying replay on an image of this branch (`autotrade-trading-core:paper-lab-local`,
same frozen config and arguments as the Phase 1 baseline) is identical on all 48 days: net ₹98,70,807 both
(`.local/lab-regress/`).

Nothing here is evidence for any arm: 8 cycles is not a sample, and the days are in-sample. The forward record starts
when the live lab is switched on.

## 6. Code review, 9 Dec 2026 (own review + an independent reviewer), and the replay after the fixes

**Found and fixed** (each pinned by a test in `LabEngineTest` / `JdbcLabStoreIT`; 18 tests, the IT on TimescaleDB with
every migration):

| # | What was wrong | Effect before the fix |
|---|---|---|
| 1 | The live lab thread ended the day on any stop (`finish()`) | a restart at noon would have settled open flies at a noon price and closed futures |
| 2 | Pool day/week start counted the overnight open mark as today's loss, and a structure settled after the 15:30 check twice | the 1.5 % engine kill fired late or early by the size of the expiring fly's mark (every candidate expiry) |
| 3 | A pool kill closed once; a stale quote left the structure open for good. Kills were lost on restart | a daily kill could leave positions open; a restart re-opened entries after a kill |
| 4 | An expiry the lab missed (stopped before 15:30) left the structure open forever, holding a slot and blocking the arm | the candidate would stop trading silently. Now: 15:30 capture → `lab-settle` → own capture → last price → SETTLE_FAILED |
| 5 | A3 hedged with a short/long future | unbounded loss on one side of a fly (master prompt forbids). A3 now buys an ATM option; futures legs on option structures are refused |
| 6 | Adjustments could strip a long wing or add a short (only `open` checked naked) | an adjustment could leave a naked short |
| 7 | A missing Upstox delta arrives as 0.0 and was used | spurious A3 hedges live |
| 8 | Futures legs priced off whichever contract was nearest; basis and EMA series ran across the roll; `tradedOn` not saved | a futures hedge marked on the next contract; a restart could re-enter a futures arm the same day |
| 9 | SL/TP used the original credit after adjustments | wrong stop after a roll or hedge |
| 10 | The A2 roll could invert a condor after a gap; the new short could be added before its long | both spreads in the money; a moment with a naked short |
| 11 | One stale quote at 10:00 lost the whole cycle | now a 5-minute entry window (one extra cycle in the replay, below) |
| 12 | Holiday-week cycles skipped with no log | now SKIP events ("entry day … passed") |
| 13 | `lab-unpause` edited the guard row a running lab overwrites; no `lab-settle`; `lab-report` took any run id | request applied at the next session start; `lab-settle` added; run id checked |
| 14 | The live lab used PAPER-1's DB pool, teed ahead of the LIVE signal branch, 500 K queue, leaked its thread if the session failed to start | own 2-connection pool, teed last, 200 K queue, ended on a failed start |
| 15 | Scorecard dropped open structures and added shadow arms into one total | open count shown; ACCOUNT total separate from ALL ARMS |

**Checked by the reviewer and found correct:** no look-ahead (each minute runs on the previous minute's state), IST
everywhere, cost and P&L signs, the SPRT bounds, JSON restore types, the migration, and that no lab exception can
reach the session's feed thread. Its claim that the NSE exchange charge is 0.03503 % is not right for 2026: the repo's
own cost file v4z has 0.03553 % from 1 Apr 2026, which the lab uses.

**Not fixed (stated):** the far wing of a re-centred fly can drift outside the ±20-strike capture band, so A2 closes
are deferred for whole days (now logged once a day); `if-w2-sl15-recenter`'s number partly measures that. A lab-file
change orphans the old run's open structures (warned at start). Max loss after an adjustment is on the open legs only.
The fat jar ships V79, so a live start of this branch on the Mac would apply V79 to the shared DB: not done.

**Replay after the fixes** (same 48 days, `.local/lab/replay-v1c-mem.log`), descriptive and in-sample as before:

| Arm | Before (§5) | After | Why it moved |
|---|---|---|---|
| if-w2-sl15 (CANDIDATE) | 8 trades +17,646 | 9 closed +15,791, 1 open | the entry window took 21 Oct at 10:02 (−₹1,854) |
| if-w2-sl20 (= A-848) | +19,784 | +17,930 | same extra cycle; every cycle the A-848 tracker took is still identical (lab − tracker −₹2,446, unchanged) |
| if-w2-sl15-hedge | +6,724 | −2,763 | A3 now buys an option instead of a future |
| if-w2-sl15-recenter | −4,434 | −6,348 | extra cycle; deferred closes (above) |
| fut-* | all six PAUSED | all six PAUSED | unchanged |


**Regression gate after the fixes:** PAPER-1's 48-day buying replay on `autotrade-trading-core:paper-lab-local2`
(jar c348b190, all fixes except the report split and the deferred-close log throttle, both lab-only and inert with the
lab off) is identical to the Phase 1 baseline on all 48 days: ₹98,70,807 both (`.local/lab-regress2/`).

## 7. Quantitative audit fixes, 9 Dec 2026 night (audit: `2026-12-09-phase3-quant-audit.md`)

The account holder approved fixing five lab defects. These are code changes only: no arm's rule, label or parameter
changed, and `lab.v1.yaml` is untouched.

| Audit ID | Defect | Fix |
|---|---|---|
| D-01 | Expiries settled on the mean of the 15:00–15:29 index minutes (off by up to 146 NIFTY / 358 SENSEX points) | `Lab.settlementFrom` returns the exchange's final settlement price: a price recorded in the new `lab.settlement` table (`--mode=lab-fsp`) first; for expiries before 7 Dec 2026, the official close, which is the index's last print in `md.index_tick` (read from a print at 15:35 or later); from 7 Dec (CAS 2.0) nothing else. Without a price a structure stays open as `SETTLEMENT_PENDING`: logged once, retried every session start, never guessed. While pending it holds no arm or pool slot, and no pool kill acts on it. The 15:30 "settlement capture" and the averaged proxy are gone. |
| D-03 | One unquoted leg (a far wing out of the ±20-strike band) made every exit rule blind | Marks and exits use estimates for option legs without a fresh quote, but only while at least one leg of the structure is fresh. A long is valued at its intrinsic value (≥ 0), a lower bound. A short is valued at the larger of its intrinsic value and its last ask this session. A close leaves an unquoted out-of-the-money long at 0 (`LEG_LEFT_AT_ZERO`). It never fills a short without a quote (`CLOSE_DEFERRED`), so no leg is ever naked. |
| D-05 | Live restart: the pool's day start used stale marks (closing marks were never persisted) | `endDay` writes every open structure after the day's marks (`meta.lastMark`), so a restarted engine starts the day from yesterday's closing marks. |
| D-06 | An A3 hedge's premium shrank the credit the stop compares against | Hedge legs carry a `hedge` flag (persisted) and are left out of `creditForExits`. SL/TP are evaluated on the option legs' profit including the hedge: profit ≤ −(m−1)·credit, profit ≥ tp·credit. Without a hedge this is exactly the registered rule (`OptionSellArmTest`). The hedge leg is found by its flag, not by name. |
| D-12 | Live state was saved under one shared "LIVE" scope | State is scoped `LIVE:<run id>`. The live lab refuses to start (the session still runs) while structures of another lab file version are open. `lab-unpause` finds the live run of the current file version. |

V79 gained `lab.settlement`. V79 has never been applied to any database, so no new migration number was used. Main's
next free number stays V80.

Tests added: the official price settles and the last half hour's average is ignored; a missing price waits, takes no
slot and settles once recorded; a feed stop before the day end settles at the next session start; a lost wing at 0 lets
the stop fire; an unquoted short is never filled; hedge premium kept out of the credit; profit-form rule ≡ registered
rule; restart day start from persisted marks; run-scoped state and orphan count; settlement source against real tables
(official close before CAS 2.0, recorded price after, a recorded price always wins).

## 8. lab.v2 and the forward run, 10 Dec 2026 (account holder: "Yes, do both")

**lab.v2** (`config/lab/lab.v2.yaml`) changes labels only: `if-w2-sl15` CANDIDATE → RESEARCH_FAILED, because its
re-settled hold-out fails its own gate (+₹10.8 K / 34, PF 1.08, t 0.19; ledger "A-850 amendment"). No arm is CANDIDATE,
so every structure goes to SHADOW-LAB: nothing is booked to PAPER-SELL or PAPER-FUT and the pool takes nothing. Its
guard mean is the corrected 151-cycle mean (536); sd and worst drawdown are v1's. The default lab file is now v2. A
test checks that v2 has the same arms with the same rule parameters as v1 and no CANDIDATE.

**Why not the live tee on the Mac container.** On 10 Dec the Mac PAPER container runs d9faa958 and its database is at
V70; main is at V78 and the lab needs V79. Switching the flag on would mean redeploying the live PAPER container and
applying nine migrations to its database during the PAPER-1 freeze. Not done.

**What runs instead: `--mode=lab-forward`**, nightly inside the installed daily sync (after the bhavcopy settlement
fetch). It replays each finished session's own capture into one continuing LIVE run, restored from the run's saved
state, so positions, arm memory and guards carry from night to night exactly as the live tee would (decisions are made
once a minute on the previous minute's state either way; only real-time alerts are lost). Details:

- Its own database `autotrade_lab` on the same Postgres server (`--autotrade.lab.db-url`), migrated by Flyway inside
  the lab on first use; a URL equal to the trading database is refused, so Flyway never runs on the trading one.
  Market data (`md.*`) and FII OI are read from the trading database, read only.
- Watermark: `lab.run.last_session`. A missed night is caught up the next night; a session with no capture is logged
  (NO_CAPTURE) and skipped; an error stops the run at the last finished day. Today is taken only after 15:50 IST.
- `--fsp-file` loads the bhavcopy settlement prices (`trackers/fsp.csv`) first, so CAS 2.0 expiries waiting in
  SETTLEMENT_PENDING settle the night the price is published.
- Refused while `autotrade.lab.enabled` is on (both would write the same run).
- Image `autotrade-trading-core:lab-4b7b01bc` (d389cffd + lab.v2 + lab-forward, not yet committed); config snapshot in
  `~/.autotrade-sync/lab/config`; logs in `~/.autotrade-sync/lab/logs/`. Report any time:
  `--mode=lab-report --run=1 --autotrade.lab.db-url=jdbc:postgresql://postgres:5432/autotrade_lab`.

**First night**, run by hand on 10 Dec: session 9 Dec (the first after the research data), 7.24 M events, run 1. Ten
option structures opened (all SHADOW_LAB); the five intraday futures arms traded twice each and lost all ten trades
(−₹32.9 K together, costs ₹9.9 K). Trading database checked after: still V70, no lab schema. A second run the same
day reported "up to date" and changed nothing.

**Reading the record.** The promotion framework (audit §8) needs at least 30 forward cycles before any arm can be
discussed; for the weekly flies that is about 15 weeks per underlying. Until then the record is collected, not read.

## 9. lab.v3, 10 Dec 2026 (account holder: "Now do lab.v3 retiring the 12 arms")

Decision 2 of the quant research and architecture assessment (`docs/plans/2026-12-10-quant-research-architecture-assessment.md`
§4). **Config only**: `config/lab/lab.v3.yaml` keeps v2's six arms with the same rules, labels, guard references and §1a
pool, and drops twelve. v1 and v2 are unchanged; the retired arms' code stays in the module.

| Kept (all SHADOW-LAB) | Why |
|---|---|
| `if-w2-sl15`, `if-w2-sl20` | Forward observation of the fly family; sl20 cross-checks the A-848 tracker |
| `ccs-k1-w05`, `pcs-k1-w05` | Direction controls: their difference measures index drift |
| `ic-k1-w2` | Control for R5 (adaptive selling), if R5 runs |
| `exp-fly-w1` | Re-tested only under R4 (CAS 2.0 settlement) |

Retired: `if-w2-sl15-recenter`, `if-w2-sl15-hedge`, `ic-k1-w2-adj` (A-852), `oi-wall-ccs`, `oi-wall-pcs` (A-495 / A-769,
D-16), and all seven futures arms (`fut-basis-follow` out of sample −₹1.80 L / 23, PF 0.15; the A-846 five; `fut-trend-60`,
A-851). Each failed its registered test and every extra arm is one more trial in the family count.

Test: `LabEngineTest.labV3RetiresTwelveArmsAndKeepsTheOtherSixUnchanged`.

**Nightly.** The sync's lab-forward step names `lab.v3` (same image `lab-4b7b01bc`, no code change). A new lab file
version is a new LIVE run in `autotrade_lab`; it starts at 9 Dec like the v2 run (`--from`, first night only). The v2 run
stops at 10 Dec (2 sessions); its structures still open stay unmanaged, and lab-forward logs how many each night.
Switch-over on 10 Dec after the sync: install from git, v3's first night by hand, and 48-day lab replays on v2 and v3 to
show the kept arms identical (`.local/lab-v3/progress.txt`). Rollback: point the step back to `lab.v2.yaml`.
