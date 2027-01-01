package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanSchedule;
import org.fuin.porelo.planner.core.plan.PlanSetup;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.core.porelo.Installation;
import org.fuin.porelo.planner.core.porelo.KeyStocks;
import org.fuin.porelo.planner.core.porelo.OfferStarts;
import org.fuin.porelo.planner.core.porelo.OfferTakes;
import org.fuin.porelo.planner.core.porelo.PoreloStarts;
import org.fuin.porelo.planner.core.porelo.StandingTaskRule;
import org.fuin.porelo.planner.core.porelo.StartsHolds;
import org.fuin.porelo.planner.core.porelo.StockEnds;
import org.fuin.porelo.planner.core.porelo.TaskLookup;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.Event;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Report;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.Basis;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Workflow;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A rework goes on in the pull request that holds its issue's work while that is open, and starts
 * from main once it is merged.
 */
class ReworkPlacesTest extends WorkRunSupport {

    private static final String ADDRESS = "https://forge.example/alpha/pulls/7";

    private static final String BLOCKING = "Findings:\n1. blocking | - | - | Preserve data";

    private static final Duration PAUSE = Duration.ofMinutes(3);

    /** How an issue comes to its rework. */
    enum Way {
        /** A running plan sends it back by itself. */
        PLAN,
        /** The person chooses the rework after a reading. */
        CHOICE,
        /** The person moves it back from Review and starts it. */
        REVIEW
    }

    /** What stands at Porelo. */
    private static final class Porelo implements PlaceReviews {
        final Map<String, Supplier<ReviewOpen>> own = new LinkedHashMap<>();
        Supplier<ReviewOpen> byAddress = refusal("NoSuchPullRequest", null);
        final Set<String> live = new HashSet<>(Set.of("task"));
        final List<String> asked = new ArrayList<>();
        boolean unlisted;

        Set<String> names(final String project) {
            if (unlisted) {
                throw new TaskRecords.Unanswered("no daemon");
            }
            return live;
        }

        @Override
        public ReviewOpen open(
                final String project, final RunPlace place, final @Nullable String task) {
            final String address = place.pullRequest();
            asked.add(address == null ? "own " + task : address);
            return address == null
                    ? own.getOrDefault(String.valueOf(task), unnamed(task)).get()
                    : byAddress.get();
        }

        /**
         * What Porelo says of a task's own pull request it names none for: a removed task's too.
         */
        private Supplier<ReviewOpen> unnamed(final @Nullable String task) {
            return unlisted || live.contains(String.valueOf(task))
                    ? refusal("NoPullRequest", null)
                    : refusal("PlaceUnreadable", "NotInProject");
        }
    }

    private static Supplier<ReviewOpen> refusal(final String name, final @Nullable String reason) {
        return () -> {
            throw new PlaceReviews.Refused(name, reason);
        };
    }

    private static Supplier<ReviewOpen> says(final ReviewOpen.Decision decision) {
        return says(decision, COMMIT, null);
    }

    private static Supplier<ReviewOpen> says(
            final ReviewOpen.Decision decision, final String head, final @Nullable String address) {
        return () ->
                new ReviewOpen(
                        head,
                        decision,
                        null,
                        null,
                        Instant.parse("2026-01-01T00:00:00Z"),
                        List.of(),
                        0,
                        0,
                        true,
                        null,
                        head + decision,
                        address);
    }

    /** One planner over a fixture's board and record, with the Porelo it asks. */
    private static final class Planner {
        final Fixture f;
        final PlannedRecord record;
        final FakePlanCodec codec = new FakePlanCodec();
        final Porelo porelo = new Porelo();
        final org.fuin.porelo.planner.core.porelo.FakeOfferedFunctions functions =
                new org.fuin.porelo.planner.core.porelo.FakeOfferedFunctions();
        final List<PoreloStarts.Offer> calls = new ArrayList<>();
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        final Clock clock =
                new Clock() {
                    @Override
                    public ZoneId getZone() {
                        return ZoneOffset.UTC;
                    }

                    @Override
                    public Clock withZone(final ZoneId zone) {
                        return this;
                    }

                    @Override
                    public Instant instant() {
                        return now;
                    }
                };
        PoreloStarts.Outcome answer = new PoreloStarts.Outcome.Started("box");
        TaskLookup.Found known = new TaskLookup.Found.NotFound();

        /** Whether a stopped container a failed Start left holds the pull request's branch. */
        boolean left;

        /** Whether Porelo removes that container. */
        boolean removes = true;

        /** The key that container was made with. */
        String used = "";

        /** What changes at Porelo while a Start is answered. */
        Runnable onCall = () -> {};

        WorkRun run;
        OfferStarts starts;
        ReworkPlaces places;

        Planner(final Fixture f) {
            this.f = f;
            record = new PlannedRecord(f.record, codec, clock);
            ready();
            modes("UNATTENDED", "AGENT");
            run = opened();
            starts = starter();
        }

        /** The planner stopped and started again: only the record stands. */
        void restarts() {
            run = opened();
            run.opened();
            run.repair();
            starts = starter();
        }

        private WorkRun opened() {
            return new WorkRun(
                    f.store,
                    f.store.rules,
                    record,
                    clock,
                    f.told::add,
                    f.queue,
                    new PlanSetup(
                            codec,
                            new PlanSchedule(f.store::board),
                            work -> Maker.PERSON,
                            () -> PlanRules.DEFAULT,
                            () -> "plan-1",
                            f.told::add,
                            Installation.Fact::ready,
                            "host-1"));
        }

        private OfferStarts starter() {
            final WorkRun work = run;
            places = new ReworkPlaces("project", () -> work, porelo, porelo::names, clock, PAUSE);
            return new OfferStarts(
                    new PoreloStarts() {
                        @Override
                        public Outcome start(final Offer offer) {
                            calls.add(offer);
                            if (left
                                    && offer.goesOnIn() != null
                                    && !used.equals(offer.callerKey())) {
                                return refused("BranchTaken", "a stopped task keeps its branch");
                            }
                            final Outcome now = answer;
                            onCall.run();
                            return StandingTaskRule.answer(offer, now);
                        }

                        @Override
                        public UsedKey usedKey(
                                final String project,
                                final String key,
                                final Refusal.CallerKeyUsed by) {
                            left = !removes;
                            return removes ? new UsedKey.Free() : new UsedKey.Kept("it holds work");
                        }
                    },
                    (project, key) -> known,
                    refused -> work.report(refused.offer(), refused),
                    "box",
                    new StockEnds(
                            new KeyStocks() {
                                @Override
                                public StockLeft left(final String project, final String purpose) {
                                    return new StockLeft.Count(1);
                                }

                                @Override
                                public EndStock end(final String project, final String purpose) {
                                    return new EndStock.Done();
                                }
                            }),
                    StartsHolds.Held.None::new,
                    new OfferStarts.KeyAsk(PAUSE, clock, (project, offer, on) -> {}),
                    null,
                    takes(work),
                    places,
                    functions);
        }

        /** Gives every rule the modes, and a second agent to choose. */
        private void modes(final String... modes) {
            for (final Map.Entry<String, WorkRule> each :
                    List.copyOf(f.store.work.rules().entrySet())) {
                final WorkRule rule = each.getValue();
                final Map<String, String> models = new LinkedHashMap<>(rule.models());
                models.put("claude", "opus");
                f.store.work =
                        NextStepTest.withRule(
                                f.store.work,
                                each.getKey(),
                                new WorkRule(
                                        rule.from(),
                                        rule.done(),
                                        rule.then(),
                                        rule.blocked(),
                                        rule.per(),
                                        List.of(modes),
                                        rule.order(),
                                        models,
                                        rule.risks(),
                                        rule.result(),
                                        rule.role()));
            }
        }

        /** Estimates each issue, as the release of a plan asks. */
        private void ready() {
            final Board source = f.store.current;
            final Workflow flow = source.workflow();
            f.store.current =
                    new Board(
                            source.revision(),
                            new Workflow(
                                            flow.states(),
                                            flow.phases(),
                                            flow.closed(),
                                            List.of("Building", "Reading", "Review"))
                                    .marked(flow.working(), flow.review()),
                            source.stories(),
                            source.issues().stream().map(Planner::estimated).toList(),
                            source.repositories());
        }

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

        Run work() {
            return Objects.requireNonNull(run.work("ST1"));
        }

        Snapshot snapshot() {
            return f.record.value;
        }

        /** One pass over every offer that waits, as if the person pressed for each. */
        void pass() {
            starts.pass(
                    "project",
                    OfferStarts.waiting(run.snapshot(), f.store.board(), f.store.work, Set.of())
                            .candidates()
                            .stream()
                            .map(
                                    each ->
                                            new OfferStarts.Candidate(
                                                    each.offered(),
                                                    each.rerun(),
                                                    each.run(),
                                                    true,
                                                    null,
                                                    each.plan(),
                                                    each.goesOnIn(),
                                                    each.display()))
                            .toList());
        }

        /** A pass once Porelo may be asked again. */
        void later() {
            now = now.plus(PAUSE);
            pass();
        }

        void started(final String task, final Offer offer) {
            run.report(task, new Report(offer.id(), Event.STARTED, "box", "workstation", null));
        }

        void ended(final String task, final Offer offer, final String branch, final String said) {
            run.report(
                    task,
                    new Report(
                            offer.id(),
                            Event.ENDED,
                            "box",
                            "workstation",
                            new Ended(
                                    "2026-01-01T00:00:00Z",
                                    true,
                                    "",
                                    said,
                                    0,
                                    List.of(landing(branch)))));
        }

        /** The one offer that waits. */
        Offer offered() {
            final List<Offer> offers = offers();
            assertThat(offers).as("one offer waits").hasSize(1);
            return offers.getFirst();
        }

        List<Offer> offers() {
            return work().offers().stream().filter(o -> o.status().equals("OFFERED")).toList();
        }

        void order(final String... issues) {
            orderIn("UNATTENDED", issues);
        }

        void orderIn(final String mode, final String... issues) {
            run.order(
                    "ST1",
                    "Building",
                    new WorkOrder.Decision(
                            mode,
                            Basis.of(f.store.board()),
                            null,
                            "",
                            2,
                            null,
                            issues.length == 0 ? null : List.of(issues),
                            null));
        }

        NextStep.Progress issue(final String id) {
            return Objects.requireNonNull(work().issues().get(id));
        }

        /** Whether a save of the run is on its way to the board, so nothing else writes it. */
        void saving(final boolean is) {
            final Run at = work();
            final Draft draft = new Draft(at);
            draft.pending =
                    is
                            ? new org.fuin.porelo.planner.core.work.PendingSave(
                                    "another save", List.of("AA2"))
                            : null;
            f.record.value = withRun(snapshot(), draft.freeze()).withBuilds(snapshot().builds());
        }

        /** The address of the pull request kept with the issue's last build. */
        void address(final String issue) {
            final Map<String, IssueBuild> builds = new LinkedHashMap<>(snapshot().builds());
            builds.put(issue, Objects.requireNonNull(builds.get(issue)).at(ADDRESS));
            f.record.value = snapshot().withBuilds(builds);
        }
    }

    private static OfferTakes takes(final WorkRun run) {
        return new OfferTakes() {
            @Override
            public Take take(final String project, final String offer) {
                return run.take(offer);
            }

            @Override
            public boolean sent(
                    final String project,
                    final String offer,
                    final java.time.@Nullable Instant releaseEnd) {
                return run.startSent(offer, releaseEnd);
            }

            @Override
            public boolean unsent(final String project, final String offer) {
                return run.startUnsent(offer);
            }

            @Override
            public void owe(final String project, final String offer) {
                run.oweTake(offer);
            }
        };
    }

    /** AA1 built by task on the branch given and sent to its rework, whose offer waits. */
    private static Planner reworking(final Way way, final String branch) {
        final Planner p = new Planner(new Fixture());
        if (way == Way.PLAN) {
            final PlanReleases.Draft draft =
                    p.run.releases()
                            .create(new Scope(List.of(new Scope.Entry("AA1", "ST1"))), "project");
            p.run.releases()
                    .release(
                            Objects.requireNonNull(p.run.plans(draft.plan().id())),
                            draft.plan().revision(),
                            new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                    draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                            "project");
        } else {
            p.order();
        }
        final Offer build = p.offered();
        p.started("task", build);
        p.ended("task", build, branch, "Built");
        final Offer reader = p.offered();
        p.started("reader", reader);
        p.ended("reader", reader, branch, way == Way.REVIEW ? "Findings:\n" : BLOCKING);
        if (way == Way.CHOICE) {
            chooses(p, "AA1");
        } else if (way == Way.REVIEW) {
            p.f.store.current = moved(p.f.store.current, "AA1", "Backlog");
            p.order();
        }
        return p;
    }

    /** AA1 built by task, read and moved back from Review, before the person starts it again. */
    private static Planner back() {
        final Planner p = new Planner(new Fixture());
        p.order();
        final Offer build = p.offered();
        p.started("task", build);
        p.ended("task", build, "porelo/task", "Built");
        final Offer reader = p.offered();
        p.started("reader", reader);
        p.ended("reader", reader, "porelo/task", "Findings:\n");
        p.f.store.current = moved(p.f.store.current, "AA1", "Backlog");
        return p;
    }

    /** What Porelo says of the pull request of task, and whether the rework goes on in task. */
    enum Said {
        OPEN(true, p -> p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS))),
        NONE_KNOWN(true, p -> {}),
        OPEN_BUT_THE_TASK_GONE(
                false,
                p -> {
                    p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
                    p.porelo.live.clear();
                }),
        ANOTHERS_COMMIT(
                false,
                p -> {
                    p.address("AA1");
                    p.porelo.own.put("task", refusal("HeadNotInGate", null));
                }),
        MERGED(false, p -> p.porelo.own.put("task", says(ReviewOpen.Decision.MERGED))),
        CLOSED(false, p -> p.porelo.own.put("task", says(ReviewOpen.Decision.CLOSED))),
        UNREADABLE(false, p -> p.porelo.own.put("task", refusal("PlaceUnreadable", "ForgeSilent"))),
        NO_LIST_OF_TASKS(false, p -> p.porelo.unlisted = true);

        final boolean goesOn;
        final java.util.function.Consumer<Planner> at;

        Said(final boolean goesOn, final java.util.function.Consumer<Planner> at) {
            this.goesOn = goesOn;
            this.at = at;
        }
    }

    @ParameterizedTest
    @EnumSource(Said.class)
    void beforeTheOrderItNamesTheTaskTheStartThenGoesOnIn(final Said said) {
        // Harm: the person certifies a task the rework does not go on in, or the one it goes on in
        // is not named and its start is refused since its certificate ended.
        final Planner p = back();
        said.at.accept(p);
        final Snapshot before = p.snapshot();

        assertThat(p.places.goesOnIn("ST1", "alpha", List.of("AA1")))
                .as("the task named before the order")
                .isEqualTo(said.goesOn ? List.of("task") : List.of());
        assertThat(p.snapshot()).as("nothing is written").isSameAs(before);

        p.order();
        p.pass();
        assertThat(p.calls.stream().map(PoreloStarts.Offer::rerun).filter("task"::equals).toList())
                .as("the task its start then goes on in")
                .isEqualTo(said.goesOn ? List.of("task") : List.of());
    }

    @Test
    void noTaskIsNamedForAStartThatLeavesTheWorkBehind() {
        // Harm: the person was told their next start begins from main, and certifies the old task.
        final Planner p = picked(new NextStep.Settings("UNATTENDED", "claude", "opus"), true);
        p.later();
        asksAboutItsPullRequest(p, "OTHER_CHOICE");

        assertThat(p.places.goesOnIn("ST1", "alpha", List.of("AA1")))
                .as("a start anew goes on in no task")
                .isEmpty();
    }

    /** AA1 and AA2, each built last by a task of its own in the repository. */
    private static Planner twoBuilds(final String repository) {
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : List.of("AA1", "AA2")) {
            p.porelo.live.add("task-" + issue);
            builds.put(
                    issue,
                    new IssueBuild(
                            java.util.UUID.randomUUID().toString(),
                            "task-" + issue,
                            repository,
                            List.of(landing("feature/" + issue)),
                            null,
                            false));
        }
        f.record.value = f.record.value.withBuilds(builds);
        return p;
    }

    @Test
    void eachTaskThatBuiltOneOfTheIssuesIsNamed() {
        // Harm: one of two reworks of a press is refused since nobody certified its task.
        final Planner p = twoBuilds("alpha");

        assertThat(p.places.goesOnIn("ST1", "alpha", List.of("AA1", "AA2")))
                .as("the task of each issue")
                .containsExactly("task-AA1", "task-AA2");
    }

    @Test
    void whereOneAnswerIsMissingNoTaskIsNamed() {
        // Harm: a part of an answer is taken for the whole of it.
        final Planner p = twoBuilds("alpha");
        p.porelo.own.put("task-AA2", refusal("PlaceUnreadable", "ForgeSilent"));

        assertThat(p.places.goesOnIn("ST1", "alpha", List.of("AA1", "AA2")))
                .as("no task while one is not known")
                .isEmpty();
    }

    @Test
    void poreloIsNotAskedForIssuesNoTaskBuiltThere() {
        // Harm: every proposal of a first build waits for Porelo, or a task of another repository
        // is certified for it.
        final Planner p = twoBuilds("elsewhere");

        assertThat(p.places.goesOnIn("ST1", "alpha", List.of("AA1", "AA2")))
                .as("no task of this repository")
                .isEmpty();
        assertThat(new Planner(new Fixture()).places.goesOnIn("ST1", "alpha", List.of("AA1")))
                .as("no task of an issue never built")
                .isEmpty();
        assertThat(p.porelo.asked).as("what Porelo was asked").isEmpty();
    }

    private static void chooses(final Planner p, final String issue) {
        p.run.choose(
                "ST1", issue, 1, ReadingCycle.Choice.REWORK, "", Basis.of(p.f.store.board()), null);
    }

    @ParameterizedTest
    @CsvSource({
        "PLAN, porelo/task",
        "PLAN, feature/cart",
        "CHOICE, porelo/task",
        "CHOICE, feature/cart",
        "REVIEW, porelo/task",
        "REVIEW, feature/cart"
    })
    void whileItsPullRequestIsOpenTheSameTaskGoesOnThere(final Way way, final String branch) {
        // Harm: the rework opens a second pull request beside the open one and is built on a main
        // that lacks the work it corrects.
        final Planner p = reworking(way, branch);
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        final String rework = p.offered().id();

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that built it").isEqualTo("task");
        assertThat(p.calls.getFirst().order().place())
                .as("at its own pull request")
                .isEqualTo(RunPlace.own());
        assertThat(p.calls.getFirst().certifiedAhead())
                .as("no key, since Porelo refuses one for a task that stands")
                .isNull();
        p.started("task", offerOf(p.work(), rework));
        assertThat(offerOf(p.work(), rework).status())
                .as("the started task binds to the rework")
                .isEqualTo("STARTED");
        assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).pullRequest())
                .as("the address kept with the build")
                .isEqualTo(ADDRESS);
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void onceItsPullRequestIsMergedANewTaskStartsFromMain(final Way way) {
        // Harm: the rework is pushed to a merged branch, where nobody takes it.
        final Planner p = reworking(way, "feature/cart");
        p.address("AA1");
        p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        final String rework = p.offered().id();

        p.pass();

        assertThat(p.porelo.asked)
                .as("asked by the task, then by the address")
                .containsExactly("own task", ADDRESS);
        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().place()).as("from main").isNull();
        final Offer started = offerOf(p.work(), rework);
        p.started("task-2", started);
        p.ended("task-2", started, "feature/cart-2", "Reworked");
        assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).task())
                .as("the new task holds the issue's work")
                .isEqualTo("task-2");
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void whereItsPullRequestIsClosedNothingStartsAndThePersonIsAsked(final Way way) {
        // Harm: work the person closed is built on again, or silently dropped for a new start.
        final Planner p = reworking(way, "feature/cart");
        p.address("AA1");
        p.porelo.byAddress = says(ReviewOpen.Decision.CLOSED);

        p.pass();
        p.later();

        assertThat(p.calls).as("no start").isEmpty();
        asksAboutItsPullRequest(p, "CLOSED");
    }

    @ParameterizedTest
    @ValueSource(strings = {"NoSuchPullRequest", "UnknownForge"})
    void whereNobodyCanTellWhatBecameOfItNothingStartsAndThePersonIsAsked(final String refusal) {
        // Harm: a pull request that may be open is taken as merged, so a second one opens.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.address("AA1");
        p.porelo.byAddress = refusal(refusal, null);

        p.pass();

        assertThat(p.calls).as("no start").isEmpty();
        asksAboutItsPullRequest(p, "UNKNOWN");
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void withNoPullRequestKnownTheStandingTaskGoesOnByItself(final Way way) {
        // Harm: where an approval only pushes the branch, every rework stops and asks the person,
        // whose start then begins from a main that lacks the work.
        final Planner p = reworking(way, "porelo/task");
        final String rework = p.offered().id();

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that built it").isEqualTo("task");
        assertThat(p.calls.getFirst().order().place())
                .as("no place, since Porelo refuses a pull request that is not there")
                .isNull();
        assertThat(p.calls.getFirst().conversation()).as("it keeps its chat").isNull();
        assertThat(p.calls.getFirst().certifiedAhead()).as("it keeps its key").isNull();
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
        p.started("task", offerOf(p.work(), rework));
        assertThat(offerOf(p.work(), rework).status())
                .as("the started task binds to the rework")
                .isEqualTo("STARTED");
        p.ended("task", offerOf(p.work(), rework), "porelo/task", "Reworked");
        assertThat(p.offered().binding().reading()).as("it is read again").isTrue();
    }

    private static TaskRecord recorded(final String key, final @Nullable Instant ended) {
        return new TaskRecord(
                "box",
                "task",
                "project",
                null,
                List.of(),
                Instant.parse("2025-12-31T23:00:00Z"),
                ended,
                ended == null ? null : TaskRecord.End.DONE,
                List.of(),
                key);
    }

    private static @Nullable String worksFor(final Planner p, final TaskRecord record) {
        return TaskRuns.last(p.snapshot(), List.of(record)).getFirst().callerKey();
    }

    @Test
    void aTaskThatRunsAgainWorksForItsReworkThoughPoreloKeepsItsFirstKey() {
        // Harm: the planner never sees the rework start or end, so the issue waits for ever; or it
        // takes the end of the build for that of the rework.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        final String build = p.work().offers().getFirst().id();
        final String rework = p.offered().id();
        final Instant built = Instant.parse("2026-01-01T00:00:00Z");
        final TaskRecord standing = recorded(build, built);
        final TaskRecord running = recorded(build, null);
        final TaskRecord again = recorded(build, built.plusSeconds(60));

        assertThat(worksFor(p, again)).as("before its start was sent").isEqualTo(build);
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        assertThat(worksFor(p, standing)).as("the end the build had").isEqualTo(build);
        assertThat(worksFor(p, running)).as("a run that goes on").isEqualTo(rework);
        assertThat(worksFor(p, again)).as("a run that ended since").isEqualTo(rework);

        p.started("task", offerOf(p.work(), rework));
        assertThat(worksFor(p, running)).as("once it is bound").isEqualTo(rework);
        p.ended("task", offerOf(p.work(), rework), "porelo/task", "Reworked");
        assertThat(worksFor(p, again)).as("once it ended").isEqualTo(rework);
    }

    @Test
    void aNewTaskCarriesItsNameAndOneThatRunsAgainKeepsTheNameItHas() {
        // Harm: a person cannot tell the tasks apart, or the name of a task changes while it
        // stands.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.pass();
        final PoreloStarts.Offer again = p.calls.getLast();
        assertThat(again.rerun()).as("the standing task").isNotNull();
        assertThat(again.display()).as("its rework").isNull();

        assertThat(
                        OfferStarts.waiting(
                                        p.run.snapshot(),
                                        p.f.store.board(),
                                        p.f.store.work,
                                        Set.of())
                                .candidates())
                .singleElement()
                .satisfies(
                        each ->
                                assertThat(each.display())
                                        .as("a task made anew for it")
                                        .isEqualTo("Reworking · AA1 · alpha"));
    }

    @Test
    void aRunTheRestartOfTheMachineEndedIsNotTakenForTheReworkAfterIt() {
        // Harm: the rework is shown as failed before it ever ran.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        final String build = p.work().offers().getFirst().id();
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        final TaskRecord gone =
                recorded(build, null).withRestart(TaskRecord.AfterRestart.NOT_BACK, "gone");

        assertThat(worksFor(p, gone)).as("the run before").isEqualTo(build);
    }

    @Test
    void aReworkGivenUpWhileItStartsIsStillFoundByItsRun() {
        // Harm: the person stops the work, and the rework Porelo began meanwhile runs on.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        final String build = p.work().offers().getFirst().id();
        final Offer rework = p.offered();
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        p.run.stop("ST1");

        assertThat(worksFor(p, recorded(build, null))).as("the one to stop").isEqualTo(rework.id());
    }

    /**
     * The rework of a stopped reading with what the person picked, at an open pull request or none.
     */
    private static Planner picked(final NextStep.Settings settings, final boolean open) {
        final Planner p = new Planner(new Fixture());
        stoppedReading(p, settings, open);
        return p;
    }

    private static void stoppedReading(
            final Planner p, final NextStep.Settings settings, final boolean open) {
        p.order();
        final Offer build = p.offered();
        p.started("task", build);
        p.ended("task", build, "porelo/task", "Built");
        final Offer reader = p.offered();
        p.started("reader", reader);
        p.ended("reader", reader, "porelo/task", BLOCKING);
        if (open) {
            p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        }
        p.run.choose(
                "ST1",
                "AA1",
                1,
                ReadingCycle.Choice.REWORK,
                "",
                Basis.of(p.f.store.board()),
                settings);
        p.pass();
    }

    @ParameterizedTest
    @CsvSource({
        "AGENT, codex, model, true, to run attended",
        "AGENT, codex, model, false, to run attended",
        "UNATTENDED, claude, opus, true, the agent claude with the model opus",
        "UNATTENDED, claude, opus, false, the agent claude with the model opus"
    })
    void aChoiceItsTaskCannotChangeToAsksThePersonAndIsCarriedOutByTheirStart(
            final String mode,
            final String agent,
            final String model,
            final boolean open,
            final String words) {
        // Harm: the person picks another agent or to attend the rework, and the old task goes on
        // with its own without a word; or their work is left behind without one.
        final Planner p = picked(new NextStep.Settings(mode, agent, model), open);
        p.later();

        assertThat(p.calls).as("nothing starts by itself").isEmpty();
        asksAboutItsPullRequest(p, "OTHER_CHOICE");
        assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                .contains(words, "task task", "without the work already built");
        assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).task())
                .as("the work built stays known")
                .isEqualTo("task");

        startsAgain(p, mode);
        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().mode()).as("as chosen").isEqualTo(mode);
        assertThat(p.calls.getFirst().order().place()).as("from main").isNull();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void whatTheDialogShowsFirstGoesOnInItsTaskWithoutAQuestion(final boolean open) {
        // Harm: every rework a person sends asks them again, though they chose nothing.
        final Planner p = picked(new NextStep.Settings("UNATTENDED", "codex", "model"), open);

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that built it").isEqualTo("task");
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
    }

    /** Offers another first agent at the highest risk, as the rules may. */
    private static void harmTakesClaudeFirst(final Planner p) {
        for (final Map.Entry<String, WorkRule> each :
                List.copyOf(p.f.store.work.rules().entrySet())) {
            final WorkRule rule = each.getValue();
            final Map<String, String> models = new LinkedHashMap<>();
            models.put("claude", "opus");
            models.put("codex", "model");
            p.f.store.work =
                    NextStepTest.withRule(
                            p.f.store.work,
                            each.getKey(),
                            new WorkRule(
                                    rule.from(),
                                    rule.done(),
                                    rule.then(),
                                    rule.blocked(),
                                    rule.per(),
                                    rule.modes(),
                                    rule.order(),
                                    rule.models(),
                                    Map.of(
                                            org.fuin.porelo.planner.store.Risk.HARM,
                                            new WorkRule.ForRisk(models, null)),
                                    rule.result(),
                                    rule.role()));
        }
    }

    private static Issue ofHarm(final Issue issue) {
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
                org.fuin.porelo.planner.store.Risk.HARM,
                issue.estimate(),
                issue.minutes(),
                issue.priority(),
                issue.warnings(),
                issue.waitsOn(),
                issue.version(),
                issue.labels(),
                issue.stateSince(),
                issue.created());
    }

    private static void harmful(final Planner p, final String id) {
        final Board source = p.f.store.current;
        p.f.store.current =
                new Board(
                        source.revision(),
                        source.workflow(),
                        source.stories(),
                        source.issues().stream()
                                .map(issue -> issue.id().equals(id) ? ofHarm(issue) : issue)
                                .toList(),
                        source.repositories());
    }

    @Test
    void theFirstAgentOfTheStoppedReadingsDialogIsNoChoiceOfThePerson() {
        // Harm: the dialog shows the rule's first agent whatever the risk, so each rework of an
        // issue of high risk asks the person about a choice they never made.
        final Planner p = new Planner(new Fixture());
        harmTakesClaudeFirst(p);
        harmful(p, "AA1");
        stoppedReading(p, new NextStep.Settings("UNATTENDED", "codex", "model"), true);

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that built it").isEqualTo("task");
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
    }

    @Test
    void oneStartOfIssuesOfTwoRisksAsksNothingOfTheLessRiskyOne() {
        // Harm: the dialog proposes one agent for both, the higher risk's, and the issue of the
        // lower one asks the person why they picked it.
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        harmTakesClaudeFirst(p);
        harmful(p, "AA2");
        p.porelo.live.add("task-AA1");
        p.porelo.live.add("task-AA2");
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : List.of("AA1", "AA2")) {
            builds.put(
                    issue,
                    new IssueBuild(
                            java.util.UUID.randomUUID().toString(),
                            "task-" + issue,
                            "alpha",
                            List.of(landing("feature/" + issue)),
                            null,
                            false));
        }
        f.record.value = f.record.value.withBuilds(builds);

        p.order();
        assertThat(p.offers())
                .as("both carry the proposed agent")
                .extracting(offer -> offer.arguments().agent())
                .containsExactly("claude", "claude");
        p.later();

        assertThat(p.calls)
                .as("each goes on in its task")
                .extracting(PoreloStarts.Offer::rerun)
                .contains("task-AA1");
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
    }

    @Test
    void aStartAnewBeginsFromMainThoughTheOldTaskIsRemovedMeanwhile() {
        // Harm: the person was told their start begins from main, removes the old task, and the
        // start waits for that task's pull request for ever.
        final Planner p = picked(new NextStep.Settings("UNATTENDED", "claude", "opus"), true);
        p.later();
        asksAboutItsPullRequest(p, "OTHER_CHOICE");
        p.porelo.live.clear();

        startsAgain(p, "UNATTENDED");
        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().place()).as("from main").isNull();
    }

    private static Report lands(final Offer offer, final String commit) {
        return new Report(
                offer.id(),
                Event.LANDED,
                "box",
                "workstation",
                null,
                List.of(
                        new NextStep.Landing(
                                "feature/cart",
                                "refs/landed/task/feature/cart",
                                "origin/landed/task/feature/cart",
                                commit)));
    }

    /** A build whose push waits with an open point, and the rework offered for it. */
    private static Planner pointAtTheWaitingPush() {
        final Planner p = new Planner(new Fixture());
        p.order();
        final Offer build = p.offered();
        p.started("task", build);
        unpushedEnd(p, build, "Built");
        assertThat(
                        p.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(
                                        RunPlace.gate(null, "task"),
                                        "task",
                                        answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("the point sends it back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        return p;
    }

    /** An end whose push, if any, still waits at the gate. */
    private static void unpushedEnd(final Planner p, final Offer offer, final String said) {
        p.run.report(
                "task", new Report(offer.id(), Event.ENDED, "box", "workstation", unlanded(said)));
    }

    private static List<Offer> readers(final Planner p) {
        return p.work().offers().stream().filter(o -> o.binding().reading()).toList();
    }

    private static final String FIRST = "a".repeat(40);

    private static final String SECOND = "b".repeat(40);

    @Test
    void aPushApprovedThoughItsPointIsReworkedIsReadOnceTheReworkLanded() {
        // Harm: a reader runs beside the rework and moves the issue to Review, the rework's commit
        // read by nobody; or the next rework of the task takes it for its own.
        final Planner p = pointAtTheWaitingPush();
        final Offer build = p.work().offers().getFirst();
        final Offer rework = p.offered();

        p.run.report("task", lands(build, FIRST));
        assertThat(readers(p)).as("the rework changes that work").isEmpty();

        p.started("task", rework);
        unpushedEnd(p, rework, "Reworked");
        p.run.report("task", lands(rework, SECOND));

        assertThat(WorkRun.landed(p.snapshot(), rework))
                .as("no later run takes one for its own")
                .contains(FIRST, SECOND);
        assertThat(p.offered().arguments().prompt())
                .as("the one reader reads the newest work")
                .contains(SECOND)
                .doesNotContain(FIRST);
    }

    /** The rework of a waiting push that ended finished with so many commits left unpushed. */
    private static Planner reworkLeft(final int unpushed, final List<NextStep.Landing> landed) {
        final Planner p = pointAtTheWaitingPush();
        final Offer rework = p.offered();
        p.started("task", rework);
        p.run.report(
                "task",
                new Report(
                        rework.id(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended("2026-01-01T00:00:00Z", true, "", "Reworked", unpushed, landed)));
        return p;
    }

    @Test
    void aReworkWhoseUnpushedWorkAPersonPushedGoesOnAsAfterAFinishedOne() {
        // Harm: the work landed, yet the story stands at the person for ever and nobody reads it.
        final Planner p = reworkLeft(1, List.of());
        final Offer rework = p.work().offers().get(1);
        assertThat(p.issue("AA1").reason()).as("the work left behind asks").isEqualTo("UNPUSHED");
        assertThat(readers(p)).as("nobody reads what has not arrived").isEmpty();

        p.run.landedAfterAll("task", arrived(rework, SECOND));

        final Planner finished =
                reworkLeft(0, Objects.requireNonNull(lands(rework, SECOND).landed()));
        assertThat(p.f.store.board().issue("AA1").orElseThrow().state())
                .as("where a finished rework takes the issue")
                .isEqualTo(finished.f.store.board().issue("AA1").orElseThrow().state());
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked any more").isFalse();
        assertThat(readers(p)).as("the one next reading").hasSize(1);
        assertThat(p.offered().arguments().prompt())
                .as("it reads the work that landed")
                .contains(SECOND);
        assertThatThrownBy(() -> p.run.landedAfterAll("task", arrived(rework, SECOND)))
                .as("the same landing starts no second reading")
                .isInstanceOf(WorkRefusal.class);
    }

    /** The end as it reads once all a task had left landed. */
    private static Report arrived(final Offer offer, final String commit) {
        return new Report(
                offer.id(),
                Event.ENDED,
                "box",
                "workstation",
                new Ended(
                        "2026-01-01T00:00:00Z",
                        true,
                        "",
                        "Reworked",
                        0,
                        lands(offer, commit).landed()));
    }

    private static TaskRecord landedRecord(
            final Planner p, final Offer last, final TaskRecord.@Nullable End end) {
        return new TaskRecord(
                        "box",
                        "task",
                        "project",
                        null,
                        List.of(),
                        Instant.parse("2025-12-31T23:00:00Z"),
                        end == null ? null : p.now,
                        end,
                        List.of(),
                        last.id())
                .withClosing(
                        new TaskRecord.Closing(
                                null, Objects.requireNonNull(lands(last, FIRST).landed())));
    }

    @Test
    void aPushApprovedWhileItsTaskRunsAgainOrAfterThatFailedIsOfTheRunThatMadeIt() {
        // Harm: the landing counts for the rework, whose own push nobody approved, or for nobody.
        final Planner p = pointAtTheWaitingPush();
        final Offer build = p.work().offers().getFirst();
        final Offer rework = p.offered();
        p.started("task", rework);

        for (final TaskRecord.End end : java.util.Arrays.asList(null, TaskRecord.End.FAILED)) {
            assertThat(TaskRuns.landedBefore(p.snapshot(), landedRecord(p, rework, end)))
                    .as("the rework's end is " + end)
                    .isEqualTo(new TaskRuns.Landed(build.id(), lands(build, FIRST).landed()));
        }
        assertThat(
                        TaskRuns.landedBefore(
                                p.snapshot(), landedRecord(p, rework, TaskRecord.End.DONE)))
                .as("a rework that ended done may have landed itself")
                .isNull();

        p.run.report("task", lands(build, FIRST));
        assertThat(TaskRuns.landedBefore(p.snapshot(), landedRecord(p, rework, null)))
                .as("told once")
                .isNull();
    }

    @Test
    void aPushApprovedAfterTheRunWasStoppedIsKeptAndStartsNothing() {
        // Harm: the landing is refused and asked for again without end, which slows every other
        // task of the project.
        final Planner p = new Planner(new Fixture());
        p.order();
        final Offer build = p.offered();
        p.started("task", build);
        unpushedEnd(p, build, "Built");
        p.run.stop("ST1");

        p.run.report("task", lands(build, FIRST));

        assertThat(WorkRun.landed(p.snapshot(), build)).contains(FIRST);
        assertThat(p.offers()).as("nothing is offered").isEmpty();
    }

    @Test
    void aReworkThatPushedNothingAsksThePerson() {
        // Harm: its agent sees nothing to change, and the issue waits for a landing that never
        // comes while nobody is asked.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        final Offer rework = p.offered();
        p.pass();
        p.started("task", rework);
        unpushedEnd(p, rework, "Nothing to change");
        final PlaceRead approved =
                new PlaceRead.Forwarded(
                        RunPlace.gate(null, "task"),
                        "task",
                        new ReviewOpen(
                                COMMIT,
                                ReviewOpen.Decision.APPROVED,
                                COMMIT,
                                "porelo/task",
                                p.now,
                                List.of(),
                                0,
                                0,
                                true,
                                null,
                                "v1"),
                        null);

        assertThat(p.run.placeRead("ST1", "AA1", approved))
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(p.issue("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(p.f.told)
                .as("says why")
                .anyMatch(line -> line.contains("handed in no new work to read"));
        assertThat(p.run.placeRead("ST1", "AA1", approved))
                .as("asked once")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
    }

    /** The gate's answer once the person approved the push of the commit given. */
    private static PlaceRead approved(final Planner p, final String commit) {
        return new PlaceRead.Forwarded(
                RunPlace.gate(null, "task"),
                "task",
                new ReviewOpen(
                        commit,
                        ReviewOpen.Decision.APPROVED,
                        commit,
                        "porelo/task",
                        p.now,
                        List.of(),
                        0,
                        0,
                        true,
                        null,
                        "approved " + commit),
                null);
    }

    /** A rework whose push was approved and landed before it ended, which counts for its build. */
    private static Planner approvedWhileReworked() {
        final Planner p = pointAtTheWaitingPush();
        final Offer build = p.work().offers().getFirst();
        final Offer rework = p.offered();
        p.started("task", rework);
        p.run.report("task", lands(build, SECOND));
        unpushedEnd(p, rework, "Reworked");
        return p;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReworksPushApprovedWhileItStillRanIsReadOnceItEnded(final boolean restarted) {
        // Harm: the person approved the rework's work and is asked all the same, as nothing new to
        // read, and no reader ever sees that work.
        final Planner p = approvedWhileReworked();
        if (restarted) {
            p.restarts();
        }

        final WorkRun.PlaceOutcome outcome = p.run.placeRead("ST1", "AA1", approved(p, SECOND));

        assertThat(p.issue("AA1").needsYou()).as("the person is asked").isFalse();
        assertThat(outcome).isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        assertThat(p.offered().binding().reading()).as("a reader waits").isTrue();
        assertThat(p.offered().arguments().prompt()).as("what it reads").contains(SECOND);
        assertThat(state(p, "AA1")).as("not in Review before it is read").isEqualTo("Reading");
        assertThat(p.run.placeRead("ST1", "AA1", approved(p, SECOND)))
                .as("read by one reader")
                .isEqualTo(WorkRun.PlaceOutcome.UNCHANGED);
        assertThat(readers(p)).hasSize(1);
    }

    @Test
    void thatWorkIsReadTooOnceAGateThatCouldNotBeReadAnswersAgain() {
        // Harm: Porelo does not answer one poll, the person is asked, and the ask stays and holds
        // the reading of the approved work for good.
        final Planner p = approvedWhileReworked();
        p.run.placeRead(
                "ST1",
                "AA1",
                new PlaceRead.Unread(RunPlace.gate(null, "task"), "task", "no daemon"));
        assertThat(p.issue("AA1").reason()).isEqualTo(WorkRun.PLACE_UNREADABLE);

        assertThat(p.run.placeRead("ST1", "AA1", approved(p, SECOND)))
                .isEqualTo(WorkRun.PlaceOutcome.READING_OFFERED);
        assertThat(p.issue("AA1").needsYou()).as("the person is asked").isFalse();
        assertThat(p.offered().arguments().prompt()).contains(SECOND);
    }

    @Test
    void aReworkThatPushedNothingAfterThatReadingAsksThePerson() {
        // Harm: the same landed work is read again after every rework without a push, and its
        // findings lead to the next one without end.
        final Planner p = approvedWhileReworked();
        p.run.placeRead("ST1", "AA1", approved(p, SECOND));
        final Offer reader = p.offered();
        p.started("reader", reader);
        unpushedReading(p, reader);
        chooses(p, "AA1");
        final Offer again = p.offered();
        p.pass();
        p.started("task", again);
        unpushedEnd(p, again, "Nothing to change");

        assertThat(p.run.placeRead("ST1", "AA1", approved(p, SECOND)))
                .isEqualTo(WorkRun.PlaceOutcome.NEEDS_YOU);
        assertThat(readers(p)).as("no second reader of the same work").hasSize(1);
    }

    private static void unpushedReading(final Planner p, final Offer reader) {
        p.run.report(
                "reader",
                new Report(reader.id(), Event.ENDED, "box", "workstation", unlanded(BLOCKING)));
    }

    @Test
    void aReworkWhoseOwnPushIsApprovedWaitsForItsLanding() {
        // Harm: the person is asked about a rework whose work lands a moment later.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        final Offer rework = p.offered();
        p.pass();
        p.started("task", rework);
        unpushedEnd(p, rework, "Reworked");

        p.run.placeRead("ST1", "AA1", forwarded("task", null));

        assertThat(p.issue("AA1").reason()).isNotEqualTo("NEXT_STEP_UNAVAILABLE");
    }

    @Test
    void aPullRequestGoneUnderTheStartIsDecidedAnew() {
        // Harm: a pull request closed or merged between the question and the Start ends the rework
        // with a refusal, though its work goes on elsewhere.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, null));
        p.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NoPullRequest", List.of(), "none is open"));
        p.pass();
        p.pass();
        assertThat(p.calls).as("not asked without end").hasSize(1);
        p.porelo.own.clear();
        p.answer = new PoreloStarts.Outcome.Started("box");

        p.later();

        assertThat(p.calls).as("started anew").hasSize(2);
        assertThat(p.calls.getLast().rerun()).as("the task that built it").isEqualTo("task");
        assertThat(p.calls.getLast().order().place()).as("no place").isNull();
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
    }

    @Test
    void aStartThatGotNoAnswerGoesOutAgainAsItWasSent() {
        // Harm: the second try names a pull request that is not there, so Porelo refuses it and the
        // planner forgets that the first one may have made its task.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        p.answer = new PoreloStarts.Outcome.Started("box");

        p.later();

        assertThat(p.calls).as("two tries").hasSize(2);
        assertThat(p.calls.getLast().rerun()).as("the same task").isEqualTo("task");
        assertThat(p.calls.getLast().order().place()).as("no place again").isNull();
    }

    @Test
    void aReworkWhoseAnswerWasLostIsNotStartedTwice() {
        // Harm: Porelo knows no key of a rework to refuse the same start by, so it runs twice.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        p.known = new TaskLookup.Found.Task("box", TaskLookup.State.RUNNING);

        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
    }

    @Test
    void aReworkWhoseAnswerWasLostWaitsWhileNobodyCanTellWhetherItRuns() {
        // Harm: one read of Porelo fails, and the rework runs twice.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        p.known = new TaskLookup.Found.NotReadable();

        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
    }

    @Test
    void withNoPullRequestKnownAndTheTaskGoneThePersonIsAsked() {
        // Harm: the rework starts from a main that lacks the work, and the person is not told.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.live.clear();

        p.pass();

        assertThat(p.calls).as("no start").isEmpty();
        assertThat(p.porelo.asked).as("no address to ask by").containsExactly("own task");
        asksAboutItsPullRequest(p, "UNKNOWN");
        assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                .as("what a start of the person does")
                .contains("begins from main, without the work already built");
    }

    @Test
    void withNoPullRequestKnownAndNoListOfTasksItIsAskedForAgain() {
        // Harm: a list that cannot be read is taken as a task that is gone, so the person is asked.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.unlisted = true;
        p.pass();
        assertThat(p.calls).as("no start").isEmpty();
        waits(p, WorkRun.PLACE_UNREADABLE);

        p.porelo.unlisted = false;
        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that built it").isEqualTo("task");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReworkRefusedForItsTasksEndedCertificateGoesOnInItsTaskOnceThatIsCertified(
            final boolean open) {
        // Harm: the work of the task is left behind for a start from main or a second task.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        if (open) {
            p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        }
        p.answer = refusedSaying("StartFailed", "certification_refused", "its certificate ended");

        p.pass();

        assertThat(p.calls.getLast().rerun())
                .as("only its own task has the work")
                .isEqualTo("task");
        assertThat(p.issue("AA1").reason()).as("asked").isEqualTo(WorkRun.START_REFUSED);
        assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                .as("with Porelo's words")
                .contains("its certificate ended");

        p.answer = new PoreloStarts.Outcome.Started("box");
        // The row of a refused start offers Stop, and the stopped row Start again.
        final String state = p.work().offers().getLast().binding().state();
        p.run.stop("ST1", p.work().id());
        p.run.giveBack();
        p.run.order(
                "ST1",
                state,
                new WorkOrder.Decision(
                        "UNATTENDED",
                        Basis.of(p.f.store.board()),
                        null,
                        "",
                        1,
                        null,
                        List.of("AA1"),
                        null),
                new org.fuin.porelo.planner.core.work.Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1", "STOPPED", p.work().id())));
        p.later();

        assertThat(p.calls).as("the person's start is sent, %s", p.issue("AA1")).hasSize(2);
        assertThat(p.calls.getLast().rerun()).as("it goes on in its task").isEqualTo("task");
    }

    /** The person starts the issue again from its raised row. */
    private static void startsAgain(final Planner p, final String mode) {
        p.run.order(
                "ST1",
                p.work().offers().getLast().binding().state(),
                new WorkOrder.Decision(
                        mode, Basis.of(p.f.store.board()), null, "", 1, null, List.of("AA1"), null),
                new org.fuin.porelo.planner.core.work.Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1", "NEXT_STEP_UNAVAILABLE", p.work().id())));
    }

    private static void asksAboutItsPullRequest(final Planner p, final String became) {
        final NextStep.Progress progress = p.issue("AA1");
        assertThat(progress.needsYou()).as("the person is asked").isTrue();
        assertThat(progress.reason()).as("why").isEqualTo("NEXT_STEP_UNAVAILABLE");
        final StartRefusal why = p.work().offers().getLast().startRefusal();
        assertThat(Objects.requireNonNull(why).parameters())
                .as("what became of it")
                .isEqualTo(Map.of("pullRequest", became));
    }

    @Test
    void thePersonsStartFromTheRaisedRowBeginsAnewFromMain() {
        // Harm: an issue whose pull request was closed can never be worked again.
        final Planner p = reworking(Way.REVIEW, "feature/cart");
        p.address("AA1");
        p.porelo.byAddress = says(ReviewOpen.Decision.CLOSED);
        p.pass();

        p.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(p.f.store.board()),
                        null,
                        "",
                        1,
                        null,
                        List.of("AA1"),
                        null),
                new org.fuin.porelo.planner.core.work.Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1", "NEXT_STEP_UNAVAILABLE", p.work().id())));
        p.later();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().place()).as("from main").isNull();
    }

    @Test
    void anothersCommitHoldsTheReworkWhileThePullRequestsAddressIsNotKnown() {
        // Harm: the rework overwrites somebody else's commit, or opens a second pull request.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", refusal("HeadNotInGate", null));

        p.pass();

        waits(p, "PLACE_CHANGED");

        p.address("AA1");
        p.porelo.own.clear();
        p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        p.later();

        assertThat(p.calls).as("started once merged").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.issue("AA1").needsYou()).as("nothing is asked any more").isFalse();
    }

    @Test
    void aStartRefusedForAnothersCommitIsNotTriedAgainAtThatCommit() {
        // Harm: the planner sends the same refused start for ever, or gives the rework up though
        // the pull request may still be merged.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        p.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NotTheTasksPush", List.of(), "not yours"));

        p.pass();
        p.later();

        assertThat(p.calls).as("sent once").hasSize(1);
        assertThat(p.offered().startRefusal()).as("the offer still waits").isNull();
        assertThat(p.issue("AA1").reason()).as("why").isEqualTo("PLACE_CHANGED");

        p.answer = new PoreloStarts.Outcome.Started("box");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, "a".repeat(40), null));
        p.run.giveBack();
        p.later();

        assertThat(p.calls).as("sent again at another head").hasSize(2);
    }

    @Test
    void aTaskRemovedWhilePoreloIsAskedStartsNothingWithNoAddressKnown() {
        // Harm: a second pull request opens beside the open one, or its build is forgotten.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        p.porelo.live.clear();
        final IssueBuild before = p.snapshot().builds().get("AA1");

        p.pass();

        waits(p, "PLACE_CHANGED");
        assertThat(p.snapshot().builds().get("AA1")).as("the kept build").isEqualTo(before);
    }

    @Test
    void aTaskPoreloDoesNotFindButListsStartsNothing() {
        // Harm: a new task starts beside one that stands, since Porelo could not read its records.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.address("AA1");
        p.porelo.own.put("task", refusal("PlaceUnreadable", "NotInProject"));

        p.pass();

        waits(p, "PLACE_UNREADABLE");
    }

    @Test
    void aRemovedTasksPullRequestThatHasEndedAsksThePersonWhoseStartBeginsFromMain() {
        // Harm: the issue waits for ever on a pull request nobody can read by the removed task.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.address("AA1");
        p.porelo.live.clear();
        p.answer = refused("PlaceUnreadable", "pull_request_ended");

        p.pass();

        assertThat(p.calls).as("one start, refused").hasSize(1);
        asksAboutItsPullRequest(p, "UNKNOWN");
    }

    /** Why an issue's task cannot go on in its open pull request. */
    enum Elsewhere {
        /** The task was removed, so Porelo finds no pull request by its name. */
        GONE,
        /** The task was removed right after Porelo named its open pull request. */
        REMOVED_MEANWHILE,
        /** Somebody else's commit stands on the branch. */
        OTHERS,
        /** The pull request is open, but Porelo names it no more as the task's own. */
        OPEN_BY_ADDRESS,
        /** Porelo cannot say whether it is open; its Start can. */
        UNTOLD;

        void at(final Planner p) {
            p.address("AA1");
            switch (this) {
                case GONE -> p.porelo.live.clear();
                case REMOVED_MEANWHILE -> {
                    p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
                    p.porelo.live.clear();
                }
                case OTHERS -> p.porelo.own.put("task", refusal("HeadNotInGate", null));
                case OPEN_BY_ADDRESS -> p.porelo.byAddress = says(ReviewOpen.Decision.OPEN);
                case UNTOLD -> p.porelo.byAddress = refusal("HeadNotInGate", null);
            }
        }
    }

    private static PoreloStarts.Outcome refused(final String name, final String reason) {
        return refusedSaying(name, reason, "Porelo's words");
    }

    private static PoreloStarts.Outcome refusedSaying(
            final String name, final String reason, final String words) {
        return new PoreloStarts.Outcome.Refused(
                new PoreloStarts.Refusal.Other(
                        name,
                        reason.isEmpty()
                                ? List.of()
                                : List.of(new PoreloStarts.Parameter("reason", reason)),
                        words));
    }

    /** The last start goes on in the pull request as a new task. */
    private static void goesOnInIt(final Planner p) {
        final PoreloStarts.Offer last = p.calls.getLast();
        assertThat(last.goesOnIn()).as("in the open pull request").isEqualTo(ADDRESS);
        assertThat(last.rerun()).as("as a new task").isNull();
        assertThat(last.order().place()).as("with no place beside it").isNull();
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
    }

    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> elsewhere() {
        return java.util.Arrays.stream(Way.values())
                .flatMap(
                        way ->
                                java.util.Arrays.stream(Elsewhere.values())
                                        .map(
                                                each ->
                                                        org.junit.jupiter.params.provider.Arguments
                                                                .of(way, each)));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("elsewhere")
    void whereItsTaskCannotGoOnANewTaskGoesOnInThePullRequest(
            final Way way, final Elsewhere situation) {
        // Harm: the person is asked what the planner can settle, or a second pull request opens.
        final Planner p = reworking(way, "feature/cart");
        situation.at(p);
        p.answer = new PoreloStarts.Outcome.Started("box");
        final String rework = p.offered().id();

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        goesOnInIt(p);
        assertThat(p.calls.getFirst().conversation())
                .as("in no chat, as nobody reviewed what stands there")
                .isNull();
        assertThat(p.calls.getFirst().order().prompt())
                .as("its order names none")
                .doesNotContain("plan's chat");
        p.started("task-2", offerOf(p.work(), rework));
        final IssueBuild build = Objects.requireNonNull(p.snapshot().builds().get("AA1"));
        assertThat(List.of(build.task(), build.offer()))
                .as("the new task is the last build once it started")
                .containsExactly("task-2", rework);
        assertThat(build.pullRequest()).as("the address stays").isEqualTo(ADDRESS);
        assertThat(build.next()).as("no offer is awaited any more").isNull();
    }

    @Test
    void aStartRefusedForAnothersCommitGoesOnInThePullRequestAsANewTask() {
        // Harm: a commit pushed between the decision and the Start stops the rework for a person.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NotTheTasksPush", List.of(), "not yours"));
        p.onCall = () -> p.answer = new PoreloStarts.Outcome.Started("box");

        p.pass();
        p.pass();

        assertThat(p.calls).as("first its own task, then a new one").hasSize(2);
        assertThat(p.calls.getFirst().rerun()).as("its own").isEqualTo("task");
        goesOnInIt(p);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReworkWhoseKeyAFailedStartUsedAsksThePersonAndGoesOnOnceItsBranchIsFree(
            final boolean removed) {
        // Harm: the task is removed while its rework starts, Porelo keeps the key for what is left
        // of that start, and the issue stands for ever with nobody asked.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.removes = removed;
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NotTheTasksPush", List.of(), "not yours"));
        p.onCall =
                () -> {
                    if (p.used.isEmpty()) {
                        p.left = true;
                        p.used = p.calls.getLast().callerKey();
                    }
                    p.answer =
                            new PoreloStarts.Outcome.Refused(
                                    new PoreloStarts.Refusal.CallerKeyUsed(
                                            "task", Instant.EPOCH, true));
                };

        p.pass();
        p.pass();
        p.later();
        p.later();

        assertThat(p.calls).as("its own task, then a new one").hasSizeGreaterThanOrEqualTo(2);
        assertThat(p.calls.getLast().goesOnIn()).as("in the pull request").isEqualTo(ADDRESS);
        assertThat(p.issue("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                .as("what still stands is named where it does")
                .matches(said -> said.contains("it holds work") != removed);
        final int before = p.calls.size();
        p.onCall = () -> {};
        p.answer = new PoreloStarts.Outcome.Started("box");

        // The task itself is gone since it was removed.
        p.porelo.own.clear();
        Elsewhere.GONE.at(p);
        p.f.store.current = moved(p.f.store.current, "AA1", "Backlog");
        p.run.order(
                "ST1",
                "Building",
                new WorkOrder.Decision(
                        "AGENT",
                        Basis.of(p.f.store.board()),
                        null,
                        "",
                        1,
                        null,
                        List.of("AA1"),
                        null),
                new org.fuin.porelo.planner.core.work.Start(
                        null,
                        new org.fuin.porelo.planner.core.work.PassOver(
                                "AA1", "NEXT_STEP_UNAVAILABLE", p.work().id())));
        p.later();

        assertThat(p.calls).as("the person's start goes out once").hasSize(before + 1);
        assertThat(p.calls.getLast().callerKey()).as("by a key of its own").isNotEqualTo(p.used);
        assertThat(p.calls.getLast().goesOnIn()).as("in the pull request").isEqualTo(ADDRESS);
        assertThat(p.issue("AA1").needsYou())
                .as("asked again only while the branch is held")
                .isEqualTo(!removed);
    }

    @ParameterizedTest
    @ValueSource(strings = {"MERGED", "CLOSED", "UNTOLD"})
    void aPullRequestThatEndedUnderTheStartIsDecidedAnewAtOnce(final String became) {
        // Harm: the rework waits for a pull request that is over, or is sent there for ever.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused("StartFailed", "pull_request_ended");
        p.onCall =
                () -> {
                    p.porelo.own.clear();
                    p.porelo.byAddress =
                            became.equals("UNTOLD")
                                    ? refusal("HeadNotInGate", null)
                                    : says(ReviewOpen.Decision.valueOf(became));
                    p.answer = new PoreloStarts.Outcome.Started("box");
                };

        p.pass();

        assertThat(p.calls).as("sent there first").isNotEmpty();
        assertThat(p.calls.getFirst().goesOnIn()).as("sent there first").isEqualTo(ADDRESS);
        if (became.equals("MERGED")) {
            assertThat(p.calls).as("started anew in the same pass").hasSize(2);
            assertThat(p.calls.getLast().goesOnIn()).as("from main").isNull();
            assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).next())
                    .as("no build in the pull request is awaited")
                    .isNull();
        } else {
            assertThat(p.calls).as("no second start").hasSize(1);
            asksAboutItsPullRequest(p, became.equals("CLOSED") ? "CLOSED" : "UNKNOWN");
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPullRequestThatMovedUnderTheStartIsStartedAgainAtTheNextPass(final boolean restarted) {
        // Harm: a push in the same second stops the rework, or a restart before the Start went
        // through forgets where it goes on.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused("StartFailed", "pull_request_moved");

        p.pass();
        assertThat(p.calls).as("once in a pass").hasSize(1);
        if (restarted) {
            p.restarts();
        }
        p.answer = new PoreloStarts.Outcome.Started("box");
        p.pass();

        assertThat(p.calls).as("again at the next pass").hasSize(2);
        goesOnInIt(p);
    }

    @ParameterizedTest
    @CsvSource({"BranchTaken, '', PLACE_CHANGED", "PlaceUnreadable, Unreachable, PLACE_UNREADABLE"})
    void aStartThatCannotGoOnNowWaitsWithTheReasonShown(
            final String name, final String reason, final String shown) {
        // Harm: a forge down for a minute ends the rework, or it waits and nobody sees why.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused(name, reason);

        p.pass();
        p.pass();

        assertThat(p.calls).as("not tried again within the pause").hasSize(1);
        assertThat(p.offered().startRefusal()).as("the offer waits").isNull();
        assertThat(p.issue("AA1").reason()).as("why").isEqualTo(shown);

        p.answer = new PoreloStarts.Outcome.Started("box");
        p.run.giveBack();
        p.later();

        assertThat(p.calls).as("tried again later").hasSize(2);
        goesOnInIt(p);
    }

    @Test
    void aWaitForAPlacePoreloGaveNoWordsForIsLoggedByTheRefusalsName() {
        // Harm: the log's line of the issue ends in nothing, so nobody can tell why it waits.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refusedSaying("BranchTaken", "", "");

        p.pass();

        assertThat(p.f.told)
                .as("the line of the issue that waits")
                .anySatisfy(line -> assertThat(line).contains("AA1", "BranchTaken"));
    }

    @ParameterizedTest
    @CsvSource({
        "StartFailed, wrong_use",
        "StartFailed, host_refused",
        "UnknownForge, ''",
        "NoSuchPullRequest, ''",
        "InvalidParameter, ''"
    })
    void anyOtherRefusalOfAStartInThePullRequestAsksThePersonWithPorelosWords(
            final String name, final String reason) {
        // Harm: the planner sends a start only the person can make possible for ever.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused(name, reason);

        p.pass();
        p.later();

        assertThat(p.calls).as("sent once").hasSize(1);
        assertThat(p.issue("AA1").reason()).as("asked").isEqualTo("START_REFUSED");
        assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                .as("Porelo's words")
                .isEqualTo("Porelo's words");
    }

    @Test
    void twoReworksInOnePullRequestRunOneAfterTheOtherInTheNewTask() {
        // Harm: two new tasks push over each other on one branch.
        final Planner p = twoReworksOfOneTask();
        Elsewhere.OTHERS.at(p);
        p.address("AA2");
        final List<Offer> reworks = p.offers();

        p.pass();
        assertThat(p.calls).as("one in the same pass").hasSize(1);
        p.started("task-2", reworks.getFirst());
        p.later();

        assertThat(p.calls).as("none while the new task works").hasSize(1);
        assertThat(p.snapshot().builds().values())
                .as("the pull request's work is the new task's")
                .extracting(IssueBuild::task)
                .containsOnly("task-2");
    }

    @Test
    void theOtherReworkWaitsThoughItsBuildNamesNoPullRequestYet() {
        // Harm: the address is learned for one issue alone, so the other's rework runs beside the
        // new task on the same branch.
        final Planner p = twoReworksOfOneTask();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.porelo.live.clear();
        final List<Offer> reworks = p.offers();

        p.pass();
        p.started("task-2", reworks.getFirst());
        p.later();

        assertThat(p.calls).as("none while the new task works").hasSize(1);
        assertThat(p.snapshot().builds().values())
                .as("the pull request's work is the new task's")
                .extracting(IssueBuild::task, IssueBuild::pullRequest)
                .containsOnly(org.assertj.core.groups.Tuple.tuple("task-2", ADDRESS));
    }

    @Test
    void aStartInThePullRequestNobodyAnsweredIsSentThereAgain() {
        // Harm: the second try starts from main beside the open pull request, and in the plan's
        // chat.
        final Planner p = reworking(Way.PLAN, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        assertThat(p.calls).as("sent").hasSize(1);

        p.answer = new PoreloStarts.Outcome.Started("box");
        p.later();

        assertThat(p.calls).as("sent again").hasSize(2);
        goesOnInIt(p);
        assertThat(p.calls.getLast().conversation()).as("in no chat").isNull();
        assertThat(p.calls.getLast().order().prompt())
                .as("its order names none")
                .doesNotContain("plan's chat");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStartInThePullRequestSentBeforeARestartIsNeverSentAgain(final boolean readable) {
        // Harm: the planner forgot where it sent the start and sends it again from main.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        p.known = readable ? new TaskLookup.Found.NotFound() : new TaskLookup.Found.NotReadable();
        p.answer = new PoreloStarts.Outcome.Started("box");

        p.restarts();
        p.later();

        assertThat(p.calls).as("sent once").hasSize(1);
        assertThat(p.issue("AA1").needsYou()).as("asked once no task is known").isEqualTo(readable);
    }

    @Test
    void aStartThatFailedWithoutAnAnswerIsSentToThePullRequestAgain() {
        // Harm: a fault while Porelo is called makes the second try start from main.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.onCall =
                () -> {
                    throw new IllegalStateException("echo marker");
                };
        p.pass();

        p.onCall = () -> {};
        p.later();

        assertThat(p.calls).as("sent again").hasSize(2);
        goesOnInIt(p);
    }

    @Test
    void aStartThatWaitsWhileItsRunIsSavedIsDecidedAgainBeforeItIsSent() {
        // Harm: a start that waited for the vault goes out from main beside the open pull request.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked());
        p.onCall = () -> p.saving(true);
        p.pass();
        p.pass();
        assertThat(p.calls).as("nothing is sent while the run is saved").hasSize(1);

        p.onCall = () -> {};
        p.answer = new PoreloStarts.Outcome.Started("box");
        p.saving(false);
        p.pass();
        p.pass();

        assertThat(p.calls).as("sent again").hasSize(2);
        goesOnInIt(p);
    }

    @ParameterizedTest
    @CsvSource({
        "StartFailed, pull_request_ended",
        "StartFailed, pull_request_moved",
        "BranchTaken, ''",
        "StartFailed, host_refused"
    })
    void aRefusalThatCannotBeKeptYetIsKeptBeforeAnythingIsSentAgain(
            final String name, final String reason) {
        // Harm: while another issue of the story is saved, the refused rework is sent again from
        // main beside its open pull request, or what Porelo said is forgotten.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused(name, reason);
        p.onCall = () -> p.saving(true);

        p.pass();
        p.later();

        assertThat(p.calls).as("nothing is sent while the refusal is not kept").hasSize(1);

        p.onCall = () -> {};
        p.answer = new PoreloStarts.Outcome.Started("box");
        if (reason.equals("pull_request_ended")) {
            p.porelo.own.clear();
            p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        }
        p.saving(false);
        p.later();
        p.pass();

        switch (name + " " + reason) {
            case "StartFailed pull_request_ended" -> {
                assertThat(p.calls).as("decided anew").hasSize(2);
                assertThat(p.calls.getLast().goesOnIn()).as("from main").isNull();
            }
            case "StartFailed pull_request_moved" -> {
                assertThat(p.calls).as("sent again").hasSize(2);
                goesOnInIt(p);
            }
            case "BranchTaken " -> {
                assertThat(p.calls).as("waits its time").hasSize(1);
                assertThat(p.issue("AA1").reason()).as("why").isEqualTo("PLACE_CHANGED");
            }
            default -> {
                assertThat(p.calls).as("not sent again").hasSize(1);
                assertThat(p.issue("AA1").reason()).as("asked").isEqualTo("START_REFUSED");
            }
        }
    }

    @Test
    void aRefusalInItsOwnTaskThatCannotBeKeptYetIsKeptBeforeAnythingIsSentAgain() {
        // Harm: while another issue of the story is saved, the planner sends the same refused
        // start again at each pass.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.answer =
                new PoreloStarts.Outcome.Refused(
                        new PoreloStarts.Refusal.Other("NotTheTasksPush", List.of(), "not yours"));
        p.onCall = () -> p.saving(true);

        p.pass();
        p.later();

        assertThat(p.calls).as("nothing is sent while the refusal is not kept").hasSize(1);

        p.onCall = () -> {};
        p.answer = new PoreloStarts.Outcome.Started("box");
        p.saving(false);
        p.later();
        p.pass();

        assertThat(p.calls).as("then in the pull request").hasSize(2);
        goesOnInIt(p);
    }

    @Test
    void aPullRequestThatEndedWhileItsTaskOnlyNamesAnothersCommitAsksThePerson() {
        // Harm: the rework is sent to the ended pull request again and again, and nobody is asked.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused("StartFailed", "pull_request_ended");

        p.pass();
        p.later();

        assertThat(p.calls).as("sent there once").hasSize(1);
        asksAboutItsPullRequest(p, "UNKNOWN");
    }

    @Test
    void thePersonsStartLeavesAPullRequestBehindThatHoldsAnothersCommit() {
        // Harm: the person decided to begin from main, and the planner goes back to the ended pull
        // request.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        final Map<String, IssueBuild> builds = new LinkedHashMap<>(p.snapshot().builds());
        builds.computeIfPresent("AA1", (issue, build) -> build.leftBehind());
        p.f.record.value = p.snapshot().withBuilds(builds);

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().goesOnIn()).as("from main").isNull();
        assertThat(p.calls.getFirst().rerun()).as("as a new task").isNull();
    }

    @Test
    void aReworkOnceMeantForThePullRequestStartsInThePlansChatOnceThatIsMerged() {
        // Harm: the task stands in the plan's chat and its order does not say so.
        final Planner p = reworking(Way.PLAN, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused("StartFailed", "pull_request_moved");
        p.pass();
        assertThat(p.calls.getFirst().order().prompt())
                .as("no chat in the pull request")
                .doesNotContain("plan's chat");

        p.porelo.own.clear();
        p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        p.answer = new PoreloStarts.Outcome.Started("box");
        p.pass();

        assertThat(p.calls).as("then from main").hasSize(2);
        assertThat(p.calls.getLast().conversation()).as("in the plan's chat").isNotNull();
        assertThat(p.calls.getLast().order().prompt())
                .as("which its order names")
                .contains("plan's chat " + p.calls.getLast().conversation());
    }

    @Test
    void whatIsWrittenOfABuildWhilePoreloIsAskedStays() {
        // Harm: the address read meanwhile is lost, so once the task is gone nobody knows the pull
        // request; or a landing is.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put(
                "task",
                () -> {
                    p.address("AA1");
                    return says(ReviewOpen.Decision.OPEN).get();
                });

        p.pass();

        assertThat(p.calls).as("started").hasSize(1);
        assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).pullRequest())
                .as("the address read meanwhile")
                .isEqualTo(ADDRESS);

        final Planner q = reworking(Way.CHOICE, "feature/cart");
        q.address("AA1");
        final NextStep.Landing later =
                new NextStep.Landing(
                        "feature/cart",
                        "refs/porelo/landed/task/b",
                        "origin/landed/task/b",
                        "b".repeat(40));
        q.porelo.own.put(
                "task",
                () -> {
                    final Map<String, IssueBuild> builds =
                            new LinkedHashMap<>(q.snapshot().builds());
                    builds.computeIfPresent(
                            "AA1", (issue, build) -> build.goneOn(build.offer(), List.of(later)));
                    q.f.record.value = q.snapshot().withBuilds(builds);
                    return refusal("HeadNotInGate", null).get();
                });

        q.pass();

        goesOnInIt(q);
        assertThat(Objects.requireNonNull(q.snapshot().builds().get("AA1")).landed())
                .as("the landing written meanwhile")
                .contains(later);
    }

    @Test
    void whatPoreloAnsweredLastStandsWhileTheTakeIsNotGivenBack() {
        // Harm: the window no longer says that the start waits for the vault.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.address("AA1");
        p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        p.answer = new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked());
        final String rework = p.offered().id();
        p.pass();
        p.later();
        assertThat(Objects.requireNonNull(p.offered().claim()).owedBack())
                .as("its take is owed back")
                .isTrue();

        p.pass();

        assertThat(p.starts.result("project", rework))
                .as("why it waits")
                .isInstanceOf(org.fuin.porelo.planner.core.porelo.StartResult.Waiting.class);
    }

    @Test
    void whileItsTakeIsNotGivenBackNothingIsDecided() {
        // Harm: the ask is taken back and Porelo is asked at each pass, though nothing can start.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        Elsewhere.OTHERS.at(p);
        p.answer = refused("BranchTaken", "");
        p.pass();
        final int asked = p.porelo.asked.size();

        p.later();
        p.later();

        assertThat(p.porelo.asked).as("not asked").hasSize(asked);
        assertThat(p.issue("AA1").needsYou()).as("the ask stands").isTrue();
        assertThat(p.issue("AA1").reason()).as("why").isEqualTo("PLACE_CHANGED");
    }

    static java.util.stream.Stream<Supplier<ReviewOpen>> unread() {
        return java.util.stream.Stream.of(
                () -> {
                    throw new TaskRecords.Unanswered("no daemon");
                },
                refusal("PlaceUnreadable", "ForgeUnreachable"),
                () -> incomplete("ForgeUnreachable", ReviewOpen.Decision.OPEN));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("unread")
    void anAnswerThatCannotBeReadIsAskedForAgain(final Supplier<ReviewOpen> answer) {
        // Harm: a forge down for a minute ends the rework, or starts it beside its pull request.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", answer);

        p.pass();
        waits(p, "PLACE_UNREADABLE");
        p.pass();
        assertThat(p.porelo.asked).as("not asked again within the pause").hasSize(1);
        p.run.placesLeft();
        assertThat(p.issue("AA1").needsYou()).as("the ask stands between the tries").isTrue();

        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        p.later();

        assertThat(p.calls).as("started once it is read").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the same task").isEqualTo("task");
        assertThat(p.issue("AA1").needsYou()).as("nothing is asked any more").isFalse();
    }

    /** Nothing started, the offer waits and the person is asked for the reason. */
    private static void waits(final Planner p, final String reason) {
        assertThat(p.calls).as("no start").isEmpty();
        assertThat(p.offered().startRefusal()).as("the offer waits").isNull();
        assertThat(p.issue("AA1").needsYou()).as("the person is asked").isTrue();
        assertThat(p.issue("AA1").reason()).as("why").isEqualTo(reason);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aPullRequestMergedBeforeTheStartIsSentAgainStartsFromMain(final boolean restarted) {
        // Harm: a rework decided for an open pull request is still sent there once it is merged.
        final Planner p = reworking(Way.CHOICE, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.answer = new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked());
        p.pass();
        assertThat(p.calls.getFirst().rerun()).as("first the same task").isEqualTo("task");

        p.porelo.own.clear();
        p.porelo.byAddress = says(ReviewOpen.Decision.MERGED);
        p.answer = new PoreloStarts.Outcome.Started("box");
        if (restarted) {
            p.restarts();
        }
        p.pass();

        assertThat(p.calls).as("sent again").hasSize(2);
        assertThat(p.calls.getLast().rerun()).as("a new task").isNull();
        assertThat(p.calls.getLast().order().place()).as("from main").isNull();
    }

    @Test
    void aRestartBeforeTheStartStillGoesOnInTheSameTask() {
        // Harm: a planner restarted between the reading and its rework forgets the pull request.
        final Planner p = reworking(Way.REVIEW, "feature/cart");
        p.porelo.own.put("task", says(ReviewOpen.Decision.APPROVED));

        p.restarts();
        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the same task").isEqualTo("task");
    }

    /** AA1 and AA2 built by one task, each sent back to a rework of its own. */
    private static Planner twoReworksOfOneTask() {
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        p.order();
        final Offer build = p.offered();
        assertThat(build.binding().issues()).as("one task builds both").hasSize(2);
        p.started("task", build);
        p.ended("task", build, "feature/cart", "Built");
        for (final Offer reader : p.offers()) {
            final String name = "reader-" + reader.binding().issues().getFirst();
            p.started(name, reader);
            p.ended(name, reader, "feature/cart", BLOCKING);
        }
        chooses(p, "AA1");
        chooses(p, "AA2");
        return p;
    }

    @Test
    void twoReworksOfOneTaskRunOneAfterTheOther() {
        // Harm: two runs of one task push over each other in one pull request.
        final Planner p = twoReworksOfOneTask();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        final List<Offer> reworks = p.offers();
        assertThat(reworks).as("two reworks wait").hasSize(2);

        p.pass();
        assertThat(p.calls).as("one in the same pass").hasSize(1);
        p.started("task", reworks.getFirst());
        p.later();
        assertThat(p.calls).as("none while the first works").hasSize(1);
        assertThat(p.issue("AA2").needsYou()).as("nobody is asked to wait").isFalse();

        p.ended("task", reworks.getFirst(), "feature/cart", "Reworked");
        p.porelo.own.clear();
        p.porelo.live.clear();
        p.later();

        assertThat(p.porelo.asked).as("judged anew").last().isEqualTo("own task");
        assertThat(p.calls)
                .as("and not started where it cannot be told")
                .extracting(PoreloStarts.Offer::callerKey)
                .doesNotContain(reworks.getLast().id());
    }

    @Test
    void theSecondReworkOfATaskStartsOnceTheFirstEnded() {
        // Harm: the second issue's rework waits for ever behind the first.
        final Planner p = twoReworksOfOneTask();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        final List<Offer> reworks = p.offers();
        p.pass();
        p.started("task", reworks.getFirst());
        p.ended("task", reworks.getFirst(), "feature/cart", "Reworked");

        p.later();

        assertThat(p.calls).as("the second starts").hasSizeGreaterThanOrEqualTo(2);
        final PoreloStarts.Offer second =
                p.calls.stream()
                        .filter(call -> call.callerKey().equals(reworks.getLast().id()))
                        .findFirst()
                        .orElseThrow();
        assertThat(second.rerun()).as("in the same task").isEqualTo("task");
    }

    @Test
    void whileTwoReworksWaitForOneTaskItsRunIsTheFirstOnes() {
        // Harm: the run of the first rework is taken for the second, which never ran, and the first
        // waits for ever.
        final Planner p = pointsAtThePullRequest();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        final String build = p.work().offers().getFirst().id();
        final List<Offer> reworks = p.offers();
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        assertThat(p.calls)
                .as("one is sent")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactly(reworks.getFirst().id());

        assertThat(worksFor(p, recorded(build, null)))
                .as("the one that was sent")
                .isEqualTo(reworks.getFirst().id());
    }

    @Test
    void issuesBuiltInDifferentTasksAreOfferedApart() {
        // Harm: one rework for both goes on in one pull request, beside the other's open one.
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : List.of("AA1", "AA2")) {
            builds.put(
                    issue,
                    new IssueBuild(
                            java.util.UUID.randomUUID().toString(),
                            "task-" + issue,
                            "alpha",
                            List.of(landing("feature/" + issue)),
                            null,
                            false));
        }
        f.record.value = f.record.value.withBuilds(builds);

        p.order();

        assertThat(p.offers())
                .as("one offer for each")
                .extracting(offer -> offer.binding().issues())
                .containsExactly(List.of("AA1"), List.of("AA2"));
    }

    /** AA1 and AA2 built by one task and sent back by the points at its pull request. */
    private static Planner pointsAtThePullRequest() {
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        p.order();
        final Offer build = p.offered();
        p.started("task", build);
        p.run.report(
                "task",
                new Report(build.id(), Event.ENDED, "box", "workstation", unlanded("Built")));
        for (final String issue : List.of("AA1", "AA2")) {
            assertThat(
                            p.run.placeRead(
                                    "ST1",
                                    issue,
                                    forwarded("task", answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                    .as("the points send %s back", issue)
                    .isEqualTo(WorkRun.PlaceOutcome.REWORK);
        }
        return p;
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNATTENDED", "AGENT"})
    void aReworkAtAPushThatWaitsAtTheGateAsksToo(final String mode) {
        // Harm: a rework its task cannot take is refused at each start, or runs unattended though
        // the person ordered to attend the work.
        final Planner p = new Planner(new Fixture());
        p.orderIn(mode);
        final Offer build = p.offered();
        p.started("task", build);
        p.run.report(
                "task",
                new Report(build.id(), Event.ENDED, "box", "workstation", unlanded("Built")));
        assertThat(
                        p.run.placeRead(
                                "ST1",
                                "AA1",
                                new PlaceRead.Opened(
                                        RunPlace.gate(null, "task"),
                                        "task",
                                        answer(ReviewOpen.Decision.OPEN, 1, 0, 0))))
                .as("the points send it back")
                .isEqualTo(WorkRun.PlaceOutcome.REWORK);

        p.later();

        if (mode.equals("UNATTENDED")) {
            assertThat(p.calls).as("one start").hasSize(1);
            assertThat(p.calls.getFirst().rerun()).as("in its task").isEqualTo("task");
            assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
        } else {
            assertThat(p.calls).as("nothing starts by itself").isEmpty();
            asksAboutItsPullRequest(p, "OTHER_CHOICE");
            assertThat(Objects.requireNonNull(p.work().offers().getLast().startRefusal()).detail())
                    .contains("to run attended", "task task");
        }
    }

    private static String state(final Planner p, final String issue) {
        return p.f.store.board().issue(issue).orElseThrow().state();
    }

    @Test
    void aReworkForThePointsThatCannotGoOnLeavesItsIssueWhereItsWorkWaits() {
        // Harm: the issue stands in the working state while nobody works it, and no Start of the
        // person's takes it from there.
        for (final Supplier<ReviewOpen> answer :
                List.of(
                        says(ReviewOpen.Decision.CLOSED),
                        refusal("UnknownForge", null),
                        refusal("HeadNotInGate", null),
                        refusal("PlaceUnreadable", "ForgeUnreachable"))) {
            final Planner p = pointsAtThePullRequest();
            p.porelo.own.put("task", answer);

            p.pass();
            p.run.giveBack();

            assertThat(p.calls).as("no start").isEmpty();
            assertThat(p.issue("AA1").needsYou()).as("the person is asked").isTrue();
            assertThat(state(p, "AA1")).as("where its work waits").isEqualTo("Reading");
        }
    }

    @Test
    void aReworkForThePointsMovesItsIssueWithItsStart() {
        // Harm: the rework runs while the board shows its issue as waiting for a reading.
        final Planner p = pointsAtThePullRequest();
        p.porelo.own.put("task", refusal("PlaceUnreadable", "ForgeUnreachable"));
        p.pass();
        p.run.giveBack();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));

        p.later();

        assertThat(p.calls).as("one start, as both go on in one task").hasSize(1);
        assertThat(List.of(state(p, "AA1"), state(p, "AA2")))
                .as("the started one alone works")
                .containsExactly("Reworking", "Reading");
    }

    @Test
    void aStartSentBeforeARestartHoldsTheOtherReworkOfItsTask() {
        // Harm: after a restart two runs of one task push over each other in one pull request.
        final Planner p = pointsAtThePullRequest();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        p.answer = new PoreloStarts.Outcome.NoAnswer();
        p.pass();
        assertThat(p.calls).as("one sent, with no answer yet").hasSize(1);

        p.known = new TaskLookup.Found.NotReadable();
        p.restarts();
        p.later();

        assertThat(p.calls).as("the other waits").hasSize(1);
    }

    @Test
    void aStartThatMadeNoTaskDoesNotHoldTheOtherReworkOfItsTask() {
        // Harm: the second rework waits for ever behind one that cannot start, and nobody is told.
        final Planner p = twoReworksOfOneTask();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        p.answer = new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.VaultLocked());

        p.pass();

        assertThat(p.calls)
                .as("both are sent")
                .extracting(PoreloStarts.Offer::callerKey)
                .containsExactlyElementsOf(p.offers().stream().map(Offer::id).toList());
    }

    @Test
    void nothingIsKeptInMemoryForAnOfferThatIsOver() throws ReflectiveOperationException {
        // Harm: a planner that runs for months keeps every rework it ever started in memory.
        final Planner p = twoReworksOfOneTask();
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN));
        final List<Offer> reworks = p.offers();
        p.pass();
        p.started("task", reworks.getFirst());
        p.ended("task", reworks.getFirst(), "feature/cart", "Reworked");

        p.later();

        int maps = 0;
        for (final java.lang.reflect.Field field : ReworkPlaces.class.getDeclaredFields()) {
            field.setAccessible(true);
            final Object kept = field.get(p.places);
            if (kept instanceof Map<?, ?> || kept instanceof Set<?>) {
                maps++;
                assertThat(kept instanceof Map<?, ?> map ? map.keySet() : (Set<?>) kept)
                        .as("%s holds no ended rework", field.getName())
                        .noneMatch(each -> each.equals(reworks.getFirst().id()));
            }
        }
        assertThat(maps).as("what is kept per offer").isPositive();
    }

    @Test
    void aBuildInAnotherRepositoryIsNoTaskToGoOnIn() {
        // Harm: an issue worked in another repository now is started in a task of the old one.
        final Fixture f = new Fixture();
        f.store.current = withSiblingIssue(f.store.current);
        final Planner p = new Planner(f);
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : List.of("AA1", "AA2")) {
            builds.put(
                    issue,
                    new IssueBuild(
                            java.util.UUID.randomUUID().toString(),
                            "task-" + issue,
                            "elsewhere",
                            List.of(landing("feature/" + issue)),
                            null,
                            false));
        }
        f.record.value = f.record.value.withBuilds(builds);

        p.order();
        assertThat(p.offered().binding().issues()).as("built together").hasSize(2);
        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().place()).as("from main").isNull();
    }

    @Test
    void ofTheOffersApartByTheTaskThatBuiltEachOneLeads() {
        // Harm: one issue is worked by two tasks, or several tasks count as the repository's own.
        final Fixture f = new Fixture();
        final Board whole = NextStepTest.board("Backlog", "Backlog");
        final Board sibling = withSiblingIssue(whole);
        final List<Issue> issues = new ArrayList<>(sibling.issues());
        issues.add(whole.issue("AA1.1").orElseThrow());
        f.store.current =
                new Board(
                        sibling.revision(),
                        sibling.workflow(),
                        sibling.stories(),
                        issues,
                        sibling.repositories());
        final Planner p = new Planner(f);
        final Map<String, IssueBuild> builds = new LinkedHashMap<>();
        for (final String issue : List.of("AA1", "AA2")) {
            builds.put(
                    issue,
                    new IssueBuild(
                            java.util.UUID.randomUUID().toString(),
                            "task-" + issue,
                            "alpha",
                            List.of(landing("feature/" + issue)),
                            null,
                            false));
        }
        f.record.value = f.record.value.withBuilds(builds);

        p.order();

        assertThat(p.offers())
                .as("each issue in one offer, the sub-issue never built in one of its own")
                .extracting(offer -> offer.binding().issues())
                .containsExactlyInAnyOrder(List.of("AA1"), List.of("AA1.1"), List.of("AA2"));
        assertThat(p.offers())
                .filteredOn(offer -> offer.arguments().lead())
                .as("the offers that lead")
                .hasSize(1);
    }

    @Test
    void aReworkThatStartsAnewWithoutThePlansChatIsNotSentUntilItIsOffered() {
        // Harm: a rework sent back to its task becomes a new one in the plan's chat; without chats
        // its issue is taken, refused and given back at each period, so it moves on the board.
        final Planner p = reworking(Way.PLAN, "porelo/task");
        p.porelo.own.put("task", says(ReviewOpen.Decision.OPEN, COMMIT, ADDRESS));
        p.answer = new PoreloStarts.Outcome.Refused(new PoreloStarts.Refusal.StartsHeld(List.of()));
        final String rework = p.offered().id();
        p.pass();
        assertThat(p.calls).as("held once, for the task that built it").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).isEqualTo("task");

        p.porelo.own.put("task", says(ReviewOpen.Decision.MERGED));
        p.answer = new PoreloStarts.Outcome.Started("box");
        p.functions.lacks("Messaging");
        final int saves = p.f.store.saves;
        p.pass();
        p.pass();

        assertThat(p.calls).as("no new task is asked for").hasSize(1);
        assertThat(p.f.store.saves).as("no take is written").isEqualTo(saves);
        assertThat(p.starts.result("project", rework))
                .as("it says what it waits for")
                .isEqualTo(
                        new org.fuin.porelo.planner.core.porelo.StartResult.Waiting(
                                List.of("Messaging")));

        p.functions.lacks();
        p.pass();

        assertThat(p.calls).as("once offered it starts").hasSize(2);
        assertThat(p.calls.getLast().rerun()).as("as a new task").isNull();
        assertThat(p.calls.getLast().conversation()).as("in the plan's chat").isNotNull();
    }

    @ParameterizedTest
    @CsvSource({"PLAN, true", "CHOICE, false"})
    void anOrderOfAStoryWhoseRunIsInARunningPlanNeedsThePlansChat(
            final Way way, final boolean refused) {
        // Harm: the new tasks of such an order go into the plan's chat, so without chats the
        // person's findings are written and none of the tasks starts; or a story of no plan is
        // refused for chats it never uses.
        final Planner p = reworking(way, "feature/cart");
        p.run.functions(p.functions);
        p.functions.lacks("Messaging");
        final org.fuin.porelo.planner.core.work.Run only =
                p.run.snapshot().runs().values().iterator().next();

        final org.assertj.core.api.ThrowableAssert.ThrowingCallable order =
                () ->
                        p.run.requireFunctions(
                                "project",
                                "ST1",
                                new org.fuin.porelo.planner.core.work.Start(only.id(), null, null),
                                "Building");

        if (refused) {
            org.assertj.core.api.Assertions.assertThatThrownBy(order)
                    .isInstanceOfSatisfying(
                            WorkRefusal.class,
                            refusal ->
                                    assertThat(refusal.parameters())
                                            .containsEntry("functions", List.of("Messaging")));
        } else {
            org.assertj.core.api.Assertions.assertThatCode(order).doesNotThrowAnyException();
        }
    }

    /**
     * A plan of both issues of the story, worked in one task, or of the first alone, whose task
     * ended, finished or failed, with so many commits it did not push.
     */
    private static Planner left(final boolean both, final boolean finished, final int unpushed) {
        final Planner p = new Planner(both ? twoFree() : new Fixture());
        final PlanReleases.Draft draft =
                p.run.releases()
                        .create(
                                new Scope(
                                        both
                                                ? List.of(
                                                        new Scope.Entry("AA1", "ST1"),
                                                        new Scope.Entry("AA2", "ST1"))
                                                : List.of(new Scope.Entry("AA1", "ST1"))),
                                "project");
        p.run.releases()
                .release(
                        Objects.requireNonNull(p.run.plans(draft.plan().id())),
                        draft.plan().revision(),
                        new org.fuin.porelo.planner.core.plan.PlanDrafts.Given(
                                draft.plan().bounds().end(), draft.plan().bounds().tokens()),
                        "project");
        final Offer build = p.offered();
        assertThat(build.binding().issues()).hasSize(both ? 2 : 1);
        p.started("task", build);
        p.run.report(
                "task",
                new Report(
                        build.id(),
                        Event.ENDED,
                        "box",
                        "workstation",
                        new Ended(
                                "2026-01-01T00:00:00Z",
                                finished,
                                finished ? "" : "The agent stopped",
                                "Built",
                                unpushed,
                                List.of())));
        assertThat(p.issue("AA1").reason())
                .as("the work left behind asks")
                .isEqualTo(finished ? "UNPUSHED" : "FAILED");
        return p;
    }

    private static void returns(final Planner p, final String issue) {
        final String plan = Objects.requireNonNull(p.work().plan());
        p.run.deputy()
                .answer(
                        "project",
                        plan,
                        issue,
                        new DeputyAnswers.Asked(
                                DeputyAnswer.RETURN_TO_WORKING,
                                "It did not push.",
                                p.f.store.board().issue(issue).orElseThrow().version().value(),
                                p.snapshot()
                                        .deputy()
                                        .getOrDefault(
                                                org.fuin.porelo.planner.core.work.DeputyItem.key(
                                                        plan, issue),
                                                org.fuin.porelo.planner.core.work.DeputyItem.NONE)
                                        .mark()),
                        work -> null,
                        DeputyAnswers.Hold.GOES_ON);
    }

    @ParameterizedTest
    @CsvSource({"true,false", "true,true", "false,false", "false,true"})
    void workLeftUnpushedGoesOnInItsOwnTaskOnceItIsReturned(
            final boolean finished, final boolean restarted) {
        // Harm: the commits the task left are lost with it, and the issue is built anew from main.
        final Planner p = left(false, finished, 2);
        returns(p, "AA1");
        if (restarted) {
            p.restarts();
        }
        final String again = p.offered().id();

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("the task that left the work").isEqualTo("task");
        assertThat(p.calls.getFirst().order().place()).as("in its own work").isNull();
        assertThat(p.calls.getFirst().certifiedAhead()).as("no key").isNull();
        assertThat(p.issue("AA1").needsYou()).as("nobody is asked").isFalse();
        p.started("task", offerOf(p.work(), again));
        p.ended("task", offerOf(p.work(), again), "porelo/task", "Pushed");
        assertThat(p.offered().binding().reading()).as("it is read").isTrue();
        assertThat(Objects.requireNonNull(p.snapshot().builds().get("AA1")).landed())
                .as("the build names where it landed at last")
                .hasSize(1);
    }

    @Test
    void aFailedTaskThatLeftNothingIsWorkedAgainByANewTask() {
        // Harm: the planner waits for the task of a failed start that has nothing to go on with.
        final Planner p = left(false, false, 0);
        returns(p, "AA1");

        p.pass();

        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).as("a new task").isNull();
        assertThat(p.calls.getFirst().order().place()).as("from the default branch").isNull();
        assertThat(p.snapshot().builds()).as("no build is kept").doesNotContainKey("AA1");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void whereTheTaskThatLeftTheWorkIsGoneThePersonIsAsked(final boolean finished) {
        // Harm: a new task begins from main without a word, though the work it builds was built.
        final Planner p = left(false, finished, 2);
        returns(p, "AA1");
        p.porelo.live.clear();

        p.pass();

        assertThat(p.calls).as("no start").isEmpty();
        asksAboutItsPullRequest(p, "UNKNOWN");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theIssuesOfOneTaskGoOnInItTogetherOrNotAtAll(final boolean finished) {
        // Harm: one task is started for one of its issues while the work of the other lies in it,
        // or an issue a person took goes on with the other.
        final Planner p = left(true, finished, 2);
        final Board stood = p.f.store.current;
        p.f.store.current =
                changed(
                        stood,
                        "AA2",
                        issue ->
                                new Issue(
                                                issue.id(),
                                                issue.repository(),
                                                issue.title(),
                                                issue.state(),
                                                issue.size(),
                                                issue.blockedBy(),
                                                issue.parent(),
                                                issue.link(),
                                                issue.text(),
                                                org.fuin.porelo.planner.store.Worker.MANUAL,
                                                issue.risk(),
                                                2.0,
                                                issue.minutes(),
                                                issue.priority(),
                                                issue.warnings(),
                                                issue.waitsOn(),
                                                issue.version(),
                                                issue.labels(),
                                                issue.stateSince(),
                                                issue.created())
                                        .withPlan(issue.plan()));
        final Snapshot before = p.snapshot();
        assertThatThrownBy(() -> returns(p, "AA1")).isInstanceOf(WorkRefusal.class);
        assertThat(p.snapshot()).as("nothing is written").isSameAs(before);
        p.f.store.current = stood;

        returns(p, "AA1");

        assertThat(p.offered().binding().issues()).containsExactly("AA1", "AA2");
        assertThat(p.offered().arguments().prompt()).contains("AA1", "AA2");
        assertThat(p.issue("AA2").needsYou()).as("the other asks no more").isFalse();
        p.pass();
        assertThat(p.calls).as("one start").hasSize(1);
        assertThat(p.calls.getFirst().rerun()).isEqualTo("task");
        assertThat(p.calls.getFirst().order().issues()).containsExactly("AA1", "AA2");
    }
}
