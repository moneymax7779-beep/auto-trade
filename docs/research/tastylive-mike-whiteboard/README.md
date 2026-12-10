# tastylive "Mike And His White Board" — review for auto-trade (6 Dec 2026)

Playlist: `PLPVve34yolHavcjic5FqJhvzKphZ-c2ac`, 121 videos, 27.9 h (`playlist.txt`). Auto-caption transcripts were
fetched for 119 of them (054 and 057 were rate-limited, both minor topics: tracking rolls and spread differences).
85 non-basic videos were read in full, in six batches. The per-video notes are in `notes/`. Each note gives the rules
and numbers with timestamps, the evidence offered, and whether the idea transfers to our system. The whiteboard frames
are in `screenshots/`.

**Skipped as basics or US-only:** 001–010 (calls, puts, value, strikes, expiration), 015, 016, 018, 024, 025
(assignment), 063–067, 074–079, 097–099 (covered and poor-man's covered calls and puts, naked short single legs),
114 (SPX settlement), 115 (IRA), 118 (dividends), 119 (stock drag), 121 (USO).

## What the course is

It teaches tastylive's premium-selling method on US stocks and ETFs at 30–45 DTE. The core rules are:
- Sell when IV rank is high.
- Sell strangles and condors at 16–20 delta (about 1 standard deviation).
- Take profit at 50 % of the credit (25–30 % on ATM structures).
- Manage or roll the position at 21 DTE.
- Stop out at 2× the credit.
- Risk 1–5 % of the account per trade.

**No video shows a backtest.** Three "internal studies" are cited but not shown:
- IV overstated historical volatility on 83 % of days since 1990 (029, 120).
- A 2× credit loss is the best stop (111).
- A theta/vega ratio of about 0.20 is the best (046).

Everything is framed from the seller's side. For a 0–4 DTE index-option **buyer**, gamma is our edge (trend-day
convexity), while the course treats gamma as a risk to avoid (041, 052).

## Verdict, idea by idea, against our own evidence

| # | Course idea (videos) | Transfer to us | Our evidence | Action |
|---|---|---|---|---|
| 1 | **Small size and many occurrences:** 1–2 % ideal, "3 % or less" at entry, 5 % hard cap per trade (020, 059, 060, 120) | **YES. The strongest point in the course** | Bar set (A-743, 2,694 trades on 434 days): median premium **₹97 K per trade on ₹5 L capital (≈19 %)**. Tick set (A-732): median ₹2.43 L. A-743 found the growth-optimal size is ≈ 0.19× today's; at today's size, compounding goes to 0. | The quarter-size branch already exists (`feature/quarter-size-risk` 201d2092, not deployed). Deploying it is your decision. The course's 3 % would be about 0.15× today's size, which matches A-743's 0.19×. |
| 2 | **Count independent occurrences, not trades:** correlated positions are one bet (038, 050, 113) | YES, as a test | NIFTY and SENSEX same-side entries on the same day are one exposure. Never tested as a cap. | Candidate test **T1** (below). |
| 3 | **Work fills at the mid; a buyer crossing the spread pays it twice** (017, 022, 023) | PARTIAL | Measured here (`spread_cost.py`, 177 tick-day trades): the median ATM half-spread is **0.12 %** of premium on both NIFTY and SENSEX. Crossing on entry and exit cost ₹1.0 L, which is **0.9 %** of the tick set's ₹1.08 Cr. On the out-of-sample bar set, the same 0.12 % per side would be ≈ ₹7.0 L, **≈ 15 % of its +₹46 L** (an estimate: bars have no bid/ask). Where the edge is thin, execution matters. | Candidate test **T2**: passive mid-price limits on non-urgent exits only. |
| 4 | IV overstates realised volatility, so buyers pay a premium (029, 120) | Background only | Consistent with A-177 (intraday ATM theta fairly priced) and A-515's secondary arm (+2.2 % of credit on 30-minute expiry sales, which disappears at 1 % slippage). | Nothing new. |
| 5 | Buy when IV rank is low and sell when it is high (031, 059) | NO for buyers | **A-313 FAIL, −₹13.7 L.** The biggest winners start in high-IV conditions (15 Oct obc +₹10 L at rank 94). | Do not adopt. |
| 6 | Debit verticals instead of naked longs; debit below intrinsic (068–073) | NO | **A-263 FAIL** (every spread arm below naked in both halves, for oba and obc). **A-613 FAIL** (−₹20.6 L on R1). A-234: debit spreads cost more than they save on 30–60 minute holds. A-026: one strike ITM was worse. | Do not adopt. Our money is on uncapped trend days. |
| 7 | Theta/vega/delta management, beta-weighting (039–052) | Mostly NO | Vega is small at 0–4 DTE (044/045). The put/call IV asymmetry (spot down, IV up) is real, but A-312's IV-collapse exit cut expiry winners (−₹9.5 L). | Nothing to build. |
| 8 | Short premium: 16Δ strangles, condors, iron fly, 50 % take, 21 DTE, 2× credit stop (080–093, 109–112) | Selling track only | **A-512** weekly IC with 50 % take: FAIL. **A-292/A-515** expiry ATM straddle: FAIL; the stop is the loser, at −₹1.19 L on stopped days vs +₹1.05 L on settled days, which contradicts the 2× credit stop. **A-293** iron fly: FAIL. **A-196** weekly strangle: positive in both years, but the CI includes 0. **A-516** overnight straddle: FAIL. | The faithful 45-DTE version **cannot be tested**. Our 2024-26 bars hold only the nearest weekly expiry for its last ~7 days at ATM ±~15 strikes, and our own capture records only the nearest expiry. |
| 9 | Zero-upside-risk structures: broken-wing butterfly, jade lizard, big lizard, where credit > spread width (094–107) | Selling track only, low prior | Not in the ledger. On expiry day, a "big lizard" is a short ATM straddle plus a far call wing. The straddle alone fails (A-515) and wings eat the credit (A-293). It loses on trend days, so it would hedge against the buying book's edge rather than add to it. | Optional **T3**, only if the selling track resumes. |
| 10 | Calendars and diagonals (070, 100, 101) | NO | Needs a second expiry, which we have no data for. | — |
| 11 | Rolling, assignment, covered positions, IRA, dividends | NO | US single-stock mechanics. | — |
| 12 | Don't revenge-trade the same underlying after a loss (110) | NO | A-790: whipsaw re-entry after a mac loss is profitable. | Do not adopt. |

## Bottom line

**As a source of strategies, the course is not worth adopting.** Every mechanical strategy it teaches that we can test
has already been tested in the ledger and failed or stayed inconclusive at 0–4 DTE: the IV-rank gate, debit verticals,
ITM strikes, short straddles, the iron fly, the iron condor with a 50 % take, and weekly strangles. Its core 45-DTE
rule set cannot be tested on our data. It also argues against the gamma convexity our profits come from.

It does have two disciplines that apply directly to us, plus one cheap test:
1. **Position size (#1).** It independently confirms A-743. We put ≈19 % of capital (out of sample) to ≈49 % (tick
   set) into one trade's premium, against the course's 3 % rule. This is the largest lever available and it is
   already built (quarter-size branch).
2. **Execution (#3).** Crossing the spread costs ≈1 % of profit on tick days but plausibly ≈15 % of the thin
   out-of-sample edge.
3. **Correlated exposure (#2).** NIFTY and SENSEX on the same side are one bet.

## Test results (6 Dec, registered first as A-797 / A-798)

- **T1 = A-797, PASS (screen) on bars, contradicted by ticks.** Out of sample (434 bar days), the 1,024 trades opened
  while the other index held the same side netted −₹2.4 L; the other 1,670 made all the money. Halving them lifts
  quarter-size growth from ×2.85 to ×3.90 (H1, H2 and without the best 5 days all better, H1 by a hair), and skipping
  them gives ×4.74. On the 42 tuned tick days the same trades made +₹56 L, half the profit. The next step is an engine
  replay, which needs a new risk key. That is the user's decision.
- **T2 = A-798, FAIL.** Mid-price exits lose −₹62 K against the ₹28 K half-spread they aim to save, and entries lose
  −₹1.07 L. Our signals fire while the option is moving, so passive orders miss exactly when price runs. Keep crossing.

## Candidate tests (as proposed before the results)

- **T1. Net same-side cap across NIFTY + SENSEX.** On the A-743/A-732 trades: when a new entry is on the same side as
  an open position in the other index, size it at 50 % or skip it. Report the per-day mean, sd and growth-optimal
  fraction against control, by halves and without the best 5 days. This changes which trades happen, so a screen
  first, then engine replays.
- **T2. Passive exits at the mid.** On tick days, for TIME, target and flat-by exits only (never stops), post a limit
  at the mid. Count it filled only if a later tick trades at or through it within 5 or 10 s; otherwise cross. Use
  `ticks/option` bid/ask and qty. Report the rupee saving and the cost of missed fills (adverse moves while waiting).
- **T3 (selling track, optional). Expiry-day big lizard.** At 12:00 (A-292's clock), sell the ATM straddle and buy the
  farthest call wing that keeps credit > width. Use A-515's frozen exits, then compare with A-515's straddle on the
  same samples.
