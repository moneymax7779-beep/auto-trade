-- A trader changes capital and loss limit at any time of the day, as long as the broker holds the money (user 9 Dec
-- 2026). The engine reads a LIVE account's free funds inside its own execution lane (at most once a minute) and keeps
-- the newest reading here; the Accounts page and today's plan refuse a capital raise above that reading plus the
-- premium in the account's open positions. One row per broker account, overwritten by each read.
create table exec.broker_funds_reading (
    broker_account_id bigint        primary key references acct.broker_account (id) on delete cascade,
    available         numeric(16,2) not null,
    read_at           timestamptz   not null
);
