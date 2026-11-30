-- Trader day link (plan docs/plans/2026-11-30-trader-day-link-plan.md; user 30 Nov 2026: "We will send the user telegram
-- link if he has subscribed with the link that know the user details and should consider if he is coming through that
-- link as valid user and then ask for broker login", then "yes go with your recommendations").

-- P0: a broker login started (Kite, Upstox) and not yet finished. Was process memory: a restart dropped it. The state
-- sent to the broker is stored only as its SHA-256 hash; it is used once (deleted when the broker's redirect comes back)
-- and only within 10 minutes; the redirect must come back as the same signed-in user (subject).
create table acct.broker_login_state (
    state_hash        text        primary key,
    broker            text        not null check (broker in ('ZERODHA', 'UPSTOX')),
    broker_account_id bigint      not null references acct.broker_account (id),
    subject           text        not null,
    created_at        timestamptz not null default now()
);
create index broker_login_state_created on acct.broker_login_state (created_at);

-- P1a: a one-time sign-in link sent to a person's own private Telegram chat. The token is stored only as its SHA-256
-- hash. Valid for 15 minutes and once (used_at); using it starts a limited session (a "link session") that ends at
-- session_ends_at or when revoked. The row's id names the link session to the execution workers.
create table acct.day_link (
    id              bigserial   primary key,
    token_hash      text        not null unique,
    app_user_id     bigint      not null references acct.app_user (id),
    chat_id         text        not null,
    created_at      timestamptz not null default now(),
    expires_at      timestamptz not null,
    used_at         timestamptz,
    used_ip         text,
    used_agent      text,
    session_ends_at timestamptz,
    revoked_at      timestamptz,
    revoked_by      text,
    check (session_ends_at is null or used_at is not null)
);
create index day_link_user on acct.day_link (app_user_id, id desc);

-- A broker login made from a link session is tied to that link (review 30 Nov 2026): LIVE from a link session needs a
-- broker login started in that same session, not any login made after the link was used (a forwarded link's holder
-- must not ride on the trader's own login). Null for a login from a full sign-in.
alter table acct.broker_login_state add column day_link_id bigint references acct.day_link (id);
alter table acct.broker_session add column day_link_id bigint references acct.day_link (id);

-- P1b: the platform admin's ceilings for what the account's own people may set (null = no ceiling, as before).
alter table acct.broker_account
    add column trader_capital_max numeric(14, 2) check (trader_capital_max is null or trader_capital_max > 0),
    add column trader_loss_max    numeric(14, 2) check (trader_loss_max is null or trader_loss_max > 0);

-- P1b: today's plan for an account, append-only: the newest row for an account and IST trading day is the plan. In a
-- member workspace (DAILY_SWITCH) the day's broker goes LIVE only with a plan for the day.
create table acct.account_day_plan (
    id                bigserial      primary key,
    broker_account_id bigint         not null references acct.broker_account (id),
    trade_date        date           not null,
    capital           numeric(14, 2) not null check (capital > 0),
    daily_loss_limit  numeric(14, 2) not null check (daily_loss_limit > 0),
    live_strategies   text[]         not null,
    paper_strategies  text[]         not null,
    app_user_id       bigint         not null references acct.app_user (id),
    day_link_id       bigint         references acct.day_link (id),
    created_at        timestamptz    not null default now()
);
create index account_day_plan_latest on acct.account_day_plan (broker_account_id, trade_date, id desc);
