package com.autotrade.news;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.autotrade.config.ThresholdConfig;

/** One feed (config/news/news-sources.vN.yaml). */
public record NewsSource(String id, URI url, Tier tier, String publisher, Duration poll, ZoneId zone) {

    /** The file's sources, user agent and read timeout. */
    public record Config(String version, String userAgent, Duration timeout, List<NewsSource> sources) {
    }

    @SuppressWarnings("unchecked")
    public static Config load(Path file) {
        ThresholdConfig c = ThresholdConfig.load(file);
        List<NewsSource> out = new ArrayList<>();
        java.util.Set<String> ids = new java.util.HashSet<>();
        for (Object o : (List<Object>) c.get("sources")) {
            Map<String, Object> m = (Map<String, Object>) o;
            String id = String.valueOf(m.get("id"));
            if (!ids.add(id)) {
                throw new IllegalArgumentException(c.version() + ": source " + id + " twice");
            }
            URI url = URI.create(String.valueOf(m.get("url")));
            if (!"https".equals(url.getScheme())) {
                throw new IllegalArgumentException(c.version() + ": source " + id + " is not https");
            }
            int poll = ((Number) m.get("poll_sec")).intValue();
            out.add(new NewsSource(id, url, Tier.valueOf(String.valueOf(m.get("tier"))), String.valueOf(m.get("publisher")),
                    Duration.ofSeconds(Math.max(30, poll)), ZoneId.of(String.valueOf(m.getOrDefault("zone", "UTC")))));
        }
        long timeout = ((Number) c.get("timeout_sec")).longValue();
        String agent = c.getString("user_agent");
        if (timeout < 1 || timeout > 60 || agent == null || agent.isBlank() || out.isEmpty()) {
            throw new IllegalArgumentException(c.version() + ": timeout_sec 1-60, a user_agent and at least one source");
        }
        return new Config(c.version(), agent, Duration.ofSeconds(timeout), List.copyOf(out));
    }
}
