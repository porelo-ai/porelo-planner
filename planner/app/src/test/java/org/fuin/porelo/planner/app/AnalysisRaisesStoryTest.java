package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** The priority of a story in which the acceptance of its analysis makes new issues. */
class AnalysisRaisesStoryTest {

    private static final int LOW = 1;

    private static final int HIGH = 2;

    @TempDir Path state;

    private static final String RAISE = "SetField example-project#1 Priority=Medium";

    private WritePathRig rig;

    /** The calls that raise the lower story, and those of them that make its issues too. */
    private final AtomicInteger raises = new AtomicInteger();

    private final AtomicInteger together = new AtomicInteger();

    @BeforeEach
    void open() throws Exception {
        rig = new WritePathRig(state);
        for (final String issue : rig.issuesOf(LOW)) {
            prioritized("/issues/{id}/fields", issue, "Low");
        }
        prioritized("/stories/{id}/priority", WritePathRig.story(LOW), "Low");
        prioritized("/stories/{id}/priority", WritePathRig.story(HIGH), "High");
        rig.tracker.gate(
                request -> {
                    final int sent = request.count(RAISE);
                    raises.addAndGet(sent);
                    if (sent > 0 && request.creates()) {
                        together.incrementAndGet();
                    }
                });
    }

    @AfterEach
    void close() throws Exception {
        rig.close();
    }

    private void prioritized(final String path, final String id, final String priority)
            throws Exception {
        final String body =
                "{\"priority\":\"%s\",\"seen\":%s}".formatted(priority, rig.seen(List.of(id)));
        rig.call("PUT", path, List.of(id), body);
    }

    /** Accepts an analysis with every point not accepted yet, as the person does. */
    private void accepted(final String id) throws Exception {
        final MockHttpServletResponse answer = accept(id);
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isLessThan(300);
    }

    private MockHttpServletResponse accept(final String id) throws Exception {
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        final ArrayNode undecided = body.putArray("undecided");
        for (final JsonNode point :
                rig.call("GET", "/analyses/{id}", List.of(id), "").path("points")) {
            if (!"ACCEPTED".equals(point.path("standing").asString())) {
                undecided.add(point.path("key").asString());
            }
        }
        return rig.send("POST", "/analyses/{id}/accept", List.of(id), body.toString(), null);
    }

    private String priority(final int story) {
        rig.forget();
        return rig.board().story(WritePathRig.story(story)).orElseThrow().priority();
    }

    @Test
    void theNewIssuesRaiseTheirLowerStoryInTheSameSaveAndNoOther() throws Exception {
        // Harm: the story stands below the issues its own analysis made and is worked after them.
        final int before = rig.issuesOf(LOW).size();
        assertThat(priority(LOW)).as("before").isEqualTo("Low");

        accepted(rig.splittingAnalysis(LOW, "One", "Two"));
        accepted(rig.splittingAnalysis(HIGH, "Three"));

        assertThat(rig.issuesOf(LOW)).as("the new issues").hasSizeGreaterThan(before + 1);
        assertThat(priority(LOW)).as("raised to its new issues").isEqualTo("Medium");
        assertThat(together).as("in the save that makes them").hasValue(1);
        assertThat(raises).as("once").hasValue(1);
        assertThat(priority(HIGH)).as("never lowered").isEqualTo("High");
    }

    @Test
    void aRefusedRaiseLeavesTheAcceptanceOpenAlsoOverARestartAndIsWrittenByAResend()
            throws Exception {
        // Harm: the acceptance counts as done and nobody ever raises the story.
        final int before = rig.issuesOf(LOW).size();
        final String id = rig.splittingAnalysis(LOW, "One");
        rig.tracker.refuseCommands(RAISE::equals);

        assertThat(accept(id).getStatus()).as("the acceptance").isGreaterThanOrEqualTo(400);
        rig.end();
        rig.start();
        assertThat(accept(id).getStatus()).as("after a restart").isGreaterThanOrEqualTo(400);
        rig.tracker.refuseCommands(command -> false);
        rig.call("POST", "/saves/{id}/resend", rig.heldSaves(), "");
        accepted(id);

        assertThat(priority(LOW)).as("raised").isEqualTo("Medium");
        assertThat(rig.issuesOf(LOW)).as("made once").hasSize(before + 1);
    }

    @Test
    void anyNewIssueThatIsMadeRaisesItsStoryAndNoneThatIsRefused() throws Exception {
        // Harm: the first issue is refused, the second stands above its story.
        final int before = rig.issuesOf(LOW).size();
        final String id = rig.splittingAnalysis(LOW, "One", "Two");
        rig.tracker.refuseCommands(command -> command.startsWith("CreateIssue "));

        accept(id);
        assertThat(priority(LOW)).as("none is made").isEqualTo("Low");
        final AtomicReference<String> first = new AtomicReference<>();
        rig.tracker.refuseCommands(
                command -> {
                    if (command.startsWith("CreateIssue ")) {
                        first.compareAndSet(null, command);
                    }
                    return command.equals(first.get());
                });
        accept(id);

        assertThat(rig.issuesOf(LOW)).as("the second alone").hasSize(before + 1);
        assertThat(priority(LOW)).as("raised to it").isEqualTo("Medium");
    }
}
