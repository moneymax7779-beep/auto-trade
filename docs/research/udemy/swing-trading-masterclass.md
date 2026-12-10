# Udemy — "Swing Trading MasterClass – A Complete Trading Strategy" (Syed Rahman) — strategy documentation

Personal research notes from the user's Udemy subscription, read 19 Nov 2026. **Nothing here is registered or
tested.**

- **Course:**
  - Id 1400902, by Syed Rahman.
  - 54 items, about 5 h. Rating 4.41 (2,960). Updated 21 Sep 2024.
  - Pitched for "Stocks, Forex, Cryptocurrency".
- **Lecture link:** `https://www.udemy.com/course/advanced-swing-trading-strategy-master-of-all-strategies/learn/lecture/<id>`.
- **Instruments in the examples:** forex pairs (EURUSD, GBPJPY, NZDCAD, GBPAUD, AUDCAD) and silver, on **4-hour and
  daily** MetaTrader 4 charts, 2009–2017.
- **What could be read:**
  - **None of the 35 videos has captions in any language.** The narration could not be read.
  - Instead, all **17 written articles** were read in full. They include the instructor's own section summaries
    for sections 2, 3, 4 and 5, which restate every lecture's rules.
  - **13 video frames** were sampled (2 of them showed only a title slide or a screen recording of the course page) from the core lectures (tops/bottoms, the main strategy, the EMA entry, the
    Fibonacci retracement and expansion, and the three "invalid swing" types) to check stops, targets and anchors.
  - 8 frames are kept in [`swing-trading-masterclass/`](swing-trading-masterclass/), which is **git-ignored**:
    course material, private reference only.
- **Coverage:** the rules below are complete as far as the written summaries go. Any extra detail spoken only in the
  videos (for example, exact stop buffers) is not covered.
- The notes are in my own words; no course text is copied.

---

## 0. Verdict first (brutally honest)

1. **This is a textbook multi-day trend-pullback method**, built for 4-hour and daily forex charts:
   - define the trend by swing structure;
   - buy higher lows in uptrends / sell lower highs in downtrends;
   - enter only on a reversal candle, optionally confirmed by EMA 30 / 50, support / resistance or a Fibonacci
     retracement;
   - targets by Fibonacci expansion.

   The instructor himself says charts **below 15 minutes are noise** and swing trading starts at **4 hours**. Our
   system holds intraday options and is flat by 15:15.
2. **No evidence.** There is no backtest, trade log, win rate or result anywhere in the written material.
   - The one numeric claim — **"80 % of the time market will reverse after a reversal candle"** — is backed by six
     hand-picked chart screenshots.
   - Here, candle-pattern entries failed when counted: A-200 lost 2.1 % a trade over 233 trades; A-202 had 0 winners
     in 15.
3. **Heavy upselling throughout:**
   - The author's other courses (reversal candles, currency-pair selection).
   - A Facebook group.
   - Repeated requests for five-star ratings.
   - A recommended offshore broker (FBS, regulated by Belize's IFSC), promoted for **"up to 1:3000 leverage"** and a
     **100 % deposit bonus**. That is a red flag for any beginner and has nothing to do with Indian index options.
4. **Almost every mechanical idea here has already been tested on our indices and failed** (section 5):
   - pullback continuation in a trend;
   - candle-pattern entries;
   - levels as reaction points (including Fibonacci-style "zones");
   - box / range breakouts;
   - fixed targets that cut runners.
5. **The only thing not tested here is the course's actual domain: multi-day swing trades on the daily chart.**
   - That is a different product from our intraday option buying: positional futures or longer-dated options,
     overnight risk and margin.
   - It would also be a small sample on our data. 2024–26 Upstox bars give about 660 daily bars per index, which
     means a few dozen setups at most.
   - **Recommendation:** nothing from this course for the intraday system. A daily-bar screen only if the user wants
     to open a positional track.

---

## 1. Course structure

| Section | Content | Read from |
|---|---|---|
| 1 Introduction | Welcome, playback speed, community / checklist (articles), rating request | articles |
| 2 Price-action basics | What price action is; candlesticks; demand and supply; support / resistance zones (2 parts); valid vs invalid tops and bottoms; swing points; risk / reward | section 2 summary + candlestick article + fig. 01 |
| 3 Main steps | Swing trading strategy parts 1–5: trend, trading point, reversal candle; uptrend and downtrend confirmation | section 3 summary + fig. 02, 03 |
| 4 Advanced entry and exit | Entry with EMA 30 / 50 (parts 1–3); with S/R (4–5); with Fibonacci retracement (6–8); stop-loss article (a YouTube link only); exits with Fibonacci expansion (parts 1–3); "more indicators not needed" | section 4 summary + fig. 04, 05 |
| 5 Invalid swing points | Type 1 (consolidation, then the trend restarts), Type 2 (a long range at a trend end, trade the breakout), Type 3 (a range at a swing point within a trend, trade the breakout) | section 5 summary + fig. 06–08 |
| 6–9 | Time-frame selection (article), conclusion, checklist download, promotions for other courses, broker recommendation | articles |

---

## 2. Definitions

| Term | Rule as taught |
|---|---|
| **Healthy candle** | Body larger than its wicks |
| **Valid top** | Formed after at least **3 healthy bullish candles** rising from the prior bottom (fig. 01) |
| **Valid bottom** | Formed after at least **3 healthy bearish candles** |
| Invalid top / bottom | A swing point formed with fewer than that (small counter-moves); trends contain a mix of both |
| Swing points | Uptrend: higher highs (HH) and higher lows (HL). Downtrend: lower highs (LH) and lower lows (LL) |
| **Trading points** | HL in an uptrend (buy only); LH in a downtrend (sell only). Never trade against the trend |
| Support / resistance | Zones at prior swing lows / highs; a broken level flips role |
| Reversal candles (the 4 the author trades) | Pin bar, engulfing, inside bar, piercing line / dark cloud cover (plus doji, three white soldiers) |
| Risk / reward | Basic method: target 2 × stop (1:2); can be 1:3 or more on trends |

---

## 3. The strategy

### 3.1 Basic three steps (section 3, fig. 02, 03)
1. **Trend confirmed:** wait for **two back-to-back HH and two HL** (uptrend), or two LH and two LL (downtrend).
2. **Trading point:** the **3rd higher low** (HL3) in an uptrend, or the **3rd lower high** in a downtrend, and each
   one after that.
3. **Trigger:** a strong reversal candle at that point, in the trend direction.
   - **Entry:** at the close of that candle.
   - **Stop:** just beyond the swing extreme / signal candle (below the HL for a buy; fig. 02).
   - **Target:** 1:2.

### 3.2 Advanced entry filters (section 4; any one or more)
- **EMA 30 and EMA 50** as dynamic support / resistance (fig. 04):
  - buy when a bullish reversal candle at a swing low **closes above** the EMAs in an uptrend;
  - sell when a bearish one **closes below** them in a downtrend.
- **Support / resistance:** the reversal candle also sits on a prior S/R zone, i.e. a confluence.
- **Fibonacci retracement** of the last impulse leg: a reversal candle at **23.6 / 38.2 / 61.8 %** marks the end of
  the correction.
- The author says EMA 30 / 50 + S/R + Fibonacci retracement is enough. Stochastic, RSI, MACD and Bollinger Bands are
  optional and "not recommended".

### 3.3 Advanced exit: Fibonacci expansion (section 4, fig. 05)
- **Anchors:** impulse start → impulse end → the retracement extreme (a three-point expansion).
- **Targets:** projected from the retracement point at **61.8 → 78.6 → 100 → 161.8 %**.
- **Rule of thumb:**
  - retracement **< 50 %** of the impulse → aim for the 61.8 / 78.6 levels;
  - retracement **> 50 %** → aim for 100 / 161.8.
- **Stop:** below the retracement low (fig. 05).
- The author says he uses only this tool for profit targets.

### 3.4 Invalid swing points (section 5, fig. 06–08)
- **Type 1 — consolidation, then the trend restarts:**
  - price breaks the prior downtrend's last LH, then chops (no valid bottom), then makes a valid HH and a valid HL
    **above the old LH**;
  - a reversal candle at that HL is a buy **without waiting for two HH / HL**. Mirror for sells.
- **Type 2 — long range at a trend's end, on strong S/R:**
  - trade the **close of the range-breakout candle** in the new direction; no 2 × HH / HL wait;
  - stop around the range (fig. 07);
  - the author warns that the old trend often resumes after the break; if so, trade the old trend again.
- **Type 3 — range at a swing point inside a trend:**
  - buy the close of the candle that breaks the range high (sell the range low);
  - or place a pending order a few pips beyond the range.

### 3.5 Time frames (article)
- Below 15 minutes is "noise".
- 15 minutes to 1 hour is readable.
- **4 hours and daily** are the swing time frames; the author prefers 4 hours. Higher time frames give the bias for
  lower ones.

---

## 4. Contradictions and gaps

- **"Never trade without a reversal candle"** (the section 4 note), yet the Type 2 / Type 3 entries are on any
  range-breakout candle.
- **"Three healthy candles" makes a valid swing,** but "healthy" (body > wicks) and the stop buffer are not
  quantified beyond that.
- **The basic 1:2 target is called "not ideal for trends"** a section later and replaced by Fibonacci expansion,
  with a 50 %-retracement rule of thumb and no evidence for it.
- **Type 2 admits the breakout often fails** ("the old trend resumes"); no rule says when to give up.
- **The stop-loss lesson is a link to an external YouTube video,** not part of the course.

---

## 5. Prior evidence in this repo (checked before proposing anything)

| Course idea | Mechanical core | Ledger / study | Result here |
|---|---|---|---|
| Buy HL / sell LH in a confirmed trend on a reversal candle; EMA as dynamic support | Pullback continuation | A-035 trend-pullback scalper, A-354 bcr-v1, A-244 VWAP pullback, A-064 trend-day rider, A-409 / A-410 ORB + EMA9/20 pullback rider | **FAIL** (A-035 held-out −1.80 L; A-354 1 win in 22; A-410 FAIL 30 of 31 days) |
| Reversal-candle entries (pin bar, engulfing, inside bar, piercing) | 1–3 candle formation | A-200 (233 trades, −2.09 % / trade), A-201, A-202 (0 / 15); A-391 sweep reversal FAIL; the textbook review of 9 Nov | **FAIL** |
| S/R and Fibonacci retracement zones as reaction points | Levels | A-315 (levels hold no better than placebo); swing-zones study 17 Oct (392 index-days: turns don't cluster at levels); A-344 Fibonacci-discount absorption reversal INSUFFICIENT (2 trades) | **FAIL** / weak |
| Range breakout at a swing point (Types 2 / 3) | Box break | A-414 (7 OR / compression / level rules all lose 2024–25), A-417 srb FAIL, A-244 squeeze PF 0.26 | **FAIL** |
| Fibonacci-expansion / fixed targets | Target exits | A-438 fresh-top target FAIL; brtr-v1 (no target, VWAP trail) beats every target variant (A-349 / A-355); A-385 exits leave +58 L on trend days | **FAIL** for our runners |
| HH / HL structure as a trend filter | Swing structure | A-394–A-396 regime / trend gates FAIL; A-081 trend state FAIL | **FAIL** as an intraday gate |
| **Multi-day swing trading on the daily chart** | Positional | No multi-day trade in the ledger (also C6 dead-cat bounce, untested) | **Untested** — outside the intraday system |

---

## 6. Candidates (not registered; the user decides)

| ID | Candidate | Cost | Prior | Recommendation |
|---|---|---|---|---|
| — | Any intraday use (pullback entries, Fibonacci zones, EMA 30 / 50, range breaks, Fibonacci targets) | — | Tested and failed (section 5) | **Do not register** |
| W1 | **Daily-chart swing screen (descriptive, index points):** NIFTY + SENSEX daily bars built from Upstox 1-minute history (Jan 2024 – Sep 2026). Course rules exactly: valid swings = 3 healthy candles, trend = 2 HH + 2 HL (mirror), entry at the close of a reversal candle at HL3+ that closes above EMA 30 / 50; stop below the HL; targets by Fibonacci expansion per the 50 % rule, vs a 1:2 target | Small | Low; small sample (~660 daily bars per index → likely < 40 setups) | Only if the user wants to explore a **positional** (multi-day) track. It would need futures or longer-dated options, overnight risk and a separate risk policy, none of which exists now. Bar days → needs the user's go-ahead |

**Bottom line:** the course teaches a generic, untested multi-day forex method. Nothing in it is new to the
intraday system, and its intraday-transferable parts have all failed here before.

---

## 7. Index of what was read

- **Articles (all read):**
  - 8588616 · 10156902 · 8727312 · 8440448 (candlesticks)
  - 13185314 (section 2 summary) · 13185318 (section 3 summary)
  - 27751542 (the reversal-candle note, with the "80 %" claim)
  - 35114378 (stop loss: YouTube link only) · 8624304 (more indicators)
  - 13185322 (section 4 summary) · 13185328 (section 5 summary)
  - 8311642 (time frames) · 8306154 (conclusion) · 16474074 (checklist)
  - 8406348 / 12770319 (course promotions) · 14300764 (broker recommendation)
- **Videos (no captions; frames only):**
  - 8299568 (tops / bottoms) · 8299608, 8299616 (main strategy)
  - 8299672 (EMA entry) · 8299712 (Fibonacci retracement)
  - 8299752 (Fibonacci expansion)
  - 8299846 (invalid type 1) · 8299878, 8302241 (types 2 / 3)
  - 14040515 (course update: a screen recording of the course page)

| Fig | File (git-ignored) | Shows |
|---|---|---|
| 01 | `01-valid-invalid-tops-bottoms.jpg` | Valid vs invalid tops and bottoms (3-candle rule) |
| 02 | `02-basic-entry-stop-1to2-target.jpg` | EURUSD 4-hour: buy at an HL, stop below it, target 1:2 |
| 03 | `03-downtrend-lower-high-sells.jpg` | NZDCAD daily: sells at every lower high |
| 04 | `04-ema30-50-higher-lows.jpg` | GBPJPY daily: higher lows above EMA 30 / 50 |
| 05 | `05-fib-expansion-targets.jpg` | EURUSD 4-hour: three-point Fibonacci expansion (61.8 / 78.6 / 100 / 161.8), stop below the retracement low |
| 06 | `06-invalid-swing-type1-buy.jpg` | Silver 4-hour: type 1 buy after a consolidation |
| 07 | `07-range-breakout-sell-stop.jpg` | EURUSD 4-hour: type 2 range-break sell, stop at the range |
| 08 | `08-range-at-swing-point.jpg` | AUDCAD daily: a range at a swing point |
