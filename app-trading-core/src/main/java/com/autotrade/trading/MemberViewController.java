package com.autotrade.trading;

import java.security.Principal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner's switch for each trader's view ({@link MemberView}, user 28 Nov 2026; per trader since 29 Nov 2026). Both
 * calls are the operator's: the security chain gives every other trading-core write to the operator role only, and the
 * read here too (a member learns their own setting from /api/me).
 * <ul>
 *   <li>{@code GET /api/member-view}: every trader the owner has set, each with their newest change; a trader not listed
 *       is off.</li>
 *   <li>{@code POST /api/member-view?member=<login>&fullView=true|false}: turns one trader on or off.</li>
 * </ul>
 */
@RestController
class MemberViewController {

    private final MemberView view;
    private final AuthProperties auth;

    MemberViewController(MemberView view, AuthProperties auth) {
        this.view = view;
        this.auth = auth;
    }

    @GetMapping("/api/member-view")
    Map<String, Object> current() {
        Map<String, Object> m = new LinkedHashMap<>();
        List<Map<String, Object>> members = view.all().stream().map(MemberView.State::asMap).toList();
        m.put("members", members);
        m.put("logins", auth.oidc());          // with mode none nobody but the owner signs in: the switch changes nothing
        return m;
    }

    @PostMapping("/api/member-view")
    ResponseEntity<Map<String, Object>> set(@RequestParam String member, @RequestParam boolean fullView,
                                            Principal principal) {
        if (MemberView.key(member) == null) {
            return ResponseEntity.badRequest().body(Map.of("error", "which trader? member is required"));
        }
        Map<String, Object> m = view.set(member, fullView, principal == null ? "local-owner" : principal.getName()).asMap();
        m.put("logins", auth.oidc());
        return ResponseEntity.ok(m);
    }
}
