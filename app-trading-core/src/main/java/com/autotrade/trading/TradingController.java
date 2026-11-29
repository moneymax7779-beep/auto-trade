package com.autotrade.trading;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Operator API, bound to loopback only (server.address) until authentication arrives in Phase 5.
 * Kill switches block new entries and adds; exit-all closes every position.
 */
@RestController
@RequestMapping("/api")
class TradingController {

    /**
     * What a member's index chart reads from the status (user, 10 Nov 2026: members see the chart and the trades only):
     * the session, its day and clock, and its open and closed trades; not the strategies' states, capital, limits, kill
     * switches, refusals or the schedule.
     */
    static final List<String> MEMBER_STATUS = List.of("status", "session", "date", "mode", "lastEvent", "openPositions",
            "closedPositions");
    /**
     * With the owner's member switch on (28 Nov 2026): the index pages' strategy states too, nothing of the account
     * (capital, loss limits, kill switches, refusals, feed, events), which is the Overview's (review 28 Nov 2026).
     */
    static final List<String> MEMBER_FULL_VIEW_STATUS = List.of("status", "session", "date", "mode", "lastEvent",
            "openPositions", "closedPositions", "strategy");

    private final SessionRunner runner;
    private final AuthProperties auth;
    private final MemberView memberView;

    TradingController(SessionRunner runner, AuthProperties auth) {
        this(runner, auth, MemberView.fixed(false));
    }

    /** @param memberView the owner's switch, per trader: a member it is on for reads the strategy states too (28/29 Nov 2026) */
    @org.springframework.beans.factory.annotation.Autowired
    TradingController(SessionRunner runner, AuthProperties auth, MemberView memberView) {
        this.runner = runner;
        this.auth = auth;
        this.memberView = memberView;
    }

    @GetMapping("/status")
    ResponseEntity<Map<String, Object>> status(Principal principal) {
        TradingSession session = runner.current();
        Map<String, Object> status = new LinkedHashMap<>();
        if (session == null) {
            status.put("status", "NO_SESSION");
        } else {
            status.putAll(session.status());
        }
        if (runner.replayRestart() != null) {
            status.put("replayRestart", runner.replayRestart());       // the replay bar's Restart, while it loads or failed
        }
        status.put("schedule", runner.schedule());
        if (auth.member(principal)) {
            status.keySet().retainAll(memberView.fullView(auth, principal) ? MEMBER_FULL_VIEW_STATUS : MEMBER_STATUS);
        }
        return ResponseEntity.ok(status);
    }

    /**
     * The engine's own open positions (admin exit desk, user 20 Nov 2026, phase A): every live session running now (PAPER-1
     * and the signal source SIGNAL-1 alongside it), each with its account, day, status and open positions, read-only
     * (no per-position engine exit yet: phase C). Replays are left out. Operator only (SecurityConfig: /api/**).
     */
    @GetMapping("/sessions/open-positions")
    List<Map<String, Object>> openPositions() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (TradingSession session : runner.sessions()) {
            Map<String, Object> status = session.status();
            if (!"PAPER_LIVE".equals(String.valueOf(status.get("mode")))) {
                continue;                                   // a replay's positions are not money anyone holds
            }
            Map<String, Object> s = new LinkedHashMap<>();
            for (String key : List.of("session", "account", "mode", "date", "status", "lastEvent", "signalSource")) {
                s.put(key, status.get(key));
            }
            // review 23 Nov 2026: the desk shows a session whose new entries are stopped (GLOBAL), with its Resume
            s.put("killSwitches", status.getOrDefault("killSwitches", java.util.Set.of()));
            s.put("positions", status.getOrDefault("openPositions", List.of()));
            out.add(s);
        }
        return out;
    }

    @GetMapping("/orders")
    ResponseEntity<List<Map<String, Object>>> orders() {
        TradingSession session = runner.current();
        return session == null ? ResponseEntity.ok(List.of()) : ResponseEntity.ok(session.orders());
    }

    @PostMapping("/kill")
    ResponseEntity<Map<String, Object>> kill(@RequestParam(defaultValue = "GLOBAL") String scope,
                                             @RequestParam(defaultValue = "operator") String reason,
                                             java.security.Principal principal) {
        TradingSession session = runner.current();
        if (session == null) {
            return ResponseEntity.status(409).body(Map.of("error", "no session"));
        }
        session.engageKillSwitch(scope, reason, principal == null ? null : principal.getName());   // the signed-in user
        return ResponseEntity.ok(session.status());
    }

    /**
     * Releases a kill switch: {@code scope} ALL (the UI) releases every engaged switch, e.g. ACCOUNT:PAPER-1 set by
     * the daily loss limit; a scope that is not engaged is a 409, never a silent no-op. Note: a daily-loss switch
     * engages again at the next entry while the day's loss is still beyond the limit.
     */
    @PostMapping("/kill/release")
    ResponseEntity<Map<String, Object>> release(@RequestParam(defaultValue = "ALL") String scope,
                                                java.security.Principal principal) {
        TradingSession session = runner.current();
        if (session == null) {
            return ResponseEntity.status(409).body(Map.of("error", "no session"));
        }
        TradingSession.Release release = session.releaseKillSwitch(scope, principal == null ? null : principal.getName());
        if (release.released().isEmpty()) {
            String error = release.refused() != null ? release.refused() : "no engaged kill switch for scope " + scope;
            return ResponseEntity.status(409).body(Map.of("error", error,
                    "engaged", session.status().getOrDefault("killSwitches", java.util.List.of())));
        }
        return ResponseEntity.ok(session.status());
    }

    /** Closes every position, then stops the session (the service keeps serving status). */
    @PostMapping("/stop")
    ResponseEntity<Map<String, Object>> stop() {
        TradingSession session = runner.current();
        if (session == null) {
            return ResponseEntity.status(409).body(Map.of("error", "no session"));
        }
        session.exitAll("OPERATOR_STOP");
        session.stop();
        return ResponseEntity.ok(session.status());
    }

    /** A paced replay's pause / speed state (409 when no paced replay runs). */
    @GetMapping("/replay-control")
    ResponseEntity<Map<String, Object>> replayControl() {
        TradingSession session = runner.current();
        if (session == null || !"PAPER_REPLAY".equals(String.valueOf(session.status().get("mode")))) {
            return ResponseEntity.status(409).body(Map.of("error", "no replay running"));
        }
        if (!"RUNNING".equals(session.runState())) {    // 15 Nov 2026: a finished replay answered "runs unpaced"
            return ResponseEntity.status(409).body(Map.of("error", "the replay has finished (" + session.runState() + ")"));
        }
        if (!runner.replayControl().attached()) {       // an unpaced replay has no clock to pause or re-pace
            return ResponseEntity.status(409).body(Map.of("error", "this replay runs unpaced (speed 0): start it with a speed to control it"));
        }
        return ResponseEntity.ok(runner.replayControl().state());
    }

    /**
     * Controls a paced replay (user, 5 Nov 2026): {@code pause}, {@code resume}, {@code speed} ({@code value} market
     * seconds per second), {@code until} (run on, pause at {@code time} HH:mm[:ss] IST), {@code next-entry},
     * {@code next-exit} (optionally {@code symbol}: that contract's exit) and {@code next-trade}: run on and pause after
     * that fill. A pause stops before the next market event, so what is shown is the state at that moment.
     */
    @PostMapping("/replay-control")
    ResponseEntity<Map<String, Object>> replayControl(@RequestParam String action, @RequestParam(required = false) Double value,
                                                      @RequestParam(required = false) String time,
                                                      @RequestParam(required = false) String symbol) {
        if ("restart".equals(action)) {                  // 15 Nov 2026: works on a finished replay too
            try {
                return ResponseEntity.accepted().body(Map.of("restart", runner.restartReplay()));
            } catch (IllegalStateException e) {
                return ResponseEntity.status(409).body(Map.of("error", String.valueOf(e.getMessage())));
            }
        }
        TradingSession session = runner.current();
        if (session == null || !"PAPER_REPLAY".equals(String.valueOf(session.status().get("mode")))) {
            return ResponseEntity.status(409).body(Map.of("error", "no replay running"));
        }
        if (!"RUNNING".equals(session.runState())) {    // 15 Nov 2026: a finished replay answered "runs unpaced"
            return ResponseEntity.status(409).body(Map.of("error", "the replay has finished (" + session.runState() + ")"));
        }
        if (!runner.replayControl().attached()) {       // an unpaced replay has no clock to pause or re-pace
            return ResponseEntity.status(409).body(Map.of("error", "this replay runs unpaced (speed 0): start it with a speed to control it"));
        }
        com.autotrade.md.live.ReplayControl c = runner.replayControl();
        switch (action) {
            case "pause" -> c.pause();
            case "resume" -> c.resume();
            case "speed" -> {
                if (value == null || !(value > 0) || value > 1000) {
                    return ResponseEntity.badRequest().body(Map.of("error", "value: market seconds per second, 0-1000"));
                }
                c.speed(value);
            }
            case "until" -> {
                java.time.LocalDate day = java.time.LocalDate.parse(String.valueOf(session.status().get("date")));
                java.time.LocalTime at;
                try {
                    at = java.time.LocalTime.parse(time == null ? "" : time);
                } catch (java.time.format.DateTimeParseException e) {
                    return ResponseEntity.badRequest().body(Map.of("error", "time: HH:mm or HH:mm:ss"));
                }
                c.pauseAt(day.atTime(at).atZone(com.autotrade.core.time.MarketTime.IST).toInstant());
                c.resume();
            }
            case "next-entry", "next-exit", "next-trade" -> {
                c.pauseOn(switch (action) {
                    case "next-entry" -> com.autotrade.md.live.ReplayControl.PauseOn.ENTRY;
                    case "next-exit" -> com.autotrade.md.live.ReplayControl.PauseOn.EXIT;
                    default -> com.autotrade.md.live.ReplayControl.PauseOn.TRADE;
                }, symbol);
                c.resume();
            }
            default -> {
                return ResponseEntity.badRequest().body(Map.of("error", "action: pause, resume, speed, until, next-entry, "
                        + "next-exit, next-trade"));
            }
        }
        return ResponseEntity.ok(c.state());
    }

    @PostMapping("/exit-all")
    ResponseEntity<Map<String, Object>> exitAll(@RequestParam(defaultValue = "OPERATOR") String reason) {
        TradingSession session = runner.current();
        if (session == null) {
            return ResponseEntity.status(409).body(Map.of("error", "no session"));
        }
        session.exitAll(reason);
        return ResponseEntity.ok(session.status());
    }
}
