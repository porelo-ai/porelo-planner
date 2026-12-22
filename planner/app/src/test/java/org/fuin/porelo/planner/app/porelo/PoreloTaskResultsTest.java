package org.fuin.porelo.planner.app.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.app.ScriptedPorelo;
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
                                    throw ScriptedPorelo.refusal(
                                            method, error, Map.of("task", "t1"));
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

    // Harm: a handed file with no text asked for for ever, so the stage's end is never taken.
    @Test
    void aHandedStateWithNoTextIsUnreadable() {
        assertThat(read(Map.of("state", "handed")))
                .as("no content")
                .isInstanceOf(Result.Unreadable.class);
    }

    // Harm: a task started with no result named waited on for ever, or a name no task holds
    // taken as one with a result.
    @Test
    void thePoreloErrorsNameTheirOwnResults() {
        assertThat(refused("NoResultNamed")).isInstanceOf(Result.NoResultNamed.class);
        assertThat(refused("NoSuchTask")).isInstanceOf(Result.Missing.class);
    }

    // Harm: an error Porelo answered asked for for ever, with the run at work and no word.
    @Test
    void anErrorPoreloAnsweredIsAnAnswerAndOnlyNoAnswerIsAskedAgain() {
        assertThat(refused("InvalidParameter"))
                .as("an error Porelo gave is a result that cannot be read")
                .isInstanceOf(Result.Unreadable.class);
        assertThat(new PoreloTaskResults(FakeCalls.silent()).of("example", "t1"))
                .as("porelod does not answer: asked again")
                .isInstanceOf(Result.NoAnswer.class);
    }

    // Harm: a file over what the planner takes is read whole, as large as the wire allows.
    @Test
    void aResultOverOneMebibyteIsTooLargeAndOneAtTheBoundIsHanded() {
        assertThat(read(Map.of("state", "handed", "content", "a".repeat(1_048_576))))
                .as("at the bound")
                .isInstanceOf(Result.Handed.class);
        assertThat(read(Map.of("state", "handed", "content", "a".repeat(1_048_577))))
                .as("over the bound")
                .isInstanceOf(Result.TooLarge.class);
        assertThat(read(Map.of("state", "handed", "content", "\u00e4".repeat(524_289))))
                .as("counted in bytes, not characters")
                .isInstanceOf(Result.TooLarge.class);
    }

    // Harm: an answer the contract does not allow read as none is asked for again without end, so
    // the stage's end is never taken.
    @Test
    void anAnswerOutsideTheContractIsAResultThatCannotBeRead() {
        for (final Map<String, Object> answer :
                List.<Map<String, Object>>of(
                        Map.of(),
                        Map.of("content", "Size: M"),
                        Map.of("state", 3),
                        Map.of("state", "handed", "content", 5))) {
            assertThat(
                            new PoreloTaskResults(new FakeCalls(method -> answer, true))
                                    .of("example", "t1"))
                    .as("the answer %s", answer)
                    .isInstanceOf(Result.Unreadable.class);
        }
    }

    // Harm: a name Porelo would take as an option reaches it, or stalls the stage's end.
    @Test
    void aContainerNameThatIsNoTaskNameIsNeverSentAndIsAResultThatCannotBeRead() {
        final FakeCalls calls = new FakeCalls(method -> Map.of("state", "missing"));

        assertThat(new PoreloTaskResults(calls).of("example", "--all"))
                .as("a bad name is no stall")
                .isInstanceOf(Result.Unreadable.class);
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
