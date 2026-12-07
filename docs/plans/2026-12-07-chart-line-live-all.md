# Chart lines and manual buys LIVE for every trader (7 Dec 2026)

User: "I should be able to place live orders for all traders with line strategy". Then: "even the manual trade should be
eligible for LIVE trade" (see "Manual buys LIVE" below).

Branch `feature/chart-line-live-all`, from main 65501da1. Not committed, merged, pushed or deployed.

## What was blocking it

The LIVE path for a drawn line has existed since 28 Nov (V58–V60, plan `2026-11-28-chart-line-live-plan.md`). A line armed
LIVE goes to every account subscribed to `chart-line`. Each account then takes it LIVE only if chart-line is in all
three of these:

1. its risk file's `live.strategies`;
2. the owner's global LIVE list (`acct.live_strategy_policy`, V33);
3. the account's own LIVE choice (`acct.broker_account.live_strategies`; null means it trades the global list within its
   file).

On GCP (read-only, 7 Dec 20:35 IST), no LIVE account passed:

| Account | Workspace | Risk file | Own LIVE choice | Subscribed to chart-line |
|---|---|---|---|---|
| ZERODHA-1 | owner | v23 (no chart-line) | none (global list) | yes |
| Ravali Kotak Neo 2 | family-satyatrader | v23 (no chart-line) | 7 strategies, no chart-line | **no** |
| myzerodha | family-satyagaaru | v24 (no chart-line) | 6 strategies, no chart-line | yes (its twin too) |

The global list did not hold chart-line either. Only the 28 Nov draft `follower-risk.v22` listed chart-line, and no
account is on v22. The ticket also asked you to type `LIVE`, which breaks your standing rule of no typed confirmations.

## What changes

**Risk files** (a change is a new file):
- `follower-risk.v29` = v23, `follower-risk.v30` = v24. Each adds three things, the v22 pilot limits you accepted on 28 Nov
  (D3, D5):
  - `chart-line` added to `live.strategies`;
  - `live.max_lots: {chart-line: 1}`: **at most 1 lot per line on each account**, whatever the model's size;
  - `capital.strategy_daily_loss: {chart-line: 10000}`: once chart-line has lost **₹10,000 in a day on an account**
    (realised + open), it takes no new chart-line entry that day. The other strategies and the account's own day limit
    are untouched.
- Everything else is unchanged from v23/v24 (`FollowerRiskV29Test`).

Manual is added to both files too (see "Manual buys LIVE").

**Migration `V74__chart_line_live_all_traders.sql`** (generic SQL, no account ids):
1. chart-line and manual go on the owner's global LIVE list.
2. It covers every enabled real follower account with trade mode LIVE and LIVE trading on, on v23 or v24:
   - the account moves to v29/v30;
   - its own LIVE choice gets chart-line and manual added. A null choice stays null: it trades the global list, which
     now holds both. (Writing the file's default list there would have dropped five strategies from ZERODHA-1.)
3. Each such account and its enabled paper twin subscribe to chart-line in the LIVE-SET group that their workspace owns
   or is shared. A disabled subscription is turned back on.
4. One `exec.audit_log` row per account (actor `migration V74`, action `CHART_LINE_LIVE`, with the risk file and LIVE
   choice before and after).

Expected on GCP:

| Account | Risk file | LIVE choice afterwards | New subscription |
|---|---|---|---|
| ZERODHA-1 | v23 → v29 | still none: the global list, now with chart-line and manual | — |
| Ravali Kotak Neo 2 | v23 → v29 | its 7 + chart-line, manual | account 21 and its twin 22 |
| myzerodha | v24 → v30 | its 6 + chart-line, manual | — (already) |

Upstox (PAPER, v19) is not touched.

**Ticket (`ChartOrdersPanel`): arming a LIVE line is one click.**
- The "type LIVE" box is gone.
- Choosing LIVE turns the button red: "Arm LIVE · risk up to ₹X".
- It stays disabled until the ticket shows every account that takes the line LIVE, the lots on each, and the total
  rupee risk. That one click is the confirmation of what is shown.
- Dragging a LIVE line's stop further from the entry asks once with a yes/no box instead of a typed `LIVE`.
- The server still requires `confirm: "LIVE"` and `confirmedRisk`; the button sends them.

**What a trader can still change:** each account can turn chart-line off for itself with its LIVE choice on the
Accounts page. Turning chart-line OFF on the Strategies page stops it everywhere. A line armed PAPER never reaches a
real account.

## Manual buys LIVE

The index page's BUY CE / BUY PE (strategy `manual`) was refused on every LIVE account. ZERODHA-1 showed: "its risk file
follower-risk.v23.yaml does not list manual as a LIVE strategy". Only v13 ever listed manual; v14 to v28 dropped it.
Past the file, the follower also needs manual in the account's effective LIVE list. Manual needs no subscription: a
manual buy writes its own batch.

- **v29/v30** also put `manual` in `live.strategies` and add `capital.strategy_daily_loss: {manual: 10000}`.
  - Once an account has lost ₹10,000 on manual buys today (realised + open), it takes no new manual buy that day. This
    is a brake on chasing a loss by hand; exits always work.
  - No lot ceiling for manual: its buy is already sized to at most 2 % of capital at risk against its 25 % broker stop.
- **V74** puts `manual` on the global LIVE list and adds it to each LIVE account's own LIVE choice, with the same rule as
  chart-line (a null choice stays null). After it, all three LIVE accounts may buy manual LIVE.
- **One gate, the follower's** (`ManualOrders.liveRefusal`): the file's list, the OFF list, the account's effective LIVE
  list and the manual day loss. Before, only the file was checked, so the button could be enabled while the follower
  refused the buy with LIVE_STRATEGY. Now three places use it:
  - the panel's "LIVE buy blocked" reason (`ManualTradeController`);
  - `ExecutionLoop.manualBuy`;
  - `ExecutionLoop.manualAutoBuy`, which refuses before anything is written.
  The early check counts closed manual positions; the follower also marks an open one at the bid.

## Tests

- `FollowerRiskV29Test`: v29/v30 are v23/v24 plus chart-line, manual and their limits, nothing else.
- `ManualOrdersIT.aLiveManualBuyOnV29PassesItsGatesUntilTheManualDayLoss` (Kite simulator, no real broker):
  - on v29 a LIVE manual buy is refused while manual is not in the account's LIVE list;
  - once it is, the buy is sent: the entry and its resting stop;
  - after a ₹10,400 manual loss today the next buy is refused before anything is written, and the follower refuses one
    written anyway (REJECTED_STRATEGY_DAILY_LOSS).
- `ChartLineLiveAllIT` (Testcontainers):
  - the database is migrated to V72, then 7 Dec's account shapes are created;
  - V74 runs;
  - checks: global list, risk files, LIVE choices (ZERODHA-1's stays null), subscriptions (also in a shared workspace;
    none in an unshared group of the same name), audit rows;
  - accounts on other files and DRY_RUN accounts are unchanged;
  - a LIVE line is now taken LIVE at 1 lot by both LIVE accounts and on paper by the twin;
  - a PAPER line still reaches paper books only;
  - an account that takes chart-line off its own choice no longer takes it LIVE;
  - the manual panel's LIVE reason: there before V74, gone after it on both LIVE accounts, and back when the account takes
    manual off its own choice.
- `ChartLineFollowerIT` (unchanged, still green) covers the follower itself: 1 lot, the ₹10,000 stop, RESTOP and EXIT.
- `ui/e2e/chartLineLive.spec.ts`:
  - a LIVE line arms with one click, with no textbox; the ticket shows the three LIVE accounts at 1 lot each and the
    risk;
  - the POST carries `mode: LIVE`, `confirm: LIVE` and the risk;
  - a PAPER line sends no LIVE confirm.
- No test sends a broker order: the tests use PAPER and DRY_RUN accounts, and the LIVE accounts appear only in previews
  and stored API answers.

## Merge order and rollback

- **V73 belongs to the unmerged `feature/remove-broker-account`.** This branch uses V74, so merge that one first.
  Otherwise Flyway on GCP (now at 72) would apply V74 first, then refuse V73 as out of order. If this branch has to go
  first, rename this migration to V73 and the other to V74.
- Rollback:
  - take chart-line and manual off the global list;
  - set `risk_file` back to v23/v24 (`riskFileBefore` in the audit rows);
  - set `live_strategies` back to `liveStrategiesBefore`;
  - disable the chart-line subscriptions V74 added (Ravali Kotak 21 and twin 22 on GCP).
  - Or, faster: turn chart-line (or manual) OFF on the Strategies page; nothing new then enters on any account.
- Deploy after 15:50 IST on a weekday, on your word. Before the first LIVE line, check its ticket: the three accounts
  should show LIVE at 1 lot each. The manual panel on each LIVE account should show no "LIVE buy blocked" line.
