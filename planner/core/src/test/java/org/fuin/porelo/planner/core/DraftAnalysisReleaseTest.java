package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.DraftCheck;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Revision;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * Where the work rules ask for an analysis, a plan's draft is analyzed whole: its agents set its
 * order as revisions of the draft, and it is released only once the person accepted its analysis;
 * the blockers its agents set hold their issues on the board from the release on.
 */
class DraftAnalysisReleaseTest {

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);

    private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final FakePlanCodec codec = new FakePlanCodec();

    private int drawn;

    private org.fuin.porelo.planner.core.porelo.Installation.Fact installation =
            org.fuin.porelo.planner.core.porelo.Installation.Fact.ready();

    private final PlannedRecord planned = new PlannedRecord(f.record, codec, clock);

    private final Drafts drafts = new Drafts();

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
                            new org.fuin.porelo.planner.core.plan.PlanSchedule(f.store::board),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            new Supplier<>() {

                                @Override
                                public String get() {
                                    return "d" + ++drawn;
                                }
                            },
                            told::add,
                            () -> installation,
                            "host-1"));

    DraftAnalysisReleaseTest() {
        f.store.current = board("Backlog");
        f.store.work = analyzing();
        run.draftAnalyses(drafts);
    }

    /**
     * The stories ST1 with AA1 and ST3 with AA2 in the state given, AA3 waiting for its analysis in
     * Idea, on a workflow whose analysis comes before the backlog.
     */
    private static Board board(final String state) {
        return new Board(
                new Revision("board@1"),
                new Workflow(
                                List.of(
                                        "Idea",
                                        "In analysis",
                                        "Analyzed",
                                        "Backlog",
                                        "Building",
                                        "Reading",
                                        "Review",
                                        "Reworking",
                                        "Finished"),
                                List.of(),
                                List.of("Finished"),
                                List.of("Building", "Reading", "Review", "Reworking", "Finished"))
                        .marked(
                                List.of("In analysis", "Building", "Reading", "Reworking"),
                                "Review"),
                List.of(
                        new Story("ST1", "Story", state, "High", null, List.of("AA1"), "", null),
                        new Story("ST3", "Third", state, "High", null, List.of("AA2"), "", null),
                        new Story("ST2", "Other", "Idea", "High", null, List.of("AA3"), "", null)),
                List.of(issue("AA1", state), issue("AA2", state), issue("AA3", "Idea")),
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha")));
    }

    /** An issue in the state given, with an estimate, as a draft asks of each issue it releases. */
    private static Issue issue(final String id, final String state) {
        final Issue plain =
                new Issue(
                        id,
                        "alpha",
                        "Issue " + id,
                        state,
                        null,
                        List.of(),
                        null,
                        null,
                        "**What must be true.** Preserve work.");
        return new Issue(
                plain.id(),
                plain.repository(),
                plain.title(),
                plain.state(),
                plain.size(),
                plain.blockedBy(),
                plain.parent(),
                plain.link(),
                plain.text(),
                plain.worker(),
                plain.risk(),
                2.0,
                plain.minutes(),
                plain.priority(),
                plain.warnings(),
                plain.waitsOn(),
                plain.version(),
                plain.labels(),
                plain.stateSince(),
                plain.created());
    }

    /** The fixture's rules with a working state whose rule asks for an analysis. */
    private static Work analyzing() {
        final Work plain = NextStepTest.rules();
        final Map<String, WorkRule> rules = new LinkedHashMap<>(plain.rules());
        rules.put(
                "In analysis",
                new WorkRule(
                        List.of("Idea"),
                        "Analyzed",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Analyze {story}: {issues}; {tasks}",
                        Map.of("codex", "model"),
                        Map.of(),
                        WorkRule.Result.ANALYSIS,
                        Roles.forRule(null, WorkRule.Result.ANALYSIS)));
        return new Work(rules, List.of());
    }

    private PlanReleases.Draft drafted(final String... issues) {
        final List<Scope.Entry> entries = new ArrayList<>();
        for (final String issue : issues) {
            entries.add(new Scope.Entry(issue, issue.equals("AA2") ? "ST3" : "ST1"));
        }
        return run.releases().create(new Scope(entries), "project");
    }

    private Plans plans(final PlanReleases.Draft draft) {
        return Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
    }

    private PlanReleases.Released release(final String id) {
        final Plans plans = Objects.requireNonNull(run.plans(id), "the draft");
        final Plan plan = Objects.requireNonNull(plans.plan(), "the plan");
        return run.releases().release(plans, plan.revision(), given(plan), "project");
    }

    /** The end and tokens the draft shows, as the person releases it with. */
    private static org.fuin.porelo.planner.core.plan.PlanDrafts.Given given(final Plan plan) {
        return new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                plan.bounds().end(), plan.bounds().tokens());
    }

    @Test
    void aDraftIsNotReleasableUntilItsAnalysisIsAccepted() {
        // Harm: a plan whose analysis nobody accepted is released and its agents start on an order
        // and a scope the person never saw settled.
        final PlanReleases.Draft draft = drafted("AA1");

        assertThat(drafts.made)
                .as("the draft's analysis made at its change")
                .containsExactly("d1:[ST1]");
        assertThat(draft.checks())
                .as("its one open check, naming its analysis")
                .singleElement()
                .satisfies(
                        check -> {
                            assertThat(check.kind())
                                    .isEqualTo(DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED);
                            assertThat(check.issue()).isEqualTo("AA1");
                            assertThat(check.names()).isEqualTo("analysis-1");
                            assertThat(check.settles()).isEmpty();
                        });
        assertThatThrownBy(() -> release(draft.plan().id()))
                .as("the release refused")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("DraftAnalysisNotAccepted");
                            assertThat(refused.parameters())
                                    .containsEntry("analysis", "analysis-1");
                            assertThat(refused.parameters().get("checks"))
                                    .as("naming its one check")
                                    .asInstanceOf(
                                            org.assertj.core.api.InstanceOfAssertFactories.LIST)
                                    .singleElement()
                                    .asInstanceOf(
                                            org.assertj.core.api.InstanceOfAssertFactories.MAP)
                                    .containsEntry("kind", "ANALYSIS_NOT_ACCEPTED")
                                    .containsEntry("names", "analysis-1");
                        });
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();

        drafts.accepted.add("analysis-1");

        assertThat(run.releases().read(plans(draft), true, "project").checks())
                .as("no check once it is accepted")
                .isEmpty();
        assertThat(release(draft.plan().id()).orders()).as("then released").hasSize(1);
    }

    @Test
    void aDraftOfAProjectWhoseRulesAskForNoAnalysisIsReleasedAsBefore() {
        // Harm: a project with no analysis in its work rules can never release a draft again.
        f.store.work = NextStepTest.rules();

        final PlanReleases.Draft draft = drafted("AA1");

        assertThat(drafts.made).as("no analysis made").isEmpty();
        assertThat(draft.checks()).as("no check").isEmpty();
        assertThat(release(draft.plan().id()).orders()).as("released").hasSize(1);
    }

    @Test
    void anOpenAnalysisBesideAnotherCheckIsNamedAmongTheDraftsChecks() {
        // Harm: the person settles the named check and is refused again for one never named.
        f.store.current = board("Building");

        final PlanReleases.Draft draft = drafted("AA1");

        assertThat(draft.checks().stream().map(DraftCheck.Check::kind))
                .as("the analysis's check after the others")
                .containsExactly(
                        DraftCheck.Kind.NOT_IN_BACKLOG, DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED);
        assertThatThrownBy(() -> release(draft.plan().id()))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("DraftNotReady"));
    }

    @Test
    void aChangeOfTheDraftsStoriesMakesItsAnalysisAnewAlsoOnceAccepted() {
        // Harm: a draft whose stories changed after its analysis was accepted is released on an
        // analysis of other stories.
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.accepted.add("analysis-1");

        final PlanReleases.Draft changed =
                run.releases()
                        .set(
                                plans(draft),
                                draft.plan().revision(),
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA1", "ST1"),
                                                new Scope.Entry("AA3", "ST2"))),
                                "project");

        assertThat(drafts.made).as("made anew").containsExactly("d1:[ST1]", "d1:[ST1, ST2]");
        assertThat(changed.checks().getLast().kind())
                .as("the gate open again for the new one")
                .isEqualTo(DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED);
        assertThat(changed.checks().getLast().names()).isEqualTo("analysis-2");
    }

    @Test
    void aDraftWhoseIdGivesNoChatNameIsRefusedWritingNothing() {
        // Harm: the analysis of a plan runs in a chat the released plan cannot keep, or a draft
        // is written whose analysis can never be made.
        final Plans draft = Objects.requireNonNull(run.plans("x".repeat(60)), "a plan");
        // Made at the plan alone, which makes no analysis.
        final long seen =
                draft.setDraft(null, new Scope(List.of(new Scope.Entry("AA3", null))), "project")
                        .revision();

        assertThatThrownBy(
                        () ->
                                run.releases()
                                        .set(
                                                draft,
                                                seen,
                                                new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                                                "project"))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
        assertThat(drafts.made).as("no analysis made").isEmpty();
    }

    @Test
    void anAgentsOrderBecomesARevisionOfTheDraftByThePlannerOnce() {
        // Harm: an agent's move needs the person's answer, names nobody, or is applied twice
        // after a restart.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        final Scope reordered =
                new Scope(List.of(new Scope.Entry("AA2", "ST3"), new Scope.Entry("AA1", "ST1")));

        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                1,
                                draft.plan().revision(),
                                "porelo",
                                reordered,
                                Map.of("AA1", List.of("AA2")),
                                Map.of()))
                .as("written")
                .isTrue();
        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                1,
                                draft.plan().revision(),
                                "porelo",
                                reordered,
                                Map.of("AA1", List.of("AA2")),
                                Map.of()))
                .as("standing already")
                .isTrue();

        final List<PlanEvent> events = plans.kept();
        assertThat(events).as("one change of the order").hasSize(2);
        final PlanEvent ordered = events.getLast();
        assertThat(ordered.kind()).isEqualTo(EventKind.DRAFT_CHANGED);
        assertThat(ordered.maker().kind()).as("by the planner").isEqualTo(Maker.Kind.PLANNER);
        assertThat(ordered.reason().text()).as("naming the agent").contains("porelo");
        final Plan now = Objects.requireNonNull(plans.plan(), "the draft");
        assertThat(now.scope().ids()).as("in the agent's order").containsExactly("AA2", "AA1");
        assertThat(now.inputs().blockers())
                .as("the agent's blocker kept in the draft")
                .containsEntry("AA1", List.of("AA2"));
        assertThat(f.store.blockers).as("the board not written").isEmpty();

        run.releases()
                .set(
                        plans,
                        now.revision(),
                        new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                        "project");
        assertThat(Objects.requireNonNull(plans.plan(), "the draft").inputs().blockers())
                .as("a blocker on an issue the person took out goes with it")
                .isEmpty();
    }

    @Test
    void aLaneTakesAtMostWhatItsAgentFoundSensibleOnceThePlanRuns() {
        // Harm: a person gives a lane more sub-agents than its agent found sensible, and the plan
        // computes an end its work cannot reach.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        most(plans, 1, Map.of("alpha", 2));
        drafts.accepted.add("analysis-1");
        final Plan running = release(plans.id()).plan();

        assertThatThrownBy(() -> plans.setInputs(now(plans), subAgents(3), "project"))
                .as("one more than the lane's agent gave")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("InvalidInput");
                            assertThat(refused.getMessage())
                                    .as("naming the lane and its most")
                                    .contains("alpha", "2");
                        });
        assertThatThrownBy(() -> plans.preview(now(plans), subAgents(3), null, "project"))
                .as("a preview refuses as the save does")
                .isInstanceOf(WorkRefusal.class);

        final Plan set = plans.setInputs(now(plans), subAgents(2), "project");

        assertThat(running.inputs().subAgentsMost())
                .as("kept by the release")
                .isEqualTo(Map.of("alpha", 2));
        assertThat(set.inputs().subAgents())
                .as("as many as sensible")
                .isEqualTo(Map.of("alpha", 2));
        assertThatThrownBy(() -> plans.setInputs(now(plans), subAgents(3), "project"))
                .as("still refused after an input was set")
                .isInstanceOf(WorkRefusal.class);
    }

    @Test
    void theMostPerLaneGoesOnlyWithTheDraftsStories() {
        // Harm: a lane is held to what its agent said of other stories, or loses the bound because
        // the person chose a mode or changed an issue of the same story.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        most(plans, 1, Map.of("alpha", 2));

        plans.setDraft(now(plans), draft.plan().scope(), Map.of("ST1", "AGENT"), "project");
        assertThat(mostOf(plans)).as("the same stories").isEqualTo(Map.of("alpha", 2));

        plans.setDraft(now(plans), new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
        assertThat(mostOf(plans)).as("a story taken out").isEmpty();
    }

    /** Writes the most per lane alone, as an agent's result of an analysis's revision does. */
    private static void most(
            final Plans plans, final int revision, final Map<String, Integer> most) {
        final Plan plan = Objects.requireNonNull(plans.plan(), "the draft");
        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                revision,
                                plan.revision(),
                                "alpha",
                                plan.scope(),
                                plan.inputs().blockers(),
                                most))
                .as("written")
                .isTrue();
    }

    private static Map<String, Integer> mostOf(final Plans plans) {
        return Objects.requireNonNull(plans.plan(), "the plan").inputs().subAgentsMost();
    }

    private static long now(final Plans plans) {
        return Objects.requireNonNull(plans.plan(), "the plan").revision();
    }

    private static org.fuin.porelo.planner.core.plan.InputsChange subAgents(final int count) {
        return new org.fuin.porelo.planner.core.plan.InputsChange(
                null, Map.of("alpha", count), null, null, null, null, null);
    }

    @Test
    void anAgentsOrderKeepsTheModesThePersonChose() {
        // Harm: the agent's revision drops the person's modes, so the release orders each story
        // in the plan's default mode instead.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        final Plan chosen =
                plans.setDraft(
                        draft.plan().revision(),
                        draft.plan().scope(),
                        Map.of("ST1", "AGENT", "ST3", "UNATTENDED"),
                        "project");

        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                1,
                                chosen.revision(),
                                "porelo",
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA2", "ST3"),
                                                new Scope.Entry("AA1", "ST1"))),
                                Map.of(),
                                Map.of()))
                .as("written")
                .isTrue();

        final PlanEvent ordered = plans.kept().getLast();
        assertThat(ordered.maker().kind()).as("the agent's revision").isEqualTo(Maker.Kind.PLANNER);
        final Plan now = Objects.requireNonNull(plans.plan(), "the draft");
        assertThat(now.scope().ids()).as("in the agent's order").containsExactly("AA2", "AA1");
        assertThat(now.modes())
                .as("the person's modes, folded from the agent's revision")
                .containsExactlyInAnyOrderEntriesOf(Map.of("ST1", "AGENT", "ST3", "UNATTENDED"));
    }

    @Test
    void anAgentsOrderFormedBeforeThePersonsChangeWritesNothing() {
        // Harm: the agent's order, formed on the draft as it was, overwrites the change the person
        // made meanwhile.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        final long read = draft.plan().revision();
        run.releases()
                .set(
                        plans,
                        read,
                        new Scope(
                                List.of(
                                        new Scope.Entry("AA2", "ST3"),
                                        new Scope.Entry("AA1", "ST1"))),
                        "project");
        final long after = Objects.requireNonNull(plans.plan(), "the draft").revision();

        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                1,
                                read,
                                "porelo",
                                new Scope(
                                        List.of(
                                                new Scope.Entry("AA1", "ST1"),
                                                new Scope.Entry("AA2", "ST3"))),
                                Map.of(),
                                Map.of()))
                .as("not written")
                .isFalse();
        final Plan now = Objects.requireNonNull(plans.plan(), "the draft");
        assertThat(now.revision()).as("the person's change stands").isEqualTo(after);
        assertThat(now.scope().ids()).containsExactly("AA2", "AA1");
    }

    @Test
    void aDraftBlockerHoldsItsIssuesStartAfterTheRelease() {
        // Harm: a blocker the analysis set orders only the plan's picture, and the blocked issue
        // starts beside its blocker.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        plans.orderDraft(
                "analysis-1",
                1,
                draft.plan().revision(),
                "porelo",
                draft.plan().scope(),
                Map.of("AA2", List.of("AA1")),
                Map.of());
        drafts.accepted.add("analysis-1");

        final PlanReleases.Released released = release(draft.plan().id());

        assertThat(released.orders()).allSatisfy(order -> assertThat(order.refused()).isNull());
        assertThat(f.store.board().issue("AA2").orElseThrow().blockedBy())
                .as("written to the board at the release")
                .containsExactly("AA1");
        final Run work = Objects.requireNonNull(run.work("ST3"), "the blocked story's run");
        assertThat(work.heldBack()).as("the blocked issue held back").containsExactly("AA2");
    }

    @Test
    void aDeletedDraftsAnalysisIsEnded() {
        // Harm: the analysis of a draft that is gone runs on, its agents working for no plan.
        final PlanReleases.Draft draft = drafted("AA1");

        run.releases().delete(plans(draft), draft.plan().revision(), "project");

        assertThat(drafts.ended).containsExactly("analysis-1");
    }

    @Test
    void aReleaseRefusedAfterItsBlockerWriteWritesTheBlockersBack() {
        // Harm: a release refused after the blockers reached the board leaves them there, so the
        // draft's issues are held by blockers of a plan that never started.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        plans.orderDraft(
                "analysis-1",
                1,
                draft.plan().revision(),
                "porelo",
                draft.plan().scope(),
                Map.of("AA2", List.of("AA1")),
                Map.of());
        drafts.accepted.add("analysis-1");
        final Plan seen = Objects.requireNonNull(plans.plan(), "the draft");
        // A person's change of the draft while the release writes its marks.
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    run.releases().set(plans, seen.revision(), seen.scope(), "project");
                };

        assertThatThrownBy(
                        () ->
                                run.releases()
                                        .release(plans, seen.revision(), given(seen), "project"))
                .as("the release refused as changed")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("PlanChanged"));

        assertThat(f.store.blockers)
                .as("the blocker written, and then written back")
                .containsEntry("AA2", List.of());
        assertThat(f.store.board().issue("AA2").orElseThrow().blockedBy())
                .as("no blocker left on the board")
                .isEmpty();
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();
    }

    /**
     * A draft of AA1, AA2 and AA3, each in the backlog, that may be released, with the blockers its
     * analysis set.
     */
    private Plans blocked(final Map<String, List<String>> blockers) {
        final Board now = board("Backlog");
        f.store.current =
                new Board(
                        now.revision(),
                        now.workflow(),
                        now.stories(),
                        List.of(
                                issue("AA1", "Backlog"),
                                issue("AA2", "Backlog"),
                                issue("AA3", "Backlog")),
                        now.repositories());
        final Plans plans =
                plans(
                        run.releases()
                                .create(
                                        new Scope(
                                                List.of(
                                                        new Scope.Entry("AA1", "ST1"),
                                                        new Scope.Entry("AA2", "ST3"),
                                                        new Scope.Entry("AA3", "ST2"))),
                                        "project"));
        ordered(plans, blockers);
        drafts.accepted.add("analysis-1");
        return plans;
    }

    private static void ordered(final Plans plans, final Map<String, List<String>> blockers) {
        final Plan draft = Objects.requireNonNull(plans.plan(), "the draft");
        assertThat(
                        plans.orderDraft(
                                "analysis-1",
                                (int) draft.revision(),
                                draft.revision(),
                                "porelo",
                                draft.scope(),
                                blockers,
                                Map.of()))
                .as("the blockers kept in the draft")
                .isTrue();
    }

    /** AA2 and AA3 each blocked by AA1, written in this order. */
    private static Map<String, List<String>> two() {
        final Map<String, List<String>> blockers = new LinkedHashMap<>();
        blockers.put("AA2", List.of("AA1"));
        blockers.put("AA3", List.of("AA1"));
        return blockers;
    }

    private List<String> blockersOf(final String issue) {
        return f.store.board().issue(issue).orElseThrow().blockedBy();
    }

    /** A person's own write of an issue's blockers at the tracker. */
    private void person(final String issue, final String... blockers) {
        f.store.setBlockedBy(f.store.current.revision(), issue, List.of(blockers));
    }

    private long blockerWrites() {
        return f.queue.groups.stream()
                .filter(
                        group ->
                                group.commands().getFirst()
                                        instanceof
                                        org.fuin.porelo.planner.store.Command.SetBlockers)
                .count();
    }

    /**
     * A release whose blockers the tracker took the first of, its answer lost, so the queue keeps
     * the group until it knows how it ended.
     */
    private void lost(final Plans plans) {
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    f.queue.unsettled = true;
                    f.queue.answer =
                            new org.fuin.porelo.planner.store.CommandOutcome.Held(
                                    List.of(), List.of(), "timed out", true);
                };
        assertThatThrownBy(() -> release(plans.id())).as("the release refused").isNotNull();
        person("AA2", "AA1");
    }

    @Test
    void aReleaseRefusedAtItsSecondBlockerLeavesNoneOnTheBoard() {
        // Harm: an issue waits for a blocker of a plan that never started, and nobody set it.
        final Plans plans = blocked(two());
        f.store.refusesBlockersOf = "AA3";

        assertThatThrownBy(() -> release(plans.id()))
                .as("the release refused")
                .isInstanceOf(StoreException.NotSavable.class);

        assertThat(f.store.blockers).as("the first was written").containsKey("AA2");
        assertThat(blockersOf("AA2")).as("and is off the board again").isEmpty();
        assertThat(blockersOf("AA3")).isEmpty();
        assertThat(f.store.board().issue("AA2").orElseThrow().plan())
                .as("its mark cleared")
                .isNullOrEmpty();
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();
        assertThat(run.snapshot().markings()).as("nothing left to settle").isEmpty();
        assertThat(told)
                .as("the log names each blocker taken away")
                .anySatisfy(line -> assertThat(line).contains("AA1").contains("AA2"));
    }

    @Test
    void aBlockerWhoseWriteWasNotToldGoesOnceTheQueueKnowsHowItEnded() {
        // Harm: the tracker's lost answer hides a blocker of a plan that never started, and it
        // holds its issue for good.
        final Plans plans = blocked(two());
        lost(plans);

        run.clearEndedMarks();
        assertThat(blockersOf("AA2")).as("while the write may still come").containsExactly("AA1");
        assertThat(run.snapshot().markings()).as("still noted").containsKey(plans.id());

        f.queue.unsettled = false;
        run.clearEndedMarks();

        assertThat(blockersOf("AA2")).as("once the queue knows").isEmpty();
        assertThat(run.snapshot().markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void aBlockerThePersonAddedMeanwhileStaysWhenTheReleasesOwnIsTakenAway() {
        // Harm: the person's own blocker is lost with the refused plan's, and their issue starts
        // too early.
        final Plans plans = blocked(two());
        lost(plans);
        person("AA2", "AA1", "AA3");

        f.queue.unsettled = false;
        run.clearEndedMarks();

        assertThat(blockersOf("AA2")).containsExactly("AA3");
    }

    @Test
    void aBlockerThatStoodBeforeTheReleaseIsNeverTakenAway() {
        // Harm: a refused release takes off a blocker the person set before it, though the draft
        // only names it too.
        final Map<String, List<String>> blockers = two();
        blockers.put("AA2", List.of("AA1", "AA3"));
        final Plans plans = blocked(blockers);
        person("AA2", "AA1");
        f.store.refusesBlockersOf = "AA3";

        assertThatThrownBy(() -> release(plans.id())).isInstanceOf(StoreException.class);

        assertThat(blockersOf("AA2")).as("as the person left it").containsExactly("AA1");
    }

    @Test
    void aReleaseRefusedBeforeItsFirstBlockerWritesNoneBack() {
        // Harm: a write back of a list nobody changed overwrites what a person sets meanwhile.
        final Plans plans = blocked(two());
        f.store.refusesBlockersOf = "AA2";

        assertThatThrownBy(() -> release(plans.id())).isInstanceOf(StoreException.class);

        assertThat(blockerWrites()).as("the refused group alone").isEqualTo(1);
        assertThat(run.snapshot().markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void aLaterReleaseTakesAwayWhatAnEarlierRefusedOneAddedAndItDoesNotNeed() {
        // Harm: the draft is changed and runs, and an issue of it waits for a blocker neither the
        // plan nor the person knows of.
        final Plans plans = blocked(two());
        lost(plans);
        f.queue.unsettled = false;
        ordered(plans, Map.of("AA3", List.of("AA1")));

        release(plans.id());

        assertThat(blockersOf("AA2")).as("the earlier release's alone").isEmpty();
        assertThat(blockersOf("AA3")).as("the running plan's").containsExactly("AA1");
        assertThat(run.snapshot().markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void aLaterReleaseKeepsABlockerAnEarlierRefusedOneAddedThatItNeedsToo() {
        // Harm: the running plan's blocked issue starts beside its blocker.
        final Plans plans = blocked(two());
        lost(plans);
        f.queue.unsettled = false;

        release(plans.id());
        run.clearEndedMarks();

        assertThat(blockersOf("AA2")).containsExactly("AA1");
        assertThat(blockersOf("AA3")).containsExactly("AA1");
        assertThat(run.snapshot().markings()).as("nothing left to settle").isEmpty();
    }

    @Test
    void aRefusedBlockerWriteReleasesNothing() {
        // Harm: the plan runs without the blocker its analysis set, so the blocked issue starts
        // first.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        plans.orderDraft(
                "analysis-1",
                1,
                draft.plan().revision(),
                "porelo",
                draft.plan().scope(),
                Map.of("AA2", List.of("AA1")),
                Map.of());
        drafts.accepted.add("analysis-1");
        f.store.onSave =
                () -> {
                    f.store.onSave = null;
                    f.queue.failure = new StoreException.Unreachable("alpha", "timed out");
                };

        assertThatThrownBy(() -> release(draft.plan().id()))
                .as("the release refused")
                .isInstanceOf(StoreException.Unreachable.class);
        assertThat(Objects.requireNonNull(plans.plan(), "the draft").state().name())
                .as("still a draft")
                .isEqualTo("DRAFT");
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();
        assertThat(f.store.board().issue("AA1").orElseThrow().plan())
                .as("its marks cleared")
                .isNullOrEmpty();
    }

    @Test
    void aChangeOrReleaseOverTheSizeOfOneEventIsRefusedInWordsAndWritesNothing() {
        // Harm: the person's change or release fails with an unexpected error, or a release that
        // can never stand marks the issues on the board first.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        final Plan seen = draft.plan();
        drafts.accepted.add("analysis-1");
        final var board = f.store.board();
        codec.tooLong = event -> true;

        for (final org.assertj.core.api.ThrowableAssert.ThrowingCallable call :
                List.<org.assertj.core.api.ThrowableAssert.ThrowingCallable>of(
                        () -> drafted("AA1"),
                        () -> run.releases().set(plans, seen.revision(), seen.scope(), "project"),
                        () ->
                                plans.orderDraft(
                                        "analysis-1",
                                        1,
                                        seen.revision(),
                                        "porelo",
                                        seen.scope(),
                                        Map.of(),
                                        Map.of()),
                        () -> release(seen.id()))) {
            assertThatThrownBy(call)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
        }

        assertThat(plans.kept()).as("the draft's one event").hasSize(1);
        assertThat(f.store.board()).as("the board never written").isSameAs(board);
        assertThat(run.snapshot().markings()).as("no mark noted").isEmpty();
        assertThat(run.snapshot().runs()).as("nothing ordered").isEmpty();
    }

    @Test
    void aReleaseLargerThanItsDraftIsRefusedBeforeAnyMarkOrBlockerIsWritten() {
        // Harm: a release that can never stand writes its marks and blockers on the board first,
        // where a stop or a refused clean-up leaves them for a plan that never ran.
        final PlanReleases.Draft draft = drafted("AA1", "AA2");
        final Plans plans = plans(draft);
        plans.orderDraft(
                "analysis-1",
                1,
                draft.plan().revision(),
                "porelo",
                draft.plan().scope(),
                Map.of("AA2", List.of("AA1")),
                Map.of());
        drafts.accepted.add("analysis-1");
        final List<String> written = new ArrayList<>();
        f.store.onSave = () -> written.add("a save");
        codec.tooLong = event -> event.kind() == EventKind.PLAN_STARTED;

        assertThatThrownBy(() -> release(draft.plan().id()))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));

        assertThat(written).as("no mark written").isEmpty();
        assertThat(f.store.blockers).as("no blocker written").isEmpty();
        assertThat(run.snapshot().markings()).as("no mark noted").isEmpty();
        assertThat(Objects.requireNonNull(plans.plan(), "the draft").state().name())
                .as("still a draft")
                .isEqualTo("DRAFT");
    }

    @Test
    void anAcceptedDraftAnalysisMovesItsStoriesIssuesToAnalyzed() {
        // Harm: an issue the draft's analysis covered still waits for an analysis of its own, or
        // one in the backlog is moved back out of it, so no draft can release it.
        assertThat(run.draftAnalysisAccepted("analysis-1", List.of("AA1", "AA3")))
                .as("written")
                .isTrue();

        assertThat(f.store.board().issue("AA1").orElseThrow().state())
                .as("an issue in the backlog stays")
                .isEqualTo("Backlog");
        assertThat(f.store.board().issue("AA3").orElseThrow().state())
                .as("one where the analysis rule takes from moves to its done state")
                .isEqualTo("Analyzed");
        assertThat(f.queue.groups.getLast().rules())
                .as("the rule that asked, by the issue it moved")
                .isEqualTo(Map.of("AA3", "In analysis"));
    }

    @Test
    void anIssueWhoseAnalysisThePersonRejectedStaysAlsoAtTheFirstPollAfterARestart() {
        // Harm: an issue whose plan the person rejected is moved to analyzed and released without
        // a plan, at the acceptance or once a restarted planner tries the moves again.
        final PlanReleases.Draft draft = drafted("AA3");
        final String analysis = Objects.requireNonNull(run.draftAnalysis(draft.plan()));
        drafts.accepted.add(analysis);
        drafts.kept.add("AA3");

        assertThat(run.draftAnalysisAccepted(analysis, List.of("AA3")))
                .as("nothing left to move")
                .isTrue();
        run.draftAnalysesAccepted();

        assertThat(f.store.board().issue("AA3").orElseThrow().state())
                .as("where it stood")
                .isEqualTo("Idea");
    }

    @Test
    void anIssueTheDraftHoldsButItsAnalysisNeverHeldStaysAtTheFirstPollAfterARestart() {
        // Harm: an issue added to the draft after its analysis was made goes to the analyzed state
        // without a plan once the planner is started anew, and is built so.
        final String analysis = acceptedDraft("AA3");
        drafts.issues.put(analysis, List.of());

        run.draftAnalysesAccepted();

        assertThat(state("AA3")).as("where it stood").isEqualTo("Idea");
    }

    @Test
    void anAcceptedDraftThatCouldNotBeReadAtTheFirstPollAfterARestartIsMovedAtTheNext() {
        // Harm: its issues wait for an analysis forever, though nobody can accept it again.
        final String analysis = acceptedDraft("AA3");
        drafts.unread.add(analysis);

        run.draftAnalysesAccepted();
        run.draftAnalysesAccepted();

        assertThat(state("AA3")).as("still unread").isEqualTo("Idea");
        assertThat(told.stream().filter(line -> line.contains("is not read")))
                .as("told once, not at every poll")
                .hasSize(1);
        drafts.unread.clear();

        run.draftAnalysesAccepted();

        assertThat(state("AA3")).as("moved once it can be read").isEqualTo("Analyzed");
    }

    @Test
    void anAcceptedDraftWhosePlanWasUnreadAtTheFirstPollIsMovedAtTheNext() {
        // Harm: its issues wait for an analysis forever, though nobody can accept it again.
        acceptedDraft("AA3");
        codec.unread = true;
        run.draftAnalysesAccepted();
        assertThat(state("AA3")).as("its plan unread").isEqualTo("Idea");

        codec.unread = false;
        run.draftAnalysesAccepted();
        assertThat(state("AA3")).as("its plan read again").isEqualTo("Analyzed");
    }

    @Test
    void anInstallationOutOfReachAtTheFirstPollHidesNoAcceptedDraft() {
        // Harm: porelod answers late after a restart, and the draft's issues are never moved.
        acceptedDraft("AA3");
        installation =
                org.fuin.porelo.planner.core.porelo.Installation.Fact.unreadable("no answer");
        run.draftAnalysesAccepted();
        installation = org.fuin.porelo.planner.core.porelo.Installation.Fact.ready();

        run.draftAnalysesAccepted();

        assertThat(state("AA3")).isEqualTo("Analyzed");
    }

    @Test
    void aDraftWhoseAnalysisCannotBeReadHoldsUpNoOtherDraft() {
        // Harm: one unreadable analysis keeps the issues of every draft unmoved.
        f.store.current = board("Idea");
        final String first = acceptedDraft("AA2");
        final String second = acceptedDraft("AA3");
        drafts.unread.add(first);

        run.draftAnalysesAccepted();

        assertThat(state("AA3")).as("the other draft's issue").isEqualTo("Analyzed");
        assertThat(state("AA2")).as("the unread one's").isEqualTo("Idea");
        drafts.unread.clear();
        drafts.unread.add(second);

        run.draftAnalysesAccepted();

        assertThat(state("AA2")).as("looked at again").isEqualTo("Analyzed");
        assertThat(told.stream().filter(line -> line.contains("is not read")))
                .as("a draft looked at once is not looked at again")
                .hasSize(1);
    }

    private String acceptedDraft(final String issue) {
        final String analysis =
                Objects.requireNonNull(run.draftAnalysis(drafted(issue).plan()), "the analysis");
        drafts.accepted.add(analysis);
        return analysis;
    }

    private String state(final String issue) {
        return f.store.board().issue(issue).orElseThrow().state();
    }

    @Test
    void refusedMovesOfAnAcceptedDraftAnalysisAreTriedAgainOnThePoll() {
        // Harm: the tracker refuses the moves once at the acceptance, and the issues wait for an
        // analysis forever, though nobody can accept it again.
        f.queue.answer =
                new org.fuin.porelo.planner.store.CommandOutcome.Refused(
                        new org.fuin.porelo.planner.store.Command.Comment("c1", "AA3", "x"),
                        new StoreException.Changed(List.of("AA3")),
                        List.of(),
                        List.of());

        assertThat(run.draftAnalysisAccepted("analysis-1", List.of("AA1", "AA3")))
                .as("refused")
                .isFalse();
        assertThat(f.store.board().issue("AA3").orElseThrow().state()).isEqualTo("Idea");

        run.draftAnalysesAccepted();

        assertThat(f.store.board().issue("AA3").orElseThrow().state())
                .as("moved at the next poll")
                .isEqualTo("Analyzed");
    }

    @Test
    void aDraftWhoseAnalysisCouldNotBeMadeSaysWhyAndThePersonsReadMakesIt() {
        // Harm: the draft waits for the acceptance of an analysis that does not exist, and only a
        // needless change of its issues ever makes one.
        drafts.failure = new DraftAnalyses.NotMade("The story ST1 is not on the board", null);

        final PlanReleases.Draft draft = drafted("AA1");

        assertNotMade(draft, "The story ST1 is not on the board");
        drafts.failure = null;

        final PlanReleases.Draft read = run.releases().read(plans(draft), true, "project");

        assertThat(drafts.made).as("exactly one made").containsExactly("d1:[ST1]");
        assertThat(read.checks())
                .singleElement()
                .satisfies(
                        check -> {
                            assertThat(check.kind())
                                    .isEqualTo(DraftCheck.Kind.ANALYSIS_NOT_ACCEPTED);
                            assertThat(check.names()).isEqualTo("analysis-1");
                        });
        run.releases().read(plans(draft), true, "project");
        assertThat(drafts.made).as("the next read makes no second one").hasSize(1);
    }

    @Test
    void anAgentsReadMakesNoAnalysis() {
        // Harm: an agent that may only read makes an analysis, which it is refused to make.
        drafts.failure = new DraftAnalyses.NotMade("The story ST1 is not on the board", null);
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.failure = null;

        assertNotMade(
                run.releases().read(plans(draft), false, "project"),
                "The story ST1 is not on the board");
        assertThat(drafts.made).as("none made").isEmpty();
        assertThat(drafts.tried).as("tried at the draft's change alone").isEqualTo(1);
    }

    @Test
    void aDraftWhoseFailureIsNoLongerKnownSaysThatItHasNoAnalysis() {
        // Harm: after a restart of the planner the draft waits again for the acceptance of an
        // analysis that does not exist.
        final Plans plans = Objects.requireNonNull(run.plans("d9"), "a plan");
        // Made at the plan alone, which makes no analysis and keeps no reason.
        plans.setDraft(null, new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");

        assertNotMade(run.releases().read(plans, false, "project"), null);
    }

    @Test
    void aReleaseMakesTheMissingAnalysisAndIsRefusedUntilItIsAccepted() {
        // Harm: the release asks for the acceptance of an analysis nobody can find.
        drafts.failure = new DraftAnalyses.NotMade("The story ST1 is not on the board", null);
        final String id = drafted("AA1").plan().id();

        assertThatThrownBy(() -> release(id))
                .as("while none can be made")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("DraftAnalysisNotAccepted");
                            assertThat(refused.getMessage())
                                    .contains("The story ST1 is not on the board");
                            assertThat(refused.parameters()).doesNotContainKey("analysis");
                            assertThat(String.valueOf(refused.parameters().get("checks")))
                                    .contains("ANALYSIS_NOT_MADE");
                        });
        assertThat(drafts.tried).as("tried at the change and at the release").isEqualTo(2);
        drafts.failure = null;

        assertThatThrownBy(() -> release(id))
                .as("once it is made")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("DraftAnalysisNotAccepted");
                            assertThat(refused.parameters())
                                    .containsEntry("analysis", "analysis-1");
                        });
        drafts.accepted.add("analysis-1");
        assertThat(release(id).orders()).as("released once accepted").hasSize(1);
    }

    @Test
    void aReleaseOfAnOlderDraftThanTheOneThatStandsMakesNoAnalysis() {
        // Harm: a release refused because the draft changed leaves an analysis nobody asked for.
        drafts.failure = new DraftAnalyses.NotMade("The story ST1 is not on the board", null);
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.failure = null;

        assertThatThrownBy(
                        () ->
                                run.releases()
                                        .release(
                                                plans(draft),
                                                draft.plan().revision() + 1,
                                                given(draft.plan()),
                                                "project"))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("PlanChanged"));
        assertThat(drafts.made).isEmpty();
    }

    @Test
    void aLastingFailureIsTriedOncePerRead() {
        // Harm: one look at the page asks a failing disk or tracker again and again.
        drafts.failure = new DraftAnalyses.NotMade("The story ST1 is not on the board", null);
        final PlanReleases.Draft draft = drafted("AA1");

        run.releases().read(plans(draft), true, "project");
        run.releases().read(plans(draft), true, "project");

        assertThat(drafts.tried).as("one per call").isEqualTo(3);
    }

    @Test
    void aFailuresOwnTextStaysInTheLog() {
        // Harm: the person reads a path or a class name of the program in place of a reason, or
        // the log no longer tells what failed.
        drafts.failure =
                new IllegalStateException(
                        "outer", new java.io.IOException("/home/x/analyses: no space left"));

        final PlanReleases.Draft draft = drafted("AA1");

        assertNotMade(draft, "The planner failed to make it, and its log says why");
        assertThat(told)
                .singleElement()
                .asString()
                .contains("d1", "outer", "/home/x/analyses: no space left");
    }

    @Test
    void anAnalysisOfOtherStoriesThatStillStandsIsReplacedAtTheNextRead() {
        // Harm: the end of the earlier analysis failed once, and the draft is never analyzed as it
        // stands now, nor released.
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.failure = new IllegalStateException("not ended");
        final PlanReleases.Draft changed =
                run.releases()
                        .set(
                                plans(draft),
                                draft.plan().revision(),
                                new Scope(List.of(new Scope.Entry("AA2", "ST3"))),
                                "project");

        assertThat(changed.checks().getLast().kind())
                .as("none of its stories as they are now")
                .isEqualTo(DraftCheck.Kind.ANALYSIS_NOT_MADE);
        assertThat(run.draftAnalysis(changed.plan()))
                .as("the one of other stories is not the draft's")
                .isNull();
        drafts.failure = null;

        final PlanReleases.Draft read = run.releases().read(plans(draft), true, "project");

        assertThat(drafts.made).containsExactly("d1:[ST1]", "d1:[ST3]");
        assertThat(read.checks().getLast().names()).isEqualTo("analysis-2");
        assertThat(run.draftAnalysis(read.plan())).isEqualTo("analysis-2");
    }

    @Test
    void aDraftOfNoStoryAndOneWhoseRulesAskForNoAnalysisAreNeverTried() {
        // Harm: a draft nobody wants analyzed is held back by an analysis.
        final PlanReleases.Draft alone =
                run.releases().create(new Scope(List.of(new Scope.Entry("AA1", null))), "project");
        assertThat(run.releases().read(plans(alone), true, "project").checks())
                .extracting(DraftCheck.Check::kind)
                .doesNotContain(DraftCheck.Kind.ANALYSIS_NOT_MADE);

        f.store.work = NextStepTest.rules();
        final PlanReleases.Draft unasked = drafted("AA1");
        assertThat(run.releases().read(plans(unasked), true, "project").checks()).isEmpty();

        assertThat(drafts.tried).isZero();
    }

    @Test
    void twoReadsAtOnceMakeOneAnalysis() throws Exception {
        // Harm: two windows open the draft together and it gets two analyses, one accepted and
        // the other asked for.
        drafts.failure = new IllegalStateException("once");
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.failure = null;
        final var second = new java.util.concurrent.atomic.AtomicReference<@Nullable Thread>();
        drafts.whileMaking =
                () -> {
                    drafts.whileMaking = () -> {};
                    final Thread other =
                            Thread.ofPlatform()
                                    .start(
                                            () ->
                                                    run.releases()
                                                            .read(plans(draft), true, "project"));
                    second.set(other);
                    // Until it waits for this make, or has gone past it.
                    while (other.getState() != Thread.State.BLOCKED && other.isAlive()) {
                        Thread.onSpinWait();
                    }
                };

        run.releases().read(plans(draft), true, "project");
        Objects.requireNonNull(second.get(), "the second read").join();

        assertThat(drafts.made).as("one analysis").containsExactly("d1:[ST1]");
    }

    @Test
    void aDraftDeletedWhileItsAnalysisIsMadeKeepsNone() {
        // Harm: an analysis stands that belongs to no draft, and its agents can be started.
        drafts.failure = new IllegalStateException("once");
        final PlanReleases.Draft draft = drafted("AA1");
        drafts.failure = null;
        drafts.whileMaking =
                () -> {
                    drafts.whileMaking = () -> {};
                    // From another thread, as another window's call, so it cannot wait for the
                    // make.
                    final Thread person =
                            Thread.ofPlatform()
                                    .start(
                                            () ->
                                                    run.releases()
                                                            .delete(
                                                                    plans(draft),
                                                                    draft.plan().revision(),
                                                                    "project"));
                    try {
                        assertThat(person.join(java.time.Duration.ofSeconds(10)))
                                .as("the draft deleted while its analysis is made")
                                .isTrue();
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                };

        assertThatThrownBy(() -> run.releases().read(plans(draft), true, "project"))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("NoPlan"));

        assertThat(drafts.made).as("one was made").hasSize(1);
        assertThat(drafts.standing).as("and ended with its draft").isEmpty();
        assertThatThrownBy(() -> run.releases().read(plans(draft), true, "project"))
                .isInstanceOf(WorkRefusal.class);
        assertThat(drafts.made).as("a deleted draft gets none").hasSize(1);
    }

    @Test
    void theRecordIsWrittenWhileAnAnalysisIsMade() {
        // Harm: the analysis takes its own lock first and the record's second; a make that held
        // the record's would wait for it forever, and every save of the project with it.
        final PlanReleases.Draft draft = drafted("AA2");
        drafts.failure = new IllegalStateException("once");
        final PlanReleases.Draft failing = drafted("AA1");
        drafts.failure = null;
        final List<Boolean> written = new ArrayList<>();
        drafts.whileMaking =
                () -> {
                    final Thread other =
                            Thread.ofPlatform()
                                    .start(
                                            () ->
                                                    plans(draft)
                                                            .deleteDraft(
                                                                    draft.plan().revision(),
                                                                    "project"));
                    try {
                        written.add(other.join(java.time.Duration.ofSeconds(10)));
                    } catch (final InterruptedException interrupted) {
                        throw new IllegalStateException(interrupted);
                    }
                };

        run.releases().read(plans(failing), true, "project");

        assertThat(written).as("written within the make").containsExactly(true);
    }

    /** The draft's one open check says that no analysis could be made, and why. */
    private static void assertNotMade(
            final PlanReleases.Draft draft, final @Nullable String reason) {
        assertThat(draft.checks())
                .singleElement()
                .satisfies(
                        check -> {
                            assertThat(check.kind()).isEqualTo(DraftCheck.Kind.ANALYSIS_NOT_MADE);
                            assertThat(check.issue())
                                    .as("the draft's first issue")
                                    .isEqualTo("AA1");
                            assertThat(check.names()).as("why").isEqualTo(reason);
                            assertThat(check.settles()).isEmpty();
                        });
    }

    /** The analysis module as the app runs it for drafts, its analyses made and accepted. */
    private static final class Drafts implements DraftAnalyses {
        /** What each make fails with while set. */
        volatile @Nullable RuntimeException failure;

        /** What happens while an analysis is made, before it stands. */
        volatile Runnable whileMaking = () -> {};

        /** How often an analysis was to be made or replaced. */
        int tried;

        final List<String> made = new ArrayList<>();
        final List<String> ended = new ArrayList<>();
        final Set<String> accepted = new HashSet<>();
        final Set<String> kept = new HashSet<>();

        /** The analyses that cannot be read now. */
        final Set<String> unread = new HashSet<>();

        final Map<String, String> standing = new HashMap<>();
        final Map<String, List<String>> stories = new HashMap<>();

        /** The issues each analysis was made for. */
        final Map<String, List<String>> issues = new HashMap<>();

        @Override
        public @Nullable String made(final Plan draft) {
            final List<String> of = DraftAnalyses.stories(draft.scope());
            final @Nullable String now = standing.get(draft.id());
            if (now != null && covers(now, of)) {
                return now;
            }
            if (of.isEmpty()) {
                standing.remove(draft.id());
                return null;
            }
            tried++;
            final @Nullable RuntimeException failing = failure;
            if (failing != null) {
                throw failing;
            }
            whileMaking.run();
            made.add(draft.id() + ":" + of);
            final String id = "analysis-" + made.size();
            standing.put(draft.id(), id);
            stories.put(id, of);
            issues.put(
                    id,
                    draft.scope().issues().stream()
                            .filter(entry -> entry.story() != null)
                            .map(Scope.Entry::issue)
                            .toList());
            return id;
        }

        @Override
        public @Nullable String of(final String draft) {
            return standing.get(draft);
        }

        @Override
        public boolean accepted(final String analysis) {
            if (unread.contains(analysis)) {
                throw new IllegalStateException("The analysis " + analysis + " is not read");
            }
            return accepted.contains(analysis);
        }

        @Override
        public Set<String> kept(final String analysis) {
            return kept;
        }

        @Override
        public List<String> issues(final String analysis) {
            return issues.getOrDefault(analysis, List.of());
        }

        @Override
        public boolean covers(final String analysis, final List<String> of) {
            final @Nullable List<String> made = stories.get(analysis);
            return made != null && Set.copyOf(made).equals(Set.copyOf(of));
        }

        @Override
        public boolean runs() {
            return true;
        }

        @Override
        public void ended(final String draft) {
            final @Nullable String analysis = standing.remove(draft);
            if (analysis != null) {
                ended.add(analysis);
            }
        }
    }
}
