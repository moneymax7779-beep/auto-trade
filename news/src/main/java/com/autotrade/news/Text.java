package com.autotrade.news;

import java.util.regex.Pattern;

/**
 * Feed text made safe to store and show: HTML tags removed, the common entities decoded, control and bidi-override
 * characters removed, whitespace collapsed and the length capped. Feed text is untrusted data: it is only ever shown,
 * never followed.
 */
public final class Text {

    private static final Pattern TAGS = Pattern.compile("<[^>]{0,2000}>");
    private static final Pattern CONTROL = Pattern.compile("[\\p{Cc}\\p{Cf}&&[^\\n\\t]]");
    private static final Pattern SPACE = Pattern.compile("\\s+");

    private Text() {
    }

    public static String clean(String raw, int max) {
        if (raw == null) {
            return "";
        }
        String s = TAGS.matcher(raw).replaceAll(" ");
        s = s.replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&#039;", "'").replace("&apos;", "'")
                .replace("&reg;", "®").replace("&rsquo;", "’").replace("&lsquo;", "‘").replace("&ndash;", "–")
                .replace("&mdash;", "—");
        s = TAGS.matcher(s).replaceAll(" ");                       // tags that were entity-encoded
        s = s.replace('\u00A0', ' ').replace('\u2007', ' ').replace('\u202F', ' ');   // non-breaking spaces
        s = CONTROL.matcher(s).replaceAll("");
        s = SPACE.matcher(s).replaceAll(" ").trim();
        return s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)).trim() + "…";
    }
}
