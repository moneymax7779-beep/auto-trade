-- Which indices an account trades (user 1 Dec 2026: "as a trader/owner I should be able to select which
-- NIFTY/SENSEX/BANKNIFTY to be traded"). Null: every index the live set trades (as before). A strategy's new entry or
-- add on an index outside the list is refused (INDEX_OFF); exits are never stopped, and a trader's own manual or desk
-- trade is theirs to place. The paper twin follows its broker account.
alter table acct.broker_account add column underlyings text[]
    check (underlyings is null or (cardinality(underlyings) > 0 and underlyings <@ array['NIFTY', 'SENSEX', 'BANKNIFTY']));

-- today's plan records the indices too (null: the account's setting at the time, unchanged)
alter table acct.account_day_plan add column underlyings text[];
