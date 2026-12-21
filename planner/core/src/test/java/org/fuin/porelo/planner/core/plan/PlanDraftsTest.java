package org.fuin.porelo.planner.core.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.fuin.porelo.planner.core.plan.DraftCheckTest.board;
import static org.fuin.porelo.planner.core.plan.DraftCheckTest.issue;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.store.Board;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** A plan is drafted from chosen issues and released as a running plan of its own. */
class PlanDraftsTest {

    private static final Instant T0 = Instant.parse("2026-12-17T08:00:00Z");

    private static final Instant T1 = T0.plus(Duration.ofHours(1));

    /** Two issues of two stories and one of no story. */
    private static final Scope CHOSEN =
            new Scope(
                    List.of(
                            new Scope.Entry("AA1", "ST1"),
                            new Scope.Entry("BB1", "ST2"),
                            new Scope.Entry("NN1", null)));

    private static Board ready() {
        return board(
                issue("AA1", "Backlog", 30.0, null),
                issue("BB1", "Backlog", 20.0, null),
                issue("NN1", "Backlog", 15.0, null),
                issue("CC1", "Backlog", 10.0, null));
    }

    private static Plan fold(final @Nullable Plan plan, final PlanEvent event, final long at) {
        return java.util.Objects.requireNonNull(PlanFold.apply(plan, event.withRevision(at)));
    }

    private static Plan drafted(final Scope scope) {
        return fold(
                null,
                PlanDrafts.drafted("plan-2", scope, PlanRules.DEFAULT, Maker.PERSON, null, T0),
                1);
    }

    @Test
    void aReleaseWhoseStoryAnotherPlanTookMeanwhileIsRefusedWhereItsStartIsRecorded() {
        // Harm: two releases judged clean at their drafts both start over one story, as the
        // other plan committed its start before its runs were ordered.
        final PlanDrafts.Release release =
                PlanDrafts.release(
                        drafted(CHOSEN),
                        PlanRules.DEFAULT,
                        PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                        ready(),
                        "host-1",
                        Maker.PERSON,
                        null,
                        T1,
                        java.util.Map.of("ST2", "plan-1", "NN1", "plan-1"));

        assertThat(release)
                .as("refused with the story and the issue of no story named")
                .isEqualTo(
                        new PlanDrafts.DraftNotReady(
                                List.of(
                                        new DraftCheck.Check(
                                                DraftCheck.Kind.STORY_HELD,
                                                "BB1",
                                                "plan-1",
                                                List.of(DraftCheck.Settle.LEAVE_OUT)),
                                        new DraftCheck.Check(
                                                DraftCheck.Kind.STORY_HELD,
                                                "NN1",
                                                "plan-1",
                                                List.of(DraftCheck.Settle.LEAVE_OUT)))));
    }

    @Test
    void aDraftOfTwoStoriesAndAnIssueOfNoStoryIsReleasedAsARunningPlanOfItsOwnHoldingExactlyThem() {
        // Harm: a release joins the running plan, takes issues the person did not choose, or loses
        // the issue of no story.
        final Plan draft = drafted(CHOSEN);
        assertThat(draft.state()).as("a draft before its release").isEqualTo(PlanState.DRAFT);

        final PlanDrafts.Release release =
                PlanDrafts.release(
                        draft,
                        PlanRules.DEFAULT,
                        PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                        ready(),
                        "host-1",
                        Maker.PERSON,
                        null,
                        T1,
                        java.util.Map.of());

        assertThat(release).as("the release goes").isInstanceOf(PlanDrafts.Started.class);
        final PlanEvent start = ((PlanDrafts.Started) release).event();
        assertThat(start.kind())
                .as("one start, never a change of scope")
                .isEqualTo(EventKind.PLAN_STARTED);
        assertThat(start.subject()).as("under the draft's own id").isEqualTo("plan-2");
        assertThat(start.change())
                .as("it names no story that joins a plan")
                .doesNotContainKeys("story", "run", PlanFold.ALONE);
        assertThat(start.reason()).as("its reason").isEqualTo(PlanReasons.RELEASED);

        final Plan running = fold(draft, start, 2);
        assertThat(running.id()).as("the plan's own id").isEqualTo("plan-2");
        assertThat(running.state()).as("running").isEqualTo(PlanState.RUNNING);
        assertThat(running.scope().issues())
                .as("exactly the chosen issues, with their stories")
                .extracting(Scope.Entry::issue, Scope.Entry::story)
                .containsExactly(tuple("AA1", "ST1"), tuple("BB1", "ST2"), tuple("NN1", null));
        assertThat(running.baselines().keySet())
                .as("a baseline for each story and the issue of no story")
                .containsExactly("ST1", "ST2", "NN1");
        assertThat(running.started()).as("started at its release").isEqualTo(T1);
        assertThat(running.bounds().end())
                .as("its end from the work rules at its release")
                .isEqualTo(T1.plus(PlanRules.DEFAULT.duration()));
    }

    @Test
    void aDraftWithAnOpenCheckIsRefusedNamingTheCheckAndNothingIsStarted() {
        // Harm: a release starts an issue another plan works, and the person is not told why a
        // release is refused.
        final Plan draft = drafted(CHOSEN);

        final PlanDrafts.Release release =
                PlanDrafts.release(
                        draft,
                        PlanRules.DEFAULT,
                        PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                        board(
                                issue("AA1", "Backlog", 30.0, null),
                                issue("BB1", "Backlog", 20.0, null).withPlan("host-1/plan-1"),
                                issue("NN1", "Backlog", 15.0, null),
                                issue("CC1", "Backlog", 10.0, null)),
                        "host-1",
                        Maker.PERSON,
                        null,
                        T1,
                        java.util.Map.of());

        assertThat(release)
                .as("refused with the open check, and no event to write")
                .isEqualTo(
                        new PlanDrafts.DraftNotReady(
                                List.of(
                                        new DraftCheck.Check(
                                                DraftCheck.Kind.HELD_BY_PLAN,
                                                "BB1",
                                                "plan-1",
                                                List.of(DraftCheck.Settle.LEAVE_OUT)))));
        assertThat(draft.state()).as("the draft stays a draft").isEqualTo(PlanState.DRAFT);
    }

    @Test
    void aDraftOfNoIssueIsRefusedAndNothingIsStarted() {
        // Harm: a plan of nothing runs until its end, built by nothing and never ended as built.
        final PlanDrafts.Release release =
                PlanDrafts.release(
                        drafted(Scope.EMPTY),
                        PlanRules.DEFAULT,
                        PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                        ready(),
                        "host-1",
                        Maker.PERSON,
                        null,
                        T1,
                        java.util.Map.of());

        assertThat(release).as("refused, no event").isEqualTo(new PlanDrafts.EmptyDraft());
    }

    @Test
    void aPlanThatIsNoDraftIsNotReleasedAgain() {
        // Harm: a second release starts a running plan anew and drops its placements and events.
        final Plan draft = drafted(CHOSEN);
        final Plan running =
                fold(
                        draft,
                        ((PlanDrafts.Started)
                                        PlanDrafts.release(
                                                draft,
                                                PlanRules.DEFAULT,
                                                PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                                                ready(),
                                                "host-1",
                                                Maker.PERSON,
                                                null,
                                                T1,
                                                java.util.Map.of()))
                                .event(),
                        2);

        assertThat(
                        PlanDrafts.release(
                                running,
                                PlanRules.DEFAULT,
                                PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                                ready(),
                                "host-1",
                                Maker.PERSON,
                                null,
                                T1,
                                java.util.Map.of()))
                .isEqualTo(new PlanDrafts.NotADraft(PlanState.RUNNING));
    }

    @Test
    void aDraftChangeSetsTheWholeScopeAndKeepsTheNameWhichTheReleaseKeepsToo() {
        // Harm: a change of the draft leaves issues the person took out, or forgets the plan's
        // name, so the released plan is not the one the person drafted.
        Plan draft = drafted(CHOSEN);
        draft =
                fold(
                        draft,
                        new PlanEvent(
                                0,
                                T0,
                                EventKind.PLAN_RENAMED,
                                Maker.PERSON,
                                PlanReasons.RENAMED,
                                null,
                                "plan-2",
                                Map.of(PlanFold.NAME, "Release work")),
                        2);
        final Scope fewer =
                new Scope(List.of(new Scope.Entry("BB1", "ST2"), new Scope.Entry("AA1", "ST1")));
        draft =
                fold(
                        draft,
                        PlanDrafts.drafted(
                                "plan-2", fewer, PlanRules.DEFAULT, Maker.PERSON, null, T1),
                        3);

        assertThat(draft.scope()).as("the whole scope set anew").isEqualTo(fewer);
        assertThat(draft.name()).as("the name kept").isEqualTo("Release work");
        assertThat(draft.started()).as("drafted when first made").isEqualTo(T0);
        assertThat(draft.revision()).as("its revision").isEqualTo(3);

        final Plan running =
                fold(
                        draft,
                        ((PlanDrafts.Started)
                                        PlanDrafts.release(
                                                draft,
                                                PlanRules.DEFAULT,
                                                PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                                                ready(),
                                                "host-1",
                                                Maker.PERSON,
                                                null,
                                                T1,
                                                java.util.Map.of()))
                                .event(),
                        4);
        assertThat(running.name()).as("the released plan keeps it").isEqualTo("Release work");
        assertThat(running.scope()).as("and the draft's scope").isEqualTo(fewer);
    }

    @Test
    void aDraftChangeChangesNothingOfARunningPlan() {
        // Harm: a stray change of a draft rewrites the scope of a plan at work.
        final Plan draft = drafted(CHOSEN);
        final Plan running =
                fold(
                        draft,
                        ((PlanDrafts.Started)
                                        PlanDrafts.release(
                                                draft,
                                                PlanRules.DEFAULT,
                                                PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                                                ready(),
                                                "host-1",
                                                Maker.PERSON,
                                                null,
                                                T1,
                                                java.util.Map.of()))
                                .event(),
                        2);

        final Plan after =
                fold(
                        running,
                        PlanDrafts.drafted(
                                "plan-2",
                                new Scope(List.of(new Scope.Entry("CC1", null))),
                                PlanRules.DEFAULT,
                                Maker.PERSON,
                                null,
                                T1),
                        3);

        assertThat(after.scope()).as("the running plan's scope").isEqualTo(running.scope());
        assertThat(after.state()).as("still running").isEqualTo(PlanState.RUNNING);
    }

    @Test
    void aScopeReadsBackAsItWasWrittenAndAMalformedOneIsRefused() {
        // Harm: a restart reads a draft's issues with other stories than were written.
        assertThat(PlanFold.scope(PlanFold.scope(CHOSEN))).as("read back").isEqualTo(CHOSEN);
        assertThat(PlanFold.scope(PlanFold.scope(Scope.EMPTY)))
                .as("an empty one")
                .isEqualTo(Scope.EMPTY);
        assertThatThrownBy(() -> PlanFold.scope("AA1"))
                .as("an entry without its story's place")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PlanFold.scope("AA1;ST1;30"))
                .as("an entry with a place more")
                .isInstanceOf(IllegalArgumentException.class);
    }

    /** A draft of [CHOSEN] with the mode AGENT chosen for ST1, released at revision 2. */
    private static Plan releasedWithModes() {
        final Plan draft =
                fold(
                        null,
                        PlanDrafts.drafted(
                                "plan-2",
                                CHOSEN,
                                Map.of("ST1", "AGENT"),
                                PlanRules.DEFAULT,
                                Maker.PERSON,
                                null,
                                T0),
                        1);
        return fold(
                draft,
                PlanDrafts.start(
                        draft,
                        PlanRules.DEFAULT,
                        PlanDrafts.Given.of(PlanRules.DEFAULT, T1),
                        Maker.PERSON,
                        null,
                        T1),
                2);
    }

    @Test
    void
            aDraftKeepsTheModesChosenThroughItsRenameAndItsReleaseAndForgetsThemWhenAChangeNamesNone() {
        // Harm: a release, or a stop between it and its orders, orders a story in another mode
        // than the person chose.
        final Plan draft =
                fold(
                        null,
                        PlanDrafts.drafted(
                                "plan-2",
                                CHOSEN,
                                Map.of("ST1", "AGENT", "NN1", "UNATTENDED"),
                                PlanRules.DEFAULT,
                                Maker.PERSON,
                                null,
                                T0),
                        1);
        assertThat(draft.modes())
                .as("the draft's")
                .containsExactlyInAnyOrderEntriesOf(Map.of("ST1", "AGENT", "NN1", "UNATTENDED"));
        final Plan renamed =
                fold(
                        draft,
                        new PlanEvent(
                                0,
                                T1,
                                EventKind.PLAN_RENAMED,
                                Maker.PERSON,
                                PlanReasons.DRAFTED,
                                null,
                                "plan-2",
                                Map.of("name", "Plan 06")),
                        2);
        assertThat(renamed.modes()).as("after a rename").isEqualTo(draft.modes());
        assertThat(releasedWithModes().modes())
                .as("the released plan's")
                .containsExactlyEntriesOf(Map.of("ST1", "AGENT"));
        assertThat(
                        fold(
                                        renamed,
                                        PlanDrafts.drafted(
                                                "plan-2",
                                                CHOSEN,
                                                PlanRules.DEFAULT,
                                                Maker.PERSON,
                                                null,
                                                T1),
                                        3)
                                .modes())
                .as("a change that names none")
                .isEmpty();
    }

    @ParameterizedTest
    @EnumSource(
            value = EventKind.class,
            mode = EnumSource.Mode.EXCLUDE,
            names = {"PLAN_STARTED", "DRAFT_CHANGED"})
    void theModesOfAReleasedPlanStayThroughEachLaterEvent(final EventKind kind) {
        // Harm: an event after the release drops the person's modes, so the orders a stop left are
        // made in another mode.
        final Map<String, String> change = new java.util.LinkedHashMap<>();
        change.put("name", "Plan 06");
        change.put("story", "ST1");
        change.put("issues", "AA1");
        change.put("lane", "lane-1");
        change.put("kind", "build");
        change.put("order", "1");
        change.put("end", T1.plus(Duration.ofHours(30)).toString());
        change.put("tokens", "5000000");
        change.put("held", "X");

        final Plan after =
                fold(
                        releasedWithModes(),
                        new PlanEvent(
                                0,
                                T1,
                                kind,
                                Maker.PERSON,
                                PlanReasons.RELEASED,
                                null,
                                "plan-2",
                                change),
                        3);

        assertThat(after.modes())
                .as("after %s", kind)
                .containsExactlyEntriesOf(Map.of("ST1", "AGENT"));
    }
}
