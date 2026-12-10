# Exit research, honest version (A-761), 3 Dec 2026

The user asked on 3 Dec at about 23:00:

> "all of the trades except one could make 90% profit of the capital if exited at the best, now we should seriously think about exit strategy ... get the best of the best exit logic and be brutally honest"

This is a descriptive study. It ran no new replay and changed no strategy. The inputs are:

- today's local replay of the live set (session 54866, GCP config d45d47c5, ₹5 L);
- the held option's bid (`bid_px[1]`) from today's own capture, read with `.local/live-set-2026-12-03/mfe.sql`;
- the ledger's exit history;
- a web and literature search.

## 1. Today: what "exit at the best" was worth

Prices below are option bids (₹). Rupee amounts are gross, before costs. "Best in hold" is the highest bid between entry and exit. "Best to 15:15" is the highest bid between entry and 15:15.

| Trade | Qty × cost | Realised (net) | Best in hold | Best to 15:15 |
|---|---|---|---|---|
| obc SENSEX 83900 PE, 09:22–09:30 | 420 × 212.84 | −9,596 | 269.9 → +23,965 | 929.85 at 12:50 → +3,01,144 |
| sbr SENSEX 83800 PE, 09:45–15:15 | 140 × 264.75 | +20,839 | 833.05 at 12:50 → +79,562 | same |
| sbr NIFTY 25550 PE, 10:55–11:00 | 325 × 145.46 | −5,471 | 146.25 → +257 | 194.15 → +15,824 |
| etr SENSEX 83300 PE, 11:53–13:06 | 1860 × 231.28 | −58,276 | 372.9 at 12:50 → **+2,63,413** | same |
| wbr SENSEX 83200 CE, 13:07–13:15 | 1000 × 169.91 | +19,888 | 243.15 → +73,240 | 345.2 at 14:02 → +1,75,290 |
| wbr SENSEX 83400 CE, 13:39–13:58 | 2540 × 142.83 | **−1,51,319** | 168.7 → +65,710 | 191.8 → +1,24,384 |
| **Total** | | **−1,83,935** | **+5,06,147 (≈101 % of ₹5 L)** | |

- **The user's figure holds, in hindsight.** Five of the six trades were at least +17 % at some point; the NIFTY put never was. Summed at their best bids, the six would have made about the whole ₹5 L.
- **Only one exit lost something large that was really there.** The etr put was +61 % (+2.63 L) at 12:50, the SENSEX expiry low, and closed at −58K on SWING_HIGH_RECLAIMED 16 minutes later.
  - The sbr put peaked at the same minute (+215 %) and kept 26 % of its peak by holding to 15:15.
- **The −1.51 L is sizing, not exit.** The 13:39 wbr call put ₹3.63 L of premium (72 % of capital) into one 0DTE afternoon option. It was never more than +18 %, and it hit its premium stop at −41 %.
  - The only exit that could have saved it is a tighter stop, and tighter early stops failed in A-477 and A-482.

## 2. What the ledger already shows on the same question (all in-sample, own-capture tick days)

**How much the oracle is worth (A-478, 124 trades, 34 days):**

| Measure | Amount |
|---|---|
| Actual result | +77.6 L |
| Every trade exited at its best bid | +148.3 L |
| Held to 15:14 | +53.6 L |

- The set already keeps **52 % of the oracle**.
- Trades that peaked at +100 % or more kept 69 % of their peak.
- Trades that never reached +10 % lost −9.6 L.

**Every exit family tried so far has failed:**

| Family | Tests | Result |
|---|---|---|
| Give-back / ratchet / stall / afternoon / theta grid, 45 variants | A-478 | 0 of 45 pass; all lose in total |
| Literature rules (Lo–Remorov delayed stop, time-of-day volatility, chandelier, noise area, 0DTE stall, last-half-hour momentum) | A-479 | 0 of 8 pass |
| Breakeven at 0.5R, half off at a zone, EMA trail, expiry time stop | A-518 | −12.8 L to −33.0 L |
| Gamma–theta (realised vs implied vol) | A-519 | −42.7 L |
| Pasted v31 engine (breakeven 18 %, 35 % scale-out, 12/18 % trail) | A-405 | −10.8 L to −53.4 L |
| Profit locks and trails | A-124, A-352 | fail |
| Hold-on-trend detector | A-385 | holding when a trend shows at the exit −13.6 L: the trend is mostly spent by then |

The swr exits (A-752 to A-756) also failed.

**Why they fail:**

- Most of the profit comes from a few runners on trend days. A-411 found 95 % of the profit on 14 trend days.
- Any rule that sells a +60 % option early also sells the +200 % option on another day.
- The forward value of holding at +30–100 % is positive in one half and negative in the other (A-478 state table). No exit state is stable across regimes.

**One family passed, on a strategy that is no longer live.** A-161, the OI-climax exit on aob: it exits when the trade's driving OI bursts at a new extreme since entry.

- It made +1.44 L on 12 days, with only 3 days changed.
- It cut runners on 13 Oct and 1 Oct.
- It has never been run on the current live set.

## 3. Outside evidence (web and literature)

- **Stops and exits help only under serial correlation.** Kaminski & Lo (J. Financial Markets 2014) show a stop-loss lowers expected return under a random walk. It adds value only with momentum or regime persistence.
  - Lo & Remorov (JFM 2017): tight stops lag buy-and-hold, mostly through costs. They win only where serial correlation is high.
- **Trailing stops are a theory result, not a gift.** Glynn & Iglehart (1995) found it optimal never to use one under a random walk or GBM.
  - Leung & Zhang (arXiv 1701.03960) find a trailing stop plus a limit target optimal only under mean-reverting or drift assumptions.
- **MAE/MFE (Sweeney) is a diagnostic, not a rule.** Practitioner capture ratios below 0.4 are called weak, and the sources warn the statistics are sample- and regime-dependent. At 0.52 the set is already above that line.
- **Triple barrier and meta-labeling (López de Prado)** split the side decision from the size decision. The barrier widths are a labelling device. The useful part for us is meta-labeling for **size**, not a better barrier.
- **0DTE long options:** I found no published, out-of-sample test of exits for bought 0DTE index options.
  - Practitioner rules (15 % target with −25 % stop by noon; 30–50 % premium stops; "exit by 13:30") are user statistics or blog rules, not tests.
  - Long 0DTE options carry the largest volatility risk premium (Dim, Eraker & Vilkov, cited in A-479), so buyers overpay for them.
- **Intraday momentum** (Gao, Han, Li & Zhou, JFE 2018): the first half-hour predicts the last half-hour in the US. It was screened here as L7 and sat inside the noise floor.

## 4. Verdict

1. **"Exit at the best" is an oracle.** No rule knows the top without knowing whether the day trends, and nothing tested here forecasts that. These are the same 34–45 days.
2. **The current exits are a local optimum for the current entries.** About 60 alternatives have been measured on the same days and all lose. A new give-back, ratchet, scale-out or trail is very unlikely to pass, and I would not spend replays on another variant of those.
3. **The large losses are size and entry.** Examples are today's −1.51 L, the obc morning losses (A-477) and the 26 Nov trades. Exit is not where those losses come from.
4. **Only two untested ideas have a data reason.** Both should be registered before computing, judged on all current tick days, and are expected to FAIL on these priors:
   - **(a) Flow-climax exit on the current live set.** This is A-161's rule: the trade's driving OI bursts and futures volume spikes at a new extreme since entry. It is first a screen on minute bid paths (A-478 method). Today's 12:50 expiry low is the kind of case it targets.
   - **(b) Premium-at-risk cap on 0DTE afternoon entries.** This is a size rule, not an exit. Example: premium of at most 35 % of capital for wbr and etr entries after 12:30.
   - Both need a fresh replay of the deployed set on every tick day, so they run only on the user's word, outside market hours and the nightly sync.
