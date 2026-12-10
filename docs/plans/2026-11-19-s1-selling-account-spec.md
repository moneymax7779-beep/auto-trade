# S1 — a separate PAPER selling account with defined-risk books (spec, 19 Nov 2026)

Status: **all decisions taken 19 Nov 2026** (user: "Mechanics only first", then "Yes, defaults, build"): ₹20 L,
mechanics replays only, sell books only on PAPER-SELL, 5 % daily / 2 % per book, Mac first.

**Built 19 Nov** on `feature/sell-book` (worktree `../auto-trade-sellbook`, from main 1dcb7a8). Uncommitted, not merged,
not deployed.

- **Test 1 PASS:** full `mvn install` green, with 18 new tests:
  - OrderManagerBookTest (11)
  - BookLimitsTest (3)
  - BookMechanicsTest (4)
- **Test 3 PASS** in unit form: a two-leg sold book trades and settles to the rupee like the A-358 short straddle.
- **Tests 2, 4, 5 and 6 not run.** They need V49 applied to the Mac database, which is the user's decision, and must
  run after the market close.
- **Not covered by a unit test:** "a SELL_BOOK strategy is refused on PAPER-1 and on the signal source". The code
  enforces it in `TradingSession.act`; the replays will check it.

**Code review, 19 Nov** (an independent reviewer and the author). Fixed, each with a test where one fits:
1. A failed PAPER-1 start left PAPER-SELL's thread running on a feed that never ended. The cleanup now ends PAPER-SELL's
   branch too.
2. A short with no bid when its hedges filled was left OPENING with no order, so the book hung in SELLING for good (no
   stop, no target). It now closes as `LEG_NOT_FILLED`: no short is sent and the hedges are sold back.
3. The default stop (2 % of equity) could never fire, because no allowed book can lose more than that at expiry. It is
   now `books.default_stop_pct_of_max_loss` (50 %) of the book's own loss at expiry.
4. A book closed while its shorts were still working went OPEN, reported an entry, and recorded the hedge debit as its
   credit. It now never opens.
5. An Error from a broken strategy provider at PAPER-SELL's start would have aborted PAPER-1's start. It is now caught
   like any other start failure.
6. A book could take legs of different expiries, because the resolver keeps the first contract it saw for a strike. A
   book whose legs are not all of one expiry is now refused, so settlement is always of the whole book.
7. A wing with a 0 bid made the mark unknown and switched the stop and target off. A bought leg nobody bids for now
   counts as 0.
8. The `/performance` page counted PAPER-SELL legs as buyer trades. Book legs are now excluded.
9. UI: a four-leg book showed as four unrelated trades, and their chart markers said "buy". The session page now shows
   one trade per book: sold and bought strikes, one net, legs marked S/B, and no "premium paid".
10. Smaller fixes: the queue-overflow text names PAPER-SELL; PAPER-SELL's config hashes include the features and
    exchange files; the session summary counts books.
11. A test now checks that the shipped `application.yml` binds `sell-book` (off by default).

Known and not fixed in S1 (recorded here, not hidden):
- Sells are not sliced against the bid side's depth (spec 4.2). At most 2 lots a leg, so not needed yet.
- A feed that ends before 15:30 leaves a held book's buy-backs unfilled, with no `trade.book` row. zt history ends at
  15:15, and A-358 behaves the same. The acceptance replays use own capture, which runs past the close.
- **Built 19 Nov** (user: "build the PAPER-SELL Exit All and kill switch"): PAPER-SELL's own controls.
  - Endpoints, operator role only:
    - `GET /api/sell-book/status`;
    - `POST /api/sell-book/kill`, `/kill/release` and `/exit-all`.

    They act on the PAPER-SELL session alone, and answer 409 when it is off or not RUNNING.
  - Its kill switch blocks new books only.
  - Exit all closes every book shorts first.
  - The Live page has a "Selling account · PAPER-SELL" panel for operators while it runs, with:
    - status, day P&L, paper margin in use, books open and closed, kill switches;
    - the two controls;
    - an open-books table: phase, credit, mark, stop, target, loss at expiry, margin, legs.
  - Tests: SellBookControllerTest; SecurityConfigTest shows viewers and members get 403. Not yet clicked in a browser;
    planned on a paced replay after the close.
- PAPER-SELL builds its own feature engines, so expect roughly twice the CPU of PAPER-1 alone (acceptance test 6).
- `PositionView.Leg.sold` is now true for ess-v1's short legs. It is informational only; no strategy reads it. PAPER only. No sell order reaches any broker in
S1, and nothing here changes PAPER-1, SIGNAL-1, the followers or ZERODHA-1.

Parent design: [2026-10-24-buy-sell-design.md](2026-10-24-buy-sell-design.md) (phases S0–S5). Smallest earlier slice:
[2026-11-01-expiry-short-straddle-shadow.md](2026-11-01-expiry-short-straddle-shadow.md) (A-358, ess-v1, on main).

**Change to the 24 Oct phase order (user, 19 Nov: "draft the S1 spec for a separate selling account").** The separate
account moves from S3 to S1, together with the multi-leg book model. Multi-day positions stay in S2 and broker margin in S3:

| Phase | 24 Oct plan | This spec |
|---|---|---|
| **S1** | domain model only | **PAPER-SELL account + defined-risk books, intraday, paper margin estimate** |
| S2 | multi-day, reconciliation, expiry settlement | unchanged (needed by the weekly strangle A-196/A-197) |
| S3 | margin model, book risk, gap stress, PAPER-SELL account | broker margin API (basket margin), gap stress; account already exists |
| S4 | `wss-v1` shadow | the first hedged rule that passes its registered test, forward on PAPER-SELL |
| S5 | live on the user's decision | live on the user's decision, on a **separate broker client id** (section 8) |

## 1. Goal and what "done" means

A second paper account, **PAPER-SELL**, that runs **sell-book strategies** next to PAPER-1 on the same live feed, with:

- its own capital (₹20 L proposed), risk file, daily loss limit, kill switch and equity ledger;
- **books**: a set of option legs opened and closed together, each leg BUY or SELL, with a combined stop and exit;
- a **defined-risk rule**: every short leg is covered by a long leg of the same side and expiry, further out of the money,
  of at least the same quantity, at every moment. A naked short cannot be opened, and a hedge cannot be closed while the
  short it covers is open;
- capital counted as **margin** (a paper estimate in S1), not as premium;
- intraday only: every book is closed by the square-off, except legs expiring today, which settle at intrinsic value
  (the ess-v1 settlement already on main).

S1 is done when the acceptance tests in section 7 pass. **Trading results are not part of S1.** No hedged selling rule has
passed a registered test yet (A-293, the iron-fly version of A-292, did not pass; the hedged A-196 variant is untested).
S1 builds the account and the mechanics.

## 2. Why a separate account

- **Capital.** Shared capital cost the buyers money before (A-145, A-359/A-361, A-371): a short's margin would refuse their
  entries. PAPER-SELL has its own capital, so neither side can crowd the other.
- **Kill switch and loss limit.** A seller's bad day must not stop the buyers, and the buyers' limit must not stop a seller
  from managing an open short.
- **No netting.** Separate positions on paper now; a separate broker client id later (section 8), so a sell leg can
  never close a buy strategy's long at the broker.
- **Clean records.** Its own equity curve, so the selling track is judged on its own and not mixed into PAPER-1.

## 3. Where it runs

The engine already runs a second session next to the main one: `SessionRunner.startSignalAlongside` gives SIGNAL-1 its own
`TradingSession` on its own thread and heartbeat, fed by a branch of the session's feed tee (`QueueFeed`). PAPER-SELL uses
the same pattern:

- `autotrade.trading.sell-book` (new properties block): `enabled` (default **false**), `account-label` (`PAPER-SELL`),
  `risk-file`, `strategy-files`.
- `SessionRunner.startSellBookAlongside(...)`: a new `TradingSession` with account `PAPER-SELL`, the same features,
  history and instruments, its own risk file and strategy list. It records trades and positions under its account label
  (`TradeStore`), **never publishes signals** (no `SignalRecorder`, no copy group), and a failure stops it alone (as the
  signal source today).
- Same process, no new feed connection. This matters: auto-trade already uses one of Upstox's two feed connections, and
  a second process would need another.
- Replays: **as built**, PAPER-SELL is replayed by turning the block on for that run
  (`--autotrade.sell-book.enabled=true`). It then runs next to the replayed PAPER-1 on the same branch of the feed.
  `autotrade.trading.replay-strategies=off` turns PAPER-1's strategies off for a PAPER-SELL-only run.

## 4. Changes by module

### 4.1 `strategy-api`

- `BookIntent` (new record, next to `OrderIntent`): `OPEN(structure, legs, exits)`, `CLOSE(reason)`. ADJUST (rolling a leg)
  is **not** in S1.
- `LegSpec`: `direction` (BUY | SELL), `side` (CE | PE), `selector`, `lotsRatio` (1 for every leg in S1's structures).
- Selectors in S1: `AtmOffset(n)` (today's behaviour) and `PremiumNearest(rupees)` (the strike whose bid/ask mid is
  closest). `PremiumRatio` and `Delta` wait for S3 (per-strike IV is not in the snapshot yet).
- `BookExits`: `maxLossRupees` (combined MTM at bid/ask), `targetPctOfCredit` (credit captured), `timeExit`
  (HH:mm), and `spotBeyond` (A-292's break-even exit: a one-minute index close beyond the short strike ± the credit).
- **As built:** there is no `kind: SELL_BOOK` key. A book is the intent `OrderIntent.Action.OPEN_BOOK`, which carries
  a `BookSpec`. Two rules enforce the separation instead:
  - a session without a books risk file refuses `OPEN_BOOK`;
  - PAPER-SELL refuses every buyer intent.

  The buyers' intents and their files are untouched.
- Named structures (a helper; the strategy may also list legs itself): `IRON_FLY(wingStrikes)`,
  `IRON_CONDOR(shortOffset, wingStrikes)`, `CREDIT_SPREAD(side, shortOffset, wingStrikes)`.

### 4.2 `oms` (`OrderManager`)

- **Book** = the `ManagedPosition`s sharing a `bookId`, with direction per leg (`ManagedPosition.Direction` exists since
  A-358). The position key becomes `strategy|underlying|book|leg` for book legs; buyers' keys are unchanged.
- **Opening order:** hedge (BUY) legs first at the ask, using the existing entry buffer and slicing. The SELL legs are sent
  only after every hedge has filled its full quantity, at the bid, sliced against the bid side's depth (v12's slicing
  applied to sells).
- **Partial fills on opening:**
  - A hedge that does not fill within the entry timeout cancels the book, and the hedges already bought are sold back.
    Only long legs exist at that point, so nothing is ever left naked.
  - A short that fills only partly is kept at the filled quantity. **As built:** the hedges above that quantity are
    kept, not sold back. Extra long cover is safe, and it closes with the book.
  - A short that sells nothing closes the whole book (`LEG_NOT_FILLED`). A hedge that fills only partly lowers the
    shorts of its side to what it covers.
- **Closing order:** SELL legs bought back first, at the ask with the exit re-pricing, then the hedges sold. A hedge sale is
  refused while any short it covers is still open. This is the defined-risk rule in force at all times, including on
  kill-switch exits.
- **Combined bracket:** checked on every quote over all legs (the long-straddle bracket already does this for two legs).
  It marks shorts at the ask and longs at the bid, so the stop sees the real cost of closing.
- **Square-off (`square_off_at`):** closes every book in the closing order above. A leg expiring today is left to settle
  at intrinsic value, as ess-v1 does today. Settlement happens only when **both** a short leg and its hedge expire today,
  so a hedge never disappears before its short.
- `enterShortStraddle` (ess-v1) stays as it is. ess-v1 keeps running wherever it runs now, so A-358's forward record is not
  disturbed.

### 4.3 `risk`

New risk file family **`sell-risk.v1.yaml`** (separate from `paper-risk`, so no buyer setting can move):

```yaml
version: sell-risk-v1
status: UNCALIBRATED
account:
  capital_mode: equity
  starting_capital: 2000000          # decision 9.1
  equity_from: <first PAPER-SELL day>
  daily_loss_pct: 5                  # decision 9.4; blocks new books, never a close
  max_open_books: 2
  square_off_at: "15:36"
books:
  defined_risk_only: true            # a naked short is refused; no switch to turn it off in S1
  max_lots_per_leg: 2
  max_loss_per_book_pct: 2           # of equity: the book's maximum loss at expiry (width x qty - credit)
  margin:
    model: max_loss_x                # paper estimate until S3
    factor: 1.5                      # UNCALIBRATED: margin = factor x max loss
    expiry_day_short_elm_pct: 2      # extra on expiry day, % of the short legs' notional; check against the broker in S3
  fills:
    sell_at: bid
    buy_at: ask
    slice_depth_pct: 0.5             # v12's rule, applied to the bid side for sells
```

- `RiskEngine` capital check for a book: `margin(book) + margin in use ≤ capital`. The margin is computed from the
  defined-risk maximum loss: a defined-risk book has a known worst case, so the paper estimate is simple and conservative.
- Kill switch and daily loss limit block **new books only**. Closes and settlements always pass.
- `RiskLimits.from` refuses a risk file whose `books` section is missing or has `defined_risk_only: false`.

### 4.4 `trading-core` (`TradingSession`)

- Handles `BookIntent` only when the session's risk file has a `books` section, and refuses it otherwise (so a SELL_BOOK
  strategy cannot run on PAPER-1).
- Refuses `BookIntent` on a signal-source session, as `SELL_STRADDLE` is refused today.
- Refuses buyers' `OrderIntent` entries on PAPER-SELL (decision 9.3): PAPER-SELL runs sell books only.
- Records each book's open and close as candidates and decisions (reason, legs, credit, max loss, margin), as entries are
  recorded today.

### 4.5 Persistence (one new Flyway migration, next free number at merge; main is at V48 today)

- `trade.book`: `id`, `session_date`, `account`, `strategy`, `underlying`, `structure`, `opened_at`, `closed_at`,
  `credit`, `max_loss`, `margin`, `exit_reason`, `realised`, `costs`, `net`, `status`.
- `trade.position.book_id` (nullable; null for every buyer position).
- No change to `exec.*` or `acct.*`. PAPER-SELL is a trading-core account like PAPER-1, not a broker account.

### 4.6 UI (minimal)

- A way to view the PAPER-SELL account on the session page. The session page has no account switcher today, so S1 adds a
  read-only PAPER-SELL view. Its positions panel groups legs by book, showing credit, MTM, max loss and margin in use.
- Nothing on the member view or the followers' pages.

## 5. What does not change

PAPER-1's strategies, risk file (paper-risk v44) and capital; SIGNAL-1, `exec.signal_decision`, FanOut and every follower;
ZERODHA-1 and the Kite pilot; `LiveGuard` (still never-short); ess-v1 and A-358's forward read; the A-197 tracker (S0) on
the Mac.

## 6. Out of scope for S1

Positions held overnight (S2), with the weekly strangle (A-196/A-197) and morning reconciliation. Broker margin calls and
the gap stress test (S3). Adjustments and rolls. Delta selectors. Live or DRY_RUN orders of any kind. Any change to
`LiveGuard`. Members' accounts.

## 7. Acceptance tests (all on PAPER, all before any deploy)

1. **Build:** `mvn -q install` green, including the new unit tests:
   - a naked short is refused;
   - hedges are bought before shorts, and a hedge failure unwinds with no short ever sent;
   - a partly filled short keeps the book covered one-for-one;
   - shorts close before hedges, and a hedge sale is refused while its short is open;
   - the kill switch and loss limit never block a close;
   - margin is counted, freed on close and refused when over capital;
   - expiring legs settle at intrinsic only as a covered pair;
   - a SELL_BOOK strategy is refused on PAPER-1 and on the signal source.
2. **Buyers identical:** the live set replayed on every own-capture tick day, before and after, gives PAPER-1 trades
   identical to the rupee, and identical `signal_decision` rows. A-358 used the same check.
3. **Book path equals the straddle path:** ess-v1's rule written as a two-leg SELL book (with the defined-risk rule
   switched off **in the test only**) matches the ess-v1 shadow on the NIFTY expiry tick days within rounding.
4. **Fills by hand:** an iron fly replayed on two own-capture expiry days. Every leg's fill is checked against the raw
   bid/ask ticks at that second, and the MTM and settlement are checked against a hand calculation.
5. **Isolation:** a forced failure of the PAPER-SELL session leaves PAPER-1 and SIGNAL-1 running; no PAPER-SELL row
   appears in `exec.*`.
6. **Load:** on GCP, a replay at live speed of a busy expiry day with both sessions on. Record the CPU and memory headroom
   before enabling it live.

**Migration number:** main took V49 on 19 Nov (V49__account_mirror.sql, deployed to GCP). The sell-book branch's `V49__sell_books.sql` must be renamed to V50 before it merges.

### Acceptance run 19 Nov (partial: stopped by the user after 30 of 73 jobs)

Setup:
- Local Docker: images s1-ref-1dcb7a8 (main) and s1-sellbook (feature/sell-book), 2 at a time, capped at 1.5 CPU / 3 GB.
- Scripts and logs are in `.local/s1-acceptance/` (`run.sh`, `compare.sh`, `progress.txt`).
- The user asked to stop the run at ~15:58.
- The interrupted PAPER-SELL session 40135 (19 Oct) was marked STOPPED by hand.

Results:
- **Test 2 (buyers identical), partial:** PAPER-1 positions are identical ref vs sell on all **14 days compared**
  (28 Sep – 16 Oct), with 0 differences.
  - The two app rows the user saw (ref +₹59,38,354 to 21 Oct, sell +₹58,28,827 to 19 Oct) differ only by the ref's
    two extra days: 19 Oct +₹85,145 and 21 Oct +₹24,382 = ₹1,09,527.
  - `signal_decision` rows were not compared.
- **Test 4 (fills), partial:** PAPER-SELL opened one NIFTY iron fly on each NIFTY expiry day in range and none on
  other days, with 0 refusals:

  | Day | Open → close | Credit | Max loss | Margin | Exit | Net |
  |---|---|---|---|---|---|---|
  | 29 Sep | 12:00 → 12:33 | ₹6,471 | ₹6,529 | ₹68,944 | break-even | −₹1,663 |
  | 6 Oct | 12:00 → 15:16 | ₹5,467 | ₹7,514 | ₹70,291 | 50 % target | +₹2,443 |
  | 13 Oct | 12:00 → 14:08 | ₹5,275 | ₹7,657 | ₹69,986 | break-even | −₹1,283 |

  The per-leg fill check against raw ticks is still to do.
- **Not run:** test 2 from 19 Oct to 18 Nov, test 5 (forced PAPER-SELL failure), test 3, test 6, and the
  SellBookPanel / Exit-all click test.

## 8. What S5 (live) will need, recorded now

- **A separate broker client id** for selling. Separate auto-trade accounts are not enough: a broker nets positions per
  client and product, so a sell leg on the same client as ZERODHA-1 would close a buy strategy's long, and that
  strategy's exit would then be refused by `LiveGuard`.
- `LiveGuard` for books: allow a short only as part of a covered book. Count holdings per book and contract, not only
  per contract.
- The broker's margin calculator before each book (basket margin), and the broker's funds check.

## 9. Decisions for the user

1. **Capital for PAPER-SELL:** ₹20 L as in the 24 Oct plan, or another amount?
2. **What runs on it first — DECIDED 19 Nov 2026 (user: "Mechanics only first"): (a).** PAPER-SELL runs only the
   mechanics replays of section 7 (no strategy trading on it, live or forward) until a hedged rule passes its own
   registered test. Options that were offered:
   - (a) nothing but the mechanics replays until a hedged rule passes a registered test (recommended);
   - (b) a registered hedged rule to test in S1 (for example A-292 with wings at ±200/±300, a new test, not a change to
     A-292);
   - (c) move ess-v1 (unhedged) onto PAPER-SELL. This needs an exception to `defined_risk_only`, which this spec does not
     allow.
3. **Sell books only on PAPER-SELL:** proposed yes, so its record stays a selling record.
4. **Daily loss limit and per-book maximum loss:** the 5 % and 2 % above are placeholders.
5. **Where it runs first:** on the Mac in replays and as a local live session, then GCP after test 6. Or GCP from the
   start.
