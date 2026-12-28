package org.fuin.porelo.planner.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Calibration;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanJournal;
import org.fuin.porelo.planner.core.plan.PlanPreview;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;

/** The variants a plan keeps: made, read, removed, taken over, and gone with their plan. */
class PlanVariantsTest {

    private static final String PROJECT = "project";
    private static final InputsChange NONE =
            new InputsChange(null, null, null, null, null, null, null);

    /** A running plan of ST1 with its issues AA1 and AA2, on one lane. */
    private static PlanTest.Planned planned() {
        final PlanTest.Planned p = new PlanTest.Planned();
        final org.fuin.porelo.planner.store.Board first = p.f.store.current;
        WorkRunSupport.withSecondIssueAndOtherStory(p.f);
        final org.fuin.porelo.planner.store.Board both = p.f.store.current;
        final org.fuin.porelo.planner.store.Story story = first.story("ST1").orElseThrow();
        p.f.store.current =
                new org.fuin.porelo.planner.store.Board(
                        both.revision(),
                        both.workflow(),
                        List.of(
                                new org.fuin.porelo.planner.store.Story(
                                        "ST1",
                                        story.title(),
                                        story.state(),
                                        story.priority(),
                                        null,
                                        List.of("AA1", "AA2"),
                                        "",
                                        null),
                                both.story("ST2").orElseThrow()),
                        both.issues(),
                        both.repositories());
        p.order("ST1");
        return p;
    }

    private static InputsChange wip(final int wip) {
        return new InputsChange(null, null, wip, null, null, null, null);
    }

    private static InputsChange ordered(final String... issues) {
        return new InputsChange(List.of(issues), null, 1, null, null, null, null);
    }

    private static PlanVariant keep(
            final PlanTest.Planned p, final String name, final InputsChange change) {
        return p.plans().keepVariant(p.plan().revision(), name, change, PROJECT);
    }

    private static List<PlanVariant> kept(final Plans plans) {
        return plans.variants(null, Integer.MAX_VALUE, variant -> 1, PROJECT).variants();
    }

    private static List<String> names(final Plans plans) {
        return kept(plans).stream().map(PlanVariant::name).toList();
    }

    private static WorkRefusal refusal(final ThrowingCallable call) {
        final Throwable thrown = org.assertj.core.api.Assertions.catchThrowable(call);
        assertThat(thrown).as("a refusal").isInstanceOf(WorkRefusal.class);
        return (WorkRefusal) thrown;
    }

    /** Puts a variant in the plan's file as an earlier state of the plan left it there. */
    private static void plant(final PlanTest.Planned p, final PlanVariant variant) {
        p.record.rewritePlan(
                p.plan().id(),
                bytes -> p.codec.file(p.codec.file(bytes).withVariants(List.of(variant))));
    }

    @Test
    void anEleventhVariantIsRefusedAndOneOfTheTenIsStillReplaced() {
        // Harm: the plan's file grows with every variant, or a full plan can change none of them.
        final PlanTest.Planned p = planned();
        for (int at = 0; at < 10; at++) {
            keep(p, "variant " + at, wip(1));
        }

        final WorkRefusal refused = refusal(() -> keep(p, "one more", wip(1)));

        assertThat(refused.name()).as("the refusal").isEqualTo("VariantLimit");
        assertThat(refused.parameters()).as("what it names").containsEntry("most", 10);
        assertThat(names(p.plans())).as("the ten kept").hasSize(10).doesNotContain("one more");
        assertThat(keep(p, "variant 3", wip(2)).inputs().wip()).as("one replaced").isEqualTo(2);
        assertThat(names(p.plans())).as("still ten").hasSize(10);
    }

    @Test
    void aVariantOneByteOverTheMostIsRefusedAndOneOfTheMostIsKept() {
        // Harm: one variant makes every later write of the plan's file long.
        final PlanTest.Planned p = planned();
        p.codec.sizes = variant -> 64 * 1024 + (variant.name().equals("long") ? 1 : 0);

        final WorkRefusal refused = refusal(() -> keep(p, "long", wip(1)));
        keep(p, "at the most", wip(1));

        assertThat(refused.name()).as("the refusal").isEqualTo("VariantTooLarge");
        assertThat(refused.parameters()).as("what it names").containsEntry("most", 65536);
        assertThat(names(p.plans())).as("what is kept").containsExactly("at the most");
    }

    @Test
    void aVariantHoldsWhatThePreviewOfItsInputsGivesWithTheFiguresThatWereUsed() {
        // Harm: the person compares ends that setting the inputs would not give, or that no
        // estimate beside them explains.
        final VelocitySamples samples =
                new VelocitySamples(
                        PlanTest::measured,
                        PlanTest::measuredBoard,
                        Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                        Runnable::run,
                        Duration.ofMinutes(5),
                        why -> {});
        final PlanTest.Planned p = new PlanTest.Planned(samples);
        p.f.store.current = PlanTest.measuredBoard();
        p.order("ST1");
        final Plan seen = p.plan();
        final PlanPreview preview = p.plans().preview(seen.revision(), wip(2), null, PROJECT);
        p.record.latestReads.set(0);

        final PlanVariant variant = keep(p, "two at once", wip(2));

        final var forecast = Objects.requireNonNull(preview.plan().forecasts().get("ST1"));
        assertThat(variant.ends())
                .as("the preview's ends")
                .containsExactly(
                        Map.entry(
                                "ST1",
                                new PlanVariant.Ends(
                                        forecast.endByEstimates(),
                                        forecast.endWithEveryIssueAtP80(),
                                        false)));
        assertThat(forecast.endWithEveryIssueAtP80()).as("a measured end").isNotNull();
        assertThat(variant.estimates())
                .as("the board's estimate it was placed with")
                .containsExactly(Map.entry("AA1", new Inputs.Estimate(60, null, "TRACKER")));
        assertThat(variant.calibration()).as("the plan's own").isEqualTo(seen.calibration());
        assertThat(variant.revision()).as("the plan's revision").isEqualTo(seen.revision());
        assertThat(variant.inputs().wip()).as("the input given").isEqualTo(2);
        assertThat(variant.inputs().end())
                .as("an input left out is the plan's own")
                .isEqualTo(seen.bounds().end());
        assertThat(variant.inputs().tokens()).as("as well").isEqualTo(seen.bounds().tokens());
        assertThat(kept(p.plans())).as("what is read").containsExactly(variant);
    }

    @Test
    void aRepeatedKeepAnswersTheSameVariantAndNoKeepIsAChangeOfThePlan() {
        // Harm: a call sent twice makes another variant, or keeping one makes the revision every
        // open window holds stale.
        final PlanTest.Planned p = planned();
        final Plan seen = p.plan();
        final List<PlanEvent> events = p.events();

        final PlanVariant first = keep(p, " Friday ", wip(1));
        p.clock.now = p.clock.now.plusSeconds(60);
        final PlanVariant again = keep(p, "Friday", wip(1));
        final PlanVariant other = keep(p, "Friday", wip(2));

        assertThat(first.name()).as("its ends' blanks off").isEqualTo("Friday");
        assertThat(again).as("the variant kept first").isEqualTo(first);
        assertThat(other.at()).as("other content replaces it").isEqualTo(p.clock.now);
        assertThat(kept(p.plans())).as("one variant of the name").containsExactly(other);
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(p.events()).as("its events").isEqualTo(events);
    }

    @Test
    void theSameInputsAtALaterRevisionAreComputedAnew() {
        // Harm: a variant kept again after the plan changed goes on showing the ends of before.
        final PlanTest.Planned p = planned();
        final PlanVariant first = keep(p, "Friday", wip(1));
        p.plans().rename(p.plan().revision(), "Night", PROJECT);

        final PlanVariant again = keep(p, "Friday", wip(1));

        assertThat(again.revision()).as("its revision").isGreaterThan(first.revision());
        assertThat(kept(p.plans())).as("the one kept").containsExactly(again);
    }

    @Test
    void takingAVariantOverIsOneEventOfThePersonThatNamesItAndPlacesTheGroupsAnew() {
        // Harm: a take-over is told as several changes or as nobody's, or the plan's inputs change
        // while its groups stay placed as before.
        final PlanTest.Planned p = planned();
        keep(p, "second first", ordered("AA2", "AA1"));
        final Plan seen = p.plan();
        final PlanPreview preview =
                p.plans().preview(seen.revision(), ordered("AA2", "AA1"), null, PROJECT);

        final Plan taken = p.plans().takeVariant(seen.revision(), "second first", PROJECT);

        assertThat(p.events(EventKind.INPUT_CHANGED))
                .as("one event")
                .singleElement()
                .satisfies(
                        event -> {
                            assertThat(event.maker()).as("its maker").isEqualTo(Maker.PERSON);
                            assertThat(event.reason())
                                    .as("its reason")
                                    .isEqualTo(PlanReasons.INPUTS_SET);
                            assertThat(event.change())
                                    .as("what differs from the plan, and the variant's name")
                                    .containsExactlyInAnyOrderEntriesOf(
                                            Map.of(
                                                    "order",
                                                    "AA2,AA1",
                                                    "wip",
                                                    "1",
                                                    "variant",
                                                    "second first"));
                        });
        assertThat(taken.inputs().order()).as("the order").containsExactly("AA2", "AA1");
        assertThat(taken.placements())
                .as("placed as the preview of its inputs")
                .isEqualTo(preview.plan().placements());
        assertThat(p.plan()).as("the plan read").isEqualTo(taken);
        assertThat(names(p.plans())).as("the variant stays").containsExactly("second first");
    }

    @Test
    void anOldVariantIsTakenOverWithoutWhatThePlanNoLongerHas() {
        // Harm: one issue taken out of the plan makes every variant kept before useless.
        final PlanTest.Planned p = planned();
        final PlanVariant now = keep(p, "old", NONE);
        final Map<String, Integer> lanes = new LinkedHashMap<>();
        lanes.put("alpha", 2);
        lanes.put("gone", 1);
        plant(
                p,
                new PlanVariant(
                        "old",
                        now.at(),
                        now.revision(),
                        new InputsChange(
                                List.of("GONE1", "AA2"),
                                lanes,
                                null,
                                now.inputs().end(),
                                now.inputs().tokens(),
                                Map.of(),
                                Map.of(
                                        "ST1",
                                        new Bounds.StoryBound(1, 30),
                                        "GONE",
                                        new Bounds.StoryBound(2, 60))),
                        Map.of(),
                        Map.of(),
                        Calibration.NONE));

        final Plan taken = p.plans().takeVariant(p.plan().revision(), "old", PROJECT);

        assertThat(taken.inputs().order()).as("the order").containsExactly("AA2");
        assertThat(taken.inputs().subAgents())
                .as("the sub-agents")
                .containsExactly(Map.entry("alpha", 2));
        assertThat(taken.bounds().storyBounds())
                .as("the story bounds")
                .containsExactly(Map.entry("ST1", new Bounds.StoryBound(1, 30)));
        assertThat(taken.placements())
                .as("the issue it does not name is placed after the named one")
                .extracting(org.fuin.porelo.planner.core.plan.Placement::group)
                .containsExactly("ST1:AA2", "ST1:AA1");
    }

    /** Lets ST2 with its issue AA3 join the running plan. */
    private static void join(final PlanTest.Planned p) {
        p.record.commitPlan(
                p.plan().id(),
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        p.clock.now,
                                        EventKind.SCOPE_CHANGED,
                                        Maker.PERSON,
                                        PlanReasons.STORY_JOINED,
                                        null,
                                        "ST2",
                                        Map.of("issues", "AA3"))));
        assertThat(p.plan().scope().touches("ST2")).as("the story joined").isTrue();
    }

    private static Map<String, String> taken(final PlanTest.Planned p, final String name) {
        p.plans().takeVariant(p.plan().revision(), name, PROJECT);
        return p.events(EventKind.INPUT_CHANGED).getLast().change();
    }

    @Test
    void aTakeOverKeepsWhatWasSetForAStoryOrALaneTheVariantDoesNotKnow() {
        // Harm: taking an older variant over silently drops the order, the bound and the
        // sub-agents the person set for what joined the plan since.
        final PlanTest.Planned p = planned();
        keep(p, "old", ordered("AA2", "AA1"));
        join(p);
        final Bounds.StoryBound joined = new Bounds.StoryBound(1, 30);
        p.plans()
                .setInputs(
                        p.plan().revision(),
                        new InputsChange(
                                List.of("AA3", "AA1", "AA2"),
                                Map.of("alpha", 2),
                                null,
                                null,
                                null,
                                null,
                                Map.of("ST1", new Bounds.StoryBound(2, 60), "ST2", joined)),
                        PROJECT);

        final Map<String, String> change = taken(p, "old");

        assertThat(p.plan().inputs().order())
                .as("the variant's order, then the issue it does not name")
                .containsExactly("AA2", "AA1", "AA3");
        assertThat(p.plan().bounds().storyBounds())
                .as("the joined story's bound; the known story had none in the variant")
                .containsExactly(Map.entry("ST2", joined));
        assertThat(p.plan().inputs().subAgents())
                .as("the sub-agents of a lane it does not name")
                .containsExactly(Map.entry("alpha", 2));
        assertThat(change).as("no change of the sub-agents").doesNotContainKey("subAgents");
    }

    @Test
    void whatATakeOverKeepsIsNotToldAsAChange() {
        // Harm: the log tells the person of a new order or bound where nothing changed.
        final PlanTest.Planned p = planned();
        keep(p, "old", ordered("AA2", "AA1"));
        join(p);
        p.plans()
                .setInputs(
                        p.plan().revision(),
                        new InputsChange(
                                List.of("AA2", "AA1", "AA3"),
                                Map.of("alpha", 2),
                                1,
                                null,
                                null,
                                null,
                                Map.of("ST2", new Bounds.StoryBound(1, 30))),
                        PROJECT);

        assertThat(taken(p, "old"))
                .as("the event's members")
                .containsExactly(Map.entry("variant", "old"));
    }

    @Test
    void aVariantKeptWhileTheVelocityIsNotReadHasNoMeasuredEnd() {
        // Harm: after a restart a variant shows the running plan's 80th percentile end as its own.
        final java.util.concurrent.atomic.AtomicReference<
                        java.util.@org.jspecify.annotations.Nullable Map<
                                String, Map<String, List<Double>>>>
                read = new java.util.concurrent.atomic.AtomicReference<>();
        read.set(
                new VelocitySamples(
                                PlanTest::measured,
                                PlanTest::measuredBoard,
                                Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC),
                                Runnable::run,
                                Duration.ofMinutes(5),
                                why -> {})
                        .get());
        final PlanTest.Planned p = new PlanTest.Planned(read::get);
        p.f.store.current = PlanTest.measuredBoard();
        p.order("ST1");
        assertThat(Objects.requireNonNull(p.plan().forecasts().get("ST1")).endWithEveryIssueAtP80())
                .as("the running plan's measured end")
                .isNotNull();
        read.set(null);

        final PlanVariant variant = keep(p, "after a restart", wip(2));

        assertThat(Objects.requireNonNull(variant.ends().get("ST1")).withEveryIssueAtP80())
                .as("the variant's measured end")
                .isNull();
    }

    @Test
    void aVariantWhoseEndHasPassedIsNotTakenOverAndThePlanRunsOn() {
        // Harm: taking an old variant over ends the plan at once and drops every variant with it.
        final PlanTest.Planned p = planned();
        final Instant end = p.clock.now.plus(Duration.ofHours(1));
        keep(p, "short", new InputsChange(null, null, null, end, null, null, null));
        p.clock.now = end;
        final Plan seen = p.plan();

        final WorkRefusal refused =
                refusal(() -> p.plans().takeVariant(seen.revision(), "short", PROJECT));

        assertThat(refused.name()).as("the refusal").isEqualTo("InvalidInput");
        assertThat(refused.getMessage()).as("the variant it names").contains("short");
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(names(p.plans())).as("its variants").containsExactly("short");
    }

    private static InputsChange ending(final Instant end) {
        return new InputsChange(null, null, null, end, null, null, null);
    }

    /** Sets the plan's end as a planner without a latest end did. */
    private static void storedEnd(final PlanTest.Planned p, final Instant end) {
        final String id = p.plan().id();
        p.record.commitPlan(
                id,
                revision ->
                        p.codec.line(
                                new PlanEvent(
                                        revision,
                                        p.clock.now,
                                        EventKind.INPUT_CHANGED,
                                        Maker.PERSON,
                                        PlanReasons.INPUTS_SET,
                                        null,
                                        id,
                                        ending(end).change())));
    }

    @Test
    void anEndLaterThanAPlanMayRunIsRefusedInEveryInputsAndTheLatestIsTaken() {
        // Harm: a plan of 168 hours at most is made to run on for weeks through its inputs.
        final PlanTest.Planned p = planned();
        final Instant latest = p.clock.now.plus(Duration.ofHours(168));
        final InputsChange tooLate = ending(latest.plusSeconds(1));
        final Plan seen = p.plan();
        final long revision = seen.revision();

        for (final ThrowingCallable call :
                List.<ThrowingCallable>of(
                        () -> p.plans().setInputs(revision, tooLate, PROJECT),
                        () -> p.plans().preview(revision, tooLate, null, PROJECT),
                        () -> keep(p, "late", tooLate))) {
            assertThat(refusal(call).name()).as("the refusal").isEqualTo("InvalidSettings");
        }
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(kept(p.plans())).as("no variant kept").isEmpty();

        assertThat(p.plans().preview(revision, ending(latest), null, PROJECT).plan().bounds().end())
                .as("the latest end weighed")
                .isEqualTo(latest);
        assertThat(keep(p, "latest", ending(latest)).inputs().end())
                .as("the latest end kept")
                .isEqualTo(latest);
        assertThat(p.plans().setInputs(revision, ending(latest), PROJECT).bounds().end())
                .as("the latest end set")
                .isEqualTo(latest);
    }

    @Test
    void aVariantStoredWithALaterEndThanAPlanMayRunIsReadAndNotTakenOver() {
        // Harm: a variant kept before ends had a bound lets the plan run on for weeks, or its
        // plan cannot be read any more.
        final PlanTest.Planned p = planned();
        final Instant latest = p.clock.now.plus(Duration.ofHours(168));
        final PlanVariant kept = keep(p, "stored", ending(latest));
        plant(
                p,
                new PlanVariant(
                        kept.name(),
                        kept.at(),
                        kept.revision(),
                        ending(latest.plusSeconds(1)),
                        kept.estimates(),
                        kept.ends(),
                        kept.calibration()));
        final Plan seen = p.plan();

        final WorkRefusal refused =
                refusal(() -> p.plans().takeVariant(seen.revision(), "stored", PROJECT));

        assertThat(refused.name()).as("the refusal").isEqualTo("InvalidSettings");
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(names(p.plans())).as("its variants").containsExactly("stored");
        p.clock.now = p.clock.now.plusSeconds(1);
        assertThat(p.plans().takeVariant(seen.revision(), "stored", PROJECT).bounds().end())
                .as("taken over once its end is the latest one")
                .isEqualTo(latest.plusSeconds(1));
    }

    @Test
    void aPlanStoredWithALaterEndGoesOnAndItsUnchangedEndIsNotJudged() {
        // Harm: a plan that runs already can be changed in nothing any more, as the window sends
        // its end with every other input.
        final PlanTest.Planned p = planned();
        final Instant stored = p.clock.now.plus(Duration.ofDays(30));
        storedEnd(p, stored);
        final long seen = p.plan().revision();
        final InputsChange other = new InputsChange(null, null, 2, stored, null, null, null);

        assertThat(p.plan().running()).as("still runs").isTrue();
        assertThat(p.plans().preview(seen, other, null, PROJECT).plan().bounds().end())
                .as("weighed with its own end")
                .isEqualTo(stored);
        keep(p, "same end", other);
        final Plan set = p.plans().setInputs(seen, ending(stored), PROJECT);
        assertThat(set.bounds().end()).as("set with its own end").isEqualTo(stored);
        final Plan taken = p.plans().takeVariant(set.revision(), "same end", PROJECT);
        assertThat(taken.inputs().wip()).as("the variant taken over").isEqualTo(2);
        assertThat(taken.bounds().end()).as("its end as stored").isEqualTo(stored);
    }

    @Test
    void inputsLongerThanAnEventAreRefusedWithNothingWritten() {
        // Harm: the person reads an internal error, or half of the inputs stand.
        final PlanTest.Planned p = planned();
        final Map<String, Long> perModel = new LinkedHashMap<>();
        // Each name is longer than 40 characters, so all of them are over the bound.
        for (int at = 0; at < PlanStore.MOST_EVENT / 40; at++) {
            perModel.put("a-model-of-a-rather-long-name-with-the-number-" + at, 1000L + at);
        }
        keep(p, "models", new InputsChange(null, null, null, null, null, perModel, null));
        final Plan seen = p.plan();

        final WorkRefusal refused =
                refusal(() -> p.plans().takeVariant(seen.revision(), "models", PROJECT));

        assertThat(refused.name()).as("the refusal").isEqualTo("InvalidInput");
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(p.events(EventKind.INPUT_CHANGED)).as("no event").isEmpty();
    }

    @Test
    void twoPlansKeepTheirVariantsApartAndEndingOneLeavesTheOthers() {
        // Harm: a variant of one plan is served or taken over under another, or goes with it.
        final PlanTest.Planned p = planned();
        final Plans first = p.plans();
        keep(p, "of the first", wip(1));
        p.order("ST2");
        final Plans second = p.plans();
        keep(p, "of the second", wip(2));

        assertThat(names(first)).as("the first plan's").containsExactly("of the first");
        assertThat(names(second)).as("the second plan's").containsExactly("of the second");
        assertThat(
                        refusal(
                                        () ->
                                                second.takeVariant(
                                                        p.plan().revision(),
                                                        "of the first",
                                                        PROJECT))
                                .name())
                .as("another plan's variant")
                .isEqualTo("NoVariant");

        first.end(Objects.requireNonNull(first.plan(), "first").revision(), PROJECT);

        assertThat(names(first)).as("an ended plan's").isEmpty();
        assertThat(names(second)).as("the other's").containsExactly("of the second");
    }

    @Test
    void whatMeetsThePlansEndIsRefusedAndNeverAnsweredAsKept() {
        // Harm: the person is told a variant is kept that went with the plan a moment before.
        final PlanTest.Planned p = planned();
        keep(p, "kept", wip(1));
        final Plan seen = p.plan();
        // The end stands in the work record alone: the plan's log could not take it yet.
        final Runnable ends =
                () -> {
                    p.record.logsFail = true;
                    p.record.carry(
                            Map.of(
                                    seen.id(),
                                    List.of(
                                            new PlanStore.Line(
                                                    0,
                                                    p.codec.line(
                                                            new PlanEvent(
                                                                    0,
                                                                    p.clock.now,
                                                                    EventKind.PLAN_ENDED,
                                                                    Maker.PLANNER,
                                                                    PlanReasons.ENDED_REVIEWED,
                                                                    null,
                                                                    seen.id(),
                                                                    Map.of()))))));
                };
        p.record.beforeRewrite = ends;

        assertThat(
                        refusal(
                                        () ->
                                                p.plans()
                                                        .keepVariant(
                                                                seen.revision(),
                                                                "late",
                                                                wip(1),
                                                                PROJECT))
                                .name())
                .as("a keep that met the end")
                .isEqualTo("NoPlan");
        p.record.beforeRewrite = () -> {};
        final PlanFile file =
                p.codec.file(Objects.requireNonNull(p.record.plan(seen.id()).plan(), "file"));
        assertThat(file.plan().running()).as("the file has not taken the end").isTrue();
        assertThat(file.variants()).as("nothing late in it").hasSize(1);
        assertThat(kept(p.plans())).as("the ended plan's variants").isEmpty();
        assertThat(refusal(() -> p.plans().removeVariant("kept", PROJECT)).name())
                .as("a removal after the end")
                .isEqualTo("NoPlan");
        assertThat(refusal(() -> p.plans().takeVariant(seen.revision(), "kept", PROJECT)).name())
                .as("a take-over after the end")
                .isEqualTo("NoPlan");
    }

    @Test
    void aKeepThatMeetsAChangeOfThePlanIsRefused() {
        // Harm: a variant is kept as computed at a revision the plan has left.
        final PlanTest.Planned p = planned();
        final long seen = p.plan().revision();
        p.record.beforeRewrite = () -> p.plans().rename(seen, "Night", PROJECT);

        assertThat(refusal(() -> p.plans().keepVariant(seen, "late", wip(1), PROJECT)).name())
                .as("the refusal")
                .isEqualTo("PlanChanged");
        assertThat(kept(p.plans())).as("nothing kept").isEmpty();
    }

    @Test
    void aVariantIsRemovedByItsNameAloneAndANameThePlanDoesNotKeepIsRefused() {
        // Harm: the wrong variant is lost, or a removal that did nothing reads as done.
        final PlanTest.Planned p = planned();
        keep(p, "a", wip(1));
        keep(p, "b", wip(2));
        final Plan seen = p.plan();

        p.plans().removeVariant("a", PROJECT);

        assertThat(names(p.plans())).as("what is left").containsExactly("b");
        assertThat(p.plan()).as("the plan").isEqualTo(seen);
        assertThat(refusal(() -> p.plans().removeVariant("a", PROJECT)).name())
                .as("a name not kept")
                .isEqualTo("NoVariant");
        assertThat(refusal(() -> p.plans().removeVariant("two\nlines", PROJECT)).name())
                .as("a name against the rules")
                .isEqualTo("InvalidInput");
    }

    @Test
    void pagesHoldWholeVariantsByNameAndSkipNone() {
        // Harm: a reader misses a variant between two pages, or never gets past a long one.
        final PlanTest.Planned p = planned();
        List.of("c", "a", "b").forEach(name -> keep(p, name, wip(1)));

        final Plans.VariantPage two = p.plans().variants(null, 21, variant -> 10, PROJECT);
        final Plans.VariantPage last = p.plans().variants(two.next(), 21, variant -> 10, PROJECT);
        final Plans.VariantPage tooLong = p.plans().variants("a", 5, variant -> 10, PROJECT);

        assertThat(two.variants())
                .as("two fit")
                .extracting(PlanVariant::name)
                .containsExactly("a", "b");
        assertThat(two.next()).as("the next starts after").isEqualTo("b");
        assertThat(last.variants())
                .as("the rest")
                .extracting(PlanVariant::name)
                .containsExactly("c");
        assertThat(last.next()).as("the last page").isNull();
        assertThat(tooLong.variants())
                .as("one alone, longer than a page")
                .extracting(PlanVariant::name)
                .containsExactly("b");
    }

    @Test
    void aChangeBesideThePlanThatThrowsLeavesTheFileWhole() {
        // Harm: a refused change leaves half of it in the plan's file, or the next write puts it
        // there.
        final PlanTest.Planned p = planned();
        keep(p, "kept", wip(1));
        final PlanJournal journal = p.record.plan(p.plan().id());
        final byte[] before = journal.plan();

        assertThatThrownBy(
                        () ->
                                journal.rewrite(
                                        bytes -> {
                                            java.util.Arrays.fill(bytes, (byte) 0);
                                            throw new IllegalStateException("refused");
                                        }))
                .as("what the change threw")
                .isInstanceOf(IllegalStateException.class);

        assertThat(journal.plan()).as("the file").isEqualTo(before);
        p.plans().rename(p.plan().revision(), "Night", PROJECT);
        assertThat(names(p.plans())).as("after a later event").containsExactly("kept");
    }
}
