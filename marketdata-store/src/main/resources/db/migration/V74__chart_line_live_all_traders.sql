-- Chart lines LIVE for every trader (user 7 Dec 2026: "I should be able to place live orders for all traders with line
-- strategy", then "even the manual trade should be eligible for LIVE trade"). The LIVE path for a hand-drawn line exists since 28 Nov (V58-V60, plan
-- docs/plans/2026-11-28-chart-line-live-plan.md): a line armed LIVE reaches every subscriber of chart-line, and an account
-- takes it LIVE only when chart-line is on its risk file's live.strategies, on the owner's global LIVE list and on the
-- account's own LIVE choice. None of the three held it on any account, so no account could take a LIVE line. This turns
-- it on for every account that trades LIVE today. Each line is still PAPER unless armed LIVE, and each account keeps its
-- own LIVE choice (Accounts page) to take chart-line off again. The trader's manual buy (strategy manual, the index page's
-- BUY CE / BUY PE) is blocked the same way (no file since v13 lists it) and is made LIVE-eligible alongside.
--
-- 1. The owner's global LIVE list (V33) gets chart-line and manual.
-- 2. Every enabled real account trading LIVE (trade_mode LIVE, LIVE trading on, a follower) on follower-risk v23 or v24
--    moves to v29 or v30: the same file plus chart-line and manual in live.strategies, a 1-lot ceiling per chart-line
--    entry (live.max_lots) and a Rs 10,000 day loss each for chart-line and manual (capital.strategy_daily_loss),
--    decisions D3 and D5 of the 28 Nov plan. An account on any other file is left as it is (none on GCP on 7 Dec).
-- 3. Its LIVE choice gets chart-line and manual. An account with no choice of its own (null) keeps none: it trades the owner's global
--    list within its file (LiveStrategies.effective), which now both hold them; writing a list there would drop
--    the global list's other strategies from it (ZERODHA-1 on GCP, 7 Dec).
-- 4. It and its enabled paper twin subscribe to chart-line in the LIVE-SET copy group its workspace owns or is shared
--    (a disabled subscription is enabled). Manual needs none: a manual buy writes its own batch (ManualOrders).
-- Every account changed is audited (actor 'migration V74', action CHART_LINE_LIVE, before and after).
-- Rollback: chart-line and manual out of the global list; risk_file back to v23/v24; live_strategies back to the audit row's
-- liveStrategiesBefore; the subscriptions this added or enabled disabled.

update acct.live_strategy_policy
set strategies = strategies || array(select x from unnest(array['chart-line', 'manual']) x where x <> all (strategies)),
    changed_by = 'migration V74', changed_at = now()
where not (strategies @> array['chart-line', 'manual']);

create temporary table v74_accounts on commit drop as
select a.id, a.tenant_id, a.risk_file, a.live_strategies
from acct.broker_account a
where a.enabled and a.paper_of_account_id is null and a.broker_type <> 'PAPER'
  and a.trade_mode = 'LIVE' and a.live_trading_enabled and a.account_role = 'FOLLOWER_TRADE'
  and (a.risk_file like '%follower-risk.v23.yaml' or a.risk_file like '%follower-risk.v24.yaml');

update acct.broker_account a
set risk_file = replace(replace(a.risk_file, 'follower-risk.v23.yaml', 'follower-risk.v29.yaml'),
                        'follower-risk.v24.yaml', 'follower-risk.v30.yaml'),
    live_strategies = case
        when a.live_strategies is null then null
        else a.live_strategies || array(select x from unnest(array['chart-line', 'manual']) x
                                        where x <> all (a.live_strategies)) end,
    updated_at = now()
from v74_accounts m
where a.id = m.id;

-- the account and its enabled paper twin
create temporary table v74_subscribers on commit drop as
select m.id as account_id, m.tenant_id from v74_accounts m
union
select t.id, t.tenant_id from acct.broker_account t join v74_accounts m on t.paper_of_account_id = m.id where t.enabled;

-- the LIVE-SET group the account's workspace owns or is shared (V27 copy_group_share), as the Strategies page reads it
create temporary table v74_groups on commit drop as
select x.account_id, g.id as copy_group_id
from v74_subscribers x join acct.copy_group g on g.name = 'LIVE-SET'
  and (g.tenant_id = x.tenant_id or exists (select 1 from acct.copy_group_share sh
                                            where sh.copy_group_id = g.id and sh.tenant_id = x.tenant_id));

update acct.strategy_subscription s
set enabled = true, enabled_at = now()
from v74_groups x
where s.copy_group_id = x.copy_group_id and s.broker_account_id = x.account_id
  and s.strategy_id = 'chart-line' and not s.enabled;

insert into acct.strategy_subscription (copy_group_id, broker_account_id, strategy_id, enabled, enabled_at)
select x.copy_group_id, x.account_id, 'chart-line', true, now()
from v74_groups x
on conflict (copy_group_id, broker_account_id, strategy_id) do nothing;

insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail)
select m.tenant_id, m.id, 'migration V74', 'CHART_LINE_LIVE',
       jsonb_build_object('riskFileBefore', m.risk_file, 'riskFile', a.risk_file,
                          'liveStrategiesBefore', to_jsonb(m.live_strategies), 'liveStrategies', to_jsonb(a.live_strategies),
                          'reason', 'chart lines and manual buys LIVE for every trader (user 7 Dec 2026)')
from v74_accounts m join acct.broker_account a on a.id = m.id;
