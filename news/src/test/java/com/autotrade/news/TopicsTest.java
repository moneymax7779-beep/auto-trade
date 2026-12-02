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

    private static final Constituents STOCKS = Constituents.load(java.nio.file.Path.of("../config/news/nifty-stocks.v1.yaml"),
            java.nio.file.Path.of("../config/reference/weights"));

    @Test
    void niftyStockEventsAreKeptByWeightAndTipsAboutThemAreNot() {
        assertThat(STOCKS.size()).isEqualTo(50);
        Topics.Tagged reliance = Topics.tag(Tier.WIRE, "Reliance Industries Q3 profit rises 9% on retail, Jio - Reuters", "",
                STOCKS);
        assertThat(reliance.importance()).as("4 %+ of NIFTY").isEqualTo(3);
        assertThat(reliance.stocks()).singleElement().asString().startsWith("NIFTY:RELIANCE:");
        assertThat(Topics.tag(Tier.MEDIA, "Wipro CEO resigns; company names interim chief", "", STOCKS).importance())
                .isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "Nifty bias bullish above 25,600; Vinay Rajani picks BHEL, GE Vernova", "", STOCKS)
                .importance()).isZero();
        assertThat(Topics.tag(Tier.MEDIA, "Infosys shares: target price Rs 1,900, buy, says brokerage", "", STOCKS)
                .importance()).isZero();
        assertThat(Topics.tag(Tier.MEDIA, "Infosys Q3 results preview: what to expect", "", STOCKS).importance())
                .as("a preview").isEqualTo(1);
        assertThat(Topics.tag(Tier.MEDIA, "SBI Research says RBI may cut rates", "", STOCKS).stocks()).as("not the bank")
                .isEmpty();
        assertThat(Topics.tag(Tier.MEDIA, "L&T wins major order for Bengaluru airport Terminal 2 expansion", "", STOCKS)
                .importance()).as("a routine order, even at 4.3 %").isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "Tata Steel scraps Rs 28,000-crore APL Apollo asset sale; cuts acquisition outlay", "",
                STOCKS).stocks()).singleElement().asString().startsWith("NIFTY:TATASTEEL:");
        assertThat(Topics.tag(Tier.MEDIA, "FIIs remain net buyers of Indian equities at Rs 604 crore", "", STOCKS).importance())
                .isEqualTo(2);
        assertThat(Topics.tag(Tier.WIRE, "US private payrolls increase moderately in November, ADP says - Reuters", "", STOCKS)
                .importance()).as("a data print attributed to its source").isEqualTo(2);
        assertThat(Topics.tag(Tier.MEDIA, "Airtel launches new prepaid plan", "", STOCKS).importance())
                .as("a stock named, but no event that moves it").isLessThan(2);
    }

    @Test
    void theScreenshotsNoiseIsNotKept() {
        for (String title : java.util.List.of("Gold, silver prices today: Factors driving the latest decline",
                "Can Dalal Street recover losses today? GIFT NIFTY futures signal weak open on Dec 2",
                "Buffett's big bet on Japan trading companies helped launch world-beating Nikkei rally",
                "Nifty Outlook for December 2: Index faces resistance at higher levels ahead of expiry, RBI policy",
                "Crude oil remains stubborn around $95 as West Asia tensions persist",
                "Asian markets rise for fifth consecutive session as US chip rally revives AI optimism",
                "Closing auction session: did Nifty 50 index funds track better?",
                "S&P 500, Nasdaq extend rebound as AI trade continues to find buyers",
                "Invesco India Nifty Bank ETF — Holdings, SmartScore & Key Metrics",
                "Fed to raise interest rates this month and again early next year - Reuters",
                "Bank of Japan faces pressure on messaging, rate-hike plans from hawkish Fed and strong dollar",
                "Canadian dollar steadies against US counterpart as oil prices jump",
                "Citigroup adds January Fed hike after run of hawkish data",
                "Ratnaveer Precision Engineering FII Stake Falls to 3.25% - Multibagg AI",
                "7 Big Financial Changes in December 2026: RBI, SBI, ICICI, Aadhaar & SEBI Updates Explained",
                "SEBI Chief Urges Greater Margin Model Transparency for Market Safety",
                "Nifty 500: APL Apollo rises as Tata Steel scales back deal; Emcure, Paytm fall on block deals",
                "APL Apollo shares gives up gains of as much as 6% despite multiple upgrades on Tata Steel deal",
                "Nifty's December Rally Faces Two Policy Tests as RBI Rate Decision and Fed Signals Raise Caution",
                "SEBI Extends IT And Cybersecurity Frameworks To Subsidiaries Of Market Infrastructure Institutions")) {
            assertThat(Topics.tag(Tier.MEDIA, title, "", STOCKS).importance()).as(title).isLessThan(2);
        }
    }

    @Test
    void unrelatedNewsIsDropped() {
        assertThat(Topics.tag(Tier.MEDIA, "Realty firms must focus on building affordable housing projects", "").topics())
                .isEmpty();
    }
}
