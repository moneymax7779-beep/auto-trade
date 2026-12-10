# A-842: the pasted BANKNIFTY options-buying engine spec, screened on BANKNIFTY tick days

8–9 Dec 2026. Ledger rows: A-842, addenda 1–3, result. Code and output: `.local/a842/`.

## The question

The user pasted a full spec for a BANKNIFTY options-buying engine with three modules: `BNK_ORB_RETEST`,
`BNK_VWAP_PULLBACK` and `BNK_SWEEP_RECLAIM`. It also has a 14-stock weighted bank-breadth gate, futures RVOL and VWAP,
an ER/RV regime, a delta-0.55 monthly contract, R-based exits and an 8-bar time stop. The ask was: implement the
winning strategies, tweak them, and test them on tick days.

The spec's own first gate is a replay with real option quotes. The test below runs exactly that gate, before any
Java code is written.

## Data

- 36 own-capture BANKNIFTY days, 15 Oct – 8 Dec 2026.
- The capture holds only the current monthly expiry. Six days had fewer than 3 sessions to expiry, so they had no
  eligible contract and were skipped, as the spec requires. That leaves 30 eligible days.
- The first 5 days are DATA_HOLD, because RVOL and the RV medians need 5 earlier sessions. That leaves 25 tradable days.
- Real minute quotes: buy at the ask + ₹0.05, sell at the bid − ₹0.05. Full statutory costs.
- Breadth uses all 14 constituents with the capture's `weight_pct`.

## Results (per 1 lot, after costs)

| Book | Trades | Net | Per trade | PF | H1 | H2 | Without best 3 days |
|---|---|---|---|---|---|---|---|
| ORB retest (spec) | 0 | – | – | – | – | – | – |
| VWAP pullback | 32 | −₹11,155 | −₹349 | 0.58 | +₹4,578 | −₹15,733 | −₹21,903 |
| Sweep-reclaim | 16 | −₹12,112 | −₹757 | 0.13 | −₹8,256 | −₹3,856 | −₹12,648 |
| Combined | 46 | −₹24,103 | −₹524 | 0.41 | −₹3,978 | −₹20,125 | −₹32,450 |

- Gross is already negative before costs: −₹395 a trade, against ₹129 of costs.
- Stressed fills (1 minute later) give −₹14,535 combined. Severe fills give −₹25,641.
- The 8-bar time stop is the most common exit: 34 of 46 trades.

### Why the ORB module never trades

The spec skips the day when the opening-range width is more than 1.5 × ATR14 of 5-minute bars. On these days the
15-minute range is 2.1–9.0 × that ATR, median 3.7 ×, so the filter rejects every normal day.

I also tried a fairer reading, ORB-W, which skips only when the width is more than 1.5 × its own 20-day median. It
gives one trade (−₹735). The breadth ≥ 0.60 gate then blocks 238 breakout checks.

### What each gate contributes (ablations, combined book)

| Arm | Net |
|---|---|
| Spec | −₹24,103 |
| Without breadth | −₹21,698 |
| Without RVOL | −₹38,904 |
| Without VWAP | −₹30,446 |
| Without regime | same as spec (never bound) |
| Without retest | same as spec (never bound) |
| Without time stop | −₹36,681 |

The breadth gate cuts trades but does not add an edge.

### The spec's sizing never allows a trade at ₹2–5 L

- With a 25 % premium floor, R per lot is ₹4,360–13,023 (median ₹7,294). A monthly lot is 30 × ₹570–1,714.
- The risk budget is ₹500 at ₹2 L and ₹1,250 at ₹5 L, so 0 of 46 trades get even one lot.
- One lot at 0.25 % risk needs about ₹29 L of equity.

### Direction check and exit tweaks

Index move in the signal's direction, in basis points, with day-clustered 95 % CIs:

- **VWAP pullback:** +6.3 bp at 30 min [+0.2, +13.4], about 0 at the other horizons.
- **Sweep-reclaim:** −6.3 bp at 15 min [−11.9, −1.0]. Sweeps continue, as A-759 found on bars.

I looked at 20 cells, so one CI clear of zero is what chance alone would give. The exit tweaks below were chosen
after seeing this table, so none of them could be promoted on these days.

| Arm | Trades | Net | PF | Without best 3 days | Stressed | Verdict |
|---|---|---|---|---|---|---|
| VWP-T30 (30-min exit, stops kept) | 32 | −₹5,246 | 0.82 | −₹19,810 | −₹6,284 | FAIL |
| VWP-T30P (plain 30-min exit) | 33 | +₹6,705 | 1.29 | −₹7,860 | +₹10,908, but H1 −₹370 | FAIL |
| SWP-R15 (trade with the sweep, 15 min) | 16 | +₹3,459 | 1.53 | −₹4,412 | −₹1,391 | FAIL |

## Verdict

FAIL on every strategy and every arm. Nothing goes on to bar days, Java modules or PAPER. This matches the earlier
NIFTY/SENSEX results for the same families:

- ORB: A-840
- EMA/VWAP pullback: A-839
- Sweep-reclaim: A-759

The new ingredient, the bank-breadth gate, did not change that.

## Spot check

On 4 Dec at 10:02 the VWAP-pullback CE 63400 bought at ₹1,270 lost 19 %. BANKNIFTY fell 455 points in the 10:03
minute (63,354 → 62,899) through the spot stop, then recovered fully by 10:15. The quote path is real, and the
stop did what the spec says.
