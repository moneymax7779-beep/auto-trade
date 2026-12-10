# Seven "Golden Strategies" for intraday NIFTY / SENSEX option buying: a research review

Prepared 20 Nov 2026. Scope: the seven strategy families named in the request, judged as intraday
**option-buying** strategies on NIFTY and SENSEX weeklies. No code, architecture or roadmap.

## How to read this report

Every claim carries one of five tags. The first four are the categories the request asked for; the
fifth is this project's own replay evidence, kept apart because it is the most specific and also the
most exposed to in-sample bias.

| Tag | Meaning |
|---|---|
| **[E] Established** | Replicated, peer-reviewed or regulator-population finding, or plain arithmetic. |
| **[O] Empirical observation** | A single study, working paper or market-specific measurement; plausible but not replicated in India. |
| **[T] Theoretical explanation** | A mechanism that would produce the effect if it exists; not itself evidence that it does. |
| **[U] Unverified hypothesis** | Practitioner lore, vendor claims, or a mechanism nobody has tested on NIFTY/SENSEX. |
| **[P] Project evidence** | Replays and studies in this repository (`docs/EXPERIMENT-LEDGER.md`, `docs/studies/`), on own-capture tick days (Sep–Nov 2026) and Upstox 1-minute bars (2024–2026) with real option prices and costs. Row IDs (A-nnn) are cited. |

Two warnings apply to every **[P]** line. First, the tick-day sample is roughly 30–35 sessions from
one regime (Sep–Nov 2026), so most of it is in-sample for whatever was tuned on it. Second, a
FAIL here means "did not pass this project's pre-registered gate", not "proven to have no edge".

No numerical performance score is given to any strategy unless it comes from a cited study or a
cited ledger row.

---

## 1. Executive summary

**Bottom line.** None of the seven has a demonstrated, durable edge for intraday NIFTY/SENSEX
option *buying* across market regimes. That conclusion rests on two kinds of evidence. The
external evidence for each is weak or non-Indian. This project's own tests of all seven families
(over 130 ledger rows are cited below) found the same pattern every time: positive on the Sep–Nov
2026 tick days, which fall in one trending regime, and negative or flat on 2024–25 bars once real
option prices are used.

What separates the seven is how good their *reason to exist* is and how well that reason fits a
long-option payoff.

| Rank | Strategy | One-line judgement |
|---|---|---|
| 1 | **Trend Acceleration + Runner** | Best structural fit: a convex payoff on a convex instrument; where this project's profit has actually come from (A-411). But the documented mechanism, late-day momentum, was absent in 2026 India data (A-163), and no exit rule has been found. |
| 2 | **Opening Range Breakout** (without a mandatory retest) | Best-documented setup outside India; the opening range genuinely predicts trend days (A-395). But the edge per trade is too thin for options (A-500), and option-priced versions lost in 2024–25 (A-173, A-414). |
| 3 | **Momentum Ignition** — as a *timing device inside a trend strategy* | Pure flow and burst signals are real but tiny and short-lived (A-165, A-383, A-384, A-162). The project's best strategy (obc) uses a burst plus a trend confirmation, with positive 2026 bar results, but it has never been tested on 2024–25. |
| 4 | **VWAP + EMA Trend Continuation** | The indicator layer has no edge in the literature after costs. ma-cross works on 2026 data and loses on 2024–25; VWAP filters hurt every time. |
| 5 | **S/R Breakout + Retest** | Levels hold no more often than placebo levels (A-315). Break-retest makes money in 2026 and loses in all three bar periods (A-426). The level is not the source of the profit. |
| 6 | **Liquidity Sweep + Reversal** | Real mechanism (liquidity reversal), but continuation is the default after stops are run (Osler). Thirteen project attempts failed, and no feature separates a reversal from a pullback (A-506). Option greeks work against it. |
| 7 | **Volatility Compression → Expansion** | Its premise contradicts established volatility clustering. This project measured the opposite of the claim (A-167: compression makes an impulse 0.45× as likely), and bought straddles lose (A-285, A-291, A-513). |

**Five findings that matter more than the ranking**

1. **Regime, not strategy, explains most results.** Breakout and momentum rules win in 2026 and
   lose in 2024–25 (§2.5). Any claim about these seven needs a 2024–25 test with option prices.
2. **The intraday option buyer's problem is the implied move, not theta.** Theta is small except
   on 0DTE afternoons. The premium already prices the expected move, so a setup must predict
   direction *beyond* that (§2.1–2.2).
3. **Levels, OI and order flow add little or nothing.** Levels match placebo (A-315); OI is no
   better than price alone (§2.6); flow signals are a fraction of a basis point (A-165, A-383,
   A-384).
4. **The money is in a few trend days, and exits cannot be fixed by rules.** A perfect exit is worth
   about five times a perfect entry filter (A-357: +₹65.5 L vs +₹13.6 L), yet 0 of 45 exit overlays
   improved both halves (A-478).
5. **Retests and confirmations make entries later, not better.** Confirmation-heavy signals fire
   at a median 56 % of the move (A-386), and filters on break-retest entries all lost, even in the
   first half (A-444).

---

## 2. Ground truths that apply to all seven

### 2.1 The option buyer starts behind

1. **The premium already prices the expected move [E].** An ATM straddle costs about 0.8·σ·√T of
   spot. A buyer with no directional skill loses theta plus costs on average, whatever the setup.
   Every strategy below is therefore a claim of *directional or timing skill beyond what the implied
   volatility already prices*, not merely a claim that the index will move.
2. **Who wins in Indian F&O [E].** SEBI's studies of individual traders: 89 % lost in FY22 (Jan 2023
   study), 93 % over FY22–FY24 (Sep 2024), about 91 % in FY25 (Jul 2025) and 87.7 % in FY26 (Aug 2026).
   In FY26, 97 % of individuals mainly bought options, option sellers were the only group with a
   positive median return on capital, and about 99 % of FPI and proprietary profits came from algo
   entities. These seven strategies are, in aggregate, what the losing population trades. That is a
   base rate, not proof of impossibility.
3. **Where the volatility premium is paid [O].** Muravyev & Ni (JFE 2020; US options 2004–2015)
   found option returns negative overnight and *positive* intraday; Bhat, Pandey & Rao (J. Futures
   Markets 2024; NIFTY options 2017–2020) found short-option returns positive overnight and negative
   or insignificant intraday. Both say the same thing for this project: **an intraday buyer who is flat
   by the close mostly avoids paying the volatility risk premium.** The intraday buyer's costs are
   theta that accrues during the session, the spread, statutory costs and a lack of edge.
4. **Retail demand makes popular options dear [T/O].** Gârleanu, Pedersen & Poteshman (RFS 2009)
   show end-user demand pressure raises option prices when dealers cannot hedge perfectly. With
   97 % of Indian individuals buying, the near-ATM weekly options retail buys are the ones most
   likely to carry a demand premium. Not measured on NIFTY.
5. **0DTE buyers globally [O].** Beckmeyer, Branger & Gayda (2023, SSRN): retail SPX 0DTE traders lost
   about $358k a day after daily expiries began, with spreads about 60 % of the loss. Dim, Eraker &
   Vilkov (2024, SSRN 4692190) report that 0DTE open-interest gamma did *not* propagate index
   volatility in the US, and that 0DTEs carry the largest volatility risk premium (secondary summary).

### 2.2 Theta and break-even on a trading-time clock

Black–Scholes, NIFTY 25,000, ATM, IV 12–13 %, round-trip cost about 1.5 points (from the 22 Oct
brief, `docs/research/2026-10-22/market-research.md`) **[E, arithmetic]**:

| Contract and time | ATM premium | Decay in 15 / 30 / 60 min | Break-even move in 15 / 30 / 60 min | 1-σ spot move in 15 / 30 / 60 min |
|---|---|---|---|---|
| 0DTE at 09:15 | ~82 | 2 % / 4 % / 8 % | 6 / 10 / 16 pts | 41 / 58 / 82 pts |
| 0DTE at 12:00 | ~61 | 4 % / 7 % / 16 % | 7 / 12 / 21 pts | same |
| 0DTE at 14:00 | ~40 | 9 % / 18 % / 42 % | 10 / 16 / 31 pts | same |
| 1 DTE, open | ~107 | 1 % / 2 % / 4 % | 5 / 7 / 12 pts | 38 / 53 / 76 |
| 3 DTE, open | ~151 | 0.5 % / 1 % / 2 % | 5 / 6 / 9 pts | — |

Theta alone is a small hurdle against a typical move, except 0DTE after about 13:30, where it is
1–2 % of premium per minute. The real hurdles are (a) the move the implied volatility already
prices, (b) the spread in a fast market, and (c) the stop being hit by noise before the move.

### 2.3 When the direction is right and the buyer still loses

These apply to all seven strategies; the per-strategy sections name which ones dominate.

| # | Mechanism | Typical setting |
|---|---|---|
| L1 | **Move smaller than priced.** The index goes the right way by less than the break-even in §2.2 or than the implied move. | Midday drift, quiet days. |
| L2 | **Move too slow.** Theta accrues faster than delta earns. | 0DTE after 13:30; slow grind trends. |
| L3 | **IV contraction.** Morning IV (overnight and event variance still in the price) bleeds off after the open; after scheduled events (RBI, Budget, US data) IV collapses. | Buying at 09:15–09:30; buying into events. |
| L4 | **Spot–vol correlation.** Index IV rises when the index falls and falls when it rises (India VIX's asymmetric response is documented, see §11). A call bought on a rally loses some vega as it gains delta; a put bought on a fall gains both. **[E for the asymmetry; magnitude on NIFTY weeklies intraday: U]** | Every bullish CE trade. |
| L5 | **Spread and slippage.** The entry trigger fires exactly when the book thins and spreads widen; the stop fires into the same conditions. | Breakouts, ignition bursts, sweeps. |
| L6 | **Late entry.** The signal confirms after most of the move. A-386 found OI-plus-price trend signals fire at a median 56 % of the swing already done **[P]**. | Every confirmation-heavy rule. |
| L7 | **Noise stop.** A stop placed inside normal 1–5-minute noise is hit before the move; widening it shrinks size or raises loss per trade. | Retest entries, reversal entries. |
| L8 | **Low delta.** OTM strikes need a larger move; their gamma helps only if the move arrives quickly. | Cheap OTM "lottery" buys. |
| L9 | **Expiry-close artefacts.** On expiry days the index level freezes 15:15–15:28 while options still trade; a synthetic K + C − P is the honest underlying (project memory, expiry-close regime). | Expiry runners held to the close. |

### 2.4 Multiple testing is the dominant risk in this whole field

- Brock, Lakonishok & LeBaron (JF 1992) found moving-average and breakout rules profitable on the DJIA
  1897–1986. Sullivan, Timmermann & White (JF 1999) showed that, after correcting for the universe
  of rules searched (White's 2000 *Reality Check*), the best rule did not survive post-1986.
  Bajgrowicz & Scaillet (JFE 2012; DJIA 1897–2011) found that even with a false-discovery-rate
  method the best rules could not be picked in advance, and that *low transaction costs removed the
  in-sample performance entirely* **[E]**.
- Harvey, Liu & Zhu (RFS 2016) argue a t-statistic hurdle of about 3, not 2, for a new factor;
  Bailey, Borwein, López de Prado & Zhu (Notices AMS 2014) show how backtest overfitting manufactures
  Sharpe ratios; Bailey & López de Prado (JPM 2014) give the *deflated Sharpe ratio* **[E]**.
- Lo, Mamaysky & Wang (JF 2000) found that some chart patterns carry *incremental distributional
  information* in US stocks 1962–1996, but not that they are profitable after costs **[O]**.
- In this project, more than 500 hypotheses have been registered (A-001 to A-515). By chance alone,
  some in-sample PASSes are expected. The ledger's two-halves and held-out rules are the only defence.

### 2.5 The regime problem in this project's data

Four results in this project change how every strategy below must be read **[P]**:

1. **The tick days are one regime.** The ~36 own-capture tick days (Sep–Nov 2026) fall in a
   strongly trending stretch (NIFTY roughly 22,400 → 25,400, per A-498). Every ORB form tested has been
   positive on them (A-082, A-409, A-498) and negative on 2024–25 bars (A-173, A-414).
2. **Breakout and momentum rules lose on 2024–25 and win in 2026.** A-414 priced seven breakout rules
   (opening-range acceptance, compression, PDH/PDL acceptance, gap-fill, each with and without a
   futures confirmation) with real option bars: all lost in validation (Jul–Dec 2025), most lost in
   training (Oct 2024–Jun 2025), and as first reported six of seven won in Jan–Sep 2026. **Correction
   (20 Nov):** A-414's option prices mixed two weekly expiries on expiry day and the day before;
   re-priced with the nearest expiry only, the verdict is unchanged but the 2026 gains mostly shrink
   (R2 −0.35 %, R7 −3.37 %, the rest PF 1.05–1.10). The "wins in 2026" half of this pattern is weaker
   than first reported; the "loses in 2024–25" half stands. A-415's point-in-time
   regime gates made the earlier periods worse, not better. The same split shows in A-173 (ORB/ORC),
   A-426 (break-retest), A-162 (OI burst), A-183 (impulse scalp), A-195 (opening straddle), and for
   ma-cross (PF 0.92–0.93 on 2024–25 bars in A-168/A-310 vs 1.14 on 2026 bars in A-309).
3. **The textbook intraday-momentum effect is absent here.** A-163 tested the Gao et al. design on
   366 NIFTY/SENSEX index-days of 2026: **+0.23 bp, 95 % CI [−2.71, +3.31]**, halves +2.88 / −2.82 bp;
   forward 7–21 Oct −0.59 bp. A-164 found negative dealer gamma on only 16 % of days, with a
   same-signed but insignificant trend-efficiency difference.
4. **In-sample PASS, held-out FAIL is the common pattern**: A-035, A-037, A-066, A-076, A-082, A-085,
   A-119, A-130, A-270 and A-152 were all positive on test days and negative on held-out days.

Implication: a strategy's tick-day result says mostly how well it fits Sep–Nov 2026. The 2024–25 bars
are the only out-of-regime evidence available, and bars are coarse (A-045: entries coincide with tick
replays only partly), so they screen ideas rather than prove them.

Two cross-cutting facts that are reassuring **[P]**: costs and fills do not explain the results away
(A-320: the stressed 1 s / 25 bp lane kept 75.2 % of the base-lane total for the live set; A-359:
82 %), and most of the stressed-lane loss came from *missed* fast winners, not worse prices. And one
that is not: running several of these strategies on one capital pool costs a lot — A-360 measured
about −₹35.7 L in total against each strategy alone, −₹21.4 L of it on SENSEX expiry days.

### 2.6 Signal variables: what the evidence says before looking at any strategy

| Variable | External evidence | Project evidence | Working verdict |
|---|---|---|---|
| Price action / structure | Lo et al. 2000: some incremental information **[O]**; profitability after costs not shown **[E]** | Every entry feature in A-357 failed against shuffled outcomes (p 0.34–1.0) **[P]** | Necessary as the trigger; not sufficient as an edge. |
| Opening range | Holmberg et al. 2013 (crude oil), Zarattini et al. 2023–24 (US) **[O]**; no peer-reviewed NIFTY test | A-395: wide 09:45 OR → more trend days, +10.6 pp [CI +1.4, +20.0] on 1,352 index-days, shrinking by year (+17.4 / +11.1 / +3.3 pp) — the one pre-registered PASS about trend-day identification **[P]** | The best-founded level type for intraday use. |
| VWAP | An execution benchmark (Berkowitz, Logue & Noser JF 1988; Madhavan 2002); as a signal, practitioner and one SSRN backtest (Zarattini & Aziz 2023) **[U/O]** | VWAP-side variants of ma-cross lost on ticks (A-079, A-316: −4.13 L; A-486: −3.58 L) though a VWAP-side skip helped on bars (A-316/A-319) **[P]** | Useful as a "which side is in control" filter; no stand-alone edge shown. |
| EMA alignment / slope | Technical-rule literature: profits vanish after costs and data-snooping correction **[E]** | ma-cross (EMA9/20) is in the live set, but loses on 2024–25 bars (A-168, A-310); flat-EMA, whipsaw and higher-timeframe EMA filters all fail (A-381, A-487, A-489) **[P]** | Redundant with price relative to VWAP/OR in most tests; a smoothing device, not information. |
| Futures volume / RVOL | Volume–volatility link is established **[E]**; RVOL as a directional filter: weak **[U]** | RVOL ≥ 1 separated odb's winners only post hoc; A-378 forward test registered; A-377 conviction sizing on RVOL FAIL (p 0.88) **[P]** | Predicts *size of move*, not direction; post-hoc only so far. |
| Futures price lead | The cash index is a computed number from constituent last prices; traded futures and options usually lead it (nonsynchronous trading, Lo & MacKinlay 1990) **[E]** | A-384: stocks lead the NIFTY future by about 1 s; +0.43 bp per 60 s, below the 3 bp bar → FAIL **[P]** | A lead exists but is seconds long and smaller than costs. |
| Open interest change | Index-option PCR/OI ratios do not predict the index (Singh & Chaudhary, 2022–23 data) **[O]** | A-068 writer flow IC −0.03; A-152 OI pulse FAIL; A-162 OI burst edge gone on 166 bar days; A-232 and A-324 OI rules worse than price-only controls; A-386, A-437, A-506 FAIL. The one exception, wbr's wall-OI condition (A-339), is in-sample on 12–13 expiry days **[P]** | No incremental value found anywhere in this project. |
| Previous-day high/low | Osler (2000, 2003): published levels and round numbers interrupt trends slightly more than chance in FX **[O]** | A-315: PD/2D/3D/PM/2M levels hold no more often than placebo; A-400: prior-day levels −5.7 L vs opening levels +14.9 L (post hoc); A-414 R5 PDH/PDL acceptance lost in validation and test **[P]** | Weaker than same-day levels. |
| Support / resistance | Kavajecz & Odders-White (RFS 2004): S/R levels coincide with depth peaks in the book **[O]** | A-315 (1,049 index-days): real levels hold 45.5 % vs placebo 46.5 % (discovery), 45.7 % vs 47.9 % (validation); only weekly levels hinted better, post hoc. Swing-zones study: turns do not cluster at levels **[P]** | A level marks where liquidity *is*, not which way price goes. |
| Liquidity sweeps | Osler (JIMF 2005): stop-loss clusters produce cascades lasting hours in FX **[O]** | A-391 sweep/double-top FAIL (PF 0.54); A-506: no feature separates a real reversal from a pullback (AUC 0.31–0.56) **[P]** | Mechanism real; ex-ante classification is the unsolved part. |
| Bid/ask imbalance | Order-imbalance predictability on NSE is strong for about 5 minutes and gone by 30 (Tripathi, Dixit & Vipul, FRL 2021) **[O]**; Chordia, Roll & Subrahmanyam (JFE 2005): NYSE imbalance predictability fades within minutes **[E]**; Cont, Kukanov & Stoikov (JFEc 2014): order-flow imbalance explains *contemporaneous* price change **[E]** | A-383 aggressor flow +0.45 bp per 5 min (price echo) FAIL **[P]** | Real but faster than a 1-minute bar system and smaller than an option spread. |
| Implied volatility | Buy-when-cheap is sound in principle **[T]**; skew and IV–RV spreads carry information in US single stocks **[O]** | A-313 high-IV veto −13.74 L (skips the biggest winners); A-513: a big-move forecast is mostly IV, which is already priced; A-234 debit spreads worse than naked in every VIX bucket **[P]** | Best used as a *cost* filter (avoid rich premium), not a direction signal. |
| Realised volatility / ATR | Volatility clustering (Engle 1982; Bollerslev 1986; Corsi 2009) **[E]** | A-167: a compressed 15-min range makes an impulse 0.45× as likely (supports clustering, contradicts 'compression → expansion') **[P]** | Sizes stops and targets; forecasts magnitude only. |
| Momentum acceleration | Intraday time-series momentum (Gao et al. JFE 2018; Baltussen et al. JFE 2021) **[E, US/global]**; India unverified | A-163: no intraday momentum on NIFTY/SENSEX in 2026 (+0.23 bp, CI [−2.71, +3.31]); A-165 futures OFI +0.34 bp / 60 s, real but below the 3 bp bar **[P]** | The most promising directional input, but mostly a late-day effect in the literature. |

### 2.7 A common testing standard

Every measurement proposed below should be tested the same way, so results are comparable:

1. **Event study before strategy.** Define the event (breakout, sweep, compression end) and measure
   the *underlying's* forward return and range at fixed horizons (5, 15, 30, 60 min, close) against
   a **placebo**: the same statistic at random times of the same day and time-of-day bucket, or at
   shuffled levels. A-315's placebo design is the template.
2. **Only then translate to options** with real bid/ask fills, both fill lanes (base 250 ms / 0 bp,
   stressed 1 s / 25 bp), dated costs, and the strike rule fixed in advance.
3. **Cluster by day.** Trades on the same day are not independent; bootstrap by day (block
   bootstrap), and report how many days carry the total.
4. **Both halves and held-out.** The ledger's rules: positive in both halves of the sample, then one
   look at held-out days. Report the result with the best day removed.
5. **Correct for the search.** Count every variant tried; report a deflated Sharpe or a
   permutation p-value against shuffled entries (as A-357 and A-375 did).
6. **Regime split.** Report 2024–25 bars and 2026 separately (see §2.5).

---

## 3. Strategy 1 — Opening Range Breakout + Retest (ORB-R)

### 3.1 Definition
Mark the high and low of the first *n* minutes (ORH/ORL; *n* = 5, 15 or 30 are the common choices).
A close beyond ORH (ORL) is the breakout. The **retest** variant waits for price to come back to the
broken level, hold it, and resume; entry is on the resumption, with a stop on the other side of the
level. Option translation: buy a CE on an upside break, a PE on a downside break.

### 3.2 Foundation
- **Phenomenon.** The open is when overnight information (US session, GIFT Nifty, Asia, news) is
  priced. The opening range is the bracket in which that price discovery happens; a break says
  one side's demand outlasted the auction.
- **Why it could persist.** (a) Large orders are split and worked over hours, so order *signs* are
  strongly autocorrelated (Lillo & Farmer 2004) **[E, global]**. A morning imbalance from institutions
  executing over the day produces drift in its direction. (b) Stops cluster just beyond obvious
  levels such as the opening range; crossing them produces cascades (Osler 2005, FX) **[O]**.
  (c) If option dealers are net short gamma (Indian retail buys 97 % of individual option volume),
  their delta hedging buys rallies and sells falls, reinforcing breaks; Baltussen et al. (2021)
  link this channel to intraday momentum in 60+ futures markets **[O]**, but Dim, Eraker & Vilkov
  (2024) find no US 0DTE gamma propagation **[O, contrary]**. Not measured for NIFTY **[U]**.
- **Participants.** Overnight-information traders, VWAP/TWAP execution algorithms, stop-loss
  holders, option dealers hedging, and (on expiry days) large index-option position holders.
- **Evidence.** Holmberg, Lönnbark & Lundström (2013) find ORB profitable on crude-oil futures
  **[O]**. Zarattini & Aziz (2023, QQQ) and Zarattini, Barbon & Aziz (2024, US "stocks in play", 5-min
  OR, reported Sharpe 2.8 before a QuantConnect replication's 2.4) are working papers by authors who
  sell trading education **[O]**. A 2026 arXiv falsification study finds ORB signals on Micro Nasdaq
  futures fail out of sample over 2023–25 **[O, contrary]**. **No peer-reviewed ORB study on NIFTY
  or SENSEX with costs exists** **[E, absence]**.
- **Different from retail indicator trading?** Partly. The level is defined by the day's own
  auction, not by a lagging indicator, and the rationale (information arrival + order splitting)
  is a genuine microstructure story. The *retest* requirement is retail folklore with no
  literature behind it.

### 3.3 Core hypothesis
After the opening auction, the side that wins the opening range continues for long enough, and far
enough, to beat the implied move priced into a morning ATM option. Retest version: waiting for a
retest improves the entry price more than it loses by missing breakouts that never retest.

**A selection problem with the retest [T].** The strongest breakouts (true trend days) often never
come back to the level. Requiring a retest therefore filters *toward* weaker breakouts. Whether the
better entry price compensates is an empirical question, and it must be tested by comparing
retest-qualified and non-retest breakouts on the same days, not by testing the retest rule alone.

### 3.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Symmetric in principle; works best when the break agrees with the overnight gap direction and the day keeps trending. CE buyers on up-breaks face L4 (IV falls on rallies); PE buyers on down-breaks get IV help. |
| Sideways | Worst case: both sides of the range get broken and reclaimed ("double break"); each break costs a stop plus spread. |
| High volatility | Ranges are wide, so stops are far and the OR may already contain the day's move; morning IV is high and decays (L3). Works only if the trend continues well beyond the range. |
| Low volatility | Narrow ranges give cheap stops but frequent noise breaks; moves often fail to clear the break-even. |
| Opening session | The only session by definition; 09:15–09:20 has the widest spreads and the most auction noise. |
| Mid-session | Breaks after 11:00 are no longer "opening" breaks; information content is lower and theta per point of move rises. |
| Closing session | Not applicable except as an exit; late-day momentum (§9) can carry a morning breakout to the close. |
| Expiry day | 0DTE premium at 09:15 is the cheapest per minute of decay in the whole day (§2.2), so a morning break on expiry is the most option-friendly version — *if* it trends. Large players can move 0DTE index paths (SEBI's 2025 Jane Street interim order, contested) **[O]**. |
| Never activate | OR already ≥ the typical full-day range (the move is spent); scheduled event (RBI ≈10:00, Budget) inside or just after the OR; gap-fill opens where the OR is the fill; spreads wider than a fixed fraction of premium. All are hypotheses to test, not established filters **[U]**. |

### 3.5 Signals: what is likely to matter
- **Necessary:** OR width relative to recent history (wide vs narrow day), break by close not wick,
  time since open.
- **Plausibly additive:** whether the break agrees with the gap, futures volume relative to the
  same minute on prior days (RVOL), price relative to VWAP at the break.
- **Likely redundant:** EMA alignment (at 09:30 an EMA is mostly the opening range itself), OI
  change (index-option OI is an exchange clock, see §7), PCR.
- **Unresolved:** IV level at the break (cost filter), bid/ask imbalance (decays in minutes).

### 3.6 Options translation
- **Strike.** ATM or one ITM. Morning moves are large relative to theta, so OTM gamma is tempting,
  but L5 (spread) and L8 (delta) bite hardest exactly at 09:15–09:30.
- **Greeks.** Delta carries the trade; gamma helps on 0DTE; vega is a headwind (L3: morning IV
  carries overnight variance that bleeds off); theta is the smallest of the day in the morning.
- **Right direction, still lose:** the break is genuine but the day's trend is only the size of the
  OR (L1); IV falls 1–3 vol points after 09:30 on a CE (L3+L4); the retest stop is hit by a wick
  (L7); the order fills several ticks worse because the break is when everyone buys (L5).

### 3.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Trend days that start from a decisive open: gap with follow-through, or a wide opening range in the gap's direction. |
| Worst regime | Range days; days that reverse at 10:00–11:00; event days. |
| Time windows | Entry 09:20–10:30 (OR of 5–15 min); exits by early afternoon unless a trend rule takes over. |
| Required confirmation | Close beyond the level; break not immediately reclaimed. Anything beyond that must earn its place against a placebo. |
| Common false signals | First-bar spikes from the auction, breaks of very narrow ranges, breaks against the overnight gap, breaks just before an event. |
| Failure scenarios | Double break (both sides hit), break then reversal through the whole range, slow grind that bleeds theta. |
| Advantages | Objective level; enters when theta per minute is lowest; aligns with the time of day when information arrives; well-studied outside India. |
| Disadvantages | One opportunity per day per index; strongly regime-dependent; OR length is a free parameter that invites fitting. |
| Hidden risks | Selection bias of the retest; auction-driven first bars; capital crowding when several strategies trigger on the same open (A-082, A-359..A-361). |
| NIFTY | Best liquidity at the open; most suitable. |
| SENSEX | Valid, but SENSEX option books are thinner away from ATM, so L5 is larger; SENSEX expiry mornings (Thursday) are the higher-variance cases. |
| Options buying | Good fit when it works: it is the most theta-friendly entry time of the day. |
| Research-backed improvements | Normalise OR width by its own 20-day history; separate gap-aligned from gap-against breaks; compare retest vs no-retest on the same breaks; use a time stop rather than a tight price stop. |

### 3.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier than the index? | Yes by seconds (index computed from stale last prices); useful for not being late, not for edge (A-384) **[P]**. |
| OI change adds information? | No evidence anywhere in the project (§7) **[P]**. |
| Order-book imbalance improves timing? | Possibly within 1–5 minutes (Tripathi et al. 2021) **[O]**; untested here on breaks. |
| IV expansion confirms? | At the open IV usually *falls*; rising IV on a down-break is ordinary spot–vol correlation, not confirmation **[T]**. |
| False vs genuine break? | Best candidates: OR width relative to history, gap alignment, acceptance time beyond the level. None validated out of sample here. |
| Avoiding late entry | A fixed latest-entry time (e.g. 10:30) and a maximum extension beyond the level (in OR widths). |
| Sweep vs reversal? | A break that is reclaimed within minutes is the sweep case (Strategy 3); the decision rule must be fixed in advance. |
| Trend exhaustion? | Not reliably identifiable (A-385) **[P]**. |
| Incremental confirmations | OR-width normalisation; gap alignment. RVOL only post hoc. |
| Largest premium expansion | Expiry-morning breaks that trend all day; gap-and-go days. |
| Worst risk/reward | Narrow-range days with a noise break; high-IV opens (post-event) where vega loss eats delta gain. |

### 3.9 Measurements

| Measure | Definition | Why predictive | Limits | Range to test | How to test |
|---|---|---|---|---|---|
| OR width ratio | (ORH − ORL) / median(OR width, last 20 sessions) | Wide OR = large imbalance; A-395 linked a wide 09:45 OR to more trend days | 20-day window lags regime change | n = 5, 15, 30 min; ratio buckets by tercile | Forward range and direction persistence by bucket vs all days |
| Break extension | (P − ORH) / (ORH − ORL) at entry | Large extension = late entry (L6) | Depends on OR width | 0–1.5 OR widths | Forward return conditional on extension |
| Acceptance | minutes closed beyond the level in first k minutes after the break | Separates acceptance from wick | Slower entry | k = 3–10 | Survival curve of "no reclaim" |
| Gap alignment | sign(open − prior close) = sign(break) | Overnight info and break agree | Small gaps carry little info | gap > 0.2–0.5 % | Split sample, compare forward drift |
| Time-of-day RVOL | futures volume in the break minute / median same-minute volume (20 days) | Participation behind the break | Volume spikes at the open by design | 1.5–3× | Event study vs placebo breaks |
| Retest depth | (break-side extreme − retest extreme) / (extreme − level) | Shallow retests = strong demand | Defined only after the fact | 0.25–1.0 | Compare to breaks with no retest |

### 3.10 Failure analysis
- **Why it may fail.** The opening imbalance is priced within minutes (Chordia et al. 2005), leaving
  drift too small for an option buyer. The breakout is the moment of maximum attention, so fills
  are worst.
- **Misleading history.** ORB backtests often use the OR *close* as the fill, ignore the opening
  spread, and pick *n* after seeing the data. Most published ORB results are on US stocks selected
  for being "in play" — a selection Indian index ORB cannot copy.
- **Costs and slippage.** One round trip per day is cheap in statutory cost; slippage at 09:15–09:30
  is the large item, and the stressed lane (1 s / 25 bp) is the honest one.
- **Volatility and regime.** The edge, if any, scales with trend-day frequency. A-414 found every
  breakout rule lost in 2024–25 and won in 2026 on Upstox bars (§2.5).
- **Expiry.** Expiry mornings are where it can pay most and where manipulation risk is highest.
- **Out of sample.** Every ORB variant in this project has failed its gate so far (§3.11).
- **Possibility of no durable edge.** Real. Outside India, the best evidence is in single stocks
  with news; on an index, the opening imbalance is diluted across 50 names.

### 3.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-014 / A-184 | Opening drive (odb): 1-min close 09:15–09:24 through PDH/PDL or prior OR | Designed on 28 Sep; 27 tick days | In-sample replays +₹3.31 L (28 Sep) etc.; on 27 tick days odb-v3 −₹32,092, 16 trades, PF 0.91, 10 failed within 3 min; set better without it | Removed from live (A-184) |
| A-168 | odb out of sample | Bars Oct 2024–Dec 2025 | 141 trades +₹4.41 L, PF 1.54, halves PF 1.15 / 2.23 ("mixed"); bars overstated odb (12 shared days +₹1.97 L on bars vs +₹24 K on ticks) | Mixed |
| A-076 / A-078 | OR continuation after 09:33 | 22 tick days | v1 test 7 trades, 0 wins, −₹2.80 L; v2 13 trades, 1 win, −₹2.36 L | FAIL |
| A-082 | 15-min ORB + futures volume + OI | 22 tick days | Alone +₹4.23 L PF 3.17; in the set +₹1.44 L but others −₹3.31 L (crowds etr on expiry days); held-out −₹41,561 PF 0.28 | FAIL |
| A-085 / A-231 / A-297 | Opening-drive momentum (odm) | Ticks; bars 2025–26; 429 bar days | Ticks +₹5.29 L PF 2.40, held-out −₹1.17 L; bars Jan–Jun PF 0.95, Jul–Sep PF 1.67; 429 bar days PF 0.99; +4.43 L before 12 Oct, −3.04 L after | FAIL / removed |
| A-173 | orb-v1/v4, orc-v2/v3 | Bars 2024–25, 2026; ticks | orb-v1 2024–25 H1 −₹13.0 L PF 0.66; ticks +₹7.0 L PF 2.39. All four lose 2024–25 | FAIL |
| A-395 | Does a wide opening range predict a trend rest-of-day? (index only) | 1,352 index-days 2024–26 | 50.2 % vs 39.6 % trend-rest, +10.6 pp [+1.4, +20.0]; narrowest ranges least trendy | **PASS** (index behaviour, not P&L) |
| A-396 | OR-width gates in the engine | 31 tick days | Gates −₹40.9 L / −2.89 L / −0.78 L; narrow-OR days still +₹16.8 L | FAIL |
| A-414 | Seven breakout rules incl. OR acceptance, priced with option bars | Oct 2024–Sep 2026 | R1 accept-OR PF 0.83 / 0.90 / 1.14 (train / valid / test); after the 20 Nov expiry-mix fix 0.84 / 0.93 / 1.10 | FAIL |
| A-498 / A-500 | NimblrTA course ORB (CV) vs plain ORB (PB) | 36 tick days; 657 bar days per index | Ticks: CV PF 3.23, but CV − PB H2 −1.27 %. Bars: CV 641 trades, PF 1.48, +0.059 %/trade (index), positive in all three periods; held-out 5 trades −0.31 % | FAIL (too thin per trade for options) |

**Reading.** The opening range carries real information about the *day type* (A-395), and the best
ORB form is positive in index terms across 2024–26 (A-500) — but by about 0.06 % of the index per
trade (≈ 15 NIFTY points), which an ATM option's delta, spread and theta do not survive. Every
option-priced ORB variant has lost on 2024–25 data. No retest-specific ORB variant has been
tested against non-retest breaks on the same days; the break-retest results are under Strategy 6.

### 3.12 Conclusion
- **Research strength:** moderate. Best-documented of the seven outside India; plausible mechanism
  (information arrival, order splitting, stop clusters).
- **Supporting evidence:** Holmberg et al. 2013; Zarattini et al. 2023–24 (working papers);
  A-395 (wide OR → trend days); A-500 (thin but persistent index-level edge).
- **Contradictory evidence:** MNQ falsification study (2026); A-173, A-414 (option-priced ORB loses
  2024–25); A-184 (odb removed); A-076/A-078.
- **Best conditions:** wide, gap-aligned opening ranges on trend days; expiry mornings.
- **Worst conditions:** narrow ranges, range days, event days.
- **Options-buying suitability:** good in principle (lowest theta-per-minute window), poor in
  measured practice outside 2026.
- **Unanswered:** does the retest help or hurt against non-retest breaks on the same days? Is the
  A-395 day-type signal usable as a *permission* for other strategies rather than as an entry?

---

## 4. Strategy 2 — VWAP + EMA Trend Continuation

### 4.1 Definition
Trade in the direction of the session when price is on one side of the session VWAP and a fast EMA
is above (below) a slow one; enter on a pullback toward VWAP or the fast EMA and its resumption
(or on the EMA cross itself), exit on a close through VWAP, the opposite cross, or a trail.

### 4.2 Foundation
- **Phenomenon.** Intraday trends persist for a while once established (intraday time-series
  momentum) **[E, US/global]**. VWAP is the volume-weighted average price paid today; price above
  VWAP means the average buyer today is in profit.
- **Why it could persist.** Order splitting (Lillo & Farmer 2004) and institutional execution
  benchmarked to VWAP (Berkowitz, Logue & Noser 1988; Madhavan 2002) mean large parent orders keep
  arriving on the same side through the session **[E for the behaviour, T for its price effect]**.
  The claim that VWAP itself acts as support/resistance is practitioner lore **[U]**.
- **Evidence.** Brock et al. (1992) found MA rules worked historically; Sullivan et al. (1999) and
  Bajgrowicz & Scaillet (2012) showed the effect does not survive data-snooping correction or low
  costs **[E, negative]**. Zarattini & Aziz (2023, SSRN) report a QQQ long-above/short-below-VWAP
  rule turning $25k into $193k (2018–2023) — a working paper by authors who sell trading education;
  community replications report much lower numbers **[O/U]**. Zarattini, Aziz & Barbon (2024) use
  VWAP as a trailing stop inside a noise-band momentum strategy on SPY (reported 19.6 % a year, Sharpe
  1.33, 2007–2024, working paper) **[O]**.
- **Different from retail?** No. EMA crosses and VWAP sides are the most common retail tools. Any
  edge must come from *where* in the day and *which* days it is applied, not from the indicators.

### 4.3 Core hypothesis
On days that trend, a pullback that holds the VWAP/EMA zone is followed by a new extreme often
enough, and far enough, to beat theta and spread on an ATM option.

### 4.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Works in sustained one-way sessions; CE side suffers L4. |
| Sideways | Worst: price oscillates around VWAP; EMA crosses whipsaw; each signal costs spread + stop. |
| High volatility | Pullbacks are deep and stops wide; works if the trend holds. |
| Low volatility | Moves too small for the option break-even (L1). |
| Opening | VWAP and EMAs are unformed for the first 15–30 minutes. |
| Mid-session | The natural window, but midday volatility is at the bottom of the U-shape (Andersen & Bollerslev 1997; Singh & Gangwar for NIFTY futures) — the slowest moves of the day (L2). |
| Closing | Late-day momentum (Gao et al.; Baltussen et al.) supports continuation into the last 30–60 min **[O]**; 0DTE theta is highest then. |
| Expiry day | Morning continuation trades are cheap in theta; after 13:30 the same signal needs a fast move. |
| Never activate | When price has crossed VWAP several times in the last hour (chop), when the day's range is below its typical level by midday, 0DTE after ~14:30 without an open profit **[U]**. |

### 4.5 Signals
- **Necessary:** side of VWAP; a measure of trend persistence (VWAP crossings count, distance in ATR).
- **Plausibly additive:** time of day; the day's range relative to normal (a trend day is already
  visible in range by late morning).
- **Likely redundant:** EMA alignment once VWAP side and slope are known; OI; PCR.
- **Unresolved:** pullback depth thresholds; whether VWAP-anchored stops beat fixed time stops.

### 4.6 Options translation
Mid-session entries are the worst theta-per-move window of the day on 0DTE, so ITM or ATM with a
time stop is the defensible structure. A pullback entry improves the price but places the stop close
to VWAP, where noise is densest (L7). On non-expiry days (1–6 DTE), theta is small and the issue is
purely the size of the continuation leg (L1).

### 4.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Persistent one-way days with few VWAP crossings. |
| Worst regime | Range days; V-reversal days (the strategy is on the wrong side after the turn). |
| Time windows | 10:00–14:30; avoid the first 15 minutes. |
| Required confirmation | Price on the trend side of VWAP; a trend-persistence measure. |
| Common false signals | Crosses in a range; the first pullback after a news spike; late-day crosses on 0DTE. |
| Failure scenarios | Whipsaw series on a range day; entering the last leg of a trend. |
| Advantages | Many opportunities; simple; works with or without levels. |
| Disadvantages | Indicator lag; the most crowded retail approach; dense noise around VWAP. |
| Hidden risks | Few large days carry the result (heavy right tail) and multiple-testing over EMA lengths. |
| NIFTY | Suitable. |
| SENSEX | Suitable; noisier. |
| Options buying | Moderate: entries fall in the slowest part of the day. |
| Research-backed improvements | Replace EMA crosses with a VWAP-crossing-count or noise-band (Zarattini et al. style) definition of trend; use a time stop tied to failure to make progress (A-332 tested this, §4.11). |

### 4.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Same seconds-scale lead as §3.8; no edge at this horizon. |
| OI change? | No incremental value found (§7). |
| Order-book imbalance? | Faster than this strategy's horizon. |
| IV expansion? | Not a confirmation; on rallies IV falls (L4). |
| False vs genuine? | VWAP-crossing count and the day's range relative to normal are the candidates. |
| Late entry? | Limit entries to the first or second pullback after the trend is identified. |
| Sweep vs reversal? | A pullback that breaks VWAP and is reclaimed is the ambiguous case; no tested rule. |
| Trend exhaustion? | Not reliably identifiable (A-385). |
| Incremental confirmations | Day-range ratio; time of day. |
| Largest premium expansion | Afternoon continuation on expiry trend days. |
| Worst risk/reward | Midday chop on 0DTE; low-range days. |

### 4.9 Measurements

| Measure | Definition | Why predictive | Limits | Range | Test |
|---|---|---|---|---|---|
| VWAP deviation | (P − VWAP) / ATR(14, 1-min or 5-min) | Stretch from the day's average | Mean-reverting at extremes, trending in between | 0.5–3 ATR | Forward return by bucket, both signs |
| VWAP crossings | number of closes crossing VWAP in the last 60 min | Low count = persistent trend | Lags | 0–6 | Trend persistence over the next 60 min |
| EMA slope | (EMA_t − EMA_{t−k}) / ATR | Trend strength | Redundant with price change | k = 5–20 bars | Incremental R² over VWAP deviation |
| EMA separation | (EMA_fast − EMA_slow) / ATR | Trend maturity | Large = late | — | Same |
| Noise band | open ± average absolute move from the open to this minute over the last 14 days (Zarattini et al.) | Defines a break of "normal" movement | Calibrated on US data | 10–20 days | Placebo comparison on NIFTY bars |
| Day-range ratio | range so far / median range to the same minute | Trend day identification | Known only as the day unfolds | 1–2× | Probability of new extreme in next hour |

### 4.10 Failure analysis
Technical-indicator edges are the most thoroughly debunked in the literature after costs. Any
positive result needs: both halves, a placebo with shuffled entry times, a test on 2024–25 bars,
and a count of EMA/VWAP variants tried. Slippage matters less here than for breakout strategies
(entries are on pullbacks, in calmer books), but the number of trades is higher, so statutory costs
and spread accumulate. In low-volatility regimes the continuation leg shrinks below the option
break-even.

### 4.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-066 / A-067 | ma-cross mac-v1: EMA9/EMA20 cross, swing stop, 2R, 60-min time stop | 22 tick days | Test 21 trades, 14 wins, +₹6.59 L, PF 5.54; held-out 1 trade −₹32,480 | FAIL as registered; put in live PAPER by the user |
| A-070 | Unseen archive days | 7 days | +₹2.90 L, 31 trades, PF 1.76 (about a third of in-sample strength) | Descriptive |
| A-079 | VWAP-side cross variant | Ticks | +₹5.28 L PF 3.30 vs v1 +₹9.10 L PF 4.15; held-out −₹1.47 L | FAIL |
| A-168 / A-310 | mac out of sample | Bars Oct 2024–Dec 2025 | 741 trades −₹5.49 L, PF 0.92; v1 −₹5.25 L PF 0.93 | FAIL |
| A-309 | mac on 2026 bars | Jan–Sep 2026 | v1 473 trades +₹6.58 L, PF 1.14 | Descriptive |
| A-332..A-335 | Anatomy; early-fail time stop | Ticks + bars | mac-v34 (exit after 15 min if −7.5 %) the only robust change | **mac-v34 LIVE since 7 Nov** |
| A-381 / A-486 | v34 baseline; VWAP-side v49 | 30 / all tick days | v34 +₹13.69 L PF 2.85; alone +₹14.91 L (73 trades); VWAP-side −₹3.58 L, worse in both halves | Baseline kept |
| A-487 / A-489 | Whipsaw skip; higher-timeframe EMA filter | Ticks | −₹2.40 L; HTF filter would block +₹6.40 L (mac's winners are counter-higher-trend crosses) | FAIL |
| A-035 | Trend pullback scalper | Ticks | Test +₹2.52 L PF 1.23 (one day +₹2.95 L); held-out −₹1.80 L | FAIL |
| A-212 | VWAP opening/signal candles | NIFTY bars 2024–26 | Pooled +0.63 %, CI [−1.93, +3.22]; Jul–Dec 2025 −0.82 % | FAIL |
| A-244 | "VWAP pullback" playbook | Ticks | 0 trades | INSUFFICIENT |

**Reading.** The project's EMA-cross strategy is profitable on the 2026 tick days and modestly on
2026 bars, and loses on 2024–25 bars — the literature's pattern (rules fit their period). Adding VWAP
as a filter has *hurt* on tick days every time it was tried. The one change that survived (an
early-fail time stop) is an exit rule, consistent with §2.3's L2: the edge, if any, is in cutting
slow trades, not in the indicator.

### 4.12 Conclusion
- **Research strength:** weak–moderate. Momentum is real globally; the indicator layer is not.
- **Supporting:** intraday momentum literature (non-India); A-066/A-381 on ticks; A-309 on 2026 bars.
- **Contradictory:** Sullivan et al. 1999; Bajgrowicz & Scaillet 2012; A-163 (no momentum in 2026
  India data); A-168/A-310 (losses on 2024–25 bars); VWAP filters negative (A-079, A-316, A-486).
- **Best:** persistent one-way sessions. **Worst:** range and V-reversal days.
- **Options-buying suitability:** moderate; entries fall in the slowest part of the day; time stops matter.
- **Unanswered:** why ma-cross's winners are counter-higher-trend crosses (A-489) — is it a
  reversal-of-pullback strategy rather than a continuation strategy?

---

## 5. Strategy 3 — Liquidity Sweep + Reversal

### 5.1 Definition
Price briefly trades through a visible level (prior-day high/low, opening-range edge, swing
extreme, round number), triggers resting stops, fails to hold beyond it, and closes back inside.
Buy in the reversal direction (CE after a swept low, PE after a swept high), stop beyond the sweep
extreme.

### 5.2 Foundation
- **Phenomenon.** Stop-loss orders cluster just beyond obvious levels; take-profit orders cluster at
  them. Osler (JF 2003; JIMF 2005) found in FX that prices tend to *reverse at* round numbers
  (take-profit clustering) and *accelerate after crossing* them (stop-loss clustering), with
  stop-loss cascades larger and longer-lasting than take-profit reactions **[O]**. Note what this
  implies: **the default outcome of crossing a stop cluster is continuation, not reversal.** The
  sweep-reversal trader is betting on the minority outcome and needs a reliable discriminator.
- **Why a reversal could happen.** Grossman & Miller (1988): non-informational demand for immediacy
  moves price temporarily; liquidity providers earn the reversal **[E, theory + evidence]**. Nagel
  (RFS 2012): short-term reversal returns are the returns to liquidity provision and rise when
  volatility (VIX) is high **[E, US stocks]**. A stop cascade is exactly non-informational demand
  for immediacy, so once it is exhausted, a partial reversal is expected.
- **Participants.** Stop holders (forced sellers/buyers), liquidity providers and market makers,
  and — the folklore element — large players "hunting" stops **[U]**. SEBI's 2025 Jane Street
  interim order alleges deliberate index moves on expiry days **[O, contested]**; that is
  manipulation of the index path, not evidence that sweeps are tradeable from outside.
- **Different from retail?** The microstructure rationale is genuine; the "smart money sweep"
  narrative layered on top of it in retail courses is not evidence.

### 5.3 Core hypothesis
After a level is swept and price closes back inside within a short time, the stop-driven move
reverses by more than the option break-even, more often than breaks that do not reclaim.

### 5.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish | Sweeps of intraday lows in an up-trend (buy-the-dip variant) align with trend; the most favourable case. |
| Bearish | Sweeps of highs in a down-trend; symmetric. |
| Sideways | The natural habitat: ranges produce many sweeps of both edges. Moves back across the range are small, though. |
| High volatility | Reversal returns are larger (Nagel 2012), but IV is high and falls as the market calms — L3 on the reversal option. |
| Low volatility | Sweeps are shallow; reversal often smaller than break-even. |
| Opening | First-15-minute sweeps of PDH/PDL are frequent and noisy. |
| Mid-session | Range edges; small reversals. |
| Closing | Late sweeps meet late-day momentum (continuation) — unfavourable. |
| Expiry day | Pin and wall dynamics (§8) and possible large-player activity; the highest variance and the highest adverse-selection risk. |
| Never activate | Against a confirmed trend day (the sweep is usually a genuine break); into scheduled news; when the "sweep" is a gap at the open **[U]**. |

### 5.5 Signals
- **Necessary:** the reclaim (close back inside) within a fixed time; the sweep extreme for the stop.
- **Plausibly additive:** volume at the sweep with no price progress (absorption); the trend
  direction of the day (sweep with the trend vs against it); volatility regime.
- **Likely redundant:** OI and PCR; EMA alignment.
- **Unresolved:** whether any order-book measure can tell, *at the time*, that the stop flow is
  exhausted; whether reclaim speed matters.

### 5.6 Options translation
This is the most option-hostile of the seven. The entry is counter to the move that just happened,
so: (a) after a down-sweep, put IV is elevated and call IV relatively cheap, but as price recovers
index IV falls, so the CE loses vega (L3+L4); (b) the stop must sit beyond the sweep extreme, which
is far in a volatile sweep, so size shrinks; (c) spreads are wide at the moment of the sweep (L5);
(d) if the reversal is slow, theta wins (L2). ITM strikes reduce vega dependence.

### 5.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Range days with clear edges; sweeps in the direction of the higher-timeframe trend. |
| Worst regime | Trend days (every sweep is a real break); breakdowns with news. |
| Time windows | 09:30–14:00; avoid the first minutes and 0DTE afternoon. |
| Required confirmation | A close back inside the level within a fixed window; no immediate re-break. |
| Common false signals | The first reclaim on a trend day; "sweeps" that are just noise around a level no one watches. |
| Failure scenarios | Reclaim then second break (stop at the sweep extreme hit); reversal too small. |
| Advantages | Tight, well-defined invalidation; good entry price when right. |
| Disadvantages | Counter-trend; option-hostile greeks; ex-ante classification unsolved. |
| Hidden risks | Hindsight: on a chart, the sweeps that reversed are memorable and the ones that continued are forgotten (the literature on chart reading calls this selective recall); expiry-day adverse selection. |
| NIFTY | Possible. |
| SENSEX | Thinner books make sweeps larger and noisier. |
| Options buying | Poor fit. |
| Research-backed improvements | Condition on trend direction and volatility regime; measure absorption (volume with no progress) from tick data; compare against the continuation outcome of the *same* level crossings. |

### 5.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Seconds; no help in classifying. |
| OI change? | A-232 OI-flip reversal FAIL **[P]**. |
| Order-book imbalance? | The best theoretical discriminator (refill of the book after the sweep), but untested here and needs sub-second data. |
| IV expansion? | A spike in put IV on a down-sweep is normal; its quick fade may mark exhaustion **[U]**. |
| Sweep vs genuine reversal vs genuine break | This *is* the strategy's whole problem. Osler's evidence says continuation is the default after a stop cluster is crossed. |
| Late entry? | Entry is by construction after the reclaim; the risk is the opposite — entering too early. |
| Trend exhaustion? | Not identifiable with tested inputs (A-385). |
| Incremental confirmations | Trend-alignment of the sweep; volatility regime (Nagel). |
| Largest premium expansion | High-volatility sweeps on trend-aligned pullbacks. |
| Worst risk/reward | Counter-trend sweeps on trend days; low-volatility shallow sweeps. |

### 5.9 Measurements

| Measure | Definition | Why | Limits | Range | Test |
|---|---|---|---|---|---|
| Sweep magnitude | (sweep extreme − level) / ATR | Size of stop cascade | Unknown stop density | 0.1–1.5 ATR | Reversal probability by bucket vs placebo levels |
| Reclaim time | minutes from first cross to close back inside | Fast reclaim = failed break | — | 1–15 min | Survival analysis |
| Absorption ratio | volume during sweep / price distance travelled, vs same-minute norm | Volume without progress = liquidity absorbing the flow | Needs tick volume; futures volume only | 1.5–3× | Event study |
| Trend alignment | sign(sweep reversal) = sign(day's VWAP side) | With-trend pullbacks | Defines trend post hoc | — | Split sample |
| Reversal depth | max favourable move after reclaim / sweep magnitude | Outcome | Look-ahead if used as a filter | — | Outcome variable only |

### 5.10 Failure analysis
The strategy is especially exposed to hindsight in design: a sweep is visually obvious only after
the reversal. Backtests that define the level, the sweep and the reclaim after seeing the chart
will look excellent. Costs are moderate (few trades); slippage is high (entries near fast moves).
In high-volatility regimes the reversal is bigger but the option is dearer and loses vega; in
low-volatility regimes the reversal is too small. On expiry days the adverse-selection risk is
largest. Durable edge is doubtful.

### 5.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-012 | Support break reclaimed within 10 min → ATM call | 17 sessions | Mean −₹46 per lot at +30 min; "25-Sep-like" subset +₹1, CI −₹330..+₹331 | CLOSED, no strategy |
| A-036 / A-038 | Opening-low reclaim; failed breakout | Ticks | 5 trades −₹52,596; failed breakout test PF 0.97, held-out −₹19,949 | INCONCLUSIVE / FAIL |
| (2 Oct, not in repo) | Exhaustion reversal after panic low | 11 days | 0 of 3 | Discarded |
| A-130 | Stretch reversion | Ticks; bars | Ticks +₹5.71 L of which the design day +₹4.47 L; held-out −₹65,119; bars 192 trades −₹33,706 | FAIL |
| Swing-zones study | Do turns cluster at levels? | 392 index-days | No (enrichment 0.5–1.4×); stretch reverts vs extends ~50/50 | Descriptive |
| A-232 | Opening flush + OI-flip reversal | Bars; ticks | Bars n=257, −9.6 % per trade, CI [−14.1, −4.9]; price-only reclaim −7.7 % | FAIL |
| A-270 / A-277 | Gap fade | 31 tick days; 144 bar trades | Ticks PF 5.13, held-out 0 of 2; bars PF 1.03 | FAIL |
| A-344 | Order-flow absorption reversal | Ticks | 2 confirmed trades; location-only control −0.36 R over 13 | INSUFFICIENT (forward shadow) |
| A-391 B1 | Liquidity sweep / double-top | 31 tick days, 1 lot | 43 trades, 30 % win, PF 0.54, both halves negative | FAIL |
| A-426 / A-461..A-467 | Failed-break fades | Ticks; bars | S3F0 54 trades, PF 0.51; variants fail H1 | FAIL |
| A-503 | Sweep + reclaim + higher low + flow + IV confluence | Ticks, stressed | 46 trades PF 1.26, one day 83 % of it; control PF 1.32, one day 74 % | FAIL |
| A-506 | Can OI flow, futures volume, book, IV or VWAP distance tell a real reversal from a pullback? | 133 live positions | AUC 0.31–0.56, none ≥ 0.70 | FAIL |
| A-508 | Failed OI burst → reversal | Ticks | n=8, PF 0.19 ("a failed burst is usually a pause") | INSUFFICIENT |

**Reading.** Thirteen separate attempts, on ticks and bars, with price-only and flow-based
discriminators. None passed. The pattern matches Osler's evidence: after a level is crossed,
continuation is at least as likely as reversal, and nothing measured at the time separates the two.

### 5.12 Conclusion
- **Research strength:** weak as a strategy; the underlying mechanisms (stop cascades, liquidity
  reversal) are real.
- **Supporting:** Grossman & Miller 1988; Nagel 2012; Osler 2003 (reversals at take-profit levels).
- **Contradictory:** Osler 2003/2005 (continuation after stop clusters is the default); A-012,
  A-232, A-391, A-426, A-503, A-506 and the swing-zones study **[P]**.
- **Best:** trend-aligned pullback sweeps in high volatility. **Worst:** counter-trend sweeps on trend days.
- **Options-buying suitability:** poor (counter-move vega loss, far stops, wide spreads).
- **Unanswered:** whether sub-second book refill after a sweep discriminates — the only candidate not
  yet tested, and it needs data quality the project may not have.

---

## 6. Strategy 4 — Volatility Compression → Expansion

### 6.1 Definition
Identify a period where realised range contracts (narrowing bars, low ATR relative to its average,
Bollinger bandwidth at a low, NR4/NR7, inside bars, a tight box); enter on the break of the
compression in its direction, or buy both sides (straddle/strangle) ahead of the break.

### 6.2 Foundation
- **Phenomenon.** Volatility clusters (Engle 1982; Bollerslev 1986; Corsi 2009): **low volatility
  predicts low volatility in the near term** **[E]**. Volatility mean-reverts, but over days to
  weeks, not minutes. The popular claim "compression precedes expansion" therefore has the
  established evidence *against* it at short horizons; it holds only in the weak sense that
  every quiet period eventually ends.
- **Intraday seasonality.** Volatility is U-shaped through the day (Wood, McInish & Ord 1985;
  Andersen & Bollerslev 1997; for NIFTY futures, Singh & Gangwar) **[E]**. Midday compression is
  mostly the clock, and the "expansion" into the close is the clock too. A compression measure that
  is not adjusted for time of day is measuring the time.
- **Direction.** Compression predicts (weakly) the *size* of the next move, not its *direction*; one
  informal test of 399 squeezes found 49.6 % directional accuracy **[U]**.
- **Why a real effect could exist.** Before scheduled information (RBI, data) liquidity providers
  withdraw and ranges narrow; the information then resolves. But that expansion is already priced in
  event IV **[T]**.
- **Different from retail?** Bollinger squeezes and NR7 are retail staples; Crabel (1990) popularised
  NR days. No peer-reviewed support for NR7 as a directional signal.

### 6.3 Core hypothesis
After a time-of-day-adjusted compression, the next move is larger than normal *and* its direction
is predictable from the break, or the larger move is not priced into option IV.

### 6.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Direction comes only from the break; no inherent bias. |
| Sideways | Compression inside a range often resolves into another range. |
| High volatility | Compression within a high-volatility day can precede the next leg; options are dear. |
| Low volatility | Clustering says quiet persists; the worst case for buyers. |
| Opening | Not applicable (no history yet). |
| Mid-session | Where compressions appear — mostly seasonal. |
| Closing | Seasonal expansion into the close; on expiry days the late move (A-189..A-193, §6.11) is the relevant evidence. |
| Expiry day | Pin dynamics can produce long compressions that end in a late break or no break at all. |
| Never activate | Unadjusted midday "compression"; before scheduled events where IV already prices the release; 0DTE after ~14:00 for straddles **[U]**. |

### 6.5 Signals
- **Necessary:** compression measured relative to the same time of day on prior sessions.
- **Plausibly additive:** IV relative to realised (only buy if the option is cheap against the
  expected move); a known catalyst time.
- **Redundant:** OI walls as move-vs-pin predictors (A-382 FAIL, §6.11).

### 6.6 Options translation
Two very different trades hide under this name. (1) **Directional break**: buy CE/PE on the break —
inherits all breakout issues and adds that a compressed market tends to stay compressed (L1).
(2) **Long straddle on compression**: a pure volatility trade that pays only if realised volatility
over the holding period exceeds implied. Since compression lowers realised but often not implied
volatility on weeklies (term structure and demand keep IV up), the straddle buyer usually pays
*more* than the expected move. Two legs double the spread cost (L5).

### 6.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Days where a known catalyst arrives inside the session and IV underprices it (rare by construction). |
| Worst regime | Quiet, low-VIX regimes; expiry-day pins. |
| Time windows | Midday compressions breaking 12:30–14:00; expiry afternoons. |
| Required confirmation | Time-of-day-adjusted compression; break by close. |
| Common false signals | Lunch-hour narrowing; pin compression near a big strike. |
| Failure scenarios | Break then return into the box; no break at all; straddle bleeding theta and both spreads. |
| Advantages | Small stop distance (the box is narrow). |
| Disadvantages | Direction not predicted; established volatility clustering opposes the premise. |
| Hidden risks | Pattern definitions (box size, bar count) multiply quickly; few clean cases per month. |
| NIFTY / SENSEX | Both; SENSEX expiry afternoons showed the largest late moves in this project's data (§6.11). |
| Options buying | Directional version: weak. Straddle version: generally structurally unfavourable. |
| Research-backed improvements | Adjust compression for time of day; require IV/RV below a threshold before buying volatility; treat expiry-afternoon behaviour as its own study. |

### 6.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Seconds; no classification value. |
| OI change? | A-382: OI wall inputs did not forecast move vs pin **[P]**. |
| Order-book imbalance? | May show which side is thinning before the break **[U]**. |
| IV expansion? | IV rising *before* the break while realised is flat is evidence the market expects a move — but then the option is no longer cheap **[T]**. |
| False vs genuine break? | Unsolved; boxes break both ways. |
| Late entry? | Entry is early by design; the risk is entering moves that never come. |
| Sweep vs reversal? | Box edges get swept often — same problem as Strategy 3. |
| Trend exhaustion? | n/a. |
| Incremental confirmations | IV/RV ratio as a cost filter. |
| Largest premium expansion | Expiry-afternoon breaks from compression; event releases (already priced). |
| Worst risk/reward | Straddles bought on a quiet day; directional buys inside a pin. |

### 6.9 Measurements

| Measure | Definition | Why | Limits | Range | Test |
|---|---|---|---|---|---|
| Seasonal-adjusted range | range over last k min / median range of the same k-min window on prior 20 sessions | Removes the U-shape | Needs bar history | k = 15–60; ratio < 0.5–0.8 | Forward absolute move vs unconditional same-time |
| Bollinger bandwidth percentile | (upper − lower) / middle, percentile over N bars | Standard squeeze definition | Not seasonally adjusted | N = 100–400 one-minute bars | Same, with and without adjustment |
| ATR ratio | ATR(5) / ATR(50) | Short vs long volatility | Lags | < 0.5–0.8 | Same |
| IV/RV ratio | ATM IV / forecast realised volatility to the close (HAR or Parkinson) | Option cheapness | RV forecast error | < 0.8–1.0 | Straddle P&L by bucket |
| Box break acceptance | closes beyond the box in k bars | False-break filter | Slower | k = 2–5 | Survival vs reclaim |

### 6.10 Failure analysis
Its premise conflicts with one of the best-established facts in empirical finance. Expansion that
does occur is often seasonal or scheduled and therefore priced. Backtests that define the box
after seeing the break suffer look-ahead. The straddle version is exposed to the volatility risk
premium on 0DTEs, which Dim, Eraker & Vilkov report as the largest of any maturity in the US.

### 6.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-015 / A-016 | Compressed 90-min box + futures-volume surge break | Sep sessions | +₹63 per lot over 8 trades; 13 of 16 breaks closed back inside within 1–5 min; surge-inside-box −₹826 per lot | CLOSED |
| A-009 / A-168 | ebs: expiry compression-break straddle | In-sample; bars 2024–25 | In-sample 3 of 3, +₹3.27 L (window chosen on those days); bars 42 trades −₹4.17 L, PF 0.80 | Removed (A-171) |
| A-167 | Day anatomy + compression veto | 396 index-days; bars; ticks | **A compressed 15-min range makes an impulse 0.45× as likely**; straddle there −0.44 % per 15 min; veto halves +₹2.09 L / −₹1.88 L | FAIL (veto); premise contradicted |
| A-414 R3/R4 | Compression break, ± futures | Option bars 2024–26 | After the expiry-mix fix: R3 PF 0.83 / 0.83 / 1.05, R4 0.84 / 0.65 / 1.09 (train / valid / 2026) | FAIL |
| A-391 B2 | Coil breakout | 31 tick days | 22 trades PF 1.22, negative without the best day | FAIL |
| A-398 | Tight-box refusal in the engine | Ticks | −₹1.19 L | FAIL |
| A-490 D2 | Squeeze break | Ticks | n=52, PF 0.47, 36 of 52 stopped back inside | FAIL |
| A-285 / A-291 | Expiry level-break straddle; ridge-model straddle | Expiry days | FAIL at every target; test PF 0.26 | FAIL |
| A-382 | Do OI walls forecast move vs pin? | Expiry days | Realised variance about half of straddle-implied; no forecast beats the baseline on 11 of 14 days | FAIL |
| A-513 | Buy straddles when a model forecasts a big move | Bars | NIFTY −1.14 %, SENSEX −1.03 % per trade; stressed −2.1 to −2.8 % | FAIL |
| A-292 (contrast) | **Sell** the NIFTY 12:00 expiry straddle | Bars | Test PF 1.40, about +₹15,850 a lot a year | PASS (weak in rupees); SENSEX version A-515 FAIL |

**Reading.** The project's own data agrees with the established literature and against the folklore:
compression makes a large move *less* likely (A-167), boxes mostly break back inside (A-015, A-490),
and realised volatility on expiry days runs below implied (A-382), which is why bought straddles lose
and the one volatility PASS is on the *selling* side (A-292).

### 6.12 Conclusion
- **Research strength:** weakest premise of the seven; established volatility clustering points the
  other way at intraday horizons.
- **Supporting:** volatility mean-reverts eventually; scheduled-event expansion exists (but is priced).
- **Contradictory:** Engle, Bollerslev, Corsi; A-167, A-015, A-490, A-382, A-513 **[P]**.
- **Best:** none demonstrated. **Worst:** quiet regimes, expiry pins, bought straddles.
- **Options-buying suitability:** poor; the straddle form pays the volatility premium.
- **Unanswered:** whether expiry-afternoon behaviour since Aug 2026 (A-189: late moves 30–36 bp vs
  1–4 bp before) is a new, durable regime or a few events.

---

## 7. Strategy 5 — Momentum Ignition

### 7.1 Definition
A sudden burst — a 1-minute bar several times the normal range, a futures volume spike, an
aggressive sweep through several book levels, or a burst of option OI or volume — taken as the start
of a move. Enter in the burst direction immediately or on the first micro-pause.

**Terminology warning.** In regulatory usage, "momentum ignition" is a *manipulative* strategy: the
SEC's 2010 Concept Release on Equity Market Structure describes a trader initiating orders to set
off a rapid move (and other traders' algorithms or stops) in order to profit by trading against it
afterwards. If some bursts are manufactured in that way, the follower is, by design, the
counterparty to the exit. That fact alone argues for reversal, not continuation, after a subset of
bursts **[O, regulatory description; prevalence in NIFTY unknown]**.

### 7.2 Foundation
- **Continuation rationale.** Order-sign persistence from order splitting (Lillo & Farmer 2004)
  **[E]**; stop cascades (Osler 2005) **[O]**; news-driven repricing that takes minutes as
  information diffuses **[T]**.
- **Speed.** Order-imbalance predictability lasts about 5 minutes on NSE stocks and is gone within
  30 (Tripathi, Dixit & Vipul 2021) **[O]**; on the NYSE it disappears within minutes (Chordia, Roll &
  Subrahmanyam 2005) **[E]**. A system acting on completed 1-minute bars, then sending an option order,
  arrives in the second half of that window.
- **Reversal rationale.** Liquidity-driven bursts revert (Grossman & Miller 1988; Nagel 2012)
  **[E]**; manufactured ignition reverts by design **[O]**.
- **Different from retail?** The phenomenon is studied in microstructure; the retail version (big
  green candle + volume = buy) is late by construction.

### 7.3 Core hypothesis
Bursts that carry information (persistent order flow, news) continue by more than the option
break-even, and can be told apart from liquidity or manufactured bursts quickly enough to act.

### 7.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Either; down-bursts tend to be larger and faster (spot–vol asymmetry) and help PE buyers through IV. |
| Sideways | Bursts within a range usually revert. |
| High volatility | More bursts, more reversal (Nagel). |
| Low volatility | A burst out of quiet is more likely informational **[U]**. |
| Opening | Bursts are routine at 09:15–09:20 and carry little extra information. |
| Mid-session | A midday burst is unusual relative to the clock and the most informative case **[T]**. |
| Closing | Late bursts on expiry days interact with position unwinding (A-387: 15:20–15:40 OI is liquidation, §7.11). |
| Expiry day | The most bursts; the highest share of possibly position-driven moves. |
| Never activate | Scheduled releases (the first move is priced in milliseconds); first five minutes; when the spread at the option exceeds a fixed fraction of premium **[U]**. |

### 7.5 Signals
- **Necessary:** burst size relative to the same time of day; direction.
- **Plausibly additive:** whether the burst breaks a level (ignition + break), futures volume.
- **Tested negative here:** option aggressor flow, OI pulses, stock-to-index lead-lag (§7.11).
- **Unresolved:** book refill after the burst (does liquidity return on the other side?).

### 7.6 Options translation
Worst execution conditions of all seven: entry is when spreads are widest, IV may spike (a buyer
pays the spike, then loses it — L3), and the move may be spent by the time the order fills (L6). On
0DTE the gamma payoff of a genuine continuation is the largest of any setup, which is why the idea
is attractive. Strike: ATM; OTM only if the fill is reliable.

### 7.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Information-driven trend days where the first burst starts the trend. |
| Worst regime | Choppy high-volatility days with many reverting bursts. |
| Time windows | 09:30–14:30 (excluding scheduled releases). |
| Required confirmation | Burst size vs time-of-day norm; not a scheduled event. |
| Common false signals | Opening bursts; expiry pin breaks that revert; single large orders. |
| Failure scenarios | Fill at the top of the burst; reversal within minutes; IV spike unwinding. |
| Advantages | Enters at the start of the largest moves when right; short holding times. |
| Disadvantages | Latency-sensitive; worst fills; high false-signal rate. |
| Hidden risks | Being the counterparty to a manufactured move; slippage underestimated by bar-based replays. |
| NIFTY | Better (deeper book). |
| SENSEX | Bursts larger, books thinner; slippage risk higher. |
| Options buying | Mixed: best payoff when right, worst execution. |
| Research-backed improvements | Classify bursts by whether liquidity refills; require a level break; measure realised slippage from own depth captures before trusting any replay. |

### 7.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Yes by about 1 s from stocks (A-384) — too short and too small **[P]**. |
| OI change? | OI is an exchange clock (NIFTY 60 s, SENSEX 162 s, A-152); OI bursts did not pass **[P]**. |
| Order-book imbalance? | Predicts ≤ 5 min (Tripathi et al.); own aggressor flow test FAIL (A-383) **[P]**. |
| IV expansion? | Often coincident and then reverses; not a confirmation. |
| False vs genuine? | Unresolved; candidate: book refill and level break. |
| Late entry? | Structural for a 1-minute bar system. |
| Sweep vs reversal? | Same discriminator problem as Strategy 3. |
| Trend exhaustion? | n/a. |
| Incremental confirmations | Level break plus burst; time-of-day-normalised size. |
| Largest premium expansion | First burst of an expiry trend day. |
| Worst risk/reward | Opening bursts; event releases; reverting expiry bursts. |

### 7.9 Measurements

| Measure | Definition | Why | Limits | Range | Test |
|---|---|---|---|---|---|
| Burst z-score | (1-min range − median same-minute range, 20 days) / MAD | Abnormality vs the clock | Heavy tails | z > 3–6 | Forward 5/15/30-min return sign and size |
| Volume burst | futures volume in the minute / same-minute median | Participation | Volume at the open | 2–5× | Same |
| Momentum acceleration | (r_{t} − r_{t−k}) / σ, with r a short return | Rising speed | Noisy | k = 1–5 min | Same, incremental to burst size |
| OFI | Σ signed changes in best bid/ask depth (Cont et al.) | Order-flow pressure | Needs tick-by-tick book | 10 s–5 min windows | Predictive regression at 1–5 min horizon |
| Refill ratio | depth restored on the opposite side k seconds after the burst / depth before | Liquidity vs information burst | Needs depth data | k = 5–60 s | Classification vs reversal outcome |

### 7.10 Failure analysis
The edge, if it exists, decays within minutes, so bar-based replays that fill at the bar close
overstate it; stressed-lane fills are the minimum honest assumption, and measured slippage is better.
In high-volatility regimes bursts revert more. The result is sensitive to the burst threshold, which
invites fitting.

### 7.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-022 | Futures-volume surge + OI flow | Sep sessions | 70 trades, −₹15,915 per lot | CLOSED |
| A-157 / A-162 | Near-ATM 3-min OI burst + volume | 12–19 Oct; 166 bar days | Oct: +14.6 bp / 30 min, hit 84 %; bars: 683 events +0.1 bp, hit 47 % | PASS thin → edge gone on bars |
| A-152 | OI pulse (project memory; row on a research branch) | 15 test days | +₹4.82 L PF 1.80, but first half −₹29 K, held-out −₹76 K | FAIL |
| A-165 / A-383 / A-384 | Futures OFI; option aggressor flow; stock → future lead | Ticks | +0.34 bp / 60 s; +0.45 bp / 5 min; +0.43 bp — all real, all below the 3 bp bar | FAIL |
| A-183 / A-185 / A-188 | Impulse scalp; day-extreme break + volume; give-back trail | Ticks; 2026 bars | Impulse ticks +2.96 %, bars n=157 −2.11 % [−3.71, −0.54]; day-extreme break n=643 −2.02 % | FAIL |
| A-490 D1 / A-491 / A-492 | Surge burst; levels + surge + book | 35 tick days | PF 1.29 (one day 58 %); n=159 PF 0.81; 0 of 6 pass | FAIL |
| A-386 | 1/3/5/15/30-min OI agreement + level break | 62 index-days | Scalp PF 0.83, runner PF 1.14; price-only control better (PF 1.25); fires at a median 56 % of the move | FAIL |
| A-258 / A-260 | OI burst + EMA cross, all day (oba / obc) | Ticks | oba-v1 80 trades +₹39.7 L (H1 +7.74 L / H2 +31.98 L); obc-v11 hold to 15:15 +₹33.2 L | PASS with caveats, in-sample |
| A-347 / A-321 | obc-v13 alone; on 2026 bars | 28 tick days; 181 bar days Jan–Sep 2026 | Ticks +₹34.33 L, 24 trades, PF 8.85 (H1 +30.02 L / H2 +4.31 L); **2026 bars 170 trades +₹17.49 L, PF 1.56** | **obc live** (v13 → v31 with a GEX veto since 17 Nov, A-472/A-474) |

**Reading.** Two results pull in opposite directions. Every *pure* ignition or flow signal —
OI bursts, order-flow imbalance, aggressor flow, lead-lag, impulse candles, volume surges — is either
too small for options (a fraction of a basis point) or vanishes outside October 2026. Yet the
project's best-performing strategy, obc, starts from an OI burst. obc requires a burst *and* an EMA
cross and is held as a runner; its strongest out-of-tick evidence (2026 bars, PF 1.56) comes from a
period that still overlaps the 2026 regime, and no 2024–25 test exists. The honest reading is that
obc's edge is a trend-entry-plus-runner edge with a burst as the timing device — evidence for
Strategy 7 more than for ignition as such.

### 7.12 Conclusion
- **Research strength:** moderate for the microstructure facts, weak for a buyer's ability to use them.
- **Supporting:** Lillo & Farmer 2004; Osler 2005; Cont et al. 2014; obc results (in-regime).
- **Contradictory:** Chordia et al. 2005, Tripathi et al. 2021 (decay in minutes); SEC description of
  manipulative ignition; A-162, A-165, A-183, A-185, A-383, A-384, A-386, A-491 **[P]**.
- **Best:** first burst of an information-driven trend day. **Worst:** opening and expiry bursts that revert.
- **Options-buying suitability:** mixed; largest payoff when right, worst execution.
- **Unanswered:** does obc hold on 2024–25 bars? Without that, its edge cannot be separated from
  the 2026 regime.

---

## 8. Strategy 6 — Support/Resistance Breakout + Retest

### 8.1 Definition
Same mechanics as Strategy 1, but the level is a prior reference: previous day/week/month high or
low, a multi-touch swing level, a round number, or an option-OI "wall" strike. Break, retest,
resumption; buy CE/PE in the break direction.

### 8.2 Foundation
- **Levels are where liquidity sits.** Kavajecz & Odders-White (RFS 2004): technical S/R levels line
  up with peaks of limit-order-book depth **[O]**. Osler (2000) found published FX S/R levels
  interrupted intraday trends more often than chance, modestly **[O]**; Osler (2003, 2005) found
  continuation after crossing stop clusters **[O]**.
- **Self-fulfilment.** If enough traders watch the same level, orders cluster there and the level
  matters for that reason alone **[T]**. This is fragile: it depends on the level being *the same*
  one everyone watches.
- **Option-OI walls.** Strikes with large open interest are claimed to act as barriers because
  writers defend them. Index-option pinning is established for US single stocks (Ni, Pearson &
  Poteshman 2005) and S&P futures (Golez & Jackwerth 2012) **[E/O]**; Indian evidence is weak or
  negative **[O]**.
- **Different from retail?** No — S/R lines are the core of retail charting.

### 8.3 Core hypothesis
Breaks of widely watched prior levels, confirmed by a retest, continue further than breaks at
random prices, by more than the option break-even.

### 8.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Prior-day high breaks in up-trends, lows in down-trends; symmetric. |
| Sideways | Levels hold and breaks fail — the sweep case. |
| High volatility | Levels are crossed easily and mean less. |
| Low volatility | Levels hold more often; breaks are small. |
| Opening | Gap openings place price beyond prior levels with no "break" at all. |
| Mid-session | The usual window. |
| Closing | Late breaks meet late momentum. |
| Expiry day | OI-wall breaks; the largest expiry moves start with a wall break **[P, in-sample]**. |
| Never activate | Levels with no evidence of mattering (placebo-level performance); breaks right before events **[U]**. |

### 8.5 Signals
- **Necessary:** a level definition fixed in advance; break by close.
- **Plausibly additive:** same-day levels (OR, day extremes) over prior-day levels (§8.11); retest
  hold; time of day.
- **Tested negative:** level "strength" or touch counts, OI at the level, prior-day levels in general
  (§8.11).

### 8.6 Options translation
As Strategy 1, but breaks happen throughout the day, so theta cost varies by entry time: mid-session
0DTE entries need faster moves. The retest helps stop placement; it does not change the greeks.

### 8.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Trend days that break same-day reference levels. |
| Worst regime | Range days; days where many levels are close together. |
| Time windows | 09:45–14:00. |
| Required confirmation | Close beyond the level; retest that holds. |
| Common false signals | Breaks of crowded levels near each other; levels nobody uses. |
| Failure scenarios | Retest that fails; level-to-level oscillation. |
| Advantages | Objective invalidation point; many levels, many chances. |
| Disadvantages | Level choice is a large free parameter; placebo evidence is unfavourable. |
| Hidden risks | Multiple testing over level types; in-sample fit to one regime. |
| NIFTY / SENSEX | Both; wall-break behaviour differed by index in this project (§8.11). |
| Options buying | Moderate. |
| Research-backed improvements | Always compare against placebo levels; prefer same-day levels; separate expiry-day wall breaks as their own hypothesis. |

### 8.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Seconds. |
| OI change? | OI at the level did not help (§8.11). |
| Order-book imbalance? | Depth peaks at levels exist (Kavajecz); depleting depth before a break may signal it **[U]**. |
| IV expansion? | Not a confirmation. |
| False vs genuine? | Retest hold is the only rule tested at scale (§8.11). |
| Late entry? | Retest entries are later but closer to the stop. |
| Sweep vs reversal? | See Strategy 3. |
| Trend exhaustion? | Not identifiable. |
| Incremental confirmations | Same-day vs prior-day level type. |
| Largest premium expansion | Expiry-day wall breaks that trend. |
| Worst risk/reward | Level clusters; low-volatility days. |

### 8.9 Measurements

| Measure | Definition | Why | Limits | Range | Test |
|---|---|---|---|---|---|
| Level hold rate vs placebo | P(price reverses within x of level) vs same at shifted levels | Does the level matter at all? | Placebo choice | shifts ±0.1–0.5 % | Permutation test (A-315 design) |
| Breakout acceptance | time beyond level / k minutes | Real break vs probe | Slower | k = 3–15 | Survival |
| Retest depth | as §3.9 | Demand strength | After the fact | — | Compare with non-retest breaks |
| Level confluence | number of reference levels within 0.1 % | Crowding | Arbitrary width | 0.05–0.2 % | Hold rate by count |
| Wall distance | (wall strike − spot) / ATR | Expiry barrier | OI is a clock (A-152) | — | Expiry-day only |

### 8.10 Failure analysis
If levels do not hold more often than random prices (this project's A-315 and swing-zone results,
§8.11), a level-break strategy is a time-of-day breakout strategy with extra parameters. Positive
results then come from the regime (trend frequency), not from the levels. Expect failure out of
sample in range regimes.

### 8.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-025 | Zone events by type | Sep sessions | No type beats the baseline | CLOSED |
| A-037 / A-070 / A-074 | Break-retest (brt) | Ticks; unseen days | Test +₹1.34 L PF 1.86; held-out −₹8,064; 7 unseen days 20 trades, 2 wins, −₹1.36 L | FAIL, removed |
| A-315 | Multi-timeframe S/R vs placebo levels | 1,049 index-days | Hold 45.5 % vs 46.5 % placebo; 45.7 % vs 47.9 % in validation | FAIL |
| A-119 | OI-wall break | Ticks | Test PF 0.80, held-out −₹1.11 L | FAIL |
| A-131 / A-144 / A-145 | Zone break + OI + volume (zbf) | Ticks; 169 NIFTY bar days | Ticks +₹14.9 L, all of it expiry 0DTE (non-expiry PF 0.78); bars alone +₹16.9 L PF 1.59, every month positive; in the set −₹7.5 L | FAIL in the set |
| A-400 | Level trader (human chart reading) | 31 tick days | +₹9.17 L PF 1.61; H2 −₹1.15 L; opening levels +₹14.9 L, prior-day −₹5.7 L (post hoc) | FAIL |
| A-418 / A-420 | srb | Bars; ticks | Bars train PF 0.70–0.81, valid 0.58–0.73; ticks +₹13.8 L PF 1.86 | Ticks-only PASS |
| A-426 / A-428 / A-430 | 12 break / retest / failed-break variants; sbr engine | Ticks; bars 2024–26 | Break-retest S2F0 ticks PF 2.60; **bars lose in all three periods (−6.07 / −2.12 / −0.42 %)**; sbr-v2 engine ticks +₹22.7 L PF 4.18 | FAIL on bars |
| A-437 / A-444 | OI gate/hold; ~30 entry filters | Ticks | −₹6.02 L; filters lose even in H1 | FAIL |
| A-485 | sbr-v27 alone | All tick days | +₹5.96 L PF 5.50; since 9 Nov −₹43,344 on 7 sessions | **sbr-v27 LIVE** |
| A-339 / A-379 | Wall-break rider (wbr), expiry index | 12–13 expiry tick days | v9 +₹32.2 L (11 of 12 wins) vs no-OI control −₹0.58 L; v13 +₹33.4 L; **no out-of-sample result exists** (A-342 bar check stopped) | **wbr-v29 LIVE**, in-sample only |

**Reading.** The levels themselves do not hold better than random prices (A-315, swing zones),
yet break-retest strategies make money on 2026 tick days and lose on 2024–25 bars. That combination
says the profitable component is *breakout in a trending regime*, not the level. The one place where
level information appears to add value — OI walls on expiry days (wbr, A-339) — rests on 12–13 days
and has no out-of-sample test.

### 8.12 Conclusion
- **Research strength:** weak–moderate. Levels mark liquidity (Kavajecz) but do not predict direction.
- **Supporting:** Osler 2000; Kavajecz & Odders-White 2004; sbr and wbr on 2026 tick days.
- **Contradictory:** A-315 placebo; swing zones; A-426 bars in all three periods; A-037/A-070.
- **Best:** trend days breaking same-day levels; expiry wall breaks (in-sample).
- **Worst:** range regimes; clustered levels.
- **Options-buying suitability:** moderate.
- **Unanswered:** is wbr's wall-OI effect real out of sample? Do weekly levels (the A-315 hint) hold
  up when registered in advance (A-318, registered, not run)?

---

## 9. Strategy 7 — Trend Acceleration + Runner

### 9.1 Definition
Once a trend is established (new day extremes, expanding range, price persistently on one side of
VWAP), enter or add on acceleration and hold part of the position as a **runner** with a wide trail,
aiming to capture the extended move to the close rather than a fixed target.

### 9.2 Foundation
- **Intraday time-series momentum** **[E, US/global]**: the first half-hour (Gao et al. 2018) and the
  rest of the day (Baltussen et al. 2021) predict the last half-hour, across 60+ futures markets
  1974–2020; Li, Sakkas & Urquhart (2022) find it in 16 developed markets out of sample. Indian
  evidence is unverified. Baltussen et al. tie the effect to **negative-gamma hedging by option
  sellers** — a channel that would be strong in an options market dominated by retail buyers and
  dealer/prop sellers **[T for India]**.
- **India, 2026 [P]:** the same test design on NIFTY/SENSEX found nothing (A-163: +0.23 bp, CI
  [−2.71, +3.31]). The global effect cannot be assumed here.
- **Stop cascades** propagate trends over hours (Osler 2005) **[O]**.
- **Payoff shape.** Trend-following returns resemble a long lookback straddle (Fung & Hsieh 2001)
  **[E]**: many small losses, rare large gains. A runner is that payoff by construction, and an
  option on top adds convexity. This is the only one of the seven whose payoff profile is
  *structurally aligned* with being long options.
- **Different from retail?** The "let winners run" principle is universal; the evidence-backed part
  is the late-day momentum and the convex payoff, not any acceleration indicator.

### 9.3 Core hypothesis
On days that are trending by mid-session, the rest of the day continues the trend often enough, and
the continuation on trend days is large enough, that holding a runner beats taking profits early —
even after the givebacks on days that turn.

### 9.4 Market conditions

| Condition | Behaviour |
|---|---|
| Bullish / bearish | Either; bearish trends are faster and PE runners gain vega (L4 in reverse). |
| Sideways | Losses are small if entries require an established trend, but frequent. |
| High volatility | Bigger trends, bigger givebacks. |
| Low volatility | Trends too small to pay for runners. |
| Opening | Too early to know the day type. |
| Mid-session | Where trend days become identifiable. |
| Closing | Late-day momentum evidence is strongest here **[O]**. |
| Expiry day | The largest premium expansions in this project's data (0DTE gamma on afternoon trend legs; e.g. a NIFTY call going from 30 to 145 on 13 Oct, project memory) **[P]**. Theta after 13:30 is brutal if the trend stalls. |
| Never activate | Before a trend is established; after the day's range is already extreme relative to history (spent); 0DTE after ~14:45 for new entries **[U]**. |

### 9.5 Signals
- **Necessary:** a trend definition (day range relative to normal, VWAP side persistence).
- **Plausibly additive:** time of day (later = stronger momentum evidence but more theta).
- **Tested negative:** exhaustion signals, hold-longer rules in general, PCR-based holds, profit locks (§9.11).

### 9.6 Options translation
- **Best fit of the seven**: convex payoff on a convex instrument. On trend days, 0DTE premium can
  expand several-fold.
- **But** the runner gives back open profit on days that reverse; on 0DTE the giveback is fast. The
  exit rule determines the strategy, and in this project no exit rule has beaten simple ones (§9.11).
- **Strike drift.** A long runner moves deep ITM (delta → 1, little gamma left) or, on a reversal,
  back OTM; rolling is a separate decision with its own costs.

### 9.7 Profile

| Item | Assessment |
|---|---|
| Best regime | Trend days; expiry trend days above all. |
| Worst regime | V-reversal days; afternoons that stall on 0DTE. |
| Time windows | Entries 10:30–14:00; exits by trail or close. |
| Required confirmation | An established trend, not a single bar. |
| Common false signals | Late-morning extensions that reverse at lunch; the third push of a move. |
| Failure scenarios | Giveback of open profit; entering at the exhaustion point. |
| Advantages | Captures the right tail; aligned with the best-documented intraday effect; uses option convexity. |
| Disadvantages | Results concentrated in few days; large open-profit swings; exit design is hard. |
| Hidden risks | Survivorship of the memorable trend days; capital crowding on the same trend days. |
| NIFTY / SENSEX | Both; SENSEX expiry days carried the largest trend-rider results in this project (§9.11). |
| Options buying | Best structural fit. |
| Research-backed improvements | Judge exits on all days, not on trend days; report results with the best day removed; size so that one stalled 0DTE afternoon cannot dominate. |

### 9.8 Advanced questions

| Question | Answer |
|---|---|
| Futures earlier? | Irrelevant at this horizon. |
| OI change? | No value as an exit or hold signal (A-325 writer-flip exit, A-370 PCR hold) **[P]**. |
| Order-book imbalance? | Not at this horizon. |
| IV expansion? | On down-trends IV expansion adds to PE gains; not a signal. |
| False vs genuine trend? | Day-range ratio and VWAP persistence identify trend days late in the day; earlier, no input beat chance (A-094, A-357) **[P]**. |
| Late entry? | Inherent; the trend is "proven" only after much of it is done (A-385). |
| Sweep vs reversal? | n/a. |
| Trend exhaustion? | Not identifiable with tested inputs **[P]**. |
| Incremental confirmations | Time of day; range ratio. |
| Largest premium expansion | Expiry-afternoon trend legs. |
| Worst risk/reward | Late entries on 0DTE that stall. |

### 9.9 Measurements

| Measure | Definition | Why | Limits | Range | Test |
|---|---|---|---|---|---|
| Trend persistence | fraction of the last N minutes with close on the trend side of VWAP | Day-type identification | Lags | N = 30–120; 0.7–0.95 | P(new extreme in next 60 min) |
| Range expansion | day range so far / median day range to the same minute | Trend day | Known late | 1.2–2× | Same |
| Momentum acceleration | slope of cumulative return over the last 15 min vs prior 60 min | Acceleration | Noisy | — | Incremental to persistence |
| Rest-of-day predictor | sign of open-to-14:30 return as predictor of 14:30–15:30 (Gao/Baltussen design) | The documented effect | Weak in Asia (Li et al.) | different split times | Regression with day-clustered errors |
| Giveback ratio | (peak open P&L − exit P&L) / peak | Exit quality | Outcome, not predictor | — | Compare exit rules on all days |

### 9.10 Failure analysis
Concentration risk: if 5 % of days carry the result, a sample of 30 days contains one or two of them,
so totals are noise around those days. Exit rules tuned on trend days give back on normal days.
Late-day momentum is documented in liquid futures but weaker in Asia; Indian evidence is lacking.

### 9.11 Project evidence
| Row | Test | Data | Result | Status |
|---|---|---|---|---|
| A-163 | Gao et al. intraday momentum on NIFTY/SENSEX | 366 index-days 2026 | +0.23 bp, CI [−2.71, +3.31]; halves +2.88 / −2.82 bp; ATM option 14:59 → 15:24 −2.53 % per trade before costs | **FAIL: no intraday momentum in 2026** |
| A-029 / A-357 / A-231 | Expiry trend rider (etr) | Ticks; 429 bar days | Test +₹2.82 L on 4 trades (one +₹5.27 L), held-out −₹93,786; ticks 10 trades +₹17.2 L; bars +₹23.3 L PF 1.29 but H2 −₹3.1 L and −₹11.5 L without the best 3 days | **etr-v1 LIVE** (user decision) |
| A-064 / A-227 | Trend-day rider; non-expiry trend rider | Ticks; Aug bars | Test PF 1.03, held-out −₹21,162; trr +₹2.29 L alone, others −₹96,595 | FAIL |
| A-065 / A-349 / A-355 | Break-retest runner brtr-v1 | Ticks; 2025 bars | 28 tick days +₹6.94 L PF 2.87 (12 held-to-close trades +₹10.68 L, 58 stops −₹5.38 L); 2025 bars +₹13.8 L PF 1.35 | Removed from live 18 Nov (A-476) |
| A-354 | Continuation runner bcr-v1 | Ticks; bars | Ticks PF 0.04; 2026 bars PF 1.03; 2025 PF 0.93 | FAIL |
| A-110 / A-112 / A-385 | Hold longer / to 15:15 | Ticks; bars | Holding pays on with-trend days (+₹58.1 L), costs on range (−₹56.3 L) and against days (−₹21.9 L); holding when a trend is *visible* at the exit −₹13.6 L | Descriptive: no hold rule |
| A-411 | Where the money is | 31 tick days | 95 % of +₹70.9 L came from 14 caught trend days; quiet days +₹3.17 L but hold the worst loss days | Descriptive |
| A-357 | Oracle gap | 28 tick days | Perfect entry gate ceiling +₹13.6 L vs perfect exit +₹65.5 L; no entry feature beats shuffled outcomes | Descriptive |
| A-277 / A-352 / A-478 / A-405 | Runner exits, MFE trail, 45 exit overlays, pasted exit engine | Ticks; bars | All fail; 0 of 45 overlays improve both halves | FAIL |

**Reading.** This is where the project's money has come from (A-411), and where the theoretical
fit with option buying is best. But the documented mechanism — late-day intraday momentum — did
not appear in 2026 NIFTY/SENSEX data (A-163), and the long-run bar evidence for the strategies that
ride trends is positive but concentrated in a few days (etr) or not tested on 2024–25 (obc). Exit
research has hit a wall: the money left on the table is large (A-357: exit-at-peak ceiling +₹65.5 L)
but no rule recovers it without giving back more on other days (A-385, A-478).

### 9.12 Conclusion
- **Research strength:** strongest structural case of the seven (convex payoff on a convex
  instrument; trend-following literature), with an India-specific gap: no late-day momentum in 2026.
- **Supporting:** Gao et al. 2018; Baltussen et al. 2021; Fung & Hsieh 2001; Osler 2005; A-411,
  A-349, A-355, etr on ticks.
- **Contradictory:** A-163; Li et al. (weak in Asia); A-385/A-478 (no exit rule); etr bars H2 negative.
- **Best:** expiry trend days. **Worst:** V-reversals and 0DTE afternoons that stall.
- **Options-buying suitability:** best of the seven.
- **Unanswered:** can trend days be identified *early enough* to matter (A-395 says partly, by
  09:45)? Is the 2026 profit pool a regime that will close?

---

## 10. Comparative analysis

Qualitative only; no scores. "P" marks a cell that rests on this project's tests.

| Dimension | ORB + Retest | VWAP + EMA | Sweep + Reversal | Compression → Expansion | Momentum Ignition | S/R Break + Retest | Trend + Runner |
|---|---|---|---|---|---|---|---|
| Signal quality | Moderate: OR width predicts day type (A-395, P) | Low: indicator layer redundant | Low: no discriminator (A-506, P) | Low: premise reversed (A-167, P) | Low as a signal: decays in minutes | Low: levels = placebo (A-315, P) | Moderate: trend days identifiable, but late |
| Directional accuracy | Not shown above chance outside 2026; win rates 17–35 % in A-414 (P) | Not shown outside 2026 | Below chance in tests (A-391 30 %, P) | ~50 % (direction not predicted) | Not shown; A-162 hit 47 % on bars (P) | Not shown outside 2026 | Not shown; A-163 null (P) |
| Profit potential per winner | High on trend days | Medium | Medium | Low (directional) / variable (straddle) | High when right | Medium–high | Highest (right tail) |
| False-breakout frequency | High (after 09:30, 8 of 8 reversed in A-076, P) | High whipsaw in ranges | n/a (trades false breaks); false reversals frequent | Very high (13 of 16 back inside, A-015; 36 of 52, A-490, P) | High | High | Low at entry; high giveback |
| Regime dependency | Very high | High | High (range-only) | High | High | Very high | Highest (needs trend days) |
| Volatility dependency | Needs above-normal | Moderate | High vol helps the move, hurts the option | Premised on low vol | High | Moderate | Needs high |
| Time-of-day dependency | Extreme (opening only) | Mid-session | Moderate | Mid-session / expiry afternoon | Avoid open and events | Moderate | Late session |
| Expiry-day suitability | Good (morning) | Morning only | Poor (adverse selection) | Poor (sell side wins, A-292, P) | Risky | Wall breaks, in-sample only (P) | Best |
| Option premium behaviour | Morning IV bleeds (L3) | Slow moves (L1–L2) | Vega against the entry | Pays the volatility premium | Pays IV spikes | As ORB, intraday | Convex expansion on trend legs |
| Theta sensitivity | Low (morning) | High on 0DTE midday | High (slow reversals) | Highest (two legs) | Low (short hold) | Medium | High on 0DTE after 13:30 |
| IV-crush risk | Medium | Low | High | High | High | Low–medium | Low for PE, medium for CE |
| Liquidity requirements | High (09:15–09:30 spreads) | Low–medium | High | High (two legs) | Highest | Medium | Medium |
| Execution difficulty | High at the open | Low | High | High | Highest (latency) | Medium | Medium (exit design) |
| Robustness | Option-priced versions fail 2024–25; index-level edge thin but persistent (A-500, P) | Fails 2024–25 bars (A-168, P) | Fails everywhere (P) | Fails everywhere (P) | Pure signals fail; obc holds on 2026 bars only (P) | Fails all bar periods (A-426, P) | Concentrated in few days; brtr 2025 bars PF 1.35 (P) |
| Overfitting risk | High (OR length, filters) | High (EMA lengths) | Very high (hindsight levels) | High (box definitions) | High (thresholds) | Very high (level choice) | High (exits, few days) |

---

## 11. Research-based conclusions

### 11.1 Individual conclusions

The detailed conclusions are at the end of each strategy section (§3.12, 4.12, 5.12, 6.12, 7.12,
8.12, 9.12). In brief:

| Strategy | Research strength | Strongest supporting evidence | Strongest contradicting evidence | Options-buying fit |
|---|---|---|---|---|
| ORB + Retest | Moderate | Holmberg 2013; A-395 | A-414, A-173 (2024–25 losses with option prices) | Good in principle |
| VWAP + EMA | Weak–moderate | Intraday momentum literature (non-India) | Bajgrowicz & Scaillet 2012; A-163; A-168 | Moderate |
| Sweep + Reversal | Weak | Grossman & Miller 1988; Nagel 2012 | Osler 2003/2005; A-391; A-506 | Poor |
| Compression → Expansion | Weakest | (none specific) | Volatility clustering; A-167; A-513 | Poor |
| Momentum Ignition | Moderate facts, weak usability | Lillo & Farmer 2004; obc on 2026 bars | Chordia et al. 2005; A-162; A-165/A-383/A-384 | Mixed |
| S/R Break + Retest | Weak–moderate | Kavajecz & Odders-White 2004 | A-315 placebo; A-426 bars | Moderate |
| Trend + Runner | Strongest structural case | Gao 2018; Baltussen 2021; Fung & Hsieh 2001; A-411 | A-163 (no momentum in 2026 India); A-478 | Best |

### 11.2 Comparative judgements

These are research judgements, not claims of verified profitability.

1. **Strongest overall: Trend Acceleration + Runner.** It is the only one whose payoff profile
   matches a long option. It is supported by the best-replicated intraday effect in the global
   literature, and it is where this project's profit actually came from. Its weakness is that the
   Indian 2026 data showed no late-day momentum. The profit therefore comes from catching whole
   trend days, which cannot yet be identified early.
2. **Strongest bullish: Opening Range Breakout (gap-aligned upside break).** It enters when theta
   per minute is lowest and when the day type is decided (A-395). Every bullish CE strategy pays the
   spot–vol penalty (L4); ORB pays it in the shortest holding window. The evidence does not separate
   performance by direction for any strategy, so this is a greeks-based judgement.
3. **Strongest bearish: Trend Acceleration + Runner (PE).** Down-trends are faster, and index IV
   rises as the index falls, so a PE runner earns delta and vega together. This is mechanism, not
   measured performance.
4. **Strongest reversal: Liquidity Sweep + Reversal**, by default, as the only reversal strategy of
   the seven. It is weak: no version passed any test in this project.
5. **Strongest momentum: Momentum Ignition, used as a timing device for a trend entry.** The
   evidence supports a burst *plus* trend confirmation (obc), not ignition alone.
6. **Strongest volatility-expansion: Opening Range Breakout, not Compression → Expansion.** The
   opening range is the day's natural volatility expansion. A wide opening range predicts trend
   days (A-395), while compression predicts *fewer* large moves (A-167).
7. **Strongest for extended moves: Trend Acceleration + Runner.**

### 11.3 Final ranking and reasons

1. **Trend Acceleration + Runner.** Strongest rationale (time-series momentum, stop cascades,
   trend-follower convexity). Best option fit. The project's profit pool, though concentrated.
   Ranked first despite A-163 because nothing else combines a documented mechanism with a matching
   payoff.
2. **Opening Range Breakout.** Best external documentation of the setups. A genuine,
   pre-registered day-type finding (A-395). The most theta-friendly entry window. Ranked below the
   runner because its measured per-trade edge is too thin for options (A-500) and its option-priced
   versions lost in 2024–25. **Drop the mandatory retest**: it selects weaker breakouts, and no test
   has shown it helps.
3. **Momentum Ignition (as timing).** The microstructure facts are among the best established of
   all seven. As a stand-alone buyer's signal it fails: too small, too fast, sometimes
   manufactured. It ranks third because, inside a trend strategy (obc), it has the strongest
   out-of-tick evidence in the project (2026 bars, PF 1.56). That ranking depends on an untested
   2024–25 result.
4. **VWAP + EMA Continuation.** Simple, many opportunities, and a live strategy that holds on 2026
   data. But the literature on indicator rules after costs is negative, the strategy loses on
   2024–25 bars, and the VWAP component has never helped.
5. **S/R Breakout + Retest.** Big tick-day results, but the levels themselves are no better than
   random prices. The strategy is a regime-dependent breakout with many free parameters. Highest
   overfitting risk among the profitable ones.
6. **Liquidity Sweep + Reversal.** Sound microstructure and the wrong default: continuation is
   more common than reversal after stops are run. Unidentifiable ex ante (A-506), and hostile option
   greeks.
7. **Volatility Compression → Expansion.** Its premise is contradicted by established finance and
   by this project's own measurement. The straddle form pays the volatility premium. Not worth
   further testing as an option-buying strategy.

### 11.4 Which deserve further quantitative testing

These are the open questions whose answers would change the ranking. They are not a plan.

- **Trend + Runner:** Can trend days be identified by about 10:00 well enough to gate entries?
  A-395's +10.6 pp is an index-level result; A-396's engine gates failed. Is the 2026 trend-day
  frequency a regime that is closing? A-395's effect shrank from +17.4 pp in 2024 to +3.3 pp in 2026.
- **ORB:** Compare retest and non-retest breaks on the same days. Test whether a cheaper exposure
  (index futures rather than options) is what the thin A-500 edge needs. The second is outside this
  report's options-buying scope.
- **Momentum Ignition / obc:** Run obc on 2024–25 bars. Until then its edge cannot be separated
  from the 2026 regime.
- **S/R:** Test whether weekly levels (the post-hoc A-315 hint, A-318 registered) hold out of
  sample. Test whether wbr's wall-OI effect survives any out-of-sample test.
- **Not worth more testing:** Compression → Expansion as a buyer's strategy; sweep-reversal with
  price, OI or 1-minute flow inputs (13 attempts); further flow-signal variants at bar resolution.
  The one sweep question left open, book refill within seconds, needs data quality the project may
  not have.

### 11.5 What this report does not establish

- No external, peer-reviewed study of any of the seven on NIFTY or SENSEX with costs was found.
  The global evidence is mostly US and partly from practitioners.
- The project's tick sample is about 36 days from one regime. Its bar sample is long but coarse.
  FAIL verdicts are gate results, not proofs of no edge.
- Direction-specific (bullish vs bearish) performance has not been measured for any strategy.

---

## 12. Sources

Dates are publication dates; working papers are marked. URLs are the ones checked for this report or
for the 22 Oct brief.

**Option returns, volatility premium, 0DTE**
- Muravyev, D. & Ni, X. (2020). Why do option returns change sign from day to night? *Journal of Financial Economics* 136(1), 219–238. https://ideas.repec.org/a/eee/jfinec/v136y2020i1p219-238.html
- Bhat, Pandey & Rao (2024). Day/night asymmetry in NIFTY option returns. *Journal of Futures Markets* 44, 1320–1337. https://law-journals-books.vlex.com/vid/the-asymmetry-in-day-1115554990
- Coval, J. & Shumway, T. (2001). Expected option returns. *Journal of Finance* 56(3).
- Bakshi, G. & Kapadia, N. (2003). Delta-hedged gains and the negative market volatility risk premium. *Review of Financial Studies* 16(2).
- Gârleanu, N., Pedersen, L. H. & Poteshman, A. (2009). Demand-based option pricing. *Review of Financial Studies* 22(10).
- Dim, C., Eraker, B. & Vilkov, G. (2024). 0DTEs: Trading, gamma risk and volatility propagation. SSRN 4692190 (working paper). https://ssrn.com/abstract=4692190
- Beckmeyer, H., Branger, N. & Gayda, L. (2023). Retail traders love 0DTE options… but should they? SSRN (working paper); coverage https://cxoadvisory.com/individual-investing/retail-0dte-option-trader-performance
- Ni, S., Pearson, N. & Poteshman, A. (2005). Stock price clustering on option expiration dates. *Journal of Financial Economics* 78(1).
- Golez, B. & Jackwerth, J. (2012). Pinning in the S&P 500 futures. *Journal of Financial Economics* 106(3).

**Intraday momentum, opening range, VWAP**
- Gao, L., Han, Y., Li, S. Z. & Zhou, G. (2018). Market intraday momentum. *Journal of Financial Economics* 129(2). https://profiles.wustl.edu/en/publications/market-intraday-momentum/
- Baltussen, G., Da, Z., Lammers, S. & Martens, M. (2021). Hedging demand and market intraday momentum. *Journal of Financial Economics* 142(1). https://pure.eur.nl/en/publications/hedging-demand-and-market-intraday-momentum/
- Li, Z., Sakkas, A. & Urquhart, A. (2022). Intraday time series momentum: global evidence and links to market characteristics. *Journal of Financial Markets* 57. https://ideas.repec.org/a/eee/finmar/v57y2022ics138641812100001x.html
- Holmberg, U., Lönnbark, C. & Lundström, C. (2013). Assessing the profitability of intraday opening range breakout strategies. *Finance Research Letters* 10(1), 27–33. https://ideas.repec.org/a/eee/finlet/v10y2013i1p27-33.html
- Crabel, T. (1990). *Day Trading with Short Term Price Patterns and Opening Range Breakout* (practitioner book).
- Zarattini, C. & Aziz, A. (2023). Can day trading really be profitable? SSRN 4416622 (working paper; ORB on QQQ/TQQQ). https://papers.ssrn.com/abstract=4416622
- Zarattini, C., Barbon, A. & Aziz, A. (2024). A profitable day trading strategy for the U.S. equity market (ORB on stocks in play). Swiss Finance Institute working paper. https://concretumgroup.com/a-profitable-day-trading-strategy-for-the-u-s-equity-market/ ; replication https://www.quantconnect.com/research/18444/opening-range-breakout-for-stocks-in-play/
- Zarattini, C., Aziz, A. & Barbon, A. (2024, rev. Feb 2025). Beat the market: an effective intraday momentum strategy for S&P500 ETF (SPY). SFI working paper 24-97. https://www.sfi.ch/de/publications/n-24-97-beat-the-market-an-effective-intraday-momentum-strategy-for-s-p500-etf-spy
- Zarattini, C. & Aziz, A. (13 Nov 2023). Volume Weighted Average Price (VWAP): the holy grail for day trading systems. SSRN 4631351 (working paper). https://concretumgroup.com/volume-weighted-average-price-vwap-the-holy-grail-for-day-trading-systems/
- Structural limits of OHLCV-based intraday momentum signals in MNQ futures: a systematic falsification study (2026). arXiv 2605.04004 (preprint). https://arxiv.org/pdf/2605.04004
- Berkowitz, S., Logue, D. & Noser, E. (1988). The total cost of transactions on the NYSE. *Journal of Finance* 43(1).
- Madhavan, A. (2002). VWAP strategies. *Trading* (Institutional Investor journals), Spring 2002.

**Technical rules and data snooping**
- Brock, W., Lakonishok, J. & LeBaron, B. (1992). Simple technical trading rules and the stochastic properties of stock returns. *Journal of Finance* 47(5).
- Sullivan, R., Timmermann, A. & White, H. (1999). Data-snooping, technical trading rule performance, and the bootstrap. *Journal of Finance* 54(5).
- White, H. (2000). A reality check for data snooping. *Econometrica* 68(5).
- Bajgrowicz, P. & Scaillet, O. (2012). Technical trading revisited: false discoveries, persistence tests, and transaction costs. *Journal of Financial Economics* 106(3), 473–491. https://econpapers.repec.org/RePEc:eee:jfinec:v:106:y:2012:i:3:p:473-491
- Lo, A., Mamaysky, H. & Wang, J. (2000). Foundations of technical analysis. *Journal of Finance* 55(4).
- Harvey, C., Liu, Y. & Zhu, H. (2016). …and the cross-section of expected returns. *Review of Financial Studies* 29(1).
- Bailey, D., Borwein, J., López de Prado, M. & Zhu, Q. (2014). Pseudo-mathematics and financial charlatanism. *Notices of the AMS* 61(5).
- Bailey, D. & López de Prado, M. (2014). The deflated Sharpe ratio. *Journal of Portfolio Management* 40(5).
- Park, C.-H. & Irwin, S. (2007). What do we know about the profitability of technical analysis? *Journal of Economic Surveys* 21(4).

**Microstructure: levels, stops, liquidity, order flow**
- Osler, C. (2000). Support for resistance: technical analysis and intraday exchange rates. FRBNY *Economic Policy Review* 6(2).
- Osler, C. (2003). Currency orders and exchange rate dynamics: an explanation for the predictive success of technical analysis. *Journal of Finance* 58(5).
- Osler, C. (2005). Stop-loss orders and price cascades in currency markets. *Journal of International Money and Finance* 24(2), 219–241 (FRBNY Staff Report 150, 2002). https://ideas.repec.org/p/fip/fednsr/150.html
- Kavajecz, K. & Odders-White, E. (2004). Technical analysis and liquidity provision. *Review of Financial Studies* 17(4), 1043–1071. https://ideas.repec.org/a/oup/rfinst/v17y2004i4p1043-1071.html
- Grossman, S. & Miller, M. (1988). Liquidity and market structure. *Journal of Finance* 43(3).
- Nagel, S. (2012). Evaporating liquidity. *Review of Financial Studies* 25(7).
- Kyle, A. (1985). Continuous auctions and insider trading. *Econometrica* 53(6).
- Chordia, T., Roll, R. & Subrahmanyam, A. (2005). Evidence on the speed of convergence to market efficiency. *Journal of Financial Economics* 76(2).
- Cont, R., Kukanov, A. & Stoikov, S. (2014). The price impact of order book events. *Journal of Financial Econometrics* 12(1).
- Tripathi, A., Dixit, A. & Vipul (2021). Order imbalance and returns on NSE stocks. *Finance Research Letters* 41. https://ideas.repec.org/a/eee/finlet/v41y2021ics1544612320316779.html
- Lillo, F. & Farmer, J. D. (2004). The long memory of the efficient market. *Studies in Nonlinear Dynamics & Econometrics* 8(3).
- Lo, A. & MacKinlay, A. C. (1990). An econometric analysis of nonsynchronous trading. *Journal of Econometrics* 45.
- U.S. SEC (14 Jan 2010; 75 FR 3594, 21 Jan 2010). Concept release on equity market structure, Release 34-61358 (describes "momentum ignition" as a directional HFT strategy of potential concern). https://www.sec.gov/rules/final/34-61358.htm

**Volatility**
- Engle, R. (1982). Autoregressive conditional heteroscedasticity. *Econometrica* 50(4).
- Bollerslev, T. (1986). Generalized autoregressive conditional heteroskedasticity. *Journal of Econometrics* 31(3).
- Corsi, F. (2009). A simple approximate long-memory model of realized volatility. *Journal of Financial Econometrics* 7(2).
- Wood, R., McInish, T. & Ord, J. K. (1985). An investigation of transactions data for NYSE stocks. *Journal of Finance* 40(3) (intraday U-shape).
- Andersen, T. & Bollerslev, T. (1997). Intraday periodicity and volatility persistence in financial markets. *Journal of Empirical Finance* 4.
- Singh & Gangwar. Intraday volatility of NIFTY futures, 2011–2018. MPRA working paper 89689. https://mpra.ub.uni-muenchen.de/89689/
- Fung, W. & Hsieh, D. (2001). The risk in hedge fund strategies: theory and evidence from trend followers. *Review of Financial Studies* 14(2).
- India VIX behaviour (asymmetric response) — https://iimidr.ac.in/wp-content/uploads/2019/12/v2010-issue2-The-Behaviour-of-Indias-Volatility-Index.pdf

**Indian regulation and market structure**
- SEBI studies of individual F&O traders: Jan 2023 (FY22), Sep 2024 (FY22–FY24), Jul 2025 (FY25), Aug 2026 (FY26, PR 50/2026). Secondary coverage listed in `docs/research/2026-10-22/market-research.md`.
- SEBI circular, 1 Oct 2024: measures for index derivatives (one weekly benchmark per exchange from 20 Nov 2024, contract size, upfront premium, expiry-day ELM).
- SEBI interim order in the Jane Street matter, 3 Jul 2025 (expiry-day index manipulation allegations, disputed by the firm). Coverage: https://blogs.law.ox.ac.uk/oblb/blog-post/2025/07/jane-street-and-expiry-day-trap-unpacking-sebis-crackdown-algorithmic
