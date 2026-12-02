package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * News is awareness only (docs/plans/2026-12-02-news-awareness-plan.md §1): inside the execution worker only the news
 * and event classes may use it; no trading class reads the news service, store or schema.
 */
class NewsIsolationTest {

    private static final Set<String> NEWS_CLASSES = Set.of("NewsService.java", "NewsStore.java", "NewsFetcher.java",
            "NewsController.java", "MarketEvents.java", "MarketEventReminders.java", "MarketEventsController.java");

    @Test
    void onlyNewsClassesUseNews() throws Exception {
        List<Path> others;
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            others = files.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !NEWS_CLASSES.contains(p.getFileName().toString())).toList();
        }
        assertThat(others).isNotEmpty();
        for (Path p : others) {
            String src = Files.readString(p);
            assertThat(src).as(p.toString()).doesNotContain("NewsService").doesNotContain("NewsStore")
                    .doesNotContain("com.autotrade.news").doesNotContain("from news.").doesNotContain("into news.");
        }
    }
}
