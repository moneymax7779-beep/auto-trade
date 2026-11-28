package com.autotrade.trading;

import java.io.IOException;
import java.security.Principal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.sql.DataSource;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/**
 * The sessions a member may read one session's data of ({@code /api/sessions/{id}/...}): the live sessions the index pages
 * show (PAPER_LIVE, not the signal source or a shadow; the running live session has its row from its start). A replay, a
 * shadow, a research run or the signal source stays the owner's even with the owner's member switch on (user 28 Nov 2026:
 * "users should only see the index pages with all their panels"); asked for one, a member gets a 404.
 */
@Component
public class MemberSessions {

    /** The segment after /api/sessions/ in a session-scoped path (decoded), whatever it holds. */
    private static final Pattern SESSION_PATH = Pattern.compile("^/api/sessions/([^/]+)/.+$");
    /**
     * A session id as a member may write it: plain digits, at most 18 (a long). Review 28 Nov 2026: the controllers read
     * the id with Spring's number conversion, which also takes "+8", "0x8" and " 8"; checking only plain-digit paths let
     * those through to any session.
     */
    private static final Pattern PLAIN_ID = Pattern.compile("^[0-9]{1,18}$");
    private static final UrlPathHelper PATHS = new UrlPathHelper();

    private final JdbcTemplate jdbc;

    @Autowired
    MemberSessions(DataSource dataSource) {
        this(new JdbcTemplate(dataSource));
    }

    MemberSessions(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** True for a session a member's index page shows. */
    boolean shown(long id) {
        Boolean live = jdbc.queryForObject("select exists (select 1 from trade.session where id = ? and "
                + HistoryController.PRIMARY_LIVE + ")", Boolean.class, id);
        return Boolean.TRUE.equals(live);
    }

    /**
     * A member's request for another session's data ends here with a 404, as does any session segment that is not a plain
     * number; the owner's always passes. Runs after the authorization check, so it only sees what a member may reach.
     */
    static OncePerRequestFilter filter(AuthProperties auth, java.util.function.LongPredicate shown) {
        return new OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                    throws ServletException, IOException {
                Matcher m = SESSION_PATH.matcher(PATHS.getPathWithinApplication(request));   // decoded, as MVC reads it
                Principal who = SecurityContextHolder.getContext().getAuthentication();
                if (m.matches() && auth.member(who)
                        && (!PLAIN_ID.matcher(m.group(1)).matches() || !shown.test(Long.parseLong(m.group(1))))) {
                    response.sendError(HttpServletResponse.SC_NOT_FOUND);
                    return;
                }
                chain.doFilter(request, response);
            }
        };
    }
}
