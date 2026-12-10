# Admin exit desk: exit any open position, PAPER or LIVE, in any trader or demo account

20 Nov 2026. Request (user): "As a admin user, I should be able to manually exit open positions PAPER/LIVE from all
trader/demo accounts."

## 1. What already exists (main 41ad376)

The hard parts are built and tested; what is missing is one place to see and act on everything.

| Piece | Where | What it does today |
|---|---|---|
| Per-position Exit | `POST /api/execution/accounts/{id}/positions/{pid}/exit` (AccountsController) | Sells one position or whole lots of it now, broker stop off first, chased exit, account keeps trading; idempotency `key` (15 min); audited POSITION_EXIT |
| Exit preview | `GET .../positions/{pid}/exit-preview` | Bid/ask and what the exit would do, refreshed every 3 s in the UI |
| Account flatten | `POST /api/execution/accounts/{id}/flatten` ("FLATTEN") | Engages the account's kill switch, then exits every open position on its lane |
| Flatten all | `POST /api/execution/flatten-all` ("FLATTEN ALL") | Flattens every enabled FOLLOWER_TRADE account in the tenants the caller may act for |
| Hand exit | `POST .../positions/{pid}/hand-exit` | Books a position sold outside the app (Kite app) at a price and time |
| Kill switches | `/api/execution/kill-switches` | GLOBAL_LIVE (admin), TENANT, ACCOUNT, STRATEGY, INSTRUMENT |
| Permission | `Access.User.emergency(tenant)` | Stopping trouble (kill, flatten, exit) is allowed to anyone who may act **and to SUPPORT always, without the member's grant** |
| Engine exit | trading-core `POST /api/exit-all` | Whole engine session only (the current session); no per-position exit |
| UI | LiveBookPanel / mobile PositionsScreen, one account at a time | Exit sheet with preview, lots, key; hand-exit form |

So a platform admin can already exit any follower position: open the member's workspace in the picker, then the
account's book. The gaps are:

1. **No cross-account view.** The admin must switch workspace and open each account; with 6+ accounts this is too slow
   in a fast market.
2. **Engine accounts (PAPER-1, SIGNAL-1) have no per-position exit**, only the session-wide Exit all. `runner.current()`
   acts on one session.
3. **Flatten all skips accounts that are not FOLLOWER_TRADE** and never touches the engine.
4. **DEMO-1 is a mirror** (V49): it shows PAPER-1's trades and has no positions of its own, so there is nothing to exit
   there; an exit must go to the source.
5. **The member is not told** when someone else exits their position (audit only).
6. **Paper exit price fallback**: a simulated exit uses the stored bid of the last 5 minutes, else the day's last signal
   price, else **the entry price**. That last fallback books a fake zero P&L.

## 2. Design principles (trader and microstructure view)

- **An exit is a risk-reducing order, but it still meets the market.** 0-DTE options near the close often have
  2-10 % spreads and thin depth. A blind market sell on 50 lots can give away more than the stop would have.
  Every admin exit shows bid, ask, spread, depth at the bid and the expected fill before it is sent, and uses the
  existing chased marketable limit, not a market order.
- **LIVE first, largest risk first.** In a bulk exit, real money goes before paper, ranked by open loss or premium at risk.
  Paper accounts cost nothing to delay by a few seconds.
- **One lane per account.** Exits go through the account's own lane, as today, so an admin exit and the strategy's own
  exit can never both sell. A position the strategy already closed answers "already closed", not an error.
- **Broker rate limits are shared.** Kite documents about 10 order requests a second per app; Kotak's limit must be
  checked. A bulk exit across several LIVE accounts on the same app must be queued, not fired in parallel, or later
  orders are rejected.
- **Exchange freeze quantity.** An order above the exchange's freeze quantity is rejected (NIFTY's was 1,800 units in
  2025; read the current limits from the contract master or the exchange circular, do not hard-code them). The exit
  path must slice large positions.
- **Stop new entries or not is a separate choice.** "Exit this position" keeps the account trading (today's behaviour);
  "Exit everything" should ask whether to also engage the kill switch, default ON for LIVE.
- **Every action is attributable.** Actor, reason (required), positions, prices, broker ids, and the member is notified.

## 3. Plan

### Phase A: Admin positions desk (read only), 1 day

- `GET /api/execution/admin/open-positions`: platform admin only (not tenant ADMIN). Every open position in every
  tenant, from the same live book the account page uses: tenant, account, mode (LIVE/PAPER), broker, connection state,
  strategy, contract, lots/qty, entry, bid/ask (age of the quote), unrealised P&L, stop, time open, mirror flag.
- Engine positions: trading-core exposes `GET /api/sessions/open-positions` (both live sessions, SIGNAL-1 and PAPER-1),
  read through the signed internal call the execution worker already makes; shown in their own group.
- UI page **Admin → Open positions** (`/admin/positions`): LIVE group first, then PAPER, then engine; totals per group;
  stale quote (> 10 s) and logged-out broker shown in red; auto-refresh 3 s; works on the phone (mobile shell).
- DEMO-1 (mirror) rows show "mirror of PAPER-1" and link to the source row instead of an Exit button.

### Phase B: Exit from the desk, 1-2 days

- Per row **Exit**: opens the existing exit sheet (preview, lots, key) against
  `/api/execution/accounts/{id}/positions/{pid}/exit`. New: `reason` required for an actor who is not the account's
  OWNER; audit `POSITION_EXIT` gains `by_admin: true`, `reason`.
- Per account **Exit all in this account** (no kill switch) and **Flatten** (with kill switch), both existing paths.
- **Exit selected** (checkboxes) and **Exit everything**:
  - new `POST /api/execution/admin/exit-batch` {positions[], reason, killAfter, key}; typed confirmation
    `EXIT <n> POSITIONS` (the count is in the phrase, so a stale screen cannot exit more than was seen);
  - ordering: LIVE by premium at risk, then PAPER; a per-broker-app queue paces orders under the broker limit;
  - each position on its account's lane; returns per-position results (SOLD at x / PARTLY / REFUSED why / ALREADY CLOSED);
  - `killAfter` default true when any LIVE row is selected.
- Extend `flatten-all` to every enabled trading account (FOLLOWER_TRADE and PAPER books, not mirrors, not
  FOLLOWER_VIEW_ONLY), or retire it in favour of exit-batch over the desk.

### Phase C: Engine positions (PAPER-1, SIGNAL-1), 1-2 days

- trading-core `POST /api/sessions/{sessionId}/positions/{positionId}/exit` {reason}: closes that one engine position at
  the stressed bid (the replay fill model), marks the strategy slot as exited so it stops managing it, audited.
- **Decision needed: does exiting a SIGNAL-1 position send an EXIT signal to its followers (ZERODHA-1)?**
  - Option 1 (recommended): **no cascade by default**. The desk shows "copied by: ZERODHA-1 (2 lots LIVE)" and offers
    "also exit the copies" as an explicit tick.
  - Option 2: always cascade (one click, but a paper-side test exit could close real money).
- PAPER-1 exits change DEMO-1's mirrored view automatically (it reads PAPER-1's closed trades).

### Phase D: Safety and fidelity, 1 day (with B)

- Paper exits never book at the entry price: without a quote in the last 5 minutes, take the live capture's latest bid;
  if none, refuse with "no quote" instead of guessing.
- LIVE exit preconditions shown before the click: broker session logged in, static IP check (Kotak), lease held,
  minutes left to the broker's MIS square-off (Zerodha 15:20, Kotak 15:15). If the broker session is down, the
  sheet says so and offers "ask the holder to exit in the broker app, then book a hand exit".
- Reconciliation after every admin LIVE exit: read the broker book by tag within 5 s; a mismatch raises the existing
  reconcile alert instead of retrying blindly.
- Notification: the member gets Telegram / push / an in-app banner: "Admin exited NIFTY 25450 CE, 2 lots at 131.20
  (reason: ...)". The family page already promises "you can always stop trouble"; for LIVE accounts, record each
  member's standing written consent to admin exits once (a checkbox on their Settings page with a timestamp).

### Phase E: Tests and drills, 1-2 days

- Unit and IT: permission matrix (platform admin yes in every tenant; tenant ADMIN only own tenants; VIEWER no; SUPPORT
  without grant yes for exit only); race (strategy exit and admin exit in the same second: one sale); idempotent batch
  key; broker reject mid-batch (others continue, result says which); rate-limit pacing; freeze-quantity slicing; engine
  exit with and without cascade; mirror rows refused with a pointer to the source; no entry-price paper fills.
- PAPER drill on the GCP stack (a weekday morning, PAPER-40 accounts): open, then exit from the desk, single and batch.
- LIVE drill on ZERODHA-1 at 1 lot, run by the user: exit from the desk, then compare with the Kite order book.

### Rollout

Branch `feature/admin-exit-desk`; phases A+B+D first (one deploy after 15:50), C second. Code review before each merge.
Deploy only on the user's word, outside 08:50-15:50.

## 4. Decisions for the user

1. Exiting a SIGNAL-1 position: cascade to followers by default, or only with an explicit tick (recommended)?
2. "Exit everything": also stop new entries (kill switch) by default for LIVE? (recommended yes; PAPER no)
3. Member notification on admin exits: Telegram + push + banner (recommended), or audit only?
4. Who may use the desk: platform admin only (recommended), or tenant ADMINs for their own tenants too?
5. Record each LIVE member's consent to admin exits once (recommended)?

## 5. Effort

About 5-7 working days for A-E, plus the two drills. A+B+D (the desk, exits, safety) is usable on its own after
about 3 days.
