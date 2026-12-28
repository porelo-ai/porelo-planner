package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.wire.CollectorRule;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Guards the executable's check of its own image: it must write and read back every type the
 * planner binds, so the native executable's answer can be held to the JVM's.
 */
class SerializationCheckTest {

    @Test
    void aQueryAnswerKeepsEveryKindOfCell() {
        // Harm: a cell of one kind is answered as another, or is dropped.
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
        final org.fuin.porelo.contracts.planner.QueryAnswer answer =
                new org.fuin.porelo.contracts.planner.QueryAnswer(
                        "r1", "issues", List.of(), rows, 1, null);

        final tools.jackson.databind.JsonNode read =
                json.readTree(answer.toJson()).get("rows").get(0);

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
    void sparseProblemParametersRoundTripWithoutUnnamedNullsInTheNativeCheck() {
        // Harm: the image only proves filled parameters, hiding null members in real refusals.
        assertThat(
                        SerializationCheck.answer(
                                "{\"item\":\"AB1\"}",
                                org.fuin.porelo.contracts.planner.TrackerProblemParameters::read))
                .as("the one named parameter is written, no other")
                .isEqualTo(1);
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
                .as(
                        "one line per own JSON type, the answers read by the contract, the adapters' client, its rule")
                .containsExactlyElementsOf(
                        java.util.stream.Stream.concat(
                                        BoundTypes.OWN.stream().map(Class::getSimpleName),
                                        java.util.stream.Stream.of(
                                                "Plan",
                                                "PlansList",
                                                "TrackerProblemParameters",
                                                "AnalysisAnswered",
                                                "InstalledIssueTrackers",
                                                "CollectorRule"))
                                .toList());
    }

    /** A rule that is listed and cannot be made. */
    public static final class Unmade implements CollectorRule {

        /** Fails. */
        public Unmade() {
            throw new IllegalStateException("not made");
        }

        @Override
        public @Nullable URI collector(final Map<String, String> settings) {
            return null;
        }
    }

    @Test
    void aRuleThatIsListedButCannotBeMadeIsOneLineOfTheCheck(@TempDir final Path directory)
            throws Exception {
        // Harm: the check of an image ends in a stack trace that names no failed part of it.
        final Path listed = directory.resolve("rules");
        Files.writeString(listed, Unmade.class.getName() + "\n");
        final String services = "META-INF/services/" + CollectorRule.class.getName();
        final Thread thread = Thread.currentThread();
        final ClassLoader own = thread.getContextClassLoader();
        final ByteArrayOutputStream err = new ByteArrayOutputStream();
        final int exit;
        thread.setContextClassLoader(
                new ClassLoader(own) {
                    @Override
                    public Enumeration<URL> getResources(final String name) throws IOException {
                        return services.equals(name)
                                ? Collections.enumeration(List.of(listed.toUri().toURL()))
                                : super.getResources(name);
                    }
                });
        try {
            exit =
                    SerializationCheck.run(
                            new PrintStream(new ByteArrayOutputStream()),
                            new PrintStream(err, true, StandardCharsets.UTF_8));
        } finally {
            thread.setContextClassLoader(own);
        }
        assertThat(exit).as("the exit code").isEqualTo(SerializationCheck.FAILED);
        assertThat(err.toString(StandardCharsets.UTF_8).lines().toList())
                .as("what it says")
                .singleElement()
                .asString()
                .startsWith("CollectorRule cannot be made: ");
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
                                new org.fuin.porelo.contracts.planner.TaskEventReply(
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
