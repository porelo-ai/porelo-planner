package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import org.fuin.porelo.planner.analysis.IssueWrites.Fate;
import org.fuin.porelo.planner.analysis.IssueWrites.Outcome;
import org.fuin.porelo.planner.analysis.IssueWrites.Write;
import org.fuin.porelo.planner.analysis.Result;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.PlanningStore;
import org.fuin.porelo.planner.store.issues.BodySections;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Accepted plans that quote a Markdown heading, over the tracker's store and the local one. */
class AnalysisHeadingsTest {

    private static final String PLAN =
            "Add a section to the README:\n\n## How the three libraries belong together (Plan)\n\n"
                    + "Then link it.";

    private static final String STANDS = PLAN.replace("## How", "\\## How");

    @TempDir Path state;

    // Harm: the person can only reject a good plan, since it quotes a heading, or the plan is cut
    // at it, or a later analysis of the issue changes it again or is refused.
    @Test
    void aPlanThatQuotesAHeadingIsAcceptedAndStaysTheSameWhenItIsGivenAgain() throws Exception {
        final WritePathRig rig = new WritePathRig(state);
        try {
            accepted(rig, rig.plannedAnalysis(1, PLAN));
            final List<String> texts = texts(rig);
            assertThat(texts).isNotEmpty().allSatisfy(AnalysisHeadingsTest::holdsThePlan);

            accepted(rig, rig.plannedAnalysis(1, PLAN));
            assertThat(texts(rig)).as("the agent's words again").isEqualTo(texts);

            accepted(rig, rig.plannedAnalysis(1, STANDS));
            assertThat(texts(rig)).as("as read from the issue").isEqualTo(texts);
        } finally {
            rig.close();
        }
    }

    // Harm: a project kept in a local directory still refuses the plan.
    @Test
    void aPlanThatQuotesAHeadingIsAcceptedInALocalDirectoryToo() throws Exception {
        try (ManySavesRig rig = ManySavesRig.local(state)) {
            final BoardProjects.Given given = rig.projects.given(StandInBoard.PROJECT).board();
            final PlanningStore store = given.store();
            final String issue = rig.tracker.childrenOf(StandInBoard.story(1)).getFirst();
            final AnalysisSaves saves =
                    new AnalysisSaves(
                            given,
                            new StoreConfiguration()
                                    .commandQueues(rig.projects.tracker())
                                    .queue(StandInBoard.PROJECT, store),
                            refused -> String.valueOf(refused.getMessage()));

            final Outcome outcome =
                    saves.save(
                                    "s1",
                                    List.of(
                                            new Write.Text(
                                                    "s1/0",
                                                    issue,
                                                    new Result.IssueAnalysis(
                                                            "i1", issue, PLAN, "M", 90, List.of(),
                                                            null),
                                                    List.of(),
                                                    List.of())),
                                    null)
                            .outcomes()
                            .getFirst();

            assertThat(outcome.fate()).as(String.valueOf(outcome.words())).isEqualTo(Fate.SAVED);
            final Board board = rig.readAnew();
            holdsThePlan(board.issue(issue).orElseThrow().text());
        }
    }

    private static void holdsThePlan(final String text) {
        assertThat(BodySections.read(text).section("Plan")).as("the whole plan").contains(STANDS);
    }

    private static List<String> texts(final WritePathRig rig) {
        rig.forget();
        final Board board = rig.board();
        return rig.issuesOf(1).stream().map(id -> board.issue(id).orElseThrow().text()).toList();
    }

    /** Accepts an analysis with every point not accepted yet, as the person does. */
    private static void accepted(final WritePathRig rig, final String id) throws Exception {
        final JsonNode view = rig.call("GET", "/analyses/{id}", List.of(id), "");
        assertThat(view.path("changed")).as("nothing somebody changed").isEmpty();
        final ObjectNode body = WritePathRig.JSON.createObjectNode();
        final ArrayNode undecided = body.putArray("undecided");
        view.path("points").forEach(point -> undecided.add(point.path("key").asString()));
        final MockHttpServletResponse answer =
                rig.send("POST", "/analyses/{id}/accept", List.of(id), body.toString(), null);
        assertThat(answer.getStatus()).as(answer.getContentAsString()).isLessThan(300);
    }
}
