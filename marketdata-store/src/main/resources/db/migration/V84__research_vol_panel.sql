-- V84 (10 Dec 2026; written as V81, renumbered 11 Dec after main took V83): research data for R1-R3 of the quant research assessment
-- (docs/plans/2026-12-10-quant-research-architecture-assessment.md; account holder: "Now do R1-R3 with the backfill").
-- New tables only; nothing existing changes and no engine reads them. Written idempotently (if not exists) because the
-- Mac research database is behind on Flyway and gets this file by hand; Flyway applies it normally elsewhere.

create schema if not exists ref;
create schema if not exists research;

-- One row per downloaded exchange bhavcopy file (or a session that had none): provenance of every ref.fo_bhavcopy row.
create table if not exists ref.bhavcopy_file (
    trade_date   date        not null,
    exchange     text        not null check (exchange in ('NSE', 'BSE')),
    status       text        not null check (status in ('LOADED', 'NO_SESSION')),
    rows_kept    integer,
    sha256       text,
    url          text        not null,
    loaded_at    timestamptz not null default now(),
    primary key (trade_date, exchange)
);

-- Index option and index future rows of the exchange F&O bhavcopy (UDiFF), NIFTY from NSE and SENSEX from BSE.
-- close = ClsPric (the exchange's closing price), last = LastPric (last trade), settle = SttlmPric (on an expiry day the
-- final settlement price of the expiring contracts), underlying = UndrlygPric. Futures: strike 0, option_type 'FUT'.
create table if not exists ref.fo_bhavcopy (
    trade_date   date             not null,
    exchange     text             not null,
    underlying   text             not null,
    instrument   text             not null check (instrument in ('IDO', 'IDF')),
    expiry       date             not null,
    strike       numeric(12, 2)   not null,
    option_type  text             not null check (option_type in ('CE', 'PE', 'FUT')),
    open         double precision,
    high         double precision,
    low          double precision,
    close        double precision,
    last         double precision,
    prev_close   double precision,
    underlying_price double precision,
    settle       double precision,
    oi           bigint,
    oi_change    bigint,
    volume       bigint,
    turnover     double precision,
    trades       bigint,
    lot_size     integer,
    primary key (trade_date, underlying, expiry, strike, option_type)
);
create index if not exists fo_bhavcopy_und_date on ref.fo_bhavcopy (underlying, trade_date);

-- Daily index summary built from 1-minute bars (hist.candle, ref.index_candle, own capture): close-to-close and
-- intraday realised variance. rv_intraday = sum of squared 1-minute log returns 09:15-15:30; overnight = log(open/prev close).
create table if not exists ref.index_daily (
    session_date date             not null,
    symbol       text             not null,
    open         double precision not null,
    high         double precision not null,
    low          double precision not null,
    close        double precision not null,
    rv_intraday  double precision,
    overnight_ret double precision,
    n_bars       integer          not null,
    source       text             not null,
    built_at     timestamptz      not null default now(),
    primary key (session_date, symbol)
);

-- Scheduled macro events, one source per row (curated: research/data/market-events.csv).
create table if not exists ref.market_event (
    event_date     date not null,
    event_time_ist time,
    kind           text not null check (kind in ('RBI_MPC', 'UNION_BUDGET', 'ELECTION_RESULT', 'US_FOMC', 'US_CPI')),
    name           text not null,
    source_url     text not null,
    note           text,
    primary key (event_date, kind)
);

-- Trial registry (R1): every registered test, its split, power analysis and verdict. family_trials is the count the
-- deflated Sharpe ratio pays for. Rows are written before the hold-out is read; the verdict is added once.
create table if not exists research.trial (
    id              text primary key,
    family          text        not null,
    hypothesis      text        not null,
    kind            text        not null check (kind in ('STRATEGY', 'MEASUREMENT', 'DESCRIPTIVE')),
    registered_at   timestamptz not null default now(),
    design_from     date, design_to     date,
    validation_from date, validation_to date,
    holdout_from    date, holdout_to    date,
    planned_n       integer,
    pilot_sd        double precision,
    mde             double precision,
    plausible_effect double precision,
    family_trials   integer,
    holdout_read_at timestamptz,
    status          text        not null default 'REGISTERED'
                    check (status in ('REGISTERED', 'DESCRIPTIVE_ONLY', 'PASS', 'FAIL', 'INCONCLUSIVE')),
    spec            jsonb       not null default '{}'::jsonb,
    result          jsonb
);

-- R3 volatility forecaster output, one row a session and index: the forecast for the next session made at the close.
create table if not exists research.vol_forecast (
    session_date  date             not null,           -- the forecast is made after this session's close
    symbol        text             not null,
    model         text             not null,           -- e.g. har-vix.v1
    forecast_var  double precision,                    -- next session's total variance (overnight + intraday), daily units
    realised_var  double precision,                    -- filled once the next session is known
    state         text             not null check (state in ('LOW', 'NORMAL', 'HIGH', 'EXPANDING', 'UNKNOWN')),
    reason        text,                                -- why UNKNOWN, or how the state was set
    built_at      timestamptz      not null default now(),
    primary key (session_date, symbol, model)
);

-- R2 panel: one row per session, index and expiry rank (1 = nearest, 2 = next): the ATM straddle's delta-hedged P&L
-- over the next session and the variance gap. Points are index points per unit; rupees per lot.
create table if not exists research.vrp_day (
    session_date   date             not null,
    symbol         text             not null,
    expiry_rank    smallint         not null,
    expiry         date             not null,
    sessions_to_expiry smallint     not null,
    strike         numeric(12, 2)   not null,
    forward        double precision not null,
    straddle       double precision not null,
    iv             double precision,
    vega_1pt       double precision,                   -- straddle vega per 1 vol point, index points
    delta          double precision,
    next_date      date,
    next_straddle  double precision,
    next_forward   double precision,
    hedged_pnl_short double precision,                 -- short straddle, delta-hedged with the forward, gross, points
    rv_next        double precision,                   -- next session's total realised variance, daily units
    iv_var_day     double precision,                   -- iv^2 / 252
    lot_size       integer,
    cost_points    double precision,                   -- modelled cost of the day's share of the trade, points
    built_at       timestamptz      not null default now(),
    primary key (session_date, symbol, expiry_rank)
);
