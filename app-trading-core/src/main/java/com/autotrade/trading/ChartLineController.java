package com.autotrade.trading;

import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import javax.sql.DataSource;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.autotrade.core.time.MarketTime;
import com.autotrade.execution.ChartLineStore;
import com.autotrade.execution.ChartLineStore.Line;
import com.autotrade.execution.ChartLines;
import com.autotrade.execution.ChartLines.Kind;
import com.autotrade.execution.ChartLines.Lines;
import com.autotrade.oms.ManagedPosition;
import com.autotrade.strategy.egb.ChartLineConfig;

/**
 * The live set's chart lines (plan docs/plans/2026-11-28-chart-line-live-plan.md, phase L1, section 8): the owner arms,
 * moves, cancels and exits lines that PAPER-1 and SIGNAL-1 trade as strategy {@value ChartLineStore#STRATEGY}. Operator
 * only (every /api path but the members' is, SecurityConfig); the read is also open to members while the owner's full
 * view is on (V57), the writes never. Phase L1: every line is PAPER.
 * <p>
 * The paths mirror the chart-order panel's ({@code <base>/chart-orders}, {@code <base>/manual/quote}), so the same panel
 * draws live-set lines with base {@code /api/chart-lines}; the short forms of the plan ({@code /api/chart-lines},
 * {@code /api/chart-lines/{id}/move}, ...) answer the same. 409 when no live session trades the lines or a line changed
 * meanwhile, 400 with the reason when a line or field is refused.
 */
@RestController
@RequestMapping("/api/chart-lines")
class ChartLineController {

    /** Arm and move need a session that read the lines this recently (it watches them). */
    static final Duration WATCHING = Duration.ofSeconds(5);

    private final SessionRunner runner;
    private final ChartLineStore store;
    private final com.autotrade.execution.ChartLinePreview preview;

    ChartLineController(SessionRunner runner, DataSource target) {
        this.runner = runner;
        this.store = new ChartLineStore(target);
        this.preview = new com.autotrade.execution.ChartLinePreview(target);
    }

    /**
     * The dry fan-out (plan 4.3): every chart-line subscriber and what a line of {@code mode} would do there (PAPER,
     * DRY_RUN, LIVE at its lot ceiling, or nothing and why). Read-only; the ticket shows it before LIVE is typed.
     */
    @GetMapping("/preview")
    ResponseEntity<?> preview(@RequestParam(defaultValue = "PAPER") String mode) {
        if (!"PAPER".equals(mode) && !"LIVE".equals(mode)) {
            return ResponseEntity.badRequest().body(Map.of("error", "mode: PAPER or LIVE"));
        }
        return ResponseEntity.ok(Map.of("mode", mode, "targets",
                preview.resolve(mode).stream().map(com.autotrade.execution.ChartLinePreview.Target::toMap).toList()));
    }

    /** The panel's view: the live set as the one "account", whether lines can be drawn, the day's lines. */
    @GetMapping({"", "/chart-orders"})
    ResponseEntity<Map<String, Object>> list() {
        TradingSession session = runner.current();
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("account", "Live set (chart-line)");
        view.put("mode", "PAPER_LIVE");
        String why = unavailable(session, runner.sessions());
        view.put("canArm", why == null);
        view.put("canExit", why == null);
        view.put("unavailable", why);
        Instant seen = session == null ? null : session.chartLinesLastLoad();
        Map<String, Object> engine = new LinkedHashMap<>();
        engine.put("running", why == null);
        engine.put("lastSeen", seen == null ? null : seen.toString());
        view.put("engine", engine);
        view.put("orders", session == null ? List.of() : views(session, LocalDate.now(MarketTime.IST)));
        return ResponseEntity.ok(view);
    }

    /**
     * {@code mode}: PAPER (default) or LIVE (D2); a LIVE line needs {@code confirm} = "LIVE" (sent by the ticket's one-click
     * Arm LIVE from 7 Dec 2026: no typed word) and carries the
     * rupee risk the ticket showed ({@code confirmedRisk}).
     */
    record Arm(String underlying, String side, Double entry, Double stop, Double target, Integer lots, String validUntil,
               String expectKind, String mode, String confirm, Double confirmedRisk) {
    }

    @PostMapping({"", "/chart-orders"})
    ResponseEntity<?> arm(@RequestBody Arm a, Principal principal) {
        return call(s -> {
            ChartLineConfig config = s.chartLineConfig().orElseThrow(() ->
                    new IllegalStateException("chart-line is not in the live set's strategy files"));
            if (a.underlying() == null || !config.underlyings().contains(a.underlying())
                    || !s.tradeUnderlyings().contains(a.underlying())) {
                throw new IllegalArgumentException("chart lines trade " + String.join(" and ", config.underlyings()));
            }
            if (!"CE".equals(a.side()) && !"PE".equals(a.side())) {
                throw new IllegalArgumentException("side: CE or PE");
            }
            if (a.entry() == null || a.stop() == null || a.target() == null) {
                throw new IllegalArgumentException("entry, stop and target are required");
            }
            if (a.lots() == null || a.lots() < 1 || a.lots() > 10) {
                throw new IllegalArgumentException("lots: 1 to 10");
            }
            if (s.strategyOff(ChartLineStore.STRATEGY)) {
                throw new IllegalStateException("chart-line is turned OFF by the owner (Strategies)");
            }
            LocalTime now = LocalTime.now(MarketTime.IST);
            LocalTime latest = latestValidUntil(config.validUntilLatest(), runner.sessions());
            LocalTime until = time(a.validUntil(), latest);
            if (until.isAfter(latest)) {
                throw new IllegalArgumentException("valid until " + until + " is after " + latest + " (the live sessions "
                        + "take no new entry later: " + config.version() + " " + config.validUntilLatest()
                        + ", their risk files' last entry)");
            }
            if (!until.isAfter(now)) {
                throw new IllegalArgumentException("valid until " + until + " has passed (now " + now.withNano(0) + ")");
            }
            double spot = spot(s, a.underlying());
            Lines lines = new Lines(a.side(), a.entry(), a.stop(), a.target(), config.buffer().get(a.underlying()),
                    config.noChase().get(a.underlying()));
            Kind kind = ChartLines.validate(lines, spot);
            ChartLines.requireKind(kind, a.expectKind(), spot);
            String mode = a.mode() == null || a.mode().isBlank() ? "PAPER" : a.mode();
            if (!"PAPER".equals(mode) && !"LIVE".equals(mode)) {
                throw new IllegalArgumentException("mode: PAPER or LIVE");
            }
            if ("LIVE".equals(mode) && !"LIVE".equals(a.confirm())) {
                throw new IllegalArgumentException("a LIVE line needs confirm: LIVE (the ticket's Arm LIVE)");
            }
            if ("LIVE".equals(mode) && (a.confirmedRisk() == null || !(a.confirmedRisk() > 0))) {
                throw new IllegalArgumentException("a LIVE line needs the rupee risk the ticket showed (confirmedRisk): "
                        + "wait for the quote");
            }
            if ("LIVE".equals(mode) && preview.resolve("LIVE").stream().noneMatch(t -> "LIVE".equals(t.outcome()))) {
                // plan 4.3: refused when no account would take it LIVE (it would only be a PAPER line called LIVE)
                throw new IllegalArgumentException("no account would take this line LIVE (none has chart-line in its LIVE "
                        + "list with LIVE trading on): arm it PAPER");
            }
            Line line = store.arm(LocalDate.now(MarketTime.IST), actor(principal), a.underlying(), kind, lines, a.lots(),
                    until, spot, mode, a.confirmedRisk());
            poke();
            return view(line, s);
        });
    }

    /** {@code confirm} = "LIVE" and {@code confirmedRisk}: needed when a LIVE line's stop moves away from its entry. */
    record Move(Integer version, Double entry, Double stop, Double target, String confirm, Double confirmedRisk) {
    }

    @PostMapping({"/{id}/move", "/chart-orders/{id}/move"})
    ResponseEntity<?> move(@PathVariable long id, @RequestBody Move m, Principal principal) {
        return call(s -> {
            Line line = store.find(id).orElseThrow(() -> new IllegalArgumentException("no chart line #" + id));
            if (m.version() != null && m.version() != line.version()) {
                throw new IllegalStateException("chart line #" + id + " changed meanwhile (version " + line.version()
                        + "): look again");
            }
            double spot = spot(s, line.underlying());
            double e = m.entry() == null ? line.entry() : m.entry(), st = m.stop() == null ? line.stop() : m.stop();
            double t = m.target() == null ? line.target() : m.target();
            Lines lines = new Lines(line.side(), e, st, t, line.buffer(), line.noChase());
            Kind kind = line.kind();
            switch (line.status()) {
                case "ARMED" -> kind = ChartLines.validateArmedMove(lines, line.kind(), spot, e != line.entry());
                case "FIRED" -> {
                    if (e != line.entry()) {
                        throw new IllegalArgumentException("the entry has fired: only the stop and target move now");
                    }
                    ChartLines.validateOpen(lines, spot);
                }
                default -> throw new IllegalStateException("chart line #" + id + " is " + line.status()
                        + ": its lines no longer move");
            }
            // D2 / plan 4.3: a LIVE line's stop moved away from the entry risks more than was confirmed: confirmed again
            boolean widened = "LIVE".equals(line.mode())
                    && Math.abs(e - st) > Math.abs(line.entry() - line.stop()) + 1e-9;
            if (widened && !"LIVE".equals(m.confirm())) {
                throw new IllegalArgumentException("this LIVE line's stop moves away from the entry (more risk than "
                        + "confirmed): confirm: LIVE again");
            }
            Line moved = store.move(id, line.version(), e, st, t, kind, actor(principal), spot);
            if (widened) {
                store.reconfirm(id, actor(principal), m.confirmedRisk());
            }
            poke();
            return view(moved, s);
        });
    }

    @PostMapping({"/{id}/cancel", "/chart-orders/{id}/cancel"})
    ResponseEntity<?> cancel(@PathVariable long id, Principal principal) {
        return callAnyway(s -> {
            Line line = store.cancel(id, null, actor(principal), "cancelled by the owner",
                    store.find(id).map(l -> s.indexPrice(l.underlying())).orElse(Double.NaN));
            poke();
            return view(line, s);
        });
    }

    record Exit(String confirm) {
    }

    /** Exit now: a waiting line is cancelled, a fired one sold by every session that holds it. */
    @PostMapping({"/{id}/exit", "/chart-orders/{id}/exit"})
    ResponseEntity<?> exit(@PathVariable long id, @RequestBody(required = false) Exit x, Principal principal) {
        if (x == null || !"EXIT".equals(x.confirm())) {
            return ResponseEntity.badRequest().body(Map.of("error", "confirm: EXIT"));
        }
        return callAnyway(s -> {
            Line line = store.find(id).orElseThrow(() -> new IllegalArgumentException("no chart line #" + id));
            double spot = s.indexPrice(line.underlying());
            boolean waiting = "ARMED".equals(line.status());
            Line after = waiting
                    ? store.cancel(id, line.version(), actor(principal), "Exit now before the entry", spot)
                    : store.requestExit(id, actor(principal), spot);
            poke();
            Map<String, Object> v = view(after, s);
            // review 28 Nov 2026: say what Exit now did (the panel shows the result line under the order)
            v.put("result", waiting ? List.of("cancelled before the entry")
                    : List.of("exit asked: each live session sells its position at once; the followers' EXIT follows the "
                            + "signal source's sale (LIVE accounts: real orders)"));
            return v;
        });
    }

    /** The ATM option a line would buy now (the ticket's estimate). */
    @GetMapping({"/quote", "/manual/quote"})
    ResponseEntity<?> quote(@RequestParam String underlying, @RequestParam String side) {
        return call(s -> s.chartQuote(underlying, side));
    }

    // ----

    private ResponseEntity<?> call(Function<TradingSession, Object> action) {
        return call(action, true);
    }

    /**
     * Cancel and Exit now (review 28 Nov 2026): plain writes every session picks up at its next read, so never refused
     * because a session is slow or restarting (a stale SIGNAL-1 must not keep the owner from cancelling a line PAPER-1
     * would trade alone, nor a stale PAPER-1 from exiting what SIGNAL-1 holds); only a live session must exist.
     */
    private ResponseEntity<?> callAnyway(Function<TradingSession, Object> action) {
        return call(action, false);
    }

    private ResponseEntity<?> call(Function<TradingSession, Object> action, boolean watched) {
        TradingSession session = runner.current();
        String why = watched ? unavailable(session, runner.sessions())
                : session == null || !session.chartLinesOn() ? unavailable(session) : null;
        if (why != null) {
            return ResponseEntity.status(409).body(Map.of("error", why));
        }
        try {
            return ResponseEntity.ok(action.apply(session));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", String.valueOf(e.getMessage())));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(409).body(Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    /** Why lines cannot be drawn now, null when they can: a running live session that trades them and reads them. */
    static String unavailable(TradingSession session) {
        if (session == null || !session.chartLinesOn()) {
            return "no live session trades the live set's chart lines (chart-line not in the strategy files, or "
                    + "autotrade.chart-lines.enabled=false)";
        }
        if (!"RUNNING".equals(session.runState())) {
            return "the live session is " + session.runState();
        }
        Instant seen = session.chartLinesLastLoad();
        if (seen == null || Duration.between(seen, Instant.now()).compareTo(WATCHING) > 0) {
            return "the live session is not reading the lines" + (seen == null ? " yet" : " (last " + seen + ")");
        }
        return null;
    }

    /**
     * As {@link #unavailable(TradingSession)}, and the other sessions that trade the lines (SIGNAL-1) must be reading
     * them too (review 28 Nov 2026): a line armed while the signal source is down would reach PAPER-1 only, never the
     * followers.
     */
    static String unavailable(TradingSession session, List<TradingSession> running) {
        String why = unavailable(session);
        if (why != null) {
            return why;
        }
        for (TradingSession other : running) {
            if (other == session || !other.chartLinesOn()) {
                continue;
            }
            Instant seen = other.chartLinesLastLoad();
            if (!"RUNNING".equals(other.runState()) || seen == null
                    || Duration.between(seen, Instant.now()).compareTo(WATCHING) > 0) {
                return other.accountLabel() + " (the followers' signal source) is " + other.runState()
                        + " and not reading the lines: a line now would reach the model only";
            }
        }
        return null;
    }

    /**
     * The latest a line may wait: the strategy file's, and no later than any session trading the lines takes a new entry
     * (review 28 Nov 2026: PAPER-1's paper-risk v69 and SIGNAL-1's signal-source v3 took none after 14:45 (15:00 from v78 / v4), so a line
     * crossed at 14:50 was refused in both and never reached the followers).
     */
    static LocalTime latestValidUntil(LocalTime fileLatest, List<TradingSession> sessions) {
        LocalTime latest = fileLatest;
        for (TradingSession s : sessions) {
            LocalTime last = s.chartLinesOn() ? s.lastEntry() : null;
            if (last != null && last.isBefore(latest)) {
                latest = last;
            }
        }
        return latest;
    }

    /** Every running session that trades the lines reads them now (both are in this process). */
    private void poke() {
        for (TradingSession s : runner.sessions()) {
            try {
                s.chartLinesReload();
            } catch (RuntimeException e) {
                // the 1 s reload catches up; the write itself is done
            }
        }
    }

    private static double spot(TradingSession s, String underlying) {
        double spot = s.indexPrice(underlying);
        if (!(spot > 0)) {
            throw new IllegalArgumentException("no " + underlying + " price yet");
        }
        return spot;
    }

    private static LocalTime time(String text, LocalTime latest) {
        if (text == null || text.isBlank()) {
            return latest;
        }
        try {
            return LocalTime.parse(text.trim(), java.time.format.DateTimeFormatter.ofPattern("H:mm[:ss]"));
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("valid until: HH:MM");
        }
    }

    private static String actor(Principal principal) {
        return principal == null ? "owner" : principal.getName();
    }

    private List<Map<String, Object>> views(TradingSession session, LocalDate day) {
        List<Map<String, Object>> out = new ArrayList<>();
        List<ChartLineStore.Leg> legs = store.legs(day);
        List<ChartLineStore.Event> events = store.events(day);
        Map<Long, ManagedPosition> held = session.chartLinePositions();
        List<ChartLineStore.Follower> followers = followers(day);
        for (Line line : store.day(day)) {
            Map<String, Object> v = view(line, session.accountLabel(), legs, events, held);
            v.put("followers", followerViews(line.id(), followers));
            out.add(v);
        }
        return out;
    }

    private Map<String, Object> view(Line line, TradingSession session) {
        LocalDate day = line.day();
        Map<String, Object> v = view(line, session.accountLabel(), store.legs(day), store.events(day),
                session.chartLinePositions());
        v.put("followers", followerViews(line.id(), followers(day)));
        return v;
    }

    private List<ChartLineStore.Follower> followers(LocalDate day) {
        try {
            return store.followers(day);
        } catch (RuntimeException e) {
            return List.of();                 // the lines still show; the follower list is a read beside them
        }
    }

    static List<Map<String, Object>> followerViews(long lineId, List<ChartLineStore.Follower> followers) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ChartLineStore.Follower f : followers) {
            if (f.lineId() != lineId) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("account", f.account());
            m.put("mode", f.mode());
            m.put("state", f.state());
            m.put("refusal", f.refusal());
            m.put("position", f.position());
            m.put("open", f.quantityOpen());
            m.put("exitReason", f.exitReason());
            m.put("net", f.net());
            out.add(m);
        }
        return out;
    }

    /**
     * One line as the chart-order panel reads it: {@code status} is the model's (PAPER-1's) leg once the line fired, so
     * the panel shows the trade like a chart order; {@code lineStatus} and {@code legs} carry the rest.
     */
    static Map<String, Object> view(Line line, String model, List<ChartLineStore.Leg> legs,
                                    List<ChartLineStore.Event> events, Map<Long, ManagedPosition> held) {
        List<ChartLineStore.Leg> mine = legs.stream().filter(g -> g.lineId() == line.id()).toList();
        ChartLineStore.Leg modelLeg = mine.stream().filter(g -> model.equals(g.label()))
                .reduce((a, b) -> b).orElse(null);                         // the latest session of the model
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", line.id());
        m.put("underlying", line.underlying());
        m.put("side", line.side());
        m.put("kind", line.kind().name());
        m.put("entry", line.entry());
        m.put("stop", line.stop());
        m.put("target", line.target());
        m.put("buffer", line.buffer());
        m.put("noChase", line.noChase());
        m.put("lots", line.lots());
        m.put("validUntil", line.validUntil().toString());
        // review 28 Nov 2026: a session still holding the line (SIGNAL-1, so the followers) keeps it working on the
        // panel (Exit now, stop and target draggable) after the model's own leg ended
        ChartLineStore.Leg working = mine.stream().filter(g -> ChartLineStore.LEG_WORKING.contains(g.status()))
                .reduce((a, b) -> b).orElse(null);
        ChartLineStore.Leg shown = modelLeg != null && ChartLineStore.LEG_WORKING.contains(modelLeg.status()) ? modelLeg
                : working != null ? working : modelLeg;
        String status = switch (line.status()) {
            case "FIRED", "DONE" -> shown != null ? shown.status() : line.status();
            default -> line.status();
        };
        m.put("status", status);
        m.put("lineStatus", line.status());
        m.put("mode", line.mode());
        m.put("reason", shown != null && shown != modelLeg ? shown.label() + " still holds it"
                : modelLeg != null && modelLeg.reason() != null ? modelLeg.reason() : line.reason());
        m.put("version", line.version());
        m.put("symbol", shown == null ? null : shown.symbol());
        m.put("strategy", ChartLineStore.STRATEGY);
        List<Map<String, Object>> legViews = new ArrayList<>();
        for (ChartLineStore.Leg g : mine) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("session", g.label());
            v.put("sessionId", g.sessionId());
            v.put("status", g.status());
            v.put("reason", g.reason());
            v.put("symbol", g.symbol());
            v.put("lots", g.lots());
            v.put("entry", g.entryPremium());
            v.put("exitReason", g.exitReason());
            v.put("net", g.net());
            legViews.add(v);
        }
        m.put("legs", legViews);
        List<Map<String, Object>> ev = new ArrayList<>();
        for (ChartLineStore.Event e : events) {
            if (e.lineId() != line.id()) {
                continue;
            }
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("at", e.at().atZone(MarketTime.IST).toLocalTime().withNano(0).toString());
            v.put("kind", e.kind());
            v.put("actor", e.actor());
            v.put("index", e.index());
            v.put("detail", e.detail());
            ev.add(v);
        }
        m.put("events", ev);
        ManagedPosition p = held.get(line.id());
        if (p != null && p.boughtQuantity() > 0) {
            Map<String, Object> position = new LinkedHashMap<>();
            position.put("open", p.quantity());
            position.put("entry", p.averageCost());
            position.put("status", p.state().name());
            position.put("exit_reason", p.exitReason());
            position.put("gross", finite(p.net() + p.costs()));
            position.put("charges", finite(p.costs()));
            m.put("position", position);
        } else if (modelLeg != null && modelLeg.entryPremium() != null) {
            Map<String, Object> position = new LinkedHashMap<>();
            position.put("open", 0);
            position.put("entry", modelLeg.entryPremium());
            position.put("status", modelLeg.status());
            position.put("exit_reason", modelLeg.exitReason());
            position.put("gross", modelLeg.net());                          // net of costs, as stored at the close
            position.put("charges", 0.0);
            m.put("position", position);
        }
        return m;
    }

    private static Double finite(double v) {
        return Double.isFinite(v) ? v : null;
    }
}
