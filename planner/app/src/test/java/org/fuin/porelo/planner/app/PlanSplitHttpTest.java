package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.fuin.porelo.planner.core.PlanSplits;
import org.fuin.porelo.planner.core.plan.EventKind;
import org.fuin.porelo.planner.core.plan.PlanEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;

/** The route by which a plan's assistant splits a story, over a tracker that makes and moves. */
class PlanSplitHttpTest {

    /** A story of several issues. */
    private static final int STORY = 2;

    private static final String ID = WritePathRig.story(STORY);

    @TempDir Path state;

    private WritePathRig rig;

    private MockMvc served;

    private String plan;

    @BeforeEach
    void aRunningPlanWhoseStoryMayGrowByThreeIssuesAndNinetyMinutes() throws Exception {
        rig = new WritePathRig(Map.of("XDG_STATE_HOME", state.toString()));
        plan = rig.watchedPlan(STORY);
        rig.joinedByItsAssistant(plan);
        rig.allowed(plan, STORY, 3, 90);
        served = rig.reports();
    }

    @AfterEach
    void closed() {
        rig.close();
    }

    private JsonNode bounds() throws Exception {
        return rig.call("GET", "/plans/{plan}", List.of(plan), "").path("bounds");
    }

    private JsonNode split(final String body) throws Exception {
        final MockHttpServletResponse answer =
                WritePathRig.splitting(served, plan, ID, body, PlannerSocket.TASKS);
        assertThat(answer.getStatus())
                .as("the status: %s", answer.getContentAsString())
                .isEqualTo(200);
        return WritePathRig.JSON.readTree(answer.getContentAsString());
    }

    private JsonNode refused(
            final String to,
            final String story,
            final int status,
            final String name,
            final String body)
            throws Exception {
        final MockHttpServletResponse answer =
                WritePathRig.splitting(served, to, story, body, PlannerSocket.TASKS);
        final String text = answer.getContentAsString();
        assertThat(answer.getStatus()).as("the status of %s: %s", body, text).isEqualTo(status);
        assertThat(text).as("the refusal of %s", body).contains("\"" + name + "\"");
        return WritePathRig.JSON.readTree(text).path("parameters");
    }

    private PlanSplits splits() {
        return Objects.requireNonNull(rig.work().splits(), "splits");
    }

    /** The plan's events of new issues. */
    private List<PlanEvent> created() {
        return Objects.requireNonNull(rig.work().plans(plan))
                .page(1, Integer.MAX_VALUE, event -> 0)
                .events()
                .stream()
                .filter(event -> event.kind() == EventKind.ISSUE_CREATED)
                .toList();
    }

    private long told() {
        return created().size();
    }

    @Test
    void theNewIssuesStandInTheStorysBacklogWithTheirEstimatesAndCountAgainstItsBound()
            throws Exception {
        // Harm: the assistant's issues are made where nobody plans them, or cost it nothing.
        final List<String> before = rig.issuesOf(STORY);
        assertThat(bounds().has("storyUsed")).as("used before a split").isFalse();

        final JsonNode answer = split(WritePathRig.split(rig.revision(plan), "One", "Two"));

        assertThat(answer.path("revision").asLong())
                .as("the revision answered")
                .isEqualTo(created().getLast().revision());
        assertThat(answer.path("issues")).as("the issues answered").hasSize(2);
        for (final JsonNode made : answer.path("issues")) {
            final String issue = made.path("issue").asString();
            assertThat(before).as("a new issue").doesNotContain(issue);
            assertThat(rig.issuesOf(STORY)).as("the story's issues").contains(issue);
            assertThat(rig.board().issue(issue).orElseThrow().state())
                    .as("the state of %s", issue)
                    .isEqualTo("Backlog");
            assertThat(rig.board().issue(issue).orElseThrow().estimate())
                    .as("the estimate of %s", issue)
                    .isEqualTo(30.0);
            assertThat(Objects.requireNonNull(rig.work().plans(plan)).plan().scope().holds(issue))
                    .as("the plan works %s", issue)
                    .isTrue();
        }
        final JsonNode used = bounds().path("storyUsed").path(ID);
        assertThat(used.path("issues").asInt()).as("issues used").isEqualTo(2);
        assertThat(used.path("minutes").asInt()).as("minutes used").isEqualTo(60);
        assertThat(told()).as("new issues told in the plan").isEqualTo(2);
    }

    @Test
    void theSameCallAgainAnswersTheSameIssues() throws Exception {
        // Harm: a call sent again after a lost answer makes every issue twice.
        final String body = WritePathRig.split(rig.revision(plan), "One");
        final JsonNode first = split(body);

        assertThat(split(body)).as("the answer again").isEqualTo(first);

        assertThat(told()).as("new issues told in the plan").isEqualTo(1);
    }

    @Test
    void anIssueTheTrackerCannotTakeIsRefusedAloneAsCreateIssueRefusesIt() throws Exception {
        // Harm: the assistant cannot tell which of its issues was wrong, or loses the others.
        final String body =
                WritePathRig.split(rig.revision(plan), "One", "Two")
                        .replaceFirst("example-app", "no-such-repository");

        final JsonNode answer = split(body);

        final JsonNode refusal = answer.path("issues").get(0).path("refusal");
        assertThat(refusal.path("title").asString()).as("why").isEqualTo("IssueNotAllowed");
        assertThat(refusal.path("parameters").path("field").asString())
                .as("the field")
                .isEqualTo("repository");
        assertThat(answer.path("issues").get(1).path("issue").asString())
                .as("the other issue")
                .isNotBlank();
        assertThat(answer.has("revision")).as("a revision").isTrue();
        assertThat(bounds().path("storyUsed").path(ID).path("issues").asInt())
                .as("issues used")
                .isEqualTo(1);
    }

    @Test
    void anIssueInTheProjectsOwnRepositoryIsRefusedAloneWhereOthersAreNamed() throws Exception {
        // Harm: an issue no task ever works is made, and counts against the person's bound.
        final List<String> before = rig.issuesOf(STORY);
        final String body =
                WritePathRig.split(rig.revision(plan), "One", "Two")
                        .replaceFirst("example-app", StandInBoard.OWN);

        final JsonNode answer = split(body);

        final JsonNode refusal = answer.path("issues").get(0).path("refusal");
        assertThat(refusal.path("title").asString())
                .as("the answer of the issue in the own repository: %s", answer)
                .isEqualTo("IssueNotAllowed");
        assertThat(refusal.path("parameters").path("field").asString())
                .as("the field")
                .isEqualTo("repository");
        final String made = answer.path("issues").get(1).path("issue").asString();
        assertThat(rig.issuesOf(STORY))
                .as("the story's issues, the other one alone new")
                .hasSize(before.size() + 1)
                .contains(made);
        final JsonNode used = bounds().path("storyUsed").path(ID);
        assertThat(used.path("issues").asInt()).as("issues used").isEqualTo(1);
        assertThat(used.path("minutes").asInt()).as("minutes used").isEqualTo(30);
    }

    @Test
    void aSplitRaisesItsLowStoryToTheNewIssues() throws Exception {
        // Harm: the story stands below the issues its split made, though nobody set a priority.
        for (final String issue : rig.issuesOf(STORY)) {
            low("/issues/{id}/fields", issue);
        }
        low("/stories/{id}/priority", ID);
        assertThat(rig.board().story(ID).orElseThrow().priority()).as("before").isEqualTo("Low");

        split(WritePathRig.split(rig.revision(plan), "One"));

        rig.forget();
        assertThat(rig.board().story(ID).orElseThrow().priority())
                .as("the story's priority")
                .isEqualTo("Medium");
    }

    private void low(final String path, final String id) throws Exception {
        rig.call(
                "PUT",
                path,
                List.of(id),
                "{\"priority\":\"Low\",\"seen\":%s}".formatted(rig.seen(List.of(id))));
    }

    @Test
    void aSaveWhoseAnswerWasLostStaysOpenAndDroppedByThePersonIsNotMade() throws Exception {
        // Harm: the planner makes the issue a second time, or no split is taken ever again.
        rig.tracker.unknownOutcome(words -> words.startsWith("CreateIssue "));
        final String body = WritePathRig.split(rig.revision(plan), "One");

        final JsonNode open = split(body);

        assertThat(open.has("revision")).as("a revision while it is open").isFalse();
        assertThat(open.path("issues").get(0).isEmpty()).as("the open issue: %s", open).isTrue();
        final JsonNode busy =
                refused(plan, ID, 503, "Busy", WritePathRig.split(rig.revision(plan), "Two"));
        assertThat(busy.path("repository").asString())
                .as("what is busy")
                .isEqualTo(WritePathRig.PROJECT);

        rig.tracker.unknownOutcome(words -> false);
        splits().resume();
        assertThat(splits().pending()).as("under way while the save is held").isTrue();
        final HeldSaves held = rig.projects.tracker().held(WritePathRig.PROJECT);
        held.groups().forEach(group -> held.drop(group.id()));
        splits().resume();

        final JsonNode answer = split(body);
        assertThat(answer.path("issues").get(0).path("refusal").path("detail").asString())
                .as("why it was not made")
                .contains("dropped");
        assertThat(rig.revision(plan))
                .as("the plan's revision")
                .isEqualTo(answer.path("revision").asLong());
        assertThat(told()).as("new issues told in the plan").isZero();
    }

    @Test
    void theNewIssueWhoseMoveFailedIsMovedByALaterLook() throws Exception {
        // Harm: a new issue stays out of the backlog because one call to the tracker failed.
        rig.tracker.unknownOutcome(words -> words.startsWith("MoveTo "));
        final String body = WritePathRig.split(rig.revision(plan), "One");
        final JsonNode open = split(body);
        assertThat(open.has("revision")).as("a revision while its move is open").isFalse();
        rig.tracker.unknownOutcome(words -> false);
        final HeldSaves held = rig.projects.tracker().held(WritePathRig.PROJECT);
        held.groups().forEach(group -> held.resend(group.id()));

        splits().resume();

        final JsonNode answer = split(body);
        final String issue = answer.path("issues").get(0).path("issue").asString();
        assertThat(rig.board().issue(issue).orElseThrow().state())
                .as("the state of the issue")
                .isEqualTo("Backlog");
        assertThat(answer.has("revision")).as("a revision").isTrue();
        assertThat(told()).as("new issues told in the plan").isEqualTo(1);
    }

    @Test
    void eachRefusalNamesWhatTheAssistantCanActOn() throws Exception {
        // Harm: the assistant cannot tell a wrong call from one it may send again.
        final long seen = rig.revision(plan);
        final String one = WritePathRig.split(seen, "One");
        assertThat(refused("plan-0", ID, 404, "NotThisPlan", one).path("plan").asString())
                .as("the plan named")
                .isEqualTo("plan-0");
        final String other = WritePathRig.story(1);
        final JsonNode outside = refused(plan, other, 409, "NotInPlan", one);
        assertThat(outside.path("story").asString()).as("the story named").isEqualTo(other);
        assertThat(outside.path("plan").asString()).as("its plan").isEqualTo(plan);
        refused(plan, "no story", 400, "InvalidName", one);
        refused(plan, ID, 400, "InvalidInput", WritePathRig.split(seen + 1, "One"));
        refused(plan, ID, 400, "InvalidInput", one.replace(":30", ":0"));
        final JsonNode past = refused(plan, ID, 409, "BoundReached", one.replace(":30", ":91"));
        assertThat(past.path("story").asString()).as("the story").isEqualTo(ID);
        assertThat(past.path("bound").path("minutes").asInt()).as("the bound").isEqualTo(90);
        assertThat(past.path("used").path("minutes").asInt()).as("used").isZero();
        rig.allowed(plan, STORY, 4, 90);
        refused(plan, ID, 409, "PlanChanged", one);
        rig.call(
                "PATCH",
                "/plans/{plan}/inputs",
                List.of(plan),
                "{\"storyBounds\":{},\"seen\":{\"revision\":%d}}".formatted(rig.revision(plan)));
        final JsonNode none =
                refused(
                        plan,
                        ID,
                        409,
                        "BoundReached",
                        WritePathRig.split(rig.revision(plan), "One"));
        assertThat(none.has("bound")).as("a bound where none is set").isFalse();
        assertThat(none.has("used")).as("used where no bound is set").isFalse();
        rig.call(
                "POST",
                "/plans/{plan}/end",
                List.of(plan),
                "{\"seen\":{\"revision\":%d}}".formatted(rig.revision(plan)));
        refused(plan, ID, 409, "PlanNotRunning", WritePathRig.split(rig.revision(plan), "One"));
        assertThat(told()).as("new issues told in the plan").isZero();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "{}",
                "{\"issues\":[{\"title\":\"One\"}],\"reason\":\"Why\",\"seen\":{\"revision\":1}}",
                "{\"issues\":[],\"reason\":7,\"seen\":{\"revision\":1}}"
            })
    void aBodyThatIsNoSplitInItsShapeIsRefused(final String body) throws Exception {
        // Harm: a mistyped member makes issues nobody meant.
        refused(plan, ID, 400, "InvalidSettings", body);
    }

    @Test
    void thePersonsSocketAnswersNotFoundWithAnEmptyBody() throws Exception {
        // Harm: the person's window makes issues that count against the assistant's bound.
        final MockHttpServletResponse answer =
                WritePathRig.splitting(
                        served,
                        plan,
                        ID,
                        WritePathRig.split(rig.revision(plan), "One"),
                        PlannerSocket.PLANNER);

        assertThat(answer.getStatus()).as("the status").isEqualTo(404);
        assertThat(answer.getContentAsString()).as("the body").isEmpty();
        assertThat(told()).as("new issues told in the plan").isZero();
    }
}
