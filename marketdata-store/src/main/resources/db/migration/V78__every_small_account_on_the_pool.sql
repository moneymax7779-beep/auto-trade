-- Every small account trades from one pool (user 9 Dec 2026, after V77 moved Ravali Kotak and myzerodha: "move My Upstox
-- to v32 too, which ever having the capital 1 lac or less should use the same").
-- V77 moved only enabled accounts on follower-risk v29-v31. This moves every real broker follower account (not a paper
-- book, not a paper twin, not a removed account) with an allocation of Rs 1 L or less on any older follower-risk file
-- (vN, N < 32) to follower-risk v32, enabled or not, and the paper twin of each, whatever follower-risk file it is on.
-- On 9 Dec GCP that is My Upstox (Rs 50 K, v9) and its twin, venkatreddy (Rs 10 K, v9) and its twin, and two disabled
-- Zerodha accounts on v3. From now on the application keeps the rule: an account created, or saved, at Rs 1 L or less on
-- an older file is put on v32 (SmallAccounts). ZERODHA-1 (Rs 3 L), the paper books (PAPER-1 frozen until ~19 Jan, the
-- PAPER-40 research books) and accounts on a later or another kind of file are left as they are.
-- Every account changed is audited (actor 'migration V78', action SMALL_ACCOUNT_POOL, riskFileBefore / riskFile).
-- Rollback: risk_file back to the audit row's riskFileBefore.

create temporary table v78_accounts on commit drop as
select a.id, a.tenant_id, a.risk_file
from acct.broker_account a
where a.paper_of_account_id is null and a.broker_type <> 'PAPER' and a.account_role = 'FOLLOWER_TRADE'
  and a.allocated_capital > 0 and a.allocated_capital <= 100000
  and a.risk_file ~ 'follower-risk\.v[0-9]+\.yaml$'
  and substring(a.risk_file from 'follower-risk\.v([0-9]+)\.yaml$')::int < 32;

insert into v78_accounts (id, tenant_id, risk_file)
select t.id, t.tenant_id, t.risk_file
from acct.broker_account t join v78_accounts m on t.paper_of_account_id = m.id
where t.risk_file ~ 'follower-risk\.v[0-9]+\.yaml$'
  and t.risk_file !~ 'follower-risk\.v32\.yaml$';

update acct.broker_account a
set risk_file = regexp_replace(a.risk_file, 'follower-risk\.v[0-9]+\.yaml$', 'follower-risk.v32.yaml'),
    updated_at = now()
from v78_accounts m
where a.id = m.id;

insert into exec.audit_log (tenant_id, broker_account_id, actor, action, detail)
select m.tenant_id, m.id, 'migration V78', 'SMALL_ACCOUNT_POOL',
       jsonb_build_object('riskFileBefore', m.risk_file, 'riskFile', a.risk_file,
                          'reason', 'accounts of Rs 1 L or less put the full capital on the first signal (user 9 Dec 2026)')
from v78_accounts m join acct.broker_account a on a.id = m.id;
