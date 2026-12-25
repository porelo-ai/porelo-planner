package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.local.UnforcedDirectories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;

/** What a caller that lost the answer to a save reads of it, by its key and by its id. */
class SaveLookupTest {

    @TempDir Path state;

    private final UnforcedDirectories disk = new UnforcedDirectories();

    /** Runs before each read of the project's files. */
    private Runnable read = () -> {};

    private Path file;

    private String issue;

    private ManySavesRig local() {
        final ManySavesRig rig = ManySavesRig.local(state, disk, () -> read.run());
        issue = rig.tracker.childrenOf(StandInBoard.story(11)).getFirst();
        file = state.resolve("items").resolve(issue.replace('#', '-') + ".md");
        return rig;
    }

    /** Changes the issue's title as another planner does, at the given read that finds the text. */
    private Runnable changedAt(final String holds, final int at) {
        final int[] seen = {0};
        return () -> {
            try {
                final String text = Files.readString(file);
                if (text.contains(holds) && ++seen[0] == at) {
                    Files.writeString(
                            file, text.replace("\"title\" : \"Issue\"", "\"title\" : \"Changed\""));
                }
            } catch (final IOException e) {
                throw new UncheckedIOException(e);
            }
        };
    }

    @Test
    void aMoveStoppedAfterAStageIsToldAsStandingInPart() throws Exception {
        // Harm: an agent that lost the answer takes the issue as moved to its last state, though
        // it stands in the stage before, or as not written at all.
        try (ManySavesRig rig = local()) {
            read = changedAt("\"Status\" : \"Idea\"", 2);

            final JsonNode answer = json(move(rig, "k-1", staged()));

            assertThat(rig.readAnew().issue(issue).orElseThrow().state())
                    .as("the stage it stands in")
                    .isEqualTo("Idea");
            for (final String name : List.of("k-1", answer.path("save").asString(""))) {
                final JsonNode told = told(rig, name);
                assertThat(told.path("state").asString(""))
                        .as("told of %s", name)
                        .isEqualTo("HELD");
                assertThat(told.has("ending")).as("an ending told of %s", name).isFalse();
                assertThat(told.path("reason").asString("")).as("why").contains("Only part");
                assertThat(told.path("items").toString()).as("what stands").contains(issue);
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBatchRefusedWholeIsToldAsRefused(final boolean local) throws Exception {
        // Harm: an agent that lost the answer takes a move as done that wrote nothing.
        try (ManySavesRig rig = local ? local() : new ManySavesRig(state)) {
            issue = rig.tracker.childrenOf(StandInBoard.story(11)).getFirst();
            json(move(rig, "k-0", "{\"issue\":\"" + issue + "\",\"to\":\"Idea\"}"));
            for (int look = 0;
                    look < 500 && !told(rig, "k-0").path("state").asString("").equals("SAVED");
                    look++) {
                Thread.sleep(10);
            }

            final JsonNode answer = json(move(rig, "k-1", staged()));

            assertThat(answer.path("items").path(0).path("state").asString(""))
                    .as("the answer")
                    .isEqualTo("REFUSED");
            final JsonNode told = told(rig, "k-1");
            assertThat(told.path("state").asString("")).as("%s", told).isEqualTo("HELD");
            assertThat(told.path("ending").asString("")).isEqualTo("REFUSED");
            assertThat(told.path("reason").asString(""))
                    .as("why")
                    .isEqualTo("The change to " + issue + " is not allowed.");
            assertThat(told.path("items").toString()).as("its items").contains(issue);
        }
    }

    @Test
    void aBatchThatHadNothingToChangeStaysSaved() throws Exception {
        // Harm: an agent is told that a move failed which stood already.
        try (ManySavesRig rig = local()) {
            final String to = "{\"issue\":\"" + issue + "\",\"to\":\"Idea\"}";
            json(move(rig, "k-0", to));
            json(move(rig, "k-1", to));

            assertThat(told(rig, "k-1").path("state").asString("")).isEqualTo("SAVED");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3})
    void aMoveJudgedAgainIsToldAsItsLastTryEnded(final int at) throws Exception {
        // Harm: an agent is told that a move was refused which stands, and makes it again.
        try (ManySavesRig rig = local()) {
            read = changedAt("", at);

            json(move(rig, "k-1", "{\"issue\":\"" + issue + "\",\"to\":\"Analyzed\"}"));

            assertThat(rig.readAnew().issue(issue).orElseThrow().state()).isEqualTo("Analyzed");
            assertThat(told(rig, "k-1").path("state").asString("")).isEqualTo("SAVED");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"move", "stages", "change", "worker", "priority", "fields"})
    void aSaveSentAgainIsUnchangedOnlyOnceItIsOnTheDisk(final String kind) throws Exception {
        // Harm: a save sent again is told as standing while a power cut may still undo it.
        try (ManySavesRig rig = local()) {
            disk.fails = true;
            assertThat(sent(rig, kind).getContentAsString())
                    .as("the first try")
                    .contains("PartlySaved");

            assertThat(sent(rig, kind).getContentAsString())
                    .as("the same save while the disk still fails")
                    .contains("PartlySaved");
            disk.fails = false;
            disk.forced = 0;
            final MockHttpServletResponse again = sent(rig, kind);

            assertThat(again.getStatus()).as("the same save once the disk works").isLessThan(300);
            assertThat(again.getContentAsString()).doesNotContain("PartlySaved");
            assertThat(disk.forced).as("the directory forced for it").isEqualTo(1);
            sent(rig, kind);
            assertThat(disk.forced).as("the directory forced for one more").isEqualTo(1);
        }
    }

    @Test
    void aStateToChangeIsWrittenThoughTheDirectoryWasNotForced() throws Exception {
        // Harm: a move is told as saved that was never written.
        try (ManySavesRig rig = local()) {
            disk.fails = true;

            change(rig, null, "\"state\":\"Analyzed\"");

            assertThat(rig.readAnew().issue(issue).orElseThrow().state()).isEqualTo("Analyzed");
        }
    }

    @Test
    void anItemOfABatchIsUnchangedOnlyOnceItIsOnTheDisk() throws Exception {
        // Harm: one move of a batch is told as standing, though a power cut may still undo it,
        // since another move of the batch had something to write and failed.
        try (ManySavesRig rig = local()) {
            final String other = rig.tracker.childrenOf(StandInBoard.story(12)).getFirst();
            final String first = "{\"issue\":\"" + issue + "\",\"to\":\"Idea\"}";
            disk.fails = true;
            move(rig, null, first);

            final String answer =
                    move(rig, null, first + ",{\"issue\":\"" + other + "\",\"to\":\"Idea\"}")
                            .getContentAsString();

            assertThat(answer).contains("PartlySaved").doesNotContain("UNCHANGED");
        }
    }

    @Test
    void aBoardChangeStoppedAfterAStageIsToldAsStandingInPart() throws Exception {
        // Harm: an agent that lost the answer takes the issue as moved to its last state.
        try (ManySavesRig rig = local()) {
            read = changedAt("\"Status\" : \"Idea\"", 2);

            final String answer =
                    change(rig, "k-1", "\"state\":\"Analyzed\",\"through\":[\"Idea\"]")
                            .getContentAsString();

            assertThat(answer).as("the answer").contains("PartlySaved");
            assertThat(rig.readAnew().issue(issue).orElseThrow().state()).isEqualTo("Idea");
            standsInPart(told(rig, "k-1"));
        }
    }

    @Test
    void aBoardChangeOfWhichNothingIsLeftToWriteIsNotToldAsRefused() throws Exception {
        // Harm: an agent is told that nothing was written of a change that stands.
        try (ManySavesRig rig = local()) {
            disk.fails = true;
            change(rig, null, "\"estimateMinutes\":77");

            change(rig, "k-1", "\"estimateMinutes\":77");

            standsInPart(told(rig, "k-1"));
        }
    }

    private void standsInPart(final JsonNode told) {
        assertThat(told.path("state").asString("")).as("%s", told).isEqualTo("HELD");
        assertThat(told.has("ending")).as("an ending in %s", told).isFalse();
        assertThat(told.path("items").toString()).as("what stands").contains(issue);
    }

    @Test
    void aNewIssueThatMayNotLastIsToldInOneSentenceThatNamesNothingAsFailed() throws Exception {
        // Harm: the person reads that the issue was not saved and makes it twice.
        try (ManySavesRig rig = local()) {
            disk.fails = true;

            final JsonNode refusal =
                    json(
                            rig.answered(
                                    "POST",
                                    "/issues",
                                    List.of(),
                                    "{\"repository\":\"example-app\",\"title\":\"New\","
                                            + "\"mustBeTrue\":\"It works.\",\"size\":\"S\","
                                            + "\"seen\":{}}"));

            final String made = refusal.path("parameters").path("issues").asString("");
            assertThat(rig.readAnew().issue(made)).as("the issue %s", made).isPresent();
            assertThat(refusal.path("detail").asString(""))
                    .isEqualTo(
                            made
                                    + " is saved, but could be lost if the power fails now, since"
                                    + " the disk did not confirm it. Do not make it again.");
            assertThat(refusal.path("parameters").has("failed"))
                    .as("a repository named as failed")
                    .isFalse();
        }
    }

    private String staged() {
        return "{\"issue\":\"" + issue + "\",\"to\":\"Analyzed\",\"through\":[\"Idea\"]}";
    }

    /** Sends one save of a kind; stages end where the issue stands after the first try. */
    private MockHttpServletResponse sent(final ManySavesRig rig, final String kind)
            throws Exception {
        return switch (kind) {
            case "move" -> move(rig, null, "{\"issue\":\"" + issue + "\",\"to\":\"Idea\"}");
            case "stages" ->
                    move(
                            rig,
                            null,
                            "{\"issue\":\""
                                    + issue
                                    + "\",\"to\":\"Idea\"},{\"issue\":\""
                                    + rig.tracker.childrenOf(StandInBoard.story(12)).getFirst()
                                    + "\",\"to\":\"Nowhere\",\"through\":[\"Idea\"]}");
            case "worker" ->
                    rig.answered(
                            "PUT",
                            "/issues/{id}/worker",
                            List.of(issue),
                            "{\"worker\":\"MANUAL\"," + seen(rig, issue) + "}");
            case "priority" -> {
                final String story = StandInBoard.story(11);
                yield rig.answered(
                        "PUT",
                        "/stories/{id}/priority",
                        List.of(story),
                        "{\"priority\":\"Highest\"," + seen(rig, story) + "}");
            }
            case "fields" ->
                    rig.answered(
                            "PUT",
                            "/fields",
                            List.of(),
                            "{\"issues\":[{\"issue\":\"" + issue + "\",\"size\":\"L\"}]}");
            default -> change(rig, null, "\"estimateMinutes\":77");
        };
    }

    /** Sends one change of the issue as a board change. */
    private MockHttpServletResponse change(
            final ManySavesRig rig, final String key, final String parts) throws Exception {
        return rig.answered(
                "POST",
                "/changes",
                List.of(),
                "{"
                        + (key == null ? "" : "\"requestKey\":\"" + key + "\",")
                        + "\"updates\":[{\"issue\":\""
                        + issue
                        + "\","
                        + parts
                        + "}]}");
    }

    private static String seen(final ManySavesRig rig, final String item) {
        final Board board = rig.projects.store(StandInBoard.PROJECT).board();
        final String version =
                board.issue(item)
                        .map(one -> one.version().value())
                        .orElseGet(() -> board.story(item).orElseThrow().version().value());
        return "\"seen\":{\"" + item + "\":\"" + version + "\"}";
    }

    private static MockHttpServletResponse move(
            final ManySavesRig rig, final String key, final String moves) throws Exception {
        return rig.answered(
                "POST",
                "/states",
                List.of(),
                "{"
                        + (key == null ? "" : "\"requestKey\":\"" + key + "\",")
                        + "\"moves\":["
                        + moves
                        + "]}");
    }

    private static JsonNode told(final ManySavesRig rig, final String save) throws Exception {
        return json(rig.answered("GET", "/saves/{save}", List.of(save), ""));
    }

    private static JsonNode json(final MockHttpServletResponse answer) throws Exception {
        return MeasureRig.JSON.readTree(answer.getContentAsString());
    }
}
