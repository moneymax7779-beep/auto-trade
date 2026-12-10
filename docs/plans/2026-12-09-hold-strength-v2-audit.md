# Hold Strength Engine v2: audit and proposed architecture (9 Dec 2026)

Input: the pasted assignment "Build and Validate Hold Strength Engine v2" (9 Dec). It asks for an audit and architecture
first, and implementation only after the critical issues are explained. This is that first step. Nothing was built,
registered, replayed, merged or deployed. PAPER-1's freeze is untouched.

## 0. The code under review was not supplied

The assignment says "review the supplied Hold Strength Score, four-stream scoring model, projected OI-wall premium
calculation and partial-booking logic". None of these was attached. A search of the repository, its worktrees,
`~/Downloads` and `~/Desktop` for "hold strength", "four-stream", "projected premium" and "partial booking" in Python files
finds nothing. **A line-by-line audit of that Python is not possible until it is pasted.** Section 2 is the checklist it
will be audited against. Everything else here audits the *idea* against what this repository has already measured.

## 1. Critical issues (read these before anything is built)

### C1. This has already been tested, and it failed

A Hold Strength score answers one question: *hold or sell this position now?* That is an exit gate. Exit gates built from
these same inputs were tested between 3 and 6 Dec, on our own data, with bid-side fills:

| Study | What was tested | Data | Result |
|---|---|---|---|
| X1 (5 Dec) | 30 causal features (index structure, decay ratio, day type, VIX, futures, depth, book) → 1,016 rules | 46 tick days | 0 stable survivors |
| X2 (6 Dec) | B1–B4 registered + 890 exploratory exit rules | 432 out-of-sample bar days, 2,693 positions | all FAIL, 0 pass |
| X3 C1 | Greeks: exit when Δσ + ½Γσ² < θ·15 min | 432 bar days | FAIL (and, in calendar-consistent θ units, never fires) |
| X3 C2–C5 | Levels, chain OI, sister index, breadth, exhausted range | 432 bar days | FAIL |
| X3 C6 + grid | Partial booking: +10…+150 %, ⅓ or ½, rest held or at breakeven | bars: 28 variants; ticks: 24 variants | every variant loses: bars −4.4 L to −45.5 L, ticks −4.2 L to −38.3 L |
| X3 | Partial booking only when day or structure argues against more run (incl. "OI wall ahead", IV crush, late 0DTE) | 32 testable variants | 0 pass |
| X3 C7 | Walk-forward gradient boosting on all 66 features | 5 test quarters | −14.5 L, 2 of 5 quarters > 0 |
| A-767 | OI-wall + futures-volume-climax exit | 34 tick days | −10.8 L (it sold the 13 Oct runners where the wall broke) |
| A-769 | 215 OI-wall touches | 45 tick days | walls **break 61 %**, hold 39 %; no feature at the touch separates them in both halves |
| A-764/A-765 | Pasted scale-out / breakeven / trail; 3-layer EMA/swing exit | 34 tick days | −40 L, −55 L |

Across X1–X3 that is about 2,600 rules plus a walk-forward model, with no survivors. Sources:
`docs/studies/2026-12-05-x0-hold-value-labels.md` (X0–X3) and `docs/studies/2026-12-03-exit-research-honest.md`.

**Why booking and strength exits lose here.** Our strategies buy options to follow a trend. The money is in the runners;
the strategy stops already cap the losers.

| Sample | Touched +20 % → earned after | Touched +50 % → earned after | Touched +100 % → earned after |
|---|---|---|---|
| Ticks (net +96.8 L) | 111 positions, +60.4 L | 55 positions, +35.8 L | 24 positions, +18.9 L |
| Bars (net +46.0 L) | 835 positions, +64.7 L | 333 positions, +42.3 L | 120 positions, +23.7 L |

Booking half at +50 % gives back half of the +35.8 L those positions earned afterwards. A score that says "deteriorating"
fires mostly on noise inside runners, because 0DTE gamma makes the premium path noisy.

**What this means for v2.** Building the module is not the hard part. The question is whether a five-pillar score adds
information that 2,600 rules over the same pillars did not. The X3 verdict says: do not retest exit timing from these
features without a **new data source**, for example sub-second order flow. Hold Strength v2, as specified, adds no new
source. It adds a new combination (weighted pillars), and C7's model already combined all of them and failed walk-forward.

### C2. A higher win rate is the trap here

The assignment says this itself, and it is the main effect we measured: partial booking and strength exits raise the hit
rate and lower net P&L for a convex buyer. Any results table must lead with net ₹, mean/sd by day and worst day, and must
compare against a **placebo**: the same number of exits at random minutes in the same positions. The nearest X3 near-miss
(+1.94 L) was below its placebo (+3.11 L).

### C3. The shadow infrastructure already exists. Do not build a second one

`feature/exit-engine` (uncommitted parts included) already has:
- an independent exit engine outside strategy code, which never moves strategy stops and never touches `manual` positions;
- the V69 decision table: `inputs` json, reason, a comparison with the held exit, SHADOW/ACT per rule;
- `ExitEngineScorer`, which scores SHADOW decisions against the position's own exit;
- auto-demotion of losing alpha rules, a DB circuit breaker, the admin page, Telegram, a replay hook and fault replays;
- P1 stop-failed (GUARD), P3 blind and P4 catastrophe. P1 GUARD and P4 own the protection.

Section 5 of the assignment asks for exactly this. A separate Hold Strength engine with its own decision store and its own
promotion path would duplicate it, and it could race P1/P4 on the same position. If any part of v2 survives research, it
enters as one more alpha rule (say **A2 hold-strength**) in that engine, SHADOW, under the existing scorer and breaker.
That needs no new interface. It also means A2 can never fire on a position P1/P4 is handling, because the engine
already orders its rules.

### C4. The sample is too small for the requested splits

- Own-capture tick days with bid/ask: **48 sessions** for NIFTY and SENSEX (28 Sep – 8 Dec, `md.load_manifest`). Four of
  them are held out (22–25 Sep are separate and read once per hypothesis).
- The X0 label set has **202 positions** (14,407 minute labels) on the live set.
- The assignment asks for 2 indices × expiry/non-expiry × trend/chop × high/low IV × AM/PM × CE/PE × premium bands × 5
  arms. That is more than 300 cells over about 200 positions, so most cells hold 0–3 trades. Splits that fine can only
  be **descriptive**. A pass/fail may use at most one split, chosen before computing (expiry vs non-expiry is the one
  with a structural reason).
- Walk-forward on 48 tick days gives about 4 folds of 10 days. That is enough to reject a rule, not to approve one. The
  432 bar days give real walk-forward but have no bid/ask, so spreads must be modelled there (A-805: ticks and bars
  disagreed on OTM, so a rule must pass on both).

### C5. The OI-wall premium projection answers the wrong question

A projection of "premium if spot reaches the wall" is conditional on reaching the wall. The decision needs:
1. the probability of reaching the wall before the stop or the time limit;
2. what happens there: A-769 says walls break 61 % of the time and no feature at the touch tells which;
3. the executable bid at that moment, not the theoretical mid.

Booking at a projected wall premium therefore sells the 61 % of touches that break, and those are the runners (A-767 did
exactly this on 13 Oct). The pricing itself can be done properly (section 3), but it is a tool, not an edge.

### C6. NIFTY and SENSEX are not independent samples

They move together. The same day usually gives both a NIFTY and a SENSEX position with the same outcome. Test them
separately as asked, but count evidence by **day**, not by position: the bootstrap and the halves are by session.

## 2. Checklist for the supplied Python, once it is pasted

Every item is a known failure in this kind of score. Our own C1 rule had the theta-unit bug in row 3.

| # | Area | What to check |
|---|---|---|
| 1 | CE/PE direction | Δ sign (CE > 0, PE < 0); "spot up = strength" must flip for PE; the futures-volume side must be signed by position direction, not by the option type's name |
| 2 | OI interpretation | Price × OI quadrant (long build-up / short build-up / short covering / long unwinding), not OI change alone. Call-OI rise above spot = resistance only while price is not rising through it. Strike-level ΔOI vs chain total. OI updates are slow (exchange snapshots); stamp the OI time separately from the LTP time |
| 3 | Greeks units | θ per year vs per calendar day vs per trading minute; vega per 1 vol point vs per 1.00; Γ per point vs per 1 %; T in calendar years including the expiry day's remaining minutes (0DTE T → 0: Γ and θ blow up; floor T and say so) |
| 4 | Pricing model | Black-76 on the futures or synthetic forward, not Black-Scholes on spot with a guessed rate; IV solved from the mid, with a fallback when the solve fails (deep ITM, crossed or one-sided book) |
| 5 | Missing data | No full points for a missing pillar. Each pillar carries a confidence in [0,1]; the score is renormalised over the present pillars and the decision is "INSUFFICIENT" below a floor |
| 6 | Stale data | Per-input age at decision time (quote, futures, index, OI); one-sided or crossed books are not valid; a quiet contract on a live feed differs from a dead feed (P3 already does this) |
| 7 | Position state | Lots and quantity after partial fills; average price after adds; R measured from the **original** stop, not the moved one; a second partial book on the same rung after a restart |
| 8 | Duplicate actions | Idempotency key per (position, rule, rung). Hysteresis: the score must stay across the threshold for N snapshots. Cooldown after an action |
| 9 | Execution conflicts | No action while the strategy's exit, P1/P4 or a person's exit is working; never cancel the protective stop; quantity booked must be ≤ the free quantity |
| 10 | Documented but not implemented | Each rule in the spec text mapped to a line of code or marked missing |
| 11 | Index specifics | Different weekly expiry days for NIFTY and SENSEX; different lot sizes and tick sizes; SENSEX is BSE (different liquidity, wider spreads in OTM); CAS 2.0 close from 7 Dec (index to 15:30, expiring contracts stop 15:30) |

## 3. Corrected maths (summary; full spec goes with the module)

**Direction.** d = +1 for a long CE, −1 for a long PE. Every directional input x enters as d·x, so one formula serves both.

**Premium projection to a level S\*** (wall or target) at horizon τ:
- Full reprice: V\* = Black76(F\*, K, T − τ, σ\*), with F\* = S\*·e^{(r−q)(T−τ)} (or the observed futures basis carried
  forward), not a Taylor series. Δ/Γ/vega/θ are reported for explanation only. At 0DTE a ±1 % move is outside Taylor's
  range.
- σ\* scenarios: **conservative** = sticky-strike IV − 1 vol-day of the observed decay rate (IV crush toward expiry and
  after the move), **base** = sticky-moneyness (IV follows the smile as spot moves), **optimistic** = sticky-strike IV
  unchanged. Use the observed smile from the chain, not one flat IV.
- τ: time to reach S\* from the realised speed of the last 15–30 minutes, with a 5th-percentile (slow) case. A slow
  arrival changes the conservative premium most on 0DTE.
- **Executable exit** = projected mid − ½·spread\* − impact(q), with spread\* the contract's own observed spread for that
  premium band and time of day (A-805 calibration), impact from the top-5 depth for quantity q, and freeze-quantity
  slicing. The report always shows theoretical V\* and executable bid side by side; decisions use only the executable value.
- Expected value of booking at the wall = P(reach)·[P(break)·E(after | break) + P(hold)·E(after | hold)] − cost. With
  A-769's 61/39 split and no separator, this is negative for runners. The model has to show that, not hide it.

**Score.** Five pillars, each a signed, standardised value z_i ∈ [−3, 3] with confidence c_i ∈ [0,1]:
1. Greeks/premium: premium change vs the Δ/Γ-implied change (positive residual = the market is paying more than delta
   explains), θ burn per minute vs expected favourable move.
2. Chain OI: quadrant flow at ATM ± 3 strikes signed by d; distance to the nearest opposing wall in units of 15-min σ.
3. Futures: signed volume imbalance (tick rule) and futures OI quadrant, signed by d.
4. Spot structure: d × (distance from VWAP, higher-high/lower-low state, range expansion vs ADR).
5. IV/θ/expiry: IV change vs the smile, minutes to expiry, decay ratio.

S = Σ w_i c_i z_i / Σ w_i c_i, with "INSUFFICIENT" when Σ w_i c_i < floor.

**Weights.** No hand weights. They are fitted on **training folds only** against the X0 hold-value label (bid in 15/30
minutes minus bid now, net of exit cost), with ridge or logistic shrinkage, and compared with equal weights. If equal
weights do as well, equal weights are used: fewer parameters, less overfitting.

## 4. Proposed architecture (only if you decide to proceed)

```
md.option_tick / future_tick / index_tick  (own DB, read-only)
        │  as-of join, 1 s grid, per-input age kept
        ▼
 snapshot adapter ──► pricer (Black-76, IV solve, smile, executable bid)
        │                        │
        ▼                        ▼
 five pillar features + confidence ──► score S, decision {HOLD, REDUCE, EXIT, INSUFFICIENT}
        │
        ▼
 label screen on X0 positions (hold value, bid-side fills, cost model)  ← screen first, no replays
        │  passes registered criteria?
        ├── no  → record FAIL in ledger, stop. No Java, no shadow.
        └── yes → engine replay with A2 in exit-engine (SHADOW) on tick days, then bars
                    └── promotion criteria (section 6) → still SHADOW until the user's word
```

- **Where:** a Python research package `research/holdstrength/` (pricer, adapter, pillars, score, fills, arms) with
  pytest and Hypothesis property tests: put-call parity, Γ ≥ 0, CE/PE mirror symmetry of the score, monotone in
  d·spot, a missing pillar never raises the score, idempotent decisions. The study doc and outputs go next to X0–X3.
- **Arms** (as asked): A original exits; B A + Hold Strength; C fixed partial booking (C6 of X3, re-run as the
  reference); D dynamic booking (booking size by S); E no extra management (= A, unless "no management" means no
  strategy exits either, in which case E = hold to the strategy's time stop only).
- **Costs:** bid-side fills, the A-805 spread model, STT/charges per contract note, 250–750 ms latency (quote at
  decision + latency), partial fills from top-5 depth.
- **Shadow dashboard:** no new schema. Exit-engine V69 rows with `rule = 'A2'` and `inputs` = pillar values,
  confidences, quote ages, V\* (3 scenarios) and the executable bid. One extra view for "what if acted" vs the held exit
  comes from the existing scorer.
- **What it never does:** place orders, move or cancel stops, touch `manual` / `chart-line` / `desk` positions, act while
  P1/P4 or a person's exit is working. Section 5 of the assignment is met by living inside the exit engine's rule order.

## 5. Failure modes to test explicitly

Stale or one-sided quotes at the decision; IV solve failure near expiry; feed blackout (fault replays exist); a restart
between a partial book and its record; a partial book on a position the strategy exits in the same second; 0DTE after
15:00 (T → 0); SENSEX OTM with no bid; a gap through the wall (no fill at the projected premium); CAS 2.0 close
window; two indices firing on one correlated move (count by day).

## 6. Promotion criteria (registered before computing; all must hold)

1. Net ₹ > 0 vs arm A in **both halves** of the tick days and in ≥ 60 % of bar walk-forward quarters.
2. Beats the same-count random-exit placebo (p < 0.05 by day bootstrap).
3. Daily mean/sd up and worst day no worse, in both halves.
4. Tick and bar results agree in sign.
5. ≥ 30 fires per half, and no single day > 40 % of the gain (13 Oct has decided several past "passes").
6. Fault replays: no worse than baseline under stop-reject and feed blackout.
7. Then ≥ 10 clean SHADOW live sessions, scored by `ExitEngineScorer`, before the user decides anything. Nothing goes
   to ACT during the PAPER-1 freeze (to ~19 Jan).

## 7. Recommendation

1. Paste the supplied Hold Strength Python. I audit it line by line against section 2. That is the deliverable that
   needs no new data and cannot be wasted.
2. Then, if you still want the research: one registered screen (ledger A-845) of the five-pillar score on the existing
   X0 labels, ticks and bars, against a placebo. This runs from stored minute paths in under an hour, with no engine
   replays. The prior from X1–X3 is that it fails. If it fails, the ledger records it and nothing is built in Java.
3. The levers with evidence behind them are still size (A-743: Kelly ≈ 0.19× today's size) and entries after quiet vs
   wide days (A-777), not exits.

## 8. A-845 result (9 Dec 2026, run on the user's word): FAIL, closed

Registered in the ledger before computing. Screen on stored labels, no replays: ticks = X0 (202 live-set positions,
46 tick days, bid-side hold value, 1-minute latency, depth cost), bars = X2+X3 (2,693 positions, 432 days, walk-forward
by quarter). Script and outputs: `.local/a845/` (`screen.py`, `result.txt`, `diag.py`, `diag.txt`).

| Arm | Ticks net vs strategy exits | Ticks H1 / H2 | Bars walk-forward | Verdict |
|---|---|---|---|---|
| B1 full exit when S_z ≤ −1 twice (primary) | **−49.1 L** (n 132, hit 47 %, PF 0.28) | −25.9 / −23.2 | −4.6 L, 2/5 quarters, hit 64 % / PF 0.95 | FAIL |
| B2 half exit at the same point | −24.6 L | −13.0 / −11.6 | −2.5 L, 2/5 | FAIL |
| C half at +50 % (fixed) | −16.8 L (n 53) | −12.0 / −4.8 | −7.5 L, 1/5 | FAIL |
| D half at +50 % only if S_z ≤ 0 | −2.5 L (n 4) | −2.5 / 0 | +0.2 L (n 15; one day = 334 % of it), 3/5 | FAIL |
| W ridge-weighted pillars | H2 test −7.7 L | — | +9.4 L (H1 +16.2, H2 −6.7), 2/5 | FAIL |

- **Missed upside dominates:** B1 on ticks saved 19.2 L of losses and gave up 68.3 L of later gains.
- **Win rate misleads:** on bars B1 is "right" 64 % of the time and still loses money (PF 0.95). C raises daily
  mean/sd on ticks while losing 16.8 L.
- **Lower drawdown is just less exposure:** B1 cuts the tick max drawdown from −4.69 L to −1.76 L and the worst day
  from −2.16 L to −1.33 L by being out of the market, at a cost of half the net. Size does that more cheaply (A-743).
- **Splits:** every descriptive split of B1 on ticks is negative: NIFTY and SENSEX, 0DTE and not, AM and PM, CE and PE,
  every premium band, high and low IV, trend and chop.
- **The score has no ranking power:** mean hold value per rupee of premium by score quintile (weakest → strongest) is
  +0.20 / +0.21 / +0.22 / +0.13 / +0.18 in H1 and +0.15 / +0.26 / +0.29 / +0.30 / +0.21 in H2. Holding beats selling
  at every score level.

Limits stated plainly: on ticks the chain-OI pillar was absent (confidence 0), because the X0 tick labels carry no chain
snapshot. On bars it was present, and bars fail the same way. Hold value on bars uses the bar close (no spread), which
flatters the exits, and they still fail.

Decision: no Python module, no exit-engine A2 rule, no shadow dashboard. The deliverables in section 7 of the assignment
that depended on a pass (module, tests, adapter, replay integration, promotion) are not built, by the registered rule.
