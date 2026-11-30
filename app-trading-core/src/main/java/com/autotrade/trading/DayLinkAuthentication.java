package com.autotrade.trading;

import java.time.Instant;
import java.util.List;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * A sign-in from a Telegram day link (plan docs/plans/2026-11-30-trader-day-link-plan.md, P1a): the person's Keycloak
 * name (the same name a full sign-in has, so their accounts, roles and settings are theirs), the authority
 * {@value #AUTHORITY} only (never the operator role), the link's row ({@code acct.day_link.id}) and when the session ends.
 * What it may reach is {@link com.autotrade.execution.DayLinkScope}; {@link DayLinkGuard} enforces it and its end.
 */
public final class DayLinkAuthentication extends AbstractAuthenticationToken {

    private static final long serialVersionUID = 1L;

    /** The only authority a link session has. */
    public static final String AUTHORITY = "ROLE_DAY_LINK";

    private final String subject;
    private final long linkId;
    private final Instant endsAt;

    public DayLinkAuthentication(String subject, long linkId, Instant endsAt) {
        super(List.of(new SimpleGrantedAuthority(AUTHORITY)));
        this.subject = subject;
        this.linkId = linkId;
        this.endsAt = endsAt;
        setAuthenticated(true);
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return subject;
    }

    @Override
    public String getName() {
        return subject;
    }

    public long linkId() {
        return linkId;
    }

    public Instant endsAt() {
        return endsAt;
    }
}
