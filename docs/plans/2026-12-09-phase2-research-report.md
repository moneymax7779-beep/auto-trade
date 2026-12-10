# Phase 2 — Options-selling and futures research: shortlist, kill list, rejection memo

**Date:** Wed 9 Dec 2026. **Ledger:** A-846 (futures), A-847 (selling), both registered before any number was computed.
**Scope (Phase 0):** PAPER only; existing brokers and data; selling + futures share one ₹25 L pool with the approved
limits (₹25 K max loss a trade). The buying engine was not touched.
**Data:** Upstox 1-min bars Oct 2024 – Mar 2026 (no bid/ask). Costs come from spreads measured on our own tick capture
and the **2026 statutory rates**. Final hold-out (1 Apr 2026 onward) **not read**: nothing reached it.

---

## 1. Verdict

**No strategy passed. Both new engines get an empty v1 build list.** By the prompt's own rule (Phase 9.5, rule 21), this
document is the rejection memo, and that is a valid outcome. The buying engine stays as it is.

Every strategy family was tested with:
- net > 0 in both the discovery (Oct 2024 – Jun 2025) and validation (Jul 2025 – Mar 2026) periods;
- ≥ 100 trades;
- PF ≥ 1.2;
- a week-block bootstrap CI of the mean trade above 0;
- still profitable at 2× costs;
- Deflated Sharpe ≥ 0.95 for the number of variants tried;
- no single day above 25 % of the profit;
- family PBO reported.

The best candidates in each engine were positive in both periods, but their CIs include zero and their Deflated Sharpe
is far below 0.95. With 20–21 variants tried per engine, results like theirs are expected by chance alone.

**Correction, same day (ledger "A-847 correction"):** the first selling screen's take-profit/stop exits read leg prices
that were sometimes stale (forward-filled across sessions). That created fake take-profits, and 92 trades did things a
defined-risk structure cannot do. Re-measured with all legs priced in the same session, the iron fly with take/stop
exits drops from +₹2.04 L to −₹5.4 K. The tables below are the corrected ones. The verdict was FAIL before and after.

## 2. Cost reality (MEASURED)

| Item | Value |
|---|---|
| Futures spread (own ticks, median) | NIFTY 1.9 bp, SENSEX 4.7 bp |
| Futures round trip, 1 lot, to Mar 2026 | ≈ ₹1,120 (≈ 6 bp of notional): spread + slippage ≈ ₹650, STT + fees ≈ ₹475 |
| Futures STT from 1 Apr 2026 | 0.02 % → **0.05 %** of sale value (Budget 2026-27): ≈ +₹500 a round trip |
| Option STT from 1 Apr 2026 | sold premium 0.1 % → **0.15 %**; exercise 0.125 % → **0.15 %** |
| Option spread by premium | < ₹10: 1.6–1.9 %; ₹10–30: 0.4–0.6 %; ₹30–200: 0.25–0.36 %; > ₹200: ≈ 0.3 % |

The prompt's Appendix A.4 uses the pre-April 2026 rates (futures 0.01 %, options 0.1 %). It is out of date.

## 3. Ranked watch list (top candidates; **none validated**, none goes into v1)

### Options selling (A-847, per lot, D + V)

| # | Variant | Net | D / V | PF | 95 % CI of mean | DSR | Max loss a lot | Why it fails |
|---|---|---|---|---|---|---|---|---|
| 1 | Weekly iron fly ±2 %, hold to expiry | +₹57 K (109) | +50 K / +6 K | 1.12 | [−₹1,586, +₹2,698] | 0.01 | ₹13.5 K | PF; CI; DSR; one day 38 % |
| 2 | Call credit spread, short 1 % OTM, width 0.5 %, hold to expiry | +₹32 K (143) | +5.5 K / +26.5 K | 1.23 | [−₹345, +₹720] | 0.02 | ₹5.9 K | CI; DSR |
| 3 | Call credit spread 1 % / 1 %, hold to expiry | +₹19 K (122) | −3.7 K / +22.7 K | 1.08 | incl. 0 | 0.01 | ₹12.5 K | D < 0 |
| 4 | Weekly iron fly ±2 %, take 50 % / stop 2× (corrected; was +₹2.04 L) | −₹5.4 K (109) | +6.9 K / −12.4 K | 0.99 | [−₹2,149, +₹2,138] | 0.00 | ₹13.5 K | net ≈ 0 |
| 5 | Weekly iron fly ±1 %, hold to expiry | −₹8.7 K (149) | +19.6 K / −28.3 K | 0.97 | incl. 0 | 0.00 | ₹4.0 K | V < 0 |

### Futures (A-846, per lot, D + V)

| # | Variant | Net | Gross a trade | Why it fails |
|---|---|---|---|---|
| 1 | Basis follow: Δ(futures − index) prev 15:25 → 10:00 beyond the 70th pct, trade with it to 15:15 | +₹1.38 L (161), D +23 K / V +115 K, PF 1.35 | +₹1,949 (t 3.1) | CI [−₹707, +₹2,580]; DSR 0.12; best day 41 % |
| 2 | Intraday momentum (Gao et al. 2018): prev close → 09:45 sign, traded 14:45 → 15:15 | −₹6.7 L | +₹193 (t 2.0) | real effect, ≈ ⅙ of the ₹1,120 cost |
| 3 | Intraday momentum, open → 09:45 | −₹6.2 L | +₹192 (t 1.9) | same |
| 4 | EMA9/20 cross, 5-min, reverse up to 3 | −₹12.1 L | +₹127 (t 1.1) | costs |
| 5 | ORB 15 min, stop opposite side | −₹6.8 L | +₹125 (t 0.5) | ≈ 0 before costs |

**A-849 (user 9 Dec: tune the iron fly on the 9 tick cycles + early bars, check on later bars):** 360 variants. The
pick made +₹61 K a lot when tuned and −₹2.3 K on the later 9 months (PF 0.99). Family PBO 0.52: the best tuned settings
did no better later than chance. Hold-out not read. One neighbourhood (wings 2 %, entry 4 sessions before expiry, stop
1.5× credit) was positive in all three sets at about +₹600 a cycle. It was found by looking at the check set, so it can
only be tested on the unread hold-out, once.

**A-850 (user: "Yes, test on hold-out"):** that rule (wings 2 %, entry 4 sessions before expiry, stop 1.5× credit, no
take-profit) on the hold-out, Apr – Sep 2026, 34 cycles: **+₹18.1 K a lot, PF 1.14, worst −₹10.8 K → PASS by the
registered gates, but the CI [−₹2,640, +₹3,960] includes 0.** It is positive in every period, about +₹590 a cycle a
lot, but small and not proven. It is the only selling candidate. It goes to forward PAPER on real bid/ask before any
engine is built. The hold-out is now spent for this family.

**A-851 (user 9 Dec: multi-day futures trend on long daily history):** 32 variants on NIFTY + SENSEX daily, 1995 – 2020
(hold-out 2021 – 2026 not read). Holding for days does solve the cost problem: trades average 0.4–3 % of notional against
10 bp of cost. But no variant passed. The best, long-only 20/60-day momentum with a 1.5 % stop, reached Sharpe 0.52–0.56
and PF 1.7–2.4. They failed the multiple-testing check (DSR 0.61–0.69), and most of the gain is before 2015. They also
roughly match buy-and-hold futures after carry. With about ₹5 L drawdown a lot, the ₹25 L pool and its 15 % hard stop
could not carry them. Closed for v1.

## 4. Kill list

### Killed by today's tests (A-846, A-847)
| Family | Result | Reason |
|---|---|---|
| Put credit spreads (8 variants) | all < 0 in D and V | the short put loses before costs (−₹197..−₹835 a cycle) |
| Call credit spreads 1.5 % OTM / 1 % wide | ≈ 0 or < 0 | no premium left after costs |
| Weekly iron fly, hold to expiry ±1 % | −₹8.7 K | fair premium; wings ≈ the edge |
| Futures ORB 15/30 min (4) | −₹6.8..−₹9.0 L | gross ≈ 0 (t −1.0..+0.5) |
| Futures VWAP trend (6) | −₹7.0..−₹9.3 L | gross < 0 in all |
| Futures EMA continuation (2) | −₹6.2 / −₹12.1 L | gross t ≤ 1.1 |
| Participant OI bias, FII / Client (3) | −₹8.8..−₹8.9 L | gross ≤ 0; tercile version t −2.3 |
| Basis fade | −₹4.9 L | mirror of the watch-list item |
| Intraday momentum (4) | −₹6.2..−₹6.7 L | edge real but ≈ ⅙ of costs |

### Killed by earlier ledger results (not re-run)
| Family | Ledger | Reason |
|---|---|---|
| Intraday hedged iron fly 10:00 → 15:15 | A-177 | ATM theta fairly priced intraday (t −1.7) |
| Late-expiry short strangle 15:24 | A-193 | one spike day costs 3–8× the credit; new regime negative |
| Weekly short strangle with adjustments | A-196 / A-197 | **naked shorts are prohibited** in this platform; CI incl. 0; ₹4–5 L drawdowns (forward tracker A-197 still running) |
| "Daily income" intraday hedged strangle | A-204 / A-494 | negative in all three periods |
| Range-edge short strangle | A-213 | CI incl. 0 |
| Expiry-day ATM straddle / iron fly | A-292 / A-293 / A-515 | weak in rupees; edge shrank in 2026, gone on SENSEX; wings eat it |
| Directional credit spread at support/resistance | A-495 | net < 0, both halves |
| Weekly NIFTY iron condor (± IV/RV gate) | A-512 | validation < 0; losses reach full width on 2 % weeks |
| Straddle sale on a quiet-period forecast | A-514 | both sides lose ≈ 2× costs |
| Futures order-flow imbalance | A-165 | +0.34 bp a minute vs ≈ 3 bp spread |
| Futures build-up matrix | A-233 | each cell ≈ 0 before costs |

### Excluded for data (Phase 0, section 4)
- **Calendars and diagonals:** the far expiry is never priced (capture holds the nearest expiry only; bars hold the
  last 8 days of an expiry).
- **Event-vol IV crush:** tens of events, no IV before the last 8 days.
- **Positional selling on real bid/ask:** 48 tick days only.
- **Delta-hedged premium selling:** needs synchronised option + futures bid/ask; 48 days only.

### Not tested (v1 cap), neither killed nor ranked
Ratio spreads with capped risk, broken-wing butterflies and gamma scalping. They join the research universe for a later
cycle only with a registered hypothesis.

## 5. What would justify revisiting

1. **A forward record on real bid/ask.** The iron fly ±2 % with take/stop exits is now running as A-848 (user 9 Dec):
   nightly in the sync, read once at 30 cycles. Its 48-tick-day check was 8 cycles, +₹22 K a lot, and is descriptive
   only. After the correction its bar evidence is ≈ 0, so expect little. Futures #1 (basis follow) is not tracked.
   The original plan for both: Each
   would be a new, registered, observation-only PAPER tracker (like the A-197 strangle tracker). That means no engine
   code and no orders, read once after a fixed number of cycles (≈ 30 weekly cycles ≈ 7 months). A pass there,
   reproducing the bar result with real fills, would start a new Phase 2 entry for that one strategy.
2. **Data:** add the next weekly and monthly expiry to the capture to make calendars testable later. That is a capture
   config change on GCP, observational only, and needs your word. Or buy vendor ticks with bid/ask
   (`docs/data-vendor-request.md`).
3. **Costs:** futures strategies need about 9–10 bp of edge a round trip at 2026 STT; the measured intraday effects are
   1–2 bp.
4. **Regime:** CAS 2.0 (from 7 Dec 2026) changes expiry settlement to the 15:00–15:30 VWAP. Expiry-day selling
   (A-292 family) could be re-registered once ≈ 30 new expiries exist (about mid-2027).

## 6. Consequences for the roadmap

- **Gate 4 (v1 build list) = empty for both engines.** Phases 3–4 (architecture, engine build) have nothing validated
  to build for. Building multi-leg execution now would add risk with no measured payoff.
- The Phase 0/1 findings still stand for any future engine: separate session, account, tables, OMS and kill switch;
  never in PAPER-1's list.
- The existing buying engine stays frozen and is measured by its forward record (to ~19 Jan 2027).

## 7. Method notes and limits

- Bars have no bid/ask. Fills are at 1-min closes ± half the measured median spread of the premium bucket (+ ₹0.05 per
  option leg; + 0.5 bp per futures side). The break-even cost multiple is reported for every variant.
- Selling E2 exits (corrected run, `.local/a847/sync/`) check leg closes printed in the same session within 5 min; the
  first run did not, and stale prints flattered take-profits (see the correction above). Cycles with a missing
  entry bar were skipped and counted (5–50 per variant).
- NIFTY and SENSEX cycles overlap in time, so pooled counts overstate independence.
- Deflated Sharpe uses per-trade returns and the family's variance of Sharpe across variants. PBO is CSCV over 16 time
  blocks (12,870 splits). Code: `.local/phase2/stats.py`, `.local/a846/screen.py`, `.local/a847/screen.py`; trades and
  results are next to them.
