package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TopicsTest {

    @Test
    void anOfficialPolicyDecisionIsMajor() {
        Topics.Tagged t = Topics.tag(Tier.OFFICIAL, "Monetary Policy Statement, 2026-27: RBI keeps repo rate unchanged at 5.50%", "");
        assertThat(t.topics()).contains(Topics.Topic.RBI_POLICY);
        assertThat(t.importance()).isEqualTo(3);
    }

    @Test
    void enforcementNoticesAndTipsAreNoise() {
        assertThat(Topics.tag(Tier.OFFICIAL, "Notice of attachment of Demat account dated December 02, 2026 issued under "
                + "RC 9324 against X", "").topics()).isEmpty();
        assertThat(Topics.tag(Tier.MEDIA, "Stocks to buy today: Nifty picks with target price", "").topics()).isEmpty();
        assertThat(Topics.tag(Tier.MEDIA, "Best credit card offers this festive season", "").topics()).isEmpty();
    }

    @Test
    void macroAndMarketItemsAreTaggedNeverWithADirection() {
        Topics.Tagged cpi = Topics.tag(Tier.WIRE, "US CPI rises more than expected in November - Reuters", "");
        assertThat(cpi.topics()).contains(Topics.Topic.US_DATA);
        assertThat(cpi.importance()).isEqualTo(2);
        Topics.Tagged wrap = Topics.tag(Tier.MEDIA, "Sensex, Nifty end flat in choppy trade", "");
        assertThat(wrap.topics()).contains(Topics.Topic.MARKET_MOVE);
        assertThat(wrap.importance()).isEqualTo(1);
        assertThat(Topics.tag(Tier.MEDIA, "Sensex crashes 1,200 points as crude oil prices surge", "").importance())
                .as("a market wrap describes the move: context, not a cause").isEqualTo(1);
        assertThat(Topics.tag(Tier.MEDIA, "Oil prices surge after missile strike on Gulf tanker", "").importance()).isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "RBI MPC meeting: what rate hike may the Governor declare? Check date, time", "")
                .importance()).as("a preview").isEqualTo(1);
    }

    @Test
    void aMarketHaltIsMajorFromAnySource() {
        assertThat(Topics.tag(Tier.MEDIA, "NSE trading halt: Nifty futures halted after market-wide circuit breaker hit", "")
                .importance()).isEqualTo(3);
    }

    @Test
    void decisionsAndDataPrintsKeepTheirImportanceEvenWithWrapWords() {
        assertThat(Topics.tag(Tier.WIRE, "Fed holds rates at 4.25%, sees two cuts in 2027 - Reuters", "").importance())
                .isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "India's GDP beats expectations at 8.2% in Q2", "").importance()).isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "RBI likely to hike repo rate by 50 bps in December: SBI Research", "")
                .importance()).as("speculation").isEqualTo(1);
    }

    @Test
    void aSingleStockHaltOrAWarMentionInASummaryIsNotAShock() {
        assertThat(Topics.tag(Tier.MEDIA, "Trading halted in XYZ shares after 20% fall; Sensex steady", "").importance())
                .isLessThan(3);
        assertThat(Topics.tag(Tier.MEDIA, "Sensex ends flat", "analysts recall when a country declares war").importance())
                .isLessThan(3);
    }

    @Test
    void unrelatedNewsIsDropped() {
        assertThat(Topics.tag(Tier.MEDIA, "Realty firms must focus on building affordable housing projects", "").topics())
                .isEmpty();
    }
}
