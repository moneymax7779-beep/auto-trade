package com.autotrade.exec.app;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/**
 * Who may see and do what (live plan section 2a, "Tenancy" and "Roles"): a user's memberships (acct.tenant_membership)
 * decide which tenants' accounts they see; OWNER, ADMIN and TRADER may act (kill, release, flatten) on their tenants'
 * accounts, VIEWER and AUDITOR only read; ADMIN alone may engage GLOBAL_LIVE.
 * <p>
 * <b>SUPPORT</b> (trader workspaces, 7 Nov 2026, V29): the platform admin in a family member's workspace. Without a grant
 * they see it and may stop trouble at once (engage a kill switch, flatten, exit a position: {@link User#emergency}); with
 * an active grant from the member ({@code acct.support_grant}), or in a workspace that has no OWNER at all (a viewer-only
 * workspace nobody else could run), they act and manage like an OWNER.
 * <p>
 * The user is the {@code X-Autotrade-User} header (the Keycloak subject). Until Keycloak is in front (L3) this is not
 * authentication: the service binds 127.0.0.1 only, and nothing here is reachable from outside the host.
 */
@Component
class Access {

    static final String HEADER = "X-Autotrade-User";

    /**
     * The request attribute {@link SignedUserFilter} sets to the link session id the proxy named inside its signature
     * (trader day link, plan 2026-11-30 P1a).
     */
    static final String LINK_ATTRIBUTE = "autotrade.link";

    /**
     * @param id        acct.app_user id
     * @param granted   tenants where this user is SUPPORT with an active grant
     * @param ownerless tenants where this user is SUPPORT and no active OWNER exists
     * @param linkId    the day-link session the user came through (plan 2026-11-30 P1a), null for a full sign-in
     * @param linkSince when that link was used (the session's start), null for a full sign-in
     */
    record User(long id, String subject, Map<Long, String> roles, Set<Long> granted, Set<Long> ownerless, Long linkId,
                java.time.Instant linkSince) {

        User(long id, String subject, Map<Long, String> roles, Set<Long> granted, Set<Long> ownerless) {
            this(id, subject, roles, granted, ownerless, null, null);
        }

        /** Signed in through a Telegram day link (a limited session), not a full Keycloak sign-in. */
        boolean viaLink() {
            return linkId != null;
        }

        boolean sees(long tenantId) {
            return roles.containsKey(tenantId);
        }

        /** SUPPORT in this tenant (the platform admin in a member's workspace). */
        boolean support(long tenantId) {
            return "SUPPORT".equals(roles.get(tenantId));
        }

        /**
         * SUPPORT working with the member's grant, or in a workspace without an active OWNER. Never from a Telegram day-link
         * session (review 30 Nov 2026): the platform admin's reach needs a full sign-in.
         */
        boolean helping(long tenantId) {
            return !viaLink() && support(tenantId) && (granted.contains(tenantId) || ownerless.contains(tenantId));
        }

        boolean mayAct(long tenantId) {
            String role = roles.get(tenantId);
            return "OWNER".equals(role) || "ADMIN".equals(role) || "TRADER".equals(role) || helping(tenantId);
        }

        /** Stopping trouble: engage a kill switch, flatten, exit a position. Anyone who may act, and SUPPORT always. */
        boolean emergency(long tenantId) {
            return mayAct(tenantId) || support(tenantId);
        }

        /** OWNER or ADMIN (or SUPPORT helping): may create accounts and change their capital, limits and strategies. */
        boolean manages(long tenantId) {
            String role = roles.get(tenantId);
            return "OWNER".equals(role) || "ADMIN".equals(role) || helping(tenantId);
        }

        /** The platform admin: ADMIN of a tenant (their own). */
        boolean admin() {
            // review 30 Nov 2026: never from a Telegram day-link session (whoever holds the owner's Telegram is not the admin)
            return !viaLink() && roles.containsValue("ADMIN");
        }

        /**
         * Exiting a position or flattening an account of {@code tenantId} (admin exit desk, user 20 Nov 2026, decision 4):
         * whoever may stop trouble there ({@link #emergency}), and the platform admin in every tenant, a member of it or not.
         */
        boolean mayExit(long tenantId) {
            return emergency(tenantId) || admin();
        }

        /**
         * An exit by someone other than the workspace's own people (admin exit desk, user 20 Nov 2026): SUPPORT (the platform
         * admin in a member's workspace, with or without a grant) or no membership at all (the admin from the desk). They
         * give a reason, the audit says {@code by_admin}, the members are told. OWNER, ADMIN and TRADER act as before.
         */
        boolean byAdmin(long tenantId) {
            return !roles.containsKey(tenantId) || support(tenantId);
        }

        List<Long> tenants() {
            return List.copyOf(roles.keySet());
        }
    }

    private final JdbcTemplate jdbc;

    Access(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    User user(String subject) {
        if (subject == null || subject.isBlank()) {
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "no " + HEADER);
        }
        List<Long> ids = jdbc.queryForList("select id from acct.app_user where external_subject = ? and status = 'ACTIVE'",
                Long.class, subject);
        if (ids.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no tenant for " + subject);
        }
        long id = ids.getFirst();
        Map<Long, String> roles = jdbc.queryForList("select tenant_id, role from acct.tenant_membership where app_user_id = ?",
                id).stream().collect(Collectors.toMap(r -> ((Number) r.get("tenant_id")).longValue(),
                r -> (String) r.get("role")));
        if (roles.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "no tenant for " + subject);
        }
        Set<Long> granted = Set.of(), ownerless = Set.of();
        if (roles.containsValue("SUPPORT")) {
            granted = Set.copyOf(jdbc.queryForList("select distinct g.tenant_id from acct.support_grant g "
                    + "where g.granted_to = ? and g.revoked_at is null and g.expires_at > now()", Long.class, id));
            // no OWNER membership at all (code review 7 Nov 2026: a disabled OWNER still owns it, so disabling a member is
            // never a way for SUPPORT to run their workspace without a grant)
            ownerless = Set.copyOf(jdbc.queryForList("select m.tenant_id from acct.tenant_membership m where m.app_user_id = ? "
                    + "and m.role = 'SUPPORT' and not exists (select 1 from acct.tenant_membership o where o.tenant_id = "
                    + "m.tenant_id and o.role = 'OWNER')", Long.class, id));
        }
        // the first sign-in accepts a pending invite; last seen at most every 5 minutes (a write per page, not per call)
        if (jdbc.update("update acct.app_user set last_seen_at = now() where id = ? and (last_seen_at is null "
                + "or last_seen_at < now() - interval '5 minutes')", id) > 0) {
            jdbc.update("update acct.invite set status = 'ACCEPTED', accepted_at = now() where username = ? "
                    + "and status = 'PENDING'", subject);
        }
        Long linkId = null;
        java.time.Instant linkSince = null;
        String link = currentLink();
        if (link != null) {
            // a day-link session (plan 2026-11-30 P1a): it must be this user's, used, not revoked and not over
            long linkRow;
            try {
                linkRow = Long.parseLong(link);
            } catch (NumberFormatException e) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "bad link session");
            }
            List<java.sql.Timestamp> since = jdbc.queryForList("select used_at from acct.day_link where id = ? and "
                    + "app_user_id = ? and used_at is not null and revoked_at is null and session_ends_at > now()",
                    java.sql.Timestamp.class, linkRow, id);
            if (since.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "the link session has ended: ask the bot for "
                        + "a new link (/day) or sign in");
            }
            linkId = linkRow;
            linkSince = since.getFirst().toInstant();
        }
        return new User(id, subject, roles, granted, ownerless, linkId, linkSince);
    }

    /** The link session the current request came through, when it did ({@link SignedUserFilter}). */
    private static String currentLink() {
        if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                instanceof org.springframework.web.context.request.ServletRequestAttributes a) {
            Object link = a.getRequest().getAttribute(LINK_ATTRIBUTE);
            return link == null ? null : link.toString();
        }
        return null;
    }

    static void require(boolean allowed, String what) {
        if (!allowed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, what);
        }
    }
}
