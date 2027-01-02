package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.plan.Bounds;
import org.fuin.porelo.planner.core.plan.Calibration;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.Inputs;
import org.fuin.porelo.planner.core.plan.InputsChange;
import org.fuin.porelo.planner.core.plan.Maker;
import org.fuin.porelo.planner.core.plan.Plan;
import org.fuin.porelo.planner.core.plan.PlanDrafts;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.fuin.porelo.planner.core.plan.PlanFile;
import org.fuin.porelo.planner.core.plan.PlanFold;
import org.fuin.porelo.planner.core.plan.PlanReasons;
import org.fuin.porelo.planner.core.plan.PlanRules;
import org.fuin.porelo.planner.core.plan.PlanState;
import org.fuin.porelo.planner.core.plan.PlanVariant;
import org.fuin.porelo.planner.core.plan.Scope;
import org.fuin.porelo.planner.store.PlanStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** The plan's events and file as JSON, read back as they were written. */
class PlanFileCodecTest {

    private static final Instant AT = Instant.parse("2026-12-10T08:00:00Z");
    private final PlanFileCodec codec = new PlanFileCodec();

    private static PlanEvent started(final long revision) {
        return new PlanEvent(
                revision,
                AT,
                EventKind.PLAN_STARTED,
                Maker.PERSON,
                PlanReasons.STARTED_WORK,
                null,
                "plan-1",
                Map.of(
                        "end", AT.plusSeconds(3600).toString(),
                        "tokens", "600000000",
                        "story", "ST1",
                        "issues", "AA1,AA2"));
    }

    @Test
    void anEventsLineStartsWithItsRevisionWritesNoNullAndReadsBackAsItWas() throws Exception {
        // Harm: the store refuses the line, or a reader meets null members it does not expect.
        final PlanEvent task =
                new PlanEvent(
                        7,
                        AT,
                        EventKind.TASK_STARTED,
                        Maker.task("author", "0b9f8e2e-0000-4000-8000-000000000001"),
                        PlanReasons.TASK_STARTED,
                        null,
                        "0b9f8e2e-0000-4000-8000-000000000001",
                        Map.of("story", "ST1", "run", "r"));

        final String line = codec.line(task);

        assertThat(line).as("the line").startsWith("{\"revision\":7,").doesNotContain("null");
        assertThat(new PlanStore.Line(7, line).line()).as("the store's form").isEqualTo(line);
        assertThat(codec.event(line)).as("read back").isEqualTo(task);
        final JsonNode node = JsonMapper.builder().build().readTree(line);
        assertThat(node.propertyNames())
                .as("the members, in order")
                .containsExactly("revision", "at", "kind", "maker", "reason", "subject", "change");
        assertThat(codec.line(started(0))).as("an unnumbered event").startsWith("{\"revision\":0,");
    }

    @Test
    void anEventOverItsMostBytesIsRefused() {
        // Harm: a line the store cannot append stops every later write of the record.
        final PlanEvent large =
                new PlanEvent(
                        1,
                        AT,
                        EventKind.ISSUE_MOVED,
                        Maker.PLANNER,
                        PlanReasons.SAVED,
                        null,
                        "save",
                        Map.of("items", "x".repeat(PlanStore.MOST_EVENT)));

        assertThatThrownBy(() -> codec.line(large))
                .as("a line over the store's bound")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void thePlansFileTakesTheLogAndReadsBackAsItWasWritten() {
        // Harm: a restart reads another plan than the one written, or none.
        final List<PlanStore.Line> lines = List.of(new PlanStore.Line(1, codec.line(started(1))));

        final byte[] bytes = codec.apply(null, lines, 1);
        final PlanFile file = codec.file(bytes);

        assertThat(file.taken()).as("taken").isEqualTo(1);
        assertThat(file.oldest()).as("oldest").isEqualTo(1);
        final Plan plan = file.plan();
        assertThat(plan).as("the plan").isEqualTo(PlanFold.apply(null, started(1)));
        assertThat(codec.taken(bytes)).as("taken as the journal reads it").isEqualTo(1);
        assertThat(codec.file(codec.file(file))).as("written again").isEqualTo(file);
        assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                .as("the file's head")
                .startsWith("{\"version\":3,\"taken\":1,\"oldest\":1,\"plan\":{");
    }

    @Test
    void theScopeIsOneListOfIssuesEachWithItsStoryAndAnIssueOfNoStoryNamesNone() {
        // Harm: a restart drops an issue of no story from the plan, changes the plan's order of
        // its issues, or gives an issue a story it is not in.
        final PlanEvent joined =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.SCOPE_CHANGED,
                        Maker.PERSON,
                        PlanReasons.STARTED_WORK,
                        null,
                        "BB1",
                        Map.of(PlanFold.ALONE, "true"));
        final byte[] bytes =
                codec.apply(
                        null,
                        List.of(
                                new PlanStore.Line(1, codec.line(started(1))),
                                new PlanStore.Line(2, codec.line(joined))),
                        1);

        final Plan plan = codec.file(bytes).plan();
        assertThat(plan.scope().issues())
                .as("the issues in their order, each with its story or none")
                .containsExactly(
                        new Scope.Entry("AA1", "ST1"),
                        new Scope.Entry("AA2", "ST1"),
                        new Scope.Entry("BB1", null));
        assertThat(plan.baselines())
                .as("the story's and the issue's baselines")
                .containsKeys("ST1", "BB1");
        assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                .as("the scope as one list, no story named for the issue of none")
                .contains(
                        "\"scope\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                + "{\"issue\":\"AA2\",\"story\":\"ST1\"},{\"issue\":\"BB1\"}]");
    }

    @Test
    void aFileOfTheOlderScopeFormIsRefusedAndThePlanIsUnavailableWithWhy() throws Exception {
        // Harm: a file whose scope names stories by their ids is read as a plan of no issue, so the
        // plan silently loses its scope, or it breaks the start without a word of why.
        final byte[] bytes =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(started(1)))), 1);
        final JsonMapper json = JsonMapper.builder().build();
        final tools.jackson.databind.node.ObjectNode node =
                (tools.jackson.databind.node.ObjectNode) json.readTree(bytes);
        final tools.jackson.databind.node.ObjectNode plan =
                (tools.jackson.databind.node.ObjectNode) node.get("plan");
        plan.putObject("scope").putArray("ST1").add("AA1").add("AA2");
        final byte[] older = json.writeValueAsBytes(node);

        assertThatThrownBy(() -> codec.file(older))
                .as("the codec refuses the older form, as it refuses another version")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("older form");
        final org.fuin.porelo.planner.core.plan.MemoryPlanStore store =
                new org.fuin.porelo.planner.core.plan.MemoryPlanStore();
        store.replacePlan(older);
        final org.fuin.porelo.planner.core.plan.PlanJournal journal =
                new org.fuin.porelo.planner.core.plan.PlanJournal(
                        store, codec, PlanStore.Retention.DEFAULT, java.time.Clock.systemUTC());
        assertThatThrownBy(() -> journal.open(List.of()))
                .as("the plan unavailable, with the reason the project's log line names")
                .isInstanceOf(PlanStore.Unavailable.class)
                .hasMessageContaining("cannot be read")
                .hasMessageContaining("older form");
    }

    @Test
    void howFarThePlanReadTheSavesReadsBackWithAMoveOfATaskNamedByItsLabel() {
        // Harm: a restarted plan reads every save again, or its file is refused for a task no
        // offer names.
        final PlanEvent start = started(1);
        final java.util.Map<String, String> change = new java.util.HashMap<>(start.change());
        change.put("saves", "4");
        final PlanEvent reading =
                new PlanEvent(
                        1,
                        start.at(),
                        start.kind(),
                        start.maker(),
                        start.reason(),
                        null,
                        start.subject(),
                        change);
        final PlanEvent moved =
                new PlanEvent(
                        2,
                        start.at(),
                        EventKind.ISSUE_MOVED,
                        Maker.label("task:project:gone"),
                        org.fuin.porelo.planner.core.plan.PlanReasons.MOVED,
                        null,
                        "AA1",
                        java.util.Map.of("save", "g7", "number", "7"));

        final byte[] first =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(reading))), 1);
        final byte[] second =
                codec.apply(first, List.of(new PlanStore.Line(2, codec.line(moved))), 1);

        assertThat(codec.file(first).plan().saves())
                .as("from its start")
                .isEqualTo(new Plan.SavesRead(4, List.of()));
        assertThat(codec.file(second).plan().saves())
                .as("after the move")
                .isEqualTo(new Plan.SavesRead(7, List.of("AA1")));
        assertThat(codec.event(codec.line(moved))).as("the move read back").isEqualTo(moved);
        assertThat(
                        codec.file(
                                        codec.apply(
                                                null,
                                                List.of(
                                                        new PlanStore.Line(
                                                                1, codec.line(started(1)))),
                                                1))
                                .plan()
                                .saves())
                .as("a start that names none")
                .isNull();
    }

    @Test
    void aRenamedPlansNameReadsBackAndAFileWithoutOneReadsWithNone() {
        // Harm: a restart forgets the person's name, or a file written before names were kept no
        // longer loads.
        final PlanEvent renamed =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.PLAN_RENAMED,
                        Maker.PERSON,
                        PlanReasons.RENAMED,
                        null,
                        "plan-1",
                        Map.of(PlanFold.NAME, "The host round"));
        final byte[] bytes =
                codec.apply(
                        null,
                        List.of(
                                new PlanStore.Line(1, codec.line(started(1))),
                                new PlanStore.Line(2, codec.line(renamed))),
                        1);

        assertThat(codec.file(bytes).plan().name()).as("the name read").isEqualTo("The host round");
        final byte[] before =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(started(1)))), 1);
        assertThat(new String(before, java.nio.charset.StandardCharsets.UTF_8))
                .as("a file of a plan never named")
                .doesNotContain("\"name\"");
        assertThat(codec.file(before).plan().name()).as("no name read").isNull();
    }

    @Test
    void aPlacementsTimesAndWhetherItStartsNowAndTheInputsSetReadBackAsWritten() {
        // Harm: a restart forgets which group starts now, its times, or the person's inputs.
        final PlanEvent inputs =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.INPUT_CHANGED,
                        Maker.PERSON,
                        PlanReasons.INPUTS_SET,
                        null,
                        "plan-1",
                        new org.fuin.porelo.planner.core.plan.InputsChange(
                                        List.of("ST1"),
                                        Map.of("alpha", 2),
                                        3,
                                        null,
                                        null,
                                        Map.of("model-a", 500L),
                                        Map.of(
                                                "ST1",
                                                new org.fuin.porelo.planner.core.plan.Bounds
                                                        .StoryBound(2, 90)))
                                .change());
        final PlanEvent timed =
                new PlanEvent(
                        3,
                        AT,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.STORY_ORDER,
                        null,
                        "ST1:alpha",
                        Map.of(
                                "lane", "alpha",
                                "kind", "GROUP",
                                "order", "1",
                                "startsNow", "true",
                                "start", AT.toString(),
                                "end", AT.plusSeconds(600).toString()));
        final PlanEvent atGate =
                new PlanEvent(
                        4,
                        AT,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.WAITS_AT_GATE,
                        null,
                        "ST1:beta",
                        Map.of(
                                "lane",
                                "beta",
                                "kind",
                                "GROUP",
                                "order",
                                "2",
                                "startsNow",
                                "false"));
        final List<PlanStore.Line> lines = new java.util.ArrayList<>();
        for (final PlanEvent event : List.of(started(1), inputs, timed, atGate)) {
            lines.add(new PlanStore.Line(event.revision(), codec.line(event)));
        }

        final Plan plan = codec.file(codec.apply(null, lines, 1)).plan();

        assertThat(plan.placements())
                .as("the placements")
                .containsExactly(
                        new org.fuin.porelo.planner.core.plan.Placement(
                                "ST1:alpha",
                                "alpha",
                                "GROUP",
                                1,
                                PlanReasons.STORY_ORDER,
                                true,
                                AT,
                                AT.plusSeconds(600)),
                        new org.fuin.porelo.planner.core.plan.Placement(
                                "ST1:beta",
                                "beta",
                                "GROUP",
                                2,
                                PlanReasons.WAITS_AT_GATE,
                                false,
                                null,
                                null));
        assertThat(plan.inputs().order()).as("the order").containsExactly("ST1");
        assertThat(plan.inputs().subAgents()).as("the sub-agents").containsEntry("alpha", 2);
        assertThat(plan.inputs().wip()).as("the WIP limit").isEqualTo(3);
        assertThat(plan.bounds().perModel()).as("per model").containsEntry("model-a", 500L);
        assertThat(plan.bounds().storyBounds().get("ST1"))
                .as("the story's bound")
                .isEqualTo(new org.fuin.porelo.planner.core.plan.Bounds.StoryBound(2, 90));
        Plan expected = null;
        for (final PlanEvent event : List.of(started(1), inputs, timed, atGate)) {
            expected = PlanFold.apply(expected, event);
        }
        assertThat(plan).as("the plan as folded").isEqualTo(expected);
    }

    @Test
    void aStepItsNeedsTheCriticalMarkAndAMissingEstimateReadBackAsWritten() {
        // Harm: a restart forgets which group is a step, what a receiver needs, the critical path
        // or that an issue has no estimate.
        final PlanEvent step =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.STORY_ORDER,
                        null,
                        "ST1:AA1:AA1.1",
                        Map.ofEntries(
                                Map.entry("lane", "alpha"),
                                Map.entry("kind", "GROUP"),
                                Map.entry("order", "1"),
                                Map.entry("startsNow", "true"),
                                Map.entry("start", AT.toString()),
                                Map.entry("end", AT.plusSeconds(600).toString()),
                                Map.entry("parent", "ST1:AA1"),
                                Map.entry("step", "AA1.1"),
                                Map.entry("critical", "true"),
                                Map.entry("unestimated", "true")));
        final PlanEvent receiver =
                new PlanEvent(
                        3,
                        AT,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.STORY_ORDER,
                        null,
                        "ST1:AA2",
                        Map.of(
                                "lane", "beta",
                                "kind", "GROUP",
                                "order", "2",
                                "startsNow", "false",
                                "start", AT.plusSeconds(600).toString(),
                                "end", AT.plusSeconds(1200).toString(),
                                "needs", "ST1:AA1:AA1.1,ST0:ZZ1"));
        final List<PlanStore.Line> lines = new java.util.ArrayList<>();
        for (final PlanEvent event : List.of(started(1), step, receiver)) {
            lines.add(new PlanStore.Line(event.revision(), codec.line(event)));
        }

        final byte[] bytes = codec.apply(null, lines, 1);
        final Plan plan = codec.file(bytes).plan();

        assertThat(plan.placements())
                .as("the placements")
                .containsExactly(
                        new org.fuin.porelo.planner.core.plan.Placement(
                                "ST1:AA1:AA1.1",
                                "alpha",
                                null,
                                null,
                                "GROUP",
                                1,
                                PlanReasons.STORY_ORDER,
                                true,
                                AT,
                                AT.plusSeconds(600),
                                "ST1:AA1",
                                "AA1.1",
                                List.of(),
                                true,
                                true),
                        new org.fuin.porelo.planner.core.plan.Placement(
                                "ST1:AA2",
                                "beta",
                                "GROUP",
                                2,
                                PlanReasons.STORY_ORDER,
                                false,
                                AT.plusSeconds(600),
                                AT.plusSeconds(1200),
                                null,
                                null,
                                List.of("ST1:AA1:AA1.1", "ST0:ZZ1"),
                                false));
        assertThat(codec.file(codec.file(codec.file(bytes))))
                .as("written again")
                .isEqualTo(codec.file(bytes));
        assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                .as("a plain placement writes none of them")
                .doesNotContain("\"needs\":[]")
                .doesNotContain("\"critical\":false")
                .doesNotContain("\"unestimated\":false");
    }

    @Test
    void anIssuePlacementsSubLaneAndRepositoryAndThePlansOwnersReadBackAsWritten() {
        // Harm: a restart puts every issue back on its agent's own row, or forgets whose lane a
        // repository is.
        final Map<String, String> change = new java.util.LinkedHashMap<>(started(1).change());
        change.put(PlanFold.OWNERS, "alpha=Planner,beta=Planner");
        final PlanEvent owned =
                new PlanEvent(
                        1,
                        AT,
                        EventKind.PLAN_STARTED,
                        Maker.PLANNER,
                        PlanReasons.STARTED_WORK,
                        null,
                        "plan-1",
                        change);
        final PlanEvent onSubAgent =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.PLACED,
                        Maker.PLANNER,
                        PlanReasons.LANE_FREE,
                        null,
                        "ST1:AA2",
                        Map.of(
                                "lane",
                                "Planner",
                                PlanFold.SUB_LANE,
                                "sub-agent 1",
                                PlanFold.REPOSITORY,
                                "alpha",
                                "kind",
                                "GROUP",
                                "order",
                                "1",
                                "startsNow",
                                "true"));
        final List<PlanStore.Line> lines =
                List.of(
                        new PlanStore.Line(1, codec.line(owned)),
                        new PlanStore.Line(2, codec.line(onSubAgent)));

        final PlanFile file = codec.file(codec.apply(null, lines, 1));

        assertThat(file.plan().placements())
                .as("the placement on the sub-agent's row of its repository's task")
                .extracting(
                        org.fuin.porelo.planner.core.plan.Placement::lane,
                        org.fuin.porelo.planner.core.plan.Placement::subLane,
                        org.fuin.porelo.planner.core.plan.Placement::repository)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple("Planner", "sub-agent 1", "alpha"));
        assertThat(file.plan().bounds().owners())
                .as("the owners")
                .containsEntry("alpha", "Planner")
                .containsEntry("beta", "Planner");
        assertThat(codec.file(codec.file(file))).as("written again").isEqualTo(file);
    }

    @Test
    void aDraftsScopeAndItsStateReadBackAsWrittenAndAnIssueOfNoStoryNamesNone() {
        // Harm: a restart gives a draft's issue another story, or reads the draft as a running
        // plan.
        final Scope drafted =
                new Scope(List.of(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", null)));
        final PlanEvent draft =
                PlanDrafts.drafted("plan-2", drafted, PlanRules.DEFAULT, Maker.PERSON, null, AT)
                        .withRevision(1);

        final byte[] bytes =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(draft))), 1);
        final PlanFile file = codec.file(bytes);

        assertThat(file.plan().state()).as("a draft").isEqualTo(PlanState.DRAFT);
        assertThat(file.plan().scope()).as("the scope").isEqualTo(drafted);
        assertThat(new String(bytes, java.nio.charset.StandardCharsets.UTF_8))
                .as("the story, none named for the issue of no story")
                .contains(
                        "\"scope\":[{\"issue\":\"AA1\",\"story\":\"ST1\"},"
                                + "{\"issue\":\"BB1\"}]");
        assertThat(codec.file(codec.file(file))).as("written again").isEqualTo(file);
    }

    @Test
    void theModesChosenInADraftAndItsReleaseReadBackAsWrittenAndAnOlderFileNamesNone() {
        // Harm: a restart between a release and its orders reads no choice, and orders a story in
        // another mode than the person chose.
        final Scope drafted =
                new Scope(List.of(new Scope.Entry("AA1", "ST1"), new Scope.Entry("BB1", null)));
        final PlanEvent draft =
                PlanDrafts.drafted(
                                "plan-2",
                                drafted,
                                java.util.Map.of("ST1", "AGENT", "BB1", "UNATTENDED"),
                                PlanRules.DEFAULT,
                                Maker.PERSON,
                                null,
                                AT)
                        .withRevision(1);
        final byte[] drafts =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(draft))), 1);
        final PlanFile file = codec.file(drafts);
        final PlanEvent release =
                PlanDrafts.start(
                                file.plan(),
                                PlanRules.DEFAULT,
                                PlanDrafts.Given.of(PlanRules.DEFAULT, AT),
                                Maker.PERSON,
                                null,
                                AT)
                        .withRevision(2);

        final PlanFile released =
                codec.file(
                        codec.apply(
                                drafts, List.of(new PlanStore.Line(2, codec.line(release))), 1));

        assertThat(file.plan().modes())
                .as("the draft's")
                .containsExactlyInAnyOrderEntriesOf(
                        java.util.Map.of("ST1", "AGENT", "BB1", "UNATTENDED"));
        assertThat(released.plan().state()).as("released").isEqualTo(PlanState.RUNNING);
        assertThat(released.plan().modes())
                .as("the released plan's")
                .isEqualTo(file.plan().modes());
        assertThat(codec.file(codec.file(released))).as("written again").isEqualTo(released);
        final PlanEvent none =
                PlanDrafts.drafted("plan-3", drafted, PlanRules.DEFAULT, Maker.PERSON, null, AT)
                        .withRevision(1);
        final byte[] older = codec.apply(null, List.of(new PlanStore.Line(1, codec.line(none))), 1);
        assertThat(new String(older, java.nio.charset.StandardCharsets.UTF_8))
                .as("no member where none was chosen")
                .doesNotContain("\"modes\"");
        assertThat(codec.file(older).plan().modes()).as("none").isEmpty();
    }

    @Test
    void doneWorkReadsBackAsWrittenAndAPlanWithoutAnyNamesNone() {
        // Harm: a restart of the planner takes the done work out of the plan.
        final Scope scope = new Scope(List.of(new Scope.Entry("AA1", "ST1")));
        final PlanEvent draft =
                PlanDrafts.drafted("plan-4", scope, PlanRules.DEFAULT, Maker.PERSON, null, AT)
                        .withRevision(1);
        final byte[] drafts =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(draft))), 1);
        assertThat(new String(drafts, java.nio.charset.StandardCharsets.UTF_8))
                .as("no member where nothing is done")
                .doesNotContain("\"done\"");
        final PlanEvent landed =
                new PlanEvent(
                        2,
                        AT,
                        EventKind.WORK_LANDED,
                        Maker.PLANNER,
                        org.fuin.porelo.planner.core.plan.PlanReasons.WORK_LANDED,
                        null,
                        "offer-1",
                        java.util.Map.of(
                                "story",
                                "ST1",
                                "landed",
                                "AA1",
                                "repository",
                                "alpha",
                                "start",
                                AT.toString(),
                                "end",
                                AT.plusSeconds(60).toString()));

        final PlanFile file =
                codec.file(
                        codec.apply(drafts, List.of(new PlanStore.Line(2, codec.line(landed))), 1));

        assertThat(file.plan().done())
                .as("the work, when and where it was built")
                .containsExactly(
                        new org.fuin.porelo.planner.core.plan.Done(
                                "ST1:AA1", "AA1", "offer-1", "alpha", AT, AT.plusSeconds(60)));
        assertThat(codec.file(codec.file(file))).as("written again").isEqualTo(file);
    }

    @Test
    void theMostPerLaneStandsFromTheDraftThroughItsReleaseEveryInputAndARestart() {
        // Harm: a lane takes four sub-agents again once the plan runs, after the person's or the
        // assistant's next input or after a restart, though its agent found two sensible.
        final Map<String, Integer> most = Map.of("alpha", 2, "beta", 0);
        final PlanEvent draft =
                PlanDrafts.drafted(
                                "plan-2",
                                new Scope(List.of(new Scope.Entry("AA1", "ST1"))),
                                Map.of(),
                                Map.of(),
                                most,
                                PlanRules.DEFAULT,
                                Maker.PERSON,
                                null,
                                AT)
                        .withRevision(1);
        final byte[] drafts =
                codec.apply(null, List.of(new PlanStore.Line(1, codec.line(draft))), 1);
        final Plan drafted = codec.file(drafts).plan();
        final List<PlanStore.Line> lines = new java.util.ArrayList<>();
        lines.add(
                new PlanStore.Line(
                        2,
                        codec.line(
                                PlanDrafts.start(
                                                drafted,
                                                PlanRules.DEFAULT,
                                                PlanDrafts.Given.of(PlanRules.DEFAULT, AT),
                                                Maker.PERSON,
                                                null,
                                                AT)
                                        .withRevision(2))));
        lines.add(
                new PlanStore.Line(
                        3,
                        codec.line(inputs(3, Maker.PERSON, Map.of("wip", "4", "order", "AA1")))));
        final List<Map<String, String>> changes =
                List.of(
                        Map.of("remainingEstimate", "AA1=20"),
                        Map.of("planBlocker", "AA1=AA2"),
                        Map.of("subAgents", "alpha=0"),
                        Map.of("wip", "2"));
        for (final Map<String, String> change : changes) {
            final long revision = lines.size() + 2L;
            lines.add(
                    new PlanStore.Line(
                            revision,
                            codec.line(inputs(revision, Maker.task("assistant", "k"), change))));
        }

        assertThat(drafted.inputs().subAgentsMost()).as("the draft's").isEqualTo(most);
        for (int kept = 1; kept <= lines.size(); kept++) {
            assertThat(
                            codec.file(codec.apply(drafts, lines.subList(0, kept), 1))
                                    .plan()
                                    .inputs()
                                    .subAgentsMost())
                    .as("after revision " + (kept + 1))
                    .isEqualTo(most);
        }
    }

    @Test
    void whatTheAssistantChangedReadsBackBesideWhatThePersonSet() {
        // Harm: after a restart the assistant's limit is taken for the person's, or a blocker and
        // what is left of an issue are lost.
        final List<Map<String, String>> changes =
                List.of(
                        Map.of("remainingEstimate", "AA1=20", "seen", "2"),
                        Map.of("planBlocker", "AA2=AA1", "seen", "3"),
                        Map.of("subAgents", "alpha=1", "seen", "4"),
                        Map.of("wip", "2", "seen", "5"));
        final List<PlanStore.Line> lines = new java.util.ArrayList<>();
        lines.add(new PlanStore.Line(1, codec.line(started(1))));
        lines.add(
                new PlanStore.Line(
                        2,
                        codec.line(
                                inputs(
                                        2,
                                        Maker.PERSON,
                                        Map.of("subAgents", "alpha=3", "wip", "4")))));
        for (final Map<String, String> change : changes) {
            final long revision = lines.size() + 1L;
            lines.add(
                    new PlanStore.Line(
                            revision,
                            codec.line(inputs(revision, Maker.task("assistant", "k"), change))));
        }

        final Plan plan = codec.file(codec.apply(null, lines, 1)).plan();

        assertThat(plan.inputs())
                .as("the inputs read back")
                .isEqualTo(
                        new Inputs(
                                List.of(),
                                Map.of(),
                                Map.of(),
                                Map.of("alpha", 1),
                                2,
                                Map.of(),
                                new Inputs.Person(Map.of("alpha", 3), 4),
                                Map.of("AA1", new Inputs.Remaining(20, AT)),
                                Map.of("AA2", List.of("AA1")),
                                Map.of()));
    }

    @Test
    void whatSplitsUsedOfAStoryIsSummedFromTheirIssuesAloneAndStandsThroughANewBound() {
        // Harm: a changed bound or a restart gives the assistant its whole allowance again, or the
        // person's own issues eat it up, or a large sum turns negative.
        final int most = Integer.MAX_VALUE;
        final List<PlanStore.Line> lines = new java.util.ArrayList<>();
        lines.add(new PlanStore.Line(1, codec.line(started(1))));
        lines.add(bound(2, "ST1=2/90"));
        lines.add(created(3, Map.of("story", "ST1", "minutes", "" + most, "split", "s-1")));
        lines.add(created(4, Map.of("story", "ST1", "minutes", "" + most, "split", "s-1")));
        lines.add(created(5, Map.of("story", "ST1", "save", "save-1", "number", "7")));
        lines.add(bound(6, "ST1=5/200"));

        final Plan plan = codec.file(codec.apply(null, lines, 1)).plan();

        assertThat(plan.bounds().usedOf("ST1"))
                .as("what splits used, read back")
                .isEqualTo(new Bounds.StoryUsed(2, 2L * most));
        assertThat(plan.bounds().storyBounds().get("ST1"))
                .as("the new bound")
                .isEqualTo(new Bounds.StoryBound(5, 200));
        assertThat(plan.bounds().usedOf("ST2"))
                .as("a story nothing was split of")
                .isEqualTo(Bounds.StoryUsed.NONE);
    }

    private PlanStore.Line bound(final long revision, final String bounds) {
        return new PlanStore.Line(
                revision,
                codec.line(inputs(revision, Maker.PERSON, Map.of("storyBounds", bounds))));
    }

    private PlanStore.Line created(final long revision, final Map<String, String> change) {
        return new PlanStore.Line(
                revision,
                codec.line(
                        new PlanEvent(
                                revision,
                                AT,
                                EventKind.ISSUE_CREATED,
                                Maker.task("assistant", "k"),
                                PlanReasons.ISSUE_CREATED,
                                null,
                                "AA" + revision,
                                change)));
    }

    private static PlanEvent inputs(
            final long revision, final Maker maker, final Map<String, String> change) {
        return new PlanEvent(
                revision,
                AT,
                EventKind.INPUT_CHANGED,
                maker,
                PlanReasons.INPUTS_SET,
                null,
                "p",
                change);
    }

    @Test
    void whatThePersonKeepsBesideThePlanStandsThroughEveryLaterEventUntilThePlanEnds() {
        // Harm: a kept variant or the read mark is gone after the plan's next event or a restart,
        // or a variant outlives its plan.
        final PlanVariant variant =
                new PlanVariant(
                        "Two builders, end = Friday",
                        AT,
                        1,
                        new InputsChange(
                                List.of("AA2", "AA1"),
                                Map.of("Planner", 2),
                                3,
                                AT.plusSeconds(7200),
                                500L,
                                Map.of("opus", 400L),
                                Map.of("ST1", new Bounds.StoryBound(1, 30))),
                        Map.of("AA1", new Inputs.Estimate(60, null, "TRACKER")),
                        Map.of(
                                "ST1",
                                new PlanVariant.Ends(AT.plusSeconds(60), null, false),
                                "AA3",
                                new PlanVariant.Ends(AT.plusSeconds(60), AT, true)),
                        new Calibration(1.5, 4, 2, Calibration.Source.MEASURED));
        final PlanFile first =
                codec.file(
                        codec.apply(
                                null, List.of(new PlanStore.Line(1, codec.line(started(1)))), 1));
        final byte[] kept = codec.file(first.withVariants(List.of(variant)).withReadTo(1));

        final PlanFile after = codec.file(codec.apply(kept, List.of(line(2, renamed())), 1));
        final PlanFile ended =
                codec.file(codec.apply(codec.file(after), List.of(line(3, ended())), 1));

        // Harm: the most a variant may take is judged by another length than the file's.
        assertThat(codec.size(variant))
                .as("the variant's length as the file writes it")
                .isEqualTo(
                        codec.file(first.withVariants(List.of(variant))).length
                                - codec.file(first).length
                                - ",\"variants\":[]".length());
        assertThat(after.variants()).as("the variant after a later event").containsExactly(variant);
        assertThat(after.readTo()).as("the mark after a later event").isEqualTo(1);
        assertThat(ended.variants()).as("the variants of an ended plan").isEmpty();
        assertThat(ended.readTo()).as("the mark of an ended plan").isEqualTo(1);
    }

    /** A plan's file as a planner of its version wrote it, made up by hand. */
    static String stored(final String name) throws java.io.IOException {
        try (java.io.InputStream in =
                java.util.Objects.requireNonNull(
                        PlanFileCodecTest.class.getResourceAsStream("/plans/" + name), name)) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    private static byte[] bytes(final String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void aStoredFileOfEachVersionIsRead() throws Exception {
        // Harm: an update of the planner loses every plan an earlier one stored.
        for (int version = 1; version <= PlanFile.VERSION; version++) {
            final PlanFile file = codec.file(bytes(stored("version-" + version + ".json")));

            assertThat(file.plan().state())
                    .as("the plan of version " + version)
                    .isEqualTo(PlanState.RUNNING);
            assertThat(file.taken()).as("taken, version " + version).isEqualTo(1);
            assertThat(file.plan().inputs().person())
                    .as("the person's own limits stay beside those in force, version " + version)
                    .isEqualTo(new Inputs.Person(Map.of("alpha", 3), 4));
            assertThat(file.plan().inputs().wip()).as("in force").isEqualTo(2);
            assertThat(file.plan().inputs().planBlockers()).as("the assistant's").hasSize(1);
            assertThat(file.plan().inputs().subAgentsMost())
                    .as("no lane's most before version 3, version " + version)
                    .isEqualTo(version < 3 ? Map.of() : Map.of("alpha", 2));
        }
    }

    @Test
    void aFileFromBeforeThePersonsOwnLimitsWereKeptTakesThoseInForceAsThePersons()
            throws Exception {
        // Harm: the plan cannot be read, or its assistant goes past the limits the person set.
        final PlanFile file = codec.file(bytes(stored("version-1-before-the-persons-limits.json")));

        assertThat(file.plan().inputs().person())
                .as("the person's limits are those in force")
                .isEqualTo(new Inputs.Person(Map.of("alpha", 1), 2));
        assertThat(file.plan().inputs().remaining()).as("nothing the assistant set").isEmpty();
        assertThat(file.plan().inputs().planBlockers()).as("nor added").isEmpty();
        assertThat(file.plan().scope().ids()).as("the scope").containsExactly("AA1", "BB2");
        assertThat(file.readTo()).as("the person's mark").isEqualTo(1);
    }

    @Test
    void aFileThatCannotBeBroughtToTheNewFormIsRefusedWithItsVersionAndWhy() throws Exception {
        // Harm: nobody can tell from the log why a plan is gone, or it is read as another plan.
        final String newer = stored("version-2.json").replace("\"version\": 2", "\"version\": 99");

        assertThatThrownBy(() -> codec.file(bytes(newer)))
                .as("a newer planner's")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("version 99")
                .hasMessageContaining("newer planner");
        assertThatThrownBy(
                        () ->
                                codec.file(
                                        bytes(
                                                stored(
                                                        "version-1-with-its-scope-by-story"
                                                                + ".json"))))
                .as("the scope of stories by their ids")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("version 1")
                .hasMessageContaining("older form");
    }

    /** A file with every member the codec writes. */
    private static PlanFile complete() {
        final Instant at = Instant.parse("2026-12-20T08:00:00Z");
        final Calibration measured = new Calibration(1.25, 4, 2, Calibration.Source.MEASURED);
        final Map<String, Inputs.Estimate> estimates =
                Map.of("AA1", new Inputs.Estimate(30, 20, "BOARD"));
        final Plan plan =
                new Plan(
                        "plan-1",
                        PlanState.RUNNING,
                        1,
                        at,
                        new Scope(
                                List.of(
                                        new Scope.Entry("AA1", "ST1"),
                                        new Scope.Entry("NS1", null))),
                        new Bounds(
                                Instant.parse("2026-12-22T08:00:00Z"),
                                600_000_000,
                                Map.of("model-a", 500L),
                                Map.of("ST1", new Bounds.StoryBound(2, 90)),
                                Map.of("alpha", "alpha"),
                                Map.of("ST1", new Bounds.StoryUsed(1, 30))),
                        new Inputs(
                                List.of("ST1", "NS1"),
                                estimates,
                                Map.of("NS1", List.of("AA1")),
                                Map.of("alpha", 1),
                                2,
                                Map.of("AA1", "a wait"),
                                new Inputs.Person(Map.of("alpha", 3), 4),
                                Map.of("AA1", new Inputs.Remaining(10, at.plusSeconds(3600))),
                                Map.of("AA1", List.of("NS1")),
                                Map.of("alpha", 2)),
                        List.of(
                                new org.fuin.porelo.planner.core.plan.Placement(
                                        "ST1:AA1:AA2",
                                        "alpha",
                                        "SUB_AGENT_1",
                                        "alpha",
                                        "GROUP",
                                        1,
                                        new org.fuin.porelo.planner.core.plan.Reason(
                                                "LANE_FREE", "The lane is free"),
                                        true,
                                        at,
                                        at.plusSeconds(1800),
                                        "ST1:AA1",
                                        "AA2",
                                        List.of("NS1"),
                                        true,
                                        true)),
                        Map.of(
                                "ST1",
                                new org.fuin.porelo.planner.core.plan.Baseline(
                                        at, at.plusSeconds(1800), at.plusSeconds(2400), 30.0)),
                        Map.of(
                                "ST1",
                                new org.fuin.porelo.planner.core.plan.Forecast(
                                        at.plusSeconds(1800),
                                        at.plusSeconds(3600),
                                        List.of("AA1"),
                                        at.plusSeconds(2100))),
                        List.of(
                                new org.fuin.porelo.planner.core.plan.Reason(
                                        "USAGE_REACHED", "The usage bound is reached")),
                        new org.fuin.porelo.planner.core.plan.Reason(
                                "ENDED_DONE", "Everything is built"),
                        "The host round",
                        new Plan.SavesRead(7, List.of("AA1")),
                        measured,
                        "plan-0",
                        Instant.parse("2026-12-21T08:00:00Z"),
                        Map.of("ST1", "AGENT"));
        final PlanVariant variant =
                new PlanVariant(
                        "fast",
                        at,
                        1,
                        new InputsChange(null, null, 3, null, null, null, null),
                        estimates,
                        Map.of(
                                "ST1",
                                new PlanVariant.Ends(
                                        at.plusSeconds(1800), at.plusSeconds(3600), true)),
                        measured);
        return new PlanFile(1, 1, plan, List.of(variant), 1L);
    }

    @Test
    void theMembersWrittenAreThoseOfTheStoredFileOfTheVersion() throws Exception {
        // Harm: the form changes under the same version, so the next update cannot read it.
        final JsonMapper json = JsonMapper.builder().build();

        assertThat(json.readTree(codec.file(complete())))
                .as(
                        "a changed member needs a new PlanFile.VERSION, a step from the one before"
                                + " and a stored file of the new one; the older files stay")
                .isEqualTo(json.readTree(stored("version-" + PlanFile.VERSION + ".json")));
    }

    private PlanStore.Line line(final long revision, final PlanEvent event) {
        return new PlanStore.Line(revision, codec.line(event.withRevision(revision)));
    }

    private static PlanEvent renamed() {
        return person(EventKind.PLAN_RENAMED, Map.of(PlanFold.NAME, "Night"));
    }

    private static PlanEvent ended() {
        return person(EventKind.PLAN_ENDED, Map.of());
    }

    private static PlanEvent person(final EventKind kind, final Map<String, String> change) {
        return new PlanEvent(
                0, AT, kind, Maker.PERSON, PlanReasons.STARTED_WORK, null, "plan-1", change);
    }
}
