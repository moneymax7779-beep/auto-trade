# swr (1-hour sweep + reclaim) logic review — entry and exit (A-759)

3 Dec 2026, descriptive, no new replay. User: "Please review the logic rules, do some deep research, entry and exit".
Inputs: `SweepReclaim.java` (worktree auto-trade-a751), the A-752 debug logs (swr-v1 on the 174 bar days: 884 sweeps,
345 CISDs, 230 retests, 99 entries; swr-v2 on the tick and bar trade days), the index path from `trade.decision`,
true 1-minute Upstox OHLC from `hist.candle`. Scripts: `.local/a753/` (`truebars.py`, `events.py`, `evstats.py`).
Index outcomes ignore option P&L (A-754 showed that gap can flip a result); they answer "is there a directional edge".

## 1. Does the code do what the rule says? Yes.

| Rule | Code | Check |
|---|---|---|
| 1-hour levels, 09:15-based, last completed hour | `levelsHour` = last hour completed before each 5-min candle | OK |
| Sweep: 5-min low below the hour low, close back above | `b.low < h.low && b.close > h.low`, each level once per hour | OK |
| CISD = open of the opposite-coloured run into the sweep | `runOpen()` (ICT definition) | OK |
| Retest entry at the CISD level within 30 min | first minute close at/through CISD | OK (fills at the close, not a limit at the level) |
| Stop sweep extreme ± 0.25 ATR, target hour opposite level − 0.25 ATR, rr ≥ 2 | as written | OK |
| Candles from minute closes (wicks inside a minute unseen) | known limit | **Not material**: vs true 1-min OHLC the hour level and sweep extreme differ by a median 0.00 ATR on 88 bar trades (0.01 on the two tick trades with Upstox bars); 5 of 88 were not true sweeps, 6 of 88 stops sat inside the true wick |

No implementation bug found. The losses come from the rules, not the code.

## 2. Entry: where the rule loses (174 bar days, every setup, index only)

Outcome = index reaches the 1-hour opposite level before a close beyond the sweep extreme, then the 15:15 move.

| Entry point | n | target first | extreme first | mean move to exit |
|---|---|---|---|---|
| Sweep candle close (all sweeps) | 884 | 14 % | 70 % | −0.006 % |
| … sweeps that never got a CISD | 539 | 5 % | **85 %** | −0.042 % |
| CISD close | 345 | 30 % | 42 % | −0.023 % |
| … CISD, price never came back (no retest) | 115 | **51 %** | 17 % | +0.056 % |
| … CISD, then the retest | 230 | 20 % | 55 % | −0.063 % |
| Retest, taken (rr ≥ 2) = v1/v2 entries | 99 | **12 %** | **75 %** | −0.027 % |
| Retest, dropped for rr < 2 | 102 | 25 % | 44 % | −0.033 % |

Findings:

1. **No entry point in the chain has a directional edge** (every mean move is about zero or below).
2. **A bare sweep is a continuation signal**: 85 % of sweeps without a CISD break the sweep extreme. A run beyond a
   1-hour level usually keeps going.
3. **The CISD filter is real but the retest throws it away (adverse selection).** Strong reversals do not come back to
   the CISD level (51 % reach the target); the ones that do come back are the weakening ones (20 %). Waiting for a better
   price picks the losers (same as A-656).
4. **The video's 1:2 minimum selects the worst trades.** At the retest, rr is high when the price has fallen back near the
   sweep extreme (risk small), i.e. when the reclaim is failing: rr ≥ 2 taken 12 % / 75 %, rr < 2 dropped 25 % / 44 %;
   rr ≥ 5: 7 % / 83 %; risk < 0.75 ATR: 5 % / 81 %. Same on trades: rr ≥ 5 won 2 of 25 on bars, 1 of 3 on ticks.
5. Faster is better (sweep → retest < 15 min: 24 % target first vs 8 % at 15–25 min), but even that bucket's mean
   move is +0.005 %, about zero.
6. NIFTY and SENSEX fire the same signal together often (37 of 88 bar trades): one bet at double size (19 Nov lost both).

## 3. Exit: tested exhaustively, none fixes it

A-752 (target variants, trail 30/30, VWAP trail, wider premium stop, profit lock, time stop), A-754 (wider index stop),
A-755 (breakeven at +1R), A-756 (index trail after +2R). On ticks only "no target, hold to the stop or 15:15" (v2)
beat v1, and it came from two trend days (13 Oct, 11 Nov); on the bar days it lost 2.9 L more than v1. With no entry
edge an exit only reshapes the same coin flips: tighter exits cut the rare runners, looser ones enlarge the losers.
Option-side notes: the 25 % premium stop sometimes fires before the index stop (29 Oct, 19 Nov); holding a 0DTE
ATM option to 15:15 pays full theta.

## 4. Outside evidence

* Our own: level fades A-038/A-039, A-391, A-733 (sweep + reclaim of ORH/ORL/PDH/PDL) all failed; A-315 (S/R levels hold
  no better than placebo); swing-zones study (turns do not cluster at levels); A-656 (waiting for a better price loses).
* Order-flow literature: Osler (Journal of Finance 2003; J. of International Money and Finance 2005) found stop-loss
  orders cluster just beyond obvious levels and, when hit, propagate the move (price cascades), while reversals come
  from take-profit orders resting at the level. That matches finding 2: running a 1-hour low usually extends the move.

## 5. Verdict and options

swr as specified has no entry edge on 18 months of bars; v2's tick profit is two trend days. Recommendation: **retire
swr from live consideration** (code stays, off). If a further test is wanted, the only data-led variant is the opposite of
the video's entry: enter on the CISD close (no retest), skip the 1:2 filter, require risk ≥ 1.5 ATR — registered first,
judged on unseen 2026 Jan–Sep bar days. Its expected value from this data is still about zero, so a FAIL is the likely
outcome.
