-- Firefighting fix 2 (user 10 Dec 2026, "Build fix 2"): a per-account switch, off by default (nothing changes until an
-- owner turns it on). On: a long option the broker holds in our product that the platform did not buy (a hand trade
-- in the broker's app), seen at two reconciliations in a row and explained by today's fills that are not ours, is
-- adopted as a platform position of strategy 'hand': it gets the account's default broker stop, and the flatten,
-- flatten-all, daily-loss flatten and end-of-day square-off sell it like any position. The account's kill switch is
-- still engaged (entries stop until a person releases it), as for any hand trade today.
alter table acct.broker_account add column manage_hand_positions boolean not null default false;
