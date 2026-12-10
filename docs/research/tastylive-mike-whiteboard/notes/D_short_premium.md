# Batch D_short_premium (videos 080-093), tastylive "Mike And His White Board"
Read in full: all 14 transcripts are intact (auto-caption typos only, e.g. "dough" = tastytrade's "dough" platform). All are US equity-option, mostly 45-DTE, premium-selling. Evidence base throughout is assertion plus occasional unnamed "our research/backtest" claims; no numbers, samples or P&L are shown in any of them.

General caveat for the whole batch: the entire framework (45 DTE for best P&L per day, 50% profit take, roll untested side out in time, "seldom accept max loss") is built for multi-week US equity options. On NIFTY/SENSEX 0DTE the gamma/theta profile is inverted: ATM options hold value until the last hours, gamma explodes, and there is no time to roll. Transfer to our BUYER logic is mostly NO; value is as (a) a model of the other side of our trades and (b) rules for the PAPER selling track.

### 080 — What is a Short Strangle & How do I Trade it?
- Core idea: Selling an OTM put and OTM call together gives a neutral profit zone; the two legs offset each other as price swings, so mark-to-market losses on one side are normal and the book is managed as a package, never legged out.
- Rules/numbers: Put and call sold out of the money, break-even is wider than strikes because of credit [08:07]. Undefined risk (naked call) [09:07]. Max profit if both expire OTM [09:07]. Explicit rule: put on as a package, take off as a package; don't close the winning leg while the other is losing, since that turns a neutral trade into a directional one [08:07].
- Evidence: pure explanation/visualisation, no data.
- Transfer to buyer: NO (definitions). Useful by-product: "one side losing, other side gaining" is exactly what our long-premium book would see if it held both a call and a put (long straddle behaviour).
- Hypothesis: for the selling track, test "close both legs together" vs "close the winning leg first (leg out)" on expiry-day short strangles on minute data; his rule predicts legging out is worse.
- Screenshot: [06:04]-[08:07] (strike lines with squiggly price path and red/green marked P&L dots on each leg).

### 081 — Short Strangle Trading Tutorial
- Core idea: Checklist for the short strangle: delta-neutral, undefined risk, sell in high IV, take profit early, size strikes at about one standard deviation.
- Rules/numbers: "positive 30 delta short put and negative 30 delta short call" as an equal-delta example [02:02]. Break-even = put strike minus credit, call strike plus credit (80/90 strikes, $1 credit gives 79/91) [10:10]. Close at "50% max profit" [13:11]. Ideal setup "20% return on capital" (credit divided by buying-power reduction) in very high IV [13:11]; strikes at about one standard deviation, i.e. about 16% probability ITM on each side [17:11 region, stated 15:11-16:11]. Higher IV lets you either move strikes further for the same credit or collect more at the same strikes [11:11]-[13:11].
- Evidence: says "shown in some of our research" for the 20% ROC / 1-SD setup [13:11]; no figures given.
- Transfer to buyer: PARTIAL. The 16-delta / 1-SD wing concept maps to expiry-day strangles (strike at the straddle-implied expected move), but the 50% take-profit and 20% ROC come from 45-DTE margin accounts.
- Hypothesis (selling track): on expiry days, sell strangle at about 16 delta each side (about 1 SD of remaining-day implied move) at a fixed morning time; compare take-profit at 50% of credit vs hold-to-close on minute option data, including worst-day tails (naked, so report max adverse excursion).
- Screenshot: [04:04]-[06:04] only if wanting the up/down/same scenario slide; not essential.

### 082 — Best Short Strangle Adjustments: 3 Short Strangles
- Core idea: Worked examples of managing a 45-DTE strangle: scale in more strangles when IV rises, roll the untested side toward price when one side is tested, and near the end re-assess and maybe go to a straddle.
- Rules/numbers: Open at "40 to 45 days till expiration" for best P&L per day [01:00]. Scale in by tranches (e.g. a five-lot as 2+2+1 or 3+2) [04:04]. With IV up, add a second strangle 3 points further out for the same $1.50 credit; combined break-evens move to the short strikes (67/93 on 70/90) [07:04]-[08:04]. Tested-side rule: roll the untested strike toward price ("move the untested strike down"), example 90 call to 81 for $0.45, new max profit $1.95, new break-evens 68.05 and 82.95 [10:06]-[13:07]. Stays in same cycle at 26 DTE; rolls out in time when "seven or 10 days" remain [11:06]. At 7 DTE with price on the put and IV high, roll into a new 45-DTE cycle and sell a straddle for a $6 credit [14:08]-[16:09]. Takeaway: re-assess assumption at the tail end [16:09].
- Evidence: claims "what we've shown has been profitable with our back test from the research team" for rolling the untested side [10:06]; no numbers shown. Examples are hypothetical.
- Transfer to buyer: NO for buying. Scale-in-on-IV-spike and tested/untested rolling are not usable intraday where the expiry is today. Note rolling the untested side toward price shrinks the profit zone and raises directional risk; this is a martingale-like pattern.
- Hypothesis (selling track): on expiry day, after the short strangle's one side is touched, test "roll untested side to a strike with equal premium" vs "do nothing" vs "close both" on minute data. Expect fat left tails on trend days (our known profit days are trend days, which are the selling track's worst days).
- Screenshot: [10:06]-[11:06] (tested vs untested strike roll diagram).

### 083 — What is a Short Straddle & How to Trade?
- Core idea: Selling ATM call and put on the same strike gives the largest credit, max profit only if price pins the strike, and one leg is always ITM, so it is managed early.
- Rules/numbers: "we like to manage these around 25%" of credit, happy to close at "25 or 30%" quickly [04:03]-[05:04]. High IV rank required [05:04]; example sold at $8.50, IV contraction lets you buy back at $6 for $2.50 profit [06:05]. Payoffs: stock 116 gives $4.50 profit, stock 125 gives $3.50 profit on $8.50 credit [02:02]-[04:03]. Put credit 4.55 vs call 3.95 shows put skew [02:02]. Assignment/buying-power change if exercised [07:06]. Manage early because one option is ITM [09:08].
- Evidence: examples only; no data.
- Transfer to buyer: PARTIAL, as the mirror image. The seller's 25-30% quick take profit on ATM straddles implies sellers cover early on theta plus IV crush; that is the flow we are buying against.
- Hypothesis (selling track): expiry-day ATM short straddle sold at a fixed time (for example 09:30 or after the opening IV burn): fraction of days where 25% of credit is reached before 25% adverse mark; compare with hold-to-close. Also IV contraction after the open on expiry days vs. realised range (is IV crush reliable at 09:15-10:00 on NSE expiry?).
- Screenshot: [00:00]-[02:02] (straddle risk graph with tent-shaped profit line).

### 084 — How to Trade a Short Straddle Strategy
- Core idea: Straddle checklist: neutral, undefined risk, highest vega, theta works best late in the cycle because ATM options hold value longest, so sell in very high IV and cover at 25-50%.
- Rules/numbers: Implied vol explained as 1-SD range (20% IV on $100 stock gives 80-120 over a year, about 68%) [03:13]. Break-even = strike plus/minus total credit ($50 stock, $5 credit gives 45/55) [12:15]. Theta: "from 45 days to 20 days" ATM profit may be small, large gain in the last 20 days to expiry [08:14]. Vega highest ATM so straddle beats strangle in a spike-then-fall IV scenario [13:15]. Close at "25 to 50% max profit", 25-30% comes quickly [14:15]. Defence: go inverted or roll the same strikes out in duration if assumption unchanged [16:16]. Still uses 45 DTE [14:15].
- Evidence: assertion/theory; no backtest cited.
- Transfer to buyer: PARTIAL. Confirms the statement most relevant to us: ATM time value holds until the very end and then collapses, which is why near-expiry theta is huge for sellers and why buyers need movement early. Also vega is concentrated ATM: an IV crush hurts ATM buys most.
- Hypothesis: for buy entries on expiry day, check whether entry after a sharp intraday IV drop (ATM IV 15-min change) has lower expectancy than entry after IV rise; i.e. does our buying edge depend on IV regime? Checkable on minute option IV.
- Screenshot: [04:13]-[06:13] only if wanting the break-even bars on the risk graph; low value.

### 085 — Vertical Put Credit Spread Tutorial
- Core idea: A put credit spread is the defined-risk version of a short put: smaller credit, capped loss, slower theta, less vega effect.
- Rules/numbers: Break-even = short strike minus credit (50 strike, $0.50 gives 49.50); long leg only reduces credit [10:04]. Close at 50% max profit only if credit is large enough to cover double commissions; with $0.30-0.40 credit he may hold to expiry; $1 to $1.30 on 3-5 wide spreads he closes at 50% [12:06]-[13:08]. Spreads are hard to roll for a credit when fully ITM; best chance is price near the short strike [14:10].
- Evidence: assertion; no data.
- Transfer to buyer: NO directly. Transfer note for selling track: a cost floor (commission/slippage versus credit) should gate whether to manage at all; on NSE option spreads in thin far strikes the slippage is bigger than his $1.50/leg commission.
- Hypothesis (selling track): on NIFTY/SENSEX far-OTM wings, measure bid-ask at the wing strikes at 09:30-13:00; test minimum net credit threshold (as % of width) below which expectancy after slippage is negative.
- Screenshot: none needed.

### 086 — What is the Iron Condor Strategy?
- Core idea: Iron condor = OTM put spread plus OTM call spread; only one side can lose, so max loss is wing width minus credit and margin is that of one spread.
- Rules/numbers: Example: price 55, short 60 call / long 63 call, short 50 put / long 47 put, $1 credit, ~45 DTE [01:00]. Max profit = credit ($100) [03:00]. Max loss = width minus credit = 3 minus 1 = $200 [05:00]. Break-evens 49 and 61 [06:02]. Margin for both spreads = margin of one if wings are equal [10:06]. Wings must be equal width or margin and max loss rise (5-wide call side example) [13:08]-[16:11]. Check call-side credit: normal skew gives e.g. 60c/40c or an extreme 80c put vs 20c call; if the call spread pays only 20c, consider just selling the put spread [16:11]-[17:12]. Only-one-side-loses means the untested side can be adjusted [18:13]. He notes the condor has lower POP than a single spread because it removes the unbounded side [15:11]-[16:11].
- Evidence: arithmetic/examples; the skew-credit heuristic is practitioner assertion.
- Transfer to buyer: PARTIAL. The call-side credit check is a useful read of skew: index put skew is strong, so a market with 80/20 split signals heavy put demand (hedging). Could be an input to a direction/fear feature but is not tested.
- Hypothesis: skew proxy = ATM-offset put premium divided by equidistant call premium at minute resolution; test whether a rising put/call ratio of equidistant OTM premiums (not OI) predicts next-60-min direction or realised range. Checkable on minute option data.
- Screenshot: [03:00]-[05:01] (condor payoff with break-evens 49/61 and wings).

### 087 — How to Trade the Iron Condor Strategy
- Core idea: Condor checklist: delta neutral via equal spreads, defined risk, high IV best but less so than strangle (long wings cost more in high IV), take 50% if credit is big enough, and target a credit of one third of wing width.
- Rules/numbers: Break-even from short strikes plus/minus TOTAL credit (put 50, $1 credit gives 49; call 70 gives 71) [08:05]-[09:07]. IV matters less than for a strangle because wings get dearer too [10:07]-[11:08]. 50% take profit unless credit tiny (30c credit gives 15c target, eaten by commissions) [11:08]. "ideal setup": credit about one third of wing width; $1 on 3-wide gives POP "around 70%, probably closer to 67%" [12:08]-[13:08]. Can trade slightly closer for more premium or further for more POP [14:08].
- Evidence: POP numbers are theoretical (delta-based), no backtest.
- Transfer to buyer: NO (selling structure). For selling track: one-third-width credit is a concrete screen.
- Hypothesis (selling track): on expiry day, same-day iron condors with credit equal to 1/3 of wing width vs 1/2 (see 088) vs fixed delta (see 091): compare realised win rate against the implied 67% (e.g. at NIFTY weekly 0DTE, implied POP from delta probably overstates because of fat-tailed trend days). Check calibration of delta-implied probability on minute data.
- Screenshot: none needed.

### 088 — Chicken Iron Condor Strategy Tutorial
- Core idea: A "chicken" condor brings short strikes closer and collects 40-50% of wing width instead of 33%, accepting lower POP for higher payoff and smaller max loss; he reserves it for earnings.
- Rules/numbers: Regular: collect "around 1/3 the width" for about 70% POP (e.g. $1 on 3-wide, about $1.60-1.65 on 5-wide) [01:00]-[02:02], [04:02]. Chicken: "40 to 50%" of width, never above 50% because POP would fall below 50% [03:02]; for 5-wide collect $2.40-$2.50 [03:02]. Chicken POP "maybe 50 to 55%" vs regular 65-70% [05:02]-[06:02]. Max loss chicken $2.50 vs regular $3.50 on 5-wide with $1.50 credit [07:02]. Origin: viewer-created, "we back tested it and we found that it's actually a very effective strategy" [00:00] (no numbers). Uses chicken for earnings, regular condor for non-earnings [09:04]-[10:04]. Larger credit gives lower POP in condors (unlike strangle/straddle where credit widens break-evens without wings) [10:04].
- Evidence: backtest claimed, no results shown; otherwise assertion.
- Transfer to buyer: PARTIAL, as selling-track design: the event-day version maps to known-event days (Budget, RBI policy, results of heavyweights, expiry-with-event) where the selling track could use a chicken structure.
- Hypothesis (selling track): on event days (RBI/Budget/election, etc.) compare chicken (credit 40-50% of width) vs regular (33%) condors held to close or next-open; metric is expectancy and worst-day loss across event days only (small N, so treat as screen).
- Screenshot: [03:02]-[04:02] (regular vs chicken strike placement vs stock price).

### 089 — How to Trade Earnings Announcements
- Core idea: Selling a chicken iron condor into an earnings announcement to harvest the implied-volatility crush; strike placement uses the platform's expected-move bar so that break-evens (not strikes) cover the expected move.
- Rules/numbers: Apple about 105; condor sells 102 put spread and 108 call spread, 3-wide each, target credit $1.45, i.e. "just under 50%" of width [02:01]-[03:02]. Max loss $155 [08:05]. Break-evens: 102 minus credit and 108 plus credit, about 101 and about 109, vs expected move [13:09]-[14:10]. Strikes may sit inside expected move as long as break-evens cover it [14:10]-[15:15]. Uses the weekly expiry containing the event (3 days left) [01:01]. Close "on the open" next morning if profitable, don't get greedy [11:06]-[12:08]. Never uses it in non-earnings environments [05:03]. Assumes IV crush offsets small directional move [05:03]-[06:04]. Compares: regular condor would collect about $1 with max loss $200 vs $155 [10:05]-[11:06].
- Evidence: single live example, personal preference; no statistics on how often earnings moves exceed the expected move.
- Transfer to buyer: PARTIAL. Concept of expected move from the straddle price and the post-event IV crush is directly relevant to Indian event days (RBI policy, Budget, results days of index heavyweights): our buyer pays a crushed-IV risk after events.
- Hypothesis: (a) compute expected move = ATM straddle price at 09:20 on NIFTY/SENSEX expiry days and test how often close-to-open/close range exceeds it (realised/implied ratio), splitting by trend vs range days. If realised exceeds implied on trend days, buying is favoured on them, selling on the rest. (b) Measure IV drop right after scheduled events and its effect on buy P&L around them.
- Screenshot: [01:01]-[02:01] (expected-move orange bar over strike axis).

### 090 — Iron Condor Adjustments Tutorial
- Core idea: Three condor adjustments: when price rises, roll the untested put spread up (to an iron fly) to raise credit and cut max loss; when price falls and IV is up, roll the call spread down but only partly so range stays wide; if blown through, roll only if the credit is enough, never overlapping beyond the fly.
- Rules/numbers: $1 credit 3-wide, 75/72 puts, 85/88 calls; break-evens 74/86 [04:06]. Price moves up to the long call (88) with 20 DTE: roll put spread up to 85/82 for $0.40; new credit $1.40, max loss $160, break-evens about 83.60 and 86.40, profit range only $2.80 wide [05:07]-[09:12]. Price down, 35 DTE, IV up: roll call spread to 80/83 for $0.30; max profit $130, range 75-80 [10:13]-[13:18]. Blown out (60-65), roll to 80/83 only for at least about "25 and 30 cents" credit; a $0.10 credit is consumed by $1.50-per-leg commissions [13:18]-[16:19]. Mixed-width max loss = larger wing (5-wide call/3-wide put gives $400) [03:04]-[04:06]. Never adjust beyond an iron fly (no overlapping shorts) [17:19]-[18:19]. "We seldom have to accept max loss" [16:19].
- Evidence: hypothetical examples; no stats on adjusted vs unadjusted expectancy. The claim that stocks rising usually pair with falling IV and falling with rising IV is stated as typical behaviour [09:12], (true for equity indices, also broadly for NIFTY and India VIX).
- Transfer to buyer: PARTIAL, one idea: spot-up/IV-down and spot-down/IV-up co-movement. For a buyer, calls gain less (IV falls) in rallies and puts gain extra in sell-offs; asymmetric payoff for puts vs calls.
- Hypothesis: on minute data, estimate ATM IV change per 1% spot move up vs down on NIFTY/SENSEX 0-2 DTE; check if put buys after a down-move trigger have better risk/reward than call buys after an equal up-move trigger (net of vega). Also for selling track: test "roll untested spread to the fly after 1 SD move" vs hold on expiry-day condors (expected: improves max loss but cuts win rate; on trend days both lose).
- Screenshot: [06:10]-[08:11] (iron-fly adjustment with new break-evens).

### 091 — What is a Dynamic Iron Condor?
- Core idea: Place condor strikes by delta, not distance: short options at 20 delta, longs at 10 delta, giving asymmetric wings that absorb skew and a truly neutral position delta.
- Rules/numbers: Setup "10 20 10": long 10-delta, short 20-delta on each side [08:06]-[09:07]. Break-even still short strike plus/minus total credit (75 call, $1 gives 76; 60 put gives 59) [05:04]. Wings will be unequal; max loss is set by the wider wing (3-wide call, 6-wide put) [06:06]-[07:06]. Higher IV and skew give more asymmetry [07:06]. 50% profit target if credit about a dollar or more, otherwise skip because four legs of commissions [10:08]-[11:09]. Neutrality needs re-managing as deltas drift [10:08]. Defensive moves as per video 090 [11:09].
- Evidence: assertion/mechanics; no backtest cited here.
- Transfer to buyer: PARTIAL, mostly as vocabulary. 20-delta/10-delta strike selection is the natural way to specify the selling track on expiry day (distance in points is meaningless as the day progresses, delta compresses fast near expiry).
- Hypothesis (selling track): on 0DTE the 20-delta strike moves toward spot rapidly after 12:00; test strike selection by delta at entry time (e.g. 11:00) vs by fixed % distance; measure the fraction of days a 20-delta short strike is breached by close (calibration vs the 20% implied) on NIFTY and SENSEX.
- Screenshot: [01:01]-[03:03] (asymmetric condor drawing vs equidistant one).

### 092 — Normal vs Dynamic Iron Condor Strategy
- Core idea: Equidistant condors ignore volatility skew and carry leftover delta; dynamic condors use 20-delta shorts and 10-delta longs, ending up with wider put side in normal skew (and wider call side in reverse skew), and aim for about $1 credit rather than a width fraction.
- Rules/numbers: Normal example: price 100, strikes 110/115 calls and 90/85 puts equidistant [01:13]-[02:13]. Skewed example: short call 5 points out (20 delta) and long 3 further (10 delta), but short put 10 points out (90) and long even further, with 3-wide call and 5-wide put [05:13]-[07:15]. Max loss from widest wing [07:15]. Normal skew: puts richer than calls (demand for downside protection, "downside reluctancy") [03:13]-[04:13]; reverse skew rarer, appears around earnings/hype or commodities with no zero-risk [08:16]-[11:20]. Delta used as proxy for probability ITM (20 delta about 20% chance) [04:13]-[05:13]. Target credit about $1, not 1/3 of width ("more of a theta and volatility play") [12:21]-[13:22]. Attributes preference to other hosts (Nick/Big Bat) [00:12].
- Evidence: assertion; skew explanation is standard.
- Transfer to buyer: PARTIAL. Skew matters to a buyer: index put wings are richer, so far-OTM put buys are dearer; and delta-as-probability is only approximate under skew and fat tails. Strike selection by delta rather than points is a good hygiene rule for both buy and sell sides.
- Hypothesis: calibrate delta vs realised hit-rate: for NIFTY/SENSEX 0-1 DTE, fraction of 15-20-delta strikes (call and put separately, at 10:00) that finish ITM; if put side hit rate above call side relative to delta, that quantifies skew mispricing, and tells whether selling puts or calls at equal delta is favoured on Indian index data.
- Screenshot: [05:13]-[07:15] (normal-skew dynamic condor with 3-wide calls and 5-wide puts).

### 093 — How to Trade the Iron Fly Strategy
- Core idea: Iron fly is a defined-risk straddle (short ATM put and call, long wings): lower credit and lower POP but higher return on capital, with profits arriving later than in an undefined straddle.
- Rules/numbers: Price 80; straddle credit $3.50; buys 75 put for 0.60 and 85 call for 0.40; net credit $2.50; max loss $2.50 (5-wide minus credit) [00:00]-[02:00], [06:04]-[07:05]. Max profit at exactly 80.00 at expiry; payoff examples (81 gives $1.50, 78 gives $0.50) [03:02]-[05:03]. Straddle can bank "25 to 30%" quickly, the fly's profit comes mostly close to expiry because long wings decay against you [09:06]-[10:07]. Fly has higher return on capital but lower POP than a straddle [10:07]-[12:07]. Defined risk makes it IRA-eligible [07:05].
- Evidence: arithmetic only.
- Transfer to buyer: PARTIAL. Iron fly is the cleanest defined-risk expiry-day selling structure (ATM short plus wings), and it is also the structure of the "pin" thesis; interesting because our research found OI walls/pins do not reliably hold (A-769 walls break 61%), so a pin-based fly may suffer.
- Hypothesis (selling track): 0DTE iron fly sold at 09:30-10:00 with wings at about 1 expected move (straddle price): distribution of close vs strike; fraction of days close lands inside +/- credit (break-even) and average P&L; compare with wing at 0.5x expected move. Check against trend-day losses.
- Screenshot: [02:00]-[03:02] (iron fly P&L tent with credit breakdown).

---
## Batch summary: transfer to the PAPER selling track (expiry-day short straddle/strangle/condor/fly)
1. Strike by delta and by expected move (091, 092, 081, 089): shorts at about 16-20 delta, wings at about 10 delta; or wings placed so BREAK-EVENS (strike plus/minus credit) cover the ATM-straddle expected move (089). Both are checkable on minute data and calibratable against realised hit rates (his 20 delta = 20% ITM assumption is untested in fat-tailed Indian expiry days).
2. Management rules to test, not adopt: take profit at 50% for strangles/condors, 25-30% for ATM straddles (081, 083, 084, 087); close the package together (080); roll untested side toward price (082, 090, never past the fly). All derived for 45 DTE; on 0DTE time stops and a hard stop are more likely the relevant levers.
3. Minimum-credit gating (085, 087, 090, 091): skip structures or adjustments whose credit is small relative to cost (he uses about 25-30c condor credit minimum on $1.50/leg commission). For NSE, the equivalent is credit versus bid-ask on wings, plus brokerage and STT-on-exercise; test a minimum net credit as % of width.
