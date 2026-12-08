-- Regime Phase 0 (docs/REGIME-PHASE0.md): observed market state, one row per session, underlying and minute.
-- Observational only: nothing in the trading path reads this table. Written by the session's RegimeWriter
-- (background thread) only when autotrade.trading.regime-snapshots=true; additive and idempotent (the Mac dev DB
-- may get this DDL by hand before Flyway sees it). NaN inputs are stored as null; quality says why.
create table if not exists trade.regime_snapshot (
    session_id              bigint not null references trade.session (id),
    underlying              text not null,
    obs_time                timestamptz not null,       -- the feature snapshot's time (the decision time)
    data_watermark          timestamptz,                -- obs_time minus the spot's age: the newest input used (null: age unknown)
    session_date            date not null,
    feature_version         text not null,              -- regime-features-v1
    features_hash           text,                       -- the features file the snapshot came from
    quality                 text not null,              -- OK, WARMUP, STALE, MISSING
    bars_seen               int not null,             -- completed one-minute tick bars used so far today
    gap_minutes_60          int not null,             -- of the last 60 observed minutes, those with no spot tick (no bar added)
    spot_age_s              double precision,
    option_age_s            double precision,
    vix_age_s               double precision,
    er30                    double precision,
    er60                    double precision,
    adx30                   double precision,
    adx60                   double precision,
    move30_atr              double precision,
    day_move_atr            double precision,
    rv30                    double precision,
    vix                     double precision,
    vix_change_open_pct     double precision,
    vix_change_prev_close_pts double precision,
    rv30_vs_vix             double precision,
    prev_day_range_pct      double precision,
    day_range_vs_expected   double precision,
    dte_trading_days        int,
    minutes_to_expiry_close bigint,
    expiry_day              boolean,                  -- null when the expiry is unknown
    straddle_mid            double precision,
    straddle_pct_of_spot    double precision,           -- straddle_mid / spot x 100; raw, not split into spot / IV / time effects
    straddle_spread_pct     double precision,
    gex_proxy               double precision,           -- OptionsFeatures.gexShare: naive convention, not measured dealer positioning
    spot_vs_open_pct        double precision,
    dist_pdh_atr            double precision,
    dist_pdl_atr            double precision,
    dist_vwap_proxy_atr     double precision,
    primary key (session_id, underlying, obs_time)
);
create index if not exists regime_snapshot_day on trade.regime_snapshot (session_date, underlying, obs_time);

-- The regime state a candidate (entry / add request, approved or refused) was decided under: join on
-- (session_id, underlying, regime_at) = trade.regime_snapshot's key. Null when regime snapshots are off.
alter table trade.candidate add column if not exists regime_at timestamptz;
