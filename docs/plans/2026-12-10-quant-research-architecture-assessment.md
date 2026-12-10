# Quantitative research and architecture assessment: options selling, futures, and three engines

**Date:** Thu 10 Dec 2026.
**Asked for by:** the account holder ("MASTER DIRECTIVE", 10 Dec), first deliverable.
**Status:** assessment only. No code was changed for it; no production system was touched.
**What I read:**
- the selling research record (`docs/plans/2026-12-10-options-selling-architecture-and-research.md`);
- the Phase 0 capability audit, the Phase 3 lab design, the quant audit and the defence-engine design;
- `docs/EXPERIMENT-LEDGER.md`;
- the lab source (worktree `auto-trade-lab`, branch `feature/paper-lab`) and `config/lab/lab.v2.yaml`;
- the Flyway history of both databases, the running containers, the installed nightly sync, and the capture tables `md.*` / `ref.*`.

**Market hours:** the checks below ran between 13:00 and 13:30 IST. I read only our own database, with small catalog queries and one minute of one session; zt-tiger-v2 was not touched. One catalog query on `hist.candle` ran too long; I stopped it and cancelled it on the server after about 2 minutes.

---

## 0. Executive summary

1. **Nothing in options selling or futures has an edge we can demonstrate, and most of what we tested could never have shown one.** The best selling structure, the weekly iron fly, earns about ₹536 per cycle against a standard deviation of about ₹9,741 (151 cycles). That is a signal-to-noise ratio of 0.055 per cycle. To reach t = 1.65 it would need about (1.65 / 0.055)² ≈ 900 cycles, roughly nine years of NIFTY plus SENSEX weeklies. Our promotion gate (t ≥ 1.65 at ≥ 40 cycles) can only be passed by a strategy with μ/σ ≥ 0.26 per cycle, about five times better than anything we have seen. **The binding problem is research design, not strategy count.**
2. **We measured the wrong quantity.** Every selling test so far scored the *unhedged* P&L of a structure. That P&L is dominated by where the index ended up. The quantity that should pay a seller, the volatility risk premium (implied minus subsequently realised variance), was never measured directly. A delta-hedged measurement isolates it and turns every trading day into an observation, not every week. That is the single highest-value research change.
3. **The methodology changed over time, and every correction lowered the results**:
   - stale prints;
   - settlement proxies;
   - wide strikes missing from the bars;
   - cost-model versions.

   About 430 selling variants were tried on overlapping data. Any future selling claim must be judged against that trial count.
4. **What works is the infrastructure:**
   - the own capture (5-level depth, IV, greeks, futures depth, VIX, constituents);
   - the lab, with exchange-settlement expiry, bid/ask fills, stale-quote rules, the §1a pool limits and the virtual defence monitor;
   - the registered ledger, which caught our own mistakes;
   - isolation from the buying engine (48/48 replays identical).

   Keep all of it.
5. **Recommended next work (needs your approval):**
   1. **Housekeeping (P0):** commit what runs nightly, merge main into the lab branch, regression.
   2. **A research harness with power analysis.** Every test gets one shared harness (the same settlement, cost, fill and missing-strike rules) and a power calculation done before it is registered.
   3. **A daily volatility-risk-premium panel** from the exchange bhavcopy (years of history, every expiry), plus a volatility forecaster that is also the first honest regime engine.
   4. **A study of the new CAS 2.0 expiry settlement,** the one structurally new effect in the market, with data we already capture.
   5. **A small auto-trade-owned 1-minute collector** for the next expiry and far strikes. zt-tiger-v2's capture must not be changed.
   6. **Run the opportunity selector and unified risk view in shadow only** (a decision log). Today the selector would correctly choose NO TRADE for engines 2 and 3.
6. **Stop:**
   - parameter searches on fixed-offset flies, condors and spreads;
   - an adjustment engine;
   - intraday futures rule variants (EMA, VWAP, ORB, momentum);
   - multi-day futures trend;
   - rules taken from courses or pasted specs without a priced-risk mechanism;
   - the in-JVM "live tee" path for the lab.

---

## 1. Discrepancy report: documents vs code, databases and deployments

| # | Document says | Actual (checked 10 Dec, 13:00–13:30 IST) | Severity |
|---|---|---|---|
| 1 | "Lab forward record running nightly since 10 Dec" | One **hand-run** on 10 Dec 11:53 for session 9 Dec (`lab/logs/first-2026-12-09.log`). `lab.run` id 1: LIVE, `lab.v2.yaml`, first = last session 2026-12-09. The first **scheduled** run is tonight. Not yet proven under launchd. | Medium |
| 2 | Image `lab-4b7b01bc` = "d389cffd + lab.v2 + lab-forward" | True, but those changes are **uncommitted**: `SessionRunner.java`, `Lab.java`, `JdbcLabStore.java`, `LabEngineTest.java`, the design doc, and `config/lab/lab.v2.yaml` (untracked). A nightly job runs code that exists only in one working tree. | **High** (lost if the worktree is lost) |
| 3 | `feature/paper-lab` pushed at d389cffd | True. It is **3 commits behind main**: 71df67cb, e3678fe9 (V76–V78 path) and 2b2ec019. Not merged. V79 exists only on the lab branch. | Medium (merge + regression needed) |
| 4 | V79 applied only to `autotrade_lab` | True: `autotrade_lab` is at 79. The Mac trading DB `autotrade` is at Flyway **70** (V75 was hand-applied as DDL, per earlier notes). Main is at V78. GCP is at 78 per the 9 Dec deploy notes (**not re-verified today**). | Info |
| 5 | Nightly sync in git (`bin/sync/daily-sync.sh`) | The installed `~/.autotrade-sync/daily-sync.sh` differs from main's copy by **232 lines**: the lab-forward block, the A-848 Docker change and the FSP fetch are not in git. | Medium |
| 6 | §1a: "Selling: lots = floor(₹25 K ÷ max loss)" | **Not implemented.** Every arm trades a fixed `lots` from the config (1). The pool *refuses* an entry whose max loss exceeds ₹25 K. That is safe at 1 lot, but the sizing formula does not exist. | Low today, must be built before any size > 1 |
| 7 | §1a: "10 % drawdown → half size" | Implemented as **no new entry**, because one lot cannot be halved (`PoolGuard.refuse`, stated in the code). More conservative than the document. | Info (document it) |
| 8 | §1a margin caps ₹7.5 L sell / ₹5 L futures | Margin is a **proxy**: options 1.5 × max loss (about ₹18–28 K a fly), futures 12 % of notional. Audit D-09 estimates real SPAN + exposure for a short ATM fly at about ₹55 K–1 L a lot (not broker-verified). **The selling margin cap is understated by about 2–4×**, so it would not bind when it should. No broker margin call exists. | **High before any PAPER account** |
| 9 | §1a 50 % pool margin cap | Not a separate check; it is implied by ₹7.5 L + ₹5 L = ₹12.5 L. | Info |
| 10 | Quant audit fixes "D-01, D-03, D-05, D-06, D-12" | Confirmed in code. **Still open**, verified in source today: D-11 (the SPRT never acts at this effect size; the CUSUM in audit §8 is not built), D-13 (basis signal includes carry decay; Monday short bias), D-15 (FII OI takes the two latest rows with no staleness check), D-16 (OI wall not freshness-checked, often at the band edge). Open per the register (not re-read): D-04 (the fly stop is nearly inert), D-08 (bars), D-09 (margin), D-10 (top of book only, no size check), D-14, D-17, D-18. | Medium |
| 11 | DefenceMonitor "never blocks an exit" | By design and test (`DefenceMonitorTest`: no close path asks the monitor). Entry blocking is off (`enforce(false)`). Consistent. | OK |
| 12 | "All six intraday futures arms paused" | Confirmed (`replay-v1e-defence-mem.log`): basis-follow on drawdown, the other five on 8 losses in a row. | OK |
| 13 | A-848 tracker "runs nightly in Docker" | The 9 Dec nightly run **failed** (launchd could not read `/Volumes/T7`). It was fixed and re-run by hand on 10 Dec; the first nightly run in Docker is tonight. | Medium (watch tonight) |
| 14 | Research record and ledger rows A-846..A-852 | All **uncommitted** in the main checkout (branch `research/a343-absorption-reversal`, 73 changed or untracked paths). The main checkout's copy of the lab design doc is stale; the canonical copy is in the worktree. | **High** (the research record is not in git) |
| 15 | Regime Phase 0 "records on the Mac" | The Mac 8095 container runs in serve mode only, so the environment flag records nothing (corrected 8 Dec). The forward regime record is an after-close replay per day. Not on GCP. | Info |
| 16 | — | A container `autotrade-gexchip-replay` (image `gexchip-allday`) was **running during market hours**, up 6 min, *unhealthy*, from the GEX-chip work. Not part of this assessment. Check whether it should run now (replay-slot and market-hours rules). | Check |
| 17 | Data capture "own capture" | md.* is **zt-tiger-v2's capture, loaded read-only** into our DB. Capture expansion therefore **cannot** change zt; it must be a separate auto-trade collector (§5). | Constraint |

---

## 2. A. Honest assessment

### 2.1 What is working

| Area | Evidence |
|---|---|
| Own tick capture | 50 sessions (2 Sep – 9 Dec 2026), about 640 MB a session, 31 GB in total. Option ticks: 5-level bid/ask with orders, OI, IV and greeks (IV present on 89–100 % of ticks), 41 strikes (±20 steps) for NIFTY and SENSEX, 49 for BANKNIFTY. Futures with 5-level depth. India VIX at 1-min since 27 Jul 2026. Constituent and auction ticks. |
| Lab mechanics | Fills at bid/ask; quotes older than 120 s are stale; settlement from the exchange FSP (bhavcopy) or official close; no naked shorts; minute decisions on the previous minute (no look-ahead). The lab tick cycles match A-848's tracker to the rupee. |
| Risk plumbing | PoolGuard (§1a), ArmGuard, kills persisted across restarts, DefenceMonitor (Black-76, depth-walked liquidation value, stress grid), all virtual. |
| Buying isolation | The lab module has no broker dependency. The 48-day PAPER-1 replay is identical with the lab code present (₹98,70,807, twice). |
| Research discipline | Pre-registration, read-once hold-outs, and a ledger that records our own errors (A-847 correction, A-850 amendment). |

### 2.2 What has failed (no exceptions found)

| Family | Tests | Result |
|---|---|---|
| Weekly defined-risk selling (flies, condors, credit spreads) | A-177, A-293, A-495, A-512, A-847 (20 variants), A-849 (360), A-850, A-852 | No variant passes on corrected data. Best: fly W 2 % s1.5, +₹536 a cycle on 151 cycles, t 0.67, DSR 0.01; calendar 2026 −₹8.7 K; SENSEX −₹9.4 K |
| Expiry-day / intraday / overnight selling | A-193, A-204, A-213, A-292 (naked, weak), A-514, A-515, A-516 | The 2024-25 expiry-day decay edge shrank (NIFTY) or vanished (SENSEX) in 2026; overnight premium ≈ the round-trip cost |
| Adjustments | A-852 (hedge, reduce, roll, re-centre, combined) | All worse than none (−₹484 to −₹1,156 a cycle) |
| Intraday futures | A-846 (21 variants), lab tick days | Costs about ₹1,120 a round trip (≈ 6 bp of notional) against a 1–2 bp signal; basis-follow was the only watch item and lost **−₹1.80 L on 23 trades, PF 0.15, on the lab's 28 Sep – 8 Dec tick days, which lie outside A-846's D+V**. That is an out-of-sample failure. |
| Multi-day futures trend | A-851 (32) | ≈ beta exposure after carry; max drawdown ≈ ₹5.3 L a lot; outside the limits |

### 2.3 What is fundamentally wrong with the research so far

1. **Under-powered by construction.** Weekly structures give about 100 observations a year across both indices, and the two indices overlap in time, so the effective count is lower. At μ/σ ≈ 0.05 per cycle no gate can be passed in a useful time, so a "PASS" can only come from luck or selection. A-850's hold-out gate passed about 45–50 % of the time under zero edge (audit D-02). **No power calculation was done before registering any selling test.**
2. **Unhedged P&L as the measured quantity.** A fly's result mixes premium, direction and path. That variance hides any premium effect. Measured delta-hedged, the variance due to direction drops out and each day becomes an observation.
3. **Forking paths on the same data.** About 430 selling variants on the same 2 years of bars and the same ~50 tick days. A-850's rule was picked after looking at V. The tick days were used to choose 30 buying versions in 31 sessions (A-833), so they are in-sample for buying as well.
4. **Methodology drift, always in the flattering direction:**
   - stale 1-min prints → fake take-profits (A-847: +₹2.04 L was really −₹5.4 K);
   - a settlement proxy (up to 146 NIFTY / 358 SENSEX points off) → A-850 PASS became FAIL;
   - wide strikes missing from bars → winners skipped (A-512) and SENSEX under-represented.

   Legacy verdicts before A-847 use these older methods. Their FAILs are unlikely to flip, because every correction so far lowered the results. The positive older results (A-196, A-292) were **naked** structures, which we may not trade anyway.
5. **Structural breaks inside the samples.** SEBI's F&O measures (Nov 2024: one weekly benchmark per exchange, larger contracts), Tuesday NIFTY expiry (Sep 2025), and CAS 2.0 settlement (7 Dec 2026) mean 2024-25 bars may not represent the current market. Our hold-outs straddle these breaks.
6. **Rules before mechanisms.** Many tests started from a course or a pasted rule (A-196, A-204, A-213, A-494, A-495, the futures EMA, VWAP and ORB arms), not from a priced risk premium or a market-structure argument. Without a mechanism there is no reason for an edge to persist.
7. **Data shaped the strategies.** Nearest-expiry-only capture forced "enter 4 sessions before expiry". The ±20-strike band forced wing choices and skip rules. Term structure, calendars and event volatility could not be studied.

### 2.4 Why the selling economics fail (diagnosis from the evidence we have)

| Question in the directive | Evidence | Answer |
|---|---|---|
| Are the wings too expensive? | A-512: wings ≈ 42 % of the credit; A-293: 4–15 of ~87 points; A-847 fly: credit ≈ 57–67 % of the wing width | **Yes**, for the structures tried. The wing is a long OTM option, which carries skew premium. The seller pays it back. |
| Is the IV premium enough after costs? | Never measured directly (gap). Costs: ≈ ₹228 a fly cycle in the lab (about 0.4 × the ₹536 mean); ₹92–190 a spread cycle (A-847). A-514 / A-516: the premium ≈ costs at short horizons | **Unknown**; this is the most important open measurement (§3 R2) |
| Is realised vol estimated correctly? | No RV forecast model is used anywhere; offsets are fixed % of spot, whatever the vol level | **No.** A 2 % wing means something different at VIX 10 and VIX 20 |
| Are tails priced? | SENSEX 5 Nov expiry: index +6.8 % in a week, full width lost; A-196 worst −₹3.9 L (naked) | Tails decide the result; the 1.5× stop is nearly inert (D-04: 1.5·C ≈ 0.85–1.0 W) |
| Are short-dated options liquid? | Median spread 0.32 % of mid on ₹15–60 options (A-197); 1 lot inside top of book | **Yes for 1 lot.** Size beyond level 1 is not modelled (D-10) |
| Expiry effects? | A-193 / A-515: the late-expiry seller's edge is gone since Aug 2026; CAS 2.0 is a new settlement since 7 Dec | **Yes:** the regime changed twice in 2026 |
| Do costs eliminate it? | Costs ≈ 30–45 % of the best gross we measured | **Costs are material but not the main reason;** the gross is near zero |
| A conditional edge in some regime? | A-512's IV/RV gate: no gain; regime-at-entry tests: chance (Regime Phase 1, A-777) | **Not found**, but every conditioning test was underpowered and used crude inputs |

**Conclusion:** the failure is mainly **instrument selection plus measurement**. We sold fixed-offset structures whose protective legs give back most of the premium. We then judged them on a noisy, direction-dominated P&L with too few cycles. Entry timing and adjustments are secondary. The premise that "options are overpriced relative to realised" was never tested directly.

### 2.5 Why futures failed

- **Costs against horizon.** About 6 bp a round trip. Intraday direction signals measured about 0–2 bp (A-165 OFI 0.34 bp/min; A-838 / A-843 ≈ 0 bp; A-846 momentum ≈ ⅙ of costs). No entry or stop rule can turn a 1-bp signal into a profit after a 6-bp cost.
- **Signal quality, not parameters.** EMA, VWAP and ORB are price-only rules on a market where price-only intraday direction is near random at our horizons. Tuning periods would only fit noise.
- **Basis signal contaminated** (D-13): the basis change includes carry decay, about 3× over a weekend, which biases it short on Mondays. Its D+V t 3.08 did not survive the tick days out of sample.
- **Long vs short, NIFTY vs SENSEX:** not reported separately in A-846 (a gap to fix in the harness), but every family lost in both D and V, so a split is unlikely to rescue one.
- **Time of day and latency:** not the binding issue at about 6 bp costs; they matter only once a signal clears costs.

### 2.6 Research validity checklist (current state)

| Item | Lab (forward) | Research scripts | Action |
|---|---|---|---|
| Official settlement / CAS 2.0 FSP | Fixed (D-01) | Fixed for A-847 / 848 / 850; legacy not | Harness-only from now |
| Bid/ask execution | Yes (top of book) | Bars: close ± bucket spread | Bars only for screening, never for verdicts |
| Stale quotes | 120 s rule; estimates only while one leg is fresh | Forward-fill bug fixed in A-847 | Harness rule |
| Missing legs / far strikes | Estimated (D-03), counted | Skipped → selection bias | Count skips and report the skip-adjusted result |
| Partial fills / size | Not modelled (D-10) | Not modelled | Depth walk exists in DefenceRisk; use it for fills when > 1 lot |
| Costs | `LabCosts` (2026 rates) | Several versions | One cost module in the harness |
| Margin | Proxy, understated (D-09) | Not modelled | Broker margin API before PAPER |
| Overnight gaps | Options held; next-open quotes | Bars | OK |
| Restart recovery | Fixed (D-05, D-12) | n/a | OK |
| Look-ahead | Previous-minute decisions; FII `< day` | Checked per script | Harness enforces as-of joins |
| Survivorship | n/a at index level; strike availability bias | Present | Report skip bias |
| Multiple testing | — | No family trial registry | Trial registry + DSR with the family N (selling ≥ 430) |

### 2.7 Retain / abandon

| Retain | Abandon |
|---|---|
| Lab engine, settlement, costs, PoolGuard, ArmGuard, DefenceMonitor (virtual) | Fixed-offset weekly fly / condor / spread parameter searches |
| Nightly lab-forward and the A-848 tracker (near-zero marginal cost, clean forward data) | A defence adjustment engine (A-852) |
| Registered ledger, read-once hold-outs, §8 promotion gates (unchanged) | Intraday futures rule variants (EMA / VWAP / ORB / momentum / FII / basis as built) |
| Own-capture loading and the bhavcopy FSP fetch | Multi-day futures trend (A-851) |
| Buying engine exactly as is (freeze) | Course- or paste-sourced selling rules without a mechanism |
| | In-JVM live tee (`autotrade.lab.enabled`): replace with a separate process (§6) |

---

## 3. B. Research opportunities (hypotheses, not claims)

Each item says why it is not a repeat of a failed test. None is claimed to be profitable. **R1 is a prerequisite for all the others.**

### R1. Research harness, power analysis and trial registry (methodology)
- **What:** one Python library (research side; the lab is already Java) that every test must use:
  - as-of data access;
  - the D-01 settlement;
  - bid/ask fills where ticks exist and close ± measured spread on bars (marked "screen only");
  - a single cost module;
  - skip accounting;
  - day-clustered and block bootstrap;
  - DSR with the registered family trial count;
  - long/short and NIFTY/SENSEX splits by default.
- **Power rule before registering:** with planned n and a pilot σ, the minimum detectable effect MDE = (z₁₋α + z₁₋β)·σ/√n. A test whose MDE exceeds a plausible effect (for example 0.1 σ) is not registered as a strategy test; it can only be descriptive.
- **Why:** removes failure causes 2.3.1, 2.3.3 and 2.3.4. **Data:** existing.

### R2. Daily volatility-risk-premium panel (conditional VRP)
- **Hypothesis:** NIFTY and SENSEX weekly ATM implied variance exceeds subsequently realised variance on average, and the gap is predictable from observable state.
- **Measurement** (each trading day *t*, each index, nearest and next expiry):
  - the delta-hedged ATM straddle P&L over the next day, Π_t = ΔV − Δ_t·ΔF − costs, normalised by vega or premium;
  - the variance gap VRP_t = IV_t² − RV²_{t→t+1}, with RV from 1-min index returns.
- **Predictors** (all as of *t*): IV − RV̂ (forecast from R3), IV percentile (1 yr), term slope IV_next − IV_near, 25Δ put−call skew, days to expiry, event flag (R6), VIX level and change.
- **Model:** pooled regression with day-clustered errors; a sign / quintile test on hold-out years.
- **Data:** NSE/BSE F&O bhavcopy daily files (every strike and expiry; close, settle, OI) backfilled as far as available. The archive depth and format break (UDiFF from mid-2024) still need checking. Own ticks are used for intraday validation.
- **Why new:** every earlier test was unhedged structure P&L. This one isolates the premium and gives about 250 observations a year per index instead of about 50. The variance reduction is measured first, not assumed.
- **Risks:**
  - bhavcopy closes are last trades (stale for far strikes; ATM is fine);
  - daily rebalancing adds discretisation noise;
  - structural breaks: estimate per period and report each.
- **Decision rule:** if hold-out years show no predictable positive VRP after costs, **options selling as an alpha engine stops** and the selling capability stays shadow-only.

### R3. Volatility forecaster = regime engine v1
- **Hypothesis:** realised volatility is forecastable. This is well documented in the literature, and Regime Phase 1's T1 range forecast passed in H1 and was weaker in H2.
- **Model:** HAR-RV with VIX, RV_{t+1} = β₀ + β_d RV_d + β_w RV_w + β_m RV_m + β_v VIX² + ε, re-estimated rolling. Also an intraday version from the morning range.
- **Output:** a vol state LOW / NORMAL / HIGH / EXPANDING, with **UNKNOWN** when warm-up, staleness or a data gap prevents a forecast.
- **Direction labels** (trend up/down, range, reversal) are **descriptive only**: Phase 1 found trend days unpredictable at 10:30 (AUC 0.52–0.54).
- **Measured properties:**
  - forecast loss (QLIKE) against naive;
  - the flicker rate of the state;
  - the minimum independent days per state before any use.
- **Data:** index 1-min bars (2 yrs), VIX daily (backfill needed; we hold only Aug 2025 – Sep 2026 daily and 1-min since Jul 2026), own ticks.
- **Why:** inputs for R2, R5 and sizing. A regime engine that cannot forecast must not gate anything.

### R4. CAS 2.0 expiry-settlement pricing (new market structure)
- **Hypothesis:** since 7 Dec 2026 the expiry settles on a 15:00–15:30 volume-weighted average. After 15:00 an expiring option is an *Asian* option on a partly fixed average: its fair value has less variance (for an arithmetic average from now to the end, about σ²τ/3) than a European option on the spot. If quotes in the window are still made off the spot as if European, ATM time value is systematically too high or too low.
- **Measurement:**
  - the running settlement estimate from `md.constituent_tick` (captured already) against each expiring ATM option's mid, minute by minute 15:00–15:30;
  - pricing error = mid − E[payoff | the average so far];
  - the error's sign and size per expiry.
- **Data:** in the capture already; the settlement price comes from the bhavcopy FSP. Two expiries a week (NIFTY Tuesday, SENSEX Thursday), so about 40 expiries take about 5 months. A descriptive read is possible earlier.
- **Why new:** the regime is 3 days old; no earlier test could have seen it. A-193 / A-515's late-expiry results belong to the old regime.
- **Risks:**
  - the exact index methodology (weights, which trades count) must be confirmed against the exchange circular;
  - the window is 30 minutes, so liquidity and spreads matter.
- **Trading form, if real:** a defined-risk fly opened inside the window. It also informs the buying engine's expiry trades, but **the buying engine is not changed**.

### R5. Adaptive defined-risk selling (gated on R2)
- **Only if R2 finds conditional VRP:**
  - strikes at k·σ̂·√τ from R3, instead of fixed %;
  - wings by expected move;
  - entry only when the VRP forecast exceeds costs plus a margin set on design data;
  - lots by max loss, per §1a's formula (to build, discrepancy 6).
- **Why not a repeat:** the conditioning variable is the measured premium, not a time or a % offset. **Without R2 support it is a re-parameterisation of failed tests and is not run.**

### R6. Scheduled-event implied vs realised moves
- **Hypothesis:** the implied event move, extracted from the term structure around RBI MPC, Union Budget, election results, and US CPI / FOMC (overnight), exceeds the realised move on average.
- **Data:**
  - an event calendar (to build, small);
  - bhavcopy near and next expiry IV;
  - own ticks for recent events.
- **Feasibility:** low n (RBI ≈ 6 a year, Budget 1). Descriptive first; a strategy test only if about 40+ events exist with term-structure data.
- **Why new:** event days were only used as an exclusion (A5, off).

### R7. Term structure and calendars (data first)
- **Hypothesis:** the front–next IV spread mean-reverts.
- **Approach:** research at EOD from the bhavcopy before any capture spend. Calendar execution loses the calendar-spread margin benefit on expiry day. **Not validatable with the current capture** (nearest expiry only); an execution test needs §5 item 2.

### R8. Futures edge-vs-horizon map (decides whether Engine 3 continues)
- **What:** for a fixed feature library, measure the out-of-sample predictable return in bp at horizons from 5 min to 1 day, and compare it with the 6-bp cost. Features:
  - order-flow imbalance (from quotes);
  - futures OI change;
  - volume surge;
  - basis z-score net of carry (D-13 fixed);
  - spot–futures divergence;
  - VWAP distance;
  - range position;
  - opening gap with GIFT Nifty (`ref.gift_nifty_quote` exists).
- Reported separately for long/short and NIFTY/SENSEX.
- **Decision rule:** no feature with predictable gross ≥ 2 × cost at any horizon → **Engine 3 stays research-only; no new futures arms.**
- **Why new:** this measures the edge before writing rules; the earlier work wrote rules first.

### R9. Volatility-scaled sizing study (all engines, measurement only)
- **What:** does scaling size by 1/σ̂ (R3) improve the risk-adjusted P&L of *existing recorded* trades? This includes buying's history, read only.
- **Why:** A-743 found the buying set's growth-optimal size is about 0.19×, and size, not entries, was the first lever. A measured answer informs a later, separately approved decision. **No buying change.**

### R10. Multi-expiry, far-strike validation set (enabler)
The smallest capture that makes R4, R5 and R7 testable on bid/ask (§5).

---

## 4. C. Existing strategy review (lab.v2 arms)

| Arm | Recommendation | Reason |
|---|---|---|
| `if-w2-sl15` | **Continue forward observation** (shadow) | Zero marginal cost; a clean forward sample. No re-tests of the fly family (H spent) |
| `if-w2-sl20` | **Continue** (cross-checks the A-848 tracker) | Same |
| `if-w2-sl15-recenter`, `if-w2-sl15-hedge` | **Retire** in a lab.v3 | A-852 FAIL; re-centre already paused; adds trials without a question |
| `ccs-k1-w05`, `pcs-k1-w05` | **Remain in shadow** as direction controls | Their difference measures index drift, useful context for R2; not strategies |
| `ic-k1-w2` | **Remain in shadow** | Control for R5 if R5 runs |
| `ic-k1-w2-adj` | **Retire** | Adjustment family FAIL (A-852) |
| `exp-fly-w1` | **Remain in shadow; re-test only under R4** | Its rule closes by 15:00, before the CAS 2.0 window; R4 is a different hypothesis |
| `oi-wall-ccs`, `oi-wall-pcs` | **Retire** | A-495 / A-769 (walls break, nothing separates); D-16 band-edge artefact |
| `fut-basis-follow` | **Retire** | Out-of-sample −₹1.80 L / 23, PF 0.15; D-13 bias. A carry-corrected basis feature lives on only inside R8 |
| `fut-momentum`, `fut-orb15`, `fut-vwap`, `fut-ema`, `fut-fii-oi` | **Retire** as rules (keep the code) | A-846 FAIL; all paused on the tick days; R8 decides whether any futures research continues |
| `fut-trend-60` | **Retire** | A-851; overnight futures not approved |

A lab.v3 doing exactly this is a **config-only** change (a new file; v2 untouched). It needs your word.

---

## 5. D. Data infrastructure

**Constraint:** the market data comes from zt-tiger-v2, which we read only and must never change. Every addition below is a separate auto-trade-owned component.

| # | Addition | Serves | How | Size / cost |
|---|---|---|---|---|
| 1 | **Bhavcopy history:** daily F&O files for NIFTY / SENSEX (BANKNIFTY optional) index options and futures, every strike and expiry | R2, R3, R6, R7 | Extend the existing FSP fetch to store whole filtered files; backfill as far as the archives allow (depth and format to verify) | Small: index-option rows only, well under 1 GB for years |
| 2 | **Next-expiry and far-strike 1-min snapshots:** the next weekly expiry at ±10 strikes, plus the nearest expiry from ±21 to ±40 strikes, for NIFTY and SENSEX | R4, R5, R7, R10, D-03 | A small collector calling the broker's option-chain REST once a minute (≈ 4–6 calls a minute). Rate limits and token sharing must be checked first: the Upstox token is zt's, read-only | ≈ 60–100 K rows a day, tens of MB a day, vs ≈ 640 MB a session today |
| 3 | **India VIX daily history** (back to its start) | R3 | One-off download plus a nightly append | Negligible |
| 4 | **Event calendar** (RBI MPC, Budget, election results, US CPI / FOMC with IST times) | R6, A5 | A curated table with a source per row | Negligible |
| 5 | **Broker margin calls** (SPAN + exposure for a basket) | D-09, the §1a margin caps, the selector | The broker margin API at entry (PAPER: call it, don't trade) | Negligible |
| 6 | Index methodology for CAS 2.0 (constituent weights, VWAP rules) | R4 | Exchange circular plus `ref.index_weight` (exists) | Negligible |

**Not needed now:**
- trade-level aggressor flags (quote-based imbalance already failed to exceed costs: A-165, A-838);
- more depth levels;
- historical greeks (IV can be computed from bhavcopy prices; the broker greeks' conventions are undocumented, so we compute our own as DefenceRisk does).

**Calendars and diagonals stay "not validatable"** until item 2 has run for long enough (≥ 40 cycles of the strategy's own horizon).

---

## 6. E. Architecture: three independent engines with unified portfolio intelligence

```mermaid
flowchart TB
  subgraph Data["Data (read-only to engines)"]
    ZT[(zt-tiger-v2 capture → md.*)]
    COL[auto-trade collector: next expiry, far strikes, 1-min]
    BH[bhavcopy + FSP + VIX + events]
  end
  subgraph E1["Engine 1: options buying (UNCHANGED, frozen)"]
    TC[app-trading-core + execution] --> TDB[(trade.*)]
  end
  subgraph E23["Engines 2 + 3: lab service (separate process / container)"]
    LAB[LabEngine: selling arms + futures arms] --> LDB[(autotrade_lab: lab.*)]
    PG[PoolGuard §1a] --- LAB
    DM[DefenceMonitor, virtual] --- LAB
  end
  subgraph INT["Portfolio intelligence (read-only, shadow)"]
    REG[Vol / regime service: forecast + UNKNOWN]
    RISK[Unified risk view: greeks, notional, margin, DD per engine + total]
    SEL[Opportunity selector: decision log only]
    DASH[Reporting: live / paper / shadow / backtest separated]
  end
  ZT --> TC
  ZT --> LAB
  COL --> LAB
  BH --> LAB
  TDB -. read only .-> RISK
  LDB --> RISK
  REG --> SEL
  RISK --> SEL
  LAB -- candidates --> SEL
  TDB -. candidates, read only .-> SEL
  SEL --> DASH
  RISK --> DASH
```

### 6.1 Principles
1. **Engine 1 is never a consumer of anything new.**
   - It keeps its own risk, sizing, OMS, brokers and configs.
   - Portfolio intelligence reads `trade.*`; it never writes to it and never blocks Engine 1.
   - Any coupling (for example a portfolio limit that can refuse a buying entry) would be a separate, explicitly approved change with its own regression.
2. **Engines 2 and 3 run in their own process and DB.** Today `lab-forward` already runs as a separate `docker run` against `autotrade_lab`. The in-JVM tee inside trading-core (`autotrade.lab.enabled`) should be **removed**: a lab fault must not be able to touch the buying JVM. Also:
   - a dedicated Postgres role with SELECT-only on `md.*` / `ref.*` (today the lab connects as the owner user);
   - its own container image tag;
   - an independent enable/disable per engine and per arm (exists in YAML);
   - independent kill switches (exist in PoolGuard per engine).
3. **One risk language across engines** for reporting:
   - net delta / gamma / vega per underlying;
   - notional;
   - max loss (structure-complete for options, stop × lot for futures);
   - margin from the broker call (after §5 item 5);
   - drawdown per engine and in total.
4. **Opportunity selector, shadow first:**
   - At each decision minute it lists eligible candidates from engines 2 and 3 (and, read-only, Engine 1's `trade.candidate`).
   - Each candidate's expectancy is a **posterior** shrunk toward zero: μ̂ᵢ = (n·σ₀²·x̄ᵢ)/(n·σ₀² + σᵢ²). Its prior is centred on 0, and n counts only forward (shadow / paper) cycles, never backtests used for selection.
   - It scores uᵢ = μ̂ᵢ − λ·CVaR₅%,ᵢ − costᵢ and picks the subset that maximises Σuᵢ subject to:
     - §1a per-trade, margin and open-position limits;
     - the per-underlying net delta and vega caps;
     - pairwise correlation from forward P&L.
   - **NO TRADE** when max uᵢ ≤ 0 or no candidate has its stage (§8 gates) and data freshness.
   - Output: a decision log with the chosen action, every rejected candidate and why, data warnings, and the regime state. **Today it will output NO TRADE for engines 2 and 3, which is the correct answer.** It is enforced only on engines 2 and 3, and only after at least two strategies have reached CANDIDATE.
5. **Promotion stays as documented** (audit §8, unchanged; no relaxation):
   - SHADOW → CANDIDATE: fresh hold-out, t ≥ 1.65, PF ≥ 1.2, > 0 at 2× costs, DSR ≥ 0.9 with the family N, worst ≥ −₹25 K, ≥ 40 cycles;
   - CANDIDATE → PAPER: ≥ 30 forward cycles;
   - LIVE only on your written word.
   - Records are kept separately per stage: `lab.structure.book` already separates SHADOW / VIRTUAL / PAPER; backtests stay in `.local` and the ledger.
6. **Reporting:** extend `LabReport` into a page with:
   - portfolio: realised / unrealised / costs / margin / utilisation / drawdown;
   - engine and strategy tables: trades, win %, expectancy, PF, net, max DD, average win/loss, risk-adjusted return, confidence interval, stage;
   - research intelligence: regime state with UNKNOWN, selector decision and rejections, NO TRADE reasons, stale and missing-data warnings.

   Every number is labelled LIVE / PAPER / SHADOW / BACKTEST.

### 6.2 Proposed changes (each needs approval; none started)

| Change | Reason | Files | Benefit | Risks | Tests | Regression | Rollback |
|---|---|---|---|---|---|---|---|
| P0-a Commit lab.v2 + lab-forward; commit ledger + docs | Nightly code and the research record are uncommitted | worktree files listed in §1 #2; ledger / docs in the main checkout | No loss of work; a reproducible image | None | Existing 40 lab tests | PAPER-1 48-day replay identical | `git revert` |
| P0-b Merge main into `feature/paper-lab` | 3 commits behind | merge only | Branch current with V78 | Conflicts in SessionRunner | `mvn -q install` | PAPER-1 48-day identical + lab replay identical | Reset the branch to d389cffd |
| P0-c Sync script back into git | 232-line drift | `bin/sync/daily-sync.sh` | Installed = git | None | Dry run | n/a | Previous file |
| P1 lab.v3 (retire 12 arms: 5 selling, all 7 futures) | §4 | new `config/lab/lab.v3.yaml` | Fewer trials, clearer record | None (v2 kept) | Config test like the v2 one | Lab replay of the kept arms identical | Point back to v2 |
| P2 Remove the in-JVM tee, read-only DB role | Isolation | `SessionRunner.startLabAlongside`, a Postgres role | Engine 1 cannot be affected by the lab | Mode removal | Unit + IT | PAPER-1 identical | Restore the method |
| P3 Broker margin call (PAPER, read only) | D-09 | new adapter call in the lab | Real margin caps | API limits | Mocked IT | n/a (lab only) | Flag off |
| P4 Research harness + bhavcopy backfill + VIX + events | R1–R3, R6 | `research/` (Python), new `ref.*` tables via a **new** migration (V80+) | Measured VRP and vol | Data quality | Harness unit tests (settlement, costs, as-of) | Not needed (no engine change) | Drop the tables |
| P5 Collector (next expiry, far strikes) | §5 #2 | new auto-trade service | R4 / R5 / R7 testable | Broker rate limits; must not disturb zt's token use | IT with recorded payloads | Not needed | Stop the service |
| P6 Unified risk view + selector decision log (shadow) | §6.1 | new read-only module + page | One portfolio picture | Must stay read-only toward trade.* | Unit + IT | PAPER-1 identical | Disable the module |

---

## 7. F. Top 10 research initiatives, ranked

Scores are 1 (poor) to 5 (good), judged honestly. "Edge" means potential edge, not an expected profit.

| Rank | Initiative | Edge | Evidence quality | Data available | Stat. feasibility | Capital efficiency | Dev. cost (5 = cheap) | Risk reduction | Research value |
|---|---|---|---|---|---|---|---|---|---|
| 1 | R1 Harness + power analysis + trial registry | – | 5 | 5 | 5 | – | 4 | 5 | **5** |
| 2 | R2 Daily VRP panel (bhavcopy, delta-hedged) | 3 | 4 | 3 (backfill) | 4 | 3 | 3 | 3 | **5** |
| 3 | R3 Vol forecaster / regime v1 with UNKNOWN | 2 | 4 | 4 | 5 | 3 | 4 | 4 | **4** |
| 4 | R4 CAS 2.0 settlement pricing | 3 | 2 (new regime) | 5 | 2 (≈ 40 expiries ≈ 5 months) | 3 | 4 | 2 | **4** |
| 5 | R8 Futures edge-vs-horizon map | 1 | 4 | 5 | 4 | 3 | 4 | 4 (stops waste) | **4** |
| 6 | P3 Broker margin + §1a sizing formula | – | – | 3 | – | 5 | 4 | 5 | **3** |
| 7 | R10 / §5 #2 collector | – | – | 2 → 5 | – | – | 3 | 3 | **3** |
| 8 | R6 Event implied vs realised | 2 | 3 | 2 | 1 | 3 | 4 | 2 | **2** |
| 9 | R5 Adaptive defined-risk selling (only if R2) | 2 | – | 3 | 2 | 3 | 3 | 2 | **2** (conditional) |
| 10 | R7 Term structure / calendars | 2 | 2 | 1 → 3 | 2 | 3 | 2 | 2 | **2** |

R9 (vol-scaled sizing, measurement only) is cheap; run it with R3, as it uses R3's output.

---

## 8. G. Final recommendations

**Build next, in order, after your approval:**
1. P0 housekeeping (commit, merge, sync in git). This protects work that already runs nightly.
2. R1 the research harness with power analysis and a trial registry.
3. R2 + R3: the bhavcopy / VIX backfill, the daily VRP panel and the vol forecaster. Their result decides whether options selling has any future here.
4. R4 descriptive tracking of CAS 2.0 expiries, from data we already capture.
5. P3 the broker margin call and the §1a sizing formula, before any arm could ever go to a PAPER account.
6. P6 the unified risk view and selector *decision log*, in shadow.

**Stop developing:**
- new fixed-offset selling arms and parameter grids;
- adjustment / defence trading logic;
- intraday futures rule variants;
- multi-day futures trend;
- the in-JVM lab tee.

**Families that deserve more research:** the conditional volatility risk premium (R2 → R5), CAS 2.0 expiry pricing (R4), and volatility forecasting (R3, also as sizing input). Futures only if R8 finds predictability above 2 × cost.

**Paper-only (in fact shadow-only) for now:** every selling and futures arm. Nothing qualifies as CANDIDATE. The opportunity selector stays a log. Engine 1 keeps running exactly as it does, under the PAPER-1 freeze to about 19 Jan.

**What would materially raise the odds of long-term profitability:**
1. Test mechanisms (priced risk premia, market-structure changes), not rules.
2. Measure on daily, variance-reduced observations, with a power calculation before every registration.
3. Keep one corrected methodology and a family trial count for every claim.
4. Size by volatility and real margin, not fixed lots.
5. Let NO TRADE be the default outcome.

**Decisions I need from you:**
1. P0 (commit, merge, sync to git).
2. lab.v3 retiring 12 arms (5 selling, all 7 futures).
3. R1–R3 with the bhavcopy / VIX / event backfill (one new migration, V80+).
4. R4 tracking.
5. The collector design (incl. using the shared Upstox token for REST snapshots).
6. Removing the in-JVM tee.

Each is independent; nothing is started until you choose.
