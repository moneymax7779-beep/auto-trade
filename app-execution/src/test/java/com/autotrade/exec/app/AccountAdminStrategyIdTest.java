package com.autotrade.exec.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Fix 30 Nov 2026: an account subscribed to a second version (oi-burst-cross@obc-v31lvoirhe, FE) could not save its
 * strategies on the Accounts page: the id check refused the {@code @}.
 */
class AccountAdminStrategyIdTest {

    @Test
    void aSecondVersionsIdIsAStrategyId() {
        assertThat(AccountAdminController.strategyList(List.of("ma-cross", "oi-burst-cross@obc-v31lvoirhe",
                " oi-burst-cross ", "wall-break-rider@wbr-v1.2")))
                .containsExactly("ma-cross", "oi-burst-cross@obc-v31lvoirhe", "oi-burst-cross", "wall-break-rider@wbr-v1.2");
    }

    @Test
    void otherShapesAreStillRefused() {
        for (String bad : new String[] {"Ma-Cross", "@obc-v31", "oi-burst-cross@", "a@b@c", "x y", "oi-burst-cross@OBC",
                "-ma-cross", "ma-cross;drop"}) {
            assertThatThrownBy(() -> AccountAdminController.strategyList(List.of(bad))).as(bad)
                    .hasMessageContaining("strategy id");
        }
    }
}
