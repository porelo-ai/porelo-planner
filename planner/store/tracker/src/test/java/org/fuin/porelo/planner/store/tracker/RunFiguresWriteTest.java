package org.fuin.porelo.planner.store.tracker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.fuin.porelo.issues.api.command.Batch;
import org.fuin.porelo.issues.api.command.BatchResult;
import org.fuin.porelo.issues.api.command.Command.AddComment;
import org.fuin.porelo.issues.api.model.Author.Standing;
import org.fuin.porelo.issues.api.model.FieldName;
import org.fuin.porelo.issues.api.model.FieldValue;
import org.fuin.porelo.issues.api.model.IssueRef;
import org.fuin.porelo.planner.store.Command;
import org.fuin.porelo.planner.store.RunFigures;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.TrackerLimits;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** A run's figures added to an issue of the tracker once, wherever an earlier try stopped. */
class RunFiguresWriteTest {

    private static final int WHOLE = Integer.MAX_VALUE;

    private final BatchesRig rig = new BatchesRig();

    private final IssueRef issue = rig.tracker.seed("An issue", "Doing");

    private static RunFigures run(
            final String task,
            final int run,
            final @Nullable Double minutes,
            final @Nullable Long taskTokens) {
        return new RunFigures(task, run, minutes, 0, 1, taskTokens);
    }

    private static Command add(final IssueRef ref, final RunFigures figures) {
        return new Command.AddFigures("figures-" + ref, ref.value(), figures);
    }

    private Batches.Plan planned(final Command... commands) {
        return new BatchesRig.Plans(rig, issue).plan(commands);
    }

    /** Writes figures as a tracker that stops after so many of the commands. */
    private void write(final IssueRef ref, final RunFigures figures, final int most) {
        final Batches.Plan plan = new BatchesRig.Plans(rig, ref).plan(add(ref, figures));
        if (plan.batches().isEmpty()) {
            assertThat(plan.unchanged()).as("told as written already").hasSize(1);
            return;
        }
        final Batch batch = BatchesRig.only(plan);
        final List<org.fuin.porelo.issues.api.command.Command> all =
                new ArrayList<>(batch.commands());
        plan.after().forEach(after -> after.steps().forEach(all::addAll));
        assertThat(
                        rig.tracker.execute(
                                new Batch(
                                        batch.id(),
                                        batch.expectations(),
                                        all.subList(0, Math.min(most, all.size()))),
                                TrackerLimits.WRITE_WITHIN))
                .isInstanceOf(BatchResult.Written.class);
    }

    private void write(final RunFigures figures) {
        write(issue, figures, WHOLE);
    }

    /** The number fields of an issue, by name. */
    private Map<String, Double> fields(final IssueRef ref) {
        return BatchesRig.issue(rig.tracker, ref).fields().entrySet().stream()
                .filter(field -> field.getValue() instanceof FieldValue.Number)
                .collect(
                        Collectors.toMap(
                                field -> field.getKey().value(),
                                field ->
                                        ((FieldValue.Number) field.getValue())
                                                .value()
                                                .doubleValue()));
    }

    private void personSets(final String field, final FieldValue value) {
        rig.tracker.asPerson(issue, entry -> entry.fields.put(new FieldName(field), value));
    }

    private List<String> comments() {
        return rig.tracker.copyOf(issue).comments;
    }

    private static Map<String, Double> sums(
            final double minutes, final double tokens, final double stages) {
        return Map.of("Minutes", minutes, "Tokens", tokens, "Stages", stages);
    }

    @Test
    void theSameRunWrittenTwiceIsAddedOnce() {
        // Harm: a save sent again after a lost answer counts the run's work twice.
        write(run("a", 1, 12.5, 100L));
        write(run("a", 1, 40.0, 900L));

        assertThat(fields(issue)).as("the run once").isEqualTo(sums(12.5, 100, 1));
        assertThat(comments()).as("its one comment").hasSize(1);
    }

    @Test
    void aTryStoppedAfterAnyOfItsWritesIsFinishedByTheNext() {
        // Harm: a save cut off between the comment and the fields loses the run's work, or the
        // next try adds the part that stands a second time.
        for (int stop = 1; stop <= 3; stop++) {
            final IssueRef ref = rig.tracker.seed("Stopped after " + stop, "Doing");
            write(ref, run("a", 1, 12.5, 100L), stop);

            // What the entry holds counts, not what the command says by now.
            write(ref, run("a", 1, 99.0, 999L), WHOLE);

            assertThat(fields(ref)).as("stopped after %s", stop).isEqualTo(sums(12.5, 100, 1));
            assertThat(rig.tracker.copyOf(ref).comments).as("its one comment").hasSize(1);
        }
    }

    @Test
    void noFieldIsGivenMoreDecimalsThanGitHubTakes() {
        // Harm: GitHub refuses a number of more than eight decimals, so no run's minutes ever
        // reach their issue.
        write(run("a", 1, 5.299 / 60, null));
        write(run("b", 1, 0.1, null));
        write(run("c", 1, 0.2, null));

        assertThat(
                        ((FieldValue.Number)
                                        BatchesRig.issue(rig.tracker, issue)
                                                .fields()
                                                .get(new FieldName("Minutes")))
                                .value())
                .as("the three runs, each to a hundredth of a minute")
                .isEqualByComparingTo("0.39");
    }

    @Test
    void theCommentIsSentWithoutTheFieldsThatCountTheRun() {
        // Harm: a field that stands without the comment leaves figures nobody knows of, which the
        // next try adds again.
        final Batches.Plan plan = planned(add(issue, run("a", 1, 12.5, 100L)));
        assertThat(BatchesRig.only(plan).commands())
                .as("the first call")
                .singleElement()
                .isInstanceOf(AddComment.class);
        assertThat(plan.after())
                .as("minutes, tokens and stages, once the comment stands")
                .singleElement()
                .satisfies(
                        after ->
                                assertThat(after.steps())
                                        .singleElement()
                                        .satisfies(sums -> assertThat(sums).hasSize(3)));
    }

    @Test
    void anOlderRunReplayedChangesNothing() {
        // Harm: a late resend of an older run sets the fields back to its sums and takes the newer
        // work out.
        write(run("a", 1, 10.0, 100L));
        write(run("b", 1, 5.0, 30L));

        write(run("a", 1, 10.0, 100L));

        assertThat(fields(issue)).as("both runs").isEqualTo(sums(15, 130, 2));
        assertThat(comments()).as("a comment for each").hasSize(2);
    }

    @Test
    void aRunLeftPendingIsInTheSumTheNextOneWritesWhereverThatOneStops() {
        // Harm: the next run is added to fields the one before never reached, and its work is
        // gone; or the next one stops too and both are lost.
        for (int first = 1; first <= 4; first++) {
            for (int second = 1; second <= 7; second++) {
                final IssueRef ref = rig.tracker.seed(first + " then " + second, "Doing");
                write(ref, run("a", 1, 10.0, 100L), first);
                write(ref, run("b", 1, 5.0, 30L), second);

                write(ref, run("b", 1, 5.0, 30L), WHOLE);

                assertThat(fields(ref))
                        .as("a stopped after %s, b after %s", first, second)
                        .isEqualTo(sums(15, 130, 2));
                assertThat(rig.tracker.copyOf(ref).comments).as("one comment each").hasSize(2);
            }
        }
    }

    @Test
    void aSecondRunOfATaskAddsOnlyTheTokensThatAreNew() {
        // Harm: the task's whole count is added at each of its runs.
        write(run("a", 1, 10.0, 100L));
        write(run("other", 1, 1.0, 7L));
        write(run("a", 2, 10.0, 160L));

        assertThat(fields(issue)).as("100, 7 and 60").isEqualTo(sums(21, 167, 3));
    }

    @Test
    void tokensNotKnownAreCaughtUpByTheNextRun() {
        // Harm: the tokens of a run Porelo could not count are never added, or a missing count
        // starts the task's count anew.
        write(run("a", 1, 10.0, 100L));
        write(run("a", 2, null, null));
        assertThat(fields(issue)).as("only the stage").isEqualTo(sums(10, 100, 2));

        write(run("a", 3, 10.0, 180L));

        assertThat(fields(issue)).as("the 80 of both runs").isEqualTo(sums(20, 180, 3));
    }

    @Test
    void theIssuesOfARunGetAllItsTokensTogether() {
        // Harm: each part rounded on its own loses or invents tokens at every run.
        double whole = 0;
        for (int at = 0; at < 3; at++) {
            final IssueRef ref = rig.tracker.seed("Part " + at, "Doing");
            write(ref, new RunFigures("a", 1, 1.0, at / 3.0, (at + 1) / 3.0, 100L), WHOLE);
            whole += fields(ref).getOrDefault("Tokens", 0.0);
        }

        assertThat(whole).as("the tokens of the three").isEqualTo(100);
    }

    @Test
    void aFieldAPersonEditedIsKeptAndAddedTo() {
        // Harm: a person's correction is written over by the sum of what the comments say.
        write(run("a", 1, 10.0, 100L));
        personSets("Minutes", new FieldValue.Number(BigDecimal.valueOf(50)));

        write(run("a", 1, 10.0, 100L));
        assertThat(fields(issue)).as("the edit stands").isEqualTo(sums(50, 100, 1));

        write(run("b", 1, 5.0, 30L));
        assertThat(fields(issue)).as("and is added to").isEqualTo(sums(55, 130, 2));
    }

    @Test
    void anEntryOrAFieldThatCannotBeReadRefusesTheSave() {
        // Harm: figures are added beside a memory nobody can read, so a run counts twice, or over
        // a value a person has to mend.
        write(run("a", 1, 10.0, 100L));
        personSets("Tokens", new FieldValue.Text("many"));
        assertThatThrownBy(() -> planned(add(issue, run("b", 1, 5.0, 30L))))
                .as("a field without a number")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("its field Tokens holds no number in range");

        personSets("Tokens", new FieldValue.Number(BigDecimal.valueOf(100)));
        rig.tracker.asPerson(
                issue,
                entry ->
                        entry.comments.set(
                                0,
                                entry.comments.getFirst().replace("\"run\" : 1", "\"run\" : x")));
        assertThatThrownBy(() -> planned(add(issue, run("b", 1, 5.0, 30L))))
                .as("an entry edited by hand")
                .isInstanceOf(StoreException.NotSavable.class)
                .hasMessageContaining("no figures are added beside it");
    }

    /** The comment the planner writes for a run on an issue without figures. */
    private String commentOf(final RunFigures figures) {
        final IssueRef other = rig.tracker.seed("Another issue", "Doing");
        write(other, figures, WHOLE);
        return rig.tracker.copyOf(other).comments.getFirst();
    }

    @ParameterizedTest
    @EnumSource(
            value = Standing.class,
            names = {"CONTRIBUTOR", "NONE"})
    void aStrangersMarkedCommentNeitherStopsNorChangesTheFigures(final Standing stranger) {
        // Harm: anyone who may comment stops every later save of an issue's figures, hides a run
        // or puts false sums on the issue.
        final String sound = commentOf(run("a", 1, 999.0, 999_999L));
        rig.tracker.commentOf(issue, stranger, sound);
        rig.tracker.commentOf(issue, stranger, sound.replace("\"run\" : 1", "\"run\" : x"));

        write(run("a", 1, 10.0, 100L));
        write(run("b", 1, 5.0, 30L));

        assertThat(fields(issue)).as("the planner's two runs").isEqualTo(sums(15, 130, 2));
    }

    @ParameterizedTest
    @EnumSource(
            value = Standing.class,
            names = {"OWNER", "MEMBER", "COLLABORATOR"})
    void aRunAnAccountOfTheProjectKeptIsNotAddedAgain(final Standing own) {
        // Harm: a run another person's planner saved counts twice.
        rig.tracker.commentOf(issue, own, commentOf(run("a", 1, 10.0, 100L)));

        write(run("a", 1, 10.0, 100L));

        assertThat(comments()).as("the one comment of the run").hasSize(1);
        assertThat(fields(issue)).as("the run once").isEqualTo(sums(10, 100, 1));
    }

    @Test
    void figuresAnotherSaveAddedMeanwhileMakeTheSaveAConflict() {
        // Harm: two saves planned on the same fields, and the second takes back what the first
        // added.
        final Batch late = BatchesRig.only(planned(add(issue, run("b", 1, 5.0, 30L))));
        assertThat(late.expectations())
                .as("the whole issue, as its figures were worked out on all of it")
                .singleElement()
                .satisfies(guard -> assertThat(guard.parts()).isEmpty());
        write(run("a", 1, 10.0, 100L));

        assertThat(rig.tracker.execute(late, TrackerLimits.WRITE_WITHIN))
                .as("planned before the other was written")
                .isInstanceOf(BatchResult.Conflict.class);
        write(run("b", 1, 5.0, 30L));
        assertThat(fields(issue)).as("both, once it is planned anew").isEqualTo(sums(15, 130, 2));
    }

    @Test
    void aSecondRunOfTheSameIssueInOneSaveIsAConflict() {
        // Harm: both are worked out on the same fields, so the second takes the first one back.
        final Batches.Plan plan =
                planned(
                        new Command.AddFigures("one", issue.value(), run("a", 1, 10.0, 100L)),
                        new Command.AddFigures("two", issue.value(), run("b", 1, 5.0, 30L)));

        assertThat(plan.stale()).as("not sent").containsExactly("two");
        assertThat(BatchesRig.only(plan).commands()).as("the first alone").hasSize(1);
    }
}
