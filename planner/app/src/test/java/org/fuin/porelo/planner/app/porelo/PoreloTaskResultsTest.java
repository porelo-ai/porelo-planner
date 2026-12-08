package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.fuin.porelo.planner.app.Refusals;
import org.fuin.porelo.planner.core.porelo.TaskResults.Result;
import org.junit.jupiter.api.Test;

/** How Porelo's Result is answered to the planner's rules. */
class PoreloTaskResultsTest {

    private static Result read(final Map<String, Object> answer) {
        return new PoreloTaskResults(new FakeCalls(method -> answer)).of("example", "t1");
    }

    private static Result refused(final String error) {
        return new PoreloTaskResults(
                        new FakeCalls(
                                method -> {
                                    throw Refusals.of(method, error);
                                }))
                .of("example", "t1");
    }

    // Harm: a result Porelo handed read as another word, or its text changed on the way.
    @Test
    void aHandedResultIsItsTextAsUtf8Bytes() {
        final Result result = read(Map.of("state", "handed", "content", "Größe: M"));
        assertThat(result).as("handed").isInstanceOf(Result.Handed.class);
        assertThat(((Result.Handed) result).bytes())
                .as("the text's bytes")
                .isEqualTo("Größe: M".getBytes(StandardCharsets.UTF_8));
    }

    // Harm: a state Porelo names taken as another, so a missing file counts as a result.
    @Test
    void missingTooLargeAndUnreadableAreEachTheirOwn() {
        assertThat(read(Map.of("state", "missing")))
                .as("missing")
                .isInstanceOf(Result.Missing.class);
        assertThat(read(Map.of("state", "too-large")))
                .as("too large")
                .isInstanceOf(Result.TooLarge.class);
        assertThat(read(Map.of("state", "unreadable")))
                .as("unreadable")
                .isInstanceOf(Result.Unreadable.class);
    }

    // Harm: a word a newer Porelo adds taken as a result or as no answer, so the run waits for
    // ever.
    @Test
    void aStateThisVersionDoesNotKnowIsUnreadable() {
        assertThat(read(Map.of("state", "quarantined")))
                .as("an unknown word")
                .isInstanceOf(Result.Unreadable.class);
    }

    // Harm: a handed file with no text taken as an empty result, or as missing for good.
    @Test
    void aHandedStateWithNoTextIsAskedAgain() {
        assertThat(read(Map.of("state", "handed")))
                .as("no content")
                .isInstanceOf(Result.NoAnswer.class);
        assertThat(read(Map.of("state", "handed", "content", 5)))
                .as("content that is no text")
                .isInstanceOf(Result.NoAnswer.class);
    }

    // Harm: an answer with no state read as a result or as missing, so a result is lost.
    @Test
    void anAnswerWithNoStateIsNoAnswer() {
        assertThat(read(Map.of())).as("no state").isInstanceOf(Result.NoAnswer.class);
        assertThat(read(Map.of("state", 3)))
                .as("a state that is no text")
                .isInstanceOf(Result.NoAnswer.class);
    }

    // Harm: a task started with no result named waited on for ever, or a name no task holds
    // taken as one with a result.
    @Test
    void thePoreloErrorsNameTheirOwnResults() {
        assertThat(refused("NoResultNamed")).isInstanceOf(Result.NoResultNamed.class);
        assertThat(refused("NoSuchTask")).isInstanceOf(Result.Missing.class);
    }

    // Harm: an error this version does not know taken as a missing result, losing one that is
    // there.
    @Test
    void anyOtherErrorOrNoAnswerIsAskedAgain() {
        assertThat(refused("InvalidParameter"))
                .as("another error")
                .isInstanceOf(Result.NoAnswer.class);
        assertThat(new PoreloTaskResults(FakeCalls.silent()).of("example", "t1"))
                .as("porelod does not answer")
                .isInstanceOf(Result.NoAnswer.class);
    }

    // Harm: a name Porelo would take as an option reaches it.
    @Test
    void aContainerNameThatIsNoTaskNameIsNeverSent() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("state", "missing"));
        try {
            new PoreloTaskResults(calls).of("example", "--all");
        } catch (final IllegalArgumentException refusedName) {
            // expected: refused before porelod is asked
        }
        assertThat(calls.asked).as("nothing asked").isEmpty();
    }

    // Harm: the wrong method or the wrong task asked.
    @Test
    void itAsksResultForTheContainer() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("state", "missing"));
        new PoreloTaskResults(calls).of("example", "t1");
        assertThat(calls.asked).as("the call").containsExactly("Result {task=t1}");
    }
}
