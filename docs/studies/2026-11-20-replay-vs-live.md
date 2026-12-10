# Replay vs live PAPER-1 on the same days (A-521), 20 Nov 2026

User, 20 Nov: "Yes, compare them". A-518/A-519 had shown that the A-502 replay of the live five makes ₹2.22 L a day on
₹5 L. This study checks how much of that the live PAPER-1 account actually made on the same days, and where the rest
goes.

## Data
- **Replay:** A-502 control C, sessions 40245–40280.
  - Strategies: etr-v1, mac-v34, obc-v31, wbr-v29, sbr-v27.
  - Risk v44, ₹5 L reset each day.
  - 133 filled trades on 35 tick days, 28 Sep–19 Nov.
- **Live:** PAPER_LIVE PAPER-1 positions on GCP.
  - Read with a read-only query over IAP SSH.
  - Each day's strategy versions come from `trade.session.configs`.
- **Matching rule:** same day, strategy, index and side, with entries no more than 5 minutes apart.
- **Scripts and data:** `.local/a521-live-gap/` (`gap.py`, `split.py`, `live.txt`, `configs.txt`).

## Where the replay's +₹77.68 L goes (live made +₹6.11 L on the same days)
| Part | Trades | Replay | Live |
|---|---|---|---|
| Strategy not live yet on that day | 58 | +57.27 L | — |
| Older version live, trade not taken | 10 | +2.89 L | — |
| Matched, same strategy version | 36 | +2.53 L | +2.58 L |
| Matched, different version | 29 | +14.98 L | +7.11 L |
| Live only (dropped strategies, older versions) | 54 | — | −3.58 L |
| **Total** | | **+77.68 L** | **+6.11 L** |

"Not live yet" breaks down by strategy:

| Strategy | Before it went live on | Replay profit on those days |
|---|---|---|
| obc | 29 Oct | +29.49 L |
| wbr | 9 Nov | +18.91 L |
| mac | 12 Oct | +3.40 L |
| sbr | 18 Nov | +2.68 L |
| etr | — | +2.79 L |

## Findings
1. **Most of the replay's profit is selection.** Of the +₹77.68 L, +₹57.27 L comes from strategies on days before they
   went live, and those are the days they were chosen and tuned on. The replay is an in-sample record, not a forecast.
2. **Execution is not the gap.** On the 36 trades where live and replay ran the same version:
   - The entry price differed by a median of −0.01 %, and the exits came at the same minute.
   - At live size, live prices were +₹0.42 L better than the replay's.
   - Caveat: both sides use simulated PAPER fills, so real broker slippage is not measured here.
3. **Version changes and manual exits** explain the different-version trades. Examples:
   - 13 Oct: the etr-v7 profit lock exited at −1.8 %, where the replay's v1 made +343 %.
   - 30 Oct: the Exit All test (OPERATOR exits).
   - 12 Nov: obc-v13 and wbr-v13 premium stops.
4. **19 Nov is the one day with identical files on both sides.** The trades and prices were the same, and live sizes
   were larger.
   - Live: +₹97.3 K. Replay: −₹116.7 K.
   - The reason is equity. Live's bigger account kept the 22 % daily loss limit open, so it could take the 14:21 SENSEX
     CE for +₹2.81 L (the A-502 effect).

## Live PAPER-1, out of sample
| Period | Days with trades | Net |
|---|---|---|
| All, 28 Sep–20 Nov | 33 | +3.43 L |
| Since obc went live, 29 Oct | 16 | +7.13 L |
| Since wbr went live, 9 Nov | 9 | −0.62 L |
| Current five, 18–20 Nov | 3 | +1.19 L |

This is the record the ₹10 crore question has to be judged against. Neither the replay nor a perfect exit is the right
yardstick.
