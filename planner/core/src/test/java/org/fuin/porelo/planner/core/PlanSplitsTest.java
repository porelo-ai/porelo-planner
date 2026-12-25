package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;
import org.fuin.porelo.planner.core.PlanTest.Planned;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.work.StorySplit;
import org.fuin.porelo.planner.store.CommandQueue.Known;
import org.fuin.porelo.planner.store.EndedSave;
import org.fuin.porelo.planner.store.StoreException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** A plan's assistant splits a story of its plan within what the person allows, and only once. */
class PlanSplitsTest {

    private static final String KEY = "77777777-7777-4777-8777-777777777777";

    private static final Role ASSISTANT =
            new Role(
                    "assistant",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.PLAN));

    /** The planner stops here, as one that is killed does. */
    private static final class Stopped extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** Where the planner stops. */
    enum Stop {
        AFTER_THE_NOTE,
        AFTER_THE_FIRST_ISSUE,
        AFTER_THE_LAST_ISSUE,
        BEFORE_THE_EVENT,
        INSIDE_THE_EVENTS,
        AFTER_THE_EVENT,
        AFTER_THE_JOIN
    }

    private final Planned p = new Planned();

    private final Tracker tracker = new Tracker();

    private final Joins joined = new Joins();

    private PlanSplits splits = restarted();

    /** What the tracker made of each save, by the save's id, as the planner's queue tells it. */
    private final class Tracker implements SplitSaves {

        final Map<String, String> made = new LinkedHashMap<>();
        final Map<String, NewIssue> asked = new HashMap<>();
        final List<String> moved = new ArrayList<>();
        final Set<String> refused = new HashSet<>();
        final Set<String> unanswered = new HashSet<>();
        final Set<String> held = new HashSet<>();

        /** The issues that stand on the board, as a look finds them. */
        final Set<String> standing = new HashSet<>();

        /** Whether an issue is made in its first state and moved after that. */
        boolean moves;

        /** After how many issues the planner stops; below 0 for never. */
        int stopsAfter = -1;

        boolean stopsBeforeMove;

        /** After how many issues the answers are lost; below 0 for never. */
        int unansweredAfter = -1;

        @Override
        public Fate make(final String group, final NewIssue issue) {
            if (stopsAfter == made.size()) {
                throw new Stopped();
            }
            if (refused.contains(issue.title())) {
                return new Fate.Refused("{\"name\":\"NotSavable\"}");
            }
            final String id = "NN" + (made.size() + 1);
            assertThat(made).as("an issue made twice").doesNotContainKey(group);
            made.put(group, id);
            asked.put(id, issue);
            p.f.queue.known.put(group, new Known.Written(List.of(id)));
            if (unanswered.contains(issue.title())
                    || unansweredAfter >= 0 && made.size() > unansweredAfter) {
                p.f.queue.known.put(group, new Known.Waiting());
                return new Fate.Open(true);
            }
            return new Fate.Made(id);
        }

        @Override
        public Fate found(final String group, final NewIssue issue, final Set<String> others) {
            if (held.contains(group)) {
                return new Fate.Open(true);
            }
            return asked.entrySet().stream()
                    .filter(each -> standing.contains(each.getKey()))
                    .filter(each -> !others.contains(each.getKey()))
                    .filter(each -> each.getValue().equals(issue))
                    .<Fate>map(each -> new Fate.Made(each.getKey()))
                    .findFirst()
                    .orElse(new Fate.Refused("{\"name\":\"SaveDropped\"}"));
        }

        @Override
        public Fate placed(final String group, final String issue, final boolean first) {
            if (moves && !moved.contains(issue)) {
                if (stopsBeforeMove) {
                    throw new Stopped();
                }
                moved.add(issue);
            }
            return new Fate.Made(issue);
        }
    }

    /** What takes the issues into the plan. */
    private static final class Joins implements SplitJoins {

        final Set<String> issues = new java.util.LinkedHashSet<>();
        int calls;
        boolean stops;
        boolean stopsAfter;
        @Nullable WorkRefusal refuses;

        @Override
        public void refuseUnlessTakes(final String plan, final String story) {
            if (refuses != null) {
                throw refuses;
            }
        }

        @Override
        public Joined join(final String plan, final String story, final Set<String> joining) {
            if (stops) {
                throw new Stopped();
            }
            calls++;
            issues.addAll(joining);
            if (stopsAfter) {
                throw new Stopped();
            }
            return new Joined(joining, Set.of());
        }
    }

    @BeforeEach
    void aRunningPlanWhoseStoryMayGrowByThreeIssuesAndNinetyMinutes() {
        p.order("ST1");
        allows(new Bounds.StoryBound(3, 90));
    }

    private void allows(final Bounds.StoryBound bound) {
        p.plans()
                .setInputs(
                        p.plan().revision(),
                        new InputsChange(null, null, null, null, null, null, Map.of("ST1", bound)),
                        "project");
    }

    /** The planner started anew over what the one before it left. */
    private PlanSplits restarted() {
        final PlanSplits anew =
                new PlanSplits(
                        id -> Objects.requireNonNull(p.run.plans(id)),
                        p.record,
                        p.f.queue,
                        p.told::add);
        anew.saves(tracker);
        anew.joins(joined);
        return anew;
    }

    /** Starts the planner anew, whose queue knows which saves it never took, and lets it go on. */
    private void resumed() {
        tracker.stopsAfter = -1;
        tracker.stopsBeforeMove = false;
        joined.stops = false;
        joined.stopsAfter = false;
        for (final StorySplit split : p.record.standing().splits().values()) {
            split.parts()
                    .forEach(
                            part ->
                                    p.f.queue.known.putIfAbsent(
                                            part.group(), new Known.NeverTaken()));
        }
        splits = restarted();
        splits.resume();
    }

    private static SplitCall.Issue issue(final String title, final long minutes) {
        return new SplitCall.Issue(title, "It is so.", minutes, "alpha");
    }

    private SplitCall call(final SplitCall.Issue... issues) {
        return new SplitCall("ST1", List.of(issues), "Too big.", p.plan().revision());
    }

    private StorySplit split(final SplitCall call) {
        return split(call, KEY);
    }

    private StorySplit split(final SplitCall call, final String key) {
        final String plan = p.plan().id();
        return splits.split(
                plan,
                call,
                work -> new TaskRole(key, ASSISTANT, null, plan),
                DeputyAnswers.Hold.GOES_ON,
                "project");
    }

    private void refused(final String name, final Map<String, Object> names, final SplitCall call) {
        refused(name, names, call, DeputyAnswers.Hold.GOES_ON);
    }

    private void refused(
            final String name,
            final Map<String, Object> names,
            final SplitCall call,
            final DeputyAnswers.Hold hold) {
        final Map<String, String> before = Map.copyOf(tracker.made);
        final String plan = p.plan().id();
        assertThatThrownBy(
                        () ->
                                splits.split(
                                        plan,
                                        call,
                                        work -> new TaskRole(KEY, ASSISTANT, null, plan),
                                        hold,
                                        "project"))
                .as("the split")
                .isInstanceOfSatisfying(
                        WorkRefusal.class,
                        refusal -> {
                            assertThat(refusal.name()).as("the refusal").isEqualTo(name);
                            assertThat(withoutDetail(refusal)).as("it names").isEqualTo(names);
                        });
        assertThat(tracker.made).as("issues made by a refused split").isEqualTo(before);
        assertThat(splits.pending()).as("a refused split under way").isFalse();
    }

    private static Map<String, Object> withoutDetail(final WorkRefusal refusal) {
        final Map<String, Object> names = new HashMap<>(refusal.parameters());
        names.remove("detail");
        return names;
    }

    private Bounds.StoryUsed used() {
        return p.plan().bounds().usedOf("ST1");
    }

    private static List<@Nullable String> issues(final StorySplit split) {
        final List<@Nullable String> issues = new ArrayList<>();
        split.parts().forEach(part -> issues.add(part.issue()));
        return issues;
    }

    // ---- what a split does ----

    @Test
    void eachIssueIsMadeOnceToldInThePlanWithItsMakerAndCountedThenJoined() {
        // Harm: nobody can tell who made the issues and why, or they count for nothing.
        final long before = p.plan().revision();

        final StorySplit done = split(call(issue("One", 30), issue("Two", 20)));

        assertThat(issues(done)).as("the issues answered").containsExactly("NN1", "NN2");
        final List<PlanEvent> events = p.events(EventKind.ISSUE_CREATED);
        assertThat(events).as("one event for each").hasSize(2);
        assertThat(events).extracting(PlanEvent::subject).as("of").containsExactly("NN1", "NN2");
        assertThat(events.getFirst().maker())
                .as("the maker")
                .isEqualTo(Maker.task("assistant", KEY));
        assertThat(events.getFirst().reason().text()).as("the reason").isEqualTo("Too big.");
        assertThat(done.revision()).as("the last event's").isEqualTo(before + 2);
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(2, 50));
        assertThat(joined.issues).as("joined").containsExactly("NN1", "NN2");
        assertThat(tracker.asked.get("NN1"))
                .as("what the tracker was asked")
                .isEqualTo(new SplitSaves.NewIssue("ST1", "One", "It is so.", "alpha", 30));
    }

    @Test
    void theSavesOfASplitTellNoIssueASecondTime() {
        // Harm: the plan's report counts every issue of a split twice, also after a restart.
        split(call(issue("One", 30)));
        final String group = tracker.made.keySet().iterator().next();
        p.f.queue.saves.ended(
                new EndedSave(
                        1,
                        group,
                        "",
                        p.clock.now.plus(Duration.ofMinutes(1)),
                        Map.of(),
                        Map.of(),
                        Map.of("NN1", "ST1")));

        p.plans().saved();

        assertThat(p.events(EventKind.ISSUE_CREATED)).as("the new issue's events").hasSize(1);
    }

    @Test
    void whatIsPastTheBoundByIssuesOrByMinutesMakesNothingAtAll() {
        // Harm: the assistant makes more than the person allows, or half of a split.
        final Map<String, Object> names =
                Map.of(
                        "story",
                        "ST1",
                        "bound",
                        Map.of("issues", 3L, "minutes", 90L),
                        "used",
                        Map.of("issues", 1L, "minutes", 60L));
        split(call(issue("One", 60)));

        refused("BoundReached", names, call(issue("Two", 31)));
        refused("BoundReached", names, call(issue("A", 1), issue("B", 1), issue("C", 1)));

        assertThat(issues(split(call(issue("Two", 29), issue("Three", 1)))))
                .as("a split right up to the bound")
                .hasSize(2);
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(3, 90));
    }

    @Test
    void aStoryWithoutABoundTakesNothing() {
        // Harm: a story the person never opened to the assistant grows.
        p.plans()
                .setInputs(
                        p.plan().revision(),
                        new InputsChange(null, null, null, null, null, null, Map.of()),
                        "project");

        refused("BoundReached", Map.of("story", "ST1"), call(issue("One", 1)));
    }

    @Test
    void anotherSplitOfThePlanWaitsWhileOneIsUnderWay() {
        // Harm: two splits side by side go past the bound together.
        tracker.unanswered.add("One");
        final StorySplit open = split(call(issue("One", 60)));
        assertThat(open.revision()).as("no revision while an issue is open").isNull();
        assertThat(issues(open)).as("the open issue").containsExactly((String) null);

        assertThatThrownBy(() -> split(call(issue("Two", 60))))
                .as("the second split")
                .isInstanceOfSatisfying(
                        StoreException.Busy.class,
                        busy -> assertThat(busy.subject()).as("it names").isEqualTo("project"));

        assertThat(tracker.made).as("issues made").hasSize(1);
    }

    @Test
    void anIssueOfNoStoryAndAStoryOfNoPlanAreNotSplit() {
        // Harm: the assistant adds to work its plan has nothing to do with.
        for (final String other : List.of("AA1", "ST9")) {
            refused(
                    "NotInPlan",
                    Map.of("plan", p.plan().id(), "story", other),
                    new SplitCall(
                            other, List.of(issue("One", 1)), "Too big.", p.plan().revision()));
        }
    }

    @Test
    void anotherPlansAssistantSplitsNothing() {
        // Harm: an assistant writes into a plan it was not started for.
        final SplitCall asked = call(issue("One", 1));

        assertThatThrownBy(
                        () ->
                                splits.split(
                                        p.plan().id(),
                                        asked,
                                        work -> {
                                            throw WorkRefusal.notThisPlan(p.plan().id());
                                        },
                                        DeputyAnswers.Hold.GOES_ON,
                                        "project"))
                .as("the split")
                .isInstanceOf(WorkRefusal.class);

        assertThat(tracker.made).as("issues made").isEmpty();
        assertThat(p.record.standing().splits()).as("splits noted").isEmpty();
    }

    @Test
    void aFieldOutOfItsBoundsIsRefusedBeforeTheBoundIs() {
        // Harm: the assistant is told to ask for less where its call can never be taken.
        final long seen = p.plan().revision();
        for (final SplitCall wrong :
                List.of(
                        call(),
                        call(issue("One", 0)),
                        call(issue("One", 100_001)),
                        call(issue("", 1_000)),
                        call(new SplitCall.Issue("One", "One is true.", 1, "a..b")),
                        new SplitCall("ST1", List.of(issue("One", 1)), "Two\nlines", seen),
                        new SplitCall("ST1", List.of(issue("One", 1)), "Why", seen + 1))) {
            refused("InvalidInput", Map.of("project", "project"), wrong);
        }
    }

    @Test
    void aPlanThatStartsNothingOrChangedSinceSeenTakesNoSplit() {
        // Harm: the assistant adds to a plan the person holds, or by a picture that is over.
        final SplitCall asked = call(issue("One", 1));
        refused(
                "PlanNotRunning",
                Map.of("plan", p.plan().id(), "state", "HELD"),
                asked,
                DeputyAnswers.Hold.HELD);
        allows(new Bounds.StoryBound(9, 900));

        refused("PlanChanged", Map.of("project", "project"), asked);
    }

    @Test
    void whatTheJoinRefusesIsRefusedBeforeAnIssueIsMade() {
        // Harm: issues are made that the plan then does not take.
        joined.refuses = WorkRefusal.runChanged("ST1", "The story's run ends.");

        assertThatThrownBy(() -> split(call(issue("One", 1))))
                .as("the split")
                .isSameAs(joined.refuses);

        assertThat(tracker.made).as("issues made").isEmpty();
    }

    @Test
    void oneIssueRefusedLeavesTheOthersMadeAndCountsForNothing() {
        // Harm: one bad title stops the split half way, or eats up the bound.
        tracker.refused.add("Two");

        final StorySplit done = split(call(issue("One", 10), issue("Two", 20), issue("Three", 30)));

        assertThat(issues(done)).as("the issues").containsExactly("NN1", null, "NN2");
        assertThat(done.parts().get(1).refusal()).as("why").contains("NotSavable");
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(2, 40));
    }

    @Test
    void aSplitOfWhichNothingWasMadeIsAnsweredAtThePlansRevisionWithoutAnEvent() {
        // Harm: the plan tells of a split that changed nothing.
        tracker.refused.add("One");
        final long before = p.plan().revision();

        final StorySplit done = split(call(issue("One", 10)));

        assertThat(done.revision()).as("the plan's revision").isEqualTo(before);
        assertThat(p.plan().revision()).as("the plan's revision after").isEqualTo(before);
        assertThat(joined.calls).as("joins").isZero();
    }

    // ---- the same call again ----

    @Test
    void theSameCallAgainAnswersTheFirstAlsoAfterARestart() {
        // Harm: a call sent again after a lost answer makes every issue twice.
        final SplitCall asked = call(issue("One", 30));
        final StorySplit first = split(asked);

        assertThat(split(asked)).as("the answer again").isEqualTo(first);
        resumed();
        assertThat(split(asked)).as("the answer after a restart").isEqualTo(first);

        assertThat(tracker.made).as("issues made").hasSize(1);
        assertThat(p.events(EventKind.ISSUE_CREATED)).as("events").hasSize(1);
    }

    @Test
    void theSameCallOfAnOpenSplitAnswersWhatIsKnownByNow() {
        // Harm: the assistant cannot learn which of its issues stand.
        tracker.unanswered.add("Two");
        final SplitCall asked = call(issue("One", 30), issue("Two", 20));
        split(asked);

        final StorySplit again = split(asked);

        assertThat(issues(again)).as("the issues").containsExactly("NN1", null);
        assertThat(again.revision()).as("no revision yet").isNull();
    }

    @Test
    void anAnswerIsKeptWithoutTheTextsOfItsIssues() {
        // Harm: the work record grows by every text ever made.
        split(call(issue("One", 30)));

        assertThat(p.record.standing().splits().values())
                .as("what is kept")
                .singleElement()
                .satisfies(
                        split ->
                                assertThat(split.parts().getFirst().mustBeTrue())
                                        .as("its text")
                                        .isEmpty());
    }

    @Test
    void aNewAssistantsSplitDropsTheAnswersOfTheOneBefore() {
        // Harm: the work record keeps the answers of tasks that can never ask again.
        split(call(issue("One", 10)));

        split(call(issue("Two", 10)), "88888888-8888-4888-8888-888888888888");

        assertThat(p.record.standing().splits()).as("the answers kept").hasSize(1);
    }

    // ---- a stop, and a lost answer ----

    @ParameterizedTest
    @EnumSource
    void aStopAnywhereEndsWithEachIssueOnceOneEventForItAndTheRightCount(final Stop stop) {
        // Harm: a planner stopped at the wrong moment makes an issue twice, or forgets one.
        switch (stop) {
            case AFTER_THE_NOTE -> tracker.stopsAfter = 0;
            case AFTER_THE_FIRST_ISSUE -> tracker.stopsAfter = 1;
            case AFTER_THE_LAST_ISSUE -> {
                tracker.moves = true;
                tracker.stopsBeforeMove = true;
            }
            case BEFORE_THE_EVENT -> p.record.beforePlanLines = PlanSplitsTest::stops;
            case INSIDE_THE_EVENTS -> {
                p.record.cutsPlanLines = true;
                p.record.afterCutPlanLines = PlanSplitsTest::stops;
            }
            case AFTER_THE_EVENT -> joined.stops = true;
            case AFTER_THE_JOIN -> joined.stopsAfter = true;
        }
        final SplitCall asked = call(issue("One", 30), issue("Two", 20));
        assertThatThrownBy(() -> split(asked)).as("the stop").isInstanceOf(Stopped.class);
        p.record.beforePlanLines = () -> {};
        p.record.cutsPlanLines = false;
        assertThat(splits.pending()).as("noted as under way").isTrue();

        resumed();

        assertThat(splits.pending()).as("under way after it went on").isFalse();
        assertThat(tracker.made.values()).as("issues made").containsExactly("NN1", "NN2");
        assertThat(tracker.moved)
                .as("issues moved into the backlog")
                .isEqualTo(tracker.moves ? List.of("NN1", "NN2") : List.of());
        assertThat(p.events(EventKind.ISSUE_CREATED))
                .extracting(PlanEvent::subject)
                .as("one event for each")
                .containsExactly("NN1", "NN2");
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(2, 50));
        assertThat(joined.issues).as("joined").hasSize(2);
        assertThat(issues(split(asked))).as("the answer").containsExactly("NN1", "NN2");
    }

    private static void stops() {
        throw new Stopped();
    }

    @Test
    void anAnswerLostAtTheTrackerIsAskedForAndTheIssueIsNotMadeAgain() {
        // Harm: a tracker that made the issue but did not say so gets it a second time.
        tracker.unanswered.add("One");
        split(call(issue("One", 30)));
        final String group = tracker.made.keySet().iterator().next();
        splits.resume();
        assertThat(splits.pending()).as("under way while the save waits").isTrue();
        p.f.queue.known.put(group, new Known.Written(List.of("NN1")));

        splits.resume();

        assertThat(splits.pending()).as("under way").isFalse();
        assertThat(tracker.made).as("issues made").hasSize(1);
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(1, 30));
    }

    @Test
    void aHeldSaveStaysOpenAndOnceThePersonDropsItItsIssueIsNotMade() {
        // Harm: one save the person dropped blocks the plan's splits for ever.
        tracker.unanswered.add("One");
        final SplitCall asked = call(issue("One", 30), issue("Two", 20));
        split(asked);
        final String group = tracker.made.keySet().iterator().next();
        p.f.queue.known.put(group, new Known.Untold());
        tracker.held.add(group);
        assertThat(splits.resume()).as("asks to be called again soon").isFalse();
        assertThat(splits.pending()).as("under way while it is held").isTrue();

        tracker.held.clear();
        splits.resume();

        final StorySplit done = split(asked);
        assertThat(issues(done)).as("the issues").containsExactly(null, "NN2");
        assertThat(done.parts().getFirst().refusal()).as("why").contains("SaveDropped");
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(1, 20));
    }

    @Test
    void anIssueOfAnotherSaveIsNeverTakenForTheOneThatWasDropped() {
        // Harm: one issue is counted twice against the person's bound and told twice in the plan.
        final SplitCall asked = call(issue("One", 30), issue("One", 30));
        tracker.unansweredAfter = 1;
        split(asked);
        tracker.standing.add("NN1");
        p.f.queue.known.put(List.copyOf(tracker.made.keySet()).get(1), new Known.Untold());

        splits.resume();

        assertThat(issues(split(asked))).as("the issues").containsExactly("NN1", null);
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(1, 30));
    }

    @Test
    void aSplitThatOnlyWaitsForASaveIsTriedAgainWithoutALineForEachTry() {
        // Harm: a long save fills the log with a fault that is none.
        joined.stops = true;
        assertThatThrownBy(() -> split(call(issue("One", 30))))
                .as("the stop")
                .isInstanceOf(Stopped.class);
        joined.stops = false;
        final PlanSplits waiting = restarted();
        waiting.joins(joining(() -> new StoreException.Busy("project")));

        assertThat(waiting.resume()).as("asks to be called again soon").isTrue();

        assertThat(p.told).as("what is told").isEmpty();
        assertThat(waiting.pending()).as("under way").isTrue();
    }

    @Test
    void aPlanThatEndsInBetweenCountsTheIssuesAndLeavesThemInTheBacklog() {
        // Harm: issues made for an ended plan are told nowhere, or start work in it.
        joined.stops = true;
        p.record.beforePlanLines = PlanSplitsTest::stops;
        assertThatThrownBy(() -> split(call(issue("One", 30))))
                .as("the stop")
                .isInstanceOf(Stopped.class);
        p.record.beforePlanLines = () -> {};
        p.plans().end(p.plan().revision(), "project");

        resumed();

        assertThat(splits.pending()).as("under way").isFalse();
        assertThat(p.events(EventKind.ISSUE_CREATED)).as("the new issue's event").hasSize(1);
        assertThat(used()).as("used").isEqualTo(new Bounds.StoryUsed(1, 30));
        assertThat(joined.calls).as("joins").isZero();
    }

    @Test
    void aStoreThatMakesNoIssueInAStateHasEachMovedBeforeThePlanTakesIt() {
        // Harm: the new issues stay out of the backlog, where nobody plans them.
        tracker.moves = true;

        split(call(issue("One", 30), issue("Two", 20)));

        assertThat(tracker.moved).as("issues moved").containsExactly("NN1", "NN2");
        assertThat(joined.issues).as("joined").hasSize(2);
    }

    @Test
    void aSplitThatCannotGoOnIsToldAndTriedAgain() {
        // Harm: a failure of one try leaves the split half done for ever, and nobody hears of it.
        joined.stops = true;
        assertThatThrownBy(() -> split(call(issue("One", 30))))
                .as("the stop")
                .isInstanceOf(Stopped.class);
        joined.stops = false;
        final PlanSplits failing = restarted();
        failing.joins(joining(() -> new IllegalStateException("not now")));

        assertThat(failing.resume()).as("asks to be called again soon").isTrue();
        assertThat(p.told).as("what is told").anyMatch(line -> line.contains("not now"));
        assertThat(failing.pending()).as("under way").isTrue();

        assertThat(splits.resume()).as("asks again once it is done").isFalse();
        assertThat(splits.pending()).as("under way at the end").isFalse();
    }

    /** What took the split before and fails to join its issues now. */
    private static SplitJoins joining(final Supplier<RuntimeException> fails) {
        return new SplitJoins() {
            @Override
            public void refuseUnlessTakes(final String plan, final String story) {
                // Taken before.
            }

            @Override
            public Joined join(final String plan, final String story, final Set<String> joining) {
                throw fails.get();
            }
        };
    }
}
