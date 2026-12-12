package org.fuin.porelo.planner.store.scale;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.fake.Edits;
import org.fuin.porelo.forge.github.fake.Fault;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Writes;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The tracker store's board path at the operator's board size, against the operator's targets.
 *
 * <p>Harm guarded: a board path that walks the whole board, or keeps the person waiting for
 * seconds, on a poll, a save or a restart; at this size that is minutes of a blocked planning
 * screen and GitHub's rate limit spent. The store's unit tests over an in-memory tracker cannot see
 * what a step costs at GitHub.
 *
 * <p>Times are GitHub's on the longest chain of a step's requests, as the fake charges them from
 * times measured on github.com; the planner's own work is not in them. A case tagged {@code target}
 * is a target the board path does not meet yet.
 */
class BoardScaleTest {

    @TempDir Path files;

    /** The first opening reads the board whole once, and says why. */
    @Test
    void theFirstOpeningReadsTheBoardWholeOnceAndLogsWhy() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("first-opening", files)) {
            final Board board = rig.measure("first board", () -> rig.store().board());

            final GitHubScaleRig.Step step = rig.steps().getLast();
            assertThat(board.issues()).as("the board's issues").hasSizeGreaterThan(1000);
            assertThat(step.wholeReads())
                    .as("the whole reads logged, each with its cause")
                    .hasSize(1);
            assertThat(step.wholeReads().getFirst()).as("the cause logged").isNotBlank();
            assertThat(rig.unknown()).as("requests the fake does not know").isEmpty();
        }
    }

    /** A poll while nothing changed answers within a second and reads nothing whole. */
    @Test
    @Tag("target")
    void aQuietPollAnswersWithinASecondWithoutAWholeRead() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("quiet-poll", files)) {
            opened(rig);

            rig.measure("quiet poll", () -> rig.store().poll());

            final GitHubScaleRig.Step step = rig.steps().getLast();
            assertThat(step.readWhole()).as("a whole read in the quiet poll: " + step).isFalse();
            assertThat(step.elapsedMillis())
                    .as("GitHub's time of the quiet poll, ms")
                    .isLessThan(1_000);
        }
    }

    /**
     * An issue a person adds to the board on GitHub shows at the next poll, without a whole read.
     */
    @Test
    @Tag("target")
    void anIssueAddedOnGitHubShowsAtTheNextPollWithoutAWholeRead() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("delta-poll", files)) {
            opened(rig);
            final String added =
                    Edits.newIssue(
                            rig.board, GitHubScaleRig.ORG + "/repo-01", "An issue a person adds", true);
            rig.settle();

            final Board after =
                    rig.measure("poll after an issue added on GitHub", () -> rig.store().poll());

            final GitHubScaleRig.Step step = rig.steps().getLast();
            final String id = added.substring(added.indexOf('/') + 1);
            assertThat(after.issue(id))
                    .as("the issue added on GitHub, " + id + ", after the poll")
                    .isPresent();
            assertThat(step.readWhole()).as("a whole read in the poll: " + step).isFalse();
        }
    }

    /** A move of one issue is saved within two seconds and three requests, and GitHub holds it. */
    @Test
    @Tag("target")
    void aMoveIsSavedWithinTwoSecondsAndThreeRequests() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("move", files)) {
            final Board before = opened(rig);
            final Issue moved = open(before, 1).getFirst();
            final String to = other(moved.state());

            rig.measure(
                    "save of one move",
                    () ->
                            rig.store()
                                    .save(
                                            before.revision(),
                                            new Writes(Map.of(moved.id(), to), Map.of())));
            final GitHubScaleRig.Step save = rig.steps().getLast();
            rig.settle();
            rig.measure("poll after the save", () -> rig.store().poll());
            final GitHubScaleRig.Step poll = rig.steps().getLast();

            assertThat(state(rig.fromGitHub(), moved.id()))
                    .as("the issue's state on GitHub")
                    .isEqualTo(to);
            assertThat(poll.readWhole())
                    .as("a whole read in the poll after the save: " + poll)
                    .isFalse();
            assertThat(save.requests())
                    .as("the save's requests to GitHub: " + save)
                    .isLessThanOrEqualTo(3);
            assertThat(save.elapsedMillis()).as("GitHub's time of the save, ms").isLessThan(2_000);
        }
    }

    /** One save of forty issues is done within ten seconds, and GitHub holds every one. */
    @Test
    @Tag("target")
    void aSaveOfFortyIssuesIsDoneWithinTenSeconds() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("forty-issues", files)) {
            final Board before = opened(rig);
            final Map<String, String> moves = new LinkedHashMap<>();
            for (final Issue issue : open(before, 40)) {
                moves.put(issue.id(), other(issue.state()));
            }

            rig.measure(
                    "save of 40 moves",
                    () -> rig.store().save(before.revision(), new Writes(moves, Map.of())));
            final GitHubScaleRig.Step save = rig.steps().getLast();

            final Board onGitHub = rig.fromGitHub();
            moves.forEach(
                    (id, to) ->
                            assertThat(state(onGitHub, id))
                                    .as("the state on GitHub of " + id)
                                    .isEqualTo(to));
            assertThat(save.elapsedMillis())
                    .as("GitHub's time of the save, ms: " + save)
                    .isLessThan(10_000);
        }
    }

    /** A restarted planner reads the adapter's cached board within two seconds. */
    @Test
    @Tag("target")
    void aRestartedPlannerReadsTheAdaptersCachedBoardWithinTwoSeconds() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("planner-restart", files)) {
            opened(rig);
            rig.restartPlanner();
            rig.settle();

            rig.measure(
                    "board and first poll after a restart",
                    () -> {
                        rig.store().board();
                        return rig.store().poll();
                    });

            final GitHubScaleRig.Step step = rig.steps().getLast();
            assertThat(step.wholeReads())
                    .as("one first read from the adapter after the restart")
                    .hasSize(1);
            assertThat(step.wholeReads().getFirst())
                    .as("the first read's cause")
                    .contains("no board is held yet");
            assertThat(step.itemPages())
                    .as("GitHub item pages after a restart over the adapter's cache")
                    .isLessThanOrEqualTo(GitHubScaleRig.MOST_ITEM_PAGES);
            assertThat(step.elapsedMillis())
                    .as("GitHub's time of the restart's cached read and look, ms")
                    .isLessThan(2_000);
        }
    }

    /** A restarted adapter process costs the next poll no whole read. */
    @Test
    @Tag("target")
    void aRestartedAdapterCostsTheNextPollNoWholeRead() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("adapter-restart", files)) {
            opened(rig);
            rig.restartAdapter();
            rig.settle();

            rig.measure("poll after the adapter's restart", () -> rig.store().poll());

            final GitHubScaleRig.Step step = rig.steps().getLast();
            assertThat(step.readWhole())
                    .as("a whole read after the adapter's restart: " + step)
                    .isFalse();
        }
    }

    /** GitHub's rate limit in a poll keeps the board, and the poll after it reads nothing whole. */
    @Test
    void aRateLimitInAPollKeepsTheBoardAndCostsNoWholeRead() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("rate-limit", files)) {
            failedPollKeepsTheBoard(rig, Fault.GRAPHQL_RATE_LIMIT);
        }
    }

    /** A cut connection in a poll keeps the board, and the poll after it reads nothing whole. */
    @Test
    @Tag("target")
    void aCutConnectionInAPollKeepsTheBoardAndCostsNoWholeRead() throws Exception {
        try (GitHubScaleRig rig = new GitHubScaleRig("cut-connection", files)) {
            failedPollKeepsTheBoard(rig, Fault.CUT);
        }
    }

    private static void failedPollKeepsTheBoard(final GitHubScaleRig rig, final Fault fault) {
        final Board held = opened(rig);
        rig.github.faults().next(1, "GraphQL", fault);

        rig.measure(
                "poll meeting " + fault,
                () -> {
                    try {
                        return rig.store().poll();
                    } catch (final RuntimeException e) {
                        return null;
                    }
                });
        final GitHubScaleRig.Step failed = rig.steps().getLast();
        final int kept = rig.store().board().issues().size();
        rig.settle();
        rig.measure("poll after " + fault, () -> rig.store().poll());
        final GitHubScaleRig.Step after = rig.steps().getLast();

        assertThat(failed.kinds().keySet())
                .as("the fault met in the poll: " + failed)
                .anyMatch(kind -> kind.endsWith("fault " + fault));
        assertThat(kept)
                .as("the board's issues after the failed poll")
                .isEqualTo(held.issues().size());
        assertThat(after.readWhole()).as("a whole read in the poll after: " + after).isFalse();
    }

    /** The board read once and looked at once, so the store holds it and its tokens. */
    private static Board opened(final GitHubScaleRig rig) {
        rig.prepare(() -> rig.store().board());
        rig.settle();
        return rig.prepare(() -> rig.store().poll());
    }

    /** The board's first issues in a state that is no closed one, as many as asked. */
    private static List<Issue> open(final Board board, final int count) {
        final List<Issue> open =
                board.issues().stream()
                        .filter(issue -> !GitHubScaleRig.WORKFLOW.closed().contains(issue.state()))
                        .limit(count)
                        .toList();
        assertThat(open).as("open issues on the board").hasSize(count);
        return open;
    }

    /** An open state other than the one given, so a move changes the issue. */
    private static String other(final String state) {
        return "Ready".equals(state) ? "Review" : "Ready";
    }

    private static String state(final Board board, final String id) {
        return board.issue(id).map(Issue::state).orElse("not on the board");
    }
}
