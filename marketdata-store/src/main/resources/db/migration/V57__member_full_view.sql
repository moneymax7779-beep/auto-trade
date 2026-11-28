-- The owner's switch that lets the trader (member) logins see what the owner sees (user 28 Nov 2026: "create a flag or
-- toggle for the owner to enable so that trader accounts can see what exactly owner/primary account can see"; then
-- "users should only see the index pages with all their panels"). Off by default: members see the index chart and the
-- trades only (10 Nov 2026). On: the index pages with every panel the owner sees there, read-only; the owner's other pages
-- and every write stay the owner's. Each change is a row (who, when); the newest row is the current setting, none = off.
create table acct.member_view_change (
    id          bigserial   primary key,
    full_view   boolean     not null,
    changed_by  text        not null,
    changed_at  timestamptz not null default now()
);
create index member_view_change_latest on acct.member_view_change (changed_at desc, id desc);
