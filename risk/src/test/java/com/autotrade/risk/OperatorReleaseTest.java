package com.autotrade.risk;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;

import org.junit.jupiter.api.Test;

import com.autotrade.config.ThresholdConfig;

/** risk v16 (A-101): one release of the daily-loss switch a day, raising the limit by 10 % of equity. */
class OperatorReleaseTest {

    private static RiskEngine engine(String file, double equity) {
        RiskLimits limits = RiskLimits.from(ThresholdConfig.load(Path.of("..", "config", "risk", file))).withEquity(equity);
        return new RiskEngine(limits, new KillSwitch((scope, e) -> { }));
    }

    @Test
    void v16AllowsOneReleaseThatRaisesTheLimitByTenPercentOfEquity() {
        RiskEngine v16 = engine("paper-risk.v16.yaml", 1_069_295);        // 14 Oct equity
        assertThat(v16.dailyLossLimit()).isCloseTo(235_244.9, within(0.01)); // 22 %
        assertThat(v16.dailyLossReleasesLeft()).isEqualTo(1);
        assertThat(v16.dailyLossLimitAfterRelease()).isCloseTo(342_174.4, within(0.01));
        assertThat(v16.limits().dailyLossAutoRelease()).isTrue();
        assertThat(v16.releaseDailyLoss()).isTrue();
        assertThat(v16.dailyLossLimit()).isCloseTo(342_174.4, within(0.01)); // 32 %
        assertThat(v16.dailyLossReleasesLeft()).isZero();
        assertThat(v16.releaseDailyLoss()).isFalse();                        // the second breach stays locked
        assertThat(v16.dailyLossLimit()).isCloseTo(342_174.4, within(0.01));
    }

    @Test
    void v12ReleasesWithoutRaisingTheLimit() {
        RiskEngine v12 = engine("paper-risk.v12.yaml", 1_069_295);
        assertThat(v12.dailyLossReleasesLeft()).isZero();
        assertThat(v12.limits().dailyLossAutoRelease()).isFalse();
        assertThat(v12.releaseDailyLoss()).isTrue();
        assertThat(v12.dailyLossLimit()).isCloseTo(235_244.9, within(0.01));
    }

    /** 10 Dec 2026, PAPER-1 on v78 (equity about Rs 7.02 L, limit 22 %): six releases were each undone at the next entry. */
    @Test
    void aPersonsReleaseOfTheDailyLossSwitchHoldsForTheRestOfTheDay() {
        KillSwitch kill = new KillSwitch((scope, e) -> { });
        RiskLimits limits = RiskLimits.from(ThresholdConfig.load(Path.of("..", "config", "risk", "paper-risk.v78.yaml")))
                .withEquity(702_135);
        RiskEngine v78 = new RiskEngine(limits, kill);
        Instant at = Instant.parse("2026-12-10T07:40:00Z");
        RiskCheck etr = new RiskCheck("PAPER-1", "expiry-trend-rider", "SENSEX", false, 1, 0, 0, -162_472, 1, 1, 1,
                LocalTime.of(13, 10), 0);

        assertThat(v78.checkEntry(etr, at).reason()).isEqualTo("daily loss limit");
        assertThat(kill.blocking("PAPER-1", "expiry-trend-rider")).isPresent();

        // the release as it was: the switch is off, the next entry engages it again
        kill.release("ACCOUNT:PAPER-1");
        assertThat(v78.releaseDailyLoss()).isTrue();
        assertThat(v78.checkEntry(etr, at).reason()).isEqualTo("daily loss limit");

        // a person's release now overrides the limit for the day: no refusal, no new engagement, even as the loss grows
        kill.release("ACCOUNT:PAPER-1");
        v78.overrideDailyLoss("satyacp99");
        assertThat(v78.dailyLossOverriddenBy()).isEqualTo("satyacp99");
        assertThat(v78.checkEntry(etr, at).approved()).isTrue();
        RiskCheck worse = new RiskCheck("PAPER-1", "wall-break-rider", "SENSEX", false, 1, 0, 0, -300_000, 1, 1, 1,
                LocalTime.of(13, 56), 0);
        assertThat(v78.checkEntry(worse, at).approved()).isTrue();
        assertThat(kill.engaged()).isEmpty();

        // other checks still apply
        RiskCheck late = new RiskCheck("PAPER-1", "expiry-trend-rider", "SENSEX", false, 1, 0, 0, -162_472, 1, 1, 1,
                LocalTime.of(15, 10), 0);
        assertThat(v78.checkEntry(late, at).approved()).isFalse();
    }
}
