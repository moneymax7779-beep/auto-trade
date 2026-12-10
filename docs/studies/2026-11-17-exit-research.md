# Exit logic for the live six (A-478), 17 Nov 2026
User, 17 Nov evening: "I think we have to best exit logic not just for oi burst cross but also for other strategies, that is where our profit is being eaten most of the days, lets do some deep research".

## Data
- The 124 trades of the A-477 control run C: the live six with risk v44, on 34 own-capture tick days, 28 Sep–17 Nov.
- Each trade has its minute bid path from entry to 15:14 and the index path. Scripts are in `.local/a478x`: `fetch.py`, `anatomy.py`, `screen.py`, `states.py`.
- H1 = 28 Sep–16 Oct (14 days); H2 = 19 Oct–17 Nov (20 days).
- Everything here is in-sample. The screen ignores capital knock-on.

## 1. Where the profit goes (anatomy)
| Strategy | Trades | Actual | Exit at the best bid in the hold | Giveback | Held to 15:14 |
|---|---|---|---|---|---|
| ecr | 6 | −2.76 L | −0.39 L | 2.37 L | −4.48 L |
| etr | 11 | +10.45 L | +22.57 L | 12.12 L | +6.31 L |
| mac | 48 | +11.59 L | +25.68 L | 14.10 L | −3.88 L |
| obc | 25 | +36.77 L | +62.85 L | 26.08 L | +41.84 L |
| sbr | 23 | +2.83 L | +4.59 L | 1.76 L | +3.77 L |
| wbr | 11 | +18.73 L | +32.96 L | 14.23 L | +10.01 L |
| **All** | **124** | **+77.61 L** | **+148.27 L** | **70.66 L** | **+53.57 L** |

- **Green to red:** 41 trades were in profit at some point and closed at or below zero. They lost −9.60 L, having peaked at +10.58 L in total.
- **Profit kept, by the trade's peak option gain:**
  - under 10%: 37 trades, −9.61 L;
  - 10–25%: 25 trades, kept 6% of +10.73 L;
  - 25–50%: kept 45%;
  - 50–100%: kept 55%;
  - 100% and above: 18 trades, kept 69% (+62.7 L of +90.6 L).
- **Most of the giveback is in the big runners, and that part is the cost of holding them.**

## 2. Overlay exits that can only exit earlier (screen, 45 pre-registered variants)
The variants were:
- **GB:** give back g of the peak gain once the bid is +a;
- **FL:** a ladder of ratchet floors;
- **SP:** no new peak for N minutes;
- **PM:** a give-back rule active only in the afternoon;
- **TH:** a theta rule for 0–1 DTE after 13:30.

**Result: 0 of 45 improve the six together in both halves.** Every variant loses overall; the mildest (GB a100 g70) is −₹0.15 L, and the tight ones lose up to −₹53 L. Per strategy, 0 of 45 improve any single strategy in both halves.

## 3. Holding longer
Held to 15:14, the six make +53.6 L, against +77.6 L actual.
- **Holding beats the exit only for obc's BELOW_ENTRY_15 and COUNTER_BURST exits** (8 trades; +3.5 L and +2.5 L more). The first is carried by 29 Oct SENSEX (+206% after the exit).
- **Every other exit type beats holding.** mac TARGET +13.9 L against +7.9 L; mac TIME_60 +0.7 L against −2.5 L; wbr TRAIL_25 +18.0 L against +15.3 L.

## 4. Forward value of holding, by state (`states.py`)
Each in-trade minute is bucketed by gain so far, drop from the peak and time of day. The forward value is the realised exit minus the current bid, as a percentage of the entry premium.
- **The sign flips between the halves.** At +30–100% the forward value is positive in H1 (an October trend regime) and negative in H2.
- **Only 1 of 48 buckets is negative in both halves.** It is "+100% or more, near the peak, 13:00–14:00" (10 trades), and the same state after 14:00 is +41% in H2. With 48 buckets, one such bucket is what chance gives.
- **There is no stationary exit state.** The best exit depends on whether the day trends, which is not known at the time (A-094, A-395/A-396).

## 5. Literature exits (A-479)
A research subagent searched the web and the literature. There is no peer-reviewed or out-of-sample test of exits for intraday long index-option trades. The relevant evidence:
- **Stops** (Kaminski & Lo 2014; Lo & Remorov 2017; Glynn & Iglehart 1995): a stop lowers expected return on a random walk. It helps only under momentum or a persistent regime, and a delayed trigger helps tight stops.
- **Intraday index momentum** (Gao et al. 2018; Baltussen et al. 2021): strong in the US, depends on dealer gamma, unverified for India.
- **NIFTY intraday volatility** follows a U-shape (Agarwalla & Pandey).
- **Long 0DTE options carry the largest volatility risk premium**, so buyers overpay for them (Dim, Eraker & Vilkov).
- **OI, PCR and writer-flip exits have no academic support** (Pan & Poteshman: only non-public opening-buy volume predicts).
- **Scaling out** has no evidence and is mechanically harmful on a right-skewed payoff.

It proposed rules that differ from what we had already tested. Screen result on the same minute paths (`.local/a478x/lit.py`):

| Rule | Trades changed | H1 | H2 | Total |
|---|---|---|---|---|
| Baseline obc trail recomputed (check of the screen) | 8 | +0.43 | −0.03 | +0.40 (noise floor) |
| L1 confirmed (delayed) trail trigger | 6 | +0.09 | −0.65 | −0.56 |
| L2 trail scaled by time-of-day volatility | 17 | −10.56 | −0.81 | −11.37 |
| L5 two-speed trail (15-min chandelier after 4 ATR) | 7 | −2.09 | −1.11 | −3.20 |
| L10 index trail + premium trail both | 6 | −2.92 | −0.99 | −3.90 |
| L3 tighten after the day's range is spent | 40 | −16.23 | −6.80 | −23.02 |
| L4 noise-boundary exit | 18 | −3.17 | −8.09 | −11.27 |
| L6 0DTE afternoon stall | 8 | −1.79 | +0.44 | −1.35 |
| L7 late-day momentum (hold to 15:25 or exit 15:00) | 13 | −0.03 | +0.63 | +0.61 |

None pass. L7 is the only rule that does not lose, and it sits inside the noise floor with H1 flat.

## Conclusion
- **All 54 exit variants fail**: 45 overlays, 8 literature rules (L1–L7, L10), and holding to the close.
- **On 34 tick days, the current exits are a local optimum for these entries.** The giveback (70.7 L) is mostly the cost of holding the runners that make the profit.
- **The money is lost on days that do not trend.** Early trades that never reach +10% (37 trades, −9.6 L) and the choice of which strategies take capital matter more than when trades end.
- **The scripts can be rerun as tick days accumulate.** With about 30 days, a rule that changes 2–3 runner days is noise.
