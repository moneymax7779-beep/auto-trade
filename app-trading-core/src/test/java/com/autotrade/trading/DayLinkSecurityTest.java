package com.autotrade.trading;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/**
 * Trader day link (plan 2026-11-30 P1a) in the UI's server: the link's page uses nothing; Continue uses it once and signs
 * the person in with a limited session that reaches only {@link com.autotrade.execution.DayLinkScope}, never the operator's
 * pages, and ends when the link is revoked.
 */
@SpringJUnitWebConfig(DayLinkSecurityTest.App.class)
@TestPropertySource(properties = {"autotrade.auth.mode=oidc", "autotrade.auth.public-base=http://localhost:8180/auth/",
        "autotrade.auth.client-secret=test-secret"})
class DayLinkSecurityTest {

    static final String TOKEN = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789_-abcd";
    static final AtomicInteger redeemed = new AtomicInteger();
    static final AtomicBoolean active = new AtomicBoolean(true);

    @Configuration
    @EnableWebMvc
    @EnableWebSecurity
    @EnableConfigurationProperties(AuthProperties.class)
    @Import({SecurityConfig.class, MeController.class, DayLinkController.class, SecurityConfigTest.Controls.class})
    static class App {
        @Bean
        DayLinkSessions dayLinkSessions() {
            return new DayLinkSessions(null, Clock.systemUTC()) {
                @Override
                public Redeemed redeem(String token, String ip, String agent) {
                    return TOKEN.equals(token) && redeemed.incrementAndGet() == 1
                            ? new Redeemed(5, "ravi", Instant.now().plusSeconds(7200)) : null;
                }

                @Override
                public boolean active(long linkId) {
                    return linkId == 5 && active.get();
                }
            };
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp(WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
        redeemed.set(0);
        active.set(true);
    }

    private MockHttpSession signIn() throws Exception {
        MvcResult r = mvc.perform(post("/day-link").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", TOKEN)
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isSeeOther()).andExpect(header().string("Location", "/day")).andReturn();
        return (MockHttpSession) r.getRequest().getSession(false);
    }

    @Test
    void theLinksPageUsesNothingAndContinueUsesItOnce() throws Exception {
        mvc.perform(get("/day-link")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("action=\"/day-link\"")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("location.hash")))
                .andExpect(header().string("Referrer-Policy", "no-referrer"));
        mvc.perform(get("/day-link")).andExpect(status().isOk());
        assertThat(redeemed.get()).as("a preview or a scanner opening the link spends nothing").isZero();

        mvc.perform(post("/day-link").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", TOKEN)
                .header("Sec-Fetch-Site", "cross-site")).andExpect(status().isForbidden());
        assertThat(redeemed.get()).as("another site's form never reaches the link").isZero();

        MockHttpSession session = signIn();
        assertThat(session).isNotNull();
        mvc.perform(post("/day-link").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", TOKEN))
                .andExpect(status().isGone());
        mvc.perform(post("/day-link").contentType(MediaType.APPLICATION_FORM_URLENCODED).param("token", TOKEN)
                .session(session)).andExpect(status().isSeeOther()).andExpect(header().string("Location", "/day"));
    }

    @Test
    void aLinkSessionReachesItsListOnlyAndEndsWhenTheLinkIsRevoked() throws Exception {
        MockHttpSession session = signIn();
        mvc.perform(get("/api/me").session(session)).andExpect(status().isOk())
                .andExpect(jsonPath("$.user").value("ravi")).andExpect(jsonPath("$.operator").value(false))
                .andExpect(jsonPath("$.dayLink").value(true));
        mvc.perform(get("/api/execution/accounts").session(session)).andExpect(status().isOk());
        for (String path : new String[] {"/api/execution", "/api/sessions", "/api/status", "/api/surges", "/api/levels",
                "/api/activity", "/api/configs"}) {
            mvc.perform(get(path).session(session)).andExpect(status().isForbidden());
        }
        mvc.perform(post("/api/kill").session(session)).andExpect(status().isForbidden());

        active.set(false);                                       // revoked, or past its end
        mvc.perform(get("/api/me").session(session)).andExpect(status().isUnauthorized());
    }
}
