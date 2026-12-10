# Batch E_structures_management (14 videos: 094-096, 102-107, 109-113)
All 14 transcripts read in full; none garbled (auto-caption noise only, e.g. "Dough"=tastytrade platform, "dorradermike"=Twitter handle). Video 108 is not in my batch.
General caveat for the whole batch: every example is a US single-stock/ETF option (stock at 50-200, 30-45 DTE, $1 or $5 wide wings, 100-share lots, IRA/commission talk). Nothing is about 0-4 DTE index options. The one rule that is pure arithmetic (credit > call-spread width => no upside loss) is universal; the percentage targets and the 2x-credit stop are asserted from tastytrade "market measures" that are never shown.

### 094 — What is a Broken Wing Butterfly?
- Core idea: A broken wing butterfly (BWB, "skip strike butterfly") is a normal long butterfly where the far wing is pushed further out so the short-spread side is wider than the long-spread side. That makes the trade a net CREDIT instead of a small debit, flips it from a low-chance bearish trade (profit only near the short strikes) to a neutral-to-bullish high-chance one, and creates a larger loss on the far side.
- Rules/numbers: Example buy put at $1.60, sell 2 puts at $1 each, buy far put at $0.50 = debit $0.10 [04:06-05:06]. Break the wing: far put costs $0.10 so net credit $0.30 [05:06-06:06]. Long spread 5 wide, short spread "eight or nine" wide [05:06]. Max loss in example: long 5-wide spread worth $5, short 8-wide worth -$8, net -$3 [08:06]. Normal fly max loss = the $0.10 debit. Max profit still at the short strike. Same on calls: break the upper wing.
- Evidence: pure arithmetic with illustrative prices. No backtest. Claims "higher probability of profit" (POP) from the platform display only.
- Transfer to intraday buyer: NO as a buyer trade (it is a credit structure). PARTIAL as insight: a credit-routed BWB on expiry day is a defined-risk way to be short premium with no loss on one side.
- Hypothesis: on expiry-day NIFTY/SENSEX minute data, compare (a) regular call butterfly vs (b) call BWB routed for a credit (e.g. long ATM+0, short 2x at ATM+X, long far wing at ATM+X+2X-ish) entered 09:20-10:30, held to 15:15; check win rate, mean, worst-day loss vs the existing short-straddle paper book. Requires bid/ask not mid.
- Screenshot: [05:06]-[06:06] (the debit-to-credit slide with the numbers).

### 095 — How to Close a Broken Wing Butterfly
- Core idea: BWB is "a defined-risk ratio spread". Three ways to win closing for a debit: price stays above/away, theta decay (net positive theta since short side is larger), or IV drop. Fourth, unusual way: close for a CREDIT if price drifts down to the short strikes near expiry, because the long near-money put then holds intrinsic value while the two shorts and far wing die. Rare, needs both spot location and time near expiry.
- Rules/numbers: High-IV entry makes routing for a credit easier; low IV forces the far wing further out [03:00]. Example 100/95 puts, price 96: long 100 put worth at least $4 while shorts worthless [08:04-09:04]. Tesla real example: routed at about $1.23, could buy back at 60 for 50% profit [10:05]. Wants stock to stay above or drift to the short strikes; does not actively manage.
- Evidence: assertion plus one live trade anecdote. No study.
- Transfer: PARTIAL for the selling track only. The "pin to short strike at expiry" payoff matches a 0DTE call/put BWB centred on a well-supported OI wall, but the same profit zone is exactly what a buyer loses in. NO for the buyer.
- Hypothesis: for the paper BWB: test whether the maximum-profit region (spot within about 0.1-0.2 ATR of the short strike at 15:15) occurs more often on expiry days that fail to trend; use the OI-wall strike as short strike and compare with ATM-centred. Note memory says OI-wall inputs do not forecast expiry move (A-382), so expect no edge from wall selection.
- Screenshot: none needed (payoff diagrams only). If wanted [08:04].

### 096 — Broken Wing Butterfly Tutorial (trade checklist)
- Core idea: Checklist: route BWB for a credit (credit removes risk on the opposite side), enter in high IV, manage at 50% of MAX profit. Break-even is not short strike minus credit; it is short strike minus long-spread width minus credit, because the long option's intrinsic value offsets the loss.
- Rules/numbers: Break-even: short strike, minus long-spread width (5 points), minus credit (20 cents) [10:08-11:08]. Close at 50% of max profit, where max profit = credit + width of the long spread (not just credit) [12:10]. In high IV can sell a spread 7-8 wide against a 5-wide long; in low IV may need 10-12 wide [12:10]. Defence: close everything else and keep the short put, rolling it for duration [14:11]. Three profit zones: up, flat (theta), drift to short strike [05:01-06:01]. "Defined-risk front ratio spread" with ~10-20 cents credit instead of 30-40 [13:11].
- Evidence: arithmetic and platform probability display. No test.
- Transfer: PARTIAL (paper selling only). Credit/width math carries; 50%-of-max target does not carry blindly to 0DTE where gamma and theta change within hours.
- Hypothesis: on expiry-day minute data, check the P&L of a paper BWB taken off at 25/50/75% of max versus held to 15:15; report fraction of days each target is reached and the intraday drawdown before reaching it.
- Screenshot: [10:08] (break-even build).

### 102 — What is a Jade Lizard?
- Core idea: Jade lizard = short OTM put + short OTM call spread, sold so the TOTAL credit exceeds the call-spread width, which removes all risk on the upside (worst case there is a small profit, about commission-level). Remaining risk is only the naked put downside. Neutral-to-bullish; exploits put-over-call volatility skew (cheap long call wing).
- Rules/numbers: ~70% of credit from put, ~30% from call spread; total credit must be greater than call-spread width [02:00-03:02]. Example stock 90, sell 80 put for 0.71, call spread for 0.32, credit 1.03 on $1-wide spread, 3 cents left over [03:02-04:02]. Break-even 78.97. Use for underlyings under about $75 [08:04]. Works as earnings pre-play because of wide break-even [08:04].
- Evidence: arithmetic only; skew claim is asserted (shown with SPY numbers in 103).
- Transfer: PARTIAL for paper selling. On NIFTY/SENSEX the same skew exists (puts richer), so a defined-upside 0DTE structure is feasible, but the "price under $75" rule is a US per-share price rule with no analogue for an index; the equivalent constraint is credit vs wing width in points.
- Hypothesis: on expiry days, short ATM-X put plus short call spread (width W points) with credit > W: simulate from minute option bid/ask; test the 70/30 credit split versus 50/50 and the loss on days the downside trends (these are the buyer's best days, so the structure is a natural anti-correlated hedge to the buying book).
- Screenshot: [03:02] (numbers slide).

### 103 — Jade Lizard Tutorial (entry checklist)
- Core idea: Same structure, as a checklist: high IV, underlying at or below 75, collect about a dollar (just over the width), 70/30 credit split, close at 50% of max, risk is only to the downside. High IV matters not for bigger credit but because strikes can be placed further from spot while still collecting the same $1.
- Rules/numbers: SPY skew check: puts 2.80 vs calls 0.80 for 5-point-away options [01:15-02:16]. Collect just about a dollar, usually above [02:16]. Credit proportional to width: $1 wide => collect $1+, $2 wide => $2+ [04:17]. Example credit 1.05 as 75c put and 30c call [12:17-13:17]. Close at 50%: collect 1.05, buy back about 52 cents [10:17-11:17]. Break-even = put strike minus credit (50 strike, 1.50 credit, 48.50) [08:17-09:17]. Loss is capped at stock going to zero but still large [07:17]. Defensive tactics point to video 104.
- Evidence: assertion; current SPY skew quoted for one day.
- Transfer: PARTIAL (paper selling). The width-vs-credit rule is mechanical and transfers; the 50% close and price-under-75 rules do not.
- Hypothesis: per expiry day, compute the max call-spread width W for which 0.7*C_put + 0.3*C_callspread >= W using bid prices at 09:30; report distribution of W in points and how far OTM the put sits; check if that is ever wide enough to beat the day's median move.
- Screenshot: [03:16] or [12:17] (credit split numbers).

### 104 — How to Make Jade Lizard Adjustments
- Core idea: Three scenarios on a 45-DTE jade lizard: stock falls (roll short call spread's short strike down for credit, accepting upside risk comes back), stock rises (roll the put up or up-and-out for credit, break-even improves), nothing happens (redeploy if IV rose, wider strikes for same credit). Pattern: roll the untested side; never roll for a debit; the long option may stay in place.
- Rules/numbers: Stock 75, put 70 sold for 0.70, spread 77/78 for 0.33, credit 1.03, break-even 68.97 [01:01-02:03]. Roll short call from 77 down to 73 for 0.50 credit: max profit 1.53, break-even 68.47, but spread is now 5 wide so risk about -3.50 if stock rallies past 80 [05:08-06:08]. Roll put 70 to 73 for 0.30 with 10 days left: max profit 1.33 [07:09-08:10]. Redeploy rule: if IV up with 5 days left, move put to 68 and spread to 79/80 for about the same credit [11:11-12:13]. "Roll for even money or credit, never debit" [13:14].
- Evidence: worked examples only; no data on whether adjustments help.
- Transfer: NO for the buyer. For 0DTE paper selling the adjustment menu is mostly unavailable (no time to roll out; credit rolls are tiny); the one transferable idea is that adjustments that raise credit by narrowing the tested spread re-expose the side you hedged.
- Hypothesis: none directly. If testing the paper short book, compare "no adjustment" vs "roll untested side closer when spot moves 0.5 ATR" on expiry-day minute data; expect adjustments to add risk (consistent with exit research being non-lever).
- Screenshot: none.

### 105 — What Is a Big Lizard?
- Core idea: Big lizard = short ATM straddle (same strike put and call) plus a long OTM call, which turns the short call into a call spread. Like jade lizard, if total credit > call-spread width there is no upside risk; the big credit pushes the downside break-even far lower. Best in high-priced underlyings where an ATM straddle brings a large credit; its ATM options keep extrinsic value so profit comes late.
- Rules/numbers: Build the straddle first, then buy a call such that net credit still exceeds width [02:16-04:17]. Example 70 straddle for 5.95, buy 75 call for 0.80, net 5.15 > 5 width, profit 0.15 if above 75 [04:17-06:19]. Use above $75 underlying, jade lizard below $75 [06:19]. Larger buying-power reduction so for medium/large accounts [06:19-07:20]. Manage earlier, maybe 25 or 30% versus jade lizard's 50% [10:21].
- Evidence: arithmetic; the "hold value longest" claim is textbook (ATM extrinsic).
- Transfer: PARTIAL, the most interesting structure for 0DTE selling. On expiry day an ATM straddle on NIFTY/SENSEX can bring a credit large relative to a cheap OTM call; if credit > distance to wing, upside loss is zero. But the naked ATM put is a large undefined downside (margin heavy; stocks cannot go below zero is irrelevant for index risk), and at 0DTE ATM theta/gamma are extreme.
- Hypothesis: expiry day, 09:30 sell ATM straddle, buy call at ATM+W where W = largest strike gap with credit - call cost > W. Measure distribution of W and credit; P&L at 15:15 over our expiry sample; worst-day loss (down-trend expiry days) versus plain short straddle. Prediction: the downside tail is the same as a short straddle, so the structure only removes the up-tail.
- Screenshot: [04:17]-[05:18] (numbers build).

### 106 — Big Lizard Tutorial (checklist)
- Core idea: Same big lizard, with rules: sell the ATM straddle first, then find the farthest call wing at which net credit still exceeds width; high IV helps because ATM options inflate most, widening break-even; manage between 25% and 50% of max, not always 50%.
- Rules/numbers: Example straddle credit $9.20, go "nine points" away, call costs 10 cents, net 9.10 > 9 width => profit 0.10 above the wing [03:02-04:02]. Break-even = strike minus total credit [09:05-10:05]. Medium IV 9.10 vs high IV 12 credit => break-even moves left [10:05]. Close at 25-50% of max: collect 12, close at 8, profit 4 (about a third) [11:06-12:07]. Underlyings above 75 [12:07]. Theta accelerates for ATM near expiry; weekly options hold value around ATM, tapering quickly outward [06:02-07:03]. Normal put-richer skew makes the OTM call wing nearly free [01:00-02:01].
- Evidence: assertion; only illustrative numbers. The 25-50% target is described as preference, not a study.
- Transfer: PARTIAL, same as 105. One extra relevant point: he says weekly ATM options hold extrinsic value longest and theta ramps near expiry, which is the buyer's headwind on 0DTE ATM purchases.
- Hypothesis: check that for our ATM 0DTE buys, premium decay per minute accelerates after ~13:30 versus OTM+1 strikes; compare buyer outcomes for ATM versus 1-strike-OTM entries after 13:00 using the same signals. (Also check wing cost: on expiry day call wing is often 1-3 points.)
- Screenshot: none (numbers in text).

### 107 — Jade Lizard vs. Big Lizard
- Core idea: Side-by-side. Both neutral-to-bullish, both zero upside risk if total credit exceeds call-spread width; jade for low-priced underlyings (OTM strikes, 70/30 credit split), big for higher-priced (ATM straddle first). Both keep theoretically undefined downside risk.
- Rules/numbers: 45 DTE chosen because his stated internal studies it gives highest P&L per day [04:11] (claimed study, not shown). Jade example numbers repeated (1.03 credit, 68.97). Big lizard example: stock 200, straddle credit 8.70, buy 208 call for 0.60 => net 8.10 > 8 width [12:19-14:21]. Max loss = break-even in both cases.
- Evidence: cites internal tastytrade studies for 45 DTE (not shown); rest arithmetic.
- Transfer: PARTIAL (paper selling), same caveats. The 45-DTE "most P&L per day" claim does not transfer to 0-4 DTE where gamma dominates.
- Hypothesis: same as 105/102; additionally compare jade-style (OTM short strikes) versus big-style (ATM) on expiry days for P&L/margin.
- Screenshot: [12:19] (big lizard numbers slide).

### 109 — Checklist for Managing a Trade
- Core idea: Manage by (1) ignoring marked losses on options that are still OTM (they can still expire worthless and keep full credit), (2) remaining extrinsic value (more extrinsic, less need to manage), (3) roll vs close, which differs by risk type. Defined-risk trades rarely roll for credit; undefined trades can always be rolled for a credit.
- Rules/numbers: 90 put sold for $2, stock 100: if it trades at $3 from IV rise, do nothing as long as OTM [01:01-03:02]. In-the-money 55 put at 6.50 with 5 intrinsic = 1.50 extrinsic with 30 DTE: hold; at 5.25 with 5 DTE = 0.25 extrinsic: roll or close [05:02-06:04]. Defined-risk: roll only for even money or small credit, never a debit; on the dance floor (price at short strike) is the one case where a credit roll is likely [09:05-10:08, 11:08]. Close at 2x credit received: sold put for $1 => close when it is worth $3, net loss $2 [11:08-12:09]; claimed from a "market measures" study [12:09, 14:10].
- Evidence: cites a tastytrade study ("market measure") for 2x credit received being optimal; no numbers shown.
- Transfer: PARTIAL for the selling track (a 0DTE short ATM option stopped at 3x entry premium is a mechanical, testable rule); NO for the buyer except the idea that position sizing should depend on account size. Also "marked loss on OTM is fine" is a seller's logic; buyer's premium loss on OTM is real.
- Hypothesis: on paper short straddles/strangles (expiry day): stop when the short leg's price reaches 3x entry credit (net loss 2x credit) versus no stop versus stop at 1.5x; minute data. Also note that this rule is a stop on the short leg, so for 0DTE gap risk the fill price will exceed the stop.
- Screenshot: none.

### 110 — Losing Trades: 3 Considerations
- Core idea: Before rolling or closing a loser: has your directional assumption changed (a steady grind against you for 30 days is a reason to leave), is the roll credit big enough to be worth the capital, and could the capital earn more in an uncorrelated name. Do not hold a grudge against one stock.
- Rules/numbers: Sold 95 put, stock at 85, 7 DTE, loss $900 (intrinsic $1,000 minus credit about $90); roll 30 days further for 20 cents credit => loss goes from $900 to $880 [05:12-09:14]. Deep ITM option behaves like stock; credit is nearly all extrinsic [09:14-10:15]. Redeploy into uncorrelated underlying (e.g. energy) rather than chasing in the same name [10:15-12:16]. Reassess assumptions frequently [13:16].
- Evidence: worked example and philosophy; no data.
- Transfer: PARTIAL as behavioural principle for the buyer system: do not re-enter the same side/underlying to "get back" a loss; check whether the re-entry has independent edge. For 0DTE it maps to avoiding revenge re-entries after a stop.
- Hypothesis: from the trade ledger, compare outcome of the Nth same-direction same-underlying entry after a stop-out within 30 min versus a fresh signal elsewhere (NIFTY vs SENSEX). Memory notes whipsaw re-entry was profitable (A-790), so this may contradict; check before using.
- Screenshot: none.

### 111 — How to Close an Options Trade
- Core idea: Closing rules by risk type. Undefined risk: first choice is roll for a credit; if loss exceeds a threshold or assumption changes close at 2x credit received as net loss; because of that the raw stop is at 3x the credit. Defined risk: depends on width; narrow spreads (3 wide, 1 credit) usually let ride to expiry; wide spreads (10 wide, 1.50 credit) behave like naked puts and should use the 2x-credit close.
- Rules/numbers: Strangle sold for $2; put now $6 => net loss $4 = 2x credit; GTC stop must be placed at $6 (3x credit) for a 2x net loss [06:06-07:06]. Put spread 3 wide for $1 credit (1/3 width) has probability of success of roughly 65-70% [08:06]; max loss $200 is tolerable on $10-20K account [08:06-09:08]. Spread 10 wide for $1.50: max loss $850 about 10% of $10,000 account, so close at 2x credit received [11:09-13:10]. The cheaper the far long option, the more the short leg behaves like a naked option [12:10]. Smaller accounts close and redeploy; large accounts (a million dollars) can roll indefinitely [14:11].
- Evidence: cites the internal 2x-credit analysis; not shown. The 65-70% POP follows from the 1/3-of-width credit rule (an options-implied probability, not an outcome).
- Transfer: PARTIAL. The concept that the stop must be a function of account size and max loss per position (about 10% of account on one trade is too much) is a direct sizing lesson and agrees with our finding that current size is far above Kelly. The roll-for-credit logic does not exist for 0DTE.
- Hypothesis: from our trade log, compute per-trade loss as % of day-start equity and check that worst trades exceed 10%; test a hard cap of 2-5% equity per position as a size change versus current exits.
- Screenshot: none.

### 112 — How to Manage Winners
- Core idea: Closing winners early at about 50% of max profit: (a) it takes risk off the table (after a 50% gain the remaining reward is half while the full loss is still at risk, so the trade becomes risk 1.5 to make 0.5), (b) locks in unrealised gain, (c) improves probability of profit by avoiding gamma risk near expiry, (d) raises win rate and (e) frees capital to place about twice as many trades in the same time.
- Rules/numbers: Example 2-wide put spread for $1 at the money (risk 1 to make 1): at 50% profit the new max profit is 0.50 and max loss 1.50 [01:01-03:02]. 50% target is general but straddles can be closed lower, e.g. 25% (straddle) vs 50% (strangle) [08:08, 10:10]. Pace rule: if you expect 20% in 4 days but reach 20% in 2 days, take it off [10:10-11:09]. Cites study "optimal management" (a Market Measure): a 70% theoretical POP trade managed at 50% shows higher win rate [06:05].
- Evidence: cites tastytrade studies by name, none shown. The "risk to make" arithmetic is rigorous; the more-occurrences claim ignores the same-day-redeploy cost.
- Transfer: PARTIAL. The conditional-risk logic (reward left vs risk still on) is general: for a long option that has already moved +X, the remaining expected gain vs risk of giving it back is what a trailing rule models, but our memory says exits are heavily researched and not the lever. The pace-vs-expectation rule ("ahead of the curve") is novel for us.
- Hypothesis: compute for each trade an expected-pace curve (median profit by minutes-since-entry conditional on winners) and test exit when actual profit exceeds the curve by k sigma at minute t; compare with current exit on bar-day set. Prior: low odds given earlier exit research (A-761..A-768).
- Screenshot: [02:02]-[03:02] (risk-one-to-make-one slide).

### 113 — How to Hedge Your Positions
- Core idea: Hedging reduces directional exposure: covered call, hedge with an opposite position in a correlated underlying (e.g. long Apple hedged with short call spread in QQQ or SPY, or small short-stock position), or delta-hedge using option deltas. Hedges are dynamic since option delta moves with price.
- Rules/numbers: 100 shares at 50, short 55 call for $1.50 [03:02]. Under-hedge: 100 shares with a 30-delta short call = 70 deltas; perfect hedge: 200 shares with four 50-delta calls = about 0; over-hedge: 100 shares and three 50-delta calls = net -50 [07:05-09:08]. Each short call must be matched by 100 shares, otherwise it is naked [10:09]. When stock falls the call delta shrinks (30 to 15) so exposure rises to 85 [11:11]. Can hedge with a short position in a correlated name, e.g. 15-20 shares of SPY short [05:04-06:04]; a bullish position in a negatively correlated name is also a hedge [11:11-12:12].
- Evidence: textbook arithmetic; no study.
- Transfer: PARTIAL, the one with the clearest portfolio-level use. NIFTY and SENSEX are almost the same underlying (very high correlation), so simultaneous long calls on both are one position, not two; aggregate delta (or index-point exposure) should be capped across both. Covered-call-style hedging is not applicable to a buyer, but a call debit hedged by a put on the other index is.
- Hypothesis: from trade log, compute daily P&L and net delta-notional when the system holds NIFTY and SENSEX positions concurrently in the same direction; check whether the loss days are concentrated where concurrent same-side exposure is highest and whether capping net delta-notional to one index's worth reduces variance more than expectancy. Also check if a standing small opposite position (long ATM put hedge on a call-heavy day) reduces drawdown cost-effectively; likely poor given theta.
- Screenshot: none.

## Batch summary (my reading, not stated by him)
- Structures (094-107): all "no risk on one side" structures rest on one identity: total credit greater than the spread width. This is a selling-track tool. On expiry-day NIFTY/SENSEX the call wing is almost free (skew), so big-lizard / jade-lizard style books can remove the upside tail; the downside tail stays large (short ATM or OTM put). The profitability of such books on trend days is the same trend-day problem in reverse; they would lose on exactly the days our buying book earns, i.e. a natural offset.
- Management (109-112): rules are specific to premium sellers with high win rate/small account: close at 50% (25% for ATM structures), stop at 2x credit net loss (raw price 3x credit), do not roll for a debit, hold OTM marked losses. For our buyer: the sizing logic in 111 (cap loss at about 10% of account on one position as too much) supports smaller size.
- Evidence quality: no backtest is shown in any of the 14 videos; "market measure/study" is only named (45-DTE best P&L/day; 2x credit stop; 50% management raises win rate; "optimal management" pace study).
