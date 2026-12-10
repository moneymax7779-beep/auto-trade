# Batch A_volatility (011, 012, 021, 029-038). All 13 transcripts read in full; all are clean enough, no garbled/missing ones.
General caveat: this whole batch is teaching-level material from a premium-SELLING shop (US equity options, 30-60 DTE, ETF/stock examples). None of it is a backtest of intraday index option buying. Whiteboards are simple bell curves/tables; screenshots rarely needed.

### 011 — Which is More Profitable? Buying vs Selling Options
- Core idea: Sellers "win 2 of 3 ways" (stay flat, move favourably, or move a little against you), buyers only 1 (move past strike +/- premium). So the shop prefers selling premium, ideally OTM/ATM with POP above 50%, and sells when IV is high expecting contraction; buys (calendars/diagonals) only when IV is low.
- Rules/numbers: OTM option example 80% POP seller / 20% buyer [09:09]; ATM is not 50/50 because credit moves seller break-even in favour, buyer's against [10:09]; deep ITM ~50/50 (behaves like stock) [10:09]; target POP "above 50%" [11:10]; "IV mean-reverts" so sell high IV [06:06]; buy calendars/diagonals in low IV [07:07].
- Evidence: pure assertion/illustration. The "2 of 3 ways" framing ignores payoff asymmetry (small win vs large tail loss). The 80/20 figures are a hypothetical example, not data.
- Transfer: NO as an argument for buying; it argues against our core mode. It is however a clean statement of what our buyer faces: break-even is premium away from spot, POP for a near-ATM buyer is well below 50%, so a buyer needs payoff skew (few big winners) - which matches our "profit concentrated on trend days" fact. PARTIAL for the selling track (idea of selling when IV is rich).
- Hypothesis: on minute data, estimate for each entry the premium paid as a fraction of expected remaining-day straddle move; check whether entries with low premium/expected-move ratio (cheap relative to realised move) have higher PF than those with high ratio.
- Screenshot: not needed.

### 012 — Option Direction Explained (long/short vs bull/bear)
- Core idea: long/short is position, bull/bear is exposure. Long put = bearish, short put = bullish-to-neutral, short call = neutral-to-bearish, short strangle = neutral, long call + short put = synthetic long.
- Rules/numbers: strangle example stock 100, short 120 call / 80 put gives a neutral range [08:05]; synthetic long = long call + short put [09:05].
- Evidence: vocabulary lesson, no data.
- Transfer: NO (nothing new for a buyer). Minor: our system's calls/puts map cleanly to direction; selling track's short straddle is the neutral book.
- Hypothesis: none.
- Screenshot: not needed.

### 021 — Volume & Open Interest Explained
- Core idea: Open interest = contracts outstanding (can rise, fall or stay flat); volume = contracts traded that day (only rises). Worked five-step example shows how a trade can add, remove or leave OI unchanged depending on buy/sell to open vs close. Use them as liquidity filters.
- Rules/numbers: want OI or volume above 1,000 contracts at the strike [08:04-09:05]; stock volume over 1 million shares/day (not applicable to cash-settled indices) [09:05, 10:06]; examples: volume 5 -> OI +5; sell 2 puts -> OI +2; buy-to-close 1 -> OI -1, volume +1; buy-to-open vs sell-to-close -> OI flat, volume +1 [04:03-08:04]; most action around ATM strikes [11:06].
- Evidence: definitional; the 1,000 threshold is a rule of thumb, no study.
- Transfer: PARTIAL. The OI mechanics are exactly what our OI-change signal must handle: an OI change is ambiguous about who opened/closed and direction (his own point that you never know who is opening vs closing [06:03]), and a same-size trade can leave OI flat. Thresholds of 1,000 are irrelevant for NIFTY/SENSEX ATM weeklies (far larger), but SENSEX far strikes may be thin.
- Hypothesis: on minute data compare OI-change signals when volume in the minute is high but net OI change near zero (churn/closing) vs OI rising with volume; test whether the "OI up AND volume up" subset outperforms "volume up, OI flat/down" for subsequent 15-min underlying move. Also a per-strike volume floor filter for SENSEX entries.
- Screenshot: not needed (tally boxes only).

### 029 — Best Time to Trade: Implied Volatility (historical vs implied)
- Core idea: Over the long run IV overstates realised (historical) vol, giving sellers a small edge; the gap is bigger when IV is higher. IV is a result of option prices (buying pressure), not a model input. Trade small and often so the minority of times IV understates do not wipe you out.
- Rules/numbers: "since 1990, IV overstated historical volatility by 83%" - he then uses 83% as "83% of the time" (he conflates the two, [01:00-02:01] and [06:04], [11:04]) so the statistic is stated inconsistently; higher IV -> larger IV-minus-HV gap [06:04]; low-IV environments have more/larger up moves than down moves, high-IV environments more/larger down moves [08:04-09:04]; "trade small and often" [06:04, 10:04]; he warns past does not guarantee the future [10:04].
- Evidence: cites internal tastylive research (referred to, not shown), ~20-30 years of US equity/index data. No numbers beyond the 83%. Unverifiable here, and ambiguously stated.
- Transfer: PARTIAL. The variance risk premium is real in indices generally, but it hurts buyers: on average a buyer pays more than realised move justifies. For a buyer the actionable idea is the inverse: edge exists only when IV is cheap vs expected realised move. For 0DTE index options, intraday IV vs realised is not covered here at all. The "trade small and often" point supports our sizing conclusion (we are far above Kelly).
- Hypothesis: for each entry, compute implied one-day/remaining-day move from ATM straddle at entry vs realised underlying range to close; test whether buyer PF is higher when straddle-implied/realised ratio (using trailing realised vol as proxy) is low. Also: does buyer PF differ between "quiet prior day" and "wide prior day" - note this is consistent with our known finding that money comes after quiet days (<0.8 % prev range).
- Screenshot: not needed.

### 030 — How Option Prices Affect IV & Standard Deviation
- Core idea: IV is solved from option price (supply/demand), then read as an annualised one-std-dev move; higher IV pushes the 1-SD strikes further out for the same probability, so sellers can collect the same premium farther away in high IV. IV rank gives context.
- Rules/numbers: IV = annual 1-SD move with 68.2% probability [04:03]; stock 100 at 20% IV -> 80-120 [05:03]; stock 50 at 50% IV -> 25-75 [06:03]; IV rank example: low 50, high 100, current 75 -> rank 50% [07:03]; 1-SD strike = ~84% OTM / 16% ITM probability per side, 16+16 = 32 -> 68% [09:05]; low-vol example 95/105 strangle (10 pts) vs high-vol 80/120 (40 pts) for the same $1 credit [11:06-12:07]; avoid selling when 1-SD is only a few strikes away [14:08].
- Evidence: textbook arithmetic. Note the arithmetic example uses annual IV directly as a move for the horizon (sloppy: the time scaling by sqrt(T) is skipped).
- Transfer: PARTIAL. The sqrt(time) scaling is what matters for 0DTE: daily 1-SD move = spot x IV x sqrt(1/365 or 1/252). The "implied move" is a usable benchmark for a buyer: if premium paid >> what the day's range can plausibly deliver the buy is poor. Rank-based advice (sell when high) is seller-only.
- Hypothesis: compute ATM straddle price at entry as % of spot; bucket entries by it and by realised move at close / straddle price (a "realised-to-implied ratio"); check whether buyer PF is positive only when ratio median > 1 (trend days) and whether straddle-price at 09:30-10:00 can predict the day's ratio.
- Screenshot: [11:06] (low vs high IV 1-SD strike ranges) if needed.

### 031 — IV Rank vs IV Percentile
- Core idea: IV rank = (current IV - 52w low) / (52w high - 52w low); IV percentile = fraction of days with IV below current. Rank is jumpy because one spike resets the high; percentile is smoother. Always look at raw IV too (a 7-10% IV range can show rank 0 to 100 while premium barely changes). Pick one and be consistent.
- Rules/numbers: sell premium when IV rank around/over 50 [02:04]; worked rank: IV 100, low 30, high 150 -> 58.3% [02:04]; percentile: 200 of 252 days below current -> 79.4% [05:07]; percentile windows on the platform: 30-day, 60-day, 6-month, 1-year [01:02]; tiny-range example 7%-10% IV [09:14-10:16].
- Evidence: calculation walkthrough; no performance data on rank vs percentile.
- Transfer: PARTIAL. We could build intraday/day-level IV rank on India VIX or ATM IV, but the 52-week rank is the wrong clock for a 0DTE trade; a short-window rank (e.g. last 20 days of 09:30 ATM IV, or intraday percentile vs same time-of-day) would be the analogue. His caution that rank can mislead when range is narrow applies to intraday where IV moves a few points.
- Hypothesis: compute for each entry the IV (ATM, same expiry) percentile vs trailing 20 sessions at same clock time; test buyer PF by percentile tercile (expect buyers to do better when IV low, per his logic, but trend days can come with IV expansion - check).
- Screenshot: not needed.

### 032 — Standard Deviation Explained
- Core idea: IV expresses a 1-SD move; SDs map to option delta/probabilities. For single options: 1-SD = 16% ITM (84% OTM), 2-SD = 2.5% ITM (97.5% OTM). For a strangle add both sides' ITM probabilities: 32% -> 68% inside (1-SD); 5% -> 95% (2-SD). Higher IV widens the curve, low IV narrows.
- Rules/numbers: 68% / 95% coverage [02:01, 05:03-06:04]; 16% per side, 32% total [05:03]; 2.5% per side, 5% total, 95% [06:04, 10:05]; 84%/97.5% OTM [08:04-09:05]; one-SD strangles as the common starting point for selling [07:04]; mentions "Skinny on Options Data Science" with Excel sheet [10:05].
- Evidence: distribution math, assumes normality (he states it [01:01-02:01]). Fat tails are only mentioned qualitatively ("tail risk").
- Transfer: PARTIAL. The ~16-delta = 1-SD rule is useful for the selling track (strike selection) but real index returns are fat-tailed so 16-delta strikes are touched more than 16% of the time-ish; for the buyer it identifies how far a strike must travel to make money. ATM buyer needs a move of roughly premium; 1-SD move sets the plausible payoff scale.
- Hypothesis: on minute data check realised frequency that SENSEX/NIFTY close beyond +-1 SD implied by ATM straddle (or beyond the 16-delta strike) on expiry day vs the 16% nominal; for the selling track this calibrates strike distance.
- Screenshot: [07:04] cheat-sheet table of probabilities.

### 033 — IV & Standard Deviation Explained
- Core idea: Longer restatement of 030/032: IV is derived from option prices, expresses 1-SD annualised move; 2-SD is used for brokerage margin/perceived max loss; high-IV environments let a seller go further OTM for the same 1-SD, so after IV contracts the strikes are even further OTM.
- Rules/numbers: 1-SD = 68% (16% ITM per side), 2-SD = 95% (2.5% per side) [03:02-04:03, 09:09-10:11]; "1-SD ranges when placing new trades; 2-SD indicates perceived max loss/margin" [04:03]; $50 stock at 20% IV -> +-10 [01:01]; low IV 95/105 vs high IV 80/120 on a 100 stock [12:13-14:18]; ThinkOrSwim shows prob ITM, Dough shows prob OTM [11:12].
- Evidence: none beyond definitions; assumes normal.
- Transfer: PARTIAL, same as 032. Note that the post-trade "contraction makes strikes more OTM" story is premium-seller-only; for buyers IV contraction after entry is a headwind (IV crush after an event/open).
- Hypothesis: measure IV change from entry to exit on our winning vs losing buys (vega contribution vs delta/gamma contribution); if winners mostly come with IV expansion, a filter requiring IV rising/rate of change could be tested.
- Screenshot: [14:18] (low vs high IV balloon graphs) only if needed.

### 034 — Why Does IV Increase as Stock Prices Drop?
- Core idea: Equity IV is negatively correlated with price because most investors are long (buy puts to hedge, panic when falling), and downside moves are sharper (velocity to the downside), so down moves inflate option prices. IV reflects option activity, not the reverse. Relationship is not always true (rare cases S&P up and vol up).
- Rules/numbers: complacency = underlying up, vol down; fear = underlying down, vol up [04:04-06:05]; "strong negative correlation" S&P vs VIX but "not always" [11:11]; no numeric thresholds.
- Evidence: assertion with a sketch; reasons are narrative (US long bias, retirement accounts, hedging flow). No data.
- Transfer: PARTIAL, with an India caveat: the leverage-effect relationship holds for NIFTY/India VIX broadly, but US "long-only retirement accounts" reasoning is not India-specific, and intraday 0DTE calls can gain IV on up-moves (squeezes). Practical point for the buyer: on a down move a put gains from both delta and IV expansion; on an up move a call gains delta but may lose IV, so calls are structurally less efficient than puts on equal-size moves.
- Hypothesis: on minute data, regress ATM IV change on spot return in up and down minutes separately; check whether put-buy entries on down-breakouts have higher return/PF than call-buy entries on equal-size up-breakouts, and whether the gap is explained by IV change.
- Screenshot: [05:05] (ES vs VIX complacency/fear graph).

### 035 — Volatility Skew Explained
- Core idea: Normal equity skew: OTM puts are richer than OTM calls (people buy puts and sell calls against long stock) and it intensified after crashes; reverse skew (calls richer) is rare and comes from bullish speculation ("crashing up") or put selling/hedge unwinds.
- Rules/numbers: normal skew -> puts keep value deeper OTM, calls taper quickly [02:04]; reverse skew from call buying plus put selling [05:05-06:05]; observed that day all S&P expirations showed normal skew, strongest further out [06:05]; no numerical skew thresholds.
- Evidence: observation of current market plus narrative; nothing quantitative. (Mentions a volatile day with E-mini down 70 points then closing flat [04:05].)
- Transfer: PARTIAL. India index options skew is also put-richer typically, but on expiry day the skew shape and which side is rich shifts intraday; for a buyer, put-vs-call skew means OTM puts cost more IV for the same distance, and for ATM entries the skew matters little. Skew change might be a regime marker.
- Hypothesis: compute 25-delta-ish put IV minus call IV (same expiry) per minute on 0-2 DTE; test whether a rising put-minus-call skew spread precedes down moves for our buy-put entries, and whether skew flip (calls richer) marks up-trend days where call buys perform.
- Screenshot: [02:04] (premium table normal skew).

### 036 — Contrarian Mindset Explained (buy into weakness, sell into strength)
- Core idea: Fade price extremes: after roughly a 10% weekly drop take a bullish assumption (short put, covered call, skewed strangle; poor man's covered call if IV low), after a surge take a bearish one (long put spread, poor man's covered put, skewed iron condor). Strategy choice depends on IV level and buying power use.
- Rules/numbers: price extreme = "10% or so" move over a week or more [02:00, 03:02]; keep each trade at ~5%, usually closer to 3% or less of net liquidity in buying power reduction; $10,000 account -> $300-$500 BPR [09:05-10:05]; skewed strangle: only keep the call if premium split is about 60/40 put/call and the call is not worth just 5-10 cents [07:04-08:05]; low IV -> debit/long-vega structures (PMCC/PMCP), high IV -> short premium [11:06-13:07].
- Evidence: assertion/process; no test of the 10% fade; claims "covered call proven" without data.
- Transfer: PARTIAL / mostly NO as an entry rule. The mean-reversion fade is the opposite of our breakout/trend-day profit source and index extremes of 10% a week are rare. The sizing line (trade small: 3-5% of capital at risk-ish per position, many positions) is the transferable piece: our sizing is far above Kelly, this is a practitioner anchor in the same direction (smaller). Note his BPR is margin on defined structures, not premium paid, so it does not equal our risk.
- Hypothesis: test a "do not chase" filter: skip entries after the underlying already moved > X% from open/prior close in the entry direction (our own research, mac "beyond last hour range" skip, found no lead - consistent: expect null). Sizing: simulate per-trade premium at 3% and 5% of equity vs current size over the 434-day set and compare drawdown/compounding.
- Screenshot: not needed.

### 037 — Implied Volatility Mean Reversion Explained
- Core idea: IV reverts to a mean; spikes tend to decline quicker than troughs rise, but reversion is not immediate and a spike can go higher. Rising IV widens implied move and probabilities; falling IV narrows them, so a seller gains from contraction and a buyer is hurt. Option price change from IV is all extrinsic value; rolling a short put out in time collects credit because longer expiry carries more extrinsic value.
- Rules/numbers: 1-SD = 84% OTM point [12:07-13:07]; after IV contraction a once-1-SD strike can become roughly 3-SD, about 90-95% OTM (his rough figure) [13:07]; stock 150, 20% IV -> 120-180 [07:01]; stock 100, 50% IV -> 50-150 [08:03]; 8 days vs ~40-42 days example for rolling [03:00-05:00]; VIX in teens for months, 5-7 spikes last year [14:07-16:07]; "reversion is not guaranteed immediately" [14:07-15:07].
- Evidence: illustrative with a one-year VIX chart observation (anecdote); no statistic on reversion speed.
- Transfer: PARTIAL. The asymmetry he points out (spikes revert fast, troughs persist) matters to a buyer: buying after an IV spike (e.g. after a gap/event) means paying inflated premium that decays; buying in persistently low IV is cheap but has no reversion help. For 0DTE the relevant clock is intraday: IV tends to compress after the opening and into the afternoon unless there is a move.
- Hypothesis: test buyer PF by IV change over the 30 minutes before entry (entering after IV already spiked vs after IV flat/low); and by IV at entry versus its same-time-of-day median over the last 20 sessions.
- Screenshot: not needed.

### 038 — Market Awareness Explained (correlation)
- Core idea: Look at current, not textbook, relationships between underlyings; correlation measures strength of relationship (-1 to +1), beta the magnitude; correlation is dynamic and backward-looking. Use it for diversification: avoid stacking positions that are really the same bet; sell puts on negatively correlated underlyings to hedge. Free correlation matrix covers 1-month data.
- Rules/numbers: correlation range -1.0 to 1.0 [06:07-07:09]; example SPY vs TLT about -0.58 labelled "moderate negative" [10:12]; the matrix uses previous one month of data [11:12]; example of selling puts on Google, Apple and SPY being "tripling down" on one assumption [04:06]; goal delta-neutral portfolio of uncorrelated underlyings [03:04]; gold vs equities negative correlation example [15:13].
- Evidence: illustrative; correlation shown on one chart; no study of diversification benefit.
- Transfer: PARTIAL. Directly relevant to our system running NIFTY and SENSEX: these are almost perfectly correlated (same constituents), so trading both on the same signal is one bet, not two; capital and risk limits should treat them as one exposure (this matches our crowding finding). Mixing call and put books gives some hedge but also cancels profit on trend days (the only profit source).
- Hypothesis: compute daily P&L correlation of NIFTY-leg vs SENSEX-leg trades and of simultaneous strategies (mac, obc, wbr, etc.); check whether sizing per signal-group (netting concurrent same-direction positions to one risk unit) reduces drawdown without reducing total P&L on the existing 434-day set. Also test cross-index confirmation (NIFTY and SENSEX moving together vs diverging) as an entry filter.
- Screenshot: [10:12] (SPY vs TLT correlation chart) only if needed.
