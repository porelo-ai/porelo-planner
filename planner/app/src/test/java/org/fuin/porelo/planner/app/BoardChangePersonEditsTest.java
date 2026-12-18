package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.ObjectNode;

/**
 * A person's edit made between two saves of a long board change, each part at each gap: no save
 * begun after it writes over it. An edit between a save's own read and its write is the race no
 * conditional write closes at GitHub, and is not made here.
 */
class BoardChangePersonEditsTest {

    private static final List<String> PARTS =
            List.of("title", "body", "size", "priority", "state", "parent");

    @TempDir Path dir;

    private int made;

    /** Runs the change of every part with the edit at the gap before the save numbered so. */
    private String run(final int gap, final String part, final List<String> lost) throws Exception {
        final String issue = WritePathRig.free(0);
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        body.withArray("updates")
                .addObject()
                .put("issue", issue)
                .put("title", "Another")
                .put("size", "L")
                .put("priority", "Highest")
                .put("worker", "MANUAL")
                .put("story", WritePathRig.story(9))
                .put("state", "Analyzed")
                .putArray("blockedBy")
                .add(WritePathRig.free(20));
        final WritePathRig rig = new WritePathRig(dir.resolve("r" + made++));
        try {
            final AtomicInteger saves = new AtomicInteger();
            rig.atSave =
                    method -> {
                        // Each save begins well past the bound of the call's reads.
                        rig.clock.pass(Duration.ofSeconds(11));
                        if (saves.getAndIncrement() == gap) {
                            rig.tracker.personEdits(issue, part, WritePathRig.story(8));
                        }
                    };
            final String answer =
                    rig.call("POST", "/changes", List.of(), body.toString()).toString();
            if (gap >= 0
                    && gap < saves.get()
                    && !rig.tracker.personKept(issue, part, WritePathRig.story(8))) {
                lost.add(part + " before save " + gap + " of " + saves.get() + ": " + answer);
            }
            if (gap < 0) {
                // The change reaches its state, so the last save is the move.
                assertThat(answer)
                        .as("the change alone")
                        .contains("\"outcome\":\"SAVED\",\"state\":\"Analyzed\"");
            }
            return String.valueOf(saves.get());
        } finally {
            rig.close();
        }
    }

    @Test
    void noSaveBegunAfterAPersonsEditWritesOverIt() throws Exception {
        // Harm: a value a person set during a long call lost without a word.
        final List<String> lost = new ArrayList<>();
        final int saves = Integer.parseInt(run(-1, "size", lost));
        // Each save of the change is one execute, so an edit falls between any two of them.
        assertThat(saves)
                .as("the saves of the change, so an edit falls between them")
                .isGreaterThan(1);
        for (final String part : PARTS) {
            for (int gap = 0; gap < saves; gap++) {
                run(gap, part, lost);
            }
        }
        assertThat(lost).as("the person's values written over").isEmpty();
    }
}
