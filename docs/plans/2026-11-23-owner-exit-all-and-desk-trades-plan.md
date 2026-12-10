# Owner controls: exit every open position, and place manual trades into all or chosen accounts

23 Nov 2026. Request (user, as owner): "I should be able to exit all the open positions, live/paper, and also manually
able to create trades and apply to all/selected traders paper/live."

Two features with very different risk. Exiting reduces risk and is mostly built. Placing trades into other people's
accounts adds risk, has no tested edge, and has a legal side. They are planned and shipped separately.

---

## 0. The honest summary

| | Exit everything | Desk trades into many accounts |
|---|---|---|
| Built today | ~80 %: admin exit desk on main since 20 Nov (9c086c1), deployed | ~25 %: single-account manual buy and chart orders |
| Missing | engine positions (PAPER-1, SIGNAL-1), one-tap "everything", a PAPER drill, Telegram switched on | multi-account order model, sizing per account, group exit, preview, consent, member notice |
| Risk of the feature | low (it sells) but real: thin 0-DTE books, rate limits, freeze quantity | high: real money in other people's accounts, on one person's judgement, at once |
| Effort | 2-3 days | PAPER 6-8 days, LIVE +4-5 days and drills |
| Blocker | none | **legal check before LIVE for anyone who is not you or your immediate family** (section 5) |

My recommendation: finish "exit everything" now. Build desk trades PAPER-only first, measure them as their own strategy
for 20+ trades, and decide LIVE after that and after the legal question is answered.

---

## 1. What exists (main ff87e5e, GCP)

| Piece | Where | Today |
|---|---|---|
| Admin exit desk | `AdminDeskController`, `AdminPositionsPage` | every open follower position of every workspace, LIVE and PAPER, with quote age, P&L, stop, member consent (V51); "Exit selected", "Exit all in this account", "Exit everything"; LIVE first, largest premium at risk first; paced per broker app (`OrderPacer`); confirm phrase "EXIT n POSITIONS", reason required, idempotency key; member notice banner |
| Per-position exit | `AccountsController` `.../positions/{pid}/exit` | broker stop off, chased marketable limit, audited |
| Flatten / Flatten all | `.../flatten`, `/api/execution/flatten-all` | engages the kill switch, exits everything of the caller's accounts |
| Kill switches | GLOBAL_LIVE, TENANT, ACCOUNT, STRATEGY, INSTRUMENT | entries and adds stop; exits never |
| Engine positions | trading-core `GET /api/sessions/open-positions` | read only on the desk; the engine has only whole-session `/api/exit-all` |
| Manual buy | `ManualOrders`, `ManualTradeController` | one account, 1 lot, best-spread ATM CE/PE, NIFTY/SENSEX nearest expiry, 25 % broker stop, 09:15-15:10; **never fanned out** |
| Chart orders | `ChartOrderController`, `ChartOrderEngine` (V38) | one account: entry/stop/target lines, the engine places and exits (max 10 lots) |
| Telegram controls | `TelegramCommands` (V39-V46) | kill, flatten, exit with confirm cards; **off on GCP** (`AUTOTRADE_TELEGRAM_COMMANDS=false`) |
| Every entry's checks | `FollowerSimulator` | kill switches, OFF list, LIVE strategy list, broker last-entry time, stale signal, daily loss, positions, lots, capital, stop-risk cap, broker funds, LiveGuard, canary gate (Switch LIVE) |

The second feature must reuse the last row: **no desk trade may bypass the follower risk path.** That is the single most
important design rule in this plan.

---

## 2. Feature A: exit everything (finish it)

### A1. Engine positions on the desk (phase C of the 20 Nov plan), 1-1.5 days
- trading-core: `POST /api/sessions/{id}/positions/{pid}/exit` (operator only, reason, key) that exits one engine
  position through the session's own OMS (the same path as a strategy exit, reason ADMIN_EXIT), never around it.
- **The coupling (corrected 23 Nov 2026 while building):** followers copy the signal source **SIGNAL-1**, not PAPER-1.
  A SIGNAL-1 exit is published as an EXIT decision and the fan-out sends it to **every follower holding that trade**;
  a PAPER-1 exit touches PAPER-1 only (PAPER-1 is the owner's own paper account). The desk names the follower copies
  before a SIGNAL-1 exit. Decision 2 (user: recommendations): publish, everyone out.
- DEMO-1 is a mirror (V49): nothing to exit; it follows PAPER-1.

### A2. One "EXIT EVERYTHING" control, 0.5 day
- One button on the desk and on the phone: every open position, engine and followers, LIVE first. Confirm phrase
  "EXIT EVERYTHING", reason, and two choices with defaults:
  - stop new entries afterwards: **ON for LIVE accounts** (ACCOUNT kill switches), OFF for paper;
  - engage GLOBAL_LIVE: **ON** (no LIVE entry anywhere until you release it).
- Results per position stream in (SOLD, PARTLY, REFUSED with why, ALREADY_CLOSED, UNKNOWN = check the broker book; never
  sell an UNKNOWN by hand before looking).

### A3. Market reality in the exit path, 0.5 day (check, most is there)
- Marketable limit with a chase, never a blind market order: 0-DTE spreads near the close are often 2-10 %.
- Freeze quantity: slice orders above the exchange limit (read it from the contract master, never hard-code).
- Broker rate limits: Kite about 10 orders/s per app; pace per app (OrderPacer); Kotak's limit to be confirmed.
- After 15:20 the broker's own auto square-off may race ours: the desk shows the broker's book before and after.

### A4. Drills and switches, 0.5-1 day
- The PAPER drill still open from 20 Nov: exit selected, exit an account, exit everything with kill switches, a
  re-sent key (nothing twice), an exit racing the strategy's own exit (ALREADY_CLOSED).
- Then one LIVE drill at 1 lot on ZERODHA-1 with you watching.
- Optional: switch Telegram commands on (a GCP-only bot, its PAPER-1 drill first) so "exit everything" works from the
  phone when the web app does not.

**Feature A total: 2-3 days.** No new schema needed except possibly an audit action.

### Status (23 Nov 2026, branch feature/exit-everything)
- A1 built: trading-core `EngineExitController`: `POST /api/sessions/{session}/positions/exit` and
  `POST /api/sessions/exit-everything` (operator only, reason, phrase, audited ENGINE_EXIT / ENGINE_EXIT_EVERYTHING,
  exit reason ADMIN_EXIT, replays untouched); `OrderManager.holds`, `TradingSession.exitPosition`.
- A2 built: desk "Exit everything" covers followers and engine: exit-batch first (LIVE first, paced), with
  `globalLive` (GLOBAL_LIVE before any exit) and the kill switches of LIVE accounts by default (`killPaper` for paper),
  then the engine's exit-everything; engine rows get Exit with the follower copies named for SIGNAL-1.
- A3: exits are already sliced at the freeze quantity (BrokerVenue) and chased; nothing to add.
- A4 open: the PAPER drill needs a running session (next trading day 25 Nov); Telegram commands need a GCP-only bot
  created by the user (BotFather) before they are switched on.

---

## 3. Feature B: desk trades into all or chosen accounts

### B1. The order model (new tables, V53)
- `exec.desk_order`: id, created_by, created_at, underlying, expiry, strike (or ATM±n resolved at send), side CE/PE,
  sizing (mode FIXED_LOTS | PCT_EQUITY, value), entry price cap (absolute, or ask + x %), stop % (broker stop),
  optional target %, valid_until, reason (required), state, idempotency key.
- `exec.desk_order_target`: desk_order_id, broker_account_id, requested mode (PAPER | LIVE | DAY_SWITCH), the lots worked
  out at preview, the intent id, the outcome.
- One `exec.signal_decision` of a new strategy **`desk`** per order (and one per exit), in the owner's group; batches and
  intents are written **directly for the chosen accounts only** (as `ManualOrders` does), never by `FanOut` (it skips
  `desk` as it skips `manual`). Every intent then runs `FollowerSimulator` like any entry: all checks in section 1 apply.

### B2. Which account gets the order
- PAPER mode: the account itself if it is a paper account, else its paper twin.
- LIVE mode: only if **all** hold: the account is LIVE-eligible, its latest canary passed, `desk` is in its LIVE
  strategy list, the member has given standing consent to owner trades LIVE (new, like V51's exit consent; off by
  default, revocable by the member at any time), its workspace is LIVE today (DAILY_SWITCH) or the account is LIVE
  (ACCOUNT_MODE). Anything else: refused with the reason at preview, or sent PAPER only if you chose "LIVE where allowed,
  else PAPER".
- DAY_SWITCH mode: wherever the workspace's day goes (LIVE broker or twin), as the strategies do.

### B3. Sizing per account (the part people get wrong)
- Accounts differ by 10x (Rs 30K to Rs 3L+). "2 lots everywhere" is 48 % of a Rs 30K account in one SENSEX trade.
- FIXED_LOTS: the lots you give, cut by each account's own checks (capital, stop-risk cap, lots per underlying); an
  account where even 1 lot fails is refused, never forced.
- PCT_EQUITY (recommended default): premium = x % of the account's equity, floor to whole lots, at least 1 lot only if
  1 lot is within its stop-risk cap.
- The desk's capital comes out of the same account as the live set's. **A desk trade can refuse a later systematic
  entry for capital** (A-360: the set is already capital-bound). Either accept that, or give the desk its own cap
  (e.g. at most 20 % of equity in desk trades at once). Your decision; default: the cap.

### B4. Microstructure: one order into N accounts at once
- **Aggregate size vs the book.** 12 accounts x 2 lots = 24 lots hitting one 0-DTE strike. The preview shows the sum
  against the ask depth (five levels) and refuses or warns when the total is more than the visible depth; send in waves.
- **Who fills first gets the better price.** Order the sends LIVE first (real money matters more), then rotate the order
  between accounts from one desk trade to the next so the same member is not always last. Report each account's fill.
- **Price protection.** Each account's limit = min(ask + buffer, your cap). If the market runs past the cap, accounts
  stay unfilled: that is correct, not a bug. No chase on entries (A-359: chasing failed out of sample).
- **Stale quotes.** Kotak/Upstox/Groww price from our capture (1 s now); Kite from its quote API. The preview shows
  every account's quote age; older than 3 s blocks the send.
- Rate limits and freeze quantity as in A3.

### B5. Exits of a desk trade
- Every holder gets a broker stop at the order's stop % (as manual orders: 25 % default).
- "Exit this desk trade" = one EXIT decision for that order, intents to every account still holding it, LIVE first,
  paced; "exit selected accounts" too. Group P&L and per-account results on one row.
- Optional target %: phase B4b, a watcher that sells all holders when the premium reaches it (reusing the chart-order
  engine's target logic) - only after B1-B5 are proven.
- End of day: the normal square-off; the desk shows anything left.

### B6. Visibility and audit
- Members are told on Telegram and in the app: "Owner trade: BUY 1 lot NIFTY 25500 PE at 69.85 in myzerodha paper"
  and on exit. They can turn off LIVE consent; they cannot stop a PAPER desk trade on their paper account (your call).
- Audit DESK_ORDER, DESK_EXIT with actor, reason, targets, prices; P&L tracked as strategy `desk` in every report, never
  mixed into a systematic strategy's numbers.

### B7. Screens
- Owner "Desk" page (and phone): build (index, expiry, strike picker ATM±3 with live bid/ask/depth, CE/PE, sizing,
  stop %, price cap, valid until, reason), targets (all / by workspace / one by one, each with today's mode, canary,
  consent, equity, lots it would get, and why it would be refused), preview, confirm phrase "SEND n ORDERS", live
  results, open desk trades with Exit.

### Effort
| Phase | Days |
|---|---|
| B1-B3 model, targets, sizing, PAPER only, tests | 3-4 |
| B4-B6 depth check, ordering, exits, notices, audit | 2 |
| B7 screens (web + phone) | 1-2 |
| PAPER drill on all paper accounts, 20+ trades over days | calendar time |
| LIVE: consent (V53), LIVE gating, rate-limit waves, LIVE drill at 1 lot | 4-5 |

---

### Status (23 Nov 2026, branch feature/desk-trades-paper): PAPER desk built
- V53 `exec.desk_order` (mode PAPER only by check constraint) and `exec.desk_order_target`.
- `DeskOrders`: contract = one of the ATM three (manual desk's pick); targets: a paper account itself, a real account's
  paper twin; refused with a reason: mirror, signal source, disabled, no twin, not following a served group, a desk
  position or unrun desk buy on the index, a kill switch; size % of equity (default 5, max 20) or fixed lots (max 10),
  cut to the desk cap (open desk premium <= 20 % of equity); one decision + MANUAL batch + PAPER intent per target in one
  transaction; idempotent per (owner, key); never fanned out; a desk PAPER buy is not refused by the workspace's
  LIVE/PAPER day; group exit (cancels unrun buys, an EXIT intent per holder at the captured bid, retried every 30 s while
  no bid); `watch` every 5 s: stop / target on the captured bid against the reference ask; members see DESK_ORDER /
  DESK_EXIT in their history.
- `DeskController` (platform admin only), Desk page (/admin/desk): ATM strikes with book, size, stop, target, accounts
  by workspace, preview per account (goes to, equity, lots, premium, why refused, depth warning), typed SEND n ORDERS,
  today's orders with per-account position and P&L, Exit all holders.
- Not built: LIVE (consent, gating, waves, pacing); member notification beyond the history row; target/stop per account
  (one reference price per order); the 20+ paper desk trades before any LIVE decision.

## 4. What I would refuse to build (and why)

- **A desk trade that skips the risk checks** "because the owner knows better". The checks are what keep one bad tap
  from emptying a Rs 30K account.
- **LIVE into a member's account without their standing, revocable consent.** Even in a family.
- **Market orders.** On 0-DTE strikes they are how a good idea becomes a bad fill.
- **Chasing unfilled desk entries.** Tested as A-359 for the strategies; it did not hold up out of sample.

---

## 5. Legal and broker terms (not legal advice; please check with a professional before LIVE)

- Placing your trades in other people's broker accounts can be treated in India as managing their money or advising them
  (SEBI Portfolio Manager / Investment Adviser / Research Analyst rules). Your own and your immediate family's accounts
  are usually treated differently from friends' or clients' accounts. Confirm before any LIVE desk trade outside your
  own accounts.
- SEBI's framework for retail algorithmic trading (Feb 2025 circular, phased in through 2025) puts API orders under the
  broker's control with algo identification and static IPs (already done here per account). Check with each broker
  (Zerodha, Kotak) that orders placed by your platform into a member's account under that member's own API app are
  within their terms.
- Keep PAPER desk trades unrestricted; this section only gates LIVE.

---

## 6. Decisions for you

1. Build order: A now, B PAPER-only next, B LIVE later after 20+ paper desk trades and the legal check? (recommended)
2. Engine exit coupling: exiting PAPER-1's position also exits every follower copy (recommended), or "engine only" too?
3. "Exit everything" defaults: kill switches ON for LIVE accounts and GLOBAL_LIVE ON? (recommended)
4. Desk sizing default: % of equity (recommended) or fixed lots?
5. Desk capital cap per account: 20 % of equity at once (recommended) or none (desk competes with the strategies)?
6. Members: can they opt out of PAPER desk trades on their paper accounts, or only of LIVE?
7. Telegram commands on GCP for phone exits: yes after a PAPER-1 drill?
