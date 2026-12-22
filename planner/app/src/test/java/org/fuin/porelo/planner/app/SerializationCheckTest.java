package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;

/**
 * Guards the executable's check of its own image: it must write and read back every type the
 * planner binds, so the native executable's answer can be held to the JVM's.
 */
class SerializationCheckTest {

    /** Counts include optional and nullable fields, so a sample that leaves one out fails. */
    private static final Map<Class<?>, Integer> AGENT_ANSWERS =
            Map.ofEntries(
                    Map.entry(org.fuin.porelo.planner.app.answers.Outline.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.StoryList.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.FinishedStory.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.IssueList.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.OutlineStory.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.OutlineIssue.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.IssueParts.class, 16),
                    Map.entry(org.fuin.porelo.planner.app.answers.TextParts.class, 8),
                    Map.entry(org.fuin.porelo.planner.app.answers.Breaches.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.Breach.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.SearchAnswer.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.SearchMatch.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.BatchSaved.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.MovesQueued.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.MoveQueued.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.SaveState.class, 7),
                    Map.entry(org.fuin.porelo.planner.app.answers.HeldSave.class, 14),
                    Map.entry(org.fuin.porelo.planner.app.answers.HeldSaveList.class, 1),
                    Map.entry(org.fuin.porelo.planner.app.answers.SaveQueued.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.QueuedItem.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.ItemResult.class, 7),
                    Map.entry(org.fuin.porelo.planner.app.answers.EditSaved.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.StoryAdded.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.WorkerSaved.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.WorkRules.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PrioritySaved.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.IssueAdded.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.CorrectionSaved.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.ItemRefreshed.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.QueryAnswer.class, 6),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanQueryAnswer.class, 7),
                    Map.entry(org.fuin.porelo.planner.app.answers.QueryColumn.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.TrackerProblem.class, 5),
                    Map.entry(
                            org.fuin.porelo.planner.app.answers.TrackerProblemParameters.class, 43),
                    Map.entry(org.fuin.porelo.planner.app.answers.Board.class, 16),
                    Map.entry(org.fuin.porelo.planner.app.answers.BoardDelta.class, 23),
                    Map.entry(org.fuin.porelo.planner.app.answers.WorkFrame.class, 11),
                    Map.entry(org.fuin.porelo.planner.app.answers.IssueWorkReply.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.ProjectWorkReply.class, 10),
                    Map.entry(org.fuin.porelo.planner.app.answers.ReleaseRepository.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.Plan.class, 13),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanCalibration.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanList.class, 1),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanListed.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanDraft.class, 8),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanDraftModes.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanDraftRelease.class, 6),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanDraftIssue.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanDraftCheck.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanReleased.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanOrder.class, 6),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanBounds.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanStoryBound.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanStory.class, 11),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanBaseline.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanReason.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanPlacement.class, 19),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanPlacements.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanLane.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlansList.class, 1),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanSummary.class, 17),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanSummaryStory.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanSummaryBounds.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanPreview.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanMove.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanSpot.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanEvents.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanEvent.class, 8),
                    Map.entry(org.fuin.porelo.planner.app.answers.PlanMaker.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.Analysis.class, 17),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisMade.class, 4),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisStarted.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisRelease.class, 5),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisAgent.class, 12),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisTask.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisPoint.class, 24),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisQuestion.class, 10),
                    Map.entry(
                            org.fuin.porelo.planner.app.answers.AnalysisQuestionChoicesInner.class,
                            4),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisQuestionAnswer.class, 3),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisBetween.class, 6),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisChangesInner.class, 2),
                    Map.entry(org.fuin.porelo.planner.app.answers.AnalysisProblem.class, 5),
                    Map.entry(
                            org.fuin.porelo.planner.app.answers.AnalysisProblemParameters.class,
                            6));

    @Test
    void aQueryAnswerKeepsEveryKindOfCellThroughTheMapper() {
        // Harm: a cell of a kind the image cannot bind comes back as another, or is dropped.
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        final java.util.List<java.util.List<Object>> rows =
                List.of(
                        java.util.Arrays.asList(
                                "text",
                                7L,
                                1.5,
                                true,
                                null,
                                List.of("a", "b"),
                                "2026-11-01T10:00:00Z"));
        final org.fuin.porelo.planner.app.answers.QueryAnswer answer =
                new org.fuin.porelo.planner.app.answers.QueryAnswer(
                        "r1", "issues", List.of(), rows, 1, null);

        final tools.jackson.databind.JsonNode read =
                json.readTree(json.writeValueAsString(answer)).get("rows").get(0);

        assertThat(read.get(0).isString()).isTrue();
        assertThat(read.get(1).isIntegralNumber()).isTrue();
        assertThat(read.get(2).isFloatingPointNumber()).isTrue();
        assertThat(read.get(3).isBoolean()).isTrue();
        assertThat(read.get(4).isNull()).isTrue();
        assertThat(read.get(5).isArray()).isTrue();
        assertThat(read.get(5).size()).isEqualTo(2);
        assertThat(read.get(6).isString()).as("a time is its ISO-8601 text").isTrue();
        assertThat(read.get(6).asText()).isEqualTo("2026-11-01T10:00:00Z");
        assertThat(read.size()).as("every cell is kept, the null too").isEqualTo(7);
    }

    @Test
    void theCheckWritesAQueryAnswerWithEveryKindOfCellAndReadsItBackAsWritten() throws Exception {
        // Harm: a cell of a kind the native image cannot bind, such as a long beyond an int or a
        // list, read back as another kind while the check holds only strings.
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        for (final Class<?> type :
                List.of(
                        org.fuin.porelo.planner.app.answers.QueryAnswer.class,
                        org.fuin.porelo.planner.app.answers.PlanQueryAnswer.class)) {
            final Object sample = SerializationCheck.sample(type);

            final Object read =
                    json.readerFor(type).readValue(json.writerFor(type).writeValueAsString(sample));

            assertThat(read).as("read back equal, every cell as written").isEqualTo(sample);
            final tools.jackson.databind.JsonNode row = json.valueToTree(read).get("rows").get(0);
            assertThat(row.size()).isEqualTo(6);
            assertThat(row.get(0).isString()).isTrue();
            assertThat(row.get(1).isLong()).as("a long beyond an int").isTrue();
            assertThat(row.get(1).asLong()).isEqualTo(9_000_000_000L);
            assertThat(row.get(2).isDouble()).isTrue();
            assertThat(row.get(3).isBoolean()).isTrue();
            assertThat(row.get(4).isNull()).isTrue();
            assertThat(row.get(5).isArray()).isTrue();
            assertThat(row.get(5).get(1).asText()).isEqualTo("b");
        }
    }

    @Test
    void everyWriteAnswersVersionsSurviveTheSerializationCheck() {
        // Harm: an image drops the map a caller needs as its next write's seen.
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        for (final Class<?> type :
                List.of(
                        org.fuin.porelo.planner.app.answers.EditSaved.class,
                        org.fuin.porelo.planner.app.answers.StoryAdded.class,
                        org.fuin.porelo.planner.app.answers.BatchSaved.class,
                        org.fuin.porelo.planner.app.answers.WorkerSaved.class,
                        org.fuin.porelo.planner.app.answers.PrioritySaved.class,
                        org.fuin.porelo.planner.app.answers.IssueAdded.class,
                        org.fuin.porelo.planner.app.answers.CorrectionSaved.class)) {
            final Object sample = SerializationCheck.sample(type);
            final Object read =
                    json.readerFor(type).readValue(json.writerFor(type).writeValueAsString(sample));
            final tools.jackson.databind.JsonNode versions =
                    json.valueToTree(read).path("versions");
            assertThat(versions.size())
                    .as("%s keeps every version entry", type.getSimpleName())
                    .isEqualTo(1);
            assertThat(versions.path("sample").asText())
                    .as("%s keeps the version value", type.getSimpleName())
                    .isEqualTo("sample");
        }
    }

    @Test
    void sparseProblemParametersRoundTripWithoutUnnamedNullsInTheNativeCheck() {
        // Harm: the image only proves filled parameters, hiding null members in real refusals.
        final var sparse = SerializationCheck.sparseParameters();
        assertThat(sparse.size()).as("one named parameter is checked").isEqualTo(1);
        assertThat(sparse.path("item").asText())
                .as("the named item survives the round trip")
                .isEqualTo("AB1");
    }

    @Test
    void everyBoundTypeIsWrittenAndReadBackAsItWas() {
        // Harm: a type the check leaves out, so a native image that cannot bind it passes.
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();

        final int exit =
                SerializationCheck.run(
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(err, true, StandardCharsets.UTF_8));

        final List<String> lines = out.toString(StandardCharsets.UTF_8).lines().toList();
        assertThat(err.toString(StandardCharsets.UTF_8)).as("no type failed").isEmpty();
        assertThat(exit).as("every type read back").isZero();
        assertThat(lines.stream().map(line -> line.substring(0, line.indexOf(' '))).toList())
                .as("one line per own JSON type")
                .containsExactlyElementsOf(
                        BoundTypes.OWN.stream().map(Class::getSimpleName).toList());
        AGENT_ANSWERS.forEach(
                (type, count) ->
                        assertThat(lines)
                                .as("the check reads back every field of %s", type.getSimpleName())
                                .contains(type.getSimpleName() + " " + count + " values"));
    }

    @Test
    void everyAgentAnswerAndItsPartsAreBoundWithEveryFieldFilled() {
        // Harm: optional fields vanish from a native answer while an empty sample still passes.
        final RuntimeHints hints = new RuntimeHints();
        new BoundTypes.Hints().registerHints(hints, null);

        assertThat(BoundTypes.OWN)
                .as("each answer and its parts have their own check line")
                .containsAll(AGENT_ANSWERS.keySet());
        for (final Map.Entry<Class<?>, Integer> answer : AGENT_ANSWERS.entrySet()) {
            final Class<?> type = answer.getKey();
            assertThat(RuntimeHintsPredicates.reflection().onType(type).test(hints))
                    .as("%s kept for binding", type.getSimpleName())
                    .isTrue();
            assertThat(RuntimeHintsPredicates.reflection().onType(type.arrayType()).test(hints))
                    .as("%s kept as a list element", type.getSimpleName())
                    .isTrue();
            final tools.jackson.databind.JsonNode filled =
                    WorkRecord.JSON.valueToTree(SerializationCheck.sample(type));
            assertThat(filled.size())
                    .as("every field of %s is written", type.getSimpleName())
                    .isEqualTo(answer.getValue());
            for (final java.lang.reflect.RecordComponent field : type.getRecordComponents()) {
                assertThat(filled.path(field.getName()).isMissingNode())
                        .as("%s.%s is written", type.getSimpleName(), field.getName())
                        .isFalse();
                assertThat(filled.path(field.getName()).isNull())
                        .as("%s.%s holds a value", type.getSimpleName(), field.getName())
                        .isFalse();
            }
        }
    }

    /** Both stream answers must retain their unassigned issues in a native image. */
    @Test
    void boardAndDeltaReadBackTheirUnassignedIssuesAndAllReplacementMembers() {
        // Harm: a native stream loses noStory or a delta member while a shallow sample passes.
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        for (final Class<?> type :
                List.of(
                        org.fuin.porelo.planner.app.answers.Board.class,
                        org.fuin.porelo.planner.app.answers.BoardDelta.class)) {
            final Object sample = SerializationCheck.sample(type);
            final String written = json.writerFor(type).writeValueAsString(sample);
            final Object read = json.readerFor(type).readValue(written);
            assertThat(read).as("%s reads back whole", type.getSimpleName()).isEqualTo(sample);
            final tools.jackson.databind.JsonNode tree = json.valueToTree(read);
            assertThat(tree.path("noStory").size())
                    .as("%s keeps an unassigned issue", type.getSimpleName())
                    .isEqualTo(1);
            assertThat(tree.at("/noStory/0/version").asString())
                    .as("the issue's edit basis")
                    .isNotEmpty();
            assertThat(tree.at("/noStory/0/id").asString()).as("the issue's id").isNotEmpty();
        }
    }

    @Test
    void aBatchRefusalReadsBackTheNewProblemParameters() {
        // Harm: a batch hides the text fault or new item's key that a caller needs to repair it.
        final Class<?> type = org.fuin.porelo.planner.app.answers.BatchSaved.class;
        final Object sample = SerializationCheck.sample(type);
        final tools.jackson.databind.json.JsonMapper json =
                tools.jackson.databind.json.JsonMapper.builder().build();
        final String written = json.writerFor(type).writeValueAsString(sample);
        final Object read = json.readerFor(type).readValue(written);
        final tools.jackson.databind.JsonNode parameters =
                json.valueToTree(read).at("/results/0/refusal/parameters");

        assertThat(read).as("the batch including its refusal reads back").isEqualTo(sample);
        for (final String field : List.of("part", "fault", "found", "key")) {
            assertThat(parameters.path(field).asString())
                    .as("the batch refusal keeps %s", field)
                    .isNotEmpty();
        }
    }

    @Test
    void theWorkRecordReadBackHoldsAKeptPlaceWithItsAnswerAndTimes() {
        // Harm: a native image that cannot read back an issue's kept place, its answer's points
        // or their times, which a filled sample leaves empty, so a planner after a restart cannot
        // open its work record.
        final Object sample = SerializationCheck.sample(WorkRecord.Document.class);
        final WorkRecord.Document record =
                WorkRecord.JSON.readValue(
                        WorkRecord.JSON.writeValueAsString(sample), WorkRecord.Document.class);

        assertThat(record).as("the record the check writes reads back as it was").isEqualTo(sample);
        assertThat(
                        record.runs().values().stream()
                                .flatMap(run -> run.places().values().stream())
                                .filter(
                                        place ->
                                                place.place().gatePush() != null
                                                        && place.last() != null
                                                        && !place.last().points().isEmpty())
                                .count())
                .as("one place at a gate push, with an answer holding a point and its time")
                .isEqualTo(1);
        assertThat(
                        record.runs().values().stream()
                                .flatMap(run -> run.places().values().stream())
                                .filter(
                                        place ->
                                                place.last() != null
                                                        && "main".equals(place.last().mergedHead()))
                                .count())
                .as("one place whose push was forwarded, naming the branch its commit landed on")
                .isEqualTo(1);
        assertThat(
                        record.runs().values().stream()
                                .flatMap(run -> run.places().values().stream())
                                .filter(place -> place.again() != null)
                                .count())
                .as("one place a run started by hand works at, with its start")
                .isEqualTo(1);
    }

    @Test
    void theWorkRecordReadBackHoldsAPendingPlanEvent() {
        // Harm: a native image that drops the record's pending plan events, so a restart loses
        // a committed change of a run.
        final Object sample = SerializationCheck.sample(WorkRecord.Document.class);
        final WorkRecord.Document record =
                WorkRecord.JSON.readValue(
                        WorkRecord.JSON.writeValueAsString(sample), WorkRecord.Document.class);

        assertThat(record.planEvents().get("plan-1"))
                .as("the event the check writes, read back with its revision and line")
                .extracting(org.fuin.porelo.planner.store.PlanStore.Line::revision)
                .containsExactly(1L);
    }

    @Test
    void theWorkRecordReadBackHoldsAReworkAReadOfferedAtItsPlaceAndItsStart() throws Exception {
        // Harm: a native image that cannot read back the author's role and place of a rework a
        // read offered, or which offers a read made, so a planner after a restart never
        // starts it, or starts the author at a push of its own.
        final Object sample = SerializationCheck.sample(WorkRecord.Document.class);
        final WorkRecord.Document record =
                WorkRecord.JSON.readValue(
                        WorkRecord.JSON.writeValueAsString(sample), WorkRecord.Document.class);
        final org.fuin.porelo.planner.core.work.Run run = record.runs().get("ST1@plan-1");

        assertThat(record.runs())
                .as("a story's run of a plan and its run of no plan, each under its key")
                .containsKeys("ST1@plan-1", "ST1");
        assertThat(run.placeOffers())
                .as("the read's offers")
                .containsExactly(SerializationCheck.REWORK, SerializationCheck.REVIEW);
        final org.fuin.porelo.planner.core.work.Offer rework =
                run.offers().stream()
                        .filter(o -> o.id().equals(SerializationCheck.REWORK))
                        .findFirst()
                        .orElseThrow();
        assertThat(
                        List.of(
                                rework.arguments().role(),
                                rework.arguments().again(),
                                rework.arguments().place()))
                .as("its role, offered again, and its place")
                .containsExactly(
                        SerializationCheck.BUILDING,
                        true,
                        org.fuin.porelo.planner.core.RunPlace.gate(null, "task"));
        assertThat(
                        run.offers().stream()
                                .filter(o -> o.id().equals(SerializationCheck.REVIEW))
                                .map(o -> o.binding().role())
                                .toList())
                .as("the reading's role, read back by its name and parts")
                .containsExactly(SerializationCheck.READING);
        assertThat(run.places().values().stream().flatMap(place -> place.authorRuns().stream()))
                .as("no kept place counts the offered rework as an author run")
                .doesNotContain(SerializationCheck.REWORK);
        final var work = WorkAnswers.knownWork(run, issue -> false);
        assertThat(work.starts())
                .as("the planner's starts of the rework and the reading")
                .extracting(
                        start -> start.offer(), start -> start.role().name(), start -> start.task())
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(
                                SerializationCheck.REWORK, "author", "task"),
                        org.assertj.core.groups.Tuple.tuple(
                                SerializationCheck.REVIEW, "reviewer", null));
        assertThat(
                        WorkRecord.JSON.writeValueAsString(
                                new org.fuin.porelo.planner.app.answers.TaskEventReply(
                                        "", work, List.of())))
                .as("the work answer with its start is written")
                .contains(SerializationCheck.REWORK, SerializationCheck.REVIEW);
    }

    @Test
    void theWorkRecordWrittenHoldsAFollowedOfferAndAMark() {
        // Harm: a native image that cannot read back the reports taken, so a planner after a
        // restart reads every report again and saves its idea twice.
        final WorkRecord.Document sample =
                (WorkRecord.Document) SerializationCheck.sample(WorkRecord.Document.class);

        assertThat(sample.followed()).as("a followed offer").isNotEmpty();
        assertThat(sample.reports()).as("a mark").isNotEmpty();
        assertThat(sample.ideas()).as("a report's idea").isNotEmpty();
    }

    @Test
    void theOutboxReadBackHoldsEveryRefusalKindAndEveryState() {
        // Harm: a native image that cannot read back an outbox holding a kind the check never
        // wrote, so a planner after a restart cannot open its saves.
        final CommandOutbox.Document outbox = SerializationCheck.outbox();

        assertThat(
                        java.util.stream.Stream.concat(
                                        outbox.entries().stream(),
                                        outbox.earlier().stream()
                                                .flatMap(kept -> kept.entries().stream()))
                                .map(entry -> entry.why().name())
                                .filter(name -> !name.isEmpty()))
                .as("every refusal kind the outbox keeps")
                .containsAll(CommandOutbox.REASONS);
        assertThat(outbox.entries().stream().map(CommandOutbox.Entry::state))
                .as("every state")
                .contains(CommandOutbox.State.values());
        assertThat(outbox.earlier()).as("a group kept from another source").isNotEmpty();
        assertThat(
                        WorkRecord.JSON
                                .readValue(
                                        WorkRecord.JSON.writeValueAsBytes(outbox),
                                        CommandOutbox.Document.class)
                                .recordsDue())
                .as("a record due with what a create made, read back")
                .anySatisfy(
                        mark -> {
                            assertThat(mark.made()).isNotEmpty();
                            assertThat(mark.issues()).isNotEmpty();
                        });
        assertThat(BoundTypes.OWN)
                .as("the outbox has its own check line")
                .contains(CommandOutbox.Document.class);
    }

    @Test
    void theExecutableRunsTheCheckBeforeAnythingElse() {
        // Harm: a check that starts the server, so the native test waits on a planner instead.
        final ByteArrayOutputStream out = new ByteArrayOutputStream();

        final java.util.OptionalInt exit =
                PlannerApplication.work(
                        new String[] {SerializationCheck.NAME},
                        new PrintStream(out, true, StandardCharsets.UTF_8),
                        new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));

        assertThat(exit).as("answered without the server").hasValue(0);
        assertThat(out.toString(StandardCharsets.UTF_8))
                .as("the check's lines")
                .contains(" values");
    }
}
