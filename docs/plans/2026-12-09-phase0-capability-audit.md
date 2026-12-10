# Phase 0 — Capability & Constraint Audit (DRAFT, not signed off)

**Project:** Multi-engine Indian derivatives platform (master prompt v2, pasted 9 Dec 2026)
**Repository:** `/Users/satyasiripuram/Desktop/Dev/Code/auto-trade` (Java 21 / Spring Boot / React, Maven multi-module)
**Drafted:** Wed 9 Dec 2026, 11:20–11:45 IST, by Claude, from the repo, the own database and the research Parquet set.
Reads were light catalog/metadata queries on the own DB (`autotrade-postgres` :5500) and the Parquet copy on
`/Volumes/T7/autotrade-research`. zt-tiger-v2 was not read: the market was open.
**Account holder:** ______  **Date completed:** ______  **Sign-off:** not before the fields marked **YOU** are answered.

Legend: **MEASURED** = read from code, DB or files today. **RECORDED** = from earlier ledger/study results.
**YOU** = only the account holder can answer. Nothing below is an estimate of returns.

---

## 0. Corrections to the prompt's Appendix A (repo facts differ)

| Prompt says | Repo / exchange record | Source |
|---|---|---|
| NIFTY freeze 1,800 qty / 24 lots | NIFTY lot is **65**, SENSEX **20**, BANKNIFTY **30** (own capture 8 Dec). The venue slices at the broker's freeze limit; follower-risk v31 records NIFTY 3,510 qty = 54 lots of 65 (SENSEX 1,000 = 50 lots of 20 agrees with the prompt) | MEASURED (ticks), `config/risk/follower-risk.v31.yaml` |
| CAS from Aug 2026, F&O to 15:40, square-off 15:20 | SEBI CAS 2.0 **from 7 Dec 2026**: cash continuous trading ends 15:30, closing auction 15:30–15:40, derivatives trade to 15:45, **expiring index contracts stop 15:30**, expiry settles on the 15:00–15:30 constituent VWAP | `docs/EXCHANGE-TIMINGS-DEC-2026.md` (on main), exchange file `nse-bse-sessions.v4` |
| NSE expiry Tuesday, BSE Thursday | Agrees: own capture on 8 Dec shows NIFTY weekly 8 Dec (Tue), SENSEX weekly 10 Dec (Thu), BANKNIFTY monthly 29 Dec (Tue) | MEASURED |
| Section 1 asks for a Python engineer | The platform is Java. New engines would be Java modules beside the existing ones; Python stays for research screens (DuckDB) | repo |

The broker's auto-square-off time per account is still a **YOU** item (section 2).

---

## 1. Constraints declaration (0.1–0.10)

| # | Constraint | Pre-filled from evidence | Status |
|---|---|---|---|
| 0.1 | Capital for this platform (₹) | **Account holder, 9 Dec 2026** (replaces an earlier same-day "₹25 L for buying"): **buying ₹5 L** (= PAPER-1 today, so the buying baseline needs no rescaling); **selling and futures: one shared pool of ₹25 L** ("Capital for selling and for futures is 25 lacs"; "it is a shared pool one pool of 25 lacs"). The two engines draw on the same ₹25 L, so the portfolio risk layer must hold one margin and loss budget across both. Other accounts today: ZERODHA-1 LIVE ~₹3 L allocation (22 Nov); myzerodha ~₹54 K; Ravali Kotak ~₹35 K; Upstox acct 49 ₹138 in funds. | Answered |
| 0.2 | Max peak-to-trough drawdown (₹, %) | Current day limits are ~22 % of equity per day (follower-risk v18+). No platform-level drawdown limit exists | **YOU** |
| 0.3 | Brokers + API product | **Account holder, 9 Dec: the same existing brokers and the existing market data** (Upstox v3 feed capture → `md.*`; orders via the existing Kite / Kotak Neo / Upstox adapters). While PAPER only, no broker order is sent; fills are simulated on own-capture bid/ask. Auto-square-off time per broker: deferred until a live decision | Answered (paper) |
| 0.4 | Broker rate limits | See section 3 (from adapter code). All four limiters run **below 10 orders/s per account** | MEASURED |
| 0.5 | Data held | See section 2 | MEASURED |
| 0.6 | Supervision window (hours/day IST) | not recorded | **YOU** |
| 0.7 | SEBI algo posture | **Account holder, 9 Dec: self-built, for own accounts only.** Every order carries a ≤20-char tag; per-account static IPs; < 10 orders/s by design. Note for the live decision: some accounts on the platform belong to family members (e.g. the Kotak account 21); confirm with each broker that those count under its self-developed-algo rules before any live order | Answered (paper); confirm per broker before live |
| 0.8 | Tax treatment acknowledged | — | **YOU** |
| 0.9 | Execution mode at go-live | **Account holder, 9 Dec: PAPER only for now.** No selling or futures order reaches a broker; live needs a new, explicit per-strategy decision | Answered |
| 0.10 | Repo path + baseline captured | Path above. **No baseline tag exists.** Candidates: local `main` d9faa958 (Mac 8095/8096); GCP last ran 7d497a82 (a042fa0f + upstox-live + lot-cap, not on local main); PAPER-1 freeze baseline was fd3a3c87 | **YOU** (pick one to tag) |

**Rule 0.A applies: 0.6 and 0.7 (registration) are blank → Phase 1 cannot start yet. 0.1 and 0.2 are answered (section 1a).**

### 1a. Risk limits for the shared ₹25 L pool (selling + futures) — APPROVED by the account holder, 9 Dec 2026 ("approve as proposed")

Basis: neither new engine has a measured edge yet, and the buying set's out-of-sample edge was thin (A-743: growth-optimal
size ≈ 0.19× the size it ran at). So these start tight and loosen only on forward evidence. Every loss figure counts open
loss at the bid/ask mark, not only closed trades. The buying engine's ₹5 L keeps its own (frozen) rules.

| Limit | Proposed | ₹ | Why |
|---|---|---|---|
| Max drawdown, hard stop | 15 % from peak | ₹3,75,000 | Both engines stop; restart only after a written review and your word |
| Drawdown size cut | 10 % from peak | ₹2,50,000 | New entries at half size until equity regains the peak |
| Max loss per trade | 1 % of pool | ₹25,000 | Selling: the structure's full loss at expiry, net of credit, ≤ ₹25 K. Futures: stop distance × lot qty + costs ≤ ₹25 K (≈ 385 NIFTY pts on 65 qty; ≈ 1,250 SENSEX pts on 20 qty) |
| Daily loss, global kill (both engines) | 2 % | ₹50,000 | Flatten both engines, no entries for the rest of the day |
| Daily loss, per engine | 1.5 % | ₹37,500 | That engine stops, so one engine cannot spend the whole day's budget |
| Weekly loss, platform pause | 4 % | ₹1,00,000 | Both engines paused until the next week and a review |
| Max margin in use | 50 % of pool | ₹12,50,000 | Headroom for expiry-day extra margin, the loss of calendar-spread benefit on expiry day, and mark-to-market spikes |
| Margin split inside that 50 % | Selling ≤ ₹7.5 L, futures ≤ ₹5 L | — | Keeps one engine from crowding out the other |
| Open positions | Selling ≤ 3 structures; futures ≤ 1 lot per index | — | v1 is about measuring, not size |
| Consecutive losses | 4 in a row in one engine | — | That engine stops for the day |
| Overnight | Futures flat by day end; selling holds overnight only defined-risk structures | — | The prompt needs explicit permission for overnight futures; no gap model yet |
| Per-trade sizing | Selling: lots = floor(₹25 K ÷ structure max loss). Futures: lots = floor(₹25 K ÷ (stop pts × qty + costs)), capped as above | — | Different formula per engine, as the prompt requires |

Margin numbers come from the broker's order-margin call at entry (not built yet), never from a fixed table.

### 1b. Existing logic stays undisturbed — account holder, 9 Dec 2026

"ensure the existing logic shouldn't be disturbed". Concretely, for every later phase:

1. **No edits to the buying engine's behaviour.** Existing strategy files, risk files (`paper-risk`, `follower-risk`,
   `signal-source`), strategy classes, sizing, exits, OMS paths and broker adapters' buying behaviour are not changed by
   this project. A needed change to them is proposed separately, with its own test and your approval.
2. **Separate capital and accounts.** Buying keeps ₹5 L and its own accounts. Selling and futures run on their own PAPER
   account(s) against the ₹25 L pool; they cannot reserve, spend or block buying capital, and no broker netting with
   buying accounts.
3. **No dependency in that direction.** The buying engine never calls, waits on or reads the new engines or the selection
   layer. If a new engine crashes, stalls or is switched off, buying runs exactly as now. New engines start disabled
   (`enabled=false` flags).
4. **Additive only.** New Maven modules, new versioned config files, new Flyway migrations that only add tables/columns
   (never edit an applied one), new UI panels; existing endpoints and screens keep their shape.
5. **Regression gate before any merge to main** (Phase 7, hard gate): replay the frozen buying set on the 48 own-capture
   tick days with the new code present but switched off **and** switched on; trades, fills and net P&L must be identical
   to the baseline commit. Any difference blocks the merge.
6. **PAPER-1 freeze respected** (to ~19 Jan 2027): no deploy that changes a PAPER-1 decision. Observational code only
   after the replay check shows identical decisions.
7. **Branches, not main.** Work happens on feature branches/worktrees; commits and merges only on your word.

---

## 2. Data Availability Matrix (MEASURED 9 Dec)

Stores: own capture in Postgres/TimescaleDB hypertables (`md.*`), copied nightly to Parquet + DuckDB on T7;
Upstox 1-min history in `hist.candle` (21 GB) and `bars/hist_candle/*.parquet`.

| Dataset | Held? | Source | History | Granularity | Bid/ask? | Expired contracts? |
|---|---|---|---|---|---|---|
| NIFTY spot | Yes | Upstox bars; own capture; official 1-min `ref.index_candle` | bars 1 Jan 2024 – 6 Oct 2026 (686 days); ticks 28 Sep – 8 Dec 2026 (48 days) | 1-min / tick | n/a | n/a |
| SENSEX spot | Yes | same | same | 1-min / tick | n/a | n/a |
| NIFTY futures | Yes | Upstox bars; own capture | bars 1 Oct 2024 – 6 Oct 2026 (483 days); ticks 48 days, **near month only** | 1-min / tick | ticks yes, bars no | yes (bars) |
| SENSEX futures | Yes | same | bars 500 days; ticks 48 days, near month only | 1-min / tick | ticks yes, bars no | yes (bars) |
| NIFTY options, intraday | Partly | own capture; Upstox expired-contract bars | ticks 48 days; bars 1 Oct 2024 – 3 Nov 2026 (515 days, 113 expiries) | tick (5-level depth in Postgres) / 1-min OHLC+vol+OI | **ticks yes (99.8 % of ticks), bars no** | bars yes |
| SENSEX options, intraday | Partly | same | ticks 48 days; bars 517 days, 113 expiries | same | same | bars yes |
| — coverage limits | | | **Ticks: nearest expiry only, ±20 strikes (41 strikes).** **Bars: only each expiry's last 8 days, ~±10 strikes**; A-512 found 34 of 101 weeks unpriceable at its wings | | | |
| BANKNIFTY options | Partly | own capture | ticks 36 days (from 15 Oct 2026), monthly only | tick | yes | — |
| India VIX | Yes | Upstox bars; own capture | bars 1 Jan 2024 – 23 Oct 2026 (698 days); ticks since 28 Sep | 1-min / tick | n/a | n/a |
| ATM IV series | Partly | broker IV + greeks on own ticks; computable from option bars | ticks 48 days; bars only ≤8 days to expiry, from trade prints | tick / 1-min | — | — |
| Options OI / OI change | Yes | ticks + bars | as above; OI time = receive time, not exchange time | tick / 1-min | n/a | yes (bars) |
| Participant-wise OI | Yes | NSE archives → `ref.participant_oi` | 1 Oct 2024 – 8 Dec 2026 (537 days) | EOD (one day stale) | n/a | n/a |
| NSE F&O bhavcopy | **No** | — | — | EOD | No | — |
| Index constituents | Yes | bars + ticks | bars from 30 Sep 2024; ticks 48 days | 1-min / tick | ticks yes | n/a |
| Forward own archive | Yes, growing | GCP capture → nightly Mac sync | from 28 Sep 2026; capture is nearest expiry ±20 strikes | tick | yes | kept after expiry |
| zt-tiger-v2 archive | Offline | `/Volumes/Expansion/zt-tiger-v2-archive` (not mounted today) | Sep 2026 sessions incl. held-out 22–25 Sep | tick | yes | — |
| Paid vendor data | **No** | `docs/data-vendor-request.md` (11 Oct) drafted; no purchase recorded | — | — | — | — |

**Independent samples this gives (counts, not results):**
- Tick days: 48 sessions ≈ 11 NIFTY Tuesday expiries + 10 SENSEX Thursday expiries.
- Bars: 113 expiries per index since Oct 2024 (weekly + monthly).
- Positional weekly structures therefore have ≈100 independent trades per index at most, and only on bars without bid/ask.
- Event days (RBI, Budget, elections, Fed/CPI) since Oct 2024 number in the tens, not hundreds.

---

## 3. Broker Capability Matrix (MEASURED from adapter code on `main`)

| Field | Zerodha Kite | Kotak Neo | Upstox | Groww |
|---|---|---|---|---|
| Accounts | ZERODHA-1 (LIVE), myzerodha (LIVE) | Ravali acct 21 (LIVE) | acct 49 (PAPER, LIVE prep on `feature/upstox-live`, unmerged) | adapter only |
| Our order limiter | < 10/s per account | < 10/s (Kotak allows 10) | < 10/s; Upstox also caps 500/min | < 10/s; Groww 250/min |
| Read / order-book budget | quote calls 1/s per API key, shared | polled | **book/tag reads ≤ 1 per 1.1 s per Upstox user** (2,000 reads / 30 min) | polled |
| Order types used | LIMIT, SL (stop-limit); MIS; DAY. No market, no GTT, broker autoslice off (we slice) | stop-limit; **no market orders** (no-LTP option rejected) | LIMIT, SL | LIMIT, SL |
| Order updates | order-book poll is the truth (POLLING) | POLLING | POLLING | POLLING |
| Multi-leg / basket native | Not used by us (no basket code) | not used | not used | not used |
| Margin API | Funds only (`/user/margins/equity`); **no order-margin / basket-margin call in code** | funds API | funds API | funds API |
| Order tag | ≤ 20 alphanumerics, every order; idempotent place, lookup by tag on unknown outcome | ≤ 20 | ≤ 20 | ≤ 20 |
| Login | daily request token | daily TOTP + MPIN (never stored) | daily OAuth | daily request token |
| Static IP | 2 slots declared; Kite egress via GCP | 1 slot, auto | 2 slots; 34.93.77.57 provisioned, registration pending | 1 slot |
| Auto-square-off time (broker) / our square-off / last live entry — `config/brokers/broker-rules.v2.yaml` | 15:26 CONFIRMED / 15:20 / 15:10 | 15:20 UNCONFIRMED / 15:15 / 15:05 | 15:25 CONFIRMED / 15:20 / 15:10 | 15:20 / 15:15 / 15:05 |
| Product for overnight | **Not built**: orders are MIS (intraday). Positional selling/futures need NRML + overnight risk | same | same | same |

**Gate 2 finding:** a multi-leg structure on Upstox could see its order book only about once a second, so every legging
window needs a fixed read budget. On Kite the quote budget (1/s per key) is shared by every account on that app.

---

## 4. Strategy family feasibility matrix

"Prior evidence" lists earlier ledger results on this data. They were tests of **option-buying** signals unless stated,
so they inform the families but do not settle them.

| Family | Data held? | Purchasable? | Backtest feasible? | Paper feasible? | Prior evidence (RECORDED) | v1 candidate? |
|---|---|---|---|---|---|---|
| Directional credit spread (weekly) | Partly: bars no bid/ask, ≤8 days to expiry, ±10 strikes; ticks 21 expiries | vendor quote never obtained | Bars only, with a spread model; tick check on ~21 expiries | Yes: S1 book mechanics (`feature/sell-book`, uncommitted) | none as a spread | Pending: possible only on the ~113-expiry bar sample |
| Iron condor / iron fly | same | same | same | same | **A-512 weekly NIFTY condor FAIL** (validation −₹10,091 a lot; losers ≈ full max loss) | Weak: needs a new registered hypothesis |
| Calendar / diagonal (weekly vs monthly) | **No**: ticks hold the nearest expiry only; bars price an expiry only in its last 8 days, so the far leg is never priced | vendor | **No** | Only after capture adds the next/monthly expiry | — | **Exclude from v1**; forward-collect if wanted |
| 0DTE expiry-day gamma/theta | Yes on ticks (21 expiry days); bars ~200 expiry days, no bid/ask | — | Yes, sample small on ticks | Yes | expiry straddle studies A-194/A-285/A-287 (bars flatter straddle targets) | Pending |
| Event-vol IV crush | IV only ≤8 days before expiry on bars; tens of events | vendor | **Not to the ≥100-trade standard** | Yes | — | **Exclude from v1** (sample cannot reach the gate) |
| Delta-hedged premium selling | Needs synchronous option + futures bid/ask: ticks 48 days only | vendor | Ticks only, small | Yes | — | Watch list |
| Short strangle (naked) | — | — | — | — | A-196 bars +; A-197 forward tracker running to ~mid-Mar 2027 | **Prohibited** by this prompt (naked) |
| Futures ORB / VWAP trend | Yes: 2 years 1-min futures; ticks with bid/ask 48 days | — | Yes | Needs a futures order path (not built) | ORB family closed on options (A-840, A-842); signals' index direction ≈ 0 bp (A-838), losses = no index drift (A-843) | Pending; priors are poor |
| Futures OI-buildup | Yes: futures OI on bars + ticks; participant OI 537 days | — | Yes | same | futures-surge gate FAIL (A-775), OI entry gates FAIL (A-773/774) | Pending; priors poor |
| Futures basis / spot-futures divergence | Yes on 1-min; sub-minute only 48 days | — | Yes | same | — | Pending |
| Existing option buying (audit) | Yes | — | Yes | Running (PAPER-1 frozen) | **A-743**: 434 bar days PF 1.15, latest year PF 1.02; **A-833**: live PAPER-1 +₹0.31 L over 30 days vs replay +₹34.6 L (tick days in-sample) | Keep as is (no change during freeze) |

### Families that cannot be validated with current data
1. Weekly-vs-monthly calendars and diagonals: no far-expiry prices.
2. Event-vol IV crush: too few events, and no IV before the last 8 days of an expiry.
3. Any positional (overnight) selling on real bid/ask: ticks cover 48 days; bars have no bid/ask.
4. Delta-hedged selling at more than a 48-day sample.

Unblocking options: buy vendor ticks with bid/ask (the request letter exists), or widen own capture to the next weekly
and monthly expiry now and wait for the forward sample to grow.

---

## 5. Compliance and tax posture

| Field | Answer |
|---|---|
| SEBI retail algo registration status | **YOU** |
| Static IP per API key | Partly: Kotak yes; Upstox provisioned, not registered; Kite on GCP egress |
| Order rate below 10/s | Yes by design (limiters); multi-leg slicing must stay inside it |
| Above 10/s registration | Not needed at the current design |
| F&O = business income at slab rate | **YOU** |
| STT is an expense, modelled in net P&L | Costs exist in `config/costs`; **seller-side STT (0.1 % premium, 0.125 % on ITM exercise) must be checked before any selling test** |
| Expiry-day extra margin on shorts | S1 code models 2 % extra ELM on expiry day; **YOU** to acknowledge |

## 6. Operational readiness

| Field | Answer |
|---|---|
| Supervision window | **YOU** |
| Who intervenes if the API fails | **YOU** |
| Runbook for stuck position | Partly: `docs/runbooks/live-execution.md` (single-leg buying) |
| Restart recovery for open multi-leg | **No**: to be built (S1 book has no restart state machine) |
| Tick storage | Already decided: TimescaleDB hypertables + Parquet/DuckDB research copy |
| Secrets management | Gap: keys in VM `.env` with `env:` refs; broker session tokens as files (`.local/broker-sessions`, mode 700); no secret manager |
| Clock | Mac +0.05 s vs time.apple.com (MEASURED); GCP not checked. Exchange calendar files v1–v4 |
| Baseline commit captured | **No tag yet** (see 0.10) |
| Regression replay set frozen | De facto: the 48 own-capture tick days, used for identical-trade checks (e.g. CAS 2.0: 48 days identical). Needs a written freeze + tag |

## 7. Existing application baseline (Phase 1 input)

| Field | Answer |
|---|---|
| Languages | Java 21, Spring Boot, React/TypeScript UI, Python research scripts |
| Broker integrations | Kite, Kotak Neo, Upstox (feed + orders), Groww, PAPER |
| Data pipelines | Upstox v3 live capture → `md.*`; nightly Mac sync; research Parquet; Upstox bar fetcher |
| Databases | `autotrade-postgres` (TimescaleDB) :5500; zt-tiger-v2 :5490 read-only |
| Strategies | PAPER-1 live set (frozen): etr-v1, mac-v53, obc-v31, wbr-v47, sbr-v28, mco-v8t4, obc-v31lvoirhe, swr-v15h, chart-line-v1; 340 strategy config files on main |
| Backtest | In-house deterministic event replay (ticks / bars), replay queue `bin/replay-slot` |
| Dashboard | React UI on 8095 (charts, accounts, exit desk) |
| Config | Versioned YAML: `config/strategy`, `config/risk`, `config/exchange` |
| Known debt | Many unmerged branches (sell-book, upstox-live, exit-engine, trader-capital-anytime, live-stop-watch); local main not pushed; Upstox bar-fetch fixes uncommitted |

---

## 8. Provisional gate status

| Gate | Status | Blocking item |
|---|---|---|
| 1 Capital & risk | **Pass** (9 Dec) | Buying ₹5 L (existing, frozen rules); selling + futures one shared ₹25 L pool with the section 1a limits. One-lot margins still come from a broker order-margin call at entry (to build in Phase 4) |
| 2 Broker & execution | **Pass for PAPER scope** (9 Dec) | Existing brokers + existing Upstox data. Reopens before any live: auto-square-off times, NRML/overnight path, broker order-margin call, Upstox 1 read/1.1 s budget for multi-leg |
| 3 Data inventory | **Pass with exclusions** | calendars, event-vol, positional on bid/ask excluded (section 4) |
| 4 Feasibility | **Pending (Phase 2)** | Capital is now known; ranking happens in Phase 2 within the section 4 data limits |
| 5 Compliance & tax | **Pass for PAPER scope** (9 Dec) | Own accounts, self-built, < 10 orders/s. Deferred to before live: tax acknowledgements, broker confirmation for family accounts |
| 6 Operational | **Partly open** | Deferred to before live: supervision window, who intervenes, secrets manager, multi-leg restart recovery (a Phase 3/4 build item). **Needed for Phase 1: a baseline commit to freeze** (proposed local `main` d9faa958) |

Per the prompt, nothing past Phase 0 starts until all six pass.

**9 Dec scope decision:** the account holder answered what PAPER needs and deferred the rest ("rest others can be answered
later"). The deferred items only gate live trading, so they move to a **pre-live gate** that must pass before any
live order. Phase 1 (read-only audit of the existing app) can start once the baseline commit is agreed.
