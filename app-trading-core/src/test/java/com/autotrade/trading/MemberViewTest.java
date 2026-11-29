package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * User, 10 Nov 2026: "Other than Owner, all other accounts ... should only see the chart and trades, nothing more". A
 * member (signed in without the operator role) gets the status trimmed to the session and its trades, and the chart's
 * index and volume without the surges.
 */
class MemberViewTest {

    private static final AuthProperties OIDC = new AuthProperties("oidc", null, null, null, null, null, null, null);
    private static final AuthProperties NONE = new AuthProperties("none", null, null, null, null, null, null, null);
    private static final UsernamePasswordAuthenticationToken OPERATOR = new UsernamePasswordAuthenticationToken("satya", "x",
            List.of(new SimpleGrantedAuthority("ROLE_OPERATOR")));
    private static final UsernamePasswordAuthenticationToken MEMBER = new UsernamePasswordAuthenticationToken("demo", "x",
            List.of(new SimpleGrantedAuthority("OIDC_USER")));
    private static final UsernamePasswordAuthenticationToken RAVALI = new UsernamePasswordAuthenticationToken("ravali", "x",
            List.of(new SimpleGrantedAuthority("OIDC_USER")));

    @Test
    void aMemberIsSignedInWithoutTheOperatorRole() {
        assertThat(OIDC.member(MEMBER)).isTrue();
        assertThat(OIDC.member(null)).isTrue();
        assertThat(OIDC.member(OPERATOR)).isFalse();
        assertThat(NONE.member(MEMBER)).as("no login: the single owner").isFalse();
    }

    @Test
    void aMembersStatusHasTheSessionAndItsTradesOnly() {
        SessionRunner runner = mock(SessionRunner.class);
        TradingSession session = mock(TradingSession.class);
        Map<String, Object> full = new LinkedHashMap<>();
        for (String key : List.of("status", "session", "date", "mode", "lastEvent", "openPositions", "closedPositions",
                "strategy", "capital", "dayPnl", "killSwitches", "recentRejections", "dailyLossLimit", "account")) {
            full.put(key, key);
        }
        when(runner.current()).thenReturn(session);
        when(session.status()).thenReturn(full);
        when(runner.schedule()).thenReturn(Map.of("mode", "auto"));

        assertThat(new TradingController(runner, OIDC).status(MEMBER).getBody()).containsOnlyKeys(
                "status", "session", "date", "mode", "lastEvent", "openPositions", "closedPositions");
        assertThat(new TradingController(runner, OIDC).status(OPERATOR).getBody())
                .containsKeys("strategy", "capital", "killSwitches", "recentRejections", "schedule");
        assertThat(new TradingController(runner, NONE).status(null).getBody()).containsKeys("strategy", "schedule");
    }

    /** 28 Nov 2026: with the owner's switch on for them, a member reads the strategy states too; never the account. */
    @Test
    void withTheOwnersSwitchOnAMemberReadsTheStrategyStatesToo() {
        SessionRunner runner = mock(SessionRunner.class);
        TradingSession session = mock(TradingSession.class);
        Map<String, Object> full = new LinkedHashMap<>();
        for (String key : List.of("status", "session", "strategy", "capital", "killSwitches")) {
            full.put(key, key);
        }
        when(runner.current()).thenReturn(session);
        when(session.status()).thenReturn(full);
        when(runner.schedule()).thenReturn(Map.of("mode", "auto"));
        assertThat(new TradingController(runner, OIDC, MemberView.fixed(true)).status(MEMBER).getBody())
                .as("the index pages' strategy states, nothing of the account").containsOnlyKeys("status", "session", "strategy");
        assertThat(new TradingController(runner, OIDC, MemberView.fixed(true)).status(OPERATOR).getBody())
                .containsKeys("strategy", "capital", "killSwitches", "schedule");
        assertThat(new TradingController(runner, OIDC, MemberView.fixed(false)).status(MEMBER).getBody())
                .doesNotContainKeys("strategy", "capital", "killSwitches", "schedule");
        assertThat(MemberView.fixed(true).restricted(OIDC, MEMBER)).isFalse();
        assertThat(MemberView.fixed(false).restricted(NONE, MEMBER)).as("no login: the single owner").isFalse();
    }

    /** User 29 Nov 2026: "This flag has to be specific to a trader, should not be global". */
    @Test
    void theSwitchIsEachTradersOwn() {
        SessionRunner runner = mock(SessionRunner.class);
        TradingSession session = mock(TradingSession.class);
        Map<String, Object> full = new LinkedHashMap<>();
        for (String key : List.of("status", "session", "strategy", "capital")) {
            full.put(key, key);
        }
        when(runner.current()).thenReturn(session);
        when(session.status()).thenReturn(full);
        when(runner.schedule()).thenReturn(Map.of("mode", "auto"));
        MemberView onlyRavali = MemberView.fixed("Ravali");
        TradingController trading = new TradingController(runner, OIDC, onlyRavali);
        assertThat(trading.status(RAVALI).getBody()).containsOnlyKeys("status", "session", "strategy");
        assertThat(trading.status(MEMBER).getBody()).containsOnlyKeys("status", "session");
        assertThat(onlyRavali.restricted(OIDC, RAVALI)).isFalse();
        assertThat(onlyRavali.restricted(OIDC, MEMBER)).isTrue();
        assertThat(onlyRavali.restricted(OIDC, OPERATOR)).as("the owner always sees everything").isFalse();
        assertThat(onlyRavali.restricted(OIDC, null)).as("nobody named: off").isTrue();
        assertThat(onlyRavali.restricted(NONE, MEMBER)).as("no login: the single owner").isFalse();
        assertThat(MemberView.key("  Ravali ")).isEqualTo("ravali");
        assertThat(MemberView.key(" ")).isNull();
    }

    @Test
    void aMembersChartHasTheIndexAndVolumeWithoutSurges() {
        Map<String, Object> full = Map.of("underlying", "NIFTY", "index", List.of(List.of("09:15", 22300.0)),
                "volume", List.of(List.of("09:15", 1000, 800.0)), "surges", List.of(Map.of("t", "09:16")),
                "futuresExpiry", "2026-11-25", "optionsExpiry", "2026-11-11", "historyAvailable", false);
        Map<String, Object> chart = SurgeController.chartOnly(full);
        assertThat(chart).containsOnlyKeys("underlying", "index", "volume", "surges");
        assertThat(chart.get("surges")).isEqualTo(List.of());
        assertThat(chart.get("index")).isEqualTo(full.get("index"));
        assertThat(chart.get("volume")).isEqualTo(full.get("volume"));
    }
}
