package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;

/** News is awareness only: no trading module may depend on it (docs/plans/2026-12-02-news-awareness-plan.md §1). */
class NewsBoundaryTest {

    @Test
    void noTradingModuleDependsOnNews() throws Exception {
        List<String> trading = List.of("features", "strategy-api", "strategy-ecr", "strategy-egb", "risk", "oms", "execution",
                "execution-sim", "broker-api", "account", "research");
        for (String module : trading) {
            Path pom = Path.of("..", module, "pom.xml");
            if (Files.exists(pom)) {
                assertThat(Files.readString(pom)).as(module).doesNotContain("<artifactId>news</artifactId>");
            }
        }
    }
}
