package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** A story's Status written after its issues, as the person's next calls and answers meet it. */
class StoryStatusHttpTest {

    private static final int STORY = 1;

    private static final String ID = WritePathRig.story(STORY);

    @TempDir Path state;

    private WritePathRig rig;

    @BeforeEach
    void open() throws Exception {
        rig = new WritePathRig(state);
        rig.board();
    }

    @AfterEach
    void close() throws Exception {
        rig.close();
    }

    /** Moves every issue of the story and answers the call, its save still queued. */
    private JsonNode move(final String to) throws Exception {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        for (final String issue : rig.issuesOf(STORY)) {
            body.withArray("moves").addObject().put("issue", issue).put("to", to);
        }
        final JsonNode preview = rig.call("POST", "/moves/preview", List.of(), body.toString());
        return rig.call(
                "POST", "/moves", List.of(), Previewed.moves(body.toString(), preview.toString()));
    }

    private String seen() throws Exception {
        final List<String> ids = new ArrayList<>(rig.issuesOf(STORY));
        ids.add(ID);
        return rig.seen(ids);
    }

    private MockHttpServletResponse prioritize(final String priority, final String seen)
            throws Exception {
        return rig.send(
                "PUT",
                "/stories/{id}/priority",
                List.of(ID),
                "{\"priority\":\"" + priority + "\",\"seen\":" + seen + "}",
                null);
    }

    private static void taken(final MockHttpServletResponse answer) throws Exception {
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isLessThan(300);
    }

    @Test
    void aSaveOfTheStoryRightAfterAMoveOfItsIssuesIsNotRefusedAsChanged() throws Exception {
        // Harm: the person's own move makes the planner refuse their next save of the story.
        final String before = seen();

        rig.ended(move("Analyzed"));
        assertThat(rig.tracker.held(ID).at("Analyzed")).as("the story's Status").isTrue();
        taken(prioritize("High", before));
    }

    @Test
    void aSaveOfTheStorySentWhileAMoveWaitsIsNotRefusedAsChanged() throws Exception {
        // Harm: as above, for a person quicker than the queue.
        rig.close();
        rig = WritePathRig.sideBySide(state.resolve("beside"));
        rig.board();
        final String before = seen();

        final CompletableFuture<Void> saved = new CompletableFuture<>();
        final JsonNode queued;
        // The worker writes nothing before the save of the story stands behind the move.
        rig.holdWorker();
        try {
            queued = move("Analyzed");
            final Thread thread =
                    StandingSave.started(() -> taken(prioritize("High", before)), saved);
            thread.start();
            StandingSave.seen(rig, thread, saved);
            assertThat(saved).as("the save of the story, behind the move").isNotDone();
            assertThat(rig.tracker.held(ID).at("Analyzed")).as("the move, waiting").isFalse();
        } finally {
            rig.releaseWorker();
        }
        saved.get(15, TimeUnit.SECONDS);
        rig.ended(queued);

        assertThat(rig.tracker.held(ID).at("Analyzed")).as("the story's Status").isTrue();
    }

    @Test
    void anAnalysisStartedRightAfterAMoveIsNotRefusedAsChanged() throws Exception {
        // Harm: the person moves a story's issues, starts its analysis and is told to look again.
        final String before = seen();
        rig.ended(move("Analyzed"));
        assertThat(rig.tracker.held(ID).at("Analyzed")).as("the story's Status").isTrue();

        taken(
                rig.send(
                        "POST",
                        "/analyses",
                        List.of(),
                        "{\"stories\":[\"" + ID + "\"],\"seen\":" + before + "}",
                        null));
    }

    @Test
    void aStorySomebodyElseChangedIsStillRefusedAfterAMove() throws Exception {
        // Harm: a change made on GitHub is written over by a save that never saw it.
        final String before = seen();
        rig.tracker.personEdits(ID, "title", ID);
        rig.forget();
        rig.board();
        rig.ended(move("Analyzed"));

        assertThat(prioritize("High", before).getStatus()).as("the save's answer").isEqualTo(409);
    }

    @Test
    void aStoryTheTrackerRefusesIsToldByTheSavesNoteAndWrittenByTheNextMove() throws Exception {
        // Harm: the story stands wrong on GitHub and nobody is told, or the move reads as refused.
        rig.tracker.refuseCommands(command -> command.startsWith("MoveTo " + ID + " "));

        final JsonNode refused = rig.ended(move("Analyzed"));

        assertThat(refused.path("state").asString()).as("the move's save").isEqualTo("SAVED");
        assertThat(refused.path("note").asString(""))
                .as("its note")
                .isEqualTo(HeldSavesService.STORY_LEFT);

        rig.tracker.refuseCommands(command -> false);
        final JsonNode next = rig.ended(move("Review"));
        assertThat(next.path("note").asString("")).as("the next save's note").isEmpty();
        assertThat(rig.tracker.held(ID).at("Review")).as("the story's Status").isTrue();
    }

    @Test
    void aNewIssueWhoseStoryIsRefusedStandsAndItsAnswerSaysSo() throws Exception {
        // Harm: the person makes the issue a second time, or never learns of the story.
        rig.ended(move("Analyzed"));
        final int issues = rig.issuesOf(STORY).size();
        rig.tracker.refuseCommands(command -> command.startsWith("MoveTo " + ID + " "));

        final MockHttpServletResponse answer =
                rig.send(
                        "POST",
                        "/issues",
                        List.of(),
                        "{\"repository\":\"example-app\",\"title\":\"Made\",\"mustBeTrue\":"
                                + "\"It works.\",\"size\":\"S\",\"story\":\""
                                + ID
                                + "\",\"seen\":"
                                + seen()
                                + "}",
                        null);

        assertThat(answer.getContentAsString())
                .as("the answer")
                .contains(HeldSavesService.STORY_LEFT);
        rig.forget();
        assertThat(rig.issuesOf(STORY)).as("the story's issues").hasSize(issues + 1);
    }
}
