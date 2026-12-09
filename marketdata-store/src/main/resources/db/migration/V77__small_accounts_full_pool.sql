-- Small accounts trade from one pool (user 9 Dec 2026, after myzerodha (Rs 54 K, v30) and Ravali Kotak (Rs 35 K, v29)
-- took no system trade all day because one lot did not fit their per-strategy shares: "budget below 1 lac rupees should
-- use the full capital and trade, honoring the stop loss limit, which ever strategy triggers first open that position").
-- follower-risk v32 = v31 + v28's pool: at Rs 1 L of equity or less the first signal of any of the account's strategies
-- takes 97 % of the free capital, other signals are refused while it is open, and its broker stop rests where a fill at
-- the stop's limit loses at most the day's loss room (sized down when even a 10 % stop would lose more).
--
-- Moved to v32: every enabled real broker account (a follower, not a paper book, not a paper twin) with an allocation of
-- Rs 1 L or less on follower-risk v29, v30 or v31 (the files V74 and 8 Dec put LIVE accounts on), and the enabled paper
-- twin of each, whatever follower-risk file it is on, so a PAPER day sizes as a LIVE day would. Larger accounts
-- (ZERODHA-1), paper books (PAPER-1, frozen until ~19 Jan) and accounts on other files are left as they are. An account
-- whose capital is raised above Rs 1 L later trades as on v31 (the pool is off above it); v32 differs from v31 only in
-- the pool and a 3 % broker funds buffer (v31: 10 %).
-- Every account changed is audited (actor 'migration V77', action SMALL_ACCOUNT_POOL, riskFileBefore / riskFile).
-- Rollback: risk_file back to the audit row's riskFileBefore.

create temporary table v77_accounts on commit drop as
select a.id, a.tenant_id, a.risk_file
from acct.broker_account a
where a.enabled and a.paper_of_account_id is null and a.broker_type <> 'PAPER' and a.account_role = 'FOLLOWER_TRADE'
  and a.allocated_capital <= 100000
  and a.risk_file ~ 'follower-risk\.v(29|30|31)\.yaml$';

insert into v77_accounts (id, tenant_id, risk_file)
select t.id, t.tenant_id, t.risk_file
from acct.broker_account t join v77_accounts m on t.paper_of_account_id = m.id
where t.enabled and t.risk_file ~ 'follower-risk\.v[0-9]+\.yaml$';

update acct.broker_account a
set risk_file = regexp_replace(a.risk_file, 'follower-risk\.v[0-9]+\.yaml$', 'follower-risk.v32.yaml'),
    updated_at = now()
from v77_accounts m
where a.id = m.id;

insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail)
select m.tenant_id, m.id, 'migration V77', 'SMALL_ACCOUNT_POOL',
       jsonb_build_object('riskFileBefore', m.risk_file, 'riskFile', a.risk_file,
                          'reason', 'accounts of Rs 1 L or less put the full capital on the first signal (user 9 Dec 2026)')
from v77_accounts m join acct.broker_account a on a.id = m.id;
