# A-509: SENSEX expiry 19 Nov 2026, 15:15–15:40 second by second (descriptive)

User request (20 Nov): how the CAS-time move happened, ATM premiums second by second, what we could have done.
**19 Nov is removed from A-194** (user's choice, recorded in the ledger before any price was read).
One day only: no verdict, nothing to deploy.

Data: own capture on the Mac (`md.option_tick` expiry 2026-11-19, `md.future_tick`, `md.index_tick`,
`md.auction_tick` 30 SENSEX stocks, `md.session_phase_event`). Script `2026-11-20-sensex-expiry-close-a509.py`;
per-second table (601+ rows, ATM ± 5 CE/PE ltp/bid/ask/OI) in `.local/a509/second-by-second.csv` (not committed).
Close = our feed's index after the CAS stop, 83,021.75 (BSE's official figure not checked).

## Timeline

| Time | Index feed | Synthetic (K+C−P) | Auction-implied* | 83000 CE bid/ask | 83000 PE bid/ask |
|---|---|---|---|---|---|
| 15:15:00 | 82,961.15 | 82,988.8 | – | 65.10/65.30 | 76.30/76.55 |
| 15:20:00 (CAS orders open) | 82,960.86 frozen | 82,971.7 | – | 55.05/55.30 | 83.35/83.65 |
| 15:22:00 | frozen | 82,933.9 (low 82,921.6 at 15:22:08) | 82,198 | 36.70/36.85 | 105.75/106.15 |
| 15:25:00 (market orders stop) | frozen | 82,960.8 | 82,448 | 41.55/41.65 | 80.65/81.05 |
| 15:26:29 | frozen | 83,026.8 (high) | ~82,850 | ~48 | ~55 |
| 15:27:00 | frozen | 82,959.3 | 83,350 | 13.25/13.30 | 53.80/54.10 |
| 15:28:00 | frozen | 82,971.4 | 83,040 | 16.75/16.95 | 45.35/45.50 |
| 15:29:00 | frozen | 82,955.3 | 83,014 | 4.60/4.70 | 49.10/49.65 |
| 15:29:30 | frozen | 82,949.5 | 83,008 | **0.30/0.35** | 52.55/52.85 |
| 15:29:38 | frozen | 82,954.3 | 83,011 | 0.60/0.65 | 46.25/46.50 |
| **15:29:39.32 CAS stop** | → 83,021.75 | 83,019.7 | | **21.65/21.70** | 2.00/2.05 |
| 15:30:00 → 15:40 | 83,021.75 | 83,021.5 | | 21.65/21.75 (intrinsic) | 0.15 → 0.05 |

*Auction-implied = the frozen index × (1 + index-weighted IEP-vs-reference return of the 30 stocks). A rough
mapping (each stock's reference is its 15:00–15:15 VWAP, not the 15:15 index): at 15:29:38 it read 83,011 vs the
actual close 83,021.75 (10 points off).

## What happened

- **The index feed froze at 82,960.86 from 15:15:06 to the CAS stop** (as on every expiry day). Options traded on.
- **Options priced a close around 82,950–82,970 until 15:29:38**: the 83000 CE decayed 55 → 0.30, the PE held ~45–53.
- **The auction resolved at 83,021.75 at 15:29:39.32.** Within one second the 83000 CE went 0.65 → 21.65
  (+7,150 % from its 15:29:32 low) and the PE 46 → 2.0, then both sat at intrinsic until 15:40.
- **Before 15:28 the auction swung wildly** (implied −0.92 % at 15:22, +0.47 % at 15:27) while market and limit
  orders were still allowed. **From 15:28 (limit-only phase) it held steadily at 83,008–83,040**, i.e. above the
  83000 strike, while options kept pricing below it. That gap is the whole story of the last minute.
- Depth was real: the CE ask at 0.35 showed 440–2,360 units (22–118 lots) per tick; CE volume ran ~250k units a
  second near 15:29:30. The PE bid side was thin (20–740 units).

## What we could have done (hindsight, not a rule)

| Trade (1 lot = 20) | Entry | Exit | Net per lot after costs |
|---|---|---|---|
| Buy 83000 CE at 15:29:30 | ask 0.35 | bid 21.65 at 15:29:40 | **+₹355** (≈ +₹35k on the ~100 lots shown) |
| Buy 83000 CE at 15:29:00 | ask 4.70 | 21.65 | +₹268 |
| Buy 83000 CE at 15:28:00 | ask 16.95 | 21.65 | +₹22 |
| Sell 83000 PE at 15:29:38 | bid 51.80 (thin, 20–740 units) | ask 0.30 | +₹958 (margin not modelled) |

A-194's frozen rules on this day (exact rules; this day no longer counts for A-194):
- A-191 T100: **no trigger** (synthetic never moved ≥ 0.10 % in 60 s between 15:24 and 15:28).
- A-192 (buy first OTM call + put at 15:24): 83000 CE 47.00 + 82900 PE 32.80, out at 15:29:30 for 0.25 + 0.95:
  **−₹1,714 per lot each**.
- A-193 S2 (sell the same strangle): **+₹1,417 per lot each** (margin not modelled).

## Honest reading

- The one tradable thing on this day was **the gap between the settled auction (from 15:28) and the option prices**,
  closed only at the CAS stop. Riding the swing between 15:20 and 15:28 would have been a coin toss: the auction
  pointed the wrong way twice.
- **This idea has already failed once.** A-388 (13 Nov) tested "auction indicative minus synthetic" on 27 days for
  15:20–15:28: pooled direction hit 81 % but the close beats the synthetic 77 % of the time anyway, and **on expiry days
  alone it hit 50 %**. A-388 did not test the narrower version seen here: only the limit-only phase (15:28–15:29:39)
  and whether the expiring strike between synthetic and auction-implied settles in the money. That version is
  untested and one day says nothing about it.
- Practical limits: the CAS stop is random (15:28:05–15:29:52), so the entry window is seconds; the auction-implied
  value here is my approximation (10 points off at the end, against a 50-point gap); from 7 Dec the CAS is reported to
  move to 15:30–15:40 with a possible 30-minute-VWAP settlement (IANS, 7 Nov; unverified), which may remove this gap.
- Next step if wanted: register the narrow version (limit-only auction-implied vs synthetic; strike-crossing; enter at
  15:28:30) and test it on expiries **from 7 Dec onward only**, or on pre-7-Dec expiries already outside A-194.
