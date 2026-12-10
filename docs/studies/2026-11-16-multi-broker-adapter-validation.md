# Multi-broker adapter validation (16 Nov 2026)

Code reviewed: `main` b424ce3 (what GCP runs or is about to run). Read-only review plus a build. No broker API was
called and no order was sent.

## Verdict

| Broker | Code | Tested against | Real account proven | LIVE path | Production-ready for LIVE |
|---|---|---|---|---|---|
| Zerodha Kite | complete | simulator + 4 Nov–16 Nov real LIVE (ZERODHA-1) | yes, real orders | `live()` + LiveGuard | **yes, with 1 high and 3 medium fixes** |
| Kotak Neo | complete for DRY_RUN | own simulator | login + empty book read (8 Nov, account 21) | `live()` returns null | **no** |
| Upstox (orders) | complete for DRY_RUN | own simulator | never | `live()` returns null | **no** |
| Groww | complete for DRY_RUN | own simulator | never (no subscription) | `live()` returns null | **no** |

`LiveBrokers.LIVE = {ZERODHA}`. The other three adapters also refuse real orders inside their gateways
(`refuseRealOrders`). That is by design (plan 2026-11-08, gates B→C→D→E). None of them can be switched LIVE today, and
none could send a real order by accident.

**Static IP per account (E0–E2) is not built.** `egressIps` is only shown on the Brokers page, and no HTTP client binds a
per-account address. Since 1 Apr 2026, all three new brokers require a registered static IP for API orders, and Kotak
also needs the login to come from the same IP. This is the hard blocker for every new broker.

## Build

`mvn verify` on broker-api, broker-paper, broker-zerodha, broker-kotak, broker-upstox-orders, broker-groww,
execution and app-execution (plus their dependencies): **421 tests, 0 failures, 0 skipped**, including
Kotak/Upstox/Groww VenueIT and ReadLiveIT.

Every non-Kite test runs against a simulator written by the same author as the gateway. That proves the code agrees
with itself, not with the broker. The repo has no recorded real broker responses for a non-empty order book, trade
list or position list.

## Confirmed bugs (each re-read in the code)

| # | Sev | Where | Bug | Effect |
|---|---|---|---|---|
| 1 | **High (live now)** | `LiveGuard.java:61-76,128-148`, `BrokerOrder` (no product), `KiteGateway.order()` | The guard's held count, working sells and max-open-contracts check count **every** derivative order in the day's book: NRML and hand trades included. Positions are filtered to MIS, orders are not. | ZERODHA-1 trades by hand on the same account (46 of 53 orders on 12 Nov). Hand trades fill the contract slots, so LIVE entries are refused. A hand NRML long can let an MIS sell pass the "never short" check, which leaves an MIS short against the NRML long. The same counts feed `BrokerVenue.brokerHolds`, `protect` and `BrokerReconciler.cutOurSells`. Fix: carry the product on `BrokerOrder` and filter on `config.product()`. |
| 2 | High (when LIVE) | `KotakGateway.java:240`, `GrowwGateway.java:320,331` | A price-only modify (`quantity 0`, as the exit chase sends it, `BrokerVenue.java:382`) of a **partly filled** order sends the order's total quantity. The guard only catches a resize. | If the broker reads quantity as what remains (undocumented at both), re-pricing a half-filled exit sell sells more than is held, leaving a naked short option. Fix: refuse any modify of a partly filled order, so the venue cancels and places again. |
| 3 | High (when LIVE) | `GrowwGateway.java:678` | EXECUTED/COMPLETED → FILLED whatever `filled_quantity` is; finished orders never reopen in `poll()`. | A partial fill is booked as full; quantity is lost. |
| 4 | Med (when LIVE) | `UpstoxGateway.java:263` | Modify always sends `disclosed_quantity: 0`; Upstox docs: if sent it must be non-zero (UDAPI1039). | Every Upstox modify (stop trail, re-price) may be rejected. |
| 5 | Med (when LIVE) | `UpstoxGateway.java:175-179` | A place that returns >1 order_id only logs; the extra child orders are untracked. | Untracked fills with our tag. Should be UNKNOWN and sent to reconciliation. |
| 6 | Med (when LIVE) | `UpstoxGateway.java:447` | `poll()` emits only on a status or filled-quantity change, not a tag change. | If Upstox fills in `tag` after the first row (its examples show `tag: null`), our order is never re-emitted with its tag. |
| 7 | Med (when LIVE) | `GrowwGateway.java:409-428` | The order list always reads one page past the end. | If Groww answers that empty page with GA004/404, every `orders()`/`poll()`/guard read throws. Each poll costs at least 2 reads. |
| 8 | Med | `ExecutionLoop.java:434-448,553-555` | The 15:20 square-off goes through accounts one by one; each can wait up to 120 s on its lane. | With several LIVE accounts, one slow account delays the others toward the broker's own MIS cut-off (Kotak 15:25; check Zerodha). |
| 9 | Med | `application.yml:15` pool 13 | Each leased account (PAPER included) holds one DB connection for good. | Past about 10 active followers, all lanes, alerts and logins starve. |
| 10 | Med | `KiteGateway` limiter 8/s only | No per-minute or per-day order budget (Kite now: 400/min, 5,000/day, 25 modifications per order; Upstox 500/min, 2,000/30 min; Groww 250/min) and no read throttle (book polled every 250 ms plus a read per modify). | A runaway loop is not stopped by us; a 429 shows up as "book unreadable". |

Lower: Kotak `rejRsn "--"` is shown as a reason. Kotak's carried-position average ignores `cf*`. Kotak session swap
drops gateway state (harmless until a LIVE wrapper reuses the pattern). Kotak "invalid session" without `stCode` → RETRYABLE,
not SESSION. Groww's 25-modification cap is not in Groww's docs and its counter resets on restart. Groww's
`freeze_quantity`/`buy_allowed`/`sell_allowed` are not read. Upstox deny-list env var replaces BM6462 instead of adding
to it. Freeze quantities never refresh during the day. A failed Kite instrument load blocks exits until it reloads.

## Unproven assumptions (READ_LIVE / canary must settle)

- **Tag round-trip, all three:** Kotak `ig` → `GuiOrdId`, Upstox `tag` in the v2 book/history, Groww
  `order_reference_id` echoed exactly. If a tag comes back changed, our orders read as hand orders: fills go unseen
  and idempotency after a restart breaks. This is the single biggest risk.
- Modify quantity: total or what remains (Kotak `qt`, Groww `quantity`, Upstox `quantity`).
- Partial-fill status words (Groww), the empty-book shape (Kotak `Not_Ok "No Data"` vs `[]`), Groww page size
  (docs say both 100 and 25), the page base and timestamp zone.
- **Kotak expiry offset:** the code uses 315,511,200 s; OpenAlgo uses 315,513,000 s (1980-01-01 IST). If a raw value
  sits at IST midnight, the date lands one day early. The mapping check fails safe, but every NIFTY contract would
  then be blocked.
- Kotak/Upstox tick size in paise, units vs lots for BSE_FO, and the static-IP error codes.
- Kotak modify field set: ours (`tk, es, ts, tt, pc, dd`, plus `pf`) differs from the official SDK.

## Matches the official docs (checked 16 Nov)

- **Kotak (SDK v3.0.13):** login TOTP → MPIN, `jData` form, segment/product/order codes, book/trade/position/limits
  fields, the 1037/100008 IP errors.
- **Upstox:** v3 place/modify/cancel on api-hft, the v2 book/history/trades/positions reads, v3 funds, all 17
  statuses and the error codes.
- **Groww:** every endpoint, header, create/modify/cancel body, status, GA000–GA007 code, CSV column and the login
  checksum.

## Multi-user isolation (verified)

- One intent per follower, keyed `decision:account`, under a per-group advisory lock.
- One single-thread lane per account under an account lease.
- Per-account gateway, HTTP client, token and API key; the login checks the pinned client id.
- A broker error is recorded for that account only.

Coupling left: the Kite quote limiter is shared per API key; `TENANT_ENTRY_LOCKS` is dormant (would block across
accounts if a `combined` risk section is added); the square-off is sequential (#8); the DB pool (#9).

**Shared Zerodha-only code (plan S1–S10):**
- Done: S1, S2, S5, S6.
- Partly done:
  - S4: `AccountAdminController` still hard-codes ZERODHA at 272-273, 287, 666-668 and 695.
  - S9.
- Not done:
  - S3: `BrokerConnections.simulator()` casts to `KiteSimulator`.
  - S7: the 15:10 last entry, the 15:20 square-off and "MIS" are global.
  - S8: one costs file for every broker.
  - S10: static IP.

## Order of work to production

1. **Now (Kite LIVE):** fix #1 (product filter); add an order budget per minute/day (#10); run the square-off for
   all accounts in parallel (#8); size the DB pool to the account count (#9).
2. **Adapter fixes before any READ_LIVE:** #2, #3, #4, #5, #6, #7 and the lower list.
3. **E0–E2 static IP per account** (needs the user's go-ahead on the shared `zt-nat` change, D10).
4. **READ_LIVE, 5 sessions per broker**, with real responses saved as contract tests. Kotak first: account 21's probe
   already runs. Upstox needs a LIVE user that is not BM6462 (D14). Groww needs the subscription (D13).
5. **Per broker, one at a time:** write `live()` with LiveGuard (state kept across session swaps), add the broker to
   `LiveBrokers`, run the morning canary (buy far from the market, read by tag, modify, cancel; one partial fill to
   settle modify semantics), then a 1-lot pilot.

## Fixes (16 Nov 2026, branch fix/broker-validation-16nov in ../auto-trade-brokerfix, from main b424ce3, uncommitted)

Build of broker-api and every module that depends on it: **541 tests, 0 failures, 0 skipped.** Not merged, not
deployed.

| # | Fix |
|---|---|
| 1 | `BrokerOrder.product` (read from the book by all four gateways) and `BrokerConnection.product()`. `LiveGuard` (slots, never-short, modify), `BrokerVenue.brokerHolds`/`protect` and `BrokerReconciler.cutOurSells` count only orders of our product (MIS); an order of unknown product is still counted. Tests: hand NRML orders take no slot and do not make an MIS sell pass. |
| 2 | Kotak and Groww refuse **any** modify of a partly filled order (price-only included). The exit chase cancels the order at once on that refusal, so what is left is sold by a new order. A fully filled order still goes to the broker, which refuses it itself. |
| 3 | Groww EXECUTED/COMPLETED with less than the quantity filled → PARTIALLY_FILLED (or PENDING with nothing filled), logged. |
| 4 | Upstox modify no longer sends `disclosed_quantity`. |
| 5 | Upstox place returning several order ids → UNKNOWN (after recording the first; outside the look-up that would call it done), so the account is reconciled. |
| 6 | Upstox `poll()` emits when only the tag changes. |
| 7 | Groww order list: GA004/404 on a later page = end of list; GA004 on the first page = no orders. A short page still does not end the read: Groww's docs disagree on the page cap. |
| 8 | End-of-day square-off runs every account at once (one virtual thread each, each on its own lane). |
| 9 | Execution DB pool 13 → 32 (`AUTOTRADE_EXEC_DB_POOL`); 32 + 6 + 8 is well under Postgres's 100. |
| 10 | `OrderBudget` (broker-api): rolling windows plus a day cap. A full window refuses the call as RETRYABLE with nothing sent; a used-up day refuses only buys, never exits or cancels. Kite: 350 a minute and 4,500 a day per API key, shared by all gateways on that key, plus a read limiter of 8 a second on orders/trades/positions/margins. Upstox: 450 a minute and 1,800 in 30 minutes. |
| lower | Kotak: "invalid session"-type message with no stCode → SESSION; `rejRsn` "--" → no reason. Groww: refuses buys at or over the file's `freeze_quantity` or with `buy_allowed` = no. A sell is never refused (only logged), so an exit is never trapped. Upstox: deny-list is BM6462 **plus** `AUTOTRADE_UPSTOX_DENIED_USER_IDS`. |

Not changed:
- **Kotak's expiry offset and modify field set**, and **Kotak's `pf`.** Which is right is unproven either way, so READ_LIVE or the canary decides.
- **Static IP, the `live()` paths for Kotak/Upstox/Groww, and the S3/S4/S7/S8 refactors.**

New gate for the three new brokers going LIVE: READ_LIVE must confirm the product code in each broker's book equals the
code we send. If they differ, our own orders would not count as held and the guard would refuse their exits.
