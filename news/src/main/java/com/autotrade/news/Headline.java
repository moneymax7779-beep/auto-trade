package com.autotrade.news;

import java.time.Instant;
import java.util.Set;

/** A stored item as messages and the screen show it. {@code at}: published, else first seen. */
public record Headline(long id, Tier tier, String publisher, String title, String link, Instant at, int importance,
                       Set<String> topics, int sources) {
}
