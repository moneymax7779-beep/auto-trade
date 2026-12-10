# User activity logging: browser, open sessions, time on the application

Plan, 23 Nov 2026. User: "User logging - from which browser, how many open sessions, how much time on the application".
Status (23 Nov 2026, user: "Start working on the implementation"): P0–P2 and the P3 screens are built on
`feature/user-activity` (worktree `../auto-trade-activity`, from main 4684372), tested, **not committed, not deployed**.
Section 9's decisions use the recommended defaults until the user says otherwise.

### As built (where it differs from the plan below)

- **Users are keyed by their sign-in name** (`subject` = Keycloak `preferred_username` = `acct.app_user.external_subject`),
  not `app_user_id`: not every Keycloak user has an app user row. Display names are joined from `acct.app_user`.
- **`acct.user_minute` holds seconds per minute** (0–60, on screen and in use), not on/off flags: a 10-second visit counts
  10 s, not a minute; two tabs in the same minute are capped at 60.
- **Browser parsing is in-house** (`UserAgents`): client hints (Sec-CH-UA*) win over the reduced user agent; major
  versions only; the raw user agent is stored so it can be re-parsed later. No new dependency.
- **Client address** (`ClientAddress`): the rightmost X-Forwarded-For entry that is not ours. Spike result: the site is
  behind the HTTPS load balancer `zt-https` (EXTERNAL_MANAGED, 136.82.45.194); the VM has no public IP; host nginx
  appends Google's front end. So GCP trusts loopback, private ranges, 35.191.0.0/16, 130.211.0.0/22 and the load
  balancer's address (`AUTOTRADE_ACTIVITY_TRUSTED_PROXIES` in docker-compose.gcp.yml). The received chain is stored with
  each sign-in for 30 days, so the rule can be checked on real sign-ins after the deploy.
- **Sign-in key:** sha256 of the ID token's `sid`, else of user + `auth_time`. Whether Keycloak sends `sid` is checked
  on the first real sign-in after the deploy (both work).
- **"Online"** = a request in the last 2 min; **open tabs** = a beat in the last 3 min (every tab beats once a minute,
  hidden ones with zero seconds); **IDLE** after 15 min without a request (reopened by the next request).
- Screens: Family page → "Activity · sign-ins and time on the app" (owner); Settings → "Your devices" (everyone, with
  the notice of what is recorded). "Sign out this device", Keycloak login events and new-device alerts are not built.
- Recording is on only with sign-in (`autotrade.auth.mode=oidc`), so the Mac's local stack records nothing.
- Code review (23 Nov 2026), fixed: own 2-connection pool `activity` (5 s statement timeout, 3 s connection wait) instead
  of the engine's 6; one failing event loses only itself; the last 7 days' totals are re-worked at start (a day cut off
  by a stop is put right); at most 40 new tab ids a sign-in a day; the page's beat bypasses the app's fetch wrapper (a
  hidden tab no longer reloads itself when the sign-in ends); shortened addresses show as /24, not as a full address;
  "last seen" for users with no open sign-in; the 30-day bars show every day; tests for the sign-in redirect, blank
  environment values and the Spring wiring.
- Known limits: the success path is tested at the handler, not through a real Keycloak sign-in (checked on the first
  sign-in after the deploy, with whether `sid` is sent and the address chain); "online" means a tab is open, not that
  someone is looking; a beat's seconds are placed at the end of its minute span; per-browser totals sum tab totals; the
  notice of what is recorded is on Settings only (not shown at sign-in); single trading-core instance assumed.

## 1. What exists today (checked in main 4684372)

- Sign-in: Keycloak OIDC (authorization code + PKCE) in trading-core (`SecurityConfig`). The app session is a plain
  servlet `HttpSession` (cookie `JSESSIONID`, SameSite=Lax), held **in trading-core's memory**: every restart or deploy
  ends every app session. Users do not notice, because Keycloak's own SSO session is still valid and the browser
  bounces through Keycloak and back. `MaxSessionAge` caps a sign-in at 12 h.
- The signed-in user's name is passed to the execution workers (`ExecutionProxyController`, signed header). Users are
  `acct.app_user` (`external_subject` = Keycloak subject), with tenant roles.
- `exec.audit_log` records broker actions (SESSION_LOGIN for broker logins, LIVE switches, kills), not app sign-ins.
- `/api/client-errors` (mobile phase 5) already accepts a small POST from every signed-in page: the pattern to copy.
- The UI polls the API every 5–30 s from every open tab. So "last request" says a tab is open, not that a person is
  looking at it.
- Nothing today records browser, device, sign-in time, sign-out, open tabs or time on the app.

## 2. Definitions (the numbers must mean one thing each)

| Term | Meaning | Source |
|---|---|---|
| **Login** (sign-in session) | One Keycloak SSO session: the ID token's `sid` claim. Survives our restarts. | ID token at sign-in |
| **App session** | One `HttpSession` of trading-core. Several per login (each restart makes a new one). Plumbing only, not shown as "a session". | servlet container |
| **Device / browser** | The browser that holds the login: parsed user agent + client hints, PWA or tab. | request headers + page |
| **Tab** | One open window or tab of the app (or the installed app), with its own id. | page (`sessionStorage`) |
| **Open sessions** | Logins not ended whose last heartbeat is under 2 min old. Shown with their tab count. | heartbeats |
| **Visible time** | Seconds a tab was in the foreground (`document.visibilityState = visible`). For a trader watching a chart this is the real usage. | page heartbeat |
| **Active time** | Visible seconds with a key, pointer, touch or scroll in the last 2 min (idle threshold). | page heartbeat |
| **Time on the application** (per user, per day) | Union of visible time over all the user's tabs, so two tabs side by side are not counted twice. Active time beside it. | daily rollup |

Polling requests are never counted as time: they run in hidden tabs too.

## 3. Architecture

```
browser tab ── usePresence() ── POST /api/presence every 60 s while visible ─┐
            └─ sendBeacon on hide / close (final delta) ────────────────────┤
                                                                            ▼
Keycloak sign-in ── AuthenticationSuccessHandler ──► ActivityRecorder (trading-core)
logout / expiry / 12 h cap / restart ──────────────►   in-memory buffer, one writer thread,
                                                        batched upserts every 10 s, bounded queue
                                                                            ▼
                                       autotrade-postgres: acct.user_login, acct.user_tab,
                                       acct.user_activity_day (nightly rollup)
                                                                            ▼
                         GET /api/activity (owner)  ·  GET /api/me/devices (each user)
                                                                            ▼
                         Family page "Activity" panel  ·  Settings "Your devices"
```

Principles:

1. **Never on the trading path.** trading-core runs PAPER-1's engine. Recording is fire-and-forget: the request thread
   only appends to a bounded in-memory queue (drop and count when full); one writer thread batches the inserts and
   updates. A database outage loses activity rows, never a trade. No synchronous DB write per request.
2. **Keyed by `sid`, not by the servlet session**, so a deploy does not split a login into pieces and "open
   sessions" is not inflated by restarts.
3. **The page measures time, the server checks it.** The page reports seconds since its last beat; the server clamps
   each beat to the wall time since the previous beat of that tab (at most 90 s), so a tampered or buggy page cannot
   inflate time.
4. **No secrets or raw ids stored.** Store `sha256(sid)`, not the raw `sid`; never the servlet session id or tokens.
5. **Small writes.** 10 users × 3 tabs at one beat a minute is 30 upserts a minute: negligible.

## 4. Data model (Flyway V52, `marketdata-store/src/main/resources/db/migration`)

```sql
create table acct.user_login (                     -- one Keycloak SSO session (sid)
  id             bigserial primary key,
  app_user_id    bigint not null references acct.app_user (id),
  sid_hash       text   not null unique,           -- sha256 of the ID token's sid
  signed_in_at   timestamptz not null,             -- first sign-in seen for this sid (auth_time when given)
  last_seen_at   timestamptz not null,
  ended_at       timestamptz,
  end_reason     text check (end_reason in ('LOGOUT','IDLE','MAX_AGE','REVOKED','SUPERSEDED')),
  ip             inet,                             -- client address from the trusted proxy (X-Forwarded-For)
  user_agent     text,
  browser        text, browser_version text,       -- parsed once at sign-in
  os             text, os_version text,
  device_type    text check (device_type in ('DESKTOP','MOBILE','TABLET','OTHER')),
  installed_app  boolean not null default false    -- PWA (display-mode: standalone), from the first beat
);
create index on acct.user_login (app_user_id, signed_in_at desc);
create index on acct.user_login (last_seen_at) where ended_at is null;

create table acct.user_tab (                       -- one open tab or installed-app window
  id               bigserial primary key,
  login_id         bigint not null references acct.user_login (id),
  tab_id           uuid   not null,                -- made by the page, kept in sessionStorage
  opened_at        timestamptz not null,
  last_beat_at     timestamptz not null,
  closed_at        timestamptz,                    -- beacon on close, else last beat + 2 min
  visible_seconds  integer not null default 0,
  active_seconds   integer not null default 0,
  last_path        text,                           -- route only (/index/NIFTY), never query strings
  unique (login_id, tab_id)
);

create table acct.user_activity_day (              -- nightly rollup, kept after the raw rows expire
  app_user_id      bigint not null references acct.app_user (id),
  day              date   not null,                -- IST
  logins           integer not null,
  devices          integer not null,               -- distinct browser + os + device type
  max_open_tabs    integer not null,
  visible_seconds  integer not null,               -- union over tabs
  active_seconds   integer not null,
  first_seen       timestamptz, last_seen timestamptz,
  by_browser       jsonb not null default '{}',    -- {"Chrome 131 / macOS": 5400, ...}
  primary key (app_user_id, day)
);
```

The **union of visible time** across tabs needs per-minute buckets, not just per-tab totals. The writer also keeps
`acct.user_minute(app_user_id, minute, visible bool, active bool)`, one row per user per minute with any visible tab,
upserted. That is at most 375 rows per user per trading day. The nightly rollup counts the minutes, then deletes
buckets older than 14 days.

Retention (proposed, section 9):
- `user_tab` and `user_minute`: 14 days.
- `user_login`: 180 days, with `ip` truncated to /24 (IPv4) or /48 (IPv6) after 30 days.
- `user_activity_day`: kept.

## 5. Capture

### 5.1 Server, trading-core (`com.autotrade.trading.activity`)

- **Sign-in:** wrap the OAuth2 login success handler (keep `SavedRequestAwareAuthenticationSuccessHandler`'s redirect).
  - Read `sid` and `auth_time` from the `OidcUser`'s ID token.
  - Upsert `user_login` by `sid_hash`. The same `sid` after a restart updates `last_seen_at` and adds no new login.
  - Store the user agent, `Sec-CH-UA*` headers when sent, and the client IP.
  - Put the login id in the `HttpSession` for the beats to use.
- **Browser parsing:** use a maintained parser, chosen in the spike in section 7:
  - **uap-java** (ua-parser regexes): small.
  - **Yauaa** (Apache 2.0): more exact, heavier in memory.

  Prefer client hints (`Sec-CH-UA`, `-Platform`, `-Mobile`, or `navigator.userAgentData` from the page), because
  Chrome now sends a reduced UA string. Parse once per distinct UA (cache), at sign-in only.
- **IP:** `forward-headers-strategy: framework` is already set. Trust X-Forwarded-For only from the host nginx and
  the load balancer, and check that the address that arrives is the user's, not nginx's.
- **Ends:**
  - The logout handler: `LOGOUT`.
  - `MaxSessionAge` when it fires: `MAX_AGE`.
  - The admin's sign-out of a session: `REVOKED` (phase 3).
  - A sweeper every minute: a login with no beat for 15 min while the browser was open gets `IDLE`. A later beat
    with the same `sid` reopens it (`ended_at` cleared).
  - An `HttpSessionListener` is **not** used to end logins: servlet sessions also die on every restart, and that is
    not a sign-out.

### 5.2 Page (UI, `ui/src/presence.ts`, mounted once in `App.tsx`)

- `tabId`: a `crypto.randomUUID()` kept in `sessionStorage` (one per tab; a reload keeps it, a new tab gets a new one).
- It counts visible seconds (`visibilitychange`) and active seconds: input events set `lastInput`, and a second
  counts as active when visible and `now - lastInput < 120 s`.
- **Beat:** `POST /api/presence` every 60 s while visible, plus once on becoming visible. Body:
  - `{tabId, visibleDelta, activeDelta, path, standalone, viewport, tz, hints}`;
  - `path` is `location.pathname` only, never the query string;
  - `hints` are `navigator.userAgentData` brands, platform and mobile, when available.
- On `pagehide` or becoming hidden: `navigator.sendBeacon('/api/presence', {..., closing: true})` with the last delta.
  Beacons carry the session cookie; it is a same-origin POST, so `SameOriginFilter` is unchanged.
- Hidden tabs send nothing, so time stops when the user switches away. Background polling is untouched.
- The service worker does not take part. Members' pages send beats too; `/api/presence` goes into `MEMBER_APIS`,
  like `/api/client-errors`.
- If the beat fails (401, network), the page does not retry or queue it. Losing one minute of activity is acceptable.

### 5.3 Keycloak (configuration only, phase 3)

- Turn on the realm's login events with their stored expiry (90 days). This records **failed** password attempts
  and sign-ins that never reached the app, with IP and client.
- The app does not depend on these events. They are for security review (e.g. someone guessing a member's password).

## 6. Reading it (APIs and pages)

- `GET /api/activity?days=30` (owner / platform admin only). Per user:
  - online now (a beat under 2 min ago), open logins with their device, browser, IP and tabs;
  - today's visible and active time, last sign-in;
  - a 30-day series of time per day from the rollup, plus today live.
- `GET /api/activity/{user}` (owner only): that user's logins with start, end, duration, end reason, browser, OS,
  device, IP, installed app or tab, and time per login.
- `GET /api/me/devices` (every user): their own open and recent logins, the security view ("Is this you?").
- **UI:**
  - **Family page → "Activity" panel:** a table of users (dot if online, open sessions, devices, today's time,
    7-day time, last seen) and a small 30-day bar chart per user. Click a user for the session list.
  - **Settings → "Your devices"** for every member.
  - Phase 3 adds "Sign out this device".

## 7. Phases

| Phase | Scope | Size | Done when |
|---|---|---|---|
| **P0 spike** (½ day) | Check that the ID token carries `sid` and `auth_time` through our Keycloak client. Check that X-Forwarded-For gives the user's IP behind host nginx and the load balancer. Pick uap-java or Yauaa (accuracy on 20 real UAs incl. Android Chrome, iOS Safari PWA, Edge; memory). | S | a note in this file with the answers |
| **P1 sign-ins** | V52 (login table only), the success handler, logout/max-age/idle ends, browser parse, owner API with "open now" from `last_seen_at` (request time, 1-min resolution, batched). | 1–1.5 days | two browsers: 2 logins with the right browser and OS; a deploy keeps them as the same 2 logins; logout ends one; integration tests (Testcontainers) for each end reason |
| **P2 time on app** | `user_tab`, `user_minute`, the `/api/presence` beat with clamping, `presence.ts`, the nightly rollup (scheduled task in trading-core at 23:55 IST, idempotent upsert), retention deletes. | 1.5–2 days | two visible tabs for 10 min count as 10 min, not 20; a hidden tab adds 0; a forged `visibleDelta: 3600` is clamped to the elapsed time; unit tests for the union and the clamp |
| **P3 pages and control** | Family "Activity" panel, "Your devices", sign out a device (end the login: drop it in our session store, plus the Keycloak admin API to log out that `sid`), Keycloak login events, optional Telegram on a new device's sign-in. | 1.5–2 days | owner sees who is online and today's time; a member sees and ends their own other device |

Total about 5 days of work, deployable phase by phase. Each phase is a migration plus a normal `deploy-exec.sh` run
after 15:50 (SCHEMA 51 → 52 in P1, 53 in P2 if the tab tables go in a second migration).

## 8. Risks and how they are handled

| Risk | Handling |
|---|---|
| Slowing trading-core (it runs the PAPER engine) | Queue + one batching writer, no DB call on request threads, bounded queue with a dropped counter on `/actuator/metrics`; load test: 50 fake tabs beating every 5 s do not move the engine's tick latency |
| Deploys inflate "sessions" | Keyed by `sid`; servlet sessions are not counted |
| Two tabs double the time | Per-minute union per user |
| Phone browsers kill pages without `pagehide` | The last beat's time is kept; the tab closes itself 2 min after its last beat; at most a minute lost |
| Clock skew | Server time for every stored timestamp; the page sends deltas only |
| Privacy (family members, India DPDP Act 2023) | Tell members in the app what is recorded (one line in Settings and at first sign-in after release). Collect the minimum: no keystrokes, no page content, no query strings, no geolocation. Retention as above. Only the platform owner sees others' activity; each member sees their own. |
| UA reduction makes browser versions vague | Client hints from the page; the version is "major" only, which is enough |

## 9. Decisions for the user

1. Retention: raw tabs/minutes 14 days, logins 180 days, IP truncated after 30 days, daily totals forever. OK?
2. Should members see their own devices and time ("Your devices")? Recommended yes.
3. Idle threshold for "active": 2 minutes without input. Should visible-but-idle chart watching count as time on
   the application? Recommended: show both, and headline **visible time**.
4. IP shown to the owner: full, or city-level only? Recommended full for 30 days (security), no geolocation service.
5. Phase 3 extras: sign out a device; Telegram alert on a new device. Want them?
6. Limit concurrent sign-ins per user (e.g. 3 devices)? Not recommended now; easy to add on top of `user_login`.
