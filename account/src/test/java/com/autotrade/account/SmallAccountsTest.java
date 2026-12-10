package com.autotrade.account;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** User 9 Dec 2026: a real account of Rs 1 L or less on an older follower-risk file goes to v32, same folder. */
class SmallAccountsTest {

    @Test
    void aSmallRealAccountOnAnOlderFollowerRiskFileGoesToV32() {
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v9.yaml", 50_000, BrokerType.UPSTOX))
                .isEqualTo("config/risk/follower-risk.v32.yaml");
        assertThat(SmallAccounts.riskFile("../config/risk/follower-risk.v31.yaml", 100_000, BrokerType.ZERODHA))
                .isEqualTo("../config/risk/follower-risk.v32.yaml");
        assertThat(SmallAccounts.riskFile("/app/config/risk/follower-risk.v3.yaml", 10_000, BrokerType.KOTAK_NEO))
                .isEqualTo("/app/config/risk/follower-risk.v32.yaml");
    }

    @Test
    void everythingElseStaysAsItIs() {
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v29.yaml", 100_001, BrokerType.ZERODHA))
                .as("over Rs 1 L").endsWith("v29.yaml");
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v29.yaml", 50_000, BrokerType.PAPER))
                .as("a paper book").endsWith("v29.yaml");
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v32.yaml", 50_000, BrokerType.ZERODHA)).endsWith("v32.yaml");
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v40.yaml", 50_000, BrokerType.ZERODHA))
                .as("a later file").endsWith("v40.yaml");
        assertThat(SmallAccounts.riskFile("config/risk/signal-source.v2.yaml", 50_000, BrokerType.ZERODHA))
                .endsWith("signal-source.v2.yaml");
        assertThat(SmallAccounts.riskFile("config/risk/follower-risk.v9.yaml", 0, BrokerType.ZERODHA)).as("no capital")
                .endsWith("v9.yaml");
        assertThat(SmallAccounts.riskFile(null, 50_000, BrokerType.ZERODHA)).isNull();
    }
}
