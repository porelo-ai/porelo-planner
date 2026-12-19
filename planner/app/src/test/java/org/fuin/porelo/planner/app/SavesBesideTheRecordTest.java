package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * A correction, a repository's labels, a save sent again and the saves left by a stop have their
 * turn among the saves and take no work record's lock: what the lock kept apart is checked at the
 * write instead.
 */
class SavesBesideTheRecordTest {

    @TempDir Path state;

    private WritePathRig rig() {
        return new WritePathRig(state.resolve(String.valueOf(System.nanoTime())));
    }

    /** Runs an action once, as the next save is handed to the store: judged and not written. */
    private static void betweenCheckAndWrite(final WritePathRig rig, final Runnable action) {
        final AtomicBoolean first = new AtomicBoolean(true);
        rig.atSave =
                method -> {
                    if (first.compareAndSet(true, false)) {
                        action.run();
                    }
                };
    }

    @Test
    void aCorrectionIsRefusedWhenAnIssueItsPreviewReadChangedBeforeItsWrite() throws Exception {
        // Harm: a story set to a priority below that of an issue somebody raised meanwhile, which
        // the preview showed as a choice and nobody would be offered now.
        try (WritePathRig rig = rig()) {
            final String story = WritePathRig.story(100);
            final String body =
                    WritePaths.corrected(
                            rig, WritePaths.unprioritized(0).replace("\"High\"", "\"Medium\""));
            final AtomicBoolean written = new AtomicBoolean();
            betweenCheckAndWrite(
                    rig,
                    () -> {
                        rig.issuesOf(100).forEach(issue -> rig.tracker.prioritized(issue, "High"));
                        rig.tracker.gate(
                                request -> {
                                    if (request.write()) {
                                        written.set(true);
                                    }
                                });
                    });

            final MockHttpServletResponse answer =
                    rig.send("POST", "/corrections", List.of(), body, null);

            assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(409);
            assertThat(answer.getContentAsString())
                    .as("refused as changed, naming the story")
                    .contains("urn:porelo-planner:ItemChanged", story);
            assertThat(written).as("nothing written").isFalse();
        }
    }

    @Test
    void aLabelsCorrectionIsRefusedWhenALabelChangedBeforeItsWrite() throws Exception {
        // Harm: a label somebody set right or took away meanwhile is written over by calls the
        // person never saw as they stand now.
        try (WritePathRig rig = rig()) {
            final String repository = WritePathRig.REPOSITORIES.getFirst();
            final String body =
                    WritePaths.corrected(
                            rig,
                            "{\"repository\":\"" + repository + "\",\"warning\":\"TopicLabels\"}");
            final AtomicBoolean written = new AtomicBoolean();
            betweenCheckAndWrite(
                    rig,
                    () -> {
                        rig.tracker.labelsWithout(repository, "tests");
                        rig.tracker.gate(
                                request -> {
                                    if (request.write()) {
                                        written.set(true);
                                    }
                                });
                    });

            final MockHttpServletResponse answer =
                    rig.send("POST", "/corrections", List.of(), body, null);

            assertThat(answer.getStatus()).as(answer.getContentAsString()).isEqualTo(409);
            assertThat(answer.getContentAsString())
                    .as("refused as any changed preview")
                    .contains("urn:porelo-planner:PreviewChanged");
            assertThat(written).as("nothing written").isFalse();
        }
    }

    @Test
    void aLabelsCorrectionConfirmedTwiceIsMadeOnce() throws Exception {
        // Harm: a confirm sent twice makes the calls twice, now that no lock has the second one
        // read the labels after the first.
        try (WritePathRig rig = rig()) {
            final String body =
                    WritePaths.corrected(
                            rig,
                            "{\"repository\":\""
                                    + WritePathRig.REPOSITORIES.getFirst()
                                    + "\",\"warning\":\"TopicLabels\"}");
            rig.call("POST", "/corrections", List.of(), body);
            rig.tracker.take();

            final MockHttpServletResponse again =
                    rig.send("POST", "/corrections", List.of(), body, null);

            assertThat(again.getStatus()).as(again.getContentAsString()).isEqualTo(422);
            assertThat(again.getContentAsString()).contains("urn:porelo-planner:CorrectionRefused");
            assertThat(rig.tracker.take().stream().anyMatch(StandInTracker.Request::write))
                    .as("a call written by the second confirm")
                    .isFalse();
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "previewCorrection, a priority (four: 4 calls)",
                "previewCorrection, labels (four: 4 calls)",
                "saveCorrection, a priority (four: 4 calls)",
                "saveCorrection, labels (four: 4 calls)",
                "resendSave, of a call"
            })
    void aCallEndsWhileTheWorkRecordIsLocked(final String path) throws Exception {
        // Harm: a person's correction or resend hangs behind every save and reading of the
        // project's runs, and holds them up for as long as the tracker takes.
        try (WritePathRig rig = rig()) {
            final WritePathRig.Call call =
                    Objects.requireNonNull(
                                    WritePaths.ALL.stream()
                                            .filter(each -> each.name().equals(path))
                                            .findFirst()
                                            .orElseThrow()
                                            .drive())
                            .prepare(rig, 1);
            final CompletableFuture<Void> ended = new CompletableFuture<>();

            whileLocked(
                    rig,
                    () -> {
                        StandingSave.started(call, ended).start();
                        ended.get(20, TimeUnit.SECONDS);
                    });

            assertThat(ended).as("the call, ended while the record was locked").isCompleted();
        }
    }

    @Test
    void aQueuedSaveIsWrittenWhileTheWorkRecordIsLocked() throws Exception {
        // Harm: the project's worker stands still behind a run's work on the record, and every
        // save the windows queued with it.
        try (WritePathRig rig = rig()) {
            final String issue = WritePathRig.free(0);
            rig.holdWorker();
            final tools.jackson.databind.JsonNode queued;
            try {
                queued = rig.call("POST", "/states", List.of(), WritePaths.moves(List.of(issue)));
            } finally {
                rig.releaseWorker();
            }

            whileLocked(
                    rig,
                    () ->
                            assertThat(
                                            CompletableFuture.supplyAsync(
                                                            () -> {
                                                                try {
                                                                    return rig.ended(queued);
                                                                } catch (final Exception e) {
                                                                    throw new IllegalStateException(
                                                                            e);
                                                                }
                                                            })
                                                    .get(20, TimeUnit.SECONDS)
                                                    .path("state")
                                                    .asString())
                                    .isEqualTo("SAVED"));
        }
    }

    @Test
    void aStopTellsTheSavesThatWaitAtOnceAndLeavesTheQueuedOnesForTheNextStart() throws Exception {
        // Harm: a person's window hangs through the planner's stop, or a save queued before it is
        // lost, or written beside the next planner's.
        final Path folder = state.resolve("stop");
        try (WritePathRig rig = WritePathRig.sideBySide(folder)) {
            final String issue = WritePathRig.free(0);
            final StandingSave standing =
                    new StandingSave(rig, StandingSave.Hold.AT_ITS_CALL, SaveKind.size(rig, issue));
            final tools.jackson.databind.JsonNode queued =
                    rig.call("POST", "/states", List.of(), WritePaths.moves(List.of(issue)));
            final CompletableFuture<MockHttpServletResponse> waiting =
                    CompletableFuture.supplyAsync(
                            () -> {
                                try {
                                    return rig.send(
                                            "PUT",
                                            "/fields",
                                            List.of(),
                                            "{\"issues\":[{\"issue\":\""
                                                    + issue
                                                    + "\",\"size\":\"M\"}]}",
                                            null);
                                } catch (final Exception e) {
                                    throw new IllegalStateException(e);
                                }
                            });
            assertThat(waiting)
                    .as("the save behind the one under way")
                    .failsWithin(java.time.Duration.ofMillis(300));

            rig.projects.stopping();

            assertThat(waiting.get(5, TimeUnit.SECONDS).getStatus())
                    .as("the waiting call, told while the save under way still stands")
                    .isEqualTo(503);
            assertThat(standing.ended()).as("the save under way").isFalse();
            standing.close();
            rig.end();

            assertThat(
                            rig.tracker.take().stream()
                                    .anyMatch(request -> request.sends("MoveTo " + issue)))
                    .as("the queued save, sent by the planner that stops")
                    .isFalse();
            try (WritePathRig next = new WritePathRig(folder)) {
                assertThat(next.saveState(queued.path("save").asString()))
                        .as("the queued save, kept for the next start")
                        .isIn("QUEUED", "SAVING", "SAVED", "HELD");
            }
        }
    }

    @Test
    void aSaveThatComesWhileARunsSaveIsMarkedAndNotYetSentWaitsForIt() throws Exception {
        // Harm: a person's save of an issue a task just ended on is written between the run's mark
        // and its save, so the run's save is refused as changed and the run stops for nothing.
        try (WritePathRig rig = WritePathRig.sideBySide(state.resolve("marked"))) {
            final String offer = WritePaths.started(rig, "Building", 1);

            assertAnEditAfterTheMarkWaits(
                    rig,
                    () ->
                            rig.call(
                                    "POST",
                                    "/tasks/build/events",
                                    List.of(),
                                    WritePaths.event(offer, "ENDED", "Built")));
        }
    }

    @Test
    void aSaveThatComesWhileAStagesResultIsMarkedAndNotYetSentWaitsForIt() throws Exception {
        // Harm: a person's save of an issue is written between the mark of a stage's result on it
        // and the result's save, which is then judged anew each time and refused at last.
        try (WritePathRig rig = WritePathRig.sideBySide(state.resolve("result"))) {
            assertAnEditAfterTheMarkWaits(rig, WritePaths.stageResult(rig, "build", 1));
        }
    }

    /** Edits an issue of the first story once the save of a call on it is marked and not sent. */
    private static void assertAnEditAfterTheMarkWaits(
            final WritePathRig rig, final WritePathRig.Call save) throws Exception {
        final String body =
                "{\"issues\":[{\"issue\":\"" + rig.issuesOf(1).getFirst() + "\",\"size\":\"M\"}]}";
        final CompletableFuture<Void> edited = new CompletableFuture<>();
        final AtomicReference<String> seen = new AtomicReference<>();
        final AtomicBoolean first = new AtomicBoolean(true);
        rig.atSubmit =
                () -> {
                    if (!first.compareAndSet(true, false)) {
                        return;
                    }
                    final Thread edit =
                            StandingSave.started(
                                    () -> rig.call("PUT", "/fields", List.of(), body), edited);
                    edit.start();
                    try {
                        seen.set(StandingSave.seen(rig, edit, edited, null));
                    } catch (final Exception e) {
                        throw new IllegalStateException(e);
                    }
                };

        save.run();

        assertThat(seen.get()).as("the edit that came after the mark").isEqualTo(StandingSave.TURN);
        assertThat(rig.heldSaves()).as("the saves left to the person").isEmpty();
        edited.get(20, TimeUnit.SECONDS);
    }

    /** Runs a step while another thread holds the project's work record. */
    private static void whileLocked(final WritePathRig rig, final WritePathRig.Call step)
            throws Exception {
        final CountDownLatch locked = new CountDownLatch(1);
        final CountDownLatch free = new CountDownLatch(1);
        final CompletableFuture<Boolean> holder =
                CompletableFuture.supplyAsync(
                        () ->
                                rig.records
                                        .open(WritePathRig.PROJECT, StandInBoard.CLONE, null)
                                        .locked(
                                                session -> {
                                                    locked.countDown();
                                                    try {
                                                        return free.await(60, TimeUnit.SECONDS);
                                                    } catch (final InterruptedException e) {
                                                        throw new IllegalStateException(e);
                                                    }
                                                }));
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).as("the record locked").isTrue();
            step.run();
        } finally {
            free.countDown();
        }
        assertThat(holder.get(10, TimeUnit.SECONDS)).isTrue();
    }
}
