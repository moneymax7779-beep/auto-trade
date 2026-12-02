package com.autotrade.news;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Locale;

/**
 * The texts the owner and traders receive. Facts with their source and time; candidate causes are "possible", never
 * certain; nothing says what to trade or which way the market goes next.
 */
public final class Messages {

    static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm").withZone(IST);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

    private Messages() {
    }

    /** An official release that matters (importance 2-3): what it is first, then its own summary (what was decided). */
    public static String official(Headline h, String summary) {
        String what = summary == null || summary.isBlank() || summary.equalsIgnoreCase(h.title()) ? ""
                : "\n" + Text.clean(summary, 220);
        return h.publisher() + " (official) · " + HM.format(h.at()) + ": " + h.title() + what + "\n" + h.link();
    }

    /** A story outlets are carrying (or a shock from one), not yet confirmed by its official source. */
    public static String developing(Headline h) {
        return "DEVELOPING: " + Stories.bareTitle(h.title()) + "\n" + (h.sources() > 1 ? h.sources() + " outlets" : "one outlet")
                + " since " + HM.format(h.at()) + ", first " + h.publisher() + ". Not confirmed officially yet.\n" + h.link();
    }

    /** "HDFCBANK 9.85% of NIFTY" for the NIFTY stocks an item names ({@code NIFTY:SYMBOL:weight} tags), or "". */
    public static String stocks(Headline h) {
        return h.topics().stream().filter(t -> t.startsWith("NIFTY:")).map(t -> t.split(":"))
                .filter(f -> f.length == 3)
                .sorted(java.util.Comparator.comparingDouble((String[] f) -> Double.parseDouble(f[2])).reversed())
                .map(f -> f[1] + " " + f[2] + "% of NIFTY").collect(java.util.stream.Collectors.joining(", "));
    }

    /** News at a NIFTY 50 stock (results, a deal, a regulator, management, a rating, an accident, a ban). */
    public static String stock(Headline h) {
        return "NIFTY STOCK · " + stocks(h) + "\n" + Stories.bareTitle(h.title()) + "\n" + (h.sources() > 1
                ? h.sources() + " outlets" : h.publisher()) + " · " + HM.format(h.at()) + (h.tier() == Tier.OFFICIAL ? ""
                : ". Not confirmed by the company yet.") + "\n" + h.link();
    }

    /** The first wire report on an official story already sent: usually the decision in plain words. */
    public static String detail(Headline h) {
        return "DETAIL (" + h.publisher() + " · " + HM.format(h.at()) + "): " + Stories.bareTitle(h.title()) + "\n" + h.link();
    }

    /** One index's move in one line: "NIFTY fut −112 pts (−0.45%) in 5 min to 24,388". */
    public static String moveLine(String underlying, MoveDetector.Move m) {
        return switch (m.kind()) {
            case PRICE, VOLUME -> underlying + " fut " + signed(m.points(), "%,.0f") + " pts (" + signedPct(m.change()) + ") in "
                    + m.window() + " min to " + String.format(Locale.ROOT, "%,.0f", m.future())
                    + (m.kind() == MoveDetector.Kind.VOLUME ? String.format(Locale.ROOT, ", volume %.1fx usual", m.volumeX()) : "");
            case VIX -> "India VIX " + String.format(Locale.ROOT, "%.2f→%.2f", m.vixBefore(), m.vixNow()) + " ("
                    + signedPct(m.vix5()) + ") in 5 min";
        };
    }

    /**
     * A market move (one or both indices at the same minute), with what came out shortly before it. Line 1 is what a lock
     * screen shows: direction, points, level. Causes are ranked by closeness in time (review 2 Dec 2026).
     */
    public static String move(Map<String, MoveDetector.Move> moves, List<Headline> causes, List<String> events) {
        MoveDetector.Move first = moves.values().iterator().next();
        StringBuilder b = new StringBuilder();
        b.append(moves.entrySet().stream().map(e -> moveLine(e.getKey(), e.getValue()))
                .collect(java.util.stream.Collectors.joining(" · "))).append(" · ").append(first.minute()).append('\n');
        MoveDetector.Move price = moves.values().stream().filter(m -> m.kind() != MoveDetector.Kind.VIX).findFirst().orElse(null);
        if (price != null) {
            b.append("Usual at this time: under ").append(pct(price.threshold())).append(" in ").append(price.window())
                    .append(" min");
            if (!Double.isNaN(price.vix5()) && Math.abs(price.vix5()) >= 0.02 && price.vixNow() > 0) {
                b.append("; VIX ").append(String.format(Locale.ROOT, "%.2f→%.2f", price.vixBefore(), price.vixNow()));
            }
            b.append('\n');
        }
        if (!events.isEmpty()) {
            b.append("During: ").append(String.join("; ", events)).append('\n');
        }
        if (causes.isEmpty()) {
            b.append(events.isEmpty() ? "No market news in the 20 minutes before it." : "No headline on it yet.");
        } else {
            b.append("Just before (possible causes, not confirmed):");
            for (Headline h : causes) {
                b.append("\n• ").append(HM.format(h.at())).append(' ').append(shortSource(h)).append(": ")
                        .append(Stories.bareTitle(h.title()));
            }
        }
        return b.toString();
    }

    /** 08:45: overnight cues, today's events, the stories since yesterday's close. */
    public static String preOpen(LocalDate day, String cues, List<String> events, List<Headline> top) {
        StringBuilder b = new StringBuilder("PRE-OPEN · ").append(DAY.format(day)).append('\n');
        if (cues != null && !cues.isBlank()) {
            b.append(cues).append('\n');
        }
        b.append(events.isEmpty() ? "No scheduled events today." : "Today: " + String.join("; ", events)).append('\n');
        appendTop(b, "Since yesterday's close", top);
        return b.toString().trim();
    }

    /** 15:45: the day's moves with their possible causes, the top stories. */
    public static String postClose(LocalDate day, List<String> moves, List<Headline> top, List<String> tonight) {
        StringBuilder b = new StringBuilder("POST-CLOSE · ").append(DAY.format(day)).append('\n');
        b.append(moves.isEmpty() ? "No unusual moves today." : "Unusual moves:\n• " + String.join("\n• ", moves)).append('\n');
        appendTop(b, "Today's main stories", top);
        if (!tonight.isEmpty()) {
            b.append("\nBefore tomorrow's open: ").append(String.join("; ", tonight));
        }
        return b.toString().trim();
    }

    private static void appendTop(StringBuilder b, String title, List<Headline> top) {
        if (top.isEmpty()) {
            b.append(title).append(": nothing market-moving.");
            return;
        }
        b.append(title).append(':');
        for (Headline h : top) {
            String st = stocks(h);
            b.append("\n• ").append(HM.format(h.at())).append(' ').append(shortSource(h)).append(": ")
                    .append(st.isEmpty() ? "" : "[" + st + "] ").append(Stories.bareTitle(h.title()));
        }
    }

    /**
     * The candidate causes of a move at {@code at}: items from 20 minutes before to 2 minutes after, importance 2+ or
     * carried by 2+ outlets, not a bare market wrap (an item about the move itself); nearest in time first, then
     * official, then importance; at most 3.
     */
    public static List<Headline> causes(List<Headline> recent, Instant at) {
        return recent.stream()
                .filter(h -> !h.at().isBefore(at.minus(Duration.ofMinutes(20))) && !h.at().isAfter(at.plus(Duration.ofMinutes(2))))
                .filter(h -> h.importance() >= 2 || h.sources() >= 2)
                .filter(h -> !h.topics().equals(java.util.Set.of("MARKET_MOVE")))
                .sorted(Comparator.comparingLong((Headline h) -> Math.abs(Duration.between(h.at(), at).toMinutes()) / 5)
                        .thenComparing(Headline::tier).thenComparing(Comparator.comparingInt(Headline::importance).reversed()))
                .limit(3).toList();
    }

    /** The top stories of a span for a brief: importance then outlets then recency; one per story; at most {@code n}. */
    public static List<Headline> top(List<Headline> items, int n) {
        return items.stream().sorted(Comparator.comparingInt(Headline::importance).reversed()
                        .thenComparing(Comparator.comparingInt(Headline::sources).reversed())
                        .thenComparing(Headline::at, Comparator.reverseOrder()))
                .limit(n).toList();
    }

    /** "19:42 RBI (official)", "19:42 Reuters", "19:42 Economic Times". */
    static String shortSource(Headline h) {
        return h.publisher() + (h.tier() == Tier.OFFICIAL ? " (official)" : "");
    }

    static String signed(double v, String format) {
        return Double.isNaN(v) ? "?" : (v < 0 ? "−" : "+") + String.format(Locale.ROOT, format, Math.abs(v));
    }

    static String signedPct(double fraction) {
        return Double.isNaN(fraction) ? "?" : (fraction < 0 ? "−" : "+") + pct(Math.abs(fraction));
    }

    static String pct(double fraction) {
        return String.format(Locale.ROOT, "%.2f%%", fraction * 100);
    }
}
