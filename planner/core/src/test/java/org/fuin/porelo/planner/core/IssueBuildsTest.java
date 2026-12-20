package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.Start;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The record keeps each issue's last build, whatever becomes of the run that offered it. */
class IssueBuildsTest extends WorkRunSupport {

    private static IssueBuild build(final String offer, final String branch) {
        return new IssueBuild(offer, "task", "alpha", List.of(landing(branch)), null, false);
    }

    private static Ended onBranch(final String branch) {
        return new Ended("2026-01-01T00:00:00Z", true, "", "Built", 0, List.of(landing(branch)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"porelo/task", "feature/cart"})
    void aBuildStaysKnownOnceItsReadingIsOfferedWhateverItsBranchIsNamed(final String branch) {
        // Harm: the run forgets which task built the issue as soon as a reader is offered, so its
        // rework opens a second pull request beside the open one.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);

        f.run.report(
                "task",
                new Report(offer.offer(), Event.ENDED, "box", "workstation", onBranch(branch)));

        assertThat(f.record.value.builds())
                .as("the issue's last build")
                .isEqualTo(Map.of("AA1", build(offer.offer(), branch)));
    }

    @Test
    void aBuildStaysKnownThroughItsReadingReviewAndANewRun() {
        // Harm: an issue moved back from Review after its reading is built anew beside the open
        // pull request, as the new run knows nothing of the task that built it.
        final Fixture f = readInReview();
        final IssueBuild built = Objects.requireNonNull(f.record.value.builds().get("AA1"));
        assertThat(built.task()).as("the task that built it, past its reading").isEqualTo("task");
        f.store.current = moved(f.store.current, "AA1", "Backlog");
        final Run before = Objects.requireNonNull(f.run.work("ST1"));

        f.order(Start.NONE);

        assertThat(Objects.requireNonNull(f.run.work("ST1")).id())
                .as("another run stands")
                .isNotEqualTo(before.id());
        assertThat(f.record.value.builds())
                .as("the build outlives its run")
                .isEqualTo(Map.of("AA1", built));
    }

    @Test
    void workThatLandsAfterItsBuildsEndNamesItsBranch() {
        // Harm: a build whose work waited at the gate keeps no commit, so its rework takes that
        // commit for its own.
        final Fixture f = new Fixture();
        final Offered offer = waiting(f);
        assertThat(Objects.requireNonNull(f.record.value.builds().get("AA1")).landed())
                .as("nothing landed yet")
                .isEmpty();

        f.run.report("task", landed(offer, "feature/cart"));

        assertThat(f.record.value.builds())
                .as("the landed build")
                .isEqualTo(Map.of("AA1", build(offer.offer(), "feature/cart")));
    }

    @Test
    void aBuildThatFailedAndLandedNothingIsNoIssuesBuild() {
        // Harm: a build that never left work behind makes the planner ask for a pull request that
        // never was, so the person is asked before every new try.
        final Fixture f = new Fixture();
        failedBuild(f, 0);

        assertThat(f.record.value.builds()).as("no build to go on with").isEmpty();
    }

    @Test
    void anOlderRecordNamesTheTaskOfTheBuildItsRunStillHolds() {
        // Harm: after an upgrade every rework under way starts from main beside its open pull
        // request, as the older record kept no build.
        final Fixture f = new Fixture();
        final Offered offer = f.order().tasks().getFirst();
        f.start(offer);
        f.run.report(
                "task",
                new Report(
                        offer.offer(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        onBranch("feature/cart")));
        final Snapshot older = f.record.value.withBuilds(Map.of());

        assertThat(IssueBuilds.of(older, "AA1"))
                .as("the build the run still holds")
                .isEqualTo(build(offer.offer(), "feature/cart"));
        assertThat(IssueBuilds.of(older, "AA2")).as("an issue never built").isNull();
    }

    @Test
    void aTasksEarlierCommitStaysKnownOnceItLandedAgainOnTheSameBranch() {
        // Harm: a third run of the task takes its first run's commit for its own landing, so its
        // reader reads the old work and its own landing is never taken.
        final String first = java.util.UUID.randomUUID().toString();
        final String second = java.util.UUID.randomUUID().toString();
        final NextStep.Landing newer =
                new NextStep.Landing(
                        "feature/cart",
                        "refs/porelo/landed/task/b",
                        "origin/landed/task/b",
                        "b".repeat(40));
        final Snapshot kept =
                new Fixture()
                        .record.value.withBuilds(
                                Map.of(
                                        "AA1",
                                        build(first, "feature/cart")
                                                .goneOn(second, List.of(newer))));

        assertThat(IssueBuilds.landed(kept, "task"))
                .as("both runs' commits")
                .containsExactlyInAnyOrder(landing("feature/cart").commit(), newer.commit());
    }
}
