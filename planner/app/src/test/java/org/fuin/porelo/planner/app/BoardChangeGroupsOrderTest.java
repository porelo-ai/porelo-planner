package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The two command groups of a board change's item that sets an issue's fields and hangs it into a
 * story, written through the tracker store and the command runner as production wires them: the
 * issue's own group first, then the story's.
 */
class BoardChangeGroupsOrderTest {

    @TempDir Path state;

    private WritePathRig rig;

    private final String issue = WritePathRig.free(1);

    private final String story = WritePathRig.story(9);

    @BeforeEach
    void open() {
        rig = new WritePathRig(state);
    }

    @AfterEach
    void close() throws Exception {
        rig.close();
    }

    /** Sizes the issue, sets its priority above the story's and hangs it into the story. */
    private JsonNode applied() throws Exception {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        body.withArray("updates")
                .addObject()
                .put("issue", issue)
                .put("size", "L")
                .put("priority", "Highest")
                .put("story", story);
        rig.tracker.take();
        return WritePathRig.JSON.readTree(
                rig.send("POST", "/changes", List.of(), body.toString(), null)
                        .getContentAsString());
    }

    /** The batches that reached the tracker, each as the words of its commands. */
    private List<String> writes() {
        return rig.tracker.take().stream()
                .filter(StandInTracker.Request::write)
                .flatMap(request -> request.batches().stream())
                .map(String::valueOf)
                .toList();
    }

    @Test
    void theIssuesFieldsReachTheTrackerBeforeTheStoryItJoinsAndTheStorysRaise() throws Exception {
        // Harm: the story's group written before the issue's own, so the story is joined and
        // raised for fields that are then refused.
        final JsonNode answer = applied();

        assertThat(answer.path("results").path(0).path("outcome").asString())
                .as("the item is saved: %s", answer)
                .isEqualTo("SAVED");
        final List<String> writes = writes();
        assertThat(writes)
                .as("the issue's own batch, then the story's: its issue list and its raise")
                .hasSize(2);
        assertThat(writes.get(0))
                .as("the issue's own group first")
                .contains("SetField " + issue + " Size=L")
                .doesNotContain("SetChildren", "SetParent");
        final String storys = writes.get(1);
        assertThat(storys)
                .as("then the story's issue list")
                .containsAnyOf("SetChildren " + story, "SetParent " + issue)
                .doesNotContain("Size=");
        assertThat(storys.indexOf("SetField " + story + " Priority="))
                .as("the story raised to the issue after its issue list: %s", storys)
                .isGreaterThan(
                        Math.max(
                                storys.indexOf("SetChildren " + story),
                                storys.indexOf("SetParent " + issue)));
        assertThat(rig.issuesOf(9)).as("the issue stands in the story").contains(issue);
    }

    @Test
    void anIssuesGroupTheTrackerRefusesLeavesTheStorysGroupUnsent() throws Exception {
        // Harm: an issue hung into a story and the story raised although the issue's own write
        // was refused, so the board stands half changed for an item answered as refused.
        rig.tracker.refuseCommands(command -> command.equals("SetField " + issue + " Size=L"));

        final JsonNode answer = applied();

        assertThat(answer.path("results").path(0).path("outcome").asString())
                .as("the item is refused: %s", answer)
                .isEqualTo("REFUSED");
        assertThat(writes())
                .as("the refused write of the issue alone, nothing of the story's group")
                .singleElement()
                .asString()
                .contains("SetField " + issue + " Size=L")
                .doesNotContain("SetChildren", "SetParent");
        assertThat(rig.issuesOf(9)).as("the issue stays out of the story").doesNotContain(issue);
    }
}
