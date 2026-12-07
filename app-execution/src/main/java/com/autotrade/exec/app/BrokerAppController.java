package com.autotrade.exec.app;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.autotrade.account.AccountStore;
import com.autotrade.account.BrokerAccount;
import com.autotrade.account.BrokerType;
import com.autotrade.execution.KillSwitches;

/**
 * A member's broker apps on the Brokers page (trader workspaces, 7 Nov 2026, plan 2.4): what used to be a CLI command and a
 * secret file on the VM, done by the member in their own workspace.
 * <ul>
 *   <li>{@code GET /api/execution/workspaces/{tenant}/broker-apps}: the workspace's apps (never a secret: when the keys
 *       were set and by whom, the key's last 4 characters, the last check) and, per broker, what to register at the
 *       broker (the redirect URL, the static IP);</li>
 *   <li>{@code POST .../broker-apps} {@code {"broker": "UPSTOX", "name": ...}}: a new app;</li>
 *   <li>{@code POST /api/execution/broker-apps/{id}/keys} {@code {"apiKey", "apiSecret", "mobileNumber"}}: the keys,
 *       write-only (to the secret store, {@code store:}); Kotak Neo needs its consumer key and the registered mobile
 *       number, no secret;</li>
 *   <li>{@code POST /api/execution/broker-apps/{id}/status} {@code {"active": false}}: disable (or enable) an app;</li>
 *   <li>{@code POST /api/execution/broker-apps/{id}/name} {@code {"name": ...}}: rename an app (a label only);</li>
 *   <li>{@code POST /api/execution/broker-apps/{id}/delete}: delete an app no account uses, with its stored keys;</li>
 *   <li>{@code POST /api/execution/accounts/{id}/broker-app} {@code {"profileId": n}}: which app an account logs in with
 *       (not while it has an ACTIVE session).</li>
 * </ul>
 * OWNER (or SUPPORT with the member's grant) only; every change audited without a value.
 */
@RestController
class BrokerAppController {

    private static final Logger log = LoggerFactory.getLogger(BrokerAppController.class);

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 _-]{1,39}");
    /** A key or secret as typed: printable, no spaces, 6-4096 characters (Groww's are long JWT-like strings). */
    private static final Pattern VALUE = Pattern.compile("[\\x21-\\x7E]{6,4096}");
    private static final Pattern MOBILE = Pattern.compile("\\+91[6-9][0-9]{9}");
    private static final List<BrokerType> BROKERS = List.of(BrokerType.ZERODHA, BrokerType.UPSTOX, BrokerType.KOTAK_NEO,
            BrokerType.GROWW);

    private final Access access;
    private final AccountStore accounts;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final KillSwitches audit;
    private final BrokerSecrets secrets;
    private final KiteLoginProperties kite;
    private final BrokerLoginProperties brokers;
    private final UpstoxDenyList upstoxDenied;
    /** Which brokers an app's accounts can trade LIVE (16 Nov 2026, A2: from configuration and the adapters). */
    private final com.autotrade.execution.LiveBrokers liveBrokers;

    /** Tests: no Upstox key or user denied. */
    BrokerAppController(Access access, DataSource dataSource, TransactionTemplate tx, KiteLoginProperties kite,
                        BrokerLoginProperties brokers, com.autotrade.execution.LiveBrokers liveBrokers) {
        this(access, dataSource, tx, kite, brokers, UpstoxDenyList.NONE, liveBrokers);
    }

    @org.springframework.beans.factory.annotation.Autowired      // two constructors: Spring must be told which
    BrokerAppController(Access access, DataSource dataSource, TransactionTemplate tx, KiteLoginProperties kite,
                        BrokerLoginProperties brokers, UpstoxDenyList upstoxDenied,
                        com.autotrade.execution.LiveBrokers liveBrokers) {
        this.liveBrokers = liveBrokers;
        this.upstoxDenied = upstoxDenied == null ? UpstoxDenyList.NONE : upstoxDenied;
        this.access = access;
        this.accounts = new AccountStore(dataSource);
        this.jdbc = new JdbcTemplate(dataSource);
        this.tx = tx;
        this.audit = new KillSwitches(dataSource);
        this.secrets = new BrokerSecrets(Path.of(kite.secretsDir()), Path.of(kite.sessionsDir()), Path.of(brokers.storeDir()));
        this.kite = kite;
        this.brokers = brokers;
    }

    @GetMapping("/api/execution/workspaces/{tenant}/broker-apps")
    Map<String, Object> apps(@RequestHeader(value = Access.HEADER, required = false) String subject,
                             @PathVariable long tenant) {
        Access.User user = access.user(subject);
        seen(user, tenant);
        List<Map<String, Object>> apps = new ArrayList<>();
        for (Map<String, Object> p : jdbc.queryForList("select p.id, p.name, p.broker_type broker, p.status, p.redirect_uri, "
                + "array_to_string(p.registered_ips, ',') ips, p.settings::text settings, p.key_hint, "
                + Iso.of("p.secret_set_at") + " secret_set_at, u.external_subject secret_set_by, " + Iso.of("p.verified_at")
                + " verified_at, "
                + "p.last_check_error, p.api_key_ref, (select coalesce(array_agg(a.display_name order by a.id), '{}') "
                + "from acct.broker_account a where a.credential_profile_id = p.id) accounts "
                + "from acct.broker_credential_profile p left join acct.app_user u on u.id = p.secret_set_by "
                + "where p.tenant_id = ? order by p.id", tenant)) {
            Map<String, Object> a = new LinkedHashMap<>(p);
            String ref = (String) a.remove("api_key_ref");
            // a key held elsewhere (the owner's env: / file: setup) is "set" too; a store: key only once typed
            a.put("keysSet", ref != null && (!ref.startsWith("store:") || secrets.stored(ref)));
            // an env:/file: app is the owner's server setup (autotrade kite-profile): not changed from this page
            a.put("managedHere", ref != null && ref.startsWith("store:"));
            a.put("accounts", p.get("accounts") instanceof java.sql.Array arr ? arrayOf(arr) : List.of());
            Map<String, Object> settings = new LinkedHashMap<>();
            BrokerHttp.JSON.readTree((String) p.get("settings")).properties().forEach(e -> settings.put(e.getKey(),
                    mask(e.getKey(), e.getValue().asString(""))));
            a.put("settings", settings);
            apps.add(a);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("apps", apps);
        Map<String, Object> register = new LinkedHashMap<>();
        for (BrokerType b : BROKERS) {
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("redirectUrl", redirect(b));
            r.put("staticIps", ips());
            r.put("liveCapable", liveBrokers.live(b));
            register.put(b.name(), r);
        }
        out.put("register", register);
        out.put("canManage", user.manages(tenant));
        return out;
    }

    record NewApp(String broker, String name) {
    }

    @PostMapping("/api/execution/workspaces/{tenant}/broker-apps")
    Map<String, Object> create(@RequestHeader(value = Access.HEADER, required = false) String subject,
                               @PathVariable long tenant, @RequestBody NewApp body) {
        Access.User user = access.user(subject);
        seen(user, tenant);
        manage(user, tenant);
        require(!WorkspaceRemoval.deleted(jdbc, tenant), "this workspace is deleted");          // V73 (7 Dec 2026)
        BrokerType broker;
        try {
            broker = BrokerType.valueOf(String.valueOf(body.broker()).trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw bad("broker: ZERODHA, UPSTOX, KOTAK_NEO or GROWW");
        }
        require(BROKERS.contains(broker), "broker: ZERODHA, UPSTOX, KOTAK_NEO or GROWW");
        String name = body.name() == null ? "" : body.name().trim();
        require(NAME.matcher(name).matches(), "name: 2-40 letters, digits, space, _ or -");
        Integer taken = jdbc.queryForObject("select count(*) from acct.broker_credential_profile where tenant_id = ? and name = ?",
                Integer.class, tenant, name);
        require(taken != null && taken == 0, "a broker app named " + name + " already exists");
        long owner = jdbc.queryForList("select app_user_id from acct.tenant_membership where tenant_id = ? and role = 'OWNER' "
                + "order by app_user_id limit 1", Long.class, tenant).stream().findFirst().orElse(user.id());
        long id = tx.execute(t -> {
            long next = jdbc.queryForObject("select nextval(pg_get_serial_sequence('acct.broker_credential_profile', 'id'))",
                    Long.class);
            String key = BrokerSecrets.storeRef(tenant, next, "key");
            // Kotak Neo has no app secret: its consumer key is the only one (the reference is kept for the column)
            String secret = broker == BrokerType.KOTAK_NEO ? key : BrokerSecrets.storeRef(tenant, next, "secret");
            jdbc.update("insert into acct.broker_credential_profile (id, tenant_id, broker_type, owner_app_user_id, scope, "
                    + "name, api_key_ref, api_secret_ref, redirect_uri, registered_ips) values (?, ?, ?, ?, 'USER_PRIVATE', "
                    + "?, ?, ?, ?, ?)", next, tenant, broker.name(), owner, name, key, secret, redirect(broker),
                    ips().toArray(new String[0]));
            return next;
        });
        audit.audit(tenant, null, user.subject(), "BROKER_APP_CREATED", Map.of("app", id, "broker", broker.name(),
                "name", name));
        return Map.of("id", id, "name", name, "broker", broker.name());
    }

    record Keys(String apiKey, String apiSecret, String mobileNumber) {
    }

    @PostMapping("/api/execution/broker-apps/{id}/keys")
    Map<String, Object> keys(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                             @RequestBody Keys body) {
        Access.User user = access.user(subject);
        Map<String, Object> p = profile(user, id);
        long tenant = ((Number) p.get("tenant_id")).longValue();
        manage(user, tenant);
        BrokerType broker = BrokerType.valueOf((String) p.get("broker_type"));
        String keyRef = (String) p.get("api_key_ref"), secretRef = (String) p.get("api_secret_ref");
        notInUseLive(id, "its keys cannot change");
        notLoggedIn(id, "its session belongs to the current key");
        require(keyRef.startsWith("store:"), "this app's keys are kept on the server (" + keyRef.replaceAll(":.*", ":")
                + "...): they are changed there, not here");
        Checked c = checked(broker, body);
        notDenied(broker, c.key());
        String key = c.key(), secret = c.secret(), mobile = c.mobile();
        secrets.write(keyRef, key);
        if (broker != BrokerType.KOTAK_NEO) {
            secrets.write(secretRef, secret);
        }
        String hint = "..." + key.substring(key.length() - 4);
        String settings = mobile == null ? null : BrokerHttp.JSON.writeValueAsString(Map.of("mobileNumber", mobile));
        jdbc.update("update acct.broker_credential_profile set secret_set_at = now(), secret_set_by = ?, key_hint = ?, "
                + "verified_at = null, last_check_error = null, settings = coalesce(?::jsonb, settings), updated_at = now() "
                + "where id = ?", user.id(), hint, settings, id);
        audit.audit(tenant, null, user.subject(), "BROKER_APP_KEYS_SET", Map.of("app", id, "keyHint", hint));
        return Map.of("id", id, "keyHint", hint, "verified", false);
    }

    /**
     * zt-tiger-v2's Upstox app is never a member's app (review 8 Nov 2026: a login of it would end zt's token): its key,
     * from {@code autotrade.brokers.upstox.denied-api-keys}, is refused here.
     */
    private void notDenied(BrokerType broker, String key) {
        require(broker != BrokerType.UPSTOX || !upstoxDenied.deniedKey(key), "this Upstox app key belongs to the market "
                + "data service (zt-tiger-v2) and cannot be used for an account: create your own Upstox app");
    }

    /** Keys as typed, checked for the broker: Kotak Neo has a consumer key and a mobile number, the others a key and secret. */
    private record Checked(String key, String secret, String mobile) {
    }

    private static Checked checked(BrokerType broker, Keys body) {
        String key = body.apiKey() == null ? "" : body.apiKey().strip();
        require(VALUE.matcher(key).matches(), broker == BrokerType.KOTAK_NEO
                ? "consumer key: the token from the NEO app (Trade API card), 6-4096 characters without spaces"
                : "API key: 6-4096 characters without spaces");
        String secret = body.apiSecret() == null ? "" : body.apiSecret().strip();
        String mobile = null;
        if (broker == BrokerType.KOTAK_NEO) {
            mobile = body.mobileNumber() == null ? "" : body.mobileNumber().replaceAll("[\\s-]", "");
            if (mobile.matches("[6-9][0-9]{9}")) {
                mobile = "+91" + mobile;
            }
            require(MOBILE.matcher(mobile).matches(), "mobile number: the 10-digit number registered with Kotak");
        } else {
            require(VALUE.matcher(secret).matches(), "API secret: 6-4096 characters without spaces");
            require(!secret.equals(key), "the API secret cannot be the API key");
        }
        return new Checked(key, secret, mobile);
    }

    /**
     * The broker app set up from the account's own row (user, 8 Nov 2026: the app had to be created at the bottom of the
     * page, its keys set there, then linked back up here, and was not found): the keys as typed are checked first; an
     * account without an app gets one named after it, linked, then the keys are stored (a retry after a failed store
     * finds the linked app); an account with an app gets that app's keys replaced.
     */
    @PostMapping("/api/execution/accounts/{id}/broker-app/setup")
    Map<String, Object> setup(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                              @RequestBody Keys body) {
        Access.User user = access.user(subject);
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
        manage(user, a.tenantId());
        require(BROKERS.contains(a.brokerType()), a.displayName() + " is a paper account: it has no broker app");
        require(!AccountRemoval.removed(jdbc, id), a.displayName() + " was removed: add the broker again");   // V73
        notDenied(a.brokerType(), checked(a.brokerType(), body).key());  // nothing is created for keys that would fail
        Long linked = jdbc.queryForObject("select credential_profile_id from acct.broker_account where id = ?", Long.class, id);
        long app;
        if (linked != null) {
            app = linked;
        } else {
            String base = (a.displayName().length() > 36 ? a.displayName().substring(0, 36).strip() : a.displayName()) + " app";
            String name = base;
            for (int n = 2; jdbc.queryForObject("select count(*) from acct.broker_credential_profile where tenant_id = ? "
                    + "and name = ?", Integer.class, a.tenantId(), name) > 0; n++) {
                name = base.substring(0, Math.min(base.length(), 37)).strip() + " " + n;
            }
            app = ((Number) create(subject, a.tenantId(), new NewApp(a.brokerType().name(), name)).get("id")).longValue();
            link(subject, id, new Link(app));
        }
        Map<String, Object> stored = keys(subject, app, body);
        String name = jdbc.queryForObject("select name from acct.broker_credential_profile where id = ?", String.class, app);
        return Map.of("account", a.displayName(), "app", app, "name", name, "keyHint", stored.get("keyHint"),
                "created", linked == null);
    }

    record Status(Boolean active) {
    }

    @PostMapping("/api/execution/broker-apps/{id}/status")
    Map<String, Object> status(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                               @RequestBody Status body) {
        Access.User user = access.user(subject);
        Map<String, Object> p = profile(user, id);
        long tenant = ((Number) p.get("tenant_id")).longValue();
        manage(user, tenant);
        require(body.active() != null, "active: true or false");
        if (!body.active()) {
            notInUseLive(id, "it cannot be disabled");
            notLoggedIn(id, "a disabled app's session is not read");
        }
        jdbc.update("update acct.broker_credential_profile set status = ?, updated_at = now() where id = ?",
                body.active() ? "ACTIVE" : "DISABLED", id);
        audit.audit(tenant, null, user.subject(), body.active() ? "BROKER_APP_ENABLED" : "BROKER_APP_DISABLED",
                Map.of("app", id));
        return Map.of("id", id, "status", body.active() ? "ACTIVE" : "DISABLED");
    }

    record Rename(String name) {
    }

    /** A new name for an app: a label only (never sent to the broker), so it may change at any time (user, 7 Nov 2026). */
    @PostMapping("/api/execution/broker-apps/{id}/name")
    Map<String, Object> rename(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                               @RequestBody Rename body) {
        Access.User user = access.user(subject);
        Map<String, Object> p = profile(user, id);
        long tenant = ((Number) p.get("tenant_id")).longValue();
        manage(user, tenant);
        managedHere(p);
        String name = body.name() == null ? "" : body.name().trim();
        require(NAME.matcher(name).matches(), "name: 2-40 letters, digits, space, _ or -");
        String old = (String) p.get("name");
        if (name.equals(old)) {
            return Map.of("id", id, "name", name);
        }
        try {
            jdbc.update("update acct.broker_credential_profile set name = ?, updated_at = now() where id = ?", name, id);
        } catch (DuplicateKeyException e) {
            throw bad("a broker app named " + name + " already exists");
        }
        audit.audit(tenant, null, user.subject(), "BROKER_APP_RENAMED", Map.of("app", id, "from", old, "to", name));
        return Map.of("id", id, "name", name);
    }

    /**
     * Deletes an app entered by mistake (user, 7 Nov 2026): only while no account uses it (link the account to another app
     * first), so no login, session or position can depend on it; its stored keys are removed too.
     */
    @PostMapping("/api/execution/broker-apps/{id}/delete")
    Map<String, Object> delete(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id) {
        Access.User user = access.user(subject);
        Map<String, Object> p = profile(user, id);
        long tenant = ((Number) p.get("tenant_id")).longValue();
        manage(user, tenant);
        managedHere(p);
        String name = (String) p.get("name");
        int deleted = tx.execute(t -> {
            // the app's row locked first: a link racing this delete waits on it (its foreign key check) and then fails
            if (jdbc.queryForList("select id from acct.broker_credential_profile where id = ? for update", Long.class, id)
                    .isEmpty()) {
                return 0;
            }
            List<String> users = jdbc.queryForList("select display_name from acct.broker_account where credential_profile_id = ? "
                    + "order by id", String.class, id);
            if (!users.isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, String.join(", ", users) + " uses " + name
                        + ": link it to another app before deleting this one");
            }
            return jdbc.update("delete from acct.broker_credential_profile where id = ?", id);
        });
        if (deleted != 1) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no broker app " + id);
        }
        audit.audit(tenant, null, user.subject(), "BROKER_APP_DELETED", Map.of("app", id, "broker", p.get("broker_type"),
                "name", name));
        // the row is gone: a key file left behind is unreachable (its reference died with the row), so a failure is logged
        for (String ref : List.of((String) p.get("api_key_ref"), (String) p.get("api_secret_ref"))) {
            try {
                secrets.delete(ref);
            } catch (RuntimeException e) {
                log.warn("broker app {} deleted but its stored value {} was not removed: {}", id, ref, e.getMessage());
            }
        }
        return Map.of("id", id, "deleted", true);
    }

    record Link(Long profileId) {
    }

    @PostMapping("/api/execution/accounts/{id}/broker-app")
    Map<String, Object> link(@RequestHeader(value = Access.HEADER, required = false) String subject, @PathVariable long id,
                             @RequestBody Link body) {
        Access.User user = access.user(subject);
        BrokerAccount a = accounts.byId(id).filter(x -> user.sees(x.tenantId()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such account"));
        manage(user, a.tenantId());
        require(a.brokerType() != BrokerType.PAPER, a.displayName() + " is a paper account: it has no broker app");
        require(!AccountRemoval.removed(jdbc, id), a.displayName() + " was removed: add the broker again");   // V73
        require(body.profileId() != null, "profileId is required");
        Map<String, Object> p = profile(user, body.profileId());
        require(((Number) p.get("tenant_id")).longValue() == a.tenantId(), "that app belongs to another workspace");
        require(a.brokerType().name().equals(p.get("broker_type")), "that is a " + p.get("broker_type") + " app, not "
                + a.brokerType());
        require("ACTIVE".equals(p.get("status")), "that app is disabled");
        Integer sessions = jdbc.queryForObject("select count(*) from acct.broker_session where broker_account_id = ? "
                + "and status = 'ACTIVE' and expires_at > now()", Integer.class, id);
        require(sessions == null || sessions == 0, a.displayName() + " is logged in: log out first");
        Integer open = jdbc.queryForObject("select count(*) from exec.position where broker_account_id = ? and status <> "
                + "'CLOSED'", Integer.class, id);
        require(!a.liveTradingEnabled() || open == null || open == 0, a.displayName() + " is LIVE-eligible and holds a "
                + "position: flatten it before changing its broker app");
        Long current = jdbc.queryForObject("select credential_profile_id from acct.broker_account where id = ?", Long.class, id);
        boolean revoke = a.liveTradingEnabled() && !body.profileId().equals(current);
        // another app means the admin's LIVE check no longer holds: PAPER-only again (second review, 7 Nov 2026)
        jdbc.update("update acct.broker_account set credential_profile_id = ?, trade_mode = case when ? then 'PAPER' "
                + "else trade_mode end, live_trading_enabled = live_trading_enabled and not ?, updated_at = now() where id = ?",
                body.profileId(), revoke, revoke, id);
        if (revoke) {
            new com.autotrade.execution.TradingDay(jdbc.getDataSource()).sessionLost(a, user.subject());
            audit.audit(a, user.subject(), "LIVE_ELIGIBLE_OFF", Map.of("reason", "broker app changed"));
        }
        audit.audit(a, user.subject(), "BROKER_APP_LINKED", Map.of("app", body.profileId(), "liveEligibilityRemoved", revoke));
        return Map.of("account", a.displayName(), "app", body.profileId());
    }

    // ------------------------------------------------------------------------------------------------- helpers

    /**
     * Refused while an account using the app holds a live position or has an order working at the broker: its exits and
     * its stop need the app's key and session (code review 7 Nov 2026). Flatten first.
     */
    private void notInUseLive(long profileId, String what) {
        List<String> busy = jdbc.queryForList("select a.display_name from acct.broker_account a where a.credential_profile_id = ? "
                + "and (exists (select 1 from exec.position p where p.broker_account_id = a.id and p.status <> 'CLOSED') "
                + "or exists (select 1 from exec.order_execution e where e.broker_account_id = a.id and e.status in "
                + "('CREATED', 'SUBMITTED', 'ACKNOWLEDGED', 'OPEN', 'PARTIALLY_FILLED', 'CANCEL_PENDING', 'UNKNOWN', "
                + "'RECONCILIATION_REQUIRED')))", String.class, profileId);
        if (!busy.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, String.join(", ", busy) + " holds a position or a "
                    + "working order through this app: " + what + " until it is flat");
        }
    }

    /**
     * Refused while an account using the app is logged in (review 7 Nov 2026): its session was issued for the current key
     * and is read only through an ACTIVE app, so changing either would silently lose it (an alert, a LIVE day to PAPER).
     */
    private void notLoggedIn(long profileId, String why) {
        List<String> logged = jdbc.queryForList("select a.display_name from acct.broker_account a where a.credential_profile_id = ? "
                + "and exists (select 1 from acct.broker_session s where s.broker_account_id = a.id and s.status = 'ACTIVE' "
                + "and s.expires_at > now()) order by a.id", String.class, profileId);
        if (!logged.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, String.join(", ", logged) + " is logged in with this app ("
                    + why + "): log out there first");
        }
    }

    /** Only apps created on this page (keys in the store) are renamed or deleted here; env:/file: apps are the server's. */
    private static void managedHere(Map<String, Object> p) {
        require(String.valueOf(p.get("api_key_ref")).startsWith("store:"), "this app is set up on the server (autotrade "
                + "kite-profile): it is renamed or removed there, not here");
    }

    /** The broker's redirect URL to register on the app (Kite, Upstox); null for brokers without a redirect. */
    private String redirect(BrokerType broker) {
        if (kite.publicBaseUrl() == null) {
            return null;
        }
        return switch (broker) {
            case ZERODHA -> kite.publicBaseUrl() + "/api/execution/kite/callback";
            case UPSTOX -> kite.publicBaseUrl() + "/api/execution/upstox/callback";
            default -> null;
        };
    }

    private List<String> ips() {
        return brokers.egressIps().isEmpty() ? List.of() : Arrays.stream(brokers.egressIps().split(","))
                .map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private Map<String, Object> profile(Access.User user, long id) {
        return jdbc.queryForList("select id, tenant_id, broker_type, name, api_key_ref, api_secret_ref, status from "
                + "acct.broker_credential_profile where id = ?", id).stream()
                .filter(p -> user.sees(((Number) p.get("tenant_id")).longValue())).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no broker app " + id));
    }

    private static List<String> arrayOf(java.sql.Array a) {
        try {
            return List.of((String[]) a.getArray());
        } catch (java.sql.SQLException e) {
            return List.of();
        }
    }

    /** Settings are not secrets, but a mobile number is shown masked. */
    private static String mask(String key, String value) {
        return key.equals("mobileNumber") && value.length() > 4 ? "******" + value.substring(value.length() - 4) : value;
    }

    private static void seen(Access.User user, long tenant) {
        if (!user.sees(tenant)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no workspace " + tenant);
        }
    }

    private static void manage(Access.User user, long tenant) {
        Access.require(user.manages(tenant), user.support(tenant) ? "SUPPORT needs the member's grant for broker apps"
                : "only the workspace's OWNER manages its broker apps");
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw bad(message);
        }
    }
}
