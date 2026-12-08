# Regime Phase 0 — observational regime snapshots

Status: built on `feature/regime-phase0` (from main bd8f13f1), not merged, not deployed, off by default.
Scope: observe and store market state. Nothing here gates, sizes, blocks, reorders or changes any trade.
Phase 1 (forecast kill test) and anything after it need separate approval.

## 1. Requirement → implementation checklist

| # | Requirement | Existing class / table | Change | Migration | Test | Can it affect trading? |
|---|---|---|---|---|---|---|
| 1 | Deterministic, point-in-time regime state | `FeatureEngine` → `FeatureSnapshot` (built only from events before its time) | new `features/.../regime/RegimeTracker` (pure; reads the immutable snapshot and its own state) + `RegimeSnapshot` record | none | `RegimeTrackerTest`: same input → same output; a later or different future never changes an earlier output | No: nothing reads its output except the writer |
| 2 | Same code live and replay | `TradingSession.onSnapshot` (one path for PAPER_LIVE and PAPER_REPLAY) | `observeRegime()` called after `lastSnapshots.put`, before chart lines / strategies; wrapped in try/catch | none | replay ON vs OFF (section 5) | No: returns nothing; exceptions logged and swallowed |
| 3 | Persist versioned snapshots | — | new table `trade.regime_snapshot` (PK session_id, underlying, obs_time), `feature_version` = `regime-features-v1`, `features_hash` | **V75** (additive, idempotent) | `RegimePersistenceIT` | No |
| 4 | Not on the critical path | `SnapshotWriter` (sync COPY) as precedent | new `RegimeWriter`: bounded queue (20,000), own daemon thread, batches of 200, 30 s query timeout, `on conflict do nothing`; `close()` waits at most 60 s in all and counts anything left as dropped | none | `RegimeWriterTest`: `add` never blocks or throws; DB down → counted `failed`; full queue → counted `dropped`; written + dropped + failed = rows offered | No: `add` = `queue.offer`. It does share the trading DB pool (one connection per batch, ~2 rows a minute live) |
| 5 | Link decisions to snapshots | `trade.candidate` (every entry / add request, approved or refused) in PAPER-1, SIGNAL-1 (its own writer and rows) and replays | new nullable column `regime_at`; join key (session_id, underlying, regime_at); a minute whose snapshot failed removes the link (never an older minute's) | V75 | `RegimePersistenceIT` (linked, unlinked, and column missing → candidate still recorded without the link) | No: when off, the insert is byte-for-byte the pre-V75 statement; when on and the column is missing, it falls back to that statement |
| 6 | Off unless asked | `SessionRunner` reads Spring properties | `autotrade.trading.regime-snapshots=true` (default false) creates the writers and closes them at session end (also when the session fails to start) | none | replay ON vs OFF | No |
| 7 | GEX labelled as a proxy | `OptionsFeatures.gexShare` (A-471, naive convention: dealers long calls / short puts) | stored as `gex_proxy` with the convention in the column comment | V75 | — | No |
| 8 | Missing / stale data never fabricated | snapshot ages (`secondsSinceSpot/Option`, `secondsSinceVix`) | NaN → SQL null; `quality` = MISSING / STALE / WARMUP / OK | V75 | `RegimeTrackerTest.staleAndMissingInputsAreMarkedNotFilled` | No |
| 9 | No strategy, risk or config change | `config/strategy`, `config/risk` | none | — | `git diff main -- config` is empty | No |

Not done in Phase 0 (by design): regime labels or thresholds (Phase 1, fitted on 2024–25 bars only), `exec.signal_decision`
columns (SIGNAL-1's followers; reachable through its session's candidates and time), any UI.

## 2. Features (regime-features-v1)

Observation: the feature snapshot of each IST minute from 09:16 to 15:30 (features `interval_sec: 60`: one snapshot a minute
on the grid, so 375 a day per underlying). Bars: the engine closes the one-minute spot bar that ended at M:00 before it takes
the M:00 snapshot, so each observation appends the true tick OHLC of the minute that just ended
(`structure.lastMinuteHigh / Low / Close`): the windows end at the latest completed minute, no lag. A minute with no spot tick
(spot 60 s or older) adds no bar and is counted in `gap_minutes_60`; a gap is never filled with a repeated price, so a window
"of 30 bars" spans 30 + gap minutes.

| Column | Formula | Units | Lookback / warm-up | Missing |
|---|---|---|---|---|
| er30, er60 | \|close_t − close_{t−n}\| / Σ\|close_i − close_{i−1}\| over the last n bars | 0..1 | n + 1 bars | NaN (also when the path is flat) |
| adx30, adx60 | Wilder ADX, period n, on the 1-min tick bars (TR, ±DM smoothed from the first n's sum; ADX seeded with the mean of the first n DX). **Scale: period 30/60 on 1-min bars reads far lower than textbook ADX(14) on daily bars (7 Dec: 3–9); "25 = trend" does not apply, Phase 1 sets its own cut-offs** | 0..100 | 2n bars | NaN |
| move30_atr | (close_t − close_{t−30}) / ATR3m | ATR3m | 31 bars | NaN without ATR3m |
| day_move_atr | (spot − day open) / ATR3m | ATR3m | — | NaN |
| rv30 | sample stdev of the last 30 one-minute log returns × √(252 × 375). (`VolatilityFeatures.realizedVol` is a different, configured window: they need not match) | annualised fraction | 31 bars | NaN |
| vix | India VIX from the snapshot | points | — | NaN |
| vix_change_open_pct | (vix / first VIX seen from 09:16 − 1) × 100 | % | first VIX of the day | NaN |
| vix_change_prev_close_pts | `VolatilityFeatures.vixChangeDay` (vix − previous daily close) | points | — | NaN |
| rv30_vs_vix | rv30 / (vix / 100) | ratio | as rv30 | NaN |
| prev_day_range_pct | (PDH − PDL) / previous close × 100 | % | — | NaN |
| day_range_vs_expected | `RegimeFeatures.dayRangeVsExpected` | ratio | — | NaN |
| dte_trading_days, minutes_to_expiry_close, expiry_day | `RegimeFeatures`; all null when the snapshot names no expiry | days, min | — | null |
| straddle_mid | ATM call mid + put mid, only when both legs are the same strike | premium | — | NaN |
| straddle_pct_of_spot | straddle_mid / spot × 100 (the ATM straddle as a % of spot, comparable when the ATM strike rolls). **Raw: not split into spot, IV and time effects** | % | — | NaN |
| straddle_spread_pct | max(ATM call, put spread %) | % | — | NaN |
| gex_proxy | `OptionsFeatures.gexShare`: (Σ call OI·γ − Σ put OI·γ) / (Σ call OI·γ + Σ put OI·γ), ATM ± 10, **naive convention, not measured dealer positioning** | −1..1 | recomputed once a minute upstream | NaN |
| spot_vs_open_pct | (spot / open − 1) × 100 | % | — | NaN |
| dist_pdh_atr, dist_pdl_atr | `StructureFeatures` | ATR3m | — | NaN |
| dist_vwap_proxy_atr | `StructureFeatures.distVwapAtr` (spot VWAP proxy) | ATR3m | — | NaN |

Quality order: MISSING (spot, ATR3m or open unknown) > STALE (spot older than 60 s or options older than 120 s) >
WARMUP (fewer than 120 completed bars) > OK. `data_watermark` = obs_time − spot age (null when the age is unknown).
`gap_minutes_60` = observed minutes among the last 60 with no spot tick; quality stays OK after a gap ends, so filter on it.

## 3. Turning it on (only on the user's word)

Add `--autotrade.trading.regime-snapshots=true` (or `AUTOTRADE_TRADING_REGIME_SNAPSHOTS=true`) to the trading-core
command. Needs V75 applied (Flyway does it on a normal start; the Mac dev DB got the same idempotent DDL by hand on
8 Dec for the replay check).

## 4. Rollback

Turn the property off (or remove it). The table and the nullable column stay and are unused; with the property off the
candidate insert is the pre-V75 statement. No data migration needed.

## 5. Verification

8 Dec 2026, after the review fixes: image `autotrade-trading-core:regime0b-local` (this branch), live set + paper-risk v74,
own-capture ticks, property OFF vs ON on the same image, `.local/regime0/`. Every column of every row compared except ids
and regime_at:

| Day | decision | candidate | rejection | orders | position | rows that differ | net (both) |
|---|---|---|---|---|---|---|---|
| 1 Dec (NIFTY expiry) | 6,160 | 6 | 3 | 19 | 3 | 0 | +22,460 |
| 3 Dec (SENSEX expiry) | 6,160 | 10 | 1 | 40 | 7 | 0 | −2,15,973 |
| 4 Dec | 6,160 | 6 | 1 | 23 | 5 | 0 | −1,24,582 |
| 7 Dec | 6,160 | 11 | 1 | 44 | 10 | 0 | −86,852 |

ON each day: 750 regime rows (512 OK, 238 WARMUP; 0 gaps), written 750 / dropped 0 / failed 0; every candidate linked to
the snapshot of its own minute; expiry_day true only for the index expiring that day. Not covered by a replay: the signal
source (SIGNAL-1 runs alongside only live), so its wiring is checked by reading only.

All 47 own-capture tick days (28 Sep – 7 Dec), 8 Dec, after merging main fd3a3c87: BASE = image built from fd3a3c87
(the code GCP runs, no Phase 0) vs ON = fd3a3c87 + Phase 0 (06104030) with the property ON; live set (chart-line excluded),
paper-risk v78, features v15, Rs 5 L, `.local/regime1/` (`cmp-result.txt`). On every day: 6,160 decisions, 0 differing rows
in decision / candidate / rejection / orders / position; net +95,91,155 on both; every ON candidate linked to a stored
snapshot, BASE wrote none; 750 snapshot rows a day (512 OK). Only non-OK/WARMUP rows: 20 Nov 09:16–09:17, both indices
STALE because the first option quote arrived after 09:17 (correct).

Mac deploy (8 Dec, user: "deploy and test only in local don't touch GCP"): Mac DB got V72–V74 by hand (V75 already),
8095 serve + 8096 execution on 06104030-local. The Mac runs no live session (serve mode), so it produces no live
snapshots; GCP is unchanged (fd3a3c87, property absent).

Tests: `RegimeTrackerTest` 12 (hand-computed ER, RV and ADX; production cadence; gaps; look-ahead; session rollover; stale /
missing; expiry unknown), `RegimeWriterTest` 3 (database down, full queue, closed writer; written + dropped + failed = rows
offered), `RegimePersistenceIT` 1 (rows, NaN → null, repeated minute not counted, candidate link, column missing → candidate
kept). Not tested at `TradingSession` level (no harness exists): that a tracker exception never reaches a decision rests on the
try/catch and the four replays above.

Latency: the tracker does O(bars) arithmetic once a minute per underlying (≤ 375 bars); the writer's `add` is a
non-blocking `offer`. ON and OFF replays of 6.7–7.4 M events finished within seconds of each other.

Migration number: V75 is the next free number on main (V74). Uncommitted branches that still need numbers
(exit-engine's V69/V70, unified-account-plan, news V66/V67) must take V76+ when they merge.
