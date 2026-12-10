package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class BrokerLoginPageTest {

    @Test
    void aSuccessfulLoginReturnsToHomeAndOffersTheWayBack() {
        String page = BrokerLoginPage.result("Kite", true, "Kite session active", "ZERODHA-1", "logged in until 06:00").getBody();
        assertThat(page).contains("<meta http-equiv=\"refresh\" content=\"3; url=/home\">")
                .contains("<h3>Kite session active: ZERODHA-1</h3>")
                .contains("href=\"/home\"").contains("Back to auto-trade")
                .contains("width=device-width, initial-scale=1");
    }

    @Test
    void aFailedLoginStaysSoItsReasonCanBeReadAndEscapesWhatTheBrokerSent() {
        String page = BrokerLoginPage.result("Upstox", false, "Upstox login failed", null, "<script>x</script> denied").getBody();
        assertThat(page).doesNotContain("http-equiv=\"refresh\"").doesNotContain("<script>")
                .contains("&lt;script&gt;x&lt;/script&gt; denied").contains("Back to auto-trade")
                .doesNotContain("Returning to auto-trade");
    }

    @Test
    void noLoginPageTellsTheBrokerWhereTheBrowserCameFrom() {
        // the forward to Zerodha/Upstox (meta refresh) and the result page: header and meta tag both say no-referrer
        var forward = BrokerLoginPage.page("Kite", "", "<meta http-equiv=\"refresh\" content=\"0; url=https://kite.zerodha.com/connect/login\">");
        var result = BrokerLoginPage.result("Upstox", true, "Upstox session active", "My Upstox", "ok");
        for (var r : java.util.List.of(forward, result)) {
            assertThat(r.getHeaders().getFirst("Referrer-Policy")).isEqualTo("no-referrer");
            assertThat(r.getBody()).contains("<meta name=\"referrer\" content=\"no-referrer\">");
            assertThat(r.getHeaders().getCacheControl()).isEqualTo("no-store");
        }
        assertThat(forward.getBody()).contains("<title>auto-trade: Kite login</title>")
                .contains("content=\"0; url=https://kite.zerodha.com/connect/login\"");
    }
}
