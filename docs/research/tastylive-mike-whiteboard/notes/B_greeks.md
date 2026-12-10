# B_greeks — tastylive "Mike And His White Board", videos 039-052
All 14 transcripts read in full. Captions are usable; a few numeric passages are garbled (flagged). Throughout, the examples are US equity/ETF options (SPY, AAPL, 45 DTE, 100-share multiplier), taught from a premium-SELLER's viewpoint. Drawings are simple bell curves, balloons, buckets.

### 039 — Options Delta Explained: What it is & How to Trade it
- Core idea: Delta is the option price change per $1 move in the underlying. It ranges 0 to 1.0 for calls and -1 to 0 for puts. Delta also stands in for directional exposure, for a hedge ratio (1 share = 1 delta) and for rough probability of finishing in the money.
- Numbers: 25 delta and +$1 gives +25 cents; 85 delta gives +85 cents [03:03-04:03]. ATM is about 50 delta, "a 50/50 shot" [09:04]. Delta roughly equals probability ITM, "a few percentage points difference" [10:06-11:07]. 30 delta short call = 70 % probability OTM; 60 delta short call = 40 % OTM, a "low probability trade" [11:07-13:10]. Covered-call hedge example: 200 shares (+200) plus two -30 delta calls gives 140 delta; four -50 delta calls gives 0 [08:04-10:06].
- Evidence: pure definition and teaching. No study.
- Transfer to intraday index-option buyer: PARTIAL. Delta as exposure and as a rough probability is useful. The sizing and hedge-ratio maths do carry. The "sell OTM for high probability" framing is a seller's edge claim and does not help a buyer.
- Hypothesis: for the system's ATM/near-ATM buys, record the entry delta bucket (0.35-0.45, 0.45-0.55, 0.55-0.65 and so on). Check whether PF and win rate differ by bucket. Also check whether delta-at-entry predicts hit rate on a fixed-premium-move target.
- Screenshot: none worth taking.

### 040 — Delta & Directional Assumption Explained
- Core idea: Delta is not constant, because gamma moves it. A position that goes against a short option strengthens its directional stance. A long option that moves in the money gains delta, so gamma works for the buyer. Ratio spreads can flip their directional assumption.
- Numbers: short 30-delta put; as price falls toward ATM, delta rises to about 50 and then 60 [04:01-08:06]. Near expiry a slightly ITM option is "probably closer to 90-95" delta [07:06]. A long call that is ITM reaches delta 90, and "gamma working for me" [10:08]. Put back ratio (sell 1, buy 2) is routed for a credit of "10 cents or 20 cents" [12:09]. At expiry its share equivalent is +100 - 200 = -100 shares [14:10].
- Evidence: assertion and mechanics. He admits the long call is "a low probability trade" because break-even is worse than spot and the move must come in time [10:08-11:09].
- Transfer: PARTIAL. The convexity point is the real content for a buyer: gamma makes winners accelerate. That matches the known concentration of profit in trend days. Ratio-spread talk is not relevant to the buyer.
- Hypothesis: on expiry days, measure the realised delta drift of the held option (entry delta versus delta at peak). Test whether trades that reach delta above about 0.8 intraday are the ones that carry the P&L. If so, a rule such as "add or hold only after delta crosses X" could be tested. This overlaps with the existing exit research, which found exits are not the lever.
- Screenshot: none.

### 041 — Gamma Explained: What is it & How to Trade it
- Core idea: Gamma is the change in delta per $1 move. Gamma is low far from expiry and high near it, so near-expiry options swing wildly. Because he sells premium, he treats gamma as a risk to avoid, and in expiry week he rolls out in time to restore a "45-day" profile.
- Numbers: 45 DTE ATM call at 75 spot: price 2.90, delta 0.50, gamma 0.05; +$1 gives price 3.40, delta 0.55 [01:02-03:02]. A 2-DTE ATM option: price 0.65, delta 0.50, gamma 0.25, which is five times higher; +$1 gives price about 1.15 and delta 0.75; another +$1 gives price 1.90, so the price "pretty much tripled" in a 2-point move [05:04-07:06]. Down 1 point: loses about half the value (garbled caption, 07:06-08:06). Gamma risk grows as expiration nears [11:08]. Roll in expiry week [11:08].
- Evidence: worked arithmetic examples, not data. The "5x gamma at 2 DTE" figure is illustrative.
- Transfer: PARTIAL / YES for understanding. For a 0DTE buyer the same maths means high gamma is the source of the convex payoff and also the reason premium bleeds fast and swings both ways. His advice to avoid gamma is a seller's rule and is the opposite of what a 0-4 DTE buyer wants. The system sits on the other side of this trade.
- Hypothesis: using minute option data, compute realised gamma proxy (delta change per index point) by DTE bucket at entry. Test whether PF and the right-tail share of P&L rise with the gamma proxy at entry, or whether the extra decay erases it. Also check per-trade P&L versus ATR-normalised index move by DTE.
- Screenshot: 08:06-09:07 (45-day versus 2-day delta curve comparison, narrow versus wide bell).

### 042 — Theta Explained: What is it & How to Trade it
- Core idea: Theta is the one-day decay of an option price "all else equal" (price and IV frozen). It is good for sellers and bad for buyers. At the money, theta increases and goes non-linear as expiry nears. Far OTM and ITM theta shrinks as extrinsic value runs out.
- Numbers: example of a 3-cents-a-day theta on a $1 option [11:05-12:05]. Theta is highest at the money [04:01]. 45 DTE versus 5 DTE curves: the 5-day curve is narrow, with more decay concentrated ATM [06:02-08:03]. Selling is favoured in IV spikes [05:01].
- Evidence: teaching, no data.
- Transfer: PARTIAL. The ATM acceleration of theta into expiry is directly relevant to a 0DTE buyer: the cost of holding rises steeply through the day. The "sell premium" conclusion belongs to the separate selling track. The caution "theta jumps around because price and IV also move" [09:03] is accurate.
- Hypothesis: from minute ATM option prices, estimate the intraday decay per minute by time of day on expiry day (and on 1-4 DTE). Test whether entries after a cutoff, such as 13:00, need a larger index move to break even, and whether the realised hit rate adjusts for it.
- Screenshot: 07:03-08:03 (ATM theta rising, OTM theta falling).

### 043 — Options Trading with Theta | Options Trading Concepts
- Core idea: Three points. Theta benefits sellers, buyers can offset theta by spreading (diagonal), and theta is dynamic. He explains why not simply sell weeklies for fast theta: gamma risk and thin premium.
- Numbers: ITM call example: stock 100, 90 call at $12.50 = $10 intrinsic + $2.50 extrinsic [07:14-09:17]. Fix: sell an OTM near-term call for at least $2.50 against it (diagonal) to remove theta [10:18-11:19]. Theta $2.50 on a $50 option implies about $47.50 next day [12:19]. Selling a 7-day option for 30 cents to take naked gamma risk is not worth it [14:21-15:22].
- Evidence: reasoning, no data.
- Transfer: PARTIAL. Buying ITM-ish (high delta) to cut extrinsic cost is a real lever for a buyer; he shows the extrinsic/intrinsic split. His diagonal/spread fix for theta is not directly executable for a one-day scalp, but a buyer could cap extrinsic paid by choosing higher-delta strikes. The "why not sell weeklies" answer (low premium vs. gamma risk) is a useful framing for the selling track.
- Hypothesis: for each entry, compute extrinsic premium as a share of price at entry (ATM versus 1-2 strikes ITM). Check whether ITM entries have a better P&L per rupee of risk, or a better PF, than ATM at equal rupee exposure after spread costs.
- Screenshot: none.

### 044 — Vega Explained: What is it & How to Trade it
- Core idea: Vega is the option price change per 1-point move in implied volatility. It is positive for buyers and negative for sellers, highest ATM and in longer-dated options. Spreads reduce vega. Calendar spreads are a pure volatility play, best entered in low IV.
- Numbers: $1.50 option with vega 0.43, IV 20 to 21 gives $1.93 [00:00-02:01]. Calendar: long leg vega 0.75, short leg 0.30, net 0.45 [05:02]. Vega "usually" higher ATM and longer-dated [03:01-04:01].
- Evidence: worked arithmetic only.
- Transfer: PARTIAL. Buyers are long vega, so an IV crush after a move hurts. For 0-4 DTE index options, vega is small in absolute terms because time is short, and this video explicitly shows vega is higher in longer expiries. The calendar-spread material has no use here.
- Hypothesis: estimate implied vol from the minute option chain (or a proxy such as ATM straddle price divided by spot, scaled). Check whether trade outcomes depend on IV change during the hold (entries made when IV was rising versus falling), controlling for the index move.
- Screenshot: none.

### 045 — Vega's Impact On Longer Dated Options
- Core idea: A 1-point rise in IV moves a long-dated option's price much more than a short-dated one, because more time means more probability spread across strikes. He uses an insurance analogy (Nick plays basketball more hours a day = higher IV; longer contract = more days).
- Numbers: vega of a January option is "double or triple" a May option at the same strike [03:13-05:15]. Longer-dated options have a lower theta per day, though a higher total premium [06:17]. For a poor man's covered call the long leg keeps positive vega [09:21].
- Evidence: analogy plus a suggestion to check any chain yourself. No study.
- Transfer: NO for the system's horizon; the point confirms that short-dated options are less vega-sensitive, so IV is a second-order driver for 0-4 DTE buys versus delta/gamma/theta.
- Hypothesis: none beyond 044.
- Screenshot: none.

### 046 — Trade Relationship: Theta & Vega
- Core idea: For short premium, theta is the benefit and vega is the risk. The theta-to-vega ratio, theta divided by vega times 100, is a quality score. Vega is a risk because IV explodes upward when price falls.
- Numbers: TV ratio = theta / vega x 100 [11:08-13:10]. The 45-DTE window gives the best theta-to-vega ratios [11:08-12:08]. A ratio of 0.20 ("20 %") was the benchmark with the highest P&L per trade; nearer 0.30 (highest IV regimes) gave a higher win rate; below benchmark can give negative P&L [13:10-14:11]. Theta is quoted in dollars per contract (a $3 option = $300; theta -5 means 5 cents) [03:03]. Adding time lowers theta and raises vega [08:07-09:07]. A higher IV raises theta more than vega, e.g. vega +10 % while theta doubles [11:08-12:08].
- Evidence: he cites internal tastylive "market measures" research but shows no data or sample sizes in this video. It is asserted, not verifiable here.
- Transfer: PARTIAL, and only to the PAPER selling track. The TV ratio threshold of 0.20 comes from 45-DTE US equity options; no reason to believe the number carries to 0-4 DTE index options (theta/vega ratios there are structurally different because theta is huge relative to vega).
- Hypothesis (selling track): compute theta/vega x 100 from the minute option data for ATM straddles by DTE. Check whether the realised P&L of short straddles is monotonic in this ratio across DTE buckets. For the buyer, the inverse: buy when theta/vega is lowest.
- Screenshot: none.

### 047 — Trade Relationship: Delta & Vega
- Core idea: Delta and vega are both highest ATM. For ITM options delta keeps rising but vega falls. For puts, delta and vega act together: long put = short delta + long vega, so a price fall that lifts IV doubles up the gains (and the reverse on losses). Short put = long delta + short vega, so a rebound plus IV contraction helps.
- Numbers: one standard deviation OTM option has about 16 % probability ITM and about 16 delta [02:13-03:15]. A 50 vega option would be "extremely high"; AAPL at 45 DTE is typically 10-20, "around 15" [09:18]. Highest vega exposure: short ATM put and especially a short straddle [08:18-09:18]. Price down about 10 % usually means vol up [11:22].
- Evidence: standard price/vol negative correlation, asserted without a figure.
- Transfer: PARTIAL / YES conceptually. For a put buyer on an index sell-off, vega and delta add (a vol spike supports the premium), while a call buyer on a rally faces vol that tends to compress, so calls are penalised relative to the pure delta. This asymmetry is a plausible, checkable effect on a NIFTY/SENSEX buyer (spot down, India VIX up).
- Hypothesis: split historical trades by side. For puts versus calls, compare realised option P&L to a delta-only expectation (delta x index move). Test whether puts systematically outperform the delta-only model and calls underperform, using ATM IV from minute option data. If so, size or threshold the signal differently by side. Check with India VIX changes during the hold.
- Screenshot: 10:20-12:23 (put synergy: long put, short delta and long vega).

### 048 — Portfolio Management: Short Delta & Short Vega Explained
- Core idea: A seller of premium is short vega and gets hurt by IV spikes, which come with falling markets. So carry some short delta alongside short vega: the directional gains offset the vega losses on a sell-off, and on rallies vol compression pays.
- Numbers: "2 to 1 vega to delta ratio": take vega exposure, divide by 2, and hold that much short delta [13:19]. It came from a market-measure study of SPX versus VIX (no figures shown). The ratio drifts as the market moves and needs re-adjusting [13:19-14:20]. Rule of thumb: debit = long vega, credit = short vega [05:13].
- Evidence: cites an internal study, shows no data. Assertion for our purposes.
- Transfer: PARTIAL (selling track only). It is a hedging recipe for a multi-position premium book. For short straddles on NIFTY/SENSEX the natural hedge would be a small short-delta or long-put overlay; not testable as stated without a book.
- Hypothesis (paper selling track): for short straddles on expiry days, test an overlay of a far OTM put (or short-delta tilt) sized by the 2:1 ratio. Compare the drawdown on the worst 10 % of days with and without. Only the left tail matters here.
- Screenshot: none.

### 049 — Managing Trade Delta Using SPY Explained
- Core idea: Beta-weight everything to SPY and hedge the net delta with liquid SPY options or a spread. Two examples: a +150 beta-weighted delta book sells a -30 delta OTM call spread to get to 120, and a -50 delta short-premium book in low IV adds a +50 delta poor man's covered call to get to zero while adding long vega.
- Numbers: 150 delta less 30 = 120; a loss of 150 per SPY point becomes 120 [05:06-07:07]. -50 + 50 = 0 [08:07-09:07]. SPY is "penny wide" and cheap at small account sizes compared with SPX (10x notional) [01:01, 10:09].
- Evidence: worked examples only.
- Transfer: PARTIAL. The general idea of netting exposure across positions is relevant when the system holds several concurrent NIFTY/SENSEX positions (crowding was found in earlier research). The liquid hedge instrument concept maps to NIFTY futures, not SPY options.
- Hypothesis: when several positions are open at once (NIFTY and SENSEX are highly correlated), compute net index delta. Test whether trades opened when same-direction net delta already exceeds a cap have worse PF; this is a direct check of correlated stacking.
- Screenshot: none.

### 050 — Stock Correlation Explained
- Core idea: Correlation (-1 to +1, computed on a one-month window in their platform) says whether two underlyings move on the same side of their means. Trade non-correlated underlyings so multiple positions are truly diversified.
- Numbers: strong positive about 0.97-0.98 [04:01]; SPY versus TLT strongly negative; gold versus Twitter about 0.02 [06:01-07:02]. One-month window versus one year: longer persistence is more reliable [05:01-06:01].
- Evidence: platform screenshots as illustration; no study.
- Transfer: PARTIAL. Three naked puts on correlated names are one bet, and the same is true of NIFTY plus SENSEX positions on the same signal; the system runs both and shares exposure. Correlation measured over a short window is not stable.
- Hypothesis: on days when both NIFTY and SENSEX are traded, measure the correlation of per-trade P&L between the two indices (expected near 1). Check whether the second trade adds diversification or only adds variance, since sizing is already above Kelly.
- Screenshot: none.

### 051 — Beta Explained: What is it & How to Trade it
- Core idea: Beta is the size of the move expected in a stock for a 1 % move in the benchmark; it is only reliable if correlation is strong. Beta-weighting converts every position's delta into SPY-equivalent delta, so a bullish VIX call spread shows negative beta-weighted delta.
- Numbers: AAPL put spread delta 30 becomes beta-weighted delta 14 [03:03]. Beta usually measured over a 5-year window [01:01]. A beta of 2.0 may realise as 1.5 if correlation is weak [05:05].
- Evidence: platform example; no study.
- Transfer: PARTIAL. Useful only as the idea of expressing all positions in one index-delta unit. NIFTY and SENSEX are nearly one-for-one, so beta is about 1 and the concept adds little beyond summing deltas.
- Hypothesis: see 049 (net index delta cap).
- Screenshot: none.

### 052 — Four Factors for Measuring Risk: Delta, Gamma, Theta, Vega
- Core idea: Each Greek has one word: delta = direction, gamma = acceleration, theta = time, vega = volatility. He concludes that delta is the Greek that matters most because it ties to P&L expectations, probability and hedging.
- Numbers: $1.50 call, delta 0.5, +$1 = $2.00 [04:00]. Delta 65 plus gamma 0.05 gives delta 70 after +$1 [07:03-08:03]. "Gamma increases at expiration": about 0.05 at 5-6 days versus 15-20 (in his units) near expiry [09:04]. Gamma helps buyers and hurts sellers, so sellers roll out in time [09:04-10:03]. Theta example: $2.00 to $1.95, theta 0.05; ATM theta rises into expiry while OTM theta shrinks [10:04-12:08]. Vega is cumulative across positions [12:08-14:11]. Sold 100 shares hedged by a 30-delta covered call gives 70 [06:03-07:03].
- Evidence: recap and a research-team poll (no data).
- Transfer: PARTIAL. For a buyer the stack is: delta is the bet, gamma is the convex bonus, theta is the rent, vega is secondary at short DTE. The conclusion that delta dominates matches the buyer's reality, since the system's edge is directional timing.
- Hypothesis: attribute each historical trade's P&L into delta (index move x entry delta), gamma, theta and vega pieces on the minute option data. Check which dominates in winners versus losers and on trend days versus others. This tells whether the right tail is gamma-driven (trend days) and whether theta is the main cost on losers.
- Screenshot: 13:09-14:11 (the delta-wins reveal) is not informative; none needed.

## Cross-video notes
- All of this is the seller's frame at 45 DTE on US equities, taught as beginner Greeks. No backtests are shown in the batch; the two "studies" (TV ratio 0.20 in 046, 2:1 vega:delta in 048) are cited from other segments without data.
- For the buyer the useful content is: gamma and delta convexity (040, 041, 052), the theta cliff at the money into expiry (042, 052), put/vega synergy asymmetry (047), correlation of concurrent positions (050, 051).
- Garbled caption passages: 041 at 07:06-08:06 (down-move numbers); 046 at 14:11 (ratio digits read as "2" and ".20").
