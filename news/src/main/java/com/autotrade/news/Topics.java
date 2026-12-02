package com.autotrade.news;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What an item is about, and how much it can matter to NIFTY / SENSEX: never which way. Importance 3 = a policy decision
 * from the source itself, a market-wide shock, or a result / shock at one of the heaviest NIFTY stocks (4 %+ of the
 * index); 2 = a macro print, a policy step, a real shock to crude / rupee / trade / geopolitics, a sharp global sell-off,
 * a flows print, or an event at any NIFTY 50 stock (results, deals, regulators, management, ratings, accidents, bans);
 * 1 = everything else. The news service keeps only 2 and 3 (user 2 Dec 2026: "keep only the important ones and discard
 * the others"): stock tips, outlooks, "bias above 25,600", previews, questions, speculation, gold / silver prices and
 * market wraps (the chart already shows how the index moved) are never stored. Read on the title: a word in the summary
 * tags an item but never makes it important. The old app's test (zt-mcp-forecast, 30 Oct 2026) showed headline direction
 * is a coin flip, so no direction is ever derived.
 */
public final class Topics {

    public enum Topic {
        RBI_POLICY, SEBI_MARKETS, FED_US_RATES, US_DATA, INDIA_DATA, BUDGET_TAX, TRADE_TARIFF, CRUDE, RUPEE, FLOWS,
        GEOPOLITICS, GLOBAL_MARKETS, INDEX_WEIGHTS, MARKET_MOVE
    }

    /**
     * Topics (for the screen and filters), importance, and the NIFTY stocks named ({@code NIFTY:SYMBOL:weight} tags, the
     * heaviest first).
     */
    public record Tagged(Set<Topic> topics, int importance, List<String> stocks) {

        public Tagged(Set<Topic> topics, int importance) {
            this(topics, importance, List.of());
        }

        /** The tags stored with the item: topic names and the stocks. */
        public Set<String> tags() {
            Set<String> out = new LinkedHashSet<>();
            topics.forEach(t -> out.add(t.name()));
            out.addAll(stocks);
            return out;
        }
    }

    private static final Map<Topic, Pattern> RULES = new LinkedHashMap<>();

    static {
        rule(Topic.RBI_POLICY, "repo rate|reverse repo|monetary policy|\\bMPC\\b|policy rate|\\bCRR\\b|\\bSLR\\b|rate (hike|cut)s?"
                + "|RBI governor|liquidity (injection|infusion|deficit|surplus)|\\bOMOs?\\b|\\bVRRR?\\b|standing deposit facility");
        rule(Topic.SEBI_MARKETS, "SEBI.{0,80}(F&O|derivative|futures|options|expiry|lot size|margin|weekly)"
                + "|F&O (ban|rule|curb)|position limits?|market[- ]wide position");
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
        rule(Topic.MARKET_MOVE, "\\bNifty\\b|\\bSensex\\b|India VIX|Bank Nifty|market (crash|rally|sell-?off|rout)"
                + "|circuit (breaker|filter)|trading halt|halted trading|Indian (shares|stocks|equities)|Dalal Street");
    }

    /** Tips, outlooks, levels, personal finance, IPO and commodity-price columns: never kept, whatever they name. */
    private static final Pattern TIPS = Pattern.compile("(?i)stocks? to (buy|watch|sell|bet)|buy or sell|top picks|\\bpicks\\b"
            + "|target price|price target|multibagger|penny stocks?|stock recommendations?|trading ideas|technical (picks|view)"
            + "|brokerages? (recommend|suggest)|(Nifty|Sensex|Bank Nifty|market|stock market)( \\w+)? (bias|outlook|prediction)"
            + "|\\bbias (bullish|bearish)|outlook for (today|tomorrow|the week)|levels to watch|key levels|trade setup"
            + "|support (at|of|level)|resistance (at|level)|what should investors|should you (buy|sell)|\\bSIP\\b"
            + "|fixed deposits?|\\bFD rates?\\b|credit card|personal loan|horoscope|\\bNFO\\b|mutual funds?"
            + "|\\bIPO\\b.{0,30}(GMP|allotment|subscription|listing date)|\\bGMP\\b|(gold|silver).{0,20}(rates?|prices?) today"
            + "|petrol|diesel price"
            + "|index funds?|\\bETFs?\\b|holdings, smartscore|key metrics|\\bF&O (cues|strategy)|options strategy|stock market today"
            + "|explained|\\b\\d+ (big|key|major|important) (changes|things|rules|updates)|things to know|all you need to know"
            + "|here'?s what|what it means|\\bmultibagg");
    /** Exchange / regulator enforcement notices about individuals: noise unless a NIFTY stock is named. */
    private static final Pattern ENFORCEMENT = Pattern.compile("(?i)recovery proceedings|notice of (attachment|demand)"
            + "|adjudication order|settlement order|show cause");
    private static final Pattern DECISION = Pattern.compile("(?i)\\b(keeps?|holds?|leaves?|raises?|hikes?|cuts?|lowers?"
            + "|unchanged|policy statement|monetary policy statement|FOMC statement|decision)\\b");
    /** A market-wide shock, on the title, about India's market or the country (not one stock, not another market). */
    private static final Pattern SHOCK = Pattern.compile("(?i)(market[- ]wide circuit|index circuit|(NSE|BSE|Nifty|Sensex"
            + "|exchanges?|stock market)\\b.{0,40}(trading halt|halted|halts trading|circuit (breaker|filter) (hit|triggered))"
            + "|(India|Pakistan|China)\\b.{0,30}declares? war|RBI.{0,30}emergency (meeting|rate)|emergency rate (cut|hike))");
    private static final Pattern MACRO_HIGH = Pattern.compile("(?i)(rate (hike|cut)|surprise|unexpected|record (high|low)"
            + "|crash|plunge|tumble|surge|soar|slump|sell-?off|rout|escalat|spike|jumps?|sinks?)");
    private static final Pattern GLOBAL_SHOCK = Pattern.compile("(?i)(crash|plunge|tumble|rout|sell-?off|slump|bloodbath"
            + "|worst (day|week)|circuit breaker)");
    /** Headlines about the index's own move: the chart says it better (never kept unless a shock). */
    private static final Pattern WRAP = Pattern.compile("(?i)stock market (today|highlights|close|crash today|live)"
            + "|market (highlights|close|wrap|live|outlook)|closing bell|opening bell|taking stock|in early trade|noon deals"
            + "|\\bpts\\b|\\d[\\d,.]* points|explained|\\breasons?\\b|key triggers|what to expect|\\bcheck\\b"
            + "|how much (further|more)|trading levels|\\bfavours?\\b|\\b(ends?|closes?|opens?|settles?) (higher|lower|flat"
            + "|in (the )?(red|green))|\\b(extends?|snaps?) (losses|gains|rally|winning|losing)|\\bfor (the )?(second|third"
            + "|fourth|fifth) (straight )?(day|session)");
    /** Speculation, previews and questions: never important, whatever numbers they quote. */
    private static final Pattern SPECULATION = Pattern.compile("(?i)\\blikely\\b|\\bcould\\b|\\bmay\\b|\\bpoll\\b"
            + "|\\bresearch\\b|\\bexperts?\\b|\\bpreview\\b|what to expect|\\bahead of\\b|\\bbets?\\b|\\bforecasts?\\b"
            + "|\\bprojected\\b|\\bseen\\b|expected to|\\bset to\\b|analysts? (say|see|expect)|strategists?|\\bbrokerages?\\b"
            + "|\\bviews?\\b|\\?\\s*$|\\?\\s+-\\s");
    /**
     * Forecasts, pressure and commentary on policy (2 Dec 2026 live run: "Fed to raise rates this month", "Nifty's rally
     * faces two policy tests", "SEBI chairman raises concerns"): not a decision, not a print.
     */
    private static final Pattern COMMENTARY = Pattern.compile("(?i)\\bfaces?\\b|\\bpressures?\\b|\\bto (raise|hike|cut|hold"
            + "|keep|lower|tighten|ease)\\b|\\bplans?\\b|\\bcalls? for\\b|\\bcaution|\\btests?\\b|\\bconcerns?\\b|\\bworr"
            + "|\\bwarns?\\b|\\bflags?\\b|\\bfears?\\b|\\bhopes?\\b|\\bsignals?\\b|\\bbraces?\\b|\\burges?\\b"
            + "|\\bsays\\b|\\bsuggests?\\b|\\bcalls on\\b"
            + "|\\bCiti(group)?\\b|Goldman|Morgan Stanley|JPMorgan|J\\.?P\\.? Morgan|Nomura|\\bBofA\\b|Bank of America|Barclays"
            + "|\\bUBS\\b|\\bHSBC\\b|Jefferies|Macquarie|\\bCLSA\\b|Bernstein|Deutsche Bank|Societe Generale|economists?");
    /** Other countries' markets and central banks: context, not NIFTY news, unless India is in the headline. */
    private static final Pattern FOREIGN = Pattern.compile("(?i)(Canadian|Australian|Singapore|New Zealand|Hong Kong) dollar"
            + "|\\byen\\b|\\beuro\\b|sterling|\\byuan\\b|\\bpeso\\b|Bank of (Japan|England|Canada|Korea)|\\bBOJ\\b|\\bECB\\b"
            + "|\\bPBOC\\b|\\bBuffett\\b|\\bJapan\\b|\\bChina's (stocks|shares)\\b|\\bEurope(an)? (stocks|shares)\\b");
    private static final Pattern INDIA = Pattern.compile("(?i)\\bIndia|\\bNifty|\\bSensex|\\bRBI\\b|\\brupee|\\bFIIs?\\b"
            + "|\\bFPIs?\\b|\\bSEBI\\b|\\bNSE\\b|\\bBSE\\b|Dalal Street");
    /** Market-wide flows (not one company's FII holding). */
    private static final Pattern MARKET_FLOWS = Pattern.compile("(?i)net (buyers?|sellers?)|\\b(inflows?|outflows?)\\b"
            + "|\\b(bought|sold|pulled out|pumped|invested|offloaded|withdrew)\\b|\\bselling\\b|\\bbuying\\b");
    /** A number or percentage: with a policy or data topic, the headline reports the decision or the print. */
    private static final Pattern FIGURE = Pattern.compile("\\d+(\\.\\d+)?\\s?(%|bps|basis points|per ?cent|crore|cr\\b"
            + "|billion|bn\\b|lakh)");
    /** Routine institutional notices (RBI posts several repo-auction notices and results a day). */
    private static final Pattern ROUTINE = Pattern.compile("(?i)auction|money market operations|\\bresult of\\b"
            + "|treasury bills|\\bT-bills?\\b|government securities|state (government securities|development loans)|\\bSDLs?\\b"
            + "|directions,? 20\\d\\d|\\bdraft\\b|amendment|monetary penalty|imposes penalty|cancels|certificate of "
            + "registration|sovereign gold bond|statistical supplement|\\bschedule\\b|task forces?|leadership|appoint"
            + "|consultation paper|comments on|\\bFAQs?\\b|speech by|remarks by|testimony");

    /** An event at a stock: results. */
    private static final Pattern RESULT = Pattern.compile("(?i)\\bQ[1-4]\\b|\\bquarter|\\bresults?\\b|net profit|\\bprofits?\\b"
            + "|\\brevenue|\\bearnings\\b|\\bEBITDA\\b|\\bPAT\\b|\\bguidance\\b|beats (estimates|street)|misses (estimates|street)");
    /** An event at a stock: deals, regulators, management, ratings, accidents, bans, large orders. */
    private static final Pattern CORPORATE = Pattern.compile("(?i)acqui|\\bmerger|demerger|\\bstake\\b|block deal|bulk deal"
            + "|promoter|buyback|delist|open offer|takeover|\\bQIP\\b|rights issue|\\bSEBI\\b|\\bRBI\\b|penalt|\\bfined?\\b"
            + "|\\bprobe|\\braids?\\b|\\bED\\b|\\bCBI\\b|income[- ]tax|fraud|default|downgrade|upgrade|Moody|Fitch|S&P Global"
            + "|\\brating|\\bCEO\\b|\\bMD\\b|chairman|\\bCFO\\b|resign|steps down|\\bquits\\b|\\bappoint|\\bfire\\b|blaze|explosion"
            + "|shutdown|\\bstrike\\b|recall|\\bFDA\\b|warning letter|import alert|\\bban(s|ned)?\\b|licen[cs]e|tariff|sanction"
            + "|lawsuit|\\bcourt\\b|arbitration|tax demand|show[- ]cause|F&O ban|index (inclusion|exclusion)|rejig|\\bMSCI\\b"
            + "|\\bFTSE\\b|order (win|worth)|bags .{0,40}order|wins .{0,40}order|contract worth|layoffs?|job cuts|dividend|bonus"
            + "|stock split|\\bIPO of\\b|listing of");
    /** The corporate events that can move even the heaviest stock (results aside); the rest are routine (orders, dividends). */
    private static final Pattern MAJOR = Pattern.compile("(?i)acqui|\\bmerger|demerger|open offer|takeover|\\bSEBI\\b|\\bRBI\\b"
            + "|penalt|\\bfined?\\b|\\bprobe|\\braids?\\b|\\bED\\b|\\bCBI\\b|income[- ]tax|fraud|default|downgrade|upgrade"
            + "|Moody|Fitch|S&P Global|\\brating|\\bCEO\\b|\\bMD\\b|chairman|\\bCFO\\b|resign|steps down|\\bquits\\b|\\bfire\\b"
            + "|blaze|explosion|shutdown|\\bFDA\\b|warning letter|import alert|\\bban(s|ned)?\\b|licen[cs]e|sanction|F&O ban"
            + "|index (inclusion|exclusion)|\\bMSCI\\b|\\bFTSE\\b|block deal|promoter.{0,30}(sell|stake|pledge)|layoffs?|job cuts");
    /** At or above this weight (% of NIFTY) a stock's results or shock is importance 3. */
    public static final double HEAVY = 4.0;

    private Topics() {
    }

    private static void rule(Topic topic, String regex) {
        RULES.put(topic, Pattern.compile("(?i)" + regex));
    }

    public static Tagged tag(Tier tier, String title, String summary) {
        return tag(tier, title, summary, Constituents.NONE);
    }

    /** The item's topics, importance and named NIFTY stocks; importance 0 / no topics = not kept. */
    public static Tagged tag(Tier tier, String title, String summary, Constituents stocks) {
        if (TIPS.matcher(title).find()) {
            return new Tagged(Set.of(), 0);
        }
        String text = title + " \n " + (summary == null ? "" : summary);
        EnumSet<Topic> topics = matching(text), inTitle = matching(title);
        // a NIFTY 50 stock named in the title with a real event: kept, weighted by its share of the index
        List<Constituents.Stock> named = stocks.named(mainClause(title));
        boolean result = RESULT.matcher(title).find(), corporate = CORPORATE.matcher(title).find();
        if (!named.isEmpty() && (result || corporate)) {
            topics.add(Topic.INDEX_WEIGHTS);
            List<String> tags = named.stream().limit(3).map(s -> "NIFTY:" + s.symbol() + ":" + s.weight()).toList();
            if (SPECULATION.matcher(title).find()) {
                return new Tagged(Set.copyOf(topics), 1, tags);
            }
            double heaviest = named.getFirst().weight();
            boolean major = result || MAJOR.matcher(title).find();
            return new Tagged(Set.copyOf(topics), heaviest >= HEAVY && major || SHOCK.matcher(title).find() ? 3 : 2, tags);
        }
        if (ENFORCEMENT.matcher(title).find() || topics.isEmpty()) {
            return new Tagged(Set.of(), 0);
        }
        Set<Topic> kept = Set.copyOf(topics);
        if (SHOCK.matcher(title).find()) {
            return new Tagged(kept, 3);
        }
        boolean policy = inTitle.contains(Topic.RBI_POLICY) || inTitle.contains(Topic.FED_US_RATES)
                || inTitle.contains(Topic.SEBI_MARKETS);
        if (tier == Tier.OFFICIAL) {
            if (ROUTINE.matcher(title).find()) {
                return new Tagged(kept, 1);
            }
            return new Tagged(kept, policy && DECISION.matcher(title).find() ? 3 : 2);
        }
        if (SPECULATION.matcher(title).find() || COMMENTARY.matcher(title).find()
                || FOREIGN.matcher(title).find() && !INDIA.matcher(title).find()) {
            return new Tagged(kept, 1);
        }
        boolean figure = FIGURE.matcher(title).find();
        boolean data = inTitle.contains(Topic.US_DATA) || inTitle.contains(Topic.INDIA_DATA) || inTitle.contains(Topic.BUDGET_TAX)
                || inTitle.contains(Topic.SEBI_MARKETS);
        boolean decision = policy && DECISION.matcher(title).find();
        boolean shockToCause = MACRO_HIGH.matcher(title).find() && !java.util.Collections.disjoint(inTitle,
                EnumSet.of(Topic.GEOPOLITICS, Topic.CRUDE, Topic.TRADE_TARIFF, Topic.RUPEE));
        boolean flows = inTitle.contains(Topic.FLOWS) && figure && MARKET_FLOWS.matcher(title).find()
                && !title.toLowerCase(java.util.Locale.ROOT).contains("stake");
        boolean globalShock = inTitle.contains(Topic.GLOBAL_MARKETS) && GLOBAL_SHOCK.matcher(title).find();
        boolean wrap = WRAP.matcher(title).find() || inTitle.equals(EnumSet.of(Topic.MARKET_MOVE));
        if ((data || decision) && (!wrap || figure)) {
            return new Tagged(kept, 2);
        }
        if ((shockToCause || flows || globalShock) && !(wrap && inTitle.contains(Topic.MARKET_MOVE))) {
            return new Tagged(kept, 2);
        }
        return new Tagged(kept, 1);
    }

    /**
     * The headline's subject part: without a leading label ("Nifty 500: …") and before the first "as" / "despite" /
     * "amid" / ";" (2 Dec 2026: "APL Apollo rises as Tata Steel scales back deal" is APL Apollo's news, not Tata Steel's).
     */
    static String mainClause(String title) {
        String t = Stories.bareTitle(title);
        int colon = t.indexOf(':');
        if (colon > 0 && colon <= 25 && t.length() > colon + 10) {
            t = t.substring(colon + 1);
        }
        java.util.regex.Matcher m = Pattern.compile("(?i);|\\s(as|despite|amid|after|while|even as|on|over)\\s").matcher(t);
        return m.find() && m.start() > 8 ? t.substring(0, m.start()) : t;
    }

    private static EnumSet<Topic> matching(String text) {
        EnumSet<Topic> out = EnumSet.noneOf(Topic.class);
        RULES.forEach((topic, p) -> {
            if (p.matcher(text).find()) {
                out.add(topic);
            }
        });
        return out;
    }
}
