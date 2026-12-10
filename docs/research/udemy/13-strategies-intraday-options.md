# Udemy — "13 Strategies for Intraday & options" — full review

Course id 5498250, 34 lectures. First triage 24 Oct 2026 (explanation lectures only); **full review 20 Nov 2026**.
Base URL `https://www.udemy.com/course/13-strategies-for-intraday-options/learn/lecture/<id>`.

## How it was read (exact coverage)

- **Transcripts:** the English captions of **all 34 lectures**, read in full: intro, risk / psychology, 13 explanation
  lectures, 13 backtesting lectures and the summary.
- **Video frames:** 13 frames from 6 of the 13 backtesting lectures, chosen to check the chart timeframe and the
  result slides:
  - S2 (3 frames)
  - S4 (3)
  - S6 (2)
  - S8 (2)
  - S10 (2)
  - S13 (1)
- **Not checked:** the example charts frame by frame. The chart walk-throughs were read only through the
  transcript. No frames are saved in the repo (it is public).
- **What the frames confirm:**
  - The charts are TradingView NIFTY 50 / NIFTY BANK on **5-minute** bars. S10 uses 1-minute bars.
  - Every "result" is a typed slide, and the slides match what he says.
  - The Windows clock in the recordings reads 21 Jul – 9 Aug 2023. The example days (Jun – Aug 2023) are the weeks
    just before each recording.

## What the course is

Thirteen retail chart rules, each taught in two parts:
- an explanation lecture;
- a "backtesting" lecture that walks through winning example charts and ends with a typed accuracy slide and a
  rating out of 10.

He says it plainly twice:
- S1: "I'm going to share only those charts where this strategy has worked really well … not only this strategy
  but all strategies".
- S5: "I am going to show you only those charts where this particular strategy has worked".

**So no example in the course is evidence.** The only numbers are the end-of-lecture slides:
- no rupee P&L (except one hypothetical);
- no R multiples, costs, dates, trade lists or option prices;
- for most strategies the target is not even defined, so a "win %" has no meaning without one.

The conclusion lecture says "90 % of traders are in loss" and disclaims responsibility for losses.

## The 13 strategies, his numbers, and what our ledger already says

All are on 5-minute charts unless marked. "OSE" means the 3-candle sequence used by strategies 2, 3 and 7:
- **opening candle:** a candle closes across the line(s);
- **signal candle:** the next candle breaks the opening candle's high (low);
- **entry candle:** the next candle breaks the signal candle's high (low);
- if the other side breaks first, there is no trade.

| # | Rule as taught | Stop / target | His result (slide) | Rating | Our evidence |
|---|---|---|---|---|---|
| 1 | **15-min ORB**: range of the 09:15–09:30 candles. Beginner entry: the candle after the breakout candle breaks it. Advanced entry: a retest of the broken edge (always when the breakout candle is big) | Stop: breakout candle extreme. Target: none | 100 trades (index + stocks): 58 % profit / 42 % stop | 6 | A-082 ORB FAIL in the set; A-414 (ORB / compression / level rules on 2024–25 bars, real option bars) all lose; A-500 plain 5-min ORB +0.017 % of index per trade on 2024–26 bars, below the 0.10 % cost hurdle. The retest entry is break-retest = **brtr-v1, already live** |
| 2 | **VWAP + OSE**; entry "close to VWAP" (not quantified) | Stop: a candle back across VWAP. Target: none | 100 trades: 48 target / 34 stop / 18 neither | 7 | **A-212 FAIL** (24 Oct, this exact rule on 2 years of NIFTY bars with option prices: ~1 bp of index move per trade; both exit arms lose Jul–Dec 2025; CIs include 0). A-079 VWAP-side cross FAIL |
| 3 | **VWAP + VWMA(21) + OSE**, only when VWAP and VWMA are close or touching ("1–2 times in 10–15 sessions") | Stop: opening candle extreme. Target: none | "around 60 %", index only, no count | 8 | Same family as A-212; the extra condition only makes it rarer. Not tested separately |
| 4 | **McGinley Dynamic 35/50/70**: long only with MD35 above both, short mirrored. Enter when price breaks back through MD35 after a reaction at the lines, close to MD35; re-enter on each retest | Stop: candle through all three / MD70 | **20 days of index: 9 target / 11 stop.** The +₹1,600 he shows is a hand-drawn hypothetical with ₹100 risk and ₹300 profit (1:3), not a measured result | 7 | MA-trend family (mac live; mac anatomy A-332, filters A-381). 9/20 with an assumed 1:3 is not a measurement |
| 5 | **Bollinger Band + ADX > 25**, counter-trend: two-candle reversal at a band, enter on the break, target the other band | Stop: none stated | ~48 % index, ~60 % stocks, no count. He does not use it himself ("lots of false signals") | 6.5 | A-391 sweep-reversal FAIL, A-419 range fade FAIL (−₹57K). Counter-trend on the index has failed every time we tried it |
| 6 | **"6C"**: high / low of the 6th candle (09:40–09:45). The candle after the breakout candle breaks it (skip if the breakout candle is big) | Stop: other side of the 6th candle. Target: none | "around 60 %", no count | **9** (his favourite) | A one-bar ORB at 09:40. Same family as rows 1 / 11; the ORB family is sub-cost or losing on 2024–25 bars (A-414, A-500) |
| 7 | **VWAP + EMA10 + EMA20 + OSE** | Stop: signal or opening candle extreme. Target: a fixed rupee amount or a prior swing / day high-low | one month, ~54 %, no count | 7.5 | A-212 / A-079 family |
| 8 | **Demand / supply**: prior-day S/R zones touched ≥ 2 times; next day, trade the retest of a broken zone (gap = "invisible candle") | Stop / target: a fixed rupee amount | **60 index charts: 24 good profit, 13 small profit, 23 stop.** He calls it 40 % | 5 | brtr-v1 / sbr already mechanise break-retest. A-315 / A-316: S/R levels hold no better than placebo. A-400 prior-day levels −₹5.7L (post hoc) |
| 9 | **CPR** (pivot = (H+L+C)/3, BC = (H+L)/2, TC = 2·pivot − BC): narrow CPR = trend day, wide = range. Entry: a bodyless doji (or a hammer) that opens and closes on the TC / BC line, then a break of its high / low | Stop: the central line. Target: none | no number ("very few trades") | 7 | **A-511 FAIL** (20 Nov): on 1,234 NIFTY / SENSEX index-days (Apr 2024 – Oct 2026), narrow CPR is not more often a trend day (−1.1 pp vs wide, CI [−9.9, +8.0]; 2024 −8.0, 2025 −4.2, 2026 +9.5 pp). Narrow-CPR days are slightly smaller days |
| 10 | **SMA 5/8/13 scalp, 1-min**: close beyond all three, break of that candle | Target = quantity × ₹10 (10 points), stop = half; hold ≤ 10 min | ~44 % (index; spoken count garbled) | 6 | 10-point option scalps sit inside spread and slippage. A-383 / A-384 closed the minute-flow family |
| 11a | **"12 PM"**: the 6C rule on the 12:00 candle; "only on trending days" | Stop: breakout or 12:00 candle extreme | "~70 % on trending days"; on sideways days "most of the time my stop loss got hit" | 8 | The 70 % is conditioned on knowing the day type afterwards. A-411: profit lives on trend days, which can't be told in advance (A-094 regime model FAIL) |
| 11b | **EMA 20 + 35**: close beyond both after a fresh cross; skip big breakout candles | Stop: breakout candle extreme | one month, ~60 %, no count | 7 | MA-trend family (mac live) |
| 12 | **"Algo 1"**: third-party TradingView scripts "Linear Regression Candles" (smoothing 7) and "Bot Alerts" (key 2, period 1). Signal + close beyond the linreg line, break entry | Stop: that candle. Exit: a close back through the line | no number | 7 | Not reproducible from the course (closed formulas). Trades on a smoothed synthetic chart, not price |
| 13 | **"Algo 2"**: Chandelier Exit (1, 2) signal + close beyond ZLSMA(50), entry close to ZLSMA | Stop: that candle. Exit: a close back through ZLSMA | **24 index charts: stop hit on 13**; "late signals" | 5 | A chandelier trailing exit failed for ma-cross in A-220 (V5 chandelier −₹14.3L over the test) |

Strategies 1–9 are on 5-minute charts; he says so at the start of strategy 10 ("on all the strategies which we
discussed earlier the time frame was of five minutes"), and the frames show it.

## Verdict

- **Nothing in this course is new to the system, and nothing should be implemented.**
- Seven of the 13 are forms we have already tested and failed, or already run live:
  - ORB (rows 1, 6, 11a);
  - VWAP candle sequences (rows 2, 3, 7);
  - break-retest of levels (row 8).
- The lecture the user linked (strategy 2, VWAP) is **A-212**, registered and run on 24 Oct on two years of NIFTY bars
  with option prices: **FAIL**. Its index move is about 1 bp per trade, which spread and premium cost absorb.
- The course's own numbers do not support it either:
  - the only counted results are 9/20 (S4), 24+13 / 60 (S8), 11/24 (S13) and 48/34/18 of 100 (S2);
  - none comes with a target size, so expectancy cannot be computed;
  - the one rupee figure (S4, +₹1,600) assumes a 1:3 payoff he never measured.
- **CPR (row 9), the one idea that was untested, was registered and run on 20 Nov as A-511: FAIL.**
  - "Narrow CPR → trend day" does not hold on 1,234 NIFTY / SENSEX index-days.
  - Width = prior range × |2 · close location − 1| / 3, so a narrow CPR is a narrow prior day or a mid-range prior
    close. This corrects the earlier version of this note, which said only "a narrow prior day".
  - Study: `docs/studies/2026-11-20-a511-cpr-width.md`.
- The doji-at-TC/BC entry was not tested. It relies on the CPR lines acting as levels, which A-315 / A-316 found no
  better than placebo for prior-day levels.
- **The course is closed.**
