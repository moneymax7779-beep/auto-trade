# X0: hold-value labels and the perfect-exit ceiling (5 Dec 2026)

This is the first step of the "intelligent exit gate" research (exit-engine plan section 12.1, layers 1–5). It asks two
questions: how much could a perfect independent exit add to the live set, and where would that money be?

## Data

- **Sessions:** the R0 (baseline) replays of the deployed live set (risk v74, features v15, 8 strategy files) at ₹5 L.
  - 46 own-capture tick days, 28 Sep–4 Dec 2026.
  - No held-out day is among them.
  - Session ids are in `2026-12-05-x0-hold-value/r0-sessions.csv`.
- **Positions:** 209 positions. 202 reconcile exactly with their fills (quantity, and realised to the rupee). The 7 others
  never filled (quantity 0).
- **Quotes:** 14,407 held position-minutes. For each, the newest two-sided quote in the minute up to it (bid > 0, ask > bid)
  comes from md.option_tick. Every minute has one.

## Label

For each minute m that a position is held:

    hold_value(m) = (sell proceeds after m − buy cost after m) − held(m) × best bid at m

A positive value means holding to the strategy's own exit earned more than selling everything at the bid at m. Charges
are left out: a sale happens either way.

**Checks:**
- At the final minute the label is close to zero (median −58, total −1.2 L over 202 positions). That is the difference
  between the minute bid and the real exit fill.
- A spot check against raw ticks matches.

## Results

- **Actual net:** +96.78 L.
- **Perfect-exit ceiling:** **+95.44 L**. That is one exit per position, at the best minute bid, with hindsight. Selling
  beat holding in 40 % of held minutes.
- **The ceiling is concentrated:**
  - The top 10 positions hold 29 % of it, and the top 20 hold 43 %.
  - By day: 1 Oct 8.2 L, 3 Dec 7.1 L, 13 Oct 6.2 L, 5 Nov 5.0 L.

| Split | n | Net | Ceiling | Ceiling per position |
|---|---:|---:|---:|---:|
| Winners | 113 | +122.2 L | 52.3 L | 46 K |
| Losers | 89 | −25.4 L | 43.1 L | 48 K |
| **0DTE** | 50 | +33.4 L | **48.0 L** | **96 K** |
| 1–2 DTE | 58 | +23.3 L | 21.4 L | 37 K |
| 3+ DTE | 94 | +40.1 L | 26.0 L | 28 K |
| Baseline winning days | 150 | +105.9 L | 69.2 L | 46 K |
| Baseline losing days | 52 | −9.1 L | 26.2 L | 50 K |
| H1 | 92 | +68.8 L | 52.4 L | 57 K |
| H2 | 110 | +28.0 L | 43.1 L | 39 K |

**By the strategy's own exit reason:**
- **Big winners' trailing exits:** SWING_HIGH_RECLAIMED 14.6 L on 6 trades, TRAIL_ATR 10.8 L on 7, SWING_LOW_LOST 9.2 L on 7.
  These are the right-tail trades. A1 failed by cutting exactly these too early.
- **Stop-type exits:** STOP 10.3 L, PREMIUM_STOP 6.5 L, BELOW_ENTRY_15 3.6 L, EARLY_FAIL_15 3.3 L. Together that is about
  24 L of "cut the loser sooner".
- **Exits that are already right:** TARGET 0.08 L on 20 trades, PREEMPTED 0.7 L on 16.

**By strategy:** obc 34.1 L, ma-cross 20.3 L, etr 16.5 L (118 K per trade), wbr 15.8 L (132 K per trade).
session-break-retest has 2.1 L on 31 trades.

## The labels as a cheap screen

- A1 give-back (arm at +30 %, give back 40 %), applied to the labels: 57 sales, **−19.5 L**.
- The engine replay of the same rule: 84 sales, **−30.2 L**. The per-day correlation between the two is **0.80**.
- The screen finds the right days and the right sign. It understates the harm by about a third, because it cannot see
  re-entries after a sale or knock-on effects.
- **Rule for X1:** a candidate that does not clearly beat zero on the labels in both halves is dropped. One that passes still
  needs the engine replay.

## What it means

- The hindsight ceiling equals the whole net. It cannot be reached, but it shows where to look:
  - **0DTE positions:** half the ceiling on a quarter of the positions. This supports layer 3 (decay against the expected
    move, expiry clock).
  - **Losers' stop paths:** about 24 L. These are trades that were never going to work and are held to the stop.
- The tail winners hold large ceilings too, but every P&L-path rule that tried to bank them failed (A-478, A-761, A1).
  X1 should treat them as the cost to avoid, not the prize.
- **Caveats:**
  - In-sample: the live set was tuned on these days.
  - Exit at the minute bid assumes enough depth for the size.
  - A minute grid slightly understates the intrabar peaks and troughs.

## Next (X1)

1. Join to each labelled minute what a gate could know at m:
   - the underlying's structure (3- and 5-minute swings, VWAP side);
   - the day type so far (opening range width, the previous day's range);
   - realized against implied vol;
   - theta and delta against the move still needed;
   - time to expiry and to close;
   - spread and depth;
   - book exposure across strategies.
2. Screen each feature alone, in both halves: the mean hold value when the feature says exit.

## Reproduce

Scripts are in `2026-12-05-x0-hold-value/`:
- Replace `__IDS__` in the SQL with the session ids, and run them with `psql` into `pos.csv`, `fills.csv` and `minutes.csv`.
- Then run `labels.py` and `ceiling.py`. The `ceiling.py` script reads `r0-r1-r2-by-day.txt` as `../ee-replays/by-day.txt`.

The minutes query takes about 40 s on the local database. The working copy of the data is in the session scratchpad
(`x0/labels.csv`, `positions.csv`).

---

# X1: can anything a gate knows at the minute reach the ceiling? (5 Dec 2026, night)

## Features

There are 30 features per labelled minute. All are causal: they use only bars ending at or before the minute. The index,
VIX and futures come from md.index_tick / md.future_tick, and the option quote and depth from md.option_tick.

- **Position:** P&L %, drawdown from peak, give-back of the gain, minutes held.
- **Clock:** time of day, minutes to close, days to expiry.
- **Option:** spread, top-5 bid depth against size, buy share, IV change since entry, |delta|, 5-min bid momentum, and
  decay_ratio = θ per 15 min / (|δ| × the index's 1-sd 15-min move).
- **Index structure, in the trade's direction:**
  - 5- and 15-min momentum, progress since entry, pullback from the best since entry (all in 15-min sd);
  - side of futures VWAP.
- **Day type:** range so far, trendness (|move| / range), side of the open, opening-range width to 09:45, the previous day's
  range, VIX change, futures volume surge.
  - The previous day's range is blank on 28 Sep, because 25 Sep is held-out and was not read.
- **Book:** premium held across the session against ₹5 L, and open positions.
  - Same-side share was dropped: it is almost always 1.

## Screen

A rule exits a position at the first minute the condition holds, and its effect is the minus hold value at that minute.
- **Single features:** thresholds at the 10–90 % deciles, both directions.
- **Pass criteria:**
  - positive in both halves;
  - above the 95th percentile of a placebo (the same number of positions, each sold at a random held minute);
  - a neighbouring threshold also positive in both halves.
- **Two-condition rules:** the layer ideas (thesis broken while losing, decay with no progress, structure pullback, book
  large with the day turned, give-back only on range days or after wide previous days). These were **specified after seeing
  the single-feature screen**.

## Results

| Set | Rules | Both halves > 0 | Also > placebo | Also stable |
|---|---:|---:|---:|---:|
| Single feature, all 202 positions | 504 | **0** | 0 | 0 |
| Single feature, 50 0DTE positions | 438 | 3 | 2 | **0** |
| Two-condition, all | 47 | 1 | **0** | n/a |
| Two-condition, 0DTE | 27 | 1 | **0** | n/a |

- **The best 0DTE single rule:** "sell 0DTE after 14:04". +7.0 L, of which H2 is only +0.9 L, on n = 15. Its neighbours (after
  13:41, and after 14:35 on the all-positions set) lose. Two passes in 438 tests is what chance gives.
- **The best two-condition rule:** decay_ratio ≥ 0.3 with idx_mom15 ≤ −0.5. It fires only on 0DTE and gives +1.1 L on 27
  positions (H1 +0.9 L, H2 +0.2 L), against a placebo 95th percentile of 8.3 L. Its neighbour (≥ 0.5) is negative in H1.
- **"Thesis broken while losing"** (index ≥ 0.5–3 sd against the trade since entry and P&L ≤ 0 to −20 %): −3.9 to −5.0 L.
  The losers that look dead still recover enough on average.
- **Structure pullback** (≥ 1–3 sd off the best since entry): −2.9 to −7.7 L.
- **Rank correlation with hold return per minute:**
  - The strongest is opening-range width: wide-opening days hold better, r 0.19 in H1 and 0.35 in H2. Next are time of day
    (−0.19 / −0.12) and progress since entry (−0.13 / −0.11).
  - As exits, every opening-range-width threshold loses 2–7 L. It is a day-type signal for entries and size (as in A-395),
    not an exit signal.

## Verdict

**FAIL.** On these 46 days, nothing a gate can observe at the minute turns the +95 L hindsight ceiling into money in both
halves:
- 1,016 rules were screened, and no survivor is worth an engine replay;
- the label screen understates harm (A1: −19.5 L on the labels against −30.2 L in the replay), so a replay would only lower
  the near-misses.

This joins A-478, A-761..A-769 and the A1 replay: the strategies' own exits are not beaten by an overlay on this data.

**What it means for the exit engine:**
- Keep it as the safety net: P1/P3/P4, harmless on these days.
- No alpha exit layer. A1 stays SHADOW and nothing new is built for it.
- The two day-type observations go to entry and size research: wide-opening days hold better, and 0DTE positions late in
  the day hold worse.

**Limits:**
- In-sample on the days the live set was tuned on.
- A minute grid.
- Exit at the bid with no depth limit.
- Linear decile thresholds only: no model was fitted, since 202 positions cannot support one honestly.
- Effects are in rupees, so big positions dominate.

The scripts (`features.py`, `screen.py`, `combos.py`, `idx.sql`, `fut.sql`, `minutes.sql` with depth) are in
`2026-12-05-x0-hold-value/`.

---

# X2: out-of-sample test on bar days. Registered 6 Dec 2026 00:05 IST, before any bar label was computed

- **Data:** the a743-CTL bar replays of the live strategy files.
  - 434 days, 1 Oct 2024–14 Jul 2026: no tick day and no held-out day among them.
  - 2,694 positions at ₹5 L.
  - Risk v69 rather than v74, and no sweep-reclaim. The strategy files are otherwise byte-identical to the tick R0.
- **Minute price:** the option's 1-min bar close (no bid on bars). Greeks come from Black-Scholes on the index close and
  minutes to expiry (r = 0), with the IV solved from that close.
- **Halves:** by date, the first and second 217 days.
- **Pass:** total > 0, both halves > 0, and above the placebo 95th percentile. These are the same definitions as X1.
- **Registered hypotheses** (from the X1 near-misses and the design; thresholds fixed now):
  - **B1:** sell any 0DTE position still open at 14:04 IST.
  - **B2:** decay_ratio ≥ 0.3 and idx_mom15 ≤ −0.5 sd (all positions).
  - **B3:** A1 give-back, arm at +30 % and give back 40 % (expected to fail: a replication).
  - **B4:** thesis broken: idx_progress ≤ −1 sd and P&L ≤ −10 % (expected to fail per X1).
- After B1–B4, the full X1 single-feature screen is rerun on bars as **exploration**. Any survivor there needs a tick-day
  check before it counts.

## X2 results (6 Dec 2026 00:20)

- **Data:** 2,694 positions reconcile exactly with their fills; 2,693 have bars (141,959 position-minutes).
- **Halves:** 1 Oct 2024–22 Aug 2025 and 25 Aug 2025–14 Jul 2026.

| Registered | n | Total | H1 | H2 | Placebo 95th pct | Verdict |
|---|---:|---:|---:|---:|---:|---|
| B1 sell 0DTE at 14:04 | 140 | +9.06 L | +11.96 L | −2.90 L | 11.98 L | **FAIL** |
| B2 decay ≥ 0.3 and idx_mom15 ≤ −0.5 | 356 | −10.34 L | −12.09 L | +1.75 L | 24.67 L | **FAIL** |
| B3 A1 give-back 30/40 | 417 | −16.47 L | −8.73 L | −7.74 L | 28.83 L | **FAIL** |
| B4 thesis broken (progress ≤ −1 sd and P&L ≤ −10 %) | 820 | −16.27 L | −9.11 L | −7.15 L | 50.04 L | **FAIL** |

**Exploration (single features, deciles, both directions):**
- All 2,693 positions: 452 rules. 6 are positive in both halves, 0 beat the placebo.
- 0DTE positions (657): 438 rules. 5 are positive in both halves, 0 beat the placebo.
- The steady one is "previous day's range ≥ 1.0–1.5 %" (both halves positive at three neighbouring thresholds, below the placebo).
  It triggers at the first minute: it skips trades after wide days. That is A-777's day-selection finding, not an exit.

**Verdict:** no exit overlay adds money out of sample either. The tick-day near-misses were noise. This closes the alpha side
of the exit engine on today's data: 1,016 rules on ticks, and 4 registered plus 890 exploratory rules on 432 bar days.

---

# Fault replays: does the protective layer protect? (6 Dec 2026, 00:15–01:20)

**Why:** P1/P3/P4 never fired on the 46 clean tick days, because nothing failed. So faults were injected into the real days
(replay only, `--autotrade.trading.replay-faults`, class ReplayFaults):
- **SR:** the paper broker rejects every stop order (an RMS refusing SL orders).
- **BO:** our feed is dead for NIFTY, SENSEX and INDIA_VIX from 10:30 and from 13:30, 20 min each. The paper broker (the
  exchange) still sees every tick, so resting stops still trigger and orders fill at real prices.
- **SRBO:** both at once.

**Arms:**
- F0: no engine.
- F1: P1 with v1's unarmed SELL, P3 and P4 acting.
- F2: P1 GUARD (new: the engine becomes the stop at the position's own trigger), P3 and P4 acting.
- F3: P1 GUARD and P4 acting, P3 recording only.

The live set as in R0, at ₹5 L. That is 46 days × 10 combinations = 460 replays, and all finished.

| Arm | Net, 46 days | Against the same fault with no engine | Engine sales |
|---|---:|---:|---:|
| Clean, stops working (R0) | +96.78 L | | 0 |
| Clean + F3 | +96.78 L | **0 on all 46 days** | 0 |
| SR, F0 | +96.38 L | | |
| SR, F1 (P1 SELL) | +1.80 L | **−94.58 L** | 328 |
| SR, F2 (P1 GUARD) | +96.10 L | −0.28 L | 6 |
| SRBO, F0 | +96.69 L | | |
| SRBO, F1 | +3.09 L | −93.60 L | 322 |
| SRBO, F2 (P3 acting) | +70.13 L | **−26.56 L** | 92 (84 by P3) |
| SRBO, F3 (P3 recording only) | +96.83 L | +0.13 L | 8 |
| BO, F0 / F2 (stops working) | +96.44 L | 0: the engine rightly does nothing | 0 |

## Findings

1. **v1's P1 unarmed SELL is dangerous.** It sells every naked position 75 s after entry; the strategy re-enters after the
   cooldown and is sold again. It must never go ACT. Fixed: v2 uses GUARD.
2. **GUARD does what the missing broker stop would have done.** SR + GUARD comes within 0.7 L of the clean days with real
   stops. It is the right production behaviour for a rejected or missing stop.
3. **P3 blind-selling costs money.** Each blind sale is a sale at a random time, and random-time exits lose (X1's placebo).
   On these days nothing crashed while blind, so holding was better. P3 stays an alert until a real tail case shows otherwise.
4. **Rejected stops barely mattered on these days** (−0.40 L). The strategies' own exits do almost all the protecting. Here
   the engine is insurance against a tail these 46 days do not contain.
5. **Sizing, not exits:** one planned wbr stop-out was ₹1.58 L, 31.6 % of capital (3 Dec). No exit rule fixes a stop that
   large. That is the size lever (A-743).

## Code changes behind it (feature/exit-engine, uncommitted)

- `PaperBroker.rejectStopOrders`.
- `OrderManager.stopWorking` and `stopTrigger`: the trigger protect() uses, including pyramid protection.
- `ManagedPosition.straddleLeg`.
- `ReplayFaults`, with TradingSession and SessionRunner wiring.
- ReplayExitEngine judges the replay's stop as a broker stop. It skips straddle legs, whose exit closes both legs.
- `Rules` P1 `unarmed_action` SELL|GUARD:
  - GUARD is evaluated first, holds 0 s, and acts from the first look.
  - Unknown rule parameters are refused.
- `config/exit-engine/exit-engine.v2.yaml` (all SHADOW, P1 GUARD) is now the default config.

**Independent code review:** 7 findings, all fixed before the batch that counts. The 70 replays from the pre-fix image were
discarded.

# X3: the trader's whole read: greeks, levels, OI, relative strength, day type, partial booking, one model
Registered 6 Dec 2026 06:20 IST, before any X3 feature or result was computed. User 6 Dec: "understand the type of the
day, move previously happened, levels, gamma, theta, vega, OI strength, overall, relative strength, book partial profit,
try everything".

**What X1/X2 already covered** (no retest): P&L, drawdown, give-back, time held, time of day, DTE, option momentum, index
momentum/progress/pull-back in σ15, decay ratio (θ vs Δ·σ15), range so far, trendness, side of the open, 30-min OR width,
previous-day range, IV change, |Δ|, VIX change, VWAP side, futures volume surge, book size.

**New in X3:** Γ and vega (Black–Scholes from the bar), prior-day levels (PDH/PDL/PDC, round numbers), the option chain's
OI near ATM (own-type vs opposite-type change, the biggest-OI strikes as walls), relative strength (sister index, BANKNIFTY,
constituent breadth), day type and prior move (gap, previous-day return, range so far against the 10-day average daily
range), partial booking, and one multivariate model over everything.

**Data and tests:** X2's sample: a743-CTL bar replays, 432 days, 2,693 positions, minute labels = sell at the bar close vs
hold. The same pass bar as X2: total > 0, both date halves > 0, and above the placebo's 95th percentile (random-minute exits
on the same number of positions). Thresholds below are fixed now, from trading logic, and are not tuned.

| Id | Family | Rule (first minute it holds; "book half" = sell 50 % of the held quantity) |
|---|---|---|
| C1 | Greeks | Exit when even a favourable 1σ15 move does not pay 15 minutes of decay: \|Δ\|·σ15 + ½Γσ15² < \|θ\|·15/375 |
| C2 | Levels | Book half when P&L ≥ +20 % and the index is within 0.25σ15 of the next prior-day level or round number ahead (PDH, PDL, PDC; NIFTY 100s, SENSEX 500s) |
| C3 | OI | Exit when, over the last 15 min, ATM±5 OI of the position's own type rose > 2 % and the opposite type's fell (writers against the position, support covering) |
| C4 | Relative strength | Exit when the sister index (NIFTY↔SENSEX) moved ≥ 1σ15 against the position over 15 min while the own index made < 0.5σ15 for it |
| C4b | Breadth | Exit when constituent breadth is against the position (calls: < 30 % of constituents above their open; puts: > 70 %) |
| C5 | Day type / prior move | Book half when P&L ≥ +20 % and the day's range so far ≥ 1.0 × the 10-day average daily range (move exhausted) |
| C6 | Partial booking | Book half at +50 %; the rest exits at cost (breakeven) or by the strategy, whichever comes first. Must also raise daily mean/sd in both halves |
| C7 | Model | Gradient boosting (sklearn HistGradientBoosting) on every X2 + X3 feature, target = hold value / held premium (clipped ±3). Walk-forward by quarter: train on all earlier quarters (≥ 3), test the next. Exit at the first minute the prediction < −τ; τ is chosen inside the training quarters only. Must also be > 0 in ≥ 60 % of test quarters |

Exploratory grids (partial-booking levels and fractions, every new feature's deciles) are reported as exploratory only.
Anything that passes on bars must then also be > 0 on the 46 tick days with bid labels (X0) before it becomes an engine
rule, and then only as SHADOW. Held-out sessions stay unread.

## X3 results (6 Dec 2026, 06:30–07:20 IST)

**Registered, bars (432 days, 2,693 positions, baseline net +45.97 L): all FAIL.**

| Id | Fires | Total | H1 | H2 | Placebo 95th | Verdict |
|---|---:|---:|---:|---:|---:|---|
| C1 Δ+Γ move < 15-min decay | 76 | +2.18 L | −0.14 L | +2.32 L | +7.53 L | FAIL |
| C2 book half +20 % at a level ahead | 347 | −25.29 L | −10.37 L | −14.92 L | +11.87 L | FAIL |
| C3 own OI up, opposite OI down | 1,815 | −33.87 L | −27.49 L | −6.38 L | +92.16 L | FAIL |
| C4 sister index 1σ against | 1,542 | −34.11 L | −19.16 L | −14.95 L | +80.83 L | FAIL |
| C4b breadth against | 239 | −5.45 L | −2.14 L | −3.32 L | +17.71 L | FAIL |
| C5 book half +20 % after 1× ADR | 284 | −10.55 L | −5.24 L | −5.32 L | +10.07 L | FAIL |
| C6 book half +50 %, rest breakeven | 333 | −21.97 L | −13.39 L | −8.59 L | +11.59 L | FAIL (daily mean/sd lower in both halves) |
| C7 walk-forward model | 87 | −14.51 L | +5.65 L | −20.16 L | +8.99 L | FAIL (2 of 5 test quarters > 0) |

C1 note: the registered decay unit is θ per day over 375 trading minutes. In calendar-consistent units (θ per real minute,
as the calendar T implies), even a 1σ move always covers 15 minutes of decay on these positions: C1cal never fires.

**Exploratory (not registered), bars:**
- 612 decile rules on the 34 new features: 14 positive in both halves, 0 above the placebo.
- Partial booking at +10…+150 %, ⅓ or ½, with the rest held by the strategy or at breakeven: all 28 variants lose,
  −4.4 L to −45.5 L.
- Partial booking only when the day or structure argues against more run (12 conditions: quiet or exhausted range,
  choppy hour, range day, breadth, level or OI wall ahead, sister lagging, quiet previous days, late 0DTE, IV crush) ×
  +20/30/50 %: 32 testable, 0 pass. Nearest: half at +30 % on a quiet day (range ≤ 0.5 ADR), +1.94 L on 52 fires, both
  halves > 0, below the placebo's +3.11 L.
- Model on 0DTE only: −1.42 L, 2 of 5 quarters.

**Ticks (46 days, bid labels), partial booking:** every one of 24 variants loses −4.2 L to −38.3 L.

**Why booking loses:**

| Sample | Touched +20 % → earned after | Touched +50 % → earned after | Touched +100 % → earned after |
|---|---|---|---|
| Ticks (net +96.8 L) | 111 positions, +60.4 L | 55 positions, +35.8 L | 24 positions, +18.9 L |
| Bars (net +46.0 L) | 835 positions, +64.7 L | 333 positions, +42.3 L | 120 positions, +23.7 L |

Booking half at +50 % gives up half of the +35.8 L these positions made afterwards. These are trend-following option
buyers: the money is the runners, and the strategies' stops already cap the losers.

**Verdict X3:** day type, prior move, levels, Γ/θ/vega, chain OI, relative strength, breadth, partial booking, and one
model over all of them: none times an exit better than the strategies. The count over X1–X3 is about 2,600 rules plus a
walk-forward model, on 46 tick days and 432 out-of-sample bar days, with 0 survivors. Nothing goes into the engine: no
SHADOW rule is worth its noise. The levers with evidence behind them are size (A-743, Kelly ≈ 0.19× today's size) and
entries after quiet vs wide days (A-777). Scripts and outputs: `2026-12-05-x0-hold-value/x3/`.
