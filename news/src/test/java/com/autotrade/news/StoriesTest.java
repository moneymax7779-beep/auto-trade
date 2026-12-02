package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class StoriesTest {

    @Test
    void theSameStoryFromTwoOutletsMatchesAndDifferentStoriesDoNot() {
        var a = Stories.words("RBI hikes repo rate by 25 bps to 5.75%, shifts stance - Reuters");
        var b = Stories.words("RBI hikes repo rate by 25 bps to 5.75%; stance shifts");
        var c = Stories.words("Sensex falls 800 points as crude jumps");
        assertThat(Stories.similarity(a, b)).isGreaterThanOrEqualTo(Stories.SAME);
        assertThat(Stories.similarity(a, c)).isLessThan(Stories.SAME);
        assertThat(Stories.bareTitle("Oil jumps - Reuters")).isEqualTo("Oil jumps");
        assertThat(Stories.match(a, b)).isGreaterThanOrEqualTo(Stories.SAME);
        assertThat(Stories.match(Stories.words("Sensex falls 300 points"), Stories.words("Sensex rises 300 points")))
                .as("opposite moves are two stories").isZero();
        assertThat(Stories.match(Stories.words("Rupee falls"), Stories.words("Rupee falls again")))
                .as("too few words in common to be sure").isZero();
    }
}
