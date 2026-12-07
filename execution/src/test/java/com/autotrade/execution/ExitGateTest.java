package com.autotrade.execution;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Code review 7 Dec 2026: the account's turn never goes ahead of a person's exit that is already waiting. */
class ExitGateTest {

    @Test
    void aTurnStepDoesNotOvertakeAnExitWaitingForTheGate() throws Exception {
        ExitGate gate = new ExitGate();
        assertThat(gate.tryTurn()).isTrue();                       // the turn's first step holds the gate
        CompletableFuture<Boolean> exit = CompletableFuture.supplyAsync(() -> {
            boolean in = gate.enterExit(Duration.ofSeconds(5));
            if (in) {
                gate.leaveExit();
            }
            return in;
        });
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!gate.exitsWaiting() && System.nanoTime() < until) {
            Thread.onSpinWait();
        }
        assertThat(gate.exitsWaiting()).isTrue();
        gate.endTurn();
        // the turn's next step finds the exit waiting (or already in): it is left for the next turn
        assertThat(gate.tryTurn()).isFalse();
        assertThat(exit.get(5, TimeUnit.SECONDS)).isTrue();
        assertThat(gate.tryTurn()).isTrue();                       // nothing waits or runs: the step goes ahead
        gate.endTurn();
    }

    @Test
    void anExitInsideMovesTheEpochSoAnEarlierReadIsNotJudged() {
        ExitGate gate = new ExitGate();
        long since = gate.epoch();
        assertThat(gate.enterExit(Duration.ZERO)).isTrue();
        assertThat(gate.tryTurn()).isFalse();
        gate.leaveExit();
        assertThat(gate.tryTurnSince(since)).isFalse();
        assertThat(gate.tryTurnSince(gate.epoch())).isTrue();
        gate.endTurn();
    }
}
