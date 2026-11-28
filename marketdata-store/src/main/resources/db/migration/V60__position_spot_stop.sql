-- The chart line's stop on the followers' own side (plan docs/plans/2026-11-28-chart-line-live-plan.md section 6, layer 2;
-- phase L2): when a follower's chart-line entry fills, the line's index stop level (the stop line plus its buffer, as the
-- signal published it) is written here, and the execution worker's watcher (com.autotrade.execution.SpotTargets, kind
-- STOP) sells the whole position when the captured index reaches it: a CE when the index is at or BELOW the level, a PE
-- when it is at or ABOVE it (the opposite of a spot target). So a follower sells at the line even when the signal source
-- (SIGNAL-1) stops without publishing an exit. A RESTOP (V59) moves it. Exit reason SPOT_STOP. PAPER and LIVE.
--
-- Its own table, shaped as exec.position_spot_target (V56), rather than a second row kind in that table: V56 is deployed,
-- keyed by position_id in its watcher and its API, and the trader's own spot target stays exactly as it is.
-- Status as V56: WAITING -> FIRING -> DONE; FIRING -> SELLING -> FAILED; ENDED (closed by something else), CLEARED.
create table exec.position_spot_stop (
    position_id       bigint      primary key references exec.position (id) on delete cascade,
    broker_account_id bigint      not null references acct.broker_account (id),
    underlying        text        not null,
    -- 'DOWN': sold when the index is at or below the level (a CE's stop); 'UP': at or above it (a PE's)
    direction         text        not null check (direction in ('UP', 'DOWN')),
    spot_level        numeric     not null check (spot_level > 0),
    generation        int         not null default 1,
    status            text        not null default 'WAITING'
                                  check (status in ('WAITING', 'FIRING', 'SELLING', 'DONE', 'ENDED', 'FAILED', 'CLEARED')),
    set_by            text        not null,
    set_at            timestamptz not null default now(),
    spot_at_set       numeric,
    by_admin          boolean     not null default false,
    admin_reason      text,
    fired_at          timestamptz,
    fired_spot        numeric,
    last_try_at       timestamptz,
    next_try_at       timestamptz,
    tries             int         not null default 0,
    last_result       text,
    chart_line_id     bigint,     -- the line it came from (from the signal's context; no foreign key: never blocks the stop)
    updated_at        timestamptz not null default now()
);
create index position_spot_stop_account on exec.position_spot_stop (broker_account_id);
create index position_spot_stop_live on exec.position_spot_stop (status)
    where status in ('WAITING', 'FIRING', 'SELLING');
