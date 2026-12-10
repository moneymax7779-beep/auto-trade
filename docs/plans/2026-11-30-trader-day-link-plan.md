# Trader day link: Telegram sign-in, broker login, today's plan (30 Nov 2026)

User, 30 Nov 2026: "As a trader, I should be provided with the link to take me to broker accounts to login to specific
broker account and should be able to mention the capital and loss for the day along with the strategies to keep live and
paper, that means with the link the system should be able to consider as signed in user"; then "We will send the user
telegram link if he has subscribed with the link that know the user details and should consider if he is coming through
that link as valid user and then ask for broker login"; then "yes go with your recommendations, write the plan and build
in a new branch".

Branch `feature/trader-day-link` (from main a9e89a42). PAPER first; nothing is deployed without the user's word, and only
outside market hours.

## Decisions (user, 30 Nov 2026: "go with your recommendations")

1. The Telegram link signs the trader in: one-time, 15 minutes, stored as a hash, sent only to the trader's own private
   chat (linked by them while signed in).
2. A link session is limited (below). LIVE from a link session only after a broker login in that same session.
3. No confirmed plan today → the account stays PAPER (member workspaces, DAILY_SWITCH; the owner's own accounts are
   unchanged).
4. The trader sets capital, loss limit and strategies within the platform admin's ceilings.
5. After 09:15 IST only tightening (lower capital or loss limit, LIVE → PAPER/OFF); loosening needs the platform admin.
   *Amended 9 Dec 2026 (user: "adjust my capital and loss limit any time of the day, as long as broker capital
   exists"):* capital and loss limit change at any time, within the ceilings; a capital raise only up to the broker's
   funds (`exec.broker_funds_reading`, V76, read by the engine on a LIVE account's lane at most once a minute, plus the
   premium in open positions; no reading today: allowed, entries are capped at order time). The loss limit stays at
   most the capital. After 09:15 no new LIVE strategy or index is unchanged. A day's loss stop that fired stays latched
   when the limit is raised.
   *Same day (user: "manual trading is always allowed by any trader account"):* a manual buy is not one of the
   strategies chosen for LIVE (only the file's LIVE limits and the owner's OFF switch), a broker account's manual buy is
   held to the broker's funds instead of the allocation's premium caps, a Telegram link session reaches the manual
   BUY / EXIT (the panel is on the Today page), and the quote warns before the click when the stop-risk room or the
   day's loss stop would refuse it.
   *Same day ("budget below 1 lac rupees should use the full capital and trade, honoring the stop loss limit, which
   ever strategy triggers first open that position"):* follower-risk v32 = v31 + v28's pool (Rs 1 L or less: 97 % on
   the first signal, one position, broker stop fitted to the day's loss room, sized down under a 10 % stop); V77 moves
   real accounts of Rs 1 L or less on v29-v31 and their paper twins to v32 (audited SMALL_ACCOUNT_POOL).
   *Same evening ("move My Upstox to v32 too, which ever having the capital 1 lac or less should use the same"):* V78
   moves every real broker follower account of Rs 1 L or less on any older follower-risk file (vN, N < 32), enabled or
   not, and its twin (My Upstox and venkatreddy on v9, two disabled Zerodha accounts on v3); from then on the rule is
   kept by the application (`SmallAccounts`): an account created, or saved on the Accounts page or in the trader's day
   plan, at Rs 1 L or less on an older file is put on v32 (audited SMALL_ACCOUNT_POOL). A later file, a paper book and a
   removed account are left alone; an account raised above Rs 1 L stays on v32, which trades as v31 above it.

## What exists (main a9e89a42) and is reused

- Broker logins per account: Kite and Upstox redirects with a one-time `state` (10 min), Kotak TOTP and Groww approval;
  the client id pinned per account; one token file and one ACTIVE `acct.broker_session` per account.
- Member workspaces (V29, DAILY_SWITCH): every day starts PAPER; the Today page chooses the day's broker and switches
  LIVE behind `liveRefusal` (LIVE adapter, static IP, session, kill switches, loss limit, one broker LIVE, canary).
- Per account: `allocated_capital`, `daily_loss_limit` (V25), `live_strategies` (V32) within the owner's LIVE list (V33)
  minus OFF (V35); subscriptions = the PAPER strategies; the paper twin follows every change.
- Telegram per person (`acct.app_user.telegram_chat_id`, linked with a one-time code), previews off.

## P0: login hardening

- The broker callbacks (Kite, Upstox) check that the user the browser comes back as is the user who started the login;
  a different user is refused and audited (`SESSION_LOGIN_WRONG_USER` style).
- Pending logins move from process memory to `acct.broker_login_state` (state stored as a SHA-256 hash, 10 minutes,
  single use by a conditional delete): a restart no longer drops them, and two workers would agree.
- Not changed: `/api/execution/login-board` without a user stays the host's own view (the off-site watchdog over IAP
  SSH); app-execution listens on the host only.

## P1a: Telegram link sign-in

- `acct.day_link`: token hash, user, chat, created, expires (15 min), used at / IP / browser, session end, revoked.
- Execution issues a link (`DayLinks.issue`) and sends it to the user's private chat only (a group chat id, negative, is
  refused). Telegram `/day` and the 08:30 morning message use it.
- trading-core: `GET /day-link/{token}` shows a page with a **Continue** button and consumes nothing (Telegram's and
  browsers' link fetchers never use the token); `POST /day-link` consumes it (conditional update, once, unexpired),
  starts a new HTTP session (new id) with a `DayLinkAuthentication` (the user's Keycloak name, authority
  `ROLE_DAY_LINK`, the link id, the session end = 16:00 IST that day) and sends the browser to `/day`.
- A link session reaches only: `/api/me`, `/api/presence`, `/api/client-errors`, the day API, the broker logins and
  callbacks, the Today page's PAPER switch and kill switch, and the LIVE switch (checked below). Everything else is 403.
  A filter ends the session when its link is revoked or past its end (checked at most every 15 s).
- The proxy names the link to the workers in the signed request (`X-Autotrade-Link`, inside the HMAC), so the workers
  know the request came from a link session and since when; a stripped or added header breaks the signature.
- Revoke: the user (or the platform admin) ends every link session of that user (`POST /api/execution/day-links/revoke`).
- Recorded in `acct.day_link` itself: sent (chat), used (time, IP, browser), session end, revoked (by whom). The broker
  callback refused for another user is audited `SESSION_LOGIN_WRONG_SIGN_IN` (Kite) / `SESSION_LOGIN_FAILED` (Upstox).

## P1b: today's plan per account

- `acct.account_day_plan` (append-only; the newest row per account and IST day is the plan): capital, loss limit, LIVE
  strategies, PAPER strategies, who, when, whether from a link session.
- `acct.broker_account.trader_capital_max`, `trader_loss_max`: the platform admin's ceilings for the account; null = no
  ceiling (as today).
- `GET /api/execution/day`: the user's real accounts with broker session, capital, limit, ceilings, choosable strategies,
  today's plan, what may change now.
- `POST /api/execution/accounts/{id}/day-plan`: whoever may act on the account (OWNER, ADMIN, TRADER, SUPPORT with a
  grant). Checks the ceilings (not for the platform admin), the LIVE list within what the account may choose, the
  tighten-only rule after 09:15 IST once a plan exists today; applies through the same code as the account settings and
  the LIVE strategy choice (paper twin kept in step), records the plan, audits `DAY_PLAN`.
- The LIVE switch (Today page) in a DAILY_SWITCH workspace also needs today's plan for the day's broker; from a link
  session it also needs a broker login made after the link was used.

## P2: daily links

- 08:30 IST trading days: every member with a linked private chat and a real account gets one day link (all brokers,
  not only Zerodha) instead of the bare Kite URL; the owner's own accounts keep their Kite URL in the owner's chat.
- 09:05 IST: a reminder to a member whose real account has no plan today ("stays PAPER until you confirm").

## P3: UI and history

- `/day` page: per account, the broker login button (redirect or TOTP / approval form), funds, capital and limit
  (ceilings shown), each strategy LIVE / PAPER / OFF, Confirm; then the Today page's LIVE switch. A link session sees
  only this page.
- Account page for the platform admin: the two ceilings.
- Every change is in `exec.audit_log` and `acct.account_day_plan`.

## Tests

- Callback refused for another user; state survives a restart (database); used once.
- Link: GET does not consume; POST once; expired, used, revoked refused; a group chat gets no link; the link session is
  403 outside its list; LIVE from a link session needs a fresh broker login.
- Plan: ceilings, choosable LIVE list, tighten-only after 09:15, no plan → LIVE refused in DAILY_SWITCH, the owner's
  ACCOUNT_MODE accounts unaffected.
- `mvn -q install` (Testcontainers), then a PAPER drill on a member account before any LIVE use.

## Honest limits

- A trader's Telegram account is the key to the link: if it is taken over, the attacker can change the plan within the
  ceilings and, after a broker login (broker password + TOTP), go LIVE. Traders should turn on Telegram two-step
  verification.
- A link forwarded before it is used works for whoever opens it first (15 minutes, once).
- The plan is control, not edge: our own tests (A-375, A-377, A-411) show day-by-day sizing and strategy picking did not
  add profit.

## Build status (30 Nov 2026, branch `feature/trader-day-link`, not committed, not deployed)

Built: P0, P1a, P1b, P2, P3 (the `/day` page, the admin's ceilings on it). Migration V63.

- New: `LoginStates`, `DayLinks`, `DayPlanController` (app-execution); `DayLinkScope` (execution);
  `DayLinkAuthentication`, `DayLinkController`, `DayLinkGuard`, `DayLinkSessions` (app-trading-core); `DayPage.tsx`.
- Changed: Kite / Upstox login (database state, same-user callback), `Access` (link sessions), `SignedUserFilter` and
  `UserSignature` (link inside the signature, scope check), `AccountAdminController` (settings split into check and
  apply), `WorkspaceController` (LIVE needs today's plan; from a link, a fresh broker login), `KiteLogin.morningLinks`
  (members get the day link instead), `TelegramCommands` (`/day`), `SecurityConfig`, `ExecutionProxyController`,
  `MeController`, `App.tsx`.
- Tests: `DayLinkScopeTest`, `SignedUserFilterTest` (link signed and scoped), `KiteLoginIT` / `BrokerLoginIT` (wrong
  user, restart, expiry), `DayPlanIT` (ceilings, choosable, tighten-only, TRADER yes / VIEWER no, SUPPORT needs a grant,
  LIVE gate, fresh login from a link, revoke, private chat only, hash only), `DayLinkSecurityTest` (page spends nothing,
  cross-site refused, once only, scope, revoke), `WorkspaceIT` (accounts get a plan before LIVE).

Behaviour changes to know before deploying:

- A member workspace's LIVE switch now needs today's plan with a LIVE strategy (members must confirm a plan each day).
- Members get the Telegram day link at 08:30 (every member with a linked chat and a real account) and a 09:05 reminder
  when the day's broker has no plan; they no longer get the bare Kite link.
- The owner's own accounts (ACCOUNT_MODE: ZERODHA-1 and the others) are unchanged.
- The platform admin, as SUPPORT in a member's workspace, sets a plan only with the member's grant (as for settings); the
  ceilings need no grant (admin only, full sign-in).

## Review (30 Nov 2026, principal-engineer + UX review) and fixes

Fixed: a link session never has the platform admin's or SUPPORT's powers; the page and plan only for member
(DAILY_SWITCH) accounts; ceilings and the after-09:15 rule also on the Accounts settings and LIVE-strategy choice
(`DayRules`); LIVE from a link needs a broker login started in that same link session (`day_link_id` on the login state
and the broker session); the plan save is one transaction under the workspace lock; unlinking Telegram revokes links,
and a link works only while its chat is still linked; the token is in the URL fragment (never sent to a server); one
link a minute, one reminder per person, none to someone holding a link; `/day` forwarded to the UI (`UiController`);
UI: stop controls (kill switch, flatten), OFF strategies hidden, LIVE switch only for the owner, confirm before
changing a LIVE day's broker, labelled 44 px choices, rupee preview and a confirm on big changes, refusals as text,
"session ended" instead of a sign-in page, double-tap safe Continue, admin menu entry and "Saved".

Known, not fixed: the Today page does not link to the plan when LIVE is refused for want of one (its message says
why); a fully signed-in member returns to Home after a Zerodha login; no Saturday special-session link. Pre-existing
failures on main, not this branch: `ChartLineFollowerIT` (execution) and `LiveChartLinesIT` (app-trading-core).
