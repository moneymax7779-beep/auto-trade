# A-357 oracle-gap study: what any entry gate or predicted-target exit could ever recover, and what the entry data offers (9 Nov 2026)

Request (user, 9 Nov ~12:45): "Oracle-gap study", chosen after asking for a system that enters only when the data
supports it, never misses a good trade, wins every trade, and exits on a target predicted and adjusted in flight.
The answer given before this study: every entry filter and every reactive exit tested so far (A-094, A-096, A-103,
A-311, A-312, A-313, A-314, A-316, A-352) removed more winning money than losing money, because each live member's
profit sits in a few runners. This study puts rupees on that claim instead of argument. Descriptive: no new replay,
no held-out session read, no strategy file changed. Script and inputs: `.local/a357/` (not committed).

## 1. Method

**Trades.** The latest own-tick-day replay of each live PAPER member on the 28 own-capture tick days 28 Sep - 6 Nov
2026 (halves H1 28 Sep - 15 Oct / H2 16 Oct - 6 Nov), read from `trade.position`:

| member | run | sessions | days | trades |
|---|---|---|---|---|
| brtr-v1 alone | A-349 | 32199-32228 | 28 | 82 |
| obc-v13 alone | A-348 base | 31079-31108 | 28 | 24 |
| mac-v34 alone | A-334 / A-335, latest session per day (images a337-x, mac40-local) | 29947-30515 | 28 | 55 |
| wbr-v13 alone | A-339 | 30322-30335 | 12 expiry days | 15 |
| etr-v1, ecr-v11 | latest four-set replay per day (ecr-v11 + etr-v1 + mac-v1 + obc-v13, shared capital; 6 Nov absent) | 25262-26706 | 27 | 10, 3 |
| four-set as a whole | same | | 27 | 69 |

**Entry-time features.** `trade.candidate.context` of the approved ENTER one second before each fill: the features
v12 snapshot the engine itself saw (ATM IV, IV skew, VIX and its 15-min change, ATR, straddle, distances to
VWAP / EMA20 / ORH / ORL / PDH / PDL / PWH / PWL / PMH / PML in ATR, breadth (mover, momentum), futures RVOL and
slope, futures OI change, near-ATM CE / PE OI change and z-scores, basis change, spot change, bar shape, day range
vs expected, realised-vol percentile, minutes to expiry, time of day, peer index moves), plus side-signed copies of the
directional ones ("with the trade" = positive for a CE when the reading is bullish, for a PE when bearish) and two
OI composites (put-minus-call OI change, signed with the trade). 245 of 245 trades had a context. **MFE / MAE** per
trade from `md.option_tick` (own capture) between open and close: 245 of 245 found.

**Oracles** (know the future; the ceiling of what any rule could do):
- T: skip every losing trade. Gap T = the sum of the losers.
- D: skip every losing day. Gap D = the ceiling of a perfect day-type classifier.
- X: exit every trade at its best price (MFE net = (MFE - cost) x qty - costs). Gap X = the ceiling of a perfect
  "predicted target".

**Feature gates** (what the data offers). For every numeric feature and both directions (keep when f >= t, keep when
f <= t), the threshold t is chosen on one half of the days to maximise that half's net, then applied to the other half;
both swaps; cross-half gain = the sum of the two out-of-half improvements. Permutation test: 200 shuffles of the
outcomes within halves (features fixed), each re-running the whole search; p = the share of shuffles whose best gate
reached at least the observed best gain. Pre-registered rule (A-357): a feature is a candidate only if its gain is
positive in both swaps, it keeps >= 50 % of the winners' money in both halves, and p < 0.05. Expectation stated before
running: no candidate.

## 2. Ceilings per member (rupees, after costs)

| member | trades | wins | net | PF | H1 / H2 | top-1 / top-5 share of gross wins | oracle T: skip every loser | oracle D: skip every losing day | oracle X: exit at MFE |
|---|---|---|---|---|---|---|---|---|---|
| brtr-v1 | 82 | 21 | +693,860 | 2.25 | +143,017 / +550,842 | 20% / 65% | +1,248,557 (gap +554,697) | +1,065,527 (gap +371,667) | +3,147,574 (gap +2,453,714) |
| obc-v13 | 24 | 16 | +3,432,777 | 8.85 | +3,001,547 / +431,231 | 26% / 69% | +3,869,909 (gap +437,131) | +3,853,763 (gap +420,986) | +6,703,812 (gap +3,271,035) |
| mac-v34 | 55 | 28 | +1,235,920 | 2.67 | +700,870 / +535,050 | 9% / 38% | +1,976,255 (gap +740,335) | +1,571,257 (gap +335,337) | +3,103,950 (gap +1,868,031) |
| wbr-v13 | 15 | 14 | +3,335,506 | 51.23 | +2,482,137 / +853,369 | 27% / 76% | +3,401,908 (gap +66,402) | +3,392,894 (gap +57,388) | +6,149,613 (gap +2,814,107) |
| etr-v1 (set) | 10 | 5 | +1,717,474 | 8.82 | +1,652,847 / +64,626 | 44% / 100% | +1,937,186 (gap +219,712) | +1,816,325 (gap +98,852) | +3,566,052 (gap +1,848,579) |
| ecr-v11 (set) | 3 | 0 | -141,369 | 0.00 | +0 / -141,369 | - | +0 (gap +141,369) | +0 (gap +141,369) | +17,246 (gap +158,615) |
| four-set (shared capital) | 69 | 37 | +5,218,875 | 4.84 | +5,049,895 / +168,980 | 15% / 49% | +6,578,707 (gap +1,359,832) | +6,024,493 (gap +805,618) | +11,765,620 (gap +6,546,745) |

Reading. Across the five earning members the skip-every-loser gap is Rs 0.7 - 7.4 L each, Rs 20 L in all; the
exit-at-MFE gap is 2.5 - 40 times larger per member (Rs 18 - 33 L each). The "predicted target" prize is therefore
much bigger than the "data-supported entry" prize, and it is also the one every tested rule failed to touch
(section 5). wbr-v13's T gap is one trade.

## 3. Where the losses are

| member | losers | by exit reason (n, sum) | givebacks: losers whose MFE was >= +20 % of premium (n, loss, exit-at-MFE would have made) | losers stopped within 5 min (n, sum) | winners' giveback (MFE net - actual) |
|---|---|---|---|---|---|
| brtr-v1 | 61 | STOP 57 -540,555, VWAP_TRAIL 4 -14,142 | 8, -83,872, +428,311 | 27, -206,655 | +1,021,309 |
| obc-v13 | 8 | STOP 5 -331,272, TRAIL_ATR 3 -105,860 | 5, -259,525, +445,242 | 0 | +2,382,116 |
| mac-v34 | 27 | EARLY_FAIL_15 10 -294,465, STOP 9 -293,388, TIME_60 7 -88,563, PREMIUM_STOP 1 -63,919 | 4, -101,316, +365,129 | 0 | +325,302 |
| wbr-v13 | 1 | SWING_LOW_LOST 1 -66,402 | 1, -66,402, +50,832 | 0 | +2,696,873 |
| etr-v1 (set) | 5 | SWING_LOW_LOST 3 -132,434, PREMIUM_STOP 1 -48,183, SWING_HIGH_RECLAIMED 1 -39,095 | 4, -171,529, +440,156 | 0 | +1,182,733 |
| ecr-v11 (set) | 3 | INVALIDATED 2 -77,841, FUTURES_REVERSAL 1 -63,528 | 0 | 3, -141,369 | 0 |
| four-set | 32 | STOP 12 -632,119, PREMIUM_STOP 4 -236,762, SWING_LOW_LOST 3 -132,434, TRAIL_ATR 3 -105,860, INVALIDATED 2 -77,841, TIME_60 6 -72,195, FUTURES_REVERSAL 1 -63,528, SWING_HIGH_RECLAIMED 1 -39,095 | 13, -524,589, +1,220,949 | 3, -141,369 | +3,708,738 |

Reading. brtr-v1's losses are 57 structure stops, 27 of them inside five minutes: the retest fails at once, the
pattern's own invalidation, and no entry feature below separates them. obc-v13 and etr-v1 lose mostly through
givebacks (5 of 8 and 4 of 5 losers were >= +20 % up before losing): the opening-drive and expiry runners that
reversed. The winners' giveback (the distance from MFE to the actual exit) is Rs 3 - 27 L per member: the runners
are held to a late flat and give back part of the peak by design, which is the price A-110 / A-111 / A-260 / A-351
showed is worth paying, because every earlier exit kept less.

## 4. Entry-time feature gates, threshold chosen on one half, applied to the other

| member | trades | gates searched | best cross-half gain | share of gap T | permutation p | median / 95th pct of the shuffled best | gates positive in both swaps | candidate |
|---|---|---|---|---|---|---|---|---|
| brtr-v1 | 82 | 138 | +113,740 (distVwapAtr*side >= 1.2) | 21 % | 0.67 | +132,036 / +211,363 | 3 | none |
| obc-v13 | 24 | 132 | +153,665 (ivSkew <= 0.04, all of it from one swap) | 35 % | 0.34 | +113,681 / +265,027 | 1 | none |
| mac-v34 | 55 | 138 | +144,440 (hourOfDay >= 10.9 - 11.8) | 20 % | 0.47 | +136,520 / +249,032 | 2 | none |
| wbr-v13 | 15 | 134 | 0 | 0 % | 1.00 | 0 / +66,402 | 0 | none |
| etr-v1 (set) | 10 | 128 | +81,963 (atmIv <= 0.30 - 0.32) | 37 % | 0.45 | +78,635 / +180,617 | 1 | none |
| four-set | 69 | 138 | +377,643 (atmIv <= 0.301 / 0.324) | 28 % | 0.06 | +187,987 / +382,707 | 3 | none (p >= 0.05) |
| pooled, all 189 trades, outcome = net / premium | 189 | 138 | +0.44 premium-units (straddleChange5m <= t) | 4 % | 0.63 | - | - | none |

For brtr, mac and etr the best real feature is no better than the best feature found on shuffled outcomes (observed
best = the shuffled median). That is what "the data offers none of the gap" looks like in numbers: searching 130-odd
gates on 10-80 trades always finds something that looks 20-35 % of the way to the oracle, and the same search on
random outcomes finds the same.

**The closest miss, and why it is not a candidate.** The four-set's `atmIv <= 0.30` gate (p = 0.06, positive in both
swaps, keeps 95 % / 100 % of the winners' money) is A-313's high-IV skip in absolute form. The nine set trades
entered at ATM IV above 0.301 were 2 wins (+1.42 L, +0.58 L) and 7 losses (-4.36 L); four of the seven are the
19 - 27 Oct high-VIX week that A-313 already identified as the cluster behind the in-sample result. The gate's
whole gain comes from the H1-chosen threshold applied to H2 (+3.39 L); the H2-chosen threshold applied to H1
earns +0.39 L. And the largest etr winner on record, 1 Oct (+8.45 L), was entered at ATM IV 0.2985: 0.0025 below the
cut. A rule whose biggest winner survives by a quarter of a vol point is a coin, not a gate. A-313's percentile
version of the same idea cost -13.7 L on the fuller test. It stays where A-313 left it: not a rule. If the user wants
it watched, the forward count is cheap (entries at ATM IV >= 0.30, win rate and net, read at 20 such entries), but
it must not gate anything.

Other rows worth a sentence: mac-v34's "no entries before ~11:00" is A-316's hour filter, which failed on the fuller
set and fails here on the permutation test; obc-v13's ivSkew gate earns everything in one swap and nothing in the
other; brtr-v1's VWAP-distance gate is the A-317 forward item (mac-v14), read ~3 Dec, not a new finding.

## 5. Baselines the pattern books assume

| member | with VWAP: n, win rate, net | against VWAP: n, win rate, net | OI with the trade (oiZ_with > 0): n, win rate, net | OI against: n, win rate, net |
|---|---|---|---|---|
| brtr-v1 | 76, 24%, +688,848 | 6, 50%, +5,012 | 46, 20%, +219,779 | 36, 33%, +474,081 |
| obc-v13 | 21, 62%, +2,165,539 | 3, 100%, +1,267,239 | 21, 71%, +3,411,391 | 3, 33%, +21,386 |
| mac-v34 | 27, 56%, +713,178 | 28, 46%, +522,742 | 32, 53%, +759,770 | 23, 48%, +476,150 |
| wbr-v13 | 12, 92%, +3,222,714 | 3, 100%, +112,792 | 15, 93%, +3,335,506 | 0 |
| etr-v1 (set) | 10, 50%, +1,717,474 | 0 | 9, 44%, +1,482,728 | 1, 100%, +234,746 |
| four-set | 52, 50%, +3,518,745 | 17, 65%, +1,700,129 | 50, 52%, +4,528,742 | 19, 58%, +690,133 |

"OI must confirm the entry" is the user's standing idea. On brtr-v1 the 36 entries with near-ATM OI flow *against* the
trade made more (+4.74 L, 33 % won) than the 46 with it (+2.20 L, 20 % won). On obc-v13 the split is by construction
(the strategy requires the burst). On mac-v34 it is 53 % vs 48 %. Nothing here supports an OI confirmation gate on
any member, which is A-324's result again.

## 6. What this says about the user's specification

1. **"Enter only when the data supports it."** The ceiling of that rule is the skip-every-loser gap: Rs 20 L across
   the five earning members on these 28 days, against Rs 104 L earned. The data at entry (50 features the engine
   itself sees, searched both ways with a held-out half) recovers none of it that a shuffle would not also recover.
   This is the fifth time the same answer has come back (A-094, A-313, A-314, A-316, A-351), now with a permutation
   test behind it.
2. **"Never miss a good opportunity."** Every gate in section 4 that improved one half removed winners in the other:
   the best four-set gate keeps 95 % of winners' money in one half, the brtr gate 88 %, the etr gate 71 %. There is no
   gate on record that keeps all the winners, and the biggest winners sit at the edges of the feature ranges
   (etr 1 Oct at IV 0.2985, obc 15 Oct at IV 0.29 in a high-VIX week).
3. **"Predict the target and exit dynamically."** The exit-at-MFE ceiling is 2.5 - 40 times the entry ceiling, so this
   is where the money would be, but it is a ceiling that knows the peak after the fact. The tested approximations
   (fixed target, partials, trails, MFE trail A-352, breakeven A-311, profit lock etr-v7, IV-collapse A-312,
   OI-against A-153, writer-flip A-325) all kept less of the move than holding to the late flat (A-351: trails kept
   0 - 45 % of the best move, FLAT_BY 70 - 97 %). The winners' giveback in section 3 is the fee for the runners.
4. **"Win only, no exception."** On these 28 days the five earning members won 84 of 186 trades (45 %) and made
   Rs 104 L. Oracle T would raise that to 100 % won and Rs 124 L. The 84 winners are the system; the 102 losers are
   its cost of being in the trades the winners come from, and no feature at entry tells them apart.

## 7. Not done, and what would change the answer

- No new replay, no held-out session read, nothing deployed; the live six are as A-356 left them.
- mac-v34's 28 days mix three images (a337-x, mac40-local, unknown); the trades are the same strategy file.
- etr-v1 and ecr-v11 come from the shared-capital set, where a skipped trade would free capital for others; that
  knock-on is not modelled (it is the same simplification as A-313 stage 1).
- The gate search is single-feature with one threshold. A two-feature or model-based gate would have more capacity
  and, on 10 - 80 trades, more ways to fit noise; A-094 already tried the model form on 18 inputs and lost.
- What would change the answer: a feature that is positive in both swaps, keeps the winners, and beats 200 shuffles
  on 20 forward sessions of own capture, registered before the sessions are run. None is proposed from this study.
