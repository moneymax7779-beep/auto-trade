package com.autotrade.exec.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import com.autotrade.account.TradeMode;
import com.autotrade.execution.KillSwitches;
import com.autotrade.execution.TradingDay;

/**
 * Removing a broker account from its workspace (user, 7 Dec 2026: "As a trader I should be able to delete the broker
 * details so that some other trading account may or may not use it"), one click, no typed word:
 * <ul>
 *   <li>{@code GET /api/execution/accounts/{id}/remove-check}: whether it can be removed now, how, and if not, why;</li>
 *   <li>{@code POST /api/execution/accounts/{id}/remove}: removes it.</li>
 * </ul>
 * Who: the workspace's OWNER or ADMIN (SUPPORT with the member's grant), the TRADER whose account it is, and the platform
 * admin. Never from a Telegram day-link session.
 * <p>
 * Refused (409) while the account or its paper twin holds an open position, has an order working at the broker, an entry
 * not yet done or an armed chart order, and while it trades LIVE today (the day's LIVE broker, or LIVE by its own mode in
 * an ACCOUNT_MODE workspace). Refused (400) for a paper twin (its real account is removed with it), a server account
 * (legacy label), a copy group's signal source and an account with a static IP not yet retired.
 * <p>
 * An account with no history (never logged in, traded, planned or chosen: no row anywhere that refers to it but its
 * configuration) is deleted with its twin, as on 8 Nov 2026. Any other is <b>detached</b>: nothing of its history is
 * deleted. Its sessions are revoked and the token file deleted, the broker app link is cleared (the app itself, with its
 * stored keys, is deleted when no other account uses it and it was set up on the Brokers page), its client id moves to
 * {@code removed_client_id} so another account (in any workspace) may register that client, it trades nothing again
 * (DISABLED, PAPER, not LIVE-eligible, subscriptions off), it leaves today's broker choice (the day goes Off when it was
 * the day's broker) and the workspace's default, and its name gets a {@code (removed #id)} suffix. Its trades, P&amp;L,
 * ledger and audit stay readable on the Accounts page for the workspace's people (V73).
 */
@RestController
class AccountRemoval {

    private static final Logger log = LoggerFactory.getLogger(AccountRemoval.class);

    /** Configuration that goes with an account deleted outright (no history); every other reference is history. */
    private static final List<String> CONFIGURATION = List.of("acct.strategy_subscription", "acct.capital_movement",
            "exec.account_lease", "acct.broker_egress");

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KillSwitches audit;
    private final TradingDay tradingDay;
    private final BrokerSecrets secrets;
    private final TelegramNotifier telegram;

    AccountRemoval(Access access, DataSource dataSource, TransactionTemplate tx, SessionActivation sessions,
                   TelegramNotifier telegram) {
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = tx;
        this.audit = new KillSwitches(dataSource);
        this.tradingDay = new TradingDay(dataSource);
        this.secrets = sessions.secrets;
        this.telegram = telegram;
    }

    /** What the page shows before the click: {@code removable}, {@code how} (DELETE or DETACH) and {@code reason}. */
    @GetMapping("/api/execution/accounts/{id}/remove-check")
    Map<String, Object> check(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id) {
        Access.User user = access.user(subject);
        BrokerAccount a = visible(user, id);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        String reason = !mayRemove(user, a) ? who(user, a) : refusal(jdbc, tradingDay, a);
        if (reason == null) {
            reason = fixed(a);
        }
        out.put("removable", reason == null);
        out.put("how", hasHistory(ids(a)) ? "DETACH" : "DELETE");
        out.put("reason", reason);
        return out;
    }

    @PostMapping("/api/execution/accounts/{id}/remove")
    Map<String, Object> remove(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id) {
        Access.User user = access.user(subject);
        BrokerAccount a = visible(user, id);
        Access.require(mayRemove(user, a), who(user, a));
        String fixed = fixed(a);
        require(fixed == null, fixed);
        List<Long> ids = ids(a);
        List<String> deleteRefs = new ArrayList<>();
        Map<String, Object> detail = new LinkedHashMap<>();
        boolean byAdmin = user.byAdmin(a.tenantId());
        if (byAdmin) {
            detail.put("byAdmin", true);
        }
        String how = tx.execute(t -> {
            // the workspace first (a day's switch takes it first too), then the rows (in removeLocked)
            tradingDay.lock(a.tenantId());
            String done = removeLocked(user, a, detail, deleteRefs);
            // review 7 Dec 2026: in the same transaction, so a removal is never left without its audit row
            audit.audit(a.tenantId(), "DELETED".equals(done) ? null : id, user.subject(), "ACCOUNT_REMOVED", detail);
            return done;
        });
        afterCommit(ids, deleteRefs);
        if (byAdmin) {
            telegram.sendToMembers(a.tenantId(), a.displayName() + " was removed from your brokers by " + user.subject()
                    + (how.equals("DETACHED") ? "; its trades and P&L stay on the Accounts page." : "."));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("removed", true);
        out.put("how", how);
        return out;
    }

    /**
     * Removes {@code a} with its twin inside the caller's transaction, the workspace's row already locked (by {@link
     * #remove} or a workspace's delete, {@link WorkspaceRemoval}): refused (409) while exposed or LIVE today; DELETED when
     * it has no history, else DETACHED. {@code detail} gets what the audit says; {@code deleteRefs} the stored app keys
     * to delete after the commit ({@link #afterCommit}).
     */
    String removeLocked(Access.User user, BrokerAccount stale, Map<String, Object> detail, List<String> deleteRefs) {
        long id = stale.id();
        List<Long> ids = ids(stale);
        Long twin = ids.size() > 1 ? ids.get(1) : null;
        String in = String.join(", ", java.util.Collections.nCopies(ids.size(), "?"));
        Object[] args = ids.toArray();
        // the rows locked: a login, a fill or a link racing this waits on them (their foreign key checks)
        jdbc.queryForList("select id from acct.broker_account where id in (" + in + ") order by id for update", Long.class,
                args);
        // review 7 Dec 2026: the account as it is now, under the lock: the one read before the click may be stale (switched
        // LIVE since, or removed by a second click or another tab: a second detach would write "(removed #id)" twice and
        // overwrite the saved client id with null)
        BrokerAccount a = accounts.byId(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "no such account"));
        if (removed(jdbc, id)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, a.displayName() + " is removed already");
        }
        String refused = refusal(jdbc, tradingDay, a);
        if (refused != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, refused);
        }
        detail.put("account", id);
        detail.put("name", a.displayName());
        detail.put("broker", a.brokerType().name());
        detail.put("paperTwin", twin);
        // the workspace's default broker moves to another of its broker accounts (none: unset)
        jdbc.update("update acct.tenant t set default_broker_account_id = (select min(x.id) from acct.broker_account x "
                + "where x.tenant_id = t.id and x.broker_type <> 'PAPER' and x.paper_of_account_id is null "
                + "and x.removed_at is null and x.id not in (" + in + ")) where t.id = ? and t.default_broker_account_id in ("
                + in + ")", concat(args, a.tenantId(), args));
        String how;
        if (!hasHistory(ids)) {
            deleteOutright(a, twin, in, args);
            how = "DELETED";
        } else {
            detach(user, a, ids, in, args, detail, deleteRefs);
            how = "DETACHED";
        }
        detail.put("how", how);
        return how;
    }

    private void detach(Access.User user, BrokerAccount a, List<Long> ids, String in, Object[] args,
                        Map<String, Object> detail, List<String> deleteRefs) {
        Map<String, Object> row = jdbc.queryForMap("select external_broker_user_id, credential_profile_id from "
                + "acct.broker_account where id = ?", a.id());
        detail.put("clientId", row.get("external_broker_user_id"));
        int revoked = jdbc.update("update acct.broker_session set status = 'REVOKED' where broker_account_id in (" + in
                + ") and status = 'ACTIVE'", args);
        detail.put("sessionsRevoked", revoked);
        // today's broker choice: the day goes Off (PAPER, no broker) when it was this account
        Long todays = tradingDay.stateNow(a.tenantId()).brokerAccountId();
        if (todays != null && ids.contains(todays)) {                 // List.of(...).contains(null) throws
            tradingDay.append(a.tenantId(), null, TradingDay.Mode.PAPER, "BROKER_REMOVED", user.id());
            detail.put("todaysBroker", "Off");
        }
        jdbc.update("update acct.strategy_subscription set enabled = false where broker_account_id in (" + in + ")", args);
        jdbc.update("update acct.broker_account set removed_at = now(), removed_by = ?, removed_name = display_name, "
                + "removed_client_id = external_broker_user_id, display_name = display_name || ' (removed #' || id || ')', "
                + "external_broker_user_id = null, credential_profile_id = null, enabled = false, "
                + "live_trading_enabled = false, trade_mode = 'PAPER', account_role = 'DISABLED', "
                + "connection_status = 'DISCONNECTED', updated_at = now() where id in (" + in + ")",
                concat(new Object[0], user.subject(), args));
        Object profile = row.get("credential_profile_id");
        if (profile != null) {
            long app = ((Number) profile).longValue();
            detail.put("brokerApp", app);
            String deleted = deleteAppIfUnused(app, deleteRefs);
            if (deleted != null) {
                detail.put("brokerAppDeleted", deleted);
            }
        }
    }

    /**
     * Deletes broker app {@code app} when no account uses it and its keys are in the Brokers page's store (an env:/file:
     * app is the server's, kept); its key references go to {@code deleteRefs}. Returns its name when deleted.
     */
    String deleteAppIfUnused(long app, List<String> deleteRefs) {
        Map<String, Object> p = jdbc.queryForList("select name, api_key_ref, api_secret_ref from "
                + "acct.broker_credential_profile where id = ? for update", app).stream().findFirst().orElse(null);
        Integer users = jdbc.queryForObject("select count(*) from acct.broker_account where credential_profile_id = ?",
                Integer.class, app);
        if (p == null || users != null && users > 0 || !String.valueOf(p.get("api_key_ref")).startsWith("store:")) {
            return null;
        }
        jdbc.update("delete from acct.broker_credential_profile where id = ?", app);
        deleteRefs.add((String) p.get("api_key_ref"));
        deleteRefs.add((String) p.get("api_secret_ref"));
        return (String) p.get("name");
    }

    /** After the commit: the accounts' token files (their sessions are REVOKED, read by nothing) and the apps' keys. */
    void afterCommit(List<Long> accountIds, List<String> deleteRefs) {
        for (long x : accountIds) {
            try {
                secrets.deleteToken(x);
            } catch (RuntimeException e) {
                log.warn("account {} removed but its token file was not deleted: {}", x, e.getMessage());
            }
        }
        for (String ref : deleteRefs.stream().distinct().toList()) {
            try {
                secrets.delete(ref);
            } catch (RuntimeException e) {
                log.warn("a removed account's app value {} was not deleted: {}", ref, e.getMessage());
            }
        }
    }

    // ------------------------------------------------------------------------------------------------- the rules

    /**
     * Why the account cannot be removed now (null: it can): exposure on it or its twin, or LIVE today. Also read by the
     * Brokers page (through {@link WorkspaceController}) to say it before the click.
     */
    static String refusal(JdbcTemplate jdbc, TradingDay tradingDay, BrokerAccount a) {
        Long twin = a.paperOf() == null ? tradingDay.paperTwin(a.id()) : null;
        Long[] ids = twin == null ? new Long[] {a.id()} : new Long[] {a.id(), twin};
        List<String> why = new ArrayList<>();
        Integer open = jdbc.queryForObject("select count(*) from exec.position where broker_account_id = any(?) and status "
                + "<> 'CLOSED'", Integer.class, (Object) ids);
        if (open != null && open > 0) {
            why.add(open + " open position" + (open == 1 ? "" : "s"));
        }
        Integer working = jdbc.queryForObject("select count(*) from exec.order_execution where broker_account_id = any(?) "
                + "and status in " + TradingDay.WORKING_ORDER_STATES, Integer.class, (Object) ids);
        Integer entries = jdbc.queryForObject("select count(*) from exec.trade_intent where broker_account_id = any(?) and "
                + "action = 'ENTER' and state in ('CREATED', 'VALIDATED', 'EXECUTING', 'RECONCILIATION_REQUIRED')",
                Integer.class, (Object) ids);
        Integer armed = jdbc.queryForObject("select count(*) from exec.chart_order where broker_account_id = any(?) and "
                + "status in ('ARMED', 'TRIGGERED', 'OPEN', 'EXITING')", Integer.class, (Object) ids);
        int pending = (working == null ? 0 : working) + (entries == null ? 0 : entries) + (armed == null ? 0 : armed);
        if (pending > 0) {
            why.add(pending + " pending order" + (pending == 1 ? "" : "s"));
        }
        TradingDay.State day = tradingDay.stateNow(a.tenantId());
        boolean daily = tradingDay.dailySwitch(a.tenantId());
        if (daily ? day.mode() == TradingDay.Mode.LIVE && Long.valueOf(a.id()).equals(day.brokerAccountId())
                : a.tradeMode() == TradeMode.LIVE) {
            why.add(daily ? "LIVE today (switch the day to PAPER first)"
                    : "it trades LIVE (set it to PAPER on the Accounts page first)");
        }
        return why.isEmpty() ? null : a.displayName() + " cannot be removed now: " + String.join(", ", why)
                + (open != null && open > 0 || pending > 0 ? ". Exit or cancel first." : ".");
    }

    /** What no wait fixes: a twin, a server account, a signal source, a static IP not yet retired; null when none. */
    String fixed(BrokerAccount a) {
        if (a.paperOf() != null) {
            return a.displayName() + " is a paper twin: remove its broker account, the twin goes with it";
        }
        Map<String, Object> r = jdbc.queryForMap("select legacy_account_label, removed_at from acct.broker_account where id = ?",
                a.id());
        if (r.get("removed_at") != null) {
            return a.displayName() + " is removed already";
        }
        if (r.get("legacy_account_label") != null) {
            return a.displayName() + " is set up on the server (" + r.get("legacy_account_label") + "): it is not removed here";
        }
        Integer source = jdbc.queryForObject("select count(*) from acct.copy_group where signal_source_account_id = ?",
                Integer.class, a.id());
        if (source != null && source > 0) {
            return a.displayName() + " is a copy group's signal source: it is not removed here";
        }
        // 18 Nov 2026: a static IP is real GCP infrastructure (and may be registered at the broker): retire it first
        Integer egress = jdbc.queryForObject("select count(*) from acct.broker_egress where broker_account_id = ? and state "
                + "<> 'RETIRED'", Integer.class, a.id());
        if (egress != null && egress > 0) {
            return a.displayName() + " has a static IP: it has to be retired first (bin/egress retire, "
                    + "docs/runbooks/static-ip.md)";
        }
        return null;
    }

    /**
     * The workspace's OWNER or ADMIN (SUPPORT with the member's grant), the TRADER whose account it is, the platform
     * admin; never from a day-link session.
     */
    static boolean mayRemove(Access.User user, BrokerAccount a) {
        if (user.viaLink()) {
            return false;
        }
        return user.manages(a.tenantId()) || user.mayAct(a.tenantId()) && a.appUserId() == user.id()
                || user.admin() && user.sees(a.tenantId());
    }

    private static String who(Access.User user, BrokerAccount a) {
        return user.viaLink() ? "a broker account is not removed from a Telegram link session: sign in fully"
                : "only the account's own trader, the workspace's OWNER or the platform admin may remove " + a.displayName();
    }

    /** True when anything but its configuration refers to the account or its twin (every foreign key, read from the catalog). */
    boolean hasHistory(List<Long> ids) {
        Long[] arr = ids.toArray(new Long[0]);
        for (Map<String, Object> fk : jdbc.queryForList("select c.conrelid::regclass::text tbl, a.attname col "
                + "from pg_constraint c join pg_attribute a on a.attrelid = c.conrelid and a.attnum = any(c.conkey) "
                + "where c.contype = 'f' and c.confrelid = 'acct.broker_account'::regclass")) {
            String table = (String) fk.get("tbl");
            String col = (String) fk.get("col");
            if (CONFIGURATION.contains(table) || table.equals("exec.audit_log")
                    || table.equals("acct.tenant") && col.equals("default_broker_account_id")
                    || table.equals("acct.broker_account") && col.equals("paper_of_account_id")) {
                continue;
            }
            Boolean any = jdbc.queryForObject("select exists (select 1 from " + table + " where \"" + col + "\" = any(?))",
                    Boolean.class, (Object) arr);
            if (Boolean.TRUE.equals(any)) {
                return true;
            }
        }
        return false;
    }

    /** No history: deleted with its twin; its configuration goes; audit rows stay, marked with its id and name (8 Nov). */
    private void deleteOutright(BrokerAccount a, Long twin, String in, Object[] args) {
        for (String table : CONFIGURATION) {                      // only a RETIRED egress row can be left (checked above)
            jdbc.update("delete from " + table + " where broker_account_id in (" + in + ")", args);
        }
        jdbc.update("update exec.audit_log set detail = detail || jsonb_build_object('removedAccountId', broker_account_id, "
                + "'removedAccountName', ?::text), tenant_id = coalesce(tenant_id, ?), broker_account_id = null "
                + "where broker_account_id in (" + in + ")", concat(new Object[] {a.displayName()}, a.tenantId(), args));
        if (twin != null) {
            jdbc.update("delete from acct.broker_account where id = ?", twin);
        }
        jdbc.update("delete from acct.broker_account where id = ?", a.id());
    }

    /** Whether the account was removed (V73): no login, broker app or client id is set on it again. */
    static boolean removed(JdbcTemplate jdbc, long accountId) {
        return Boolean.TRUE.equals(jdbc.queryForList("select removed_at is not null from acct.broker_account where id = ?",
                Boolean.class, accountId).stream().findFirst().orElse(false));
    }

    List<Long> ids(BrokerAccount a) {
        Long twin = a.paperOf() == null ? tradingDay.paperTwin(a.id()) : null;
        return twin == null ? List.of(a.id()) : List.of(a.id(), twin);
    }

    private BrokerAccount visible(Access.User user, long id) {
        return accounts.byId(id).filter(a -> user.sees(a.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
    }

    /** {@code head..., middle, tail...} as one argument array. */
    private static Object[] concat(Object[] head, Object middle, Object[] tail) {
        Object[] all = new Object[head.length + 1 + tail.length];
        System.arraycopy(head, 0, all, 0, head.length);
        all[head.length] = middle;
        System.arraycopy(tail, 0, all, head.length + 1, tail.length);
        return all;
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
        }
    }
}
