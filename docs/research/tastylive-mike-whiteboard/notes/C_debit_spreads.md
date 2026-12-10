# Batch C_debit_spreads (14 videos, all read in full)

Note: 013 and 058 are the SAME episode (identical script, different caption timing). Every talk is US equity-option, mostly 30-45 DTE, held to expiration or managed over weeks. Nothing is intraday and nothing is backtested. All "probabilities" are rules of thumb from the tastytrade platform.

### 013 — Option Spreads Explained | How Spreads Work
- Core idea: Why define risk (lower buying power, lower risk appetite, account limits), and how to compute max profit, max loss and break-even for short put spread, short call spread and broken-wing butterfly. Defined risk costs probability of profit and management flexibility.
- Rules/numbers: max loss = width minus credit (95/90 put spread, $1.50 credit, 5 wide -> max loss $3.50 [05:03]); 53/56 call spread, $1 credit, 3 wide -> max loss $2 [09:07]. Broken-wing call fly 70/72x2/77: credit 20c, max profit $2.20 at the short strike, max loss $2.80 [12:09-14:10]. Break-even on credit trades = buy back for the credit received [16:11].
- Evidence: pure arithmetic/payoff teaching, no data.
- Transfer to intraday buyer: NO (credit-spread payoff algebra). Only the payoff algebra is reusable.
- Hypothesis: none.
- Screenshot: none needed.

### 058 — Defined Risk Spreads Explained (duplicate of 013)
- Same content, numbers and timestamps within ~10 s of 013. Same verdict. Do not count it as independent support for anything.

### 014 — Leverage Explained
- Core idea: Leverage magnifies gains and losses. Compares return on capital for stock (cash vs 2:1 margin), a long call, and a short put. Long naked options give the highest return on capital and the lowest probability of profit.
- Rules/numbers: 100-strike call bought at $2 with stock to 105 -> $300 net on $200 = 150% ROC vs 10% for stock [06:16]. Break-even for the long call = strike + premium (102) [09:16]; short put break-even 97.50 on $2.50 credit [11:16]. Long options have no extra leverage; buying power = debit paid [05:14]. "Trade small" and manage positions, otherwise you get blown out [12:16].
- Evidence: worked arithmetic only.
- Transfer: PARTIAL. It is the one video that speaks to our sizing problem qualitatively: leverage multiplies losses as well as wins, so "trade small" is the stated remedy. He gives no sizing formula or Kelly.
- Hypothesis: none new. It supports the existing finding that size, not exits, is the lever.
- Screenshot: none.

### 068 — Vertical Debit Spreads 101
- Core idea: A debit vertical is a naked long with its cost basis reduced by selling a further-OTM option. You give up the "home run" in exchange for a break-even at or better than spot and a higher probability of profit.
- Rules/numbers: Straddle the spot: do not buy OTM or deep-ITM verticals [01:01]. Stock 100, buy 95 call at $7.50, sell 105 call at $2.50 -> $5 debit on a 10-wide spread, max profit $5, break-even = 100.00 (spot), POP about 50%, ROC 100% [02:01-05:02]. Paying more (e.g. $6) lowers max profit to $4 and raises POP [04:02]. Moving the long strike deeper ITM (put 107 at $8.20, sell 95 put at $1.45 -> $6.75 debit) puts break-even 25c in your favour and lowers ROC [11:10-12:11]. Use in low IV, and for expensive underlyings [13:11-15:10]. Takeaway: remove the home run for a higher POP [13:11].
- Evidence: assertion plus worked arithmetic. The "naked long is a low-probability trade that will not work in the long run" is stated as fact, not shown from data.
- Transfer: PARTIAL. The break-even and capped-upside mechanics carry exactly. The "low IV only" condition and the 45-DTE extrinsic numbers do not. At 0-4 DTE the long ITM leg has little extrinsic left, so the short leg's offset is smaller in rupees, but the spread width is the same fraction of spot move. See the replacement analysis at the end of this file.
- Hypothesis H-DV1: on minute option data, replace each naked ATM buy with a 1-strike-ITM long plus a short at (long + N strikes). Compare PF, win rate, worst-day loss and total P&L on the same entry signals. The spread should cut the loss per losing trade and cut the slippage cost of the premium paid, but give up the tail on trend days. Our profit is concentrated on trend days, so the capped payoff is the main thing to measure. See also H-DV3.
- Screenshot: 08:08 (naked vs spread risk profile graph) and 12:11 (put example with ITM shift).

### 069 — How to Trade Vertical Debit Spreads (adjustments)
- Core idea: Debit spreads are for low-vol regimes. Straddle spot, because the point is cost-basis reduction on the long leg. The only adjustment he would make is rolling the short strike down toward the original spot after a loss. He says never roll the whole spread for a debit, because repeated debit rolls lock in a loss.
- Rules/numbers: 95/105 call spread bought at $4.90; if stock falls, roll short call to 100 for 30c credit -> debit $4.60, max profit falls but profit if the stock returns is $0.40 [08:08-10:09]. No adjustment if the stock rises or is unchanged [10:09-13:12]. Do not bother with small credits (5c) because commission was $1.50 each way [14:14]. Max loss falls from $7.50 (naked 95 call) to $4.60-$4.90 [16:15-17:16]. Rolling for a debit: if cost basis reaches the width, profit is impossible [17:16-18:17]. Max profit is reached only at expiration; extrinsic keeps the spread below max profit early [11:09-12:12].
- Evidence: assertion with one worked example. Says it "took me a while to come to this conclusion"; no data.
- Transfer: PARTIAL. The fact that a debit vertical reaches max profit only near expiry is a real cost for a 0DTE holder who exits intraday, so we would never see the full width unless held to the close. The roll-down adjustment is NO (multi-day). Rolling debit trades into larger losses is a useful warning for any averaging-down logic.
- Hypothesis: none directly. It supports H-DV2 (intraday capture of the spread width is partial).
- Screenshot: 08:08 (roll-down diagram).

### 070 — Comparing Bullish Options Strategies
- Core idea: Poor man's covered call (long-dated ITM call, short near-term OTM call) versus a synthetic covered call (short ITM put). The PMCC is a long-vega diagonal with defined risk; the short ITM put is short vega with undefined risk.
- Rules/numbers: PMCC: April ITM call at $7, sell Feb 80 call for $1.70 -> max loss $5.30 [07:15-08:16]; want IV expansion, deploy in low IV [08:16-09:17]. Synthetic: sell 80 put for $6.90 (5 intrinsic, $1.90 extrinsic), break-even 73.10, max profit $6.90 [10:19-12:20]. Max profit and break-even for calendar/diagonal cannot be calculated because later IV is unknown [04:14-05:14].
- Evidence: payoff arithmetic, assertion about assignment risk ("more extrinsic means less chance of assignment") with no data.
- Transfer: NO for the PMCC (needs two expiries and weeks). PARTIAL for the idea that a time-spread's vega is an unmodelable unknown.
- Hypothesis: none.
- Screenshot: none.

### 071 — Bullish Strategy Adjustments: PMCC vs Vertical Spread
- Core idea: Same-expiry debit vertical is nearly IV-neutral and has a calculable payoff; a PMCC is long vega and cannot be calculated. The video shows when the vertical beats it.
- Rules/numbers: June 70 call $6.60, sell June 79/80 call $1.70 -> $4.90 debit on a 5-in-the-money setup; break-even 74.90, max profit $5.10, "roughly a 50/50 shot" [10:18-11:18]. Vertical "virtually unaffected by IV" [11:18]. PMCC has positive vega and wants IV expansion [13:19-14:19]. Good for large underlyings such as a 500-600 stock [11:18-12:19]. Do not do diagonals/calendars in volatility instruments (each expiry behaves as its own underlying) [04:14-05:14].
- Evidence: arithmetic and assertion.
- Transfer: PARTIAL, and this is the key statement for our question. The claim "a same-expiry vertical is virtually unaffected by IV" is the exact property an intraday buyer wants (IV crush after an event does less damage than to a naked long). He says it qualitatively; it is not quantified for 0DTE.
- Hypothesis H-DV4: on our trade log, split naked-buy losers by IV change over the hold. Check what share of loss is explained by IV (vega) rather than delta/theta. If material, the vertical's partial vega cancellation is worth more than the loss of upside.
- Screenshot: 08:18 (June vertical, less-than-intrinsic arithmetic).

### 072 — Buy Debit Spreads For Less Than Intrinsic Value
- Core idea: Pay less for a debit vertical than the long leg's intrinsic value. This requires the short leg's premium to exceed the long leg's extrinsic. The spread then rises toward intrinsic with time even with no stock move, so theta works for you.
- Rules/numbers: Stock 75, buy 70 call $6.50 (extrinsic $1.50), sell 79 call $1.70 -> $4.80 debit, worth $5 at expiry if flat [06:02-09:03]. Put example: stock 50, buy 54 put $5 (extrinsic $1), sell 46 put at $1.10 -> $3.90 debit vs $4 intrinsic [10:04-13:06]. How to get there: move the long strike deeper ITM and the short strike closer to spot [12:07-14:09]. Fully equidistant is "pretty rare" [12:07]. For diagonals the first short leg need not cover the extrinsic because later short legs can [14:09-16:14]. Extrinsic value is highest at-the-money and tapers on both sides [12:07].
- Evidence: mechanics only. Whether this is persistent edge is not tested; it is a setup condition he says the research team talks about.
- Transfer: PARTIAL, and the most relevant video for an expiry-day buyer. On 0DTE the long leg is largely intrinsic plus a small extrinsic, so cheap "less than intrinsic" spreads are common. The flip side is that on 0DTE theta on the ATM/near-ATM short leg is large and gamma is large, so the position is not truly "theta positive" in the sense he means unless the short is further OTM and the long is ITM.
- Hypothesis H-DV3: at each signal, compute the spread debit minus the long leg's intrinsic. Compare outcomes for entries with debit < intrinsic against debit > intrinsic. Also test: is the sign of (debit minus intrinsic) a useful cost filter for the naked trade (e.g. skip ATM buys whose extrinsic exceeds X% of premium)?
- Screenshot: 07:03 (intrinsic/extrinsic calculation) and 09:03.

### 073 — Why & How to Finance Spreads
- Core idea: Selling an option against a long position reduces cost basis and moves break-even toward spot; he calls this turning low-POP trades into high-POP trades. Applies to verticals, broken-wing flies and ratio structures.
- Rules/numbers: Naked long option POP "maybe 30 to 40%" [04:02]. Equidistant ITM long + OTM short put/call spread gives about "50/50" [08:05-09:05]. A trade routed for a credit means the stock need not move [10:06]. "Take control of what we can": cost of entry is the only thing guaranteed [12:06]. Low-POP trades winning "one time or maybe three times out of 10" will eventually lose [03:02].
- Evidence: philosophy. No data.
- Transfer: PARTIAL. His 30-40% POP for a naked long is in line with our observed win rate for buys, but his conclusion (raise POP) ignores that edge is concentrated in few big winners. Raising win rate by capping upside will cut PF if the distribution is right-tailed.
- Hypothesis: see H-DV1; measure win rate and PF together, not win rate alone.
- Screenshot: none.

### 100 — What are Calendar Spread Strategies?
- Core idea: A calendar = long far-expiry, short near-expiry, same strike, debit paid. It is a "pure volatility play" with a tent-shaped P&L that peaks at the strike. Max profit and break-even cannot be computed because the long leg's later IV is unknown.
- Rules/numbers: April 100 call at $7, Feb at $2 -> $5 debit = max loss [07:05]. IV change affects longer-dated options more [14:10]. Use when IV is low. Put vs call calendar: choose by which side you are comfortable being OTM; cost about the same [12:08].
- Evidence: explanation only.
- Transfer: NO. Needs two expiries and weeks; NSE/BSE weeklies with 0-4 DTE do not give a useful back month for intraday use. The point that term structure matters is only relevant to our selling track.
- Hypothesis: none.
- Screenshot: 04:02 (calendar risk profile tent).

### 101 — How to Create a Calendar Spread (trade checklist)
- Core idea: Neutral, long-vega, low-IV trade. Price moving far either way is a loser. Close at a small percent of debit; defence is limited.
- Rules/numbers: Take 25% of debit paid as profit target with a GTC order [11:11-14:14]. Do not calculate break-even [09:10]. Only deploy in low IV; IV contracts on up-moves, expands on down-moves [04:04-07:08]. Strike near the money. No real adjustments; accept debit as max loss [13:12-15:13].
- Evidence: assertion; the claim that price up -> IV down and price down -> IV up is an equity-market regularity stated without data.
- Transfer: NO for the structure. The spot/IV relationship is PARTIAL and matters for us: it is a testable regularity for NIFTY/SENSEX (VIX often rises on falls), relevant to why a naked put buy gets a vega assist and a naked call buy gets a vega drag.
- Hypothesis H-DV5: on minute data, estimate the ATM IV change per 0.1% spot move up vs down intraday on 0-4 DTE. If calls lose vega when spot rises (IV crush on rallies) the vertical's vega offset helps call buys more than put buys; test call and put sides separately.
- Screenshot: 05:03 (spot up/down/same scenarios).

### 108 — Put Ratio Spread Strategy Tutorial
- Core idea: Front ratio put spread: buy one put, sell two lower puts, for a small credit. Neutral to bearish, positive theta, break-even far below spot, risk grows if the stock falls far past the short strikes (net short put).
- Rules/numbers: Short strike 90, long 95 (5-wide), 50c credit -> break-even 84.50 vs 89 for a plain short put [07:03-08:03]. Max profit = long spread width + credit = $5.50 [11:05]. Take profit about 50% of max ($275), not 50% of credit [13:06]. Prefer high IV [02:00-03:00]. Defence: close the long spread for max profit and roll the extra short put out [13:06-15:06]. Positive theta only if routed for a credit or for less than intrinsic [05:02].
- Evidence: arithmetic; no data.
- Transfer: NO for a buyer. It is a short-gamma structure with a naked short leg. It is in scope only for the PAPER selling track.
- Hypothesis H-DV6 (selling track): 0DTE/1DTE front-ratio put spread on NIFTY/SENSEX, routed for a credit, short strike near a support/OI wall. Check on minute data whether pinning at the short strike happens more often than the credit implies. Risk note: unlimited-ish downside past break-even; size as a naked put.
- Screenshot: 07:03 (break-even calculation).

### 116 — Wider Options Spreads: 3 Benefits
- Core idea: For short vertical credit spreads, widening the wing (long leg farther OTM) gives a bigger credit, a lower break-even and a higher POP. It makes the structure behave more like a naked short, because the long leg decays less. Scaling by widening is better than doubling contracts.
- Rules/numbers: Short 78 put at $3.50; long 76 put $2.50 -> $1 credit, 2-wide; long 73 put $1.50 -> $2 credit, 5-wide, max loss $3, break-even 76; long 68 put $0.25 -> $3.25 credit, 10-wide, break-even 74.75, POP "around 68%" [04:02-10:08]. Rough POP estimate: use probability OTM at the break-even strike [08:09]. 25c wing decays fast, leaving 3.50 to decay [13:10].
- Evidence: arithmetic and rule-of-thumb POP. No backtest.
- Transfer: PARTIAL, by mirror image, and relevant to the debit question. The same logic applied to a debit vertical says: a short leg far OTM (cheap) barely reduces cost, so the position behaves like a naked long; a short leg close to the long (narrow spread) cuts cost and cap together. Spread width is therefore the dial between naked-long behaviour and a cheap capped bet.
- Hypothesis H-DV1b: sweep the short strike distance (1, 2, 3, 5 strikes) on the debit vertical and plot PF, max-loss per trade and trend-day capture against distance. Expect an interior optimum; find whether any width beats the naked ATM buy on risk-adjusted terms.
- Screenshot: 04:03 (the three-width comparison).

### 117 — Naked Trading Options: 3 Benefits
- Core idea: He prefers naked options to defined risk because of easier fills, easier profit capture (more delta/vega kept), and many more management options (rolling for a credit). Spreads are harder to fill, close and roll.
- Rules/numbers: Spread is filled only when all legs are accounted for; one illiquid leg blocks the order [04:13-05:13]. Short put 40 delta vs spread 30 delta: about $40 vs $30 profit per $1 move; and less vega capture [10:18-12:19]. Rolling a naked put out for a credit is easy, rolling a breached spread is almost impossible [13:20-15:22].
- Evidence: reasoning and examples, no data.
- Transfer: PARTIAL, and this is the main evidence AGAINST a vertical for us. Leg-ing and fill risk matter: two legs on NSE/BSE means two bid/ask spreads and possibly a partial fill; an intraday system that must enter and exit quickly pays that cost twice. A spread also keeps less delta per rupee.
- Hypothesis H-DV2: model fills on both legs using actual minute bid/ask (or L1 from zt data). Compare the spread's round-trip cost with the naked option's. If the extra short-leg spread cost exceeds the premium saved, the vertical loses before any payoff effect.
- Screenshot: none.

---
## Synthesis: could a debit vertical replace a naked ATM long for a 0-4 DTE buyer?

What the course says (all qualitative, none tested at short DTE):
- A same-expiry debit vertical cuts max loss, moves break-even toward spot, is roughly IV-neutral and raises POP to about 50% (068, 070/071, 073). It removes the home run (068, 069).
- A spread can be bought for less than the long leg's intrinsic value, which makes time passage help rather than hurt (072). Tradeoff: max profit only appears near expiry (069).
- Naked options keep full delta and vega capture, and fill easier (117).

My own inference (not in the transcripts; flagged as such):
- On 0DTE the structure is gamma-dominated, theta is huge on near-ATM options, and the extrinsic is small in rupees, so the absolute theta/vega saved by selling a leg is small, but the percentage of premium is large because ATM premium itself decays toward zero. A vertical mainly changes the shape of the P&L: lower cost per unit of delta, hard cap on trend-day gains.
- Since profit is concentrated in a few trend days, the cap is the cost to measure. A vertical will win more often but earn less on the few big days. The expected effect on PF is unclear and could be negative.
- Two legs doubles execution friction. This is the most likely reason a vertical fails for us.
- Possible partial answer: keep naked ATM buys and use a vertical (or just a farther-OTM short leg) only in higher-IV or post-event conditions where IV crush is the main loss source (H-DV4, H-DV5).

Untested key numbers to check: H-DV1 (vertical vs naked on same signals), H-DV1b (width sweep), H-DV2 (two-leg cost), H-DV3 (debit minus intrinsic as a filter), H-DV4/H-DV5 (IV share of losses; call/put asymmetry), H-DV6 (selling track, front ratio).

Overall quality of this batch: low evidentiary value. No studies, no backtests, no short-DTE content. Its main use is hypotheses and the payoff/break-even formulas.
