# Overnight loss loop, 16–17 Nov 2026 (A-471 – A-473)

The user's request (16 Nov ~23:59, before sleeping): find the strategy that loses most on the losing days, study its data, research the web, build, run on the loss days and then on the tick days, and repeat. The aim was "never a losing day". Everything below is a PAPER replay on own-capture tick days, in the A-458 / A-470 setup: etr b375000, mac-v34, obc and wbr on ₹3.75 L, plus sbr-v21 on its own ₹1.25 L, risk v42, features v15 and base fills. Nothing is deployed or committed.

## Cycle 1: oi-burst-cross (obc)
- **Step 1.** On A-470's 9 losing days, obc lost ₹3.85 L gross across 12 trades. That is the most of any strategy; mac was next at ₹1.66 L.
- **Step 2.** At entry, IV change, spread and futures volume did not separate losers from winners. The expiry-day (0DTE) losses were larger per trade.
- **Step 3.** Practitioner OI and opening-range rules are untested rules of thumb, and A-266 had already covered them. Dim, Eraker & Vilkov (SSRN 4692190) find that positive market-maker gamma strengthens intraday reversals and negative gamma favours momentum. obc is a momentum entry.
- **Step 4.** A new feature, `OptionsFeatures.gexShare`: (Σ call OI·γ − Σ put OI·γ) / (sum), over ATM ±10 of the traded expiry, computed once a minute. It is a naive dealer-gamma proxy. obc gets a veto: `setup.gex_veto_pe` / `gex_veto_ce`.
- **Step 5a, loss days.** v29 (put veto at 0.05) improved the loss days by +₹2.75 L. v30 (adding a call veto at 0.25) improved them by +₹3.48 L.
- **Step 5b, 32 tick days.** v29 made +₹62.26 L and v30 +₹62.99 L, against A-470's +₹60.69 L. Both **failed**: the first half fell by ₹79K. The 8 Oct put winner (+₹2.66 L) had GEX 0.050 and was vetoed, while the 9 Nov loser sat at 0.048.
- **Repeat (A-472).** obc-v31 puts the put line at 0.06, the middle of the gap between the highest put winner (0.050) and the lowest vetoed put loser (0.070). The result:

| 32 tick days | Total | To 16 Oct | After 16 Oct | Worst day | Max DD | Losing days |
|---|---|---|---|---|---|---|
| A-458 (current set) | +59.76 L | +47.95 | +11.81 | −1.55 L | 2.11 L | 9 |
| A-470 (obc-v28 / wbr-v29) | +60.69 L | +47.95 | +12.74 | −0.96 L | 2.11 L | 9 |
| **A-472 (obc-v31 / wbr-v29)** | **+64.17 L** | **+48.34** | **+15.83** | **−0.95 L** | **1.43 L** | **6** |

- **Changed days.** 19 Oct went from −95.8K to +67.4K. 4 Nov went from −89.6K to −16.4K, 28 Oct from −56.7K to +11.3K, 16 Oct from −26.4K to +12.4K, and 13 Nov improved by 4.8K. No day got worse, and no single day carries more than 47% of the gain. 16 Nov was unchanged.
- **Held-out read (22–25 Sep, read once).** v31 matched v28 on all four days. obc's only trades there were two calls on 23 Sep, at GEX 0.03 / 0.06, below the call line. The rule was never tested out of sample.
- **Placebo check.** Put bursts at GEX < −0.06 made +3.42 L, the middle band +4.76 L, and those > 0.06 lost −1.83 L. The relationship is monotone and has the sign the paper predicts.
- **Verdict.** In-sample PASS, with the threshold chosen on these days. Out of sample it is INSUFFICIENT. obc-v31 has been added to the Mac forward shadows (`~/.autotrade-sync/shadows-a470`, image sbr28-a471, from 17 Nov).

## Cycle 2: ma-cross
On the v31 set's 6 losing days, mac lost 1.62 L gross. Every filter screened across all 32 days loses money:
- mac-v48's OI-flow veto at 1.5%: the vetoed crosses made +1.13 L.
- Kaufman's efficiency ratio (chop).
- No entries after 11:00–14:00.
- Low futures volume.

mac's average win is +52K against an average loss of −19K, so its small losing-day losses are the cost of the edge. No mac change.

## What "never a losing day" means here
- **The best set** (A-472) still has 6 losing days in 32: 26 Oct −47.8K (mac), 27 Oct −95.0K (two obc put stops on NIFTY's monthly expiry), 4 Nov −16.4K, 9 Nov −27.2K, 12 Nov −67.5K and 13 Nov −24.0K.
- **Prior work.** A-357 (oracle gap), A-266 (42,000 rules) and tonight's screens all show that the remaining losers cannot be told apart from winners at entry.
- **Each further cut is tuning on 32 days.** The next real evidence is forward days.
