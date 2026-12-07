# Remove a broker account, delete a workspace (7 Dec 2026)

User: "As a trader I should be able to delete the broker details so that some other trading account may or may not
use it." Example: the unused Upstox BM6462 row on family-satyatrader's `/today`. Then: "I should be also able to delete
workspace, if by mistake duplicate is created" (see "Delete a workspace" below).

Branch `feature/remove-broker-account`, from main 65501da1. Not merged, pushed or deployed.

## What was there

- `POST /api/execution/accounts/{id}/remove` (8 Nov) deleted an account only if it had **no history**: it was never
  logged in, never traded and never the day's broker. It also asked the user to type the account's name. Any account
  that had logged in once, like BM6462, was refused with 409 "turn it off instead".
- Turning an account off (V50, 19 Nov) frees its client id **in other workspaces only**. `sameClient` still refuses the
  same client in the same workspace, even on a disabled row. The account's broker app link, its token file and its name
  also stayed.
- Upstox BM6462 is zt-tiger-v2's Upstox user. It is denied unless the account id is listed in
  `AUTOTRADE_UPSTOX_ZT_USER_ACCOUNTS`. An auto-trade account never reads zt's token: it uses its own app and its own
  session file.

## What it does now

`AccountRemoval` (replaces the old endpoint):

- `GET /api/execution/accounts/{id}/remove-check` returns `{removable, how: DELETE|DETACH, reason}`.
- `POST /api/execution/accounts/{id}/remove` takes an empty body. It is one click: nothing is typed.

**Who may remove:**
- the workspace's OWNER or ADMIN (SUPPORT with the member's grant);
- the TRADER whose account it is;
- the platform admin. Members are told on Telegram when the admin removes their account.

Never from a Telegram day-link session.

**Refused with 409** while the account or its paper twin has any of these:
- an open position;
- an order working at the broker;
- an entry not yet done, or an armed chart order;
- LIVE today: the day's LIVE broker, or LIVE by its own mode in an ACCOUNT_MODE workspace.

**Refused with 400** for:
- a paper twin;
- a server (legacy) account;
- a copy group's signal source;
- an account with a static IP that is not yet retired;
- an account already removed.

**How it is removed:**
- **No history** (no row anywhere refers to it except its configuration; the check reads every foreign key from the
  catalog): it is deleted with its twin, as on 8 Nov.
- **Otherwise it is detached (V73).** No order, position, ledger or audit row is deleted. Then:
  - sessions go to REVOKED, the token file is deleted, and `connection_status` becomes DISCONNECTED;
  - the broker app link is cleared. The app and its stored keys are deleted when no other account uses it and its keys
    are in the page's store. An `env:` or `file:` app is the server's, and is kept;
  - the client id moves to `removed_client_id`, and `external_broker_user_id` becomes null. Any workspace may then
    register that client again;
  - it trades nothing again: `enabled=false`, DISABLED, PAPER, not LIVE-eligible, subscriptions off. A CHECK constraint
    keeps it that way;
  - if it was the day's broker, the day goes Off (event `BROKER_REMOVED`), and the workspace's default broker moves to
    another account;
  - its name becomes `<name> (removed #id)`, so the name is free again;
  - it is audited as `ACCOUNT_REMOVED` (how, client id, sessions revoked, app deleted, byAdmin).
- Logins, app links and app setup on a removed account are refused.

**Where it shows:**
- Today, Brokers and Today's plan no longer list it.
- Its trades, P&L, ledger and audit stay readable on the Accounts page, under "show disabled", for the workspace's
  people.

**UI (Brokers page):** each row has a Remove button that opens a confirm under the row.
- If the account can go: what happens, a "Yes, remove" button and Cancel.
- If it cannot: the server's reason (from `removeBlock` on `/workspaces/{t}/today`) instead of the button.

## Delete a workspace

`WorkspaceRemoval`:

- `GET /api/execution/workspaces/{tenant}/delete-check` returns `{removable, how: DELETE|CLOSE, reason}`.
- `POST /api/execution/workspaces/{tenant}/delete` takes an empty body. It is one click: nothing is typed.

**Who may delete:**
- the platform admin;
- the workspace's OWNER, but only when they belong to another workspace too. Their only workspace is refused (403).

Never from a Telegram day-link session.

**Refused with 400** for:
- the platform's own workspace (one with an ADMIN member);
- a workspace that owns a copy group;
- a workspace already deleted;
- a workspace holding a server account, or a static IP not yet retired.

**Refused with 409** while any of its broker accounts has an open position or a pending order, or is LIVE today. The
same rules apply as for removing one broker account.

**How it is deleted:**
- **No history anywhere** (the check reads every foreign key to the workspace and its accounts): it is deleted
  outright. That covers its accounts and twins, apps and their stored keys, memberships, invites, support grants and
  copy-group shares. Its audit rows stay, marked `deletedTenantId` / `deletedTenantName`. The name is free again.
- **Otherwise it is closed.** Every broker account is removed as above: deleted if unused, otherwise detached. Its
  unused apps go, today goes Off, and the workspace gets `deleted_at` / `deleted_by` / `deleted_name` (V73) and the name
  `<name> (deleted #id)`. Account creation, app creation and today's broker choice are refused there. Its people still
  see it, listed last in the workspace picker, and read its trades and P&L. The admin's Family cards no longer show it.
- It is audited as `WORKSPACE_DELETED`. When the admin closes a member's workspace, its members are told on Telegram.

**UI (admin's Family page, Members panel):** a new "Workspaces" list has a Delete button per workspace. It opens a
confirm that says whether the workspace goes entirely or is closed, with a "Yes, delete" / "Yes, close it" button. If
the workspace cannot be deleted now, the confirm shows the reason instead.

A member's login, created by Add member, is not deleted with the workspace. If the duplicate also made a duplicate
login, disable it on the same panel. Its Keycloak user is a console job.

## Tests

- `BrokerLoginIT.aTradedAccountIsDetachedAndItsClientIsFreeForAnotherTrader` checks:
  - refusals: open position, pending entry, LIVE today; the Brokers page's reason;
  - who may remove: another workspace 404, another TRADER 403, the account's own TRADER and the admin allowed;
  - detach: session and token file gone, app deleted, day Off, default broker moved;
  - history (positions and P&L) still readable;
  - login, link and day choice refused afterwards;
  - another trader registers the same client, and the name is reused.
- `BrokerLoginIT.anUnusedAccountIsRemovedWithItsTwinAndAClientIsUsedOnce` is updated: no typed name, and a logged-in
  account is now detached instead of refused.
- `BrokerLoginIT.aDuplicateWorkspaceIsDeletedEntirely` checks:
  - who may delete: another member 404, the platform's own 400, an owner's only workspace 403;
  - an empty duplicate is deleted entirely: its unused account, app and stored key, and its memberships go;
  - its audit rows stay, marked;
  - the name and the client id can be reused.
- `BrokerLoginIT.aWorkspaceThatTradedIsClosedAndItsTradesStayReadable` checks:
  - an open position is refused with 409;
  - the workspace is closed: renamed, account detached, session revoked, day Off;
  - its trades and P&L stay readable;
  - account, app and broker choice are refused afterwards;
  - the client id is free for another workspace.
- The detach test now also removes an account on a day that is Off. That path threw a NullPointerException, found
  while testing workspace delete and fixed.
- `ui/e2e/deleteWorkspace.spec.ts` (3 phone sizes): one-click delete of a duplicate, and the reason for a LIVE-today
  workspace.
- `ui/e2e/removeBroker.spec.ts` (3 phone sizes) checks the one-click confirm, the reason for a LIVE-today broker, and
  that the POST body is `{}`.

## Before using it for BM6462

- To have **another** workspace's account trade BM6462, its **new** account id must be added to
  `AUTOTRADE_UPSTOX_ZT_USER_ACCOUNTS`. Take the removed id out at the same time. Without that, the login stays refused.
  This is a GCP environment change, not code.
- V73 (`V73__remove_broker_account_and_workspace.sql`, renamed before it was applied anywhere) is the next free migration: main has V72, and no branch has V73 or later. If an unmerged branch takes V73 first,
  renumber this one.

## Review fixes (7 Dec 2026, evening)

- A second click or tab that passed the checks before the first removal committed was detached again: a second
  `(removed #id)` suffix and `removed_client_id` overwritten with null. `removeLocked` now re-reads the account under the
  row lock and refuses one already removed (409); the refusals use that fresh row (an account switched LIVE since the
  click is refused). The same for a workspace: checked again under the tenant lock (409, or 404 when it is gone).
- The `ACCOUNT_REMOVED` and `WORKSPACE_DELETED` audit rows are written in the removing transaction, never after it.
- The Today page computes `removeBlock` only for who may remove the account (four counts a broker on every refresh).
- An ACCOUNT_MODE account trading LIVE is refused with "it trades LIVE (set it to PAPER on the Accounts page first)".
- Known, not changed: `hasHistory` asks every table with a foreign key to the account (on the click only); detaching
  relies on the refusals (no position, pending order or LIVE today) rather than a signal to a running worker.
