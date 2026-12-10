# A-512 — Weekly NIFTY iron condor, with and without an IV-over-RV gate (20 Nov 2026)

The user asked for this on 20 Nov ("Register it"), after the selling review. The test was registered in
`docs/EXPERIMENT-LEDGER.md` before the script ran. The script is
`docs/studies/2026-11-20-a512-weekly-iron-condor.py` (run copy and outputs in `.local/a512/`).

**FAIL.** Neither arm passes:
- **Without the gate:** design (Oct 2024 – Sep 2025) +₹644; validation (Oct 2025 – Sep 2026) **−₹10,091** on one
  lot.
- **With the volatility gate:** both years negative.
- The gate helped in the design year and hurt in validation.

## The book

Each week, from the first session after the previous NIFTY expiry, at 09:50:
- Sell the CE and the PE whose price is nearest ₹30. This is the same pick as A-196.
- Buy wings 200 points further out.
- Buy the whole book back when it is worth half the credit received. Otherwise hold it to expiry.
- No adjustments and no stop.
- Costs: 1 % of the premium per order per leg (at least ₹0.05 a unit), on 1 lot of 65.

**The gate:** sell only when the ATM straddle's implied volatility, divided by the last 20 sessions' realized
volatility, is above the median of all earlier weeks.

What a typical book looked like:

| Item | Median |
|---|---|
| Credit | 34.9 points: shorts 60.0, minus wings 25.2. The wings cost about 42 % of what the shorts bring in |
| Short strikes | About 1.5–2 % out of the money |
| Maximum loss per book | ₹10,712 a lot |

## Results (₹ per cycle, 1 lot)

| Arm | Period | Cycles | Total | Mean | Won | Worst | 95 % CI of mean |
|---|---|---|---|---|---|---|---|
| IC-all | Design | 32 | +644 | +20 | 29 | −10,881 (exp 30 Sep 2025) | [−1,186, +1,035] |
| IC-all | Validation | 35 | **−10,091** | −288 | 30 | −11,343 (exp 2 Mar 2026) | [−1,577, +795] |
| IC-gate | Design | 10 | −1,279 | −128 | 9 | −10,881 | [−2,534, +1,102] |
| IC-gate | Validation | 13 | −5,185 | −399 | 11 | −10,877 | [−2,748, +1,301] |

**The shape of it:**
- Winners average about +₹1,100, and 59 of 67 books hit the half-credit take.
- The losers hit almost the full maximum loss. The four worst were −₹10.9K to −₹11.3K, and in each one NIFTY closed
  through a short strike at expiry (checked against the index).
- **One loss wipes out about ten wins.**

**The gate:** IV/RV had a median of 1.02 (range 0.58–2.05), so implied was rarely far above realized. On the same
weeks (those with at least 8 earlier weeks):

| Period | Gate on | All weeks | Gate off |
|---|---|---|---|
| Design | −₹128 | −₹309 | −₹439 |
| Validation | −₹399 | −₹288 | −₹223 |

**Descriptive arms (not judged):**

| Arm | Design | Validation | Worst week |
|---|---|---|---|
| Iron condor held to expiry (no take) | +₹13,152 | −₹18,619 | −₹10.9K / −₹11.3K |
| Naked strangle, same picks, 50 % take | +₹16,962 | +₹13,760 | −₹22,031 / −₹18,628 |

## The data gap, and why the verdict holds anyway

**34 of 101 weeks could not be priced.** `hist.candle` stores only about ±700–1,400 points of strikes per expiry,
so the wing 200 points beyond a ₹30 short is often missing. For example, the 31 Oct 2024 expiry has only 23,600 to
25,100.

**The skipped weeks were mostly good weeks for sellers.** Priced as naked strangles, they made +₹62,898 and 31 of 32
won. (A few of those picks were edge strikes, not ₹30.) So the skip biases this test against the iron condor.

**Why the verdict still holds:** even if every skipped week had been the period's *best* iron-condor week, the
validation CI would be [−₹532, +₹1,223]. That still includes zero, so the result fails criterion (2) either way.

To settle it cleanly, the missing far strikes would have to be fetched from Upstox, and the wider history may not be
available.

## What this means

- **Wings do what they promise:** the worst week drops from −₹18–22K (naked) to −₹11K.
- **But they cost about 42 % of the credit.** The weeks that hurt are ~2 % weekly moves, which go straight through
  shorts placed only ~1.5–2 % away.
- What remains is a strategy that wins nine times in ten and gives it all back on the tenth. Its average is
  indistinguishable from zero in both years.
- **The IV/RV gate is not a usable filter here.** The implied-over-realized gap on NIFTY weeklies was about 1.0 at
  the median, not the comfortable premium the textbook story assumes.
- **Nothing goes to PAPER-SELL from this test.**
- The frozen forward tracker A-197 (naked strangle with adjustments) is unchanged and still reads at 20 cycles.
