package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.features.FakeFeatureLocks;
import org.fuin.porelo.planner.core.features.FeatureHolder;
import org.fuin.porelo.planner.core.features.FeatureLocks;
import org.fuin.porelo.planner.core.features.FeatureLocks.Feature;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/** A project's plans hold the homeserver from their release on, whatever the installation says. */
class PlanFeaturesTest {

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final AtomicReference<Instant> time =
            new AtomicReference<>(Instant.parse("2026-01-01T00:00:00Z"));

    private final Clock clock =
            new Clock() {
                @Override
                public java.time.ZoneId getZone() {
                    return ZoneOffset.UTC;
                }

                @Override
                public Clock withZone(final java.time.ZoneId zone) {
                    return this;
                }

                @Override
                public Instant instant() {
                    return time.get();
                }
            };

    private final AtomicReference<Installation.Fact> installation =
            new AtomicReference<>(Installation.Fact.ready());

    private final FakeFeatureLocks locks = new FakeFeatureLocks();

    private final FeatureHolder.Place place =
            new FeatureHolder(locks, Runnable::run, (when, then) -> () -> {}, line -> {})
                    .place("project", false);

    private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final FakePlanCodec codec = new FakePlanCodec();

    private int drawn;

    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    new PlannedRecord(f.record, codec, clock),
                    clock,
                    told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new org.fuin.porelo.planner.core.plan.PlanSchedule(
                                    f.store::board, Map::of),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            new Supplier<>() {

                                @Override
                                public String get() {
                                    return "plan-" + ++drawn;
                                }
                            },
                            told::add,
                            installation::get,
                            "host-1"),
                    place);

    /**
     * The fixture's story ST1 with AA1 in Backlog with an estimate, on the fixture's workflow with
     * its measured states named, so a draft of it has no open check.
     */
    private void readyBoard() {
        final Board source = f.store.current;
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : source.issues()) {
            issues.add(estimated(issue));
        }
        final Workflow workflow = source.workflow();
        f.store.current =
                new Board(
                        source.revision(),
                        new Workflow(
                                        workflow.states(),
                                        workflow.phases(),
                                        workflow.closed(),
                                        List.of("Building", "Reading", "Review"))
                                .marked(workflow.working(), workflow.review()),
                        source.stories(),
                        issues,
                        source.repositories());
    }

    /** The issue with an estimate, as a draft asks of each issue it releases. */
    private static Issue estimated(final Issue issue) {
        return new Issue(
                issue.id(),
                issue.repository(),
                issue.title(),
                issue.state(),
                issue.size(),
                issue.blockedBy(),
                issue.parent(),
                issue.link(),
                issue.text(),
                issue.worker(),
                issue.risk(),
                2.0,
                issue.minutes(),
                issue.priority(),
                issue.warnings(),
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created());
    }

    private PlanReleases.Draft draft() {
        readyBoard();
        return run.releases().create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
    }

    private PlanReleases.Released release(final PlanReleases.Draft draft, final long seen) {
        return run.releases()
                .release(
                        plans(draft),
                        seen,
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
    }

    private Plans plans(final PlanReleases.Draft draft) {
        return Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
    }

    @Test
    void aReleasedPlanHoldsTheHomeserverFromItsReleaseToItsEndByTime() {
        // Harm: the homeserver is taken out under a running plan, also while nobody can say
        // whether it is installed, or is kept for a plan that ended.
        final PlanReleases.Draft draft = draft();
        place.look();
        assertThat(locks.held).as("a draft needs nothing").isEmpty();

        final PlanReleases.Released released = release(draft, draft.plan().revision());
        assertThat(locks.held)
                .as("the running plan holds it once its release ended")
                .isEqualTo(Map.of(Feature.MATRIX, "1 running plan"));

        installation.set(Installation.Fact.unreadable("marker"));
        place.look();
        assertThat(locks.held).as("held while the installation cannot be read").hasSize(1);
        assertThat(locks.steps).as("the release's own hold goes on").containsExactly("hold matrix");

        time.set(released.plan().bounds().end());
        place.look();
        assertThat(locks.held).as("let go with the plan's end").isEmpty();
    }

    @Test
    void aTaskOfAnEndedPlanHoldsTheHomeserverUntilItIsGone() {
        // Harm: the homeserver goes under a task its plan's end left at work.
        final PlanReleases.Draft draft = draft();
        final PlanReleases.Released released = release(draft, draft.plan().revision());
        final String offer =
                Objects.requireNonNull(released.orders().getFirst().order(), "the order")
                        .tasks()
                        .getFirst()
                        .offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        time.set(released.plan().bounds().end());
        place.look();
        assertThat(locks.held).as("at work").containsValue("1 task of plans");

        run.report("task", new Report(offer, Event.STOPPED, "box", "workstation", null));
        place.look();
        assertThat(locks.held)
                .as("stopped, and nothing says it is gone")
                .containsValue("1 task of plans");
    }

    @Test
    void nothingOfAPlanStartsOnceItsEndTimeCameAlsoBeforeItsEndIsWritten() {
        // Harm: a plan goes on starting tasks past the end the person set, until something writes
        // that end.
        final PlanReleases.Draft draft = draft();
        final PlanReleases.Released released = release(draft, draft.plan().revision());
        assertThat(starts()).as("while it runs").isNotEmpty();

        time.set(released.plan().bounds().end());

        assertThat(run.endedPlans(run.snapshot()))
                .as("ended, though no event says so yet")
                .containsExactly(draft.plan().id());
        assertThat(starts()).as("at its end time").isEmpty();

        // Nobody can say whether the homeserver is there: the plan's end holds all the same.
        installation.set(Installation.Fact.unreadable("marker"));
        assertThat(starts()).as("its installation unread").isEmpty();
    }

    /** How a plan ends. */
    private enum End {
        PERSON,
        REVIEW,
        TIME
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.EnumSource(End.class)
    void theTaskAtWorkGoesOnAfterEachEndAndNoReadingOfItsWorkStarts(final End end) {
        // Harm: a plan's end stops a task at work and loses it, or the plan starts a reading after
        // the person's end of it.
        final PlanReleases.Draft draft = draft();
        final PlanReleases.Released released = release(draft, draft.plan().revision());
        final String offer =
                Objects.requireNonNull(released.orders().getFirst().order(), "the order")
                        .tasks()
                        .getFirst()
                        .offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        final Plans plan = plans(draft);

        switch (end) {
            case PERSON ->
                    plan.end(Objects.requireNonNull(plan.plan(), "plan").revision(), "project");
            case REVIEW -> {
                final Board board = f.store.current;
                f.store.current =
                        new Board(
                                new org.fuin.porelo.planner.store.Revision("by hand"),
                                board.workflow(),
                                board.stories(),
                                board.issues().stream().map(i -> i.withState("Review")).toList(),
                                board.repositories());
                plan.polled(f.store.current);
            }
            case TIME -> time.set(released.plan().bounds().end());
        }

        assertThat(Objects.requireNonNull(plan.plan(), "plan").state())
                .as("the plan")
                .isEqualTo(PlanState.ENDED);
        assertThat(run.active("ST1")).as("its task at work").isNotEmpty();
        if (end != End.REVIEW) {
            run.report(
                    "task",
                    new Report(
                            offer,
                            Event.ENDED,
                            "box",
                            "workstation",
                            WorkRunSupport.ended("Built\nFindings: none")));
            assertThat(Objects.requireNonNull(run.work("ST1")).offers())
                    .as("its work asks for a reading")
                    .anyMatch(each -> each.status().equals("OFFERED"));
        }
        assertThat(starts()).as("what starts").isEmpty();
    }

    private List<org.fuin.porelo.planner.core.porelo.OfferStarts.Candidate> starts() {
        return org.fuin.porelo.planner.core.porelo.OfferStarts.waiting(
                        run.snapshot(),
                        f.store.current,
                        f.store.work,
                        run.endedPlans(run.snapshot()))
                .candidates();
    }

    @Test
    void aReleaseDuringTheHomeserversRemovalIsRefusedAndChangesNothing() {
        // Harm: a plan starts on a homeserver that is going, or the refusal leaves a mark.
        final PlanReleases.Draft draft = draft();
        final Board before = f.store.current;
        for (final Map.Entry<FeatureLocks.Outcome, String> refusal :
                List.of(
                        Map.entry(
                                (FeatureLocks.Outcome) new FeatureLocks.BeingTakenOut(),
                                "HomeserverBeingRemoved"),
                        Map.entry(
                                (FeatureLocks.Outcome) new FeatureLocks.CannotCheck("marker"),
                                "InstallationUnreadable"))) {
            locks.refusal = refusal.getKey();

            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class, () -> release(draft, draft.plan().revision()));

            assertThat(refused.name()).as("the refusal").isEqualTo(refusal.getValue());
            assertThat(plans(draft).draft("project").state())
                    .as("still a draft")
                    .isEqualTo(PlanState.DRAFT);
            assertThat(f.store.current).as("no issue marked").isSameAs(before);
        }

        locks.refusal = new FeatureLocks.NotInstalled();
        assertThat(release(draft, draft.plan().revision()).plan().running())
                .as("a homeserver without a lock file lets the release go on")
                .isTrue();
    }

    @Test
    void aReleaseIsRefusedWhenTheHomeserverWentBeforeItWasHeld() {
        // Harm: a plan starts on a homeserver whose removal ended between the check and the hold.
        final PlanReleases.Draft draft = draft();
        locks.refusal = new FeatureLocks.NotInstalled();
        locks.meanwhile = () -> installation.set(Installation.Fact.homeserverMissing());

        final WorkRefusal refused =
                catchThrowableOfType(
                        WorkRefusal.class, () -> release(draft, draft.plan().revision()));

        assertThat(refused).as("the release is refused").isNotNull();
        assertThat(refused.name()).as("the refusal").isEqualTo("PlansNeedHomeserver");
    }

    @Test
    void aReleaseRefusedForItsDraftLetsTheHomeserverGoAgain() {
        // Harm: one refused release keeps the homeserver for ever.
        final PlanReleases.Draft draft = draft();

        final WorkRefusal refused =
                catchThrowableOfType(
                        WorkRefusal.class, () -> release(draft, draft.plan().revision() + 1));

        assertThat(refused.name()).as("another revision").isEqualTo("PlanChanged");
        assertThat(locks.steps)
                .as("held before the draft was judged, then let go")
                .containsExactly("hold matrix", "let go matrix");
    }
}
