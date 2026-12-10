# Independent quantitative audit — options-selling and futures lab (9 Dec 2026)

Scope: branch `feature/paper-lab` (worktree `auto-trade-lab`, commit cc25ef9d), module `lab`, config
`config/lab/lab.v1.yaml`, migration `V79__lab.sql`, the `SessionRunner` lab modes, and the research scripts that produced
the evidence for every arm (`.local/a846`, `.local/a847`, `.local/a849` incl. A-850, `.local/a851` in the main checkout).
Data: own capture (`/Volumes/T7/autotrade-research/min1/{option,index}`, 49 sessions 28 Sep – 9 Dec 2026, bid/ask
once a minute), Upstox 1-min bars (`bars/hist_candle`, 2024-01 – 2026-11, last-trade closes, no bid/ask), Upstox daily
index candles 1995–2026 (`.local/a851/data`).

Status: AUDIT ONLY. No production code, config or database was changed. Nothing here is approved for build.
Every number below was recomputed tonight from the saved trade files or the raw capture; the scripts are inline in the
session transcript and reproduced in Appendix B.

---

## 1. Executive summary

1. **`if-w2-sl15` has no statistically defensible edge.** On all 151 cycles (bars 2024-10 → 2026-09 + 8 tick cycles) the
   mean is +₹536 a cycle a lot with t = 0.67 and a bootstrap 95 % CI of [−₹1,020, +₹2,120]. Detecting an edge of this
   size at t = 2 needs ~1,100 cycles (~10 years of two weekly indices). Deflated Sharpe for 360 tried variants: 0.01.
2. **The A-850 hold-out "PASS" does not survive a settlement correction.** The research (and the lab) settle expiries at
   the *mean of the 15:00–15:29 index minute closes*. Before 7 Dec 2026 the exchange settled at the *official closing
   price*, which our own capture records exactly (last index print of the day = Upstox daily close, checked 29 Sep,
   6 Oct, 13 Oct). Re-settled at the official close, the hold-out falls from +₹18.1 K (PF 1.14) to **+₹10.8 K (PF 1.08)**,
   below its own registered gate (PF ≥ 1.1) → **FAIL**. The proxy error is up to 146 NIFTY / 358 SENSEX points, worst in
   Aug–Oct 2026, i.e. inside the hold-out.
3. **The 1.5 × credit stop is close to inert by construction.** A fly's cost to close can never exceed the wing width W,
   and the entry credit is 57–67 % of W, so 1.5 × credit sits at 85–100 % of W (once exactly 1.00: unreachable). The
   "stop" can only save ~0.05 W versus holding to expiry. Proof in the data: in A-849, `s2.0` and "no stop" are
   identical on bars D (+₹40,243 both) and ticks (+₹17,646 both). The candidate is in effect *an ATM iron fly held to
   expiry*; its "tuned" stop is noise selection.
4. **The stop and the ₹25 K cap go blind exactly when they matter.** The capture subscribes ±20 strikes around the moving
   spot. When the index runs, the far wing drops out of the band, `optionValueToClose` returns NaN and no exit rule is
   evaluated. Seen on NIFTY 3 Nov 2026: the 22150 PE wing left the band on 2 Nov, the stop was never checked for two
   sessions, the fly settled at its full max loss (−₹10,325).
5. **2026 is flat.** Calendar 2026 (61 cycles, corrected): −₹8.7 K. All the profit is in 2025 (+₹103 K on 71). SENSEX
   alone is negative over the whole sample (−₹9.4 K on 45). The new STT regime (Apr 2026+) is +₹31 K on 42, t = 0.49.
6. **Every other selling and futures arm failed for real reasons, not for code bugs found tonight** (§4). The futures
   family loses to a ~₹1,120/lot round-trip cost that is 3–6× its gross edge; put selling loses before costs.
7. **Option buying is isolated** at the code level (separate module, separate Hikari pool of 2, feature flag default
   off, own Flyway schema). V79 has still never been applied to any database. The 48-day regression stays identical.
8. **Live readiness: NOT READY, and nothing in the selling/futures family qualifies for promotion.** Recommendation:
   keep the lab as a measurement tool in the virtual book only, fix the settlement and band-coverage defects before any
   further run, and close the iron-fly hypothesis as "unproven, too small to matter at ₹25 L" unless the forward tracker
   produces evidence that the statistics above say it cannot produce within a year.

---

## 2. Statistics of `if-w2-sl15` (recomputed)

Source: `.local/a849/trades.csv` + `trades-H850.csv`, variant `W2.0_n4_t-_s1.5_f0`, one row per cycle; "corrected" =
expiry cycles re-settled at the official close (Upstox daily candle; pre-7 Dec this is the exchange settlement price),
exercise-STT difference ignored (< ₹20 a cycle).

| Set | Cycles | Net as reported | Net corrected | Mean | t | 95 % CI of mean | PF |
|---|---|---|---|---|---|---|---|
| D bars 2024-10 → 2025-06 (tune) | 59 | 26,572 | 25,378 | 430 | 0.33 | [−2,079, 2,963] | 1.11 |
| V bars 2025-07 → 2026-03 (check) | 50 | 27,049 | 24,520 | 490 | 0.35 | [−2,260, 3,150] | 1.12 |
| T ticks 28 Sep → 8 Dec 2026 (tune) | 8 | 17,646 | 20,241 | 2,530 | 0.65 | [−4,700, 9,555] | 1.73 |
| **H bars 2026-04 → 09 (hold-out)** | 34 | **18,142** | **10,848** | 319 | **0.19** | [−2,771, 3,650] | **1.08** |
| All | 151 | 89,409 | 80,987 | 536 | 0.67 | [−1,020, 2,120] | 1.14 |
| All at 2 × costs | 151 | 41,148 | 32,724 | 217 | 0.27 | [−1,351, 1,816] | 1.05 |
| NIFTY | 106 | 91,018 | 90,410 | 853 | 0.86 | [−1,047, 2,736] | 1.22 |
| SENSEX | 45 | −1,609 | −9,423 | −209 | −0.16 | [−2,751, 2,382] | 0.95 |
| Calendar 2026 | 61 | −2,359 | −8,706 | −143 | −0.12 | | 0.97 |

- Mean gross ₹912 a cycle, mean costs ₹320 (35 % of gross). Per-cycle Sharpe 0.06; PSR(0) 0.77; DSR (360 trials) 0.01.
- Selection history: the hold-out rule (`s1.5`, no filter) was chosen *after* V had been seen (A-849 pick was
  `s2.0 f1`, V FAIL; the `s1.5` cluster was a post-hoc observation). H is therefore the only clean test, and its gate
  (net > 0 and PF ≥ 1.1) has a ~45–50 % chance of passing under a zero-edge null. It was a weak gate; corrected, it fails.
- Exit mix (bars): 52 SL / 91 expiry. Ticks (research T and the lab replay, the same 9 cycles): 0 SL.
  P(0 of 9 | 36 % SL rate) ≈ 1.8 %. Likely causes: last-trade wing prints on bars (a stale far-OTM close inflates the
  cost to close) and, on ticks, the band blindness of D-03. Either way, bars and ticks do not measure the same stop.
- Skipped cycles: 60 of 102 SENSEX expiries had no entry bar for a wing (none on NIFTY). The skipped SENSEX cycles were
  calmer (median expiry move 0.98 % vs 1.18 % taken), so the skip biases *against* the fly, not for it. The SENSEX
  result still rests on a non-random 41 % of its cycles.

What it would take: at the observed σ ≈ ₹9,800 a cycle, a forward PAPER run cannot distinguish +₹600 from 0 in any
practical time (t = 2 needs ~1,100 cycles). The arm's SPRT (H0 μ = 592, H1 μ = 0, σ = 9,741, α = β = 5 %) needs on
average ~1,400 trades to decide; it will in practice never pause the arm — only the drawdown and streak kills act.

---

## 3. Defect register

Severity: **C** = produces wrong P&L or wrong go/no-go; **H** = wrong under plausible conditions, material money;
**M** = modelling gap or robustness; **L** = hygiene. "R" = research scripts, "L" = lab Java.


| ID | Sev | Where | Defect | Evidence / failure scenario | Fix (exact) |
|---|---|---|---|---|---|
| D-01 | **C** | L `LabEngine.settlement` L419-431, `Lab.settlementFrom` L56-63, `endDay` L337-338; R `fly_grid.py settle_mean`, `ironfly.py`, `a847/screen*.py` | Expiry settled at the equal-weight mean of 15:00–15:29 index minute closes. Wrong in both regimes: before 7 Dec 2026 the final settlement price was the official closing price; from 7 Dec it is the index computed from the constituents' 15:00–15:30 VWAP (CAS 2.0). | Own capture, 29 Sep / 6 Oct / 13 Oct: last index tick = official close exactly, but the proxy is off by 32 / 61 / 24 pts. Over 105 NIFTY expiries the median error is small, but the error reaches 146 pts (4 Aug 2026). SENSEX: mean \|error\| 29, p90 52, max 358 pts. A-850 hold-out: +18.1 K → +10.8 K, PF 1.14 → 1.08 (FAIL). The lab's 13 Oct fly: settled 22,698.04 vs official 22,721.95 = −₹1,554 on that cycle. | `FSP(und, expiry)`: (a) expiry < 2026-12-07: the official close, i.e. the last index print at or after 15:30 in `md.index_tick` (or the exchange daily close); (b) from 2026-12-07: the exchange-published final settlement price (NSE/BSE F&O bhavcopy, settlement price column), loaded after the close. Until it is loaded, the structure stays `SETTLEMENT_PENDING` with a provisional TWAP mark, and is never booked final. Research scripts must use the same table. |
| D-02 | **C** (research validity) | R `fly_grid.py` gates; `docs/…phase2-research-report` / ledger A-850 | The hold-out gate (net > 0, PF ≥ 1.1, worst ≥ −25 K) passes with about 45–50 % probability under a zero-edge null, and the rule tested was chosen after V had been seen. | §2. | Register the hold-out gate as one-sided t ≥ 1.65 on cycle nets **and** PF ≥ 1.2 **and** > 0 at 2× costs. Count every variant ever tried (here 360 + 20 + 21 + 32) in the DSR. A hold-out set is read once per *family*; the fly family's H is now spent. |
| D-03 | **H** | L `OptionSellArm.manage` L189-206, `Structure.optionValueToClose` L176-189, `openPnl`, `Ctx.close` L669-679, `MarketState.accept` L212; capture band (±20 strikes around spot) | One leg without a fresh quote makes `val` and `pnl` NaN, so A1, SL and TP are skipped and `close()` is refused. The capture band follows spot, so a wing drops out exactly when the market runs. | NIFTY expiry 3 Nov 2026: 22150 PE absent from the 2 and 3 Nov capture (band 22,250–24,250 / 22,600–24,600). Stop never evaluated, settled at max loss −₹10,325. Research T has the same blindness (`len(last)==4`). | Value a missing **long** leg at bid = 0 (conservative: it can only raise `val`). Evaluate SL/A1 on that. Close shorts at the ask, close quotable longs at the bid, and let an unquotable far-OTM long expire (worth ≥ 0, never naked). Longer term: the capture pins every strike of an open lab structure (additive subscription, no change to the buying engine's set). |
| D-04 | **H** (rule design) | `lab.v1.yaml` `stop_mult` for flies; R A-849 grid | The fly's cost to close is bounded by W, and C/W ≈ 0.57–0.67, so `1.5·C` = 0.85–1.00 W and `2·C` > W (unreachable). The stop barely differs from holding to expiry, and `s2.0` is literally "no stop". | Lab replay 9 cycles: 1.5C/W = 0.85, 0.89, 0.98, 0.94, 0.99, 0.96, **1.00**, 0.95, 0.96. A-849: `s2.0` ≡ `s-` on D (+40,243) and T (+17,646). | Express fly exits as fractions of the *risk* (W − C) or of W, not multiples of credit: stop when `val − C ≥ k·(W − C)`. Any new k is a new hypothesis with its own registration. The current arm is not modified (frozen); this is information for the next one. |
| D-05 | **H** (LIVE only) | L `LabEngine.startDay` L196 → `mark()` L213-221 → `PoolGuard.marks`; `PoolGuard.newDay` L83-86 | Live builds a fresh engine each session with an empty `MarketState`. `refreshPoolMarks` in `startDay` replaces the restored `lastOpen` with stale `meta.lastMark` (only persisted via `sink.updated`, otherwise `−entryCosts`) *before* `newDay` fixes `dayStart`. | 3 flies carried overnight at −₹15 K each are taken as about −₹400 at day start. The first 09:16 marks show −₹45 K "today", beyond the 1.5 % engine kill (₹37.5 K), so POOL_KILL fires. Replay (one engine) is unaffected. | In `endDay` call `sink.updated(s)` for every open structure after `refreshPoolMarks`. In `startDay` skip `refreshPoolMarks` (keep the restored `lastOpen`) until the first fresh minute. |
| D-06 | **H** (invalidates the A3 arm) | L `Structure.creditForExits` L164-173 with `manage` L198-202 | The A3 hedge's debit enters `creditForExits`, so the stop tolerance shrinks from (m−1)·C to (m−1)·(C − h). If h > C, the credit goes negative and the SL fires at once. | C = 300, m = 1.5, hedge ask 150: tolerance 150 → 75 pts, stopped the minute after hedging. | Store `C0` = entry credit (+ net credit of any roll). SL when `creditForExits − val ≤ −(m−1)·C0`; TP when `≥ tp·C0`. The `if-w2-sl15-hedge` results so far are void. |
| D-07 | **M** | L `OptionSellArm.onMinute` L79-93, `MarketState.nearestExpiry` L107-115; R `sessions_before` | With a holiday between expiries, "4 sessions before" can fall on the previous expiry day. `nearestExpiry` then returns today's expiry and the cycle is skipped, because the capture holds only the nearest series. | Research T: 10 of 22 tick-period cycles skipped ("entry day not captured for this series"). | Capture the next weekly series as well (additive), or define entry as "first session after the previous expiry, at 10:00". Either is a new rule and needs registration. |
| D-08 | **M** | R `fly_grid.py` bars D/V/H | Bars are last-trade closes (no bid/ask). Credit and stop use closes, with a bucketed half-spread charged as cost. Stale wing prints inflate `val`. 60 of 102 SENSEX cycles were dropped for a missing wing bar. | §2: 36 % SL on bars vs 0 / 9 on ticks; SENSEX sample 41 %. | Bars may screen but never decide. Decisions use bid/ask cycles only, which today means too few cycles (9), and that is itself the honest answer. |
| D-09 | **M** | L `Ctx.open` L611-613, `reprice` L448-451 | Margin modelled as 1.5 × max loss (about ₹18–28 K a fly). Real SPAN + exposure for a short ATM straddle with wings is likely about ₹55 K–1 L a lot (not verified against a broker today). | The ₹7.5 L selling cap is about 2–3× more generous than modelled. It does not bind at ≤ 3 structures. | Read the broker's basket-margin API (Kite/Upstox) at entry in PAPER, or apply SPAN files. Until then label margin "estimate, not checked". |
| D-10 | **M** | L `Ctx.open` L587-597, `fillClose` L506 | Top of book only, no size check; legs priced from quotes up to 120 s old and not synchronous. | 4-leg credit can mix minutes. 1 lot is usually inside top-of-book size, but the capture has no size field (bid/ask only), so this cannot be verified. | Require all legs within 10 s of each other. Add the bid/ask quantity to the capture (additive column) and refuse a fill above top-of-book size, or add one tick of slippage per leg. |
| D-11 | **M** | L `ArmGuard.onClosed` L60-65 | The SPRT formula and direction are correct, but at μ0/σ = 0.06 it needs about 1,400 trades on average: it never acts. Repeated restarts at B inflate the false-alarm rate. | §2. | Keep it, document it as inert, and add a one-sided CUSUM on cycle nets with an explicit average run length (e.g. ARL0 ≈ 100 cycles), or a Bayesian posterior P(μ ≤ 0) > 0.95 rule. Both only pause; un-pause stays manual. |
| D-12 | **M** | L `JdbcLabStore` L43-63, L186 | Pool, guard and arm-memory state live under scope "LIVE", while open structures belong to a run hash. A new lab file version orphans open structures but keeps their pool state. | Version bump with flies open: their P&L vanishes from equity. | Scope state by run id, and refuse to start a new version while structures of the old one are open. |
| D-13 | **L** | L `FuturesArm` BASIS L104-121 | The basis change includes carry decay (about spot·r/365 a calendar day; about 3× over a weekend), biasing the signal short on Mondays. No look-ahead (percentile from prior days, roll reset correct). | | Normalise: `Δb = (F−S)_t − (F−S)_{t−1}·(τ_t/τ_{t−1})`, with τ = days to the future's expiry. |
| D-14 | **L** | L `FuturesArm` ORB15 L134-151; `manage` L242-245 | The range is built from minute last-trades, not high/low; the stop uses `u.fut()` without a freshness or contract check. | | Use minute high/low; check freshness and contract on the stop quote. |
| D-15 | **L** | L `Lab.fiiFrom` L42-50 | No look-ahead (`session_date < day`), but no check that the newest row is the previous session: a missed nightly fetch silently uses older data. | | Require `max(session_date) = previous session`, else null (no trade). |
| D-16 | **L** | L `OptionSellArm.wall` L171-186 | OI is not freshness-checked, and the wall is limited to the ±20 band (often the band edge). | | Use the published OI snapshot time; skip when the wall is at the band edge. |
| D-17 | **L** | L `reprice` L434-452, `mark` L216, `endDay` L344-351, `finishClose` | Max loss after an adjustment ignores realised P&L; marks omit closed-leg exit costs; all option legs settle on the structure's expiry; a re-centre counts as two trades in streaks. | | Latent today. Fix together with D-06. |
| D-18 | **L** | `SessionRunner.startLabAlongside` ~L1224-1263 | Lab start-up (Hikari init, DB reads) runs on the session thread, with up to 30 s blocking if the DB is slow; only `RuntimeException` is caught. | Only when `autotrade.lab.enabled=true` (default false). | Start the lab on its own thread after the session is up; catch `Throwable`. |
| D-19 | **L** | `lab.v1.yaml` L70 | The comment still says "futures delta hedge" (the code uses a long option). | | Comment-only, in v2. |

Checked and correct (both reviewers): strike rounding and refusal when a strike is missing; expiry from the captured chain
(no hard-coded weekdays); holidays; 2026 cost rates and every place costs are charged (no double count, short ITM pays
nothing at settlement, long ITM pays 0.15 % exercise STT); `maxLossPts` exact for piecewise-linear payoffs; no naked
short is possible even transiently (open, `addLeg`, `closeLeg`, roll order); no look-ahead (`runMinute` runs before
the triggering event is applied, settlement read at or after 15:30, FII from the prior day, basis percentile from history);
PoolGuard daily/weekly/hard-stop accounting in replay; isolation from option buying (non-blocking FAIL-overflow queue
after the session branches, own thread, own 2-connection pool, flag default off, V79 touches only schema `lab`, no
broker path).

---

## 4. Strategy-by-strategy

| Arm | Evidence (corrected where D-01 applies) | Why it fails / what it is | Verdict |
|---|---|---|---|
| `if-w2-sl15` | 151 cycles +₹81 K, t 0.67; H +₹10.8 K PF 1.08; 2026 −₹8.7 K; SENSEX −₹9.4 K | A short ATM weekly straddle with 2 % wings held to expiry (D-04). Gross VRP about ₹900 a cycle, costs about ₹320, σ about ₹9.8 K: a 0.06-Sharpe bet. Losses cluster in trending weeks (moves > 2 % in 22 % of cycles). | **Unproven; hold-out FAIL after correction.** Keep in the virtual book only as a measurement. |
| `if-w2-sl20` (A-848 tracker) | A-847 corrected about 0; lab 9 cycles = tracker | The 50 % TP truncates the right tail (the fly's few big expiry wins); `2C > W`, so the stop is inert. | FAIL. |
| `if-w2-sl15-recenter` | lab −₹4.4 K / 9 (untested, in-sample) | Two extra 4-leg round trips (about ₹600 + spreads) to chase a move that is as likely to revert. | No evidence. |
| `if-w2-sl15-hedge` | void (D-06) | Results invalid until D-06 is fixed. | No evidence. |
| `ccs-k1-w05` | +₹32 K / 143, DSR 0.02 | Short call skew premium exists but is about 1 SD of noise; settlement proxy (D-01) affects every expiry exit. | FAIL. |
| `pcs-k1-w05` | −₹83 K / 147 | 2024–26 Indian index drift was up, and downside gaps hit put spreads at full width; gross is negative before costs. | FAIL. |
| `ic-k1-w2`, `ic-k1-w2-adj` | A-512, A-196/197 | Same VRP as the fly, less credit, same tail; the adjustment adds costs. | FAIL. |
| `exp-fly-w1` | A-292/293/515 | Expiry-day theta was arbitraged away in 2026; CAS 2.0 changed the settlement mechanics; needs about 30 new expiries. | FAIL (re-test only after 30 CAS 2.0 expiries, with D-01 fixed). |
| `oi-wall-*` | A-495, A-769 | Walls break 61 % of the time; OI is a lagging, band-limited statistic (D-16). | FAIL. |
| Futures F1–F5 | A-846: all negative, PF 0.35–0.69 | Round-trip cost about ₹1,120 a lot (2026 STT 0.05 % on sells) vs gross edges of ₹0–200. Intraday index futures signals of this kind have no edge after costs. | FAIL, closed. |
| `fut-basis-follow` | +₹1.38 L / 161, DSR 0.12, CI includes 0 | Not carry-normalised (D-13); 161 trades. | FAIL (watch only). |
| `fut-trend-60` | A-851: SR 0.52–0.56, DSR 0.61–0.69, edge pre-2015, max DD about ₹5.3 L a lot | About buy-and-hold after carry; DD beyond the pool's 15 % hard stop at 1 lot. | FAIL, OFF. |

---

## 5. Corrected formulas (exact)

Notation: legs i with sign s_i (−1 short, +1 long), quantity q = lot × lots; bid b_i, ask a_i; W = wing width; C0 = entry credit.

- Entry credit (points): `C0 = Σ_{short} b_i − Σ_{long} a_i`, all legs' quotes within 10 s of each other (D-10).
- Cost to close (points): `V = Σ_{short} a_i − Σ_{long} b̃_i`, where `b̃_i = b_i` if fresh, else **0** (D-03).
- Open P&L (₹): `PnL = (C_exits − V)·q − Σ entry costs − Σ closed-leg exit costs`, with `C_exits` = C0 + realised net
  credit of rolled legs only (hedge debits are excluded and tracked as their own P&L; D-06).
- Credit-multiple stop (current arm, unchanged): `V ≥ m·C0`. Risk-fraction stop (for a future arm): `V − C0 ≥ k·(W − C0)`.
- Settlement: `FSP` per D-01; leg payoff `max(0, FSP − K)` (CE) / `max(0, K − FSP)` (PE); exercise STT
  `0.0015·intrinsic·q` on long ITM legs only.
- Max loss (₹) of a fly: `(W − C0)·q + entry costs + exit costs (estimate: entry costs)`; must be ≤ ₹25,000.
- Costs per leg order (2026): brokerage 30; exchange `0.0003553·T` (NSE options), `0.000325·T` (BSE options),
  `0.0000173·T` (NSE futures), 0 (BSE futures); SEBI `1e-6·T`; GST `0.18·(brokerage + exchange + SEBI)`; STT
  `0.0015·T` options sold, `0.0005·T` futures sold; stamp `0.00003·T` options bought, `0.00002·T` futures bought;
  T = price × q. (Verified matching in `LabCosts`.)
- Basis signal: `Δb_t = (F−S)_t − (F−S)_{t−1}·τ_t/τ_{t−1}` (D-13).
- Evidence test for promotion: one-sided `t = mean/(sd/√n) ≥ 1.65` on cycle nets, `PF ≥ 1.2`, `net > 0 at 2× costs`, DSR
  computed with N = all variants of the family ever tried.

---

## 6. Revised technical specification (implementation-ready, NOT started)

Scope is the lab module only; nothing in option buying changes. Each item is additive and behind `autotrade.lab.enabled`.

1. **Settlement service** (D-01): table `lab.settlement(und, expiry, price, source, loaded_at)` in a new migration
   (**V80**, the next free number). Loader: after 15:45 read the day's official close from `md.index_tick` (expiries before
   7 Dec) or the bhavcopy FSP (from 7 Dec). Engine books `EXPIRY` only with a row present; otherwise `SETTLEMENT_PENDING`
   with a provisional mark, finalised by the next session's `startDay`. Research scripts read the same table.
2. **Missing-leg valuation** (D-03): `optionValueToClose` gets a conservative mode (missing long = 0). `manage` uses it for
   SL/A1. `Ctx.close` closes the quotable legs and leaves an unquotable OTM long to expire (logged `LONG_LEFT_TO_EXPIRE`).
3. **Capture pinning** (D-03, D-07): the own-capture subscription adds the strikes of open lab structures and the next
   weekly series. Additive list; the buying engine's subscription set is unchanged (regression gate below).
4. **Restart marks** (D-05), **hedge credit** (D-06), **state scoping** (D-12): as in the register.
5. **Fill realism** (D-10): leg-synchrony check; bid/ask size columns in the capture; one-tick slippage until size exists.
6. **Guard** (D-11): CUSUM alongside the SPRT; report both.
7. **Config**: `lab.v2.yaml` (new file; v1 untouched) with the same arms, plus `settlement: official`. No rule of any frozen
   arm changes. New exit shapes (D-04) are new arms with new IDs and new registrations.

---

## 7. Tests

Unit:
- `settlementUsesOfficialCloseBefore7Dec` / `settlementPendingUntilFspLoadedFrom7Dec` / `noExpiryBookedWithoutSettlement`.
- `missingLongWingValuedAtZeroTriggersStop` (rebuild the 3 Nov NIFTY case: 22150 PE absent, shorts' ask rising).
- `closeWithUnquotableLongLeavesItToExpireAndNeverNaked`.
- `hedgeDebitDoesNotTightenStop` (C0 = 300, m = 1.5, hedge 150: no SL at V = 400).
- `flyStopReachability`: for C0/W ≥ 1/m, warn `STOP_UNREACHABLE` at entry.
- `restartKeepsDayStartEquity` (3 open flies, new engine, empty MarketState: `engineDayStart` = yesterday's marks).
- `stateScopedByRun` (version bump with open structures: refused start).
- `basisCarryNormalised` (Friday → Monday with zero real change gives Δb ≈ 0).
- `fiiRequiresPreviousSession`.
- Cost table: one golden test per instrument class with hand-computed rupees.

Integration (Testcontainers TimescaleDB): V80 applies after V79; the settlement loader inserts from a fixture bhavcopy;
the lab restart path with persisted `lastMark`.

Replay:
- 48 tick days, `lab-replay --lab-store=memory` with v2. Report per arm: cycles, settlement source per expiry, and any
  `SETTLEMENT_PENDING`.
- **Regression gate (unchanged rule):** PAPER-1 48 days identical to the Phase 1 baseline (₹98,70,807), with the lab off
  and with it on.

Stress:
- Gap ±3 % at 09:15 with three flies open (A1, pool daily kill, stop at the opening spread).
- A wing missing for a whole session.
- Feed stops mid-day then restarts.
- DB down at lab start-up (session must not block).
- 200 K-event queue overflow (lab drops, session unaffected).
- Expiry day with no 15:00–15:30 index ticks.

---

## 8. Promotion and demotion framework

States: RESEARCH → SHADOW_LAB (virtual) → CANDIDATE (virtual, pool-sized) → PAPER account → LIVE (only on the account
holder's written word, outside this document).

- **RESEARCH → SHADOW_LAB**: registered hypothesis, code-verified rule, bid/ask replay with D-01 settlement.
- **SHADOW_LAB → CANDIDATE**: passes the D-02 gate on a hold-out read once: t ≥ 1.65, PF ≥ 1.2, > 0 at 2× costs, DSR ≥ 0.9
  with the family's full trial count, worst cycle ≥ −₹25 K, no single cycle > 25 % of net, ≥ 40 cycles.
- **CANDIDATE → PAPER account**: ≥ 30 forward cycles; forward mean inside the backtest CI; no D-class defect open; pool
  limits never breached; the regression gate holds.
- **PAPER → LIVE**: not decided here. It needs the account holder, tax and supervision acknowledgements, auto-square-off,
  multi-leg restart recovery (Phase 0 pre-live list), and broker margin checks (D-09).
- **Demotion (automatic, pause only)**: drawdown > 1.5 × backtest worst; 6 losing cycles in a row (selling) / 8 days
  (futures); CUSUM alarm; any D-class defect found in the arm's path. Un-pause is manual.

Today, under this framework: `if-w2-sl15` is **SHADOW_LAB** (the corrected hold-out fails the gate). It should be
relabelled from CANDIDATE in v2. That is a label change on a new config file, not a rule change, and it needs your word.

---

## 9. Live-deployment readiness

| Area | State |
|---|---|
| Edge | None demonstrated in any selling or futures arm. |
| Settlement | Wrong (D-01). |
| Exits under stress | Blind when a wing leaves the band (D-03). |
| Restart (live) | Pool day-start wrong (D-05). |
| Margin | Unchecked estimate (D-09). |
| Broker path | None (correct for PAPER; would have to be built for live). |
| Isolation from buying | Verified at code level; flag off; regression gate defined. |
| Verdict | **NOT READY**. No arm qualifies for promotion. |

---

## 10. Recommendations (no curve-fitting)

1. Fix D-01, D-03, D-05, D-06 and D-12 in the lab (code only, no rule change) before any further lab run, then re-run the
   48 tick days once for the record (in-sample, descriptive).
2. Correct the ledger: A-850 → FAIL after the settlement correction (amendment row, numbers in §2). Re-settle A-847 E1
   arms and A-848 the same way and record the deltas.
3. Relabel `if-w2-sl15` to SHADOW_LAB in a new `lab.v2.yaml` (your word needed). Keep the A-848 nightly tracker; read it at
   30 cycles as planned. Expect it to be inconclusive (§2).
4. Do not tune stops, wings or entry days on the existing data: the fly family's hold-out is spent. Any new selling
   idea needs a new data window (forward capture) and the D-02 gate.
5. At ₹25 L and about ₹600/cycle/lot at best, even a real edge of this size is ≈ ₹1.2 L/yr on 2 lots with ₹1.6 L
   drawdowns. Capital and research time are better spent elsewhere until a structurally different selling hypothesis
   (e.g. event-vol crush with the events calendar, which the capture cannot test yet) is registered.

---

## Appendix A — files and lines referenced (line numbers at cc25ef9d; ± a few lines)

`lab/src/main/java/com/autotrade/lab/`: `LabEngine.java` (settlement L419-431, startDay L144-206, mark L213-221, runMinute
L262-311, endDay L329-384, Ctx.open L584-640, fillClose ~L506, close L669-679); `Structure.java` (creditForExits L164-173,
optionValueToClose L176-189, fresh L251-256, MAX_QUOTE_AGE L27); `arms/OptionSellArm.java` (onMinute L72-108, build
L122-170, manage L189-238, hedge L294-330); `arms/FuturesArm.java` (signal L100-196, enter L208-235, manage L237-258);
`ArmGuard.java` (onClosed L56-86); `PoolGuard.java` (newDay L78-95, refuse L170-213); `LabCosts.java`; `Lab.java`
(fiiFrom L42-50, settlementFrom L56-63); `JdbcLabStore.java` (scope L43-63); `config/lab/lab.v1.yaml`;
`app-trading-core/.../SessionRunner.java` (~L1224-1300). Research: `.local/a849/fly_grid.py` (settle_mean, outcomes,
bar/tick cycle builders, gates), `.local/a847/screen_sync.py`, `.local/a846/screen.py` (participant OI uses prior
sessions: no look-ahead), `.local/a851/screen.py`.

## Appendix B — how the audit numbers were produced

- Cycle statistics: one row per (set, und, entry, expiry) of `W2.0_n4_t-_s1.5_f0` from `.local/a849/trades*.csv`;
  bootstrap 4–5 K resamples; PSR/DSR per Bailey–López de Prado with N = 360.
- Settlement correction: for each EXPIRY cycle, spot = last index close before 10:00 on the entry day (09:50–09:59 for
  ticks), ATM and W as the script, `Δnet = −[min(|FSP−ATM|, W) − min(|proxy−ATM|, W)]·lot`, FSP = Upstox daily close
  (pre-7 Dec), lot from the bar file's lot_size.
- Proxy vs official: 105 NIFTY / 104 SENSEX expiries 2024-10 → 2026-11, bars mean 15:00–15:29 vs the daily close;
  own-capture check that the last index print equals the daily close on 29 Sep, 6 Oct, 13 Oct 2026.
- Band blindness: `min1/option/2026-11-02.parquet` and `2026-11-03.parquet`: NIFTY 2026-11-03 strikes 22,250–24,250 and
  22,600–24,600; 22150 PE absent.
- Skip bias: W2 n4 cycles in D/V/H with vs without a taken trade, |official expiry close − entry 10:00 spot|.

## Addendum, 9 Dec 2026 23:00: five lab defects fixed (D-01, D-03, D-05, D-06, D-12)

Fixed on `feature/paper-lab` (not committed), as the account holder approved. Design-doc §7 has the detail. One
change from §8: the settlement table was added to V79, not to a new V80. V79 has never been applied to any database, and
main keeps V80 as its next free number. 27 lab tests pass (20 engine, 2 exit rule, 5 Testcontainers ITs).

**48-day lab replay after the fixes** (`.local/lab/replay-v1d-auditfix-mem.log`; before: `.local/lab/pre-audit-fix/`).
In-sample and descriptive, 8–9 cycles per arm. This is not evidence for any arm.

| Arm | Before | After | What moved |
|---|---|---|---|
| if-w2-sl15 (CANDIDATE) | 9 closed, +15,791 | 8 closed + 1 pending, +16,228 | Settlements: 13 Oct −1,554 (as §3 predicted), 27 Oct −561, 17 Nov +1,318, 1 Dec +5,269, SENSEX 19 Nov −1,809, 3 Dec −277. 3 Nov now stops (−9,961), where a missing wing had hidden the stop and it expired at −10,325. 8 Dec waits for the CAS 2.0 FSP (it was +2,314 on the proxy). |
| if-w2-sl20 (= A-848) | +17,930 | +30,084 | One cycle: SENSEX 19 Nov now takes its 50 % profit (+10,740) instead of expiring at −4,295. The unquoted wing had hidden the take. |
| if-w2-sl15-hedge | −2,763 | +2,222 | The same settlement and stop changes. |
| if-w2-sl15-recenter | −6,348 | +5,775 | A2 now fires on SENSEX (it was blind to the far wing): 14 closed; the arm is paused after 6 losses in a row. |
| futures arms | unchanged | unchanged | No option legs. |

Events: 7 × SETTLEMENT_PENDING (all on NIFTY 8 Dec, the first CAS 2.0 expiry in the data), 13 × LEG_LEFT_AT_ZERO,
5 × CLOSE_DEFERRED (an unquoted short, correctly not filled), 0 errors.
