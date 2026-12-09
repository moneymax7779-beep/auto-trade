# Options Defence & Firefighting Engine: design, 9 Dec 2026

Status (10 Dec 2026): **the VIRTUAL defence monitor is built (§11). No adjustment engine.** The account holder
asked for the monitor after A-852 (§10) found that no adjustment beats doing nothing. The monitor never trades or
blocks an exit. By default it only logs the entries it would block, and with enforcing on, a blocked entry goes to the
VIRTUAL book. LIVE stays off. The options-buying engine (PAPER-1, LIVE followers) is not touched.

Evidence first: A-852 (ledger, registered before any number) compares the six policies the addendum names on the
frozen fly `if-w2-sl15`. Its result is in §10 and decides what gets built. The aim is the addendum's own: less
portfolio damage and better long-run net expectancy, not rescuing trades.

## 1. Where it sits

```mermaid
flowchart LR
  subgraph Feed[Own capture]
    Q[option ticks: bid/ask x5 depth, qty, OI, broker IV + greeks]
    I[index + futures ticks]
  end
  Q --> MS[MarketState]
  I --> MS
  MS --> ARMS[Strategy arms: entries only]
  MS --> DE[Defence Engine]
  POS[(Positions: lab structures, PAPER-SELL / PAPER-FUT books, broker positions where authorized)] --> DE
  DE -->|RiskSnapshot per structure + portfolio| RM[(lab.defence_snapshot)]
  DE -->|DefenceDecision| AUTH[Authorizer: 8 checks]
  AUTH -->|pass| EX[Sequenced executor]
  AUTH -->|fail| FALL[Risk-reduction / emergency exit]
  EX --> FILLS[Fills + reconciliation]
  FILLS --> POS
  DE -->|entry block| ARMS
  DE --> AUD[(lab.defence_event: every decision)]
```

- **Independent of entry logic.** Arms open structures. The Defence Engine only reads positions and market state, and
  it can (a) adjust or exit a structure, or (b) block new entries for an engine, an underlying or the whole book. It
  never blocks a risk-reducing exit. It runs after the arms' `manage()` in the same minute, so the arms' own
  registered exits (SL/TP/TIME) keep precedence and the frozen rules are unchanged.
- **Scope.** Lab structures (PAPER-SELL, PAPER-FUT) first. PAPER-1/LIVE buying positions are long premium (defined
  risk), so only the monitoring and entry-block parts apply to them, and only on a separate authorization.
- **Modes per adjustment**: OFF → VIRTUAL (decision logged, nothing traded) → PAPER (traded in the lab book) → LIVE
  (needs the account holder's explicit word per adjustment, per account).

## 2. Risk calculations (every open structure, every minute)

Notation: leg i has sign sᵢ (+1 long, −1 short), lots nᵢ, lot size Lᵢ (NIFTY 65, SENSEX 20, from the tick's
`lot_size`), quantity qᵢ = sᵢ·nᵢ·Lᵢ, spot S, time to expiry τ in years (trading-minute clock to 15:30 IST on expiry),
r = 0 (index options settle in cash).

| Measure | Formula |
|---|---|
| Greeks per leg | Black-76 on the synthetic forward F = K + C_mid − P_mid (quoted strike nearest spot), r = 0, τ in years ACT/365 to 15:30 IST; each leg's IV solved from its own mid (an unquoted leg takes the ATM IV and flags the snapshot `estimated`). The monitor computes every greek itself; broker greeks (84–89 % of ticks on 8 Dec) are not summed with model ones, because their units and conventions are not documented. |
| Net delta (index units) | Δ_net = Σ qᵢ Δᵢ. ₹ per 1 point = Δ_net. Share-equivalent lots = Δ_net / L. |
| Net gamma | Γ_net = Σ qᵢ Γᵢ (₹ per point² / 2: P&L ≈ Δ_net·dS + ½ Γ_net·dS²) |
| Net theta | Θ_net = Σ qᵢ Θᵢ, ₹ per calendar day (broker convention; Black-76 Θ/365) |
| Net vega | ν_net = Σ qᵢ νᵢ, ₹ per 1 vol point |
| Executable liquidation value | V_liq = Σ_long qᵢ·bidᵢ + Σ_short qᵢ·askᵢ − exit costs (the lab's LabCosts). It walks the depth when qty exceeds level-1 size: fill = Σ_levels min(remaining, sizeₖ)·pxₖ / qty. A leg with no fresh quote: long OTM = 0, long ITM = intrinsic, short = max(intrinsic, last ask this session), flagged `estimated`. |
| Realised / unrealised P&L | realised = Σ closed legs sᵢ·(exitᵢ − entryᵢ)·|qᵢ| − costs; unrealised = V_liq − Σ open sᵢ·entryᵢ·|qᵢ| |
| Remaining max theoretical loss | the expiry payoff is piecewise linear, so ML = −min over S ∈ {0, every strike, max strike + 5W} of [realised + Σ open qᵢ·(intrinsicᵢ(S) − entryᵢ)] − remaining costs. |
| Stress loss | full revaluation (not Taylor) of the open option legs on dS ∈ {−3 … +3} × the 1-day 99 % move (2.33 · IV_ATM · S / √365) × dIV ∈ {−5, 0, +5, +10} vol pts × horizon {now, +1 day}, against the model value now. Report the worst cell. |
| Margin utilisation | SPAN-style proxy for defined-risk structures: max(ML, worst stress cell) + 0 premium blocked for shorts covered by wings (NSE: hedged positions get the spread benefit). Utilisation = Σ structures / pool capital. The broker's own margin call replaces it when LIVE. |
| Distance to short strikes | for each open short: dₖ = (S − K)/S in %, in points, and in σ units: (S − K)/(σ_IV·S·√τ). |
| Liquidity / slippage risk | per leg: spread vs the median of the quoted strikes within ±5 strikes of spot. `ILLIQUID` only when the spread is ≥ 3× that median both in % of mid and in points (a cheap wing's 1-point spread is normal); `THIN` when the quantity is beyond the first level's size; `STALE` when a quote is older than 60 s or missing. |

All in ₹ for the structure's actual quantity. Contract multipliers come from the instrument, never a constant.

## 3. Adjustment catalogue and compatibility

Every adjustment is a function `propose(structure, market) → TargetPosition`: the complete set of legs after the
adjustment, old and new, never a delta of orders. The authorizer (§5) and the executor (§6) work from that target.

| # | Adjustment | Target position (up move; down is the mirror) |
|---|---|---|
| A1 | Tested-side spread reduction | close the tested short and its wing; keep the untested spread |
| A2 | Unbalanced iron fly | buy back k of n tested-side shorts (n ≥ 2 lots), or add a second untested-side short spread for credit |
| A3 | Fly → condor | move the tested short to the ATM strike (capped one step inside its wing); the untested side stays: an iron condor |
| A4 | Threatened short roll | close the tested short and sell the same type at K′ (further OTM or a later expiry), keep or move its wing so width ≤ the original |
| A5 | Protective long (delta hedge) | buy the tested side's ATM option, lots = round(|Δ_net| / (Δ_ATM·L)); hedge premium is never credit (D-06) |
| A6 | One-time ATM re-centre | close all, open the same shape at ATM, same width and expiry |
| A7 | Opposite-side retention | after A1/A4, keep the untested spread to expiry with its own stop at −1× its credit |
| A8 | Partial profit protection | when realised + unrealised ≥ 50 % of max profit: close the tested side (or the whole) and hold the rest with a breakeven stop |
| A9 | Gamma-risk reduction | when ½·|Γ_net|·(1σ day move)² > 50 % of the remaining loss room, or on expiry day after 13:00: close the shorts nearest the money first |
| A10 | Vol-shock protection | when ATM IV rises ≥ 3 vol pts in 30 min or vega stress > loss room: buy a longer-dated ATM option (vega positive) or reduce shorts |

Compatibility (✓ applicable, – not applicable, ○ applicable only with ≥ 2 lots):

| Strategy \ Adj. | A1 | A2 | A3 | A4 | A5 | A6 | A7 | A8 | A9 | A10 |
|---|---|---|---|---|---|---|---|---|---|---|
| Iron fly (if-w2-*) | ✓ | ○ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| Iron condor (ic-k1-*) | ✓ | ○ | – | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ | ✓ |
| Credit spread (ccs/pcs, oi-wall-*) | close all | – | – | ✓ | ✓ | – | – | ✓ | ✓ | ✓ |
| Expiry fly (exp-fly-w1) | ✓ | – | ✓ | – (no time) | ✓ | – | ✓ | ✓ | ✓ | – |
| Futures (fut-*) | – | – | – | – | protective option | – | – | trail | – | – |
| Long premium (PAPER-1 buys) | – | – | – | – | – | – | – | monitor only | – | – |

## 4. Firefighting scenarios

| Scenario | Detection | Response (in order) |
|---|---|---|
| Sudden directional move | |dS| ≥ 2.5 σ in 15 min (σ = IV_ATM·S/√365·√(15/375)); a short is *tested* when it has moved 0.5 σ closer to the money than when first seen (a fly's shorts start at the money) | block entries on that underlying for 30 min → the arm's registered stop if due (no automatic adjustment: A-852) |
| Gap through a short strike | session open beyond a short strike | no adjustment in the first 2 min (the book is unreliable); at 09:17, close the tested side at executable prices if loss ≥ stop, else the policy |
| Gamma explosion | A9 condition | A9; on expiry day after 14:30 the whole structure is closed |
| IV expansion / vol shock | A10 condition | A10 or reduce; never add shorts while IV is rising |
| Liquidity deterioration | `ILLIQUID` flag | no adjustment that opens legs; exits allowed only with a limit at mid ± ½ spread and a 30 s chase, then the market side |
| Missing / stale quotes | quote age > 60 s on a leg | estimated marks (§2); a stop on estimates may close: OTM longs left at 0, an unquoted short never filled blind (lab D-03 rule) |
| Partial fills | fill qty < order qty after timeout | §6 recovery: finish the risk-reducing side first; never open the replacement short until the old short is fully closed |
| Broker disconnect | heartbeat > 10 s or order ack > 5 s | entries blocked; resting stops stay at the broker (existing live stop-watch G1/G2); on reconnect: reconcile before any new order |
| Margin escalation | utilisation > 80 % (proxy or broker) | entries blocked; at > 95 %, reduce the structure with the worst ML/credit first |
| Reconciliation mismatch | broker positions ≠ book after any fill or every 60 s | freeze adjustments on that underlying, alert, and adopt the broker's quantities as truth (existing BrokerReconciler); never "fix" by sending orders automatically |
| Expiry settlement risk | expiry day, short within 0.5 % of S after 15:00, or long ITM | close before 15:20 when the pin risk (½Γ·(0.3 % S)²) exceeds 25 % of the credit; settlement from the official FSP only (lab D-01) |

## 5. Authorization (all eight checks, or nothing is traded)

```
authorize(target, current):
  1 simulate     target legs complete, defined risk: every short has a long of the same type and expiry
                 at least as far OTM, same quantity (no naked exposure)
  2 costs        incremental cost = Σ order legs (fixed costs + half spread x qty, depth-walked)
  3 max loss     ML(target) computed (§2); must be ≤ ML(current) + incremental cost, or ≤ the arm's stop room
  4 stress       worst stress cell of the post-adjustment portfolio ≤ the pool's day limit room
  5 margin       margin proxy (and the broker's, when LIVE) after the trade ≤ 80 % of the pool
  6 contracts    every leg's instrument exists in today's instrument master (token, lot, freeze qty)
  7 quotes       every leg traded has a quote ≤ 5 s old with bid > 0, ask ≥ bid, spread% ≤ 3x median
  8 sequencing   the plan (§6) opens no short before its protection is filled
fail → fallback: the arm's stop/exit (risk reduction), or the emergency close of the structure; logged with
       the failed check
```

## 6. Execution sequencing and recovery

Every multi-leg adjustment is a plan of phases. A phase starts only after the previous one is **filled and
reconciled**:

1. **Reduce**: close or hedge the threatened short (buy back the short, or buy the protective long).
2. **Verify**: fills confirmed by the broker (order status FILLED with the filled qty), positions re-read and matched.
3. **Protect**: open the replacement long legs (wings).
4. **Replace**: only then sell the replacement shorts.
5. **Reconcile**: broker positions vs the target, after every phase.

```mermaid
stateDiagram-v2
  [*] --> MONITOR
  MONITOR --> TRIGGERED: condition met
  TRIGGERED --> AUTHORIZING
  AUTHORIZING --> MONITOR: VIRTUAL mode (logged only)
  AUTHORIZING --> FALLBACK: any check fails
  AUTHORIZING --> REDUCING: pass
  REDUCING --> VERIFYING: orders acked
  VERIFYING --> PROTECTING: reduce phase filled + reconciled
  VERIFYING --> RECOVERING: partial / timeout / mismatch
  PROTECTING --> REPLACING: wings filled + reconciled
  PROTECTING --> RECOVERING
  REPLACING --> RECONCILING: shorts filled
  REPLACING --> RECOVERING
  RECONCILING --> MONITOR: book == broker
  RECONCILING --> FROZEN: mismatch
  RECOVERING --> MONITOR: finished the reduce side, rest abandoned (structure is now smaller, defined risk)
  RECOVERING --> FALLBACK: cannot finish the reduce side
  FALLBACK --> MONITOR: structure closed or stopped
  FROZEN --> MONITOR: account holder releases
```

- **Idempotency**: every order carries `client_order_id = sha256(structure_id, decision_id, phase, leg)[:20]`. A retry
  sends the same id, and the broker rejects duplicates. `lab.defence_order` has a unique key on that id, so a restart
  never re-sends a phase that was acked.
- **Partial fills**: a reduce phase is chased (limit at mid → the executable side after 30 s), never abandoned. A
  protect/replace phase that cannot fill in 60 s is cancelled. The structure stays at its reduced, defined-risk state,
  and the decision ends as `PARTIAL_ABANDONED`. A short is never sold without its full protection filled.
- **Never assume a fill**: the book changes only on a broker fill report (LIVE) or a simulated fill at captured
  bid/ask (lab).

## 7. Schemas (new migration, numbered when built; V80 is main's next free number)

```sql
create table lab.defence_snapshot (          -- one row per structure per minute while open (lab only)
  structure_id bigint not null, ts timestamptz not null, spot numeric(12,2),
  delta numeric, gamma numeric, theta numeric, vega numeric, liq_value numeric, estimated boolean,
  realized numeric, unrealized numeric, max_loss numeric, stress_worst numeric, stress_cell text,
  margin numeric, short_dist_pct numeric, liquidity_flag text,
  primary key (structure_id, ts));
create table lab.defence_decision (
  id bigserial primary key, structure_id bigint not null, ts timestamptz not null, scenario text not null,
  adjustment text not null, mode text not null check (mode in ('VIRTUAL','PAPER','LIVE')),
  current_legs jsonb not null, target_legs jsonb not null, checks jsonb not null,  -- the 8 checks, value + pass
  outcome text not null,   -- AUTHORIZED, REJECTED:<check>, FALLBACK, DONE, PARTIAL_ABANDONED, FROZEN
  incremental_cost numeric, ml_before numeric, ml_after numeric, stress_before numeric, stress_after numeric);
create table lab.defence_order (
  client_order_id text primary key, decision_id bigint not null references lab.defence_decision(id),
  phase text not null, leg jsonb not null, qty int not null, filled int not null default 0,
  avg_px numeric, status text not null, sent_at timestamptz, updated_at timestamptz);
```

Events (`lab.event`): `DEFENCE_TRIGGER`, `DEFENCE_REJECTED`, `DEFENCE_PHASE`, `DEFENCE_DONE`, `ENTRY_BLOCK`,
`ENTRY_UNBLOCK`, `RECON_MISMATCH`. Each carries the decision id, so every decision can be audited end to end
(deliverable 10).

## 8. Tests (written with the engine, not before approval)

Unit: greeks aggregation with lot multipliers (NIFTY 65 vs SENSEX 20); V_liq walking depth; ML piecewise-linear
against brute force; stress grid with full revaluation; every `propose()` keeps defined risk; each of the 8 checks
rejects the bad case it names; sequencing never opens a short before its wing; idempotent order ids across a restart;
partial fill → `PARTIAL_ABANDONED` with defined risk; stale short → no blind fill.

Integration (Testcontainers): decision → orders → fills → reconcile round trip in the lab store; a restart mid-plan
resumes at the right phase without duplicate orders; reconciliation mismatch freezes.

Replay: the 48 tick days with the engine in VIRTUAL and in PAPER for one adjustment at a time, plus the PAPER-1
regression (lab off) identical to ₹98,70,807.

## 9. Promotion: virtual → paper → live

| Step | Needs |
|---|---|
| RESEARCH → VIRTUAL | registered hypothesis; passes its ledger gate on bars D and V and ticks T (paired vs no adjustment, tail and drawdown no worse) |
| VIRTUAL → PAPER | 20 forward cycles in VIRTUAL with every decision audited: zero authorization bypasses, zero naked states, decisions match the research rule |
| PAPER → LIVE (1 lot) | held-out H read once and passed; ≥ 40 forward PAPER cycles with the paired difference vs no adjustment > 0 and CVaR 5 % no worse; the account holder's explicit authorization per adjustment and account |
| Demotion | any naked state, any duplicate order, a reconciliation mismatch caused by the engine, or the paired difference < 0 over the last 40 cycles → back to VIRTUAL |

## 10. Evidence: A-852 result

A-852 (`.local/a852/` in the session worktree; ledger rows A-852 / A-852 result). Base `if-w2-sl15` exactly. Six
policies, fixed before the run, same stop budget, all costs, settlement on the official close:

| D+V bars, 109 cycles | net ₹ | mean | paired vs P0 [95 % CI] | worst | CVaR 5 % | max DD | peak max loss | adj/cycle |
|---|---|---|---|---|---|---|---|---|
| P0 no adjustment | +19,558 | +179 | – | −23,356 | −14,841 | 90,373 | 13,547 | 0 |
| P1 hedge only | −106,473 | −977 | −1,156 [−3,293, +1,209] | −14,819 | −13,543 | 156,432 | 21,540 | 0.83 |
| P2 tested-side reduction | −42,724 | −392 | −571 [−2,672, +1,517] | −14,908 | −12,652 | 77,658 | 26,757 | 0.83 |
| P3 roll to condor | −33,192 | −305 | −484 [−1,879, +898] | −13,205 | −12,349 | 102,047 | 22,712 | 0.83 |
| P4 re-centre once | −89,239 | −819 | −998 [−2,876, +880] | −13,691 | −12,271 | 124,455 | 16,339 | 0.73 |
| P5 combined | −73,419 | −674 | −853 [−2,598, +829] | −15,809 | −12,692 | 113,804 | 24,936 | 1.18 |

Ticks (7 cycles, bid/ask): P0 +18,642; P1 +99,585 (two hedges rode trending weeks, +60 K and +42 K: a directional
bet, and the same rule is significantly negative on V); P3 +14,272; P2/P4/P5 negative. **Every policy FAILS the
registered gate. H was not read.**

**What this means for the build:**

1. No adjustment (A1–A10) gets execution code in v1. Each one trims the worst cycle, but it costs expectancy, raises
   the margin needed by 21–98 % and, except P2, deepens drawdown. The base fly has no measurable edge (t 0.18), and
   adjusting it only moves its tail around.
2. Worth building, because it protects capital whatever the alpha: the §2 risk snapshot (greeks with lot multipliers,
   executable liquidation value, max loss, stress grid, margin proxy, liquidity flags), the §4 detections, the entry
   block, and the audit tables, all in VIRTUAL (logged, no trades). Lab defects D-01/D-03 (settlement, missing
   quotes) are already fixed.
3. The LIVE-side firefighting (partial fills, disconnects, reconciliation, idempotent orders) belongs to the execution
   module, which already has BrokerReconciler, ExitGate/ExitAck, KillSwitches, concurrent exits and the live stop
   watch. It matters only when a selling book goes LIVE, which it should not until an entry edge passes.
4. If a selling structure ever passes its own gate, re-run A-852 on it before any adjustment is considered.

## 11. What is built: the VIRTUAL defence monitor (10 Dec 2026)

Code in `lab/src/main/java/com/autotrade/lab/`:

- `Black76`: price, greeks and implied vol (bisection) on the forward, r = 0.
- `DefenceRisk`: one structure's snapshot (§2), with greeks, depth-walked liquidation value, realised/unrealised, remaining
  max loss, stress grid, margin proxy, short distance (%, σ) and liquidity.
- `DefenceMonitor`: runs every minute after the arms. It records snapshots and raises alerts (start/end as
  `DEFENCE_ALERT` / `DEFENCE_CLEAR` lab events): SUDDEN_MOVE and VOL_SHOCK per underlying (each blocks that
  underlying's entries for 30 min), SHORT_TESTED, GAMMA_RISK, PIN_RISK, STALE_QUOTE and ILLIQUID per structure,
  GAP_THROUGH_SHORT at the open, and MARGIN_HIGH (> 80 %, blocks all entries) and REDUCE_ADVISED (> 95 %) for the
  pool.
- Entry block: `LabEngine.defence().enforce(false)` is the default, so a blocked candidate entry still books and a
  `DEFENCE_WOULD_BLOCK` event is written. With enforcing on, the entry goes to the VIRTUAL book (`defence: <why>`).
  No close path asks the monitor, so exits are never blocked.
- Storage: `lab.defence_snapshot` (added to V79, which has never been applied; main keeps V80). Replays write
  `.local/lab/replay-<from>_<to>-defence.csv`.
- Not built (no adjustment passed A-852): §3 adjustments, §5 authorizer, §6 executor, `defence_decision` and
  `defence_order`. Broker disconnects, partial fills and reconciliation stay with the execution module (LIVE only).

Tests: `DefenceMonitorTest` (11). Black-76 parity, IV round trip and greeks checked against finite differences; depth
walk; a short fly is short gamma and vega, long theta, with max loss = wing − credit; every rupee number scales with
the lot size; an unquoted wing → estimated + STALE; quantity beyond level 1 → THIN; one MARGIN_HIGH alert that blocks
and then clears; a sudden move logs the block when not enforcing and moves the entry to VIRTUAL when enforcing;
snapshots every minute and no close; a short is tested 0.5 σ from where it started. Plus `JdbcLabStoreIT` (snapshots
written to the database). 39 lab tests pass.

**48-day lab replay with the monitor recording** (`.local/lab/replay-v1e-defence-mem.log`): every structure is
identical to the run without it (all columns), and all 1,470 other events are identical (ignoring the key order inside
each detail). The monitor wrote 255,631 snapshots on 592 structures, all arms including shadows: 89.6 % OK, 10.3 %
STALE (mostly far wings outside the ±20-strike band, as audit D-03 found), 0.1 % ILLIQUID. Alerts: 606 SHORT_TESTED,
351 GAMMA_RISK, 165 VOL_SHOCK, 151 ILLIQUID, 75 SUDDEN_MOVE, 69 STALE_QUOTE, 40 GAP_THROUGH_SHORT, 14 PIN_RISK.
One candidate entry would have been blocked: `if-w2-sl15` NIFTY on 21 Oct, after a −93-point move against a 15-min σ
of 34. That cycle ended −₹2,415. One cycle is no evidence for turning enforcing on.

Candidate risk seen by the monitor: peak margin proxy ₹11–31 K a cycle. The worst stress is usually the ±3σ corner.
For a fly already in profit it exceeds the max loss from entry, because the loss from the current mark can reach the
full wing (≈ ₹32.5 K on NIFTY). So a fly in profit needs more margin room than its entry max loss suggests.
