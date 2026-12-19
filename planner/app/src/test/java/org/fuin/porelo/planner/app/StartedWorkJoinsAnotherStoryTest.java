package org.fuin.porelo.planner.app;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.StreamSupport;
import org.fuin.porelo.planner.core.work.Run;
import org.fuin.porelo.planner.store.Story;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.mock.web.MockHttpServletResponse;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * An issue that a run of one story works leaves that story, by each call that puts it into another
 * or into none: the work is planned by the issue, so the run that started on it keeps it.
 */
class StartedWorkJoinsAnotherStoryTest {

    @TempDir Path state;

    /** Each call that puts an issue a story holds into another, or into none. */
    enum Way {
        FIELDS_OF_MANY {
            @Override
            void join(final WritePathRig rig, final String issue) throws Exception {
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                body.withArray("issues").addObject().put("issue", issue).put("story", TO);
                final JsonNode answer = rig.call("PUT", "/fields", List.of(), body.toString());
                assertThat(answer.toString()).as("the item's outcome").contains("SAVED");
            }
        },
        STORY_ISSUES {
            @Override
            void join(final WritePathRig rig, final String issue) throws Exception {
                final List<String> issues = new ArrayList<>(rig.issuesOf(9));
                issues.add(issue);
                final List<String> seen = new ArrayList<>(issues);
                seen.add(TO);
                seen.add(holder(rig, issue));
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                issues.forEach(body.putArray("issues")::add);
                body.set("seen", WritePathRig.JSON.readTree(rig.seen(seen)));
                rig.call("PUT", "/stories/{id}/issues", List.of(TO), body.toString());
            }
        },
        BOARD_CHANGE {
            @Override
            void join(final WritePathRig rig, final String issue) throws Exception {
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                body.withArray("updates").addObject().put("issue", issue).put("story", TO);
                final JsonNode answer = rig.call("POST", "/changes", List.of(), body.toString());
                assertThat(answer.toString()).as("the item's outcome").contains("SAVED");
            }
        },
        NEW_STORY {
            @Override
            void join(final WritePathRig rig, final String issue) throws Exception {
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                WritePaths.story(body.putObject("story"));
                body.putArray("existing").add(issue);
                body.set(
                        "seen",
                        WritePathRig.JSON.readTree(rig.seen(List.of(issue, holder(rig, issue)))));
                final String old = holder(rig, issue);
                rig.call("POST", "/stories", List.of(), body.toString());
                // The board lists the issue under the story it left until that story is read anew.
                rig.call("POST", "/items/{id}/refresh", List.of(old), "");
            }
        },
        NO_STORY {
            @Override
            void join(final WritePathRig rig, final String issue) throws Exception {
                final String old = holder(rig, issue);
                final List<String> issues = new ArrayList<>(rig.issuesOf(1));
                final ObjectNode body = WritePathRig.JSON.createObjectNode();
                body.set(
                        "seen",
                        WritePathRig.JSON.readTree(
                                rig.seen(
                                        java.util.stream.Stream.concat(
                                                        issues.stream(),
                                                        java.util.stream.Stream.of(old))
                                                .toList())));
                issues.remove(issue);
                issues.forEach(body.putArray("issues")::add);
                rig.call("PUT", "/stories/{id}/issues", List.of(old), body.toString());
            }
        };

        /** The story joined, or left unused where the way makes a new one. */
        static final String TO = WritePathRig.story(9);

        /** Puts the issue into another story than the one that holds it. */
        abstract void join(WritePathRig rig, String issue) throws Exception;

        /** Moves the issue and answers the story that holds it then, or the issue's id for none. */
        final String joined(final WritePathRig rig, final String issue) throws Exception {
            final String from = holder(rig, issue);
            join(rig, issue);
            final String to = holder(rig, issue);
            assertThat(to).as("the story that holds the issue").isNotEqualTo(from);
            return to;
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aTasksEndIsSavedAndItsNextStageRunsAfterItsIssueJoinedAnotherStory(final Way way)
            throws Exception {
        // Harm: an issue cannot be planned into another story while an agent works it; or it can,
        // and the work the agent hands back is then refused and lost to the person.
        try (WritePathRig rig = new WritePathRig(state)) {
            final String offer = WritePaths.started(rig, "Building", 1);
            final String issue = workedIssue(rig);
            final String from = holder(rig, issue);

            final String to = way.joined(rig, issue);

            assertThat(rig.work().active(from)).as("the task at work").containsExactly("build");
            final JsonNode ended =
                    WritePaths.report(rig, "build", WritePaths.event(offer, "ENDED", "Built"));

            assertThat(stateOf(rig, issue)).as("the build's end, written").isEqualTo("Reading");
            final String reader = ended.at("/tasks/0/offer").asString();
            assertThat(reader).as("the reader the same run offers").isNotEmpty();
            assertThat(offeredFor(rig, to, "Reading"))
                    .as("the issues the new story's start offers between the stages")
                    .doesNotContain(issue);

            WritePaths.report(rig, "read", WritePaths.event(reader, "STARTED", ""));
            WritePaths.report(rig, "read", WritePaths.event(reader, "ENDED", "Findings: none"));

            assertThat(stateOf(rig, issue)).as("the reading's end, written").isEqualTo("Review");
            assertThat(holder(rig, issue)).as("the story that holds it still").isEqualTo(to);
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aStartOfTheNewStoryWorksItsOtherIssuesAndLeavesTheOneAtWorkAlone(final Way way)
            throws Exception {
        // Harm: a second task on the issue an agent works already, or a whole story that cannot be
        // started for as long as one issue that joined it is at work.
        try (WritePathRig rig = new WritePathRig(state)) {
            WritePaths.started(rig, "Building", 1);
            final String issue = workedIssue(rig);
            final List<String> others =
                    way == Way.NEW_STORY || way == Way.NO_STORY ? List.of() : rig.issuesOf(9);

            final String to = way.joined(rig, issue);
            final List<String> offered = offeredFor(rig, to, "Building");

            assertThat(offered).as("the issues offered").doesNotContain(issue);
            assertThat(offered.isEmpty())
                    .as("nothing offered beside %s", others)
                    .isEqualTo(others.isEmpty());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Way.class,
            names = {"FIELDS_OF_MANY", "STORY_ISSUES", "BOARD_CHANGE"})
    void aRunOfTheNewStoryTakesNoIssueAnotherRunGoesOnWithBetweenItsStages(final Way way)
            throws Exception {
        // Harm: the old story's run offers the reader of the issue and the new story's run a rework
        // of it, and both start.
        try (WritePathRig rig = new WritePathRig(state)) {
            assertThat(offeredFor(rig, Way.TO, "Building")).as("an earlier run").isNotEmpty();
            final String offer = WritePaths.started(rig, "Building", 1);
            final String issue = workedIssue(rig);
            final String to = way.joined(rig, issue);
            WritePaths.report(rig, "build", WritePaths.event(offer, "ENDED", "Built"));
            assertThat(stateOf(rig, issue)).as("between its stages").isEqualTo("Reading");

            assertThat(offeredFor(rig, to, "Reworking"))
                    .as("the issues the new story's start offers")
                    .doesNotContain(issue);
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aStagesResultIsWrittenAfterItsIssueJoinedAnotherStory(final Way way) throws Exception {
        // Harm: the analysis an agent made is refused at its end, as its issue is planned in
        // another story by then.
        try (WritePathRig rig = new WritePathRig(state)) {
            final WritePathRig.Call handIn = WritePaths.stageResult(rig, "build", 1);
            final String issue = workedIssue(rig);

            way.joined(rig, issue);
            handIn.run();

            assertThat(rig.board().issue(issue).orElseThrow().text())
                    .as("the plan the task handed in")
                    .contains("Read it.");
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void anOfferNotStartedYetLeavesTheIssueToItsNewStorysRun(final Way way) throws Exception {
        // Harm: the old story's run and the new story's both start work on the one issue.
        try (WritePathRig rig = new WritePathRig(state)) {
            final String old = WritePaths.ordered(rig, "Building", 1);
            final String issue = workedIssue(rig);

            final String to = way.joined(rig, issue);

            final MockHttpServletResponse late =
                    rig.send(
                            "POST",
                            "/tasks/build/events",
                            List.of(),
                            WritePaths.event(old, "STARTED", ""),
                            null);
            assertThat(late.getStatus())
                    .as("the old story's start: %s", late.getContentAsString())
                    .isEqualTo(409);
            assertThat(rig.work().active(WritePathRig.story(WritePaths.storyOf(1))))
                    .as("the old story's tasks at work")
                    .isEmpty();
            if (way != Way.NO_STORY) {
                assertThat(offeredFor(rig, to, "Building"))
                        .as("the issues the new story's start offers")
                        .contains(issue);
            }
        }
    }

    /** The one issue the first order of a test works. */
    private static String workedIssue(final WritePathRig rig) {
        return rig.issuesOf(WritePaths.storyOf(1)).getFirst();
    }

    private static String stateOf(final WritePathRig rig, final String issue) {
        return rig.board().issue(issue).orElseThrow().state();
    }

    /** The story that holds the issue, or the issue's own id, which names work on it alone. */
    private static String holder(final WritePathRig rig, final String issue) {
        return rig.board().stories().stream()
                .filter(story -> story.issues().contains(issue))
                .map(Story::id)
                .reduce(
                        (one, two) -> {
                            throw new AssertionError(issue + " stands in " + one + " and " + two);
                        })
                .orElse(issue);
    }

    /**
     * The issues a start of the story, or of the issue alone, would give a task; none if refused.
     */
    private static List<String> offeredFor(
            final WritePathRig rig, final String story, final String to) throws Exception {
        final List<String> seen =
                new ArrayList<>(rig.board().story(story).map(Story::issues).orElse(List.of()));
        seen.add(story);
        final ObjectNode order =
                (ObjectNode)
                        WritePathRig.JSON.readTree(WritePaths.order(story, to, rig.seen(seen)));
        final Run standing = rig.work().work(story);
        if (standing != null) {
            // Its offers not started yet are replaced, as the person who saw them does.
            order.put("replaces", standing.id());
        }
        final MockHttpServletResponse answer =
                rig.send("POST", "/stories/{id}/work", List.of(story), order.toString(), null);
        if (answer.getStatus() >= 300) {
            assertThat(answer.getContentAsString())
                    .as("a start with nothing to work")
                    // An issue of no story is started by a plan alone.
                    .contains(
                            rig.board().story(story).isEmpty() ? "NoSuchStory" : "WorkNotAllowed");
            return List.of();
        }
        return StreamSupport.stream(
                        WritePathRig.JSON
                                .readTree(answer.getContentAsString())
                                .path("tasks")
                                .spliterator(),
                        false)
                .flatMap(task -> StreamSupport.stream(task.path("issues").spliterator(), false))
                .map(JsonNode::asString)
                .toList();
    }
}
