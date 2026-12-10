# auto-trade playbook — what we know, why, and what is still open

The living synthesis of the research. The ledger (`docs/EXPERIMENT-LEDGER.md`) is the record of every test; this file is
what those tests *mean* for trading. Read it before starting a study; update it after every result (cite the ledger id).
Last full revision: 1 Dec 2026.

## 1. Market regime: the single biggest fact of the last two months

- **28 Sep – ~16 Oct 2026 was a trend regime.** Moves that started in the morning kept going; late confirmation still
  paid. obc's morning bursts won 16 of 17 (A-663/A-735 table), confluence and trend filters looked good.
- **From mid-October the market became mean-reverting.** The average obc burst goes nowhere or against at +30 min
  (P2 −0.25 ATR, P3 −0.32 ATR, A-738); bursts pointing back toward VWAP did better than "right-side" ones; stacked second
  entries turned into losers (A-736); the morning obc edge decayed (A-580, A-663, A-664 dry run).
- **Consequence:** almost every "confirmation" rule tested on all 42 days looks bad, because it was right in one regime
  and wrong in the other. Knowing the regime early in the day is worth more than any single filter. Regime models so far:
  price-only rest-of-day direction 47–57 % (A-094 FAIL), gamma regime inconclusive (A-164: negative gamma only 16 % of
  days), wide 09:45 OR → more trend days on bars (A-395, the one positive). Opening types: A-740 (running).

## 2. Microstructure truths (each tested, with the reason)

| Truth | Evidence | Why (market mechanism) |
|---|---|---|
| Option OI is an exchange clock, not real time (NIFTY ~60 s, SENSEX ~162 s) | A-152 | OI is published in batches; trades are instant |
| OI follows price; it does not lead it | A-387, A-383, A-493 | writers / market makers adjust positions after the move |
| An OI burst marks the **end** of a push, not its start | A-690, A-734 (63 % of obc entries within 1 min of the day's extreme) | writers sell premium into the extreme; the burst is their reaction |
| More textbook confluence at a burst = **worse** outcome | A-738 (score vs r30 negative in all 3 periods) | when structure, MAs, VWAP, flow and IV all agree, the move is mature and crowded |
| Aggressor / order-flow direction does not nowcast price usefully | A-165, A-383, A-384 | the effect is real but < 1 bp, below costs |
| Levels (PDH/PDL/weekly/monthly) hold no better than placebo; S/R alone is not an edge | A-315, A-663, A-724 | levels are crowded; they work only with context |
| Fading failed breakouts loses (1-min, 3-min, wide stop) | A-391, A-426–A-447, A-722, A-733 | stops inside 1-minute noise; the break that "fails" is often a pause |
| Tight stops on long options get shaken out | A-582, A-737 (8 % / 12 % premium stop: −13 / −14 L) | winners dip 2–14 % in their first minutes, the same size as a loser's first move |
| Profit locks that arm high (+20 %) and floor low (+5 %) help a runner strategy | A-727 (orc-v5 +3.95 L) | they save the trades that pushed then failed without touching runners |

## 3. Strategy truths (live set, 1 Dec 2026: etr-v1, mac-v53, obc-v31, wbr-v47, sbr-v28, mco-v8t4, FE = obc-v31lvoirhe)

- **obc (oi-burst-cross):** buys the extreme by design. Losers lose in one snap in 1–3 min; nothing at entry separates
  them (17 features, A-734); early exits (A-735), tight stops (A-737), stacking caps (A-736), half size (A-737) all fail.
  Its edge is rare trend-day winners (+4–10 L each) that pay for many −20–90K losers. Since mid-Oct its morning edge
  is gone in live (A-664 dry run). LIVE accounts moved to PAPER for obc by the user on 1 Dec; A-664 read after 10
  sessions from 27 Nov.
- **mac (ma-cross):** its counter-trend crosses on ≥ 1 % days are as often the turn as a pause; a trend-day veto removed
  the reversal winners (A-732 −5.29 L). No direction filter has helped (A-381, A-394, A-731, A-732).
- **sbr (session-break-retest):** the steady trend-direction trader; small losers; rarely enters before 10:15 on gap days.
- **wbr (wall-break-rider):** expiry days only; v47 (no below-entry exit, 40 % trail giveback) live from 1 Dec (A-725);
  every-day wbr fails (A-721).
- **orc (opening-range-continuation):** a runner strategy (top 3 trades = 92 % of net); orc-v5 profit lock is the only
  improvement found (A-727); in the shared set it crowds slots (A-705, A-719, A-720); not live.
- **What the set lacks:** a rule that rides a non-expiry trend after 10:15 (30 Nov, A-173, A-411); nothing so far works.

## 4. Risk truths

- Size scales with equity (budget × equity / ₹5 L × up to 1.5 RVOL boost): PAPER-1 put ₹11 L of premium into one 0DTE
  obc call on 1 Dec (−2.09 L). Proportional size cuts do not change the edge (A-375–A-377, A-737); caps are risk control.
- Shared ₹5 L capital and 4 position slots crowd: a strategy good alone can lose in the set (A-705, A-719).
- Operations matter as much as rules: the 20 Nov live session started at 09:17 and missed obc's +4.24 L winner (A-734).
- Manual exits on the LIVE accounts saved money on 30 Nov and 1 Dec (mac puts, obc call).
- A fixed-rupee risk cap per entry (V2-style, A-750: first stop loses ≤ ₹5K / ₹10K) cuts the worst trade from −₹1.00 L
  to −₹4.7K / −₹10.2K but does not improve return per unit of drawdown (lower in H2) and gives up the compounding; a
  cap as a % of current equity is the untested middle way.

## 5. Open leads (ranked by evidence)

1. **The OI-confirmed opening move, held (A-739 leg 1):** 09:17–09:30, move ≥ 0.15 EM from the open with writers behind
   it, stop on a return through the open, hold to 15:15 → PF 1.92, +12.65 L on 61 tick-day trades. Out of sample on
   ~1,000 bar index-days (A-741): PF 1.12, **positive in every half-year for two years**; NIFTY PF 1.28 (+16.6 L per ₹1 L a
   trade), SENSEX PF 0.95. The held trades are PF 5.29; the open-return stops (half the trades) give most of it back.
   The user's caution / reversal management gave most of it away; a later, level-based reversal leg lost (A-739).
   Time split (A-742): chosen on Oct 2024–Sep 2025 (PF 1.25; NIFTY 1.42), it holds only PF 1.02 on Oct 2025–Nov 2026
   (NIFTY 1.17, SENSEX 0.87). **A thin, decaying NIFTY effect** — a PAPER forward candidate, not a strategy.
2. **The failed opening drive (open-rejection-reverse):** in index points the reversal side carries on for the rest of
   the day (A-740 note: n 89, +0.24 EM, 95 % CI [+0.13, +0.35]; Dalton: trapped first-move traders fuel the reversal).
   **But buying the ATM option at the failure point loses** (A-742 (b): PF 0.53 on Oct 2025–Nov 2026): the move is
   there on average, the option entry at the failure moment does not capture it.
3. ~~Option IV rising into the entry (real demand)~~ — dropped: on 170 bursts, bursts whose own option was being bought
   beyond the index move did *worse* in P2 / P3 (A-749). The opposite lead instead: when the burst-side option's holders
   were **selling into** the move (V2's LONG_UNWINDING label), the move followed through in all three periods (n 13–18
   each, post hoc). Crowding is the enemy of a burst.

## 5c. What zt-tiger-v2 (V2) taught (1 Dec survey)

- V2's own failures match ours (EMA cross, SMC sweeps, tight targets, breakeven locks, context gates, cross-strike order
  flow, book imbalance; "random entries did better under the same exit", V2 E-068) — independent confirmation.
- Worth copying as **risk control**, not edge: V2 sizes each trade as the largest lot count whose Greek-projected stop
  loss is ≤ ₹5,000 and which the book depth can fill (IndexPlaybookExecutionPlanner). Our engine put ₹11 L of premium
  into one obc 0DTE call on 1 Dec.
- V2's expiry afternoon long straddle (cheap-percentile entry) runs against our A-288–A-291 (expiry-afternoon options
  priced above the following move) — not adopted. **But selling is not proven either:** A-292 passed only by % of credit
  (+₹15,850 a lot a year, t ≈ 0.85, not significant) and the frozen rule FAILED out of sample in rupees on SENSEX bar
  expiries (A-515: −₹14,212 a lot, PF 0.88). Rich-looking premium ≠ a tradeable rule.

## 5b. Busted beliefs (tested, do not rebuild)

- **"An open-drive day trends"** — on Indian index bars 2024–26 the drive extends beyond its 30-min extreme on 83–96 %
  of days and then gives it back; the rest-of-day move in the drive direction is ~0 (A-740). Trend efficiency after 09:45
  is the same for every opening type.

## 6. How to research here (lessons about the process)

- Judge every idea on both regimes (halves) and without its best day; a rule that only wins in one regime is a regime
  bet, not an edge.
- Prefer bar days (2024–26, ~1,400 index-days) for context / regime questions; tick days (42) for execution questions.
- **The 42 tick days (28 Sep–30 Nov 2026) overstate morning / opening strategies:** A-739 leg 1 PF 1.9 there vs 1.02 on
  the unseen year before (A-742). Any tick-day result needs a time-split bar check before it is believed.
- Choose on one period, validate on a later one never looked at (A-742 design); a grid chosen and judged on the same
  days is not evidence.
- A failing rule still teaches: write down *why* it failed in the market's terms here.
