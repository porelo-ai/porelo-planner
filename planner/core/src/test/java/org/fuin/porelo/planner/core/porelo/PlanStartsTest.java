package org.fuin.porelo.planner.core.porelo;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.assertj.core.groups.Tuple;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanHeld;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanUsage;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.Report;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

/**
 * The offers of a running plan are handed to Start through the plan's own scheduler: a group starts
 * only while the plan places it to start now, and the plan says why it starts nothing.
 */
class PlanStartsTest {

    private static final Instant T0 = Instant.parse("2026-01-01T09:00:00Z");

    private static final Role AUTHOR =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY));

    private final FakePoreloStarts starts = new FakePoreloStarts();
    private final FakeStartsHolds holds = new FakeStartsHolds();
    private final FakeOfferedFunctions functions = new FakeOfferedFunctions();

    /** Where an offer starts, which a test changes. */
    private java.util.function.Function<OfferStarts.Candidate, StartPlaces.At> places =
            StartPlaces.At.Here::new;

    private final List<Report> refused = new ArrayList<>();

    /** The codes of the reasons written to the plan after each pass, in order. */
    private final List<List<PlanHeld.Code>> written = new ArrayList<>();

    /** The lines about writes that failed. */
    private final List<String> told = new ArrayList<>();

    /** Whether the write of the reasons fails, and whether one ran while a pass held its lock. */
    private boolean writeFails;

    private boolean writtenInsidePass;

    /** What the clock tells, set by the test. */
    private java.time.Instant now = T0;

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
                public java.time.Instant instant() {
                    return now;
                }
            };

    /** Each issue of the plan as the scheduler sees it, by its id, set by the test. */
    private final Map<String, PlanSchedule.Item> items = new LinkedHashMap<>();

    private List<String> order = new ArrayList<>(List.of("S1", "S2"));

    /**
     * The plan of each story that is not the first plan's, as each Start makes a plan of its own.
     */
    private final Map<String, String> planOfStory = new LinkedHashMap<>();

    /** The steps each issue takes beside its build, none unless the test sets them. */
    private org.fuin.porelo.planner.core.plan.Steps steps =
            org.fuin.porelo.planner.core.plan.Steps.NONE;

    /** The agent of each repository, empty where each repository is a lane of its own. */
    private Map<String, String> owners = Map.of();

    private boolean running = true;

    /** The blockers the assistant added, by the issue's id, set by the test. */
    private Map<String, List<String>> planBlockers = Map.of();

    /** What each plan's tasks used, by the plan's id, set by the test; a plan not named nothing. */
    private final Map<String, PlanUsage> usages = new LinkedHashMap<>();

    /** The codes of the reasons last written to each plan, by its id. */
    private final Map<String, List<PlanHeld.Code>> standingOf = new LinkedHashMap<>();

    /** The plans that cannot be read now, set by the test. */
    private final Set<String> unread = new LinkedHashSet<>();

    private final FakeTaskLookup lookup = new FakeTaskLookup();
    private final FakeKeyStocks stocks = new FakeKeyStocks();

    private PlanStarts.Conditions conditions = PlanStarts.Conditions.FREE;

    /** Run in each pass right before the placements are read. */
    private Runnable beforePlacements = () -> {};

    /** The plans whose deputy does not live, set by the test. */
    private final Map<String, PlanHeld> noDeputy = new LinkedHashMap<>();

    /** Whether the work rules name a deputy role, set by the test. */
    private boolean deputies;

    /** The offers whose task the record names though their issue stands as before. */
    private final Set<String> recorded = new LinkedHashSet<>();

    private final PlanStarts planStarts =
            new PlanStarts(
                    new PlanGroups(
                            () -> new PlanGroups.Standing(readable(), unread),
                            run -> run.substring(1),
                            run -> planOf(run.substring(1))),
                    () -> {
                        beforePlacements.run();
                        return conditions;
                    },
                    running -> running.stream().map(this::usage).filter(Objects::nonNull).toList(),
                    standing -> {
                        writtenInsidePass |= Thread.holdsLock(this.rule());
                        if (writeFails) {
                            throw new IllegalStateException("echo marker");
                        }
                        written.add(codes(standing.apply("plan-1")));
                        for (final Plan plan : plans()) {
                            standingOf.put(plan.id(), codes(standing.apply(plan.id())));
                        }
                    },
                    new PlanStarts.Deputies() {
                        @Override
                        public Map<String, PlanHeld> missing(
                                final java.util.Collection<String> plans) {
                            final Map<String, PlanHeld> missing = new LinkedHashMap<>(noDeputy);
                            missing.keySet().retainAll(plans);
                            return missing;
                        }

                        @Override
                        public boolean wanted() {
                            return deputies;
                        }
                    },
                    clock);

    private final OfferStarts rule =
            new OfferStarts(
                    starts,
                    lookup,
                    refused::add,
                    "box",
                    new StockEnds(stocks),
                    holds,
                    new OfferStarts.KeyAsk(
                            Duration.ofMinutes(3), clock, (project, offer, on) -> {}),
                    planStarts,
                    new SentBefore(),
                    deciding(candidate -> places.apply(candidate)),
                    functions,
                    MemoryLooks.NONE,
                    new SignInAsks(
                            () -> SignInWaitsTest.signedOut(this.signedOut),
                            Duration.ofSeconds(5),
                            Duration.ofMinutes(5)));

    /** The agents Porelo knows as not signed in, set by the test. */
    private final Set<String> signedOut = new LinkedHashSet<>();

    /** The offers whose Start went out before the planner restarted, set by the test. */
    private final Set<String> sentBefore = new LinkedHashSet<>();

    /** Each release end handed to the record, with the offer whose run keeps it. */
    private final List<Tuple> endsSeen = new ArrayList<>();

    /** The release end the record kept before this starter was made, set by the test. */
    private @Nullable Instant endKept;

    /** Whether a save of the run is on its way, so the record takes no end, set by the test. */
    private boolean saving;

    /** Takes that keep the Start of each offer sent before the restart, and no other. */
    private final class SentBefore implements OfferTakes {
        @Override
        public Take take(final String project, final String offer) {
            return sentBefore.contains(offer)
                    ? new Take.Taken(true, false)
                    : OfferTakes.NONE.take(project, offer);
        }

        @Override
        public boolean unanswered(final String project, final String offer) {
            return sentBefore.contains(offer);
        }

        @Override
        public boolean sent(
                final String project, final String offer, final @Nullable Instant releaseEnd) {
            return OfferTakes.NONE.sent(project, offer, releaseEnd);
        }

        @Override
        public boolean unsent(final String project, final String offer) {
            return OfferTakes.NONE.unsent(project, offer);
        }

        @Override
        public boolean releaseSeen(final String project, final String offer, final Instant end) {
            if (saving) {
                return false;
            }
            endsSeen.add(Tuple.tuple(offer, end));
            return true;
        }

        @Override
        public @Nullable Instant releaseEnd(final String project, final String offer) {
            return endKept;
        }

        @Override
        public void owe(final String project, final String offer) {
            OfferTakes.NONE.owe(project, offer);
        }
    }

    private @Nullable PlanUsage usage(final Plan plan) {
        return usages.get(plan.id());
    }

    private static List<PlanHeld.Code> codes(final List<PlanHeld> reasons) {
        return reasons.stream().map(PlanHeld::code).toList();
    }

    private OfferStarts rule() {
        return rule;
    }

    /** One pass as the starter makes it: the offers, then the reasons written after it. */
    private OfferStarts.Next pass(final OfferStarts.Candidate... candidates) {
        planStarts.measure();
        final OfferStarts.Next next = rule.pass("p", List.of(candidates), this::offered);
        planStarts.write(told::add);
        return next;
    }

    /** Whether the record still offers the candidate, whose task it names once its issue runs. */
    private boolean offered(final OfferStarts.Candidate candidate) {
        final PlanSchedule.Item item =
                items.get(candidate.offered().offer().toUpperCase(java.util.Locale.ROOT));
        return !recorded.contains(candidate.offered().offer())
                && (item == null || item.state() != PlanSchedule.State.RUNNING);
    }

    /** The plan's issues in the person's order: each story's issues where the order names it. */
    private List<String> issuesInOrder(final Map<String, List<String>> stories) {
        final List<String> issues = new ArrayList<>();
        order.forEach(story -> issues.addAll(stories.getOrDefault(story, List.of())));
        return issues;
    }

    /** The plan a story belongs to. */
    private String planOf(final String story) {
        return planOfStory.getOrDefault(story, "plan-1");
    }

    /** The project's plans, the first one's first, each over the items of its own stories. */
    private List<Plan> plans() {
        final List<String> ids = new ArrayList<>();
        ids.add("plan-1");
        planOfStory.values().stream().filter(id -> !ids.contains(id)).forEach(ids::add);
        return ids.stream().map(this::plan).toList();
    }

    /** The project's plans that can be read. */
    private List<Plan> readable() {
        return plans().stream().filter(plan -> !unread.contains(plan.id())).toList();
    }

    /**
     * A plan of the project, its groups placed by the real scheduler over the items of its stories
     * as they stand; each plan places on its own lanes.
     */
    private Plan plan(final String id) {
        final Map<String, List<String>> stories = new LinkedHashMap<>();
        final List<PlanSchedule.Item> own =
                items.values().stream().filter(item -> planOf(item.story()).equals(id)).toList();
        own.forEach(
                item ->
                        stories.computeIfAbsent(item.story(), key -> new ArrayList<>())
                                .add(item.issue()));
        final Plan bare =
                new Plan(
                        id,
                        running ? PlanState.RUNNING : PlanState.ENDED,
                        1,
                        T0,
                        scope(stories),
                        new Bounds(T0.plus(Duration.ofHours(12)), 1, Map.of(), Map.of(), owners),
                        new Inputs(
                                issuesInOrder(stories),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                null,
                                Map.of(),
                                new Inputs.Person(Map.of(), null),
                                Map.of(),
                                planBlockers,
                                Map.of()),
                        List.of(),
                        Map.of(),
                        Map.of(),
                        List.of(),
                        null);
        final List<org.fuin.porelo.planner.core.plan.Placement> placements =
                PlanSchedule.schedule(bare, new PlanSchedule.Facts(own, Map.of(), steps), T0)
                        .placements();
        return new Plan(
                bare.id(),
                bare.state(),
                bare.revision(),
                bare.started(),
                bare.scope(),
                bare.bounds(),
                bare.inputs(),
                placements,
                Map.of(),
                Map.of(),
                List.of(),
                null);
    }

    /**
     * The scope of the stories, an issue whose story is its own id held as an issue of no story, as
     * the run of such an issue is named by the issue.
     */
    private static Scope scope(final Map<String, List<String>> stories) {
        final List<Scope.Entry> entries = new ArrayList<>();
        stories.forEach(
                (story, its) ->
                        its.forEach(
                                issue ->
                                        entries.add(
                                                new Scope.Entry(
                                                        issue,
                                                        issue.equals(story) ? null : story))));
        return new Scope(entries);
    }

    private void issue(final String issue, final String story, final PlanSchedule.State state) {
        issue(issue, story, "alpha", state);
    }

    private void issue(
            final String issue,
            final String story,
            final String repository,
            final PlanSchedule.State state) {
        items.put(
                issue,
                new PlanSchedule.Item(
                        issue,
                        story,
                        repository,
                        60.0,
                        false,
                        null,
                        List.of(),
                        state,
                        state == PlanSchedule.State.RUNNING ? T0 : null,
                        false));
    }

    /** The offer of a story's run, its run named {@code r<story>}. */
    private static OfferStarts.Candidate offer(final String offer, final String story) {
        return offer(offer, story, "alpha");
    }

    /** The offer of a story's run in a repository. */
    private static OfferStarts.Candidate offer(
            final String offer, final String story, final String repository) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                repository,
                                List.of(offer.toUpperCase(java.util.Locale.ROOT)),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r" + story,
                false);
    }

    private List<String> started() {
        return starts.script().calls().stream().map(PoreloStarts.Offer::callerKey).toList();
    }

    private PlacedOffers.Decision placed() {
        final PlacedOffers.Decision decision = rule.placed("p");
        assertThat(decision).as("the running plan decided the pass").isNotNull();
        return java.util.Objects.requireNonNull(decision);
    }

    private static StartsHolds.Held standing(final StartsHolds.Hold... holds) {
        return new StartsHolds.Held.Standing(List.of(holds));
    }

    private static StartsHolds.Hold emergency() {
        return new StartsHolds.Hold("emergency", "e1", T0, "person:cli");
    }

    private static StartsHolds.Hold restart() {
        return new StartsHolds.Hold("restart", "r1", T0, null);
    }

    @Test
    void
            the_second_story_on_one_repository_ordered_while_the_first_runs_waits_and_starts_once_it_ended() {
        // Harm: two tasks work one repository at once, and the plan's lane means nothing.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("O2", "S2", PlanSchedule.State.OPEN);

        pass(offer("o2", "S2"));

        assertThat(started()).as("no Start while the first story's task works the lane").isEmpty();
        assertThat(placed().held())
                .as("the second story's group waits with its placement's reason")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o2", "LANE_BUSY"));

        issue("O1", "S1", PlanSchedule.State.DONE);
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o2", "S2"));

        assertThat(started()).as("offered by itself once the first ended").containsExactly("o2");
        assertThat(placed().held()).as("nothing waits any more").isEmpty();
    }

    @Test
    void a_task_of_two_issues_waits_for_the_blocker_the_plan_gave_one_of_them() {
        // Harm: the assistant's blocker is shown and the issue is worked before it all the same.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        items.put("O2", after("O2", "S1", "B1"));
        issue("B1", "S1", "beta", PlanSchedule.State.RUNNING);
        final OfferStarts.Candidate both = offerOfTwo("o1", "S1");
        planBlockers = Map.of("O2", List.of("B1"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(both);

        assertThat(started()).as("no Start while the blocker is worked").isEmpty();
        assertThat(placed().held())
                .as("it waits as the issue held back does")
                .extracting(PlacedOffers.HeldGroup::group, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("S1:O2", "BLOCKED_BY"));

        issue("B1", "S1", "beta", PlanSchedule.State.DONE);
        pass(both);

        assertThat(started()).as("once the blocker is done").containsExactly("o1");
    }

    @Test
    void a_task_of_two_issues_starts_though_one_waits_for_the_other() {
        // Harm: a task waits for its own work and never starts.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        items.put("O2", after("O2", "S1", "O1"));
        planBlockers = Map.of("O2", List.of("O1"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offerOfTwo("o1", "S1"));

        assertThat(started()).as("the task starts").containsExactly("o1");
    }

    /** An open issue of the plan that waits for another. */
    private static PlanSchedule.Item after(
            final String issue, final String story, final String blocker) {
        return new PlanSchedule.Item(
                issue,
                story,
                "alpha",
                60.0,
                false,
                null,
                List.of(blocker),
                PlanSchedule.State.OPEN,
                null,
                false);
    }

    /** One offer of the issues O1 and O2. */
    private static OfferStarts.Candidate offerOfTwo(final String offer, final String story) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                "alpha",
                                List.of("O1", "O2"),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r" + story,
                false);
    }

    @Test
    void an_issue_with_steps_beside_its_build_starts_and_waits_by_its_group_never_by_a_step() {
        // Harm: a step placed beside a build is taken for the group of its task's offer, so the
        // task waits under a step's name and reason, or never starts while its reading would.
        steps = org.fuin.porelo.planner.core.plan.Steps.DEFAULT;
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        items.put("O2", sized("O2", "S2", "M"));

        pass(ofRepository("o2", "S2"));

        assertThat(started()).as("no Start while the first story's task works the lane").isEmpty();
        assertThat(placed().held())
                .as("the issue's own group waits, with its reading's reason")
                .extracting(PlacedOffers.HeldGroup::group, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("S2:O2", "LANE_BUSY"));

        issue("O1", "S1", PlanSchedule.State.DONE);
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(ofRepository("o2", "S2"));

        assertThat(started())
                .as("the task starts with its plan's reading, which its sub-agent does")
                .containsExactly("o2");
    }

    /** The offer of a story's run whose task names no issue, so it is of each in its repository. */
    private static OfferStarts.Candidate ofRepository(final String offer, final String story) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                "alpha",
                                List.of(),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r" + story,
                false);
    }

    private static PlanSchedule.Item sized(
            final String issue, final String story, final String size) {
        return new PlanSchedule.Item(
                issue,
                story,
                "alpha",
                60.0,
                false,
                null,
                List.of(),
                PlanSchedule.State.OPEN,
                null,
                false,
                null,
                size);
    }

    @Test
    void an_issue_of_no_story_in_the_plan_waits_for_its_lane_as_a_story_does() {
        // Harm: the run of an issue of no story the plan places is taken for work outside every
        // plan and started at once, past the plan's lane, its WIP limit and its holds.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("N1", "N1", PlanSchedule.State.OPEN);

        pass(offer("n1", "N1"));

        assertThat(started()).as("no Start while the lane's task works").isEmpty();
        assertThat(placed().held())
                .as("the issue's group waits with its placement's reason")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("n1", "LANE_BUSY"));
    }

    @Test
    void two_plans_start_tasks_on_one_repository_at_once_each_on_its_own_lane() {
        // Harm: a plan waits for the lane of another plan, so its task never starts while the
        // other plan works, though each plan's lane runs one task at a time of that plan alone;
        // or a plan's own second task starts beside its first on the same lane.
        order = new ArrayList<>(List.of("S1", "S3", "S2"));
        planOfStory.put("S2", "plan-2");
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O3", "S3", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));

        pass(offer("o1", "S1"), offer("o2", "S2"), offer("o3", "S3"));

        assertThat(started())
                .as("each plan's first task starts in the same pass on the same repository")
                .containsExactlyInAnyOrder("o1", "o2");
        // Its plan places it behind its first story, which holds the plan's one lane.
        assertThat(placed().held())
                .as("the first plan's second task waits behind its own plan's first story")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o3", "STORY_ORDER"));
    }

    @Test
    void one_story_with_free_lanes_starts_at_once_and_the_plan_is_never_held() {
        // Harm: a plan of one story waits for nothing, and the person's order seems lost.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offer("o1", "S1"));

        assertThat(started()).as("its group is offered at once").containsExactly("o1");
        assertThat(written).as("and the plan is never held").containsExactly(List.of());
    }

    @Test
    void without_a_running_plan_every_offer_starts_as_it_waits() {
        // Harm: an ended plan's placements keep the offers of later orders back for good.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        running = false;

        pass(offer("o2", "S2"));

        assertThat(started()).as("started as without a plan").containsExactly("o2");
        assertThat(rule.placed("p")).as("and no plan decided").isNull();
    }

    @Test
    void a_changed_input_takes_back_an_offer_not_started_and_never_a_started_task() {
        // Harm: a changed order stops a task at work, or starts the group it moved back.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        holds.script().then(new StartsHolds.Held.None(), standing(emergency()));

        pass(offer("o1", "S1"), offer("o2", "S2"));

        assertThat(started()).as("the hold read before the start keeps it back").isEmpty();
        assertThat(placed().held())
                .as("the second story waits behind the first")
                .extracting(PlacedOffers.HeldGroup::offer)
                .containsExactly("o2");

        order = new ArrayList<>(List.of("S2", "S1"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o1", "S1"), offer("o2", "S2"));

        assertThat(placed().takenBack())
                .as("the first story's offer, not started, is taken back")
                .containsExactly("o1");
        assertThat(started()).as("the group placed now starts").containsExactly("o2");

        issue("O2", "S2", PlanSchedule.State.RUNNING);
        order = new ArrayList<>(List.of("S1", "S2"));
        pass(offer("o1", "S1"), offer("o2", "S2"));

        assertThat(started())
                .as("the started task is no candidate again, and nothing else starts in its lane")
                .containsExactly("o2");
        assertThat(rule.result("p", "o2"))
                .as("the started task stays started")
                .isInstanceOf(StartResult.Started.class);
    }

    @Test
    void a_lane_given_to_another_group_waits_until_the_record_names_the_task_just_started() {
        // Harm: two tasks work one lane, since the placements do not count the first one yet.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"), offer("o2", "S2"));
        order = new ArrayList<>(List.of("S2", "S1"));

        assertThat(pass(offer("o1", "S1"), offer("o2", "S2")))
                .as("the record still offers the first one, so the next pass looks again")
                .isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(started()).as("the lane is the started task's").containsExactly("o1");

        issue("O1", "S1", PlanSchedule.State.RUNNING);
        pass(offer("o2", "S2"));
        assertThat(started()).as("its task works the lane now").containsExactly("o1");

        issue("O1", "S1", PlanSchedule.State.DONE);
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o2", "S2"));
        assertThat(started()).as("the lane is free").containsExactly("o1", "o2");
    }

    @Test
    void a_task_just_started_holds_its_lane_though_no_candidate_names_it() {
        // Harm: an offer that waits for no start any more, its issue taken, is not counted.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));
        order = new ArrayList<>(List.of("S2", "S1"));

        pass(offer("o2", "S2"));

        assertThat(started()).as("the lane is the started task's").containsExactly("o1");
    }

    @Test
    void a_task_recorded_while_the_placements_are_read_still_holds_its_lane_in_that_pass() {
        // Harm: placements read before the record named the task give its lane away.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"), offer("o2", "S2"));
        order = new ArrayList<>(List.of("S2", "S1"));
        beforePlacements = () -> recorded.add("o1");

        pass(offer("o1", "S1"), offer("o2", "S2"));

        assertThat(started()).as("the lane is the started task's").containsExactly("o1");
    }

    @Test
    void a_start_the_record_never_names_holds_its_plan_for_one_polling_period_alone() {
        // Harm: a plan stops for good behind a task its record never names.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));
        order = new ArrayList<>(List.of("S2", "S1"));
        assertThat(rule.unrecordedUntil("p", each -> true))
                .as("waited for so long")
                .isEqualTo(T0.plus(Duration.ofMinutes(3)));

        now = T0.plus(Duration.ofMinutes(3));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o2", "S2"));

        assertThat(started()).as("the plan goes on").containsExactly("o1", "o2");
    }

    @Test
    void an_offer_whose_start_is_in_flight_is_never_taken_back() {
        // Harm: an offer whose task Porelo may be making is held back and started twice later.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        pass(offer("o1", "S1"), offer("o2", "S2"));
        assertThat(rule.result("p", "o1"))
                .as("Start did not answer")
                .isInstanceOf(StartResult.Starting.class);

        order = new ArrayList<>(List.of("S2", "S1"));
        pass(offer("o1", "S1"), offer("o2", "S2"));

        assertThat(placed().takenBack()).as("the offer in flight is not taken back").isEmpty();
        assertThat(placed().offered())
                .extracting(each -> each.offered().offer())
                .as("it stays handed beside the group placed now")
                .contains("o1");
    }

    @Test
    void with_a_hold_the_plan_starts_nothing_shows_it_and_goes_on_after_the_lift() {
        // Harm: a hold set by the person is ignored, or the plan stays held after its lift.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.script().then(standing(emergency()));

        assertThat(pass(offer("o1", "S1")))
                .as("the pass comes back while held")
                .isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(started()).as("nothing starts under the hold").isEmpty();
        assertThat(placed().plan().shown())
                .extracting(PlanHeld::code)
                .as("the hold is the plan's reason")
                .containsExactly(PlanHeld.Code.STARTS_HELD);
        assertThat(rule.result("p", "o1"))
                .as("the offer is kept and waits for the hold")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD));

        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));

        assertThat(started()).as("after the lift the kept offer starts").containsExactly("o1");
        assertThat(written)
                .as("the plan was held and went on")
                .containsExactly(List.of(PlanHeld.Code.STARTS_HELD), List.of());
        assertThat(refused).as("an offer refused for a hold asks nobody").isEmpty();
    }

    /** The offer of a story's run in the first plan, which starts the agent. */
    private static OfferStarts.Candidate by(
            final String agent, final String offer, final String story, final String repository) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                repository,
                                List.of(offer.toUpperCase(java.util.Locale.ROOT)),
                                AUTHOR,
                                agent,
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r" + story,
                false,
                null,
                "plan-1");
    }

    /** The offer of a story's run in the first plan, whose new tasks are in the plan's chat. */
    private static OfferStarts.Candidate inPlan(
            final String offer, final String story, final @Nullable String rerun) {
        final OfferStarts.Candidate plain = offer(offer, story);
        return new OfferStarts.Candidate(
                plain.offered(), rerun, plain.run(), false, null, "plan-1");
    }

    @Test
    void a_plan_on_a_machine_that_lost_functions_names_them_all_and_goes_on_once_they_are_back() {
        // Harm: a plan stands still and says nothing, or names one missing function at a time.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        functions.lacks("Gate", "Messaging");

        assertThat(pass(inPlan("o1", "S1", null)))
                .as("the pass comes back")
                .isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(started()).as("nothing starts").isEmpty();
        assertThat(placed().plan().shown())
                .as("the plan's one reason names both")
                .containsExactly(
                        new PlanHeld(
                                PlanHeld.Code.FUNCTION_NOT_OFFERED,
                                "This machine's Porelo does not offer what the work needs: Gate,"
                                        + " Messaging.",
                                List.of()));

        functions.lacks();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(inPlan("o1", "S1", null));

        assertThat(started()).as("it goes on by itself").containsExactly("o1");
        assertThat(written)
                .as("the plan was held and went on")
                .containsExactly(List.of(PlanHeld.Code.FUNCTION_NOT_OFFERED), List.of());
    }

    @Test
    void a_machine_without_chats_keeps_a_plans_new_tasks_and_still_runs_a_standing_one_again() {
        // Harm: a rework that names no chat waits for one, though Porelo takes its start.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.AT_GATE);
        functions.lacks("Messaging");
        starts.script().then(new PoreloStarts.Outcome.Started("task-0"));

        pass(inPlan("o1", "S1", null), inPlan("o2", "S2", "task-0"));

        assertThat(started()).as("only the task that stands").containsExactly("o2");
        assertThat(placed().plan().shown())
                .extracting(PlanHeld::code)
                .as("and the plan says why the other waits")
                .containsExactly(PlanHeld.Code.FUNCTION_NOT_OFFERED);
    }

    @Test
    void an_agent_that_is_not_signed_in_keeps_only_its_own_starts_of_a_plan() {
        // Harm: a plan stands still for one agent's sign-in.
        issue("O1", "S1", "alpha", PlanSchedule.State.OPEN);
        issue("O2", "S2", "beta", PlanSchedule.State.OPEN);
        signedOut.add("claude");
        starts.script()
                .then(
                        new PoreloStarts.Outcome.Refused(
                                new PoreloStarts.Refusal.SignInNeeded("claude")),
                        new PoreloStarts.Outcome.Started("task-2"));

        pass(by("claude", "o1", "S1", "alpha"), by("codex", "o2", "S2", "beta"));

        assertThat(rule.result("p", "o1")).isEqualTo(StartResult.Waiting.forSignIn("claude"));
        assertThat(rule.result("p", "o2"))
                .as("the other agent's start")
                .isEqualTo(new StartResult.Started("task-2", "box"));
        assertThat(placed().plan().startsNothing()).as("the plan goes on").isFalse();
        assertThat(written).as("no hold of the plan is written").containsOnly(List.of());
    }

    @Test
    void a_plan_whose_orders_wait_for_a_function_says_so_without_any_offer() {
        // Harm: a released plan whose orders a stop cut off stands still and gives no reason.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        conditions = new PlanStarts.Conditions(false, PlanHolds.Usage.NONE, true, List.of("Gate"));

        pass();

        assertThat(placed().plan().shown())
                .extracting(PlanHeld::code)
                .containsExactly(PlanHeld.Code.FUNCTION_NOT_OFFERED);
    }

    @Test
    void with_a_locked_vault_the_plan_starts_nothing_and_goes_on_after_the_unlock() {
        // Harm: a locked vault is reported as a failure of each start rather than the plan's.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        conditions = new PlanStarts.Conditions(true, PlanHolds.Usage.NONE, true);

        pass(offer("o1", "S1"));

        assertThat(started()).as("nothing starts while locked").isEmpty();
        assertThat(placed().plan().shown())
                .extracting(PlanHeld::code)
                .as("the vault is the reason")
                .containsExactly(PlanHeld.Code.VAULT_LOCKED);
        assertThat(rule.result("p", "o1"))
                .as("the offer waits for the vault")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.VAULT_LOCKED));

        conditions = PlanStarts.Conditions.FREE;
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));

        assertThat(started()).as("after the unlock it starts").containsExactly("o1");
    }

    @Test
    void every_reason_why_nothing_starts_is_shown() {
        // Harm: the plan stands still and the person cannot tell why.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.script().then(standing(emergency()));
        conditions = new PlanStarts.Conditions(true, new PlanHolds.Usage.Unreadable(), false);
        noDeputy.put("plan-1", new PlanHeld(PlanHeld.Code.NO_DEPUTY));

        pass(offer("o1", "S1"));

        assertThat(placed().plan().shown())
                .extracting(PlanHeld::code)
                .as("each reason in its order")
                .containsExactly(
                        PlanHeld.Code.STARTS_HELD,
                        PlanHeld.Code.VAULT_LOCKED,
                        PlanHeld.Code.USAGE_REACHED,
                        PlanHeld.Code.RECORDS_UNREAD,
                        PlanHeld.Code.NO_DEPUTY);
        assertThat(started()).as("and nothing starts").isEmpty();
    }

    @Test
    void a_restart_hold_alone_starts_nothing_is_named_and_starts_after_its_lift() {
        // Harm: a plan kept by the restart hold says nothing, or a start runs through the hold.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.script().then(standing(restart()));

        pass(offer("o1", "S1"));

        assertThat(started()).as("nothing starts under the restart hold").isEmpty();
        assertThat(placed().plan().shown().getFirst().holds())
                .extracting(PlanHeld.Hold::kind, PlanHeld.Hold::liftable)
                .as("the restart hold is named, for the person to lift")
                .containsExactly(Tuple.tuple("restart", true));
        assertThat(placed().held())
                .as("the group placed to start is kept without a reason")
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .containsOnlyNulls();
        assertThat(written)
                .as("and the plan keeps the reason")
                .containsExactly(List.of(PlanHeld.Code.STARTS_HELD));

        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));

        assertThat(started()).as("after its lift the group starts").containsExactly("o1");
    }

    @Test
    void beside_an_emergency_hold_the_restart_hold_is_named_too() {
        // Harm: the person lifts the emergency hold and the plan still starts nothing, unexplained.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.script().then(standing(restart(), emergency()));

        pass(offer("o1", "S1"));

        assertThat(placed().plan().shown().getFirst().holds())
                .extracting(PlanHeld.Hold::kind)
                .as("both holds, in Porelo's order")
                .containsExactly("restart", "emergency");
    }

    @Test
    void under_the_restart_hold_alone_a_start_sent_before_the_restart_is_looked_for() {
        // Harm: a task that works on is not followed until the person lifts the hold.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        sentBefore.add("o1");
        holds.script().then(standing(restart()));
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));

        pass(offer("o1", "S1"));

        assertThat(rule.result("p", "o1"))
                .as("its task is found by its key")
                .isEqualTo(new StartResult.Started("task-1", "box"));
        assertThat(started()).as("and no Start is sent").isEmpty();
    }

    @Test
    void under_the_restart_hold_a_start_sent_by_this_planner_without_an_answer_is_looked_for() {
        // Harm: Porelo alone restarts while a Start is out, and its task is not followed until the
        // person lifts the hold.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        pass(offer("o1", "S1"));
        assertThat(rule.result("p", "o1"))
                .as("Start did not answer")
                .isInstanceOf(StartResult.Starting.class);
        holds.script().then(standing(restart()));
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));

        pass(offer("o1", "S1"));

        assertThat(rule.result("p", "o1"))
                .as("its task is found by its key")
                .isEqualTo(new StartResult.Started("task-1", "box"));
        assertThat(started()).as("and no second Start is sent").containsExactly("o1");
    }

    @Test
    void under_the_restart_hold_a_task_not_found_asks_nobody_and_waits_for_the_lift() {
        // Harm: the person is asked for a lost Start while Porelo still brings its tasks back.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        sentBefore.add("o1");
        holds.script().then(standing(restart()));
        lookup.script().then(new TaskLookup.Found.NotFound());

        assertThat(pass(offer("o1", "S1"))).as("looked at again").isEqualTo(OfferStarts.Next.AGAIN);

        assertThat(rule.result("p", "o1"))
                .as("it waits for the hold")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD));
        assertThat(refused).as("nobody is asked").isEmpty();
        assertThat(started()).as("and no Start is sent").isEmpty();
    }

    /** A stock with one released key that ends at the time. */
    private static KeyStocks.StockLeft releasedUntil(final Instant end) {
        return new KeyStocks.StockLeft.Count(
                1, List.of(new KeyStocks.Release(Set.of("alpha"), true)), end);
    }

    @Test
    void a_held_plan_s_run_keeps_the_end_of_its_keys_though_they_expire_unused() {
        // Harm: a story whose release ran out while its plan was held reads as never released, so
        // the person is asked for a first release.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        final Instant end = T0.plus(Duration.ofHours(1));
        holds.script().then(standing(emergency()), standing(emergency()), standing(emergency()));
        stocks.lefts().then(new KeyStocks.StockLeft.Count(0), releasedUntil(end));

        pass(in("plan-1", offer("o1", "S1")));
        assertThat(endsSeen).as("no key was released yet").isEmpty();

        now = now.plus(Duration.ofSeconds(59));
        pass(in("plan-1", offer("o1", "S1")));
        assertThat(stocks.lefts().calls()).as("the stock is read once a minute").hasSize(1);

        now = now.plus(Duration.ofSeconds(1));
        pass(in("plan-1", offer("o1", "S1")));
        assertThat(endsSeen)
                .as("the run keeps the end of the key read")
                .containsExactly(Tuple.tuple("o1", end));

        holds.script().then(standing(emergency()));
        now = now.plus(Duration.ofMinutes(5));
        pass(in("plan-1", offer("o1", "S1")));
        assertThat(stocks.lefts().calls()).as("with an end kept it is read no more").hasSize(2);
        assertThat(started()).as("nothing started").isEmpty();
    }

    @Test
    void an_offer_whose_group_waits_for_its_lane_keeps_the_end_of_its_keys() {
        // Harm: a story behind a long task reads as never released once its keys ran out.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        final Instant end = T0.plus(Duration.ofHours(1));
        stocks.lefts().then(releasedUntil(end));

        pass(in("plan-1", offer("o2", "S2")));

        assertThat(placed().held())
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .as("the group waits for its lane")
                .containsExactly("LANE_BUSY");
        assertThat(endsSeen)
                .as("and its run keeps the end")
                .containsExactly(Tuple.tuple("o2", end));
    }

    @Test
    void an_end_the_record_cannot_take_yet_is_handed_on_again() {
        // Harm: the end read beside a save of the run is lost, and the keys expire before the next.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        final Instant end = T0.plus(Duration.ofHours(1));
        holds.script().then(standing(emergency()), standing(emergency()));
        stocks.lefts().then(releasedUntil(end));
        saving = true;
        pass(in("plan-1", offer("o1", "S1")));

        saving = false;
        now = now.plus(Duration.ofSeconds(1));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(endsSeen).as("kept at the next pass").containsExactly(Tuple.tuple("o1", end));
        assertThat(stocks.lefts().calls()).as("without another look").hasSize(1);
    }

    @Test
    void a_held_plan_whose_run_kept_an_end_before_a_restart_is_not_asked_for_its_stock() {
        // Harm: Porelo is asked every minute for the stock of each plan held for days.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        endKept = T0.minus(Duration.ofHours(1));
        holds.script().then(standing(emergency()));

        pass(in("plan-1", offer("o1", "S1")));

        assertThat(stocks.lefts().calls()).as("no stock is asked for").isEmpty();
    }

    @Test
    void the_stock_of_a_held_plan_is_not_read_while_porelo_does_not_answer() {
        // Harm: each pass waits for one more answer of a Porelo that just gave none.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.script().then(new StartsHolds.Held.NotReadable());

        pass(in("plan-1", offer("o1", "S1")));

        assertThat(stocks.lefts().calls()).as("no stock is asked for").isEmpty();
    }

    @Test
    void beside_an_emergency_hold_a_start_sent_before_the_restart_is_not_looked_for() {
        // Harm: the person's emergency stop no longer keeps the planner still.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        sentBefore.add("o1");
        holds.script().then(standing(restart(), emergency()));

        pass(offer("o1", "S1"));

        assertThat(lookup.script().calls()).as("Porelo is not asked").isEmpty();
        assertThat(rule.result("p", "o1"))
                .as("it waits for the hold")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.STARTS_HELD));
    }

    @Test
    void a_lane_whose_task_the_restart_took_stays_taken_until_its_task_ended() {
        // Harm: a second task starts in a repository whose task Go on brings back.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("O2", "S2", PlanSchedule.State.OPEN);

        pass(offer("o2", "S2"));
        pass(offer("o2", "S2"));

        assertThat(started())
                .as("the taken task's offer stays started over Go on, so its lane stays taken")
                .isEmpty();
        assertThat(placed().held())
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .as("the group behind it waits for the lane")
                .containsExactly("LANE_BUSY");

        // Porelo said the task cannot come back: its offer ended, so its group is no longer at
        // work.
        issue("O1", "S1", PlanSchedule.State.ELSEWHERE);
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o2", "S2"));

        assertThat(started()).as("the lane is free again").containsExactly("o2");
    }

    /** What a plan of a bound of 1000 tokens used in total. */
    private static PlanUsage used(final String plan, final @Nullable Long tokens) {
        return new PlanUsage(plan, new PlanUsage.Used(null, 1_000, tokens), List.of());
    }

    /** The offer as its run's plan names it. */
    private static OfferStarts.Candidate in(
            final String plan, final OfferStarts.Candidate candidate) {
        return new OfferStarts.Candidate(
                candidate.offered(),
                candidate.rerun(),
                candidate.run(),
                candidate.pressed(),
                candidate.barred(),
                plan);
    }

    @Test
    void a_plan_past_its_usage_bound_starts_nothing_more_until_the_bound_is_raised() {
        // Harm: a plan released for the night goes on spending past what the person allowed it.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", 1_200L));

        final OfferStarts.Next next =
                pass(in("plan-1", offer("o1", "S1")), in("plan-1", ungrouped("r1", "S1")));

        assertThat(started()).as("neither the next task nor a reading of it").isEmpty();
        assertThat(next).as("the pass comes back by itself").isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(written).containsExactly(List.of(PlanHeld.Code.PLAN_USAGE_REACHED));
        assertThat(placed().held())
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(
                        Tuple.tuple("o1", "PLAN_USAGE_REACHED"),
                        Tuple.tuple("r1", "PLAN_USAGE_REACHED"));

        usages.put(
                "plan-1",
                new PlanUsage("plan-1", new PlanUsage.Used(null, 5_000, 1_200L), List.of()));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(in("plan-1", offer("o1", "S1")), in("plan-1", ungrouped("r1", "S1")));

        assertThat(started()).as("raised, both start").containsExactly("o1", "r1");
        assertThat(written.getLast()).as("and the reason is gone").isEmpty();
    }

    @Test
    void a_plan_past_its_usage_bound_never_stops_another() {
        // Harm: one plan over its bound stops every other plan of the project for the night.
        planOfStory.put("S2", "plan-2");
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", 1_200L));
        usages.put("plan-2", used("plan-2", 999L));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));

        pass(in("plan-1", offer("o1", "S1")), in("plan-2", offer("o2", "S2")));

        assertThat(started()).as("the plan under its bound alone").containsExactly("o2");
        assertThat(standingOf)
                .containsEntry("plan-1", List.of(PlanHeld.Code.PLAN_USAGE_REACHED))
                .containsEntry("plan-2", List.of());
    }

    @Test
    void a_plan_without_a_live_deputy_starts_no_group_and_another_plan_starts_its_own() {
        // Harm: unattended work starts while nobody answers for the person, or one plan's silent
        // deputy stops every other plan of the project.
        planOfStory.put("S2", "plan-2");
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        noDeputy.put("plan-1", new PlanHeld(PlanHeld.Code.NO_DEPUTY));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));

        final OfferStarts.Next next =
                pass(in("plan-1", offer("o1", "S1")), in("plan-2", offer("o2", "S2")));

        assertThat(started()).as("the plan whose deputy lives alone").containsExactly("o2");
        assertThat(standingOf)
                .containsEntry("plan-1", List.of(PlanHeld.Code.NO_DEPUTY))
                .containsEntry("plan-2", List.of());
        assertThat(placed().held())
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o1", "NO_DEPUTY"));
        assertThat(placed().plan().shown())
                .as("the project's own line names no reason that one plan has alone")
                .isEmpty();
        assertThat(next).as("the pass comes back").isEqualTo(OfferStarts.Next.AGAIN);

        noDeputy.clear();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("once its deputy lives").containsExactly("o2", "o1");
        assertThat(standingOf).containsEntry("plan-1", List.of());
    }

    @Test
    void a_deputy_gone_during_the_pass_still_keeps_the_group() {
        // Harm: a group starts right after the deputy was stopped, as the pass read it before.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        places =
                candidate -> {
                    noDeputy.put("plan-1", new PlanHeld(PlanHeld.Code.NO_DEPUTY));
                    return new StartPlaces.At.Here(candidate);
                };

        pass(in("plan-1", offer("o1", "S1")), in("plan-1", offer("o2", "S2")));

        assertThat(started()).as("the first alone").containsExactly("o1");
    }

    @Test
    void a_start_without_an_answer_is_only_looked_for_while_its_plan_has_no_live_deputy() {
        // Harm: a Start asked again makes a new task of a plan nobody answers for.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        pass(in("plan-1", offer("o1", "S1")));

        noDeputy.put("plan-1", new PlanHeld(PlanHeld.Code.NO_DEPUTY));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("not sent again").containsExactly("o1");
    }

    @Test
    void the_last_key_of_a_plans_stock_is_kept_for_its_deputy() {
        // Harm: a group draws the last key, and the plan stands still for want of a deputy.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        deputies = true;
        stocks.lefts().then(new KeyStocks.StockLeft.Count(1));

        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("the last key is the deputy's").isEmpty();
        assertThat(rule.result("p", "o1"))
                .as("the group asks for a key as at an empty stock")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.NO_CERTIFIED_KEY));

        stocks.lefts().then(new KeyStocks.StockLeft.Count(2));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("one of two is the group's").containsExactly("o1");
    }

    @Test
    void a_start_without_an_answer_is_only_looked_for_once_its_plan_reached_its_bound() {
        // Harm: a Start asked again makes a new task of a plan that is past what it may spend.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        pass(in("plan-1", offer("o1", "S1")));
        assertThat(started()).as("sent once, not answered").containsExactly("o1");

        usages.put("plan-1", used("plan-1", 1_200L));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("not sent again").containsExactly("o1");
        assertThat(rule.result("p", "o1"))
                .as("it may still be making its task")
                .isInstanceOf(StartResult.Starting.class);

        // Its answer read at the pass, then once more as it is settled.
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));
        lookup.script().then(new TaskLookup.Found.Task("task-1", TaskLookup.State.RUNNING));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(rule.result("p", "o1"))
                .as("its task found by its key")
                .isInstanceOf(StartResult.Started.class);
        assertThat(started()).as("and never sent again").containsExactly("o1");
    }

    @Test
    void a_pressed_offer_of_a_plan_waits_at_the_plans_bound_and_one_of_no_plan_starts() {
        // Harm: a plan spends past its total by each task the person presses for inside it.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", 1_200L));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));

        pass(in("plan-1", pressed("p1", "S1")), pressed("p2", "S9"));

        assertThat(started()).as("the press of no plan alone").containsExactly("p2");
        assertThat(placed().held())
                .as("the plan's press waits with the plan's reason")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("p1", "PLAN_USAGE_REACHED"));

        usages.clear();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(in("plan-1", pressed("p1", "S1")));

        assertThat(started()).as("it starts once the bound is raised").containsExactly("p2", "p1");
    }

    @Test
    void a_pressed_offer_kept_at_its_plans_bound_gives_its_keys_back_as_the_planner_ends() {
        // Harm: the keys certified for a press that never started stay valid after the planner
        // forgot the press.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", 1_200L));
        pass(in("plan-1", pressed("p1", "S1")));
        assertThat(started()).as("it waits").isEmpty();

        rule.endPresses("p");

        assertThat(stocks.ends().calls())
                .as("the stock of the press")
                .containsExactly(List.of("p", StockPurposes.press("p1")));
    }

    @Test
    void a_sum_that_is_not_known_is_asked_again_with_no_offer_waiting() {
        // Harm: the person is asked about a plan for good, though Porelo answered again at once.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        usages.put("plan-1", used("plan-1", null));

        assertThat(pass()).as("asked again").isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(placed().overBound()).as("the person is asked").containsKey("plan-1");

        usages.put("plan-1", used("plan-1", 700L));
        assertThat(pass()).as("known, nothing is left to ask").isEqualTo(OfferStarts.Next.DONE);
        assertThat(placed().overBound()).as("the item is gone").isEmpty();

        usages.put("plan-1", used("plan-1", 1_200L));
        assertThat(pass())
                .as("known and reached, only a change wakes it")
                .isEqualTo(OfferStarts.Next.DONE);
    }

    @Test
    void a_plan_that_cannot_be_read_starts_nothing_while_another_and_the_offers_of_none_go_on() {
        // Harm: a plan whose files fail for a moment starts all its work at once, past its lanes,
        // its bound and its end.
        planOfStory.put("S2", "plan-2");
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        unread.add("plan-1");
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        starts.script().then(new PoreloStarts.Outcome.Started("task-3"));

        final OfferStarts.Next next =
                pass(
                        in("plan-1", offer("o1", "S1")),
                        in("plan-1", pressed("p1", "S1")),
                        in("plan-2", offer("o2", "S2")),
                        offer("o3", "S9"));

        assertThat(started())
                .as("the other plan's and the one of none")
                .containsExactly("o2", "o3");
        assertThat(next).as("asked again").isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(placed().held())
                .as("the plan's offers wait with a reason")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o1", "NOT_PLACED"), Tuple.tuple("p1", "NOT_PLACED"));
    }

    @Test
    void a_plan_that_cannot_be_read_waits_also_as_the_only_one_and_starts_once_read() {
        // Harm: with no other plan running, the plan that cannot be read starts as if there were
        // no plan at all.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        unread.add("plan-1");

        assertThat(pass(in("plan-1", offer("o1", "S1")))).isEqualTo(OfferStarts.Next.AGAIN);
        assertThat(started()).isEmpty();
        assertThat(placed().held())
                .extracting(PlacedOffers.HeldGroup::reasonCode)
                .containsExactly("NOT_PLACED");

        unread.clear();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("read again, it starts").containsExactly("o1");
    }

    @Test
    void a_plan_read_only_after_the_usage_was_measured_waits_for_the_next_pass() {
        // Harm: the plan is read too late for its usage to be known, so it starts past its bound.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", 1_200L));
        unread.add("plan-1");
        planStarts.measure();
        unread.clear();

        final OfferStarts.Next next = rule.pass("p", List.of(in("plan-1", offer("o1", "S1"))));

        assertThat(started()).as("nothing starts unmeasured").isEmpty();
        assertThat(next).isEqualTo(OfferStarts.Next.AGAIN);
    }

    @Test
    void a_start_without_an_answer_is_not_sent_again_while_its_plan_cannot_be_read() {
        // Harm: a Start asked again makes a task of a plan nobody can tell to run.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        pass(in("plan-1", offer("o1", "S1")));
        unread.add("plan-1");

        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).as("sent once").containsExactly("o1");
        assertThat(rule.result("p", "o1")).isInstanceOf(StartResult.Starting.class);
    }

    @Test
    void a_usage_that_is_not_known_counts_as_reached() {
        // Harm: a plan spends without end while Porelo's records do not say how much.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        usages.put("plan-1", used("plan-1", null));

        pass(in("plan-1", offer("o1", "S1")));

        assertThat(started()).isEmpty();
        assertThat(written).containsExactly(List.of(PlanHeld.Code.PLAN_USAGE_REACHED));
    }

    @Test
    void a_models_bound_keeps_that_models_tasks_alone() {
        // Harm: a costly model goes past its bound, or its bound stops the cheaper ones too.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", "beta", PlanSchedule.State.OPEN);
        usages.put(
                "plan-1",
                new PlanUsage(
                        "plan-1",
                        new PlanUsage.Used(null, 9_000, 700L),
                        List.of(
                                new PlanUsage.Used("opus", 500, 600L),
                                new PlanUsage.Used("haiku", 500, 100L))));
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));

        pass(
                in("plan-1", offer("o1", "S1")),
                in("plan-1", withModel(offer("o2", "S2", "beta"), "haiku")));

        assertThat(started()).as("the model under its bound").containsExactly("o2");
        assertThat(written).containsExactly(List.of(PlanHeld.Code.PLAN_USAGE_REACHED));
    }

    private static OfferStarts.Candidate withModel(
            final OfferStarts.Candidate candidate, final String model) {
        final WorkOrder.Task task = candidate.offered().task();
        return new OfferStarts.Candidate(
                new Offered(
                        candidate.offered().offer(),
                        new WorkOrder.Task(
                                task.repository(),
                                task.issues(),
                                task.role(),
                                task.agent(),
                                model,
                                null,
                                task.mode(),
                                "go")),
                candidate.rerun(),
                candidate.run(),
                false);
    }

    /** An offer the person pressed for, as an order with the person makes it. */
    private static OfferStarts.Candidate pressed(final String offer, final String story) {
        final OfferStarts.Candidate plain = offer(offer, story);
        return new OfferStarts.Candidate(plain.offered(), null, plain.run(), true);
    }

    /** An offer of work in a repository the plan places no group of, as a reading at a gate. */
    private static OfferStarts.Candidate ungrouped(final String offer, final String story) {
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                "beta",
                                List.of(offer.toUpperCase(java.util.Locale.ROOT)),
                                AUTHOR,
                                "claude",
                                "opus",
                                null,
                                "UNATTENDED",
                                "go")),
                null,
                "r" + story,
                false);
    }

    @Test
    void a_pass_whose_only_open_offers_wait_for_their_lane_comes_back_by_itself() {
        // Harm: a held group is never offered again when no other change wakes the starter.
        issue("O1", "S1", PlanSchedule.State.RUNNING);
        issue("O2", "S2", PlanSchedule.State.OPEN);

        assertThat(pass(offer("o2", "S2")))
                .as("the pass comes back while the group waits for its lane")
                .isEqualTo(OfferStarts.Next.AGAIN);
    }

    @Test
    void a_plan_whose_records_are_not_read_starts_no_group_and_says_so_until_they_are() {
        // Harm: a plan starts a task before the planner knows what Porelo runs for it.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        conditions = new PlanStarts.Conditions(false, PlanHolds.Usage.NONE, false);

        pass(offer("o1", "S1"));

        assertThat(started()).as("nothing of the plan starts").isEmpty();
        assertThat(written)
                .as("the records unread are the plan's reason")
                .containsExactly(List.of(PlanHeld.Code.RECORDS_UNREAD));

        conditions = PlanStarts.Conditions.FREE;
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offer("o1", "S1"));

        assertThat(started()).as("once read it starts").containsExactly("o1");
    }

    @Test
    void the_records_unread_hold_no_offer_the_person_pressed_for_and_none_of_no_group() {
        // Harm: the person's own start, or a reading at a gate, waits for a reason of the plan
        // that is not about them.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S2", PlanSchedule.State.OPEN);
        conditions = new PlanStarts.Conditions(false, PlanHolds.Usage.NONE, false);

        pass(offer("o1", "S1"), pressed("p2", "S2"), ungrouped("g1", "S1"));

        assertThat(started())
                .as("the pressed offer and the one of no group start; the plan's group waits")
                .containsExactlyInAnyOrder("p2", "g1");
    }

    @Test
    void the_plan_holds_no_reading_or_rework_of_landed_work() {
        // Harm: shown as at work, the group of a landed issue holds the very rework it waits for.
        issue("O1", "S1", PlanSchedule.State.AFTER_LANDING);
        conditions = new PlanStarts.Conditions(false, PlanHolds.Usage.NONE, false);

        pass(offer("o1", "S1"));

        assertThat(started()).as("offered at once").containsExactly("o1");
    }

    /** The offer of a story's run that starts {@code agent}. */
    private static OfferStarts.Candidate offerOf(
            final String offer, final String story, final String agent) {
        final OfferStarts.Candidate plain = offer(offer, story);
        final WorkOrder.Task task = plain.offered().task();
        return new OfferStarts.Candidate(
                new Offered(
                        offer,
                        new WorkOrder.Task(
                                task.repository(),
                                task.issues(),
                                task.role(),
                                agent,
                                task.model(),
                                task.effort(),
                                task.mode(),
                                task.prompt())),
                null,
                plain.run(),
                false);
    }

    @Test
    void a_usage_limit_keeps_its_agents_group_starts_and_the_plan_goes_on_once_it_is_lifted() {
        // Harm: an agent started against a provider that refuses it, every agent stopped for one
        // agent's limit, or a limit lifted that never lets its offer start.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        conditions =
                new PlanStarts.Conditions(
                        false,
                        new PlanHolds.Usage.Read(
                                List.of(new PlanHolds.Limit("claude", "anthropic", null))),
                        true);
        starts.script().then(new PoreloStarts.Outcome.Started("task-3"));

        pass(offerOf("o1", "S1", "claude"), pressed("p3", "S1"));

        assertThat(started())
                .as("the pressed offer starts; the limited agent's group offer waits")
                .containsExactly("p3");
        assertThat(written)
                .as("the limit is the plan's reason")
                .containsExactly(List.of(PlanHeld.Code.USAGE_REACHED));

        conditions = PlanStarts.Conditions.FREE;
        recorded.add("p3");
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(offerOf("o1", "S1", "claude"));

        assertThat(started()).as("lifted, it starts, and nothing twice").containsOnlyOnce("o1");
    }

    @Test
    void a_usage_limit_read_during_the_pass_keeps_its_agents_group_start() {
        // Harm: a limit that porelod names between the pass's first read and the start lets the
        // offer start against a provider that refuses it.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        holds.usageOnReads(
                PlanHolds.Usage.NONE,
                new PlanHolds.Usage.Read(
                        List.of(new PlanHolds.Limit("claude", "anthropic", null))));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offerOf("o1", "S1", "claude"));

        assertThat(started()).as("the read right before the start keeps it").isEmpty();
    }

    @Test
    void a_locked_vault_holds_the_pressed_offer_too() {
        // Harm: a start the vault refuses anyway is made, and fails.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        conditions = new PlanStarts.Conditions(true, PlanHolds.Usage.NONE, true);

        pass(pressed("p1", "S1"), ungrouped("g1", "S1"));

        assertThat(started()).as("nothing starts while locked").isEmpty();
        assertThat(rule.result("p", "p1"))
                .as("the pressed offer waits for the vault")
                .isEqualTo(new StartResult.Waiting(StartResult.WaitsOn.VAULT_LOCKED));
    }

    @Test
    void the_reasons_are_written_after_each_pass_outside_its_lock_and_a_failed_write_starts_on() {
        // Harm: a write of the plan's log under the pass's locks stalls every start, or one that
        // fails ends the pass before any offer.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        writeFails = true;
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offer("o1", "S1"));

        assertThat(started()).as("the offer starts though the write failed").containsExactly("o1");
        assertThat(told).as("the failed write is told").hasSize(1);
        assertThat(told.getFirst()).as("with its cause").contains("echo marker");

        writeFails = false;
        pass();
        pass();
        assertThat(written)
                .as("written at each pass with a running plan, unchanged reasons too")
                .containsExactly(List.of(), List.of());
        assertThat(writtenInsidePass).as("never inside the pass's lock").isFalse();
    }

    @Test
    void a_start_in_flight_keeps_its_own_answer_under_a_hold() {
        // Harm: an offer whose task Porelo may be making reads as waiting for a hold.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        pass(offer("o1", "S1"));
        assertThat(rule.result("p", "o1"))
                .as("Start did not answer")
                .isInstanceOf(StartResult.Starting.class);

        holds.script().then(standing(emergency()));
        pass(offer("o1", "S1"));

        assertThat(rule.result("p", "o1"))
                .as("still starting, never waiting")
                .isInstanceOf(StartResult.Starting.class);
    }

    @Test
    void an_offer_whose_blocker_in_its_repository_is_done_belongs_to_its_later_group() {
        // Harm: work behind a done blocker is placed as a later group, matches no group by its
        // story and repository alone, and starts beside a running task in its lane.
        items.put(
                "O1",
                new PlanSchedule.Item(
                        "O1",
                        "S1",
                        "alpha",
                        60.0,
                        false,
                        null,
                        List.of(),
                        PlanSchedule.State.DONE,
                        null,
                        false));
        items.put(
                "O2",
                new PlanSchedule.Item(
                        "O2",
                        "S1",
                        "alpha",
                        60.0,
                        false,
                        null,
                        List.of("O1"),
                        PlanSchedule.State.OPEN,
                        null,
                        false));
        issue("O3", "S2", PlanSchedule.State.RUNNING);

        pass(offer("o2", "S1"));

        assertThat(started()).as("no Start while the lane works").isEmpty();
        assertThat(placed().held())
                .as("the offer waits as its later group")
                .extracting(PlacedOffers.HeldGroup::offer, PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o2", "LANE_BUSY"));
    }

    @Test
    void a_task_in_another_repository_of_the_same_agent_waits_on_its_lane_until_the_first_ended() {
        // Harm: one agent is started in two repositories at once, as if each were a lane of its
        // own.
        owners = Map.of("alpha", "Planner", "beta", "Planner");
        issue("O1", "S1", "alpha", PlanSchedule.State.RUNNING);
        issue("O2", "S2", "beta", PlanSchedule.State.OPEN);

        pass(offer("o2", "S2", "beta"));

        assertThat(started()).as("no Start while the agent works its other task").isEmpty();
        assertThat(placed().held())
                .as("the offer waits as its issue's group on the agent's lane")
                .extracting(
                        PlacedOffers.HeldGroup::offer,
                        PlacedOffers.HeldGroup::group,
                        PlacedOffers.HeldGroup::lane,
                        PlacedOffers.HeldGroup::reasonCode)
                .containsExactly(Tuple.tuple("o2", "S2:O2", "Planner", "LANE_BUSY"));

        issue("O1", "S1", "alpha", PlanSchedule.State.DONE);
        starts.script().then(new PoreloStarts.Outcome.Started("task-2"));
        pass(offer("o2", "S2", "beta"));

        assertThat(started()).as("started once the agent's lane is free").containsExactly("o2");
    }

    @Test
    void a_task_of_several_issues_starts_once_one_of_them_starts_now_on_the_agents_own_row() {
        // Harm: the task waits for the issue placed first while another of its issues could start.
        issue("O1", "S1", PlanSchedule.State.OPEN);
        issue("O2", "S1", PlanSchedule.State.OPEN);
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offer("o1", "S1"));

        assertThat(started()).as("the task's offer started").containsExactly("o1");
        assertThat(placed().grouped()).as("as a group of the plan").containsExactly("o1");
    }

    @Test
    void the_reading_of_a_built_issue_goes_on_while_another_of_its_story_waits_for_it() {
        // Harm: the reading is held as the waiting issue's work, so the blocker never reaches its
        // review and the plan stands still for good.
        issue("O1", "S1", PlanSchedule.State.DONE);
        items.put(
                "O2",
                new PlanSchedule.Item(
                        "O2",
                        "S1",
                        "alpha",
                        60.0,
                        false,
                        null,
                        List.of("O1"),
                        PlanSchedule.State.OPEN,
                        null,
                        true));
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));

        pass(offer("o1", "S1"));

        assertThat(started()).as("the built issue's next task").containsExactly("o1");
    }

    @Test
    void a_rework_that_starts_anew_names_the_missing_chat_as_the_plans_reason() {
        // Harm: a plan whose rework becomes a new task stands still and gives no reason, as the
        // task it was sent back to needs no chat.
        issue("O1", "S1", PlanSchedule.State.AT_GATE);
        functions.lacks("Messaging");
        final OfferStarts.Candidate rework = inPlan("o1", "S1", "task-0");
        places = at -> new StartPlaces.At.Here(inPlan("o1", "S1", null));

        assertThat(pass(rework)).as("the pass comes back").isEqualTo(OfferStarts.Next.AGAIN);
        pass(rework);

        assertThat(started()).as("nothing starts").isEmpty();
        assertThat(placed().plan().shown())
                .containsExactly(
                        new PlanHeld(
                                PlanHeld.Code.FUNCTION_NOT_OFFERED,
                                "This machine's Porelo does not offer what the work needs:"
                                        + " Messaging.",
                                List.of()));

        functions.lacks();
        starts.script().then(new PoreloStarts.Outcome.Started("task-1"));
        pass(rework);

        assertThat(started()).as("once offered it starts").containsExactly("o1");
        assertThat(placed().plan().shown()).as("and the reason is gone").isEmpty();
    }

    /** Decides where an offer starts and keeps nothing else. */
    private static StartPlaces deciding(
            final java.util.function.Function<OfferStarts.Candidate, StartPlaces.At> at) {
        return new StartPlaces() {
            @Override
            public At at(final OfferStarts.Candidate candidate) {
                return at.apply(candidate);
            }

            @Override
            public void gone(final String offer) {}

            @Override
            public void anothers(final String offer) {}

            @Override
            public void notStarted(final String offer) {}

            @Override
            public Again refused(
                    final String offer,
                    final String name,
                    final @Nullable String reason,
                    final String words) {
                return Again.NEVER;
            }
        };
    }
}
