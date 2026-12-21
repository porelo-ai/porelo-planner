package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import org.fuin.porelo.planner.core.PlanReleases;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.features.FeatureLocks;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The features a project's plans need are held before the project answers, and while it is open.
 */
class ProjectsFeaturesTest {

    private static final String URL = "https://example.org/p/project.git";

    @TempDir Path state;

    private Board board = PlanDraftHttpTest.startBoard();

    private final String host = UUID.randomUUID().toString();

    /** What was held and let go, in order, with whether the project answered at that moment. */
    private final List<String> steps = new CopyOnWriteArrayList<>();

    private Projects projects;

    /** Why each feature was held, in the order said. */
    private final List<String> reasons = new CopyOnWriteArrayList<>();

    /** Whether the project's repository can be reached. */
    private boolean reachable = true;

    private final PlanningStore store =
            new PlanningStore() {
                @Override
                public boolean keepsPlanMarks() {
                    return true;
                }

                @Override
                public Board board() {
                    return board;
                }

                @Override
                public java.util.Optional<Revision> held() {
                    return java.util.Optional.of(board.revision());
                }

                @Override
                public Board refresh() {
                    return board;
                }

                @Override
                public Board save(final Revision revision, final Writes writes) {
                    board = PlanDraftHttpTest.written(board, writes);
                    return board;
                }
            };

    /** A planner started over the state directory, its looks run at once. */
    private WorkRecord started() {
        final WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", state.toString()), false);
        final FeatureLocks locks =
                (feature, why) -> {
                    step("hold " + feature.id());
                    reasons.add(why);
                    return new FeatureLocks.Held(
                            new FeatureLocks.Hold() {
                                @Override
                                public void why(final String changed) {}

                                @Override
                                public void close() {
                                    step("let go " + feature.id());
                                }
                            });
                };
        projects =
                TestProjects.of(
                        Openers.ruled(
                                () -> {
                                    if (!reachable) {
                                        throw new StoreException.Unreachable("project", "marker");
                                    }
                                    return store;
                                },
                                () -> PlanDraftHttpTest.RULES),
                        records,
                        new RunnerQueues(),
                        PlanVelocities.NONE,
                        Installation.READY,
                        host,
                        new FeatureHolder(
                                locks, Runnable::run, (when, then) -> () -> {}, line -> {}));
        return records;
    }

    private void step(final String what) {
        steps.add(what + (projects.known("project") ? "" : " before it answers"));
    }

    private void release() {
        final PlanReleases releases = projects.work("project").releases();
        final PlanReleases.Draft draft =
                releases.create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        releases.release(
                Objects.requireNonNull(
                        projects.work("project").plans(draft.plan().id()), "the draft"),
                draft.plan().revision(),
                new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                        draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                "project");
    }

    @Test
    void aPlannerStartedAnewHoldsWhatARunningPlanNeedsBeforeTheProjectAnswers() {
        // Harm: after a restart the homeserver or the forge is taken out under a running plan.
        final WorkRecord first = started();
        projects.hostedHere("project", true);
        projects.put("project", URL, null);
        assertThat(steps).as("nothing held without a plan").isEmpty();
        release();
        assertThat(steps).as("held for the plan").containsExactly("hold matrix", "hold forge");
        projects.forgetAll();
        first.close();
        steps.clear();

        final WorkRecord second = started();
        try {
            projects.hostedHere("project", true);
            projects.put("project", URL, null);
            assertThat(steps)
                    .as("held again first")
                    .containsExactly(
                            "hold matrix before it answers", "hold forge before it answers");
        } finally {
            projects.forgetAll();
            second.close();
        }
        assertThat(steps).as("let go as the planner stops").hasSize(4);
    }

    @Test
    void aProjectWhoseRepositoryCannotBeReachedHoldsWhatItsRecordNeeds() {
        // Harm: a planner started without the network lets the homeserver or the forge be taken
        // out under a running plan.
        final WorkRecord first = started();
        projects.hostedHere("project", true);
        projects.put("project", URL, null);
        release();
        projects.forgetAll();
        first.close();
        steps.clear();
        reasons.clear();

        reachable = false;
        final WorkRecord second = started();
        try {
            projects.hostedHere("project", true);
            for (int tries = 0; tries < 2; tries++) {
                assertThatThrownBy(() -> projects.put("project", URL, null))
                        .as("not opened")
                        .isInstanceOf(StoreException.Unreachable.class);
            }
            assertThat(steps)
                    .as("held from the first try on")
                    .containsExactly(
                            "hold matrix before it answers", "hold forge before it answers");
            assertThat(reasons).as("the plan is read").containsOnly("1 running plan");
            projects.hostedHere("project", false);
            assertThat(steps).as("hosted elsewhere now").hasSize(3);

            reachable = true;
            projects.put("project", URL, null);
            assertThat(steps).as("the same hold once it is open").hasSize(3);

            reachable = false;
            assertThatThrownBy(() -> projects.tracker().reopen("project", () -> {}))
                    .as("not opened anew")
                    .isInstanceOf(StoreException.Unreachable.class);
            assertThat(steps).as("held though it is unknown now").hasSize(3);

            projects.remove("project", open -> open);
            assertThat(steps)
                    .as("let go with the project")
                    .endsWith("let go matrix before it answers")
                    .hasSize(4);
        } finally {
            projects.forgetAll();
            second.close();
        }
    }

    @Test
    void aProjectWhoseRecordCannotBeReadHoldsAndSaysSo() throws java.io.IOException {
        // Harm: a damaged record lets the homeserver be taken out under a plan nobody can read.
        final WorkRecord first = started();
        projects.put("project", URL, null);
        release();
        projects.forgetAll();
        first.close();
        steps.clear();
        reasons.clear();
        final List<Path> records;
        try (java.util.stream.Stream<Path> files = Files.walk(state)) {
            records = files.filter(file -> file.endsWith("work.json")).toList();
        }
        assertThat(records).as("the project's record").hasSize(1);
        Files.writeString(records.getFirst(), "marker");

        final WorkRecord second = started();
        try {
            projects.put("project", URL, null);
            assertThatThrownBy(() -> projects.work("project"))
                    .as("its work is not opened")
                    .isInstanceOf(RuntimeException.class);
            assertThat(steps).as("held").containsExactly("hold matrix before it answers");
            assertThat(reasons).as("the reason").containsExactly("1 plan that cannot be read");
        } finally {
            projects.forgetAll();
            second.close();
        }
        assertThat(steps).as("let go as the planner stops").hasSize(2);
    }

    @Test
    void aProjectHostedElsewhereHoldsTheHomeserverAloneUntilThisComputerHostsIt() {
        // Harm: this computer's forge is kept for a project that does not use it, or a change of
        // the project's host leaves its forge unprotected or opens the project anew.
        final WorkRecord records = started();
        try {
            projects.put("project", URL, null);
            release();
            assertThat(steps).as("a running plan, hosted elsewhere").containsExactly("hold matrix");

            final PlannedProjects planned =
                    new PlannedProjects(
                            projects,
                            new ChangesRegistry(
                                    projects.tracker(),
                                    java.time.Duration.ofHours(1),
                                    java.util.concurrent.Executors
                                            .newSingleThreadScheduledExecutor()),
                            java.time.Duration.ofHours(1),
                            java.time.Duration.ofSeconds(1));
            planned.hosted("project", true);
            assertThat(steps).as("hosted here now").containsExactly("hold matrix", "hold forge");
            planned.hosted("project", false);
            assertThat(steps).as("and no longer").endsWith("hold forge", "let go forge").hasSize(3);
        } finally {
            projects.forgetAll();
            records.close();
        }
    }

    @Test
    void aProjectOpenedAnewNeverLetsGoMeanwhileAndARemovedOneDoes() {
        // Harm: the homeserver goes while a project with a running plan is opened anew, or stays
        // held for a project the planner no longer has.
        final WorkRecord records = started();
        try {
            projects.put("project", URL, null);
            release();
            projects.tracker().reopen("project", () -> {});
            assertThat(steps).as("one hold throughout").containsExactly("hold matrix");

            projects.remove("project", open -> open);
            assertThat(steps)
                    .as("let go with the project")
                    .containsExactly("hold matrix", "let go matrix before it answers");
        } finally {
            projects.forgetAll();
            records.close();
        }
    }
}
