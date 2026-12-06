-- The admin's global first target for LIVE accounts (user 6 Dec 2026: "I should have a global initials target to be set
-- for all the paper and live accounts. So, especially for live accounts, paper accounts can run whatever the strategy exit
-- decides, but I should be able to set for global for live accounts"). Answers the same day: a % of the position's average
-- entry premium; the same lock as the per-position first target (V54); the whole position; every LIVE position in every
-- workspace, open now and opened later; a per-position target wins; only the platform admin sets it, on the exit desk.
-- PAPER positions keep their strategies' own exits.
--
-- One row (id = true). target_pct null: off. generation goes up on every change, so the watcher
-- (com.autotrade.execution.PositionTargets#applyGlobal) knows which positions still hold an older one.
create table exec.global_live_target (
    id          boolean     primary key default true check (id),
    target_pct  numeric     check (target_pct is null or (target_pct > 0 and target_pct <= 1000)),
    reason      text,
    generation  int         not null default 0,
    set_by      text,
    set_at      timestamptz,
    updated_at  timestamptz not null default now()
);
insert into exec.global_live_target (id) values (true);

-- A position's target made from the global one: from_global, and the global generation it was made from. A person setting
-- or removing the position's own target turns from_global off, and the global target never touches that position again.
alter table exec.position_target
    add column from_global       boolean not null default false,
    add column global_generation int;
create index position_target_from_global on exec.position_target (global_generation) where from_global;
