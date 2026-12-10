# mac-v34: why half the trades lose, and what an earlier entry or a better exit is worth (A-535, 21 Nov 2026)

Question (user): why only 37 of 73 mac-v34 trades win; find the right (early) entry and the right (maximum-profit)
exit; deep and web research; brutal honesty.

Data: A-534 arm M (mac-v34 alone, ₹5 L, risk v44mc, image a532-latepri, 37 own tick days 28 Sep – 20 Nov), its 259
logged EMA crosses, own-capture index ticks and option bid/ask as minute bars. Scripts and outputs: `.local/a535/`
(extract.py, lib.py, validate.py, signals.py, checksig.py, seqsim.py, anatomy.py, screens.py; anatomy.txt,
screens.txt). Everything is in-sample on these 37 days.

## Checks before any conclusion

- 73 "trades" are **72 filled trades**: 17 Nov SENSEX PE 12:57 was ENTRY_NOT_FILLED (net 0). 37 of 72 won (51.4 %).
- The minute simulator reproduces the engine's 72 trades: every exit within 1 minute, 71/72 same sign, net
  +₹14.54 L vs engine +₹14.91 L (cost approximation).
- The rebuilt signals reproduce all 259 logged crosses (same minute, direction and swing stop). ATR(3m) differs by
  5–20 % before 11:00 (engine seeding), which changes the 3-ATR skip on 4 crosses.
- The full sequential simulation (uniform ₹2.5 L premium a trade, no capital refusals) gives 79 trades, 51.9 %, PF
  2.72, +₹15.54 L; it is the baseline for every screen (71 of the engine's 72 entries are in it; the extra entries
  are engine capital refusals and 3-ATR boundary cases).

## 1. Why the losers lose

| Exit | Trades | Wins | Net |
|---|---|---|---|
| TARGET (2R) | 23 | 23 | +19.19 L |
| TIME (60 min) | 21 | 11 | +1.88 L |
| FLAT_BY 15:15 | 3 | 3 | +1.75 L |
| STOP (swing) | 13 | 0 | −4.10 L |
| EARLY_FAIL_15 | 11 | 0 | −3.17 L |
| PREMIUM_STOP | 1 | 0 | −0.64 L |

- Average win +₹64,806, average loss −₹25,896: the strategy earns from a 2.5 : 1 payoff, not from its hit rate.
- **The losers are wrong signals, not good trades cut short.** After a loser's exit, the original plan (swing stop,
  2R target) would have hit the **stop in 27 of 35**, the target in 2. Sixty minutes after entry only 8 of 35 losers
  had the index on the right side. Median index path of losers: −0.18R at 15 min, −0.30R at 30, −0.66R at 60.
- Half the losers (18) were +0.5R or better at some point (median best +0.51R, option +6.9 %); only 4 of 35 were ever
  +20 %. A breakeven or profit lock would mostly scratch them and also cut winners (A-311, A-405, A-518 FAIL).
- **The exit already keeps 86 % of the winners' best open profit.** The one place money is left: winners' options
  peak at a median +48 % by 15:15 vs +27 % before their exit (the trend-day tail). Holding longer failed on two years
  of bars (A-220, A-221) and here (X4 no time stop −1.30 L; X3 90 min +2.05 L is one day: without it +9K).
- Perfect-exit oracles (not achievable): best bid before the actual exit +37.98 L; best bid before 15:15 +73.08 L;
  actual +14.91 L.

## 2. Entry timing

- At entry, winners and losers look the same: the index had already moved a median 2.9 ATR (winners) vs 2.75 ATR
  (losers) from the swing extreme, 1.43R in both. Only afterwards does it show that losers were entered at 76 % of
  their leg and winners at 35 %. Nothing visible at entry separates them (as A-332 and A-462 found).
- **Faster averages make it worse, every time** (screens.txt): EMA9/20 on 1-minute bars 244 trades, 34 % wins, PF 0.88,
  −20.99 L vs base; HMA9/EMA20 141 trades, 45 %, PF 1.36, −7.75 L; EMA5/EMA20 +0.81 L but H1 −1.84 L. A projected
  cross (enter one bar early when the gap is < 0.15 ATR and narrowing) is +1.50 L but +8.8K in H2 and +1.9K without
  its best day: nothing.
- **A structural blind spot: mac cannot trade before ~10:21.** EMA20 of 3-minute bars is seeded each morning from
  that day's bars, so it exists only after 20 bars (10:15); the earliest of the 259 crosses is 10:21, although the
  window opens at 09:30. Chart platforms carry the averages over from the previous day.
  - Carrying the EMAs over for the whole day: +2.66 L but H1 −0.96 L (it also changes the later crosses, which got
    worse: from 10:21 only −2.92 L).
  - **Keeping today's mac and adding only the 09:30–10:21 crosses of the carried EMAs: +5.58 L, H1 +2.04 L, H2
    +3.54 L, +3.87 L without the best day; 87 trades, 54 % wins, PF 3.21.** The 8 added trades (6 won): 12 Oct NIFTY
    PE 09:39 +65K, 14 Oct NIFTY PE 10:15 −28K, 16 Oct NIFTY CE 09:57 +1.67 L, 22 Oct NIFTY CE 10:18 +82K, 23 Oct NIFTY PE
    09:54 +1.71 L, 13 Nov NIFTY PE 10:18 −23K, 20 Nov NIFTY CE 09:45 +74K, 20 Nov SENSEX CE 09:45 +50K.
  - Caveats: 8 trades on 7 days; prior A-222 W1 (enter at 10:15 if the EMAs are already aligned) lost on 2024–26
    bars (35 % wins); the opening hour is where obc trades, so in the live set it would compete for capital.

## 3. Web research (sources opened by the research agent)

- Moving-average timing rules have no robust edge after costs: Sullivan, Timmermann & White (1999, Reality Check on
  ~8,000 rules), Zakamulin (2014, performance "highly overstated"), Park & Irwin (2007 review: data snooping). Low-lag
  averages (HMA, ZLEMA, DEMA) trade accuracy for speed (Zakamulin & Giner 2025). mac's two-year PF ≈ 1.0 is the base
  rate; its PF 2.65 on 37 days is the regime.
- Win rate and expectancy are separate: with no drift, target/stop choice only reshapes the payoff (gambler's ruin);
  stop rules add value only with autocorrelation (Kaminski & Lo 2014); scale-outs lower returns (practitioner test).
  Our own data agrees: the prior-close-direction gate raises the win rate to 67 % and loses 6.20 L (it removes 55
  trades, 23 winners, +6.14 L); target 1.5R raises the hit rate and loses 4.12 L.
- Intraday option holding is the right side of the day/night asymmetry (Muravyev & Ni 2020; NIFTY: Bhat, Pandey & Rao
  2024): theta is not mac's main cost; spread and false signals are. SEBI (Sep 2024, Aug 2026): ~90 % of individual
  option buyers lose.
- Intraday momentum is real but conditional on volatility and dealer gamma (Gao et al. 2018; Li et al. 2022;
  Baltussen et al. 2021); the gates that follow from it did not hold here: RV/IV terciles show no monotone link (the
  top tercile won 10 of 27), the pre-registered RV/IV thresholds were degenerate with a straddle-based IV estimate,
  the volatility-surprise gate cut 11.37 L.
- Option structure: one strike ITM −1.49 L, two ITM −2.58 L, one OTM +0.87 L (both halves, small; more leverage, wider
  % spread; Agarwal et al. 2025 find OTM worse for retail on average).

## Honest bottom line

1. mac-v34's 51 % win rate is not a defect to be fixed; it is how a trend-following cross makes money (a few 2R
   targets pay for many small stops). Every way of raising the win rate found here (tighter target, direction gates)
   lowers the profit. Every way of entering earlier with faster averages adds false crosses and loses.
2. The exits are close to what is achievable without hindsight: losers would mostly have been stopped anyway, winners
   keep 86 % of their best open profit, and holding longer has failed out of sample before.
3. The one new lead is the **opening-hour blind spot** (crosses of EMAs carried over from the previous session,
   09:30–10:21): +5.58 L on top of mac on 37 days, both halves, but 8 trades. It needs an engine build and an
   out-of-sample check on the 2024–26 bar days (user approval needed for bar days) before it can mean anything.
4. Nothing here justifies changing live mac-v34.
