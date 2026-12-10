-- Indexes for the trader Overview (user 10 Dec 2026: "yes add V83"), which every open browser tab reads every 5 s while a
-- LIVE position is open (15 s otherwise). Its reads that had no index:
--   exec.position by its entry intent (a closed position's ADD fills, a signal's position): only the primary key and the
--     open-positions partial index (position_open) existed, so each lookup scanned the table;
--   exec.position per account by close time (today's closed trades, the 30-day history, the equity's realised net since
--     its date): the same scans the execution worker's own daily-loss check makes each turn;
--   exec.trade_intent per account by creation time (today's signals): trade_intent_open covers working states only.
-- Additive only: no table, column or row changes. A plain (not CONCURRENTLY) build takes a short write lock on each
-- table; at a few thousand rows it is milliseconds, and deploys run outside market hours.
--
-- Number: V81 is held by research/r1-r3-vol (V81__research_vol_panel, pushed, not merged) and V82 by
-- feature/stops-only-tighten (V82__manage_hand_positions, not merged). Both renumber to V84+ before they merge: Flyway
-- here runs without outOfOrder, so a number below the newest applied one is refused at start.

create index if not exists position_entry_intent on exec.position (entry_trade_intent_id);
create index if not exists position_account_closed on exec.position (broker_account_id, closed_at);
create index if not exists trade_intent_account_created on exec.trade_intent (broker_account_id, created_at);
