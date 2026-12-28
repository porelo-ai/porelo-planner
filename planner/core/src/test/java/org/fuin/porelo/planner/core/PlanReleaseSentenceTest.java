package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.FakeOfferedFunctions;
import org.fuin.porelo.planner.core.porelo.ReleaseRepositories;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.StoreException;
import org.fuin.porelo.planner.store.Story;
import org.fuin.porelo.planner.store.Worker;
import org.fuin.porelo.planner.store.Workflow;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A plan is released by one sentence: it runs with the end and the tokens the person gave, its
 * tasks start unattended where their rule offers it, an issue a person works holds back no other,
 * and its draft names what the release has to name.
 */
class PlanReleaseSentenceTest {

    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");

    private final WorkRunSupport.Fixture f = new WorkRunSupport.Fixture();

    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

    private final List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();

    private final FakePlanCodec codec = new FakePlanCodec();

    /** The plan bounds the work rules give, which the test changes after a release. */
    private PlanRules rules = PlanRules.DEFAULT;

    /** The Porelo installation, which a test takes out of reach. */
    private org.fuin.porelo.planner.core.porelo.Installation.Fact installation =
            org.fuin.porelo.planner.core.porelo.Installation.Fact.ready();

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
                            () -> rules,
                            new Supplier<>() {

                                @Override
                                public String get() {
                                    return "plan-" + ++drawn;
                                }
                            },
                            told::add,
                            () -> installation,
                            "host-1"));

    /** An issue of the repository alpha in Backlog with an estimate. */
    private static Issue issue(final String id, final Worker worker) {
        final Issue plain =
                new Issue(
                        id,
                        "alpha",
                        "Title " + id,
                        "Backlog",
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
                worker,
                Risk.ORDINARY,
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

    /**
     * The stories given, each of its issues, on the fixture's workflow with its measured states
     * named, so a draft of them has no open check and the release orders toward Building.
     */
    private void board(final Map<String, List<Issue>> stories) {
        final Board source = f.store.current;
        final List<Story> held = new ArrayList<>();
        final List<Issue> issues = new ArrayList<>();
        stories.forEach(
                (story, its) -> {
                    held.add(
                            new Story(
                                    story,
                                    "Story " + story,
                                    "Backlog",
                                    "High",
                                    null,
                                    its.stream().map(Issue::id).toList(),
                                    "",
                                    null));
                    issues.addAll(its);
                });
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
                        held,
                        issues,
                        source.repositories());
    }

    /** The fixture's building rule with the modes given. */
    private void buildingModes(final List<String> modes) {
        modes("Building", modes, null);
    }

    /**
     * Gives the rule of {@code state} its modes and, where given, a role of its own with those
     * rights.
     */
    private void modes(
            final String state,
            final List<String> modes,
            final @org.jspecify.annotations.Nullable List<Role.Right> rights) {
        final WorkRule rule = f.store.work.rules().get(state);
        final Role role = rule.role();
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        state,
                        new WorkRule(
                                rule.from(),
                                rule.done(),
                                rule.then(),
                                rule.blocked(),
                                rule.per(),
                                modes,
                                rule.order(),
                                rule.models(),
                                rights == null
                                        ? role
                                        : new Role(
                                                // A role of its own, as the other rules keep
                                                // theirs.
                                                "lead",
                                                role.end(),
                                                role.workspace(),
                                                role.readLanded(),
                                                role.projectServices(),
                                                rights)));
    }

    /** Lets every rule of the work run unattended in a plan, as a plan that asks nobody needs. */
    private void allUnattended() {
        for (final String state : List.of("Building", "Reading", "Reworking")) {
            modes(state, List.of("AGENT", "UNATTENDED"), null);
        }
    }

    private PlanReleases.Draft draft(final Map<String, List<Issue>> stories) {
        board(stories);
        final List<Scope.Entry> entries = new ArrayList<>();
        stories.forEach(
                (story, its) ->
                        its.forEach(each -> entries.add(new Scope.Entry(each.id(), story))));
        final PlanReleases.Draft draft = run.releases().create(new Scope(entries), "project");
        assertThat(draft.checks()).as("a draft that may be released").isEmpty();
        return draft;
    }

    private PlanReleases.Released release(
            final PlanReleases.Draft draft, final PlanDrafts.Given given) {
        return run.releases()
                .release(
                        Objects.requireNonNull(run.plans(draft.plan().id()), "the draft"),
                        draft.plan().revision(),
                        given,
                        "project");
    }

    private Map<String, List<Issue>> oneStory() {
        return Map.of("ST1", List.of(issue("AA1", Worker.AGENT)));
    }

    @Test
    void aPlanRunsWithTheEndAndTokensOfItsReleaseAlsoAfterTheWorkRulesChanged() {
        // Harm: the person reads one end and one bound on tokens and the plan runs with others.
        final PlanReleases.Draft draft = draft(oneStory());
        final Instant end = NOW.plus(Duration.ofHours(30));

        final Plan plan = release(draft, new PlanDrafts.Given(end, 50_000_000L)).plan();

        assertThat(plan.bounds().end()).as("the end of the sentence").isEqualTo(end);
        assertThat(plan.bounds().tokens()).as("the tokens of the sentence").isEqualTo(50_000_000L);
        rules = new PlanRules(2, 7_000_000L);
        final Plan later = Objects.requireNonNull(run.plans(plan.id()).plan(), "the plan");
        assertThat(later.bounds().end()).as("the end after the rules changed").isEqualTo(end);
        assertThat(later.bounds().tokens())
                .as("the tokens after the rules changed")
                .isEqualTo(50_000_000L);
    }

    @Test
    void aPlanEndsAtAnEndEarlierThanTheWorkRulesHours() {
        final PlanReleases.Draft draft = draft(oneStory());
        final Instant end = NOW.plus(Duration.ofHours(1));

        final Plan plan = release(draft, new PlanDrafts.Given(end, 1_000_000L)).plan();

        assertThat(plan.bounds().end()).as("earlier than the rules' 12 hours").isEqualTo(end);
    }

    @Test
    void tokensOutsideTheirRangeAndAnEndNotLaterThanNowOrTooLateAreRefusedMarkingNothing() {
        // Harm: 600 typed for 600 million stops the plan at its first task, unseen, and a wrong
        // year lets the plan run for ever.
        final Instant end = NOW.plus(Duration.ofHours(30));
        for (final PlanDrafts.Given wrong :
                List.of(
                        new PlanDrafts.Given(end, 999_999L),
                        new PlanDrafts.Given(end, 100_000_000_001L),
                        new PlanDrafts.Given(NOW, 50_000_000L),
                        new PlanDrafts.Given(
                                NOW.plus(Duration.ofHours(168)).plusSeconds(1), 50_000_000L))) {
            final PlanReleases.Draft draft = draft(oneStory());
            assertThatThrownBy(() -> release(draft, wrong))
                    .as("%s refused", wrong)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refused ->
                                    assertThat(refused.name())
                                            .as("as invalid")
                                            .isEqualTo("InvalidSettings"));
            assertThat(f.store.current.issue("AA1").orElseThrow().plan())
                    .as("no issue marked for %s", wrong)
                    .isNull();
            assertThat(Objects.requireNonNull(run.plans(draft.plan().id()).plan(), "draft").state())
                    .as("still a draft")
                    .isEqualTo(PlanState.DRAFT);
        }
    }

    @Test
    void theLatestEndIsTaken() {
        // Harm: the work rules' 168 hours, proposed by the draft, are refused at its release.
        final Instant end = NOW.plus(Duration.ofHours(168));
        final Plan plan = release(draft(oneStory()), new PlanDrafts.Given(end, 50_000_000L)).plan();
        assertThat(plan.bounds().end()).as("168 hours after now").isEqualTo(end);
    }

    @ParameterizedTest
    @ValueSource(longs = {1_000_000L, 100_000_000_000L})
    void theFewestAndTheMostTokensAreTaken(final long tokens) {
        // Each on a project of its own: a second release over the one story is held by the first.
        final Instant end = NOW.plus(Duration.ofHours(30));
        final Plan plan = release(draft(oneStory()), new PlanDrafts.Given(end, tokens)).plan();
        assertThat(plan.bounds().tokens()).as("%s taken", tokens).isEqualTo(tokens);
    }

    @Test
    void aPlansFirstTaskTakesTheUnattendedModeWhereItsRuleOffersItSecond() {
        // Harm: the plan waits for a press nobody makes, as its tasks run with the person.
        buildingModes(List.of("AGENT", "UNATTENDED"));

        final PlanReleases.Released released =
                release(
                        draft(oneStory()),
                        new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L));

        final List<Offered> tasks =
                Objects.requireNonNull(released.orders().getFirst().order(), "ordered").tasks();
        assertThat(tasks).as("the first task offered").isNotEmpty();
        assertThat(tasks)
                .as("each in the unattended mode")
                .allSatisfy(task -> assertThat(task.task().mode()).isEqualTo("UNATTENDED"));
    }

    @Test
    void aPlansTaskWhoseRoleStartsOtherTasksRunsWithThePersonThoughItsRuleOffersUnattended() {
        // Harm: a task that may start or stop other tasks runs with nobody watching it.
        modes("Building", List.of("AGENT", "UNATTENDED"), List.of(Role.Right.START));

        final PlanReleases.Released released =
                release(
                        draft(oneStory()),
                        new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L));

        final List<Offered> tasks =
                Objects.requireNonNull(released.orders().getFirst().order(), "ordered").tasks();
        assertThat(tasks).as("the first task offered").isNotEmpty();
        assertThat(tasks)
                .as("each with the person")
                .allSatisfy(task -> assertThat(task.task().mode()).isEqualTo("AGENT"));
    }

    @Test
    void aDraftWhoseTasksRunWithThePersonProposesNoTaskThePlannerDoesNotStart() {
        // Harm: the sentence asks for keys the plan never draws, as the person starts those tasks.
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.AGENT)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));

        final PlanReleases.DraftRelease release = draft(two).release();

        assertThat(release.firstTasks()).as("no first task the planner starts").isZero();
        assertThat(release.heldBack()).as("none held back").isZero();
        assertThat(release.laterTasks()).as("no reading or rework the planner starts").isZero();
    }

    @Test
    void readingsTheirRuleLetsRunUnattendedCountWhileReworksOfARunWithThePersonDoNot() {
        // Harm: the sentence counts reworks the person presses, so the plan holds keys it never
        // uses.
        modes("Reading", List.of("AGENT", "UNATTENDED"), null);
        modes("Reworking", List.of("AGENT", "UNATTENDED"), null);
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.AGENT)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));

        final PlanReleases.DraftRelease release = draft(two).release();

        assertThat(release.firstTasks()).as("the first tasks run with the person").isZero();
        assertThat(release.laterTasks())
                .as("a reading and two rounds of a reading for each issue, no rework")
                .isEqualTo(6);
    }

    @Test
    void aRunningPlansReadingsAndReworksNotYetOfferedStillWantTheirKeys() {
        // Harm: assistants that end one after another draw the keys of the night's readings, and
        // the plan stands still until the person releases more.
        for (final String state : List.of("Building", "Reading", "Reworking")) {
            modes(state, List.of("AGENT", "UNATTENDED"), null);
        }
        final PlanReleases.Released released =
                release(
                        draft(oneStory()),
                        new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L));
        final Run ordered =
                run.snapshot().runs().values().stream()
                        .filter(each -> released.plan().id().equals(each.plan()))
                        .findFirst()
                        .orElseThrow();
        final int rounds =
                Objects.requireNonNull(ordered.issues().get("AA1"), "progress")
                        .rounds()
                        .roundsMost();
        assertThat(rounds).as("the readings allowed").isPositive();
        final Work now = run.rules().current();

        assertThat(keys(PlanReleases.later(ordered, f.store.current, now)))
                .as("a reading and a rework for each round")
                .isEqualTo(2 * rounds);
        modes("Reworking", List.of("AGENT"), null);
        assertThat(keys(PlanReleases.later(ordered, f.store.current, run.rules().current())))
                .as("a rework the person presses draws none")
                .isEqualTo(rounds);
        modes("Reading", List.of("AGENT"), null);
        assertThat(keys(PlanReleases.later(ordered, f.store.current, run.rules().current())))
                .as("nor does such a reading")
                .isZero();
    }

    private static int keys(final ReleaseRepositories wanted) {
        return wanted.wanted().values().stream().mapToInt(Integer::intValue).sum();
    }

    @Test
    void aReadingAndAReworkOfAPlanTakeTheUnattendedModeAndOneOfNoPlanTheFirst() {
        final WorkRule rule =
                new WorkRule(
                        List.of("Building"),
                        "Review",
                        null,
                        "Reworking",
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT", "UNATTENDED"),
                        "Read {story}",
                        Map.of("codex", "model"),
                        Roles.forRule("Reworking", null));
        final Choice choice =
                Choice.of(
                        "Reading",
                        rule,
                        f.store.current,
                        List.of(f.store.current.issues().getFirst()));

        assertThat(NextStep.Settings.of(rule, choice, null, true).mode())
                .as("in a plan")
                .isEqualTo("UNATTENDED");
        assertThat(NextStep.Settings.of(rule, choice, null, false).mode())
                .as("in no plan")
                .isEqualTo("AGENT");
    }

    @Test
    void aStoryOfFiveIssuesOneWorkedByAPersonOrdersTheOtherFour() {
        // Harm: one issue a person works holds back the whole story's work.
        final Map<String, List<Issue>> five =
                Map.of(
                        "ST1",
                        List.of(
                                issue("AA1", Worker.AGENT),
                                issue("AA2", Worker.AGENT),
                                issue("AA3", Worker.MANUAL),
                                issue("AA4", Worker.AGENT),
                                issue("AA5", Worker.AGENT)));

        final PlanReleases.Draft draft = draft(five);
        assertThat(draft.release().byPerson()).as("named, not counted").containsExactly("AA3");
        final PlanReleases.Released released =
                release(draft, new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L));

        final PlanReleases.Ordered ordered = released.orders().getFirst();
        assertThat(ordered.refused()).as("not refused").isNull();
        assertThat(ordered.issues()).as("the four").containsExactly("AA1", "AA2", "AA4", "AA5");
        assertThat(released.plan().scope().ids())
                .as("the person's issue stays in the plan")
                .contains("AA3");
    }

    @Test
    void aStoryAPersonWorksWhollyIsRefusedAndTheOthersRun() {
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.MANUAL)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));

        final PlanReleases.Released released =
                release(
                        draft(two),
                        new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L));

        assertThat(released.orders())
                .as("the person's story refused, the other ordered")
                .extracting(o -> o.refused() == null)
                .containsExactly(false, true);
    }

    @Test
    void theNumberProposedCountsFirstTasksAndTheReadingsTheRoundsAllow() {
        // Harm: the sentence names fewer tasks than the plan starts, and it stops halfway.
        allUnattended();
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.AGENT)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));

        final PlanReleases.DraftRelease release = draft(two).release();

        assertThat(release.firstTasks()).as("one first task each").isEqualTo(2);
        assertThat(release.heldBack()).as("none held back").isZero();
        assertThat(release.firstTasks() + release.heldBack() + release.laterTasks())
                .as("two first tasks with one issue each, two rounds")
                .isEqualTo(12);
        assertThat(release.repositories().wanted())
                .as("the repository its first tasks start in")
                .containsEntry("alpha", 2);
        assertThat(release.byPerson()).as("nobody's").isEmpty();
    }

    @Test
    void sevenFirstTasksProposeFortyTwo() {
        allUnattended();
        final Map<String, List<Issue>> seven = new java.util.LinkedHashMap<>();
        for (int each = 1; each <= 7; each++) {
            seven.put("ST" + each, List.of(issue("AB" + each, Worker.AGENT)));
        }

        final PlanReleases.DraftRelease release = draft(seven).release();

        assertThat(release.firstTasks() + release.heldBack() + release.laterTasks())
                .as("seven first tasks")
                .isEqualTo(42);
    }

    /** Sets the draft's scope as it stands and the modes given, as the person's put does. */
    private PlanReleases.Draft choose(
            final PlanReleases.Draft draft, final Map<String, String> modes) {
        return run.releases()
                .set(
                        Objects.requireNonNull(run.plans(draft.plan().id()), "the draft"),
                        draft.plan().revision(),
                        draft.plan().scope(),
                        modes,
                        "project");
    }

    private static final PlanDrafts.Given GIVEN =
            new PlanDrafts.Given(NOW.plus(Duration.ofHours(30)), 50_000_000L);

    @Test
    void aStoryIsOrderedInTheModeChosenAndItsSentenceCountsAsThatModeStarts() {
        // Harm: the person chose to work a story with the agents, and the release starts it
        // unattended, or proposes keys for tasks the person starts by a press.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.AGENT)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));

        final PlanReleases.Draft chosen = choose(draft(two), Map.of("ST1", "AGENT"));

        assertThat(chosen.release().modes())
                .as("each story's modes, the choice and the default shown as chosen")
                .containsExactly(
                        new PlanReleases.RunModes(
                                "ST1", List.of("AGENT", "UNATTENDED"), "AGENT", true),
                        new PlanReleases.RunModes(
                                "ST2", List.of("AGENT", "UNATTENDED"), "UNATTENDED", false));
        assertThat(chosen.release().firstTasks())
                .as("the unattended story's first task alone is drawn")
                .isEqualTo(1);
        final PlanReleases.Released released = release(chosen, GIVEN);
        assertThat(released.orders())
                .as("each story in its mode")
                .extracting(
                        o ->
                                Objects.requireNonNull(o.order(), "ordered")
                                        .tasks()
                                        .getFirst()
                                        .task()
                                        .mode())
                .containsExactly("AGENT", "UNATTENDED");
    }

    @Test
    void aModeItsRuleDoesNotOfferOrOfAStoryTheDraftDoesNotHoldIsRefusedWritingNothing() {
        // Harm: a mode no rule allows is kept and the release refuses the story only then.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final PlanReleases.Draft draft = draft(oneStory());

        for (final Map<String, String> modes :
                List.of(Map.of("ST1", "SHELL"), Map.of("ST9", "AGENT"))) {
            assertThatThrownBy(() -> choose(draft, modes))
                    .as("%s", modes)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refused -> assertThat(refused.name()).isEqualTo("InvalidSettings"));
        }
        assertThat(
                        run.releases()
                                .read(
                                        Objects.requireNonNull(
                                                run.plans(draft.plan().id()), "the draft"),
                                        true,
                                        "project")
                                .plan()
                                .revision())
                .as("nothing written")
                .isEqualTo(draft.plan().revision());
    }

    @Test
    void aChangeOfTheModesAloneIsARevisionAndAStaleOneIsRefused() {
        // Harm: two windows choose a story's mode and the later overwrites what it never saw.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final PlanReleases.Draft draft = draft(oneStory());

        final PlanReleases.Draft chosen = choose(draft, Map.of("ST1", "AGENT"));

        assertThat(chosen.plan().revision())
                .as("a new revision")
                .isGreaterThan(draft.plan().revision());
        assertThatThrownBy(() -> choose(draft, Map.of("ST1", "UNATTENDED")))
                .as("the revision seen before")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("PlanChanged"));
    }

    @Test
    void aPutWithoutModesClearsTheChoiceAndAStoryTakenOutAndInAgainHasNone() {
        // Harm: a story left out and taken in again starts in a mode chosen for it before.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final PlanReleases.Draft draft = draft(oneStory());
        final PlanReleases.Draft chosen = choose(draft, Map.of("ST1", "AGENT"));

        final PlanReleases.Draft cleared = choose(chosen, Map.of());
        assertThat(cleared.release().modes().getFirst().chosen())
                .as("no choice: the default")
                .isEqualTo("UNATTENDED");

        final PlanReleases.Draft again = choose(cleared, Map.of("ST1", "AGENT"));
        final org.fuin.porelo.planner.core.Plans plans =
                Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
        final PlanReleases.Draft out =
                run.releases()
                        .set(plans, again.plan().revision(), Scope.EMPTY, Map.of(), "project");
        assertThat(out.plan().modes()).as("taken out, no choice is kept").isEmpty();
        final PlanReleases.Draft in =
                run.releases().set(plans, out.plan().revision(), draft.plan().scope(), "project");
        assertThat(in.release().modes().getFirst().chosen())
                .as("taken in again: no choice")
                .isEqualTo("UNATTENDED");
    }

    @Test
    void aStoryNotChosenFollowsTheRulesDefaultAfterTheyChange() {
        // Harm: a default the person never chose is kept as a choice, so a later change of the
        // rules no longer applies to it and its order is refused.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final Map<String, List<Issue>> two = new java.util.LinkedHashMap<>();
        two.put("ST1", List.of(issue("AA1", Worker.AGENT)));
        two.put("ST2", List.of(issue("BB1", Worker.AGENT)));
        final PlanReleases.Draft chosen = choose(draft(two), Map.of("ST1", "AGENT"));
        buildingModes(List.of("AGENT", "SHELL"));

        final PlanReleases.Draft read =
                run.releases()
                        .read(
                                Objects.requireNonNull(run.plans(chosen.plan().id()), "the draft"),
                                true,
                                "project");

        assertThat(read.release().modes())
                .as("the choice kept, the other story on the rules' default now")
                .containsExactly(
                        new PlanReleases.RunModes("ST1", List.of("AGENT", "SHELL"), "AGENT", true),
                        new PlanReleases.RunModes(
                                "ST2", List.of("AGENT", "SHELL"), "AGENT", false));
    }

    @Test
    void aPutOnAnOlderRevisionIsRefusedAsChangedBeforeItsModesAreJudged() {
        // Harm: a window whose read is older than a change of the rules is told its mode is
        // refused, and puts it again forever, never told that it must read the draft anew.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final PlanReleases.Draft draft = draft(oneStory());
        choose(draft, Map.of("ST1", "UNATTENDED"));
        buildingModes(List.of("UNATTENDED"));

        assertThatThrownBy(() -> choose(draft, Map.of("ST1", "AGENT")))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("PlanChanged"));
    }

    @Test
    void aChoiceTheRulesNoLongerOfferIsShownAndRefusesTheReleaseWritingNothing() {
        // Harm: a story chosen to be worked with the person starts unattended after the rules
        // changed, unseen.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final PlanReleases.Draft chosen = choose(draft(oneStory()), Map.of("ST1", "AGENT"));
        buildingModes(List.of("UNATTENDED"));

        final PlanReleases.Draft read =
                run.releases()
                        .read(
                                Objects.requireNonNull(run.plans(chosen.plan().id()), "the draft"),
                                true,
                                "project");
        assertThat(read.release().modes())
                .as("the choice still named beside what the rule offers now")
                .containsExactly(
                        new PlanReleases.RunModes("ST1", List.of("UNATTENDED"), "AGENT", true));
        assertThatThrownBy(() -> release(read, GIVEN))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("InvalidSettings");
                            assertThat(refused.getMessage()).contains("AGENT", "ST1");
                        });
        final PlanReleases.Draft after =
                run.releases()
                        .read(
                                Objects.requireNonNull(run.plans(read.plan().id()), "the draft"),
                                true,
                                "project");
        assertThat(after.plan().revision()).as("still the draft").isEqualTo(read.plan().revision());
        assertThat(f.store.board().issue("AA1").orElseThrow().plan())
                .as("no mark written")
                .isNull();
    }

    private String mark() {
        return String.valueOf(f.store.board().issue("AA1").orElseThrow().plan());
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "TaskControl",
                "TaskReports",
                "TaskHistory",
                "TaskCertificates",
                "Projects",
                "Gate",
                "Machine",
                "Messaging"
            })
    void aReleaseOnAMachineThatLacksAFunctionIsRefusedNamingItAndMarksNothing(
            final String function) {
        // Harm: a plan is released where none of its tasks can start: its issues carry its mark,
        // and the person finds out from the first refused start.
        final PlanReleases.Draft draft = draft(oneStory());
        final FakeOfferedFunctions functions = new FakeOfferedFunctions();
        run.functions(functions);
        functions.lacks(function);
        final int saves = f.store.saves;

        assertThatThrownBy(() -> release(draft, GIVEN))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> {
                            assertThat(refused.name()).isEqualTo("FunctionsNotOffered");
                            assertThat(refused.parameters())
                                    .isEqualTo(
                                            Map.of(
                                                    "project",
                                                    "project",
                                                    "functions",
                                                    List.of(function)));
                        });

        assertThat(f.store.saves).as("nothing is written").isEqualTo(saves);
        assertThat(mark()).as("no plan mark").isEqualTo("null");
        assertThat(run.releases().ordersLack()).as("and nothing is left to order").isEmpty();
    }

    @Test
    void aReleaseWithOpenChecksOnAMachineThatLacksAFunctionNamesTheFunction() {
        // Harm: the person settles every check of a draft this machine can never run.
        final PlanReleases.Draft draft = draft(oneStory());
        final FakeOfferedFunctions functions = new FakeOfferedFunctions();
        run.functions(functions);
        functions.lacks("Gate", "Messaging");
        // An issue without an estimate opens a check.
        board(
                Map.of(
                        "ST1",
                        List.of(
                                new Issue(
                                        "AA1",
                                        "alpha",
                                        "Title AA1",
                                        "Backlog",
                                        null,
                                        List.of(),
                                        null,
                                        null,
                                        "**What must be true.** Preserve work."))));

        assertThatThrownBy(() -> release(draft, GIVEN))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters())
                                        .isEqualTo(
                                                Map.of(
                                                        "project",
                                                        "project",
                                                        "functions",
                                                        List.of("Gate", "Messaging"))));

        functions.lacks();
        assertThatThrownBy(() -> release(draft, GIVEN))
                .as("the check was open all the while")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused -> assertThat(refused.name()).isEqualTo("DraftNotReady"));
    }

    @Test
    void ordersAStopCutOffWaitForAMissingFunctionAndAreMadeOnceItIsOffered() {
        // Harm: a released plan whose orders a stop cut off orders into a machine that cannot
        // carry them, never orders them after the function came back, or orders one twice.
        final PlanReleases.Draft draft = draft(oneStory());
        final Plans plans = Objects.requireNonNull(run.plans(draft.plan().id()), "the draft");
        plans.release(draft.plan().revision(), GIVEN, f.store.board(), "project", () -> Map.of());
        final FakeOfferedFunctions functions = new FakeOfferedFunctions();
        run.functions(functions);
        functions.lacks("Gate");

        assertThat(run.releases().resume("project")).as("nothing is ordered").isEmpty();
        assertThat(run.releases().ordersLack()).as("the plan can say why").containsExactly("Gate");
        assertThat(run.releases().resumeLeft("project")).as("nor at a later look").isEmpty();
        functions.silent();
        assertThat(run.releases().resumeLeft("project")).as("nor on no answer").isEmpty();
        assertThat(run.work("ST1")).as("no run is made").isNull();

        functions.lacks();
        assertThat(run.releases().resumeLeft("project"))
                .as("once offered the story is ordered")
                .singleElement()
                .satisfies(made -> assertThat(made.refused()).isNull());
        assertThat(run.releases().ordersLack()).as("nothing waits any more").isEmpty();

        final int asks = functions.asks();
        assertThat(run.releases().resumeLeft("project")).as("never twice").isEmpty();
        assertThat(functions.asks()).as("and Porelo is not asked again").isEqualTo(asks);
    }

    /** A released plan of one story whose order a stop cut off. */
    private FakeOfferedFunctions cutOff(final Map<String, String> modes) {
        final PlanReleases.Draft draft = draft(oneStory());
        final PlanReleases.Draft chosen = modes.isEmpty() ? draft : choose(draft, modes);
        final Plans plans = Objects.requireNonNull(run.plans(chosen.plan().id()), "the draft");
        plans.release(chosen.plan().revision(), GIVEN, f.store.board(), "project", () -> Map.of());
        final FakeOfferedFunctions functions = new FakeOfferedFunctions();
        run.functions(functions);
        return functions;
    }

    @Test
    void anOrderLeftThatFailsOnceTheFunctionsAreBackIsMadeAtALaterLook() {
        // Harm: the tracker is out of reach for the one look at which the function came back, and
        // the plan's story is never ordered until the planner starts again.
        final FakeOfferedFunctions functions = cutOff(Map.of());
        functions.lacks("Gate");
        run.releases().resume("project");
        functions.lacks();
        final int[] reads = {0};
        f.store.looks =
                () -> {
                    // The look and its orders read the board first; the order itself fails.
                    if (++reads[0] > 2) {
                        throw new StoreException.VaultLocked("alpha");
                    }
                };

        assertThat(run.releases().resumeLeft("project"))
                .as("the order fails for now")
                .singleElement()
                .satisfies(made -> assertThat(made.refused()).isNotNull());
        assertThat(run.releases().ordersLack())
                .as("no function is missing any more, so none is named")
                .isEmpty();
        reads[0] = 0;
        assertThat(run.releases().resumeLeft("project"))
                .as("the same failure is told once")
                .isEmpty();

        f.store.looks = () -> {};
        assertThat(run.releases().resumeLeft("project"))
                .as("the order is made")
                .singleElement()
                .satisfies(made -> assertThat(made.refused()).isNull());
        assertThat(run.releases().resumeLeft("project")).as("and never twice").isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void anInstallationOutOfReachLosesNoOrderThatWaits(final boolean atTheOpen) {
        // Harm: no plan is answered while the installation cannot be read, so the plan is taken
        // for one that waits for nothing and its story is never ordered.
        final FakeOfferedFunctions functions = cutOff(Map.of());
        functions.lacks("Gate");
        if (!atTheOpen) {
            run.releases().resume("project");
        }
        installation =
                org.fuin.porelo.planner.core.porelo.Installation.Fact.unreadable("no answer");
        functions.lacks();
        assertThat(
                        atTheOpen
                                ? run.releases().resume("project")
                                : run.releases().resumeLeft("project"))
                .as("nothing is ordered")
                .isEmpty();
        assertThat(run.releases().ordersLack()).as("and no function named").isEmpty();

        installation = org.fuin.porelo.planner.core.porelo.Installation.Fact.ready();
        assertThat(run.releases().resumeLeft("project")).as("ordered later").hasSize(1);
    }

    @Test
    void aBoardOutOfReachAtTheOpenLosesNoOrderThatWaits() {
        // Harm: the tracker does not answer once while the project opens, and the plan's story is
        // never ordered until the planner starts again.
        final FakeOfferedFunctions functions = cutOff(Map.of());
        functions.lacks("Gate");
        f.store.unreadable = new StoreException.VaultLocked("alpha");

        assertThat(run.releases().resume("project")).as("nothing is ordered").isEmpty();
        assertThat(run.releases().ordersLack()).as("the plan says why").containsExactly("Gate");

        f.store.unreadable = null;
        functions.lacks();
        assertThat(run.releases().resumeLeft("project")).as("ordered later").hasSize(1);
    }

    @Test
    void anOrderLeftThatIsRefusedForGoodIsNotMadeAgain() {
        // Harm: each look orders a story whose mode the rules no longer offer, for ever.
        buildingModes(List.of("AGENT", "UNATTENDED"));
        final FakeOfferedFunctions functions = cutOff(Map.of("ST1", "AGENT"));
        functions.lacks("Gate");
        run.releases().resume("project");
        buildingModes(List.of("UNATTENDED"));
        functions.lacks();

        assertThat(run.releases().resumeLeft("project"))
                .singleElement()
                .satisfies(made -> assertThat(made.refused()).isNotNull());

        final int asks = functions.asks();
        assertThat(run.releases().resumeLeft("project")).as("not again").isEmpty();
        assertThat(functions.asks()).as("nor is Porelo asked").isEqualTo(asks);
    }

    @Test
    void aReleaseWhoseTasksAreGivenFilesNeedsTheTaskFiles() {
        // Harm: a plan of checks is released where Porelo hands no task its files, so each of its
        // starts is refused.
        final PlanReleases.Draft draft = draft(oneStory());
        final WorkRule rule = f.store.work.rules().get("Building");
        final FakeOfferedFunctions functions = new FakeOfferedFunctions();
        run.functions(functions);
        functions.lacks("TaskFiles");
        f.store.work =
                NextStepTest.withRule(
                        f.store.work,
                        "Building",
                        new WorkRule(
                                rule.from(),
                                rule.done(),
                                null,
                                null,
                                rule.per(),
                                rule.modes(),
                                rule.order(),
                                rule.models(),
                                rule.risks(),
                                WorkRule.Result.READINESS,
                                Roles.forRule(null, WorkRule.Result.READINESS)));

        assertThatThrownBy(() -> release(draft, GIVEN))
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refused ->
                                assertThat(refused.parameters())
                                        .containsEntry("functions", List.of("TaskFiles")));
    }
}
