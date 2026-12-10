# Udemy — "Market Structure with Top Price Action Institutional Secrets" — honest review

Personal research notes from the user's Udemy subscription, read 19 Nov 2026. **Nothing here is registered or
tested.**

- **Course:**
  - Id 6639787, by "Next-Gen Trading & Tech" (the instructor gives no name).
  - Headline: "Learn World's **90% Accurate** Top Price Action Techniques … intraday Deep Secrets".
  - Rating 4.38 (102). Updated 30 Sep 2025.
- **Lecture link:** `https://www.udemy.com/course/intraday-trading-with-price-action-institutional-secrets/learn/lecture/<id>`.
- **How it was read:**
  - All **26 published lectures** (24 videos, 2 exercise articles) were read in full from their English captions,
    which are the narration word for word.
  - **Frame-by-frame review done 19 Nov:** one frame every 60 seconds across all 24 videos (355 frames covering
    21,418 s), plus 3 higher-resolution re-captures. Every frame is logged against the narration in
    [`market-structure-institutional-secrets-frame-review.md`](market-structure-institutional-secrets-frame-review.md).
    The 3 key frames are kept in `market-structure-frames/` (git-ignored, course material).
  - Still not done: watching continuously (motion between the 60-second samples) and listening to the audio. The
    narration comes from the captions.
  - The notes are in my own words; no course text is copied.
- **Format and markets:** PowerPoint slides plus freehand drawing on TradingView / MT4. Mostly **gold (XAUUSD) on
  1-hour / 4-hour charts**, some Bitcoin and forex. The instructor says he is a **positional trader holding for
  weeks to months**.

---

## 0. Verdict first (brutally honest)

1. **The course is unfinished, and the missing part is the part in the title.**
   - Udemy lists 44 lectures; **only 26 are published**.
   - The lectures repeatedly defer the actual "institutional secrets" — order blocks, fair value gaps (FVG) as a
     strategy, the liquidity / stop-hunt section, volume confirmation, Fibonacci, and the final "Secrets of
     Institutions" strategy module — to sections that **do not exist**.
   - Mid-course the instructor says he had been on vacation and resumed recording.
2. **The "90 % accurate" headline is not supported anywhere.** No backtest, no trade log, no statistics.
   - The only numbers are spoken assertions: a first retest of a "fresh" zone works "60–70 %" / "70–80 %"; flip
     zones are retested "70–80 % of the time"; a mitigated zone "30–40 %".
   - All chart examples are picked after the fact; failures get after-the-fact reasons (no level, no volume,
     "weak" pattern).
3. **It argues against its own testability:** price action "cannot be coded or backtested automatically … that's
   why it has very good accuracy". That is a red flag. A rule that cannot be stated cannot be checked. Everything
   it does state precisely is checkable — and the checkable cores have been checked here (section 4).
4. **The content is the standard "smart money concepts" vocabulary**, explained at beginner level with heavy
   repetition:
   - swing highs and lows, HH / HL / LH / LL;
   - break of structure (BOS) and change of character (CHoCH);
   - internal vs external structure;
   - textbook candlesticks;
   - static / dynamic S/R (MA 50 / 200);
   - flip zones;
   - liquidity above equal highs / below equal lows;
   - supply / demand zones, fresh vs mitigated;
   - imbalance / FVG (defined only);
   - "refined" multi-timeframe zones;
   - entry on a candle pattern at the zone.

   Nothing is specific to Indian index options, and nothing is new to this system.
5. **There is repeated upselling** of the author's other courses (candlesticks, chart patterns with volume, Elliott
   waves).
6. **Is there anything to test?** Not really.
   - The mechanical cores either failed here already or are too loosely defined to test as taught (section 4).
   - The one idea with no direct ledger test, "fresh vs mitigated" zones, rests on undefined zone rules. Any
     version I coded would be my rules, not the course's.

**Recommendation: nothing from this course for the system. No registration.**

---

## 0a. What the video showed (frame-by-frame review, 19 Nov)

1. **The only real P&L on screen is the instructor's own MT4 account**, shown in lecture 1 and again in lecture 2:
   - 7 open XAUUSD buy positions, opened 6 Jan – 19 Mar 2025 at 2,635–2,920, with stops moved to about entry;
   - price 3,320, roughly +$111K floating on an $11,223 balance (equity $122,280);
   - that is multi-month position trading through the 2025 gold rally, **not** the intraday method the course
     teaches. Whether the account is demo or live is not shown, and no closed-trade history appears.
2. **Where the content came from:**
   - lecture 18 at 750 s: the slide's "institutional interest" explanation of liquidity is the same text as a
     Google AI answer shown on screen for the search "buy side liquidity explain";
   - lecture 12 at 330 s: the candle comparison table is read from an Indian broker's blog;
   - lecture 8 at 150 s: the recording shows the Udemy instructor "Marketplace insights" page searched for
     "Price Action".
3. **The missing "secrets" modules exist only as a Word outline** (lecture 23 at 930 s): Module 6 Entries &
   Triggers, Module 7 Liquidity Concepts & Stop Hunts, Module 8 Advanced Trend Reading.
4. **Every chart example in all 24 videos is a hand-drawing on an already-finished chart:** circles, ticks,
   arrows and boxes added after the move.
   - No frame shows an entry with time, price, stop and outcome.
   - No slide carries a statistic. The spoken percentages (60–80 %) appear nowhere on screen.
   - Where price later broke a marked level in the same frame, it was not discussed (e.g. lecture 16, 750 s).
5. **Indicators are on the charts despite the "no indicators" message:** MA 50 / 200 on most TradingView charts;
   a moving average and arrow markers on MT4.

The frame review **strengthens the verdict**: there is no evidence in the video either, only hindsight drawings,
material assembled from web sources, and an outline in place of the promised strategy modules.

---

## 1. What is taught (by section)

### 1.1 Introduction (L1–L5)
- **The no-indicator argument:** indicators lag, "price is the only leading indicator". If you must use one, use
  MA 50 / 200.
- **Entry style used throughout:** break of a level → retest → lower-timeframe candle confirmation (engulfing,
  morning star) in the higher-timeframe trend direction.
- **Psychology:** patience, no FOMO, keep a fixed stop. 40–50 % win rate with 1:2 – 1:3 reward-to-risk "is fine".

### 1.2 Market structure (L6–L10)

| Concept | Definition as taught |
|---|---|
| Swing high / low | A candle higher / lower than "the surrounding candles" (no count given) |
| Trend | Uptrend HH + HL; downtrend LH + LL; otherwise a range. No trading inside a range: wait for the break |
| **BOS** | Break of the prior swing high (uptrend) or swing low (downtrend) = continuation; a range break also counts |
| **CHoCH** | The first break of a minor swing **against** the trend (e.g. the last HL in an uptrend) = early reversal warning. A trend change is "confirmed" by CHoCH followed by a BOS in the new direction; then trade pullbacks |
| External vs internal | Higher timeframe (4-hour / daily) = bias; lower timeframe = timing. Enter when a lower-timeframe CHoCH + BOS lines up with the higher-timeframe trend, plus a checklist (pattern, volume, later FVG / order block) |
| Aside | Fibonacci pullback to 0.5–0.618 (sometimes 0.382) plus a candle pattern = entry |

Not defined: whether a "break" means a close or a wick; how many candles make a swing.

### 1.3 Candlesticks (L11–L15)
- Textbook material. Wicks show pressure. Rejection candles (long wick) mean reversal at levels; acceptance candles
  (big body, small wicks, price stays) mean continuation.
- **Patterns covered:** pin bar, doji variants, marubozu, hammer / inverted hammer / shooting star / hanging man
  (named by location), engulfing (enter on the retest to shrink the stop), inside bar (trade the mother-bar break),
  outside bar.
- **Morning / evening star is "valid" only if** the 3rd candle is bigger than the 1st and its volume exceeds the
  previous two.
- **L15:** candles alone mean nothing without context (level, trend, volume, premium / discount zone, structure,
  multiple timeframes).

### 1.4 Support / resistance and liquidity (L16–L20)
- **"True" S/R:**
  - traditional swing lines are not enough; "true" levels are liquidity zones, order blocks, FVG, volume nodes, and
    round numbers (gold 3370, 3500);
  - the same level on 3–4 timeframes is stronger;
  - entry needs a candle pattern at the level on 1 hour → 30 minutes → 15 minutes (never lower); no pattern means
    expect the level to break.
- **Dynamic S/R:** MA 50 / 200 (also "50 EMA"). **Checklist example:** CHoCH + BOS + dynamic resistance + candle
  pattern (+ FVG), all the same way. Any opposite signal on 5–30 minutes means wait.
- **Flip zone:** broken support becomes resistance; sell the retest only with confluence.
- **Liquidity:** stops cluster above equal highs / below equal lows. "Institutions" push price through them to fill
  size, then reverse (stop hunt). The pattern is said to show best around news.

### 1.5 Supply / demand (L21–L26)
- **Institutional order flow:** accumulation = a sideways range near support; distribution = a range at resistance.
  Retail traders should wait for the liquidity grab, then enter, and should not place stops just beyond swing
  points.
- **Supply / demand zone:** the base or consolidation where a sharp move (long-bodied candles) began.
- **Fresh vs mitigated:**
  - **fresh** = never revisited; its first retest is "most probably" a reversal;
  - **mitigated** = already revisited; weaker with each touch.
- **Imbalance / FVG:** long-bodied candles with small opposite wicks; FVG = the gap between candle 1 and candle 3
  of a 3-bar move; price tends to return to it.
- **Four "refined" entry techniques** (zones narrowed down from 1 hour → 15 minutes → 5 minutes):
  1. A limit order at the zone (no confirmation).
  2. **A confirmation entry** — a rejection or engulfing / star at the zone. This is the one the instructor uses.
  3. Break and retest of the zone.
  4. A wick into the zone / liquidity sweep, then entry.
- **Entry confirmation:** a bounce or reaction at the retest, engulfing at the zone, an inside-bar rejection at a
  key level (then trade its break).
- **Advice:** trade with the trend; "reversals are difficult".

---

## 2. What is missing (promised but not published)

The lectures refer to these sections, which do not exist in the 26 published lectures:
- order blocks and breaker blocks;
- the FVG strategy;
- the liquidity concepts / stop-hunt section ("we have a whole section");
- volume confirmation for breakouts and patterns;
- Fibonacci;
- volume spread analysis (selling climax);
- the final "Secrets of Institutions" module, where the strategies were to be assembled.

---

## 3. Contradictions

- **"Cannot be backtested"** (L4), yet "backtest your strategy thoroughly" (L25).
- **"Don't trade reversals, go with the trend"** (L26), yet most worked examples are reversals at zones:
  liquidity grabs, CHoCH, stars at demand.
- **Indicators are a "myth"** (L3), yet MA 50 / 200 dynamic S/R is a checklist item (L17).
- **"90 % accurate"** (headline) vs "40–50 % win rate is fine with 1:2–1:3" (L5).

---

## 4. Prior evidence in this repo

| Course idea | Mechanical core | Ledger / study | Result here |
|---|---|---|---|
| Liquidity sweep / stop hunt, then reversal | A failed break of a level, then fade | A-391 sweep reversal (PF 0.54), A-038 failed breakout (PF 0.97, held-out < 0), A-039 range-edge fade (PF 0.47), A-012 break-reclaim | **FAIL** |
| CHoCH / reversal at a level after a trend | Structure flip | A-038, A-333 mac reverse (−6.0 L), A-012; A-344 absorption reversal at a Fibonacci discount: INSUFFICIENT (2 trades) | **FAIL / unproven** |
| BOS → retest → continue (flip zone) | Break-retest | brtr-v1 (A-037 / A-355): **PASS, live** | Already in the system |
| Supply / demand zones, "true" S/R, round numbers, HTF confluence | Levels as reaction points | A-315 (levels hold no better than placebo), swing-zones study 17 Oct, A-400 level trader FAIL, A-069 levels | **FAIL** |
| Candle-pattern confirmation at a zone | 1–3 candle entry | A-200 (−2.09 % / trade), A-202 (0 / 15), A-201 | **FAIL** |
| Pullback in a trend at MA 50 / dynamic S/R | Pullback continuation | A-035, A-354, A-410 | **FAIL** |
| HTF bias + LTF timing | Multi-timeframe filter | A-206 (multi-timeframe agreement FAIL), A-386 (multi-timeframe OI trend FAIL) | **FAIL** |
| Fresh vs mitigated zone (first retest strongest) | Touch count at a zone | Not tested as such; break-retest uses the first retest (brtr retest within 20 min); the binary course's "1st / 2nd retest only" was listed as P3 (not run) | **Untested**, but the zone itself is undefined in the course |
| Accumulation / distribution "by institutions" | Narrative | — | Not testable as taught |

---

## 5. Recommendation

- **Do not register anything from this course.** Its testable mechanics are covered by failed or live rows above.
  Its "secrets" are not in the published material. What remains is narrative ("institutions fill orders at
  liquidity") applied after the fact.
- If the "fresh vs first retest" idea interests you, the cleanest place to test it is not this course's undefined
  zones. It is a one-parameter shadow variant of the live brtr-v1: count prior touches of the broken level and skip
  later retests. That is the binary-options course's P3, still open.

### Lecture index

| # | Id | Topic |
|---|---|---|
| L1–L5 | 50532135, 50534993, 50535033, 50535047, 50535057 | Introduction, indicators, psychology |
| L6–L10 | 50539485, 50539497, 50539505, 50539511, 50539517 (article) | Market structure, swings, BOS / CHoCH, internal / external, exercises |
| L11–L15 | 50568265, 50568267, 50568271, 50568273, 50568279 | Candlesticks, rejection / acceptance, patterns, context |
| L16–L20 | 50614251, 50614255, 50614259, 50614265, 50614271 (article) | True S/R, dynamic S/R, flip zones, liquidity, exercises |
| L21–L26 | 50614279, 50614287, 50614285, 50614291, 50614295, 50614301 | Institutional order flow, S&D zones, imbalance, fresh / mitigated, refined entries, confirmation |
