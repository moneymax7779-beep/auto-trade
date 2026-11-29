package com.autotrade.trading;

import java.security.Principal;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * {@code GET /api/me}: who the UI is signed in as. With {@code autotrade.auth.mode=none} it is the single configured
 * execution user and the system controls are open (as before); with {@code oidc} it is the Keycloak user, and
 * {@code operator} says whether they hold the realm role for the PAPER system controls (kill, stop, exit-all), and
 * {@code fullView} whether they see the index pages with all their panels (their own {@link MemberView} setting).
 */
@RestController
class MeController {

    private final AuthProperties auth;
    private final String defaultUser;
    private final org.springframework.beans.factory.ObjectProvider<MemberView> memberView;

    MeController(AuthProperties auth, @Value("${autotrade.ui.execution-user:local-owner}") String defaultUser,
                 org.springframework.beans.factory.ObjectProvider<MemberView> memberView) {
        this.auth = auth;
        this.defaultUser = defaultUser;
        this.memberView = memberView;
    }

    @GetMapping("/api/me")
    Map<String, Object> me(Principal principal) {
        if (!auth.oidc()) {
            return Map.of("mode", "none", "user", defaultUser, "operator", true, "fullView", true, "logout", false);
        }
        boolean operator = !auth.member(principal);
        // fullView: the index pages with all their panels (the owner always; a member while the owner has turned their own
        // switch on, 28 Nov 2026, per trader since 29 Nov 2026)
        boolean fullView = memberView.getIfAvailable(() -> MemberView.fixed(false)).fullView(auth, principal);
        return Map.of("mode", "oidc", "user", principal == null ? "" : principal.getName(), "operator", operator,
                "fullView", fullView, "logout", true);
    }
}
