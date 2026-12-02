package com.autotrade.news;

import java.util.Arrays;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The same story from several outlets is one story: titles are compared as sets of meaningful words (Jaccard), after
 * the aggregator's " - Publisher" suffix is removed.
 */
public final class Stories {

    /** At or above this word overlap two titles are the same story. */
    public static final double SAME = 0.5;
    private static final Pattern SUFFIX = Pattern.compile("\\s+[-–|]\\s+[^-–|]{2,40}$");
    private static final Set<String> STOP = Set.of("the", "and", "for", "with", "from", "after", "amid", "over", "into",
            "its", "his", "her", "are", "was", "were", "has", "have", "had", "will", "says", "said", "say", "new", "today",
            "this", "that", "what", "how", "why", "who", "than", "more", "less", "about", "before", "live",
            "updates", "update", "news", "india", "indian", "check", "here", "details", "key", "latest");

    private Stories() {
    }

    /** The title without the aggregator's publisher suffix ("… - Reuters"). */
    public static String bareTitle(String title) {
        return SUFFIX.matcher(title).replaceFirst("");
    }

    /** The publisher an aggregator names at the end of a title ("… - The Economic Times"); null when none. */
    public static String suffixPublisher(String title) {
        java.util.regex.Matcher m = SUFFIX.matcher(title);
        return m.find() ? m.group().replaceFirst("^\\s+[-–|]\\s+", "").trim() : null;
    }

    public static Set<String> words(String title) {
        return Arrays.stream(bareTitle(title).toLowerCase(java.util.Locale.ROOT).split("[^\\p{L}\\p{N}%.]+"))
                .map(w -> w.endsWith(".") ? w.substring(0, w.length() - 1) : w)
                .filter(w -> w.length() > 2 && !STOP.contains(w)).collect(Collectors.toSet());
    }

    private static final Set<String> UP = Set.of("rises", "rise", "gains", "gain", "jumps", "surges", "surge", "soars",
            "rallies", "rally", "climbs", "up", "hike", "hikes", "raises", "higher", "advances", "rebounds", "high");
    private static final Set<String> DOWN = Set.of("falls", "fall", "drops", "drop", "slips", "plunges", "plunge", "tumbles",
            "crashes", "crash", "sinks", "slumps", "down", "cut", "cuts", "lowers", "lower", "declines", "dips", "low");

    /**
     * How alike two titles are as one story, or 0 when they are not one: Jaccard of the words at or above {@link #SAME},
     * with at least 3 words in common, and never two titles that move opposite ways (review 2 Dec 2026: "Sensex falls 300
     * points" and "Sensex rises 300 points" scored 0.6).
     */
    public static double match(Set<String> a, Set<String> b) {
        double sim = similarity(a, b);
        if (sim < SAME || a.stream().filter(b::contains).count() < 3) {
            return 0;
        }
        boolean aUp = a.stream().anyMatch(UP::contains), aDown = a.stream().anyMatch(DOWN::contains);
        boolean bUp = b.stream().anyMatch(UP::contains), bDown = b.stream().anyMatch(DOWN::contains);
        if (aUp && !aDown && bDown && !bUp || aDown && !aUp && bUp && !bDown) {
            return 0;
        }
        return sim;
    }

    public static double similarity(Set<String> a, Set<String> b) {
        if (a.isEmpty() || b.isEmpty()) {
            return 0;
        }
        long common = a.stream().filter(b::contains).count();
        return (double) common / (a.size() + b.size() - common);
    }
}
