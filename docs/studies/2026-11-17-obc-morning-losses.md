# obc morning losses (A-477, descriptive), 17 Nov 2026

User, 17 Nov 2026, during market hours: "what is the best way to avoid OI burst cross losses in the morning, losses are huge, so lets dig deeper to understand".

## Data
- **Live PAPER-1, 29 Oct–17 Nov (GCP `trade.position`).** These live trades used obc-v13; v31 has been live only since 17 Nov.
- **Replay A-472 (obc-v31 in its set, 32 own-capture tick days, Mac).** This study takes the obc trades from that replay, with each trade's minute bid path through to 15:15 (scripts in `.local/a477`: `paths.py`, `look.py`, `screen.py`, `straddle.py`).
- **ATM straddle mid change by window, every tick day, both indices.** This uses the nearest expiry and the Mac's own capture.

Everything here was computed on days already seen. Nothing in it is a forward result.

## Findings

**1. obc is a morning strategy.** Its window is 09:21–11:01. Every live entry came between 09:21 and 09:49. In the replay, obc's +₹28.0 L breaks down as:

| Entry time | Trades | Net |
|---|---|---|
| 09:21–09:29 | 8 | +₹18.5 L |
| 09:30–09:44 | 8 | +₹3.3 L |
| 09:45–10:14 | 5 | +₹6.7 L |
| 10:15 and later | 2 | −₹45K |

The 09:21–09:29 group had 1 loser. Avoiding the morning means switching obc off.

**2. The live losses are large mostly because of size.**
- Live obc had 9 trades for +₹2.57 L. The 6 losers lost −₹4.70 L. A single winner (6 Nov) made +₹5.63 L; without that trade obc is −₹3.06 L.
- PAPER-1 equity is about ₹6.46 L. obc's budget follows equity (risk v19, budget % 100), and the 1.5× RVOL boost raises it further. Each trade holds ₹3.1–5.1 L of premium, which is 50–78% of equity in one ATM option.
- A normal −20% to −40% move in the option therefore costs −₹60K to −₹1.23 L, which is 10–19% of the account.

**3. Today's loser (NIFTY 25350 CE, 0DTE, 09:21, −₹1.16 L).**
- The index rallied 0.29% from 09:15 to 09:17, then went flat. The entry came after the top.
- The index was at 25,324 both at 09:21 and at 09:30, but the bid fell from 56.5 to 48.3 (−15%).
- The stop sat about 0.17% below entry. For a ₹63 0DTE premium, that distance alone is a 40%+ premium loss.

**4. Option prices deflate in the opening half hour on expiry days.** With the index barely moving (<0.1%), the 0DTE ATM straddle lost:
- a median 7.3% from 09:21 to 09:36 (5 index-days);
- against about 1% from 10:30 to 10:45.

On non-expiry days the drift is small: −0.9% against −0.4%. Samples are small: there are 14 0DTE index-days in all.

**5. Early premium stops fail (screen on the minute bid paths).** The rule tested: exit at a minute close at −10/15/20/25% within the first 3, 5 or 10 minutes.
- **Every variant loses.** 0DTE-only versions cost between ₹0 and −₹50K. All-day versions cost −₹2.97 L to −₹6.40 L.
- **Winners dip as deep as losers.** The 12 Oct winner was −25% at minute 4 and finished +₹2.51 L. 8 Oct (+₹2.66 L) also dipped first. The 9 Nov loser was −23% at minute 2 and recovered to −9% by its actual exit.

This agrees with A-259, A-348 and A-469.

**6. Entry filters were covered before, and none separates the losers.**
- A-256/A-257: early gates.
- A-266: 42K rules (time, levels, OI support, gap, pullback). Only the gap rule survived.
- A-265: futures OI.
- A-300/A-301: OI agreement and wall veto.
- A-303: next-expiry flow.
- A-357: oracle gap.
- A-471/A-472: GEX veto, now live in v31 and in-sample only.

## Conclusion
The morning losers cannot be told apart from the winners at entry, and they cannot be cut early without cutting the winners. What remains is the size of each bet, especially on 0DTE in the first half hour. That is a risk choice (smaller losses and proportionally smaller winners), not an edge.

The next step needs a pre-registered sizing replay of the live six on tick days. Candidate arms:
- obc's budget halved;
- no RVOL boost for obc;
- 0DTE obc at half size.

Each arm is judged on worst day, max drawdown, losing days, and the total in both halves.

## Result of the sizing replay (A-477, 17 Nov evening)
The live six (risk v44, features v15) ran on 34 own-capture tick days: the 32 A-472 days, 16 Nov and 17 Nov. The control C (obc-v31) matched A-476 fivep on all 33 days they share.

| Arm | Total | H1 (to 16 Oct) | H2 | Worst day | Max drawdown | Loss days | obc net |
|---|---|---|---|---|---|---|---|
| C obc-v31 | +₹77.61 L | +60.02 L | +17.59 L | −₹1,52,773 (9 Nov) | −₹2.38 L | 8 | +₹36.77 L |
| S1 half budget (v32) | +₹57.58 L | −25.6 % | −26.5 % | −₹1,50,907 | −₹2.73 L | 8 | +₹19.67 L |
| S2 no RVOL boost (v33) | +₹66.91 L | −11.6 % | −21.1 % | −₹1,52,260 | −₹2.31 L | 8 | +₹31.53 L |
| S3 0DTE half (v34) | +₹67.75 L | −16.3 % | −0.5 % | −₹1,80,427 (27 Oct) | −₹2.92 L | 8 | +₹33.14 L |

**All three fail the rule fixed in advance.** None of them improves the worst day by ₹25,000.

- **obc-v31 is not what makes the bad days.** C's loss days are ecr days (9 Nov −1.29 L, 22 Oct), mac/wbr days (26 Oct, 12–13 Nov), and one obc day (27 Oct, −1.23 L over two trades).
- **v31's losses are already small.** Its 7 losing trades in the replay total −₹3.01 L, the worst −₹90,440 (17 Nov), against +₹39.77 L won. The large live losers (−₹4.70 L) were obc-v13, before the GEX veto, and at higher equity.
- **Smaller size cuts the winners in proportion.** The freed capital also changes which strategy gets the afternoon. On 13 Oct wbr's +₹8.46 L trade went to etr instead (+₹6.58 L), so wbr fell from +₹18.7 L to +₹9.7 L in every arm.

obc-v31 stays as it is, and v32–v34 are not merged. 17 Nov on its own: C +₹1.51 L, S1 +₹1.67 L, S2 +₹1.51 L, S3 +₹1.97 L. That is one unseen day and decides nothing.

## Loss days trade by trade (17 Nov evening, descriptive)
Data: live PAPER-1 obc trades, plus obc-v31 in the A-477 control run (34 tick days). Minute index and bid paths come from the Mac's own capture (`.local/a478`: `paths.py`, `look.py`). All of it is in-sample.

**Live losers (obc-v13, except 17 Nov), −₹4.70 L in total, and what v31 did on the same day:**
- **4 Nov: two CE trades, −₹1.64 L.** v31 took no trade: the GEX veto fired (SENSEX 0.31, NIFTY 0.27, against a call limit of 0.25).
- **9 Nov: 0DTE PE, −₹1.23 L.** v13 held it to 11:17. v31 left at 09:58 on the below-entry-at-15-minutes rule, for −₹24K. The option closed the day at −97%.
- **12 Nov: 0DTE CE, −₹60K.** v13 held to its premium stop at 11:41. v31 left at 09:48 for −₹7K. The option closed the day at −76%.
- **13 Nov: PE, −₹7K.** v31 took no trade (GEX 0.07, against a put limit of 0.06).
- **17 Nov: 0DTE CE, −₹1.16 L.** v31 was already live: the replay lost −₹90K and the live trade −₹1.16 L (larger equity).

Both the GEX veto and the 15-minute rule were chosen on these same days (A-469, A-471/A-472).

**v31's remaining losers in the replay: 7 trades, −₹3.01 L.**
- **27 Oct, −₹1.23 L over two trades.** Gap down 0.34%, then the index went straight up. NIFTY 0DTE PE at 09:21 was stopped at 09:28 (bid −35% in 7 minutes); SENSEX PE at 10:24 was stopped at 10:38.
- **16 Nov, −₹51K.** Gap up 0.58% with no follow-through from 09:15 to the 09:42 entry. Counter-burst exit at 10:33, and the day closed −0.29% against.
- **17 Nov, −₹90K.** 0DTE CE with the index flat for 15 minutes, while the premium fell 45%. Held to the close it would have been +31%: the 15-minute exit cost money that day.
- **9 Nov −₹24K, 12 Nov −₹7K, 5 Oct −₹6K.** Small, because the exits worked.

**What separates the losers from the winners.**
- **Only what the index does after entry.** Every loser moved against within 5–15 minutes, or stayed flat on 0DTE. Most winners were trend days that closed 0.5–1.2% in the trade's direction.
- **Gap size, the move since 09:15, entry time and GEX all overlap between losers and winners.**
- **"No move since 09:15" (≤ 0.01%) is the closest pattern, and it is too fragile to use.** It catches 4 losers (−₹2.64 L) but also 2 winners (+₹1.91 L). At 0.05% it also takes 15 Oct's +₹10.0 L. That is 6 trades, in-sample, and A-266 already screened rules of this kind without success.

## 5 Oct SENSEX PE: why the trail gave the profit back (user question, 17 Nov evening)
The trade entered at 10:27 with the index at 72,175 and the 3-minute ATR (ATR3m) at 83 points.
- **The trail arms at 11:51**, once the index is +166 points in favour (2 × ATR).
- **Best close: 12:08**, +329 points. The option was +28% then, about +₹1.0 L.
- **The trail exit is fixed at 3 × ATR = 249 points below the best close**, so it fires only when the index is back within 79 points of entry. That happened on the 13:36 close.
- **By then the option was back at its cost.** Three hours of time decay meant 79 index points in favour was worth about nothing on this 3-day option. Net −₹5,742.

**Screen of tighter widths on all 26 v31 trades** (`.local/a478/trailscreen.py`).
- Method: same arm, exit at the next minute's bid, other exits unchanged. The method itself is checked by width 3.0: the screen gives +₹37.4 L against the replay's +₹36.8 L.

| Width | obc total |
|---|---|
| 3.0 (today) | +₹37.4 L |
| 2.5 | +₹35.5 L |
| 2.0 | +₹24.4 L |
| 1.5 | +₹22.2 L |

A tighter trail saves 5 Oct (+₹24K to +₹67K), 13 Oct and 23 Oct. It cuts the runners that make the money: 8 Oct (+3.57 L), 12 Oct (+3.42 L), 29 Oct NIFTY (+1.96 L) and 6 Nov (+6.27 L). This agrees with A-255 (H1 winners pulled back up to 2.6 ATR before running) and with A-352 and A-405 (MFE and premium peak trails fail). No change.

**9 Oct NIFTY CE: the opposite case** (09:30 entry at 22,375.5, ATR3m 29, trail 87 points).
- Best close at 14:18: +203 points, bid +91%, about +₹2.30 L.
- Exit at FLAT_BY 15:15 for +₹1.55 L. After 14:18 the trigger was 22,491, and the index stayed above about 22,510.
- At 12:01 the index came within 8 points of the trigger (22,448.5 against 22,441). That exit would have been about +₹89K.
- In the screen, every tighter width does worse on this trade: 2.5 → +₹70K, 2.0 → +₹89K, 1.5 → +₹1.00 L.

## Fresh-extreme entry filter (A-481, 18 Nov, in-sample)
Rule: obc enters only if the index is at ≥ 0.90 of the day's range so far in the trade's direction and ≥ 0.10 % from the open. v35 skips the event; v36 keeps looking until 11:01. Run in the live five without ecr (A-480 X as control; identity confirmed on 3 days), 34 tick days.

| Arm | Total | H1 | H2 | Worst day | Max DD | Loss days | obc |
|---|---|---|---|---|---|---|---|
| X obc-v31 | +₹78.48 L | +58.29 L | +20.19 L | −₹1,26,350 | −₹1.91 L | 7 | 26 trades, +₹36.67 L |
| v35 skip | +₹63.89 L | +43.12 L | +20.77 L | −₹1,90,124 | −₹2.54 L | 9 | 12 trades, +₹19.96 L |
| v36 wait | +₹70.16 L | +51.98 L | +18.18 L | −₹1,77,787 | −₹2.42 L | 10 | 21 trades, +₹30.12 L |

**Both FAIL.** v35 removed 6 of the 7 losers (−₹3.08 L) but also 15 Oct (+₹12.8 L over both indices), 12 Oct (+₹3.41 L), 13 Oct, 9 Oct SENSEX and 6 Oct. The other strategies filled the freed capital for much less, and on 27 Oct etr took two −₹1.0 L premium stops instead of obc's two stops. v36's later entries rescued 15 Oct but entered the losers later and worse (16 Nov −₹1.16 L). The descriptive difference between losers and winners was real on these days, but as a gate it costs more than it saves.

## Expiry-day OI, futures volume and prior day (18 Nov, descriptive)
The 15 obc-v31 trades on the 10 expiry days it traded (five-strategy replay X), measured from own capture (`.local/a482`: `fetch.py`, `fetch_fut.py`, `report.py`). Option OI is the captured band of the nearest expiry (NIFTY ~25–41 strikes, SENSEX ~42): "net" = (put OI added − call OI added) as % of the band's opening OI, signed so + supports the trade. Futures: only the near month is captured, so OI on monthly-expiry/rollover days is distorted; SENSEX futures barely trade, so NIFTY futures volume is the gauge (RVOL = vs median of the 34 tick days at the same time).
- **At entry nothing separates winners from losers.** Aligned OI net before entry: big winners −4 to +30, losers +2 to +16. NIFTY futures volume at entry 0.44–1.27× (winners) vs 0.54–0.98× (losers). Futures OI moved −1 % to +1 %.
- **The strength shows over the next 1–3 hours.** On the big winners aligned OI kept building to +45 to +120 by 11:00–13:00, with one side flat or unwinding (13 Oct calls −7.5 %/puts +58.7 %; 8 Oct calls +49 %/puts +4.7 %). On the losing days both sides were written together (9 Nov +50/+44, 12 Nov +113/+98, 27 Oct +17/+20): a two-sided, range day. 17 Nov NIFTY is the exception: OI built +49 by 10:30 in the trade's favour, but the 15-minute rule had already closed it at 09:36.
- **Prior day.** High NIFTY futures volume the day before (≥ 1.5×) preceded 4 of the 5 losers, but across all 26 obc trades it also preceded 6 Nov (+₹6.27 L): as a filter it saves ₹1.64 L and loses ₹6.27 L. Prior-day move and OI were against the trade on 4/5 losers and also on the 13 Oct and 15 Oct reversal winners.
In-sample, 15 trades; no rule proposed.

## Early-loss exit instead of the 15-minute rule (A-482, 18 Nov, in-sample)
User: "if the trade took and made 10%/15% loss exit it in 9/12/15 minutes else hold it". The live five without ecr on the 19 days obc-v31 traded (other days unchanged), control A-480 X.

| Arm | Total | H1 | H2 | Worst day | Max DD |
|---|---|---|---|---|---|
| X obc-v31 (15-minute rule) | +₹78.48 L | +58.29 L | +20.19 L | −₹1,26,350 | −₹1.91 L |
| v37 hold (rule off, nothing added) | +₹78.23 L | +58.29 L | +19.94 L | −₹1,32,253 | −₹1.91 L |
| v38 −10 % in 9 min | +₹73.97 L | +55.06 L | +18.91 L | −₹1,76,058 | −₹2.40 L |
| v39 / v40 −10 % in 12 / 15 min | +₹71.59 L | +53.47 L | +18.13 L | −₹1,76,058 | −₹2.40 L |
| v41 −15 % in 9 min | +₹75.50 L | +54.86 L | +20.64 L | −₹1,32,253 | −₹1.78 L |
| v42 −15 % in 12 min | +₹74.74 L | +54.86 L | +19.88 L | −₹1,89,040 | −₹2.53 L |
| v43 −15 % in 15 min | +₹73.77 L | +54.86 L | +18.91 L | −₹1,89,040 | −₹2.53 L |

All FAIL. The early-loss exit cuts 12 Oct's +₹3.42 L winner (−10 to −15 % within 5 minutes, then a trend day) in every arm, and the 10 % arms with 12/15-minute windows also 8 Oct's +₹3.57 L. It does not shrink the losers: they gap through the threshold (9 Nov −₹84K at 09:46 vs −₹33K with the 15-minute rule). Holding alone (v37) is a wash: 29 Oct +₹1.55 L and 17 Nov +₹1.69 L for obc, against 9 Nov −₹58K, 12 Nov −₹53K, and on 17 Nov the held trade took etr's capital (+₹1.40 L), so the set gained +₹30K that day.
