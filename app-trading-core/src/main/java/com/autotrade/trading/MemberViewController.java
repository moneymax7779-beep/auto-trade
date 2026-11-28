package com.autotrade.trading;

import java.security.Principal;
import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The owner's switch for the members' view ({@link MemberView}, user 28 Nov 2026). Both calls are the operator's: the
 * security chain gives every other trading-core write to the operator role only, and the read here too while the switch is
 * off (a member learns it from /api/me).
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
        Map<String, Object> m = view.current().asMap();
        m.put("logins", auth.oidc());          // with mode none nobody but the owner signs in: the switch changes nothing
        return m;
    }

    @PostMapping("/api/member-view")
    Map<String, Object> set(@RequestParam boolean fullView, Principal principal) {
        Map<String, Object> m = view.set(fullView, principal == null ? "local-owner" : principal.getName()).asMap();
        m.put("logins", auth.oidc());
        return m;
    }
}
