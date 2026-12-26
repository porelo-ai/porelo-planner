package org.fuin.porelo.planner.app;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.planner.core.LaidBoard;
import org.fuin.porelo.planner.store.Board;
import org.fuin.porelo.planner.store.Issue;
import org.fuin.porelo.planner.store.Story;

/**
 * A board with a window's saves still to be written laid on it: the states their moves set, in the
 * order the saves were taken, so the window's next move is judged on the board it shows. Versions
 * stay as the store holds them; a save that was stopped is not laid. A preview's digest covers an
 * item the window's own saves write as theirs: one pending, or one written whose version the board
 * still holds, so such a save landing between a preview and its save changes no digest.
 */
final class PendingBoard {

    private PendingBoard() {}

    /**
     * Lays a window's pending saves of a project on the boards given.
     *
     * @param saves the project's saves
     * @param window the window's id
     * @return what lays them on a board
     */
    static LaidBoard of(final HeldSaves saves, final String window) {
        return new LaidBoard() {
            @Override
            public Board apply(final Board board) {
                return laid(board, saves, window);
            }

            @Override
            public String version(final String item, final String version) {
                return own(saves, window, item, version) ? OWN : version;
            }
        };
    }

    /** The version a digest covers of an item the window's own saves write. */
    static final String OWN = "written by the window's own save";

    /**
     * Whether the window's own saves write the item: a pending one of the window names it, or the
     * window's newest save written whole left the version the board holds of it.
     */
    private static boolean own(
            final HeldSaves saves, final String window, final String item, final String version) {
        if (version.equals(saves.left(window).get(item))) {
            return true;
        }
        for (final CommandOutbox.Group group : saves.groups()) {
            if (group.earlier() || stopped(group) || !window.equals(saves.window(group.id()))) {
                continue;
            }
            for (final CommandOutbox.Told told : group.commands()) {
                if (told.target().equals(item)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Lays a window's pending saves on a board.
     *
     * @param board the board the store holds
     * @param saves the project's saves
     * @param window the window's id
     * @return the board with their states, the board itself when none is pending
     */
    static Board laid(final Board board, final HeldSaves saves, final String window) {
        final Map<String, String> issues = new LinkedHashMap<>();
        final Map<String, String> stories = new LinkedHashMap<>();
        for (final CommandOutbox.Group group : saves.groups()) {
            if (group.earlier() || stopped(group) || !window.equals(saves.window(group.id()))) {
                continue;
            }
            for (final CommandOutbox.Told told : group.commands()) {
                if (told.state() == CommandOutbox.State.QUEUED
                        || told.state() == CommandOutbox.State.IN_FLIGHT) {
                    issues.putAll(told.changes().issueStates());
                    stories.putAll(told.changes().storyStates());
                }
            }
        }
        if (issues.isEmpty() && stories.isEmpty()) {
            return board;
        }
        final List<Issue> laidIssues =
                board.issues().stream()
                        .map(
                                issue -> {
                                    final String state = issues.get(issue.id());
                                    return state == null || state.equals(issue.state())
                                            ? issue
                                            : issue.withState(state);
                                })
                        .toList();
        final List<Story> laidStories =
                board.stories().stream()
                        .map(
                                story -> {
                                    final String state = stories.get(story.id());
                                    return state == null || state.equals(story.state())
                                            ? story
                                            : withState(story, state);
                                })
                        .toList();
        return new Board(
                board.revision(),
                board.workflow(),
                laidStories,
                laidIssues,
                board.repositories(),
                board.faults(),
                board.tracked(),
                board.unlisted(),
                board.repositoryWarnings(),
                board.takes());
    }

    /** Whether a command of the group was refused or held, so the group is no longer pending. */
    private static boolean stopped(final CommandOutbox.Group group) {
        return group.commands().stream()
                .anyMatch(
                        told ->
                                told.state() == CommandOutbox.State.REFUSED
                                        || told.state() == CommandOutbox.State.HELD);
    }

    private static Story withState(final Story story, final String state) {
        return new Story(
                story.id(),
                story.title(),
                state,
                story.priority(),
                story.size(),
                story.issues(),
                story.description(),
                story.link(),
                story.issuesWhole(),
                story.closedAt(),
                story.warnings(),
                story.version(),
                story.labels(),
                story.created(),
                story.names());
    }
}
