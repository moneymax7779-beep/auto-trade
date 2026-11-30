# Chart-line trades LIVE, as a strategy like any other (28 Nov 2026)

Status: **decisions D1–D8 accepted 28 Nov 2026** ("Yes, accept all"). L0 committed (e92a1ac). L1 committed (2a8cf2e, review
fixes 9a5bd54) on branch `feat/chart-line-l1`; L2 part one committed (46ea865, 12.3); L2 part two
committed (c6f2d61, 12.4); V60 built there, not committed (12.5). Nothing deployed. No broker order runs against a live account from this plan until you ask for
the LIVE pilot (phase L4).

Your request, 28 Nov 2026: "I want the manually drawn line trades on the chart to be LIVE also, it should be selectable
PAPER/LIVE and the manual line drawing trades should appear in like any other strategy trade after entering the trade --
what should be the best implementation plan."

Checked against local main b108948 (V57). That is three commits ahead of origin and GCP (ed660dd, flyway 56). Files read:
`ChartOrders`, `ChartOrderEngine`, `ChartLines`, `ManualOrders`, `ChartOrderController`, `ReplayChartOrders` and
`TradingSession.ChartDesk`, `SessionRunner` (the engine and signal-source wiring), `SignalRecorder`, `FanOut`,
`FollowerSimulator` (`check`, `enterFixed`, `protect`), `LiveStrategies`, `ExecutionLoop.manualBuy`,
`ManualTradeController`, `SecurityConfig`, `IndexPage`, `ChartOrdersPanel`, the V35/V38/V40/V53/V56/V57 migrations,
`follower-risk.v13`–`v21`, `broker-rules.v1`, and the 14 Nov plan `2026-11-14-chart-line-trading-plan.md`.

---

## 0. The short version

1. **Most of the LIVE path already exists.** The panel's BUY CE / BUY PE and every chart-order entry go through
   `ManualOrders.buy`. That writes one `signal_decision` (strategy `manual`), one MANUAL batch and one intent, and the
   account's turn runs it through `FollowerSimulator`. So every risk check, kill switch, the marketable limit, LiveGuard
   and the broker stop already apply, on PAPER, DRY_RUN and LIVE accounts. Chart orders are PAPER only because of
   **one check** (`ChartOrders.arm`, line 108).
2. **That check is not the only thing blocking LIVE.** `manual` was dropped from `live.strategies` after
   follower-risk v13. v14–v21 do not list it. So a LIVE manual buy on ZERODHA-1 is refused today by
   `ExecutionLoop.manualBuy` and by `FollowerSimulator.check` (LIVE_STRATEGY). Removing the PAPER-only check would only
   produce refusals.
3. **Today's chart trades do not show "like any other strategy", and cannot without a design change.** The index page's
   trades table, the chart markers, Sessions, the strategy matrix and the inspector all read the **live set's session**
   (PAPER-1's `trade.*` rows and `/api/sessions/{id}/positions`). A chart order trades one follower account, in
   `exec.position` with strategy `manual`. That only shows on Today and the live book. A replay is different: its chart
   trades go through the session's own OMS as strategy `chart`, so there they already show as strategy trades.
4. **Recommendation: make the drawn line a real strategy of the live set, `chart-line`** (the `chart-line-v1` of the
   brief; the repo keeps the id stable and puts the version in `config/strategy/chart-line.v1.yaml`). The line is
   hosted inside the live sessions, as the replay already does:
   - PAPER-1's copy makes the trade appear on the index page, in Sessions, the matrix and the inspector, exactly like
     ma-cross or obc;
   - SIGNAL-1's copy publishes ENTER/EXIT decisions, and `FanOut` sends them to the accounts subscribed to
     `chart-line`;
   - each account's turn sizes it by follower-risk and runs the same risk checks, kill switches, broker stop and
     reconciliation as every strategy;
   - LIVE comes from the existing Off/Paper/Live switch (V35 OFF list, the owner's global LIVE ceiling, per-account
     lists).
5. **PAPER/LIVE selectable in two layers.** The strategy switch says which accounts *may* take `chart-line` LIVE. Each
   line also carries its own **PAPER / LIVE** choice on the ticket: a PAPER line never reaches a real account. Arming a
   LIVE line shows the exact accounts, lots and rupee risk, and you type `LIVE` to confirm. You confirm every LIVE line;
   the choice never sticks.
6. **The index stop is watched by our server, not the broker.** Kite, Kotak and Upstox stops trigger on the option's
   price, not the index. So, as for every strategy, each LIVE fill gets a resting stop-limit on the premium as the
   catastrophic safety net. New for LIVE: moving the stop line must re-price that broker stop (a new `RESTOP` decision).
   There is also a second, account-side copy of the index stop and target (V56 spot exits), so a dead or restarted
   session never leaves a LIVE position without its lines.
7. **This is an execution tool, not an edge.** Chart reading as rules failed out of sample (A-391, and A-400 level
   trader: second half −1.15 L). Your own judgement may do better, but only your record will show it. So: practice in
   replay, then a PAPER drill, then DRY_RUN on ZERODHA-1, and only on your explicit request 1 lot LIVE.

---

## 1. What exists today (facts from the code)

| Piece | Where | What it does now | Matters for LIVE because |
|---|---|---|---|
| Lines table | `V38__chart_orders.sql` | `exec.chart_order` per **account** (`broker_account_id`, `copy_group_id` not null), NIFTY/SENSEX, status ARMED→TRIGGERED→OPEN→EXITING→CLOSED, `version` for compare-and-set; `exec.chart_order_event` audit | it is per account; a live-set strategy line has no single account |
| Engine heartbeat | `V40__chart_engine_beat.sql` | arm/move refused when no engine has stamped for a few seconds | keep: a LIVE line must never be armed with nothing watching it |
| Engine | `execution/ChartOrderEngine` | in `SessionRunner`, fed every index tick; buys via `ManualOrders.buy` (best-spread ATM of 3 strikes, `fixed_lots`, `safetyStopPct`), exits via `ManualOrders.exit` (CHART_STOP / CHART_TARGET); CAS on status+version; idempotency `chart:<id>:ENTER:<acct>`; void-not-late after a restart | the trigger rules (`ChartLines`) are tested and stay; the execution side moves into the session |
| Rules | `execution/ChartLines` | BREAKOUT / PULLBACK / FAR_BREAKOUT, buffer, no-chase, stop-first void; `safetyStopPct` = premium at the stop (delta ≈ 0.5) less 15 %, clamped 15–60 % | reused as is, live and replay |
| PAPER-only gate | `ChartOrders.arm` l.108 | refuses any non-PAPER account | removed only in L2, behind the mode choice |
| Manual LIVE gate | `ExecutionLoop.manualBuy` l.805, `ManualTradeController` l.158 | LIVE needs `manual` in the risk file's `live.strategies` | v14–v21 dropped it; `chart-line` will need its own entry (v22) |
| Follower risk | `FollowerSimulator.check` | kill switch → V35 OFF → daily switch → LIVE list (`LiveStrategies.effective`) → broker last entry (ZERODHA 15:10) → stale signal → capital, loss, stop risk, positions | applies to `chart-line` with no change |
| Fixed lots | `FollowerSimulator.enterFixed` | `fixed_lots` from the decision: no budget scaling, all checks still apply | the 1-lot pilot uses this |
| Replay | `ReplayChartOrders` + `TradingSession.ChartDesk` | lines in memory; buys via the session's `oms.enter("chart", …, safetyStopPct)`; trades stored with the session | the model for hosting lines in the live sessions, but `ChartDesk.buy` never calls `signals.entered` |
| Signal source | `SessionRunner` l.925–950, `SignalRecorder` | SIGNAL-1 publishes ENTER/ADD when its virtual account approves and EXIT when its position closes; PAPER-1 never publishes | `chart-line` decisions must come from SIGNAL-1's copy |
| Fan-out | `FanOut` | subscribers of the group and strategy; intent mode = subscription override, else the account's mode; DAILY_SWITCH entry target; `manual` and `desk` are never fanned out | `chart-line` is fanned out like any strategy |
| Desk trades | `V53__desk_orders.sql`, `DeskOrders` | the owner's trade to chosen accounts' paper books, PAPER only; a real account's trade goes to its **paper twin** | the precedent for "PAPER line on a LIVE account → its twin" |
| Spot exit | `V56__position_spot_target.sql`, `SpotTargets` | sells a whole position, PAPER and LIVE, every broker, when the index reaches a level (UP for CE, DOWN for PE); retries, generation | the account-side backup of the line's target, and with one change its stop |
| Broker modify | `BrokerGateway.modify`, `BrokerCapabilities.modify`, `PartlyFilledModifyRefused` | adapters can modify; nothing in the OMS re-prices a resting stop yet | needed for a dragged LIVE stop |
| Member access | `SecurityConfig.MEMBER_APIS` | `/api/execution/**` is member-reachable; `Access.mayAct` decides per tenant | today a member could arm a PAPER chart order on their own account; live-set lines must be owner-only |

---

## 2. The design choice

| | A. The line is a live-set strategy, `chart-line` (**recommended**) | B. Keep it addressed to one account and make that LIVE |
|---|---|---|
| Shows on the index page, Sessions, matrix, inspector, chart markers | yes: PAPER-1 holds it like every strategy | no: needs a second query and UI joins for `exec.position`, and it still has no session, matrix or inspector trail |
| LIVE accounts | any subscribed account, via the existing switch | the one chosen account |
| Sizing | follower-risk (budget scaled to equity), or a per-strategy fixed-lot cap | fixed lots only |
| Same strike on every account | yes (SIGNAL-1's contract) | each account picks its own best-spread ATM |
| Replay = live | yes: the same class, fed ticks and line events | no: live uses the engine, replay uses the session |
| Risk of a hand line copied to accounts you did not mean | controlled by subscriptions and the per-line PAPER/LIVE choice | none |
| Work | more (section 12) | small: change the gate, risk file v22, the UI |

**A** is what "like any other strategy" means in this platform: it has a session position, a decision trail, a place
in the live-set priority, an Off/Paper/Live row and follower sizing. **B** is a quick way to LIVE but leaves the trades
outside the strategy views, which is the half of the request it would not meet.

The account-addressed P0 path stays for now, as `manual` PAPER on a member's or the owner's own account. It is retired
or kept in L5 (decision D6).

---

## 3. How a drawn line becomes a strategy

```
 Index page chart ─ draw / drag / arm (owner) ─► POST /api/chart-lines (trading-core, operator only)
        ▲                                                  │ exec.chart_order (scope LIVE_SET, mode PAPER|LIVE)
        │ SSE: line states, fills                          │ + chart_order_event, NOTIFY chart_line
        │                                                  ▼
        │                     ┌─────────── live trading core (one process) ───────────┐
        │                     │  PAPER-1 session            SIGNAL-1 session           │
        │                     │  SessionChartLines          SessionChartLines          │
        │                     │  (same lines, same ticks, same rules: ChartLines)       │
        │                     │  oms.enter("chart-line")    oms.enter("chart-line")    │
        │                     │  → trade.position           → SignalRecorder.entered   │
        │                     │    (index page, Sessions,     (stop_pct, lots, budget,  │
        │                     │     matrix, inspector)         mode, chart_order_id)    │
        │                     └──────────────────────────────────────┬─────────────────┘
        │                                                            ▼ exec.signal_decision
        │                    FanOut: subscribers of chart-line; mode = min(line's mode, account's LIVE list)
        │                                                            ▼
        └──────────── Today / live book ◄──── FollowerSimulator per account: risk, kill, broker stop, LiveGuard,
                                              Kite/Kotak/Upstox adapter, reconciliation (our tag)
```

### 3.1 The strategy

- **Id `chart-line`.** It joins the live set's strategy list in the session config, **last** in priority, so it never
  takes capital ahead of a proven strategy. Decision D4 can change that.
- **`config/strategy/chart-line.v1.yaml`** (versioned like every strategy) holds what is not on the ticket:
  - default buffer: NIFTY 2 pts, SENSEX 6 pts;
  - default no-chase: 8 / 25 pts (`ChartLines.defaultNoChase`);
  - safety-stop margin: 15 %, clamp 15–60 %;
  - latest valid-until: 15:05;
  - futures/synthetic reference after 15:15;
  - premium budget on the ₹5 L model account (e.g. ₹1.25 L, so followers scale it as any strategy);
  - `premiumStopPct` fallback: 25.
- **Not a `Strategy.decide` implementation.** Strategies decide once per feature snapshot; a line must act on the
  **index tick** that crosses it. So it is hosted like the replay's chart desk:
  - `ReplayChartOrders` becomes **`SessionChartLines`**, persistence-backed in live, in memory in replay;
  - it is called from `TradingSession` on every `IndexTick` under the session lock;
  - it buys through `oms.enter("chart-line", …, safetyStopPct)` and sells through `oms.exit`.
  - The difference from today's replay: when the session publishes signals, the buy also calls
    `signals.entered(...)` with the sizing context below. Exits are published already: `SignalRecorder.closed` fires
    for any closed position.
- **A `StrategyFactory` for `chart-line`** is still registered (id, config hash, budget, intended lots, premium stop) so
  that every place keyed on strategy ids sees it: `LiveStrategies.running()`, the Strategies page, the V35 switch, the
  strategy-ids list and Telegram strategy kills (V46). It is the one strategy left out of the signal context's
  `budget:<strategy>` keys (4.4). Its
  `create()` returns a strategy whose `decide` holds nothing and only reports the line state, so the matrix shows
  "ARMED CE breakout 24,250 · stop 24,180 · tgt 24,390" in place of scores.
- **Contract.** The session's own ATM at the moment the entry fires (`contracts.find(underlying, atmStrike, side)`), as
  in the replay. SIGNAL-1 publishes it, and every follower buys that contract. This replaces P0's "best spread of three
  strikes". The follower path already refuses a contract whose quote is stale or whose spread is too wide.
- **Trade context.** The position's entry note is `chart #<id> BREAKOUT 24,250 ↑ crossed at 24,252.30 (owner)`. The
  exit reason is `CHART_STOP` / `CHART_TARGET` / `CHART_EXIT` (Exit now) / the usual SQUARE_OFF, KILL, LOSS_LIMIT. The
  inspector and trades table show them like any strategy's reasons.

### 3.2 Both sessions see the same lines

- PAPER-1 and SIGNAL-1 run in one process on one feed. Each holds a `SessionChartLines` over the **same** day's
  `exec.chart_order` rows (scope `LIVE_SET`). The lines are loaded on `NOTIFY chart_line`, with a 1 s reload as
  backstop; the engine's V40 beat is stamped by this loader.
- Each session's status change is its own: PAPER-1 can be OPEN while SIGNAL-1 is REFUSED (for example the signal
  account's capital is full). So the per-session outcome is recorded in a new `exec.chart_order_leg` row (session id,
  status, position id, decision ids). `exec.chart_order.status` stays the **line's** state: ARMED, FIRED, DONE,
  CANCELLED, VOID, EXPIRED.
- Idempotency: SIGNAL-1's decision key is `chart:<id>:<version>:<ENTER|EXIT|RESTOP>`, not `SignalRecorder`'s sequence
  number, so a session restart can never publish a line's entry twice.

### 3.3 What "appears like any other strategy" gives you, concretely

- the index page trades table, chart entry/exit markers, OI-tape trade bands and PCR context: PAPER-1's position;
- Sessions and the session detail: PAPER-1's and SIGNAL-1's positions and decisions;
- the strategy matrix and minute inspector: the line state at each minute;
- Today / live book / account P&L / reconciliation / ledger / Telegram: each follower's own fill, strategy `chart-line`;
- the Strategies page and the Accounts page LIVE checkboxes: a `chart-line` row like ma-cross.

---

## 4. The PAPER/LIVE selector

### 4.1 Two layers, both must say LIVE

1. **Strategy switch (owner, standing).** `chart-line` is in `live.strategies` of the account's risk file (new
   follower-risk v22; not in `default_strategies`). It is on the owner's global LIVE list (V33) and ticked on the
   account (V32). The V35 OFF switch turns it off everywhere. Nothing new: this is what every strategy needs.
2. **Line mode (per line, on the ticket): PAPER or LIVE.** Default PAPER.
   - **PAPER line**: PAPER-1, SIGNAL-1 and every subscribed *paper* book take it. A subscribed LIVE account's entry
     goes to its **paper twin** where it has one (as desk trades do, V53), otherwise it is skipped with
     `LINE_PAPER_ONLY`. No real order can come from a PAPER line.
   - **LIVE line**: subscribed accounts whose effective LIVE list holds `chart-line` take it LIVE. The rest take it on
     paper as above.

   The line's mode travels on the decision (`context.line_mode`). `FanOut` and `FollowerSimulator.check` both enforce
   it: the second check is there in case a fan-out bug lets one through.

Why per line and not only per strategy: on a hand trade the doubt is about *this setup*, not about the strategy. You
will often want to try a line on paper beside a LIVE strategy set. Per strategy alone would force a trip to the
Accounts page before every line.

### 4.2 Which accounts

- The subscribers of `chart-line` in the LIVE-SET copy group, as for any strategy. Members' accounts get it only if you
  subscribe them and tick LIVE for them.
- **Pilot: ZERODHA-1 only** (decision D3), with risk v22's per-strategy fixed-lot cap of 1 (4.4).
- DAILY_SWITCH workspaces follow their entry target as today (FanOut already handles it).
- Mirror accounts (V49) never take it (already refused).

### 4.3 The confirmation for a LIVE line

The ticket resolves the targets **before** arming, from the same code the fan-out will use (a dry fan-out, read-only):

```
LIVE line · NIFTY CE breakout 24,250 ↑ · stop 24,180 · target 24,390 · valid until 14:45
  LIVE   ZERODHA-1        1 lot  (cap)   est. premium 162  risk ≈ ₹3,400  broker safety stop 118 (−27 %)
  PAPER  PAPER-1 (model)  2 lots                            risk ≈ ₹6,800
  PAPER  Ravali twin      1 lot
  —      myzerodha        not subscribed to chart-line
Type LIVE to arm.
```

- Typed `LIVE`, the same pattern as `EXIT`. Telegram on arm, fill, every line move, exit and refusal.
- Refused at arm time:
  - the engine is not watching (V40 beat stale);
  - no LIVE target is left after resolution;
  - a target's broker session is missing (Kotak's daily TOTP);
  - after the broker's last entry (ZERODHA 15:10) less the valid-until margin;
  - the account's kill switch or the `chart-line` strategy kill is engaged;
  - the day's loss limit or the `chart-line` sub-limit (section 9) is reached.
- Moving a LIVE line needs no new confirmation **unless** it widens the stop beyond the risk confirmed at arm. Then it
  asks again with the new rupee risk. Turning a PAPER line into a LIVE one is not allowed: cancel it and arm a new
  LIVE line.

### 4.4 Sizing

- **PAPER-1 (the ₹5 L model)**: the ticket's size, as ₹ risk (lots worked out from entry→stop premium) or fixed lots.
- **SIGNAL-1 → followers**: the decision carries `budget`, `strategy_lots`, `intended_lots` and `stop_pct`, as every
  strategy's does. Followers scale with follower-risk (budget / ₹5 L × equity) and stop-risk cap (v14/v15). On top
  sits a new **per-strategy fixed-lot cap** in risk v22, e.g. `live.max_lots: {chart-line: 1}`. When set, the follower
  takes `min(scaled, cap)`. The pilot is exactly 1 lot, whatever the model size.
- v17 `fill_allocation` needs care. `fillFactor` sums the set budgets (`budget:<strategy>` in the signal context) of
  **every** LIVE-selected strategy. If `chart-line` published a set budget, ticking it LIVE would enlarge that sum and
  **shrink every other strategy's LIVE size** on that account. So SIGNAL-1 must not publish a `budget:chart-line` key:
  the line's own budget goes only on its decision's `budget` field. A strategy with no set budget gets factor 1 and is
  left out of the sum. A test must prove the other strategies' sizes are unchanged with `chart-line` ticked
  (section 11).

---

## 5. Order types and fills

| Step | How | Why |
|---|---|---|
| Trigger | the first **index spot** tick at least the buffer past the line (P0 rule, unchanged); optional 1-/3-minute close | you draw on spot; candle close as a choice for fewer fake breaks |
| Reference after 15:15 | **synthetic spot** K + C − P from the ATM call and put (or the front future) | the index print freezes in the closing period (A-189 study); a frozen spot would never trigger a stop |
| Entry order | **marketable limit**: ask + 4 ticks, 10 s timeout, what is unfilled is cancelled (risk file `orders`) | never a market order on an option (wide books, broker market protection); the OMS is limit-based and proven LIVE |
| Partial fill | the filled quantity is the position; the broker stop is sized to it (`protect` already re-sizes) | as every strategy |
| No-chase | the first tick past the line beyond the limit → VOID; on followers, LIVE entries older than `LIVE_ENTRY_MAX_AGE` are refused | no late, gapped entries |
| Stop (index) | watched by our server; on a cross: cancel the broker stop, confirm, chased sell limit (bid − buffer, re-priced every 2 s, crosses after 6) | brokers cannot trigger on the index |
| Broker safety stop | stop-limit on the premium at `safetyStopPct` (premium expected at the index stop, −15 %), resting from the fill | survives a dead server, a feed gap or a fast move |
| Target (index) | watched by our server; same chased sell. **No resting target at the broker** | two resting sells (SL + target limit) on one MIS quantity can both fill (no OCO for intraday options); the broker stop is the only resting sell |
| Line moved (stop) | new `RESTOP` decision → each follower re-prices its broker stop: `modify` where the broker supports it, else cancel-confirm-replace; a partly filled stop (`PartlyFilledModifyRefused`) is cancelled and replaced for the rest | today a dragged stop changes only our watch, not the broker stop |
| Exit now / Exit half | Exit now: the line's EXIT for all accounts (SIGNAL-1 closes its position → EXIT decision); a single account's own Exit stays on the live book | Exit half is P2 (T1/T2) |
| Square-off | 15:20 (broker rules), as every strategy | |

Premium-mode lines (drawn on the option's own chart, a true broker SL on the premium) stay a later phase. They are
useful on expiry afternoons, but they are a different instrument per account.

---

## 6. Belt and braces for a LIVE position

A LIVE position's stop must not depend on one process. Three independent layers:

1. **The session's line** (SIGNAL-1): the normal stop and target, published as an EXIT to every follower.
2. **The account's spot exits** (V56, worker-side `SpotTargets`). When a follower's `chart-line` position fills, the
   worker writes the line's target and its stop as spot exits on that position. The target is a plain V56 row (UP for
   CE, DOWN for PE). The stop needs V56 widened to **two rows per position** (kind TARGET/STOP, V59), because V56's
   primary key is the position. If SIGNAL-1 dies, restarts or loses the position, the worker still sells at the index
   level, with V56's tested retries ("whichever comes first"; a sale already done is "not flattened here", not a
   failure). A line move updates both rows (generation bump).
3. **The broker's resting stop-limit** on the premium, re-priced on every stop move (`RESTOP`).

Plus the square-off at 15:20 and the account's open-loss stop (v11) as for every strategy.

---

## 7. Failure modes

| Case | What happens | Built where |
|---|---|---|
| **Index feed gap** (no reference tick > 3 s) | no new entries (red banner on the chart); stops fire on the first tick back; layers 2–3 still act; > 60 s with an open LIVE position → Telegram alert | `SessionChartLines` (the session already has `secondsSinceSpot`) |
| **Option quotes stale** | the follower refuses the entry (quote age, spread); exits chase on the broker's own quotes (LIVE adapters) | exists |
| **Line touched 15:15–15:30** | no entry can fire: valid-until ≤ 15:05 and broker last entry 15:10 (ZERODHA; Kotak/Groww 15:05); stops and targets use the synthetic reference from 15:15; whatever is open is squared off 15:20 | config v1 + `ChartLines` reference switch |
| **Duplicate trigger** (two ticks, two tabs, a restart overlap) | CAS on line status + version; decision key `chart:<id>:<version>:<action>` (unique); one batch per decision; intent key per account; one session instance | exists + new key |
| **Line moved while the buy is filling** | as P0: the new lines apply from the next tick; a stop crossed during TRIGGERED sells on the first tick after the fill | exists (`ChartLines`, engine rules) |
| **Session restart mid-trade** | lines reload from the DB; an ARMED line crossed while down is VOID (never late); an OPEN line whose stop was crossed exits on the first tick. **Check first:** whether PAPER-1/SIGNAL-1 restore virtual positions on restart or close them as SESSION_STOPPED. If they close them, SIGNAL-1 would publish an EXIT to followers, as it already would for every strategy; layer 2 keeps the follower's stop and target either way | to verify in L1 |
| **Worker restart mid-trade** | `ensureProtected` re-arms missing broker stops; V56 rows resume; an intent waiting at the broker is resumed by its tag | exists |
| **Broker session lost** (Kotak TOTP, Kite token) | entry refused for that account; an exit is not counted as a try and is retried until login (as V54/V56) | exists |
| **Kill switch** (account) | no entry; open positions keep their stops; ARMED lines skip that account | exists |
| **`chart-line` strategy kill** (Telegram V46) or V35 OFF | ARMED lines cancelled; exits always run | small: cancel lines on kill |
| **Daily loss reached** | entries refused; v11 open-loss stop sells everything | exists |
| **Capital full** (the strategies hold it) | the follower refuses with CAPITAL; PAPER-1 may still hold it (the model shows what you missed); shown on the line's account list | exists |
| **Reconciliation** | orders carry our tag, so they reconcile as strategy orders (not as untagged hand trades); positions are keyed by strategy, so a `chart-line` position never mixes with a strategy's on the same index | exists |
| **Engine not watching** | arm and move refused (V40 beat) | exists |
| **Member view** | members see `chart-line` trades in the trades table as % of premium like any strategy; the drawing panel is never shown; with V57 full view on they see the lines read-only; arm/move/cancel/exit are operator-only and outside `MEMBER_APIS` | new endpoints in trading-core |

---

## 8. Members and security

- New owner endpoints under **`/api/chart-lines`** in the trading core (operator role). They are not under
  `/api/execution/**`, which `MEMBER_APIS` opens to members:
  - `GET ?day=`
  - `POST` (arm)
  - `POST /{id}/move`
  - `POST /{id}/cancel`
  - `POST /{id}/exit`
  - `GET /preview` (resolved targets, lots, ₹ risk)
- `GET /api/chart-lines` is added to the **full-view** list (V57) for drawing lines read-only. It is not in
  `MEMBER_CHART_GETS`. Writes never are.
- The P0 account endpoints stay as they are (PAPER, `Access.mayAct`) until L5.
- Tests: a member token gets 403 on every write. With full view on, a member gets 200 on the read and 403 on the
  writes. With full view off, the read is 403 too.

---

## 9. Risk controls specific to hand lines

- **Loss sub-limit** (decision D5): risk v22 `capital.strategy_daily_loss: {chart-line: 10000}`. Realised plus open
  `chart-line` loss on the account at or past it means no new `chart-line` entry today. The strategies keep trading, and
  the account's own limit (22 % of equity) still covers everything.
- **At most 1 working line per index** (P0's unique index, now per scope) and at most 2 open `chart-line` positions per
  account. They use the account's 3 open-position slots like any strategy.
- **No widening without asking**: a stop moved away from the price beyond the confirmed risk needs the LIVE
  confirmation again (4.3). Every move is in the event log; the journal reports widenings separately.
- **Optional cool-down** after two `chart-line` stops in a row: no arm for 15 minutes. Off by default.
- **Algo rules**: orders go out from the account's static IP with our tag, a handful per day. Confirm with Zerodha
  before L4, as in the 14 Nov plan. It is an API order fired on a price condition.

---

## 10. Schema migrations (next free: V58; no V58+ exists in any worktree as of 28 Nov)

| Version | Change |
|---|---|
| **V58__chart_line_strategy.sql** | `exec.chart_order`: add `scope` (`ACCOUNT` / `LIVE_SET`, default `ACCOUNT` = today's rows), `strategy_id` (default `manual` for old rows, `chart-line` for new), `line_mode` (`PAPER` / `LIVE`, default `PAPER`), `live_confirmed_by`, `live_confirmed_at`, `confirmed_risk`, `reference` (`SPOT` / `SYNTH` / `FUT`); make `broker_account_id` and `copy_group_id` nullable with a check (ACCOUNT ⇒ both set, LIVE_SET ⇒ copy group set); widen status with `FIRED` / `DONE` for live-set lines; new unique index `chart_line_one_active (underlying) where scope = 'LIVE_SET' and status in (working)`. New `exec.chart_order_leg` (chart_order_id, session_id, status, position_id, entry/exit decision ids, refusal, updated_at; primary key (chart_order_id, session_id)). |
| **V59__restop_and_spot_stop.sql** | `exec.signal_decision.action` and `exec.trade_intent.action` checks widened with `RESTOP`. `exec.position_spot_target`: primary key → (position_id, kind), add `kind` (`TARGET` / `STOP`, default `TARGET`) and `chart_order_id` (nullable); the watcher reads both rows. |
| (V60, only if wanted) | journal fields (setup tag, screenshots) if the journal of the 14 Nov plan section 8 is built. |

Config, not schema: `config/strategy/chart-line.v1.yaml`; `config/risk/follower-risk.v22.yaml` (v21 plus `chart-line`
in `live.strategies` and not in defaults, `live.max_lots`, `capital.strategy_daily_loss`); the live set's session
config gains `chart-line` last. Each is a new versioned file, never an edit.

---

## 11. Tests

**Unit**
- `ChartLines` (exists) plus the synthetic reference switch at 15:15.
- Mode resolution, PAPER line × LIVE account: twin, or skip.
- The fixed-lot cap with follower scaling.
- `RESTOP` pricing.
- No `budget:chart-line` key in SIGNAL-1's context, and the other strategies' `fillFactor` unchanged when
  `chart-line` is selected LIVE.

**Integration (Testcontainers)**
1. A LIVE_SET line in a PAPER_LIVE session pair → a PAPER-1 `trade.position` (shows in `/api/sessions/{id}/positions`).
   SIGNAL-1 publishes an ENTER with stop_pct, line_mode and chart_order_id. FanOut gives a PAPER follower and a DRY_RUN
   follower their intents, and both fill. The stop line crossed → EXIT on all three.
2. A PAPER line with a LIVE account subscribed → its twin trades, and the real account gets no intent (and
   `FollowerSimulator.check` refuses a forged one).
3. A stop dragged → `RESTOP` → the DRY_RUN broker stop is modified; on a partly filled stop it is cancelled and
   replaced.
4. A session restart with an OPEN line → no second ENTER (decision key); stop crossed while down → exit on the first
   tick.
5. SIGNAL-1 killed with a follower open → the V56 STOP row sells at the index level.
6. Kill switch, strategy kill, V35 OFF, loss sub-limit, after 15:10, stale feed: each refuses or cancels as in
   section 7.
7. Member 403s (section 8).
8. LIVE adapter path against the simulators, as `KotakTargetLiveIT` does: tag echo, product MIS, stop cancelled before
   the sell, net zero.

**Replay** (own-capture tick days only, as you asked on 1 Nov)
- `bin/replay-desk` with `chart-line`: a scripted set of ~8 lines on 5 tick days (breakout CE, dip PE, gap through
  no-chase, stop first, a dragged stop, a 15:15 expiry stop on the synthetic reference, a restart). Fills must match the
  paper simulator.
- A past live day's lines replayed from `chart_order_event` (arm and move times) give the same trades.

**PAPER drill** (live market, PAPER only)
- 5 sessions with you drawing: PAPER-1 plus the paper twins.
- Every arm, move, fill and exit must show in the index page trades table, Sessions, the matrix, Today and the event
  log, with matching numbers.
- Then **2 sessions DRY_RUN on ZERODHA-1**: the whole live path up to the broker call, real funds and quotes, orders
  simulated.

**LIVE pilot** (only on your explicit request)
- ZERODHA-1, 1 lot, at most 2 LIVE lines a day.
- Before the first: risk v22 on the account, owner LIVE tick, account tick, Zerodha algo check.
- After each day: Kite order book vs our orders (all tagged), the broker stop present while open, slippage vs the line.
- Review after 10 sessions.

---

## 12. Phases

| Phase | Builds | Done when | Size |
|---|---|---|---|
| **L0 prep** (no schema; done 28 Nov, e92a1ac, see 12.1) | `chart-line.v1.yaml`; `chart-line` `StrategyFactory` (no-op decide, line state); replay strategy id `chart` → `chart-line` (old replay sessions keep `chart`); follower-risk v22 file drafted, assigned to no account | replay desk trades as `chart-line`; build green | ~1 day |
| **L1 strategy in the live set (PAPER)** (built 28 Nov, see 12.2) | V58; `SessionChartLines` (from `ReplayChartOrders`, DB-backed, NOTIFY + 1 s reload, V40 beat) in PAPER-1 and SIGNAL-1; `signals.entered` for line buys; `chart_order_leg`; `/api/chart-lines` (operator); the panel's "Live set" scope; lines forced PAPER | IT 1, 4, 6, 7; a trade shows on the index page, Sessions, matrix and inspector; followers get PAPER intents only | ~4 days |
| **L2 LIVE plumbing, no live orders** | line mode on decisions; FanOut and `check` enforcement; paper-twin routing; V59 + `RESTOP` (modify / cancel-replace); V56 STOP rows from fills; synthetic reference after 15:15; strategy kill cancels lines; `strategy_daily_loss` and `max_lots` in `FollowerSimulator`; the LIVE confirmation dialog with the dry fan-out preview | IT 2, 3, 5, 8; unit tests; the full reactor build green | ~4–5 days |
| **L3 practice and drill** | scripted replays; 5 PAPER sessions; 2 DRY_RUN sessions on ZERODHA-1 | every number matches across views; no orphan line states; you sign off | ~1 week of sessions |
| **L4 LIVE pilot** | ZERODHA-1 on risk v22; the owner ticks `chart-line` LIVE (global and account) | **only on your explicit request**; 10 sessions reviewed | config + 1 day of checks |
| **L5 tidy** | decide P0's account path (keep as `manual` PAPER for members, or retire); journal (V60) | your choice | ~2 days |

### 12.1 L0 as built (28 Nov 2026, committed e92a1ac)

- `config/strategy/chart-line.v1.yaml` (version `chart-line-v1`): buffers 2 / 6, no-chase 8 / 25, latest valid-until
  15:05, synthetic reference from 15:15 (D7), safety stop 15 % margin clamped 15–60 %, line budget ₹1.25 L, fallback
  premium stop 25 %, single target (D8), priority last (D4). The loader refuses a file that breaks D4, D7 or D8.
- `strategy-egb`: `ChartLine` (id `chart-line`, decide places no orders and reports IDLE, or CONFIRMED while a position
  is open), `ChartLineConfig`, `ChartLineFactory`, `ChartLineProvider` (registered in the ServiceLoader file).
  `premiumBudget()` is NaN on purpose, so no `budget:chart-line` set budget reaches the followers (4.4). The line's
  budget is `lineBudget()`. No session config lists `chart-line` yet: that is L1.
- Replay: `ReplayChartOrders.STRATEGY` = `ChartLine.ID`, so the replay desk's trades are stored as `chart-line`.
  Replay sessions stored before 28 Nov keep `chart`.
- `config/risk/follower-risk.v22.yaml`: v21 plus `chart-line` in `live.strategies` (not in the defaults),
  `live.max_lots: {chart-line: 1}` and `capital.strategy_daily_loss: {chart-line: 10000}`. The risk parser skips keys
  it does not know, so `FollowerRisk.load` now **refuses** any file carrying either key until L2 builds the two limits.
  The file therefore cannot be put on an account with its 1-lot cap silently off. No account uses it. Accounts change
  risk file only through a migration.
- Tests: `ChartLineTest` (strategy-egb) and `FollowerRiskV22Test` (execution).

### 12.2 L1 as built (28 Nov 2026, branch `feat/chart-line-l1`, not committed)

Changes from sections 3 and 10, with the reason:
- **Own tables, not new columns on `exec.chart_order`.** `V58__chart_line_strategy.sql` adds `exec.chart_line`,
  `exec.chart_line_leg` and `exec.chart_line_event`. P0's `ChartOrderEngine` reads every working `chart_order` row of
  the day, so live-set rows there would have been picked up by it. P0 is untouched.
- **No NOTIFY.** The API runs in the same process as PAPER-1 and SIGNAL-1. After every write it tells both sessions to
  read the lines at once. Each session also reads them every second on its heartbeat. Arm is refused when the session
  has not read them in the last 5 s.
- **One working line per index and day** (the index includes `session_date`). Each session closes earlier days' lines
  when it starts, so a line left working by a stopped service never blocks the next day.
- **Restart, checked (section 7's open question).** A live session does **not** restore positions. On stop it sells
  them as SESSION_STOPPED, and SIGNAL-1 then publishes an EXIT to followers, as it does for every strategy. A restarted
  session marks its earlier session's working legs LOST. It takes only lines it saw ARMED, so it never re-enters a fired
  line. The ENTER decision's key is `<copy group>:chart:<line id>:ENTER` and is unique, so a line's entry can never
  publish twice.
- **Follower size.** The decision's budget is the model's own spend (lots × lot size × ask), with `strategy_lots` =
  `intended_lots` = the ticket's lots. A follower then takes the same share of its equity as the model. No
  `budget:chart-line` set budget is published (4.4). The factory's NaN budget is stored as null and dropped.

Built:
- `execution`: `ChartLineStore`. `FanOut` makes chart-line intents for PAPER subscriptions only.
  `FollowerSimulator.check` refuses any other chart-line intent with `LINE_PAPER_ONLY`.
- `app-trading-core`:
  - `LiveChartLines`: the per-session host, built on the `ChartLines` rules.
  - `TradingSession`: starts the host, passes it index ticks, reloads it on the heartbeat. It buys through a
    `chartBuy` shared with the replay desk. On SIGNAL-1 it publishes through `SignalRecorder.enteredOnce`.
  - `SessionRunner`: attaches the host to PAPER-1 and SIGNAL-1 when `chart-line` is in the strategy files.
    `autotrade.chart-lines.enabled=false` turns it off.
  - `ChartLineController`: `/api/chart-lines`, operator-only. The read is also open under the full view (V57).
- `application.yml`: `chart-line.v1.yaml` is last in the live set (D4).
- UI: the chart-order panel's account list starts with **Live set (chart-line)** on `/api/chart-lines`. Each line
  shows the line's state and every session's outcome. `chart-line` is in `STRATEGY_INFO` as CHT.
- Tests:
  - `LiveChartLinesIT` (7). Both sessions trade a line; SIGNAL-1 publishes once; only the PAPER follower gets the
    intent. Also: restart never re-enters a fired line; a line cancelled between reads is never bought; OFF cancels;
    expiry; Exit now; no-chase void with one working line per index; earlier days are closed.
  - `ChartLineFollowerIT`: PAPER-only fan-out, and a forged DRY_RUN intent is refused.
  - `ChartLineControllerTest`.
  - `SecurityConfigTest`: member 403 on every write; the read only with the full view on.

Not covered:
- The real `TradingSession.LineDesk` publish code: the IT's desk mirrors it.
- A replay on tick days: that is L3.
- The panel in a browser.
- Not deployed. GCP needs V57 and V58, and a restart after market hours, on the user's request.

### 12.3 L2 part one as built (28 Nov 2026, branch `feat/chart-line-l1`, not committed)

- **Line mode (D2).**
  - Arm takes `mode` PAPER (the default) or LIVE. A LIVE line needs `confirm: "LIVE"`, and it records who confirmed
    it, when, and the rupee risk the ticket showed.
  - Dragging a LIVE line's stop away from its entry needs `confirm: "LIVE"` again (`LIVE_RECONFIRMED` event).
  - The ticket on the Live set has a PAPER/LIVE choice and "type LIVE to arm". A LIVE line shows a LIVE badge.
  - Turning a PAPER line into a LIVE one is not possible. Cancel it and arm again.
- **Enforcement.**
  - The decision carries `line_live`. FanOut sends a PAPER line to PAPER subscriptions only (a real account's own
    paper twin takes it where the twin subscribes), and a LIVE line to every subscriber.
  - `FollowerSimulator.check` refuses a non-PAPER chart-line intent whose decision is not `line_live` (LINE_PAPER_ONLY).
    A LIVE line still has to pass the account's LIVE strategy list (risk file ∩ owner ∩ account), as every strategy does.
- **v22 limits (D3, D5), enforced.**
  - `FollowerRisk.StrategyLimits` parses `live.max_lots` and `capital.strategy_daily_loss`, and refuses bad values.
  - The L0 load guard is gone, so v22 loads. It is still on no account.
  - A DRY_RUN or LIVE entry is capped at the strategy's lots (chart-line: 1). A strategy whose own net today (realised
    plus open at the bid) is at or past its limit gets no entry or add (STRATEGY_DAILY_LOSS).
- **`RESTOP` (V59: `RESTOP` added to the action checks).**
  - A dragged stop on a held line makes SIGNAL-1 publish one RESTOP per line version (key `chart:<id>:<version>:RESTOP`)
    with the new `stop_pct` (`ChartLines.safetyStopPct` at the signal's entry premium).
  - FanOut treats it like an exit (any subscription time).
  - The follower sets its position's `stop_pct` and calls `protect`, which modifies the broker stop or cancels and
    replaces it. It never sells. With no position held, the intent is skipped (NOT_HELD).
  - Found and fixed on the way: the follower's dispatch sent every action other than ENTER and ADD to `exit()`, so a
    new action would have sold.
- **Tests.**
  - `LiveChartLinesIT` (10 cases), including a LIVE line reaching the DRY_RUN follower and RESTOP published once.
  - `ChartLineFollowerIT` (2 cases): a LIVE line at 1 lot on v22, RESTOP moves `stop_pct` without selling, and the
    ₹10K limit refuses the next entry.
  - `FollowerRiskV22Test`, and `ChartLineControllerTest` (`line_live` in the entry).
- **Not yet built (L2 part two).**
  - V60: index stop rows on V56 spot exits, so a follower sells at the stop line even if SIGNAL-1 dies. V59 now
    carries RESTOP alone.
  - The dry fan-out preview behind the LIVE confirmation. Today the ticket says which accounts can trade LIVE, but
    does not list them.
  - The synthetic K+C−P reference after 15:15 (D7).
  - A `chart-line` strategy kill (V46) cancelling ARMED lines. Today V35 OFF cancels them, and a kill refuses the
    entries.
  - A broker-simulator test of RESTOP's modify and cancel-replace (IT 3). `BrokerVenue.protect` has that logic
    already, but no chart-line test drives it.

### 12.4 L2 part two as built (28 Nov 2026, branch `feat/chart-line-l1`, not committed)

- **Strategy kill cancels lines.** An engaged STRATEGY kill switch of `chart-line` in the owner's tenant (Telegram
  `/kill`, V46) is read with the lines each second, outside the session lock. Waiting lines are cancelled with the
  kill's reason, and no entry fires, as with V35 OFF.
- **Dry fan-out preview (4.3).**
  - `GET /api/chart-lines/preview?mode=` (operator) lists every enabled chart-line subscriber and what a PAPER or LIVE
    line would do there (`ChartLinePreview`, read-only): PAPER, DRY_RUN, LIVE at its lot ceiling, or nothing with the
    reason (not subscribed as PAPER, LIVE trading off, chart-line not in its LIVE list, risk file unreadable).
  - The ticket shows that list, with the rupee risk at each LIVE account's lot ceiling.
  - A LIVE arm is refused when no account would take the line LIVE.
- **Synthetic reference after 15:15 (D7).** From the strategy file's `reference.synthetic_from` (15:15) the lines ignore
  the frozen index ticks. Held positions are checked on the feature snapshot's `syntheticSpot` (strike + call mid −
  put mid, both sides quoted within 60 s). The stop event says "synthetic K+C-P".
- **Found: the live sessions take no new entry after 14:45** (paper-risk v69 and signal-source v3,
  `no_new_entries_after`). So a line crossed between 14:45 and the strategy file's 15:05 would have been refused in both
  sessions and never reached the followers. A line's valid-until is now capped at the earlier of the file's latest and
  every line session's last entry (14:45 today). `chart-line.v1.yaml` keeps 15:05 as its own ceiling.
- **Tests.**
  - `LiveChartLinesIT` (12 cases): the kill switch, and the 15:15 switch to the synthetic price.
  - `ChartLineFollowerIT`: the preview.
  - `ChartLineControllerTest`: the valid-until cap.
- **Still not built.**
  - **V60 index stop rows.** These would put the line's stop on the followers' side (V56's watcher), so a follower
    sells at the stop line even if SIGNAL-1 dies without publishing an exit. Left for its own step: it changes the
    primary key of a table already deployed (V56). The watcher is keyed by `position_id` in its SQL and its look-back
    map, and it reads `md.index_tick`, which would also need the synthetic price after 15:15.
  - Until then, a follower's open chart-line position is protected by its broker premium stop (`stop_pct`, moved by
    RESTOP), the account's loss limits and the square-off. A SIGNAL-1 that stops cleanly also publishes an EXIT
    (SESSION_STOPPED).
  - The broker-simulator test of RESTOP's modify and cancel-replace (IT 3): done 28 Nov, see 12.5.

### 12.5 V60 index stops on the followers' side (28 Nov 2026, branch `feat/chart-line-l1`, not committed)

- **`V60__position_spot_stop.sql`: its own table, `exec.position_spot_stop`**, shaped as V56's `position_spot_target`
  plus `chart_line_id` (no foreign key, so it never blocks the stop). This differs from section 10's
  "primary key (position_id, kind)" on V56: V56 is deployed and keyed by `position_id` in its watcher and API, so the
  trader's spot target stays exactly as it is.
- **`SpotTargets` takes a kind.** TARGET is V56 and unchanged. STOP is V60: table, exit reason `SPOT_STOP`, actor
  `spot-stop-watch`, audit `SPOT_STOP_SELL`. `SpotTargets.stops(...)` gives the stop watcher. `setStop` writes the
  row with the direction reversed (a CE sells at or below the level, a PE at or above). It is not refused when the
  index is already there (it then sells at the next look), and it leaves a stop that is already selling alone.
- **Who writes the rows.**
  - SIGNAL-1's ENTER and RESTOP carry `index_stop` = the stop line plus its buffer beyond it (`TradingSession.indexStop`):
    the level at which the session's own stop fires.
  - A follower's filled chart-line entry writes its STOP row at that level, and a RESTOP moves it. A failure is logged;
    the broker stop protects the position meanwhile.
- **The execution service's `spotStopWatch`** runs every second beside `spotWatch`. It sells through
  `ExecutionLoop.exitAtSpotStop`, the same per-position exit path. `SPOT_STOP` is a person exit: a paper sale needs a
  fresh bid and is never made at the entry price.
- **Not after 15:15.** This watcher reads `md.index_tick`, which freezes in the closing auction, so from 15:15 it does not
  fire. Then SIGNAL-1 (on the synthetic K+C−P), the broker premium stop and the brokers' square-off (ZERODHA 15:20) cover
  the position. A synthetic price in the worker would be a further step.
- **Tests.**
  - `SpotTargetsIT`: a PE's stop sells when the index comes back through it, a RESTOP moves it, the spot target is
    untouched, and V56's wording is unchanged.
  - `ChartLineFollowerIT`: an entry writes "DOWN 23068", and a RESTOP moves it to 23083.
  - `ChartLineControllerTest`: `index_stop` on ENTER and RESTOP, for a call and a put.

**IT 3, RESTOP at the broker (28 Nov 2026, `BrokerVenueIT`, Kite simulator, DRY_RUN follower).**
- One stop slice: the broker's modify moves the trigger 75 → 85 in place. Nothing is placed and nothing sold.
- Two stop slices (over the freeze quantity): both are cancelled and placed again at 85, for the whole 2,600.
- A modify the broker refuses (`INPUT_ERROR`, as for a partly filled stop): cancelled and placed again.
- Nothing held: the intent is skipped (NOT_HELD) and the broker sees no request.
- In every case the broker stays long the whole position.

### 12.6 L3 scripted replays (28 Nov 2026, own-capture tick days 20, 23, 25, 26, 27 Nov)

How:
- `bin/replay-desk` (strategies off, paced at 300x, paused at 09:30) on each day. A driver drew three NIFTY lines a day
  through the replay's chart-order API:
  - L1: a CE breakout 12 pts above the index (stop 30 below the entry, target 60 above);
  - L2: a PE breakout 12 pts below (its stop dragged 10 pts nearer once open);
  - L3: a CE pullback 15 pts below the index.
- The replay trades them on its own paper account as `chart-line`.
- The driver is `scratchpad/l3/replay_lines.py` (not in the repo).

Results:
- **15 lines, 13 trades, 2 voids, no errors.**
  - The two voids are both L2 PE breakouts (25 and 26 Nov), voided correctly: the index reached the stop line
    (25,755.05 and 25,801.05) before the entry.
  - Of the 13 trades, 7 hit their target and 6 their stop. Gross +₹3,900 on 1 lot each. These are mechanical test
    lines, not trading decisions: no edge is claimed.
- **Every trigger at the right index level.**
  - Breakouts at the buffer past the entry and within no-chase (e.g. 25,828.55 for 25,826; 25,871.9 for 25,874).
  - Pullbacks at their line (25,792.0 for 25,792).
  - Stops at the buffer past the stop line, the dragged stops included (23 Nov 25,642 → 25,632, stopped at 25,635.2;
    20 Nov 25,536 → 25,526, stopped at 25,528.2).
  - Targets at their line.
- **Every fill equals the captured book.** All 13 entries equal `md.option_tick`'s ask within 2 s after the trigger.
  All 13 exits equal its bid from 1 s before to 5 s after the stop or target event.
- **Not covered by these replays.** The replay desk runs the line rules and the paper fills (`ReplayChartOrders`), not
  the live host: DB lines, both live sessions, SIGNAL-1's ENTER and RESTOP, the followers, V60. `LiveChartLinesIT`,
  `ChartLineFollowerIT`, `BrokerVenueIT` and `SpotTargetsIT` cover that host, and so will the PAPER drill.

Still to do in L3, both needing the branch deployed to GCP (V57–V60) after market hours on the user's go-ahead:
- the 5 PAPER sessions with the owner drawing;
- 2 DRY_RUN sessions on ZERODHA-1.

### 12.7 Principal review, 28 Nov 2026 (three independent reviews: session host, follower path, UI/UX)

**Fixed.**
- **Critical: a LIVE line's EXIT never reached LIVE or DRY_RUN followers.** FanOut's line-mode filter needs `line_live`,
  which the signal's EXIT does not carry. So target, Exit now, square-off and session stop would have left real positions
  to the backstop stops. An EXIT now reaches every subscriber, and one holding nothing skips it.
- **The session race.**
  - A line could go DONE while the other session was buying it. Now `ChartLineStore.claim` fires the line and writes the
    session's TRIGGERED leg in one statement. `doneIfFlat` locks the line row before reading the legs.
  - A session never claims a line twice, so a refused session never buys later.
- **Stale reloads.** A read older than one already applied (by version), or of a line the session has dropped, is
  ignored. It could revert a dragged stop and publish a wrong RESTOP.
- **Stuck FIRED.** A buy that throws becomes a REFUSED leg. Exit now ends a fired line nobody holds, which no longer
  blocks the index for the day.
- **Cancel and Exit now** are no longer refused because a session is slow or restarting. Arm and move still are.
- **Timeouts.** Chart-line statements time out after 2 s (`ChartLineStore`). They run under the session lock.
- **A stop dragged before the buy filled** is published (RESTOP) once it fills, not lost.
- **RESTOP on the follower.**
  - It checks the contract. It never moves a stop to or above the bid: the old stop stays and the line's exits sell.
  - A broker refusal puts the old stop back. It never takes the entry path's emergency sell and account kill.
  - The V60 index stop moves first, with the held position's side.
- **V60 coverage.** The index stop is written wherever a chart-line position is created (`insertPosition`: entry,
  fixed, straddle, resumed, adopted late fill).
- **`max_lots`** now also caps adds (latent today: chart-line has no adds).
- **Preview.** It shows nothing for accounts the follower's check refuses: V35 OFF, a kill switch, a real account with a
  PAPER override. A LIVE arm needs the rupee risk the ticket showed. Valid-until accepts H:mm.
- **UI.**
  - "PAPER or LIVE per line" in the header and dropdown.
  - "LIVE" in the lines' labels on the chart.
  - Each follower account's outcome on the line (mode, state or refusal, position, net).
  - LOST and REFUSED in red, with a warning to check the Accounts page.
  - The real-money risk summed over the LIVE accounts, shown and sent as the confirmed risk.
  - Dragging a LIVE line's entry or stop further apart asks again in points; a cancel sends nothing.
  - A typed LIVE is cleared when the account, lines or lots change. LIVE is accepted in any case (phones). Why Arm
    waits is shown.
  - The Live set is the default only while it can take lines, and the pick is remembered.
  - Live-set wording for the "not reading" state. FIRED is a working status. Exit now says it sells on every account.
- **Tests.**
  - `LiveChartLinesIT` (16): the claim, a stale read, the delayed RESTOP, Exit now ending an unheld line.
  - `ChartLineFollowerIT`: the LIVE EXIT reaching the DRY_RUN account, and RESTOP above the bid.
  - `BrokerVenueIT` (51): a RESTOP refused twice keeps the old stop, with no emergency sell and no kill.

**Left open, on purpose.**
- The session-end refresh can record LOST instead of CLOSED: paper fills land after the feed ends.
- Lots 0 can be published when the book allows less than a lot. This is the same as every strategy; followers size from
  the budget.
- `move` and `reconfirm` are two statements.
- The preview lists every tenant's subscribers (the operator only).
- `max_lots` does not cap straddles (latent).
- V60 stops are not shown in the live book.
- The V60 watcher is blind after 15:15.
- The drag re-confirmation shows points, not rupees: the lot size is not in the drag's context.

Each phase is its own branch and merge. Deploys to GCP after market hours, as always, and only when you ask. GCP is at
flyway 56; V57 (member view) goes first.

---

## 13. Decisions (accepted 28 Nov 2026)

**All eight accepted as recommended on 28 Nov 2026.** The user's words: "Yes, accept all". L0 started the same day.

| # | Question | Decision (accepted 28 Nov 2026) |
|---|---|---|
| D1 | A line as a live-set strategy fanned out to subscribed accounts (A), or one line per account (B)? | **A** (accepted): it is what makes the trades appear like any strategy |
| D2 | PAPER/LIVE per line, per strategy, or both? | **Both** (accepted): the strategy switch is the ceiling, the line chooses inside it; default PAPER |
| D3 | First LIVE account? | ZERODHA-1 only, 1 lot (risk v22 `max_lots`) (accepted) |
| D4 | `chart-line`'s place in the live-set priority? | Last (accepted): it never takes capital before a proven strategy |
| D5 | A `chart-line` loss sub-limit inside the account's limit? | Yes, ₹10K on ZERODHA-1 (accepted) |
| D6 | P0's per-account path afterwards? | Keep it as `manual` PAPER for members' own practice; LIVE only through `chart-line` (accepted) |
| D7 | Reference after 15:15? | Synthetic K + C − P (accepted; it tracks the closing auction; the future carries basis) |
| D8 | Target as a single exit, or T1 half + T2 rest with the stop to entry? | Single exit first; T1/T2 after the pilot (accepted) |

---

## 14. What this plan does not change

- No working strategy changes, and the other strategies' LIVE sizes are unchanged (`fillFactor` test).
- Replays and shadows never read the V35 switch. `chart-line` in a replay trades only the replay's paper account.
- PAPER only until L4, and L4 only on your explicit request.
- zt-tiger-v2 untouched. No new migration edits an applied one.

---

## 15. Changes of 29 Nov 2026 (user requests)

- **The stop counts only once bought** ("it should enter when it reaches the entry point, not exit when it hit stop loss
  first"): a waiting line no longer voids when the index reaches its stop line first; it keeps waiting for its entry
  (`ChartLines.onArmed`, `Event.VOID_STOP_FIRST` removed). Still voided: a first tick past the entry beyond the no-chase
  limit, at the target, or a pullback whose first tick past the entry is already at the stop. Applies to the live set
  (`LiveChartLines`), the replay desk (`ReplayChartOrders`) and P0's per-account engine (`ChartOrderEngine`).
- **Bracket: several waiting lines per index** ("I can have multiple line strategies"; chose "first fill cancels rest"):
  up to `ChartLineStore.MAX_WAITING` = 3 waiting lines per index on the live set and in a replay. One trade per index:
  while a line is FIRED (buying, held or selling) the others wait and no new line can be armed; the first buy that fills
  cancels the other waiting lines (`cancelSiblings`); a refused or unfilled buy leaves them waiting. V62 replaces the
  unique index "one ARMED or FIRED line per day and index" by "one FIRED line per day and index"; `arm` and `claim` take a
  per-day-and-index advisory lock. P0's per-account path (`exec.chart_order`) keeps one order per account and index.
- **Rollback note:** V62 is not undone by an image rollback. An image older than V62 on a V62 schema arms more than one
  waiting line without complaint and never cancels the others; one FIRED line per index still holds.
- **Replay desk:** its controls sit right above the chart; Restart is offered only once the first tick is replayed (a
  Restart while the day was still opening failed after 2 minutes and left the desk idle); the empty chart says what is
  loading.
- **A chart line's buy follows the option** ("yes add the re-pricing for chart lines", after 27 Nov 10:30:39: the NIFTY
  25800 PE breakdown's buy, priced at 178.90, never filled as the ask ran 179.75–181.95 in its 10 s): within the entry
  timeout the limit follows the ask, at most 2 % above the first price. Live set and replay: `OrderManager#repriceEntriesOf`
  (A-615's slice re-price for `chart-line` only; v69's `entry_slice_max_drift_pct` 2, timeout 10 s). Followers:
  `ChartLines.ENTRY_CHASE` (every 2 s, cap 2 % over the first limit) — PAPER on the captured book (`CapturedEntryFill`),
  LIVE by modifying the broker order (`BrokerVenue`; a partly filled order is not re-priced). Every other strategy keeps
  its fixed limit (A-615 FAIL for them).
