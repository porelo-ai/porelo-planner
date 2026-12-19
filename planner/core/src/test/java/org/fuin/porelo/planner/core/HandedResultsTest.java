package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Order;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.CommandOutcome;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StageResult;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.fuin.porelo.planner.store.Writes;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class HandedResultsTest {

    private static final String WORKING = "In analysis";

    private static final String DONE = "Analyzed";

    // Prevents a forged work record from answering the window, or writing a status line, with a
    // task name or words the planner would never have recorded.
    @Test
    void aRecordedOutcomeWithAForgedTaskOrHiddenCharactersIsRefusedWhenRead() {
        final String offer = "00000000-0000-0000-0000-000000000009";
        HandedResults.validate(
                offer,
                new HandedResults.Handed(
                        HandedResults.REFUSED,
                        "analyze",
                        List.of("AA1"),
                        List.of("plan: x"),
                        "",
                        1,
                        ""));
        final List<HandedResults.Handed> forged =
                List.of(
                        new HandedResults.Handed(
                                HandedResults.SAVED,
                                "bad task\n",
                                List.of("AA1"),
                                List.of(),
                                "",
                                1,
                                ""),
                        new HandedResults.Handed(
                                HandedResults.MISSING,
                                "analyze",
                                List.of("AA1"),
                                List.of(),
                                "gone\u202e",
                                1,
                                ""),
                        new HandedResults.Handed(
                                HandedResults.SAVED,
                                "analyze",
                                List.of("AA1"),
                                List.of(),
                                "",
                                1,
                                "",
                                java.util.Map.of("AA1", java.util.Map.of("Plan", ""))),
                        new HandedResults.Handed(
                                HandedResults.UNSURE,
                                "analyze",
                                List.of("AA1"),
                                List.of(),
                                "",
                                1,
                                "",
                                java.util.Map.of("AA2", java.util.Map.of("Plan", ""))),
                        new HandedResults.Handed(
                                HandedResults.REFUSED,
                                "analyze",
                                List.of("AA1"),
                                List.of("plan: bad\nline"),
                                "",
                                1,
                                ""));
        for (final HandedResults.Handed handed : forged) {
            assertThat(
                            catchThrowableOfType(
                                    IllegalArgumentException.class,
                                    () -> HandedResults.validate(offer, handed)))
                    .as("the forged outcome %s", handed)
                    .isNotNull();
        }
    }

    @Test
    void aDoneEndOfAnAnalysisWithoutAResultLeavesTheIssueInItsWorkingState() {
        // Prevents an issue counted analyzed whose store holds no plan.
        final Stage f = new Stage();
        final Offered offer = f.started();

        f.end(offer);

        assertThat(f.store.state("AA1"))
                .as("an end without a result moves nothing")
                .isEqualTo(WORKING);
        assertThat(f.reason("AA1"))
                .as("the issue asks the person, who may start the stage again")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the one line why")
                .containsExactly(
                        "Issue AA1 of story ST1: its task ended without handing in a result");
        assertThat(f.store.results).as("nothing is saved as a result").isEmpty();
    }

    @Test
    void aStagePorelosHostCouldNotBringBackAsksThePersonWithPorelosReasonAndMovesNothing() {
        // Harm: the person is told the task merely handed in nothing, and never that the restart
        // of the host took it, so the stage is started again without knowing why.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final TaskFollow follow =
                new TaskFollow(
                        offer.offer()::equals,
                        key -> new TaskFollow.Standing("STARTED", false, "workstation"),
                        "workstation",
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC));

        follow.take(
                new TaskFollow.Seen(
                        List.of(
                                new TaskRecord(
                                                "box",
                                                "box",
                                                "example",
                                                null,
                                                List.of(),
                                                Instant.parse("2025-12-31T23:00:00Z"),
                                                null,
                                                null,
                                                List.of(),
                                                offer.offer())
                                        .withRestart(
                                                TaskRecord.AfterRestart.NOT_BACK,
                                                "its certificate has ended"))),
                followed -> f.run.report("task", followed.report()));

        assertThat(f.store.state("AA1")).as("the end moves nothing").isEqualTo(WORKING);
        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the one line says Porelo's reason")
                .singleElement()
                .asString()
                .contains("its certificate has ended");
        assertThat(f.store.results).as("nothing is saved as a result").isEmpty();
    }

    @Test
    void aValidHandInSavesOnceAndTheIssueStandsInItsDoneState() {
        // Prevents an issue counted analyzed whose store holds no plan, and one moved twice.
        final Stage f = new Stage();
        final Offered offer = f.started();

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results)
                .as("one save of the result, from the working state to the rule's done")
                .singleElement()
                .satisfies(
                        result ->
                                assertThat(result.issues())
                                        .as("the saved issue")
                                        .singleElement()
                                        .satisfies(
                                                issue -> {
                                                    assertThat(issue.from())
                                                            .as("from")
                                                            .isEqualTo(WORKING);
                                                    assertThat(issue.to()).as("to").isEqualTo(DONE);
                                                    assertThat(issue.plan())
                                                            .as("the plan")
                                                            .isEqualTo(
                                                                    "Read the code.\nChange it.");
                                                }));
        assertThat(f.store.state("AA1")).as("the issue after the save").isEqualTo(DONE);

        f.end(offer);

        assertThat(f.store.state("AA1")).as("the end moves nothing more").isEqualTo(DONE);
        assertThat(f.store.saves).as("only the start was saved besides the result").isEqualTo(1);
        assertThat(f.reason("AA1")).as("the saved issue asks nobody").isEqualTo("NONE");
        assertThat(f.told).as("no line of why").isEmpty();
    }

    @Test
    void aPlansFirstAndSecondLevelHeadingsOutsideCodeBlocksAreSavedAsThirdLevelOnes() {
        // Prevents a whole analysis lost because its plan opens with a heading of its own.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String plan =
                String.join(
                        "\n",
                        "## AA1: audit the docs",
                        "### Steps",
                        "  # Top",
                        "##",
                        "```text",
                        "## kept in the block",
                        "```",
                        "#hashtag stays");

        final HandedResults.Answer answer =
                f.handIn(offer, hand(file(entry("AA1", plan, "M", "One module.", null))));

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results)
                .as("the saved plan")
                .singleElement()
                .satisfies(
                        result ->
                                assertThat(result.issues().getFirst().plan())
                                        .as("the headings lowered, the code block kept")
                                        .isEqualTo(
                                                String.join(
                                                        "\n",
                                                        "### AA1: audit the docs",
                                                        "### Steps",
                                                        "### Top",
                                                        "###",
                                                        "```text",
                                                        "## kept in the block",
                                                        "```",
                                                        "#hashtag stays")));
        assertThat(f.store.state("AA1")).as("the issue after the save").isEqualTo(DONE);
    }

    @Test
    void anItemOverItsBoundIsSplitAtSentenceEndsAndALineBreakBecomesASpace() {
        // Prevents a whole stage's result lost for one long finding or a wrapped line.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String first = "a".repeat(298) + ".";
        final String second = "b".repeat(199) + "!";
        final String third = "c".repeat(22) + "?";
        final String long524 = first + " " + second + " " + third;
        assertThat(long524.length()).as("the item as long as the one refused live").isEqualTo(524);

        final HandedResults.Answer answer =
                f.handIn(
                        offer,
                        hand(
                                file(
                                        new HandedResults.Entry(
                                                "AA1",
                                                "Plan.",
                                                "M",
                                                "One module.",
                                                null,
                                                List.of("Read\nthe log.", "Short."),
                                                List.of(long524)))));

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.SAVED);
        final StageResult.ForIssue saved = f.store.results.getFirst().issues().getFirst();
        assertThat(saved.findings())
                .as("the long finding split at its sentence ends, each part within 500")
                .containsExactly(first + " " + second, third);
        assertThat(saved.toBeChecked())
                .as("the line break as a space")
                .containsExactly("Read the log.", "Short.");
    }

    @Test
    void aSentenceStartingWithAHashIsKeptWithTheSentenceBeforeItWhenAnItemIsSplit() {
        // Harm: a result refused for an item starting with # that the planner's own split made.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String first = "a".repeat(199) + ".";
        final String second = "b".repeat(199) + ".";
        final String third = "#12 is blocked " + "c".repeat(184) + ".";

        final HandedResults.Answer answer =
                f.handIn(
                        offer,
                        hand(
                                file(
                                        new HandedResults.Entry(
                                                "AA1",
                                                "Plan.",
                                                "M",
                                                "One module.",
                                                null,
                                                null,
                                                List.of(first + " " + second + " " + third)))));

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results.getFirst().issues().getFirst().findings())
                .as("the sentence starting with # joined to the one before it")
                .containsExactly(first, second + " " + third);
    }

    @Test
    void aPlanWhoseLoweredHeadingsPassTheBoundIsRefusedAndNothingIsSaved() {
        // Harm: a plan saved longer than the bound the order names, once its headings are lowered.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String plan = String.join("\n", java.util.Collections.nCopies(6_000, "#"));
        assertThat(plan.length())
                .as("the plan as handed in is within the bound")
                .isLessThanOrEqualTo(HandedResults.MOST_PLAN);

        final WorkRefusal refused =
                catchThrowableOfType(
                        WorkRefusal.class,
                        () ->
                                f.handIn(
                                        offer,
                                        hand(file(entry("AA1", plan, "M", "One module.", null)))));

        assertThat(refused).as("the plan is refused").isNotNull();
        assertThat(faults(refused))
                .as("the faults")
                .anySatisfy(fault -> assertThat(fault).as("a fault").contains(".plan: "));
        assertThat(f.store.results).as("nothing saved").isEmpty();
    }

    @Test
    void aReplayOfASavedHandInWritesNothingAndAnswersTheSame() {
        // Prevents a result saved twice when the window hands it in again.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.handIn(offer, valid());
        final Snapshot record = f.record.value;

        final HandedResults.Answer again =
                f.handIn(offer, hand(file(entry("AA1", null, "XL", "Other.", null))));

        assertThat(again.outcome()).as("the replay's outcome").isEqualTo(HandedResults.SAVED);
        assertThat(again.issues()).as("the replay's issues").containsExactly("AA1");
        assertThat(f.store.results).as("the replay saves nothing").hasSize(1);
        assertThat(f.record.value).as("the replay writes no record").isEqualTo(record);
    }

    @Test
    void aSavedOutcomeAnswersAReplayAfterItsRunIsGone() {
        // Prevents a second save once a new order replaced the run that held the offer.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.handIn(offer, valid());
        final Snapshot record = f.record.value;
        f.record.value =
                new Snapshot(record.generation(), Map.of(), record.ideas(), record.results());

        final HandedResults.Answer again = f.handIn(offer, valid());

        assertThat(again.outcome()).as("the replay's outcome").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("the replay saves nothing").hasSize(1);
    }

    static Stream<Arguments> malformed() {
        return Stream.of(
                Arguments.of(
                        "the wrong kind",
                        new HandedResults.HandIn(
                                new HandedResults.File(
                                        StageOrder.FORMAT,
                                        "ESTIMATE",
                                        List.of(entry("AA1", "Plan.", "M", "Why.", null))),
                                null,
                                List.of()),
                        "kind: "),
                Arguments.of(
                        "another issue",
                        hand(file(entry("AA2", "Plan.", "M", "Why.", null))),
                        "issues[0].id: "),
                Arguments.of(
                        "no plan",
                        hand(file(entry("AA1", null, "M", "Why.", null))),
                        "issues[0].plan: "),
                Arguments.of(
                        "a size of no workflow",
                        hand(file(entry("AA1", "Plan.", "XXL", "Why.", null))),
                        "issues[0].size: "),
                Arguments.of(
                        "an estimate in an analysis",
                        hand(file(entry("AA1", "Plan.", "M", "Why.", 5L))),
                        "issues[0].estimateMinutes: "),
                Arguments.of(
                        "a direction mark",
                        hand(file(entry("AA1", "Plan.", "M", "Why‮.", null))),
                        "issues[0].sizeWhy: "),
                Arguments.of(
                        "a zero-width character in the plan",
                        hand(file(entry("AA1", "Pl​an.", "M", "Why.", null))),
                        "issues[0].plan: "),
                Arguments.of(
                        "a plan leaving a code block open after a heading",
                        hand(file(entry("AA1", "## Top\n```text\n## x", "M", "Why.", null))),
                        "issues: "),
                Arguments.of(
                        "a plan with a tilde fence around a heading",
                        hand(file(entry("AA1", "~~~\n## x\n~~~", "M", "Why.", null))),
                        "issues: "),
                Arguments.of(
                        "one sentence over an item's bound",
                        hand(
                                file(
                                        new HandedResults.Entry(
                                                "AA1",
                                                "Plan.",
                                                "M",
                                                "Why.",
                                                null,
                                                null,
                                                List.of("x".repeat(400) + " " + "y".repeat(200))))),
                        "issues[0].findings[0]: "),
                Arguments.of(
                        "a finding starting with # beside another fault",
                        hand(
                                file(
                                        new HandedResults.Entry(
                                                "AA1",
                                                "Plan.",
                                                "XXL",
                                                "Why.",
                                                null,
                                                null,
                                                List.of("#12 is blocked.")))),
                        "issues[0].findings[0]: "),
                Arguments.of(
                        "a split past the most items",
                        hand(
                                file(
                                        new HandedResults.Entry(
                                                "AA1",
                                                "Plan.",
                                                "M",
                                                "Why.",
                                                null,
                                                Stream.concat(
                                                                Stream.of(
                                                                        "x".repeat(300)
                                                                                + ". "
                                                                                + "y".repeat(300)
                                                                                + "."),
                                                                Stream.generate(() -> "Item.")
                                                                        .limit(19))
                                                        .toList(),
                                                null))),
                        "issues[0].toBeChecked: "),
                Arguments.of(
                        "a plan too long",
                        hand(file(entry("AA1", "x".repeat(20_001), "M", "Why.", null))),
                        "issues[0].plan: "),
                Arguments.of(
                        "a member the format does not name",
                        new HandedResults.HandIn(
                                file(entry("AA1", "Plan.", "M", "Why.", null)),
                                null,
                                List.of(
                                        "issues[0]: It holds a member the result format does not name.")),
                        "issues[0]: "),
                Arguments.of(
                        "a missing reason of two lines",
                        new HandedResults.HandIn(null, "no\nfile", List.of()),
                        "missing: "));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformed")
    void aMalformedResultIsRefusedWritesNothingAndItsReplayAnswersTheSameRefusal(
            final String what, final HandedResults.HandIn handIn, final String field) {
        // Prevents an issue counted analyzed on a result the store cannot hold or the order
        // did not ask for.
        final Stage f = new Stage();
        final Offered offer = f.started();

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, handIn));

        assertThat(refused).as("%s is refused", what).isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("ResultRefused");
        assertThat(faults(refused))
                .as("the faults of %s", what)
                .anySatisfy(fault -> assertThat(fault).as("a fault").startsWith(field));
        assertThat(f.store.results).as("a refused result saves nothing").isEmpty();
        assertThat(f.store.state("AA1")).as("the issue stays").isEqualTo(WORKING);

        final WorkRefusal again =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(again).as("the replay of %s is refused again", what).isNotNull();
        assertThat(faults(again)).as("the replay's faults").isEqualTo(faults(refused));
        assertThat(f.store.results).as("the replay saves nothing").isEmpty();

        f.end(offer);

        assertThat(f.store.state("AA1")).as("the end moves nothing").isEqualTo(WORKING);
        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the line says the result was refused, or why it is missing")
                .singleElement()
                .satisfies(
                        line ->
                                assertThat(line)
                                        .as("the line")
                                        .startsWith(
                                                "Issue AA1 of story ST1: its result was refused: "));
    }

    @Test
    void aMissingResultThenTheEndLeavesTheIssueInItsWorkingStateWithTheReason() {
        // Prevents an issue counted analyzed whose task left no result.
        final Stage f = new Stage();
        final Offered offer = f.started();

        final HandedResults.Answer answer =
                f.handIn(
                        offer, new HandedResults.HandIn(null, "The task left no file.", List.of()));
        f.end(offer);

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.MISSING);
        assertThat(f.store.state("AA1")).as("the issue stays").isEqualTo(WORKING);
        assertThat(f.store.results).as("nothing is saved").isEmpty();
        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the reason")
                .containsExactly(
                        "Issue AA1 of story ST1: its task left no result: The task left no file.");
    }

    @Test
    void anIssueNoLongerInItsWorkingStateIsNotSavedAndAsksThePerson() {
        // Prevents a result saved over an issue a person took over or moved meanwhile.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.change("AA1", issue -> withWorker(issue, Worker.MANUAL));

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("the hand-in is refused").isNotNull();
        assertThat(faults(refused))
                .as("the faults")
                .singleElement()
                .satisfies(fault -> assertThat(fault).as("the fault").startsWith("issues: "));
        assertThat(f.store.results).as("nothing is saved").isEmpty();
        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        final WorkRefusal again =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));
        assertThat(faults(again)).as("the replay's faults").isEqualTo(faults(refused));
    }

    @Test
    void aResultForAnIssueHeldBackMeanwhileIsNotSavedAndSaysWhy() {
        // A result saved over an issue whose parent a hand edit took out of the project would
        // build on what the planner cannot see.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.change(
                "AA1",
                issue ->
                        issue.withWarnings(
                                List.of(org.fuin.porelo.planner.store.Warning.wrongParent())));

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("the hand-in is refused").isNotNull();
        assertThat(faults(refused))
                .as("the faults")
                .containsExactly(
                        "issues: AA1: "
                                + org.fuin.porelo.planner.store.Warning.wrongParent().text());
        assertThat(f.store.results).as("nothing is saved").isEmpty();
    }

    @Test
    void aResultForAnIssueItsTrackerClosedWhileItsTaskRanIsSavedAndLeavesItClosed() {
        // Harm: a finished stage's result dropped because a merge or a person closed its issue on
        // the tracker meanwhile, though only its work is held and the save leaves it closed.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.change(
                "AA1",
                issue ->
                        issue.withWarnings(
                                List.of(
                                        org.fuin.porelo.planner.store.Warning
                                                .closedUnderOpenState())));

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome()).as("the outcome").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("saved once").hasSize(1);
        assertThat(f.store.state("AA1")).as("the issue in its done state").isEqualTo(DONE);
    }

    @Test
    void aStageTaskOverAnIssueHeldBackIsRefusedBeforeItIsGivenItsText() {
        // A task handed the text of an issue the store could not fully read works from it.
        final Stage f = new Stage();
        final WorkOrder.Task task = f.order().tasks().getFirst().task();
        final org.fuin.porelo.planner.store.Board board =
                HeldBoards.warned(
                        f.store.board(),
                        "AA1",
                        org.fuin.porelo.planner.store.Warning.blockerOutsideProject());

        assertThatThrownBy(
                        () ->
                                StageOrder.staged(
                                        board, f.store.work.rules().get(WORKING), WORKING, task))
                .as("the stage is refused")
                .isInstanceOf(WorkRefusal.class)
                .hasMessage(
                        "AA1: "
                                + org.fuin.porelo.planner.store.Warning.blockerOutsideProject()
                                        .text());
    }

    @Test
    void anErrorSavingTheResultIsRecordedAsARefusalAndThrownAsItIs() {
        // Harm: a result left pending with its mark open until a restart, refusing every hand-in
        // of the offer, because the store broke with an Error rather than an exception.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final Error broken = new Error("The store broke");
        f.store.during =
                () -> {
                    throw broken;
                };

        assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                .as("the error as it is")
                .isSameAs(broken);
        assertThat(f.record.marks).as("the mark ended").isEmpty();
        assertThat(f.record.value.results().get(offer.offer()).status())
                .as("recorded as refused")
                .isEqualTo(HandedResults.REFUSED);
    }

    @Test
    void aFailedSaveIsRecordedAsARefusalThatAReplayAnswersWithoutTheStore() {
        // Prevents a result saved twice after a save whose outcome was not seen.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.failure = new StoreException.Unreadable("alpha", "the push was not answered");

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));
        f.store.failure = null;
        final WorkRefusal again =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("the failed save is refused").isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("ResultRefused");
        assertThat(again).as("the replay is refused").isNotNull();
        assertThat(faults(again)).as("the replay's faults").isEqualTo(faults(refused));
        assertThat(f.store.attempts).as("the store was asked once").isEqualTo(1);
        assertThat(f.store.state("AA1")).as("the issue stays").isEqualTo(WORKING);
    }

    // Prevents a finished analysis from being refused for good because the store was busy, a
    // check swapped its board or the person's forge access was missing, when the store wrote
    // nothing and a later hand-in would save it.
    @Test
    void aSaveTheStoreDidNotStartIsAnsweredTryLaterAndALaterHandInSavesIt() {
        for (final StoreException passing :
                List.<StoreException>of(
                        new StoreException.Busy("alpha"),
                        new StoreException.StaleRevision("r2"),
                        new StoreException.NoForgeAccess("https://github.com", "Projects"))) {
            final Stage f = new Stage();
            final Offered offer = f.started();
            f.store.failure = passing;

            final StoreException told =
                    catchThrowableOfType(StoreException.class, () -> f.handIn(offer, valid()));
            if (passing instanceof StoreException.StaleRevision) {
                assertThat(told)
                        .as("a board that keeps moving is told as busy, tried again later too")
                        .isInstanceOf(StoreException.Busy.class);
            } else {
                assertThat(told)
                        .as("the store's own answer, which the window tries again later")
                        .isSameAs(passing);
            }
            f.store.failure = null;
            f.handIn(offer, valid());

            assertThat(f.store.results).as("saved once, by the later hand-in").hasSize(1);
            assertThat(f.store.state("AA1")).as("the issue in its done state").isEqualTo(DONE);
        }
    }

    static Stream<StoreException> passing() {
        return Stream.of(
                new StoreException.RateLimited(
                        "alpha", "slow down", java.time.Duration.ofSeconds(30)),
                new StoreException.Unreachable("alpha", "the connection was refused"),
                new StoreException.Changed(List.of("AA1")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("passing")
    void aResultTheTrackerDidNotTakeThisTimeIsSavedOnceByALaterHandIn(
            final StoreException passing) {
        // Harm: a finished stage's work lost for good, since a limit, an outage or an edit of the
        // moment was recorded as the result's own refusal and answered to every later hand-in.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.failure = passing;

        assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                .as("the store's own answer, so the hand-in is tried again")
                .isSameAs(passing);
        assertThat(
                        WorkRun.awaitsResult(
                                f.record.value,
                                f.record.value.runs().get("ST1").offers().getFirst()))
                .as("the result is still awaited, so the task's end is held for it")
                .isTrue();
        f.store.failure = null;
        final HandedResults.Answer answer = f.handIn(offer, valid());
        f.handIn(offer, valid());

        assertThat(answer.outcome()).as("the later hand-in").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("saved once").hasSize(1);
        assertThat(f.store.state("AA1")).as("the issue in its done state").isEqualTo(DONE);
    }

    static Stream<StoreException> unanswered() {
        final StoreException unreachable =
                new StoreException.Unreachable("alpha", "the answer was lost");
        final StoreException partly =
                new StoreException.PartlySaved(
                        "alpha", List.of(), "the tracker did not say whether it was written");
        partly.initCause(new StoreException.Unreachable("alpha", "the answer was lost"));
        return Stream.of(unreachable, partly);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("unanswered")
    void aResultWrittenWithItsAnswerLostCountsAsSavedOnTheNextHandInAndIsNotWrittenTwice(
            final StoreException lost) {
        // Harm: a result the tracker wrote is refused because its issue stands in the done state
        // already, or is written a second time over a board that does not show the first write.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.lost = lost;
        assertThat(catchThrowable(() -> f.handIn(offer, valid()))).as("no answer").isSameAs(lost);
        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("the board held does not show the write")
                .isEqualTo(WORKING);

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome()).as("the next hand-in").isEqualTo(HandedResults.SAVED);
        assertThat(answer.board().issue("AA1").orElseThrow().state())
                .as("the board answered")
                .isEqualTo(DONE);
        assertThat(f.store.results).as("written once").hasSize(1);
        assertThat(f.store.sentOnAnOldBoard)
                .as("no try is sent on a board not read anew")
                .isFalse();
    }

    @Test
    void aResultWrittenInPartBeforeItsAccessEndedAsksThePersonAndIsSavedByALaterHandIn() {
        // Harm: the issue written makes the next hand-in be refused for good, or the person never
        // learns that a token is what the rest waits for.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final StoreException partly =
                new StoreException.PartlySaved("alpha", List.of(), "a part is written");
        partly.initCause(new StoreException.NoForgeAccess("https://github.com", null));
        f.store.lost = partly;

        assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                .as("the store's own answer, so the hand-in is tried again")
                .isSameAs(partly);
        assertThat(f.reason("AA1")).as("the ask").isEqualTo(WorkRun.RESULT_WAITS);

        assertThat(f.handIn(offer, valid()).outcome())
                .as("the later hand-in")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("written once").hasSize(1);
        assertThat(f.reason("AA1")).as("nothing asked").isNotEqualTo(WorkRun.RESULT_WAITS);
    }

    @Test
    void aResultWhoseWriteMayStandStaysSoOverALaterRefusalForTheForgeAccess() {
        // Harm: a refusal before writing, met by a later try, makes the planner forget that the
        // first one may stand, so the result the tracker holds is refused.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.lost = new StoreException.Unreachable("alpha", "the answer was lost");
        catchThrowable(() -> f.handIn(offer, valid()));
        for (final StoreException refused :
                List.<StoreException>of(
                        new StoreException.NoForgeAccess("https://github.com", null),
                        new StoreException.Busy("alpha"))) {
            f.store.failure = refused;
            assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                    .as("the later refusal")
                    .isSameAs(refused);
        }
        f.store.failure = null;

        assertThat(f.handIn(offer, valid()).outcome())
                .as("the hand-in after them")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("written once").hasSize(1);
    }

    @Test
    void aResultWhoseWriteMayStandWaitsWhileTheBoardCannotBeReadAnew() {
        // Harm: a try judged on the old board while the tracker is still away.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.lost = new StoreException.Unreachable("alpha", "the answer was lost");
        catchThrowable(() -> f.handIn(offer, valid()));
        final StoreException away = new StoreException.Unreachable("alpha", "still away");
        f.store.unread = away;

        assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                .as("the board's read failed")
                .isSameAs(away);
        assertThat(f.store.attempts).as("no second try was sent").isEqualTo(1);
        f.store.unread = null;

        assertThat(f.handIn(offer, valid()).outcome())
                .as("the hand-in once the board is read")
                .isEqualTo(HandedResults.SAVED);
    }

    @Test
    void aResultWhoseWriteMayStandIsRefusedOnceAPersonMovedItsIssueElsewhere() {
        // Harm: a resend over a person's own move.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.failure = new StoreException.Unreachable("alpha", "the connection was refused");
        catchThrowable(() -> f.handIn(offer, valid()));
        f.store.failure = null;
        f.store.change("AA1", i -> ResultStore.inState(i, "Backlog"));

        assertThat(catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid())))
                .as("the issue left the stage")
                .isNotNull();
        assertThat(f.store.results).as("nothing written").isEmpty();
        assertThat(f.store.state("AA1")).as("the person's move").isEqualTo("Backlog");
    }

    @Test
    void anEditBetweenTheWorkingOutAndTheWriteIsWorkedOutAnewAndTheEditStays() {
        // Harm: a person's edit of the moment refuses a finished stage's result until somebody
        // hands it in again, or the result is written over the edit.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.during =
                () -> {
                    f.store.change("AA1", issue -> withWorker(issue, Worker.AGENT, "Edited."));
                    throw new StoreException.Changed(List.of("AA1"));
                };

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome()).as("the one hand-in").isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("written once").hasSize(1);
        assertThat(f.store.attempts).as("the refused try and the one after it").isEqualTo(2);
        assertThat(f.store.current.issue("AA1").orElseThrow().title())
                .as("the person's edit")
                .isEqualTo("Edited.");
        assertThat(f.reason("AA1")).as("nobody is asked").isEqualTo("NONE");
    }

    @Test
    void aResultTheQueueDoesNotEndIsHandedInAgainAndSaved() {
        // Harm: a result the queue holds, or whose group still runs, is recorded as refused, so
        // the finished stage's work is lost and its task is told to stop.
        final java.util.Map<String, Supplier<CommandOutcome>> ends =
                java.util.Map.of(
                        "held, it may stand",
                        () ->
                                new CommandOutcome.Held(
                                        List.of(), List.of(), "The answer was lost.", true),
                        "held, nothing written",
                        () ->
                                new CommandOutcome.Held(
                                        List.of(), List.of(), "The disk is full.", false),
                        "its group runs already",
                        () -> {
                            throw new IllegalArgumentException("The group is queued already.");
                        });
        ends.forEach(
                (why, end) -> {
                    final Stage f = new Stage();
                    final Offered offer = f.started();
                    f.queue.result = end;

                    assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                            .as("the hand-in: %s", why)
                            .isNotNull();

                    assertThat(f.handIn(offer, valid()).outcome())
                            .as("the hand-in after it: %s", why)
                            .isEqualTo(HandedResults.SAVED);
                    assertThat(f.store.results).as("written once: %s", why).hasSize(1);
                });
    }

    @Test
    void aResultThatMeetsAChangeEachTimeIsSentAgainThreeTimesAndWaitsForALaterHandIn() {
        // Harm: an issue edited without end keeps one hand-in trying for ever, or its result is
        // lost for good.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final StoreException changed = new StoreException.Changed(List.of("AA1"));
        f.store.failure = changed;

        assertThat(catchThrowable(() -> f.handIn(offer, valid()))).as("told").isSameAs(changed);
        assertThat(f.store.attempts).as("the first try and three more").isEqualTo(4);
        f.store.failure = null;

        assertThat(f.handIn(offer, valid()).outcome())
                .as("the later hand-in")
                .isEqualTo(HandedResults.SAVED);
    }

    @Test
    void aResultWhoseIssueLeftTheStageBeforeItsWriteAsksThePerson() {
        // Harm: a result written over a person's own move, or refused with nobody told.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.during =
                () -> {
                    f.store.change("AA1", issue -> ResultStore.inState(issue, "Backlog"));
                    throw new StoreException.Changed(List.of("AA1"));
                };

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("the hand-in is refused").isNotNull();
        assertThat(faults(refused))
                .as("why")
                .containsExactly("issues: AA1 no longer stands in " + WORKING + ".");
        assertThat(f.store.results).as("nothing written").isEmpty();
        assertThat(f.store.state("AA1")).as("the person's move").isEqualTo("Backlog");
        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aResultThatMayStandWhenItsTaskIsStoppedAsksThePerson() {
        // Harm: the task that would hand the result in again is gone, and the story shows no
        // mark under Needs you, so its issue stands in its working state unseen.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.lost = new StoreException.Unreachable("alpha", "the answer was lost");
        catchThrowable(() -> f.handIn(offer, valid()));
        assertThat(f.reason("AA1")).as("its task hands it in again").isEqualTo("NONE");

        f.stopped(offer);

        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the line why")
                .containsExactly(
                        "Issue AA1 of story ST1: the tracker did not say whether its result was"
                                + " saved");

        assertThat(f.handIn(offer, valid()).outcome())
                .as("a hand-in after all")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.reason("AA1")).as("nothing asked any more").isEqualTo("NONE");
    }

    @Test
    void aResultNotSavedOnceItsTaskIsStoppedDuringTheSaveAsksThePerson() {
        // Harm: the end came while the save ran and asked nothing; the save then ends without
        // an answer or refused for the moment, and no one hands the result in again.
        for (final StoreException ends :
                List.<StoreException>of(
                        new StoreException.Unreachable("alpha", "the answer was lost"),
                        new StoreException.Busy("alpha"))) {
            final Stage f = new Stage();
            final Offered offer = f.started();
            f.store.during =
                    () -> {
                        f.stopped(offer);
                        throw ends;
                    };

            assertThat(catchThrowable(() -> f.handIn(offer, valid()))).as("told").isSameAs(ends);

            assertThat(f.reason("AA1"))
                    .as("the issue asks the person after %s", ends)
                    .isEqualTo("NEXT_STEP_UNAVAILABLE");
            assertThat(f.handIn(offer, valid()).outcome())
                    .as("a hand-in after all")
                    .isEqualTo(HandedResults.SAVED);
        }
    }

    @Test
    void aResultRefusedForTheForgeAccessIsSavedByAHandInAfterItsTaskEnded() {
        // Harm: a finished analysis lost as missing because its task ended before the person
        // handed a token on, though the store wrote nothing and the result could still be saved.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final StoreException refused = new StoreException.NoForgeAccess("https://github.com", null);
        f.store.failure = refused;
        assertThat(catchThrowableOfType(StoreException.class, () -> f.handIn(offer, valid())))
                .as("the forge's refusal, which the window answers with the offer of a token")
                .isSameAs(refused);
        f.end(offer);
        f.store.failure = null;

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome())
                .as("the outcome of the hand-in after the end")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("saved once, by the later hand-in").hasSize(1);
        assertThat(f.store.state("AA1")).as("the issue in its done state").isEqualTo(DONE);
        assertThat(f.told).as("no line says the result is missing").isEmpty();
    }

    @Test
    void aResultHandedInAfterAnEndTheStoreRefusedBeforeWritingIsSaved() {
        // Harm: a finished analysis lost as not at work because the save of its task's end was
        // refused before the store wrote anything, though the result could still be saved.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.end(offer);
        f.endRefusedBeforeWriting(offer, new StoreException.Busy("alpha"));

        final HandedResults.Answer answer = f.handIn(offer, valid());

        assertThat(answer.outcome())
                .as("the outcome of the hand-in after the refused end")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.store.results).as("saved once, by the later hand-in").hasSize(1);
        assertThat(f.store.state("AA1")).as("the issue in its done state").isEqualTo(DONE);
    }

    @Test
    void aResultThatWaitsForTheForgeAccessAsksThePersonOnceAndTheSaveClearsIt() {
        // Harm: a finished stage's result waits and is asked for again with no word to the person,
        // who never learns that a token is what the issue lacks.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        assertThat(catchThrowableOfType(StoreException.class, () -> f.handIn(offer, valid())))
                .as("the forge's refusal comes back as it did")
                .isNotNull();

        assertThat(f.reason("AA1"))
                .as("the issue asks the person for the result's sake")
                .isEqualTo(WorkRun.RESULT_WAITS);
        final var asked = f.record.value;

        assertThat(catchThrowableOfType(StoreException.class, () -> f.handIn(offer, valid())))
                .as("the second try is refused the same way")
                .isNotNull();
        assertThat(f.record.value.runs())
                .as("the ask is recorded once, not again at each try")
                .isEqualTo(asked.runs());

        f.store.failure = null;
        f.handIn(offer, valid());

        assertThat(f.reason("AA1"))
                .as("once the result is saved nothing is asked for it")
                .isNotEqualTo(WorkRun.RESULT_WAITS);
    }

    private static Offered waiting(final Stage f) {
        final Offered offer = f.started();
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        assertThat(catchThrowableOfType(StoreException.class, () -> f.handIn(offer, valid())))
                .as("the forge's refusal comes back as it did")
                .isNotNull();
        assertThat(f.reason("AA1"))
                .as("the result waits, so the issue asks the person")
                .isEqualTo(WorkRun.RESULT_WAITS);
        f.store.failure = null;
        return offer;
    }

    @Test
    void aLaterHandInRefusedForItsTextsEndsTheAskThatItsResultWaits() {
        // Harm: the issue keeps saying its result waits for the forge, though the result is
        // refused for good and no access will change that.
        final Stage f = new Stage();
        final Offered offer = waiting(f);

        assertThat(
                        catchThrowableOfType(
                                WorkRefusal.class,
                                () ->
                                        f.handIn(
                                                offer,
                                                hand(
                                                        file(
                                                                entry(
                                                                        "AA1",
                                                                        "x".repeat(20_001),
                                                                        "M",
                                                                        "Why.",
                                                                        null))))))
                .as("the hand-in is refused")
                .isNotNull();

        assertThat(f.reason("AA1"))
                .as("the reason that holds now, not the wait")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the text that says why is told, as the other next-step texts are")
                .anyMatch(
                        line -> line.startsWith("Issue AA1 of story ST1: its result was refused"));
    }

    @Test
    void aLaterHandInThatSaysTheResultIsMissingEndsTheAskThatItsResultWaits() {
        // Harm: the issue keeps saying its result waits for the forge after the task said it left
        // none.
        final Stage f = new Stage();
        final Offered offer = waiting(f);

        f.handIn(offer, new HandedResults.HandIn(null, "The task left no file.", List.of()));

        assertThat(f.reason("AA1"))
                .as("the reason that holds now, not the wait")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the text that says why is told, as the other next-step texts are")
                .anyMatch(line -> line.startsWith("Issue AA1 of story ST1: its result is missing"));
    }

    @Test
    void aLaterHandInThatTheStoreRefusesForGoodEndsTheAskThatItsResultWaits() {
        // Harm: the issue keeps saying its result waits for the forge after the store refused it
        // for another reason.
        final Stage f = new Stage();
        final Offered offer = waiting(f);
        f.store.failure = new StoreException.NotSavable("AA1", "echo marker");

        assertThat(catchThrowable(() -> f.handIn(offer, valid())))
                .as("the hand-in is refused")
                .isNotNull();

        assertThat(f.reason("AA1"))
                .as("the reason that holds now, not the wait")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        assertThat(f.told)
                .as("the text that says why is told, as the other next-step texts are")
                .anyMatch(
                        line -> line.startsWith("Issue AA1 of story ST1: its result was refused"));
    }

    private static void finish(
            final java.util.concurrent.CountDownLatch[] held,
            final java.util.concurrent.CompletableFuture<Void> starting)
            throws Exception {
        held[1].countDown();
        catchThrowable(() -> starting.get(5, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    void aResultThatWaitsForTheForgeWhileAnotherOffersSaveIsInFlightStillAsksOnceThatSaveLands()
            throws Exception {
        // Harm: the result's outcome is lost to the save in flight, which settles with the run as
        // it read it, or the result is left pending for the repair to refuse.
        final Stage f = new Stage();
        f.twoRepositories();
        final var offers = f.order().tasks();
        final Offered first = offers.get(0);
        final Offered second = offers.get(1);
        f.start(first);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        final var held = f.queue.holdNext();

        final var starting = f.handInBesideAHeldStart(first, second, held, valid(), null);
        finish(held, starting);

        assertThat(f.record.value.results().get(first.offer()).status())
                .as(
                        "the result waits, it is not left pending: %s",
                        f.record.value.results().get(first.offer()).faults())
                .isEqualTo(HandedResults.WAITING);
        assertThat(f.reason("AA1"))
                .as("the issue asks for the result's sake after the save landed")
                .isEqualTo(WorkRun.RESULT_WAITS);
    }

    @Test
    void aResultSavedWhileAnotherOffersSaveIsInFlightStaysClearedOfItsAskWhenThatSaveLands()
            throws Exception {
        // Harm: the ask that the saved result cleared comes back with the save in flight, and
        // nothing clears it again.
        final Stage f = new Stage();
        f.twoRepositories();
        final var offers = f.order().tasks();
        final Offered first = offers.get(0);
        final Offered second = offers.get(1);
        f.start(first);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        catchThrowable(() -> f.handIn(first, valid()));
        assertThat(f.reason("AA1")).as("it waits first").isEqualTo(WorkRun.RESULT_WAITS);
        f.store.failure = null;
        final var held = f.queue.holdNext();

        final var starting = f.handInBesideAHeldStart(first, second, held, valid(), null);
        finish(held, starting);

        assertThat(f.reason("AA1"))
                .as("nothing is asked after the result saved")
                .isNotEqualTo(WorkRun.RESULT_WAITS);
        assertThat(f.run.work("ST1").issues().get("AA1").needsYou()).isFalse();
    }

    @Test
    void aSaveInFlightThatHaltsTheRunStaysHaltedOverTheResultsChangeOfAnAsk() throws Exception {
        // Harm: the run's halt, which must ask the person for every issue, is silenced for the
        // issue whose result settled meanwhile.
        final Stage f = new Stage();
        f.twoRepositories();
        final var offers = f.order().tasks();
        final Offered first = offers.get(0);
        final Offered second = offers.get(1);
        f.start(first);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        catchThrowable(() -> f.handIn(first, valid()));
        f.store.failure = null;
        final var held = f.queue.holdNext();

        final var starting =
                f.handInBesideAHeldStart(
                        first,
                        second,
                        held,
                        valid(),
                        new StoreException.Unreachable("alpha", "echo marker"));
        finish(held, starting);

        assertThat(f.run.work("ST1").halted()).as("the run halted").isTrue();
        assertThat(f.reason("AA1")).as("the halt wins").isEqualTo("SAVE_REFUSED");
        assertThat(f.reason("AA2")).as("the halt wins here too").isEqualTo("SAVE_REFUSED");
    }

    @Test
    void aResultThatWaitsWhileASaveInFlightHaltsTheRunLeavesTheHaltAsTheReason() throws Exception {
        // Harm: a halted run's issue says its result waits for the forge, which no hand-in can
        // clear since the halted run takes none.
        final Stage f = new Stage();
        f.twoRepositories();
        final var offers = f.order().tasks();
        final Offered first = offers.get(0);
        final Offered second = offers.get(1);
        f.start(first);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        final var held = f.queue.holdNext();

        final var starting =
                f.handInBesideAHeldStart(
                        first,
                        second,
                        held,
                        valid(),
                        new StoreException.Unreachable("alpha", "echo marker"));
        finish(held, starting);

        assertThat(f.reason("AA1")).as("the halt wins").isEqualTo("SAVE_REFUSED");
    }

    @Test
    void aSaveInFlightRefusedBeforeWritingKeepsTheResultsChangeOfAnAsk() throws Exception {
        // Harm: a start the store refused before it wrote anything restores the run as it read it,
        // and with it the ask the saved result cleared.
        final Stage f = new Stage();
        f.twoRepositories();
        final var offers = f.order().tasks();
        final Offered first = offers.get(0);
        final Offered second = offers.get(1);
        f.start(first);
        f.store.failure = new StoreException.NoForgeAccess("https://github.com", null);
        catchThrowable(() -> f.handIn(first, valid()));
        f.store.failure = null;
        final var held = f.queue.holdNext();

        f.queue.answer =
                new org.fuin.porelo.planner.store.CommandOutcome.Held(List.of(), List.of(), "held");
        final var starting = f.handInBesideAHeldStart(first, second, held, valid(), null);
        finish(held, starting);

        assertThat(f.run.work("ST1").halted())
                .as("not halted by a refusal before writing")
                .isFalse();
        assertThat(f.reason("AA1"))
                .as("the cleared ask stays cleared")
                .isNotEqualTo(WorkRun.RESULT_WAITS);
    }

    @Test
    void aResultHandedInAgainWhileItsSaveRunsIsRefusedAsInFlightAndWritesNothing() {
        // Harm: a result told lost, and recorded refused for good, while its own save is still
        // at the store.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.record.value =
                HandedResults.pending(
                        f.record.value,
                        offer.offer(),
                        "task",
                        List.of("AA1"),
                        java.util.UUID.randomUUID().toString(),
                        java.util.Map.of());
        final Snapshot before = f.record.value;

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("the hand-in is refused").isNotNull();
        assertThat(faults(refused)).as("the fault").containsExactly(HandedResults.IN_FLIGHT);
        assertThat(f.store.attempts).as("the store is not asked").isZero();
        assertThat(f.record.value).as("nothing is written").isEqualTo(before);
    }

    @Test
    void anEndWhileItsResultsSaveRunsAsksNothingOfTheOwnerAccount() {
        // Harm: a stage's end, arriving while its result's save is at the store, stamps its
        // issues under Needs you as if no result came, though the save moves them.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.record.value =
                HandedResults.pending(
                        f.record.value,
                        offer.offer(),
                        "task",
                        List.of("AA1"),
                        java.util.UUID.randomUUID().toString(),
                        java.util.Map.of());

        f.end(offer);

        assertThat(f.run.work("ST1").issues().get("AA1").needsYou())
                .as("the issue asks nothing while its result is saved")
                .isFalse();
        assertThat(f.told).as("no line says the result did not end").isEmpty();
    }

    @Test
    void atOpenAResultLeftPendingIsHandedInAgainAndWrittenOnce() {
        // Harm: the planner stopped during a result's save, and the finished stage's work is
        // refused for good, or stays pending so nobody may hand it in again.
        for (final String save : List.of(java.util.UUID.randomUUID().toString(), "")) {
            final Stage f = new Stage();
            final Offered offer = f.started();
            f.record.value =
                    HandedResults.pending(
                            f.record.value,
                            offer.offer(),
                            "task",
                            List.of("AA1"),
                            save,
                            java.util.Map.of());

            f.run.repair();

            assertThat(f.record.value.results().get(offer.offer()).status())
                    .as("the pending save, named or not, may stand")
                    .isEqualTo(HandedResults.UNSURE);
            assertThat(f.store.attempts).as("the store is not asked at open").isZero();
            assertThat(
                            WorkRun.awaitsResult(
                                    f.record.value,
                                    f.record.value.runs().get("ST1").offers().getFirst()))
                    .as("its task hands it in again")
                    .isTrue();
            assertThat(f.handIn(offer, valid()).outcome())
                    .as("the later hand-in")
                    .isEqualTo(HandedResults.SAVED);
            assertThat(f.store.results).as("written once").hasSize(1);
        }
    }

    @Test
    void atOpenAResultTheQueueKeptWrittenCountsAsSaved() {
        // Harm: a result written before the stop is written again over what a person edited since.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String save = java.util.UUID.randomUUID().toString();
        f.record.value =
                HandedResults.pending(
                        f.record.value,
                        offer.offer(),
                        "task",
                        List.of("AA1"),
                        save,
                        java.util.Map.of());
        f.queue.known.put(
                save, new org.fuin.porelo.planner.store.CommandQueue.Known.Written(List.of("AA1")));

        f.run.repair();

        assertThat(f.record.value.results().get(offer.offer()).status())
                .as("the result")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.handIn(offer, valid()).outcome())
                .as("a hand-in after it")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.store.attempts).as("the store is not asked").isZero();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "body, true, UNSURE",
        "THEIRS:Plan, true, REFUSED",
        "body, false, REFUSED"
    })
    void atOpenAResultIsRefusedForAChangeOfItsOwnPartsAloneWhereItIsKnownHowTheyStood(
            final String place, final boolean known, final String status) {
        // Harm: a title edited as the planner started has the finished work refused for good, or
        // a result nobody can judge any more is sent over a person's plan.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String save = java.util.UUID.randomUUID().toString();
        final java.util.Map<String, java.util.Map<String, String>> stood =
                known ? java.util.Map.of("AA1", java.util.Map.of("Plan", "")) : java.util.Map.of();
        f.record.value =
                HandedResults.pending(
                        f.record.value, offer.offer(), "task", List.of("AA1"), save, stood);
        f.queue.known.put(
                save,
                new org.fuin.porelo.planner.store.CommandQueue.Known.Untold(
                        List.of(), java.util.Map.of("AA1", List.of(place))));

        f.run.repair();

        final HandedResults.Handed handed = f.record.value.results().get(offer.offer());
        assertThat(handed.status()).as("the result").isEqualTo(status);
        assertThat(handed.stood())
                .as("how its parts stood, kept until it is told for good")
                .isEqualTo(status.equals("UNSURE") ? stood : java.util.Map.of());
    }

    @Test
    void atOpenALateResultTheQueueKeptWrittenAsksNothingAnyMore() {
        // Harm: the issues stand in their done state and ask the person for a step that was made,
        // and nothing ever clears them.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.end(offer);
        assertThat(f.reason("AA1"))
                .as("the task ended without its result")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
        final String save = java.util.UUID.randomUUID().toString();
        f.record.value =
                HandedResults.pending(
                        f.record.value,
                        offer.offer(),
                        "task",
                        List.of("AA1"),
                        save,
                        java.util.Map.of());
        f.queue.known.put(
                save, new org.fuin.porelo.planner.store.CommandQueue.Known.Written(List.of("AA1")));

        f.run.repair();

        assertThat(f.record.value.results().get(offer.offer()).status())
                .as("the result")
                .isEqualTo(HandedResults.SAVED);
        assertThat(f.reason("AA1")).as("the issue asks nothing").isEqualTo("NONE");
    }

    @Test
    void aResultIsSavedWithTheFiguresThePlannerHasOfItsStage() {
        // Harm: the tracker is asked what a task took, which only the planner knows; or the
        // figures are lost.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.entry =
                new org.fuin.porelo.planner.store.StageEntry(
                        "task/1:1", "plan", "done", "agent", "model", "high", 7, 2, Map.of());

        f.handIn(offer, valid());

        assertThat(f.store.savedWith).isEqualTo(f.store.entry);
    }

    @Test
    void aResultWhoseCommandsCannotBeBuiltIsRefusedWithItsReasonAndSentNowhere() {
        // Harm: a save that never left the planner is told as one that may stand, so it is handed
        // in again without end and the reason is lost.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.store.figures = new IllegalStateException("The stage's figures are unreadable.");
        final int sent = f.queue.groups.size();

        final WorkRefusal refused =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));

        assertThat(refused).as("told as refused").isNotNull();
        assertThat(faults(refused).toString())
                .as("with its reason")
                .contains("The stage's figures are unreadable.");
        assertThat(f.queue.groups).as("nothing was sent").hasSize(sent);
        assertThat(f.record.value.results().get(offer.offer()).status())
                .as("recorded as refused, not as one that may stand")
                .isEqualTo(HandedResults.REFUSED);
    }

    @Test
    void atOpenAResultLeftPendingOfATaskThatEndedAsksThePerson() {
        // Harm: the end asked nothing since the save was still running, the planner stopped, and
        // after the start nobody hands the result in and nobody is asked.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.record.value =
                HandedResults.pending(
                        f.record.value,
                        offer.offer(),
                        "task",
                        List.of("AA1"),
                        java.util.UUID.randomUUID().toString(),
                        java.util.Map.of());
        f.end(offer);

        f.run.repair();

        assertThat(f.reason("AA1"))
                .as("the issue asks the person")
                .isEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aResultSaveHoldsNoLockOfTheRecordWhileTheStoreSavesIt() {
        // Harm: a stage result's save holding up every writer of the project while GitHub
        // answers it.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final List<Object> meanwhile = new ArrayList<>();
        f.store.during =
                () ->
                        meanwhile.add(
                                catchThrowable(
                                        () ->
                                                meanwhile.add(
                                                        java.util.concurrent.CompletableFuture
                                                                .supplyAsync(
                                                                        () ->
                                                                                f.record.locked(
                                                                                        session ->
                                                                                                "answered"))
                                                                .get(
                                                                        2,
                                                                        java.util.concurrent
                                                                                .TimeUnit
                                                                                .SECONDS))));

        assertThat(f.handIn(offer, valid()).outcome()).isEqualTo(HandedResults.SAVED);

        assertThat(meanwhile)
                .as("another writer answered during the save, and nothing failed")
                .containsExactly("answered", null);
        assertThat(f.record.marks).as("no mark left").isEmpty();
    }

    @Test
    void aResultHandedInWhileItsRunsSaveIsInFlightIsRefused() {
        // Harm: a result judged on a run its own save still holds tentative, and saved beside it.
        final Stage f = new Stage();
        final Offered offer = f.started();
        f.record.value =
                WorkRunTest.withRun(
                        f.record.value,
                        WorkRunTest.marked(f.run.work("ST1"), WorkRunTest.pendingMark()));

        assertThatThrownBy(() -> f.handIn(offer, valid()))
                .isInstanceOfSatisfying(
                        WorkRefusal.class, e -> assertThat(e.name()).isEqualTo("WorkRunning"));
        assertThat(f.store.results).as("nothing saved").isEmpty();
    }

    @Test
    void aResultSavesOutcomeLeavesAnotherOffersEntryAsItStands() {
        // Harm: a result's save, settling its outcome, writes back the record it read before the
        // store answered, so an entry written meanwhile is lost.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String other = java.util.UUID.randomUUID().toString();
        f.store.during =
                () ->
                        f.record.value =
                                HandedResults.with(
                                        f.record.value,
                                        other,
                                        HandedResults.MISSING,
                                        "other",
                                        List.of("AA1"),
                                        List.of(),
                                        "none");
        f.store.failure = new StoreException.Busy("alpha");

        catchThrowable(() -> f.handIn(offer, valid()));

        assertThat(f.record.value.results())
                .as("the entry written while the save ran")
                .containsKey(other);
        assertThat(f.record.value.results())
                .as("the refused save's own entry is gone")
                .doesNotContainKey(offer.offer());
    }

    @Test
    void aHandInForAnUnknownForeignUnstartedOrVoidedOfferIsRefusedAndWritesNothing() {
        // Prevents a result saved for work this task was never given.
        final Stage f = new Stage();
        final Offered offer = f.order().tasks().getFirst();
        final Snapshot record = f.record.value;

        final WorkRefusal unstarted =
                catchThrowableOfType(WorkRefusal.class, () -> f.handIn(offer, valid()));
        final WorkRefusal unknown =
                catchThrowableOfType(
                        WorkRefusal.class,
                        () ->
                                f.run.result(
                                        "task", "0b1d6f0e-6c43-4e8e-9a51-6f5cbb5b3a11", valid()));

        assertThat(unstarted).as("an offer not started is refused").isNotNull();
        assertThat(unstarted.name()).as("its refusal").isEqualTo("ResultRefused");
        assertThat(unknown).as("an unknown offer is refused").isNotNull();
        assertThat(unknown.name()).as("its refusal").isEqualTo("TaskNotAnswered");
        assertThat(f.record.value).as("nothing is recorded").isEqualTo(record);

        f.start(offer);
        final WorkRefusal foreign =
                catchThrowableOfType(
                        WorkRefusal.class, () -> f.run.result("other", offer.offer(), valid()));
        assertThat(foreign).as("another task's hand-in is refused").isNotNull();
        assertThat(foreign.name()).as("its refusal").isEqualTo("TaskNotAnswered");

        final Stage v = new Stage();
        final Offered voided = v.order().tasks().getFirst();
        v.run.stop("ST1");
        final WorkRefusal stopped =
                catchThrowableOfType(WorkRefusal.class, () -> v.handIn(voided, valid()));
        assertThat(stopped).as("a voided offer's hand-in is refused").isNotNull();
        assertThat(stopped.name()).as("its refusal").isEqualTo("TaskNotAnswered");
        assertThat(f.store.results).as("nothing is saved").isEmpty();
        assertThat(v.store.results).as("nothing is saved").isEmpty();
    }

    @Test
    void aResultsTextsAreJudgedOnTheBoardReadUnderTheLockAndThatBoardIsKept() {
        // Harm: a text written between a read before the lock and the result's save makes a line
        // the result adds count as unchanged, so a dated line or one naming who asked slips in.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final String earlier = f.store.board().issue("AA1").orElseThrow().text();
        final String written = "**What must be true.** It works.\n\n## Plan\n\nWritten meanwhile.";
        f.record.onLock = () -> f.store.change("AA1", i -> withText(i, written));
        final List<Board> judged = new ArrayList<>();
        final List<Boolean> held = new ArrayList<>();

        final HandedResults.Answer answer =
                f.run.result(
                        "task",
                        offer.offer(),
                        valid(),
                        board -> {
                            judged.add(board);
                            held.add(f.record.held);
                        });

        assertThat(held).as("the judge runs once, under the record's lock").containsExactly(true);
        assertThat(judged.getFirst().issue("AA1").orElseThrow().text())
                .as("the judge sees the text written right before the lock")
                .isEqualTo(written)
                .isNotEqualTo(earlier);
        assertThat(answer.outcome())
                .as("the judged result is saved")
                .isEqualTo(HandedResults.SAVED);
    }

    @Test
    void aResultsJudgeThatRefusesRecordsNothingAndAnUnknownOfferIsNeverJudged() {
        // Harm: a result refused for its texts cannot be sent again repaired, or an unknown offer
        // answers a text refusal instead of saying it is unknown.
        final Stage f = new Stage();
        final Offered offer = f.started();
        final Snapshot record = f.record.value;
        final List<String> judged = new ArrayList<>();
        final java.util.function.Consumer<Board> refusing =
                board -> {
                    judged.add(board.revision().value());
                    throw new IllegalStateException("the texts are refused");
                };

        final WorkRefusal unknown =
                catchThrowableOfType(
                        WorkRefusal.class,
                        () ->
                                f.run.result(
                                        "task",
                                        "0b1d6f0e-6c43-4e8e-9a51-6f5cbb5b3a11",
                                        valid(),
                                        refusing));
        assertThat(unknown.name()).as("the unknown offer's refusal").isEqualTo("TaskNotAnswered");
        assertThat(judged).as("an unknown offer's texts are not judged").isEmpty();

        assertThatThrownBy(() -> f.run.result("task", offer.offer(), valid(), refusing))
                .as("the judge's refusal reaches the caller as it was thrown")
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("the texts are refused");
        assertThat(judged).as("the started offer's texts are judged once").hasSize(1);
        assertThat(f.record.value).as("nothing is recorded").isEqualTo(record);
        assertThat(f.store.results).as("nothing is saved").isEmpty();
        assertThat(f.handIn(offer, valid()).outcome())
                .as("the same offer takes the result sent again")
                .isEqualTo(HandedResults.SAVED);
    }

    private static Issue withText(final Issue issue, final String text) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                issue.parent(),
                issue.link(),
                text,
                issue.worker(),
                issue.risk());
    }

    @Test
    void aReadersOrAPushingTasksOfferTakesNoResult() {
        // Prevents a reading or a build moving its issue by a result it was never asked for.
        final WorkRunTest.Fixture f = new WorkRunTest.Fixture();
        f.store.current = NextStepTest.board("Backlog", "Backlog");
        final Offered reader = f.readers().getFirst();
        final Snapshot record = f.record.value;

        final WorkRefusal refused =
                catchThrowableOfType(
                        WorkRefusal.class,
                        () ->
                                f.run.result(
                                        "reader-" + reader.task().issues().getFirst(),
                                        reader.offer(),
                                        valid()));

        assertThat(refused).as("the reader's hand-in is refused").isNotNull();
        assertThat(refused.name()).as("its refusal").isEqualTo("ResultRefused");
        assertThat(f.record.value).as("nothing is recorded").isEqualTo(record);
    }

    private static List<String> faults(final WorkRefusal refusal) {
        @SuppressWarnings("unchecked")
        final List<String> faults = (List<String>) refusal.parameters().get("faults");
        return faults;
    }

    static HandedResults.HandIn valid() {
        return hand(file(entry("AA1", "Read the code.\nChange it.", "M", "One module.", null)));
    }

    static HandedResults.HandIn hand(final HandedResults.File file) {
        return new HandedResults.HandIn(file, null, List.of());
    }

    static HandedResults.File file(final HandedResults.Entry... entries) {
        return new HandedResults.File(StageOrder.FORMAT, "ANALYSIS", List.of(entries));
    }

    static HandedResults.Entry entry(
            final String id,
            final @Nullable String plan,
            final String size,
            final String why,
            final @Nullable Long minutes) {
        return new HandedResults.Entry(id, plan, size, why, minutes, null, null);
    }

    private static Issue withWorker(final Issue issue, final Worker worker) {
        return withWorker(issue, worker, issue.title());
    }

    private static Issue withWorker(final Issue issue, final Worker worker, final String title) {
        return new Issue(
                issue.id(),
                issue.repository(),
                title,
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                issue.parent(),
                issue.link(),
                issue.text(),
                worker,
                issue.risk());
    }

    /** A project whose analysis stage hands back its result. */
    static final class Stage {
        final ResultStore store = new ResultStore();
        final WorkRunTest.Memory record = new WorkRunTest.Memory();
        final List<String> told = new ArrayList<>();
        final HeldQueue queue = new HeldQueue(store);
        final WorkRun run =
                new WorkRun(
                        store,
                        store.rules,
                        record,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                        told::add,
                        queue,
                        null,
                        org.fuin.porelo.planner.core.features.FeatureHolder.none().place("", false),
                        (issue, result) -> store.stage());

        /** A second issue of the story in a repository of its own, so the story has two offers. */
        void twoRepositories() {
            final Board board = store.current;
            final Story story = board.stories().getFirst();
            store.current =
                    new Board(
                            board.revision(),
                            board.workflow(),
                            List.of(
                                    new Story(
                                            story.id(),
                                            story.title(),
                                            story.state(),
                                            story.priority(),
                                            null,
                                            List.of("AA1", "AA2"),
                                            "",
                                            null)),
                            List.of(
                                    board.issues().getFirst(),
                                    new Issue(
                                            "AA2",
                                            "beta",
                                            "Issue",
                                            "Backlog",
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "**What must be true.** It works.",
                                            Worker.AGENT,
                                            Risk.ORDINARY)),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("project", "alpha", "beta")));
        }

        /**
         * Hands the result in with another offer's start held at the store from inside the result's
         * own save, so the result settles while that run save is in flight; answers the start's
         * future, to be released through the returned latch first.
         */
        java.util.concurrent.CompletableFuture<Void> handInBesideAHeldStart(
                final Offered offer,
                final Offered other,
                final java.util.concurrent.CountDownLatch[] held,
                final HandedResults.HandIn handIn,
                final @Nullable Throwable thenFails) {
            final java.util.concurrent.CompletableFuture<Void>[] starting =
                    new java.util.concurrent.CompletableFuture[1];
            store.during =
                    () -> {
                        starting[0] =
                                java.util.concurrent.CompletableFuture.runAsync(
                                        () ->
                                                run.report(
                                                        "other",
                                                        new Report(
                                                                other.offer(),
                                                                Event.STARTED,
                                                                "box",
                                                                "workstation",
                                                                null)));
                        try {
                            final boolean there =
                                    held[0].await(5, java.util.concurrent.TimeUnit.SECONDS);
                            assertThat(there)
                                    .as(
                                            "the other offer's start is at the store, it ended: %s",
                                            starting[0].isDone()
                                                    ? starting[0]
                                                            .handle((v, e) -> String.valueOf(e))
                                                            .join()
                                                    : "still running")
                                    .isTrue();
                        } catch (final InterruptedException interrupted) {
                            throw new IllegalStateException(interrupted);
                        }
                    };
            queue.failure = thenFails;
            catchThrowable(() -> handIn(offer, handIn));
            return starting[0];
        }

        Order order() {
            return run.order(
                    "ST1",
                    WORKING,
                    new WorkOrder.Decision("AGENT", Basis.of(store.board()), null, "", 1, null),
                    Start.NONE);
        }

        void start(final Offered offer) {
            run.report(
                    "task", new Report(offer.offer(), Event.STARTED, "box", "workstation", null));
        }

        Offered started() {
            final Offered offer = order().tasks().getFirst();
            assertThat(offer.task().result())
                    .as("the stage asks for its result")
                    .isEqualTo("analysis.json");
            start(offer);
            assertThat(store.state("AA1")).as("the started issue").isEqualTo(WORKING);
            return offer;
        }

        HandedResults.Answer handIn(final Offered offer, final HandedResults.HandIn handIn) {
            return run.result("task", offer.offer(), handIn);
        }

        void end(final Offered offer) {
            run.report(
                    "task",
                    new Report(
                            offer.offer(),
                            Event.ENDED,
                            "box",
                            "workstation",
                            new Ended("2026-01-01T00:00:00Z", true, "", "Done", 0)));
        }

        /** Ends the offer's task as one the person stopped. */
        void stopped(final Offered offer) {
            run.report(
                    "task",
                    new Report(
                            offer.offer(),
                            Event.ENDED,
                            "box",
                            "workstation",
                            new Ended("2026-01-01T00:00:00Z", false, "stopped", "", 0)));
        }

        /**
         * Leaves the ended offer as a save of its end refused before writing leaves it: the event
         * recorded with the store's refusal on the offer, its issues under Needs you, the run not
         * halted and the offer's result as before the end. An end writes to the store only when it
         * resumes a deferred parent, so the store refusing that save is set here on the record.
         */
        void endRefusedBeforeWriting(final Offered offer, final StoreException refused) {
            final Snapshot snapshot = record.value;
            final Run before = java.util.Objects.requireNonNull(snapshot.runs().get("ST1"));
            final Draft draft = new Draft(before);
            final org.fuin.porelo.planner.core.work.Offer ended =
                    before.offers().stream()
                            .filter(o -> o.id().equals(offer.offer()))
                            .findFirst()
                            .orElseThrow();
            assertThat(ended.status()).as("the offer's task ended").isEqualTo("ENDED");
            draft.set(
                    new org.fuin.porelo.planner.core.work.Offer(
                            ended.id(),
                            ended.arguments(),
                            ended.binding(),
                            ended.status(),
                            ended.task(),
                            ended.containerId(),
                            ended.machine(),
                            ended.since(),
                            ended.ended(),
                            ended.fingerprint(),
                            List.of(),
                            List.of(),
                            org.fuin.porelo.planner.core.work.SaveFailure.of(refused)
                                    .naming("group"),
                            ended.reviewAnyway(),
                            ended.reworkComment(),
                            ended.rework(),
                            ended.startRefusal()));
            ended.binding()
                    .issues()
                    .forEach(
                            id ->
                                    draft.progress.computeIfPresent(
                                            id, (key, p) -> p.attention("SAVE_REFUSED")));
            final Snapshot replaced = RunSaves.replace(snapshot, draft.freeze());
            // The offer's result stands as before the end, which marked it missing.
            final Map<String, HandedResults.Handed> results =
                    new java.util.LinkedHashMap<>(replaced.results());
            results.remove(offer.offer());
            record.value = replaced.withResults(replaced.generation(), results);
        }

        String reason(final String issue) {
            final Run work = java.util.Objects.requireNonNull(run.work("ST1"));
            return java.util.Objects.requireNonNull(work.issues().get(issue)).reason();
        }
    }

    /** A store whose saves and saved results can be seen. */
    static final class ResultStore implements PlanningStore {
        Board current;

        /** The project's work rules. */
        Work work;

        /** The holder of the project's work rules. */
        final ProjectRules rules = () -> work;

        int saves;
        int attempts;
        final List<StageResult> results = new ArrayList<>();
        @Nullable StoreException failure;

        /** Thrown once after the next result is written, its write unseen until a new read. */
        @Nullable StoreException lost;

        /** Thrown by each new read of the board. */
        @Nullable StoreException unread;

        /** Whether the board was dropped, as the tracker's store does once access is refused. */
        boolean dropped;

        /** The board answered while a write stands that no read has seen. */
        private @Nullable Board held;

        /** Whether a result was sent while the board held did not show a write that stands. */
        boolean sentOnAnOldBoard;

        /**
         * Runs once inside the next result save, as another call's change while it is at GitHub.
         */
        @Nullable Runnable during;

        /** Thrown once as the figures of a stage are asked for, before anything is sent. */
        @Nullable RuntimeException figures;

        /** What the stage took, if it is known. */
        org.fuin.porelo.planner.store.@Nullable StageEntry entry;

        /** The figures the last result was saved with. */
        org.fuin.porelo.planner.store.@Nullable StageEntry savedWith;

        /** The planner's source of a stage's figures. */
        java.util.Optional<org.fuin.porelo.planner.store.StageEntry> stage() {
            final RuntimeException unread = figures;
            if (unread != null) {
                figures = null;
                throw unread;
            }
            return java.util.Optional.ofNullable(entry);
        }

        ResultStore() {
            final WorkRule analysis =
                    new WorkRule(
                            List.of("Backlog"),
                            DONE,
                            null,
                            null,
                            WorkRule.Per.REPOSITORY,
                            List.of("AGENT"),
                            "Analyze {story}: {issues}; {tasks}",
                            Map.of("codex", "model"),
                            Map.of(),
                            StageResult.Kind.ANALYSIS,
                            Roles.forRule(null, StageResult.Kind.ANALYSIS));
            work = new Work(Map.of(WORKING, analysis), List.of());
            current =
                    new Board(
                            new Revision("board@1"),
                            new Workflow(
                                            List.of("Backlog", WORKING, DONE, "Finished"),
                                            List.of(),
                                            List.of("Finished"))
                                    .marked(List.of(WORKING), null),
                            List.of(
                                    new Story(
                                            "ST1",
                                            "Story",
                                            "Backlog",
                                            "High",
                                            null,
                                            List.of("AA1"),
                                            "",
                                            null)),
                            List.of(
                                    new Issue(
                                            "AA1",
                                            "alpha",
                                            "Issue",
                                            "Backlog",
                                            null,
                                            List.of(),
                                            null,
                                            null,
                                            "**What must be true.** It works.",
                                            Worker.AGENT,
                                            Risk.ORDINARY)),
                            org.fuin.porelo.planner.store.ProjectRepository.named(
                                    List.of("alpha")));
        }

        String state(final String id) {
            return current.issue(id).orElseThrow().state();
        }

        void change(final String id, final UnaryOperator<Issue> change) {
            current =
                    new Board(
                            current.revision(),
                            current.workflow(),
                            current.stories(),
                            current.issues().stream()
                                    .map(i -> i.id().equals(id) ? change.apply(i) : i)
                                    .toList(),
                            current.repositories());
        }

        @Override
        public Board board() {
            if (dropped) {
                dropped = false;
                held = null;
            }
            return held == null ? current : held;
        }

        @Override
        public Board refreshItem(final String id) {
            if (dropped) {
                throw new StoreException.Unreadable("alpha", "no board is held yet");
            }
            return PlanningStore.super.refreshItem(id);
        }

        @Override
        public Board refresh() {
            if (unread != null) {
                throw unread;
            }
            held = null;
            return current;
        }

        @Override
        public Board save(final Revision revision, final Writes writes) {
            saves++;
            writes.issues().forEach((id, state) -> change(id, i -> inState(i, state)));
            return current;
        }

        @Override
        public Board saveResult(
                final Revision revision,
                final StageResult result,
                final org.fuin.porelo.planner.store.@org.jspecify.annotations.Nullable StageEntry
                        stage) {
            attempts++;
            savedWith = stage;
            sentOnAnOldBoard |= held != null;
            final Runnable meanwhile = during;
            if (meanwhile != null) {
                during = null;
                meanwhile.run();
            }
            if (failure != null) {
                throw failure;
            }
            // As the tracker's store does: a result that stands already writes nothing more.
            if (results.contains(result)
                    && result.issues().stream()
                            .allMatch(issue -> state(issue.id()).equals(issue.to()))) {
                return current;
            }
            for (final StageResult.ForIssue issue : result.issues()) {
                if (!state(issue.id()).equals(issue.from())) {
                    throw new StoreException.NotSavable(issue.id(), "moved");
                }
            }
            for (final StageResult.Verdict verdict : result.verdicts()) {
                if (!state(verdict.id()).equals(verdict.from())) {
                    throw new StoreException.NotSavable(verdict.id(), "moved");
                }
            }
            final Board before = current;
            results.add(result);
            result.issues().forEach(issue -> change(issue.id(), i -> inState(i, issue.to())));
            result.verdicts()
                    .forEach(verdict -> change(verdict.id(), i -> inState(i, verdict.to())));
            final StoreException unseen = lost;
            if (unseen != null) {
                lost = null;
                held = before;
                dropped = unseen.getCause() instanceof StoreException.NoForgeAccess;
                throw unseen;
            }
            return current;
        }

        @Override
        public String storyState(final List<String> states) {
            return states.getFirst();
        }

        private static Issue inState(final Issue issue, final String state) {
            return new Issue(
                    issue.id(),
                    issue.repository(),
                    issue.title(),
                    state,
                    issue.size(),
                    issue.blockedBy(),
                    issue.parent(),
                    issue.link(),
                    issue.text(),
                    issue.worker(),
                    issue.risk());
        }
    }
}
