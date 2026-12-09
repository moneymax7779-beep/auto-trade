package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Trader day link (plan 2026-11-30 P1a): what a Telegram link session may reach, and nothing else. */
class DayLinkScopeTest {

    @Test
    void todaysPageBrokerLoginsAndStopControlsOnly() {
        assertThat(DayLinkScope.allowed("GET", "/api/me")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/day")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/day-plan")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/accounts/12/kite/login")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/kite/callback")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/upstox/callback")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/kotak/login")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/workspaces/3/today/mode")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/kill-switches")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/flatten")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/positions/99/exit")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/day-links/revoke")).isTrue();
        // user 9 Dec 2026: manual trading from a link session too
        assertThat(DayLinkScope.allowed("GET", "/api/execution/manual/accounts")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/accounts/12/manual")).isTrue();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/accounts/12/manual/auto-quote")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/manual/buy")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/manual/exit")).isTrue();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/chart-orders")).as("chart orders").isFalse();

        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/settings")).as("settings").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/live-strategies")).isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/ceilings")).as("the admin's ceilings").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/broker-apps/4/keys")).as("broker keys").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/kill-switches/4/release")).as("releasing loosens").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/workspaces/3/limits")).isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/day-links")).as("a link session sends no new link").isFalse();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/household")).isFalse();
        assertThat(DayLinkScope.allowed("GET", "/api/status")).as("the owner's pages").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/day")).as("the method counts").isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/12/day-plan/../settings")).isFalse();
        assertThat(DayLinkScope.allowed("POST", "/api/execution/accounts/%31/settings")).isFalse();
        assertThat(DayLinkScope.allowed("GET", "/api/execution/accounts/x/kite/login")).isFalse();
    }

    @Test
    void theSignatureCoversTheLinkSession() {
        assertThat(UserSignature.signedName("ravi", null)).isEqualTo("ravi");
        assertThat(UserSignature.signedName("ravi", "")).isEqualTo("ravi");
        assertThat(UserSignature.signedName("ravi", "42")).isEqualTo("ravi\nlink=42");
        assertThat(UserSignature.sign("s", "ravi", 1, "GET", "/api/execution/day", null))
                .isNotEqualTo(UserSignature.sign("s", UserSignature.signedName("ravi", "42"), 1, "GET", "/api/execution/day",
                        null));
    }
}
