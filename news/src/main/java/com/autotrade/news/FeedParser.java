package com.autotrade.news;

import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * RSS 2.0 and Atom feeds into {@link FeedItem}s. Hardened for untrusted input: no DTDs, no external entities, a size
 * cap, at most {@link #MAX_ITEMS} entries, every text cleaned. An entry without a title or an http(s) link is skipped. A
 * feed that is not XML throws {@link IllegalArgumentException}.
 */
public final class FeedParser {

    public static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int MAX_ITEMS = 300;
    private static final DateTimeFormatter LOCAL_RFC = DateTimeFormatter.ofPattern("EEE, d MMM yyyy H:mm[:ss]",
            Locale.ENGLISH);
    private static final DateTimeFormatter LOCAL_RFC_NO_DAY = DateTimeFormatter.ofPattern("d MMM yyyy H:mm[:ss]",
            Locale.ENGLISH);

    private FeedParser() {
    }

    public static List<FeedItem> parse(byte[] body, ZoneId zoneForLocalDates) {
        if (body.length > MAX_BYTES) {
            throw new IllegalArgumentException("feed larger than " + MAX_BYTES + " bytes");
        }
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.IS_COALESCING, true);
        List<FeedItem> out = new ArrayList<>();
        try {
            XMLStreamReader r = factory.createXMLStreamReader(new ByteArrayInputStream(withoutDoctype(stripBom(body))));
            try {
                String title = null, link = null, date = null, summary = null;
                boolean inItem = false;
                int depth = 0, itemDepth = -1;
                while (r.hasNext() && out.size() < MAX_ITEMS) {
                    int ev = r.next();
                    if (ev == XMLStreamConstants.START_ELEMENT) {
                        depth++;
                        String name = r.getLocalName();
                        if (!inItem && (name.equals("item") || name.equals("entry"))) {
                            inItem = true;
                            itemDepth = depth;
                            title = link = date = summary = null;
                        } else if (inItem && depth == itemDepth + 1) {
                            switch (name) {
                                case "title" -> title = text(r);
                                case "link" -> {
                                    String href = r.getAttributeValue(null, "href");   // Atom
                                    String rel = r.getAttributeValue(null, "rel");
                                    if (href != null) {
                                        if (link == null || "alternate".equals(rel)) {
                                            link = href;
                                        }
                                        text(r);
                                    } else {
                                        link = text(r);
                                    }
                                }
                                case "pubDate", "published", "updated", "date" -> {
                                    String d = text(r);
                                    if (date == null || name.equals("pubDate") || name.equals("published")) {
                                        date = d;
                                    }
                                }
                                case "description", "summary" -> summary = text(r);
                                case "guid" -> {
                                    String g = text(r);
                                    if (link == null && g.startsWith("http")) {
                                        link = g;
                                    }
                                }
                                default -> { }
                            }
                            if (r.getEventType() == XMLStreamConstants.END_ELEMENT) {
                                depth--;                                  // text(r) consumed the element's end
                            }
                        }
                    } else if (ev == XMLStreamConstants.END_ELEMENT) {
                        if (inItem && depth == itemDepth) {
                            inItem = false;
                            add(out, title, link, date, summary, zoneForLocalDates);
                        }
                        depth--;
                    }
                }
            } finally {
                r.close();
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("not a readable feed: " + e.getMessage(), e);
        }
        return out;
    }

    private static void add(List<FeedItem> out, String title, String link, String date, String summary, ZoneId zone) {
        String t = Text.clean(title, 300);
        String l = link == null ? "" : link.trim();
        if (t.isEmpty() || !(l.startsWith("https://") || l.startsWith("http://")) || l.length() > 2000) {
            return;
        }
        out.add(new FeedItem(t, l, parseDate(date, zone), Text.clean(summary, 400)));
    }

    /** The feed's date as an instant; null when absent or only a day (SEBI's "02 Dec, 2026 +0530"). */
    static Instant parseDate(String raw, ZoneId zone) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().replaceAll("\\s+", " ");
        try {
            return ZonedDateTime.parse(s, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return OffsetDateTime.parse(s).toInstant();                    // Atom / ISO
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return LocalDateTime.parse(s, LOCAL_RFC).atZone(zone).toInstant();      // RBI: no zone
        } catch (DateTimeParseException ignored) {
            // next form
        }
        try {
            return LocalDateTime.parse(s, LOCAL_RFC_NO_DAY).atZone(zone).toInstant();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static String text(XMLStreamReader r) throws XMLStreamException {
        StringBuilder b = new StringBuilder();
        int depth = 1;
        while (r.hasNext() && depth > 0) {
            int ev = r.next();
            if (ev == XMLStreamConstants.CHARACTERS || ev == XMLStreamConstants.CDATA
                    || ev == XMLStreamConstants.SPACE) {
                if (b.length() < 20_000) {
                    b.append(r.getText());
                }
            } else if (ev == XMLStreamConstants.START_ELEMENT) {
                depth++;
            } else if (ev == XMLStreamConstants.END_ELEMENT) {
                depth--;
            }
        }
        return b.toString();
    }

    private static final java.util.regex.Pattern DOCTYPE = java.util.regex.Pattern.compile("<!DOCTYPE[^>\\[]*(\\[[^\\]]*\\])?\\s*>",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private static final Map<String, String> HTML_ENTITIES = Map.of("&nbsp;", "&#160;", "&rsquo;", "&#8217;", "&lsquo;",
            "&#8216;", "&rdquo;", "&#8221;", "&ldquo;", "&#8220;", "&ndash;", "&#8211;", "&mdash;", "&#8212;", "&hellip;",
            "&#8230;", "&reg;", "&#174;", "&copy;", "&#169;");

    /**
     * A feed that declares a DOCTYPE (review 2 Dec 2026): the declaration is removed, never processed, and HTML entities
     * it would have defined become character references, so the feed reads instead of failing every time.
     */
    static byte[] withoutDoctype(byte[] body) {
        String head = new String(body, 0, Math.min(body.length, 2048), java.nio.charset.StandardCharsets.ISO_8859_1);
        if (!head.toUpperCase(java.util.Locale.ROOT).contains("<!DOCTYPE")) {
            return body;
        }
        String s = new String(body, java.nio.charset.StandardCharsets.UTF_8);
        s = DOCTYPE.matcher(s).replaceFirst("");
        for (Map.Entry<String, String> e : HTML_ENTITIES.entrySet()) {
            s = s.replace(e.getKey(), e.getValue());
        }
        return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static byte[] stripBom(byte[] body) {
        int i = 0;
        if (body.length >= 3 && (body[0] & 0xFF) == 0xEF && (body[1] & 0xFF) == 0xBB && (body[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < body.length && (body[i] == ' ' || body[i] == '\n' || body[i] == '\r' || body[i] == '\t')) {
            i++;
        }
        return i == 0 ? body : java.util.Arrays.copyOfRange(body, i, body.length);
    }
}
