-- Chart lines as a strategy of the live set (user 28 Nov 2026: "I want the manually drawn line trades on the chart to be
-- LIVE also, it should be selectable PAPER/LIVE and the manual line drawing trades should appear in like any other
-- strategy trade after entering the trade"; plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1, decisions
-- D1-D8 accepted 28 Nov 2026).
--
-- The owner draws an entry, a stop and a target line on the index chart and arms them for the live set (not for one
-- account, as P0's exec.chart_order does). Both live sessions (PAPER-1, the model; SIGNAL-1, which publishes to the
-- followers) read the day's lines and trade them as strategy chart-line on their own paper accounts; SIGNAL-1's entry
-- reaches the subscribed followers like any strategy's. Own tables, not new columns on exec.chart_order: P0's engine
-- reads every working chart_order row of the day and must never see these.
--
-- chart_line.status is the LINE's state: ARMED (waiting for the entry line) -> FIRED (a session's entry fired)
--   -> DONE (no session holds a position from it any more); or CANCELLED (by the owner, or the strategy turned OFF),
--   VOID (the stop line first, or the first tick past the entry beyond the no-chase limit), EXPIRED (valid_until passed).
-- version: raised by every change (moved lines, status, an exit request); the API acts only on the version it read.
-- line_mode: PAPER or LIVE (D2). Phase L1 arms PAPER lines only; LIVE comes with phase L2's enforcement.

create table exec.chart_line (
    id                bigserial        primary key,
    session_date      date             not null,
    strategy_id       text             not null default 'chart-line',
    created_by        text             not null,
    underlying        text             not null check (underlying in ('NIFTY', 'SENSEX')),
    option_side       text             not null check (option_side in ('CE', 'PE')),
    entry_kind        text             not null check (entry_kind in ('BREAKOUT', 'PULLBACK', 'FAR_BREAKOUT')),
    entry_price       double precision not null check (entry_price > 0),
    stop_price        double precision not null check (stop_price > 0),
    target_price      double precision not null check (target_price > 0),
    buffer_points     double precision not null check (buffer_points >= 0),
    no_chase_points   double precision not null check (no_chase_points > 0),
    lots              integer          not null check (lots between 1 and 10),   -- on the model account (PAPER-1)
    valid_until       time             not null,
    line_mode         text             not null default 'PAPER' check (line_mode in ('PAPER', 'LIVE')),
    live_confirmed_by text,
    live_confirmed_at timestamptz,
    confirmed_risk    double precision,
    reference         text             not null default 'SPOT' check (reference in ('SPOT', 'SYNTH', 'FUT')),
    status            text             not null check (status in ('ARMED', 'FIRED', 'DONE', 'CANCELLED', 'VOID',
                                                                  'EXPIRED')),
    status_reason     text,
    exit_requested_at timestamptz,      -- the owner's Exit now: every session sells what it holds from this line
    version           integer          not null default 1,
    created_at        timestamptz      not null default now(),
    updated_at        timestamptz      not null default now(),
    check (line_mode = 'PAPER' or (live_confirmed_by is not null and live_confirmed_at is not null))
);

-- one working line per index and day (each session holds one chart-line position per index); per day, so a line a
-- stopped service left working never blocks the next day (the sessions close earlier days' lines when they start)
create unique index chart_line_one_active on exec.chart_line (session_date, underlying) where status in ('ARMED', 'FIRED');
create index chart_line_day on exec.chart_line (session_date, status);

-- each session's own outcome of a line: PAPER-1 can hold it while SIGNAL-1 was refused (capital), and a restarted
-- session never takes a line it did not see armed. status: TRIGGERED (the buy is placed) -> OPEN -> EXITING -> CLOSED;
-- or REFUSED (the buy was refused), CANCELLED (the buy did not fill), LOST (the session ended without closing it:
-- its process stopped; a restarted session does not restore positions).
create table exec.chart_line_leg (
    chart_line_id     bigint           not null references exec.chart_line (id),
    session_id        bigint           not null,
    session_label     text             not null,     -- the session's account: PAPER-1, SIGNAL-1
    status            text             not null check (status in ('TRIGGERED', 'OPEN', 'EXITING', 'CLOSED', 'REFUSED',
                                                                  'CANCELLED', 'LOST')),
    status_reason     text,
    symbol            text,
    lots              integer,
    entry_premium     double precision,
    exit_reason       text,
    net               double precision,
    entry_decision_key text,           -- SIGNAL-1: the published ENTER's idempotency key
    updated_at        timestamptz      not null default now(),
    primary key (chart_line_id, session_id)
);

-- every change, with the index at that moment and who made it (the audit; arm, move, cancel, exit, each session's fill)
create table exec.chart_line_event (
    id            bigserial        primary key,
    chart_line_id bigint           not null references exec.chart_line (id),
    at            timestamptz      not null default now(),
    kind          text             not null,
    actor         text             not null,
    index_price   double precision,
    detail        text             not null default ''
);
create index chart_line_event_line on exec.chart_line_event (chart_line_id, id);
