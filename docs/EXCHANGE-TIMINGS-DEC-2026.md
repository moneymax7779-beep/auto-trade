# Exchange timings from 7 Dec 2026 (CAS 2.0): verification and engine impact

Written 8 Dec 2026. On branch `claude/epic-euclid-ad5987`, the engine now picks the exchange file by session date
(v3 until 6 Dec, v4 from 7 Dec), at the user's "yes". Nothing is committed, deployed or pushed. The risk files v79 and
v5 are drafts: PAPER-1 is frozen until about 19 Jan 2027, so any change for it needs the user's explicit word.

## Verdict

**The reports are right.** SEBI's circular of 15 Oct 2026 changed the cash close, the closing auction, derivatives
hours and expiry settlement, effective **Monday 7 Dec 2026**. The 8 Feb 2027 date applies only to carrying unexecuted
limit and iceberg orders into CAS (para 4.8). Our own capture shows the change on 7 Dec: the NIFTY and SENSEX index
kept trading until 15:30, held 15:30 to ~15:38, then jumped to the auction close. On 4 Dec it held from 15:15.

The one secondary-source claim that is wrong: "expiring contracts stop at 15:40". The circular says **15:30**.

## Sources (primary)

| Document | What it settles | How it was read |
|---|---|---|
| SEBI circular [HO/47/11/11(3)2025-MRD-POD2/I/23843/2026](https://www.sebi.gov.in/sebi_data/attachdocs/oct-2026/1792079571420.pdf), 15 Oct 2026, "Review of certain aspects of the Closing Auction Session, market timings and settlement methodology for derivatives contracts" | All timings (paras 4.2.1-4.2.7), CAS reference price (4.3.1), settlement (4.9.1), effective dates (6.1, 6.2) | All 7 pages, text extracted |
| NSE [FAQ on CAS 2.0 and changes in the Equity Derivatives segment, v1](https://nsearchives.nseindia.com/web/mediaattachment/2026-11/FAQs_for_CM_and_FO_FOR_CAS_2.0_20261109152618.pdf), "Applicable from December 07, 2026", updated 6 Nov 2026 | NSE's session table (Q12), F&O hours table (Q13, Q14), reference price window (Q18, Q20), index computation (Q10), settlement (Q72), derivatives daily close (Q42, Q43). Cites the implementation circulars NSE/CMTR/77355 and NSE/FAOP/77356 of 6 Nov 2026 | All 21 pages, text extracted |
| NSE circular [NSE/CMTR/77754](https://nsearchives.nseindia.com/content/circulars/CMTR77754.pdf), 3 Dec 2026, "Mock trading on Saturday, December 05, 2026 – Go Live of Trading modalities of CAS" | Go-live **7 Dec 2026**. Live-equivalent session-2 table: CTS VWAP window 15:00-15:30; normal market close (CAS and non-CAS) 15:30; reference price / transition 15:30-15:31; CAS open 15:31; market-order restriction 15:36; CAS close 15:40 (random in the last two minutes); closing session 15:50-16:00; trade modification end 16:10. Also cites NSE/CMTR/76963 (16 Oct 2026) and NSE/CMTR/77355 (6 Nov 2026). Nothing in it differs from the table below. | All 6 pages, text extracted |
| BSE notice [20261016-14](https://www.bseindia.com/downloads/UploadDocs/Notices/20261016-14/20261016-14.pdf), 16 Oct 2026 | BSE adopts the SEBI circular and encloses it as the annexure | Read in the browser |
| BSE notice [20261117-35](https://www.bseindia.com/downloads/UploadDocs/Notices/20261117-35/20261117-35.pdf), 17 Nov 2026, "Revised Operating Guidelines of Closing Auction Session in Equity Cash Segment" | BSE's CAS table (section 2A), non-CAS stocks (2B), reference price (3) | Pages 1-3 read in the browser |

Gaps in the source reading:
- **NSE/FAOP/77356 itself was not read.** The PDF URL returns 404, so it may be published as a zip. The NSE FAQ quotes
  its timings and cites it.
- **No BSE derivatives-segment notice with SENSEX expiry-day hours was found.** SENSEX timings rest on SEBI para 4.2.4,
  which binds every exchange, and on BSE's 16 Oct notice adopting it.
- **BSE's "Annexurev1" FAQ is out of date.** It describes the August framework: derivatives until 15:40 and a reference
  price over 15:00-15:15. Do not use it. The FAQ attached to the 17 Nov notice was not opened.

## Verified timings (from 7 Dec 2026, IST)

| Item | Timing | Source |
|---|---|---|
| **NIFTY, non-expiry day** | 09:15-**15:45**. Futures pre-open 09:00 to a random close at 09:08-09:10. Trade modification until 16:15. | SEBI 4.2.4; NSE Q13 |
| **NIFTY expiry day (Tuesday)** | Expiring NIFTY contracts **09:15-15:30**. Non-expiring NIFTY contracts (later expiries) trade until 15:45 the same day. | SEBI 4.2.4: "except on expiry days when trading in expiring index derivatives contracts shall cease at 3:30 p.m."; NSE Q13 |
| **SENSEX, non-expiry day** | 09:15-**15:45** | SEBI 4.2.4 (applies to all exchanges); BSE 20261016-14 |
| **SENSEX expiry day (Thursday)** | Expiring SENSEX contracts **09:15-15:30**. Non-expiring SENSEX contracts until 15:45. | SEBI 4.2.4; no BSE derivatives notice found (see the gaps above) |
| Stock derivatives | Until 15:45 on every day, expiry days included | SEBI 4.2.5; NSE Q14 |
| Cash continuous trading (CTS) | Ends **15:30** for every security, CAS-eligible or not | NSE Q17; BSE 20261117-35 2A/2B |
| **Closing auction (CAS)** | **15:30-15:40**: 15:30-15:31 reference price and transition; 15:31-15:36 market and limit orders; 15:36-15:40 limit orders only, with a system-driven **random close at 15:38-15:40**; order matching and confirmation until **15:45**; buffer 15:45-15:50; post-close session **15:50-16:00** | SEBI 4.2.1-4.2.3, 4.2.6; NSE Q12; BSE 20261117-35 2A |
| CAS reference price | VWAP of the **last 15 minutes of CTS, 15:15-15:30**, with a ±3 % band | SEBI 4.3.1; NSE Q18; BSE 20261117-35 s.3 |
| Futures in 15:30-15:45 | ±3 % band around the futures' own 15:15-15:30 VWAP, no dynamic flexing. Option bands are unchanged. | SEBI 4.4.2; NSE Q20, Q28, Q33 |
| **Index-close reference window (expiry settlement)** | Expiring index derivatives settle on the index value computed from the constituents' **VWAP over 15:00-15:30** (the last 30 minutes of CTS). Exchanges publish an indicative index for it live from 15:00 to 15:30. | SEBI 4.9.1 (new Master Circular para 1.1.9); NSE Q10, Q72 |
| Index closing value (the published close) | Computed from the constituents' CAS closing prices, and VWAP from 15:00 for non-CAS stocks. It prints at ~15:38-15:40 and is **no longer the expiry settlement value**. | NSE Q10, Q39-Q40 |
| Derivatives daily close (MTM) | VWAP over 15:15-15:45 | NSE Q42, Q43 |
| Special sessions (Muhurat) | CAS runs as on a normal day. Derivatives close 5 minutes after CAS ends. | SEBI 4.2.7; NSE Q16 |

### Seen in our own capture (`md.index_tick`, autotrade-postgres)

| Session | Index 15:15-15:28 | Close jump | Index after |
|---|---|---|---|
| Fri 4 Dec (old rules) | NIFTY held at 25741.50 from 15:15 | 15:29: to 25698.90 | flat to 15:45 |
| Mon 7 Dec (new rules) | NIFTY **moved**: 25827.5-25855.6 until 15:30 | held 25848.10 from 15:30 to ~15:38, then 25921.20 (**+73.1 pts, +0.28 %**) | flat to 15:45 |
| Mon 7 Dec | SENSEX moved until 15:30 | held 84264.89 to ~15:38, then 84478.13 (+213, +0.25 %) | flat |

Not verified: whether the expiring NIFTY options actually stopped printing at 15:30 today (8 Dec, the first NIFTY expiry
under the new rules). The `md.option_tick` query timed out during market hours and was not retried. Run it after 15:50.
The first SENSEX expiry under the new rules is Thursday 10 Dec.

## Config against reality

### `config/exchange/nse-bse-sessions.v3.yaml` (live)

| Key | v3 | From 7 Dec | Draft v4 |
|---|---|---|---|
| `normal.continuous_close` | 15:15 | **15:30** | 15:30 |
| `normal.derivatives_close` | 15:40 | **15:45** (expiring index contracts 15:30 on expiry day) | 15:45 |
| *(none)* | — | expiring index contracts close 15:30 | new key `expiring_index_derivatives_close: 15:30` (read only by the chart's closing-auction lines, not the engine) |
| `cas.start` | 15:15 | **15:30** | 15:30 |
| `cas.reference_calc_end` | 15:20 | **15:31** | 15:31 |
| `cas.market_and_limit_end` | 15:25 | **15:36** | 15:36 |
| `cas.limit_only_end` (random close in the last 2 min) | 15:30 | **15:40** (random 15:38-15:40) | 15:40 |
| `cas.end` | 15:35 | **15:45** (matching ends) | 15:45 |
| reference price (comment) | VWAP 15:00-15:15 | **VWAP 15:15-15:30** | `reference_price_window: 15:15-15:30` |
| `cas.settlement_method` | INDEX_CLOSE_FROM_CAS | **constituent VWAP 15:00-15:30** | INDEX_VWAP_LAST_30_MIN_CTS (+ `settlement_vwap_window`) |
| `cas.index_iep_available` | false | still false (index held 15:30-15:38 on 7 Dec) | false |
| holidays, events | — | unchanged | identical to v3 (tested) |

### `config/risk/paper-risk.v78.yaml` (live, PAPER-1) and `signal-source.v4.yaml` (member accounts)

| Key | v78 / v4 | Problem from 7 Dec | Draft v79 / v5 |
|---|---|---|---|
| `time.square_off_at` | 15:36 | It falls **after** expiring index contracts stop at 15:30. The note "after the auction ends at 15:35, before the 15:40 derivatives close" is now false on both counts (CAS ends 15:40, matching 15:45). | **15:25**: before 15:30 on every day, after every strategy's `flat_by` 15:15 and after the broker square-offs |
| `time.cas_entry_window` | 15:20-15:30 | Built for ecr-v4's closing-auction mode. Under the new rules the index trades continuously until 15:30, so the window is in no auction. While the key is set, **any** strategy's entry passes the time gate 15:20-15:30 (`RiskEngine.java:40`). | **removed** |
| `time.no_new_entries_after` | 15:00 | fine | unchanged |
| strategies' `flat_by` | 15:15 (all 8 live strategy files; chart-line lines expire by 15:05) | fine, before 15:30 | unchanged |
| broker-rules v2: square-off / MIS auto | 15:15-15:20 / 15:20-15:26 | fine, before 15:30 | unchanged |

## Code that reads these times

One exchange file feeds every session. `app-trading-core/src/main/resources/application.yml:170` and
`app-execution/src/main/resources/application.yml:60` both name v3, and replays use the same file.

| Path | Reads | Effect under v3 from 7 Dec |
|---|---|---|
| [SessionClock.java:22-50](features/src/main/java/com/autotrade/features/time/SessionClock.java) `phase()` | `cas.*`, `derivatives_close` | 15:15-15:30 is labelled CAS although it is continuous trading. 15:30-15:40 (the real CAS) is labelled LIMIT_ONLY / MATCHING / DERIVATIVES_ONLY, and 15:40-15:45 is CLOSED. |
| [FeatureEngine.java:193-208](features/src/main/java/com/autotrade/features/FeatureEngine.java) `onIndex` | phase | From 15:15: `lastContinuousSpot` (the options/expected-move reference) **freezes at 15:15**, the structure series (bars, VWAP, ATR) stops, and live index ticks go to the CAS indicative state as if they were an auction IEP |
| [FeatureEngine.java:134](features/src/main/java/com/autotrade/features/FeatureEngine.java) `lastSnapshotAt` | `derivatives_close` | Snapshots end at 15:40, so non-expiring options' last 5 minutes (until 15:45) are not snapshotted |
| [FeatureEngine.java:234, 245](features/src/main/java/com/autotrade/features/FeatureEngine.java) | phase | `showIndicative` and the CAS gap are computed over 15:15-15:30 continuous trading |
| [SessionClock.java:83](features/src/main/java/com/autotrade/features/time/SessionClock.java) `continuousMinutesLeft` | `continuous_close` | 15 minutes short. Used only by expected-move method IV_TRADING_MINUTES (features v1). **Live features v15 uses STRADDLE**, so no live effect. |
| [SessionClock.java:69-80](features/src/main/java/com/autotrade/features/time/SessionClock.java) `yearsToExpiry`, `minutesToExpiryClose` | features `greeks.expiry_close` 15:30 | **Correct from 7 Dec** (expiring contracts stop at 15:30). It was ~10 minutes short on the August-December days, when expiring contracts traded until 15:40. Feeds IV/greeks ([OptionChainState](features/src/main/java/com/autotrade/features/options/OptionChainState.java) :211/:417/:659), expected move ([FeatureEngine.java:330](features/src/main/java/com/autotrade/features/FeatureEngine.java)), regime `minutesToExpiryClose`, and ecr's expiry-final-minutes escalation ([VolatilityRegime.java:92](strategy-ecr/src/main/java/com/autotrade/strategy/ecr/VolatilityRegime.java)) |
| [RiskEngine.java:40, 101](risk/src/main/java/com/autotrade/risk/RiskEngine.java) | `square_off_at`, `cas_entry_window` | Square-off at 15:36; any entry passes 15:20-15:30 |
| [TradingSession.java:540, 579](app-trading-core/src/main/java/com/autotrade/trading/TradingSession.java) | `squareOffDue` | Engine square-off at 15:36 |
| [TradingSession.java:545](app-trading-core/src/main/java/com/autotrade/trading/TradingSession.java), [SessionRunner.java:827](app-trading-core/src/main/java/com/autotrade/trading/SessionRunner.java) | `derivatives_close` | Stale-feed alerts and reference polling stop at 15:40/15:41 instead of 15:45 |
| [EarlyConfirmRunnerStrategy.java:113-117](strategy-ecr/src/main/java/com/autotrade/strategy/ecr/EarlyConfirmRunnerStrategy.java), [CasScorer.java:44](strategy-ecr/src/main/java/com/autotrade/strategy/ecr/CasScorer.java); `early-confirm-runner.v*.yaml` `cas.timings` (15:15/15:35/15:40, `VWAP_15_00_15_15`) | phase, own timings | **ecr's CAS mode no longer has a basis.** Expiring contracts stop at 15:30 and settle on the 15:00-15:30 VWAP, not the auction. ecr has been out of the live set since 18 Nov (A-480), so this is dormant. |
| `chart-line.v1.yaml` `reference.synthetic_from: 15:15` ([TradingSession.java:1264](app-trading-core/src/main/java/com/autotrade/trading/TradingSession.java), LiveChartLines) | own key | Its premise (index frozen 15:15-15:28) is gone; the freeze is now 15:30-15:38. Lines expire by 15:05, so this is harmless but stale. |
| `oi-burst-cross.v31*.yaml` `flat_by` comment | comment | "before the expiry-day index freeze (15:15-15:28)": the time is still fine, the reason is stale |
| [BrokerRules.java:35-36](execution/src/main/java/com/autotrade/execution/BrokerRules.java), broker-rules v2 | own | Square-offs 15:15-15:20, window 15:00-15:30. Fine. |
| [ManualOrders.java:59, 169, 238](execution/src/main/java/com/autotrade/execution/ManualOrders.java) | hard-coded | Last buy 15:10, market close 15:30, expiry close 15:30 (greeks). Fine for expiring contracts. A non-expiry "market closed" message after 15:30 is cosmetic. |
| [MarketHours.java:23](app-trading-core/src/main/java/com/autotrade/trading/MarketHours.java) (09:00-15:50), NewsService 15:45 brief, PcrController 15:31, TelegramGateway 15:35 | hard-coded | Fine or cosmetic |
| `autotrade-tools` [ToolCommands.java:80](autotrade-tools/src/main/java/com/autotrade/tools/command/ToolCommands.java), `bin/sync/install.sh:21`, `bin/offsite-watchdog` | file path v3 | Research tools (now the v3,v4 list, below) and the nightly sync / watchdog calendars (holidays only, identical in v4). |
| [CloseAuctionController.java](app-trading-core/src/main/java/com/autotrade/trading/CloseAuctionController.java) `/api/close-auction` (the chart's synthetic / auction lines) | hard-coded 15:05-15:30:30, freeze 15:15, close from 15:28 | From 7 Dec: the freeze value was a still-moving 15:16 print, the close search ended before the 15:38-15:40 close, the auction window was missed, and on expiry days the synthetic used the expiring contracts that stop at 15:30. Fixed in the review (below). |
| features v15 `cas.reference_window` 15:00-15:15 ([CasState.java:53](features/src/main/java/com/autotrade/features/cas/CasState.java)) | features file | The CAS reference is now the 15:15-15:30 VWAP. A features change, so a new features version: freeze decision 5. |
| features v15 `structure.pdh_pdl_until` 15:15, [ZtSessionHistory.java:36](marketdata-source-zt/src/main/java/com/autotrade/md/zt/ZtSessionHistory.java) `CONTINUOUS_CLOSE` 15:15 | features file / constant | Previous-day high/low and history bars stop at 15:15, but the index now trades to 15:30. These feed live decisions the next day: freeze decision 5. |
| [TradingSession.java:292](app-trading-core/src/main/java/com/autotrade/trading/TradingSession.java) `settleExpired` | last index print | From 7 Dec expiring contracts settle on the 15:00-15:30 constituent-VWAP index, not the close. Matters only for a held expiring short (A-358): freeze decision 5. |

## Risks

1. **Square-off after expiring contracts stop.** On an expiry day a position in the expiring NIFTY (Tue) or SENSEX
   (Thu) contract still open at 15:30 cannot be sold. v78's 15:36 square-off would fill in PAPER against a frozen
   15:30 book, while a real account would be settled on the 15:00-15:30 VWAP index. Today's exposure is small. Every
   live strategy is flat by 15:15. Chart lines expire by 15:05. LIVE brokers square off at 15:15-15:20, with MIS auto
   square-off at 15:20-15:26. So this hits only PAPER positions a person holds past 15:30.
2. **Features after 15:15 are mislabelled from 7 Dec.** The spot reference freezes at 15:15 and bars stop, while the
   index actually trades until 15:30. No live strategy enters after 15:00 or holds after 15:15, so no live decision
   changes. It does affect regime snapshots, the post-15:15 display, and any research on the 15:15-15:30 window.
3. **History versus forward data.** Tick days from 3 Aug to 4 Dec have the index frozen 15:15-~15:29 and the close at
   ~15:29. Days from 7 Dec have a live index until 15:30 and a close jump at ~15:38 (+0.28 % on 7 Dec). Two things to
   know about the sessions recorded from 9 Dec:
   - The last-30-minutes and close-to-close statistics are not comparable with the history.
   - The expiry settlement value is no longer the index close.

   Any feature built from "the close" must say which close it uses: the 15:30 print or the official CAS close. This
   matters most for previous-day range sizing (size regime A-806, A-777 quiet days).
4. **The exchange file was not chosen per session date.** One file served every session, replays included, so
   pointing the engine at v4 alone would have re-timed every replay of August-December. Fixed on this branch (below).
5. ecr's closing-auction mode is obsolete. Re-enabling ecr would need its CAS mode removed or redesigned.

## Built on branch `claude/epic-euclid-ad5987` (not committed, not deployed)

- `config/exchange/nse-bse-sessions.v4.yaml`: the timings above, with `effective_from: 2026-12-07`. Holidays and events
  are identical to v3. It adds `expiring_index_derivatives_close` (read only by the chart's closing-auction lines),
  `post_close_*`, `reference_price_window` and `settlement_vwap_window` (read by no code yet). Under v4 `cas.end` = `derivatives_close` = 15:45, so the
  DERIVATIVES_ONLY phase is empty.
- **Exchange file by session date.** The new class
  [ExchangeFiles](features/src/main/java/com/autotrade/features/config/ExchangeFiles.java) works like this:
  - `exchange-file` may now be a comma-separated list.
  - Each session reads the file whose `effective_from` is the latest on or before its date. A date before the earliest
    file gets the earliest file. A single path behaves exactly as before.
  - `SessionRunner.start` and `ShadowRunner` resolve the file per session and log it. The session's `configs` list
    every file of the list (since the second review; the replay images below recorded only the day's file), so a run
    keeps one identity across 7 Dec. The scheduler calendar and `MarketHours` use the newest file, which carries the
    newest holiday list.
  - app-trading-core's `application.yml` now lists `v3,v4`. `SessionRunner.start` checks the trading day against the
    newest file's holidays.
  - app-execution's `exchange-file` lists `v3,v4` too, and `TradingDays` reads every file in a list. Before the review
    a list there would have been read as one missing path, so every weekday would have silently counted as a session.
  - The research tools default to the same list. `features` resolves the file for its one session. `lifecycle` refuses
    a run whose sessions span two files (run each side separately), since one replay holds one feature config.
- `config/risk/paper-risk.v79.yaml` = v78 with `square_off_at` 15:25 and `cas_entry_window` removed. Nothing else
  changes; a test compares the two files line by line. **Not wired**: PAPER-1 is frozen.
- `config/risk/signal-source.v5.yaml` = v4 with the same two changes. **Not wired.**
- Tests:
  - `features/.../config/ExchangeFilesTest`: per-date choice, list order, refusals, and the trading-core property itself.
  - `features/.../time/SessionClockV4Test`: v4 phases, v3 unchanged, same calendar.
  - `risk/.../ExchangeTimingsDec2026Test`: square-off before 15:30, no CAS window, everything else equal.

### Replay check (`.local/cas2/`, against this morning's regime Phase 0 ON runs in `.local/regime1/`)

Setup:
- Image `autotrade-trading-core:cas2-local`: replay-only, clean-built jar, with the v3+v4 list and `ExchangeFiles`
  checked inside the jar.
- Same live set, risk v78, features v15 and regime snapshots ON as this morning.
- Data from our own `zt_archive`; nothing reads zt-tiger-v2.

Results:
- **4 Dec** (v3): every table identical (decisions, candidates, refusals, orders, positions), net −1,24,582 both.
- **7 Dec** (v4, recorded in the session's configs): candidates, refusals, orders and positions identical, net −86,852
  both.
  - 880 decision rows differ, **all at or after 15:15**, and no decision after 15:15 places an order in either run.
  - The decision spot under v3 froze at 25833.90 from 15:15 to 15:40. Under v4 it follows the index to 15:30 (25844.25
    at 15:29), then holds the last continuous value through the auction.
  - Snapshots now run to 15:45 (v3: 15:40).
- **All 47 tick days** (28 Sep-7 Dec; the other 45 run 14:11-14:27 IST after the full build, at the user's word):
  - 46 sessions recorded v3 and 1 (7 Dec) recorded v4.
  - Candidates, refusals, orders and positions identical on all 47.
  - Net +95,91,155 in both runs.
  - The only differences are 880 decision rows, all on 7 Dec at or after 15:15, with no order in them. Before 15:15 no
    row differs on any day.
  - Per-day table: `.local/cas2/cmp-result.txt`.

### Code review (8 Dec, after the replay check)

A second, independent review of the branch found these; each is fixed unless marked open.

- **Closing-auction chart lines** (`/api/close-auction`) used the old window on every day. The window is now read per
  day from the exchange file in force (`CloseAuctionController.Window.of`): freeze = `cas.start`, close searched from
  `cas.limit_only_end` − `random_close_window_min`, reads to `limit_only_end` + 30 s, reference prices from freeze −
  15 min. v3 days give exactly the old 15:05-15:30:30 window (tested); v4 days 15:20-15:40:30. When expiring contracts
  stop at or before the freeze (v4), the synthetic line uses the next expiry. The response carries the window, and the
  cache kind is now `close-auction-v3`, so cached 7 Dec answers are recomputed (after market hours, as before).
- **UI**: the auction overlay's "indicative from 15:27" cut-off, its hover start and the "still noisy" mark now come
  from the window; tooltips say which auction they describe. The cockpit's auction box shows until 15:46.
- **Chart end per day** (done after the review): the price chart, the OI tape and the session page end at 15:30 to
  4 Dec and 15:41 from 7 Dec (`chartDayEnd` in `ui/src/components/chartView.ts`), so the auction lines and the close
  fit; the "previous / next day" steps keep each day's own end. `ExchangeChartEndTest` fails if that table and the
  exchange files in `application.yml` disagree. The official close also gets a "Close" tag in the price column: on
  7 Dec it was +73 points from the last line point. Checked in the browser against the Mac's backend (read only): 7 Dec
  shows the 15:38:36 close (25,921.20); 4 Dec still ends at 15:30.
- **Index header close** (done after the review): on a finished day from 7 Dec the header said "25,845.45 at the
  close, +146.55", the last print before 15:30, while the official auction close was 25,921.20 (+222.30). It now shows
  the official close once it has printed ("close · 15:38"), from the same `/api/close-auction` answer the chart uses
  (never in a replay). Today's page without a session now refreshes until a minute after the day's chart end (15:31 to
  4 Dec, as before; 15:42 from 7 Dec), so it picks the close up. Checked in the browser: 7 Dec 25,921.20 +222.30;
  8 Dec 25,935.35 +14.15 on a previous close of 25,921 (the feed's, so the two days now agree); 4 Dec unchanged at
  25,698.90; SENSEX 7 Dec 84,478.13. On 8 Dec (a NIFTY expiry) the close printed at 15:40:13, after 15:40, so the
  15:41 chart end is needed; the Mac's old server also built that day's synthetic line from the expiring contracts,
  which the server fix above changes.
- **Research tools** read one file for every day; **app-execution** would have dropped every holiday given the list;
  **SessionRunner.start** checked holidays in the day's own file. All fixed as above.
- **Feed-silence check** (a silent Upstox feed fails the session) ended at a fixed 15:39. It now ends a minute before
  the day's derivatives close: 15:39 on v3 days, 15:44 from 7 Dec.
- **ExchangeFiles**: a bad `effective_from` now names its file; unquoted dates are tested.
- Not changed: `AlertMonitor`'s 15:40 ends (sign-in and session-started alerts, unrelated to the close), and the
  watchdog / sync copies of v3 (holidays only, identical).

### Second review (8 Dec evening)

An independent second review of the whole branch; each finding was checked against the code or the data before acting.

- **8 Dec replayed (the first expiry under CAS 2.0).** The same replay image twice, only the exchange file different
  (`.local/cas2/run-8dec.sh`): the v3,v4 list (8 Dec reads v4) against v3 alone. Candidates, refusals, orders and the
  5 positions identical (all closed by 13:13), net +2,79,652 both. Decision rows differ only from 15:16 (spot follows
  the index to 15:30); v4 snapshots run to 15:45 (v3: 15:40). With the 47 days above: 48 days, no trade changes. A
  SENSEX expiry under CAS 2.0 (10 Dec) has not happened yet; a position held past 15:15 by hand (not in replays) would
  see the moving spot.
- **Fixed: the synthetic line would have been empty on every CAS 2.0 expiry day.** The first fix read the next expiry,
  but the own capture subscribes only the nearest one: on 8 Dec `md.option_tick` held the expiring NIFTY contract
  alone (41 strikes), quoted (not traded) to 15:40:03. Now the next expiry is used if captured, else the expiring one
  only to its 15:30 close; the forward is blanked after that (it carries quotes on and would have drawn a flat line to
  15:40). The response's `optionsUntil` says so and the tooltip shows it. `CloseAuctionIT` checks both cases on a real
  Timescale database.
- **Fixed: a replay batch across 7 Dec showed as two runs** on the Sessions page (runs are keyed by the sessions'
  `configs`, which named only the day's exchange file). Sessions now record every listed exchange file; the day's file
  is logged. Note: deploying this list starts a new run identity once, as any config change does.
- **Fixed: app-execution took the union of every file's holidays** while trading-core uses the newest file's. It now
  uses the newest `effective_from` too, and a test reads app-execution's own `application.yml`.
- **Fixed:** a close equal to the frozen value got the day's last print time (up to 15:59) as its time, now the first
  print in the close window; the chart-end test now requires the whole v4 auction window (to 15:40:30) inside the chart
  (8 Dec's close printed at 15:40:13); the wheel zoom no longer keeps a stale day end; the "no exchange file" warning is
  logged once instead of every 15 s; the v4 and doc notes no longer say `expiring_index_derivatives_close` is unread.
- **Fixed afterwards (user's yes, 8 Dec evening): the OI tape, PCR, surges and levels now run to the chart's end.**
  They stopped at 15:30, so on days from 7 Dec those panes were blank 15:30-15:41. `ChartDay` (app-trading-core) is
  the server copy of the UI's chart-end table (15:30; 15:41 from 7 Dec), and `ExchangeChartEndTest` checks both against
  the exchange files. Read to it: the OI tape's 30 s steps (arrays now 772 steps to 15:41; days kept with 750 still
  read), PCR, the surges page's index line and volume bars, the levels' index minutes and VWAP line, and the index
  candles (`/api/structure` minutes). Unchanged: surges are still looked for only to 15:29 (the surge alerts read
  them), ma-cross's 3-minute structure stays to 15:30, and the OI tape's time to expiry still counts to 15:30. Days kept
  in `md.chart_day_cache` before this (7 and 8 Dec, to 15:30) are read again once: the OI tape reads on from 15:30, the
  others whole. Before 7 Dec nothing changes: those charts end at 15:30 as before, although options and futures traded
  to 15:40 then too (4 Dec capture). On an expiry day the expiring contracts' OI stops at 15:30 and the tape carries it
  flat to 15:41; the index holds its 15:30 value and then prints the close. Display only; no engine input reads these.
- **Review of the panes change (8 Dec night), each finding checked against the code and the 8 Dec capture.**
  - Fixed: a replay with its clock between 15:30 and 15:41 on a day from 7 Dec showed its own future (the index header's
    PCR and day range, the day-context tiles): both took any clock from 15:30 as "past the close". They now compare
    with the day's chart end. The pushed live minutes were also capped at 15:30; now at the day's end.
  - Fixed: once the index line reaches the close (from ~15:40 on days from 7 Dec) the chart's last-price tag and its
    "Close" tag sat at the same height and overprinted; the Close tag now gives way and the last tag's tooltip names the
    official close.
  - Fixed: a cached day could be kept as finished when it was not. PCR (format 2) now records how far it was read;
    surges and levels record `until`, how far the day could be read when computed (`ChartDay.readTo`), and are kept or
    reused as the finished day only when that is the chart's end. This also covers a day computed before its end and
    held in memory past midnight. The first version's test (a series minute after 15:30, the index's last minute) would
    have re-read a day with a capture gap on every request.
  - Fixed: rollback safety. Days before 7 Dec are written as the code before read them (OI tape arrays of 750 steps,
    PCR format 1). Days from 7 Dec (772 steps, PCR format 2) are unreadable to the older code, which logs them and reads
    them again (deferred in market hours).
  - Checked, as before: the closing auction now sits in the levels' minute bars (the frozen 15:30 index, then the close
    print), so the close print can break a zone at 15:40 and the VWAP line's basis (futures less a frozen index) drifts
    through the auction (8 Dec: NIFTY index ticks 15:31-15:37 all 25,931.20, futures 26,090-26,106). Before 7 Dec the
    same happened inside 15:15-15:29 (index frozen 15:15-15:28, close printed ~15:29). Not changed.
  - Checked: the surge alert rules run 09:20-15:15 and surges are still looked for only to 15:29. One change: a surge
    at 15:14-15:15 now gets its 15-minute follow-up (its index point at 15:30-15:31 now exists; before, it never came).
  - Not changed (nits): on an expiry day the OI tape stays on the expiring contract after 15:30 (OI flat, flow 0,
    gamma blank); the tape's one-sigma-to-close is 0 after 15:30 on every day, though the auction can move the close
    (7 Dec NIFTY +73 points). The volume pane's normal for 15:30-15:39 comes from sessions before 7 Dec, when futures
    also traded to 15:40, so it is shown, on a different market's base, for about a week.
- **Owner decision, recorded:** draft v79 / v5 square off at 15:25 on every day, not only expiry days. On a non-expiry
  day options trade to 15:45, so a hand or manual PAPER position would close 11 minutes earlier than under v78.

## Decisions for the user

1. **v79 / v5 for PAPER-1 and member accounts** (square-off 15:25, no CAS window). This is a frozen-account change, so it
   needs the user's word. It changes no trade on any day where everything is flat by 15:15. Pointing
   `risk-file` / `signal-source` in `app-trading-core/src/main/resources/application.yml` at them is the whole wiring.
2. **Deploying the exchange-file change to the Mac** (and later GCP). It changes no trade on the checked days, only
   snapshots and decisions after 15:15 on days from 7 Dec. The freeze allows observational changes once the replay check
   shows identical trades, but a deploy still needs the user's word. Still open after it: an expiry-day close per
   contract (`expiring_index_derivatives_close`) for the snapshot end and the feed-stale window.
3. **A-194** (the frozen late-expiry forward re-test: expiries after 23 Oct, read once at 20 or more) straddles the
   break. Before 7 Dec there are fewer than 20 old-rule expiries, and expiry afternoons after 7 Dec are a different
   market: expiring contracts stop at 15:30 and settle on the 15:00-15:30 VWAP. It should be closed or re-registered on
   post-7-Dec expiries only. The ledger is on the research branch.
4. Retire ecr's CAS mode, and update chart-line's `synthetic_from` premise, in new versions if and when either is used
   again.
5. **Inputs that still assume the old 15:15 close** and feed live decisions, so each is a PAPER-1 freeze question:
   features v15 `structure.pdh_pdl_until` and `cas.reference_window` (a new features version), `ZtSessionHistory`'s
   `CONTINUOUS_CLOSE` (history bars), and `settleExpired`'s settlement price (needs a 15:00-15:30 VWAP index). None was
   changed. The 47-day check shows no trade moved by the exchange-file change alone; these would need their own replay
   check.
