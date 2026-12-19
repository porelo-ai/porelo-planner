package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import org.fuin.porelo.planner.core.ResultTaking.Outcome;
import org.fuin.porelo.planner.core.ResultTaking.Taken;
import org.fuin.porelo.planner.core.porelo.FakeTaskResults;
import org.fuin.porelo.planner.core.porelo.TaskResults.Result;
import org.junit.jupiter.api.Test;

/** How a stage's result is taken from Porelo at its task's end. */
class ResultTakingTest {

    private static final String OFFER = "11111111-1111-4111-8111-111111111111";

    private final FakeTaskResults porelo = new FakeTaskResults();

    private final List<HandedResults.HandIn> handed = new ArrayList<>();

    private final List<String> handedFor = new ArrayList<>();

    private Taken answer = Taken.TAKEN;

    private final ResultTaking taking =
            new ResultTaking(
                    porelo,
                    bytes ->
                            new HandedResults.HandIn(
                                    new HandedResults.File("f", "k", List.of()),
                                    null,
                                    List.of(new String(bytes))),
                    (project, task, offer, handIn) -> {
                        handedFor.add(task);
                        handed.add(handIn);
                        return answer;
                    });

    // Harm: a result Porelo handed is not taken, so the stage's issues never move.
    @Test
    void aHandedResultIsReadAndTakenForItsOffer() {
        porelo.script().then(new Result.Handed("body".getBytes()));
        assertThat(taking.take("example", "t1", "t1", OFFER, false))
                .as("taken")
                .isEqualTo(Outcome.TAKEN);
        assertThat(handed).as("one hand-in").hasSize(1);
        assertThat(handed.getFirst().shape())
                .as("read from Porelo's bytes")
                .containsExactly("body");
        assertThat(porelo.script().calls())
                .as("asked for the task's container")
                .containsExactly(List.of("example", "t1"));
    }

    // Harm: the result is handed in under the container's name, which no offer is bound to, so
    // the stage's issues never move.
    @Test
    void aResultIsAskedForByTheContainerAndHandedInUnderTheTasksOwnName() {
        porelo.script().then(new Result.Handed("body".getBytes()));
        assertThat(taking.take("example", "porelo-ordered_t1", "t1", OFFER, false))
                .as("taken")
                .isEqualTo(Outcome.TAKEN);
        assertThat(porelo.script().calls())
                .as("Porelo is asked for the container's result")
                .containsExactly(List.of("example", "porelo-ordered_t1"));
        assertThat(handedFor)
                .as("the hand-in is of the task's own name, as the task's own hand-in is")
                .containsExactly("t1");
    }

    // Harm: a missing, oversized or unreadable result is no outcome, so the run waits for ever.
    @Test
    void everyResultPoreloKeptNoneOfIsAMissingResultWithItsWord() {
        for (final Result kept :
                List.of(
                        new Result.Missing(),
                        new Result.TooLarge(),
                        new Result.Unreadable(),
                        new Result.NoResultNamed())) {
            porelo.script().then(kept);
            assertThat(taking.take("example", "t1", "t1", OFFER, false))
                    .as("%s taken", kept)
                    .isEqualTo(Outcome.TAKEN);
        }
        assertThat(handed)
                .extracting(HandedResults.HandIn::missing)
                .as("each with its own word")
                .containsExactly(
                        ResultTaking.MISSING,
                        ResultTaking.TOO_LARGE,
                        ResultTaking.UNREADABLE,
                        ResultTaking.NO_RESULT_NAMED);
        assertThat(handed)
                .extracting(HandedResults.HandIn::result)
                .as("none carries a result file")
                .containsOnlyNulls();
    }

    // Harm: an answer Porelo did not give taken as a missing result, losing a result that is there.
    @Test
    void anAnswerNotReadIsAskedAgainAndNoMissingResultIsTaken() {
        porelo.script().then(new Result.NoAnswer());
        assertThat(taking.take("example", "t1", "t1", OFFER, false))
                .as("asked again")
                .isEqualTo(Outcome.NO_ANSWER);
        assertThat(handed).as("nothing handed in").isEmpty();
    }

    // Harm: a result that cannot be recorded now is lost, or taken as missing.
    @Test
    void aHandInThatCannotBeRecordedNowIsAskedAgain() {
        porelo.script().then(new Result.Handed("body".getBytes()));
        answer = Taken.UNAVAILABLE;
        assertThat(taking.take("example", "t1", "t1", OFFER, false))
                .as("asked again")
                .isEqualTo(Outcome.AGAIN);
    }

    // Harm: a result whose texts a person must confirm is saved on a guess, or stalls the run.
    @Test
    void aResultWhoseTextsAreRefusedIsTakenAsMissingWithThatWord() {
        porelo.script().then(new Result.Handed("body".getBytes()));
        final List<Taken> answers = new ArrayList<>(List.of(Taken.TEXTS_REFUSED, Taken.TAKEN));
        final ResultTaking refusing =
                new ResultTaking(
                        porelo,
                        bytes -> new HandedResults.HandIn(null, "x", List.of()),
                        (project, task, offer, handIn) -> {
                            handed.add(handIn);
                            return answers.removeFirst();
                        });
        assertThat(refusing.take("example", "t1", "t1", OFFER, false))
                .as("taken")
                .isEqualTo(Outcome.TAKEN);
        assertThat(handed.getLast().missing())
                .as("with its word")
                .isEqualTo(ResultTaking.TEXTS_REFUSED);
    }

    // Harm: a stopped task whose container Porelo cannot answer for is asked for ever, so its
    // stage never ends.
    @Test
    void noAnswerAfterTheLastAskIsAMissingResultSayingPoreloGaveNone() {
        porelo.script().then(new Result.NoAnswer(), new Result.NoAnswer());

        assertThat(taking.take("example", "t1", "t1", OFFER, false))
                .as("asked again while asks are left")
                .isEqualTo(Outcome.NO_ANSWER);
        assertThat(taking.take("example", "t1", "t1", OFFER, true))
                .as("given up on at the last")
                .isEqualTo(Outcome.TAKEN);

        assertThat(handed)
                .as("one hand-in, a missing result with Porelo's silence as its reason")
                .singleElement()
                .satisfies(in -> assertThat(in.missing()).isEqualTo(ResultTaking.NO_ANSWER));
    }
}
