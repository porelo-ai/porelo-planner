package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import org.fuin.porelo.planner.core.porelo.TaskStops.Outcome;
import org.junit.jupiter.api.Test;

/** How Porelo's Stop is answered to the planner's rules. */
class PoreloTaskStopsTest {

    private static Outcome stop(final Map<String, Object> answer) {
        return new PoreloTaskStops(new FakeCalls(method -> answer)).stop("example", "t1");
    }

    // Harm: a word Porelo gave read as another, so a held task is taken as stopped.
    @Test
    void eachOutcomePoreloNamesIsTheMatchingOne() {
        assertThat(stop(Map.of("outcome", "STOPPED")))
                .as("stopped")
                .isInstanceOf(Outcome.Stopped.class);
        assertThat(stop(Map.of("outcome", "HOLDS_WORK", "detail", "2 commits")))
                .as("held, with Porelo's words")
                .isEqualTo(new Outcome.HoldsWork("2 commits"));
        assertThat(stop(Map.of("outcome", "NOT_A_TASK")))
                .as("not a task")
                .isInstanceOf(Outcome.NotATask.class);
        assertThat(stop(Map.of("outcome", "NOTHING_TO_STOP")))
                .as("nothing to stop")
                .isInstanceOf(Outcome.NothingToStop.class);
    }

    // Harm: an outcome that is none of the four, or none at all, taken as a stop.
    @Test
    void anyOtherOutcomeOrNoneIsNoAnswer() {
        assertThat(stop(Map.of("outcome", "NOTHING_KNOWS")))
                .as("another word")
                .isInstanceOf(Outcome.NoAnswer.class);
        assertThat(stop(Map.of())).as("no outcome").isInstanceOf(Outcome.NoAnswer.class);
    }

    // Harm: a call that failed taken as an answer that the task is gone.
    @Test
    void aCallThatFailsIsNoAnswer() {
        assertThat(new PoreloTaskStops(FakeCalls.silent()).stop("example", "t1"))
                .as("unknown whether it stopped")
                .isInstanceOf(Outcome.NoAnswer.class);
    }

    // Harm: a name Porelo would take as an option reaches it.
    @Test
    void aContainerNameThatIsNoTaskNameIsNeverSent() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("outcome", "STOPPED"));
        try {
            new PoreloTaskStops(calls).stop("example", "--all");
        } catch (final IllegalArgumentException refused) {
            // expected: refused before porelod is asked
        }
        assertThat(calls.asked).as("nothing asked").isEmpty();
    }
}
