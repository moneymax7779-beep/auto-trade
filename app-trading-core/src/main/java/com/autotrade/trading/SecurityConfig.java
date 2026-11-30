package com.autotrade.trading;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import com.autotrade.trading.activity.ActivityRecorder;
import com.autotrade.trading.activity.ActivityWeb;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;
import org.springframework.security.web.authentication.SavedRequestAwareAuthenticationSuccessHandler;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.client.web.HttpSessionOAuth2AuthorizedClientRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.savedrequest.HttpSessionRequestCache;
import org.springframework.security.web.util.matcher.RequestMatcher;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Per-user logins (user 24 Oct 2026: "start per-user logins with Keycloak").
 * <ul>
 *   <li>{@code autotrade.auth.mode=none} (default): no login in the app; every request passes, as before (the site's own
 *       gate is in front).</li>
 *   <li>{@code autotrade.auth.mode=oidc}: Keycloak sign-in (authorization code with PKCE, this service as a confidential
 *       client) on every page and API except health and the login flow itself. A script's API call without a session
 *       gets 401 with {@value #SIGN_IN_HEADER} (the UI then reloads the page, which signs in again); a page, or an API
 *       link opened in a browser (the daily Kite login link, Zerodha's redirect back), goes to the Keycloak sign-in and
 *       comes back to it afterwards. Every API except {@link #MEMBER_APIS} needs the realm role {@code operator}
 *       (the owner) except {@link #MEMBER_CHART_GETS}: a family member signed in without it reaches their own accounts and the
 *       index chart pages. A sign-in lasts at most {@code autotrade.auth.max-session} (default 12 h, Keycloak's own
 *       maximum), however busy the page is, so disabling a user or removing a role in Keycloak takes effect by then.
 *       The signed-in user's name is who acts on the execution API ({@link ExecutionProxyController}); what they may see
 *       and do there is decided by their tenant roles.</li>
 * </ul>
 * One chain, chosen by {@link AuthProperties#oidc()}, so the chain and every other reader of the mode always agree
 * (code review 24 Oct 2026). CSRF tokens are not used: the UI is a script that sends JSON, and {@link SameOriginFilter}
 * refuses state-changing requests from another site; the session cookie is SameSite=Lax.
 * <p>
 * The browser reaches Keycloak at its public address; this service reaches it inside the host network (tokens, keys,
 * user info), so no request of ours passes the site's password gate. The client registration is built here, not
 * discovered, so the ID token's issuer is still checked against the public realm address.
 */
@Configuration
class SecurityConfig {

    /** On a 401 from the sign-in check (not from anything behind it): the UI reloads the page to sign in again. */
    static final String SIGN_IN_HEADER = "X-Autotrade-Sign-In";

    /** The PAPER system controls on trading-core's own API. */
    private static final String[] OPERATOR_POSTS = {"/api/kill", "/api/kill/release", "/api/stop", "/api/exit-all",
            "/api/replay-control"};

    /**
     * What a signed-in user without the operator role reaches (29 Oct 2026, family members): who they are, and the
     * execution API, which scopes every call to their tenants.
     */
    static final String[] MEMBER_APIS = {"/api/me", "/api/execution", "/api/execution/**",
            "/api/client-errors",    // mobile phase 5: everyone signed in may report their own page's errors
            "/api/presence"};   // user activity (23 Nov 2026): each page's beat; who signed in where is the owner's only
                                // (user 23 Nov 2026: "show all the user logging to owner only"): /api/me/devices too

    /**
     * And, read-only, what the NIFTY / SENSEX / BANKNIFTY chart pages read for a member: the live status (trimmed to the
     * session and its trades, {@link TradingController#MEMBER_STATUS}), the session list and one session's positions, the
     * index and futures volume ({@link SurgeController#chartOnly}), the pushed price and the days that can be shown.
     * User, 10 Nov 2026: "Other than Owner, all other accounts ... should only see the chart and trades, nothing more":
     * the day context, levels, OI tape, PCR, premium, max pain, auction, alerts, cues, equity, ma-cross structure and a
     * session's last decisions and refusals (the Overview and the index pages' panels until then) are the operator's
     * again, with a session's decisions and orders, research, replay, config and every POST.
     */
    /** Mobile phase 4: what an installed app's browser loads before (and without) a sign-in. */
    static final String[] PWA_FILES = {"/manifest.json", "/sw.js", "/icons/*",
            // 23 Nov 2026: the built code (content-hashed file names): the worker fetches it after a deploy, often while the
            // session is gone (a restart ends it); sent to sign in, the sign-in returned to a .js file, and the worker
            // could keep the sign-in page under the code's name
            "/assets/*"};

    static final String[] MEMBER_CHART_GETS = {"/api/status", "/api/sessions", "/api/sessions/*/positions", "/api/surges",
            "/api/live/ticks", "/api/oi-tape/days"};

    /**
     * And, for a member the owner's switch is on for ({@link MemberView}, per trader), what the index pages' other panels read (user
     * 28 Nov 2026: "users should only see the index pages with all their panels"): day context, levels,
     * max pain, closing auction, OI tape and strike ladder, PCR, premium, ma-cross structure and, for a session the index
     * page shows ({@link MemberSessions}), its strategies' end states, trade context and minute inspector. Nothing of the
     * Overview, Sessions, Performance, Research, Replay or Config pages, no write, and not the operational alerts or the
     * replay controls (review 28 Nov 2026: the alerts carry infrastructure state and every message sent).
     */
    static final String[] FULL_VIEW_GETS = {"/api/day-context", "/api/levels", "/api/close-auction", "/api/oi-tape",
            "/api/oi-tape/strikes", "/api/oi-tape/max-pain", "/api/pcr", "/api/premium", "/api/structure",
            "/api/sessions/*/last-decisions", "/api/sessions/*/trade-context", "/api/sessions/*/at",
            "/api/sessions/*/structure", "/api/sessions/*/premium",
            // the live set's chart lines, read-only (plan 2026-11-28 section 8); arm, move, cancel and exit stay operator-only
            "/api/chart-lines", "/api/chart-lines/chart-orders"};

    @Bean
    SecurityFilterChain securityChain(HttpSecurity http, AuthProperties auth,
                                      org.springframework.beans.factory.ObjectProvider<ActivityWeb> activityWeb,
                                      org.springframework.beans.factory.ObjectProvider<MemberView> memberView,
                                      org.springframework.beans.factory.ObjectProvider<MemberSessions> memberSessions,
                                      org.springframework.beans.factory.ObjectProvider<DayLinkSessions> dayLinks) throws Exception {
        // user activity (23 Nov 2026); off where no recorder is configured (the web slice tests)
        ActivityWeb activity = activityWeb.getIfAvailable(() -> new ActivityWeb(ActivityRecorder.disabled(),
                new com.autotrade.trading.activity.ClientAddress(null)));
        http.csrf(c -> c.disable()).httpBasic(b -> b.disable()).formLogin(f -> f.disable());
        if (!auth.oidc()) {
            return http.authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
        ClientRegistrationRepository registrations = registrations(auth);
        OidcClientInitiatedLogoutSuccessHandler logout = new OidcClientInitiatedLogoutSuccessHandler(registrations);
        logout.setPostLogoutRedirectUri("{baseUrl}/");
        // Only what a person opened in a browser is returned to after sign-in, never a script's API call, a file or a
        // background fetch (23 Nov 2026: a worker's fetch of /assets/index-*.js was returned to after sign-in)
        HttpSessionRequestCache returnTo = new HttpSessionRequestCache();
        returnTo.setRequestMatcher(SecurityConfig::pageRequest);
        AuthenticationEntryPoint signInAgain = (request, response, e) -> {
            response.setHeader(SIGN_IN_HEADER, "required");
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
        };
        RequestMatcher scripts = SecurityConfig::scriptCall;
        AuthenticationSuccessHandler signedIn = recordThenReturn(activity, returnTo);
        return http
                .authorizeHttpRequests(a -> a
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/login/**", "/oauth2/**", "/error")
                        .permitAll()
                        // mobile phase 4: the browser fetches these without the session (manifest, worker, icons): static,
                        // nothing about anyone; the worker itself passes every /api/** call through to this chain
                        .requestMatchers(HttpMethod.GET, PWA_FILES).permitAll()
                        // the Telegram day link (plan 2026-11-30 P1a): its page (uses nothing) and its Continue button
                        .requestMatchers(HttpMethod.GET, "/day-link").permitAll()
                        .requestMatchers(HttpMethod.POST, "/day-link").permitAll()
                        .requestMatchers(HttpMethod.POST, OPERATOR_POSTS).hasAuthority(auth.operatorAuthority())
                        .requestMatchers(MEMBER_APIS).authenticated()
                        .requestMatchers(HttpMethod.GET, MEMBER_CHART_GETS).authenticated()
                        // the owner's switch (28 Nov 2026, per trader 29 Nov): a member it is on for reads the index pages' panels too
                        .requestMatchers(HttpMethod.GET, FULL_VIEW_GETS)
                        .access(operatorOrFullView(auth.operatorAuthority(), memberView.getIfAvailable(() -> MemberView.fixed(false))))
                        .requestMatchers("/api/**", "/actuator/**").hasAuthority(auth.operatorAuthority())
                        .anyRequest().authenticated())
                .oauth2Login(o -> o.clientRegistrationRepository(registrations)
                        .authorizedClientRepository(new HttpSessionOAuth2AuthorizedClientRepository())
                        .userInfoEndpoint(u -> u.oidcUserService(rolesFromClaims()))
                        .successHandler(signedIn))
                .requestCache(c -> c.requestCache(returnTo))
                .logout(l -> l.addLogoutHandler((request, response, authentication) ->
                                activity.ended(authentication, ActivityRecorder.EndReason.LOGOUT))
                        .logoutSuccessHandler(logout))
                .exceptionHandling(e -> e.defaultAuthenticationEntryPointFor(signInAgain, scripts))
                // a day-link session: ended when revoked or over, and kept to DayLinkScope (plan 2026-11-30 P1a)
                .addFilterBefore(new DayLinkGuard(dayLinks.getIfAvailable()), AuthorizationFilter.class)
                .addFilterBefore(new MaxSessionAge(auth.maxSession(), Clock.systemUTC(),
                        a -> activity.ended(a, ActivityRecorder.EndReason.MAX_AGE)), AuthorizationFilter.class)
                .addFilterAfter(activity.seenFilter(), AuthorizationFilter.class)
                // a member reads one session's data only for a session the index pages show (28 Nov 2026)
                .addFilterAfter(MemberSessions.filter(auth, sessionShown(memberSessions)), AuthorizationFilter.class)
                .build();
    }

    /** Where no {@link MemberSessions} is configured (the web slice tests without one): no session is a member's. */
    static java.util.function.LongPredicate sessionShown(
            org.springframework.beans.factory.ObjectProvider<MemberSessions> sessions) {
        MemberSessions s = sessions.getIfAvailable();
        return s == null ? id -> false : s::shown;
    }

    /**
     * A read on the index pages' panels: the operator always; any other signed-in user only while the owner's switch for that
     * user is on ({@link MemberView}, per trader). Anonymous never.
     */
    static org.springframework.security.authorization.AuthorizationManager<
            org.springframework.security.web.access.intercept.RequestAuthorizationContext> operatorOrFullView(
            String operatorAuthority, MemberView view) {
        return (authentication, context) -> {
            Authentication a = authentication.get();
            boolean signedIn = a != null && a.isAuthenticated()
                    && !(a instanceof org.springframework.security.authentication.AnonymousAuthenticationToken);
            boolean operator = signedIn && a.getAuthorities().stream().anyMatch(g -> operatorAuthority.equals(g.getAuthority()));
            // the member's own setting (per trader, 29 Nov 2026): one trader turned on lets no other trader in
            return new org.springframework.security.authorization.AuthorizationDecision(operator
                    || (signedIn && view.fullView(a.getName())));
        };
    }

    /**
     * User activity (23 Nov 2026): at a sign-in, record it, then return to the page that asked for it exactly as the
     * default handler did (the saved request, else "/").
     */
    static AuthenticationSuccessHandler recordThenReturn(ActivityWeb activity, org.springframework.security.web.savedrequest.RequestCache cache) {
        SavedRequestAwareAuthenticationSuccessHandler back = new SavedRequestAwareAuthenticationSuccessHandler();
        back.setRequestCache(cache);
        return (request, response, authentication) -> {
            activity.signedIn(request, authentication);
            back.onAuthenticationSuccess(request, response, authentication);
        };
    }

    /** An API call from a script (the UI's fetch, curl), not a page or link a person opened in a browser. */
    /**
     * A page a person opened (the one to return to after sign-in): a GET that is not a script's API call, not a file (a
     * last path segment with an extension: code, icons, the manifest, the worker), and, when the browser says how it
     * fetched (Sec-Fetch-Mode), a navigation.
     */
    static boolean pageRequest(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod()) || scriptCall(request)) {
            return false;
        }
        String path = request.getRequestURI();
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (path.startsWith("/assets/") || last.contains(".")) {
            return false;
        }
        String mode = request.getHeader("Sec-Fetch-Mode");
        return mode == null || "navigate".equals(mode);
    }

    static boolean scriptCall(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return request.getRequestURI().startsWith("/api/") && (accept == null || !accept.contains("text/html"));
    }

    static ClientRegistrationRepository registrations(AuthProperties auth) {
        if (auth.publicBase() == null || auth.clientSecret() == null || auth.clientSecret().isBlank()) {
            throw new IllegalStateException("autotrade.auth.mode=oidc needs autotrade.auth.public-base and the client secret");
        }
        ClientRegistration keycloak = ClientRegistration.withRegistrationId("keycloak")
                .clientId(auth.clientId())
                .clientSecret(auth.clientSecret())
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                .scope("openid", "profile")
                .authorizationUri(auth.publicRealm() + "/protocol/openid-connect/auth")
                .tokenUri(auth.internalRealm() + "/protocol/openid-connect/token")
                .jwkSetUri(auth.internalRealm() + "/protocol/openid-connect/certs")
                .userInfoUri(auth.internalRealm() + "/protocol/openid-connect/userinfo")
                .userNameAttributeName("preferred_username")
                .issuerUri(auth.publicRealm())
                .providerConfigurationMetadata(Map.of("end_session_endpoint",
                        auth.publicRealm() + "/protocol/openid-connect/logout"))
                .clientName("autotrade")
                .clientSettings(ClientRegistration.ClientSettings.builder().requireProofKey(true).build())  // PKCE (S256)
                .build();
        return new InMemoryClientRegistrationRepository(keycloak);
    }

    /** Keycloak's realm roles (claim {@code roles}, added by the realm's mapper) as ROLE_ authorities. */
    static OAuth2UserService<OidcUserRequest, OidcUser> rolesFromClaims() {
        OidcUserService delegate = new OidcUserService();
        return request -> {
            OidcUser user = delegate.loadUser(request);
            return new DefaultOidcUser(authorities(user.getAuthorities(), user.getClaims().get("roles")), user.getIdToken(),
                    user.getUserInfo(), "preferred_username");
        };
    }

    static Collection<GrantedAuthority> authorities(Collection<? extends GrantedAuthority> base, Object roles) {
        List<GrantedAuthority> out = new ArrayList<>(base);
        if (roles instanceof Collection<?> list) {
            for (Object role : list) {
                if (role != null && !role.toString().isBlank()) {
                    out.add(new SimpleGrantedAuthority(AuthProperties.authority(role.toString())));
                }
            }
        }
        return out;
    }

    /**
     * Ends a sign-in older than the maximum (counted from Keycloak's auth_time): the UI polls every few seconds, so the
     * idle timeout alone would keep a browser signed in for ever and never re-check the user and roles in Keycloak.
     */
    static final class MaxSessionAge extends OncePerRequestFilter {
        private final Duration max;
        private final Clock clock;
        private final java.util.function.Consumer<Authentication> ended;

        MaxSessionAge(Duration max, Clock clock) {
            this(max, clock, a -> { });
        }

        /** {@code ended}: told of each sign-in ended here (user activity), before its session goes. */
        MaxSessionAge(Duration max, Clock clock, java.util.function.Consumer<Authentication> ended) {
            this.max = max;
            this.clock = clock;
            this.ended = ended;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            Authentication signedIn = SecurityContextHolder.getContext().getAuthentication();
            if (signedIn instanceof OAuth2AuthenticationToken token && token.getPrincipal() instanceof OidcUser user) {
                Instant since = user.getAuthenticatedAt() != null ? user.getAuthenticatedAt() : user.getIssuedAt();
                if (since == null || since.plus(max).isBefore(clock.instant())) {
                    ended.accept(signedIn);
                    HttpSession session = request.getSession(false);
                    if (session != null) {
                        session.invalidate();
                    }
                    SecurityContextHolder.clearContext();
                }
            }
            chain.doFilter(request, response);
        }
    }
}
