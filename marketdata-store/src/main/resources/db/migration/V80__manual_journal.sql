-- The manual buy's journal (user 10 Dec 2026: "yes build 1, 2 and 6 on a branch"; plan: the trade journal first, then the
-- stop and size from the trader's index lines, then a clearer card). One row per manual BUY written by the panel, with
-- what the trader saw at the click: the contract, its quote and Greeks, the size and how it was sized, and the stop plan
-- (the 25 % premium stop, or the index stop and target lines with the broker stop under them). What happened afterwards
-- (the fill, the best and worst index and premium move while held, the exit, the net) is read from exec.position and
-- the captured ticks when the journal is shown (ManualJournal), so nothing here is updated after the click.
--
-- Number: V79 is held by feature/paper-lab (lab schema, not yet merged or applied anywhere); V80 is the next free one.

create table exec.manual_journal (
    trade_intent_id    bigint           primary key references exec.trade_intent (id),
    broker_account_id  bigint           not null references acct.broker_account (id),
    session_date       date             not null,
    clicked_at         timestamptz      not null,
    actor              text             not null,
    mode               text             not null,
    underlying         text             not null check (underlying in ('NIFTY', 'SENSEX')),
    option_side        text             not null check (option_side in ('CE', 'PE')),
    symbol             text             not null,
    strike             double precision not null,
    expiry             date             not null,
    lot_size           integer          not null,
    lots               integer          not null check (lots >= 1),
    spot               double precision not null,
    bid                double precision,
    ask                double precision not null,
    spread_pct         double precision,
    iv                 double precision,
    delta              double precision,
    gamma              double precision,
    theta_per_lot_day  double precision,
    -- PREMIUM: the broker stop stop_pct below the price paid is the stop; INDEX: the trader's index lines are
    stop_mode          text             not null check (stop_mode in ('PREMIUM', 'INDEX')),
    index_stop         double precision,
    index_target       double precision,
    broker_stop_pct    double precision not null,
    -- rupees for the whole buy: the planned loss at the stop (INDEX: at the index stop line; PREMIUM: at the broker stop),
    -- the loss if only the broker stop acts, the planned gain at the target line (INDEX with a target only)
    loss_at_stop       double precision not null,
    worst_loss         double precision not null,
    reward_at_target   double precision,
    risk_budget        double precision not null,
    sizing             text             not null,
    check (stop_mode = 'PREMIUM' or index_stop > 0)
);

create index manual_journal_account_day on exec.manual_journal (broker_account_id, session_date);
