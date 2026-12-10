# Market mood engine: the crowd's state every minute, and what it predicts

20 Nov 2026. Request (user): know the mood and psychology of the market from our data, recalculated every minute with
the data as it arrives, keeping the whole day (and history) in mind, predicting with accuracy, and say what extra data
is needed to be sure.

## 1. The honest starting point

We have already tested most single "flow tells direction" ideas, on real data, and they failed:

| Test | Idea | Result |
|---|---|---|
| A-068 | ATM ±2 put−call OI change → next 30/60 min | IC −0.03, right 8 of 16 days |
| A-094 | 18 flow + price inputs → rest-of-day direction | no usable signal |
| A-383 | option aggressor flow → next 5 min | +0.45 bp, a price echo |
| A-384 | stocks lead NIFTY | +0.43 bp, real but too small |
| A-386 | multi-timeframe OI agreement | adds nothing over price |
| A-506 | OI / volume / book / IV at a reversal signal | AUC 0.31–0.56, nothing separates |
| Day regime | price alone, rest-of-day direction | 47–57 % (coin flip) |

What did work:

- **Volatility is forecastable.** Recent realized vs implied variance explains about 22 % of the next 30–60 minutes'
  variance (A-382). How much the market will move is far easier than which way.
- **Strong states persist.** A strong 11:00 state (move > 0.3 × prior range, VWAP and the opening range agreeing) ends
  as a trend the opposite way only 1–3 % of the time, and as a trend its own way 34–45 % (base rate 17–22 %).
- **Trend days carry the money.** The live five make 95 % of their profit on caught trend days (A-411).

So the realistic promise is not "predict direction with accuracy". It is:

1. a **mood reading** every minute: who is in control, how strongly, how afraid, who is trapped, and what kind of
   day it is becoming (trend, two-way, pin), with the reasons shown;
2. **calibrated probabilities** for a few targets, scored against simple baselines on days the model never saw, with
   its live track record on screen. When it has no edge, it must say so.

## 2. What the mood is made of (all from data we already capture)

Each component is computed every minute and scaled against its own history **at the same minute of the day**
(09:20 volume is compared with other days' 09:20, not with 11:00).

| Component | What it measures | Inputs we have |
|---|---|---|
| **Control** | Are buyers or sellers winning right now | price vs session VWAP, EMA slopes, efficiency (net move ÷ path length), higher highs / lower lows |
| **Participation** | Is the move backed by money | futures volume vs normal, breadth (weighted advancers among the 50 / 30 constituents), futures book buy/sell quantity |
| **Positioning** | Who is adding and who is leaving | futures OI × price: long build-up, short build-up, short covering, long unwinding (5 / 15 / 30 min); option writing vs buying by strike IV near ATM |
| **Fear and greed** | How scared or complacent options are | ATM IV and its change, put minus call IV (skew), VIX change, straddle vs the move so far |
| **Walls and gamma** | Where the market is pinned or free | call / put OI walls and how they move, gamma × OI (dealer long gamma = mean-reverting, short gamma = moves extend), max pain, distance to the walls |
| **Trapped traders** | Who is likely to be forced out | failed breaks with OI added at the level, price against fresh OI, gap held or filled |
| **Context** | What kind of session this is | expiry / day before, gap vs prior range, minutes to close, the day's range so far vs normal |

The **mood** shown is a short sentence plus a few numbers, for example:
"Buyers in control (strong), backed by volume (2.4× normal) and new futures longs; options calm (IV −0.4 pt);
call wall 25,700 moving up; shorts trapped above 25,600. Day type so far: trend up (62 %)."

## 3. What it predicts (targets fixed before testing)

Scored every minute from 09:30 to 14:45, for the next 15, 30 and 60 minutes:

1. **Move size**: probability the index moves more than 1 × ATR (either way). Expected to work best.
2. **Direction given a move**: probability the move is up. Expected to be hard.
3. **Day type at the close**: trend up / trend down / two-way / narrow. Strong states are known to persist.
4. **Continuation vs reversal** of the last 30 minutes' move.

Baselines it must beat: the base rate of the same minute of the day, a price-only model, and the option straddle
(for move size). Scoring: Brier score and log loss vs baseline, calibration (when it says 70 %, does it happen about 70 %
of the time), and the result of only its confident calls.

## 4. How it is tested without fooling ourselves

- **Two data sets.**
  - About 490 bar days (Oct 2024 to Sep 2026; index, futures OI and volume, 33 strikes of option OI, constituent bars)
    carry every component except depth, IV and quote-level book data. Train on Oct 2024–Jun 2025, choose on
    Jul–Dec 2025, test once on Jan–Sep 2026.
  - The 37 own-capture tick days add depth, IV and the exact OI clock, used only as an out-of-sample check.
- **Model.** Small and explainable: regularised logistic models per target, a few interactions (e.g. positioning ×
  gamma regime), refit in walk-forward steps. No black box, because the mood must show its reasons.
- **Registration.** One ledger row (A-509) with targets, components, baselines and pass rules, before any number
  is computed.
- **Pass rule per target.** Beats every baseline on the held-out 2026 days, in both halves, calibrated within ±5
  points, and not carried by a handful of days.
- **Forward test.** Then it runs live (display only) for 20 sessions with its hit rate on screen, before any strategy
  is allowed to use it.

## 5. Additional data that would raise confidence (most useful first)

1. **More days.** The real limit. 37 tick days are about 37 independent moods; every captured day adds one. The bar
   history (490 days) is why the test is possible at all.
2. **Next-week expiry and term structure.** Near vs next expiry IV tells fear far better than one expiry. The
   far-expiry capture was built (fa3146e); its live status needs checking.
3. **Option IV history for the bar days.** Compute IV from the option bar prices (Black-76 on futures) so fear/greed
   can be tested on 490 days, not 37.
4. **Daily participant OI back to 2024** (FII / DII / Pro / client futures and options, NSE archives; collected only
   since 15 Oct). The best record of who is positioned which way overnight.
5. **Pre-open and overnight cues.** GIFT Nifty (collected since 15 Oct), USD/INR, US index futures, crude: the
   mood before 09:15.
6. **Event calendar.** RBI, CPI, Fed, budget, heavyweight results, MSCI rebalances, exchange holidays. Moods on event
   days behave differently and must be flagged, not learned blindly.
7. **BANKNIFTY / FINNIFTY / heavyweight stock futures** as cross-checks (does the bank index agree).
8. **Deeper book.** Upstox v3 full depth (30 levels) where available, for absorption at walls. Exchange trade-by-trade
   with aggressor flags is not available to us; we infer it from quotes, which A-383 showed is mostly a price echo.

## 6. Phases

| Phase | What | Output |
|---|---|---|
| M0 | Register A-509; build the component calculator (Python) on bar days and tick days; IV from option bars | per-minute mood table for ~490 + 37 days |
| M1 | Fit and score the four targets walk-forward; held-out 2026 once | pass / fail per target, calibration charts |
| M2 | For targets that pass: live per-minute computation in trading-core (features, no trading effect) + a "Market mood" panel on the index page with reasons, probabilities and live track record | display only |
| M3 | 20-session forward record; then a separate test of whether any strategy should use it (e.g. hold runners only in "trend" mood) | decision |

M0 + M1 are research only: no deploy, no change to the live set.

## 7. Decisions for the user

1. Go ahead with M0 + M1 (research only)?
2. Which targets matter most: move size, direction, day type, continuation (all four by default)?
3. Fetch the missing history now: participant OI 2024–26 (public NSE archive files) and compute option IV for bar days?
