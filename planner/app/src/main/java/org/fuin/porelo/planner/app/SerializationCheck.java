package org.fuin.porelo.planner.app;

import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.ServiceConfigurationError;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.fuin.porelo.build.api.BuildReaderException;
import org.fuin.porelo.contracts.base.Json;
import org.fuin.porelo.contracts.base.Reading;
import org.fuin.porelo.contracts.base.WireRecord;
import org.fuin.porelo.contracts.planner.AnalysisAnswered;
import org.fuin.porelo.contracts.planner.Plan;
import org.fuin.porelo.contracts.planner.PlansList;
import org.fuin.porelo.contracts.planner.TrackerProblemParameters;
import org.fuin.porelo.issues.api.InstalledIssueTrackers;
import org.fuin.porelo.planner.app.mock.MockPlans;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.ServerTools;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.wire.CollectorRule;
import org.fuin.porelo.wire.LimitFactors;
import org.fuin.porelo.wire.adapter.AdapterDirectory;
import org.jspecify.annotations.Nullable;

/**
 * The executable's check of its own image: every bound type is filled, written and read back, so a
 * type the image cannot bind is found by running the executable, not on a person's computer.
 *
 * <p>Each line names a type and how many values its written form holds, so the executable's answer
 * can be held to the JVM's: a value the image drops shows as a smaller count. The last lines say
 * that the client of an adapter's issues loads, whose contract no class of the planner names, and
 * that the rule for its telemetry is found, without which it is started switched off.
 */
final class SerializationCheck {

    /** The command's name. */
    static final String NAME = "check-serialization";

    /** The exit code when a type is not read back as it was written. */
    static final int FAILED = 1;

    /** How deep records are filled; deeper ones stay empty, so a record that nests itself ends. */
    private static final int DEPTH = 6;

    /**
     * The texts a record is made with, the first it takes kept: a plain word, an issue's reference
     * and a UTC time, for a record that holds one as text, as the work record does.
     */
    private static final List<String> TEXTS =
            List.of("sample", "porelo-ai/sample#1", "2026-01-02T03:04:05Z"); // not-a-citation

    /** An answered block of an analysis's questions, one of them answered before. */
    private static final String ANSWERED =
            """
            {"analysis":{"analysis":"sample","stories":["ST1"],"chat":"sample","revision":1,
            "state":"RUNNING","bound":1,"usage":0,
            "release":{"stock":"sample","tasksWanted":1,"releaseRepositories":[],
            "wholeProject":true,"until":"2026-01-02T03:04:05Z"},
            "agents":[],"points":[],"questions":[],"between":[],"changes":[],"waiting":[],
            "endable":true,"changed":[{"key":"sample","issue":"AB1","part":"SIZE","now":"S","writes":"M"}],
            "notAnalyzed":["AB2"]},
            "answeredAlready":["sample"]}
            """;

    private static final Instant WHEN = Instant.parse("2026-01-02T03:04:05Z");

    private SerializationCheck() {}

    /**
     * Writes and reads back every bound type, one line each, and loads the adapters' client and the
     * rule for its telemetry.
     *
     * @param out where each type's line goes
     * @param err where each failure goes
     * @return 0 when every type came back as it was written and both load, {@value #FAILED}
     *     otherwise
     */
    static int run(final PrintStream out, final PrintStream err) {
        boolean failed = false;
        for (final Class<?> type : BoundTypes.OWN) {
            try {
                out.println(type.getSimpleName() + " " + own(type) + " values");
            } catch (final RuntimeException | LinkageError e) {
                err.println(type.getName() + " is not read back: " + e);
                failed = true;
            }
        }
        final Map<String, Supplier<Integer>> answers = new LinkedHashMap<>();
        answers.put("Plan", () -> answer(resource(MockPlans.PLAN), Plan::read));
        answers.put("PlansList", () -> answer(resource(MockPlans.PLANS), PlansList::read));
        answers.put(
                "TrackerProblemParameters",
                () -> answer("{\"item\":\"AB1\"}", TrackerProblemParameters::read));
        answers.put("AnalysisAnswered", () -> answer(ANSWERED, AnalysisAnswered::read));
        for (final Map.Entry<String, Supplier<Integer>> each : answers.entrySet()) {
            try {
                out.println(each.getKey() + " " + each.getValue().get() + " values");
            } catch (final RuntimeException | LinkageError e) {
                err.println(each.getKey() + " is not read back: " + e);
                failed = true;
            }
        }
        try {
            loadAdapterClient();
            out.println("InstalledIssueTrackers loads");
        } catch (final RuntimeException | LinkageError e) {
            err.println("InstalledIssueTrackers does not load: " + e);
            failed = true;
        }
        try {
            if (ServiceLoader.load(CollectorRule.class).findFirst().isPresent()) {
                out.println("CollectorRule loads");
            } else {
                err.println("CollectorRule is not found");
                failed = true;
            }
        } catch (final ServiceConfigurationError e) {
            err.println("CollectorRule cannot be made: " + e.getMessage());
            failed = true;
        }
        return failed ? FAILED : 0;
    }

    /**
     * Loads the client of an adapter's issues with the contract it calls by. It is asked for an
     * adapter nobody installed, so it refuses once it is loaded, and starts nothing.
     */
    private static void loadAdapterClient() {
        try {
            new InstalledIssueTrackers(
                            "none",
                            AdapterDirectory.standard(Path.of("none")),
                            Path.of("none.sock"),
                            LimitFactors.DEFAULT)
                    .close();
        } catch (final BuildReaderException e) {
            // The refusal of an adapter that is not installed: the client itself is there.
        }
    }

    /** Writes a filled record with the planner's JSON, and reads it back. */
    private static int own(final Class<?> type) {
        final Object sample = sample(type);
        final String written = WorkRecord.JSON.writerFor(type).writeValueAsString(sample);
        final Object read = WorkRecord.JSON.readerFor(type).readValue(written);
        if (!sample.equals(read)) {
            throw new IllegalStateException("written " + written + ", read back differently");
        }
        return WorkRecord.JSON.readTree(written).size();
    }

    /**
     * Reads an answer by the contract's own reading, writes it and reads it back: the contract's
     * records need no hint in the image, which this shows on answers that nest most of theirs.
     *
     * @param document the answer as JSON
     * @param reading the record's own reading
     * @return how many members it was written with
     */
    static int answer(
            final String document,
            final Function<@Nullable Object, ? extends Reading<? extends WireRecord>> reading) {
        final WireRecord sample = reading.apply(Json.parse(document)).orThrow();
        final String written = sample.toJson();
        final WireRecord read = reading.apply(Json.parse(written)).orThrow();
        if (!sample.equals(read)) {
            throw new IllegalStateException("written " + written + ", read back differently");
        }
        return sample.toDocument().size();
    }

    /** A resource of the executable's own as text. */
    private static String resource(final String name) {
        try (InputStream in = SerializationCheck.class.getClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException("The build left no " + name);
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (final IOException e) {
            throw new UncheckedIOException("Cannot read " + name, e);
        }
    }

    /**
     * The instance of the planner's own type the check writes and reads back: the outbox and the
     * work record as the planner writes them, every other record with each field filled, including
     * optional and nullable fields whose loss must change the count.
     *
     * @param type the type
     * @return its sample
     */
    static Object sample(final Class<?> type) {
        return type == CommandOutbox.Document.class
                ? outbox()
                : type == WorkRecord.Document.class
                        ? workRecord()
                        : Objects.requireNonNull(fill(type, 0), type.getName());
    }

    /**
     * A work record as the planner writes it, its runs filled and one keeping an issue's place with
     * the answer read there and its times, which the filled runs cannot hold: a place takes exactly
     * one member, and an answer's commits and times their own forms.
     *
     * @return the record
     */
    static WorkRecord.Document workRecord() {
        final WorkRecord.Document filled =
                (WorkRecord.Document)
                        Objects.requireNonNull(fill(WorkRecord.Document.class, 0), "work record");
        final ReviewOpen answer =
                new ReviewOpen(
                        "0123456789abcdef0123456789abcdef01234567",
                        ReviewOpen.Decision.RETURNED,
                        null,
                        null,
                        WHEN,
                        List.of(new ReviewOpen.Point("thread", "a.txt", 3, "owner", WHEN)),
                        1,
                        0,
                        true,
                        null,
                        "v1");
        final IssuePlace place =
                new IssuePlace(
                        RunPlace.gate("sample", "task"),
                        false,
                        "task",
                        List.of("00000000-0000-0000-0000-000000000002"),
                        IssuePlace.Review.of(answer));
        // A forwarded push names the branch its commit landed on, not a commit.
        final IssuePlace forwarded =
                new IssuePlace(
                                RunPlace.gate(null, "task"),
                                false,
                                "task",
                                List.of("00000000-0000-0000-0000-000000000003"),
                                IssuePlace.Review.of(
                                        new ReviewOpen(
                                                "0123456789abcdef0123456789abcdef01234567",
                                                ReviewOpen.Decision.APPROVED,
                                                "89abcdef0123456789abcdef0123456789abcdef",
                                                "main",
                                                WHEN,
                                                List.of(),
                                                0,
                                                0,
                                                true,
                                                null,
                                                "v2")))
                        .reviewing("0123456789abcdef0123456789abcdef01234567")
                        // A run the person started by hand works at the forwarded place.
                        .runAgain(WHEN.toString());
        final Map<String, Run> runs = new LinkedHashMap<>(filled.runs());
        final Run plain =
                new Run(
                        "00000000-0000-0000-0000-000000000003",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        List.of(),
                        WHEN.toString(),
                        List.of(),
                        Map.of("AA4", NextStep.Progress.start(2)),
                        false,
                        false,
                        null);
        // A story's run of a plan beside its run of no plan, each under its own key.
        runs.put(
                "ST1@plan-1",
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        "plan-1",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        List.of(),
                        WHEN.toString(),
                        List.of(rework(), review()),
                        Map.of(
                                "AA1",
                                NextStep.Progress.start(2),
                                "AA2",
                                NextStep.Progress.start(2)),
                        false,
                        false,
                        null,
                        Map.of("AA1", place, "AA2", forwarded),
                        List.of(REWORK, REVIEW),
                        List.of("AA3"),
                        Map.of("AA3", List.of("AA1")),
                        List.of("AA1"),
                        "AA1",
                        WHEN.toString(),
                        "analysis-1",
                        new org.fuin.porelo.planner.core.work.Claim(
                                Map.of("AA1", "Backlog"), false, true, Map.of("AA1", "since")),
                        new org.fuin.porelo.planner.core.work.FailedStart(plain)));
        runs.put("ST1", plain);
        return new WorkRecord.Document(
                filled.version(),
                filled.project(),
                filled.repository(),
                filled.branch(),
                filled.generation(),
                runs,
                filled.results(),
                // A sample line of the generic fill is not an event the record could carry.
                Map.of(
                        "plan-1",
                        List.of(
                                new org.fuin.porelo.planner.store.PlanStore.Line(
                                        1, "{\"revision\":1,\"kind\":\"PLAN_STARTED\"}"))),
                Map.of(
                        "plan-2",
                        new org.fuin.porelo.planner.core.work.Marking(
                                List.of("00000000-0000-0000-0000-000000000006"),
                                List.of("AA1", "AA2"),
                                Map.of("AA2", List.of("AA1")),
                                new org.fuin.porelo.planner.core.work.Marking.Adding(
                                        "00000000-0000-0000-0000-000000000006",
                                        Map.of("AA1", List.of("AA3"))),
                                new org.fuin.porelo.planner.core.work.Marking.Joining(
                                        "ST1", List.of("AA2")))),
                new org.fuin.porelo.planner.core.work.MovesRead(
                        7,
                        Map.of(
                                "ST1@plan-1",
                                Map.of(
                                        "AA1",
                                        new org.fuin.porelo.planner.core.work.MovesRead.Asked(
                                                "FAILED", false)))),
                Map.of(
                        "AA1",
                        new org.fuin.porelo.planner.core.work.IssueBuild(
                                "00000000-0000-0000-0000-000000000002",
                                "task",
                                "sample",
                                List.of(
                                        new NextStep.Landing(
                                                "work/sample",
                                                "refs/porelo/landed/task/work/sample",
                                                "origin/landed/task/work/sample",
                                                "0123456789abcdef0123456789abcdef01234567")),
                                "https://forge.example/sample/pull/7",
                                false,
                                "00000000-0000-0000-0000-000000000003")),
                Map.of("AA1", new org.fuin.porelo.planner.core.work.RefusedStarts("plan-1", 1)),
                Map.of(
                        "plan-1/AA1",
                        new org.fuin.porelo.planner.core.work.DeputyItem(
                                7,
                                Map.of("RETRY_START", 1),
                                new org.fuin.porelo.planner.core.work.DeputyItem.Last(
                                        "RETRY_START",
                                        "2026-07-25T10:00:00Z",
                                        "The forge answers again.",
                                        "START_REFUSED",
                                        "deputy",
                                        "00000000-0000-0000-0000-000000000006",
                                        "1",
                                        "7",
                                        2,
                                        true))),
                Map.of("plan-1", deputy()),
                Map.of("plan-1", deputy()),
                Map.of(
                        "00000000-0000-0000-0000-000000000004",
                        new org.fuin.porelo.planner.core.work.ReportedTask(
                                "plan-1",
                                "task",
                                List.of("AA1"),
                                "deputy",
                                "00000000-0000-0000-0000-000000000005",
                                "00000000-0000-0000-0000-000000000004.0.0",
                                org.fuin.porelo.planner.core.work.ReportedTask.Finding.STALLED,
                                64L,
                                60L,
                                null,
                                "No sign of work.",
                                java.time.Instant.parse("2026-07-25T10:00:00Z"),
                                org.fuin.porelo.planner.core.work.ReportedTask.Stage.STOPPED,
                                2)),
                Map.of("00000000-0000-0000-0000-000000000007", split()),
                Map.of(
                        "00000000-0000-0000-0000-000000000011",
                        new org.fuin.porelo.planner.core.work.BoardStart(WHEN, "ST1")));
    }

    /** A split of a story of which one issue was made and one was refused. */
    private static org.fuin.porelo.planner.core.work.StorySplit split() {
        return new org.fuin.porelo.planner.core.work.StorySplit(
                "00000000-0000-0000-0000-000000000007",
                "plan-1",
                "ST1",
                "assistant",
                "00000000-0000-0000-0000-000000000008",
                "Too big.",
                2,
                "0".repeat(64),
                List.of(
                        new org.fuin.porelo.planner.core.work.StorySplit.Part(
                                "00000000-0000-0000-0000-000000000009",
                                "One",
                                "It is so.",
                                "alpha",
                                30,
                                "AA1",
                                null,
                                true),
                        new org.fuin.porelo.planner.core.work.StorySplit.Part(
                                "00000000-0000-0000-0000-000000000010",
                                "Two",
                                "It is so.",
                                "alpha",
                                20,
                                null,
                                "{}",
                                false)),
                3L,
                true);
    }

    /** A plan's deputy that ran before and runs again, with an answer and a report. */
    private static org.fuin.porelo.planner.core.work.PlanDeputy deputy() {
        final Instant at = Instant.parse("2026-01-01T00:00:00Z");
        return new org.fuin.porelo.planner.core.work.PlanDeputy(
                new org.fuin.porelo.planner.core.work.PlanDeputy.Current(
                        "00000000-0000-0000-0000-000000000006",
                        READING,
                        at,
                        "sample-deputy",
                        at,
                        at,
                        at,
                        org.fuin.porelo.planner.core.work.PlanDeputy.Why.SILENT),
                at,
                List.of(
                        new org.fuin.porelo.planner.core.work.PlanDeputy.Ran(
                                at, at, "00000000-0000-0000-0000-000000000005"),
                        new org.fuin.porelo.planner.core.work.PlanDeputy.Ran(
                                at, null, "00000000-0000-0000-0000-000000000006")),
                List.of(
                        org.fuin.porelo.planner.core.work.PlanDeputy.Act.answer(
                                at, "AA1", "REWORK"),
                        org.fuin.porelo.planner.core.work.PlanDeputy.Act.report(
                                at, "AA1", "STALLED", "STOPPED")),
                true,
                List.of(
                        new org.fuin.porelo.planner.core.work.PlanDeputy.Switch(at, true),
                        new org.fuin.porelo.planner.core.work.PlanDeputy.Switch(at, false),
                        new org.fuin.porelo.planner.core.work.PlanDeputy.Switch(at, true)));
    }

    /** The id of the author's rework a read of its kept push offered. */
    static final String REWORK = "00000000-0000-0000-0000-000000000004";

    /** The id of the reading of the author's push at its gate push, offered beside the rework. */
    static final String REVIEW = "00000000-0000-0000-0000-000000000005";

    /** A role that builds: it pushes its own work with the project's services. */
    static final Role BUILDING =
            new Role(
                    "author",
                    Role.End.PUSHES_WORK,
                    Role.Workspace.OWN,
                    false,
                    true,
                    List.of(Role.Right.PUSH, Role.Right.REPLY),
                    List.of(
                            new ServerTools(
                                    "sample",
                                    List.of("getSample"),
                                    List.of("list.*"),
                                    ServerTools.Access.READ,
                                    new ServerTools.Names(List.of("sample"), List.of("sample/.*")),
                                    new ServerTools.Names(List.of("ask"), List.of("ask.*")),
                                    true)));

    /** A role that reads another task's work at its place and gives points there. */
    static final Role READING =
            new Role(
                    "reviewer",
                    Role.End.GIVES_POINTS,
                    Role.Workspace.FOREIGN,
                    false,
                    false,
                    List.of(Role.Right.REPLY, Role.Right.OPEN_THREADS));

    /** An author's rework offered at its kept push, as a read of that place offers it. */
    private static Offer rework() {
        final WorkOrder.Task task =
                new WorkOrder.Task(
                                "sample",
                                List.of("AA1"),
                                BUILDING,
                                "agent",
                                "model",
                                null,
                                "AGENT",
                                "Answer each point open at the gate push task.",
                                List.of(),
                                "",
                                null,
                                null,
                                List.of(),
                                Map.of())
                        .again(RunPlace.gate(null, "task"));
        return offer(
                REWORK,
                task,
                new WorkRule(
                        List.of("Reading"),
                        "Review",
                        "Reading",
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Rework {issues}",
                        Map.of("agent", "model"),
                        Map.of(),
                        null,
                        BUILDING),
                "Reworking",
                new NextStep.Settings("AGENT", "agent", "model"),
                new StartRefusal(
                        "AdapterNotInstalled", Map.of("adapter", "maven"), "Not installed."));
    }

    /** A reading of the author's work at its gate push, which it reads through that place. */
    private static Offer review() {
        final WorkOrder.Task task =
                new WorkOrder.Task(
                                "sample",
                                List.of("AA1"),
                                READING,
                                "agent",
                                "model",
                                null,
                                "AGENT",
                                "Read the work at the gate push task.",
                                List.of(),
                                "",
                                null,
                                null,
                                List.of(),
                                Map.of())
                        .at(RunPlace.gate(null, "task"));
        return offer(
                REVIEW,
                task,
                new WorkRule(
                        List.of("Review"),
                        "Reading",
                        null,
                        "Reworking",
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Read {issues}",
                        Map.of("agent", "model"),
                        Map.of(),
                        null,
                        READING),
                "Reading");
    }

    /** An offer no person chose settings for and Porelo refused no start of. */
    private static Offer offer(
            final String id, final WorkOrder.Task task, final WorkRule rule, final String state) {
        return new Offer(
                id,
                task,
                new NextStep.Binding("ST1", "sample", List.of("AA1"), false, state, "AGENT", rule),
                "OFFERED",
                null,
                null,
                null,
                null,
                null,
                "",
                List.of(),
                List.of(),
                null);
    }

    private static Offer offer(
            final String id,
            final WorkOrder.Task task,
            final WorkRule rule,
            final String state,
            final NextStep.Settings rework,
            final StartRefusal refusal) {
        return new Offer(
                id,
                task,
                new NextStep.Binding("ST1", "sample", List.of("AA1"), false, state, "AGENT", rule),
                "OFFERED",
                null,
                null,
                null,
                null,
                null,
                "",
                List.of(),
                List.of(),
                null,
                false,
                "",
                rework,
                refusal,
                new org.fuin.porelo.planner.core.work.Claim(
                        Map.of("AA1", state),
                        true,
                        true,
                        Map.of("AA1", "since 2026-01-05T08:00:00Z")),
                Map.of("ST1", "story-version", "AA1", "issue-version"));
    }

    /**
     * An outbox as the planner writes it: a command held for every refusal kind it keeps, each with
     * the try that ended there, one in every other state, a group kept from another source, and a
     * task's done command with its record due.
     *
     * @return the outbox
     */
    static CommandOutbox.Document outbox() {
        final CommandOutbox.Changes changes =
                (CommandOutbox.Changes)
                        Objects.requireNonNull(fill(CommandOutbox.Changes.class, 1), "changes");
        final List<CommandOutbox.Entry> entries = new ArrayList<>();
        for (final String kind : new java.util.TreeSet<>(CommandOutbox.REASONS)) {
            entries.add(
                    entry(
                            entries.size(),
                            changes,
                            entries.size() % 2 == 0
                                    ? CommandOutbox.State.HELD
                                    : CommandOutbox.State.REFUSED,
                            new CommandOutbox.Why(kind, "AA1", "")));
        }
        // A text edit with sections as the outbox keeps them: by heading in the parts, in order.
        final Map<String, String> sections = new java.util.LinkedHashMap<>();
        sections.put(CommandOutbox.SECTION + "The shape", "One window.");
        sections.put(CommandOutbox.SECTION + "Why", "");
        entries.add(
                entry(
                        entries.size(),
                        new CommandOutbox.Changes(
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of(),
                                Map.of("kind", "STORY"),
                                sections,
                                List.of(),
                                List.of(),
                                false,
                                List.of(),
                                List.of(),
                                "",
                                List.of()),
                        CommandOutbox.State.QUEUED,
                        CommandOutbox.Why.NONE));
        for (final CommandOutbox.State state :
                List.of(
                        CommandOutbox.State.QUEUED,
                        CommandOutbox.State.IN_FLIGHT,
                        CommandOutbox.State.DONE)) {
            entries.add(entry(entries.size(), changes, state, CommandOutbox.Why.NONE));
        }
        return new CommandOutbox.Document(
                CommandOutbox.FORMAT,
                "project",
                new CommandOutbox.Source("https://example.org/store.git", ""),
                entries,
                List.of(
                        new CommandOutbox.Earlier(
                                new CommandOutbox.Source("https://example.org/store.git", "old"),
                                List.of(
                                        entry(
                                                entries.size(),
                                                changes,
                                                CommandOutbox.State.HELD,
                                                new CommandOutbox.Why("Changed", "AA1", ""))))),
                // The done command last, a task's: its record due with what a create made.
                List.of(new CommandOutbox.RecordDue(entries.getLast().id(), "AA2", List.of("AA3"))),
                // A window's group written whole, with the version it left of its item, sent again
                // by the planner on its own after the tracker told nothing.
                List.of(
                        new CommandOutbox.Saved(
                                "00000000-0000-0000-0000-000000000099",
                                "window-1",
                                WHEN,
                                "rev-1",
                                List.of("AA1"),
                                Map.of("AA1", "v2"),
                                CommandOutbox.Note.RESENT,
                                7,
                                "task:project:task-1",
                                CommandOutbox.Why.NONE,
                                Map.of("AA1", "Working"),
                                Map.of("AA1", "Review"),
                                Map.of("AA1", "ST1"),
                                List.of(),
                                Map.of("00000000-0000-0000-0000-000000000099/0", "AA1"),
                                Map.of("AA1", "Working"))),
                7,
                // A group in part: an issue made, a version left and a refusal told.
                List.of(
                        new CommandOutbox.Part(
                                "00000000-0000-0000-0000-000000000098",
                                List.of("00000000-0000-0000-0000-000000000098/1"),
                                Map.of(
                                        "00000000-0000-0000-0000-000000000098/0",
                                        new CommandOutbox.Made("AA2", List.of("AA3"))),
                                Map.of("AA1", "v2"))));
    }

    private static CommandOutbox.Entry entry(
            final int number,
            final CommandOutbox.Changes changes,
            final CommandOutbox.State state,
            final CommandOutbox.Why why) {
        final String group = "00000000-0000-0000-0000-" + String.format("%012d", number);
        return new CommandOutbox.Entry(
                        group,
                        group + "/0",
                        "Write",
                        "AA1",
                        Map.of("AA1", "v1"),
                        changes,
                        state,
                        why,
                        number % 2 == 0,
                        number % 2 == 0,
                        number % 2 == 0 ? "" : "task:walk357:coord",
                        state == CommandOutbox.State.HELD || state == CommandOutbox.State.REFUSED
                                ? List.of(
                                        new CommandOutbox.Try(
                                                WHEN,
                                                state,
                                                why,
                                                new CommandOutbox.Answer(
                                                        422,
                                                        "Validation Failed",
                                                        "C0DE:1234:ABCD")))
                                : List.of(),
                        CommandOutbox.NOW,
                        // A window's or a task's save keeps where its item came from; a run's
                        // nothing.
                        number % 2 == 0 ? Map.of() : Map.of("AA1", "Building"))
                // A task's group queued by no window; a run's by none either: the window's own
                // group stands behind the one written.
                .queued(
                        number % 2 == 0 || number > 2 ? "" : "window-1",
                        number % 2 == 0 || number > 2
                                ? List.of()
                                : List.of("00000000-0000-0000-0000-000000000099"))
                .begun(state == CommandOutbox.State.IN_FLIGHT ? WHEN : CommandOutbox.NOW);
    }

    /** A value of a type with every part set, records filled to {@value #DEPTH} deep. */
    static @Nullable Object fill(final Type type, final int depth) {
        if (type instanceof ParameterizedType parameterized) {
            final Class<?> raw = (Class<?>) parameterized.getRawType();
            final Type[] arguments = parameterized.getActualTypeArguments();
            if (List.class.isAssignableFrom(raw)) {
                return listOf(element(arguments[0], depth + 1));
            }
            if (Set.class.isAssignableFrom(raw)) {
                return setOf(element(arguments[0], depth + 1));
            }
            if (Map.class.isAssignableFrom(raw)) {
                final Map<Object, Object> map = new LinkedHashMap<>();
                final Object key = element(arguments[0], depth + 1);
                final Object value = element(arguments[1], depth + 1);
                if (key != null && value != null) {
                    map.put(key, value);
                }
                return map;
            }
            return fill(raw, depth);
        }
        if (!(type instanceof Class<?> plain)) {
            return "sample";
        }
        return plainValue(plain, depth);
    }

    /**
     * An element of a collection, or none when its record's own rules refuse a value filled without
     * regard to the others, such as a task that must work an issue its run names.
     */
    private static @Nullable Object element(final Type type, final int depth) {
        try {
            return fill(type, depth);
        } catch (final IllegalStateException e) {
            return null;
        }
    }

    private static @Nullable Object plainValue(final Class<?> type, final int depth) {
        if (type == String.class || type == Object.class) {
            return "sample";
        }
        if (type == long.class || type == Long.class) {
            return 7L;
        }
        if (type == int.class || type == Integer.class) {
            return 3;
        }
        if (type == boolean.class || type == Boolean.class) {
            return true;
        }
        if (type == double.class || type == Double.class) {
            return 1.5;
        }
        if (type == float.class || type == Float.class) {
            return 2.5f;
        }
        if (type == BigDecimal.class) {
            return new BigDecimal("4.5");
        }
        if (type == URI.class) {
            return URI.create("https://example.org/sample");
        }
        if (type == Instant.class) {
            return WHEN;
        }
        if (type == OffsetDateTime.class) {
            return WHEN.atOffset(ZoneOffset.UTC);
        }
        if (type == LocalDate.class) {
            return LocalDate.of(2026, 1, 2);
        }
        if (type == UUID.class) {
            return new UUID(1, 2);
        }
        if (type.isEnum()) {
            return type.getEnumConstants()[0];
        }
        if (type.isInterface() && depth <= DEPTH) {
            return BoundTypes.OWN.stream()
                    .filter(made -> !made.isInterface() && type.isAssignableFrom(made))
                    .findFirst()
                    .map(made -> plainValue(made, depth))
                    .orElse(null);
        }
        if (depth > DEPTH || type.isInterface() || type.isArray() || type.isPrimitive()) {
            return null;
        }
        if (type.isRecord()) {
            return record(type, depth);
        }
        return type.getName().startsWith("org.fuin.porelo.") ? bean(type, depth) : null;
    }

    /**
     * A record made through its canonical constructor with each component filled; its text first as
     * a plain word, then as an issue's reference, for a record that holds one.
     */
    private static Object record(final Class<?> type, final int depth) {
        final RecordComponent[] components = type.getRecordComponents();
        final Class<?>[] types = new Class<?>[components.length];
        for (int i = 0; i < components.length; i++) {
            types[i] = components[i].getType();
        }
        final Constructor<?> canonical;
        try {
            canonical = type.getDeclaredConstructor(types);
        } catch (final NoSuchMethodException e) {
            throw new IllegalStateException("cannot make " + type.getName() + ": " + e, e);
        }
        RuntimeException refused = null;
        for (final String text : TEXTS) {
            final Object[] values = new Object[components.length];
            for (int i = 0; i < components.length; i++) {
                final Object value =
                        types[i] == String.class
                                ? text
                                : fill(components[i].getGenericType(), depth + 1);
                values[i] =
                        value == null && types[i].isPrimitive() ? plainValue(types[i], 0) : value;
            }
            try {
                return canonical.newInstance(values);
            } catch (final java.lang.reflect.InvocationTargetException e) {
                refused =
                        new IllegalStateException(
                                "cannot make " + type.getName() + ": " + e.getCause(),
                                e.getCause());
            } catch (final ReflectiveOperationException e) {
                throw new IllegalStateException("cannot make " + type.getName() + ": " + e, e);
            }
        }
        throw Objects.requireNonNull(refused);
    }

    /** A bean made through its constructor, each property set through its setter. */
    private static @Nullable Object bean(final Class<?> type, final int depth) {
        try {
            final Object bean = type.getConstructor().newInstance();
            for (final java.lang.reflect.Method method : type.getMethods()) {
                if (method.getName().startsWith("set")
                        && method.getParameterCount() == 1
                        && method.getReturnType() == void.class) {
                    final Object value = fill(method.getGenericParameterTypes()[0], depth + 1);
                    if (value != null) {
                        method.invoke(bean, value);
                    }
                }
            }
            return bean;
        } catch (final NoSuchMethodException e) {
            return null;
        } catch (final ReflectiveOperationException e) {
            throw new IllegalStateException("cannot make " + type.getName() + ": " + e, e);
        }
    }

    private static List<Object> listOf(final @Nullable Object value) {
        final List<Object> list = new ArrayList<>();
        if (value != null) {
            list.add(value);
        }
        return List.copyOf(list);
    }

    private static Set<Object> setOf(final @Nullable Object value) {
        return value == null ? Set.of() : Set.of(value);
    }
}
