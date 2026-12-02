package com.autotrade.news;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an item is about, and how much it can matter to NIFTY / SENSEX: never which way. Rules are word lists, read on
 * the title and summary. An item with no topic, or one that is noise (enforcement notices, stock tips, personal
 * finance), is dropped. Importance: 3 = a policy decision or a market-wide halt / shock from the source itself; 2 = a
 * macro or policy item; 1 = other market news. The old app's tests (zt-mcp-forecast, 30 Oct 2026) showed headline
 * direction is a coin flip, so no direction is ever derived here.
 */
public final class Topics {

    public enum Topic {
        RBI_POLICY, SEBI_MARKETS, FED_US_RATES, US_DATA, INDIA_DATA, BUDGET_TAX, TRADE_TARIFF, CRUDE, RUPEE, FLOWS,
        GEOPOLITICS, GLOBAL_MARKETS, INDEX_WEIGHTS, MARKET_MOVE
    }

    public record Tagged(Set<Topic> topics, int importance) {
    }

    private static final Map<Topic, Pattern> RULES = new LinkedHashMap<>();

    static {
        rule(Topic.RBI_POLICY, "repo rate|reverse repo|monetary policy|\\bMPC\\b|policy rate|\\bCRR\\b|\\bSLR\\b|rate (hike|cut)s?"
                + "|RBI governor|liquidity (injection|infusion|deficit|surplus)|\\bOMOs?\\b|\\bVRRR?\\b|standing deposit facility");
        rule(Topic.SEBI_MARKETS, "SEBI.{0,80}(F&O|derivative|futures|options|expiry|lot size|margin|weekly|index|algo"
                + "|circular|framework)|F&O (ban|rule|curb)|position limits?|market[- ]wide position|surveillance");
        rule(Topic.FED_US_RATES, "\\bFed\\b|Federal Reserve|\\bFOMC\\b|Powell|Treasury yields?|US (bond )?yields|federal funds");
        rule(Topic.US_DATA, "US (CPI|inflation|jobs|payrolls|GDP|PCE|retail sales|PMI)|nonfarm|non-farm|jobless claims"
                + "|\\bADP\\b|consumer prices");
        rule(Topic.INDIA_DATA, "(India'?s?|Indian) (CPI|inflation|GDP|IIP|PMI|WPI|trade deficit)|retail inflation"
                + "|wholesale inflation|GST collections?|current account deficit|core sector");
        rule(Topic.BUDGET_TAX, "union budget|\\bbudget\\b.{0,40}(India|Sitharaman|fiscal)|\\bSTT\\b|securities transaction tax"
                + "|capital gains tax|\\bLTCG\\b|\\bSTCG\\b|fiscal deficit|finance bill");
        rule(Topic.TRADE_TARIFF, "tariffs?|trade (deal|war|talks|pact)|sanctions?|export (curbs?|ban)|import duty");
        rule(Topic.CRUDE, "crude|\\bBrent\\b|oil prices?|\\bOPEC\\+?");
        rule(Topic.RUPEE, "\\brupee\\b|USD/INR|forex reserves|dollar index|\\bDXY\\b");
        rule(Topic.FLOWS, "\\bFIIs?\\b|\\bFPIs?\\b|\\bDIIs?\\b|foreign (portfolio )?investors|foreign (fund|institutional)");
        rule(Topic.GEOPOLITICS, "\\bwar\\b|ceasefire|missiles?|air ?strikes?|military|border (clash|tension)|terror(ist)? attack"
                + "|escalat(e|ion)|invasion");
        rule(Topic.GLOBAL_MARKETS, "Wall Street|Nasdaq|\\bDow\\b|S&P 500|Nikkei|Hang Seng|Kospi|global (markets?|stocks|"
                + "equities|sell-?off)|Asian (markets?|stocks|shares)|\\byen\\b");
        rule(Topic.INDEX_WEIGHTS, "Reliance Industries|\\bRIL\\b|HDFC Bank|ICICI Bank|Infosys|\\bTCS\\b|Tata Consultancy"
                + "|Bharti Airtel|Larsen|\\bL&T\\b|\\bITC\\b|State Bank of India|\\bSBI\\b");
        rule(Topic.MARKET_MOVE, "\\bNifty\\b|\\bSensex\\b|India VIX|Bank Nifty|market (crash|rally|sell-?off|rout)"
                + "|circuit (breaker|filter)|trading halt|halted trading|Indian (shares|stocks|equities)|Dalal Street");
    }

    /** Noise: enforcement notices, tips, IPO and personal-finance items. Dropped whatever else they match. */
    private static final Pattern NOISE = Pattern.compile("(?i)recovery proceedings|notice of (attachment|demand)"
            + "|adjudication order|settlement order|show cause|\\bIPO\\b.{0,30}(GMP|allotment|subscription status|listing date)"
            + "|stocks? to (buy|watch)|buy or sell|top picks|target price|multibagger|penny stocks?|\\bSIP\\b|fixed deposit"
            + "|\\bFD rates?\\b|credit card|personal loan|horoscope|mutual fund NFO|stock recommendations?|trading ideas"
            + "|technical picks|brokerages? (recommend|suggest)");

    private static final Pattern DECISION = Pattern.compile("(?i)\\b(keeps?|holds?|leaves?|raises?|hikes?|cuts?|lowers?"
            + "|unchanged|policy statement|monetary policy statement|FOMC statement|decision)\\b");
    /**
     * A market-wide shock, read on the title only and about India's market or the country (review 2 Dec 2026: "trading
     * halted in XYZ shares" or a flash crash elsewhere must not page everyone).
     */
    private static final Pattern SHOCK = Pattern.compile("(?i)(market[- ]wide circuit|index circuit|(NSE|BSE|Nifty|Sensex"
            + "|exchanges?|stock market)\\b.{0,40}(trading halt|halted|halts trading|circuit (breaker|filter) (hit|triggered))"
            + "|(India|Pakistan|China)\\b.{0,30}declares? war|RBI.{0,30}emergency (meeting|rate)|emergency rate (cut|hike))");
    private static final Pattern MACRO_HIGH = Pattern.compile("(?i)(rate (hike|cut)|surprise|unexpected|record (high|low)"
            + "|crash|plunge|tumble|surge|soar|slump|sell-?off|rout|escalat)");

    /**
     * Market wraps, explainers, previews and questions (2 Dec 2026 run on the live feeds: "Sensex plunges 852 pts",
     * "what rate hike may the Governor declare?"): they describe a move or speculate, they do not cause one. Kept for the
     * feed and as context of a move (when several outlets carry them), never above importance 1 unless a shock.
     */
    private static final Pattern WRAP = Pattern.compile("(?i)stock market (today|highlights|close|crash today|live)"
            + "|market (highlights|close|wrap|live|outlook)|closing bell|taking stock|in early trade|noon deals|\\bpts\\b"
            + "|\\d[\\d,.]* points|\\?\\s*$|\\?\\s+-\\s|explained|\\breasons?\\b|key triggers|what to expect|\\bcheck\\b"
            + "|how much (further|more)|trading levels|\\bfavours?\\b");

    /** Speculation and previews: importance 1 whatever numbers they quote ("RBI likely to hike by 50 bps: SBI Research"). */
    private static final Pattern SPECULATION = Pattern.compile("(?i)\\blikely\\b|\\bcould\\b|\\bmay\\b|\\bpoll\\b"
            + "|\\bresearch\\b|\\bexperts?\\b|\\bpreview\\b|what to expect|\\bahead of\\b|\\bbets?\\b|\\bforecasts?\\b"
            + "|\\bprojected\\b|\\?\\s*$|\\?\\s+-\\s");
    /** A number or percentage: with a policy or data topic, the headline reports the decision or the print. */
    private static final Pattern FIGURE = Pattern.compile("\\d+(\\.\\d+)?\\s?(%|bps|basis points|per ?cent)");

    /**
     * An institution's routine notices (2 Dec 2026 live run: RBI posts several repo-auction notices and results a day):
     * stored for the feed at importance 1, never an OFFICIAL alert.
     */
    private static final Pattern ROUTINE = Pattern.compile("(?i)auction|money market operations|\\bresult of\\b"
            + "|treasury bills|\\bT-bills?\\b|government securities|state (government securities|development loans)|\\bSDLs?\\b"
            + "|directions,? 20\\d\\d|\\bdraft\\b|amendment|monetary penalty|imposes penalty|cancels|certificate of "
            + "registration|sovereign gold bond|statistical supplement|\\bschedule\\b|task forces?|leadership|appoint"
            + "|consultation paper|comments on|\\bFAQs?\\b|speech by|remarks by|testimony");

    private Topics() {
    }

    private static void rule(Topic topic, String regex) {
        RULES.put(topic, Pattern.compile("(?i)" + regex));
    }

    /** The item's topics and importance; empty topics = not market news (or noise): dropped. */
    public static Tagged tag(Tier tier, String title, String summary) {
        String text = title + " \n " + (summary == null ? "" : summary);
        if (NOISE.matcher(title).find()) {
            return new Tagged(Set.of(), 0);
        }
        EnumSet<Topic> topics = EnumSet.noneOf(Topic.class);
        RULES.forEach((topic, p) -> {
            if (p.matcher(text).find()) {
                topics.add(topic);
            }
        });
        if (topics.isEmpty()) {
            return new Tagged(Set.of(), 0);
        }
        boolean policy = topics.contains(Topic.RBI_POLICY) || topics.contains(Topic.FED_US_RATES)
                || topics.contains(Topic.SEBI_MARKETS);
        int importance;
        if (SHOCK.matcher(title).find()
                || tier == Tier.OFFICIAL && policy && DECISION.matcher(title).find() && !ROUTINE.matcher(title).find()) {
            importance = 3;
        } else if (tier == Tier.OFFICIAL || policy && DECISION.matcher(title).find()
                || topics.contains(Topic.US_DATA) || topics.contains(Topic.INDIA_DATA) || topics.contains(Topic.BUDGET_TAX)
                || MACRO_HIGH.matcher(title).find() && !java.util.Collections.disjoint(topics, EnumSet.of(Topic.GEOPOLITICS,
                Topic.CRUDE, Topic.TRADE_TARIFF, Topic.RUPEE))) {
            boolean report = FIGURE.matcher(title).find() && !java.util.Collections.disjoint(topics, EnumSet.of(Topic.RBI_POLICY,
                    Topic.FED_US_RATES, Topic.US_DATA, Topic.INDIA_DATA, Topic.BUDGET_TAX));
            importance = tier == Tier.OFFICIAL ? (ROUTINE.matcher(title).find() ? 1 : 2)
                    : SPECULATION.matcher(title).find() ? 1 : WRAP.matcher(title).find() && !report ? 1 : 2;
        } else {
            importance = 1;
        }
        return new Tagged(Set.copyOf(topics), importance);
    }
}
