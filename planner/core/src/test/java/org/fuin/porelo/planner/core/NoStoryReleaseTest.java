package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;

/**
 * A released plan's issue of no story is ordered and started as a story of that one issue, under
 * the issue's own id, beside the plan's stories.
 */
class NoStoryReleaseTest {

    /** An issue of no story, named by its tracker reference as GitHub's store names it. */
    private static final String ALONE = "alpha#7";

    /** An issue of no story named as a local directory names it, which no story id can be. */
    private static final String LOCAL = "NN1";

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final FakePlanCodec codec = new FakePlanCodec();

    private int drawn;

    private final PlannedRecord planned = new PlannedRecord(f.record, codec, clock);

    private final WorkRun run =
            new WorkRun(
                    f.store,
                    f.store.rules,
                    planned,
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
                            "host-1"));

    /**
     * The fixture's story ST1 with AA1, and the issue of no story given, both in Backlog with an
     * estimate, on the fixture's workflow with its measured states named, so a draft of them has no
     * open check and the release orders toward Building.
     */
    private void boardWith(final String alone) {
        final Board source = f.store.current;
        final List<Issue> issues = new ArrayList<>();
        for (final Issue issue : source.issues()) {
            issues.add(estimated(issue));
        }
        issues.add(
                estimated(
                        new Issue(
                                alone,
                                "alpha",
                                "Alone",
                                "Backlog",
                                null,
                                List.of(),
                                null,
                                null,
                                "**What must be true.** Preserve work.")));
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
                        issues.stream().map(NoStoryReleaseTest::named).toList(),
                        source.repositories(),
                        List.of(),
                        // A tracker keeps the board of an issue that can be worked alone.
                        alone.equals(ALONE));
    }

    /** The issue with the names a tracker gives it. */
    private static Issue named(final Issue issue) {
        return issue.withNames(
                new org.fuin.porelo.planner.store.ItemNames(
                        issue.id(), issue.id(), "example-org/" + issue.id()));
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

    private PlanReleases.Released released(final String alone) {
        boardWith(alone);
        final PlanReleases.Draft draft =
                run.releases()
                        .create(
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA1", "ST1"),
                                                new Scope.Entry(alone, null))),
                                "project");
        assertThat(draft.checks()).as("a draft that may be released").isEmpty();
        final String id = draft.plan().id();
        return run.releases()
                .release(
                        Objects.requireNonNull(run.plans(id), "the draft"),
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
    }

    @Test
    void aReleaseWhoseStoryAnotherPlanTookWhileItsMarksWereWrittenIsRefusedAndUnmarked() {
        // Harm: two plans work one story, or a refused release leaves its marks on the board, so
        // no other plan may take its issues.
        boardWith(ALONE);
        final PlanReleases.Draft draft =
                run.releases().create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        assertThat(draft.checks()).as("a draft that may be released").isEmpty();
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    otherPlanStarted();
                };

        org.assertj.core.api.Assertions.assertThatThrownBy(
                        () ->
                                run.releases()
                                        .release(
                                                Objects.requireNonNull(
                                                        run.plans(draft.plan().id()), "the draft"),
                                                draft.plan().revision(),
                                                new org.fuin.porelo.planner.core.plan.PlanDrafts
                                                        .Given(
                                                        draft.plan().bounds().end(),
                                                        org.fuin.porelo.planner.core.plan.PlanRules
                                                                .TOKENS),
                                                "project"))
                .as("refused where its start is recorded")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.name())
                                        .as("its open check")
                                        .isEqualTo("DraftNotReady"));
        assertThat(f.store.board().issue("AA1").orElseThrow().plan())
                .as("its mark cleared")
                .isNullOrEmpty();
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();
    }

    /** Writes the start of another plan of ST1, as another window's release does. */
    private void otherPlanStarted() {
        final Map<String, String> change = new java.util.HashMap<>();
        change.put("end", "2026-01-01T12:00:00Z");
        change.put("tokens", "1000");
        change.put("story", "ST1");
        change.put("issues", "AA1");
        change.put("run", "run-1");
        planned.commitPlan(
                "plan-other",
                revision ->
                        codec.line(
                                new org.fuin.porelo.planner.core.plan.PlanEvent(
                                        revision,
                                        clock.instant(),
                                        org.fuin.porelo.planner.core.plan.EventKind.PLAN_STARTED,
                                        Maker.PERSON,
                                        org.fuin.porelo.planner.core.plan.PlanReasons.STARTED_WORK,
                                        null,
                                        "plan-other",
                                        change)));
    }

    @Test
    void aPlanOfOneStoryAndOneIssueOfNoStoryStartsBoth() {
        // Harm: a released issue of no story is held by its plan, and so by no other, but never
        // worked: it waits until the plan's end, and the person is told only that it was refused.
        final PlanReleases.Released released = released(ALONE);

        assertThat(released.orders()).as("one order each").hasSize(2);
        for (final PlanReleases.Ordered ordered : released.orders()) {
            assertThat(ordered.refused()).as("%s not refused", ordered.run()).isNull();
            assertThat(Objects.requireNonNull(ordered.order(), ordered.run()).tasks())
                    .as("%s offers its work", ordered.run())
                    .isNotEmpty();
        }
        final PlanReleases.Ordered alone = released.orders().get(1);
        assertThat(alone.run()).as("the issue's own order").isEqualTo(ALONE);
        assertThat(alone.story()).as("of no story").isNull();
        final Run work = Objects.requireNonNull(run.work(ALONE), "the issue's run");
        assertThat(work.ofNoStory()).as("a run of the issue of no story").isTrue();
        assertThat(work.plan()).as("in the released plan").isEqualTo(released.plan().id());
        assertThat(work.issues().keySet()).as("its one issue").containsExactly(ALONE);
        assertThat(Objects.requireNonNull(run.work("ST1"), "the story's run").plan())
                .as("the story's run in the same plan")
                .isEqualTo(released.plan().id());
        assertThat(f.store.current.story(ALONE)).as("the store's board gains no story").isEmpty();
    }

    @Test
    void anIssueOfNoStoryWhoseIdCannotStandAsAStorysIsRefusedAndTheStoryRuns() {
        // Harm: an issue of a local directory, whose id no story can carry, fails the whole
        // release, or is refused without its name, so the person cannot tell what was not ordered.
        final PlanReleases.Released released = released(LOCAL);

        assertThat(released.orders()).as("one order each").hasSize(2);
        assertThat(released.orders().get(0).refused()).as("the story ordered").isNull();
        final WorkRefusal refused =
                Objects.requireNonNull(released.orders().get(1).refused(), "the issue's refusal");
        assertThat(refused.name()).as("named").isEqualTo("IssueOfNoStory");
        assertThat(run.snapshot().runs()).as("no run").doesNotContainKey(LOCAL);
    }

    @Test
    void anIssueOfNoStoryWhoseIdHasAStorysOwnShapeIsRefused() {
        // Harm: a local directory's issue named like a story (ST and a number) is worked under a
        // story id the board may give a real story later, so that story's run and the issue's mix.
        final PlanReleases.Released released = released("ST9");

        final WorkRefusal refused =
                Objects.requireNonNull(released.orders().get(1).refused(), "the issue's refusal");
        assertThat(refused.name()).as("named").isEqualTo("IssueOfNoStory");
        assertThat(run.snapshot().runs()).as("no run").doesNotContainKey("ST9");
    }

    @Test
    void theWorkViewOfARunOfNoStoryNamesItsIssueAndTitle() {
        // Harm: the window opens the run's work and finds no such story, so a running issue of no
        // story cannot be followed or stopped there.
        released(ALONE);

        final Story read = run.view(ALONE, (board, snapshot) -> board.story(ALONE).orElseThrow());

        assertThat(read.title()).as("the issue's title").isEqualTo("Alone");
        assertThat(read.issues()).as("its one issue").containsExactly(ALONE);
        assertThat(
                        run.<Boolean>view(
                                ALONE,
                                (board, snapshot) ->
                                        !org.fuin.porelo.planner.core.work.RunKeys.ofStory(
                                                        snapshot, ALONE)
                                                .isEmpty()))
                .as("its run beside it")
                .isTrue();
        assertThat(
                        run.<java.util.Optional<org.fuin.porelo.planner.store.Story>>view(
                                (board, snapshot) -> board.story(ALONE)))
                .as("the board the window lists holds the issue as one of no story")
                .isEmpty();
        assertThat(
                        run.<java.util.Optional<org.fuin.porelo.planner.store.Story>>view(
                                "ST1", (board, snapshot) -> board.story(ALONE)))
                .as("another key's view gains no story")
                .isEmpty();
    }

    @Test
    void anIssueHungIntoAStoryWhileItsRunWorksKeepsItsRunOfNoStory() {
        // Harm: the issue's run loses the story it is worked under once a person hangs the issue
        // into a story, so its task's next report fails and its work is never followed again.
        final PlanReleases.Released released = released(ALONE);
        final String offer =
                Objects.requireNonNull(released.orders().get(1).order(), "the issue's order")
                        .tasks()
                        .getFirst()
                        .offer();
        final Board before = f.store.current;
        final Story story = before.story("ST1").orElseThrow();
        final Board hung =
                new Board(
                        before.revision(),
                        before.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        story.size(),
                                        List.of("AA1", ALONE),
                                        story.description(),
                                        story.link())),
                        before.issues(),
                        before.repositories(),
                        List.of(),
                        before.tracked());
        // The person hangs the issue into the story through the gate a story's issue list is
        // set through; no run owns it there, so nothing refuses it.
        run.itemSaves()
                .storyIssues(
                        "ST1",
                        List.of("AA1", ALONE),
                        board -> {},
                        board -> {
                            f.store.current = hung;
                            return Boolean.TRUE;
                        });

        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        // Its end is judged on the story it is worked under, and its next step offered.
        run.report(
                "task",
                new Report(
                        offer,
                        Event.ENDED,
                        "box",
                        "workstation",
                        WorkRunSupport.ended("Built\nFindings: none")));

        final Run work = Objects.requireNonNull(run.work(ALONE), "the issue's run");
        assertThat(work.ofNoStory()).as("still a run of no story").isTrue();
        assertThat(work.offers())
                .as("its task ended")
                .anyMatch(o -> o.id().equals(offer) && o.status().equals("ENDED"));
        assertThat(work.offers())
                .as("its next step offered")
                .anyMatch(o -> !o.id().equals(offer) && o.status().equals("OFFERED"));
        assertThat(
                        run.<java.util.List<String>>view(
                                ALONE,
                                (board, snapshot) -> board.story(ALONE).orElseThrow().issues()))
                .as("its run's view keeps the story of its one issue")
                .containsExactly(ALONE);
        assertThat(f.store.current.story("ST1").orElseThrow().issues())
                .as("the board shows the issue in the story it was hung into")
                .containsExactly("AA1", ALONE);
    }

    @Test
    void twoReadsOfTheBoardKeepARunOfNoStory() {
        // Harm: the reads of the tracker drop the run of an issue of no story, whose key no story
        // of the board holds, so its released work is lost.
        released(ALONE);

        run.looked(f.store.current);
        run.looked(f.store.current);

        final Run work = Objects.requireNonNull(run.work(ALONE), "the issue's run kept");
        assertThat(work.ofNoStory()).as("still a run of no story").isTrue();
    }

    @Test
    void twoReadsOfTheBoardAskNobodyAboutTheTaskOfARunOfNoStory() {
        // Harm: a person is asked about a released issue of no story while it is built, as its run
        // reads as the run of a story gone from the board.
        final PlanReleases.Released released = released(ALONE);
        final String offer =
                Objects.requireNonNull(released.orders().get(1).order(), "the issue's order")
                        .tasks()
                        .getFirst()
                        .offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));

        run.looked(f.store.current);
        run.looked(f.store.current);

        assertThat(Objects.requireNonNull(run.work(ALONE), "the issue's run").offers())
                .as("its task still at work")
                .anyMatch(o -> o.id().equals(offer) && o.status().equals("STARTED"));
        assertThat(run.work(ALONE).issues().values())
                .as("what it asks")
                .noneMatch(NextStep.Progress::needsYou);
    }

    @Test
    void anIssueOfNoStoryGoneFromTheBoardTakesItsIdleRunWithIt() {
        // Harm: the run of an issue removed from the board stays in the record for ever, as the
        // run of a story gone does not.
        released(ALONE);
        final Board before = f.store.current;
        f.store.current =
                new Board(
                        before.revision(),
                        before.workflow(),
                        before.stories(),
                        before.issues().stream().filter(i -> !i.id().equals(ALONE)).toList(),
                        before.repositories(),
                        List.of(),
                        before.tracked());

        run.looked(f.store.current);
        run.looked(f.store.current);

        assertThat(run.snapshot().runs())
                .as("the gone issue's run dropped")
                .doesNotContainKey(ALONE);
    }

    @Test
    void anIssueOfNoStoryIsHungIntoAStoryWhileItsTaskWorksAndTheTaskWorksOn() {
        // Harm: hanging a released issue of no story into a story is refused while its task
        // works, as if it were taken from another story's run; or the hang-in stops its run.
        final PlanReleases.Released released = released(ALONE);
        final String offer =
                Objects.requireNonNull(released.orders().get(1).order(), "the issue's order")
                        .tasks()
                        .getFirst()
                        .offer();
        run.report("task", new Report(offer, Event.STARTED, "box", "workstation", null));
        final Board before = f.store.current;
        final Story story = before.story("ST1").orElseThrow();
        final Board hung =
                new Board(
                        before.revision(),
                        before.workflow(),
                        List.of(
                                new Story(
                                        story.id(),
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        story.size(),
                                        List.of("AA1", ALONE),
                                        story.description(),
                                        story.link())),
                        before.issues(),
                        before.repositories(),
                        List.of(),
                        before.tracked());

        final Boolean saved =
                run.itemSaves()
                        .storyIssues(
                                "ST1",
                                List.of("AA1", ALONE),
                                board -> {},
                                board -> {
                                    f.store.current = hung;
                                    return Boolean.TRUE;
                                });

        assertThat(saved).as("the hang-in saved while the task works").isTrue();
        final Run work = Objects.requireNonNull(run.work(ALONE), "the issue's run");
        assertThat(work.ofNoStory()).as("still a run of no story").isTrue();
        assertThat(work.offers())
                .as("its task still at work")
                .anyMatch(o -> o.id().equals(offer) && o.status().equals("STARTED"));
    }
}
