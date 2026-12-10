# A-495 — directional credit spread at support / resistance (course idea C8): FAIL

19 Nov 2026. The user asked: "register C8 and test it". The rule was registered in `docs/EXPERIMENT-LEDGER.md`
(A-495) before any data was read, and was run once. The script, logs and per-book output are in `.local/a495/`.

## Where the idea comes from

"The Complete Options Trading Course" (Udemy 1949606) teaches two credit spreads for monthly US stock options:
- **Bull put spread** (L13): sell an OTM put below support, in an uptrend or at the bottom of a range.
- **Bear call spread** (L17): sell an OTM call above resistance, in a downtrend.

The course gives no intraday or index numbers. To test it on our data I translated it into the rules below; every
threshold is mine. Course notes: `docs/research/udemy/complete-options-trading-course.md` (C8).

Prior tests were checked first:
- A-177 (intraday iron fly): FAIL.
- A-204 (daily-income strangle): FAIL.
- A-292 (expiry straddle): PASS, weak.

All three are non-directional. No directional credit spread had been tested.

## Rule (as registered)

| Part | Rule |
|---|---|
| Days | 35 own-capture tick days, 28 Sep – 18 Nov 2026. NIFTY and SENSEX, nearest expiry with quotes (0-DTE on expiry days). |
| Side | Previous daily close vs the mean of the last 20 daily closes. Above → sell a put spread; below → sell a call spread. |
| At support | S = the lowest 1-min close since 09:15. Entry at the first 5-min boundary close (10:00–13:00) where: S was set ≥ 15 min earlier; the close is above S and within 0.25 % of it; the close is above the close 5 min earlier. Mirror for resistance. |
| Strikes | Short strike 0.25 % beyond the level. Width: NIFTY 100, SENSEX 300. |
| Entry prices | Sell at the bid, buy at the ask. |
| Size | 2 lots per leg (the sell-risk v1 cap). Lot size read from the contract's ticks. |
| Exits (first of) | 1. Index closes beyond the level. 2. Loss ≥ 50 % of max loss. 3. Cost to close ≤ 50 % of the credit. 4. 15:15, or settle on expiry day. |
| Costs | max(0.75 %, ₹0.10) per unit per leg and side. |
| Pass | n ≥ 30, net > 0, PF ≥ 1.2, both halves > 0. |

## Result

| Slice | Books | Net after costs | PF | Won |
|---|---|---|---|---|
| **All** | **46** | **−₹17,613** | **0.47** | 12 |
| H1 (28 Sep – 23 Oct) | 23 | −₹6,781 | 0.52 | 6 |
| H2 (26 Oct – 18 Nov) | 23 | −₹10,832 | 0.44 | 6 |
| NIFTY | 23 | −₹8,140 | 0.54 | 6 |
| SENSEX | 23 | −₹9,473 | 0.40 | 6 |
| Put spreads (uptrend) | 27 | −₹15,306 | 0.32 | 6 |
| Call spreads (downtrend) | 19 | −₹2,307 | 0.79 | 6 |
| 0-DTE (expiry day) | 10 | −₹1,376 | 0.71 | 4 |
| Other days | 36 | −₹16,237 | 0.43 | 8 |

The per-book range was −₹1,632 to +₹2,416. In total that is −205 % of max loss, about −4.5 % a book.

Exits:
- **34 of 46 were the level break.** The index closed beyond the session low (or high) that the spread was sold behind,
  between 1 minute and about 3 hours after entry.
- 9 hit the target.
- 3 were closed at 15:15.

**FAIL**: net is below 0, PF is below 1.2, and both halves are negative.

**Spot check against raw ticks** (4 Nov, NIFTY 23700/23600 PE, expiry 9 Nov):
- 11:19: 23700 bid 123.05, 23600 ask 89.80 → credit 33.25.
- 11:36: 23700 ask 159.35, 23600 bid 117.70 → cost to close 41.65.
- Net with costs: −12.07 points × 130 = −₹1,570. This is what the script reports.

**Descriptive arm** (registered, not judged): enter at the 10:00 close every day, with no at-support condition.
- 70 books, −₹20,092, PF 0.57.
- H1 +₹2,802, H2 −₹22,894.
- 42 of 70 exits were the level break.

## Reading

- The course's credit spreads rest on one premise: the level holds, or the stock stays above support until expiry.
  Intraday session extremes on NIFTY/SENSEX do not hold often enough. Three in four books saw the index make a new
  extreme past the sold level. This agrees with A-315, which found that support/resistance levels hold no better than
  placebo levels.
- A spread that takes profit at 50 % of its credit earns only 10–40 % of its max loss on a win, so a 26 % hit rate
  cannot pay for the level stops.
- The uptrend side (put spreads) was the worst: PF 0.32. During Oct–Nov the index rose strongly (NIFTY ~22,600 →
  25,200), yet pullbacks to the session low kept breaking it before resuming.
- These are post-hoc observations and not tested:
  - The call-spread side was nearly flat (PF 0.79; the 10:00 arm PF 1.05).
  - Dropping the level stop would be a different hypothesis.
  - Neither is claimed. Each would need its own registration on new days.

Nothing from this rule goes to the PAPER-SELL account.
