package com.autotrade.news;

import java.time.Instant;

/** One entry as a feed gives it, cleaned ({@link Text}); {@code published} null when the feed has no usable date. */
public record FeedItem(String title, String link, Instant published, String summary) {
}
