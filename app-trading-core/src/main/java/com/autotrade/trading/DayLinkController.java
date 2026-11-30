package com.autotrade.trading;

import java.nio.charset.StandardCharsets;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The Telegram day link's two steps (plan docs/plans/2026-11-30-trader-day-link-plan.md, P1a):
 * <ul>
 *   <li>{@code GET /day-link} (the token in the fragment, never sent): a page with a Continue button. It reads and uses
 *       nothing: Telegram's link fetcher, a browser's preloading or a security scanner that opens the link cannot spend
 *       it.</li>
 *   <li>{@code POST /day-link} (the button, same site only): uses the link once ({@link DayLinkSessions#redeem}), drops
 *       any earlier session, starts a new one (a new session id) signed in as the link's person with
 *       {@link DayLinkAuthentication}, and sends the browser to today's page, {@code /day}.</li>
 * </ul>
 * With {@code autotrade.auth.mode=none} there is no sign-in to make: the link still is used once, then the page opens.
 */
@RestController
class DayLinkController {

    private final AuthProperties auth;
    private final ObjectProvider<DayLinkSessions> sessions;
    private final HttpSessionSecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    DayLinkController(AuthProperties auth, ObjectProvider<DayLinkSessions> sessions) {
        this.auth = auth;
        this.sessions = sessions;
    }

    /**
     * The link's page. The token is in the address's fragment ({@code /day-link#TOKEN}), which the browser never sends:
     * it reaches no access log, Referer or link preview. The page's script copies it into the form; nothing is used until
     * Continue is pressed (once: the button is disabled after the first press).
     */
    @GetMapping("/day-link")
    ResponseEntity<String> page() {
        return html(HttpStatus.OK, "<h1>Today's trading page</h1><p>Continue to sign in for today with this one-time "
                + "link. It works once.</p><form id=\"f\" method=\"post\" action=\"/day-link\"><input type=\"hidden\" "
                + "name=\"token\" id=\"t\"><button id=\"b\" type=\"submit\" disabled style=\"font-size:1.2em;padding:"
                + ".7em 1.8em;min-height:48px\">Continue</button></form><p id=\"m\" style=\"color:#666;font-size:.9em\">Did "
                + "not ask for this? Close the page; nothing happens until you press Continue.</p><script>"
                + "var k=location.hash.slice(1);if(/^[A-Za-z0-9_-]{20,100}$/.test(k)){document.getElementById('t').value=k;"
                + "document.getElementById('b').disabled=false;}else{document.getElementById('m').textContent="
                + "'This link is not complete. Send /day to the auto-trade bot for a new one.';}"
                + "document.getElementById('f').addEventListener('submit',function(){document.getElementById('b')"
                + ".disabled=true;history.replaceState(null,'',location.pathname);});</script>");
    }

    @PostMapping(value = "/day-link", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    ResponseEntity<String> redeem(@RequestParam("token") String token, HttpServletRequest request,
                                  HttpServletResponse response) {
        String crossSite = SameOriginFilter.refusal(request.getHeader("Sec-Fetch-Site"), request.getHeader("Origin"),
                request.getHeader("Host"));
        if (crossSite != null) {
            return html(HttpStatus.FORBIDDEN, "<h1>Not allowed</h1><p>Open the link from Telegram and press Continue.</p>");
        }
        DayLinkSessions store = sessions.getIfAvailable();
        // pressed again (a double tap, Back then Continue) while already signed in by a link: go on to the page
        if (org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication()
                instanceof DayLinkAuthentication current && store != null && store.active(current.linkId())) {
            return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/day")
                    .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
        }
        DayLinkSessions.Redeemed r = store == null ? null : store.redeem(token,
                com.autotrade.trading.activity.ClientAddress.chain(request), request.getHeader("User-Agent"));
        if (r == null) {
            return html(HttpStatus.GONE, "<h1>This link has expired or was already used</h1><p>Send <b>/day</b> to the "
                    + "auto-trade bot for a new one, or sign in on the site.</p>");
        }
        if (auth.oidc()) {
            HttpSession old = request.getSession(false);
            if (old != null) {
                old.invalidate();                                   // never carry anything over into the link session
            }
            request.getSession(true);
            SecurityContext context = SecurityContextHolder.createEmptyContext();
            context.setAuthentication(new DayLinkAuthentication(r.subject(), r.linkId(), r.endsAt()));
            SecurityContextHolder.setContext(context);
            contexts.saveContext(context, request, response);
        }
        return ResponseEntity.status(HttpStatus.SEE_OTHER).header(HttpHeaders.LOCATION, "/day")
                .header(HttpHeaders.CACHE_CONTROL, "no-store").build();
    }

    private static ResponseEntity<String> html(HttpStatus status, String body) {
        return ResponseEntity.status(status).contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Referrer-Policy", "no-referrer")                   // the token never leaves in a Referer
                .header("X-Robots-Tag", "noindex")
                .body("<!doctype html><html><head><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width="
                        + "device-width,initial-scale=1\"><meta name=\"referrer\" content=\"no-referrer\"><title>auto-trade: today</title>"
                        + "</head><body style=\"font-family:sans-serif;max-width:32em;margin:3em auto;padding:0 1em\">"
                        + body + "</body></html>");
    }
}
