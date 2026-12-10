-- Phase 3 PAPER strategy lab (docs/plans/2026-12-09-phase3-paper-lab-design.md): option-selling and index-futures arms
-- with adjustments, pool and arm guards, filled on the own capture's bid/ask. PAPER only: nothing here is an order.
-- Its own schema; no existing table changes.
create schema if not exists lab;

-- One lab run: the live lab (kind LIVE, one row a day) or a lab replay over a date range (kind REPLAY).
create table lab.run (
    id            bigserial primary key,
    kind          text        not null check (kind in ('LIVE', 'REPLAY')),
    first_session date        not null,
    last_session  date,
    config_file   text        not null,
    config_hash   text        not null,
    code_version  text        not null,
    started_at    timestamptz not null default now(),
    ended_at      timestamptz
);

-- One structure (position) of one arm: legs with entry/exit prices and costs, its book and why.
create table lab.structure (
    id           bigserial primary key,
    run_id       bigint      not null references lab.run (id),
    arm          text        not null,
    label        text        not null check (label in ('CANDIDATE', 'COMPARISON', 'RESEARCH_FAILED')),
    book         text        not null check (book in ('PAPER_SELL', 'PAPER_FUT', 'SHADOW_LAB', 'VIRTUAL')),
    book_reason  text,
    underlying   text        not null,
    expiry       date        not null,
    lot          int         not null,
    lots         int         not null,
    opened_at    timestamptz not null,
    closed_at    timestamptz,
    close_reason text,
    credit_pts   numeric(12, 2),
    max_loss_rs  numeric(14, 2),
    gross_rs     numeric(14, 2),
    costs_rs     numeric(14, 2),
    net_rs       numeric(14, 2),
    legs         jsonb       not null,
    adjustments  jsonb       not null default '[]',
    meta         jsonb       not null default '{}'
);
create index lab_structure_run_arm on lab.structure (run_id, arm);
create index lab_structure_open on lab.structure (run_id) where closed_at is null;

-- Everything the lab did and why: OPEN, CLOSE, ADJUST, SKIP, *_REFUSED, ARM_PAUSED, POOL_KILL, ARM_ERROR.
create table lab.event (
    id         bigserial primary key,
    run_id     bigint      not null references lab.run (id),
    at         timestamptz not null,
    arm        text        not null,
    underlying text        not null,
    kind       text        not null,
    detail     jsonb       not null
);
create index lab_event_run_at on lab.event (run_id, at);

-- Arm memory, arm-guard and pool-guard state that must survive a restart of the live lab (key: mem:<arm>,
-- guard:<arm>, pool). An arm is un-paused only by the account holder (a request row unpause:<arm>, applied at the next
-- session start).
create table lab.state (
    scope      text        not null,        -- LIVE:<run id> or REPLAY:<run id>: the run its structures belong to
    key        text        not null,
    state      jsonb       not null,
    updated_at timestamptz not null default now(),
    primary key (scope, key)
);

-- The exchange's final settlement price of an index expiry (F&O bhavcopy), entered with --mode=lab-fsp. Required from
-- 7 Dec 2026 (CAS 2.0: the index from its constituents' 15:00-15:30 VWAP); before that the lab reads the official close
-- from md.index_tick. A lab structure never settles on a guessed price: it waits (SETTLEMENT_PENDING).
create table lab.settlement (
    underlying text          not null,
    expiry     date          not null,
    price      numeric(12, 2) not null check (price > 0),
    source     text          not null,
    entered_at timestamptz   not null default now(),
    primary key (underlying, expiry)
);

-- Defence monitor (VIRTUAL): each open structure's risk once a minute, in rupees for its quantity
-- (docs/plans/2026-12-09-defence-engine-design.md section 2). Alerts are lab.event rows (DEFENCE_ALERT / DEFENCE_CLEAR).
create table lab.defence_snapshot (
    run_id           bigint           not null references lab.run (id),
    structure_id     bigint           not null,
    at               timestamptz      not null,
    spot             double precision,
    forward          double precision,
    atm_iv           double precision,
    delta            double precision,          -- rupees per index point
    gamma            double precision,          -- rupees per point squared (P&L ~ delta dS + gamma dS^2 / 2)
    theta            double precision,          -- rupees per calendar day
    vega             double precision,          -- rupees per vol point
    liq_value        double precision,          -- closing every open leg now, depth-walked, net of exit costs
    estimated        boolean          not null,
    realized         double precision,
    unrealized       double precision,
    max_loss         double precision,          -- remaining worst loss at expiry; null for futures
    stress_worst     double precision,
    stress_cell      text,
    margin           double precision,
    short_dist_pct   double precision,
    short_dist_sigma double precision,
    liquidity        text             not null, -- OK, THIN, ILLIQUID, STALE
    primary key (structure_id, at)
);
