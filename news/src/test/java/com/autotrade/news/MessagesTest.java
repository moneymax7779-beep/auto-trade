package com.autotrade.news;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

class MessagesTest {

    private static Headline h(long id, Tier tier, int importance, int sources, String at) {
        return new Headline(id, tier, "P" + id, "Title " + id, "https://x/" + id, Instant.parse(at), importance, Set.of(),
                sources);
    }

    @Test
    void causesAreFromJustBeforeTheMoveOfficialFirstAndAtMostThree() {
        Instant move = Instant.parse("2026-12-04T04:35:00Z");
        List<Headline> recent = List.of(h(1, Tier.MEDIA, 2, 1, "2026-12-04T04:30:00Z"),
                h(2, Tier.OFFICIAL, 3, 1, "2026-12-04T04:30:30Z"), h(3, Tier.WIRE, 2, 4, "2026-12-04T04:33:00Z"),
                h(4, Tier.MEDIA, 1, 1, "2026-12-04T04:34:00Z"),                          // minor, one outlet: not a cause
                h(5, Tier.MEDIA, 2, 1, "2026-12-04T03:50:00Z"),                          // too early
                h(6, Tier.MEDIA, 2, 1, "2026-12-04T04:34:30Z"));
        assertThat(Messages.causes(recent, move)).as("all within 5 minutes: official first").extracting(Headline::id)
                .containsExactly(2L, 3L, 6L);
    }

    @Test
    void aWrapAboutTheMoveItselfIsNotItsCauseAndTheNearestItemComesFirst() {
        Instant move = Instant.parse("2026-12-04T04:35:00Z");
        Headline wrap = new Headline(9, Tier.MEDIA, "ET", "Sensex tanks 500 pts", "https://x/9", Instant.parse(
                "2026-12-04T04:34:00Z"), 1, Set.of("MARKET_MOVE"), 4);
        Headline oldOfficial = h(10, Tier.OFFICIAL, 2, 1, "2026-12-04T04:16:00Z");
        Headline freshWire = h(11, Tier.WIRE, 2, 1, "2026-12-04T04:34:00Z");
        assertThat(Messages.causes(List.of(wrap, oldOfficial, freshWire), move)).extracting(Headline::id)
                .containsExactly(11L, 10L);
    }

    @Test
    void noMessageNamesATrade() {
        Headline o = h(1, Tier.OFFICIAL, 3, 1, "2026-12-04T04:30:00Z");
        String all = Messages.official(o, "The MPC kept the repo rate unchanged.") + Messages.developing(o) + Messages.detail(o) + Messages.preOpen(java.time.LocalDate.of(2026, 12, 4), "",
                List.of("10:00 IST RBI"), List.of(o)) + Messages.postClose(java.time.LocalDate.of(2026, 12, 4), List.of(),
                List.of(o), List.of());
        assertThat(all.toLowerCase()).doesNotContain("buy").doesNotContain("sell").doesNotContain("bullish")
                .doesNotContain("bearish").doesNotContain("target");
    }
}
