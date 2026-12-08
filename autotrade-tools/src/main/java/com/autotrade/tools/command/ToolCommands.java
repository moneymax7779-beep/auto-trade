package com.autotrade.tools.command;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import javax.sql.DataSource;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;

import com.autotrade.core.event.OptionTick;
import com.autotrade.core.event.SessionEventSource;
import com.autotrade.core.time.MarketTime;
import com.autotrade.instruments.Instrument;
import com.autotrade.instruments.InstrumentMaster;
import com.autotrade.instruments.InstrumentStore;
import com.autotrade.instruments.UpstoxInstrumentFile;
import com.autotrade.features.snapshot.SnapshotFlattener;
import com.autotrade.md.store.LoadManifest;
import com.autotrade.md.store.LoadManifests;
import com.autotrade.md.store.MdTable;
import com.autotrade.md.store.SequenceDigest;
import com.autotrade.core.history.CombinedSessionHistory;
import com.autotrade.md.store.OwnSessionHistory;
import com.autotrade.md.store.ReferenceStore;
import com.autotrade.core.history.ReferenceData;
import com.autotrade.upstox.UpstoxFeed;
import com.autotrade.upstox.UpstoxFeeds;
import com.autotrade.upstox.UpstoxUniverse;
import com.autotrade.upstox.ZtTigerTokenSource;
import com.autotrade.upstox.UpstoxCandles;
import com.autotrade.md.store.StoredSessionSource;
import com.autotrade.md.store.TableChecks;
import com.autotrade.tools.MarketHoursGuard;
import com.autotrade.tools.ToolProperties;
import com.autotrade.upstox.UpstoxCredentials;
import com.autotrade.upstox.UpstoxLogin;
import com.autotrade.upstox.UpstoxToken;
import com.autotrade.upstox.UpstoxTokenStore;
import com.autotrade.core.build.CodeVersion;
import com.autotrade.tools.SourceDatabase;
import com.autotrade.tools.ToolArgs;
import com.autotrade.tools.clone.CloneResult;
import com.autotrade.tools.clone.Dataset;
import com.autotrade.tools.clone.SessionCloner;
import com.autotrade.md.zt.ZtQueries;
import com.autotrade.research.LifecycleStore;
import com.autotrade.md.zt.ZtSessionHistory;
import com.autotrade.md.zt.ZtSessionSource;
import com.autotrade.md.zt.ZtSourceKeys;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Dispatches CLI commands and sets the process exit code. */
@Component
public class ToolCommands implements ApplicationRunner, ExitCodeGenerator {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String DEFAULT_UNDERLYINGS = "NIFTY,SENSEX";
    static final String FEATURES_FILE = "config/features/features.v5.yaml";
    /** The exchange files by date (v3 to 4 Dec 2026, v4 = CAS 2.0 from 7 Dec), as trading-core's exchange-file. */
    static final String EXCHANGE_FILE = "config/exchange/nse-bse-sessions.v3.yaml,config/exchange/nse-bse-sessions.v4.yaml";

    private final DataSource target;
    private final SourceDatabase source;
    private final SessionCloner cloner;
    private final LoadManifests manifests;
    private final ToolProperties properties;
    private int exitCode;

    public ToolCommands(DataSource target, SourceDatabase source, SessionCloner cloner, ToolProperties properties) {
        this.target = target;
        this.properties = properties;
        this.source = source;
        this.cloner = cloner;
        this.manifests = new LoadManifests(target);
    }

    @Override
    public void run(ApplicationArguments arguments) {
        String[] args = arguments.getSourceArgs();
        try {
            ToolArgs parsed = ToolArgs.parse(args, Set.of("force", "all", "source", "verify-hashes", "save", "held-out",
                    "descriptive"));
            exitCode = switch (parsed.command()) {
                case "sessions" -> sessions(parsed);
                case "clone" -> cloneSessions(parsed);
                case "manifests" -> listManifests(parsed);
                case "verify" -> verify(parsed);
                case "replay" -> replay(parsed);
                case "zt-sessions" -> ztSessions(parsed);
                case "features" -> features(parsed);
                case "simulate" -> simulate(parsed);
                case "instruments" -> instruments(parsed);
                case "lifecycle" -> lifecycle(parsed);
                case "upstox-login" -> upstoxLogin(parsed);
                case "upstox-status" -> upstoxStatus(parsed);
                case "vix-backfill" -> vixBackfill(parsed);
                case "upstox-feed-check" -> upstoxFeedCheck(parsed);
                case "account-register-paper" -> accountRegisterPaper(parsed);
                case "follower-add" -> followerAdd(parsed);
                case "follow" -> follow(parsed);
                case "account-session" -> accountSession(parsed);
                case "kite-profile" -> kiteProfile(parsed);
                case "divergence-report" -> divergenceReport(parsed);
                default -> usage("unknown command: " + parsed.command());
            };
        } catch (IllegalArgumentException e) {
            exitCode = usage(e.getMessage());
        } catch (Exception e) {
            System.err.println("FAILED: " + e.getMessage());
            exitCode = 1;
        } finally {
            source.close();
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private int usage(String problem) {
        System.err.println(problem);
        System.err.println("""
                commands:
                  sessions                                   declared sessions, split and local load state
                  clone   --session D[,D] | --all  [--underlying NIFTY,SENSEX] [--what ticks,candles,cas,oi] [--force]
                  manifests                                  every load manifest
                  verify  --session D [--underlying ...] [--source]   re-digest stored rows (and the source)
                  replay  --session D [--underlying ...] [--from zt|own] [--verify-hashes] [--force]
                                                             stream a session in replay order and check it
                                                             (zt = read zt-tiger-v2 directly, the default)
                  zt-sessions [--force]                      sessions and tick counts available in zt-tiger-v2
                  features --session D [--underlying ...] [--at 10:00,14:52] [--out DIR] [--from zt|own] [--save] [--force]
                                                             feature snapshots per minute to CSV (default .local/features)
                  simulate --session D --underlying U --strike K --type CE|PE --at HH:mm [--stop-pct 15]
                           [--target-pct 30] [--exit-by 15:20] [--lots 1]   one long option trade, base and stressed fills
                  instruments --file NSE.json.gz[,BSE.json.gz] [--date D] [--underlying NIFTY,BANKNIFTY,SENSEX]
                                                             load an Upstox contract-master file into ref.instrument
                  lifecycle [--split TUNING|HELD_OUT | --session D[,D]] [--underlying ...] [--strategy FILE] [--save]
                            [--held-out] [--descriptive] [--from zt|own] [--force]
                                                             replay the early-confirm-runner lifecycle and report
                                                             (no --split/--session: the strategy's evaluation window;
                                                             --descriptive: behaviour check on held-out sessions this
                                                             family already consumed, marked as not evidence)
                  upstox-login                               print the Upstox login link, wait for your browser sign-in,
                                                             save the day's token (.local/upstox/token.json)
                  upstox-status                              check zt-tiger-v2's Upstox token (used first, read-only)
                                                             and auto-trade's own against the profile API
                  upstox-feed-check [--seconds 20]           connect the Upstox feed briefly with the zt-tiger-v2 token
                  account-register-paper --subject S --name N [--tenant owner] [--label PAPER-1] [--capital 500000]
                          [--equity-from 2026-10-07] [--risk-file config/risk/paper-risk.v17.yaml]
                                                             register an existing PAPER label as an acct.broker_account (once)
                  follower-add --label L --capital N --strategies a,b [--broker PAPER|ZERODHA] [--mode PAPER|DRY_RUN]
                          [--equity-mode FIXED|COMPOUNDING] [--equity-from D] [--size-step 100] [--multiplier 1]
                          [--copy-group LIVE-SET] [--tenant owner] [--risk-file config/risk/follower-risk.v1.yaml]
                                                             a follower account subscribed to a copy group (never live)
                  follow --session D[,D] [--copy-group LIVE-SET] [--tenant owner] [--broker-funds 1e9]
                                                             fan out the signal source's decisions and run PAPER/DRY_RUN followers
                  account-session --label L --status ACTIVE|DISCONNECTED [--tenant owner]
                                                             mark a broker account's session after the day's login (audited)
                  kite-profile --name N --redirect-uri URL [--api-key-ref env:KITE_API_KEY]
                          [--api-secret-ref env:KITE_API_SECRET] [--ips 34.14.137.170] [--tenant owner]
                          [--account LABEL --client-id AB1234]
                                                             a Zerodha app's credential profile (secret references only, never
                                                             values) and, with --account, attach it to a ZERODHA account
                  divergence-report --session D[,D] [--copy-group LIVE-SET] [--tenant owner] [--paper-session ID] [--out DIR]
                                                             L1 daily report: each follower vs the signal source, PAPER followers
                                                             vs PAPER-1 (gate: every divergence explained); Markdown
                                                             and count what arrives (one of the 2 allowed connections)
                  vix-backfill [--daily-from D] [--minutes-from D] [--to D]
                                                             India VIX daily and one-minute bars from Upstox's public
                                                             candle API into ref.index_candle (no token needed)
                  config-hash <file.yaml> [...]              hash and validate threshold files (no database)""");
        return 2;
    }

    private int sessions(ToolArgs args) throws SQLException {
        args.allowOnly(Set.of());
        String sql = "select s.session_date, s.split, coalesce(s.note, ''), "
                + "coalesce(string_agg(m.underlying || '#' || m.id, ' ' order by m.underlying), '') "
                + "from research.session_split s left join md.load_manifest m "
                + "on m.session_date = s.session_date and m.status = 'ACTIVE' "
                + "group by 1, 2, 3 order by 1";
        System.out.printf("%-12s %-9s %-18s %s%n", "session", "split", "note", "active loads");
        try (Connection connection = target.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                System.out.printf("%-12s %-9s %-18s %s%n", rs.getObject(1, LocalDate.class), rs.getString(2),
                        rs.getString(3), rs.getString(4));
            }
        }
        return 0;
    }

    private int cloneSessions(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("session", "all", "underlying", "what", "force"));
        if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
            System.err.println("refusing to read the source during market hours (09:00-15:50 IST); use --force");
            return 3;
        }
        List<LocalDate> sessions = args.flag("all") ? declaredSessions() : args.dates("session");
        if (sessions.isEmpty()) {
            return usage("clone needs --session or --all");
        }
        List<String> underlyings = args.upperList("underlying", DEFAULT_UNDERLYINGS);
        Set<Dataset> datasets = Dataset.parse(args.list("what", "ticks,candles,cas,oi"));
        int failures = 0;
        for (LocalDate session : sessions) {
            for (String underlying : underlyings) {
                try {
                    CloneResult result = cloner.cloneSession(session, underlying, datasets);
                    System.out.printf("OK   %s %-7s manifest %-4d %s  %ds  supersedes %s%n", session, underlying,
                            result.manifestId(), result.loadedCounts(), result.elapsed().toSeconds(),
                            result.superseded());
                } catch (Exception e) {
                    failures++;
                    System.out.printf("FAIL %s %-7s %s%n", session, underlying, e.getMessage());
                }
            }
            int chunks = cloner.compressSession(session);
            System.out.printf("     %s compressed %d chunks; database size %s%n", session, chunks, databaseSize());
        }
        return failures == 0 ? 0 : 1;
    }

    private int listManifests(ToolArgs args) throws SQLException {
        args.allowOnly(Set.of());
        System.out.printf("%-5s %-12s %-8s %-10s %-17s %s%n", "id", "session", "under", "status", "tool", "loaded");
        for (LoadManifest manifest : manifests.list()) {
            System.out.printf("%-5d %-12s %-8s %-10s %-17s %s%s%n", manifest.id(), manifest.sessionDate(),
                    manifest.underlying(), manifest.status(), manifest.toolVersion(), manifest.loadedCountsJson(),
                    manifest.error() == null ? "" : "  error: " + manifest.error());
        }
        return 0;
    }

    private int verify(ToolArgs args) throws SQLException {
        args.allowOnly(Set.of("session", "underlying", "source"));
        int problems = 0;
        for (LocalDate session : args.dates("session")) {
            for (String underlying : args.upperList("underlying", DEFAULT_UNDERLYINGS)) {
                Optional<LoadManifest> active = manifests.active(session, underlying);
                if (active.isEmpty()) {
                    System.out.printf("MISSING %s %s: no active load%n", session, underlying);
                    problems++;
                    continue;
                }
                problems += verifyManifest(active.get(), args.flag("source"));
            }
        }
        return problems == 0 ? 0 : 1;
    }

    private int verifyManifest(LoadManifest manifest, boolean againstSource) throws SQLException {
        JsonNode recorded = recordedDigests(manifest.id());
        Map<MdTable, SequenceDigest.Result> sourceDigests = againstSource ? sourceDigests(manifest) : Map.of();
        int problems = 0;
        try (Connection connection = target.getConnection()) {
            connection.setAutoCommit(false);
            for (MdTable table : MdTable.values()) {
                if (!table.isTick() || recorded.get(table.name()) == null) {
                    continue;
                }
                SequenceDigest.Result stored = TableChecks.digest(connection, table, manifest.id());
                String expected = recorded.get(table.name()).get("sha256").stringValue();
                boolean ok = stored.sha256().equals(expected);
                SequenceDigest.Result fromSource = sourceDigests.get(table);
                if (fromSource != null) {
                    ok &= fromSource.sameAs(stored);
                }
                System.out.printf("%s %s %-7s %-17s rows %-9d %s%n", ok ? "OK  " : "BAD ", manifest.sessionDate(),
                        manifest.underlying(), table.name(), stored.count(),
                        fromSource == null ? "(stored vs manifest)" : "(stored vs manifest vs source)");
                if (!ok) {
                    problems++;
                }
            }
            connection.rollback();
        }
        return problems;
    }

    private JsonNode recordedDigests(long manifestId) throws SQLException {
        try (Connection connection = target.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "select loaded_digests::text from md.load_manifest where id = ?")) {
            statement.setLong(1, manifestId);
            try (ResultSet rs = statement.executeQuery()) {
                rs.next();
                return JSON.readTree(rs.getString(1));
            }
        }
    }

    /** Re-reads only (sequence, payload_hash) from the source; cheap compared with a clone. */
    private Map<MdTable, SequenceDigest.Result> sourceDigests(LoadManifest manifest) throws SQLException {
        Map<String, MdTable> tables = Map.of("CASH", MdTable.INDEX_TICK, "FUTURE", MdTable.FUTURE_TICK,
                "OPTION", MdTable.OPTION_TICK, "COMPONENT", MdTable.CONSTITUENT_TICK);
        Map<MdTable, SequenceDigest> digests = new EnumMap<>(MdTable.class);
        String sql = "select sequence_number, tick_type, payload_hash from market_tick_records "
                + "where underlying_key = ? and session_date = ? order by sequence_number";
        try (Connection connection = source.dataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(sql)) {
                statement.setFetchSize(20_000);
                statement.setString(1, ZtSourceKeys.underlyingKey(manifest.underlying()));
                statement.setObject(2, manifest.sessionDate());
                try (ResultSet rs = statement.executeQuery()) {
                    while (rs.next()) {
                        MdTable table = tables.get(rs.getString(2));
                        digests.computeIfAbsent(table, t -> new SequenceDigest())
                                .add(rs.getLong(1), SequenceDigest.hash64(rs.getString(3)));
                    }
                }
            } finally {
                connection.rollback();
            }
        }
        Map<MdTable, SequenceDigest.Result> results = new EnumMap<>(MdTable.class);
        digests.forEach((table, digest) -> results.put(table, digest.result()));
        return results;
    }

    private int replay(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("session", "underlying", "from", "force", "verify-hashes"));
        List<LocalDate> sessions = args.dates("session");
        if (sessions.size() != 1) {
            return usage("replay needs exactly one --session");
        }
        LocalDate session = sessions.getFirst();
        List<String> underlyings = args.upperList("underlying", DEFAULT_UNDERLYINGS);
        String from = args.get("from", "zt");
        SessionEventSource eventSource;
        ZtSessionSource zt = null;
        switch (from) {
            case "zt" -> {
                if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
                    System.err.println("refusing to stream from zt-tiger-v2 during market hours (09:00-15:50 IST); "
                            + "use --force");
                    return 3;
                }
                zt = new ZtSessionSource(source.dataSource(), args.flag("verify-hashes"));
                eventSource = zt;
            }
            case "own" -> eventSource = new StoredSessionSource(target);
            default -> {
                return usage("--from must be zt or own");
            }
        }
        ReplayStats stats = new ReplayStats();
        Instant started = Instant.now();
        SessionEventSource.ReplayResult result = eventSource.replay(session, underlyings, stats);
        Duration elapsed = Duration.between(started, Instant.now());
        double seconds = Math.max(0.001, elapsed.toMillis() / 1000.0);
        System.out.printf("replay %s %s from %s: %,d events in %.1fs (%,.0f events/s), %d late beyond %ss window%n",
                session, underlyings, eventSource.name(), result.delivered(), seconds, result.delivered() / seconds,
                result.lateEvents(), ZtSessionSource.REORDER_WINDOW.toSeconds());
        stats.print(System.out);
        if (zt != null && !zt.unknownPayloadKeys().isEmpty()) {
            System.out.println("  unrecognised payload keys: " + zt.unknownPayloadKeys());
        }
        return stats.orderViolations() == 0 && result.delivered() > 0 ? 0 : 1;
    }

    private int features(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("session", "underlying", "at", "out", "from", "force", "features-file", "exchange-file",
                "save"));
        List<LocalDate> sessions = args.dates("session");
        if (sessions.size() != 1) {
            return usage("features needs exactly one --session");
        }
        if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
            System.err.println("refusing to read zt-tiger-v2 during market hours (09:00-15:50 IST); use --force");
            return 3;
        }
        SessionEventSource eventSource = args.get("from", "zt").equals("own")
                ? new StoredSessionSource(target) : new ZtSessionSource(source.dataSource(), false);
        List<LocalTime> printAt = args.list("at", "").stream().map(LocalTime::parse).toList();
        com.autotrade.core.history.SessionHistory history = new CombinedSessionHistory(
                new ZtSessionHistory(source.dataSource()), new OwnSessionHistory(target), new ReferenceStore(target));
        return FeaturesCommand.run(eventSource, history, sessions.getFirst(),
                args.upperList("underlying", DEFAULT_UNDERLYINGS),
                Path.of(args.get("features-file", FEATURES_FILE)), args.get("exchange-file", EXCHANGE_FILE),
                Path.of(args.get("out", ".local/features")), printAt,
                args.flag("save") ? new FeaturesCommand.Persistence(target, CodeVersion.current()) : null, target);
    }

    private int simulate(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("session", "underlying", "strike", "type", "at", "stop-pct", "target-pct", "exit-by",
                "lots", "from", "force", "costs-file"));
        if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
            System.err.println("refusing to read zt-tiger-v2 during market hours (09:00-15:50 IST); use --force");
            return 3;
        }
        for (String required : List.of("session", "underlying", "strike", "type", "at")) {
            if (!args.has(required)) {
                return usage("simulate needs --" + required);
            }
        }
        SessionEventSource eventSource = args.get("from", "zt").equals("own")
                ? new StoredSessionSource(target) : new ZtSessionSource(source.dataSource(), false);
        return SimulateCommand.run(eventSource, new SimulateCommand.Request(
                LocalDate.parse(args.get("session", "")), args.get("underlying", "").toUpperCase(),
                Double.parseDouble(args.get("strike", "")), OptionTick.OptionType.valueOf(args.get("type", "").toUpperCase()),
                LocalTime.parse(args.get("at", "")), Double.parseDouble(args.get("stop-pct", "15")),
                Double.parseDouble(args.get("target-pct", "30")), LocalTime.parse(args.get("exit-by", "15:20")),
                Integer.parseInt(args.get("lots", "1")),
                Path.of(args.get("costs-file", "config/costs/india-index-options-costs.v1.yaml"))));
    }

    /**
     * Live execution L0: registers an existing PAPER account label (PAPER-1) as a broker account under a tenant and app
     * user, once. Nothing about the PAPER session changes: the row is PAPER, role DISABLED, and receives no intents.
     */
    private int accountRegisterPaper(ToolArgs args) {
        args.allowOnly(Set.of("subject", "name", "tenant", "label", "capital", "equity-from", "risk-file"));
        if (!args.has("subject") || !args.has("name")) {
            return usage("account-register-paper needs --subject (the Keycloak subject) and --name");
        }
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        long user = accounts.ensureUser(args.get("subject", ""), args.get("name", ""));
        accounts.ensureMembership(tenant, user, "OWNER");
        String label = args.get("label", "PAPER-1");
        long id = accounts.registerLegacyPaperAccount(tenant, user, label, label,
                Double.parseDouble(args.get("capital", "500000")), LocalDate.parse(args.get("equity-from", "2026-10-07")),
                args.get("risk-file", "config/risk/paper-risk.v17.yaml"));
        com.autotrade.account.BrokerAccount account = accounts.byLegacyLabel(label).orElseThrow();
        System.out.printf("broker account %d: %s, %s %s, role %s, capital %.0f (%s from %s), risk %s%n", id,
                account.displayName(), account.brokerType(), account.tradeMode(), account.role(),
                account.allocatedCapital(), account.equityMode(), account.equityFrom(), account.riskFile());
        return 0;
    }

    /** Live execution L1: a PAPER or DRY_RUN follower account subscribed to strategies of a copy group. */
    private int followerAdd(ToolArgs args) {
        args.allowOnly(Set.of("label", "capital", "strategies", "broker", "mode", "equity-mode", "equity-from", "size-step",
                "multiplier", "copy-group", "tenant", "risk-file"));
        if (!args.has("label") || !args.has("capital") || !args.has("strategies")) {
            return usage("follower-add needs --label, --capital and --strategies");
        }
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        long group = accounts.copyGroupId(tenant, args.get("copy-group", "LIVE-SET")).orElseThrow(
                () -> new IllegalArgumentException("no copy group yet: run a signal-source replay first"));
        long owner = new org.springframework.jdbc.core.JdbcTemplate(target).queryForObject(
                "select app_user_id from acct.tenant_membership where tenant_id = ? and role = 'OWNER' order by app_user_id "
                        + "limit 1", Long.class, tenant);
        long id = accounts.ensureFollowerAccount(tenant, owner, args.get("label", ""),
                com.autotrade.account.BrokerType.valueOf(args.get("broker", "PAPER")),
                com.autotrade.account.TradeMode.valueOf(args.get("mode", "PAPER")),
                Double.parseDouble(args.get("capital", "0")),
                com.autotrade.account.EquityMode.valueOf(args.get("equity-mode", "FIXED")),
                LocalDate.parse(args.get("equity-from", LocalDate.now(MarketTime.IST).toString())),
                args.get("risk-file", "config/risk/follower-risk.v1.yaml"), Double.parseDouble(args.get("size-step", "100")));
        new com.autotrade.execution.FanOut(target).subscribe(group, id, args.list("strategies", ""),
                Double.parseDouble(args.get("multiplier", "1")));
        System.out.printf("follower %d %s subscribed to %s in copy group %d%n", id, args.get("label", ""),
                args.list("strategies", ""), group);
        return 0;
    }

    /** Live execution L2: a broker account's session status after the day's login (entries resume, stops re-verified). */
    private int accountSession(ToolArgs args) {
        args.allowOnly(Set.of("label", "status", "tenant"));
        String status = args.get("status", "");
        if (!args.has("label") || !(status.equals("ACTIVE") || status.equals("DISCONNECTED"))) {
            return usage("account-session needs --label and --status ACTIVE|DISCONNECTED");
        }
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        com.autotrade.account.BrokerAccount account = accounts.ofTenant(tenant).stream()
                .filter(a -> a.displayName().equals(args.get("label", ""))).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("no account " + args.get("label", "") + " in this tenant"));
        accounts.setConnectionStatus(account.id(), status);
        new com.autotrade.execution.KillSwitches(target).audit(account, "cli", "SESSION_" + status, Map.of());
        System.out.printf("account %d %s: connection %s%n", account.id(), account.displayName(), status);
        return 0;
    }

    /**
     * Live L3 (user go-ahead 24 Oct 2026, "C1"): a Zerodha (Kite Connect) app's credential profile. Only references are
     * stored ({@code file:<name>} in the execution container's secrets folder), never the key or secret themselves. With
     * {@code --account}, the ZERODHA account uses it for its daily login and {@code --client-id} (required with it) pins
     * the Zerodha client id the login must come from.
     */
    private int kiteProfile(ToolArgs args) {
        args.allowOnly(Set.of("name", "redirect-uri", "api-key-ref", "api-secret-ref", "ips", "tenant", "account",
                "client-id"));
        if (!args.has("name") || !args.has("redirect-uri")) {
            return usage("kite-profile needs --name and --redirect-uri");
        }
        if (args.has("account") && !args.has("client-id")) {     // a login is refused for an account without one
            return usage("kite-profile --account needs --client-id (the Zerodha client id the daily login must come from)");
        }
        String keyRef = args.get("api-key-ref", "env:KITE_API_KEY"), secretRef = args.get("api-secret-ref", "env:KITE_API_SECRET");
        for (String ref : List.of(keyRef, secretRef)) {
            if (!ref.matches("file:[A-Za-z0-9._-]{1,64}") && !ref.matches("env:KITE_[A-Z0-9_]{1,59}")) {
                return usage("secret references are env:KITE_<NAME> or file:<name>, got " + ref + " (never the key or secret itself)");
            }
        }
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        org.springframework.jdbc.core.JdbcTemplate jdbc = new org.springframework.jdbc.core.JdbcTemplate(target);
        String[] ips = args.get("ips", "34.14.137.170").split(",");
        long profile = jdbc.queryForObject("insert into acct.broker_credential_profile (tenant_id, broker_type, scope, name, "
                + "api_key_ref, api_secret_ref, redirect_uri, registered_ips) values (?, 'ZERODHA', 'TENANT_SHARED', ?, ?, ?, ?, ?) "
                + "on conflict (tenant_id, name) do update set api_key_ref = excluded.api_key_ref, "
                + "api_secret_ref = excluded.api_secret_ref, redirect_uri = excluded.redirect_uri, "
                + "registered_ips = excluded.registered_ips, updated_at = now() returning id", Long.class, tenant,
                args.get("name", ""), keyRef, secretRef, args.get("redirect-uri", ""), ips);
        System.out.printf("credential profile %d %s: key %s, secret %s, redirect %s, ips %s%n", profile, args.get("name", ""),
                keyRef, secretRef, args.get("redirect-uri", ""), String.join(",", ips));
        if (args.has("account")) {
            com.autotrade.account.BrokerAccount account = accounts.ofTenant(tenant).stream()
                    .filter(a -> a.displayName().equals(args.get("account", ""))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("no account " + args.get("account", "") + " in this tenant"));
            if (account.brokerType() != com.autotrade.account.BrokerType.ZERODHA) {
                return usage(account.displayName() + " is not a ZERODHA account");
            }
            jdbc.update("update acct.broker_account set credential_profile_id = ?, external_broker_user_id = coalesce(?, "
                    + "external_broker_user_id), updated_at = now() where id = ?", profile,
                    args.has("client-id") ? args.get("client-id", "").toUpperCase(java.util.Locale.ROOT) : null, account.id());
            new com.autotrade.execution.KillSwitches(target).audit(account, "cli", "CREDENTIAL_PROFILE_SET",
                    Map.of("profile", args.get("name", "")));
            System.out.printf("account %d %s: credential profile %s%s%n", account.id(), account.displayName(),
                    args.get("name", ""), args.has("client-id") ? ", Zerodha client " + args.get("client-id", "").toUpperCase(java.util.Locale.ROOT) : "");
        }
        return 0;
    }

    /** Live execution L1: fans out each day's signal decisions and runs the copy group's PAPER and DRY_RUN followers. */
    private int follow(ToolArgs args) throws java.sql.SQLException {
        args.allowOnly(Set.of("session", "copy-group", "tenant", "broker-funds"));
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        long group = accounts.copyGroupId(tenant, args.get("copy-group", "LIVE-SET")).orElseThrow(
                () -> new IllegalArgumentException("no copy group yet: run a signal-source replay first"));
        com.autotrade.sim.CostModel costs = com.autotrade.sim.CostModel.from(
                com.autotrade.config.ThresholdConfig.load(Path.of("config/costs/india-index-options-costs.v2.yaml")));
        com.autotrade.execution.FanOut fanOut = new com.autotrade.execution.FanOut(target);
        double funds = Double.parseDouble(args.get("broker-funds", "1e9"));
        // retries price from stored ticks: own capture, else the configured zt source (point it at the local zt_archive)
        DataSource archive = null;
        try {
            archive = source.dataSource();
        } catch (Exception e) {
            System.err.println("no zt source for retry quotes (" + e.getMessage() + "): own capture only");
        }
        com.autotrade.execution.StoredQuotes quotes = new com.autotrade.execution.StoredQuotes(target, archive);
        // each account's venue from the broker registry: simulated fills, or (a ZERODHA DRY_RUN account on a v3 risk
        // file) the Kite adapter against its own local simulator; LIVE is refused there
        // each account only under its lease (one writer per account): an account a running worker holds is skipped
        Map<Long, com.autotrade.execution.AccountLease> leases = new java.util.HashMap<>();
        try (com.autotrade.execution.BrokerConnections connections =
                     new com.autotrade.execution.BrokerConnections(target, funds)) {
            Map<Long, com.autotrade.execution.FollowerSimulator> followers = new java.util.HashMap<>();
            for (LocalDate day : args.dates("session")) {
                int intents = fanOut.fanOut(group, day);
                System.out.printf("%s: %d intents%n", day, intents);
                for (com.autotrade.account.BrokerAccount account : accounts.followers(group)) {
                    if (!leases.containsKey(account.id())) {
                        var lease = com.autotrade.execution.AccountLease.tryAcquire(target, account.id(), "cli-follow");
                        if (lease.isEmpty()) {
                            System.out.printf("  %-10s skipped: a worker holds its lease%n", account.displayName());
                            continue;
                        }
                        leases.put(account.id(), lease.get());
                    }
                    com.autotrade.execution.FollowerRisk risk =
                            com.autotrade.execution.FollowerRisk.load(Path.of(account.riskFile()));
                    var route = connections.route(account, risk);
                    if (route.venue() == null) {
                        System.out.printf("  %-10s %-7s not run: %s%n", account.displayName(), account.tradeMode(),
                                route.description());
                        continue;
                    }
                    var result = followers.computeIfAbsent(account.id(), id -> new com.autotrade.execution.FollowerSimulator(
                            target, costs, risk, route.venue(), quotes)).run(account, group, day);
                    System.out.printf("  %-10s %-7s executed %d, skipped %d, rejected %d, closed %d, net %.0f  %s%n",
                            result.account(), account.tradeMode(), result.executed(), result.skipped(), result.rejected(),
                            result.closed(), result.net(), result.reasons());
                }
            }
        } finally {
            leases.values().forEach(com.autotrade.execution.AccountLease::close);
        }
        return 0;
    }

    /** Live execution L1: the daily divergence report for each day, printed and optionally written per day. */
    private int divergenceReport(ToolArgs args) throws java.io.IOException {
        args.allowOnly(Set.of("session", "copy-group", "tenant", "paper-session", "out"));
        com.autotrade.account.AccountStore accounts = new com.autotrade.account.AccountStore(target);
        long tenant = accounts.ensureTenant(args.get("tenant", "owner"));
        String groupName = args.get("copy-group", "LIVE-SET");
        long group = accounts.copyGroupId(tenant, groupName).orElseThrow(
                () -> new IllegalArgumentException("no copy group " + groupName));
        Long paper1 = args.has("paper-session") ? Long.parseLong(args.get("paper-session", "")) : null;
        List<LocalDate> dates = args.dates("session");
        if (paper1 != null && dates.size() != 1) {
            return usage("divergence-report --paper-session is one day's PAPER-1 session: give one --session day");
        }
        com.autotrade.execution.DivergenceReport reports = new com.autotrade.execution.DivergenceReport(target);
        int days = 0, within = 0;
        for (LocalDate day : dates) {
            com.autotrade.execution.DivergenceReport.Report report = reports.build(group, day, paper1);
            String markdown = com.autotrade.execution.DivergenceReport.markdown(report, groupName);
            System.out.println(markdown);
            if (args.has("out")) {
                Path dir = Path.of(args.get("out", "."));
                java.nio.file.Files.createDirectories(dir);
                java.nio.file.Files.writeString(dir.resolve("divergence-" + groupName + "-" + day + ".md"), markdown);
            }
            // a day counts for the gate when a PAPER follower ran; it holds when every follower that ran is within
            var ran = report.paper1().stream().filter(c -> c.followerRan()).toList();
            if (!ran.isEmpty()) {
                days++;
                within += ran.stream().allMatch(c -> c.withinGate()) ? 1 : 0;
            }
        }
        if (days > 0) {
            System.out.printf("Gate L1: PAPER followers within PAPER-1 (every divergence explained) on %d of %d days%n",
                    within, days);
        }
        return 0;
    }

    private int instruments(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("file", "date", "underlying"));
        List<String> files = args.list("file", "");
        if (files.isEmpty()) {
            return usage("instruments needs --file");
        }
        LocalDate date = LocalDate.parse(args.get("date", LocalDate.now(MarketTime.IST).toString()));
        Set<String> underlyings = Set.copyOf(args.upperList("underlying", "NIFTY,BANKNIFTY,SENSEX"));
        InstrumentStore store = new InstrumentStore(target);
        for (String file : files) {
            Path path = Path.of(file);
            List<Instrument> loaded = UpstoxInstrumentFile.read(path, underlyings);
            long id = store.save(date, "UPSTOX:" + path.getFileName(), path, loaded);
            System.out.printf("snapshot %d: %,d index derivatives from %s (date %s)%n", id, loaded.size(), path, date);
        }
        InstrumentMaster master = store.latest(date);
        for (String underlying : new TreeSet<>(underlyings)) {
            List<Instrument> contracts = master.instruments(underlying);
            if (contracts.isEmpty()) {
                System.out.printf("  %-9s no contracts in the loaded files%n", underlying);
                continue;
            }
            Instrument sample = contracts.stream().filter(Instrument::isOption).findFirst().orElse(contracts.getFirst());
            List<LocalDate> expiries = master.optionExpiries(underlying, date);
            LocalDate nearest = expiries.isEmpty() ? null : expiries.getFirst();
            System.out.printf("  %-9s lot %d, freeze %d (max %d lots/order), option tick %.2f, strike step %s, "
                            + "next expiries %s%n", underlying, sample.lotSize(), sample.freezeQuantity(),
                    sample.maxLotsPerOrder(), sample.tickSize(),
                    nearest == null ? "-" : SnapshotFlattener.cell(master.strikeStep(underlying, nearest)),
                    expiries.stream().limit(5).toList());
        }
        return 0;
    }

    private int lifecycle(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("split", "session", "underlying", "strategy", "save", "held-out", "descriptive", "force",
                "features-file", "exchange-file", "costs-file", "from"));
        if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
            System.err.println("refusing to read zt-tiger-v2 during market hours (09:00-15:50 IST); use --force");
            return 3;
        }
        List<LocalDate> sessions;
        if (args.has("split")) {
            String split = args.get("split", "").toUpperCase();
            sessions = LifecycleStore.splits(target).entrySet().stream().filter(e -> e.getValue().equals(split))
                    .map(Map.Entry::getKey).toList();
        } else {
            sessions = args.dates("session");
        }
        SessionEventSource lifecycleSource = args.get("from", "zt").equals("own")
                ? new StoredSessionSource(target) : new ZtSessionSource(source.dataSource(), false);
        return LifecycleCommand.run(target, source.dataSource(), lifecycleSource,
                new CombinedSessionHistory(new ZtSessionHistory(source.dataSource()), new OwnSessionHistory(target),
                new ReferenceStore(target)), new LifecycleCommand.Request(sessions,
                        args.upperList("underlying", DEFAULT_UNDERLYINGS),
                        Path.of(args.get("strategy", "config/strategy/early-confirm-runner.v6.yaml")),
                        Path.of(args.get("features-file", FEATURES_FILE)), args.get("exchange-file", EXCHANGE_FILE),
                        Path.of(args.get("costs-file", "config/costs/india-index-options-costs.v1.yaml")),
                        args.flag("save"), args.flag("held-out"), args.flag("descriptive"), CodeVersion.current()));
    }

    /**
     * India VIX history from Upstox's public candle endpoints into ref.index_candle: daily bars for
     * the percentiles (default: the last 400 days) and one-minute bars for intraday changes in
     * replays (default: the last 60 days). Idempotent; re-running replaces the same bars.
     */
    private int vixBackfill(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("daily-from", "minutes-from", "to"));
        LocalDate today = LocalDate.now(MarketTime.IST);
        LocalDate to = LocalDate.parse(args.get("to", today.minusDays(1).toString()));
        LocalDate dailyFrom = LocalDate.parse(args.get("daily-from", to.minusDays(400).toString()));
        LocalDate minutesFrom = LocalDate.parse(args.get("minutes-from", to.minusDays(60).toString()));
        UpstoxCandles candles = new UpstoxCandles();
        ReferenceStore store = new ReferenceStore(target);
        String key = UpstoxUniverse.VIX_KEY;
        List<ReferenceStore.Candle> daily = new ArrayList<>();
        for (UpstoxCandles.Candle c : candles.daily(key, dailyFrom, to)) {
            daily.add(new ReferenceStore.Candle(ReferenceStore.dayStart(c.session()), c.session(), c.open(), c.high(),
                    c.low(), c.close()));
        }
        int dailyRows = store.upsert(ReferenceData.INDIA_VIX, ReferenceStore.DAY, "UPSTOX_V2_DAY", daily);
        List<ReferenceStore.Candle> minutes = new ArrayList<>();
        for (UpstoxCandles.Candle c : candles.minutes(key, minutesFrom, to)) {
            minutes.add(new ReferenceStore.Candle(c.start().toInstant(), c.session(), c.open(), c.high(), c.low(),
                    c.close()));
        }
        int minuteRows = store.upsert(ReferenceData.INDIA_VIX, ReferenceStore.MINUTE, "UPSTOX_V3_1MIN", minutes);
        System.out.printf("India VIX: %d daily bars (%s .. %s), %d one-minute bars (%s .. %s) written%n", dailyRows,
                dailyFrom, to, minuteRows, minutesFrom, to);
        store.coverage(ReferenceData.INDIA_VIX).forEach(line -> System.out.println("  " + line));
        return 0;
    }

    /**
     * Connects the Upstox market-data feed for a few seconds with the token trading-core would use and
     * counts the events by kind: a check of token, universe and subscriptions outside market hours.
     */
    private int upstoxFeedCheck(ToolArgs args) throws Exception {
        args.allowOnly(Set.of("seconds", "underlying"));
        int seconds = Integer.parseInt(args.get("seconds", "20"));
        Optional<UpstoxToken> token = new ZtTigerTokenSource(source.dataSource()).current(Instant.now());
        if (token.isEmpty()) {
            token = new UpstoxTokenStore(Path.of(properties.upstox().tokenFile())).valid(Instant.now());
        }
        if (token.isEmpty()) {
            System.out.println("No valid Upstox token: sign in to Upstox in zt-tiger-v2");
            return 1;
        }
        LocalDate today = LocalDate.now(MarketTime.IST);
        ZtSessionHistory history = new ZtSessionHistory(source.dataSource());
        UpstoxFeed feed = UpstoxFeeds.build(token.get(), new InstrumentStore(target).latest(today), today,
                args.upperList("underlying", DEFAULT_UNDERLYINGS), Path.of(".local", "instruments"),
                underlying -> history.constituentWeights(underlying, today), 12, 8);
        Map<String, Long> counts = new java.util.concurrent.ConcurrentSkipListMap<>();
        Map<String, Double> lastIndex = new java.util.concurrent.ConcurrentSkipListMap<>();
        Thread runner = Thread.ofPlatform().name("upstox-feed-check").start(() -> {
            try {
                feed.run(event -> {
                    counts.merge(event.underlying() + " " + event.kind(), 1L, Long::sum);
                    if (event instanceof com.autotrade.core.event.IndexTick tick) {
                        lastIndex.put(tick.underlying(), tick.price());
                    }
                });
            } catch (Exception e) {
                System.out.println("feed ended: " + e.getMessage());
            }
        });
        Thread.sleep(seconds * 1000L);
        feed.stop();
        runner.join(10_000);
        System.out.printf("connection %s, %d messages, %d instruments subscribed (token user %s)%n", feed.connection(),
                feed.messages(), feed.subscriptions(), token.get().userId());
        counts.forEach((key, count) -> System.out.printf("  %-24s %,d%n", key, count));
        lastIndex.forEach((key, value) -> System.out.printf("  last %-10s %s%n", key, value));
        return feed.messages() > 0 ? 0 : 1;
    }

    private int upstoxLogin(ToolArgs args) throws Exception {
        args.allowOnly(Set.of());
        ToolProperties.Upstox upstox = properties.upstox();
        UpstoxLogin login = new UpstoxLogin(new UpstoxCredentials(upstox.apiKey(), upstox.apiSecret(),
                upstox.redirectUri()));
        System.out.println("Open this link in your browser and sign in to Upstox (auto-trade never sees your password):");
        System.out.println();
        System.out.println("  " + login.authorizationUrl());
        System.out.println();
        System.out.println("Waiting up to 5 minutes for the redirect to " + upstox.redirectUri() + " ...");
        UpstoxToken token = login.awaitCallback(Duration.ofMinutes(5));
        String user = UpstoxLogin.verify(token, HttpClient.newHttpClient());
        new UpstoxTokenStore(Path.of(upstox.tokenFile())).save(token);
        System.out.printf("Logged in as %s; token saved to %s (owner-only), valid until %s IST%n", user,
                upstox.tokenFile(), token.expiresAt().atZone(MarketTime.IST).toLocalDateTime());
        return 0;
    }

    /** Checks zt-tiger-v2's Upstox token (read-only; what trading-core uses first) and auto-trade's own. */
    private int upstoxStatus(ToolArgs args) throws Exception {
        args.allowOnly(Set.of());
        int ok = 0;
        Optional<UpstoxToken> zt = new ZtTigerTokenSource(source.dataSource()).current(Instant.now());
        ok += report("zt-tiger-v2's token", zt);
        ok += report("auto-trade's own token", new UpstoxTokenStore(Path.of(properties.upstox().tokenFile()))
                .valid(Instant.now()));
        if (ok == 0) {
            System.out.println("No valid Upstox token: sign in to Upstox in zt-tiger-v2 (or run bin/autotrade upstox-login)");
        }
        return ok > 0 ? 0 : 1;
    }

    private static int report(String name, Optional<UpstoxToken> token) {
        if (token.isEmpty()) {
            System.out.println(name + ": none valid");
            return 0;
        }
        try {
            String user = UpstoxLogin.verify(token.get(), HttpClient.newHttpClient());
            System.out.printf("%s: OK for %s, valid until %s IST%n", name, user,
                    token.get().expiresAt().atZone(MarketTime.IST).toLocalDateTime());
            return 1;
        } catch (Exception e) {
            System.out.println(name + ": refused by Upstox (" + e.getMessage() + ")");
            return 0;
        }
    }

    private int ztSessions(ToolArgs args) throws SQLException {
        args.allowOnly(Set.of("force"));
        if (!args.flag("force") && MarketHoursGuard.isBlocked(ZonedDateTime.now(MarketTime.IST))) {
            System.err.println("refusing to scan zt-tiger-v2 during market hours (09:00-15:50 IST); use --force");
            return 3;
        }
        System.out.printf("%-12s %-18s %12s%n", "session", "underlying", "tick rows");
        try (Connection connection = source.dataSource().getConnection();
             PreparedStatement statement = connection.prepareStatement(ZtQueries.SESSIONS);
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                System.out.printf("%-12s %-18s %,12d%n", rs.getObject(1, LocalDate.class), rs.getString(2),
                        rs.getLong(3));
            }
        }
        return 0;
    }

    private List<LocalDate> declaredSessions() throws SQLException {
        List<LocalDate> sessions = new ArrayList<>();
        try (Connection connection = target.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "select session_date from research.session_split order by session_date");
             ResultSet rs = statement.executeQuery()) {
            while (rs.next()) {
                sessions.add(rs.getObject(1, LocalDate.class));
            }
        }
        return sessions;
    }

    private String databaseSize() throws SQLException {
        try (Connection connection = target.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "select pg_size_pretty(pg_database_size(current_database()))");
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }
}
