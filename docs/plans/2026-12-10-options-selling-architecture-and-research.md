# Options selling: architecture, strategies (entry / exit / adjustments) and everything we tried

**As of:** Thu 10 Dec 2026. **Mode:** PAPER only; nothing here sends a broker order.
**Sources:** the lab code and `config/lab/lab.v2.yaml` (worktree `auto-trade-lab`, branch `feature/paper-lab`);
`docs/plans/2026-12-09-phase3-paper-lab-design.md`, `2026-12-09-phase3-quant-audit.md`,
`2026-12-09-defence-engine-design.md` (same worktree); `docs/plans/2026-12-09-phase0-capability-audit.md` §1a and
`docs/EXPERIMENT-LEDGER.md` (this checkout).

---

## 0. Bottom line

- **No option-selling strategy has a demonstrated edge.** We have run 20+ registered tests since October 2026. The
  best result, the weekly iron fly (A-850), passed its hold-out on 9 Dec. Re-settled on the exchange's real settlement
  price, it fails its own gate: +₹10.8 K over 34 cycles, PF 1.08, t 0.19.
- **The same three reasons appear in almost every test:**
  - the wings cost most of the credit;
  - the premium sold is roughly fairly priced after costs;
  - a few gap or trend weeks take the full width of the structure.
- **Adjustments do not create expectancy.** A-852 tested hedge, reduce, roll, re-centre and all combined. All five
  were worse than doing nothing (−₹484 to −₹1,156 a cycle). They cut the worst cycle but raised margin and costs.
- **What runs:** a PAPER lab (§1) with 11 selling arms and 7 futures arms, all in the shadow book. It runs every night
  over the day's own capture, into its own database, and builds a forward record. It is read at 30 or more forward
  cycles, about 15 weeks for the weekly arms. The A-848 iron-fly tracker also runs nightly.

---

## 1. Architecture

### 1.1 Components

```mermaid
flowchart LR
  subgraph Capture["Own capture (md.* in autotrade DB, read only)"]
    OT[option ticks: bid/ask depth, OI, greeks]
    IT[index + futures ticks]
  end
  OT --> MS[MarketState<br/>per underlying: spot, futures,<br/>option book, minute closes]
  IT --> MS
  MS --> ENG[LabEngine<br/>one decision pass per minute<br/>on the previous minute's state]
  ENG --> ARMS[Arms<br/>OptionSellArm x11<br/>FuturesArm x7]
  ARMS -->|open / close / addLeg / closeLeg| CTX[Context: fills at bid/ask,<br/>naked-short check, costs,<br/>book assignment]
  CTX --> GUARD[ArmGuard per arm<br/>drawdown, streak, SPRT]
  CTX --> POOL[PoolGuard<br/>Phase 0 §1a limits]
  ENG --> DEF[DefenceMonitor<br/>Black-76 greeks, stress,<br/>margin proxy, alerts]
  CTX --> STORE[(autotrade_lab DB<br/>lab.run / structure / event /<br/>state / settlement / defence_snapshot)]
  DEF --> STORE
  FSP[NSE/BSE bhavcopy FSP<br/>trackers/fsp.csv] --> STORE
  STORE --> REP[LabReport scorecard]
```

| Part | Class / file | What it does |
|---|---|---|
| Market state | `MarketState` | Builds the book per underlying from the feed: index, nearest future (rolls on expiry), every option's top of book, OI and delta, and index/futures minute closes. Ignores events before 09:15. A missing delta (Upstox sends 0.0) is stored as missing. |
| Engine | `LabEngine` | Starts and ends days and runs one pass a minute (09:16–15:30) on the **previous** minute's state, so there is no look-ahead. Also manages expiry settlement, the pool checks, flattening on a kill, and saving and restoring state. |
| Arms | `OptionSellArm`, `FuturesArm` | Entries and the frozen exits and adjustments of each strategy, with parameters from `config/lab/lab.vN.yaml`. One class per family. |
| Structures | `Structure`, `Leg` | Multi-leg positions. Each leg keeps its entry and exit price and costs. Provides open P&L at executable marks, credit, delta, and max loss at expiry. |
| Costs | `LabCosts` | 2026 Indian costs: STT 0.15 % on sold premium and on exercise of long ITM legs, NSE exchange charge 0.03553 % / BSE 0.0325 %, stamp duty, SEBI fee, GST 18 %, brokerage. |
| Arm-kill | `ArmGuard` | Pauses an arm on 1.5 × its backtest worst drawdown, or 6 losing cycles in a row (selling) / 8 (futures), or a Wald SPRT (H1 mean ≤ 0, α = β = 0.05). Un-pausing is manual (`--mode=lab-unpause`). |
| Pool | `PoolGuard` | The Phase 0 §1a limits (§1.4). Day and week loss are measured from the previous close's marks. Kills persist across restarts. |
| Defence monitor | `Black76`, `DefenceRisk`, `DefenceMonitor` | **Virtual only.** Every minute it computes greeks, liquidation value walked through the order book depth, remaining max loss, a stress grid, the margin proxy, distance of each short strike and liquidity. Alerts: SHORT_TESTED, GAMMA_RISK, PIN_RISK, SUDDEN_MOVE, VOL_SHOCK, GAP_THROUGH_SHORT, MARGIN_HIGH, ILLIQUID, STALE_QUOTE. It can block entries (off by default: logs DEFENCE_WOULD_BLOCK). It never trades and never blocks an exit. |
| Store | `JdbcLabStore` → `autotrade_lab` | Runs, structures (legs, adjustments and meta as jsonb), events, per-run state, settlement prices, defence snapshots. Schema `V79__lab.sql`, applied only to the separate `autotrade_lab` database. |
| Report | `LabReport` | Per arm: closed trades, account trades, open count, net, per trade, PF, win %, worst drawdown, costs, guard state. Also the ACCOUNT total (what the pool booked), shown separately from ALL ARMS (shadow included). |

### 1.2 Market and fill rules

- **Fills:** shorts sell at the bid and longs buy at the ask; closes are the reverse. A quote older than 120 s is not
  tradable, and the close waits (retried every minute). Fills are top of book for 1 lot, with no queue position and no
  partial fills.
- **Missing legs** (a far wing outside the capture's ±20 strikes): marks and exits use estimates, and only while at
  least one leg of the structure has a fresh quote:
  - a long is valued at its intrinsic value (a lower bound);
  - a short is valued at the larger of its intrinsic value and its last ask that session;
  - an unquoted short is never filled at an estimate.
- **Expiry settlement** (audit D-01), in this order:
  1. the exchange's final settlement price from the F&O bhavcopy (`lab.settlement`);
  2. before 7 Dec 2026 only: the official close (the index's last print at 15:35 or later);
  3. from 7 Dec 2026 (CAS 2.0, settlement = the 15:00–15:30 VWAP of the constituents): nothing else. The structure
     waits in SETTLEMENT_PENDING until the bhavcopy price is recorded.

  Long ITM legs pay exercise STT.
- **No naked short, ever, in any book.** An entry with unbounded loss, or with a short not covered by a long of the
  same type, is refused. An adjustment that would leave a naked short (adding a short, removing a covering long) is
  refused. A futures leg on an option structure is refused, because it makes one side's loss unbounded.

### 1.3 Books and labels

| Label | Meaning | Book |
|---|---|---|
| CANDIDATE | passed a registered hold-out (unproven) | `PAPER-SELL` / `PAPER-FUT` on the ₹25 L pool, §1a limits enforced |
| COMPARISON | control or adjustment test of a candidate | `SHADOW-LAB` (virtual 1 lot, never on the pool) |
| RESEARCH_FAILED | failed its registered test; watched forward | `SHADOW-LAB` |
| (paused / refused) | arm paused by its guard, or entry refused by the pool | `VIRTUAL` |

**lab.v2 (10 Dec) has no CANDIDATE**, so every structure goes to SHADOW-LAB and the pool takes nothing.

### 1.4 Capital and risk limits (Phase 0 §1a, approved 9 Dec)

Buying keeps its own frozen ₹5 L. Selling and futures share one **₹25 L pool**:

| Limit | Value |
|---|---|
| Hard stop | 15 % drawdown from peak (₹3.75 L): both engines stop until a review |
| Size cut | 10 % from peak: half size until the peak is regained |
| Per trade | ₹25 K max loss. Selling: the structure's full loss at expiry net of credit. Lots = floor(₹25 K ÷ max loss) |
| Daily global kill | 2 % (₹50 K): flatten both engines, no entries for the rest of the day |
| Daily per engine | 1.5 % (₹37.5 K): that engine flattens and stops |
| Weekly pause | 4 % (₹1 L) |
| Margin | ≤ 50 % of the pool; selling ≤ ₹7.5 L, futures ≤ ₹5 L (margin proxy = 1.5 × max loss until the broker margin call is built) |
| Open positions | selling ≤ 3 structures; futures ≤ 1 lot per index |
| Losing streak | 4 in a row in one engine: that engine stops for the day |
| Overnight | selling holds only defined-risk structures; futures flat by 15:15 |

### 1.5 How it runs

| Mode | Command | Use |
|---|---|---|
| Nightly forward record (**running**) | `--mode=lab-forward` inside `~/.autotrade-sync/daily-sync.sh` | Each finished session's own capture goes into one continuing run in `autotrade_lab`. Positions, arm memory and guards carry from night to night. Bhavcopy settlement prices are loaded first. A missed night is caught up. Image `autotrade-trading-core:lab-4b7b01bc`. |
| Replay | `--mode=lab-replay --from --to [--lab-store=memory\|db]` | Research over past capture days. |
| Live tee (built, **off**) | `autotrade.lab.enabled=true` | The lab as a branch of the live feed. It has its own DB pool, cannot block the PAPER-1 session, and stops for the day on overflow. Off because the Mac container is on older code and DB V70. |
| Operator | `lab-report`, `lab-unpause`, `lab-settle`, `lab-fsp` | Scorecard, un-pause request, settle a stuck expiry by hand, record a settlement price. |

Isolation from buying: the lab module has no broker dependency. The buying engine's 48-day replay is identical with
the lab on the branch: ₹98,70,807 both times, checked twice.

---

## 2. Strategies: entry, exit, adjustments (lab.v2)

All weekly arms trade NIFTY and SENSEX at 1 lot. They use the nearest weekly expiry. Strikes are rounded to 50
(NIFTY) or 100 (SENSEX), and offsets are % of spot (at least one strike step). The entry is due on the session that
is *n* sessions before expiry, at the stated time. If no fresh quote exists then, it is retried each minute for 5
minutes. One entry per arm per underlying per cycle. A cycle whose entry day fell in the previous cycle (holiday
weeks) is skipped and logged. Stop formula: close when the cost to close ≥ m × credit, i.e. option P&L ≤ −(m − 1) ×
credit. Take-profit: close when P&L ≥ tp % × credit.

| Arm | Label (evidence) | Entry | Structure | Exit | Adjustments |
|---|---|---|---|---|---|
| `if-w2-sl15` | RESEARCH_FAILED (A-850 re-settled: +₹10.8 K / 34, PF 1.08, t 0.19) | 10:00, 4 sessions before expiry | **Iron fly:** sell ATM CE + PE, buy CE at ATM + 2 % and PE at ATM − 2 % | stop at 1.5 × credit; no take-profit; else settle at expiry | none |
| `if-w2-sl20` | COMPARISON (= A-848 tracker rule) | same | same | 50 % take-profit; stop 2 × credit; else settle | none |
| `if-w2-sl15-recenter` | COMPARISON (untested; A-852 P4 FAIL) | same | same | as `if-w2-sl15` | **A2 re-centre:** when the index is half a wing from the entry ATM (‖S − ATM‖ ≥ W/2) and ≥ 2 sessions remain, close the fly and open a new one at the current ATM; once a cycle |
| `if-w2-sl15-hedge` | COMPARISON (untested; A-852 P1 FAIL) | same | same | as `if-w2-sl15`; the hedge's premium is kept out of the credit the stop uses | **A3 delta hedge:** when the options' delta reaches ¾ lot, buy 1 ATM option of the same expiry against it (call if short delta, put if long). Sell it back when inside ¼ lot. Not evaluated while any delta is missing |
| `ccs-k1-w05` | RESEARCH_FAILED (A-847: +₹32 K, re-settled +₹25.9 K, PF 1.18, CI incl. 0, DSR ≤ 0.05) | 10:00, 4 sessions before | **Call credit spread:** sell CE at ATM + 1 %, buy CE 0.5 % above | hold to expiry | none |
| `pcs-k1-w05` | RESEARCH_FAILED (A-847: every put spread lost) | same | **Put credit spread:** sell PE at ATM − 1 %, buy PE 0.5 % below | hold to expiry | none |
| `ic-k1-w2` | RESEARCH_FAILED (A-512) | same | **Iron condor:** shorts at ATM ± 1 %, longs at ATM ± 2 % | 50 % take; stop 2 × credit; else settle | none |
| `ic-k1-w2-adj` | RESEARCH_FAILED (A-196/197 naked version) | same | same condor | as `ic-k1-w2` | **A2 roll untested side:** when the index reaches a short strike, close the untested spread and reopen it at the same offset from spot (once). The new long goes in before the new short. Skipped if a gap would invert the condor |
| `exp-fly-w1` | RESEARCH_FAILED (A-292/293/515: edge gone in 2026) | 12:00 on the expiry day itself | **Expiry-day iron fly:** ATM shorts, wings ± 1 % | stop 1.5 × credit; **close by 15:00** | none |
| `oi-wall-ccs` | RESEARCH_FAILED (A-495 / A-769) | 10:00, 4 sessions before | call spread, short at the **largest OTM call OI strike**, long 0.5 % above | hold to expiry | none |
| `oi-wall-pcs` | RESEARCH_FAILED | same | put spread, short at the largest OTM put OI strike, long 0.5 % below | hold to expiry | none |

**Exits common to every arm, applied each minute before the arm's own rules:**

| # | Rule | Status |
|---|---|---|
| A1 | Hard loss cap: close when the open loss after costs reaches the ₹25 K per-trade cap | always on |
| Pool kills | daily / weekly / hard stop / engine streak: flatten the affected books and retry every minute until flat | on (account books only; v2 books nothing there) |
| A4 | Expiry de-risk: on expiry day from 14:45, close if a short strike is within 0.5 % of the index | built, **off** on every v1/v2 arm (it would change the frozen rules) |
| A5 | Event guard: no entry on RBI / FOMC / CPI / budget days (exchange file events) | built, **off** for the same reason |
| A6 | Profit take at x % of credit | per arm, as in the table |
| A8 | Margin guard: refuse an entry beyond the engine's margin share | on (account books) |
| Expiry | settle at intrinsic on the exchange settlement price (§1.2) | always |

**Index futures arms**, also in the lab and in the same pool. They are intraday and flat by 15:15, with no entry after
14:50. All are RESEARCH_FAILED (A-846; A-851 for trend):
- `fut-basis-follow` (Δ basis beyond its 70th percentile at 10:00);
- `fut-momentum` (14:45 → 15:15);
- `fut-orb15`;
- `fut-vwap`;
- `fut-ema` (5-min 9/20 cross);
- `fut-fii-oi` (09:20);
- `fut-trend-60` (multi-day, **off**: overnight futures not approved).

In the 48-day replay all six intraday arms paused themselves on their guards.

---

## 3. What we tried (selling), in order

Verdicts are the registered ones. "D / V / H" = design, validation, hold-out. Numbers are per 1 lot unless stated.

### 3.1 October 2026: intraday theta and strangles (1-min bars, Oct 2024 – Sep 2026)

| ID | Idea | Result | Verdict |
|---|---|---|---|
| A-177 | Intraday hedged iron fly: 10:00 → 15:15, any day | n 288, mean −11.8 pts (t −1.74); NIFTY ≈ 0, SENSEX −29 pts | FAIL: intraday ATM theta is fairly priced |
| A-193 | Sell the first OTM strangle at 15:24 on expiry, buy back 15:29:30 | old regime +44.8 %; since Aug 2026 one spike day costs 3–8 × the credit | FAIL: regime changed |
| A-196 | Weekly NIFTY short strangle with the pasted adjustments (sell ~₹30 legs, roll at 50 %, straddle stop) | Design +₹5.5 L (46 cycles), validation +₹10.0 L (50), but CI includes 0; worst cycle −₹3.9 L, drawdown ₹5.4 L, margin ₹10–20 L | FAIL. The only rule positive in both years, but **naked** and too fat-tailed |
| A-197 | A-196 on own ticks + forward tracker | very path-sensitive: a few rupees reorder the adjustments | descriptive |
| A-204 | Udemy "daily income" intraday hedged strangle | −₹133 per ₹1 L a day, negative in all three periods | FAIL |
| A-213 | Strangle at the 10-day range edges, stops just beyond | worst cycle and drawdown ¼ of A-196, but less income; CI includes 0 | FAIL |

### 3.2 November 2026: expiry-day selling, condors, credit spreads, overnight

| ID | Idea | Result | Verdict |
|---|---|---|---|
| A-292 | Sell the NIFTY expiry-day ATM straddle (entry 12:00 – 14:00 grid) | test +₹15.9 K, PF 1.33, t ≈ 0.85 | weak PASS (not significant) |
| A-293 | Same as an iron fly (W 200 / 300 / 400) | no wing width positive in both halves; the wings cost 4–15 of ~87 credit points | FAIL |
| A-358 | Forward PAPER shadow of A-292 (ess-v1) | built on `feature/ess-shadow`, never merged | not deployed |
| A-495 | Directional credit spread at support / resistance (Udemy) | −₹20 K, PF 0.57, both halves negative | FAIL: the levels do not hold |
| A-494 | Udemy same-day strangle with cheap wings | duplicate of A-204 | withdrawn |
| A-512 | Weekly NIFTY iron condor (₹30 shorts, wings 200 pts) ± implied/realised vol gate | validation −₹10.1 K; wings ≈ 42 % of the credit; losers hit full width on ~2 % weeks | FAIL |
| A-514 | Sell the ATM straddle when the mood engine forecasts quiet | costs exceed 30 minutes of decay | FAIL |
| A-515 | A-292 frozen on data it never saw | 2024-25 edge real; 2026 shrunk (NIFTY) / gone (SENSEX); worst −162 % / −207 % of the credit | FAIL |
| A-516 | Overnight short ATM straddle (close → open) | the premium ≈ the round-trip cost; gap nights dominate | FAIL |
| S1 | PAPER-SELL account mechanics (`feature/sell-book`, 19 Nov) | defined-risk book plumbing only | built, uncommitted |

### 3.3 December 2026: Phase 2 (master prompt v2) and the iron fly line

| ID | Idea | Result | Verdict |
|---|---|---|---|
| A-847 | Registered screen, 20 defined-risk variants (put / call spreads, iron flies W 1 % / 2 %; hold vs 50 % take / 2× stop), entry 10:00 four sessions before | Put spreads all lose; call spreads ≈ 0; fly W 2 % 50 %/2× looked +₹2.04 L, but that was **stale prints** (corrected −₹5.4 K, re-settled −₹19.3 K); fly W 2 % hold +₹56.8 K → re-settled **+₹19.1 K, V −₹18.0 K** | FAIL all 20 |
| A-848 | The fly 50 %/2× on real bid/ask ticks (48 days) + nightly forward tracker | 8 closed cycles +₹20.4 K re-settled (PF 1.73); worst −₹11.4 K (SENSEX week +6.8 %) | descriptive; forward read at 30 cycles (≈ Apr 2027) |
| A-849 | Tune the fly on ticks + D bars (360 variants), check on V | pick −₹2.3 K on V; PBO 0.52 | FAIL |
| A-850 | Frozen fly W 2 %, n 4, stop 1.5×, no take-profit, read once on hold-out H | reported +₹18.1 K / 34, PF 1.14 → **re-settled +₹10.8 K, PF 1.08, t 0.19**; all 151 cycles +₹81.0 K, mean +₹536, t 0.67, DSR 0.01; calendar 2026 −₹8.7 K (61); SENSEX −₹9.4 K (45). The 1.5× stop is nearly inert (credit is 57–67 % of the wing) | PASS → **FAIL** (amended 10 Dec). H spent for the fly family |
| A-852 | Defence policies on that fly: P1 hedge, P2 reduce tested side, P3 roll to condor, P4 re-centre, P5 combined | paired vs no adjustment: −₹1,156 / −571 / −484 / −998 / −853 a cycle; worst cycle cut (−23.4 K → −11..−15 K) but margin +21–98 %; trigger fired on 83 % of cycles (whipsaws) | FAIL all five |

### 3.4 The lab itself: 48 own-capture tick days (28 Sep – 8 Dec 2026), after all fixes

In-sample and **descriptive only**: 8–21 cycles per option arm, too few to judge anything. Per 1 lot, shadow
(`.local/lab/replay-v1e-defence-mem.log`, worktree `auto-trade-lab`).

| Arm | Closed | Net ₹ | PF | Win % | Worst DD ₹ | Guard |
|---|---|---|---|---|---|---|
| if-w2-sl15 | 8 | +16,228 | 1.54 | 50 | −23,820 | ok |
| if-w2-sl20 (= A-848) | 8 | +30,084 | 2.24 | 63 | −24,192 | ok |
| if-w2-sl15-recenter | 14 | +5,775 | 1.19 | 36 | −26,470 | PAUSED (6 losses in a row) |
| if-w2-sl15-hedge | 8 | +2,222 | 1.07 | 50 | −27,597 | ok |
| ccs-k1-w05 | 9 | −8,301 | 0.56 | 56 | −16,338 | ok |
| pcs-k1-w05 | 9 | +16,688 | ∞ | 100 | 0 | ok (a rising market: puts never tested) |
| ic-k1-w2 | 9 | +704 | 1.03 | 67 | −20,719 | ok |
| ic-k1-w2-adj | 9 | +12,766 | 1.95 | 78 | −13,423 | ok |
| exp-fly-w1 | 21 | −13,862 | 0.58 | 48 | −19,049 | ok |
| oi-wall-ccs | 8 | −7,033 | 0.54 | 63 | −14,158 | ok |
| oi-wall-pcs | 10 | +9,275 | 2.07 | 80 | −4,660 | ok |
| fut-basis-follow | 23 | −1,79,960 | 0.15 | 17 | −1,81,402 | PAUSED (drawdown) |
| fut-momentum / orb15 / vwap / ema / fii-oi | 73–92 each | −91.9 K / +42.5 K / +40.1 K / −59.1 K / +25.3 K | 0.39–1.18 | 30–53 | −76 K..−1.88 L | all PAUSED (8 losses in a row) |

Read it this way: put spreads winning every cycle while call spreads lost is the pattern of an index that drifted up
over these ten weeks. That is direction, not edge. The adjustment arms (`-recenter`, `-hedge`) did worse than the plain fly here too, as in A-852.

### 3.5 Measurement defects found on the way (and fixed)

These are our own mistakes. Each one flattered the results.

| What | Effect |
|---|---|
| A-847 E2 exits forward-filled stale 1-min prints | fake take-profits: the fly's +₹2.04 L was really −₹5.4 K |
| Settlement on a proxy (mean of 15:00–15:29 minutes, or the last 1-min bar) instead of the official close / bhavcopy FSP | errors up to 146 NIFTY / 358 SENSEX points; A-850 +₹18.1 K → +₹10.8 K (PASS → FAIL); A-847 best fly +₹56.8 K → +₹19.1 K |
| Bars miss far strikes (±2 %+), so many wide-wing cycles were skipped | A-512 found the skipped weeks were mostly winners; SENSEX under-represented in H |
| Lab engine: no futures roll, condor wings outside the capture band, comparison arms crowding the candidate off the pool | fixed before the first lab replay |
| Lab code review (15 items) | e.g. a mid-day restart would have settled flies at a noon price; the A3 futures hedge allowed unbounded loss (now a long option); adjustments could leave a naked short |
| Lab quant audit (D-01 settlement, D-03 unquoted legs, D-05 restart marks, D-06 hedge credit, D-12 state scope) | fixed 9 Dec; lab tick cycles now match A-848's tracker to the rupee |

---

## 4. Why selling has not worked here

1. **The wings eat the edge.** On the NIFTY/SENSEX weeklies the protective wings cost about 25–45 % of the credit
   (A-293, A-512, A-847). The naked versions are positive (A-196, A-512 descriptive) only because they carry
   −₹18–22 K weeks a lot and −₹3–4 L cycles at size. Naked selling is prohibited.
2. **The premium is roughly fair.** Realised moves match what the ATM straddle charges once costs are paid: A-177
   intraday, A-516 overnight, A-514 short horizons.
3. **2026 changed expiry behaviour.** Late-expiry moves since Aug 2026 and the CAS 2.0 settlement from 7 Dec killed
   the 2024-25 expiry-day decay edge (A-193, A-515).
4. **Tails decide the result.** A handful of gap or trend weeks per year take the full width (SENSEX 5 Nov expiry:
   index +6.8 % in the week). Stops at 1.5–2 × credit sit close to the full width, so they barely help.
5. **Adjustments move the tail around but don't add expectancy** (A-852), and they cost fills and margin.

---

## 5. Status and what's next

| Item | State |
|---|---|
| Lab forward record | **running nightly** since 10 Dec (first session 9 Dec). Run 1 in `autotrade_lab`; 10 option structures open; nothing on an account. Read at ≥ 30 forward cycles per arm. Report: `--mode=lab-report --run=1 --autotrade.lab.db-url=jdbc:postgresql://postgres:5432/autotrade_lab` |
| A-848 tracker | running nightly in Docker; settles CAS 2.0 expiries from the bhavcopy FSP; read once at 30 cycles (≈ Apr 2027) |
| Defence monitor | built, VIRTUAL, entry-blocking off; no adjustment engine (A-852) |
| Promotion rule (audit §8) | SHADOW → CANDIDATE only on a fresh hold-out with t ≥ 1.65, PF ≥ 1.2, > 0 at 2× costs, DSR ≥ 0.9 over the family's full trial count, worst cycle ≥ −₹25 K, ≥ 40 cycles. CANDIDATE → PAPER account after ≥ 30 forward cycles. LIVE only on the account holder's written word |
| Code | `feature/paper-lab` pushed at d389cffd; lab.v2 + `lab-forward` not yet committed; not merged into main; V79 applied only to `autotrade_lab` |
| Not tested (no data) | calendars / diagonals (the capture holds the nearest expiry only), event-volatility crush, positional selling on bid/ask beyond ±20 strikes |
| Possible re-tests | `exp-fly-w1` after ~30 CAS 2.0 expiries; call credit spread (the only spread family ≈ 0, not negative) on the forward record |
