-- Remove a broker account that has history (user, 7 Dec 2026: "As a trader I should be able to delete the broker details
-- so that some other trading account may or may not use it"). An account that never logged in or traded is still deleted
-- outright (8 Nov 2026); one with history is detached instead: its row, orders, positions, ledger and audit stay readable
-- in its workspace, while its broker details go. Its client id moves to removed_client_id (V50's index and the app's
-- one-account-per-client rule free the client for another account), its broker app link and sessions go, it trades
-- nothing (DISABLED, PAPER, not LIVE-eligible) and its name gets a '(removed #id)' suffix so the name is free again.
alter table acct.broker_account
    add column removed_at        timestamptz,
    add column removed_by        text,
    add column removed_name      text,
    add column removed_client_id text,
    add constraint broker_account_removed_check check (removed_at is null or (not enabled and not live_trading_enabled
        and trade_mode = 'PAPER' and account_role = 'DISABLED' and credential_profile_id is null
        and external_broker_user_id is null));

-- Deleting a workspace (user, 7 Dec 2026: "I should be also able to delete workspace, if by mistake duplicate is
-- created"). One with no history is deleted outright. One with history is closed instead: every broker account is
-- removed as above, its name gets a '(deleted #id)' suffix (the name is free again), nothing is added or traded there,
-- and its people keep reading its trades.
alter table acct.tenant
    add column deleted_at   timestamptz,
    add column deleted_by   text,
    add column deleted_name text;
