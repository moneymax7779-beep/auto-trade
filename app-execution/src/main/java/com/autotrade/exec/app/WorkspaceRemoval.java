package com.autotrade.exec.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.execution.KillSwitches;
import com.autotrade.execution.TradingDay;

/**
 * Deleting a workspace (user, 7 Dec 2026: "I should be also able to delete workspace, if by mistake duplicate is
 * created"), one click, no typed word:
 * <ul>
 *   <li>{@code GET /api/execution/workspaces/{tenant}/delete-check}: whether it can be deleted now, how, and if not, why;</li>
 *   <li>{@code POST /api/execution/workspaces/{tenant}/delete}: deletes it.</li>
 * </ul>
 * Who: the platform admin, and the workspace's OWNER when they belong to another workspace too (never their only one).
 * Never from a Telegram day-link session.
 * <p>
 * Refused (400) for a workspace with a platform ADMIN member (the platform's own), one that owns a copy group (a signal
 * source), one already deleted, and one holding an account that {@link AccountRemoval} refuses for good (a server account,
 * a static IP not retired). Refused (409) while any of its broker accounts holds a position, has a pending order or is
 * LIVE today.
 * <p>
 * A workspace with no history anywhere (no account that logged in, traded or was chosen, nothing else that refers to it
 * but its people, apps, invites, grants and shares) is <b>deleted</b> outright, with its accounts, apps (and their stored
 * keys), memberships, invites, grants and shares; its audit rows stay, marked {@code deletedTenantId}/{@code
 * deletedTenantName}. Any other is <b>closed</b>: every broker account is removed ({@link AccountRemoval}: deleted when
 * unused, else detached), its unused apps go, and the workspace is marked deleted (V73) with a {@code (deleted #id)} name
 * suffix (the name is free again). Nothing is added or traded there again; its people keep reading its trades.
 */
@RestController
class WorkspaceRemoval {

    /** What a workspace with no history may still hold; it goes with it. Anything else that refers to it is history. */
    private static final List<String> CONFIGURATION = List.of("acct.tenant_membership", "acct.copy_group_share",
            "acct.invite", "acct.support_grant", "acct.broker_credential_profile", "acct.broker_account", "exec.audit_log");

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KillSwitches audit;
    private final TradingDay tradingDay;
    private final AccountRemoval removal;
    private final TelegramNotifier telegram;

    WorkspaceRemoval(Access access, DataSource dataSource, TransactionTemplate tx, AccountRemoval removal,
                     TelegramNotifier telegram) {
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = tx;
        this.audit = new KillSwitches(dataSource);
        this.tradingDay = new TradingDay(dataSource);
        this.removal = removal;
        this.telegram = telegram;
    }

    @GetMapping("/api/execution/workspaces/{tenant}/delete-check")
    Map<String, Object> check(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long tenant) {
        Access.User user = access.user(subject);
        seen(user, tenant);
        String reason = mayDelete(user, tenant);
        if (reason == null) {
            reason = fixed(tenant);
        }
        if (reason == null) {
            reason = live(tenant);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("removable", reason == null);
        out.put("how", hasHistory(tenant) ? "CLOSE" : "DELETE");
        out.put("reason", reason);
        return out;
    }

    @PostMapping("/api/execution/workspaces/{tenant}/delete")
    Map<String, Object> delete(@RequestHeader(value = Access.HEADER, required = false) String subject,
                               @PathVariable long tenant) {
        Access.User user = access.user(subject);
        seen(user, tenant);
        String who = mayDelete(user, tenant);
        Access.require(who == null, who);
        String fixed = fixed(tenant);
        if (fixed != null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, fixed);
        }
        String name = jdbc.queryForList("select name from acct.tenant where id = ?", String.class, tenant).stream()
                .findFirst().orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such workspace"));
        List<Long> accountIds = new ArrayList<>();
        List<String> deleteRefs = new ArrayList<>();
        List<Map<String, Object>> removed = new ArrayList<>();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("tenantId", tenant);
        detail.put("name", name);
        if (user.byAdmin(tenant)) {
            detail.put("byAdmin", true);
        }
        String how = tx.execute(t -> {
            // review 7 Dec 2026: checked again under the lock: a second click or tab that waited here finds it deleted (no
            // second "(deleted #id)" suffix, no deleted_name overwritten) or gone
            if (jdbc.queryForList("select id from acct.tenant where id = ? for update", Long.class, tenant).isEmpty()) {
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such workspace");
            }
            String again = fixed(tenant);
            if (again != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, again);
            }
            String live = live(tenant);
            if (live != null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, live);
            }
            boolean history = hasHistory(tenant);
            for (BrokerAccount a : real(tenant)) {
                accountIds.addAll(removal.ids(a));
                Map<String, Object> d = new LinkedHashMap<>();
                removal.removeLocked(user, a, d, deleteRefs);
                removed.add(d);
            }
            for (long app : jdbc.queryForList("select id from acct.broker_credential_profile where tenant_id = ? order by id",
                    Long.class, tenant)) {
                removal.deleteAppIfUnused(app, deleteRefs);
            }
            if (!history) {
                // nothing left but its people, invites, grants, shares and server apps: they go; audit rows stay, marked
                jdbc.update("update exec.audit_log set detail = detail || jsonb_build_object('deletedTenantId', tenant_id, "
                        + "'deletedTenantName', ?::text), tenant_id = null where tenant_id = ?", name, tenant);
                for (String table : List.of("acct.broker_credential_profile", "acct.tenant_membership",
                        "acct.copy_group_share", "acct.invite", "acct.support_grant")) {
                    jdbc.update("delete from " + table + " where tenant_id = ?", tenant);
                }
                Integer left = jdbc.queryForObject("select count(*) from acct.broker_account where tenant_id = ?",
                        Integer.class, tenant);
                if (left != null && left > 0) {          // every account was removed above (none had history)
                    throw new IllegalStateException("workspace " + tenant + ": " + left + " accounts left after removal");
                }
                jdbc.update("delete from acct.tenant where id = ?", tenant);
                audit(user, tenant, "DELETED", detail, removed);
                return "DELETED";
            }
            audit(user, tenant, "CLOSED", detail, removed);
            if (tradingDay.stateNow(tenant).brokerAccountId() != null) {
                tradingDay.append(tenant, null, TradingDay.Mode.PAPER, "WORKSPACE_DELETED", user.id());
            }
            jdbc.update("update acct.tenant set deleted_at = now(), deleted_by = ?, deleted_name = name, "
                    + "name = name || ' (deleted #' || id || ')', default_broker_account_id = null where id = ?",
                    user.subject(), tenant);
            return "CLOSED";
        });
        removal.afterCommit(accountIds, deleteRefs);
        if ("CLOSED".equals(how) && user.byAdmin(tenant)) {
            telegram.sendToMembers(tenant, "Workspace " + name + " was deleted by " + user.subject() + "; its trades stay "
                    + "readable.");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tenantId", tenant);
        out.put("deleted", true);
        out.put("how", how);
        out.put("accounts", removed.size());
        return out;
    }

    /** The WORKSPACE_DELETED row, in the deleting transaction (review 7 Dec 2026: never a deletion without it). */
    private void audit(Access.User user, long tenant, String how, Map<String, Object> detail, List<Map<String, Object>> removed) {
        detail.put("how", how);
        detail.put("accounts", removed);
        audit.audit("DELETED".equals(how) ? null : tenant, null, user.subject(), "WORKSPACE_DELETED", detail);
    }

    /** Whether the workspace was deleted (closed, V73): nothing is added or traded there again. */
    static boolean deleted(JdbcTemplate jdbc, long tenant) {
        return Boolean.TRUE.equals(jdbc.queryForList("select deleted_at is not null from acct.tenant where id = ?",
                Boolean.class, tenant).stream().findFirst().orElse(false));
    }

    // ------------------------------------------------------------------------------------------------- the rules

    /** Null when {@code user} may delete it: the platform admin, or its OWNER who belongs to another workspace too. */
    private String mayDelete(Access.User user, long tenant) {
        if (user.viaLink()) {
            return "a workspace is not deleted from a Telegram link session: sign in fully";
        }
        if (user.admin()) {
            return null;
        }
        if (!"OWNER".equals(user.roles().get(tenant))) {
            return "only the workspace's OWNER or the platform admin may delete it";
        }
        Integer other = jdbc.queryForObject("select count(*) from acct.tenant_membership m join acct.tenant t on t.id = "
                + "m.tenant_id where m.app_user_id = ? and m.tenant_id <> ? and t.deleted_at is null and m.role in "
                + "('OWNER', 'TRADER', 'VIEWER', 'AUDITOR')", Integer.class, user.id(), tenant);
        return other != null && other > 0 ? null : "this is your only workspace: ask the platform admin";
    }

    /** What no wait fixes; null when none. */
    private String fixed(long tenant) {
        Map<String, Object> t = jdbc.queryForMap("select name, deleted_at from acct.tenant where id = ?", tenant);
        String name = (String) t.get("name");
        if (t.get("deleted_at") != null) {
            return name + " is deleted already";
        }
        Integer admins = jdbc.queryForObject("select count(*) from acct.tenant_membership where tenant_id = ? and role = "
                + "'ADMIN'", Integer.class, tenant);
        if (admins != null && admins > 0) {
            return name + " is the platform's own workspace: it is not deleted here";
        }
        Integer groups = jdbc.queryForObject("select count(*) from acct.copy_group where tenant_id = ?", Integer.class, tenant);
        if (groups != null && groups > 0) {
            return name + " owns a copy group (a signal source): it is not deleted here";
        }
        for (BrokerAccount a : real(tenant)) {
            String why = removal.fixed(a);
            if (why != null) {
                return why;
            }
        }
        return null;
    }

    /** Why not now (a position, a pending order, LIVE today on any account); null when none. */
    private String live(long tenant) {
        for (BrokerAccount a : real(tenant)) {
            String why = AccountRemoval.refusal(jdbc, tradingDay, a);
            if (why != null) {
                return why;
            }
        }
        return null;
    }

    /** Anything but configuration refers to the workspace or one of its accounts (every foreign key, from the catalog). */
    private boolean hasHistory(long tenant) {
        List<Long> ids = jdbc.queryForList("select id from acct.broker_account where tenant_id = ?", Long.class, tenant);
        if (!ids.isEmpty() && removal.hasHistory(ids)) {
            return true;
        }
        Integer removedBefore = jdbc.queryForObject("select count(*) from acct.broker_account where tenant_id = ? and "
                + "removed_at is not null", Integer.class, tenant);
        if (removedBefore != null && removedBefore > 0) {
            return true;
        }
        for (Map<String, Object> fk : jdbc.queryForList("select c.conrelid::regclass::text tbl, a.attname col "
                + "from pg_constraint c join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any(c.conkey) "
                + "where c.contype = 'f' and c.confrelid = 'acct.tenant'::regclass")) {
            String table = (String) fk.get("tbl");
            if (CONFIGURATION.contains(table)) {
                continue;
            }
            Boolean any = jdbc.queryForObject("select exists (select 1 from " + table + " where \"" + fk.get("col")
                    + "\" = ?)", Boolean.class, tenant);
            if (Boolean.TRUE.equals(any)) {
                return true;
            }
        }
        return false;
    }

    /** The workspace's broker accounts still there (not twins, not removed). */
    private List<BrokerAccount> real(long tenant) {
        List<Long> ids = jdbc.queryForList("select id from acct.broker_account where tenant_id = ? and paper_of_account_id "
                + "is null and removed_at is null order by id", Long.class, tenant);
        return ids.stream().map(id -> accounts.byId(id).orElseThrow()).toList();
    }

    private void seen(Access.User user, long tenant) {
        if (!user.sees(tenant)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such workspace");
        }
    }
}
