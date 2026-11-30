package com.autotrade.trading;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.autotrade.execution.DayLinkScope;

/**
 * Keeps a Telegram day-link session (plan 2026-11-30 P1a) inside its limits, before the authorization check:
 * <ul>
 *   <li>a session whose link was revoked or is past its end is dropped (signed out); the request goes on unsigned, so a
 *       page goes to the Keycloak sign-in and an API call gets 401;</li>
 *   <li>an API call outside {@link DayLinkScope} gets 403 (pages and the built files load: the UI shows such a session
 *       today's page only).</li>
 * </ul>
 * Without {@link DayLinkSessions} (no database) every link session is over (fails closed).
 */
final class DayLinkGuard extends OncePerRequestFilter {

    private final DayLinkSessions sessions;

    DayLinkGuard(DayLinkSessions sessions) {
        this.sessions = sessions;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        Authentication a = SecurityContextHolder.getContext().getAuthentication();
        if (a instanceof DayLinkAuthentication link) {
            if (sessions == null || !sessions.active(link.linkId())) {
                HttpSession session = request.getSession(false);
                if (session != null) {
                    session.invalidate();
                }
                SecurityContextHolder.clearContext();
            } else {
                String path = request.getRequestURI().substring(request.getContextPath().length());
                if (DayLinkScope.api(path) && !DayLinkScope.allowed(request.getMethod(), path)) {
                    response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                    response.setContentType("application/json");
                    response.getOutputStream().write(("{\"error\":\"sign in fully for this (a Telegram day-link session "
                            + "reaches today's page, the broker logins and the stop controls only)\"}")
                            .getBytes(StandardCharsets.UTF_8));
                    return;
                }
            }
        }
        chain.doFilter(request, response);
    }
}
