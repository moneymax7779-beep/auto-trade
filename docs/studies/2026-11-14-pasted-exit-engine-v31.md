# Pasted "paper-risk v31" exit & sizing engine: check against the 149-trade replay (A-405, 14 Nov 2026)

**Question.** Another assistant read `.local/screenshots/replay-v30-regime-a398-31-days/data/trades.{csv,json}`
(the live five, paper-risk v30, regime-a398, 31 own-capture tick days 28 Sep–12 Nov, +₹70.90 L) and proposed a
"paper-risk v31" engine: a +18 % breakeven ratchet, a 35 % scale-out at +40 % / +60 % (expiry), a 12 % / 18 %
trail from the peak, a −14 % / −22 % option stop with a 2-minute grace, a WALL_LOST 10-minute grace, a VIX ≥ 15.5
pre-09:45 lockout and 50 % size cut, obc off on 0-DTE, brtr one trade a day at ₹1 L, a 20-minute same-side
cool-down after a stop, and an ATM / 1-step-ITM moneyness guard. It claimed +₹6.69 L over the run (Model B) and
+₹4.21 L on the four worst days. Is any of it true?

Scripts and data: `.local/a405/` (`extract.py` pulls each position's per-minute bid path from `md.option_tick`,
`sim2.py` / `seq.py` the exact exit simulation, `sim.py` the entry-filter screen, `modelb.py` the reconstruction of
the pasted models, `paths.json` 149 trades / 11,210 minutes, `result.txt`). Read-only on the Mac DB. Nothing in the
engine or any config changed.

## 1. Its descriptive numbers are right; its reading of the engine is wrong

Every count in the paste (37 of 87 losers up +10 % first, 20 up +20 %, 30 of 67 stops later +20 %, per-strategy
peak-vs-realized, 86 % median capture for mac) is a copy of the file's own `summary.option_path` block and the
per-row fields. Recomputed from `trades.csv`: all match.

What the paste gets wrong about the system it is fixing:

| Claim | Fact |
|---|---|
| "brtr-v1 is stopped out on tiny −3 % to −6 % option ticks" → replace with a spot-structure stop | brtr-v1's STOP **is** an index-structure stop (the retest's extreme close); the 25 % premium stop is emergency only. Small option losses are what a stop just past the retest costs. |
| "obc-v13 has no profit-lock or breakeven" | obc-v13 has an ATR trail (arms +2 ATR, exits 3 ATR off the best close), a counter-burst exit and a structure / 2-ATR stop. A breakeven arm on it was A-348 v23a (neutral, no plateau, FAIL) and a ratchet v23b (−8.2 L). |
| WALL_LOST "fires on minor order-book flicker" | WALL_LOST is a 3-minute **close** back through the entry wall. |
| SENSEX-065 "82100 CE when spot was 82,127" as a deep-OTM loss | moneyness +27.6 pts: in the money. It lost because SENSEX went nowhere for 131 minutes on expiry (theta), which is what the 50 % premium stop is for. |
| NIFTY-034 lost from "OTM gamma" at −17.6 pts | It fell −42 % in 6 minutes because the index reversed through the stop; the option later printed +100 %. Direction, not moneyness. |
| "Enforce ATM or 1-step ITM on DTE ≤ 1 / VIX ≥ 15.5" | The three biggest trades of the run (SENSEX-027 +10.00 L, NIFTY-028 +8.46 L, SENSEX-011 +6.08 L = 35 % of the net) were all 0-DTE entries 20–46 pts **OTM**. The guard would have refused them or moved them into a lower-gamma strike. |
| "obc-v13 disabled on 0-DTE" | SENSEX-027, the single biggest trade (+10.00 L, 15 Oct), is obc on SENSEX expiry. The rule removes 8 trades worth +11.42 L. |

## 2. Its simulation: Model A reproduces, Model B is an oracle

The file holds, per trade, only the best / worst price and time, the worst before the best, and the after-exit
high / low with times. **It does not hold the path**, so no trailing stop can be simulated from it.

* **Model A** (+15 % breakeven, 50 % out at +25 %, rest at the actual exit): reconstructed from the summary fields
  = ₹53.65 L vs the pasted ₹53.45 L. Same method, same answer: it loses ₹17.3 L, as the paste itself reported.
* **Model B** (+₹6.69 L, "12 % peak trail"): not reproducible exactly. Every construction that beats the baseline
  sells the runner at 88 % of the **final** best price (all at 0.88 × best: ₹1.08 Cr; 50 % at +25 % and the rest at
  0.88 × best: ₹68.0 L; with a +25 % floor ₹69.8 L). A trail only exits at 88 % of the final peak if the option never
  pulled back 12 % from an earlier peak, which the file cannot show and the paths below show it did.
* The "four worst days" audit applies the rules only to the days they help. The same rules on the days they hurt
  (15 Oct, 13 Oct, 1 Oct) remove more than they save on 12 Nov, 27 Oct, 9 Nov and 28 Oct put together (section 4).

## 3. The exit rules on the real paths: every variant loses, in both halves, without its best day

Each position's bid per minute (lowest, highest, last of `bid_px[1]`) while open, from the own capture. Entry
unchanged; a rule may only exit earlier than the strategy did; fill = trigger − 1 % (risk v30's exit buffer),
costs re-scaled with turnover. Identity (actual exits replayed through the simulator) = ₹70,90,260 vs the run's
₹70,90,263. Three conventions: INTRABAR (peak on the minute high, trigger on the minute low; A-352 found the engine's
per-minute bid checks behave like this), SEQ (peak this minute, trigger only on a later minute's low: no
same-minute arm-and-fire), CLOSE (last bid only, the most lenient). Halves 28 Sep–21 Oct / 22 Oct–12 Nov.

| Rule (difference vs +₹70.90 L) | INTRABAR | SEQ | CLOSE | H1 / H2 (CLOSE) | losers helped / trades cut (CLOSE) |
|---|---|---|---|---|---|
| Breakeven lock, arm +15 %, stop entry +1.5 % | −36.54 L | −25.31 L | −11.39 L | −4.70 / −6.69 | 21 (+4.97 L) / 16 (−16.36 L) |
| **Breakeven lock, arm +18 %** (the paste's STEP B) | −32.31 L | −21.76 L | −10.83 L | −3.72 / −7.11 | 16 (+4.21 L) / 13 (−15.04 L) |
| Breakeven lock, arm +25 % | −7.63 L | −7.63 L | −8.54 L | −3.30 / −5.23 | 9 (+2.15 L) / 8 (−10.69 L) |
| Trail 12 % / 18 % from the peak once +25 %, alone | −40.65 L | −30.45 L | −24.32 L | −21.71 / −2.61 | 10 (+6.10 L) / 27 (−37.50 L) |
| BE18 + trail (STEP B + D) | −46.29 L | −37.76 L | −27.73 L | −22.11 / −5.62 | 17 (+8.15 L) / 29 (−41.48 L) |
| BE18 + 35 % out at +40 / +60, floor +15, no trail | −40.53 L | – | −23.87 L | −14.94 / −8.93 | 17 (+4.78 L) / 33 (−30.82 L) |
| BE18 + 35 % out + floor + trail (STEP B–D) | −46.74 L | – | −33.00 L | −26.84 / −6.16 | 17 (+8.17 L) / 34 (−46.50 L) |
| **The full v31 stack** (+ option stop −14 / −22 %, 2-min grace) | −53.45 L | – | −38.16 L | −30.34 / −7.82 | 23 (+7.70 L) / 41 (−50.63 L) |
| First paste: BE15 + 50 % at +25 % + 12 % trail ("Model B") | −53.69 L | – | −43.25 L | −35.86 / −7.39 | 22 (+10.22 L) / 38 (−57.77 L) |
| First paste: BE15 + 50 % at +25 %, no trail ("Model A") | −52.56 L | – | −33.61 L | −24.78 / −8.83 | 22 (+9.87 L) / 41 (−45.11 L) |

Without the single best day of each difference every figure is lower still (e.g. BE18 CLOSE −11.66 L). The
losers the ratchet saves are real (the 23 give-back trades: +7 to +12 L depending on the rule), but the same
lock sits under the runners' first pullback. Under BE18 (INTRABAR) the ten biggest cuts: SENSEX-027 +10.00 L →
+485, NIFTY-028 +8.46 L → +475, NIFTY-075 +4.19 L → +594, SENSEX-012 +4.00 L → +389, NIFTY-023 +3.42 L → +574,
SENSEX-042 +1.97 L → +516, SENSEX-040, SENSEX-041, NIFTY-021, SENSEX-015. NIFTY-028 (13 Oct wbr, +339 %) spent
its first nine minutes between −11 % and +21 %, crossing entry four times before the +81 % minute; SENSEX-012
(1 Oct etr, +207 %) touched +18 % in minute 4 and −10 % in minute 8. A lock at +18 % with a +1.5 % floor is a
rule to sell every expiry runner on its first dip.

Per strategy (CLOSE, BE18): obc −7.36 L, wbr −2.02 L, etr −1.11 L, brtr −0.78 L, mac +0.45 L. The only strategy
the lock helps is mac, which already exits at a 2R target and has a 60-minute time stop (A-311 tested a breakeven
on mac at 1R: stage 1 was in-sample, the forward test is still running, nothing changed).

## 4. The entry filters and sizing: exact from the trade list

Each rule applied to the 149 trades as listed (path effects, freed capital and the engine's capital refusals
ignored; A-396 showed the engine replay of such filters is worse than this screen because the freed capital
takes other trades).

| Rule | Net | vs run | H1 / H2 | removed (winners) |
|---|---|---|---|---|
| VIX_open ≥ 15.5 and entry < 09:45 lockout | 69.03 L | −1.87 L | 0 / −1.87 | 14 (4) |
| obc blocked on 0-DTE | 59.48 L | −11.42 L | −11.94 / +0.51 | 8 (4) |
| brtr one trade per index per day | 69.52 L | −1.38 L | −1.29 / −0.09 | 41 (9) |
| 20-min same-side cool-down after a STOP | 69.48 L | −1.42 L | +0.55 / −1.96 | 16 (4) |
| moneyness guard (OTM beyond −5 / −25 on DTE ≤ 1 or VIX ≥ 15.5) | 36.31 L | −34.59 L | −30.13 / −4.46 | 35 (17) |
| VIX_open ≥ 15.5 → half size | 66.52 L | −4.38 L | 0 / −4.38 | – |
| brtr budget ₹1 L (× 0.8) | 69.64 L | −1.26 L | −0.52 / −0.75 | – |
| **all seven together** | 30.30 L | −40.61 L | −31.87 / −8.74 | 79 (30) |

The moneyness guard as a removal overstates its cost (the engine would buy the ITM strike instead, a different
option whose path is not in the data), but the trades it touches are the run's profit: 17 winners, +34.6 L. VIX
≥ 15.5 at the open happened on no H1 day, so every VIX rule is fitted to the second half (A-396 G2 noted the same
flaw). The "four worst days" (12 Nov, 27 Oct, 9 Nov, 28 Oct: −4.55 L) are real; the rules that cut them cost
−40.6 L over the 31 days.

## 5. What the file does say about stops (descriptive, not a rule)

67 STOP exits: after the stop the option printed a higher price before a lower one in 40, a lower first in 27.
22 stops later printed +50 % vs entry (brtr 20). For brtr's 58 stops (−4.90 L): a −14 % option stop in place of
the index stop would fire later on 13 of them (they go on to ≤ −14 % before any high: −2.67 L instead of
−1.37 L); the other 45 later printed a higher price (+19.7 L at the impossible top, +12.2 L at brtr's 60 % median
capture, vs −3.53 L realized). The order "low first" is known; what a wider-stop trade then earns depends on the
exit, and brtr's exits are what A-351, A-352 and A-355 could not improve (v4, v5, v6, v9, v10 all FAIL on the same
days). This is the only part of the paste with a non-negative screen, and it needs an engine replay, not this file.

WALL_LOST grace (3 trades): NIFTY-035 went on to +221 % (the paste's example), NIFTY-026 to +22 % and then −99 %
(0-DTE), NIFTY-066 to +7 % and then −95 %. One of three.

Cross-index confluence: not computable from the file. Its two examples are NIFTY-026 (wbr PE on 13 Oct, +0.9 %)
and NIFTY-073 (mac PE on 5 Nov, a +1.74 % gap-up day, −52.8 K); two trades are not a rule.

## 6. Prior evidence in the ledger on the same ideas

| Pasted rule | Already tested | Result |
|---|---|---|
| Breakeven lock / profit lock | A-059 (etr-v7), A-124 (ma-cross lock), A-264 (obc exits), A-276 (gap-fade), A-311 (mac 1R BE), A-348 v23a (obc BE 2 ATR) | A-124 FAIL, A-264 none helps both halves, A-276 FAIL, A-348 FAIL (no plateau), A-311 forward test open |
| Partial scale-out | A-264 (half off at +1R: −4.28 / −14.08 L), A-315 (book half at a level), A-351 | FAIL |
| Trail from the peak (MFE ratchet) | A-352 brtr-v9 / v10 (+25 % arm, keep 50 %), A-348 v23b, A-351 v6 | FAIL in both halves |
| Stop-distance sizing / wider stop at smaller size | A-298 (oba caps), A-376 (R3 / R5 / R8) | FAIL; at equal risk earns less |
| VIX lockout / VIX size cut | A-380 (wbr VIX pause), A-394, A-396 G2 (−2.89 L) | FAIL |
| Cool-down after a loss | A-072 (PASS on 2 cases), A-102 (all days: FAIL) | FAIL |
| One trade a day / re-entry block | A-403 (fill-confirmed re-signal: FAIL the other way: refusals protective) | – |
| Entry-time / VIX / moneyness filters | A-357 (no entry feature beats shuffled outcomes), A-389 (every filter removes profit) | – |

## Verdict

The paste's statistics are the file's own and are correct. Its diagnosis is wrong on the mechanics (brtr's stop,
obc's trail, WALL_LOST, SENSEX-065's moneyness) and its headline simulation is not possible from the file it had:
Model B sells at a share of a peak that is only known afterwards. On the real minute-bid paths the +18 % breakeven
ratchet alone costs ₹10.8–32.3 L of the run's ₹70.9 L, the full "v31" stack ₹38–53 L, and the entry filters a
further ₹40.6 L; every variant loses in both halves and without its best day, because the rules sit under the first
pullback of the 0-DTE runners that are 46 % of the net (top five trades). This set earns on a few large convex
winners; everything that protects the losers early sells those winners. The only residue with a non-negative screen
is a wider brtr stop, which prior brtr exit tests argue against and which only an engine replay could settle.
Nothing to build; keep risk v19 / the live files as they are.
