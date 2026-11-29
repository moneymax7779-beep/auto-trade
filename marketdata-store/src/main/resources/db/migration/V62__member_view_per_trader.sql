-- The owner's "what trader accounts see" switch is per trader, not global (user 29 Nov 2026: "This flag has to be specific
-- to a trader, should not be global"). Each change names the trader login it is for: their Keycloak username, the
-- signed-in principal's name (preferred_username), the same name the Family page lists, kept lower case. The newest row
-- for a trader is that trader's setting; a trader with no row is off (the index chart and the trades only).
--
-- The rows written before this migration (V57) have no member: they were the one global switch. They stay as history but
-- no longer grant full view to anyone: from here every trader is off until the owner turns that trader on.
alter table acct.member_view_change add column member text;

-- every new change names its trader (NOT VALID: the old global rows, member null, are kept as they are)
alter table acct.member_view_change add constraint member_view_change_member
    check (member is not null and member <> '' and member = lower(member)) not valid;

create index member_view_change_member_latest on acct.member_view_change (member, id desc) where member is not null;
-- V57's index served "the newest row of all", which nothing reads any more
drop index acct.member_view_change_latest;
