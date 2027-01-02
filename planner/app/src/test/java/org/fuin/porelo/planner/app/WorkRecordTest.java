package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.fuin.porelo.planner.core.HandedResults;
import org.fuin.porelo.planner.core.IssuePlace;
import org.fuin.porelo.planner.core.NextStep;
import org.fuin.porelo.planner.core.ProjectRules;
import org.fuin.porelo.planner.core.ReadingCycle;
import org.fuin.porelo.planner.core.ReviewOpen;
import org.fuin.porelo.planner.core.Role;
import org.fuin.porelo.planner.core.RunPlace;
import org.fuin.porelo.planner.core.Work;
import org.fuin.porelo.planner.core.WorkEnds;
import org.fuin.porelo.planner.core.WorkOrder;
import org.fuin.porelo.planner.core.WorkProposal;
import org.fuin.porelo.planner.core.WorkRefusal;
import org.fuin.porelo.planner.core.WorkRule;
import org.fuin.porelo.planner.core.WorkRun;
import org.fuin.porelo.planner.core.deputy.DeputyRecord;
import org.fuin.porelo.planner.core.deputy.DeputyState;
import org.fuin.porelo.planner.core.work.DeputyItem;
import org.fuin.porelo.planner.core.work.Ended;
import org.fuin.porelo.planner.core.work.IssueBuild;
import org.fuin.porelo.planner.core.work.Offer;
import org.fuin.porelo.planner.core.work.Offered;
import org.fuin.porelo.planner.core.work.PendingSave;
import org.fuin.porelo.planner.core.work.PlanDeputy;
import org.fuin.porelo.planner.core.work.PlanTaskKeys;
import org.fuin.porelo.planner.core.work.RefusedStarts;
import org.fuin.porelo.planner.core.work.ReportedTask;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.core.work.SaveFailure;
import org.fuin.porelo.planner.core.work.Snapshot;
import org.fuin.porelo.planner.core.work.StartRefusal;
import org.fuin.porelo.planner.store.CallHold;
import org.fuin.porelo.planner.store.Risk;
import org.fuin.porelo.planner.store.files.PrivateFiles;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

class WorkRecordTest {
    private static final String MADE_UP_ISSUE = "AB01"; // not-a-citation: a made-up issue

    @TempDir Path directory;

    @Test
    void aLatestReadSeesWholeGenerationsWhileTheWriterHoldsTheLock() throws Exception {
        // Prevents a busy planner from blocking details or serving a half-written work record.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var replacing = new CountDownLatch(1);
        final var published = new CountDownLatch(1);
        final var replace = new CompletableFuture<Void>();
        final var release = new CompletableFuture<Void>();
        final var replacements = new AtomicInteger();
        final DurableFile.Replace paused =
                (written, target) -> {
                    if (replacements.incrementAndGet() == 2) {
                        replacing.countDown();
                        replace.orTimeout(30, java.util.concurrent.TimeUnit.SECONDS).join();
                    }
                    Files.move(
                            written,
                            target,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                };
        try (WorkRecord records =
                        new WorkRecord(environment, false, PrivateFiles.ofSystem(), paused);
                var executor = Executors.newFixedThreadPool(2)) {
            final var record = records.open("project", "https://example.org/store.git", null);
            final var before = new Snapshot(7, Map.of());
            final var after = new Snapshot(8, Map.of());
            record.locked(
                    session -> {
                        session.write(before);
                        return null;
                    });
            final var saving =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                session.write(after);
                                                published.countDown();
                                                release.orTimeout(
                                                                30,
                                                                java.util.concurrent.TimeUnit
                                                                        .SECONDS)
                                                        .join();
                                                return true;
                                            }));
            try {
                assertThat(replacing.await(5, TimeUnit.SECONDS))
                        .as("the writer holds a new sibling before the atomic replacement")
                        .isTrue();
                assertThat(executor.submit(record::latest).get(1, TimeUnit.SECONDS))
                        .as("the complete previous generation answers while replacement waits")
                        .isEqualTo(before);
                replace.complete(null);
                assertThat(published.await(5, TimeUnit.SECONDS))
                        .as("the replacement is published while the writer still holds the lock")
                        .isTrue();
                assertThat(executor.submit(record::latest).get(1, TimeUnit.SECONDS))
                        .as("the next complete generation is visible before the lock is released")
                        .isEqualTo(after);
            } finally {
                replace.complete(null);
                release.complete(null);
            }
            assertThat(saving.get(5, TimeUnit.SECONDS))
                    .as("the writer finishes after both generations have been read")
                    .isTrue();
        }
    }

    @Test
    void aReadingDecisionOverAnIssueHeldBackOrNamedTwiceIsRefusedBeforeItIsRecorded() {
        // A reading decision recorded over an issue the store could not fully read, or over one
        // of two issues with one id, would move whichever the planner found.
        final org.fuin.porelo.planner.store.Issue plain =
                new org.fuin.porelo.planner.store.Issue(
                        "AA1",
                        "alpha",
                        "Issue",
                        "Reading",
                        "S",
                        List.of(),
                        null,
                        null,
                        "",
                        org.fuin.porelo.planner.store.Worker.AGENT,
                        Risk.ORDINARY);
        final org.fuin.porelo.planner.store.Issue held =
                plain.withWarnings(List.of(org.fuin.porelo.planner.store.Warning.wrongParent()));
        final org.fuin.porelo.planner.store.Issue twice =
                plain.withWarnings(List.of(org.fuin.porelo.planner.store.Warning.idTwice()));
        final org.fuin.porelo.planner.store.Issue other =
                new org.fuin.porelo.planner.store.Issue(
                                "AA1",
                                "beta",
                                "Issue",
                                "Reading",
                                "S",
                                List.of(),
                                null,
                                null,
                                "",
                                org.fuin.porelo.planner.store.Worker.AGENT,
                                Risk.ORDINARY)
                        .withWarnings(List.of(org.fuin.porelo.planner.store.Warning.idTwice()));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(
                                                    session -> {
                                                        session.preflightIssue(
                                                                session.read(),
                                                                readingBoard(List.of(held)),
                                                                "AA1");
                                                        return null;
                                                    }))
                    .as("an issue held back")
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessage(
                            "AA1: " + org.fuin.porelo.planner.store.Warning.wrongParent().text());
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(
                                                    session -> {
                                                        session.preflightIssue(
                                                                session.read(),
                                                                readingBoard(List.of(twice, other)),
                                                                "AA1");
                                                        return null;
                                                    }))
                    .as("an id naming two issues")
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessage(
                            "AA1 names an issue in alpha and beta; it can be neither worked nor"
                                    + " moved until one id is changed.");
        }
    }

    private static org.fuin.porelo.planner.store.Board readingBoard(
            final List<org.fuin.porelo.planner.store.Issue> issues) {
        return new org.fuin.porelo.planner.store.Board(
                new org.fuin.porelo.planner.store.Revision("r1"),
                new org.fuin.porelo.planner.store.Workflow(
                                List.of("Backlog", "Reading", "Finished"),
                                List.of(),
                                List.of("Finished"))
                        .marked(List.of("Reading"), null),
                List.of(),
                issues,
                org.fuin.porelo.planner.store.ProjectRepository.named(List.of("alpha", "beta")));
    }

    @Test
    void aCallUnderTheWorkRecordAsksPoreloOnceForWhatItUsesAgain() {
        // Prevents a move of several steps from asking Porelo's helper for the token every write.
        final var fetches = new AtomicInteger();
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final var record = records.open("project", "https://example.org/store.git", null);
            final int within =
                    record.locked(
                            session -> {
                                CallHold.held("token", fetches::incrementAndGet);
                                return CallHold.held("token", fetches::incrementAndGet);
                            });
            assertThat(within).as("the second ask answered from the call").isEqualTo(1);
            record.locked(session -> CallHold.held("token", fetches::incrementAndGet));
            assertThat(fetches.get()).as("the next call asks anew").isEqualTo(2);
        }
    }

    @Test
    void onlyACallThatWaitedLongForTheRecordAsksAnewWhatItAskedBefore() {
        // Prevents a call that waited behind another writer from saving under values from before,
        // and every save, which all take the lock, from asking again.
        final var fetches = new AtomicInteger();
        final var nanos = new java.util.concurrent.atomic.AtomicLong();
        final var step = new java.util.concurrent.atomic.AtomicLong();
        try (WorkRecord records =
                new WorkRecord(
                        Map.of("XDG_STATE_HOME", directory.toString()),
                        () -> nanos.addAndGet(step.get()))) {
            final var record = records.open("project", "https://example.org/store.git", null);
            final CallHold call = java.util.Objects.requireNonNull(CallHold.open());
            try {
                CallHold.held("token", fetches::incrementAndGet);
                // The record reads the clock a few times before the wait ends.
                step.set(CallHold.LONG_WAIT.toNanos() / 100);
                record.locked(session -> CallHold.held("token", fetches::incrementAndGet));
                assertThat(fetches.get()).as("a short wait").isEqualTo(1);
                step.set(CallHold.LONG_WAIT.toNanos() + 1);
                record.locked(session -> CallHold.held("token", fetches::incrementAndGet));
                assertThat(fetches.get()).as("a long wait").isEqualTo(2);
            } finally {
                call.close();
            }
        }
    }

    @Test
    void aCallUnderTheWorkRecordThatFailsHoldsNothingForTheNext() {
        // Prevents a failed call's token from answering the next call on the same thread.
        final var fetches = new AtomicInteger();
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final var record = records.open("project", "https://example.org/store.git", null);
            assertThatThrownBy(
                            () ->
                                    record.locked(
                                            session -> {
                                                CallHold.held("token", fetches::incrementAndGet);
                                                throw new IllegalStateException("echo marker");
                                            }))
                    .isInstanceOf(IllegalStateException.class);
            assertThat(CallHold.held("token", fetches::incrementAndGet))
                    .as("outside any call, asked anew")
                    .isEqualTo(2);
            final int next =
                    record.locked(session -> CallHold.held("token", fetches::incrementAndGet));
            assertThat(next).as("the next call asks anew").isEqualTo(3);
        }
    }

    @Test
    void aTasksMachineNameSurvivesRestartVerbatim() {
        // Prevents a restart from losing or normalizing the machine needed to open a task.
        final String machine = "WSL Ubuntu Äpfel";
        final Run saved = writeTaskRecord(machine);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored)
                    .as("the task binding survives a new record service")
                    .isEqualTo(saved);
            assertThat(restored.offers().getFirst().machine())
                    .as("spaces and non-ASCII letters are retained verbatim")
                    .isEqualTo(machine);
            assertThat(WorkAnswers.knownWork(restored, issue -> false).tasks().getFirst().machine())
                    .as("the restored story answers the original machine name")
                    .isEqualTo(machine);
        }
    }

    @Test
    void whereABuildLandedSurvivesRestartAndARecordWrittenBeforeLandingsReads() throws Exception {
        // A landing lost on restart starts no reader; an older record that cannot open loses the
        // person's running work.
        final NextStep.Landing landing =
                new NextStep.Landing(
                        "porelo/task",
                        "refs/landed/task/porelo/task",
                        "origin/landed/task/porelo/task",
                        "0123456789abcdef0123456789abcdef01234567");
        writeTaskRecord(
                "workstation",
                "ENDED",
                new Ended("2026-01-01T00:00:00Z", true, "", "Built", 0, List.of(landing)));
        final Path file = directory.resolve("porelo-planner/project/work.json");
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.offers().getFirst().ended().landed())
                    .as("the build's end keeps where its work landed across a restart")
                    .containsExactly(landing);
        }
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        assertThat(((ObjectNode) offer.path("ended")).remove("landed"))
                .as("the reference record holds where the work landed")
                .isNotNull();
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Offer older =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst());
            assertThat(older.ended().landed())
                    .as("an end recorded before landings were kept has not landed")
                    .isEmpty();
        }
    }

    @Test
    void aDeclaredOutcomeSurvivesRestartAndAnEndRecordedWithoutOneReadsAsNone() throws Exception {
        // A blocked end forgotten on restart replays as another end; an older record that cannot
        // open loses the person's running work.
        writeTaskRecord(
                "workstation",
                "ENDED",
                new Ended(
                                "2026-01-01T00:00:00Z",
                                true,
                                "A key is missing",
                                "Built",
                                0,
                                List.of(),
                                WorkEnds.Declared.BLOCKED)
                        .pushedNothing());
        final Path file = directory.resolve("porelo-planner/project/work.json");
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Ended restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .ended());
            assertThat(restored.outcome())
                    .as("the end keeps the outcome its task declared across a restart")
                    .isEqualTo(WorkEnds.Declared.BLOCKED);
            assertThat(restored.nothingPushed())
                    .as("the end keeps that nothing was pushed across a restart")
                    .isTrue();
        }
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        assertThat(((ObjectNode) offer.path("ended")).remove("outcome"))
                .as("the reference record holds the declared outcome")
                .isNotNull();
        assertThat(((ObjectNode) offer.path("ended")).remove("nothingPushed"))
                .as("the reference record holds that nothing was pushed")
                .isNotNull();
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Ended older =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .ended());
            assertThat(older.outcome())
                    .as("an end recorded before outcomes were kept declared none")
                    .isNull();
            assertThat(older.nothingPushed())
                    .as("an end recorded before the gate was asked says nothing of its push")
                    .isFalse();
            assertThat(older.why())
                    .as("the rest of the end reads as it was")
                    .isEqualTo("A key is missing");
        }
    }

    @Test
    void aRecordWithoutAMachineKeepsTheTaskAndAnswersNull() throws Exception {
        // Prevents older records from losing task bindings or inventing a machine on restart.
        writeTaskRecord("WSL Ubuntu Äpfel");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        assertThat(offer.has("machine")).as("the reference record contains the new field").isTrue();
        assertThat(offer.has("rework")).as("the reference record holds rework settings").isTrue();
        offer.remove("machine");
        // A record written before rework settings were kept must still open.
        offer.remove("rework");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.offers()).as("the older record retains its bound task").hasSize(1);
            assertThat(restored.offers().getFirst().machine())
                    .as("an absent machine remains unknown")
                    .isNull();
            final var answer =
                    json.readTree(
                            json.writeValueAsString(
                                    WorkAnswers.knownWork(restored, issue -> false)));
            assertThat(answer.at("/tasks/0").has("machine"))
                    .as("the story's task always includes the machine field")
                    .isTrue();
            assertThat(answer.at("/tasks/0/machine").isNull())
                    .as("the wire answer preserves the unknown machine as null")
                    .isTrue();
            offer.remove("containerId");
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("backward compatibility does not excuse other missing binding fields")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRecordWrittenBeforeRisksOpensAndAnEffortThatIsNoNameDoesNot() throws Exception {
        // An upgrade must not make a running story's work record unreadable; a forged effort in
        // the record must not reach a task.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        final ObjectNode rule = (ObjectNode) offer.path("binding").get("rule");
        assertThat(arguments.has("effort")).as("the reference record holds the effort").isTrue();
        assertThat(rule.has("risks")).as("the reference record holds the rule's risks").isTrue();
        arguments.remove("effort");
        rule.remove("risks");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.offers()).as("the older record retains its bound task").hasSize(1);
            assertThat(restored.offers().getFirst().arguments().effort())
                    .as("an absent effort stays none")
                    .isNull();
            assertThat(restored.offers().getFirst().binding().rule().risks())
                    .as("an absent rule's risks name none")
                    .isEmpty();
            arguments.put("effort", "max\necho marker");
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("an effort holding a line break is refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRecordWrittenBeforeRolesNamedToolsOpensWithNoneAndNoToolsAtAllAreNotNone()
            throws Exception {
        // Harm: an upgrade makes a running story's record unreadable, or a list lost from it is
        // taken for a role that names none.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final List<ObjectNode> roles =
                document.findValues("role").stream().map(ObjectNode.class::cast).toList();
        assertThat(roles)
                .as("the reference record holds roles, each with its tools")
                .isNotEmpty()
                .allSatisfy(role -> assertThat(role.path("tools").isArray()).isTrue());
        roles.forEach(role -> role.remove("tools"));
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.offers().getFirst().arguments().role().tools())
                    .as("no tools")
                    .isEmpty();
            roles.forEach(role -> role.putNull("tools"));
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("tools that are null are refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aKeptMissingForgeAccessReadsWithItsRightAndAForgedOneDoesNot() throws Exception {
        // Harm: a refusal told again for another forge or right than the store's, so the window
        // hands the person's token on for an address a changed record slipped in.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode refusal = offer.putObject("refusal");
        refusal.put("name", "NoForgeAccess")
                .put("subject", "https://github.com")
                .put("right", "Projects")
                .putArray("pushed");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final SaveFailure kept =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .refusal());
            assertThat(kept).as("the kept refusal").isNotNull();
            assertThat(List.of(kept.name(), kept.subject(), String.valueOf(kept.right())))
                    .as("the refusal, its forge and its right")
                    .containsExactly("NoForgeAccess", "https://github.com", "Projects");
            for (final Map.Entry<String, String> forged :
                    Map.of(
                                    "subject", "https://person:secret@github.com",
                                    "right", "Projects\nforged line")
                            .entrySet()) {
                final ObjectNode changed = refusal.deepCopy();
                changed.put(forged.getKey(), forged.getValue());
                offer.set("refusal", changed);
                Files.writeString(file, json.writeValueAsString(document));
                // The record is read once, at open, so it is opened anew to read the change.
                records.forget("project");
                assertThatThrownBy(
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(session -> session.read()))
                        .as("a kept refusal whose %s is %s", forged.getKey(), forged.getValue())
                        .isInstanceOf(WorkRefusal.class);
            }
            final ObjectNode other = refusal.deepCopy();
            other.put("name", "Unreachable");
            offer.set("refusal", other);
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("another refusal that names a right")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aKeptRefusalReadsWithItsSavesGroupAndAGroupOfAnotherFormDoesNot() throws Exception {
        // Harm: the owner account's resave of a task's refused event lost at a restart, as the
        // group it names is not kept, or a forged group read back as one the planner made.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final String group = java.util.UUID.randomUUID().toString();
        final ObjectNode refusal = offer.putObject("refusal");
        refusal.put("name", "NotSavable").put("subject", "AA1").put("group", group);
        refusal.putArray("pushed");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final SaveFailure kept =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .refusal());
            assertThat(kept).as("the kept refusal").isNotNull();
            assertThat(kept.group()).as("the save's group").isEqualTo(group);

            refusal.put("group", group.toUpperCase(java.util.Locale.ROOT));
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a group of another form")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRefusedStartSurvivesRestartAndAForgedOneOrOneOfAStartedOfferDoesNotOpen()
            throws Exception {
        // Harm: a planner restart forgets that Porelo refused a Start, so the issue silently leaves
        // Needs you; or a forged refusal, or one on a task that runs, is read back as the planner's
        // own and shown to the person.
        final StartRefusal refusal =
                new StartRefusal(
                        "AdapterNotInstalled",
                        Map.of("adapter", "maven", "tool", "mvn"),
                        "Line\nTwo");
        final Run saved = writeRefusedRecord("OFFERED", refusal);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored).as("the run with its refusal survives").isEqualTo(saved);
            assertThat(restored.offers().getFirst().startRefusal())
                    .as("name, parameters and words as reported")
                    .isEqualTo(refusal);
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        offer.remove("startRefusal");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final StartRefusal older =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .startRefusal());
            assertThat(older).as("a record written before refusals were kept holds none").isNull();
            final ObjectNode forged = offer.putObject("startRefusal");
            forged.put("name", "not a name").put("detail", "");
            forged.putObject("parameters");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a name of another form")
                    .isInstanceOf(WorkRefusal.class);
        }
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.forget("project");
            offer.putObject("startRefusal")
                    .put("name", "UnknownForge")
                    .put("detail", "")
                    .putObject("parameters");
            offer.put("status", "ENDED");
            Files.writeString(file, json.writeValueAsString(document));
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a refusal on an offer that ended")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRefusalThatSaysThePlaceChangedSurvivesRestartWithItsReason() throws Exception {
        // Harm: a planner restart forgets that a rework's Start was refused at its kept place, so
        // the issue leaves Needs you and the refusal is no longer shown.
        final Run saved =
                writeRefusedRecord(
                        "OFFERED",
                        new StartRefusal("NotTheTasksPush", Map.of(), "The push moved."),
                        Map.of(
                                "AA1",
                                new NextStep.Progress(
                                        new org.fuin.porelo.planner.core.ReadingCycle.Rounds(
                                                0, 2, false),
                                        List.of(),
                                        true,
                                        WorkRun.PLACE_CHANGED,
                                        "")));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored)
                    .as("the run with its refusal and reason survives")
                    .isEqualTo(saved);
        }
    }

    @Test
    void aRefusalKeptBeforeRightsWereToldStillReads() throws Exception {
        // Harm: an upgrade makes a work record with a kept save refusal unreadable, so the story's
        // work stops until the record is removed by hand.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        offer.putObject("refusal")
                .put("name", "PartlySaved")
                .put("subject", "alpha")
                .putArray("pushed")
                .add("beta");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final SaveFailure kept =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(
                                    session ->
                                            session.read()
                                                    .runs()
                                                    .values()
                                                    .iterator()
                                                    .next()
                                                    .offers()
                                                    .getFirst()
                                                    .refusal());
            assertThat(kept).as("the refusal kept by an older planner").isNotNull();
            assertThat(List.of(kept.name(), kept.subject(), String.valueOf(kept.right())))
                    .as("the refusal, its subject and its right")
                    .containsExactly("PartlySaved", "alpha", "null");
            assertThat(kept.pushed()).as("the repositories pushed").containsExactly("beta");
        }
    }

    // Prevents an upgrade from making a running story's work record unreadable, and a forged
    // given file name from reaching a task's start.
    @Test
    void aRecordWrittenBeforeStageResultsOpensAndAGivenNameOutsideItsIssuesDoesNot()
            throws Exception {
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        final ObjectNode rule = (ObjectNode) offer.path("binding").get("rule");
        assertThat(arguments.has("given")).as("the reference record holds given files").isTrue();
        assertThat(rule.has("result")).as("the reference record holds the rule's result").isTrue();
        arguments.remove("result");
        arguments.remove("given");
        rule.remove("result");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.offers().getFirst().arguments().result())
                    .as("an absent result is none")
                    .isNull();
            assertThat(restored.offers().getFirst().arguments().given())
                    .as("absent given files are none")
                    .isEmpty();
            assertThat(restored.offers().getFirst().binding().rule().result())
                    .as("an absent rule's result pushes its work")
                    .isNull();
            final String issue = "AA1";
            arguments.putArray("issues").add(issue);
            ((ObjectNode) offer.get("binding")).putArray("issues").add(issue);
            final ObjectNode sound = arguments.deepCopy();
            given(sound, "analysis.json", issue + ".md");
            offer.set("arguments", sound);
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .locked(
                                            session ->
                                                    session.read()
                                                            .runs()
                                                            .values()
                                                            .iterator()
                                                            .next())
                                    .offers()
                                    .getFirst()
                                    .arguments()
                                    .given())
                    .as(
                            "a stage's own issue given once reads, so each refusal below is its forgery's")
                    .hasSize(1);
            final ObjectNode compacted = arguments.deepCopy();
            given(compacted, "analysis.json");
            offer.set("arguments", compacted);
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .locked(
                                            session ->
                                                    session.read()
                                                            .runs()
                                                            .values()
                                                            .iterator()
                                                            .next())
                                    .offers()
                                    .getFirst()
                                    .arguments()
                                    .result())
                    .as("an ended stage's offer, compacted to its result alone, still reads")
                    .isEqualTo("analysis.json");
            final Map<String, java.util.function.Consumer<ObjectNode>> forgeries =
                    new java.util.LinkedHashMap<>();
            forgeries.put(
                    "a given file named outside the task's issues",
                    forged -> given(forged, "analysis.json", "../escape.md"));
            forgeries.put(
                    "an idea's result on work in a repository",
                    forged -> given(forged, "idea.json", issue + ".md"));
            forgeries.put(
                    "given files on work that pushes",
                    forged -> given(forged, null, issue + ".md"));
            forgeries.put(
                    "one issue given twice",
                    forged -> given(forged, "analysis.json", issue + ".md", issue + ".md"));
            for (final Map.Entry<String, java.util.function.Consumer<ObjectNode>> forgery :
                    forgeries.entrySet()) {
                final ObjectNode forged = arguments.deepCopy();
                forgery.getValue().accept(forged);
                offer.set("arguments", forged);
                Files.writeString(file, json.writeValueAsString(document));
                // The record is read once, at open, so it is opened anew to read the change.
                records.forget("project");
                assertThatThrownBy(
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(session -> session.read()))
                        .as(forgery.getKey() + " is refused")
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aStageOverATrackersIssueReadsWithItsFileNamedWithADashAndNotWithAHash() throws Exception {
        // Harm: a stage started over a tracker's issue leaves a record the planner cannot reload,
        // so the run is lost on restart, or a name holding a '#' reaches what Porelo mounts.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        arguments.putArray("issues").add("porelo-x#3");
        ((ObjectNode) offer.get("binding")).putArray("issues").add("porelo-x#3");
        given(arguments, "analysis.json", "porelo-x-3.md");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .locked(
                                            session ->
                                                    session.read()
                                                            .runs()
                                                            .values()
                                                            .iterator()
                                                            .next())
                                    .offers()
                                    .getFirst()
                                    .arguments()
                                    .given())
                    .as("the tracker issue's file, named with a dash")
                    .extracting(WorkOrder.Given::name)
                    .containsExactly("porelo-x-3.md");
            given(arguments, "analysis.json", "porelo-x#3.md");
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a name holding a '#' is refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aRecordWhoseTaskHoldsOtherPartsThanItsRulesRoleIsRefused() throws Exception {
        // Harm: an edited record hands Porelo's Start rights or services the work rules never
        // gave the task's role.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode role = (ObjectNode) offer.get("arguments").get("role");
        assertThat(role.get("rights").toString())
                .as("the fixture's task holds its rule's rights")
                .isEqualTo(offer.get("binding").get("rule").get("role").get("rights").toString());
        role.putArray("rights").add("PUSH").add("REPLY").add("RESOLVE_THREADS");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a task with a right its rule's role does not hold is refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aTaskRecordedWithoutParametersReadsAsNoneAndAForgedOneIsRefused() throws Exception {
        // Harm: an upgrade makes a running story's record unreadable because its tasks were
        // recorded before a start named parameters, or an edited record hands Porelo's Start an
        // issue the task does not work.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        arguments.remove("parameters");
        arguments.putArray("issues").add("porelo-x#3");
        ((ObjectNode) offer.get("binding")).putArray("issues").add("porelo-x#3");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(work(records)).as("an older record's task names no parameters").isEmpty();
            final ObjectNode named = arguments.putObject("parameters");
            named.putArray("ISSUE").add("example-org/porelo-x#3");
            named.putArray("PHASE").add("build");
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThat(work(records))
                    .as("the parameters read back as recorded")
                    .isEqualTo(
                            Map.of(
                                    "ISSUE",
                                    List.of("example-org/porelo-x#3"),
                                    "PHASE",
                                    List.of("build")));
            final ObjectNode forged = arguments.putObject("parameters");
            forged.putArray("ISSUE").add("example-org/porelo-x#3").add("example-org/porelo-x#4");
            forged.putArray("PHASE").add("build");
            Files.writeString(file, json.writeValueAsString(document));
            // The record is read once, at open, so it is opened anew to read the change.
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("parameters naming more issues than the task works are refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aTasksSubAgentsAreReadBackAndARecordWithoutThemOpensWithNoneGiven() throws Exception {
        // Harm: an upgrade makes a running story's record unreadable, or reads a task ordered
        // without a number as one of 0; or a start sent again after a restart sends another.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode arguments =
                (ObjectNode)
                        document.path("runs")
                                .iterator()
                                .next()
                                .path("offers")
                                .get(0)
                                .get("arguments");
        assertThat(arguments.remove("subAgents")).as("the member is written").isNotNull();
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(arguments(records).subAgents()).as("an older record's task").isNull();
        }
        for (final int most : List.of(0, 2)) {
            arguments.put("subAgents", most);
            Files.writeString(file, json.writeValueAsString(document));
            try (WorkRecord records =
                    new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
                assertThat(arguments(records).subAgents()).as("as recorded").isEqualTo(most);
            }
        }
    }

    @Test
    void aTasksPlaceIsReadBackAndARecordWithoutItOpens() throws Exception {
        // Harm: an upgrade makes a running story's record unreadable because its tasks were
        // recorded before runs named a place; or a kept place comes back other than written, so
        // a run is started at the wrong place.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode arguments =
                (ObjectNode)
                        document.path("runs")
                                .iterator()
                                .next()
                                .path("offers")
                                .get(0)
                                .get("arguments");
        arguments.remove("place");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(arguments(records).place())
                    .as("an older record's task names no place")
                    .isNull();
            // As the planner writes a place: every member, the unused ones null.
            final ObjectNode place = arguments.putObject("place");
            place.putObject("gatePush").put("repository", "docs").put("name", "cart");
            place.putNull("pullRequest");
            place.putNull("ownPullRequest");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(arguments(records).place()).isEqualTo(RunPlace.gate("docs", "cart"));
            arguments
                    .putObject("place")
                    .put("ownPullRequest", true)
                    .putNull("gatePush")
                    .putNull("pullRequest");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(arguments(records).place()).isEqualTo(new RunPlace(null, null, true));
            arguments
                    .putObject("place")
                    .put("ownPullRequest", true)
                    .putNull("gatePush")
                    .put("pullRequest", "b");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(session -> session.read()))
                    .as("a place naming two places is refused")
                    .isNotNull();
        }
    }

    @Test
    void anIssuesKeptPlaceIsReadBackWithItsTimesAndARecordWithoutPlacesOpens() throws Exception {
        // Harm: an upgrade makes a running story's record unreadable because it was written
        // before places were kept; or a kept place comes back other than written, losing where
        // the issue's work waits or the times the people's waits are measured from.
        final Run written = writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(run(records).places())
                    .as("the place read back as written, its answer's times included")
                    .isEqualTo(written.places());
            final var document = json.readTree(Files.readString(file));
            ((ObjectNode) document.path("runs").iterator().next()).remove("places");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(run(records).places()).as("an older record keeps no place").isEmpty();
        }
    }

    @Test
    void anIssuesLastBuildIsReadBackAndARecordWithoutBuildsOpens() throws Exception {
        // Harm: after a restart the planner no longer knows which task built an issue, so its
        // rework opens a second pull request beside the open one; or an upgrade makes a record
        // written before builds were kept unreadable.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final IssueBuild build =
                new IssueBuild(
                        "00000000-0000-0000-0000-000000000002",
                        "task",
                        "alpha",
                        List.of(
                                new NextStep.Landing(
                                        "feature/cart",
                                        "refs/porelo/landed/task/feature/cart",
                                        "origin/landed/task/feature/cart",
                                        "0123456789abcdef0123456789abcdef01234567")),
                        "https://github.com/example/store/pull/7",
                        true,
                        "00000000-0000-0000-0000-000000000003");
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            record.locked(
                    session -> {
                        final Snapshot now = session.read();
                        session.write(
                                now.withBuilds(Map.of("AA1", build))
                                        .withGeneration(now.generation() + 1));
                        return null;
                    });
            records.forget("project");
            assertThat(builds(records)).as("read back as written").isEqualTo(Map.of("AA1", build));
            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var kept = (ObjectNode) document.path("builds").path("AA1");
            kept.remove("next");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(builds(records))
                    .as("a build of an older record awaits no offer")
                    .isEqualTo(Map.of("AA1", build.awaiting(null)));
            kept.put("pullRequest", "ftp://example.org/pull/7");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> builds(records))
                    .as("an address no pull request has is refused")
                    .isInstanceOf(WorkRefusal.class);
            document.remove("builds");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(builds(records)).as("an older record keeps none").isEmpty();
        }
    }

    @Test
    void aStorysRunOfAPlanStandsBesideItsRunOfNoPlanAndAnOlderRecordsPlanRunReadsUnderItsKey()
            throws Exception {
        // Harm: a released plan's order over a story whose other issue a task of no plan works
        // replaces that task's run and loses it; or an upgrade leaves a plan's run written under
        // its story alone unreadable, or reads it where an order of no plan replaces it.
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final Run alone = keyedRun("00000000-0000-0000-0000-000000000001", null, "AA1");
        final Run planned = keyedRun("00000000-0000-0000-0000-000000000002", "plan-a", "AA2");
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            record.locked(
                    session -> {
                        final Snapshot now = session.read();
                        session.write(
                                now.withRuns(
                                        now.generation() + 1,
                                        Map.of("ST1", alone, "ST1@plan-a", planned)));
                        return null;
                    });
            records.forget("project");
            assertThat(keyedRuns(records))
                    .as("both runs of the story read back under their keys")
                    .isEqualTo(Map.of("ST1", alone, "ST1@plan-a", planned));
            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var runs = (ObjectNode) document.path("runs");
            final var older = runs.get("ST1@plan-a");
            runs.removeAll();
            runs.set("ST1", older);
            final var waiting = (ObjectNode) document.path("moves").path("waiting");
            waiting.putObject("ST1").putObject("AA2").put("reason", "NONE").put("halted", false);
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(keyedRuns(records))
                    .as("a plan's run kept under its story reads under its key")
                    .isEqualTo(Map.of("ST1@plan-a", planned));
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .latest()
                                    .moves()
                                    .waiting())
                    .as("what its moves wait for follows it")
                    .containsOnlyKeys("ST1@plan-a");
            runs.removeAll();
            runs.set("ST1@plan-b", older);
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> keyedRuns(records))
                    .as("a run under another plan's key is refused")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    private static Map<String, Run> keyedRuns(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null).latest().runs();
    }

    /** A run of ST1 working one issue, in a plan or in none. */
    private static Run keyedRun(final String id, final @Nullable String plan, final String issue) {
        return new Run(
                id,
                plan,
                "ST1",
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(),
                Map.of(issue, NextStep.Progress.start(2)),
                false,
                false,
                null,
                Map.of(),
                List.of(),
                List.of());
    }

    @Test
    void theRefusedStartsAreReadBackAndARecordWithoutThemOpensWithNone() throws Exception {
        // Harm: after a restart a start refused again counts as the first, or a record written
        // before the refusals were counted is unreadable.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final Map<String, RefusedStarts> counts = Map.of("AA1", new RefusedStarts("plan-a", 2));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                final Snapshot now = session.read();
                                session.write(
                                        now.withRefusedStarts(counts)
                                                .withGeneration(now.generation() + 1));
                                return null;
                            });
            records.forget("project");
            assertThat(refusedStarts(records)).as("read back as written").isEqualTo(counts);
            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var kept = (ObjectNode) document.path("refusedStarts").path("AA1");
            for (final Map.Entry<String, Object> wrong :
                    List.<Map.Entry<String, Object>>of(
                            Map.entry("count", 0), Map.entry("plan", "../plan"))) {
                final var sound = kept.deepCopy();
                kept.putPOJO(wrong.getKey(), wrong.getValue());
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> refusedStarts(records))
                        .as("a wrong %s is refused", wrong.getKey())
                        .isInstanceOf(WorkRefusal.class);
                kept.setAll(sound);
            }
            document.remove("refusedStarts");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(refusedStarts(records)).as("an older record holds none").isEmpty();
        }
    }

    private static final Role DEPUTY =
            new Role(
                    "deputy",
                    Role.End.HANDS_BACK_RESULT,
                    Role.Workspace.NONE,
                    false,
                    true,
                    List.of(Role.Right.REPORT, Role.Right.DECIDE));

    private static Map<String, PlanDeputy> deputies(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null).latest().deputies();
    }

    private static void write(final WorkRecord records, final PlanDeputy deputy) {
        records.open("project", "https://example.org/store.git", null)
                .locked(
                        session -> {
                            final Snapshot now = session.read();
                            session.write(
                                    now.withDeputies(Map.of("plan-a", deputy))
                                            .withGeneration(now.generation() + 1));
                            return null;
                        });
    }

    @Test
    void aDeputyThatRanTwiceIsAnsweredTheSameAfterARestart() throws Exception {
        // Harm: the plan's page loses what its deputy did, or a planner started anew starts a
        // second deputy beside the one that runs.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final java.time.Instant at = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final PlanDeputy deputy =
                PlanDeputy.NONE
                        .switched(true, java.time.Instant.EPOCH)
                        .ordered(new PlanDeputy.Current("key-1", DEPUTY, at))
                        .running("box-1", at)
                        .did(PlanDeputy.Act.answer(at.plusSeconds(60), "AA1", "RETRY_START"))
                        .ended(at.plusSeconds(120))
                        .ordered(new PlanDeputy.Current("key-2", DEPUTY, at.plusSeconds(180)))
                        .running("box-2", at.plusSeconds(180))
                        .called(at.plusSeconds(240))
                        .did(
                                PlanDeputy.Act.report(
                                        at.plusSeconds(300), "AA2", "STALLED", "STOPPED"));
        final Work rules = new Work(Map.of(), List.of(), Map.of("deputy", DEPUTY), null);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            write(records, deputy);
            records.forget("project");
            assertThat(deputies(records)).isEqualTo(Map.of("plan-a", deputy));

            final Snapshot read =
                    records.open("project", "https://example.org/store.git", null).latest();
            final var answer =
                    PlanDeputyView.of(
                            rules,
                            read,
                            "plan-a",
                            DeputyState.OFF,
                            ran ->
                                    new org.fuin.porelo.planner.core.TaskProtection(
                                            ran.until() == null, "gvisor", List.of("gate")));
            assertThat(answer).isNotNull();
            // Harm: a deputy that runs without a gate reads as the one before it.
            assertThat(answer.ran())
                    .extracting(org.fuin.porelo.contracts.planner.PlanDeputyRun::weaker)
                    .containsExactly(false, true);
            // Harm: the right to decide is lost with a restart, or an ended deputy keeps it.
            assertThat(
                            org.fuin.porelo.planner.core.TaskRole.inPlan(
                                    read, "any", "key-2", "plan-a", Role.Right.DECIDE))
                    .extracting(org.fuin.porelo.planner.core.TaskRole::role)
                    .isEqualTo(DEPUTY);
            assertThatThrownBy(
                            () ->
                                    org.fuin.porelo.planner.core.TaskRole.inPlan(
                                            read, "any", "key-1", "plan-a", Role.Right.DECIDE))
                    .as("the ended deputy")
                    .isInstanceOf(WorkRefusal.class);
            assertThat(answer.ran())
                    .extracting(each -> each.since() + " " + each.until())
                    .containsExactly(
                            "2026-01-01T00:00:00Z 2026-01-01T00:02:00Z",
                            "2026-01-01T00:03:00Z null");
            assertThat(answer.acts())
                    .extracting(
                            each ->
                                    each.issue()
                                            + " "
                                            + each.answer()
                                            + " "
                                            + each.finding()
                                            + " "
                                            + each.outcome())
                    .containsExactly("AA1 RETRY_START null null", "AA2 null STALLED STOPPED");
            assertThat(
                            PlanDeputyView.of(
                                    rules,
                                    read,
                                    "plan-b",
                                    DeputyState.OFF,
                                    ran -> org.fuin.porelo.planner.core.TaskProtection.UNKNOWN))
                    .as("before its first start")
                    .satisfies(
                            none -> {
                                assertThat(none.ran()).isEmpty();
                                assertThat(none.acts()).isEmpty();
                            });
            assertThat(
                            PlanDeputyView.of(
                                    new Work(Map.of(), List.of(), Map.of(), null),
                                    read,
                                    "plan-a",
                                    DeputyState.OFF,
                                    ran -> org.fuin.porelo.planner.core.TaskProtection.UNKNOWN))
                    .as("without a role of a deputy")
                    .isNull();

            final var document = (ObjectNode) json.readTree(Files.readString(file));
            for (final var time : document.path("deputies").path("plan-a").path("ran")) {
                assertThat(((ObjectNode) time).remove("key")).isNotNull();
            }
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(deputies(records).get("plan-a").ran())
                    .as("the times of a record written without their keys")
                    .extracting(PlanDeputy.Ran::key)
                    .containsExactly(null, null);
            final var kept = (ObjectNode) document.path("deputies").path("plan-a").path("current");
            kept.put("key", "");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> deputies(records))
                    .as("a deputy without its key is refused")
                    .isInstanceOf(WorkRefusal.class);
            document.remove("deputies");
            document.remove("assistants");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(deputies(records)).as("an older record holds none").isEmpty();
        }
    }

    @Test
    void aSwitchSurvivesARestartAndAnOlderRecordsRunningDeputyReadsAsOffWithoutRights()
            throws Exception {
        // Harm: an update or a restart lets a deputy decide that nobody switched on, or switches
        // one off the person wants.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final java.time.Instant at = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final PlanDeputy deputy =
                PlanDeputy.NONE
                        .switched(true, at)
                        .ordered(new PlanDeputy.Current("key-1", DEPUTY, at))
                        .running("box-1", at);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            write(records, deputy);
            records.forget("project");
            assertThat(deputies(records).get("plan-a")).as("after a restart").isEqualTo(deputy);

            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var kept = (ObjectNode) document.path("deputies").path("plan-a");
            kept.remove("on");
            kept.remove("switches");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            final PlanDeputy older = deputies(records).get("plan-a");
            assertThat(older.on()).as("a record of an older planner").isFalse();
            assertThat(older.switches()).isEmpty();
            assertThat(older.current()).as("its task is still known").isEqualTo(deputy.current());
            final Snapshot read =
                    records.open("project", "https://example.org/store.git", null).latest();
            assertThatThrownBy(
                            () ->
                                    org.fuin.porelo.planner.core.TaskRole.inPlan(
                                            read, "any", "key-1", "plan-a", null))
                    .as("before any look")
                    .isInstanceOf(WorkRefusal.class);

            for (final String member : List.of("on", "switches")) {
                final var broken = (ObjectNode) document.deepCopy();
                ((ObjectNode) broken.path("deputies").path("plan-a")).putNull(member);
                Files.writeString(file, json.writeValueAsString(broken));
                records.forget("project");
                assertThatThrownBy(() -> deputies(records))
                        .as("a null for %s", member)
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void thousandsOfActsStillLeaveARecordThatCanBeWritten() throws Exception {
        // Harm: a plan that runs for days fills the record, and nothing of the project is saved.
        writePlaceRecord();
        final java.time.Instant at = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final List<PlanDeputy.Ran> ran = new java.util.ArrayList<>();
        final List<PlanDeputy.Act> acts = new java.util.ArrayList<>();
        for (int each = 0; each < 4000; each++) {
            ran.add(
                    new PlanDeputy.Ran(
                            at.plusSeconds(each), at.plusSeconds(each + 1L), "key-" + each));
            acts.add(PlanDeputy.Act.report(at.plusSeconds(each), "AA1", "STALLED", "STOPPED"));
        }
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            write(records, new PlanDeputy(null, null, ran, acts, true, List.of()));
            final Snapshot full =
                    records.open("project", "https://example.org/store.git", null).latest();
            final Snapshot noted =
                    DeputyRecord.noted(
                            full,
                            "plan-a",
                            PlanDeputy.Act.answer(at.plusSeconds(9000), "AA2", "RETRY_START"));
            write(records, noted.deputies().get("plan-a"));
            records.forget("project");
            final PlanDeputy read = deputies(records).get("plan-a");
            assertThat(read.ran().size() + read.acts().size()).isEqualTo(4000);
            assertThat(read.acts().getLast().issue()).as("the newest is kept").isEqualTo("AA2");
        }
    }

    @Test
    void aDeputysReportIsReadBackAndARecordWithoutOneOpensWithNone() throws Exception {
        // Harm: after a restart a stop asked for is forgotten, or a record written before a task
        // could be reported is unreadable.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String offer = "00000000-0000-0000-0000-000000000004";
        final ReportedTask report =
                new ReportedTask(
                        "plan-a",
                        "task",
                        List.of("AA1"),
                        "deputy",
                        "00000000-0000-0000-0000-000000000005",
                        offer + ".0.0",
                        ReportedTask.Finding.RULE_BROKEN,
                        null,
                        null,
                        "Building",
                        "echo marker",
                        Instant.parse("2026-01-01T00:00:00Z"),
                        ReportedTask.Stage.STOPPING,
                        0);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                final Snapshot now = session.read();
                                session.write(
                                        now.withReported(Map.of(offer, report))
                                                .withGeneration(now.generation() + 1));
                                return null;
                            });
            records.forget("project");
            assertThat(reported(records)).as("read back").isEqualTo(Map.of(offer, report));
            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var kept = (ObjectNode) document.path("reported").path(offer);
            for (final Map.Entry<String, Object> wrong :
                    List.<Map.Entry<String, Object>>of(
                            Map.entry("finding", "STALLED"),
                            Map.entry("plan", "../plan"),
                            Map.entry("task", "../task"))) {
                final var sound = kept.deepCopy();
                kept.putPOJO(wrong.getKey(), wrong.getValue());
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> reported(records))
                        .as("a wrong %s is refused", wrong.getKey())
                        .isInstanceOf(WorkRefusal.class);
                kept.setAll(sound);
            }
            document.remove("reported");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(reported(records)).as("an older record holds none").isEmpty();
        }
    }

    private static Map<String, ReportedTask> reported(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null).latest().reported();
    }

    private static Map<String, RefusedStarts> refusedStarts(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null)
                .latest()
                .refusedStarts();
    }

    @Test
    void aDeputysAnswerIsReadBackAndARecordWithoutAnswersOpens() throws Exception {
        // Harm: a restart gives the deputy its tries back, so work that fails each time starts for
        // ever, and the person no longer sees what was answered; or an upgrade makes a record
        // written before answers were kept unreadable.
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final Map<String, DeputyItem> items =
                Map.of(
                        "plan-a/AA2",
                        new DeputyItem(4, Map.of(), null)
                                .answered(
                                        new DeputyItem.Last(
                                                "LEAVE",
                                                "2026-01-01T00:00:00Z",
                                                "It is the person's.",
                                                "FAILED",
                                                "deputy",
                                                PlanTaskKeys.DEPUTY.next("plan-a"),
                                                "v1",
                                                "4",
                                                13,
                                                true)),
                        "plan-a/AA1",
                        new DeputyItem(4, Map.of("RETRY_START", 1), null)
                                .answered(
                                        new DeputyItem.Last(
                                                "RETURN_TO_WORKING",
                                                "2026-01-01T00:00:00Z",
                                                "It was the network.",
                                                "FAILED",
                                                "deputy",
                                                "00000000-0000-0000-0000-000000000009",
                                                "v1",
                                                "4",
                                                12,
                                                true)));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                final Snapshot now = session.read();
                                session.write(
                                        now.withDeputy(items).withGeneration(now.generation() + 1));
                                return null;
                            });
            records.forget("project");
            assertThat(answers(records)).as("read back as written").isEqualTo(items);
            final var document = (ObjectNode) json.readTree(Files.readString(file));
            final var kept = (ObjectNode) document.path("deputy").path("plan-a/AA1");
            kept.put("asked", -1);
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> answers(records))
                    .as("an entry the planner never writes is refused")
                    .isInstanceOf(WorkRefusal.class);
            document.remove("deputy");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(answers(records)).as("an older record keeps none").isEmpty();
        }
    }

    private static Map<String, DeputyItem> answers(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null).latest().deputy();
    }

    private static Map<String, IssueBuild> builds(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null).latest().builds();
    }

    @Test
    void theOffersAReadOfAPlaceMadeAreReadBackAndARecordWithoutThemOpens() throws Exception {
        // Harm: after a restart the planner no longer knows which offer a read made, so it
        // never starts the author's rework; an upgrade makes an older record unreadable;
        // or a record changed on disk names an offer no read made, which the planner then starts.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String rework = "00000000-0000-0000-0000-000000000003";
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode offer = ((ObjectNode) run.get("offers").get(0)).deepCopy();
        offer.put("id", rework).put("status", "OFFERED");
        for (final String unbound : List.of("task", "containerId", "machine", "since", "ended")) {
            offer.putNull(unbound);
        }
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        arguments.put("again", true);
        final ObjectNode place = arguments.putObject("place");
        place.putObject("gatePush").putNull("repository").put("name", "task");
        place.putNull("pullRequest");
        place.putNull("ownPullRequest");
        ((tools.jackson.databind.node.ArrayNode) run.get("offers")).add(offer);
        run.putArray("placeOffers").add(rework);
        final String sound = json.writeValueAsString(document);
        Files.writeString(file, sound);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(run(records).placeOffers()).as("read back").containsExactly(rework);
            run.remove("placeOffers");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(run(records).placeOffers()).as("an older record names none").isEmpty();
            final String main = "00000000-0000-0000-0000-000000000002";
            for (final List<String> named :
                    List.of(
                            List.of(rework, rework),
                            List.of("00000000-0000-0000-0000-000000000009"),
                            List.of(main))) {
                final var tampered = json.readTree(sound);
                final ObjectNode at = (ObjectNode) tampered.path("runs").iterator().next();
                final var list = at.putArray("placeOffers");
                named.forEach(list::add);
                Files.writeString(file, json.writeValueAsString(tampered));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("refused: " + named)
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aFreedIssuesOfferAndTheIssuesAStartHeldBackAreReadBackAndARecordWithoutThemOpens()
            throws Exception {
        // Harm: after a restart a held issue is never freed, or its offer is lost, so it never
        // starts; an older record no longer opens; or a record changed on disk names an offer of
        // another shape, which the planner then starts without the person.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String freed = "00000000-0000-0000-0000-000000000006";
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode offer = ((ObjectNode) run.get("offers").get(0)).deepCopy();
        offer.put("id", freed).put("status", "OFFERED");
        for (final String unbound : List.of("task", "containerId", "machine", "since", "ended")) {
            offer.putNull(unbound);
        }
        // The building work of an issue the start held back: offered again, leading nothing.
        ((ObjectNode) offer.get("arguments"))
                .put("lead", false)
                .put("again", true)
                .putNull("place");
        ((ObjectNode) offer.get("binding")).put("lead", false);
        ((tools.jackson.databind.node.ArrayNode) run.get("offers")).add(offer);
        run.putArray("placeOffers").add(freed);
        run.putArray("heldBack").add("AA2");
        run.putObject("waitedFor").putArray("AA2").add("AA1");
        run.putArray("seenDone").add("AA1");
        run.put("issue", "AA1");
        run.put("lastReleaseEnd", "2026-12-21T18:00:00Z");
        run.put("analysis", "analysis-1");
        final ObjectNode moved = run.putObject("taken").put("startSent", false);
        moved.put("owedBack", true).putObject("from").put("AA1", "Backlog");
        moved.putObject("marks").put("AA1", "since 2026-12-21T18:00:00Z");
        final String sound = json.writeValueAsString(document);
        Files.writeString(file, sound);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run read = run(records);
            assertThat(read.heldBack()).as("the held issue read back").containsExactly("AA2");
            assertThat(read.waitedFor())
                    .as("with what it waits for")
                    .containsExactly(Map.entry("AA2", List.of("AA1")));
            assertThat(read.seenDone()).as("and which of it was done").containsExactly("AA1");
            assertThat(read.issue()).as("and the one issue its Start named").isEqualTo("AA1");
            assertThat(read.lastReleaseEnd())
                    .as("and the end of the release it saw")
                    .isEqualTo("2026-12-21T18:00:00Z");
            assertThat(read.taken())
                    .as("and the moves its analysis owes back")
                    .isEqualTo(
                            new org.fuin.porelo.planner.core.work.Claim(
                                    Map.of("AA1", "Backlog"),
                                    false,
                                    true,
                                    Map.of("AA1", "since 2026-12-21T18:00:00Z")));
            assertThat(WorkRun.placeStarts(read))
                    .as("the freed offer read back as a start")
                    .extracting(Offered::offer)
                    .containsExactly(freed);

            final var older = json.readTree(sound);
            ((ObjectNode) older.path("runs").iterator().next())
                    .remove(
                            List.of(
                                    "heldBack",
                                    "waitedFor",
                                    "seenDone",
                                    "issue",
                                    "lastReleaseEnd",
                                    "taken"));
            Files.writeString(file, json.writeValueAsString(older));
            records.forget("project");
            assertThat(run(records).heldBack()).as("an older record holds none back").isEmpty();
            assertThat(run(records).waitedFor()).as("nor what one waited for").isEmpty();
            assertThat(run(records).seenDone()).as("nor what of it was done").isEmpty();
            assertThat(run(records).issue()).as("and is a story's work, naming no issue").isNull();
            assertThat(run(records).lastReleaseEnd()).as("nor a release it saw").isNull();
            assertThat(run(records).taken()).as("nor moves of an analysis").isNull();

            final Map<String, java.util.function.Consumer<ObjectNode>> forged =
                    new java.util.LinkedHashMap<>();
            forged.put(
                    "a reader",
                    at ->
                            ((ObjectNode) part(at, "binding").get("rule"))
                                    .set("role", role(Roles.READER)));
            forged.put("not offered again", at -> part(at, "arguments").put("again", false));
            forged.put("a lead", at -> part(at, "arguments").put("lead", true));
            forged.put(
                    "two issues",
                    at -> {
                        issues(at, "arguments").add("AA2");
                        issues(at, "binding").add("AA2");
                    });
            forged.put(
                    "an issue not the run's",
                    at -> {
                        issues(at, "arguments").set(0, "AA9");
                        issues(at, "binding").set(0, "AA9");
                    });
            forged.put(
                    "a stage's result",
                    at -> ((ObjectNode) part(at, "binding").get("rule")).put("result", "ANALYSIS"));
            forged.put("another state", at -> part(at, "binding").put("state", "Finished"));
            forged.put(
                    "a reading's rule",
                    at -> ((ObjectNode) part(at, "binding").get("rule")).put("blocked", "Rework"));
            forged.put(
                    "a stage's own result and files",
                    at -> {
                        part(at, "arguments").put("result", "analysis.json");
                        part(at, "arguments")
                                .putArray("given")
                                .addObject()
                                .put("name", "AA1.md")
                                .put("text", "x");
                    });
            forged.put(
                    "a task's landed work",
                    at -> part(at, "arguments").putArray("readLanded").add("task"));
            forged.put("a held id that is none", at -> at.putArray("heldBack").add("not an id"));
            forged.put("a named issue that is none", at -> at.put("issue", "not an id"));
            forged.put(
                    "a release end that is no instant", at -> at.put("lastReleaseEnd", "tomorrow"));
            forged.put("moves for no analysis", at -> at.putNull("analysis"));
            forged.put(
                    "a move from no state",
                    at -> ((ObjectNode) at.path("taken").path("from")).put("AA1", " "));
            forged.put("a held id twice", at -> at.putArray("heldBack").add("AA2").add("AA2"));
            forged.put(
                    "a blocker that is no issue",
                    at -> at.putObject("waitedFor").putArray("AA2").add("not an id"));
            forged.put(
                    "a blocker seen done that is no issue",
                    at -> at.putArray("seenDone").add("not an id"));
            for (final var each : forged.entrySet()) {
                final var tampered = json.readTree(sound);
                each.getValue().accept((ObjectNode) tampered.path("runs").iterator().next());
                Files.writeString(file, json.writeValueAsString(tampered));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("refused: " + each.getKey())
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aRunsAnalysisIsReadBackAndARecordWithoutOneOpensAndAForgedOneDoesNot() throws Exception {
        // Harm: after a restart a story whose analysis waits for the person forgets it, so its
        // issues never move on at the acceptance; an older record no longer opens; or a record
        // changed on disk names an analysis by a path.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        ((ObjectNode) document.path("runs").iterator().next()).put("analysis", "a1b2-c3");
        final String sound = json.writeValueAsString(document);
        Files.writeString(file, sound);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(run(records).analysis()).as("the analysis read back").isEqualTo("a1b2-c3");

            final var older = json.readTree(sound);
            ((ObjectNode) older.path("runs").iterator().next()).remove("analysis");
            Files.writeString(file, json.writeValueAsString(older));
            records.forget("project");
            assertThat(run(records).analysis()).as("an older record names none").isNull();

            for (final String forged : List.of("../a1", "A1", "", "a".repeat(40))) {
                final var tampered = json.readTree(sound);
                ((ObjectNode) tampered.path("runs").iterator().next()).put("analysis", forged);
                Files.writeString(file, json.writeValueAsString(tampered));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("refused: " + forged)
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aFailedStartIsReadBackWithTheRunItReplacedAndAForgedOneIsNot() throws Exception {
        // Harm: after a restart a Start that failed no longer knows the run it replaced, whose
        // readings are lost; an older record no longer opens; or a record changed on disk puts a
        // run of another story in its place.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode earlier = run.deepCopy();
        run.put("id", "00000000-0000-0000-0000-000000000009").put("analysis", "a1b2-c3");
        run.putObject("failed").set("replaced", earlier);
        final String sound = json.writeValueAsString(document);
        Files.writeString(file, sound);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final var failed = java.util.Objects.requireNonNull(run(records).failed());
            assertThat(java.util.Objects.requireNonNull(failed.replaced()).id())
                    .as("the run it replaced")
                    .isEqualTo(earlier.path("id").asString());

            final var older = json.readTree(sound);
            ((ObjectNode) older.path("runs").iterator().next()).remove("failed");
            Files.writeString(file, json.writeValueAsString(older));
            records.forget("project");
            assertThat(run(records).failed()).as("an older record's run did not fail").isNull();

            final Map<String, java.util.function.Consumer<ObjectNode>> forged =
                    Map.of(
                            "of no analysis",
                            at -> at.putNull("analysis"),
                            "of another story",
                            at -> ((ObjectNode) at.at("/failed/replaced")).put("story", "ST2"),
                            "a replaced run that fails its own check",
                            at -> ((ObjectNode) at.at("/failed/replaced")).put("readingRounds", 0));
            for (final var each : forged.entrySet()) {
                final var tampered = json.readTree(sound);
                each.getValue().accept((ObjectNode) tampered.path("runs").iterator().next());
                Files.writeString(file, json.writeValueAsString(tampered));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("refused: " + each.getKey())
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void anOlderRunsIssuesNoLongerAskForAnAnalysisThatWaits() throws Exception {
        // Harm: a run written before an analysis moved its issues with the Start keeps an ask that
        // nothing answers any more, and every new Start of its story is refused for it.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        run.remove("taken");
        run.put("analysis", "a1b2-c3");
        final ObjectNode progress = (ObjectNode) run.path("issues").path("AA1");
        final var stopped = progress.deepCopy().put("needsYou", true).put("reason", "BLOCKED");
        progress.put("needsYou", true).put("reason", "ANALYSIS_WAITS");
        ((ObjectNode) run.path("issues")).set("AA2", stopped);
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final var issues = run(records).issues();
            assertThat(issues.get("AA1").needsYou()).as("asks nothing").isFalse();
            assertThat(issues.get("AA1").reason()).isEqualTo("NONE");
            assertThat(issues.get("AA2").needsYou()).as("another ask stays").isTrue();
        }
    }

    @Test
    void aRecordWithAStageTaskOfAStorysAnalysisIsRefusedInPlainWords() throws Exception {
        // Harm: a record kept from before a story's analysis ran in the analysis module opens with
        // a stage task whose result nothing takes any more, or is refused in words that do not
        // say why.
        writeTaskRecord("box");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode offer =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        ((ObjectNode) offer.path("binding").get("rule"))
                .put("result", "ANALYSIS")
                .set("role", role(Roles.ANALYST));
        ((ObjectNode) offer.path("binding")).set("role", role(Roles.ANALYST));
        ((ObjectNode) offer.get("arguments")).set("role", role(Roles.ANALYST));
        given((ObjectNode) offer.get("arguments"), "analysis.json");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThatThrownBy(() -> run(records))
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessageContaining(
                            "a stage task of a story's analysis or estimate, which this planner"
                                    + " no longer runs");
        }
    }

    /** A role as the work record writes it. */
    private static tools.jackson.databind.JsonNode role(
            final org.fuin.porelo.planner.core.Role role) {
        return WorkRecord.JSON.valueToTree(role);
    }

    /** A part of the freed offer of a run as written. */
    private static ObjectNode part(final ObjectNode run, final String name) {
        return (ObjectNode) run.get("offers").get(1).get(name);
    }

    /** The issues of a part of the freed offer of a run as written. */
    private static tools.jackson.databind.node.ArrayNode issues(
            final ObjectNode run, final String name) {
        return (tools.jackson.databind.node.ArrayNode) part(run, name).get("issues");
    }

    @Test
    void anAuthorsReworkAtItsOwnPullRequestIsReadBack() throws Exception {
        // Harm: once Porelo forwarded the work to its task's pull request, the saved rework offer
        // there is refused, so the record no longer opens and the author is never sent back.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String rework = "00000000-0000-0000-0000-000000000005";
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode offer = ((ObjectNode) run.get("offers").get(0)).deepCopy();
        offer.put("id", rework).put("status", "OFFERED");
        for (final String unbound : List.of("task", "containerId", "machine", "since", "ended")) {
            offer.putNull(unbound);
        }
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        arguments.put("again", true);
        final ObjectNode place = arguments.putObject("place");
        place.putNull("gatePush");
        place.putNull("pullRequest");
        place.put("ownPullRequest", true);
        ((tools.jackson.databind.node.ArrayNode) run.get("offers")).add(offer);
        run.putArray("placeOffers").add(rework);
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run read = run(records);
            assertThat(read.placeOffers()).as("the rework read back").containsExactly(rework);
            assertThat(WorkRun.placeStarts(read))
                    .as("the planner is given it again")
                    .extracting(Offered::offer)
                    .containsExactly(rework);
            assertThat(read.offers().getLast().arguments().place())
                    .as("at the own pull request")
                    .isEqualTo(RunPlace.own());
        }
    }

    @Test
    void aReviewerAReadOfAPlaceOfferedAndTheHeadItReviewedAreReadBack() throws Exception {
        // Harm: after a restart the reviewer a read offered is lost or refused, so the window never
        // starts it, or the reviewed head is lost, so the same push is reviewed again; an older
        // record without the reviewed head no longer opens; or a task at another task's work
        // whose role reads nothing, as changed on disk, is trusted.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String reviewer = "00000000-0000-0000-0000-000000000004";
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode offer = ((ObjectNode) run.get("offers").get(0)).deepCopy();
        offer.put("id", reviewer).put("status", "OFFERED");
        for (final String unbound : List.of("task", "containerId", "machine", "since", "ended")) {
            offer.putNull(unbound);
        }
        final ObjectNode arguments = (ObjectNode) offer.get("arguments");
        arguments.set("role", role(Roles.REVIEWER));
        arguments.put("lead", false);
        final ObjectNode place = arguments.putObject("place");
        place.putObject("gatePush").putNull("repository").put("name", "task");
        place.putNull("pullRequest");
        place.putNull("ownPullRequest");
        ((ObjectNode) offer.get("binding")).put("lead", false).put("state", "Reading");
        ((ObjectNode) offer.get("binding").get("rule"))
                .put("blocked", "Rework")
                .set("role", role(Roles.REVIEWER));
        ((tools.jackson.databind.node.ArrayNode) run.get("offers")).add(offer);
        run.putArray("placeOffers").add(reviewer);
        final String head = "0123456789abcdef0123456789abcdef01234567";
        ((ObjectNode) run.get("places").get("AA1")).put("reviewed", head);
        final String sound = json.writeValueAsString(document);
        Files.writeString(file, sound);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run read = run(records);
            assertThat(read.placeOffers()).as("the reviewer read back").containsExactly(reviewer);
            assertThat(read.offers().getLast().binding().role())
                    .as("its rule's role read back by its name and parts")
                    .isEqualTo(Roles.REVIEWER);
            assertThat(read.places().get("AA1").reviewed())
                    .as("the reviewed head read back")
                    .isEqualTo(head);
            assertThat(WorkRun.placeStarts(read))
                    .as("the planner is given it again")
                    .extracting(Offered::offer)
                    .containsExactly(reviewer);

            final var older = json.readTree(sound);
            final ObjectNode olderRun = (ObjectNode) older.path("runs").iterator().next();
            ((ObjectNode) olderRun.get("places").get("AA1")).remove("reviewed");
            Files.writeString(file, json.writeValueAsString(older));
            records.forget("project");
            final Run upgraded = run(records);
            assertThat(upgraded.places().get("AA1").reviewed())
                    .as("an older place names no reviewed head")
                    .isNull();

            final var tampered = json.readTree(sound);
            final ObjectNode at = (ObjectNode) tampered.path("runs").iterator().next();
            ((ObjectNode) at.get("offers").get(1).get("binding").get("rule"))
                    .putNull("blocked")
                    .set("role", role(Roles.AUTHOR));
            Files.writeString(file, json.writeValueAsString(tampered));
            records.forget("project");
            assertThatThrownBy(() -> run(records))
                    .as("a place offer at another task's work whose rule's role reads nothing")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aKeptPlacesReviewedHeadIsReadOnlyAsACommit() throws Exception {
        // Harm: a record changed on disk names a reviewed head that is no commit, so a read of the
        // place compares the head Porelo gives against a text no head can equal.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            for (final String wrong : List.of("zz", "a".repeat(39), "A".repeat(40))) {
                final var document = json.readTree(sound);
                place((ObjectNode) document.path("runs").iterator().next()).put("reviewed", wrong);
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> run(records)).as(wrong).isInstanceOf(WorkRefusal.class);
            }
            for (final String commit : List.of("a".repeat(40), "b".repeat(64))) {
                final var document = json.readTree(sound);
                place((ObjectNode) document.path("runs").iterator().next()).put("reviewed", commit);
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThat(run(records).places().get("AA1").reviewed()).isEqualTo(commit);
            }
            final var document = json.readTree(sound);
            place((ObjectNode) document.path("runs").iterator().next()).putNull("reviewed");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(run(records).places().get("AA1").reviewed()).isNull();
        }
    }

    @Test
    void aKeptPlacesRunStartedByHandIsReadOnlyWithItsStartAsAnInstant() throws Exception {
        // Harm: after a restart the run the person started by hand at a place is lost, so the issue
        // reads as nobody at work again; an older place without it no longer opens; or a start
        // changed on disk into no time is trusted.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final String since = "2026-01-01T01:00:00Z";
            final var started = json.readTree(sound);
            place((ObjectNode) started.path("runs").iterator().next()).put("again", since);
            Files.writeString(file, json.writeValueAsString(started));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("the start read back")
                    .isEqualTo(since);

            for (final String wrong : List.of("", "yesterday", "2026-01-01")) {
                final var document = json.readTree(sound);
                place((ObjectNode) document.path("runs").iterator().next()).put("again", wrong);
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("'%s'", wrong)
                        .isInstanceOf(WorkRefusal.class);
            }

            final var older = json.readTree(sound);
            place((ObjectNode) older.path("runs").iterator().next()).remove("again");
            Files.writeString(file, json.writeValueAsString(older));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("an older place names no run started by hand")
                    .isNull();
        }
    }

    @Test
    void aPlaceMarkedAtWorkByHandIsCheckedAgainstItsAuthorsRuns() throws Exception {
        // Harm: a record changed on disk marks a place at work by hand whose start lies before its
        // author's end, and the issue reads at work with no run that could be there.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final String after = "2026-01-01T00:00:01Z";
            final var started = json.readTree(sound);
            place((ObjectNode) started.path("runs").iterator().next()).put("again", after);
            Files.writeString(file, json.writeValueAsString(started));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("a start after its author's end loads")
                    .isEqualTo(after);

            final var before = json.readTree(sound);
            place((ObjectNode) before.path("runs").iterator().next())
                    .put("again", "2025-12-31T23:59:59Z");
            Files.writeString(file, json.writeValueAsString(before));
            records.forget("project");
            assertThatThrownBy(() -> run(records))
                    .as("a start before its author's end")
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessageContaining("fails its check");
        }
    }

    @Test
    void aPlaceStartedByHandAtItsAuthorsEndLoadsWhateverFractionTheEndCarries() throws Exception {
        // Harm: an end reported with more than nine fractional digits is written by the planner and
        // then fails to load, so the run is lost.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final var equal = json.readTree(sound);
            place((ObjectNode) equal.path("runs").iterator().next())
                    .put("again", "2026-01-01T00:00:00Z");
            Files.writeString(file, json.writeValueAsString(equal));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("a start at its author's end loads")
                    .isEqualTo("2026-01-01T00:00:00Z");

            final var long_ = json.readTree(sound);
            final ObjectNode run = (ObjectNode) long_.path("runs").iterator().next();
            ((ObjectNode) run.path("offers").get(0).path("ended"))
                    .put("at", "2026-01-01T00:00:00.1234567890Z");
            place(run).put("again", "2026-01-01T00:00:01Z");
            Files.writeString(file, json.writeValueAsString(long_));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("an end with ten fractional digits loads")
                    .isEqualTo("2026-01-01T00:00:01Z");
        }
    }

    @Test
    void aPlaceStartedByHandBeforeItsLastAuthorRunsEndIsRefused() throws Exception {
        // Harm: a start between the first and the last author run's end reads the issue at work
        // though a later run of its author ended after it.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
        final ObjectNode second = ((ObjectNode) run.path("offers").get(0)).deepCopy();
        second.put("id", "00000000-0000-0000-0000-000000000003");
        ((ObjectNode) second.path("ended")).put("at", "2026-01-01T00:00:10Z");
        ((tools.jackson.databind.node.ArrayNode) run.path("offers")).add(second);
        ((tools.jackson.databind.node.ArrayNode) place(run).path("authorRuns"))
                .add("00000000-0000-0000-0000-000000000003");
        place(run).put("again", "2026-01-01T00:00:05Z");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThatThrownBy(() -> run(records))
                    .isInstanceOf(WorkRefusal.class)
                    .hasMessageContaining("fails its check");
            place(run).put("again", "2026-01-01T00:00:10Z");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThat(run(records).places().get("AA1").again())
                    .as("a start at the last end loads")
                    .isEqualTo("2026-01-01T00:00:10Z");
        }
    }

    @Test
    void aKeptPlaceThatDoesNotFitItsRunIsRefusedAsTheRecordOpens() throws Exception {
        // Harm: a record changed on disk trusted: a place of an issue the run does not hold, an
        // author run that is no ended or void builder's offer of the issue in a container under
        // the place's task, one that stages a result or reviews, or a kept answer whose count says
        // fewer points stand open than it keeps.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        final List<java.util.function.Consumer<ObjectNode>> tampers =
                List.of(
                        run -> {
                            final ObjectNode places = (ObjectNode) run.get("places");
                            places.set("AA9", places.remove("AA1"));
                        },
                        run ->
                                place(run)
                                        .putArray("authorRuns")
                                        .add("00000000-0000-0000-0000-000000000009"),
                        run -> place(run).put("task", "other"),
                        run ->
                                ((ObjectNode) run.get("offers").get(0).get("binding").get("rule"))
                                        .put("blocked", "Rework")
                                        .set("role", role(Roles.READER)),
                        run -> ((ObjectNode) run.get("offers").get(0)).putNull("containerId"),
                        run -> ((ObjectNode) place(run).get("last")).put("pointsTotal", 0),
                        run ->
                                ((ObjectNode) run.get("offers").get(0))
                                        .put("status", "VOID")
                                        .putNull("containerId"),
                        run ->
                                ((ObjectNode) run.get("offers").get(0).get("binding").get("rule"))
                                        .put("result", "ANALYSIS"),
                        run ->
                                ((ObjectNode) run.get("offers").get(0).get("binding").get("rule"))
                                        .put("blocked", "Rework")
                                        .set("role", role(Roles.REVIEWER)),
                        run ->
                                ((ObjectNode) run.get("offers").get(0))
                                        .put("status", "VOID")
                                        .putNull("ended"),
                        run ->
                                ((ObjectNode) run.get("offers").get(0))
                                        .put("status", "STARTED")
                                        .putNull("ended"),
                        run -> {
                            final ObjectNode offer = (ObjectNode) run.get("offers").get(0);
                            ((ObjectNode) offer.get("binding")).putArray("issues").add("AA2");
                            ((ObjectNode) offer.get("arguments")).putArray("issues").add("AA2");
                        });
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            for (int i = 0; i < tampers.size(); i++) {
                final var document = json.readTree(sound);
                tampers.get(i).accept((ObjectNode) document.path("runs").iterator().next());
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("tamper " + i)
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aCarriedVoidAuthorRunWithItsEndOpensAgainAndAnOfferEndsAsItsStatusSays() throws Exception {
        // Harm: a run that replaced another carries that one's author run void with its end, and
        // the project's work record no longer opens after a restart; or an offer whose end
        // contradicts its status is trusted.
        final Run written = writePlaceRecord("VOID");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String sound = Files.readString(file);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            assertThat(run(records))
                    .as("the run with its void author run read back as written")
                    .isEqualTo(written);
            final List<java.util.function.Consumer<ObjectNode>> tampers =
                    List.of(
                            offer -> offer.put("status", "STARTED"),
                            offer -> offer.put("status", "ENDED").putNull("ended"));
            for (int i = 0; i < tampers.size(); i++) {
                final var document = json.readTree(sound);
                final ObjectNode run = (ObjectNode) document.path("runs").iterator().next();
                // No place holds the offer to its status here, only the offer's own check.
                run.putObject("places");
                tampers.get(i).accept((ObjectNode) run.get("offers").get(0));
                Files.writeString(file, json.writeValueAsString(document));
                records.forget("project");
                assertThatThrownBy(() -> run(records))
                        .as("tamper " + i)
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    private static ObjectNode place(final ObjectNode run) {
        return (ObjectNode) run.get("places").get("AA1");
    }

    private static Run run(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null)
                .locked(session -> session.read().runs().values().iterator().next());
    }

    /** A run whose builder of AA1 ended with its work waiting, kept with an answer read there. */
    private Run writePlaceRecord() {
        return writePlaceRecord("ENDED");
    }

    /**
     * A run whose builder of AA1, its offer in the status given, ended with its work waiting, kept
     * with an answer read there.
     */
    private Run writePlaceRecord(final String status) {
        final String story = "ST1";
        final var rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("codex", "model"),
                        Roles.forRule(null, null));
        final String id = "00000000-0000-0000-0000-000000000002";
        final var offer =
                new Offer(
                        id,
                        new WorkOrder.Task(
                                "alpha",
                                List.of("AA1"),
                                rule.role(),
                                "codex",
                                "model",
                                null,
                                "AGENT",
                                "Build"),
                        new NextStep.Binding(
                                story, "alpha", List.of("AA1"), true, "Building", "AGENT", rule),
                        status,
                        "task",
                        "box",
                        "workstation",
                        java.time.Instant.EPOCH.toString(),
                        new Ended("2026-01-01T00:00:00Z", true, "", "Built", 0),
                        "",
                        List.of(),
                        List.of(),
                        null);
        final java.time.Instant since = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final IssuePlace place =
                IssuePlace.atGate("task", id)
                        .read(
                                new ReviewOpen(
                                        "0123456789abcdef0123456789abcdef01234567",
                                        ReviewOpen.Decision.RETURNED,
                                        null,
                                        null,
                                        since,
                                        List.of(
                                                new ReviewOpen.Point(
                                                        "thread",
                                                        "a.txt",
                                                        3,
                                                        "owner",
                                                        since.plusSeconds(5))),
                                        0,
                                        0,
                                        true,
                                        null,
                                        "v1"));
        final var run =
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        story,
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        List.of(),
                        java.time.Instant.EPOCH.toString(),
                        List.of(offer),
                        Map.of("AA1", NextStep.Progress.start(2)),
                        false,
                        false,
                        null,
                        Map.of("AA1", place));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of(story, run)));
                                return true;
                            });
        }
        return run;
    }

    private static WorkOrder.Task arguments(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null)
                .locked(session -> session.read().runs().values().iterator().next())
                .offers()
                .getFirst()
                .arguments();
    }

    private static java.util.Map<String, List<String>> work(final WorkRecord records) {
        return records.open("project", "https://example.org/store.git", null)
                .locked(session -> session.read().runs().values().iterator().next())
                .offers()
                .getFirst()
                .arguments()
                .parameters();
    }

    @Test
    void aRecordWrittenBeforeRisksOpensWithItsRepositoriesMain() throws Exception {
        // An upgrade must not make a running story's work record unreadable when its run names
        // repositories, whose main was written without an effort, a basis and the offered agents.
        writeTaskRecord(
                "box",
                List.of(
                        new WorkProposal.Repository(
                                "alpha",
                                List.of(MADE_UP_ISSUE),
                                new WorkProposal.Main(
                                        "main",
                                        Roles.AUTHOR,
                                        "codex",
                                        "careful",
                                        "brief",
                                        "max",
                                        "Building, risk harm"))));
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode repository =
                (ObjectNode) document.path("runs").iterator().next().path("repositories").get(0);
        final ObjectNode main = (ObjectNode) repository.get("main");
        assertThat(main.has("effort") && main.has("basis"))
                .as("the reference record holds the effort and the basis")
                .isTrue();
        main.remove("effort");
        main.remove("basis");
        assertThat(main.has("offered"))
                .as("the reference record holds the main's offered agents")
                .isTrue();
        main.remove("offered");
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            final WorkProposal.Repository read = restored.repositories().getFirst();
            assertThat(read.main().agent())
                    .as("the older record keeps its repository's main")
                    .isEqualTo("codex");
            assertThat(read.main().effort()).as("the main's absent effort stays none").isNull();
            assertThat(read.main().basis()).as("the main's absent basis stays empty").isEmpty();
            assertThat(read.main().offered())
                    .as("the main's absent offered agents stay none")
                    .isEmpty();
        }
    }

    @Test
    void aRecordWhoseRunNamesTheSubAgentsOfItsOrderOpensAndItsTaskGoesOn() throws Exception {
        // Harm: an upgrade makes the record unreadable, so the person loses the running work of
        // every story of the project.
        final Run written =
                writeTaskRecord(
                        "box",
                        List.of(
                                new WorkProposal.Repository(
                                        "alpha",
                                        List.of(MADE_UP_ISSUE),
                                        new WorkProposal.Main(
                                                "main",
                                                Roles.AUTHOR,
                                                "codex",
                                                "careful",
                                                "brief"))));
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final var document = json.readTree(Files.readString(file));
        final ObjectNode repository =
                (ObjectNode) document.path("runs").iterator().next().path("repositories").get(0);
        repository.set(
                "subAgents",
                json.readTree(
                        """
                        [{"id":"alpha/%1$s/helper","issue":"%1$s","name":"builder","kind":"HELPER",
                          "agent":"codex","model":"careful","workingState":"Building",
                          "brief":"brief","choice":"KEEP","effort":"max","basis":"Building"}]
                        """
                                .formatted(MADE_UP_ISSUE)));
        Files.writeString(file, json.writeValueAsString(document));

        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs().values().iterator().next());
            assertThat(restored.repositories())
                    .as("the repository without its sub-agents")
                    .isEqualTo(written.repositories());
            assertThat(restored.offers())
                    .as("every task as it was recorded")
                    .isEqualTo(written.offers());
        }
    }

    @Test
    void handedResultsSurviveRestartAndARecordWrittenBeforeStagesReads() throws Exception {
        // Prevents a lost outcome saving a stage's result twice, and an older record that cannot
        // open losing the person's running work.
        final String offer = "00000000-0000-0000-0000-000000000002";
        final HandedResults.Handed handed =
                new HandedResults.Handed(
                        HandedResults.REFUSED,
                        "task",
                        List.of("AA1"),
                        List.of("issues[0].size: The size must be one of XS, S, M, L, XL."),
                        "",
                        2,
                        "");
        final Run run = writeTaskRecord("workstation");
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(
                                        new Snapshot(
                                                2,
                                                Map.of(run.story(), run),
                                                Map.of(offer, handed)));
                                return true;
                            });
        }
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final Map<String, HandedResults.Handed> restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().results());
            assertThat(restored)
                    .as("the offer's outcome after a restart")
                    .isEqualTo(Map.of(offer, handed));
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        final ObjectNode written =
                (ObjectNode) document.path("runs").iterator().next().path("offers").get(0);
        assertThat(document.remove("results")).as("the record holds the outcomes").isNotNull();
        final ObjectNode arguments = (ObjectNode) written.path("arguments");
        assertThat(arguments.has("result") && arguments.has("given"))
                .as("the reference record names the task's result file and given files")
                .isTrue();
        arguments.remove(List.of("result", "given"));
        assertThat(((ObjectNode) written.path("binding").path("rule")).remove("result"))
                .as("the reference record names what the rule hands back")
                .isNotNull();
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final Snapshot older =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read());
            assertThat(older.results())
                    .as("a record written before stages handed in results holds none")
                    .isEmpty();
            final Offer olderOffer = older.runs().values().iterator().next().offers().getFirst();
            assertThat(olderOffer.arguments().result())
                    .as("a task recorded before stages hands back no result")
                    .isNull();
            assertThat(olderOffer.binding().rule().result())
                    .as("a rule recorded before stages hands back no result")
                    .isNull();
        }
    }

    @Test
    void aResultThatMayStandAtTheTrackerIsStillSoAfterARestart() throws Exception {
        // Harm: a record the planner wrote itself cannot be opened, so the person's running work
        // is lost with it, or the result is sent on a board that does not show its first write.
        final String offer = "00000000-0000-0000-0000-000000000004";
        final HandedResults.Handed handed =
                new HandedResults.Handed(
                        HandedResults.UNSURE,
                        "task",
                        List.of("AA1"),
                        List.of(),
                        "",
                        2,
                        "",
                        Map.of("AA1", Map.of("Plan", "", "Size", "M")));
        final Run run = writeTaskRecord("workstation");
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(
                                        new Snapshot(
                                                2,
                                                Map.of(run.story(), run),
                                                Map.of(offer, handed)));
                                return true;
                            });
        }

        try (WorkRecord records = new WorkRecord(environment, false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            new WorkRun(new NoStore(), ProjectRules.NONE, record, java.time.Clock.systemUTC())
                    .repair();
            assertThat(record.latest().results())
                    .as("the offer's outcome after a restart and its repair")
                    .isEqualTo(Map.of(offer, handed));
        }

        // As written before it kept how the parts stood.
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        assertThat(((ObjectNode) document.path("results").path(offer)).remove("stood"))
                .as("the record keeps how the parts stood")
                .isNotNull();
        Files.writeString(file, json.writeValueAsString(document));
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final HandedResults.Handed older =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().results())
                            .get(offer);
            assertThat(older.status()).as("the older result").isEqualTo(HandedResults.UNSURE);
            assertThat(older.stood()).as("how its parts stood").isEmpty();
        }
    }

    @Test
    void aRecordWrittenBeforeSavesWereNamedOpensAndTheRepairAtOpenSettlesItsMarks()
            throws Exception {
        // Harm: a record that a save left pending before saves were named refused as malformed,
        // so the owner account's runs are lost, or its marks kept pending for good.
        final String offer = "00000000-0000-0000-0000-000000000003";
        final Run run = writeTaskRecord("workstation");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        ((ObjectNode) document.path("runs").path(run.story())).put("pending", true);
        final ObjectNode handed = document.putObject("results").putObject(offer);
        handed.put("status", HandedResults.PENDING);
        handed.put("task", "task");
        handed.putArray("issues").add("AA1");
        handed.putArray("faults");
        handed.put("reason", "");
        handed.put("order", 1);
        Files.writeString(file, json.writeValueAsString(document));
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final Snapshot older = record.locked(WorkRun.Session::read);
            assertThat(older.runs().get(run.story()).pending())
                    .as("the bare mark, read as a mark naming no save")
                    .isEqualTo(new PendingSave("", List.of()));
            assertThat(older.results().get(offer).save())
                    .as("the pending result, naming no save")
                    .isEmpty();

            new WorkRun(new NoStore(), ProjectRules.NONE, record, java.time.Clock.systemUTC())
                    .repair();

            final Snapshot repaired = record.latest();
            assertThat(repaired.runs().get(run.story()).halted()).as("the run halted").isTrue();
            assertThat(repaired.runs().get(run.story()).pending()).as("no mark left").isNull();
            assertThat(repaired.results().get(offer).status())
                    .as("the result, which may stand and is handed in again")
                    .isEqualTo(HandedResults.UNSURE);
        }
    }

    @Test
    void aForgedMarkIsRefusedAtOpenAndAMarkTheRecordWritesOpens() throws Exception {
        // Harm: a work.json edited by hand or another program carrying a mark the planner never
        // writes, named in logs and answers as if it were a save of its own.
        final Run run = writeTaskRecord("workstation");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String written = Files.readString(file);
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        final String uuid = "00000000-0000-0000-0000-00000000000b";
        final java.util.function.BiFunction<String, List<String>, Boolean> opens =
                (id, items) -> {
                    try {
                        final ObjectNode document = (ObjectNode) json.readTree(written);
                        final ObjectNode mark =
                                ((ObjectNode) document.path("runs").path(run.story()))
                                        .putObject("pending");
                        if (id == null) {
                            mark.putNull("id");
                        } else {
                            mark.put("id", id);
                        }
                        final var array = mark.putArray("items");
                        items.forEach(array::add);
                        Files.writeString(file, json.writeValueAsString(document));
                        try (WorkRecord records = new WorkRecord(environment, false)) {
                            records.open("project", "https://example.org/store.git", null)
                                    .locked(WorkRun.Session::read);
                            return true;
                        } catch (final WorkRefusal refused) {
                            assertThat(refused.getMessage())
                                    .as("the refusal")
                                    .contains("fails its check");
                            return false;
                        }
                    } catch (final java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };

        assertThat(opens.apply(uuid, List.of("AA1", "ST1"))).as("a save's mark").isTrue();
        assertThat(opens.apply("", List.of())).as("a mark from before saves were named").isTrue();
        assertThat(opens.apply(null, List.of("AA1"))).as("no id").isFalse();
        assertThat(opens.apply("save-1", List.of("AA1"))).as("an id that is no UUID").isFalse();
        assertThat(opens.apply("", List.of("AA1"))).as("no id, but items").isFalse();
        assertThat(opens.apply(uuid, List.of("AA\u00071"))).as("a control character").isFalse();
    }

    @Test
    void aTakesMarkIsReadBackAndOneNoTakeWritesIsRefusedAtOpen() throws Exception {
        // Harm: what a take cut off by a stop holds is lost, so its offer is void; or a record
        // changed on disk gives an offer a claim no take made.
        final Run run = writeTaskRecord("workstation");
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String written = Files.readString(file);
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        final String save = "00000000-0000-0000-0000-00000000000b";
        final String offer = "00000000-0000-0000-0000-000000000003";
        final java.util.function.BiFunction<String, Map<String, String>, Path> marked =
                (of, from) -> {
                    try {
                        final ObjectNode document = (ObjectNode) json.readTree(written);
                        final ObjectNode mark =
                                ((ObjectNode) document.path("runs").path(run.story()))
                                        .putObject("pending");
                        mark.put("id", save).putArray("items").add("AA1");
                        final ObjectNode take = mark.putObject("take").put("offer", of);
                        final ObjectNode states = take.putObject("from");
                        from.forEach(states::put);
                        return Files.writeString(file, json.writeValueAsString(document));
                    } catch (final java.io.IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                };

        marked.apply(offer, Map.of("AA1", "Backlog"));
        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .locked(WorkRun.Session::read)
                                    .runs()
                                    .get(run.story())
                                    .pending())
                    .as("a take's mark")
                    .isEqualTo(
                            new PendingSave(save, List.of("AA1"))
                                    .taking(offer, Map.of("AA1", "Backlog")));
        }
        for (final Map.Entry<String, Map<String, String>> each :
                List.of(
                        Map.entry("offer-1", Map.of("AA1", "Backlog")),
                        Map.entry(offer, Map.<String, String>of()),
                        Map.entry(offer, Map.of("AA1", " ")),
                        Map.entry(offer, Map.of("AA\u00071", "Backlog")))) {
            marked.apply(each.getKey(), each.getValue());
            try (WorkRecord records = new WorkRecord(environment, false)) {
                assertThatThrownBy(
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(WorkRun.Session::read))
                        .as("a mark of %s", each)
                        .isInstanceOf(WorkRefusal.class)
                        .hasMessageContaining("fails its check");
            }
        }
    }

    @Test
    void aReaderSeesEveryRunButOneWhoseSaveIsInFlight() throws Exception {
        // Harm: one save in flight freezing what readers see of every other story's run.
        final Run run = writeTaskRecord("workstation");
        final Run other =
                new Run(
                        "00000000-0000-0000-0000-000000000009",
                        "ST9",
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        List.of(),
                        Map.of(),
                        false,
                        false,
                        null);
        final Run marked =
                new Run(
                        run.id(),
                        run.story(),
                        run.to(),
                        run.mode(),
                        run.comment(),
                        run.coordinator(),
                        run.readingRounds(),
                        run.issueReadingRounds(),
                        run.repositories(),
                        run.since(),
                        run.offers(),
                        run.issues(),
                        run.stopped(),
                        run.halted(),
                        new PendingSave("00000000-0000-0000-0000-00000000000a", List.of("AA1")));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            record.locked(
                    session -> {
                        session.read();
                        session.write(new Snapshot(2, Map.of(run.story(), marked, "ST9", other)));
                        return true;
                    });

            final Snapshot seen = record.latest();
            assertThat(seen.runs().get("ST9"))
                    .as("the other story's run, as written")
                    .isEqualTo(other);
            assertThat(seen.runs().get(run.story()))
                    .as("the run whose save is in flight, as last settled")
                    .isEqualTo(run);
        }
    }

    /** A store no call of these tests reaches. */
    private static final class NoStore implements org.fuin.porelo.planner.store.PlanningStore {
        @Override
        public org.fuin.porelo.planner.store.Board board() {
            throw new UnsupportedOperationException("not read");
        }

        @Override
        public org.fuin.porelo.planner.store.Board refresh() {
            throw new UnsupportedOperationException("not read");
        }
    }

    @Test
    void aRecordWrittenBeforeOpensAndHoldsNoAssistantOfThePerson() throws Exception {
        // Harm: a record of the version before stops all work, or a discussion it followed is
        // taken for the person's assistant and may write on the board.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of()));
                                return true;
                            });
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        document.remove("boardAssistants");
        document.putObject("ideas")
                .putObject("porelo-project_talk#3")
                .put("status", "DONE")
                .put("story", "ST7")
                .put("order", 1)
                .putArray("pushed");
        document.putObject("followed")
                .putObject(OFFER)
                .put("since", "2026-11-25T08:00:00Z")
                .put("order", 2)
                .put("closed", false)
                .putArray("names")
                .add("porelo-project_talk");
        document.putObject("reports")
                .putObject("porelo-project_talk")
                .put("seq", 3)
                .put("order", 3);
        Files.writeString(file, json.writeValueAsString(document));

        try (WorkRecord records = new WorkRecord(environment, false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            assertThat(record.latest().generation()).as("the record opened").isEqualTo(1);
            assertThat(record.latest().boardAssistants()).as("the assistants").isEmpty();
            record.locked(
                    session -> {
                        session.write(withAssistant(session.read()));
                        return true;
                    });
        }

        assertThat(json.readTree(Files.readString(file)).propertyNames())
                .as("the record written since")
                .doesNotContain("ideas", "followed", "reports");
        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .latest()
                                    .boardAssistants())
                    .as("an assistant noted since stands after a restart")
                    .containsExactly(Map.entry(OFFER, ASSISTANT));
        }
    }

    @Test
    void anAssistantNotedBeforeOneCouldBeAStorysIsReadAsOneOfNoStory() throws Exception {
        // Harm: a planner that is replaced cannot open its record any more, and all work stops.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of()));
                                return true;
                            });
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        document.putObject("boardAssistants").put(OFFER, ASSISTANT_STARTED.toString());
        Files.writeString(file, json.writeValueAsString(document));

        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .latest()
                                    .boardAssistants())
                    .as("its start, and no story")
                    .containsExactly(
                            Map.entry(
                                    OFFER,
                                    new org.fuin.porelo.planner.core.work.BoardStart(
                                            ASSISTANT_STARTED, null)));
        }
    }

    @Test
    void anAssistantUnderNoOfferOrWithoutItsStartIsRefused() throws Exception {
        // Harm: a record changed by hand names a key the planner never gave as the assistant's.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of()));
                                return true;
                            });
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final ObjectNode document = (ObjectNode) json.readTree(Files.readString(file));
        final Map<String, java.util.function.Consumer<ObjectNode>> forgeries =
                Map.of(
                        "a key that is no offer",
                        kept -> kept.put("../escape", "2026-11-25T08:00:00Z"),
                        "an offer in capitals",
                        kept ->
                                kept.put(
                                        OFFER.toUpperCase(java.util.Locale.ROOT),
                                        "2026-11-25T08:00:00Z"),
                        "a start that is no time",
                        kept -> kept.put(OFFER, "escape"),
                        "no start",
                        kept -> kept.putNull(OFFER),
                        "a story that is none",
                        kept ->
                                kept.putObject(OFFER)
                                        .put("at", "2026-11-25T08:00:00Z")
                                        .put("story", "../escape"));
        for (final Map.Entry<String, java.util.function.Consumer<ObjectNode>> forgery :
                forgeries.entrySet()) {
            final ObjectNode forged = document.deepCopy();
            forgery.getValue().accept(forged.putObject("boardAssistants"));
            Files.writeString(file, json.writeValueAsString(forged));
            try (WorkRecord records = new WorkRecord(environment, false)) {
                final WorkRefusal refused =
                        catchThrowableOfType(
                                WorkRefusal.class,
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(session -> session.read()));
                assertThat(refused).as("%s is refused", forgery.getKey()).isNotNull();
                assertThat(reason(refused)).as("its words").doesNotContain("escape");
            }
        }
    }

    private Run writeRefusedRecord(final String status, final StartRefusal refusal) {
        return writeRefusedRecord(status, refusal, Map.of());
    }

    private Run writeRefusedRecord(
            final String status,
            final StartRefusal refusal,
            final Map<String, NextStep.Progress> issues) {
        final String story = "ST1";
        final var rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("codex", "model"),
                        Map.of(Risk.HARM, new WorkRule.ForRisk(Map.of("codex", "careful"), "max")),
                        null,
                        Roles.forRule(null, null));
        final var task =
                new WorkOrder.Task(
                        "alpha",
                        List.of(),
                        rule.role(),
                        "codex",
                        "careful",
                        "max",
                        "AGENT",
                        "Build");
        final var offer =
                new Offer(
                        "00000000-0000-0000-0000-000000000002",
                        task,
                        new NextStep.Binding(
                                story, "alpha", List.of(), true, "Building", "AGENT", rule),
                        status,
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
                        new NextStep.Settings("AGENT", "codex", "careful"),
                        refusal);
        final var run =
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        story,
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        List.of(),
                        java.time.Instant.EPOCH.toString(),
                        List.of(offer),
                        issues,
                        false,
                        false,
                        null);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of(story, run)));
                                return true;
                            });
        }
        return run;
    }

    private Run writeTaskRecord(final String machine) {
        return writeTaskRecord(machine, "STARTED", null, List.of());
    }

    private Run writeTaskRecord(
            final String machine, final String status, final @Nullable Ended ended) {
        return writeTaskRecord(machine, status, ended, List.of());
    }

    private Run writeTaskRecord(
            final String machine, final List<WorkProposal.Repository> repositories) {
        return writeTaskRecord(machine, "STARTED", null, repositories);
    }

    private Run writeTaskRecord(
            final String machine,
            final String status,
            final @Nullable Ended ended,
            final List<WorkProposal.Repository> repositories) {
        final String story = String.format("ST%d", 1);
        final var rule =
                new WorkRule(
                        List.of("Backlog"),
                        "Review",
                        null,
                        null,
                        WorkRule.Per.REPOSITORY,
                        List.of("AGENT"),
                        "Build",
                        Map.of("codex", "model"),
                        Map.of(Risk.HARM, new WorkRule.ForRisk(Map.of("codex", "careful"), "max")),
                        null,
                        Roles.forRule(null, null));
        final var task =
                new WorkOrder.Task(
                        "alpha",
                        List.of(),
                        rule.role(),
                        "codex",
                        "careful",
                        "max",
                        "AGENT",
                        "Build");
        final String since = java.time.Instant.EPOCH.toString();
        final var offer =
                new Offer(
                        "00000000-0000-0000-0000-000000000002",
                        task,
                        new NextStep.Binding(
                                story, "alpha", List.of(), true, "Building", "AGENT", rule),
                        status,
                        "task",
                        "box",
                        machine,
                        since,
                        ended,
                        "",
                        List.of(),
                        List.of(),
                        null);
        final var run =
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        story,
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        repositories,
                        since,
                        List.of(offer),
                        Map.of(),
                        false,
                        false,
                        null);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(1, Map.of(story, run)));
                                return true;
                            });
        }
        return run;
    }

    @Test
    void aLatestReadOfAnotherSourcesRecordAnswersNoRunsAndLeavesTheFile() throws Exception {
        // Prevents a read without the lock from wiping another planning source's runs.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", "main")
                    .locked(
                            session -> {
                                session.write(new Snapshot(9, Map.of()));
                                return null;
                            });
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final byte[] before = Files.readAllBytes(file);
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final Snapshot read =
                    records.open("project", "https://example.org/other.git", "main").latest();
            assertThat(read.generation()).as("another source's record read").isZero();
        }
        assertThat(Files.readAllBytes(file))
                .as("the other source's record after a read without the lock")
                .isEqualTo(before);
    }

    @Test
    void aRecordSurvivesRestartAndIsReplacedWhenItsSourceChanges() throws Exception {
        // Prevents lost work on restart and runs inherited from another store.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", "main")
                    .locked(
                            session -> {
                                session.write(new Snapshot(9, Map.of()));
                                return null;
                            });
        }
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final long generation =
                    records.open("project", "https://example.org/store.git", "main")
                            .locked(s -> s.read().generation());
            assertThat(generation).as("the durable generation survives a new service").isEqualTo(9);
            final long reset =
                    records.open("project", "https://example.org/other.git", "main")
                            .locked(s -> s.read().generation());
            assertThat(reset).as("a different planning source has no old runs").isZero();
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        assertThat(Files.getPosixFilePermissions(file))
                .as("only the owner can read or write task reports")
                .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void completedReadingsFindingsAndGrantedAllowancesSurviveRestart() throws Exception {
        // Prevents lost findings or reset reading allowances after restart.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var finding =
                new WorkEnds.Finding(
                        1, WorkEnds.Severity.BLOCKING, "src/A.java", 7, "Preserve data");
        final var progress =
                new NextStep.Progress(
                        new ReadingCycle.Rounds(13, 13, true),
                        List.of(finding),
                        true,
                        "ROUND_LIMIT",
                        "Findings:\n1. blocking | src/A.java | 7 | Preserve data");
        final var run =
                new Run(
                        "00000000-0000-0000-0000-000000000001",
                        "ST1",
                        "Building",
                        "AGENT",
                        "",
                        "START",
                        2,
                        List.of(),
                        List.of(),
                        "2026-01-01T00:00:00Z",
                        List.of(),
                        Map.of("AA1", progress),
                        false,
                        false,
                        null);
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(2, Map.of("ST1", run)));
                                return null;
                            });
        }
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final Run restored =
                    records.open("project", "https://example.org/store.git", null)
                            .locked(s -> s.read().runs().get("ST1"));
            assertThat(restored).as("the complete reading state is durable").isEqualTo(run);
            assertThat(restored.issues().get("AA1").rounds().roundsMost())
                    .as("extensions beyond the initial bound are retained")
                    .isEqualTo(13);
            final Path file = directory.resolve("porelo-planner/project/work.json");
            final String saved = Files.readString(file);
            assertThat(saved)
                    .as("the stopped reading is present in the reference record")
                    .contains("\"stopped\":true");
            for (final String invalid :
                    List.of(
                            saved.replace("\"stopped\":true", "\"stopped\":null"),
                            saved.replace("\"stopped\":true", "\"stopped\":\"false\""),
                            saved.replace("\"rounds\":13", "\"rounds\":1.5"))) {
                Files.writeString(file, invalid);
                // The record is read once, at open, so it is opened anew to read the change.
                records.forget("project");
                assertThatThrownBy(
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(s -> s.read()))
                        .as("a missing primitive cannot silently clear the stop")
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aSecondPlannerCannotWriteUntilTheFirstCloses() {
        // Prevents competing planner processes from overwriting each other's counts and offers.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord first = new WorkRecord(environment, false);
                WorkRecord second = new WorkRecord(environment, false)) {
            first.open("project", "https://example.org/store.git", null).locked(s -> s.read());
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () ->
                                    second.open("project", "https://example.org/store.git", null)
                                            .locked(s -> s.read()));
            assertThat(refused)
                    .as("the stable file lock refuses a competing writer without waiting")
                    .isNotNull();
            assertThat(reason(refused))
                    .as("the person learns that another planner holds this project's record")
                    .contains("planner", "project");
        }
    }

    @Test
    void requestsInOnePlannerWaitForTheSameRecordAndThenSucceed() throws Exception {
        // Prevents concurrent requests from returning 503 after another request commits a write.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false);
                var executor = Executors.newFixedThreadPool(2)) {
            final var record = records.open("project", "https://example.org/store.git", null);
            final var held = new CompletableFuture<Boolean>();
            final var release = new CompletableFuture<Boolean>();
            final var calling = new CountDownLatch(1);
            final var first =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                session.write(new Snapshot(1, Map.of()));
                                                held.complete(true);
                                                release.orTimeout(
                                                                30,
                                                                java.util.concurrent.TimeUnit
                                                                        .SECONDS)
                                                        .join();
                                                return session.read().generation();
                                            }));
            final java.util.concurrent.Future<Long> second;
            try {
                assertThat(held.get(5, TimeUnit.SECONDS))
                        .as("the first request has committed while holding the project lock")
                        .isTrue();
                second =
                        executor.submit(
                                () -> {
                                    calling.countDown();
                                    return record.locked(session -> session.read().generation());
                                });
                assertThat(calling.await(5, TimeUnit.SECONDS))
                        .as("the second request reaches the same record before release")
                        .isTrue();
                assertThatThrownBy(() -> second.get(100, TimeUnit.MILLISECONDS))
                        .as("the second request waits instead of refusing the local writer")
                        .isInstanceOf(TimeoutException.class);
            } finally {
                release.complete(true);
            }
            assertThat(first.get(5, TimeUnit.SECONDS))
                    .as("the first request finishes its committed generation")
                    .isEqualTo(1);
            assertThat(second.get(5, TimeUnit.SECONDS))
                    .as("the waiting request succeeds and observes the committed generation")
                    .isEqualTo(1);
            records.forget("project");
            assertThatThrownBy(() -> record.locked(session -> session.read()))
                    .as("forget closes the old record after the waiting requests finish")
                    .isInstanceOf(WorkRefusal.class);
            try (WorkRecord another = new WorkRecord(environment, false)) {
                final Long generation =
                        another.open("project", "https://example.org/store.git", null)
                                .locked(session -> Long.valueOf(session.read().generation()));
                assertThat(generation)
                        .as("forget releases the file lock for another planner")
                        .isEqualTo(1L);
            }
        }
    }

    @Test
    void linkedOrOversizedRecordsAreRefusedBeforeReading() throws Exception {
        // Prevents following a planted link and allocating an unbounded local record.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            s -> {
                                s.write(new Snapshot(1, Map.of()));
                                return null;
                            });
        }
        final Path file = directory.resolve("porelo-planner/project/work.json");
        Files.delete(file);
        final Path secret = Files.writeString(directory.resolve("private"), "never read");
        Files.createSymbolicLink(file, secret);
        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(s -> s.read()))
                    .as("a symlink cannot become the record")
                    .isInstanceOf(WorkRefusal.class);
        }
        Files.delete(file);
        try (var out =
                java.nio.channels.FileChannel.open(
                        file,
                        java.nio.file.StandardOpenOption.CREATE_NEW,
                        java.nio.file.StandardOpenOption.WRITE)) {
            out.position(WorkRecord.MOST_RECORD);
            out.write(java.nio.ByteBuffer.wrap(new byte[] {0}));
        }
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThatThrownBy(
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(s -> s.read()))
                    .as("size is bounded before JSON is read")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void relativeOrParentTraversingStatePathsAreRefused() {
        // Prevents environment paths from redirecting private records.
        for (final String path : new String[] {"", "relative", directory + "/../elsewhere"}) {
            try (WorkRecord records = new WorkRecord(Map.of("XDG_STATE_HOME", path), false)) {
                assertThatThrownBy(
                                () ->
                                        records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)
                                                .locked(s -> s.read()))
                        .as("state roots must be absolute without parent traversal")
                        .isInstanceOf(WorkRefusal.class);
            }
        }
    }

    @Test
    void aWritableAncestorCannotRedirectTheRecord() throws Exception {
        // Prevents another account from replacing a record ancestor during a save.
        final Path shared = Files.createDirectory(directory.resolve("shared"));
        Files.setPosixFilePermissions(shared, PosixFilePermissions.fromString("rwxrwxrwx"));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", shared.toString()), false)) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(s -> s.read()));
            assertThat(refused)
                    .as("unprotected writable ancestors cannot hold private work")
                    .isNotNull();
            assertThat(reason(refused))
                    .as("the reason names the writable state directory by its variable alone")
                    .contains("$XDG_STATE_HOME")
                    .doesNotContain(directory.toString());
        }
        assertThat(shared.resolve("porelo-planner/project/work.json"))
                .as("no record is published through the unsafe path")
                .doesNotExist();
    }

    @Test
    void unreadableOrLostRecordsNeverInventAZeroCountRun() throws Exception {
        // Prevents record loss or corruption from silently granting a fresh reading allowance.
        final var environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final var record = records.open("project", "https://example.org/store.git", null);
            final Map<String, Run> runs = record.locked(s -> s.read().runs());
            assertThat(runs).as("a missing record means unknown work").isEmpty();
            record.locked(
                    s -> {
                        s.write(new Snapshot(1, Map.of()));
                        return null;
                    });
            Files.writeString(
                    directory.resolve("porelo-planner/project/work.json"),
                    "{\"version\":1,\"version\":1}");
        }
        try (WorkRecord records = new WorkRecord(environment, false)) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () -> records.open("project", "https://example.org/store.git", null));
            assertThat(refused)
                    .as("duplicate or unreadable JSON cannot reset the record")
                    .isNotNull();
            assertThat(reason(refused))
                    .as("the reason says the record is not valid JSON, quoting none of it")
                    .contains("The work record is not valid JSON.")
                    .doesNotContain("version");
            assertThat(
                            catchThrowableOfType(
                                    WorkRefusal.class,
                                    () ->
                                            records.open(
                                                    "project",
                                                    "https://example.org/store.git",
                                                    null)))
                    .as("a refused open lets its file guard go, so the same refusal comes again")
                    .isNotNull()
                    .satisfies(again -> assertThat(reason(again)).contains("JSON"));
        }
    }

    @Test
    void aHomeOthersCanWriteIsNamedFromTheHomeAndNeverByItsAbsolutePath() throws Exception {
        // Prevents a stopped project with no way to find what to fix, and the account's home
        // path reaching whatever reads or logs the answer.
        final Path home = Files.createDirectory(directory.resolve("home"));
        Files.setPosixFilePermissions(home, PosixFilePermissions.fromString("rwxrwxrwx"));
        try (WorkRecord records = new WorkRecord(Map.of("HOME", home.toString()), false)) {
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () ->
                                    records.open("project", "https://example.org/store.git", null)
                                            .locked(s -> s.read()));
            assertThat(refused).as("a home others can write holds no record").isNotNull();
            assertThat(reason(refused))
                    .as("the reason names the home as ~ and says who can write it")
                    .contains("~", "group")
                    .doesNotContain(directory.toString());
            assertThat(refused.getMessage())
                    .as("the refusal's own words carry no absolute path either")
                    .doesNotContain(directory.toString());
        }
    }

    @Test
    void aSecondRecordOnTheSameStateDirectoryIsRefusedWhenItOpens() {
        // Prevents two planners serving one project from both writing work.json and losing runs.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord first = new WorkRecord(environment, false);
                WorkRecord second = new WorkRecord(environment, false)) {
            first.open("project", "https://example.org/store.git", null);
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () -> second.open("project", "https://example.org/store.git", null));
            assertThat(refused)
                    .as("the second record is refused at open, before it answers anything")
                    .isNotNull();
            assertThat(reason(refused))
                    .as("the refusal names the planner holding the record")
                    .contains("Another planner holds the work record of project");
            assertThat(directory.resolve("porelo-planner/project/work.json"))
                    .as("the refused record wrote nothing")
                    .doesNotExist();
            first.forget("project");
            final Map<String, Run> runs =
                    second.open("project", "https://example.org/store.git", null)
                            .locked(s -> s.read().runs());
            assertThat(runs).as("the guard is let go when the first record closes").isEmpty();
        }
    }

    @Test
    void aSaveInFlightIsRecordedBeforeTheGuardIsLetGo() throws Exception {
        // Prevents a save cut off by the close, its run lost, and a guard let go while the old
        // record still writes.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofSeconds(10));
                var executor = Executors.newFixedThreadPool(3)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final var saving = executor.submit(() -> heldSave(record, entered, release, 4));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final var forgetting = ThreadPoints.run(() -> records.forget("project"));
            forgetting.reaches("drain");
            try (WorkRecord second = new WorkRecord(environment, false)) {
                assertThat(
                                catchThrowableOfType(
                                        WorkRefusal.class,
                                        () ->
                                                second.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)))
                        .as("the guard is held while the save is in flight")
                        .isNotNull();
            }
            assertThat(forgetting.task().isDone()).as("the close waits for the save").isFalse();
            release.countDown();
            assertThat(saving.get(5, TimeUnit.SECONDS)).as("the save was recorded").isTrue();
            forgetting.task().get(5, TimeUnit.SECONDS);
        }
        try (WorkRecord after = new WorkRecord(environment, false)) {
            assertThat(heldGeneration(after.open("project", "https://example.org/store.git", null)))
                    .as("the save's generation is on the disk once the guard is let go")
                    .isEqualTo(4);
        }
    }

    @Test
    void anotherProjectOpensWhileOneWaitsForItsSave() throws Exception {
        // Prevents one project's slow save stopping every other project's opening.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofSeconds(10));
                var executor = Executors.newFixedThreadPool(3)) {
            final WorkRun.Record record =
                    records.open("slow", "https://example.org/store.git", null);
            final var saving = executor.submit(() -> heldSave(record, entered, release, 2));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final var forgetting = ThreadPoints.run(() -> records.forget("slow"));
            forgetting.reaches("drain");
            try {
                final long other =
                        executor.submit(
                                        () -> {
                                            final WorkRun.Record opened =
                                                    records.open(
                                                            "other",
                                                            "https://example.org/store.git",
                                                            null);
                                            opened.locked(
                                                    session -> {
                                                        session.write(new Snapshot(3, Map.of()));
                                                        return null;
                                                    });
                                            return heldGeneration(opened);
                                        })
                                .get(2, TimeUnit.SECONDS);
                assertThat(other)
                        .as("the other project opened and answered meanwhile")
                        .isEqualTo(3);
                assertThat(forgetting.task().isDone()).as("the slow one still waits").isFalse();
            } finally {
                release.countDown();
            }
            saving.get(5, TimeUnit.SECONDS);
            forgetting.task().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aSaveThatDoesNotEndRefusesTheCloseNamingTheProjectAndKeepsTheGuard() throws Exception {
        // Prevents a hung save making the close let go of the guard while the save still writes,
        // an entry being closed handed out again, and a refusal that does not say which project.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final var saving = executor.submit(() -> heldSave(record, entered, release, 4));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                final WorkRefusal refused =
                        catchThrowableOfType(WorkRefusal.class, () -> records.forget("project"));
                assertThat(refused).as("the close gives up after its bound").isNotNull();
                assertThat(refused.parameters()).containsEntry("project", "project");
                assertThat(reason(refused))
                        .as("the refusal says the save did not end in time")
                        .contains("A save of project did not end within 0.2 s");
                assertThat(
                                catchThrowableOfType(
                                        WorkRefusal.class,
                                        () ->
                                                records.open(
                                                        "project",
                                                        "https://example.org/store.git",
                                                        null)))
                        .as("the entry being closed is not handed out again")
                        .isNotNull();
                try (WorkRecord second = new WorkRecord(environment, false)) {
                    assertThat(
                                    catchThrowableOfType(
                                            WorkRefusal.class,
                                            () ->
                                                    second.open(
                                                            "project",
                                                            "https://example.org/store.git",
                                                            null)))
                            .as("the guard is kept while the save may still write")
                            .isNotNull();
                }
            } finally {
                release.countDown();
            }
            assertThat(saving.get(5, TimeUnit.SECONDS))
                    .as("the save given up on still ends and is recorded")
                    .isTrue();
            records.forget("project");
        }
        try (WorkRecord after = new WorkRecord(environment, false)) {
            assertThat(heldGeneration(after.open("project", "https://example.org/store.git", null)))
                    .isEqualTo(4);
        }
    }

    @Test
    void aCallerWaitingForTheLockIsRefusedOnceClosingBegins() throws Exception {
        // Prevents a caller that waits for the lock, holding monitors of its own, from waiting
        // for a save the close gave up on, and a new caller from queueing behind it.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(3)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final var saving = executor.submit(() -> heldSave(record, entered, release, 4));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                final var waiting = ThreadPoints.start(() -> heldGeneration(record));
                waiting.reaches("enter");
                assertThat(catchThrowableOfType(WorkRefusal.class, () -> records.forget("project")))
                        .isNotNull();
                assertThat(
                                catchThrowableOfType(
                                        java.util.concurrent.ExecutionException.class,
                                        () -> waiting.task().get(2, TimeUnit.SECONDS)))
                        .as("the waiting caller is refused, not left waiting")
                        .hasCauseInstanceOf(WorkRefusal.class);
                assertThat(catchThrowableOfType(WorkRefusal.class, () -> heldGeneration(record)))
                        .as("a new caller is refused at once")
                        .isNotNull();
            } finally {
                release.countDown();
            }
            saving.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void whoeverWaitsForTheRecordGetsItInTheOrderOfComing() throws Exception {
        // Harm: a call that came first passed by later ones again and again, so one person's save
        // waits for as long as others keep coming.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10));
                var executor = Executors.newCachedThreadPool()) {
            final WorkRecord.Entry record = entry(records);
            final var holder =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                entered.countDown();
                                                await(release);
                                                return true;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final List<Integer> order = java.util.Collections.synchronizedList(new ArrayList<>());
            final List<java.util.concurrent.Future<Boolean>> waiting = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                final int number = i;
                final var began = new CompletableFuture<Thread>();
                waiting.add(
                        executor.submit(
                                () -> {
                                    began.complete(Thread.currentThread());
                                    return record.locked(session -> order.add(number));
                                }));
                final Thread thread = began.get(5, TimeUnit.SECONDS);
                until(() -> records.awaited("project", thread));
                // Long enough that a wait which gives its place up now and then has done so.
                Thread.sleep(17);
            }

            release.countDown();

            assertThat(holder.get(5, TimeUnit.SECONDS)).isTrue();
            for (final var each : waiting) {
                each.get(5, TimeUnit.SECONDS);
            }
            assertThat(order)
                    .as("who had the record, in the order they came")
                    .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11);
        }
    }

    @Test
    void aCloseEndsEveryThreadThatWaitsForTheRecordAtOnce() throws Exception {
        // Harm: a stop held up by calls that wait for a record no one gives them any more.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(300));
                var executor = Executors.newCachedThreadPool()) {
            final WorkRecord.Entry record = entry(records);
            final var holder =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                entered.countDown();
                                                await(release);
                                                return true;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final List<java.util.concurrent.Future<Boolean>> waiting = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                final var began = new CompletableFuture<Thread>();
                waiting.add(
                        executor.submit(
                                () -> {
                                    began.complete(Thread.currentThread());
                                    return record.locked(session -> true);
                                }));
                final Thread thread = began.get(5, TimeUnit.SECONDS);
                until(() -> records.awaited("project", thread));
            }
            try {
                assertThat(catchThrowableOfType(WorkRefusal.class, () -> records.forget("project")))
                        .as("the close while the holder still works")
                        .isNotNull();
                for (final var each : waiting) {
                    assertThat(
                                    catchThrowableOfType(
                                            java.util.concurrent.ExecutionException.class,
                                            () -> each.get(2, TimeUnit.SECONDS)))
                            .as("a thread that waited")
                            .hasCauseInstanceOf(WorkRefusal.class);
                }
            } finally {
                release.countDown();
            }
            assertThat(holder.get(5, TimeUnit.SECONDS)).isTrue();
        }
    }

    @Test
    void aCloseWhoseQueueUsedItsWholeTimeStillWaitsForTheEndingOfItsLastSave() throws Exception {
        // Harm: the last save is written and the stop leaves it marked as begun, since nothing of
        // the time was left for the milliseconds its ending takes in the record.
        final var entered = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, WorkRecord.DRAIN);
                var executor = Executors.newCachedThreadPool()) {
            final WorkRecord.Entry record = entry(records);
            final var ending =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                entered.countDown();
                                                try {
                                                    Thread.sleep(100);
                                                } catch (final InterruptedException e) {
                                                    throw new IllegalStateException(e);
                                                }
                                                return true;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            records.ending(Duration.ZERO);
            records.forget("project", Duration.ZERO);

            assertThat(ending.get(5, TimeUnit.SECONDS)).as("the save's ending").isTrue();
        }
    }

    @Test
    void theRecordsOfAStopShareTheOneTimeTheyHaveBesideTheQueues() throws Exception {
        // Harm: each project's record waits its own time after the stop's is over, so the planner
        // is killed before its last record is closed.
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(15));
                var executor = Executors.newCachedThreadPool()) {
            for (final String project : List.of("one", "two", "three")) {
                final var entered = new CountDownLatch(1);
                final WorkRun.Record record = records.open(project, "repository", null);
                executor.submit(
                        () ->
                                record.locked(
                                        session -> {
                                            entered.countDown();
                                            await(release);
                                            return true;
                                        }));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            }
            try {
                records.ending(Duration.ZERO);
                final long began = System.nanoTime();
                for (final String project : List.of("one", "two", "three")) {
                    assertThat(
                                    catchThrowableOfType(
                                            WorkRefusal.class,
                                            () -> records.forget(project, Duration.ZERO)))
                            .as(project)
                            .isNotNull();
                }
                assertThat(Duration.ofNanos(System.nanoTime() - began))
                        .as("the three closes, each held by a save")
                        .isLessThan(Duration.ofMillis(1900));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void anOpenDuringACloseWaitsForItAndAnswersANewEntry() throws Exception {
        // Prevents an open slipping past a close under way and serving the project beside the
        // old entry, or failing on the guard the old one still holds.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofSeconds(10));
                var executor = Executors.newFixedThreadPool(3)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final var saving = executor.submit(() -> heldSave(record, entered, release, 4));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final var forgetting = ThreadPoints.run(() -> records.forget("project"));
            forgetting.reaches("drain");
            final var opening =
                    ThreadPoints.start(
                            () -> records.open("project", "https://example.org/store.git", null));
            try {
                opening.reaches("open");
                assertThat(opening.task().isDone())
                        .as("the open waits for the close under way")
                        .isFalse();
            } finally {
                release.countDown();
            }
            saving.get(5, TimeUnit.SECONDS);
            forgetting.task().get(5, TimeUnit.SECONDS);
            final WorkRun.Record reopened = opening.task().get(5, TimeUnit.SECONDS);
            assertThat(reopened).as("a new entry, never the closed one").isNotSameAs(record);
            assertThat(heldGeneration(reopened))
                    .as("the new entry reads what the save recorded")
                    .isEqualTo(4);
        }
    }

    /** A save that writes its generation once released, answering whether it was recorded. */
    private static boolean heldSave(
            final WorkRun.Record record,
            final CountDownLatch entered,
            final CountDownLatch release,
            final long generation) {
        return record.locked(
                session -> {
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (final InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    session.write(new Snapshot(generation, Map.of()));
                    return true;
                });
    }

    @Test
    void aStepIsAnsweredWhileAWriterWorksBetweenItsWrites() throws Exception {
        // Prevents every record step waiting behind one caller's long work, such as a store save.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(environment, false);
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            final var working =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                session.write(new Snapshot(1, Map.of()));
                                                entered.countDown();
                                                await(release);
                                                return true;
                                            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                final long generation =
                        executor.submit(
                                        () -> {
                                            final WorkRecord.Mark mark =
                                                    record.mark("save-1", with(run("ST1", true)));
                                            record.outcome(mark, with(run("ST1", false)));
                                            return record.latest().generation();
                                        })
                                .get(2, TimeUnit.SECONDS);
                assertThat(generation)
                        .as("a mark and its outcome are written while the writer works")
                        .isEqualTo(3);
            } finally {
                release.countDown();
            }
            assertThat(
                            catchThrowableOfType(
                                    java.util.concurrent.ExecutionException.class,
                                    () -> working.get(5, TimeUnit.SECONDS)))
                    .as("the writer ends; it wrote before the steps and not after")
                    .isNull();
        }
    }

    @Test
    void aStepChangesTheRecordAsItNowStandsAndMovesItsGenerationOn() {
        // Prevents an outcome overwriting a write made between its mark and itself, a judgment
        // made from a generation that lags a pending run, and a step writing a generation that
        // does not move on.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofMillis(200))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark first = record.mark("save-1", with(run("ST1", true)));
            final WorkRecord.Mark second = record.mark("save-2", with(run("ST2", true)));
            final Snapshot after =
                    record.outcome(
                            first,
                            snapshot ->
                                    new Snapshot(
                                            0,
                                            withRun(snapshot, run("ST1", false)).runs(),
                                            snapshot.results()));
            assertThat(after.runs())
                    .as("the other save's mark, written after this one's, stands")
                    .containsKeys("ST1", "ST2");
            assertThat(after.runs().get("ST1").pending()).isNull();
            assertThat(after.generation())
                    .as("each step writes the next generation, whatever its change says")
                    .isEqualTo(3);
            record.abandon(second);
        }
        try (WorkRecord again = new WorkRecord(environment, false)) {
            assertThat(heldGeneration(again.open("project", "https://example.org/store.git", null)))
                    .as("the next generation is the one on the disk")
                    .isEqualTo(3);
        }
    }

    @Test
    void aWriterIsRefusedOnlyWhenAStepWroteItsStorySinceItEnteredOrWrote() throws Exception {
        // Prevents a writer overwriting a step made on its story while it worked, without
        // refusing a writer that writes the same or a lower generation, as a rollback does.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            record.locked(
                    session -> {
                        session.write(new Snapshot(5, Map.of()));
                        session.write(new Snapshot(5, Map.of()));
                        session.write(new Snapshot(4, Map.of()));
                        return null;
                    });
            assertThat(record.latest().generation())
                    .as("a writer's own same and lower generations are taken")
                    .isEqualTo(4);
            final var working =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                final Snapshot read = session.read();
                                                entered.countDown();
                                                await(release);
                                                session.write(withRun(read, run("ST1", false)));
                                                return null;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            record.mark("save-1", with(run("ST1", true)));
            release.countDown();
            final Throwable refused =
                    catchThrowableOfType(
                                    java.util.concurrent.ExecutionException.class,
                                    () -> working.get(5, TimeUnit.SECONDS))
                            .getCause();
            assertThat(refused).isInstanceOf(WorkRefusal.class);
            assertThat(((WorkRefusal) refused).name()).isEqualTo("RunChanged");
            assertThat(((WorkRefusal) refused).parameters())
                    .as("the refusal names the run the step changed")
                    .containsEntry("story", "ST1");
            assertThat(record.latest().runs()).as("the step's mark stands").containsOnlyKeys("ST1");
        }
    }

    @Test
    void aStepOnAnotherStoryIsNoConflictAndBothChangesStand() throws Exception {
        // Harm: a task's report refused as changed because another story's save was marked or
        // settled while the report was judged.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            final var working =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                final Snapshot read = session.read();
                                                entered.countDown();
                                                await(release);
                                                session.write(withRun(read, run("ST9", false)));
                                                return null;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));
            record.outcome(mark, with(run("ST1", false)));
            final long settled = record.latest().generation();
            release.countDown();
            working.get(5, TimeUnit.SECONDS);
            assertThat(record.latest().runs())
                    .as("the writer's run and the other story's settled run both stand")
                    .containsOnlyKeys("ST1", "ST9");
            assertThat(record.latest().runs().get("ST1").pending())
                    .as("the other story as its outcome left it")
                    .isNull();
            assertThat(record.latest().generation())
                    .as("the write comes after the steps")
                    .isGreaterThan(settled);
        }
    }

    @Test
    void twoWritersOfADeputysReportsAnswersAndActsLoseNothingOfEachOther() throws Exception {
        // Harm: a save marked while a report is judged wipes that report, so its stop is never
        // asked for again, or the deputy's act and the count of its answers are gone.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            record.locked(
                    session -> {
                        session.write(told(session.read(), 1));
                        return null;
                    });
            final var working =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                final Snapshot read = session.read();
                                                entered.countDown();
                                                await(release);
                                                session.write(told(read, 2));
                                                return null;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            record.mark("save-1", now -> told(now, 3));
            release.countDown();
            working.get(5, TimeUnit.SECONDS);

            final Snapshot both = record.latest();
            assertThat(both.reported()).containsOnlyKeys("offer-1", "offer-2", "offer-3");
            assertThat(both.deputy()).containsOnlyKeys("plan-a/AA1", "plan-a/AA2", "plan-a/AA3");
            assertThat(both.deputies().get("plan-a").acts())
                    .extracting(PlanDeputy.Act::issue)
                    .containsExactlyInAnyOrder("AA1", "AA2", "AA3");
        }
    }

    /** The record with one more report of plan-a's deputy, one more answer and the act of it. */
    private static Snapshot told(final Snapshot now, final int number) {
        final Instant at = Instant.parse("2026-01-01T00:00:00Z").plusSeconds(number);
        final String issue = "AA" + number;
        final Map<String, ReportedTask> reported = new java.util.LinkedHashMap<>(now.reported());
        reported.put(
                "offer-" + number,
                new ReportedTask(
                        "plan-a",
                        "task-" + number,
                        List.of(issue),
                        "deputy",
                        "00000000-0000-0000-0000-000000000005",
                        "00000000-0000-0000-0000-000000000004.0.0",
                        ReportedTask.Finding.STALLED,
                        64L,
                        60L,
                        null,
                        "echo marker",
                        at,
                        ReportedTask.Stage.STOPPING,
                        0));
        final Map<String, DeputyItem> deputy = new java.util.LinkedHashMap<>(now.deputy());
        deputy.put("plan-a/" + issue, new DeputyItem(number, Map.of("RETRY_START", 1), null));
        return DeputyRecord.noted(
                        now.withReported(reported).withDeputy(deputy),
                        "plan-a",
                        PlanDeputy.Act.report(at, issue, "STALLED", "STOPPED"))
                .withGeneration(now.generation() + 1);
    }

    /** The call's line of phases, and what it threw, for a call made on a thread of its own. */
    private record Timed(String line, @org.jspecify.annotations.Nullable Throwable thrown) {}

    private static Timed timed(final Runnable call, final Consumer<Thread> meanwhile)
            throws Exception {
        final java.util.concurrent.atomic.AtomicReference<Timed> result =
                new java.util.concurrent.atomic.AtomicReference<>();
        final Thread thread =
                new Thread(
                        () -> {
                            final var phases =
                                    org.fuin.porelo.planner.store.CallPhases.open(System::nanoTime);
                            Throwable thrown = null;
                            try {
                                call.run();
                            } catch (final Throwable failed) {
                                thrown = failed;
                            }
                            result.set(new Timed(phases.end(), thrown));
                        });
        thread.start();
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (thread.getState() != Thread.State.WAITING
                && thread.getState() != Thread.State.TIMED_WAITING) {
            assertThat(System.nanoTime()).as("the call waits").isLessThan(deadline);
            Thread.onSpinWait();
        }
        // The call waits now; only its length is told apart from no wait.
        Thread.sleep(40);
        meanwhile.accept(thread);
        thread.join(10_000);
        return result.get();
    }

    private static long lockMicros(final String line) {
        final var found = java.util.regex.Pattern.compile("lock 1 in (\\d+) us").matcher(line);
        assertThat(found.find()).as(line).isTrue();
        return Long.parseLong(found.group(1));
    }

    @Test
    void aFreeRecordIsNotCountedAsAWait() {
        // Harm: a sample of nothing in the measure of locks for each call makes the average wait
        // look shorter than it is, and the line names a wait nobody had.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10))) {
            final WorkRecord.Entry record = entry(records);
            final var phases = org.fuin.porelo.planner.store.CallPhases.open(System::nanoTime);

            record.locked(session -> null);
            record.awaitEnded("save-1");

            assertThat(phases.end()).as("the line").contains(", lock 0 in 0 us");
            assertThat(phases.times())
                    .as("the parts measured")
                    .doesNotContainKey(org.fuin.porelo.planner.store.CallPhases.Part.LOCK);
        }
    }

    @Test
    void aCallRefusedAtOnceIsNotCountedAsAWait() {
        // Harm: each call at a closed record adds a wait of nothing to the measure of locks.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10))) {
            final WorkRecord.Entry record = entry(records);
            records.forget("project");
            final var phases = org.fuin.porelo.planner.store.CallPhases.open(System::nanoTime);

            assertThatThrownBy(() -> record.locked(session -> null))
                    .as("a call at a closed record")
                    .isInstanceOf(WorkRefusal.class);

            assertThat(phases.end()).as("the line").contains(", lock 0 in 0 us");
        }
    }

    @Test
    void aWaitForASaveInFlightIsCountedAsALockNotAsOwnWork() throws Exception {
        // Harm: a call that waits for a run's save at GitHub has the whole wait logged as the
        // planner's own work, so a slow call looks like slow code.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));

            final Timed waited =
                    timed(() -> record.awaitEnded("save-1"), thread -> record.abandon(mark));

            assertThat(waited.thrown()).isNull();
            assertThat(lockMicros(waited.line())).as(waited.line()).isGreaterThan(20_000);
        }
    }

    @Test
    void aWaitThatIsInterruptedIsCountedAsALockToo() throws Exception {
        // Harm: a wait that ends by an interrupt, for a save or for the writer lock, is the only
        // one a person asks about, and it is logged as own work.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));

            final Timed save = timed(() -> record.awaitEnded("save-1"), Thread::interrupt);

            assertThat(save.thrown()).isInstanceOf(WorkRefusal.class);
            assertThat(lockMicros(save.line())).as(save.line()).isGreaterThan(20_000);
            record.abandon(mark);

            final var entered = new CountDownLatch(1);
            final var release = new CountDownLatch(1);
            try (var executor = Executors.newFixedThreadPool(1)) {
                final var holding =
                        executor.submit(
                                () ->
                                        record.locked(
                                                session -> {
                                                    entered.countDown();
                                                    await(release);
                                                    return null;
                                                }));
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                final Timed lock = timed(() -> record.locked(session -> null), Thread::interrupt);
                release.countDown();
                holding.get(5, TimeUnit.SECONDS);

                assertThat(lock.thrown()).isInstanceOf(WorkRefusal.class);
                assertThat(lockMicros(lock.line())).as(lock.line()).isGreaterThan(20_000);
            }
        }
    }

    @Test
    void aTryForTheWriterLockNeverWaitsForAnotherCallAndRunsTheActionWhenItIsFree()
            throws Exception {
        // Harm: a read that only tries the lock waits for a save at GitHub all the same, so the
        // place watch of a project stands still for as long as the save takes.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10));
                var executor = Executors.newFixedThreadPool(1)) {
            final WorkRecord.Entry record = entry(records);
            final var holding =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                entered.countDown();
                                                await(release);
                                                return null;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final AtomicInteger ran = new AtomicInteger();

            final long began = System.nanoTime();
            final boolean taken =
                    record.tryLocked(
                            session -> {
                                ran.incrementAndGet();
                                return Boolean.TRUE;
                            });

            assertThat(taken).as("declined while another call holds the lock").isFalse();
            assertThat(ran).as("the action did not run").hasValue(0);
            assertThat(System.nanoTime() - began)
                    .as("without waiting for the holder")
                    .isLessThan(TimeUnit.SECONDS.toNanos(2));
            release.countDown();
            holding.get(5, TimeUnit.SECONDS);

            assertThat(
                            record.tryLocked(
                                    session -> {
                                        ran.incrementAndGet();
                                        return Boolean.TRUE;
                                    }))
                    .as("taken once it is free")
                    .isTrue();
            assertThat(ran).hasValue(1);
        }
    }

    @Test
    void aTryForTheWriterLockRunsWithinASaveAndIsRefusedOnceTheRecordIsClosed() {
        // Harm: a step of a save that tries the lock its own call holds is left out, or a record
        // that is closed takes the try for another call's lock and the caller comes back forever.
        final WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofSeconds(10));
        final WorkRecord.Entry record = entry(records);
        final AtomicInteger ran = new AtomicInteger();

        record.locked(
                session -> {
                    assertThat(
                                    record.tryLocked(
                                            inner -> {
                                                ran.incrementAndGet();
                                                return Boolean.TRUE;
                                            }))
                            .isTrue();
                    return null;
                });
        assertThat(ran).hasValue(1);

        records.close();
        assertThatThrownBy(() -> record.tryLocked(session -> ran.incrementAndGet()))
                .isInstanceOf(WorkRefusal.class);
        assertThat(ran).hasValue(1);
    }

    private static final String OFFER = "4f2c1d7e-8a3b-4c5d-9e6f-0a1b2c3d4e5f";

    private static final Instant ASSISTANT_STARTED = Instant.parse("2026-11-25T08:00:00Z");

    private static final org.fuin.porelo.planner.core.work.BoardStart ASSISTANT =
            new org.fuin.porelo.planner.core.work.BoardStart(ASSISTANT_STARTED, "ST7");

    private static Snapshot withAssistant(final Snapshot snapshot) {
        return snapshot.withBoardAssistants(snapshot.generation() + 1, Map.of(OFFER, ASSISTANT));
    }

    private static java.util.function.UnaryOperator<Snapshot> runOnly(final Run run) {
        return snapshot -> {
            final Map<String, Run> runs = new java.util.HashMap<>(snapshot.runs());
            runs.put(run.story(), run);
            return snapshot.withRuns(snapshot.generation(), runs);
        };
    }

    @Test
    void aRunSavedAfterAnAssistantWasNotedKeepsIt() throws Exception {
        // Harm: a save of a run drops the person's assistant, whose calls are then refused.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200))) {
            final WorkRecord.Entry record = entry(records);
            record.locked(
                    session -> {
                        session.write(withAssistant(session.read()));
                        return null;
                    });

            final WorkRecord.Mark mark = record.mark("save-1", runOnly(run("ST1", true)));
            record.outcome(mark, runOnly(run("ST1", false)));

            assertThat(record.latest().boardAssistants()).as("the assistant").containsKey(OFFER);
            assertThat(record.latest().runs()).as("and the run").containsKey("ST1");
        }
    }

    @Test
    void anAssistantsNoteStandsBesideARunSavedWhileItWasMade() throws Exception {
        // Harm: an assistant's note is lost to a run's save made meanwhile, or the run's save is
        // lost to the note.
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            final var noting =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                final Snapshot read = session.read();
                                                entered.countDown();
                                                await(release);
                                                session.write(withAssistant(read));
                                                return null;
                                            }));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            final WorkRecord.Mark mark = record.mark("save-1", runOnly(run("ST1", true)));
            record.outcome(mark, runOnly(run("ST1", false)));
            release.countDown();
            noting.get(5, TimeUnit.SECONDS);

            assertThat(record.latest().runs()).as("the run saved meanwhile").containsKey("ST1");
            assertThat(record.latest().boardAssistants())
                    .as("the assistant noted")
                    .containsKey(OFFER);
        }
    }

    @Test
    void aMarkShowsInTheRecordAsItStandsAndNotInWhatAReaderIsAnswered() {
        // Harm: a call that must not pass a save in flight asks the record a reader is answered,
        // which never shows one, and passes it.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofSeconds(10))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));

            assertThat(record.latest().runs()).as("a reader's answer").doesNotContainKey("ST1");
            assertThat(record.standing().runs().get("ST1").pending())
                    .as("the mark of the save in flight")
                    .isNotNull();

            record.outcome(mark, with(run("ST1", false)));
            assertThat(record.standing().runs().get("ST1").pending()).as("ended").isNull();
        }
    }

    @Test
    void aCloseWaitsForOpenMarksAndRefusesNewOnes() throws Exception {
        // Prevents a save between its steps being cut off by the close, its outcome lost.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofSeconds(10));
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));
            final var forgetting = executor.submit(() -> records.forget("project"));
            assertThat(
                            catchThrowableOfType(
                                    TimeoutException.class,
                                    () -> forgetting.get(300, TimeUnit.MILLISECONDS)))
                    .as("the close waits for the open mark")
                    .isNotNull();
            assertThat(
                            catchThrowableOfType(
                                    WorkRefusal.class,
                                    () -> record.mark("save-2", with(run("ST2", true)))))
                    .as("no new mark while closing")
                    .isNotNull();
            record.outcome(mark, with(run("ST1", false)));
            forgetting.get(5, TimeUnit.SECONDS);
        }
        try (WorkRecord again = new WorkRecord(environment, false)) {
            final Map<String, Run> runs =
                    again.open("project", "https://example.org/store.git", null)
                            .locked(session -> session.read().runs());
            assertThat(runs.get("ST1").pending())
                    .as("the outcome recorded before the guard was let go")
                    .isNull();
        }
    }

    @Test
    void anEndedMarkEndsNothingMoreAndAFailedOutcomeLeavesItStanding() throws Exception {
        // Prevents an outcome written twice, a close counting a mark ended twice, and an outcome
        // lost on the disk but taken as ended.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final AtomicInteger moves = new AtomicInteger();
        final DurableFile.Replace failsThird =
                (written, target) -> {
                    if (moves.incrementAndGet() == 3) {
                        throw new java.io.IOException("the disk is full");
                    }
                    Files.move(
                            written,
                            target,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                };
        try (WorkRecord records =
                new WorkRecord(
                        environment,
                        false,
                        PrivateFiles.ofSystem(),
                        failsThird,
                        Duration.ofMillis(200))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Mark abandoned = record.mark("save-1", with(run("ST1", true)));
            record.abandon(abandoned);
            record.abandon(abandoned);
            assertThat(record.outcome(abandoned, with(run("ST1", false))).generation())
                    .as("an ended mark writes no outcome")
                    .isEqualTo(1);
            final WorkRecord.Mark failing = record.mark("save-2", with(run("ST2", true)));
            assertThat(
                            catchThrowableOfType(
                                    WorkRefusal.class,
                                    () -> record.outcome(failing, with(run("ST2", false)))))
                    .as("the outcome's write fails")
                    .isNotNull();
            assertThat(heldGeneration(record))
                    .as("memory stays at the generation on the disk")
                    .isEqualTo(2);
            assertThat(catchThrowableOfType(WorkRefusal.class, () -> records.forget("project")))
                    .as("the failed outcome's mark still stands, so the close waits for it")
                    .isNotNull();
        }
    }

    @Test
    void aCloseWaitsForTheWriterAndTheMarksWithinOneBound() throws Exception {
        // Prevents a close waiting its bound once for the writer and again for each mark.
        final Duration bound = Duration.ofSeconds(2);
        final var entered = new CountDownLatch(1);
        final var release = new CountDownLatch(1);
        try (WorkRecord records = new WorkRecord(Map.of(), true, bound);
                var executor = Executors.newFixedThreadPool(2)) {
            final WorkRecord.Entry record = entry(records);
            record.mark("save-1", with(run("ST1", true)));
            final var working =
                    executor.submit(
                            () ->
                                    record.locked(
                                            session -> {
                                                entered.countDown();
                                                await(release);
                                                return null;
                                            }));
            try {
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
                final long started = System.nanoTime();
                final ThreadPoints<Void> closing =
                        ThreadPoints.run(() -> records.forget("project"));
                closing.reaches("drain");
                // The writer holds at least three quarters of the bound; a load that delays this
                // thread only makes it hold longer, which a restarted deadline shows the more.
                final long held = started + bound.toNanos() * 3 / 4 - System.nanoTime();
                if (held > 0) {
                    TimeUnit.NANOSECONDS.sleep(held);
                }
                final long releasedAt = System.nanoTime() - started;
                release.countDown();
                assertThat(
                                catchThrowableOfType(
                                        java.util.concurrent.ExecutionException.class,
                                        () -> closing.task().get(10, TimeUnit.SECONDS)))
                        .as("the close is refused once its bound ran out")
                        .hasCauseInstanceOf(WorkRefusal.class);
                final long elapsed = System.nanoTime() - started;
                // One bound in all ends near the bound; a bound per wait ends no earlier than the
                // writer's release plus a whole bound. Half the release time lies between.
                assertThat(TimeUnit.NANOSECONDS.toMillis(elapsed))
                        .as("one bound in all, not one per wait")
                        .isLessThan(TimeUnit.NANOSECONDS.toMillis(bound.toNanos() + releasedAt / 2))
                        .isLessThan(2 * bound.toMillis());
            } finally {
                release.countDown();
            }
            working.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void aMarkNeedsItsOwnIdAndAnOutcomeItsOwnRecord() {
        // Prevents two saves sharing one mark, and a save ending another project's mark.
        try (WorkRecord records = new WorkRecord(Map.of(), true, Duration.ofMillis(200))) {
            final WorkRecord.Entry record = entry(records);
            final WorkRecord.Entry other =
                    (WorkRecord.Entry) records.open("other", "https://example.org/store.git", null);
            assertThatThrownBy(() -> record.mark(" ", with(run("ST1", true))))
                    .isInstanceOf(IllegalArgumentException.class);
            final WorkRecord.Mark mark = record.mark("save-1", with(run("ST1", true)));
            assertThatThrownBy(() -> record.mark("save-1", with(run("ST2", true))))
                    .as("a second mark with an id in flight")
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> other.outcome(mark, with(run("ST1", false))))
                    .as("another record's mark")
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(other.latest().generation()).isZero();
        }
    }

    @Test
    void aCrashBetweenMarkAndOutcomeLeavesAWholePendingRunThatTheNextOpenRepairs()
            throws Exception {
        // Prevents a record half-written by a crash, and a pending run lost and never repaired.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final FileAttribute<?> own =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        final Path crashed = Files.createDirectory(directory.resolve("crashed"), own);
        try (WorkRecord records = new WorkRecord(environment, false, Duration.ofMillis(200))) {
            entry(records).mark("save-1", with(run("ST1", true)));
            // What a crash leaves: the record on the disk, with no outcome after the mark.
            Files.createDirectories(crashed.resolve("porelo-planner/project"), own);
            Files.copy(
                    directory.resolve("porelo-planner/project/work.json"),
                    crashed.resolve("porelo-planner/project/work.json"));
        }
        final Map<String, String> after = Map.of("XDG_STATE_HOME", crashed.toString());
        try (WorkRecord records = new WorkRecord(after, false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final PendingSave pending =
                    record.locked(session -> session.read().runs().get("ST1").pending());
            assertThat(pending).as("the pending run is in the record whole").isNotNull();
            new WorkRun(
                            new org.fuin.porelo.planner.store.PlanningStore() {
                                @Override
                                public org.fuin.porelo.planner.store.Board board() {
                                    throw new UnsupportedOperationException();
                                }

                                @Override
                                public org.fuin.porelo.planner.store.Board refresh() {
                                    throw new UnsupportedOperationException();
                                }
                            },
                            ProjectRules.NONE,
                            record,
                            java.time.Clock.systemUTC(),
                            why -> {})
                    .repair();
            final Run repaired = record.locked(session -> session.read().runs().get("ST1"));
            assertThat(repaired.pending()).isNull();
            assertThat(repaired.halted()).as("the open halts the save cut off").isTrue();
        }
    }

    private static WorkRecord.Entry entry(final WorkRecord records) {
        return (WorkRecord.Entry) records.open("project", "https://example.org/store.git", null);
    }

    /** A run of the story, pending under a save's mark when asked. */
    private static Run run(final String story, final boolean pending) {
        return new Run(
                "00000000-0000-0000-0000-000000000001",
                story,
                "Building",
                "AGENT",
                "",
                "START",
                2,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(),
                Map.of(),
                false,
                false,
                pending
                        ? new PendingSave("00000000-0000-0000-0000-00000000000a", List.of("AA1"))
                        : null);
    }

    private static Snapshot withRun(final Snapshot snapshot, final Run run) {
        final Map<String, Run> runs = new java.util.HashMap<>(snapshot.runs());
        runs.put(run.story(), run);
        return new Snapshot(snapshot.generation(), runs, snapshot.results());
    }

    private static java.util.function.UnaryOperator<Snapshot> with(final Run run) {
        return snapshot -> withRun(snapshot, run);
    }

    private static void until(final java.util.function.BooleanSupplier reached) {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!reached.getAsBoolean()) {
            assertThat(System.nanoTime()).as("reached in time").isLessThan(deadline);
            Thread.onSpinWait();
        }
    }

    private static void await(final CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (final InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static long heldGeneration(final WorkRun.Record record) {
        return record.locked(session -> session.read().generation());
    }

    private static String reason(final WorkRefusal refused) {
        return String.valueOf(refused.parameters().get("reason"));
    }

    @Test
    void aRecordLargerThanAnAnswerMayBeIsReadWholeAfterARestart() throws Exception {
        // Harm: a record that grew past an answer's bound is refused or cut off at the next start,
        // and the project's work is lost to the person.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final Map<String, Run> runs = new java.util.HashMap<>();
        for (int at = 0; at < 18; at++) {
            runs.put("ST" + at, commented("ST" + at, "x".repeat(1024 * 1024)));
        }
        try (WorkRecord records = new WorkRecord(environment, false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                final Snapshot next = new Snapshot(1, runs);
                                session.preflight(next);
                                session.write(next);
                                return null;
                            });
        }
        assertThat(Files.size(directory.resolve("porelo-planner/project/work.json")))
                .as("the record is larger than an answer may be")
                .isGreaterThan(16L * 1024 * 1024);

        try (WorkRecord records = new WorkRecord(environment, false)) {
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .latest()
                                    .runs())
                    .isEqualTo(runs);
        }
    }

    /** A run of the story with the person's comment. */
    private static Run commented(final String story, final String comment) {
        return new Run(
                java.util
                        .UUID
                        .nameUUIDFromBytes(story.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                        .toString(),
                story,
                "Building",
                "AGENT",
                comment,
                "START",
                2,
                List.of(),
                List.of(),
                "2026-01-01T00:00:00Z",
                List.of(),
                Map.of(),
                false,
                false,
                null);
    }

    @Test
    void readersAndWritersAnswerFromMemoryAndReadNoFileAfterOpen() {
        // Prevents every board answer, preview and change event paying a disk read and a strict
        // parse of the whole record.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        try (WorkRecord earlier = new WorkRecord(environment, false)) {
            earlier.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                session.write(new Snapshot(3, Map.of()));
                                return null;
                            });
        }
        final CountedFiles counted = new CountedFiles(PrivateFiles.ofSystem());
        try (WorkRecord records = new WorkRecord(environment, false, counted)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            assertThat(counted.recordChecks.get())
                    .as("the record on the disk is read once, at open")
                    .isEqualTo(1);
            counted.recordChecks.set(0);
            for (int i = 0; i < 20; i++) {
                assertThat(record.latest().generation()).isEqualTo(3);
                assertThat(heldGeneration(record)).isEqualTo(3);
            }
            assertThat(counted.recordChecks.get())
                    .as("no reader and no writer's read reaches the file after open")
                    .isZero();
            for (long generation = 4; generation < 9; generation++) {
                final long next = generation;
                record.locked(
                        session -> {
                            session.write(new Snapshot(session.read().generation() + 1, Map.of()));
                            return null;
                        });
                assertThat(record.latest().generation()).isEqualTo(next);
            }
            assertThat(counted.recordChecks.get())
                    .as("each write checks the file it replaces once, and nothing reads it")
                    .isEqualTo(5);
        }
    }

    @Test
    void aWriteThatFailsLeavesMemoryAtTheGenerationOnTheDisk() {
        // Prevents a held generation running ahead of the disk, so a failed save is answered as
        // made and lost at the next start.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final AtomicInteger moves = new AtomicInteger();
        final DurableFile.Replace failsSecond =
                (written, target) -> {
                    if (moves.incrementAndGet() == 2) {
                        throw new java.io.IOException("the disk is full");
                    }
                    Files.move(
                            written,
                            target,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                };
        try (WorkRecord records =
                new WorkRecord(environment, false, PrivateFiles.ofSystem(), failsSecond)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            record.locked(
                    session -> {
                        session.write(new Snapshot(5, Map.of()));
                        return null;
                    });
            final WorkRefusal refused =
                    catchThrowableOfType(
                            WorkRefusal.class,
                            () ->
                                    record.locked(
                                            session -> {
                                                session.write(new Snapshot(6, Map.of()));
                                                return null;
                                            }));
            assertThat(refused).as("the failed write is refused").isNotNull();
            assertThat(heldGeneration(record))
                    .as("a writer reads the generation on the disk, not the one that failed")
                    .isEqualTo(5);
            assertThat(record.latest().generation())
                    .as("a reader is answered the generation on the disk")
                    .isEqualTo(5);
        }
    }

    @Test
    void aHeldRecordIsNotCheckedAgainOnEveryOperation() {
        // Harm: every call of a record walks its directories up to the root again.
        final Map<String, String> environment = Map.of("XDG_STATE_HOME", directory.toString());
        final CountedFiles counted = new CountedFiles(PrivateFiles.ofSystem());
        try (WorkRecord records = new WorkRecord(environment, false, counted)) {
            final WorkRun.Record store =
                    records.open("project", "https://example.org/store.git", null);
            for (int i = 0; i < 3; i++) {
                store.locked(session -> session.read());
            }
            for (int i = 0; i < 3; i++) {
                store.latest();
            }

            assertThat(counted.directories.get())
                    .as(
                            "the directories are checked when the lock is taken, not again while it is held"
                                    + " nor by a reader")
                    .isEqualTo(1);
        }
    }

    /** Sets a forged offer's result and given files, each holding a line of text. */
    private static void given(
            final ObjectNode arguments, final @Nullable String result, final String... names) {
        arguments.put("result", result);
        final var given = arguments.putArray("given");
        for (final String name : names) {
            given.addObject().put("name", name).put("text", "x");
        }
    }

    /** Counts the directory checks and the record file checks each read and write makes. */
    private static final class CountedFiles implements PrivateFiles {
        private final PrivateFiles real;
        private final AtomicInteger directories = new AtomicInteger();
        private final AtomicInteger recordChecks = new AtomicInteger();

        private CountedFiles(final PrivateFiles real) {
            this.real = real;
        }

        @Override
        public Path base(final Kind kind, final Map<String, String> variables) {
            return real.base(kind, variables);
        }

        @Override
        public List<String> steps(final Kind kind) {
            return real.steps(kind);
        }

        @Override
        public Path directories(
                final Path base, final boolean create, final Kind kind, final List<String> steps) {
            directories.incrementAndGet();
            return real.directories(base, create, kind, steps);
        }

        @Override
        public FileAttribute<?>[] ownerOnlyFile() {
            return real.ownerOnlyFile();
        }

        @Override
        public void requireOwnFile(final Path file, final boolean alone) {
            if (file.getFileName().toString().equals("work.json")) {
                recordChecks.incrementAndGet();
            }
            real.requireOwnFile(file, alone);
        }

        @Override
        public byte[] readItemFile(final Path file, final int most) throws java.io.IOException {
            return real.readItemFile(file, most);
        }
    }

    @Test
    void aSecondWriteInOneLockedActionKeepsAMarkLaidInByAnotherSave() throws Exception {
        // A mark laid in while the writer holds the lock stays, however often the writer writes.
        final Run base = writeTaskRecord("workstation");
        final Run mine = probeRun(base, "00000000-0000-0000-0000-000000000008", "ST8");
        final Run theirs = probeRun(base, "00000000-0000-0000-0000-000000000009", "ST9");
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            final WorkRun.Record record =
                    records.open("project", "https://example.org/store.git", null);
            final java.util.concurrent.atomic.AtomicReference<WorkRun.Mark> theirMark =
                    new java.util.concurrent.atomic.AtomicReference<>();
            final CountDownLatch read = new CountDownLatch(1);
            final CountDownLatch marked = new CountDownLatch(1);
            final CompletableFuture<Void> other =
                    CompletableFuture.runAsync(
                            () -> {
                                try {
                                    if (!read.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                        throw new IllegalStateException(
                                                "read was not counted down within 30 s");
                                    }
                                } catch (final InterruptedException e) {
                                    throw new IllegalStateException(e);
                                }
                                theirMark.set(
                                        record.mark(
                                                "save-9",
                                                now -> {
                                                    final Map<String, Run> runs =
                                                            new java.util.LinkedHashMap<>(
                                                                    now.runs());
                                                    runs.put("ST9", theirs);
                                                    return new Snapshot(
                                                            now.generation() + 1,
                                                            runs,
                                                            now.results());
                                                }));
                                marked.countDown();
                            });
            record.locked(
                    session -> {
                        final Snapshot first = session.read();
                        read.countDown();
                        try {
                            if (!marked.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                                throw new IllegalStateException(
                                        "marked was not counted down within 30 s");
                            }
                        } catch (final InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                        final Map<String, Run> runs = new java.util.LinkedHashMap<>(first.runs());
                        runs.put("ST8", mine);
                        final Snapshot x =
                                new Snapshot(first.generation() + 1, runs, first.results());
                        session.write(x);
                        session.write(new Snapshot(x.generation() + 1, x.runs(), x.results()));
                        return true;
                    });
            other.get(10, TimeUnit.SECONDS);
            final Snapshot stored = record.locked(WorkRun.Session::read);
            // The other save ends, so closing does not wait for it.
            record.abandon(theirMark.get());
            assertThat(stored.runs()).as("the runs as stored").containsKeys("ST8", "ST9");
        }
    }

    private static Run probeRun(final Run run, final String id, final String story) {
        return new Run(
                id,
                story,
                run.to(),
                run.mode(),
                run.comment(),
                run.coordinator(),
                run.readingRounds(),
                run.issueReadingRounds(),
                run.repositories(),
                run.since(),
                List.of(),
                Map.of(),
                false,
                false,
                null);
    }

    @Test
    void anAssistantIsKeptOverARestartBesideTheDeputyOfItsPlan() throws Exception {
        // Harm: a planner started anew starts a second assistant beside the one that runs, or a
        // record made wrong by hand is taken for a sound one.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final java.time.Instant at = java.time.Instant.parse("2026-01-01T00:00:00Z");
        final Role role =
                new Role(
                        "assistant",
                        Role.End.HANDS_BACK_RESULT,
                        Role.Workspace.NONE,
                        false,
                        true,
                        List.of(Role.Right.PLAN));
        final PlanDeputy deputy =
                PlanDeputy.NONE
                        .switched(true, java.time.Instant.EPOCH)
                        .ordered(new PlanDeputy.Current("key-1", DEPUTY, at));
        final PlanDeputy assistant =
                PlanDeputy.NONE
                        .switched(true, java.time.Instant.EPOCH)
                        .ordered(new PlanDeputy.Current("assistant.plan-a.1", role, at))
                        .running("box-2", at)
                        .called(at.plusSeconds(60));
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            write(records, deputy);
            final var open = records.open("project", "https://example.org/store.git", null);
            open.locked(
                    session -> {
                        final Snapshot now = session.read();
                        session.write(
                                now.withAssistants(Map.of("plan-a", assistant))
                                        .withGeneration(now.generation() + 1));
                        return null;
                    });
            records.forget("project");
            final Snapshot read =
                    records.open("project", "https://example.org/store.git", null).latest();
            assertThat(read.assistants())
                    .as("the assistants")
                    .isEqualTo(Map.of("plan-a", assistant));
            assertThat(read.deputies()).as("the deputies").isEqualTo(Map.of("plan-a", deputy));

            final var document = (ObjectNode) json.readTree(Files.readString(file));
            ((ObjectNode) document.path("assistants")).set("../plan", json.valueToTree(assistant));
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> deputies(records))
                    .as("an assistant of no plan's id")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    @Test
    void aStorysSplitIsKeptOverARestartAndOneMadeWrongByHandIsRefused() throws Exception {
        // Harm: a planner started anew forgets which issues of a split it still has to make, or
        // makes some under an id nobody drew.
        writePlaceRecord();
        final Path file = directory.resolve("porelo-planner/project/work.json");
        final JsonMapper json = JsonMapper.builder().build();
        final String id = "11111111-1111-4111-8111-111111111111";
        final org.fuin.porelo.planner.core.work.StorySplit split =
                new org.fuin.porelo.planner.core.work.StorySplit(
                        id,
                        "plan-a",
                        "ST1",
                        "assistant",
                        "assistant.plan-a.1",
                        "Too big.",
                        3,
                        "0".repeat(64),
                        List.of(
                                part("22222222-2222-4222-8222-222222222222").made("app#1"),
                                part("33333333-3333-4333-8333-333333333333").refused("{}"),
                                part("44444444-4444-4444-8444-444444444444")),
                        null,
                        false);
        try (WorkRecord records =
                new WorkRecord(Map.of("XDG_STATE_HOME", directory.toString()), false)) {
            records.open("project", "https://example.org/store.git", null)
                    .locked(
                            session -> {
                                final Snapshot now = session.read();
                                session.write(
                                        now.withSplits(now.generation() + 1, Map.of(id, split)));
                                return null;
                            });
            records.forget("project");
            assertThat(
                            records.open("project", "https://example.org/store.git", null)
                                    .latest()
                                    .splits())
                    .as("the splits")
                    .isEqualTo(Map.of(id, split));

            final var document = (ObjectNode) json.readTree(Files.readString(file));
            ((ObjectNode) document.path("splits").path(id).path("parts").get(2))
                    .put("group", "any");
            Files.writeString(file, json.writeValueAsString(document));
            records.forget("project");
            assertThatThrownBy(() -> deputies(records))
                    .as("a save under an id nobody drew")
                    .isInstanceOf(WorkRefusal.class);
        }
    }

    private static org.fuin.porelo.planner.core.work.StorySplit.Part part(final String group) {
        return new org.fuin.porelo.planner.core.work.StorySplit.Part(
                group, "One", "It is so.", "example-app", 30, null, null, false);
    }
}
