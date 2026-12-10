# Phase 1 — Existing application audit (options buying), frozen baseline

**Date:** Wed 9 Dec 2026. **Mode:** read-only. No code, config, account or PAPER-1 setting was changed.
**Baseline:** tag `baseline/phase1-2026-12-09` = local `main` **d9faa958** (account holder: "Yes, use d9faa958"). Local tag,
not pushed. Checked out read-only at `../auto-trade-baseline`.
**Replay image:** `autotrade-trading-core:baseline-d9faa958`, jar sha256 `8b942882…62c8f108`, built from the tag with
`mvn -q -DskipTests -pl app-trading-core -am clean package` (setup in `.local/phase1-baseline/`).
**Method:** two read-only code audits of the tagged tree (decision path; execution and data), with the key claims
re-checked by hand, plus earlier recorded ledger results. File references are relative to the tagged tree.

---

## 1. Frozen baseline replay — DONE (9 Dec 12:2x–13:25 IST, user: "you can replays now")

- **Set:** PAPER-1 frozen live set: etr-v1, mac-v53, obc-v31, wbr-v47, sbr-v28, mco-v8t4, obc-v31lvoirhe, swr-v15h
  (chart-line is manual and does not replay).
- **Inputs:** own-capture tick days only (48 days, 28 Sep – 8 Dec 2026). Equity fixed at ₹5 L each day (not chained),
  paper-risk v78, features v15, exchange files v3 + v4 by date, NIFTY + SENSEX.
- **Cross-check:** the same arguments ran on 8 Dec for the CAS 2.0 check (image cas2-local). The baseline should match
  those sessions day by day. Any difference will be reported, not explained away.
- **Results (MEASURED, `.local/phase1-baseline/progress.txt`, replay sessions 60220–60267):**

| Measure | Value |
|---|---|
| Days replayed | 48 of 48; every day reconciled, no position left open |
| Net (₹5 L each day, not chained) | **+₹98.71 L**; 224 positions, 117 won |
| Halves | 28 Sep – 2 Nov (24 days) +₹71.42 L; 3 Nov – 8 Dec (24 days) +₹27.29 L |
| Since 6 Nov (21 days) | +₹24.88 L |
| Day count | 34 winning, 14 losing; best +₹13.41 L (15 Oct), worst −₹2.16 L (3 Dec) |
| Concentration | best three days = +₹33.56 L (34 % of the total) |
| Max drawdown (sum of days) | −₹5.56 L |
| Modelled costs | ₹1.17 L (costs file v2; see risk 14) |
| Kill switches | account kill on 27 Oct and 19 Nov (same in the reference runs) |

- **Cross-check: IDENTICAL.** Every day's net and position count equals the 8 Dec CAS 2.0 sessions (47 days, +₹95.91 L)
  plus the 8 Dec V4LIST session (+₹2.80 L): same total to the rupee. Replays of the tagged baseline are deterministic,
  so Phase 7 can use this per-day table as the exact regression reference.

Caveat carried forward: these 48 days were used to choose the current set (A-833), so the figure is **in-sample**. It is
the regression reference for Phase 7, not evidence of edge.

## 2. What is already known about the buying engine's edge (RECORDED, not re-run)

| Evidence | Result |
|---|---|
| A-743: live set on 434 bar days (Oct 2024 – Sep 2026) | PF 1.15; median day −3.9 %; 61 % of days lose; best 10 days = 169 % of the total; latest year PF 1.02; at the size it ran at, compounding goes to 0; growth-optimal ≈ 0.19× that size |
| A-833: live PAPER-1, 30 sessions to 4 Dec | +₹0.31 L live vs +₹34.6 L for a replay of the current set on the same days; ~90 % of the gap is set churn chosen on the tick days |
| PAPER-1 freeze | 30 sessions from 8 Dec (~19 Jan 2027) to build a clean forward record |

**Verdict for Phase 1:** the buying engine is **not shown to be profitable out of sample**. It stays as it is (the
account holder's instruction and the freeze). The forward record to ~19 Jan is the arbiter.

---

## 3. Architecture

**Stack:** Java 21, Spring Boot, Maven multi-module; React/TypeScript UI; PostgreSQL + TimescaleDB (`autotrade-postgres`);
Flyway (latest V75); Docker Compose on the Mac and on GCP.

**Dependency direction** (bottom up; no cycles):
`platform-core` (event records, MarketTime, source ports) → `instrument-master`, `marketdata-store` (md.* capture, replay
reader/cache, migrations) → `marketdata-source-zt` (zt-tiger-v2, read-only) → `marketdata-live` (feeds) ;
`features` (FeatureEngine) → `strategy-api` (Strategy, OrderIntent, PositionView) → `strategy-ecr`, `strategy-egb`
(implementations via ServiceLoader) ; `risk`, `execution-sim` (costs, fills), `broker-paper` → `oms` (OrderManager) →
`execution` (followers, broker venues, live kill switches) → `app-trading-core` (SessionRunner, TradingSession).
`app-execution` is a separate service (port 8096) for real broker accounts.

**No event bus.** One session processes events as synchronous callbacks on one thread under one lock. Ports:
`LiveFeed`, `SessionEventSource`, `SessionHistory`, `BrokerGateway`, `StrategyProvider`, `OmsListener`.

**Session flow** (`SessionRunner` `--mode=auto|replay` → `TradingSession.run`):
feed event → `ContractResolver` → `OrderManager.observe` (quotes, timers) → `FeatureEngine` (60 s snapshot grid) →
each strategy's `decide(snapshot, positionView)` in file order (= capital priority) → `act` (gates, contract, budget
sizing) → `RiskEngine.checkEntry` → OMS orders → `PaperBroker` fills → `TradeStore`.

**Live copy path:** on GCP a second session, SIGNAL-1, records `exec.signal_decision`; `FanOut` → `exec.trade_intent` per
follower → `ExecutionLoop` (1 s tick; per-account lane with a Postgres advisory-lock lease) → `FollowerSimulator`
(follower-risk sizing, daily-loss stop) → `BrokerVenue` + `LiveGuard` (slicing at freeze quantity, tags) → broker.

## 4. Strategies (frozen live set)

All buy one leg (CE or PE), at the money, nearest weekly expiry, NIFTY and SENSEX, flat by 15:15 at the latest.

| Strategy | Entry | Exit | Days |
|---|---|---|---|
| expiry-trend-rider v1 | 11:00–14:30 new day extreme beyond opening range + breadth, OI, IV; up to 3 adds | 3-min close back past swing; 40 % premium stop | expiry day only |
| ma-cross v53 | 09:30–14:30 EMA9/20 cross, swing stop ≤ 3 ATR(3m) | target max(2R, 4 ATR); 60-min time stop; early fail −7.5 % at 15 min; 25 % premium stop | not on the index's expiry day |
| ma-cross-open v8t4 | 09:30–10:21 cross of carried EMAs | 3-min structure hold; early fail; 25 % stop | not on expiry day |
| oi-burst-cross v31 | 09:21–11:01 EMA20 side + 3-min ATM±2 OI flow share | structure stop → 2 ATR; ATR trail; counter-burst; 50 % stop | all days |
| oi-burst-cross v31lvoirhe | 09:16–09:25 per-print burst, ≤ 2 a day | 2 ATR / structure; OI turn; 50 % stop | all days, low priority |
| wall-break-rider v47 | 10:30–14:30 OI wall unwinding toward price | swing break; wall lost; peak trail; 40 % stop | expiry day only |
| session-break-retest v28 | 09:30–14:31 5-min break of a key line, retest ≤ 30 min | line stop; level reject/reclaim; 90 % stop | all days, low priority |
| sweep-reclaim v15h | 10:20–14:30 sweep of last hour's high/low, reclaim, retest | sweep ±0.25 ATR; breakeven at 1R; 25 % stop | all days, low priority |
| chart-line v1 (manual) | owner-drawn lines on the index | safety stop; target | NIFTY, SENSEX |

## 5. Risk (paper-risk v78)

Equity-based capital (₹5 L + realised PAPER_LIVE net since 7 Oct). Daily loss 22 % of equity → ACCOUNT kill switch.
No new entries after 15:00 (but see risk 1). Max 4 open positions, 400 lots per underlying, premium in use ≤ capital,
20 orders/min, feed age 5 s, spread 1.5 %. RVOL boost 1.5×. Low-priority strategies keep 50 % of capital free and can be
pre-empted. Square-off 15:36. `max_loss_per_trade` and delta-risk caps are **off** in v78.

## 6. Execution and fills

- **Paper fills cross the book** (not LTP): entry limit at ask + max(4 ticks, pct); exit at bid − max(4 ticks, 1 %),
  re-priced every 2 s, then bid × 0.95. Premium stop = stop-limit on LTP, limit 5 % below. PaperBroker: 250 ms latency,
  walks visible depth, partial fills. **No queue position; depth refills every tick; 0 bps adverse** → optimistic.
- **Costs** (`india-index-options-costs.v2`): ₹30/order, STT 0.1 % on sales, exchange, SEBI, stamp, GST. No ITM-exercise
  STT; no futures rates.
- **Brokers (LIVE path):** Zerodha and Kotak LIVE; Upstox and Groww DRY_RUN on this commit. LIMIT and stop-limit only,
  MIS (intraday) only, ≤ 20-char tags with lookup-by-tag on unknown outcome, order-book polling (≈ 1 s), reconciliation
  at lease takeover + every 30 s + end-of-day ledger. Kill switches: GLOBAL_LIVE, TENANT, ACCOUNT, STRATEGY, INSTRUMENT;
  exits never blocked. Square-off times in `config/brokers/broker-rules.v2.yaml` (Zerodha broker 15:26, ours 15:20).

## 7. Data infrastructure

Upstox v3 WebSocket (full mode, 5-level depth, Greeks, OI) → `LiveCapture` COPY each second → md.* hypertables.
Captured: index, India VIX, **nearest future only**, constituents, options **nearest expiry only, ±20 strikes**
(NIFTY, SENSEX, BANKNIFTY). `CueFetcher` → participant OI + GIFT Nifty. `BarFetcher` → `hist.candle` (options: last 8 days
of each expiry, ±10 steps). Nightly Mac sync + Parquet/DuckDB research copy. zt-tiger-v2 read-only for older sessions
and the opening minutes on replays.

## 8. Strengths

1. Deterministic replay: total event order, event-time clock, config hashes per session, replay cache.
2. Fills that cross the spread on recorded bid/ask, with depth and partial fills.
3. Live safety: tag idempotency, no blind retries, per-account leases, layered kill switches that never block exits,
   reconciliation with escalation, a daily-loss flatten that survives restarts, freeze-quantity slicing.
4. Versioned config for strategies, risk, exchange and brokers; a hypothesis ledger with held-out discipline.
5. Own tick archive with bid/ask growing every day since 28 Sep 2026.

## 9. Weaknesses and technical risks (each confirmed in code; impact not measured unless stated)

| # | Risk | Where | Relevance |
|---|---|---|---|
| 1 | Under exchange v4 (CAS 2.0), v78's `cas_entry_window` 15:20–15:30 lets the risk gate pass entries after the 15:00 cut-off; square-off 15:36 equals v4's order-end 15:36. Strategy windows end ≤ 14:31 so no replayed trade used it. Fix (risk v79) is drafted, not wired (freeze) | RiskEngine.java:40; paper-risk.v78.yaml:84-86 | buying, after freeze |
| 2 | Brokerage is charged per fill, not per order: sliced or partial fills pay ₹30 each | OrderManager.java:711,722 | P&L slightly pessimistic |
| 3 | Expiry settlement costed as a sale with 0.1 % STT, not 0.125 % exercise STT | OrderManager / CostModel | small; matters for selling |
| 4 | Paper fills optimistic: no queue, depth refills each tick, stops on LTP | PaperBroker.java:243-300 | all engines |
| 5 | `ContractResolver` can keep a later-expiry contract seen before the nearest expiry (`putIfAbsent`) | ContractResolver.java:43-47 | rare on own capture (nearest expiry only) |
| 6 | Control flow parses message strings (pre-emption regex, daily-loss text) | TradingSession.java:367,729 | fragile |
| 7 | One OMS, one risk engine, one kill switch, one capital per session; a reconcile mismatch engages GLOBAL | OrderManager.java:771 | **new engines must not share it** |
| 8 | Holiday calendar lists 2026 only; weekend special sessions impossible | nse-bse-sessions.v4; TradingDays.java:68 | needs 2027 file before 1 Jan |
| 9 | Host clock trusted; no NTP/skew check in code | live paths | ops |
| 10 | Secrets: plaintext token files, env vars, a VAPID private key in the DB, default compose passwords locally | BrokerSecrets; V47 | ops |
| 11 | Flyway number gaps (V64, V66/67, V69-71 on other branches), no out-of-order setting | migrations | merges |
| 12 | Replay inputs can drift: newest instrument snapshot ≤ date; zt retention for opening minutes; env-driven caches | InstrumentStore.java:96; OwnCaptureSource | regression gate must pin these |
| 14 | PAPER-1 and replays use `india-index-options-costs.v2` (STT 0.1 % on sold premium) on every 2026 day; the statutory rate is **0.15 % from 1 Apr 2026** (Budget 2026-27). `costs.v4` has it but the engine is not on it: sell-to-close costs are understated by 0.05 % of premium (≈ ₹5 per ₹10 K sold) | application.yml:174 (costs-file v2) | small; switch after the freeze |
| 13 | Very large classes (TradingSession 1,696 lines, OrderManager 1,283) | — | change risk |

## 10. What this means for the new engines (input to Phase 3)

The baseline is **long-only, single-leg, options-only** at every layer:
- `exec.*` tables: `option_side IN ('CE','PE')`, `quantity_open >= 0`, no direction column;
- `LiveGuard` refuses any sale beyond holdings ("never short");
- OMS key strategy|underlying|leg (one position per strategy per underlying); multi-leg exists only as a long straddle
  sent leg by leg without atomicity (FollowerSimulator.java:1199-1210) and a PAPER-only short straddle;
- futures are data only: `PaperBroker` and the OMS act on option ticks only, so a futures order would never fill.

So, consistent with section 1b of the Phase 0 audit ("existing logic stays undisturbed"):
1. Selling and futures run as **separate sessions** with their own account, risk file, OMS instance, kill switch and
   capital (pattern: `startSignalAlongside` / `ShadowRunner`), never in PAPER-1's strategy list.
2. They get **new tables** (signed, multi-leg positions; leg groups) instead of loosening the CE/PE and ≥ 0 constraints
   on tables the buying path uses.
3. Their P&L must stay out of `EquityLedger`'s PAPER-1 sum, and their strategy ids out of SIGNAL-1's published list,
   so buying sizing and the LIVE followers are untouched.
4. The Phase 7 gate replays these 48 days with the new code present (off and on) and requires identical buying trades.
