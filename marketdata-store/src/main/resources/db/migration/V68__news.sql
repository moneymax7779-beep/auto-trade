-- News awareness (docs/plans/2026-12-02-news-awareness-plan.md). Awareness only: no strategy, risk, kill-switch or order
-- code reads this schema. Headlines and links are stored, never article bodies.
-- V68: V66 (ai_shadow_decision) and V67 (effective_account_config) are taken by other branches.
create schema if not exists news;

create table news.item (
    id           bigserial   primary key,
    source_id    text        not null,
    tier         text        not null check (tier in ('OFFICIAL', 'WIRE', 'MEDIA')),
    publisher    text        not null,
    title        text        not null,
    link         text        not null,
    summary      text        not null default '',
    published_at timestamptz,                         -- the feed's own time; null when it gives none (or only a day)
    seen_at      timestamptz not null default now(),
    topics       text[]      not null,
    importance   smallint    not null check (importance between 1 and 3),
    story_id     bigint,                              -- the first item of the same story (null: this item is the first)
    unique (link)
);
create index news_item_seen on news.item (seen_at desc);
create index news_item_story on news.item (story_id) where story_id is not null;

-- each source's last read, for the status panel and the stale-source alert
create table news.source_state (
    source_id      text        primary key,
    last_ok        timestamptz,
    last_error     text,
    last_error_at  timestamptz,
    failures       integer     not null default 0,
    last_items     integer     not null default 0,
    etag           text,
    last_modified  text,
    primed         boolean     not null default false   -- first read done: its backlog was stored without alerts
);

-- per minute of each session: the index future's last price, its volume in the minute, India VIX (the move detector's
-- history; written after the close from md.future_tick / md.index_tick)
create table news.minute_bar (
    underlying   text             not null,
    session_date date             not null,
    minute       time             not null,
    future       double precision not null,
    volume       bigint           not null,
    vix          double precision,
    primary key (underlying, session_date, minute)
);

-- unusual moves found live, with the items offered as possible causes
create table news.move_flag (
    id           bigserial   primary key,
    underlying   text        not null,
    session_date date        not null,
    minute       time        not null,
    kind         text        not null,
    detail       jsonb       not null,
    cause_ids    bigint[]    not null default '{}',
    message      text        not null,
    created_at   timestamptz not null default now(),
    unique (underlying, session_date, minute)
);

-- every message sent, keyed so a restart never sends one twice
create table news.alert_log (
    key      text        primary key,
    kind     text        not null,
    message  text        not null,
    sent_at  timestamptz not null default now()
);

-- people who get the alerts on their own Telegram chat / phone (the owner's admin chat always does)
create table news.subscriber (
    app_user_id bigint      primary key references acct.app_user (id) on delete cascade,
    level       text        not null check (level in ('ALL', 'IMPORTANT')),
    updated_at  timestamptz not null default now()
);
