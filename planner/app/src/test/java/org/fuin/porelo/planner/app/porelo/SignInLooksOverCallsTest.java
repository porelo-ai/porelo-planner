package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.ScriptedPorelo;
import org.fuin.porelo.planner.core.porelo.SignInLooks;
import org.junit.jupiter.api.Test;

/** Porelo is asked how its agents are signed in, without starting anything. */
class SignInLooksOverCallsTest {

    // Harm: a start waits for good for an agent Porelo does not know as signed out, unseen.
    @Test
    void eachAgentIsReadAsPoreloCallsItAndAWordNotKnownSaysNothing() {
        final FakeCalls calls =
                new FakeCalls(
                        method ->
                                Map.of(
                                        "signIns",
                                        List.of(
                                                Map.of("agent", "claude", "state", "NOT_SIGNED_IN"),
                                                Map.of("agent", "codex", "state", "SIGNED_IN"),
                                                Map.of("agent", "pi", "state", "VAULT_LOCKED"),
                                                Map.of("agent", "omp", "state", "CANNOT_SAY"),
                                                Map.of("agent", "new", "state", "echo marker"))));

        final SignInLooks.Look look = new SignInLooksOverCalls(calls).look();

        assertThat(look)
                .isEqualTo(
                        new SignInLooks.Look.Answered(
                                Map.of(
                                        "claude", SignInLooks.State.SIGNED_OUT,
                                        "codex", SignInLooks.State.SIGNED_IN,
                                        "pi", SignInLooks.State.VAULT_LOCKED,
                                        "omp", SignInLooks.State.CANNOT_SAY,
                                        "new", SignInLooks.State.CANNOT_SAY)));
        assertThat(calls.asked).as("one call for all").containsExactly("AgentSignIns {}");
    }

    // Harm: a Porelo that restarts makes each waiting start take its issues again.
    @Test
    void noAnswerIsNotTakenForASignIn() {
        final SignInLooks.Look look = new SignInLooksOverCalls(FakeCalls.silent()).look();

        assertThat(look).isEqualTo(new SignInLooks.Look.Unanswered());
    }

    // Harm: a Porelo that refuses the question keeps the start waiting for ever, though Start
    // would say what is wrong.
    @Test
    void aRefusedQuestionLetsTheStartGo() {
        final SignInLooks.Look look =
                new SignInLooksOverCalls(
                                new FakeCalls(
                                        method -> {
                                            throw ScriptedPorelo.refusal(
                                                    method, "echo marker", Map.of());
                                        }))
                        .look();

        assertThat(look).isEqualTo(new SignInLooks.Look.Answered(Map.of()));
    }
}
